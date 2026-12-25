package io.hiki.core.export

import io.hiki.core.files.FileId
import io.hiki.core.markdown.BlockKind
import io.hiki.core.markdown.BlockSyntax
import io.hiki.core.markdown.CalloutFold
import io.hiki.core.markdown.CalloutHeader
import io.hiki.core.markdown.CalloutType
import io.hiki.core.markdown.ColumnAlignment
import io.hiki.core.markdown.Containers
import io.hiki.core.markdown.ImageBlock
import io.hiki.core.markdown.ImageMarkdown
import io.hiki.core.markdown.ImageTarget
import io.hiki.core.markdown.InlineParser
import io.hiki.core.markdown.InlineStyle
import io.hiki.core.markdown.ListNumbering
import io.hiki.core.markdown.ParsedBlock
import io.hiki.core.markdown.TableMarkdown
import io.hiki.core.model.PageId

/**
 * A run of inline text with one style. Exactly one of the opaque kinds may be set: [code] (inline code or an inline
 * formula, shown as code), [math] (the LaTeX source), [linkTarget] (a page link; [text] is its label).
 */
internal data class InlineRun(
    val text: String,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val strikethrough: Boolean = false,
    val code: Boolean = false,
    val math: String? = null,
    val linkTarget: PageId? = null,
)

/** One line of a table cell: a paragraph line, or a list item (cells may hold lists, docs/ui-tables.md). */
internal data class CellLine(val runs: List<InlineRun>, val item: ListItemMarker? = null)

internal data class ListItemMarker(val kind: BlockKind, val level: Int, val number: Int, val checked: Boolean)

internal data class TableNodeCell(val lines: List<CellLine>)

internal data class TableNode(val alignments: List<ColumnAlignment>, val rows: List<List<TableNodeCell>>)

/** A callout's header for export: its [title] (the type's label when none is written) and its fold marker. */
internal data class ExportCallout(val type: CalloutType, val title: List<InlineRun>, val foldable: Boolean, val collapsed: Boolean)

/** A block of an export, the format-neutral layout input of the HTML and PDF exporters. */
internal sealed interface DocNode {
    data class Heading(val level: Int, val runs: List<InlineRun>) : DocNode

    /** A paragraph; `\n` inside a run's text is a line break. */
    data class Paragraph(val runs: List<InlineRun>) : DocNode

    data class ListItem(val marker: ListItemMarker, val runs: List<InlineRun>) : DocNode

    /**
     * A quote ([callout] null) or callout around [children] (docs/callouts.md §7). A callout's header block is its
     * [ExportCallout.title], not a child.
     */
    data class Container(val callout: ExportCallout?, val children: List<DocNode>) : DocNode

    data class Code(val language: String, val text: String) : DocNode

    data class Math(val latex: String) : DocNode

    data object Divider : DocNode

    data class TableBlock(val table: TableNode) : DocNode

    /** A database view; [table] null when it could not be evaluated. */
    data class Database(val title: String, val table: TableNode?, val rowPageIds: List<PageId?> = emptyList()) : DocNode

    /** An image block (docs/images.md): resolved through [ExportInput.images] when it is an uploaded file. */
    data class Image(val image: ImageBlock) : DocNode
}

internal object ExportDocument {
    /** The title shown at the top of [page]: the exported page follows [ExportInput.header]; subpages keep theirs. */
    fun headerTitle(input: ExportInput, page: ExportPage): String? {
        if (page.id != input.page.id) return page.displayTitle
        val header = input.header ?: return null
        return (header.text ?: page.displayTitle).replace('\n', ' ').trim().ifEmpty { null }
    }

    /**
     * The nodes of [page]'s own blocks (subpages are separate). Blocks in quotes and callouts are nested into
     * [DocNode.Container]s (docs/callouts.md §2.2, §7); a callout's header block becomes its title.
     */
    fun nodes(page: ExportPage): List<DocNode> {
        val texts = page.blocks.map { (it as? ExportBlock.Text)?.markdown }
        val syntaxes = texts.map { BlockSyntax.of(it ?: "") }
        // List numbering runs over the block sequence; a database block interrupts a list like any non-list block.
        val numbers = ListNumbering.displayNumbers(syntaxes)
        val flat = page.blocks.mapIndexed { index, block ->
            when (block) {
                is ExportBlock.Database -> DocNode.Database(block.title, block.table?.let { table -> tableNode(table.alignments, table.rows) }, block.rowPageIds)
                is ExportBlock.Text -> if (syntaxes[index].callout != null) null else node(block.markdown, numbers[index])
            }
        }
        val structure = Containers.structureOf(syntaxes)
        fun nest(from: Int, until: Int, level: Int): List<DocNode> {
            val result = ArrayList<DocNode>()
            var index = from
            while (index < until) {
                val container = structure[index].getOrNull(level - 1)
                if (container == null) {
                    flat[index]?.let(result::add)
                    index++
                    continue
                }
                val end = minOf(container.end, until)
                val header = container.callout
                val callout = header?.let { calloutOf(texts[container.start].orEmpty(), it) }
                val childrenStart = if (header != null) container.start + 1 else container.start
                result += DocNode.Container(callout, nest(childrenStart, end, level + 1))
                index = end
            }
            return result
        }
        return nest(0, page.blocks.size, 1)
    }

