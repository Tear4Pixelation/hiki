package io.hiki.core.export

import io.hiki.core.export.pdf.PdfColor
import io.hiki.core.export.pdf.PdfFont
import io.hiki.core.export.pdf.PdfImage
import io.hiki.core.export.pdf.PdfLink
import io.hiki.core.export.pdf.PdfOutline
import io.hiki.core.export.pdf.PdfPageContent
import io.hiki.core.export.pdf.PdfWriter
import io.hiki.core.export.pdf.TrueTypeFont
import io.hiki.core.markdown.BlockKind
import io.hiki.core.markdown.CalloutType
import io.hiki.core.markdown.ColumnAlignment
import io.hiki.core.model.PageId

/**
 * PDF export: the page laid out on [PaperSize] pages with the app's own fonts (Inter and JetBrains Mono by default, or a
 * font theme's families instanced at their weights; subsets embedded, so the text stays selectable and searchable),
 * header and footer slots, bookmarks for pages and headings, an optional table of contents, and links between
 * exported pages. The exported page comes first and complete, then its subpages depth first, then the linked pages;
 * each starts on a new sheet ([PdfOptions.onePage]: after a rule on the same long sheet). [PdfOptions.smartBreaks]
 * keeps headings with what follows and short blocks whole. The fonts have no italic cut, so italic is slanted.
 *
 * Characters the fonts lack (emoji, most CJK) fall back from Inter to JetBrains Mono and then show as the font's
 * missing-glyph box.
 */
internal object PdfExport {
    fun export(input: ExportInput, fonts: PdfFonts): ExportFile = render(input, fonts).file

    /** The file and its sheets as a display list (the Export dialog's preview draws them). */
    fun render(input: ExportInput, fonts: PdfFonts): PdfRendering {
        val writer = PdfWriter(input.page.displayTitle)
        val layout = Layout(writer, input, fonts)
        layout.document()
        val file = ExportFile(PageExport.fileName(input.page.displayTitle, "pdf"), ExportFormat.Pdf.mimeType, writer.toByteArray())
        return PdfRendering(file, writer.pages.map { PdfSheet(it.width, it.height - it.bottom, it.bottom, it.ops.toList()) })
    }
}

/** The top of the scratch sheet a block is measured on: high enough that nothing ever starts a sheet. */
private const val MEASURE_TOP = 1_000_000f

private const val CONTENTS_TITLE = "Contents"

private object Metrics {
    const val MARGIN_SIDE = 60f
    const val MARGIN_TOP = 60f
    const val MARGIN_BOTTOM = 64f
    const val BODY = 10.5f
    const val SMALL = 9.5f
    const val CODE = 9f
    const val TITLE = 24f
    val HEADINGS = floatArrayOf(19f, 15.5f, 12.5f)
    const val LEADING = 1.45f
    const val PARAGRAPH_GAP = 5f

    /**
     * The editor's column at its widest (`PageEditor.ContentMaxWidth`, dp): an image takes the same share of the PDF's
     * column as of the editor's, so its size next to the text matches what the user sees in Hiki.
     */
    const val EDITOR_COLUMN_DP = 720f

    /** At 100 % an image is at most this share of a sheet's text height (a full-width portrait photo: half a sheet). */
    const val MAX_IMAGE_SHARE = 0.5f

    /** With [PdfOptions.wrapText], images at most this share of the column wide let text flow beside them. */
    const val WRAP_MAX_SHARE = 0.5f

    /** Between a wrapped image and the text beside it; the text under it starts this far below too. */
    const val WRAP_GAP = 12f

    /** Images get the editor's corners (12 dp, read as CSS px). */
    const val IMAGE_RADIUS = 9f
    const val CAPTION = 8.5f

    /** Smart page breaks: blocks of at most this many lines never split; code up to [SHORT_CODE_LINES]. */
    const val SHORT_BLOCK_LINES = 4
    const val SHORT_CODE_LINES = 12

    /** A split block leaves at least this many lines on each sheet. */
    const val MIN_SPLIT_LINES = 2

    /** Header and footer text. */
    const val BAND = 8.5f
    const val LIST_INDENT = 18f

    /** Quote and callout bars (docs/callouts.md §7). */
    const val BAR = 2.5f
    const val CONTAINER_INDENT = 16f
    const val CELL_PADDING_X = 6f
    const val CELL_PADDING_Y = 4.5f
    const val MIN_COLUMN = 36f

    val TEXT = PdfColor.rgb(0x1C1B1F)
    val MUTED = PdfColor.rgb(0x5F5D66)
    val LINE = PdfColor.rgb(0xC9C5D0)
    val SURFACE = PdfColor.rgb(0xF2F0F5)
    val ACCENT = PdfColor.rgb(0x4F4AB0)
    val WHITE = PdfColor(1f, 1f, 1f)
}

private enum class FontRole { Regular, Semibold, Bold, Mono, MonoBold, Heading, Fallback }

/** How a piece of text looks. */
private data class TextStyle(
    val role: FontRole = FontRole.Regular,
    val size: Float = Metrics.BODY,
    val color: PdfColor = Metrics.TEXT,
    val italic: Boolean = false,
    val strikethrough: Boolean = false,
    val codeBackground: Boolean = false,
    val link: String? = null,
)

/** Glyphs of one font, measured. */
/** [missing]: the fonts lack these characters; drawn as the missing-glyph box, copied as their text. */
private class GlyphRun(val font: PdfFont, val glyphs: IntArray, val texts: List<String>, val width: Float, val missing: Boolean = false)

private sealed interface Atom {
    val width: Float
}

private class TextAtom(val runs: List<GlyphRun>, val style: TextStyle, val isSpace: Boolean) : Atom {
    override val width: Float = runs.sumOf { it.width.toDouble() }.toFloat()
}

private class ImageAtom(val image: MathImage, val scale: Float) : Atom {
    override val width: Float get() = image.widthPt * scale
    val height: Float get() = image.heightPt * scale
    val depth: Float get() = image.depthPt * scale
}

private data object BreakAtom : Atom {
    override val width: Float = 0f
}

private class Line(val atoms: List<Atom>, val width: Float, val ascent: Float, val descent: Float) {
    val height: Float get() = ascent + descent
}

private class Layout(private val writer: PdfWriter, private val input: ExportInput, fonts: PdfFonts) {
    private val paper = input.paperSize
    private val options = input.pdf

    /** The height of a sheet: the paper's, or one long sheet ([PdfOptions.onePage]). */
    private val sheetHeight = if (options.onePage) PdfLimits.MAX_SHEET_HEIGHT else paper.heightPt
    // Narrowed while laying out the inside of a quote or callout ([container]).
    /** The sheet's full text column (callouts and lists narrow [contentWidth]; images are sized against this one). */
    private val paperContentWidth = paper.widthPt - 2 * Metrics.MARGIN_SIDE
    private var contentWidth = paperContentWidth
    private var left = Metrics.MARGIN_SIDE

