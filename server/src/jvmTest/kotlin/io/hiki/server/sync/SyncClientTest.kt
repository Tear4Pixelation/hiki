package io.hiki.server.sync

import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.CONFLICT_COPY_PREFIX
import io.hiki.core.operations.BlockTexts
import io.hiki.core.operations.Change
import io.hiki.core.operations.RejectionReason
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.model.DeviceId
import io.hiki.core.operations.CoreProtocol
import io.hiki.core.operations.HikiJson
import io.hiki.core.operations.Operation
import io.hiki.core.sync.FeedLine
import io.hiki.core.sync.FullWorkspaceRules
import io.hiki.core.sync.PushResult
import io.hiki.core.sync.recoverableChangesMarkdown
import io.hiki.storage.BlockedReason
import io.hiki.storage.RejectedOperation
import io.hiki.storage.SyncOverview
import io.hiki.storage.SyncStatus
import io.hiki.storage.overview
import io.hiki.storage.SqliteHikiStore
import io.hiki.storage.SubmitResult
import io.hiki.storage.SyncClient
import io.hiki.storage.SyncCycleOutcome
import io.hiki.storage.SyncPhase
import io.hiki.storage.SyncTransport
import io.hiki.storage.SyncTransportException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** SyncClient against the real SyncService, in process (docs/operations.md §6.3, §6.4, §7, accounts.md A18). */
class SyncClientTest {
    private val directory: File = Files.createTempDirectory("hiki-sync-test").toFile()
    private val server = RestartableServer(File(directory, "server").apply { mkdirs() })
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val stores = ArrayList<SqliteHikiStore>()

    @AfterTest
    fun cleanUp() = runBlocking<Unit> {
        stores.forEach { it.close() }
        server.close()
        scope.cancel()
        directory.deleteRecursively()
        Unit
    }

    private inner class Client(val name: String, transportFor: (InProcessTransport) -> SyncTransport = { it }) {
        val transport = InProcessTransport({ server.service })
        val rejected = ArrayList<RejectedOperation>()
        var store: SqliteHikiStore = runBlocking { openClientStore(File(directory, "$name.db")) }.also(stores::add)
        private val wrapped = transportFor(transport)
        var sync = SyncClient(store, wrapped, scope, onOperationsRejected = { rejected += it })

        /** The app quits and starts again: the store is closed and reopened, a new sync client starts. */
        suspend fun restartApp() {
            store.close()
            stores.remove(store)
            store = openClientStore(File(directory, "$name.db")).also(stores::add)
            sync = SyncClient(store, wrapped, scope, onOperationsRejected = { rejected += it })
        }

        suspend fun syncOnce(): SyncCycleOutcome.Synced = assertIs<SyncCycleOutcome.Synced>(sync.syncOnce())
    }

    private val topPage = PageId.generate()
    private val otherPage = PageId.generate()
    private val blockId = BlockId.generate()
    private fun position(key: String) = FractionalIndex(key)

    @Test
    fun twoClientsWorkingOfflineConvergeWithAConflictCopy() = runBlocking<Unit> {
        val laptop = Client("laptop")
        val phone = Client("phone")
        laptop.store.commit(Change.PageCreate(topPage, null, position("a0"), "Top"), Change.BlockCreate(blockId, topPage, position("a0"), "draft"))
        laptop.syncOnce()
        phone.syncOnce()
        assertEquals(laptop.store.replicaState(), phone.store.replicaState())

        // Both offline: both edit the same block, each adds a page.
        phone.store.commit(Change.BlockEditText(blockId, "phone text", baseTextVersion = 1))
        phone.store.commit(Change.PageCreate(otherPage, null, position("a1"), "From phone"))
        laptop.store.commit(Change.BlockEditText(blockId, "laptop text", baseTextVersion = 1))
        laptop.store.commit(Change.PageRename(topPage, "Top (laptop)"))

        phone.syncOnce()
        laptop.syncOnce()
        phone.syncOnce()
        val serverState = server.service.replicaState()
        assertEquals(serverState, laptop.store.replicaState())
        assertEquals(serverState, phone.store.replicaState())
        val texts = serverState.blocks.map { it.text }.toSet()
        assertEquals(setOf("laptop text", CONFLICT_COPY_PREFIX + "phone text"), texts)
        assertEquals(0, laptop.store.pendingOperationCount())
        assertEquals(0, phone.store.pendingOperationCount())
    }

