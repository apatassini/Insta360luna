package it.persoft.lunaultra.gimbal

import it.persoft.lunaultra.camera.LunaCommands
import it.persoft.lunaultra.data.GimbalAxisLimits
import it.persoft.lunaultra.data.GimbalCalibrationProfile
import it.persoft.lunaultra.data.GimbalResponsePoint
import it.persoft.lunaultra.net.EventLog
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * La calibrazione dove la camera dice dove si trova il gimbal: un minuto, senza immagini.
 *
 * La calibrazione classica misura il gimbal guardando: fotogrammi confrontati, giroscopio nei
 * file, fine corsa cercati a tentoni — sette minuti con la scena ferma, perché la camera non
 * diceva niente. Dove il firmware conosce GET_ANGLE e SET_ANGLE le stesse due cose si leggono:
 *
 * - **i fine corsa**: si manda il gimbal oltre il limite con SET_ANGLE e si rilegge dove si
 *   ferma. La camera si arresta sul fermo meccanico, e quell'angolo è il fine corsa;
 * - **la curva di velocità**: per ogni intensità della levetta si muove l'asse e intanto si
 *   rilegge l'angolo una dozzina di volte al secondo. La pendenza della retta è la velocità, al
 *   netto della rampa di partenza, che si salta.
 *
 * Ne esce un [GimbalCalibrationProfile] dello stesso formato di quello classico — gli stessi
 * punti in gradi al secondo, gli stessi fine corsa — quindi tutto quello che lo usa (video,
 * timelapse, levetta, pianificatore) non deve sapere da dove viene. La scala è uno per
 * costruzione: i gradi li misura la camera.
 */
