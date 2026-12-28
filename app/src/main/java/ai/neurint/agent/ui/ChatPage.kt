package ai.neurint.agent.ui

import android.content.ClipData
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.AttachFile
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ai.neurint.agent.Session
import ai.neurint.agent.add
import ai.neurint.agent.data.Attachment
import ai.neurint.agent.data.Message
import ai.neurint.agent.data.ModelFile
import ai.neurint.agent.data.Part
import ai.neurint.agent.data.duration
import ai.neurint.agent.engine.LiveReply
import ai.neurint.agent.engine.ModelState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch

/** At most about 15 new versions a second: faster than one can read, and it leaves the processor to the model. The last one always arrives. */
fun LiveReply.forScreen() = flow { message.collect { emit(it); delay(66) } }

@Composable
fun ChatPage(session: Session, onMenu: () -> Unit, onModels: () -> Unit, onFirstSend: () -> Unit) {
  val shown by session.shown.collectAsState()
  val ongoing by session.ongoing.collectAsState()
  val questions by session.questions.collectAsState()
  val installed by session.models.installed.collectAsState()
  Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).statusBarsPadding().navigationBarsPadding().imePadding()) {
    TopBar(session, onMenu, onModels)
    Box(Modifier.weight(1f).fillMaxWidth(), Alignment.Center) {
      when {
        shown.loading -> Spinner(24.dp)
        installed?.isEmpty() == true && shown.chat.messages.isEmpty() -> NoModel(onModels)
        shown.chat.messages.isEmpty() -> Text("What can I do for you?", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        else -> key(shown.chat.id) { Messages(shown.chat.messages, shown.live) }
      }
    }
    ongoing?.let { o -> if (o.chat.id != shown.chat.id) Elsewhere(o.live, o.chat.title) { session.open(o.chat.id) } }
    questions.firstOrNull()?.let { q -> key(q) { Ask(q.request, questions.size, if (q.chat != shown.chat.id) ongoing?.chat?.title else null) { q.answer.complete(it) } } }
    val attachments by session.attachments.collectAsState()
    val draft by session.draft.collectAsState()
    val context = LocalContext.current.applicationContext
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { all -> all.take(20).forEach { add(session, context, it) } }
    Input(attachments, session::detach, { pick.launch(arrayOf("*/*")) }, draft, session::draftTaken, writing = ongoing != null, here = shown.live != null, ready = installed?.isNotEmpty() == true, onSend = { text -> session.send(text).also { if (it) onFirstSend() } }, onStop = session::stop)
  }
}

@Composable
private fun NoModel(onModels: () -> Unit) = Column(Modifier.padding(32.dp), Arrangement.spacedBy(12.dp), Alignment.CenterHorizontally) {
  Text("Add a model to start", style = MaterialTheme.typography.headlineSmall)
  Text("It runs on this phone. Your chats stay here; only web searches leave it.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
  Button(onModels) { Text("Choose a model") }
}

@Composable
private fun TopBar(session: Session, onMenu: () -> Unit, onModels: () -> Unit) {
  val state by session.engine.state.collectAsState()
  val reading by session.engine.reading.collectAsState()
  val settings by session.settings.current.collectAsState()
  val installed by session.models.installed.collectAsState()
  Column {
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
      IconButton(onMenu) { Icon(Icons.Rounded.Menu, "Chats and settings") }
      Box(Modifier.weight(1f), Alignment.Center) { ModelButton(state, reading, settings.model, installed.orEmpty(), session::useModel, onModels) }
      IconButton(session::newChat) { Icon(Icons.Rounded.Add, "New chat") }
    }
    // The space stays, so that the chat does not jump.
    Box(Modifier.fillMaxWidth().height(3.dp)) { if (state is ModelState.Loading) LinearProgressIndicator(Modifier.fillMaxWidth().height(3.dp)) else reading?.let { Bar(it) } }
  }
}

/** The model's name and state. A tap shows the others; picking one is all it takes to change. */
@Composable
fun ModelButton(state: ModelState, reading: Float?, chosen: String?, installed: List<ModelFile>, onPick: (String) -> Unit, onModels: () -> Unit) {
  var open by remember { mutableStateOf(false) }
  Box {
    Column(Modifier.clip(RoundedCornerShape(12.dp)).clickable(onClickLabel = "Change the model") { open = true }.padding(horizontal = 12.dp, vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Text(chosen?.removeSuffix(".gguf") ?: "No model", Modifier.widthIn(max = 220.dp), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Icon(Icons.Rounded.KeyboardArrowDown, null, Modifier.size(18.dp))
      }
      val color = when (state) { is ModelState.Loading -> MaterialTheme.colorScheme.primary; is ModelState.Ready -> Done; is ModelState.Failed -> MaterialTheme.colorScheme.error; ModelState.None -> MaterialTheme.colorScheme.outline }
      Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(7.dp).background(color, CircleShape))
        Quiet(when (state) {
          is ModelState.Loading -> "Loading… ${duration(secondsSince(state.since))}"
          is ModelState.Ready -> reading?.let { status("Reading the chat", it) } ?: "Ready"
          is ModelState.Failed -> state.reason
          ModelState.None -> "Not loaded"
        })
      }
    }
    DropdownMenu(open, { open = false }) {
      for (m in installed) DropdownMenuItem({ Text(m.name) }, { open = false; onPick(m.file) }, trailingIcon = { if (m.file == chosen) Icon(Icons.Rounded.Check, "In use", tint = Done) })
      if (installed.isNotEmpty()) HorizontalDivider()
      DropdownMenuItem({ Text("Add or remove models") }, { open = false; onModels() })
    }
  }
}

