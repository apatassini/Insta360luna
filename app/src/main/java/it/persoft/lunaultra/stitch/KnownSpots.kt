package it.persoft.lunaultra.stitch

import kotlin.math.abs
import kotlin.math.max

/** Dove guarda una foto, in gradi. */
data class Spot(val panDegrees: Float, val tiltDegrees: Float)

/**
 * Mette insieme foto con le coordinate e foto senza.
 *
 * Le posizioni riconosciute dai dettagli hanno uno zero tutto loro, quelle scritte allo scatto
 * hanno lo zero del gimbal. Le foto che hanno tutte e due dicono di quanto spostare le prime per
 * portarle sulle seconde: così chi ha le coordinate le tiene esatte, e gli altri si dispongono
 * intorno a loro.
 *
 * [written] e [seen] hanno una voce per foto, nulla dove manca. Torna null se le due disposizioni
 * si contraddicono, perché allora non c'è un modo onesto di mescolarle.
 */
fun mergeSpots(written: List<Spot?>, seen: List<Spot?>, toleranceDegrees: Float = 8f): List<Spot?>? {
    val both = written.indices.filter { written[it] != null && seen[it] != null }
    if (both.size < 2) return null
    val first = both.first()
    fun panGap(i: Int) = wrapDegrees(written[i]!!.panDegrees - seen[i]!!.panDegrees)
    // Attorno al primo scarto, perché a cavallo dei 180 gradi una mediana secca mente.
    val panShift = panGap(first) + median(both.map { wrapDegrees(panGap(it) - panGap(first)) })
    val tiltShift = median(both.map { written[it]!!.tiltDegrees - seen[it]!!.tiltDegrees })
    val worst = both.maxOf {
        max(
            abs(wrapDegrees(panGap(it) - panShift)),
            abs(written[it]!!.tiltDegrees - seen[it]!!.tiltDegrees - tiltShift),
        )
    }
    if (worst > toleranceDegrees) return null
    return written.indices.map { i ->
        written[i] ?: seen[i]?.let { Spot(wrapDegrees(it.panDegrees + panShift), it.tiltDegrees + tiltShift) }
    }
}

private fun median(values: List<Float>): Float = values.sorted()[values.size / 2]
