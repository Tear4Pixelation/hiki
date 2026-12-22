package io.hiki.storage

import io.hiki.core.model.Block
import io.hiki.core.model.OperationId
import io.hiki.core.model.Page
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.Row
import io.hiki.core.model.TypeDefinition
import io.hiki.core.model.TypeMembership
import io.hiki.core.model.PagePreviewOverride
import io.hiki.core.model.SavedView
import io.hiki.core.operations.HikiJson
import io.hiki.core.operations.Operation
import io.hiki.core.operations.RejectionReason
import io.hiki.core.sql.RowSql
import io.hiki.core.sql.SqlExecutor
import io.hiki.core.sql.SqlValue
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Instant

/** One pending operation as stored: pushed as is, never re-encoded. */
data class OutboxEntry(val deviceSequence: Long, val operationId: OperationId, val operationJson: String)

/** Where the client stands with its server (`sync_state`, docs/operations.md §5.1, accounts.md A18). */
data class StoredSyncState(
    /** The sealed cursor of the last feed applied (opaque); null before the first feed or after adopting a workspace. */
    val cursor: String?,
    /** The server's workspace this data belongs to; null before the first feed (a fresh client). */
    val workspaceId: String?,
)

/** An operation the server rejected, kept so the user can recover its content (§6.4). */
data class RejectedOperation(
    val operation: Operation,
    val reason: RejectionReason?,
    val reasonName: String,
    val detail: String,
    val rejectedAt: Instant,
    /** The user has seen it and closed the list ([SyncStorage.acknowledgeRejected]): kept, but no longer needs attention. */
    val acknowledged: Boolean = false,
)

/**
 * The client-side storage steps of sync (docs/operations.md §6.3, §6.4), used by [SyncClient]. Writes go through
 * the store's single writer, in order with local submits.
 */
/** Columns of [io.hiki.core.sql.RowSql.PAGE_COLUMNS]; the rowid follows them in [SyncStorage.stagedPagesAfter]. */
private val PAGE_COLUMN_COUNT = io.hiki.core.sql.RowSql.PAGE_COLUMNS.split(',').size

class SyncStorage internal constructor(private val database: ClientDatabase, private val writer: LocalOperationWriter) {
    suspend fun syncState(): StoredSyncState = database.read { executor ->
        StoredSyncState(
            cursor = ClientSql.syncValue(executor, ClientSql.FEED_CURSOR_KEY),
            workspaceId = ClientSql.syncValue(executor, ClientSql.SERVER_WORKSPACE_ID_KEY),
        )
    }

    /**
     * The user this database belongs to (`device.owner_user_id`), recorded after its first successful sync with a known
     * user ([claimOwner]); null before that, and for local-only or older databases. Another user's session must never
     * open it (security review S1 follow-up: a database left behind by a removed account).
     */
    suspend fun ownerUserId(): String? = database.read { executor -> ClientSql.deviceValue(executor, ClientSql.OWNER_USER_KEY) }

    /** Records [userId] as this database's owner if it has none yet; an existing owner is never replaced. */
    suspend fun claimOwner(userId: String) = writer.transaction { executor ->
        if (ClientSql.deviceValue(executor, ClientSql.OWNER_USER_KEY) == null) ClientSql.setDeviceValue(executor, ClientSql.OWNER_USER_KEY, userId)
    }

    /** Up to [limit] outbox entries after [deviceSequence], in order. */
    suspend fun outboxAfter(deviceSequence: Long, limit: Int): List<OutboxEntry> = database.read { executor ->
        executor.query(ClientSql.SELECT_OUTBOX_AFTER, listOf(SqlValue.Integer(deviceSequence), SqlValue.Integer(limit.toLong()))) {
            OutboxEntry(it.long(0), OperationId(it.text(1)), it.text(2))
        }
    }

    /**
     * True if the outbox holds a delete that [RebaseScope.moveDeletesAheadForFullWorkspace] might move ahead of an
     * operation a full workspace refuses (a cheap check, no rebase).
     */
    suspend fun mayMoveDeletesAhead(): Boolean = database.read { executor ->
        FullWorkspaceOutbox.mayPromote(FullWorkspaceOutbox.read(executor).map { it.operation })
    }

