package io.hiki.storage

import androidx.sqlite.async.open
import androidx.sqlite.async.prepare
import androidx.sqlite.async.step
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.DeviceId
import io.hiki.core.model.EntityKind
import io.hiki.core.model.OperationId
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.operations.ApplyContext
import io.hiki.core.operations.ApplyResult
import io.hiki.core.operations.BlockTexts
import io.hiki.core.operations.Change
import io.hiki.core.operations.ConfirmedOperation
import io.hiki.core.operations.HikiJson
import io.hiki.core.operations.InMemoryReplica
import io.hiki.core.operations.Operation
import io.hiki.core.operations.RandomChanges
import io.hiki.core.operations.RejectionReason
import io.hiki.core.operations.ReplicaOutcome
import io.hiki.core.operations.RowKey
import io.hiki.core.operations.applyOperation
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.sync.FeedRejection
import io.hiki.core.sync.FeedScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * Unwind and re-apply of pending operations around the server's rows (docs/operations.md §6.4 with rows, accounts.md
 * A18 "Client integration"): the client takes rows, never confirmed operations.
 */
class RebaseTest {
    private val directory = newTestDirectory()
    private val receivedAt = Instant.parse("2026-11-13T12:00:00Z")
    private val remoteDevice = DeviceId.generate()
    private var remoteDeviceSequence = 1L

    @AfterTest
    fun deleteDirectory() {
        directory.deleteRecursively()
    }

    private fun remoteOperation(changes: List<Change>) = Operation(
        operationId = OperationId.generate(),
        deviceId = remoteDevice,
        deviceSequence = remoteDeviceSequence++,
        createdAt = receivedAt,
        changes = changes,
    )

    private val topA = PageId.generate()
    private val topB = PageId.generate()
    private val createTwoPages = listOf(
        Change.PageCreate(topA, null, FractionalIndex("a0"), "A"),
        Change.PageCreate(topB, null, FractionalIndex("a1"), "B"),
    )

    @Test
    fun ownOperationConfirmedLeavesTheOutbox() = runTest {
        val store = openTestStore(directory)
        val committed = store.commit(createTwoPages)
        val before = store.snapshot()
        val report = store.writer.rebase {
            applyAsFeed(committed.operation)
            confirmThrough(committed.operation.deviceSequence, emptyList(), receivedAt)
        }
        assertEquals(emptyList(), report.integrationResult, "accepted, not rejected")
        assertEquals(0, store.pendingOperationCount())
        assertEquals(0, report.reappliedCount)
        // Pages carry no text version; the confirmed create counts the title version up (docs/rtc-r5.md §6), nothing visible.
        assertEquals(before.copy(pages = before.pages.mapValues { it.value.copy(titleVersion = 1) }), store.snapshot())
        // Settling it again (a feed whose response was lost and is fetched again) is a no-op.
        val again = store.writer.rebase { confirmThrough(committed.operation.deviceSequence, emptyList(), receivedAt) }
        assertEquals(emptyList(), again.integrationResult)
        store.close()
    }

    @Test
    fun operationsAfterTheConfirmedDeviceSequenceStayPending() = runTest {
        val store = openTestStore(directory)
        val first = store.commit(createTwoPages)
        store.commit(listOf(Change.PageRename(topA, "Later")))
        store.writer.rebase {
            applyAsFeed(first.operation)
            confirmThrough(first.operation.deviceSequence, emptyList(), receivedAt)
        }
        assertEquals(1, store.pendingOperationCount())
        assertEquals("Later", store.loadAllPages().single { it.id == topA }.title, "re-applied on top of the server's rows")
        store.close()
    }

    @Test
    fun aRejectionReportedByTheFeedKeepsTheOperation() = runTest {
        val store = openTestStore(directory)
        store.writer.rebase { applyAsFeed(remoteOperation(createTwoPages)) }
        val rejected = store.commit(listOf(Change.PageRename(topA, "Mine, offline")))
        val accepted = store.commit(listOf(Change.PageRename(topB, "Accepted")))
        val report = store.writer.rebase {
            applyAsFeed(accepted.operation)
            val rejection = FeedRejection(rejected.operation.operationId, rejected.operation.deviceSequence, "notFound", "")
            confirmThrough(accepted.operation.deviceSequence, listOf(rejection), receivedAt)
        }
        assertEquals(listOf(rejected.operation.operationId), report.integrationResult)
        assertEquals(0, store.pendingOperationCount())
        assertEquals("A", store.loadAllPages().single { it.id == topA }.title, "rolled back: the server never applied it")
        val kept = store.syncStorage.rejectedOperations().single()
        assertEquals(rejected.operation, kept.operation, "nothing typed is lost")
        assertEquals(RejectionReason.NotFound, kept.reason)
        store.close()
    }

