package ai.neurint.agent.tools

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import ai.neurint.agent.data.Folder
import ai.neurint.agent.data.Kind
import ai.neurint.agent.data.Permission
import java.io.File
import java.io.InputStream
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

class Entry(val name: String, val folder: Boolean, val bytes: Long)

/** One folder and what is in it. Paths are lists of names and never lead out of it. */
interface Root {
  /** Null if there is no such folder. */
  fun list(path: List<String>): List<Entry>?
  fun open(path: List<String>): InputStream?
  fun write(path: List<String>, text: String)
}

/** The chat's own folder inside the app. */
class Workspace(private val dir: File) : Root {
  private fun at(path: List<String>): File {
    val file = path.fold(dir) { d, name -> File(d, name) }
    require(file.canonicalPath == dir.canonicalPath || file.canonicalPath.startsWith(dir.canonicalPath + "/")) { "this path leads out of the workspace" }
    return file
  }
  override fun list(path: List<String>) = if (path.isEmpty() && !dir.exists()) emptyList() else at(path).listFiles()?.map { Entry(it.name, it.isDirectory, it.length()) }
  override fun open(path: List<String>) = at(path).takeIf { it.isFile }?.inputStream()
  override fun write(path: List<String>, text: String) { at(path).also { it.parentFile?.mkdirs() }.writeText(text) }
}

/** A folder that the user picked. Android itself keeps the app inside it. */
class PickedFolder(context: Context, private val tree: Uri) : Root {
  private val resolver = context.applicationContext.contentResolver
  private class Found(val id: String, val entry: Entry)

  private fun children(id: String): List<Found> {
    val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE)
    return resolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, id), columns, null, null, null)?.use { c ->
      buildList { while (c.moveToNext()) add(Found(c.getString(0), Entry(c.getString(1) ?: "?", c.getString(2) == Document.MIME_TYPE_DIR, c.getLong(3)))) }
    }.orEmpty()
  }
  private fun find(path: List<String>): Found? =
    path.fold<String, Found?>(Found(DocumentsContract.getTreeDocumentId(tree), Entry("", true, 0))) { at, name -> at?.takeIf { it.entry.folder }?.let { a -> children(a.id).firstOrNull { it.entry.name == name } } }

  override fun list(path: List<String>) = find(path)?.takeIf { it.entry.folder }?.let { children(it.id).map { c -> c.entry } }
  override fun open(path: List<String>) = find(path)?.takeIf { !it.entry.folder }?.let { resolver.openInputStream(DocumentsContract.buildDocumentUriUsingTree(tree, it.id)) }
  override fun write(path: List<String>, text: String) {
    val parent = find(path.dropLast(1))?.takeIf { it.entry.folder } ?: error("there is no folder ${path.dropLast(1).joinToString("/")}")
    val old = children(parent.id).firstOrNull { it.entry.name == path.last() }
    require(old?.entry?.folder != true) { "this is a folder" }
    val uri = if (old != null) DocumentsContract.buildDocumentUriUsingTree(tree, old.id)
      else DocumentsContract.createDocument(resolver, DocumentsContract.buildDocumentUriUsingTree(tree, parent.id), "application/octet-stream", path.last()) ?: error("the file could not be created")
    (resolver.openOutputStream(uri, "wt") ?: error("the file could not be written")).use { it.write(text.toByteArray()) }
  }
}

/** The model's view of files: the folder "workspace", and the user's folders by name. Nothing else exists for it. */
class FileTools(private val roots: () -> Map<String, Root>) {
  constructor(context: Context, workspace: File, folders: () -> List<Folder>) : this({ mapOf(WORKSPACE to Workspace(workspace)) + folders().associate { it.name to PickedFolder(context, Uri.parse(it.uri)) } })

  private fun parts(path: String): List<String> {
    val parts = path.trim().split('/').filter { it.isNotEmpty() && it != "." }
    require(".." !in parts && parts.none { '\u0000' in it }) { "'..' is not allowed in a path" }
    return parts
  }

