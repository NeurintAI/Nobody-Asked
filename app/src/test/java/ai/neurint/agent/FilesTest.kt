package ai.neurint.agent

import ai.neurint.agent.data.*
import ai.neurint.agent.tools.*
import java.io.File
import java.nio.file.Files
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class FilesTest {
  private val dir = Files.createTempDirectory("pocket").toFile()
  private var settings = Settings(levels = mapOf(Permission.READ to Level.ALLOW, Permission.WRITE to Level.ALLOW), rules = listOf(Rule(Permission.READ, "Docs/Bank", Level.OFF), Rule(Permission.READ, "Docs/Work", Level.ASK)))
  private var asks = 0
  private val gate = Gate({ settings }, {}, { asks++; Answer.No }, {})
  private val docs = File(dir, "docs").apply { mkdirs() }
  private val tools = FileTools { mapOf("workspace" to Workspace(File(dir, "work")), "Docs" to Workspace(docs)) }.all.associateBy { it.name }
  private fun put(path: String, text: String) = File(docs, path).also { it.parentFile!!.mkdirs() }.writeText(text)
  private fun run(tool: String, vararg args: Pair<String, String>) = runBlocking { gate.use(tools.getValue(tool), Call(tool, mapOf(*args)), Asker("c")).result.toString() }

  @Test fun staysInside() {
    File(dir, "secret.txt").writeText("SECRET"); put("a.txt", "hello world")
    Files.createSymbolicLink(File(docs, "link").toPath(), dir.toPath())
    for (p in listOf("Docs/../secret.txt", "../secret.txt", "/etc/passwd", "workspace/../secret.txt", "Docs/link/secret.txt", "workspace/../../docs/a.txt")) { val r = run("read_file", "path" to p); assertTrue("$p: $r", "error" in r && "SECRET" !in r) }
    assertTrue("error" in run("write_file", "path" to "workspace/../x", "text" to "y")); assertFalse(File(dir, "x").exists())
    assertTrue("hello world" in run("read_file", "path" to "Docs/a.txt"))
    assertTrue("saved" in run("write_file", "path" to "workspace/n/b.md", "text" to "1\n2")); assertTrue("b.md" in run("list_files", "path" to "workspace/n"))
  }

  @Test fun stricterFoldersAreLeftOut() {
    put("Bank/pin.txt", "needle 1234"); put("Work/plan.txt", "needle plan"); put("Trips/x.txt", "a needle in hay")
    val found = run("search_files", "path" to "Docs", "words" to "needle")
    assertTrue(found, "Trips/x.txt" in found && "1234" !in found && "plan" !in found && "Bank" !in found)
    assertFalse("Bank" in run("list_files", "path" to "Docs"))
    assertTrue("error" in run("read_file", "path" to "Docs/Bank/pin.txt")); assertEquals(0, asks)
    assertTrue("error" in run("read_file", "path" to "Docs/Work/plan.txt")); assertEquals(1, asks)
  }

  private val files = ChatFiles(File(dir, "chats")) { SecretKeySpec(ByteArray(32) { 7 }, "AES") }

  private fun message(vararg m: Pair<String, String>): String {
    val out = java.io.ByteArrayOutputStream()
    for ((r, t) in m) for (s in listOf(r, t)) { val b = s.toByteArray(); out.write(java.nio.ByteBuffer.allocate(4).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(b.size).array()); out.write(b) }
    return java.util.Base64.getEncoder().encodeToString(out.toByteArray())
  }

  @Test fun keepsCopiesAndExportsChats() {
    val agent = Step(1, Kind.AGENT, "find it", State.DONE, result = "found", steps = listOf(Step(2, Kind.SEARCH, "q", State.DONE, result = "r")))
    val q = Message.user("Hello?\n\nSecond: \"line\" ü 😀"); val a = Message(fromUser = false, parts = listOf(Part.Work(listOf(agent)), Part.Text("Answer")), stats = Stats(5, 12.5f))
    val chat = Chat(title = "My: chat / 1", updated = 5, messages = listOf(q, a))
    assertTrue(files.save(chat)); files.saveSeen(chat.id, Seen("k", "sys", listOf(q.id, a.id), message("system" to "sys\n  two\n\nthree", "user" to "q\n", "assistant" to "- a: 'b' # c\ttab\n: x")))
    files.workspace(chat.id).mkdirs(); File(files.workspace(chat.id), "n.txt").writeText("note")
    files.saveMemory(chat.id, object : SavesMemory { override fun save(path: String): IntArray { File(path).writeText("KV"); return intArrayOf(1, 2, 3) }; override fun load(path: String, tokens: IntArray) = true }, "key")
    files.log(Action(permission = Permission.SEARCH, what = "q", sent = "Exa", by = "You allowed it", outcome = "Done", chat = chat.id)); files.log(Action(permission = Permission.SEARCH, what = "OTHER", by = "x", chat = "z"))
    assertEquals(chat, files.load(chat.id)); assertEquals(chat, ChatFiles(File(dir, "chats")) { SecretKeySpec(ByteArray(32) { 7 }, "AES") }.load(chat.id))
    assertTrue("on disk it is unreadable", File(dir, "chats").walkTopDown().filter { it.isFile && it.extension in listOf("chat", "seen", "tok", "") }.none { "Hello" in it.readText() || "OTHER" in it.readText() })
    fun export(e: Export, yaml: Boolean = false) = java.io.ByteArrayOutputStream().also { Exporter(files).write(chat.id, e, yaml, it) }.toByteArray()
    assertTrue(String(export(Export.TEXT)).contains("You:\nHello?") && String(export(Export.TEXT)).endsWith("Assistant:\nAnswer\n"))
    val out = File("build/exports").apply { deleteRecursively(); mkdirs() }
    for (e in listOf(Export.SEEN, Export.ACTIONS)) { File(out, "${e.name}.json").writeBytes(export(e)); File(out, "${e.name}.yaml").writeBytes(export(e, true)) }
    assertTrue("reported" in String(export(Export.SEEN)) && "OTHER" !in String(export(Export.ACTIONS)))
    val whole = export(Export.WHOLE)
    val back = Exporter(files).read(whole.inputStream())
    assertNotEquals(chat.id, back.id); assertEquals(chat.messages, files.load(back.id)!!.messages); assertEquals("note", File(files.workspace(back.id), "n.txt").readText())
    assertTrue(files.loadMemory(back.id, object : SavesMemory { override fun save(path: String) = intArrayOf(); override fun load(path: String, tokens: IntArray) = tokens.toList() == listOf(1, 2, 3) && File(path).readText() == "KV" }, "key"))
    val copy = files.copy(chat.id)!!; assertEquals("My: chat / 1 (copy 2)", copy.title); files.delete(chat.id); assertNotNull(files.load(copy.id)); assertNull(files.load(chat.id))
    assertThrows(Exception::class.java) { Exporter(files).read("junk".byteInputStream()) }
  }
}
