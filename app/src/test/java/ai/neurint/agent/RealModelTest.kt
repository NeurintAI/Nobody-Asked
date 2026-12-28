package ai.neurint.agent

import ai.neurint.agent.data.*
import ai.neurint.agent.engine.*
import ai.neurint.agent.tools.*
import java.io.File
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The engine with a real model on this computer, and tools that do not need the internet. Only when REAL_MODEL names a file. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
abstract class RealModel(private val path: String?, name: String) {

  private val dir = File("build/$name").apply { deleteRecursively(); mkdirs() }
  private var settings = Settings(temperature = 0.01f, levels = mapOf(Permission.READ to Level.ALLOW))
  private val asked = mutableListOf<Request>()
  private var answer: Answer = Answer.Once
  private val files = ChatFiles(File(dir, "chats")) { SecretKeySpec(ByteArray(32), "AES") }
  private val gate = Gate({ settings }, files::log, { asked += it; answer }, {})
  private val searched = java.util.Collections.synchronizedList(mutableListOf<String>())
  private inner class FakeSearch : Tool("web_search", "Searches the live web. Returns titles, addresses and extracts.", listOf(Param("query", "What to search for")), Kind.SEARCH, Permission.SEARCH) {
    override fun title(call: Call) = call["query"]
    override fun sends(call: Call) = Sends("a test", call["query"])
    override fun run(call: Call, permit: Permit) = buildJsonObject { searched += call["query"]; Thread.sleep(300); putJsonArray("results") { addJsonObject { put("title", "Towers"); put("url", "https://towers.example/list"); put("extract", "The Zorblax Tower is 412 metres tall. The Quibble Tower is 377 metres tall.") } } }
  }
  private val eyes = System.getenv("REAL_VISION")?.let(::File)?.takeIf { v -> path != null && Gguf.read(File(path))!!.sees(Gguf.read(v)!!) }
  private fun engine() = Engine(files, File(dir, "states"), gate, { _, chat -> listOf(FakeSearch()) + FileTools { mapOf("workspace" to Workspace(files.workspace(chat))) }.all }, vision = { eyes })
  private var engine = engine()
  private fun ask(chat: Chat, text: String, stopAfter: Long? = null, added: List<Part> = emptyList()): Chat = runBlocking {
    val q = Message.user(text, added); val live = LiveReply(); val t = System.currentTimeMillis()
    val watch = System.getenv("REAL_LOG")?.let { f -> launch(Dispatchers.IO) { while (true) { delay(3000); live.message.value.let { File(f).appendText("${System.currentTimeMillis() - t} ${it.now} ${it.steps.map { s -> s.title }} ${it.text.takeLast(150)}\n") } } } }
    val job = async(Dispatchers.Default) { engine.reply(chat, q, live, File(path!!), settings) }
    if (stopAfter != null) { while (live.message.value.text.length < stopAfter) delay(10); job.cancel(); }
    val m = runCatching { job.await() }.getOrElse { live.message.value }
    watch?.cancel()
    println("ASK $text\n[${System.currentTimeMillis() - t} ms ${m.stats} ${m.problem}] ${m.steps.map { "${it.kind}/${it.state}/${it.title}/${it.by}/${it.steps.size}" }}\n${m.text}\n")
    chat.copy(title = "t", messages = chat.messages + q + m).also { files.save(it) }
  }

