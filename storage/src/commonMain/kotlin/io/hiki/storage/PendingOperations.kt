package io.hiki.storage

import io.hiki.core.model.EntityKind
import io.hiki.core.model.OperationId
import io.hiki.core.operations.ApplyContext
import io.hiki.core.operations.ApplyResult
import io.hiki.core.operations.HikiJson
import io.hiki.core.operations.Operation
import io.hiki.core.operations.Purge
import io.hiki.core.operations.RejectionReason
import io.hiki.core.model.Row
import io.hiki.core.operations.RowCodec
import io.hiki.core.operations.RowKey
import io.hiki.core.operations.RowWrite
import io.hiki.core.operations.rowKey
import io.hiki.core.operations.applyOperation
import io.hiki.core.sql.RowSql
import io.hiki.core.sql.SqlExecutor
import io.hiki.core.sql.SqlStateView
import io.hiki.core.sql.SqlValue
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.TypeDefinition
import io.hiki.core.sync.FeedAccess
import io.hiki.core.sync.FeedLevel
import io.hiki.core.sync.FeedRejection
import io.hiki.core.sync.FeedScope
import io.hiki.core.sync.FeedScopeKind
import kotlinx.serialization.json.jsonPrimitive
import kotlin.time.Instant

/** A pending operation that no longer applies on top of the confirmed state; it stays in the outbox (§6.4 step 4). */
data class NotApplicablePending(val operationId: OperationId, val rejection: ApplyResult.Rejected)

/** What a [LocalOperationWriter.rebase] did besides the caller's integration. */
data class RebaseReport<Result>(
    val integrationResult: Result,
    /** Pending operations re-applied on top of the new confirmed state. */
    val reappliedCount: Int,
    val notApplicable: List<NotApplicablePending>,
)

/**
 * The confirmed state between unwinding and re-applying the pending operations (docs/operations.md §6.4 with rows,
 * accounts.md A18 "Client integration", and the rejection path). Everything runs in the rebase's single transaction.
 * The client never applies a confirmed operation: it takes the server's rows (A17).
 */
interface RebaseScope {
    /** The tables as they are now: exactly the confirmed state, plus what this scope wrote. */
    val confirmedView: SqlStateView

    /**
     * A18 step 2: writes [rows] (the server's current rows, upserts) into the confirmed state. Each is recorded as a
     * pulled write whose before-image is the confirmed row it replaces, so row-diff consumers (the D4 index, rename
     * follow-ups, G5) see exactly what changed.
     */
    suspend fun applyFeedRows(rows: List<Row>)

    /**
     * A18 step 2 for a large feed staged while it streamed: merges the staged rows into the confirmed state, or, with
     * [replace] (a feed that is the whole state), makes the confirmed state exactly the staged rows. Recorded as "anything
     * may have changed", plus the pulled writes of type and property rows (for rename follow-ups).
     */
    suspend fun applyStagedFeed(replace: Boolean)

    /**
     * A21 purge (M8.3): every confirmed row of [scope] leaves the device in this transaction, with everything derived
     * from it (G29): this device's page and block state, its level on the scope, its own confirmed operations
     * (`operation_log`) that touched the scope, and the details of rejections that quote it. Pending operations stay
     * (the user's own work, judged by the server); undo groups and in-memory caches are told through
     * [StoreEvent.Rebased.removedIds].
     */
    suspend fun removeScope(scope: FeedScope)

    /**
     * The removed [scope] moved to [targetWorkspaceId], where the user can view it now (the feed removal's
     * `targetWorkspaceId`, move-across-workspaces.md §2.5): told through [StoreEvent.Rebased.movedOut].
     */
    fun recordMovedOut(scope: FeedScope, targetWorkspaceId: String) {}

    /**
     * Stores the feed's header (role, rights, `complete`) and the [levels] it sent (M8.3): the device's replica of its own
     * access ([SyncStorage.replicaAccess]). With [replace] the stored levels become exactly [levels].
     */
    suspend fun storeAccess(access: FeedAccess, levels: List<FeedLevel>, replace: Boolean, at: Instant)

    /** One confirmed row leaves the device: it moved into a scope the device doesn't hold (A18). */
    suspend fun removeRow(key: RowKey)

    /**
     * A18 step 3: the server committed this device's operations up to [confirmedDeviceSequence]. Those still in the
     * outbox leave it: the ones named in [rejections] go to `rejected_operations` (their content stays recoverable),
     * the others were accepted (their effect is in the rows) and go to this device's own `operation_log`. Returns the
     * operations rejected here (not those already handled from a push response).
     */
    suspend fun confirmThrough(confirmedDeviceSequence: Long, rejections: List<FeedRejection>, at: Instant): List<OperationId>

