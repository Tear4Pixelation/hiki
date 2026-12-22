package io.hiki.core.reminders

import io.hiki.core.markdown.InlineParser
import io.hiki.core.markdown.InlineStyle
import io.hiki.core.markdown.BlockSyntax
import io.hiki.core.model.Block
import io.hiki.core.operations.BlockTexts

/**
 * A date chip's target (docs/scheduler.md §2.2): `hiki:date/<date>[T<hh:mm><±hh:mm>][?tz=<zone>][&offset=<±hh:mm>][&remind=<tag>]`.
 *
 * - A timed chip carries **wall time with its offset**, an exact instant without a time zone database, and the IANA
 *   [zone] it was set in (display, DST-correct edits).
 * - An all-day chip has no time; as a reminder it fires at [ALL_DAY_HOUR]:00 in the recipient's zone, which the app
 *   writes as [offset] (v1: the creator is the recipient, so the creator's device zone; the server needs no zone data).
 * - [remindTag] makes the chip a reminder **for the one person whose opaque reminder tag it is** (the user's decision on
 *   Q4, 2026-12-04): everyone else's app shows a plain date chip, without a bell or state. The tag is a random value the
 *   server assigns per user ([io.hiki.core.accounts.AccountPreferences.REMINDER_TAG]); it never names the user.
 */
data class DateLink(
    val year: Int,
    val month: Int,
    val day: Int,
    /** Null: all day. */
    val hour: Int? = null,
    val minute: Int? = null,
    /** Minutes east of UTC: a timed chip's offset, or an all-day reminder's [ALL_DAY_HOUR] offset (null: none written). */
    val offsetMinutes: Int? = null,
    val zone: String? = null,
    val remindTag: String? = null,
) {
    val isAllDay: Boolean get() = hour == null
    val isReminder: Boolean get() = remindTag != null

    /** `2026-12-05`. */
    val isoDate: String get() = "${year.toString().padStart(4, '0')}-${month.pad()}-${day.pad()}"

    /** The target after `hiki:date/`. */
    fun target(): String = buildString {
        append(isoDate)
        if (hour != null) {
            append('T').append(hour.pad()).append(':').append((minute ?: 0).pad())
            append(offsetText(offsetMinutes ?: 0))
        }
        val query = buildList {
            if (zone != null) add("tz=$zone")
            if (hour == null && offsetMinutes != null) add("offset=" + offsetText(offsetMinutes))
            if (remindTag != null) add("remind=$remindTag")
        }
        if (query.isNotEmpty()) append('?').append(query.joinToString("&"))
    }

    fun url(): String = PREFIX + target()

    /**
     * When the reminder fires, epoch ms UTC: the wall time at its offset; all day at [ALL_DAY_HOUR]:00 at the written
     * offset. Null when an all-day chip has no offset (the server can't know the recipient's zone).
     */
    fun fireAtMillis(): Long? {
        val wallHour = hour ?: ALL_DAY_HOUR
        val wallMinute = if (hour == null) 0 else minute ?: 0
        val offset = offsetMinutes ?: return null
        val days = daysFromCivil(year, month, day)
        return ((days * 1440 + wallHour * 60 + wallMinute - offset) * 60_000L)
    }

    /** This chip as a plain date (no bell): what someone else's reminder chip is for everyone else. */
    fun withoutReminder(): DateLink = copy(remindTag = null)

    companion object {
        const val PREFIX: String = "hiki:date/"

        /** All-day reminders fire at 09:00 in the recipient's zone (Q15). */
        const val ALL_DAY_HOUR: Int = 9

        private val DATE = Regex("""(\d{4})-(\d{2})-(\d{2})""")
        private val TIME = Regex("""T(\d{2}):(\d{2})([+-]\d{2}:\d{2}|Z)""")
        private val TAG = Regex("""[A-Za-z0-9_-]{1,64}""")
        private val ZONE = Regex("""[A-Za-z0-9_+\-/]{1,64}""")

        /** The characters a target may hold (no spaces, no parentheses): the parser stops at anything else. */
        fun isTargetChar(character: Char): Boolean =
            character.isLetterOrDigit() || character in "-:+T?&=/_.Z"

        /** Parses a target (after `hiki:date/`), or null when it isn't a valid date link. */
        fun parse(target: String): DateLink? {
            if (target.length > 200) return null
            val path = target.substringBefore('?')
            val query = if ('?' in target) target.substringAfter('?') else ""
            val dateMatch = DATE.matchAt(path, 0) ?: return null
            val year = dateMatch.groupValues[1].toInt()
            val month = dateMatch.groupValues[2].toInt()
            val day = dateMatch.groupValues[3].toInt()
            if (year !in 1900..2999 || month !in 1..12 || day !in 1..daysInMonth(year, month)) return null
            var hour: Int? = null
            var minute: Int? = null
            var offset: Int? = null
            val rest = path.substring(dateMatch.range.last + 1)
            if (rest.isNotEmpty()) {
                val timeMatch = TIME.matchEntire(rest) ?: return null
                hour = timeMatch.groupValues[1].toInt().takeIf { it in 0..23 } ?: return null
                minute = timeMatch.groupValues[2].toInt().takeIf { it in 0..59 } ?: return null
                offset = parseOffset(timeMatch.groupValues[3]) ?: return null
            }
            var zone: String? = null
            var tag: String? = null
            if (query.isNotEmpty()) {
                for (pair in query.split('&')) {
                    val key = pair.substringBefore('=')
                    val value = pair.substringAfter('=', "")
                    when (key) {
                        "tz" -> zone = value.takeIf { ZONE.matches(it) }
                        "offset" -> if (hour == null) offset = parseOffset(value)
                        "remind" -> tag = value.takeIf { TAG.matches(it) }
                    }
                }
            }
            return DateLink(year, month, day, hour, minute, offset, zone, tag)
        }

        /** Parses a whole URL (`hiki:date/…`). */
        fun parseUrl(url: String): DateLink? = if (url.startsWith(PREFIX)) parse(url.removePrefix(PREFIX)) else null

        /** The Markdown of a chip: `[label](hiki:date/…)`. */
        fun markdown(label: String, link: DateLink): String = "[" + InlineParser.escapeLinkLabel(label) + "](" + link.url() + ")"

        fun offsetText(minutes: Int): String {
            val sign = if (minutes < 0) '-' else '+'
            val absolute = kotlin.math.abs(minutes)
            return "$sign${(absolute / 60).pad()}:${(absolute % 60).pad()}"
        }

        private fun parseOffset(text: String): Int? {
            if (text == "Z") return 0
            if (text.length != 6 || (text[0] != '+' && text[0] != '-') || text[3] != ':') return null
            val hours = text.substring(1, 3).toIntOrNull() ?: return null
            val minutes = text.substring(4, 6).toIntOrNull() ?: return null
            if (hours > 14 || minutes > 59) return null
            val total = hours * 60 + minutes
            return if (text[0] == '-') -total else total
        }

        fun daysInMonth(year: Int, month: Int): Int = when (month) {
            2 -> if ((year % 4 == 0 && year % 100 != 0) || year % 400 == 0) 29 else 28
            4, 6, 9, 11 -> 30
            else -> 31
        }

        /** Howard Hinnant's `days_from_civil`: days since 1970-01-01. */
        fun daysFromCivil(year: Int, month: Int, day: Int): Long {
            val adjustedYear = (if (month <= 2) year - 1 else year).toLong()
            val era = (if (adjustedYear >= 0) adjustedYear else adjustedYear - 399) / 400
            val yearOfEra = adjustedYear - era * 400
            val dayOfYear = (153 * (if (month > 2) month - 3 else month + 9) + 2) / 5 + day - 1
            val dayOfEra = yearOfEra * 365 + yearOfEra / 4 - yearOfEra / 100 + dayOfYear
            return era * 146_097 + dayOfEra - 719_468
        }

        /** The timed link of [epochMillis] at [offsetMinutes] (a date-and-time property's reminder, review round 1). */
        fun atInstant(epochMillis: Long, offsetMinutes: Int, zone: String?): DateLink {
            val wallMinutes = epochMillis.floorDiv(60_000L) + offsetMinutes
            val days = wallMinutes.floorDiv(1440L)
            val minuteOfDay = (wallMinutes - days * 1440L).toInt()
            // Howard Hinnant's civil_from_days.
            val shifted = days + 719_468
            val era = (if (shifted >= 0) shifted else shifted - 146_096) / 146_097
            val dayOfEra = shifted - era * 146_097
            val yearOfEra = (dayOfEra - dayOfEra / 1460 + dayOfEra / 36_524 - dayOfEra / 146_096) / 365
            val dayOfYear = dayOfEra - (365 * yearOfEra + yearOfEra / 4 - yearOfEra / 100)
            val monthIndex = (5 * dayOfYear + 2) / 153
            val day = (dayOfYear - (153 * monthIndex + 2) / 5 + 1).toInt()
            val month = (if (monthIndex < 10) monthIndex + 3 else monthIndex - 9).toInt()
            val year = (yearOfEra + era * 400 + if (month <= 2) 1 else 0).toInt()
            return DateLink(year, month, day, minuteOfDay / 60, minuteOfDay % 60, offsetMinutes, zone)
        }
    }
}