    private fun calloutOf(text: String, header: CalloutHeader): ExportCallout {
        val title = runs(InlineParser.parse(text)).filter { it.text.isNotEmpty() || it.math != null }
        val shownTitle = if (header.title(text).isBlank()) listOf(InlineRun(header.label)) else title
        return ExportCallout(header.type, shownTitle, header.type.foldable && header.fold != CalloutFold.None, header.startsCollapsed)
    }

    private fun node(text: String, number: Int): DocNode? {
        val parsed = InlineParser.parse(text)
        val syntax = parsed.syntax
        return when (syntax.kind) {
            BlockKind.Paragraph -> if (text.isBlank()) null else DocNode.Paragraph(runs(parsed))
            // A paragraph inside a quote or callout; its container is the enclosing node.
            BlockKind.Quote -> if (syntax.isEmpty || text.substring(syntax.prefixEnd).isBlank()) null else DocNode.Paragraph(runs(parsed))
            BlockKind.Heading1 -> DocNode.Heading(1, runs(parsed))
            BlockKind.Heading2 -> DocNode.Heading(2, runs(parsed))
            BlockKind.Heading3 -> DocNode.Heading(3, runs(parsed))
            BlockKind.BulletItem, BlockKind.NumberedItem, BlockKind.Checkbox ->
                DocNode.ListItem(ListItemMarker(syntax.kind, syntax.indentLevel, number, syntax.checked), runs(parsed))
            BlockKind.CodeBlock -> DocNode.Code(syntax.codeLanguage, text.substring(syntax.prefixEnd, syntax.suffixStart))
            BlockKind.MathBlock -> {
                val latex = text.substring(syntax.prefixEnd, syntax.suffixStart).trim()
                if (latex.isEmpty()) null else DocNode.Math(latex)
            }
            BlockKind.Divider -> DocNode.Divider
            BlockKind.Table -> {
                val table = TableMarkdown.parse(text) ?: return DocNode.Code("", text)
                DocNode.TableBlock(tableNode(table.alignments, table.rows))
            }
            BlockKind.Image -> ImageMarkdown.parse(text)?.let(DocNode::Image) ?: DocNode.Paragraph(listOf(InlineRun(text)))
        }
    }

    private fun tableNode(alignments: List<ColumnAlignment>, rows: List<List<String>>): TableNode =
        TableNode(alignments, rows.map { cells -> cells.map(::cell) })

    /** A cell's lines: list lines as list items (numbered per run, like blocks), the others as paragraph lines. */
    private fun cell(text: String): TableNodeCell {
        if (text.isEmpty()) return TableNodeCell(emptyList())
        val lines = text.split('\n')
        val syntaxes = lines.map { BlockSyntax.of(it) }
        val numbers = ListNumbering.displayNumbers(syntaxes)
        return TableNodeCell(
            lines.mapIndexed { index, line ->
                val syntax = syntaxes[index]
                // A cell has no quotes: "> - x" is text there.
                if (syntax.kind.isListItem && syntax.containerDepth == 0) {
                    CellLine(runs(InlineParser.parse(line)), ListItemMarker(syntax.kind, syntax.indentLevel, numbers[index], syntax.checked))
                } else {
                    CellLine(paragraphRuns(line))
                }
            },
        )
    }

    /** [line] as a paragraph, whatever block syntax it starts with (a cell has no headings or quotes). */
    private fun paragraphRuns(line: String): List<InlineRun> {
        val parsed = InlineParser.parse(line)
        return when (parsed.kind) {
            BlockKind.Paragraph -> runs(parsed)
            // "# x" in a cell is text: parse it behind a placeholder character and drop that again.
            else -> runs(InlineParser.parse("\u0000$line")).let { runs ->
                runs.mapIndexed { index, run -> if (index == 0) run.copy(text = run.text.removePrefix("\u0000")) else run }.filter { it.text.isNotEmpty() }
            }
        }
    }

