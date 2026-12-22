package io.hiki.core.markdown

import io.hiki.core.databases.DATABASE_INFO_STRING
import io.hiki.core.embeds.EMBED_INFO_STRING

/**
 * The block kinds of the editor (VISION.md §1, "Editor decisions"). Blocks stay Markdown-native: the kind is derived
 * from the start of the block's text, never stored separately. [prefix] is the canonical syntax a new block of this
 * kind starts with (the parser accepts some variants, see [BlockSyntax.of]).
 */
enum class BlockKind(val prefix: String) {
    Paragraph(""),
    Heading1("# "),
    Heading2("## "),
    Heading3("### "),
    BulletItem("- "),
    NumberedItem("1. "),
    Checkbox("- [ ] "),
    Quote("> "),

    /** A fenced code block: "```lang", the code lines, "```". Multi-line within one block. */
    CodeBlock("```"),

    /**
     * A display-math block (LaTeX): a "$$" line, the LaTeX lines, a "$$" line; multi-line within one block like
     * [CodeBlock]. A single line "$$…$$" is one too (see [BlockSyntax.of]).
     */
    MathBlock("$$"),

    /** A horizontal rule: the text is exactly "---". */
    Divider("---"),

    /**
     * A GFM pipe table (docs/ui-tables.md): the first line starts with `|`, the second is a delimiter row
     * ([TableMarkdown.isTable]). Atomic in the editor like a database block: edited cell by cell, never as text.
     */
    Table("|"),

    /**
     * An image (docs/images.md §2): the whole text is one `![alt](target "title"){height=480}` ([ImageMarkdown]). Atomic
     * in the editor like a table: alt text, width and the picture change through the UI, never as text.
     */
    Image("!["),
    ;

    /** Tables and images: whole blocks edited through their UI, never as text (no caret, no merge, no "Turn into"). */
    val isAtomic: Boolean get() = this == Table || this == Image

    /** Bulleted, numbered and checkbox items: they continue on Enter and can be indented with Tab. */
    val isListItem: Boolean get() = this == BulletItem || this == NumberedItem || this == Checkbox

    /** Code and math blocks: an opening and a closing fence around literal content (no inline formatting). */
    val isFenced: Boolean get() = this == CodeBlock || this == MathBlock

    /** The fence line of a [isFenced] kind (`` ``` `` or `$$`). */
    val fence: String get() = if (this == MathBlock) BlockSyntax.MATH_FENCE else BlockSyntax.FENCE
}

/**
 * The block-level syntax at the start (and, for code and math blocks, the end) of a block's text.
 *
 * - [prefixEnd]: end of the leading syntax. List indentation plus the marker (`  - [x] `), the heading or quote marker,
 *   the whole `---` of a divider, or the opening fence line of a code or math block including its line break (just
 *   `$$` for a single-line math block).
 * - [suffixStart]: start of the closing fence of a code or math block, including the line break before it; [textLength]
 *   otherwise (and for an unclosed fence). The content is `[prefixEnd, suffixStart)`: for a math block, the LaTeX source
 *   the UI renders ([mathSource]).
 */
