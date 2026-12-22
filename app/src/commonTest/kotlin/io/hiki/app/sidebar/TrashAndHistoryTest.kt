package io.hiki.app.sidebar

import io.hiki.core.operations.OperationLimits
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Flatten, trash, restore and the undo/redo history (with conflicts) of the in-memory store. */
class TrashAndHistoryTest {
    private fun page(id: String, vararg children: SidebarNode) =
        SidebarNode(PageId(id), title = id.replaceFirstChar { it.uppercase() }, iconKey = null, children = children.toList())

    // root ─┬─ before
    //       ├─ design ─┬─ colors ── swatches
    //       │          ├─ type
    //       │          └─ icons
    //       └─ after
    // other
    private val tree = listOf(
        page(
            "root",
            page("before"),
            page("design", page("colors", page("swatches")), page("type"), page("icons")),
            page("after"),
        ),
        page("other"),
    )

    private var clockMillis = 1_000_000L

    private fun newStore() = InMemoryPageTreeStore(tree, nowEpochMillis = { clockMillis })

    private fun idsUnder(nodes: List<SidebarNode>, parentId: String?): List<String> {
        val siblings = if (parentId == null) nodes else PageTreeEdits.find(nodes, PageId(parentId))!!.children
        return siblings.map { it.id.value }
    }

    @Test
    fun flattenMovesChildrenIntoThePagesPlaceInOrder() = runTest {
        val store = newStore()
        assertTrue(store.moveToTrash(PageId("design"), DeleteMode.Flatten))
        assertEquals(listOf("before", "colors", "type", "icons", "after"), idsUnder(store.tree.value, "root"))
        // The grandchild stays with its parent.
        assertEquals(listOf("swatches"), idsUnder(store.tree.value, "colors"))
        val entry = store.trash.value.single()
        assertEquals(PageId("design"), entry.node.id)
        assertEquals(0, entry.subpageCount)
        assertEquals(TreePosition(PageId("root"), 1), entry.originalPosition)
    }

    @Test
    fun undoAndRedoOfFlattenAreExact() = runTest {
        val store = newStore()
        store.moveToTrash(PageId("design"), DeleteMode.Flatten)
        val flattened = store.tree.value
        assertIs<HistoryOutcome.Applied>(store.undo())
        assertEquals(tree, store.tree.value)
        assertTrue(store.trash.value.isEmpty())
        assertIs<HistoryOutcome.Applied>(store.redo())
        assertEquals(flattened, store.tree.value)
        assertIs<HistoryOutcome.Applied>(store.undo())
        assertEquals(tree, store.tree.value)
    }

    @Test
    fun flattenAtTopLevel() = runTest {
        val store = newStore()
        store.moveToTrash(PageId("root"), DeleteMode.Flatten)
        assertEquals(listOf("before", "design", "after", "other"), idsUnder(store.tree.value, null))
        store.undo()
        assertEquals(tree, store.tree.value)
    }

    @Test
    fun deleteWithSubpagesTrashesTheSubtreeAndUndoRestoresIt() = runTest {
        val store = newStore()
        assertTrue(store.moveToTrash(PageId("design"), DeleteMode.WithSubpages))
        assertEquals(listOf("before", "after"), idsUnder(store.tree.value, "root"))
        val entry = store.trash.value.single()
        assertEquals(4, entry.subpageCount)
        assertEquals(clockMillis, entry.deletedAtEpochMillis)
        store.undo()
        assertEquals(tree, store.tree.value)
        assertTrue(store.trash.value.isEmpty())
    }

    @Test
    fun restoreGoesBackToTheOriginalPositionAndIsUndoable() = runTest {
        val store = newStore()
        store.moveToTrash(PageId("design"))
        val entry = store.trash.value.single()
        assertTrue(store.restoreFromTrash(PageId("design")))
        assertEquals(tree, store.tree.value)
        store.undo()
        // Back in the trash with the same original position and deletion time.
        assertEquals(listOf(entry), store.trash.value)
    }

    @Test
    fun restoreWhoseParentIsInTheTrashNeedsTopLevel() = runTest {
        val store = newStore()
        store.moveToTrash(PageId("design"), DeleteMode.Flatten)
        clockMillis += 60_000
        store.moveToTrash(PageId("root"))
        // "design" was in "root", which is now in the trash.
        assertFalse(store.restoreFromTrash(PageId("design")))
        assertTrue(store.restoreFromTrash(PageId("design"), toTopLevel = true))
        assertEquals(listOf("other", "design"), idsUnder(store.tree.value, null))
        store.undo()
        assertEquals(TreePosition(PageId("root"), 1), store.trash.value.first { it.node.id == PageId("design") }.originalPosition)
        // Restoring "root" first makes the original position available again.
        store.restoreFromTrash(PageId("root"))
        assertTrue(store.restoreFromTrash(PageId("design")))
        assertEquals(listOf("before", "design", "colors", "type", "icons", "after"), idsUnder(store.tree.value, "root"))
    }

