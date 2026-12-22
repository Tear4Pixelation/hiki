package io.hiki.app.select

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.gestures.awaitTouchSlopOrCancellation
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex

/**
 * Drag to reorder items laid out in a row, a wrapping row or a column (ui-select.md: the choices editor and the
 * board's columns). The dragged item follows the pointer (lifted, level 4); the others make room as it passes the
 * middle of one. Pointer: after the touch slop; touch: after a long press (so scrolling still works). [onDrop] gets
 * the key and its old and new index when it moved.
 *
 * [horizontal] picks the nearest item on the pointer's line by x (rows and wrapping rows); otherwise by y (columns).
 *
 * The items' parent carries [reorderContainer]: it follows the pointer once a drag has started. The dragged item
 * itself can't: when the live order moves it, Compose detaches and re-attaches its layout node, which cancels the
 * item's own pointer input mid-drag (the "frozen chips" bug, 2026-11-25).
 */
@Stable
class ReorderState<Key : Any>(private val horizontal: Boolean, private val onDrop: (Key, Int, Int) -> Unit) {
    /** The order shown: the source's, or the live one while dragging. */
    var order: List<Key> by mutableStateOf(emptyList())
        private set
    var dragging: Key? by mutableStateOf(null)
        private set
    private var pointer by mutableStateOf(Offset.Zero)
    private var grab = Offset.Zero
    private var fromIndex = -1
    private val bounds = mutableStateMapOf<Key, Rect>()
    private var source: List<Key> = emptyList()

    /** The pointer driving the current drag. */
    internal var pointerId: PointerId? = null
        private set

    /** Takes the source's order while nothing is dragged. */
    fun sync(source: List<Key>) {
        this.source = source
        if (dragging == null && source != order) order = source
    }

    internal fun place(key: Key, rect: Rect) {
        bounds[key] = rect
    }

    internal fun start(key: Key, pointerInRoot: Offset, pointerId: PointerId) {
        if (dragging != null) return
        val rect = bounds[key] ?: return
        fromIndex = order.indexOf(key)
        if (fromIndex < 0) return
        grab = pointerInRoot - rect.topLeft
        pointer = pointerInRoot
        this.pointerId = pointerId
        dragging = key
    }

    internal fun move(pointerInRoot: Offset) {
        val key = dragging ?: return
        pointer = pointerInRoot
        val others = order.filter { it != key }.mapNotNull { other -> bounds[other]?.let { other to it } }
        val nearest = if (horizontal) {
            others.minByOrNull { (_, rect) ->
                val onLine = pointerInRoot.y >= rect.top - 6f && pointerInRoot.y <= rect.bottom + 6f
                kotlin.math.abs(pointerInRoot.x - rect.center.x) + if (onLine) 0f else 100_000f
            }
        } else {
            others.minByOrNull { (_, rect) -> kotlin.math.abs(pointerInRoot.y - rect.center.y) }
        } ?: return
        val (target, rect) = nearest
        val after = if (horizontal) pointerInRoot.x > rect.center.x else pointerInRoot.y > rect.center.y
        val without = order.filter { it != key }.toMutableList()
        val targetIndex = without.indexOf(target)
        without.add(if (after) targetIndex + 1 else targetIndex, key)
        if (without != order) order = without
    }

    internal fun end() {
        val key = dragging ?: return
        val toIndex = order.indexOf(key)
        dragging = null
        pointerId = null
        if (toIndex != fromIndex && toIndex >= 0) onDrop(key, fromIndex, toIndex)
    }

    /**
     * A drag that ended without a drop (its gesture was cancelled): back to the source's order. A drag left hanging
     * would keep [sync] from taking any later change.
     */
    internal fun cancel() {
        if (dragging == null) return
        dragging = null
        pointerId = null
        order = source
    }

    /** Where the dragged [key] is drawn, relative to its slot. */
    internal fun offsetOf(key: Key): Offset {
        if (dragging != key) return Offset.Zero
        val rect = bounds[key] ?: return Offset.Zero
        return pointer - grab - rect.topLeft
    }
}

/**
 * Makes this item draggable within [state] under [key]. Put it before the item's own background so the lift applies to
 * all of it; [enabled] false leaves the item still (no edit rights). With [handleOnly] the item moves but only a part
 * marked with [reorderHandle] starts a drag (a board column by its header). Compose the items under `key(itemKey)` so
 * their own state follows them, and give their parent [reorderContainer].
 */
fun <Key : Any> Modifier.reorderable(
    state: ReorderState<Key>,
    key: Key,
    enabled: Boolean = true,
    liftShape: androidx.compose.ui.graphics.Shape = androidx.compose.foundation.shape.RoundedCornerShape(8.dp),
    handleOnly: Boolean = false,
): Modifier = composed {
    val dragged = state.dragging == key
    this
        .onGloballyPositioned { layout -> state.place(key, layout.boundsInRoot()) }
        .then(if (enabled && !handleOnly) Modifier.reorderHandle(state, key) else Modifier)
        .zIndex(if (dragged) 10f else 0f)
        .graphicsLayer {
            val offset = state.offsetOf(key)
            translationX = offset.x
            translationY = offset.y
            if (dragged) {
                scaleX = 1.04f
                scaleY = 1.04f
                shadowElevation = 8.dp.toPx()
                shape = liftShape
                alpha = 0.98f
            }
        }
}

/** Where a drag of [key] starts: pointer after the slop, touch after a long press. [reorderContainer] takes it on. */
fun <Key : Any> Modifier.reorderHandle(state: ReorderState<Key>, key: Key): Modifier = composed {
    var coordinates: LayoutCoordinates? = null
    this
        .onGloballyPositioned { coordinates = it }
        .pointerInput(state, key) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                val started = if (down.type == PointerType.Touch) {
                    awaitLongPressOrCancellation(down.id)
                } else {
                    awaitTouchSlopOrCancellation(down.id) { change, _ -> change.consume() }
                } ?: return@awaitEachGesture
                val layout = coordinates?.takeIf { it.isAttached } ?: return@awaitEachGesture
                state.start(key, layout.localToRoot(down.position), down.id)
                state.move(layout.localToRoot(started.position))
                started.consume()
            }
        }
}

/**
 * On the items' parent: follows the pointer of a drag a [reorderHandle] started and drops on release. It sees the
 * events first (initial pass) and consumes them while dragging, so neither a scroll nor a click below takes them. A
 * gesture cancelled mid-drag (the parent leaves) cancels the drag rather than leaving it hanging.
 */
fun <Key : Any> Modifier.reorderContainer(state: ReorderState<Key>): Modifier = composed {
    var coordinates: LayoutCoordinates? = null
    this
        .onGloballyPositioned { coordinates = it }
        .pointerInput(state) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                var finished = false
                try {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val change = state.pointerId?.let { id -> event.changes.firstOrNull { it.id == id } }
                        if (change == null) {
                            if (event.changes.any { it.pressed }) continue
                            // Every pointer is up and none was the drag's: nothing to drop.
                            finished = true
                            state.cancel()
                            break
                        }
                        if (!change.pressed) {
                            change.consume()
                            finished = true
                            state.end()
                            break
                        }
                        coordinates?.takeIf { it.isAttached }?.let { state.move(it.localToRoot(change.position)) }
                        change.consume()
                    }
                } finally {
                    if (!finished) state.cancel()
                }
            }
        }
}