    @Test
    fun pendingOperationsAreReappliedOnTopOfRemoteRows() = runTest {
        val store = openTestStore(directory)
        store.writer.rebase { applyAsFeed(remoteOperation(createTwoPages)) }
        store.commit(listOf(Change.PageRename(topA, "Mine")))
        val remote = remoteOperation(listOf(Change.PageRename(topB, "Theirs"), Change.PageRename(topA, "Overwritten")))
        val report = store.writer.rebase { applyAsFeed(remote) }
        assertEquals(1, report.reappliedCount)
        val titles = store.loadAllPages().associate { it.id to it.title }
        assertEquals("Mine", titles[topA], "the pending rename sits on top of the confirmed one")
        assertEquals("Theirs", titles[topB])
        assertEquals(1, store.pendingOperationCount())
        store.close()
    }

    @Test
    fun theRebasedEventCarriesEveryTouchedRowWithItsStateAfterwards() = runTest {
        val store = openTestStore(directory)
        val events = ArrayList<StoreEvent>()
        val collector = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { store.writer.events.collect { events += it } }
        store.writer.rebase { applyAsFeed(remoteOperation(createTwoPages)) }
        val created = PageId.generate()
        store.commit(listOf(Change.PageRename(topA, "Mine"), Change.PageCreate(created, null, FractionalIndex("a2"), "New")))
        val remote = remoteOperation(listOf(Change.PageRename(topB, "Theirs"), Change.PageRename(topA, "Overwritten")))
        store.writer.rebase { applyAsFeed(remote) }
        store.writer.awaitIdle()
        advanceUntilIdle()
        assertEquals((1L..events.size).toList(), events.map { it.number }, "events are numbered without gaps")
        val rebased = assertIs<StoreEvent.Rebased>(events.last())
        val touched = assertNotNull(rebased.touched)
        val titles = touched.mapValues { (_, row) -> (row as? Page)?.title }
        assertEquals("Mine", titles[RowKey(EntityKind.Page, topA.value)], "unwound, overwritten, re-applied: the last state wins")
        assertEquals("Theirs", titles[RowKey(EntityKind.Page, topB.value)])
        assertEquals("New", titles[RowKey(EntityKind.Page, created.value)], "a pending create is unwound and re-applied")
        assertEquals(setOf(topB.value, topA.value), rebased.pulled.map { it.entityId }.toSet())
        val pulledB = rebased.pulled.single { it.entityId == topB.value }
        assertEquals("B", (pulledB.before as Page).title, "the row diff keeps the confirmed before-image (G5)")
        assertEquals(setOf(topA.value, created.value), rebased.reapplied.map { it.entityId }.toSet())
        // A staged (large) feed touches everything.
        store.syncStorage.stageFeedRows(listOf(Page(topB, null, FractionalIndex("a1"), "Staged")))
        store.writer.rebase { applyStagedFeed(replace = false) }
        store.writer.awaitIdle()
        advanceUntilIdle()
        assertNull(assertIs<StoreEvent.Rebased>(events.last()).touched)
        assertEquals("Staged", store.loadAllPages().single { it.id == topB }.title)
        collector.cancel()
        store.close()
    }

    @Test
    fun aReplacingFeedDropsConfirmedRowsItDoesNotCarryButKeepsTheOutbox() = runTest {
        val store = openTestStore(directory)
        store.writer.rebase { applyAsFeed(remoteOperation(createTwoPages)) }
        val pending = PageId.generate()
        store.commit(listOf(Change.PageCreate(pending, null, FractionalIndex("a5"), "Written offline")))
        // A restored server only knows page A: B vanishes, the pending page is re-applied on top.
        store.syncStorage.stageFeedRows(listOf(Page(topA, null, FractionalIndex("a0"), "A")))
        store.writer.rebase { applyStagedFeed(replace = true) }
        assertEquals(setOf(topA, pending), store.loadAllPages().map { it.id }.toSet())
        assertEquals(1, store.pendingOperationCount())
        store.close()
    }

