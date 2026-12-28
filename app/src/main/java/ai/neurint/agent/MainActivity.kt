package ai.neurint.agent

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import ai.neurint.agent.data.Content
import ai.neurint.agent.data.Pictures
import ai.neurint.agent.data.Reader
import java.io.File
import ai.neurint.agent.ui.Main

fun add(session: Session, context: Context, uri: Uri) { val name = Reader.name(context, uri); session.attach(name) { Reader.read(context, uri, name) } }

/** The camera app puts its photo into a file that is deleted as soon as it has been read. */
object Camera {
  private fun file(context: Context) = File(context.cacheDir, "camera/photo.jpg")
  fun target(context: Context): Uri = FileProvider.getUriForFile(context, context.packageName + ".camera", file(context).also { it.parentFile!!.mkdirs(); it.delete() })
  fun add(session: Session, context: Context) = session.attach("Photo") { try { Content("", listOf(Pictures.read("Photo", file(context).readBytes()))) } finally { clear(context) } }
  fun clear(context: Context) { file(context).delete() }
}

class MainActivity : ComponentActivity() {
  private val session get() = (application as App).session
  private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

  override fun onCreate(state: Bundle?) {
    super.onCreate(state)
    enableEdgeToEdge()
    if (!started) { started = true; session.start(state?.getString(CHAT)) } // the chat that was open when Android closed the app
    if (state == null) take(intent)
    setContent { Main(session, onFirstSend = ::notifications) }
  }

  override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); take(intent) }

  /** Files or text shared from another app. */
  private fun take(intent: Intent) {
    val many = intent.action == Intent.ACTION_SEND_MULTIPLE
    if (!many && intent.action != Intent.ACTION_SEND) return
    val files = if (many) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java).orEmpty() else listOfNotNull(intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
    session.share(intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty())
    files.take(20).forEach { add(session, applicationContext, it) }
  }

  // Asked when it first makes sense: the reply goes on in the background and shows there.
  private fun notifications() {
    if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
  }

  override fun onSaveInstanceState(out: Bundle) {
    super.onSaveInstanceState(out)
    session.shown.value.chat.takeIf { it.messages.isNotEmpty() || session.shown.value.loading }?.let { out.putString(CHAT, it.id) }
  }

  override fun onStart() { super.onStart(); session.entered(); ReplyService.answered(this) }
  override fun onStop() { super.onStop(); if (!isChangingConfigurations) session.left() }

  private companion object {
    const val CHAT = "chat"
    var started = false
  }
}
