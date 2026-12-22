package io.hiki.app.editor

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.layout.layout
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hrm.latex.renderer.measure.LatexMeasurerState
import com.hrm.latex.renderer.model.LatexConfig
import com.hrm.latex.renderer.measure.rememberLatexMeasurer
import io.hiki.core.markdown.InlineParser
import io.hiki.core.markdown.InlineStyle
import io.hiki.core.markdown.TextRange
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/*
 * Inline math `$…$` (docs/ui-math.md) shown rendered in text, in the active field too (a text field cannot hold inline
 * content). As with inline formula chips, the raw `$…$` is replaced in the shown text ([OffsetMap]) by one no-break
 * space whose style reserves the formula's box: letter spacing gives its width, a larger font size with a baseline
 * shift makes its line as tall and as deep as the formula. The formula itself is drawn under the text at that place
 * ([InlineMathOverlay]). While the caret is inside a span the raw source is shown instead.
 */

/**
 * A formula's ink box in px ([baseline] from its top), without the renderer's padding; [paddingX] / [paddingY] are that
 * padding around it (the rendered composable includes it).
 */
internal data class MathSize(val width: Float, val height: Float, val baseline: Float, val paddingX: Float = 0f, val paddingY: Float = 0f)

/** An inline formula shown rendered: [raw] is its `$…$` in the block's raw text, [output] its placeholder in the shown text. */
internal class PlacedMath(val raw: TextRange, val source: String, val size: MathSize, val output: Int)

/** Test tag of a rendered inline formula. */
internal const val INLINE_MATH_TAG = "hiki-inline-math"

/** The shown text of a rendered formula. */
internal const val MATH_PLACEHOLDER = NBSP

/**
 * How a one-character placeholder run of a text style is laid out at a font size of `f` px (measured, linear in `f`):
 * ascent and descent around the line's baseline and the character's advance. With the editor's fixed line heights the
 * run's own height grows with its font size while the other lines keep theirs.
 */
internal data class PlaceholderRun(
    val ascentSlope: Float,
    val ascentBase: Float,
    val descentSlope: Float,
    val descentBase: Float,
    val advanceSlope: Float,
) {
    fun ascentAt(fontSizePx: Float): Float = ascentSlope * fontSizePx + ascentBase
    fun heightAt(fontSizePx: Float): Float = ascentAt(fontSizePx) + descentSlope * fontSizePx + descentBase

    /**
     * The placeholder for a formula of [size] in text of [textFontSizePx]: a run that covers the formula above and below
     * the baseline, so that it is never taller than its line, and letter spacing that makes it as wide.
     *
     * A formula that fits in a line of plain text (`$v_0$`, `$x^2$`, `$\alpha$`: their TeX boxes are smaller than the
     * text's ascent and descent, which include the line spacing) keeps the text's run unshifted, so its line is as tall
     * as plain ones; it may reach up to [OVERFLOW] of the text's size into the line spacing. Only a taller formula (a
     * fraction, a big operator) grows its line: the smallest font size (not below the text's) whose run is as tall as
     * the formula, shifted onto the formula's baseline.
     *
     * The editor's styles have a fixed line height, so the run does not grow with its font size and can only be shifted:
     * up for a formula that reaches higher than the text, else down for one that reaches deeper. (Aligning the run's
     * ascent on every formula's shifted it down by the difference for any formula lower than the text, the extra line
     * height of the roadmap's "Lines with Math have more Height".) A run that barely grows with its font size keeps the
     * text's size: dividing by its near-zero slope gave font sizes of millions of px, and a block too tall for
     * Compose's Constraints crashed the window at launch.
     */
    fun placeholderFor(size: MathSize, textFontSizePx: Float): MathPlaceholder {
        val textAscent = ascentAt(textFontSizePx)
        val textDescent = heightAt(textFontSizePx) - textAscent
        val overflow = OVERFLOW * textFontSizePx
        val formulaDescent = size.height - size.baseline
        // Each side covers the formula, or the plain text where the formula stays within its overflow.
        val neededAscent = if (size.baseline <= textAscent + overflow) textAscent else size.baseline
        val neededDescent = if (formulaDescent <= textDescent + overflow) textDescent else formulaDescent
        val slope = ascentSlope + descentSlope
        val fontSizePx = if (slope >= MIN_GROWTH) {
            ((neededAscent + neededDescent - ascentBase - descentBase) / slope).coerceIn(textFontSizePx, textFontSizePx * MAX_GROWTH)
        } else {
            textFontSizePx
        }
        val runAscent = ascentAt(fontSizePx)
        val runDescent = heightAt(fontSizePx) - runAscent
        val raise = when {
            neededAscent > runAscent -> neededAscent - runAscent
            neededDescent > runDescent -> runDescent - neededDescent
            else -> 0f
        }
        return MathPlaceholder(fontSizePx, letterSpacingPx = size.width - advanceSlope * fontSizePx, baselineShift = raise / fontSizePx)
    }

    private companion object {
        /** Height gained per px of font size below which the run cannot follow a formula (a body run gains about 1). */
        const val MIN_GROWTH = 0.25f

        /** The largest placeholder font size, in multiples of the text's (taller than any real formula needs). */
        const val MAX_GROWTH = 12f

        /** How far a formula may reach beyond plain text's line (into the line spacing) without growing it, in its size. */
        const val OVERFLOW = 0.2f
    }
}