    /** The bar of an open quote or callout: drawn per sheet, from [top] down to where its content ends on that sheet. */
    private class Bar(val x: Float, val color: PdfColor, var top: Float)

    private val openBars = ArrayList<Bar>()
    private val exported: Set<PageId> = input.page.allPages().map { it.id }.toSet()

    private val files: Map<FontRole, PdfFontFile> = buildMap {
        put(FontRole.Regular, fonts.regular)
        put(FontRole.Semibold, fonts.semibold)
        put(FontRole.Bold, fonts.bold)
        put(FontRole.Mono, fonts.mono)
        put(FontRole.MonoBold, fonts.monoBold)
        put(FontRole.Heading, fonts.heading)
        fonts.fallback?.let { put(FontRole.Fallback, it) }
    }

    // One parsed (and instanced) font and one embedded font per file: the heading role shares SemiBold's by default.
    private val parsed = HashMap<PdfFontFile, TrueTypeFont>()
    private val ttfs: Map<FontRole, TrueTypeFont> = files.mapValues { (_, file) -> parsed.getOrPut(file) { TrueTypeFont(file.bytes, file.coordinates) } }
    private val embedded = HashMap<PdfFontFile, PdfFont>()
    private fun pdfFont(role: FontRole): PdfFont {
        val file = files.getValue(role)
        return embedded.getOrPut(file) { writer.font(ttfs.getValue(role), file.key.ifEmpty { role.name.lowercase() }) }
    }

    /** Characters the style's font lacks come from these, in order. */
    private val fallbacks: List<FontRole> = listOfNotNull(FontRole.Regular, FontRole.Fallback.takeIf { it in files }, FontRole.Mono)

    /** Titles and headings are this much larger in a family with a small x-height ([PdfFontFile.sizeScale]). */
    private val headingScale = fonts.heading.sizeScale

    /** Measuring a block ([measure]): nothing reaches the file, and nothing starts a sheet. */
    private var measuring = false

    /**
     * An image that text flows beside ([PdfOptions.wrapText]): on [sheet], at the end of the column that starts at [left]
     * and is [width] wide. A line whose top is above [bottom] is [textWidth] wide; any block but a paragraph starts below.
     */
    private class WrapFloat(val sheet: PdfPageContent, val left: Float, val width: Float, val bottom: Float, val textWidth: Float)

    private var wrapFloat: WrapFloat? = null

    /** Ends [wrapFloat]: what comes next starts below the image. */
    private fun clearFloat() {
        val float = wrapFloat ?: return
        if (page === float.sheet && y > float.bottom) y = float.bottom
        wrapFloat = null
    }

    /** [wrapFloat] when text at ([x], [width]) on this sheet still starts beside it. */
    private fun floatBeside(x: Float, width: Float): WrapFloat? =
        wrapFloat?.takeIf { page === it.sheet && y > it.bottom && it.left == x && it.width == width }
    private val smart: Boolean get() = options.smartBreaks && !measuring

    private val images = HashMap<RasterImage, PdfImage>()

    /** The embedded image of [raster], once per raster; while measuring a stand-in that isn't written. */
    private fun pdfImage(raster: RasterImage): PdfImage =
        if (measuring) PdfImage(raster, "Measuring") else images.getOrPut(raster) { writer.image(raster) }

    private var page: PdfPageContent? = null
    private var y = 0f
    private val bottom = Metrics.MARGIN_BOTTOM

    // ---- Document structure ----

    fun document() {
        writer.outlines += outline(input.page)
        for (linked in input.page.linkedPages) writer.outlines += outline(linked)
        input.page.allPages().forEachIndexed { index, exportPage -> page(exportPage, index) }
        if (options.onePage) trimLastSheet()
        decorateSheets()
        numberContents()
    }

    private fun outline(page: ExportPage): PdfOutline {
        val entry = PdfOutline(ExportDocument.headerTitle(input, page) ?: page.displayTitle, pageTarget(page.id))
        ExportDocument.nodes(page).forEachIndexed { index, node ->
            if (node is DocNode.Heading) entry.children += PdfOutline(plain(node.runs).ifBlank { "…" }, headingTarget(page.id, index))
        }
        page.subpages.forEach { entry.children += outline(it) }
        return entry
    }

    private fun pageTarget(pageId: PageId) = "page:${pageId.value}"

    private fun headingTarget(pageId: PageId, index: Int) = "heading:${pageId.value}:$index"

    private fun plain(runs: List<InlineRun>): String = runs.joinToString("") { it.text }.replace('\n', ' ').trim()

    private fun page(exportPage: ExportPage, index: Int) {
        if (options.onePage && index > 0) {
            // One long sheet: the next page follows after a rule.
            y -= 18f
            ensure(1f)
            currentPage().line(left, y, left + contentWidth, y, Metrics.LINE, 0.75f)
            y -= 24f
            ensure(Metrics.TITLE * Metrics.LEADING)
        } else {
            newSheet()
        }
        mark(pageTarget(exportPage.id))
        val title = ExportDocument.headerTitle(input, exportPage)
        if (title != null) {
            paragraph(listOf(InlineRun(title)), TextStyle(FontRole.Heading, Metrics.TITLE * headingScale), left, contentWidth)
            y -= 10f
        }
        if (exportPage.properties.isNotEmpty()) {
            properties(exportPage.properties, 0)
            y -= 6f
            ensure(1f)
            currentPage().line(left, y, left + contentWidth, y, Metrics.LINE, 0.5f)
            y -= 12f
        }
        if (index == 0) options.tableOfContents?.let { depth ->
            contents(depth)
            if (options.onePage) y -= 12f else newSheet()
        }
        val nodes = ExportDocument.nodes(exportPage)
        nodes.forEachIndexed { nodeIndex, node ->
            val next = nodes.getOrNull(nodeIndex + 1)
            if (smart) keepTogether(nodes, nodeIndex, exportPage.id)
            block(node, exportPage.id, nodeIndex, next)
        }
        clearFloat()
    }

    // ---- Smart page breaks ----

    /**
     * Before [nodes]`[index]` is laid out with smart page breaks: a heading moves to the next sheet unless it fits with
     * the start of what follows (the whole next block when short or unsplittable, else three of its lines; headings in
     * a row move together); the first item of a list moves unless the second fits with it.
     */
    private fun keepTogether(nodes: List<DocNode>, index: Int, pageId: PageId) {
        val node = nodes[index]
        if (node is DocNode.Heading) {
            if (nodes.getOrNull(index - 1) is DocNode.Heading) return // moved (or not) with the one before
            var need = 0f
            var next = index
            while (next < nodes.size && nodes[next] is DocNode.Heading) {
                need += measure(nodes[next], pageId)
                next++
            }
            val following = nodes.getOrNull(next)
            if (following != null) {
                val height = measure(following, pageId)
                need += if (height <= shortHeight(following)) height else 3 * Metrics.BODY * Metrics.LEADING
            }
            ensure(need)
            return
        }
        if (node is DocNode.ListItem && nodes.getOrNull(index - 1) !is DocNode.ListItem && nodes.getOrNull(index + 1) is DocNode.ListItem) {
            ensure(measure(node, pageId) + Metrics.BODY * Metrics.LEADING)
        }
    }

