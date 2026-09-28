package it.persoft.lunaultra.diagnostics

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import it.persoft.lunaultra.BuildConfig
import it.persoft.lunaultra.net.EventLog
import it.persoft.lunaultra.net.LogEntry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Manda il log all'archivio file Persoft quando qualcosa va storto.
 *
 * Il log serve nel momento dell'errore e di solito lo si chiede dopo, quando non c'è più: l'app
 * riaperta riparte vuota, e un errore visto sul campo resta una frase ricordata a metà. Qui il
 * log parte da solo in tre casi:
 *
 * - una riga di **errore**: si aspetta un poco, perché quello che succede subito dopo fa parte
 *   del racconto, poi si fotografa il log e lo si mette in coda;
 * - un **crash**: il gestore scrive il file prima che il processo muoia, e parte al prossimo
 *   avvio;
 * - una **chiusura anomala** della sessione precedente annotata da Android — app bloccata, crash
 *   nativo, memoria esaurita mentre era in primo piano — con la traccia, quando c'è.
 *
 * La coda sta su disco e si svuota appena c'è una rete con Internet: collegati alla Luna spesso
 * non c'è, e allora si riprova ogni cinque minuti e a ogni avvio.
 *
 * Il token dell'archivio non sta nel sorgente, che è pubblico: arriva in `BuildConfig` da
 * `local.properties` o da una variabile d'ambiente. Una build senza token non manda niente.
 */
object LogReporter {

    private const val ENDPOINT = "https://servizi.persoft.it/fileapi/api/file/carica"

    /** Dopo un errore si aspetta: le righe che seguono dicono come è andata a finire. */
    private const val SETTLE_AFTER_ERROR_MS = 15_000L

    /** Un errore che si ripete a raffica non deve diventare un file al minuto. */
    private const val COOLDOWN_MS = 10 * 60_000L

    private const val RETRY_MS = 5 * 60_000L
    private const val MAX_QUEUED = 20
    private const val MAX_TRACE_CHARS = 200_000
    private const val OOM_SNAPSHOT_LINES = 300
    private const val PREFS = "log_reporter"
    private const val LAST_EXIT_KEY = "ultima_uscita_vista"
    private const val LAST_CRASH = "ultimo-crash.txt"

    /** C'è il token: senza, l'invio non esiste e l'interruttore in Impostazioni lo dice. */
    val available: Boolean get() = BuildConfig.ARCHIVIO_TOKEN.isNotEmpty()

    /**
     * L'interruttore in Impostazioni: decide cosa parte, non cosa si scrive.
     *
     * Spento finché le impostazioni non sono caricate. Crash e chiusure anomale vanno in coda
     * comunque, perché succedono proprio quando le impostazioni non si possono più leggere, ma
     * restano sul telefono finché l'interruttore non è acceso. Riacceso, la coda parte subito.
     */
    @Volatile
    var enabled: Boolean = false
        set(value) {
            val turnedOn = value && !field
            field = value
            if (turnedOn && installed.get()) scope.launch { send() }
        }

    /** Le righe di contesto che il ViewModel sa dare: camera, stato, modalità. */
    @Volatile
    var header: () -> List<String> = { emptyList() }

    private val installed = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sending = Mutex()
    private lateinit var app: Context
    private lateinit var log: EventLog
    private var pending: Job? = null
    private var retry: Job? = null

    @Volatile
    private var lastReportMs = 0L

    @Volatile
    private var crashing = false

    /** Il motivo per cui la coda non parte si scrive una volta, non a ogni tentativo. */
    @Volatile
    private var failureNoted = false

    /** Da chiamare all'avvio; le chiamate successive non fanno niente. */
    fun install(context: Context, log: EventLog) {
        if (!installed.compareAndSet(false, true)) return
        app = context.applicationContext
        this.log = log
        installCrashHandler()
        log.onError = ::onError
        scope.launch {
            previousCrash()
            previousExit()
            send()
        }
    }

    /** Versione dell'app e telefono: senza, un log non si sa con quale codice leggerlo. */
    fun appLines(): List<String> {
        val firma = if (BuildConfig.SIGNED_BY_PERSOFT) "firma Persoft" else "firma di sviluppo"
        return listOf(
            "app: ${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE}) · " +
                "commit ${BuildConfig.GIT_SHA.take(12)} · $firma",
            "telefono: ${Build.MANUFACTURER} ${Build.MODEL} · " +
                "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
        )
    }

