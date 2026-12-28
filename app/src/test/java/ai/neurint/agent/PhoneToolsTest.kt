package ai.neurint.agent

import ai.neurint.agent.data.*
import ai.neurint.agent.tools.*
import android.content.Intent
import android.provider.AlarmClock
import android.provider.CalendarContract
import java.time.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class PhoneToolsTest {
  private val app = RuntimeEnvironment.getApplication()
  private val tools = PhoneTools(app) { true }.all.associateBy { it.name }
  private val gate = Gate({ Settings(levels = Permission.entries.associateWith { Level.ALLOW }) }, {}, { Answer.No }, {})
  private fun title(name: String, vararg args: Pair<String, String>) = tools[name]!!.title(Call(name, mapOf(*args)))
  private fun run(name: String, vararg args: Pair<String, String>): Pair<Intent, String> {
    while (shadowOf(app).nextStartedActivity != null) Unit
    val r = runBlocking { gate.use(tools[name]!!, Call(name, mapOf(*args)), Asker("chat")) }.result
    return shadowOf(app).nextStartedActivity to r.toString()
  }

  @Test fun lengths() {
    val known = mapOf("90 seconds" to 90, "1 hour 15 minutes" to 4500, "2.5 minutes" to 150, "two and a half minutes" to 150, "2 and a half hours" to 9000, "an hour and a half" to 5400, "half an hour" to 1800, "1h 5m" to 3900,
      "ten minutes" to 600, "quarter of an hour" to 900, "in 40 minutes" to 2400, "two hours from now" to 7200, "45s" to 45, "1 hour and 30 seconds" to 3630, "00:07:00" to 420, "now + 40 minutes" to 2400)
    known.forEach { (w, s) -> assertEquals(w, s, Words.length(w)) }
    for (w in listOf("", "10", "soon", "3 pm", "5 miles", "10 minutes before 6")) assertNull(w, Words.length(w))
  }

  @Test fun times() {
    val known = mapOf("07:30" to "07:30", "7:30 am" to "07:30", "7pm" to "19:00", "7 p.m." to "19:00", "19:00" to "19:00", "noon" to "12:00", "12 am" to "00:00", "12 pm" to "12:00", "quarter past five in the morning" to "05:15", "a quarter to 6 pm" to "17:45",
      "half past 8 am" to "08:30", "ten past nine" to "09:10", "6:45 tomorrow morning" to "06:45", "at 6 in the evening" to "18:00", "8:00 PM" to "20:00", "eight o'clock in the morning" to "08:00", "quarter to one pm" to "12:45")
    known.forEach { (w, t) -> assertEquals(w, t, Words.time(w).toString()) }
    for (w in listOf("", "7", "25:00", "in 40 minutes", "early", "10:75")) assertNull(w, Words.time(w))
  }

  @Test fun timers() {
    assertEquals(90, run("set_timer", "length" to "90 seconds").first.getIntExtra(AlarmClock.EXTRA_LENGTH, 0))
    assertTrue("1 min 30 s" in run("set_timer", "length" to "90 seconds").second); assertEquals("Set a timer for 1 min 30 s (“eggs”)", title("set_timer", "length" to "90 seconds", "label" to "eggs"))
    assertTrue(run("set_timer", "length" to "10").first == null)
  }

  @Test fun alarms() {
    val a = run("set_alarm", "time" to "7:05").first; assertEquals(7 to 5, a.getIntExtra(AlarmClock.EXTRA_HOUR, 0) to a.getIntExtra(AlarmClock.EXTRA_MINUTES, 0))
    val b = run("set_alarm", "time" to "in 40 minutes").first; val got = LocalTime.of(b.getIntExtra(AlarmClock.EXTRA_HOUR, 0), b.getIntExtra(AlarmClock.EXTRA_MINUTES, 0))
    assertTrue(Duration.between(LocalTime.now(), got).toMinutes().let { Math.floorMod(it, 1440L) } in 38..41)
    assertTrue(run("set_alarm", "time" to "25:00").first == null)
  }

  @Test fun days() {
    val sunday = LocalDate.of(2026, 12, 27)
    fun day(s: String) = Words.day(s, sunday).toString()
    assertEquals("2026-12-28", day("tomorrow")); assertEquals("2026-12-29", day("the day after tomorrow")); assertEquals("2026-12-30", day("next Wednesday")); assertEquals("2027-01-03", day("Sunday"))
    assertEquals("2027-01-03", day("in 7 days")); assertEquals("2027-01-10", day("in two weeks")); assertEquals("2027-03-14", day("2027-03-14")); assertEquals("2027-03-14", day("March 14, 2027")); assertEquals("2026-12-30", day("next Wednesday, December 30")); assertEquals("2027-01-20", day("20th of January")); assertEquals("2027-09-02", day("Sept 2"))
    assertTrue(runCatching { day("2026-01-20") }.isFailure); assertTrue(runCatching { day("February 30") }.isFailure); assertTrue(runCatching { day("soon") }.isFailure)
  }

  @Test fun events() {
    val tomorrow = LocalDate.now().plusDays(1)
    fun at(ms: Long) = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalDateTime()
    val e = run("add_event", "title" to "Gym", "day" to "tomorrow", "start" to "5 pm", "end" to "30 minutes").first
    assertEquals(tomorrow.atTime(17, 0), at(e.getLongExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, 0))); assertEquals(tomorrow.atTime(17, 30), at(e.getLongExtra(CalendarContract.EXTRA_EVENT_END_TIME, 0)))
    val l = run("add_event", "title" to "Lunch", "day" to "tomorrow", "start" to "12:30", "end" to "13:45").first; assertEquals(tomorrow.atTime(13, 45), at(l.getLongExtra(CalendarContract.EXTRA_EVENT_END_TIME, 0)))
    assertTrue(run("add_event", "title" to "Trip", "day" to "tomorrow", "start" to "all day").first.getBooleanExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, false))
  }

  @Test fun messages() {
    assertEquals("smsto:+15550199", run("write_message", "type" to "sms", "to" to "+1 555-0199", "text" to "x").first.data.toString())
    assertEquals("mailto", run("write_message", "type" to "sms", "to" to "a@example.org", "text" to "x").first.data!!.scheme)
    assertTrue("choose who" in run("write_message", "type" to "sms", "text" to "x").second)
  }
}