    /** The height up to which [node] counts as short (kept whole after a heading); unsplittable blocks always are. */
    private fun shortHeight(node: DocNode): Float = when (node) {
        is DocNode.Image, is DocNode.Math -> Float.MAX_VALUE
        is DocNode.Code -> Metrics.SHORT_CODE_LINES * Metrics.CODE * 1.5f + 30f
        else -> Metrics.SHORT_BLOCK_LINES * Metrics.BODY * Metrics.LEADING + 12f
    }

    /** [node]'s height as [block] lays it out, measured on a scratch sheet: nothing is drawn into the file or marked. */
    private fun measure(node: DocNode, pageId: PageId): Float {
        val savedPage = page
        val savedY = y
        val wasMeasuring = measuring
        val savedFloat = wrapFloat
        wrapFloat = null
        measuring = true
        page = PdfPageContent(paper.widthPt, MEASURE_TOP)
        y = MEASURE_TOP
        block(node, pageId, -1, null)
        val height = MEASURE_TOP - y
        page = savedPage
        y = savedY
        measuring = wasMeasuring
        wrapFloat = savedFloat
        return height
    }

    /**
     * [lines] of one block, each drawn by [draw] at its alignment offset. With smart page breaks a block of at most
     * four lines moves whole to the next sheet, and a longer one that splits leaves at least two lines on each side.
     */
    private fun drawLinesKept(lines: List<Line>, width: Float, alignment: ColumnAlignment, draw: (Line, Float) -> Unit) {
        fun drawOne(line: Line) {
            ensure(line.height)
            draw(line, offsetOf(line, width, alignment))
            y -= line.height
        }
        if (smart && lines.size > 1 && page != null) {
            val total = lines.sumOf { it.height.toDouble() }.toFloat()
            if (lines.size <= Metrics.SHORT_BLOCK_LINES) {
                ensure(total)
            } else if (y - total < bottom) {
                var fit = 0
                var used = 0f
                while (fit < lines.size && y - used - lines[fit].height >= bottom) {
                    used += lines[fit].height
                    fit++
                }
                var keep = minOf(fit, lines.size - Metrics.MIN_SPLIT_LINES)
                if (keep < Metrics.MIN_SPLIT_LINES) keep = 0
                if (keep == 0) {
                    ensure(Float.MAX_VALUE)
                } else {
                    for (index in 0 until keep) {
                        draw(lines[index], offsetOf(lines[index], width, alignment))
                        y -= lines[index].height
                    }
                    newSheet()
                    for (index in keep until lines.size) drawOne(lines[index])
                    return
                }
            }
        }
        lines.forEach(::drawOne)
    }

    private fun offsetOf(line: Line, width: Float, alignment: ColumnAlignment): Float = when (alignment) {
        ColumnAlignment.Start -> 0f
        ColumnAlignment.Center -> (width - line.width) / 2
        ColumnAlignment.End -> width - line.width
    }

    // ---- Table of contents ----

    /** A ToC line whose page number is drawn once every page is laid out ([numberContents]). */
    private class ContentsLine(val sheet: PdfPageContent, val baseline: Float, val textEnd: Float, val target: String, val style: TextStyle)

    private val contentsLines = ArrayList<ContentsLine>()

    private class ContentsEntry(val text: String, val indent: Int, val target: String, val strong: Boolean)

    /** "Contents" and its entries: headings down to [depth], subpage titles with their headings, linked page titles. */
    private fun contents(depth: TocDepth) {
        val entries = ArrayList<ContentsEntry>()
        fun headings(page: ExportPage, indent: Int) {
            ExportDocument.nodes(page).forEachIndexed { index, node ->
                if (node is DocNode.Heading && node.level <= depth.maxLevel) {
                    entries += ContentsEntry(plain(node.runs).ifBlank { "…" }, indent + node.level - 1, headingTarget(page.id, index), strong = false)
                }
            }
        }
        fun subpages(page: ExportPage, indent: Int) {
            for (subpage in page.subpages) {
                entries += ContentsEntry(subpage.displayTitle, indent, pageTarget(subpage.id), strong = true)
                headings(subpage, indent + 1)
                subpages(subpage, indent + 1)
            }
        }
        headings(input.page, 0)
        subpages(input.page, 0)
        for (linked in input.page.linkedPages) {
            entries += ContentsEntry(linked.displayTitle, 0, pageTarget(linked.id), strong = true)
            headings(linked, 1)
        }
        y -= 6f
        val titleStyle = TextStyle(FontRole.Heading, Metrics.HEADINGS[1] * headingScale)
        val titleLines = breakLines(atoms(listOf(InlineRun(CONTENTS_TITLE)), titleStyle), contentWidth)
        ensure(titleLines.sumOf { it.height.toDouble() }.toFloat() + Metrics.BODY * Metrics.LEADING)
        drawLines(titleLines, left, contentWidth, ColumnAlignment.Start)
        y -= 4f
        val numberRoom = if (options.onePage) 0f else 36f
        for (entry in entries) {
            val style = TextStyle(if (entry.strong) FontRole.Semibold else FontRole.Regular)
            val indent = entry.indent * Metrics.LIST_INDENT
            val width = contentWidth - indent - numberRoom
            val lines = breakLines(atoms(listOf(InlineRun(entry.text)), style), width)
            ensure(lines.sumOf { it.height.toDouble() }.toFloat())
            val top = y
            drawLines(lines, left + indent, width, ColumnAlignment.Start)
            val last = lines.last()
            val sheet = currentPage()
            sheet.links += PdfLink(left + indent, y, contentWidth - indent, top - y, entry.target)
            if (!options.onePage) contentsLines += ContentsLine(sheet, y + last.descent, left + indent + last.width, entry.target, style)
            y -= 2f
        }
    }

    /** The ToC's page numbers, right-aligned after a dotted leader, once every target's sheet is known. */
    private fun numberContents() {
        for (line in contentsLines) {
            val pageIndex = writer.destinationPage(line.target) ?: continue
            page = line.sheet
            val style = line.style.copy(role = FontRole.Regular, color = Metrics.MUTED)
            val atom = textAtom("${pageIndex + 1}", style, isSpace = false)
            val numberX = left + contentWidth - atom.width
            drawText(atom, numberX, line.baseline)
            if (numberX - 6f > line.textEnd + 6f) line.sheet.dottedLine(line.textEnd + 6f, line.baseline + 1f, numberX - 6f, Metrics.MUTED)
        }
    }

