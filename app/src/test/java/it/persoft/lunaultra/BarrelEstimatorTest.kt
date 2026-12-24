package it.persoft.lunaultra

import it.persoft.lunaultra.stitch.BarrelEstimator
import it.persoft.lunaultra.stitch.BarrelVerdict
import it.persoft.lunaultra.stitch.FramePlacement
import it.persoft.lunaultra.stitch.FrameProjector
import it.persoft.lunaultra.stitch.PinholeLens
import it.persoft.lunaultra.stitch.SharedJoint
import it.persoft.lunaultra.stitch.SharedPoint
import it.persoft.lunaultra.stitch.frameToWorld
import it.persoft.lunaultra.stitch.projectToFrame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/** Il barilotto: la lente che lo porta, e chi lo misura senza sapere se c'è. */
class BarrelEstimatorTest {

    private val width = 3200
    private val height = 2400
    private val fov = 77.2f

    /** Una panoramica finta: dettagli a caso, ritrovati al pixel intero e qualche volta sbagliati. */
    private fun joints(
        places: List<FramePlacement>,
        pairs: List<Pair<Int, Int>>,
        lens: PinholeLens,
        seed: Int = 7,
        wrongShare: Float = 0.05f,
    ): List<SharedJoint> {
        val random = Random(seed)
        return pairs.map { (a, b) ->
            val points = mutableListOf<SharedPoint>()
            repeat(6000) {
                if (points.size >= 150) return@repeat
                val x = random.nextInt(20, width - 20).toFloat()
                val y = random.nextInt(20, height - 20).toFloat()
                val world = frameToWorld(x, y, places[a], lens)
                val seen = projectToFrame(world[0], world[1], places[b], lens)
                if (!seen.inside) return@repeat
                val wrong = if (random.nextFloat() < wrongShare) random.nextInt(-25, 25) else 0
                points += SharedPoint(x, y, (seen.x + random.nextFloat() - 0.5f).roundToInt().toFloat() + wrong, seen.y.roundToInt().toFloat())
            }
            // Chi misura parte da un allineamento approssimato, non da quello vero.
            SharedJoint(
                places[a],
                places[b].copy(panCorrectionDegrees = 0.25f, tiltCorrectionDegrees = -0.15f, rollDegrees = 0.2f),
                points,
            )
        }
    }

    private val grid = listOf(-25f, 25f).flatMap { tilt -> listOf(-50f, 0f, 50f).map { FramePlacement(it, tilt) } }
    private val gridPairs = listOf(0 to 1, 1 to 2, 3 to 4, 4 to 5, 0 to 3, 1 to 4, 2 to 5)
    private val row = List(5) { FramePlacement(it * 50f, 0f) }
    private val rowPairs = List(4) { it to it + 1 }

    @Test
    fun `andata e ritorno col barilotto tornano al pixel di partenza`() {
        for (barrel in listOf(-0.1f, -0.03f, 0f, 0.05f)) {
            val lens = PinholeLens(width, height, fov, barrel)
            val place = FramePlacement(20f, 15f, rollDegrees = 1.5f, focalScale = 1.01f)
            for (x in 0..width - 1 step 457) for (y in 0..height - 1 step 341) {
                val world = frameToWorld(x.toFloat(), y.toFloat(), place, lens)
                val back = projectToFrame(world[0], world[1], place, lens)
                assertEquals(x.toFloat(), back.x, 0.05f)
                assertEquals(y.toFloat(), back.y, 0.05f)
            }
        }
    }

    @Test
    fun `il proiettore veloce curva come quello leggibile e non ripiega l'immagine`() {
        val lens = PinholeLens(width, height, fov, -0.1f)
        val place = FramePlacement(0f, 10f)
        val fast = FrameProjector(place, lens)
        for (lat in -80..80 step 7) for (lon in -88..88 step 7) {
            val slow = projectToFrame(lon.toFloat(), lat.toFloat(), place, lens)
            fast.row(lat.toFloat())
            val radians = Math.toRadians(lon.toDouble()).toFloat()
            fast.project(sin(radians), cos(radians))
            assertEquals(slow.inside, fast.inside)
            if (slow.inside) {
                assertEquals(slow.x, fast.x, 0.05f)
                assertEquals(slow.y, fast.y, 0.05f)
            }
        }
        assertFalse(projectToFrame(75f, 10f, place, lens).inside)
    }

    @Test
    fun `senza barilotto la lente vede quello che dichiara`() {
        val lens = PinholeLens(width, height, fov)
        assertEquals(lens.horizontalFovDegrees, lens.coveredHorizontalDegrees, 0.01f)
        assertEquals(lens.verticalFovDegrees, lens.coveredVerticalDegrees, 0.01f)
        assertTrue(PinholeLens(width, height, fov, -0.03f).coveredHorizontalDegrees > fov + 0.5f)
    }

    @Test
    fun `un barilotto vero si misura, in griglia e in fila`() {
        for ((places, pairs) in listOf(grid to gridPairs, row to rowPairs)) {
            for (barrel in listOf(-0.03f, -0.008f, 0.02f)) {
                val found = BarrelEstimator.estimate(
                    joints(places, pairs, PinholeLens(width, height, fov, barrel)), PinholeLens(width, height, fov), 0.01f,
                )
                assertEquals(BarrelVerdict.Outcome.CORRECT, found.outcome)
                assertEquals(barrel, found.lens.barrel, 0.003f)
                assertTrue(found.errorAfter < found.errorBefore)
            }
        }
    }

    @Test
    fun `se la camera lo ha già tolto non si inventa niente`() {
        for (seed in 1..12) {
            val lens = PinholeLens(width, height, fov)
            for ((places, pairs) in listOf(grid to gridPairs, row to rowPairs)) {
                val found = BarrelEstimator.estimate(joints(places, pairs, lens, seed), lens, 0.01f)
                assertTrue(found.outcome != BarrelVerdict.Outcome.CORRECT)
                assertEquals(0f, found.lens.barrel, 0f)
            }
        }
    }

    @Test
    fun `una focale un po' sbagliata non diventa barilotto`() {
        val found = BarrelEstimator.estimate(
            joints(grid, gridPairs, PinholeLens(width, height, fov)), PinholeLens(width, height, fov + 0.6f), 0.01f,
        )
        assertTrue(found.outcome != BarrelVerdict.Outcome.CORRECT)
    }

    @Test
    fun `una giunzione sola non basta a dirlo`() {
        val lens = PinholeLens(width, height, fov, -0.03f)
        val found = BarrelEstimator.estimate(joints(row, listOf(0 to 1), lens), PinholeLens(width, height, fov), 0.01f)
        assertEquals(BarrelVerdict.Outcome.UNMEASURABLE, found.outcome)
    }
}
