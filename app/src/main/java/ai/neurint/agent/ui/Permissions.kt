package ai.neurint.agent.ui

import android.content.Intent
import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ai.neurint.agent.Session
import ai.neurint.agent.data.*
import ai.neurint.agent.tools.Answer
import ai.neurint.agent.tools.FileTools
import ai.neurint.agent.tools.Request

@Composable
private fun Marked(icon: androidx.compose.ui.graphics.vector.ImageVector, color: Color, title: String, text: String?) =
  Row(Modifier.fillMaxWidth().background(color.copy(alpha = 0.13f), RoundedCornerShape(10.dp)).padding(10.dp), Arrangement.spacedBy(10.dp)) {
    Icon(icon, null, Modifier.size(18.dp), tint = color)
    Column { Text(title, style = MaterialTheme.typography.labelLarge, color = color); if (text != null) Text(text, style = MaterialTheme.typography.bodyMedium) }
  }

/** The model wants to do something. Shows all of it, and above all what would leave the phone. */
@Composable
fun Ask(request: Request, waiting: Int, otherChat: String?, onAnswer: (Answer) -> Unit) {
  var more by remember { mutableStateOf(false) }
  Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp).background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(16.dp)).padding(14.dp), Arrangement.spacedBy(10.dp)) {
    Column(Modifier.heightIn(max = 300.dp).verticalScroll(rememberScrollState()), Arrangement.spacedBy(10.dp)) {
      Quiet(listOfNotNull(if (request.agent.isEmpty()) "The model asks" else "An agent asks", otherChat?.let { "in “$it”" }, if (waiting > 1) "1 of $waiting" else null).joinToString(" · "), lines = 2)
      Text(request.permission.label, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
      if (request.sends == null) Text(request.title, style = MaterialTheme.typography.bodyLarge)
      else Marked(Icons.Rounded.CloudUpload, Leaves, "Leaves this phone, to ${request.sends.to}", request.sends.what)
      if (request.details.isNotBlank()) SelectionContainer { Text(request.details, Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerLow, RoundedCornerShape(10.dp)).padding(10.dp), style = MaterialTheme.typography.bodySmall) }
      if (request.warning != null) Marked(Icons.Rounded.Warning, MaterialTheme.colorScheme.error, "Look closely", request.warning)
      if (request.agent.isNotEmpty()) Quiet("Its task: ${request.agent}", lines = 3)
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      Button({ onAnswer(Answer.Once) }) { Text("Allow once") }
      OutlinedButton({ onAnswer(Answer.No) }) { Text("Don't") }
      if (request.rules.isNotEmpty()) Box {
        TextButton({ more = true }) { Text("Rule…") }
        DropdownMenu(more, { more = false }) {
          Text("Allow without asking", Modifier.padding(12.dp, 4.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
          for ((name, rule) in request.rules) DropdownMenuItem({ Text(name) }, { more = false; onAnswer(Answer.Always(rule)) })
        }
      }
    }
  }
}

@Composable
fun PermissionsPage(s: Settings, change: ((Settings) -> Settings) -> Unit, onBack: () -> Unit) = PageFrame("Permissions", onBack) {
  Quiet("What the model may do. Off: it cannot, and does not know about it. Ask: it asks you each time. Agents have the same limits as the chat they work for, and can never use the phone or change your files.", lines = 6)
  Permission.entries.groupBy { it.group }.forEach { (group, list) ->
    Heading(group)
    for (p in list) Choice(p.label, p.about.ifEmpty { null }, Level.entries.map { it to it.label }, s.level(p)) { v -> change { it.copy(levels = it.levels + (p to v)) } }
    if (group == "Files") Folders(s, change)
  }
  Heading("Safety")
  Row(Modifier.fillMaxWidth().clickable { change { it.copy(careful = !it.careful) } }, Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
    Column(Modifier.weight(1f)) {
      Text("Always ask when web and private data meet", style = MaterialTheme.typography.bodyLarge)
      Quiet("Before anything is sent from a chat that has read your files, and before it acts on the phone after reading the web, even if a rule allows it.", lines = 5)
    }
    Switch(s.careful, null)
  }
  Rules(s, change)
}

@Composable
private fun Folders(s: Settings, change: ((Settings) -> Settings) -> Unit) = Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
  val resolver = LocalContext.current.contentResolver
  val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
  val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
    if (uri == null || s.folders.any { it.uri == uri.toString() }) return@rememberLauncherForActivityResult
    runCatching { resolver.takePersistableUriPermission(uri, flags) }.onSuccess {
      val base = (uri.lastPathSegment ?: "Folder").substringAfterLast('/').substringAfterLast(':').ifBlank { "Phone storage" }
      change { now -> val taken = now.folders.map { it.name } + FileTools.WORKSPACE; now.copy(folders = now.folders + Folder(generateSequence(1) { it + 1 }.map { if (it == 1) base else "$base $it" }.first { it !in taken }, uri.toString())) }
    }
  }
  Text("Your folders", style = MaterialTheme.typography.bodyLarge)
  Quiet("The app has no access to your files. Android lets it into the folders you add here and nowhere else.", lines = 3)
  for (f in s.folders) Card(null) {
    Text(f.name, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
    IconButton({
      runCatching { resolver.releasePersistableUriPermission(android.net.Uri.parse(f.uri), flags) }
      change { now -> now.copy(folders = now.folders - f, rules = now.rules.filterNot { (it.permission == Permission.READ || it.permission == Permission.WRITE) && (it.scope == f.name || it.scope.startsWith(f.name + "/")) }) }
    }) { Icon(Icons.Rounded.Close, "Remove") }
  }
  OutlinedButton({ pick.launch(null) }) { Text("Add a folder") }
}

