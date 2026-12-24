package it.persoft.lunaultra

import it.persoft.lunaultra.stitch.DiaryShot
import it.persoft.lunaultra.stitch.PanoTag
import it.persoft.lunaultra.stitch.ShotDiary
import it.persoft.lunaultra.stitch.Spot
import it.persoft.lunaultra.stitch.mergeSpots
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Le coordinate di scatto: si ritrovano per nome, e valgono anche quando non le hanno tutte. */
class ShotCoordinatesTest {

    @Test
    fun `chi ha le coordinate le tiene e gli altri si mettono intorno`() {
        val merged = mergeSpots(
            written = listOf(Spot(-40f, 5f), null, Spot(40f, 5f)),
            seen = listOf(Spot(0f, 0f), Spot(41f, 1f), Spot(79f, 0f)),
        )!!
        assertEquals(Spot(-40f, 5f), merged[0])
        assertEquals(Spot(40f, 5f), merged[2])
        assertEquals(1.5f, merged[1]!!.panDegrees, 1f)
        assertEquals(6f, merged[1]!!.tiltDegrees, 0.01f)
    }

    @Test
    fun `a cavallo dei 180 gradi lo scarto resta giusto`() {
        val merged = mergeSpots(
            written = listOf(Spot(170f, 0f), Spot(-150f, 0f), null),
            seen = listOf(Spot(-10f, 0f), Spot(30f, 0f), Spot(70f, 0f)),
        )!!
        assertEquals(-110f, merged[2]!!.panDegrees, 0.01f)
    }

    @Test
    fun `se foto e coordinate si contraddicono non si mescola`() {
        assertNull(
            mergeSpots(
                written = listOf(Spot(0f, 0f), Spot(40f, 0f), Spot(80f, 0f), null),
                seen = listOf(Spot(0f, 0f), Spot(-40f, 0f), Spot(-80f, 0f), Spot(120f, 0f)),
            ),
        )
        assertNull(mergeSpots(listOf(Spot(0f, 0f), null), listOf(Spot(0f, 0f), Spot(40f, 0f))))
    }

    @Test
    fun `il diario riconosce il file anche col numero davanti`() {
        val tag = PanoTag("p", 1, 3, 10f, 20f, 81.7f)
        val shots = listOf(DiaryShot("IMG_20261001_101500_00_001.jpg", tag))
        assertEquals(tag, ShotDiary.find(shots, "IMG_20261001_101500_00_001.jpg"))
        assertEquals(tag, ShotDiary.find(shots, "03-IMG_20261001_101500_00_001.jpg"))
        assertNull(ShotDiary.find(shots, "IMG_20261001_101500_00_002.jpg"))
    }
}
