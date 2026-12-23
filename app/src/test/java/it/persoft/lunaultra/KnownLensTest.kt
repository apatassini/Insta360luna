package it.persoft.lunaultra

import it.persoft.lunaultra.stitch.KnownLens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KnownLensTest {

    @Test
    fun `il ritaglio misurato riporta il campo di catalogo a quello vero`() {
        val lens = KnownLens.choose(81.74f, overrideFov = 0f, cropFactor = 0.9214f, cropMeasuredAtFov = 81.74f)!!
        assertEquals(77.1f, lens.fovDegrees, 0.2f)
        assertTrue(lens.locked)
        assertFalse(lens.manual)
    }

    @Test
    fun `a un altro zoom, o senza sapere a quale, il ritaglio e' solo un punto di partenza`() {
        assertFalse(KnownLens.choose(32.2f, 0f, 0.9214f, 81.74f)!!.locked)
        assertFalse(KnownLens.choose(81.74f, 0f, 0.9214f, 0f)!!.locked)
    }

    @Test
    fun `il campo messo a mano vince su tutto`() {
        val lens = KnownLens.choose(81.74f, overrideFov = 76f, cropFactor = 0.9214f, cropMeasuredAtFov = 81.74f)!!
        assertEquals(76f, lens.fovDegrees, 0f)
        assertTrue(lens.manual && lens.locked)
    }

    @Test
    fun `senza nessuna misura non si inventa una lente`() {
        assertNull(KnownLens.choose(81.74f, overrideFov = 0f, cropFactor = 1f, cropMeasuredAtFov = 0f))
    }
}