/** A placeholder's style values: font size and letter spacing in px, the baseline shift as a fraction of the font size. */
internal data class MathPlaceholder(val fontSizePx: Float, val letterSpacingPx: Float, val baselineShift: Float)

/** Rules for the caret and selection around inline math (pure, tested). */
internal object InlineMath {
    /**
     * The inline math spans of [raw] (the active field's text). With [caret] (a collapsed caret) math being typed stays
     * math while whitespace was just typed at its edge (`$x |$`), as the field styles it (`InlineParser.parse`).
     */
    fun spansOf(raw: String, caret: Int? = null): List<TextRange> =
        if (!raw.contains('$')) emptyList() else InlineParser.parse(raw, caret).spans.filter { it.style == InlineStyle.Math }.map { it.raw }

    /** The span of [raw] whose source shows for the selection [start]–[end] ([isOpen]), read with the caret. */
    fun openSpan(raw: String, start: Int, end: Int): TextRange? =
        spansOf(raw, start.takeIf { start == end }).firstOrNull { isOpen(it, start, end) }

    /**
     * Whether the span [raw] shows its source for the selection [start]–[end] (ui-math.md): the caret is inside it
     * (between or on its `$` markers, not before or after it), or a selection lies within it.
     */
    fun isOpen(raw: TextRange, start: Int, end: Int): Boolean {
        val min = minOf(start, end)
        val max = maxOf(start, end)
        fun inside(offset: Int) = offset > raw.start && offset < raw.end
        if (min == max) return inside(min)
        return min >= raw.start && max <= raw.end && (inside(min) || inside(max))
    }

    /** A selection [start]–[end] (not collapsed) that ends inside a span it does not lie within takes the whole span. */
    fun snapSelection(raw: String, start: Int, end: Int): Pair<Int, Int> {
        if (start == end) return start to end
        var min = minOf(start, end)
        var max = maxOf(start, end)
        for (span in spansOf(raw)) {
            if (isOpen(span, min, max)) continue
            if (min > span.start && min < span.end) min = span.start
            if (max > span.start && max < span.end) max = span.end
        }
        return if (start <= end) min to max else max to min
    }

    /**
     * ← right after a rendered span goes before its closing `$`, → right before one after its opening `$`: the caret
     * steps into the source. Null if there is no span there.
     */
    fun stepInto(raw: String, caret: Int, left: Boolean): Int? {
        val span = spansOf(raw).firstOrNull { if (left) it.end == caret else it.start == caret } ?: return null
        return if (left) span.end - 1 else span.start + 1
    }
}

/**
 * The renderer's measurements for inline math in the editor and the placeholder runs of the block styles: one per
 * composition ([rememberInlineMath]), used by the output transformation and the overlays. Without a [latexMeasurer]
 * (text with no `$`) nothing measures as math.
 */
