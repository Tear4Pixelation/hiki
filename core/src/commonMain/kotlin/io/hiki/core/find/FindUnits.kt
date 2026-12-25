package io.hiki.core.find

import io.hiki.core.access.UserId
import io.hiki.core.markdown.BlockKind
import io.hiki.core.markdown.BlockSyntax
import io.hiki.core.markdown.Containers
import io.hiki.core.markdown.DisplayProjection
import io.hiki.core.markdown.ImageMarkdown
import io.hiki.core.markdown.InlineParser
import io.hiki.core.markdown.InlineSpan
import io.hiki.core.markdown.InlineStyle
import io.hiki.core.markdown.ParsedBlock
import io.hiki.core.markdown.TableMarkdown
import io.hiki.core.markdown.TextRange
import io.hiki.core.model.Block
import io.hiki.core.model.PageId

/**
 * A web link or bare URL in an inline text's display text, as the editor shows it (the app's `EditorLinks`): [range] is
 * all of it (`[text](url)` or the URL), [labelRange] the text of a `[text](url)` link (null for a bare URL), [shown]
 * what a bare URL reads as.
 */
data class FindWebLink(val range: TextRange, val labelRange: TextRange?, val shown: String)

/** The blocks an embed block shows (docs/embeds.md), from [sourcePageId]; [editable] if the user may edit that page. */
data class FindEmbeddedBlocks(val sourcePageId: PageId, val blocks: List<Block>, val editable: Boolean)

/**
 * What the matching model needs from the app (the parts of "what the user reads" that core can't compute): page titles
 * for page links, chip labels, the links layer, and the blocks embeds show.
 */
class FindContext(
    val pageTitle: (PageId) -> String?,
    /** An inline formula's shown value for its [code] (the chip's label), or null (then it can't be found). */
    val formulaLabel: (code: String) -> String? = { null },
    /** An @mention's shown name; by default its stored label. */
    val mentionLabel: (userId: UserId, storedLabel: String) -> String = { _, storedLabel -> storedLabel },
    /** A date chip's shown label for its target; by default its stored label. */
    val dateLabel: (target: String, storedLabel: String) -> String = { _, storedLabel -> storedLabel },
    /** The name a file chip shows (docs/files.md §3): the file's current name, else the stored one. */
    val fileLabel: (fileId: io.hiki.core.files.FileId, storedLabel: String) -> String = { _, storedLabel -> storedLabel },
    /** The web links and bare URLs of a display text outside [excluded] ranges (the app passes `EditorLinks`). */
    val webLinks: (displayText: String, excluded: List<TextRange>) -> List<FindWebLink> = { _, _ -> emptyList() },
    /** The blocks an embed block shows, or null when they aren't loaded (or the source can't be viewed). */
    val embedded: (embedBlock: Block) -> FindEmbeddedBlocks? = { null },
)

/** The page as find sees it: its shown [title] (null: none), its [blocks] in order, and whether it can be edited. */
data class FindPage(val title: String?, val blocks: List<Block>, val readOnly: Boolean = false)