    @Test
    fun newChangeClearsRedo() = runTest {
        val store = newStore()
        store.rename(PageId("other"), "Elsewhere")
        store.undo()
        assertTrue(store.canRedo.value)
        store.createPage(parentId = null)
        assertFalse(store.canRedo.value)
        assertEquals(HistoryOutcome.Nothing, store.redo())
    }

    @Test
    fun remoteRenameMakesUndoConflictAndUndoAnywayIsRedoable() = runTest {
        val store = newStore()
        store.rename(PageId("design"), "Spec")
        assertTrue(store.simulateRemoteEdit(PageId("design")))
        assertEquals("Spec (remote)", PageTreeEdits.find(store.tree.value, PageId("design"))?.title)

        val outcome = assertIs<HistoryOutcome.Conflict>(store.undo())
        val change = outcome.conflict.changes.single()
        assertEquals(RemoteChange(PageId("design"), "Spec", ChangedAspect.Title, newTitle = "Spec (remote)"), change)
        assertEquals(HistoryDirection.Undo, outcome.conflict.direction)
        // Nothing applied; Cancel keeps the group, so undo reports the same conflict again.
        assertEquals("Spec (remote)", PageTreeEdits.find(store.tree.value, PageId("design"))?.title)
        assertIs<HistoryOutcome.Conflict>(store.undo())

        assertIs<HistoryOutcome.Applied>(store.applyAnyway(outcome.conflict))
        assertEquals("Design", PageTreeEdits.find(store.tree.value, PageId("design"))?.title)
        // Redo brings back what the forced undo overwrote.
        assertIs<HistoryOutcome.Applied>(store.redo())
        assertEquals("Spec (remote)", PageTreeEdits.find(store.tree.value, PageId("design"))?.title)
    }

    @Test
    fun remoteRenameOfATrashedPageConflictsWithUndoingTheDelete() = runTest {
        val store = newStore()
        store.moveToTrash(PageId("design"))
        store.simulateRemoteEdit(PageId("design"))
        val conflict = assertIs<HistoryOutcome.Conflict>(store.undo()).conflict
        assertEquals("Design (remote)", conflict.changes.single().newTitle)
        store.applyAnyway(conflict)
        assertEquals("Design (remote)", PageTreeEdits.find(store.tree.value, PageId("design"))?.title)
        assertEquals(listOf("before", "design", "after"), idsUnder(store.tree.value, "root"))
    }

    @Test
    fun staleConflictIsIgnored() = runTest {
        val store = newStore()
        store.rename(PageId("design"), "Spec")
        store.simulateRemoteEdit(PageId("design"))
        val conflict = assertIs<HistoryOutcome.Conflict>(store.undo()).conflict
        store.rename(PageId("other"), "Elsewhere")
        assertEquals(HistoryOutcome.Nothing, store.applyAnyway(conflict))
    }

    @Test
    fun undoOfCreateMovesTheOpenPageAwayFromIt() = runTest {
        val store = newStore()
        val controller = SidebarController(store, InMemorySidebarLocalSettings(), initialPageId = PageId("design"), scope = this)
        controller.addSubpage(PageId("design"))
        advanceUntilIdle()
        assertNotEquals(PageId("design"), controller.currentPageId.value)
        controller.undo()
        assertEquals(PageId("design"), controller.currentPageId.value)
        assertEquals(tree, store.tree.value)
    }

    @Test
    fun simulatedRemoteTitle() = runTest {
        assertEquals("Design (remote)", InMemoryPageTreeStore.simulatedRemoteTitle("Design"))
        assertEquals("Design (remote) (remote)", InMemoryPageTreeStore.simulatedRemoteTitle("Design (remote)"))
        val longest = InMemoryPageTreeStore.simulatedRemoteTitle("x".repeat(OperationLimits.MAX_TITLE_LENGTH))
        assertEquals(OperationLimits.MAX_TITLE_LENGTH, longest.length)
        assertTrue(longest.endsWith(" (remote)"))
    }

    /** The shortcut (no page given) renames the open page; nothing open, nothing happens. */
    @Test
    fun simulatedRemoteEditTargetsTheOpenPage() = runTest {
        val store = newStore()
        val controller = SidebarController(store, InMemorySidebarLocalSettings(), initialPageId = PageId("other"), scope = this)
        assertTrue(controller.simulateRemoteEdit(null))
        assertEquals("Other (remote)", PageTreeEdits.find(store.tree.value, PageId("other"))?.title)
        assertFalse(store.canUndo.value, "a remote edit is not in the undo history")
        val nothingOpen = SidebarController(store, InMemorySidebarLocalSettings(), initialPageId = null, scope = this)
        assertFalse(nothingOpen.simulateRemoteEdit(null))
    }
}
