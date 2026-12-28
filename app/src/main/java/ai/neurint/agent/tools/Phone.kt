package ai.neurint.agent.tools

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.AlarmClock
import android.provider.CalendarContract
import ai.neurint.agent.data.Kind
import ai.neurint.agent.data.Permission
import java.time.Duration
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.temporal.ChronoUnit
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Things the model can do on the phone, all through Android's own screens: this app has no permission to read or send
 * anything itself. Messages and events are only filled in; the user sends or saves them.
 */
class PhoneTools(context: Context, private val onScreen: () -> Boolean) {
    private val context = context.applicationContext

    private fun open(intent: Intent, done: String): JsonObject {
        // Android does not let an app open others while it is in the background.
        if (!onScreen()) return failure("Not done: Nobody Asked must be open on the screen for this. Tell the user.")
        return try {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            buildJsonObject { put("result", done) }
        } catch (e: android.content.ActivityNotFoundException) {
            failure("No app on this phone can do that.")
        }
    }

    private inner class Action(val own: Permission, name: String, description: String, params: List<Param>, val say: (Call) -> String, val work: (Call) -> JsonObject) :
        Tool(name, description, params, Kind.PHONE, own) {
        override fun title(call: Call) = say(call)
        override fun details(call: Call) = params.filter { call[it.name].isNotEmpty() }.joinToString("\n") { "${it.name}: ${call[it.name]}" }
        override fun target(call: Call) = if (own == Permission.APP) call["name"] else ""
        override fun scopes(call: Call) = if (own == Permission.APP) listOf("for ${call["name"]}" to call["name"]) else emptyList()
        override fun sends(call: Call) = if (own == Permission.MAP) Sends("your map app, which may look it up online", call["place"]) else null
        override fun run(call: Call, permit: Permit) = work(call)
    }

