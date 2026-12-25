package io.hiki.app.editor

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hiki.core.embeds.InlineFormula
import io.hiki.core.embeds.InlineFormulas
import io.hiki.core.lang.formatValue
import io.hiki.core.lang.isEmpty
import io.hiki.core.markdown.DisplayText
import io.hiki.core.markdown.InlineStyle
import io.hiki.core.markdown.TextRange
import io.hiki.core.query.CellState
import io.hiki.core.query.InlineFormulaResult
import io.hiki.core.query.InlineFormulaState
import io.hiki.core.query.LinkedValue

/*
 * Inline formulas as chips (docs/editor.md §13, ui-databases.md "Properties and formulas in page text"): each `{= … }`
 * of a block is shown as an atomic chip with its live value, in the active block too. The chip is text: the formula's
 * raw text is replaced by the chip's label ([OffsetMap]), styled, with the outline, the page icon and the `fx` marker
 * drawn behind it from the text layout.
 */

/** The live values of a page's inline formulas, by code ([chipKey]); filled by the editor while it is shown. */
class InlineFormulaValues {
    private val results = mutableStateMapOf<String, InlineFormulaResult>()

    operator fun get(code: String): InlineFormulaResult? = results[chipKey(code)]

    internal fun put(code: String, result: InlineFormulaResult) {
        results[chipKey(code)] = result
    }

    companion object {
        /** A formula's key and the code its value is asked for: the code as written, without surrounding blanks. */
        fun chipKey(code: String): String = code.trim()
    }
}

/** What a part of a chip is (its style). */
internal enum class ChipPart { Lead, Title, Separator, Property, Label, Fx, Gap, Value, Problem, Trail }

internal data class ChipSegment(val part: ChipPart, val text: String)

/** What kind of chip: a `/link-property` embed (stored or computed value), another formula, or a broken link. */
internal enum class ChipKind { Linked, LinkedComputed, Formula, Broken }

/** A chip's label as text segments ([text] replaces the formula's raw text). */
@Immutable
internal data class ChipContent(val kind: ChipKind, val segments: List<ChipSegment>) {
    val text: String = segments.joinToString("") { it.text }

    /** The range of the first segment of [part] in [text], or null. */
    fun rangeOf(part: ChipPart): IntRange? {
        var offset = 0
        for (segment in segments) {
            if (segment.part == part) return offset until offset + segment.text.length
            offset += segment.text.length
        }
        return null
    }

    /** The chip's visible words (for tests and accessibility), spaces normal. */
    val label: String get() = segments.filter { it.part != ChipPart.Lead && it.part != ChipPart.Trail && it.part != ChipPart.Gap }.joinToString(" ") { it.text.replace(NBSP, " ").trim() }

