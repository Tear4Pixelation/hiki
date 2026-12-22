package io.hiki.storage

import io.hiki.core.model.DeviceId
import io.hiki.core.model.OperationId
import io.hiki.core.operations.ApplyContext
import io.hiki.core.operations.ApplyResult
import io.hiki.core.operations.Change
import io.hiki.core.operations.HikiJson
import io.hiki.core.operations.Operation
import io.hiki.core.model.Row
import io.hiki.core.operations.RowKey
import io.hiki.core.operations.RowWrite
import io.hiki.core.operations.SubmittedOperation
import io.hiki.core.operations.TextReplacement
import io.hiki.core.operations.LocalTextWrites
import io.hiki.core.operations.TreeReader
import io.hiki.core.operations.UndoChange
import io.hiki.core.operations.UndoSubmitter
import io.hiki.core.operations.UndoTransactionRunner
import io.hiki.core.operations.applyOperation
import io.hiki.core.sql.SqlExecutor
import io.hiki.core.sql.SqlStateView
import io.hiki.core.sql.SqlValue
import io.hiki.core.text.DeviceTextClocks
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.time.Clock

/** The outcome of [LocalOperationWriter.submit]. */
sealed interface SubmitResult {
    /** Written in one transaction: rows, outbox entry and before-images. */
    data class Committed(
        val operation: Operation,
        val rowWrites: List<RowWrite>,
        val inverse: List<UndoChange>,
        /**
         * The request's `staleTextFallback` was written instead of its changes (docs/rtc-r5.md §3.5, §5): the ids the
         * editor made for them are in no state, so its replica must not name them again.
         */
        val wroteFallback: Boolean = false,
        /** Characters its text undo changes typed again under new ids ([io.hiki.core.operations.TextUndo.resolve]). */
        val textReplacements: List<TextReplacement> = emptyList(),
    ) : SubmitResult {
        /** For [io.hiki.core.operations.UndoManager.recordLocal] and undo submitters. */
        fun asSubmitted(): SubmittedOperation = SubmittedOperation(operation.operationId, inverse, textReplacements)
    }

    /**
     * Nothing was written and no device sequence was used. The UI runs the same validation first, so this is a bug
     * (§5.2): log it and reload the page state.
     */
    data class Rejected(val changes: List<Change>, val rejection: ApplyResult.Rejected) : SubmitResult
}

/**
 * Notifications after a commit: the UI refreshes, the sync loop wakes up, the database engine updates its index.
 * [number] counts the events of one writer from 1 without gaps: a collector that sees a gap missed events (the flow
 * drops the oldest for slow collectors) and must reload what it derived from them.
 */
sealed interface StoreEvent {
    val number: Long

    data class OperationCommitted(val operation: Operation, val rowWrites: List<RowWrite>, override val number: Long = 0) : StoreEvent

    /**
     * The server's rows were integrated under the pending operations (a feed, accounts.md A18), or pending ones were
     * rejected (docs/databases.md D4.3, G17). This is the **row diff** every client consumer reacts to (G5: nothing
     * on the client sees another device's operations).
     *
     * [touched]: every row the rebase wrote and its state afterwards (null: the row is gone); null for a large (staged)
     * feed or a removed scope, where anything may have changed. [pulled]: the feed's rows that changed, each with the
     * confirmed row it replaced as before-image (for a staged feed only the type and property rows, for rename
     * follow-ups); [reapplied]: the writes of the pending operations re-applied on top.
     *
     * Example (a view that re-reads when its block changed):
     * ```
     * store.writer.events.collect { event ->
     *     if (event is StoreEvent.Rebased && (event.touched == null || blockKey in event.touched)) reload()
     * }
     * ```
     */
    data class Rebased(
        override val number: Long = 0,
        val touched: Map<RowKey, Row?>? = null,
        val pulled: List<RowWrite> = emptyList(),
        val reapplied: List<RowWrite> = emptyList(),
        /**
         * The scopes the feed removed from this device (A21 purge, M8.3): the principal lost access to them. The UI closes
         * an editor on such a page ("You no longer have access to this page").
         */
        val removedScopes: Set<io.hiki.core.sync.FeedScope> = emptySet(),
        /**
         * The ids of every row this device no longer holds after the rebase (pages, blocks, types, properties, saved
         * views; a removed scope's rows, or rows a `replace` feed left out). In-memory caches drop what mentions them:
         * undo groups ([io.hiki.core.operations.UndoManager.dropGroupsMentioning]), open editors, derived indexes (G29).
         */
        val removedIds: Set<String> = emptySet(),
        /** True if the device's own access changed with this feed (a level, the role, a removed scope). */
        val accessChanged: Boolean = false,
        /**
         * The page scopes among [removedScopes] that moved to another workspace where this user can view them now, with
         * that workspace's id (the feed removal's `targetWorkspaceId`, move-across-workspaces.md §2.5). Empty for every
         * other removal, so the UI keeps its access-lost text there and never learns anything about the target.
         */
        val movedOut: Map<io.hiki.core.sync.FeedScope, String> = emptyMap(),
    ) : StoreEvent
}