  private inner class FileTool(name: String, description: String, params: List<Param>, val changes: Boolean, val say: (String, Call) -> String, val work: (List<String>, Call, Permit) -> JsonObject) :
    Tool(name, description, params, Kind.FILE, *(if (changes) arrayOf(Permission.WORKSPACE, Permission.WRITE) else arrayOf(Permission.WORKSPACE, Permission.READ))) {
    private fun path(call: Call) = parts(call["path"])
    override fun target(call: Call) = path(call).joinToString("/")
    override fun title(call: Call) = say(runCatching { target(call) }.getOrDefault(call["path"]).ifEmpty { "your folders" }, call)
    override fun permission(call: Call) = if (path(call).firstOrNull() == WORKSPACE) Permission.WORKSPACE else if (changes) Permission.WRITE else Permission.READ
    override fun details(call: Call) = if (changes) call["text"] else ""
    override fun scopes(call: Call): List<Pair<String, String>> {
      val parts = path(call)
      if (parts.isEmpty() || parts[0] == WORKSPACE) return emptyList()
      return parts.indices.reversed().map { parts.take(it + 1).joinToString("/") }.map { "in $it" to it }
    }
    override fun run(call: Call, permit: Permit): JsonObject {
      val parts = path(call)
      check(permit.covers(parts.joinToString("/"))) { "this is not allowed" }
      return work(parts, call, permit)
    }
    override fun outcome(result: JsonObject) = (result["note"] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
  }

  private fun root(parts: List<String>) = roots()[parts.firstOrNull()] ?: error("there is no folder ${parts.firstOrNull().orEmpty()}. list_files with an empty path shows all")

  private fun text(root: Root, path: List<String>, max: Int): String? {
    val bytes = (root.open(path) ?: return null).use { it.readNBytes(max) }
    return if (bytes.take(4000).any { it == 0.toByte() }) null else bytes.decodeToString()
  }

  val all: List<Tool> = listOf(
    FileTool("list_files", "Lists a folder.", listOf(Param("path", "Such as workspace or Documents/Trips; empty for all folders", false)), false, { p, _ -> "List $p" }) { parts, _, permit ->
      val entries = if (parts.isEmpty()) roots().keys.map { Entry(it, true, 0) } else root(parts).list(parts.drop(1)) ?: error("there is no such folder")
      val seen = entries.filter { it.name == WORKSPACE && parts.isEmpty() || permit.covers((parts + it.name).joinToString("/")) }.sortedWith(compareBy({ !it.folder }, { it.name.lowercase() }))
      buildJsonObject {
        putJsonArray("entries") { seen.take(MAX_ENTRIES).forEach { add(if (it.folder) it.name + "/" else "${it.name} (${it.bytes} bytes)") } }
        put("note", if (seen.size > MAX_ENTRIES) "the first $MAX_ENTRIES of ${seen.size} entries" else "${seen.size} ${if (seen.size == 1) "entry" else "entries"}")
      }
    },
    FileTool("search_files", "Finds files in a folder and its subfolders by name or text.", listOf(Param("path", "The folder"), Param("words", "What to look for")), false, { p, c -> "Search $p for “${c["words"]}”" }) { parts, call, permit ->
      val words = call["words"].lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
      require(words.isNotEmpty()) { "say what to look for" }
      val root = root(parts)
      val found = mutableListOf<Pair<String, String>>()
      var looked = 0
      val open = ArrayDeque(listOf(parts.drop(1)))
      while (open.isNotEmpty() && found.size < 20 && looked < MAX_SEARCHED) {
        val at = open.removeFirst()
        for (e in root.list(at) ?: error("there is no such folder")) {
          if (Thread.interrupted()) throw InterruptedException()
          val path = at + e.name
          val full = (listOf(parts[0]) + path).joinToString("/")
          if (!permit.covers(full)) continue
          if (e.folder) { open += path; continue }
          if (looked++ >= MAX_SEARCHED || found.size >= 20) break
          if (words.all { it in e.name.lowercase() }) { found += full to ""; continue }
          if (e.bytes > 2_000_000) continue
          val text = text(root, path, 500_000) ?: continue
          val low = text.lowercase()
          if (words.all { it in low }) { val i = low.indexOf(words[0]); found += full to text.substring(maxOf(0, i - 80), minOf(text.length, i + 160)).replace(Regex("\\s+"), " ") }
        }
      }
      buildJsonObject {
        putJsonArray("files") { found.forEach { (path, extract) -> addJsonObject { put("path", path); if (extract.isNotEmpty()) put("extract", extract) } } }
        put("note", "${found.size} found, looked at $looked files" + if (looked >= MAX_SEARCHED) "; there are more" else "")
      }
    },
    FileTool("read_file", "Reads a text file.", listOf(Param("path", "Such as Documents/list.txt"), Param("part", "For a long file: 1, 2, 3 and so on", false)), false, { p, c -> "Read $p" + if (c["part"].isEmpty()) "" else ", part ${c["part"]}" }) { parts, call, _ ->
      val text = text(root(parts), parts.drop(1), 2_000_000) ?: error("there is no such text file")
      val count = maxOf(1, (text.length + PART - 1) / PART)
      val part = (call["part"].toIntOrNull() ?: 1).coerceIn(1, count)
      buildJsonObject { put("text", text.drop((part - 1) * PART).take(PART)); put("note", if (count == 1) "the whole file" else "part $part of $count") }
    },
    FileTool("write_file", "Creates a text file, or replaces it.", listOf(Param("path", "Such as workspace/notes.md"), Param("text", "The whole content")), true, { p, _ -> "Write $p" }) { parts, call, _ ->
      require(parts.size > 1) { "the path needs a folder and a file name" }
      val root = root(parts)
      val before = root.open(parts.drop(1))?.use { true } ?: false
      root.write(parts.drop(1), call.args["text"].orEmpty())
      buildJsonObject { put("result", "saved"); put("note", if (before) "replaced the old file" else "new file") }
    },
  )

  companion object {
    const val WORKSPACE = "workspace"
    private const val MAX_ENTRIES = 100
    private const val MAX_SEARCHED = 500
    private const val PART = 4000 // characters, about 1,000 tokens
  }
}
