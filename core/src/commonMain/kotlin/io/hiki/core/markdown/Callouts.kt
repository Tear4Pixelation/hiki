package io.hiki.core.markdown

/**
 * The five alert types of GitHub (docs/callouts.md §1). Only [Note], [Tip] and [Important] fold. [aliases] are the
 * other Obsidian callout words that map to the type (§1.1); the file keeps the word as written.
 */
enum class CalloutType(val markerName: String, val label: String, val foldable: Boolean, val aliases: List<String>) {
    Note("NOTE", "Note", true, listOf("INFO", "TODO", "ABSTRACT", "SUMMARY", "TLDR")),
    Tip("TIP", "Tip", true, listOf("SUCCESS", "CHECK", "DONE", "EXAMPLE", "HINT")),
    Important("IMPORTANT", "Important", true, listOf("QUESTION", "HELP", "FAQ")),
    Warning("WARNING", "Warning", false, listOf("ATTENTION")),
    Caution("CAUTION", "Caution", false, listOf("DANGER", "ERROR", "FAILURE", "FAIL", "MISSING", "BUG")),
    ;

    companion object {
        /**
         * The type written as [name] in a marker (one of the five or an Obsidian alias), case-insensitively; null for
         * anything else (including Obsidian's `quote` and `cite`, which stay plain quotes).
         */
        fun parse(name: String): CalloutType? {
            val word = name.uppercase()
            return entries.firstOrNull { type -> type.markerName == word || word in type.aliases }
        }
    }
}

/** Obsidian's fold marker after `[!TYPE]`: none (not foldable), `+` (expanded) or `-` (collapsed). */
enum class CalloutFold(val marker: String) {
    None(""),
    Expanded("+"),
    Collapsed("-"),
}

/**
 * The alert marker of a callout header block (`> [!NOTE]- Title`), with offsets into the block's text. [fold] is
 * always [CalloutFold.None] for a type that does not fold, even if the text has a `+` or `-` (callouts.md §1).
 */
data class CalloutHeader(
    val type: CalloutType,
    val fold: CalloutFold,
    /** Offset of `[!`. */
    val markerStart: Int,
    /** Offset after `]` and the fold character, if any. */
    val markerEnd: Int,
    /** Offset of the title (after the one space); the text's length if there is none. Equals `BlockSyntax.prefixEnd`. */
    val titleStart: Int,
    /** The word as written between `[!` and `]` (`note`, `INFO`, `bug`, …); [type]'s marker name by default. */
    val word: String = type.markerName,
) {
    /** True if [word] is an Obsidian alias rather than the type's own name. */
    val isAlias: Boolean get() = !word.equals(type.markerName, ignoreCase = true)

    /** The name shown when there is no title: the type's label, or the alias word capitalised ("Info", "Bug"). */
    val label: String get() = if (isAlias) word.lowercase().replaceFirstChar { it.uppercase() } else type.label

    /** True if the header starts collapsed. */
    val startsCollapsed: Boolean get() = fold == CalloutFold.Collapsed

    /** The title as written (Markdown), or the type's label when there is none. */
    fun displayTitle(text: String): String = text.substring(titleStart).trim().ifEmpty { label }

    /** The written title (Markdown, may be empty). */
    fun title(text: String): String = text.substring(titleStart)
}

/** Callout header texts (docs/callouts.md, callouts-api.md). */
object Callouts {
    private const val OPEN = "[!"

    /** The header of [text], or null if it is not a callout header block. */
    fun header(text: String): CalloutHeader? = BlockSyntax.of(text).callout

    /**
     * A canonical header block text: [depth] container levels, the uppercase [word] (the type's name unless an Obsidian
     * alias of [type] is kept), the fold marker only if foldable.
     */
    fun headerText(
        depth: Int,
        type: CalloutType,
        fold: CalloutFold = CalloutFold.None,
        title: String = "",
        word: String = type.markerName,
    ): String = buildString {
        val written = word.uppercase().takeIf { CalloutType.parse(it) == type } ?: type.markerName
        append(Containers.prefix(depth.coerceAtLeast(1)))
        append(OPEN).append(written).append(']')
        if (type.foldable) append(fold.marker)
        if (title.isNotEmpty()) append(' ').append(title)
    }

