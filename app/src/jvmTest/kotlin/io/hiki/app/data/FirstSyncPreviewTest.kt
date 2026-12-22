package io.hiki.app.data

import io.hiki.app.sidebar.SidebarNode
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import io.hiki.storage.HikiStore
import io.hiki.storage.SqliteHikiStore
import io.hiki.storage.openDesktopStore
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * docs/web-load-perf.md P2: a never-opened workspace's staged pages show in the sidebar while its first feed streams,
 * read only, only ever growing, and the live tree replaces them in one step.
 */
class FirstSyncPreviewTest {
    private val dataDirectory: File = Files.createTempDirectory("hiki-app-test").toFile()
    private val openStores = ArrayList<HikiStore>()

    @AfterTest
    fun deleteDataDirectory() {
        runBlocking { openStores.forEach { store -> runCatching { store.close() } } }
        dataDirectory.deleteRecursively()
    }

    private suspend fun openStore(): HikiStore = openDesktopStore(dataDirectory).also(openStores::add)

    private fun outline(nodes: List<SidebarNode>): String = nodes.joinToString(", ") { node ->
        if (node.children.isEmpty()) node.title else "${node.title}[${outline(node.children)}]"
    }

    /** Real page ids (the writer validates them) behind short test names. */
    private val ids = HashMap<String, PageId>()

    private fun idOf(name: String): PageId = ids.getOrPut(name) { PageId.generate() }

    private fun page(id: String, title: String, position: String, parent: String? = null) =
        Page(idOf(id), parent?.let(::idOf), FractionalIndex(position), title)

    @Test
    fun stagedPagesShowAsTheyArriveAndTheLiveTreeReplacesThem() = runTest {
        val store = openStore()
        val adapter = StorePageTreeStore.open(store, LocalPinnedPages(InMemoryKeyValueStorage()), backgroundScope)
        assertEquals("", outline(adapter.tree.value))

        // A child before its parent: hidden until the parent arrives (never shown at the top level, then moved).
        adapter.addFirstSyncPreview(listOf(page("b", "B", "a1"), page("c", "C", "a0", parent = "z")))
        assertEquals("B", outline(adapter.tree.value))
        assertTrue(adapter.showsFirstSyncPreview)
        adapter.addFirstSyncPreview(listOf(page("z", "Z", "a2"), page("a", "A", "a0")))
        assertEquals("A, B, Z[C]", outline(adapter.tree.value))
        // An empty batch (or a repeated one) changes nothing: rows only ever join.
        adapter.addFirstSyncPreview(emptyList())
        adapter.addFirstSyncPreview(listOf(page("b", "B", "a1")))
        assertEquals("A, B, Z[C]", outline(adapter.tree.value))

        // Read only: nothing can be created over the preview, and actions on its rows find no page.
        assertNull(adapter.createPage(null))
        adapter.rename(io.hiki.app.sidebar.PageId(idOf("a").value), "Renamed")
        assertEquals("A, B, Z[C]", outline(adapter.tree.value))
        assertTrue(adapter.pages.isEmpty())

        // The feed is integrated (here: the same pages committed), then the live tree takes over in one step.
        val committed = store.writer.submit(
            listOf(
                Change.PageCreate(idOf("a"), null, FractionalIndex("a0"), "A"),
                Change.PageCreate(idOf("b"), null, FractionalIndex("a1"), "B"),
                Change.PageCreate(idOf("z"), null, FractionalIndex("a2"), "Z"),
                Change.PageCreate(idOf("c"), idOf("z"), FractionalIndex("a0"), "C"),
            ),
        )
        assertTrue(committed is io.hiki.storage.SubmitResult.Committed, committed.toString())
        adapter.endFirstSyncPreview()
        assertFalse(adapter.showsFirstSyncPreview)
        assertEquals("A, B, Z[C]", outline(adapter.tree.value))
        // Once pages are live, a late preview batch is ignored.
        adapter.addFirstSyncPreview(listOf(page("x", "Stale", "a9")))
        assertEquals("A, B, Z[C]", outline(adapter.tree.value))
    }

    @Test
    fun stagedPagesAreReadIncrementallyWithoutTouchingTheLiveTables() = runTest {
        val store = openStore() as SqliteHikiStore
        val sync = store.syncStorage
        sync.clearStagedFeed()
        sync.stageFeedRows(listOf(page("a", "A", "a0"), page("b", "B", "a1")))
        val (first, firstRowId) = sync.stagedPagesAfter(0)
        assertEquals(listOf("A", "B"), first.map { it.title })
        sync.stageFeedRows(listOf(page("c", "C", "a2")))
        val (second, secondRowId) = sync.stagedPagesAfter(firstRowId)
        assertEquals(listOf("C"), second.map { it.title })
        assertTrue(secondRowId > firstRowId)
        assertTrue(store.loadAllPages().isEmpty(), "staged pages are not live")
        sync.clearStagedFeed()
    }
}