/** Builds the [FindUnit]s of a page in page order (docs/ui-find-replace.md §3, §3.1, §3.2). */
object FindUnits {
    fun of(
        page: FindPage,
        scope: FindScope,
        context: FindContext,
    ): List<FindUnit> {
        val units = ArrayList<FindUnit>()
        val blocked = if (page.readOnly) NotReplaceableReason.ReadOnly else null
        page.title?.let { title -> units.add(plainUnit(FindUnitKey.Title, title, blocked)) }
        val structure = Containers.structure(page.blocks.map { it.text })
        val pageBlockIds = page.blocks.mapTo(HashSet()) { it.id }
        val embeddedSeen = HashSet<io.hiki.core.model.BlockId>()
        page.blocks.forEachIndexed { index, block ->
            val inCallout = structure.getOrNull(index).orEmpty().any { it.isCallout }
            if (inCallout && !scope.callouts) return@forEachIndexed
            val syntax = BlockSyntax.of(block.text)
            if (syntax.isEmbed) {
                if (!scope.embeddedBlocks) return@forEachIndexed
                val embedded = context.embedded(block) ?: return@forEachIndexed
                val embeddedBlocked = when {
                    blocked != null -> blocked
                    !embedded.editable -> NotReplaceableReason.ReadOnly
                    else -> null
                }
                for (source in embedded.blocks) {
                    val key = FindUnitKey.Embedded(block.id, embedded.sourcePageId, source.id)
                    // A block shown twice (embedded twice, or embedded from this page) is replaced once, at its first unit.
                    val shownBefore = source.id in pageBlockIds || !embeddedSeen.add(source.id)
                    // Nested embeds are not followed; tables and images inside embeds are not searched (v1).
                    unitsOfBlock(source, BlockSyntax.of(source.text), key, scope, context, embeddedBlocked ?: NotReplaceableReason.Embedded.takeIf { shownBefore }, units)
                }
                return@forEachIndexed
            }
            unitsOfBlock(block, syntax, FindUnitKey.Block(block.id), scope, context, blocked, units)
        }
        return units
    }

    private fun unitsOfBlock(
        block: Block,
        syntax: BlockSyntax,
        key: FindUnitKey,
        scope: FindScope,
        context: FindContext,
        blocked: NotReplaceableReason?,
        into: MutableList<FindUnit>,
    ) {
        if (syntax.isDatabase || syntax.isEmbed) return
        val embeddedKey = key as? FindUnitKey.Embedded
        when (syntax.kind) {
            BlockKind.Divider -> return
            BlockKind.Table -> {
                if (!scope.tableCells || embeddedKey != null) return
                val table = TableMarkdown.parse(block.text) ?: return
                table.rows.forEachIndexed { row, cells ->
                    cells.forEachIndexed { column, cell ->
                        into.add(cellUnit(FindUnitKey.TableCell(block.id, row, column), cell, scope, context, blocked))
                    }
                }
            }
            BlockKind.Image -> {
                if (!scope.imageCaptions || embeddedKey != null) return
                val image = ImageMarkdown.parse(block.text) ?: return
                into.add(plainUnit(FindUnitKey.ImageCaption(block.id), image.alt, blocked))
            }
            BlockKind.CodeBlock -> if (scope.codeBlocks) into.add(fencedUnit(key, block, syntax, FindUnitKind.CodeBlock, blocked))
            BlockKind.MathBlock -> if (scope.math) into.add(fencedUnit(key, block, syntax, FindUnitKind.MathBlock, blocked))
            else -> into.add(markdownUnit(key, block, scope, context, blocked))
        }
    }

    /** The title or a caption: plain text, one run. */
    private fun plainUnit(key: FindUnitKey, text: String, blocked: NotReplaceableReason?): FindUnit {
        val builder = FindUnitBuilder(key, FindUnitKind.PlainText, text, withDisplay = true)
        for (index in text.indices) builder.searchable(text[index], index, index + 1, index, index + 1)
        return builder.build(multiline = false, blockedReason = blocked, sourceTextVersion = 0, emptyRawOffset = 0)
    }

    /** A code or math block: its lines between the fences, literal (the display text is exactly that). */
    private fun fencedUnit(key: FindUnitKey, block: Block, syntax: BlockSyntax, kind: FindUnitKind, blocked: NotReplaceableReason?): FindUnit {
        val text = block.text
        val builder = FindUnitBuilder(key, kind, text, withDisplay = true)
        val content = syntax.content
        for (index in content.start until content.end) {
            val displayIndex = index - content.start
            builder.searchable(text[index], index, index + 1, displayIndex, displayIndex + 1, math = kind == FindUnitKind.MathBlock)
        }
        return builder.build(multiline = true, blockedReason = blocked, sourceTextVersion = block.textVersion, emptyRawOffset = content.start)
    }

