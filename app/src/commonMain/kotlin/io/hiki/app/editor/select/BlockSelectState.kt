package io.hiki.app.editor.select

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId

/*
 * Select mode (docs/select-blocks.md): an editor state in which blocks, not text, are selected. One reusable component
 * with a purpose: Free (the roadmap item, any set of blocks) and Range (contiguous only; `/embed`, Edit range, canvas
 * embeds and range comments).
 */

/** What select mode is for (select-blocks.md §6). */
sealed interface SelectPurpose {
    /** Any set of blocks, with the select toolbar (the roadmap item). */
    data object Free : SelectPurpose

    /**
     * A contiguous stretch, no gaps (embeds.md §1.1): the first click sets the anchor, every later one the other end.
     * [allowWholePage]: the toolbar offers "Whole page" (the open range from the start to the end of the page).
     */
    data class Range(val allowWholePage: Boolean) : SelectPurpose
}

/**
 * The blocks picked in select mode on [pageId]. Blocks are addressed by id; [order] gives the page's current block
 * order (so a block deleted by someone else drops out, and in [SelectPurpose.Range] a block inserted between the ends
 * is inside, §5). [unitOf] is the stretch a block selects as one (a callout or quote header with its body, as a drag
 * moves it); [topLevelOf] the top-level container stretch a block is in (a range snaps to whole containers, embeds.md
 * §2.2). Both take and return indices into [order].
 */
