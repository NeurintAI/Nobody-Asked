package ai.neurint.agent.tools

import ai.neurint.agent.data.Kind
import ai.neurint.agent.data.Level
import ai.neurint.agent.data.Permission
import ai.neurint.agent.data.Settings
import ai.neurint.agent.data.level
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

class Param(val name: String, val description: String, val required: Boolean = true)

data class Call(val name: String, val args: Map<String, String>) {
  operator fun get(name: String) = args[name].orEmpty().trim()
}

/** What leaves the phone, and where it goes. */
class Sends(val to: String, val what: String)

/**
 * Something the model can do. To add one, extend this class and list it in [Toolbox]. [run] needs a [Permit], which only the
 * [Gate] can give, so there is no way around the user's permissions.
 */
abstract class Tool(val name: String, val description: String, val params: List<Param>, val kind: Kind, private vararg val uses: Permission) {
  /** The line shown in the chat. */
  abstract fun title(call: Call): String

  /** Which of its permissions this call needs. Null for work inside the app only. */
  open fun permission(call: Call): Permission? = uses.firstOrNull()

  /** The site, path or app that rules are compared with. */
  open fun target(call: Call): String = ""

  /** Everything the user should see before allowing it, if the title does not say it all. */
  open fun details(call: Call): String = ""

  open fun sends(call: Call): Sends? = null

  /** Narrower rules to offer: how to name them, and their scope. */
  open fun scopes(call: Call): List<Pair<String, String>> = emptyList()

  /** Whether the model hears about it at all. */
  fun offered(settings: Settings) = uses.isEmpty() || uses.any { settings.level(it) != Level.OFF }

  /** Runs on a background thread, which is interrupted when the user stops the reply. Errors go back to the model. */
  abstract fun run(call: Call, permit: Permit): JsonObject

  /** One line about how it went. */
  open fun outcome(result: JsonObject): String = ""

  fun spec() = buildJsonObject {
    put("type", "function")
    putJsonObject("function") {
      put("name", name)
      put("description", description)
      putJsonObject("parameters") {
        put("type", "object")
        putJsonObject("properties") { for (p in params) putJsonObject(p.name) { put("type", "string"); put("description", p.description) } }
        putJsonArray("required") { params.filter { it.required }.forEach { add(it.name) } }
      }
    }
  }
}

fun failure(text: String) = buildJsonObject { put("error", text) }
val JsonObject.failed get() = "error" in this
