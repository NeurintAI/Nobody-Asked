package ai.neurint.agent.engine

import ai.neurint.agent.data.harmless
import ai.neurint.agent.tools.Call
import ai.neurint.agent.tools.Tool
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** How a model writes a tool call. Each family learned its own way; the model file's chat template tells which. */
enum class ToolFormat(val open: String, private val rules: String) {
  MINICPM("<function",
    "Tool usage guidelines:\n" +
      "- You may call zero or more functions. If no function calls are needed, just answer normally and do not include any <function ... </function>.\n" +
      "- When calling a function, return an XML object within <function ... </function> using:\n" +
      "<function name=\"function-name\"><param name=\"param-name\">param-value</param></function>\n" +
      "- param-value may be multi-line. If it contains <, & or newline characters, wrap it in a CDATA block: " +
      "<param name=\"param-name\"><![CDATA[...multi-line value...]]></param>"),
  /** Qwen 2.5 and 3, Hermes and many others. */
  JSON("<tool_call>",
    "For each function call, return a json object with function name and arguments within <tool_call></tool_call> XML tags:\n" +
      "<tool_call>\n{\"name\": <function-name>, \"arguments\": <args-json-object>}\n</tool_call>"),
  /** Newer Qwen models. */
  XML("<tool_call>",
    "If you choose to call a function ONLY reply in the following format with NO suffix:\n\n" +
      "<tool_call>\n<function=example_function_name>\n<parameter=example_parameter_1>\nvalue_1\n</parameter>\n</function>\n</tool_call>"),
  /** Gemma 4. Its texts stand between marks instead of quotes, and results belong to the model's own turn. */
  GEMMA("<|tool_call>", "");

  fun systemPrompt(base: String, tools: List<Tool>) =
    if (this == GEMMA) base.trim() + tools.joinToString("") { Gemma.declare(it) }
    else (base + "\n\n# Tools\n\nYou are provided with function signatures within <tools></tools> XML tags:\n<tools>\n" +
      tools.joinToString("\n") { it.spec().toString() } + "\n</tools>\n\n" + rules).trim()

  fun parse(reply: String): List<Call> = when (this) {
    MINICPM -> function.findAll(reply).map { f ->
      Call(f.groupValues[1], param.findAll(f.groupValues[2]).associate { p -> p.groupValues[1] to p.groupValues[2].ifEmpty { p.groupValues[3] } })
    }.toList()
    JSON -> block.findAll(reply).mapNotNull { b ->
      runCatching {
        val call = Json.parseToJsonElement(b.groupValues[1]).jsonObject
        Call(call.getValue("name").jsonPrimitive.content, call["arguments"]?.jsonObject.orEmpty().mapValues { (_, v) -> (v as? JsonPrimitive)?.content ?: v.toString() })
      }.getOrNull()
    }.toList()
    GEMMA -> Gemma.calls(reply)
    XML -> xmlCall.findAll(reply).map { f -> Call(f.groupValues[1].trim(), xmlParam.findAll(f.groupValues[2]).associate { it.groupValues[1].trim() to it.groupValues[2].trim() }) }.toList()
  }

  /** What the model gets back for [calls]. The [note] is for the model only. */
  fun results(calls: List<Call>, results: List<JsonObject>, note: String): String =
    if (this == GEMMA) results.mapIndexed { i, r -> Gemma.result(calls[i].name, if (i == results.lastIndex && note.isNotBlank()) JsonObject(r + ("note" to JsonPrimitive(note.trim()))) else r) }.joinToString("")
    else results.joinToString("\n") { "<tool_response>\n${harmless(it.toString())}\n</tool_response>" } + note

  /** The part of a reply to show: nothing from a tool call, not even one that is just starting. */
  fun visible(reply: String): String {
    val at = reply.indexOf(open)
    if (at >= 0) return reply.substring(0, at)
    val lt = reply.lastIndexOf('<')
    return if (lt >= 0 && open.startsWith(reply.substring(lt))) reply.substring(0, lt) else reply
  }

  companion object {
    private const val PARAM = """<param\s+name="([^"]+)"\s*>(?:\s*<!\[CDATA\[(.*?)]]>\s*|(.*?))</param>"""
    private val param = Regex(PARAM, RegexOption.DOT_MATCHES_ALL)
    private val function = Regex("""<function\s+name="([^"]+)"\s*>((?:\s*$PARAM)*)\s*</function>""", RegexOption.DOT_MATCHES_ALL)
    private val block = Regex("<tool_call>\\s*(\\{.*?\\})\\s*</tool_call>", RegexOption.DOT_MATCHES_ALL)
    private val xmlCall = Regex("<function=([^>]+)>(.*?)</function>", RegexOption.DOT_MATCHES_ALL)
    private val xmlParam = Regex("<parameter=([^>]+)>(.*?)</parameter>", RegexOption.DOT_MATCHES_ALL)

    /** Null if we do not know the model's way of calling tools; it can still chat. */
    fun of(template: String): ToolFormat? = when {
      "<|turn>" in template && "<|tool_call>" in template -> GEMMA
      "<|im_start|>" !in template || "<tool_response>" !in template -> null
      "<function name=" in template -> MINICPM
      "<function=" in template -> XML
      "<tool_call>" in template -> JSON
      else -> null
    }

    private val markers = Regex("<\\|im_start\\|>(system|user|assistant)?\\n?|<\\|im_end\\|>|<\\|endoftext\\|>|<\\|eot_id\\|>|<end_of_turn>|<turn\\|>|<\\|channel>.*?(<channel\\|>|$)|<think>.*?(</think>|$)", RegexOption.DOT_MATCHES_ALL)

    /** Without control marks and thinking. */
    fun clean(raw: String) = raw.replace(markers, "").trim()

    val stops = listOf("<|im_end|>", "<|eot_id|>", "<|endoftext|>", "<|im_start|>", "<end_of_turn>", "<turn|>", "<|turn>", "<|tool_response>")
  }
}
