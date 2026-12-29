package ai.neurint.agent.data

import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.serialization.json.*

enum class Export(val label: String, val about: String, val data: Boolean) {
  TEXT("Conversation", "What you and the model wrote, as plain text.", false),
  SEEN("What the model saw", "Its instructions, every message, search result and file it read, and what its agents did and reported.", true),
  ACTIONS("All actions", "Everything it did or tried to do in this chat, where data was sent, and who allowed it.", true),
  WHOLE("Whole chat with its memory", "To continue later or keep a copy: conversation, what the model saw, its memory and its workspace. Can be large.", false);

  fun fileName(title: String, yaml: Boolean): String {
    val base = title.replace(Regex("[^\\p{L}\\p{N} _-]"), "").trim().take(40).trim().ifEmpty { "Chat" }
    return when (this) { TEXT -> "$base.txt"; WHOLE -> "$base.nobodyasked"; else -> "$base - ${if (this == SEEN) "seen" else "actions"}.${if (yaml) "yaml" else "json"}" }
  }
}

/** Writes chats to files that the user keeps. These are not encrypted. */
class Exporter(private val files: ChatFiles) {
  private val pretty = Json { prettyPrint = true; encodeDefaults = false }

  fun write(id: String, what: Export, yaml: Boolean, out: OutputStream) {
    val chat = files.load(id) ?: error("The chat could not be read")
    when (what) {
      Export.TEXT -> out.write(text(chat).toByteArray())
      Export.SEEN -> out.write(data(seen(chat, files.loadSeen(id)), yaml))
      Export.ACTIONS -> out.write(data(actions(chat, files.actions().filter { it.chat == id }), yaml))
      Export.WHOLE -> whole(chat, out)
    }
  }

  private fun data(e: JsonElement, yaml: Boolean) = (if (yaml) yaml(e) else pretty.encodeToString(JsonElement.serializer(), e) + "\n").toByteArray()

  private fun whole(chat: Chat, out: OutputStream) = ZipOutputStream(out).run {
    fun add(name: String, write: () -> Unit) { putNextEntry(ZipEntry(name)); write(); closeEntry() }
    setLevel(1) // the memory hardly gets smaller
    add("chat.json") { write(json.encodeToString(chat).toByteArray()) }
    files.loadSeen(chat.id)?.let { add("seen.json") { write(json.encodeToString(it).toByteArray()) } }
    files.memoryOf(chat.id)?.let { (tokens, memory) ->
      add("tokens") { write(tokens) }
      add("memory") { memory.inputStream().use { it.copyTo(this) } }
    }
    chat.messages.flatMap { it.pictures }.forEach { p -> files.picture(chat.id, p.id)?.let { add("pictures/${p.id}") { write(it) } } }
    val work = files.workspace(chat.id)
    work.walkTopDown().filter { it.isFile }.forEach { f -> add("workspace/" + f.relativeTo(work).path) { f.inputStream().use { it.copyTo(this) } } }
    finish()
  }

  /** Takes a [Export.WHOLE] file back in, as a new chat. */
  fun read(input: InputStream): Chat {
    var chat: Chat? = null
    val id = newId()
    try {
      ZipInputStream(input).use { zip ->
        while (true) {
          val name = (zip.nextEntry ?: break).name
          if (name == "chat.json") {
            val from = json.decodeFromString<Chat>(String(zip.readBytes()))
            chat = from.copy(id = id, title = ChatFiles.copyTitle(from.title, files.list().map { it.title }.toSet()).let { t -> if (files.list().any { it.title == from.title }) t else from.title }, updated = System.currentTimeMillis())
            check(files.save(chat!!)) { "The chat could not be saved" }
            continue
          }
          checkNotNull(chat) { "This is not a saved chat" }
          when {
            name == "seen.json" -> files.saveSeen(id, json.decodeFromString<Seen>(String(zip.readBytes())))
            // Used only if it belongs to the very same model file; otherwise the text is read again.
            name == "tokens" -> files.putTokens(id, zip.readBytes())
            name == "memory" -> files.putMemory(id, zip)
            name.startsWith("pictures/") -> files.savePicture(id, name.removePrefix("pictures/"), zip.readBytes())
            name.startsWith("workspace/") && !name.endsWith("/") -> {
              val work = files.workspace(id)
              val file = java.io.File(work, name.removePrefix("workspace/"))
              require(file.canonicalPath.startsWith(work.canonicalPath + "/")) { "This file is damaged" }
              file.parentFile?.mkdirs()
              file.outputStream().use { zip.copyTo(it) }
            }
          }
        }
      }
      return chat ?: error("This is not a saved chat")
    } catch (e: Exception) {
      if (chat != null) files.delete(id)
      throw e
    }
  }

