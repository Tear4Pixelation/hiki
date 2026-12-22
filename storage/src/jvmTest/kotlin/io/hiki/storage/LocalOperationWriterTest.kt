package io.hiki.storage

import androidx.sqlite.async.open
import androidx.sqlite.async.prepare
import androidx.sqlite.async.step
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.operations.HikiJson
import io.hiki.core.operations.Operation
import io.hiki.core.operations.RejectionReason
import io.hiki.core.operations.StateSnapshot
import io.hiki.core.operations.UndoGrouping
import io.hiki.core.operations.UndoManager
import io.hiki.core.operations.UndoOutcome
import io.hiki.core.operations.UndoScope
import io.hiki.core.ordering.FractionalIndex
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class LocalOperationWriterTest {
    private val directory = newTestDirectory()
    private val pageId = PageId.generate()
    private val createPage = Change.PageCreate(pageId, null, FractionalIndex("a0"), "Page")

    @AfterTest
    fun deleteDirectory() {
        directory.deleteRecursively()
    }

    @Test
    fun submitWritesRowsOutboxAndBeforeImagesInOneTransaction() = runTest {
        val store = openTestStore(directory)
        val committed = store.commit(listOf(createPage, Change.BlockCreate(BlockId.generate(), pageId, FractionalIndex("a0"), "x")))
        assertEquals(2, committed.rowWrites.size)
        assertEquals(1, store.pendingOperationCount())
        // Unwinding the before-images gives the confirmed state: empty.
        val confirmedState = store.writer.rebase { StateSnapshot(confirmedView.allPages().associateBy { it.id }, confirmedView.allBlocks().associateBy { it.id }) }
        assertEquals(StateSnapshot(emptyMap(), emptyMap()), confirmedState.integrationResult)
        assertEquals(1, confirmedState.reappliedCount)
        assertEquals(1, store.loadAllPages().size, "re-applied afterwards")
        store.close()

        // The outbox holds the operation exactly as committed.
        val connection = BundledSQLiteDriver().open(File(directory, "client.db").absolutePath)
        val statement = connection.prepare("SELECT device_sequence, operation_json, created_at FROM outbox")
        assertTrue(statement.step())
        assertEquals(1L, statement.getLong(0))
        assertEquals(committed.operation, HikiJson.client.decodeFromString(Operation.serializer(), statement.getText(1)))
        assertEquals(committed.operation.createdAt.toString(), statement.getText(2))
        statement.close()
        connection.close()
    }

    @Test
    fun aRejectedSubmitWritesNothingAndLeavesNoSequenceGap() = runTest {
        val store = openTestStore(directory)
        assertEquals(1, store.commit(listOf(createPage)).operation.deviceSequence)
        val before = store.snapshot()
        val rejected = assertIs<SubmitResult.Rejected>(
            store.writer.submit(listOf(Change.PageRename(pageId, "ok"), Change.PageRename(PageId.generate(), "missing"))),
        )
        assertEquals(RejectionReason.NotFound, rejected.rejection.reason)
        assertEquals(before, store.snapshot())
        assertEquals(1, store.pendingOperationCount())
        assertEquals(2, store.commit(listOf(Change.PageRename(pageId, "Renamed"))).operation.deviceSequence)
        store.close()
    }

    @Test
    fun queuedWritesRunInOrderAndAwaitIdleWaitsForAll() = runTest {
        val store = openTestStore(directory)
        store.writer.enqueue(listOf(createPage))
        val results = (1..50).map { index -> store.writer.enqueue(listOf(Change.PageRename(pageId, "Title $index"))) }
        store.awaitIdle()
        assertEquals(0, store.writer.queueSize.value)
        assertTrue(results.all { it.isCompleted })
        val sequences = results.map { (it.await() as SubmitResult.Committed).operation.deviceSequence }
        assertEquals((2L..51L).toList(), sequences)
        assertEquals("Title 50", store.loadAllPages().single().title)
        assertEquals(51, store.pendingOperationCount())
        store.close()
    }

    @Test
    fun commitsAreAnnounced() = runTest {
        val store = openTestStore(directory)
        val firstEvent = async { store.writer.events.first() }
        yield() // lets the collector subscribe
        val committed = store.commit(listOf(createPage))
        val event = assertIs<StoreEvent.OperationCommitted>(firstEvent.await())
        assertEquals(committed.operation, event.operation)
        assertEquals(committed.rowWrites, event.rowWrites)
        store.close()
    }

    @Test
    fun submittingAfterCloseFails() = runTest {
        val store = openTestStore(directory)
        store.close()
        assertTrue(runCatching { store.writer.enqueue(listOf(createPage)) }.isFailure)
    }

    @Test
    fun atomicUndoPlansAndSubmitsOnTheWriterInOneTransaction() = runTest {
        val store = openTestStore(directory)
        val blockId = BlockId.generate()
        store.commit(listOf(createPage, Change.BlockCreate(blockId, pageId, FractionalIndex("a0"), "before")))
        val undoManager = UndoManager()
        val scope = UndoScope.OnPage(pageId)
        val edit = store.commit(listOf(Change.BlockEditText(blockId, "after", 0)))
        undoManager.recordLocal(scope, edit.asSubmitted(), UndoGrouping.Separate)
        val committedEvents = async { store.writer.events.first { it is StoreEvent.OperationCommitted } }
        yield()

        val undone = assertIs<UndoOutcome.Done>(undoManager.undo(scope, store.writer))
        assertEquals("before", store.loadBlocks(pageId).single().text)
        assertEquals(3, store.pendingOperationCount(), "the undo is a normal operation in the outbox")
        assertEquals(undone.operationIds.single(), (committedEvents.await() as StoreEvent.OperationCommitted).operation.operationId)
        assertIs<UndoOutcome.Done>(undoManager.redo(scope, store.writer))
        assertEquals("after", store.loadBlocks(pageId).single().text)
        store.close()
    }

    /**
     * R5.4 browser 1b: someone split a block while this device typed at its end; the server routed the device's sent
     * characters into the new block, and the feed brought those rows, so the old block doesn't know them at all. The
     * editor's next keystrokes (anchored on them) are routed to the block that holds them, like the server does
     * (docs/rtc-r5.md §5.2), not written as the editor's full-text fallback: that put the moved text back into the old
     * block and, its base being stale, made a conflict copy per write.
     */
    @Test
    fun typingAnchoredOnOwnCharactersAnotherBlockHoldsIsRoutedThere() = runTest {
        val store = openTestStore(directory)
        val source = BlockId.generate()
        val target = BlockId.generate()
        store.commit(listOf(createPage, Change.BlockCreate(source, pageId, FractionalIndex("a0"), "abc"), Change.BlockCreate(target, pageId, FractionalIndex("a1"), "def")))
        // As the server routed it: the device's "X" in the target only.
        val targetState = io.hiki.core.operations.BlockTexts.stateOf(store.loadBlocks(pageId).single { it.id == target })!!
        val routed = targetState.insert(store.deviceId, 3, "X")
        store.commit(listOf(Change.BlockTextDelta(target, routed)))
        val ownX = routed.inserts.single().id
        // The editor still shows "abcX" in the source and types "Y" after its X.
        val sourceSeed = io.hiki.core.operations.BlockTexts.stateOf(store.loadBlocks(pageId).single { it.id == source })!!.seedVersion
        val typed = io.hiki.core.text.TextDelta(sourceSeed, inserts = listOf(io.hiki.core.text.TextInsert(io.hiki.core.text.CharId(store.deviceId, ownX.clock + 1), ownX, null, "Y")))
        val fallback = listOf(Change.BlockEditText(source, "abcXY", baseTextVersion = store.loadBlocks(pageId).single { it.id == source }.textVersion))
        val result = assertIs<SubmitResult.Committed>(store.writer.enqueue(listOf(Change.BlockTextDelta(source, typed)), fullTextAsDeltas = true, staleTextFallback = fallback).await())
        assertEquals(false, result.wroteFallback, "routed, not the full-text fallback")
        assertEquals(listOf("abc", "defXY"), store.loadBlocks(pageId).sortedBy { it.position }.map { it.text })
        store.close()
    }

    /**
     * R5.4 browser scenario 2: someone merged the block this device types in (the merge reached its store); the next
     * keystrokes, anchored on the moved characters, went to their tombstones in the trashed block, in no live block, so
     * the editor ended editing. They go to the block the merge took the characters to, as the server routes them.
     */
    @Test
    fun typingAnchoredOnCharactersAMergeMovedGoesToTheTarget() = runTest {
        val store = openTestStore(directory)
        val source = BlockId.generate()
        val target = BlockId.generate()
        store.commit(listOf(createPage, Change.BlockCreate(target, pageId, FractionalIndex("a0"), "def"), Change.BlockCreate(source, pageId, FractionalIndex("a1"), "abc")))
        val sourceState = io.hiki.core.operations.BlockTexts.stateOf(store.loadBlocks(pageId).single { it.id == source })!!
        store.commit(listOf(Change.BlockMerge(source, into = target)))
        // Made on the source as the editor still showed it: "X" after its "c".
        val typed = sourceState.insert(store.deviceId, 3, "X")
        val result = assertIs<SubmitResult.Committed>(store.writer.submit(listOf(Change.BlockTextDelta(source, typed))))
        assertTrue(result.operation.changes.all { it is Change.BlockTextDelta && it.blockId == target }, "written for the target: ${result.operation.changes}")
        assertEquals(listOf("defabcX"), store.loadBlocks(pageId).filter { !it.deleted }.map { it.text })
        store.close()
    }
}
