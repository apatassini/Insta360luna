package it.persoft.lunaultra.gimbal

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sign

/**
 * Trasforma una velocità qualsiasi nei comandi interi che la camera accetta.
 *
 * Il protocollo conosce solo 0%, 1%, 2%…: un gradino vale 0,65 °/s, e un movimento lento cade
 * quasi sempre in mezzo a due. Arrotondare vuol dire andare sempre un po' più piano o un po' più
 * forte e poi recuperare di colpo; qui invece si alternano i due comandi vicini, tenendo il conto
 * dei gradi dovuti, così la velocità media è quella chiesta. L'alternanza va fatta fitta: la testa
 * impiega circa un terzo di secondo a cambiare velocità, e quello che cambia più in fretta lo
 * smussa da sola.
 *
 * @param rates gradi al secondo di ogni comando, da 0 al più veloce.
 */
internal class SpeedDither(private val rates: FloatArray) {
    private var owedDegrees = 0f
    private var lastWanted = 0f
    private var lastRate = 0f

    /** Il comando da mandare adesso; [sinceLast] sono i secondi veri passati dal precedente. */
    fun next(wanted: Float, sinceLast: Float): Int {
        owedDegrees += (lastWanted - lastRate) * sinceLast
        lastWanted = wanted
        if (wanted == 0f) {
            owedDegrees = 0f
            lastRate = 0f
            return 0
        }
        val direction = sign(wanted)
        val speed = abs(wanted)
        var low = 0
        while (low < rates.lastIndex && rates[low + 1] <= speed) low++
        val chosen = if (low == rates.lastIndex) {
            // Più veloce di così non va: un debito che non si può pagare non si accumula.
            owedDegrees = 0f
            low
        } else {
            val aim = speed + owedDegrees * direction / max(sinceLast, MIN_TICK_SECONDS)
            if (aim - rates[low] >= (rates[low + 1] - rates[low]) / 2f) low + 1 else low
        }
        lastRate = rates[chosen] * direction
        return chosen * direction.toInt()
    }

    private companion object {
        const val MIN_TICK_SECONDS = 0.02f
    }
}

/**
 * Fa percorrere al gimbal un tratto di durata fissa, senza strappi.
 *
 * La velocità è quella del percorso, più un ritocco lento e limitato per riportarsi in riga quando
 * la posizione vera se ne scosta. Prima la velocità *era* l'errore diviso il tempo di un giro: ogni
 * piccolo scarto diventava un cambio di velocità pieno, dieci volte al secondo, e nel video si
 * vedeva come uno scatto.
 */
internal class PathFollower(
    private val pathAt: (seconds: Float) -> Pair<Float, Float>,
    private val periodSeconds: Float,
    panRates: FloatArray,
    tiltRates: FloatArray,
) {
    private val panDither = SpeedDither(panRates)
    private val tiltDither = SpeedDither(tiltRates)

    /** I due comandi interi, in percento, dato dove si è a [elapsed] secondi dall'inizio. */
    fun step(elapsed: Float, sinceLast: Float, pan: Float, tilt: Float): Pair<Int, Int> {
        val now = pathAt(elapsed)
        val soon = pathAt(elapsed + periodSeconds)
        return panDither.next(speed(now.first, soon.first, pan), sinceLast) to
            tiltDither.next(speed(now.second, soon.second, tilt), sinceLast)
    }

    private fun speed(now: Float, soon: Float, actual: Float): Float {
        val along = (soon - now) / periodSeconds
        val limit = max(MIN_TRIM_DEG_PER_SEC, abs(along) * MAX_TRIM_FRACTION)
        return along + ((now - actual) * TRIM_PER_SECOND).coerceIn(-limit, limit)
    }

    private companion object {
        /** Uno scarto si recupera in un paio di secondi: più in fretta si vedrebbe. */
        const val TRIM_PER_SECOND = 0.6f
        const val MIN_TRIM_DEG_PER_SEC = 0.3f
        const val MAX_TRIM_FRACTION = 0.15f
    }
}
