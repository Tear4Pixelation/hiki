package io.hiki.server.admin

import kotlin.time.Duration
import kotlin.time.Instant

/**
 * The server's offset from UTC at [epochSeconds], in seconds (the system time zone: `java.time` on the JVM, `localtime_r`
 * on Linux; UTC where neither exists). Backups run at the admin's chosen hour in **server time** (ui-admin.md "Backups").
 */
internal expect fun localUtcOffsetSeconds(epochSeconds: Long): Int

/** A date and time of day in some zone, without a time-zone library. */
internal data class CivilTime(val year: Int, val month: Int, val day: Int, val hour: Int, val minute: Int, val second: Int, val dayOfWeek: Int) {
    /** `2026-11-17`. */
    val date: String get() = "$year-${month.pad()}-${day.pad()}"

    /** `03:00`. */
    val clock: String get() = "${hour.pad()}:${minute.pad()}"

    /** Days since 1970-01-01 (for "today", "yesterday"). */
    val epochDay: Long get() = daysFromCivil(year, month, day)

    companion object {
        /** [instant] shifted by [offsetSeconds] (0 = UTC). */
        fun of(instant: Instant, offsetSeconds: Int): CivilTime {
            val seconds = instant.epochSeconds + offsetSeconds
            val days = floorDiv(seconds, 86_400)
            val secondOfDay = (seconds - days * 86_400).toInt()
            val (year, month, day) = civilFromDays(days)
            // 1970-01-01 was a Thursday; 1 = Monday … 7 = Sunday (ISO).
            val dayOfWeek = (floorMod(days + 3, 7) + 1).toInt()
            return CivilTime(year, month, day, secondOfDay / 3600, (secondOfDay / 60) % 60, secondOfDay % 60, dayOfWeek)
        }

        fun local(instant: Instant): CivilTime = of(instant, localUtcOffsetSeconds(instant.epochSeconds))

        fun utc(instant: Instant): CivilTime = of(instant, 0)
    }
}

private fun Int.pad(): String = toString().padStart(2, '0')

private fun floorDiv(value: Long, divisor: Long): Long = value.floorDiv(divisor)

private fun floorMod(value: Long, divisor: Long): Long = value.mod(divisor)

/** Howard Hinnant's `civil_from_days`: (year, month 1–12, day 1–31) of [days] since 1970-01-01. */
internal fun civilFromDays(days: Long): Triple<Int, Int, Int> {
    val shifted = days + 719_468
    val era = (if (shifted >= 0) shifted else shifted - 146_096) / 146_097
    val dayOfEra = shifted - era * 146_097
    val yearOfEra = (dayOfEra - dayOfEra / 1460 + dayOfEra / 36_524 - dayOfEra / 146_096) / 365
    val dayOfYear = dayOfEra - (365 * yearOfEra + yearOfEra / 4 - yearOfEra / 100)
    val monthIndex = (5 * dayOfYear + 2) / 153
    val day = (dayOfYear - (153 * monthIndex + 2) / 5 + 1).toInt()
    val month = (if (monthIndex < 10) monthIndex + 3 else monthIndex - 9).toInt()
    val year = (yearOfEra + era * 400 + if (month <= 2) 1 else 0).toInt()
    return Triple(year, month, day)
}

/** Howard Hinnant's `days_from_civil`. */
internal fun daysFromCivil(year: Int, month: Int, day: Int): Long {
    val adjustedYear = (if (month <= 2) year - 1 else year).toLong()
    val era = (if (adjustedYear >= 0) adjustedYear else adjustedYear - 399) / 400
    val yearOfEra = adjustedYear - era * 400
    val dayOfYear = (153 * (if (month > 2) month - 3 else month + 9) + 2) / 5 + day - 1
    val dayOfEra = yearOfEra * 365 + yearOfEra / 4 - yearOfEra / 100 + dayOfYear
    return era * 146_097 + dayOfEra - 719_468
}

