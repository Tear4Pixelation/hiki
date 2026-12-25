package io.hiki.core.files

/**
 * File names (docs/files.md §2). A name belongs to the file, not to the chips that show it: renaming changes it on every
 * page. The server stores only what [clean] returns.
 */
object FileNames {
    /** The most characters (UTF-16 units) a name has. */
    const val MAX_LENGTH: Int = 200

    const val FALLBACK: String = "File"

    /** Endings longer than this are part of the name (`notes.final version`). */
    private const val MAX_ENDING: Int = 10

    private const val FORBIDDEN = "/\\:*?\"<>|"

    /**
     * [name] as it may be stored and downloaded on every system: the last path segment, without control characters,
     * invisible direction marks (which can disguise an ending) or characters a file system refuses, trimmed and at most
     * [MAX_LENGTH] long with its ending kept; null when nothing is left.
     */
    fun clean(name: String): String? {
        val segment = name.substringAfterLast('/').substringAfterLast('\\')
        val kept = buildString {
            for (character in segment) {
                when {
                    character.isWhitespace() -> append(' ')
                    character.isISOControl() || isInvisibleMark(character) -> Unit
                    character in FORBIDDEN -> append('_')
                    else -> append(character)
                }
            }
        }.trim().trimEnd('.', ' ')
        if (kept.isEmpty()) return null
        if (kept.length <= MAX_LENGTH) return kept
        val ending = dottedEnding(kept)
        return takeWhole(stemOf(kept), MAX_LENGTH - ending.length).trimEnd() + ending
    }

    /** The ending without its dot, as written (`GPX`), or "" (`Makefile`, `.gitignore`). */
    fun endingOf(name: String): String {
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot == name.lastIndex || name.length - dot - 1 > MAX_ENDING) return ""
        val ending = name.substring(dot + 1)
        return if (ending.all { it.isLetterOrDigit() }) ending else ""
    }

    /** The name without its ending and dot. */
    fun stemOf(name: String): String = name.dropLast(dottedEnding(name).length)

    /**
     * The name of an "Upload as [typed]" of the picked file [picked]: the typed name with the picked file's own ending
     * (`Hike summary` + `x81.csv` → `Hike summary.csv`); the ending isn't doubled when it was typed too.
     */
    fun uploadAs(typed: String, picked: String): String {
        val pickedName = clean(picked) ?: FALLBACK
        val typedName = clean(typed) ?: return pickedName
        val ending = dottedEnding(pickedName)
        return clean(if (typedName.endsWith(ending, ignoreCase = true)) typedName else typedName + ending) ?: pickedName
    }

    /** What the rename field's text [typed] makes of [current]: the file's ending is kept when the text has none. */
    fun renamed(typed: String, current: String): String? {
        val typedName = clean(typed) ?: return null
        return if (endingOf(typedName).isNotEmpty()) typedName else clean(typedName + dottedEnding(current))
    }

    /** [name] in at most [maxCharacters], shortened in the middle so the ending stays (`Longest na…ary.docx`). */
    fun shortened(name: String, maxCharacters: Int): String {
        if (name.length <= maxCharacters) return name
        val tailLength = (dottedEnding(name).length + SHORTENED_STEM_END).coerceAtMost(maxCharacters / 2)
        val tail = name.takeLast(tailLength).let { if (it.firstOrNull()?.isLowSurrogate() == true) it.drop(1) else it }
        return takeWhole(name, maxCharacters - tail.length - 1).trimEnd() + "…" + tail
    }

    private const val SHORTENED_STEM_END = 3

    private fun dottedEnding(name: String): String = endingOf(name).let { if (it.isEmpty()) "" else ".$it" }

    /** The first [count] units of [text], never half a surrogate pair. */
    private fun takeWhole(text: String, count: Int): String {
        val end = count.coerceIn(0, text.length)
        return if (end in 1 until text.length && text[end - 1].isHighSurrogate()) text.take(end - 1) else text.take(end)
    }

    private fun isInvisibleMark(character: Char): Boolean =
        character in '\u200B'..'\u200F' || character in '\u202A'..'\u202E' || character in '\u2060'..'\u2069' || character == '\uFEFF'
}
