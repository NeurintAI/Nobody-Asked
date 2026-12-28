package ai.neurint.agent

import ai.neurint.agent.data.*
import ai.neurint.agent.engine.*
import ai.neurint.agent.tools.*
import org.junit.Assert.*
import org.junit.Test

class ToolFormatTest {
  @Test fun readsEachFamilysCalls() {
    val want = listOf(Call("web_search", mapOf("query" to "a < b")))
    assertEquals(want, ToolFormat.MINICPM.parse("ok <function name=\"web_search\"><param name=\"query\"><![CDATA[a < b]]></param></function>"))
    assertEquals(want, ToolFormat.JSON.parse("<tool_call>\n{\"name\": \"web_search\", \"arguments\": {\"query\": \"a < b\"}}\n</tool_call>"))
    assertEquals(want, ToolFormat.XML.parse("<tool_call>\n<function=web_search>\n<parameter=query>\na < b\n</parameter>\n</function>\n</tool_call>"))
    assertTrue(ToolFormat.JSON.parse("<tool_call>{broken</tool_call>").isEmpty())
    assertEquals("Hi ", ToolFormat.JSON.visible("Hi <tool_c")); assertEquals("a <b", ToolFormat.JSON.visible("a <b"))
    assertNull(ToolFormat.of("{{ messages }}")); assertEquals(ToolFormat.MINICPM, ToolFormat.of("<|im_start|> <function name= <tool_response>"))
    assertEquals("yes", ToolFormat.clean("<think>\nhm</think>\n\nyes<|im_end|>")); assertEquals("", ToolFormat.clean("<think>still"))
  }

  @Test fun changesOnlyWhatChanged() {
    val live = LiveReply(); live.newText(); live.text("one")
    val a = live.add(Step(0, Kind.AGENT, "a")); val b = live.add(Step(0, Kind.AGENT, "b")); val s = live.add(Step(0, Kind.SEARCH, "q"), a)
    val before = live.message.value
    live.change(s) { it.finished(false) }
    val after = live.message.value
    assertSame(before.parts[0], after.parts[0]); assertSame((before.parts[1] as Part.Work).steps[1], (after.parts[1] as Part.Work).steps[1])
    assertEquals(State.DONE, (after.parts[1] as Part.Work).steps[0].steps[0].state)
    live.change(b) { it.finished(false) }
    val end = live.finish("Stopped"); assertEquals(listOf(State.FAILED, State.DONE), end.steps.map { it.state }); assertFalse(end.writing)
  }

  @Test fun sitesStaySeparate() {
    assertTrue(Web.sameSite("www.a.org", "a.org") && Web.sameSite("a.org", "en.a.org")); assertFalse(Web.sameSite("a.org", "ba.org")); assertFalse(Web.sameSite("a.org", "a.org.evil.com"))
    assertNotNull(Models.address("https://huggingface.co/x/y/blob/main/m.gguf")); assertNull(Models.address("http://a.org/m.gguf")); assertNull(Models.address("https://a.org/m.zip"))
  }
}
