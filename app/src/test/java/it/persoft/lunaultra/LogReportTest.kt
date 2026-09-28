package it.persoft.lunaultra

import it.persoft.lunaultra.diagnostics.LogReport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.TimeZone

class LogReportTest {

    private val utc = TimeZone.getTimeZone("UTC")
    private val at = ZonedDateTime.of(2026, 9, 28, 12, 40, 5, 0, ZoneOffset.UTC).toInstant().toEpochMilli()

    @Test
    fun `il file racconta motivo, contesto, traccia e log in quest'ordine`() {
        val text = LogReport.text(
            reason = "PANORAMICA NON UNITA",
            atMs = at,
            header = listOf("app: 0.2.314 (build 315)", "stato: CONNECTED"),
            log = "12:40:01.000 INFO  Scatto 23/23\n12:40:04.000 ERROR PANORAMICA NON UNITA",
            trace = "java.lang.IllegalStateException: boom",
            zone = utc,
        )
        val lines = text.lines()
        assertEquals("Luna Timelapse — log automatico", lines[0])
        assertEquals("motivo: PANORAMICA NON UNITA", lines[1])
        assertEquals("quando: 2026-09-28 12:40:05", lines[2])
        assertEquals("app: 0.2.314 (build 315)", lines[3])
        assertTrue(text.indexOf("---- traccia ----") < text.indexOf("---- log (2 righe) ----"))
        assertTrue(text.trimEnd().endsWith("ERROR PANORAMICA NON UNITA"))
        assertEquals("PANORAMICA NON UNITA", LogReport.reasonOf(text))
    }

    @Test
    fun `il nome del file mette la data davanti e riduce il motivo a lettere semplici`() {
        assertEquals(
            "luna-20260928-124005-b315-panoramica-non-unita.txt",
            LogReport.fileName(at, 315, "PANORAMICA NON UNITA", utc),
        )
        assertEquals(
            "luna-20260928-124005-b315-chiusura-precedente-app-bloccata-anr.txt",
            LogReport.fileName(at, 315, "chiusura precedente: app bloccata (ANR)", utc),
        )
        assertEquals("luna-20260928-124005-b315-e-gia-l-ultima.txt", LogReport.fileName(at, 315, "È già l'ultima", utc))
        assertEquals("luna-20260928-124005-b315-errore.txt", LogReport.fileName(at, 315, "!!!", utc))
    }

    @Test
    fun `una cartella al mese nell'archivio`() {
        assertEquals("log/2026-09", LogReport.folder(at, utc))
    }

    @Test
    fun `il motivo su piu righe resta una riga sola`() {
        val text = LogReport.text("primo\nsecondo", at, emptyList(), "", zone = utc)
        assertEquals("primo secondo", LogReport.reasonOf(text))
    }

    @Test
    fun `il corpo multipart porta i campi e il file fra i separatori giusti`() {
        val body = String(
            LogReport.multipart(
                boundary = "XYZ",
                fields = listOf("cartella" to "log/2026-09", "nota" to "crash"),
                fileName = "luna.txt",
                content = "riga uno\nriga due".toByteArray(),
            ),
            Charsets.UTF_8,
        )
        val expected = "--XYZ\r\n" +
            "Content-Disposition: form-data; name=\"cartella\"\r\n\r\nlog/2026-09\r\n" +
            "--XYZ\r\n" +
            "Content-Disposition: form-data; name=\"nota\"\r\n\r\ncrash\r\n" +
            "--XYZ\r\n" +
            "Content-Disposition: form-data; name=\"file\"; filename=\"luna.txt\"\r\n" +
            "Content-Type: text/plain; charset=utf-8\r\n\r\n" +
            "riga uno\nriga due\r\n" +
            "--XYZ--\r\n"
        assertEquals(expected, body)
    }

    @Test
    fun `solo la conferma toglie il file dalla coda, e solo un file sbagliato si butta`() {
        assertEquals(LogReport.Outcome.SENT, LogReport.outcome(201))
        assertEquals(LogReport.Outcome.SENT, LogReport.outcome(200))
        assertEquals(LogReport.Outcome.DROP, LogReport.outcome(400))
        assertEquals(LogReport.Outcome.DROP, LogReport.outcome(413))
        // Token, spazio e server passano: il file deve aspettare, non sparire.
        assertEquals(LogReport.Outcome.RETRY, LogReport.outcome(401))
        assertEquals(LogReport.Outcome.RETRY, LogReport.outcome(403))
        assertEquals(LogReport.Outcome.RETRY, LogReport.outcome(507))
        assertEquals(LogReport.Outcome.RETRY, LogReport.outcome(500))
    }

    @Test
    fun `un log enorme perde l'inizio, tagliato a inizio riga, e lo dice`() {
        val line = "x".repeat(99)
        val log = (1..50_000).joinToString("\n") { "$it $line" }
        val tail = LogReport.tail(log)
        assertTrue(tail.length <= LogReport.MAX_LOG_CHARS + 200)
        assertTrue(tail.startsWith("[… tolte le prime "))
        val firstKept = tail.lines()[1]
        assertTrue(firstKept.endsWith(line))
        assertTrue(tail.endsWith("50000 $line"))
    }

    @Test
    fun `i motivi di chiusura di Android si leggono a parole`() {
        assertEquals("app bloccata (ANR)", LogReport.exitReasonLabel(6))
        assertEquals("crash nativo", LogReport.exitReasonLabel(5))
        assertEquals("memoria esaurita", LogReport.exitReasonLabel(3))
        assertEquals("motivo non dichiarato (99)", LogReport.exitReasonLabel(99))
    }
}
