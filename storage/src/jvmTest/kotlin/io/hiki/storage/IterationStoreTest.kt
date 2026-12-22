package io.hiki.storage

import io.hiki.core.comments.CommentAuthorRef
import io.hiki.core.iterations.IterationId
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.model.newUuidV7
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Iterations on the device (docs/iterations.md §7.4): a saved iteration is readable through the store's own state view
 * (the one the app uses, not only a fresh SqlStateView), waits uncaptured until the server fills it in, and the
 * snapshot cache keeps what was fetched, LRU within its budget.
 */
class IterationStoreTest {
    private val directory = newTestDirectory()

    @AfterTest
    fun deleteDirectory() {
        directory.deleteRecursively()
    }

    @Test
    fun theStoresStateViewListsIterations() = runTest {
        val store = openTestStore(directory)
        val page = PageId.generate()
        store.commit(listOf(Change.PageCreate(page, null, FractionalIndex("a0"), "Plans"), Change.BlockCreate(BlockId.generate(), page, FractionalIndex("a0"), "Text")))
        val id = IterationId(newUuidV7())
        store.commit(listOf(Change.PageSaveIteration(page, id, "First draft", CommentAuthorRef.Person("local"))))

        // The store's own view (LockedStateView) must answer like the SQL view, not with the interface's empty defaults.
        val row = assertNotNull(store.stateView.pageIteration(id))
        assertEquals("First draft", row.message)
        assertFalse(row.captured, "waiting until the server captures it")
        assertEquals(listOf(id), store.stateView.pageIterationsOfPage(page).map { it.id })
        assertNull(store.stateView.pageIteration(IterationId(newUuidV7())))
        store.close()
    }

    @Test
    fun theSnapshotCacheKeepsTheNewestWithinItsBudget() = runTest {
        val store = openTestStore(directory)
        val page = PageId.generate()
        val text = "x".repeat(400)
        store.cacheIteration("a", page, "hash-a", text, now = 1, maxBytes = 1_000)
        store.cacheIteration("b", page, "hash-b", text, now = 2, maxBytes = 1_000)
        assertEquals(text, store.cachedIteration("a", "hash-a", now = 3), "a used again: b is now the oldest")
        store.cacheIteration("c", page, "hash-c", text, now = 4, maxBytes = 1_000)
        assertEquals(setOf("a", "c"), store.cachedIterationIds(page))
        assertNull(store.cachedIteration("a", "another-hash", now = 5), "a different manifest is a miss")
        store.close()
    }
}
