package io.hiki.server.admin

import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

/** Guest accounts on the admin pages (guest-accounts.md §2, §7): reading the Remove after choice of a form. */
internal object AdminGuests {
    /** A Remove after choice: [at] (null: never), or the field [error] for a missing or past date. */
    class RemoveAfter(val at: Instant?, val error: String? = null)

    /**
     * The Remove after [choice] (`never`, `30`, `90`, `date`) with [dateText] (`YYYY-MM-DD`, the browser's date field) as
     * an instant: the start of that day in UTC, or [now] plus the days. A date must be after today.
     */
    fun removeAfter(choice: String?, dateText: String?, now: Instant): RemoveAfter = when (choice) {
        null, "", "never" -> RemoveAfter(null)
        "30" -> RemoveAfter(now + 30.days)
        "90" -> RemoveAfter(now + 90.days)
        "date" -> {
            val day = dateText?.let(::dayStart)
            when {
                day == null -> RemoveAfter(null, "Pick a date")
                day <= now -> RemoveAfter(null, "Pick a date after today")
                else -> RemoveAfter(day)
            }
        }
        else -> RemoveAfter(null)
    }

    /** 00:00 UTC of `YYYY-MM-DD`, or null for anything else (H. Hinnant's days-from-civil). */
    fun dayStart(text: String): Instant? {
        val parts = text.trim().split('-')
        if (parts.size != 3) return null
        val year = parts[0].toIntOrNull() ?: return null
        val month = parts[1].toIntOrNull()?.takeIf { it in 1..12 } ?: return null
        val day = parts[2].toIntOrNull()?.takeIf { it in 1..31 } ?: return null
        if (year !in 2000..2200) return null
        val shiftedYear = (if (month <= 2) year - 1 else year).toLong()
        val era = (if (shiftedYear >= 0) shiftedYear else shiftedYear - 399) / 400
        val yearOfEra = shiftedYear - era * 400
        val dayOfYear = (153 * (if (month > 2) month - 3 else month + 9) + 2) / 5 + day - 1
        val dayOfEra = yearOfEra * 365 + yearOfEra / 4 - yearOfEra / 100 + dayOfYear
        val epochDays = era * 146_097 + dayOfEra - 719_468
        return Instant.fromEpochSeconds(epochDays * 86_400)
    }

    /** `yyyy-mm-dd` of [at] in UTC (a date field's value). */
    fun isoDay(at: Instant): String {
        val epochDays = at.epochSeconds.floorDiv(86_400L)
        val shifted = epochDays + 719_468
        val era = (if (shifted >= 0) shifted else shifted - 146_096) / 146_097
        val dayOfEra = shifted - era * 146_097
        val yearOfEra = (dayOfEra - dayOfEra / 1_460 + dayOfEra / 36_524 - dayOfEra / 146_096) / 365
        val dayOfYear = dayOfEra - (365 * yearOfEra + yearOfEra / 4 - yearOfEra / 100)
        val monthIndex = (5 * dayOfYear + 2) / 153
        val day = dayOfYear - (153 * monthIndex + 2) / 5 + 1
        val month = if (monthIndex < 10) monthIndex + 3 else monthIndex - 9
        val year = yearOfEra + era * 400 + if (month <= 2) 1 else 0
        return "$year-${month.toString().padStart(2, '0')}-${day.toString().padStart(2, '0')}"
    }

    /** "12 January" (UTC), as the admin pages write dates. */
    fun day(at: Instant): String = CivilTime.local(at).date
}
