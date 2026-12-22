package io.hiki.server

import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.operations.Operation
import io.hiki.core.sql.SqlValue
import io.hiki.core.sync.PushResult
import io.hiki.core.text.BlockText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlin.concurrent.Volatile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

/**
 * RTC R5.1 (docs/rtc-r5.md §4): typing leaves the log after its retention, folded into page activity; the first
 * release only counts (dry run); resends stay duplicates; departures are dated without the log. Common, so the native
 * release test (`:server:linuxX64ReleaseTest`) runs it too.
 */
class TextLogRetentionTest {
    private val secret = newServerSecret()
    private val clock = TestClock()
    private val dryRun = TextLogRetention(7.days, TextLogPruning.DryRun)
    private val deleting = TextLogRetention(7.days, TextLogPruning.Delete)

    private fun <Result> withService(dataDirectory: String = freshDataDirectory(), body: suspend (SyncService) -> Result): Result =
        runBlocking {
            SystemFileSystem.createDirectories(Path(dataDirectory))
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val service = SyncService.open(openSqlDriver(dataDirectory, SERVER_DATABASE_FILE), scope, secret = secret, clock = clock )
            try {
                body(service)
            } finally {
                service.close()
                scope.cancel()
            }
        }

    /** A page with a block, then [typed] typing operations, a rename between them, and the operations in push order. */
    private class History(val operations: List<Operation>, val typing: List<Operation>, val page: PageId)

    private suspend fun history(service: SyncService, device: TestDevice, typed: Int = 6): History {
        val page = PageId.generate()
        val block = BlockId.generate()
        val operations = ArrayList<Operation>()
        operations += device.operation(createPage(page), createBlock(block, page, "x"))
        val state = BlockText.seed("x", 1)
        val typing = ArrayList<Operation>()
        repeat(typed) { index ->
            if (index == typed / 2) operations += device.operation(Change.PageRename(page, "renamed"))
            val delta = if (index == typed - 1) state.delete(0, 1) else state.insert(device.deviceId, state.length, "ab")
            typing += device.operation(Change.BlockTextDelta(block, delta)).also { operations += it }
        }
        for (operation in operations) assertEquals(listOf(PushResult.Accepted), service.push(listOf(operation)))
        return History(operations, typing, page)
    }

    private suspend fun count(service: SyncService, sql: String): Long = service.runOnReader { executor -> executor.queryBlocking(sql) { it.long(0) }.single() }

    @Test
    fun theDryRunCountsAndFoldsButDeletesNothing() = withService { service ->
        val device = TestDevice()
        val history = history(service, device)
        clock.advance(8.days)
        service.push(listOf(device.operation(Change.PageRename(history.page, "later"))))
        val report = service.compactTextLog(dryRun)!!
        assertEquals(history.typing.size.toLong(), report.operations)
        assertEquals(1, report.devices)
        assertEquals(TextLogPruning.DryRun.wireName, report.mode)
        assertTrue(report.bytes > 0)
        assertEquals(history.operations.size + 1, service.log().operations.size, "nothing deleted")
        assertTrue("would delete ${history.typing.size} typing operations" in report.logLine(), report.logLine())
        // One bucket (one page, one author, one 10-minute bucket): every typing operation and its characters.
        assertEquals(1, count(service, "SELECT COUNT(*) FROM page_activity"))
        assertEquals(history.typing.size.toLong(), count(service, "SELECT operations FROM page_activity"))
        assertEquals(2L * (history.typing.size - 1), count(service, "SELECT chars_inserted FROM page_activity"))
        assertEquals(1, count(service, "SELECT chars_deleted FROM page_activity"))
        // The next run starts where this one stopped: nothing counted or folded twice; the total stays.
        val again = service.compactTextLog(dryRun)!!
        assertEquals(0, again.operations)
        assertEquals(history.typing.size.toLong(), again.totalOperations)
        assertEquals(history.typing.size.toLong(), count(service, "SELECT operations FROM page_activity"))
        assertEquals(again, service.health().textLog, "the admin sees the last run")
    }

