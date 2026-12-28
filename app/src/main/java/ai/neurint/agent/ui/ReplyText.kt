package ai.neurint.agent.ui

import android.util.LruCache
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import com.hrm.latex.renderer.model.LatexConfig
import com.hrm.latex.renderer.model.LatexTheme
import com.hrm.markdown.parser.MarkdownParserConfig
import com.hrm.markdown.parser.ast.Document
import com.hrm.markdown.renderer.Markdown
import com.hrm.markdown.renderer.MarkdownComponents
import com.hrm.markdown.renderer.MarkdownDefaults
import com.hrm.markdown.renderer.MarkdownSoftBreakPolicy
import ai.neurint.agent.data.Chat
import ai.neurint.agent.data.Part

/** Finished texts, ready to draw. Filled in the background when a chat is opened, so that scrolling never waits for it. */
object Documents {
  private val ready = LruCache<String, Document>(200)
  private fun parse(text: String): Document = MarkdownParserConfig.Default.newParser().parse(normalizeMath(text))
  fun of(text: String): Document = ready[text] ?: parse(text).also { ready.put(text, it) }

  fun warm(chat: Chat) = chat.messages.takeLast(60).filter { !it.fromUser }.forEach { m -> m.parts.forEach { if (it is Part.Text && it.text.isNotBlank()) of(it.text) } }
}

// Replies must not make the app fetch anything from the web: show an image's description instead of loading it.
private val offline = MarkdownComponents(image = { data, modifier -> Text(data.altText.ifEmpty { data.url }, modifier) })

/** A reply's text with formatting and typeset maths. [seenLive] stays true for a text that was seen being written: switching then would draw it all again. */
@Composable
fun ReplyText(text: String, writing: Boolean, seenLive: Boolean, modifier: Modifier = Modifier) {
  val type = MaterialTheme.typography
  val color = MaterialTheme.colorScheme.onSurface
  val colors = MarkdownDefaults.material3Colors().copy(text = color, heading = color, listBullet = color, link = MaterialTheme.colorScheme.primary)
  val typography = MarkdownDefaults.typography().copy(
    h1 = type.titleLarge.copy(fontWeight = FontWeight.Bold), h2 = type.titleLarge.copy(fontWeight = FontWeight.Bold),
    h3 = type.titleMedium.copy(fontWeight = FontWeight.Bold), h4 = type.titleMedium, text = type.bodyLarge)
  val latex = remember(type, color) { LatexConfig(fontSize = type.bodyLarge.fontSize * 1.1f, theme = LatexTheme.light(color = color)) }
  if (seenLive) Markdown(
    markdown = remember(text, writing) { normalizeMath(text, writing) }, modifier = modifier, colors = colors, typography = typography, latexConfig = latex,
    softBreakPolicy = MarkdownSoftBreakPolicy.LineBreak, enableScroll = false, isStreaming = writing, components = offline, parserConfig = MarkdownParserConfig.LlmStreaming)
  else Markdown(
    document = remember(text) { Documents.of(text) }, modifier = modifier, colors = colors, typography = typography, latexConfig = latex,
    softBreakPolicy = MarkdownSoftBreakPolicy.LineBreak, enableScroll = false, components = offline)
}
