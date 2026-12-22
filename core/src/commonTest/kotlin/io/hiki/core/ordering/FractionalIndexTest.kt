package io.hiki.core.ordering

import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.model.blockOrder
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class FractionalIndexTest {
    private fun between(before: String?, after: String?): String =
        FractionalIndex.between(before?.let(::FractionalIndex), after?.let(::FractionalIndex)).key

    @Test
    fun referenceValues() {
        // Expected values from the reference implementation (rocicorp/fractional-indexing).
        assertEquals("a0", between(null, null))
        assertEquals("a1", between("a0", null))
        assertEquals("a2", between("a1", null))
        assertEquals("Zz", between(null, "a0"))
        assertEquals("a0V", between("a0", "a1"))
        assertEquals("a1V", between("a1", "a2"))
        assertEquals("a0l", between("a0V", "a1"))
        assertEquals("b00", between("az", null))
        assertEquals("Zy", between(null, "Zz"))
        assertEquals("a1", between("a0", "a2"))
    }

    @Test
    fun invalidKeysAreRejected() {
        assertFailsWith<IllegalArgumentException> { FractionalIndex("") }
        assertFailsWith<IllegalArgumentException> { FractionalIndex("a00") }
        assertFailsWith<IllegalArgumentException> { FractionalIndex("a") }
        assertFailsWith<IllegalArgumentException> { FractionalIndex("a0!") }
        assertFailsWith<IllegalArgumentException> { between("a1", "a0") }
    }

    @Test
    fun repeatedInsertsStayOrdered() {
        val random = Random(42)
        val keys = mutableListOf(FractionalIndex.between(null, null))
        repeat(2000) {
            val insertAt = random.nextInt(keys.size + 1)
            val newKey = FractionalIndex.between(keys.getOrNull(insertAt - 1), keys.getOrNull(insertAt))
            keys.add(insertAt, newKey)
        }
        assertEquals(keys.sorted(), keys)
        assertEquals(keys.size, keys.toSet().size)
    }

    @Test
    fun appendingManyKeysStaysShort() {
        val keys = FractionalIndex.nBetween(null, null, 10_000)
        assertEquals(keys.sorted(), keys)
        assertTrue(keys.last().key.length <= 4, "last key was ${keys.last().key}")
    }

    @Test
    fun nBetweenFillsGap() {
        val before = FractionalIndex("a0")
        val after = FractionalIndex("a1")
        val keys = FractionalIndex.nBetween(before, after, 50)
        assertEquals(50, keys.size)
        assertEquals(keys.sorted(), keys)
        assertTrue(keys.first() > before && keys.last() < after)
    }

    @Test
    fun tiesBrokenById() {
        val pageId = PageId("0193a5c4-7e2b-7c3d-8e4f-123456789abc")
        val position = FractionalIndex("a0")
        val second = Block(BlockId("b"), pageId, position, "second")
        val first = Block(BlockId("a"), pageId, position, "first")
        assertEquals(listOf(first, second), listOf(second, first).sortedWith(blockOrder))
    }
}