    private fun onError(entry: LogEntry) {
        if (crashing || !enabled || !available) return
        synchronized(this) {
            if (pending?.isActive == true) return
            if (System.currentTimeMillis() - lastReportMs < COOLDOWN_MS) return
            pending = scope.launch {
                delay(SETTLE_AFTER_ERROR_MS)
                queue(entry.message)
                send()
            }
        }
    }

    private fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                crashing = true
                val trace = error.stackTraceToString()
                // Si scrive adesso, sul filo che sta morendo: qui c'è tempo per il disco, la
                // rete è per il prossimo avvio. Prima la traccia, che è piccola: se a mancare è
                // la memoria, è l'unica cosa che si riesce ancora a salvare.
                File(app.filesDir, LAST_CRASH).writeText(trace)
                log.error("CRASH · ${error.javaClass.simpleName}: ${error.message}", trace)
                // Senza memoria non si costruisce un testo da megabyte: bastano le ultime righe.
                val snapshot = if (error is OutOfMemoryError) {
                    log.entries.value.takeLast(OOM_SNAPSHOT_LINES).joinToString("\n") { it.toText() }
                } else {
                    log.exportText()
                }
                if (available) queue("crash ${error.javaClass.simpleName}", trace, snapshot)
            }
            if (previous != null) previous.uncaughtException(thread, error) else kotlin.system.exitProcess(10)
        }
    }

    /** Il crash di prima finisce anche nel log di adesso, quello che si condivide a mano. */
    private fun previousCrash() {
        val file = File(app.filesDir, LAST_CRASH)
        if (!file.isFile) return
        val trace = runCatching { file.readText() }.getOrNull()
        file.delete()
        // Avviso e non errore: il file per l'archivio è già in coda, e un errore qui ne
        // preparerebbe un secondo uguale.
        if (!trace.isNullOrBlank()) log.warn("Crash della sessione precedente", trace)
    }

    /** Cosa ha annotato Android sulla fine della sessione precedente, da Android 11 in poi. */
    private fun previousExit() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val manager = app.getSystemService(ActivityManager::class.java) ?: return
        val info = runCatching { manager.getHistoricalProcessExitReasons(app.packageName, 0, 1) }
            .getOrNull()?.firstOrNull() ?: return
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (info.timestamp <= prefs.getLong(LAST_EXIT_KEY, 0L)) return
        prefs.edit().putLong(LAST_EXIT_KEY, info.timestamp).apply()

        val label = LogReport.exitReasonLabel(info.reason)
        val detail = buildString {
            append(SimpleDateFormat("dd/MM HH:mm:ss", Locale.ITALY).format(Date(info.timestamp)))
            append(" · importanza ").append(info.importance)
            append(" · memoria ").append(info.pss / 1024).append(" MB")
            info.description?.takeIf { it.isNotBlank() }?.let { append(" · ").append(it) }
        }
        val abnormal = when (info.reason) {
            ApplicationExitInfo.REASON_CRASH_NATIVE,
            ApplicationExitInfo.REASON_ANR,
            ApplicationExitInfo.REASON_INITIALIZATION_FAILURE,
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> true
            // Memoria finita mentre era in vista o lavorava in primo piano: un'unione, di solito.
            // In fondo alla pila, invece, è la vita normale di un'app Android.
            ApplicationExitInfo.REASON_LOW_MEMORY ->
                info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE
            // Il crash Java l'ha già raccontato il nostro gestore, con il log intero.
            else -> false
        }
        if (!abnormal) {
            log.info("La sessione precedente è finita: $label", detail)
            return
        }
        log.warn("La sessione precedente si è chiusa male: $label", detail)
        if (!available) return
        val trace = if (info.reason == ApplicationExitInfo.REASON_ANR) {
            runCatching { info.traceInputStream?.bufferedReader()?.use { it.readText() } }
                .getOrNull()
                ?.take(MAX_TRACE_CHARS)
        } else {
            null
        }
        queue("chiusura precedente: $label", listOfNotNull(detail, trace).joinToString("\n\n"))
    }

    private val outbox: File get() = File(app.filesDir, "log/da-inviare").apply { mkdirs() }

    /** Fotografa il log adesso e lo mette in coda. */
    private fun queue(reason: String, trace: String? = null, snapshot: String = log.exportText()) {
        val now = System.currentTimeMillis()
        lastReportMs = now
        val lines = runCatching { header() }.getOrDefault(emptyList()).ifEmpty { appLines() }
        val text = LogReport.text(reason, now, lines, snapshot, trace)
        val target = File(outbox, LogReport.fileName(now, BuildConfig.VERSION_CODE, reason))
        val part = File(outbox, target.name + ".part")
        part.writeText(text)
        if (!part.renameTo(target)) part.delete()
        // La coda non cresce senza fine: se l'archivio non risponde per giorni, contano gli
        // ultimi errori, non i primi.
        queued().dropLast(MAX_QUEUED).forEach { it.delete() }
    }

    private fun queued(): List<File> =
        outbox.listFiles { file -> file.isFile && file.name.endsWith(".txt") }
            ?.sortedBy { it.name }
            .orEmpty()

    /** Svuota la coda; vero se non resta niente da mandare. */
    private suspend fun send(): Boolean {
        sending.withLock {
            if (!enabled || !available) return true
            for (file in queued()) {
                val attempt = runCatching { upload(file) }
                val code = attempt.getOrNull()
                when (code?.let(LogReport::outcome) ?: LogReport.Outcome.RETRY) {
                    LogReport.Outcome.SENT -> {
                        file.delete()
                        failureNoted = false
                        log.info("Log inviato all'archivio Persoft", file.name)
                    }
                    LogReport.Outcome.DROP -> {
                        file.delete()
                        log.warn("L'archivio ha rifiutato il log (HTTP $code): scartato", file.name)
                    }
                    LogReport.Outcome.RETRY -> {
                        if (!failureNoted) {
                            failureNoted = true
                            val why = code?.let { "l'archivio ha risposto HTTP $it" }
                                ?: attempt.exceptionOrNull()?.message
                                ?: "archivio non raggiungibile"
                            log.info("Log in coda: $why", "Riprovo fra cinque minuti e al prossimo avvio.")
                        }
                        retryLater()
                        return false
                    }
                }
            }
            return true
        }
    }

    private fun retryLater() {
        if (retry?.isActive == true) return
        retry = scope.launch {
            while (isActive) {
                delay(RETRY_MS)
                if (send()) break
            }
        }
    }

    private fun upload(file: File): Int {
        val content = file.readBytes()
        val boundary = "luna-" + UUID.randomUUID()
        val body = LogReport.multipart(
            boundary = boundary,
            fields = listOf(
                "cartella" to LogReport.folder(file.lastModified()),
                "nota" to LogReport.reasonOf(String(content.copyOf(minOf(content.size, 4096)), Charsets.UTF_8)),
                "macchina" to "${Build.MANUFACTURER} ${Build.MODEL}",
            ),
            fileName = file.name,
            content = content,
        )
        val network = internetNetwork() ?: throw IOException("nessuna rete con Internet")
        val connection = network.openConnection(URL(ENDPOINT)) as HttpURLConnection
        try {
            connection.connectTimeout = 15_000
            connection.readTimeout = 60_000
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("X-Api-Token", BuildConfig.ARCHIVIO_TOKEN)
            connection.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            connection.setRequestProperty("User-Agent", "Insta360Luna/${BuildConfig.VERSION_NAME}")
            connection.setFixedLengthStreamingMode(body.size)
            connection.outputStream.use { it.write(body) }
            return connection.responseCode
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Una rete che arrivi davvero a Internet.
     *
     * Collegato alla Luna il telefono ha due reti: quella della camera, senza Internet, e i dati
     * mobili. Se la Wi-Fi della camera diventa la rete predefinita la richiesta andrebbe lì e
     * non uscirebbe mai: per questo la rete si sceglie qui, fra quelle che Android ha verificato.
     */
    private fun internetNetwork(): Network? {
        val manager = app.getSystemService(ConnectivityManager::class.java) ?: return null
        fun usable(network: Network): Boolean = manager.getNetworkCapabilities(network)?.let {
            it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                it.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } == true
        manager.activeNetwork?.takeIf(::usable)?.let { return it }
        @Suppress("DEPRECATION")
        return manager.allNetworks.firstOrNull(::usable)
    }
}