    /** A18 step 5: the feed is applied; the next one continues after [cursor]. [workspaceId] is the server's. */
    suspend fun storeFeedPosition(cursor: String, workspaceId: String)

    /**
     * The server rejected our pending operation [operationId]: it leaves the outbox and goes to
     * `rejected_operations`, so the user can recover its content. Re-applying then leaves it out (the rollback).
     */
    suspend fun rejectPending(operationId: OperationId, reason: RejectionReason, detail: String, rejectedAt: Instant)

    /**
     * deploy.md D2 "When a workspace is full": moves the outbox's deletes ahead of the operations a full workspace
     * refuses, where they touch nothing those touch ([FullWorkspaceOutbox]), so they can be pushed. Only after a feed
     * settled the outbox (nothing in it was accepted). Returns how many operations moved (0: the outbox is unchanged).
     */
    suspend fun moveDeletesAheadForFullWorkspace(): Int
}

/** The storage-level steps of a rebase. All functions expect to run inside one transaction. */
internal object PendingOperations {
    /**
     * Step 2: restores the before-images of every pending operation, newest first, and forgets them. Afterwards the
     * tables hold exactly the confirmed state.
     */
    suspend fun unwind(executor: SqlExecutor, touched: TouchedRows? = null) {
        val beforeImages = executor.query(ClientSql.SELECT_BEFORE_IMAGES_NEWEST_FIRST) { row ->
            Triple(EntityKind.fromStorageName(row.text(0)), row.text(1), row.textOrNull(2))
        }
        for ((entityKind, entityId, beforeJson) in beforeImages) {
            if (beforeJson == null) {
                RowSql.deleteRow(executor, entityKind, entityId)
                touched?.record(RowKey(entityKind, entityId), null)
            } else {
                val row = RowCodec.decode(entityKind, beforeJson)
                RowSql.writeRow(executor, row)
                touched?.record(row.rowKey, row)
            }
        }
        executor.execute(ClientSql.DELETE_ALL_BEFORE_IMAGES)
    }

    /**
     * Step 4: re-applies the outbox in device sequence order as local operations, recording fresh before-images.
     * An operation that no longer applies stays in the outbox unapplied; the server will reject it the same way. Except
     * typing that names characters another block of the page holds now: the server routes it, and so does this.
     */
    suspend fun reapply(executor: SqlExecutor, touched: TouchedRows? = null): Pair<Int, List<NotApplicablePending>> {
        val pending = executor.query(ClientSql.SELECT_OUTBOX) { row -> row.long(0) to row.text(1) }
        val view = SqlStateView(executor)
        val notApplicable = ArrayList<NotApplicablePending>()
        var reapplied = 0
        for ((deviceSequence, operationJson) in pending) {
            val operation = HikiJson.client.decodeFromString(Operation.serializer(), operationJson)
            // Typing that names characters a split or merge took to another block of the page (docs/rtc-r5.md §5.2) is shown
            // where the server puts it (TextRoutingOnPage); the outbox keeps it as written (the server routes it itself).
            val routed = TextRoutingOnPage.routed(view, operation.changes)
            val result = routed?.let { changes -> applyOperation(view, operation.copy(changes = changes), ApplyContext.Local).takeIf { it is ApplyResult.Applied } }
                ?: applyOperation(view, operation, ApplyContext.Local)
            when (result) {
                is ApplyResult.Applied -> {
                    writeRowsAndBeforeImages(executor, deviceSequence, result.rowWrites)
                    touched?.recordReapplied(result.rowWrites)
                    deletePurgedRows(executor, deviceSequence, operation, ordinalStart = result.rowWrites.size, touched)
                    reapplied++
                }
                is ApplyResult.Rejected -> notApplicable.add(NotApplicablePending(operation.operationId, result))
            }
        }
        return reapplied to notApplicable
    }

