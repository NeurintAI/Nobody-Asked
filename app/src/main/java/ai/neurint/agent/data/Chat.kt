package ai.neurint.agent.data

import androidx.compose.runtime.Immutable
import java.util.Locale
import java.util.UUID
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

fun newId(): String = UUID.randomUUID().toString()

/** Everything here is immutable: a changed reply shares all parts that did not change, so only those are drawn again. */
@Immutable @Serializable
data class Chat(val id: String = newId(), val title: String = "", val updated: Long = 0, val messages: List<Message> = emptyList()) {
  val info get() = ChatInfo(id, title, updated)
}

/** What the list of chats needs to know. */
@Immutable @Serializable
data class ChatInfo(val id: String, val title: String, val updated: Long)

@Immutable @Serializable
data class Message(
  val id: String = newId(),
  val fromUser: Boolean,
  val parts: List<Part>,
  val seconds: Int = 0,
  val stats: Stats? = null,
  /** Why it ended early, for the user. */
  val problem: String? = null,
  val writing: Boolean = false,
  /** What the model is doing right now, and how far it is with it. */
  val now: String = "",
  val progress: Float? = null,
) {
  val text get() = parts.filterIsInstance<Part.Text>().joinToString("\n\n") { it.text }
  val steps get() = parts.filterIsInstance<Part.Work>().flatMap { it.steps }

  companion object { fun user(text: String) = Message(fromUser = true, parts = listOf(Part.Text(text))) }
}

@Immutable @Serializable
sealed interface Part {
  @Immutable @Serializable @SerialName("text") data class Text(val text: String) : Part
  /** Tools and agents used one after another. */
  @Immutable @Serializable @SerialName("work") data class Work(val steps: List<Step>) : Part
}

@Serializable enum class Kind { SEARCH, PAGE, FILE, PHONE, AGENT }
@Serializable enum class State { WAITING, WORKING, DONE, FAILED }

@Immutable @Serializable
data class Step(
  val id: Int,
  val kind: Kind,
  val title: String,
  val state: State = State.WORKING,
  /** One line about how it went, such as the sites found. */
  val detail: String = "",
  /** Where data was sent, if any left the phone. */
  val sent: String = "",
  /** Who allowed or refused it. */
  val by: String = "",
  /** Text from the user's own files was read. */
  val personal: Boolean = false,
  /** What it returned, for reading in full. */
  val result: String = "",
  val since: Long = 0,
  val seconds: Int = 0,
  // For agents
  val steps: List<Step> = emptyList(),
  val stats: Stats? = null,
  val now: String = "",
  val progress: Float? = null,
)

/** Length and writing speed. Time spent reading is not included. */
@Immutable @Serializable
data class Stats(val tokens: Int, val speed: Float) {
  override fun toString() = "$tokens tokens" + if (speed > 0) String.format(Locale.US, " · %.1f tok/s", speed) else ""
}

fun duration(seconds: Int) = if (seconds < 60) "$seconds s" else "${seconds / 60} min ${seconds % 60} s"
