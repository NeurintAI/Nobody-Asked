package ai.neurint.agent.tools

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.AlarmClock
import android.provider.CalendarContract
import ai.neurint.agent.data.Kind
import ai.neurint.agent.data.Permission
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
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
        Action(Permission.TIMER, "set_timer", "Starts a timer.", listOf(Param("minutes", "Length in minutes, such as 5 or 0.5"), Param("label", "What it is for", false)),
            { "Set a timer for ${it["minutes"]} min" + named(it["label"]) },
            { call ->
                val seconds = Math.round((call["minutes"].toDoubleOrNull() ?: error("minutes must be a number")) * 60).toInt()
                require(seconds in 1..86_400) { "a timer can be 1 second to 24 hours long" }
                open(Intent(AlarmClock.ACTION_SET_TIMER).putExtra(AlarmClock.EXTRA_LENGTH, seconds).putExtra(AlarmClock.EXTRA_MESSAGE, call["label"]).putExtra(AlarmClock.EXTRA_SKIP_UI, true), "The timer is running.")
            }),
        Action(Permission.ALARM, "set_alarm", "Sets an alarm for the next time the clock shows this time.", listOf(Param("time", "24-hour time, such as 07:30"), Param("label", "What it is for", false)),
            { "Set an alarm for ${it["time"]}" + named(it["label"]) },
            { call ->
                val (hour, minute) = Regex("^(\\d{1,2}):(\\d{2})$").find(call["time"])?.destructured?.let { (h, m) -> h.toInt() to m.toInt() } ?: error("time must look like 07:30")
                require(hour < 24 && minute < 60) { "there is no such time" }
                open(Intent(AlarmClock.ACTION_SET_ALARM).putExtra(AlarmClock.EXTRA_HOUR, hour).putExtra(AlarmClock.EXTRA_MINUTES, minute).putExtra(AlarmClock.EXTRA_MESSAGE, call["label"]).putExtra(AlarmClock.EXTRA_SKIP_UI, true), "The alarm is set.")
            }),
        Action(Permission.MESSAGE, "write_message", "Opens a text message or email with everything filled in. The user sends it.",
            listOf(Param("type", "sms or email"), Param("to", "Phone number or email address; leave empty if unknown", false), Param("subject", "For an email", false), Param("text", "The message")),
            { "Open ${if (it["type"].equals("email", true)) "an email" else "a text message"}" + (if (it["to"].isEmpty()) "" else " to ${it["to"]}") },
            { call ->
                val intent = if (call["type"].equals("email", true)) Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:" + Uri.encode(call["to"], "@,")))
                    .putExtra(Intent.EXTRA_SUBJECT, call["subject"]).putExtra(Intent.EXTRA_TEXT, call["text"])
                else Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + Uri.encode(call["to"], "+,"))).putExtra("sms_body", call["text"])
                open(intent, "The message is open and not sent yet. The user has to send it.")
            }),
        Action(Permission.EVENT, "add_event", "Opens a new calendar event with everything filled in. The user saves it.",
            listOf(Param("title", "Name of the event"), Param("start", "Such as 2027-01-31T15:00"), Param("end", "The same form", false), Param("place", "Where", false)),
            { "Add “${it["title"]}” on ${date(it["start"])}" },
            { call ->
                val start = millis(call["start"])
                val intent = Intent(Intent.ACTION_INSERT, CalendarContract.Events.CONTENT_URI).putExtra(CalendarContract.Events.TITLE, call["title"])
                    .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, start).putExtra(CalendarContract.EXTRA_EVENT_END_TIME, if (call["end"].isEmpty()) start + 3_600_000 else millis(call["end"]))
                    .putExtra(CalendarContract.Events.EVENT_LOCATION, call["place"])
                open(intent, "The event is open and not saved yet. The user has to save it.")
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

    private fun named(label: String) = if (label.isEmpty()) "" else " (“$label”)"
    private fun time(text: String) = LocalDateTime.parse(if ('T' in text || ' ' in text) text.replace(' ', 'T').take(19) else text + "T09:00")
    private fun millis(text: String) = runCatching { time(text) }.getOrElse { error("times must look like 2027-01-31T15:00") }.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    private fun date(text: String) = runCatching { time(text).format(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)) }.getOrDefault(text)
}
