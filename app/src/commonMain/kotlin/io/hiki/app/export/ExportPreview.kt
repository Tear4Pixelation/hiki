package io.hiki.app.export

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hiki.app.HikiFonts
import io.hiki.app.theme.withThemeFontFamily
import io.hiki.core.export.ExportBlock
import io.hiki.core.export.ExportFormat
import io.hiki.core.export.ExportHeader
import io.hiki.core.export.ExportInput
import io.hiki.core.export.ExportPage
import io.hiki.core.export.ExportProperty
import io.hiki.core.export.PageExport
import io.hiki.core.export.PaperSize
import io.hiki.core.markdown.ColumnAlignment
import io.hiki.core.markdown.Table
import io.hiki.core.markdown.TableMarkdown

// The file as it will look (docs/export.md "Export dialog"; reference Protiki/export/export.html `.paper`, `.htmlpage`,
// `.mdsource`): paper for PDF, a browser page for HTML, the source for Markdown. Scaled down; the files are light, so the
// paper keeps its own colours in dark mode.

/** The paper's own colours (the reference's `--paper*` tokens). */
private object Paper {
    val Background = Color(0xFFFFFFFF)
    val Ink = Color(0xFF1C1B1F)
    val Muted = Color(0xFF5F5D66)
    val Line = Color(0xFFD9D6DF)
    val Surface = Color(0xFFF2F0F5)
}

/** The reference's paper width on desktop (300 px); the phone's is 200. Text and spacing scale with the width. */
internal val ReferencePaperWidth: Dp = 300.dp

/** At most this many blocks are drawn: the preview shows the start of the file. */
private const val PREVIEW_BLOCKS = 24

/** At most this many Markdown lines. */
private const val PREVIEW_LINES = 160

/**
 * The preview of [state]'s file, cross-faded when the format changes. [paperWidth] is the PDF sheet's width (300 dp on
 * desktop, 200 on phones; less in narrow zones); [compact] uses the phone's Markdown size.
 */
