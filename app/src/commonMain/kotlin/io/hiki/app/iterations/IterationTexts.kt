package io.hiki.app.iterations

import io.hiki.app.properties.CalendarDate
import io.hiki.app.settings.HikiDateTime
import io.hiki.core.iterations.ChangeCounts
import io.hiki.core.iterations.DiffSummary
import io.hiki.core.iterations.IterationKind

/** The Iterations UI's words and formats (docs/ui-iterations.md). */
internal object IterationTexts {
    private const val MINUTE = 60_000L

    /** Local wall time of [epochMillis]: the day and the hour and minute. */
    private fun local(epochMillis: Long): Pair<CalendarDate, Pair<Int, Int>> {
        val localMillis = epochMillis + io.hiki.app.reminders.deviceUtcOffsetMinutes(epochMillis) * MINUTE
        val day = HikiDateTime.dayOf(localMillis)
        val minuteOfDay = (localMillis.mod(86_400_000L) / MINUTE).toInt()
        return day to (minuteOfDay / 60 to minuteOfDay % 60)
    }

    /** "14:02" (or "2:02 PM", the device's setting). */
    fun time(epochMillis: Long): String = local(epochMillis).second.let { (hour, minute) -> HikiDateTime.time(hour, minute) }

    /** The day group: "Today", "Yesterday", else "9 December" (the year when it isn't this one). */
    fun day(epochMillis: Long, nowMillis: Long): String {
        val day = local(epochMillis).first
        val today = local(nowMillis).first
        return when (today.epochDay - day.epochDay) {
            0L -> "Today"
            1L -> "Yesterday"
            else -> HikiDateTime.dayAndMonth(day, today.year)
        }
    }

    /** "Today, 14:02" / "9 December, 16:20" (banners, dialogs). */
    fun dayAndTime(epochMillis: Long, nowMillis: Long): String = "${day(epochMillis, nowMillis)}, ${time(epochMillis)}"

    /** "14:02:31" ("Includes changes up to …"). */
    fun timeWithSeconds(epochMillis: Long): String {
        val seconds = ((epochMillis + io.hiki.app.reminders.deviceUtcOffsetMinutes(epochMillis) * MINUTE).mod(MINUTE) / 1000).toString().padStart(2, '0')
        return time(epochMillis) + ":" + seconds
    }

    fun changes(count: Int): String = when (count) {
        0 -> "no changes"
        1 -> "1 change"
        else -> "$count changes"
    }

    /** A published iteration whose version was deleted: it stays, labelled "Unpublished" (iterations-api.md). */
    fun isUnpublished(entry: IterationEntry): Boolean = entry.unpublished

    /** Goes after 90 days unless kept: the automatic kinds and unpublished ones (Keep / Don't keep). */
    fun expires(entry: IterationEntry): Boolean = entry.kind.automatic || entry.unpublished

    /** Still a live published version (the Published badge and tone). */
    fun isPublished(entry: IterationEntry): Boolean = entry.kind == IterationKind.Published && !isUnpublished(entry)

    /** The row's title: "Published v2.3" for published ones, else the message ("v2.3" once unpublished). */
    fun title(entry: IterationEntry): String = if (isPublished(entry)) "Published ${entry.message}" else entry.message

    /** The row's pill: the kind's label, "Unpublished" (neutral) for a deleted published version. */
    fun pillOf(entry: IterationEntry): String? = if (isUnpublished(entry)) "Unpublished" else kindLabel(entry.kind)

    /** The kind pill, for automatic and published ones. */
    fun kindLabel(kind: IterationKind): String? = when (kind) {
        IterationKind.Manual -> null
        IterationKind.Published -> "Published"
        IterationKind.BeforeRestore -> "Before restoring"
        IterationKind.Agent -> "Agent"
    }

    /** "2 changed · 1 added · 1 property · 2 rows" (empty when nothing changed). */
    fun summary(summary: DiffSummary): String = summaryParts(summary).joinToString(" · ")

    fun summaryParts(summary: DiffSummary): List<String> = buildList {
        val changed = summary.blocksChanged + summary.blocksMoved + if (summary.titleChanged) 1 else 0
        if (changed > 0) add("$changed changed")
        if (summary.blocksAdded > 0) add("${summary.blocksAdded} added")
        if (summary.blocksRemoved > 0) add("${summary.blocksRemoved} removed")
        if (summary.properties > 0) add("${summary.properties} ${if (summary.properties == 1) "property" else "properties"}")
        if (summary.rows > 0) add("${summary.rows} ${if (summary.rows == 1) "row" else "rows"}")
    }

    fun total(counts: ChangeCounts): Int = counts.total

    /** "84 KB", "1.2 MB": the move's storage figures' format (base 1024, tenths rounded up, ".0" dropped). */
    fun size(bytes: Long): String = when {
        bytes >= 1024L * 1024 * 1024 -> "${tenths(bytes, 1024L * 1024 * 1024)} GB"
        bytes >= 1024L * 1024 -> "${tenths(bytes, 1024L * 1024)} MB"
        bytes >= 1024L -> "${tenths(bytes, 1024L)} KB"
        else -> "$bytes bytes"
    }

    private fun tenths(bytes: Long, unit: Long): String {
        val tenthsOfUnit = (bytes * 10 + unit - 1) / unit
        return if (tenthsOfUnit % 10 == 0L) "${tenthsOfUnit / 10}" else "${tenthsOfUnit / 10}.${tenthsOfUnit % 10}"
    }

    fun iterations(count: Int): String = if (count == 1) "1 iteration" else "$count iterations"
}