    /** Properties in two columns: names (muted, subproperties indented) and values, all values on one start edge. */
    private fun properties(properties: List<ExportProperty>, depth: Int, keyWidth: Float = propertyKeyWidth(properties, 0)) {
        val style = TextStyle(size = Metrics.SMALL)
        val keyStyle = style.copy(color = Metrics.MUTED)
        val indent = depth * 12f
        for (property in properties) {
            val keyLines = breakLines(atoms(listOf(InlineRun(property.name)), keyStyle), keyWidth - indent - 12f)
            val valueLines = if (property.children.isEmpty()) breakLines(atoms(listOf(InlineRun(property.value)), style), contentWidth - keyWidth) else emptyList()
            val height = maxOf(keyLines.sumOf { it.height.toDouble() }, valueLines.sumOf { it.height.toDouble() }).toFloat()
            ensure(height)
            val top = y
            drawLines(keyLines, left + indent, keyWidth - indent - 12f, ColumnAlignment.Start)
            y = top
            drawLines(valueLines, left + keyWidth, contentWidth - keyWidth, ColumnAlignment.Start)
            y = top - height - 2f
            if (property.children.isNotEmpty()) properties(property.children, depth + 1, keyWidth)
        }
    }

    private fun propertyKeyWidth(properties: List<ExportProperty>, depth: Int): Float {
        val keyStyle = TextStyle(size = Metrics.SMALL)
        fun widest(items: List<ExportProperty>, level: Int): Float =
            items.maxOfOrNull { maxOf(level * 12f + measure(listOf(InlineRun(it.name)), keyStyle), widest(it.children, level + 1)) } ?: 0f
        return (widest(properties, depth) + 16f).coerceIn(60f, contentWidth * 0.35f)
    }

    private fun block(node: DocNode, pageId: PageId, index: Int, next: DocNode?) {
        if (node !is DocNode.Paragraph) clearFloat()
        when (node) {
            is DocNode.Heading -> {
                val size = Metrics.HEADINGS[node.level - 1] * headingScale
                y -= if (node.level == 1) 14f else 10f
                val style = TextStyle(FontRole.Heading, size)
                val lines = breakLines(atoms(node.runs, style), contentWidth)
                // Keep a heading with the first lines of what follows.
                ensure(lines.sumOf { it.height.toDouble() }.toFloat() + 2 * Metrics.BODY * Metrics.LEADING)
                // Headings inside quotes and callouts (index -1) are not in the outline.
                if (index >= 0) mark(headingTarget(pageId, index))
                drawLines(lines, left, contentWidth, ColumnAlignment.Start)
                y -= 3f
            }
            is DocNode.Paragraph -> {
                paragraph(node.runs, TextStyle(), left, contentWidth)
                y -= Metrics.PARAGRAPH_GAP
            }
            is DocNode.ListItem -> {
                if (smart) {
                    val height = listItem(node.marker, node.runs, TextStyle(), left, contentWidth, draw = false)
                    if (height <= Metrics.SHORT_BLOCK_LINES * Metrics.BODY * Metrics.LEADING + 1f) ensure(height)
                }
                listItem(node.marker, node.runs, TextStyle(), left, contentWidth)
                if (next !is DocNode.ListItem) y -= Metrics.PARAGRAPH_GAP else y -= 1.5f
            }
            is DocNode.Container -> container(node, pageId)
            is DocNode.Code -> {
                code(node.text)
                y -= Metrics.PARAGRAPH_GAP + 2f
            }
            is DocNode.Math -> {
                mathBlock(node.latex)
                y -= Metrics.PARAGRAPH_GAP
            }
            is DocNode.Image -> {
                // A wrapped image leaves y at its top: the paragraph after it starts beside it.
                if (!imageBlock(node, next)) y -= Metrics.PARAGRAPH_GAP
            }
            DocNode.Divider -> {
                y -= 6f
                ensure(1f)
                currentPage().line(left, y, left + contentWidth, y, Metrics.LINE, 0.75f)
                y -= 8f
            }
            is DocNode.TableBlock -> {
                y -= 2f
                table(node.table)
                y -= Metrics.PARAGRAPH_GAP + 2f
            }
            is DocNode.Database -> {
                if (node.title.isNotBlank()) {
                    val lines = breakLines(atoms(listOf(InlineRun(node.title.trim())), TextStyle(FontRole.Semibold)), contentWidth)
                    ensure(lines.sumOf { it.height.toDouble() }.toFloat() + 40f)
                    drawLines(lines, left, contentWidth, ColumnAlignment.Start)
                    y -= 2f
                }
                val table = node.table
                if (table == null) {
                    paragraph(listOf(InlineRun("This database view could not be exported.", italic = true)), TextStyle(color = Metrics.MUTED), left, contentWidth)
                } else {
                    table(table)
                }
                y -= Metrics.PARAGRAPH_GAP + 2f
            }
        }
    }

    /**
     * A quote or callout (docs/callouts.md §7): a bar left of its children, which are laid out narrower; a callout's
     * bar takes its type's colour and its title comes first in SemiBold. A collapsed callout prints expanded.
     */
    private fun container(node: DocNode.Container, pageId: PageId) {
        val callout = node.callout
        val color = callout?.let { calloutColor(it.type) } ?: Metrics.TEXT
        if (smart) {
            val height = measure(node, pageId)
            if (height <= (sheetHeight - Metrics.MARGIN_TOP - Metrics.MARGIN_BOTTOM) / 3) ensure(height)
        }
        ensure(Metrics.BODY * Metrics.LEADING)
        val bar = Bar(left, color, y)
        openBars += bar
        left += Metrics.CONTAINER_INDENT
        contentWidth -= Metrics.CONTAINER_INDENT
        if (callout != null) {
            paragraph(callout.title, TextStyle(FontRole.Semibold, color = color), left, contentWidth)
            y -= Metrics.PARAGRAPH_GAP
        }
        node.children.forEachIndexed { childIndex, child -> block(child, pageId, -1, node.children.getOrNull(childIndex + 1)) }
        // The last child's gap belongs below the bar.
        if (node.children.isNotEmpty() || callout != null) y += Metrics.PARAGRAPH_GAP
        currentPage().fillRect(bar.x, y, Metrics.BAR, (bar.top - y).coerceAtLeast(0f), bar.color)
        openBars.remove(bar)
        left -= Metrics.CONTAINER_INDENT
        contentWidth += Metrics.CONTAINER_INDENT
        y -= Metrics.PARAGRAPH_GAP
    }

    /** GitHub's alert colours (callouts.md §7) until the mockup's tones are approved. */
    private fun calloutColor(type: CalloutType): PdfColor = when (type) {
        CalloutType.Note -> PdfColor.rgb(0x0969DA)
        CalloutType.Tip -> PdfColor.rgb(0x1A7F37)
        CalloutType.Important -> PdfColor.rgb(0x8250DF)
        CalloutType.Warning -> PdfColor.rgb(0x9A6700)
        CalloutType.Caution -> PdfColor.rgb(0xCF222E)
    }

    private fun paragraph(runs: List<InlineRun>, style: TextStyle, x: Float, width: Float) {
        val float = floatBeside(x, width)
        if (float == null) {
            drawLinesKept(breakLines(atoms(runs, style), width), width, ColumnAlignment.Start) { line, offset -> drawLine(line, x + offset, y) }
            return
        }
        // Beside a wrapped image: narrower lines while their top is beside it. Those never move to another sheet (the
        // image fits on this one); the lines under it paginate as usual.
        val top = y
        val lines = breakLines(atoms(runs, style)) { used -> if (top - used > float.bottom) float.textWidth else width }
        for (line in lines) {
            if (y <= float.bottom) ensure(line.height)
            drawLine(line, x, y)
            y -= line.height
        }
    }

