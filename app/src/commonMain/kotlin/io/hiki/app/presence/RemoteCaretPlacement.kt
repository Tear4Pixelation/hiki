package io.hiki.app.presence

import kotlin.math.abs
import kotlin.math.roundToInt

/*
 * Where remote carets, their name flags and idle dots go (hiki/docs/ui-rtc-carets.md, "Common rules" and alternative
 * A), in pixels of the layer they are drawn in. Pure, so stacking, flipping and the overlap rule are unit-tested; the
 * mockup's drawFrame() / layoutOverlaps() are the reference.
 */

/** The spec's numbers, in dp. */
object CaretMetrics {
    /** The caret bar: 2 dp wide, centred on the gap (x − 1 to x + 1), 1 dp corners. */
    const val BAR_WIDTH: Float = 2f
    const val BAR_CORNER: Float = 1f

    /** Name flag: 16 dp tall, 6 dp start and end padding, at most 120 dp, 4 dp corners (the joined one square). */
    const val FLAG_HEIGHT: Float = 16f
    const val FLAG_PADDING: Float = 6f
    const val FLAG_MAX_WIDTH: Float = 120f
    const val FLAG_CORNER: Float = 4f

    /** The flag flips below when it would end within this of the pane's visible top. */
    const val FLIP_TOP_MARGIN: Float = 2f

    /** The flag grows towards the start when it would end within this of the pane's visible end. */
    const val FLIP_END_MARGIN: Float = 8f

    /** Flags and dots on one line keep this gap when they would overlap. */
    const val MARK_GAP: Float = 2f

    /** Idle dot: 6 dp, centred on the caret's x, overlapping its top by 2 dp. */
    const val DOT_SIZE: Float = 6f
    const val DOT_OVERLAP: Float = 2f

    /** Same-spot carets: closer than this (x and top) sit side by side, 2 dp each. */
    const val SAME_SPOT: Float = 2f

    /** Hover hit area: 16 dp wide around the caret, from the mark's top to the caret's bottom. */
    const val HIT_WIDTH: Float = 16f

    /** Spotlight halo: 10 dp wide, the line + 4 dp tall, 6 dp corners. */
    const val HALO_WIDTH: Float = 10f
    const val HALO_EXTRA_HEIGHT: Float = 4f
    const val HALO_CORNER: Float = 6f

    /** Selection tint: 24 % of the colour, 2 dp corners. */
    const val SELECTION_ALPHA: Float = 0.24f
    const val SELECTION_CORNER: Float = 2f
}

/** A caret's gap: [x] between two characters, the line box from [top], [height] tall (px). */
data class CaretBox(val x: Float, val top: Float, val height: Float) {
    val bottom: Float get() = top + height
}

/** What sits on a caret: its name flag ([flagWidth] px, measured), the idle dot, or nothing. */
sealed interface CaretMark {
    data class Flag(val width: Float) : CaretMark
    data object Dot : CaretMark
    data object None : CaretMark
}

/** One caret to place: [key] (its session), in [arrival] order, at [box], carrying [mark]. */
data class CaretInput(val key: String, val arrival: Int, val box: CaretBox, val mark: CaretMark)

/** The visible part of the pane, in the layer's px. */
data class CaretPane(val top: Float, val start: Float, val end: Float)

/**
 * A placed name flag. [below]: flipped under the caret near the pane's top; [towardsStart]: grown towards the start
 * near the pane's end; [detached]: moved aside to avoid another flag or dot (all four corners rounded).
 */
data class PlacedFlag(val left: Float, val top: Float, val width: Float, val height: Float, val below: Boolean, val towardsStart: Boolean, val detached: Boolean) {
    val right: Float get() = left + width

    /** Which corner is square (joined to the caret), or null when [detached]. */
    val joinedCorner: Corner?
        get() = when {
            detached -> null
            below && towardsStart -> Corner.TopEnd
            below -> Corner.TopStart
            towardsStart -> Corner.BottomEnd
            else -> Corner.BottomStart
        }

    enum class Corner { TopStart, TopEnd, BottomStart, BottomEnd }
}

data class PlacedDot(val left: Float, val top: Float, val size: Float)

