package io.hiki.core.markdown

/**
 * Markdown to block texts and back (docs/callouts.md §4), shared by paste, copy, MCP and the Markdown export.
 *
 * Blocks inside quotes and callouts carry `> ` per level on their first line only ([BlockSyntax.containerDepth]);
 * Markdown carries it on every line. [join] adds it to every line and joins consecutive container blocks into one
 * blockquote; [split] cuts blockquotes out, splits their inside recursively and puts `> ` in front of each block.
 */
object MarkdownBlocks {
    private const val QUOTE = '>'

    /** Leading spaces allowed before a `>` (CommonMark). */
    private const val MAX_QUOTE_INDENT = 3

    /**
     * Splits Markdown into block texts. A blank line separates blocks; so does a line that starts a block of its own
     * (heading, list item, divider, code or math fence, `$$…$$`), and the line after a heading, divider or one-line
     * `$$…$$`. A fenced code or math block stays one block, blank lines included. Lines starting with `|` stay together
     * (a table). A blockquote (lines starting with `>`, plus lazy continuation lines of its last paragraph) becomes
     * container blocks: its inside split the same way, each block prefixed with `> `; a valid alert marker on its first
     * line becomes a callout header block in canonical form. Line breaks are normalized to `\n`; other lines join the
     * block above with a line break.
     */
    fun split(markdown: String): List<String> =
        splitLines(markdown.replace("\r\n", "\n").replace('\r', '\n').split('\n'), depth = 0)

    /**
     * [depth] is the number of blockquotes around [lines]. At [BlockSyntax.MAX_CONTAINER_DEPTH] a `>` no longer opens
     * a deeper quote and stays text: deeper nesting can't be shown anyway, and an unbounded recursion on `>>>>…`
     * would overflow the stack (security review F2).
     */
    private fun splitLines(lines: List<String>, depth: Int): List<String> {
        val blocks = ArrayList<String>()
        var current: StringBuilder? = null
        // The closing fence of the open code or math block, null outside one.
        var openFence: String? = null
        // Headings and dividers are one line in Markdown: the next line starts a new block.
        var currentIsSingleLine = false
        // Pipe rows (a table): only further pipe rows join them.
        var currentIsPipeRows = false
        fun finish() {
            current?.let { blocks.add(it.toString()) }
            current = null
        }
        fun start(line: String) {
            finish()
            current = StringBuilder(line)
            currentIsPipeRows = line.trimStart().startsWith('|')
            val kind = BlockSyntax.of(line).kind
            currentIsSingleLine = kind == BlockKind.Divider || kind == BlockKind.Heading1 || kind == BlockKind.Heading2 ||
                kind == BlockKind.Heading3 || kind == BlockKind.MathBlock
        }
        var index = 0
        while (index < lines.size) {
            val line = lines[index]
            val open = current
            val fence = openFence
            if (fence != null && open != null) {
                open.append('\n').append(line)
                if (line.trimEnd() == fence) {
                    openFence = null
                    finish()
                }
                index++
                continue
            }
            if (depth < BlockSyntax.MAX_CONTAINER_DEPTH && isQuoteLine(line)) {
                finish()
                val inner = ArrayList<String>()
                val lazy = LazyContinuation()
                while (index < lines.size) {
                    val candidate = lines[index]
                    if (isQuoteLine(candidate)) {
                        inner += stripQuote(candidate)
                    } else if (lazy.accepts(inner.lastOrNull(), candidate)) {
                        inner += candidate
                    } else {
                        break
                    }
                    lazy.track(inner.last())
                    index++
                }
                blocks += quoteBlocks(inner, depth + 1)
                continue
            }
            when {
                line.isBlank() -> finish()
                line.startsWith(BlockSyntax.FENCE) -> {
                    start(line)
                    openFence = BlockSyntax.FENCE
                }
                line.trimEnd() == BlockSyntax.MATH_FENCE -> {
                    start(line)
                    openFence = BlockSyntax.MATH_FENCE
                }
                currentIsPipeRows && open != null && line.trimStart().startsWith('|') -> open.append('\n').append(line.trimStart())
                currentIsPipeRows || line.trimStart().startsWith('|') -> start(line.trimStart())
                open == null || currentIsSingleLine || BlockSyntax.of(line).kind != BlockKind.Paragraph -> start(line)
                else -> open.append('\n').append(line)
            }
            index++
        }
        finish()
        return blocks
    }

    /**
     * Whether a line without `>` continues a blockquote (CommonMark's lazy continuation): only a paragraph line, after
     * a non-blank paragraph or list line of the quote, outside a fence.
     */
    private class LazyContinuation {
        private var openFence: String? = null