private fun describe(r: Rule) = r.permission.label + (if (r.scope.isEmpty()) "" else ": ${r.scope}")

@Composable
private fun Rules(s: Settings, change: ((Settings) -> Settings) -> Unit) = Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
  var adding by remember { mutableStateOf(false) }
  Heading("Rules")
  Quiet("Exceptions for a site, folder, file or app. If several fit, the strictest one counts.", lines = 3)
  for (r in s.rules) Card(null) {
    Column(Modifier.weight(1f)) {
      Text(describe(r), style = MaterialTheme.typography.bodyLarge)
      Quiet(r.level.label + if (r.chat != null) " · in one chat only" else "")
    }
    IconButton({ change { it.copy(rules = it.rules - r) } }) { Icon(Icons.Rounded.Close, "Remove") }
  }
  OutlinedButton({ adding = true }) { Text("Add a rule") }
  if (adding) {
    var what by remember { mutableStateOf(Permission.READ) }
    var where by remember { mutableStateOf("") }
    var level by remember { mutableStateOf(Level.ALLOW) }
    val scope = Rule.scope(what, where)
    AlertDialog({ adding = false }, title = { Text("New rule") }, text = {
      Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(12.dp)) {
        Column { for (p in Permission.entries.filter { it.scope != null }) Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { what = p }, verticalAlignment = Alignment.CenterVertically) { RadioButton(what == p, null, Modifier.padding(8.dp)); Text(p.label) } }
        OutlinedTextField(where, { where = it }, Modifier.fillMaxWidth(), label = { Text(what.scope!!) }, singleLine = true)
        Choice("", null, Level.entries.map { it to it.label }, level) { level = it }
      }
    }, confirmButton = { TextButton({ adding = false; change { it.copy(rules = it.rules.filterNot { r -> r.permission == what && r.scope == scope && r.chat == null } + Rule(what, scope, level)) } }, enabled = scope.isNotEmpty()) { Text("Add") } },
      dismissButton = { TextButton({ adding = false }) { Text("Cancel") } })
  }
}

@Composable
fun ActivityPage(session: Session, onBack: () -> Unit) {
  val actions by session.actions.collectAsState()
  val chats by session.chats.collectAsState()
  ActivityList(actions, chats.associate { it.id to it.title }, session::clearLog, onBack)
}

/** Everything the model did or tried to do. */
@Composable
fun ActivityList(actions: List<Action>, chats: Map<String, String>, onClear: () -> Unit, onBack: () -> Unit) = Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
  var sure by remember { mutableStateOf(false) }
  Column(Modifier.statusBarsPadding().navigationBarsPadding()) {
    Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
      IconButton(onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back") }
      Text("Activity", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
      if (actions.isNotEmpty()) TextButton({ sure = true }) { Text("Clear") }
    }
    LazyColumn(contentPadding = PaddingValues(16.dp, 4.dp, 16.dp, 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      item { Quiet("Everything the model did or tried to do, also what was refused. Kept encrypted on this phone.", lines = 3) }
      items(actions, { it.id }) { ActionCard(it, chats[it.chat]) }
    }
  }
  if (sure) Sure("Clear the log?", "The entries cannot be brought back.", "Clear", { sure = false }) { sure = false; onClear() }
}

@Composable
private fun ActionCard(a: Action, chat: String?) {
  var open by remember { mutableStateOf(false) }
  Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh).clickable { open = !open }.padding(12.dp), Arrangement.spacedBy(3.dp)) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      Text(a.permission.label, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
      Quiet(DateUtils.getRelativeTimeSpanString(a.time, System.currentTimeMillis(), 60_000).toString())
    }
    Text(a.what, style = MaterialTheme.typography.bodyMedium, maxLines = if (open) 60 else 2, overflow = TextOverflow.Ellipsis)
    if (a.sent.isNotEmpty()) Text("Sent to ${a.sent}", style = MaterialTheme.typography.bodySmall, color = Leaves)
    val failed = a.outcome != "Done" && a.outcome != "Started"
    Text("${a.outcome} · ${a.by}", style = MaterialTheme.typography.bodySmall, color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant, maxLines = if (open) 10 else 1, overflow = TextOverflow.Ellipsis)
    if (open) Quiet(listOfNotNull(chat?.let { "Chat: $it" } ?: "Chat deleted", a.agent.takeIf { it.isNotEmpty() }?.let { "Agent: $it" }).joinToString("\n"), lines = 6)
  }
}