  companion object {
    fun text(chat: Chat) = chat.title + "\n\n" + chat.messages.filter { it.text.isNotBlank() || it.files.isNotEmpty() || it.pictures.isNotEmpty() || it.problem != null }.joinToString("\n\n") { m ->
      (if (m.fromUser) "You:\n" else "Assistant:\n") + (m.pictures.map { "[Image: ${it.name}]" } + m.files.map { "[File: ${it.name}]" } + listOfNotNull(m.text.ifBlank { null }, m.problem?.let { "[$it]" })).joinToString("\n")
    } + "\n"

    private fun JsonObjectBuilder.head(chat: Chat) { put("chat", chat.title); put("exported", Instant.now().toString()) }

    /** The messages in the engine's own form: for each its role and its text, both with their length before them. */
    fun messages(bytes: ByteArray): List<Pair<String, String>> {
      val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
      val parts = buildList { while (buffer.remaining() >= 4) { val n = buffer.getInt(); check(n in 0..buffer.remaining()) { "damaged" }; add(ByteArray(n).also { buffer.get(it) }.decodeToString()) } }
      return parts.chunked(2).filter { it.size == 2 }.map { it[0] to it[1] }
    }

    private val mark = Regex("\u001A[0-9a-f]{8}\u001A")
    private fun imageless(text: String) = mark.replace(text, "[image]")

    fun seen(chat: Chat, seen: Seen?) = buildJsonObject {
      head(chat)
      if (seen != null) put("model", seen.model.substringAfterLast('/').substringBefore('|'))
      putJsonArray("messages") {
        // Everything before a summary, then the summary and what followed.
        if (seen != null) (seen.earlier.flatMap { messages(Base64.getDecoder().decode(it)) } + messages(seen.bytes())).forEach { (role, text) -> addJsonObject { put("role", role); put("text", imageless(text)) } }
        else chat.messages.forEach { m -> addJsonObject { put("role", if (m.fromUser) "user" else "assistant"); put("text", imageless(m.forModel(true))) } }
      }
      val agents = chat.messages.flatMap { it.steps }.filter { it.kind == Kind.AGENT }
      if (agents.isNotEmpty()) putJsonArray("agents") {
        agents.forEach { a ->
          addJsonObject {
            put("task", a.title); put("state", a.state.name.lowercase())
            putJsonArray("tools") { a.steps.forEach { s -> addJsonObject { put("tool", s.kind.name.lowercase()); put("what", s.title); put("returned", s.result) } } }
            put("reported", a.result)
            a.stats?.let { put("tokens", it.tokens); put("tokens_per_second", it.speed) }
          }
        }
      }
    }

    fun actions(chat: Chat, actions: List<Action>) = buildJsonObject {
      head(chat)
      putJsonArray("actions") {
        actions.sortedBy { it.time }.forEach { a ->
          addJsonObject {
            put("time", Instant.ofEpochMilli(a.time).toString()); put("action", a.permission.name.lowercase()); put("what", a.what)
            put("left_the_phone", a.sent.isNotEmpty()); if (a.sent.isNotEmpty()) put("sent_to", a.sent)
            put("permission", a.by); put("outcome", a.outcome); if (a.agent.isNotEmpty()) put("agent", a.agent)
          }
        }
      }
    }

    private val plainKey = Regex("[A-Za-z_][A-Za-z0-9_]*")

    /** Long texts as blocks, so that they can be read; everything else quoted as in JSON, which is also YAML. */
    fun yaml(e: JsonElement, indent: Int = 0): String {
      val pad = "  ".repeat(indent)
      fun value(v: JsonElement): String = when {
        v is JsonObject && v.isNotEmpty() || v is JsonArray && v.isNotEmpty() -> "\n" + yaml(v, indent + 1)
        v is JsonPrimitive && v.isString && canBlock(v.content) -> " |2-\n" + v.content.lines().joinToString("") { if (it.isEmpty()) "\n" else "$pad  $it\n" }
        else -> " $v\n"
      }
      return when (e) {
        is JsonObject -> e.entries.joinToString("") { (k, v) -> "$pad${if (plainKey.matches(k)) k else JsonPrimitive(k).toString()}:${value(v)}" }
        is JsonArray -> e.joinToString("") { v -> if (v is JsonObject && v.isNotEmpty()) "$pad- " + yaml(v, indent + 1).removePrefix("$pad  ") else "$pad-${value(v)}" }
        else -> "$pad$e\n"
      }
    }

    private fun canBlock(s: String) = '\n' in s && s.isNotBlank() && !s.endsWith("\n") && s.none { it != '\n' && it != '\t' && (it < ' ' || it in '\u007f'..'\u009f' || it == '\u2028' || it == '\u2029' || it == '\ufeff' || it.isSurrogate()) }
  }
}