internal class InlineMathMetrics(
    private val density: Density,
    private val textMeasurer: TextMeasurer,
    private val latexMeasurer: LatexMeasurerState?,
    private val textColor: Color,
) {
    private val runs = HashMap<TextStyle, PlaceholderRun>()

    /** Inline math's size in text of [textStyle]: 1.1 × its font size. */
    fun mathFontSize(textStyle: TextStyle): TextUnit = textStyle.fontSize * MATH_SCALE

    /** The size of [source] rendered in text of [textStyle], or null when it cannot be measured. */
    fun sizeOf(source: String, textStyle: TextStyle): MathSize? {
        if (source.isBlank() || MathCheck.errorOf(source) != null) return null
        val measurer = latexMeasurer ?: return null
        val dimensions = runCatching { measurer.measure(source, mathConfig(mathFontSize(textStyle), textColor), false) }.getOrNull() ?: return null
        if (dimensions.widthPx <= 0f || dimensions.heightPx <= 0f) return null
        return MathSize(
            width = dimensions.contentWidthPx,
            height = dimensions.contentHeightPx,
            baseline = dimensions.contentBaselinePx,
            paddingX = (dimensions.widthPx - dimensions.contentWidthPx) / 2,
            paddingY = (dimensions.heightPx - dimensions.contentHeightPx) / 2,
        )
    }

    /** The placeholder style of [math] in text of [textStyle]. */
    fun placeholderStyle(math: PlacedMath, textStyle: TextStyle): SpanStyle {
        val textFontSizePx = with(density) { textStyle.fontSize.toPx() }
        val placeholder = runOf(textStyle).placeholderFor(math.size, textFontSizePx)
        return with(density) {
            SpanStyle(
                fontSize = placeholder.fontSizePx.toSp(),
                letterSpacing = placeholder.letterSpacingPx.toSp(),
                baselineShift = BaselineShift(placeholder.baselineShift),
                background = Color.Transparent,
            )
        }
    }

    /** Measures the placeholder character of [textStyle] at two font sizes (cached per style). */
    private fun runOf(textStyle: TextStyle): PlaceholderRun = runs.getOrPut(textStyle) {
        val smallPx = with(density) { textStyle.fontSize.toPx() }
        val largePx = smallPx * 4
        fun metricsAt(fontSizePx: Float): Triple<Float, Float, Float> {
            val layout = textMeasurer.measure(MATH_PLACEHOLDER, textStyle.copy(fontSize = with(density) { fontSizePx.toSp() }, letterSpacing = TextUnit.Unspecified))
            val box = layout.getBoundingBox(0)
            val baseline = layout.getLineBaseline(0)
            return Triple(baseline - box.top, box.bottom - baseline, box.width)
        }
        val (smallAscent, smallDescent, smallAdvance) = metricsAt(smallPx)
        val (largeAscent, largeDescent, _) = metricsAt(largePx)
        val ascentSlope = (largeAscent - smallAscent) / (largePx - smallPx)
        val descentSlope = (largeDescent - smallDescent) / (largePx - smallPx)
        PlaceholderRun(
            ascentSlope = ascentSlope,
            ascentBase = smallAscent - ascentSlope * smallPx,
            descentSlope = descentSlope,
            descentBase = smallDescent - descentSlope * smallPx,
            advanceSlope = smallAdvance / smallPx,
        )
    }
}

@Composable
internal fun rememberInlineMath(textColor: Color, enabled: Boolean = true): InlineMathMetrics {
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer()
    // The LaTeX measurer loads the KaTeX fonts (about 300 KB on the web): only for text that can hold math.
    val latexMeasurer = if (enabled) rememberLatexMeasurer(mathConfig(MathDefaultSize, textColor)) else null
    return remember(density, textMeasurer, latexMeasurer, textColor) { InlineMathMetrics(density, textMeasurer, latexMeasurer, textColor) }
}

/** The measurer's default size; each measurement passes its own. */
private val MathDefaultSize = 17.6.sp

/** Where [math] is drawn in [layout] (text-local px): its placeholder's start, the formula's baseline on the line's. */
internal fun mathBox(layout: TextLayoutResult, math: PlacedMath): Rect? {
    if (math.output >= layout.layoutInput.text.length) return null
    val line = layout.getLineForOffset(math.output)
    val left = layout.getBoundingBox(math.output).left
    val top = layout.getLineBaseline(line) - math.size.baseline
    return Rect(left, top, left + math.size.width, top + math.size.height)
}

