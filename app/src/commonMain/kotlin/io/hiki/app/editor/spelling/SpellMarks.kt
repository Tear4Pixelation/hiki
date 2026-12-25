package io.hiki.app.editor.spelling

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import io.hiki.app.editor.PageEditorState
import io.hiki.app.editor.PlacedMath
import io.hiki.app.spelling.PageSpellIssue
import io.hiki.app.spelling.SpellIssueKind
import io.hiki.core.find.FindUnitKey
import io.hiki.core.markdown.TextRange

/*
 * The wavy lines under the mistakes (docs/ui-spelling.md "In the page"). They are drawn behind the text and read only
 * while drawing: they change no layout, and a new one recomposes nothing.
 */

@Immutable
internal class SpellMarkColors(val spelling: Color, val grammar: Color) {
    fun of(kind: SpellIssueKind): Color = if (kind == SpellIssueKind.Spelling) spelling else grammar
}

@Composable
internal fun spellMarkColors(): SpellMarkColors {
    val colors = MaterialTheme.colorScheme
    return remember(colors) { SpellMarkColors(spelling = colors.error, grammar = colors.primary) }
}

/** The marks of one text, for its draw modifier. */
internal class SpellMarks(
    private val spelling: PageSpelling,
    private val key: FindUnitKey,
    private val shown: State<List<PageSpellIssue>>,
    private val colors: SpellMarkColors,
) {
    /**
     * Draws the marks in [layout]; [toLayout] maps a raw offset to its text. [lineStart] and [lineEnd]: only the
     * mistakes in this part of the raw text, a cell's line, whose [toLayout] counts from the line's start.
     */
    fun draw(scope: DrawScope, layout: TextLayoutResult, maths: List<PlacedMath>, lineStart: Int = 0, lineEnd: Int = Int.MAX_VALUE, toLayout: (Int) -> Int) {
        // Read for the redraw. The session itself is up to date before a frame's texts are drawn, this a moment later.
        shown.value
        val issues = spelling.session.issues(key).value
        for (issue in issues) {
            if (issue.start >= lineEnd || issue.end <= lineStart) continue
            val start = maxOf(issue.start, lineStart) - lineStart
            val end = minOf(issue.end, lineEnd) - lineStart
            // Rendered formulas aren't text: nothing can be underlined there.
            if (maths.any { start < it.raw.end && it.raw.start < end }) continue
            scope.drawSpellMark(layout, TextRange(toLayout(start), toLayout(end)), colors.of(issue.kind), spelling.isPicked(key, issue))
        }
    }
}

/** The marks of the text [key] of [editor]; null where nothing is checked. */
@Composable
internal fun rememberSpellMarks(editor: PageEditorState, key: FindUnitKey): SpellMarks? {
    val spelling = editor.spelling ?: return null
    val shown = remember(spelling, key) { spelling.session.issues(key) }.collectAsState()
    val colors = spellMarkColors()
    return remember(spelling, key, shown, colors) { SpellMarks(spelling, key, shown, colors) }
}

private fun DrawScope.drawSpellMark(layout: TextLayoutResult, range: TextRange, color: Color, isPicked: Boolean) {
    for (word in wordRects(layout, range)) {
        if (isPicked) {
            val outset = 2.dp.toPx()
            drawRoundRect(color.copy(alpha = PICKED_ALPHA), Offset(word.left - outset, word.top), Size(word.width + 2 * outset, word.height), CornerRadius(4.dp.toPx()))
        }
        drawWave(color, word.left, word.right, word.bottom - 1.dp.toPx())
    }
}

/** A wavy line from [left] to [right] in the 4 dp below [top]. */
internal fun DrawScope.drawWave(color: Color, left: Float, right: Float, top: Float) {
    if (right <= left) return
    val unit = 1.dp.toPx()
    val path = Path()
    var x = left
    path.moveTo(x, top + 2 * unit)
    while (x < right) {
        path.cubicTo(x + unit, top + 0.4f * unit, x + 3 * unit, top + 0.4f * unit, x + 4 * unit, top + 2 * unit)
        path.cubicTo(x + 5 * unit, top + 3.6f * unit, x + 7 * unit, top + 3.6f * unit, x + 8 * unit, top + 2 * unit)
        x += 8 * unit
    }
    clipRect(left, top - unit, right, top + 5 * unit) { drawPath(path, color, style = Stroke(1.4f * unit)) }
}

/**
 * The boxes of [range] in [layout], one per line: as high as the letters from ascender to descender, not as the line,
 * so that the wavy line stays under its word whatever the line height is.
 */
internal fun Density.wordRects(layout: TextLayoutResult, range: TextRange): List<Rect> {
    val textLength = layout.layoutInput.text.length
    val end = range.end.coerceIn(0, textLength)
    var start = range.start.coerceIn(0, end)
    val rects = ArrayList<Rect>(1)
    while (start < end) {
        val line = layout.getLineForOffset(start)
        val lineEnd = minOf(end, layout.getLineEnd(line, visibleEnd = true)).coerceAtLeast(start + 1)
        val first = layout.getBoundingBox(start)
        val last = layout.getBoundingBox(lineEnd - 1)
        val baseline = layout.getLineBaseline(line)
        val fontSize = layout.layoutInput.style.fontSize
        val size = if (fontSize.isSp) fontSize.toPx() else layout.getLineBottom(line) - layout.getLineTop(line)
        val rect = Rect(minOf(first.left, last.left), baseline - ASCENT * size, maxOf(first.right, last.right), baseline + DESCENT * size)
        if (rect.width > 0) rects += rect
        start = maxOf(lineEnd, layout.getLineEnd(line))
    }
    return rects
}

private const val PICKED_ALPHA = 0.14f

/** Inter's ascender and descender in em. */
private const val ASCENT = 0.97f
private const val DESCENT = 0.24f
