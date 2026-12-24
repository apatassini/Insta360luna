package it.persoft.lunaultra

import it.persoft.lunaultra.gimbal.PathFollower
import it.persoft.lunaultra.gimbal.SpeedDither
import it.persoft.lunaultra.timelapse.Interpolation
import it.persoft.lunaultra.timelapse.InterpolationMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Il movimento del video, contro un gimbal finto con la curva e l'inerzia misurate sulla Luna:
 * comandi interi, un gradino da 0,65 °/s e un terzo di secondo per cambiare velocità.
 */
class PathFollowerTest {

    private val panRates = FloatArray(100) { it * 0.61f + if (it in 1..10) 0.04f * it else if (it > 10) 0.4f else 0f }
    private val tiltRates = FloatArray(100) { it * 0.54f }

    @Test
    fun `la velocita media e' quella chiesta anche fra due comandi`() {
        for (wanted in listOf(0.08f, 0.3f, -1.0f, 2.37f, -7.9f)) {
            val dither = SpeedDither(panRates)
            var travelled = 0f
            repeat(1_200) {
                val command = dither.next(wanted, 0.025f)
                travelled += panRates[abs(command)] * (if (command < 0) -1 else 1) * 0.025f
            }
            assertEquals("$wanted", wanted * 30f, travelled, 0.05f)
        }
    }

    @Test
    fun `da fermo non manda niente e oltre il massimo non accumula`() {
        val dither = SpeedDither(panRates)
        assertEquals(0, dither.next(0f, 0.025f))
        repeat(100) { assertEquals(99, dither.next(500f, 0.025f)) }
        assertTrue(dither.next(1f, 0.025f) <= 2)
    }

    /** Il tratto del 24/12/2026: 71 gradi di lato e meno di tre in su, in trenta secondi. */
    @Test
    fun `il tratto lento arriva dove deve e senza cambi di velocita visibili`() {
        val run = drive(pan = -71.19f, tilt = 2.89f, seconds = 30f, jitterMs = 0f)
        assertEquals(-71.19f, run.pan, 0.3f)
        assertEquals(2.89f, run.tilt, 0.1f)
        assertTrue("pan ${run.worstPanRipple}", run.worstPanRipple < 0.25f)
        assertTrue("tilt ${run.worstTiltRipple}", run.worstTiltRipple < 0.1f)
    }

    @Test
    fun `regge un ritmo irregolare e una curva sbagliata del dieci per cento`() {
        val run = drive(pan = 40f, tilt = -10f, seconds = 20f, jitterMs = 15f, realFactor = 0.9f)
        assertEquals(40f, run.pan, 0.5f)
        assertEquals(-10f, run.tilt, 0.3f)
    }

    private class Run(val pan: Float, val tilt: Float, val worstPanRipple: Float, val worstTiltRipple: Float)

    private fun drive(pan: Float, tilt: Float, seconds: Float, jitterMs: Float, realFactor: Float = 1f): Run {
        val path = { s: Float ->
            Interpolation.position(0f, pan, s / seconds, InterpolationMode.SMOOTH, 1.2f) to
                Interpolation.position(0f, tilt, s / seconds, InterpolationMode.SMOOTH, 1.2f)
        }
        val follower = PathFollower(path, 0.025f, panRates, tiltRates)
        val at = FloatArray(2)
        val speed = FloatArray(2)
        val worst = FloatArray(2)
        // La posizione che l'app crede: integra i comandi, e ogni quarto di secondo la rilegge.
        val believed = FloatArray(2)
        val random = kotlin.random.Random(3)
        var time = 0f
        var last = 0f
        var sinceReading = 0f
        while (time < seconds) {
            val (p, t) = follower.step(time, time - last, believed[0], believed[1])
            last = time
            val dt = 0.025f + random.nextFloat() * jitterMs / 1000f
            val rate = floatArrayOf(panRates[abs(p)] * (if (p < 0) -1 else 1), tiltRates[abs(t)] * (if (t < 0) -1 else 1))
            // L'inerzia: la velocità vera insegue quella chiesta con la costante misurata.
            val fine = 5
            repeat(fine) {
                for (axis in 0..1) {
                    speed[axis] += (rate[axis] * realFactor - speed[axis]) * (dt / fine) / 0.12f
                    at[axis] += speed[axis] * dt / fine
                }
            }
            for (axis in 0..1) believed[axis] += rate[axis] * dt
            time += dt
            sinceReading += dt
            if (sinceReading >= 0.25f) {
                at.copyInto(believed)
                sinceReading = 0f
            }
            if (time in 1f..(seconds - 1f)) {
                val a = path(time - 0.05f)
                val b = path(time + 0.05f)
                worst[0] = maxOf(worst[0], abs(speed[0] - (b.first - a.first) / 0.1f))
                worst[1] = maxOf(worst[1], abs(speed[1] - (b.second - a.second) / 0.1f))
            }
        }
        return Run(at[0], at[1], worst[0], worst[1])
    }
}