    /**
     * docs/rtc.md §2.4, the client rule: the editor's full-text write (here: making a word bold) becomes a delta of the
     * device's own ids in its writer, so the server merges it with someone else's concurrent typing (no conflict copy)
     * and the device's later typing, anchored on the characters its full-text write added, lands where it was typed.
     */
    @Test
    fun anEditorFullTextWriteMergesWithConcurrentTypingAndLaterTypingKeepsItsPlace() = runBlocking<Unit> {
        val laptop = Client("laptop")
        val phone = Client("phone")
        laptop.store.commit(Change.PageCreate(topPage, null, position("a0"), "Top"), Change.BlockCreate(blockId, topPage, position("a0"), "make this bold"))
        laptop.syncOnce()
        phone.syncOnce()
        suspend fun SqliteHikiStore.typeAt(index: (String) -> Int, text: String): SubmitResult.Committed {
            val state = BlockTexts.stateOf(loadAllBlocks().first { it.id == blockId })!!
            return commit(Change.BlockTextDelta(blockId, state.insert(deviceId, index(state.text), text)))
        }

        val bold = laptop.store.writer.submit(listOf(Change.BlockEditText(blockId, "make this **bold**", baseTextVersion = 1)), fullTextAsDeltas = true)
        assertIs<Change.BlockTextDelta>(assertIs<SubmitResult.Committed>(bold).operation.changes.single(), "written with the laptop's own ids")
        phone.store.typeAt({ 0 }, "Please ")
        phone.syncOnce()
        // Between "bold" and the closing "**", whose ids the laptop's own write chose.
        laptop.store.typeAt({ text -> text.lastIndexOf("**") }, "er")
        laptop.syncOnce()
        phone.syncOnce()

        val serverState = server.service.replicaState()
        assertEquals(serverState, laptop.store.replicaState())
        assertEquals(serverState, phone.store.replicaState())
        assertEquals(listOf("Please make this **bolder**"), serverState.blocks.map { it.text }, "merged in place, no conflict copy")
        assertTrue(laptop.rejected.isEmpty() && phone.rejected.isEmpty())
        assertEquals(0, laptop.store.pendingOperationCount())
    }

    /**
     * docs/rtc.md §2.5, "Deleting text you haven't seen": the laptop merges a block into the one above (Backspace) while
     * the phone's typing into it hasn't reached the laptop. The delete carries what the laptop had seen, so the server
     * copies only the phone's text, right after the deleted block; a delete of text the deleter had seen copies nothing.
     */
    @Test
    fun deletingABlockWithTypingTheDeleterHadNotSeenLeavesACopyOfJustThatTyping() = runBlocking<Unit> {
        val laptop = Client("laptop")
        val phone = Client("phone")
        val above = BlockId.generate()
        val below = BlockId.generate()
        laptop.store.commit(
            Change.PageCreate(topPage, null, position("a0"), "Top"),
            Change.BlockCreate(above, topPage, position("a0"), "first"),
            Change.BlockCreate(blockId, topPage, position("a1"), "second"),
            Change.BlockCreate(below, topPage, position("a2"), "third"),
        )
        laptop.syncOnce()
        phone.syncOnce()
        suspend fun SqliteHikiStore.typeAtEnd(target: BlockId, text: String) {
            val state = BlockTexts.stateOf(loadAllBlocks().first { it.id == target })!!
            commit(Change.BlockTextDelta(target, state.insert(deviceId, state.text.length, text)))
        }
        phone.store.typeAtEnd(blockId, "PHONE")
        phone.syncOnce()

        // The laptop hasn't pulled: Backspace at the start of "second" merges it into "first".
        val merge = laptop.store.writer.submit(
            listOf(Change.BlockEditText(above, "firstsecond", baseTextVersion = 1), Change.BlockDelete(blockId)),
            fullTextAsDeltas = true,
        )
        val delete = assertIs<SubmitResult.Committed>(merge).operation.changes.filterIsInstance<Change.BlockDelete>().single()
        assertTrue(delete.seen != null, "the writer adds the laptop's seen vector")
        laptop.syncOnce()
        phone.syncOnce()
        laptop.syncOnce()
        val serverState = server.service.replicaState()
        assertEquals(serverState, laptop.store.replicaState())
        assertEquals(serverState, phone.store.replicaState())
        val visible = serverState.blocks.filter { !it.deleted }.sortedBy { it.position }.map { it.text }
        assertEquals(listOf("firstsecond", CONFLICT_COPY_PREFIX + "PHONE", "third"), visible, "only the unseen typing, where the block was")

        // Seen before deleting: no copy.
        phone.store.typeAtEnd(below, "SEEN")
        phone.syncOnce()
        laptop.syncOnce()
        laptop.store.commit(Change.BlockDelete(below))
        laptop.syncOnce()
        phone.syncOnce()
        assertEquals(1, server.service.replicaState().blocks.count { it.text.startsWith(CONFLICT_COPY_PREFIX) })
        assertTrue(laptop.rejected.isEmpty() && phone.rejected.isEmpty())
    }