class GimbalAngleCalibrator(
    private val gimbal: GimbalController,
    private val commands: LunaCommands,
    private val log: EventLog,
) {

    data class Progress(val percent: Int, val phase: String, val message: String)

    suspend fun measure(
        previous: GimbalCalibrationProfile,
        cameraModel: String,
        firmware: String,
        onProgress: (Progress) -> Unit,
    ): GimbalCalibrationProfile {
        onProgress(Progress(2, "Fine corsa", "Leggo dove si fermano i quattro fine corsa…"))
        val tiltMin = stopAt(0f, -89f, "tilt in basso").tilt
        val tiltMax = stopAt(0f, 90f, "tilt in alto").tilt.coerceAtMost(90f)
        reach(0f, 0f)
        onProgress(Progress(10, "Fine corsa", "Tilt da %.1f° a %.1f° · ora il pan…".format(tiltMin, tiltMax)))
        val panMin = stopAt(-85f, 0f, "pan a sinistra").pan
        // L'altro fine corsa del pan sta oltre i 180°: ci si arriva da un punto raggiungibile lì
        // vicino, così la camera non può scegliere di girare dalla parte del fermo.
        reach(PAN_MAX_APPROACH_DEG, 0f)
        val panMax = stopAt(PAN_MAX_PROBE_DEG, 0f, "pan a destra").pan
        log.info(
            "CALIBRAZIONE A GRADI · FINE CORSA",
            "Pan da %.1f° a %.1f° · tilt da %.1f° a %.1f°, letti dalla camera.".format(panMin, panMax, tiltMin, tiltMax),
        )
        check(panMin < 0f && panMax > 0f && panMax - panMin > 120f) {
            "Fine corsa del pan non plausibili: %.1f° … %.1f°".format(panMin, panMax)
        }
        check(tiltMin < 0f && tiltMax > 0f && tiltMax - tiltMin > 60f) {
            "Fine corsa del tilt non plausibili: %.1f° … %.1f°".format(tiltMin, tiltMax)
        }

        // Il verso della levetta rispetto agli angoli: lo si misura invece di presumerlo, così
        // ogni corsa parte dal lato giusto e ha davanti tutta la strada che serve.
        val panDirection = probeDirection(panAxis = true)
        val tiltDirection = probeDirection(panAxis = false)
        val panRates = LinkedHashMap<Int, Float>()
        val tiltRates = LinkedHashMap<Int, Float>()
        val steps = INTENSITIES.size * 2
        var done = 0
        for (panAxis in listOf(true, false)) {
            for (intensity in INTENSITIES) {
                val axis = if (panAxis) "pan" else "tilt"
                onProgress(
                    Progress(
                        15 + 80 * done / steps,
                        "Curva di velocità",
                        "$axis al $intensity%",
                    ),
                )
                val direction = if (panAxis) panDirection else tiltDirection
                val rate = measureRate(panAxis, intensity, direction)
                    ?: measureRate(panAxis, intensity, direction) // un secondo tentativo, se la prima non si è mossa
                if (rate != null) (if (panAxis) panRates else tiltRates)[intensity] = rate
                log.info(
                    "CALIBRAZIONE A GRADI · $axis $intensity%",
                    rate?.let { "%.2f °/s".format(it) } ?: "nessun movimento misurabile",
                )
                done++
            }
        }
        reach(0f, 0f)

        val intensities = INTENSITIES.filter { (panRates[it] ?: 0f) > 0f && (tiltRates[it] ?: 0f) > 0f }
        val points = intensities.map { intensity ->
            GimbalResponsePoint(
                intensityPercent = intensity,
                panImagePixelsPerSecond = 0f,
                tiltImagePixelsPerSecond = 0f,
                validPanSamples = 0,
                validTiltSamples = 0,
                panDegreesPerSecond = panRates.getValue(intensity),
                tiltDegreesPerSecond = tiltRates.getValue(intensity),
            )
        }
        val profile = buildAngleProfile(
            previous = previous,
            cameraModel = cameraModel,
            firmware = firmware,
            points = points,
            panMinDeg = panMin,
            panMaxDeg = panMax,
            tiltMinDeg = tiltMin,
            tiltMaxDeg = tiltMax,
            attempts = steps,
        )
        check(profile.isValid) { "Profilo misurato a gradi non valido: ${profile.invalidReason}" }
        onProgress(Progress(100, "Completata", "Gimbal misurato a gradi"))
        return profile
    }

    /** Va a un angolo che sta oltre la corsa e restituisce dove la camera si è fermata. */
    private suspend fun stopAt(pan: Float, tilt: Float, label: String) =
        gimbal.moveToAngle(pan, tilt, expectStop = true)
            .getOrElse { throw IllegalStateException("Fine corsa ($label) non letto: ${it.message}", it) }

    private suspend fun reach(pan: Float, tilt: Float) {
        gimbal.moveToAngle(pan, tilt)
            .getOrElse { throw IllegalStateException("Posizione %.0f°/%.0f° non raggiunta: ${it.message}".format(pan, tilt), it) }
    }

    /**
     * Gradi al secondo dell'asse a questa intensità, o null se non si è mosso.
     *
     * L'asse parte da un punto con tanta corsa davanti; la levetta va a 40 colpi al secondo,
     * come nell'uso vero, e intanto si rilegge l'angolo. Il primo terzo di secondo è la rampa
     * di partenza e non entra nel conto: la velocità è la pendenza del resto.
     */
    private suspend fun measureRate(panAxis: Boolean, intensity: Int, direction: Float): Float? {
        val start = startFor(panAxis, direction)
        if (panAxis) reach(start, 0f) else reach(0f, start)
        val expected = ESTIMATED_DEG_PER_SEC_PER_PERCENT * intensity
        val durationMs = (MEASURE_DEGREES / expected * 1000f).toLong()
            .coerceIn(MIN_RUN_MS, MAX_RUN_MS) + RAMP_SKIP_MS
        val samples = run(panAxis, intensity / 100f, durationMs)
        val rate = steadyRate(samples, RAMP_SKIP_MS / 1000f) ?: return null
        return abs(rate).takeIf { it > MIN_MEASURABLE_DEG_PER_SEC }
    }

    /** +1 se la levetta positiva fa crescere l'angolo dell'asse, -1 se lo fa calare. */
    private suspend fun probeDirection(panAxis: Boolean): Float {
        reach(0f, 0f)
        val samples = run(panAxis, PROBE_COMMAND, PROBE_RUN_MS)
        val rate = steadyRate(samples, RAMP_SKIP_MS / 1000f)
            ?: throw IllegalStateException("Il ${if (panAxis) "pan" else "tilt"} non risponde alla levetta")
        val direction = if (rate >= 0f) 1f else -1f
        log.info(
            "CALIBRAZIONE A GRADI · VERSO ${if (panAxis) "PAN" else "TILT"}",
            "Levetta positiva: %+.1f °/s, cioè angolo ${if (direction > 0f) "crescente" else "calante"}.".format(rate),
        )
        return direction
    }

    /** Il punto da cui partire perché la corsa davanti basti anche al 99%. */
    private fun startFor(panAxis: Boolean, direction: Float): Float = when {
        panAxis && direction > 0f -> RATE_START_DEG
        panAxis -> PAN_START_DESCENDING_DEG
        direction > 0f -> RATE_START_DEG
        else -> TILT_START_DESCENDING_DEG
    }

    /** Levetta su un asse per [durationMs], rileggendo l'angolo: (secondi, gradi). */
    private suspend fun run(panAxis: Boolean, command: Float, durationMs: Long): List<Pair<Float, Float>> {
        gimbal.ensureAwake()
        val samples = ArrayList<Pair<Float, Float>>()
        coroutineScope {
            val started = System.nanoTime()
            val sender = launch {
                while (isActive) {
                    commands.gimbalVelocity(if (panAxis) command else 0f, if (panAxis) 0f else command)
                    delay(COMMAND_PERIOD_MS)
                }
            }
            while ((System.nanoTime() - started) / 1_000_000L < durationMs) {
                val angle = commands.gimbalGetAngle(silent = true).getOrNull()
                val seconds = (System.nanoTime() - started) / 1_000_000_000f
                if (angle != null) {
                    samples += seconds to if (panAxis) panFromCameraYaw(angle.yawDeg) else angle.pitchDeg
                }
                delay(SAMPLE_PERIOD_MS)
            }
            sender.cancel()
        }
        gimbal.stop()
        delay(STOP_SETTLE_MS)
        return samples
    }

    companion object {
        /** Le intensità misurate: abbastanza fitte in basso, dove la curva piega, e il 99 in cima. */
        val INTENSITIES = listOf(3, 5, 10, 20, 35, 50, 65, 80, 90, GimbalCalibrationProfile.MASSIMA_INTENSITA_COMANDO)

        /** Da qui la corsa davanti basta anche al 99%: 275° di pan, 133° di tilt. */
        private const val RATE_START_DEG = -45f

        /** Gli stessi punti per una levetta che va all'indietro rispetto agli angoli. */
        private const val PAN_START_DESCENDING_DEG = 225f
        private const val TILT_START_DESCENDING_DEG = 80f

        private const val PROBE_COMMAND = 0.2f
        private const val PROBE_RUN_MS = 1_100L

        /** Un punto raggiungibile vicino al fine corsa destro (yaw -145°), e uno nel buco oltre (yaw -105°). */
        private const val PAN_MAX_APPROACH_DEG = 215f
        private const val PAN_MAX_PROBE_DEG = 255f

        /** Misurato da OpenInstaCine e qui: circa 0,6 °/s per punto di levetta. Serve solo a scegliere la durata. */
        private const val ESTIMATED_DEG_PER_SEC_PER_PERCENT = 0.6f
        private const val MEASURE_DEGREES = 25f
        private const val MIN_RUN_MS = 700L
        private const val MAX_RUN_MS = 3_000L
        private const val RAMP_SKIP_MS = 350L
        private const val COMMAND_PERIOD_MS = 25L
        private const val SAMPLE_PERIOD_MS = 50L
        private const val STOP_SETTLE_MS = 400L
        private const val MIN_MEASURABLE_DEG_PER_SEC = 0.2f
    }
}

