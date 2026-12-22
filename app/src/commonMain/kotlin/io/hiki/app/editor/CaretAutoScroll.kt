package io.hiki.app.editor

import androidx.compose.animation.core.AnimationSpec
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutCoordinates
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** How many body lines stay visible below the caret while typing near the bottom (roadmap "Auto-scroll"). */
internal const val CARET_MARGIN_LINES = 3

/** Frames waited at most for the caret's block to be laid out after a key (Enter makes a new block). */
private const val CARET_LAYOUT_FRAMES = 4

/**
 * Keeps a margin of [CARET_MARGIN_LINES] body lines below the caret: when a key (typing, Enter, arrows) moves the caret
 * down into that margin above the visible bottom, the list scrolls so the caret sits the margin above it.
 *
 * Only keys trigger it, so a mouse selection drag, a click, the user's own scrolling and remote edits (RTC) never do.
 * It never scrolls up, and nothing happens when the caret was out of view at the key (the user scrolled away). It only
 * scrolls: the field is never edited, so an IME composition is left alone. The visible bottom is the list's bottom
 * less what covers it (touch: the docked formatting bar and, on web, the on-screen keyboard below it); the block
 * itself is brought into view by `scrollBlockIntoView`, this only adds the margin.
 */
internal class CaretAutoScroll(
    private val scope: CoroutineScope,
    private val editor: PageEditorState,
    private val geometry: EditorGeometry,
    private val listState: LazyListState,
) {
    /** The list's coordinates; the caret is measured in them. */
    var list: LayoutCoordinates? = null

    /** How much of the list's bottom is covered, in pixels (docked bar and keyboard). */
    var coveredBottom: Float = 0f

    /** The margin kept below the caret, in pixels. */
    var margin: Float = 0f

    /** Null: scroll at once (reduced motion). */
    var animationSpec: AnimationSpec<Float>? = null

    private var measure: Job? = null
    private var scroll: Job? = null

    /** Where the caret was before the first of the keys not yet measured (null: it was out of view or nowhere). */
    private var before: CaretSpot? = null

    /** A key went down (before the field handles it): measure the caret once the key's change is laid out. */
    fun onKeyDown() {
        if (measure?.isActive != true) before = caretSpot()?.takeIf { spot -> spot.inList.bottom > 0f && spot.inList.top < visibleBottom() }
        measure?.cancel()
        val baseline = before ?: return
        measure = scope.launch {
            var spot: CaretSpot? = null
            var frame = 0
            // Two frames at least: the key's change, then its layout (and scrollBlockIntoView's own frame).
            while (spot == null && frame < CARET_LAYOUT_FRAMES) {
                withFrameNanos { }
                if (frame >= 1) spot = caretSpot()?.takeIf { it.fresh }
                frame++
            }
            before = null
            val after = spot ?: return@launch
            val movedDown = after.blockIndex > baseline.blockIndex ||
                (after.blockIndex == baseline.blockIndex && after.inText.bottom > baseline.inText.bottom + 0.5f)
            if (!movedDown) return@launch
            // The user is dragging or flinging the list (our own scroll, if one is running, is simply replaced).
            if (listState.isScrollInProgress && scroll?.isActive != true) return@launch
            val limit = visibleBottom() - margin.coerceAtMost(visibleBottom() / 3f)
            val delta = after.inList.bottom - limit
            if (delta <= 0.5f) return@launch
            scroll?.cancel()
            scroll = scope.launch {
                val spec = animationSpec
                if (spec == null) listState.scrollBy(delta) else listState.animateScrollBy(delta, spec)
            }
        }
    }

    /** A pointer went down or scrolled: a pending measurement is not the keyboard's any more. */
    fun onPointer() {
        measure?.cancel()
        before = null
    }

    /** The visible bottom in the list's coordinates (its top is 0). */
    private fun visibleBottom(): Float = (list?.size?.height?.toFloat() ?: 0f) - coveredBottom

    private fun caretSpot(): CaretSpot? {
        if (editor.multiSelection != null) return null
        val blockId = editor.activeBlockId ?: return null
        val container = list?.takeIf { it.isAttached } ?: return null
        val entry = geometry.find(blockId) ?: return null
        val layout = entry.layout ?: return null
        val text = entry.text?.takeIf { it.isAttached } ?: return null
        val caret = layout.getCursorRect(entry.layoutOffsetOf(editor.blockField.selection.end, layout))
        // The active field's layout is of the field's text: until it is laid out again it may be the previous one.
        val fresh = entry.rawText == editor.blockField.text.toString() && layout.layoutInput.text.length == entry.shown.map.outputLength
        return CaretSpot(editor.indexOf(blockId), caret, caret.translate(container.localPositionOf(text, Offset.Zero)), fresh)
    }

    /** The caret in its block's text ([inText]) and in the list ([inList]). */
    private class CaretSpot(val blockIndex: Int, val inText: Rect, val inList: Rect, val fresh: Boolean)
}
