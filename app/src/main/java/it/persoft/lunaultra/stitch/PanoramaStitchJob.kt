package it.persoft.lunaultra.stitch

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import it.persoft.lunaultra.data.GimbalCalibrationProfile
import it.persoft.lunaultra.media.GALLERY_FOLDER
import it.persoft.lunaultra.media.GALLERY_RELATIVE_PATH
import it.persoft.lunaultra.media.GALLERY_ROOT
import it.persoft.lunaultra.media.MediaItem
import it.persoft.lunaultra.media.MediaRepository
import it.persoft.lunaultra.net.EventLog
import it.persoft.lunaultra.timelapse.LunaOptics
import it.persoft.lunaultra.timelapse.ShotAngle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import androidx.annotation.RequiresApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max

/**
 * Una panoramica trovata fra le foto scelte: il suo lavoro e i suoi scatti, in ordine.
 *
 * [ours] dice di chi sono quei file. Vero: sono copie fatte da noi, e a panoramica finita si
 * buttano. Falso: **sono le foto dell'utente, dove stanno da sempre** — si leggono e basta, e
 * chi le cancella non siamo noi.
 */
class PickedGroup(val jobId: String, val files: List<File>, val ours: Boolean)

/**
 * Una foto scelta dal telefono: come si chiama e come se ne fa una copia.
 *
 * Il nome serve al log e all'ordine a parità di istante; la copia la sa fare solo chi ha in
 * mano il `ContentResolver`, che sta nell'interfaccia. Qui dentro non entra nessun `Uri`.
 */
class PickedPhoto(
    val name: String,
    /**
     * Il file vero, quando la foto e` gia` leggibile dov'e`.
     *
     * Nullo quando non lo e` — una foto in cloud, un provider che non espone un percorso — e
     * allora tocca copiarla, perche` la cucitura legge file: la coda Insta360 con la traccia
     * inerziale si legge a salti, non in sequenza.
     */
    val original: File?,
    val copyInto: (File) -> Unit,
)

/** Cosa sta facendo l'unione, per il pannello che la mostra. */
sealed interface StitchUiState {
    data object Idle : StitchUiState
    data class Working(val fraction: Float, val message: String) : StitchUiState
    data class Done(val fileName: String, val report: StitchReport) : StitchUiState
    data class Failed(val reason: String) : StitchUiState

    /** Scatti scaricati e messi da parte: l'unione partirà quando la si lancia dai job. */
    data class Queued(val jobId: String, val count: Int) : StitchUiState
}

/**
 * Dagli scatti appena fatti alla panoramica unita nella galleria del telefono.
 *
 * Il pezzo scomodo è il primo: sapere quale foto sta a quale angolo.
 *
 * La strada buona è quella diretta. La risposta della camera al comando di scatto porta il
 * percorso del file appena scritto — `TakePictureResponse { Photo image = 1 }`, `Photo { string
 * uri = 1 }` — quindi ogni angolo si porta dietro il nome della sua foto, e non c'è niente da
 * indovinare: se la camera ne perde qualcuna, gli angoli rimasti restano accoppiati ai file
 * giusti invece di slittare tutti di una posizione.
 *
 * Quando quel percorso non arriva si torna al ripiego: si guarda l'elenco dei file prima di
 * cominciare, lo si riguarda alla fine, e i nuovi arrivati sono gli scatti della panoramica
 * nell'ordine in cui la camera li ha creati. Regge finché nessun altro scatta sulla stessa
 * camera nel frattempo — e non può succedere, perché la camera accetta una sola connessione di
 * controllo per volta — ma richiede che i file nuovi siano tanti quanti gli scatti. Se non lo
 * sono, l'unione non parte: meglio dirlo che unire la foto sbagliata al posto giusto, perché un
 * fotogramma fuori ordine non produce una panoramica storta, ne produce una senza senso.
 */