    /** A list item at ([x], width): marker in an 18 pt column per level, the text after it. Used in cells too. */
    private fun listItem(marker: ListItemMarker, runs: List<InlineRun>, style: TextStyle, x: Float, width: Float, draw: Boolean = true, paginate: Boolean = true): Float {
        val indent = marker.level * Metrics.LIST_INDENT
        val textX = x + indent + Metrics.LIST_INDENT
        val textStyle = if (marker.kind == BlockKind.Checkbox && marker.checked) style.copy(color = Metrics.MUTED) else style
        val lines = breakLines(atoms(runs.ifEmpty { listOf(InlineRun(" ")) }, textStyle), (width - indent - Metrics.LIST_INDENT).coerceAtLeast(20f))
        if (!draw) return lines.sumOf { it.height.toDouble() }.toFloat()
        lines.forEachIndexed { index, line ->
            if (paginate) ensure(line.height)
            if (index == 0) drawMarker(marker, style, x + indent, y - line.ascent)
            drawLine(line, textX, y)
            y -= line.height
        }
        return 0f
    }

    private fun drawMarker(marker: ListItemMarker, style: TextStyle, x: Float, baseline: Float) {
        val page = currentPage()
        val size = style.size
        when (marker.kind) {
            BlockKind.NumberedItem -> {
                val text = "${marker.number}."
                val atom = textAtom(text, style, isSpace = false)
                drawText(atom, x + Metrics.LIST_INDENT - 5f - atom.width, baseline)
            }
            BlockKind.Checkbox -> {
                val box = size * 0.85f
                val boxX = x + 1f
                val boxY = baseline - size * 0.08f
                if (marker.checked) {
                    page.fillRect(boxX, boxY, box, box, Metrics.ACCENT, 2f)
                    page.polyline(
                        listOf(boxX + box * 0.22f to boxY + box * 0.52f, boxX + box * 0.42f to boxY + box * 0.3f, boxX + box * 0.78f to boxY + box * 0.72f),
                        Metrics.WHITE,
                        1.2f,
                    )
                } else {
                    page.strokeRect(boxX, boxY, box, box, Metrics.MUTED, 0.8f, 2f)
                }
            }
            else -> {
                val diameter = size * 0.36f
                val centerX = x + 5f
                val centerY = baseline + size * 0.33f
                if (marker.level % 2 == 0) {
                    page.fillRect(centerX - diameter / 2, centerY - diameter / 2, diameter, diameter, style.color, diameter / 2)
                } else {
                    page.strokeRect(centerX - diameter / 2, centerY - diameter / 2, diameter, diameter, style.color, 0.7f, diameter / 2)
                }
            }
        }
    }

    private fun code(text: String) {
        val style = TextStyle(FontRole.Mono, Metrics.CODE)
        val padding = 9f
        val lines = text.replace("\t", "    ").split('\n').flatMap { source ->
            // Code keeps its spaces: break by width only, character by character.
            val atom = textAtom(source.ifEmpty { " " }, style, isSpace = false)
            breakLines(splitAtom(atom), contentWidth - 2 * padding)
        }
        val lineHeight = Metrics.CODE * 1.5f
        fun background(height: Float) = currentPage().fillRect(left, y - height, contentWidth, height, Metrics.SURFACE)
        if (smart && lines.size <= Metrics.SHORT_CODE_LINES) ensure(2 * padding + lines.size * lineHeight)
        ensure(padding + lineHeight)
        background(padding)
        y -= padding
        for (line in lines) {
            if (y - lineHeight < bottom) {
                newSheet()
            }
            background(lineHeight)
            drawLine(Line(line.atoms, line.width, Metrics.CODE * 1.1f, Metrics.CODE * 0.4f), left + padding, y)
            y -= lineHeight
        }
        if (y - padding < bottom) newSheet()
        background(padding)
        y -= padding
    }

    private fun mathBlock(latex: String) {
        val image = input.math[MathKey(latex, display = true)]
        if (image == null) {
            code(latex)
            return
        }
        val scale = minOf(1f, contentWidth / image.widthPt)
        val height = image.heightPt * scale
        y -= 4f
        ensure(height)
        val width = image.widthPt * scale
        currentPage().image(pdfImage(image.image), left + (contentWidth - width) / 2, y - height, width, height)
        y -= height + 4f
    }

    /**
     * An image block (docs/images.md "Export"): the decoded pixels the caller passed, at the block's height (dp) or the
     * image's natural size (its pixels as dp), sized as a share of the column like in the editor ([Metrics.EDITOR_COLUMN_DP])
     * and times [PdfOptions.imageScale]; the width follows the ratio and is never wider than the column, the height never
     * more than [Metrics.MAX_IMAGE_SHARE] × the scale of a sheet's text height (nor more than all of it), ratio kept.
     * Else the alt text in italics.
     */
    private fun imageBlock(node: DocNode.Image, next: DocNode? = null): Boolean {
        val image = node.image
        val pixels = ((image.target as? io.hiki.core.markdown.ImageTarget.File)?.id?.let { input.images[it] })?.let { file ->
            file.pixels?.let { it to file.info }
        }
        if (pixels == null) {
            val label = image.alt.ifBlank { (image.target as? io.hiki.core.markdown.ImageTarget.External)?.url ?: "" }
            val text = if (label.isBlank()) "Image not available" else "Image: $label"
            paragraph(listOf(InlineRun(text, italic = true)), TextStyle(color = Metrics.MUTED), left, contentWidth)
            return false
        }
        val (raster, info) = pixels
        // One dp is the share of the column it is of the editor's widest column, times the chosen scale.
        val scale = options.imageScale.coerceIn(PdfOptions.MIN_IMAGE_SCALE, PdfOptions.MAX_IMAGE_SCALE)
        val dpToPt = paperContentWidth / Metrics.EDITOR_COLUMN_DP * scale
        val naturalWidth = (if (info.width > 0) info.width else raster.width) * dpToPt
        val naturalHeight = (if (info.height > 0) info.height else raster.height) * dpToPt
        // The block's height (dp) sets the size, the width follows from the ratio; the column caps it.
        val requestedHeight = image.height?.let { it * dpToPt } ?: naturalHeight
        val requestedWidth = if (naturalHeight > 0f) naturalWidth * requestedHeight / naturalHeight else naturalWidth
        val width = minOf(requestedWidth, contentWidth)
        val height = if (requestedWidth > 0f) requestedHeight * width / requestedWidth else requestedHeight
        val textHeight = paper.heightPt - Metrics.MARGIN_TOP - Metrics.MARGIN_BOTTOM
        val fittedHeight = minOf(height, textHeight * minOf(1f, Metrics.MAX_IMAGE_SHARE * scale))
        val fittedWidth = if (height > 0f) width * fittedHeight / height else width
        // Text flows beside a narrow image followed by a paragraph: the image at the column's end, its caption under it.
        val wraps = options.wrapText && !measuring && next is DocNode.Paragraph && fittedWidth <= contentWidth * Metrics.WRAP_MAX_SHARE
        val captionWidth = if (wraps) fittedWidth else contentWidth
        // The caption (the alt text) stays with its image: on the same sheet, centred under it (wrapped: at its end).
        val caption = image.alt.trim().takeIf { options.imageCaptions && it.isNotEmpty() }
            ?.let { breakLines(atoms(listOf(InlineRun(it)), TextStyle(size = Metrics.CAPTION, color = Metrics.MUTED)), captionWidth) }
            .orEmpty()
        val captionHeight = if (caption.isEmpty()) 0f else 4f + caption.sumOf { it.height.toDouble() }.toFloat()
        y -= 4f
        ensure(fittedHeight + captionHeight)
        val x = if (wraps) left + contentWidth - fittedWidth else left + (contentWidth - fittedWidth) / 2
        val top = y
        currentPage().image(pdfImage(raster), x, y - fittedHeight, fittedWidth, fittedHeight, Metrics.IMAGE_RADIUS)
        y -= fittedHeight
        if (caption.isNotEmpty()) {
            y -= 4f
            if (wraps) {
                drawLines(caption, x, captionWidth, ColumnAlignment.End, paginate = false)
            } else {
                drawLines(caption, left, contentWidth, ColumnAlignment.Center, paginate = false)
            }
        }
        if (wraps) {
            wrapFloat = WrapFloat(currentPage(), left, contentWidth, bottom = y - Metrics.WRAP_GAP, textWidth = contentWidth - fittedWidth - Metrics.WRAP_GAP)
            y = top
            return true
        }
        y -= 4f
        return false
    }