/** How the panel words times (the mockup's "2 min ago", "Today 03:00", "Mon 9 Nov 03:00"). */
internal object AdminTimes {
    private val WEEKDAYS = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
    private val MONTHS = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

    /** "just now", "4 min ago", "3 h ago", "yesterday", "5 days ago", "3 weeks ago", or the date. */
    fun ago(instant: Instant?, now: Instant): String {
        if (instant == null) return "never"
        val elapsed = now - instant
        val minutes = elapsed.inWholeMinutes
        return when {
            minutes < 1 -> "just now"
            minutes < 60 -> "$minutes min ago"
            minutes < 24 * 60 -> "${minutes / 60} h ago"
            CivilTime.local(now).epochDay - CivilTime.local(instant).epochDay == 1L -> "yesterday"
            elapsed.inWholeDays < 14 -> "${elapsed.inWholeDays} days ago"
            elapsed.inWholeDays < 60 -> "${elapsed.inWholeDays / 7} weeks ago"
            else -> CivilTime.local(instant).date
        }
    }

    /** "Today 03:00", "Yesterday 03:00", "Sat 03:00" (this week), "Mon 9 Nov 03:00", or with the year when it differs. */
    fun moment(instant: Instant, now: Instant): String {
        val at = CivilTime.local(instant)
        val today = CivilTime.local(now)
        val days = today.epochDay - at.epochDay
        return when {
            days == 0L -> "Today ${at.clock}"
            days == 1L -> "Yesterday ${at.clock}"
            days in 2..6 -> "${WEEKDAYS[at.dayOfWeek - 1]} ${at.clock}"
            at.year == today.year -> "${WEEKDAYS[at.dayOfWeek - 1]} ${at.day} ${MONTHS[at.month - 1]} ${at.clock}"
            else -> "${at.day} ${MONTHS[at.month - 1]} ${at.year} ${at.clock}"
        }
    }

    /** "today 08:12", or the date (the mockup's session "since"). */
    fun since(instant: Instant, now: Instant): String {
        val at = CivilTime.local(instant)
        return if (at.epochDay == CivilTime.local(now).epochDay) "today ${at.clock}" else at.date
    }

    /** "6 days, 4 h" (uptime). */
    fun duration(duration: Duration): String {
        val days = duration.inWholeDays
        val hours = duration.inWholeHours % 24
        val minutes = duration.inWholeMinutes % 60
        return when {
            days > 0 -> "$days day${if (days == 1L) "" else "s"}, $hours h"
            hours > 0 -> "$hours h, $minutes min"
            else -> "$minutes min"
        }
    }

    /** "UTC+1", "UTC−3:30", "UTC" for the server's current offset. */
    fun zoneLabel(now: Instant): String {
        val offset = localUtcOffsetSeconds(now.epochSeconds)
        if (offset == 0) return "UTC"
        val sign = if (offset > 0) "+" else "−"
        val absolute = kotlin.math.abs(offset)
        val minutes = (absolute / 60) % 60
        return "UTC$sign${absolute / 3600}${if (minutes != 0) ":" + minutes.toString().padStart(2, '0') else ""}"
    }
}

/** "168 MB", "1.2 MB", "31.4 GB", "512 KB", "0 B" (decimal units, one decimal below 10 and for GB). */
internal fun formatBytes(bytes: Long): String {
    if (bytes < 1_000) return "$bytes B"
    val units = listOf("KB" to 1e3, "MB" to 1e6, "GB" to 1e9, "TB" to 1e12)
    val (unit, size) = units.last { bytes >= it.second }
    val value = bytes / size
    val rounded = if (value < 10 || unit == "GB" || unit == "TB") (kotlin.math.round(value * 10) / 10).toString().removeSuffix(".0") else kotlin.math.round(value).toLong().toString()
    return "$rounded $unit"
}

/** "1,904": a count with thousands separators. */
internal fun formatCount(count: Long): String {
    val digits = kotlin.math.abs(count).toString()
    val grouped = digits.reversed().chunked(3).joinToString(",").reversed()
    return if (count < 0) "-$grouped" else grouped
}
