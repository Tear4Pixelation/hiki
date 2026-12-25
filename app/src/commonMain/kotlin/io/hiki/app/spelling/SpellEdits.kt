package io.hiki.app.spelling

import io.hiki.core.markdown.TextRange
import io.hiki.core.text.TextDiff

/** Above this many changed characters an edit counts as one change: the exact difference isn't worth its time. */
private const val MAX_DIFFED_LENGTH = 200

/** What turned [before] into [after], in order. */
internal fun textChanges(before: String, after: String): List<TextDiff.Hunk> {
    val (prefix, suffix) = sharedEnds(before, after)
    val deleted = before.length - prefix - suffix
    val inserted = after.length - prefix - suffix
    return when {
        deleted == 0 && inserted == 0 -> emptyList()
        deleted == 0 || inserted == 0 || maxOf(deleted, inserted) > MAX_DIFFED_LENGTH ->
            listOf(TextDiff.Hunk(prefix, deleted, after.substring(prefix, after.length - suffix)))
        else -> TextDiff.hunks(before, after)
    }
}

/** The part of [after] that differs from [before]; empty where something was only deleted. */
internal fun changedRange(before: String, after: String): TextRange {
    val (prefix, suffix) = sharedEnds(before, after)
    return TextRange(prefix, after.length - suffix)
}

/** Whether at least half of the longer text is shared, so what was known about [before] still holds for [after]. */
internal fun isMostlySame(before: String, after: String): Boolean {
    val (prefix, suffix) = sharedEnds(before, after)
    return (prefix + suffix) * 2 >= maxOf(before.length, after.length)
}

/**
 * The issues of [before] at their places in [after]. Those whose text was edited are left out, as are words that got
 * another letter at an end; the next check decides about them.
 */
internal fun List<PageSpellIssue>.movedBy(before: String, after: String): List<PageSpellIssue> {
    if (isEmpty() || before == after) return this
    val changes = textChanges(before, after)
    return mapNotNull { issue ->
        var shift = 0
        for (change in changes) {
            val changeEnd = change.start + change.deleteLength
            val delta = change.insertText.length - change.deleteLength
            when {
                changeEnd <= issue.start -> shift += delta
                change.start < issue.end -> return@mapNotNull null
            }
        }
        val start = issue.start + shift
        val end = issue.end + shift
        val grewAtStart = after.isWordAt(start - 1) && after.isWordAt(start) && !before.isWordAt(issue.start - 1)
        val grewAtEnd = after.isWordAt(end) && after.isWordAt(end - 1) && !before.isWordAt(issue.end)
        if (grewAtStart || grewAtEnd) null else issue.copy(start = start, end = end)
    }
}

/** The word [offset] is in or directly after; empty if there is none. */
internal fun wordAround(text: String, offset: Int): TextRange {
    val at = offset.coerceIn(0, text.length)
    var start = at
    while (text.isWordAt(start - 1)) start--
    if (start == at) return TextRange(at, at)
    var end = at
    while (text.isWordAt(end)) end++
    return TextRange(start, end)
}

private fun String.isWordAt(offset: Int): Boolean = getOrNull(offset)?.isWordCharacter() == true

/** The lengths of the common start and the common end (which don't overlap). */
private fun sharedEnds(before: String, after: String): Pair<Int, Int> {
    val shorter = minOf(before.length, after.length)
    var prefix = 0
    while (prefix < shorter && before[prefix] == after[prefix]) prefix++
    var suffix = 0
    while (suffix < shorter - prefix && before[before.length - 1 - suffix] == after[after.length - 1 - suffix]) suffix++
    return prefix to suffix
}
