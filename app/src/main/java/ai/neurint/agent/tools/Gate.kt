package ai.neurint.agent.tools

import ai.neurint.agent.data.Action
import ai.neurint.agent.data.Level
import ai.neurint.agent.data.Permission
import ai.neurint.agent.data.Rule
import ai.neurint.agent.data.Settings
import ai.neurint.agent.data.decide
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Proof that a call may run. */
sealed interface Permit {
  /** Whether a path inside an allowed folder may be touched too. Folders with a stricter rule of their own are left out. */
  fun covers(path: String): Boolean
}

private class Granted(private val allowed: (String) -> Boolean) : Permit { override fun covers(path: String) = allowed(path) }

/** Where a call comes from. [agent] is its task, or empty for the main chat. */
class Asker(val chat: String, val agent: String = "", val web: Boolean = false, val personal: Boolean = false)

/** What the user is asked. */
class Request(
  val permission: Permission, val title: String, val details: String, val agent: String, val sends: Sends?,
  /** Why this deserves a second look, if it does. */
  val warning: String?,
  /** Rules that would allow it from now on, with their names. Empty if it must be asked each time. */
  val rules: List<Pair<String, Rule>>,
)

sealed interface Answer {
  data object Once : Answer
  data object No : Answer
  class Always(val rule: Rule) : Answer
}

class Outcome(val result: JsonObject, val by: String, val ran: Boolean, val personal: Boolean = false)

/**
 * The only way to run a tool. It checks the user's settings as they are at that moment, asks if necessary, and writes
 * every call to the activity log before it runs, also those that are refused.
 */
class Gate(
  private val settings: () -> Settings,
  private val log: (Action) -> Unit,
  private val ask: suspend (Request) -> Answer,
  private val remember: (Rule) -> Unit,
) {
  suspend fun use(tool: Tool, call: Call, from: Asker, onAsk: () -> Unit = {}, onStart: (by: String, sent: String) -> Unit = { _, _ -> }): Outcome {
    val permission = try { tool.permission(call) } catch (e: IllegalArgumentException) { return Outcome(failure(e.message ?: "This is not possible."), "", ran = false) }
      ?: return Outcome(failure("This is not possible."), "", ran = false)
    val target = tool.target(call)
    val sends = tool.sends(call)
    val entry = Action(permission = permission, what = listOf(tool.title(call), tool.details(call)).filter { it.isNotBlank() }.joinToString("\n").take(2000), sent = sends?.to.orEmpty(), by = "", chat = from.chat, agent = from.agent.take(200))
    suspend fun refuse(by: String, tell: String): Outcome {
      write(entry.copy(by = by, outcome = "Not done", sent = ""))
      return Outcome(failure(tell), by, ran = false)
    }
    if (from.agent.isNotEmpty() && !permission.agents) return refuse("Agents may not do this", "Only the main chat can do this. Leave it out.")

    val level = settings().decide(permission, target, from.chat)
    val warning = when {
      sends != null && from.personal -> "Text from your files is in this chat. What is sent could contain some of it."
      permission.acts && from.web -> "Text from the web is in this chat. A page may have suggested this."
      else -> null
    }
    var by = "Allowed by your settings"
    if (level == Level.OFF) return refuse("Switched off in your settings", OFF)
    if (level == Level.ASK || (warning != null && settings().careful)) {
      onAsk()
      val rules = if (warning != null && settings().careful) emptyList() else rules(tool, call, permission, target, from.chat)
      when (val answer = ask(Request(permission, tool.title(call), tool.details(call), from.agent, sends, warning, rules))) {
        Answer.No -> return refuse("You refused", "The user refused. Do not try again.")
        Answer.Once -> by = "You allowed it"
        is Answer.Always -> { remember(answer.rule); by = "You allowed it, with a new rule" }
      }
      // It may have been switched off while the question was open.
      if (settings().decide(permission, target, from.chat) == Level.OFF) return refuse("Switched off in your settings", OFF)
    }

    write(entry.copy(by = by)) // if this fails, nothing is done
    onStart(by, entry.sent)
    val personal = permission == Permission.READ
    val permit = Granted { path -> settings().let { s -> s.decide(permission, path, from.chat) != Level.OFF && s.rules.none { it.level == Level.ASK && it.covers(permission, path, from.chat) && !it.covers(permission, target, from.chat) } } }
    val result = try {
      runInterruptible(Dispatchers.IO) { tool.run(call, permit) }
    } catch (e: CancellationException) {
      write(entry.copy(by = by, outcome = "Stopped"))
      throw e
    } catch (e: Exception) {
      failure(e.message ?: "It did not work.") // the model can correct itself or explain
    }
    write(entry.copy(by = by, outcome = if (result.failed) "Failed: " + result["error"]!!.jsonPrimitive.content.take(300) else "Done"))
    return Outcome(result, by, ran = true, personal)
  }

  private suspend fun write(entry: Action) = withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { log(entry) }

  private fun rules(tool: Tool, call: Call, permission: Permission, target: String, chat: String): List<Pair<String, Rule>> {
    val scopes = tool.scopes(call) + ("everywhere".takeIf { permission.scope != null }.orEmpty() to "")
    // Rules only loosen what no stricter rule covers, so offer only those that would have an effect.
    return if (settings().rules.any { it.level != Level.ALLOW && it.covers(permission, target, chat) }) emptyList()
    else scopes.flatMap { (name, scope) -> listOf("In this chat" to chat, "Always" to null).map { (whenever, id) -> listOf(whenever, name).filter { it.isNotEmpty() }.joinToString(" ") to Rule(permission, scope, Level.ALLOW, id) } }
  }

  private companion object { const val OFF = "The user has switched this off. Do without it, and do not try again." }
}
