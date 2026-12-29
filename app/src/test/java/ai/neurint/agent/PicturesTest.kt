package ai.neurint.agent

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import ai.neurint.agent.data.*
import ai.neurint.agent.data.State
import ai.neurint.agent.engine.*
import ai.neurint.agent.tools.*
import ai.neurint.agent.ui.*
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Rule as JRule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper

/** Draws the screens with made-up content: app/build/pictures/NAME-light.png and -dark.png. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = android.app.Application::class, qualifiers = "w411dp-h914dp-xhdpi")
class PicturesTest {
  @get:JRule val rule = createAndroidComposeRule<ComponentActivity>()
  private val now = System.currentTimeMillis()
  private fun search(id: Int, q: String, state: State = State.DONE) = Step(id, Kind.SEARCH, q, state, if (state == State.DONE) "ipma.pt, weather.com" else if (state == State.FAILED) "The search failed or found nothing." else "", result = "x", sent = "Exa; if it fails also Bing and Wikipedia", by = "You allowed it", since = now - 3000, seconds = if (state == State.WORKING) 0 else 4)
  private val agents = Part.Work(listOf(
    Step(1, Kind.AGENT, "Height of the Eiffel Tower", State.DONE, result = "330 m", seconds = 24, stats = Stats(99, 13.2f), steps = listOf(search(2, "Eiffel Tower height"))),
    Step(3, Kind.AGENT, "Height of Tokyo Tower", State.WORKING, since = now - 8000, steps = listOf(search(4, "Tokyo Tower height")), now = "Reading what it found", progress = 0.4f),
    Step(5, Kind.AGENT, "Height of the CN Tower", State.WAITING)))
  private fun live(vararg parts: Part, doing: String) = LiveReply().also { l -> parts.forEach { p -> if (p is Part.Text) l.text(p.text) else (p as Part.Work).steps.forEach { l.add(it) } }; l.now(doing); l.stats(Stats(45, 14.6f)) }
  private val chat = listOf(
    Message.user("Will it rain in Lisbon tomorrow?"),
    Message(fromUser = false, parts = listOf(Part.Work(listOf(search(1, "weather Lisbon tomorrow"))), Part.Text("Tomorrow in Lisbon: **18 °C**, light rain in the morning ([IPMA](https://www.ipma.pt)).")), seconds = 21, stats = Stats(64, 14.2f)),
    Message.user("What is the derivative of x ln x?"),
    Message(fromUser = false, parts = listOf(Part.Text("By the product rule:\n\n\\[\\frac{d}{dx}\\,x\\ln x = \\ln x + 1\\]\n\n| x | value |\n|---|---|\n| 1 | 1 |\n| 2 | 1.69 |")), seconds = 6, stats = Stats(48, 15.0f)))

  private val sample by lazy { java.io.ByteArrayOutputStream().also { o -> Bitmap.createBitmap(900, 700, Bitmap.Config.ARGB_8888).also { b -> android.graphics.Canvas(b).run { drawColor(0xFFDDE7C7.toInt()); drawCircle(300f, 350f, 180f, android.graphics.Paint().apply { color = 0xFFCC4433.toInt() }) } }.compress(Bitmap.CompressFormat.JPEG, 90, o) }.toByteArray() }
  private val scenes: List<Pair<String, @Composable () -> Unit>> = listOf(
    "chat" to { Column { ModelButton(ModelState.Ready("m"), null, "MiniCPM5-15B-A2.5B.gguf", emptyList(), {}, {}); Box(Modifier.weight(1f)) { Messages(chat, null) } } },
    "memory" to { val u = Usage("c", 12_310, 16384, 2140, 412); Column {
      Row(Modifier.padding(8.dp)) { listOf(0.08f, 0.38f, 0.75f, 1f).forEach { MemoryButton(Usage("c", (16384 * it).toInt(), 16384), true, true, {}) {} } }
      Box(Modifier.weight(1f)) { Messages(chat, null, Summary("- Lisbon: rain tomorrow", chat[1].id)) }
      Column(Modifier.padding(24.dp)) { MemoryDetails(u, true) {} } } },
    "files" to { Column { Box(Modifier.weight(1f)) { Messages(listOf(Message.user("Which of these rooms is cheaper?", listOf(Part.File("Hotel offer.pdf", "x", 5200), Part.File("Travel guide to Lisbon and the coast.epub", "x", 412_000, "n"))), chat[1]), null) }
      Input(listOf(Attachment("Notes.docx", "x".repeat(2300)), Attachment("Big report.pdf"), Attachment("photo.zip", problem = "This kind of file cannot be read")), {}, {}, null, "", {}, false, false, true, { true }, {}) } },
    "images" to { CompositionLocalProvider(LocalPictures provides { sample }) { Column { Box(Modifier.weight(1f)) { Messages(listOf(Message.user("What did the cake cost?", listOf(Part.Picture("a", "a", 900, 700, 280))), chat[1], Message.user("And these?", List(3) { Part.Picture("b$it", "b$it", 700, 900, 280) })), null) }
      Input(listOf(Attachment("receipt.jpg", "", listOf(Shot("r", sample, 900, 700))), Attachment("Scan.pdf", "", List(4) { Shot("r", sample, 900, 700, true) })), {}, {}, Blind("MiniCPM5-2B cannot see images.", "Use gemma-4-E4B-it-Q4_0"), "", {}, false, false, true, { true }, {}) } } },
    "agents" to { Messages(chat.take(1), remember { live(Part.Text("I'll have three agents look these up."), agents, doing = "3 agents are working") }) },
    "ask-search" to { Column(Modifier.padding(top = 40.dp)) {
      Ask(Request(Permission.SEARCH, "weather Lisbon tomorrow", "", "", Sends("Exa; if it fails also Bing and Wikipedia", "weather Lisbon tomorrow"), null, listOf("Always" to Rule(Permission.SEARCH, level = Level.ALLOW))), 1, null) {}
      Ask(Request(Permission.PAGE, "example.org/health?q=back+pain", "", "Find opening hours", Sends("example.org", "https://example.org/health?q=back+pain"), "Text from your files is in this chat. What is sent could contain some of it.", emptyList()), 2, null) {}
      Ask(Request(Permission.WRITE, "Write Documents/Trips/lisbon.md", "# Lisbon\n\n- Day 1: museum\n- Day 2: beach", "", null, null, listOf("Always" to Rule(Permission.WRITE, level = Level.ALLOW))), 1, "Trip planning") {} } },
    "permissions" to { PermissionsPage(Settings(levels = mapOf(Permission.SEARCH to Level.ALLOW, Permission.PAGE to Level.OFF), folders = listOf(Folder("Documents", "u")), rules = listOf(Rule(Permission.READ, "Documents/Trips", Level.ALLOW))), {}, {}) },
    "settings" to { SettingsPage(Settings(), {}, {}) },
    "activity" to { ActivityList(listOf(Action(permission = Permission.SEARCH, what = "weather Lisbon tomorrow", sent = "Exa; if it fails also Bing and Wikipedia", by = "You allowed it", outcome = "Done", chat = "c"), Action(permission = Permission.WRITE, what = "Write Documents/a.txt", by = "You refused", outcome = "Not done", chat = "c")), mapOf("c" to "Weather"), {}, {}) },
    "models" to { ModelsList(listOf(ModelFile("MiniCPM5-15B-A2.5B.gguf", 8_550_000_000), ModelFile("gemma-4-E4B-it-Q4_0.gguf", 4_590_807_392, "v", 559_874_848), ModelFile("gemma-4-E2B-it-Q4_0.gguf", 2_841_481_184, eyes = Models.offers[3].eyes)), listOf(OtherFile("flux-schnell-Q4_0.gguf", 6_700_000_000, "Makes images. This app cannot run such models yet.")), listOf(Arriving("MiniCPM5-2B-imatrix-Q4_K_M.gguf", 600_000_000, 1_561_325_344, speed = 14_300_000)), "MiniCPM5-15B-A2.5B.gguf", 91_000_000_000, ThisPhone("Other", setOf("i8mm", "asimddp", "asimdhp"), 16_000_000_000), {}, {}, {}, {}, { true }, {}, {}, {}) },
    "models-other" to { ModelsList(emptyList(), emptyList(), emptyList(), null, 91_000_000_000, ThisPhone("SM8750", setOf("i8mm", "asimddp", "asimdhp"), 11_600_000_000), {}, {}, {}, {}, { true }, {}, {}, {}) },
    "export" to { Column(Modifier.padding(24.dp)) { ExportChoices(Export.SEEN, false, {}, {}) } },
  )

  @Test fun draws() {
    rule.mainClock.autoAdvance = false
    val folder = File("build/pictures").apply { deleteRecursively(); mkdirs() }
    val scene = mutableStateOf(0); val look = mutableStateOf(Look.LIGHT)
    rule.setContent { AppTheme(look.value) { Surface(Modifier.fillMaxSize()) { key(scene.value) { scenes[scene.value].second() } } } }
    for (l in listOf(Look.LIGHT, Look.DARK)) for (i in scenes.indices) {
      rule.runOnUiThread { look.value = l; scene.value = i }
      repeat(25) { rule.mainClock.advanceTimeByFrame(); Thread.sleep(6); ShadowLooper.idleMainLooper() }
      val view = rule.activity.window.decorView
      val b = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
      rule.runOnUiThread { view.draw(android.graphics.Canvas(b)) }
      File(folder, "${scenes[i].first}-${l.name.lowercase()}.png").let { f -> f.outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }; assertTrue(f.length() > 3000) }
    }
  }
}