    companion object {
        /**
         * The chip of a formula with [code] and its [result] (null: not evaluated yet, or no engine): a linked property
         * shows its page and property (or its label), `fx` when computed, and the value; a broken link its stored
         * label; any other formula `fx` and its value, "Formula error" when it has none.
         */
        fun of(code: String, result: InlineFormulaResult?): ChipContent {
            val linked = result?.linked
            val shape = InlineFormulas.linkedPropertyOf(code)
            if (linked != null) return linkedChip(linked, result)
            if (shape != null) {
                // A linked property not evaluated yet: its label, or an ellipsis.
                return ChipContent(
                    ChipKind.Linked,
                    listOf(lead(), ChipSegment(ChipPart.Label, chipText(shape.label?.trim()?.ifEmpty { null } ?: "…")), gap(), ChipSegment(ChipPart.Value, "…"), trail()),
                )
            }
            val value = when (val state = result?.state) {
                null -> ChipSegment(ChipPart.Value, "…")
                is InlineFormulaState.Value -> ChipSegment(ChipPart.Value, chipText(state.display.ifEmpty { EMPTY_VALUE }))
                is InlineFormulaState.Error, is InlineFormulaState.Failed -> ChipSegment(ChipPart.Problem, chipText("Formula error"))
            }
            return ChipContent(ChipKind.Formula, listOf(ChipSegment(ChipPart.Lead, NBSP), fx(), gap(), value, trail()))
        }

        private fun linkedChip(linked: LinkedValue, result: InlineFormulaResult): ChipContent {
            val label = linked.label?.trim()?.trimEnd(':')?.trim()?.ifEmpty { null }
            if (linked.broken) {
                val name = label ?: if (linked.pageTitle == null) "Deleted page" else "Deleted property"
                return ChipContent(ChipKind.Broken, listOf(lead(), ChipSegment(ChipPart.Problem, chipText(name)), trail()))
            }
            val computed = linked.state is CellState.Computed
            val segments = ArrayList<ChipSegment>()
            segments += lead()
            if (label != null) {
                segments += ChipSegment(ChipPart.Label, chipText(label))
            } else {
                segments += ChipSegment(ChipPart.Title, chipText(linked.pageTitle?.ifEmpty { null } ?: "Untitled"))
                segments += ChipSegment(ChipPart.Separator, "$NBSP·$NBSP")
                segments += ChipSegment(ChipPart.Property, chipText(linked.propertyName ?: "–"))
            }
            if (computed) {
                segments += gap()
                segments += fx()
            }
            segments += gap()
            segments += ChipSegment(ChipPart.Value, chipText(linkedValueText(linked, result)))
            segments += trail()
            return ChipContent(if (computed) ChipKind.LinkedComputed else ChipKind.Linked, segments)
        }

        /** The value alone: the formula's display without its label part, else the cell state's. */
        fun linkedValueText(linked: LinkedValue, result: InlineFormulaResult): String {
            val display = (result.state as? InlineFormulaState.Value)?.display
            val label = linked.label
            if (display != null && (label == null || display.startsWith(label))) {
                return display.removePrefix(label.orEmpty()).ifBlank { EMPTY_VALUE }
            }
            return when (val state = linked.state) {
                is CellState.Present -> formatValue(state.value)
                is CellState.Computed -> if (state.value.isEmpty) EMPTY_VALUE else formatValue(state.value)
                is CellState.Error -> "Formula error"
                CellState.Empty, CellState.Missing, is CellState.Invalid -> EMPTY_VALUE
            }
        }

        private fun lead() = ChipSegment(ChipPart.Lead, NBSP)
        private fun trail() = ChipSegment(ChipPart.Trail, NBSP)
        private fun gap() = ChipSegment(ChipPart.Gap, NBSP)
        private fun fx() = ChipSegment(ChipPart.Fx, "fx")

        /** One line, never broken inside: spaces become no-break spaces. */
        private fun chipText(text: String): String = text.replace('\n', ' ').replace(' ', NBSP[0])
    }
}

/** "–" for an empty value (ui-databases.md). */
private const val EMPTY_VALUE = "–"
internal const val NBSP = " "

/** An @mention placed in shown text: the person, its "@Name" and its range there (docs/comments.md §6). */
internal class PlacedMention(val userId: String, val text: String, val output: IntRange)

/**
 * The person whose mentions get the 12 % `primary` tint (yourself, docs/comments.md §6); null: none. Provided by the
 * page with comments.
 */
internal val LocalMentionSelf = androidx.compose.runtime.compositionLocalOf<String?> { null }

/** Calls [addStyle] for each mention: `primary`, medium weight, no underline; [self]'s own with a 12 % tint. */
internal fun ChippedText.styleMentions(primary: Color, self: String?, addStyle: (SpanStyle, Int, Int) -> Unit) {
    for (mention in mentions) {
        val own = self != null && mention.userId == self
        addStyle(
            SpanStyle(
                color = primary,
                fontWeight = FontWeight.Medium,
                textDecoration = androidx.compose.ui.text.style.TextDecoration.None,
                background = if (own) primary.copy(alpha = 0.12f) else Color.Unspecified,
            ),
            mention.output.first,
            mention.output.last + 1,
        )
    }
}