    @Test
    fun deletingKeepsResendsDuplicatesAndTheRestOfTheLog() = withService { service ->
        val device = TestDevice()
        val history = history(service, device)
        clock.advance(8.days)
        val latest = device.operation(Change.PageRename(history.page, "later"))
        service.push(listOf(latest))
        // A dry run first (the first release), then deleting (the next): the switch folds nothing twice.
        service.compactTextLog(dryRun)
        val report = service.compactTextLog(deleting)!!
        assertEquals(history.typing.size.toLong(), report.operations)
        val kept = service.log().operations.map { it.operation.operationId }
        assertEquals((history.operations - history.typing.toSet() + latest).map { it.operationId }, kept, "structure stays, typing goes")
        assertEquals(history.typing.size.toLong(), count(service, "SELECT operations FROM page_activity"))
        // Every resend is a duplicate: deleted ones by the device's bound, kept ones by their id.
        for (operation in history.operations + latest) assertEquals(listOf(PushResult.Duplicate), service.push(listOf(operation)), operation.changes.first().kind)
        assertEquals(listOf(PushResult.Duplicate), service.push(history.typing.reversed()).distinct())
        assertEquals(0, service.health().counters.pushesOutOfOrder)
        assertEquals(listOf(PushResult.Accepted), service.push(listOf(device.operation(Change.PageRename(history.page, "next")))))
        assertTrue("deleted ${history.typing.size} typing operations" in report.logLine(), report.logLine())
    }

    @Test
    fun recentTypingAndTheLatestOperationStay() = withService { service ->
        val device = TestDevice()
        val history = history(service, device, typed = 4)
        // Typing only, older than the retention: everything but the log's latest operation goes.
        clock.advance(8.days)
        service.compactTextLog(deleting)
        val expected = history.operations.filter { it !in history.typing || it == history.typing.last() }
        assertEquals(expected.map { it.operationId }, service.log().operations.map { it.operation.operationId })
        val latestSequence = service.latestSequence()
        // Typing younger than the retention stays.
        val fresh = history(service, device, typed = 2)
        clock.advance(1.days)
        // Only the old latest operation goes now (it is no longer the latest); the fresh typing stays.
        assertEquals(1, service.compactTextLog(deleting)!!.operations)
        assertTrue(service.log().operations.map { it.operation.operationId }.containsAll(fresh.typing.map { it.operationId }))
        assertTrue(service.latestSequence() > latestSequence)
    }

    @Test
    fun theLatestSequenceSurvivesARestartAfterPruning() {
        val dataDirectory = freshDataDirectory()
        val device = TestDevice()
        val latest = withService(dataDirectory) { service ->
            history(service, device, typed = 3)
            clock.advance(8.days)
            service.compactTextLog(deleting)
            service.latestSequence()
        }
        withService(dataDirectory) { service ->
            assertEquals(latest, service.latestSequence())
            assertEquals(listOf(PushResult.Accepted), service.push(listOf(device.operation(createPage()))))
            assertEquals(latest + 1, service.latestSequence())
        }
    }

    @Test
    fun offLeavesTheLogAlone() = withService { service ->
        val device = TestDevice()
        val history = history(service, device)
        clock.advance(8.days)
        assertNull(service.compactTextLog(TextLogRetention.OFF))
        assertEquals(history.operations.size, service.log().operations.size)
        assertEquals(0, count(service, "SELECT COUNT(*) FROM page_activity"))
    }

    /**
     * The bookkeeping bug: departures were dated by the log, so a log shortened by its operation count (or by pruned
     * typing) never let them go. Now `sequence_times` dates them.
     */
    @Test
    fun departuresAreDatedWithoutTheLog() = withService { service ->
        val device = TestDevice()
        val first = PageId.generate()
        val second = PageId.generate()
        val block = BlockId.generate()
        service.push(listOf(device.operation(createPage(first), createPage(second, key = "a1"), createBlock(block, first, "x"))))
        service.push(listOf(device.operation(Change.BlockMove(block, second, position("a0")))))
        assertEquals(1, count(service, "SELECT COUNT(*) FROM row_departures"))
        clock.advance(50.days)
        service.push(listOf(device.operation(Change.PageRename(first, "b"))))
        service.compact(maxOperations = 1, textRetention = TextLogRetention.OFF)
        clock.advance(50.days)
        service.push(listOf(device.operation(Change.PageRename(first, "c"))))
        // The log now starts 50 days ago, the departure is 100 days old.
        service.compact(textRetention = TextLogRetention.OFF)
        assertEquals(0, count(service, "SELECT COUNT(*) FROM row_departures"), "pruned although the log doesn't reach back")
        // The dating keeps one row before the 90 days (the proof that history reaches back) and the later ones.
        assertEquals(3, count(service, "SELECT COUNT(*) FROM sequence_times"))
    }

