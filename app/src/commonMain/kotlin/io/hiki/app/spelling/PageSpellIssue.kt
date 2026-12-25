package io.hiki.app.spelling

import io.hiki.core.find.FindUnitKey

/**
 * One issue in a block: `[start, end)` are offsets into the block's raw text, like the find bar's matches. [word] is
 * the text the user sees there, without formatting.
 */
data class PageSpellIssue(
    val start: Int,
    val end: Int,
    val kind: SpellIssueKind,
    val rule: String,
    val message: String,
    val replacements: List<String>,
    val word: String,
    /** The language it was checked in, "de" or a variant such as "en-GB". */
    val language: String,
    /** Whether [word] starts a sentence, where "hiki" may be written "Hiki". */
    val startsSentence: Boolean,
    /** Stays the same on an open page while the issue moves with edits elsewhere or is found again; 0: not yet given. */
    val id: Long = 0,
)

/** An issue and the text it is in, for the list of the whole page. */
data class PageSpellEntry(val key: FindUnitKey, val issue: PageSpellIssue)

/** These issues, found by a new check, with the ids that the same mistakes had in [former]; new ones from [newId]. */
internal fun List<PageSpellIssue>.withIdsOf(former: List<PageSpellIssue>, newId: () -> Long): List<PageSpellIssue> {
    val left = former.toMutableList()
    fun take(isSame: (PageSpellIssue) -> Boolean): Long? = left.indexOfFirst(isSame).takeIf { it >= 0 }?.let { left.removeAt(it).id }
    // Exact places first, so that of two equal words the right one keeps its id.
    val atPlace = map { issue -> take { it.start == issue.start && it.isSameMistake(issue) } }
    return mapIndexed { i, issue -> issue.copy(id = atPlace[i] ?: take { it.isSameMistake(issue) } ?: newId()) }
}

private fun PageSpellIssue.isSameMistake(other: PageSpellIssue): Boolean = kind == other.kind && rule == other.rule && word == other.word

/** The engine's [issues] in this text as issues in the raw text, without those that must not be shown. */
internal fun CheckableText.toPageIssues(issues: List<SpellIssue>, language: String): List<PageSpellIssue> =
    issues.mapNotNull { issue ->
        val raw = rawRangeOf(issue.start, issue.end) ?: return@mapNotNull null
        when (issue.kind) {
            SpellIssueKind.Spelling -> if (isExemptWord(issue.start, issue.end)) return@mapNotNull null
            // "a `foo`": whether it should be "an" depends on what was replaced.
            SpellIssueKind.Grammar -> if (isNextToReplaced(issue.start, issue.end)) return@mapNotNull null
        }
        val word = text.substring(issue.start, issue.end)
        PageSpellIssue(
            raw.start, raw.end, issue.kind, issue.rule, issue.message,
            issue.replacements.distinct().filter { it != word }, word, language, startsSentence(issue.start),
        )
    }.distinct().sortedWith(compareBy({ it.start }, { it.end }))

/** Words with digits and all-caps words, also when the engine reports only a part of them. */
private fun CheckableText.isExemptWord(start: Int, end: Int): Boolean {
    var from = start
    while (from > 0 && text[from - 1].isWordCharacter()) from--
    var to = end
    while (to < text.length && text[to].isWordCharacter()) to++
    val word = text.substring(from, to)
    return word.any { it.isDigit() } || (word.count { it.isUpperCase() } >= 2 && word.none { it.isLowerCase() })
}

private fun CheckableText.isNextToReplaced(start: Int, end: Int): Boolean {
    var before = start - 1
    while (before >= 0 && text[before].isWhitespace()) before--
    var after = end
    while (after < text.length && text[after].isWhitespace()) after++
    return (before >= 0 && isReplaced(before)) || (after < text.length && isReplaced(after))
}

private fun CheckableText.startsSentence(start: Int): Boolean {
    var before = start - 1
    while (before >= 0 && (text[before].isWhitespace() || text[before] in "\"'“”„‚‘’«»([{¿¡")) before--
    return before < 0 || text[before] in ".!?…:"
}
