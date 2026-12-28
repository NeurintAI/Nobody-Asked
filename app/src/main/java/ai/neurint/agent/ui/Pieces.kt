package ai.neurint.agent.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import ai.neurint.agent.data.Kind
import ai.neurint.agent.data.Part
import ai.neurint.agent.data.State
import ai.neurint.agent.data.Step
import ai.neurint.agent.data.duration
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.delay

/** Eight dots, one lit after the other. Redraws 8 times a second instead of 120: the processor is busy with the model. */
@Composable
fun Spinner(size: Dp = 14.dp, color: Color = MaterialTheme.colorScheme.primary) {
  val turn = remember { mutableIntStateOf(0) }
  LaunchedEffect(Unit) { while (true) { delay(125); turn.intValue = (turn.intValue + 1) % 8 } }
  Canvas(Modifier.size(size)) { // read here, so that only the drawing is repeated
    val r = this.size.minDimension / 2
    for (i in 0 until 8) {
      val angle = i * PI / 4
      drawCircle(color.copy(alpha = 1f - (turn.intValue - i + 8) % 8 * 0.11f), r * 0.2f, center + Offset((r * 0.78f * cos(angle)).toFloat(), (r * 0.78f * sin(angle)).toFloat()))
    }
  }
}

@Composable
fun Quiet(text: String, modifier: Modifier = Modifier, lines: Int = 1) =
  Text(text, modifier, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = lines, overflow = TextOverflow.Ellipsis)

/** Seconds since a moment, counting up. */
@Composable
fun secondsSince(since: Long): Int {
  var now by remember(since) { mutableLongStateOf(System.currentTimeMillis()) }
  LaunchedEffect(since) { while (true) { delay(1000); now = System.currentTimeMillis() } }
  return ((now - since) / 1000).toInt().coerceAtLeast(0)
}

@Composable
fun Bar(progress: Float) = LinearProgressIndicator({ progress }, Modifier.fillMaxWidth().height(3.dp), drawStopIndicator = {})

@Composable
private fun StateMark(state: State) = Box(Modifier.size(16.dp), contentAlignment = Alignment.Center) {
  when (state) {
    State.WORKING -> Spinner()
    State.DONE -> Icon(Icons.Rounded.Check, "Done", Modifier.size(15.dp), tint = Done)
    State.FAILED -> Icon(Icons.Rounded.Close, "Failed", Modifier.size(15.dp), tint = MaterialTheme.colorScheme.error)
    State.WAITING -> Canvas(Modifier.size(8.dp)) { drawCircle(Color.Gray, style = Stroke(2f)) }
  }
}

private fun count(n: Int, one: String, many: String = one + "s") = if (n == 1) "1 $one" else "$n $many"

/** One line about a group of steps. */
fun summary(steps: List<Step>, live: Boolean): String {
  val agents = steps.filter { it.kind == Kind.AGENT }
  val all = steps + agents.flatMap { it.steps }
  val searches = all.count { it.kind == Kind.SEARCH }
  val pages = all.count { it.kind == Kind.PAGE }
  val files = all.count { it.kind == Kind.FILE }
  val failed = all.count { it.state == State.FAILED }
  if (live && agents.isNotEmpty()) return listOfNotNull(
    count(agents.size, "agent"),
    agents.count { it.state == State.WORKING }.takeIf { it > 0 }?.let { "$it working" },
    agents.count { it.state == State.WAITING }.takeIf { it > 0 }?.let { "$it waiting" },
    agents.count { it.state == State.DONE }.takeIf { it > 0 }?.let { "$it done" },
    agents.count { it.state == State.FAILED }.takeIf { it > 0 }?.let { "$it failed" }).joinToString(" · ")
  val one = steps.singleOrNull()?.takeIf { it.kind == Kind.PHONE }
  return listOfNotNull(
    one?.title,
    agents.size.takeIf { it > 0 }?.let { count(it, "agent") },
    searches.takeIf { it > 0 }?.let { count(it, "search", "searches") },
    pages.takeIf { it > 0 }?.let { count(it, "page") },
    files.takeIf { it > 0 }?.let { count(it, "file action") },
    if (one == null) steps.count { it.kind == Kind.PHONE }.takeIf { it > 0 }?.let { count(it, "phone action") } else null,
    failed.takeIf { it > 0 }?.let { if (all.size == 1) "failed" else "$it failed" },
    steps.sumOf { it.seconds }.takeIf { !live && it > 0 && agents.isEmpty() }?.let { duration(it) }).joinToString(" · ")
}

