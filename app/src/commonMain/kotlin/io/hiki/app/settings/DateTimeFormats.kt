package io.hiki.app.settings

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.hiki.app.identity.civilDate
import io.hiki.app.properties.CalendarDate

// Settings → Editing → Dates and times (ui-settings.md §2.3, approved 2026-11-17): how every date and time on screen is
// written. One formatter, [HikiDateTime], reads the account's choice; date and date-time property values, database
// cells, formulas' dates, "Synced …", the devices list, members' "since", "Changed …" and the trash's "Deleted …" go
// through it.

/** "Date format": the platform's (locale) or one of the fixed forms; [example] writes a day in it. */
enum class DateFormat(val key: String) {
    /** The platform locale's medium date ("17 Nov 2026" in en-GB, "17.11.2026" in de, "Nov 17, 2026" in en-US). */
    System("system"),

    /** "17 Nov 2026" (the form the app had before the setting). */
    Short("short"),

    /** "17 November 2026". */
    Long("long"),

    /** "2026-11-17" (ISO 8601). */
    Iso("iso"),

    /** "17.11.2026". */
    Dotted("dot"),

    /** "11/17/2026" (month first). */
    MonthFirst("us"),
    ;

    /** [date] in this format; the menu shows each format by today's date. */
    fun example(date: CalendarDate): String = HikiDateTime.date(date, this)

    companion object {
        fun ofKey(key: String?): DateFormat = entries.firstOrNull { it.key == key } ?: System
    }
}

/** "Time format": the platform's, or always 24-hour ("09:30") or 12-hour ("9:30 AM"). */
enum class TimeFormat(val key: String, val label: String) {
    System("system", "System"),
    TwentyFourHour("24", "24-hour"),
    TwelveHour("12", "12-hour"),
    ;

    companion object {
        fun ofKey(key: String?): TimeFormat = entries.firstOrNull { it.key == key } ?: System
    }
}

private val MonthNames = listOf(
    "January", "February", "March", "April", "May", "June",
    "July", "August", "September", "October", "November", "December",
)

/**
 * The one date and time formatter of the app. [dateFormat] and [timeFormat] are the current account's choice
 * ([EditorPreferences] sets them; snapshot state, so what composition writes with them is redrawn when they change).
 * Times are the stored UTC times (properties.md leaves time zones open).
 */
object HikiDateTime {
    var dateFormat: DateFormat by mutableStateOf(DateFormat.System)
    var timeFormat: TimeFormat by mutableStateOf(TimeFormat.System)

    /** Sets both (the account's settings changed, or another account's workspace opened). */
    fun use(dateFormat: DateFormat, timeFormat: TimeFormat) {
        if (this.dateFormat != dateFormat) this.dateFormat = dateFormat
        if (this.timeFormat != timeFormat) this.timeFormat = timeFormat
    }

    /** [date] in [format]. */
    fun date(date: CalendarDate, format: DateFormat = dateFormat): String {
        val day = date.day.toString().padStart(2, '0')
        val month = date.month.toString().padStart(2, '0')
        return when (format) {
            DateFormat.System -> platformMediumDate(date.year, date.month, date.day) ?: date(date, DateFormat.Short)
            DateFormat.Short -> "${date.day} ${MonthNames[date.month - 1].take(3)} ${date.year}"
            DateFormat.Long -> "${date.day} ${MonthNames[date.month - 1]} ${date.year}"
            DateFormat.Iso -> date.iso
            DateFormat.Dotted -> "$day.$month.${date.year}"
            DateFormat.MonthFirst -> "$month/$day/${date.year}"
        }
    }

    /** True when [format] writes 24-hour times (System: the platform's setting or locale). */
    fun uses24Hour(format: TimeFormat = timeFormat): Boolean = when (format) {
        TimeFormat.System -> platformUses24HourTime()
        TimeFormat.TwentyFourHour -> true
        TimeFormat.TwelveHour -> false
    }

    /** "09:30" or "9:30 AM". */
    fun time(hour: Int, minute: Int, format: TimeFormat = timeFormat): String {
        val minutes = minute.toString().padStart(2, '0')
        if (uses24Hour(format)) return "${hour.toString().padStart(2, '0')}:$minutes"
        val twelve = if (hour % 12 == 0) 12 else hour % 12
        return "$twelve:$minutes ${if (hour < 12) "AM" else "PM"}"
    }

    /** "17 Nov 2026, 09:30"; ISO dates join with a space ("2026-11-17 09:30"). */
    fun dateTime(date: CalendarDate, hour: Int, minute: Int): String {
        val separator = if (dateFormat == DateFormat.Iso) " " else ", "
        return date(date) + separator + time(hour, minute)
    }

    /**
     * A day of the current year as the account pages write it ("Changed 14 October", "Editor since 3 October"): the day
     * and month in the word forms (System, Long: "14 October"; Short: "14 Oct"), with the year when it isn't
     * [currentYear]; the numeric forms always write the whole date.
     */
    fun dayAndMonth(date: CalendarDate, currentYear: Int?): String {
        val sameYear = currentYear == null || currentYear == date.year
        return when (dateFormat) {
            DateFormat.System, DateFormat.Long -> "${date.day} ${MonthNames[date.month - 1]}" + if (sameYear) "" else " ${date.year}"
            DateFormat.Short -> "${date.day} ${MonthNames[date.month - 1].take(3)}" + if (sameYear) "" else " ${date.year}"
            else -> date(date)
        }
    }

    /** The UTC calendar day of [epochMillis]. */
    fun dayOf(epochMillis: Long): CalendarDate = civilDate(epochMillis).let { (year, month, day) -> CalendarDate(year, month, day) }

    /**
     * How long ago [epochMillis] was: "just now", "5 min ago", "3 h ago", "yesterday", "4 days ago"; from a week on
     * the date itself ("3 Nov 2026" in the chosen format).
     */
    fun ago(epochMillis: Long, nowEpochMillis: Long): String {
        val minutes = (nowEpochMillis - epochMillis).coerceAtLeast(0L) / 60_000L
        val hours = minutes / 60
        val days = hours / 24
        return when {
            minutes < 1 -> "just now"
            hours < 1 -> "$minutes min ago"
            days < 1 -> "$hours h ago"
            days < 2 -> "yesterday"
            days < DAYS_WRITTEN_RELATIVE -> "$days days ago"
            else -> date(dayOf(epochMillis))
        }
    }

    /** True when [ago] writes the date itself (a week or longer ago), not a relative time. */
    fun isWrittenAsDate(epochMillis: Long, nowEpochMillis: Long): Boolean =
        (nowEpochMillis - epochMillis).coerceAtLeast(0L) / 86_400_000L >= DAYS_WRITTEN_RELATIVE

    private const val DAYS_WRITTEN_RELATIVE = 7L
}
