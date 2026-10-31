package it.persoft.lunaultra

import it.persoft.lunaultra.data.GimbalCalibrationProfile
import it.persoft.lunaultra.data.GimbalResponsePoint
import it.persoft.lunaultra.gimbal.GimbalAngleCalibrator
import it.persoft.lunaultra.gimbal.buildAngleProfile
import it.persoft.lunaultra.gimbal.steadyRate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * La calibrazione a gradi produce un profilo dello stesso formato della classica: deve essere
 * valido per tutto quello che lo usa — video, timelapse, levetta, pianificatore — senza che
 * nessuno di loro debba sapere da dove viene.
 */
class GimbalAngleCalibrationTest {

    /** Le velocità misurate da OpenInstaCine: 0,635 °/s per punto sul pan, 0,54 sul tilt. */
    private fun points() = GimbalAngleCalibrator.INTENSITIES.map {
        GimbalResponsePoint(it, 0f, 0f, 0, 0, panDegreesPerSecond = 0.635f * it, tiltDegreesPerSecond = 0.54f * it)
    }

    private fun profile(points: List<GimbalResponsePoint> = points(), previous: GimbalCalibrationProfile = GimbalCalibrationProfile()) =
        buildAngleProfile(
            previous = previous,
            cameraModel = "Insta360 Luna Ultra",
            firmware = "v1.1.22",
            points = points,
            panMinDeg = -58.5f,
            panMaxDeg = 234.6f,
            tiltMinDeg = -56.2f,
            tiltMaxDeg = 90f,
            attempts = 20,
            nowMs = 1_000L,
        )

    @Test
    fun `il profilo misurato a gradi e valido come quello classico`() {
        val profile = profile()
        assertTrue(profile.invalidReason ?: "", profile.isValid)
        assertTrue(profile.measuredByAngles)
        assertEquals("v1.1.22", profile.firmware)
        assertEquals(1f, profile.panAngularScale, 0f)
        assertEquals(1f, profile.tiltAngularScale, 0f)
    }

    @Test
    fun `i fine corsa sono quelli letti e la velocita viene dalla curva`() {
        val profile = profile()
        assertEquals(-58.5f, profile.panLimits.minimumDeg, 0.001f)
        assertEquals(234.6f, profile.panLimits.maximumDeg, 0.001f)
        assertEquals(-56.2f, profile.tiltLimits.minimumDeg, 0.001f)
        assertEquals(90f, profile.tiltLimits.maximumDeg, 0.001f)
        assertEquals(0.635f * 99, profile.maxAngularRate(panAxis = true), 0.01f)
        assertEquals(0.54f * 99, profile.maxAngularRate(panAxis = false), 0.01f)
        // Il tempo di corsa al riferimento del formato è la corsa divisa per la velocità lì.
        val sweep = profile.panLimits
        assertEquals(sweep.spanDeg / (0.635f * sweep.sweepIntensityPercent), sweep.travelSecondsAtSweepIntensity, 0.01f)
    }

    @Test
    fun `il ritaglio del fotogramma resta quello misurato dall'unione`() {
        val previous = GimbalCalibrationProfile().withFrameCrop(0.92f)
        assertEquals(0.92f, profile(previous = previous).frameCropFactor, 0.0001f)
    }

    @Test
    fun `con troppe intensita perse il profilo non vale`() {
        assertFalse(profile(points().take(5)).isValid)
    }

    @Test
    fun `la velocita e la pendenza dopo la rampa`() {
        // Rampa da fermo nei primi 0,35 s, poi 20 °/s pieni.
        val samples = (0..30).map { i ->
            val t = i * 0.05f
            t to if (t < 0.35f) 0f else 20f * (t - 0.35f)
        }
        assertEquals(20f, steadyRate(samples, skipSeconds = 0.35f)!!, 0.01f)
        assertEquals(-20f, steadyRate(samples.map { it.first to -it.second }, 0.35f)!!, 0.01f)
    }

    @Test
    fun `con pochi campioni la velocita non si stima`() {
        assertNull(steadyRate(listOf(0.4f to 1f, 0.5f to 2f), 0.35f))
    }
}