/** What the model did for a reply, or is doing. Folds into one line when it is done, except for agents. */
@Composable
fun WorkCard(work: Part.Work, live: Boolean, modifier: Modifier = Modifier) {
  val agents = work.steps.any { it.kind == Kind.AGENT }
  var open by rememberSaveable(live) { mutableStateOf(live || agents) }
  Column(modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh)) {
    Row(
      Modifier.fillMaxWidth().clickable(onClickLabel = if (open) "Hide steps" else "Show steps") { open = !open }.padding(horizontal = 14.dp, vertical = 11.dp),
      Arrangement.spacedBy(10.dp), Alignment.CenterVertically,
    ) {
      val all = work.steps + work.steps.flatMap { it.steps }
      StateMark(when { live -> State.WORKING; all.isNotEmpty() && work.steps.all { it.state == State.FAILED } -> State.FAILED; else -> State.DONE })
      Text(summary(work.steps, live), Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
      Icon(if (open) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (open) Column(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp), Arrangement.spacedBy(10.dp)) {
      for (step in work.steps) if (step.kind == Kind.AGENT) AgentRow(step, work.steps.filter { it.kind == Kind.AGENT }.indexOf(step) + 1) else StepRow(step)
    }
  }
}

/** What a search, page or agent returned. */
@Composable
private fun FoundDialog(title: String, text: String, onDismiss: () -> Unit) = AlertDialog(
  onDismissRequest = onDismiss,
  title = { Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 3, overflow = TextOverflow.Ellipsis) },
  text = { SelectionContainer { Text(text, Modifier.verticalScroll(rememberScrollState()), style = MaterialTheme.typography.bodySmall) } },
  confirmButton = { TextButton(onDismiss) { Text("Close") } },
)

@Composable
private fun StepRow(step: Step) {
  var show by remember { mutableStateOf(false) }
  if (show) FoundDialog(step.title, step.result) { show = false }
  Row(Modifier.fillMaxWidth().clickable(enabled = step.result.isNotEmpty(), onClickLabel = "Show what it found") { show = true }, Arrangement.spacedBy(10.dp)) {
    StateMark(step.state)
    Column(Modifier.weight(1f)) {
      Text(when (step.kind) { Kind.SEARCH -> "Search: ${step.title}"; Kind.PAGE -> "Page: ${step.title}"; else -> step.title }, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
      if (step.detail.isNotEmpty()) Quiet(step.detail, lines = 2)
      if (step.sent.isNotEmpty()) Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Rounded.CloudUpload, null, Modifier.size(13.dp), tint = Leaves)
        Text("Sent to ${step.sent}", style = MaterialTheme.typography.bodySmall, color = Leaves, maxLines = 2, overflow = TextOverflow.Ellipsis)
      }
      if (step.by.isNotEmpty()) Quiet(step.by)
    }
    if (step.state == State.WORKING) Quiet(duration(secondsSince(step.since))) else if (step.seconds > 0) Quiet(duration(step.seconds))
  }
}

@Composable
private fun AgentRow(agent: Step, number: Int) {
  val working = agent.state == State.WORKING
  var open by rememberSaveable(working) { mutableStateOf(working) }
  var show by remember { mutableStateOf(false) }
  if (show) FoundDialog(agent.title, agent.result) { show = false }
  Column(
    Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.surfaceContainerLow).clickable(enabled = agent.steps.isNotEmpty()) { open = !open }.padding(11.dp),
    Arrangement.spacedBy(6.dp),
  ) {
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
      StateMark(agent.state)
      Text("Agent $number", Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
      when {
        working -> Quiet(duration(secondsSince(agent.since)))
        agent.state == State.WAITING -> Quiet("Waiting")
        agent.seconds > 0 -> Quiet(duration(agent.seconds))
      }
    }
    Quiet(agent.title, lines = if (open) 4 else 1)
    if (open) agent.steps.forEach { StepRow(it) }
    if (working) {
      Quiet(status(agent.now, agent.progress, agent.stats?.toString().takeIf { agent.now == "Writing" }))
      agent.progress?.let { Bar(it) }
    } else if (agent.state == State.DONE) {
      val searches = agent.steps.count { it.kind == Kind.SEARCH }
      val pages = agent.steps.count { it.kind == Kind.PAGE }
      Quiet(listOfNotNull(
        agent.stats?.toString(), searches.takeIf { it > 0 }?.let { count(it, "search", "searches") }, pages.takeIf { it > 0 }?.let { count(it, "page") },
        "nothing looked up".takeIf { searches + pages == 0 }).joinToString(" · "), lines = 2)
    } else if (agent.detail.isNotEmpty()) Quiet(agent.detail, lines = 3)
    if (agent.state == State.DONE && agent.result.isNotEmpty())
      Text("What it found", Modifier.clip(RoundedCornerShape(6.dp)).clickable { show = true }.padding(vertical = 4.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
  }
}

fun status(text: String, progress: Float?, more: String? = null) = "$text…" + (progress?.let { " ${(it * 100).toInt()}%" } ?: "") + (more?.let { " · $it" } ?: "")
