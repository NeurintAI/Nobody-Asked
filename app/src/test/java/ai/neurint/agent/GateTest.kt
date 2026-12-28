package ai.neurint.agent

import ai.neurint.agent.data.*
import ai.neurint.agent.tools.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class GateTest {
  private var settings = Settings()
  private val log = linkedMapOf<String, Action>()
  private val asked = mutableListOf<Request>()
  private var answer: (Request) -> Answer = { Answer.Once }
  private var ran = 0
  private val gate = Gate({ settings }, { log[it.id] = it }, { asked += it; answer(it) }, { r -> settings = settings.copy(rules = settings.rules + r) })

  private inner class Fake(val p: Permission, val target: String = "", val send: Boolean = false) : Tool("fake", "", emptyList(), Kind.PHONE, p) {
    override fun title(call: Call) = "do it"
    override fun target(call: Call) = target
    override fun scopes(call: Call) = if (target.isEmpty()) emptyList() else listOf("on $target" to target)
    override fun sends(call: Call) = if (send) Sends("example.org", "words") else null
    override fun run(call: Call, permit: Permit): JsonObject { ran++; assertEquals("logged before it runs", "Started", log.values.last().outcome); return buildJsonObject { put("ok", "yes") } }
  }
  private fun use(tool: Tool, from: Asker = Asker("c1")) = runBlocking { gate.use(tool, Call("fake", emptyMap()), from) }

  @Test fun everythingAsksAtFirst() {
    for (p in Permission.entries) assertEquals(p.name, if (p == Permission.WORKSPACE) Level.ALLOW else Level.ASK, Settings().level(p))
    for (p in Permission.entries - Permission.WORKSPACE) use(Fake(p, "x"))
    assertEquals(Permission.entries.size - 1, asked.size)
    answer = { Answer.No }; ran = 0
    val o = use(Fake(Permission.SEARCH, send = true))
    assertTrue(o.result.failed && ran == 0); assertEquals("You refused", log.values.last().by); assertEquals("", log.values.last().sent)
  }

  @Test fun offMeansOff() {
    settings = Settings(levels = mapOf(Permission.SEARCH to Level.OFF), rules = listOf(Rule(Permission.SEARCH, level = Level.ALLOW)))
    assertTrue(use(Fake(Permission.SEARCH)).result.failed); assertEquals(0, ran); assertTrue(asked.isEmpty())
    assertEquals("refusals are logged too", "Not done", log.values.single().outcome)
    assertFalse(Fake(Permission.SEARCH).offered(settings))
    // Switched off while the question was open
    settings = Settings(); answer = { settings = Settings(levels = mapOf(Permission.APP to Level.OFF)); Answer.Once }
    assertTrue(use(Fake(Permission.APP, "Maps")).result.failed); assertEquals(0, ran)
  }

  @Test fun agentsCannotActOrWrite() {
    settings = Settings(levels = Permission.entries.associateWith { Level.ALLOW })
    val agent = Asker("c1", agent = "a task")
    val may = Permission.entries.filter { !use(Fake(it, "x"), agent).result.failed }
    assertEquals(listOf(Permission.SEARCH, Permission.PAGE, Permission.READ), may)
    assertTrue(asked.isEmpty())
  }

  @Test fun rulesHaveAScope() {
    fun page(site: String, chat: String = "c1") = settings.decide(Permission.PAGE, site, chat)
    settings = Settings(rules = listOf(Rule(Permission.PAGE, "wikipedia.org", Level.ALLOW), Rule(Permission.PAGE, "b.org", Level.ALLOW, "c1"),
      Rule(Permission.READ, "Docs", Level.ALLOW), Rule(Permission.READ, "Docs/Bank", Level.OFF), Rule(Permission.READ, "Docs/Work", Level.ASK)))
    assertEquals(Level.ALLOW, page("wikipedia.org")); assertEquals(Level.ALLOW, page("en.wikipedia.org"))
    assertEquals(Level.ASK, page("evilwikipedia.org")); assertEquals(Level.ASK, page("wikipedia.org.evil.com"))
    assertEquals(Level.ALLOW, page("b.org")); assertEquals(Level.ASK, page("b.org", "c2"))
    fun read(p: String) = settings.decide(Permission.READ, p, "c1")
    assertEquals(listOf(Level.ALLOW, Level.ALLOW, Level.ASK, Level.OFF, Level.OFF, Level.ASK, Level.ASK), listOf("Docs", "Docs/a/b.txt", "Docs2/a", "Docs/Bank", "Docs/Bank/x", "Docs/Work/y", "Other").map(::read))
    assertEquals("reading does not allow writing", Level.ASK, settings.decide(Permission.WRITE, "Docs/a", "c1"))
    assertEquals("en.wikipedia.org", Rule.scope(Permission.PAGE, " HTTPS://en.Wikipedia.org:443/wiki/A?b")); assertEquals("Docs/a", Rule.scope(Permission.READ, "/Docs//a/"))
  }

  @Test fun aRuleFromTheQuestionIsKept() {
    answer = { r -> Answer.Always(r.rules.first { it.first == "Always on a.org" }.second) }
    use(Fake(Permission.PAGE, "a.org")); use(Fake(Permission.PAGE, "a.org")); assertEquals(1, asked.size)
    use(Fake(Permission.PAGE, "b.org").also { answer = { Answer.Once } }); assertEquals(2, asked.size)
  }

  @Test fun asksAgainWhenDataMeets() {
    settings = Settings(levels = Permission.entries.associateWith { Level.ALLOW })
    use(Fake(Permission.SEARCH, send = true)); assertTrue(asked.isEmpty())
    use(Fake(Permission.SEARCH, send = true), Asker("c1", personal = true)); assertNotNull(asked.single().warning); assertTrue(asked.single().rules.isEmpty())
    use(Fake(Permission.MESSAGE), Asker("c1", web = true)); assertEquals(2, asked.size)
    use(Fake(Permission.WRITE, "x"), Asker("c1", web = true)); assertEquals(3, asked.size)
    settings = settings.copy(careful = false); use(Fake(Permission.MESSAGE), Asker("c1", web = true)); assertEquals(3, asked.size)
  }

  @Test fun withoutALogNothingRuns() {
    settings = Settings(levels = mapOf(Permission.TIMER to Level.ALLOW))
    val broken = Gate({ settings }, { error("disk full") }, { Answer.Once }, {})
    assertThrows(IllegalStateException::class.java) { runBlocking { broken.use(Fake(Permission.TIMER), Call("fake", emptyMap()), Asker("c")) } }
    assertEquals(0, ran)
  }
}