    suspend fun pendingCount(): Int =
        database.read { executor -> executor.query(ClientSql.COUNT_OUTBOX) { it.long(0) }.single().toInt() }

    /**
     * Operations the server refused that this device keeps (offline-first: nothing typed is lost), oldest first: what
     * the "couldn't be saved" details list ("Show"), and the input of **Export my changes**
     * ([io.hiki.core.sync.recoverableChangesMarkdown]). Each has its operation, the reason ([RejectedOperation.reason],
     * null for a reason this build doesn't know, see [RejectedOperation.reasonName]), the server's detail and when it
     * was refused. Kept until [discardRejected].
     *
     * Example: `val markdown = recoverableChangesMarkdown(store.syncStorage.rejectedOperations().map { it.operation }, tree::titleOf)`.
     */
    suspend fun rejectedOperations(): List<RejectedOperation> = database.read { executor ->
        val acknowledged = acknowledgedRejections(executor)
        executor.query(ClientSql.SELECT_REJECTED) { row ->
            val reasonName = row.text(2)
            RejectedOperation(
                operation = HikiJson.client.decodeFromString(Operation.serializer(), row.text(1)),
                reason = runCatching { HikiJson.client.decodeFromJsonElement(RejectionReason.serializer(), JsonPrimitive(reasonName)) }.getOrNull(),
                reasonName = reasonName,
                detail = row.text(3),
                rejectedAt = Instant.parse(row.text(4)),
                acknowledged = row.text(0) in acknowledged,
            )
        }
    }

    /**
     * How many refused operations still need the user's attention: kept ones not yet [acknowledgeRejected]. This, not
     * the number kept, is what keeps the sync status at "needs attention" ([SyncStatus.rejectedOperations]).
     */
    suspend fun unacknowledgedRejectedCount(): Int = database.read { executor ->
        val acknowledged = acknowledgedRejections(executor)
        executor.query(ClientSql.SELECT_REJECTED) { it.text(0) }.count { it !in acknowledged }
    }

    /**
     * The user saw the refused operations [operationIds] and closed the list (**Done** in "… couldn't be saved"): they
     * stop needing attention, for good (persisted), and the sync status returns to OK once nothing else is pending.
     * Their content stays kept (`rejected_operations`, Export my changes) until [discardRejected]. Ids no longer kept
     * are dropped from the record.
     *
     * Example: `store.syncStorage.acknowledgeRejected(shown.map { it.operation.operationId })`.
     */
    suspend fun acknowledgeRejected(operationIds: Collection<OperationId>) {
        if (operationIds.isEmpty()) return
        writer.transaction { executor ->
            val kept = executor.query(ClientSql.SELECT_REJECTED) { it.text(0) }.toHashSet()
            val acknowledged = (acknowledgedRejections(executor) + operationIds.map { it.value }).filter { it in kept }
            ClientSql.setDeviceValue(executor, ClientSql.ACKNOWLEDGED_REJECTIONS_KEY, acknowledged.sorted().joinToString("\n"))
        }
    }

    private suspend fun acknowledgedRejections(executor: SqlExecutor): Set<String> =
        ClientSql.deviceValue(executor, ClientSql.ACKNOWLEDGED_REJECTIONS_KEY)
            ?.split('\n')?.filterTo(HashSet()) { it.isNotEmpty() }
            .orEmpty()

    /**
     * Forgets the rejected operation [operationId] for good: the user dealt with it (docs/properties.md §4.3, the
     * subproperty conflict dialog: **Discard**, or after **Make “ka” a Group again** was submitted). Until then rejected
     * operations are kept so their content can be recovered. Nothing else changes (a rejected operation was never
     * applied). True if it was there.
     *
     * Example (the dialog's **Discard**): `rejected.forEach { store.syncStorage.discardRejected(it.operation.operationId) }`.
     */
    suspend fun discardRejected(operationId: OperationId): Boolean = writer.transaction { executor ->
        val before = executor.query(ClientSql.SELECT_REJECTED) { it.text(0) }.count { it == operationId.value }
        executor.execute(ClientSql.DELETE_REJECTED, listOf(SqlValue.Text(operationId.value)))
        before > 0
    }