/** A chip placed in shown text: [output] is its range there; [formula] in the block's raw text. */
internal class PlacedChip(val formula: InlineFormula, val content: ChipContent, val output: IntRange)

/**
 * A block's text with its chips and rendered inline math: the map between the source (raw or display) and the shown
 * text, the chips and the formulas ([PlacedMath], InlineMath.kt).
 */
internal class ChippedText(
    val map: OffsetMap,
    val chips: List<PlacedChip>,
    val maths: List<PlacedMath> = emptyList(),
    /** Links shown as their icon and text (EditorLinks, LinkRendering.kt). */
    val links: List<PlacedLink> = emptyList(),
    /** @mentions shown as atomic "@Name" chips (docs/comments.md §6). */
    val mentions: List<PlacedMention> = emptyList(),
    /** Date and reminder chips (docs/scheduler.md §2, DateChips.kt). */
    val dates: List<PlacedDate> = emptyList(),
    /** File chips (docs/ui-files.md, FileChips.kt). */
    val files: List<PlacedFile> = emptyList(),
) {
    /** The shown text of [replacement] (one of the map's): a chip's label, a formula's placeholder, a link, or nothing. */
    fun textFor(replacement: OffsetMap.Replacement): String {
        if (replacement.length == 0) return ""
        val outputStart = map.toOutput(replacement.start)
        chips.firstOrNull { it.output.first == outputStart }?.let { return it.content.text }
        links.firstOrNull { it.output.first == outputStart }?.let { return it.text }
        mentions.firstOrNull { it.output.first == outputStart }?.let { return it.text }
        dates.firstOrNull { it.output.first == outputStart }?.let { return it.text }
        files.firstOrNull { it.output.first == outputStart }?.let { return it.text }
        return if (maths.any { it.output == outputStart }) MATH_PLACEHOLDER else ""
    }

    companion object {
        val None = ChippedText(OffsetMap.identity(0), emptyList())

        /**
         * The active field's text [raw]: the first [hiddenPrefix] characters are hidden (list indentation, a code block's
         * opening fence line) and so is everything from [hiddenSuffixStart] on (a code block's closing fence), each
         * formula becomes its chip, each inline math span its rendered formula unless the selection [selectionStart]–
         * [selectionEnd] opens it ([InlineMath.isOpen]) or [mathSize] cannot render it (invalid LaTeX).
         */
        fun forField(
            raw: String,
            hiddenPrefix: Int,
            values: InlineFormulaValues?,
            selectionStart: Int = -1,
            selectionEnd: Int = -1,
            hiddenSuffixStart: Int = raw.length,
            linkTitle: ((io.hiki.core.model.PageId) -> String?)? = null,
            /** How a date chip looks to this viewer (docs/scheduler.md §2.6); null: dates stay their Markdown. */
            dateView: ((io.hiki.core.reminders.DateLink) -> io.hiki.app.reminders.DateChipView)? = null,
            /** How a file chip looks (docs/ui-files.md); null: files stay their Markdown. */
            fileView: ((io.hiki.core.markdown.FileLinkInfo) -> io.hiki.app.files.FileChipView)? = null,
            mathSize: ((String) -> MathSize?)? = null,
        ): ChippedText {
            val formulas = if (raw.contains("{=")) InlineFormulas.of(raw) else emptyList()
            // Read with the caret, as the field styles it: `$x |$` is math while the caret is there (and shows its source).
            val mathSpans = if (mathSize == null) emptyList() else InlineMath.spansOf(raw, selectionStart.takeIf { it >= 0 && it == selectionEnd })
                .filterNot { selectionStart >= 0 && InlineMath.isOpen(it, selectionStart, selectionEnd) }
                .mapNotNull { span -> val source = raw.substring(span.start + 1, span.end - 1); mathSize(source)?.let { Triple(span, source, it) } }
            val links = if (linkTitle == null) emptyList() else EditorLinks.of(raw).filter { it.raw.start >= hiddenPrefix && it.raw.end <= hiddenSuffixStart }
                .map { link -> LinkAt(link, EditorLinks.shownText(link, linkTitle), EditorLinks.isBroken(link, linkTitle), link.raw.start, link.raw.end) }
            val mentions = mentionsIn(raw).filter { it.raw.start >= hiddenPrefix && it.raw.end <= hiddenSuffixStart }
                .map { span -> MentionAt(raw.substring(span.raw.start, span.raw.end), span.raw.start, span.raw.end) }
            val hidesSuffix = hiddenSuffixStart in hiddenPrefix until raw.length
            val dates = if (dateView == null) emptyList() else io.hiki.core.reminders.DateLinks.spansIn(raw)
                .filter { (span) -> span.raw.start >= hiddenPrefix && span.raw.end <= hiddenSuffixStart }
                .map { (span, link) -> DateAt(link, dateView(link), span.raw.start, span.raw.end) }
            val files = if (fileView == null) emptyList() else io.hiki.core.markdown.FileLinkSyntax.linksIn(raw)
                .filter { it.raw.start >= hiddenPrefix && it.raw.end <= hiddenSuffixStart }
                .map { link -> FileAt(link, fileView(link), link.raw.start, link.raw.end) }
            if (formulas.isEmpty() && mathSpans.isEmpty() && links.isEmpty() && mentions.isEmpty() && dates.isEmpty() && files.isEmpty() && hiddenPrefix == 0 && !hidesSuffix) return ChippedText(OffsetMap.identity(raw.length), emptyList())
            val contents = formulas.map { ChipContent.of(it.source, values?.get(it.source)) }
            val replacements = buildList {
                if (hiddenPrefix > 0) add(OffsetMap.Replacement(0, hiddenPrefix, 0))
                formulas.forEachIndexed { index, formula -> add(OffsetMap.Replacement(formula.raw.start, formula.raw.end, contents[index].text.length)) }
                mathSpans.forEach { (span) -> add(OffsetMap.Replacement(span.start, span.end, MATH_PLACEHOLDER.length)) }
                links.forEach { link -> add(OffsetMap.Replacement(link.sourceStart, link.sourceEnd, link.text.length)) }
                mentions.forEach { mention -> add(OffsetMap.Replacement(mention.sourceStart, mention.sourceEnd, mention.text.length)) }
                dates.forEach { date -> add(OffsetMap.Replacement(date.sourceStart, date.sourceEnd, date.text.length)) }
                files.forEach { file -> add(OffsetMap.Replacement(file.sourceStart, file.sourceEnd, file.text.length)) }
                if (hidesSuffix) add(OffsetMap.Replacement(hiddenSuffixStart, raw.length, 0))
            }.sortedBy { it.start }
            return place(
                OffsetMap(raw.length, replacements), formulas, contents, sourceStarts = formulas.map { it.raw.start },
                mathSpans.map { (span, source, size) -> MathAt(span, source, size, span.start) },
                links,
                mentions,
                dates,
                files,
            )
        }

        /** The @mention spans of [raw] (InlineParser's [InlineStyle.Mention]); none without a `hiki:user/` target. */
        private fun mentionsIn(raw: String): List<io.hiki.core.markdown.InlineSpan> =
            if (!raw.contains("hiki:user/")) emptyList() else io.hiki.core.markdown.InlineParser.parse(raw).spans.filter { it.style == InlineStyle.Mention && it.mentionTarget != null }

        /** A mention to place ([markdown] is its whole `[@Name](hiki:user/…)`): "@" and its stored label, its range. */
        private class MentionAt(markdown: String, val sourceStart: Int, val sourceEnd: Int) {
            private val close = markdown.lastIndexOf("](hiki:user/")
            val userId: String = if (close < 0) "" else markdown.substring(close + "](hiki:user/".length).removeSuffix(")")
            val text: String = "@" + (if (close < 1) markdown else markdown.substring(1, close)).replace("\\", "").removePrefix("@").replace('\n', ' ')
        }

        /** A date chip to place: its link, how it looks, its range in the source of the map. */
        private class DateAt(val link: io.hiki.core.reminders.DateLink, val view: io.hiki.app.reminders.DateChipView, val sourceStart: Int, val sourceEnd: Int) {
            val text: String = PlacedDate.textOf(view)
        }

        /** A file chip to place: its file and stored name, how it looks, its range in the source of the map. */
        private class FileAt(val link: io.hiki.core.markdown.FileLinkInfo, val view: io.hiki.app.files.FileChipView, val sourceStart: Int, val sourceEnd: Int) {
            val text: String = PlacedFile.textOf(view)
        }

        /** A link to place: the link (raw), what it shows, and its range in the source of the map. */
        private class LinkAt(val link: EditorLink, val shown: String, val broken: Boolean, val sourceStart: Int, val sourceEnd: Int) {
            val text: String = PlacedLink.textOf(shown)
        }

        /**
         * An inactive block: its [display] text (of raw [raw]), each formula's display range becomes its chip, each
         * inline math span its rendered formula ([mathSize]: null when it cannot render, the raw `$…$` stays).
         */
        fun forDisplay(
            raw: String,
            display: DisplayText,
            values: InlineFormulaValues?,
            linkTitle: ((io.hiki.core.model.PageId) -> String?)? = null,
            dateView: ((io.hiki.core.reminders.DateLink) -> io.hiki.app.reminders.DateChipView)? = null,
            /** How a file chip looks (docs/ui-files.md); null: files stay their Markdown. */
            fileView: ((io.hiki.core.markdown.FileLinkInfo) -> io.hiki.app.files.FileChipView)? = null,
            mathSize: ((String) -> MathSize?)? = null,
        ): ChippedText {
            val ranges = display.spans.filter { it.style == InlineStyle.Formula }.map { it.range }
            val mathRanges = if (mathSize == null) emptyList() else display.spans.filter { it.style == InlineStyle.Math }.map { it.range }
            val links = if (linkTitle == null) emptyList() else displayLinks(raw, display, linkTitle)
            // A mention keeps its Markdown in the display text (DisplayProjection); it shows as its "@Name" chip.
            val mentions = display.spans.filter { it.style == InlineStyle.Mention }.map { span ->
                MentionAt(display.text.substring(span.range.start, span.range.end), span.range.start, span.range.end)
            }
            // A date chip keeps its Markdown in the display text too (atomic); it shows as its chip.
            val dates = if (dateView == null) emptyList() else display.spans.filter { it.style == InlineStyle.Date }.mapNotNull { span ->
                val markdown = display.text.substring(span.range.start, span.range.end)
                val link = io.hiki.core.reminders.DateLinks.spansIn(markdown).singleOrNull()?.second ?: return@mapNotNull null
                DateAt(link, dateView(link), span.range.start, span.range.end)
            }
            // A file chip too.
            val files = if (fileView == null) emptyList() else io.hiki.core.markdown.FileLinkSyntax.linksIn(raw).let { rawLinks ->
                // Paired by order: the display text is the raw text with only markers left out.
                val spans = display.spans.filter { it.style == InlineStyle.File }
                if (spans.size != rawLinks.size) emptyList() else rawLinks.zip(spans) { link, span -> FileAt(link, fileView(link), span.range.start, span.range.end) }
            }
            if (ranges.isEmpty() && mathRanges.isEmpty() && links.isEmpty() && mentions.isEmpty() && dates.isEmpty() && files.isEmpty()) return ChippedText(OffsetMap.identity(display.text.length), emptyList())
            val formulas = if (ranges.isEmpty()) emptyList() else InlineFormulas.of(raw)
            val chipRanges = if (formulas.size == ranges.size) ranges else emptyList()
            val chipFormulas = if (formulas.size == ranges.size) formulas else emptyList()
            val rawMaths = if (mathRanges.isEmpty()) emptyList() else InlineMath.spansOf(raw)
            val maths = if (rawMaths.size != mathRanges.size) emptyList() else mathRanges.mapIndexedNotNull { index, range ->
                val source = display.text.substring(range.start + 1, range.end - 1)
                mathSize?.invoke(source)?.let { size -> MathAt(rawMaths[index], source, size, range.start) }
            }
            val contents = chipFormulas.map { ChipContent.of(it.source, values?.get(it.source)) }
            val replacements = (
                chipRanges.mapIndexed { index, range -> OffsetMap.Replacement(range.start, range.end, contents[index].text.length) } +
                    maths.map { math -> OffsetMap.Replacement(math.sourceStart, math.sourceStart + math.raw.length, MATH_PLACEHOLDER.length) } +
                    links.map { link -> OffsetMap.Replacement(link.sourceStart, link.sourceEnd, link.text.length) } +
                    mentions.map { mention -> OffsetMap.Replacement(mention.sourceStart, mention.sourceEnd, mention.text.length) } +
                    dates.map { date -> OffsetMap.Replacement(date.sourceStart, date.sourceEnd, date.text.length) } +
                    files.map { file -> OffsetMap.Replacement(file.sourceStart, file.sourceEnd, file.text.length) }
                ).sortedBy { it.start }
            return place(OffsetMap(display.text.length, replacements), chipFormulas, contents, sourceStarts = chipRanges.map { it.start }, maths, links, mentions, dates, files)
        }

        /**
         * The links of an inactive block in its display text: page links are display spans (already their shown text),
         * web links and bare URLs are found in the display text; each is paired with its raw link by order (none when
         * the two don't agree, then the block shows its links as plain styled text).
         */
        private fun displayLinks(raw: String, display: DisplayText, linkTitle: (io.hiki.core.model.PageId) -> String?): List<LinkAt> {
            val rawLinks = EditorLinks.of(raw)
            if (rawLinks.isEmpty()) return emptyList()
            val opaque = display.spans.filter { it.style == InlineStyle.Code || it.style == InlineStyle.Formula || it.style == InlineStyle.Math || it.style == InlineStyle.PageLink }
            val pageSpans = display.spans.filter { it.style == InlineStyle.PageLink }
            val webAndBare = EditorLinks.webLinksAndBareUrls(display.text, opaque.map { it.range })
            val shown = (pageSpans.map { span -> span.range to EditorLinkKind.Page } + webAndBare.map { link -> link.raw to link.kind }).sortedBy { it.first.start }
            if (shown.size != rawLinks.size || shown.indices.any { shown[it].second != rawLinks[it].kind }) return emptyList()
            return rawLinks.mapIndexed { index, link ->
                val range = shown[index].first
                val text = if (link.kind == EditorLinkKind.Page) display.text.substring(range.start, range.end) else EditorLinks.shownText(link, linkTitle)
                LinkAt(link, text, EditorLinks.isBroken(link, linkTitle), range.start, range.end)
            }
        }

        /** A formula to place: its raw span, LaTeX and size, and where it starts in the source of the map. */
        private class MathAt(val raw: TextRange, val source: String, val size: MathSize, val sourceStart: Int)

        private fun place(
            map: OffsetMap,
            formulas: List<InlineFormula>,
            contents: List<ChipContent>,
            sourceStarts: List<Int>,
            maths: List<MathAt>,
            links: List<LinkAt> = emptyList(),
            mentions: List<MentionAt> = emptyList(),
            dates: List<DateAt> = emptyList(),
            files: List<FileAt> = emptyList(),
        ): ChippedText {
            val chips = formulas.mapIndexed { index, formula ->
                val start = map.toOutput(sourceStarts[index])
                PlacedChip(formula, contents[index], start until start + contents[index].text.length)
            }
            val placedLinks = links.map { link ->
                val start = map.toOutput(link.sourceStart)
                PlacedLink(link.link, link.shown, link.broken, start until start + link.text.length)
            }
            val placedMentions = mentions.map { mention ->
                val start = map.toOutput(mention.sourceStart)
                PlacedMention(mention.userId, mention.text, start until start + mention.text.length)
            }
            val placedDates = dates.map { date ->
                val start = map.toOutput(date.sourceStart)
                PlacedDate(date.link, date.view, start until start + date.text.length, date.sourceStart, date.sourceEnd)
            }
            val placedFiles = files.map { file ->
                val start = map.toOutput(file.sourceStart)
                PlacedFile(file.link, file.view, start until start + file.text.length)
            }
            return ChippedText(map, chips, maths.map { math -> PlacedMath(math.raw, math.source, math.size, map.toOutput(math.sourceStart)) }, placedLinks, placedMentions, placedDates, placedFiles)
        }
    }

    /** The chip whose drawn box holds [position] (text-local), or null. */
    fun chipAt(layout: TextLayoutResult, position: Offset, density: Float): PlacedChip? = chips.firstOrNull { chip ->
        chipBoxes(layout, chip, density).any { it.inflate(2f * density).contains(position) }
    }
}