    @Test
    fun aServerRejectionRollsBackKeepsTheOperationAndReportsIt() = runBlocking<Unit> {
        val first = Client("first")
        val second = Client("second")
        first.store.commit(Change.PageCreate(topPage, null, position("a0"), "A"), Change.PageCreate(otherPage, null, position("a1"), "B"))
        first.syncOnce()
        second.syncOnce()
        // Cyclic moves made offline: A under B on one device, B under A on the other.
        first.store.commit(Change.PageMove(topPage, otherPage, position("a0")))
        val doomed = second.store.commit(Change.PageMove(otherPage, topPage, position("a0")))
        second.store.commit(Change.PageRename(otherPage, "B renamed"))
        first.syncOnce()
        val outcome = second.syncOnce()
        assertEquals(1, outcome.rejected)
        assertEquals(listOf(doomed.operation.operationId), second.rejected.map { it.operation.operationId })
        assertEquals(RejectionReason.Cycle, second.rejected.single().reason)
        assertEquals(server.service.replicaState(), second.store.replicaState())
        assertEquals("B renamed", second.store.loadAllPages().single { it.id == otherPage }.title, "later operations survive")
        assertEquals(null, second.store.loadAllPages().single { it.id == otherPage }.parentId, "the rejected move is undone")
        assertEquals(otherPage, second.store.loadAllPages().single { it.id == topPage }.parentId)
        assertEquals(1, second.sync.status.value.rejectedOperations)
    }

    /**
     * Regression (26.12.1.0, "1 change couldn't be saved … no longer have access to the page, or it no longer exists"
     * that kept coming back after **Done**): a refused change leaves the outbox at once, and once acknowledged it stops
     * keeping the status at "needs attention" for good, across later syncs and an app restart, while its content stays
     * kept for Export my changes. A later refusal needs attention again on its own.
     */
    @Test
    fun anAcknowledgedRejectionStaysDismissedAcrossSyncsAndRestarts() = runBlocking<Unit> {
        val first = Client("first")
        val second = Client("second")
        first.store.commit(Change.PageCreate(topPage, null, position("a0"), "Gone soon"), Change.PageCreate(otherPage, null, position("a1"), "Stays"))
        first.syncOnce()
        second.syncOnce()
        // The page is deleted for good on one device while the other, offline, still changes it.
        first.store.commit(Change.PageDelete(topPage))
        first.store.commit(Change.PagePurge(topPage))
        first.syncOnce()
        val refused = second.store.commit(Change.PageRename(topPage, "renamed offline"))
        second.syncOnce()
        assertEquals(listOf(RejectionReason.NotFound), second.rejected.map { it.reason })
        assertEquals(0, second.store.pendingOperationCount(), "the refused change left the outbox")
        assertEquals(1, second.sync.status.value.rejectedOperations)
        assertIs<SyncOverview.NeedsAttention>(second.sync.overview.value)

        // Done in "1 change couldn't be saved".
        second.sync.acknowledgeRejections(listOf(refused.operation.operationId))
        assertEquals(0, second.sync.status.value.rejectedOperations)
        assertIs<SyncOverview.UpToDate>(second.sync.overview.value)

        // Neither the next feed nor a reconnect brings it back, and it is not refused (nor reported) again.
        second.syncOnce()
        assertIs<SyncOverview.UpToDate>(second.sync.overview.value)
        second.restartApp()
        second.syncOnce()
        assertIs<SyncOverview.UpToDate>(second.sync.overview.value)
        assertEquals(1, second.rejected.size, "reported once")
        assertEquals(0, second.store.pendingOperationCount())
        // The content is still kept (Export my changes), marked as seen.
        val kept = second.store.syncStorage.rejectedOperations().single()
        assertEquals(refused.operation.operationId, kept.operation.operationId)
        assertTrue(kept.acknowledged)
        assertTrue("renamed offline" in recoverableChangesMarkdown(listOf(kept.operation), titleOf = { null }))

        // A new refusal needs attention by itself (the old one doesn't count again).
        first.store.commit(Change.PageDelete(otherPage))
        first.store.commit(Change.PagePurge(otherPage))
        first.syncOnce()
        second.store.commit(Change.PageRename(otherPage, "also refused"))
        second.syncOnce()
        assertEquals(1, (second.sync.overview.value as SyncOverview.NeedsAttention).unsavedChanges)
        assertEquals(2, second.store.syncStorage.rejectedOperations().size)
    }

