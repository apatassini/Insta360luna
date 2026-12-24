package it.persoft.lunaultra.stitch

import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.max
import kotlin.math.sqrt
import kotlin.math.tan

/** Un dettaglio visto da due foto: il pixel nella foto ferma e quello nella foto mobile. */
class SharedPoint(val fixedX: Float, val fixedY: Float, val movingX: Float, val movingY: Float)

/** Una giunzione: due foto già allineate alla meglio e i dettagli che hanno in comune. */
class SharedJoint(val fixed: FramePlacement, val moving: FramePlacement, val points: List<SharedPoint>)

/** Che cosa si è capito del barilotto, con i numeri che lo dicono. */
data class BarrelVerdict(
    val outcome: Outcome,
    /** La lente da usare: quella di partenza, se non c'è niente da correggere. */
    val lens: PinholeLens,
    /** Il barilotto letto e la sua incertezza, in frazione della distanza dell'angolo dal centro. */
    val barrel: Float = 0f,
    val uncertainty: Float = 0f,
    /** Errore sulle giunzioni non usate per il calcolo, senza e con la correzione, in pixel. */
    val errorBefore: Float = 0f,
    val errorAfter: Float = 0f,
) {
    enum class Outcome { CORRECT, ABSENT, UNMEASURABLE }
}

/**
 * Misura il barilotto dai dettagli in comune fra le foto.
 *
 * Due foto prese ruotando la camera devono combaciare dappertutto con una sola rotazione. Se la
 * lente curva le linee, la rotazione che le fa combaciare al centro della sovrapposizione le
 * lascia fuori ai bordi, sempre nello stesso modo: è quel residuo, comune a tutte le giunzioni,
 * che si misura qui. Per ogni giunzione si lasciano liberi pan, tilt e rollio; in comune ci sono
 * il barilotto e un ritocco della focale, perché i due si somigliano e fissare male la seconda
 * farebbe inventare il primo.
 *
 * Nessuno sa se la camera corregge già la lente quando scrive il JPEG, quindi si applica solo
 * quello che supera tre prove: il numero è più grande della sua incertezza, metà delle giunzioni
 * dà lo stesso numero dell'altra metà, e la correzione calcolata su una metà fa combaciare
 * meglio l'altra. La parallasse di un oggetto vicino può imitare il barilotto in una giunzione,
 * ma non nello stesso modo in tutte.
 */
object BarrelEstimator {

    /** [focalTolerance] è quanto può essere sbagliata la focale di [lens], in frazione. */
    fun estimate(joints: List<SharedJoint>, lens: PinholeLens, focalTolerance: Float): BarrelVerdict {
        val usable = joints.filter { it.points.size >= MIN_POINTS_PER_JOINT }
        val unknown = BarrelVerdict(BarrelVerdict.Outcome.UNMEASURABLE, lens)
        if (usable.size < 2 || usable.sumOf { it.points.size } < MIN_POINTS) return unknown
        val whole = solve(usable, lens, focalTolerance, withBarrel = true) ?: return unknown

        // Alternate, non prima e seconda metà: così ciascuna metà vede tutta la scena, e una
        // zona difficile non finisce tutta dalla stessa parte.
        val halves = (0..1).map { side -> usable.filterIndexed { i, _ -> i % 2 == side } }
        val curved = halves.map { solve(it, lens, focalTolerance, withBarrel = true) ?: return unknown }
        val plain = halves.map { solve(it, lens, focalTolerance, withBarrel = false) ?: return unknown }

        // La lente trovata su una metà si prova sull'altra, dove si rifà solo il puntamento.
        fun crossed(found: List<Solution>): Float? = trimmedRms(
            halves.indices.flatMap { side ->
                (solve(halves[side], found[1 - side].lens, null, withBarrel = false) ?: return null).errors
            },
        )
        val before = crossed(plain) ?: return unknown
        val after = crossed(curved) ?: return unknown

        val size = abs(whole.lens.barrel)
        val outcome = when {
            whole.uncertainty > MAX_UNCERTAINTY || size >= PinholeLens.BARREL_LIMIT * 0.99f ->
                BarrelVerdict.Outcome.UNMEASURABLE
            size < max(SIGNIFICANCE * whole.uncertainty, MIN_BARREL) -> BarrelVerdict.Outcome.ABSENT
            abs(curved[0].lens.barrel - curved[1].lens.barrel) > max(MAX_DISAGREEMENT * size, MIN_BARREL) ->
                BarrelVerdict.Outcome.UNMEASURABLE
            after > before * MIN_GAIN -> BarrelVerdict.Outcome.ABSENT
            else -> BarrelVerdict.Outcome.CORRECT
        }
        return BarrelVerdict(
            outcome = outcome,
            lens = if (outcome == BarrelVerdict.Outcome.CORRECT) whole.lens else lens,
            barrel = whole.lens.barrel,
            uncertainty = whole.uncertainty,
            errorBefore = before,
            errorAfter = after,
        )
    }