    @Test
    fun removingAScopeDeletesThePageAndEverythingOnIt() = runTest {
        val store = openTestStore(directory)
        val blockId = BlockId.generate()
        store.writer.rebase {
            applyAsFeed(remoteOperation(createTwoPages + Change.BlockCreate(blockId, topA, FractionalIndex("a0"), "text")))
        }
        store.writer.rebase { removeScope(FeedScope.page(topA)) }
        assertEquals(listOf(topB), store.loadAllPages().map { it.id })
        assertTrue(store.snapshot().blocks.isEmpty())
        store.writer.rebase { removeRow(RowKey(EntityKind.Page, topB.value)) }
        assertTrue(store.loadAllPages().isEmpty())
        store.close()
    }

    @Test
    fun aPendingOperationThatNoLongerAppliesStaysInTheOutbox() = runTest {
        val store = openTestStore(directory)
        store.writer.rebase { applyAsFeed(remoteOperation(createTwoPages)) }
        val local = store.commit(listOf(Change.PageMove(topA, topB, FractionalIndex("a0"))))
        val remote = remoteOperation(listOf(Change.PageMove(topB, topA, FractionalIndex("a0"))))
        val report = store.writer.rebase { applyAsFeed(remote) }
        val notApplicable = report.notApplicable.single()
        assertEquals(local.operation.operationId, notApplicable.operationId)
        assertEquals(RejectionReason.Cycle, notApplicable.rejection.reason)
        assertEquals(1, store.pendingOperationCount())
        val pages = store.loadAllPages().associateBy { it.id }
        assertEquals(null, pages.getValue(topA).parentId)
        assertEquals(topA, pages.getValue(topB).parentId)
        store.close()
    }

    /**
     * R5.4 browser 1b: the server routed this device's typing to the block a split had taken its neighbours to (docs/rtc-r5.md
     * §5.2), and the feed brought those rows: the old block never had the routed characters. The typing still pending
     * after them names them, so it no longer applied here: it stayed in the outbox unapplied (the server routes it, it
     * doesn't reject it), visible nowhere, and every keystroke after it fell back to full text. It is routed here too.
     */
    @Test
    fun pendingTypingAfterRoutedCharactersIsRoutedWithThem() = runTest {
        val store = openTestStore(directory)
        val source = BlockId.generate()
        val target = BlockId.generate()
        store.writer.rebase {
            applyAsFeed(remoteOperation(createTwoPages + listOf(Change.BlockCreate(source, topA, FractionalIndex("a0"), "abc"), Change.BlockCreate(target, topA, FractionalIndex("a1"), "def"))))
        }
        fun stateOf(blockId: BlockId) = kotlinx.coroutines.runBlocking { BlockTexts.stateOf(store.loadBlocks(topA).single { it.id == blockId })!! }
        val typedX = stateOf(source).insert(store.deviceId, 3, "X")
        val first = store.commit(listOf(Change.BlockTextDelta(source, typedX)))
        val typedY = stateOf(source).apply { applyDelta(typedX) }.let { withX -> withX.insert(store.deviceId, 4, "Y") }
        store.commit(listOf(Change.BlockTextDelta(source, typedY)))
        // The server's rows for the first write: routed, "X" in the target only.
        val targetRow = store.writer.rebase { confirmedView.block(target)!! }.integrationResult
        val routedState = BlockTexts.stateOf(targetRow)!!
        val routedX = io.hiki.core.text.TextInsert(typedX.inserts.single().id, routedState.idAt(2), null, "X")
        routedState.applyDelta(io.hiki.core.text.TextDelta(routedState.seedVersion, inserts = listOf(routedX)))
        val routedRow = targetRow.copy(text = routedState.text, textState = io.hiki.core.text.TextCodec.encodeBase64(routedState), textVersion = targetRow.textVersion + 1)
        val report = store.writer.rebase {
            applyFeedRows(listOf(routedRow))
            confirmThrough(first.operation.deviceSequence, emptyList(), receivedAt)
        }
        assertEquals(emptyList(), report.notApplicable, "the pending typing applies, routed")
        assertEquals(1, store.pendingOperationCount(), "and stays in the outbox as written (the server routes it itself)")
        assertEquals(listOf("abc", "defXY"), store.loadBlocks(topA).sortedBy { it.position }.map { it.text })
        store.close()
    }

