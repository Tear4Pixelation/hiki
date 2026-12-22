package io.hiki.core.find

import io.hiki.core.markdown.TextRange

/**
 * One match: [range] in its unit's [FindUnit.text]. [groups] are the regex groups (index 0 the whole match; null for a
 * group that didn't take part), [namedGroups] the named ones; a literal query has only group 0.
 */
data class FindMatch(
    val unitIndex: Int,
    val key: FindUnitKey,
    val range: TextRange,
    val groups: List<String?>,
    val namedGroups: Map<String, String?> = emptyMap(),
    /** Why it can't be replaced, or null if it can (§2.4). */
    val notReplaceable: NotReplaceableReason?,
) {
    val replaceable: Boolean get() = notReplaceable == null
    val value: String get() = groups.firstOrNull().orEmpty()
}

/** The result of one search. */
sealed interface FindResult {
    /** The matches in page order; [complete] is false when the search stopped at [FindMatcher.MAX_MATCHES]. */
    data class Found(val matches: List<FindMatch>, val complete: Boolean = true) : FindResult

    /** An empty query: nothing to show (§2.4 "Empty query"). */
    data object Empty : FindResult

    /** A regex that doesn't compile: [message] is the engine's first line without the pattern echo (§2.4). */
    data class InvalidPattern(val message: String) : FindResult

    /** The pattern ran past the time budget (§5.3, "This pattern takes too long"). */
    data object TooSlow : FindResult
}

/** A compiled query: the regex for a literal or regex [FindQuery] and the names of its groups. */
class FindPattern private constructor(val query: FindQuery, val regex: Regex, val groupNames: List<String>) {
    companion object {
        /** Compiles [query]; [FindResult.InvalidPattern] or [FindResult.Empty] when it can't be searched. */
        fun compile(query: FindQuery): Pair<FindPattern?, FindResult?> {
            if (query.isEmpty) return null to FindResult.Empty
            val options = buildSet {
                // `^` and `$` at line starts and ends inside code blocks and soft breaks (§5.2); `.` stops at a line break.
                add(RegexOption.MULTILINE)
                if (!query.matchCase) add(RegexOption.IGNORE_CASE)
            }
            val pattern = if (query.regex) query.text else Regex.escape(query.text)
            val regex = try {
                Regex(pattern, options)
            } catch (error: Exception) {
                return null to FindResult.InvalidPattern(cleanMessage(error.message, pattern))
            }
            val names = if (query.regex) namedGroupsOf(pattern) else emptyList()
            return FindPattern(query, regex, names) to null
        }

        /** The first line of an engine message without the echoed pattern ("Unclosed group near index 8"). */
        internal fun cleanMessage(message: String?, pattern: String): String {
            val firstLine = message?.lineSequence()?.firstOrNull()?.trim().orEmpty()
            val withoutEcho = firstLine.replace(pattern, "").trim().trimEnd(':', ' ').trim()
            return withoutEcho.ifEmpty { "Invalid regular expression" }
        }

        /** The names of `(?<name>…)` groups in [pattern] (not look-behinds `(?<=`, `(?<!`), skipping escapes and classes. */
        internal fun namedGroupsOf(pattern: String): List<String> {
            val names = ArrayList<String>()
            var index = 0
            var inClass = false
            while (index < pattern.length) {
                val character = pattern[index]
                when {
                    character == '\\' -> index++
                    inClass -> if (character == ']') inClass = false
                    character == '[' -> inClass = true
                    pattern.startsWith("(?<", index) && index + 3 < pattern.length && pattern[index + 3].isLetter() -> {
                        val close = pattern.indexOf('>', index + 3)
                        if (close > 0) names.add(pattern.substring(index + 3, close))
                    }
                }
                index++
            }
            return names
        }
    }
}

/**
 * The matching engine (docs/ui-find-replace.md §3, §5): each unit's segments are searched on their own, so a match
 * never crosses a block, a cell line, or a formula's edge. Matching reads through [DeadlineCharSequence], so a runaway
 * pattern ends as [FindResult.TooSlow] on every platform (§5.3).
 */
object FindMatcher {
    /** Matches kept per search (the bar shows "10,000+" from 10,000 on, §2.4; Replace all re-searches without a cap). */
    const val MAX_MATCHES: Int = 100_000

    /** The count the bar shows before it says "10,000+". */
    const val DISPLAY_CAP: Int = 10_000

    fun find(
        units: List<FindUnit>,
        query: FindQuery,
        deadline: FindDeadline = FindDeadline(FindDeadline.DEFAULT_BUDGET),
        limit: Int = MAX_MATCHES,
    ): FindResult {
        val (pattern, problem) = FindPattern.compile(query)
        if (pattern == null) return problem ?: FindResult.Empty
        val matches = ArrayList<FindMatch>()
        try {
            units.forEachIndexed { unitIndex, unit ->
                deadline.checkNow()
                for (match in matchesIn(unit, unitIndex, pattern, deadline)) {
                    if (matches.size >= limit) return FindResult.Found(matches, complete = false)
                    matches.add(match)
                }
            }
        } catch (timeout: FindTimeout) {
            return FindResult.TooSlow
        }
        return FindResult.Found(matches)
    }

    /** The matches of [pattern] in one unit (used again at replace time on the unit's current text, §6.4). */
    fun matchesIn(unit: FindUnit, unitIndex: Int, pattern: FindPattern, deadline: FindDeadline): List<FindMatch> {
        val found = ArrayList<FindMatch>()
        for (segment in unit.segments) {
            val segmentText = unit.text.substring(segment.range.start, segment.range.end)
            for (result in pattern.regex.findAll(DeadlineCharSequence(segmentText, deadline))) {
                val start = result.range.first
                val end = result.range.last + 1
                if (pattern.query.wholeWord && !FindWords.isWholeWord(segmentText, start, end)) continue
                val range = TextRange(segment.range.start + start, segment.range.start + end)
                val groups = result.groups.map { it?.value }
                val named = if (pattern.groupNames.isEmpty()) emptyMap() else pattern.groupNames.associateWith { name ->
                    runCatching { result.groups[name]?.value }.getOrNull()
                }
                found.add(FindMatch(unitIndex, unit.key, range, groups, named, unit.notReplaceableReason(range)))
            }
        }
        return found
    }
}
