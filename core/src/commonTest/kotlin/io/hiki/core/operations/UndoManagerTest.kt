package io.hiki.core.operations

import io.hiki.core.model.DeviceId
import io.hiki.core.model.EntityKind
import io.hiki.core.operations.OperationFixtures.Companion.RECEIVED_AT
import io.hiki.core.operations.OperationFixtures.Companion.block
import io.hiki.core.operations.OperationFixtures.Companion.page
import io.hiki.core.operations.OperationFixtures.Companion.position
import io.hiki.core.operations.OperationFixtures.Companion.uuid
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class UndoManagerTest {
    private val fixtures = OperationFixtures()
    private val pageId = fixtures.pageId()
    private val blockId = fixtures.blockId()
    private val otherBlockId = fixtures.blockId()
    private val view = InMemoryStateView(
        listOf(page(pageId, title = "Page")),
        listOf(block(blockId, pageId, key = "a0", text = "original"), block(otherBlockId, pageId, key = "a1", text = "other")),
    )
    private val pageScope = UndoScope.OnPage(pageId)
    private val undoManager = UndoManager()
    private val remoteDevice = DeviceId(uuid(0xEE))
    private var nextServerSequence = 100L

    /** Every change the manager submitted, in order. */
    private val submittedChanges = ArrayList<List<Change>>()

    private val submit: UndoSubmitter = { changes ->
        submittedChanges.add(changes)
        val operation = fixtures.operation(changes)
        val applied = view.applyOrFail(operation)
        SubmittedOperation(operation.operationId, applied.inverse)
    }

    /** A local edit, recorded in the undo history. */
    private suspend fun local(
        change: Change,
        grouping: UndoGrouping = UndoGrouping.Separate,
        scope: UndoScope = pageScope,
    ): SubmittedOperation {
        val operation = fixtures.operation(change)
        val applied = view.applyOrFail(operation)
        val submitted = SubmittedOperation(operation.operationId, applied.inverse)
        undoManager.recordLocal(scope, submitted, grouping)
        return submitted
    }

    /** An operation from another device, confirmed by the server; never recorded in the undo history. */
    private suspend fun remote(change: Change) {
        view.applyOrFail(
            fixtures.operation(listOf(change), remoteDevice),
            ApplyContext.confirmed(nextServerSequence++, RECEIVED_AT),
        )
    }

    private suspend fun text(): String = view.block(blockId)!!.text

    @Test
    fun cleanUndoAndRedo() = runTest {
        local(Change.BlockEditText(blockId, "mine", 0))
        assertIs<UndoOutcome.Done>(undoManager.undo(pageScope, view, submit))
        assertEquals("original", text())
        assertFalse(undoManager.canUndo(pageScope))
        assertTrue(undoManager.canRedo(pageScope))
        assertIs<UndoOutcome.Done>(undoManager.redo(pageScope, view, submit))
        assertEquals("mine", text())
        assertTrue(undoManager.canUndo(pageScope))
        assertEquals(UndoOutcome.NothingToUndo, undoManager.redo(pageScope, view, submit))
    }

    @Test
    fun conflictingUndoReturnsUndoConflictAndChangesNothing() = runTest {
        local(Change.BlockEditText(blockId, "mine", 0))
        remote(Change.BlockEditText(blockId, "theirs", 0))
        val before = view.snapshot()
        val outcome = assertIs<UndoOutcome.Conflict>(undoManager.undo(pageScope, view, submit))
        assertEquals(UndoDirection.Undo, outcome.conflict.direction)
        assertEquals(
            listOf(ConflictedEntity(EntityKind.Block, blockId.value, ConflictAspect.Text)),
            outcome.conflict.conflicts,
        )
        assertEquals(before, view.snapshot())
        assertTrue(submittedChanges.isEmpty())
        assertEquals(1, undoManager.undoGroups(pageScope).size, "the group stays on the stack")
    }

    @Test
    fun cancelKeepsTheGroup() = runTest {
        local(Change.BlockEditText(blockId, "mine", 0))
        remote(Change.BlockEditText(blockId, "theirs", 0))
        val firstConflict = assertIs<UndoOutcome.Conflict>(undoManager.undo(pageScope, view, submit))
        // Cancel: the UI does nothing. Asking again gives the same conflict for the same group.
        val secondConflict = assertIs<UndoOutcome.Conflict>(undoManager.undo(pageScope, view, submit))
        assertEquals(firstConflict, secondConflict)
        // If the other device reverts, the undo runs cleanly.
        remote(Change.BlockEditText(blockId, "mine", 0))
        assertIs<UndoOutcome.Done>(undoManager.undo(pageScope, view, submit))
        assertEquals("original", text())
    }

    @Test
    fun forcedUndoAppliesAndIsItselfUndoable() = runTest {
        local(Change.BlockEditText(blockId, "mine", 0))
        remote(Change.BlockEditText(blockId, "theirs", 0))
        val confirmedVersion = view.block(blockId)!!.textVersion
        val conflict = assertIs<UndoOutcome.Conflict>(undoManager.undo(pageScope, view, submit)).conflict
        assertIs<UndoOutcome.Done>(undoManager.force(conflict, view, submit))
        assertEquals("original", text())
        val forcedEdit = assertIs<Change.BlockEditText>(submittedChanges.single().single())
        assertEquals(confirmedVersion, forcedEdit.baseTextVersion, "forced undo edits on the current text version")
        assertFalse(undoManager.canUndo(pageScope))
        // The overwritten value ("theirs") comes back with redo.
        assertIs<UndoOutcome.Done>(undoManager.redo(pageScope, view, submit))
        assertEquals("theirs", text())
    }

    @Test
    fun forceIsStaleOnceTheStackChanged() = runTest {
        local(Change.BlockEditText(blockId, "mine", 0))
        remote(Change.BlockEditText(blockId, "theirs", 0))
        val conflict = assertIs<UndoOutcome.Conflict>(undoManager.undo(pageScope, view, submit)).conflict
        local(Change.BlockEditText(otherBlockId, "newer", 0))
        val before = view.snapshot()
        assertEquals(UndoOutcome.Stale, undoManager.force(conflict, view, submit))
        assertEquals(before, view.snapshot())
    }

    @Test
    fun conflictingRedo() = runTest {
        local(Change.PageRename(pageId, "Mine"), scope = UndoScope.Workspace)
        assertIs<UndoOutcome.Done>(undoManager.undo(UndoScope.Workspace, view, submit))
        remote(Change.PageRename(pageId, "Theirs"))
        val conflict = assertIs<UndoOutcome.Conflict>(undoManager.redo(UndoScope.Workspace, view, submit)).conflict
        assertEquals(UndoDirection.Redo, conflict.direction)
        assertEquals(ConflictAspect.Title, conflict.conflicts.single().aspect)
        assertIs<UndoOutcome.Done>(undoManager.force(conflict, view, submit))
        assertEquals("Mine", view.page(pageId)!!.title)
    }

    @Test
    fun aNewLocalChangeClearsRedoButARemoteOneDoesNot() = runTest {
        local(Change.BlockEditText(blockId, "one", 0))
        undoManager.undo(pageScope, view, submit)
        remote(Change.BlockEditText(otherBlockId, "remote", 0))
        assertTrue(undoManager.canRedo(pageScope))
        local(Change.BlockEditText(blockId, "two", 0))
        assertFalse(undoManager.canRedo(pageScope))
    }

    /** Symptom "Undo anyway does nothing": the forced undo's effect was already in place (another device trashed it). */
    @Test
    fun forcedUndoWhoseEffectIsAlreadyInPlaceStaysRedoable() = runTest {
        local(Change.PageDelete(pageId), scope = UndoScope.Workspace)
        // Restoring it: the newest group deletes again, with "page is not deleted" as precondition.
        local(Change.PageRestore(pageId), scope = UndoScope.Workspace)
        remote(Change.PageDelete(pageId))
        val conflict = assertIs<UndoOutcome.Conflict>(undoManager.undo(UndoScope.Workspace, view, submit)).conflict
        assertEquals(ConflictAspect.DeletedState, conflict.conflicts.single().aspect)
        submittedChanges.clear()
        val forced = assertIs<UndoOutcome.Done>(undoManager.force(conflict, view, submit))
        assertTrue(forced.operationIds.isEmpty(), "nothing to write: the page is already in the trash")
        assertTrue(submittedChanges.isEmpty())
        assertTrue(view.page(pageId)!!.deleted)
        // The forced undo is itself reversible: redo restores the page, as our own restore had done.
        assertTrue(undoManager.canRedo(UndoScope.Workspace))
        assertIs<UndoOutcome.Done>(undoManager.redo(UndoScope.Workspace, view, submit))
        assertFalse(view.page(pageId)!!.deleted)
    }

    @Test
    fun forcedTitleUndoWhenTheOtherDeviceChoseTheSameTitleIsRedoable() = runTest {
        local(Change.PageRename(pageId, "Mine"), scope = UndoScope.Workspace)
        // Another device renamed it back to the old title.
        remote(Change.PageRename(pageId, "Page"))
        // The precondition (title is "Mine") fails although undo would change nothing.
        val conflict = assertIs<UndoOutcome.Conflict>(undoManager.undo(UndoScope.Workspace, view, submit)).conflict
        assertIs<UndoOutcome.Done>(undoManager.force(conflict, view, submit))
        assertEquals("Page", view.page(pageId)!!.title)
        assertIs<UndoOutcome.Done>(undoManager.redo(UndoScope.Workspace, view, submit))
        assertEquals("Mine", view.page(pageId)!!.title)
    }

    /** Undoing a creation the other device already deleted: nothing to write, and redo brings the page back. */
    @Test
    fun undoingACreationThatIsAlreadyDeletedKeepsARedo() = runTest {
        val newPageId = fixtures.pageId()
        local(Change.PageCreate(newPageId, null, position("a5"), "New"), scope = UndoScope.Workspace)
        remote(Change.PageDelete(newPageId))
        assertIs<UndoOutcome.Done>(undoManager.undo(UndoScope.Workspace, view, submit))
        assertTrue(undoManager.canRedo(UndoScope.Workspace))
        assertIs<UndoOutcome.Done>(undoManager.redo(UndoScope.Workspace, view, submit))
        assertFalse(view.page(newPageId)!!.deleted)
    }

    /** operations.md §4: remote operations never clear either stack of any scope, also after a forced undo. */
    @Test
    fun remoteChangesNeverClearTheStacks() = runTest {
        local(Change.PageRename(pageId, "One"), scope = UndoScope.Workspace)
        local(Change.PageRename(pageId, "Two"), scope = UndoScope.Workspace)
        local(Change.BlockEditText(blockId, "mine", 0))
        assertIs<UndoOutcome.Done>(undoManager.undo(UndoScope.Workspace, view, submit))
        val undoBefore = undoManager.undoGroups(UndoScope.Workspace) to undoManager.undoGroups(pageScope)
        val redoBefore = undoManager.redoGroups(UndoScope.Workspace) to undoManager.redoGroups(pageScope)
        remote(Change.PageRename(pageId, "One (remote)"))
        remote(Change.BlockEditText(otherBlockId, "remote", 0))
        assertEquals(undoBefore, undoManager.undoGroups(UndoScope.Workspace) to undoManager.undoGroups(pageScope))
        assertEquals(redoBefore, undoManager.redoGroups(UndoScope.Workspace) to undoManager.redoGroups(pageScope))
        assertTrue(undoManager.canUndo(UndoScope.Workspace) && undoManager.canRedo(UndoScope.Workspace) && undoManager.canUndo(pageScope))
        // The redo now conflicts (title is no longer "One"), and "Redo anyway" is itself undoable.
        val conflict = assertIs<UndoOutcome.Conflict>(undoManager.redo(UndoScope.Workspace, view, submit)).conflict
        assertIs<UndoOutcome.Done>(undoManager.force(conflict, view, submit))
        assertEquals("Two", view.page(pageId)!!.title)
        assertIs<UndoOutcome.Done>(undoManager.undo(UndoScope.Workspace, view, submit))
        assertEquals("One (remote)", view.page(pageId)!!.title)
    }

    @Test
    fun titleTypingGroupsLikeBlockTypingInThePageScope() = runTest {
        local(Change.PageRename(pageId, "Pa"), UndoGrouping.TitleTyping(pageId, atMillis = 0))
        local(Change.PageRename(pageId, "Pag"), UndoGrouping.TitleTyping(pageId, atMillis = 600, sinceMillis = 500))
        assertEquals(1, undoManager.undoGroups(pageScope).size, "a burst of title typing is one group")
        // Typing in a block next does not join the title's group, and back in the title starts a new one.
        local(Change.BlockEditText(blockId, "body", 0), UndoGrouping.Typing(blockId, atMillis = 700))
        local(Change.PageRename(pageId, "Page 2"), UndoGrouping.TitleTyping(pageId, atMillis = 800))
        assertEquals(3, undoManager.undoGroups(pageScope).size)
        assertIs<UndoOutcome.Done>(undoManager.undo(pageScope, view, submit))
        assertEquals("Pag", view.page(pageId)!!.title)
        assertIs<UndoOutcome.Done>(undoManager.undo(pageScope, view, submit))
        assertIs<UndoOutcome.Done>(undoManager.undo(pageScope, view, submit))
        assertEquals("Page", view.page(pageId)!!.title)
        assertFalse(undoManager.canUndo(UndoScope.Workspace), "the title's history is the page's, not the sidebar's")
    }

    @Test
    fun scopesAreIndependent() = runTest {
        local(Change.BlockEditText(blockId, "on page", 0))
        local(Change.PageRename(pageId, "Renamed in sidebar"), scope = UndoScope.Workspace)
        assertIs<UndoOutcome.Done>(undoManager.undo(UndoScope.Workspace, view, submit))
        assertEquals("Page", view.page(pageId)!!.title)
        assertEquals("on page", text())
        assertTrue(undoManager.canUndo(pageScope))
        // New work in one scope leaves the other scope's redo alone.
        local(Change.BlockEditText(blockId, "more", 0))
        assertTrue(undoManager.canRedo(UndoScope.Workspace))
    }

    @Test
    fun typingGroups() = runTest {
        local(Change.BlockEditText(blockId, "a", 0), UndoGrouping.Typing(blockId, atMillis = 0))
        local(Change.BlockEditText(blockId, "ab", 0), UndoGrouping.Typing(blockId, atMillis = 900))
        assertEquals(1, undoManager.undoGroups(pageScope).size, "keystrokes less than 1 s apart")
        local(Change.BlockEditText(blockId, "abc", 0), UndoGrouping.Typing(blockId, atMillis = 1900))
        assertEquals(2, undoManager.undoGroups(pageScope).size, "a pause of 1 s starts a new group")
        undoManager.breakTypingGroup(pageScope)
        local(Change.BlockEditText(blockId, "abcd", 0), UndoGrouping.Typing(blockId, atMillis = 2000))
        assertEquals(3, undoManager.undoGroups(pageScope).size, "moving the caret breaks the group")
        local(Change.BlockEditText(otherBlockId, "x", 0), UndoGrouping.Typing(otherBlockId, atMillis = 2100))
        assertEquals(4, undoManager.undoGroups(pageScope).size, "another block is another group")

        // Undoing the first group restores the text from before the first keystroke.
        repeat(3) { undoManager.undo(pageScope, view, submit) }
        assertEquals("ab", text())
        undoManager.undo(pageScope, view, submit)
        assertEquals("original", text())
    }

    @Test
    fun debouncedTypingGroupsByKeystrokeGaps() = runTest {
        // A debounced edit covers keystrokes from sinceMillis to atMillis; the gap between edits is what counts.
        local(Change.BlockEditText(blockId, "a long burst", 0), UndoGrouping.Typing(blockId, atMillis = 5_000, sinceMillis = 0))
        local(Change.BlockEditText(blockId, "a long burst, more", 0), UndoGrouping.Typing(blockId, atMillis = 9_000, sinceMillis = 5_800))
        assertEquals(1, undoManager.undoGroups(pageScope).size, "0.8 s between the bursts' keystrokes")
        local(Change.BlockEditText(blockId, "later", 0), UndoGrouping.Typing(blockId, atMillis = 10_500, sinceMillis = 10_200))
        assertEquals(2, undoManager.undoGroups(pageScope).size, "1.2 s pause")
    }

    @Test
    fun chunkedOperationsShareOneGroup() = runTest {
        val firstBlock = fixtures.blockId()
        val secondBlock = fixtures.blockId()
        local(Change.BlockCreate(firstBlock, pageId, position("a5"), "first chunk"))
        local(Change.BlockCreate(secondBlock, pageId, position("a6"), "second chunk"), UndoGrouping.ContinuePrevious)
        assertEquals(1, undoManager.undoGroups(pageScope).size)
        undoManager.undo(pageScope, view, submit)
        assertTrue(view.block(firstBlock)!!.deleted)
        assertTrue(view.block(secondBlock)!!.deleted)
    }

    @Test
    fun rejectionPrunesTheOperationsInverses() = runTest {
        val first = local(Change.BlockEditText(blockId, "first", 0))
        val second = local(Change.BlockEditText(otherBlockId, "second", 0), UndoGrouping.ContinuePrevious)
        undoManager.onOperationRejected(first.operationId)
        val group = undoManager.undoGroups(pageScope).single()
        assertEquals(setOf(second.operationId), group.sourceOperationIds)
        undoManager.onOperationRejected(second.operationId)
        assertFalse(undoManager.canUndo(pageScope), "an emptied group is dropped")
    }

    @Test
    fun stacksAreBounded() = runTest {
        val bounded = UndoManager(maxGroupsPerStack = 3)
        repeat(5) { index ->
            val operation = fixtures.operation(Change.BlockEditText(blockId, "v$index", 0))
            val applied = view.applyOrFail(operation)
            bounded.recordLocal(pageScope, SubmittedOperation(operation.operationId, applied.inverse), UndoGrouping.Separate)
        }
        assertEquals(3, bounded.undoGroups(pageScope).size)
    }

    @Test
    fun failedSubmitKeepsTheGroup() = runTest {
        local(Change.BlockEditText(blockId, "mine", 0))
        assertEquals(UndoOutcome.SubmitFailed, undoManager.undo(pageScope, view) { null })
        assertEquals(1, undoManager.undoGroups(pageScope).size)
    }

    /** A runner like storage's: one "transaction" per call, counting them, with the same view and submitter. */
    private inner class CountingRunner : UndoTransactionRunner {
        var transactions = 0

        override suspend fun <Result> inTransaction(body: suspend (view: TreeReader, submit: UndoSubmitter) -> Result): Result {
            transactions++
            return body(view, submit)
        }
    }

    @Test
    fun atomicUndoAndRedoPlanAndSubmitInOneTransaction() = runTest {
        val runner = CountingRunner()
        local(Change.BlockEditText(blockId, "mine", 0))
        assertIs<UndoOutcome.Done>(undoManager.undo(pageScope, runner))
        assertEquals("original", text())
        assertIs<UndoOutcome.Done>(undoManager.redo(pageScope, runner))
        assertEquals("mine", text())
        assertEquals(2, runner.transactions)
        assertEquals(UndoOutcome.NothingToUndo, undoManager.redo(pageScope, runner))
        assertEquals(2, runner.transactions, "nothing to do: no transaction")
    }

    @Test
    fun atomicUndoConflictAndForce() = runTest {
        val runner = CountingRunner()
        local(Change.BlockEditText(blockId, "mine", 0))
        remote(Change.BlockEditText(blockId, "theirs", 0))
        val conflict = assertIs<UndoOutcome.Conflict>(undoManager.undo(pageScope, runner)).conflict
        assertEquals("theirs", text())
        assertTrue(undoManager.canUndo(pageScope))
        assertIs<UndoOutcome.Done>(undoManager.force(conflict, runner))
        assertEquals("original", text())
    }

    @Test
    fun aLocalChangeRecordedWhileTheAtomicUndoRunsIsKept() = runTest {
        local(Change.BlockEditText(blockId, "mine", 0))
        // The runner records another local edit while it holds the "transaction" (as a UI event could, on the
        // caller's side, while the writer runs the undo): the undone group is removed by id, the new one stays.
        val runner = object : UndoTransactionRunner {
            override suspend fun <Result> inTransaction(body: suspend (view: TreeReader, submit: UndoSubmitter) -> Result): Result {
                val result = body(view, submit)
                local(Change.BlockEditText(otherBlockId, "typed meanwhile", 0))
                return result
            }
        }
        assertIs<UndoOutcome.Done>(undoManager.undo(pageScope, runner))
        assertEquals("original", text())
        val remaining = undoManager.undoGroups(pageScope)
        assertEquals(1, remaining.size)
        assertEquals("other", (remaining.single().entries.single().undoChange.change as Change.BlockEditText).text)
    }
}
