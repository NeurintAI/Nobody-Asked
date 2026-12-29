package ai.neurint.agent.engine

import android.util.Log
import com.jegly.offlineLLM.smollm.SmolLM
import ai.neurint.agent.data.Chat
import ai.neurint.agent.data.ChatFiles
import ai.neurint.agent.data.Exporter
import ai.neurint.agent.data.Summary
import ai.neurint.agent.data.Kind
import ai.neurint.agent.data.Message
import ai.neurint.agent.data.Models
import ai.neurint.agent.data.SavesMemory
import ai.neurint.agent.data.Seen
import ai.neurint.agent.data.Settings
import ai.neurint.agent.data.State as StepState
import ai.neurint.agent.data.Step
import ai.neurint.agent.tools.Allowance
import ai.neurint.agent.tools.Asker
import ai.neurint.agent.tools.Gate
import ai.neurint.agent.tools.Budget
import ai.neurint.agent.tools.Call
import ai.neurint.agent.tools.Sources
import ai.neurint.agent.tools.Tool
import ai.neurint.agent.tools.failed
import ai.neurint.agent.tools.failure
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

/** What the status dot shows. */
sealed interface ModelState {
  data object None : ModelState
  data class Loading(val name: String, val since: Long) : ModelState
  data class Ready(val name: String) : ModelState
  data class Failed(val name: String, val reason: String) : ModelState
}

/** How full the model's memory is, in tokens. The chat has the rest of [used] after the [instructions] and its [summary]. */
data class Usage(val chat: String, val used: Int, val total: Int, val instructions: Int = 0, val summary: Int = 0) {
  val messages get() = (used - instructions - summary).coerceAtLeast(0)
  /** A summary takes some room itself. */
  val worthCompacting get() = messages > 600
  val part get() = (used.toFloat() / total).coerceIn(0f, 1f)
}

/**
 * Runs one model and one chat at a time. All work happens on background threads, one job after another ([turn]).
 * Knows nothing about screens: replies are written into a [LiveReply].
 */