data class BlockSyntax(
    val kind: BlockKind,
    val prefixEnd: Int,
    val suffixStart: Int,
    val textLength: Int,
    /** Nesting level of a list item: two leading spaces per level. Always 0 for other kinds. */
    val indentLevel: Int = 0,
    /** The marker without indentation (`- `, `* `, `3. `, `- [x] `); the whole prefix for other kinds. */
    val marker: String = "",
    /** A checked checkbox (`- [x] `). */
    val checked: Boolean = false,
    /** The number written in a numbered item (`3. ` → 3); 0 for other kinds. */
    val writtenNumber: Int = 0,
    /** The info string after the opening fence of a code block (its language), trimmed. */
    val codeLanguage: String = "",
    /**
     * How many quote or callout containers the block is in: the number of `> ` its text starts with (docs/callouts.md
     * §2.2). Only the first line carries them.
     */
    val containerDepth: Int = 0,
    /** The alert marker of a callout header block (`> [!NOTE] Title`, kind [BlockKind.Quote]); null otherwise. */
    val callout: CalloutHeader? = null,
    /**
     * The kind of the text after the container prefix: [BlockKind.Paragraph] for `> text` (whose [kind] is
     * [BlockKind.Quote], as before nesting) and for a callout header; [kind] otherwise.
     */
    val innerKind: BlockKind = kind,
) {
    val prefix: TextRange get() = TextRange(0, prefixEnd)
    val suffix: TextRange get() = TextRange(suffixStart, textLength)
    val content: TextRange get() = TextRange(prefixEnd, suffixStart)

    /** Length of the container prefix (`> ` per level) at the start of the text. */
    val containerPrefixLength: Int get() = containerDepth * CONTAINER_MARKER.length

    /**
     * Where a list item's marker starts: its container prefix plus its leading spaces (so `text.substring(0,
     * indentationLength)` is everything before the marker); for other kinds `prefixEnd - marker.length`.
     */
    val indentationLength: Int get() = prefixEnd - marker.length

    /** The leading spaces of a list item, without the container prefix. */
    val indentationSpaces: Int get() = indentationLength - containerPrefixLength

    /** A callout header block. */
    val isCalloutHeader: Boolean get() = callout != null

    /** True if the block has no content: only its prefix (and suffix). */
    val isEmpty: Boolean get() = content.isEmpty

    /**
     * A database block (docs/databases.md D1.1): a code block whose info string is `hiki-database`. The editor treats it
     * as atomic (no caret inside, no merge, no "Turn into"); its text is the view config, never edited as text.
     */
    val isDatabase: Boolean get() = kind == BlockKind.CodeBlock && codeLanguage == DATABASE_INFO_STRING && containerDepth == 0

    /**
     * An embed block (docs/embeds.md §2.1): a code block whose info string is `hiki-embed`. Atomic in the editor like a
     * database block; its text is the embed config (`io.hiki.core.embeds.EmbedConfigCodec`), never edited as text.
     */
    val isEmbed: Boolean get() = kind == BlockKind.CodeBlock && codeLanguage == EMBED_INFO_STRING && containerDepth == 0

    /** Whether a code block ends with a closing fence. */
    val isClosedCodeBlock: Boolean get() = kind == BlockKind.CodeBlock && suffixStart < textLength

    /** Whether a math block ends with a closing `$$` (always true for the single-line form). */
    val isClosedMathBlock: Boolean get() = kind == BlockKind.MathBlock && suffixStart < textLength

    /** A math block written on one line, `$$x^2$$` (prefix and suffix are just the two `$$`). */
    val isSingleLineMathBlock: Boolean get() = isClosedMathBlock && !marker.endsWith('\n')

    /** The LaTeX source of a math block (between its fences); null for other kinds. */
    val mathSource: TextRange? get() = if (kind == BlockKind.MathBlock) content else null

    companion object {
        /** One indentation level of a list item. */
        const val INDENT_UNIT = "  "

        const val FENCE = "```"

        /** The fence of a math block. */
        const val MATH_FENCE = "$$"
        private const val MAX_NUMBER_DIGITS = 9

        /** One container level (quote or callout) at the start of a block's text. */
        const val CONTAINER_MARKER = "> "

        /** The deepest container nesting; further `> ` are text. */
        const val MAX_CONTAINER_DEPTH = 8

        /** The number of `> ` at the start of [text] (at most [MAX_CONTAINER_DEPTH]). */
        fun containerDepthOf(text: String): Int {
            var depth = 0
            while (depth < MAX_CONTAINER_DEPTH && text.startsWith(CONTAINER_MARKER, depth * CONTAINER_MARKER.length)) depth++
            return depth
        }

        /**
         * Parses the block-level syntax of [text] (only its start and, for code and math blocks, its last line). A
         * container prefix (`> ` per level, docs/callouts.md) comes first; the rest is parsed as a block of its own, except
         * that tables and database blocks exist only outside containers.
         */
        fun of(text: String): BlockSyntax {
            val depth = containerDepthOf(text)
            if (depth == 0) return bare(text, topLevel = true)
            val length = text.length
            val prefixLength = depth * CONTAINER_MARKER.length
            val inner = text.substring(prefixLength)
            Callouts.parseMarker(inner, prefixLength)?.let { header ->
                return BlockSyntax(
                    kind = BlockKind.Quote,
                    prefixEnd = header.titleStart,
                    suffixStart = length,
                    textLength = length,
                    marker = text.substring(0, header.titleStart),
                    containerDepth = depth,
                    callout = header,
                    innerKind = BlockKind.Paragraph,
                )
            }
            val innerSyntax = bare(inner, topLevel = false)
            val prefixEnd = innerSyntax.prefixEnd + prefixLength
            return innerSyntax.copy(
                kind = if (innerSyntax.kind == BlockKind.Paragraph) BlockKind.Quote else innerSyntax.kind,
                prefixEnd = prefixEnd,
                suffixStart = innerSyntax.suffixStart + prefixLength,
                textLength = length,
                // A list item's marker is its own; every other kind's marker is its whole prefix.
                marker = if (innerSyntax.kind.isListItem) innerSyntax.marker else text.substring(0, prefixEnd),
                containerDepth = depth,
                innerKind = innerSyntax.kind,
            )
        }

        /** [text] without a container prefix; [topLevel] false inside a container (no tables there). */
        private fun bare(text: String, topLevel: Boolean): BlockSyntax {
            val length = text.length
            if (text.startsWith(FENCE)) return codeBlock(text)
            if (text.startsWith(MATH_FENCE)) mathBlock(text)?.let { return it }
            if (topLevel && TableMarkdown.isTable(text)) return BlockSyntax(BlockKind.Table, 0, length, length)
            // Images, like tables, are top-level only for now (atomic blocks with no container prefix).
            if (topLevel && text.startsWith(BlockKind.Image.prefix) && ImageMarkdown.parse(text) != null) {
                return BlockSyntax(BlockKind.Image, 0, length, length)
            }
            if (text == BlockKind.Divider.prefix) return BlockSyntax(BlockKind.Divider, length, length, length, marker = text)
            // A quote is a container (`of`); `> ` left after the deepest level is text.
            for (kind in listOf(BlockKind.Heading3, BlockKind.Heading2, BlockKind.Heading1)) {
                if (text.startsWith(kind.prefix)) {
                    return BlockSyntax(kind, kind.prefix.length, length, length, marker = kind.prefix)
                }
            }
            return listItem(text) ?: BlockSyntax(BlockKind.Paragraph, 0, length, length)
        }

        private fun codeBlock(text: String): BlockSyntax {
            val length = text.length
            val firstLineEnd = text.indexOf('\n')
            if (firstLineEnd < 0) {
                return BlockSyntax(BlockKind.CodeBlock, length, length, length, marker = text, codeLanguage = text.drop(FENCE.length).trim())
            }
            return fenced(text, BlockKind.CodeBlock).copy(codeLanguage = text.substring(FENCE.length, firstLineEnd).trim())
        }

        /**
         * A math block, or null for a paragraph that merely starts with `$$` ("$$5 off"): the first line must be exactly
         * `$$` (trailing spaces allowed), or the whole text one line `$$…$$` whose LaTeX is not blank and holds no `$$`.
         */
        private fun mathBlock(text: String): BlockSyntax? {
            val length = text.length
            val firstLineEnd = text.indexOf('\n')
            val firstLine = if (firstLineEnd < 0) text else text.substring(0, firstLineEnd)
            if (firstLine.trimEnd() == MATH_FENCE) {
                if (firstLineEnd < 0) return BlockSyntax(BlockKind.MathBlock, length, length, length, marker = text)
                return fenced(text, BlockKind.MathBlock)
            }
            val fenceLength = MATH_FENCE.length
            if (firstLineEnd >= 0 || length <= 2 * fenceLength || !text.endsWith(MATH_FENCE)) return null
            val source = text.substring(fenceLength, length - fenceLength)
            if (source.isBlank() || source.contains(MATH_FENCE)) return null
            return BlockSyntax(BlockKind.MathBlock, fenceLength, length - fenceLength, length, marker = MATH_FENCE)
        }

        /** A multi-line fenced block of [kind]: the opening line, the content, and a closing fence line if present. */
        private fun fenced(text: String, kind: BlockKind): BlockSyntax {
            val length = text.length
            val prefixEnd = text.indexOf('\n') + 1
            // The last line is never the opening line here, since the text has a line break.
            val lastLineStart = text.lastIndexOf('\n') + 1
            val closingFence = text.substring(lastLineStart).trimEnd() == kind.fence
            // The line break before the closing fence belongs to the suffix, unless it ends the opening line.
            val suffixStart = if (closingFence) maxOf(lastLineStart - 1, prefixEnd) else length
            return BlockSyntax(kind, prefixEnd, suffixStart, length, marker = text.substring(0, prefixEnd))
        }

        private fun listItem(text: String): BlockSyntax? {
            var spaces = 0
            while (spaces < text.length && text[spaces] == ' ') spaces++
            val rest = text.substring(spaces)
            val indentLevel = spaces / INDENT_UNIT.length
            val length = text.length
            if (rest.length >= 2 && rest[0] in "-*+" && rest[1] == ' ') {
                val checkbox = rest.length >= 6 && rest[2] == '[' && rest[3] in " xX" && rest[4] == ']' && rest[5] == ' '
                if (checkbox) {
                    return BlockSyntax(
                        kind = BlockKind.Checkbox,
                        prefixEnd = spaces + 6,
                        suffixStart = length,
                        textLength = length,
                        indentLevel = indentLevel,
                        marker = rest.substring(0, 6),
                        checked = rest[3] != ' ',
                    )
                }
                return BlockSyntax(BlockKind.BulletItem, spaces + 2, length, length, indentLevel, marker = rest.substring(0, 2))
            }
            var digits = 0
            while (digits < rest.length && digits <= MAX_NUMBER_DIGITS && rest[digits] in '0'..'9') digits++
            if (digits in 1..MAX_NUMBER_DIGITS && rest.length >= digits + 2 && rest[digits] == '.' && rest[digits + 1] == ' ') {
                return BlockSyntax(
                    kind = BlockKind.NumberedItem,
                    prefixEnd = spaces + digits + 2,
                    suffixStart = length,
                    textLength = length,
                    indentLevel = indentLevel,
                    marker = rest.substring(0, digits + 2),
                    writtenNumber = rest.substring(0, digits).toInt(),
                )
            }
            return null
        }
    }
}
