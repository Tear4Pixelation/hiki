package io.hiki.server

import io.hiki.core.model.EntityKind
import io.hiki.core.model.OperationId
import io.hiki.core.model.PageId
import io.hiki.core.model.Row
import io.hiki.core.operations.RowKey
import io.hiki.core.sql.RowSql
import io.hiki.core.sql.SqlRow
import io.hiki.core.sync.FeedDeparture
import io.hiki.core.sync.FeedEnd
import io.hiki.core.sync.FeedPlan
import io.hiki.core.sync.FeedRejection
import io.hiki.core.sync.FeedScope
import io.hiki.core.sync.FeedScopeKind
import io.hiki.core.sync.ScopeLevel
import io.hiki.core.sync.planFeed

/** What a streamed feed decided, for the replica bookkeeping and the end line. */
internal class FeedSummary(
    /** The server sequence the rows show (never sent to the client). */
    val throughSequence: Long,
    /** The requesting device's last committed (accepted or rejected) device sequence at [throughSequence]. */
    val confirmedDeviceSequence: Long,
    val plan: FeedPlan,
    /** The levels this feed told the replica: every added scope's, and every kept scope's that changed. */
    val levels: Map<FeedScope, ScopeLevel>,
    /** True if a level of a kept scope changed (a new CVR generation is stored even if no scope came or went). */
    val levelsChanged: Boolean,
    val rejections: List<FeedRejection>,
    val rowCount: Long,
    val removalCount: Long,
    val levelCount: Long,
)

/**
 * The access snapshot a feed was filtered with isn't the state its SQL read (G28: an access command or a commit came
 * in between). Thrown before any byte was handed to the sink; the feed is read again with the newer snapshot.
 */
internal class StaleAccessSnapshot : RuntimeException("the access snapshot is not the state the feed read")

/**
 * Turns the rows of [RowFeedSchema.FEED_QUERY] into NDJSON [io.hiki.core.sync.FeedLine]s (A18 step 4) and hands them
 * to [sink] in chunks of about [CHUNK_CHARS] bytes: the access header (once the statement's state is confirmed to be
 * the access snapshot's, G28), the removals and level lines once the scopes are known, then every row the [FeedPlan]
 * sends. **Every line is made by the [gate]** (the one choke point, [DeviceGate]): a row the principal may not view is
 * dropped there, whatever the plan said, and a page row is projected there. Rows are never collected; only scope sets,
 * departures and rejections (all small) are. [finish] returns what was decided; [writeEnd] writes the end line and
 * flushes. A stream without its end line (an abort) is discarded by the client.
 */