        fun track(innerLine: String) {
            val fence = openFence
            openFence = when {
                fence != null -> if (innerLine.trimEnd() == fence) null else fence
                innerLine.startsWith(BlockSyntax.FENCE) -> BlockSyntax.FENCE
                innerLine.trimEnd() == BlockSyntax.MATH_FENCE -> BlockSyntax.MATH_FENCE
                else -> null
            }
        }

        fun accepts(lastInnerLine: String?, candidate: String): Boolean {
            if (openFence != null || lastInnerLine == null || lastInnerLine.isBlank() || candidate.isBlank()) return false
            if (candidate.trimStart().startsWith('|') || BlockSyntax.of(candidate).kind != BlockKind.Paragraph) return false
            if (lastInnerLine.trimStart().startsWith('|')) return false
            val last = BlockSyntax.of(lastInnerLine).innerKind
            return last == BlockKind.Paragraph || last.isListItem
        }
    }

    /** The blocks of one blockquote whose lines, without their `>`, are [inner]; [depth] counts this quote. */
    private fun quoteBlocks(inner: List<String>, depth: Int): List<String> {
        val result = ArrayList<String>()
        var body = inner
        val first = inner.firstOrNull()
        if (first != null && Callouts.parseMarker(first, 0) != null) {
            result += Callouts.canonical(BlockSyntax.CONTAINER_MARKER + first)
            body = inner.drop(1)
        }
        for (block in splitLines(body, depth)) result += BlockSyntax.CONTAINER_MARKER + block
        return result
    }

    /** A line of a blockquote: up to three spaces, then `>`. */
    private fun isQuoteLine(line: String): Boolean {
        var spaces = 0
        while (spaces < line.length && line[spaces] == ' ') spaces++
        return spaces <= MAX_QUOTE_INDENT && spaces < line.length && line[spaces] == QUOTE
    }

    /** [line] without its leading spaces, its `>` and one space after it. */
    private fun stripQuote(line: String): String {
        val afterQuote = line.indexOf(QUOTE) + 1
        return if (afterQuote < line.length && line[afterQuote] == ' ') line.substring(afterQuote + 1) else line.substring(afterQuote)
    }

    /**
     * Markdown for the block texts [texts]. Every line of a block in a container gets its `> ` per level (an empty line
     * just `>`). Between two blocks goes a blank line carrying the levels they share (callouts.md §4); two list items
     * of the same container stay one line apart if [tightLists], and so do a callout header and the first block of its
     * body. A callout header shares only the levels above its own with the block before it, so it always starts a new
     * blockquote, and is written canonically.
     *
     * [skipBlank]: blocks with no text after their container prefix are left out (an empty one at depth 0 still
     * closes the containers before it). [lineBefore] gives an extra line to write before block `index` (MCP's block
     * markers), prefixed like the block.
     */
    fun join(
        texts: List<String>,
        tightLists: Boolean = true,
        skipBlank: Boolean = true,
        lineBefore: ((Int) -> String?)? = null,
    ): String = buildString {
        var previous: BlockSyntax? = null
        var previousDepth = 0
        for ((index, text) in texts.withIndex()) {
            val syntax = BlockSyntax.of(text)
            val depth = syntax.containerDepth
            val inner = text.substring(syntax.containerPrefixLength)
            if (skipBlank && inner.isBlank()) {
                // An empty block at the top closes the containers before it (and ends a list).
                if (depth == 0 && previous != null) {
                    previous = syntax
                    previousDepth = 0
                }
                continue
            }
            val written = if (syntax.callout != null) Callouts.canonical(text).substring(syntax.containerPrefixLength) else inner
            val before = previous
            if (before != null) {
                var shared = minOf(previousDepth, depth)
                if (syntax.callout != null) shared = minOf(shared, depth - 1)
                val tightList = tightLists && before.kind.isListItem && syntax.kind.isListItem && previousDepth == depth && shared == depth
                // A callout's header is one line: its body follows on the next line (`> [!NOTE]⏎> text`).
                val afterHeader = before.callout != null && shared >= previousDepth
                val tight = tightList || afterHeader
                append('\n')
                if (!tight) append(Containers.prefix(shared).trimEnd()).append('\n')
            }
            // Before a header the extra line stays outside its blockquote, so the marker remains the quote's first line.
            val extraDepth = if (syntax.callout != null) depth - 1 else depth
            lineBefore?.invoke(index)?.let { extra -> append(prefixed(extraDepth, extra)).append('\n') }
            written.trimEnd('\n').split('\n').forEachIndexed { lineIndex, line ->
                if (lineIndex > 0) append('\n')
                append(prefixed(depth, line))
            }
            previous = syntax
            previousDepth = depth
        }
    }

    private fun prefixed(depth: Int, line: String): String {
        if (depth == 0) return line
        val prefixedLine = Containers.prefix(depth) + line
        return if (line.isEmpty()) prefixedLine.trimEnd() else prefixedLine
    }
}
