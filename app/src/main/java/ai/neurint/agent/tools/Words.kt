package ai.neurint.agent.tools

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.Month
import java.time.temporal.TemporalAdjusters

/** Times and days as people say them. Worked out here because small models get them wrong. What is not clear is refused, never guessed. */
object Words {
  private val numbers = mapOf("a" to 1, "an" to 1, "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5, "six" to 6, "seven" to 7, "eight" to 8, "nine" to 9, "ten" to 10,
    "eleven" to 11, "twelve" to 12, "fifteen" to 15, "twenty" to 20, "thirty" to 30, "forty" to 40, "forty-five" to 45, "fifty" to 50, "sixty" to 60, "ninety" to 90)
  private fun digits(words: String) = Regex("[a-z]+(-five)?").replace(words) { numbers[it.value]?.toString() ?: it.value }

  /** Seconds, or null if this is not a length of time. */
  fun length(words: String): Int? {
    var w = words.trim().lowercase()
    Regex("^(\\d{1,2}):(\\d{2}):(\\d{2})$").find(w)?.destructured?.let { (h, m, s) -> return h.toInt() * 3600 + m.toInt() * 60 + s.toInt() }
    w = w.replace(Regex("half an? (hour|minute)")) { if (it.groupValues[1] == "hour") "30 minutes" else "30 seconds" }.replace(Regex("(a )?quarter of an hour|(a )?quarter hour"), "15 minutes")
    w = digits(w).replace(Regex("(\\d+)( hours?| minutes?)? and (1 )?half( hours?| minutes?)?")) { "${it.groupValues[1]}.5" + it.groupValues[2].ifEmpty { it.groupValues[4] } }
    val part = Regex("(\\d+(?:[.,]\\d+)?)\\s*-?(hours?|hrs?|h|minutes?|mins?|m|seconds?|secs?|s)(?![a-z])")
    val found = part.findAll(w).toList()
    if (found.isEmpty() || part.replace(w, "").replace(Regex("\\b(and|in|for|from|now|later|about)\\b|[ ,+.]"), "").isNotEmpty()) return null
    return Math.round(found.sumOf { m -> m.groupValues[1].replace(',', '.').toDouble() * when (m.groupValues[2][0]) { 'h' -> 3600; 'm' -> 60; else -> 1 } }).toInt()
  }

  /** A time of day. Null if it is not clear. */
  fun time(words: String): LocalTime? {
    var w = digits(words.trim().lowercase().replace("o'clock", "").replace(".m.", "m").replace(Regex("^at "), ""))
    if (w.startsWith("noon") || w.startsWith("midday")) return LocalTime.NOON
    if (w.startsWith("midnight")) return LocalTime.MIDNIGHT
    val late = Regex("\\bpm\\b|\\dpm\\b|afternoon|evening|tonight|at night").containsMatchIn(w)
    val early = Regex("\\bam\\b|\\dam\\b|morning").containsMatchIn(w)
    w = w.replace(Regex("(am|pm)\\b|in the (morning|afternoon|evening)|this (morning|afternoon|evening)|tomorrow|today|tonight|morning|afternoon|evening|at night"), "").trim(' ', ',')
    fun full(h: Int) = if (late && h in 1..11) h + 12 else if (early && h == 12) 0 else h // before counting back from it
    val (hour, minute) = Regex("^(\\d{1,2})(?:[:.h](\\d{2}))?(?::\\d{2})?$").find(w)?.destructured?.let { (h, m) -> if (m.isEmpty() && !late && !early) return null; full(h.toInt()) to (m.ifEmpty { "0" }).toInt() }
      ?: Regex("^(?:1 )?(half|quarter|\\d{1,2})(?: minutes?)? (past|after|to|before) (\\d{1,2})$").find(w)?.destructured?.let { (n, side, h) ->
        val m = when (n) { "half" -> 30; "quarter" -> 15; else -> n.toInt() }
        if (side == "past" || side == "after") full(h.toInt()) to m else (full(h.toInt()) + 23) % 24 to 60 - m
      } ?: return null
    return if (hour < 24 && minute < 60) LocalTime.of(hour, minute) else null
  }

  /** A day, or an error that tells the model what to do. */
  fun day(words: String, today: LocalDate): LocalDate {
    val w = digits(words.trim().lowercase().replace(Regex("^((on|this|next|the|coming) )+"), ""))
    if (w == "today" || w == "tonight") return today
    if (w.startsWith("tomorrow")) return today.plusDays(1)
    if (w == "day after tomorrow") return today.plusDays(2)
    if (w == "week") return today.plusWeeks(1)
    Regex("^(?:in )?(\\d{1,3}) (day|week)s?( from (today|now))?$").find(w)?.destructured?.let { (n, unit) -> return if (unit == "day") today.plusDays(n.toLong()) else today.plusWeeks(n.toLong()) }
    DayOfWeek.entries.firstOrNull { w == it.name.lowercase() || w == it.name.lowercase().take(3) }?.let { return today.with(TemporalAdjusters.next(it)) }
    fun ahead(d: LocalDate) = d.also { require(it >= today) { "$it is over, today is $today. Use the user's own words for the day" } }
    runCatching { LocalDate.parse(w) }.getOrNull()?.let { return ahead(it) }
    // March 14, 2027 or Wednesday, 30 Dec
    val month = Month.entries.firstOrNull { m -> Regex("\\b${m.name.take(3).lowercase()}(${m.name.drop(3).lowercase()}|t)?\\b").containsMatchIn(w) }
    val number = Regex("\\b(\\d{1,2})(st|nd|rd|th)?\\b").find(w)?.groupValues?.get(1)?.toInt()
    if (month != null && number != null) {
      val year = Regex("\\b(20\\d{2})\\b").find(w)?.value?.toInt()
      val date = runCatching { LocalDate.of(year ?: today.year, month, number) }.getOrNull() ?: error("there is no such day")
      return if (year != null) ahead(date) else if (date < today) date.plusYears(1) else date
    }
    error("day must be today, tomorrow, a day of the week, 'in 3 days', or a date such as March 14")
  }
}