/** The colours of chips (from the theme, MarkdownStyles). */
@Immutable
internal class ChipColors(
    val outline: Color,
    val text: Color,
    val muted: Color,
    val separator: Color,
    val primary: Color,
    val error: Color,
    val monospace: FontFamily,
)

/** The style of each chip part (Body Medium, 14 sp; the value semibold; `fx` monospace 10 sp bold). */
internal fun ChipColors.styleOf(part: ChipPart): SpanStyle {
    val base = SpanStyle(fontSize = 14.sp, color = text, fontWeight = FontWeight.Normal, fontStyle = androidx.compose.ui.text.font.FontStyle.Normal, textDecoration = androidx.compose.ui.text.style.TextDecoration.None, background = Color.Transparent)
    return when (part) {
        // The page icon's room: 6 dp padding, the 18 dp icon, a 4 dp gap (a no-break space widened by letter spacing).
        ChipPart.Lead -> base.merge(SpanStyle(letterSpacing = 24.sp))
        ChipPart.Trail -> base.merge(SpanStyle(letterSpacing = 6.sp))
        ChipPart.Gap -> base.merge(SpanStyle(letterSpacing = 3.sp))
        ChipPart.Title, ChipPart.Label -> base.merge(SpanStyle(fontWeight = FontWeight.Medium))
        ChipPart.Separator -> base.merge(SpanStyle(color = separator))
        ChipPart.Property -> base.merge(SpanStyle(color = muted))
        ChipPart.Fx -> base.merge(SpanStyle(fontFamily = monospace, fontSize = 10.sp, fontWeight = FontWeight.Bold, color = primary, letterSpacing = 0.sp, baselineShift = FX_BASELINE_SHIFT))
        ChipPart.Value -> base.merge(SpanStyle(fontWeight = FontWeight.SemiBold))
        ChipPart.Problem -> base.merge(SpanStyle(color = error))
    }
}