    private class Solution(val lens: PinholeLens, val uncertainty: Float, val errors: List<Float>)

    /**
     * Minimi quadrati su tre angoli per giunzione, più focale e barilotto uguali per tutte.
     *
     * Con [focalTolerance] nulla la lente è quella che è, e si cerca solo il puntamento.
     */
    private fun solve(
        joints: List<SharedJoint>,
        start: PinholeLens,
        focalTolerance: Float?,
        withBarrel: Boolean,
    ): Solution? {
        // Pan, tilt e rollio della foto mobile. La scala della focale per foto si lascia fuori:
        // qui la lente è una sola, ed è proprio lei che si sta misurando.
        val poses = joints.map {
            floatArrayOf(it.moving.effectivePan, it.moving.effectiveTilt, it.moving.rollDegrees)
        }
        val anchors = joints.map { it.fixed.copy(focalScale = 1f) }
        var stretch = 0f
        var barrel = start.barrel
        var uncertainty = 0f

        fun lensAt(stretch: Float, barrel: Float) = PinholeLens(
            start.imageWidth,
            start.imageHeight,
            2f * atan(tan(start.horizontalFovDegrees.toRadians() / 2f) / (1f + stretch)).toDegrees(),
            barrel,
        )

        fun error(joint: Int, point: SharedPoint, pose: FloatArray, lens: PinholeLens): FloatArray {
            val world = frameToWorld(point.fixedX, point.fixedY, anchors[joint], lens)
            val seen = projectToFrame(world[0], world[1], FramePlacement(pose[0], pose[1], rollDegrees = pose[2]), lens)
            return floatArrayOf(seen.x - point.movingX, seen.y - point.movingY)
        }

        fun errorsNow(lens: PinholeLens): List<List<FloatArray>> =
            joints.mapIndexed { j, joint -> joint.points.map { error(j, it, poses[j], lens) } }

        repeat(ROUNDS) {
            val lens = lensAt(stretch, barrel)
            val stretched = lensAt(stretch + STRETCH_STEP, barrel)
            val bent = lensAt(stretch, barrel + BARREL_STEP)
            val errors = errorsNow(lens)
            val lengths = errors.flatten().map { length(it) }.sorted()
            val typical = lengths[lengths.size / 2].coerceAtLeast(MIN_ERROR)
            // Righe: pan, tilt, rollio, focale, barilotto. L'ultima colonna è il termine noto.
            val systems = joints.map { Array(5) { DoubleArray(6) } }
            // Quello che le giunzioni dicono della lente, tolto il puntamento di ciascuna.
            val shared = Array(2) { DoubleArray(3) }
            joints.forEachIndexed { j, joint ->
                val m = systems[j]
                val turned = List(3) { axis -> poses[j].copyOf().also { it[axis] += ANGLE_STEP } }
                joint.points.forEachIndexed { p, point ->
                    val e = errors[j][p]
                    val slopes = Array(5) { k ->
                        val moved = when (k) {
                            3 -> error(j, point, poses[j], stretched)
                            4 -> error(j, point, poses[j], bent)
                            else -> error(j, point, turned[k], lens)
                        }
                        val step = if (k == 3) STRETCH_STEP else if (k == 4) BARREL_STEP else ANGLE_STEP
                        floatArrayOf((moved[0] - e[0]) / step, (moved[1] - e[1]) / step)
                    }
                    // Chi sta molto più fuori degli altri pesa poco: è un aggancio sbagliato.
                    val far = length(e) / (typical * OUTLIER_SCALE)
                    val weight = if (far <= 1f) 1.0 else 1.0 / (far * far)
                    for (axis in 0..1) {
                        for (a in 0 until 5) {
                            for (b in 0 until 5) m[a][b] += weight * slopes[a][axis] * slopes[b][axis]
                            m[a][5] -= weight * slopes[a][axis] * e[axis]
                        }
                    }
                }
                // Gli angoli della giunzione si eliminano subito: le giunzioni poi si sommano in
                // un sistema di due incognite, invece che in uno grande come la panoramica.
                for (pivot in 0..2) {
                    if (m[pivot][pivot] < 1e-6) return null
                    for (row in 0 until 5) {
                        if (row == pivot) continue
                        val factor = m[row][pivot] / m[pivot][pivot]
                        for (column in pivot until 6) m[row][column] -= factor * m[pivot][column]
                    }
                }
                for (a in 0..1) for (b in 0..2) shared[a][b] += m[a + 3][b + 3]
            }

            val sigma = typical * MEDIAN_TO_SIGMA
            if (focalTolerance == null) {
                shared[0] = doubleArrayOf(1.0, 0.0, 0.0)
                shared[1][0] = 0.0
            } else {
                // La focale ha già un valore: ci si allontana solo se i punti lo pretendono.
                val trust = (sigma / focalTolerance).toDouble().let { it * it }
                shared[0][0] += trust
                shared[0][2] -= trust * stretch
            }
            if (!withBarrel) {
                shared[1] = doubleArrayOf(0.0, 1.0, 0.0)
                shared[0][1] = 0.0
            }
            val determinant = shared[0][0] * shared[1][1] - shared[0][1] * shared[1][0]
            if (determinant <= shared[0][0] * shared[1][1] * 1e-9) return null
            val dStretch = (shared[0][2] * shared[1][1] - shared[0][1] * shared[1][2]) / determinant
            val dBarrel = (shared[0][0] * shared[1][2] - shared[1][0] * shared[0][2]) / determinant
            stretch = (stretch + dStretch.toFloat()).coerceIn(-MAX_STRETCH, MAX_STRETCH)
            barrel = (barrel + dBarrel.toFloat()).coerceIn(-PinholeLens.BARREL_LIMIT, PinholeLens.BARREL_LIMIT)
            if (withBarrel) uncertainty = (sigma * sqrt(shared[0][0] / determinant)).toFloat()
            systems.forEachIndexed { j, m ->
                for (a in 0..2) {
                    poses[j][a] += ((m[a][5] - m[a][3] * dStretch - m[a][4] * dBarrel) / m[a][a]).toFloat()
                }
            }
        }
        val lens = lensAt(stretch, barrel)
        return Solution(lens, uncertainty, errorsNow(lens).flatten().map { length(it) })
    }

