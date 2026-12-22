package io.hiki.storage

import io.hiki.core.model.BlockId
import io.hiki.core.model.DeviceId
import io.hiki.core.model.OperationId
import io.hiki.core.model.PageId
import io.hiki.core.operations.BlockTexts
import io.hiki.core.operations.Change
import io.hiki.core.operations.ConfirmedOperation
import io.hiki.core.operations.InMemoryReplica
import io.hiki.core.operations.Operation
import io.hiki.core.operations.RejectionReason
import io.hiki.core.operations.ReplicaOutcome
import io.hiki.core.ordering.FractionalIndex
import io.hiki.storage.LiveIntegration.applyLive
import io.hiki.storage.LiveIntegration.rejoin
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Instant

/**
 * RTC R3's client integration of live operations (docs/rtc.md §3, §4.2): applied to the confirmed state inside a rebase
 * (pending typing stays on top and its before-images hold the live change, so a later unwind keeps it), joined into
 * older feed rows instead of being overwritten, and able to follow my own acknowledged but unconfirmed typing.
 */
class LiveIntegrationTest {
    private val directory = newTestDirectory()
    private val receivedAt = Instant.parse("2026-11-24T12:00:00Z")
    private val remoteDevice = DeviceId.generate()
    private var remoteDeviceSequence = 1L
    private val page = PageId.generate()
    private val block = BlockId.generate()

    @AfterTest
    fun deleteDirectory() {
        directory.deleteRecursively()
    }

    private fun remoteOperation(vararg changes: Change) = Operation(operationId = OperationId.generate(), deviceId = remoteDevice, deviceSequence = remoteDeviceSequence++, createdAt = receivedAt, changes = changes.toList())

    private suspend fun InMemoryReplica.rowsOf(operation: Operation, serverSequence: Long) =
        assertIs<ReplicaOutcome.Applied>(applyConfirmed(ConfirmedOperation(serverSequence, receivedAt, operation = operation))).rowWrites.map { it.after }

    /** The store and a server replica both holding [block] = "hello" (confirmed at server sequence 1). */
    private suspend fun storeAndServer(): Pair<SqliteHikiStore, InMemoryReplica> {
        val store = openTestStore(directory)
        val server = InMemoryReplica()
        val setup = remoteOperation(Change.PageCreate(page, null, FractionalIndex("a0"), "Page"), Change.BlockCreate(block, page, FractionalIndex("a0"), "hello"))
        val rows = server.rowsOf(setup, 1)
        store.writer.rebase { applyFeedRows(rows) }
        return store to server
    }

    private suspend fun SqliteHikiStore.text(): String = stateView.block(block)!!.text

    private suspend fun InMemoryReplica.remoteTyping(index: Int, typed: String): Operation {
        val state = BlockTexts.stateOf(state.block(block)!!)!!
        return remoteOperation(Change.BlockTextDelta(block, state.insert(remoteDevice, index, typed)))
    }

    /**
     * docs/rtc-r5.md §5 (live editor fuzz seed 266): a relay can land after a feed that already holds its operation. A
     * split replayed then moved the text that a later edit had joined back out again and restored the new block, so the
     * device kept rows the server never had. A move whose effect the confirmed state shows is left to the feed.
     */
    @Test
    fun aLateRelayOfAMoveTheFeedAlreadyHoldsIsNotAppliedAgain() = runTest {
        val (store, server) = storeAndServer()
        val tail = BlockId.generate()
        val stateBefore = BlockTexts.stateOf(server.state.block(block)!!)!!
        val split = remoteOperation(Change.BlockSplit(block, tail, FractionalIndex("a1"), stateBefore.idAt(1).toString(), seed = stateBefore.seedVersion))
        val splitRows = server.rowsOf(split, 2)
        // Later, someone joins the text back the old way (full text) and deletes the tail block.
        val rejoined = remoteOperation(
            Change.BlockEditText(block, "hello", server.state.block(block)!!.textVersion),
            Change.BlockDelete(tail),
        )
        val rejoinedRows = server.rowsOf(rejoined, 3)
        // The feed brings both before the split's relay arrives.
        store.writer.rebase { applyFeedRows(splitRows + rejoinedRows) }
        assertEquals("hello", store.text())
        assertNull(store.writer.rebase { applyLive(split, emptyList(), receivedAt) }.integrationResult, "the feed has it already")
        assertEquals(server.state.block(block), store.stateView.block(block))
        assertEquals(server.state.block(tail), store.stateView.block(tail))
        // A merge of a block in the trash already is left to the feed as well.
        val merge = remoteOperation(Change.BlockMerge(tail, into = block))
        assertNull(store.writer.rebase { applyLive(merge, emptyList(), receivedAt) }.integrationResult)
        assertEquals("hello", store.text())
    }

    @Test
    fun aLiveDeltaUnderPendingTypingStaysThroughLaterUnwinds() = runTest {
        val (store, server) = storeAndServer()
        val mine = store.commit(listOf(Change.BlockTextDelta(block, BlockTexts.stateOf(store.stateView.block(block)!!)!!.insert(store.deviceId, 5, " world"))))
        val live = server.remoteTyping(0, "Oh, ")
        val versions = store.writer.rebase { applyLive(live, emptyList(), receivedAt) }.integrationResult
        assertNotNull(versions)
        assertEquals("Oh, hello world", store.text())
        // The pending operation's before-images were recorded again on top of the live change: another rebase (a second
        // live operation, a feed) unwinds to a confirmed state that still holds it.
        store.writer.rebase { }
        assertEquals("Oh, hello world", store.text())
        // Rejecting my typing unwinds it alone: the live text is confirmed state.
        store.writer.rebase { rejectPending(mine.operation.operationId, RejectionReason.NotPossible, "", receivedAt) }
        assertEquals("Oh, hello", store.text())
        // The live apply counted the text version up, as the server's confirmed apply did.
        assertEquals(server.state.block(block)!!.textVersion + 1, store.stateView.block(block)!!.textVersion)
        store.close()
    }

