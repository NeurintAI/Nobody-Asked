package ai.neurint.agent.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ai.neurint.agent.Session
import ai.neurint.agent.data.*
import kotlinx.coroutines.launch

enum class Page { CHAT, SETTINGS, MODELS, PERMISSIONS, ACTIVITY }

/** The chat is always there; the menu and the other two pages slide over it, so going back takes no time. */
@Composable
fun Main(session: Session, onFirstSend: () -> Unit) {
  val settings by session.settings.current.collectAsState()
  AppTheme(settings.look) {
    Surface(color = MaterialTheme.colorScheme.background) {
      var page by rememberSaveable { mutableStateOf(Page.CHAT) }
      val drawer = rememberDrawerState(DrawerValue.Closed)
      val scope = rememberCoroutineScope()
      val focus = androidx.compose.ui.platform.LocalFocusManager.current
      fun back() { page = Page.CHAT; session.prepare() } // with the new settings
      ModalNavigationDrawer({ Menu(session, onDone = { scope.launch { drawer.close() } }, onPage = { page = it; scope.launch { drawer.snapTo(DrawerValue.Closed) } }) }, drawerState = drawer, gesturesEnabled = page == Page.CHAT) {
        ChatPage(session, onMenu = { focus.clearFocus(); scope.launch { drawer.open() } }, onModels = { focus.clearFocus(); page = Page.MODELS }, onFirstSend)
      }
      BackHandler(drawer.isOpen) { scope.launch { drawer.close() } }
      BackHandler(page != Page.CHAT) { back() }
      Over(page == Page.SETTINGS) { SettingsPage(settings, session.settings::change, ::back) }
      Over(page == Page.PERMISSIONS) { PermissionsPage(settings, session.settings::change, ::back) }
      Over(page == Page.ACTIVITY) { ActivityPage(session, ::back) }
      Over(page == Page.MODELS) { ModelsPage(session, settings.model, ::back) }
    }
  }
}

@Composable
private fun Over(visible: Boolean, content: @Composable () -> Unit) =
  AnimatedVisibility(visible, enter = slideInHorizontally(tween(220)) { it }, exit = slideOutHorizontally(tween(200)) { it }) { content() }

@Composable
private fun Menu(session: Session, onDone: () -> Unit, onPage: (Page) -> Unit) {
  val chats by session.chats.collectAsState()
  val shown by session.shown.collectAsState()
  val ongoing by session.ongoing.collectAsState()
  var exporting by remember { mutableStateOf<ChatInfo?>(null) }
  exporting?.let { ExportDialog(session, it) { exporting = null } }
  val context = LocalContext.current
  val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) session.import({ context.contentResolver.openInputStream(uri) }) { if (it != null) toast(context, it) else onDone() } }
  ModalDrawerSheet(Modifier.width(310.dp), drawerContainerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
    NavigationDrawerItem({ Text("New chat") }, false, { session.newChat(); onDone() }, Modifier.padding(12.dp, 12.dp, 12.dp, 4.dp), icon = { Icon(Icons.Rounded.Add, null) })
    LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(12.dp, 4.dp)) {
      items(chats, { it.id }) { chat -> ChatRow(chat, chat.id == shown.chat.id, chat.id == ongoing?.chat?.id, { session.open(chat.id); onDone() }, { session.copy(chat.id); onDone() }, { exporting = chat }, { session.delete(chat.id) }) }
    }
    TextButton({ pick.launch(arrayOf("*/*")) }, Modifier.padding(horizontal = 16.dp)) { Text("Open a saved chat") }
    HorizontalDivider()
    NavigationDrawerItem({ Text("Models") }, false, { onPage(Page.MODELS) }, Modifier.padding(12.dp, 6.dp, 12.dp, 0.dp), icon = { Icon(Icons.Rounded.Memory, null) })
    NavigationDrawerItem({ Text("Permissions") }, false, { onPage(Page.PERMISSIONS) }, Modifier.padding(horizontal = 12.dp), icon = { Icon(Icons.Rounded.Shield, null) })
    NavigationDrawerItem({ Text("Activity") }, false, { onPage(Page.ACTIVITY) }, Modifier.padding(horizontal = 12.dp), icon = { Icon(Icons.Rounded.History, null) })
    NavigationDrawerItem({ Text("Settings") }, false, { onPage(Page.SETTINGS) }, Modifier.padding(12.dp, 0.dp, 12.dp, 8.dp), icon = { Icon(Icons.Rounded.Settings, null) })
  }
}

