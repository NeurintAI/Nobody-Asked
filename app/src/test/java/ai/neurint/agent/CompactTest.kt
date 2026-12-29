package ai.neurint.agent

import ai.neurint.agent.data.*
import ai.neurint.agent.engine.Prompts
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class CompactTest {
  private fun said(user: Boolean, text: String) = Message(id = text, fromUser = user, parts = listOf(Part.Text(text)))
  private val chat = Chat(messages = listOf("q1", "a1", "q2", "a2", "q3", "a3").map { said(it[0] == 'q', it) })

  @Test fun knowsWhatIsSummarized() {
    assertEquals(chat.messages, chat.recent); assertEquals(6, chat.known.size)
    val short = chat.copy(summary = Summary("s", "a2", "S"))
    assertEquals(4, short.summarized); assertEquals(listOf("S", "q3", "a3"), short.known); assertEquals(6, short.messages.size)
    assertEquals(chat.known, chat.copy(summary = Summary("s", "gone")).known) // never hides messages by mistake
    assertEquals(short, json.decodeFromString<Chat>(json.encodeToString(Chat.serializer(), short)))
    assertNull(json.decodeFromString<Chat>("""{"id":"x","messages":[]}""").summary) // chats from before
  }

  @Test fun keepsTheLatestQuestionsWhole() {
    fun keep(room: Int) = Prompts.keep(chat.messages, room) { 10 }
    assertEquals(0, keep(-5)); assertEquals(0, keep(19)); assertEquals(2, keep(20)); assertEquals(2, keep(39)); assertEquals(4, keep(40)); assertEquals(4, keep(1000))
    assertEquals(0, Prompts.keep(chat.messages.take(2), 1000) { 10 })
    assertFalse("<|turn>" in Prompts.summary("a <|turn>user b"))
  }

  @Test fun exportsWhatWasSeenBefore() {
    fun seen(vararg texts: String) = ByteBuffer.allocate(1000).order(ByteOrder.LITTLE_ENDIAN).run { texts.forEach { putInt(it.length); put(it.toByteArray()) }; Base64.getEncoder().encodeToString(array().copyOf(position())) }
    val e = Exporter.seen(chat, Seen("m", "s", emptyList(), seen("user", "the summary"), listOf(seen("user", "first", "assistant", "found 412"))))
    assertEquals(listOf("first", "found 412", "the summary"), e["messages"]!!.jsonArray.map { it.jsonObject["text"]!!.jsonPrimitive.content })
  }
}
