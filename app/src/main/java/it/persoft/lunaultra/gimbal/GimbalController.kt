package it.persoft.lunaultra.gimbal

import it.persoft.lunaultra.camera.LunaCommands
import it.persoft.lunaultra.camera.PtzState
import it.persoft.lunaultra.data.AppSettings
import it.persoft.lunaultra.data.GimbalCalibrationProfile
import it.persoft.lunaultra.net.EventLog
import it.persoft.lunaultra.protocol.LunaMessages
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sign

/**
 * Pilota il gimbal e mantiene la posizione corrente.
 *
 * Due strade, a seconda del firmware. Dove la camera conosce le azioni 5 e 6 di
 * `GIMBAL_CONTROL` la posizione si **legge** (GET_ANGLE) e gli scatti fotografici ci vanno
 * **a gradi** (SET_ANGLE): è [absolute]. Dove non le conosce la posizione è una stima, per
 * dead reckoning, integrando le velocità comandate — sufficiente a memorizzare i waypoint e a
 * ripercorrerli in modo ripetibile. Ogni lettura vera passa da [onCameraPosition] e sostituisce
 * la stima.
 */
class GimbalController(
    private val commands: LunaCommands,
    private val settings: StateFlow<AppSettings>,
    private val calibration: StateFlow<GimbalCalibrationProfile>,
    private val log: EventLog,
    private val scope: CoroutineScope,
    /** Se il gimbal dorme, secondo l'ultima notifica 8302. */
    private val gimbalAsleep: () -> Boolean = { false },
) {

    private val _position = MutableStateFlow(PtzState())
    val position: StateFlow<PtzState> = _position

    private var jogJob: Job? = null

    /**
     * Direzione richiesta dal comando manuale, letta a ogni tick dal ciclo di invio.
     *
     * È volatile perché la scrive il thread della UI (il dito sulla levetta) e la legge la
     * coroutine che parla con la camera. Tenerla fuori dal ciclo è ciò che permette di cambiare
     * direzione senza interromperlo: una levetta analogica cambia valore a ogni frazione di
     * secondo, e riavviare il ciclo ogni volta manderebbe alla camera raffiche di avvii.
     */
    @Volatile
    private var jogPan = 0f

    @Volatile
    private var jogTilt = 0f

    private val _moving = MutableStateFlow(false)
    val moving: StateFlow<Boolean> = _moving

    /**
     * Lato in cui l'app **crede** di essere: falso fronte, vero selfie.
     *
     * È una convinzione, non una lettura: la camera non pubblica il lato in nessuna notifica
     * decodificata finora, e chi gira il gimbal dallo schermo della camera lo cambia senza che
     * l'app lo sappia. Serve a dare uno stato al pulsante, non a decidere dei movimenti.
     */
    private val _selfieEngaged = MutableStateFlow(false)
    val selfieEngaged: StateFlow<Boolean> = _selfieEngaged

    /**
     * Profilo temporaneo che scavalca quello salvato.
     *
     * Durante la calibrazione il profilo definitivo non è ancora sul disco, ma quello parziale
     * è già molto meglio del ripiego a 30°/s: passarglielo evita che il ritorno a casa usi
     * numeri di prima approssimazione mentre in memoria ce ne sono di misurati.
     */
    @Volatile
    private var overrideProfile: GimbalCalibrationProfile? = null

    private fun activeProfile(): GimbalCalibrationProfile = overrideProfile ?: calibration.value

    /** Ultimo vettore realmente consegnato alla camera, per integrare il tempo reale. */
    private var appliedPanPercent = 0f
    private var appliedTiltPercent = 0f
    private var appliedSinceNanos = 0L

    /** Accumulatori per velocità medie inferiori all'1%, non rappresentabili dal protocollo. */
    private var panDutyAccumulator = 0f
    private var tiltDutyAccumulator = 0f

    /**
     * Se la camera sa dire dove si trova il gimbal e andarci da sola: null finché non l'abbiamo
     * chiesto, poi vero o falso. Si riazzera a ogni connessione, perché la camera dall'altra
     * parte può essere stata aggiornata nel frattempo.
     */
    private val _absolute = MutableStateFlow<Boolean?>(null)
    val absolute: StateFlow<Boolean?> = _absolute

    /** Aggiorna la stima con un dato reale letto dalla camera. */
    fun onCameraPosition(state: PtzState) {
        _position.value = state
        appliedSinceNanos = System.nanoTime()
    }

    /** Da chiamare a ogni nuova connessione: il firmware dall'altra parte può essere cambiato. */
    fun forgetAbsolute() {
        _absolute.value = null
    }

    /**
     * Chiede alla camera dove si trova il gimbal e aggiorna la posizione; null se non lo sa.
     *
     * La prima risposta decide anche [absolute]: un corpo con gli angoli vuol dire firmware che
     * conosce GET_ANGLE, un corpo vuoto vuol dire che non la conosce — i firmware vecchi
     * rispondono `200` vuoto a qualunque azione. Un timeout non decide niente: può essere la
     * rete, e si richiede alla volta dopo.
     */
    suspend fun readAngle(silent: Boolean = true): PtzState? {
        val angle = commands.gimbalGetAngle(silent).getOrElse { return null }
        if (angle == null) {
            if (_absolute.value == null) {
                _absolute.value = false
                log.info(
                    "Il gimbal non dice dove si trova",
                    "La camera risponde a GET_ANGLE senza angoli: questo firmware non la conosce. " +
                        "Si resta sulla navigazione a stima.",
                )
            }
            return null
        }
        val state = appFrame(angle)
        if (_absolute.value != true) {
            _absolute.value = true
            log.info(
                "Il gimbal dice dove si trova",
                "GET_ANGLE risponde: pan %.1f° · tilt %.1f°. Da qui gli scatti fotografici vanno a gradi."
                    .format(state.pan, state.tilt),
            )
        }
        onCameraPosition(state)
        return state
    }

    /**
     * Ferma il gimbal e dice dove si è fermato: è la posizione da salvare in un punto.
     *
     * Dove la camera sa dirlo si legge da lei, e si aspetta che due letture di fila coincidano:
     * dopo lo stop la testa scorre ancora per qualche decimo di secondo. Altrove resta la stima,
     * e `fromCamera` falso lo dice a chi salva.
     */
    suspend fun settledPosition(): PtzState {
        stop()
        if (!absoluteAvailable()) return _position.value
        var last = readAngle() ?: return _position.value
        repeat(SETTLE_READINGS) {
            delay(ANGLE_POLL_MS)
            val now = readAngle() ?: return last
            val moved = max(abs(now.pan - last.pan), abs(now.tilt - last.tilt))
            last = now
            if (moved <= STILL_THRESHOLD_DEG) return now
        }
        return last
    }

    /** Vero se la camera sa andare a un angolo; alla prima domanda lo chiede a lei. */
    suspend fun absoluteAvailable(): Boolean {
        if (_absolute.value == null) readAngle()
        return _absolute.value == true
    }

    /** L'angolo della camera nel sistema dell'app: pan srotolato oltre ±180°, versi come la levetta. */
    private fun appFrame(angle: LunaMessages.GimbalAngle): PtzState {
        val cfg = settings.value.gimbal
        return PtzState(
            pan = applySign(panFromCameraYaw(angle.yawDeg), cfg.invertPan),
            tilt = applySign(angle.pitchDeg, cfg.invertTilt),
            fromCamera = true,
            lastUpdateMs = System.currentTimeMillis(),
        )
    }

    private fun applySign(value: Float, invert: Boolean): Float = if (invert) -value else value

    /**
     * Porta il gimbal a [targetPan]/[targetTilt] col comando di posizione della camera, e
     * aspetta di vederlo arrivare rileggendo l'angolo. Restituisce la posa letta all'arrivo.
     *
     * Il bersaglio lo raggiunge la camera da sola, alla sua velocità piena: niente curva di
     * velocità, niente taratura, niente stima. Un bersaglio fuori corsa — un tilt sotto il fine
     * corsa, per esempio — la camera lo accetta e si ferma dove può: lì il gimbal smette di
     * muoversi senza arrivare, e si restituisce la posa vera, con un avviso. È quella che va
     * scritta accanto alla foto, non il bersaglio.
     */
    suspend fun moveToAngle(
        targetPan: Float,
        targetTilt: Float,
        /** Il bersaglio sta apposta oltre la corsa (la misura dei fine corsa): fermarsi prima non è un avviso. */
        expectStop: Boolean = false,
    ): Result<PtzState> {
        ensureAwake()
        val first = moveToAngleOnce(targetPan, targetTilt, expectStop)
        if (first.exceptionOrNull() !is GimbalNotMovingException) return first
        // Addormentato senza che la notifica sia arrivata: la camera risponde e rilegge
        // l'ultimo angolo, ma la testa non si muove. Svegliato, il comando funziona.
        wake(first.exceptionOrNull()?.message ?: "il gimbal non si è mosso")
        return moveToAngleOnce(targetPan, targetTilt, expectStop)
    }

    /** Se l'ultima notifica 8302 dice che il gimbal dorme, lo sveglia. A vuoto se è sveglio. */
    suspend fun ensureAwake() {
        if (gimbalAsleep()) wake("la camera dice che il gimbal dorme")
    }

    /** Sveglia il gimbal e aspetta che finisca di rimettersi in posa: prima, i comandi vanno persi. */
    private suspend fun wake(reason: String) {
        log.info("Sveglio il gimbal", "$reason: comando 118 «mirino», poi %.1f s di attesa.".format(WAKE_SETTLE_MS / 1000f))
        commands.wakeGimbal().onFailure { log.warn("Risveglio del gimbal non inviato", it.message) }
        delay(WAKE_SETTLE_MS)
    }

    private class GimbalNotMovingException(message: String) : IllegalStateException(message)

    private suspend fun moveToAngleOnce(targetPan: Float, targetTilt: Float, expectStop: Boolean): Result<PtzState> {
        stop()
        val cfg = settings.value.gimbal
        val yaw = cameraYawFromPan(applySign(targetPan, cfg.invertPan))
        val pitch = applySign(targetTilt, cfg.invertTilt)
        val accepted = commands.gimbalSetAngle(pitch, yaw).getOrElse { return Result.failure(it) }
            ?: return Result.failure(
                IllegalStateException("La camera ha rifiutato l'angolo pan %.1f° · tilt %.1f°".format(targetPan, targetTilt)),
            )
        val start = appFrame(accepted)
        val distance = max(abs(targetPan - start.pan), abs(targetTilt - start.tilt))
        val timeoutMs = (distance / ABSOLUTE_SLOWEST_DEG_PER_SEC * 1000f).toLong() + ABSOLUTE_TIMEOUT_MARGIN_MS
        val startedAt = System.nanoTime()
        var last = start
        var stillSinceMs = 0L
        while (true) {
            delay(ANGLE_POLL_MS)
            val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L
            val angle = commands.gimbalGetAngle(silent = true).getOrNull()
            if (angle != null) {
                val now = appFrame(angle)
                onCameraPosition(now)
                val panError = abs(now.pan - targetPan)
                val tiltError = abs(now.tilt - targetTilt)
                if (angle.settled && panError <= ARRIVAL_TOLERANCE_DEG && tiltError <= ARRIVAL_TOLERANCE_DEG) {
                    return Result.success(now)
                }
                val moved = max(abs(now.pan - last.pan), abs(now.tilt - last.tilt))
                last = now
                if (moved > STILL_THRESHOLD_DEG || elapsedMs < STALL_GRACE_MS) {
                    stillSinceMs = elapsedMs
                } else if (elapsedMs - stillSinceMs >= STALL_WINDOW_MS) {
                    // Fermo, e non arrivato. Se ha fatto strada verso il bersaglio si è fermato
                    // su un fine corsa; se no non è partito affatto — addormentato, di solito,
                    // con la camera che rilegge un angolo che trema di qualche decimo.
                    val progress = distance - max(panError, tiltError)
                    if (distance > MIN_PROGRESS_DEG && progress < max(MIN_PROGRESS_DEG, distance * MIN_PROGRESS_FRACTION)) {
                        return Result.failure(
                            GimbalNotMovingException(
                                "La camera ha accettato l'angolo pan %.1f° · tilt %.1f° ma il gimbal non si è mosso"
                                    .format(targetPan, targetTilt),
                            ),
                        )
                    }
                    if (!expectStop) log.warn(
                        "Gimbal fermo prima del bersaglio",
                        ("Chiesto pan %.1f° · tilt %.1f°, fermo a pan %.1f° · tilt %.1f°: fuori dalla corsa " +
                            "di questa camera. Lo scatto si fa lì, e l'angolo scritto è quello vero.")
                            .format(targetPan, targetTilt, now.pan, now.tilt),
                    )
                    return Result.success(now)
                }
            }
            if (elapsedMs > timeoutMs) {
                return Result.failure(
                    IllegalStateException(
                        "Il gimbal non è arrivato a pan %.1f° · tilt %.1f° entro %.1f s (ultima lettura %.1f° · %.1f°)"
                            .format(targetPan, targetTilt, timeoutMs / 1000f, last.pan, last.tilt),
                    ),
                )
            }
        }
    }

    /** Azzera/forza la posizione stimata (usato quando la camera non espone il PTZ). */
    fun setEstimated(pan: Float, tilt: Float) {
        integrateAppliedUntilNow()
        _position.value = _position.value.copy(
            pan = pan,
            tilt = tilt,
            fromCamera = false,
            lastUpdateMs = System.currentTimeMillis(),
        )
        appliedSinceNanos = System.nanoTime()
    }

    /** Movimento manuale continuo: direzioni in [-1, 1]. Va fermato con [stop]. */
    fun startJog(panDirection: Float, tiltDirection: Float) = setJog(panDirection, tiltDirection)

    /**
     * Cambia la direzione del movimento manuale, avviando il ciclo di comandi se è fermo.
     *
     * Le direzioni sono in [-1, 1] su entrambi gli assi e valgono insieme: la levetta analogica
     * manda una diagonale, la croce direzionale un asse solo. Va fermato con [stop].
     */
    fun setJog(panDirection: Float, tiltDirection: Float) {
        jogPan = panDirection.coerceIn(-1f, 1f)
        jogTilt = tiltDirection.coerceIn(-1f, 1f)
        _moving.value = jogPan != 0f || jogTilt != 0f
        if (jogJob?.isActive != true) startJogLoop()
    }

    private fun startJogLoop() {
        jogJob?.cancel()
        jogJob = scope.launch {
            while (isActive) {
                // Velocità e cadenza si rileggono a ogni giro: il cursore della velocità deve
                // avere effetto mentre il gimbal si muove, non al movimento successivo.
                val cfg = settings.value.gimbal
                val rateHz = cfg.commandRateHz.coerceIn(1, 50)
                val periodMs = (1000L / rateHz).coerceAtLeast(20L)
                // Il cursore non può chiedere più del comando più veloce misurato: sulla Luna
                // Ultra il 100 muove meno del 90, quindi portare il cursore a fondo corsa
                // rallenterebbe il gimbal invece di accelerarlo.
                val profile = activeProfile()
                val requested = cfg.manualSpeedPercent.coerceIn(1, 100)
                val panCeiling = if (profile.isValid) profile.fastestCommandPercent(true) else 100
                val tiltCeiling = if (profile.isValid) profile.fastestCommandPercent(false) else 100
                val panPercent = jogPan * min(requested, panCeiling) / 100f
                val tiltPercent = jogTilt * min(requested, tiltCeiling) / 100f
                sendVelocity(panPercent, tiltPercent)
                    .onFailure {
                        log.error("Movimento gimbal non riuscito: ${it.message}")
                        _moving.value = false
                        return@launch
                    }
                delay(periodMs)
            }
        }
    }

    /**
     * Stop del movimento manuale e stop di emergenza.
     *
     * Insta360Linker mantiene quattro vettori nulli dopo il rilascio: ripeterli evita che un
     * singolo pacchetto perso lasci il gimbal in movimento.
     */
    suspend fun stop() {
        jogPan = 0f
        jogTilt = 0f
        jogJob?.cancel()
        jogJob = null
        _moving.value = false
        integrateAppliedUntilNow()
        repeat(STOP_VECTOR_REPETITIONS) { index ->
            commands.gimbalStop().onFailure {
                log.warn("Stop gimbal non inviato: ${it.message}")
                return
            }
            if (index == 0) {
                appliedPanPercent = 0f
                appliedTiltPercent = 0f
                appliedSinceNanos = System.nanoTime()
            }
            if (index < STOP_VECTOR_REPETITIONS - 1) delay(STOP_VECTOR_INTERVAL_MS)
        }
    }

    /**
     * Ricentra con il comando del firmware; non simula il ritorno integrando impulsi.
     *
     * Attenzione a cosa vuol dire "centro": è il centro **del lato in cui la camera si trova
     * adesso**, non uno zero assoluto. Dal fronte ricentra sul fronte, dal selfie ricentra sul
     * selfie — misurato sulla camera. Quindi questo comando raddrizza l'inquadratura, non
     * stabilisce da che parte si guarda: per quello c'è [selfieTurn], che è un interruttore.
     */
    suspend fun recenter(): Result<Unit> {
        stop()
        val landing = recenterLandsAtPan(_position.value.pan)
        val result = commands.gimbalBackCenter()
        if (result.isSuccess) {
            appliedPanPercent = 0f
            appliedTiltPercent = 0f
            appliedSinceNanos = System.nanoTime()
            // Il lato non si deduce dal nulla, ma un ricentraggio oltre il confine lo mette
            // nel selfie di sicuro: quello si può alzare. Abbassarlo resta compito di chi
            // commuta apposta, perché nel lato selfie l'app conta il pan da 0 lo stesso.
            if (landing != 0f) {
                _selfieEngaged.value = true
                log.warn(
                    "Ricentraggio dal lato selfie",
                    ("Il pan era a %.0f°, oltre i %.0f° che separano il fronte dal selfie: " +
                        "il ricentraggio va a %.0f°, non a zero. Per lo zero di accensione serve " +
                        "prima riportarsi entro mezzo giro dal fronte.")
                        .format(_position.value.pan, SIDE_BOUNDARY_DEG, landing),
                )
            }
        }
        return result
    }

    /**
     * Commuta fra fronte e selfie: l'inquadratura passa dall'altra parte.
     *
     * Con l'azione nativa (la 3, misurata sulla camera) è un interruttore: una pressione gira,
     * un'altra torna. Prima di girare **ricentra**, se non siamo già al centro: il ricentraggio
     * è relativo al lato, quindi partire dal centro è l'unico modo di sapere dove si finisce —
     * al centro dell'altro lato, cioè a 0°/0° del nuovo riferimento. Senza questo passo la
     * posizione stimata dopo un mezzo giro sarebbe un numero inventato.
     *
     * Senza azione nativa (codice 0) ruota di `selfieTurnDeg` con il profilo di calibrazione,
     * scegliendo il verso che resta dentro i fine corsa: a +235°/-57° i due versi non sono
     * intercambiabili, e girare dalla parte sbagliata finisce contro il limite a metà strada.
     */
    suspend fun selfieTurn(): Result<Unit> {
        val cfg = settings.value.gimbal
        if (cfg.selfieActionCode > 0) {
            integrateAppliedUntilNow()
            val current = _position.value
            if (abs(current.pan) > SELFIE_CENTER_TOLERANCE_DEG || abs(current.tilt) > SELFIE_CENTER_TOLERANCE_DEG) {
                // Ricentrare oltre il confine dei 90° porta al selfie, non allo zero: da lì
                // l'interruttore partirebbe dal lato sbagliato. Si torna dentro il confine
                // prima, che è l'unico modo di sapere da dove si commuta.
                returnToBootZero().getOrElse { return Result.failure(it) }
            }
            stop()
            val result = commands.gimbalAction(cfg.selfieActionCode)
            if (result.isSuccess) {
                delay(RECENTER_SETTLE_MS)
                // Dove la camera lo dice, il lato selfie è a 180°, non a uno zero nuovo.
                if (_absolute.value != true || readAngle() == null) setEstimated(0f, 0f)
                _selfieEngaged.value = !_selfieEngaged.value
            }
            return result
        }
        integrateAppliedUntilNow()
        val current = _position.value
        val limits = panTravelLimits()
        val target = selfiePanTarget(current.pan, cfg.selfieTurnDeg, limits.first, limits.second)
        if (abs(target - current.pan) < MIN_SELFIE_TURN_DEG) {
            return Result.failure(
                IllegalStateException(
                    "Non c'è corsa per il mezzo giro: il pan è a %.0f° e il limite è %.0f°"
                        .format(current.pan, if (target >= current.pan) limits.second else limits.first),
                ),
            )
        }
        val moved = moveToPosition(target, current.tilt)
        if (moved.isSuccess) _selfieEngaged.value = !_selfieEngaged.value
        return moved
    }

    /**
     * Riporta la camera allo zero di accensione: quello vero, non quello del lato corrente.
     *
     * Il ragionamento è tutto qui. Il gimbal ha due posizioni di riposo — il fronte a 0°, dove
     * si accende, e il selfie a 180° — e il ricentraggio va nella più vicina delle due. Il
     * confine sta a metà strada, cioè a 90°: dentro quell'angolo il ricentraggio è uno zero,
     * fuori è un mezzo giro. E la corsa del pan arriva a +235°, quindi il fuori esiste
     * eccome — è tutta la parte destra della corsa.
     *
     * Quindi non si ricentra e basta: prima si torna dentro il confine usando la curva
     * misurata, e solo da lì si ricentra. È l'unico ordine che funziona sempre, e non ha
     * bisogno di sapere in che lato si crede di essere: la posizione stimata basta, e anche
     * se fosse sbagliata di qualche decina di gradi il margine fino ai 90° la assorbe.
     */
    suspend fun returnToBootZero(): Result<Unit> {
        if (absoluteAvailable()) {
            // Con gli angoli veri lo zero di accensione è un punto come un altro: la camera ci
            // va da sola, da qualunque lato si trovi, senza passare dal ricentraggio.
            val reached = moveToAngle(0f, 0f)
            if (reached.isSuccess) {
                _selfieEngaged.value = false
                log.info("Gimbal riportato allo zero di accensione", "A gradi, col comando di posizione della camera.")
                return Result.success(Unit)
            }
            log.warn("Zero a gradi non riuscito, ripiego sul ricentraggio", reached.exceptionOrNull()?.message)
        }
        integrateAppliedUntilNow()
        val current = _position.value
        if (abs(recenterLandsAtPan(current.pan)) > 0f) {
            log.info(
                "Rientro dal lato selfie prima di ricentrare",
                ("Il pan è a %.0f°, oltre i %.0f° che separano il fronte dal selfie: ricentrare " +
                    "da qui porterebbe a %.0f°. Prima torno entro il confine con la curva misurata.")
                    .format(current.pan, SIDE_BOUNDARY_DEG, recenterLandsAtPan(current.pan)),
            )
            moveToPosition(0f, current.tilt).getOrElse { return Result.failure(it) }
            delay(RECENTER_SETTLE_MS)
        }
        val result = recenter()
        if (result.isSuccess) {
            delay(RECENTER_SETTLE_MS)
            setEstimated(0f, 0f)
            _selfieEngaged.value = false
            log.info(
                "Gimbal riportato allo zero di accensione",
                "Rientrato entro mezzo giro dal fronte e poi ricentrato: da lì il centro è lo zero.",
            )
        }
        return result
    }

    /** Fine corsa del pan: quelli misurati se la calibrazione è valida, altrimenti gli ufficiali. */
    private fun panTravelLimits(): Pair<Float, Float> {
        val measured = calibration.value.panLimits
        if (measured.isValid) return measured.minimumDeg to measured.maximumDeg
        val cfg = settings.value.gimbal
        return cfg.panMinDeg to cfg.panMaxDeg
    }

    /**
     * Porta il gimbal verso [targetPan]/[targetTilt] nell'arco di [stepSeconds], calcolando la
     * velocità necessaria a coprire l'errore residuo nel tempo del tick.
     *
     * È la strada degli avvicinamenti lenti, che il comando di posizione della camera non sa
     * fare: quello va sempre alla velocità piena. Quello che si registra passa da [followPath].
     */
    suspend fun driveTo(targetPan: Float, targetTilt: Float, stepSeconds: Float): Result<Unit> {
        integrateAppliedUntilNow()
        val current = _position.value
        val dt = stepSeconds.coerceAtLeast(0.02f)
        val panMaximum = maximumAngularSpeed(panAxis = true)
        val tiltMaximum = maximumAngularSpeed(panAxis = false)
        val panSpeed = clampSpeed((targetPan - current.pan) / dt, panMaximum)
        val tiltSpeed = clampSpeed((targetTilt - current.tilt) / dt, tiltMaximum)
        val panFraction = if (panMaximum > 0f) panSpeed / panMaximum else 0f
        val tiltFraction = if (tiltMaximum > 0f) tiltSpeed / tiltMaximum else 0f
        val panCommand = commandForRequestedFraction(panFraction, panAxis = true)
        val tiltCommand = commandForRequestedFraction(tiltFraction, panAxis = false)
        return sendVelocity(panCommand, tiltCommand)
    }

    /**
     * Percorre [pathAt] per [durationSeconds], fluido: è il movimento che finisce nel video.
     *
     * I comandi li sceglie [PathFollower]. Se la camera sa dire dove si trova glielo si chiede di
     * continuo, senza fermare i comandi: la stima fra una lettura e l'altra non fa in tempo a
     * scivolare, e il tratto finisce dove deve invece che qualche grado prima.
     */
    suspend fun followPath(
        durationSeconds: Float,
        pathAt: (seconds: Float) -> Pair<Float, Float>,
        onTick: (elapsedSeconds: Float) -> Unit = {},
    ): Result<Unit> = coroutineScope {
        val periodMs = (1000L / settings.value.gimbal.commandRateHz.coerceIn(MIN_PATH_RATE_HZ, 50)).coerceAtLeast(20L)
        val follower = PathFollower(pathAt, periodMs / 1000f, commandRates(panAxis = true), commandRates(panAxis = false))
        // Quanto la camera dice di essere lontana dalla stima; lo consuma il ciclo qui sotto.
        val drift = java.util.concurrent.atomic.AtomicReference<Pair<Float, Float>?>(null)
        val reader = if (_absolute.value == true) {
            launch {
                while (isActive) {
                    val expected = _position.value
                    commands.gimbalGetAngle(silent = true).getOrNull()?.let { angle ->
                        val real = appFrame(angle)
                        drift.set(real.pan - expected.pan to real.tilt - expected.tilt)
                    }
                    delay(PATH_READING_MS)
                }
            }
        } else null

        val startedAt = System.nanoTime()
        var lastElapsed = 0f
        var tick = 0L
        var outcome: Result<Unit> = Result.success(Unit)
        try {
            while (isActive) {
                val elapsed = ((System.nanoTime() - startedAt) / 1_000_000_000.0).toFloat()
                if (elapsed >= durationSeconds) break
                integrateAppliedUntilNow()
                drift.getAndSet(null)?.let { (pan, tilt) ->
                    _position.value = _position.value.let { it.copy(pan = it.pan + pan, tilt = it.tilt + tilt) }
                }
                val current = _position.value
                val (pan, tilt) = follower.step(elapsed, elapsed - lastElapsed, current.pan, current.tilt)
                lastElapsed = elapsed
                // Un comando perso non ferma la ripresa: quello dopo arriva fra un istante.
                sendVelocity(pan / 100f, tilt / 100f).onFailure { outcome = Result.failure(it) }
                onTick(elapsed)
                tick++
                // A orario, non «fra un periodo»: così il tempo speso qui non allunga il passo.
                delay((tick * periodMs - (System.nanoTime() - startedAt) / 1_000_000L).coerceAtLeast(1L))
            }
        } finally {
            reader?.cancel()
        }
        outcome
    }

    /** I gradi al secondo di ogni comando intero, da zero al più veloce misurato. */
    private fun commandRates(panAxis: Boolean): FloatArray {
        val profile = activeProfile()
        val top = (if (profile.isValid) profile.fastestCommandPercent(panAxis) else 100)
            .coerceAtMost(GimbalCalibrationProfile.MASSIMA_INTENSITA_COMANDO)
        val full = maximumAngularSpeed(panAxis)
        return FloatArray(top + 1) { command -> abs(profile.motionFraction(command / 100f, panAxis)) * full }
    }

    /** Tempo minimo stimato per raggiungere un punto, considerando entrambi gli assi. */
    fun estimatedTravelSeconds(targetPan: Float, targetTilt: Float): Float {
        integrateAppliedUntilNow()
        val current = _position.value
        val panMaximum = maximumAngularSpeed(panAxis = true)
        val tiltMaximum = maximumAngularSpeed(panAxis = false)
        val panSeconds = if (panMaximum > 0f) {
            abs(targetPan - current.pan) / panMaximum
        } else 0f
        val tiltSeconds = if (tiltMaximum > 0f) {
            abs(targetTilt - current.tilt) / tiltMaximum
        } else 0f
        return max(panSeconds, tiltSeconds)
    }

    /**
     * Raggiunge una posizione senza il vecchio limite fisso di due/tre secondi.
     *
     * La durata cresce con la distanza: era il limite fisso a lasciare il punto iniziale
     * spostato verso destra quando il ritorno dal punto 2 richiedeva più di circa 60°.
     */
    suspend fun moveToPosition(
        targetPan: Float,
        targetTilt: Float,
        minimumSeconds: Float = 0f,
        tickHz: Int = POSITION_TICK_HZ,
        /** Profilo da usare al posto di quello salvato: serve alla calibrazione in corso. */
        profileOverride: GimbalCalibrationProfile? = null,
    ): Result<Unit> {
        stop()
        // Dove la camera sa dire dove si trova, non si parte da una stima.
        if (profileOverride == null && absoluteAvailable()) {
            ensureAwake()
            readAngle()
        }
        val previous = overrideProfile
        overrideProfile = profileOverride
        val moved = try {
            moveToPositionInternal(targetPan, targetTilt, minimumSeconds, tickHz)
        } finally {
            overrideProfile = previous
        }
        // La corsa a velocità dà il tempo voluto; l'arrivo esatto lo dà la camera, quando sa
        // farlo. Non durante la calibrazione, che misura proprio la corsa a velocità.
        if (moved.isSuccess && profileOverride == null && absoluteAvailable()) {
            moveToAngle(targetPan, targetTilt)
                .onFailure { log.warn("Rifinitura a gradi non riuscita", it.message) }
        }
        return moved
    }

    private suspend fun moveToPositionInternal(
        targetPan: Float,
        targetTilt: Float,
        minimumSeconds: Float,
        tickHz: Int,
    ): Result<Unit> {
        val travel = max(minimumSeconds, estimatedTravelSeconds(targetPan, targetTilt))
        val duration = travel * POSITION_TIME_MARGIN + POSITION_SETTLE_MARGIN_SECONDS
        val rate = tickHz.coerceIn(1, 50)
        val steps = ceil(duration * rate).toInt().coerceIn(1, MAX_POSITION_STEPS)
        val stepSeconds = duration / steps
        repeat(steps) {
            val result = driveTo(targetPan, targetTilt, stepSeconds)
            if (result.isFailure) {
                stop()
                return result
            }
            delay((stepSeconds * 1000f).toLong().coerceAtLeast(20L))
        }
        stop()
        return Result.success(Unit)
    }

    /**
     * Spostamento fra fotografie: comando più veloce sull'asse ancora lontano, e stop appena
     * entra nella tolleranza. Riduce al minimo il tempo fra due scatti; video e timelapse
     * continuano invece a ricavare dalla durata la velocità più bassa sufficiente.
     *
     * «Più veloce» viene dalla curva misurata, non dal numero 100. Sulla Luna Ultra il comando
     * 100 muove circa 11 °/s mentre il 90 ne fa 57: mandare 100 credendo di andare al massimo
     * significa percorrere un quarto della strada nel tempo previsto e fermarsi lì — che è
     * esattamente perché una panoramica sembrava non muovere la camera.
     */
    suspend fun moveToPositionAtMaximum(targetPan: Float, targetTilt: Float): Result<Unit> {
        if (absoluteAvailable()) {
            // A gradi, quando la camera lo sa fare: è la strada per cui non serve taratura.
            // Se rifiuta, si ripiega sulla velocità invece di perdere lo scatto.
            val reached = moveToAngle(targetPan, targetTilt)
            if (reached.isSuccess) return Result.success(Unit)
            log.warn(
                "Spostamento a gradi non riuscito, ripiego sulla velocità",
                reached.exceptionOrNull()?.message,
            )
        }
        stop()
        val cfg = settings.value.gimbal
        val profile = activeProfile()
        val panFull = if (profile.isValid) profile.fastestCommandPercent(true) / 100f else 1f
        val tiltFull = if (profile.isValid) profile.fastestCommandPercent(false) / 100f else 1f
        val periodMs = (1000L / cfg.commandRateHz.coerceIn(1, 50)).coerceAtLeast(20L)
        val panTolerance = (maximumAngularSpeed(true) * periodMs / 1000f).coerceAtLeast(0.35f)
        val tiltTolerance = (maximumAngularSpeed(false) * periodMs / 1000f).coerceAtLeast(0.35f)
        val timeoutMs = ((estimatedTravelSeconds(targetPan, targetTilt) * 1_600f) + 1_200f)
            .toLong().coerceAtLeast(1_500L)
        val startedAt = System.nanoTime()
        while ((System.nanoTime() - startedAt) / 1_000_000L < timeoutMs) {
            integrateAppliedUntilNow()
            val current = _position.value
            val panError = targetPan - current.pan
            val tiltError = targetTilt - current.tilt
            val panCommand = if (abs(panError) <= panTolerance) 0f else sign(panError) * panFull
            val tiltCommand = if (abs(tiltError) <= tiltTolerance) 0f else sign(tiltError) * tiltFull
            if (panCommand == 0f && tiltCommand == 0f) {
                stop()
                return Result.success(Unit)
            }
            val sent = sendVelocity(panCommand, tiltCommand)
            if (sent.isFailure) {
                stop()
                return sent
            }
            delay(periodMs)
        }
        stop()
        return Result.failure(IllegalStateException("Tempo massimo di spostamento fotografico superato"))
    }

    /**
     * Piccolo impulso a velocità controllata usato dal riallineamento fotografico.
     *
     * Non passa dalla velocità della levetta manuale: la correzione deve essere ripetibile e
     * abbastanza lenta da poter essere misurata nel fotogramma successivo. Ogni impulso parte
     * e termina con vettori nulli, evitando che una correzione resti attiva oltre il previsto.
     */
    suspend fun correctionPulse(
        panPercent: Float,
        tiltPercent: Float,
        durationMs: Long,
    ): Result<Unit> {
        return velocityPulse(panPercent, tiltPercent, durationMs, VISUAL_MAX_SPEED, 600L)
    }

    /** Impulso esteso 1..100% usato esclusivamente per costruire la curva di calibrazione. */
    suspend fun calibrationPulse(
        panPercent: Float,
        tiltPercent: Float,
        durationMs: Long,
    ): Result<Unit> = velocityPulse(panPercent, tiltPercent, durationMs, 1f, 5_000L)

    private suspend fun velocityPulse(
        panPercent: Float,
        tiltPercent: Float,
        durationMs: Long,
        maxCommand: Float,
        maxDurationMs: Long,
    ): Result<Unit> {
        stop()
        val duration = durationMs.coerceIn(60L, maxDurationMs)
        val periodMs = (1000L / settings.value.gimbal.commandRateHz.coerceIn(1, 50)).coerceAtLeast(20L)
        val startedAt = System.nanoTime()
        do {
            val sent = sendVelocity(
                panPercent.coerceIn(-maxCommand, maxCommand),
                tiltPercent.coerceIn(-maxCommand, maxCommand),
            )
            if (sent.isFailure) {
                stop()
                return sent
            }
            delay(periodMs)
        } while ((System.nanoTime() - startedAt) / 1_000_000L < duration)
        stop()
        return Result.success(Unit)
    }

    private suspend fun sendVelocity(panPercent: Float, tiltPercent: Float): Result<Unit> {
        integrateAppliedUntilNow()
        val result = commands.gimbalVelocity(panPercent, tiltPercent)
        if (result.isSuccess) {
            // Quello che è partito davvero, che è intero: tenere qui il numero con la virgola
            // faceva credere alla stima una velocità che la camera non aveva mai ricevuto.
            appliedPanPercent = (panPercent * 100f).roundToInt() / 100f
            appliedTiltPercent = (tiltPercent * 100f).roundToInt() / 100f
            appliedSinceNanos = System.nanoTime()
        }
        return result
    }

    private fun clampSpeed(requested: Float, max: Float): Float {
        if (max <= 0f) return 0f
        return if (abs(requested) > max) max * sign(requested) else requested
    }

    /** Preferisce la velocità in gradi/s misurata sulla corsa completa; usa la stima solo prima della calibrazione. */
    private fun maximumAngularSpeed(panAxis: Boolean): Float {
        val profile = activeProfile()
        val measured = profile.maxAngularRate(panAxis)
        if (profile.isValid && measured > 0f) return measured
        val fallback = settings.value.gimbal
        return if (panAxis) fallback.maxPanSpeedDegPerSec else fallback.maxTiltSpeedDegPerSec
    }

    /**
     * Il comando camera è intero: 0%, 1%, 2%… Per richieste inferiori all'1% usa pulse-density
     * modulation fra 1% e stop, ottenendo sul lungo periodo la velocità media richiesta.
     */
    private fun commandForRequestedFraction(desiredFraction: Float, panAxis: Boolean): Float {
        if (desiredFraction == 0f) {
            if (panAxis) panDutyAccumulator = 0f else tiltDutyAccumulator = 0f
            return 0f
        }
        val profile = activeProfile()
        if (!profile.isValid) return desiredFraction.coerceIn(-1f, 1f)
        val minimumMotion = abs(profile.motionFraction(MIN_PROTOCOL_COMMAND, panAxis))
        if (minimumMotion <= 0f || abs(desiredFraction) >= minimumMotion) {
            return profile.commandForMotionFraction(desiredFraction, panAxis)
        }
        val increment = (abs(desiredFraction) / minimumMotion).coerceIn(0f, 1f)
        val accumulated = (if (panAxis) panDutyAccumulator else tiltDutyAccumulator) + increment
        return if (accumulated >= 1f) {
            if (panAxis) panDutyAccumulator = accumulated - 1f else tiltDutyAccumulator = accumulated - 1f
            MIN_PROTOCOL_COMMAND * sign(desiredFraction)
        } else {
            if (panAxis) panDutyAccumulator = accumulated else tiltDutyAccumulator = accumulated
            0f
        }
    }

    /** Dead reckoning: integra la velocità comandata nella posizione stimata. */
    private fun integrate(panPercent: Float, tiltPercent: Float, dtSeconds: Float) {
        val profile = activeProfile()
        val cfg = settings.value.gimbal
        val current = _position.value
        val panMotion = profile.motionFraction(panPercent, panAxis = true)
        val tiltMotion = profile.motionFraction(tiltPercent, panAxis = false)
        val panLimits = profile.panLimits.takeIf { profile.isValid }
        val tiltLimits = profile.tiltLimits.takeIf { profile.isValid }
        val pan = (current.pan + panMotion * maximumAngularSpeed(true) * dtSeconds)
            .coerceIn(panLimits?.minimumDeg ?: cfg.panMinDeg, panLimits?.maximumDeg ?: cfg.panMaxDeg)
        val tilt = (current.tilt + tiltMotion * maximumAngularSpeed(false) * dtSeconds)
            .coerceIn(tiltLimits?.minimumDeg ?: cfg.tiltMinDeg, tiltLimits?.maximumDeg ?: cfg.tiltMaxDeg)
        // Il flag fromCamera resta a false: verrà rialzato dal prossimo dato reale della camera.
        _position.value = current.copy(
            pan = pan,
            tilt = tilt,
            fromCamera = false,
            lastUpdateMs = System.currentTimeMillis(),
        )
    }

    /**
     * Integra quanto il comando precedente è rimasto davvero attivo, non il periodo teorico.
     * Latenza TCP e scheduler altrimenti si accumulavano e spostavano i waypoint.
     */
    private fun integrateAppliedUntilNow(nowNanos: Long = System.nanoTime()) {
        val since = appliedSinceNanos
        if (since == 0L) {
            appliedSinceNanos = nowNanos
            return
        }
        val elapsed = ((nowNanos - since) / 1_000_000_000.0).toFloat().coerceAtLeast(0f)
        if (elapsed > 0f && (appliedPanPercent != 0f || appliedTiltPercent != 0f)) {
            integrate(appliedPanPercent, appliedTiltPercent, elapsed)
        }
        appliedSinceNanos = nowNanos
    }

    companion object {
        const val STOP_VECTOR_REPETITIONS = 4
        const val STOP_VECTOR_INTERVAL_MS = 25L
        private const val POSITION_TICK_HZ = 10
        private const val POSITION_TIME_MARGIN = 1.15f
        private const val POSITION_SETTLE_MARGIN_SECONDS = 0.35f
        private const val MAX_POSITION_STEPS = 3_600
        private const val VISUAL_MAX_SPEED = 0.35f
        private const val MIN_PROTOCOL_COMMAND = 0.01f
        private const val MIN_SELFIE_TURN_DEG = 5f

        /** Sotto questo scarto la camera è già "al centro" e il mezzo giro parte diretto. */
        private const val SELFIE_CENTER_TOLERANCE_DEG = 2f

        /** Il ricentraggio e il mezzo giro sono meccanici: vanno lasciati arrivare. */
        private const val RECENTER_SETTLE_MS = 2_500L

        /** Ogni quanto si rilegge l'angolo durante uno spostamento a gradi: una lettura costa 20-40 ms. */
        private const val ANGLE_POLL_MS = 80L

        /** Quante volte si rilegge, al massimo, aspettando che la testa si fermi: circa due secondi. */
        private const val SETTLE_READINGS = 20

        /** Ogni quanto si chiede la posizione mentre si registra: i comandi non aspettano la risposta. */
        private const val PATH_READING_MS = 250L

        /** Sotto questo ritmo l'alternanza fra due comandi vicini comincia a vedersi. */
        private const val MIN_PATH_RATE_HZ = 20

        /** Entro questo scarto il gimbal è arrivato: la camera rilegge esattamente l'angolo chiesto. */
        private const val ARRIVAL_TOLERANCE_DEG = 0.5f

        /** Sotto questo spostamento fra due letture il gimbal è fermo. */
        private const val STILL_THRESHOLD_DEG = 0.05f

        /**
         * Quanta strada verso il bersaglio serve per dire che il gimbal si è mosso davvero.
         * Misurato: da addormentato la camera rilegge l'angolo con 0,14° di tremolio, che col
         * solo «si è spostato fra due letture» sembrava un movimento.
         */
        private const val MIN_PROGRESS_DEG = 1.5f
        private const val MIN_PROGRESS_FRACTION = 0.1f

        /** La partenza arriva un decimo di secondo dopo il comando: prima, fermo non vuol dire niente. */
        private const val STALL_GRACE_MS = 400L

        /** Fermo così a lungo senza essere arrivato: il bersaglio è fuori corsa. */
        private const val STALL_WINDOW_MS = 500L

        /**
         * Velocità più bassa su cui calcolare il tempo massimo: misurati 75-90 °/s, qui la metà
         * per stare larghi. Un passo di 90° si assesta in 1,6 s.
         */
        private const val ABSOLUTE_SLOWEST_DEG_PER_SEC = 40f
        private const val ABSOLUTE_TIMEOUT_MARGIN_MS = 3_000L

        /**
         * Dopo il risveglio la testa torna da sola in posa di riposo, circa un secondo dopo:
         * un comando mandato prima va perso. Misurato sul firmware 1.1.22, due secondi bastano.
         */
        private const val WAKE_SETTLE_MS = 2_000L
    }
}