  @Test fun talksUsesToolsAndRemembers() {
    if (path == null) return
    var chat = ask(Chat(), "My cat is called Biscuit. Say hi to her in one sentence.")
    assertTrue(chat.messages.last().text.isNotBlank() && chat.messages.last().problem == null)
    chat = ask(chat, "Search the web: how tall is the Zorblax Tower?")
    assertTrue(searched.isNotEmpty() && asked.isNotEmpty()); assertTrue("412" in chat.messages.last().text)
    assertEquals("You allowed it", chat.messages.last().steps.first().by)
    // Another chat knows nothing of it; the first one comes back with everything
    val other = ask(Chat(), "What is my cat called? If you do not know, say that you do not know.")
    assertFalse("Biscuit" in other.messages.last().text)
    chat = ask(chat, "Write a very long story about the sea.", stopAfter = 80)
    runBlocking { engine.saveMemory(); engine.unload() }
    engine = engine() // as if the app was closed
    val n = searched.size
    chat = ask(files.load(chat.id)!!, "What is my cat called, and how tall was the Quibble Tower in your earlier search result? Do not search again.")
    assertTrue("Biscuit" in chat.messages.last().text)
    if ("15B" in path) assertTrue("377" in chat.messages.last().text)
    assertEquals(n, searched.size)
    // Refused, then switched off
    answer = Answer.No
    val refused = ask(Chat(), "Search the web: how tall is the Quibble Tower?")
    assertEquals(n, searched.size); assertTrue(refused.messages.last().steps.all { it.state == State.FAILED })
    settings = settings.copy(levels = settings.levels + (Permission.SEARCH to Level.OFF)); asked.clear()
    ask(Chat(), "Call web_search to find out how tall the Quibble Tower is."); assertEquals(n, searched.size); assertTrue(asked.none { it.permission == Permission.SEARCH })
    runBlocking { engine.unload() }
  }

  private fun draw(chat: Chat, name: String, w: Int, h: Int, tokens: Int, paint: android.graphics.Canvas.(android.graphics.Paint) -> Unit): Part.Picture {
    val image = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
    android.graphics.Canvas(image).run { drawColor(android.graphics.Color.WHITE); paint(android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)) }
    val png = java.io.ByteArrayOutputStream().also { image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    val (part, jpeg) = Pictures.fit(Pictures.read(name, png), tokens)
    File(dir, "$name.jpg").writeBytes(jpeg)
    files.savePicture(chat.id, part.id, jpeg)
    return part
  }

  /** Shapes, a receipt, a second image later, a question about the first, and the same after a restart. */
  @Test fun seesImages() {
    if (path == null || eyes == null) return
    var chat = Chat()
    fun reply() = chat.messages.last().also { assertNull(it.problem) }.text.lowercase()
    val shapes = draw(chat, "shapes", 900, 700, 280) { p -> p.color = android.graphics.Color.RED; drawCircle(210f, 330f, 130f, p); p.color = android.graphics.Color.BLUE; drawRect(540f, 200f, 800f, 460f, p) }
    chat = ask(chat, "Which shapes are in this image, in which colours, and which one is on the left?", added = listOf(shapes))
    reply().let { assertTrue("red" in it && "blue" in it && "circle" in it && ("square" in it || "rectangle" in it)) }
    val receipt = draw(chat, "receipt", 700, 900, 280) { p -> p.color = android.graphics.Color.BLACK; p.textSize = 34f
      listOf("CORNER BAKERY", "", "Rye bread          4.20", "Apple cake         3.75", "Coffee             2.90", "", "TOTAL             10.85").forEachIndexed { i, l -> drawText(l, 60f, 120f + i * 80, p) } }
    chat = ask(chat, "What did the apple cake cost, and what is the total?", added = listOf(receipt)); reply().let { assertTrue("3.75" in it && "10.85" in it) }
    chat = ask(chat, "Back to the first image: what colour is the circle? One word."); assertTrue("red" in reply())
    runBlocking { engine.saveMemory(); engine.unload() }
    engine = engine()
    chat = ask(files.load(chat.id)!!, "And what does the coffee on the receipt cost?"); assertTrue("2.90" in reply())
    // Without what it remembers, everything is looked at again.
    runBlocking { engine.unload() }; engine = engine(); files.delete("x"); File(dir, "chats").listFiles()!!.filter { it.extension == "kv" || it.extension == "tok" || it.extension == "seen" }.forEach { it.delete() }
    chat = ask(files.load(chat.id)!!, "Which shop is the receipt from?"); assertTrue("bakery" in reply())
    // Small print on a whole page, with the detail that scanned pages get
    val page = Chat().let { c -> c to draw(c, "page", 1240, 1754, 560) { p -> p.color = android.graphics.Color.BLACK; p.textSize = 26f
      (1..36).forEach { i -> drawText(if (i == 23) "23. The deposit of 1,480 euros is returned within six weeks after moving out." else "$i. The tenant keeps room number $i clean and reports any damage to the owner.", 90f, 100f + i * 43, p) } } }
    val small = ask(page.first, "How high is the deposit, and when is it returned?", added = listOf(page.second)).messages.last().text.lowercase()
    assertTrue("1,480" in small && ("six" in small || "6" in small))
    // A question without words, and an agentless new chat that knows nothing of it
    val other = ask(Chat(), "What was in the image?"); assertFalse("bakery" in other.messages.last().text.lowercase())
    runBlocking { engine.unload() }
  }

