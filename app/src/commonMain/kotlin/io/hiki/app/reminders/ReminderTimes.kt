package io.hiki.app.reminders

import io.hiki.app.properties.CalendarDate
import io.hiki.core.reminders.DateLink

/** A wall-clock time in the device's zone: a [date] and, unless all day, [hour]:[minute]. */
data class WallTime(val date: CalendarDate, val hour: Int? = null, val minute: Int = 0) {
    val isAllDay: Boolean get() = hour == null
}

/** One preset of the Remind me popover (docs/scheduler.md §2.1). */
data class ReminderPreset(val kind: Kind, val label: String, val trailing: String, val time: WallTime) {
    enum class Kind { LaterToday, Tomorrow, NextWeek }
}

/**
 * The times of reminders and date chips on the device (docs/scheduler.md §2.1, §2.10): presets, the free-text parser,
 * labels, and the `hiki:date` link of a picked time. Pure but for [offsetOf] (the device zone's offset at an instant),
 * so tests pass a fixed zone.
 */
class ReminderTimes(
    private val offsetOf: (Long) -> Int = ::deviceUtcOffsetMinutes,
    val zone: String = deviceTimeZone(),
) {
    /** The wall time at [epochMillis]. */
    fun wallAt(epochMillis: Long): WallTime {
        val shifted = epochMillis + offsetOf(epochMillis) * 60_000L
        val days = shifted.floorDiv(86_400_000L)
        val minuteOfDay = ((shifted - days * 86_400_000L) / 60_000L).toInt()
        return WallTime(dateOfEpochDay(days), minuteOfDay / 60, minuteOfDay % 60)
    }

    /** The instant of [time] (all day: [DateLink.ALL_DAY_HOUR]:00), DST-correct: the offset is taken at the result. */
    fun epochOf(time: WallTime): Long {
        val wallMillis = (time.date.epochDay * 1440 + (time.hour ?: DateLink.ALL_DAY_HOUR) * 60 + time.minute) * 60_000L
        val guess = wallMillis - offsetOf(wallMillis) * 60_000L
        return wallMillis - offsetOf(guess) * 60_000L
    }

    /**
     * The presets at [nowMillis]: Later today (now + 3 h rounded up to the hour; not after 21:00), Tomorrow 09:00,
     * Next week (Monday 09:00).
     */
    fun presets(nowMillis: Long): List<ReminderPreset> {
        val now = wallAt(nowMillis)
        val result = ArrayList<ReminderPreset>()
        if ((now.hour ?: 0) < 21) {
            val later = wallAt(nowMillis + 3 * 3_600_000L + 59 * 60_000L).copy(minute = 0)
            if (later.date == now.date) result += ReminderPreset(ReminderPreset.Kind.LaterToday, "Later today", clock(later), later)
        }
        val tomorrow = WallTime(addDays(now.date, 1), 9, 0)
        result += ReminderPreset(ReminderPreset.Kind.Tomorrow, "Tomorrow", "${weekday(tomorrow.date)} 09:00", tomorrow)
        val untilMonday = (7 - now.date.mondayBasedWeekday).toLong()
        val monday = WallTime(addDays(now.date, untilMonday), 9, 0)
        result += ReminderPreset(ReminderPreset.Kind.NextWeek, "Next week", "${weekday(monday.date)} ${monday.date.day} ${month(monday.date)}, 09:00", monday)
        return result
    }

    /** The `hiki:date` link of [time] in the device zone; [tag] makes it a reminder (the user's own tag). */
    fun linkOf(time: WallTime, tag: String?): DateLink {
        val offset = offsetOf(epochOf(time))
        return DateLink(time.date.year, time.date.month, time.date.day, time.hour, if (time.hour == null) null else time.minute, offset, zone, tag)
    }

    /** The wall time a link shows on this device: its instant in the device zone; an all-day link keeps its date. */
    fun wallOf(link: DateLink): WallTime {
        if (link.isAllDay) return WallTime(CalendarDate(link.year, link.month, link.day))
        val instant = link.fireAtMillis() ?: return WallTime(CalendarDate(link.year, link.month, link.day), link.hour, link.minute ?: 0)
        return wallAt(instant)
    }

    /** The label stored in the text (what exports and other renderers show): "5 Dec 2026, 09:00", "5 Dec 2026". */
    fun storedLabel(time: WallTime): String =
        "${time.date.day} ${month(time.date)} ${time.date.year}" + (time.hour?.let { ", " + clock(time) } ?: "")

    /**
     * The chip's label at [nowMillis]: "Today, 15:00", "Tomorrow, 09:00", "Yesterday, 09:00", "Fri 5 Dec, 09:00", with
     * the year when it isn't this year; all day without the time.
     */
    fun label(time: WallTime, nowMillis: Long): String {
        val today = wallAt(nowMillis).date
        val difference = time.date.epochDay - today.epochDay
        val day = when (difference) {
            0L -> "Today"
            1L -> "Tomorrow"
            -1L -> "Yesterday"
            else -> "${weekday(time.date)} ${time.date.day} ${month(time.date)}" + if (time.date.year != today.year) " ${time.date.year}" else ""
        }
        return if (time.hour == null) day else "$day, ${clock(time)}"
    }

    /** "15:00". */
    fun clock(time: WallTime): String = "${(time.hour ?: 0).toString().padStart(2, '0')}:${time.minute.toString().padStart(2, '0')}"

    /**
     * Parses what someone types into Remind me (§2.1): "in 2 days", "in 3 h", "in 30 min", "tomorrow", "tomorrow 3 pm",
     * "today 18:00", "next week", "mon 9", "fri 9:00", "12/24", "24 Dec 15:00", "15:00", "3pm". "in" is optional and
     * amounts may be words (review round 1): "two days", "2 days", "3h", "an hour", "a week from now", "next friday 9".
     * Null when it isn't a time. A date without a time is 09:00; a time already past today means tomorrow.
     */
    fun parse(input: String, nowMillis: Long): WallTime? {
        val text = input.trim().lowercase().replace(Regex("\\s+"), " ").removeSuffix(".")
        if (text.isEmpty()) return null
        val now = wallAt(nowMillis)
        relativeMinutes(text)?.let { minutes ->
            if (minutes <= 0 || minutes > 5L * 366 * 1440) return null
            return wallAt(nowMillis + minutes * 60_000L)
        }
        val (datePart, timePart) = splitTime(text) ?: return null
        val time = timePart?.let(::parseClock)
        if (timePart != null && time == null) return null
        val date: CalendarDate = when {
            datePart.isEmpty() -> {
                val (hour, minute) = time ?: return null
                val passed = hour * 60 + minute <= (now.hour ?: 0) * 60 + now.minute
                return WallTime(if (passed) addDays(now.date, 1) else now.date, hour, minute)
            }
            datePart == "today" -> now.date
            datePart == "tomorrow" || datePart == "tmr" -> addDays(now.date, 1)
            datePart == "next week" -> addDays(now.date, (7 - now.date.mondayBasedWeekday).toLong())
            else -> weekdayDate(datePart, now.date) ?: numericDate(datePart, now.date) ?: namedDate(datePart, now.date) ?: return null
        }
        val (hour, minute) = time ?: (DEFAULT_HOUR to 0)
        return WallTime(date, hour, minute)
    }

    /**
     * "in 2 days", "2 days", "two days", "3h", "an hour", "1 week later", "a week from now": the minutes ahead, or null
     * when [text] isn't an amount and a unit ("24 dec" isn't: "dec" is no unit).
     */
    private fun relativeMinutes(text: String): Long? {
        val match = RELATIVE.matchEntire(text) ?: return null
        // A number ("3h", "2 days") or a number word ("two days", "an hour"; a word needs its space).
        val amount = match.groupValues[1].toLongOrNull() ?: NUMBER_WORDS[match.groupValues[2]] ?: return null
        val unit = match.groupValues[3]
        return when (unit) {
            "m", "min", "mins", "minute", "minutes" -> amount
            "h", "hr", "hrs", "hour", "hours" -> amount * 60
            "d", "day", "days" -> amount * 1440
            "w", "wk", "wks", "week", "weeks" -> amount * 10_080
            "mo", "month", "months" -> amount * 30 * 1440
            else -> null
        }
    }

    private fun splitTime(text: String): Pair<String, String?>? {
        // The time is the last token(s) that look like one: "15:00", "3pm", "3 pm", "9".
        val pm = Regex("^(.*?)\\s*(\\d{1,2}(?::\\d{2})?\\s?(?:am|pm))$").matchEntire(text)
        if (pm != null) return pm.groupValues[1].trim() to pm.groupValues[2]
        val colon = Regex("^(.*?)\\s*(\\d{1,2}:\\d{2})$").matchEntire(text)
        if (colon != null) return colon.groupValues[1].trim().removeSuffix(" at").trim() to colon.groupValues[2]
        // "mon 9": a weekday or relative day followed by a bare hour.
        val bare = Regex("^([a-z ]+?)\\s+(\\d{1,2})$").matchEntire(text)
        val bareDay = bare?.groupValues?.get(1)?.removePrefix("next ")?.removePrefix("on ")?.removePrefix("this ")
        if (bare != null && bareDay != null && (WEEKDAYS.any { bareDay.startsWith(it.lowercase()) } || bareDay in setOf("today", "tomorrow", "tmr"))) {
            return bare.groupValues[1].trim() to bare.groupValues[2]
        }
        return text.removeSuffix(" at").trim() to null
    }

    private fun parseClock(text: String): Pair<Int, Int>? {
        val match = Regex("^(\\d{1,2})(?::(\\d{2}))?\\s?(am|pm)?$").matchEntire(text.trim()) ?: return null
        var hour = match.groupValues[1].toInt()
        val minute = match.groupValues[2].ifEmpty { "0" }.toInt()
        when (match.groupValues[3]) {
            "am" -> if (hour == 12) hour = 0 else if (hour > 12) return null
            "pm" -> if (hour < 12) hour += 12 else if (hour > 12) return null
        }
        if (hour !in 0..23 || minute !in 0..59) return null
        return hour to minute
    }

    private fun weekdayDate(text: String, today: CalendarDate): CalendarDate? {
        val name = text.removePrefix("next ").removePrefix("on ").removePrefix("this ").trim()
        if (name.length < 3) return null
        val index = WEEKDAYS.indexOfFirst { it.lowercase().startsWith(name.take(3)) && LONG_WEEKDAYS[WEEKDAYS.indexOf(it)].lowercase().startsWith(name) }
        if (index < 0) return null
        var ahead = (index - today.mondayBasedWeekday).mod(7)
        if (ahead == 0) ahead = 7
        return addDays(today, ahead.toLong())
    }

    /** "12/24" (month/day), "24.12." (day.month), "2026-12-24". */
    private fun numericDate(text: String, today: CalendarDate): CalendarDate? {
        CalendarDate.parse(text)?.let { return it }
        Regex("^(\\d{1,2})/(\\d{1,2})(?:/(\\d{2,4}))?$").matchEntire(text)?.let { match ->
            return dateOrNext(match.groupValues[3], match.groupValues[1].toInt(), match.groupValues[2].toInt(), today)
        }
        Regex("^(\\d{1,2})\\.(\\d{1,2})\\.(\\d{2,4})?$").matchEntire(text)?.let { match ->
            return dateOrNext(match.groupValues[3], match.groupValues[2].toInt(), match.groupValues[1].toInt(), today)
        }
        return null
    }

    /** "24 dec", "dec 24", "24 december 2027". */
    private fun namedDate(text: String, today: CalendarDate): CalendarDate? {
        val words = text.replace(",", " ").split(' ').filter { it.isNotBlank() }
        if (words.size !in 2..3) return null
        val monthIndex = words.indexOfFirst { word -> word.length >= 3 && MONTHS.any { it.lowercase().startsWith(word.take(3)) } }
        if (monthIndex < 0) return null
        val month = MONTHS.indexOfFirst { it.lowercase().startsWith(words[monthIndex].take(3)) } + 1
        val numbers = words.filterIndexed { index, _ -> index != monthIndex }.map { it.toIntOrNull() ?: return null }
        val day = numbers.firstOrNull { it in 1..31 } ?: return null
        val year = numbers.firstOrNull { it > 31 }?.toString().orEmpty()
        return dateOrNext(year, month, day, today)
    }

    private fun dateOrNext(yearText: String, month: Int, day: Int, today: CalendarDate): CalendarDate? {
        if (month !in 1..12) return null
        val explicitYear = yearText.toIntOrNull()?.let { if (it < 100) 2000 + it else it }
        val year = explicitYear ?: today.year
        if (day !in 1..CalendarDate.daysInMonth(year, month)) return null
        val date = CalendarDate(year, month, day)
        // Without a year, a date already past this year means next year's.
        return if (explicitYear == null && date < today) CalendarDate(year + 1, month, day).takeIf { day <= CalendarDate.daysInMonth(year + 1, month) } else date
    }

    companion object {
        const val DEFAULT_HOUR = 9
        val WEEKDAYS = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
        private val LONG_WEEKDAYS = listOf("Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday")
        val MONTHS = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
        private val RELATIVE = Regex("^(?:in )?(?:(\\d+) ?|([a-z]+) )([a-z]+)(?: from now| later)?$")

        private val NUMBER_WORDS = mapOf(
            "a" to 1L, "an" to 1L, "one" to 1L, "two" to 2L, "three" to 3L, "four" to 4L, "five" to 5L, "six" to 6L,
            "seven" to 7L, "eight" to 8L, "nine" to 9L, "ten" to 10L, "eleven" to 11L, "twelve" to 12L, "fifteen" to 15L,
            "twenty" to 20L, "thirty" to 30L, "forty" to 40L, "fifty" to 50L, "couple" to 2L, "few" to 3L,
        )

        fun weekday(date: CalendarDate): String = WEEKDAYS[date.mondayBasedWeekday]

        fun month(date: CalendarDate): String = MONTHS[date.month - 1]

        fun addDays(date: CalendarDate, days: Long): CalendarDate = dateOfEpochDay(date.epochDay + days)

        /** H. Hinnant's civil_from_days. */
        fun dateOfEpochDay(days: Long): CalendarDate {
            val shifted = days + 719_468
            val era = (if (shifted >= 0) shifted else shifted - 146_096) / 146_097
            val dayOfEra = shifted - era * 146_097
            val yearOfEra = (dayOfEra - dayOfEra / 1460 + dayOfEra / 36_524 - dayOfEra / 146_096) / 365
            val dayOfYear = dayOfEra - (365 * yearOfEra + yearOfEra / 4 - yearOfEra / 100)
            val monthIndex = (5 * dayOfYear + 2) / 153
            val day = (dayOfYear - (153 * monthIndex + 2) / 5 + 1).toInt()
            val month = (if (monthIndex < 10) monthIndex + 3 else monthIndex - 9).toInt()
            val year = (yearOfEra + era * 400 + if (month <= 2) 1 else 0).toInt()
            return CalendarDate(year, month, day)
        }
    }
}
