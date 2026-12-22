package io.hiki.server

import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.sync.PushResult
import io.hiki.core.sync.SyncApi
import io.hiki.core.sync.SyncErrors
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlin.concurrent.Volatile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Clock
import kotlin.time.Instant

/** The writer, the log, the feed's bookkeeping and compaction without HTTP. */
class SyncServiceTest {
    /** One secret for every service of a test (the real server keeps it in `server-secret.key`). */
    private val secret = newServerSecret()
    private val clock = TestClock()

    private fun <Result> withService(dataDirectory: String = freshDataDirectory(), body: suspend (SyncService) -> Result): Result =
        runBlocking {
            SystemFileSystem.createDirectories(Path(dataDirectory))
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val service = SyncService.open(openSqlDriver(dataDirectory, SERVER_DATABASE_FILE), scope, secret = secret, clock = clock)
            try {
                body(service)
            } finally {
                service.close()
                scope.cancel()
            }
        }

    @Test
    fun concurrentPushesGetGapFreeSequencesAndOwnResults() = withService { service ->
        val deviceCount = 12
        val operationsPerDevice = 30
        val pageId = PageId.generate()
        val setup = TestDevice()
        service.push(listOf(setup.operation(createPage(pageId))))
        val devices = List(deviceCount) { TestDevice() }
        // Every device pushes its operations in small batches, concurrently with the others, and resends the last
        // operation of the previous batch, so groups contain duplicates.
        val results = devices.map { device ->
            CoroutineScope(Dispatchers.Default).async {
                val operations = List(operationsPerDevice) { device.operation(createBlock(BlockId.generate(), pageId, "x")) }
                operations.chunked(3).withIndex().flatMap { (batchIndex, batch) ->
                    val resent = if (batchIndex == 0) emptyList() else listOf(operations[batchIndex * 3 - 1])
                    val pushResults = service.push(resent + batch)
                    pushResults.drop(resent.size).also { accepted ->
                        if (resent.isNotEmpty()) assertIs<PushResult.Duplicate>(pushResults.first())
                        assertTrue(accepted.all { it is PushResult.Accepted }, "$accepted")
                    }
                }
            }
        }.awaitAll().flatten()
        assertEquals(deviceCount * operationsPerDevice, results.count { it == PushResult.Accepted })
        assertEquals(deviceCount * operationsPerDevice + 1L, service.latestSequence())
        val log = service.log()
        assertEquals((1L..deviceCount * operationsPerDevice + 1L).toList(), log.operations.map { it.serverSequence }, "gap-free")
        assertEquals(deviceCount * operationsPerDevice + 1L, service.feedOf().end.rowCount, "the page and every block")
    }

    @Test
    fun stateSurvivesARestart() {
        val dataDirectory = freshDataDirectory()
        val device = TestDevice()
        val pageId = PageId.generate()
        val workspaceId = withService(dataDirectory) { service ->
            service.push(listOf(device.operation(createPage(pageId)), device.operation(Change.PageRename(pageId, "2"))))
            service.workspaceId
        }
        withService(dataDirectory) { service ->
            assertEquals(workspaceId, service.workspaceId)
            assertEquals(2, service.latestSequence())
            assertEquals(listOf(PushResult.Accepted), service.push(listOf(device.operation(Change.PageRename(pageId, "3")))))
        }
    }

    @Test
    fun compactionKeepsLateResendsDuplicates() = withService { service ->
        val device = TestDevice()
        val pageId = PageId.generate()
        val operations = listOf(device.operation(createPage(pageId))) + (1..9).map { device.operation(Change.PageRename(pageId, "$it")) }
        service.push(operations)
        assertEquals(8, service.compact(maxOperations = 3))
        assertEquals(listOf(8L, 9L, 10L), service.log().operations.map { it.serverSequence })
        // Compacting again with a looser bound never lowers the bound.
        assertEquals(8, service.compact(maxOperations = 100))
        // A late resend: compacted or not, it is a duplicate.
        assertEquals(PushResult.Duplicate, service.push(listOf(operations[2])).single())
        assertEquals(PushResult.Duplicate, service.push(listOf(operations[8])).single())
    }