    @Test
    fun aFreshClientWithOfflineDataStartsFromAWholeStateFeed() = runBlocking<Unit> {
        val first = Client("first")
        first.store.commit(Change.PageCreate(topPage, null, position("a0"), "Shared"), Change.BlockCreate(blockId, topPage, position("a0"), "one"))
        first.syncOnce()
        val fresh = Client("fresh")
        fresh.store.commit(Change.PageCreate(otherPage, null, position("a1"), "Made before the first sync"))
        val outcome = fresh.syncOnce()
        assertTrue(outcome.replaced)
        assertEquals(0, fresh.store.pendingOperationCount())
        assertEquals(server.service.replicaState(), fresh.store.replicaState())
        assertEquals(2, fresh.store.loadAllPages().size)
        first.syncOnce()
        assertEquals(fresh.store.replicaState(), first.store.replicaState())
    }

    /** Offline-first (A18): compaction of the server's log never sends a device back to a full download. */
    @Test
    fun aClientOfflineThroughCompactionSyncsIncrementallyAndKeepsItsOutbox() = runBlocking<Unit> {
        val lagging = Client("lagging")
        val busy = Client("busy")
        lagging.store.commit(Change.PageCreate(topPage, null, position("a0"), "Top"), Change.BlockCreate(blockId, topPage, position("a0"), "x"))
        lagging.syncOnce()
        busy.syncOnce()
        repeat(12) { busy.store.commit(Change.PageRename(topPage, "rename $it")) }
        busy.syncOnce()
        server.service.compact(maxOperations = 3)
        // Offline work of the lagging client, partly pushed already with a lost response.
        lagging.store.commit(Change.BlockEditText(blockId, "offline edit", baseTextVersion = 1))
        lagging.transport.faults.dropPushResponse = true
        assertFailsWith<SyncTransportException.Network> { lagging.sync.syncOnce() }
        lagging.transport.faults.clear()
        lagging.store.commit(Change.PageCreate(otherPage, null, position("a1"), "later"))
        val outcome = lagging.syncOnce()
        assertFalse(outcome.replaced, "an incremental feed, not a reset")
        assertEquals(0, lagging.store.pendingOperationCount())
        assertEquals(server.service.replicaState(), lagging.store.replicaState())
        assertEquals("offline edit", lagging.store.loadAllBlocks().single().text)
        busy.syncOnce()
        assertEquals(lagging.store.replicaState(), busy.store.replicaState())
    }

    @Test
    fun lostAndDuplicatedResponsesNeverApplyTwice() = runBlocking<Unit> {
        val client = Client("client")
        client.store.commit(Change.PageCreate(topPage, null, position("a0"), "Top"))
        client.transport.faults.duplicatePush = true
        client.syncOnce()
        client.transport.faults.clear()
        client.store.commit(Change.PageRename(topPage, "Renamed"))
        client.transport.faults.dropFeed = true
        assertFailsWith<SyncTransportException.Network> { client.sync.syncOnce() }
        client.transport.faults.clear()
        // The server computes the feed and stores the replica's next generation, but the answer never arrives.
        client.store.commit(Change.PageCreate(otherPage, null, position("a1"), "Second"))
        client.transport.faults.dropFeedResponse = true
        assertFailsWith<SyncTransportException.Network> { client.sync.syncOnce() }
        client.transport.faults.clear()
        client.syncOnce()
        assertEquals(3, server.service.latestSequence())
        assertEquals(server.service.replicaState(), client.store.replicaState())
        assertEquals(0, client.store.pendingOperationCount())
    }

    @Test
    fun aCutOffFeedIsDiscardedAndRetried() = runBlocking<Unit> {
        val first = Client("first")
        first.store.commit(Change.PageCreate(topPage, null, position("a0"), "Top"), Change.BlockCreate(blockId, topPage, position("a0"), "x"))
        first.syncOnce()
        val fresh = Client("fresh")
        fresh.transport.faults.cutFeed = true
        assertFailsWith<SyncTransportException.Protocol> { fresh.sync.syncOnce() }
        assertEquals(0, fresh.store.loadAllPages().size, "nothing of the broken download was used")
        fresh.transport.faults.clear()
        fresh.syncOnce()
        assertEquals(server.service.replicaState(), fresh.store.replicaState())
    }

    @Test
    fun aChangedWorkspaceBlocksUntilTheUserAdoptsIt() = runBlocking<Unit> {
        val client = Client("client")
        client.store.commit(Change.PageCreate(topPage, null, position("a0"), "Old server"))
        client.syncOnce()
        // The server is reset: a new database, a new workspace.
        server.restart(wipe = true)
        client.store.commit(Change.PageRename(topPage, "renamed offline"))
        client.store.commit(Change.PageCreate(otherPage, null, position("a1"), "new offline"))
        val blocked = assertIs<SyncCycleOutcome.Blocked>(client.sync.syncOnce())
        val reason = assertIs<BlockedReason.WorkspaceChanged>(blocked.reason)
        assertEquals(server.service.workspaceId, reason.serverWorkspaceId)
        assertIs<SyncPhase.Blocked>(client.sync.status.value.phase)
        assertIs<SyncOverview.NeedsAttention>(client.sync.overview.value)
        assertEquals(0, server.service.latestSequence(), "nothing was pushed before the user confirmed")

        client.sync.adoptServerWorkspace()
        client.syncOnce()
        assertEquals(server.service.replicaState(), client.store.replicaState())
        assertEquals(listOf(otherPage), client.store.loadAllPages().map { it.id }, "pages of the old workspace are gone")
        assertEquals(listOf(RejectionReason.NotFound), client.rejected.map { it.reason }, "the rename is kept as rejected")
        // Nothing typed is lost: "Export my changes" has the title.
        val export = recoverableChangesMarkdown(client.store.syncStorage.rejectedOperations().map { it.operation }, titleOf = { null })
        assertTrue("renamed offline" in export, export)
        assertEquals(1, (client.sync.overview.value as SyncOverview.NeedsAttention).unsavedChanges)
    }