    @Test
    fun theAgeLimitAndPageActivityUseTheDating() = withService { service ->
        val device = TestDevice()
        val history = history(service, device, typed = 2)
        service.compactTextLog(dryRun)
        clock.advance(8.days)
        service.compactTextLog(dryRun)
        assertEquals(1, count(service, "SELECT COUNT(*) FROM page_activity"))
        clock.advance(91.days)
        service.push(listOf(device.operation(Change.PageRename(history.page, "later"))))
        service.compact(textRetention = TextLogRetention.OFF)
        assertEquals(1, service.log().operations.size, "older than 90 days: gone")
        assertEquals(0, count(service, "SELECT COUNT(*) FROM page_activity"), "page activity is kept 90 days")
    }

    @Test
    fun devicesRememberTheirAuthorWithoutTheLog() = withService { service ->
        val device = TestDevice()
        history(service, device, typed = 2)
        clock.advance(8.days)
        service.compactTextLog(deleting)
        service.compact(maxOperations = 0, textRetention = TextLogRetention.OFF)
        val author = service.runOnReader { executor ->
            executor.queryBlocking("SELECT author_id FROM devices WHERE device_id = ?", listOf(SqlValue.Text(device.deviceId.value))) { it.textOrNull(0) }.single()
        }
        assertEquals(LOCAL_OWNER_PRINCIPAL, author)
    }

    @Test
    fun foldingCountsPerPageAuthorAndBucket() {
        val device = TestDevice()
        val state = BlockText.seed("hello", 1)
        val insert = state.insert(device.deviceId, 5, " world")
        val delete = state.delete(0, 2)
        val operation = device.operation(Change.BlockTextDelta(BlockId("b1"), insert), Change.BlockTextDelta(BlockId("b2"), delete), Change.BlockTextDelta(BlockId("gone"), insert))
        assertTrue(TextLogFolding.isTyping(operation))
        assertTrue(!TextLogFolding.isTyping(device.operation(Change.BlockTextDelta(BlockId("b1"), insert), Change.PageRename(PageId.generate(), "t"))))
        val sums = HashMap<TextLogFolding.Key, TextLogFolding.Sums>()
        val at = Instant.parse("2026-11-16T10:07:30Z").toEpochMilliseconds()
        TextLogFolding.fold(operation, "u:anna", at, mapOf("b1" to "p1", "b2" to "p1")::get, sums)
        TextLogFolding.fold(operation, null, at + 1.hours.inWholeMilliseconds, mapOf("b1" to "p1")::get, sums)
        val bucket = Instant.parse("2026-11-16T10:00:00Z").toEpochMilliseconds()
        assertEquals(TextLogFolding.Sums(1, 6, 2), sums[TextLogFolding.Key("p1", "u:anna", bucket)])
        assertEquals(TextLogFolding.Sums(1, 6, 0), sums[TextLogFolding.Key("p1", "", bucket + 1.hours.inWholeMilliseconds)])
        assertEquals(2, sums.size)
    }

    @Test
    fun theSettingsComeFromTheEnvironment() {
        fun settings(vararg values: Pair<String, String>) = TextLogRetention.fromEnvironment(read = values.toMap()::get)
        assertEquals(TextLogRetention(7.days, TextLogPruning.Delete), settings(), "since the release after the dry run: deleting after 7 days")
        assertEquals(TextLogRetention(7.days, TextLogPruning.DryRun), settings("HIKI_LOG_TEXT_PRUNING" to "dry-run"))
        assertEquals(TextLogRetention(1.days, TextLogPruning.Delete), settings("HIKI_LOG_TEXT_RETENTION" to "24h", "HIKI_LOG_TEXT_PRUNING" to "delete"))
        assertNull(settings("HIKI_LOG_TEXT_RETENTION" to "off").keep)
        val warnings = ArrayList<String>()
        assertEquals(TextLogRetention.DEFAULT, TextLogRetention.fromEnvironment(read = mapOf("HIKI_LOG_TEXT_RETENTION" to "-3d", "HIKI_LOG_TEXT_PRUNING" to "yes")::get, warn = { warnings += it }))
        assertEquals(2, warnings.size)
    }

    /** A clock the tests move forward (retention). */
    private class TestClock : Clock {
        @Volatile
        private var current: Instant = Instant.parse("2026-11-16T10:00:00Z")

        override fun now(): Instant = current

        fun advance(duration: kotlin.time.Duration) {
            current += duration
        }
    }
}
