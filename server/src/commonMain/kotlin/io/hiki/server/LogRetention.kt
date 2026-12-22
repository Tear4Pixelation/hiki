package io.hiki.server

import io.hiki.core.operations.Change
import io.hiki.core.operations.HikiJson
import io.hiki.core.operations.Operation
import io.hiki.core.sql.SqlValue
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlin.concurrent.Volatile
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days

/**
 * RTC R5.1, operation-log compaction (docs/rtc-r5.md §4, workspace schema 20). Server-only tables, never in the feed:
 *
 * - `sequence_times(minute, first_sequence)`: the first server sequence committed in each minute that had commits.
 *   Dates row departures and the log's age limit **without the log** (the log loses typing after 7 days, and the
 *   operation count limit can shorten it below 90 days; before schema 20 departures were then never pruned and
 *   `row_departures` grew forever). Kept 90 days, plus the newest row before that (the proof that history reaches back).
 * - `page_activity(page_id, author_id, bucket_start, …)`: pruned typing (`block.textDelta` operations) folded into
 *   10-minute buckets per page and author ("Anna edited, 14:00–14:20", A22 history). Kept 90 days; nothing reads it
 *   until page history is built.
 * - `devices.author_id`: the principal of each device's newest logged operation, so conflict-copy labels
 *   (rtc.md §2.5 "Labels") and file uploaders (images.md) don't depend on the log still holding that operation.
 */
internal object LogRetentionSchema {
    /** What schema 20 adds (also part of a new database). */
    val tables: List<String> = listOf(
        """CREATE TABLE IF NOT EXISTS sequence_times(
            minute INTEGER PRIMARY KEY NOT NULL,
            first_sequence INTEGER NOT NULL)""",
        """CREATE TABLE IF NOT EXISTS page_activity(
            page_id TEXT NOT NULL,
            author_id TEXT NOT NULL,
            bucket_start INTEGER NOT NULL,
            operations INTEGER NOT NULL,
            chars_inserted INTEGER NOT NULL,
            chars_deleted INTEGER NOT NULL,
            PRIMARY KEY(page_id, author_id, bucket_start))""",
        "CREATE INDEX IF NOT EXISTS page_activity_bucket ON page_activity(bucket_start)",
        "ALTER TABLE devices ADD COLUMN author_id TEXT",
    )

    /**
     * Schema 19 → 20 on an existing file: dates every logged minute (so departures already older than 90 days can be
     * pruned at once) and fills `devices.author_id` from the log (a temporary index keeps it linear).
     */
    val backfill: List<String> = listOf(
        "INSERT OR IGNORE INTO sequence_times(minute, first_sequence) " +
            "SELECT received_at / $MILLIS_PER_MINUTE, MIN(server_sequence) FROM operations GROUP BY received_at / $MILLIS_PER_MINUTE",
        "CREATE INDEX IF NOT EXISTS operations_device_backfill ON operations(device_id, server_sequence)",
        """UPDATE devices SET author_id = (SELECT o.author_id FROM operations o WHERE o.device_id = devices.device_id
            ORDER BY o.server_sequence DESC LIMIT 1) WHERE author_id IS NULL""",
        "DROP INDEX IF EXISTS operations_device_backfill",
    )

    const val RECORD_SEQUENCE_TIME = "INSERT OR IGNORE INTO sequence_times(minute, first_sequence) VALUES (?, ?)"

    /** True when some commit is dated before minute ?1 (the history reaches back that far). */
    const val HAS_MINUTE_BEFORE = "SELECT EXISTS(SELECT 1 FROM sequence_times WHERE minute < ?)"

    /** The first sequence committed in minute ?1 or later (null: none). */
    const val FIRST_SEQUENCE_FROM_MINUTE = "SELECT MIN(first_sequence) FROM sequence_times WHERE minute >= ?"

    /** Drops minutes before ?1 except the newest of them (it keeps proving that the history reaches back). */
    const val PRUNE_SEQUENCE_TIMES =
        "DELETE FROM sequence_times WHERE minute < (SELECT MAX(minute) FROM sequence_times WHERE minute < ?)"