    @Test
    fun aServerRejectionRollsTheOperationBackAndKeepsItsContent() = runTest {
        val store = openTestStore(directory)
        store.writer.rebase { applyAsFeed(remoteOperation(createTwoPages)) }
        val rejected = store.commit(listOf(Change.PageRename(topA, "Lost?")))
        store.commit(listOf(Change.PageRename(topB, "Kept")))
        store.writer.rebase { rejectPending(rejected.operation.operationId, RejectionReason.Malformed, "test", receivedAt) }
        val titles = store.loadAllPages().associate { it.id to it.title }
        assertEquals("A", titles[topA])
        assertEquals("Kept", titles[topB])
        assertEquals(1, store.pendingOperationCount())
        store.close()

        val connection = BundledSQLiteDriver().open(File(directory, "client.db").absolutePath)
        val statement = connection.prepare("SELECT operation_id, operation_json, reason FROM rejected_operations")
        assertTrue(statement.step())
        assertEquals(rejected.operation.operationId.value, statement.getText(0))
        assertEquals(rejected.operation, HikiJson.client.decodeFromString(Operation.serializer(), statement.getText(1)))
        assertEquals("malformed", statement.getText(2))
        statement.close()
        connection.close()
    }

    @Test
    fun aRejectedOperationIsKeptUntilTheUserDiscardsIt() = runTest {
        val store = openTestStore(directory)
        store.writer.rebase { applyAsFeed(remoteOperation(createTwoPages)) }
        val rejected = store.commit(listOf(Change.PageRename(topA, "Lost?")))
        val kept = store.commit(listOf(Change.PageRename(topB, "Also rejected")))
        store.writer.rebase {
            rejectPending(rejected.operation.operationId, RejectionReason.Malformed, "the parent property is not a group", receivedAt)
            rejectPending(kept.operation.operationId, RejectionReason.Malformed, "test", receivedAt)
        }
        val stored = store.syncStorage.rejectedOperations().single { it.operation.operationId == rejected.operation.operationId }
        assertEquals("the parent property is not a group", stored.detail, "the detail travels with the rejection")
        assertTrue(store.syncStorage.discardRejected(rejected.operation.operationId))
        assertEquals(listOf(kept.operation.operationId), store.syncStorage.rejectedOperations().map { it.operation.operationId })
        assertEquals(false, store.syncStorage.discardRejected(rejected.operation.operationId), "already gone")
        assertEquals("A", store.loadAllPages().single { it.id == topA }.title, "nothing else changes")
        store.close()
    }

    @Test
    fun aFailingIntegrationRollsEverythingBack() = runTest {
        val store = openTestStore(directory)
        store.commit(createTwoPages)
        val before = store.snapshot()
        assertFailsWith<IllegalStateException> {
            store.writer.rebase {
                applyFeedRows(listOf(Page(topA, null, FractionalIndex("a0"), "x")))
                error("integration failed")
            }
        }
        assertEquals(before, store.snapshot())
        assertEquals(1, store.pendingOperationCount())
        store.close()
    }

    private val textBlock = BlockId.generate()

    /** A server replica holding page A and [textBlock] ("hello", confirmed), and the store with the same rows. */
    private suspend fun storeAndServerWithTextBlock(): Pair<SqliteHikiStore, InMemoryReplica> {
        val store = openTestStore(directory)
        val server = InMemoryReplica()
        val setup = remoteOperation(createTwoPages + Change.BlockCreate(textBlock, topA, FractionalIndex("a0"), "hello"))
        val rows = (server.applyConfirmed(ConfirmedOperation(1, receivedAt, operation = setup)) as ReplicaOutcome.Applied).rowWrites.map { it.after }
        store.writer.rebase { applyFeedRows(rows) }
        return store to server
    }

    /** The server's part: applies [operation] at [serverSequence] and returns the rows it wrote, as a feed brings them. */
    private suspend fun InMemoryReplica.rowsOf(operation: Operation, serverSequence: Long): List<io.hiki.core.model.Row> {
        val outcome = applyConfirmed(ConfirmedOperation(serverSequence, receivedAt, operation = operation))
        return assertIs<ReplicaOutcome.Applied>(outcome, "the server accepts $operation").rowWrites.map { it.after }
    }