    // ---- Tables ----

    private class CellLayout(val heightOf: () -> Float, val draw: (x: Float, width: Float) -> Unit)

    private fun table(table: TableNode) {
        val columns = table.alignments.size
        val bodyStyle = TextStyle(size = Metrics.SMALL)
        val headerStyle = bodyStyle.copy(role = FontRole.Semibold)
        fun styleOf(row: Int) = if (row == 0) headerStyle else bodyStyle
        val padding = 2 * Metrics.CELL_PADDING_X
        // Natural width: every cell line on one line; minimum: its widest word.
        val natural = FloatArray(columns)
        val minimum = FloatArray(columns) { Metrics.MIN_COLUMN }
        table.rows.forEachIndexed { rowIndex, row ->
            row.forEachIndexed { column, cell ->
                for (line in cell.lines) {
                    val indent = line.item?.let { (it.level + 1) * Metrics.LIST_INDENT } ?: 0f
                    val lineAtoms = atoms(line.runs, styleOf(rowIndex))
                    natural[column] = maxOf(natural[column], indent + lineAtoms.sumOf { it.width.toDouble() }.toFloat() + padding)
                    val widest = lineAtoms.filter { !(it is TextAtom && it.isSpace) }.maxOfOrNull { it.width } ?: 0f
                    minimum[column] = maxOf(minimum[column], (indent + widest + padding).coerceAtMost(contentWidth / 3))
                }
                natural[column] = maxOf(natural[column], minimum[column])
            }
        }
        val widths = columnWidths(natural, minimum, contentWidth)
        val tableWidth = widths.sum()

        fun cellHeight(row: Int, column: Int): Float =
            cellLines(table.rows[row][column], styleOf(row), widths[column] - padding, measureOnly = true, x = 0f, alignment = table.alignments[column])
        fun rowHeight(row: Int): Float = (0 until columns).maxOf { cellHeight(row, it) } + 2 * Metrics.CELL_PADDING_Y

        fun drawRow(row: Int, height: Float) {
            val page = currentPage()
            if (row == 0) page.fillRect(left, y - height, tableWidth, height, Metrics.SURFACE)
            var x = left
            for (column in 0 until columns) {
                page.strokeRect(x, y - height, widths[column], height, Metrics.LINE, 0.6f)
                val top = y
                y -= Metrics.CELL_PADDING_Y
                cellLines(table.rows[row][column], styleOf(row), widths[column] - padding, measureOnly = false, x = x + Metrics.CELL_PADDING_X, alignment = table.alignments[column])
                y = top
                x += widths[column]
            }
            y -= height
        }

        val headerHeight = rowHeight(0)
        val firstBody = if (table.rows.size > 1) rowHeight(1) else 0f
        ensure(headerHeight + firstBody)
        drawRow(0, headerHeight)
        for (row in 1 until table.rows.size) {
            val height = rowHeight(row)
            if (y - height < bottom) {
                newSheet()
                drawRow(0, headerHeight) // the header repeats on every sheet
            }
            drawRow(row, height)
        }
    }

    private fun columnWidths(natural: FloatArray, minimum: FloatArray, available: Float): FloatArray {
        if (natural.sum() <= available) return natural
        if (minimum.sum() >= available) return FloatArray(natural.size) { available * minimum[it] / minimum.sum() }
        val spare = available - minimum.sum()
        val growth = FloatArray(natural.size) { natural[it] - minimum[it] }
        val totalGrowth = growth.sum()
        return FloatArray(natural.size) { minimum[it] + if (totalGrowth > 0f) spare * growth[it] / totalGrowth else 0f }
    }

    /** Lays out (or only measures) a cell's lines at [x] with [width]; returns the height. */
    private fun cellLines(cell: TableNodeCell, style: TextStyle, width: Float, measureOnly: Boolean, x: Float, alignment: ColumnAlignment): Float {
        var height = 0f
        for (line in cell.lines) {
            val item = line.item
            if (item != null) {
                val itemHeight = listItem(item, line.runs, style, x, width, draw = false)
                if (!measureOnly) listItem(item, line.runs, style, x, width, draw = true, paginate = false)
                height += itemHeight
            } else {
                val lines = breakLines(atoms(line.runs.ifEmpty { listOf(InlineRun(" ")) }, style), width)
                height += lines.sumOf { it.height.toDouble() }.toFloat()
                if (!measureOnly) drawLines(lines, x, width, alignment, paginate = false)
            }
        }
        return if (cell.lines.isEmpty()) style.size * Metrics.LEADING else height
    }

    // ---- Lines ----

    private fun drawLines(lines: List<Line>, x: Float, width: Float, alignment: ColumnAlignment, paginate: Boolean = true) {
        for (line in lines) {
            if (paginate) ensure(line.height)
            val offset = when (alignment) {
                ColumnAlignment.Start -> 0f
                ColumnAlignment.Center -> (width - line.width) / 2
                ColumnAlignment.End -> width - line.width
            }
            drawLine(line, x + offset, y)
            y -= line.height
        }
    }

