package io.hiki.app.platform

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ListSizeEstimatorTest {
    // Text, math, tall images and short callouts mixed.
    private val heights = List(200) { index -> listOf(40, 90, 480, 30, 320, 60)[index % 6] }
    private val viewport = 800

    @Test
    fun thumbSizeStaysWithinBoundWhileScrollingThroughUnevenBlocks() {
        val estimator = ListSizeEstimator()
        estimator.setItemCount(heights.size)
        var previousThumb: Float? = null
        var largestJump = 0f
        var previousNaive: Float? = null
        var largestNaiveJump = 0f
        var scroll = 0
        val trueTotal = heights.sum()
        while (scroll < trueTotal - viewport) {
            var top = 0
            val visible = ArrayList<Int>()
            for ((index, height) in heights.withIndex()) {
                if (top + height > scroll && top < scroll + viewport) {
                    estimator.observe(index, height)
                    visible += height
                }
                top += height
            }
            // What Compose's default adapter does: every item is the average of the visible ones.
            val naiveThumb = viewport / (heights.size * visible.average().toFloat())
            previousNaive?.let { largestNaiveJump = maxOf(largestNaiveJump, abs(naiveThumb - it) / it) }
            val thumb = viewport / estimator.totalSize()
            previousThumb?.let { largestJump = maxOf(largestJump, abs(thumb - it) / it) }
            // Only compare once enough has been seen for the estimate to be meaningful.
            if (scroll > viewport * 3) {
                previousThumb = thumb
                previousNaive = naiveThumb
            }
            scroll += 25
        }
        assertTrue(largestJump < 0.08f, "thumb size jumped by $largestJump between scroll steps")
        assertTrue(largestJump * 3 < largestNaiveJump, "no steadier than the per-view average ($largestJump vs $largestNaiveJump)")
    }

    @Test
    fun measuredItemsKeepTheirSizeAndOffsetsAddUp() {
        val estimator = ListSizeEstimator()
        estimator.setItemCount(4)
        estimator.observe(0, 100)
        estimator.observe(1, 300)
        assertEquals(400f, estimator.offsetBefore(2))
        assertEquals(100f, estimator.offsetBefore(1))
        // Two unseen items count as the average (200) each.
        assertEquals(800f, estimator.totalSize())
        assertEquals(1 to 50, estimator.itemAt(150f))
    }

    @Test
    fun removingItemsForgetsTheirSizes() {
        val estimator = ListSizeEstimator()
        estimator.setItemCount(3)
        estimator.observe(0, 10)
        estimator.observe(2, 50)
        estimator.setItemCount(2)
        assertEquals(20f, estimator.totalSize())
    }
}
