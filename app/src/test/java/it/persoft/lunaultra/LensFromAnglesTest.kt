package it.persoft.lunaultra

import it.persoft.lunaultra.data.GimbalCalibrationProfile
import it.persoft.lunaultra.stitch.PanoramaStitcher
import it.persoft.lunaultra.stitch.PinholeLens
import it.persoft.lunaultra.timelapse.LunaOptics
import it.persoft.lunaultra.timelapse.PhotoFrameAspect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * L'obiettivo, quando gli angoli sono veri: un ritaglio per obiettivo, misurato una volta, e la
 * distorsione dai residui dei punti di controllo.
 */
class LensFromAnglesTest {

    @Test
    fun `1x e 2x sono la lente principale, 3x e oltre il tele`() {
        assertFalse(LunaOptics.isTele(1))
        assertFalse(LunaOptics.isTele(2))
        assertTrue(LunaOptics.isTele(3))
        assertTrue(LunaOptics.isTele(12))
    }

    @Test
    fun `dal campo di catalogo si risale allo zoom, in ogni formato`() {
        for (zoom in LunaOptics.zoomStops) {
            for (aspect in PhotoFrameAspect.entries) {
                val fov = LunaOptics.fieldOfView(zoom, aspect).horizontalDegrees
                assertEquals("$zoom× $aspect", zoom, LunaOptics.zoomForCatalogFov(fov))
            }
        }
    }

    @Test
    fun `il ritaglio si misura una volta per obiettivo`() {
        val nuovo = GimbalCalibrationProfile()
        assertNull(nuovo.measuredCrop(tele = false))
        assertNull(nuovo.measuredCrop(tele = true))
        val principale = nuovo.withFrameCrop(0.94f, tele = false)
        assertEquals(0.94f, principale.measuredCrop(tele = false)!!, 0.0001f)
        assertNull(principale.measuredCrop(tele = true))
        assertEquals(0.94f, principale.cropFor(1), 0.0001f)
        assertEquals(1f, principale.cropFor(3), 0.0001f)
        val entrambi = principale.withFrameCrop(0.97f, tele = true)
        assertEquals(0.97f, entrambi.cropFor(6), 0.0001f)
        assertEquals(0.94f, entrambi.cropFor(2), 0.0001f)
    }

    /**
     * Una distorsione sintetica nota deve tornare fuori dai residui: due fotogrammi che si
     * sovrappongono, i punti nella fascia comune, ognuno distorto come `ideale·(1 + k1·ρ²)`.
     */
    @Test
    fun `la distorsione sintetica esce dai residui`() {
        val lens = PinholeLens(2_000, 1_500, 77.6f)
        val f = lens.focalPixels
        for (k1 in listOf(-0.08f, -0.02f, 0.03f)) {
            val tally = PanoramaStitcher.DistortionTally()
            val random = Random(7)
            repeat(400) {
                // Nella mobile il punto sta a sinistra, nella ferma a destra: la fascia comune.
                val xm = -random.nextFloat() * 900f
                val ym = (random.nextFloat() - 0.5f) * 1_400f
                val xf = xm + 1_100f
                val yf = ym
                val rm = (xm * xm + ym * ym) / (f * f)
                val rf = (xf * xf + yf * yf) / (f * f)
                tally.add(
                    residualX = k1 * (rm * xm - rf * xf),
                    residualY = k1 * (rm * ym - rf * yf),
                    movingX = xm,
                    movingY = ym,
                    fixedX = xf,
                    fixedY = yf,
                    focalPixels = f,
                )
            }
            assertEquals(k1, tally.k1()!!, 0.0005f)
            assertTrue(k1 * tally.cornerShiftPixels(k1, lens) > 0f)
        }
    }

    @Test
    fun `con pochi punti la distorsione non si dice`() {
        val tally = PanoramaStitcher.DistortionTally()
        repeat(10) { tally.add(0.1f, 0.1f, 100f, 100f, 900f, 100f, 1_000f) }
        assertNull(tally.k1())
    }
}
