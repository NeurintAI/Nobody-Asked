package ai.neurint.agent.data

import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable enum class WebSearch(val label: String) { EXA("Exa"), BING("Bing") }
@Serializable enum class Look(val label: String) { SYSTEM("System"), LIGHT("Light"), DARK("Dark") }

/** The user's choices. Null means that the app decides. */
@Serializable
data class Settings(
  val model: String? = null, // file name
  val web: WebSearch = WebSearch.EXA,
  val searches: Int? = null,
  val agents: Int = 4,
  val atOnce: Int? = null,
  val levels: Map<Permission, Level> = emptyMap(), // only what the user changed
  val rules: List<Rule> = emptyList(),
  val folders: List<Folder> = emptyList(),
  /** Ask even if a rule allows it, when text from the web and the user's own data come together in a chat. */
  val careful: Boolean = true,
  val instructions: String = "",
  val temperature: Float = 0.7f,
  val context: Int = 16384,
  /** Summarize the older part of a chat when the memory is nearly full. */
  val compact: Boolean = true,
  /** Tokens for each image: more detail takes longer to read. */
  val detail: Int = 280,
  val keepModel: Boolean = true,
  val look: Look = Look.SYSTEM,
)

val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }

class SettingsStore(private val prefs: SharedPreferences) {
  private val state = MutableStateFlow(prefs.getString(KEY, null)?.let { runCatching { json.decodeFromString<Settings>(it) }.getOrNull() } ?: Settings())
  val current: StateFlow<Settings> = state

  @Synchronized fun change(edit: (Settings) -> Settings) {
    state.value = edit(state.value)
    prefs.edit().putString(KEY, json.encodeToString(Settings.serializer(), state.value)).apply()
  }

  private companion object { const val KEY = "settings" }
}