class Engine(
  private val files: ChatFiles,
  private val stateDir: File,
  private val gate: Gate,
  /** All tools, for the chat with this id. */
  private val toolbox: (Settings, String) -> List<Tool>,
  /** Why models cannot run on this phone at all, or null. */
  private val cannotRun: () -> String? = { null },
  /** The file with which this model sees images, if there is one. */
  private val vision: (File) -> File? = { null },
) {
  private val states = MutableStateFlow<ModelState>(ModelState.None)
  val state: StateFlow<ModelState> = states
  private val reads = MutableStateFlow<Float?>(null)
  /** How far an opened chat has been read, or null. */
  val reading: StateFlow<Float?> = reads

  private val use = MutableStateFlow<Usage?>(null)
  /** For the chat the model works on. */
  val usage: StateFlow<Usage?> = use

  private data class Loaded(val file: File, val temperature: Float, val context: Int, val vision: File?) {
    val key = "$FORMAT|${file.path}|${file.length()}|${file.lastModified()}" + vision?.let { "|${it.name}|${it.length()}" }.orEmpty()
  }

  private val turn = Mutex()
  private var llm: SmolLM? = null
  private var loaded: Loaded? = null
  private var format: ToolFormat? = null
  private var tools: List<Tool> = emptyList()
  private var sees = false

  // The chat that the model has in its memory
  private var chatId: String? = null
  private var known: List<String> = emptyList() // as in Chat.known
  private var earlier: List<String> = emptyList() // as in Seen
  private var system = ""
  private var unsaved = false // it remembers more than is on disk
  private var instructions = 0 // tokens
  private var summarySize = 0 // tokens
  private var newDate: String? = null // to be mentioned with the next question

  val canUseTools get() = format != null

  /** Gets ready for a chat: loads the model if necessary and lets it read what was said. */
  suspend fun open(chat: Chat, file: File, settings: Settings) = withContext(Dispatchers.Default) {
    turn.withLock {
      val model = load(file, settings)
      if (settle(model, chat, settings, whole = settings.compact)) readAhead(model) { reads.value = it }
      count(model)
    }
  }

  /**
   * Replaces the older part of the chat by a summary if there is no room for [question], [more] tokens and a reply; always if [question] is null.
   * Returns the chat with the new summary, or as it was.
   */
  suspend fun compact(chat: Chat, question: Message?, more: Int, live: LiveReply, file: File, settings: Settings): Chat = withContext(Dispatchers.Default) {
    turn.withLock {
      live.now("Loading the model")
      val model = load(file, settings)
      val tell = { p: Float? -> if (p != null) live.now("Reading the chat", p) }
      var now = chat
      try {
        live.now("Reading the chat")
        var whole = settle(model, now, settings, whole = true)
        val total = settings.context
        val instructions = model.countTokens(system)
        val reserve = reply(total) + more + (question?.let { q -> size(model, listOf(q)) + q.pictures.sumOf { it.tokens } } ?: 0)
        var past = earlier
        fun full() = !whole || model.room() < reserve || total - instructions - summarySize - size(model, now.recent) < reserve
        // Several rounds only for a chat that is larger than the memory, such as after a change to a smaller one.
        for (round in 1..MOST_ROUNDS) {
          if (now.recent.isEmpty()) break
          if (whole) readAhead(model, tell)
          if (!(question == null && round == 1) && !full()) break
          if (!whole || model.room() < ROOM_FOR_SUMMARY) { // reads the messages again, without what the tools returned and as many as fit
            val room = minOf(total - instructions - 2 * ROOM_FOR_SUMMARY, space(total, instructions) - summarySize) * 9 / 10
            var left = room
            val part = now.recent.takeWhile { m -> left -= minOf(size(model, listOf(m)), room / 3); left >= 0 }.ifEmpty { now.recent.take(1) }
            settle(model, now.copy(messages = now.messages.take(now.summarized) + part), settings, whole = false, again = true)
            readAhead(model, tell)
            val text = summarize(model, live) ?: break
            now = now.copy(summary = Summary(text, part.last().id))
          } else {
            val text = summarize(model, live) ?: break
            val room = minOf(total / 5, total - instructions - MOST_FOR_SUMMARY - reserve, size(model, now.recent) / 4)
            val kept = Prompts.keep(now.recent, room) { size(model, listOf(it)) }
            now = now.copy(summary = Summary(text, now.recent[now.recent.size - kept - 1].id))
          }
          past = past + Base64.getEncoder().encodeToString(model.exportMessages())
          live.now("Reading the summary")
          whole = settle(model, now, settings, whole = true)
          earlier = past
          if (whole) {
            readAhead(model) { p -> if (p != null) live.now("Reading the summary", p) }
            remember(model)
          }
        }
      } catch (e: Throwable) {
        chatId = null // unsure what the model knows now
        throw e
      } finally {
        count(model)
      }
      now
    }
  }

  /** The model's summary of the chat it has read, or null if it wrote none. */
  private suspend fun summarize(model: SmolLM, live: LiveReply): String? {
    val said = "Summarizing the older part of the chat"
    live.now(said)
    chatId = null // the request is not part of the chat, so it is set up anew afterwards
    model.forbid(format?.open.orEmpty())
    var text = ""
    var tokens = 0
    fun shown() = ToolFormat.clean(format?.visible(text) ?: text).trim()
    model.getResponseAsFlow(Prompts.SUMMARIZE).takeWhile { tokens < MOST_FOR_SUMMARY && ToolFormat.stops.none { it in text } }.collect {
      currentCoroutineContext().ensureActive()
      text += it
      if (tokens++ % 5 == 0) live.now(said, tokens.toFloat() / MOST_FOR_SUMMARY)
    }
    model.forbid("")
    ToolFormat.stops.mapNotNull { s -> text.indexOf(s).takeIf { it >= 0 } }.minOrNull()?.let { text = text.substring(0, it) }
    if (tokens >= MOST_FOR_SUMMARY) text = text.substringBeforeLast('\n')
    return shown().ifEmpty { null }
  }

  private fun size(model: SmolLM, messages: List<Message>) = messages.sumOf { model.countTokens(it.forModel(sees)) + 8 }
  private fun space(total: Int, instructions: Int) = total - instructions - minOf(2048, total / 4)

  /** Tokens to keep free for a reply with a few searches. */
  private fun reply(total: Int) = (total / 4).coerceIn(1500, 6000)

  /** Tells the screen how full the memory is. */
  private fun count(model: SmolLM) {
    val id = chatId
    val total = loaded?.context ?: return
    if (id != null) use.value = Usage(id, (total - model.room()).coerceIn(0, total), total, instructions, summarySize)
  }

  /** Writes the reply to [question], which follows the messages in [chat]. Returns it also when it was stopped or failed. */
  suspend fun reply(chat: Chat, question: Message, live: LiveReply, file: File, settings: Settings): Message = withContext(Dispatchers.Default) {
    val meter = SpeedMeter()
    try {
      turn.withLock {
        live.now("Loading the model")
        val model = load(file, settings)
        live.now("Reading the chat")
        settle(model, chat, settings, whole = false)
        readAhead(model) { p -> if (p != null) live.now("Reading the chat", p) }
        count(model)
        try {
          check(sees || question.pictures.isEmpty()) { "This model cannot see images. Choose another model." }
          show(model, chat.id, listOf(question))
          val text = question.forModel(sees)
          val asked = newDate?.let { "($it)\n\n$text" } ?: text
          newDate = null
          converse(model, asked, live, meter, settings, Place(chat.id, chat.messages + question), said = question.text)
        } catch (e: CancellationException) {
          throw e
        } catch (e: Throwable) {
          chatId = null // unsure what the model knows now
          throw e
        } finally {
          if (chatId != null) { learn(model, question.id, live.message.value.id); count(model) }
        }
      }
      live.finish(stats = meter.average())
    } catch (e: CancellationException) {
      live.finish("Stopped", meter.average().takeIf { it.tokens > 0 })
    } catch (e: Throwable) { // also errors such as a full memory, which would otherwise close the app
      Log.w(TAG, "Reply failed", e)
      val full = e.message == "context size reached"
      live.finish(if (full) "The chat memory is full. " + (if (settings.compact) "Your next message will make room." else "Compact the chat to go on.") else e.message ?: e.toString(), meter.average().takeIf { it.tokens > 0 })
    }
  }

  /** Saves what the model remembers of its chat, about a second. Does nothing while a reply is being written. */
  suspend fun saveMemory() = withContext(Dispatchers.IO) {
    if (turn.tryLock()) try { llm?.let(::saveMemoryOf) } finally { turn.unlock() }
  }

  suspend fun unload() = withContext(Dispatchers.IO + NonCancellable) {
    turn.withLock {
      llm?.let { saveMemoryOf(it); it.close() }
      llm = null; loaded = null; chatId = null; format = null
      states.value = ModelState.None; use.value = null
    }
  }

  private suspend fun load(file: File, settings: Settings): SmolLM {
    val wanted = Loaded(file, settings.temperature, settings.context, vision(file))
    llm?.let { if (loaded == wanted) return it }
    val name = file.nameWithoutExtension
    states.value = ModelState.Loading(name, System.currentTimeMillis())
    // Cannot be stopped halfway. The old model goes first: two do not fit in memory.
    return withContext(Dispatchers.IO + NonCancellable) {
      try {
        llm?.let { saveMemoryOf(it); it.close() }
        llm = null; loaded = null; chatId = null
        check(file.exists()) { "The model file is gone. Choose another model." }
        cannotRun()?.let { error(it) } // before any native code: a missing instruction would end the app
        val model = SmolLM()
        model.load(file.path, SmolLM.InferenceParams(
          temperature = settings.temperature, topP = 0.95f, topK = 64, contextSize = settings.context.toLong(),
          numThreads = Runtime.getRuntime().availableProcessors().coerceAtMost(8),
        ))
        format = ToolFormat.of(model.chatTemplate)
        sees = wanted.vision?.let { model.setVision(it.path, MOST_FOR_IMAGE) } ?: false
        llm = model
        loaded = wanted
        states.value = ModelState.Ready(name)
        model
      } catch (e: Throwable) {
        states.value = ModelState.Failed(name, e.message ?: "The model could not be loaded")
        throw e
      }
    }
  }

  private fun memory(model: SmolLM) = object : SavesMemory {
    override fun save(path: String) = model.saveMemory(path)
    override fun load(path: String, tokens: IntArray) = model.loadMemory(path, tokens)
  }

  private fun saveMemoryOf(model: SmolLM) {
    val id = chatId ?: return
    if (!unsaved) return
    unsaved = false
    files.saveMemory(id, memory(model), loaded!!.key)
  }

  /**
   * Makes the model know exactly this chat. If it is too large, the oldest messages are left out; or, if it must be [whole], nothing is read and this is false.
   * [again]: from the messages alone, although more was kept.
   */
  private suspend fun settle(model: SmolLM, chat: Chat, settings: Settings, whole: Boolean, again: Boolean = false): Boolean {
    val format = format
    val ids = chat.known
    val tools = if (format == null || Models.chatOnly(loaded!!.file.length())) emptyList() else offered(settings, toolbox(settings, chat.id))
    val base = Prompts.system(settings, tools)
    val wanted = if (tools.isEmpty()) base else format!!.systemPrompt(base, tools)
    if (!again && chatId == chat.id && known == ids && Prompts.undated(system) == Prompts.undated(wanted)) {
      if (system != wanted) newDate = Prompts.dateIn(wanted)
      return true
    }
    saveMemoryOf(model)
    chatId = null
    newDate = null
    this.tools = tools
    system = wanted
    model.startOver()
    model.addSystemPrompt(wanted)
    // Long instructions take a while to read, so they are read only once and kept in a file.
    val state = File(stateDir, hash("${loaded!!.key}|$wanted") + ".state")
    model.loadState(state.path)
    var read = false
    while (model.prefill(128) > 0) { read = true; currentCoroutineContext().ensureActive() }
    if (read && !state.exists()) {
      stateDir.mkdirs()
      // They contain the date, so old files pile up.
      if (model.saveState(state.path)) stateDir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(4)?.forEach { it.delete() }
    }
    instructions = model.countTokens(wanted)
    val summary = chat.summary?.takeIf { chat.summarized > 0 }?.let { Prompts.summary(it.text) }
    summarySize = summary?.let { model.countTokens(it) + model.countTokens(Prompts.SUMMARY_READ) + 16 } ?: 0
    earlier = files.loadSeen(chat.id)?.earlier.orEmpty()
    if (ids.isNotEmpty() && (again || !reopen(model, chat, ids, settings.context))) {
      val room = space(settings.context, instructions) - summarySize
      show(model, chat.id, chat.recent)
      if (whole && size(model, chat.recent) > room) {
        use.value = Usage(chat.id, minOf(settings.context, instructions + summarySize + size(model, chat.recent)), settings.context, instructions, summarySize)
        return false
      }
      if (summary != null) { model.addUserMessage(summary); model.addAssistantMessage(Prompts.SUMMARY_READ) }
      Prompts.recall(chat.recent, room, sees, model::countTokens).forEach { if (it.fromUser) model.addUserMessage(it.forModel(sees)) else model.addAssistantMessage(it.text) }
    }
    known = ids
    chatId = chat.id
    unsaved = false
    return true
  }

  /** Gives the model the images in these messages. */
  private fun show(model: SmolLM, chat: String, messages: List<Message>) {
    if (sees) for (p in messages.flatMap { it.pictures }) files.picture(chat, p.id)?.let { model.addPicture(p.number, it, p.tokens) }
  }

  /** Takes up a chat from disk, with all that its searches found. False if that was with another model or other instructions. */
  private fun reopen(model: SmolLM, chat: Chat, ids: List<String>, context: Int): Boolean {
    val seen = files.loadSeen(chat.id) ?: return false
    if (seen.model != loaded!!.key || seen.messageIds != ids || Prompts.undated(seen.system) != Prompts.undated(system)) return false
    show(model, chat.id, chat.recent)
    // It may have been written with a larger memory.
    if (Exporter.messages(seen.bytes()).sumOf { (_, text) -> model.countTokens(text) + 8 } >= context - 64) return false
    if (!model.importMessages(seen.bytes())) return false
    if (seen.system != system) newDate = Prompts.dateIn(system)
    files.loadMemory(chat.id, memory(model), loaded!!.key)
    return true
  }

  private suspend fun readAhead(model: SmolLM, tell: (Float?) -> Unit) {
    var total = 0
    try {
      while (true) {
        val left = model.prefill(128)
        if (left <= 0) break
        if (total == 0) total = left + 128
        tell((total - left).toFloat() / total)
        currentCoroutineContext().ensureActive()
      }
    } finally {
      tell(null)
    }
  }

  private fun learn(model: SmolLM, question: String, reply: String) {
    known = known + question + reply
    remember(model)
  }

  private fun remember(model: SmolLM) {
    unsaved = true
    try {
      files.saveSeen(chatId!!, Seen(loaded!!.key, system, known, Base64.getEncoder().encodeToString(model.exportMessages()), earlier))
    } catch (e: IllegalStateException) { Log.w(TAG, "Not saved") }
  }

  /** The chat a call comes from, and what has been read in it: text from the web, or the user's own files. */
  private class Place(val chat: String, messages: List<Message>) {
    private val steps = messages.flatMap { it.steps }.let { s -> s + s.flatMap { it.steps } }
    val looks = messages.last().pictures.isNotEmpty()
    @Volatile var web = steps.any { (it.kind == Kind.SEARCH || it.kind == Kind.PAGE) && it.state == StepState.DONE }
    @Volatile var personal = steps.any { it.personal } || messages.any { it.files.isNotEmpty() || it.pictures.isNotEmpty() }
  }

  /** An agent at work; [others] counts all that are, as they share the free memory. */
  private class Helper(val step: Int, val task: String, val chat: SmolLM.Agent, val searches: Int?, val others: AtomicInteger)

  /** One reply, including its tool calls. Returns the text after the last call. The text of a [helper] is not shown. */
  private suspend fun converse(
    model: SmolLM, query: String, live: LiveReply, meter: SpeedMeter, settings: Settings, place: Place,
    allowance: Allowance? = settings.searches?.let { Allowance(it) }, helper: Helper? = null, sources: Sources = Sources(),
    /** The request without added files. */
    said: String = query,
  ): String {
    val format = format
    sources.given(query)
    var helped = false
    var agentsUsed = 0
    var message = query
    val budget = Budget(said, if (helper == null) settings.searches else helper.searches, allowance)
    fun forbid(text: String) = if (helper == null) model.forbid(text) else helper.chat.forbid(text)
    fun room() = if (helper == null) model.room() else (model.room() - 1500) / maxOf(1, helper.others.get()) // leaves some for the main answer
    fun now(text: String, progress: Float? = null) = if (helper == null) live.now(text, progress) else live.change(helper.step) { it.copy(now = text, progress = progress) }
    forbid("")

    // One round per reply; a reply that calls tools is followed by another with their results.
    for (round in 1..budget.rounds) {
      currentCoroutineContext().ensureActive()
      var reply = ""
      var stopped = false
      meter.pause()
      val what = if (round > 1) "Reading what it found" else if (helper != null) "Reading the task" else if (place.looks) "Looking at the image" else "Reading your message"
      now(what)
      if (helper == null) live.newText()
      var told = ""
      var pieces = 0
      fun text() = ToolFormat.clean(format?.visible(reply) ?: reply).let { if (helped) sources.unlink(it) else it }
      val onRead = { p: Float -> now(what, p) }
      (if (helper == null) model.getResponseAsFlow(message, onRead) else helper.chat.getResponseAsFlow(message, onRead))
        .takeWhile { !stopped }
        .collect { piece ->
          currentCoroutineContext().ensureActive()
          meter.token()
          reply += piece
          if (pieces % 10 == 0) count(model)
          if (pieces++ % 5 == 0) meter.current().let { s -> if (helper == null) live.stats(s) else live.change(helper.step) { it.copy(stats = s) } }
          val doing = when {
            format != null && format.open in reply -> "Deciding what to do next"
            reply.lastIndexOf("<think>") > reply.lastIndexOf("</think>") || reply.lastIndexOf("<|channel>") > reply.lastIndexOf("<channel|>") -> "Thinking"
            else -> "Writing"
          }
          if (doing != told) { told = doing; now(doing) }
          ToolFormat.stops.mapNotNull { s -> reply.indexOf(s).takeIf { it >= 0 } }.minOrNull()?.let { reply = reply.substring(0, it); stopped = true }
          if (helper == null) live.text(text())
        }
      if (helper == null) live.text(text())
      val calls = format?.parse(reply).orEmpty().takeIf { tools.isNotEmpty() }.orEmpty()
      if (calls.isEmpty()) return text()
      check(round < budget.rounds) { "Stopped after ${budget.rounds} rounds of tool calls" }

      // In-depth requests with several parts: an agent for each search.
      val searches = calls.count { it.name == "web_search" }
      val agentsLeft = if (helper == null) settings.agents - agentsUsed else 0
      val split = helper == null && budget.deep && searches in 2..minOf(agentsLeft, allowance?.searches ?: agentsLeft) && calls.size == searches
      budget.expect(searches)
      val refused = calls.map { if (split) null else budget.refuse(it) }
      val jobs = calls.indices.filter { split || (refused[it] == null && calls[it].name == AgentTool.name) }.take(agentsLeft)
      val results = arrayOfNulls<JsonObject>(calls.size)
      calls.forEachIndexed { i, call ->
        if (i in jobs) return@forEachIndexed
        currentCoroutineContext().ensureActive()
        val tool = tools.firstOrNull { it.name == call.name }
        results[i] = refused[i] ?: when {
          tool == null -> failure("There is no function called ${call.name}.")
          tool === AgentTool -> budget.refusal(if (helper != null) "You cannot start agents. Do it yourself." else "No more agents for this question. Answer now with what you have.")
          else -> use(tool, call, live, helper, place) { now(it) }.also { sources.add(call, it) }
        }
      }
      if (jobs.isNotEmpty()) {
        helped = true
        val work = jobs.map { i -> if (split) AgentTool.fromSearch(calls[i]["query"], said) to calls[i]["query"] else calls[i]["task"].let { it to it } }
        val steps = work.map { (_, label) -> live.add(Step(0, Kind.AGENT, label, StepState.WAITING)) }
        val fit = (model.room() / ROOM_FOR_AGENT).coerceAtLeast(1)
        val atOnce = Semaphore(minOf(settings.atOnce ?: SmolLM.MAX_AGENTS, fit, SmolLM.MAX_AGENTS))
        val busy = AtomicInteger()
        val share = allowance?.share(jobs.size)
        now(if (jobs.size == 1) "An agent is working" else "${jobs.size} agents are working")
        agentsUsed += jobs.size
        coroutineScope {
          work.mapIndexed { k, (task, _) -> async(start = CoroutineStart.UNDISPATCHED) { atOnce.withPermit { runAgent(model, steps[k], task, live, settings, place, allowance, share, busy) } } }
            .forEachIndexed { k, job -> job.await().let { (result, own) -> results[jobs[k]] = result; sources.add(own) } }
        }
      }
      val given = results.map { it!! }
      val note = if (room() - model.countTokens(format!!.results(calls, given, "")) < ROOM_FOR_MORE) budget.full() else budget.hint()
      message = format.results(calls, given, note)
      forbid(if (budget.spent) format.open else "")
    }
    error("not reached")
  }

  private suspend fun use(tool: Tool, call: Call, live: LiveReply, helper: Helper?, place: Place, now: (String) -> Unit): JsonObject {
    val step = live.add(Step(0, tool.kind, tool.title(call), StepState.WAITING), helper?.step)
    val outcome = gate.use(tool, call, Asker(place.chat, helper?.task.orEmpty(), place.web, place.personal),
      onAsk = { now("Waiting for your OK"); live.change(step) { it.copy(detail = "Waiting for your OK") } },
      onStart = { by, sent ->
        now(when (tool.kind) { Kind.SEARCH -> "Searching the web"; Kind.PAGE -> "Opening a page"; Kind.FILE -> "Working with files"; else -> "Using the phone" })
        live.change(step) { it.copy(state = StepState.WORKING, since = System.currentTimeMillis(), detail = "", by = by, sent = sent) }
      })
    val result = outcome.result
    if (!result.failed) when (tool.kind) { Kind.SEARCH, Kind.PAGE -> place.web = true; Kind.FILE -> if (outcome.personal) place.personal = true; else -> {} }
    live.change(step) {
      it.finished(result.failed).copy(by = outcome.by, personal = outcome.personal, seconds = if (outcome.ran) it.finished(false).seconds else 0,
        detail = if (result.failed) readable(result) else tool.outcome(result), result = readable(result).take(MAX_SHOWN))
    }
    return result
  }

  /** The agent starts from the same instructions, which are already read, and leaves nothing behind but its result. */
  private suspend fun runAgent(
    model: SmolLM, step: Int, task: String, live: LiveReply, settings: Settings, place: Place, allowance: Allowance?, share: Int?, busy: AtomicInteger,
  ): Pair<JsonObject, Sources> {
    val own = Sources()
    val chat = if (task.isBlank()) null else model.openAgent()
    if (chat == null) {
      live.change(step) { it.finished(true).copy(detail = "Could not start") }
      return failure(if (task.isBlank()) "The task is empty." else "Agents are not available with this model. Do it yourself.") to own
    }
    val speed = SpeedMeter()
    busy.incrementAndGet()
    try {
      live.change(step) { it.copy(state = StepState.WORKING, since = System.currentTimeMillis(), now = "Reading the task") }
      val result = try {
        own.report(converse(model, AgentTool.prompt(task, web = tools.any { it.kind == Kind.SEARCH }), live, speed, settings, place, allowance, Helper(step, task, chat, share, busy), own))
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        failure(e.message ?: "The agent failed.")
      }
      live.change(step) { it.finished(result.failed).copy(stats = speed.average(), detail = if (result.failed) readable(result) else "", result = readable(result).take(MAX_SHOWN)) }
      return result to own
    } finally {
      busy.decrementAndGet()
      chat.close()
    }
  }

  companion object {
    private const val TAG = "Engine"
    private const val MOST_FOR_SUMMARY = 800 // tokens
    private const val ROOM_FOR_SUMMARY = 1000 // tokens: with the request for it
    private const val MOST_ROUNDS = 12
    private const val ROOM_FOR_MORE = 2500  // tokens: one more result and the answer
    private const val ROOM_FOR_AGENT = 3000 // tokens: a search or two and its result
    private const val MAX_SHOWN = 8000
    /** Tokens. Images are made smaller before, see [ai.neurint.agent.data.Pictures]. */
    const val MOST_FOR_IMAGE = 1120
    private const val FORMAT = 1 // change when llama.cpp or the chat format changes, so that everything is read again

    private fun hash(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }.take(32)
  }
}
