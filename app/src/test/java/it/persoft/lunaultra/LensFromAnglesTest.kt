package it.persoft.lunaultra

import it.persoft.lunaultra.data.GimbalCalibrationProfile
import it.persoft.lunaultra.timelapse.LunaOptics
import it.persoft.lunaultra.timelapse.PhotoFrameAspect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * L'obiettivo, quando gli angoli sono veri: un ritaglio per obiettivo, misurato una volta. Il
 * barilotto sta in `BarrelEstimatorTest`.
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
    fun `ogni obiettivo ha il suo ritaglio, col campo a cui e' stato misurato`() {
        val nuovo = GimbalCalibrationProfile()
        assertEquals(1f, nuovo.cropOf(tele = false), 0f)
        assertEquals(1f, nuovo.cropOf(tele = true), 0f)
        val principale = nuovo.withFrameCrop(0.94f, tele = false, declaredFov = 81.7f)
        assertEquals(0.94f, principale.cropFor(1), 0.0001f)
        assertEquals(1f, principale.cropFor(3), 0.0001f)
        val entrambi = principale.withFrameCrop(0.97f, tele = true, declaredFov = 32.2f)
        assertEquals(0.97f, entrambi.cropFor(6), 0.0001f)
        assertEquals(0.94f, entrambi.cropFor(2), 0.0001f)
        assertEquals(81.7f, entrambi.cropDeclaredFovOf(tele = false), 0f)
        assertEquals(32.2f, entrambi.cropDeclaredFovOf(tele = true), 0f)
        // Rifare la taratura del gimbal non deve far dimenticare gli obiettivi.
        assertEquals(entrambi, nuovo.withLensesOf(entrambi))
    }
}
