package ai.neurint.agent.engine

import ai.neurint.agent.data.harmless
import ai.neurint.agent.tools.Call
import ai.neurint.agent.tools.Tool
import kotlinx.serialization.json.*

/** How Gemma 4 writes functions, calls and results: like JSON, but names have no quotes and texts have marks of their own. */
internal object Gemma {
  private const val MARK = "<|\"|>"

  /** Text from outside must not contain the marks that give a message its structure. */
  private fun text(s: String) = MARK + harmless(s) + MARK

  fun declare(tool: Tool): String {
    val params = tool.params.sortedBy { it.name }
    val properties = params.joinToString(",") { "${it.name}:{description:${text(it.description)},type:${text("STRING")}}" }
    val required = tool.params.filter { it.required }.takeIf { it.isNotEmpty() }?.joinToString(",", "required:[", "],") { text(it.name) }.orEmpty()
    return "<|tool>declaration:${tool.name}{description:${text(tool.description)},parameters:{${if (params.isEmpty()) "" else "properties:{$properties},"}${required}type:${text("OBJECT")}}}<tool|>"
  }

  fun result(name: String, result: JsonObject) = "<|tool_response>response:$name${write(result)}<tool_response|>"

  private fun write(e: JsonElement): String = when (e) {
    is JsonObject -> e.entries.sortedBy { it.key }.joinToString(",", "{", "}") { (k, v) -> "$k:${write(v)}" }
    is JsonArray -> e.joinToString(",", "[", "]") { write(it) }
    is JsonPrimitive -> if (e.isString) text(e.content) else e.content
  }

  private val call = Regex("<\\|tool_call>\\s*call:([A-Za-z0-9_.-]+)\\s*\\{")

  /** Only complete calls. */
  fun calls(reply: String): List<Call> = call.findAll(reply).mapNotNull { m -> arguments(reply, m.range.last + 1)?.let { Call(m.groupValues[1], it) } }.toList()

  private fun arguments(s: String, from: Int): Map<String, String>? {
    val found = linkedMapOf<String, String>()
    var i = from
    while (true) {
      while (i < s.length && (s[i] == ',' || s[i].isWhitespace())) i++
      if (i >= s.length) return null
      if (s[i] == '}') return found
      val colon = s.indexOf(':', i).takeIf { it >= 0 } ?: return null
      val name = s.substring(i, colon).replace(MARK, "").trim().trim('"')
      i = colon + 1
      while (i < s.length && s[i].isWhitespace()) i++
      if (s.startsWith(MARK, i)) {
        val end = s.indexOf(MARK, i + MARK.length).takeIf { it >= 0 } ?: return null
        found[name] = s.substring(i + MARK.length, end)
        i = end + MARK.length
      } else {
        val start = i
        var depth = 0
        while (i < s.length && !(depth == 0 && (s[i] == ',' || s[i] == '}'))) {
          if (s.startsWith(MARK, i)) { i = (s.indexOf(MARK, i + MARK.length).takeIf { it >= 0 } ?: return null) + MARK.length; continue }
          if (s[i] == '{' || s[i] == '[') depth++ else if (s[i] == '}' || s[i] == ']') depth--
          i++
        }
        found[name] = s.substring(start, i).replace(MARK, "\"").trim().trim('"')
      }
    }
  }
}