    /** [text] with its header in canonical form (an alias word stays, uppercase); any other text unchanged. */
    fun canonical(text: String): String {
        val syntax = BlockSyntax.of(text)
        val header = syntax.callout ?: return text
        return headerText(syntax.containerDepth, header.type, header.fold, header.title(text), header.word)
    }

    /**
     * The header [text] with type [type] (a type that does not fold drops the fold marker; an alias word is replaced by
     * the type's name); null if not a header.
     */
    fun withType(text: String, type: CalloutType): String? {
        val syntax = BlockSyntax.of(text)
        val header = syntax.callout ?: return null
        return headerText(syntax.containerDepth, type, header.fold, header.title(text))
    }

    /** The header [text] with fold [fold]; unchanged for a type that does not fold; null if not a header. */
    fun withFold(text: String, fold: CalloutFold): String? {
        val syntax = BlockSyntax.of(text)
        val header = syntax.callout ?: return null
        if (!header.type.foldable) return text
        return headerText(syntax.containerDepth, header.type, fold, header.title(text), header.word)
    }

    /**
     * Typing into a header's title (the editor hides the marker, so the title is all the user sees): the fix that keeps
     * [after], the header [before] once edited, a header. Text typed right after the marker (`> [!NOTE]` + `abc`
     * would be `> [!NOTE]abc`, a plain quote, §1) gets the one space in front of it; a title emptied down to spaces
     * loses them (`> [!NOTE] ` becomes `> [!NOTE]`). Null if [before] is not a header, [after] no longer starts with
     * its marker (the container prefix and the fold character included), or nothing needs fixing. A fold character
     * typed right after the marker of an empty header stays (it is still a header: the Markdown shortcut).
     */
    fun titleFix(before: String, after: String): TitleFix? {
        if (after == before) return null
        val header = header(before) ?: return null
        val markerEnd = header.markerEnd
        if (after.length <= markerEnd || !after.startsWith(before.substring(0, markerEnd))) return null
        val rest = after.substring(markerEnd)
        if (rest.all { it == ' ' }) return TitleFix(markerEnd, after.length, "")
        if (header(after) != null) return null
        if (rest[0] == '\n') return null
        return TitleFix(markerEnd, markerEnd, " ")
    }

    /** The replacement [titleFix] asks for: `[start, end)` of the edited text becomes [inserted]. */
    data class TitleFix(val start: Int, val end: Int, val inserted: String) {
        /** [text] with the fix applied. */
        fun applyTo(text: String): String = text.replaceRange(start, end, inserted)

        /** Where an offset of the edited text is after the fix. */
        fun moved(offset: Int): Int = when {
            offset <= start -> offset
            offset >= end -> offset - (end - start) + inserted.length
            else -> start + inserted.length
        }
    }

    /**
     * The marker at the start of [inner] (a block's text after its container prefix, which is [offset] long): `[!TYPE]`,
     * an optional `+`/`-`, then the end of the line or one space before the title. Null for anything else, which then
     * reads as a plain quote (callouts.md §1).
     */
    internal fun parseMarker(inner: String, offset: Int): CalloutHeader? {
        if (!inner.startsWith(OPEN)) return null
        val close = inner.indexOf(']', OPEN.length)
        if (close < 0) return null
        val word = inner.substring(OPEN.length, close)
        val type = CalloutType.parse(word) ?: return null
        var markerEnd = close + 1
        var fold = CalloutFold.None
        if (markerEnd < inner.length && (inner[markerEnd] == '+' || inner[markerEnd] == '-')) {
            fold = if (inner[markerEnd] == '+') CalloutFold.Expanded else CalloutFold.Collapsed
            markerEnd++
        }
        val titleStart = when {
            markerEnd == inner.length || inner[markerEnd] == '\n' -> markerEnd
            inner[markerEnd] == ' ' -> markerEnd + 1
            else -> return null
        }
        return CalloutHeader(
            type = type,
            fold = if (type.foldable) fold else CalloutFold.None,
            markerStart = offset,
            markerEnd = offset + markerEnd,
            titleStart = offset + titleStart,
            word = word,
        )
    }
}
