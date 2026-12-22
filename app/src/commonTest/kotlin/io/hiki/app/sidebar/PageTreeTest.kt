package io.hiki.app.sidebar

import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Tree edits, the in-memory store and the controller's page actions. */
class PageTreeTest {
    private fun ids(tree: List<SidebarNode>): List<String> = buildList {
        fun visit(nodes: List<SidebarNode>) {
            for (child in nodes) {
                add(child.id.value)
                visit(child.children)
            }
        }
        visit(tree)
    }

    @Test
    fun pathAndPosition() = runTest {
        assertEquals(listOf("a", "b", "c"), PageTreeEdits.pathTo(sampleTree, PageId("c")).map { it.id.value })
        assertEquals(TreePosition(PageId("a"), 1), PageTreeEdits.positionOf(sampleTree, PageId("d")))
        assertEquals(TreePosition(null, 1), PageTreeEdits.positionOf(sampleTree, PageId("e")))
        assertNull(PageTreeEdits.positionOf(sampleTree, PageId("missing")))
    }

    @Test
    fun moveRefusesCyclesAndMissingTargets() = runTest {
        assertSame(sampleTree, PageTreeEdits.move(sampleTree, PageId("a"), PageId("c")))
        assertSame(sampleTree, PageTreeEdits.move(sampleTree, PageId("a"), PageId("a")))
        assertSame(sampleTree, PageTreeEdits.move(sampleTree, PageId("a"), PageId("missing")))
        val moved = PageTreeEdits.move(sampleTree, PageId("c"), null)
        assertEquals(listOf("a", "b", "d", "e", "c"), ids(moved))
    }

    @Test
    fun trashAndRestoreKeepsPosition() = runTest {
        val store = InMemoryPageTreeStore(sampleTree)
        assertTrue(store.moveToTrash(PageId("b")))
        assertEquals(listOf("a", "d", "e"), ids(store.tree.value))
        assertTrue(store.restoreFromTrash(PageId("b")))
        assertEquals(sampleTree, store.tree.value)
        assertTrue(store.trash.value.isEmpty())
    }

    @Test
    fun fabCreatesSiblingAfterCurrentPage() = runTest {
        val store = InMemoryPageTreeStore(sampleTree)
        val controller = SidebarController(store, InMemorySidebarLocalSettings(), initialPageId = PageId("b"), scope = this)
        controller.newPageNextToCurrent()
        advanceUntilIdle()
        val created = assertNotNull(controller.currentPageId.value)
        assertEquals(TreePosition(PageId("a"), 1), PageTreeEdits.positionOf(store.tree.value, created))
    }

    @Test
    fun fabWithoutCurrentPageCreatesTopLevelPage() = runTest {
        val store = InMemoryPageTreeStore(sampleTree)
        val controller = SidebarController(store, InMemorySidebarLocalSettings(), initialPageId = null, scope = this)
        controller.newPageNextToCurrent()
        advanceUntilIdle()
        val created = assertNotNull(controller.currentPageId.value)
        assertEquals(TreePosition(null, 2), PageTreeEdits.positionOf(store.tree.value, created))
    }

    @Test
    fun addSubpageOpensChildWithoutExpandingParent() = runTest {
        val settings = InMemorySidebarLocalSettings()
        val store = InMemoryPageTreeStore(sampleTree)
        val controller = SidebarController(store, settings, initialPageId = null, scope = this)
        controller.addSubpage(PageId("e"))
        advanceUntilIdle()
        val created = assertNotNull(controller.currentPageId.value)
        // The revealed path shows the new page; the parent is not expanded (roadmap "Dont Force Expand on Subpage Open").
        assertTrue(PageId("e") !in settings.expandedPageIds.value)
        assertEquals(TreePosition(PageId("e"), 0), PageTreeEdits.positionOf(store.tree.value, created))
        controller.newTopLevelPage()
        advanceUntilIdle()
        assertNotEquals(controller.currentPageId.value, created)
    }

    @Test
    fun deletingAncestorOfCurrentPageOpensItsParent() = runTest {
        val store = InMemoryPageTreeStore(sampleTree)
        val controller = SidebarController(store, InMemorySidebarLocalSettings(), initialPageId = PageId("c"), scope = this)
        assertTrue(controller.delete(PageId("b")))
        assertEquals(PageId("a"), controller.currentPageId.value)
        controller.undo()
        assertEquals(sampleTree, store.tree.value)
    }

    @Test
    fun renameTrimsAndFallsBackToUntitled() = runTest {
        val store = InMemoryPageTreeStore(sampleTree)
        val controller = SidebarController(store, InMemorySidebarLocalSettings(), initialPageId = null, scope = this)
        controller.rename(PageId("e"), "  Notes  ")
        advanceUntilIdle()
        assertEquals("Notes", PageTreeEdits.find(store.tree.value, PageId("e"))?.title)
        controller.rename(PageId("e"), "   ")
        advanceUntilIdle()
        assertEquals(InMemoryPageTreeStore.UNTITLED, PageTreeEdits.find(store.tree.value, PageId("e"))?.title)
    }

    @Test
    fun pinUnpinAndToggleExpanded() = runTest {
        val settings = InMemorySidebarLocalSettings()
        val store = InMemoryPageTreeStore(sampleTree)
        val controller = SidebarController(store, settings, initialPageId = null, scope = this)
        controller.pin(PageId("d"))
        controller.pin(PageId("d"))
        assertEquals(listOf(PageId("d")), store.pinnedPageIds.value)
        controller.unpin(PageId("d"))
        assertEquals(emptyList(), store.pinnedPageIds.value)
        controller.toggleExpanded(PageId("a"))
        assertEquals(setOf(PageId("a")), settings.expandedPageIds.value)
        controller.toggleExpanded(PageId("a"))
        assertEquals(emptySet(), settings.expandedPageIds.value)
    }
}
