package it.persoft.lunaultra.stitch

import it.persoft.lunaultra.data.JsonFileStore
import kotlinx.serialization.Serializable

/** Uno scatto e il suo passaporto, sotto il nome che la camera ha dato al file. */
@Serializable
data class DiaryShot(val name: String, val tag: PanoTag)

@Serializable
data class ShotLog(val shots: List<DiaryShot> = emptyList())

/**
 * Il diario degli angoli: dove guardava la camera, foto per foto.
 *
 * Il passaporto si può scrivere solo nelle copie sul telefono; l'originale sulla camera resta
 * senza. Chi lo riscarica dalla galleria, o l'ha scaricato per un'altra strada, si ritrova una
 * foto che non sa dov'era — e l'unione tornava a indovinarlo. Il nome del file però è lo stesso
 * dappertutto e porta data e ora: basta ricordare l'angolo sotto quel nome.
 */
class ShotDiary(private val store: JsonFileStore<ShotLog>) {

    fun remember(shots: List<DiaryShot>) {
        val names = shots.map { it.name }.toSet()
        store.update { log ->
            ShotLog((log.shots.filterNot { it.name in names } + shots).takeLast(MAX_SHOTS))
        }
    }

    /** Il passaporto di un file, anche se nella cartella del lavoro gli è stato messo un numero davanti. */
    fun find(fileName: String): PanoTag? = find(store.state.value.shots, fileName)

    companion object {
        private const val MAX_SHOTS = 3_000
        private val PLACE_PREFIX = Regex("^\\d{2,3}-")

        fun find(shots: List<DiaryShot>, fileName: String): PanoTag? {
            val bare = fileName.replace(PLACE_PREFIX, "")
            return shots.lastOrNull { it.name == fileName || it.name == bare }?.tag
        }
    }
}