private fun Int.pad(): String = toString().padStart(2, '0')

/**
 * A date chip in a block's text with its identity (docs/scheduler.md §2.2): [chipId] is `<blockId>/<replica>@<clock>`,
 * the RTC char id of the chip's `[`, exactly as page mentions ([io.hiki.core.comments.PageMention]).
 */
data class BlockDate(val chipId: String, val link: DateLink, val label: String)

/** Date chips `[label](hiki:date/…)` in page text. */
object DateLinks {
    private const val TARGET = "hiki:date/"

    /** The date chips of [markdown] (one block's text), in order: the span's raw range and its link. */
    fun spansIn(markdown: String): List<Pair<io.hiki.core.markdown.InlineSpan, DateLink>> {
        if (!markdown.contains(TARGET)) return emptyList()
        return InlineParser.parse(markdown).spans.mapNotNull { span ->
            if (span.style != InlineStyle.Date) return@mapNotNull null
            val link = span.dateTarget?.let(DateLink::parse) ?: return@mapNotNull null
            span to link
        }
    }

    /** The date chips of [block] with their ids; empty for a deleted or fenced block or an unreadable state. */
    fun inBlock(block: Block): List<BlockDate> {
        if (block.deleted || !block.text.contains(TARGET) || BlockSyntax.of(block.text).kind.isFenced) return emptyList()
        val spans = spansIn(block.text)
        if (spans.isEmpty()) return emptyList()
        val state = BlockTexts.stateOf(block) ?: return emptyList()
        return spans.map { (span, link) ->
            BlockDate("${block.id.value}/${state.idAt(span.raw.start)}", link, block.text.substring(span.content.start, span.content.end))
        }
    }

    /** [markdown] with every date chip as its plain label (excerpts and exports). */
    fun plain(markdown: String): String {
        val spans = spansIn(markdown)
        if (spans.isEmpty()) return markdown
        return buildString {
            var index = 0
            for ((span) in spans) {
                append(markdown, index, span.raw.start)
                append(markdown.substring(span.content.start, span.content.end).replace("\\[", "[").replace("\\]", "]").replace("\\\\", "\\"))
                index = span.raw.end
            }
            append(markdown, index, markdown.length)
        }
    }
}
