package it.persoft.lunaultra.diagnostics

import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Il log che parte da solo: come si scrive, come si chiama, come si impacchetta.
 *
 * Qui dentro niente Android, di proposito: è la parte che decide cosa arriva all'archivio, ed è
 * quella che si verifica con i test. Il resto — la rete, i file, il gestore dei crash — sta in
 * [LogReporter].
 */
object LogReport {

    /**
     * Oltre questa misura del log si tiene la coda, dove c'è l'errore.
     *
     * Un log pieno di traffico arriva a parecchi megabyte, e il file parte anche dal telefono
     * in mezzo a un campo: meglio le ultime righe subito che tutte fra un'ora.
     */
    const val MAX_LOG_CHARS = 4_000_000

    /** Il testo del file: intestazione, eventuale traccia, poi il log così come l'app lo vede. */
    fun text(
        reason: String,
        atMs: Long,
        header: List<String>,
        log: String,
        trace: String? = null,
        zone: TimeZone = TimeZone.getDefault(),
    ): String = buildString {
        appendLine("Luna Timelapse — log automatico")
        appendLine("motivo: ${oneLine(reason)}")
        appendLine("quando: ${format("yyyy-MM-dd HH:mm:ss", atMs, zone)}")
        header.forEach { appendLine(it) }
        trace?.takeIf { it.isNotBlank() }?.let {
            appendLine()
            appendLine("---- traccia ----")
            appendLine(it.trimEnd())
        }
        appendLine()
        val body = tail(log)
        appendLine("---- log (${if (body.isEmpty()) 0 else body.count { it == '\n' } + 1} righe) ----")
        append(body)
        if (body.isNotEmpty() && !body.endsWith('\n')) appendLine()
    }

    /**
     * Il nome del file: data, build e motivo.
     *
     * Comincia con la data perché l'ordine alfabetico diventi quello cronologico, sia nella coda
     * sul telefono sia nell'elenco dell'archivio.
     */
    fun fileName(atMs: Long, versionCode: Int, reason: String, zone: TimeZone = TimeZone.getDefault()): String =
        "luna-${format("yyyyMMdd-HHmmss", atMs, zone)}-b$versionCode-${slug(reason)}.txt"

    /** Una cartella al mese nell'archivio: l'elenco resta leggibile anche fra un anno. */
    fun folder(atMs: Long, zone: TimeZone = TimeZone.getDefault()): String = "log/${format("yyyy-MM", atMs, zone)}"

    /** Il motivo scritto nella seconda riga del file: diventa la nota visibile nell'archivio. */
    fun reasonOf(text: String): String =
        text.lineSequence().take(3).firstOrNull { it.startsWith("motivo: ") }
            ?.removePrefix("motivo: ")
            ?.take(MAX_NOTE_CHARS)
            .orEmpty()

    /**
     * Il corpo `multipart/form-data` di un caricamento: i campi di testo e un file.
     *
     * Fatto a mano perché sono venti righe, e una libreria HTTP in più per una richiesta sola
     * sarebbe peso nell'APK senza nessun vantaggio.
     */
    fun multipart(
        boundary: String,
        fields: List<Pair<String, String>>,
        fileName: String,
        content: ByteArray,
    ): ByteArray {
        val out = ByteArrayOutputStream(content.size + 1024)
        fun write(text: String) = out.write(text.toByteArray(Charsets.UTF_8))
        fields.forEach { (name, value) ->
            write("--$boundary\r\n")
            write("Content-Disposition: form-data; name=\"$name\"\r\n\r\n")
            write(value)
            write("\r\n")
        }
        write("--$boundary\r\n")
        write("Content-Disposition: form-data; name=\"file\"; filename=\"${fileName.replace("\"", "")}\"\r\n")
        write("Content-Type: text/plain; charset=utf-8\r\n\r\n")
        out.write(content)
        write("\r\n--$boundary--\r\n")
        return out.toByteArray()
    }

    /** Cosa fare di un file dopo la risposta dell'archivio. */
    enum class Outcome {
        /** È arrivato: si toglie dalla coda. */
        SENT,

        /** Non arriverà mai così com'è — malformato o troppo grande: tenerlo non serve. */
        DROP,

        /** Rete, token, spazio o server: il file resta in coda e si riprova più tardi. */
        RETRY,
    }

    fun outcome(httpCode: Int): Outcome = when (httpCode) {
        200, 201 -> Outcome.SENT
        400, 413 -> Outcome.DROP
        else -> Outcome.RETRY
    }

    /**
     * Il motivo della chiusura precedente, a parole.
     *
     * I numeri sono quelli di `ApplicationExitInfo.REASON_*`, scritti qui per esteso perché questa
     * classe non vede Android.
     */
    fun exitReasonLabel(reason: Int): String = when (reason) {
        1 -> "chiusa dall'app"
        2 -> "terminata dal sistema"
        3 -> "memoria esaurita"
        4 -> "crash"
        5 -> "crash nativo"
        6 -> "app bloccata (ANR)"
        7 -> "avvio non riuscito"
        8 -> "permessi cambiati"
        9 -> "troppe risorse usate"
        10 -> "chiusa dall'utente"
        11 -> "fermata dall'utente"
        12 -> "servizio da cui dipendeva terminato"
        14 -> "congelata dal sistema"
        15, 16 -> "aggiornata o modificata"
        else -> "motivo non dichiarato ($reason)"
    }

    private const val MAX_NOTE_CHARS = 500

    /** La coda del log, tagliata a inizio riga, con un avviso di quante righe mancano. */
    internal fun tail(log: String): String {
        if (log.length <= MAX_LOG_CHARS) return log
        val start = log.indexOf('\n', log.length - MAX_LOG_CHARS).let { if (it < 0) log.length - MAX_LOG_CHARS else it + 1 }
        val dropped = log.substring(0, start).count { it == '\n' }
        return "[… tolte le prime $dropped righe: il log superava ${MAX_LOG_CHARS / 1_000_000} MB …]\n" + log.substring(start)
    }

    private fun slug(reason: String): String =
        java.text.Normalizer.normalize(reason.lowercase(Locale.ITALY), java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "")
            .replace(Regex("[^a-z0-9]+"), "-")
            .trim('-')
            .take(40)
            .trim('-')
            .ifEmpty { "errore" }

    private fun oneLine(text: String): String = text.replace(Regex("\\s+"), " ").trim()

    private fun format(pattern: String, atMs: Long, zone: TimeZone): String =
        SimpleDateFormat(pattern, Locale.ITALY).apply { timeZone = zone }.format(Date(atMs))
}
