package ai.neurint.agent

import android.content.Context
import android.os.Looper
import ai.neurint.agent.data.*
import ai.neurint.agent.engine.ModelState
import ai.neurint.agent.tools.*
import java.io.File
import java.nio.file.Files
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** What a user does, without the screens. Needs a small model: SMALL_MODEL and, for changing models, SMALL_MODEL2. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class SessionTest {
  private val context get() = RuntimeEnvironment.getApplication()
  private var now: () -> String = { "" }
  private fun until(what: String, seconds: Int = 60, done: () -> Boolean) {
    val end = System.currentTimeMillis() + seconds * 1000
    while (!done()) { check(System.currentTimeMillis() < end) { "waited too long: $what; ${now()}" }; shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(3) }
  }

  @Test fun aDayInTheApp() {
    val small = System.getenv("SMALL_MODEL") ?: return
    val second = System.getenv("SMALL_MODEL2") ?: return
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val models = Models(context, scope)
    val a = File(small).name; val b = File(second).name
    for (f in listOf(small, second)) models.path(File(f).name).also { it.parentFile!!.mkdirs(); if (!it.exists()) Files.createSymbolicLink(it.toPath(), File(f).toPath()) }
    val files = ChatFiles(Files.createTempDirectory("chats").toFile()) { SecretKeySpec(ByteArray(32), "AES") }
    val settings = SettingsStore(context.getSharedPreferences("s", Context.MODE_PRIVATE)); settings.change { it.copy(model = a, temperature = 0.01f, agents = 0, levels = Permission.entries.filter { p -> p.group == "Phone" || p.group == "Web" }.associateWith { Level.OFF } + (Permission.WORKSPACE to Level.ASK)) }
    var alerts = 0
    val s = Session(scope, settings, models, files, { _, chat -> FileTools { mapOf("workspace" to Workspace(files.workspace(chat))) }.all }, File(files.workspace("x").parentFile, "states"), onQuestion = { alerts++ })
    now = { "${s.engine.state.value} ${s.ongoing.value?.live?.message?.value}" }
    s.start(); s.entered()
    until("model loaded") { s.engine.state.value is ModelState.Ready }
    assertFalse("nothing to send", s.send("  "))

    // Leave a chat while it is answering, look at another, come back
    assertTrue(s.send("Tell me a long story about the sea, here in the chat. Do not use files."))
    val first = s.shown.value.chat.id
    until("text") { check(s.ongoing.value != null) { "ended: ${s.shown.value.chat.messages.last()}" }; s.ongoing.value!!.live.message.value.text.length > 60 }
    s.newChat(); assertTrue(s.shown.value.chat.messages.isEmpty() && s.shown.value.live == null); assertNotNull(s.ongoing.value)
    assertFalse("one reply at a time", s.send("Hello"))
    s.open(first); assertNotNull(s.shown.value.live)
    s.stop(); until("stopped") { s.ongoing.value == null }
    assertNull(s.shown.value.live); assertEquals(listOf(true, false), s.shown.value.chat.messages.map { it.fromUser }); assertEquals("Stopped", s.shown.value.chat.messages.last().problem)

    // A question while the user is elsewhere
    s.newChat(); s.left()
    assertTrue(s.send("Call list_files with path workspace."))
    until("a question or an answer") { s.questions.value.isNotEmpty() || s.ongoing.value == null }
    if (s.questions.value.isNotEmpty()) { assertEquals(1, alerts); assertFalse(s.questions.value[0].request.title.isEmpty()); s.questions.value[0].answer.complete(Answer.No) }
    until("answered") { s.questions.value.forEach { it.answer.complete(Answer.No) }; s.ongoing.value == null }
    assertTrue(s.questions.value.isEmpty()); if (alerts > 0) assertTrue(s.actions.value.isNotEmpty())
    s.entered()

    // Another model, in the same chat
    val asked = System.currentTimeMillis()
    s.open(first); until("opened") { !s.shown.value.loading }; s.useModel(b)
    assertTrue(s.send("Say hello.")); until("answer from the other model") { s.ongoing.value == null }
    assertEquals(ModelState.Ready(b.removeSuffix(".gguf")), s.engine.state.value); assertNull(s.shown.value.chat.messages.last().problem); println("SESSION changed the model and answered in ${System.currentTimeMillis() - asked} ms")

    // Compacted, with everything still on the screen; stopped halfway, nothing changes
    var told: String? = "nothing"; s.compact { told = it }; assertFalse("busy", s.send("Hello")); s.stop(); until("stopped") { s.ongoing.value == null }; assertNull(s.shown.value.chat.summary)
    s.compact { told = it }; until("compacted") { s.ongoing.value == null && told != "nothing" }
    assertNull(told); assertNotNull(s.shown.value.chat.summary); assertEquals(4, s.shown.value.chat.messages.size); assertEquals(s.shown.value.chat, files.load(first))
    assertEquals(first, s.engine.usage.value!!.chat); assertTrue(s.engine.usage.value!!.summary > 0); println("SESSION summary: ${s.shown.value.chat.summary!!.text}")

    // Copy, delete, and a chat that is gone
    s.copy(first); until("copied") { s.shown.value.chat.title.endsWith("(copy)") && !s.shown.value.loading }; assertEquals(4, s.shown.value.chat.messages.size)
    s.delete(first); until("deleted") { s.chats.value.none { it.id == first } }
    s.open(first); until("opened") { !s.shown.value.loading }; assertTrue(s.shown.value.chat.messages.isEmpty())
    var done = false; runBlocking { withContext(Dispatchers.Default) { s.engine.unload() }; done = true }; assertTrue(done)
    scope.cancel()
  }
}
