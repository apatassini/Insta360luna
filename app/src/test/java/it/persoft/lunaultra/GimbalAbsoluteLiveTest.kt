package it.persoft.lunaultra

import it.persoft.lunaultra.camera.CameraSession
import it.persoft.lunaultra.camera.LunaCommands
import it.persoft.lunaultra.data.AppSettings
import it.persoft.lunaultra.data.GimbalCalibrationProfile
import it.persoft.lunaultra.gimbal.GimbalAngleCalibrator
import it.persoft.lunaultra.gimbal.GimbalController
import it.persoft.lunaultra.gimbal.GimbalLimitMonitor
import it.persoft.lunaultra.net.EventLog
import it.persoft.lunaultra.net.TcpClient
import it.persoft.lunaultra.protocol.LunaMessages
import it.persoft.lunaultra.protocol.LunaProtocolCodes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Il gimbal a gradi **sulla camera vera**, con le classi dell'app, dal PC collegato al suo Wi-Fi.
 *
 * Non gira nei test normali: serve `LUNA_LIVE=1` nell'ambiente, la camera accesa e nessun altro
 * collegato (la camera accetta un solo controllo alla volta). Misura anche la calibrazione a gradi, senza salvarla. Lascia il gimbal a 0°/0°.
 */
class GimbalAbsoluteLiveTest {

    @Test
    fun `sulla camera vera il gimbal va a gradi e si sveglia da solo`() = runBlocking {
        assumeTrue("Prova dal vivo: LUNA_LIVE=1", System.getenv("LUNA_LIVE") == "1")
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val log = EventLog()
        val settings = MutableStateFlow(AppSettings())
        val session = CameraSession(log, TcpClient(log, binder = null), scope, settings)
        val commands = LunaCommands(session, settings, log)
        val monitor = GimbalLimitMonitor(session.notifications, scope)
        val gimbal = GimbalController(
            commands,
            settings,
            MutableStateFlow(GimbalCalibrationProfile()),
            log,
            scope,
            gimbalAsleep = { monitor.asleep },
        )
        fun report(title: String) {
            println("---- $title")
            log.entries.value.forEach { println(it.toText()) }
        }
        try {
            val connected = session.connect()
            assertTrue("Connessione: ${connected.exceptionOrNull()} / ${session.lastError.value}", connected.isSuccess)
            println("Firmware: ${commands.fetchCameraInfo().getOrNull()?.firmware}")

            val start = gimbal.readAngle(silent = false)
            assertNotNull("GET_ANGLE senza angoli: firmware senza posizione", start)
            assertEquals(true, gimbal.absolute.value)

            suspend fun go(pan: Float, tilt: Float): Pair<Float, Float> {
                val t0 = System.nanoTime()
                val reached = withTimeout(20_000) { gimbal.moveToAngle(pan, tilt) }.getOrThrow()
                println(
                    "Chiesto %.1f/%.1f → letto %.2f/%.2f in %d ms"
                        .format(pan, tilt, reached.pan, reached.tilt, (System.nanoTime() - t0) / 1_000_000),
                )
                return reached.pan to reached.tilt
            }

            // Lo si mette a dormire apposta: il primo spostamento deve svegliarlo da solo.
            session.request(LunaProtocolCodes.SET_ACCESS_CAMERA_FILE_STATE, LunaMessages.accessCameraFileState(1))
            delay(3_000)
            println("Addormentato (8302 sonno=${monitor.asleep})")

            go(30f, 10f).let { (p, t) -> assertEquals(30f, p, 0.5f); assertEquals(10f, t, 0.5f) }
            go(200f, 0f).let { (p, t) -> assertEquals(200f, p, 0.5f); assertEquals(0f, t, 0.5f) }
            go(-45f, 20f).let { (p, t) -> assertEquals(-45f, p, 0.5f); assertEquals(20f, t, 0.5f) }
            // Fuori corsa: la camera si ferma al fine corsa e la posa restituita è quella vera.
            go(0f, -80f).let { (p, t) -> assertEquals(0f, p, 0.5f); assertTrue("tilt $t", t > -60f && t < -45f) }
            go(0f, 0f).let { (p, t) -> assertEquals(0f, p, 0.5f); assertEquals(0f, t, 0.5f) }

            // Stessa cosa dalle funzioni che usano gli scatti e lo zero.
            assertTrue(gimbal.moveToPositionAtMaximum(60f, -15f).isSuccess)
            val after = gimbal.position.value
            println("moveToPositionAtMaximum 60/-15 → %.2f/%.2f fromCamera=%s".format(after.pan, after.tilt, after.fromCamera))
            assertTrue(after.fromCamera)
            assertEquals(60f, after.pan, 0.5f)
            assertTrue(gimbal.returnToBootZero().isSuccess)
            assertEquals(0f, gimbal.position.value.pan, 0.5f)

            // La calibrazione a gradi, quella che parte da sola alla connessione.
            val t0 = System.nanoTime()
            val profile = GimbalAngleCalibrator(gimbal, commands, log)
                .measure(GimbalCalibrationProfile(), "Insta360 Luna Ultra", "live") { println("  ${it.percent}% ${it.phase} · ${it.message}") }
            println("Calibrazione a gradi in %d s".format((System.nanoTime() - t0) / 1_000_000_000))
            println("Pan %.2f … %.2f · tilt %.2f … %.2f".format(profile.panLimits.minimumDeg, profile.panLimits.maximumDeg, profile.tiltLimits.minimumDeg, profile.tiltLimits.maximumDeg))
            profile.responsePoints.forEach { println("%3d%%  pan %.2f °/s · tilt %.2f °/s".format(it.intensityPercent, it.panDegreesPerSecond, it.tiltDegreesPerSecond)) }
            assertTrue(profile.invalidReason ?: "", profile.isValid)
            report("log")
        } catch (e: Throwable) {
            report("log al fallimento")
            throw e
        } finally {
            session.disconnect()
            scope.cancel()
        }
    }
}