    /** The inline runs of a parsed block: markers and escaping backslashes removed, adjacent equal styles merged. */
    fun runs(parsed: ParsedBlock): List<InlineRun> {
        val text = parsed.text
        val end = parsed.suffix.start
        val opaque = parsed.spans.filter { it.style in OPAQUE }.associateBy { it.raw.start }
        val styled = parsed.spans.filter { it.style !in OPAQUE }
        val markers = BooleanArray(text.length)
        for (span in styled) {
            for (offset in span.openingMarker.start until span.openingMarker.end) markers[offset] = true
            for (offset in span.closingMarker.start until span.closingMarker.end) markers[offset] = true
        }
        val escapes = parsed.escapes.toHashSet()
        val runs = ArrayList<InlineRun>()
        val current = StringBuilder()
        var currentStyle = InlineRun("")
        fun flush() {
            if (current.isNotEmpty()) runs += currentStyle.copy(text = current.toString())
            current.clear()
        }
        fun styleAt(offset: Int): InlineRun {
            var style = InlineRun("")
            for (span in styled) {
                if (offset !in span.content) continue
                style = when (span.style) {
                    InlineStyle.Bold -> style.copy(bold = true)
                    InlineStyle.Italic -> style.copy(italic = true)
                    InlineStyle.Strikethrough -> style.copy(strikethrough = true)
                    else -> style
                }
            }
            return style
        }
        var index = parsed.prefix.end
        while (index < end) {
            val span = opaque[index]
            if (span != null) {
                flush()
                val around = styleAt(index)
                val content = text.substring(span.content.start, span.content.end)
                runs += when (span.style) {
                    InlineStyle.Code -> around.copy(text = content, code = true)
                    InlineStyle.Formula -> around.copy(text = text.substring(span.raw.start, span.raw.end), code = true)
                    InlineStyle.Math -> around.copy(text = content, math = content)
                    else -> around.copy(text = unescape(content), linkTarget = span.linkTarget)
                }
                index = span.raw.end
                continue
            }
            if (markers[index] || index in escapes) {
                index++
                continue
            }
            val style = styleAt(index)
            if (style != currentStyle) {
                flush()
                currentStyle = style
            }
            current.append(text[index])
            index++
        }
        flush()
        return runs
    }

    private val OPAQUE = setOf(InlineStyle.Code, InlineStyle.Formula, InlineStyle.Math, InlineStyle.PageLink, InlineStyle.Mention, InlineStyle.Date, InlineStyle.File)

    private fun unescape(label: String): String = buildString {
        var index = 0
        while (index < label.length) {
            if (label[index] == '\\' && index + 1 < label.length) index++
            append(label[index])
            index++
        }
    }

    fun mathSources(page: ExportPage): Set<MathKey> {
        val keys = LinkedHashSet<MathKey>()
        fun collect(runs: List<InlineRun>) = runs.forEach { run -> run.math?.let { keys += MathKey(it, display = false) } }
        fun collect(table: TableNode?) = table?.rows?.forEach { row -> row.forEach { cell -> cell.lines.forEach { collect(it.runs) } } }
        fun collect(nodes: List<DocNode>) {
            for (node in nodes) {
                when (node) {
                    is DocNode.Heading -> collect(node.runs)
                    is DocNode.Paragraph -> collect(node.runs)
                    is DocNode.ListItem -> collect(node.runs)
                    is DocNode.Container -> {
                        node.callout?.let { collect(it.title) }
                        collect(node.children)
                    }
                    is DocNode.Math -> keys += MathKey(node.latex, display = true)
                    is DocNode.TableBlock -> collect(node.table)
                    is DocNode.Database -> collect(node.table)
                    is DocNode.Code, DocNode.Divider, is DocNode.Image -> Unit
                }
            }
        }
        for (exported in page.allPages()) collect(nodes(exported))
        return keys
    }

    /** Every uploaded image ([ImageTarget.File]) shown on [page] and its subpages, in order. */
    fun imageSources(page: ExportPage): Set<FileId> {
        val ids = LinkedHashSet<FileId>()
        for (exported in page.allPages()) {
            for (node in nodes(exported)) {
                ((node as? DocNode.Image)?.image?.target as? ImageTarget.File)?.let { ids += it.id }
            }
        }
        return ids
    }

    private const val MAX_STEM_LENGTH = 80

    /** [title] as a file name without extension: no path separators, control or reserved characters, never empty. */
    fun safeFileStem(title: String): String {
        val cleaned = title.map { character -> if (character in "/\\:*?\"<>|" || character.code < 32) ' ' else character }
            .joinToString("").replace(Regex("\\s+"), " ").trim().trim('.').take(MAX_STEM_LENGTH).trim()
        return cleaned.ifEmpty { "Untitled" }
    }

    /** Unique file stems per page among siblings ("Notes", "Notes (2)"), keyed by page id. */
    fun siblingStems(pages: List<ExportPage>): Map<PageId, String> {
        val used = HashSet<String>()
        return pages.associate { page ->
            val base = safeFileStem(page.displayTitle)
            var stem = base
            var counter = 2
            while (!used.add(stem.lowercase())) stem = "$base (${counter++})"
            page.id to stem
        }
    }
}