    private fun length(e: FloatArray): Float = sqrt(e[0] * e[0] + e[1] * e[1])

    /** L'errore quadratico senza il decimo peggiore, che sono gli agganci sbagliati. */
    private fun trimmedRms(errors: List<Float>): Float {
        val good = errors.sorted().take((errors.size * 9 / 10).coerceAtLeast(1))
        return sqrt(good.sumOf { (it * it).toDouble() } / good.size).toFloat()
    }

    private const val MIN_POINTS_PER_JOINT = 24
    private const val MIN_POINTS = 100
    private const val ROUNDS = 8

    // I passi delle derivate: abbastanza grandi da non affogare nella precisione dei Float.
    private const val ANGLE_STEP = 0.05f
    private const val STRETCH_STEP = 0.005f
    private const val BARREL_STEP = 0.005f

    private const val MIN_ERROR = 0.05f
    private const val OUTLIER_SCALE = 3f

    /** Dalla mediana delle distanze in due dimensioni allo scarto di una coordinata sola. */
    private const val MEDIAN_TO_SIGMA = 0.85f
    private const val MAX_STRETCH = 0.06f

    /** Sotto l'uno e mezzo per mille sull'angolo la correzione vale meno del suo ricampionamento. */
    private const val MIN_BARREL = 0.0015f
    private const val SIGNIFICANCE = 4f
    private const val MAX_UNCERTAINTY = 0.006f

    /** Le due metà devono dare lo stesso numero entro questa frazione. */
    private const val MAX_DISAGREEMENT = 0.5f

    /** Quanto deve scendere l'errore sulle giunzioni di controprova: almeno il cinque per cento. */
    private const val MIN_GAIN = 0.95f
}