    private fun markdownUnit(key: FindUnitKey, block: Block, scope: FindScope, context: FindContext, blocked: NotReplaceableReason?): FindUnit {
        val parsed = InlineParser.parse(block.text)
        val builder = FindUnitBuilder(key, FindUnitKind.Markdown, block.text, withDisplay = true)
        appendInline(builder, parsed, rawBase = 0, scope, context)
        // Quotes keep soft line breaks; callout headers are one line.
        val multiline = parsed.kind == BlockKind.Quote && parsed.syntax.callout == null
        return builder.build(multiline, blocked, block.textVersion, emptyRawOffset = parsed.prefix.end)
    }

    /** A table cell (its Markdown, unescaped): each line renders as a text of its own, so each is its own run. */
    private fun cellUnit(key: FindUnitKey, cell: String, scope: FindScope, context: FindContext, blocked: NotReplaceableReason?): FindUnit {
        val builder = FindUnitBuilder(key, FindUnitKind.Markdown, cell, withDisplay = false)
        var lineStart = 0
        val lines = cell.split('\n')
        lines.forEachIndexed { lineIndex, line ->
            appendInline(builder, InlineParser.parse(line), rawBase = lineStart, scope, context)
            val breakOffset = lineStart + line.length
            if (lineIndex < lines.lastIndex) builder.unsearchable('\n', breakOffset, breakOffset + 1)
            lineStart = breakOffset + 1
        }
        return builder.build(multiline = false, blockedReason = blocked, sourceTextVersion = 0, emptyRawOffset = 0)
    }

    /** One region of a display text that isn't plain text: a formula, chip, page link or web link. */
    private class Region(val range: TextRange, val span: InlineSpan?, val webLink: FindWebLink?)