@Composable
fun ChatRow(chat: ChatInfo, open: Boolean, writing: Boolean, onOpen: () -> Unit, onCopy: () -> Unit, onExport: () -> Unit, onDelete: () -> Unit) {
  var menu by remember { mutableStateOf(false) }
  var sure by remember { mutableStateOf(false) }
  Row(
    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(if (open) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerLow)
      .combinedClickable(onLongClick = { menu = true }, onClick = onOpen).padding(start = 14.dp),
    Arrangement.spacedBy(8.dp), Alignment.CenterVertically,
  ) {
    if (writing) Spinner()
    Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
      Text(chat.title, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
      Quiet(if (writing) "Writing a reply…" else remember(chat.updated) { android.text.format.DateUtils.getRelativeTimeSpanString(chat.updated, System.currentTimeMillis(), 60_000).toString() })
    }
    Box {
      IconButton({ menu = true }) { Icon(Icons.Rounded.MoreVert, "More", Modifier.size(18.dp)) }
      DropdownMenu(menu, { menu = false }) {
        DropdownMenuItem({ Text("Copy chat") }, { menu = false; onCopy() }, enabled = !writing)
        DropdownMenuItem({ Text("Export") }, { menu = false; onExport() }, enabled = !writing)
        DropdownMenuItem({ Text("Delete") }, { menu = false; sure = true })
      }
    }
  }
  if (sure) Sure("Delete this chat?", chat.title + "\n\nThe activity log keeps what was done in it.", "Delete", { sure = false }) { sure = false; onDelete() }
}

private fun toast(context: android.content.Context, text: String) = android.widget.Toast.makeText(context, text, android.widget.Toast.LENGTH_LONG).show()

@Composable
private fun ExportDialog(session: Session, chat: ChatInfo, onDone: () -> Unit) {
  val context = LocalContext.current
  var what by remember { mutableStateOf(Export.TEXT) }
  var yaml by remember { mutableStateOf(false) }
  val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
    if (uri != null) session.export(chat.id, what, yaml, { context.contentResolver.openOutputStream(uri, "wt") }) { toast(context, it ?: "Saved") }
    onDone()
  }
  AlertDialog(onDone, title = { Text("Export") }, text = { ExportChoices(what, yaml, { what = it }, { yaml = it }) },
    confirmButton = { TextButton({ save.launch(what.fileName(chat.title, yaml)) }) { Text("Save") } }, dismissButton = { TextButton(onDone) { Text("Cancel") } })
}

@Composable
fun ExportChoices(what: Export, yaml: Boolean, onWhat: (Export) -> Unit, onYaml: (Boolean) -> Unit) = Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(6.dp)) {
  for (e in Export.entries) Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { onWhat(e) }.padding(vertical = 6.dp), Arrangement.spacedBy(10.dp)) {
    RadioButton(what == e, null, Modifier.padding(top = 2.dp))
    Column { Text(e.label, style = MaterialTheme.typography.bodyLarge); Quiet(e.about, lines = 5) }
  }
  if (what.data) Choice("Format", null, listOf(false to "JSON", true to "YAML"), yaml, onYaml)
  Quiet("The file is not encrypted. Anyone who can open it can read it.", lines = 3)
}

@Composable
internal fun Sure(title: String, text: String, yes: String, onNo: () -> Unit, onYes: () -> Unit) =
  AlertDialog(onNo, { TextButton(onYes) { Text(yes, color = MaterialTheme.colorScheme.error) } }, dismissButton = { TextButton(onNo) { Text("Keep") } }, title = { Text(title) }, text = { Text(text) })

@Composable
internal fun PageFrame(title: String, onBack: () -> Unit, content: @Composable ColumnScope.() -> Unit) =
  Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
    Column(Modifier.statusBarsPadding().navigationBarsPadding().imePadding()) {
      Row(Modifier.padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back") }
        Text(title, style = MaterialTheme.typography.titleLarge)
      }
      Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp, 4.dp, 16.dp, 32.dp), Arrangement.spacedBy(22.dp), content = content)
    }
  }

@Composable
internal fun Heading(text: String) = Text(text, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)

@Composable
internal fun <T> Choice(title: String, about: String?, options: List<Pair<T, String>>, chosen: T, onPick: (T) -> Unit) = Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
  Text(title, style = MaterialTheme.typography.bodyLarge)
  if (about != null) Quiet(about, lines = 4)
  SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
    options.forEachIndexed { i, (value, label) -> SegmentedButton(value == chosen, { onPick(value) }, SegmentedButtonDefaults.itemShape(i, options.size), icon = {}) { Text(label, maxLines = 1) } }
  }
}

