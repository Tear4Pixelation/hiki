package io.hiki.core.operations

import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.operations.OperationFixtures.Companion.page
import io.hiki.core.operations.OperationFixtures.Companion.position
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class TreeValidationTest {
    private val fixtures = OperationFixtures()

    /** A chain of [length] pages, each the child of the previous one; the first is top-level. */
    private fun chain(length: Int): List<Page> {
        val pages = ArrayList<Page>(length)
        var parentId: PageId? = null
        repeat(length) {
            val created = page(fixtures.pageId(), parentId)
            pages.add(created)
            parentId = created.id
        }
        return pages
    }

    private suspend fun reasonOf(view: StateView, change: Change): RejectionReason =
        assertIs<ApplyResult.Rejected>(applyOperation(view, fixtures.operation(change), ApplyContext.Local)).reason

    @Test
    fun movingAPageUnderItsOwnDescendantIsACycle() = runTest {
        val pages = chain(5)
        val view = InMemoryStateView(pages)
        assertEquals(RejectionReason.Cycle, reasonOf(view, Change.PageMove(pages[1].id, pages[4].id, position("a0"))))
        assertEquals(RejectionReason.Cycle, reasonOf(view, Change.PageMove(pages[0].id, pages[1].id, position("a0"))))
        assertEquals(RejectionReason.Cycle, reasonOf(view, Change.PageRestore(pages[2].id, pages[3].id, position("a0"))))
        // Moving down into a sibling subtree is fine.
        view.applyOrFail(fixtures.operation(Change.PageMove(pages[4].id, pages[0].id, position("a1"))))
    }

    @Test
    fun aCycleCreatedEarlierInTheSameOperationIsSeen() = runTest {
        val first = page(fixtures.pageId(), key = "a0")
        val second = page(fixtures.pageId(), key = "a1")
        val view = InMemoryStateView(listOf(first, second))
        val result = applyOperation(
            view,
            fixtures.operation(
                Change.PageMove(second.id, first.id, position("a0")),
                Change.PageMove(first.id, second.id, position("a0")),
            ),
            ApplyContext.Local,
        )
        val rejected = assertIs<ApplyResult.Rejected>(result)
        assertEquals(RejectionReason.Cycle, rejected.reason)
        assertEquals(1, rejected.changeIndex)
    }

    @Test
    fun depthLimitOnCreate() = runTest {
        val pages = chain(OperationLimits.MAX_TREE_DEPTH)
        val view = InMemoryStateView(pages)
        val deepest = pages.last().id
        assertEquals(
            RejectionReason.TreeTooDeep,
            reasonOf(view, Change.PageCreate(fixtures.pageId(), deepest, position("a0"), "too deep")),
        )
        view.applyOrFail(fixtures.operation(Change.PageCreate(fixtures.pageId(), pages[254].id, position("a1"), "fits")))
    }

    @Test
    fun depthLimitCountsTheMovedSubtree() = runTest {
        val deepChain = chain(200)
        val subtree = chain(60)
        val view = InMemoryStateView(deepChain + subtree)
        // 200 levels + a 60-level subtree = 260 > 256.
        assertEquals(
            RejectionReason.TreeTooDeep,
            reasonOf(view, Change.PageMove(subtree.first().id, deepChain.last().id, position("a0"))),
        )
        // Under level 196 it reaches exactly 256.
        view.applyOrFail(fixtures.operation(Change.PageMove(subtree.first().id, deepChain[195].id, position("a0"))))
    }

    @Test
    fun forcedUndoDropsAMoveBackThatWouldNowBeACycle() = runTest {
        val parent = page(fixtures.pageId(), key = "a0")
        val child = page(fixtures.pageId(), parent.id, key = "a0")
        val view = InMemoryStateView(listOf(parent, child))
        // Locally: move child to the top level.
        val applied = view.applyOrFail(fixtures.operation(Change.PageMove(child.id, null, position("a1"))))
        // Elsewhere: parent moves under child.
        view.applyOrFail(fixtures.operation(Change.PageMove(parent.id, child.id, position("a0"))))
        // The precondition (child still at top level, a1) holds, but moving child back under parent is a cycle.
        val conflicted = assertIs<UndoPlan.Conflicted>(planUndo(applied.inverse, view, force = false))
        assertEquals(ConflictAspect.NotApplicable, conflicted.conflicts.single().aspect)
        assertEquals(UndoPlan.NothingApplicable, planUndo(applied.inverse, view, force = true))
    }
}