internal class FeedWriter(
    private val gate: DeviceGate,
    private val workspaceId: String,
    private val replace: Boolean,
    private val acknowledged: Set<FeedScope>,
    /** The levels the replica was told for [acknowledged] (null: not known, e.g. a generation stored by M8.2). */
    private val acknowledgedLevels: Map<FeedScope, ScopeLevel?>,
    private val since: Long,
    /** The (sequence, access version) of the snapshot [gate] was built from; the statement must have read the same. */
    private val expectedSequence: Long,
    private val expectedAccessVersion: Long,
    /** The page tree of that snapshot, for the projection of pages whose parent became visible or hidden. */
    private val parentOf: (PageId) -> PageId?,
    private val sink: (ByteArray) -> Unit,
    /**
     * Page id → the workspace it moved to, for pages this principal can view there now (§2.5, checked by the caller):
     * their page scope's removal names it. Only a hint: nothing is sent for a scope that isn't removed here.
     */
    private val movedTargets: Map<String, String> = emptyMap(),
    /** False for a client before comments ([FeedRequest.withComments]): no comment rows, no removals of them. */
    private val withComments: Boolean = true,
    /** False for a client before iterations ([FeedRequest.withIterations]): no iteration rows, no removals of them. */
    private val withIterations: Boolean = true,
) {
    private val chunk = ArrayList<ByteArray>()
    private var chunkBytes = 0
    private var throughSequence = -1L
    private var confirmedDeviceSequence = 0L
    private val added = LinkedHashSet<FeedScope>()
    private val removed = LinkedHashSet<FeedScope>()
    private val departures = ArrayList<FeedDeparture>()
    private val rejections = ArrayList<FeedRejection>()
    private var plan: FeedPlan? = null
    private var levels: Map<FeedScope, ScopeLevel> = emptyMap()
    private var levelsChanged = false
    private var rowCount = 0L
    private var removalCount = 0L
    private var levelCount = 0L

    fun writeRow(row: SqlRow) {
        when (val part = row.long(0)) {
            RowFeedSchema.HEADER_PART -> {
                throughSequence = row.long(1)
                confirmedDeviceSequence = row.long(2)
                if (throughSequence != expectedSequence || row.long(3) != expectedAccessVersion) throw StaleAccessSnapshot()
                emit(gate.accessLine(workspaceId, replace))
            }
            RowFeedSchema.ADDED_SCOPE_PART -> added += scope(row, 1)
            RowFeedSchema.REMOVED_SCOPE_PART -> removed += scope(row, 1)
            RowFeedSchema.DEPARTURE_PART -> departures += FeedDeparture(
                key = RowKey(EntityKind.fromStorageName(row.text(1)), row.text(2)),
                fromScope = scope(row, 3),
                at = row.long(5),
                currentScope = if (row.isNull(6)) null else scope(row, 6),
            )
            RowFeedSchema.REJECTION_PART ->
                rejections += FeedRejection(OperationId(row.text(1)), row.long(2), reason = row.text(3), detail = row.text(4))
            else -> writeContentRow(part, row)
        }
    }

    private fun writeContentRow(part: Long, row: SqlRow) {
        val decided = decide()
        if (!withComments && (part == COMMENT_THREAD_PART || part == COMMENT_PART)) return
        if (!withIterations && part == PAGE_ITERATION_PART) return
        val scope = scope(row, 1)
        val columns = ShiftedRow(row, RowFeedSchema.ROW_PREFIX_COLUMNS)
        val rowPart = RowFeedSchema.rowParts.firstOrNull { it.part == part } ?: throw IllegalStateException("unknown feed part $part")
        val key = RowKey(EntityKind.fromStorageName(rowPart.entityKind), columns.text(0))
        if (!decided.sends(scope, row.long(3), key)) return
        val decoded: Row = when (part) {
            10L -> RowSql.readPage(columns)
            11L -> RowSql.readBlock(columns)
            12L -> RowSql.readType(columns)
            13L -> RowSql.readProperty(columns)
            14L -> RowSql.readMembership(columns)
            15L -> RowSql.readValue(columns)
            16L -> RowSql.readPreview(columns)
            17L -> RowSql.readSavedView(columns)
            18L -> RowSql.readCommentThread(columns)
            19L -> RowSql.readComment(columns)
            PAGE_ITERATION_PART -> RowSql.readPageIteration(columns)
            else -> throw IllegalStateException("unknown feed part $part")
        }
        val line = gate.rowLine(scope, decoded) ?: return
        emit(line)
        rowCount++
    }

    /**
     * The plan, made (and the removals and level lines written) once the header, scope and departure parts have been
     * read. Removals and levels go out sorted by scope, so the same state always gives the same bytes.
     */
    private fun decide(): FeedPlan = plan ?: run {
        check(throughSequence >= 0) { "the feed query returned no header" }
        val now = (acknowledged - removed) + added
        val made = planFeed(acknowledged, now, since, departures, parentOf)
        for (scope in made.removed.sortedWith(SCOPE_ORDER)) {
            val target = if (scope.kind == FeedScopeKind.Page) movedTargets[scope.id] else null
            val line = gate.removalLine(scope, held = acknowledged, targetWorkspaceId = target) ?: continue
            emit(line)
            removalCount++
        }
        val departedFrom = departures.filter { it.fromScope in made.kept }.associate { it.key to it.fromScope }
        for (key in made.removedRows.sortedWith(compareBy({ it.entityKind.storageName }, { it.entityId }))) {
            if (!withComments && key.entityKind.isComment) continue
            if (!withIterations && key.entityKind == EntityKind.PageIteration) continue
            val line = gate.rowRemovalLine(key, departedFrom.getValue(key), held = acknowledged) ?: continue
            emit(line)
            removalCount++
        }
        val updates = LinkedHashMap<FeedScope, ScopeLevel>()
        for (scope in now.sortedWith(SCOPE_ORDER)) {
            val level = gate.levelOf(scope) ?: continue
            if (scope in made.added || acknowledgedLevels[scope] != level) {
                if (scope !in made.added) levelsChanged = true
                updates[scope] = level
                val line = gate.levelLine(scope) ?: continue
                emit(line)
                levelCount++
            }
        }
        levels = updates
        plan = made
        made
    }

    /** Everything is read: what was decided (removals are written now if no row came). */
    fun finish(): FeedSummary {
        val decided = decide()
        return FeedSummary(
            throughSequence, confirmedDeviceSequence, decided, levels, levelsChanged, rejections.toList(), rowCount, removalCount, levelCount,
        )
    }

    fun writeEnd(end: FeedEnd) {
        emit(gate.endLine(end))
        flush()
    }

    private fun scope(row: SqlRow, column: Int) = FeedScope(FeedScopeKind.fromStorageName(row.text(column)), row.text(column + 1))

    private fun emit(line: Outgoing) {
        chunk += line.bytes
        chunkBytes += line.bytes.size
        if (chunkBytes >= CHUNK_CHARS) flush()
    }

    private fun flush() {
        if (chunk.isEmpty()) return
        val bytes = ByteArray(chunkBytes)
        var offset = 0
        for (part in chunk) {
            part.copyInto(bytes, offset)
            offset += part.size
        }
        sink(bytes)
        chunk.clear()
        chunkBytes = 0
    }

    /** The query's columns after [shift] leading ones, renumbered from 0 to match [RowSql]'s readers. */
    private class ShiftedRow(private val row: SqlRow, private val shift: Int) : SqlRow {
        override fun text(column: Int): String = row.text(column + shift)
        override fun long(column: Int): Long = row.long(column + shift)
        override fun isNull(column: Int): Boolean = row.isNull(column + shift)
    }

    companion object {
        const val CHUNK_CHARS = 32 * 1024

        /** A stable order of scopes (removal and level lines). */
        val SCOPE_ORDER: Comparator<FeedScope> = compareBy({ it.kind.storageName }, { it.id })
    }
}

/** The feed parts of the comment rows ([RowFeedSchema.rowParts]). */
private const val COMMENT_THREAD_PART = 18L
private const val COMMENT_PART = 19L

/** The feed part of the iteration rows (docs/iterations.md §7.4). */
private const val PAGE_ITERATION_PART = 20L

private val EntityKind.isComment: Boolean get() = this == EntityKind.CommentThread || this == EntityKind.Comment
