package io.hiki.app.outline

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import io.hiki.app.editor.OutlineArrival
import io.hiki.app.editor.PageEditorState
import io.hiki.app.editor.editorItemIndexOf
import io.hiki.app.editor.textTopInset
import io.hiki.core.model.BlockId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs

/** After a jump, the heading's text lands this far below the top of the page's list (the top bar's bottom). */
internal val JumpTextTop = 24.dp

/** Scroll-spy: the current section is the last heading whose text is above this fraction of the view's height. */
internal const val READING_LINE_FRACTION = 1f / 3f

/** At most this many frames are waited for an unfolding callout to settle before the jump scrolls. */
private const val SETTLE_FRAME_LIMIT = 90

/**
 * The outline of one open page (docs/ui-outline.md): its headings ([entries]), the current section ([current],
 * scroll-spy) and jumping to a heading. [listState] is the page editor's list; [scope] runs the jumps.
 */
@Stable
class OutlineState internal constructor(
    private val editor: PageEditorState,
    internal val listState: LazyListState,
    private val scope: CoroutineScope,
) {
    /** The screen density, for the dp measurements (set by the page while it is shown). */
    internal var density: Density by mutableStateOf(Density(1f))

    /** Settings → Motion (or the system's) asks for reduced motion: jumps scroll without animating. */
    internal var reducedMotion: Boolean = false

    /** The headings, the active block's live text included: the outline follows typing. */
    val entries: List<OutlineEntry> by derivedStateOf {
        val blocks = editor.blocks
        val activeId = editor.activeBlockId
        val activeText = activeId?.let { editor.blockField.text.toString() }
        PageOutline.entries(
            ids = blocks.map { it.id },
            texts = blocks.map { block -> if (block.id == activeId && activeText != null) activeText else block.text },
            structure = editor.containerStructure,
            isCollapsed = editor::isCollapsed,
            pageTitle = editor::titleOf,
            collapsedHeadingsAround = editor::collapsedHeadingsAround,
        )
    }

    /** True from [PageOutline.MIN_HEADINGS] headings on: the minimap, the top-bar button and the phone title show. */
    val isShown: Boolean by derivedStateOf { PageOutline.isShown(entries) }

    /** The heading jumped to: it stays current until the user scrolls (a short last section never reaches the line). */
    private var lockedHeading: BlockId? by mutableStateOf(null)

    /** The list's position when a jump ended; scrolling away from it releases [lockedHeading]. */
    private var positionAfterJump: Pair<Int, Int>? = null

    private var jumpJob: Job? = null

    /** The current section: the last heading above the reading line at ⅓ of the view, or the heading jumped to. */
    val current: BlockId? by derivedStateOf { lockedHeading ?: headingAboveReadingLine() }

    private fun headingAboveReadingLine(): BlockId? {
        val layout = listState.layoutInfo
        val visibleItems = layout.visibleItemsInfo
        if (visibleItems.isEmpty()) return null
        val firstVisibleIndex = visibleItems.first().index
        val readingLine = layout.viewportSize.height * READING_LINE_FRACTION + 1f
        var current: BlockId? = null
        for (entry in entries) {
            // A heading in a folded callout has no place on the screen.
            if (entry.isFolded) continue
            val itemIndex = editorItemIndexOf(entry.blockIndex)
            if (itemIndex < firstVisibleIndex) {
                current = entry.blockId
                continue
            }
            val item = visibleItems.firstOrNull { it.index == itemIndex } ?: break
            val textTop = item.offset - layout.viewportStartOffset + with(density) { textTopInset(editor, entry.blockIndex).toPx() }
            if (textTop <= readingLine) current = entry.blockId else break
        }
        return current
    }

    /**
     * Jumps to [entry] (docs/ui-outline.md §4): unfolds the callouts around it, scrolls its text to [JumpTextTop] below the
     * top of the list (as far as the page's end allows; smoothly unless [reducedMotion]) and tints it briefly. The caret stays where it was.
     */
    fun jumpTo(entry: OutlineEntry) {
        jumpJob?.cancel()
        jumpJob = scope.launch { runJump(entry) }
    }

    private suspend fun runJump(entry: OutlineEntry) {
        positionAfterJump = null
        lockedHeading = entry.blockId
        entry.foldedCallouts.forEach(editor::unfold)
        if (entry.isFolded) settleLayout()
        val blockIndex = editor.indexOf(entry.blockId)
        if (blockIndex < 0) return
        val itemIndex = editorItemIndexOf(blockIndex)
        val visibleDistance = distanceToTarget(itemIndex, blockIndex)
        if (visibleDistance != null) {
            if (reducedMotion) listState.scrollBy(visibleDistance) else listState.animateScrollBy(visibleDistance)
        } else {
            listState.scrollToItem(itemIndex)
            withFrameNanos { }
        }
        // Items measured on the way may have moved it: one exact correction.
        distanceToTarget(itemIndex, blockIndex)?.takeIf { abs(it) >= 1f }?.let { listState.scrollBy(it) }
        withFrameNanos { }
        positionAfterJump = listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset
        arrive(entry.blockId)
    }

    /** How far to scroll so block [blockIndex]'s text is at [JumpTextTop], or null while it is off the screen. */
    private fun distanceToTarget(itemIndex: Int, blockIndex: Int): Float? {
        val layout = listState.layoutInfo
        val item = layout.visibleItemsInfo.firstOrNull { it.index == itemIndex } ?: return null
        val textTop = item.offset - layout.viewportStartOffset + with(density) { textTopInset(editor, blockIndex).toPx() }
        return textTop - with(density) { JumpTextTop.toPx() }
    }

    /** Waits until the list's layout stops changing (an unfolding callout's animation), a few frames at least. */
    private suspend fun settleLayout() {
        var previous: List<Pair<Int, Int>>? = null
        var stableFrames = 0
        repeat(SETTLE_FRAME_LIMIT) {
            withFrameNanos { }
            val snapshot = listState.layoutInfo.visibleItemsInfo.map { it.offset to it.size }
            stableFrames = if (snapshot == previous) stableFrames + 1 else 0
            previous = snapshot
            if (stableFrames >= 3) return
        }
    }

    private suspend fun arrive(blockId: BlockId) {
        val arrival = OutlineArrival(blockId)
        editor.outlineArrival = arrival
        try {
            arrival.progress.animateTo(1f, tween(OutlineArrival.DURATION_MILLIS, easing = LinearEasing))
        } finally {
            if (editor.outlineArrival === arrival) editor.outlineArrival = null
        }
    }

    /** Releases the heading jumped to as soon as the list scrolls away from where the jump left it (runs while shown). */
    internal suspend fun releaseLockOnScroll() {
        snapshotFlow { listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset }.collect { position ->
            val anchor = positionAfterJump ?: return@collect
            if (position != anchor) {
                positionAfterJump = null
                lockedHeading = null
            }
        }
    }
}
