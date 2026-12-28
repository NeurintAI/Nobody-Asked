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
  private fun engine() = Engine(files, File(dir, "states"), gate, { _, chat -> listOf(FakeSearch()) + FileTools { mapOf("workspace" to Workspace(files.workspace(chat))) }.all })
  private var engine = engine()
  private fun ask(chat: Chat, text: String, stopAfter: Long? = null, added: List<Part.File> = emptyList()): Chat = runBlocking {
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