    /**
     * Appends the inline text [parsed] (raw offsets shifted by [rawBase]): its display text, with chips as their labels,
     * web links as their text, and inline math as its own run between unsearchable delimiters (§3.1).
     */
    private fun appendInline(builder: FindUnitBuilder, parsed: ParsedBlock, rawBase: Int, scope: FindScope, context: FindContext) {
        val display = DisplayProjection.project(parsed, context.pageTitle)
        val shown = display.text
        val regions = ArrayList<Region>()
        val excluded = ArrayList<TextRange>()
        for (span in parsed.spans) {
            val range = TextRange(display.rawToDisplay(span.raw.start), display.rawToDisplay(span.raw.end))
            when (span.style) {
                InlineStyle.Math, InlineStyle.Formula, InlineStyle.Mention, InlineStyle.Date, InlineStyle.File, InlineStyle.PageLink -> {
                    regions.add(Region(range, span, null))
                    excluded.add(range)
                }
                InlineStyle.Code -> excluded.add(range)
                else -> Unit
            }
        }
        for (link in context.webLinks(shown, excluded)) regions.add(Region(link.range, null, link))
        regions.sortBy { it.range.start }

        fun rawStart(displayIndex: Int) = rawBase + display.rawStartOf(displayIndex)
        fun rawEnd(displayIndex: Int) = rawBase + display.rawEndOf(displayIndex)

        var index = 0
        var regionIndex = 0
        while (index < shown.length) {
            while (regionIndex < regions.size && regions[regionIndex].range.end <= index) regionIndex++
            val region = regions.getOrNull(regionIndex)?.takeIf { it.range.start == index && !it.range.isEmpty }
            if (region == null) {
                builder.searchable(shown[index], rawStart(index), rawEnd(index), index, index + 1)
                index++
                continue
            }
            val range = region.range
            val span = region.span
            val webLink = region.webLink
            when {
                span?.style == InlineStyle.Math -> {
                    // `$`, the LaTeX (a run of its own), `$`: delimiters are never part of a match.
                    builder.unsearchable(shown[range.start], rawStart(range.start), rawEnd(range.start), range.start, range.start + 1)
                    for (inner in range.start + 1 until range.end - 1) {
                        if (scope.math) {
                            builder.searchable(shown[inner], rawStart(inner), rawEnd(inner), inner, inner + 1, math = true)
                        } else {
                            builder.unsearchable(shown[inner], rawStart(inner), rawEnd(inner), inner, inner + 1)
                        }
                    }
                    val last = range.end - 1
                    builder.unsearchable(shown[last], rawStart(last), rawEnd(last), last, last + 1)
                }
                span?.style == InlineStyle.PageLink -> {
                    val unitStart = builder.length
                    for (inner in range.start until range.end) {
                        if (scope.linkText) {
                            builder.searchable(shown[inner], rawStart(inner), rawEnd(inner), inner, inner + 1)
                        } else {
                            builder.unsearchable(shown[inner], rawStart(inner), rawEnd(inner), inner, inner + 1)
                        }
                    }
                    builder.atom(TextRange(unitStart, builder.length), NotReplaceableReason.PageLink)
                }
                span != null -> {
                    // A chip (formula, mention, date): its shown label stands for all of its Markdown.
                    val raw = parsed.text
                    val stored = raw.substring(span.content.start, span.content.end)
                    val label = when (span.style) {
                        InlineStyle.Formula -> context.formulaLabel(stored)
                        InlineStyle.Mention -> span.mentionTarget?.let { context.mentionLabel(it, unescape(stored)) } ?: unescape(stored)
                        InlineStyle.File -> span.fileTarget?.let { context.fileLabel(it, unescape(stored)) } ?: unescape(stored)
                        else -> span.dateTarget?.let { context.dateLabel(it, unescape(stored)) } ?: unescape(stored)
                    }
                    val rawRangeStart = rawBase + span.raw.start
                    val rawRangeEnd = rawBase + span.raw.end
                    if (label.isNullOrEmpty()) {
                        builder.unsearchable(OBJECT_REPLACEMENT, rawRangeStart, rawRangeEnd, range.start, range.end)
                    } else {
                        val unitStart = builder.length
                        for (character in label) builder.searchable(character, rawRangeStart, rawRangeEnd, range.start, range.end)
                        builder.atom(TextRange(unitStart, builder.length), NotReplaceableReason.Chip)
                    }
                }
                webLink != null -> {
                    val label = webLink.labelRange
                    val unitStart = builder.length
                    if (label != null) {
                        // `[text](url)`: only the text is read; a match inside it is replaceable, one over its edge isn't.
                        for (inner in label.start until label.end) {
                            if (scope.linkText) {
                                builder.searchable(shown[inner], rawStart(inner), rawEnd(inner), inner, inner + 1)
                            } else {
                                builder.unsearchable(shown[inner], rawStart(inner), rawEnd(inner), inner, inner + 1)
                            }
                        }
                        builder.atom(TextRange(unitStart, builder.length), NotReplaceableReason.LinkEdge, insideReplaceable = true)
                    } else {
                        val rawRangeStart = rawStart(range.start)
                        val rawRangeEnd = rawEnd(range.end - 1)
                        for (character in webLink.shown) {
                            if (scope.linkText) {
                                builder.searchable(character, rawRangeStart, rawRangeEnd, range.start, range.end)
                            } else {
                                builder.unsearchable(character, rawRangeStart, rawRangeEnd, range.start, range.end)
                            }
                        }
                        builder.atom(TextRange(unitStart, builder.length), NotReplaceableReason.LinkAddress)
                    }
                }
            }
            index = range.end
        }
        builder.closeSegment()
    }

    /** Stands for a chip without a label: never matched (it is outside every run). */
    private const val OBJECT_REPLACEMENT = '￼'

    private fun unescape(label: String): String = buildString {
        var index = 0
        while (index < label.length) {
            if (label[index] == '\\' && index + 1 < label.length) index++
            append(label[index])
            index++
        }
    }
}