    @Test
    fun aNewerServersFeedStopsSyncBeforeApplyingIt() = runBlocking<Unit> {
        val writer = Client("writer")
        writer.store.commit(Change.PageCreate(topPage, null, position("a0"), "Top"))
        writer.syncOnce()
        val reader = Client("reader") { inner -> NewerServerTransport(inner) }
        reader.store.commit(Change.PageCreate(otherPage, null, position("a1"), "local"))
        val blocked = assertIs<SyncCycleOutcome.Blocked>(reader.sync.syncOnce())
        assertEquals(BlockedReason.UpdateRequired, blocked.reason)
        assertEquals(setOf("local"), reader.store.loadAllPages().map { it.title }.toSet(), "local work continues, nothing applied")
        assertIs<SyncCycleOutcome.Blocked>(reader.sync.syncOnce(), "stays blocked")
    }

    /** docs/rtc.md §3: a newer server whose rows are compatible since this build's version (or older) keeps syncing. */
    @Test
    fun aNewerServersCompatibleFeedKeepsSyncing() = runBlocking<Unit> {
        val writer = Client("writer")
        writer.store.commit(Change.PageCreate(topPage, null, position("a0"), "Top"))
        writer.syncOnce()
        val compatible = Client("compatible") { inner -> NewerServerTransport(inner, compatibleSince = CoreProtocol.OPS_VERSION) }
        compatible.syncOnce()
        assertEquals(setOf("Top"), compatible.store.loadAllPages().map { it.title }.toSet())
        val legacyHeader = Client("legacy") { inner -> NewerServerTransport(inner, compatibleSince = null) }
        assertEquals(BlockedReason.UpdateRequired, assertIs<SyncCycleOutcome.Blocked>(legacyHeader.sync.syncOnce()).reason, "no field: serverOpsVersion decides")
    }

    @Test
    fun credentialAndVersionFailuresBlockInsteadOfRetrying() = runBlocking<Unit> {
        for ((failure, expected) in listOf(
            SyncTransportException.Unauthorized() to BlockedReason.Unauthorized,
            SyncTransportException.ServerTooOld() to BlockedReason.ServerTooOld,
            SyncTransportException.UpgradeRequired() to BlockedReason.UpdateRequired,
        )) {
            val client = Client("client-${expected::class.simpleName}") { FailingTransport(failure) }
            client.store.commit(Change.PageCreate(PageId.generate(), null, position("a0"), "x"))
            assertEquals(SyncCycleOutcome.Blocked(expected), client.sync.syncOnce())
            assertEquals(1, client.sync.status.value.pendingOperations)
            client.sync.resume()
        }
    }

    /**
     * Offline-first: a device offline for a long time with thousands of operations, restarted in between, syncs them
     * all in one cycle (pushed in batches) and converges with what others did meanwhile.
     */
    @Test
    fun aLongOfflineDeviceWithALargeOutboxSurvivesARestartAndSyncs() = runBlocking<Unit> {
        val offline = Client("offline")
        val other = Client("other")
        offline.store.commit(Change.PageCreate(topPage, null, position("a0"), "Top"), Change.BlockCreate(blockId, topPage, position("a0"), "x"))
        offline.syncOnce()
        other.syncOnce()
        val positions = FractionalIndex.nBetween(position("a0"), null, 1_500)
        repeat(1_500) { offline.store.commit(Change.BlockCreate(BlockId.generate(), topPage, positions[it], "offline line $it")) }
        offline.restartApp()
        repeat(1_500) { offline.store.commit(Change.PageRename(topPage, "title $it")) }
        repeat(20) { other.store.commit(Change.BlockEditText(blockId, "other device $it", baseTextVersion = 1)) }
        other.syncOnce()
        assertEquals(3_000, offline.store.pendingOperationCount(), "the outbox survived the restart")
        val outcome = offline.syncOnce()
        assertEquals(3_000, outcome.pushed)
        assertEquals(0, offline.store.pendingOperationCount())
        other.syncOnce()
        val serverState = server.service.replicaState()
        assertEquals(serverState, offline.store.replicaState())
        assertEquals(serverState, other.store.replicaState())
        assertEquals("title 1499", serverState.pages.single().title)
        assertEquals(1_501, serverState.blocks.size)
    }

