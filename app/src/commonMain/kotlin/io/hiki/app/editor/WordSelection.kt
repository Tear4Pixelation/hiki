package io.hiki.app.editor

import io.hiki.core.markdown.TextRange

/*
 * The word a double-click selects (docs/editor.md §4, "Double-click on a block that is not being edited"). The editor
 * remembers the raw offset the first click hit in the formatted (inactive) layout; the second click lands in the
 * active field, where the revealed Markdown marks have moved the text, so the word is taken at the remembered offset.
 */

/**
 * The word of [text] at raw offset [offset] (a caret position): the word right of it, else the one ending there; null
 * between two non-word characters. Letters, digits, and `_`, `'`, `’` between two of them (snake_case, don't) make a
 * word; Markdown marks (`*`, `~`, `` ` ``, a leading or trailing `_`) do not, so `**bold**` gives `bold`.
 */
internal fun wordRangeAt(text: String, offset: Int): TextRange? {
    if (text.isEmpty()) return null
    val clamped = offset.coerceIn(0, text.length)
    val inside = when {
        clamped < text.length && isWordCharacter(text, clamped) -> clamped
        clamped > 0 && isWordCharacter(text, clamped - 1) -> clamped - 1
        else -> return null
    }
    var start = inside
    while (start > 0 && isWordCharacter(text, start - 1)) start--
    var end = inside + 1
    while (end < text.length && isWordCharacter(text, end)) end++
    return TextRange(start, end)
}

private fun isWordCharacter(text: String, index: Int): Boolean {
    val character = text[index]
    if (character.isLetterOrDigit()) return true
    if (character != '_' && character != '\'' && character != '’') return false
    // Joins two word characters only.
    return index > 0 && index + 1 < text.length && text[index - 1].isLetterOrDigit() && text[index + 1].isLetterOrDigit()
}

/** A primary mouse click that activated a block: where it was, for a following double-click ([wordRangeAt]). */
internal data class ActivatingClick(val blockId: io.hiki.core.model.BlockId, val rawOffset: Int, val uptimeMillis: Long, val position: androidx.compose.ui.geometry.Offset)