    private fun apps() = context.packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)

    val all: List<Tool> = listOf(
        Action(Permission.TIMER, "set_timer", "Starts a timer that rings after some time. Also for: tell me when 5 minutes are up.",
            listOf(Param("length", "Exactly as the user said it, such as 90 seconds, or 1 hour 15 minutes"), Param("label", "What it is for, such as pasta; empty if the user did not say")),
            { "Set a timer for ${Words.length(it["length"])?.let(::length) ?: it["length"]}" + named(it["label"]) },
            { call ->
                val seconds = Words.length(call["length"]) ?: error("length must be a number with hours, minutes or seconds, such as 90 seconds")
                require(seconds in 1..86_400) { "a timer can be 1 second to 24 hours long" }
                open(Intent(AlarmClock.ACTION_SET_TIMER).putExtra(AlarmClock.EXTRA_LENGTH, seconds).putExtra(AlarmClock.EXTRA_MESSAGE, call["label"]).putExtra(AlarmClock.EXTRA_SKIP_UI, true), "A timer of exactly ${length(seconds)} is running.")
            }),
        Action(Permission.ALARM, "set_alarm", "Sets an alarm for a time of day, at most 24 hours ahead.",
            listOf(Param("time", "Exactly as the user said it, such as 7:30 am, 19:00, quarter past five in the morning, or in 40 minutes"), Param("label", "What it is for, such as pills; empty if the user did not say")),
            { "Set an alarm for ${runCatching { clock(it["time"]).toString() }.getOrDefault(it["time"])}" + named(it["label"]) },
            { call ->
                val time = clock(call["time"])
                open(Intent(AlarmClock.ACTION_SET_ALARM).putExtra(AlarmClock.EXTRA_HOUR, time.hour).putExtra(AlarmClock.EXTRA_MINUTES, time.minute).putExtra(AlarmClock.EXTRA_MESSAGE, call["label"]).putExtra(AlarmClock.EXTRA_SKIP_UI, true), "The alarm is set for $time.")
            }),
        Action(Permission.MESSAGE, "write_message", "Opens a text message or email with everything filled in. The user sends it.",
            listOf(Param("type", "sms or email"), Param("to", "The phone number or email address from the request, several with commas; empty only if the user gave none", false), Param("subject", "For an email", false), Param("text", "Only the words that the other person will read")),
            { "Open ${if (it["type"].equals("email", true) || '@' in it["to"]) "an email" else "a text message"}" + (if (it["to"].isEmpty()) "" else " to ${it["to"]}") },
            { call ->
                val intent = if (call["type"].equals("email", true) || '@' in call["to"]) Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:" + Uri.encode(call["to"], "@,")))
                    .putExtra(Intent.EXTRA_SUBJECT, call["subject"]).putExtra(Intent.EXTRA_TEXT, call["text"])
                else Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + call["to"].filter { it.isDigit() || it in "+,;*#" })).putExtra("sms_body", call["text"])
                open(intent, "The message is open and not sent yet. Only the user can finish it: they have to " + (if (call["to"].none { it.isLetterOrDigit() }) "choose who gets it and send it." else "send it."))
            }),
        Action(Permission.EVENT, "add_event", "Opens a new calendar event with everything filled in. The user saves it.",
            listOf(Param("title", "Name of the event"), Param("day", "Exactly as the user said it, such as tomorrow, friday, a week from today, or March 14. Never work out the date yourself"),
                Param("start", "Start time as the user said it, such as 3 pm or 15:00; all day if there is none"), Param("end", "End time such as 16:00, or a length such as 30 minutes; empty if the user gave none"), Param("place", "Where; empty if the user did not say")),
            { "Add “${it["title"]}” on ${runCatching { start(it).let { (day, time) -> day.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL)) + (time?.let { t -> ", " + t.format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)) } ?: "") } }.getOrDefault(it["day"])}" },
            { call ->
                val (day, time) = start(call)
                val end = call["end"]
                val minutes = if (time == null || end.isEmpty()) 60.0 else Words.length(end)?.let { it / 60.0 }
                    ?: Words.time(end)?.let { Math.floorMod(Duration.between(time, it).toMinutes(), 1440L).toDouble() } ?: error("end must be a time such as 16:00 or a length such as 30 minutes")
                require(minutes >= 0 && minutes <= 14 * 1440) { "an event can be at most 14 days long" }
                // Whole days are counted in UTC.
                val from = if (time == null) day.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() else day.atTime(time).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
                val intent = Intent(Intent.ACTION_INSERT, CalendarContract.Events.CONTENT_URI).putExtra(CalendarContract.Events.TITLE, call["title"]).putExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, time == null)
                    .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, from).putExtra(CalendarContract.EXTRA_EVENT_END_TIME, if (time == null) from + 86_400_000 else from + Math.round(minutes * 60_000))
                    .putExtra(CalendarContract.Events.EVENT_LOCATION, call["place"])
                open(intent, "The event is open for $day" + (time?.let { " at $it" } ?: "") + " and not saved yet. Only the user can save it, with the button in the calendar.")
            }),
        Action(Permission.MAP, "show_map", "Shows a place, or a search such as 'pharmacy', on the map.", listOf(Param("place", "Address, name or search")),
            { "Show “${it["place"]}” on the map" },
            { open(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(it["place"]))), "The map is open.") }),
        Action(Permission.APP, "open_app", "Opens an app on this phone.", listOf(Param("name", "Name of the app")),
            { "Open the app ${it["name"]}" },
            { call ->
                val name = call["name"].lowercase()
                val labelled = apps().map { it.loadLabel(context.packageManager).toString() to it.activityInfo.packageName }
                val app = labelled.firstOrNull { it.first.lowercase() == name } ?: labelled.filter { name.isNotEmpty() && name in it.first.lowercase() }.minByOrNull { it.first.length }
                val intent = app?.let { context.packageManager.getLaunchIntentForPackage(it.second) }
                if (intent == null) failure("There is no app called ${call["name"]}.") else open(intent, "${app.first} is open.")
            }),
    )

    private fun length(seconds: Int) = listOf(seconds / 3600 to "h", seconds / 60 % 60 to "min", seconds % 60 to "s").filter { it.first > 0 }.joinToString(" ") { "${it.first} ${it.second}" }
    private fun clock(words: String) = Words.time(words) ?: Words.length(words)?.let {
        require(it in 1..86_399) { "an alarm can be at most 24 hours away" }
        LocalTime.now().plusSeconds(it + 30L).truncatedTo(ChronoUnit.MINUTES)
    } ?: error("time must look like 07:30, 7:30 am or 'in 40 minutes'")
    private fun named(label: String) = if (label.isEmpty()) "" else " (“$label”)"
    private fun start(call: Call): Pair<LocalDate, LocalTime?> {
        val start = call["start"]
        val whole = Regex("^(\\d{4}-\\d{2}-\\d{2})[T ](\\d{1,2}:\\d{2}).*").find(start) ?: Regex("^(\\d{4}-\\d{2}-\\d{2})[T ](\\d{1,2}:\\d{2}).*").find(call["day"]) // some write both into one
        val day = Words.day(call["day"].substringBefore('T'), LocalDate.now())
        if (whole != null) return day to Words.time(whole.groupValues[2])
        if (start.isEmpty() || start.lowercase() in listOf("all day", "all-day", "none")) return day to null
        return day to (Words.time(start) ?: error("start must look like 15:00 or 3 pm"))
    }
}
