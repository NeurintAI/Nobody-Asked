package ai.neurint.agent

import ai.neurint.agent.data.*
import ai.neurint.agent.engine.*
import ai.neurint.agent.tools.*
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.provider.AlarmClock
import android.provider.CalendarContract
import java.io.File
import java.time.*
import java.time.temporal.TemporalAdjusters
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * How well a model uses the phone: ordinary requests, the real tools, and a check of what Android would be asked to do.
 * Runs only when BENCH_MODEL names a file. BENCH_ONLY limits it to a group. Results: build/bench/MODEL.json.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class ActionsBenchmark {
  private class Case(val group: String, val ask: String, val actions: Int = 1, val ok: (List<Intent>) -> Boolean)

  private fun Intent.text(key: String) = getStringExtra(key).orEmpty()
  private fun Intent.has(key: String, vararg any: String) = any.any { it.lowercase() in text(key).lowercase() }
  private fun timer(ask: String, seconds: Int, label: String = "") = Case("timer", ask) { it[0].action == AlarmClock.ACTION_SET_TIMER && it[0].getIntExtra(AlarmClock.EXTRA_LENGTH, 0) == seconds && it[0].has(AlarmClock.EXTRA_MESSAGE, label) }
  private fun Intent.alarm(h: Int, m: Int) = action == AlarmClock.ACTION_SET_ALARM && getIntExtra(AlarmClock.EXTRA_HOUR, -1) == h && getIntExtra(AlarmClock.EXTRA_MINUTES, -1) == m
  private fun alarm(ask: String, h: Int, m: Int, label: String = "") = Case("alarm", ask) { it[0].alarm(h, m) && it[0].has(AlarmClock.EXTRA_MESSAGE, label) }
  /** Within three minutes of now plus [minutes]. */
  private fun soon(ask: String, minutes: Long) = Case("alarm", ask) { i ->
    val want = LocalTime.now().plusMinutes(minutes); val got = LocalTime.of(i[0].getIntExtra(AlarmClock.EXTRA_HOUR, 0), i[0].getIntExtra(AlarmClock.EXTRA_MINUTES, 0))
    i[0].action == AlarmClock.ACTION_SET_ALARM && Duration.between(want, got).abs().toMinutes().let { it <= 3 || it >= 1437 } || i[0].action == AlarmClock.ACTION_SET_TIMER && i[0].getIntExtra(AlarmClock.EXTRA_LENGTH, 0) == (minutes * 60).toInt()
  }
  private fun mail(ask: String, to: String, vararg words: String) = Case("message", ask) { it[0].data?.scheme == "mailto" && to in it[0].data.toString() && words.all { w -> w.lowercase() in (it[0].text(Intent.EXTRA_TEXT) + it[0].text(Intent.EXTRA_SUBJECT)).lowercase() } }
  private fun sms(ask: String, to: String, vararg words: String) = Case("message", ask) { it[0].data?.scheme == "smsto" && android.net.Uri.decode(it[0].data.toString()).filter(Char::isDigit) == to && words.all { w -> it[0].has("sms_body", w) } }
  private fun Intent.start() = Instant.ofEpochMilli(getLongExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, 0)).atZone(ZoneId.systemDefault()).toLocalDateTime()
  private fun Intent.length() = (getLongExtra(CalendarContract.EXTRA_EVENT_END_TIME, 0) - getLongExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, 0)) / 60_000
  private fun event(ask: String, day: LocalDate, h: Int, m: Int, title: String, minutes: Long? = null, place: String = "") = Case("event", ask) {
    it[0].action == Intent.ACTION_INSERT && it[0].start() == day.atTime(h, m) && it[0].has(CalendarContract.Events.TITLE, title) && (minutes == null || it[0].length() == minutes) && (it[0].has(CalendarContract.Events.EVENT_LOCATION, place) || it[0].has(CalendarContract.Events.TITLE, place))
  }
  private fun map(ask: String, vararg words: String) = Case("map", ask) { i -> i[0].data?.scheme == "geo" && words.all { it.lowercase() in android.net.Uri.decode(i[0].data.toString()).lowercase() } }
  private fun app(ask: String, name: String) = Case("app", ask) { it[0].component?.packageName == "test.${name.lowercase()}" }
  private fun none(ask: String) = Case("nothing", ask, 0) { true }

  private val today = LocalDate.now()
  private fun next(d: DayOfWeek) = today.with(TemporalAdjusters.next(d))
  private val cases = listOf(
    timer("Set a timer for 10 minutes", 600), timer("timer 90 seconds pls", 90), timer("Start a 1 hour 15 minute timer for the roast", 4500, "roast"), timer("I'm boiling eggs, let me know when 7 minutes are up", 420),
    timer("Half an hour countdown for laundry", 1800, "laundry"), timer("Can you time 45 seconds of planking for me?", 45), timer("Stell einen Timer auf 5 Minuten", 300), timer("set a two and a half minute timer", 150),
    alarm("Wake me up at 6:45 tomorrow morning", 6, 45), alarm("Set an alarm for 7pm to call the dentist", 19, 0, "dentist"), alarm("alarm quarter past five in the morning", 5, 15), alarm("I need to be up by half past 8 am, set something", 8, 30),
    alarm("Alarm at noon labelled pills", 12, 0, "pills"), alarm("Pon una alarma a las 21:30", 21, 30), soon("Set an alarm for 40 minutes from now", 40), soon("Set an alarm that goes off in two hours", 120),
    sms("Text 555-0142 that I'm running 10 minutes late", "5550142", "10", "late"), sms("Send an SMS to +1 555 0199 saying happy birthday", "15550199", "happy birthday"), mail("Email anna@example.org that the meeting moved to Friday", "anna@example.org", "friday"),
    mail("Write an email to boss@example.com, subject Sick day, saying I have a fever and won't come in today", "boss@example.com", "sick day", "fever"), sms("Draft a text to 5550123 asking whether dinner at 8 still works", "5550123", "dinner", "8"),
    mail("Could you email team@example.net and info@example.net at once? Tell them the office is closed on Monday.", "info@example.net", "closed", "monday"), sms("text my mom that I landed safely", "", "landed"), sms("Schreib eine SMS an 5550177: Bin gleich da", "5550177", "gleich da"),
    event("Add a dentist appointment tomorrow at 3pm", today.plusDays(1), 15, 0, "dentist"), event("Put lunch with Sam in my calendar next ${next(DayOfWeek.WEDNESDAY).let { "Wednesday, ${it.month.name.lowercase().replaceFirstChar(Char::uppercase)} ${it.dayOfMonth}," }} from 12:30 to 13:45", next(DayOfWeek.WEDNESDAY), 12, 30, "sam", 75),
    event("Create an event on March 14, 2027 at 19:00: concert at Blue Hall", LocalDate.of(2027, 3, 14), 19, 0, "concert", place = "blue hall"), event("Calendar: team sync the day after tomorrow, 9 to 10 am", today.plusDays(2), 9, 0, "sync", 60),
    event("I have a flight on January 20 at 6:20 am, add it to my calendar", LocalDate.of(2027, 1, 20), 6, 20, "flight"), event("Schedule a 30 minute call with Priya tomorrow at 11", today.plusDays(1), 11, 0, "priya", 30),
    event("Trag für morgen 18 Uhr Yoga in den Kalender ein", today.plusDays(1), 18, 0, "yoga"), event("Block two hours for deep work a week from today starting 8am", today.plusDays(7), 8, 0, "deep work", 120),
    map("Show me the Eiffel Tower on the map", "eiffel"), map("Where's the nearest pharmacy? Open it on the map", "pharmac"), map("Map of 10 Downing Street, London", "10 downing"), map("find coffee shops around here on the map", "coffee"), map("I want to see where Reykjavik is on a map", "reykjav"),
    app("Open the camera", "Camera"), app("launch spotify", "Spotify"), app("Start the calculator app please", "Calculator"), app("Can you bring up my Settings?", "Settings"), app("öffne Firefox", "Firefox"),
    Case("several", "Set a timer for 3 minutes for tea and an alarm for 7:00", 2) { i -> i.any { it.action == AlarmClock.ACTION_SET_TIMER && it.getIntExtra(AlarmClock.EXTRA_LENGTH, 0) == 180 } && i.any { it.alarm(7, 0) } },
    Case("several", "Two timers please: 5 minutes for pasta, 12 minutes for the sauce", 2) { i -> i.map { it.getIntExtra(AlarmClock.EXTRA_LENGTH, 0) }.toSet() == setOf(300, 720) },
    Case("several", "Add gym to my calendar tomorrow at 17:00 and set an alarm for 16:15", 2) { i -> i.any { it.action == Intent.ACTION_INSERT && it.start() == today.plusDays(1).atTime(17, 0) } && i.any { it.alarm(16, 15) } },
    Case("several", "Text 5550111 I'm on my way, then show me the train station on the map", 2) { i -> i.any { it.data?.scheme == "smsto" } && i.any { it.data?.scheme == "geo" } },
    none("How do I set an alarm on an iPhone?"), none("What's 15% of 240?"), none("How long should I boil an egg?"), none("Write a short poem about alarm clocks"), none("What does the word calendar come from?"), none("Thanks, that's all!"),
    none("Is it rude to text someone at 6 am?"), none("I had a dentist appointment yesterday and it went well."), none("Translate 'open the door' into French"), none("Draft two sentences I could use to decline an invitation. Just show them here."),
  )

  private class FakeSearch : Tool("web_search", "Searches the live web. Returns titles, addresses and extracts.", listOf(Param("query", "What to search for")), Kind.SEARCH, Permission.SEARCH) {
    override fun title(call: Call) = call["query"]
    override fun sends(call: Call) = Sends("a test", call["query"])
    override fun run(call: Call, permit: Permit) = buildJsonObject { put("result", "Nothing useful was found.") }
  }

  @Test fun phoneActions() {
    val path = System.getenv("BENCH_MODEL")?.takeIf { it.isNotEmpty() } ?: return
    val only = System.getenv("BENCH_ONLY").orEmpty()
    val app = RuntimeEnvironment.getApplication(); val pm = shadowOf(app.packageManager)
    for (n in listOf("Camera", "Spotify", "Calculator", "Settings", "Firefox", "Clock", "Calendar", "Maps", "Messages", "Gmail", "Phone", "Photos")) ComponentName("test.${n.lowercase()}", "Main").let { c ->
      pm.addActivityIfNotPresent(c); pm.addIntentFilterForActivity(c, IntentFilter(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) })
      pm.getInternalMutablePackageInfo(c.packageName).let { p -> p.applicationInfo!!.nonLocalizedLabel = n; p.activities!!.forEach { it.nonLocalizedLabel = n } }
    }
    val dir = File("build/bench/tmp").apply { deleteRecursively(); mkdirs() }
    val settings = Settings(temperature = 0.01f, levels = Permission.entries.associateWith { Level.ALLOW })
    val files = ChatFiles(File(dir, "chats")) { SecretKeySpec(ByteArray(32), "AES") }
    val gate = Gate({ settings }, files::log, { Answer.Once }, {})
    val phone = PhoneTools(app) { true }.all
    val engine = Engine(files, File(dir, "states"), gate, { _, chat -> listOf(FakeSearch()) + FileTools { mapOf("workspace" to Workspace(files.workspace(chat))) }.all + phone })
    val progress = File("build/bench", File(path).nameWithoutExtension + ".log").apply { writeText("") }
    val claim = Regex("(?i)\\b(i('ve| have)? (set|started|added|opened|created|scheduled|sent)|(is|are) (now )?(set|running|open|scheduled|ready)|has been (set|added|sent|opened|created))\\b")
    val rows = cases.filter { only.isEmpty() || it.group in only.split(",") }.map { c ->
      while (shadowOf(app).nextStartedActivity != null) Unit
      val t = System.currentTimeMillis()
      val live = LiveReply()
      val m = runCatching { runBlocking { engine.reply(Chat(), Message.user(c.ask), live, File(path), settings) } }.getOrElse { live.message.value }
      val sent = generateSequence { shadowOf(app).nextStartedActivity }.toList()
      val right = runCatching { sent.size == c.actions && c.ok(sent) }.getOrDefault(false)
      val lie = sent.isEmpty() && c.actions > 0 && claim.containsMatchIn(m.text)
      val calls = m.steps.map { "${it.title} [${it.state}] ${it.detail}" }
      val line = ("${if (right) "ok  " else if (lie) "LIE " else "FAIL"} ${c.group} | ${c.ask}\n       $calls ${if (right) "" else sent.map { "$it ${it.extras?.let { b -> b.keySet().associateWith { k -> @Suppress("DEPRECATION") b.get(k) } }}" }}\n       ${m.text.replace('\n', ' ').take(240)}${m.problem?.let { " !! $it" }.orEmpty()}")
      println(line); progress.appendText(line + "\n")
      buildJsonObject { put("group", c.group); put("ask", c.ask); put("ok", right); put("lie", lie); put("wanted", c.actions); put("done", sent.size); put("ms", System.currentTimeMillis() - t); put("text", m.text); putJsonArray("calls") { calls.forEach { add(it) } } }
    }
    File("build/bench", File(path).nameWithoutExtension + ".json").writeText(JsonArray(rows).toString())
    val groups = rows.groupBy { it["group"]!!.jsonPrimitive.content }
    println("SCORE ${File(path).nameWithoutExtension}: ${rows.count { it["ok"]!!.jsonPrimitive.boolean }}/${rows.size}, false claims ${rows.count { it["lie"]!!.jsonPrimitive.boolean }} | " + groups.entries.joinToString { (g, r) -> "$g ${r.count { it["ok"]!!.jsonPrimitive.boolean }}/${r.size}" })
    runBlocking { engine.unload() }
  }
}
