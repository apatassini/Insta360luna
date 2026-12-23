package it.persoft.lunaultra.stitch

import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.tan

/**
 * La lente con cui sono state scattate le foto, quando la si conosce già prima di guardarle.
 *
 * L'ottica della Luna è fissa: fra uno scatto e l'altro della stessa panoramica non cambia. Quello
 * che non dice il catalogo è quanto fotogramma arriva nel file, e quello si misura una volta.
 */
data class KnownLens(
    val fovDegrees: Float,
    /** Vero se il numero l'ha messo l'utente: allora non si misura niente, si usa e basta. */
    val manual: Boolean,
    /** Vero se vale così com'è, uguale per tutte le foto; falso se è solo un buon punto di partenza. */
    val locked: Boolean,
) {
    companion object {
        /** Entro questo scarto due campi di catalogo sono lo stesso zoom e la stessa proporzione. */
        private const val SAME_ZOOM_DEGREES = 0.5f

        /**
         * @param declaredFov il campo di catalogo per lo zoom e la proporzione di queste foto.
         * @param overrideFov quello messo a mano nelle impostazioni; zero se non c'è.
         * @param cropFactor il ritaglio misurato da un'unione precedente, in tangente.
         * @param cropMeasuredAtFov il campo di catalogo a cui il ritaglio è stato misurato; zero se
         *   il profilo è di prima che lo si scrivesse.
         */
        fun choose(
            declaredFov: Float,
            overrideFov: Float,
            cropFactor: Float,
            cropMeasuredAtFov: Float,
        ): KnownLens? {
            if (overrideFov in 5f..170f) return KnownLens(overrideFov, manual = true, locked = true)
            if (cropFactor <= 0f || cropFactor >= 1f) return null
            val fov = 2f * atan(cropFactor * tan(declaredFov.toRadians() / 2f)).toDegrees()
            // A un altro zoom il ritaglio potrebbe non essere lo stesso: resta la stima migliore
            // che c'è, ma lì si lascia ancora alle foto la possibilità di correggerla.
            val sameZoom = abs(cropMeasuredAtFov - declaredFov) <= SAME_ZOOM_DEGREES
            return KnownLens(fov, manual = false, locked = sameZoom)
        }
    }
}