    /** Empties the staging tables (before staging a large feed, A18, and after a failed one). */
    suspend fun clearStagedFeed() = writer.transaction { executor ->
        for (sql in ClientSql.CLEAR_STAGED_TABLES) executor.execute(sql)
    }

    /** Adds rows of a large feed (of any kind) to the staging tables in one short transaction (the UI keeps working). */
    suspend fun stageFeedRows(rows: List<Row>) = writer.transaction { executor ->
        // Consecutive rows of one kind go in multi-row statements (docs/web-load-perf.md: one worker message per
        // statement on the web, not per row).
        val inserts = RowInserts(executor)
        for (row in rows) {
            when (row) {
                is Page -> inserts.add(ClientSql.INSERT_STAGED_PAGE, RowSql.pageArguments(row))
                is Block -> inserts.add(ClientSql.INSERT_STAGED_BLOCK, RowSql.blockArguments(row))
                is TypeDefinition -> inserts.add(ClientSql.INSERT_STAGED_TYPE, RowSql.typeArguments(row))
                is PropertyDefinition -> inserts.add(ClientSql.INSERT_STAGED_PROPERTY, RowSql.propertyArguments(row))
                is TypeMembership -> inserts.add(ClientSql.INSERT_STAGED_MEMBERSHIP, RowSql.membershipArguments(row))
                is PropertyValueRow -> inserts.add(ClientSql.INSERT_STAGED_VALUE, RowSql.valueArguments(row))
                is PagePreviewOverride -> inserts.add(ClientSql.INSERT_STAGED_PREVIEW, RowSql.previewArguments(row))
                is SavedView -> inserts.add(ClientSql.INSERT_STAGED_SAVED_VIEW, RowSql.savedViewArguments(row))
                is io.hiki.core.model.CommentThreadRow -> inserts.add(ClientSql.INSERT_STAGED_COMMENT_THREAD, RowSql.commentThreadArguments(row))
                is io.hiki.core.model.CommentRow -> inserts.add(ClientSql.INSERT_STAGED_COMMENT, RowSql.commentArguments(row))
                is io.hiki.core.model.PageIterationRow -> inserts.add(ClientSql.INSERT_STAGED_PAGE_ITERATION, RowSql.pageIterationArguments(row))
            }
        }
        inserts.flush()
    }

    /**
     * The pages staged since [afterRowId] (description pages left out) with the staging table's last rowid, for a first
     * sync's sidebar preview (docs/web-load-perf.md P2). Read only: the live tables stay untouched until the feed is
     * integrated in one transaction.
     */
    suspend fun stagedPagesAfter(afterRowId: Long): Pair<List<io.hiki.core.model.Page>, Long> = database.read { executor ->
        var lastRowId = afterRowId
        val pages = executor.query(
            "SELECT ${io.hiki.core.sql.RowSql.PAGE_COLUMNS}, rowid FROM snapshot_pages WHERE rowid > ? ORDER BY rowid",
            listOf(SqlValue.Integer(afterRowId)),
        ) { row ->
            lastRowId = maxOf(lastRowId, row.long(PAGE_COLUMN_COUNT))
            io.hiki.core.sql.RowSql.readPage(row)
        }
        pages.filter { it.descriptionOf == null } to lastRowId
    }

    /** Rows in the staging tables (a staged feed must hold exactly the rows its end line counts). */
    suspend fun stagedRowCount(): Long = database.read { executor ->
        executor.query(ClientSql.COUNT_STAGED_ROWS) { row -> (0 until ClientSql.STAGED_TABLE_COUNT).sumOf { row.long(it) } }.single()
    }