    /**
     * A pending purge on the device (`page.purge`, "Delete forever"): deletes what [operation]'s purges remove
     * ([Purge.purgedRows]) and records each row as its own before-image (ordinals from [ordinalStart]), so a rebase's
     * unwind puts it back and a refused purge brings the page back to the trash. Once the server took it, the feed
     * removes the page's scope (A21) and the rows stay gone. Returns the deleted rows' keys.
     */
    suspend fun deletePurgedRows(
        executor: SqlExecutor,
        deviceSequence: Long,
        operation: Operation,
        ordinalStart: Int,
        touched: TouchedRows? = null,
    ): List<RowKey> {
        if (!Purge.purges(operation)) return emptyList()
        val rows = Purge.purgedRows(SqlStateView(executor), Purge.purgedPageIds(operation))
        for ((offset, row) in rows.withIndex()) {
            executor.execute(
                ClientSql.INSERT_BEFORE_IMAGE,
                listOf(
                    SqlValue.Integer(deviceSequence),
                    SqlValue.Integer((ordinalStart + offset).toLong()),
                    SqlValue.Text(row.entityKind.storageName),
                    SqlValue.Text(row.entityId),
                    SqlValue.Text(RowCodec.encode(row)),
                ),
            )
            RowSql.deleteRow(executor, row.entityKind, row.entityId)
            touched?.record(row.rowKey, null)
        }
        return rows.map { it.rowKey }
    }

    /** Writes the after-images of [rowWrites] and records their before-images under [deviceSequence]. */
    suspend fun writeRowsAndBeforeImages(executor: SqlExecutor, deviceSequence: Long, rowWrites: List<RowWrite>) {
        for ((ordinal, rowWrite) in rowWrites.withIndex()) {
            RowSql.writeRow(executor, rowWrite.after)
            executor.execute(
                ClientSql.INSERT_BEFORE_IMAGE,
                listOf(
                    SqlValue.Integer(deviceSequence),
                    SqlValue.Integer(ordinal.toLong()),
                    SqlValue.Text(rowWrite.entityKind.storageName),
                    SqlValue.Text(rowWrite.entityId),
                    SqlValue.textOrNull(rowWrite.before?.let(RowCodec::encode)),
                ),
            )
        }
    }
}

/** [RebaseScope] on the rebase transaction's executor. */
internal class SqlRebaseScope(private val executor: SqlExecutor, private val touched: TouchedRows? = null) : RebaseScope {
    override val confirmedView: SqlStateView = SqlStateView(executor)

    override suspend fun applyFeedRows(rows: List<Row>) {
        val writes = ArrayList<RowWrite>(rows.size)
        for (row in rows) {
            val before = RowSql.readRow(executor, row.entityKind, row.entityId)
            if (before == row) continue
            RowSql.writeRow(executor, row)
            writes += RowWrite.of(before, row)
        }
        touched?.recordPulled(writes)
    }

    override suspend fun applyStagedFeed(replace: Boolean) {
        // Schema rows are few: their before-images make rename follow-ups work after a large feed too.
        val typesBefore = executor.query(RowSql.SELECT_ALL_TYPES, readRow = RowSql::readType).associateBy { it.id }
        val propertiesBefore = executor.query(RowSql.SELECT_ALL_PROPERTIES, readRow = RowSql::readProperty).associateBy { it.id }
        // A `replace` feed is the whole state: rows it leaves out leave the device, with what is derived from them (G29).
        val idsBefore = if (replace) PurgeSql.allRowIds(executor) else emptySet()
        val statements = if (replace) ClientSql.REPLACE_WITH_STAGED_FEED else ClientSql.MERGE_STAGED_FEED
        for (sql in statements) executor.execute(sql)
        if (replace) {
            val gone = idsBefore - PurgeSql.allRowIds(executor)
            if (gone.isNotEmpty()) {
                PurgeSql.purgeDerived(executor, gone)
                touched?.recordRemoved(null, gone)
            }
        }
        val schemaWrites = ArrayList<RowWrite>()
        for (type in executor.query(RowSql.SELECT_ALL_TYPES, readRow = RowSql::readType)) {
            val before: TypeDefinition? = typesBefore[type.id]
            if (before != type) schemaWrites += RowWrite.of(before, type)
        }
        for (property in executor.query(RowSql.SELECT_ALL_PROPERTIES, readRow = RowSql::readProperty)) {
            val before: PropertyDefinition? = propertiesBefore[property.id]
            if (before != property) schemaWrites += RowWrite.of(before, property)
        }
        touched?.recordEverything(schemaWrites)
    }