/** The rendered formula whose box holds [position] (text-local), or null. */
internal fun ChippedText.mathAt(layout: TextLayoutResult, position: androidx.compose.ui.geometry.Offset): PlacedMath? {
    if (maths.isEmpty() || layout.layoutInput.text.length != map.outputLength) return null
    return maths.firstOrNull { math -> mathBox(layout, math)?.contains(position) == true }
}

/**
 * The rendered formulas of [shown], drawn at their placeholders in the text's [layout]; under the text (it is placed
 * first in a box with the text, matching its size), so it takes no pointer input. [hovered] gets the 8 % state layer,
 * 4 dp corners.
 *
 * While typing, the text is composed a frame before its new layout reaches the composition: the formulas are therefore
 * always composed (the renderer parses a new one asynchronously, so recreating them blanked them for a frame) and are
 * placed from [layout] when it is laid out, after the text; a formula keeps its last place while the layout does not
 * match [shown] yet (the math typing flicker).
 */
@Composable
internal fun InlineMathOverlay(
    layout: () -> TextLayoutResult?,
    shown: ChippedText,
    metrics: InlineMathMetrics,
    textStyle: TextStyle,
    color: Color,
    hovered: PlacedMath?,
    modifier: Modifier,
) {
    if (shown.maths.isEmpty()) {
        Box(modifier)
        return
    }
    val config = rememberMathConfig(metrics.mathFontSize(textStyle), color)
    val hoverColor = color.copy(alpha = 0.08f)
    Box(modifier) {
        val occurrences = HashMap<String, Int>()
        for (math in shown.maths) {
            // Keyed by its LaTeX, so that a formula keeps its parsed form when text or another formula comes before it.
            val occurrence = occurrences.getOrElse(math.source) { 0 }
            occurrences[math.source] = occurrence + 1
            key(math.source, occurrence) {
                InlineMathFormula(math, shown, layout, config, hoverColor.takeIf { math.raw == hovered?.raw })
            }
        }
    }
}

/** One formula of [InlineMathOverlay], [hoverColor] when hovered. */
@Composable
private fun InlineMathFormula(math: PlacedMath, shown: ChippedText, layout: () -> TextLayoutResult?, config: LatexConfig, hoverColor: Color?) {
    val lastBox = remember { arrayOfNulls<Rect>(1) }
    Box(
        Modifier
            .layout { measurable, _ ->
                val current = layout()?.takeIf { it.layoutInput.text.length == shown.map.outputLength }
                val box = current?.let { mathBox(it, math) }?.also { lastBox[0] = it } ?: lastBox[0]
                if (box == null) return@layout layout(0, 0) {}
                val width = box.width.roundToInt()
                val height = box.height.roundToInt()
                val placeable = measurable.measure(Constraints.fixed(width, height))
                // No size of its own (the formula may be wider than the text): drawn where it is placed.
                layout(0, 0) { placeable.place(box.left.roundToInt(), box.top.roundToInt()) }
            }
            .testTag(INLINE_MATH_TAG)
            .drawBehind {
                if (hoverColor == null) return@drawBehind
                // A little larger than the ink box, so the state layer does not touch the formula.
                val outset = 2.dp.toPx()
                drawRoundRect(
                    hoverColor,
                    topLeft = androidx.compose.ui.geometry.Offset(-outset, -outset),
                    size = androidx.compose.ui.geometry.Size(size.width + 2 * outset, size.height + 2 * outset),
                    cornerRadius = CornerRadius(4.dp.toPx()),
                )
            },
    ) {
        // Drawn with its padding around the reserved ink box.
        MathFormula(
            math.source,
            config,
            Modifier
                .wrapContentSize(Alignment.TopStart, unbounded = true)
                .offset { IntOffset(-math.size.paddingX.roundToInt(), -math.size.paddingY.roundToInt()) },
        )
    }
}

/** The rendered formula of [entry]'s text under [positionInText] (text-local), or null. */
internal fun EditorGeometry.Entry.mathAt(positionInText: androidx.compose.ui.geometry.Offset): PlacedMath? =
    layout?.let { currentLayout -> shown.mathAt(currentLayout, positionInText) }