    private fun drawLine(line: Line, x: Float, top: Float) {
        val baseline = top - line.ascent
        var cursor = x
        for (atom in line.atoms) {
            when (atom) {
                is TextAtom -> drawText(atom, cursor, baseline)
                is ImageAtom -> currentPage().image(pdfImage(atom.image.image), cursor, baseline - atom.depth, atom.width, atom.height)
                BreakAtom -> Unit
            }
            cursor += atom.width
        }
    }

    private fun drawText(atom: TextAtom, x: Float, baseline: Float) {
        val page = currentPage()
        val style = atom.style
        val size = style.size
        if (style.codeBackground) page.fillRect(x, baseline - size * 0.3f, atom.width, size * 1.25f, Metrics.SURFACE)
        if (!atom.isSpace) {
            var cursor = x
            for (run in atom.runs) {
                page.text(run.font, size, cursor, baseline, run.glyphs, run.texts, style.color, if (style.italic) 0.2f else 0f, actualText = if (run.missing) run.texts.joinToString("") else null)
                cursor += run.width
            }
        }
        if (style.strikethrough) page.line(x, baseline + size * 0.3f, x + atom.width, baseline + size * 0.3f, style.color, size * 0.06f)
        val link = style.link
        if (link != null) {
            page.line(x, baseline - size * 0.15f, x + atom.width, baseline - size * 0.15f, Metrics.ACCENT, size * 0.05f)
            page.links += PdfLink(x, baseline - size * 0.3f, atom.width, size * 1.25f, link)
        }
    }

    /** Greedy line breaking: spaces never start a line, a word wider than the line is split by characters. */
    private fun breakLines(atoms: List<Atom>, width: Float): List<Line> = breakLines(atoms) { width }

    /** [breakLines] with each line as wide as [widthAt] says for the height of the lines above it. */
    private fun breakLines(atoms: List<Atom>, widthAt: (usedHeight: Float) -> Float): List<Line> {
        val lines = ArrayList<Line>()
        var current = ArrayList<Atom>()
        var currentWidth = 0f
        var usedHeight = 0f
        var width = widthAt(0f)
        fun finish() {
            while (current.lastOrNull().let { it is TextAtom && it.isSpace && !it.style.codeBackground }) current.removeAt(current.lastIndex)
            val finished = line(current)
            lines += finished
            usedHeight += finished.height
            width = widthAt(usedHeight)
            current = ArrayList()
            currentWidth = 0f
        }
        val queue = ArrayDeque(atoms)
        while (queue.isNotEmpty()) {
            val atom = queue.removeFirst()
            when {
                atom is BreakAtom -> finish()
                atom is TextAtom && atom.isSpace && current.isEmpty() && lines.isNotEmpty() -> Unit
                currentWidth + atom.width <= width + 0.01f -> {
                    current += atom
                    currentWidth += atom.width
                }
                atom is TextAtom && atom.isSpace -> finish()
                current.isEmpty() && atom is TextAtom && atom.runs.sumOf { it.glyphs.size } > 1 -> {
                    // A word wider than a whole line: place as many characters as fit.
                    val pieces = splitAtom(atom)
                    for (index in pieces.indices.reversed()) queue.addFirst(pieces[index])
                    val first = queue.removeFirst()
                    current += first
                    currentWidth += first.width
                }
                current.isEmpty() -> {
                    current += atom
                    currentWidth += atom.width
                }
                else -> {
                    finish()
                    queue.addFirst(atom)
                }
            }
        }
        if (current.isNotEmpty() || lines.isEmpty()) finish()
        return lines
    }

    private fun line(atoms: List<Atom>): Line {
        var ascent = 0f
        var descent = 0f
        for (atom in atoms) {
            when (atom) {
                is TextAtom -> {
                    val size = atom.style.size
                    val leading = size * (Metrics.LEADING - 1f) / 2
                    ascent = maxOf(ascent, size * 0.95f + leading)
                    descent = maxOf(descent, size * 0.25f + leading)
                }
                is ImageAtom -> {
                    ascent = maxOf(ascent, atom.height - atom.depth + 1f)
                    descent = maxOf(descent, atom.depth + 1f)
                }
                BreakAtom -> Unit
            }
        }
        if (ascent == 0f) {
            val size = (atoms.firstOrNull() as? TextAtom)?.style?.size ?: Metrics.BODY
            val leading = size * (Metrics.LEADING - 1f) / 2
            ascent = size * 0.95f + leading
            descent = size * 0.25f + leading
        }
        return Line(atoms, atoms.sumOf { it.width.toDouble() }.toFloat(), ascent, descent)
    }

    // ---- Atoms ----

    private fun measure(runs: List<InlineRun>, style: TextStyle): Float = atoms(runs, style).sumOf { it.width.toDouble() }.toFloat()

    /** [runs] as words, spaces and line breaks in [base] style plus each run's own formatting. */
    private fun atoms(runs: List<InlineRun>, base: TextStyle): List<Atom> {
        val result = ArrayList<Atom>()
        for (run in runs) {
            if (run.math != null) {
                val image = input.math[MathKey(run.math, display = false)]
                if (image != null) {
                    result += ImageAtom(image, base.size / Metrics.BODY)
                    continue
                }
            }
            val style = styleOf(run, base)
            val text = if (run.math != null) "$${run.math}$" else run.text
            val word = StringBuilder()
            fun flushWord() {
                if (word.isNotEmpty()) result += textAtom(word.toString(), style, isSpace = false)
                word.clear()
            }
            for (character in text) {
                when (character) {
                    '\n' -> { flushWord(); result += BreakAtom }
                    ' ', '\t' -> { flushWord(); result += textAtom(" ", style, isSpace = true) }
                    else -> word.append(character)
                }
            }
            flushWord()
        }
        return result
    }

    private fun styleOf(run: InlineRun, base: TextStyle): TextStyle {
        val code = run.code || run.math != null
        val bold = run.bold || base.role == FontRole.Bold
        val role = when {
            code -> if (bold) FontRole.MonoBold else FontRole.Mono
            base.role == FontRole.Heading -> FontRole.Heading
            base.role == FontRole.Semibold -> if (run.bold) FontRole.Bold else FontRole.Semibold
            bold -> FontRole.Bold
            else -> base.role
        }
        val target = run.linkTarget?.takeIf { it in exported }?.let(::pageTarget)
        return base.copy(
            role = role,
            size = if (code) base.size * 0.9f else base.size,
            italic = run.italic || base.italic,
            strikethrough = run.strikethrough || base.strikethrough,
            codeBackground = code,
            color = if (run.linkTarget != null && target != null) Metrics.ACCENT else base.color,
            link = target,
        )
    }