    private suspend fun SqliteHikiStore.textState(blockId: BlockId) = BlockTexts.stateOf(stateView.block(blockId)!!)!!

    /** docs/rtc.md §3: a pending delta re-applied on top of rows holding someone else's concurrent delta merges. */
    @Test
    fun aPendingDeltaIsReappliedOnTopOfARemoteDelta() = runTest {
        val (store, server) = storeAndServerWithTextBlock()
        store.commit(listOf(Change.BlockTextDelta(textBlock, store.textState(textBlock).insert(store.deviceId, 5, " world"))))
        val remoteState = BlockTexts.stateOf(server.state.block(textBlock)!!)!!
        val remote = remoteOperation(listOf(Change.BlockTextDelta(textBlock, remoteState.insert(remoteDevice, 0, "Oh, "))))
        val rows = server.rowsOf(remote, 2)
        val report = store.writer.rebase { applyFeedRows(rows) }
        assertEquals(1, report.reappliedCount)
        assertEquals("Oh, hello world", store.stateView.block(textBlock)!!.text, "both edits, no conflict copy")
        assertEquals(1, store.pendingOperationCount())
        store.close()
    }

    /**
     * Live titles (docs/rtc-r5.md §6): my pending title typing is re-applied on top of another device's sidebar rename
     * (a diff on the server) and of another device's title typing; nothing is lost, the next typing never reuses a clock.
     */
    @Test
    fun aPendingTitleDeltaIsReappliedOnTopOfARemoteRenameAndTitleTyping() = runTest {
        val (store, server) = storeAndServerWithTextBlock()
        fun titleOf(page: io.hiki.core.model.Page) = io.hiki.core.operations.PageTitles.stateOf(page)!!
        val title = server.state.page(topA)!!.title
        val first = store.commit(listOf(Change.PageTitleDelta(topA, titleOf(store.stateView.page(topA)!!).insert(store.deviceId, title.length, "!"))))
        val renamed = server.rowsOf(remoteOperation(listOf(Change.PageRename(topA, "Renamed"))), 2)
        store.writer.rebase { applyFeedRows(renamed) }
        assertEquals("Renamed!", store.stateView.page(topA)!!.title, "the rename's diff keeps my typed character")
        val typed = server.rowsOf(remoteOperation(listOf(Change.PageTitleDelta(topA, titleOf(server.state.page(topA)!!).insert(remoteDevice, 0, "Re ")))), 3)
        store.writer.rebase { applyFeedRows(typed) }
        val second = store.commit(listOf(Change.PageTitleDelta(topA, titleOf(store.stateView.page(topA)!!).insert(store.deviceId, 0, "_"))))
        assertEquals("_Re Renamed!", store.stateView.page(topA)!!.title)
        val firstIds = (first.operation.changes.single() as Change.PageTitleDelta).delta.inserts.map { it.id }
        val secondIds = (second.operation.changes.single() as Change.PageTitleDelta).delta.inserts.map { it.id }
        assertTrue(secondIds.none { it in firstIds })
        assertEquals(2, store.pendingOperationCount())
        // The server takes both pending deltas and ends with the same title.
        server.rowsOf(first.operation, 4)
        server.rowsOf(second.operation, 5)
        assertEquals("_Re Renamed!", server.state.page(topA)!!.title)
        store.close()
    }

    /**
     * The clock-reuse invariant (docs/rtc.md, R1 note; [BlockTexts]): edit, rebase under a concurrent remote delta, edit
     * again offline, push both. The second edit's ids come after the first's (the local state holds every pending
     * delta), so the server skips none of them.
     */
    @Test
    fun aDeviceNeverReusesAClockAcrossARebase() = runTest {
        val (store, server) = storeAndServerWithTextBlock()
        val first = store.commit(listOf(Change.BlockTextDelta(textBlock, store.textState(textBlock).insert(store.deviceId, 5, "A"))))
        val remoteState = BlockTexts.stateOf(server.state.block(textBlock)!!)!!
        val remoteRows = server.rowsOf(remoteOperation(listOf(Change.BlockTextDelta(textBlock, remoteState.insert(remoteDevice, 0, "R")))), 2)
        store.writer.rebase { applyFeedRows(remoteRows) }
        val second = store.commit(listOf(Change.BlockTextDelta(textBlock, store.textState(textBlock).insert(store.deviceId, 7, "B"))))
        assertEquals("RhelloAB", store.stateView.block(textBlock)!!.text)
        val firstIds = (first.operation.changes.single() as Change.BlockTextDelta).delta.inserts.map { it.id }
        val secondIds = (second.operation.changes.single() as Change.BlockTextDelta).delta.inserts.map { it.id }
        assertTrue(secondIds.all { id -> firstIds.all { it.replica == id.replica && it.clock < id.clock } }, "fresh clocks: $firstIds then $secondIds")
        // Both reach the server in order; the feed confirms them.
        val pushedRows = server.rowsOf(first.operation, 3) + server.rowsOf(second.operation, 4)
        assertEquals("RhelloAB", server.state.block(textBlock)!!.text, "no insert skipped as a duplicate")
        store.writer.rebase {
            applyFeedRows(pushedRows)
            confirmThrough(second.operation.deviceSequence, emptyList(), receivedAt)
        }
        assertEquals(0, store.pendingOperationCount())
        assertEquals(server.state.block(textBlock), store.stateView.block(textBlock), "converged, state included")
        store.close()
    }

