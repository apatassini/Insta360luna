package it.persoft.lunaultra.net

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class LogLevel {
    DEBUG, INFO, TX, RX, WARN, ERROR;

    /**
     * Righe che raccontano cosa è successo, non cosa è passato sul filo.
     *
     * La distinzione serve allo scarto del log circolare: una calibrazione manda migliaia di
     * pacchetti e riceve altrettanti `RISPOSTA_OK` vuoti. In un log da 5.000 righe quel
     * traffico è il 92% del totale e caccia fuori proprio le righe che spiegano l'esito.
     */
    val isNarrative: Boolean get() = this == INFO || this == WARN || this == ERROR
}

data class LogEntry(
    val timestampMs: Long,
    val level: LogLevel,
    val message: String,
    /** Righe aggiuntive: dump esadecimale e campi protobuf decodificati. */
    val detail: String? = null,
    /** Miniatura JPEG 256×256 dell'anteprima, incorporata nel log HTML condiviso. */
    val imageJpeg: ByteArray? = null,
) {
    val time: String get() = TIME_FORMAT.format(Date(timestampMs))

    /** Riga completa per l'esportazione: il dettaglio va indentato per restare leggibile. */
    fun toText(): String {
        val head = "$time ${level.name.padEnd(5)} $message"
        val body = buildList {
            detail?.takeIf { it.isNotBlank() }?.let { addAll(it.trimEnd().lines()) }
            if (imageJpeg != null) add("[miniatura 256×256 incorporata nel log HTML]")
        }
        if (body.isEmpty()) return head
        return head + "\n" + body.joinToString("\n") { "                  $it" }
    }

    private companion object {
        val TIME_FORMAT = SimpleDateFormat("HH:mm:ss.SSS", Locale.ITALY)
    }
}

/**
 * Log circolare condiviso: alimenta la schermata Diagnostica e l'esportazione.
 *
 * La capienza è ampia di proposito. Il log non serve a farsi un'idea mentre si guarda: serve a
 * essere esportato e letto dopo, per capire cosa la camera ha risposto davvero. Una sessione di
 * scansione produce centinaia di righe e troncarle vanificherebbe l'esportazione.
 *
 * Quando è pieno non scarta la riga più vecchia e basta: scarta prima il traffico
 * (`TX`/`RX`/`DEBUG`) e tocca le righe di racconto solo quando non è rimasto altro. Un log di
 * calibrazione arrivato pieno di `RISPOSTA_OK` vuoti perdeva l'avvio della calibrazione pur
 * avendo spazio da vendere: quello spazio era occupato da conferme senza payload.
 */
class EventLog(private val capacity: Int = 12_000) {

    private val _entries = MutableStateFlow<List<LogEntry>>(emptyList())
    val entries: StateFlow<List<LogEntry>> = _entries

    /**
     * Chi vuole sapere di un errore nel momento in cui succede: l'invio automatico del log.
     *
     * Viene chiamato sul thread che scrive la riga, quindi deve solo prendere nota e tornare.
     */
    @Volatile
    var onError: ((LogEntry) -> Unit)? = null

    fun log(level: LogLevel, message: String, detail: String? = null, imageJpeg: ByteArray? = null) {
        // La copia rende l'entry immutabile anche se il buffer del JPEG viene riutilizzato.
        val entry = LogEntry(System.currentTimeMillis(), level, message, detail, imageJpeg?.copyOf())
        _entries.update { current -> trim(current + entry) }
        if (level == LogLevel.ERROR) onError?.invoke(entry)
    }

    /** Toglie il necessario per rientrare nella capienza, sacrificando prima il traffico. */
    private fun trim(entries: List<LogEntry>): List<LogEntry> {
        val excess = entries.size - capacity
        if (excess <= 0) return entries
        val dropped = HashSet<Int>(excess * 2)
        entries.forEachIndexed { index, entry ->
            if (dropped.size < excess && !entry.level.isNarrative) dropped += index
        }
        if (dropped.size < excess) {
            entries.indices.forEach { index ->
                if (dropped.size < excess) dropped += index
            }
        }
        return entries.filterIndexed { index, _ -> index !in dropped }
    }

    fun debug(message: String, detail: String? = null, imageJpeg: ByteArray? = null) =
        log(LogLevel.DEBUG, message, detail, imageJpeg)
    fun info(message: String, detail: String? = null, imageJpeg: ByteArray? = null) =
        log(LogLevel.INFO, message, detail, imageJpeg)
    fun tx(message: String, detail: String? = null, imageJpeg: ByteArray? = null) =
        log(LogLevel.TX, message, detail, imageJpeg)
    fun rx(message: String, detail: String? = null, imageJpeg: ByteArray? = null) =
        log(LogLevel.RX, message, detail, imageJpeg)
    fun warn(message: String, detail: String? = null, imageJpeg: ByteArray? = null) =
        log(LogLevel.WARN, message, detail, imageJpeg)
    fun error(message: String, detail: String? = null, imageJpeg: ByteArray? = null) =
        log(LogLevel.ERROR, message, detail, imageJpeg)

    fun clear() = _entries.update { emptyList() }

    /** Testo completo, con dettagli: è questo che si condivide per farlo analizzare. */
    fun exportText(): String = _entries.value.joinToString("\n") { it.toText() }

    companion object {
        /**
         * Il log dell'app: uno per processo, non uno per schermata.
         *
         * Stava dentro il ViewModel, e il ViewModel muore anche senza nessun crash: basta uscire
         * col tasto Indietro, o che Android ricrei l'attività. Alla riapertura il log ripartiva
         * vuoto, e l'errore di un minuto prima — una panoramica non unita — non c'era più.
         */
        val shared: EventLog by lazy { EventLog() }
    }
}