/** A placed caret: its bar from [barLeft] (2 dp wide), its mark, its hover area. */
data class PlacedCaret(
    val key: String,
    /** The gap's x after stacking (same-spot carets 2 dp apart). */
    val x: Float,
    val box: CaretBox,
    val flag: PlacedFlag?,
    val dot: PlacedDot?,
) {
    fun barLeft(density: Float): Float = x - CaretMetrics.BAR_WIDTH / 2 * density

    /** The hover hit area (left, top, right, bottom): 16 dp wide, from the flag's or dot's top to the caret's bottom. */
    fun hitArea(density: Float): FloatArray {
        val half = CaretMetrics.HIT_WIDTH / 2 * density
        val markTop = when {
            flag != null && !flag.below -> flag.top
            dot != null -> dot.top
            else -> box.top - CaretMetrics.FLAG_HEIGHT * density
        }
        return floatArrayOf(x - half, minOf(markTop, box.top), x + half, box.bottom)
    }

    /** The spotlight halo (left, top, right, bottom). */
    fun haloArea(density: Float): FloatArray {
        val half = CaretMetrics.HALO_WIDTH / 2 * density
        val extra = CaretMetrics.HALO_EXTRA_HEIGHT / 2 * density
        return floatArrayOf(x - half, box.top - extra, x + half, box.bottom + extra)
    }
}

object RemoteCaretPlacement {
    /**
     * Places [inputs] in [pane] at [density] (px per dp): same-spot carets side by side in arrival order (the later one
     * 2 dp towards the end), flags on top of their caret (below near the top, towards the start near the end), dots on
     * the caret's top, and flags and dots on one line never overlapping (moved to the previous one's end + 2 dp).
     */
    fun place(inputs: List<CaretInput>, pane: CaretPane, density: Float): List<PlacedCaret> {
        val sameSpot = CaretMetrics.SAME_SPOT * density
        val shift = CaretMetrics.BAR_WIDTH * density
        val placedBoxes = ArrayList<CaretBox>()
        val placed = ArrayList<PlacedCaret>()
        for (input in inputs.sortedBy { it.arrival }) {
            val twins = placedBoxes.count { other -> abs(other.x - input.box.x) < sameSpot && abs(other.top - input.box.top) < sameSpot }
            val x = input.box.x + twins * shift
            placedBoxes += input.box
            val box = input.box.copy(x = x)
            val flag = (input.mark as? CaretMark.Flag)?.let { mark -> flagOn(box, mark.width, pane, density) }
            val dot = if (input.mark == CaretMark.Dot) {
                val size = CaretMetrics.DOT_SIZE * density
                PlacedDot(x - size / 2, box.top - size + CaretMetrics.DOT_OVERLAP * density, size)
            } else {
                null
            }
            placed += PlacedCaret(input.key, x, box, flag, dot)
        }
        return avoidOverlaps(placed, density)
    }

    private fun flagOn(box: CaretBox, width: Float, pane: CaretPane, density: Float): PlacedFlag {
        val height = CaretMetrics.FLAG_HEIGHT * density
        val halfBar = CaretMetrics.BAR_WIDTH / 2 * density
        val below = box.top - height < pane.top + CaretMetrics.FLIP_TOP_MARGIN * density
        val towardsStart = box.x - halfBar + width > pane.end - CaretMetrics.FLIP_END_MARGIN * density
        val left = if (towardsStart) box.x + halfBar - width else box.x - halfBar
        val top = if (below) box.bottom else box.top - height
        return PlacedFlag(left, top, width, height, below, towardsStart, detached = false)
    }

    /** Flags and dots on one line (their tops within 4 dp), in order of x: a later one that overlaps moves aside. */
    private fun avoidOverlaps(carets: List<PlacedCaret>, density: Float): List<PlacedCaret> {
        class Mark(val index: Int, var left: Float, val top: Float, val width: Float, val natural: Float)
        val marks = carets.mapIndexedNotNull { index, caret ->
            caret.flag?.let { Mark(index, it.left, it.top, it.width, it.left) }
                ?: caret.dot?.let { Mark(index, it.left, it.top, it.size, it.left) }
        }
        val gap = CaretMetrics.MARK_GAP * density
        val lineKey = 4 * density
        val result = carets.toMutableList()
        for (line in marks.groupBy { (it.top / lineKey).roundToInt() }.values) {
            var edge = Float.NEGATIVE_INFINITY
            for (mark in line.sortedWith(compareBy<Mark> { it.left }.thenBy { carets[it.index].x })) {
                if (mark.left < edge + gap) mark.left = edge + gap
                edge = mark.left + mark.width
                val caret = result[mark.index]
                result[mark.index] = when {
                    caret.flag != null -> caret.copy(flag = caret.flag.copy(left = mark.left, detached = mark.left - mark.natural > 0.5f))
                    caret.dot != null -> caret.copy(dot = caret.dot.copy(left = mark.left))
                    else -> caret
                }
            }
        }
        return result
    }
}