@Composable
fun Messages(messages: List<Message>, live: LiveReply?) {
  val list = rememberLazyListState()
  val writing = remember(live) { live?.forScreen() }?.collectAsState(live!!.message.value)?.value
  val seen = remember { mutableSetOf<String>() } // replies that were seen being written
  if (writing != null) seen += writing.id
  val follow = rememberFollow(list, messages.count { it.fromUser }, live != null)
  LazyColumn(Modifier.fillMaxSize().nestedScroll(follow.connection), list, contentPadding = PaddingValues(16.dp, 12.dp, 16.dp, 16.dp)) {
    for (m in messages) message(m, m.id in seen)
    if (writing != null) message(writing, true)
  }
}

/** Each paragraph group and card is an item of its own: while text comes in, only the last one changes. */
private fun LazyListScope.message(m: Message, seenLive: Boolean) {
  if (m.fromUser) {
    if (m.files.isNotEmpty()) item("${m.id}/files", "files") { Files(m.files) }
    if (m.text.isNotBlank()) item(m.id, "question") { Bubble(m.text) }
    return
  }
  m.parts.forEachIndexed { i, part ->
    val last = m.writing && i == m.parts.lastIndex
    when (part) {
      is Part.File -> {} // only in questions
      is Part.Text -> if (part.text.isNotBlank()) item("${m.id}/$i/t", "text") { ReplyText(part.text, last, seenLive, Modifier.fillMaxWidth().padding(vertical = 6.dp)) }
      is Part.Work -> item("${m.id}/$i/w", "work") { WorkCard(part, m.writing && m.parts.drop(i + 1).all { it is Part.Text && it.text.isBlank() }, Modifier.padding(vertical = 6.dp)) }
    }
  }
  item("${m.id}/end", "end") { Footer(m) }
}

@Composable
private fun Files(files: List<Part.File>) = Column(Modifier.fillMaxWidth().padding(start = 48.dp, top = 12.dp), Arrangement.spacedBy(6.dp), Alignment.End) {
  for (f in files) {
    var show by remember { mutableStateOf(false) }
    if (show) FoundDialog(f.name, f.text.take(20_000) + if (f.text.length > 20_000 || f.note.isNotEmpty()) "\n…" else "") { show = false }
    Chip(f.name, if (f.note.isEmpty()) length(f.length) else "${length(f.length)} · matching passages", onClick = { show = true })
  }
}

private fun length(chars: Int) = if (chars < 1000) "$chars characters" else "${chars / 1000}k characters"

