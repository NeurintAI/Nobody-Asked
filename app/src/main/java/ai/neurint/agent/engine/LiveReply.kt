package ai.neurint.agent.engine

import ai.neurint.agent.data.ChatFiles
import ai.neurint.agent.data.Message
import ai.neurint.agent.data.Part
import ai.neurint.agent.data.State
import ai.neurint.agent.data.Stats
import ai.neurint.agent.data.Step
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/** A reply while it is being written. The engine changes it from several threads; the screen takes the latest version when it is ready to draw. */
class LiveReply {
  private val state = MutableStateFlow(Message(fromUser = false, parts = emptyList(), writing = true, now = "Starting"))
  val message: StateFlow<Message> = state
  private val ids = AtomicInteger()
  private val started = System.currentTimeMillis()

  private fun MutableList<Part>.trimEmpty() { if ((lastOrNull() as? Part.Text)?.text?.isBlank() == true) removeAt(lastIndex) }

  /** Begins a new paragraph of the reply. */
  fun newText() = state.update { it.copy(parts = it.parts + Part.Text("")) }

  /** The text of the current round so far. */
  fun text(text: String) = state.update {
    val last = it.parts.lastOrNull()
    if (last is Part.Text) if (last.text == text) it else it.copy(parts = it.parts.dropLast(1) + Part.Text(text)) else it.copy(parts = it.parts + Part.Text(text))
  }

  fun now(text: String, progress: Float? = null) = state.update { it.copy(now = text, progress = progress) }
  fun stats(stats: Stats) = state.update { it.copy(stats = stats) }

  fun add(step: Step, agent: Int? = null): Int {
    val id = ids.incrementAndGet()
    val new = step.copy(id = id, since = System.currentTimeMillis())
    if (agent != null) change(agent) { it.copy(steps = it.steps + new) }
    else state.update { message ->
      val parts = message.parts.toMutableList().apply { trimEmpty() }
      val last = parts.lastOrNull()
      if (last is Part.Work) parts[parts.lastIndex] = Part.Work(last.steps + new) else parts += Part.Work(listOf(new))
      message.copy(parts = parts)
    }
    return id
  }

  fun change(id: Int, edit: (Step) -> Step) = state.update { m -> m.copy(parts = m.parts.map { if (it is Part.Work) it.change(id, edit) else it }) }

  private fun Part.Work.change(id: Int, edit: (Step) -> Step): Part.Work {
    var hit = false
    fun List<Step>.go(): List<Step> = map { s ->
      if (hit) s else if (s.id == id) { hit = true; edit(s) } else if (s.steps.isEmpty()) s else s.steps.go().let { if (hit) s.copy(steps = it) else s }
    }
    val changed = steps.go()
    return if (hit) Part.Work(changed) else this
  }

  /** The finished message. */
  fun finish(problem: String? = null, stats: Stats? = null): Message {
    state.update { m ->
      val parts = m.parts.toMutableList().apply { trimEmpty() }.map { if (it is Part.Work) it.copy(steps = it.steps.map(ChatFiles::stopped)) else it }
      m.copy(
        parts = parts, writing = false, now = "", progress = null, stats = stats ?: m.stats,
        problem = problem ?: "The model gave no answer.".takeIf { parts.none { it is Part.Text } },
        seconds = ((System.currentTimeMillis() - started) / 1000).toInt(),
      )
    }
    return state.value
  }
}

fun Step.finished(failed: Boolean) = copy(state = if (failed) State.FAILED else State.DONE, seconds = ((System.currentTimeMillis() - since) / 1000).toInt(), now = "", progress = null)

/** Measures the time between tokens. */
class SpeedMeter(private val nanos: () -> Long = System::nanoTime) {
  private val recent = ArrayDeque<Long>()
  private var last: Long? = null
  private var tokens = 0
  private var gaps = 0
  private var busy = 0L

  /** The next token follows a pause for reading, which does not count as writing. */
  fun pause() { last = null }

  fun token() {
    val now = nanos()
    last?.let {
      busy += now - it; gaps++
      recent.addLast(now - it)
      if (recent.size > 12) recent.removeFirst()
    }
    last = now
    tokens++
  }

  /** Speed over the last few tokens. */
  fun current() = Stats(tokens, speed(recent.size, recent.sum()))

  /** Speed over the whole reply. */
  fun average() = Stats(tokens, speed(gaps, busy))

  private fun speed(count: Int, time: Long) = if (time <= 0) 0f else count * 1e9f / time
}
