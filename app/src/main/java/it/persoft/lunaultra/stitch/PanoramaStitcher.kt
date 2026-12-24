package it.persoft.lunaultra.stitch

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/** Uno scatto della panoramica: il file sul telefono e dove guardava la camera. */
data class PanoramaShot(
    val file: File,
    val panDegrees: Float,
    val tiltDegrees: Float,
    val label: String,
    /**
     * L'inclinazione **vera** al momento dello scatto, letta dalla gravità nella coda del JPEG.
     *
     * Quando c'è, [tiltDegrees] diventa una curiosità: quello era l'angolo *chiesto* al gimbal,
     * questo è quello che il gimbal ha fatto. Nullo per le foto che quella coda non ce l'hanno.
     */
    val measuredTiltDegrees: Float? = null,
    val measuredRollDegrees: Float? = null,
    /** L'angolo è quello scritto allo scatto, non uno ritrovato guardando le foto. */
    val fromCoordinates: Boolean = false,
)

/** Cosa è successo durante l'unione, per chi guarda e per il log. */
data class StitchReport(
    val frames: Int,
    val canvasWidth: Int,
    val canvasHeight: Int,
    val coverageHorizontalDegrees: Float,
    val coverageVerticalDegrees: Float,
    val refinements: List<String>,
    val worstCorrectionDegrees: Float,
    /** Righe inventate in fondo per chiudere il buco sotto: zero se non ce n'era bisogno. */
    val nadirPatchRows: Int = 0,
    /**
     * Dove sta il centro della tela in verticale, e con che proiezione è stata disegnata.
     *
     * Servono a una cosa sola: dire ai visori che questa è una sferica, e **dove** guarda. Una
     * panoramica che copre 149° verticali su 180 va collocata dentro la sfera intera, e senza
     * il centro non si sa a che altezza. La proiezione decide se ci sia qualcosa da dichiarare:
     * solo l'equirettangolare è una sferica per chi la guarda.
     */
    val centerTiltDegrees: Float = 0f,
    val pixelsPerDegree: Float = 0f,
    /**
     * Quanta parte del fotogramma dichiarato la camera consegna davvero, misurata qui.
     *
     * Nullo quando le foto non portavano l'inclinazione dalla gravita' e non c'era righello con
     * cui misurare. Chi riceve questo referto lo scrive nel profilo, come gia' fa con la scala
     * del gimbal: e' l'unico modo perche' la panoramica dopo nasca con le sovrapposizioni che
     * le sono state chieste.
     */
    val measuredFrameCropFactor: Float? = null,
    val projection: StitchProjection = StitchProjection.EQUIRECTANGULAR,
    /**
     * Le poche righe che dicono se l'unione è andata bene *davvero*, da mostrare in app.
     *
     * Il log completo è la sede della verità, ma si legge su un telefono e nessuno lo apre
     * per sapere se la cucitura ha tenuto. Qui ci vanno solo i numeri che cambiano il
     * giudizio: quanti punti di controllo hanno retto e a che soglia, quanto si
     * sovrappongono le foto, il campo visivo misurato, e se qualcosa non ha funzionato.
     */
    val verdict: List<String> = emptyList(),
    /**
     * Di quanto il gimbal si è mosso davvero rispetto a quanto gli era stato chiesto.
     *
     * Nullo quando non si è potuto misurare. Non è un dato da referto: è una **taratura**, e
     * chi riceve questo report la scrive nel profilo del gimbal. La panoramica è lo strumento
     * di misura migliore che abbiamo — il righello è il campo visivo dell'obiettivo, che è un
     * dato ottico verificabile, mentre la corsa degli assi era un numero di catalogo che
     * nessuno aveva mai controllato.
     */
    val gimbalScalePan: Float? = null,
    val gimbalScaleTilt: Float? = null,
)

data class StitchOutcome(val bitmap: Bitmap, val report: StitchReport)

/**
 * L'unione delle foto di una panoramica, fatta sul telefono.
 *
 * Il procedimento ha tre parti, e la prima è quella che rende diverso questo da uno stitcher
 * generico. Uno stitcher generico non sa dove sono state scattate le foto e deve dedurlo
 * cercando corrispondenze fra tutte le coppie: è la parte fragile, quella che fallisce davanti
 * a un muro uniforme o a un motivo ripetuto. Qui la posizione di ogni scatto è nota in gradi,
 * perché è l'app che ha mosso il gimbal, e il campo visivo dell'obiettivo è noto anche lui.
 * Quindi si parte già allineati, e alle immagini resta solo il residuo.
 *
 * **Deformazione.** Ogni fotogramma è una proiezione piana di un pezzo di sfera: i bordi sono
 * stirati rispetto al centro tanto più quanto il campo è largo. Ogni pixel della tela finita
 * viene riportato indietro attraverso la focale fino al pixel del fotogramma che lo guarda, e
 * campionato con interpolazione bilineare. È qui che le foto vengono "riformate in base
 * all'obiettivo": non è un ritocco, è la geometria della lente applicata al contrario.
 *
 * **Raffinatura.** La posizione nominale non è esatta — il gimbal naviga a stima e sbaglia di
 * gradi — e la correzione si misura registrando ogni fotogramma sul vicino già sistemato,
 * dalla nebbia al dettaglio: correlazione normalizzata sulla piramide di luminanza, prima a un
 * ottavo della risoluzione con la finestra larga quanto tutto l'errore possibile, poi sempre
 * più fine con finestre sempre più strette. Al livello sfocato i motivi ripetuti — le foglie
 * di una palma a ventaglio — sono una massa unica e non ingannano; al livello fine resta solo
 * la rifinitura. È l'ordine con cui lavorano i programmi seri, Autopano compreso.
 *
 * **Fusione.** Multibanda, lo «spline» di Autopano ([MultibandBlender]): ogni pixel appartiene
 * al fotogramma che lì è più a casa sua, il dettaglio fino cambia mano in un taglio netto —
 * così un oggetto mosso viene tagliato, non stampato due volte — e i toni larghi si spalmano
 * su decine di pixel, dove l'occhio non li vede. La parallasse fra vicino e lontano non si
 * annulla con nessuna rotazione: si nasconde, ed è questo il modo in cui la nascondono tutti.
 */
class PanoramaStitcher(
    private val onProgress: (Float, String) -> Unit = { _, _ -> },
    /**
     * La ricetta: le manopole regolabili dell'unione. Il default è la ricetta completa.
     *
     * È una `var` per una ragione sola, e circoscritta: la fase intermedia, dove chi guarda
     * sceglie la proiezione e fin dove far salire la tela. Quella scelta arriva **dopo**
     * l'allineamento e deve valere per tutta la composizione, che legge la ricetta in una
     * dozzina di punti; riscriverla qui è l'unico modo di non passarne due versioni in giro.
     * Nessun altro la tocca, e uno stitcher serve per una panoramica sola.
     */
    private var tuning: StitchTuning = StitchTuning(),
    /**
     * Quanta memoria c'è davvero. Senza, si resta sulla vecchia stima prudente — e il log lo
     * dichiara, invece di far passare un'ipotesi per una misura.
     */
    private val memory: MemoryBudget = MemoryBudget.unmeasured(),
) {

    /** Vero quando il campo visivo è una misura e non il catalogo: la focale è una per tutte le foto. */
    private var lensLocked = false

    /**
     * Quanto è costato aprire gli originali a piena risoluzione.
     *
     * È l'unica parte della cucitura che resta per forza su un filo solo — il decoder JPEG
     * di Android non si spartisce — e su file da trentasette megapixel pesa. Misurarla a
     * parte evita di cercare il collo di bottiglia dove non è: se la cucitura dura cento
     * secondi e sessanta sono decodifica, parallelizzare il resto non sposta niente.
     */
    private var decodeMillis = 0L

    /**
     * Il tempo di calcolo consumato da tutti i fili dell'app, in millesimi.
     *
     * Non è il tempo passato: è la somma di quanto ha lavorato ogni core. Diviso il tempo
     * passato dà quanti core erano occupati in media — l'unico modo di sapere se una fase ha
     * ancora margine da spartire o se sta già usando tutta la macchina.
     */
    private fun coreMillis(): Long = runCatching { android.os.Process.getElapsedCpuTime() }.getOrDefault(0L)

    /** Quanti core ha tenuto occupati una fase, dai suoi due cronometri. */
    private fun share(cpuMillis: Long, wallMillis: Long): Float =
        if (wallMillis <= 0L || cpuMillis <= 0L) 0f else cpuMillis.toFloat() / wallMillis

    /** Quanti core ha tenuto occupati una fase, in media. Zero quando non si è potuto misurare. */
    private fun coresUsed(cpuAtStart: Long, wallAtStart: Long): Float {
        val wall = System.currentTimeMillis() - wallAtStart
        val cpu = coreMillis() - cpuAtStart
        return if (wall <= 0L || cpu <= 0L) 0f else cpu.toFloat() / wall
    }

    /**
     * Quanto ha lavorato la scheda e quanto l'abbiamo aspettata, in millesimi.
     *
     * Il primo lo dichiara lei, con il proprio cronometro, e c'è solo se il driver lo offre.
     * Il secondo è il tempo passato dentro la rilettura: aspettare che finisca, più il
     * travaso dei pixel. Separarli dice quale delle due strade prendere — uno shader più
     * furbo, o un travaso fatto in un altro modo.
     *
     * Quanti processori abbia la scheda, e quanti ne stiamo occupando, **non si può sapere**:
     * nessuna versione di OpenGL ES lo espone, e i produttori non lo dicono.
     */
    /**
     * Gli stessi tempi, ma di calcolo invece che di parete.
     *
     * Divisi per il tempo passato danno quanti core ha tenuto occupati **ogni singola fase**.
     * La resa complessiva dice che c'è margine; questi dicono dove.
     */
    private var featureCpuMillis = 0L
    private var searchCpuMillis = 0L
    private var pointCpuMillis = 0L
    private var blendGridCpuMillis = 0L
    private var blendPyramidCpuMillis = 0L
    private var blendApplyCpuMillis = 0L

    private var gpuBusyMillis = 0L
    private var gpuReadMillis = 0L

    /** Quanto nero è rimasto dentro il rettangolo dopo il ritaglio automatico. */
    private var lastCropBlackShare = 0f
    private var gpuTimerReady = false

    /** Quanti originali sono stati aperti in anticipo, mentre si dipingeva quello prima. */
    private var prefetchedFrames = 0

    /** Quanto è durato leggere le copie di lavoro: era il pezzo che nessuno cronometrava. */
    private var loadMillis = 0L

    /**
     * I tre tempi della cucitura, tenuti separati perché sono tre lavori diversi.
     *
     * `riconoscimento` è la mappa dei pesi: dice quali pixel della tela questo fotogramma
     * può coprire. `fusione` è la giunzione multibanda, che tocca solo la sovrapposizione.
     * `pittura` è il resto, cioè la gran parte della tela. Senza tenerli separati si può
     * solo tirare a indovinare quale dei tre stia costando — ed è già successo di sbagliare.
     */
    /**
     * Le fasi dell'allineamento, che adesso e` il pezzo piu` grosso di tutti.
     *
     * La cucitura e` scesa da quarantasette secondi a ventotto, e cosi` il primo posto e` passato
     * all'allineamento senza che nessuno lo avesse mai guardato. «Allineamento 27 s» pero` non
     * dice quale dei tre mestieri se li prende: riconoscere i dettagli, cercare col confronto a
     * piramide quando i dettagli non bastano, o inseguire le migliaia di punti di controllo che
     * rifiniscono la posa. Tre numeri, e la mossa successiva si sceglie invece di indovinarla.
     */
    private var featureMillis = 0L
    private var searchMillis = 0L
    private var pointMillis = 0L

    private var recogniseMillis = 0L
    private var blendMillis = 0L
    private var paintMillis = 0L

    /**
     * I tre pezzi dentro la fusione, perché «fusione» da sola non basta più a decidere.
     *
     * Spostata la fusione sulla scheda grafica il totale è sceso di un terzo, non della metà
     * che ci si aspettava: senza sapere quale dei tre pezzi sia rimasto indietro, la mossa
     * successiva sarebbe di nuovo a tentoni. `griglia` è tutto quello che si fa a scala
     * ridotta — l'istantanea dei possessori, il campionamento delle celle, la ricerca del
     * taglio; `piramidi` è la fusione multibanda vera; `riporto` è il ciclo a piena
     * risoluzione, l'unico dei tre che la scheda grafica tocchi.
     */
    /** La mappa dei possessori, aggiornata in fondo a ogni fotogramma in una passata sola. */
    private var ownerMillis = 0L

    private var blendGridMillis = 0L
    private var blendPyramidMillis = 0L
    private var blendApplyMillis = 0L

    /**
     * Il tempo della scheda grafica, separato in disegno e riporto.
     *
     * Sono due cose diverse e conviene vederle separate: `disegno` è quello che fa la GPU,
     * `riporto` è la CPU che rimette le piastrelle sulla tela e aggiorna la mappa dei
     * possessori. Se il primo crolla e il secondo no, il collo di bottiglia si è solo
     * spostato, e la prossima mossa è metterli in pipeline invece di alternarli.
     */
    private var gpuDrawMillis = 0L
    private var gpuMergeMillis = 0L
    private var gpuUploadMillis = 0L

    /** Quello che la GPU ha da raccontare: nome della scheda, autocontrollo, o il motivo del ripiego. */
    private val gpuNotes = mutableListOf<String>()

    /** Spenta per il resto dell'unione: un ripiego non si ritenta a ogni fotogramma. */
    private var gpuOff = false

    suspend fun stitch(
        shots: List<PanoramaShot>,
        horizontalFovDegrees: Float,
        /** Riempi il buco sotto: serve agli scatti sferici, dove il gimbal non arriva al nadir. */
        fillNadir: Boolean = false,
        /**
         * Ricerca larga: gli angoli dati sono un'ipotesi, non una misura.
         *
         * È il caso dell'unione manuale, dove il passo fra le foto è tirato a indovinare: la
         * finestra di ricerca copre quasi tutto il campo visivo invece dei gradi di deriva di
         * un gimbal calibrato. Costa di più, e per le foto fatte a mano è l'unico modo.
         */
        wideSearch: Boolean = false,
        /**
         * Gli angoli li ha letti la camera (GET_ANGLE), a gimbal fermo: sono veri.
         *
         * Cambia tre cose. Il gimbal non si verifica e non si corregge — non c'è taratura di
         * mezzo. Il campo visivo si misura anche sulle coppie affiancate, perché il pan fra due
         * scatti è noto quanto il tilt: con la sola gravità si potevano usare solo quelle in
         * colonna. E la ricerca si stringe, perché quello che resta da trovare è ottica e
         * parallasse, non gradi di gimbal.
         */
        anglesMeasured: Boolean = false,
        /**
         * La fase intermedia: scegliere da dove guardare la panoramica, guardandola.
         *
         * Arriva a fotogrammi allineati e tela non ancora dimensionata — l'unico momento in cui
         * la scelta è ancora libera e le informazioni ci sono già tutte. Chi la riceve dipinge
         * l'anteprima quante volte vuole e torna il punto di vista scelto, o null per tenere
         * quello che la cucitura avrebbe usato da sola. Se nessuno la passa, non succede niente:
         * è esattamente la cucitura di prima.
         */
        onPreview: (suspend (PanoramaPreview) -> AfterPreview)? = null,
        /**
         * Il punto di vista gia` scelto, quando c'e`: si cuce e basta, senza fermarsi a
         * chiedere. E` la seconda meta` della fase intermedia — chi ha guardato ieri non deve
         * riguardare oggi.
         */
        view: PanoramaView? = null,
        /** La lente, quando la si conosce già: messa a mano o misurata da un'unione precedente. */
        knownLens: KnownLens? = null,
    ): Result<StitchOutcome> = withContext(Dispatchers.Default) {
        runCatching {
            require(shots.size >= 2) { "Servono almeno due scatti per unire una panoramica" }

            // La qualità si adatta al telefono, non al minimo comune: la heap che Android
            // concede all'app decide la risoluzione di lavoro e la grandezza della tela. I
            // Bitmap vivono in memoria nativa, fuori dal tetto; i vettori di lavoro in heap
            // Java, e vivono un fotogramma alla volta.
            val heapMb = (Runtime.getRuntime().maxMemory() / (1024L * 1024L)).toInt()
            val workingLongSide = tuning.workingLongSide ?: when {
                heapMb >= 384 -> GENEROUS_WORKING_LONG_SIDE
                heapMb >= 256 -> 2_400
                else -> WORKING_LONG_SIDE
            }
            onProgress(0.02f, "Leggo gli scatti ($workingLongSide px, heap $heapMb MB)")
            val frames = loadFrames(shots, workingLongSide) { loaded ->
                onProgress(
                    0.02f + 0.06f * loaded / shots.size,
                    "Leggo gli scatti ($loaded di ${shots.size}, $workingLongSide px)",
                )
            }
            val first = frames.first().bitmap
            val declaredLens = PinholeLens(first.width, first.height, horizontalFovDegrees)

            var placements = shots.map { FramePlacement(it.panDegrees, it.tiltDegrees) }
            val lensNotes = mutableListOf<String>()

            // L'inclinazione vera, quando la foto se la porta dietro.
            //
            // Ogni JPEG della Luna ha in coda, dopo la fine dell'immagine, una traccia inerziale
            // a mille campioni al secondo. A camera ferma l'accelerometro misura la gravità, cioè
            // indica dov'è il basso: da lì l'inclinazione esce **in assoluto**, senza cercare
            // l'orizzonte nell'immagine, senza fidarsi della taratura del gimbal e senza
            // dipendere da quanto è larga la lente.
            //
            // Quando c'è, non c'è più niente da stimare in verticale: l'angolo chiesto al gimbal
            // diventa una curiosità e conta quello che il gimbal ha fatto. Sulle nove foto della
            // spiaggia, comandando -32, 0 e +32 gradi, la camera stava a -32,11, +6,86 e +46,97:
            // quel +6,86 a «zero» è il mare curvo, misurato invece che dedotto.
            val attitudeNotes = mutableListOf<String>()
            var tiltScaleFromGravity: Float? = null
            val measuredTilts = shots.map { it.measuredTiltDegrees }
            val haveAttitude = measuredTilts.all { it != null }
            if (haveAttitude) {
                placements = placements.mapIndexed { index, placement ->
                    placement.copy(
                        tiltDegrees = measuredTilts[index]!!,
                        rollDegrees = if (tuning.gravityRoll) shots[index].measuredRollDegrees ?: 0f else 0f,
                    )
                }
                val commanded = shots.map { it.tiltDegrees }
                val slope = tiltSlope(commanded, measuredTilts.map { it!! })
                tiltScaleFromGravity = slope
                val rolls = shots.mapNotNull { it.measuredRollDegrees }
                attitudeNotes += buildString {
                    append("Inclinazione presa dalla gravità, non stimata: ")
                    append(
                        shots.indices.joinToString(" · ") {
                            "%.0f°→%.1f°".format(commanded[it], measuredTilts[it]!!)
                        },
                    )
                    if (slope != null) {
                        append(" (il gimbal si muove ×%.3f di quanto gli si chiede)".format(slope))
                    }
                    if (rolls.isNotEmpty()) {
                        append(
                            " · rollio dalla gravità (%s): ".format(if (tuning.gravityRoll) "applicato" else "solo letto") +
                                shots.joinToString(" · ") { "%s %+.2f°".format(it.label, it.measuredRollDegrees ?: 0f) },
                        )
                    }
                }
            }

            // Quanto è larga la lente **davvero**.
            //
            // La specifica dice venti millimetri equivalenti, che in 4:3 fanno 81,74°. Ma quello
            // descrive la lente, non il file: la camera del file ritaglia un pezzo, e quanto lo
            // sa solo lei. Con l'inclinazione data dalla gravità l'angolo fra due scatti della
            // stessa colonna è noto senza passare da nessuna ottica, quindi si può girare la
            // domanda al contrario: quale focale fa cadere i dettagli abbinati esattamente a
            // quell'angolo? Sulle nove foto la risposta è 77,07°, netta su tre coppie
            // indipendenti — quattro gradi e mezzo meno del catalogo.
            //
            // Finché non si misura, resta il numero dichiarato: meglio un dato di catalogo che
            // una misura inventata.
            //
            // Un numero messo a mano non si discute, e uno già misurato per questo obiettivo, a
            // questo zoom e formato, non si rimisura: il campo di una lente non cambia.
            val measuredFov = if (knownLens?.locked != true && (haveAttitude || anglesMeasured)) {
                measureLensFov(frames, placements, declaredLens, panKnown = anglesMeasured)
            } else {
                null
            }
            var lens = if (measuredFov != null) {
                lensNotes += ("Campo visivo misurato contro %s: %.2f° invece dei %.2f° " +
                    "dichiarati (la camera ritaglia il %.0f%% del fotogramma)").format(
                    if (anglesMeasured) "gli angoli letti dalla camera" else "la gravità",
                    measuredFov,
                    horizontalFovDegrees,
                    100f * (1f - tan(measuredFov.toRadians() / 2f) / tan(horizontalFovDegrees.toRadians() / 2f)),
                )
                PinholeLens(first.width, first.height, measuredFov)
            } else if (knownLens != null) {
                // Una fila sola non ha colonne contro cui misurare: qui si usa la misura già
                // fatta. Ripiegare sul catalogo voleva dire ricominciare da quattro gradi e mezzo
                // di errore, che poi finivano pure nella scala del pan.
                lensNotes += "Campo visivo già noto: %.2f° invece dei %.2f° di catalogo (%s)".format(
                    knownLens.fovDegrees,
                    horizontalFovDegrees,
                    if (knownLens.manual) "messo a mano nelle impostazioni" else "ritaglio misurato da un'unione precedente",
                )
                PinholeLens(first.width, first.height, knownLens.fovDegrees)
            } else {
                declaredLens
            }
            lensLocked = measuredFov != null || knownLens?.locked == true
            if (lensLocked) lensNotes += "Focale bloccata: una lente sola, uguale per tutte le foto"
            // Il ritaglio, in tangente: e' la frazione di fotogramma che la camera consegna, ed
            // e' quello che serve al pianificatore per distanziare gli scatti su una larghezza
            // vera invece che su una dichiarata. In gradi non si potrebbe riusare a zoom
            // diversi; in tangente si', perche' e' una frazione di sensore.
            val measuredCrop = measuredFov?.let {
                (tan(it.toRadians() / 2f) / tan(horizontalFovDegrees.toRadians() / 2f)).toFloat()
            }

            // La taratura del gimbal, prima di tutto il resto.
            //
            // Per mesi ho dato per buoni gli angoli scritti nei tag: li ha decisi l'app, li ha
            // eseguiti il gimbal, che vuoi che sbaglino. Misurandoli sulle nove foto della
            // spiaggia è saltato fuori che il passo verticale chiesto era 32,02° e quello
            // fatto ne misurava 42. Il 31% in più. Sempre lo stesso su tutte e tre le colonne,
            // quindi non rumore: un errore di scala, di quelli che nascono da una calibrazione
            // dei fine corsa che non torna.
            //
            // Va fatto per primo perché tutto il resto ne dipende: la livella cerca
            // l'orizzonte dove l'inclinazione dice che dovrebbe stare, e la rifinitura ha una
            // finestra di quattro gradi, che con dieci gradi di errore non serve a niente.
            val scaleNotes = mutableListOf<String>()
            var measuredPanScale: Float? = null
            var measuredTiltScale: Float? = null
            var measuredScale: GimbalScale? = null
            if (anglesMeasured) {
                scaleNotes += "Gimbal: angoli letti dalla camera a gimbal fermo, niente da verificare né da correggere"
            } else if (!wideSearch && tuning.calibrateGimbal && shots.size >= 3) {
                onProgress(0.06f, "Verifico gli angoli del gimbal")
                val scale = measureGimbalScale(frames, placements, lens, tiltIsKnown = haveAttitude)
                measuredScale = scale
                if (scale == null) {
                    scaleNotes += "Gimbal: non sono riuscito a verificare gli angoli, li prendo per buoni"
                } else {
                    val idle = abs(scale.pan - 1f) < SCALE_DEADBAND && abs(scale.tilt - 1f) < SCALE_DEADBAND
                    scaleNotes += tabellaDelleGiunzioni(scale)
                    if (idle) {
                        scaleNotes += ("Gimbal: angoli verificati su %d giunzioni verticali e %d " +
                            "orizzontali, si è mosso di quello che gli era stato chiesto")
                            .format(scale.tiltPairs, scale.panPairs)
                    } else {
                        // La misura esce di qui: chi ha chiamato la userà per correggere la
                        // taratura del gimbal, che è l'unico posto dove serve davvero. Correggerla
                        // qui rimette a posto questa panoramica; correggerla là rimette a posto
                        // anche la sovrapposizione dei prossimi scatti.
                        measuredPanScale = scale.pan
                        measuredTiltScale = scale.tilt
                        // Si scala attorno al centro della panoramica, non attorno allo zero del
                        // gimbal: quello che si misura è quanto **si è mosso**, e il punto da cui
                        // si è mosso è dove è cominciata la panoramica.
                        val centrePan = placements.map { it.panDegrees }.average().toFloat()
                        val centreTilt = placements.map { it.tiltDegrees }.average().toFloat()
                        placements = placements.map {
                            it.copy(
                                panDegrees = centrePan + (it.panDegrees - centrePan) * scale.pan,
                                tiltDegrees = centreTilt + (it.tiltDegrees - centreTilt) * scale.tilt,
                            )
                        }
                        scaleNotes += ("Gimbal fuori taratura: si muove ×%.2f in verticale e ×%.2f in " +
                            "orizzontale rispetto a quanto gli si chiede%s — angoli corretti qui, e la " +
                            "misura va anche nel profilo del gimbal, così i prossimi scatti si " +
                            "sovrappongono di quanto gli si chiede " +
                            "(misurato su %d giunzioni verticali e %d orizzontali)").format(
                            scale.tilt,
                            scale.pan,
                            if (scale.borrowed) ", uno dei due assi preso in prestito dall'altro" else "",
                            scale.tiltPairs,
                            scale.panPairs,
                        )
                    }
                }
            }

            // La livella: raddrizzare la panoramica, non i singoli fotogrammi.
            //
            // L'orizzonte è un cerchio massimo, e in tutte e tre le proiezioni un cerchio
            // massimo alla latitudine zero è una riga dritta. Se esce curvo — «il mare a
            // onde» — vuol dire che il nostro zero non è l'orizzontale vera: un cerchio
            // massimo inclinato di δ diventa una sinusoide di ampiezza δ, e non c'è
            // allineamento fra vicini che possa toglierla, perché **tutti i fotogrammi sono
            // storti insieme, e insieme combaciano benissimo**.
            //
            // Fin qui questa correzione girava solo quando gli angoli non c'erano — le foto
            // scelte a mano, con i tilt tutti a zero. Con gli angoli del gimbal non girava
            // mai: si dava per scontato che lo zero del gimbal fosse l'orizzontale vera. Ma
            // lo zero del gimbal è lo zero del *supporto*: basta la base appoggiata su un
            // sasso e tutta la panoramica nasce inclinata. È il motivo per cui la panoramica
            // a nove foto aveva il mare stondato anche nel fotogramma centrale, mentre quella
            // a tre — dove la livella girava — no.
            //
            // Il conto è lo stesso nei due casi, e adesso lo è anche il codice. Ogni
            // fotogramma dice: «il mio centro guarda alla latitudine `tilt`, e l'orizzonte lo
            // vedo `p` gradi sotto il centro». Quindi secondo lui l'orizzonte sta alla
            // latitudine `tilt − p`, che se il mondo fosse dritto varrebbe zero. La mediana di
            // quegli scarti è di quanto è storta l'intera panoramica, e si toglie **a tutti
            // uguale**: una rotazione sola del mondo, che raddrizza l'orizzonte senza toccare
            // di un centesimo la geometria fra un fotogramma e l'altro.
            //
            // Uguale per tutti è la parte che conta. Dare a ogni fotogramma la sua misura —
            // com'era fino a ieri — vuol dire ruotare ognuno di un angolo diverso: ognuno si
            // porta dietro la sua sinusoide, e il mare va a onde con una gobba per foto.
            val levelNotes = mutableListOf<String>()
            run {
                val forced = tuning.cameraPitchDegrees
                if (abs(forced) > 0.05f) {
                    // A mano vale come misura assoluta: la camera guardava in su di tanto.
                    placements = placements.map { it.copy(tiltDegrees = it.tiltDegrees + forced) }
                    levelNotes += "Orizzonte: camera a %+.1f° (impostata a mano)".format(forced)
                    return@run
                }
                if (!tuning.levelHorizon) return@run
                if (haveAttitude) {
                    // Non c'è niente da raddrizzare: le inclinazioni sono già quelle vere,
                    // riferite all'orizzontale della gravità. Cercare l'orizzonte nell'immagine
                    // qui vorrebbe dire misurare peggio una cosa già misurata bene.
                    levelNotes += "Orizzonte: non serve cercarlo, l'inclinazione viene dalla gravità"
                    return@run
                }

                // Un fotogramma per core: la misura dell'orizzonte è indipendente per ognuno.
                // Chi ha l'orizzonte fuori inquadratura si scarta subito, senza cercarlo.
                val lines = frames.mapIndexed { index, frame ->
                    val expected = horizonRowFor(placements[index].tiltDegrees, lens, frame.height)
                    async(Dispatchers.Default) { estimateHorizon(frame, lens, expected) }
                }.awaitAll()
                val seen = lines.indices.filter { lines[it] != null }
                if (seen.size < HORIZON_MIN_FRAMES) {
                    levelNotes += "Orizzonte trovato in %d foto su %d: troppo poche, la tela resta com'è"
                        .format(seen.size, frames.size)
                    return@run
                }

                // Quante incognite ci si può permettere.
                //
                // La panoramica storta ne ha tre: il beccheggio, e l'inclinazione dell'asse in
                // ampiezza e verso. Ma le ultime due si leggono solo confrontando foto che
                // guardano da parti diverse: se l'orizzonte si vede in due foto vicine, la
                // sinusoide che ci si adatta sopra è un'invenzione, non una misura. Misurato
                // sulle nove foto della spiaggia, dove l'orizzonte si vede in due: con l'asse
                // l'escursione dell'orizzonte finito è 0,50°, con il solo beccheggio 0,38°.
                // Meno incognite, risultato migliore.
                //
                // Quindi l'asse si stima solo se ci sono almeno tre foto e almeno novanta gradi
                // di azimut fra la prima e l'ultima; se no, il beccheggio da solo, preso con la
                // mediana perché una foto sbagliata non tiri il risultato.
                val spread = seen.maxOf { placements[it].panDegrees } -
                    seen.minOf { placements[it].panDegrees }
                val axisMeasurable = seen.size >= HORIZON_AXIS_MIN_FRAMES && spread >= HORIZON_AXIS_MIN_SPREAD
                if (!axisMeasurable) {
                    val offsets = seen.map { placements[it].tiltDegrees - lines[it]!!.pitchDegrees }.sorted()
                    val pitchOnly = if (offsets.size % 2 == 1) {
                        offsets[offsets.size / 2]
                    } else {
                        (offsets[offsets.size / 2 - 1] + offsets[offsets.size / 2]) / 2f
                    }
                    if (abs(pitchOnly) > MAX_CAMERA_PITCH_DEGREES) {
                        levelNotes += ("Orizzonte: la misura dice beccheggio %+.1f°, troppo per essere " +
                            "vera — la tela resta com'è").format(pitchOnly)
                        return@run
                    }
                    if (abs(pitchOnly) < HORIZON_LEVEL_DEADBAND) {
                        levelNotes += "Orizzonte già in bolla: niente da raddrizzare"
                        return@run
                    }
                    placements = placements.map { it.copy(tiltDegrees = it.tiltDegrees - pitchOnly) }
                    levelNotes += ("Panoramica raddrizzata: la camera guardava in su di %.2f° " +
                        "(orizzonte visto in %d foto su %d, %.0f%% di colonne d'accordo; troppo " +
                        "vicine fra loro per misurare anche l'asse)").format(
                        -pitchOnly,
                        seen.size,
                        frames.size,
                        100f * seen.maxOf { lines[it]!!.agreement },
                    )
                    return@run
                }

                // Le tre incognite della panoramica storta.
                //
                // Ogni foto in cui si vede l'orizzonte ne dà **due** di equazioni, non una:
                // dove passa la retta (il beccheggio) e quanto pende (il rollio).
                val normal = DoubleArray(9)
                val target = DoubleArray(3)
                val row = DoubleArray(3)
                fun accumulate(y: Double) {
                    for (i in 0 until 3) {
                        target[i] += row[i] * y
                        for (j in 0 until 3) normal[i * 3 + j] += row[i] * row[j]
                    }
                }
                for (i in seen) {
                    val line = lines[i]!!
                    val pan = placements[i].panDegrees.toRadians()
                    // Dove passa: H(pan) = inclinazione nominale − beccheggio misurato.
                    row[0] = 1.0
                    row[1] = sin(pan).toDouble()
                    row[2] = cos(pan).toDouble()
                    accumulate((placements[i].tiltDegrees - line.pitchDegrees).toDouble())
                    // Quanto pende: il rollio visto nell'immagine è l'opposto della derivata.
                    row[0] = 0.0
                    row[1] = -cos(pan).toDouble()
                    row[2] = sin(pan).toDouble()
                    accumulate(line.rollDegrees.toDouble())
                }
                val solution = solveLinearSystem(3, normal, target)
                if (solution == null) {
                    levelNotes += "Orizzonte: le misure non bastano a determinare l'inclinazione"
                    return@run
                }
                val pitch = solution[0].toFloat()
                val sinPart = solution[1].toFloat()
                val cosPart = solution[2].toFloat()
                val axis = sqrt(sinPart * sinPart + cosPart * cosPart)
                if (abs(pitch) > MAX_CAMERA_PITCH_DEGREES || axis > MAX_RIG_TILT_DEGREES) {
                    levelNotes += ("Orizzonte: la misura dice beccheggio %+.1f° e asse %.1f°, " +
                        "troppo per essere vera — la tela resta com'è").format(pitch, axis)
                    return@run
                }
                if (abs(pitch) < HORIZON_LEVEL_DEADBAND && axis < HORIZON_LEVEL_DEADBAND) {
                    levelNotes += "Orizzonte già in bolla: niente da raddrizzare"
                    return@run
                }

                placements = placements.map { placement ->
                    val pan = placement.panDegrees.toRadians()
                    val horizon = pitch + sinPart * sin(pan) + cosPart * cos(pan)
                    val slope = sinPart * cos(pan) - cosPart * sin(pan)
                    // Il segno del rollio non l'ho dedotto, l'ho misurato: sul mondo di prova,
                    // con l'asse inclinato di 2,5°, l'escursione dell'orizzonte passa da 6,55°
                    // a 4,45° con il meno e peggiora a 7,10° con il più. Il 4,45 è il fondo:
                    // è quello che si misura anche su una base perfettamente in bolla.
                    placement.copy(
                        tiltDegrees = placement.tiltDegrees - horizon,
                        rollDegrees = placement.rollDegrees - slope,
                    )
                }
                levelNotes += ("Panoramica raddrizzata: beccheggio %+.2f°, asse inclinato %.2f° " +
                    "verso %.0f° (orizzonte visto in %d foto su %d)").format(
                    -pitch,
                    axis,
                    (atan2(sinPart, cosPart).toDegrees() + 360f) % 360f,
                    seen.size,
                    frames.size,
                )
            }

            // La cucitura campiona dagli originali a piena risoluzione (uno per volta, in
            // memoria nativa): la copia di lavoro serve solo all'allineamento. Quindi la
            // tela può chiedere la densità dei pixel veri, non quella della copia ridotta.
            val sourceScale = frames.minOf { frame ->
                if (frame.sourceLongSide > 0) {
                    frame.sourceLongSide.toFloat() / max(frame.width, frame.height)
                } else {
                    1f
                }
            }.coerceAtLeast(1f)
            val fullResSampling = tuning.sampleFromOriginals && heapMb >= 384 && sourceScale > 1.05f
            val requestedDensity = lens.imageWidth / lens.horizontalFovDegrees *
                (if (fullResSampling) sourceScale else 1f)

            // La proiezione: cilindrica per le panoramiche normali — è quella delle file
            // singole, e tiene le altezze naturali vicino all'orizzonte — ma equirettangolare
            // per la sferica, perché è l'unica che arriva ai poli ed è l'unica che un
            // visualizzatore 360° sa leggere.
            val provisional = PanoramaCanvas.covering(
                placements = placements,
                lens = lens,
                requestedPixelsPerDegree = chooseDensity(placements, lens, heapMb, requestedDensity),
                maximumLongSide = CANVAS_HARD_CAP_LONG_SIDE,
                projection = projectionFor(placements, lens, fillNadir),
                verticalLimitDegrees = tuning.verticalLimitDegrees,
            )

            onProgress(0.10f, "Allineo i fotogrammi")
            val refineStartedAt = System.currentTimeMillis()
            val refineCpuAt = coreMillis()
            var refinement = refine(
                frames = frames,
                initial = placements,
                lens = lens,
                canvas = provisional,
                wideSearch = wideSearch,
                attitudeKnown = haveAttitude,
                panKnown = anglesMeasured,
            )
            if (tuning.barrelAuto) {
                // Quanto può scostarsi la focale mentre si misura il barilotto: niente se l'ha
                // messa a mano l'utente, poco se è misurata, di più se è solo quella di catalogo.
                val focalTolerance = when {
                    knownLens?.manual == true -> 0.001f
                    lensLocked -> 0.01f
                    else -> 0.04f
                }
                val barrel = BarrelEstimator.estimate(refinement.joints, lens, focalTolerance)
                var applied = false
                if (barrel.outcome == BarrelVerdict.Outcome.CORRECT) {
                    // Con la lente giusta l'allineamento si rifà da capo: ritoccare quello vecchio
                    // lascerebbe a pan e rollio l'errore che si erano presi per compensare.
                    onProgress(0.10f, "Barilotto trovato: riallineo con la lente corretta")
                    val again = refine(
                        frames = frames,
                        initial = placements,
                        lens = barrel.lens,
                        canvas = provisional,
                        wideSearch = wideSearch,
                        attitudeKnown = haveAttitude,
                        panKnown = anglesMeasured,
                    )
                    // L'ultima parola è alle foto: se con la lente corretta si agganciano meno
                    // dettagli di prima, si tiene l'allineamento di prima.
                    applied = again.aligned.count { it } >= refinement.aligned.count { it } &&
                        again.joints.sumOf { it.points.size } >= refinement.joints.sumOf { it.points.size } * 9 / 10
                    if (applied) {
                        refinement = again
                        lens = barrel.lens
                    }
                }
                lensNotes += barrelNote(barrel, applied, sourceScale)
            }
            val refineSeconds = (System.currentTimeMillis() - refineStartedAt) / 1000f
            val refineCores = coresUsed(refineCpuAt, refineStartedAt)
            placements = refinement.placements

            // La fase intermedia. Va qui e in nessun altro punto: i fotogrammi sono allineati —
            // quindi l'anteprima mostra la panoramica vera e non un'ipotesi — ma la tela non è
            // ancora stata dimensionata, e la sua forma dipende proprio da quello che si sta per
            // scegliere. Un passo prima non ci sarebbe niente da vedere, un passo dopo sarebbe
            // troppo tardi. Le copie di lavoro sono ancora aperte, ed è l'anteprima a servirsene.
            // Il punto di vista che vale davvero: quello passato dal lavoro, o quello scelto
            // adesso nell'anteprima. Serve piu` avanti, perche` porta anche il ritaglio.
            var chosenView: PanoramaView? = view
            if (view != null) {
                applyPointOfView(view, levelNotes) { placements = it(placements) }
            } else if (onPreview != null) {
                onProgress(0.32f, "Scegli da dove guardarla")
                val fit = if (tuning.photometric) fitPhotometric(refinement.photometric, frames.size) else null
                val previewCorrections = frames.mapIndexed { i, frame ->
                    FrameCorrection(
                        fit?.gains?.getOrNull(i) ?: 1f,
                        fit?.vignetteA ?: 0f,
                        fit?.vignetteB ?: 0f,
                        frame.width,
                        frame.height,
                    )
                }
                val answer = onPreview(
                    PreviewPainter(
                        frames = frames,
                        placements = placements,
                        corrections = previewCorrections,
                        lens = lens,
                        fillNadir = fillNadir,
                        suggested = PanoramaView(verticalLimitDegrees = tuning.verticalLimitDegrees),
                    ),
                )
                when (answer) {
                    is AfterPreview.StopHere -> {
                        frames.forEach { it.releaseWorkingData() }
                        throw PreviewStopped(answer.view)
                    }
                    is AfterPreview.Leave -> {
                        frames.forEach { it.releaseWorkingData() }
                        throw PreviewLeft()
                    }
                    is AfterPreview.Stitch -> answer.view?.let {
                        chosenView = it
                        applyPointOfView(it, levelNotes) { turn -> placements = turn(placements) }
                    }
                }
            }
            frames.forEach { it.releaseWorkingData() }

            // La tela si rifà sulle posizioni **corrette**, non su quelle di partenza.
            //
            // Era un bug vero e con un sintomo preciso: la tela veniva dimensionata sugli
            // angoli nominali, poi l'allineamento spostava i fotogrammi, e quelli spostati
            // sporgevano oltre il bordo — dove non c'è tela non si dipinge, e quel pezzo di
            // foto spariva. Con correzioni di un grado non si notava; con una correzione di
            // venticinque gradi se ne perdeva un quarto. «Manca anche una parte della foto»
            // era esattamente questo.
            val projection = projectionFor(placements, lens, fillNadir)
            val canvas = PanoramaCanvas.covering(
                placements = placements,
                lens = lens,
                requestedPixelsPerDegree = chooseDensity(placements, lens, heapMb, requestedDensity),
                maximumLongSide = CANVAS_HARD_CAP_LONG_SIDE,
                projection = projection,
                verticalLimitDegrees = tuning.verticalLimitDegrees,
            )
            if (!fillNadir) {
                val reach = verticalReach(placements, lens)
                if (projection != tuning.projection) {
                    levelNotes += ("Proiezione: %s invece di %s — la panoramica arriva a %.0f° " +
                        "dall'orizzonte, dove la %s allungherebbe i pixel di %.1f volte in " +
                        "verticale: pixel che nelle foto non ci sono e che la tela dovrebbe " +
                        "inventarsi.").format(
                        projection.label,
                        tuning.projection.label,
                        reach,
                        tuning.projection.label.lowercase(),
                        verticalStretch(tuning.projection, reach),
                    )
                }
                levelNotes += deformationNote(projection, reach)
            }

            onProgress(0.35f, "Unisco e sfumo le giunzioni")
            val composeDetail = mutableListOf<String>()
            val composeStartedAt = System.currentTimeMillis()
            val composeCpuAt = coreMillis()
            var bitmap = compose(
                frames, placements, lens, canvas, refinement.aligned,
                fullResSampling, refinement.photometric, refinement.warps, composeDetail,
            )
            val composeSeconds = (System.currentTimeMillis() - composeStartedAt) / 1000f
            val composeCores = coresUsed(composeCpuAt, composeStartedAt)
            // Di quale misura ci si puo` fidare abbastanza da riscriverci sopra il profilo.
            //
            // Una panoramica di quattro scatti ha misurato una sola giunzione e ha riscritto un
            // profilo che veniva da nove: il giro dopo, le nove lo hanno riscritto indietro. Il
            // profilo faceva avanti e indietro a ogni unione, e nessuna delle due misure era
            // sbagliata — semplicemente il gimbal non e` lineare, e chi misura poco misura un
            // tratto di corsa, non la corsa.
            //
            // Quindi il profilo si tocca solo con abbastanza materiale sotto: abbastanza scatti,
            // e abbastanza giunzioni **su quell'asse**. Un asse che ha preso in prestito il
            // fattore dell'altro non ha misurato niente, e non conta.
            val enoughShots = shots.size >= CALIBRATION_MIN_SHOTS
            val panPairs = measuredScale?.panPairs ?: 0
            val tiltPairs = measuredScale?.tiltPairs ?: 0
            val borrowed = measuredScale?.borrowed ?: false
            val tiltLevels = shots.map { it.tiltDegrees }.distinct().size
            val trustPan = enoughShots && !borrowed && panPairs >= CALIBRATION_MIN_JUNCTIONS
            // Il verticale dalla gravita` non passa dalle giunzioni: quello che gli serve e`
            // avere abbastanza altezze diverse per tirare una retta che significhi qualcosa.
            val trustTilt = enoughShots && if (tiltScaleFromGravity != null) {
                tiltLevels >= CALIBRATION_MIN_TILT_LEVELS
            } else {
                !borrowed && tiltPairs >= CALIBRATION_MIN_JUNCTIONS
            }
            if (measuredPanScale != null && !trustPan) {
                scaleNotes += ("Taratura: la misura orizzontale (×%.3f) resta a questa panoramica " +
                    "e non tocca il profilo — %s")
                    .format(measuredPanScale, whyNotTrusted(enoughShots, shots.size, panPairs, borrowed))
            }
            if ((tiltScaleFromGravity ?: measuredTiltScale) != null && !trustTilt) {
                scaleNotes += ("Taratura: la misura verticale (×%.3f) resta a questa panoramica " +
                    "e non tocca il profilo — %s").format(
                    tiltScaleFromGravity ?: measuredTiltScale,
                    if (!enoughShots) {
                        "servono almeno %d scatti, qui sono %d".format(CALIBRATION_MIN_SHOTS, shots.size)
                    } else if (tiltScaleFromGravity != null) {
                        "servono almeno %d altezze diverse, qui sono %d".format(
                            CALIBRATION_MIN_TILT_LEVELS, tiltLevels,
                        )
                    } else {
                        whyNotTrusted(true, shots.size, tiltPairs, borrowed)
                    },
                )
            }

            val patchedRows = if (fillNadir) {
                onProgress(0.97f, "Chiudo il buco sotto")
                fillNadirHole(bitmap)
            } else {
                0
            }

            // I bordi neri non sono la panoramica: sono la tela rettangolare attorno a una
            // copertura che non lo è. Si ritagliano, tranne che sulla sferica: lì la tela 2:1
            // È il formato, e chi la guarda a 360° la vuole intera.
            val notes = refinement.notes.toMutableList()
            notes.add(
                0,
                "Tela ${canvas.width}×${canvas.height} a %.1f px/grado · %s (%d MB in memoria, heap $heapMb MB) · "
                    .format(
                        canvas.pixelsPerDegree,
                        canvas.projection.label,
                        canvas.width.toLong() * canvas.height * 4L / (1024L * 1024L),
                    ) +
                    if (fullResSampling) {
                        "cucitura dagli originali a piena risoluzione (×%.1f rispetto ai %d px di lavoro)"
                            .format(sourceScale, workingLongSide)
                    } else {
                        "cucitura dalla copia di lavoro a $workingLongSide px"
                    },
            )
            notes += memory.describe()
            notes += composeDetail
            notes += ("Dentro l'allineamento: dettagli riconosciuti %.1f s (%.1f core) · " +
                "ricerca a piramide %.1f s (%.1f core) · punti di controllo %.1f s (%.1f core)").format(
                featureMillis / 1000f, share(featureCpuMillis, featureMillis),
                searchMillis / 1000f, share(searchCpuMillis, searchMillis),
                pointMillis / 1000f, share(pointCpuMillis, pointMillis),
            )
            notes += ("Tempi: allineamento %.0f s · cucitura %.0f s — riconoscimento %.0f s · " +
                "fusione %.0f s · pittura %.0f s · possessori %.0f s · apertura originali %.0f s" +
                (if (prefetchedFrames > 0) " ($prefetchedFrames aperti in anticipo)" else "") +
                " · lettura delle copie di lavoro %.1f s").format(
                refineSeconds,
                composeSeconds,
                recogniseMillis / 1000f,
                blendMillis / 1000f,
                paintMillis / 1000f,
                ownerMillis / 1000f,
                decodeMillis / 1000f,
                loadMillis / 1000f,
            )
            // Il tempo della scheda non è un tempo in più: sta già dentro riconoscimento e
            // pittura. Separarlo dice l'unica cosa che serve per la mossa successiva — se il
            // collo di bottiglia è ancora il disegno o si è spostato sul riporto.
            if (blendMillis > 0L) {
                // Quanti core hanno davvero lavorato, in media, mentre la fase girava.
            //
            // È il numero che dice se conviene parallelizzare ancora, e non si può dedurre dai
            // tempi: una fase che dura dieci secondi può tenere otto core occupati — e allora
            // non c'è niente da spartire — oppure uno solo, e allora ce ne sono sette fermi.
            // Il tempo di calcolo di tutti i fili diviso il tempo passato è esattamente questo.
            // La scheda sta sulla stessa riga dei core, perché è la stessa domanda: quanta
            // della macchina sto usando. Metterla dieci righe più in giù, in mezzo ai tempi,
            // voleva dire non farla trovare.
            val composeMillis = max(1L, (composeSeconds * 1000).toLong())
            notes += "Resa dei core (su %d): allineamento %.1f · cucitura %.1f%s".format(
                Runtime.getRuntime().availableProcessors(),
                refineCores,
                composeCores,
                when {
                    gpuBusyMillis <= 0L && !gpuTimerReady -> " · scheda grafica: non misurabile su questo driver"
                    gpuBusyMillis <= 0L -> " · scheda grafica ferma"
                    else -> " · scheda grafica occupata il %.0f%% della cucitura (%.1f s su %.0f s)"
                        .format(100f * gpuBusyMillis / composeMillis, gpuBusyMillis / 1000f, composeSeconds)
                },
            )
            notes += ("Dentro la fusione: griglia ridotta %.1f s (%.1f core) · " +
                    "piramidi %.1f s (%.1f core) · riporto a piena risoluzione %.1f s (%.1f core)").format(
                    blendGridMillis / 1000f, share(blendGridCpuMillis, blendGridMillis),
                    blendPyramidMillis / 1000f, share(blendPyramidCpuMillis, blendPyramidMillis),
                    blendApplyMillis / 1000f, share(blendApplyCpuMillis, blendApplyMillis),
                )
            }
            if (gpuDrawMillis + gpuMergeMillis + gpuUploadMillis > 0L) {
                notes += ("Di cui sulla scheda grafica: disegno %.1f s · riporto sulla tela %.1f s " +
                    "(in parallelo col disegno) · caricamento delle sorgenti %.1f s").format(
                    gpuDrawMillis / 1000f,
                    gpuMergeMillis / 1000f,
                    gpuUploadMillis / 1000f,
                )
                // Dentro quel «disegno» ci sono due cose diverse: il calcolo della scheda e
                // l'attesa della rilettura. Se il calcolo è piccolo e l'attesa grande, il
                // collo di bottiglia non è lo shader — è il travaso dei pixel, e si cura
                // rileggendo in modo asincrono invece di riscrivere il codice del disegno.
                notes += if (gpuTimerReady) {
                    ("Dentro la scheda: calcolo %.1f s (dichiarato da lei) · rilettura e attesa " +
                        "%.1f s · sta ferma per il %.0f%% della cucitura")
                        .format(
                            gpuBusyMillis / 1000f,
                            gpuReadMillis / 1000f,
                            100f - 100f * gpuBusyMillis / max(1L, (composeSeconds * 1000).toLong()),
                        )
                } else {
                    ("Dentro la scheda: rilettura e attesa %.1f s · il cronometro della scheda " +
                        "non c'è su questo driver, quindi il tempo di calcolo non è misurabile")
                        .format(gpuReadMillis / 1000f)
                }
            }
            // Il ritaglio disegnato a mano, prima di quello automatico.
            //
            // Chi ha tirato il rettangolo sull'anteprima ha già deciso cosa tenere, e lo ha
            // deciso guardando: qui non c'è niente da interpretare, solo da tagliare. Le
            // frazioni valgono per la tela vera come valevano per l'anteprima, che è dieci
            // volte più piccola — ed è il motivo per cui sono frazioni e non pixel.
            chosenView?.takeIf { it.cropped }?.let { crop ->
                onProgress(0.97f, "Ritaglio come hai chiesto")
                val left = (crop.cropLeft * bitmap.width).toInt().coerceIn(0, bitmap.width - 2)
                val top = (crop.cropTop * bitmap.height).toInt().coerceIn(0, bitmap.height - 2)
                val right = (crop.cropRight * bitmap.width).toInt().coerceIn(left + 2, bitmap.width)
                val bottom = (crop.cropBottom * bitmap.height).toInt().coerceIn(top + 2, bitmap.height)
                val before = "${bitmap.width}×${bitmap.height}"
                val cut = Bitmap.createBitmap(bitmap, left, top, right - left, bottom - top)
                if (cut !== bitmap) bitmap.recycle()
                bitmap = cut
                notes += "Ritaglio a mano: da $before a ${bitmap.width}×${bitmap.height}"
            }
            if (!fillNadir) {
                onProgress(0.98f, "Ritaglio il nero ai bordi")
                lastCropBlackShare = 0f
                val before = "${bitmap.width}×${bitmap.height}"
                bitmap = cropBlackEdges(
                    bitmap,
                    allowColumns = canvas.horizontalDegrees < PanoramaCanvas.FULL_TURN_DEGREES - 0.5f,
                )
                if ("${bitmap.width}×${bitmap.height}" != before) {
                    // Il nero rimasto dentro il rettangolo è la sola cosa che dice se il
                    // ritaglio ha finito il lavoro o si è fermato sul limite del «mai più di
                    // metà». Senza, un merletto nero in cima si scopre solo guardando.
                    val resta = if (lastCropBlackShare > EDGE_EMPTY_TOLERANCE) {
                        ", resta il %.1f%% di nero dentro (il ritaglio non mangia mai più di metà)"
                            .format(lastCropBlackShare * 100)
                    } else {
                        ""
                    }
                    notes += "Ritaglio: da $before a ${bitmap.width}×${bitmap.height}, " +
                        "via il nero ai bordi$resta"
                }
            }

            // Le copie di lavoro sono già state liberate una per una a fine cucitura; questa
            // è la rete per chi non fosse arrivato fin lì. Riciclare due volte non fa niente.
            frames.forEach { it.bitmap.recycle() }
            onProgress(1f, "Panoramica pronta")

            // La sovrapposizione **misurata** fra fotogrammi vicini, che è la cosa che decide
            // se una cucitura può venire bene. Sotto una decina di gradi non c'è abbastanza
            // materiale in comune né per allinearsi né per nascondere una giunzione: meglio
            // dirlo, perché non è un difetto del programma ma di come sono state scattate.
            val verdict = refinement.verdict.toMutableList()
            verdict.addAll(0, levelNotes)
            verdict.addAll(0, scaleNotes)
            verdict.addAll(0, attitudeNotes)
            verdict.addAll(0, lensNotes)
            val located = shots.count { it.fromCoordinates }
            verdict.add(
                0,
                if (located > 0) {
                    "Coordinate di scatto usate per $located foto su ${shots.size}"
                } else {
                    "Nessuna coordinata di scatto: posizioni ritrovate guardando le foto"
                },
            )
            if (placements.size >= 2) {
                var tightest = Float.MAX_VALUE
                for (k in 1 until placements.size) {
                    val gap = abs(wrapDegrees(placements[k].effectivePan - placements[k - 1].effectivePan))
                    tightest = min(tightest, lens.horizontalFovDegrees - gap)
                }
                verdict.add(
                    0,
                    if (tightest < MIN_HEALTHY_OVERLAP_DEGREES) {
                        "⚠ Sovrapposizione minima %.0f°: poca roba in comune, la giunzione si vedrà"
                            .format(tightest)
                    } else {
                        "Sovrapposizione minima %.0f°".format(tightest)
                    },
                )
            }
            StitchOutcome(
                bitmap = bitmap,
                report = StitchReport(
                    frames = frames.size,
                    canvasWidth = bitmap.width,
                    canvasHeight = bitmap.height,
                    coverageHorizontalDegrees = canvas.horizontalDegrees,
                    coverageVerticalDegrees = canvas.verticalDegrees,
                    refinements = notes,
                    worstCorrectionDegrees = refinement.worstCorrection,
                    nadirPatchRows = patchedRows,
                    measuredFrameCropFactor = measuredCrop,
                    centerTiltDegrees = canvas.centerTiltDegrees,
                    pixelsPerDegree = canvas.pixelsPerDegree,
                    projection = canvas.projection,
                    verdict = verdict,
                    // Quello che esce di qui riscrive il profilo del gimbal, e un profilo si
                    // riscrive solo su una misura che vale. La correzione di *questa*
                    // panoramica e` gia` stata fatta sopra e resta: quella la si vuole sempre.
                    gimbalScalePan = measuredPanScale.takeIf { trustPan },
                    // Sul verticale vince la gravità: quella misura non passa dalla lente né
                    // dai dettagli abbinati, quindi non può portarsi dietro i loro errori.
                    gimbalScaleTilt = (tiltScaleFromGravity ?: measuredTiltScale).takeIf { trustTilt },
                ),
            )
        }
    }

    /**
     * Quanti pixel per grado può permettersi la tela, dai conti e non da un numero fisso.
     *
     * La memoria della cucitura è prevedibile prima di cominciare: per ogni fotogramma
     * servono i pesi dell'intera finestra (4 byte a pixel) e la fusione multibanda solo sul
     * rettangolo che racchiude le sovrapposizioni con i fotogrammi già cuciti (~64 byte a
     * pixel), più la mappa dei possessori sull'intera tela (1 byte a pixel). Tutte queste
     * aree crescono col quadrato della densità: si prende il fotogramma più caro, si divide
     * il budget, e la radice è la densità. Le sovrapposizioni si stimano dagli angoli
     * pianificati, allargati di [OVERLAP_SLACK_DEGREES] perché la rifinitura li sposterà.
     */
    /**
     * Quanto in alto e in basso arriva la panoramica, in gradi dall'orizzonte.
     *
     * È il numero che decide se una proiezione è utilizzabile: ognuna ha una latitudine oltre
     * la quale non ci arriva, e la tela non lo dice — ci arriva e basta, clampando.
     */
    private fun verticalReach(placements: List<FramePlacement>, lens: PinholeLens): Float =
        verticalReachOf(placements, lens, tuning.verticalLimitDegrees)

    /**
     * La proiezione che la tela può davvero reggere, che non sempre è quella chiesta.
     *
     * La cilindrica è la scelta giusta per una fila sola: vicino all'orizzonte tiene le
     * altezze naturali. Ma `y = R·tan(latitudine)` esplode, e a settantacinque gradi si ferma
     * del tutto. Su una panoramica a tre file — dove si arriva a settantotto gradi — succedono
     * due cose, entrambe brutte: la tela diventa **tre volte più alta** per rappresentare
     * pixel che nessuno guarderà, e tutto quello che sta oltre il limite viene schiacciato
     * sull'ultima riga, cioè la fila di sopra e quella di sotto **spariscono**.
     *
     * Quindi la scelta di chi scatta vale finché la geometria la regge, e oltre si scende
     * alla prima che ce la fa — dicendolo nel log, perché un cambio silenzioso di proiezione
     * è esattamente il genere di cosa che poi non si spiega guardando il risultato.
     */
    /**
     * Di quanto una proiezione allarga il pixel più lontano dall'orizzonte.
     *
     * È il numero che conta davvero, e non è l'angolo: la cilindrica moltiplica la scala
     * verticale per `1/cos²`, Mercatore per `1/cos`, l'equirettangolare per niente. A
     * trentacinque gradi la cilindrica stira di una volta e mezza — si vede appena. A
     * sessantacinque stira di **cinque volte e mezza**, e Mercatore di due e mezza: quei
     * pixel la tela deve inventarseli, perché nella foto non ci sono. Il file diventa enorme
     * e il dettaglio no — è esattamente l'aria di «risoluzione altissima e immagine molle».
     */
    private fun verticalStretch(projection: StitchProjection, reachDegrees: Float): Float =
        verticalStretchOf(projection, reachDegrees)

    /**
     * Di quanto la stessa proiezione allarga quel pixel nell'altro senso.
     *
     * Tutte e tre allargano in orizzontale della secante della latitudine: e` la larghezza del
     * parallelo, che verso il polo si accorcia sulla sfera e sulla tela no. Cambia solo cosa
     * fanno in verticale, ed e` per questo che le forme si conservano soltanto in Mercatore.
     */
    private fun horizontalStretch(projection: StitchProjection, reachDegrees: Float): Float =
        horizontalStretchOf(projection, reachDegrees)

    /**
     * Quanto deforma il cielo alto, e che cosa costerebbe tagliarlo.
     *
     * È la riga che mancava, ed è quella che risponde a «i rami in alto sono tiratissimi». Non è
     * un difetto della cucitura: una sfera non sta su un foglio, e vicino allo zenit qualcosa
     * deve cedere per forza. Cambia solo **che cosa** cede. L'equirettangolare tiene le altezze e
     * allarga le larghezze; la cilindrica fa l'opposto e in più diventa altissima; la Mercatore è
     * l'unica che non deforma le **forme** — allunga tutto uguale — al prezzo di un'immagine
     * più alta.
     *
     * E siccome la densità della tela la decide l'area totale, tagliare il cielo più alto
     * restituisce larghezza: sono gli stessi pixel spesi meglio.
     */
    private fun deformationNote(projection: StitchProjection, reach: Float): String {
        val secant = 1f / cos(min(reach, 88f).toRadians())
        val cosa = when (projection) {
            StitchProjection.EQUIRECTANGULAR ->
                "allarga i pixel di %.1f volte in orizzontale".format(secant)
            StitchProjection.CYLINDRICAL ->
                "li allunga di %.1f volte in verticale".format(secant * secant)
            StitchProjection.MERCATOR ->
                "li ingrandisce di %.1f volte, ma uguale nei due sensi: le forme restano".format(secant)
        }
        return buildString {
            append("Deformazione in cima: a %.0f° dall'orizzonte la %s %s. ".format(
                reach, projection.label.lowercase(), cosa,
            ))
            if (tuning.verticalLimitDegrees > 0f) {
                append("La tela è già limitata a %.0f°.".format(tuning.verticalLimitDegrees))
            } else {
                val suggested = SUGGESTED_VERTICAL_LIMIT
                if (reach > suggested + 3f) {
                    val ridotta = 1f / cos(suggested.toRadians())
                    append(
                        ("Limitando la tela a %.0f° la deformazione scenderebbe a %.1f volte e la " +
                            "panoramica verrebbe più larga di circa il %.0f%%, perché gli stessi " +
                            "pixel coprirebbero meno cielo.").format(
                            suggested,
                            if (projection == StitchProjection.CYLINDRICAL) ridotta * ridotta else ridotta,
                            100f * (sqrt(reach / suggested) - 1f),
                        ),
                    )
                }
            }
        }
    }

    /**
     * Applica il punto di vista scelto: gira i fotogrammi e riscrive la ricetta.
     *
     * Una funzione sola per le due strade — chi ha appena guardato e chi aveva guardato ieri —
     * perche` se divergessero la panoramica salvata dal job verrebbe diversa da quella
     * dell'anteprima, e sarebbe il genere di differenza che poi non si spiega guardando il
     * risultato.
     */
    private fun applyPointOfView(
        view: PanoramaView,
        notes: MutableList<String>,
        turn: ((List<FramePlacement>) -> List<FramePlacement>) -> Unit,
    ) {
        if (view.turned) turn { placements -> placements.map { it.seenFrom(view) } }
        tuning = tuning.copy(
            projection = view.projection ?: tuning.projection,
            verticalLimitDegrees = view.verticalLimitDegrees,
            // Il fuoco deciso per questa panoramica vince sull'impostazione generale: chi ha
            // guardato *questa* anteprima ne sa di più di una casella nelle impostazioni.
            focusAwareSeam = view.focusSeam ?: tuning.focusAwareSeam,
            focusStrength = view.focusStrength ?: tuning.focusStrength,
        )
        notes += ("Punto di vista scelto a mano: pan %+.1f° · inclinazione %+.1f° · rollio %+.1f° · %s%s%s")
            .format(
                view.panDegrees, view.tiltDegrees, view.rollDegrees,
                tuning.projection.label,
                if (view.verticalLimitDegrees > 0f) {
                    " · tela fino a %.0f° dall'orizzonte".format(view.verticalLimitDegrees)
                } else {
                    ""
                },
                when (view.focusSeam) {
                    true -> " · tiene la parte più a fuoco (peso ×%.1f)".format(
                        view.focusStrength ?: tuning.focusStrength,
                    )
                    false -> " · non guarda la messa a fuoco"
                    null -> ""
                },
            )
    }

    /** Perché una misura non basta a riscrivere il profilo, detto a chi legge il verdetto. */
    private fun whyNotTrusted(enoughShots: Boolean, shots: Int, pairs: Int, borrowed: Boolean): String = when {
        !enoughShots -> "servono almeno %d scatti, qui sono %d".format(CALIBRATION_MIN_SHOTS, shots)
        borrowed -> "quell'asse non è stato misurato, ha preso in prestito il fattore dell'altro"
        else -> "servono almeno %d giunzioni su quell'asse, qui è %d".format(
            CALIBRATION_MIN_JUNCTIONS, pairs,
        )
    }

    private fun projectionFor(
        placements: List<FramePlacement>,
        lens: PinholeLens,
        fillNadir: Boolean,
    ): StitchProjection {
        // La sferica non ha scelta: è l'unica che arriva ai poli e l'unica che un
        // visualizzatore 360° sa leggere.
        // Mercatore come ripiego automatico era la mossa peggiore delle tre: a sessantacinque
        // gradi stira di due volte e mezza — quasi quanto la cilindrica che si era appena
        // rifiutata — e nessuno l'aveva chiesta. La regola sta in un punto solo, condivisa con
        // l'anteprima, perché mostrarne una e cucirne un'altra sarebbe la beffa peggiore.
        return projectionThatHolds(
            placements, lens, fillNadir,
            preferred = tuning.projection,
            limitDegrees = tuning.verticalLimitDegrees,
            maxVerticalStretch = MAX_VERTICAL_STRETCH,
        )
    }

    private fun chooseDensity(
        placements: List<FramePlacement>,
        lens: PinholeLens,
        heapMb: Int,
        requested: Float,
    ): Float {
        val wH = lens.coveredHorizontalDegrees + 2f * BBOX_MARGIN_DEGREES
        val wV = lens.coveredVerticalDegrees + 2f * BBOX_MARGIN_DEGREES
        val slackH = wH / 2f + OVERLAP_SLACK_DEGREES
        val slackV = wV / 2f + OVERLAP_SLACK_DEGREES

        // Il fotogramma più caro: finestra piena + rettangolo delle sue sovrapposizioni.
        var worstBlendArea = 0f
        for (k in placements.indices) {
            var o0 = Float.MAX_VALUE
            var o1 = -Float.MAX_VALUE
            var o2 = Float.MAX_VALUE
            var o3 = -Float.MAX_VALUE
            for (j in 0 until k) {
                val dx = slackH * 2f - abs(placements[k].effectivePan - placements[j].effectivePan)
                val dy = slackV * 2f - abs(placements[k].effectiveTilt - placements[j].effectiveTilt)
                if (dx <= 0f || dy <= 0f) continue
                val ix0 = max(placements[k].effectivePan - slackH, placements[j].effectivePan - slackH)
                val ix1 = min(placements[k].effectivePan + slackH, placements[j].effectivePan + slackH)
                val iy0 = max(placements[k].effectiveTilt - slackV, placements[j].effectiveTilt - slackV)
                val iy1 = min(placements[k].effectiveTilt + slackV, placements[j].effectiveTilt + slackV)
                if (ix0 < o0) o0 = ix0
                if (ix1 > o1) o1 = ix1
                if (iy0 < o2) o2 = iy0
                if (iy1 > o3) o3 = iy1
            }
            val area = if (o1 > o0) (o1 - o0) * (o3 - o2) else 0f
            if (area > worstBlendArea) worstBlendArea = area
        }

        val spanH = min(
            placements.maxOf { it.effectivePan } - placements.minOf { it.effectivePan } + wH,
            PanoramaCanvas.FULL_TURN_DEGREES,
        )
        val spanV = min(
            placements.maxOf { it.effectiveTilt } - placements.minOf { it.effectiveTilt } + wV,
            180f,
        )
        val ownerArea = spanH * spanV

        // Il budget dei vettori di lavoro: una parte della heap **libera adesso**, non del
        // tetto teorico.
        //
        // Prima era il 45% del tetto, e il tetto lo si paga tutto anche quando è già occupato.
        // Ora la heap si misura: con la luminanza passata ai byte e i pixel non più
        // materializzati, all'inizio di una cucitura sono in uso tredici megabyte su
        // cinquecentododici — e continuare a ragionare come se ne mancassero metà costa
        // risoluzione per niente. Sulla panoramica da nove foto la tela usciva a 62 px/grado
        // invece degli 84 che gli originali portano davvero.
        val frameBytes = lens.imageWidth.toLong() * lens.imageHeight * 4L
        val freeHeap = (memory.javaMaxBytes - memory.javaUsedBytes).coerceAtLeast(0L)
        val budget = (freeHeap * WORKING_HEAP_SHARE).toLong() - frameBytes - RESERVED_HEAP_BYTES
        // I pesi del fotogramma sono un byte a pixel; la fusione a scala ridotta pesa una
        // frazione; la mappa dei possessori un byte ogni quattro pixel di tela.
        val perDensitySquared = wH * wV * 1f +
            worstBlendArea * BLEND_PREDICTED_BYTES_PER_PX +
            ownerArea / (OWNER_SCALE * OWNER_SCALE)
        val affordable = if (budget > 0 && perDensitySquared > 0f) {
            kotlin.math.sqrt(budget / perDensitySquared.toDouble()).toFloat()
        } else {
            0f
        }

        // E poi c'è la tela stessa, che fin qui non era contata da nessuna parte.
        //
        // Il conto sopra pesa i vettori di heap Java. La tela invece è un Bitmap, e i Bitmap
        // vivono in memoria nativa: fuori da quel tetto, ma non fuori dal telefono. Quattro
        // byte per pixel su una panoramica a tre file sono quasi un gigabyte, e non contarli
        // significa scoprirlo quando il sistema chiude l'applicazione. Quanto ce ne stia non
        // si indovina: lo dice [MemoryBudget], che chiede al sistema quanta memoria è libera
        // davvero e sotto quale soglia comincia a chiudere applicazioni.
        val canvasAllowance = memory.canvasBytes
        val canvasPerDensitySquared = ownerArea * 4f
        val canvasAffordable = if (canvasPerDensitySquared > 0f) {
            kotlin.math.sqrt(canvasAllowance / canvasPerDensitySquared.toDouble()).toFloat()
        } else {
            Float.MAX_VALUE
        }

        // Mai sotto quello che i vecchi tetti fissi avrebbero concesso: il calcolo può solo
        // migliorare le cose, non peggiorarle.
        val legacyCap = when {
            heapMb >= 384 -> 8_000
            heapMb >= 256 -> 6_000
            else -> MAX_CANVAS_LONG_SIDE
        }
        val legacyFloor = min(requested, legacyCap / max(spanH, spanV))
        // Il tetto della tela non ha pavimento di cortesia: se non ci sta, non ci sta.
        return min(min(requested, max(affordable, legacyFloor)), canvasAffordable)
    }

    /**
     * Un livello della piramide di luminanza: i dati e la sua misura.
     *
     * I dati sono **byte**, non float. Una luminanza sta fra zero e duecentocinquantacinque:
     * un byte la contiene per intero, un float ne usa quattro e non aggiunge un'informazione
     * che nell'immagine di partenza non c'è. Su nove foto la differenza era fra entrare in
     * memoria e non entrarci — e in più questi vettori si leggono in lungo e in largo, quindi
     * quattro volte meno byte sono quattro volte meno letture dalla RAM.
     */
    private class GrayLevel(val data: ByteArray, val width: Int, val height: Int)

    /**
     * La panoramica in piccolo, ridipinta abbastanza in fretta da seguire un dito.
     *
     * Serve alla fase intermedia: scegliere **da dove** guardare la panoramica non e` una cosa
     * che si decide leggendo dei gradi, si decide guardando. E per guardare bisogna vedere il
     * risultato cambiare mentre si muove il dito, non fra trenta secondi.
     *
     * Le scorciatoie che la rendono immediata sono tre, e nessuna cambia la geometria — quella
     * e` identica alla cucitura vera, altrimenti l'anteprima mentirebbe:
     *
     * - si dipinge su una tela da qualche centinaio di pixel invece che da quattordicimila,
     *   cioe` su un millesimo dei pixel;
     * - si campiona dalla copia di lavoro e a pixel intero, senza aprire gli originali;
     * - niente fusione multibanda, niente taglio sul minimo disaccordo, niente deformazione
     *   locale: vince il fotogramma che in quel punto pesa di piu`, e basta. Le giunzioni si
     *   vedranno un po', ma quello che si sta scegliendo qui non e` la giunzione.
     *
     * Quello che invece c'e` e` la fotometria, perche` senza guadagni una panoramica a
     * scacchiera di esposizioni non si riesce a guardare.
     */
    private inner class PreviewPainter(
        private val frames: List<Frame>,
        private val placements: List<FramePlacement>,
        private val corrections: List<FrameCorrection>,
        private val lens: PinholeLens,
        private val fillNadir: Boolean,
        override val suggested: PanoramaView,
    ) : PanoramaPreview {
        override fun deformation(view: PanoramaView): PreviewShape {
            val turned = placements.map { it.seenFrom(view) }
            val projection = view.projection ?: projectionFor(turned, lens, fillNadir)
            val half = lens.coveredVerticalDegrees / 2f
            val seen = max(
                abs(turned.maxOf { it.effectiveTilt } + half),
                abs(turned.minOf { it.effectiveTilt } - half),
            )
            val limit = view.verticalLimitDegrees
            val reach = if (limit > 0f) min(seen, limit) else seen
            return PreviewShape(
                projection = projection,
                reachDegrees = reach,
                horizontalStretch = horizontalStretch(projection, reach),
                verticalStretch = verticalStretch(projection, reach),
            )
        }

        override suspend fun save(directory: java.io.File): Boolean =
            withContext(Dispatchers.IO) {
                runCatching {
                    directory.deleteRecursively()
                    directory.mkdirs()
                    val entries = frames.mapIndexed { index, frame ->
                        val name = "%02d.jpg".format(index)
                        PreparedPreview.writeThumbnail(
                            frame.bitmap,
                            java.io.File(directory, name),
                            PreparedPreview.THUMBNAIL_LONG_SIDE,
                        )
                        val placement = placements[index]
                        val correction = corrections.getOrNull(index)
                        PreparedFrame(
                            label = frame.label,
                            image = name,
                            // Gli angoli nominali e le correzioni si fondono: dopo
                            // l'allineamento la distinzione non serve piu` a nessuno, e
                            // l'anteprima deve solo sapere dove guarda ogni fotogramma.
                            panDegrees = placement.effectivePan,
                            tiltDegrees = placement.effectiveTilt,
                            rollDegrees = placement.rollDegrees,
                            focalScale = placement.focalScale,
                            gain = correction?.gain ?: 1f,
                            vignetteA = correction?.vignetteA ?: 0f,
                            vignetteB = correction?.vignetteB ?: 0f,
                        )
                    }
                    PanoPrepStore.write(
                        directory,
                        PreparedPano(
                            jobId = directory.name,
                            fovDegrees = lens.horizontalFovDegrees,
                            barrel = lens.barrel,
                            spherical = fillNadir,
                            frames = entries,
                        ),
                    )
                    true
                }.getOrDefault(false)
            }

        override suspend fun paint(view: PanoramaView, longSide: Int): PreviewImage =
            withContext(Dispatchers.Default) {
            val turned = placements.map { it.seenFrom(view) }
            val projection = view.projection ?: projectionFor(turned, lens, fillNadir)
            val canvas = PanoramaCanvas.covering(
                placements = turned,
                lens = lens,
                // Densita` altissima e lato lungo piccolo: cosi` a decidere e` il ritaglio, e la
                // tela viene grande quanto ci sta invece che grande quanto vorrebbe.
                requestedPixelsPerDegree = PREVIEW_DENSITY,
                maximumLongSide = longSide.coerceAtLeast(64),
                projection = projection,
                verticalLimitDegrees = view.verticalLimitDegrees,
            )
            val width = canvas.width
            val height = canvas.height
            val colour = IntArray(width * height)
            val weight = FloatArray(width * height)

            for ((index, placement) in turned.withIndex()) {
                currentCoroutineContext().ensureActive()
                val frame = frames[index]
                val correction = corrections.getOrNull(index)
                val lonSin = FloatArray(width)
                val lonCos = FloatArray(width)
                for (col in 0 until width) {
                    val delta = (canvas.longitudeAt(col) - placement.effectivePan).toRadians()
                    lonSin[col] = sin(delta)
                    lonCos[col] = cos(delta)
                }
                parallelRows(0, height, 0) { row, _ ->
                    val projector = FrameProjector(placement, lens, null)
                    projector.row(canvas.latitudeAt(row))
                    val base = row * width
                    for (col in 0 until width) {
                        projector.project(lonSin[col], lonCos[col])
                        if (!projector.inside) continue
                        val here = featherWeight(projector.x, projector.y, frame.width, frame.height)
                        if (here <= weight[base + col]) continue
                        val sampled = sample(frame, projector.x, projector.y)
                        val factor = correction?.factorAt(projector.x, projector.y) ?: 1f
                        val r = (factor * ((sampled shr 16) and 0xFF)).roundToInt().coerceIn(0, 255)
                        val g = (factor * ((sampled shr 8) and 0xFF)).roundToInt().coerceIn(0, 255)
                        val b = (factor * (sampled and 0xFF)).roundToInt().coerceIn(0, 255)
                        weight[base + col] = here
                        colour[base + col] = 0xFF000000.toInt() or (r shl 16) or (g shl 8) or b
                    }
                }
            }
            PreviewImage(
                bitmap = Bitmap.createBitmap(colour, width, height, Bitmap.Config.ARGB_8888),
                horizontalDegrees = canvas.horizontalDegrees,
                verticalDegrees = canvas.latitudeAt(0) - canvas.latitudeAt(height - 1),
            )
        }
    }

    private class Frame(
        val bitmap: Bitmap,
        val label: String,
        val file: java.io.File? = null,
        /** Il lato lungo dell'originale su disco: dice quanta risoluzione esiste davvero. */
        val sourceLongSide: Int = 0,
    ) {
        val width get() = bitmap.width
        val height get() = bitmap.height

        private var pixelsCache: IntArray? = null
        private var grayCache: ByteArray? = null
        private var levelsCache: List<GrayLevel>? = null

        private var fullCache: Bitmap? = null
        private var fullPrefetch: kotlinx.coroutines.Deferred<Bitmap?>? = null
        var fullScaleX = 1f
            private set
        var fullScaleY = 1f
            private set

        /**
         * L'originale a piena risoluzione, aperto solo mentre lo si cuce.
         *
         * L'allineamento lavora sulla copia ridotta — gli basta e avanza — ma la cucitura
         * campiona da qui: è la differenza fra una panoramica grande coi pixel veri e una
         * gonfiata. Vive in memoria nativa (fuori dalla heap), uno per volta, e si chiude
         * appena il fotogramma è cucito. Se la decodifica fallisce si resta sulla ridotta.
         */
        fun openFullResolution(): Bitmap? {
            fullCache?.let { return it }
            return decodeFullResolution()?.also { adoptFullResolution(it) }
        }

        /**
         * Lo stesso originale, ma aspettando quello che qualcuno ha già cominciato ad aprire.
         *
         * Il decoder JPEG di Android non si spartisce fra più fili, ma **due file diversi si
         * aprono benissimo in parallelo**: e mentre si dipinge un fotogramma — due secondi e
         * mezzo buoni — il core che apre il prossimo non toglie niente a nessuno. Aspettare
         * qui costa zero se il prefetch è già finito, che è il caso normale.
         */
        suspend fun awaitFullResolution(): Bitmap? {
            fullCache?.let { return it }
            val pending = fullPrefetch ?: return openFullResolution()
            fullPrefetch = null
            return pending.await()?.also { adoptFullResolution(it) }
        }

        /**
         * Comincia ad aprire l'originale senza aspettarlo.
         *
         * Si chiama sul fotogramma **successivo**, prima di dipingere quello corrente: quando
         * toccherà a lui, il suo Bitmap è già in memoria. Un originale in più significa un
         * originale in più di memoria nativa, quindi lo decide chi ha il conto della memoria
         * in mano, non questa classe.
         */
        fun prefetchFullResolution(scope: kotlinx.coroutines.CoroutineScope) {
            if (fullCache != null || fullPrefetch != null || file == null) return
            fullPrefetch = scope.async(Dispatchers.IO) { decodeFullResolution() }
        }

        /**
         * Quanto peserà in memoria l'originale, prima di aprirlo.
         *
         * Il lato lungo del file su disco è già stato letto quando la copia di lavoro è stata
         * fatta; il lato corto si ricava dalla forma della copia, che è la stessa. Quattro
         * byte per pixel. Zero quando il lato lungo non si conosce — e allora non si
         * prefetcha, perché un costo ignoto non si può mettere in un conto.
         */
        fun fullResolutionEstimate(): Long {
            val long = sourceLongSide
            if (long <= 0 || width <= 0 || height <= 0) return 0L
            val shortSide = long.toLong() * min(width, height) / max(width, height)
            return long.toLong() * shortSide * 4L
        }

        private fun decodeFullResolution(): Bitmap? {
            val source = file ?: return null
            return runCatching {
                val raw = BitmapFactory.decodeFile(source.absolutePath) ?: return null
                it.persoft.lunaultra.media.applyExifOrientation(
                    raw,
                    androidx.exifinterface.media.ExifInterface(source),
                )
            }.getOrNull()
        }

        private fun adoptFullResolution(decoded: Bitmap) {
            fullScaleX = decoded.width.toFloat() / width
            fullScaleY = decoded.height.toFloat() / height
            fullCache = decoded
        }

        fun closeFullResolution() {
            // Un prefetch ancora in volo si annulla: se ha già finito, il suo Bitmap resta
            // al netturbino — succede solo quando l'unione viene interrotta a metà.
            fullPrefetch?.cancel()
            fullPrefetch = null
            fullCache?.recycle()
            fullCache = null
        }

        /**
         * I pixel come vettore, per il campionamento veloce della fusione.
         *
         * Il Bitmap tiene i suoi pixel in memoria nativa, fuori dal tetto che Android impone
         * alla heap dell'app: lì possono stare tutti insieme. Questo vettore invece è heap
         * Java, e per questo vive solo finché serve — un fotogramma alla volta.
         */
        val pixels: IntArray
            get() = pixelsCache ?: IntArray(width * height).also {
                bitmap.getPixels(it, 0, width, 0, 0, width, height)
                pixelsCache = it
            }

        /**
         * La luminanza, calcolata una volta: l'allineamento lavora qui sopra.
         *
         * Si costruisce **una riga per volta** dal Bitmap, senza passare dal vettore di tutti
         * i pixel. Quel vettore pesava trenta megabyte per foto e serviva solo a fabbricare
         * questa luminanza: con nove foto erano duecentosettanta megabyte di heap tenuti in
         * ostaggio per un calcolo che si fa in transito. Il buffer di una riga si riusa, e le
         * chiamate native passano da una a un paio di migliaia — che su nove milioni di pixel
         * non si misurano.
         */
        val gray: ByteArray
            get() = grayCache ?: buildGray().also { grayCache = it }

        private fun buildGray(): ByteArray {
            val out = ByteArray(width * height)
            val row = IntArray(width)
            for (y in 0 until height) {
                bitmap.getPixels(row, 0, width, 0, y, width, 1)
                val base = y * width
                for (x in 0 until width) {
                    val c = row[x]
                    // Gli stessi pesi di sempre (0,299 · 0,587 · 0,114), in interi per
                    // arrivare direttamente al byte senza passare per la virgola mobile.
                    out[base + x] = (
                        (
                            299 * ((c shr 16) and 0xFF) +
                                587 * ((c shr 8) and 0xFF) +
                                114 * (c and 0xFF)
                            ) / 1000
                        ).toByte()
                }
            }
            return out
        }

        /**
         * Libera i vettori di heap Java. Il Bitmap resta: è lui la copia buona, in memoria
         * nativa, e tutto qui dentro si ricostruisce da lui quando serve di nuovo.
         */
        fun releaseWorkingData() {
            pixelsCache = null
            grayCache = null
            levelsCache = null
        }

        /**
         * La piramide della luminanza: ogni livello dimezza.
         *
         * È la difesa contro i motivi ripetuti. A piena risoluzione le foglie di una palma a
         * ventaglio sono un pettine: spostandosi di una foglia l'immagine combacia di nuovo, e
         * qualunque confronto locale può agganciarsi alla foglia sbagliata con grande
         * convinzione. A un ottavo della risoluzione il pettine è una massa unica, e resta solo
         * il combaciamento vero. La ricerca parte da lì e si raffina scendendo.
         */
        val grayLevels: List<GrayLevel>
            get() = levelsCache ?: buildLevels().also { levelsCache = it }

        private fun buildLevels(): List<GrayLevel> {
            val levels = ArrayList<GrayLevel>(PYRAMID_LEVELS)
            levels += GrayLevel(gray, width, height)
            while (levels.size < PYRAMID_LEVELS) {
                val prev = levels.last()
                val nw = (prev.width + 1) / 2
                val nh = (prev.height + 1) / 2
                val data = ByteArray(nw * nh)
                for (y in 0 until nh) {
                    val sy = min(y * 2, prev.height - 1)
                    val sy1 = min(sy + 1, prev.height - 1)
                    for (x in 0 until nw) {
                        val sx = min(x * 2, prev.width - 1)
                        val sx1 = min(sx + 1, prev.width - 1)
                        // La media dei quattro, arrotondata: la somma di quattro byte sta
                        // comoda in un intero, e il risultato torna a essere un byte.
                        val sum = (prev.data[sy * prev.width + sx].toInt() and 0xFF) +
                            (prev.data[sy * prev.width + sx1].toInt() and 0xFF) +
                            (prev.data[sy1 * prev.width + sx].toInt() and 0xFF) +
                            (prev.data[sy1 * prev.width + sx1].toInt() and 0xFF)
                        data[y * nw + x] = ((sum + 2) / 4).toByte()
                    }
                }
                levels += GrayLevel(data, nw, nh)
            }
            return levels
        }
    }

    /**
     * Legge gli scatti già ridotti alla misura di lavoro.
     *
     * Una foto da otto megapixel per sei scatti non entra in memoria insieme alla tela, e non
     * servirebbe: la tela ha un tetto, e campionare da un originale molto più fitto del
     * risultato è tempo speso per buttare via dettaglio subito dopo. Il ridimensionamento lo fa
     * il decodificatore, che salta i pixel invece di leggerli e scartarli.
     */
    private suspend fun loadFrames(
        shots: List<PanoramaShot>,
        workingLongSide: Int,
        onLoaded: (Int) -> Unit = {},
    ): List<Frame> = coroutineScope {
        val startedAt = System.currentTimeMillis()
        val done = java.util.concurrent.atomic.AtomicInteger(0)
        // A scaglioni, non tutte insieme: ogni scaglione si aspetta prima di aprire il
        // successivo, così i core restano occupati ma il picco di memoria si divide.
        val frames = shots.chunked(LOAD_BATCH).flatMap { batch ->
            batch.map { shot ->
                async(Dispatchers.IO) {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(shot.file.absolutePath, bounds)
                    val sourceLongSide = max(bounds.outWidth, bounds.outHeight)
                    val sample = sampleSizeFor(sourceLongSide, workingLongSide)
                    val options = BitmapFactory.Options().apply {
                        inSampleSize = sample
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                        // Il salto per potenze di due non basta: una foto da 4000 px scende a
                        // 2000, non a 1600, e quel 25% in più di lato è il 56% in più di
                        // memoria e di pixel da riscalare subito dopo. Le due densità dicono
                        // al decodificatore di finire il lavoro lui, mentre legge: esce un
                        // Bitmap già della misura giusta, invece di uno grande più una copia
                        // riscalata: metà della memoria e una passata in meno su ogni pixel.
                        if (sourceLongSide > workingLongSide) {
                            inScaled = true
                            inDensity = sourceLongSide
                            inTargetDensity = workingLongSide * sample
                        }
                    }
                    val raw = BitmapFactory.decodeFile(shot.file.absolutePath, options)
                        ?: throw IllegalStateException("Non riesco a leggere ${shot.file.name}")
                    // Le foto del telefono in verticale arrivano coricate con l'EXIF che dice di
                    // girarle: il decodificatore lo ignora, e un fotogramma sdraiato manda a
                    // monte l'unione.
                    val decoded = runCatching {
                        it.persoft.lunaultra.media.applyExifOrientation(
                            raw,
                            androidx.exifinterface.media.ExifInterface(shot.file),
                        )
                    }.getOrDefault(raw)
                    // La rete di sicurezza, che è anche la vecchia strada: se le densità non
                    // hanno fatto quello che dovevano — un decodificatore può ignorarle — si
                    // riscala come prima. Un fotogramma più grande del previsto costa memoria
                    // a tutti gli altri, e questo è il posto dove ce ne si accorge.
                    val longSide = max(decoded.width, decoded.height)
                    val bitmap = if (longSide > workingLongSide) {
                        val scale = workingLongSide.toFloat() / longSide
                        val scaled = Bitmap.createScaledBitmap(
                            decoded,
                            (decoded.width * scale).roundToInt().coerceAtLeast(1),
                            (decoded.height * scale).roundToInt().coerceAtLeast(1),
                            true,
                        )
                        decoded.recycle()
                        scaled
                    } else {
                        decoded
                    }
                    onLoaded(done.incrementAndGet())
                    Frame(bitmap, shot.label, shot.file, sourceLongSide)
                }
            }.awaitAll()
        }
        loadMillis += System.currentTimeMillis() - startedAt
        frames
    }

    private class Refinement(
        val placements: List<FramePlacement>,
        val notes: List<String>,
        val worstCorrection: Float,
        /** Chi è stato allineato davvero: chi no, ha una posizione di fiducia, non misurata. */
        val aligned: BooleanArray,
        /**
         * I campioni fotometrici dai punti di controllo:
         * [indice fisso, indice mobile, luma fisso, luma mobile, r² fisso, r² mobile].
         * Lo stesso punto del mondo visto da due foto a raggi diversi: è quello che
         * permette di separare l'esposizione dalla vignettatura.
         */
        val photometric: List<FloatArray>,
        /**
         * Il campo di deformazione locale di ogni fotogramma, dove si è potuto stimarlo.
         * È quello che assorbe la parallasse: la rotazione da sola non può.
         */
        val warps: List<LocalWarp?>,
        /** Le poche righe che decidono il giudizio, per la scheda in app. */
        val verdict: List<String>,
        /** I dettagli in comune, giunzione per giunzione: è su questi che si misura la lente. */
        val joints: List<SharedJoint>,
    )

    /** L'esito della verifica del barilotto, in una riga e con i numeri in pixel dell'originale. */
    private fun barrelNote(barrel: BarrelVerdict, applied: Boolean, sourceScale: Float): String {
        val measured = "%+.2f%% sull'angolo ± %.2f".format(barrel.barrel * 100f, barrel.uncertainty * 100f)
        // Già pronti: `measured` contiene un segno di percentuale, e un secondo format lo leggerebbe
        // come un'istruzione.
        val before = "%.1f px".format(barrel.errorBefore * sourceScale)
        val after = "%.1f px".format(barrel.errorAfter * sourceScale)
        return when {
            applied -> "Barilotto corretto: $measured, errore sulle giunzioni di controprova da $before a $after"
            barrel.outcome == BarrelVerdict.Outcome.CORRECT ->
                "Barilotto letto ($measured) ma non applicato: con la correzione si agganciavano meno dettagli"
            barrel.outcome == BarrelVerdict.Outcome.ABSENT ->
                "Barilotto verificato, niente da correggere: $measured, errore $before senza e $after con"
            else -> "Barilotto non misurabile su queste foto: giunzioni poche o discordi, lente lasciata com'è"
        }
    }

    /**
     * Corregge la posizione di ogni fotogramma con la registrazione a piramide.
     *
     * Ogni fotogramma, dopo il primo, viene confrontato con il vicino già sistemato nella zona
     * in cui i due si sovrappongono. Il confronto è una correlazione normalizzata su un
     * campione di punti — indifferente all'esposizione — e la ricerca è dalla nebbia al
     * dettaglio: prima su una versione a un ottavo, dove un errore di otto gradi si vede e i
     * motivi ripetuti non ingannano, poi via via più fine su versioni più nitide, con
     * finestre sempre più strette. È il modo dei programmi seri, ed è il contrario di una
     * ricerca locale a piena risoluzione, che su una palma a ventaglio si aggancia alla foglia
     * sbagliata con grande convinzione — misurato, e si vedeva.
     */
    /**
     * I vicini con cui un fotogramma si confronta: i più vicini in angolo fra quelli che lo
     * precedono, e comunque solo quelli che lo toccano davvero.
     *
     * Serve in due posti — a scegliere gli ancoraggi e a decidere chi può liberare la memoria
     * — e devono dare la stessa risposta, altrimenti si libera qualcosa che serve ancora.
     */
    /**
     * Il fotogramma centrale, e poi tutti gli altri a raggiera attorno a lui.
     *
     * Fin qui si partiva dal primo scatto — quello in alto a sinistra — e si procedeva in
     * ordine di ripresa. Su una fila sola è indifferente; su una griglia no, per due ragioni.
     *
     * **La catena.** Ogni fotogramma si allinea sui vicini già sistemati, quindi il suo errore
     * è la somma degli errori lungo la strada che lo separa dal riferimento. Partendo da un
     * angolo, l'angolo opposto è a quattro passi di distanza; partendo dal centro, nessuno è
     * più lontano di due. La deriva accumulata si dimezza senza cambiare una riga di
     * matematica.
     *
     * **La cucitura.** Chi si posa per primo tiene il centro della tela, e chi viene dopo gli
     * si accosta attorno. Il centro della panoramica è quello che si guarda: è giusto che sia
     * il fotogramma che lo vede meglio a occuparlo per intero, invece di essere l'ultimo a
     * essere ricoperto dai vicini.
     *
     * Il centro non è la media aritmetica degli angoli ma il fotogramma **più vicino a tutti
     * gli altri**: su una griglia dispari è quello di mezzo, su una pari è uno dei due
     * centrali, e su una fila sola è quello di mezzo della fila — sempre la scelta giusta,
     * senza casi particolari.
     *
     * **L'ordine dopo il centro non è la distanza pura.** Sarebbe la cosa ovvia, e sarebbe
     * sbagliata: su questa griglia le file distano 34° e le colonne 49°, quindi la distanza
     * pura farebbe uscire prima quelle di sopra e di sotto e solo dopo quelle di fianco. Il
     * risultato è che il fotogramma di sinistra arriva quando in mezzo alla tela si sono già
     * allargati quelli di sopra e di sotto, e la sua cucitura deve litigare con due lati
     * invece che con uno.
     *
     * Si va invece **ad anelli**, e dentro l'anello prima la fascia centrale: centro, poi i
     * due di fianco, poi quello sopra e quello sotto, e per ultimi i quattro angoli. Così la
     * fascia orizzontale di mezzo — quella che si guarda, quella dell'orizzonte — si chiude
     * per prima e le sue uniche due giunzioni sono cuciture fra **due** fotogrammi, dove il
     * taglio sul minimo disaccordo sa lavorare. Gli angoli, che confinano da due lati e che
     * il ritaglio finale mangia comunque, arrivano quando non possono più fare danno.
     *
     * Sull'allineamento questo non cambia niente: l'ordine decide **quando** un fotogramma
     * viene misurato, non contro chi — i vicini restano sempre i più prossimi in angolo fra
     * quelli già sistemati.
     */
    private fun radialOrder(placements: List<FramePlacement>): List<Int> {
        if (placements.size <= 2) return placements.indices.toList()
        fun distance(a: Int, b: Int) = angularDistance(
            placements[a].effectivePan, placements[a].effectiveTilt,
            placements[b].effectivePan, placements[b].effectiveTilt,
        )
        val centre = placements.indices.minByOrNull { candidate ->
            placements.indices.sumOf { other -> distance(candidate, other).toDouble() }
        } ?: 0

        // Gli scarti si normalizzano sul più grande di ciascun asse, così un passo di colonna
        // e un passo di fila valgono uno tutti e due: la somma diventa il numero dell'anello,
        // uno per i quattro di fianco e di sopra, due per gli angoli. Il pizzico in più
        // sull'inclinazione rompe la parità dentro l'anello a favore della fascia centrale.
        val here = placements[centre]
        val spanPan = placements.maxOf { abs(wrapDegrees(it.effectivePan - here.effectivePan)) }
        val spanTilt = placements.maxOf { abs(it.effectiveTilt - here.effectiveTilt) }
        fun ring(index: Int): Float {
            val other = placements[index]
            val dPan = abs(wrapDegrees(other.effectivePan - here.effectivePan)) /
                spanPan.coerceAtLeast(1e-3f)
            val dTilt = abs(other.effectiveTilt - here.effectiveTilt) /
                spanTilt.coerceAtLeast(1e-3f)
            return dPan + dTilt * (1f + ROW_FIRST_BIAS)
        }
        val rest = placements.indices.filter { it != centre }.sortedBy { ring(it) }
        return listOf(centre) + rest
    }

    private fun anchorsOf(
        index: Int,
        placements: List<FramePlacement>,
        lens: PinholeLens,
        candidates: List<Int>,
    ): List<Int> = candidates
        .filter { it != index }
        .map { anchor ->
            anchor to angularDistance(
                placements[anchor].effectivePan,
                placements[anchor].effectiveTilt,
                placements[index].panDegrees,
                placements[index].tiltDegrees,
            )
        }
        .filter { (_, distance) -> distance < max(lens.horizontalFovDegrees, lens.verticalFovDegrees) }
        .sortedBy { (_, distance) -> distance }
        .take(MAX_ANCHORS)
        .map { (anchor, _) -> anchor }

    private suspend fun refine(
        frames: List<Frame>,
        initial: List<FramePlacement>,
        lens: PinholeLens,
        canvas: PanoramaCanvas,
        wideSearch: Boolean,
        /** L'inclinazione viene dalla gravità: la ricerca si apre sul pan e si chiude sul tilt. */
        attitudeKnown: Boolean,
        /** Il pan l'ha letto la camera: anche in orizzontale c'è poco da cercare. */
        panKnown: Boolean = false,
    ): Refinement {
        val placements = initial.toMutableList()
        val notes = mutableListOf<String>()
        val aligned = BooleanArray(frames.size)
        // Il riferimento è il fotogramma centrale, non il primo scattato: da lì nessun altro
        // dista più di due passi, e la deriva della catena si dimezza.
        val order = radialOrder(initial)
        val reference = order.first()
        aligned[reference] = true
        var worst = 0f
        val photometric = mutableListOf<FloatArray>()
        val warps = arrayOfNulls<LocalWarp>(frames.size)
        val focalEstimates = mutableListOf<Float>()
        val joints = mutableListOf<SharedJoint>()
        val keptCounts = mutableListOf<Int>()
        val thresholds = mutableListOf<Float>()
        var overruledCount = 0
        var starvedCount = 0

        // Una coda, non un ciclo dritto: chi non trova niente da misurare torna in fondo e
        // ci riprova quando i vicini allineati sono di più.
        //
        // In fila ogni fotogramma può confrontarsi solo con quelli che lo precedono, e su una
        // griglia questo lascia scoperti proprio i casi difficili. La fila di sopra guarda il
        // cielo: bruciato, senza dettaglio, senza niente da correlare. Chi ci prova non trova
        // una misura e — come stava succedendo — **resta dov'è**, in mezzo a vicini che nel
        // frattempo si sono spostati di nove gradi. Il risultato è una giunzione fuori posto
        // di nove gradi, garantita.
        //
        // Ma quel fotogramma confina anche con la fila di sotto, che ha l'albero e gli scogli
        // ed è piena di dettaglio: solo che quando tocca a lui la fila di sotto non è ancora
        // stata allineata. Rimandarlo in fondo alla coda costa una seconda misura e gli dà
        // vicini veri. Un rinvio a testa, non di più: se non basta, il log lo dice.
        val queue = ArrayDeque(order.drop(1))
        val postponed = HashSet<Int>()
        var processed = 0
        while (queue.isNotEmpty()) {
            val index = queue.removeFirst()
            currentCoroutineContext().ensureActive()
            processed++
            onProgress(
                0.10f + 0.25f * min(processed, frames.size) / frames.size,
                "Allineo ${frames[index].label}",
            )

            /** Rimanda a dopo, se c'è ancora qualcuno che potrebbe diventare un vicino. */
            fun postpone(reason: String): Boolean {
                if (postponed.add(index) && queue.isNotEmpty()) {
                    queue.addLast(index)
                    return true
                }
                notes += "${frames[index].label}: $reason"
                return false
            }

            // I vicini **già allineati** più vicini in angolo: quello di fianco e, se c'è,
            // quello della fila accanto — così le file della griglia si richiudono fra loro.
            // Alla seconda passata questo include anche i fotogrammi venuti dopo.
            val settled = aligned.indices.filter { aligned[it] }
            val anchors = anchorsOf(index, placements, lens, settled)
            if (anchors.isEmpty()) {
                postpone("nessun vicino allineato con cui confrontarsi, resta agli angoli del gimbal")
                continue
            }

            // Prima i dettagli riconosciuti, che vedono a qualunque distanza; la piramide
            // resta come ripiego per le scene in cui di dettagli non ce ne sono (una parete,
            // una nebbia). Quando i dettagli rispondono, la piramide non gira nemmeno — ed è
            // anche il motivo per cui l'allineamento diventa più veloce invece che più lento.
            var byFeatures = 0
            val results = anchors.mapNotNull { anchor ->
                val featureStartedAt = System.currentTimeMillis()
                val featureCpuAt = coreMillis()
                val found = registerByFeatures(
                    moving = frames[index],
                    fixed = frames[anchor],
                    movingPlacement = placements[index],
                    fixedPlacement = placements[anchor],
                    lens = lens,
                )
                featureMillis += System.currentTimeMillis() - featureStartedAt
                featureCpuMillis += coreMillis() - featureCpuAt
                if (found != null) {
                    byFeatures++
                    found
                } else {
                    val searchStartedAt = System.currentTimeMillis()
                    val searchCpuAt = coreMillis()
                    suspend fun search(panWindow: Float) = registerPair(
                        moving = frames[index],
                        fixed = frames[anchor],
                        movingPlacement = placements[index],
                        fixedPlacement = placements[anchor],
                        lens = lens,
                        wideSearch = wideSearch,
                        attitudeKnown = attitudeKnown,
                        panKnown = panKnown,
                        panWindow = panWindow,
                    )
                    // Prima vicino a dove il gimbal dice di essere: con la taratura giroscopica
                    // l'errore sta lì dentro, e una finestra stretta non offre massimi falsi. Si
                    // allarga solo se lì non c'è una risposta netta — le foto fatte prima della
                    // taratura possono essere fuori di parecchio.
                    // Con il pan letto dalla camera non si allarga mai: più lontano non c'è
                    // l'errore di nessuno, solo agganci falsi.
                    val near = if (!wideSearch && (attitudeKnown || panKnown)) search(PAN_SEARCH_NEAR_DEGREES) else null
                    val fallback = if (panKnown && !wideSearch) {
                        near
                    } else {
                        near?.takeIf { it.confidence >= REG_STRONG_NCC }
                            ?: search(PAN_SEARCH_DEGREES)
                            ?: near
                    }
                    searchMillis += System.currentTimeMillis() - searchStartedAt
                    searchCpuMillis += coreMillis() - searchCpuAt
                    fallback
                }
            }
            if (results.isEmpty() && postpone(
                    "la ricerca grossolana non ha trovato niente di affidabile: parte dagli " +
                        "angoli del gimbal e rifinisce con i soli punti di controllo",
                )
            ) {
                continue
            }

            // Senza misura non si abbandona il fotogramma: si parte da dove dice il gimbal.
            //
            // Rinunciare qui era la trappola peggiore, e ci sono cascato: se la ricerca
            // grossolana non sa dire niente si saltava il fotogramma **e con lui i punti di
            // controllo, il rollio, la focale, la deformazione locale e la fotometria** —
            // tutto spento insieme, come quando la soglia dei punti al cento per cento non
            // lasciava passare nessuno. Il risultato è una panoramica incollata a secco.
            //
            // Ma gli angoli del gimbal sono una misura meccanica buona a un grado, e i punti
            // di controllo cercano in sette decimi di grado: sono già alla scala giusta per
            // finire il lavoro da soli. Quindi si parte da zero correzione e si va avanti.
            // Due vicini concordi si mediano; discordi, vince il più sicuro di sé.
            val measured = when {
                results.isEmpty() -> Offset(0f, 0f, 0f)
                results.size == 2 &&
                    abs(results[0].panDegrees - results[1].panDegrees) < ANCHOR_AGREEMENT_DEGREES &&
                    abs(results[0].tiltDegrees - results[1].tiltDegrees) < ANCHOR_AGREEMENT_DEGREES ->
                    Offset(
                        (results[0].panDegrees + results[1].panDegrees) / 2f,
                        (results[0].tiltDegrees + results[1].tiltDegrees) / 2f,
                        max(results[0].confidence, results[1].confidence),
                    )
                else -> results.maxByOrNull { it.confidence }!!
            }

            // Un fotogramma che chiede molto più di tutti gli altri sta sbagliando.
            //
            // Il gimbal non sbaglia a caso: se ha una deriva, ce l'ha su tutti gli scatti. Se
            // otto fotogrammi su nove si sono accontentati di due decimi di grado, il nono che
            // ne chiede quattro e mezzo non ha scoperto un errore meccanico che agli altri era
            // sfuggito — ha trovato un massimo che non c'è. È il controllo che nessuna soglia
            // fissa può fare, perché non guarda un numero assoluto: guarda se questo
            // fotogramma è in compagnia degli altri.
            //
            // Attenzione a cosa **non** fa: se la deriva è sistematica e tutti chiedono tre
            // gradi, la mediana è tre e tutti passano. Qui si scarta chi è solo.
            val others = aligned.indices
                .filter { aligned[it] && it != index }
                .map { max(abs(placements[it].panCorrectionDegrees), abs(placements[it].tiltCorrectionDegrees)) }
                .sorted()
            val claim = max(abs(measured.panDegrees), abs(measured.tiltDegrees))
            val lonely = results.isNotEmpty() && others.size >= OUTLIER_MIN_WITNESSES &&
                claim > max(OUTLIER_FLOOR_DEGREES, others[others.size / 2] * OUTLIER_FACTOR)
            if (lonely) {
                notes += ("%s: la ricerca grossolana chiedeva %+.2f° / %+.2f° mentre gli altri " +
                    "si sono accontentati di %.2f°: scartata, resta agli angoli del gimbal")
                    .format(
                        frames[index].label,
                        measured.panDegrees,
                        measured.tiltDegrees,
                        others[others.size / 2],
                    )
            }
            val trusted = results.isNotEmpty() && !lonely
            val proposal = if (trusted) measured else Offset(0f, 0f, 0f)

            // La rifinitura finale la fanno i punti di controllo: con il piazzamento globale
            // già trovato dalla piramide, ogni punto cerca solo in un raggio piccolo — più
            // piccolo del passo di una foglia — e la foglia sbagliata non è più raggiungibile.
            //
            // I punti però fanno anche da giuria. La piramide, davanti a un cielo di nuvole e
            // a un mare increspato — cioè a due superfici che si somigliano ovunque — sa
            // agganciarsi con grande convinzione al posto sbagliato: si è vista proporre
            // ventidue gradi di correzione con il novantuno per cento di concordanza. Una
            // proposta così grossa non si prende per buona: si prova anche a NON applicarla,
            // e vince quella che i punti di controllo confermano. Chi ha ragione trova
            // dettagli che combaciano; chi si è agganciato alle nuvole non ne trova.
            suspend fun gather(candidate: Offset): Pair<Int, ChosenPoints> {
                val place = placements[index].copy(
                    panCorrectionDegrees = candidate.panDegrees,
                    tiltCorrectionDegrees = candidate.tiltDegrees,
                )
                val pointsStartedAt = System.currentTimeMillis()
                val pointCpuAt = coreMillis()

                // I vicini si misurano **insieme**.
                //
                // Ogni giunzione è un lavoro a sé: gli stessi due fotogrammi in sola lettura,
                // punti diversi, nessuno scambio. Farli uno dopo l'altro era gratis solo in
                // apparenza — dentro ogni giunzione la ricerca dei punti è già spartita fra i
                // core, ma la scelta dei candidati che la precede no, e quella parte
                // lasciava la macchina quasi ferma a ogni giro.
                //
                // Le luminanze e le piramidi si costruiscono la prima volta che qualcuno le
                // chiede: si toccano prima, così due giunzioni che partono insieme non se le
                // fabbricano tutte e due.
                frames[index].grayLevels
                anchors.forEach { frames[it].grayLevels }
                val tallies = coroutineScope {
                    anchors.map { anchor ->
                        async(Dispatchers.Default) {
                            anchor to controlPoints(
                                moving = frames[index],
                                fixed = frames[anchor],
                                movingPlacement = place,
                                fixedPlacement = placements[anchor],
                                lens = lens,
                            )
                        }
                    }.awaitAll()
                }
                pointMillis += System.currentTimeMillis() - pointsStartedAt
                pointCpuMillis += coreMillis() - pointCpuAt

                var found = 0
                val all = mutableListOf<FloatArray>()
                tallies.forEach { (anchor, tally) ->
                    found += tally.candidates
                    // Ogni punto si porta dietro da quale vicino viene: la fotometria ha
                    // bisogno di sapere quale coppia di foto sta confrontando.
                    tally.kept.forEach { point -> all += point + anchor.toFloat() }
                }
                // La soglia di qualità si **adatta** invece di affamare l'allineamento.
                // Chiedere punti al cento per cento e non trovarne nemmeno uno non è
                // severità: è spegnere insieme bundle adjustment, rollio, focale,
                // deformazione locale, fotometria e misura del campo visivo — e far
                // uscire sei ricette di prova identiche fra loro. È successo davvero:
                // 0 punti tenuti su 75, e 1 su 493.
                return found to selectControlPoints(all, tuning.keepNcc, tuning.localWarp)
            }

            var offset = proposal
            var attempt = gather(proposal)
            var overruled = false
            // Con gli angoli letti dalla camera il sospetto comincia molto prima, e la proposta
            // non ha più vantaggio: spostare una foto da dove la camera dice di essere vale solo
            // se i dettagli che combaciano sono di più che lasciandola lì.
            val suspicious = if (panKnown) SUSPICIOUS_WHEN_MEASURED_DEGREES else SUSPICIOUS_OFFSET_DEGREES
            val margin = if (panKnown) 1f else OVERRULE_MARGIN
            if (max(abs(proposal.panDegrees), abs(proposal.tiltDegrees)) >= suspicious) {
                val nominal = Offset(0f, 0f, proposal.confidence)
                val alternative = gather(nominal)
                if (alternative.second.points.size >= CONTROL_MIN_KEPT &&
                    alternative.second.points.size > attempt.second.points.size * margin
                ) {
                    offset = nominal
                    attempt = alternative
                    overruled = true
                }
            }
            val candidates = attempt.first
            val chosen = attempt.second
            val kept = chosen.points
            keptCounts += kept.size
            thresholds += chosen.threshold
            if (overruled) overruledCount++
            if (kept.size < CONTROL_MIN_KEPT) starvedCount++
            // I campioni per la fotometria: si scartano i punti vicini alla saturazione,
            // dove il rapporto di luminanza non dice più niente di vero.
            kept.forEach { p ->
                if (p[4] in 12f..242f && p[5] in 12f..242f) {
                    photometric += floatArrayOf(p[13], index.toFloat(), p[4], p[5], p[6], p[7])
                }
            }
            var finalPan = offset.panDegrees
            var finalTilt = offset.tiltDegrees
            var rollDegrees = 0f
            var focalScale = 1f
            if (kept.size >= CONTROL_MIN_KEPT) {
                // Il piccolo bundle adjustment: dai punti di controllo si stimano insieme
                // spostamento, rollio e scala della focale — è quello che fanno gli
                // stitcher seri, ed è quello che raddrizza una foto scattata storta.
                // Con la manopola spenta si torna alla ricetta storica: solo traslazione.
                val fit = if (tuning.rollFocal) fitPlacement(kept) else null
                if (fit != null) {
                    finalPan += fit[0]
                    finalTilt += fit[1]
                    rollDegrees = fit[2]
                    focalScale = fit[3]
                    focalEstimates += fit[4]
                } else {
                    finalPan += trimmedMean(kept.map { it[0] })
                    finalTilt += trimmedMean(kept.map { it[1] })
                }
            }

            // Allineato vuol dire misurato da qualcuno: dalla ricerca grossolana, oppure dai
            // punti di controllo. Se non l'ha fatto nessuno, il fotogramma sta dove dice il
            // gimbal — che è la cosa giusta — ma la scheda deve dirlo.
            aligned[index] = trusted || kept.size >= CONTROL_MIN_KEPT
            placements[index] = placements[index].copy(
                panCorrectionDegrees = finalPan,
                tiltCorrectionDegrees = finalTilt,
                // Il rollio dei punti si **somma** a quello della livella, non lo sostituisce:
                // il primo raddrizza la panoramica intera, il secondo corregge questa foto.
                rollDegrees = placements[index].rollDegrees + rollDegrees,
                focalScale = focalScale,
            )
            kept.groupBy { it[13].toInt() }.forEach { (anchor, points) ->
                joints += SharedJoint(
                    fixed = placements[anchor],
                    moving = placements[index],
                    points = points.map { p ->
                        // Il pixel di partenza si ritrova dalla direzione: il vicino non si è più mosso.
                        val start = projectToFrame(p[8], p[9], placements[anchor], lens)
                        SharedPoint(start.x, start.y, p[10], p[11])
                    },
                )
            }

            // Il campo di deformazione locale: con il piazzamento finale in mano si torna sui
            // punti di controllo e si guarda dove la geometria li prevede *adesso*. Quello che
            // resta fuori posto non è più errore di puntamento — è parallasse, ed è l'unica
            // cosa che si può ancora togliere.
            if (tuning.localWarp && kept.size >= LocalWarp.MIN_POINTS) {
                val residuals = ArrayList<FloatArray>(kept.size)
                for (point in kept) {
                    val predicted = projectToFrame(point[8], point[9], placements[index], lens)
                    if (!predicted.inside) continue
                    residuals += floatArrayOf(
                        predicted.x,
                        predicted.y,
                        point[10] - predicted.x,
                        point[11] - predicted.y,
                    )
                }
                // Leggera, media o forte: la campana si stringe e il limite si alza insieme.
                // Una campana stretta con un limite basso non servirebbe a niente — potrebbe
                // descrivere l'allargamento ma non arrivarci.
                val (sigmaDivisor, maxFraction) = when (tuning.warpStrength.coerceIn(1, 3)) {
                    1 -> 4f to 0.015f
                    3 -> 10f to 0.040f
                    else -> 6f to 0.025f
                }
                val limit = max(frames[index].width, frames[index].height) * maxFraction
                warps[index] = LocalWarp.from(
                    residuals, frames[index].width, frames[index].height, limit, sigmaDivisor,
                )
            }
            // Chi non farà più da vicino a nessuno libera i suoi vettori di lavoro.
            //
            // La regola di prima chiedeva la distanza dal fotogramma corrente — «più lontano
            // di due campi visivi» — e su una griglia non scattava mai, perché in una griglia
            // nessuna foto è mai davvero lontana da un'altra. Risultato: le luminanze di
            // tutte le foto restavano in memoria fino alla fine, e con nove foto la memoria
            // finiva. La domanda giusta non è «quanto è lontano da qui», è **«qualcuno più
            // avanti lo userà ancora?»**, e si risponde con la stessa funzione che sceglie i
            // vicini. Sbagliare previsione non fa danno: la luminanza è pigra e si rifà dal
            // Bitmap, che è sempre lì.
            val alignedNow = aligned.indices.filter { aligned[it] }
            val stillNeeded = HashSet<Int>()
            for (waiting in queue) stillNeeded += anchorsOf(waiting, placements, lens, alignedNow)
            for (candidate in alignedNow) {
                if (candidate !in stillNeeded) frames[candidate].releaseWorkingData()
            }

            val magnitude = max(abs(finalPan), abs(finalTilt))
            worst = max(worst, magnitude)
            if (byFeatures > 0) {
                notes += "${frames[index].label}: allineato riconoscendo i dettagli " +
                    "($byFeatures ${if (byFeatures == 1) "vicino" else "vicini"} su ${anchors.size})"
            }
            if (index in postponed) {
                notes += "${frames[index].label}: al primo giro non c'era niente da misurare, " +
                    "ripreso con i vicini allineati nel frattempo"
            }
            notes += ("%s: %d punti di controllo, %d sopra l'%d%%%s · corretto %+.2f° / %+.2f° · " +
                "rollio %+.2f° · focale ×%.3f · concordanza %.0f%%%s").format(
                frames[index].label,
                candidates,
                kept.size,
                (chosen.threshold * 100).roundToInt(),
                if (chosen.lowered) {
                    " (chiesto %d%%, troppo severo: nessuno passava)".format((chosen.requested * 100).roundToInt())
                } else {
                    ""
                } + if (overruled) {
                    " · piramide sconfessata (proponeva %+.1f°, i punti dicono di no)"
                        .format(proposal.panDegrees)
                } else {
                    ""
                },
                finalPan,
                finalTilt,
                rollDegrees,
                focalScale,
                offset.confidence * 100f,
                warps[index]?.let { " · deformazione locale fino a %.1f px".format(it.worstShiftPixels) }.orEmpty(),
            )
        }

        // Il campo visivo vero, misurato invece che creduto. I 20 mm equivalenti da cui nasce
        // il numero dichiarato sono catalogo, non metrologia: se la focale stimata è
        // sistematicamente più lunga, il campo vero è più stretto, e le foto combaciano al
        // centro divergendo ai bordi — il difetto classico che nessun allineamento sistema,
        // perché non è un errore di puntamento ma di scala.
        if (focalEstimates.size >= 2) {
            val median = focalEstimates.sorted()[focalEstimates.size / 2]
            val trueFov = 2f * atan(tan(lens.horizontalFovDegrees.toRadians() / 2f) / median).toDegrees()
            notes += if (abs(median - 1f) >= FOCAL_NOTABLE_DEVIATION) {
                ("Campo visivo: dichiarato %.1f°, misurato %.1f° (focale ×%.3f su %d fotogrammi). " +
                    "Se resta costante, è la specifica a essere ottimistica.")
                    .format(lens.horizontalFovDegrees, trueFov, median, focalEstimates.size)
            } else {
                "Campo visivo: dichiarato %.1f°, misurato %.1f° — la specifica regge."
                    .format(lens.horizontalFovDegrees, trueFov)
            }
        }
        val verdict = buildList {
            if (keptCounts.isNotEmpty()) {
                val worstThreshold = thresholds.minOrNull() ?: 0f
                add(
                    "Punti di controllo: %d…%d per giunzione, soglia %d%%".format(
                        keptCounts.minOrNull() ?: 0,
                        keptCounts.maxOrNull() ?: 0,
                        (worstThreshold * 100).roundToInt(),
                    ),
                )
            }
            // Un fotogramma non misurato è la cosa più grave che possa esserci in questa
            // scheda, e stava scritta solo in fondo al log fra ottanta righe. Se i vicini si
            // sono spostati di nove gradi e lui è rimasto dov'era, la giunzione è fuori posto
            // di nove gradi — e non c'è sfumatura che la nasconda.
            // Il riferimento è già segnato come allineato, quindi si esclude da solo: non
            // serve più dare per scontato che sia il primo.
            val unmeasured = aligned.indices.filter { !aligned[it] }
            if (unmeasured.isNotEmpty()) {
                add(
                    "⚠ %d foto non misurate (%s): incollate alla posizione ipotizzata, mentre le altre si sono spostate fino a %.1f°"
                        .format(
                            unmeasured.size,
                            unmeasured.joinToString(", ") { frames[it].label },
                            worst,
                        ),
                )
            }
            if (starvedCount > 0) {
                add(
                    "⚠ %d giunzioni senza punti a sufficienza: lì l'allineamento non è verificato"
                        .format(starvedCount),
                )
            }
            if (overruledCount > 0) {
                add(
                    "⚠ %d spostamenti proposti sono stati scartati: erano agganci falsi"
                        .format(overruledCount),
                )
            }
            if (focalEstimates.size >= 2) {
                val median = focalEstimates.sorted()[focalEstimates.size / 2]
                val trueFov = 2f * atan(tan(lens.horizontalFovDegrees.toRadians() / 2f) / median).toDegrees()
                add(
                    "Campo visivo: dichiarato %.1f°, misurato %.1f°%s".format(
                        lens.horizontalFovDegrees, trueFov,
                        if (abs(median - 1f) >= FOCAL_NOTABLE_DEVIATION) " ← mettilo nelle impostazioni" else "",
                    ),
                )
            }
            val warped = warps.count { it != null }
            if (warped > 0) {
                add(
                    "Deformazione locale su %d fotogrammi, fino a %.0f px".format(
                        warped, warps.filterNotNull().maxOf { it.worstShiftPixels },
                    ),
                )
            } else if (tuning.localWarp) {
                add("Deformazione locale non applicata: punti di controllo insufficienti")
            }
        }
        return Refinement(placements, notes, worst, aligned, photometric, warps.toList(), verdict, joints)
    }

    private class ControlPointTally(val candidates: Int, val kept: List<FloatArray>)

    /** I punti scelti e la soglia a cui si è dovuto scendere per averne abbastanza. */
    private class ChosenPoints(val points: List<FloatArray>, val threshold: Float, val requested: Float) {
        val lowered: Boolean get() = threshold < requested - 1e-4f
    }

    /**
     * Sceglie i punti di controllo partendo dalla qualità chiesta e scendendo se non bastano.
     *
     * Una soglia è un desiderio, non un dato di fatto: su una parete uniforme o in controluce
     * nemmeno un punto raggiunge il novantacinque per cento, e pretenderlo significa restare
     * senza. Restare senza non è «essere prudenti»: è spegnere il bundle adjustment, il
     * rollio, la focale, la deformazione locale, la fotometria e la misura del campo visivo
     * tutti insieme, e ritrovarsi con la sola registrazione a piramide di cui nessuno
     * controlla più il lavoro. Meglio una manciata di punti all'ottanta per cento, e dirlo.
     */
    private fun selectControlPoints(
        matched: List<FloatArray>,
        requested: Float,
        wantsWarp: Boolean,
    ): ChosenPoints {
        val target = if (wantsWarp) CONTROL_TARGET_KEPT else CONTROL_MIN_KEPT
        var threshold = requested
        while (true) {
            val points = matched.filter { it[12] >= threshold }
            if (points.size >= target || threshold <= CONTROL_FLOOR_NCC + 1e-4f) {
                return ChosenPoints(points, threshold, requested)
            }
            threshold = max(CONTROL_FLOOR_NCC, threshold - CONTROL_NCC_STEP)
        }
    }

    /**
     * Il piccolo bundle adjustment di un fotogramma, come lo fanno gli stitcher seri.
     *
     * Ogni punto di controllo porta il suo residuo (rLon, rLat) e la sua posizione (u, v)
     * rispetto al centro del fotogramma mobile. Un puro spostamento muove tutti i punti
     * dello stesso vettore; una rotazione attorno all'asse ottico li muove tangenzialmente
     * (−v, +u)·R; un errore di focale radialmente (−u, −v)·d. Si risolvono insieme ai
     * minimi quadrati — è la linearizzazione per piccoli angoli del Levenberg–Marquardt di
     * Hugin/Autopano — con una passata di potatura dei fuori posto. Restituisce
     * [dPan, dTilt, rollio in gradi, scala focale da applicare, scala focale letta nei punti], o
     * null se il sistema non è affidabile.
     *
     * Con la lente nota la focale non è un'incognita e la prima scala vale uno. Quella letta nei
     * punti resta come controllo: se si scosta sempre, è il campo noto a essere sbagliato.
     */
    private fun fitPlacement(points: List<FloatArray>): FloatArray? {
        val free = fitPlacement(points, focalKnown = false)
        if (!lensLocked) return free?.let { it + it[3] }
        val locked = fitPlacement(points, focalKnown = true) ?: return null
        return locked + (free?.get(3) ?: 1f)
    }

    private fun fitPlacement(points: List<FloatArray>, focalKnown: Boolean): FloatArray? {
        var current = points
        var solution: DoubleArray? = null
        repeat(2) { round ->
            val sol = solvePlacementLeastSquares(current, focalKnown) ?: return@repeat
            solution = sol
            if (round == 0) {
                val residuals = current.map { p -> placementResidual(p, sol) }
                val median = residuals.sorted()[residuals.size / 2]
                val filtered = current.filterIndexed { i, _ -> residuals[i] <= 2.5f * median + 1e-4f }
                if (filtered.size >= CONTROL_MIN_KEPT) current = filtered
            }
        }
        val sol = solution ?: return null
        val rollDeg = Math.toDegrees(sol[2]).toFloat()
        val scaleAdjust = sol[3].toFloat()
        // Un rollio impossibile per una camera su gimbal vuol dire punti cattivi: lì si torna
        // alla sola traslazione. La focale invece non si butta, si **limita**: fin qui bastava
        // che la focale vera fosse più di un 4% diversa dalla specifica perché *tutta* la
        // correzione — traslazione e rollio compresi — venisse scartata in silenzio. Una
        // specifica ottimistica non è un buon motivo per rinunciare all'allineamento.
        if (abs(rollDeg) > MAX_ROLL_DEGREES) return null
        val freedom = tuning.focalFreedom.coerceIn(0f, MAX_FOCAL_FREEDOM)
        val limitedScale = scaleAdjust.coerceIn(-freedom, freedom)
        return floatArrayOf(sol[0].toFloat(), sol[1].toFloat(), rollDeg, 1f + limitedScale)
    }

    /** Le equazioni normali 4×4 del modello, risolte con eliminazione di Gauss. */
    private fun solvePlacementLeastSquares(points: List<FloatArray>, focalKnown: Boolean): DoubleArray? {
        val n = DoubleArray(16)
        val t = DoubleArray(4)
        val row = DoubleArray(4)
        for (p in points) {
            val u = p[2].toDouble()
            val v = p[3].toDouble()
            // Equazione della longitudine: rLon = a − v·R − u·d
            row[0] = 1.0; row[1] = 0.0; row[2] = -v; row[3] = if (focalKnown) 0.0 else -u
            accumulate(n, t, row, p[0].toDouble())
            // Equazione della latitudine: rLat = b + u·R − v·d
            row[0] = 0.0; row[1] = 1.0; row[2] = u; row[3] = if (focalKnown) 0.0 else -v
            accumulate(n, t, row, p[1].toDouble())
        }
        // Tolta dalle equazioni, non azzerata dopo: su una sovrapposizione che sta tutta da un lato
        // la focale si porta via un pezzo di pan, e scartarla a conti fatti lo perderebbe.
        if (focalKnown) n[15] = 1.0
        return solve4x4(n, t)
    }

    private fun accumulate(n: DoubleArray, t: DoubleArray, row: DoubleArray, y: Double) {
        for (i in 0 until 4) {
            t[i] += row[i] * y
            for (j in 0 until 4) n[i * 4 + j] += row[i] * row[j]
        }
    }

    private fun solve4x4(matrix: DoubleArray, vector: DoubleArray): DoubleArray? {
        val a = matrix.copyOf()
        val b = vector.copyOf()
        for (col in 0 until 4) {
            var pivot = col
            for (r in col + 1 until 4) {
                if (abs(a[r * 4 + col]) > abs(a[pivot * 4 + col])) pivot = r
            }
            if (abs(a[pivot * 4 + col]) < 1e-9) return null
            if (pivot != col) {
                for (j in 0 until 4) {
                    val tmp = a[col * 4 + j]; a[col * 4 + j] = a[pivot * 4 + j]; a[pivot * 4 + j] = tmp
                }
                val tmp = b[col]; b[col] = b[pivot]; b[pivot] = tmp
            }
            val diag = a[col * 4 + col]
            for (r in 0 until 4) {
                if (r == col) continue
                val factor = a[r * 4 + col] / diag
                for (j in 0 until 4) a[r * 4 + j] -= factor * a[col * 4 + j]
                b[r] -= factor * b[col]
            }
        }
        return DoubleArray(4) { b[it] / a[it * 4 + it] }
    }

    /**
     * La correzione fotometrica di un fotogramma: guadagno e compensazione di vignettatura.
     *
     * `fattore(x, y) = guadagno / V(r)` con `V(r) = 1 + a·r² + b·r⁴` e `r` normalizzato al
     * semidiagonale. È il modello classico dell'ottimizzazione fotometrica di Autopano:
     * l'esposizione varia da scatto a scatto, la caduta di luce ai bordi è dell'obiettivo
     * ed è uguale per tutti.
     */
    private class FrameCorrection(
        val gain: Float,
        val vignetteA: Float,
        val vignetteB: Float,
        frameWidth: Int,
        frameHeight: Int,
    ) {
        private val halfW = frameWidth / 2f
        private val halfH = frameHeight / 2f
        private val invNorm = 1f / (halfW * halfW + halfH * halfH)

        fun factorAt(x: Float, y: Float): Float {
            val dx = x - halfW
            val dy = y - halfH
            val r2 = (dx * dx + dy * dy) * invNorm
            val v = (1f + vignetteA * r2 + vignetteB * r2 * r2).coerceAtLeast(0.4f)
            return gain / v
        }
    }

    private class PhotometricFit(val gains: FloatArray, val vignetteA: Float, val vignetteB: Float)

    /**
     * La stima fotometrica globale, dai campioni dei punti di controllo.
     *
     * Lo stesso punto del mondo visto da due foto: la differenza dei logaritmi delle
     * luminanze è la somma della differenza di esposizione e della differenza di
     * vignettatura ai due raggi. Con tanti punti sparsi si risolvono insieme, ai minimi
     * quadrati, i guadagni di ogni foto (la prima fa da riferimento) e i due coefficienti
     * della caduta ai bordi. È il pezzo che mancava: la catena dei guadagni vedeva solo le
     * mediane e la vignettatura le sembrava esposizione — da lì le bande scure alle
     * giunzioni.
     */
    private fun fitPhotometric(samples: List<FloatArray>, frameCount: Int): PhotometricFit? {
        if (samples.size < PHOTOMETRIC_MIN_SAMPLES) return null
        val present = samples.flatMap { listOf(it[0].toInt(), it[1].toInt()) }.distinct().sorted()
        if (present.size < 2) return null
        val reference = present.first()
        val gainColumn = HashMap<Int, Int>()
        var next = 0
        present.forEach { frame -> if (frame != reference) gainColumn[frame] = next++ }
        val size = next + 2
        val colA = next
        val colB = next + 1

        val n = DoubleArray(size * size)
        val t = DoubleArray(size)
        val row = DoubleArray(size)
        for (s in samples) {
            java.util.Arrays.fill(row, 0.0)
            val fixed = s[0].toInt()
            val movingIdx = s[1].toInt()
            val y = kotlin.math.ln(s[3].toDouble().coerceAtLeast(1.0)) -
                kotlin.math.ln(s[2].toDouble().coerceAtLeast(1.0))
            // y = logG_f − logG_m + a·(r²m − r²f) + b·(r⁴m − r⁴f)
            gainColumn[fixed]?.let { row[it] = 1.0 }
            gainColumn[movingIdx]?.let { row[it] = -1.0 }
            val r2f = s[4].toDouble()
            val r2m = s[5].toDouble()
            row[colA] = r2m - r2f
            row[colB] = r2m * r2m - r2f * r2f
            for (i in 0 until size) {
                if (row[i] == 0.0) continue
                t[i] += row[i] * y
                for (j in 0 until size) n[i * size + j] += row[i] * row[j]
            }
        }
        val solution = solveLinearSystem(size, n, t) ?: return null

        val a = solution[colA].toFloat()
        val b = solution[colB].toFloat()
        if (a !in -VIGNETTE_LIMIT..VIGNETTE_LIMIT || b !in -VIGNETTE_LIMIT..VIGNETTE_LIMIT) return null

        // I guadagni si centrano sulla media, invece di essere appesi al primo fotogramma.
        //
        // Il sistema fissa a uno il guadagno del primo e stima gli altri rispetto a lui, ma
        // «rispetto a lui» significa lungo una catena di sovrapposizioni: su nove foto il
        // fotogramma in fondo è a cinque anelli di distanza e accumula tutta la deriva. Con
        // una fila di cielo bruciato e due di mare in ombra si arrivava a guadagni di 2,00
        // — cioè il limite — e moltiplicare per due una foto che ha già del bianco significa
        // **bruciarla**: il bianco non torna indietro, e il mare veniva slavato.
        //
        // Chi è la foto «giusta» non lo decide l'ordine di scatto. Togliendo la media dei
        // logaritmi il livello resta quello medio della panoramica, e la correzione più
        // grossa si dimezza: chi è chiaro viene scurito (e lo scuro si recupera) invece che
        // il contrario. È quello che fa Hugin quando pareggia le esposizioni.
        val logGains = HashMap<Int, Double>(present.size)
        present.forEach { frame ->
            logGains[frame] = if (frame == reference) 0.0 else solution[gainColumn[frame]!!]
        }
        val centre = logGains.values.average()
        var worst = 0.0
        logGains.replaceAll { _, value -> (value - centre).also { worst = max(worst, abs(it)) } }

        // Se anche così si sfora, si comprime **tutto** dello stesso fattore invece di
        // tagliare i singoli: tagliare rompe i rapporti fra le foto, e due giunzioni vicine
        // finiscono corrette in modo diverso — che è peggio di una panoramica un po' meno
        // pareggiata.
        val ceiling = kotlin.math.ln(MAX_PHOTO_GAIN.toDouble())
        if (worst > ceiling) {
            val squeeze = ceiling / worst
            logGains.replaceAll { _, value -> value * squeeze }
        }

        val gains = FloatArray(frameCount) { 1f }
        present.forEach { frame ->
            gains[frame] = kotlin.math.exp(logGains[frame]!!).toFloat()
                .coerceIn(MIN_PHOTO_GAIN, MAX_PHOTO_GAIN)
        }
        // Le foto senza campioni (non allineate) ereditano il guadagno della più vicina
        // fra quelle stimate: meglio di una pezza a guadagno pieno.
        for (frame in 0 until frameCount) {
            if (frame in present) continue
            val nearest = present.minByOrNull { abs(it - frame) } ?: continue
            gains[frame] = gains[nearest]
        }
        return PhotometricFit(gains, a, b)
    }

    /** Eliminazione di Gauss con pivot, per sistemi piccoli di taglia qualunque. */
    private fun solveLinearSystem(size: Int, matrix: DoubleArray, vector: DoubleArray): DoubleArray? {
        val a = matrix.copyOf()
        val b = vector.copyOf()
        for (col in 0 until size) {
            var pivot = col
            for (r in col + 1 until size) {
                if (abs(a[r * size + col]) > abs(a[pivot * size + col])) pivot = r
            }
            if (abs(a[pivot * size + col]) < 1e-9) return null
            if (pivot != col) {
                for (j in 0 until size) {
                    val tmp = a[col * size + j]
                    a[col * size + j] = a[pivot * size + j]
                    a[pivot * size + j] = tmp
                }
                val tmp = b[col]
                b[col] = b[pivot]
                b[pivot] = tmp
            }
            val diag = a[col * size + col]
            for (r in 0 until size) {
                if (r == col) continue
                val factor = a[r * size + col] / diag
                for (j in 0 until size) a[r * size + j] -= factor * a[col * size + j]
                b[r] -= factor * b[col]
            }
        }
        return DoubleArray(size) { b[it] / a[it * size + it] }
    }

    private fun placementResidual(p: FloatArray, sol: DoubleArray): Float {
        val u = p[2].toDouble()
        val v = p[3].toDouble()
        val eLon = p[0] - (sol[0] - v * sol[2] - u * sol[3])
        val eLat = p[1] - (sol[1] + u * sol[2] - v * sol[3])
        return sqrt(eLon * eLon + eLat * eLat).toFloat()
    }

    /**
     * I punti di controllo fra due fotogrammi, alla maniera di Autopano: tanti, e filtrati
     * per qualità.
     *
     * Nel fotogramma fermo si scelgono almeno centocinquanta dettagli con carattere in
     * entrambe le direzioni, sparsi su tutta la sovrapposizione. Ognuno si va a ritrovare
     * nell'altro fotogramma per correlazione piena, in un raggio piccolo attorno a dove il
     * piazzamento globale lo prevede. Si tengono solo i ritrovamenti sopra la soglia di
     * qualità: un punto sotto l'ottanta per cento non è un punto di controllo, è un'opinione.
     * Ogni superstite porta il suo residuo in gradi, e la media potata dei residui è la
     * rifinitura.
     */
    private suspend fun controlPoints(
        moving: Frame,
        fixed: Frame,
        movingPlacement: FramePlacement,
        fixedPlacement: FramePlacement,
        lens: PinholeLens,
    ): ControlPointTally {
        val gray = fixed.gray
        val margin = CONTROL_PATCH_RADIUS + 2
        val searchPx = (lens.focalPixels * CONTROL_SEARCH_DEGREES.toRadians()).coerceAtLeast(6f)

        // Prima i candidati: il punto con più carattere in ogni cella della sovrapposizione.
        // Il passo della griglia si stringe finché i candidati non bastano.
        var step = CONTROL_GRID_STEP
        var picked: List<IntArray> = emptyList()
        while (true) {
            val found = mutableListOf<IntArray>()
            var cy = margin
            while (cy < fixed.height - margin - step) {
                var cx = margin
                while (cx < fixed.width - margin - step) {
                    var bestScore = 0f
                    var bestX = -1
                    var bestY = -1
                    var yy = cy
                    while (yy < cy + step) {
                        var xx = cx
                        while (xx < cx + step) {
                            val i = yy * fixed.width + xx
                            val dx = abs(gray.luminance(i + 2) - gray.luminance(i - 2))
                            val dy = abs(
                                gray.luminance(i + 2 * fixed.width) - gray.luminance(i - 2 * fixed.width),
                            )
                            val score = min(dx, dy)
                            if (score > bestScore) {
                                bestScore = score
                                bestX = xx
                                bestY = yy
                            }
                            xx += 2
                        }
                        yy += 2
                    }
                    if (bestScore >= CONTROL_MIN_TEXTURE && bestX >= 0) {
                        val world = frameToWorld(bestX.toFloat(), bestY.toFloat(), fixedPlacement, lens)
                        if (projectToFrame(world[0], world[1], movingPlacement, lens).inside) {
                            found += intArrayOf(bestX, bestY)
                        }
                    }
                    cx += step
                }
                cy += step
            }
            picked = found
            val wanted = (CONTROL_MIN_CANDIDATES * tuning.candidateScale).roundToInt()
            if (found.size >= wanted || step <= CONTROL_MIN_GRID_STEP) break
            step = (step * 2) / 3
        }

        // La ricerca di ogni punto è indipendente dalle altre: si spartiscono fra i core.
        val movingGray = moving.gray
        val candidates = picked.take((CONTROL_MAX_CANDIDATES * tuning.candidateScale).roundToInt())
        val kept = coroutineScope {
            candidates.chunked((candidates.size / MAX_STITCH_WORKERS + 1).coerceAtLeast(8))
                .map { chunk ->
                    async(Dispatchers.Default) {
                        val local = mutableListOf<FloatArray>()
                        for (candidate in chunk) {
                            val world = frameToWorld(candidate[0].toFloat(), candidate[1].toFloat(), fixedPlacement, lens)
                            val predicted = projectToFrame(world[0], world[1], movingPlacement, lens)
                            if (!predicted.inside) continue
                            val found = matchControlPoint(
                                template = gray, templateWidth = fixed.width,
                                sourceX = candidate[0], sourceY = candidate[1],
                                target = movingGray, targetWidth = moving.width, targetHeight = moving.height,
                                centerX = predicted.x, centerY = predicted.y,
                                radiusPx = searchPx,
                            ) ?: continue
                            val worldFound = frameToWorld(found[0], found[1], movingPlacement, lens)
                            // Oltre al residuo, la posizione del punto nel fotogramma mobile
                            // (in gradi dal centro) — distingue spostamento, rotazione e
                            // focale — e le due luminanze con i raggi normalizzati, che sono
                            // il cibo della stima fotometrica: guadagni e vignettatura.
                            val halfWf = fixed.width / 2f
                            val halfHf = fixed.height / 2f
                            val halfWm = moving.width / 2f
                            val halfHm = moving.height / 2f
                            val fx = candidate[0] - halfWf
                            val fy = candidate[1] - halfHf
                            val mx = found[0] - halfWm
                            val my = found[1] - halfHm
                            local += floatArrayOf(
                                wrapDegrees(world[0] - worldFound[0]),
                                world[1] - worldFound[1],
                                ((found[0] - lens.imageWidth / 2f) / lens.focalPixels).toDegrees(),
                                ((lens.imageHeight / 2f - found[1]) / lens.focalPixels).toDegrees(),
                                gray.luminance(candidate[1] * fixed.width + candidate[0]),
                                movingGray.luminance(
                                    found[1].toInt().coerceIn(0, moving.height - 1) * moving.width +
                                        found[0].toInt().coerceIn(0, moving.width - 1),
                                ),
                                (fx * fx + fy * fy) / (halfWf * halfWf + halfHf * halfHf),
                                (mx * mx + my * my) / (halfWm * halfWm + halfHm * halfHm),
                                // La direzione nel mondo del dettaglio (vista dal fotogramma
                                // fermo, di cui ci fidiamo) e il pixel dove il fotogramma
                                // mobile lo ha davvero trovato: con il piazzamento finale in
                                // mano, la differenza fra previsione e ritrovamento è
                                // esattamente il campo di deformazione locale.
                                world[0],
                                world[1],
                                found[0],
                                found[1],
                                found[2],
                            )
                        }
                        local
                    }
                }
                .awaitAll()
                .flatten()
        }
        return ControlPointTally(picked.size, kept)
    }

    /**
     * Ritrova un ritaglio nel fotogramma mobile, e risponde solo se la qualità supera la
     * soglia. Correlazione a media e varianza tolte, ricerca piena pixel per pixel: il raggio
     * è piccolo e la completezza costa poco.
     */
    private fun matchControlPoint(
        template: ByteArray,
        templateWidth: Int,
        sourceX: Int,
        sourceY: Int,
        target: ByteArray,
        targetWidth: Int,
        targetHeight: Int,
        centerX: Float,
        centerY: Float,
        radiusPx: Float,
    ): FloatArray? {
        val r = CONTROL_PATCH_RADIUS
        val side = 2 * r + 1
        val patch = FloatArray(side * side)
        var mean = 0f
        for (dy in -r..r) {
            for (dx in -r..r) {
                val v = template.luminance((sourceY + dy) * templateWidth + sourceX + dx)
                patch[(dy + r) * side + dx + r] = v
                mean += v
            }
        }
        mean /= patch.size
        var norm = 0f
        for (i in patch.indices) {
            patch[i] -= mean
            norm += patch[i] * patch[i]
        }
        if (norm < CONTROL_MIN_VARIANCE) return null

        val minX = (centerX - radiusPx).toInt().coerceAtLeast(r)
        val maxX = (centerX + radiusPx).toInt().coerceAtMost(targetWidth - 1 - r)
        val minY = (centerY - radiusPx).toInt().coerceAtLeast(r)
        val maxY = (centerY + radiusPx).toInt().coerceAtMost(targetHeight - 1 - r)
        if (minX > maxX || minY > maxY) return null

        // Prima a passo largo, poi fine attorno al migliore.
        //
        // La finestra di ricerca e` quasi cinquanta pixel di lato: duemilaquattrocento
        // posizioni, e per ognuna un quadratino da centosessantanove pixel da correlare. Ma la
        // superficie di correlazione non e` fatta di punte isolate — il quadratino e` largo
        // tredici pixel, quindi il massimo e` una collina larga qualche pixel, non uno spillo.
        // Guardando una posizione su due si trova sempre il fianco della collina giusta, e la
        // cima esatta si prende con una passata fitta di due pixel attorno. Seicento posizioni
        // invece di duemilaquattrocento, e il massimo e` lo stesso.
        var bestX = -1
        var bestY = -1
        var best = -1f
        var py = minY
        while (py <= maxY) {
            var px = minX
            while (px <= maxX) {
                val ncc = nccAt(target, targetWidth, px, py, patch, r, side, norm)
                if (ncc > best) {
                    best = ncc
                    bestX = px
                    bestY = py
                }
                px += CONTROL_SEARCH_STRIDE
            }
            py += CONTROL_SEARCH_STRIDE
        }
        if (bestX < 0) return null
        val fromX = (bestX - CONTROL_SEARCH_STRIDE).coerceAtLeast(minX)
        val toX = (bestX + CONTROL_SEARCH_STRIDE).coerceAtMost(maxX)
        val fromY = (bestY - CONTROL_SEARCH_STRIDE).coerceAtLeast(minY)
        val toY = (bestY + CONTROL_SEARCH_STRIDE).coerceAtMost(maxY)
        for (fy in fromY..toY) {
            for (fx in fromX..toX) {
                val ncc = nccAt(target, targetWidth, fx, fy, patch, r, side, norm)
                if (ncc > best) {
                    best = ncc
                    bestX = fx
                    bestY = fy
                }
            }
        }
        if (best < CONTROL_FLOOR_NCC) return null
        return floatArrayOf(bestX.toFloat(), bestY.toFloat(), best)
    }

    /**
     * La correlazione normalizzata in una passata sola invece che in due.
     *
     * Il conto di prima leggeva il quadratino due volte: una per farsi la media della zona, una
     * per correlare. La seconda lettura non serve, e non e` un'approssimazione — e` algebra. Il
     * quadratino di riferimento e` gia` a media zero, quindi la somma dei suoi valori e` zero,
     * e nel prodotto scalare il termine della media sparisce da solo: sommare i prodotti con i
     * valori grezzi da` esattamente lo stesso numero. La varianza della zona, allo stesso modo,
     * e` la somma dei quadrati meno il quadrato della somma. Una passata, tre accumulatori, e
     * lo stesso risultato di prima fino all'ultima cifra.
     *
     * Torna un valore negativo quando la zona e` troppo piatta perche` la correlazione
     * significhi qualcosa: un muro bianco correla benissimo con qualunque altro muro bianco.
     */
    private fun nccAt(
        target: ByteArray,
        targetWidth: Int,
        px: Int,
        py: Int,
        patch: FloatArray,
        r: Int,
        side: Int,
        patchNorm: Float,
    ): Float {
        var sum = 0f
        var sumSquares = 0f
        var dot = 0f
        for (dy in -r..r) {
            val rowBase = (py + dy) * targetWidth + px
            val patchBase = (dy + r) * side + r
            for (dx in -r..r) {
                val v = target.luminance(rowBase + dx)
                sum += v
                sumSquares += v * v
                dot += v * patch[patchBase + dx]
            }
        }
        // In doppia precisione perche` e` una differenza fra due numeri grandi e vicini: in
        // singola, su una zona quasi uniforme, si perderebbero le cifre che contano.
        val variance = (sumSquares.toDouble() - sum.toDouble() * sum / patch.size).toFloat()
        if (variance < CONTROL_MIN_VARIANCE) return -1f
        return dot / sqrt(variance * patchNorm)
    }

    /** La media dei residui senza le code: il dieci per cento più estremo per lato non vota. */
    private fun trimmedMean(values: List<Float>): Float {
        if (values.isEmpty()) return 0f
        val sorted = values.sorted()
        val trim = sorted.size / 10
        val slice = sorted.subList(trim, sorted.size - trim)
        return if (slice.isEmpty()) sorted[sorted.size / 2] else slice.average().toFloat()
    }

    private class Offset(
        val panDegrees: Float,
        val tiltDegrees: Float,
        val confidence: Float,
        /** Quanti dettagli hanno votato la misura: è il peso con cui vale, più della frazione. */
        val inliers: Int = 0,
    )

    /**
     * L'allineamento grossolano fatto riconoscendo dettagli, non correlando pixel.
     *
     * È la strada principale, e la piramide resta solo come ripiego. Il motivo sta nei log:
     * su una scena di mare e cielo la correlazione a piramide non ha niente a cui aggrapparsi
     * in orizzontale — mare resta mare, cielo resta cielo — e il suo massimo è rumore. I punti
     * di controllo invece funzionano ma cercano in sette decimi di grado: un ramo fuori posto
     * di due gradi non lo vedono nemmeno, scartano quel punto, e restituiscono «tutto a posto»
     * misurando solo dove il problema non c'era.
     *
     * Qui ogni dettaglio diventa una firma di 256 bit che dipende da com'è fatto, non da dove
     * sta: due dettagli si abbinano a qualunque distanza. Poi si vota. Gli abbinamenti giusti
     * concordano tutti sullo stesso spostamento angolare; quelli sbagliati cadono ognuno per
     * conto suo, e non fanno maggioranza da nessuna parte.
     */
    private fun registerByFeatures(
        moving: Frame,
        fixed: Frame,
        movingPlacement: FramePlacement,
        fixedPlacement: FramePlacement,
        lens: PinholeLens,
        /**
         * Quanto lontano si accetta che un dettaglio sia finito rispetto a dove lo si aspettava.
         *
         * In rifinitura è stretta: gli angoli sono già stati tarati e resta la deriva. In
         * taratura è larghissima, perché è proprio l'errore grosso che si sta cercando.
         */
        maxDegrees: Float = FEATURE_MAX_DEGREES,
        searchFraction: Float = FEATURE_SEARCH_FRACTION,
        /**
         * Quanto fitta è la griglia dei dettagli.
         *
         * In rifinitura basta larga: la correzione è piccola e i punti di controllo fanno il
         * grosso. In taratura serve fitta, e non è un'opinione: sulle nove foto della spiaggia,
         * con la cella da 64 px la giunzione fra la fila centrale e quella alta metteva
         * d'accordo quattro dettagli, con quella da 24 ne mette d'accordo ventinove. Sotto i sei
         * la misura si butta, e con quattro si sarebbe buttata anche quella giusta.
         */
        cell: Int = FEATURE_CELL,
        minInliers: Int = FEATURE_MIN_INLIERS,
        minRatio: Float = FEATURE_MIN_RATIO,
    ): Offset? {
        // Dove si sovrappongono, nei pixel dell'uno e in quelli dell'altro.
        var fx0 = Int.MAX_VALUE
        var fy0 = Int.MAX_VALUE
        var fx1 = -1
        var fy1 = -1
        var mx0 = Int.MAX_VALUE
        var my0 = Int.MAX_VALUE
        var mx1 = -1
        var my1 = -1
        var y = FEATURE_SCAN_STEP / 2
        while (y < fixed.height) {
            var x = FEATURE_SCAN_STEP / 2
            while (x < fixed.width) {
                val world = frameToWorld(x.toFloat(), y.toFloat(), fixedPlacement, lens)
                val point = projectToFrame(world[0], world[1], movingPlacement, lens)
                if (point.inside) {
                    if (x < fx0) fx0 = x
                    if (x > fx1) fx1 = x
                    if (y < fy0) fy0 = y
                    if (y > fy1) fy1 = y
                    val px = point.x.toInt()
                    val py = point.y.toInt()
                    if (px < mx0) mx0 = px
                    if (px > mx1) mx1 = px
                    if (py < my0) my0 = py
                    if (py > my1) my1 = py
                }
                x += FEATURE_SCAN_STEP
            }
            y += FEATURE_SCAN_STEP
        }
        if (fx1 < 0 || mx1 < 0) return null

        // Nel fotogramma mobile si cerca più largo della sovrapposizione prevista: è lì che
        // sta tutto il senso di questo metodo, cioè poter trovare un dettaglio anche dove la
        // geometria non se lo aspettava.
        val slack = (max(moving.width, moving.height) * searchFraction).toInt()
        val fixedPoints = FeatureMatcher.detect(
            fixed.gray, fixed.width, fixed.height, fx0, fy0, fx1, fy1, cell,
        )
        val movingPoints = FeatureMatcher.detect(
            moving.gray, moving.width, moving.height,
            mx0 - slack, my0 - slack, mx1 + slack, my1 + slack, cell,
        )
        if (fixedPoints.size < FEATURE_MIN_POINTS || movingPoints.size < FEATURE_MIN_POINTS) return null

        val matches = FeatureMatcher.match(fixedPoints, movingPoints)
        if (matches.size < minInliers) return null

        // Da ogni abbinamento, di quanto il fotogramma mobile dovrebbe spostarsi perché quel
        // dettaglio finisca dove il fotogramma fermo dice che sta.
        val panShift = FloatArray(matches.size)
        val tiltShift = FloatArray(matches.size)
        for (i in matches.indices) {
            val m = matches[i]
            val here = frameToWorld(m.fixedX.toFloat(), m.fixedY.toFloat(), fixedPlacement, lens)
            val there = frameToWorld(m.movingX.toFloat(), m.movingY.toFloat(), movingPlacement, lens)
            panShift[i] = wrapDegrees(here[0] - there[0])
            tiltShift[i] = here[1] - there[1]
        }

        // Il voto, in due tempi. Prima si cerca la casella più affollata di una griglia grossa
        // — è la maggioranza, e non si lascia spostare da qualche voto lontano. Poi si prende
        // la media di chi sta dentro quella casella e nelle vicinanze, che è la misura fine.
        var bestCount = 0
        var bestPan = 0f
        var bestTilt = 0f
        for (i in matches.indices) {
            if (abs(panShift[i]) > maxDegrees || abs(tiltShift[i]) > maxDegrees) continue
            var count = 0
            for (j in matches.indices) {
                if (abs(panShift[j] - panShift[i]) <= FEATURE_VOTE_DEGREES &&
                    abs(tiltShift[j] - tiltShift[i]) <= FEATURE_VOTE_DEGREES
                ) {
                    count++
                }
            }
            if (count > bestCount) {
                bestCount = count
                bestPan = panShift[i]
                bestTilt = tiltShift[i]
            }
        }
        if (bestCount < minInliers) return null

        var sumPan = 0f
        var sumTilt = 0f
        var inliers = 0
        for (i in matches.indices) {
            if (abs(panShift[i] - bestPan) <= FEATURE_VOTE_DEGREES &&
                abs(tiltShift[i] - bestTilt) <= FEATURE_VOTE_DEGREES
            ) {
                sumPan += panShift[i]
                sumTilt += tiltShift[i]
                inliers++
            }
        }
        if (inliers < minInliers) return null
        val ratio = inliers.toFloat() / matches.size
        if (ratio < minRatio) return null

        return Offset(sumPan / inliers, sumTilt / inliers, ratio.coerceIn(0f, 1f), inliers)
    }

    /** Una giunzione misurata: quanto era stato chiesto, quanto è stato fatto, con che appoggio. */
    private class ScaleSample(
        val vertical: Boolean,
        val fromLabel: String,
        val toLabel: String,
        val asked: Float,
        val done: Float,
        val inliers: Int,
    ) {
        val ratio: Float get() = done / asked
    }

    /** Di quanto il gimbal si muove davvero, rispetto a quanto gli si è chiesto. */
    private class GimbalScale(
        val pan: Float,
        val tilt: Float,
        val panPairs: Int,
        val tiltPairs: Int,
        /** Un asse non si è potuto misurare e ha preso in prestito il fattore dell'altro. */
        val borrowed: Boolean,
        /**
         * Le singole giunzioni misurate, per poterle mettere in tabella.
         *
         * Un fattore solo dice *quanto* si sbaglia; la tabella dice se si sbaglia **sempre allo
         * stesso modo**. È la differenza fra una scala storta — che si corregge con un numero — e
         * un movimento che risponde male, che non si correggerebbe affatto. Su un errore di
         * scala i rapporti delle varie giunzioni si somigliano tutti; se ballano, il modello del
         * movimento è sbagliato e moltiplicare non basta.
         */
        val samples: List<ScaleSample>,
    )

    /**
     * La taratura del gimbal, misurata sulle foto.
     *
     * Questo pezzo nasce da nove foto vere e da un conto che non tornava. Il piano diceva tre
     * file a 32,02° di distanza; misurando le foto una per una, la distanza fra una fila e
     * l'altra era di 42°. Non un'imprecisione: il 31% in più, sempre lo stesso, su tutte e tre
     * le colonne. E la prova senza appello era nella fila bassa, dove non si vede un filo di
     * cielo: con 32° di passo il bordo alto di quelle foto sarebbe stato dieci gradi sopra
     * l'orizzonte, e il cielo si sarebbe dovuto vedere per forza.
     *
     * Da lì viene tutto il resto. L'albero spezzato in due che si vedeva a sinistra era il
     * bordo fra la fila alta e quella centrale, spostato di dieci gradi. E l'allineamento non
     * poteva rimediare perché gli era stato proibito: la finestra di ricerca era di quattro
     * gradi, «tanto il gimbal gli angoli li sa». Non li sa.
     *
     * Quindi si misura. Per ogni coppia di foto della stessa fila, e per ogni coppia della
     * stessa colonna, si guarda di quanto si sono spostate **davvero** e lo si confronta con
     * quanto era stato chiesto. Il rapporto è uno solo per tutta la panoramica — è un errore di
     * scala, non un capriccio — e si prende la mediana pesata, così una coppia che ha abbinato
     * quattro dettagli su una nuvola non conta come una che ne ha abbinati duecento sui coralli.
     *
     * Se un asse non si riesce a misurare — succede: fra una foto e l'altra della fila
     * centrale c'è solo cielo e mare aperto, che si muovono e non si abbinano — si presta il
     * fattore dell'altro asse. È lo stesso meccanismo che sbaglia, ed è meglio del niente:
     * misurato sulle nove foto, prestare il fattore verticale a quello orizzontale porta il
     * disaccordo fra fotogrammi da 34,0 a 29,7, contro il 28,6 della misura vera su due assi.
     */
    private suspend fun measureGimbalScale(
        frames: List<Frame>,
        placements: List<FramePlacement>,
        lens: PinholeLens,
        /**
         * Vero quando l'inclinazione arriva dalla gravità, e allora il prestito fra assi va
         * spento.
         *
         * Il prestito serviva a coprire l'asse che le immagini non riescono a misurare, ed era
         * ragionevole finché i due assi si misuravano allo stesso modo. Con l'inclinazione presa
         * dalla gravità non lo è più: le pose *sono già* quelle vere in verticale, quindi la
         * misura verticale sulle immagini vale uno per costruzione — non perché il gimbal sia
         * tarato, ma perché gli si è già detto dove stava. Prestarla al pan significa dichiarare
         * tarato un asse che non si è nemmeno guardato.
         *
         * È successo davvero: verticale corretto da 1,314 a 1,235, e orizzontale lasciato a
         * 1,314 con la motivazione «si è mosso di quello che gli era stato chiesto».
         */
        tiltIsKnown: Boolean,
    ): GimbalScale? = coroutineScope {
        val rowPairs = mutableListOf<Pair<Int, Int>>()
        val columnPairs = mutableListOf<Pair<Int, Int>>()
        for (i in placements.indices) {
            for (j in i + 1 until placements.size) {
                val dPan = abs(wrapDegrees(placements[j].panDegrees - placements[i].panDegrees))
                val dTilt = abs(placements[j].tiltDegrees - placements[i].tiltDegrees)
                val sameRow = dTilt <= SCALE_ALIGNED_DEGREES &&
                    dPan >= SCALE_MIN_STEP_DEGREES && dPan <= lens.horizontalFovDegrees
                val sameColumn = dPan <= SCALE_ALIGNED_DEGREES &&
                    dTilt >= SCALE_MIN_STEP_DEGREES && dTilt <= lens.verticalFovDegrees
                if (sameRow) rowPairs += i to j
                if (sameColumn) columnPairs += i to j
            }
        }
        if (rowPairs.isEmpty() && columnPairs.isEmpty()) return@coroutineScope null

        // Un rapporto per coppia, e il peso con cui vale: quanti dettagli si sono messi
        // d'accordo. Le coppie si misurano tutte in parallelo, sono indipendenti fra loro.
        val work = columnPairs.map { it to true } + rowPairs.map { it to false }
        val measured = work.map { (pair, vertical) ->
            async(Dispatchers.Default) {
                val (i, j) = pair
                val offset = registerByFeatures(
                    moving = frames[j],
                    fixed = frames[i],
                    movingPlacement = placements[j],
                    fixedPlacement = placements[i],
                    lens = lens,
                    maxDegrees = SCALE_SEARCH_DEGREES,
                    searchFraction = SCALE_SEARCH_FRACTION,
                    cell = SCALE_CELL,
                    minInliers = SCALE_MIN_INLIERS,
                    minRatio = SCALE_MIN_RATIO,
                ) ?: return@async null
                val asked = if (vertical) {
                    placements[j].tiltDegrees - placements[i].tiltDegrees
                } else {
                    wrapDegrees(placements[j].panDegrees - placements[i].panDegrees)
                }
                if (abs(asked) < SCALE_MIN_STEP_DEGREES) return@async null
                val done = asked + (if (vertical) offset.tiltDegrees else offset.panDegrees)
                val ratio = done / asked
                if (ratio < SCALE_MIN_FACTOR || ratio > SCALE_MAX_FACTOR) return@async null
                ScaleSample(
                    vertical = vertical,
                    fromLabel = frames[i].label,
                    toLabel = frames[j].label,
                    asked = asked,
                    done = done,
                    inliers = offset.inliers,
                )
            }
        }.awaitAll().filterNotNull()

        val vertical = measured.filter { it.vertical }.map { it.ratio to it.inliers.toFloat() }
        val horizontal = measured.filter { !it.vertical }.map { it.ratio to it.inliers.toFloat() }
        if (vertical.isEmpty() && horizontal.isEmpty()) return@coroutineScope null

        // Quando fidarsi di un asse.
        //
        // Una misura sola non fa una taratura — a meno che a votarla non siano stati in tanti.
        // E due misure che dicono cose diverse non fanno una taratura neanche loro: se il
        // fattore trovato su una giunzione e quello trovato sull'altra non si somigliano, non
        // è una scala storta, è un abbinamento sbagliato, e riscalare tutto sarebbe peggio che
        // lasciare stare. Sulle nove foto le cinque giunzioni verticali stanno fra 1,31 e 1,37
        // e le due orizzontali fra 1,22 e 1,25: si somigliano, e infatti sono vere.
        fun trustworthy(values: List<Pair<Float, Float>>): Boolean {
            if (values.isEmpty()) return false
            if (values.size == 1) return values[0].second >= SCALE_STRONG_INLIERS
            val ratios = values.map { it.first }
            return ratios.max() - ratios.min() <= SCALE_MAX_DISAGREEMENT
        }

        val tilt = if (trustworthy(vertical)) weightedMedian(vertical) else null
        val pan = if (trustworthy(horizontal)) weightedMedian(horizontal) else null
        if (tilt == null && pan == null) return@coroutineScope null
        // Il prestito vale solo fra misure paragonabili: se il verticale è uno per costruzione,
        // prestarlo all'orizzontale non è una stima prudente, è un'affermazione falsa.
        val borrowed = (tilt == null || pan == null) && !tiltIsKnown
        val fallback = if (tiltIsKnown) 1f else (tilt ?: pan!!)
        GimbalScale(
            pan = pan ?: fallback,
            tilt = tilt ?: fallback,
            panPairs = horizontal.size,
            tiltPairs = vertical.size,
            borrowed = borrowed,
            samples = measured,
        )
    }

    /**
     * Le giunzioni misurate, una per riga: chiesto contro fatto.
     *
     * È il confronto che chiude la questione, ed è meglio di un fattore solo. Un fattore dice
     * *quanto* il gimbal sbaglia; la tabella dice se sbaglia **sempre allo stesso modo**. Se i
     * rapporti si somigliano tutti, l'errore è di scala e un numero lo corregge. Se ballano, il
     * movimento risponde male e moltiplicare non servirebbe a niente: bisognerebbe cambiare il
     * modello, non tararlo.
     *
     * Sono anche le foto di controllo «a tutte le angolazioni» senza doverne scattare altre: gli
     * scatti di una panoramica *sono* foto a angoli comandati noti, e ogni coppia di vicini è
     * una misura indipendente dello stesso errore.
     */
    private fun tabellaDelleGiunzioni(scale: GimbalScale): String {
        val righe = scale.samples
            .sortedWith(compareBy({ !it.vertical }, { it.fromLabel }))
            .joinToString("\n") { s ->
                "  %-10s %-9s → %-9s chiesti %+6.2f°, fatti %+6.2f° · ×%.3f · %d dettagli".format(
                    if (s.vertical) "verticale" else "orizzont.",
                    s.fromLabel,
                    s.toLabel,
                    s.asked,
                    s.done,
                    s.ratio,
                    s.inliers,
                )
            }
        val ratios = scale.samples.map { it.ratio }
        val spread = if (ratios.size >= 2) ratios.max() - ratios.min() else 0f
        val giudizio = when {
            ratios.size < 2 -> "Una misura sola: non si può dire se l'errore è costante."
            spread <= 0.10f ->
                "I rapporti stanno in %.3f l'uno dall'altro: è un errore di scala costante, e un " +
                    "numero lo corregge."
            else ->
                "I rapporti ballano di %.3f: non è solo scala storta, il movimento risponde in " +
                    "modo diverso a seconda di dove si trova."
        }
        return "Giunzioni misurate, chiesto contro fatto:\n" + righe + "\n" +
            (if (ratios.size < 2) giudizio else giudizio.format(spread))
    }

    /**
     * Quanto è largo davvero il campo visivo, misurato contro la gravità.
     *
     * È la domanda girata al contrario. Di solito si conosce la lente e si misurano gli angoli;
     * qui gli angoli li sa già la gravità — fra due scatti della stessa colonna l'inclinazione
     * vera è nota a tre centesimi di grado — e quello che non si conosce è la lente.
     *
     * Il conto è diretto. Con la focale dichiarata i dettagli abbinati dicono un angolo che, se
     * la focale fosse giusta, coinciderebbe con quello della gravità. Se invece dicono il 8% in
     * più, vuol dire che la focale vera è l'8% più lunga: l'angolo che si legge da uno
     * spostamento in pixel è, in prima approssimazione, quello spostamento diviso la focale.
     * L'approssimazione regge benissimo anche a quaranta gradi — misurata, sbaglia mezzo
     * percento — perché non si sta estrapolando, si sta correggendo.
     *
     * Serve la mediana di più coppie: una sola potrebbe aver abbinato male.
     */
    private suspend fun measureLensFov(
        frames: List<Frame>,
        placements: List<FramePlacement>,
        lens: PinholeLens,
        /**
         * Anche il pan è vero (letto dalla camera): valgono pure le coppie affiancate della
         * stessa fila, che con la sola gravità non si potevano usare.
         */
        panKnown: Boolean = false,
    ): Float? = coroutineScope {
        // Coppia, e se è affiancata (il passo noto è il pan) o in colonna (è il tilt).
        val pairs = mutableListOf<Triple<Int, Int, Boolean>>()
        for (i in placements.indices) {
            for (j in i + 1 until placements.size) {
                val dPan = abs(wrapDegrees(placements[j].panDegrees - placements[i].panDegrees))
                val dTilt = abs(placements[j].tiltDegrees - placements[i].tiltDegrees)
                if (dPan <= SCALE_ALIGNED_DEGREES && dTilt >= FOV_MIN_STEP_DEGREES &&
                    dTilt <= lens.verticalFovDegrees
                ) {
                    pairs += Triple(i, j, false)
                }
                // In orizzontale solo vicino all'orizzonte: in alto un grado di pan è meno di
                // un grado sulla foto, e la misura vorrebbe la sua trigonometria.
                if (panKnown && dTilt <= SCALE_ALIGNED_DEGREES && dPan >= FOV_MIN_STEP_DEGREES &&
                    dPan <= lens.horizontalFovDegrees &&
                    abs(placements[i].tiltDegrees) <= FOV_HORIZONTAL_MAX_LATITUDE
                ) {
                    pairs += Triple(i, j, true)
                }
            }
        }
        if (pairs.isEmpty()) return@coroutineScope null

        val focals = pairs.map { (i, j, sideBySide) ->
            async(Dispatchers.Default) {
                val offset = registerByFeatures(
                    moving = frames[j],
                    fixed = frames[i],
                    movingPlacement = placements[j],
                    fixedPlacement = placements[i],
                    lens = lens,
                    maxDegrees = SCALE_SEARCH_DEGREES,
                    searchFraction = SCALE_SEARCH_FRACTION,
                    cell = SCALE_CELL,
                    minInliers = SCALE_MIN_INLIERS,
                    minRatio = SCALE_MIN_RATIO,
                ) ?: return@async null
                val truth = if (sideBySide) {
                    wrapDegrees(placements[j].panDegrees - placements[i].panDegrees)
                } else {
                    placements[j].tiltDegrees - placements[i].tiltDegrees
                }
                if (abs(truth) < FOV_MIN_STEP_DEGREES) return@async null
                val seen = truth + if (sideBySide) offset.panDegrees else offset.tiltDegrees
                val factor = seen / truth
                if (factor < FOV_MIN_FACTOR || factor > FOV_MAX_FACTOR) return@async null
                lens.focalPixels * factor
            }
        }.awaitAll().filterNotNull().sorted()

        if (focals.size < FOV_MIN_PAIRS) return@coroutineScope null
        val focal = focals[focals.size / 2]
        if (focal <= 1f) return@coroutineScope null
        2f * atan((lens.imageWidth / 2f) / focal).toDegrees()
    }

    /**
     * Di quanto il gimbal si muove davvero in verticale, dai soli angoli misurati.
     *
     * È la pendenza della retta fra angolo chiesto e angolo fatto, ai minimi quadrati. Con
     * l'inclinazione vera in mano questa misura non ha più niente di ottico: non passa dalla
     * lente, non passa dai dettagli abbinati, non passa da niente che si possa sbagliare. È la
     * taratura del gimbal letta dalla gravità.
     */
    private fun tiltSlope(commanded: List<Float>, measured: List<Float>): Float? {
        if (commanded.size < 2) return null
        val n = commanded.size
        val meanX = commanded.sum() / n
        val meanY = measured.sum() / n
        var top = 0.0
        var bottom = 0.0
        for (i in 0 until n) {
            val dx = (commanded[i] - meanX).toDouble()
            top += dx * (measured[i] - meanY)
            bottom += dx * dx
        }
        if (bottom < 1.0) return null
        val slope = (top / bottom).toFloat()
        return slope.takeIf { it > SCALE_MIN_FACTOR && it < SCALE_MAX_FACTOR }
    }

    /** La mediana pesata: il valore che divide a metà non il numero di voci ma il loro peso. */
    private fun weightedMedian(values: List<Pair<Float, Float>>): Float? {
        if (values.isEmpty()) return null
        val sorted = values.sortedBy { it.first }
        val total = sorted.sumOf { it.second.toDouble() }
        if (total <= 0.0) return sorted[sorted.size / 2].first
        var running = 0.0
        for ((value, weight) in sorted) {
            running += weight
            if (running >= total / 2.0) return value
        }
        return sorted.last().first
    }

    /**
     * Lo spostamento che fa combaciare [moving] con [fixed], dalla nebbia al dettaglio.
     *
     * I punti campione nascono su una griglia del fotogramma fermo e diventano direzioni nel
     * mondo; a ogni livello della piramide si cerca, in una finestra attorno al risultato del
     * livello prima, lo spostamento che massimizza la correlazione fra i due fotogrammi su quei
     * punti. Al livello più sfocato la finestra è larga sedici gradi; all'ultimo, un decimo.
     */
    private suspend fun registerPair(
        moving: Frame,
        fixed: Frame,
        movingPlacement: FramePlacement,
        fixedPlacement: FramePlacement,
        lens: PinholeLens,
        wideSearch: Boolean,
        /** L'inclinazione è quella vera, letta dalla gravità: in verticale non c'è da cercare. */
        attitudeKnown: Boolean,
        /** Il pan l'ha letto la camera: in orizzontale resta solo l'ottica da trovare. */
        panKnown: Boolean = false,
        /** Quanto si cerca in orizzontale quando il pan o l'inclinazione sono noti. */
        panWindow: Float,
    ): Offset? = coroutineScope {
        // Con la ricerca larga il vero combaciamento può stare ovunque: si tengono tutti i
        // punti del fermo, e sarà ogni candidato a dire quali cadono nel mobile. Con gli
        // angoli misurati, invece, la previsione è affidabile e filtra da subito.
        val directions = ArrayList<FloatArray>()
        var y = REG_SAMPLE_STEP / 2
        while (y < fixed.height) {
            var x = REG_SAMPLE_STEP / 2
            while (x < fixed.width) {
                val world = frameToWorld(x.toFloat(), y.toFloat(), fixedPlacement, lens)
                val keep = wideSearch ||
                    projectToFrame(world[0], world[1], movingPlacement, lens).inside
                if (keep) {
                    // Seno e coseno di latitudine e longitudine, tabulati qui una volta sola:
                    // le direzioni non cambiano più, mentre i candidati che le interrogano
                    // sono migliaia. Calcolarli lì dentro voleva dire rifare lo stesso conto
                    // centinaia di milioni di volte.
                    val latRad = world[1].toRadians()
                    val lonRad = world[0].toRadians()
                    directions += floatArrayOf(
                        world[0], world[1], x.toFloat(), y.toFloat(),
                        sin(latRad), cos(latRad), sin(lonRad), cos(lonRad),
                    )
                }
                x += REG_SAMPLE_STEP
            }
            y += REG_SAMPLE_STEP
        }
        if (directions.size < REG_MIN_SAMPLES) return@coroutineScope null

        // La finestra della prima passata: la deriva di un gimbal calibrato, oppure — a mano
        // libera — quasi tutto il campo visivo, perché il passo vero nessuno lo sa.
        // Con gli angoli del gimbal la finestra è quella che il gimbal può sbagliare, e
        // basta. Era il doppio, con un tetto di dieci gradi, e quei gradi in più non erano
        // margine di sicurezza: erano lo spazio in cui il massimo poteva scappare. Foto 6 ne
        // ha approfittato per chiedere sei gradi di pan — quattrocentoventisette pixel — con
        // il sessantacinque per cento di concordanza, mentre tutte le altre stavano a sei
        // centesimi di grado. Un fotogramma spostato di mezza foto, e nessun controllo
        // statistico l'ha fermato perché era il primo dopo il riferimento e non aveva ancora
        // nessuno con cui essere confrontato.
        //
        // Non serviva un altro controllo: serviva non offrire quella possibilità. A mano
        // libera invece la finestra resta larga, perché lì il passo fra le foto non lo sa
        // nessuno e una risposta grossa può essere giusta.
        // La finestra si apre dove non sappiamo e si chiude dove sappiamo.
        //
        // Finché i due angoli erano entrambi ipotesi, quattro gradi per parte erano il
        // compromesso. Con l'inclinazione presa dalla gravità i due assi non sono più alla pari:
        // in verticale la posa è quella vera a tre centesimi di grado, e lasciare quattro gradi
        // di libertà lì serve solo a farci entrare un errore. In orizzontale invece resta tutto
        // da scoprire — il pan la gravità non lo può dare — e quattro gradi possono non bastare:
        // su una fila a cinquanta gradi di passo, una taratura sbagliata del dieci per cento fa
        // cinque gradi, e la ricerca andrebbe a sbattere contro il muro della finestra invece
        // di trovare la risposta.
        val tiltFromGravity = !wideSearch && attitudeKnown
        // Con il pan letto dalla camera la finestra orizzontale non deve più contenere l'errore
        // di una taratura: resta l'ottica — un campo visivo sbagliato di qualche percento — e la
        // parallasse. Tre gradi bastano e tengono fuori gli agganci falsi.
        val panFromCamera = !wideSearch && panKnown
        val coarsePan = when {
            wideSearch -> min(60f, lens.horizontalFovDegrees * 0.75f)
            tiltFromGravity || panFromCamera -> panWindow
            else -> MAX_SEARCH_DEGREES
        }
        val coarseTilt = when {
            wideSearch -> 20f
            tiltFromGravity -> TILT_SEARCH_WHEN_KNOWN
            panFromCamera -> SEARCH_WHEN_MEASURED_DEGREES
            else -> MAX_SEARCH_DEGREES
        }
        val maxPan = if (wideSearch) coarsePan + 2f else coarsePan + 1f
        val maxTilt = if (wideSearch) coarseTilt + 2f else coarseTilt + 1f
        val schedule = listOf(
            floatArrayOf(3f, coarsePan, coarseTilt, if (wideSearch) 1.2f else 0.8f),
            floatArrayOf(2f, 1.2f, 1.2f, 0.3f),
            floatArrayOf(1f, 0.4f, 0.4f, 0.12f),
            floatArrayOf(0f, 0.12f, 0.12f, 0.05f),
        )

        // Con gli angoli veri i campioni sono già solo quelli della sovrapposizione prevista:
        // la risposta giusta li conserva quasi tutti, e chi li perde per strada va penalizzato.
        val expectedSamples = if (wideSearch) 0 else directions.size

        var dPan = 0f
        var dTilt = 0f
        var confidence = -1f
        schedule.forEach { spec ->
            val levelIndex = spec[0].toInt()
            val rangePan = spec[1]
            val rangeTilt = spec[2]
            val step = spec[3]
            val fixedLevel = fixed.grayLevels[min(levelIndex, fixed.grayLevels.size - 1)]
            val movingLevel = moving.grayLevels[min(levelIndex, moving.grayLevels.size - 1)]
            val fixedScale = fixedLevel.width.toFloat() / fixed.width
            val movingScale = movingLevel.width.toFloat() / moving.width

            // I valori del fermo a questo livello, una volta sola.
            val fixedValues = FloatArray(directions.size)
            for (i in directions.indices) {
                fixedValues[i] = bilinear(
                    fixedLevel,
                    directions[i][2] * fixedScale,
                    directions[i][3] * fixedScale,
                )
            }

            // La griglia dei candidati si spartisce fra i core.
            //
            // È la parte più cara dell'allineamento e girava tutta su un filo solo: al livello
            // grosso della ricerca larga sono un centinaio di posizioni di pan per una trentina
            // di tilt, e ognuna rifà la correlazione su migliaia di punti campione. Ogni
            // candidato però è indipendente da tutti gli altri — [sampledNcc] non scrive
            // niente di condiviso — quindi ognuno può stare su un core suo, e alla fine vince
            // il migliore fra i migliori di ciascuno.
            val offsets = ArrayList<Float>()
            var cp = -rangePan
            while (cp <= rangePan + 1e-3f) {
                offsets += cp
                cp += step
            }
            val workers = min(Runtime.getRuntime().availableProcessors(), MAX_STITCH_WORKERS)

            fun bestWithin(chunk: List<Float>): FloatArray {
                var bestPan = dPan
                var bestTilt = dTilt
                var bestNcc = -2f
                for (panOffset in chunk) {
                    var ct = -rangeTilt
                    while (ct <= rangeTilt + 1e-3f) {
                        val candPan = (dPan + panOffset).coerceIn(-maxPan, maxPan)
                        val candTilt = (dTilt + ct).coerceIn(-maxTilt, maxTilt)
                        val candidate = movingPlacement.copy(
                            panCorrectionDegrees = candPan,
                            tiltCorrectionDegrees = candTilt,
                        )
                        val ncc = sampledNcc(
                            directions, fixedValues, movingLevel, movingScale, candidate, lens,
                            expectedSamples = expectedSamples,
                        )
                        if (ncc > bestNcc) {
                            bestNcc = ncc
                            bestPan = candPan
                            bestTilt = candTilt
                        }
                        ct += step
                    }
                }
                return floatArrayOf(bestPan, bestTilt, bestNcc)
            }

            val best = if (workers <= 1 || offsets.size < 4) {
                bestWithin(offsets)
            } else {
                offsets.chunked((offsets.size + workers - 1) / workers)
                    .map { chunk -> async(Dispatchers.Default) { bestWithin(chunk) } }
                    .awaitAll()
                    .maxByOrNull { it[2] }!!
            }
            dPan = best[0]
            dTilt = best[1]
            confidence = best[2]
        }
        if (confidence < REG_MIN_NCC) return@coroutineScope null

        // Un ottimo che sta sul bordo della finestra non è una misura: è il bordo.
        //
        // Quando gli angoli li ha dati il gimbal, sappiamo già dove guardava la camera a meno
        // di un grado o due. Se l'unica risposta che la correlazione sa dare è «spostati di
        // nove gradi e mezzo», con la finestra che finisce a dieci, quella risposta non l'ha
        // trovata: ci è finita contro. Meglio nessuna correzione — cioè gli angoli meccanici,
        // che sono un dato — di una correzione inventata dal bordo di una ricerca.
        //
        // Nella ricerca larga il ragionamento non vale: lì la finestra è larga apposta perché
        // il passo fra le foto non lo sa nessuno, e una risposta grossa può essere giusta.
        if (!wideSearch &&
            (abs(dPan) >= maxPan * REG_WALL_FRACTION || abs(dTilt) >= maxTilt * REG_WALL_FRACTION)
        ) {
            return@coroutineScope null
        }

        // E la prova deve essere forte quanto è grossa la pretesa.
        //
        // Gli angoli del gimbal non sono un'ipotesi da battere a pari merito: sono una misura
        // meccanica, buona a un grado. Per scostarsene di mezzo grado basta poco; per
        // scostarsene di quattro serve una correlazione che non lasci dubbi. Una correzione di
        // quasi cinque gradi accettata al trentuno per cento di concordanza — cioè appena
        // sopra il minimo — non è un allineamento, è una scommessa fatta con i soldi di chi
        // guarda la panoramica.
        if (!wideSearch) {
            val claim = (max(abs(dPan), abs(dTilt)) / MAX_SEARCH_DEGREES).coerceIn(0f, 1f)
            val needed = REG_MIN_NCC + (REG_STRONG_NCC - REG_MIN_NCC) * claim
            if (confidence < needed) return@coroutineScope null
        }
        Offset(dPan, dTilt, confidence.coerceIn(0f, 1f))
    }

    /**
     * La correlazione normalizzata fra i due fotogrammi sui punti campione, con il mobile
     * spostato della correzione candidata. Normalizzata su media e varianza di *questo*
     * sottoinsieme: due esposizioni diverse danno lo stesso punteggio.
     */
    private fun sampledNcc(
        directions: List<FloatArray>,
        fixedValues: FloatArray,
        movingLevel: GrayLevel,
        movingScale: Float,
        candidate: FramePlacement,
        lens: PinholeLens,
        /**
         * Quanti campioni conserverebbe la risposta giusta. Zero significa «non pesare», ed
         * è il caso della ricerca larga, dove i campioni sono tutto il fotogramma fermo e la
         * sovrapposizione vera è per definizione una frazione ignota.
         */
        expectedSamples: Int,
    ): Float {
        var n = 0
        var sumF = 0f
        var sumM = 0f
        var sumFF = 0f
        var sumMM = 0f
        var sumFM = 0f
        // Un proiettore per candidato: le costanti del piazzamento si calcolano una volta
        // qui invece che a ogni direzione, e il risultato si posa nei suoi campi senza
        // allocare niente.
        val projector = FrameProjector(candidate, lens)
        for (i in directions.indices) {
            val direction = directions[i]
            projector.projectDirection(direction[4], direction[5], direction[6], direction[7])
            if (!projector.inside) continue
            val m = bilinear(movingLevel, projector.x * movingScale, projector.y * movingScale)
            val f = fixedValues[i]
            n++
            sumF += f
            sumM += m
            sumFF += f * f
            sumMM += m * m
            sumFM += f * m
        }
        if (n < REG_MIN_SAMPLES / 2) return -2f
        val varF = n * sumFF - sumF * sumF
        val varM = n * sumMM - sumM * sumM
        if (varF < 1f || varM < 1f) return -2f
        val ncc = (n * sumFM - sumF * sumM) / sqrt(varF * varM)
        if (expectedSamples <= 0) return ncc

        // Il punteggio si pesa con quanta sovrapposizione resta, e questo era il difetto.
        //
        // Ogni candidato veniva giudicato **su un insieme diverso di campioni**: spostando il
        // fotogramma mobile una parte dei punti esce dall'inquadratura e non vota più. Chi si
        // spostava tanto finiva per essere valutato su poche centinaia di punti invece che su
        // migliaia — e una correlazione su pochi punti è per pura statistica più alta e più
        // ballerina di una su tanti. Il massimo si spostava così verso il bordo della finestra
        // di ricerca, dove i campioni sono meno: si trovavano nove gradi e mezzo di correzione
        // su un gimbal che sa dove stava guardando a meno di un grado.
        //
        // Moltiplicare per la frazione di campioni conservati rimette i candidati sullo stesso
        // piano: perdere un quarto dei punti costa un quarto del punteggio, e la risposta
        // giusta — che li conserva quasi tutti — torna a vincere.
        // La copertura fa da **finestra**, non da penalità.
        //
        // Chi perde troppi campioni non viene considerato affatto: non sta più misurando lo
        // stesso pezzo di mondo. Ma fra quelli ammessi il punteggio resta la correlazione
        // nuda, perché moltiplicarla anche per la copertura la abbassava sotto il minimo e il
        // risultato era che non passava più niente — «concordanza 0%» su tutte le foto, cioè
        // la ricerca grossolana che non contribuiva più. Due difese sullo stesso numero sono
        // una di troppo: la finestra decide *dove* cercare, la soglia decide *se* fidarsi.
        val coverage = n.toFloat() / expectedSamples
        if (coverage < REG_MIN_COVERAGE) return -2f
        return ncc
    }

    /** Direzioni campione nella sovrapposizione fra due fotogrammi, per il pareggio di esposizione. */
    private fun overlapSamples(
        a: FramePlacement,
        b: FramePlacement,
        lens: PinholeLens,
    ): List<FloatArray> {
        val samples = mutableListOf<FloatArray>()
        var y = REG_SAMPLE_STEP
        while (y < lens.imageHeight) {
            var x = REG_SAMPLE_STEP
            while (x < lens.imageWidth) {
                val world = frameToWorld(x.toFloat(), y.toFloat(), a, lens)
                if (projectToFrame(world[0], world[1], b, lens).inside) {
                    samples += floatArrayOf(world[0], world[1])
                }
                x += REG_SAMPLE_STEP * 2
            }
            y += REG_SAMPLE_STEP * 2
        }
        return samples
    }

    private fun bilinear(level: GrayLevel, x: Float, y: Float): Float {
        val cx = x.coerceIn(0f, level.width - 1.001f)
        val cy = y.coerceIn(0f, level.height - 1.001f)
        val x0 = cx.toInt()
        val y0 = cy.toInt()
        val tx = cx - x0
        val ty = cy - y0
        val base = y0 * level.width + x0
        val top = level.data.luminance(base) * (1f - tx) + level.data.luminance(base + 1) * tx
        val bottom = level.data.luminance(base + level.width) * (1f - tx) +
            level.data.luminance(base + level.width + 1) * tx
        return top * (1f - ty) + bottom * ty
    }

    /**
     * Dipinge la tela con la fusione multibanda: la cucitura di Autopano, non una dissolvenza.
     *
     * Un fotogramma alla volta, in ordine di scatto: il nuovo viene cucito su quello che c'è
     * già. La maschera dice chi possiede ogni pixel — il fotogramma che lì è più «a casa sua»,
     * cioè più lontano dal proprio bordo — ed è netta come un taglio. Poi la fusione la
     * ammorbidisce banda per banda ([MultibandBlender]): il dettaglio fino cambia mano in un
     * pixel, così un oggetto mosso fra due scatti viene tagliato e non stampato due volte; i
     * toni larghi cambiano mano in decine di pixel, così una differenza di esposizione si
     * spalma dove l'occhio non la vede. È la coppia che una striscia sola, larga o stretta che
     * sia, non può dare.
     *
     * Il lavoro pesante avviene solo nel rettangolo del fotogramma nuovo, non su tutta la
     * tela: la memoria resta quella di un ritaglio.
     */
    /**
     * Il contesto grafico e il filo che ne è proprietario: le due cose vanno sempre insieme.
     *
     * Un contesto OpenGL è legato al filo che lo rende corrente, e una corutina di filo ne
     * cambia a ogni sospensione. L'unico modo sicuro è un filo solo, suo, per tutta l'unione:
     * si accende con la tela e si spegne con lei.
     */
    private class GpuSession(
        val renderer: GpuStitchRenderer,
        val dispatcher: ExecutorCoroutineDispatcher,
    )

    /**
     * Accende la scheda grafica, se qualcuna delle manopole GPU è alzata.
     *
     * Non accenderla non è mai un errore: il percorso CPU resta quello completo e testato, e
     * questo metodo restituisce null tutte le volte che qualcosa non torna — driver assente,
     * contesto rifiutato, shader che non compila. Il log dice cosa è successo.
     */
    private suspend fun openGpu(): GpuSession? {
        // Il contatore che legge il misuratore, azzerato **prima** di decidere se la scheda si
        // usa: se non la si usa, il misuratore deve dire «non lo so», non il numero rimasto
        // in canna dalla cucitura di prima.
        GpuLoad.reset()
        if (!tuning.gpuRecognise && !tuning.gpuPaint) return null
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "cucitura-gpu")
        }
        val dispatcher = executor.asCoroutineDispatcher()
        val renderer = withContext(dispatcher) { GpuStitchRenderer.create() }
        if (renderer == null) {
            dispatcher.close()
            gpuOff = true
            gpuNotes += "GPU: contesto grafico non disponibile — tutto sulla CPU"
            return null
        }
        gpuNotes += "GPU: ${renderer.hardware} · texture fino a ${renderer.maxTextureSize} px · " +
            listOfNotNull(
                "ricognizione".takeIf { tuning.gpuRecognise },
                "pittura".takeIf { tuning.gpuPaint },
                "fusione".takeIf { tuning.gpuPaint && tuning.gpuBlend },
            ).joinToString(" e ")
        return GpuSession(renderer, dispatcher)
    }

    private suspend fun closeGpu(gpu: GpuSession?) {
        if (gpu == null) return
        // I due numeri della scheda si prendono **prima** di chiuderla: dopo non c'è più
        // nessuno a cui chiederli.
        gpuBusyMillis = gpu.renderer.busyNanos / 1_000_000L
        gpuReadMillis = gpu.renderer.readNanos / 1_000_000L
        gpuTimerReady = gpu.renderer.timerReady
        withContext(NonCancellable + gpu.dispatcher) { gpu.renderer.release() }
        gpu.dispatcher.close()
    }

    /** Spegne la scheda per il resto dell'unione, e dice perché. */
    private fun gpuGiveUp(reason: String) {
        if (gpuOff) return
        gpuOff = true
        gpuNotes += "GPU spenta: $reason — da qui in avanti dipinge la CPU"
    }

    /**
     * I numeri del fotogramma nel formato che vuole lo shader.
     *
     * Sono gli stessi che [FrameProjector] si calcola nel costruttore: se le due liste
     * divergono, [gpuVerify] se ne accorge prima che un pixel finisca sulla tela.
     */
    private fun gpuUniforms(
        frame: Frame,
        placement: FramePlacement,
        correction: FrameCorrection,
        lens: PinholeLens,
        canvas: PanoramaCanvas,
        warp: LocalWarp?,
        source: Bitmap?,
    ): GpuFrameUniforms {
        val tilt = placement.effectiveTilt.toRadians()
        val roll = placement.rollDegrees.toRadians()
        return GpuFrameUniforms(
            sourceWidth = source?.width ?: frame.width,
            sourceHeight = source?.height ?: frame.height,
            toSourceX = if (source == null) 1f else frame.fullScaleX,
            toSourceY = if (source == null) 1f else frame.fullScaleY,
            workingWidth = frame.width,
            workingHeight = frame.height,
            focalPixels = lens.focalPixels,
            focalScale = placement.focalScale,
            barrel = lens.barrel,
            panDegrees = placement.effectivePan,
            cosTilt = cos(tilt),
            sinTilt = sin(tilt),
            cosRoll = cos(roll),
            sinRoll = sin(roll),
            startLongitude = canvas.startLongitudeDegrees,
            pixelsPerDegree = canvas.pixelsPerDegree,
            radius = canvas.verticalRadius,
            topY = canvas.topPixel,
            projection = canvas.projection.ordinal,
            gain = correction.gain,
            vignetteA = correction.vignetteA,
            vignetteB = correction.vignetteB,
            warpNodesX = LocalWarp.NODES_X,
            warpNodesY = LocalWarp.NODES_Y,
            warp = warp?.interleaved() ?: FloatArray(0),
        )
    }

    /**
     * L'autocontrollo: la scheda e la CPU devono dire la stessa cosa, o la scheda si spegne.
     *
     * È la rete di sicurezza, ed è quello che rende questa strada accettabile. Uno shader
     * sbagliato non è come un ciclo Kotlin sbagliato: non lancia niente, non si ferma, disegna
     * semplicemente una panoramica storta — e chi la guarda su un telefono, in vacanza, non ha
     * nessun modo di distinguerla da un problema di allineamento.
     *
     * Quindi prima di dipingere anche un solo pixel si disegna un riquadro di prova nel centro
     * del fotogramma, e lo stesso riquadro si calcola con [FrameProjector], [featherWeight] e
     * `factorAt` — le funzioni vere. Se i due non coincidono, la GPU si spegne e il log porta i
     * numeri, che è esattamente quello che serve per correggere lo shader.
     *
     * Le due strade non possono coincidere *esattamente*: l'interpolazione bilineare
     * dell'hardware lavora in virgola fissa con una manciata di bit di sotto-pixel, e su un
     * bordo netto un paio di livelli di differenza sono fisiologici. Quello che non è
     * fisiologico è una geometria diversa, e quella si vede subito: un pixel preso nel posto
     * sbagliato non differisce di due livelli, differisce di decine.
     */
    private suspend fun gpuVerify(
        gpu: GpuSession,
        uniforms: GpuFrameUniforms,
        frame: Frame,
        placement: FramePlacement,
        correction: FrameCorrection,
        lens: PinholeLens,
        canvas: PanoramaCanvas,
        warp: LocalWarp?,
        full: Bitmap?,
        withColour: Boolean,
        centreColumn: Int,
        centreRow: Int,
    ): String? {
        val side = GPU_CHECK_SIDE
        if (canvas.height < side) return null
        val col0 = centreColumn - side / 2
        val row0 = (centreRow - side / 2).coerceIn(0, canvas.height - side)
        val tile = IntArray(side * side)
        val drawn = withContext(gpu.dispatcher) {
            gpu.renderer.renderTile(
                uniforms, col0, row0, side, side, weightOnly = !withColour, into = tile,
            )
        }
        if (!drawn) return "il riquadro di prova non si è disegnato"

        val projector = FrameProjector(placement, lens, warp)
        val source = full?.let { SourceBlock(it) }
        var weightSamples = 0
        var weightSum = 0.0
        var weightWorst = 0
        var colourSamples = 0
        var colourSum = 0.0
        var colourWorst = 0
        var r = 0
        while (r < side) {
            projector.row(canvas.latitudeAt(row0 + r))
            var c = 0
            while (c < side) {
                val column = ((col0 + c) % canvas.width + canvas.width) % canvas.width
                val delta = (canvas.longitudeAt(column) - placement.effectivePan).toRadians()
                projector.project(sin(delta), cos(delta))
                val packed = tile[r * side + c]
                val gpuWeight = packed ushr 24
                val cpuWeight = if (!projector.inside) {
                    0
                } else {
                    val w = featherWeight(projector.x, projector.y, frame.width, frame.height)
                    if (w <= 0f) 0 else (w * 255f).roundToInt().coerceIn(1, 255)
                }
                weightSamples++
                val weightDelta = abs(cpuWeight - gpuWeight)
                weightSum += weightDelta.toDouble()
                weightWorst = max(weightWorst, weightDelta)
                if (withColour && cpuWeight != 0 && gpuWeight != 0) {
                    val colour = sampleColor(frame, source, projector.x, projector.y)
                    val factor = correction.factorAt(projector.x, projector.y)
                    val cr = (factor * ((colour shr 16) and 0xFF)).roundToInt().coerceIn(0, 255)
                    val cg = (factor * ((colour shr 8) and 0xFF)).roundToInt().coerceIn(0, 255)
                    val cb = (factor * (colour and 0xFF)).roundToInt().coerceIn(0, 255)
                    val gap = abs(cr - ((packed shr 16) and 0xFF)) +
                        abs(cg - ((packed shr 8) and 0xFF)) +
                        abs(cb - (packed and 0xFF))
                    colourSamples++
                    colourSum += gap / 3.0
                    colourWorst = max(colourWorst, gap / 3)
                }
                c += GPU_CHECK_STEP
            }
            r += GPU_CHECK_STEP
        }

        val weightGap = if (weightSamples == 0) 0.0 else weightSum / weightSamples
        val colourGap = if (colourSamples == 0) 0.0 else colourSum / colourSamples
        gpuNotes += "Autocontrollo ${frame.label}: peso Δ%.1f (max %d) · colore Δ%.1f (max %d) su %d/%d campioni"
            .format(weightGap, weightWorst, colourGap, colourWorst, colourSamples, weightSamples)
        if (weightGap > GPU_MAX_WEIGHT_GAP) {
            return "i pesi non coincidono (Δ%.1f, il limite è %.0f)".format(weightGap, GPU_MAX_WEIGHT_GAP)
        }
        if (withColour && colourSamples >= GPU_CHECK_MIN_COLOUR && colourGap > GPU_MAX_COLOUR_GAP) {
            return "i colori non coincidono (Δ%.1f, il limite è %.0f)".format(colourGap, GPU_MAX_COLOUR_GAP)
        }
        return null
    }

    /**
     * Disegna la finestra di un fotogramma a fasce, e consegna ogni fascia a chi la riporta.
     *
     * A fasce per due motivi. Il primo è il limite delle texture: una tela da diciassettemila
     * pixel non ci sta, e la scheda dichiara quanto è il suo massimo. Il secondo è la memoria:
     * la fascia va riletta in un vettore, e un vettore grande quanto la finestra intera —
     * cinquanta milioni di pixel — sarebbe duecento megabyte accanto alla tela.
     *
     * Il vettore della fascia si riusa per tutte: si alloca una volta sola.
     */
    private suspend fun gpuBands(
        gpu: GpuSession,
        uniforms: GpuFrameUniforms,
        c0: Int,
        row0: Int,
        bw: Int,
        bh: Int,
        weightOnly: Boolean,
        onBand: suspend (band: IntArray, bandRow: Int, rows: Int) -> Boolean,
    ): Boolean {
        val tileWidth = min(bw, gpu.renderer.maxTextureSize)
        val bandHeight = (GPU_BAND_PIXELS / tileWidth)
            .coerceIn(1, min(bh, gpu.renderer.maxTextureSize))

        // Due fasce, non una: mentre la scheda disegna la prossima, i core riportano quella
        // di prima.
        //
        // Erano due lavori che si aspettavano a vicenda. La scheda disegnava — e gli otto core
        // stavano a guardare; poi i core copiavano — e la scheda stava a guardare. Nel log si
        // leggeva chiaro: «disegno 2,2 s · riporto 1,8 s», quattro secondi per fare due cose
        // che non si toccano. Sovrapposte, il tempo è il maggiore dei due invece della somma.
        //
        // Il prezzo è un secondo vettore di fascia — otto megabyte di heap, riusati per tutte
        // le fasce del fotogramma — e la regola che tiene tutto in piedi: prima di disegnare
        // sopra un vettore si aspetta che il suo riporto sia finito. Uno solo per volta, mai
        // due riporti insieme sulla stessa tela.
        val buffers = arrayOf(IntArray(bw * bandHeight), IntArray(bw * bandHeight))
        var slot = 0
        return coroutineScope {
            var carried: kotlinx.coroutines.Deferred<Boolean>? = null
            var by = 0
            while (by < bh) {
                currentCoroutineContext().ensureActive()
                val rows = min(bandHeight, bh - by)
                val band = buffers[slot]
                val startedAt = System.currentTimeMillis()
                val drawn = withContext(gpu.dispatcher) {
                    var good = true
                    var bx = 0
                    while (bx < bw && good) {
                        val width = min(tileWidth, bw - bx)
                        good = gpu.renderer.renderTile(
                            uniforms, c0 + bx, row0 + by, width, rows,
                            weightOnly = weightOnly, into = band, intoOffset = bx, intoStride = bw,
                        )
                        bx += width
                    }
                    good
                }
                gpuDrawMillis += System.currentTimeMillis() - startedAt
                // Il riporto di prima deve aver finito: con l'altro vettore, sì, ma anche con
                // la tela, che è una sola e non si scrive in due.
                val previous = carried?.await() ?: true
                if (!drawn || !previous) return@coroutineScope false
                val here = by
                carried = async(Dispatchers.Default) { onBand(band, here, rows) }
                slot = 1 - slot
                by += rows
            }
            carried?.await() ?: true
        }
    }

    private suspend fun compose(
        frames: List<Frame>,
        placements: List<FramePlacement>,
        lens: PinholeLens,
        canvas: PanoramaCanvas,
        aligned: BooleanArray,
        fullResSampling: Boolean,
        photometric: List<FloatArray>,
        warps: List<LocalWarp?>,
        detail: MutableList<String>,
    ): Bitmap {
        val output = Bitmap.createBitmap(canvas.width, canvas.height, Bitmap.Config.ARGB_8888)
        // Nero, non trasparente: un JPEG non ha trasparenza e diventerebbe bianco.
        output.eraseColor(0xFF000000.toInt())

        // La fotometria vera: guadagni per foto e vignettatura dell'obiettivo, stimati
        // insieme dai punti di controllo. Il ripiego è la vecchia catena delle mediane.
        val fit = if (tuning.photometric) fitPhotometric(photometric, frames.size) else null
        val gains = fit?.gains ?: exposureGains(frames, placements, lens, canvas, aligned)
        detail += if (fit != null) {
            "Fotometria: guadagni " + gains.joinToString(" · ") { "%.2f".format(it) } +
                " · vignettatura a=%.3f b=%.3f (%d campioni)".format(fit.vignetteA, fit.vignetteB, photometric.size)
        } else {
            "Fotometria di ripiego (catena delle mediane): guadagni " +
                gains.mapIndexed { i, g -> "%.2f%s".format(g, if (!aligned[i]) "≈" else "") }
                    .joinToString(" · ")
        }
        val corrections = frames.mapIndexed { i, frame ->
            FrameCorrection(gains[i], fit?.vignetteA ?: 0f, fit?.vignetteB ?: 0f, frame.width, frame.height)
        }

        // Chi possiede ogni pixel della tela, quantificato: il peso della sfumatura del
        // fotogramma che l'ha dipinto. Serve a decidere le maschere dei fotogrammi
        // successivi. A mezza risoluzione: la decisione di possesso non ha bisogno del
        // pixel esatto, e su una tela grande questa mappa era il vettore più pesante.
        val ownerWidth = (canvas.width + OWNER_SCALE - 1) / OWNER_SCALE
        val ownerHeight = (canvas.height + OWNER_SCALE - 1) / OWNER_SCALE
        val ownerWeight = ByteArray(ownerWidth * ownerHeight)

        // La scheda grafica, se qualcuna delle sue manopole è alzata: un contesto per tutta
        // la tela, sul suo filo, e spento in ogni caso quando si esce di qui.
        val gpu = openGpu()
        // Quanto resta libero al telefono dopo aver messo giù la tela: è il conto che dice
        // se ci si può permettere di tenere aperto un originale in più.
        val spare = memory.spareBytes(canvas.width.toLong() * canvas.height * 4L)
        try {
            // Dal centro verso fuori, non in ordine di scatto: il fotogramma che vede meglio
            // il centro della tela se lo prende per intero, e gli altri gli si accostano
            // attorno. Prima il centro era il quinto ad arrivare e si faceva ricoprire i bordi
            // dai quattro che venivano dopo.
            val order = radialOrder(placements)
            coroutineScope {
                order.forEachIndexed { step, index ->
                    val frame = frames[index]
                    currentCoroutineContext().ensureActive()

                    // Il prossimo originale si apre adesso, mentre questo si dipinge. Aprire un
                    // JPEG da 37 Mpx è mezzo secondo di un core solo — il decoder di Android non
                    // si spartisce — ma due file diversi si aprono in parallelo, e mentre si
                    // dipinge (due secondi e mezzo) quel core non serve a nessun altro.
                    if (fullResSampling && spare > 0) {
                        order.getOrNull(step + 1)?.let { nextIndex ->
                            val next = frames[nextIndex]
                            val cost = next.fullResolutionEstimate()
                            if (cost > 0 && cost * PREFETCH_HEADROOM < spare) {
                                next.prefetchFullResolution(this@coroutineScope)
                                prefetchedFrames++
                            }
                        }
                    }
                    onProgress(
                        0.35f + 0.6f * step / frames.size,
                        "Cucio ${frame.label} (${step + 1}/${frames.size})",
                    )
                    val startedAt = System.currentTimeMillis()
                    pasteFrame(
                        output, ownerWeight, frame, placements[index], corrections[index], lens, canvas,
                        fullResSampling, warps.getOrNull(index), gpu, detail,
                        progressBase = 0.35f + 0.6f * step / frames.size,
                        progressSpan = 0.6f / frames.size,
                        progressLabel = "${frame.label} (${step + 1}/${frames.size})",
                    )
                    val last = detail.removeLastOrNull()
                    if (last != null) detail += "$last · ${(System.currentTimeMillis() - startedAt) / 1000f} s"
                    // Un fotogramma alla volta anche in memoria: cucito, i suoi vettori, il suo
                    // originale a piena risoluzione **e la sua copia di lavoro** si liberano.
                    //
                    // La copia di lavoro se ne andava solo dopo il ritaglio, cioè nel momento
                    // peggiore: nove copie da trenta megabyte tenute in vita mentre in memoria
                    // c'erano già la tela e la sua copia ritagliata. Da qui in avanti nessuno la
                    // guarda più, e trecento megabyte in meno sul picco sono trecento megabyte.
                    frame.releaseWorkingData()
                    frame.closeFullResolution()
                    frame.bitmap.recycle()
                }
            }
        } finally {
            closeGpu(gpu)
            detail += gpuNotes
        }
        return output
    }

    /**
     * Cuce un fotogramma sulla tela, fondendo in multibanda dentro il suo rettangolo.
     *
     * Le zone dove solo uno dei due esiste vengono riempite con l'altro prima delle piramidi:
     * senza, il nero fuori campo entrerebbe nelle bande larghe e scurirebbe i bordi veri.
     */
    private suspend fun pasteFrame(
        output: Bitmap,
        ownerWeight: ByteArray,
        frame: Frame,
        placement: FramePlacement,
        correction: FrameCorrection,
        lens: PinholeLens,
        canvas: PanoramaCanvas,
        fullResSampling: Boolean,
        warp: LocalWarp?,
        gpu: GpuSession?,
        detail: MutableList<String>? = null,
        /**
         * La fetta di avanzamento che spetta a questo fotogramma. Cucirne uno può durare
         * dieci secondi: senza sotto-passi la barra resterebbe ferma per tutto il tempo, e
         * chi guarda non saprebbe se sta lavorando.
         */
        progressBase: Float = 0f,
        progressSpan: Float = 0f,
        progressLabel: String = "",
    ) {
        fun step(fraction: Float, what: String) {
            if (progressSpan > 0f) onProgress(progressBase + progressSpan * fraction, "$progressLabel · $what")
        }
        val decodeStartedAt = System.currentTimeMillis()
        val full = if (fullResSampling) frame.awaitFullResolution() else null
        decodeMillis += System.currentTimeMillis() - decodeStartedAt
        val margin = BBOX_MARGIN_DEGREES
        val halfH = lens.coveredHorizontalDegrees / 2f + margin
        val halfV = lens.coveredVerticalDegrees / 2f + margin
        val startLon = canvas.centerPanDegrees - canvas.horizontalDegrees / 2f

        val col0 = floor((placement.effectivePan - halfH - startLon) * canvas.pixelsPerDegree).toInt()
        val col1 = ceil((placement.effectivePan + halfH - startLon) * canvas.pixelsPerDegree).toInt()
        // Le righe se le fa dire dalla tela: con la cilindrica o Mercatore la latitudine non
        // è più lineare nelle righe, e un conto a mano taglierebbe il fotogramma.
        val row0 = floor(canvas.rowOf(placement.effectiveTilt + halfV)).toInt()
            .coerceIn(0, canvas.height - 1)
        val row1 = ceil(canvas.rowOf(placement.effectiveTilt - halfV)).toInt()
            .coerceIn(0, canvas.height - 1)

        // Le colonne possono sbordare dalla tela. Se la tela chiude il giro si passa
        // dall'altra parte (modulo); altrimenti si tagliano e basta.
        val wraps = canvas.horizontalDegrees >= PanoramaCanvas.FULL_TURN_DEGREES - 0.5f
        val c0 = if (wraps) col0 else col0.coerceIn(0, canvas.width - 1)
        val c1 = if (wraps) col1 else col1.coerceIn(0, canvas.width - 1)
        val bw = (c1 - c0 + 1).coerceAtMost(canvas.width)
        val bh = row1 - row0 + 1
        if (bw <= 0 || bh <= 0) return

        val count = bw * bh
        val columns = IntArray(bw) { bx -> ((c0 + bx) % canvas.width + canvas.width) % canvas.width }

        // Ricognizione: i pesi del fotogramma nuovo — l'unico vettore a tutta finestra,
        // quattro byte a pixel — e il perimetro della sovrapposizione con la tela già
        // dipinta. La fusione multibanda costa cara e serve solo lì: tutto il resto del
        // fotogramma si dipinge diretto, una riga alla volta, senza vettori giganti. È
        // questo che permette alla tela di crescere: prima la fusione lavorava sull'intera
        // finestra e la memoria imponeva panoramiche piccole.
        // Seno e coseno di ogni colonna, una volta per tutte.
        //
        // Le colonne della finestra sono sempre le stesse per tutte le righe: calcolarne la
        // trigonometria a ogni pixel voleva dire rifare milioni di volte lo stesso conto. Qui
        // costa una tabella da qualche decina di chilobyte e si ammortizza su tutta la
        // finestra — che sono cinquanta milioni di pixel.
        val lonSin = FloatArray(bw)
        val lonCos = FloatArray(bw)
        for (bx in 0 until bw) {
            val delta = (canvas.longitudeAt(columns[bx]) - placement.effectivePan).toRadians()
            lonSin[bx] = sin(delta)
            lonCos[bx] = cos(delta)
        }

        // La scheda grafica, se le sue manopole sono alzate e se questo fotogramma le sta
        // bene. Prima di dipingere un solo pixel si passa dall'autocontrollo: uno shader che
        // sbaglia non si ferma da solo, disegna semplicemente una panoramica storta.
        var uniforms: GpuFrameUniforms? = null
        var gpuColours = false
        var gpuUploaded = false
        if (gpu != null && !gpuOff) {
            val sampled = if (fullResSampling) full else null
            val texture = sampled ?: frame.bitmap
            val limit = gpu.renderer.maxTextureSize
            val fits = texture.width <= limit && texture.height <= limit
            if (tuning.gpuPaint && !fits) {
                gpuGiveUp(
                    "la sorgente ${texture.width}×${texture.height} px non entra in una texture da $limit px",
                )
            } else {
                if (tuning.gpuPaint) {
                    val uploadStartedAt = System.currentTimeMillis()
                    gpuUploaded = withContext(gpu.dispatcher) { gpu.renderer.uploadSource(texture) }
                    gpuUploadMillis += System.currentTimeMillis() - uploadStartedAt
                    if (!gpuUploaded) gpuGiveUp("la sorgente non si è caricata sulla scheda")
                }
                if (!gpuOff) {
                    gpuColours = gpuUploaded
                    val candidate = gpuUniforms(frame, placement, correction, lens, canvas, warp, sampled)
                    val complaint = gpuVerify(
                        gpu, candidate, frame, placement, correction, lens, canvas, warp, full,
                        withColour = gpuColours,
                        centreColumn = c0 + bw / 2,
                        centreRow = (row0 + bh / 2).coerceIn(0, canvas.height - 1),
                    )
                    if (complaint != null) gpuGiveUp(complaint) else uniforms = candidate
                }
            }
        }
        // Da qui in avanti è una fotografia della decisione presa: o c'è la scheda con i suoi
        // numeri, o non c'è e si va di CPU. Non cambia più per tutto il fotogramma.
        val gpuPlan = uniforms

        step(0.05f, "cerco dove cade sulla tela")
        val recogniseStartedAt = System.currentTimeMillis()
        val newW = ByteArray(count)
        var recognisedOnGpu = false
        if (gpuPlan != null && gpu != null && tuning.gpuRecognise) {
            // Solo i pesi: la ricognizione di colori non sa che farsene, e non leggere la
            // texture è la metà del lavoro in meno.
            recognisedOnGpu = gpuBands(gpu, gpuPlan, c0, row0, bw, bh, weightOnly = true) { band, bandRow, rows ->
                val mergeStartedAt = System.currentTimeMillis()
                for (r in 0 until rows) {
                    val from = r * bw
                    val to = (bandRow + r) * bw
                    for (bx in 0 until bw) newW[to + bx] = (band[from + bx] ushr 24).toByte()
                }
                gpuMergeMillis += System.currentTimeMillis() - mergeStartedAt
                true
            }
            if (!recognisedOnGpu) gpuGiveUp("la ricognizione non è tornata dalla scheda")
        }
        if (!recognisedOnGpu) parallelRows(row0, bh, 1) { by, _ ->
            // Un proiettore per riga: appartiene a questo filo e a nessun altro, e a fronte
            // dei pixel della riga la sua costruzione non si misura.
            val projector = FrameProjector(placement, lens, warp)
            projector.row(canvas.latitudeAt(row0 + by))
            for (bx in 0 until bw) {
                projector.project(lonSin[bx], lonCos[bx])
                if (!projector.inside) continue
                val weight = featherWeight(projector.x, projector.y, frame.width, frame.height)
                if (weight <= 0f) continue
                newW[by * bw + bx] = (weight * 255f).roundToInt().coerceIn(1, 255).toByte()
            }
        }

        recogniseMillis += System.currentTimeMillis() - recogniseStartedAt

        // Il perimetro della sovrapposizione, dai pesi appena calcolati: una scansione
        // leggera, senza trigonometria.
        var ov0x = Int.MAX_VALUE
        var ov1x = -1
        var ov0y = Int.MAX_VALUE
        var ov1y = -1
        for (by in 0 until bh) {
            for (bx in 0 until bw) {
                if (newW[by * bw + bx].toInt() == 0) continue
                if (ownerWeight[ownerIndex(canvas.width, row0 + by, columns[bx])].toInt() != 0) {
                    if (bx < ov0x) ov0x = bx
                    if (bx > ov1x) ov1x = bx
                    if (by < ov0y) ov0y = by
                    if (by > ov1y) ov1y = by
                }
            }
        }

        // La sotto-finestra della fusione, con il contesto che serve alle piramidi.
        val hasOverlap = ov1x >= 0
        var sx0 = 0
        var sx1 = -1
        var sy0 = 0
        var sy1 = -1
        var seamNote = ""
        if (hasOverlap) {
            sx0 = (ov0x - BLEND_CONTEXT_PX).coerceAtLeast(0)
            sx1 = (ov1x + BLEND_CONTEXT_PX).coerceAtMost(bw - 1)
            sy0 = (ov0y - BLEND_CONTEXT_PX).coerceAtLeast(0)
            sy1 = (ov1y + BLEND_CONTEXT_PX).coerceAtMost(bh - 1)
            step(0.25f, "fondo la giunzione (${sx1 - sx0 + 1}×${sy1 - sy0 + 1} px)")
            val blendStartedAt = System.currentTimeMillis()
            seamNote = blendSubWindow(
                output, ownerWeight, frame, placement, correction, lens, canvas,
                columns, row0, bw, newW, sx0, sx1, sy0, sy1, full, warp, lonSin, lonCos,
                gpu = gpu, gpuPlan = if (gpuColours && tuning.gpuBlend) gpuPlan else null, c0 = c0,
            )
            blendMillis += System.currentTimeMillis() - blendStartedAt
        }

        step(0.6f, "dipingo ${bw}×$bh px")
        val paintStartedAt = System.currentTimeMillis()
        var paintedOnGpu = false
        if (gpuPlan != null && gpu != null && tuning.gpuPaint && gpuColours) {
            // La scheda disegna la fascia già corretta e già sfumata; alla CPU resta il
            // riporto, che è una copia condizionata — nessuna trigonometria, nessun
            // campionamento. Le stesse righe, gli stessi lavoratori, la stessa parità della
            // mappa dei possessori: dal punto di vista della tela non cambia niente.
            // Il riporto legge la tela **a fasce**, non a righe, e solo dove il fotogramma la
            // tocca.
            //
            // Prima erano due chiamate native per riga — una lettura e una scrittura — larghe
            // quanto tutta la tela: tredicimila pixel per prenderne cinquemila, quattromila
            // volte per fotogramma. Otto lavoratori che si accalcano su un Bitmap solo per
            // fare copie da cinquantaduemila byte: la misura ha detto due core occupati su
            // otto, ed erano quelli.
            //
            // Adesso la fascia si legge in una volta sola, sul pezzo di tela che serve; i
            // lavoratori si spartiscono un vettore normale, dove non c'è niente da
            // contendersi; e alla fine la fascia torna indietro con un'altra chiamata sola.
            val spanStart = columns[0]
            val narrow = !wraps && spanStart + bw <= canvas.width
            val spanFrom = if (narrow) spanStart else 0
            val spanWidth = if (narrow) bw else canvas.width
            val shift = if (narrow) spanFrom else 0
            var canvasBand: IntArray? = null
            paintedOnGpu = gpuBands(gpu, gpuPlan, c0, row0, bw, bh, weightOnly = false) { band, bandRow, rows ->
                val mergeStartedAt = System.currentTimeMillis()
                val strip = canvasBand?.takeIf { it.size >= spanWidth * rows }
                    ?: IntArray(spanWidth * rows).also { canvasBand = it }
                readBand(output, strip, spanFrom, row0 + bandRow, spanWidth, rows)
                parallelRows(row0 + bandRow, rows, 0) { r, _ ->
                    val by = bandRow + r
                    val insideBlendRows = hasOverlap && by in sy0..sy1
                    val from = r * bw
                    val to = r * spanWidth
                    for (bx in 0 until bw) {
                        if (insideBlendRows && bx in sx0..sx1) continue
                        val weightByte = newW[by * bw + bx].toInt() and 0xFF
                        if (weightByte == 0) continue
                        val packed = band[from + bx]
                        if (packed ushr 24 == 0) continue
                        strip[to + columns[bx] - shift] = 0xFF000000.toInt() or (packed and 0xFFFFFF)
                    }
                }
                writeBand(output, strip, spanFrom, row0 + bandRow, spanWidth, rows)
                gpuMergeMillis += System.currentTimeMillis() - mergeStartedAt
                true
            }
            if (!paintedOnGpu) gpuGiveUp("la pittura non è tornata dalla scheda")
        }
        // Il resto del fotogramma: pittura diretta riga per riga, tutte le CPU insieme.
        // Fuori dalla sotto-finestra ogni pixel nuovo cade su tela vuota per costruzione,
        // quindi non c'è niente da fondere e le righe sono indipendenti.
        if (!paintedOnGpu) parallelRows(row0, bh, canvas.width) { by, rowPixels ->
            val insideBlendRows = hasOverlap && by in sy0..sy1
            var touched = false
            var readRow = false
            val projector = FrameProjector(placement, lens, warp)
            val source = full?.let { SourceBlock(it) }
            projector.row(canvas.latitudeAt(row0 + by))
            for (bx in 0 until bw) {
                if (insideBlendRows && bx in sx0..sx1) continue
                val i = by * bw + bx
                val weightByte = newW[i].toInt() and 0xFF
                if (weightByte == 0) continue
                if (!readRow) {
                    readRow = true
                    output.getPixels(rowPixels, 0, canvas.width, 0, row0 + by, canvas.width, 1)
                }
                projector.project(lonSin[bx], lonCos[bx])
                if (!projector.inside) continue
                val color = sampleColor(frame, source, projector.x, projector.y)
                val factor = correction.factorAt(projector.x, projector.y)
                val r = (factor * ((color shr 16) and 0xFF)).roundToInt().coerceIn(0, 255)
                val g = (factor * ((color shr 8) and 0xFF)).roundToInt().coerceIn(0, 255)
                val b = (factor * (color and 0xFF)).roundToInt().coerceIn(0, 255)
                rowPixels[columns[bx]] = 0xFF000000.toInt() or (r shl 16) or (g shl 8) or b
                touched = true
            }
            if (touched) {
                output.setPixels(rowPixels, 0, canvas.width, 0, row0 + by, canvas.width, 1)
            }
        }

        paintMillis += System.currentTimeMillis() - paintStartedAt

        // La mappa dei possessori si aggiorna adesso, tutta insieme, e non piu` pixel per
        // pixel dentro i cicli caldi.
        //
        // Quella mappa non dice chi ha *vinto* un pixel: dice quanto pesa, li`, il fotogramma
        // che meglio lo copre. La fusione infatti registrava il peso del nuovo anche quando a
        // vincere era la tela vecchia. E il peso e` esattamente quello che la ricognizione ha
        // gia` calcolato e messo in `newW`, per tutta la finestra. Quindi non serviva
        // ricalcolarlo, ne` intrecciarlo alla pittura: una passata lineare alla fine dice la
        // stessa identica cosa. Tolto di li`, il ciclo della fusione consegna alla tela i
        // pixel riletti dalla scheda senza nemmeno guardarli, e la pittura risparmia un
        // confronto e un indice per pixel.
        //
        // Va dopo tutto il resto, mai prima: l'istantanea su cui la fusione decide si prende
        // a mappa ancora vergine, ed e` proprio quella verginita` a far cadere la cucitura in
        // un posto solo invece che a righe alterne.
        val ownerStartedAt = System.currentTimeMillis()
        parallelRows(row0, bh, 0) { by, _ ->
            val row = row0 + by
            val from = by * bw
            for (bx in 0 until bw) {
                val weight = newW[from + bx].toInt() and 0xFF
                if (weight == 0) continue
                val index = ownerIndex(canvas.width, row, columns[bx])
                if (weight > (ownerWeight[index].toInt() and 0xFF)) {
                    ownerWeight[index] = weight.toByte()
                }
            }
        }
        ownerMillis += System.currentTimeMillis() - ownerStartedAt

        // La memoria della scheda è poca: la sorgente di questo fotogramma se ne va subito.
        if (gpuUploaded && gpu != null) withContext(gpu.dispatcher) { gpu.renderer.dropSource() }

        detail?.add(
            "%s: finestra %d×%d px · fusione su %s%s%s · %s".format(
                frame.label, bw, bh,
                if (hasOverlap) "${sx1 - sx0 + 1}×${sy1 - sy0 + 1} px" else "niente (primo tocco di tela)",
                if (seamNote.isEmpty()) "" else " · $seamNote",
                warp?.let { " · deformazione locale fino a %.1f px".format(it.worstShiftPixels) }.orEmpty(),
                "ricognizione su ${if (recognisedOnGpu) "GPU" else "CPU"}, " +
                    "pittura su ${if (paintedOnGpu) "GPU" else "CPU"}",
            ),
        )
    }

    /**
     * Il blocco di appunti di un lavoratore della fusione: le griglie ridotte tagliate su una
     * riga.
     *
     * Sette vettori, qualche decina di chilobyte in tutto: l'istantanea dei possessori e le
     * sei correzioni — tre canali per la sorgente nuova, tre per quella vecchia. Si riempiono
     * a ogni riga e si consumano nella stessa riga; appartengono a un filo solo, quindi non
     * serve nessun lucchetto.
     */
    private class BlendRowNotes(snapWidth: Int, gridWidth: Int) {
        val owner = FloatArray(snapWidth)
        val over = Array(3) { FloatArray(gridWidth) }
        val base = Array(3) { FloatArray(gridWidth) }
    }

    /**
     * La fusione multibanda, ristretta alla sotto-finestra dove vecchio e nuovo si toccano —
     * e calcolata su una versione ridotta quando la finestra è grande.
     *
     * L'idea che rende possibile la tela grande: della fusione multibanda serve solo la
     * **correzione** — la differenza fra la fusione vera e il montaggio a taglio netto — ed
     * è per natura a bassa frequenza, perché le bande fini cambiano mano in un pixel. Quindi
     * si costruiscono vecchio, nuovo e maschera a passo [s], si fonde lì, si sottrae il
     * montaggio netto ridotto, e la differenza si riapplica riga per riga al montaggio netto
     * a piena risoluzione. Con `s = 1` è la fusione esatta di prima; con `s` maggiore la
     * memoria cala col quadrato e il dettaglio fine resta pieno, perché viene dal montaggio,
     * non dalla piramide.
     */
    private suspend fun blendSubWindow(
        output: Bitmap,
        ownerWeight: ByteArray,
        frame: Frame,
        placement: FramePlacement,
        correction: FrameCorrection,
        lens: PinholeLens,
        canvas: PanoramaCanvas,
        columns: IntArray,
        row0: Int,
        bw: Int,
        windowNewW: ByteArray,
        sx0: Int,
        sx1: Int,
        sy0: Int,
        sy1: Int,
        full: Bitmap?,
        warp: LocalWarp?,
        /** Seno e coseno di ogni colonna della finestra, tabulati una volta da [pasteFrame]. */
        lonSin: FloatArray,
        lonCos: FloatArray,
        /** La scheda grafica, se c'è: disegna la sotto-finestra invece di ricampionarla a mano. */
        gpu: GpuSession?,
        gpuPlan: GpuFrameUniforms?,
        c0: Int,
    ): String {
        val sbw = sx1 - sx0 + 1
        val sbh = sy1 - sy0 + 1
        val subRow0 = row0 + sy0

        // La scala della correzione: piena finché la memoria ci sta, poi a passi.
        val fullCost = sbw.toLong() * sbh * BLEND_BYTES_PER_PX.toLong()
        val s = when {
            fullCost <= BLEND_HEAP_BUDGET_BYTES -> 1
            fullCost / 4 <= BLEND_HEAP_BUDGET_BYTES -> 2
            fullCost / 16 <= BLEND_HEAP_BUDGET_BYTES -> 4
            else -> 8
        }
        val gw = (sbw + s - 1) / s
        val gh = (sbh + s - 1) / s
        val gcount = gw * gh
        val gridStartedAt = System.currentTimeMillis()
        val blendGridCpuAt = coreMillis()

        // L'istantanea dei possessori, presa PRIMA di qualsiasi scrittura. Senza, la riga
        // dispari di ogni coppia leggeva il peso appena scritto dalla riga sopra (stessa
        // cella a mezza risoluzione), i pesi si pareggiavano e la decisione saltava riga
        // sì / riga no: erano i trattini visti dal vivo. È a mezza risoluzione in
        // coordinate di finestra e si legge con interpolazione: pesi lisci, decisione
        // liscia, una sola linea di cucitura.
        val snapW = sbw / OWNER_SCALE + 2
        val snapH = sbh / OWNER_SCALE + 2
        val ownerSnap = FloatArray(snapW * snapH)
        for (swy in 0 until snapH) {
            val by = min(swy * OWNER_SCALE, sbh - 1)
            val row = subRow0 + by
            for (swx in 0 until snapW) {
                val bx = min(swx * OWNER_SCALE, sbw - 1)
                val col = columns[sx0 + bx]
                ownerSnap[swy * snapW + swx] =
                    (ownerWeight[ownerIndex(canvas.width, row, col)].toInt() and 0xFF) / 255f
            }
        }

        fun oldWeightAt(bx: Int, by: Int): Float =
            bilinearGrid(
                ownerSnap, snapW, snapH,
                bx.toFloat() / OWNER_SCALE, by.toFloat() / OWNER_SCALE,
            )

        // 1) Vecchio e nuovo, campionati al centro di ogni cella s×s, con quanto i due
        // discordano lì. I pesi del nuovo si ricalcolano in virgola mobile: il byte serve
        // solo a dire «qui c'è». La maschera non si decide ancora: prima serve sapere dove
        // conviene tagliare, e per saperlo serve tutta la mappa del disaccordo.
        val baseColor = IntArray(gcount)
        val newColor = IntArray(gcount)
        val mask = FloatArray(gcount)
        val valid = BooleanArray(gcount)
        val newWeightGrid = FloatArray(gcount)
        val oldWeightGrid = FloatArray(gcount)
        val difference = FloatArray(gcount)
        val bothPresent = BooleanArray(gcount)
        // Il contrasto locale delle due contendenti, grezzo: si riempie qui dentro perché
        // qui si hanno in mano i pixel veri, non le celle della griglia ridotta.
        val focusNewRaw = if (tuning.focusAwareSeam) FloatArray(gcount) else null
        val focusOldRaw = if (tuning.focusAwareSeam) FloatArray(gcount) else null
        parallelRows(0, gh, canvas.width) { gy, rowPixels ->
            val by = min(gy * s + s / 2, sbh - 1)
            val row = subRow0 + by
            val projector = FrameProjector(placement, lens, warp)
            val source = full?.let { SourceBlock(it) }
            projector.row(canvas.latitudeAt(row))
            output.getPixels(rowPixels, 0, canvas.width, 0, row, canvas.width, 1)
            for (gx in 0 until gw) {
                val bx = min(gx * s + s / 2, sbw - 1)
                val col = columns[sx0 + bx]
                val g = gy * gw + gx
                val present = windowNewW[(sy0 + by) * bw + (sx0 + bx)].toInt() != 0
                val oldWeight = oldWeightAt(bx, by)
                val old = rowPixels[col] and 0xFFFFFF
                baseColor[g] = old
                oldWeightGrid[g] = oldWeight
                var newWeight = 0f
                if (present) {
                    projector.project(lonSin[sx0 + bx], lonCos[sx0 + bx])
                    if (projector.inside) {
                        newWeight = featherWeight(projector.x, projector.y, frame.width, frame.height)
                        val color = sampleColor(frame, source, projector.x, projector.y)
                        val factor = correction.factorAt(projector.x, projector.y)
                        val r = (factor * ((color shr 16) and 0xFF)).roundToInt().coerceIn(0, 255)
                        val gch = (factor * ((color shr 8) and 0xFF)).roundToInt().coerceIn(0, 255)
                        val b = (factor * (color and 0xFF)).roundToInt().coerceIn(0, 255)
                        newColor[g] = (r shl 16) or (gch shl 8) or b
                        if (oldWeight > 0f) {
                            bothPresent[g] = true
                            difference[g] =
                                (abs(r - ((old shr 16) and 0xFF)) +
                                    abs(gch - ((old shr 8) and 0xFF)) +
                                    abs(b - (old and 0xFF))).toFloat()
                        }
                    } else {
                        newColor[g] = old
                    }
                } else {
                    newColor[g] = old
                }
                if (focusNewRaw != null && focusOldRaw != null && bothPresent[g]) {
                    // Chi è a fuoco si vede **fra due pixel vicini di tela**, non fra due
                    // celle della griglia ridotta. La sfocatura di messa a fuoco vive su due o
                    // tre pixel; confrontare campioni distanti s — fino a otto — la cancella
                    // del tutto, e quello che resta è la struttura della scena, che nelle due
                    // foto è la stessa. Era questo il motivo per cui il fuoco «misurato» non
                    // spostava mai niente di visibile.
                    //
                    // E si misura il **contrasto**, cioè il salto diviso per la luce che c'è,
                    // non il salto e basta. Le due contendenti arrivano qui con guadagni di
                    // esposizione diversi — nella panoramica delle nove foto vanno da 0,62 a
                    // 1,33 — e un salto assoluto cresce col guadagno: la misura vecchia
                    // ordinava le foto per luminosità, non per fuoco, e i numeri del log lo
                    // dicevano apertamente (guadagno 0,62 → «la tela più nitida del 30%»,
                    // guadagno 1,33 → «Foto 7 più nitida del 29%»). Il rapporto non cambia
                    // quando si moltiplica tutto per un fattore.
                    //
                    // E le due si misurano **nella stessa scala di luce**. La tela arriva già
                    // corretta di esposizione, il fotogramma nuovo no: prendere la sua luce
                    // grezza voleva dire dividere per un denominatore di un'altra scala,
                    // perché il pavimento di sedici livelli **non** si moltiplica insieme alla
                    // luce — è lui a rompere l'invarianza che il rapporto avrebbe da solo, e
                    // la rompe di più dove la scena è scura. Corretti tutti e due, il
                    // pavimento vuol dire la stessa cosa da una parte e dall'altra: che poi è
                    // il mestiere della correzione di esposizione, rendere confrontabili due
                    // scatti dello stesso posto.
                    val bxNext = min(bx + 1, sbw - 1)
                    val colNext = columns[sx0 + bxNext]
                    val hereOld = luma(old)
                    val thereOld = luma(rowPixels[colNext] and 0xFFFFFF)
                    focusOldRaw[g] = abs(hereOld - thereOld) / (hereOld + FOCUS_LIGHT_FLOOR)
                    val hereNew = luma(newColor[g])
                    projector.project(lonSin[sx0 + bxNext], lonCos[sx0 + bxNext])
                    if (projector.inside) {
                        val near = sampleColor(frame, source, projector.x, projector.y)
                        val thereNew = correction.factorAt(projector.x, projector.y) * luma(near)
                        focusNewRaw[g] = abs(hereNew - thereNew) / (hereNew + FOCUS_LIGHT_FLOOR)
                    } else {
                        focusNewRaw[g] = focusOldRaw[g]
                    }
                }
                newWeightGrid[g] = newWeight
                valid[g] = newWeight > 0f || oldWeight > 0f
            }
        }

        // Dove tagliare. La mediana geometrica taglia a metà strada, dove capita: se lì
        // passa il bordo fra una tenda vicina e un muro lontano, i due lati del taglio
        // mostrano quel bordo in due posti diversi — la parallasse — e il muro sembra
        // continuare sopra la tenda. Il taglio sul minimo disaccordo cerca invece il
        // percorso lungo il quale le due foto già si assomigliano: lì la cucitura non ha
        // niente da tradire.
        // Una cucitura sola non può descrivere una sovrapposizione su due lati.
        //
        // Il taglio sul minimo disaccordo è un percorso **monotono**: o una colonna per riga,
        // o una riga per colonna. Su una fila sola è perfetto — il vicino è uno, e sta da una
        // parte. In una griglia il fotogramma di centro confina con quello di sinistra *e* con
        // quello di sopra, e un percorso solo deve scegliere: sceglie l'orizzontale, e tutto
        // quello che sta sotto la linea diventa suo — **compresa la parte che era del vicino
        // di sinistra**. Da lì nascono le giunzioni verticali in più: nella fascia centrale se
        // ne contano quattro invece delle due che ci devono essere, perché ogni fotogramma
        // della fila di mezzo si riprende un pezzo di quello di prima.
        //
        // Quando la sovrapposizione riempie quasi tutta la finestra in **entrambe** le
        // direzioni, i vicini sono su più lati. Lì comanda il peso — ogni pixel al fotogramma
        // che in quel punto è più a casa sua, cioè più lontano dal proprio bordo — e quel
        // confine ha la forma giusta per costruzione: due tagli verticali fra i tre della
        // fila, due orizzontali fra le tre file, e basta.
        val windowHeight = if (bw > 0) windowNewW.size / bw else 0
        val manySided = sbw >= bw * SEAM_ONE_SIDED_FRACTION &&
            sbh >= windowHeight * SEAM_ONE_SIDED_FRACTION
        // Chi è a fuoco, dove. Solo se serve: costa due passate sulla griglia ridotta.
        val focusNew = focusNewRaw?.let { smoothFocus(it, gw, gh) }
        val focusOld = focusOldRaw?.let { smoothFocus(it, gw, gh) }
        // Quanto sono nitide le due, qui e in generale.
        //
        // Servono due numeri diversi, e il secondo è quello che mancava. La differenza
        // **locale** sposta il confine dove una delle due è più a fuoco in un punto: è la
        // messa a fuoco che cambia dentro la stessa foto. Ma il caso vero è un altro — una
        // foto è a fuoco su quella zona e l'altra no, **su tutta la sovrapposizione**, perché
        // l'autofocus ha scelto un altro piano. Lì la differenza locale è la stessa ovunque,
        // e uno spostamento proporzionale al locale non sposta niente: bisogna dire «questa
        // vale più di quella» e basta.
        var focusScale = 0f
        var focusAdvantage = 0f
        var meanNewFocus = 0f
        var meanOldFocus = 0f
        if (focusNew != null && focusOld != null) {
            var sum = 0f
            var counted = 0
            for (g in 0 until gcount) {
                if (!bothPresent[g]) continue
                sum += abs(focusNew[g] - focusOld[g])
                meanNewFocus += focusNew[g]
                meanOldFocus += focusOld[g]
                counted++
            }
            if (counted > 0) {
                focusScale = if (sum > 0f) sum / counted else 0f
                meanNewFocus /= counted
                meanOldFocus /= counted
                val louder = max(meanNewFocus, meanOldFocus)
                // Da meno uno a uno: quanto la nuova è più nitida della tela, in proporzione.
                focusAdvantage = if (louder > 0f) (meanNewFocus - meanOldFocus) / louder else 0f
                // Dove non c'è dettaglio, «quale delle due è più a fuoco» non ha risposta.
                //
                // Sopra un cielo liscio le due contendenti misurano tre millesimi di contrasto
                // tutte e due — cioè rumore — e il termine locale, che divide per la
                // differenza media, satura su quel rumore e sposta il confine per niente. Nel
                // log delle nove foto succedeva alla Foto 8: «nitide uguale (-11%)» e il
                // ventuno per cento della sovrapposizione che cambiava padrone lo stesso.
                // Sotto la soglia il fuoco tace e comanda il peso, che è la regola giusta
                // quando non c'è niente da difendere.
                if (louder < FOCUS_MIN_CONTRAST) {
                    focusScale = 0f
                    focusAdvantage = 0f
                }
            }
        }

        /** Di quanto il fuoco sposta il confine sul peso, in unità di sfumatura. */
        fun focusBias(new: FloatArray?, old: FloatArray?, g: Int): Float {
            if (new == null || old == null) return 0f
            val local = if (focusScale > 0f) {
                FOCUS_WEIGHT_BIAS * tuning.focusStrength *
                    ((new[g] - old[g]) / focusScale).coerceIn(-1f, 1f)
            } else {
                0f
            }
            // Il vantaggio d'insieme conta solo se è netto: sotto la soglia le due foto sono
            // a fuoco allo stesso modo e il peso deve restare l'unica cosa che comanda.
            val overall = if (abs(focusAdvantage) >= FOCUS_CLEAR_ADVANTAGE) {
                FOCUS_OVERALL_BIAS * tuning.focusStrength * focusAdvantage.coerceIn(-1f, 1f)
            } else {
                0f
            }
            return local + overall
        }
        val seam = if (tuning.seamMinimalDifference && !manySided) {
            findSeam(difference, bothPresent, newWeightGrid, oldWeightGrid, gw, gh, focusNew, focusOld)
        } else {
            null
        }
        // Lo stesso confine calcolato **senza** il fuoco, solo per poterli contare diversi.
        //
        // Sapere che una foto è «più nitida del 19%» non dice se il confine si è mosso di un
        // pelo o di mezza sovrapposizione, e quando dal vivo non si vede differenza sono due
        // diagnosi opposte: o la misura non sposta niente, o sposta e le due foto sono
        // davvero nitide uguale. Il conto delle celle che cambiano padrone risponde. Costa un
        // secondo passaggio di programmazione dinamica sulla griglia ridotta — spiccioli
        // rispetto a tutto il resto — e si paga solo a fuoco acceso.
        val plainSeam = if (tuning.focusAwareSeam && seam != null) {
            findSeam(difference, bothPresent, newWeightGrid, oldWeightGrid, gw, gh, null, null)
        } else {
            null
        }
        // Lo spostamento del confine, cella per cella, messo da parte per la piena risoluzione.
        //
        // Qui stava il buco vero. Il fuoco entrava nella maschera della griglia ridotta — che
        // serve solo alla **correzione** multibanda — e poi il giro che scrive i pixel veri
        // ridecideva il padrone con `newWeight > oldWeight`, senza fuoco. Sul taglio non si
        // vedeva perche' il taglio se lo porta dentro; sul confine sul peso — cinque
        // fotogrammi su nove, fra cui la Foto 9 e la Foto 6 — il confine calcolato col fuoco
        // veniva buttato via un attimo dopo averlo scritto nel log come «spostato».
        //
        // Lo spostamento vale **solo dove i due si contendono davvero il posto**. Il termine
        // d'insieme — «questa foto è più nitida dell'altra su tutta la sovrapposizione» — è per
        // natura lo stesso numero ovunque, e messo così com'era finiva addosso anche alle celle
        // dove il fotogramma nuovo non arriva o dove la tela è ancora vuota: mezzo peso di
        // sfumatura tolto a mezzo mondo. Fuori dalla contesa è zero.
        //
        // E si stende, quattro passate di tre per tre. Il termine locale è la differenza di
        // nitidezza cella per cella, e a piena risoluzione quella differenza balla: bastava
        // mezzo punto per far cambiare padrone a una cella sola in mezzo alle altre, e in un
        // montaggio a taglio netto una cella sola che cambia padrone è un'isola con
        // un'esposizione diversa attorno. Il confine deve essere una linea, non una spruzzata.
        val focusShiftGrid = if (focusNew != null && focusOld != null && seam == null) {
            var shift = FloatArray(gcount) {
                if (bothPresent[it]) focusBias(focusNew, focusOld, it) else 0f
            }
            repeat(FOCUS_SHIFT_SMOOTHING) { shift = smoothFocus(shift, gw, gh) }
            shift
        } else {
            null
        }
        // L'istantanea dei possessori come la vede chi scrive i pixel: già scontata del fuoco.
        //
        // Il confine sul peso è una sola disuguaglianza, `nuovo > vecchio`, e la legge in tre
        // posti — la maschera della griglia ridotta, il giro che scrive le righe in CPU, lo
        // shader che scrive le fasce sulla scheda. Sommare lo spostamento in tre posti vuol
        // dire tenerli d'accordo per sempre; sottrarlo **una volta** dal vecchio è la stessa
        // disuguaglianza e ne resta uno solo da guardare. La scheda riceve questa mappa e non
        // sa nemmeno che esiste un fuoco.
        //
        // **Zero resta zero, e quello che non era zero non ci diventa.** Questa mappa dice due
        // cose con un numero solo: chi vince il confine, e se sulla tela c'è già qualcosa. La
        // prima si sposta col fuoco, la seconda no — e scontando fino a zero le confondevo:
        // dove lo sconto azzerava un peso vero, il giro che scrive i pixel leggeva «tela
        // vuota», saltava il pixel e non ci applicava la correzione multibanda. Il risultato
        // era il taglio netto col becco a quarantacinque gradi, senza niente che ne nascondesse
        // lo scalino di esposizione, e le isolette di un'altra foto dentro.
        //
        // Il pavimento è un livello su duecentocinquantacinque: il minimo che sopravviva al
        // byte con cui la mappa sale sulla scheda, e abbastanza poco che il nuovo vinca lo
        // stesso ovunque sia presente.
        val ownerForApply = if (focusShiftGrid == null) {
            ownerSnap
        } else {
            FloatArray(snapW * snapH) { i ->
                val here = ownerSnap[i]
                if (here <= 0f) {
                    0f
                } else {
                    val bx = min((i % snapW) * OWNER_SCALE, sbw - 1)
                    val by = min((i / snapW) * OWNER_SCALE, sbh - 1)
                    val shift = bilinearGrid(
                        focusShiftGrid, gw, gh,
                        (bx.toFloat() / s) - 0.5f + 0.5f / s,
                        (by.toFloat() / s) - 0.5f + 0.5f / s,
                    )
                    (here - shift).coerceAtLeast(OWNER_MIN_PRESENT)
                }
            }
        }
        var focusShared = 0
        var focusMoved = 0
        for (gy in 0 until gh) {
            for (gx in 0 until gw) {
                val g = gy * gw + gx
                if (newWeightGrid[g] <= 0f) continue
                if (oldWeightGrid[g] <= 0f) {
                    // Tela vuota: il nuovo non ha rivali, e il montaggio parte da lui —
                    // altrimenti il nero entrerebbe nelle bande larghe.
                    baseColor[g] = newColor[g]
                    mask[g] = 1f
                    continue
                }
                val ownsNew = if (seam != null) {
                    seam.ownsNew(gx.toFloat(), gy.toFloat())
                } else {
                    // Il confine sul peso guarda anche la messa a fuoco, quando gliela si
                    // chiede.
                    //
                    // Questa è la strada che prendono i fotogrammi con vicini su più lati —
                    // in una griglia sono la maggioranza, cinque su nove — e finora il fuoco
                    // qui non entrava per niente: la scelta la faceva solo «chi è più al
                    // centro del proprio fotogramma». Un fotogramma può essere a casa sua e
                    // avere quella zona fuori fuoco, e la regola vecchia gliela dava lo stesso.
                    //
                    // Lo spostamento è limitato: il peso della sfumatura resta la cosa che
                    // comanda — è quello che tiene le giunzioni lontane dai bordi — e il fuoco
                    // sposta il confine solo dove la differenza è netta.
                    newWeightGrid[g] + (focusShiftGrid?.get(g) ?: 0f) > oldWeightGrid[g]
                }
                if (tuning.focusAwareSeam && bothPresent[g]) {
                    focusShared++
                    val plain = if (seam != null) {
                        plainSeam?.ownsNew(gx.toFloat(), gy.toFloat()) ?: ownsNew
                    } else {
                        newWeightGrid[g] > oldWeightGrid[g]
                    }
                    if (plain != ownsNew) focusMoved++
                }
                if (ownsNew) mask[g] = 1f
            }
        }

        // I punti che nessuno copre, riempiti col colore valido più vicino: il nero dentro
        // le piramidi sanguinerebbe nelle bande larghe e scurirebbe il bordo vero.
        fillHoles(baseColor, valid, gw, gh)
        for (g in 0 until gcount) if (!valid[g]) newColor[g] = baseColor[g]

        blendGridMillis += System.currentTimeMillis() - gridStartedAt
        blendGridCpuMillis += coreMillis() - blendGridCpuAt

        // 2) La fusione sulla versione ridotta, un canale per volta. Della fusione si
        // tengono DUE correzioni — rispetto al nuovo e rispetto al vecchio — così ogni
        // pixel a piena risoluzione applica quella della propria sorgente: al confine le
        // due decisioni possono divergere di un pelo, e con una correzione sola quella
        // sbagliata scuriva a blocchi.
        val corrOver = Array(3) { FloatArray(gcount) }
        val corrBase = Array(3) { FloatArray(gcount) }
        // Manopola multibanda spenta: correzioni a zero, il montaggio resta a taglio netto —
        // è la ricetta diagnostica che mostra dove cadono le giunzioni.
        val pyramidStartedAt = System.currentTimeMillis()
        val blendPyramidCpuAt = coreMillis()
        if (tuning.multiband) {
            // La maschera è la stessa per i tre canali — chi possiede un pixel non dipende dal
            // rosso o dal blu — e prima ogni canale se la ricostruiva per conto suo: un terzo
            // del lavoro buttato. Peggio, i tre andavano in fila indiana su un filo solo,
            // quando non si parlano affatto. Preparata una volta, si spartiscono fra i core.
            val reduced = MultibandBlender.prepare(mask, gw, gh)
            coroutineScope {
                intArrayOf(16, 8, 0).forEachIndexed { channel, shift ->
                    launch(Dispatchers.Default) {
                        val baseChannel = FloatArray(gcount) { ((baseColor[it] shr shift) and 0xFF).toFloat() }
                        val overChannel = FloatArray(gcount) { ((newColor[it] shr shift) and 0xFF).toFloat() }
                        val blended = MultibandBlender.blendOne(reduced, baseChannel, overChannel)
                        for (g in 0 until gcount) {
                            corrOver[channel][g] = blended[g] - overChannel[g]
                            corrBase[channel][g] = blended[g] - baseChannel[g]
                        }
                    }
                }
            }
        }
        blendPyramidMillis += System.currentTimeMillis() - pyramidStartedAt
        blendPyramidCpuMillis += coreMillis() - blendPyramidCpuAt

        // 3) Riga per riga a piena risoluzione, tutte le CPU insieme: montaggio netto più
        // la correzione della propria sorgente. Le decisioni leggono l'istantanea, mai la
        // mappa viva.
        //
        // Questo è il percorso CPU, e ha due mestieri. È la strada che si prende quando la
        // scheda grafica non c'è, non ce la fa o non è il caso — la sotto-finestra a cavallo
        // della giuntura della tela, per esempio. Ed è il **metro** con cui si misura la
        // scheda: prima di scrivere la prima fascia, la fusione fa girare questo ciclo su una
        // riga sola e confronta. Per questo la sua traduzione nello shader va tenuta uguale
        // riga per riga, e per questo qui non c'è nessun ramo «se la scheda c'è»: un metro con
        // due tacche non misura niente.

        // La riga si legge e si riscrive per la sola fetta che serve.
        //
        // La sotto-finestra è larga sei-settemila pixel su una tela che ne ha quattordicimila:
        // leggere e riscrivere la riga intera vuol dire spostare più del doppio dei byte
        // necessari, e a trentamila righe per panoramica sono gigabyte di puro andirivieni fra
        // la bitmap e il buffer. Quando la fetta non scavalca la giuntura della tela — cioè
        // sempre, tranne per il fotogramma a cavallo del meridiano — le sue colonne sono
        // consecutive e il buffer si indicizza direttamente con `bx`.
        val spanStart = columns[sx0]
        val narrow = spanStart + sbw <= canvas.width
        val spanFrom = if (narrow) spanStart else 0
        val spanWidth = if (narrow) sbw else canvas.width

        fun blendRow(by: Int, rowPixels: IntArray, notes: BlendRowNotes) {
            val row = subRow0 + by
            val projector = FrameProjector(placement, lens, warp)
            val source = full?.let { SourceBlock(it) }
            projector.row(canvas.latitudeAt(row))
            output.getPixels(rowPixels, 0, spanWidth, spanFrom, row, spanWidth, 1)
            var touched = false
            val gyf = (by.toFloat() / s) - 0.5f + 0.5f / s
            // Le sette griglie ridotte, tagliate in verticale su questa riga: da qui in avanti
            // ogni pixel legge da vettori che stanno nella cache, non da quaranta megabyte
            // sparsi. È la stessa interpolazione di prima, fatta nell'ordine giusto.
            rowSlice(ownerForApply, snapW, snapH, by.toFloat() / OWNER_SCALE, notes.owner)
            for (c in 0..2) {
                rowSlice(corrOver[c], gw, gh, gyf, notes.over[c])
                rowSlice(corrBase[c], gw, gh, gyf, notes.base[c])
            }
            // La correzione multibanda svanisce ai bordi della sotto-finestra.
            //
            // La fusione corregge solo dentro il rettangolo che contiene la sovrapposizione;
            // fuori non corregge niente. Se sul bordo del rettangolo la correzione vale ancora
            // qualcosa, quel salto **si vede** — ed è un rettangolo con i lati perfettamente
            // orizzontali e verticali in mezzo al cielo, che è la cosa più innaturale che una
            // panoramica possa mostrare. Con più file di foto le sotto-finestre sono tante e i
            // rettangoli anche. Sfumando la correzione a zero sul bordo il salto sparisce, e
            // quello che si perde è per costruzione la parte che serviva meno: il bordo della
            // sotto-finestra è dove la sovrapposizione finisce.
            val rowFade = edgeFade(by, sbh)
            for (bx in 0 until sbw) {
                val col = columns[sx0 + bx]
                val present = windowNewW[(sy0 + by) * bw + (sx0 + bx)].toInt() != 0
                val oldWeight = lineAt(notes.owner, snapW, bx.toFloat() / OWNER_SCALE)
                if (!present && oldWeight <= 0f) continue

                // Dove sta questo pixel dentro il buffer di riga: se la fetta è stretta il
                // buffer parte dalla sua prima colonna, altrimenti è la riga intera.
                val at = if (narrow) bx else col
                val gxf = (bx.toFloat() / s) - 0.5f + 0.5f / s
                var hard = rowPixels[at] and 0xFFFFFF
                var newWeight = 0f
                var useNew = false
                if (present) {
                    // Il peso del nuovo: la sfumatura calcolata sul posto. Zero vuol dire «qui
                    // questo fotogramma non c'è» — fuori dal riquadro, o sul bordo già sfumato
                    // a niente.
                    projector.project(lonSin[sx0 + bx], lonCos[sx0 + bx])
                    if (projector.inside) {
                        newWeight = featherWeight(projector.x, projector.y, frame.width, frame.height)
                    }
                    if (newWeight > 0f) {
                        // La stessa decisione della griglia ridotta, presa qui alla risoluzione
                        // vera: il taglio scelto sul minimo disaccordo, o la mediana geometrica
                        // se non c'era abbastanza sovrapposizione per sceglierlo.
                        val ownsNew = if (seam != null) {
                            seam.ownsNew(gxf, gyf)
                        } else {
                            // Il peso del vecchio arriva già scontato del fuoco: `ownerForApply`
                            // non è l'istantanea dei possessori, è l'istantanea meno lo
                            // spostamento. Così questa riga resta la stessa somma di prima e la
                            // scheda grafica, che legge quella stessa mappa, decide identico.
                            newWeight > oldWeight
                        }
                        if (oldWeight <= 0f || ownsNew) {
                            useNew = true
                            val color = sampleColor(frame, source, projector.x, projector.y)
                            val factor = correction.factorAt(projector.x, projector.y)
                            val r = (factor * ((color shr 16) and 0xFF)).roundToInt().coerceIn(0, 255)
                            val g = (factor * ((color shr 8) and 0xFF)).roundToInt().coerceIn(0, 255)
                            val b = (factor * (color and 0xFF)).roundToInt().coerceIn(0, 255)
                            hard = (r shl 16) or (g shl 8) or b
                        }
                    }
                }
                if (newWeight <= 0f && oldWeight <= 0f) continue

                // Srotolato apposta: scritto come ciclo su `intArrayOf(16, 8, 0).withIndex()`
                // allocava, per **ogni pixel**, l'array dei canali più un oggetto indice per
                // giro. Su una fusione da decine di milioni di pixel sono centinaia di
                // milioni di oggetti, e il netturbino che li raccoglie ferma tutti i fili.
                val slices = if (useNew) notes.over else notes.base
                val fade = rowFade * edgeFade(bx, sbw)
                val red = correctedChannel(hard, 16, slices[0], gw, gxf, fade)
                val green = correctedChannel(hard, 8, slices[1], gw, gxf, fade)
                val blue = correctedChannel(hard, 0, slices[2], gw, gxf, fade)
                rowPixels[at] = 0xFF000000.toInt() or (red shl 16) or (green shl 8) or blue
                touched = true
            }
            if (touched) {
                output.setPixels(rowPixels, 0, spanWidth, spanFrom, row, spanWidth, 1)
            }
        }

        // La scheda disegna la sotto-finestra a fasce, come già fa per la pittura: una
        // fascia alla volta, così la memoria non deve reggere l'intero rettangolo — che a
        // sei megapixel per fotogramma sarebbe un centinaio di megabyte in una volta sola.
        val applyStartedAt = System.currentTimeMillis()
        val blendApplyCpuAt = coreMillis()
        var doneRows = 0
        var blendedOnGpu = false
        // La fusione per intero sulla scheda.
        //
        // Le griglie ridotte diventano texture — l'istantanea dei possessori, le due
        // correzioni, il confine del taglio — e con loro le quattro interpolazioni bilineari
        // che costavano a ogni pixel letture sparse su quaranta megabyte le fa l'unità di
        // campionamento, gratis. La fascia di tela sale anche lei, perché dove il fotogramma
        // nuovo non vince il colore di partenza è quello che c'è già. Allo shader tocca tutto:
        // peso vecchio, decisione, correzione della propria sorgente, sfumatura sul bordo.
        // Alla CPU resta una copia — l'alfa nella mappa dei possessori, il colore sulla tela —
        // e due chiamate per fascia invece di due per riga.
        //
        // Non si prova quando la sotto-finestra scavalca la giuntura della tela: lì le colonne
        // non sono consecutive, la fascia non è un rettangolo, e per un fotogramma su nove non
        // vale un secondo percorso da mantenere.
        if (gpu != null && gpuPlan != null && narrow && sbw <= gpu.renderer.maxTextureSize) {
            val ownerBytes = ByteArray(snapW * snapH) {
                (ownerForApply[it] * 255f).roundToInt().coerceIn(0, 255).toByte()
            }
            val plan = GpuBlendUniforms(
                subColumn = 0, subRow = 0, subWidth = sbw, subHeight = sbh,
                ownerWidth = snapW, ownerHeight = snapH, ownerScale = OWNER_SCALE,
                gridWidth = gw, gridHeight = gh, gridScale = s,
                contextPixels = BLEND_CONTEXT_PX,
                seamLength = seam?.boundary?.size ?: 0,
                seamVertical = seam?.vertical ?: false,
                seamHighSide = seam?.newOnHighSide ?: false,
            )
            val ready = withContext(gpu.dispatcher) {
                gpu.renderer.uploadBlendGrids(
                    ownerBytes, snapW, snapH, corrOver, corrBase, gw, gh, seam?.boundary,
                )
            }
            if (!ready) {
                gpuGiveUp("le griglie della fusione non si sono caricate sulla scheda")
            } else {
                val bandHeight = (GPU_BAND_PIXELS / sbw)
                    .coerceIn(1, min(sbh, gpu.renderer.maxTextureSize))

                // Il riporto in fila indiana costava un core su otto.
                //
                // Il giro era: leggi la fascia dalla tela, aspetta che la scheda la fonda,
                // riscrivila, ricomincia. Tre lavori che non si toccano, fatti uno dopo
                // l'altro — e la misura l'ha detto senza pietà: «riporto a piena risoluzione
                // 6,4 s (1,1 core)».
                //
                // Adesso mentre la scheda lavora sulla fascia in corso, questo filo legge la
                // prossima e riscrive la precedente. Le letture e le scritture restano tutte
                // qui, una per volta — sulla stessa bitmap non si accalca nessuno — e quello
                // che si sovrappone è l'attesa della scheda, che era il grosso.
                //
                // Leggere in anticipo è lecito perché le fasce sono **righe diverse**: la
                // fascia successiva non la tocca nessuno finché non tocca a lei.
                val oldBands = arrayOf(IntArray(sbw * bandHeight), IntArray(sbw * bandHeight))
                val outBands = arrayOf(IntArray(sbw * bandHeight), IntArray(sbw * bandHeight))
                var slot = 0
                var good = true
                var checked = false
                var by = 0

                coroutineScope {
                    /** Manda la fascia alla scheda senza aspettarla. */
                    fun renderBand(which: Int, at: Int, rows: Int) = async(gpu.dispatcher) {
                        gpu.renderer.uploadOldBand(oldBands[which], sbw, rows) &&
                            gpu.renderer.renderTile(
                                gpuPlan, c0 + sx0, subRow0 + at, sbw, rows,
                                into = outBands[which], intoStride = sbw, blend = plan.at(0, at),
                            )
                    }

                    var rows = min(bandHeight, sbh)
                    readBand(output, oldBands[0], spanFrom, subRow0, sbw, rows)
                    var pending = renderBand(0, 0, rows)
                    while (by < sbh) {
                        currentCoroutineContext().ensureActive()
                        rows = min(bandHeight, sbh - by)
                        val row = subRow0 + by
                        val drawStartedAt = System.currentTimeMillis()
                        good = pending.await()
                        gpuDrawMillis += System.currentTimeMillis() - drawStartedAt
                        if (!good) {
                            gpuGiveUp("la fusione non è tornata dalla scheda")
                            break
                        }
                        val oldBand = oldBands[slot]
                        val outBand = outBands[slot]
                        if (!checked) {
                            checked = true
                            // L'autocontrollo della fusione: la stessa riga, fatta due volte.
                            //
                            // Non c'è una terza copia della formula da tenere allineata. Si fa
                            // girare il ciclo della CPU su una riga sola — la tela lì è ancora
                            // quella di partenza, perché la fascia non è stata scritta — poi si
                            // rimette la riga com'era e si confronta con quello che ha disegnato la
                            // scheda. Se le due strade divergono, la scheda si spegne prima che un
                            // pixel sbagliato finisca sulla panoramica.
                            //
                            // Qualche pixel di scarto è normale e non è un errore: sul confine del
                            // taglio la decisione si gioca su un peso identico fino all'ultima
                            // cifra, e chi calcola in un ordine diverso può cadere dall'altra parte.
                            // Sono pixel dove i due fotogrammi si assomigliano al massimo. Quello
                            // che non deve succedere è che siano tanti.
                            val probe = by + rows / 2
                            val original = IntArray(sbw)
                            System.arraycopy(oldBand, (probe - by) * sbw, original, 0, sbw)
                            val mine = IntArray(sbw)
                            blendRow(probe, mine, BlendRowNotes(snapW, gw))
                            output.setPixels(original, 0, sbw, spanFrom, subRow0 + probe, sbw, 1)
                            var worst = 0
                            var offenders = 0
                            val from = (probe - by) * sbw
                            for (bx in 0 until sbw) {
                                val a = mine[bx]
                                val b = outBand[from + bx]
                                val gap = max(
                                    abs(((a shr 16) and 0xFF) - ((b shr 16) and 0xFF)),
                                    max(
                                        abs(((a shr 8) and 0xFF) - ((b shr 8) and 0xFF)),
                                        abs((a and 0xFF) - (b and 0xFF)),
                                    ),
                                )
                                if (gap > worst) worst = gap
                                if (gap > GPU_BLEND_TOLERANCE) offenders++
                            }
                            gpuNotes += "Autocontrollo fusione ${frame.label}: colore Δmax %d · %d pixel oltre %d su %d"
                                .format(worst, offenders, GPU_BLEND_TOLERANCE, sbw)
                            if (offenders > sbw / GPU_BLEND_OFFENDER_SHARE) {
                                gpuGiveUp(
                                    ("la fusione sulla scheda non dice la stessa cosa della CPU: " +
                                        "%d pixel su %d oltre %d livelli, il peggiore %d")
                                        .format(offenders, sbw, GPU_BLEND_TOLERANCE, worst),
                                )
                                good = false
                                break
                            }
                        }
                        // La prossima fascia parte adesso: la scheda lavora mentre questo filo
                        // legge la sua sorgente e riscrive quella appena finita.
                        val nextAt = by + rows
                        if (nextAt < sbh) {
                            val nextRows = min(bandHeight, sbh - nextAt)
                            readBand(output, oldBands[1 - slot], spanFrom, subRow0 + nextAt, sbw, nextRows)
                            pending = renderBand(1 - slot, nextAt, nextRows)
                        }

                        // E il riporto non c'è: la fascia riletta dalla scheda è già la tela,
                        // alfa opaca compresa, e va sulla bitmap così com'è. La passata di mezzo
                        // che rileggeva e riscriveva tutti i pixel per estrarne il peso costava
                        // più di quanto il disegno sulla scheda avesse fatto risparmiare.
                        writeBand(output, outBand, spanFrom, row, sbw, rows)
                        slot = 1 - slot
                        by += rows
                        doneRows = by
                    }
                }
                blendedOnGpu = good
                withContext(gpu.dispatcher) { gpu.renderer.dropBlend() }
            }
        }
        // Quello che la scheda non ha fatto — tutto, se non c'era; la coda, se si è arresa a
        // metà strada — lo fa la CPU. Si riparte dalla riga dopo l'ultima fascia riuscita:
        // rifare una riga già fusa non sarebbe innocuo come rifare una riga già dipinta,
        // perché la correzione si applicherebbe due volte sullo stesso pixel.
        if (!blendedOnGpu) parallelRows(
            subRow0 + doneRows, sbh - doneRows, spanWidth,
            scratch = { BlendRowNotes(snapW, gw) },
        ) { r, rowPixels, notes ->
            blendRow(doneRows + r, rowPixels, notes)
        }
        blendApplyMillis += System.currentTimeMillis() - applyStartedAt
        blendApplyCpuMillis += coreMillis() - blendApplyCpuAt
        // La scala della fusione nel log, e chi l'ha materialmente fatta: quando un
        // fotogramma ci mette ottantatré secondi invece di sei, la prima cosa da sapere è se
        // ha lavorato a una scala diversa dagli altri, o su una strada diversa, o se era il
        // telefono a essere occupato altrove.
        val come = "fusione a 1/%d su %s".format(s, if (blendedOnGpu) "GPU" else "CPU")

        // Cosa ha visto il fuoco. È la riga che mancava: senza, non si sa se il confine non
        // si è spostato perché le due foto erano nitide uguale o perché la misura non vede
        // niente — e sono due difetti opposti, con due cure opposte.
        val spostate = if (focusShared > 0) {
            " · %.0f%% della sovrapposizione cambia padrone".format(100f * focusMoved / focusShared)
        } else {
            ""
        }
        val fuoco = if (!tuning.focusAwareSeam) {
            ""
        } else if (max(meanNewFocus, meanOldFocus) < FOCUS_MIN_CONTRAST) {
            " · fuoco: niente da misurare (contrasto %.3f e %.3f, serve %.3f)".format(
                meanNewFocus, meanOldFocus, FOCUS_MIN_CONTRAST,
            )
        } else if (abs(focusAdvantage) < FOCUS_CLEAR_ADVANTAGE) {
            " · fuoco: nitide uguale (%+.0f%%, serve %.0f%%; contrasto %.3f contro %.3f)%s".format(
                focusAdvantage * 100, FOCUS_CLEAR_ADVANTAGE * 100,
                meanNewFocus, meanOldFocus, spostate,
            )
        } else {
            " · fuoco: %s più nitida del %.0f%% (contrasto %.3f contro %.3f)%s".format(
                if (focusAdvantage > 0f) frame.label else "la tela",
                abs(focusAdvantage) * 100,
                meanNewFocus, meanOldFocus,
                if (spostate.isEmpty()) ", confine spostato" else spostate,
            )
        }
        val onFocus = if (tuning.focusAwareSeam) " e sulla messa a fuoco" else ""
        return when {
            manySided ->
                "confine sul peso$onFocus (vicini su più lati: un taglio solo non basterebbe), $come$fuoco"
            seam == null && tuning.seamMinimalDifference ->
                "taglio a metà strada (la polarità della sovrapposizione non è chiara), $come"
            seam == null -> "taglio a metà strada, $come"
            else -> "taglio sul minimo disaccordo$onFocus, %s, %s%s".format(
                if (seam.vertical) "verticale" else "orizzontale",
                come,
                fuoco,
            )
        }
    }

    /**
     * Legge una fascia di tela con tutti i core, invece che con uno.
     *
     * `getPixels` e `setPixels` sembrano copie e non lo sono: la bitmap tiene l'alfa
     * premoltiplicata, e ogni pixel che entra o esce passa da una conversione. Su una fascia
     * da venticinque milioni di pixel sono cento megabyte in una direzione e cento nell'altra,
     * fatti da un filo solo — ed è esattamente quello che la misura diceva: «riporto a piena
     * risoluzione 7,3 s (1,1 core)».
     *
     * Righe diverse sono pixel diversi: non c'è niente da contendersi, e infatti la pittura
     * per riga fa già così da sempre. Qui la fascia si spartisce in fette e ogni core prende
     * la sua.
     */
    private suspend fun readBand(
        output: Bitmap,
        into: IntArray,
        spanFrom: Int,
        firstRow: Int,
        width: Int,
        rows: Int,
    ) = bandSlices(rows) { r0, count ->
        output.getPixels(into, r0 * width, width, spanFrom, firstRow + r0, width, count)
    }

    private suspend fun writeBand(
        output: Bitmap,
        from: IntArray,
        spanFrom: Int,
        firstRow: Int,
        width: Int,
        rows: Int,
    ) = bandSlices(rows) { r0, count ->
        output.setPixels(from, r0 * width, width, spanFrom, firstRow + r0, width, count)
    }

    private suspend fun bandSlices(rows: Int, slice: (Int, Int) -> Unit) {
        val workers = min(Runtime.getRuntime().availableProcessors(), MAX_STITCH_WORKERS)
        val chunk = ((rows + workers - 1) / workers).coerceAtLeast(BAND_SLICE_MIN_ROWS)
        if (chunk >= rows) {
            slice(0, rows)
            return
        }
        coroutineScope {
            var r0 = 0
            val jobs = mutableListOf<kotlinx.coroutines.Deferred<Unit>>()
            while (r0 < rows) {
                val start = r0
                val count = min(chunk, rows - start)
                jobs += async(Dispatchers.Default) { slice(start, count) }
                r0 += count
            }
            jobs.awaitAll()
        }
    }

    /**
     * Distribuisce le righe su tutti i core, a coppie allineate alla mappa dei possessori.
     *
     * Ogni riga scrive pixel suoi sulla tela, ma due righe adiacenti condividono la riga
     * della mappa dei possessori (che vive a mezza risoluzione): lavorando a coppie
     * allineate alla parità assoluta, ogni lavoratore ha le sue righe di mappa in
     * esclusiva e non serve nessun lucchetto. A ogni lavoratore il suo buffer di riga.
     */
    private suspend fun parallelRows(
        firstAbsoluteRow: Int,
        rowCount: Int,
        bufferSize: Int,
        body: (Int, IntArray) -> Unit,
    ) = parallelRows(firstAbsoluteRow, rowCount, bufferSize, scratch = { }) { r, buffer, _ ->
        body(r, buffer)
    }

    /**
     * Come sopra, ma a ogni lavoratore tocca anche un blocco di appunti tutto suo.
     *
     * Serve a chi, riga per riga, ha bisogno di qualche vettore d'appoggio: allocarlo dentro
     * il corpo vorrebbe dire crearne uno per riga — decine di migliaia per panoramica — e il
     * netturbino che li raccoglie ferma tutti i fili. Creato una volta per lavoratore, non ha
     * bisogno di lucchetti perché nessun altro lo vede.
     */
    private suspend fun <S> parallelRows(
        firstAbsoluteRow: Int,
        rowCount: Int,
        bufferSize: Int,
        scratch: () -> S,
        body: (Int, IntArray, S) -> Unit,
    ) = coroutineScope {
        if (rowCount <= 0) return@coroutineScope
        val workers = min(Runtime.getRuntime().availableProcessors(), MAX_STITCH_WORKERS)
        if (workers <= 1 || rowCount < 8) {
            val buffer = IntArray(bufferSize)
            val notes = scratch()
            for (r in 0 until rowCount) body(r, buffer, notes)
            return@coroutineScope
        }
        val firstPair = firstAbsoluteRow / OWNER_SCALE
        val lastPair = (firstAbsoluteRow + rowCount - 1) / OWNER_SCALE
        val next = java.util.concurrent.atomic.AtomicInteger(firstPair)
        repeat(workers) {
            launch(Dispatchers.Default) {
                val buffer = IntArray(bufferSize)
                val notes = scratch()
                while (true) {
                    val pair = next.getAndIncrement()
                    if (pair > lastPair) break
                    val from = max(pair * OWNER_SCALE, firstAbsoluteRow)
                    val to = min(pair * OWNER_SCALE + OWNER_SCALE - 1, firstAbsoluteRow + rowCount - 1)
                    for (row in from..to) body(row - firstAbsoluteRow, buffer, notes)
                }
            }
        }
    }

    /**
     * Dove passa la giunzione fra il nuovo fotogramma e la tela già dipinta.
     *
     * Il confine è una spezzata: per ogni passo lungo la banda di sovrapposizione, la
     * posizione in cui si scavalca. Fra un passo e il successivo può spostarsi di una cella,
     * quindi il percorso è continuo per costruzione — non ci sono salti che diventerebbero
     * scalini nell'immagine.
     */
    private class Seam(
        /** Vero se la banda è alta e stretta e il taglio scende: una colonna per riga. */
        val vertical: Boolean,
        val boundary: FloatArray,
        /** Da che parte del confine sta il fotogramma nuovo. */
        val newOnHighSide: Boolean,
    ) {
        fun ownsNew(gridX: Float, gridY: Float): Boolean {
            val along = if (vertical) gridY else gridX
            val across = if (vertical) gridX else gridY
            val limit = boundaryAt(along)
            return if (newOnHighSide) across > limit else across < limit
        }

        /** Il confine fra due passi, interpolato: il taglio non fa gradini. */
        private fun boundaryAt(position: Float): Float {
            if (boundary.isEmpty()) return 0f
            val p = position.coerceIn(0f, (boundary.size - 1).toFloat())
            val i0 = p.toInt().coerceIn(0, boundary.size - 1)
            val i1 = min(i0 + 1, boundary.size - 1)
            val f = p - i0
            return boundary[i0] * (1f - f) + boundary[i1] * f
        }
    }

    /**
     * Il percorso di taglio che attraversa la sovrapposizione spendendo il meno possibile.
     *
     * È il cuore di come cuciono i programmi seri (enblend, il motore di Hugin, e lo «spline»
     * di Autopano). L'osservazione è questa: la parallasse non si può togliere — se il gimbal
     * non ruota attorno al centro ottico, vicino e lontano si spostano di diverso, e nessuna
     * rotazione li rimette d'accordo insieme. Ma si può **scegliere dove tagliare**. Se il
     * taglio passa dove le due foto già mostrano la stessa cosa — un muro uniforme, un bordo
     * che in entrambe cade nello stesso posto — allora del disaccordo non resta traccia
     * visibile; se passa in mezzo a un oggetto vicino, quell'oggetto si sdoppia o si tronca.
     *
     * Il costo di una cella è quanto le due immagini discordano lì. La programmazione dinamica
     * trova, fra tutti i percorsi continui che attraversano la banda, quello di costo minimo:
     * ogni passo può spostarsi al più di una cella rispetto al precedente, e si accumula il
     * meglio da dietro. Le celle dove uno dei due non c'è sono proibite per costo, così il
     * percorso resta dentro la sovrapposizione vera.
     */
    /**
     * Il contrasto locale della cella, addolcito su tre per tre.
     *
     * La misura grezza — quanto salta la luce fra due pixel vicini di tela, diviso la luce che
     * c'è — la fa chi ha in mano i pixel veri, dentro il primo giro sulla griglia. Qui resta
     * solo da stendere il risultato su una finestra di tre per tre: un ramo isolato fa
     * schizzare la singola cella, e quello che conta è la nitidezza della **zona**, non del
     * pixel.
     *
     * Non serve sapere quanto una foto sia sfocata, e nemmeno con che obiettivo: serve sapere
     * quale delle due lo è di più nello stesso punto.
     */
    private fun smoothFocus(raw: FloatArray, gw: Int, gh: Int): FloatArray {
        val smooth = FloatArray(gw * gh)
        for (gy in 0 until gh) {
            for (gx in 0 until gw) {
                var sum = 0f
                var count = 0
                for (dy in -1..1) {
                    val y = gy + dy
                    if (y < 0 || y >= gh) continue
                    for (dx in -1..1) {
                        val x = gx + dx
                        if (x < 0 || x >= gw) continue
                        sum += raw[y * gw + x]
                        count++
                    }
                }
                smooth[gy * gw + gx] = if (count > 0) sum / count else 0f
            }
        }
        return smooth
    }

    private fun findSeam(
        difference: FloatArray,
        bothPresent: BooleanArray,
        newWeight: FloatArray,
        oldWeight: FloatArray,
        gw: Int,
        gh: Int,
        /** La nitidezza dei due contendenti, quando la si è misurata. */
        focusNew: FloatArray? = null,
        focusOld: FloatArray? = null,
    ): Seam? {
        var shared = 0
        for (present in bothPresent) if (present) shared++
        if (shared < SEAM_MIN_CELLS) return null

        // Il taglio attraversa la banda per il verso lungo: fra due foto affiancate la
        // sovrapposizione è una striscia alta e stretta, e il taglio scende dall'alto in basso.
        val vertical = gh >= gw
        val steps = if (vertical) gh else gw
        val choices = if (vertical) gw else gh
        if (steps < 2 || choices < 2) return null

        // Da che parte sta il nuovo, e se la domanda ha una risposta sola.
        //
        // Il segnale è quanto il vantaggio del nuovo sulla tela — la differenza dei pesi di
        // sfumatura — cresce spostandosi lungo la banda. Se cresce, il nuovo sta dalla parte
        // alta; se cala, dalla parte bassa. È una covarianza, e la sua forza dice anche
        // quanto fidarsi: quando la sovrapposizione è su **due** lati (l'ultimo scatto di un
        // giro che si richiude, o una griglia dove il fotogramma tocca il vicino di fianco e
        // quello sopra) il nuovo domina in mezzo e la tela alle due estremità — la covarianza
        // si annulla, e vuol dire che un taglio solo non può separarli. Lì si torna alla
        // mediana geometrica, che quel caso lo gestisce da sempre.
        var cells = 0
        var meanAcross = 0f
        for (gy in 0 until gh) {
            for (gx in 0 until gw) {
                if (!bothPresent[gy * gw + gx]) continue
                meanAcross += (if (vertical) gx else gy).toFloat()
                cells++
            }
        }
        if (cells == 0) return null
        meanAcross /= cells
        var covariance = 0f
        var strength = 0f
        for (gy in 0 until gh) {
            for (gx in 0 until gw) {
                val g = gy * gw + gx
                if (!bothPresent[g]) continue
                val across = (if (vertical) gx else gy).toFloat() - meanAcross
                val advantage = newWeight[g] - oldWeight[g]
                covariance += advantage * across
                strength += abs(advantage) * abs(across)
            }
        }
        if (strength <= 0f || abs(covariance) / strength < SEAM_MIN_POLARITY) return null
        val newOnHighSide = covariance > 0f

        val cost = FloatArray(steps * choices)
        for (step in 0 until steps) {
            for (k in 0 until choices) {
                val g = if (vertical) step * gw + k else k * gw + step
                cost[step * choices + k] = if (bothPresent[g]) difference[g] else SEAM_FORBIDDEN
            }
        }

        // La messa a fuoco, quando la si guarda.
        //
        // Fin qui il costo di un taglio era solo «quanto le due foto discordano **qui**»: una
        // domanda sul punto, che non sa niente di cosa succede ai due lati. La nitidezza è una
        // domanda sulla **zona** — chi si prende quel pezzo di sovrapposizione — e quindi non
        // può essere un costo per cella: va contata come somma su tutto quello che il taglio
        // lascia da una parte e dall'altra.
        //
        // Per fortuna quella somma si calcola in un colpo solo con le somme progressive: per
        // ogni passo si scorre la banda una volta, e per ogni possibile posizione del taglio
        // il conto è una sottrazione. Costa quanto quello che c'era prima.
        //
        // Il conto: dare una cella alla foto meno nitida costa la differenza di nitidezza.
        // Dove le due sono uguali — un cielo liscio, un muro — non costa niente e il taglio
        // resta libero di seguire il minimo disaccordo, che è la cosa giusta.
        if (focusNew != null && focusOld != null) {
            var meanDifference = 0f
            var counted = 0
            var meanPenalty = 0f
            for (g in 0 until gw * gh) {
                if (!bothPresent[g]) continue
                meanDifference += difference[g]
                meanPenalty += abs(focusNew[g] - focusOld[g])
                counted++
            }
            if (counted > 0 && meanPenalty > 0f) {
                meanDifference /= counted
                meanPenalty /= counted
                // Le due grandezze non hanno la stessa unità: una è colore, l'altra contrasto.
                // Si mettono in scala sui rispettivi valori medi, così il peso è un numero
                // puro e vale lo stesso su una panoramica scura e su una in pieno sole.
                val scale = FOCUS_SEAM_STRENGTH * tuning.focusStrength * meanDifference / meanPenalty
                // Due somme progressive per passo: quanto costa dare una cella al nuovo, e
                // quanto costa darla alla tela. Il resto è una sottrazione per ogni possibile
                // posizione del taglio.
                val toNew = FloatArray(choices + 1)
                val toOld = FloatArray(choices + 1)
                for (step in 0 until steps) {
                    for (j in 0 until choices) {
                        val g = if (vertical) step * gw + j else j * gw + step
                        val here = bothPresent[g]
                        toNew[j + 1] = toNew[j] + if (here) max(0f, focusOld[g] - focusNew[g]) else 0f
                        toOld[j + 1] = toOld[j] + if (here) max(0f, focusNew[g] - focusOld[g]) else 0f
                    }
                    val allToNew = toNew[choices]
                    val allToOld = toOld[choices]
                    for (k in 0 until choices) {
                        // Un taglio in k spartisce la banda: da una parte il nuovo, dall'altra
                        // quello che c'era. Il costo è la nitidezza che si butta via.
                        val loss = if (newOnHighSide) {
                            toOld[k] + (allToNew - toNew[k])
                        } else {
                            toNew[k + 1] + (allToOld - toOld[k + 1])
                        }
                        cost[step * choices + k] += scale * loss / choices
                    }
                }
            }
        }

        // La somma in doppia precisione: su una banda lunga migliaia di passi, le celle
        // proibite accumulano milioni e in virgola semplice le differenze di colore — che
        // sono l'unica cosa che conta — si perderebbero nell'arrotondamento.
        val best = DoubleArray(steps * choices)
        val cameFrom = IntArray(steps * choices)
        for (k in 0 until choices) best[k] = cost[k].toDouble()
        for (step in 1 until steps) {
            val previous = (step - 1) * choices
            val current = step * choices
            for (k in 0 until choices) {
                var cheapest = Double.MAX_VALUE
                var chosen = k
                for (delta in -1..1) {
                    val previousK = k + delta
                    if (previousK < 0 || previousK >= choices) continue
                    val value = best[previous + previousK]
                    if (value < cheapest) {
                        cheapest = value
                        chosen = previousK
                    }
                }
                best[current + k] = cost[current + k] + cheapest
                cameFrom[current + k] = chosen
            }
        }

        var end = 0
        var cheapest = Double.MAX_VALUE
        val lastStep = (steps - 1) * choices
        for (k in 0 until choices) {
            if (best[lastStep + k] < cheapest) {
                cheapest = best[lastStep + k]
                end = k
            }
        }
        val boundary = FloatArray(steps)
        var k = end
        for (step in steps - 1 downTo 0) {
            boundary[step] = k.toFloat()
            k = cameFrom[step * choices + k]
        }
        return Seam(vertical, boundary, newOnHighSide)
    }

    /** Il canale del montaggio netto più la correzione multibanda letta dalla griglia. */
    private fun correctedChannel(
        hard: Int,
        shift: Int,
        /** La correzione di questo canale, già tagliata sulla riga da [rowSlice]. */
        slice: FloatArray,
        gridWidth: Int,
        gx: Float,
        /** Quanto vale la correzione qui: uno dentro, zero sul bordo della sotto-finestra. */
        weight: Float,
    ): Int = (((hard shr shift) and 0xFF) + weight * lineAt(slice, gridWidth, gx))
        .roundToInt()
        .coerceIn(0, 255)

    /**
     * Uno dentro, zero sul bordo: la rampa che spegne la correzione ai margini.
     *
     * Il coseno rialzato invece di una rampa dritta perché una rampa lineare lascia due
     * spigoli — la derivata salta all'inizio e alla fine — e l'occhio quegli spigoli li
     * trova: è lo stesso motivo per cui la sfumatura dei fotogrammi è al quadrato e non
     * lineare.
     */
    private fun edgeFade(position: Int, span: Int): Float {
        if (span <= 2) return 1f
        val margin = min(BLEND_CONTEXT_PX, span / 2)
        if (margin <= 0) return 1f
        val distance = min(position, span - 1 - position)
        if (distance >= margin) return 1f
        val t = (distance + 0.5f) / margin
        return 0.5f - 0.5f * cos(t * PI_FLOAT)
    }

    /**
     * Una griglia ridotta interpolata *in verticale* su una riga sola.
     *
     * L'interpolazione bilineare è separabile: prima in verticale, poi in orizzontale, dà
     * esattamente lo stesso numero. Ma la riga a piena risoluzione tiene fissa la coordinata
     * verticale per tutti i suoi pixel, quindi metà del conto è la stessa per seimila pixel
     * di fila — e soprattutto le letture cambiano natura. Fatta a ogni pixel, la bilineare
     * pesca quattro valori sparsi in griglie che insieme fanno quaranta megabyte: a quel
     * punto non conta l'aritmetica, contano le cache che mancano il bersaglio. Tagliata
     * prima la riga, resta un'interpolazione lineare su qualche migliaio di float che stanno
     * tutti nella cache più vicina.
     */
    private fun rowSlice(grid: FloatArray, gridWidth: Int, gridHeight: Int, y: Float, into: FloatArray) {
        val cy = y.coerceIn(0f, (gridHeight - 1).toFloat())
        val y0 = cy.toInt()
        val y1 = min(y0 + 1, gridHeight - 1)
        val ty = cy - y0
        val from0 = y0 * gridWidth
        val from1 = y1 * gridWidth
        for (x in 0 until gridWidth) {
            into[x] = grid[from0 + x] * (1f - ty) + grid[from1 + x] * ty
        }
    }

    /** Il valore di una riga tagliata da [rowSlice], alla coordinata orizzontale voluta. */
    private fun lineAt(slice: FloatArray, width: Int, x: Float): Float {
        val cx = x.coerceIn(0f, (width - 1).toFloat())
        val x0 = cx.toInt()
        val x1 = min(x0 + 1, width - 1)
        val tx = cx - x0
        return slice[x0] * (1f - tx) + slice[x1] * tx
    }

    /** Interpolazione bilineare su una griglia ridotta, ai bordi si ferma. */
    private fun bilinearGrid(grid: FloatArray, gridWidth: Int, gridHeight: Int, x: Float, y: Float): Float {
        val cx = x.coerceIn(0f, (gridWidth - 1).toFloat())
        val cy = y.coerceIn(0f, (gridHeight - 1).toFloat())
        val x0 = cx.toInt()
        val y0 = cy.toInt()
        val x1 = min(x0 + 1, gridWidth - 1)
        val y1 = min(y0 + 1, gridHeight - 1)
        val tx = cx - x0
        val ty = cy - y0
        val top = grid[y0 * gridWidth + x0] * (1f - tx) + grid[y0 * gridWidth + x1] * tx
        val bottom = grid[y1 * gridWidth + x0] * (1f - tx) + grid[y1 * gridWidth + x1] * tx
        return top * (1f - ty) + bottom * ty
    }

    /** L'indice nella mappa dei possessori, tenuta a mezza risoluzione per pesare la metà². */
    private fun ownerIndex(canvasWidth: Int, row: Int, col: Int): Int {
        val ownerWidth = (canvasWidth + OWNER_SCALE - 1) / OWNER_SCALE
        return (row / OWNER_SCALE) * ownerWidth + (col / OWNER_SCALE)
    }

    /**
     * Riempie i punti non validi con il colore valido più vicino sulla riga (e poi sulla
     * colonna, per le righe completamente vuote). Non è interpolazione: copia il vicino, e
     * serve solo a non far entrare il nero fuori campo nelle bande larghe della fusione.
     */
    private fun fillHoles(colors: IntArray, valid: BooleanArray, width: Int, height: Int) {
        val filled = BooleanArray(colors.size)
        for (y in 0 until height) {
            val base = y * width
            var last = -1
            for (x in 0 until width) {
                val i = base + x
                if (valid[i]) {
                    last = colors[i]
                    filled[i] = true
                } else if (last >= 0) {
                    colors[i] = last
                    filled[i] = true
                }
            }
            last = -1
            for (x in width - 1 downTo 0) {
                val i = base + x
                if (valid[i]) last = colors[i]
                else if (!filled[i] && last >= 0) {
                    colors[i] = last
                    filled[i] = true
                }
            }
        }
        // Le righe senza nemmeno un punto valido prendono dalla riga piena sopra o sotto.
        for (x in 0 until width) {
            var last = -1
            for (y in 0 until height) {
                val i = y * width + x
                if (filled[i]) last = colors[i] else if (last >= 0) { colors[i] = last; filled[i] = true }
            }
            last = -1
            for (y in height - 1 downTo 0) {
                val i = y * width + x
                if (filled[i]) last = colors[i] else if (last >= 0) { colors[i] = last; filled[i] = true }
            }
        }
    }

    /**
     * Ritaglia il nero ai bordi tenendo la parte visibile più grande possibile.
     *
     * La copertura vera di una panoramica non è mai rettangolare: fotogrammi corretti in
     * altezza lasciano cunei neri in alto e in basso, e i bordi proiettati sono stirati. Si
     * rosicchia dal lato che ha più nero, un filo alla volta, finché ogni lato del rettangolo
     * è quasi pulito. Non è il rettangolo massimo teorico, ma gli somiglia, e non taglia mai
     * il centro.
     *
     * **Il nero non sta solo alle due estremità della riga.** La versione precedente contava
     * la corsa di nero da sinistra e quella da destra, e si fermava lì: su una fila sola di
     * scatti è giusto, perché il nero è per costruzione ai due capi. Su una griglia no. In
     * equirettangolare il bordo alto di uno scatto inclinato si incurva, e fra la cima di una
     * foto e la cima della vicina resta una **festonatura** nera in mezzo alla riga: un nero
     * che non tocca né il capo sinistro né il destro, e che quel conto non vedeva. La riga
     * risultava pulita, il ritaglio si fermava subito, e la panoramica usciva col merletto
     * nero in cima. Ora si contano tutti i pixel neri della riga, ovunque stiano.
     *
     * Il conto si fa su una griglia a passo [CROP_CELL] — otto pixel su una tela da
     * tredicimila non cambiano dove cade il taglio, e permettono di tenere le somme parziali
     * in memoria e di rispondere «quanto nero c'è in questo rettangolo» in un colpo solo,
     * invece di riscandire la tela a ogni filo rosicchiato.
     *
     * Sulle tele che chiudono il giro le colonne non si toccano: destra e sinistra sono lo
     * stesso meridiano, e ritagliarle romperebbe la continuità.
     */
    private suspend fun cropBlackEdges(bitmap: Bitmap, allowColumns: Boolean): Bitmap = coroutineScope {
        val width = bitmap.width
        val height = bitmap.height
        val dw = (width + CROP_CELL - 1) / CROP_CELL
        val dh = (height + CROP_CELL - 1) / CROP_CELL
        if (dw < 4 || dh < 4) return@coroutineScope bitmap
        val black = IntArray(dw * dh)
        // La scansione guarda ogni pixel della tela: su una panoramica da sessanta megapixel,
        // in fila, sono secondi buttati su un core solo mentre gli altri sette guardano. Le
        // fasce sono multiple della cella, così due lavoratori non scrivono mai nella stessa
        // casella e non serve nessun lucchetto.
        val workers = min(Runtime.getRuntime().availableProcessors(), MAX_STITCH_WORKERS)
        val band = ((((height + workers - 1) / workers + CROP_CELL - 1) / CROP_CELL) * CROP_CELL)
            .coerceAtLeast(CROP_CELL)
        (0 until height step band).map { start ->
            async(Dispatchers.Default) {
                val row = IntArray(width)
                for (y in start until min(start + band, height)) {
                    bitmap.getPixels(row, 0, width, 0, y, width, 1)
                    val into = (y / CROP_CELL) * dw
                    for (x in 0 until width) {
                        if (row[x] == EMPTY_PIXEL) black[into + x / CROP_CELL]++
                    }
                }
            }
        }.awaitAll()

        // Somme parziali in due dimensioni: da qui il nero di un rettangolo qualsiasi costa
        // quattro letture, e il giro che rosicchia può guardare tutti e quattro i lati a ogni
        // passo senza ricontare niente.
        val stride = dw + 1
        val sums = IntArray(stride * (dh + 1))
        for (dy in 0 until dh) {
            var run = 0
            for (dx in 0 until dw) {
                run += black[dy * dw + dx]
                sums[(dy + 1) * stride + dx + 1] = sums[dy * stride + dx + 1] + run
            }
        }

        /** Il nero dentro il rettangolo di celle [x0, x1) × [y0, y1). */
        fun blackIn(x0: Int, y0: Int, x1: Int, y1: Int): Int =
            sums[y1 * stride + x1] - sums[y0 * stride + x1] - sums[y1 * stride + x0] + sums[y0 * stride + x0]

        // I pixel veri coperti da una fascia di celle: l'ultima cella per lato è più corta, e
        // dividere per la larghezza nominale farebbe sembrare il bordo più pulito di quanto è.
        fun pixelsWide(x0: Int, x1: Int): Int = min(width, x1 * CROP_CELL) - x0 * CROP_CELL
        fun pixelsTall(y0: Int, y1: Int): Int = min(height, y1 * CROP_CELL) - y0 * CROP_CELL

        var top = 0
        var bottom = dh
        var left = 0
        var right = dw
        val minCols = (dw * MIN_CROP_KEEP).toInt().coerceAtLeast(1)
        val minRows = (dh * MIN_CROP_KEEP).toInt().coerceAtLeast(1)

        while (true) {
            var worst = EDGE_EMPTY_TOLERANCE
            var side = -1
            val wide = pixelsWide(left, right)
            val tall = pixelsTall(top, bottom)
            if (wide <= 0 || tall <= 0) break
            if (bottom - top > minRows) {
                val up = blackIn(left, top, right, top + 1).toFloat() /
                    (wide * pixelsTall(top, top + 1)).coerceAtLeast(1)
                if (up > worst) { worst = up; side = 0 }
                val down = blackIn(left, bottom - 1, right, bottom).toFloat() /
                    (wide * pixelsTall(bottom - 1, bottom)).coerceAtLeast(1)
                if (down > worst) { worst = down; side = 1 }
            }
            if (allowColumns && right - left > minCols) {
                val here = blackIn(left, top, left + 1, bottom).toFloat() /
                    (tall * pixelsWide(left, left + 1)).coerceAtLeast(1)
                if (here > worst) { worst = here; side = 2 }
                val there = blackIn(right - 1, top, right, bottom).toFloat() /
                    (tall * pixelsWide(right - 1, right)).coerceAtLeast(1)
                if (there > worst) { worst = there; side = 3 }
            }
            when (side) {
                0 -> top++
                1 -> bottom--
                2 -> left++
                3 -> right--
                else -> break
            }
        }

        val x0 = left * CROP_CELL
        val y0 = top * CROP_CELL
        val x1 = min(width, right * CROP_CELL)
        val y1 = min(height, bottom * CROP_CELL)
        if (x0 == 0 && y0 == 0 && x1 == width && y1 == height) return@coroutineScope bitmap
        if (x1 - x0 < 16 || y1 - y0 < 16) return@coroutineScope bitmap
        // Quanto nero è rimasto: se il ritaglio si è fermato sul limite del «mai più di metà»
        // il merletto c'è ancora, ed è meglio dirlo che lasciarlo scoprire dal vivo.
        lastCropBlackShare = blackIn(left, top, right, bottom).toFloat() /
            (pixelsWide(left, right).toLong() * pixelsTall(top, bottom)).coerceAtLeast(1L)
        val cropped = Bitmap.createBitmap(bitmap, x0, y0, x1 - x0, y1 - y0)
        bitmap.recycle()
        cropped
    }

    /** Legge un ritaglio che può avvolgersi oltre il bordo destro della tela. */
    private fun readRegion(bitmap: Bitmap, columns: IntArray, row0: Int, bw: Int, bh: Int, out: IntArray) {
        val rowPixels = IntArray(bitmap.width)
        for (by in 0 until bh) {
            bitmap.getPixels(rowPixels, 0, bitmap.width, 0, row0 + by, bitmap.width, 1)
            for (bx in 0 until bw) out[by * bw + bx] = rowPixels[columns[bx]]
        }
    }

    /** Scrive un ritaglio che può avvolgersi oltre il bordo destro della tela. */
    private fun writeRegion(bitmap: Bitmap, columns: IntArray, row0: Int, bw: Int, bh: Int, data: IntArray) {
        val rowPixels = IntArray(bitmap.width)
        for (by in 0 until bh) {
            bitmap.getPixels(rowPixels, 0, bitmap.width, 0, row0 + by, bitmap.width, 1)
            for (bx in 0 until bw) rowPixels[columns[bx]] = data[by * bw + bx]
            bitmap.setPixels(rowPixels, 0, bitmap.width, 0, row0 + by, bitmap.width, 1)
        }
    }

    /**
     * Chiude il buco sotto, dove il gimbal non arriva.
     *
     * Sotto una certa inclinazione non c'è più corsa: il tilt si ferma, e quello che sta sotto
     * la camera non viene fotografato da nessuno scatto. In una panoramica normale non importa,
     * perché quella zona è fuori inquadratura; in uno scatto sferico è il pavimento, ed è il
     * primo posto dove guarda chi apre l'immagine in un visore.
     *
     * Quello che si mette lì non è misurato: è inventato, e va detto. Il criterio è che sembri
     * la continuazione di quello che c'è sopra invece di un buco nero. Ogni colonna eredita il
     * colore dell'ultimo pixel buono che ha sopra, e più si scende più quel colore si mescola
     * con la media dell'intero anello: al polo tutte le colonne convergono sullo stesso colore,
     * che è l'unica cosa geometricamente sensata — un polo è un punto solo, e non può avere
     * trecento colori diversi. Senza quella convergenza si otterrebbe una raggiera, che è
     * proprio l'artefatto che si riconosce a colpo d'occhio nelle panoramiche rattoppate male.
     *
     * Restituisce quante righe ha inventato, così il rapporto può dirlo invece di far finta che
     * la sfera fosse completa.
     */
    private fun fillNadirHole(bitmap: Bitmap): Int {
        val width = bitmap.width
        val height = bitmap.height
        val row = IntArray(width)

        // L'ultima riga piena è il bordo del buco: sotto, si inventa.
        var boundary = -1
        for (y in height - 1 downTo 0) {
            bitmap.getPixels(row, 0, width, 0, y, width, 1)
            if (row.count { it == EMPTY_PIXEL } <= width * MAX_EMPTY_FRACTION) {
                boundary = y
                break
            }
        }
        if (boundary < 0 || boundary >= height - 1) return 0

        bitmap.getPixels(row, 0, width, 0, boundary, width, 1)
        val ring = row.copyOf()
        var r = 0L
        var g = 0L
        var b = 0L
        var counted = 0
        ring.forEach { color ->
            if (color == EMPTY_PIXEL) return@forEach
            r += (color shr 16) and 0xFF
            g += (color shr 8) and 0xFF
            b += color and 0xFF
            counted++
        }
        if (counted == 0) return 0
        val meanR = (r / counted).toInt()
        val meanG = (g / counted).toInt()
        val meanB = (b / counted).toInt()

        val patched = height - 1 - boundary
        for (y in boundary + 1 until height) {
            // Verso il fondo il colore della colonna cede il posto alla media dell'anello.
            val toward = ((y - boundary).toFloat() / patched).coerceIn(0f, 1f)
            for (x in 0 until width) {
                val source = ring[x].takeIf { it != EMPTY_PIXEL } ?: EMPTY_PIXEL
                val sr = if (source == EMPTY_PIXEL) meanR else (source shr 16) and 0xFF
                val sg = if (source == EMPTY_PIXEL) meanG else (source shr 8) and 0xFF
                val sb = if (source == EMPTY_PIXEL) meanB else source and 0xFF
                val mixR = (sr + (meanR - sr) * toward).roundToInt().coerceIn(0, 255)
                val mixG = (sg + (meanG - sg) * toward).roundToInt().coerceIn(0, 255)
                val mixB = (sb + (meanB - sb) * toward).roundToInt().coerceIn(0, 255)
                row[x] = (0xFF shl 24) or (mixR shl 16) or (mixG shl 8) or mixB
            }
            bitmap.setPixels(row, 0, width, 0, y, width, 1)
        }
        return patched
    }

    /**
     * Il fattore di luminosità di ogni fotogramma, riferito al primo.
     *
     * A esposizione automatica due scatti dello stesso posto non hanno la stessa luminosità: la
     * camera rimisura fra uno e l'altro, e su una panoramica che va dal cielo all'ombra la
     * differenza è netta. Ogni fotogramma si confronta con il primo sulla loro sovrapposizione,
     * e chi non tocca il primo eredita il fattore del vicino da cui è stato allineato — così la
     * correzione si propaga lungo la catena invece di fermarsi al primo anello.
     */
    private fun exposureGains(
        frames: List<Frame>,
        placements: List<FramePlacement>,
        lens: PinholeLens,
        canvas: PanoramaCanvas,
        aligned: BooleanArray,
    ): FloatArray {
        val gains = FloatArray(frames.size) { 1f }
        for (index in 1 until frames.size) {
            // Anche i fotogrammi non allineati entrano nella catena: il loro guadagno è una
            // stima su angoli ipotizzati — meno precisa, e il tetto della catena la tiene a
            // freno — ma lasciarli a 1.0 li faceva spiccare come una pezza di un altro
            // colore proprio dove l'unione era già zoppa. Misurato dal vivo: la foto «resta
            // dov'era» usciva visibilmente più chiara del resto.

            val anchorIndex = (0 until index).minByOrNull {
                angularDistance(
                    placements[it].effectivePan,
                    placements[it].effectiveTilt,
                    placements[index].effectivePan,
                    placements[index].effectiveTilt,
                )
            } ?: continue
            val samples = overlapSamples(placements[index], placements[anchorIndex], lens)
            if (samples.size < MIN_OVERLAP_SAMPLES) {
                gains[index] = gains[anchorIndex]
                continue
            }
            var movingSum = 0f
            var fixedSum = 0f
            var counted = 0
            samples.forEach { sample ->
                val lon = sample[0]
                val lat = sample[1]
                val m = projectToFrame(lon, lat, placements[index], lens)
                val f = projectToFrame(lon, lat, placements[anchorIndex], lens)
                if (!m.inside || !f.inside) return@forEach
                movingSum += luma(frames[index].bitmap.getPixel(m.x.toInt(), m.y.toInt()))
                fixedSum += luma(frames[anchorIndex].bitmap.getPixel(f.x.toInt(), f.y.toInt()))
                counted++
            }
            gains[index] = if (counted < MIN_OVERLAP_SAMPLES) {
                gains[anchorIndex]
            } else {
                // Il tetto vale anche sulla catena: ogni anello è limitato, ma i limiti si
                // moltiplicano, e dieci fotogrammi possono scurire l'ultimo del trenta per
                // cento un passo alla volta.
                (gains[anchorIndex] * exposureGain(fixedSum / counted, movingSum / counted))
                    .coerceIn(MIN_CHAIN_GAIN, MAX_CHAIN_GAIN)
            }
        }
        return gains
    }

    /**
     * Il colore di un punto del fotogramma: dall'originale a piena risoluzione quando è
     * aperto, altrimenti dalla copia di lavoro. Le coordinate arrivano nello spazio della
     * copia di lavoro e si riportano all'originale con la sua scala.
     */
    private fun sampleColor(frame: Frame, source: SourceBlock?, x: Float, y: Float): Int =
        if (source == null) {
            sample(frame, x, y)
        } else {
            source.sample(x * frame.fullScaleX, y * frame.fullScaleY)
        }



    /** Colore interpolato fra i quattro pixel attorno: senza, i bordi diventano una scaletta. */
    private fun sample(frame: Frame, x: Float, y: Float): Int {
        val x0 = x.toInt().coerceIn(0, frame.width - 1)
        val y0 = y.toInt().coerceIn(0, frame.height - 1)
        val x1 = (x0 + 1).coerceAtMost(frame.width - 1)
        val y1 = (y0 + 1).coerceAtMost(frame.height - 1)
        val fx = x - x0
        val fy = y - y0
        return bilinearQuad(
            frame.pixels[y0 * frame.width + x0],
            frame.pixels[y0 * frame.width + x1],
            frame.pixels[y1 * frame.width + x0],
            frame.pixels[y1 * frame.width + x1],
            fx,
            fy,
        )
    }

    /** L'orizzonte visto in un fotogramma: dove passa al centro, e quanto pende. */
    private class HorizonLine(val pitchDegrees: Float, val rollDegrees: Float, val agreement: Float)

    /** La riga in cui il gimbal dice che dovrebbe passare l'orizzonte, per questa inclinazione. */
    private fun horizonRowFor(tiltDegrees: Float, lens: PinholeLens, height: Int): Float =
        height / 2f + lens.focalPixels * tan(tiltDegrees.coerceIn(-80f, 80f).toRadians())

    /**
     * L'orizzonte del mare, cercato dove il gimbal dice che dovrebbe stare.
     *
     * Questo pezzo decide se il mare esce dritto, ed è stato riscritto tre volte. Le due
     * scelte che lo fanno funzionare sono tutte e due contro l'istinto, e le ho trovate solo
     * misurando: sulle nove foto della spiaggia la versione precedente trovava l'orizzonte in
     * **una** foto su nove, e questa lo trova dove c'è, con il 100% delle colonne d'accordo.
     *
     * La prima: non si guarda in tutta la foto, ma in una fascia stretta attorno alla riga
     * prevista. Dove sta l'orizzonte lo sappiamo già — l'inclinazione ce l'ha detta il gimbal
     * — e quello che manca è solo il piccolo scarto. Frugando ovunque si finiva sempre sulla
     * riva: sassi scuri sotto la schiuma bianca, che come stacco è molto più forte del mare.
     *
     * La seconda: dentro la fascia non si prende lo stacco più forte, ma il **primo**
     * scendendo dal cielo. Sopra l'orizzonte non c'è altro che nuvole, e una nuvola non fa un
     * salto di cinquanta livelli su dodici righe; sotto invece c'è la risacca, che lo fa e lo
     * vince ogni volta. Il primo che passa la soglia è l'orizzonte; il più forte è l'onda.
     *
     * Il resto è una retta a maggioranza: due colonne sorteggiate — e lontane fra loro, se no
     * la pendenza è un'opinione — la definiscono, e vince quella che ne accontenta di più. Le
     * colonne prese su un ramo cadono ognuna per conto suo e non fanno maggioranza. Poi i
     * minimi quadrati sulle sole concordi, che è la retta buona.
     *
     * Escono due numeri invece di uno: dove passa al centro, cioè il beccheggio, e quanto
     * pende, cioè il rollio. Chiedere un'altezza sola, com'era prima, non poteva funzionare:
     * se la base non è in bolla l'orizzonte nella foto è *inclinato*, e le colonne non possono
     * essere d'accordo su un'altezza. Sono d'accordo su una retta.
     */
    private fun estimateHorizon(frame: Frame, lens: PinholeLens, expectedRow: Float): HorizonLine? {
        val gray = frame.gray
        val width = frame.width
        val height = frame.height
        if (width < 32 || height < 32) return null
        val half = (lens.focalPixels * tan(HORIZON_WINDOW_DEGREES.toRadians())).toInt()
        val centre = expectedRow.roundToInt()
        val top = max(HORIZON_SPAN, centre - half)
        val bottom = min(height - HORIZON_SPAN - 1, centre + half)
        if (bottom - top < 16) return null

        val xs = ArrayList<Float>()
        val ys = ArrayList<Float>()
        var sampled = 0
        val span = HORIZON_SPAN.toFloat()
        var column = 0
        while (column < width) {
            sampled++
            // Le due finestre — qualche riga sopra e qualche riga sotto — scorrono insieme
            // alla riga esaminata: una somma tenuta viva costa due letture per riga invece di
            // dodici, e la fascia è alta centinaia di righe.
            var above = 0f
            var below = 0f
            for (k in 1..HORIZON_SPAN) {
                above += gray.luminance((top - k) * width + column)
                below += gray.luminance((top + k) * width + column)
            }
            var row = top
            while (row < bottom) {
                if ((above - below) / span >= HORIZON_MIN_CONTRAST) {
                    xs += column.toFloat()
                    ys += row.toFloat()
                    break
                }
                above += gray.luminance(row * width + column) -
                    gray.luminance((row - HORIZON_SPAN) * width + column)
                below += gray.luminance((row + 1 + HORIZON_SPAN) * width + column) -
                    gray.luminance((row + 1) * width + column)
                row++
            }
            column += HORIZON_COLUMN_STEP
        }
        if (xs.size < sampled * HORIZON_MIN_FOUND || xs.size < HORIZON_MIN_COLUMNS) return null

        // Il sorteggio ha un seme fisso: la stessa panoramica unita due volte deve dare lo
        // stesso risultato, altrimenti non si può nemmeno confrontare una versione con l'altra.
        val random = java.util.Random(HORIZON_SEED)
        val tolerance = height * HORIZON_INLIER_FRACTION
        val minSpread = width * HORIZON_MIN_SPREAD
        var bestCount = 0
        var bestSlope = 0f
        var bestIntercept = 0f
        repeat(HORIZON_ROUNDS) {
            val i = random.nextInt(xs.size)
            val j = random.nextInt(xs.size)
            if (abs(xs[i] - xs[j]) < minSpread) return@repeat
            val slope = (ys[j] - ys[i]) / (xs[j] - xs[i])
            val intercept = ys[i] - slope * xs[i]
            var count = 0
            for (k in xs.indices) {
                if (abs(ys[k] - (slope * xs[k] + intercept)) <= tolerance) count++
            }
            if (count > bestCount) {
                bestCount = count
                bestSlope = slope
                bestIntercept = intercept
            }
        }
        if (bestCount < xs.size * HORIZON_MIN_AGREEMENT) return null

        var slope = bestSlope
        var intercept = bestIntercept
        var kept = 0
        repeat(3) {
            var sumX = 0.0
            var sumY = 0.0
            var sumXX = 0.0
            var sumXY = 0.0
            var inside = 0
            for (k in xs.indices) {
                if (abs(ys[k] - (slope * xs[k] + intercept)) > tolerance) continue
                val x = xs[k].toDouble()
                val y = ys[k].toDouble()
                sumX += x
                sumY += y
                sumXX += x * x
                sumXY += x * y
                inside++
            }
            if (inside < HORIZON_MIN_COLUMNS) return@repeat
            val denominator = inside * sumXX - sumX * sumX
            if (abs(denominator) < 1e-6) return@repeat
            slope = ((inside * sumXY - sumX * sumY) / denominator).toFloat()
            intercept = ((sumY - slope * sumX) / inside).toFloat()
            kept = inside
        }
        if (kept < HORIZON_MIN_COLUMNS) return null

        val centreRow = slope * (width / 2f) + intercept
        val pitch = atan((centreRow - height / 2f) / lens.focalPixels).toDegrees()
        val roll = atan(slope).toDegrees()
        if (abs(pitch) > MAX_CAMERA_PITCH_DEGREES || abs(roll) > MAX_HORIZON_ROLL_DEGREES) return null
        return HorizonLine(pitch, roll, kept.toFloat() / xs.size)
    }


    private fun luma(color: Int): Float =
        0.299f * ((color shr 16) and 0xFF) + 0.587f * ((color shr 8) and 0xFF) + 0.114f * (color and 0xFF)

    private companion object {
        /** Lato lungo di lavoro degli scatti: oltre, si paga memoria per dettaglio che si butta. */
        const val WORKING_LONG_SIDE = 1600

        /** Quanti scatti si decodificano insieme: oltre, il picco di memoria non paga più. */
        const val LOAD_BATCH = 4

        /** Tetto del lato lungo della tela, perché il risultato entri nella memoria di un telefono. */
        const val MAX_CANVAS_LONG_SIDE = 5000


        /** Quanto lontano si cerca l'allineamento: due gradi è il peggio che la calibrazione dà. */
        /**
         * Metà dell'errore massimo recuperabile: la ricerca può arrivare al doppio di questo.
         * Sulla prima panoramica riuscita le correzioni vere sono state fino a 3,7°: il gimbal
         * naviga a stima, e qualche grado di deriva è la norma, non l'eccezione.
         */
        const val MAX_SEARCH_DEGREES = 4f

        /**
         * Quanto si cerca in orizzontale quando l'inclinazione la dà la gravità.
         *
         * Dodici gradi. La gravità chiude la questione in verticale ma sul pan non dice niente,
         * e il pan è l'asse dove la taratura del gimbal resta un'incognita: se sbaglia del dieci
         * per cento, a cinquanta gradi di passo sono cinque gradi da recuperare. Con la finestra
         * da quattro le correzioni finivano schiacciate contro il muro — misurate 3,72° su un
         * limite di 4 — e quello che avanzava lo assorbiva la deformazione locale, che non è il
         * suo mestiere.
         */
        const val PAN_SEARCH_DEGREES = 12f

        /** Il primo tentativo sul pan: quello che un gimbal tarato col giroscopio può sbagliare. */
        const val PAN_SEARCH_NEAR_DEGREES = 3f

        /** E in verticale si stringe: lì la posa è già quella vera, il resto è solo rumore. */
        const val TILT_SEARCH_WHEN_KNOWN = 1.5f

        /** Sotto questo passo la correzione è più fine di un pixel: cercare oltre è rumore. */
        // ---- Registrazione a piramide (l'allineamento) ----

        /** Vicini con cui confrontarsi: quello di fianco e quello della fila accanto. */
        const val MAX_ANCHORS = 2

        /** Livelli della piramide di luminanza: pieno, metà, quarto, ottavo. */
        const val PYRAMID_LEVELS = 4

        /** Griglia dei punti campione sul fotogramma fermo, a piena risoluzione. */
        const val REG_SAMPLE_STEP = 20

        /** Sotto questi campioni nella sovrapposizione la statistica non regge. */
        const val REG_MIN_SAMPLES = 80

        /** Una correlazione finale più bassa non è un allineamento, è un caso. */
        const val REG_MIN_NCC = 0.30f

        /**
         * Quanta sovrapposizione deve restare a un candidato perché venga considerato.
         *
         * Non è una soglia di qualità, è **la finestra di ricerca detta nel modo giusto**.
         * Una banda di sovrapposizione di trenta gradi perde campioni in proporzione a quanto
         * ci si sposta: mezzo grado ne perde il 2%, otto gradi il 27%. Chiedere l'85% vuol
         * dire non prendere nemmeno in considerazione chi si sposta di più di quattro gradi e
         * mezzo — e con angoli veri di un gimbal, il giusto sta sotto il grado.
         *
         * Meglio di un limite in gradi, che sarebbe un numero deciso a tavolino: questa
         * soglia si adatta da sola alla sovrapposizione che c'è davvero. Su foto molto
         * sovrapposte concede di più, su foto appena accostate stringe.
         *
         * Era a metà, e a metà ammetteva spostamenti fino a quindici gradi: nella pratica il
         * massimo scivolava là in fondo, veniva scartato dai controlli successivi, e il
         * risultato era «concordanza 0%» su tutte e nove le foto — cioè la ricerca grossolana
         * che non contribuiva più niente, lasciando scoperta tutta la fascia fra i sette
         * decimi di grado dei punti di controllo e i sette gradi del muro.
         */
        const val REG_MIN_COVERAGE = 0.85f

        /**
         * Quanta della heap libera possono prendersi i vettori di lavoro della cucitura.
         *
         * Non tutta: il raccoglitore di memoria ha bisogno di spazio per lavorare, e una heap
         * riempita fino all'orlo passa il tempo a raccogliere invece che a cucire. Il resto
         * della risoluzione perduta non si recupera alzando questo numero, si recupera
         * togliendo quei vettori dalla heap Java — che è un lavoro, non una manopola.
         */
        const val WORKING_HEAP_SHARE = 0.60

        /** Quello che si tiene da parte comunque, per i buffer di riga e il respiro del GC. */
        const val RESERVED_HEAP_BYTES = 48L * 1024L * 1024L

        /**
         * Quanto vicino al bordo della finestra una risposta smette di essere una misura.
         *
         * Con gli angoli del gimbal la finestra è ±10°, e un errore di puntamento vero sta
         * sotto i due. Sette gradi non sono una correzione: sono il segno che la correlazione
         * non ha trovato niente e si è appoggiata al limite di quello che le era concesso.
         */
        const val REG_WALL_FRACTION = 0.7f

        /**
         * La concordanza che serve per spostare un fotogramma di un errore di puntamento
         * intero ([MAX_SEARCH_DEGREES]). Fra zero e lì la richiesta sale in proporzione:
         * mezzo grado si concede quasi gratis, quattro no.
         */
        const val REG_STRONG_NCC = 0.60f

        /**
         * Quanti fotogrammi già misurati servono perché «gli altri» siano una compagnia e non
         * un aneddoto, e di quanto uno può staccarsi da loro prima di essere solo.
         */
        const val OUTLIER_MIN_WITNESSES = 3
        const val OUTLIER_FACTOR = 4f

        /** Sotto questo nessuno è un caso strano: è la deriva normale di un gimbal. */
        const val OUTLIER_FLOOR_DEGREES = 1.5f

        // ---- Allineamento riconoscendo i dettagli ----

        /** Il passo con cui si cerca dove i due fotogrammi si sovrappongono. */
        const val FEATURE_SCAN_STEP = 32

        /** Una cella di griglia per dettaglio: sparge i punti invece di ammucchiarli. */
        const val FEATURE_CELL = 64

        /**
         * Quanto si cerca **oltre** la sovrapposizione prevista, in frazione del lato.
         *
         * È tutto il senso del metodo: poter ritrovare un dettaglio anche dove la geometria
         * non se lo aspettava. Un quinto del fotogramma sono sedici gradi, cioè molto più di
         * qualunque errore vero — e molto più dei sette decimi in cui guardano i punti di
         * controllo, che è il motivo per cui un ramo fuori di duecento pixel restava invisibile.
         */
        const val FEATURE_SEARCH_FRACTION = 0.20f

        /** Sotto questi dettagli per fotogramma non c'è materiale per un voto. */
        const val FEATURE_MIN_POINTS = 24

        /** Quanti devono concordare perché sia una maggioranza e non una coincidenza. */
        const val FEATURE_MIN_INLIERS = 15

        /** E che frazione degli abbinamenti devono essere: pochi concordi fra mille no. */
        const val FEATURE_MIN_RATIO = 0.20f

        /** Quanto vicini devono cadere due voti per contarsi insieme. */
        const val FEATURE_VOTE_DEGREES = 0.6f

        /** Oltre questo non è più un errore di puntamento, è un abbinamento sbagliato. */
        const val FEATURE_MAX_DEGREES = 12f

        /** Sotto questo scarto l'orizzonte è già dritto: raddrizzarlo sposterebbe solo rumore. */
        const val HORIZON_LEVEL_DEADBAND = 0.3f

        /**
         * Quante foto devono aver visto l'orizzonte perché la misura conti.
         *
         * Due, non metà: su una panoramica a più file l'orizzonte lo vede solo la fila di
         * mezzo, e le altre giustamente non trovano niente.
         */
        const val HORIZON_MIN_FRAMES = 2

        /** Oltre questo disaccordo fra le misure, almeno una ha trovato una nuvola. */
        const val HORIZON_MAX_DISAGREEMENT = 8f

        /** Due vicini che suggeriscono correzioni più lontane di così sono in disaccordo. */
        const val ANCHOR_AGREEMENT_DEGREES = 0.8f

        // ---- Punti di controllo (la rifinitura, e il metro della qualità) ----

        /** Quanti punti di controllo generare come minimo fra due fotogrammi. */
        const val CONTROL_MIN_CANDIDATES = 150

        /** Oltre questo tetto il costo cresce e la statistica no. */
        const val CONTROL_MAX_CANDIDATES = 260

        /**
         * Il pavimento assoluto della qualità di un punto: sotto, non è più nemmeno
         * un'opinione. La soglia chiesta può scendere fin qui, non oltre.
         */
        const val CONTROL_FLOOR_NCC = 0.60f

        /** Di quanto scende la soglia a ogni tentativo, quando i punti non bastano. */
        const val CONTROL_NCC_STEP = 0.05f

        /** I punti che si vorrebbero avere quando serve anche la deformazione locale. */
        const val CONTROL_TARGET_KEPT = 40

        /**
         * Oltre questa correzione la proposta della piramide è troppo grossa per crederle
         * sulla parola: si mette alla prova contro l'ipotesi «non spostare niente».
         */
        const val SUSPICIOUS_OFFSET_DEGREES = 6f

        /**
         * Lo stesso, quando gli angoli li ha letti la camera. Il 31/10/2026 una foto della fila
         * bassa è stata spostata di 3,68° con il 39% di concordanza, e a sei gradi di soglia
         * nessuno l'ha messa alla prova.
         */
        const val SUSPICIOUS_WHEN_MEASURED_DEGREES = 1f

        /** Di quanto l'alternativa deve battere la proposta per sostituirla. */
        const val OVERRULE_MARGIN = 1.5f

        /** Sotto questa sovrapposizione fra due scatti non c'è materiale per una cucitura buona. */
        const val MIN_HEALTHY_OVERLAP_DEGREES = 12f

        // ---- La livella: l'orizzonte cercato nella foto per sapere come era messa la camera ----

        /**
         * Quanto largo si guarda attorno alla riga prevista dal gimbal.
         *
         * Dodici gradi: abbastanza per contenere lo scarto più brutto mai misurato (8,5° sulle
         * nove foto della spiaggia), abbastanza stretto da lasciare fuori la riva. Allargarla
         * non aiuta e riporta il difetto di prima, che era cercare l'orizzonte dappertutto.
         */
        const val HORIZON_WINDOW_DEGREES = 12f

        /** Il salto si misura fra due bande distanti così: sull'acqua increspata il gradiente
         * fra righe adiacenti è solo rumore. */
        const val HORIZON_SPAN = 6

        /** Sotto questo salto di luminanza non è un orizzonte, è una sfumatura. */
        const val HORIZON_MIN_CONTRAST = 45f

        /** Una colonna ogni tot: l'orizzonte è largo, non serve guardarle tutte. */
        const val HORIZON_COLUMN_STEP = 4

        /** Quante colonne devono trovarlo perché sia credibile. */
        /**
         * Quante colonne devono trovare *un* salto perché valga la pena guardare, quante di
         * quelle devono poi essere d'accordo fra loro, e quante devono restare alla fine.
         *
         * Erano un numero solo, il 55% delle colonne, e voleva dire che una foto con un
         * albero davanti non poteva mai misurare l'orizzonte. Ora il lavoro è diviso in tre
         * domande: qualcosa si è trovato? quello che si è trovato si accorda? ne resta
         * abbastanza? Un albero fa fallire la seconda su quelle colonne, non su tutte.
         */
        const val HORIZON_MIN_FOUND = 0.30f
        const val HORIZON_MIN_AGREEMENT = 0.45f

        /** Sotto queste colonne concordi la retta è tirata da troppo pochi. */
        const val HORIZON_MIN_COLUMNS = 8

        /** Quanto può stare lontana dalla retta una colonna per contare ancora, in frazione dell'altezza. */
        const val HORIZON_INLIER_FRACTION = 0.005f

        /** Sorteggi della retta più votata, e il seme: la stessa unione deve dare lo stesso esito. */
        const val HORIZON_ROUNDS = 400
        const val HORIZON_SEED = 20260826L

        /**
         * Due colonne sorteggiate troppo vicine danno una pendenza che è solo rumore: se ne
         * chiede almeno un quinto della larghezza di distanza.
         */
        const val HORIZON_MIN_SPREAD = 0.20f

        /** Sotto tre foto, o sotto novanta gradi di azimut, l'asse non è misurabile: solo beccheggio. */
        const val HORIZON_AXIS_MIN_FRAMES = 3
        const val HORIZON_AXIS_MIN_SPREAD = 90f

        /**
         * La taratura del gimbal.
         *
         * La finestra è larghissima — venticinque gradi — perché è proprio l'errore grosso che
         * si sta cercando: sulle nove foto della spiaggia il passo verticale sbagliava di dieci
         * gradi, e con la finestra da quattro della rifinitura non si poteva nemmeno vedere. E
         * il fattore accettabile sta fra 0,6 e 1,8: fuori di lì non è una taratura storta, è un
         * abbinamento sbagliato, e si butta.
         */
        const val SCALE_SEARCH_DEGREES = 25f
        const val SCALE_SEARCH_FRACTION = 0.35f
        const val SCALE_MIN_FACTOR = 0.6f
        const val SCALE_MAX_FACTOR = 1.8f

        /**
         * La griglia dei dettagli, in taratura, è fitta il triplo che in rifinitura.
         *
         * Misurato sulle nove foto: con la cella da 64 px la giunzione fra la fila centrale e
         * quella alta metteva d'accordo quattro dettagli, sotto ogni soglia sensata; con quella
         * da 24 ne mette d'accordo ventinove, e su cinque giunzioni verticali su sei il fattore
         * misurato sta fra 1,31 e 1,37. Con la cella grossa la taratura non si sarebbe vista.
         */
        const val SCALE_CELL = 24

        /**
         * Quanti dettagli devono votare la stessa misura perché valga.
         *
         * Sei. Sulle nove foto separa netto: le giunzioni buone ne mettono d'accordo da 6 a 79,
         * quelle su cielo e mare aperto — dove non c'è niente di fermo da abbinare — uno o due,
         * e danno fattori senza senso (0,26 · 0,58 · 1,04). La frazione sul totale invece non
         * separa niente, e infatti la soglia è quasi zero: quello che conta è quanti sono
         * d'accordo, non su quanti.
         */
        const val SCALE_MIN_INLIERS = 6
        const val SCALE_MIN_RATIO = 0.05f

        /** Una misura sola vale per due, se a votarla sono stati in tanti. */
        const val SCALE_STRONG_INLIERS = 20f

        /** Oltre questo scarto fra una giunzione e l'altra non è una scala storta: è un errore. */
        const val SCALE_MAX_DISAGREEMENT = 0.15f

        /** Sotto questo scarto il gimbal è tarato: non si tocca niente. */
        const val SCALE_DEADBAND = 0.02f

        /** Due foto stanno sulla stessa fila (o colonna) se sull'altro asse sono a questa distanza. */
        const val SCALE_ALIGNED_DEGREES = 3f

        /** Sotto questo passo il rapporto fra mosso e chiesto è una divisione per quasi zero. */
        const val SCALE_MIN_STEP_DEGREES = 5f

        /**
         * La misura del campo visivo vuole coppie **distanti**.
         *
         * Il campo visivo si legge dal rapporto fra l'angolo visto e quello vero, e su un passo
         * di pochi gradi quel rapporto è tutto rumore: mezzo grado di errore su cinque è il
         * dieci per cento, su quaranta è l'uno. Quindi si guardano solo le coppie che stanno
         * lontane, e se ne vogliono almeno due che dicano la stessa cosa.
         */
        const val FOV_MIN_STEP_DEGREES = 15f

        /** Le coppie affiancate valgono per il campo visivo solo entro questa latitudine. */
        const val FOV_HORIZONTAL_MAX_LATITUDE = 30f

        /** La finestra grossolana quando il pan l'ha letto la camera: resta l'ottica, non il gimbal. */
        const val SEARCH_WHEN_MEASURED_DEGREES = 3f
        const val FOV_MIN_PAIRS = 2
        const val FOV_MIN_FACTOR = 0.75f
        const val FOV_MAX_FACTOR = 1.35f

        /** Un orizzonte più pendente di così, dentro una foto, non è un orizzonte. */
        const val MAX_HORIZON_ROLL_DEGREES = 25f

        /** E un asse di rotazione più storto di così non è una base appoggiata male, è un errore. */
        const val MAX_RIG_TILT_DEGREES = 15f

        /** Quanto possono essere in disaccordo le colonne, in frazione dell'altezza. */

        /** Oltre questa inclinazione non è più una camera che guarda un paesaggio. */
        const val MAX_CAMERA_PITCH_DEGREES = 40f

        // La soglia di qualità dei punti (già 0,80 fisso) ora è in StitchTuning.keepNcc.

        /** Sotto questi superstiti la rifinitura non si applica e resta la piramide. */
        const val CONTROL_MIN_KEPT = 12

        /** La cella di partenza della griglia dei candidati; si stringe se i punti non bastano. */
        const val CONTROL_GRID_STEP = 40
        const val CONTROL_MIN_GRID_STEP = 14

        /** Mezzo lato del ritaglio confrontato: 13×13 pixel. */
        const val CONTROL_PATCH_RADIUS = 6

        /** Raggio di ricerca attorno alla previsione: sotto il passo di una foglia di palma. */
        const val CONTROL_SEARCH_DEGREES = 0.7f

        /**
         * Ogni quante posizioni si guarda nella prima passata della ricerca.
         *
         * Due. Il quadratino di riferimento e` largo tredici pixel, quindi il massimo della
         * correlazione e` una collina larga qualche pixel e non uno spillo: guardandone una su
         * due non la si manca, e la cima esatta la trova la passata fitta che segue. Quattro
         * volte meno posizioni, stesso massimo.
         */
        const val CONTROL_SEARCH_STRIDE = 2

        /** Sotto questo gradiente in entrambe le direzioni non è un angolo, è una superficie. */
        const val CONTROL_MIN_TEXTURE = 5f

        /** Un ritaglio quasi uniforme non ha niente da correlare. */
        const val CONTROL_MIN_VARIANCE = 40f


        /**
         * Il ritaglio di cucitura sborda dal campo del fotogramma di questo margine: le
         * correzioni di allineamento arrivano a qualche grado, e un ritaglio giusto giusto
         * taglierebbe proprio la striscia dove si fonde.
         */
        const val BBOX_MARGIN_DEGREES = 3f


        /** Sotto questi punti in comune il confronto non dice niente di affidabile. */
        const val MIN_OVERLAP_SAMPLES = 40

        /** Il nero pieno che [compose] lascia dove nessun fotogramma copre. */
        const val EMPTY_PIXEL = 0xFF000000.toInt()

        /** Sotto questa frazione di nero, una riga o colonna di bordo è pulita abbastanza. */
        const val EDGE_EMPTY_TOLERANCE = 0.01f

        /**
         * Il passo con cui il ritaglio conta il nero.
         *
         * Otto pixel. Su una tela da tredicimila non cambiano dove cade il taglio, e a questo
         * passo le somme parziali della tela intera stanno in nove megabyte invece di
         * cinquecento: senza, ogni filo rosicchiato costerebbe una riscansione.
         */
        const val CROP_CELL = 8

        /** Il ritaglio non mangia mai più di così: metà per dimensione resta sempre. */
        const val MIN_CROP_KEEP = 0.5f

        /** Su un telefono con heap larga si lavora più fitti: qualità, non prudenza. */
        /** La catena dei guadagni non può allontanarsi più di così dal fotogramma di partenza. */
        const val MIN_CHAIN_GAIN = 0.75f
        const val MAX_CHAIN_GAIN = 1.35f

        const val GENEROUS_WORKING_LONG_SIDE = 3_200

        /**
         * Il costo per pixel della fusione multibanda a piena scala: vettori interi, canali
         * in virgola mobile e piramidi. Decide quando [blendSubWindow] passa alla scala
         * ridotta.
         */
        const val BLEND_BYTES_PER_PX = 64f

        /** Il budget di heap concesso a una singola fusione, prima di ridurre la scala. */
        const val BLEND_HEAP_BUDGET_BYTES = 64L * 1024L * 1024L

        /**
         * Il costo per pixel *previsto* della fusione per [chooseDensity]: con la scala
         * ridotta al passo massimo restano le correzioni e le griglie piccole, non le
         * piramidi piene. Prudente per eccesso.
         */
        const val BLEND_PREDICTED_BYTES_PER_PX = 3f

        /** Quanti fili lavorano insieme alla cucitura: tutti i core, con un tetto sano. */
        const val MAX_STITCH_WORKERS = 8

        /** Oltre questo rollio la stima non è più credibile e si torna alla sola traslazione. */
        const val MAX_ROLL_DEGREES = 4f

        /** Il tetto assoluto della libertà sulla focale, qualunque cosa dica la ricetta. */
        const val MAX_FOCAL_FREEDOM = 0.35f

        /** Sotto questo scarto la focale misurata e quella dichiarata sono la stessa cosa. */
        const val FOCAL_NOTABLE_DEVIATION = 0.02f

        /** Sotto questo numero di celle in comune, il taglio sul minimo non ha dati per scegliere. */
        const val SEAM_MIN_CELLS = 24

        /**
         * Il costo di una cella dove uno dei due non c'è: alto abbastanza da tenere il taglio
         * dentro la sovrapposizione, basso abbastanza da non far esplodere la somma.
         */
        const val SEAM_FORBIDDEN = 10_000f

        /**
         * Quanto deve essere netta la separazione fra nuovo e tela perché un taglio solo la
         * possa rappresentare. Sotto, la sovrapposizione è su due lati e si torna alla
         * mediana geometrica.
         */
        const val SEAM_MIN_POLARITY = 0.15f

        /**
         * Quanto la sovrapposizione deve riempire la finestra, in entrambe le direzioni,
         * perché si capisca che i vicini sono su più lati.
         *
         * Un vicino solo lascia una sovrapposizione stretta in una direzione: mezza finestra o
         * meno. Due vicini su due lati la riempiono quasi tutta in tutte e due. Sui numeri veri
         * di una griglia 3×3 la separazione è netta — 46%/96% e 98%/51% per chi ha un vicino
         * solo, 96%/92% e 100%/93% per chi ne ha due.
         */
        const val SEAM_ONE_SIDED_FRACTION = 0.75f

        /**
         * Di quanto un passo di fila «pesa» più di un passo di colonna nell'ordine di
         * cucitura. Piccolo apposta: non deve cambiare l'anello, solo decidere chi esce prima
         * a parità di anello — e a parità di anello si vuole la fascia centrale.
         */
        const val ROW_FIRST_BIAS = 0.05f

        /** Sotto questi campioni la fotometria globale non si fida e resta la catena. */
        const val PHOTOMETRIC_MIN_SAMPLES = 40

        /** I coefficienti di vignettatura credibili per un obiettivo vero. */
        const val VIGNETTE_LIMIT = 0.8f

        /** I guadagni di esposizione fra due scatti in automatico: fino a un raddoppio. */
        const val MIN_PHOTO_GAIN = 0.5f
        const val MAX_PHOTO_GAIN = 2.0f

        /**
         * Quanto una proiezione può allargare il pixel più lontano dall'orizzonte.
         *
         * Oltre questo la tela chiede più pixel di quanti la foto ne contenga e se li inventa:
         * il file cresce, il dettaglio no, e il risultato sembra molle proprio dove è più
         * grande.
         *
         * Era una volta e mezza, ed era troppo severo: **toglieva la cilindrica anche a una
         * fila sola**. Una fila livellata su una camera che guardava in su di quindici gradi
         * arriva a quarantotto dall'orizzonte, dove la cilindrica stira 2,23× — visibile
         * soltanto nella striscia più alta, che è cielo, mentre l'orizzonte al centro resta
         * intatto. E la cilindrica per le panoramiche normali è una scelta esplicita di chi
         * scatta, non un dettaglio da scavalcare.
         *
         * Due e mezza tiene la cilindrica dove serve e rifiuta il caso che conta davvero: tre
         * file arrivano a sessantacinque gradi, dove la cilindrica stira 5,6×.
         */
        const val MAX_VERTICAL_STRETCH = 2.5f

        /**
         * Il taglio che si consiglia quando la panoramica punta troppo in alto.
         *
         * Sessantacinque gradi: oltre di lì ogni proiezione piatta comincia a costare più di
         * quanto renda, e sono i gradi che in Autopano si buttano via trascinando il bordo. Non
         * viene applicato da solo — buttare pixel senza chiedere non si fa — ma viene detto.
         */
        const val SUGGESTED_VERTICAL_LIMIT = 65f

        /** La mappa dei possessori vive a un pixel ogni [OWNER_SCALE] per dimensione. */
        const val OWNER_SCALE = 2

        /**
         * Il contesto attorno alla sovrapposizione che le piramidi vogliono vedere — ed è
         * anche la larghezza su cui la correzione si spegne arrivando al bordo.
         */
        const val BLEND_CONTEXT_PX = 96

        /** Pi greco in virgola semplice, per la rampa del coseno rialzato. */
        const val PI_FLOAT = 3.1415927f

        /** Di quanto la rifinitura può spostare i fotogrammi: le sovrapposizioni si stimano larghe. */
        const val OVERLAP_SLACK_DEGREES = 12f

        /**
         * Il tetto assoluto della tela, per il buon senso: oltre, il solo salvataggio JPEG
         * dura minuti. Alto abbastanza da non tagliare mai prima della memoria: su una fila
         * da 180° tagliava a 65 px/grado quando gli originali ne portavano 115.
         */
        const val CANVAS_HARD_CAP_LONG_SIDE = 24_000

        /** Una riga con più buchi di così è già dentro il foro, non sul suo bordo. */
        const val MAX_EMPTY_FRACTION = 0.10f

        /**
         * Quanto grande è una fascia disegnata dalla scheda, in pixel.
         *
         * Due milioni sono otto megabyte di vettore, riusato per tutte le fasce di un
         * fotogramma: abbastanza da ammortizzare il costo fisso di ogni disegno, abbastanza
         * poco da non pesare accanto a una tela che di suo ne occupa quattrocentosessanta.
         * E questo vettore è heap Java, non memoria nativa come il Bitmap: è il posto dove
         * si sta più stretti.
         */
        const val GPU_BAND_PIXELS = 2 shl 20

        /**
         * La densita` che l'anteprima chiede: assurdamente alta apposta.
         *
         * A decidere le dimensioni della tela dell'anteprima deve essere il lato lungo che le
         * si passa, non la densita`: chiedendone tantissima si e` sicuri che il ritaglio scatti
         * sempre, e la miniatura viene grande esattamente quanto si e` chiesto.
         */
        const val PREVIEW_DENSITY = 10_000f

        /**
         * Quanti scatti servono perché la misura possa riscrivere il profilo del gimbal.
         *
         * Sei. Una panoramica di quattro ha misurato una sola giunzione e ha riscritto un
         * profilo che veniva da nove; il giro dopo, le nove lo hanno riscritto indietro.
         * Nessuna delle due misure era sbagliata — il gimbal non è lineare, e chi misura poco
         * misura un tratto di corsa, non la corsa.
         */
        const val CALIBRATION_MIN_SHOTS = 6

        /** E quante giunzioni su quell'asse: una sola non dice se l'errore è costante. */
        const val CALIBRATION_MIN_JUNCTIONS = 2

        /** Quante altezze diverse servono alla gravità per tirare una retta che significhi. */
        const val CALIBRATION_MIN_TILT_LEVELS = 3

        /**
         * Quanto possono discordare CPU e scheda sulla fusione, in livelli di colore.
         *
         * Due livelli su duecentocinquantasei: la correzione multibanda viaggia in mezza
         * precisione, che ha un passo di un ottavo di livello, e l'arrotondamento finale può
         * cadere da una parte o dall'altra. Oltre, non è precisione: è un errore.
         */
        const val GPU_BLEND_TOLERANCE = 2

        /**
         * Quanti pixel fuori tolleranza si accettano su una riga, come frazione: uno su cento.
         *
         * Sul confine del taglio la decisione si gioca su pesi identici fino all'ultima cifra e
         * le due strade possono cadere da parti diverse — su una riga che attraversa la
         * cucitura sono una manciata di pixel. Un errore vero non ne fa una manciata.
         */
        const val GPU_BLEND_OFFENDER_SHARE = 100

        /**
         * Quante volte l'originale deve starci, per aprirne uno in anticipo.
         *
         * Tre: quello che si sta dipingendo, quello che si sta aprendo, e la copia che la
         * rotazione EXIF fa nascere per un istante mentre gira il fotogramma. Chiedere lo
         * stretto necessario significherebbe scoprire di aver sbagliato quando il sistema
         * chiude l'applicazione.
         */
        const val PREFETCH_HEADROOM = 3L

        /**
         * Quanto pesa la messa a fuoco nella scelta del taglio, rispetto al disaccordo.
         *
         * Uno: le due cose contano uguale, dopo che ognuna è stata messa in scala sulla
         * propria media. Più alto, il taglio andrebbe a cercare la nitidezza anche a costo di
         * passare dove le foto discordano — e una giunzione visibile su una zona nitida è
         * peggio di una zona un po' molle senza giunzione.
         */
        const val FOCUS_SEAM_STRENGTH = 1f

        /**
         * Di quanto la messa a fuoco può spostare il confine deciso sul peso.
         *
         * Un quinto: il peso della sfumatura va da zero a uno ed è quello che tiene le
         * giunzioni lontane dai bordi dei fotogrammi, dove la lente è peggiore e la
         * geometria meno sicura. Il fuoco non deve poter ribaltare quella regola — deve poter
         * spostare il confine dove la differenza di nitidezza è netta, e lasciarlo dov'è
         * dove non lo è.
         */
        const val FOCUS_WEIGHT_BIAS = 0.20f

        /**
         * E di quanto lo sposta un vantaggio **d'insieme**: una foto a fuoco e l'altra no.
         *
         * Mezzo peso di sfumatura. È tanto, ed è voluto: quando una delle due ha messo a
         * fuoco quel piano e l'altra un altro, tenere la molle per rispettare la geometria
         * vuol dire buttare via la ragione per cui si scattano più foto. Non è tutto — il
         * peso resta e protegge i bordi del fotogramma, dove la lente è peggiore — ma sposta
         * il confine di parecchio.
         */
        const val FOCUS_OVERALL_BIAS = 0.50f

        /**
         * Sotto questo vantaggio le due foto sono a fuoco allo stesso modo.
         *
         * Un ottavo di differenza di contrasto medio: sotto, quello che si misura è la scena
         * — un lato della sovrapposizione con più foglie dell'altro — non la messa a fuoco.
         */
        const val FOCUS_CLEAR_ADVANTAGE = 0.125f

        /**
         * La luce che si somma al denominatore del contrasto, in livelli su 255.
         *
         * Sedici. Il contrasto è il salto diviso la luce che c'è, e nel nero pieno quella luce
         * è zero: senza pavimento il rumore di un'ombra diventerebbe il posto più nitido della
         * panoramica. Sedici livelli sono più o meno il rumore di lettura di un sensore da
         * telefono a ISO alti — sotto quella soglia non c'è dettaglio da difendere.
         */
        const val FOCUS_LIGHT_FLOOR = 16f

        /**
         * Sotto questo contrasto medio non c'è dettaglio da difendere, e il fuoco tace.
         *
         * Cinque millesimi: mezzo punto percentuale di salto di luce fra due pixel vicini, che
         * su un cielo è il rumore del sensore e nient'altro. Misurato sulle nove foto della
         * spiaggia: il cielo dà tre millesimi, il mare e la sabbia da nove a cinquantuno.
         */
        const val FOCUS_MIN_CONTRAST = 0.005f

        /**
         * Quante volte si stende lo spostamento del confine prima di usarlo.
         *
         * Quattro passate di tre per tre, cioè un raggio di quattro celle. Il confine deve
         * essere una linea: in un montaggio a taglio netto una cella sola che cambia padrone
         * non è un dettaglio più nitido, è un'isola con un'altra esposizione attorno.
         */
        const val FOCUS_SHIFT_SMOOTHING = 4

        /**
         * Il peso più piccolo che vuol dire ancora «qui la tela c'è», in unità di sfumatura.
         *
         * Un livello su duecentocinquantacinque: il minimo che sopravviva al byte con cui
         * l'istantanea dei possessori sale sulla scheda grafica. Serve perché quel numero dice
         * due cose insieme — chi vince il confine e se c'è qualcosa sotto — e lo spostamento
         * del fuoco può cambiare la prima ma non deve poter cancellare la seconda.
         */
        const val OWNER_MIN_PRESENT = 1f / 255f

        /** Il lato del riquadro su cui scheda e CPU si confrontano, e il passo del campione. */
        const val GPU_CHECK_SIDE = 96
        const val GPU_CHECK_STEP = 7

        /**
         * Sotto questo numero di righe non vale la pena spartire una fascia fra i core.
         *
         * Trentadue: sotto, il costo di svegliare un lavoratore supera quello della copia che
         * gli si dà da fare.
         */
        const val BAND_SLICE_MIN_ROWS = 32

        /** Sotto questi campioni di colore il confronto non ha abbastanza da dire. */
        const val GPU_CHECK_MIN_COLOUR = 12

        /**
         * Le tolleranze dell'autocontrollo, in livelli su 255.
         *
         * Il peso è pura geometria e deve tornare quasi esatto: due strade che proiettano
         * uguale danno pesi uguali, e la differenza residua è solo l'arrotondamento. Il
         * colore ha in più l'interpolazione bilineare dell'hardware, che lavora in virgola
         * fissa: su un bordo netto qualche livello di scarto è normale, decine no.
         */
        const val GPU_MAX_WEIGHT_GAP = 3.0
        const val GPU_MAX_COLOUR_GAP = 6.0
    }
}

/** Il fattore di riduzione che il decodificatore accetta: potenze di due, mai sotto uno. */
fun sampleSizeFor(sourceWidth: Int, targetLongSide: Int): Int {
    if (sourceWidth <= 0 || targetLongSide <= 0) return 1
    var size = 1
    while (sourceWidth / (size * 2) >= targetLongSide) size *= 2
    return size
}

/**
 * L'interpolazione dei tre canali di un quadratino, srotolata.
 *
 * Scritta come ciclo su `intArrayOf(16, 8, 0)` allocava un array a ogni pixel: su cento
 * milioni di pixel sono cento milioni di oggetti da raccogliere, e il netturbino ferma tutti
 * i fili mentre passa. È il genere di spreco che non si vede leggendo il codice e si vede
 * benissimo nel contatore dei core.
 */
private fun bilinearQuad(c00: Int, c10: Int, c01: Int, c11: Int, fx: Float, fy: Float): Int {
    val r = channelAt(c00, c10, c01, c11, 16, fx, fy)
    val g = channelAt(c00, c10, c01, c11, 8, fx, fy)
    val b = channelAt(c00, c10, c01, c11, 0, fx, fy)
    return 0xFF000000.toInt() or (r shl 16) or (g shl 8) or b
}

private fun channelAt(c00: Int, c10: Int, c01: Int, c11: Int, shift: Int, fx: Float, fy: Float): Int {
    val a = (c00 shr shift) and 0xFF
    val b = (c10 shr shift) and 0xFF
    val c = (c01 shr shift) and 0xFF
    val d = (c11 shr shift) and 0xFF
    val top = a + (b - a) * fx
    val bottom = c + (d - c) * fx
    return (top + (bottom - top) * fy).roundToInt().coerceIn(0, 255)
}

/**
 * Una finestrella dell'originale tenuta in heap, per non attraversare il confine nativo a
 * ogni pixel.
 *
 * Leggere dal Bitmap a piena risoluzione costava una chiamata nativa per pixel: cento
 * milioni di attraversamenti, ed erano il grosso del tempo di pittura. La via d'uscita nasce
 * da un fatto della geometria: la tela ha all'incirca la stessa densità dell'originale — 84
 * pixel per grado contro 86 — quindi colonne vicine sulla tela cadono su colonne vicine
 * nell'originale, e la scansione procede in modo ordinato. Tenere un blocco di sessantaquattro
 * per sedici pixel fa sì che quasi ogni lettura lo trovi già in mano: si attraversa il confine
 * una volta ogni sessanta pixel invece che a ognuno.
 *
 * Il blocco costa quattro chilobyte e appartiene a un filo solo, come il proiettore che gli
 * sta accanto. Quando la richiesta esce dal blocco se ne prende un altro, spostato indietro
 * di un margine perché la scansione va verso destra e conviene averne davanti.
 */
/**
 * La luminanza di un pixel tenuto in byte, letta come numero.
 *
 * Un byte in Kotlin è **con segno**: letto così com'è, un pixel chiaro diventa un numero
 * negativo e ogni confronto va a rovescio. La maschera lo riporta fra zero e
 * duecentocinquantacinque, che è quello che quel byte ha sempre voluto dire.
 */
private fun ByteArray.luminance(index: Int): Float = (this[index].toInt() and 0xFF).toFloat()

private class SourceBlock(private val bitmap: Bitmap) {
    private val width = bitmap.width
    private val height = bitmap.height
    private val usable = width >= BLOCK_WIDTH && height >= BLOCK_HEIGHT
    private val pixels = IntArray(BLOCK_WIDTH * BLOCK_HEIGHT)
    private val quad = IntArray(4)
    private var originX = -1
    private var originY = -1

    fun sample(x: Float, y: Float): Int {
        // Un pixel di margine dal bordo: il quadratino 2×2 dell'interpolazione ci sta sempre
        // dentro, e non servono casi particolari agli estremi.
        val x0 = x.toInt().coerceIn(0, width - 2)
        val y0 = y.toInt().coerceIn(0, height - 2)
        val fx = (x - x0).coerceIn(0f, 1f)
        val fy = (y - y0).coerceIn(0f, 1f)
        if (!usable) {
            // Un originale più piccolo del blocco: caso da nessuno, ma meglio funzionare.
            bitmap.getPixels(quad, 0, 2, x0, y0, 2, 2)
            return bilinearQuad(quad[0], quad[1], quad[2], quad[3], fx, fy)
        }
        ensureBlock(x0, y0)
        val index = (y0 - originY) * BLOCK_WIDTH + (x0 - originX)
        return bilinearQuad(
            pixels[index],
            pixels[index + 1],
            pixels[index + BLOCK_WIDTH],
            pixels[index + BLOCK_WIDTH + 1],
            fx,
            fy,
        )
    }

    /** Il blocco deve contenere anche il vicino a destra e quello sotto: li usa la bilineare. */
    private fun ensureBlock(x0: Int, y0: Int) {
        if (originX >= 0 &&
            x0 >= originX && x0 + 1 < originX + BLOCK_WIDTH &&
            y0 >= originY && y0 + 1 < originY + BLOCK_HEIGHT
        ) {
            return
        }
        originX = (x0 - BLOCK_LOOKBEHIND).coerceIn(0, width - BLOCK_WIDTH)
        originY = (y0 - BLOCK_HEIGHT / 2).coerceIn(0, height - BLOCK_HEIGHT)
        bitmap.getPixels(pixels, 0, BLOCK_WIDTH, originX, originY, BLOCK_WIDTH, BLOCK_HEIGHT)
    }

    private companion object {
        /** Largo quanto basta perché una riga di scansione ci cammini dentro a lungo. */
        const val BLOCK_WIDTH = 64

        /** Alto abbastanza da assorbire la curvatura della riga proiettata. */
        const val BLOCK_HEIGHT = 16

        /** Quanto blocco si tiene alle spalle: la scansione va avanti, non indietro. */
        const val BLOCK_LOOKBEHIND = 4
    }
}

/**
 * L'anteprima della fase intermedia, vista da fuori.
 *
 * Chi la riceve non ha bisogno di sapere com'e` fatta dentro — fotogrammi, correzioni
 * fotometriche, obiettivo sono affari dello stitcher e restano suoi. Gli serve poter chiedere
 * due cose: disegnami la panoramica vista da qui, e dimmi che forma prende. Un'interfaccia
 * dice esattamente quello, e permette alle parti interne di restare private davvero invece di
 * diventare interne una dopo l'altra per farsi passare in un costruttore.
 */
/**
 * Cosa fare dopo aver guardato l'anteprima.
 *
 * Le due strade sono diverse davvero, non due nomi della stessa. Cucire subito ha senso quando
 * si sta gia` aspettando; salvare e basta ha senso quando si sta preparando il lavoro — si
 * decide adesso, con le foto ridotte e un minuto di tempo, e si cuce quando si vuole, magari
 * tutti i job insieme la sera. E` la ragione per cui i job esistono.
 */
sealed interface AfterPreview {

    /** Vai avanti: cuci con questo punto di vista, o con quello che avresti scelto tu. */
    data class Stitch(val view: PanoramaView?) : AfterPreview

    /** Fermati qui: la scelta e` presa, la cucitura la lancera` qualcun altro quando vuole. */
    data class StopHere(val view: PanoramaView) : AfterPreview

    /**
     * Esci e basta: niente cucitura e **niente scelta**, il lavoro resta come lo si e` trovato.
     *
     * E` diverso da [StopHere] proprio in quello che non fa. Chi salva vuole che quella scelta
     * resti scritta sul lavoro; chi chiude con la croce non ha deciso niente, e scrivergli
     * addosso una scelta - foss'anche identica a quella di prima - vorrebbe dire rispondere per
     * lui, e dirgli pure «salvato» quando aveva chiesto di uscire.
     */
    data object Leave : AfterPreview
}

/**
 * L'anteprima e` stata guardata, la scelta e` presa, e la cucitura non doveva partire.
 *
 * Passa per la strada degli errori perche` la cucitura non ha un'uscita a meta`: o produce una
 * panoramica o non la produce. Ma non e` un guasto, e chi la riceve deve distinguerla da uno —
 * per questo si porta dietro il punto di vista invece di un messaggio e basta.
 */
class PreviewStopped(val view: PanoramaView) : Exception("Punto di vista scelto, cucitura rimandata")

/**
 * L'anteprima e` stata chiusa con la croce: niente cucitura e niente da scrivere.
 *
 * Passa anche lei per la strada degli errori, e per lo stesso motivo — ma non porta nessun
 * punto di vista, perche` e` esattamente il punto: non ce n'e` uno da ricordare.
 */
class PreviewLeft : Exception("Anteprima chiusa, niente da fare")

interface PanoramaPreview {

    /** Il punto di vista di partenza: quello che la cucitura userebbe da sola. */
    val suggested: PanoramaView

    /** Che forma prende la panoramica cosi`, senza disegnarla: costa niente e si legge subito. */
    fun deformation(view: PanoramaView): PreviewShape

    /** La panoramica dipinta in piccolo da questo punto di vista, con quanti gradi copre. */
    suspend fun paint(view: PanoramaView, longSide: Int): PreviewImage

    /**
     * Mette da parte tutto quello che serve a rifare questa anteprima senza rifare i conti.
     *
     * Allineare sono decine di secondi che non cambiano — le foto sono quelle, le posizioni
     * pure — e rifarli ogni volta che si riapre un lavoro per spostare il centro di due gradi
     * e` lavoro buttato. Quello che si scrive e` un appunto, non un archivio: sta in una
     * cartella intitolata al lavoro, e quando il lavoro se ne va se ne va anche lei.
     */
    suspend fun save(directory: java.io.File): Boolean
}

/**
 * Che forma prende la panoramica da un certo punto di vista.
 *
 * Sono i numeri che accompagnano l'anteprima mentre si sceglie: non basta vedere l'immagine
 * cambiare, serve sapere **di quanto** si sta pagando la cima — cinque volte e mezza in
 * orizzontale non si vede a colpo d'occhio su una miniatura, ma su quattordicimila pixel si`.
 */
data class PreviewShape(
    val projection: StitchProjection,
    /** Fin dove arriva la tela, in gradi dall'orizzonte. */
    val reachDegrees: Float,
    val horizontalStretch: Float,
    val verticalStretch: Float,
)

/**
 * L'anteprima dipinta, con quanti gradi copre.
 *
 * I gradi non sono un di piu`: senza, un dito che trascina di cento pixel non sa di quanti
 * gradi ha girato la panoramica, e il movimento sotto il dito non corrisponde piu` a quello
 * dell'immagine. Con questi due numeri il trascinamento e` esatto per costruzione, e resta
 * esatto quando cambia la proiezione o il ritaglio.
 */
data class PreviewImage(
    val bitmap: android.graphics.Bitmap,
    val horizontalDegrees: Float,
    val verticalDegrees: Float,
)