    /**
     * Property (§9 rebase test, on rows): for random confirmed and pending sets, the store equals the server's state
     * with the remaining pending operations applied on top, in order.
     */
    @Test
    fun rebaseEqualsServerStateThenPending() = runTest {
        for (seed in 0 until 10) {
            val random = Random(seed)
            val store = openTestStore(directory, "rebase-$seed.db")
            val server = InMemoryReplica()
            val remoteChanges = RandomChanges(seed, textDeviceId = remoteDevice)
            val localChanges = RandomChanges(seed + 1000, idNamespace = 1, textDeviceId = store.deviceId)
            var serverSequence = 0L
            for (step in 0 until 50) {
                when (random.nextInt(10)) {
                    in 0..4 -> store.writer.submit(localChanges.operationChanges(store.stateView, maxChanges = 3))
                    in 5..7 -> {
                        // A feed brings the rows of a batch of remote operations.
                        val rows = (0 until random.nextInt(1, 4)).flatMap {
                            val confirmed = ConfirmedOperation(
                                ++serverSequence,
                                receivedAt,
                                operation = remoteOperation(remoteChanges.operationChanges(server.state, maxChanges = 3)),
                            )
                            (server.applyConfirmed(confirmed) as? ReplicaOutcome.Applied)?.rowWrites.orEmpty().map { it.after }
                        }
                        store.writer.rebase { applyFeedRows(rows) }
                    }
                    else -> {
                        // The oldest pending operation is pushed; the server applies (or rejects) it; the feed brings
                        // its rows and settles the device's sequence.
                        val oldest = pendingOperations(store, seed).firstOrNull() ?: continue
                        val outcome = server.applyConfirmed(ConfirmedOperation(++serverSequence, receivedAt, operation = oldest))
                        val rows = (outcome as? ReplicaOutcome.Applied)?.rowWrites.orEmpty().map { it.after }
                        val rejections = if (outcome is ReplicaOutcome.Rejected) {
                            listOf(FeedRejection(oldest.operationId, oldest.deviceSequence, "malformed", ""))
                        } else {
                            emptyList()
                        }
                        store.writer.rebase {
                            applyFeedRows(rows)
                            confirmThrough(oldest.deviceSequence, rejections, receivedAt)
                        }
                    }
                }
                val expected = server.state.copy()
                for (pending in pendingOperations(store, seed)) {
                    val result = applyOperation(expected, pending, ApplyContext.Local)
                    if (result is ApplyResult.Applied) expected.write(result.rowWrites)
                }
                assertEquals(expected.snapshot(), store.snapshot(), "seed $seed step $step")
            }
            store.close()
        }
    }

    /** The outbox, read through a second connection (the store's connection is busy only inside its own calls). */
    private suspend fun pendingOperations(store: SqliteHikiStore, seed: Int): List<Operation> {
        store.awaitIdle()
        val connection = BundledSQLiteDriver().open(File(directory, "rebase-$seed.db").absolutePath)
        val statement = connection.prepare("SELECT operation_json FROM outbox ORDER BY device_sequence")
        val operations = ArrayList<Operation>()
        while (statement.step()) operations.add(HikiJson.client.decodeFromString(Operation.serializer(), statement.getText(0)))
        statement.close()
        connection.close()
        return operations
    }
}