    /** docs/rtc-r5.md §6: a live title delta under my pending title typing, then an older feed row: joined like block text. */
    @Test
    fun liveTitleTypingMergesWithPendingTitleTypingAndJoinsAnOlderFeedRow() = runTest {
        val (store, server) = storeAndServer()
        val olderRow = server.state.page(page)!!
        val mineDelta = io.hiki.core.operations.PageTitles.stateOf(store.stateView.page(page)!!)!!.insert(store.deviceId, 4, " B")
        store.commit(listOf(Change.PageTitleDelta(page, mineDelta)))
        val remoteState = io.hiki.core.operations.PageTitles.stateOf(server.state.page(page)!!)!!
        val live = remoteOperation(Change.PageTitleDelta(page, remoteState.insert(remoteDevice, 0, "My ")))
        val journal = LiveJournal()
        val requestedAt = journal.lastArrival()
        val arrival = journal.nextArrival()
        store.writer.rebase {
            applyLive(live, emptyList(), receivedAt)?.let { versions ->
                journal.record(LiveJournalEntry(arrival, live.changes, versions))
            }
        }
        assertEquals("My Page B", store.stateView.page(page)!!.title, "merged with my pending typing")
        val liveVersion = store.stateView.page(page)!!.titleVersion
        assertEquals(olderRow.titleVersion + 1, liveVersion, "a confirmed apply counts the title version up")
        store.writer.rebase {
            applyFeedRows(listOf(olderRow))
            rejoin(journal.after(requestedAt))
        }
        assertEquals("My Page B", store.stateView.page(page)!!.title, "the older row joined, not overwritten")
        store.close()
    }

    @Test
    fun anOlderFeedRowJoinsTheLiveTextInsteadOfDroppingIt() = runTest {
        val (store, server) = storeAndServer()
        val olderRow = server.state.block(block)!!
        val journal = LiveJournal()
        val requestedAt = journal.lastArrival()
        val live = server.remoteTyping(5, "!")
        val arrival = journal.nextArrival()
        store.writer.rebase {
            applyLive(live, emptyList(), receivedAt)?.let { versions ->
                journal.record(LiveJournalEntry(arrival, live.changes.filterIsInstance<Change.BlockTextDelta>(), versions))
            }
        }
        assertEquals("hello!", store.text())
        val liveVersion = store.stateView.block(block)!!.textVersion
        // A feed requested before the live operation arrived brings the block as it was: joined, not overwritten.
        store.writer.rebase {
            applyFeedRows(listOf(olderRow))
            rejoin(journal.after(requestedAt))
        }
        assertEquals("hello!", store.text())
        assertEquals(liveVersion, store.stateView.block(block)!!.textVersion, "the larger text version")
        // That feed's integration forgets nothing newer; a feed requested after the arrival holds it, so the entry goes.
        journal.forgetThrough(requestedAt)
        assertEquals(1, journal.after(requestedAt).size)
        journal.forgetThrough(arrival)
        assertEquals(emptyList(), journal.after(0))
        store.close()
    }

    /**
     * Enter, then typing at once (live: the feed confirming the create comes lazily): the delta typed into the still
     * unconfirmed block seeds the same ids as the server's confirmed block, so the server takes it.
     */
    @Test
    fun typingIntoABlockWhoseCreateIsNotConfirmedYetIsAcceptedByTheServer() = runTest {
        val (store, server) = storeAndServer()
        val created = BlockId.generate()
        val create = store.commit(listOf(Change.BlockCreate(created, page, FractionalIndex("a5"), "tail")))
        val typing = store.commit(listOf(Change.BlockTextDelta(created, BlockTexts.stateOf(store.stateView.block(created)!!)!!.insert(store.deviceId, 0, "new "))))
        server.rowsOf(create.operation, 2)
        val rows = server.rowsOf(typing.operation, 3)
        assertEquals("new tail", rows.filterIsInstance<io.hiki.core.model.Block>().single().text)
        store.close()
    }

    @Test
    fun typingRightAfterMyAcknowledgedTypingAppliesWithMyDeltasFirst() = runTest {
        val (store, server) = storeAndServer()
        val myDelta = Change.BlockTextDelta(block, BlockTexts.stateOf(store.stateView.block(block)!!)!!.insert(store.deviceId, 5, "X"))
        val mine = store.commit(listOf(myDelta))
        // The server accepted it (acknowledged); its feed hasn't come yet. Another device types right after my X.
        server.rowsOf(mine.operation, 2)
        val live = server.remoteTyping(6, "Y")
        assertNull(store.writer.rebase { applyLive(live, emptyList(), receivedAt) }.integrationResult, "my X isn't confirmed here yet")
        assertEquals("helloX", store.text())
        assertNotNull(store.writer.rebase { applyLive(live, listOf(myDelta), receivedAt) }.integrationResult)
        assertEquals("helloXY", store.text())
        assertEquals(1, store.pendingOperationCount(), "my operation stays pending until the feed confirms it")
        store.close()
    }
}