/** Calls [addStyle] for each part of each chip in shown coordinates. */
internal fun ChippedText.styleChips(colors: ChipColors, addStyle: (SpanStyle, Int, Int) -> Unit) {
    for (chip in chips) {
        var offset = chip.output.first
        for (segment in chip.content.segments) {
            if (segment.text.isNotEmpty()) addStyle(colors.styleOf(segment.part), offset, offset + segment.text.length)
            offset += segment.text.length
        }
        // A plain formula's chip starts with a narrow padding, not the icon's room.
        if (chip.content.kind == ChipKind.Formula) addStyle(SpanStyle(letterSpacing = 4.sp), chip.output.first, chip.output.first + 1)
    }
}

/** Chip height and corners (ui-databases.md "Property chips": 28 dp, 8 dp corners, 1 dp outline). */
private const val CHIP_HEIGHT_DP = 28f
private const val CHIP_CORNER_DP = 8f
private const val FX_HEIGHT_DP = 16f

/**
 * Baseline-aligned 10 sp `fx` ink (0 to 0.73 em of JetBrains Mono Bold, centre 3.65 sp) sits 1.5 sp below the pill's centre,
 * which is the line's centre (5.1 sp above the baseline in the 14 sp line); raised by 0.15 em the ink is centred in the pill
 * and level with the chip's other text.
 */
