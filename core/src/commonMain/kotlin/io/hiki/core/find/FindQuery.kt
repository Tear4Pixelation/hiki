package io.hiki.core.find

/**
 * What the find bar searches for (docs/ui-find-replace.md §5.1): [text] literally, or as a Kotlin [Regex] pattern with
 * [regex]; [matchCase] off folds case (Unicode); [wholeWord] keeps only matches that start and end on a word boundary
 * (Hiki's word rule, [FindWords]), checked on the match in regex mode too.
 */
data class FindQuery(
    val text: String,
    val matchCase: Boolean = false,
    val wholeWord: Boolean = false,
    val regex: Boolean = false,
) {
    val isEmpty: Boolean get() = text.isEmpty()
}

/**
 * What is searched and replaced (user decision 2026-12-13): each flag turns a kind of content on or off. The UI's scope
 * menu (docs/ui-find-replace.md, revised) edits it; the defaults are the approved ones.
 *
 * - [math]: inline math `$…$` (its LaTeX source) and math blocks. Off: inline math is skipped like a chip (a match never
 *   runs through it), math blocks are not searched.
 * - [codeBlocks]: fenced code blocks (their lines, not the fences). Inline code is ordinary text and always searched.
 * - [tableCells]: the cells of table blocks.
 * - [callouts]: callout headers' titles and every block inside a callout.
 * - [linkText]: the shown text of page links (the page's title or custom label) and web links' text.
 * - [imageCaptions]: image blocks' captions (their alt text).
 * - [embeddedBlocks]: the blocks shown by embed blocks. Replacing in them edits their source page when the user may
 *   edit it (§3.2, Q19 approved 2026-12-13), in the same compound operation; off by default for that reason.
 *
 * The scope limits find and replace alike (§3.2, Q15 approved): the count always equals what Replace all touches,
 * except for parts that can never be replaced (page-link titles, chips, embeds of view-only pages), found and skipped.
 * Kept as the personal setting `ui.findScope` (Q17 approved): [encode] / [decode].
 */
data class FindScope(
    val math: Boolean = true,
    val codeBlocks: Boolean = true,
    val tableCells: Boolean = true,
    val callouts: Boolean = true,
    val linkText: Boolean = true,
    val imageCaptions: Boolean = true,
    val embeddedBlocks: Boolean = false,
) {
    val isDefault: Boolean get() = this == Default

    /** A stable text form for a settings value (`ui.findScope`): the names of the flags that are on, comma-separated. */
    fun encode(): String = FLAGS.filter { (_, flag) -> flag(this) }.joinToString(",") { (name, _) -> name }

    companion object {
        val Default = FindScope()

        private val FLAGS: List<Pair<String, (FindScope) -> Boolean>> = listOf(
            "math" to { scope -> scope.math },
            "code" to { scope -> scope.codeBlocks },
            "tables" to { scope -> scope.tableCells },
            "callouts" to { scope -> scope.callouts },
            "links" to { scope -> scope.linkText },
            "images" to { scope -> scope.imageCaptions },
            "embeds" to { scope -> scope.embeddedBlocks },
        )

        /** The scope [encode] wrote; [Default] for null. Unknown names are ignored. */
        fun decode(value: String?): FindScope {
            if (value == null) return Default
            val names = value.split(',').map { it.trim() }.toSet()
            return FindScope(
                math = "math" in names,
                codeBlocks = "code" in names,
                tableCells = "tables" in names,
                callouts = "callouts" in names,
                linkText = "links" in names,
                imageCaptions = "images" in names,
                embeddedBlocks = "embeds" in names,
            )
        }
    }
}

/** Hiki's word characters (the editor's `wordRangeAt` rule): letters and digits; `_ ' ’` only between two of them. */
object FindWords {
    fun isWordCharacter(text: CharSequence, index: Int): Boolean {
        if (index !in text.indices) return false
        val character = text[index]
        if (character.isLetterOrDigit()) return true
        if (character != '_' && character != '\'' && character != '’') return false
        return index > 0 && index + 1 < text.length && text[index - 1].isLetterOrDigit() && text[index + 1].isLetterOrDigit()
    }

    /**
     * Whole word (§5.1): the match's first and last characters are word characters and the characters just outside it
     * are not. An empty match never is.
     */
    fun isWholeWord(text: CharSequence, start: Int, end: Int): Boolean {
        if (end <= start) return false
        return isWordCharacter(text, start) && isWordCharacter(text, end - 1) &&
            !isWordCharacter(text, start - 1) && !isWordCharacter(text, end)
    }
}