    override suspend fun removeScope(scope: FeedScope) {
        val id = listOf(SqlValue.Text(scope.id))
        val ids = PurgeSql.rowIdsOf(executor, scope)
        when (scope.kind) {
            FeedScopeKind.Page -> removePageContent(scope.id)
            FeedScopeKind.PageValues -> for (sql in ClientSql.DELETE_PAGE_VALUES) executor.execute(sql, id)
            FeedScopeKind.Type -> {
                val descriptionPages = executor.query(ClientSql.SELECT_DESCRIPTION_PAGES, id) { it.text(0) }
                for (pageId in descriptionPages) removePageContent(pageId)
                executor.execute(ClientSql.DELETE_PROPERTIES_OF_TYPE, id)
                executor.execute(ClientSql.DELETE_TYPE, id)
            }
            FeedScopeKind.SavedView -> executor.execute(ClientSql.DELETE_SAVED_VIEW, id)
        }
        executor.execute(PurgeSql.DELETE_LEVEL, listOf(SqlValue.Text(scope.kind.storageName), SqlValue.Text(scope.id)))
        PurgeSql.purgeDerived(executor, ids)
        touched?.recordEverything()
        touched?.recordRemoved(scope, ids)
    }

    override fun recordMovedOut(scope: FeedScope, targetWorkspaceId: String) {
        touched?.recordMovedOut(scope, targetWorkspaceId)
    }

    override suspend fun storeAccess(access: FeedAccess, levels: List<FeedLevel>, replace: Boolean, at: Instant) {
        val header = listOf(
            ClientSql.ACCESS_COMPLETE_KEY to access.complete.toString(),
            ClientSql.ACCESS_ROLE_KEY to (access.role ?: ""),
            ClientSql.ACCESS_CAPABILITIES_KEY to access.capabilities.joinToString(","),
        )
        var changed = false
        for ((key, value) in header) {
            if (ClientSql.syncValue(executor, key) != value) changed = true
            ClientSql.setSyncValue(executor, key, value)
        }
        ClientSql.setSyncValue(executor, ClientSql.ACCESS_CONFIRMED_AT_KEY, at.toString())
        if (replace) executor.execute(PurgeSql.DELETE_ALL_LEVELS)
        // A whole-state feed has a level per page: multi-row statements (docs/web-load-perf.md).
        executor.insertRows(
            PurgeSql.UPSERT_LEVEL,
            levels.map { level ->
                listOf(SqlValue.Text(level.scope.kind.storageName), SqlValue.Text(level.scope.id), SqlValue.Text(level.level), SqlValue.Text(at.toString()))
            },
        )
        if (changed || levels.isNotEmpty()) touched?.recordAccessChanged()
    }

    /** A page's row and everything on it (A15), with this device's own state about it (A21). */
    private suspend fun removePageContent(pageId: String) {
        val id = listOf(SqlValue.Text(pageId))
        for (sql in ClientSql.DELETE_PAGE_CONTENT) executor.execute(sql, id)
    }

    override suspend fun removeRow(key: RowKey) {
        val before = RowSql.readRow(executor, key.entityKind, key.entityId) ?: return
        RowSql.deleteRow(executor, key.entityKind, key.entityId)
        touched?.record(before.rowKey, null)
    }

    override suspend fun confirmThrough(
        confirmedDeviceSequence: Long,
        rejections: List<FeedRejection>,
        at: Instant,
    ): List<OperationId> {
        val rejectedHere = ArrayList<OperationId>()
        val byOperation = rejections.associateBy { it.operationId }
        val settled = executor.query(ClientSql.SELECT_OUTBOX_THROUGH, listOf(SqlValue.Integer(confirmedDeviceSequence))) { row ->
            Triple(row.long(0), OperationId(row.text(1)), row.text(2))
        }
        for ((deviceSequence, operationId, operationJson) in settled) {
            val rejection = byOperation[operationId]
            if (rejection != null) {
                executor.execute(ClientSql.DELETE_OUTBOX, listOf(SqlValue.Integer(deviceSequence)))
                executor.execute(
                    ClientSql.INSERT_REJECTED,
                    listOf(
                        SqlValue.Text(operationId.value),
                        SqlValue.Text(operationJson),
                        SqlValue.Text(rejection.reason),
                        SqlValue.Text(rejection.detail),
                        SqlValue.Text(at.toString()),
                    ),
                )
                rejectedHere += operationId
            } else {
                executor.execute(ClientSql.DELETE_OUTBOX, listOf(SqlValue.Integer(deviceSequence)))
                executor.execute(
                    ClientSql.INSERT_OWN_OPERATION,
                    listOf(SqlValue.Integer(deviceSequence), SqlValue.Text(operationId.value), SqlValue.Text(operationJson), SqlValue.Text(at.toString())),
                )
            }
        }
        return rejectedHere
    }

