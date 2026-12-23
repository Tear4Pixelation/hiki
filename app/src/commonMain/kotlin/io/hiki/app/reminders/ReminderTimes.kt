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
     * What someone means by the text typed into Remind me (§2.1), at [nowMillis] on this device; null when it isn't a
     * date or time. The rules are [DateTextParser]'s.
     */
    fun parse(input: String, nowMillis: Long): WallTime? = when (val meant = DateTextParser(wallAt(nowMillis)).parse(input)) {
        null -> null
        is DateTextParser.Meaning.At -> meant.time
        is DateTextParser.Meaning.After -> wallAt(nowMillis + meant.minutes * 60_000L)
    }

    companion object {
        const val DEFAULT_HOUR = 9
        val WEEKDAYS = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
        internal val LONG_WEEKDAYS = listOf("Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday")
        val MONTHS = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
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