    const val PRUNE_PAGE_ACTIVITY = "DELETE FROM page_activity WHERE bucket_start < ?"

    const val ADD_PAGE_ACTIVITY = """INSERT INTO page_activity(page_id, author_id, bucket_start, operations, chars_inserted, chars_deleted)
        VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT(page_id, author_id, bucket_start) DO UPDATE SET
        operations = operations + excluded.operations, chars_inserted = chars_inserted + excluded.chars_inserted,
        chars_deleted = chars_deleted + excluded.chars_deleted"""

    /** Logged operations after ?1, never the latest one (it carries the server's sequence across restarts), oldest first. */
    const val SCAN_OPERATIONS = """SELECT server_sequence, device_id, device_sequence, author_id, received_at, operation_json
        FROM operations WHERE server_sequence > ? AND server_sequence < (SELECT MAX(server_sequence) FROM operations)
        ORDER BY server_sequence LIMIT ?"""

    const val RAISE_COMPACTED_DEVICE_SEQUENCE =
        "UPDATE devices SET compacted_device_sequence = MAX(compacted_device_sequence, ?) WHERE device_id = ?"

    const val MILLIS_PER_MINUTE = 60_000L

    /** Meta keys: how far each pass of the text-log job got (server sequences) and its totals. */
    const val ACTIVITY_THROUGH_KEY = "text_log_activity_through"
    const val DRY_RUN_THROUGH_KEY = "text_log_dry_run_through"
    const val DRY_RUN_OPERATIONS_KEY = "text_log_dry_run_operations"
    const val DRY_RUN_BYTES_KEY = "text_log_dry_run_bytes"
    const val PRUNED_THROUGH_KEY = "text_log_pruned_through"
    const val PRUNED_OPERATIONS_KEY = "text_log_pruned_operations"
    const val PRUNED_BYTES_KEY = "text_log_pruned_bytes"
}

/** What the text-log job does with typing older than its retention (docs/rtc-r5.md §4.1, §8 R5.1). */
enum class TextLogPruning(val wireName: String) {
    /** Folds into page activity and **logs** what it would delete; deletes nothing (the first R5.1 release). */
    DryRun("dry-run"),

    /** Folds into page activity and deletes the operations. */
    Delete("delete"),
}

/**
 * The text-log job's settings (docs/rtc-r5.md §4.1, deploy.md "Operation-log compaction"):
 *
 * - `HIKI_LOG_TEXT_RETENTION`: how long `block.textDelta` operations stay in the log, a Kotlin duration (`7d`, `24h`,
 *   `90m`); default 7 days. `off` stops the job: the log keeps typing as before R5.1 (the 90-day / 1M limits still
 *   apply).
 * - `HIKI_LOG_TEXT_PRUNING`: `delete` (the default since the release after 26.11.4.0) or `dry-run` (nothing is
 *   deleted, every run logs what would be; 26.11.4.0's default).
 *
 * [keep] null: off.
 */
data class TextLogRetention(val keep: Duration?, val pruning: TextLogPruning) {
    companion object {
        val DEFAULT_KEEP: Duration = 7.days

        /**
         * **The release switch.** R5.1's first release (26.11.4.0) was a dry run; since the next release typing older
         * than the retention is deleted (deploy.md "Operation-log compaction"). `HIKI_LOG_TEXT_PRUNING=dry-run` keeps a
         * server on the dry run.
         */
        val DEFAULT_PRUNING: TextLogPruning = TextLogPruning.Delete

        val DEFAULT: TextLogRetention = TextLogRetention(DEFAULT_KEEP, DEFAULT_PRUNING)

        /** Off: what tests that don't look at the text log use, and `HIKI_LOG_TEXT_RETENTION=off`. */
        val OFF: TextLogRetention = TextLogRetention(null, DEFAULT_PRUNING)

        /** Reads the two variables; a value it can't read falls back to the default (and [warn]s). */
        fun fromEnvironment(read: (String) -> String? = ::environmentVariable, warn: (String) -> Unit = {}): TextLogRetention {
            val keepText = read("HIKI_LOG_TEXT_RETENTION")?.trim()?.lowercase()
            val keep = when {
                keepText.isNullOrEmpty() -> DEFAULT_KEEP
                keepText in setOf("off", "false", "0", "no") -> null
                else -> Duration.parseOrNull(keepText)?.takeIf { it.isPositive() }
                    ?: DEFAULT_KEEP.also { warn("HIKI_LOG_TEXT_RETENTION=$keepText is not a positive duration (e.g. 7d); using 7d") }
            }
            val pruningText = read("HIKI_LOG_TEXT_PRUNING")?.trim()?.lowercase()
            val pruning = when {
                pruningText.isNullOrEmpty() -> DEFAULT_PRUNING
                else -> TextLogPruning.entries.firstOrNull { it.wireName == pruningText }
                    ?: DEFAULT_PRUNING.also { warn("HIKI_LOG_TEXT_PRUNING=$pruningText is neither dry-run nor delete; using ${it.wireName}") }
            }
            return TextLogRetention(keep, pruning)
        }
    }
}