/**
 * Dove finisce un ricentraggio partendo da un pan qualsiasi.
 *
 * Il gimbal ha due posizioni di riposo: il fronte a 0°, dove la camera si accende, e il selfie
 * a 180°. Il ricentraggio va nella più vicina delle due, quindi il confine sta a 90° — non a
 * 180°. Già a 91° dallo zero «centro» vuol dire selfie, e chi manda il ricentraggio dal fine
 * corsa destro, che sta a +235°, si ritrova girato dall'altra parte convinto di essere a zero.
 *
 * È la regola che decide dove si può ricentrare e dove no: dentro ±90° il ricentraggio è uno
 * zero, fuori è un mezzo giro.
 */
internal fun recenterLandsAtPan(currentPan: Float): Float = when {
    currentPan > SIDE_BOUNDARY_DEG -> SELFIE_PAN_DEG
    currentPan < -SIDE_BOUNDARY_DEG -> -SELFIE_PAN_DEG
    else -> 0f
}

/** Il ricentraggio torna sullo zero di accensione solo entro questo angolo. */
internal const val SIDE_BOUNDARY_DEG = 90f

/** Il centro del lato selfie: mezzo giro dal fronte. */
internal const val SELFIE_PAN_DEG = 180f

/**
 * Verso del mezzo giro, scelto in modo che resti dentro i fine corsa.
 *
 * La corsa del pan è asimmetrica (-57°…+235°): dallo zero si può girare di 180° soltanto in
 * avanti, e da 200° soltanto all'indietro. Quando nessuno dei due versi ci sta per intero
 * vince quello che porta più lontano, fermandosi sul limite invece di sbatterci contro.
 */
