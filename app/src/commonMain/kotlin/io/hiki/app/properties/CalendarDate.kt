package io.hiki.app.properties

/**
 * A calendar day without a time zone, for date values (`YYYY-MM-DD`, docs/properties.md §1.3) and the docked date
 * picker. The app has no date library; the few calculations it needs are here.
 */
data class CalendarDate(val year: Int, val month: Int, val day: Int) : Comparable<CalendarDate> {
    /** `YYYY-MM-DD`, the stored form. */
    val iso: String get() = "${year.toString().padStart(4, '0')}-${month.toString().padStart(2, '0')}-${day.toString().padStart(2, '0')}"

    /** Days since 1970-01-01 (proleptic Gregorian). */
    val epochDay: Long get() = daysFromCivil(year, month, day)

    /** 0 = Monday … 6 = Sunday (the picker starts its weeks on Monday). */
    val mondayBasedWeekday: Int get() = (epochDay + 3).mod(7L).toInt()

    override fun compareTo(other: CalendarDate): Int = epochDay.compareTo(other.epochDay)

    companion object {
        /** Parses `YYYY-MM-DD` (also the date part of a date-time); null if it is not a real calendar date. */
        fun parse(text: String): CalendarDate? {
            if (text.length < 10 || text[4] != '-' || text[7] != '-') return null
            val year = text.substring(0, 4).toIntOrNull() ?: return null
            val month = text.substring(5, 7).toIntOrNull() ?: return null
            val day = text.substring(8, 10).toIntOrNull() ?: return null
            if (month !in 1..12 || day !in 1..daysInMonth(year, month)) return null
            return CalendarDate(year, month, day)
        }

        fun daysInMonth(year: Int, month: Int): Int = when (month) {
            2 -> if (isLeapYear(year)) 29 else 28
            4, 6, 9, 11 -> 30
            else -> 31
        }

        private fun isLeapYear(year: Int): Boolean = (year % 4 == 0 && year % 100 != 0) || year % 400 == 0

        /** Howard Hinnant's days_from_civil. */
        private fun daysFromCivil(year: Int, month: Int, day: Int): Long {
            val shiftedYear = (if (month <= 2) year - 1 else year).toLong()
            val era = shiftedYear.floorDiv(400L)
            val yearOfEra = shiftedYear - era * 400
            val dayOfYear = (153 * (if (month > 2) month - 3 else month + 9) + 2) / 5 + day - 1
            val dayOfEra = yearOfEra * 365 + yearOfEra / 4 - yearOfEra / 100 + dayOfYear
            return era * 146097 + dayOfEra - 719468
        }
    }
}

/** A month shown by the date picker. */
data class CalendarMonth(val year: Int, val month: Int) {
    val dayCount: Int get() = CalendarDate.daysInMonth(year, month)

    /** Empty cells before the 1st in a Monday-first grid. */
    val leadingBlanks: Int get() = CalendarDate(year, month, 1).mondayBasedWeekday

    fun plusMonths(count: Int): CalendarMonth {
        val zeroBased = year * 12 + (month - 1) + count
        return CalendarMonth(zeroBased.floorDiv(12), zeroBased.mod(12) + 1)
    }

    /** "November 2026". */
    val title: String get() = "${MonthNames[month - 1]} $year"
}

private val MonthNames = listOf(
    "January", "February", "March", "April", "May", "June",
    "July", "August", "September", "October", "November", "December",
)

/**
 * A date value in the account's date format (Settings → Editing → Date format, [io.hiki.app.settings.HikiDateTime]):
 * "21 Nov 2026" in en-GB by default (spec "Values", Date).
 */
fun formatDate(date: CalendarDate): String = io.hiki.app.settings.HikiDateTime.date(date)

/**
 * A stored date-time (`2026-11-21T09:00:00Z`) as "21 Nov 2026, 09:00" in the account's date and time formats, shown in
 * UTC (proposed: time zones are a UI question the spec leaves open). Null if it doesn't parse.
 */
fun formatDateTime(dateTime: String): String? {
    val date = CalendarDate.parse(dateTime) ?: return null
    val time = dateTime.substringAfter('T', "").take(5)
    val hour = time.take(2).toIntOrNull()
    val minute = time.drop(3).toIntOrNull()
    if (time.length != 5 || time[2] != ':' || hour == null || minute == null || hour !in 0..23 || minute !in 0..59) return formatDate(date)
    return io.hiki.app.settings.HikiDateTime.dateTime(date, hour, minute)
}