/** The settings of this process (read once from the environment; warnings go to standard error). */
val configuredTextLogRetention: TextLogRetention by lazy {
    TextLogRetention.fromEnvironment(warn = { message -> println("hiki: $message") })
}

/**
 * Pure parts of the text-log job: which operations are typing and how they fold into page activity. Typing is an
 * operation whose changes are all `block.textDelta` (an operation mixing kinds stays 90 days, like structure).
 */
internal object TextLogFolding {
    /** Page activity's bucket length (docs/rtc-r5.md §4.2). */
    const val BUCKET_MILLIS: Long = 10 * LogRetentionSchema.MILLIS_PER_MINUTE

    // Title typing (`page.titleDelta`, docs/rtc-r5.md §6) is typing too.
    fun isTyping(operation: Operation): Boolean =
        operation.changes.isNotEmpty() && operation.changes.all(io.hiki.core.operations.TextChanges::isTextDelta)

    fun bucketStart(receivedAtMillis: Long): Long = receivedAtMillis - receivedAtMillis.mod(BUCKET_MILLIS)

    /** One bucket's key. [authorId] is "" for an operation logged without a principal. */
    data class Key(val pageId: String, val authorId: String, val bucketStart: Long)

    /** One bucket's sums. */
    data class Sums(val operations: Long, val charsInserted: Long, val charsDeleted: Long) {
        operator fun plus(other: Sums) = Sums(operations + other.operations, charsInserted + other.charsInserted, charsDeleted + other.charsDeleted)
    }

    /**
     * Adds typing [operation] (logged at [receivedAtMillis] by [authorId]) to [into]: per page its deltas touch (looked
     * up by [pageOf]; a block that no longer exists is left out), one operation and the characters it inserted and
     * deleted (UTF-16 units; deletes count every character named, whether or not someone deleted it first).
     */
    fun fold(operation: Operation, authorId: String?, receivedAtMillis: Long, pageOf: (String) -> String?, into: MutableMap<Key, Sums>) {
        val perPage = LinkedHashMap<String, Sums>()
        for (change in operation.changes) {
            val pageId = when (change) {
                is Change.BlockTextDelta -> pageOf(change.blockId.value)
                is Change.PageTitleDelta -> change.pageId.value
                else -> null
            } ?: continue
            val delta = io.hiki.core.operations.TextChanges.deltaOf(change) ?: continue
            val inserted = delta.inserts.sumOf { it.text.length.toLong() }
            val deleted = delta.deletes.sumOf { it.length.toLong() }
            perPage[pageId] = (perPage[pageId] ?: Sums(0, 0, 0)) + Sums(0, inserted, deleted)
        }
        val bucket = bucketStart(receivedAtMillis)
        for ((pageId, sums) in perPage) {
            val key = Key(pageId, authorId.orEmpty(), bucket)
            into[key] = (into[key] ?: Sums(0, 0, 0)) + sums.copy(operations = 1)
        }
    }
}