@Composable
fun SettingsPage(s: Settings, change: ((Settings) -> Settings) -> Unit, onBack: () -> Unit) = PageFrame("Settings", onBack) {
  fun numbers(vararg n: Int?) = n.map { it to (it?.toString() ?: "Auto") }
  Heading("Web")
  Choice("Search with", "If it fails, the other one and Wikipedia are tried.", WebSearch.entries.map { it to it.label }, s.web) { v -> change { it.copy(web = v) } }
  Choice("Most searches for one reply", "Shared with its agents. Auto: 2, or 5 when you ask for research.", numbers(null, 2, 5, 10, 20), s.searches) { v -> change { it.copy(searches = v) } }
  Heading("Agents")
  Choice("Most agents for one reply", "Copies of the model that each work on one part.", listOf(0 to "Off", 2 to "2", 4 to "4", 6 to "6", 8 to "8"), s.agents) { v -> change { it.copy(agents = v) } }
  if (s.agents > 0) Choice("Agents at the same time", null, numbers(null, 1, 2, 3, 4), s.atOnce) { v -> change { it.copy(atOnce = v) } }
  Heading("Model")
  Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
    Text("Your instructions", style = MaterialTheme.typography.bodyLarge)
    var text by rememberSaveable { mutableStateOf(s.instructions) }
    OutlinedTextField(text, { t -> text = t; change { it.copy(instructions = t) } }, Modifier.fillMaxWidth(), placeholder = { Text("For example: answer briefly, use metric units") }, minLines = 2, maxLines = 6)
  }
  Choice("Style", null, listOf(0.3f to "Precise", 0.7f to "Balanced", 1f to "Creative"), s.temperature) { v -> change { it.copy(temperature = v) } }
  Choice("Detail of images", "For models that see images. More detail helps with small print and takes longer.", listOf(280 to "Normal", 560 to "High", 1120 to "Highest"), s.detail) { v -> change { it.copy(detail = v) } }
  Choice("Chat memory", "How much of a chat the model can keep in mind, in tokens. More uses more of the phone's memory.", listOf(8192 to "8K", 16384 to "16K", 32768 to "32K"), s.context) { v -> change { it.copy(context = v) } }
  Row(Modifier.fillMaxWidth().clickable { change { it.copy(compact = !it.compact) } }, Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
    Column(Modifier.weight(1f)) { Text("Compact long chats automatically", style = MaterialTheme.typography.bodyLarge); Quiet("When the chat memory is nearly full, the model replaces older messages in it with a summary. You still see them.", lines = 4) }
    Switch(s.compact, null)
  }
  Row(Modifier.fillMaxWidth().clickable { change { it.copy(keepModel = !it.keepModel) } }, Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
    Column(Modifier.weight(1f)) { Text("Keep the model loaded", style = MaterialTheme.typography.bodyLarge); Quiet("The app is ready at once when you come back, but uses memory meanwhile.", lines = 3) }
    Switch(s.keepModel, null)
  }
  Heading("Look")
  Choice("Theme", null, Look.entries.map { it to it.label }, s.look) { v -> change { it.copy(look = v) } }
}

@Composable
private fun ModelsPage(session: Session, chosen: String?, onBack: () -> Unit) {
  val installed by session.models.installed.collectAsState()
  val arriving by session.models.arriving.collectAsState()
  val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(session.models::import) }
  val others by session.models.others.collectAsState()
  ModelsList(installed.orEmpty(), others, arriving.values.toList(), chosen, remember(installed) { session.models.free() }, LocalContext.current.let { c -> remember { ThisPhone.read(c) } }, { session.useModel(it) }, session.models::delete, { session.models.download(it) }, { session.models.download(it.url, it.bytes) },
    { link -> Models.address(link)?.let { session.models.download(it); true } ?: false }, { pick.launch(arrayOf("*/*")) }, session.models::cancel, onBack)
}

