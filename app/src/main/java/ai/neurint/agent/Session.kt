package ai.neurint.agent

import androidx.compose.runtime.Immutable
import ai.neurint.agent.data.Action
import ai.neurint.agent.data.Chat
import ai.neurint.agent.data.ChatFiles
import ai.neurint.agent.data.ChatInfo
import ai.neurint.agent.data.Export
import ai.neurint.agent.data.Exporter
import ai.neurint.agent.data.Message
import ai.neurint.agent.data.Models
import ai.neurint.agent.data.Settings
import ai.neurint.agent.data.SettingsStore
import ai.neurint.agent.engine.Engine
import ai.neurint.agent.engine.LiveReply
import ai.neurint.agent.tools.Answer
import ai.neurint.agent.tools.Gate
import ai.neurint.agent.tools.Request
import ai.neurint.agent.tools.Tool
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The chat on the screen. [live] is its reply while that is being written. */
@Immutable data class Shown(val chat: Chat, val live: LiveReply? = null, val loading: Boolean = false)

/** The reply being written, in whichever chat. */
class Ongoing(val chat: Chat, val live: LiveReply)

class Question(val request: Request, val chat: String) { val answer = CompletableDeferred<Answer>() }

/** Everything that goes on whether or not a screen is open. Functions are called on the main thread and return at once. */
class Session(
  private val scope: CoroutineScope, // main thread
  val settings: SettingsStore,
  val models: Models,
  private val files: ChatFiles,
  toolbox: (Settings, String) -> List<Tool>,
  stateDir: File,
  private val onReply: (Boolean) -> Unit = {},
  private val warm: (Chat) -> Unit = {},
  /** The user has to answer, but is somewhere else. */
  private val onQuestion: () -> Unit = {},
  cannotRun: () -> String? = { null },
) {
  private val asked = MutableStateFlow<List<Question>>(emptyList())
  /** What the user has to allow first. Several agents can ask at the same time. */
  val questions: StateFlow<List<Question>> = asked
  private val log = MutableStateFlow<List<Action>>(emptyList())
  /** Everything the model did or tried to do, newest first. */
  val actions: StateFlow<List<Action>> = log
  private val gate = Gate({ settings.current.value }, { files.log(it); log.value = files.actions() }, ::ask, { rule -> settings.change { it.copy(rules = it.rules - rule + rule) } })
  val engine = Engine(files, stateDir, gate, toolbox, cannotRun)

  private val screen = MutableStateFlow(Shown(Chat()))
  val shown: StateFlow<Shown> = screen
  private val writing = MutableStateFlow<Ongoing?>(null)
  val ongoing: StateFlow<Ongoing?> = writing
  private val list = MutableStateFlow<List<ChatInfo>>(emptyList())
  val chats: StateFlow<List<ChatInfo>> = list

  private var prepare: Job? = null
  private var reply: Job? = null
  private var opening: Job? = null
  var onScreen = false
    private set

  fun start(lastChat: String? = null) {
    models.start()
    scope.launch { withContext(Dispatchers.IO) { list.value = files.list(); log.value = files.actions() } }
    if (lastChat != null) open(lastChat)
    scope.launch { models.installed.collect { installed -> if (installed != null) { pickModel(); prepare() } } }
  }

  /** The chosen model, or the newest one if that is gone. */
  private fun pickModel() {
    val installed = models.installed.value ?: return
    if (installed.none { it.file == settings.current.value.model }) settings.change { it.copy(model = installed.firstOrNull()?.file) }
  }

  private fun model() = settings.current.value.model?.let(models::path)

  /** Loads the model and reads the chat on the screen ahead of time. */
  fun prepare() {
    val shown = screen.value
    if (writing.value != null || shown.loading) return // done when the reply is finished or the chat is there
    prepare?.cancel()
    val file = model() ?: return
    prepare = scope.launch { try { engine.open(shown.chat, file, settings.current.value) } catch (e: IllegalStateException) { /* shown by the engine's state */ } }
  }

  fun useModel(file: String) {
    if (settings.current.value.model == file) return
    settings.change { it.copy(model = file) }
    prepare()
  }

  fun newChat() {
    opening?.cancel()
    if (screen.value.chat.messages.isEmpty() && !screen.value.loading) return
    screen.value = Shown(Chat())
    prepare()
  }

  fun open(id: String) {
    if (screen.value.chat.id == id) return
    opening?.cancel()
    writing.value?.takeIf { it.chat.id == id }?.let { screen.value = Shown(it.chat, it.live); return }
    screen.value = Shown(Chat(id, list.value.firstOrNull { it.id == id }?.title.orEmpty()), loading = true)
    opening = scope.launch {
      val chat = withContext(Dispatchers.IO) { files.load(id)?.also(warm) }
      screen.value = Shown(chat ?: Chat()) // never an empty page: a chat that is gone becomes a new one
      prepare()
    }
  }

  fun send(text: String): Boolean {
    val file = model()
    val before = screen.value.chat
    if (text.isBlank() || writing.value != null || screen.value.loading || file == null) return false
    val question = Message.user(text.trim())
    val chat = before.copy(title = before.title.ifEmpty { title(text) }, updated = System.currentTimeMillis(), messages = before.messages + question)
    val now = Ongoing(chat, LiveReply())
    writing.value = now
    screen.value = Shown(chat, now.live)
    onReply(true)
    val ready = prepare
    reply = scope.launch(start = CoroutineStart.UNDISPATCHED) {
      val saver = launch { while (true) { save(chat.copy(messages = chat.messages + now.live.message.value)); delay(20_000) } } // in case Android closes the app
      var done: Message? = null
      try {
        ready?.join()
        done = engine.reply(before, question, now.live, file, settings.current.value)
      } finally {
        withContext(NonCancellable) {
          saver.cancel(); saver.join()
          val whole = chat.copy(updated = System.currentTimeMillis(), messages = chat.messages + (done ?: now.live.finish("Stopped")))
          save(whole)
          screen.update { if (it.chat.id == whole.id) Shown(whole) else it }
          writing.value = null
          onReply(false)
          if (!onScreen) left() else if (screen.value.chat.id != whole.id) prepare()
        }
      }
    }
    return true
  }

  fun stop() { reply?.cancel() }

  private suspend fun save(chat: Chat) { list.value = withContext(Dispatchers.IO) { files.save(chat); files.list() } }

  fun copy(id: String) {
    scope.launch {
      if (writing.value?.chat?.id == id) return@launch
      engine.saveMemory()
      val copy = withContext(Dispatchers.IO) { files.copy(id).also { list.value = files.list() } }
      if (copy != null) open(copy.id)
    }
  }

  /** [open] gives the file the user chose. [tell] gets null, or what went wrong. */
  fun export(id: String, what: Export, yaml: Boolean, open: () -> OutputStream?, tell: (String?) -> Unit) {
    scope.launch {
      if (what == Export.WHOLE) engine.saveMemory()
      tell(withContext(Dispatchers.IO) { runCatching { (open() ?: error("The file cannot be written")).use { Exporter(files).write(id, what, yaml, it) } }.exceptionOrNull()?.let { it.message ?: "It could not be saved" } })
    }
  }

  fun import(open: () -> InputStream?, tell: (String?) -> Unit) {
    scope.launch {
      val chat = withContext(Dispatchers.IO) { runCatching { Exporter(files).read(open() ?: error("The file cannot be read")).also { list.value = files.list() } } }
      chat.getOrNull()?.let { open(it.id) }
      tell(chat.exceptionOrNull()?.let { "This is not a saved chat, or it is damaged." })
    }
  }

  fun delete(id: String) {
    scope.launch {
      if (writing.value?.chat?.id == id) { stop(); reply?.join() }
      list.value = withContext(Dispatchers.IO) { files.delete(id); files.list() }
      settings.change { s -> s.copy(rules = s.rules.filter { it.chat != id }) }
      if (screen.value.chat.id == id) newChat()
    }
  }

  private suspend fun ask(request: Request): Answer {
    val q = Question(request, writing.value?.chat?.id.orEmpty())
    asked.update { it + q }
    if (!onScreen) onQuestion()
    try { return q.answer.await() } finally { asked.update { it - q } }
  }

  fun clearLog() { scope.launch { withContext(Dispatchers.IO) { files.clearLog() }; log.value = emptyList() } }

  fun entered() {
    val back = !onScreen
    onScreen = true
    if (back) prepare()
  }

  /** Android may end an app that is not on the screen at any time, so nothing may exist only in memory. */
  fun left() {
    onScreen = false
    if (writing.value != null) return
    scope.launch { if (settings.current.value.keepModel) engine.saveMemory() else { prepare?.cancel(); engine.unload() } }
  }

  companion object {
    fun title(text: String) = text.trim().lineSequence().first().let { if (it.length <= 60) it else it.take(60).substringBeforeLast(' ') + "…" }
  }
}
