package io.hiki.app.images

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The image block's size rules (approved mockup Protiki/images/images.html, "height handle"): the stored size is the
 * height in dp; the width follows the aspect ratio and the image shrinks, keeping its ratio, when that width would not
 * fit the column. Images narrower than the column are centred. All sizes in dp; an image's own pixels count as dp.
 */
internal object ImageLayout {
    /** The smallest height the handle and the keys go to. */
    const val MIN_HEIGHT = 48

    /** ↑/↓ on the focused handle change the height by this much. */
    const val KEY_STEP = 40

    /** Within this distance of the image's own height or of the full column width the drag snaps there. */
    const val SNAP_DISTANCE = 8

    /** The height an image of unknown size gets (no pixels yet). */
    const val UNKNOWN_HEIGHT = 480

    /** Width ÷ height of an image of [naturalWidth] × [naturalHeight] (4:3 when unknown). */
    fun ratioOf(naturalWidth: Int, naturalHeight: Int): Float =
        if (naturalWidth > 0 && naturalHeight > 0) naturalWidth.toFloat() / naturalHeight else 4f / 3f

    /** The height the block asks for: [storedHeight], else the image's own height. */
    fun wantedHeight(storedHeight: Int?, naturalHeight: Int): Float =
        (storedHeight ?: naturalHeight.takeIf { it > 0 } ?: UNKNOWN_HEIGHT).toFloat()

    /** The size shown in a column [columnWidth] wide: the wanted height, narrowed to the column keeping the ratio. */
    fun displaySize(storedHeight: Int?, naturalWidth: Int, naturalHeight: Int, columnWidth: Float): DisplaySize {
        val ratio = ratioOf(naturalWidth, naturalHeight)
        val width = minOf(wantedHeight(storedHeight, naturalHeight) * ratio, columnWidth)
        return DisplaySize(width, width / ratio)
    }

    /** The tallest height that still fits the column (taller would need a width wider than it). */
    fun maxHeight(naturalWidth: Int, naturalHeight: Int, columnWidth: Float): Float = columnWidth / ratioOf(naturalWidth, naturalHeight)

    /** Where the handle's drag shows the image: [height] clamped, and the snap it landed on. */
    data class DragHeight(val height: Float, val snap: Snap?)

    enum class Snap { OwnHeight, FullWidth }

    /** The height while dragging from [startHeight] by [deltaY], with the snaps to the own height and to full width. */
    fun dragHeight(startHeight: Float, deltaY: Float, naturalWidth: Int, naturalHeight: Int, columnWidth: Float): DragHeight {
        val maxHeight = maxHeight(naturalWidth, naturalHeight, columnWidth)
        val height = (startHeight + deltaY).coerceIn(MIN_HEIGHT.toFloat(), maxOf(MIN_HEIGHT.toFloat(), maxHeight))
        if (naturalHeight > 0 && naturalHeight <= maxHeight && abs(height - naturalHeight) <= SNAP_DISTANCE) {
            return DragHeight(naturalHeight.toFloat(), Snap.OwnHeight)
        }
        if (maxHeight - height <= SNAP_DISTANCE) return DragHeight(maxHeight, Snap.FullWidth)
        return DragHeight(height, null)
    }

    /**
     * What the drag stores when released at [drag]: nothing (`{height}` removed) on the own height, or at full width
     * when the image is at least that tall anyway; else the height, rounded.
     */
    fun storedAfterDrag(drag: DragHeight, naturalWidth: Int, naturalHeight: Int, columnWidth: Float): Int? {
        val maxHeight = maxHeight(naturalWidth, naturalHeight, columnWidth)
        if (drag.snap == Snap.OwnHeight) return null
        if (drag.snap == Snap.FullWidth && naturalHeight >= maxHeight) return null
        return drag.height.roundToInt()
    }

    /**
     * ↑ ([down] false) or ↓ on the focused handle: the height [KEY_STEP] smaller or larger, within [MIN_HEIGHT] and the
     * column; null when it can't change.
     */
    fun steppedHeight(storedHeight: Int?, naturalWidth: Int, naturalHeight: Int, columnWidth: Float, down: Boolean): Int? {
        val maxHeight = maxHeight(naturalWidth, naturalHeight, columnWidth)
        val current = minOf(wantedHeight(storedHeight, naturalHeight), maxHeight).roundToInt()
        val next = (current + if (down) KEY_STEP else -KEY_STEP).toFloat().coerceIn(MIN_HEIGHT.toFloat(), maxOf(MIN_HEIGHT.toFloat(), maxHeight)).roundToInt()
        return next.takeIf { it != current }
    }

    /** The readout while dragging: "320 px", "480 px · own height", "512 px · full width". */
    fun dragLabel(drag: DragHeight): String {
        val pixels = "${drag.height.roundToInt()} px"
        return when (drag.snap) {
            Snap.OwnHeight -> "$pixels · own height"
            Snap.FullWidth -> "$pixels · full width"
            null -> pixels
        }
    }
}

/** A shown image's size in dp. */
internal data class DisplaySize(val width: Float, val height: Float)
