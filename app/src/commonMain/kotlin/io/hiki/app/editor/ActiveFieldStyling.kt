package io.hiki.app.editor

import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import io.hiki.app.reminders.DateChipView
import io.hiki.core.markdown.InlineParser
import io.hiki.core.markdown.ParsedBlock
import io.hiki.core.markdown.TextRange as MarkdownRange
import io.hiki.core.model.PageId
import io.hiki.core.reminders.DateLink

/**
 * What a field being edited shows of its raw Markdown (docs/editor.md §1, ui-math.md "Inline math"): markers dimmed,
 * the text they mark formatted, `{= }` formulas as chips, links and mentions and dates as theirs, inline math rendered
 * (a placeholder the caller's [InlineMathOverlay] draws over) unless the selection is in it, then its LaTeX
 * highlighted. The body of an `OutputTransformation`: the active text block and the table cell being edited
 * (ui-tables.md "Markdown in cells") both show their text through it.
 *
 * [selection] is the field's current selection (raw offsets). [shownRange] is the part of the raw text that shows:
 * the rest is hidden (a list item's indentation, a code block's fences); the whole text by default. [textStyle] is the
 * style the text shows in (inline math is sized against it).
 */
internal fun TextFieldBuffer.showActiveMarkdown(
    styles: MarkdownStyles,
    selection: TextRange,
    inlineMath: InlineMathMetrics,
    formulaValues: InlineFormulaValues?,
    linkTitle: (PageId) -> String?,
    dateView: ((DateLink) -> DateChipView)?,
    dateColors: DateChipColors,
    fileLooks: FileChipLooks,
    mentionSelf: String?,
    shownRange: (raw: String, parsed: ParsedBlock) -> MarkdownRange = { raw, _ -> MarkdownRange(0, raw.length) },
    textStyle: (ParsedBlock) -> TextStyle,
    /** The find bar's current match in this block (raw) and its text colour (`onTertiary`, docs/ui-find-replace.md §4). */
    currentMatch: Pair<MarkdownRange, androidx.compose.ui.graphics.Color>? = null,
) {
    val raw = asCharSequence().toString()
    // With the caret: a run being typed stays formatted while the caret is at its edge (docs/editor.md §1).
    val parsed = InlineParser.parse(raw, caret = selection.start.takeIf { selection.collapsed })
    val shownPart = shownRange(raw, parsed)
    val style = textStyle(parsed)
    val shown = ChippedText.forField(
        raw,
        hiddenPrefix = shownPart.start,
        values = formulaValues,
        selectionStart = selection.start,
        selectionEnd = selection.end,
        hiddenSuffixStart = shownPart.end,
        linkTitle = linkTitle,
        dateView = dateView,
        fileView = fileLooks::viewOf,
    ) { source -> inlineMath.sizeOf(source, style) }
    // From the last replacement back, so the earlier ones' offsets stay valid.
    for (replacement in shown.map.replacements.asReversed()) replace(replacement.start, replacement.end, shown.textFor(replacement))
    styles.styleRawText(
        parsed,
        shown.map::toOutput,
        codeBackgroundDrawn = true,
        isRendered = { span -> shown.maths.any { it.raw == span.raw } },
        isInvalid = { span ->
            !InlineMath.isOpen(span.raw, selection.start, selection.end) && MathCheck.errorOf(raw.substring(span.content.start, span.content.end)) != null
        },
    ) { spanStyle, start, end -> addStyle(spanStyle, start, end) }
    shown.styleChips(styles.chipColors) { spanStyle, start, end -> addStyle(spanStyle, start, end) }
    shown.styleLinks(styles.linkColors) { spanStyle, start, end -> addStyle(spanStyle, start, end) }
    shown.styleMentions(styles.linkColors.link, mentionSelf) { spanStyle, start, end -> addStyle(spanStyle, start, end) }
    shown.styleDates(dateColors) { spanStyle, start, end -> addStyle(spanStyle, start, end) }
    shown.styleFiles(fileLooks.colors) { spanStyle, start, end -> addStyle(spanStyle, start, end) }
    for (math in shown.maths) addStyle(inlineMath.placeholderStyle(math, style), math.output, math.output + MATH_PLACEHOLDER.length)
    if (currentMatch != null) {
        val (range, color) = currentMatch
        val start = shown.map.toOutput(range.start).coerceIn(0, length)
        val end = shown.map.toOutput(range.end).coerceIn(start, length)
        if (end > start) addStyle(androidx.compose.ui.text.SpanStyle(color = color), start, end)
    }
}

/** Inline code's ranges in [chipped]'s shown text, markers included: its rounded background is drawn behind the field. */
internal fun inlineCodeRanges(text: String, chipped: ChippedText): List<MarkdownRange> {
    if (!text.contains('`')) return emptyList()
    return InlineParser.parse(text).spans.filter { it.style == io.hiki.core.markdown.InlineStyle.Code }.map { span ->
        MarkdownRange(chipped.map.toOutput(span.raw.start), chipped.map.toOutput(span.raw.end))
    }
}