@Stable
class BlockSelectState(
    val pageId: PageId,
    val purpose: SelectPurpose,
    private val order: () -> List<BlockId>,
    private val unitOf: (Int) -> IntRange = { index -> index..index },
    private val topLevelOf: (Int) -> IntRange = { index -> index..index },
) {
    /** Free: the picked ids (a container's body included). */
    private var picked: Set<BlockId> by mutableStateOf(emptySet())

    /** Range: where the range starts (the first click) and ends (the last). Either order. */
    var rangeStart: BlockId? by mutableStateOf(null)
        private set
    var rangeEnd: BlockId? by mutableStateOf(null)
        private set

    /** Range with [SelectPurpose.Range.allowWholePage]: the whole page, whatever the ends say. */
    var wholePage: Boolean by mutableStateOf(false)

    /** The last toggled block: Shift+click and Shift+↑/↓ extend from it. */
    var anchor: BlockId? by mutableStateOf(null)
        private set

    /**
     * Enter in select mode (embeds review round 1): the purpose's confirming action, e.g. the range picker's Embed. Null:
     * Enter leaves select mode with the caret at the focused block (the Free purpose).
     */
    var onConfirm: (() -> Unit)? = null

    /** The keyboard's focus ring (a 2 dp `secondary` outline). */
    var focused: BlockId? by mutableStateOf(null)
        private set

    private val isRange: Boolean get() = purpose is SelectPurpose.Range

    /** Range: the selected indices in [order] (snapped to whole top-level containers); null while nothing is picked. */
    val rangeIndices: IntRange?
        get() {
            val ids = order()
            if (ids.isEmpty()) return null
            if (wholePage) return ids.indices
            val start = rangeStart?.let(ids::indexOf)?.takeIf { it >= 0 }
            val end = rangeEnd?.let(ids::indexOf)?.takeIf { it >= 0 }
            val first = start ?: end ?: return null
            val second = end ?: first
            val low = minOf(first, second)
            val high = maxOf(first, second)
            return topLevelOf(low).first.coerceAtMost(low)..topLevelOf(high).last.coerceAtLeast(high)
        }

    /** The selected blocks in page order; ids no longer on the page are left out. */
    val orderedSelection: List<BlockId>
        get() {
            val ids = order()
            if (isRange) return rangeIndices?.map { ids[it] }.orEmpty()
            val current = picked
            return ids.filter { it in current }
        }

    val selected: Set<BlockId> get() = orderedSelection.toSet()

    fun isSelected(blockId: BlockId): Boolean =
        if (isRange) selected.contains(blockId) else picked.contains(blockId) && blockId in order()

    /** Range: a block between the two ends, shown checked and disabled (no skipping). */
    fun isLocked(blockId: BlockId): Boolean {
        if (!isRange) return false
        if (wholePage) return true
        return isSelected(blockId) && blockId != rangeStart && blockId != rangeEnd
    }

    /** The selected blocks form one stretch without gaps (Comment, Embed elsewhere need that). */
    val isContiguous: Boolean
        get() {
            if (isRange) return true
            val ids = order()
            val indices = orderedSelection.map(ids::indexOf)
            return indices.isNotEmpty() && indices.last() - indices.first() + 1 == indices.size
        }

    /** The count the toolbar shows: a selected container counts once, with its body ("1 block", "3 blocks"). */
    val count: Int
        get() {
            val ids = order()
            var units = 0
            var coveredUntil = -1
            for (index in orderedSelection.map(ids::indexOf).sorted()) {
                if (index <= coveredUntil) continue
                units++
                coveredUntil = maxOf(coveredUntil, unitOf(index).last)
            }
            return units
        }

    /** A click on a block (or its checkbox, or Space on the focused one). */
    fun toggle(blockId: BlockId) {
        val ids = order()
        val index = ids.indexOf(blockId)
        if (index < 0) return
        focused = blockId
        if (isRange) {
            wholePage = false
            val start = rangeStart
            when {
                start == null || start !in ids -> {
                    rangeStart = blockId
                    rangeEnd = blockId
                }
                // A click on a one-block range's only block clears it.
                start == blockId && rangeEnd == blockId -> {
                    rangeStart = null
                    rangeEnd = null
                }
                // Every later click sets the other end; a click inside the range shrinks it to end there.
                else -> rangeEnd = blockId
            }
            anchor = rangeStart
            return
        }
        val unit = unitOf(index).map { ids[it] }
        picked = if (blockId in picked) picked - unit.toSet() else picked + unit
        anchor = blockId
    }

    /** Shift+click: every block between the anchor and [blockId] is selected (the anchor stays). */
    fun extendTo(blockId: BlockId) {
        val ids = order()
        val target = ids.indexOf(blockId)
        if (target < 0) return
        val from = anchor?.let(ids::indexOf)?.takeIf { it >= 0 }
        if (from == null) {
            toggle(blockId)
            return
        }
        focused = blockId
        if (isRange) {
            wholePage = false
            if (rangeStart == null) rangeStart = ids[from]
            rangeEnd = blockId
            return
        }
        val low = minOf(from, target)
        val high = maxOf(from, target)
        picked = picked + (low..high).flatMap { index -> unitOf(index).map { ids[it] } }
    }

    /** Ctrl/⌘+A: every block; again (all already selected): none. */
    fun selectAll() {
        val ids = order()
        if (ids.isEmpty()) return
        if (isRange) {
            val everything = rangeIndices == ids.indices
            rangeStart = if (everything) null else ids.first()
            rangeEnd = if (everything) null else ids.last()
            wholePage = false
            anchor = rangeStart
            return
        }
        picked = if (ids.all { it in picked }) emptySet() else ids.toSet()
        if (anchor == null) anchor = ids.first()
    }

    fun clear() {
        picked = emptySet()
        rangeStart = null
        rangeEnd = null
        wholePage = false
    }

    /** ↑ / ↓: moves the focus ring (to the first block when none has it). */
    fun moveFocus(up: Boolean) {
        val ids = order()
        if (ids.isEmpty()) return
        val current = focused?.let(ids::indexOf)?.takeIf { it >= 0 }
        focused = ids[if (current == null) (if (up) ids.lastIndex else 0) else (current + if (up) -1 else 1).coerceIn(0, ids.lastIndex)]
    }

    /** Space: toggles the focused block. */
    fun toggleFocused() {
        focused?.let(::toggle)
    }

    /**
     * Shift+↑ / Shift+↓: the contiguous selection from the anchor grows or shrinks by one block at the moving end (the
     * focus). In Free mode the stretch between the anchor and the focus replaces the selection.
     */
    fun extendFocus(up: Boolean) {
        val ids = order()
        if (ids.isEmpty()) return
        val anchorIndex = anchor?.let(ids::indexOf)?.takeIf { it >= 0 } ?: focused?.let(ids::indexOf)?.takeIf { it >= 0 }
        if (anchorIndex == null) {
            moveFocus(up)
            focused?.let(::toggle)
            return
        }
        val end = (if (isRange) rangeEnd else focused)?.let(ids::indexOf)?.takeIf { it >= 0 } ?: anchorIndex
        val moved = (end + if (up) -1 else 1).coerceIn(0, ids.lastIndex)
        focused = ids[moved]
        if (isRange) {
            wholePage = false
            rangeStart = ids[anchorIndex]
            rangeEnd = ids[moved]
            return
        }
        anchor = ids[anchorIndex]
        val low = minOf(anchorIndex, moved)
        val high = maxOf(anchorIndex, moved)
        picked = (low..high).flatMap { index -> unitOf(index).map { ids[it] } }.toSet()
    }

    /** Selects exactly [blockIds] (an entry with blocks already picked, a test). Range: the first and last of them. */
    fun selectOnly(blockIds: Collection<BlockId>) {
        val ids = order()
        val inOrder = ids.filter { it in blockIds }
        if (inOrder.isEmpty()) {
            clear()
            return
        }
        if (isRange) {
            rangeStart = inOrder.first()
            rangeEnd = inOrder.last()
            wholePage = false
        } else {
            picked = inOrder.flatMap { id -> unitOf(ids.indexOf(id)).map { ids[it] } }.toSet()
        }
        anchor = inOrder.first()
        focused = inOrder.last()
    }
}

/** "1 block", "3 blocks". */
fun blocksText(count: Int): String = if (count == 1) "1 block" else "$count blocks"