    /** [text] as glyphs; a character the style's font lacks comes from Inter or JetBrains Mono, else `.notdef`. */
    private fun textAtom(text: String, style: TextStyle, isSpace: Boolean): TextAtom {
        val runs = ArrayList<GlyphRun>()
        var font: FontRole? = null
        var missing = false
        val glyphs = ArrayList<Int>()
        val texts = ArrayList<String>()
        var width = 0
        fun flush() {
            val role = font ?: return
            if (glyphs.isNotEmpty()) runs += GlyphRun(pdfFont(role), glyphs.toIntArray(), texts.toList(), width * style.size / ttfs.getValue(role).unitsPerEm, missing)
            glyphs.clear()
            texts.clear()
            width = 0
        }
        var index = 0
        while (index < text.length) {
            val high = text[index]
            val codePoint: Int
            val length: Int
            if (high.isHighSurrogate() && index + 1 < text.length && text[index + 1].isLowSurrogate()) {
                codePoint = 0x10000 + ((high.code - 0xD800) shl 10) + (text[index + 1].code - 0xDC00)
                length = 2
            } else {
                codePoint = high.code
                length = 1
            }
            val characterText = text.substring(index, index + length)
            index += length
            if (codePoint < 32 || codePoint in 0xFE00..0xFE0F || codePoint == 0x200D) continue // controls, variation selectors, joiners
            val found = (sequenceOf(style.role) + fallbacks).firstOrNull { ttfs.getValue(it).hasGlyph(codePoint) }
            val role = found ?: style.role
            if (role != font || (found == null) != missing) {
                flush()
                font = role
                missing = found == null
            }
            val ttf = ttfs.getValue(role)
            val glyph = ttf.glyph(codePoint)
            glyphs += glyph
            texts += characterText
            width += ttf.advance(glyph)
        }
        flush()
        return TextAtom(runs, style, isSpace)
    }

    /** One atom per glyph, for breaking a word (or a code line) anywhere. */
    private fun splitAtom(atom: TextAtom): List<Atom> = atom.runs.flatMap { run ->
        val ttf = run.font.font
        run.glyphs.indices.map { index ->
            val glyph = run.glyphs[index]
            TextAtom(listOf(GlyphRun(run.font, intArrayOf(glyph), listOf(run.texts[index]), ttf.advance(glyph) * atom.style.size / ttf.unitsPerEm, run.missing)), atom.style, atom.isSpace)
        }
    }

    // ---- Pages ----

    private fun currentPage(): PdfPageContent = page ?: newSheet()

    private fun newSheet(): PdfPageContent {
        check(!measuring) { "a measured block never starts a sheet" }
        // Open quote bars run to the bottom margin of the sheet they leave and go on from the top of the next.
        page?.let { leaving -> for (bar in openBars) leaving.fillRect(bar.x, bottom, Metrics.BAR, bar.top - bottom, bar.color) }
        for (bar in openBars) bar.top = sheetHeight - Metrics.MARGIN_TOP
        val created = writer.newPage(paper.widthPt, sheetHeight)
        page = created
        y = sheetHeight - Metrics.MARGIN_TOP
        return created
    }

    /** Starts a new sheet unless [height] fits above the bottom margin (a block taller than a sheet starts on top). */
    private fun ensure(height: Float) {
        if (page == null || (y - height < bottom && y < sheetHeight - Metrics.MARGIN_TOP - 0.5f)) newSheet()
    }

    private fun mark(target: String) {
        if (!measuring) writer.destination(target, writer.pages.lastIndex, y + 6f)
    }

    /** One long sheet ends below its content: the last sheet's visible area starts a bottom margin under [y]. */
    private fun trimLastSheet() {
        val last = writer.pages.lastOrNull() ?: return
        last.bottom = (y - Metrics.MARGIN_BOTTOM).coerceIn(0f, last.height - Metrics.MARGIN_TOP - Metrics.MARGIN_BOTTOM)
    }

    /** The header and footer slots ([PdfOptions.header], [PdfOptions.footer]) on every sheet. */
    private fun decorateSheets() {
        val total = writer.pages.size
        val style = TextStyle(size = Metrics.BAND, color = Metrics.MUTED)
        writer.pages.forEachIndexed { index, sheet ->
            page = sheet
            if (!options.header.isEmpty && (index > 0 || options.headerOnFirstSheet)) {
                val baseline = sheet.height - Metrics.MARGIN_TOP / 2
                if (band(options.header, baseline, style, index, total)) {
                    sheet.line(left, baseline - 6f, left + contentWidth, baseline - 6f, Metrics.LINE, 0.5f)
                }
            }
            if (!options.footer.isEmpty) band(options.footer, sheet.bottom + Metrics.MARGIN_BOTTOM / 2 - 4f, style, index, total)
        }
    }

    /** One header or footer line at [baseline]; false when every slot came out empty. */
    private fun band(band: PdfBand, baseline: Float, style: TextStyle, index: Int, total: Int): Boolean {
        val slotWidth = (contentWidth - 24f) / 3
        var drew = false
        band.slots.forEachIndexed { position, slot ->
            val text = when (slot) {
                PdfSlot.None -> null
                PdfSlot.Date -> options.date
                PdfSlot.Text -> options.text
                PdfSlot.Organization -> options.organization?.name
                PdfSlot.PageNumber -> if (total > 1 && !options.onePage) "${index + 1} / $total" else null
            }?.replace('\n', ' ')?.trim()?.takeIf { it.isNotEmpty() } ?: return@forEachIndexed
            val icon = if (slot == PdfSlot.Organization) Metrics.BAND * 1.3f else 0f
            val iconGap = if (icon > 0f) 4f else 0f
            val atom = fitted(text, style, slotWidth - icon - iconGap)
            val width = icon + iconGap + atom.width
            val x = when (position) {
                0 -> left
                1 -> left + (contentWidth - width) / 2
                else -> left + contentWidth - width
            }
            if (icon > 0f) organizationIcon(x, baseline - Metrics.BAND * 0.25f, icon)
            drawText(atom, x + icon + iconGap, baseline)
            drew = true
        }
        return drew
    }

    /** The organization's icon (or its initials on a badge) as a [size] square from ([x], [bottomY]). */
    private fun organizationIcon(x: Float, bottomY: Float, size: Float) {
        val organization = options.organization ?: return
        val sheet = currentPage()
        val icon = organization.icon
        if (icon != null) {
            sheet.image(pdfImage(icon), x, bottomY, size, size, size * 0.25f)
            return
        }
        sheet.fillRect(x, bottomY, size, size, Metrics.ACCENT, size * 0.25f)
        val initials = organization.name.split(' ').filter { it.isNotBlank() }.take(2).joinToString("") { it.take(1).uppercase() }.ifEmpty { "?" }
        val atom = textAtom(initials, TextStyle(FontRole.Bold, size * 0.5f, Metrics.WHITE), isSpace = false)
        drawText(atom, x + (size - atom.width) / 2, bottomY + size * 0.32f)
    }

    /** [text] in [style], shortened with "…" to fit [width]. */
    private fun fitted(text: String, style: TextStyle, width: Float): TextAtom {
        var atom = textAtom(text, style, isSpace = false)
        if (atom.width <= width) return atom
        var length = text.length
        while (length > 1) {
            length--
            atom = textAtom(text.take(length).trimEnd() + "…", style, isSpace = false)
            if (atom.width <= width) return atom
        }
        return atom
    }
}