@Composable
fun ModelsList(
  installed: List<ModelFile>, others: List<OtherFile>, arriving: List<Arriving>, chosen: String?, free: Long, phone: ThisPhone, onUse: (String) -> Unit, onDelete: (String) -> Unit, onDownload: (Offer) -> Unit, onEyes: (Eyes) -> Unit,
  onLink: (String) -> Boolean, onFile: () -> Unit, onCancel: (String) -> Unit, onBack: () -> Unit,
) = PageFrame("Models", onBack) {
  if (installed.isNotEmpty() || others.isNotEmpty() || arriving.isNotEmpty()) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Heading("On this phone")
    for (m in installed) {
      var sure by remember { mutableStateOf(false) }
      Card({ onUse(m.file) }) {
        Column(Modifier.weight(1f)) { Text(m.name, style = MaterialTheme.typography.bodyLarge); Quiet(size(m.bytes + m.visionBytes) + (if (m.seesImages) " · sees images" else "") + (if (Models.chatOnly(m.bytes)) " · chat only" else "") + if (m.file == chosen) " · in use" else " · tap to use")
          m.eyes?.takeIf { e -> arriving.none { it.file == e.file && it.problem == null } }?.let { e -> TextButton({ onEyes(e) }, contentPadding = PaddingValues(0.dp)) { Text("Add image recognition, ${size(e.bytes)}") } }
        }
        if (m.file == chosen) Icon(Icons.Rounded.Check, "In use", tint = Done)
        IconButton({ sure = true }) { Icon(Icons.Rounded.Delete, "Delete", tint = MaterialTheme.colorScheme.onSurfaceVariant) }
      }
      if (sure) Sure("Delete this model?", "${m.name}, ${size(m.bytes + m.visionBytes)}. Your chats stay.", "Delete", { sure = false }) { sure = false; onDelete(m.file) }
    }
    for (o in others) Card(null) {
      Column(Modifier.weight(1f)) { Text(o.file.removeSuffix(".gguf"), style = MaterialTheme.typography.bodyLarge); Quiet("${size(o.bytes)} · ${o.about}", lines = 3) }
      IconButton({ onDelete(o.file) }) { Icon(Icons.Rounded.Delete, "Delete", tint = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
    for (a in arriving) Card(null) {
      Column(Modifier.weight(1f), Arrangement.spacedBy(4.dp)) {
        Text(a.file.removeSuffix(".gguf"), style = MaterialTheme.typography.bodyLarge)
        if (a.problem != null) Text(a.problem, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        else {
          Quiet(listOfNotNull(a.note.ifEmpty { "Downloading" }, if (a.total > 0) "${size(a.done)} of ${size(a.total)}" else size(a.done)).joinToString(" · "))
          if (a.speed > 0) Quiet(listOfNotNull("${size(a.speed)}/s", a.secondsLeft?.let(::left)).joinToString(" · "))
          if (a.total > 0) Bar(a.done.toFloat() / a.total)
        }
      }
      IconButton({ onCancel(a.file) }) { Icon(Icons.Rounded.Close, if (a.problem != null) "Remove" else "Cancel") }
    }
  }
  val offers = Models.offers.filter { o -> installed.none { it.file == o.file } && arriving.none { it.file == o.file && it.problem == null } }
  Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Heading("Add a model")
    Quiet("${size(free)} free. Downloads use Wi-Fi and go on when you leave the app.", lines = 2)
    for (o in offers) Card(null) {
      val fit = remember(o, phone) { phone.fit(o) }
      Column(Modifier.weight(1f), Arrangement.spacedBy(2.dp)) {
        Text(o.name, style = MaterialTheme.typography.bodyLarge); Quiet("${size(o.whole)} · ${o.about}", lines = 3)
        if (fit.note.isNotEmpty()) Text(fit.note, style = MaterialTheme.typography.bodySmall, color = when (fit) { is Fit.Yes -> Done; is Fit.Maybe -> Leaves; is Fit.No -> MaterialTheme.colorScheme.error })
      }
      if (fit !is Fit.No) TextButton({ onDownload(o) }) { Text("Download") }
    }
    Card(onFile) { Column(Modifier.weight(1f)) { Text("From a file on this phone", style = MaterialTheme.typography.bodyLarge); Quiet("Copies a GGUF file into the app. You can delete the original afterwards.", lines = 2) } }
    var link by rememberSaveable { mutableStateOf("") }
    var wrong by remember { mutableStateOf(false) }
    OutlinedTextField(link, { link = it; wrong = false }, Modifier.fillMaxWidth(), label = { Text("Link to a GGUF file") }, singleLine = true, isError = wrong,
      supportingText = { Text(if (wrong) "This must be an https link that ends in .gguf" else "For example from Hugging Face") },
      trailingIcon = { if (link.isNotBlank()) TextButton({ if (onLink(link)) link = "" else wrong = true }) { Text("Add") } })
  }
}

@Composable
internal fun Card(onClick: (() -> Unit)?, content: @Composable RowScope.() -> Unit) = Row(
  Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh).then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier).padding(16.dp, 12.dp, 8.dp, 12.dp),
  Arrangement.spacedBy(8.dp), Alignment.CenterVertically, content)