/**
 * One run of the text-log job (docs/rtc-r5.md §4.3): logged as one line and shown in `/admin` (Overview, "Sync since
 * start"). Counts only, never content. [operations]/[bytes]: typing operations older than the retention this run
 * deleted ([TextLogPruning.Delete]) or would have deleted ([TextLogPruning.DryRun]); [totalOperations]/[totalBytes]:
 * the same since that mode began on this workspace. [bytes] is the operations' JSON size (the row and its index add
 * roughly 100 bytes each).
 */
@Serializable
data class TextLogReport(
    val mode: String,
    val keepMillis: Long,
    val ranAtMillis: Long,
    val operations: Long,
    val bytes: Long,
    val devices: Int,
    val oldestReceivedAtMillis: Long?,
    val activityBuckets: Int,
    val totalOperations: Long,
    val totalBytes: Long,
    /** False when the run stopped at its batch limit; the next run continues. */
    val complete: Boolean = true,
) {
    /** The server log's line for this run. */
    fun logLine(): String {
        val keep = Duration.parse("${keepMillis}ms")
        val verb = if (mode == TextLogPruning.DryRun.wireName) "would delete" else "deleted"
        val oldest = oldestReceivedAtMillis?.let { ", oldest received ${kotlin.time.Instant.fromEpochMilliseconds(it)}" }.orEmpty()
        return "text log retention ($mode, keep $keep): $verb $operations typing operations (${formatBytes(bytes)}) " +
            "of $devices devices$oldest; ${if (mode == TextLogPruning.DryRun.wireName) "dry-run total" else "deleted in total"} " +
            "$totalOperations operations (${formatBytes(totalBytes)}); $activityBuckets page-activity buckets updated" +
            if (complete) "" else "; batch limit reached, continuing next run"
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1_048_576 -> "${bytes / 1_048_576}.${(bytes % 1_048_576) * 10 / 1_048_576} MB"
        bytes >= 1_024 -> "${bytes / 1_024} KB"
        else -> "$bytes B"
    }
}

/**
 * The text-log job (docs/rtc-r5.md §4.1, §4.2): typing (`block.textDelta`-only operations) older than
 * [TextLogRetention.keep] is folded into `page_activity` and, with [TextLogPruning.Delete], deleted; with
 * [TextLogPruning.DryRun] only counted. Run by [SyncService.compact] after the 90-day / 1M compaction, hourly.
 *
 * **Cheap and out of the hot path:** each batch of [batchSize] log rows is read and decoded on a reader, then written
 * in one short writer task (page activity upserts, deletes, device bounds, cursors), so pushes interleave between
 * batches; a run stops after [maxBatches] and the next continues. Cursors in `meta` mean each row is decoded once
 * per pass: `text_log_activity_through` (folded), and the dry run's or the deleting pass's own scan cursor (a switch
 * to deleting rescans once, without folding again).
 *
 * **Duplicates stay exact:** deleting device D's operations raises D's `compacted_device_sequence` to the highest
 * device sequence deleted, in the same transaction. Every D operation at or below it is either still logged (found
 * by `operation_id`) or deleted (below the bound): a resend answers `Duplicate`, never `OutOfOrder`
 * (`classifyPushedOperation`). Rejected operations keep their own table. The log's latest operation is never deleted
 * (the server reads its sequence at start).
 */