  /** Ordinary questions with the app's own tools and the real web. Only when REAL_WEB is set. */
  @Test fun searchesTheWeb() {
    if (path == null || System.getenv("REAL_WEB") == null) return
    settings = Settings(levels = Permission.entries.associateWith { Level.ALLOW })
    val box = Toolbox(org.robolectric.RuntimeEnvironment.getApplication(), files, { settings }) { true }
    engine = Engine(files, File(dir, "states"), gate, box::of)
    val missed = System.getenv("REAL_WEB")!!.split("|").filter { q ->
      val m = ask(Chat(), q).messages.last()
      m.steps.forEach { println("  ${it.kind} ${it.state} ${it.title} -> ${it.detail} ${it.result.take(200)}") }
      m.problem != null || m.text.isBlank() || m.steps.none { (it.kind == Kind.SEARCH || it.steps.any { s -> s.kind == Kind.SEARCH }) && it.state == State.DONE }
    }
    runBlocking { engine.unload() }
    assertEquals(emptyList<String>(), missed)
  }

  @Test fun readsAddedFiles() {
    if (path == null) return
    val short = "Rental contract\nThe monthly rent for the flat is 1,340 euros. The deposit is 2,680 euros.\nNotice period: three months."
    var chat = ask(Chat(), "What is the deposit?", added = Session.fit(listOf("contract.txt" to short), settings.context, emptyList(), "What is the deposit?"))
    assertTrue("2,680" in chat.messages.last().text || "2680" in chat.messages.last().text || "2.680" in chat.messages.last().text)
    chat = ask(chat, "And how long is the notice period?"); assertTrue("three" in chat.messages.last().text.lowercase() || "3" in chat.messages.last().text)
    // The answer is far behind what fits into the message
    val rooms = (1..1500).joinToString("\n") { "Room $it is on floor ${it / 50} and has ${it % 4 + 1} windows." + if (it == 1200) " The spare key for the greenhouse is under the blue bench in this room." else "" }
    val long = Session.fit(listOf("building.txt" to rooms), settings.context, emptyList(), "Where is the spare key for the greenhouse?"); assertTrue(long[0].note.isNotEmpty())
    chat = Chat(); Workspace(files.workspace(chat.id)).write(listOf("building.txt"), rooms)
    chat = ask(chat, "Where is the spare key for the greenhouse?", added = long)
    chat = ask(chat, "How many windows does room 733 have?", added = listOfNotNull(Session.passages("building.txt", rooms, "How many windows does room 733 have?", 5000, false))) // 2
    println("FOLLOW-UP ${chat.messages.last().text}"); chat = chat.copy(messages = chat.messages.dropLast(2))
    println("LONG FILE ${if ("blue bench" in chat.messages.last().text) "found" else "NOT found"}")
    if ("15B" in path || "E4B" in path) assertTrue("blue bench" in chat.messages.last().text)
    runBlocking { engine.unload() }
  }

  @Test fun agentsWorkForTheChat() {
    if (path == null || ("15B" !in path && "gemma-4" !in path)) return
    val chat = ask(Chat(), "Use two agents: one finds the height of the Zorblax Tower, the other the height of the Quibble Tower. Then say which is taller.")
    val agents = chat.messages.last().steps.filter { it.kind == Kind.AGENT }
    assertEquals(2, agents.size); assertTrue(agents.all { it.state == State.DONE && it.stats!!.tokens > 3 }); assertTrue(asked.all { it.agent.isNotEmpty() })
    assertTrue("Zorblax" in chat.messages.last().text)
    val made = ask(chat, "Save the two heights in the file workspace/heights.txt, then tell me it is done.")
    assertTrue("412" in File(files.workspace(chat.id), "heights.txt").readText()); assertTrue(made.messages.last().steps.any { it.kind == Kind.FILE })
    runBlocking { engine.unload() }
  }
}

class SecondModelTest : RealModel(System.getenv("REAL_MODEL2"), "real2")
class RealModelTest : RealModel(System.getenv("REAL_MODEL"), "real")