private val FX_BASELINE_SHIFT = androidx.compose.ui.text.style.BaselineShift(0.25f)

/** The boxes a chip covers (one per line it is on), in text-local coordinates. */
internal fun chipBoxes(layout: TextLayoutResult, chip: PlacedChip, density: Float): List<Rect> {
    val length = layout.layoutInput.text.length
    if (chip.output.isEmpty() || chip.output.last >= length) return emptyList()
    val firstLine = layout.getLineForOffset(chip.output.first)
    val lastLine = layout.getLineForOffset(chip.output.last)
    return (firstLine..lastLine).map { line ->
        val left = if (line == firstLine) layout.getBoundingBox(chip.output.first).left else layout.getLineLeft(line)
        val right = if (line == lastLine) layout.getBoundingBox(chip.output.last).right else layout.getLineRight(line)
        val center = (layout.getLineTop(line) + layout.getLineBottom(line)) / 2
        val half = CHIP_HEIGHT_DP * density / 2
        Rect(left, center - half, right, center + half)
    }
}

/**
 * Draws the chips' outlines, icons ([pageIcon], [brokenIcon]) and `fx` markers behind the text of [layout]; [hovered]
 * gets the 8 % state layer.
 */
internal fun DrawScope.drawChips(
    layout: TextLayoutResult,
    chipped: ChippedText,
    colors: ChipColors,
    pageIcon: Painter,
    brokenIcon: Painter,
    hovered: PlacedChip? = null,
) {
    if (layout.layoutInput.text.length != chipped.map.outputLength) return
    val corner = CornerRadius(CHIP_CORNER_DP.dp.toPx())
    val stroke = Stroke(1.dp.toPx())
    for (chip in chipped.chips) {
        val broken = chip.content.kind == ChipKind.Broken
        val boxes = chipBoxes(layout, chip, density)
        for (box in boxes) {
            if (chip === hovered) drawRoundRect(colors.text.copy(alpha = 0.08f), box.topLeft, box.size, corner)
            drawRoundRect(if (broken) colors.error else colors.outline, box.topLeft + Offset(stroke.width / 2, stroke.width / 2), Size(box.width - stroke.width, box.height - stroke.width), corner, style = stroke)
        }
        val firstBox = boxes.firstOrNull() ?: continue
        if (chip.content.kind != ChipKind.Formula) {
            val iconSize = 18.dp.toPx()
            val painter = if (broken) brokenIcon else pageIcon
            translate(firstBox.left + 6.dp.toPx(), firstBox.center.y - iconSize / 2) {
                with(painter) { draw(Size(iconSize, iconSize), colorFilter = ColorFilter.tint(if (broken) colors.error else colors.primary)) }
            }
        }
        val fx = chip.content.rangeOf(ChipPart.Fx) ?: continue
        val start = chip.output.first + fx.first
        val end = chip.output.first + fx.last
        if (end >= layout.layoutInput.text.length) continue
        val left = layout.getBoundingBox(start).left - 4.dp.toPx()
        val right = layout.getBoundingBox(end).right + 4.dp.toPx()
        val line = layout.getLineForOffset(start)
        val center = (layout.getLineTop(line) + layout.getLineBottom(line)) / 2
        val height = FX_HEIGHT_DP.dp.toPx()
        drawRoundRect(colors.primary.copy(alpha = 0.14f), Offset(left, center - height / 2), Size(right - left, height), CornerRadius(4.dp.toPx()))
    }
}