    /**
     * A restore from a backup (A33, a new incarnation): the device's cursor is refused, so its rows are replaced by the
     * restored state (what the restore lost disappears from the device too), and its outbox, whose device sequences
     * are far beyond what the restored server saw, is accepted (offline-first: pending work survives).
     */
    @Test
    fun aServerRestoreReplacesTheRowsAndKeepsTheOutbox() = runBlocking<Unit> {
        val client = Client("client")
        client.store.commit(Change.PageCreate(topPage, null, position("a0"), "Before the backup"))
        client.syncOnce()
        val backup = server.backup()
        client.store.commit(Change.PageCreate(otherPage, null, position("a1"), "Lost with the restore"))
        client.syncOnce()
        val pending = PageId.generate()
        client.store.commit(Change.PageCreate(pending, null, position("a2"), "Written offline"))
        server.restore(backup)
        val outcome = client.syncOnce()
        assertTrue(outcome.replaced)
        assertEquals(0, client.store.pendingOperationCount())
        assertEquals(server.service.replicaState(), client.store.replicaState())
        assertEquals(setOf(topPage, pending), client.store.loadAllPages().map { it.id }.toSet())
    }

    /**
     * The platform's network signals (web: the browser's online/offline events, the liveness check): offline shows at
     * once, without a failing request; "back" syncs now instead of after the backoff (30 s here); a retry that can't
     * get through stays offline.
     */
    @Test
    fun networkSignalsShowOfflineAtOnceAndEndTheBackoff() = runBlocking<Unit> {
        var networkDown = false
        val client = Client("network")
        val unreachable = object : SyncTransport by client.transport {
            override suspend fun push(operationJsons: List<String>, expectedWorkspaceId: String?): List<PushResult> {
                if (networkDown) throw java.io.IOException("Network is unreachable")
                return client.transport.push(operationJsons, expectedWorkspaceId)
            }

            override suspend fun feed(cursor: String?, deviceId: DeviceId, expectedWorkspaceId: String?, consume: suspend (FeedLine) -> Unit) {
                if (networkDown) throw java.io.IOException("Network is unreachable")
                client.transport.feed(cursor, deviceId, expectedWorkspaceId, consume)
            }
        }
        val sync = SyncClient(client.store, unreachable, scope, retryPolicy = io.hiki.storage.RetryPolicy(30.seconds, 30.seconds))
        sync.start()
        withTimeout(10.seconds) { sync.overview.first { it is SyncOverview.UpToDate } }

        sync.reportUnreachable("No internet connection")
        assertEquals("No internet connection", assertIs<SyncOverview.Offline>(sync.overview.value).error)

        // The network really is down: the edit's cycle fails, and its backoff is 30 s; the device stays offline.
        networkDown = true
        client.store.commit(Change.PageCreate(topPage, null, position("a0"), "Written offline"))
        withTimeout(10.seconds) { sync.status.first { it.phase is SyncPhase.Retrying && it.pendingOperations == 1 && it.unreachable?.error == "Network is unreachable" } }
        assertIs<SyncOverview.Offline>(sync.overview.value)

        networkDown = false
        sync.reportReachable()
        withTimeout(10.seconds) { sync.overview.first { it is SyncOverview.UpToDate } }
        assertEquals(null, sync.status.value.unreachable)
        assertEquals(0, client.store.pendingOperationCount())
        sync.stop()
    }

    @Test
    fun theOverviewTellsOnlineOfflineAndAttention() {
        val now = kotlin.time.Instant.parse("2026-11-16T10:00:00Z")
        assertEquals(SyncOverview.Syncing(0), SyncStatus().overview(), "before the first sync")
        assertEquals(SyncOverview.UpToDate(now), SyncStatus(lastSyncedAt = now).overview())
        val offline = SyncStatus(phase = SyncPhase.Retrying("unreachable", now), pendingOperations = 7, lastSyncedAt = now).overview()
        assertEquals(SyncOverview.Offline(7, now, now, "unreachable"), offline)
        val blocked = SyncStatus(phase = SyncPhase.Blocked(BlockedReason.Unauthorized), pendingOperations = 2).overview()
        assertEquals(SyncOverview.NeedsAttention(2, BlockedReason.Unauthorized, 0), blocked)
        assertEquals(SyncOverview.NeedsAttention(0, null, 3), SyncStatus(lastSyncedAt = now, rejectedOperations = 3).overview())
    }