/**
 * Pendenza ai minimi quadrati di (tempo, angolo) dopo [skipSeconds], col suo segno; null con
 * meno di quattro campioni.
 */
internal fun steadyRate(samples: List<Pair<Float, Float>>, skipSeconds: Float): Float? {
    val steady = samples.filter { it.first >= skipSeconds }
    if (steady.size < 4) return null
    val meanT = steady.map { it.first }.average()
    val meanA = steady.map { it.second }.average()
    var num = 0.0
    var den = 0.0
    for ((t, a) in steady) {
        num += (t - meanT) * (a - meanA)
        den += (t - meanT) * (t - meanT)
    }
    if (den <= 0.0) return null
    return (num / den).toFloat()
}

/**
 * Il profilo misurato a gradi, nello stesso formato di quello classico.
 *
 * I fine corsa portano un'intensità di riferimento e il tempo di corsa che le corrisponde,
 * perché il formato li vuole: qui non sono una misura a sé ma la corsa divisa per la velocità
 * misurata a quell'intensità. Il ritaglio del fotogramma resta quello di prima: lo misura
 * l'unione delle panoramiche, non il gimbal.
 */
internal fun buildAngleProfile(
    previous: GimbalCalibrationProfile,
    cameraModel: String,
    firmware: String,
    points: List<GimbalResponsePoint>,
    panMinDeg: Float,
    panMaxDeg: Float,
    tiltMinDeg: Float,
    tiltMaxDeg: Float,
    attempts: Int,
    nowMs: Long = System.currentTimeMillis(),
): GimbalCalibrationProfile {
    fun limits(min: Float, max: Float, panAxis: Boolean): GimbalAxisLimits {
        val sweep = points.minByOrNull { abs(it.intensityPercent - SWEEP_REFERENCE_PERCENT) }
        val rate = sweep?.degreesPerSecond(panAxis) ?: 0f
        return GimbalAxisLimits(
            minimumDeg = min,
            maximumDeg = max,
            sweepIntensityPercent = sweep?.intensityPercent ?: SWEEP_REFERENCE_PERCENT,
            travelSecondsAtSweepIntensity = if (rate > 0f) (max - min) / rate else 0f,
            movingPulses = 1,
            endpointConfidencePercent = 100,
        )
    }
    return GimbalCalibrationProfile(
        calibratedAtMs = nowMs,
        cameraModel = cameraModel,
        firmware = firmware,
        validSamples = points.size * 2,
        totalSamples = attempts,
        responsePoints = points.sortedBy(GimbalResponsePoint::intensityPercent),
        panLimits = limits(panMinDeg, panMaxDeg, panAxis = true),
        tiltLimits = limits(tiltMinDeg, tiltMaxDeg, panAxis = false),
        panAngularScale = 1f,
        tiltAngularScale = 1f,
        frameCropFactor = previous.frameCropFactor,
        teleFrameCropFactor = previous.teleFrameCropFactor,
        measuredByAngles = true,
    )
}

/** L'intensità a cui il formato del profilo riferisce il tempo di corsa fra i fine corsa. */
private const val SWEEP_REFERENCE_PERCENT = 20