/** A file, before or after it is sent. */
@Composable
private fun Chip(name: String, about: String, bad: Boolean = false, loading: Boolean = false, onClick: (() -> Unit)? = null, onRemove: (() -> Unit)? = null) = Row(
  Modifier.widthIn(max = 260.dp).clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest).clickable(enabled = onClick != null, onClickLabel = "Show the text") { onClick?.invoke() }.padding(start = 10.dp, end = if (onRemove == null) 12.dp else 0.dp),
  Arrangement.spacedBy(8.dp), Alignment.CenterVertically,
) {
  if (loading) Spinner() else Icon(Icons.Rounded.Description, null, Modifier.size(18.dp), tint = if (bad) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
  Column(Modifier.weight(1f, fill = false).padding(vertical = 7.dp)) {
    Text(name, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
    Text(about, style = MaterialTheme.typography.bodySmall, color = if (bad) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
  }
  if (onRemove != null) IconButton(onRemove, Modifier.size(40.dp)) { Icon(Icons.Rounded.Close, "Remove $name", Modifier.size(16.dp)) }
}

@Composable
private fun Bubble(text: String) = Box(Modifier.fillMaxWidth().padding(start = 48.dp, top = 12.dp, bottom = 6.dp), Alignment.CenterEnd) {
  SelectionContainer {
    Text(text, Modifier.background(MaterialTheme.colorScheme.secondaryContainer, RoundedCornerShape(18.dp, 18.dp, 4.dp, 18.dp)).padding(horizontal = 14.dp, vertical = 9.dp),
      color = MaterialTheme.colorScheme.onSecondaryContainer, style = MaterialTheme.typography.bodyLarge)
  }
}

/** While writing: what is being done now. Afterwards: time, length and average speed, which stay. */
@Composable
private fun Footer(m: Message) {
  val clipboard = LocalClipboard.current
  val scope = rememberCoroutineScope()
  val small = MaterialTheme.typography.labelSmall
  val quiet = MaterialTheme.colorScheme.onSurfaceVariant
  Column(Modifier.fillMaxWidth().padding(bottom = 6.dp)) {
    Row(Modifier.height(36.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
      if (m.writing) {
        Spinner(13.dp)
        Text(status(m.now, m.progress, m.stats?.toString()), style = small, color = MaterialTheme.colorScheme.primary)
      } else {
        m.problem?.let { Text(it, Modifier.weight(1f, fill = false), style = small, color = if (it == "Stopped") quiet else MaterialTheme.colorScheme.error, maxLines = 3) }
        val numbers = listOfNotNull(duration(m.seconds).takeIf { m.seconds > 0 }, m.stats?.toString()).joinToString(" · ")
        if (numbers.isNotEmpty()) Text(numbers, style = small, color = quiet)
        if (m.text.isNotBlank()) IconButton({ scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("Reply", m.text))) } }, Modifier.size(32.dp)) { Icon(Icons.Rounded.ContentCopy, "Copy the reply", Modifier.size(15.dp), tint = quiet) }
      }
    }
  }
}

/** A reply is being written in another chat. */
@Composable
fun Elsewhere(live: LiveReply, title: String, onOpen: () -> Unit) {
  val m by remember(live) { live.forScreen() }.collectAsState(live.message.value)
  Row(
    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp).clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.primaryContainer).clickable(onClick = onOpen).padding(14.dp, 9.dp),
    Arrangement.spacedBy(10.dp), Alignment.CenterVertically,
  ) {
    val color = MaterialTheme.colorScheme.onPrimaryContainer
    Spinner(color = color)
    Column(Modifier.weight(1f)) {
      Text(title, style = MaterialTheme.typography.labelLarge, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
      Text(status(m.now, m.progress, m.stats?.toString()), style = MaterialTheme.typography.bodySmall, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    Text("Open", style = MaterialTheme.typography.labelLarge, color = color)
  }
}

@Composable
fun Input(
  attachments: List<Attachment>, onRemove: (String) -> Unit, onAttach: () -> Unit, draft: String, onDraftTaken: () -> Unit, writing: Boolean, here: Boolean, ready: Boolean, onSend: (String) -> Boolean, onStop: () -> Unit,
) {
  var text by rememberSaveable { mutableStateOf("") }
  LaunchedEffect(draft) { if (draft.isNotEmpty()) { text = draft; onDraftTaken() } }
  val focus = LocalFocusManager.current
  if (attachments.isNotEmpty()) LazyRow(Modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    items(attachments, { it.id }) { a -> Chip(a.name, a.problem ?: a.text?.let { length(it.length) } ?: "Reading…", a.problem != null, a.loading, onRemove = { onRemove(a.id) }) }
  }
  Row(Modifier.fillMaxWidth().padding(12.dp, 6.dp, 12.dp, 10.dp).background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(26.dp)).padding(start = 4.dp, end = 6.dp), verticalAlignment = Alignment.Bottom) {
    IconButton(onAttach, Modifier.padding(vertical = 3.dp)) { Icon(Icons.Rounded.AttachFile, "Add files", tint = MaterialTheme.colorScheme.onSurfaceVariant) }
    Box(Modifier.weight(1f).padding(vertical = 15.dp)) {
      if (text.isEmpty()) Text(if (writing && !here) "Another chat is still working" else "Message", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyLarge)
      BasicTextField(
        text, { text = it }, Modifier.fillMaxWidth().heightIn(max = 160.dp),
        textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface), cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(capitalization = KeyboardCapitalization.Sentences))
    }
    val canSend = ready && !writing && attachments.none { it.loading } && (text.isNotBlank() || attachments.any { it.text != null })
    Box(
      Modifier.padding(vertical = 6.dp).size(42.dp).clip(CircleShape).background(if (canSend || here) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHighest)
        .clickable(enabled = canSend || here) { if (here) onStop() else if (onSend(text)) { text = ""; focus.clearFocus() } },
      Alignment.Center,
    ) {
      if (here) Icon(Icons.Rounded.Stop, "Stop", tint = MaterialTheme.colorScheme.onPrimary)
      else Icon(Icons.Rounded.ArrowUpward, "Send", tint = if (canSend) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant)
    }
  }
}