/** Reports the rendered formula under the pointer (or null) as it moves over the text of [entry]; consumes nothing. */
internal fun Modifier.mathHover(entry: EditorGeometry.Entry, onHover: (PlacedMath?) -> Unit): Modifier =
    pointerInput(entry) {
        awaitPointerEventScope {
            var last: PlacedMath? = null
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val position = event.changes.firstOrNull()?.position ?: continue
                val math = if (event.type == PointerEventType.Exit) null else entry.mathAt(position)
                if (math?.raw != last?.raw) {
                    last = math
                    onHover(math)
                }
            }
        }
    }

/** A click on a rendered formula in the active field (ui-math.md): [onMath] puts the caret into its source. */
internal fun Modifier.mathClicks(entry: EditorGeometry.Entry, onMath: (PlacedMath) -> Unit): Modifier =
    pointerInput(entry) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            if (down.type == PointerType.Mouse && !currentEvent.buttons.isPrimaryPressed) return@awaitEachGesture
            if (currentEvent.keyboardModifiers.isShiftPressed) return@awaitEachGesture
            val math = entry.mathAt(down.position) ?: return@awaitEachGesture
            down.consume()
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                event.changes.forEach { it.consume() }
                if (event.changes.none { it.pressed }) break
            }
            onMath(math)
        }
    }

/**
 * The preview bubble while the caret is in inline math (ui-math.md): 8 dp above its source, centred on it and kept in
 * the text column; `surfaceContainerHigh`, 8 dp corners, 8 / 12 dp padding, elevation level 2; not interactive. Shows
 * the rendered formula, live, or the parser's message in 12 sp `error`; nothing while the LaTeX is empty.
 */
@Composable
internal fun MathPreviewBubble(
    editor: PageEditorState,
    geometry: EditorGeometry,
    listState: androidx.compose.foundation.lazy.LazyListState,
    boxCoordinates: androidx.compose.ui.layout.LayoutCoordinates?,
    styles: MarkdownStyles,
) {
    val blockId = editor.activeBlockId ?: return
    val text = editor.blockField.text.toString()
    val selection = editor.blockField.selection
    val span = InlineMath.openSpan(text, selection.start, selection.end) ?: return
    val source = text.substring(span.start + 1, span.end - 1)
    if (source.isBlank()) return
    val textStyle = styles.textStyleFor(io.hiki.core.markdown.BlockSyntax.of(text).kind)
    MathPreviewCard(
        source,
        textStyle,
        styles,
        Modifier.layout { measurable, constraints ->
            val placeable = measurable.measure(constraints.copy(minWidth = 0, minHeight = 0))
            layout(constraints.maxWidth, constraints.maxHeight) {
                // Follows scrolling and the field's layout.
                listState.layoutInfo
                val anchor = sourceAnchor(geometry, boxCoordinates, blockId, span) ?: return@layout
                val gap = 8.dp.roundToPx()
                val centred = (anchor.center.x - placeable.width / 2f).roundToInt()
                val x = centred.coerceAtMost(anchor.columnRight.roundToInt() - placeable.width).coerceAtLeast(anchor.columnLeft.roundToInt())
                placeable.place(x, anchor.top.roundToInt() - gap - placeable.height)
            }
        },
    )
}

/**
 * The preview bubble's card (ui-math.md): `surfaceContainerHigh`, 8 dp corners, 8 / 12 dp padding, elevation level 2;
 * [source] rendered at the size of inline math in [textStyle], or the parser's message in 12 sp `error`. Placed by the
 * caller: [MathPreviewBubble] for the active block, the table for the cell being edited (ui-tables.md).
 */
@Composable
internal fun MathPreviewCard(source: String, textStyle: TextStyle, styles: MarkdownStyles, modifier: Modifier = Modifier) {
    val error = MathCheck.errorOf(source)
    val config = rememberMathConfig(textStyle.fontSize * MATH_SCALE, styles.textColor)
    val shape = androidx.compose.foundation.shape.RoundedCornerShape(8.dp)
    val colors = androidx.compose.material3.MaterialTheme.colorScheme
    Box(
        modifier
            .shadow(3.dp, shape)
            .background(colors.surfaceContainerHigh, shape)
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        if (error != null) {
            androidx.compose.material3.Text(error, style = androidx.compose.material3.MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 16.sp), color = colors.error)
        } else {
            MathFormula(source, config)
        }
    }
}