class PanoramaStitchJob(
    private val context: Context,
    private val media: MediaRepository,
    private val log: EventLog,
    private val locations: it.persoft.lunaultra.media.LocationDiary? = null,
    /**
     * Che fare della taratura misurata sulle foto.
     *
     * L'unione misura, come effetto secondario, di quanto il gimbal si è mosso davvero rispetto
     * a quanto gli era stato chiesto. Correggere gli angoli qui rimette a posto *questa*
     * panoramica; scrivere la misura nel profilo del gimbal rimette a posto anche la
     * sovrapposizione dei prossimi scatti, che altrimenti resta più stretta di quella impostata.
     *
     * Passa di qui e non dal pacchetto `stitch` perché lo stitcher non deve sapere che esiste un
     * gimbal con un profilo salvato: lui misura e lo dice, decide chi lo ha chiamato.
     */
    private val onGimbalScale: (pan: Float, tilt: Float) -> Unit = { _, _ -> },
    /**
     * Il ritaglio del fotogramma misurato qui, da scrivere nel profilo.
     *
     * Va nella stessa direzione della scala del gimbal: una misura fatta sulle foto che rende
     * migliore la panoramica successiva. Senza, il pianificatore continua a distanziare gli
     * scatti su un fotogramma piu' largo di quello vero, e la sovrapposizione chiesta non e'
     * quella che si ottiene.
     */
    private val onFrameCrop: (crop: Float, tele: Boolean, declaredFov: Float) -> Unit = { _, _, _ -> },
    /**
     * La lente già nota per un campo di catalogo e un obiettivo: messa a mano, o misurata da
     * un'unione precedente. Quando è quella giusta l'unione parte da lì e non rimisura.
     */
    private val knownLens: (declaredFov: Float, tele: Boolean) -> KnownLens? = { _, _ -> null },
    /** La taratura del gimbal in vigore adesso: si scrive nei tag e serve a non correggere due volte. */
    private val gimbalScaleNow: () -> Pair<Float, Float> = { 1f to 1f },
    /** Gli angoli ricordati per nome di file, per le foto che il passaporto non ce l'hanno dentro. */
    private val shotDiary: ShotDiary? = null,
) {

    /**
     * La taratura da scrivere nei tag di questi scatti.
     *
     * Con gli angoli letti dalla camera non c'è taratura di mezzo: i gradi sono veri, e quello
     * che l'unione misurasse su queste foto non direbbe niente della navigazione a stima — anzi,
     * scritto nel profilo la guasterebbe. Lo zero nel tag lo dice a chi unirà il lavoro, anche
     * fra un mese: niente correzione da girare al gimbal.
     */
    private fun scaleForTags(angles: List<ShotAngle>): Pair<Float, Float> =
        if (angles.isNotEmpty() && angles.all { it.measured }) 0f to 0f else gimbalScaleNow()

    /**
     * Ricorda a che angolo è stata scattata ogni foto, sotto il nome che le ha dato la camera.
     *
     * Si chiama a sequenza finita, che la panoramica si unisca subito o no: è l'unico momento in
     * cui si sa, e da lì in poi vale per qualunque copia di quel file.
     */
    fun rememberAngles(angles: List<ShotAngle>, panoramaId: String, fovDegrees: Float) {
        rememberShots(
            angles.map { it.uri.orEmpty().substringAfterLast('/') },
            angles,
            panoramaId,
            fovDegrees,
        )
    }

    private fun rememberShots(names: List<String>, angles: List<ShotAngle>, panoramaId: String, fovDegrees: Float) {
        val (panScale, tiltScale) = scaleForTags(angles)
        val shots = names.zip(angles).mapIndexed { index, (name, angle) ->
            DiaryShot(
                name,
                PanoTag(
                    panoramaId = panoramaId,
                    index = index + 1,
                    count = angles.size,
                    panDegrees = angle.panDegrees,
                    tiltDegrees = angle.tiltDegrees,
                    fovDegrees = fovDegrees,
                    panScale = panScale,
                    tiltScale = tiltScale,
                ),
            )
        }
        shotDiary?.remember(shots.filter { it.name.isNotBlank() })
    }

    /** Il passaporto di una foto: quello che ha dentro, o quello che ci si ricorda di lei. */
    private fun tagOf(file: File, name: String = file.name): PanoTag? =
        PanoTags.read(file) ?: shotDiary?.find(name)

    suspend fun run(
        before: List<MediaItem>,
        after: List<MediaItem>,
        angles: List<ShotAngle>,
        horizontalFovDegrees: Float,
        fillNadir: Boolean = false,
        onProgress: (Float, String) -> Unit,
    ): Result<StitchUiState.Done> = withContext(Dispatchers.IO) {
        runCatching {
            require(angles.size >= 2) { "La panoramica ha prodotto meno di due scatti" }
            val paired = pairByUri(after, angles) ?: pairByArrival(before, after, angles)

            onProgress(0f, "Scarico ${paired.size} scatti")
            // L'identità del panorama finisce nell'EXIF di ogni copia scaricata: id, numero,
            // angoli esatti. Da lì in poi queste foto si riconoscono e si riuniscono da sole,
            // anche fra un mese, senza indovinare più niente.
            val panoramaId = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
                .format(java.util.Date())
            val shots = paired.mapIndexed { index, (item, angle) ->
                val file = media.cache(item) { fraction ->
                    onProgress(
                        DOWNLOAD_SHARE * (index + fraction) / paired.size,
                        "Scarico lo scatto ${index + 1} di ${paired.size}",
                    )
                }.getOrElse { throw IllegalStateException("Scaricamento di ${item.name} non riuscito: ${it.message}") }
                PanoTags.write(
                    file,
                    PanoTag(
                        panoramaId = panoramaId,
                        index = index + 1,
                        count = paired.size,
                        panDegrees = angle.panDegrees,
                        tiltDegrees = angle.tiltDegrees,
                        fovDegrees = horizontalFovDegrees,
                        panScale = scaleForTags(angles).first,
                        tiltScale = scaleForTags(angles).second,
                    ),
                )
                val attitude = InstaTrailer.readAttitude(file)
                PanoramaShot(
                    file = file,
                    panDegrees = angle.panDegrees,
                    tiltDegrees = angle.tiltDegrees,
                    label = "Scatto ${index + 1}",
                    measuredTiltDegrees = attitude?.pitchDegrees,
                    measuredRollDegrees = attitude?.rollDegrees,
                    fromCoordinates = true,
                )
            }

            stitchAndSave(
                shots,
                horizontalFovDegrees,
                fillNadir,
                scaleAtShot = scaleForTags(angles).takeIf { it.first > 0f },
                anglesMeasured = angles.all { it.measured },
            ) { fraction, message ->
                onProgress(DOWNLOAD_SHARE + (1f - DOWNLOAD_SHARE) * fraction, message)
            }
        }.onFailure { log.warn("PANORAMICA NON UNITA", it.message) }
    }

    /**
     * Scarica e marca gli scatti di una panoramica appena fatta, senza unirli: il job aspetta.
     *
     * L'unione sono minuti di calcolo e può aspettare la sera; lo scaricamento no, va fatto
     * finché la camera è lì. Gli scatti finiscono in `DCIM › Luna Ultra › Panoramiche/<id>`,
     * ognuno con il passaporto negli EXIF (id, ordine, angoli esatti): da quel momento il job
     * si unisce da solo quando lo si lancia, anche dopo un riavvio dell'app.
     */
    suspend fun collectForJob(
        before: List<MediaItem>,
        after: List<MediaItem>,
        angles: List<ShotAngle>,
        horizontalFovDegrees: Float,
        panoramaId: String,
        onProgress: (Float, String) -> Unit,
    ): Result<List<File>> = withContext(Dispatchers.IO) {
        runCatching {
            require(angles.size >= 2) { "La panoramica ha prodotto meno di due scatti" }
            val paired = pairByUri(after, angles) ?: pairByArrival(before, after, angles)
            rememberShots(paired.map { it.first.name }, paired.map { it.second }, panoramaId, horizontalFovDegrees)
            val dir = jobDirFor(panoramaId)
            // Tutto il lavoro sporco — file parziale, riscrittura EXIF — avviene in una
            // cartella privata dell'app: in DCIM Android nega i nomi non-media (il «.part»
            // dello scaricamento falliva con EPERM) e anche i file d'appoggio dell'EXIF.
            // Nella cartella pubblica arriva una sola copia, già finita, col suo nome .jpg.
            val workshop = File(context.cacheDir, "panojob").apply { mkdirs() }
            val files = paired.mapIndexed { index, (item, angle) ->
                val draft = File(workshop, item.name)
                media.downloadInto(item, draft) { fraction ->
                    onProgress(
                        (index + fraction) / paired.size,
                        "Scarico lo scatto ${index + 1} di ${paired.size}",
                    )
                }.getOrElse { throw IllegalStateException("Scaricamento di ${item.name} non riuscito: ${it.message}") }
                PanoTags.write(
                    draft,
                    PanoTag(
                        panoramaId = panoramaId,
                        index = index + 1,
                        count = paired.size,
                        panDegrees = angle.panDegrees,
                        tiltDegrees = angle.tiltDegrees,
                        fovDegrees = horizontalFovDegrees,
                        panScale = scaleForTags(angles).first,
                        tiltScale = scaleForTags(angles).second,
                    ),
                )
                locations?.stampFile(draft, item.takenAtMs)
                val stored = storeInJobDirectory(draft, item.name, dir, panoramaId)
                draft.delete()
                stored
            }
            MediaScannerConnection.scanFile(
                context,
                files.map { it.absolutePath }.toTypedArray(),
                null,
                null,
            )
            log.info(
                "PANORAMICA MESSA IN CODA",
                "${files.size} scatti in ${dir.path}. L'unione parte dalla scheda dei job, quando si vuole.",
            )
            files
        }.onFailure { log.warn("PANORAMICA NON MESSA IN CODA", it.message) }
    }

    /**
     * Mette in coda delle foto **scelte a mano** dalla galleria della camera.
     *
     * È il banco di prova voluto: un gruppo di scatti difficili — il bambù di lato, la
     * controluce, il muro vicino — si scarica una volta sola e resta lì come job. Da quel
     * momento la stessa terna si può riunire quante volte si vuole, provando ricette diverse
     * senza rifare né gli scatti né lo scaricamento.
     *
     * A differenza di una panoramica pianificata, qui gli angoli veri non ci sono e non si
     * scrive nessun passaporto EXIF: sarebbe un angolo inventato spacciato per misura, e
     * l'unione gli crederebbe. Senza passaporto l'unione sa di dover indovinare il passo e
     * cerca largo, che è la cosa giusta da fare con delle foto raccolte a mano.
     */
    suspend fun collectChosenForJob(
        items: List<MediaItem>,
        panoramaId: String,
        onProgress: (Float, String) -> Unit,
    ): Result<List<File>> = withContext(Dispatchers.IO) {
        runCatching {
            require(items.size >= 2) { "Servono almeno due foto per un job di unione" }
            val dir = jobDirFor(panoramaId)
            val workshop = File(context.cacheDir, "panojob").apply { mkdirs() }
            val files = items.mapIndexed { index, item ->
                val draft = File(workshop, item.name)
                media.downloadInto(item, draft) { fraction ->
                    onProgress(
                        (index + fraction) / items.size,
                        "Scarico la foto ${index + 1} di ${items.size}",
                    )
                }.getOrElse { throw IllegalStateException("Scaricamento di ${item.name} non riuscito: ${it.message}") }
                locations?.stampFile(draft, item.takenAtMs)
                val stored = storeInJobDirectory(draft, item.name, dir, panoramaId)
                draft.delete()
                stored
            }
            MediaScannerConnection.scanFile(context, files.map { it.absolutePath }.toTypedArray(), null, null)
            log.info(
                "JOB DI PROVA CREATO",
                "${files.size} foto scelte a mano in ${dir.path}. Coordinate di scatto note per " +
                    "${files.count { tagOf(it) != null }}. Si rilancia quante volte si vuole.",
            )
            files
        }.onFailure { log.warn("JOB DI PROVA NON CREATO", it.message) }
    }

    /**
     * Un job dalle foto che stanno già sul telefono, messe **in ordine di scatto**.
     *
     * L'ordine non si chiede all'utente e non si prende dal selettore: il selettore di sistema
     * restituisce quello che gli pare — l'ordine dei tocchi su alcuni gestori di file, quello
     * alfabetico su altri — e sbagliarlo significa disporre le foto a ventaglio nel posto
     * sbagliato, perché è la posizione nella fila a decidere il pan assunto.
     *
     * L'ordine vero ce l'hanno le foto addosso: l'istante dello scatto negli EXIF, al
     * millesimo quando c'è il campo dei sottomultipli. Chi non ce l'ha ripiega sulla data del
     * file, e a parità di tutto sul nome.
     */
    suspend fun collectPickedForJob(
        sources: List<PickedPhoto>,
        panoramaId: String,
        horizontalFovDegrees: Float,
        onProgress: (Float, String) -> Unit,
    ): Result<List<PickedGroup>> = withContext(Dispatchers.IO) {
        runCatching {
            require(sources.size >= 2) { "Servono almeno due foto per un job di unione" }

            // La strada buona: le foto stanno gia` sul telefono e sono leggibili dove sono.
            //
            // Copiarle vorrebbe dire tenere due volte gli stessi megabyte per lavorarci sopra,
            // e non serve a niente: il lavoro deve poterle **rileggere** domani, non
            // possederle. Qui non si scrive niente da nessuna parte — si legge e basta.
            val originals = sources.map { it.original }
            if (originals.all { it != null && it.canRead() }) {
                val here = originals.map { it!! }
                log.info(
                    "FOTO DEL TELEFONO · NESSUNA COPIA",
                    "${here.size} foto lette dove sono: " + here.joinToString(" · ") { it.name } +
                        ". Nessun doppione, gli originali non vengono toccati.",
                )
                return@runCatching groupsFor(
                    files = here,
                    names = sources.map { it.name },
                    panoramaId = panoramaId,
                    horizontalFovDegrees = horizontalFovDegrees,
                    ours = false,
                    onProgress = onProgress,
                )
            }
            log.info(
                "FOTO DEL TELEFONO · COPIA NECESSARIA",
                "Almeno una foto non e` leggibile dove sta (cloud, o un fornitore che non " +
                    "espone un percorso): si lavora su copie, che spariscono a panoramica fatta.",
            )

            val workshop = File(context.cacheDir, "panopick").apply { mkdirs() }
            workshop.listFiles()?.forEach { it.delete() }

            // Prima si copiano — un URI non si rilegge due volte con la stessa tranquillità —
            // e poi si guarda dentro per sapere quando sono state scattate.
            //
            // In parallelo: copiare è aspettare il disco, non calcolare, e nove foto da otto
            // megabyte una dopo l'altra sono nove attese messe in fila per niente. A quattro
            // per volta il disco lavora mentre l'altra copia si chiude, e il conto
            // dell'avanzamento sale a ogni foto finita, non a ogni foto cominciata.
            val done = java.util.concurrent.atomic.AtomicInteger(0)
            val drafts = coroutineScope {
                sources.withIndex().chunked(COPY_BATCH).flatMap { batch ->
                    batch.map { (index, source) ->
                        async(Dispatchers.IO) {
                            currentCoroutineContext().ensureActive()
                            val draft = File(workshop, "scelta-%03d.jpg".format(index))
                            source.copyInto(draft)
                            check(draft.length() > 0L) { "la foto ${index + 1} è arrivata vuota" }
                            // Due terzi della barra alla copia, il resto al riconoscimento:
                            // così l'avanzamento non torna indietro a metà strada.
                            onProgress(
                                0.65f * done.incrementAndGet() / sources.size,
                                "Copio le foto (${done.get()} di ${sources.size})",
                            )
                            draft to source.name
                        }
                    }.awaitAll()
                }
            }

            val drafted = drafts.map { it.first }
            groupsFor(
                files = drafted,
                names = drafts.map { it.second },
                panoramaId = panoramaId,
                horizontalFovDegrees = horizontalFovDegrees,
                ours = true,
                onProgress = onProgress,
            ).also { drafted.forEach { draft -> draft.delete() } }
        }.onFailure { log.warn("JOB DA FOTO DEL TELEFONO NON CREATO", it.message) }
    }

    /**
     * Dalle foto ai lavori: in ordine di scatto, divise per panoramica.
     *
     * Lo stesso giro vale per le foto lette dove sono e per le copie: cambia solo se alla fine
     * i file vanno messi nella cartella del lavoro ([ours]) o lasciati dove stanno. Tenerlo in
     * un posto solo è ciò che impedisce alle due strade di comportarsi in modo diverso su
     * qualcosa che diverso non è.
     */
    private suspend fun groupsFor(
        files: List<File>,
        names: List<String>,
        panoramaId: String,
        horizontalFovDegrees: Float,
        ours: Boolean,
        onProgress: (Float, String) -> Unit,
    ): List<PickedGroup> {
        val order = files.indices.sortedWith(
            compareBy({ captureInstant(files[it]) }, { names[it] }),
        )
        val ordered = order.map { files[it] }
        log.info(
            "FOTO DEL TELEFONO · IN ORDINE DI SCATTO",
            order.joinToString(" · ") { index ->
                "${names[index]} (${SimpleDateFormat("HH:mm:ss", Locale.ITALIAN).format(Date(captureInstant(files[index])))})"
            },
        )

        // Quante panoramiche ci sono qui dentro? Non è detto che sia una.
        //
        // Chi sceglie le foto dalla cartella del telefono ne prende volentieri di troppo,
        // perché gli scatti di momenti diversi stanno di fianco. Un tempo finivano tutte nello
        // stesso lavoro e le estranee allargavano la tela per stare in un angolo; poi si
        // teneva solo il gruppo più grande e le altre si buttavano. Ma se le altre sono una
        // panoramica per conto loro, buttarle è sbagliato quanto tenerle: si fa **un lavoro
        // per ciascuna**, e chi le ha scelte decide quale unire.
        onProgress(0.7f, "Guardo quante panoramiche sono")
        // Se lo dicono gli scatti non si guarda: ogni passaporto porta il nome della sua panoramica.
        val tags = order.map { tagOf(files[it], names[it]) }
        val groups = if (tags.all { it != null }) {
            ordered.indices.groupBy { tags[it]!!.panoramaId }.values.filter { it.size >= 2 }
        } else {
            groupsOf(ordered, horizontalFovDegrees, onProgress)
        }
        val alone = ordered.indices.filter { index -> groups.none { index in it } }
        if (alone.isNotEmpty()) {
            log.warn(
                "FOTO DEL TELEFONO · FUORI DA TUTTE",
                "${alone.size} foto non hanno dettagli in comune con nessun'altra: " +
                    alone.joinToString(" · ") { names[order[it]] } +
                    ". Una foto da sola non è una panoramica, e restano fuori.",
            )
        }

        return groups.mapIndexed { position, group ->
            val id = if (position == 0) panoramaId else "$panoramaId-${position + 1}"
            val kept = if (!ours) {
                // Niente da spostare: le foto restano dove sono, il lavoro si segna dove.
                group.map { ordered[it] }
            } else {
                val dir = jobDirFor(id)
                group.mapIndexed { place, index ->
                    // Il nome porta la posizione: la cartella del lavoro si legge in ordine, e
                    // il nome originale resta lì accanto per ritrovare la foto di partenza.
                    storeInJobDirectory(ordered[index], "%02d-%s".format(place + 1, names[order[index]]), dir, id)
                }
            }
            if (ours) {
                MediaScannerConnection.scanFile(context, kept.map { it.absolutePath }.toTypedArray(), null, null)
            }
            log.info(
                "JOB DA FOTO DEL TELEFONO",
                "Panoramica ${position + 1} di ${groups.size}: ${kept.size} foto" +
                    if (ours) " copiate in ${kept.firstOrNull()?.parent}." else " lette dove sono.",
            )
            PickedGroup(id, kept, ours)
        }
    }

    /**
     * Quali foto stanno insieme, senza unirne nemmeno una.
     *
     * È lo stesso riconoscimento che poi metterà le foto a posto, chiesto qui per una domanda
     * più semplice: chi si tiene per mano con chi. Costa poco — tre decimi di secondo su sei
     * foto — e vale il momento giusto: appena scelte, quando l'utente sta ancora guardando, e
     * non un'ora dopo quando lancia l'unione e scopre che mancava metà panoramica.
     *
     * Se il riconoscimento non funziona non si inventa niente: tutte insieme, come prima.
     */
    private suspend fun groupsOf(
        files: List<File>,
        horizontalFovDegrees: Float,
        onProgress: (Float, String) -> Unit,
    ): List<List<Int>> {
        if (files.size < 2) return listOf(files.indices.toList())
        val attitudes = files.map { InstaTrailer.readAttitude(it) }
        val frames = readLayoutFrames(files, attitudes, attitudes.all { it != null }) { _, message ->
            onProgress(0.75f, message)
        } ?: return listOf(files.indices.toList())
        val layout = PanoLayoutFinder.solve(
            frames = frames,
            horizontalFovDegrees = horizontalFovDegrees,
            onProgress = { fraction, message -> onProgress(0.75f + 0.2f * fraction, message) },
        )
        return layout.groups.ifEmpty { listOf(files.indices.toList()) }
    }

    /**
     * Quando è stata scattata una foto, al millesimo quando si può saperlo.
     *
     * L'EXIF porta la data dello scatto con la precisione del secondo, e su una panoramica
     * scattata a mano due foto nello stesso secondo capitano: per quelle c'è
     * `SubSecTimeOriginal`, i decimi e centesimi che l'apparecchio scrive a parte. Senza EXIF
     * resta la data del file, che è quella della copia — buona solo a non cambiare l'ordine.
     */
    private fun captureInstant(file: File): Long {
        val exif = runCatching { ExifInterface(file) }.getOrNull() ?: return file.lastModified()
        val stamp = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
            ?: exif.getAttribute(ExifInterface.TAG_DATETIME)
            ?: return file.lastModified()
        val seconds = runCatching {
            SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).parse(stamp)?.time
        }.getOrNull() ?: return file.lastModified()
        val subSec = exif.getAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL)
            ?.take(3)?.padEnd(3, '0')?.toLongOrNull() ?: 0L
        return seconds + subSec.coerceIn(0L, 999L)
    }

    /**
     * La copia finale nella cartella del job, con il ripiego sulla memoria dell'app.
     *
     * In DCIM alcuni Android negano la scrittura: allora il job vive nella cartella privata.
     * Meno in vista, ma vive — ed è meglio di un job che non nasce.
     */
    private fun storeInJobDirectory(draft: File, name: String, dir: File, panoramaId: String): File {
        val target = File(dir, name)
        return runCatching {
            draft.inputStream().use { input ->
                FileOutputStream(target).use { output -> input.copyTo(output) }
            }
            check(target.length() == draft.length()) {
                "copia incompleta (${target.length()} su ${draft.length()} byte)"
            }
            target
        }.getOrElse { denied ->
            log.warn("Copia di $name in ${dir.path} negata: ${denied.message}", "Uso la memoria dell'app.")
            runCatching { target.delete() }
            val privateDir = File(context.getExternalFilesDir(null), "$JOB_FOLDER/$panoramaId")
                .apply { mkdirs() }
            draft.copyTo(File(privateDir, name), overwrite = true)
        }
    }

    /**
     * La cartella degli scatti di un job: visibile e fuori dalla cache, perché deve durare.
     *
     * Prima scelta `DCIM › Luna Ultra › Panoramiche/<id>` — dove l'utente la vede e la
     * ritrova. Su Android 10, l'unica versione che nega la scrittura diretta in DCIM, si
     * ripiega sulla memoria esterna dell'app: il job funziona uguale, solo meno in vista.
     */
    private fun jobDirFor(panoramaId: String): File {
        val public = File(
            File(Environment.getExternalStoragePublicDirectory(GALLERY_ROOT), GALLERY_FOLDER),
            "$JOB_FOLDER/$panoramaId",
        )
        if (public.isDirectory || public.mkdirs()) return public
        val fallback = File(context.getExternalFilesDir(null), "$JOB_FOLDER/$panoramaId")
        fallback.mkdirs()
        log.warn("Cartella pubblica dei job non scrivibile: uso ${fallback.path}")
        return fallback
    }

    /**
     * Butta via gli scatti temporanei di un job riuscito, e la loro cartella se resta vuota.
     *
     * Si chiama solo a panoramica salvata: finché l'unione non è andata a buon fine gli
     * scatti non si toccano, e un job annullato li lascia dove sono.
     */
    fun discardJobFiles(paths: List<String>) {
        val files = paths.map(::File)
        files.forEach { runCatching { it.delete() } }
        files.mapNotNull { it.parentFile }.distinct().forEach { dir ->
            if (dir.list()?.isEmpty() == true) runCatching { dir.delete() }
        }
        // La galleria di sistema va avvisata: senza, mostrerebbe miniature di file spariti.
        MediaScannerConnection.scanFile(context, paths.toTypedArray(), null, null)
    }

    /**
     * Unisce dei file già sul telefono, nell'ordine dato, come una fila orizzontale.
     *
     * È il banco di prova dell'unione: si lavora sugli scatti che ci sono già, senza rifare la
     * panoramica ogni volta. Gli angoli veri non ci sono, quindi si assume quello che una fila
     * di scatti è: passi uguali da sinistra a destra, larghi quanto il campo visivo meno la
     * sovrapposizione scelta. Il resto lo trova l'allineamento, che parte con otto gradi di
     * finestra e i punti di controllo per la rifinitura.
     */
    suspend fun runOnFiles(
        files: List<File>,
        horizontalFovDegrees: Float,
        overlapPercent: Int,
        fillNadir: Boolean = false,
        shotAtMs: Long = System.currentTimeMillis(),
        tuning: StitchTuning = StitchTuning(),
        testMode: Boolean = false,
        /** La fase intermedia: scegliere da dove guardare la panoramica, guardandola. */
        onPreview: (suspend (PanoramaPreview) -> AfterPreview)? = null,
        /** Il punto di vista gia` scelto per questo lavoro, se qualcuno l'ha scelto. */
        view: PanoramaView? = null,
        onProgress: (Float, String) -> Unit,
    ): Result<StitchUiState.Done> = withContext(Dispatchers.IO) {
        runCatching {
            require(files.size >= 2) { "Servono almeno due foto da unire" }

            // Se ogni foto porta il passaporto della stessa panoramica, non c'è niente da
            // indovinare: ordine dai numeri, angoli esatti dai tag, ricerca stretta.
            val tags = files.map { tagOf(it) }
            val sameId = tags.all { it != null } &&
                tags.mapNotNull { it?.panoramaId }.distinct().size == 1
            if (sameId) {
                val ordered = files.zip(tags).sortedBy { it.second!!.index }
                val fov = ordered.first().second!!.fovDegrees.takeIf { it > 10f } ?: horizontalFovDegrees
                val shots = ordered.map { (file, tag) ->
                    val attitude = InstaTrailer.readAttitude(file)
                    PanoramaShot(
                        file = file,
                        panDegrees = tag!!.panDegrees,
                        tiltDegrees = tag.tiltDegrees,
                        label = "Foto ${tag.index}",
                        measuredTiltDegrees = attitude?.pitchDegrees,
                        measuredRollDegrees = attitude?.rollDegrees,
                        fromCoordinates = true,
                    )
                }
                log.info(
                    "UNIONE MANUALE · FOTO RICONOSCIUTE",
                    "Panorama ${ordered.first().second!!.panoramaId}: ${shots.size} foto con angoli " +
                        "di scatto (${files.count { PanoTags.read(it) != null }} dai file, gli altri dal " +
                        "diario dell'app). Niente ipotesi, ricerca stretta.\n" + coordinatesOf(shots),
                )
                return@runCatching if (testMode) {
                    stitchTestVariants(shots, fov, wideSearch = false, shotAtMs = shotAtMs, base = tuning, onProgress = onProgress)
                } else {
                    stitchAndSave(
                        shots,
                        fov,
                        fillNadir = fillNadir,
                        shotAtMs = shotAtMs,
                        tuning = tuning,
                        scaleAtShot = ordered.first().second!!
                            .let { it.panScale to it.tiltScale }
                            .takeIf { it.first > 0f && it.second > 0f },
                        // Scala zero nel passaporto: angoli letti dalla camera (vedi PanoTag).
                        anglesMeasured = ordered.all { it.second!!.panScale == 0f && it.second!!.tiltScale == 0f },
                        onPreview = onPreview,
                        view = view,
                        onProgress = onProgress,
                    )
                }
            }

            // Niente passaporto EXIF: sono foto qualsiasi, prese dal telefono o da una
            // galleria. Ma se a scattarle è stata la Luna, in coda al file c'è lo stesso la
            // traccia inerziale — ed è la metà più importante di quello che avrebbe detto il
            // gimbal. L'inclinazione e il rollio arrivano dalla gravità, che non si sbaglia e
            // non ha bisogno di taratura; resta da indovinare solo il pan.
            val attitudes = files.map { InstaTrailer.readAttitude(it) }
            val discovered = discoverShots(files, attitudes, horizontalFovDegrees, overlapPercent, onProgress)
            val shots = withCoordinates(files, tags, attitudes, discovered)
            if (testMode) {
                stitchTestVariants(shots, horizontalFovDegrees, wideSearch = true, shotAtMs = shotAtMs, base = tuning, onProgress = onProgress)
            } else {
                stitchAndSave(
                    shots, horizontalFovDegrees, fillNadir = false, wideSearch = true,
                    shotAtMs = shotAtMs, tuning = tuning, onPreview = onPreview, view = view,
                    onProgress = onProgress,
                )
            }
        }.onFailure { log.warn("PANORAMICA NON UNITA", it.message) }
    }

    private fun coordinatesOf(shots: List<PanoramaShot>): String = shots.joinToString(" · ") {
        "%s %+.1f°/%+.1f°%s".format(
            it.label,
            it.panDegrees,
            it.tiltDegrees,
            if (it.fromCoordinates) "" else " (ritrovata)",
        )
    }

    /**
     * Quando le coordinate ci sono solo per alcune foto, quelle si usano lo stesso.
     *
     * Bastava una foto senza passaporto e si ripartiva da zero per tutte, buttando angoli esatti
     * che c'erano. Ora chi li ha li tiene, e gli altri si mettono al posto trovato guardandole.
     * La ricerca resta larga, perché per questi ultimi il posto è un'ipotesi.
     */
    private fun withCoordinates(
        files: List<File>,
        tags: List<PanoTag?>,
        attitudes: List<ShotAttitude?>,
        discovered: List<PanoramaShot>,
    ): List<PanoramaShot> {
        val known = tags.filterNotNull()
        if (known.size < 2 || known.map { it.panoramaId }.distinct().size != 1) return discovered
        val byFile = discovered.associateBy { it.file }
        val merged = mergeSpots(
            written = tags.map { tag -> tag?.let { Spot(it.panDegrees, it.tiltDegrees) } },
            seen = files.map { file -> byFile[file]?.let { Spot(it.panDegrees, it.tiltDegrees) } },
        )
        if (merged == null) {
            log.warn(
                "UNIONE MANUALE · COORDINATE NON USATE",
                "${known.size} foto su ${files.size} hanno le coordinate di scatto, ma non vanno " +
                    "d'accordo con i dettagli che le foto hanno in comune: comandano i dettagli.",
            )
            return discovered
        }
        val gravity = attitudes.all { it != null }
        val shots = files.indices.mapNotNull { index ->
            val spot = merged[index] ?: return@mapNotNull null
            PanoramaShot(
                file = files[index],
                panDegrees = spot.panDegrees,
                tiltDegrees = spot.tiltDegrees,
                label = byFile[files[index]]?.label ?: "Foto ${index + 1}",
                measuredTiltDegrees = if (gravity) attitudes[index]?.pitchDegrees else null,
                measuredRollDegrees = if (gravity) attitudes[index]?.rollDegrees else null,
                fromCoordinates = tags[index] != null,
            )
        }
        log.info(
            "UNIONE MANUALE · COORDINATE PARZIALI",
            "${known.size} foto su ${files.size} con le coordinate di scatto, le altre messe intorno " +
                "a loro.\n" + coordinatesOf(shots),
        )
        return shots
    }

    /**
     * Dove stanno delle foto che non lo dicono: glielo si chiede alle foto stesse.
     *
     * Per le panoramiche scattate dall'app gli angoli sono nei tag e non c'è niente da
     * scoprire. Qui no: e l'ordine con cui arrivano **non è un'informazione**. Può essere
     * l'ordine dei tocchi, quello alfabetico, quello di scansione della cartella; e anche
     * fosse l'ordine di scatto, direbbe la successione, non la forma — su più file nessun
     * ordine lineare dice che la sesta foto sta *sopra* la prima invece che a destra.
     *
     * [PanoLayoutFinder] ritrova gli stessi dettagli in coppie di foto e da lì misura di
     * quanti gradi una sta più in là dell'altra: le giunzioni sicure fanno un albero, e le
     * posizioni si propagano. Le foto restano dove le mette il riconoscimento, non dove le
     * mette l'ordine.
     *
     * L'inclinazione, quando la traccia inerziale c'è, non si stima nemmeno qui: viene dalla
     * gravità, che è l'unica misura assoluta di tutto il giro.
     */
    private suspend fun discoverShots(
        files: List<File>,
        attitudes: List<ShotAttitude?>,
        horizontalFovDegrees: Float,
        overlapPercent: Int,
        onProgress: (Float, String) -> Unit,
    ): List<PanoramaShot> {
        val known = attitudes.count { it != null }
        if (known in 1 until files.size) {
            log.info(
                "UNIONE MANUALE",
                "Solo $known foto su ${files.size} portano la traccia inerziale: " +
                    "l'inclinazione viene riconosciuta come il resto.",
            )
        }
        // Tutte o nessuna: mescolare inclinazioni misurate e inclinazioni riconosciute
        // significherebbe ancorare metà panoramica a un orizzonte e metà a un altro.
        val useGravity = known == files.size
        val layoutFrames = readLayoutFrames(files, attitudes, useGravity, onProgress)
            ?: return evenRow(files, horizontalFovDegrees, overlapPercent)

        val startedAt = System.currentTimeMillis()
        var timing: PanoLayoutFinder.Timing? = null
        val layout = PanoLayoutFinder.solve(
            frames = layoutFrames,
            horizontalFovDegrees = horizontalFovDegrees,
            onProgress = { fraction, message -> onProgress(0.02f + 0.06f * fraction, message) },
            onTiming = { timing = it },
        )
        val seconds = (System.currentTimeMillis() - startedAt) / 1000f

        if (layout.links.isEmpty()) {
            log.warn(
                "UNIONE MANUALE · POSTO NON TROVATO",
                "Nessuna coppia di foto ha dettagli in comune riconoscibili. " +
                    "Si torna alla fila a passi uguali, e l'unione cerca larga.",
            )
            return evenRow(files, horizontalFovDegrees, overlapPercent)
        }

        log.info(
            "UNIONE MANUALE · POSTO TROVATO DALLE FOTO",
            buildString {
                append("${files.size} foto messe a posto riconoscendo i dettagli, senza fidarsi ")
                append("dell'ordine. ")
                timing?.let {
                    append("%d dettagli su %d coppie: riconoscimento %.1f s, abbinamenti %.1f s "
                        .format(it.features, it.pairs, it.detectMillis / 1000f, it.matchMillis / 1000f))
                    append("(%.1f s in tutto). ".format(seconds))
                }
                append(
                    layout.spots.mapIndexed { index, spot ->
                        "%s %+.0f°/%+.0f°%s".format(
                            layoutFrames[index].label,
                            spot.panDegrees,
                            spot.tiltDegrees,
                            if (spot.placed) "" else " (ripiego)",
                        )
                    }.joinToString(" · "),
                )
                layout.notes.forEach { append("\n").append(it) }
            },
        )

        // Solo il gruppo scelto. Chi non ci sta dentro non viene messo di fianco per non
        // lasciarlo indietro: verrebbe una tela larga il doppio con due scatti in un angolo
        // che non c'entrano niente. Meglio una panoramica vera con meno foto.
        val kept = files.indices.filter { layout.spots[it].placed }
        if (kept.size < 2) {
            log.warn(
                "UNIONE MANUALE · UN GRUPPO SOLO NON C'È",
                "Nessun insieme di due o più foto si tiene per mano. Si prova con tutte, " +
                    "assumendo una fila.",
            )
            return evenRow(files, horizontalFovDegrees, overlapPercent)
        }
        if (kept.size < files.size) {
            log.warn(
                "UNIONE MANUALE · NON TUTTE INSIEME",
                "Unisco ${kept.size} foto su ${files.size}: " +
                    kept.joinToString(" · ") { layoutFrames[it].label } +
                    ". Le altre non hanno dettagli in comune con queste — se erano una " +
                    "panoramica per conto loro, falle in un job a parte.",
            )
        }
        return kept.map { index ->
            val spot = layout.spots[index]
            PanoramaShot(
                file = files[index],
                panDegrees = spot.panDegrees,
                tiltDegrees = spot.tiltDegrees,
                label = layoutFrames[index].label,
                measuredTiltDegrees = if (useGravity) attitudes[index]?.pitchDegrees else null,
                measuredRollDegrees = if (useGravity) attitudes[index]?.rollDegrees else null,
            )
        }
    }

    /**
     * Le foto ridotte a luminanza, per il solo scopo di capire dove stanno.
     *
     * Seicento pixel di lato lungo: sopra non si riconosce niente di più — i dettagli sono
     * macchie di qualche pixel, non pixel — e sotto cominciano a sparire. Il colore non serve,
     * e costa tre volte tanto in memoria e in letture.
     */
    private suspend fun readLayoutFrames(
        files: List<File>,
        attitudes: List<ShotAttitude?>,
        useGravity: Boolean,
        onProgress: (Float, String) -> Unit,
    ): List<LayoutFrame>? = withContext(Dispatchers.IO) {
        runCatching {
            files.mapIndexed { index, file ->
                currentCoroutineContext().ensureActive()
                onProgress(0.01f, "Guardo la foto ${index + 1} di ${files.size}")
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.absolutePath, bounds)
                val options = BitmapFactory.Options().apply {
                    inSampleSize = sampleSizeFor(max(bounds.outWidth, bounds.outHeight), LAYOUT_LONG_SIDE)
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                val raw = BitmapFactory.decodeFile(file.absolutePath, options)
                    ?: error("non riesco a leggere ${file.name}")
                val turned = runCatching {
                    it.persoft.lunaultra.media.applyExifOrientation(raw, ExifInterface(file))
                }.getOrDefault(raw)
                val width = turned.width
                val height = turned.height
                val pixels = IntArray(width * height)
                turned.getPixels(pixels, 0, width, 0, 0, width, height)
                turned.recycle()
                val gray = ByteArray(width * height)
                for (i in pixels.indices) {
                    val colour = pixels[i]
                    // La solita pesata: l'occhio vede il verde più del rosso e il rosso più del blu.
                    gray[i] = (
                        (((colour shr 16) and 0xFF) * 77 +
                            ((colour shr 8) and 0xFF) * 151 +
                            (colour and 0xFF) * 28) shr 8
                        ).toByte()
                }
                LayoutFrame(
                    label = "Foto ${index + 1}",
                    gray = gray,
                    width = width,
                    height = height,
                    knownTiltDegrees = if (useGravity) attitudes[index]?.pitchDegrees else null,
                    rollDegrees = if (useGravity) attitudes[index]?.rollDegrees ?: 0f else 0f,
                )
            }
        }.onFailure {
            log.warn("UNIONE MANUALE", "Non sono riuscito a guardare le foto in piccolo: ${it.message}")
        }.getOrNull()
    }

    /** Il ripiego: una fila sola, passo assunto dal campo visivo e dalla sovrapposizione. */
    private fun evenRow(
        files: List<File>,
        horizontalFovDegrees: Float,
        overlapPercent: Int,
    ): List<PanoramaShot> {
        val stepDegrees = horizontalFovDegrees * (1f - overlapPercent.coerceIn(5, 90) / 100f)
        val start = -stepDegrees * (files.size - 1) / 2f
        log.info(
            "UNIONE MANUALE",
            "${files.size} foto nell'ordine dato · passo assunto %.1f° (FOV %.1f°, sovrapposizione $overlapPercent%%)"
                .format(stepDegrees, horizontalFovDegrees),
        )
        return files.mapIndexed { index, file ->
            PanoramaShot(
                file = file,
                panDegrees = start + index * stepDegrees,
                tiltDegrees = 0f,
                label = "Foto ${index + 1}",
            )
        }
    }

    /**
     * La lente da usare. Il ritaglio salvato vale solo per le foto col passaporto: delle altre non
     * si sa nemmeno se le ha scattate la Luna. Il campo messo a mano vale sempre.
     */
    private fun lensFor(declaredFov: Float, wideSearch: Boolean): KnownLens? =
        knownLens(declaredFov, LunaOptics.isTele(LunaOptics.zoomForCatalogFov(declaredFov)))
            ?.takeIf { it.manual || !wideSearch }

    private suspend fun stitchAndSave(
        shots: List<PanoramaShot>,
        horizontalFovDegrees: Float,
        fillNadir: Boolean,
        wideSearch: Boolean = false,
        shotAtMs: Long = System.currentTimeMillis(),
        tuning: StitchTuning = StitchTuning(),
        /** Con che taratura erano state scattate queste foto; null se non lo sappiamo. */
        scaleAtShot: Pair<Float, Float>? = null,
        /** Gli angoli li ha letti la camera: vedi [PanoramaStitcher.stitch]. */
        anglesMeasured: Boolean = false,
        /** La fase intermedia, se c'è chi la sa mostrare. Senza, la cucitura va dritta. */
        onPreview: (suspend (PanoramaPreview) -> AfterPreview)? = null,
        /** Il punto di vista già scelto: si cuce e basta, senza fermarsi a chiedere. */
        view: PanoramaView? = null,
        onProgress: (Float, String) -> Unit,
    ): StitchUiState.Done {
        // La memoria si misura adesso, non all'avvio: quanta ne sia libera dipende da cosa
        // stava facendo il telefono un minuto fa.
        val stitcher = PanoramaStitcher(onProgress, tuning, MemoryBudget.measure(context))
        val tele = LunaOptics.isTele(LunaOptics.zoomForCatalogFov(horizontalFovDegrees))
        val outcome = stitcher
            .stitch(
                shots,
                horizontalFovDegrees,
                fillNadir,
                wideSearch,
                anglesMeasured = anglesMeasured,
                onPreview = onPreview,
                view = view,
                knownLens = lensFor(horizontalFovDegrees, wideSearch),
            )
            .getOrThrow()
        // La correzione da girare al profilo del gimbal, resa ripetibile.
        //
        // Quello che l'unione misura è quanto il gimbal ha sbagliato **con la taratura di
        // allora**. Se da allora la taratura è cambiata — perché una prima unione l'aveva già
        // corretta — riapplicare la misura intera vorrebbe dire correggere due volte lo stesso
        // errore. Riunendo tre volte le stesse foto, 1,31 diventerebbe 2,25 e il gimbal
        // comincerebbe a mancare i finecorsa.
        //
        // Il rapporto fra la taratura di allora e quella di adesso rimette le cose a posto: la
        // prima volta vale uno e passa la misura intera, la seconda vale l'inverso della misura
        // e la annulla. Senza sapere con che taratura erano state scattate — foto vecchie, senza
        // il campo nel tag — non si tocca niente e ci si limita a raccontarlo nel verdetto.
        val panScale = outcome.report.gimbalScalePan
        val tiltScale = outcome.report.gimbalScaleTilt
        // Un asse alla volta: la gravità può dare il verticale anche quando le immagini non
        // danno l'orizzontale, e viceversa. L'asse non misurato passa con fattore uno, che
        // significa «questo lascialo com'è».
        if ((panScale != null || tiltScale != null) && scaleAtShot != null) {
            val (panNow, tiltNow) = gimbalScaleNow()
            onGimbalScale(
                panScale?.let {
                    GimbalCalibrationProfile.repeatableCorrection(it, scaleAtShot.first, panNow)
                } ?: 1f,
                tiltScale?.let {
                    GimbalCalibrationProfile.repeatableCorrection(it, scaleAtShot.second, tiltNow)
                } ?: 1f,
            )
        }
        outcome.report.measuredFrameCropFactor?.let { crop ->
            onFrameCrop(crop, tele, horizontalFovDegrees)
            log.info(
                "FOTOGRAMMA MISURATO · ${if (tele) "TELEOBIETTIVO" else "LENTE PRINCIPALE"}",
                "La camera consegna il %.1f%% del fotogramma dichiarato. Si misura una volta sola: da adesso il "
                    .format(crop * 100f) +
                    "pianificatore distanzia gli scatti su questa larghezza: la sovrapposizione " +
                    "chiesta diventa quella ottenuta.",
            )
        }
        val unaligned = outcome.report.refinements.count { it.contains("resta dov'era") }
        if (unaligned > 0) {
            log.warn(
                "GIUNZIONI NON ALLINEATE",
                "$unaligned foto non hanno trovato un combaciamento affidabile e sono rimaste " +
                    "alla posizione ipotizzata: lì la panoramica è incollata a secco.",
            )
        }
        val name = save(outcome.bitmap, shotAtMs, sources = shots.map { it.file }, report = outcome.report)
        outcome.bitmap.recycle()

        log.info(
            "PANORAMICA UNITA",
            buildString {
                appendLine("$name · ${outcome.report.canvasWidth}×${outcome.report.canvasHeight} px")
                appendLine(
                    "%d scatti · copertura %.0f° × %.0f°".format(
                        outcome.report.frames,
                        outcome.report.coverageHorizontalDegrees,
                        outcome.report.coverageVerticalDegrees,
                    ),
                )
                if (outcome.report.nadirPatchRows > 0) {
                    appendLine(
                        "Buco sotto chiuso: %d righe inventate a partire dall'ultimo anello buono."
                            .format(outcome.report.nadirPatchRows),
                    )
                }
                if (outcome.report.verdict.isNotEmpty()) {
                    appendLine("--- verdetto ---")
                    outcome.report.verdict.forEach { appendLine(it) }
                    appendLine("---")
                }
                outcome.report.refinements.forEach { appendLine(it) }
                append(
                    "Correzione massima dell'allineamento: %.2f°"
                        .format(outcome.report.worstCorrectionDegrees),
                )
            },
        )
        return StitchUiState.Done(name, outcome.report)
    }

    /**
     * Il banco di prova dell'unione: la stessa terna di foto, tutte le ricette in fila.
     *
     * Ogni ricetta lavora a [StitchTestLab.TEST_WORKING_LONG_SIDE] px sul lato lungo e
     * campiona dalla copia di lavoro: piccola e veloce apposta. Ogni risultato finisce in
     * galleria come `Panorama_TEST_<lettera>_…`, così si confrontano fianco a fianco e la
     * lettera dice quale ricetta è. Una ricetta che fallisce non ferma le altre: si annota
     * nel log e si passa avanti.
     */
    private suspend fun stitchTestVariants(
        shots: List<PanoramaShot>,
        horizontalFovDegrees: Float,
        wideSearch: Boolean,
        shotAtMs: Long,
        base: StitchTuning,
        onProgress: (Float, String) -> Unit,
    ): StitchUiState.Done {
        val trio = shots.take(StitchTestLab.TEST_FRAMES)
        val variants = StitchTestLab.variants(base)
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ITALY).format(Date())
        var saved = 0
        var lastReport: StitchReport? = null
        log.info(
            "MODALITÀ TEST UNIONE",
            "${trio.size} foto a ${StitchTestLab.TEST_WORKING_LONG_SIDE} px · ${variants.size} ricette:\n" +
                variants.joinToString("\n") { "${it.letter}) ${it.title}" },
        )
        for ((index, variant) in variants.withIndex()) {
            currentCoroutineContext().ensureActive()
            val header = "Prova ${variant.letter} di ${variants.size}"
            onProgress(index.toFloat() / variants.size, "$header — ${variant.title}")
            val outcome = PanoramaStitcher(
                onProgress = { fraction, message ->
                    onProgress((index + fraction) / variants.size, "$header: $message")
                },
                tuning = variant.tuning,
                memory = MemoryBudget.measure(context),
            ).stitch(
                trio, horizontalFovDegrees, fillNadir = false, wideSearch = wideSearch,
                knownLens = lensFor(horizontalFovDegrees, wideSearch),
            )
            outcome.onSuccess { out ->
                val name = save(
                    out.bitmap,
                    shotAtMs,
                    name = "Panorama_TEST_${variant.letter}_$stamp.jpg",
                    sources = trio.map { it.file },
                    report = out.report,
                )
                out.bitmap.recycle()
                saved++
                lastReport = out.report
                log.info(
                    "PROVA ${variant.letter} · ${variant.title}",
                    buildString {
                        appendLine("$name · ${out.report.canvasWidth}×${out.report.canvasHeight} px")
                        out.report.verdict.forEach { appendLine(it) }
                        out.report.refinements.forEach { appendLine(it) }
                        append("Correzione massima: %.2f°".format(out.report.worstCorrectionDegrees))
                    },
                )
            }.onFailure {
                currentCoroutineContext().ensureActive()
                log.warn("PROVA ${variant.letter} NON RIUSCITA", "${variant.title} · ${it.message}")
            }
        }
        val report = lastReport
            ?: throw IllegalStateException("Nessuna delle ${variants.size} ricette di prova è riuscita: guarda il log")
        onProgress(1f, "Prove pronte: $saved in galleria")
        return StitchUiState.Done(
            "$saved prove in galleria (Panorama_TEST_A…${variants.last().letter})",
            report,
        )
    }

    /**
     * L'accoppiamento buono: ogni angolo con il file che la camera ha detto di aver scritto.
     *
     * Vale solo se tutti gli angoli hanno un percorso e tutti i percorsi trovano un file
     * nell'elenco: mezzo accoppiamento è peggio di nessuno, perché sui restanti bisognerebbe
     * comunque indovinare, e a quel punto tanto vale indovinare su tutti con un criterio solo.
     *
     * Il confronto è sul nome del file, non sul percorso intero: la camera nomina la cartella a
     * modo suo nella risposta allo scatto e a modo suo nell'elenco dei file, e i due modi non
     * sempre coincidono. Il nome invece è quello e basta.
     */
    private fun pairByUri(
        after: List<MediaItem>,
        angles: List<ShotAngle>,
    ): List<Pair<MediaItem, ShotAngle>>? {
        if (angles.any { it.uri.isNullOrBlank() }) return null
        val byName = after.filterNot { it.isVideo }.associateBy { it.name }
        val paired = angles.map { angle ->
            val name = angle.uri.orEmpty().substringAfterLast('/')
            val item = byName[name] ?: return null
            item to angle
        }
        log.info(
            "Unione: ${paired.size} scatti accoppiati per nome",
            "La camera ha detto lei quale file ha scritto a ogni angolo.",
        )
        return paired
    }

    /**
     * Il ripiego: i file comparsi sulla camera fra prima e dopo, nell'ordine in cui li ha creati.
     *
     * L'ordine conta quanto l'insieme: gli angoli sono in ordine di scatto, e i file vanno
     * accoppiati con quelli. L'ora dello scatto è il criterio, con il nome a decidere i pari —
     * i nomi della camera contengono l'orario al secondo, quindi due scatti dentro lo stesso
     * secondo restano comunque nell'ordine giusto.
     */
    private fun pairByArrival(
        before: List<MediaItem>,
        after: List<MediaItem>,
        angles: List<ShotAngle>,
    ): List<Pair<MediaItem, ShotAngle>> {
        val known = before.map { it.path }.toSet()
        val fresh = after
            .filterNot { it.isVideo }
            .filterNot { it.path in known }
            .sortedWith(compareBy({ it.takenAtMs }, { it.name }))
        if (fresh.size != angles.size) {
            // Il messaggio a schermo dice solo i due numeri: per capire quale file manca, o
            // quale è di troppo, servono i nomi e gli angoli, e il log è l'unico posto dove
            // restano.
            log.warn(
                "Unione: ${fresh.size} foto nuove per ${angles.size} scatti",
                "File sulla camera prima: ${before.size} · dopo: ${after.size}\n" +
                    "Foto nuove: " + fresh.joinToString(" · ") { it.name }.ifEmpty { "nessuna" } + "\n" +
                    "Scatti (pan/tilt): " + angles.joinToString(" · ") {
                        "%.0f/%.0f".format(it.panDegrees, it.tiltDegrees)
                    },
            )
        }
        require(fresh.size == angles.size) {
            "Trovate ${fresh.size} foto nuove per ${angles.size} scatti: non so quale sta dove"
        }
        return fresh.zip(angles)
    }

    /**
     * Salva nella galleria del telefono, dove le altre app la trovano.
     *
     * Due strade, perché la galleria non è la stessa cosa su tutte le versioni di Android. Da
     * Android 10 in poi è un archivio a cui si chiede un posto e si scrive dentro senza
     * permessi; prima era una cartella pubblica sulla memoria, e ci si scriveva un file. La
     * colonna che dice in quale sottocartella mettere il file esiste solo dalla decima in poi:
     * usarla comunque non è una regressione elegante, è un errore al momento del salvataggio.
     *
     * Finisce in DCIM › Luna Ultra, la stessa cartella dove vanno le foto scaricate dalla
     * camera: la panoramica unita e gli scatti che l'hanno generata stanno insieme.
     */
    /**
     * Il passaporto degli scatti: dove e quando è stata fatta davvero la panoramica.
     *
     * Una panoramica non nasce nel momento in cui il telefono la cuce — può essere la sera, o
     * il giorno dopo — ma nel momento e nel posto in cui sono stati fatti gli scatti. Quei
     * dati esistono già, scritti nell'EXIF delle foto sorgenti dalla camera: copiarli da lì è
     * più giusto che ricostruirli, perché sono la misura fatta sul posto invece di una stima.
     *
     * La data si prende dal **primo** scatto, che è l'istante in cui la panoramica è
     * cominciata. La posizione invece dal primo scatto che ce l'ha: se la camera ha agganciato
     * il satellite solo a metà sequenza, quella è comunque la posizione giusta, mentre non
     * averne nessuna sarebbe solo una perdita.
     */
    private fun sourcePassport(sources: List<File>): Map<String, String> {
        val passport = mutableMapOf<String, String>()
        val readers = sources.mapNotNull { file ->
            runCatching { androidx.exifinterface.media.ExifInterface(file) }.getOrNull()
        }
        if (readers.isEmpty()) return passport

        readers.first().let { first ->
            TIME_TAGS.forEach { tag -> first.getAttribute(tag)?.let { passport[tag] = it } }
        }
        // La posizione: il primo che ne ha una completa vince, e si prende in blocco — mezza
        // coordinata senza il suo emisfero è peggio di nessuna coordinata.
        readers.firstOrNull { it.latLong != null }?.let { located ->
            LOCATION_TAGS.forEach { tag -> located.getAttribute(tag)?.let { passport[tag] = it } }
        }
        return passport
    }

    /** Scrive il passaporto sul file già compresso, senza toccare il resto dell'EXIF. */
    private fun applyPassport(
        exif: androidx.exifinterface.media.ExifInterface,
        passport: Map<String, String>,
    ): Boolean {
        if (passport.isEmpty()) return false
        passport.forEach { (tag, value) -> exif.setAttribute(tag, value) }
        return true
    }

    /** Il momento dichiarato dagli scatti, se lo dichiarano: è quello che la galleria deve mostrare. */
    private fun passportTimeMs(sources: List<File>): Long? = sources.firstNotNullOfOrNull { file ->
        runCatching { androidx.exifinterface.media.ExifInterface(file).dateTimeOriginal }.getOrNull()
    }

    /**
     * Scrive la panoramica nella galleria, con dentro tutto quello che la descrive.
     *
     * Il file passa da un temporaneo, e non è un capriccio. Su una panoramica servono due cose
     * che nessuna libreria scrive insieme: l'EXIF — data, posizione, passaporto degli scatti —
     * che lo mette `ExifInterface` riscrivendo il file, e l'XMP `GPano`, che è il solo modo di
     * dire a un visore che questa è una sferica. Se l'XMP si scrivesse per primo, la riscrittura
     * dell'EXIF potrebbe portarselo via; scritto per ultimo, sopravvive di sicuro. Il
     * temporaneo è il posto dove l'EXIF finisce di fare i suoi giri prima che il file diventi
     * definitivo.
     *
     * Se il temporaneo non si può scrivere — spazio finito, di solito — si salva come si è
     * sempre fatto, senza XMP: meglio una panoramica piatta che nessuna panoramica.
     */
    private fun save(
        bitmap: Bitmap,
        shotAtMs: Long,
        name: String? = null,
        sources: List<File> = emptyList(),
        report: StitchReport? = null,
    ): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ITALY).format(Date())
        @Suppress("NAME_SHADOWING")
        val name = name ?: "Panorama_Luna_$stamp.jpg"
        val passport = sourcePassport(sources)
        // Il momento vero della panoramica: quello scritto negli scatti se c'è, altrimenti
        // quello che il job si porta dietro.
        val takenAtMs = passportTimeMs(sources) ?: shotAtMs
        val xmp = report?.let { GPanoXmp.build(it, bitmap.width, bitmap.height) }

        val staging = if (xmp == null) null else runCatching {
            File(context.cacheDir, "panorama-in-uscita.jpg").also { temp ->
                FileOutputStream(temp).use { bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it) }
                runCatching {
                    val exif = androidx.exifinterface.media.ExifInterface(temp)
                    var touched = applyPassport(exif, passport)
                    if (exif.latLong == null && locations?.stamp(exif, takenAtMs) == true) touched = true
                    if (touched) exif.saveAttributes()
                }
            }
        }.getOrNull()

        if (staging != null && xmp != null) {
            val written = runCatching { publish(name, staging, xmp, takenAtMs) }.getOrElse { errore ->
                log.warn("Panoramica sferica: XMP non scritto (${errore.message}), salvo senza")
                -1
            }
            staging.delete()
            if (written >= 0) {
                log.info(
                    "PANORAMICA SFERICA DICHIARATA",
                    "Scritto l'XMP GPano ($written byte): i visori la aprono come sferica invece " +
                        "che come una foto lunga. Copertura verticale %.0f° su 180 — la parte che " +
                        "manca resta vuota nella sfera, non stirata."
                        .format(report.coverageVerticalDegrees),
                )
                return name
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveToMediaStore(name, bitmap, takenAtMs, passport)
        } else {
            saveToPublicDirectory(name, bitmap, takenAtMs, passport)
        }
        return name
    }

    /** Copia il file già pronto nella galleria, infilandoci l'XMP mentre passa. */
    private fun publish(name: String, staging: File, xmp: String, takenAtMs: Long): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, GALLERY_RELATIVE_PATH)
                put(MediaStore.Images.Media.DATE_TAKEN, takenAtMs)
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("La galleria del telefono non ha accettato il file")
            val written = staging.inputStream().buffered().use { input ->
                resolver.openOutputStream(uri).use { output ->
                    requireNotNull(output) { "Non riesco a scrivere nella galleria" }
                    GPanoXmp.copyInserting(input, output.buffered(), xmp)
                }
            }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return written
        }
        val root = Environment.getExternalStoragePublicDirectory(GALLERY_ROOT)
        val directory = File(root, GALLERY_FOLDER).apply { mkdirs() }
        val target = File(directory, name)
        val written = staging.inputStream().buffered().use { input ->
            FileOutputStream(target).buffered().use { output ->
                GPanoXmp.copyInserting(input, output, xmp)
            }
        }
        runCatching { target.setLastModified(takenAtMs) }
        MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), arrayOf("image/jpeg"), null)
        return written
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun saveToMediaStore(
        name: String,
        bitmap: Bitmap,
        takenAtMs: Long,
        passport: Map<String, String>,
    ) {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, GALLERY_RELATIVE_PATH)
            // La galleria ordina per questa, non per l'EXIF: senza, una panoramica cucita
            // stasera da scatti di ieri finirebbe in cima all'album di stasera.
            put(MediaStore.Images.Media.DATE_TAKEN, takenAtMs)
            // In sospeso finché non è scritto per intero: senza, la galleria mostrerebbe una
            // miniatura di un file a metà mentre la compressione è ancora in corso.
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("La galleria del telefono non ha accettato il file")
        resolver.openOutputStream(uri).use { output ->
            requireNotNull(output) { "Non riesco a scrivere nella galleria" }
            bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, output)
        }
        // Data, ora e posizione della panoramica vengono dagli scatti che la compongono: il
        // job può girare giorni dopo, ma il momento e il posto sono i loro. Il diario delle
        // posizioni del telefono resta il ripiego per quando le foto non portano coordinate.
        runCatching {
            resolver.openFileDescriptor(uri, "rw")?.use { descriptor ->
                val exif = androidx.exifinterface.media.ExifInterface(descriptor.fileDescriptor)
                var touched = applyPassport(exif, passport)
                if (exif.latLong == null && locations?.stamp(exif, takenAtMs) == true) touched = true
                if (touched) exif.saveAttributes()
            }
        }
        values.clear()
        values.put(MediaStore.Images.Media.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
    }

    private fun saveToPublicDirectory(
        name: String,
        bitmap: Bitmap,
        takenAtMs: Long,
        passport: Map<String, String>,
    ) {
        val root = Environment.getExternalStoragePublicDirectory(GALLERY_ROOT)
        val directory = File(root, GALLERY_FOLDER).apply { mkdirs() }
        val target = File(directory, name)
        FileOutputStream(target).use { bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it) }
        runCatching {
            val exif = androidx.exifinterface.media.ExifInterface(target)
            var touched = applyPassport(exif, passport)
            if (exif.latLong == null && locations?.stamp(exif, takenAtMs) == true) touched = true
            if (touched) exif.saveAttributes()
        }
        // Anche la data del file segue gli scatti: chi ordina per data di modifica — un
        // gestore di file, un backup — deve vedere la stessa cosa che vede la galleria.
        runCatching { target.setLastModified(takenAtMs) }
        // Prima di Android 10 un file appena scritto non compare finché qualcuno non lo
        // segnala: senza questa riga la panoramica esisterebbe ma la galleria non la vedrebbe.
        MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), arrayOf("image/jpeg"), null)
    }

    private companion object {
        /**
         * Quante foto si copiano insieme dal telefono.
         *
         * Copiare è aspettare il disco: quattro attese sovrapposte tengono occupato il
         * dispositivo senza chiedergli più code di quante ne sappia servire, e senza tenere
         * aperti troppi flussi insieme su un telefono che nel frattempo fa altro.
         */
        const val COPY_BATCH = 4

        /**
         * Quanto grandi si guardano le foto per capire dove stanno: seicento pixel di lato.
         *
         * Sopra non si riconosce niente di più — un dettaglio è una macchia di qualche pixel,
         * e a piena risoluzione diventa una macchia di qualche decina, cioè lo stesso
         * dettaglio letto più lentamente. Sotto, i dettagli piccoli spariscono e le coppie
         * smettono di trovarsi.
         */
        const val LAYOUT_LONG_SIDE = 600

        /**
         * I tag del tempo, copiati dal primo scatto: è l'istante in cui la panoramica è
         * cominciata. Sono cinque perché una data senza il suo fuso, o senza i decimi, è una
         * data che due programmi diversi leggono in due momenti diversi.
         */
        val TIME_TAGS = listOf(
            androidx.exifinterface.media.ExifInterface.TAG_DATETIME,
            androidx.exifinterface.media.ExifInterface.TAG_DATETIME_ORIGINAL,
            androidx.exifinterface.media.ExifInterface.TAG_DATETIME_DIGITIZED,
            androidx.exifinterface.media.ExifInterface.TAG_OFFSET_TIME,
            androidx.exifinterface.media.ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
            androidx.exifinterface.media.ExifInterface.TAG_SUBSEC_TIME,
            androidx.exifinterface.media.ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
        )

        /**
         * I tag della posizione, copiati in blocco dal primo scatto che ne ha una: una
         * latitudine senza il suo emisfero finisce dall'altra parte del mondo.
         */
        val LOCATION_TAGS = listOf(
            androidx.exifinterface.media.ExifInterface.TAG_GPS_LATITUDE,
            androidx.exifinterface.media.ExifInterface.TAG_GPS_LATITUDE_REF,
            androidx.exifinterface.media.ExifInterface.TAG_GPS_LONGITUDE,
            androidx.exifinterface.media.ExifInterface.TAG_GPS_LONGITUDE_REF,
            androidx.exifinterface.media.ExifInterface.TAG_GPS_ALTITUDE,
            androidx.exifinterface.media.ExifInterface.TAG_GPS_ALTITUDE_REF,
            androidx.exifinterface.media.ExifInterface.TAG_GPS_TIMESTAMP,
            androidx.exifinterface.media.ExifInterface.TAG_GPS_DATESTAMP,
            androidx.exifinterface.media.ExifInterface.TAG_GPS_PROCESSING_METHOD,
        )

        /** La sottocartella degli scatti in attesa: separa i job dalle foto scaricate. */
        const val JOB_FOLDER = "Panoramiche"

        /** Quanta parte dell'avanzamento è scaricamento: il resto è l'unione vera. */
        const val DOWNLOAD_SHARE = 0.35f

        /**
         * Qualità alta ma non massima: oltre il novanta per cento un JPEG cresce molto e
         * migliora niente, e una panoramica è già un file grande di suo.
         */
        const val JPEG_QUALITY = 92

        /**
         * Quanto deve saltare l'inclinazione perché sia una fila nuova, in frazione di campo.
         *
         * Un terzo del campo visivo: dentro una fila l'inclinazione non si muove di più di
         * qualche grado — la mano trema, non alza la camera — mentre fra una fila e l'altra il
         * salto vale piu` di mezzo campo, altrimenti le due file non si sovrapporrebbero
         * abbastanza da poter essere unite. In mezzo c'e` un abisso, e la soglia ci sta comoda.
         */
    }
}
