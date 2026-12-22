package io.hiki.app.platform

import androidx.compose.foundation.lazy.LazyListState

/**
 * Remembers the measured size of every lazy-list item ever composed, so a scrollbar's total and position stay stable
 * while blocks of very different heights (images, math, text) scroll in and out. Compose's own list adapter
 * estimates every unseen item as the average of the items visible right now, which jumps with each scroll step.
 * Here a measured item keeps its size, and an unseen one counts as the average of all measured so far, which only
 * drifts slowly as the cache fills. Keyed by index: an edit that shifts indexes is corrected as items are re-measured.
 */
internal class ListSizeEstimator {
    private val sizes = HashMap<Int, Int>()
    private var totalSizeOfMeasured = 0L
    private var itemCount = 0

    /** Records [size] (item plus its spacing) for the item at [index]. */
    fun observe(index: Int, size: Int) {
        val previous = sizes.put(index, size)
        totalSizeOfMeasured += size - (previous ?: 0)
    }

    /** Sets the number of items; sizes of items beyond it are forgotten. */
    fun setItemCount(count: Int) {
        if (count < itemCount) {
            for (index in sizes.keys.filter { it >= count }) totalSizeOfMeasured -= sizes.remove(index) ?: 0
        }
        itemCount = count
    }

    /** Forgets everything (the width changed, so the heights did). */
    fun clear() {
        sizes.clear()
        totalSizeOfMeasured = 0
    }

    private fun average(): Float = if (sizes.isEmpty()) 0f else totalSizeOfMeasured.toFloat() / sizes.size

    private fun sizeOf(index: Int): Float = sizes[index]?.toFloat() ?: average()

    /** Total size of all items. */
    fun totalSize(): Float = totalSizeOfMeasured + (itemCount - sizes.size).coerceAtLeast(0) * average()

    /** Size of everything before the item at [index]. */
    fun offsetBefore(index: Int): Float {
        var measuredBefore = 0
        var measuredSize = 0L
        for ((measuredIndex, size) in sizes) if (measuredIndex < index) {
            measuredBefore++
            measuredSize += size
        }
        return measuredSize + (index - measuredBefore).coerceAtLeast(0) * average()
    }

    /** The item containing [offset] (from the list's start) and how far into it that is. */
    fun itemAt(offset: Float): Pair<Int, Int> {
        var remaining = offset.coerceAtLeast(0f)
        for (index in 0 until itemCount) {
            val size = sizeOf(index)
            if (remaining < size || index == itemCount - 1) return index to remaining.toInt()
            remaining -= size
        }
        return 0 to 0
    }

    /** Feeds the currently composed items of [listState] into the cache. */
    fun observe(listState: LazyListState) {
        val info = listState.layoutInfo
        setItemCount(info.totalItemsCount)
        for (item in info.visibleItemsInfo) observe(item.index, item.size + info.mainAxisItemSpacing)
    }
}