/** Where inline math's source is, in the editor box's coordinates, and the text column's edges. */
private class SourceAnchor(val center: androidx.compose.ui.geometry.Offset, val top: Float, val columnLeft: Float, val columnRight: Float)

private fun sourceAnchor(
    geometry: EditorGeometry,
    boxCoordinates: androidx.compose.ui.layout.LayoutCoordinates?,
    blockId: io.hiki.core.model.BlockId,
    span: TextRange,
): SourceAnchor? {
    val box = boxCoordinates?.takeIf { it.isAttached } ?: return null
    val entry = geometry.find(blockId) ?: return null
    val layout = entry.layout ?: return null
    val text = entry.text?.takeIf { it.isAttached } ?: return null
    val end = entry.layoutOffsetOf(span.end, layout)
    val start = entry.layoutOffsetOf(span.start, layout).coerceAtMost(end)
    val bounds = layout.getPathForRange(start, end).getBounds()
    val origin = box.localPositionOf(text, androidx.compose.ui.geometry.Offset.Zero)
    val column = box.localBoundingBoxOf(text, clipBounds = false)
    return SourceAnchor(origin + bounds.topCenter, origin.y + bounds.top, column.left, column.right)
}

/*
 * The caret while the active field shows rendered inline math. The field's own caret spans its whole line, and a
 * formula's placeholder makes its line taller (the larger caret when typing next to math): the field's caret is then
 * hidden and this one is drawn as tall as a line of plain text, on the caret line's baseline.
 */

/** Where the caret sits on a line of plain text of a style: its baseline from the caret's top, and its height (px). */
internal class PlainCaret(val baseline: Float, val height: Float) {
    /**
     * The caret's top and bottom on [line] of [layout] (text-local px): as tall as plain text, on the line's baseline,
     * kept within the line. The local caret and others' carets (RemoteCaretLayer) both use it.
     */
    fun spanOn(layout: TextLayoutResult, line: Int): Pair<Float, Float> {
        val lineTop = layout.getLineTop(line)
        val lineBottom = layout.getLineBottom(line)
        val top = (layout.getLineBaseline(line) - baseline).coerceIn(lineTop, lineBottom)
        return top to (top + height).coerceAtMost(lineBottom)
    }
}

@Composable
internal fun rememberPlainCaret(textStyle: TextStyle): PlainCaret {
    val textMeasurer = rememberTextMeasurer()
    return remember(textStyle, textMeasurer) {
        val line = textMeasurer.measure(" ", textStyle)
        PlainCaret(line.getLineBaseline(0), line.size.height.toFloat())
    }
}

/** Whether a blinking caret is on now: as the field's, 500 ms on and 500 ms off, on again whenever [keys] change. */
@Composable
internal fun caretBlink(enabled: Boolean, vararg keys: Any?): State<Boolean> {
    val on = remember { mutableStateOf(true) }
    LaunchedEffect(enabled, *keys) {
        on.value = true
        if (!enabled) return@LaunchedEffect
        while (true) {
            delay(CARET_BLINK_MILLIS)
            on.value = !on.value
        }
    }
    return on
}

private const val CARET_BLINK_MILLIS = 500L

/** Draws a 2 dp caret at [offset] of [layout] (text-local) with the height of [plain], kept within its line. */
internal fun DrawScope.drawMathCaret(layout: TextLayoutResult, offset: Int, plain: PlainCaret, color: Color) {
    val (top, bottom) = plain.spanOn(layout, layout.getLineForOffset(offset))
    val width = 2.dp.toPx()
    val left = (layout.getHorizontalPosition(offset, usePrimaryDirection = true) - width / 2).coerceAtMost(size.width - width).coerceAtLeast(0f)
    drawRect(color, topLeft = androidx.compose.ui.geometry.Offset(left, top), size = androidx.compose.ui.geometry.Size(width, bottom - top))
}