    override suspend fun storeFeedPosition(cursor: String, workspaceId: String) {
        ClientSql.setSyncValue(executor, ClientSql.FEED_CURSOR_KEY, cursor)
        ClientSql.setSyncValue(executor, ClientSql.SERVER_WORKSPACE_ID_KEY, workspaceId)
    }

    override suspend fun rejectPending(
        operationId: OperationId,
        reason: RejectionReason,
        detail: String,
        rejectedAt: Instant,
    ) {
        val operationJson = removeFromOutbox(operationId) ?: return
        executor.execute(
            ClientSql.INSERT_REJECTED,
            listOf(
                SqlValue.Text(operationId.value),
                SqlValue.Text(operationJson),
                SqlValue.Text(HikiJson.client.encodeToJsonElement(RejectionReason.serializer(), reason).jsonPrimitive.content),
                SqlValue.Text(detail),
                SqlValue.Text(rejectedAt.toString()),
            ),
        )
    }

    override suspend fun moveDeletesAheadForFullWorkspace(): Int {
        val entries = FullWorkspaceOutbox.read(executor)
        val order = FullWorkspaceOutbox.plan(entries, confirmedView) ?: return 0
        return FullWorkspaceOutbox.rewrite(executor, entries, order)
    }

    /** Removes [operationId] from the outbox if it is there; returns its JSON. */
    private suspend fun removeFromOutbox(operationId: OperationId): String? {
        val row = executor.query(ClientSql.SELECT_OUTBOX_BY_OPERATION_ID, listOf(SqlValue.Text(operationId.value))) {
            it.long(0) to it.text(1)
        }.firstOrNull() ?: return null
        executor.execute(ClientSql.DELETE_OUTBOX, listOf(SqlValue.Integer(row.first)))
        return row.second
    }
}

/**
 * The rows one rebase wrote (docs/databases.md D4.3, G17), collected in write order so the last state of each row is
 * its state after the rebase: unwinding (the before-images), the feed's rows, the re-applied pending ones. A large
 * (staged) feed or a removed scope touches everything ([everything]).
 */
internal class TouchedRows {
    private val rows = LinkedHashMap<RowKey, Row?>()
    private val pulled = ArrayList<RowWrite>()
    private val reapplied = ArrayList<RowWrite>()
    private var everything = false

    fun record(key: RowKey, after: Row?) {
        rows[key] = after
    }

    fun recordPulled(writes: List<RowWrite>) {
        pulled += writes
        for (write in writes) rows[write.rowKey] = write.after
    }

    fun recordReapplied(writes: List<RowWrite>) {
        reapplied += writes
        for (write in writes) rows[write.rowKey] = write.after
    }

    /** Anything may have changed (a large feed, a removed scope); [schemaWrites] are still told (rename follow-ups). */
    fun recordEverything(schemaWrites: List<RowWrite> = emptyList()) {
        everything = true
        pulled += schemaWrites
    }

    private val removedScopes = LinkedHashSet<FeedScope>()
    private val removedIds = LinkedHashSet<String>()
    private var accessChanged = false

    /** A21: [scope] left the device (if not null) with the rows [ids]; in-memory caches must forget them. */
    fun recordRemoved(scope: FeedScope?, ids: Collection<String>) {
        if (scope != null) removedScopes += scope
        removedIds += ids
        accessChanged = accessChanged || scope != null
    }

    /** The device's own access (levels, role) changed with this feed. */
    fun recordAccessChanged() {
        accessChanged = true
    }

    private val movedOut = LinkedHashMap<FeedScope, String>()

    /** [scope] left the device because it moved to [targetWorkspaceId], where the user can view it (§2.5). */
    fun recordMovedOut(scope: FeedScope, targetWorkspaceId: String) {
        movedOut[scope] = targetWorkspaceId
    }

    fun event(number: Long): StoreEvent.Rebased =
        if (everything) {
            StoreEvent.Rebased(
                number, touched = null, pulled = pulled.filter { it.isSchemaWrite }, reapplied = reapplied.toList(),
                removedScopes = removedScopes.toSet(), removedIds = removedIds.toSet(), accessChanged = accessChanged,
                movedOut = movedOut.toMap(),
            )
        } else {
            StoreEvent.Rebased(
                number, touched = rows.toMap(), pulled = pulled.toList(), reapplied = reapplied.toList(),
                removedScopes = removedScopes.toSet(), removedIds = removedIds.toSet(), accessChanged = accessChanged,
                movedOut = movedOut.toMap(),
            )
        }

    private val RowWrite.isSchemaWrite: Boolean
        get() = entityKind == EntityKind.Type || entityKind == EntityKind.Property
}
