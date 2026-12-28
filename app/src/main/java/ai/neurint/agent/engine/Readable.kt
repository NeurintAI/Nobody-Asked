package ai.neurint.agent.engine

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** The texts in a tool's answer, for people. */
fun readable(e: JsonElement): String = when (e) {
  is JsonPrimitive -> e.content
  is JsonArray -> e.joinToString("\n\n") { readable(it) }
  is JsonObject -> e.values.joinToString("\n") { readable(it) }
}.trim()