internal fun selfiePanTarget(
    currentPan: Float,
    turnDeg: Float,
    minimumDeg: Float,
    maximumDeg: Float,
): Float {
    val turn = abs(turnDeg)
    val low = min(minimumDeg, maximumDeg)
    val high = max(minimumDeg, maximumDeg)
    val start = currentPan.coerceIn(low, high)
    val forward = start + turn
    val backward = start - turn
    if (forward <= high) return forward
    if (backward >= low) return backward
    return if (high - start >= start - low) high else low
}

/**
 * Dove la corsa del pan ha il buco: il fermo meccanico va da circa -125° a -58°, centrato a
 * -92°. La camera dà lo yaw in `-180..180`, l'app conta il pan in un pezzo solo da -57° a
 * +235°: si taglia nel buco, dove il gimbal non può stare.
 */
internal const val PAN_UNWRAP_CUT_DEG = -91.5f

/** Lo yaw della camera (`-180..180`) come pan dell'app (`-91,5..268,5`). */
internal fun panFromCameraYaw(yawDeg: Float): Float =
    if (yawDeg < PAN_UNWRAP_CUT_DEG) yawDeg + 360f else yawDeg

/** Il pan dell'app riportato allo yaw della camera, che non accetta niente fuori da ±180°. */
internal fun cameraYawFromPan(panDeg: Float): Float {
    var yaw = panDeg % 360f
    if (yaw > 180f) yaw -= 360f
    if (yaw < -180f) yaw += 360f
    return yaw
}
