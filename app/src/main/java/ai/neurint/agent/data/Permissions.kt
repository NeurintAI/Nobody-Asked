package ai.neurint.agent.data

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable

@Serializable enum class Level(val label: String) { OFF("Off"), ASK("Ask"), ALLOW("Allow") }

/**
 * Every kind of thing the model can do outside its own head. All start with [Level.ASK]; only the chat's private workspace,
 * which holds nothing of the user's, starts with [Level.ALLOW].
 */
@Serializable
enum class Permission(val label: String, val about: String, val group: String, val scope: String? = null, val start: Level = Level.ASK, val agents: Boolean = false) {
  SEARCH("Search the web", "Sends the search words to a search service.", "Web", agents = true),
  PAGE("Open web pages", "Sends the address to that site.", "Web", scope = "Site, such as wikipedia.org", agents = true),
  READ("Look into your folders", "List, search and read files, only in folders you added.", "Files", scope = "Folder or file, such as Documents/Trips", agents = true),
  WRITE("Change your files", "Create or replace files in folders you added.", "Files", scope = "Folder or file, such as Documents/Trips"),
  WORKSPACE("Use the chat's workspace", "A private folder inside this app, one for each chat. None of your files are in it.", "Files", start = Level.ALLOW),
  TIMER("Start timers", "", "Phone"),
  ALARM("Set alarms", "", "Phone"),
  EVENT("Fill in calendar events", "You save them yourself.", "Phone"),
  MESSAGE("Fill in messages", "Texts and emails. You send them yourself.", "Phone"),
  MAP("Show places on the map", "The map app may look the place up online.", "Phone"),
  APP("Open apps", "", "Phone", scope = "Name of the app");

  /** Changes something, or acts on the phone. */
  val acts get() = group == "Phone" || this == WRITE
}

/** An exception to a permission's level. An empty [scope] means everywhere, a null [chat] every chat. */
@Immutable @Serializable
data class Rule(val permission: Permission, val scope: String = "", val level: Level, val chat: String? = null) {
  fun covers(permission: Permission, target: String, chat: String) =
    this.permission == permission && (this.chat == null || this.chat == chat) && within(permission, target)

  private fun within(permission: Permission, target: String) = scope.isEmpty() || when (permission) {
    Permission.READ, Permission.WRITE -> target == scope || target.startsWith("$scope/")
    Permission.PAGE -> target == scope || target.endsWith(".$scope")
    else -> target.equals(scope, ignoreCase = true)
  }

  companion object {
    /** What the user typed, in the form that is compared. */
    fun scope(permission: Permission, text: String): String = when (permission) {
      Permission.PAGE -> text.trim().lowercase().substringAfter("://").removePrefix("www.").substringBefore('/').substringBefore(':')
      Permission.READ, Permission.WRITE -> text.trim().split('/').map { it.trim() }.filter { it.isNotEmpty() }.joinToString("/")
      else -> text.trim()
    }
  }
}

/** The strictest rule that covers it wins: Off, then Ask, then Allow. Without a rule the permission's own level counts. A permission that is off stays off. */
fun Settings.decide(permission: Permission, target: String, chat: String): Level {
  val own = level(permission)
  if (own == Level.OFF) return Level.OFF
  return rules.filter { it.covers(permission, target, chat) }.minOfOrNull { it.level } ?: own
}

fun Settings.level(permission: Permission) = levels[permission] ?: permission.start

/** A folder the user picked in Android's own dialog; the app cannot see any other. */
@Immutable @Serializable data class Folder(val name: String, val uri: String)

/** An entry in the activity log. */
@Immutable @Serializable
data class Action(
  val id: String = newId(), val time: Long = System.currentTimeMillis(), val permission: Permission, val what: String,
  /** Where it was sent, if it left the phone. */
  val sent: String = "",
  /** Who decided: "You allowed it", "Allowed by a rule" and so on. */
  val by: String, val outcome: String = "Started", val chat: String = "", val agent: String = "",
)
