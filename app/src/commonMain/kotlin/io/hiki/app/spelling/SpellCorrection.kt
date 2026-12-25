package io.hiki.app.spelling

import io.hiki.core.markdown.InlineParser
import io.hiki.core.markdown.InlineStyle
import io.hiki.core.markdown.ParsedBlock
import io.hiki.core.text.Surrogates
import io.hiki.core.text.TextDiff

/** One raw edit: `[start, end)` becomes [replacement]. [caret] is where the caret belongs afterwards. */
data class SpellEdit(val start: Int, val end: Int, val replacement: String, val caret: Int) {
    fun applyTo(raw: String): String = raw.replaceRange(start, end, replacement)
}

/**
 * Writes a correction into a raw text and keeps the formatting: only the letters that differ change, and new ones take
 * the formatting of the letter before them ("**wcih**tig" becomes "**wich**tig").
 */
internal object SpellCorrection {
    /** The edit that turns the raw range `[start, end)` of [raw] into [replacement], or null if nothing changes. */
    fun edit(raw: String, start: Int, end: Int, replacement: String, kind: SpellTextKind = SpellTextKind.Block): SpellEdit? {
        val before = CheckableText.of(raw, kind)
        val plain = before.plainRangeOf(start, end)
        if (plain.isEmpty) return null
        val word = before.text.substring(plain.start, plain.end)
        val expected = before.text.replaceRange(plain.start, plain.end, composedText(replacement))
        val letters = List(plain.length) { i -> before.rawStartOf(plain.start + i) until before.rawEndOf(plain.start + i) }
        val lineStart = if (kind == SpellTextKind.Cell) raw.lastIndexOf('\n', start - 1) + 1 else 0
        val lineEnd = if (kind == SpellTextKind.Cell) raw.indexOf('\n', end).let { if (it < 0) raw.length else it } else raw.length
        val parsed = if (kind == SpellTextKind.Plain) null else InlineParser.parse(raw.substring(lineStart, lineEnd))
        val candidates = sequenceOf(
            TextDiff.hunks(word, replacement),
            listOf(TextDiff.Hunk(0, word.length, replacement)),
        ).map { hunks -> write(raw, lineStart, parsed, letters, hunks) }
        // The first one that reads as expected; else the plainest (the new word may itself look like an address).
        val corrected = candidates.firstOrNull { CheckableText.of(it, kind).text == expected } ?: candidates.last()
        return if (corrected == raw) null else smallestEdit(raw, corrected, end)
    }

    private val MARKED_STYLES = setOf(InlineStyle.Bold, InlineStyle.Italic, InlineStyle.Strikethrough)

    /** [raw] with [hunks] applied to its visible [letters]; [parsed] is the line at [lineStart], null for plain text. */
    private fun write(raw: String, lineStart: Int, parsed: ParsedBlock?, letters: List<IntRange>, hunks: List<TextDiff.Hunk>): String {
        val deleted = BooleanArray(raw.length)
        val inserted = HashMap<Int, String>()
        val escapes = parsed?.escapes?.mapTo(HashSet()) { it + lineStart }.orEmpty()
        for (hunk in hunks) {
            for (i in hunk.start until hunk.start + hunk.deleteLength) {
                for (offset in letters[i]) deleted[offset] = true
                if (letters[i].first - 1 in escapes) deleted[letters[i].first - 1] = true
            }
            if (hunk.insertText.isEmpty()) continue
            val at = when {
                hunk.deleteLength > 0 -> letters[hunk.start].first
                hunk.start > 0 -> letters[hunk.start - 1].last + 1
                else -> letters.first().first.let { if (it - 1 in escapes) it - 1 else it }
            }
            val atContentStart = parsed != null && at == lineStart + parsed.prefix.end
            inserted[at] = if (parsed == null) hunk.insertText else escaped(hunk.insertText, atContentStart)
        }
        for (span in parsed?.spans.orEmpty()) {
            if (span.style !in MARKED_STYLES) continue
            val content = lineStart + span.content.start until lineStart + span.content.end
            if (content.any { !deleted[it] } || inserted.keys.any { it in content }) continue
            for (offset in lineStart + span.raw.start until lineStart + span.raw.end) deleted[offset] = true
        }
        return buildString {
            for (offset in 0..raw.length) {
                inserted[offset]?.let(::append)
                if (offset < raw.length && !deleted[offset]) append(raw[offset])
            }
        }
    }

    /** [text] so that it reads as typed: no formatting, link, formula or block syntax comes out of it. */
    private fun escaped(text: String, atContentStart: Boolean): String = buildString {
        val numberEnd = text.indexOfFirst { !it.isDigit() }
        for (i in text.indices) {
            val character = text[i]
            val startsBlock = atContentStart && ((i == 0 && character in "#>-+") || (character == '.' && i > 0 && i == numberEnd))
            if (startsBlock || character in "\\*_~`[]$" || (character == '{' && text.getOrNull(i + 1) == '=')) append('\\')
            append(character)
        }
    }

    private fun smallestEdit(before: String, after: String, end: Int): SpellEdit {
        val shorter = minOf(before.length, after.length)
        var prefix = 0
        while (prefix < shorter && before[prefix] == after[prefix]) prefix++
        var suffix = 0
        while (suffix < shorter - prefix && before[before.length - 1 - suffix] == after[after.length - 1 - suffix]) suffix++
        if (Surrogates.splitsPair(before, prefix) || Surrogates.splitsPair(after, prefix)) prefix--
        if (Surrogates.splitsPair(before, before.length - suffix) || Surrogates.splitsPair(after, after.length - suffix)) suffix--
        val caret = (end + after.length - before.length).coerceIn(prefix, after.length)
        return SpellEdit(prefix, before.length - suffix, after.substring(prefix, after.length - suffix), caret)
    }
}
