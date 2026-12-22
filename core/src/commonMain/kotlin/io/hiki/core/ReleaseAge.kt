package io.hiki.core

/**
 * Release versions and dates (docs/update-flow.md §4.1): how many days an app is out of date next to its server, and
 * the dates as people read them. Versions are `YY.MM.batch.patch` (docs/deploy.md "Version scheme"); dates `yyyy-mm-dd`.
 */
object ReleaseAge {
    private val ISO_DATE = Regex("""^(\d{4})-(\d{2})-(\d{2})$""")
    private val MONTH_NAMES = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

    /** Days since 1970-01-01 of a `yyyy-mm-dd` date, or null when it isn't one (an older server sends none). */
    fun epochDayOf(isoDate: String?): Long? {
        val match = ISO_DATE.matchEntire(isoDate ?: return null) ?: return null
        val (yearText, monthText, dayText) = match.destructured
        val year = yearText.toInt()
        val month = monthText.toInt()
        val day = dayText.toInt()
        if (month !in 1..12 || day !in 1..daysInMonth(year, month)) return null
        // Howard Hinnant's days_from_civil.
        val shiftedYear = if (month <= 2) year - 1 else year
        val era = (if (shiftedYear >= 0) shiftedYear else shiftedYear - 399) / 400
        val yearOfEra = shiftedYear - era * 400
        val dayOfYear = (153 * (if (month > 2) month - 3 else month + 9) + 2) / 5 + day - 1
        val dayOfEra = yearOfEra * 365 + yearOfEra / 4 - yearOfEra / 100 + dayOfYear
        return era.toLong() * 146097 + dayOfEra - 719468
    }

    /**
     * Whole days [olderDate] is behind [newerDate] (the app's release behind the server's, or the other way round):
     * at least 1 when both are known and [olderDate] isn't later, so "0 days out of date" is never said; null when a
     * date is unknown or [olderDate] is the later one.
     */
    fun daysBehind(olderDate: String?, newerDate: String?): Int? {
        val olderDay = epochDayOf(olderDate) ?: return null
        val newerDay = epochDayOf(newerDate) ?: return null
        if (olderDay > newerDay) return null
        return maxOf(1, (newerDay - olderDay).toInt())
    }

    /** "5 days", "1 day". */
    fun daysText(days: Int): String = if (days == 1) "1 day" else "$days days"

    /** "2 Dec 2026" for `2026-12-02`; null when it isn't a date. */
    fun displayDate(isoDate: String?): String? {
        val match = ISO_DATE.matchEntire(isoDate ?: return null) ?: return null
        if (epochDayOf(isoDate) == null) return null
        val (year, month, day) = match.destructured
        return "${day.toInt()} ${MONTH_NAMES[month.toInt() - 1]} $year"
    }

    /** "Hiki 26.11.1.1 · 27 Nov 2026", or without the date when it's unknown; null without a version. */
    fun releaseLine(version: String?, isoDate: String?): String? {
        if (version.isNullOrBlank()) return null
        val date = displayDate(isoDate)
        return if (date != null) "Hiki $version · $date" else "Hiki $version"
    }

    private fun daysInMonth(year: Int, month: Int): Int = when (month) {
        2 -> if ((year % 4 == 0 && year % 100 != 0) || year % 400 == 0) 29 else 28
        4, 6, 9, 11 -> 30
        else -> 31
    }
}
