package io.hiki.app.editor

import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import io.hiki.app.editor.find.FindBarState
import io.hiki.core.find.FindUnitKey
import io.hiki.core.markdown.TextRange

/*
 * The find bar's highlights in the editor (docs/ui-find-replace.md §4): every match a `tertiaryContainer` fill, the
 * current one `tertiary` with `onTertiary` text; 4 dp corners, drawn per line box like inline code's background
 * ([inlineCodeBackgroundRects]); a rendered formula is filled whole (§3.1); a zero-length match is a 2 dp bar.
 * The ranges come from the core ([io.hiki.app.editor.find.FindReplaceState.rawRangeOf]): raw offsets in the block's
 * stored text, mapped here to the laid-out text of the active field or the inactive block.
 */

@Immutable
internal class FindHighlightColors(val match: Color, val current: Color, val onCurrent: Color)

@Composable
internal fun findHighlightColors(): FindHighlightColors {
    val colors = MaterialTheme.colorScheme
    return remember(colors) { FindHighlightColors(match = colors.tertiaryContainer, current = colors.tertiary, onCurrent = colors.onTertiary) }
}

/**
 * One [OutputTransformation] for as long as [key] is the same, running the latest [transform]. A text field given another
 * transformation starts its text input session again. On iOS an ended session takes the keyboard from the field 10 ms
 * later unless the next one has started, so an app that lagged lost the caret in the middle of a line; no value that
 * can change while typing may be a key.
 */
@Composable
internal fun rememberStableOutputTransformation(key: Any?, transform: TextFieldBuffer.() -> Unit): OutputTransformation {
    // Read inside the transformation, as state: the field transforms its text again when what [transform] uses changes.
    val latestTransform by rememberUpdatedState(transform)
    return remember(key) { OutputTransformation { latestTransform() } }
}

/**
 * Where the blocks being drawn take their matches from: by default the page's own bar with [FindUnitKey.Block]; inside a
 * top-level embed the host page's bar with [FindUnitKey.Embedded] (the source editor has no bar of its own).
 */
internal class FindHighlightSource(val bar: FindBarState?, val keyOf: (io.hiki.core.model.BlockId) -> FindUnitKey)

internal val LocalFindHighlightSource = staticCompositionLocalOf<FindHighlightSource?> { null }

/** The page editor's bar, for the embeds drawn on its page. */
internal val LocalHostFindBar = staticCompositionLocalOf<FindBarState?> { null }

/** The bar and key block [blockId] of [editor] finds its matches under (see [FindHighlightSource]). */
@Composable
internal fun blockFindKey(editor: PageEditorState, blockId: io.hiki.core.model.BlockId): Pair<FindBarState?, FindUnitKey> {
    val source = LocalFindHighlightSource.current
    return if (source != null) source.bar to source.keyOf(blockId) else editor.findBar to FindUnitKey.Block(blockId)
}

/** A match to draw: its raw range in the block's stored text, and whether it is the current one. */
internal data class BlockFindHighlight(val raw: TextRange, val current: Boolean)

/** The matches in block [key] while the bar is open (none when it is closed or has no matches there). */
internal fun FindBarState?.highlightsIn(key: FindUnitKey): List<BlockFindHighlight> {
    val find = this?.find ?: return emptyList()
    if (!find.isOpen) return emptyList()
    val current = find.current
    val highlights = ArrayList<BlockFindHighlight>()
    for (match in find.matches) {
        if (match.key != key) continue
        val raw = find.rawRangeOf(match) ?: continue
        highlights += BlockFindHighlight(raw, current = match == current)
    }
    return highlights
}

/**
 * The laid-out ranges of [highlights]: [toLayout] maps a raw offset to the layout's text; a match touching a rendered
 * inline formula ([maths]) covers the whole formula. [formulas] picks which: the text's matches (false, drawn behind the
 * text) or the formulas' (true, drawn under the rendered formulas, [FindFormulaUnderlay], which would hide them).
 */
internal fun findLayoutRanges(highlights: List<BlockFindHighlight>, maths: List<PlacedMath>, formulas: Boolean = false, toLayout: (Int) -> Int): List<Pair<TextRange, Boolean>> =
    highlights.mapNotNull { highlight ->
        val raw = highlight.raw
        val formula = maths.firstOrNull { math -> raw.start < math.raw.end && math.raw.start < maxOf(raw.end, raw.start + 1) }
        when {
            (formula != null) != formulas -> null
            formula != null -> TextRange(formula.output, formula.output + MATH_PLACEHOLDER.length) to highlight.current
            else -> TextRange(toLayout(raw.start), toLayout(raw.end)) to highlight.current
        }
    }.distinct()

/**
 * The fills of the matches inside rendered inline formulas: placed before the formulas' overlay (the formulas are drawn
 * under the text, so a fill behind the text would cover them), as large as the text.
 */
@Composable
internal fun FindFormulaUnderlay(layout: () -> TextLayoutResult?, ranges: List<Pair<TextRange, Boolean>>, colors: FindHighlightColors, modifier: androidx.compose.ui.Modifier) {
    if (ranges.isEmpty()) return
    androidx.compose.foundation.layout.Box(modifier.then(androidx.compose.ui.Modifier.drawBehind { layout()?.let { drawFindHighlights(it, ranges, colors) } }))
}

/** Draws [ranges] (laid-out offsets, current flag) behind the text of [layout]. */
internal fun DrawScope.drawFindHighlights(layout: TextLayoutResult, ranges: List<Pair<TextRange, Boolean>>, colors: FindHighlightColors) {
    if (ranges.isEmpty()) return
    val corner = CornerRadius(4.dp.toPx())
    val textLength = layout.layoutInput.text.length
    for ((range, current) in ranges) {
        val color = if (current) colors.current else colors.match
        if (range.end <= range.start) {
            // Zero-length match (`^`, `\b`): a 2 dp bar, line height.
            val offset = range.start.coerceIn(0, textLength)
            val line = layout.getLineForOffset(offset)
            val x = layout.getHorizontalPosition(offset, usePrimaryDirection = true)
            val width = 2.dp.toPx()
            drawRect(color, Offset(x - width / 2, layout.getLineTop(line)), Size(width, layout.getLineBottom(line) - layout.getLineTop(line)))
            continue
        }
        for (rect: Rect in inlineCodeBackgroundRects(layout, listOf(range))) {
            drawRoundRect(color, rect.topLeft, rect.size, corner)
        }
    }
}

/** [text] with the current match's laid-out range in `onTertiary` (the inactive block's text, §4). */
internal fun AnnotatedString.withCurrentMatch(ranges: List<Pair<TextRange, Boolean>>, colors: FindHighlightColors): AnnotatedString {
    val current = ranges.firstOrNull { it.second }?.first ?: return this
    val start = current.start.coerceIn(0, length)
    val end = current.end.coerceIn(start, length)
    if (end <= start) return this
    return AnnotatedString.Builder(this).apply { addStyle(SpanStyle(color = colors.onCurrent), start, end) }.toAnnotatedString()
}