    /**
     * A35's limits (deploy.md D2): a 429 part-way through a long outbox stops the push without failing the cycle (the
     * feed confirms what got through, so nothing is sent twice) and asks for the server's Retry-After; a 413
     * `quotaExceeded` keeps the changes on the device, still brings the server's changes, and pauses pushing.
     */
    @Test
    fun pushLimitsStopThePushButNotTheFeed() = runBlocking<Unit> {
        var limit: SyncTransportException? = null
        // Pushes the server still takes before [limit] applies (null: none left as soon as a limit is set).
        var pushesBeforeLimit = 0
        val operationsSent = ArrayList<Int>()
        val limited = Client("limited") { inner ->
            object : SyncTransport by inner {
                override suspend fun push(operationJsons: List<String>, expectedWorkspaceId: String?): List<PushResult> {
                    val refusal = limit
                    if (refusal != null && pushesBeforeLimit-- <= 0) throw refusal
                    operationsSent += operationJsons.size
                    return inner.push(operationJsons, expectedWorkspaceId)
                }
            }
        }
        val other = Client("other")
        limited.store.commit(Change.PageCreate(topPage, null, position("a0"), "Top"))
        limited.syncOnce()
        other.syncOnce()
        val positions = FractionalIndex.nBetween(position("a0"), null, 250)
        repeat(250) { limited.store.commit(Change.BlockCreate(BlockId.generate(), topPage, positions[it], "line $it")) }
        // The first batch of 100 gets through, then the server's bucket is empty.
        operationsSent.clear()
        limit = SyncTransportException.RateLimited(7.seconds)
        pushesBeforeLimit = 1
        val stopped = limited.syncOnce()
        assertEquals(100, stopped.pushed)
        assertEquals(7.seconds, stopped.retryAfter, "the client is told to wait as long as the server asked")
        assertEquals(150, limited.store.pendingOperationCount(), "the feed confirmed the first batch; nothing is lost")
        assertIs<SyncPhase.Idle>(limited.sync.status.value.phase, "a rate limit is not a failure: not offline, no backoff")
        limit = null
        val resumed = limited.syncOnce()
        assertEquals(150, resumed.pushed)
        assertEquals(null, resumed.retryAfter)
        assertEquals(listOf(100, 100, 50), operationsSent, "batches of 100, nothing sent twice")
        assertEquals(0, limited.store.pendingOperationCount())

        // Over quota: the changes stay, the other device's changes still arrive, pushing pauses.
        limited.store.commit(Change.PageRename(topPage, "kept on the device"))
        other.store.commit(Change.BlockCreate(BlockId.generate(), topPage, position("a0"), "from the other device"))
        other.syncOnce()
        limit = SyncTransportException.QuotaExceeded()
        pushesBeforeLimit = 0
        val full = limited.syncOnce()
        assertEquals(0, full.pushed)
        assertTrue(limited.sync.status.value.storageFull)
        assertEquals(1, limited.store.pendingOperationCount())
        assertTrue(limited.store.loadAllBlocks().any { it.text == "from the other device" }, "the feed went on")
        operationsSent.clear()
        limit = null
        limited.syncOnce()
        assertEquals(emptyList(), operationsSent, "no push while paused")
        assertTrue(limited.sync.status.value.storageFull)
        limited.sync.resume()
        limited.syncOnce()
        assertEquals(listOf(1), operationsSent, "resume tries at once")
        assertFalse(limited.sync.status.value.storageFull)
        assertEquals(0, limited.store.pendingOperationCount())
    }

