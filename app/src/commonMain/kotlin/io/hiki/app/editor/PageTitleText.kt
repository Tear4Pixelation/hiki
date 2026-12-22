package io.hiki.app.editor

import io.hiki.app.sidebar.InMemoryPageTreeStore
import io.hiki.core.operations.OperationLimits

/**
 * The rules of the inline page title (docs/editor.md, "Page title"): what the field shows for a stored title, what
 * a field's text is stored as, and how typed or pasted text is cleaned.
 *
 * Decision (proposed — for user review): the stored title "Untitled" (what new pages get) is shown as an empty field
 * with the placeholder, and an empty (or blank) field is stored as "Untitled", like the sidebar's rename dialog. So a
 * new page's title field is empty and ready to type into, and the sidebar never shows an empty row.
 */
object PageTitleText {
    const val UNTITLED: String = InMemoryPageTreeStore.UNTITLED

    /** The longest title core accepts. */
    const val MAX_LENGTH: Int = OperationLimits.MAX_TITLE_LENGTH

    /** What the field shows for [storedTitle]: empty (placeholder) for "Untitled". */
    fun displayed(storedTitle: String): String = if (storedTitle == UNTITLED) "" else storedTitle

    /** What [fieldText] is stored as: trimmed, "Untitled" if nothing is left. */
    fun stored(fieldText: String): String = fieldText.trim().ifEmpty { UNTITLED }

    /**
     * One line of acceptable title text: line breaks and tabs become a space (a pasted paragraph reads as one line),
     * other control characters (which core rejects) are dropped.
     */
    fun clean(text: String): String {
        if (text.none { it.isISOControl() }) return text
        val cleaned = StringBuilder(text.length)
        var index = 0
        while (index < text.length) {
            val character = text[index]
            when {
                character == '\r' && text.getOrNull(index + 1) == '\n' -> {
                    cleaned.append(' ')
                    index++
                }
                character == '\n' || character == '\r' || character == '\t' -> cleaned.append(' ')
                character.isISOControl() -> Unit
                else -> cleaned.append(character)
            }
            index++
        }
        return cleaned.toString()
    }

    /**
     * The field's text after an edit, cleaned ([clean]) and cut to [MAX_LENGTH], with the caret's new place.
     * [caret] is the caret in [text]; characters over the limit are removed just before it, i.e. from the end of
     * what was typed or pasted there, so the rest of the title stays as it was.
     */
    fun afterEdit(text: String, caret: Int): Pair<String, Int> {
        val safeCaret = caret.coerceIn(0, text.length)
        val before = clean(text.substring(0, safeCaret))
        val after = clean(text.substring(safeCaret))
        val overflow = before.length + after.length - MAX_LENGTH
        if (overflow <= 0) return (before + after) to before.length
        val keptBefore = before.dropLast(overflow.coerceAtMost(before.length))
        val result = (keptBefore + after).take(MAX_LENGTH)
        return result to keptBefore.length.coerceAtMost(result.length)
    }
}