    /** docs/rtc-r5.md §4.3: the log split into typing and other operations, and the largest text states. */
    @Test
    fun textStorageCountsTypingOperationsAndStates() = withService { service ->
        val device = TestDevice()
        val pageId = PageId.generate()
        val blockId = BlockId.generate()
        val plainBlockId = BlockId.generate()
        service.push(listOf(device.operation(createPage(pageId), createBlock(blockId, pageId, "draft"), createBlock(plainBlockId, pageId, "plain", key = "a1"))))
        val empty = service.textStorage()
        assertEquals(0, empty.textOperations)
        assertEquals(1, empty.otherOperations)
        assertEquals(0, empty.blocksWithState)
        val state = io.hiki.core.text.BlockText.seed("draft", 1)
        service.push(listOf(device.operation(Change.BlockTextDelta(blockId, state.insert(device.deviceId, 5, " typed")))))
        val metrics = service.textStorage()
        assertEquals(1, metrics.textOperations)
        assertTrue(metrics.textOperationBytes > 0)
        assertEquals(1, metrics.otherOperations)
        assertEquals(1, metrics.blocksWithState)
        val largest = metrics.largestStates.single()
        assertEquals(blockId.value, largest.blockId)
        assertEquals(11, largest.textLength)
        assertTrue(largest.stateBytes in (io.hiki.core.text.TextCodec.encode(state).size - 2L)..io.hiki.core.text.TextCodec.encode(state).size.toLong())
        assertTrue(metrics.logLine("w1").startsWith("Text storage w1: log 1 text ops"))
    }

    @Test
    fun compactionKeepsTheLatestOperation() = withService { service ->
        val device = TestDevice()
        service.push(listOf(device.operation(createPage()), device.operation(createPage())))
        assertEquals(2, service.compact(maxOperations = 0))
        assertEquals(listOf(2L), service.log().operations.map { it.serverSequence })
    }

    /** A18, offline-first: compacting the log never costs a device its incremental feed (no `410` any more). */
    @Test
    fun anOldCursorStillSyncsIncrementallyAfterCompaction() = withService { service ->
        val device = TestDevice()
        val pageId = PageId.generate()
        service.push(listOf(device.operation(createPage(pageId)), device.operation(createPage(PageId.generate(), key = "a1"))))
        val before = service.feedOf(device.deviceId)
        service.push(listOf(device.operation(Change.PageRename(pageId, "b")), device.operation(Change.PageRename(pageId, "c"))))
        service.compact(maxOperations = 1)
        val after = service.feedOf(device.deviceId, before.cursor)
        assertFalse(after.access.replace)
        assertEquals(1, after.end.rowCount, "only the renamed page")
        assertEquals(4, after.end.confirmedDeviceSequence)
    }

    /**
     * A device offline for longer than the departures are kept (90 days) still gets an incremental feed of its scopes,
     * only without the "what changed" filter: every row of what it holds, never a reset of its local data.
     */
    @Test
    fun aCursorOlderThanTheRetentionGetsEveryRowOfItsScopesAgain() = withService { service ->
        val device = TestDevice()
        val first = PageId.generate()
        val second = PageId.generate()
        val block = BlockId.generate()
        service.push(listOf(device.operation(createPage(first), createPage(second, key = "a1"), createBlock(block, first, "x"))))
        val old = service.feedOf(device.deviceId)
        service.push(listOf(device.operation(Change.BlockMove(block, second, position("a0")))))
        clock.advanceDays(100)
        service.push(listOf(device.operation(Change.PageRename(first, "later"))))
        service.compact(feedRetention = 90.days, replicaRetention = 365.days)
        val stale = service.feedOf(device.deviceId, old.cursor)
        assertFalse(stale.access.replace, "not a reset: the device keeps its outbox and its rows")
        assertEquals(3, stale.end.rowCount, "every row of the kept scopes")
        assertEquals(1, service.health().counters.staleCursors)
    }

    /** A replica unused longer than its retention is forgotten: its device gets the whole state again, under its outbox. */
    @Test
    fun aForgottenReplicaGetsTheWholeState() = withService { service ->
        val device = TestDevice()
        service.push(listOf(device.operation(createPage())))
        val old = service.feedOf(device.deviceId)
        clock.advanceDays(100)
        service.push(listOf(device.operation(createPage(key = "a1"))))
        service.compact()
        val back = service.feedOf(device.deviceId, old.cursor)
        assertTrue(back.access.replace)
        assertEquals(2, back.end.rowCount)
    }

