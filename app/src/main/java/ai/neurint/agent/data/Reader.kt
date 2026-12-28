package ai.neurint.agent.data

import android.content.Context
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.provider.OpenableColumns
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser

/** A file the user is adding to a message. */
data class Attachment(val name: String, val text: String? = null, /** Instead of the text. */ val shots: List<Shot> = emptyList(), val problem: String? = null, val id: String = newId()) {
  val loading get() = text == null && problem == null
}

/** What is in a file: its text, or images. */
class Content(val text: String, val shots: List<Shot> = emptyList())

/** Gets the text or the images out of a file. Errors are for the user. */
object Reader {
  private const val MAX_BYTES = 30_000_000
  private const val MAX_TEXT = 4_000_000

  fun name(context: Context, uri: Uri): String =
    runCatching { context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } }.getOrNull()?.ifBlank { null } ?: "File"

  fun read(context: Context, uri: Uri, name: String): Content {
    require(uri.scheme == "content") { "This file cannot be opened" } // never a path into this app's own storage
    val bytes = (context.contentResolver.openInputStream(uri) ?: error("This file cannot be opened")).use { it.readNBytes(MAX_BYTES + 1) }
    check(bytes.size <= MAX_BYTES) { "Larger than 30 MB" }
    if (bytes.startsWith("%PDF")) return (context.contentResolver.openFileDescriptor(uri, "r") ?: error("This file cannot be opened")).use { fd ->
      val pdf = try { PdfRenderer(fd) } catch (e: SecurityException) { error("This PDF has a password") }
      pdf.use { p -> val text = buildString { for (i in 0 until p.pageCount) { if (length > MAX_TEXT) break; p.openPage(i).use { page -> page.textContents.forEach { append(it.text).append('\n') } }; append('\n') } }
        if (text.isBlank()) Content("", Pictures.pages(name, p)) else Content(checked(text, "")) }
    }
    if (Pictures.isPicture(bytes)) return Content("", listOf(Pictures.read(name, bytes)))
    return Content(text(name, bytes))
  }

  /** Everything except PDF and images. */
  fun text(name: String, bytes: ByteArray): String {
    if (bytes.startsWith("PK")) return checked(office(bytes) ?: error("This kind of file cannot be read"), "There is no text in this file")
    val text = when {
      bytes.size > 1 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() -> String(bytes, Charsets.UTF_16)
      bytes.size > 1 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte() -> String(bytes, Charsets.UTF_16)
      else -> { check(bytes.take(8000).none { it == 0.toByte() }) { "This kind of file cannot be read" }; bytes.decodeToString().removePrefix("\uFEFF") }
    }
    return checked(if (name.lowercase().let { it.endsWith(".html") || it.endsWith(".htm") }) lines(Jsoup.parse(text), "p, li, h1, h2, h3, h4, h5, h6, td, th, pre, blockquote").ifBlank { Jsoup.parse(text).text() } else text, "This file is empty")
  }

  private fun ByteArray.startsWith(s: String) = size >= s.length && s.indices.all { this[it] == s[it].code.toByte() }
  private fun checked(text: String, empty: String) = text.replace("\r\n", "\n").trim().also { check(it.isNotEmpty()) { empty } }.take(MAX_TEXT)

  private fun lines(doc: Document, what: String) = doc.select(what).filter { e -> e.select(what).size == 1 }.joinToString("\n") { it.text() }.trim()

  /** Word, OpenDocument text, PowerPoint and e-books are zip files with XML in them. */
  private fun office(bytes: ByteArray): String? {
    val found = sortedMapOf<String, String>(compareBy<String> { it.length }.thenBy { it })
    var size = 0
    ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
      while (size < MAX_BYTES) {
        val name = (zip.nextEntry ?: break).name
        val kind = when { name == "word/document.xml" -> "p"; name == "content.xml" -> "o"; Regex("ppt/slides/slide\\d+\\.xml").matches(name) -> "a"; name.endsWith(".xhtml") || name.endsWith(".html") || name.endsWith(".htm") -> "h"; else -> continue }
        val part = zip.readNBytes(MAX_BYTES - size) // a small zip can hold very much
        size += part.size
        val text = part.decodeToString()
        found[name] = when (kind) {
          "p" -> paragraphs(text, "w:p", "w:t", "w:tab")
          "a" -> paragraphs(text, "a:p", "a:t", "")
          "o" -> Jsoup.parse(text, "", Parser.xmlParser()).let { d -> (d.getElementsByTag("text:p") + d.getElementsByTag("text:h")).toSet().let { all -> d.allElements.filter { it in all } }.joinToString("\n") { it.text() } }
          else -> lines(Jsoup.parse(text), "p, li, h1, h2, h3, h4, h5, h6, td, pre, blockquote")
        }
      }
    }
    return found.values.filter { it.isNotBlank() }.joinToString("\n\n").ifEmpty { null }
  }

  private fun paragraphs(xml: String, paragraph: String, run: String, tab: String) = Jsoup.parse(xml, "", Parser.xmlParser()).getElementsByTag(paragraph).joinToString("\n") { p ->
    p.allElements.joinToString("") { e: Element -> when (e.tagName()) { run -> e.wholeText(); tab -> "\t"; else -> "" } }
  }
}