    /**
     * Forgets which workspace the data belongs to and where its feed stood, after the user confirmed adopting a new
     * one (§7): the next sync runs like a fresh client's (push the outbox, then a whole-state feed that replaces the
     * confirmed rows; pending operations are re-applied on top, or rejected by the new server and kept).
     */
    suspend fun forgetWorkspace() = writer.transaction { executor ->
        executor.execute(ClientSql.DELETE_SYNC_VALUE, listOf(SqlValue.Text(ClientSql.SERVER_WORKSPACE_ID_KEY)))
        executor.execute(ClientSql.DELETE_SYNC_VALUE, listOf(SqlValue.Text(ClientSql.FEED_CURSOR_KEY)))
    }

    /**
     * The device's replica of its own access (M8.3, docs/accounts.md "UI-facing API": offline is first-class): the role,
     * rights and `complete` of the last feed's header, and the level on every scope the device holds. Null if the device
     * never received a feed (local-only, or not yet synced): then no limits are known and everything stays enabled.
     *
     * The editor builds its policy from it and never asks the server (`replicaAccess()?.policy(pageNodes(), connected)`,
     * see [io.hiki.core.access.ReplicaAccessState.policy]); the access-change dialogs compare the state before and after a
     * feed ([StoreEvent.Rebased.accessChanged], [StoreEvent.Rebased.removedScopes]); "Why was my change refused?" passes
     * the policy to [io.hiki.core.access.explainRefusedChange] with `changedAt` from [ReplicaAccessState.changedAt].
     *
     * Example:
     * ```
     * val access = store.syncStorage.replicaAccess()
     * val policy = access?.policy(store.syncStorage.pageNodes(), connected = sync.status.value.connected)
     * saveButton.enabled = policy?.canEdit(pageId) ?: true
     * ```
     */
    suspend fun replicaAccess(): io.hiki.core.access.ReplicaAccessState? = database.read { executor ->
        val complete = ClientSql.syncValue(executor, ClientSql.ACCESS_COMPLETE_KEY) ?: return@read null
        val levels = LinkedHashMap<io.hiki.core.sync.FeedScope, io.hiki.core.sync.ScopeLevel>()
        val changedAt = LinkedHashMap<io.hiki.core.sync.FeedScope, Instant>()
        executor.query(PurgeSql.SELECT_LEVELS) { row ->
            val kind = runCatching { io.hiki.core.sync.FeedScopeKind.fromStorageName(row.text(0)) }.getOrNull()
            val level = io.hiki.core.sync.ScopeLevel.fromStorageName(row.text(2))
            if (kind != null && level != null) {
                val scope = io.hiki.core.sync.FeedScope(kind, row.text(1))
                levels[scope] = level
                changedAt[scope] = Instant.parse(row.text(3))
            }
        }
        io.hiki.core.access.ReplicaAccessState(
            complete = complete.toBoolean(),
            role = io.hiki.core.sync.workspaceRoleOfWire(ClientSql.syncValue(executor, ClientSql.ACCESS_ROLE_KEY)),
            capabilities = io.hiki.core.sync.capabilitiesOfWire(
                ClientSql.syncValue(executor, ClientSql.ACCESS_CAPABILITIES_KEY).orEmpty().split(',').filter { it.isNotEmpty() },
            ),
            levels = levels,
            changedAt = changedAt,
            confirmedAt = ClientSql.syncValue(executor, ClientSql.ACCESS_CONFIRMED_AT_KEY)?.let(Instant::parse),
        )
    }

    /** The device's page tree as [io.hiki.core.access.ReplicaAccessState.policy] needs it (every page it holds or created). */
    suspend fun pageNodes(): Map<io.hiki.core.model.PageId, io.hiki.core.access.PageReplicaNode> = database.read { executor ->
        executor.query("SELECT id, parent_id, description_of FROM pages") { row ->
            io.hiki.core.model.PageId(row.text(0)) to io.hiki.core.access.PageReplicaNode(
                if (row.isNull(1)) null else io.hiki.core.model.PageId(row.text(1)),
                if (row.isNull(2)) null else io.hiki.core.model.TypeId(row.text(2)),
            )
        }.toMap()
    }
}