    /** A block moved to another page: a departure, and devices holding both pages simply get the row again. */
    @Test
    fun aMovedBlockIsSentWithItsNewPage() = withService { service ->
        val device = TestDevice()
        val first = PageId.generate()
        val second = PageId.generate()
        val block = BlockId.generate()
        service.push(listOf(device.operation(createPage(first), createPage(second, key = "a1"), createBlock(block, first, "x"))))
        val before = service.feedOf(device.deviceId)
        service.push(listOf(device.operation(Change.BlockMove(block, second, position("a0")))))
        val after = service.feedOf(device.deviceId, before.cursor)
        assertEquals(listOf(second), after.rows.filterIsInstance<io.hiki.core.model.Block>().map { it.pageId })
        assertTrue(after.lines.none { it.removeRow != null }, "both pages are held: nothing to remove")
    }

    /**
     * A restore (A33) starts a new incarnation: every old cursor is refused (the next feed replaces the device's rows),
     * and a device's outbox is accepted although its head is far beyond what the restored database saw (offline-first).
     */
    @Test
    fun aRestoredWorkspaceRefusesOldCursorsAndAcceptsEveryOutbox() {
        val dataDirectory = freshDataDirectory()
        val device = TestDevice()
        val pageId = PageId.generate()
        val cursor = withService(dataDirectory) { service ->
            service.push(listOf(device.operation(createPage(pageId))))
            service.feedOf(device.deviceId).cursor
        }
        // Operations 2..5 reached the server after the backup and are lost with the restore.
        repeat(4) { device.operation(Change.PageRename(pageId, "lost $it")) }
        val restoredDriver = openSqlDriver(dataDirectory, SERVER_DATABASE_FILE)
        startNewIncarnation(restoredDriver)
        restoredDriver.close()
        withService(dataDirectory) { service ->
            val feed = service.feedOf(device.deviceId, cursor)
            assertTrue(feed.access.replace, "the old cursor names a history that no longer exists")
            val next = device.operation(Change.PageRename(pageId, "after the restore"))
            assertEquals(6, next.deviceSequence)
            assertEquals(listOf(PushResult.Accepted), service.push(listOf(next)), "not out of order")
        }
    }

    /** A18 step 5: a feed that adds scopes stores the next CVR generation; presenting it acknowledges it. */
    @Test
    fun newScopesMakeANewGenerationThatTheNextCursorAcknowledges() = withService { service ->
        val device = TestDevice()
        service.push(listOf(device.operation(createPage())))
        val first = service.feedOf(device.deviceId)
        service.push(listOf(device.operation(createPage(key = "a1"))))
        val second = service.feedOf(device.deviceId, first.cursor)
        assertEquals(1, second.end.rowCount, "the new page's scope is backfilled")
        val third = service.feedOf(device.deviceId, second.cursor)
        assertEquals(0, third.end.rowCount)
        assertEquals(4, service.health().replicas.single().scopeCount, "two pages, each with its values scope (accounts.md A16, pageValues)")
    }

    @Test
    fun memoryIsReleasedOnceAfterABurst() = testApplication {
        val releases = ReleaseCounter()
        application {
            installMemoryReleaser(idleTime = 50.milliseconds) { releases.count++ }
            routing { get("/ping") { call.respondText("pong") } }
        }
        val client = createClient { }
        withContext(Dispatchers.Default) {
            delay(200)
            assertEquals(0, releases.count, "no calls, nothing to release")
            repeat(5) { client.get("/ping") }
            delay(400)
            assertEquals(1, releases.count, "released once after the burst")
            delay(200)
            assertEquals(1, releases.count, "not again while idle")
        }
    }

    private class ReleaseCounter {
        @Volatile
        var count = 0
    }

    /** A clock the tests move forward (retention). */
    private class TestClock : Clock {
        @Volatile
        private var current: Instant = Instant.parse("2026-11-16T10:00:00Z")

        override fun now(): Instant = current

        fun advanceDays(days: Int) {
            current += days.days
        }
    }
}
