package ai.neurint.agent

import androidx.compose.runtime.Immutable
import ai.neurint.agent.data.Content
import ai.neurint.agent.data.Pictures
import ai.neurint.agent.data.Action
import ai.neurint.agent.data.Attachment
import ai.neurint.agent.data.Part
import ai.neurint.agent.data.Passages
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
import ai.neurint.agent.tools.FileTools
import ai.neurint.agent.tools.Workspace
import ai.neurint.agent.tools.Gate
import ai.neurint.agent.tools.Request
import ai.neurint.agent.tools.Tool
import android.util.Log
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.CancellationException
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
  val engine = Engine(files, stateDir, gate, toolbox, cannotRun, models::vision)

  private val screen = MutableStateFlow(Shown(Chat()))
  val shown: StateFlow<Shown> = screen
  private val writing = MutableStateFlow<Ongoing?>(null)
  val ongoing: StateFlow<Ongoing?> = writing
  private val list = MutableStateFlow<List<ChatInfo>>(emptyList())
  val chats: StateFlow<List<ChatInfo>> = list

  private val adding = MutableStateFlow<List<Attachment>>(emptyList())
  /** Files for the next message. */
  val attachments: StateFlow<List<Attachment>> = adding
  private val shared = MutableStateFlow("")
  /** Text from another app, for the message box. */
  val draft: StateFlow<String> = shared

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

  /** [read] gets the text or the images out of the file. */
  fun attach(name: String, read: () -> Content) {
    val a = Attachment(name)
    adding.update { it + a }
    scope.launch {
      val done = withContext(Dispatchers.IO) { runCatching(read) }.fold({ a.copy(text = it.text, shots = it.shots) }, { a.copy(problem = (it as? IllegalStateException ?: it as? IllegalArgumentException)?.message ?: "This file cannot be read") })
      adding.update { l -> l.map { if (it.id == a.id) done else it } }
    }
  }
  /** An image of a chat. */
  suspend fun picture(chat: String, id: String): ByteArray? = withContext(Dispatchers.IO) { files.picture(chat, id) }
  /** The chosen model, once the files have been looked up. */
  private fun chosen() = models.installed.value?.firstOrNull { it.file == settings.current.value.model }
  fun detach(id: String) = adding.update { l -> l.filter { it.id != id } }

  /** Something from another app gets a chat of its own. */
  fun share(text: String) { newChat(); adding.value = emptyList(); shared.value = text }
  fun draftTaken() { shared.value = "" }

  fun send(text: String): Boolean {
    val file = model()
    val before = screen.value.chat
    val added = adding.value
    if (text.isBlank() && added.none { it.text != null } || added.any { it.loading } || writing.value != null || screen.value.loading || file == null) return false
    val shots = added.flatMap { it.shots }
    if (shots.isNotEmpty() && chosen()?.seesImages != true) return false // the page says why
    val whole = added.filter { it.text != null && it.shots.isEmpty() }
    adding.value = emptyList()
    var question = Message.user(text.trim(), shots.map { Part.Picture(it.name) } + whole.map { Part.File(it.name, "", it.text!!.length) })
    var chat = before.copy(title = before.title.ifEmpty { title(text.ifBlank { shots.firstOrNull()?.name ?: whole.first().name }) }, updated = System.currentTimeMillis(), messages = before.messages + question)
    val now = Ongoing(chat, LiveReply())
    writing.value = now
    screen.value = Shown(chat, now.live)
    onReply(true)
    val ready = prepare
    var failedToAdd: String? = null
    reply = scope.launch(start = CoroutineStart.UNDISPATCHED) {
      if (shots.isNotEmpty()) {
        val pictures = withContext(NonCancellable + Dispatchers.Default) {
          runCatching {
            val s = settings.current.value
            shots.zip(Pictures.share(shots, s.detail, s.context)).map { (shot, tokens) -> Pictures.fit(shot, tokens).let { (p, jpeg) -> files.savePicture(chat.id, p.id, jpeg); p } }
          }
        }
        question = question.copy(parts = pictures.getOrDefault(emptyList()) + question.parts.filter { it !is Part.Picture })
        chat = chat.copy(messages = before.messages + question)
        writing.value = Ongoing(chat, now.live)
        screen.update { if (it.chat.id == chat.id) Shown(chat, now.live) else it }
        pictures.exceptionOrNull()?.let { e -> failedToAdd = e.message ?: "The images could not be saved" }
      }
      val workspace = Workspace(files.workspace(chat.id))
      fun asks(files: List<Part.File>) {
        question = question.copy(parts = question.parts.filter { it is Part.Picture } + files + question.parts.filter { it is Part.Text })
        chat = chat.copy(messages = before.messages + question)
        writing.value = Ongoing(chat, now.live)
        screen.update { if (it.chat.id == chat.id) Shown(chat, now.live) else it }
      }
      if (whole.isNotEmpty()) asks(withContext(NonCancellable + Dispatchers.Default) { // not lost if it is stopped now
        fit(whole.map { it.name to it.text!! }, settings.current.value.context, before.messages.flatMap { it.files }.map { it.name }, text)
          .onEachIndexed { i, f -> if (f.note.isNotEmpty()) workspace.write(listOf(f.name), whole[i].text!!) }
      })
      val saver = launch { while (true) { save(chat.copy(messages = chat.messages + now.live.message.value)); delay(20_000) } } // in case Android closes the app
      var done: Message? = null
      try {
        ready?.join()
        val s = settings.current.value
        if (failedToAdd == null) {
          val filed = before.messages.any { it.files.isNotEmpty() }
          if (s.compact && before.messages.isNotEmpty()) try {
            chat = chat.copy(summary = engine.compact(before, question, if (filed && whole.isEmpty()) MOST / 6 else 0, now.live, file, s).summary)
          } catch (e: CancellationException) { throw e } catch (e: Throwable) { Log.w("Session", "Not summarized", e) } // the reply goes on, or says what is wrong
          val old = if (filed && whole.isEmpty()) withContext(Dispatchers.Default) { fromFiles(chat, before.messages.size, workspace, text) } else emptyList()
          if (old.isNotEmpty()) asks(old) else screen.update { if (it.chat.id == chat.id) Shown(chat, now.live) else it }
        }
        done = if (failedToAdd != null) now.live.finish(failedToAdd) else engine.reply(before.copy(summary = chat.summary), question, now.live, file, s)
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

  /** What the model needs for this question from files it no longer has word for word: long ones, and those in summarized messages. */
  private fun fromFiles(chat: Chat, before: Int, workspace: Workspace, text: String): List<Part.File> {
    val gone = chat.messages.take(chat.summarized).flatMap { it.files }.filter { it.note.isEmpty() }
    for (f in gone) runCatching { if (workspace.open(listOf(f.name))?.use { true } != true) workspace.write(listOf(f.name), f.text) }
    val names = (chat.messages.take(before).flatMap { it.files }.filter { it.note.isNotEmpty() } + gone).map { it.name }.distinct()
    return names.mapNotNull { n -> runCatching { workspace.open(listOf(n))?.use { it.readBytes().decodeToString() } }.getOrNull()?.let { passages(n, it, text, 5000 / names.size, false) } }
  }

  /** Summarizes the older part of the chat on the screen now. [tell] gets null, or what went wrong. */
  fun compact(tell: (String?) -> Unit) {
    val chat = screen.value.chat
    val file = model() ?: return
    if (writing.value != null || screen.value.loading || chat.recent.isEmpty()) return
    val live = LiveReply()
    writing.value = Ongoing(chat, live)
    screen.value = Shown(chat, live)
    onReply(true)
    val ready = prepare
    reply = scope.launch(start = CoroutineStart.UNDISPATCHED) {
      var done = chat
      var problem: String? = null
      try {
        ready?.join()
        done = engine.compact(chat, null, 0, live, file, settings.current.value)
        if (done === chat) problem = "The model wrote no summary. Nothing was changed."
      } catch (e: CancellationException) { throw e } catch (e: Throwable) {
        Log.w("Session", "Not summarized", e)
        problem = "The chat could not be compacted: ${e.message ?: e}"
      } finally {
        withContext(NonCancellable) {
          if (done !== chat) save(done)
          screen.update { if (it.chat.id == done.id) Shown(done) else it }
          writing.value = null
          onReply(false)
          if (!onScreen) left() else if (done === chat || screen.value.chat.id != done.id) prepare()
        }
      }
      tell(problem)
    }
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
    /** Long files go into the chat's workspace. The message gets the beginning and what matches the question; the model can read on. */
    fun fit(files: List<Pair<String, String>>, context: Int, taken: List<String>, question: String): List<Part.File> {
      var room = context * 3 * 2 / 5 // characters: 40% of the memory
      val names = taken.toMutableSet()
      return files.mapIndexed { i, (given, text) ->
        val clean = given.replace(Regex("[/\\\\\\p{Cntrl}]"), "_").trim('.', ' ').ifEmpty { "file" }
        val name = generateSequence(1) { it + 1 }.map { if (it == 1) clean else "$it $clean" }.first { names.add(it) }
        val share = room / (files.size - i)
        val part = if (text.length <= share) Part.File(name, text, text.length) else passages(name, text, question, minOf(share, MOST), true)!!
        room -= part.text.length
        part
      }
    }

    /** What a later question needs from a long file of the chat. */
    fun passages(name: String, text: String, question: String, max: Int, start: Boolean): Part.File? {
      val found = Passages.find(text, question, max, start).ifEmpty { return null }
      return Part.File(name, found, text.length, "Above ${if (start) "are the beginning and " else "are "}the passages of this long file that match the question. Answer from them. Only if the answer is not in them, call search_files with the path ${FileTools.WORKSPACE} and other words; the whole file is ${FileTools.WORKSPACE}/$name.")
    }
    private const val MOST = 10_000

    fun title(text: String) = text.trim().lineSequence().first().let { if (it.length <= 60) it else it.take(60).substringBeforeLast(' ') + "…" }
  }
}
