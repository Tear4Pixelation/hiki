package io.hiki.core.operations

import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.model.pageOrder
import io.hiki.core.operations.OperationFixtures.Companion.page
import io.hiki.core.ordering.FractionalIndex
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PageTreeEditsTest {
    private val fixtures = OperationFixtures()
    private val parent = page(fixtures.pageId(), key = "a0", title = "Parent")
    private val before = page(fixtures.pageId(), parent.id, key = "a0", title = "Before")
    private val doomed = page(fixtures.pageId(), parent.id, key = "a1", title = "Doomed")
    private val after = page(fixtures.pageId(), parent.id, key = "a2", title = "After")
    private val childOne = page(fixtures.pageId(), doomed.id, key = "a0", title = "Child one")
    private val childTwo = page(fixtures.pageId(), doomed.id, key = "a1", title = "Child two")
    private val childThree = page(fixtures.pageId(), doomed.id, key = "a2", title = "Child three")
    private val trashedChild = page(fixtures.pageId(), doomed.id, key = "a3", title = "Trashed", deleted = true)
    private val grandchild = page(fixtures.pageId(), childTwo.id, key = "a0", title = "Grandchild")

    private fun tree() = InMemoryStateView(
        listOf(parent, before, doomed, after, childOne, childTwo, childThree, trashedChild, grandchild),
    )

    private suspend fun visibleChildTitles(view: InMemoryStateView, parentId: PageId?): List<String> =
        view.childPages(parentId).filter { !it.deleted }.sortedWith(pageOrder).map(Page::title)

    @Test
    fun flattenKeepsOrderInThePlaceOfTheDeletedPage() = runTest {
        val view = tree()
        val operations = PageTreeEdits.deletePage(view, doomed.id, PageDeleteMode.Flatten)
        assertEquals(1, operations.size)
        val changes = operations.single()
        assertEquals(4, changes.size, "three moves and one delete")
        assertEquals(Change.PageDelete(doomed.id), changes.last())
        view.applyOrFail(fixtures.operation(changes))

        assertEquals(
            listOf("Before", "Child one", "Child two", "Child three", "After"),
            visibleChildTitles(view, parent.id),
        )
        assertTrue(view.page(doomed.id)!!.deleted)
        assertEquals(childTwo.id, view.page(grandchild.id)!!.parentId, "grandchildren stay with their parent")
        assertEquals(doomed.id, view.page(trashedChild.id)!!.parentId, "a subpage already in the trash stays there")
        assertTrue(Trash.isPageVisible(view, grandchild.id))
    }

    @Test
    fun undoOfFlattenRestoresTheTreeExactly() = runTest {
        val view = tree()
        val original = view.snapshot()
        val applied = view.applyOrFail(fixtures.operation(PageTreeEdits.flatten(view, doomed.id).single()))
        val undoManager = UndoManager()
        undoManager.recordLocal(UndoScope.Workspace, SubmittedOperation(fixtures.operationId(), applied.inverse), UndoGrouping.Separate)
        val outcome = undoManager.undo(UndoScope.Workspace, view) { changes ->
            val operation = fixtures.operation(changes)
            SubmittedOperation(operation.operationId, view.applyOrFail(operation).inverse)
        }
        assertTrue(outcome is UndoOutcome.Done)
        assertEquals(logicalState(original, original), logicalState(view.snapshot(), original))
    }

    @Test
    fun flattenOfTheLastSiblingAndAtTopLevel() = runTest {
        val top = page(fixtures.pageId(), key = "a0", title = "Top")
        val lastTop = page(fixtures.pageId(), key = "a1", title = "Last")
        val childA = page(fixtures.pageId(), lastTop.id, key = "a0", title = "A")
        val childB = page(fixtures.pageId(), lastTop.id, key = "a1", title = "B")
        val view = InMemoryStateView(listOf(top, lastTop, childA, childB))
        view.applyOrFail(fixtures.operation(PageTreeEdits.flatten(view, lastTop.id).single()))
        assertEquals(listOf("Top", "A", "B"), visibleChildTitles(view, null))
    }

    @Test
    fun flattenWithSiblingsSharingAPosition() = runTest {
        // Concurrent inserts can leave equal positions; children must still land after the deleted page.
        val sharedKeyDoomed = page(PageId(OperationFixtures.uuid(0x100)), key = "a1", title = "Doomed")
        val sharedKeyNeighbour = page(PageId(OperationFixtures.uuid(0x200)), key = "a1", title = "Neighbour")
        val next = page(fixtures.pageId(), key = "a2", title = "Next")
        val child = page(fixtures.pageId(), sharedKeyDoomed.id, key = "a0", title = "Child")
        val view = InMemoryStateView(listOf(sharedKeyDoomed, sharedKeyNeighbour, next, child))
        view.applyOrFail(fixtures.operation(PageTreeEdits.flatten(view, sharedKeyDoomed.id).single()))
        val titles = visibleChildTitles(view, null)
        assertTrue(titles.indexOf("Child") < titles.indexOf("Next"), "$titles")
    }

    @Test
    fun flattenWithManySubpagesIsChunked() = runTest {
        val bigParent = page(fixtures.pageId(), key = "a0", title = "Big")
        val positions = FractionalIndex.nBetween(null, null, 600)
        val children = positions.mapIndexed { index, position ->
            Page(fixtures.pageId(), bigParent.id, position, "Child $index")
        }
        val view = InMemoryStateView(listOf(bigParent) + children)
        val operations = PageTreeEdits.flatten(view, bigParent.id)
        assertEquals(listOf(500, 101), operations.map { it.size })
        for (changes in operations) view.applyOrFail(fixtures.operation(changes))
        assertEquals(children.map { it.title }, visibleChildTitles(view, null))
    }

    @Test
    fun deleteWithSubpagesMarksOnlyThePage() = runTest {
        val view = tree()
        assertTrue(PageTreeEdits.hasSubpagesToAskAbout(view, doomed.id))
        assertFalse(PageTreeEdits.hasSubpagesToAskAbout(view, after.id))
        val changes = PageTreeEdits.deletePage(view, doomed.id, PageDeleteMode.WithSubpages).single()
        assertEquals(listOf<Change>(Change.PageDelete(doomed.id)), changes)
        view.applyOrFail(fixtures.operation(changes))
        assertFalse(view.page(childOne.id)!!.deleted, "subpages are not marked")
        assertFalse(Trash.isPageVisible(view, childOne.id), "but hidden with their ancestor")
        assertFalse(Trash.isPageVisible(view, grandchild.id))
    }

    @Test
    fun restoreIsInPlaceUnlessAnAncestorIsInTheTrash() = runTest {
        val view = tree()
        view.applyOrFail(fixtures.operation(Change.PageDelete(childTwo.id)))
        assertEquals(Change.PageRestore(childTwo.id), PageTreeEdits.restorePage(view, childTwo.id))
        view.applyOrFail(fixtures.operation(Change.PageDelete(doomed.id)))
        val toTopLevel = PageTreeEdits.restorePage(view, childTwo.id)
        assertEquals(null, toTopLevel.parentId)
        assertTrue(toTopLevel.position!! > parent.position, "after the last top-level page")
        view.applyOrFail(fixtures.operation(toTopLevel))
        assertTrue(Trash.isPageVisible(view, childTwo.id))
        assertTrue(Trash.isPageVisible(view, grandchild.id), "its subtree comes back with it")
    }
}