/**
 * The single serialized writer of a client (docs/operations.md §5.2). Requests run one after another on one
 * coroutine; each [submit] is one transaction: allocate the device sequence, apply against the SQLite view with
 * `serverSequence = null`, write the rows, the outbox entry and the pending before-images, commit, notify.
 *
 * The editor updates its in-memory state immediately and calls [enqueue] without waiting; [awaitIdle] is the store
 * side of flush (§5.3).
 */
class LocalOperationWriter internal constructor(
    private val database: ClientDatabase,
    val deviceId: DeviceId,
    scope: CoroutineScope,
    private val clock: Clock = Clock.System,
    /** The persisted `device.next_text_clock` (0 when absent). */
    initialTextClock: Long = 0,
) : UndoTransactionRunner {
    /**
     * Where every text CRDT id of this device comes from (docs/rtc.md §2.4, "Clock allocation"): the editor's replica
     * allocates from it at once (typing), this writer inside its transaction (diffs of the client rule, undo
     * re-inserts, the reuse guard). Persisted with every commit as `device.next_text_clock`.
     */
    val textClocks: DeviceTextClocks = DeviceTextClocks(deviceId, initialTextClock)

    private sealed interface Request

    private class SubmitRequest(
        val changes: List<Change>,
        val fullTextAsDeltas: Boolean,
        val result: CompletableDeferred<SubmitResult>,
        val staleTextFallback: List<Change>? = null,
    ) : Request

    private class RebaseRequest(val run: suspend () -> Unit) : Request

    private val requests = Channel<Request>(Channel.UNLIMITED)
    private val queuedRequests = MutableStateFlow(0)
    private var eventCount = 0L
    private val emitted = MutableStateFlow(0L)
    private val eventFlow = MutableSharedFlow<StoreEvent>(
        extraBufferCapacity = EVENT_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    private val loop: Job = scope.launch {
        for (request in requests) {
            try {
                when (request) {
                    is SubmitRequest -> runSubmit(request)
                    is RebaseRequest -> request.run()
                }
            } finally {
                queuedRequests.update { it - 1 }
            }
        }
    }

    /** Commits and rebases, in order. Slow collectors may miss events (the oldest are dropped). */
    val events: SharedFlow<StoreEvent> = eventFlow.asSharedFlow()

    /** The [StoreEvent.number] of the last event emitted (0 before the first). */
    val lastEventNumber: StateFlow<Long> = emitted.asStateFlow()

    private fun nextEventNumber(): Long = ++eventCount

    private fun emit(event: StoreEvent) {
        eventFlow.tryEmit(event)
        emitted.value = event.number
    }

    /** Requests submitted but not finished yet; 0 when idle. */
    val queueSize: StateFlow<Int> = queuedRequests.asStateFlow()

    /**
     * Queues [changes] as one operation and returns without waiting for the write.
     *
     * [fullTextAsDeltas]: write each `block.editText` with a current base as a `block.textDelta` of this device's own
     * ids ([LocalTextWrites], docs/rtc.md §2.4). Only for a writer that coordinates its text replica with the store,
     * the page editor: it never holds unwritten ids of this device in a block when it asks for this. Others keep the
     * diff of the `~diff` replica, which can't collide with an editor's unwritten ids.
     */
    fun enqueue(changes: List<Change>, fullTextAsDeltas: Boolean = false, staleTextFallback: List<Change>? = null): Deferred<SubmitResult> {
        val result = CompletableDeferred<SubmitResult>()
        send(SubmitRequest(changes, fullTextAsDeltas, result, staleTextFallback))
        return result
    }

    /** Writes [changes] as one operation and waits for the commit ([fullTextAsDeltas]: see [enqueue]). */
    suspend fun submit(changes: List<Change>, fullTextAsDeltas: Boolean = false): SubmitResult = enqueue(changes, fullTextAsDeltas).await()

    /** Suspends until every request queued so far (and any queued meanwhile) has finished: the store side of flush. */
    suspend fun awaitIdle() {
        queuedRequests.first { it == 0 }
    }

    /**
     * Integrates confirmed operations under the pending ones (§6.4), in one transaction on the writer:
     * unwind the pending operations (step 2), run [integrate] on the confirmed state (steps 3, 5, 6 and server
     * rejections, see [RebaseScope]), re-apply the pending operations (step 4). If [integrate] throws, everything is
     * rolled back and the exception is rethrown.
     */
    suspend fun <Result> rebase(integrate: suspend RebaseScope.() -> Result): RebaseReport<Result> {
        val report = CompletableDeferred<RebaseReport<Result>>()
        send(
            RebaseRequest {
                try {
                    val touched = TouchedRows()
                    val result = database.transaction { executor ->
                        PendingOperations.unwind(executor, touched)
                        val integrationResult = SqlRebaseScope(executor, touched).integrate()
                        val (reapplied, notApplicable) = PendingOperations.reapply(executor, touched)
                        RebaseReport(integrationResult, reapplied, notApplicable)
                    }
                    emit(touched.event(nextEventNumber()))
                    report.complete(result)
                } catch (failure: Throwable) {
                    report.completeExceptionally(failure)
                }
            },
        )
        return report.await()
    }

    /** Runs [body] in one transaction on the writer, in order with submits and rebases (sync bookkeeping). */
    internal suspend fun <Result> transaction(body: suspend (SqlExecutor) -> Result): Result {
        val outcome = CompletableDeferred<Result>()
        send(
            RebaseRequest {
                try {
                    outcome.complete(database.transaction(body))
                } catch (failure: Throwable) {
                    outcome.completeExceptionally(failure)
                }
            },
        )
        return outcome.await()
    }

    /** Stops accepting requests and waits until the queued ones are done. */
    suspend fun close() {
        requests.close()
        loop.join()
    }

    private fun send(request: Request) {
        queuedRequests.update { it + 1 }
        val sent = requests.trySend(request)
        if (sent.isFailure) {
            queuedRequests.update { it - 1 }
            throw IllegalStateException("The store is closed", sent.exceptionOrNull())
        }
    }

    private suspend fun runSubmit(request: SubmitRequest) {
        try {
            // docs/rtc-r5.md §5.2: typing that names characters a split or merge took to another block of the page goes
            // there, as the server routes it (TextRoutingOnPage); written where it was made for, it sat at the old
            // block's tombstones (in the trash after a merge) or was rejected and replaced by the full-text fallback.
            var result = database.transaction { executor ->
                val changes = TextRoutingOnPage.routed(SqlStateView(executor), request.changes) ?: request.changes
                submitInTransaction(executor, changes, request.fullTextAsDeltas)
            }
            // docs/rtc-r5.md §3.5: the block was reset (a feed brought the new epoch) after the editor made these ops and
            // before they were written: their ids are gone here. The editor's own fallback (its text as a full-text
            // write, re-diffed onto the new state by the client rule) is written instead.
            val fallback = request.staleTextFallback
            if (result is SubmitResult.Rejected && fallback != null && FALLBACK_DETAILS.any { it in result.rejection.detail }) {
                // Rare by design (a reset, a move the editor hasn't followed yet): worth a line in the console.
                println("Hiki: wrote the editor's full-text fallback after ${result.rejection.detail}")
            }
            // docs/rtc-r5.md §5: the same when the feed moved characters the ops name to another block (the server routed
            // or translated them): the ids aren't in this block here any more.
            if (result is SubmitResult.Rejected && fallback != null && FALLBACK_DETAILS.any { it in result.rejection.detail }) {
                result = database.transaction { executor -> submitInTransaction(executor, fallback, request.fullTextAsDeltas) }
                    .let { written -> if (written is SubmitResult.Committed) written.copy(wroteFallback = true) else written }
            }
            if (result is SubmitResult.Committed) {
                emit(StoreEvent.OperationCommitted(result.operation, result.rowWrites, nextEventNumber()))
            }
            request.result.complete(result)
        } catch (failure: Throwable) {
            request.result.completeExceptionally(failure)
        }
    }

    /**
     * Undo planning and submission in one transaction on the writer (docs/operations.md §4): [body] reads the
     * optimistic state of this transaction and each submit writes one operation into it, so neither a local write nor
     * a sync rebase can land between planning and submitting. Committed operations are announced after the commit.
     */
    override suspend fun <Result> inTransaction(body: suspend (view: TreeReader, submit: UndoSubmitter) -> Result): Result {
        val outcome = CompletableDeferred<Result>()
        send(
            RebaseRequest {
                try {
                    val committed = ArrayList<SubmitResult.Committed>()
                    val result = database.transaction { executor ->
                        val submit: UndoSubmitter = { changes ->
                            // Undo writes text like the editor (docs/rtc.md §2.4 client rule): deltas of this device's own ids, never local
                            // `~diff` ids an epoch reset (docs/rtc-r5.md §3) could leave different from the server's.
                            when (val submitted = submitInTransaction(executor, changes, fullTextAsDeltas = true)) {
                                is SubmitResult.Committed -> submitted.also(committed::add).asSubmitted()
                                is SubmitResult.Rejected -> null
                            }
                        }
                        body(SqlStateView(executor), submit)
                    }
                    committed.forEach { emit(StoreEvent.OperationCommitted(it.operation, it.rowWrites, nextEventNumber())) }
                    outcome.complete(result)
                } catch (failure: Throwable) {
                    outcome.completeExceptionally(failure)
                }
            },
        )
        return outcome.await()
    }

    /** §5.2 steps 2–4 inside the caller's transaction. A rejection writes nothing and uses no device sequence. */
    private suspend fun submitInTransaction(executor: SqlExecutor, requestedChanges: List<Change>, fullTextAsDeltas: Boolean = false): SubmitResult {
        val deviceSequence = ClientSql.deviceValue(executor, ClientSql.NEXT_DEVICE_SEQUENCE_KEY)?.toLong() ?: 1L
        // Text undo templates get this device's ids here, against the state they are written on (docs/rtc.md §4.4), and
        // the editor's full-text writes with a current base become deltas of this device's own ids (§2.4, the client rule).
        val textReplacements = ArrayList<TextReplacement>()
        val changes = LocalTextWrites.prepare(requestedChanges, SqlStateView(executor), deviceId, fullTextAsDeltas, textClocks, textReplacements)
        val operation = Operation(
            operationId = OperationId.generate(),
            deviceId = deviceId,
            deviceSequence = deviceSequence,
            createdAt = clock.now(),
            changes = changes,
        )
        return when (val applied = applyOperation(SqlStateView(executor), operation, ApplyContext.Local)) {
            is ApplyResult.Rejected -> SubmitResult.Rejected(changes, applied)
            is ApplyResult.Applied -> {
                executor.execute(
                    ClientSql.INSERT_OUTBOX,
                    listOf(
                        SqlValue.Integer(deviceSequence),
                        SqlValue.Text(operation.operationId.value),
                        SqlValue.Text(HikiJson.client.encodeToString(Operation.serializer(), operation)),
                        SqlValue.Text(operation.createdAt.toString()),
                    ),
                )
                PendingOperations.writeRowsAndBeforeImages(executor, deviceSequence, applied.rowWrites)
                PendingOperations.deletePurgedRows(executor, deviceSequence, operation, ordinalStart = applied.rowWrites.size)
                ClientSql.setDeviceValue(executor, ClientSql.NEXT_DEVICE_SEQUENCE_KEY, (deviceSequence + 1).toString())
                persistTextClocks(executor, changes)
                SubmitResult.Committed(operation, applied.rowWrites, applied.inverse, textReplacements = textReplacements)
            }
        }
    }

    /**
     * Moves [textClocks] past every id of this device that [changes] write (ids that did not come from it: a test's, an
     * old outbox's) and stores it, in the commit's transaction: `device.next_text_clock` is always past every clock of
     * this device in any operation, so not even a rejected operation's ids are handed out again after a restart.
     */
    private suspend fun persistTextClocks(executor: SqlExecutor, changes: List<Change>) {
        for (change in changes) {
            // Block text and titles (docs/rtc-r5.md §6) take their ids from the one device counter.
            val delta = io.hiki.core.operations.TextChanges.deltaOf(change) ?: continue
            for (insert in delta.inserts) {
                if (insert.id.replica == deviceId) textClocks.advanceTo(insert.id.clock + insert.text.length)
            }
        }
        ClientSql.setDeviceValue(executor, ClientSql.NEXT_TEXT_CLOCK_KEY, textClocks.next.toString())
    }

    private companion object {
        const val EVENT_BUFFER = 256

        /** How a stale-seed rejection reads ([io.hiki.core.text.TextDeltaError.StaleSeed] in the apply's detail). */
        const val STALE_SEED_DETAIL = "StaleSeed("

        /** Rejections the editor's full-text fallback answers: a stale seed, ids the block doesn't hold (any more). */
        val FALLBACK_DETAILS: List<String> =listOf(STALE_SEED_DETAIL, "UnknownOrigin(", "UnknownDeleteTarget(", "CrossedOrigins(", "block.split: character")
    }
}