internal class TextLogJob(
    private val service: SyncService,
    private val clock: Clock,
    private val log: (String) -> Unit,
    private val batchSize: Int = BATCH_SIZE,
    private val maxBatches: Int = MAX_BATCHES,
) {
    private val running = Mutex()

    /** The last run's report (null: none since the start). */
    @Volatile
    var lastReport: TextLogReport? = null
        private set

    private class Row(val sequence: Long, val deviceId: String, val deviceSequence: Long, val authorId: String?, val receivedAt: Long, val json: String)

    /** What one batch read decided; written by [write]. */
    private class Plan(
        val lastEligible: Long?,
        val reachedEnd: Boolean,
        val folds: Map<TextLogFolding.Key, TextLogFolding.Sums>,
        val typing: List<Row>,
    )

    /** One run; null when [retention] is off. Runs one at a time. */
    suspend fun run(retention: TextLogRetention): TextLogReport? {
        val keep = retention.keep ?: return null
        return running.withLock { runLocked(keep, retention.pruning) }
    }

    private suspend fun runLocked(keep: Duration, pruning: TextLogPruning): TextLogReport {
        val nowMillis = clock.now().toEpochMilliseconds()
        val cutoffMillis = nowMillis - keep.inWholeMilliseconds
        val deleting = pruning == TextLogPruning.Delete
        val throughKey = if (deleting) LogRetentionSchema.PRUNED_THROUGH_KEY else LogRetentionSchema.DRY_RUN_THROUGH_KEY
        val operationsKey = if (deleting) LogRetentionSchema.PRUNED_OPERATIONS_KEY else LogRetentionSchema.DRY_RUN_OPERATIONS_KEY
        val bytesKey = if (deleting) LogRetentionSchema.PRUNED_BYTES_KEY else LogRetentionSchema.DRY_RUN_BYTES_KEY
        val stored = service.runOnReader { executor ->
            listOf(LogRetentionSchema.ACTIVITY_THROUGH_KEY, throughKey, operationsKey, bytesKey).map { key -> metaLong(executor, key) }
        }
        var activityThrough = stored[0]
        var scannedThrough = stored[1]
        var totalOperations = stored[2]
        var totalBytes = stored[3]
        var operations = 0L
        var bytes = 0L
        val devices = HashSet<String>()
        var oldest: Long? = null
        val buckets = HashSet<TextLogFolding.Key>()
        val pages = HashMap<String, String?>()
        var complete = true
        var batches = 0
        while (true) {
            if (batches == maxBatches) {
                complete = false
                break
            }
            batches++
            val foldAbove = activityThrough
            val countAbove = scannedThrough
            val plan = service.runOnReader { executor -> read(executor, minOf(foldAbove, countAbove), cutoffMillis, foldAbove, countAbove, pages) }
            val lastEligible = plan.lastEligible ?: break
            val countedBytes = plan.typing.sumOf { it.json.length.toLong() }
            val newTotalOperations = totalOperations + plan.typing.size
            val newTotalBytes = totalBytes + countedBytes
            service.runOnWriter { executor ->
                write(executor, plan, deleting, lastEligible, throughKey, operationsKey, bytesKey, newTotalOperations, newTotalBytes)
            }
            activityThrough = maxOf(activityThrough, lastEligible)
            scannedThrough = maxOf(scannedThrough, lastEligible)
            totalOperations = newTotalOperations
            totalBytes = newTotalBytes
            operations += plan.typing.size
            bytes += countedBytes
            for (row in plan.typing) {
                devices += row.deviceId
                oldest = minOf(oldest ?: row.receivedAt, row.receivedAt)
            }
            buckets += plan.folds.keys
            if (plan.reachedEnd) break
        }
        val report = TextLogReport(
            mode = pruning.wireName,
            keepMillis = keep.inWholeMilliseconds,
            ranAtMillis = nowMillis,
            operations = operations,
            bytes = bytes,
            devices = devices.size,
            oldestReceivedAtMillis = oldest,
            activityBuckets = buckets.size,
            totalOperations = totalOperations,
            totalBytes = totalBytes,
            complete = complete,
        )
        lastReport = report
        log(report.logLine())
        return report
    }

    /**
     * Reads the next [batchSize] rows after [after]; the eligible ones are the leading rows received before
     * [cutoffMillis] (a row at or after it ends the pass). Typing among them above [foldAbove] is folded; typing above
     * [countAbove] is returned for counting (and deleting).
     */
    private fun read(
        executor: DriverSqlExecutor,
        after: Long,
        cutoffMillis: Long,
        foldAbove: Long,
        countAbove: Long,
        pages: MutableMap<String, String?>,
    ): Plan {
        val rows = executor.queryBlocking(
            LogRetentionSchema.SCAN_OPERATIONS,
            listOf(SqlValue.Integer(after), SqlValue.Integer(batchSize.toLong())),
        ) { row -> Row(row.long(0), row.text(1), row.long(2), row.textOrNull(3), row.long(4), row.text(5)) }
        val eligible = rows.takeWhile { it.receivedAt < cutoffMillis }
        val folds = HashMap<TextLogFolding.Key, TextLogFolding.Sums>()
        val typing = ArrayList<Row>()
        fun pageOf(blockId: String): String? = pages.getOrPut(blockId) {
            executor.queryBlocking("SELECT page_id FROM blocks WHERE id = ?", listOf(SqlValue.Text(blockId))) { it.text(0) }.firstOrNull()
        }
        for (row in eligible) {
            if (row.sequence <= foldAbove && row.sequence <= countAbove) continue
            val operation = try {
                HikiJson.client.decodeFromString(Operation.serializer(), row.json)
            } catch (unreadable: Exception) {
                null // Kept: only operations known to be typing go.
            }
            if (operation == null || !TextLogFolding.isTyping(operation)) continue
            if (row.sequence > foldAbove) TextLogFolding.fold(operation, row.authorId, row.receivedAt, ::pageOf, folds)
            if (row.sequence > countAbove) typing += row
        }
        if (pages.size > MAX_CACHED_PAGES) pages.clear()
        return Plan(eligible.lastOrNull()?.sequence, eligible.size < rows.size || rows.size < batchSize, folds, typing)
    }

    private fun write(
        executor: DriverSqlExecutor,
        plan: Plan,
        deleting: Boolean,
        through: Long,
        throughKey: String,
        operationsKey: String,
        bytesKey: String,
        totalOperations: Long,
        totalBytes: Long,
    ) {
        for ((key, sums) in plan.folds) {
            executor.executeBlocking(
                LogRetentionSchema.ADD_PAGE_ACTIVITY,
                listOf(
                    SqlValue.Text(key.pageId), SqlValue.Text(key.authorId), SqlValue.Integer(key.bucketStart),
                    SqlValue.Integer(sums.operations), SqlValue.Integer(sums.charsInserted), SqlValue.Integer(sums.charsDeleted),
                ),
            )
        }
        if (deleting && plan.typing.isNotEmpty()) {
            // The bound in the same transaction: a resend of any deleted operation stays a duplicate.
            for ((deviceId, rows) in plan.typing.groupBy { it.deviceId }) {
                executor.executeBlocking(
                    LogRetentionSchema.RAISE_COMPACTED_DEVICE_SEQUENCE,
                    listOf(SqlValue.Integer(rows.maxOf { it.deviceSequence }), SqlValue.Text(deviceId)),
                )
            }
            for (chunk in plan.typing.chunked(DELETE_CHUNK)) {
                executor.executeBlocking(
                    "DELETE FROM operations WHERE server_sequence IN (${chunk.joinToString(", ") { "?" }})",
                    chunk.map { SqlValue.Integer(it.sequence) },
                )
            }
        }
        val values = listOf(
            LogRetentionSchema.ACTIVITY_THROUGH_KEY to maxOf(through, metaLong(executor, LogRetentionSchema.ACTIVITY_THROUGH_KEY)),
            throughKey to maxOf(through, metaLong(executor, throughKey)),
            operationsKey to totalOperations,
            bytesKey to totalBytes,
        )
        for ((key, value) in values) executor.executeBlocking(ServerSchema.UPSERT_META, listOf(SqlValue.Text(key), SqlValue.Text(value.toString())))
    }

    private fun metaLong(executor: DriverSqlExecutor, key: String): Long =
        executor.queryBlocking(ServerSchema.SELECT_META, listOf(SqlValue.Text(key))) { it.text(0) }.firstOrNull()?.toLongOrNull() ?: 0L

    companion object {
        /** Log rows read and decoded per batch (one short writer task each). */
        const val BATCH_SIZE = 500

        /** Batches per run (250,000 rows); the next hourly run continues. */
        const val MAX_BATCHES = 500
        private const val DELETE_CHUNK = 200
        private const val MAX_CACHED_PAGES = 50_000
    }
}