@Composable
internal fun ExportPreviewContent(state: ExportDialogState, paperWidth: Dp, compact: Boolean, modifier: Modifier = Modifier) {
    val page = state.page
    if (page == null) {
        if (state.pageFailed) {
            Text(
                "Couldn’t show a preview",
                style = TextStyle(fontSize = 12.sp, lineHeight = 16.sp).withThemeFontFamily(),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = modifier.padding(top = 24.dp).testTag("export-preview-failed"),
            )
        }
        return
    }
    val shown = remember(page, state.includeProperties) { if (state.includeProperties) page else page.copy(properties = emptyList()) }
    val header = state.header()
    val title = header?.let { it.text?.takeIf(String::isNotBlank) ?: page.displayTitle }
    // The preview's text ignores the app's text size: it is a picture of the file.
    val density = LocalDensity.current
    CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 1f)) {
        Crossfade(state.format, animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(), modifier = modifier, label = "export-preview") { format ->
            when (format) {
                ExportFormat.Markdown -> MarkdownSource(shown, header, state.includeSubpages, compact)
                ExportFormat.Html -> HtmlPage(shown, title, state.fileName)
                ExportFormat.Pdf -> {
                    val rendering = state.rendering
                    if (rendering != null) PdfSheetsPreview(rendering, paperWidth) else PdfSheet(shown, title, if (state.paper == ExportPaper.Letter) PaperSize.Letter else PaperSize.A4, paperWidth, state.sheets)
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------
// Markdown: the real text of the export (mono 11/17, 10/15 on phones), front matter in `tertiary`; with subpages the
// ZIP's other files listed dim after it.

@Composable
private fun MarkdownSource(page: ExportPage, header: ExportHeader?, withSubpages: Boolean, compact: Boolean) {
    val colors = MaterialTheme.colorScheme
    val text = remember(page, header, withSubpages, colors.tertiary, colors.onSurfaceVariant) {
        markdownPreview(page, header, withSubpages, colors.tertiary, colors.onSurfaceVariant)
    }
    Text(
        text,
        style = TextStyle(
            fontFamily = HikiFonts.monospace,
            fontSize = if (compact) 10.sp else 11.sp,
            lineHeight = if (compact) 15.sp else 17.sp,
            lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None),
        ),
        color = colors.onSurface,
        softWrap = false,
        overflow = TextOverflow.Clip,
        modifier = Modifier.fillMaxWidth().testTag("export-preview-markdown"),
    )
}

/** The Markdown file's text (the page alone: subpages are other files of the ZIP, listed dim). */
internal fun markdownPreview(page: ExportPage, header: ExportHeader?, withSubpages: Boolean, frontMatter: Color, dim: Color): AnnotatedString {
    val markdown = PageExport.export(ExportInput(page.copy(subpages = emptyList()), header = header), ExportFormat.Markdown).bytes.decodeToString()
    val lines = markdown.trimEnd('\n').lines().take(PREVIEW_LINES)
    val frontMatterEnd = if (lines.firstOrNull() == "---") lines.drop(1).indexOf("---") + 1 else -1
    val folder = PageExport.fileName(page.displayTitle, "md").removeSuffix(".md")
    val files = if (withSubpages) subpageFiles(page.subpages, folder) else emptyList()
    return buildAnnotatedString {
        lines.forEachIndexed { index, line ->
            if (index > 0) append('\n')
            if (index <= frontMatterEnd) withStyle(SpanStyle(color = frontMatter)) { append(line) } else append(line)
        }
        if (files.isNotEmpty()) {
            append("\n\n")
            withStyle(SpanStyle(color = dim)) { append(files.joinToString("\n")) }
        }
    }
}

private fun subpageFiles(pages: List<ExportPage>, folder: String): List<String> = pages.flatMap { child ->
    val stem = PageExport.fileName(child.displayTitle, "md").removeSuffix(".md")
    listOf("$folder/$stem.md") + subpageFiles(child.subpages, "$folder/$stem")
}

// ---------------------------------------------------------------------------------------------------------------
// HTML: a page with a small browser chrome (22 dp, three dots and the file name), 8/12 text.

@Composable
private fun HtmlPage(page: ExportPage, title: String?, fileName: String) {
    val shape = RoundedCornerShape(12.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .widthIn(max = 420.dp)
            .shadow(1.dp, shape)
            .clip(shape)
            .background(Paper.Background)
            .testTag("export-preview-html"),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.fillMaxWidth().height(22.dp).background(Paper.Surface).padding(horizontal = 8.dp),
        ) {
            repeat(3) { Box(Modifier.size(6.dp).clip(CircleShape).background(Paper.Line)) }
            Spacer(Modifier.width(2.dp))
            Text(fileName, style = paperText(7.sp, 1.2f), color = Paper.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Column(Modifier.fillMaxWidth().padding(start = 26.dp, end = 26.dp, top = 18.dp, bottom = 26.dp)) {
            PaperBody(page, title, PaperScale(body = 8f, lineHeight = 1.5f, title = 17f, heading = 12f, unit = 1f), pdf = false)
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------
// PDF: a sheet in A4 or Letter proportions (300 × 424 / 388 at the reference size), 6.2 text, "1 / N" at the bottom
// when the file has more than one sheet. The height animates when the paper changes.

@Composable
private fun PdfSheet(page: ExportPage, title: String?, paper: PaperSize, width: Dp, sheets: Int) {
    val unit = width / ReferencePaperWidth
    val height by animateDpAsState(width * (paper.heightPt / paper.widthPt), MaterialTheme.motionScheme.defaultSpatialSpec(), label = "export-paper-height")
    Box(
        Modifier
            .width(width)
            .height(height)
            .shadow(1.dp, RoundedCornerShape(0.dp))
            .background(Paper.Background)
            .clip(RoundedCornerShape(0.dp))
            .testTag("export-preview-pdf-${paper.name.lowercase()}"),
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 26.dp * unit, vertical = 28.dp * unit)) {
            PaperBody(page, title, PaperScale(body = 6.2f * unit, lineHeight = 1.45f, title = 14f * unit, heading = 10f * unit, unit = unit), pdf = true)
        }
        if (sheets > 1) {
            Text(
                "1 / $sheets",
                style = paperText((5f * unit).sp, 1.2f),
                color = Paper.Muted,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp * unit),
            )
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------
// The body both draw: the title (per the Header option), the properties (key in the muted ink), a rule under them in a
// PDF, then the first blocks.

/** Sizes of one rendition: text sizes in sp, [unit] scales spacing. */
private data class PaperScale(val body: Float, val lineHeight: Float, val title: Float, val heading: Float, val unit: Float)

@Composable
private fun paperText(size: TextUnit, lineHeight: Float, weight: FontWeight = FontWeight.Normal): TextStyle = TextStyle(
    fontSize = size,
    lineHeight = size * lineHeight,
    fontWeight = weight,
    lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None),
).withThemeFontFamily()

@Composable
private fun PaperBody(page: ExportPage, title: String?, scale: PaperScale, pdf: Boolean) {
    val unit = scale.unit
    val body = paperText(scale.body.sp, scale.lineHeight)
    if (title != null) {
        Text(
            title,
            style = paperText(scale.title.sp, 1.2f, FontWeight.SemiBold),
            color = Paper.Ink,
            modifier = Modifier.padding(bottom = (if (pdf) 7.dp else 8.dp) * unit).testTag("export-preview-title"),
        )
    }
    val properties = remember(page.properties) { flattenProperties(page.properties) }
    if (properties.isNotEmpty()) {
        PropertyGrid(properties, body, gap = 14.dp * unit, rowGap = 2.dp * unit, modifier = Modifier.padding(bottom = (if (pdf) 6.dp else 10.dp) * unit).testTag("export-preview-properties"))
        if (pdf) Box(Modifier.padding(bottom = 9.dp * unit).fillMaxWidth().height(0.5.dp).background(Paper.Line))
    }
    val items = remember(page.blocks) { previewItems(page.blocks) }
    items.forEach { item -> PreviewItemView(item, scale, body) }
}

/** Properties as rows, children (a group's) indented under their parent. */
private fun flattenProperties(properties: List<ExportProperty>, depth: Int = 0): List<Pair<String, String>> = properties.flatMap { property ->
    listOf(("  ".repeat(depth) + property.name) to property.value) + flattenProperties(property.children, depth + 1)
}

/** Keys in a column as wide as the widest key, values after [gap] (the reference's `max-content 1fr` grid). */
@Composable
private fun PropertyGrid(properties: List<Pair<String, String>>, style: TextStyle, gap: Dp, rowGap: Dp, modifier: Modifier = Modifier) {
    Layout(
        content = {
            properties.forEach { (key, value) ->
                Text(key, style = style, color = Paper.Muted, maxLines = 1)
                Text(inlineText(value), style = style, color = Paper.Ink)
            }
        },
        modifier = modifier.fillMaxWidth(),
    ) { measurables, constraints ->
        val gapPx = gap.roundToPx()
        val rowGapPx = rowGap.roundToPx()
        val keys = measurables.filterIndexed { index, _ -> index % 2 == 0 }.map { it.measure(constraints.copy(minWidth = 0, maxWidth = constraints.maxWidth / 2)) }
        val keyWidth = keys.maxOfOrNull { it.width } ?: 0
        val valueWidth = (constraints.maxWidth - keyWidth - gapPx).coerceAtLeast(0)
        val values = measurables.filterIndexed { index, _ -> index % 2 == 1 }.map { it.measure(constraints.copy(minWidth = 0, maxWidth = valueWidth)) }
        val rowHeights = keys.indices.map { maxOf(keys[it].height, values[it].height) }
        val height = rowHeights.sum() + rowGapPx * (rowHeights.size - 1).coerceAtLeast(0)
        layout(constraints.maxWidth, height) {
            var y = 0
            keys.indices.forEach { index ->
                keys[index].place(0, y)
                values[index].place(keyWidth + gapPx, y)
                y += rowHeights[index] + rowGapPx
            }
        }
    }
}

/** One drawable piece of the file's start. */
private sealed interface PreviewItem {
    data class Heading(val level: Int, val text: String) : PreviewItem
    data class Paragraph(val text: String, val bold: Boolean = false) : PreviewItem
    data class ListItem(val marker: String, val text: String, val depth: Int) : PreviewItem
    data class Code(val text: String) : PreviewItem
    data class Quote(val text: String) : PreviewItem
    data class TableItem(val table: Table) : PreviewItem
    data object Rule : PreviewItem
}

private val headingPattern = Regex("^(#{1,6})\\s+(.*)$")
private val taskPattern = Regex("^(\\s*)[-*+]\\s+\\[([ xX])]\\s+(.*)$")
private val bulletPattern = Regex("^(\\s*)[-*+]\\s+(.*)$")
private val numberedPattern = Regex("^(\\s*)(\\d+[.)])\\s+(.*)$")

/** The first blocks as preview items: headings, paragraphs, list items, tables, code, quotes and database views. */
private fun previewItems(blocks: List<ExportBlock>): List<PreviewItem> = buildList {
    for (block in blocks.take(PREVIEW_BLOCKS)) {
        when (block) {
            is ExportBlock.Database -> {
                if (block.title.isNotBlank()) add(PreviewItem.Paragraph(block.title, bold = true))
                if (block.table != null) add(PreviewItem.TableItem(block.table!!)) else add(PreviewItem.Paragraph("This view could not be exported."))
            }
            is ExportBlock.Text -> addAll(textItems(block.markdown))
        }
    }
}

private fun textItems(markdown: String): List<PreviewItem> {
    val text = markdown.trimEnd()
    val first = text.lineSequence().firstOrNull().orEmpty()
    TableMarkdown.parse(text)?.let { return listOf(PreviewItem.TableItem(it)) }
    if (first.startsWith("```")) return listOf(PreviewItem.Code(text.lines().drop(1).dropLastWhile { it.startsWith("```") }.joinToString("\n")))
    if (first.startsWith("$$")) return listOf(PreviewItem.Code(text.removePrefix("$$").removeSuffix("$$").trim()))
    if (first.trim() == "---" || first.trim() == "***") return listOf(PreviewItem.Rule)
    headingPattern.matchEntire(first)?.let { match -> return listOf(PreviewItem.Heading(match.groupValues[1].length, match.groupValues[2])) }
    if (first.startsWith(">")) return listOf(PreviewItem.Quote(text.lines().joinToString(" ") { it.removePrefix(">").trim() }))
    val listLines = text.lines()
    if (listLines.all { taskPattern.matches(it) || bulletPattern.matches(it) || numberedPattern.matches(it) }) {
        return listLines.map { line ->
            taskPattern.matchEntire(line)?.let { match ->
                // As the reference: a bullet, done tasks with a trailing ✓ (☑/☐ fall back to colour emoji).
                val done = match.groupValues[2] != " "
                PreviewItem.ListItem("•", match.groupValues[3] + if (done) " ✓" else "", match.groupValues[1].length / 2)
            } ?: numberedPattern.matchEntire(line)?.let { match ->
                PreviewItem.ListItem(match.groupValues[2], match.groupValues[3], match.groupValues[1].length / 2)
            } ?: bulletPattern.matchEntire(line)!!.let { match ->
                PreviewItem.ListItem("•", match.groupValues[2], match.groupValues[1].length / 2)
            }
        }
    }
    return listOf(PreviewItem.Paragraph(text.lines().joinToString(" ") { it.trim() }))
}

@Composable
private fun PreviewItemView(item: PreviewItem, scale: PaperScale, body: TextStyle) {
    val unit = scale.unit
    when (item) {
        is PreviewItem.Heading -> {
            val size = when (item.level) {
                1 -> scale.heading * 1.3f
                2 -> scale.heading
                else -> scale.heading * 0.85f
            }
            Text(inlineText(item.text), style = paperText(size.sp, 1.25f, FontWeight.SemiBold), color = Paper.Ink, modifier = Modifier.padding(top = 8.dp * unit, bottom = 3.dp * unit))
        }
        is PreviewItem.Paragraph -> Text(
            inlineText(item.text),
            style = if (item.bold) body.copy(fontWeight = FontWeight.SemiBold) else body,
            color = Paper.Ink,
            modifier = Modifier.padding(bottom = 4.dp * unit),
        )
        is PreviewItem.ListItem -> Row(Modifier.padding(start = 10.dp * unit * (item.depth + 1) - 6.dp * unit, bottom = 1.dp * unit)) {
            Text(item.marker, style = body, color = Paper.Ink, modifier = Modifier.widthIn(min = 6.dp * unit).padding(end = 3.dp * unit))
            Text(inlineText(item.text), style = body, color = Paper.Ink)
        }
        is PreviewItem.Code -> Text(
            item.text,
            style = body.copy(fontFamily = HikiFonts.monospace, fontSize = body.fontSize * 0.92f),
            color = Paper.Ink,
            modifier = Modifier.padding(vertical = 3.dp * unit).fillMaxWidth().background(Paper.Surface, RoundedCornerShape(2.dp * unit)).padding(4.dp * unit),
        )
        is PreviewItem.Quote -> Row(Modifier.padding(vertical = 2.dp * unit)) {
            Box(Modifier.width(1.5.dp * unit).height(body.lineHeight.value.dp * unit).background(Paper.Line))
            Text(inlineText(item.text), style = body.copy(fontStyle = FontStyle.Italic), color = Paper.Muted, modifier = Modifier.padding(start = 5.dp * unit))
        }
        is PreviewItem.TableItem -> PreviewTable(item.table, body, unit, Modifier.padding(vertical = 4.dp * unit))
        PreviewItem.Rule -> Box(Modifier.padding(vertical = 5.dp * unit).fillMaxWidth().height(0.5.dp).background(Paper.Line))
    }
}

/** A table with 0.5 dp rules, its header row in the paper surface and semibold; columns as wide as their content. */
@Composable
private fun PreviewTable(table: Table, style: TextStyle, unit: Float, modifier: Modifier = Modifier) {
    val rows = table.rows.take(12)
    val columns = table.columnCount
    val grid = remember { TableGrid() }
    val padH = 4.dp * unit
    val padV = 2.dp * unit
    Layout(
        content = {
            rows.forEachIndexed { rowIndex, cells ->
                cells.forEachIndexed { column, cell ->
                    Text(
                        inlineText(cell.replace("\\|", "|").replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), " ")),
                        style = if (rowIndex == 0) style.copy(fontWeight = FontWeight.SemiBold) else style,
                        color = Paper.Ink,
                        textAlign = when (table.alignments[column]) {
                            ColumnAlignment.Start -> TextAlign.Start
                            ColumnAlignment.Center -> TextAlign.Center
                            ColumnAlignment.End -> TextAlign.End
                        },
                        modifier = Modifier.padding(horizontal = padH, vertical = padV),
                    )
                }
            }
        },
        modifier = modifier.drawWithContent {
            if (grid.rowEdges.isNotEmpty()) {
                drawRect(Paper.Surface, topLeft = Offset.Zero, size = androidx.compose.ui.geometry.Size(grid.columnEdges.last(), grid.rowEdges[1]))
            }
            drawContent()
            val stroke = 0.5.dp.toPx()
            val right = grid.columnEdges.lastOrNull() ?: 0f
            val bottom = grid.rowEdges.lastOrNull() ?: 0f
            grid.rowEdges.forEach { y -> drawLine(Paper.Line, Offset(0f, y), Offset(right, y), stroke) }
            grid.columnEdges.forEach { x -> drawLine(Paper.Line, Offset(x, 0f), Offset(x, bottom), stroke) }
        },
    ) { measurables, constraints ->
        val cells = measurables.chunked(columns)
        val natural = (0 until columns).map { column -> cells.maxOf { row -> row[column].maxIntrinsicWidth(constraints.maxHeight) } }
        val total = natural.sum().coerceAtLeast(1)
        val widths = if (total <= constraints.maxWidth) natural else natural.map { it * constraints.maxWidth / total }
        val placeables = cells.map { row -> row.mapIndexed { column, cell -> cell.measure(androidx.compose.ui.unit.Constraints.fixedWidth(widths[column])) } }
        val heights = placeables.map { row -> row.maxOf { it.height } }
        grid.columnEdges = widths.runningFold(0) { sum, width -> sum + width }.map(Int::toFloat)
        grid.rowEdges = heights.runningFold(0) { sum, height -> sum + height }.map(Int::toFloat)
        layout(widths.sum(), heights.sum()) {
            var y = 0
            placeables.forEachIndexed { rowIndex, row ->
                var x = 0
                row.forEachIndexed { column, placeable ->
                    placeable.place(x, y)
                    x += widths[column]
                }
                y += heights[rowIndex]
            }
        }
    }
}

/** The rule positions of a [PreviewTable], written while measuring and read while drawing. */
private class TableGrid {
    var columnEdges: List<Float> = emptyList()
    var rowEdges: List<Float> = emptyList()
}

private val linkPattern = Regex("\\[([^\\]]*)]\\([^)]*\\)")
private val formatPattern = Regex("(\\*\\*|__)(.+?)\\1|(?<![*\\w])[*_](?![\\s*_])(.+?)(?<![\\s*_])[*_](?![*\\w])|`([^`]+)`|~~(.+?)~~")

/** Inline Markdown drawn: bold, italic, code and strikethrough styled; links as their label. */
@Composable
private fun inlineText(markdown: String): AnnotatedString {
    val mono = HikiFonts.monospace
    return remember(markdown, mono) { inlineText(markdown, mono) }
}

private fun inlineText(markdown: String, mono: androidx.compose.ui.text.font.FontFamily): AnnotatedString {
    val text = linkPattern.replace(markdown) { it.groupValues[1] }
    return buildAnnotatedString {
        var position = 0
        for (match in formatPattern.findAll(text)) {
            append(text.substring(position, match.range.first))
            val groups = match.groupValues
            when {
                groups[2].isNotEmpty() -> withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(groups[2]) }
                groups[3].isNotEmpty() -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { append(groups[3]) }
                groups[4].isNotEmpty() -> withStyle(SpanStyle(fontFamily = mono)) { append(groups[4]) }
                else -> withStyle(SpanStyle(textDecoration = androidx.compose.ui.text.style.TextDecoration.LineThrough)) { append(groups[5]) }
            }
            position = match.range.last + 1
        }
        append(text.substring(position))
    }
}