    /**
     * deploy.md D2 "When a workspace is full": the server takes only deletes ([FullWorkspaceRules], a mixed push refused
     * as a whole). The client then pushes its leading deletes alone, and moves deletes stuck behind refused changes to
     * the front where they touch nothing those touch, so the user can make room; a page's delete never passes work in
     * its subtree, a block's delete never passes work on its page. Nothing is sent out of order, and once there is room
     * again everything arrives with the same result as in the original order.
     */
    @Test
    fun aFullWorkspaceStillGetsTheDeletesThatCanSafelyGoFirst() = runBlocking<Unit> {
        var full = false
        val sent = ArrayList<List<String>>()
        val limited = Client("limited") { inner ->
            object : SyncTransport by inner {
                override suspend fun push(operationJsons: List<String>, expectedWorkspaceId: String?): List<PushResult> {
                    val operations = operationJsons.map { HikiJson.client.decodeFromString(Operation.serializer(), it) }
                    if (full && !operations.all(FullWorkspaceRules::mayPushWhenFull)) throw SyncTransportException.QuotaExceeded()
                    sent += operations.map { operation -> operation.changes.joinToString("+") { it.kind } }
                    return inner.push(operationJsons, expectedWorkspaceId)
                }
            }
        }
        val other = Client("other")
        val parent = PageId.generate()
        val child = PageId.generate()
        val existingBlock = BlockId.generate()
        limited.store.commit(
            Change.PageCreate(topPage, null, position("a0"), "A"), Change.PageCreate(otherPage, null, position("a1"), "B"),
            Change.PageCreate(parent, null, position("a2"), "P"), Change.PageCreate(child, parent, position("a0"), "C"),
            Change.BlockCreate(existingBlock, topPage, position("a0"), "on A"),
        )
        limited.syncOnce()
        other.syncOnce()
        sent.clear()

        full = true
        val newBlock = BlockId.generate()
        limited.store.commit(Change.PageRename(topPage, "A renamed"))           // refused while full
        limited.store.commit(Change.PageDelete(otherPage))                       // touches nothing above: may go first
        limited.store.commit(Change.BlockCreate(newBlock, child, position("a0"), "in C")) // refused
        limited.store.commit(Change.PageDelete(parent))                          // C is in P's subtree: waits
        limited.store.commit(Change.BlockDelete(existingBlock))                  // on A, renamed above: waits
        val refused = limited.syncOnce()
        assertEquals(0, refused.pushed)
        assertTrue(limited.sync.status.value.storageFull)
        assertEquals(emptyList(), sent, "the mixed push was refused as a whole")
        assertEquals(5, limited.store.pendingOperationCount(), "everything stays on the device")

        val deletes = limited.syncOnce()
        assertEquals(1, deletes.pushed)
        assertEquals(listOf(listOf("page.delete")), sent, "only the delete that may safely go first")
        assertEquals(null, limited.sync.status.value.warning, "nothing out of order")
        assertEquals(4, limited.store.pendingOperationCount())
        assertTrue(limited.sync.status.value.storageFull)
        other.syncOnce()
        assertTrue(other.store.loadEveryPage().single { it.id == otherPage }.deleted, "the delete reached the server")
        assertEquals("A", other.store.loadEveryPage().single { it.id == topPage }.title)
        // This device still shows everything it did, in its own order.
        val local = limited.store.loadEveryPage().associateBy { it.id }
        assertEquals("A renamed", local.getValue(topPage).title)
        assertTrue(local.getValue(parent).deleted && local.getValue(otherPage).deleted)
        assertTrue(limited.store.loadAllBlocks().any { it.id == newBlock })

        // Nothing more goes while full (the rest starts with a refused change); no request is even made.
        sent.clear()
        limited.syncOnce()
        assertEquals(emptyList(), sent)

        // Room again: the rest arrives in its order, and both devices agree.
        full = false
        limited.sync.resume()
        assertEquals(4, limited.syncOnce().pushed)
        assertEquals(listOf("page.rename", "block.create", "page.delete", "block.delete"), sent.flatten())
        assertEquals(0, limited.store.pendingOperationCount())
        assertFalse(limited.sync.status.value.storageFull)
        other.syncOnce()
        val pages = other.store.loadEveryPage().associateBy { it.id }
        assertEquals("A renamed", pages.getValue(topPage).title)
        assertTrue(pages.getValue(parent).deleted)
        val blocks = other.store.loadAllBlocks().associateBy { it.id }
        assertEquals(child, blocks.getValue(newBlock).pageId)
        assertTrue(blocks.getValue(existingBlock).deleted)
        assertEquals(limited.store.loadEveryPage().toSet(), other.store.loadEveryPage().toSet())
    }

    /**
     * A server newer than this build: its access line names a newer OPS_VERSION, and rows compatible since
     * [compatibleSince] (docs/rtc.md §3; null: a header without the field, as before OPS_VERSION 21).
     */
    private class NewerServerTransport(private val inner: SyncTransport, private val compatibleSince: Int? = CoreProtocol.OPS_VERSION + 1) :
        SyncTransport by inner {
        override suspend fun feed(cursor: String?, deviceId: DeviceId, expectedWorkspaceId: String?, consume: suspend (FeedLine) -> Unit) {
            inner.feed(cursor, deviceId, expectedWorkspaceId) { line ->
                val access = line.access
                val newer = access?.copy(serverOpsVersion = CoreProtocol.OPS_VERSION + 1, feedCompatibleSince = compatibleSince)
                consume(if (newer != null) line.copy(access = newer) else line)
            }
        }
    }

    private class FailingTransport(private val failure: SyncTransportException) : SyncTransport {
        override suspend fun push(operationJsons: List<String>, expectedWorkspaceId: String?): List<PushResult> = throw failure
        override suspend fun feed(cursor: String?, deviceId: DeviceId, expectedWorkspaceId: String?, consume: suspend (FeedLine) -> Unit) =
            throw failure
        override fun notifications(): Flow<Unit> = throw failure
    }
}
