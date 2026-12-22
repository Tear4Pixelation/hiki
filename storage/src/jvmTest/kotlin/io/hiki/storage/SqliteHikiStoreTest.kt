package io.hiki.storage

import io.hiki.core.model.BlockId
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class SqliteHikiStoreTest {
    private val dataDirectory = newTestDirectory()

    @AfterTest
    fun deleteDataDirectory() {
        dataDirectory.deleteRecursively()
    }

    private val pageId = PageId.generate()

    private fun createPageAndBlocks(vararg texts: String): List<Change> {
        val positions = FractionalIndex.nBetween(null, null, texts.size)
        val blocks = texts.mapIndexed { index, text -> Change.BlockCreate(BlockId.generate(), pageId, positions[index], text) }
        return listOf(Change.PageCreate(pageId, null, FractionalIndex("a0"), "Page")) + blocks
    }

    @Test
    fun aPreloadedTreeAnswersOnceAndNotAfterAWrite() = runTest {
        val store = openTestStore(dataDirectory)
        store.commit(createPageAndBlocks("one", "two"))
        val pages = store.loadAllPages()
        val blocks = store.loadBlocks(pageId)
        // docs/web-load-perf.md P7: read ahead, then handed out from memory (the same values) once each.
        store.preloadTree(firstPageId = null)
        assertEquals(pages, store.loadAllPages())
        assertEquals(blocks, store.loadBlocks(pageId))
        // A write before the session reads drops what was read ahead: the reads see the database.
        store.preloadTree(firstPageId = pageId)
        val renamed = Change.PageRename(pageId, "Renamed")
        store.commit(listOf(renamed))
        assertEquals("Renamed", store.loadAllPages().single().title)
        assertEquals(blocks, store.loadBlocks(pageId))
        store.close()
    }

    @Test
    fun dataSurvivesReopen() = runTest {
        val firstSession = openTestStore(dataDirectory)
        val deviceId = firstSession.deviceId
        firstSession.commit(createPageAndBlocks("# Title", "first **block**", "second"))
        val saved = firstSession.loadBlocks(pageId)
        firstSession.close()

        val secondSession = openTestStore(dataDirectory)
        assertEquals(listOf(Page(pageId, null, FractionalIndex("a0"), "Page")), secondSession.loadAllPages())
        assertEquals(saved, secondSession.loadBlocks(pageId))
        assertEquals(listOf("# Title", "first **block**", "second"), saved.map { it.text })
        assertEquals(deviceId, secondSession.deviceId)
        assertEquals(1, secondSession.pendingOperationCount())
        secondSession.close()
    }

    @Test
    fun deletedBlocksAreHiddenAndOrderFollowsPosition() = runTest {
        val store = openTestStore(dataDirectory)
        store.commit(createPageAndBlocks("one", "two", "three"))
        val middle = store.loadBlocks(pageId)[1]
        store.commit(listOf(Change.BlockDelete(middle.id)))
        assertEquals(listOf("one", "three"), store.loadBlocks(pageId).map { it.text })
        store.close()
    }

    @Test
    fun reopeningDoesNotRerunMigrations() = runTest {
        openTestStore(dataDirectory).close()
        // A second open would fail with "table pages already exists" if migrations ran again.
        val store = openTestStore(dataDirectory)
        assertEquals(emptyList(), store.loadAllPages())
        store.close()
    }
}
