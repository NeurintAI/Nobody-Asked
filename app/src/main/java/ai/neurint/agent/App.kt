package ai.neurint.agent

import ai.neurint.agent.data.ThisPhone
import android.app.Application
import android.content.Context
import ai.neurint.agent.data.ChatFiles
import ai.neurint.agent.data.Models
import ai.neurint.agent.data.SettingsStore
import ai.neurint.agent.tools.Toolbox
import ai.neurint.agent.ui.Documents
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class App : Application() {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

  val session: Session by lazy {
    val dir = File(noBackupFilesDir, "chats")
    val files = ChatFiles(dir) { ChatFiles.deviceKey(File(noBackupFilesDir, "key")) }
    lateinit var session: Session
    val settings = SettingsStore(getSharedPreferences("settings", Context.MODE_PRIVATE))
    val tools = Toolbox(this, files, { settings.current.value }) { session.onScreen }
    val models = Models(this, scope)
    session = Session(
      scope, settings, models, files,
      toolbox = tools::of, stateDir = File(noBackupFilesDir, "instructions"),
      cannotRun = { if (ThisPhone.read(this).runsEngine) null else ThisPhone.TOO_OLD },
      onReply = { if (it) ReplyService.start(this) else ReplyService.stop() },
      warm = Documents::warm, onQuestion = { ReplyService.question(this) },
    )
    session
  }
}
