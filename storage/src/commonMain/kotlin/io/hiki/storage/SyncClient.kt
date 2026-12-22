package io.hiki.storage

import io.hiki.core.model.EntityKind
import io.hiki.core.model.OperationId
import io.hiki.core.model.Row
import io.hiki.core.operations.CoreProtocol
import io.hiki.core.operations.HikiJson
import io.hiki.core.operations.Operation
import io.hiki.core.operations.RowKey
import io.hiki.core.sync.FeedAccess
import io.hiki.core.sync.FullWorkspaceRules
import io.hiki.core.sync.FeedEnd
import io.hiki.core.sync.FeedLevel
import io.hiki.core.sync.FeedLine
import io.hiki.core.sync.FeedScope
import io.hiki.core.sync.FeedScopeKind
import io.hiki.core.sync.PushResult
import io.hiki.core.sync.SyncApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** What sync is doing right now. */
sealed interface SyncPhase {
    data object Idle : SyncPhase
    data object Syncing : SyncPhase

    /**
     * The last attempt failed ([error], e.g. the server can't be reached); the next one starts at [retryAt] (backoff),
     * or earlier when triggered (a local edit, a reconnect). Editing goes on: the device is offline, not broken.
     */
    data class Retrying(val error: String, val retryAt: Instant) : SyncPhase

    /** Sync stopped until something changes; see [BlockedReason]. Local work continues; the outbox keeps queuing. */
    data class Blocked(val reason: BlockedReason) : SyncPhase
}

/** Why sync stopped (no retry until [SyncClient.resume] or [SyncClient.adoptServerWorkspace]). */
sealed interface BlockedReason {
    /**
     * The server is newer than this app: its feed carries rows of a newer `OPS_VERSION`, or it refuses this app's
     * version (426). "Update Hiki to keep syncing"; local work continues.
     */
    data object UpdateRequired : BlockedReason

    /** This app's operation kinds are newer than the server's: the server needs an update. */
    data object ServerTooOld : BlockedReason

    /** The server refused the credentials. */
    data object Unauthorized : BlockedReason

    /**
     * The account's session ended (401 `sessionRevoked`, A3, M8.4b): "Signed out on 16 November at 09:12, from another
     * device. You can keep editing; 3 changes wait here." [reason] is a `SessionEndReasons` value (null: not given),
     * [endedAt] epoch milliseconds, [endedByDevice] the device that signed this one out. Local work continues; after
     * signing in again [SyncClient.resume] syncs the same database.
     */
    data class SessionEnded(val reason: String?, val endedAt: Long? = null, val endedByDevice: String? = null) : BlockedReason

    /**
     * The workspace is gone for this account (404 `notFound`, A21 "Losing the workspace entirely"). The app offers
     * "Export my changes" when anything is unsynced, then deletes the workspace's local database.
     */
    data class WorkspaceLost(val workspaceId: String) : BlockedReason

    /**
     * 404 on the single-workspace sync paths ([SyncTransportException.SyncPathNotFound]): the server doesn't hold this
     * data (a hosted server has only workspace paths, e.g. a database from before the accounts). Never "offline"; the
     * pages stay on this device and nothing is uploaded.
     */
    data object NotOnServer : BlockedReason

    /**
     * The server holds another workspace than the local data (§7: a server reset or a different server). The UI asks
     * "Use the server's workspace?", then calls [SyncClient.adoptServerWorkspace] (or leaves sync stopped).
     */
    data class WorkspaceChanged(val localWorkspaceId: String?, val serverWorkspaceId: String?) : BlockedReason
}

/**
 * Observable sync state (no UI here; [SyncClient.status]). The UI usually wants [SyncClient.overview], which answers
 * "what should the indicator show" directly; this is the raw state behind it.
 */
data class SyncStatus(
    val phase: SyncPhase = SyncPhase.Idle,
    /** Local operations not yet confirmed by the server (the outbox). They are safe on this device. */
    val pendingOperations: Int = 0,
    /** When the last full cycle (push and feed) succeeded; null before the first. */
    val lastSyncedAt: Instant? = null,
    /**
     * Operations the server rejected that still need the user's attention: kept for recovery (`rejected_operations`,
     * "Export my changes") and not yet seen and closed ([SyncClient.acknowledgeRejections]).
     */
    val rejectedOperations: Int = 0,
    /** A non-fatal problem of the last cycle, e.g. an out-of-order push. */
    val warning: String? = null,
    /**
     * The server refused a push because the workspace is over its storage quota (413 `quotaExceeded`, A35): the changes
     * stay on this device ([pendingOperations]) and the server's changes still arrive. Deletes still go through (a full
     * workspace takes them, deploy.md D2), moved ahead of the waiting changes where that is safe. The app shows "This
     * workspace is full" (ui-storage.md). Everything is tried again after a few minutes, or at once after
     * [SyncClient.resume].
     */
    val storageFull: Boolean = false,
    /** True while the live connection (the WebSocket) is up: changes elsewhere arrive within a moment. */
    val connected: Boolean = false,
    /** Feeds applied since this client started (tests and diagnostics wait on it). */
    val feedsApplied: Long = 0,
    /** Rows and removals the last feed brought (diagnostics). */
    val lastFeedRows: Long = 0,
    /**
     * The failure that made this device offline (the last [SyncPhase.Retrying]), kept while the next attempt runs and
     * cleared once an attempt reaches the server (synced or blocked). While it is set the device counts as offline
     * ([shownPhase]): a retry that can't get through doesn't flash "syncing" every few seconds.
     */
    val unreachable: SyncPhase.Retrying? = null,
) {
    /**
     * The phase the UI shows: [phase], except that an attempt running while the server is [unreachable] still shows as
     * that offline phase (the indicator turns to syncing only once the server answers).
     */
    val shownPhase: SyncPhase
        get() = unreachable?.takeIf { phase == SyncPhase.Syncing || phase == SyncPhase.Idle } ?: phase
}

/**
 * The sync state the UI shows (accounts.md "UI-facing API: Sync"): the indicator, its details dialog and the offline
 * banner read this and nothing else. Offline is a normal state, never an error: every edit is saved on the device and
 * synced when the server can be reached again.
 *
 * Example (the indicator):
 * ```
 * syncClient.overview.collect { overview ->
 *     when (overview) {
 *         is SyncOverview.UpToDate -> showCheck("Synced ${overview.lastSyncedAt}")
 *         is SyncOverview.Syncing -> showSpinner(overview.pendingChanges)
 *         is SyncOverview.Offline -> showCloudOff("${overview.pendingChanges} changes saved on this device")
 *         is SyncOverview.NeedsAttention -> showWarning(overview.reason)
 *     }
 * }
 * ```
 */
sealed interface SyncOverview {
    /** Changes this device made that the server hasn't confirmed yet; they are safe on the device. */
    val pendingChanges: Int

    /** Everything on this device is on the server, and the server's changes are here. */
    data class UpToDate(val lastSyncedAt: Instant?) : SyncOverview {
        override val pendingChanges: Int get() = 0
    }

    /** A sync is running (also the very first one), or changes wait for the next cycle while connected. */
    data class Syncing(override val pendingChanges: Int) : SyncOverview

    /**
     * The server can't be reached. Editing works as always; [pendingChanges] are kept on the device and sent when the
     * server answers again (retried by itself from [retryAt]; "Sync now" retries at once). [lastSyncedAt]: when this
     * device last saw the server (null: never).
     */
    data class Offline(override val pendingChanges: Int, val lastSyncedAt: Instant?, val retryAt: Instant?, val error: String?) :
        SyncOverview

    /**
     * Sync stopped and needs the user ([reason]: update the app or the server, sign in again, confirm a different
     * workspace), or the server refused changes that are kept on the device ([unsavedChanges] > 0 with [reason] null:
     * "Export my changes" / "Discard"). Editing still works; [pendingChanges] are kept.
     */
    data class NeedsAttention(override val pendingChanges: Int, val reason: BlockedReason?, val unsavedChanges: Int) :
        SyncOverview

    /**
     * The workspace is over its storage limit ([SyncStatus.storageFull], ui-storage.md): [pendingChanges] wait on the
     * device until there's room; deletes still sync. Outranks syncing (offline and sync stopped say more).
     */
    data class WorkspaceFull(override val pendingChanges: Int, val lastSyncedAt: Instant?) : SyncOverview
}

/** [SyncOverview] of a [SyncStatus] (pure; the mapping [SyncClient.overview] applies). */
fun SyncStatus.overview(): SyncOverview = when (val current = shownPhase) {
    is SyncPhase.Blocked -> SyncOverview.NeedsAttention(pendingOperations, current.reason, rejectedOperations)
    is SyncPhase.Retrying -> SyncOverview.Offline(pendingOperations, lastSyncedAt, current.retryAt, current.error)
    SyncPhase.Syncing -> if (storageFull) SyncOverview.WorkspaceFull(pendingOperations, lastSyncedAt) else SyncOverview.Syncing(pendingOperations)
    SyncPhase.Idle -> when {
        // As the shell's indicator: being full outranks syncing and refused changes (offline and blocked come first).
        storageFull -> SyncOverview.WorkspaceFull(pendingOperations, lastSyncedAt)
        rejectedOperations > 0 -> SyncOverview.NeedsAttention(pendingOperations, reason = null, unsavedChanges = rejectedOperations)
        lastSyncedAt == null -> SyncOverview.Syncing(pendingOperations)
        pendingOperations > 0 -> SyncOverview.Syncing(pendingOperations)
        else -> SyncOverview.UpToDate(lastSyncedAt)
    }
}

/** What one [SyncClient.syncOnce] did. */
sealed interface SyncCycleOutcome {
    /**
     * [pushed]: operations sent; [receivedRows] and [removals]: what the feed brought; [rejected]: operations the
     * server refused in this cycle (push responses and the feed's end); [replaced]: the feed was the whole state;
     * [retryAfter]: the server's push limit stopped the push part-way (429, A35): the rest waits this long, the
     * background loop then runs the next cycle by itself.
     */
    data class Synced(
        val pushed: Int,
        val receivedRows: Long,
        val removals: Long,
        val rejected: Int,
        val replaced: Boolean,
        val retryAfter: Duration? = null,
    ) : SyncCycleOutcome

    data class Blocked(val reason: BlockedReason) : SyncCycleOutcome
}

/** Exponential backoff with jitter for failed cycles and WebSocket reconnects. */
class RetryPolicy(
    private val initialDelay: Duration = 1.seconds,
    private val maximumDelay: Duration = 60.seconds,
    private val random: Random = Random.Default,
) {
    /** The wait after [failures] consecutive failures (1 = first failure): doubling, capped, times 0.5–1.0. */
    fun delayAfter(failures: Int): Duration {
        val doublings = (failures - 1).coerceIn(0, 30)
        val uncapped = initialDelay * (1L shl doublings).toDouble()
        val capped = if (uncapped > maximumDelay) maximumDelay else uncapped
        return capped * (0.5 + random.nextDouble() * 0.5)
    }
}

/**
 * The client side of sync (docs/operations.md §6.3, accounts.md A18): pushes the outbox in order, then fetches the
 * row feed after its cursor and integrates it with one [LocalOperationWriter.rebase]: unwind the pending operations,
 * apply the server's rows and removals, settle the outbox up to the feed's confirmed device sequence (rejected ones go
 * to `rejected_operations`, accepted ones to the device's own log), re-apply what is still pending, store the cursor.
 * The client never applies a confirmed operation and never sees another device's operations: only rows.
 *
 * **Offline-first:** nothing in the editing path waits for this. Edits commit locally and queue in the outbox, which
 * survives restarts, long offline periods and a server restore; a cursor weeks old still syncs incrementally (A18).
 *
 * Handles server rejections (they move to `rejected_operations`, the pending operations are unwound and re-applied
 * without them, and [onOperationsRejected] prunes undo groups), large feeds (staged while they stream), a whole-state
 * feed (`replace`: a new device, a restored server), and stops on a changed workspace, a newer server, an outdated
 * server or bad credentials.
 *
 * [start] runs it in the background: at start, on WebSocket nudges, after local commits (debounced) and with backoff
 * after failures. [syncOnce] runs one cycle directly (tests, "sync now").
 *
 * [onOperationsRejected] runs on the sync coroutine; the app hands it to the UI thread (for
 * [io.hiki.core.operations.UndoManager.onOperationRejected]) and shows "1 change couldn't be saved".
 */
class SyncClient(
    private val store: SqliteHikiStore,
    private val transport: SyncTransport,
    private val scope: CoroutineScope,
    private val onOperationsRejected: suspend (List<RejectedOperation>) -> Unit = {},
    private val clock: Clock = Clock.System,
    private val retryPolicy: RetryPolicy = RetryPolicy(),
) {
    private val storage = store.syncStorage
    private val cycleMutex = Mutex()
    private val wakeups = Channel<Unit>(Channel.CONFLATED)
    private val mutableStatus = MutableStateFlow(SyncStatus())
    private var backgroundJobs: List<Job> = emptyList()

    /** Set while sync is blocked; cleared by [resume] or [adoptServerWorkspace]. */
    private var blockedReason: BlockedReason? = null

    /**
     * After a 413 `quotaExceeded`: until then only what a full workspace takes is pushed (the feed goes on); cleared by
     * [resume].
     */
    private var pushPausedUntil: Instant? = null

    /** Even deletes were refused (the server's grace above the quota is used up): no push at all until [pushPausedUntil]. */
    private var deletesRefused = false

    /**
     * RTC R3: the highest device sequence the server answered (accepted, duplicate or rejected) in this process. Pushes
     * start after it: an answered operation is in the server's log, and the feed confirms it later. Reset to 0 whenever
     * that may not hold (out of order, blocked, adopted, the outbox reordered).
     */
    private var acknowledgedThrough = 0L

    /** RTC R3: local commits while the socket is live push at once (no debounce), one push at a time ([cycleMutex]). */
    private val livePushRequests = Channel<Unit>(Channel.CONFLATED)

    /** RTC R3: live operations applied here, for the feed join ([LiveJournal]). */
    private val liveJournal = LiveJournal()

    /**
     * The raw sync state (see [SyncStatus]): the details dialog's "last synced", pending and refused counts, whether the
     * live connection is up. [overview] is what the indicator shows.
     *
     * Example: `syncClient.status.collect { details.show(it.lastSyncedAt, it.pendingOperations, it.connected) }`.
     */
    val status: StateFlow<SyncStatus> = mutableStatus.asStateFlow()

    private val mutableReceivingFirstFeed = MutableStateFlow(false)

    /**
     * True while the workspace's first feed (no cursor yet) is being received and integrated: its pages are in the
     * staging tables ([SyncStorage.stagedPagesAfter]) before they are live (docs/web-load-perf.md P2).
     */
    val receivingFirstFeed: StateFlow<Boolean> = mutableReceivingFirstFeed.asStateFlow()

    /**
     * What the sync indicator shows (see [SyncOverview]): up to date, syncing, offline with N changes kept on this
     * device, or needs attention. Starts as [SyncOverview.Syncing] until the first cycle ends.
     */
    val overview: StateFlow<SyncOverview> get() = mutableOverview.asStateFlow()

    private val mutableOverview = MutableStateFlow(mutableStatus.value.overview())

    /** Every status change goes through here, so [overview] always follows [status]. */
    private fun updateStatus(transform: (SyncStatus) -> SyncStatus) {
        mutableStatus.update(transform)
        mutableOverview.value = mutableStatus.value.overview()
    }

    /** Starts background syncing in [scope]. */
    fun start() {
        check(backgroundJobs.isEmpty()) { "already started" }
        // Undispatched: the commit watcher subscribes before start() returns, so no commit made right after is missed.
        backgroundJobs = listOf(
            scope.launch(start = CoroutineStart.UNDISPATCHED) { watchLocalCommits() },
            scope.launch { runLoop() },
            scope.launch { watchNotifications() },
            scope.launch { runLivePusher() },
            scope.launch { watchLiveOperations() },
            // RTC R3: the live path ended (liveOff, a drop): whatever waits goes over HTTP now.
            scope.launch { transport.live.collect { live -> if (!live) requestSync() } },
        )
        requestSync()
    }

    /** Stops background syncing; a running cycle is cancelled (each step is a transaction, so nothing is half-done). */
    suspend fun stop() {
        backgroundJobs.forEach { it.cancel() }
        backgroundJobs.joinAll()
        backgroundJobs = emptyList()
    }

    /**
     * Asks the background loop for a cycle soon (coalesced): "Sync now". Never blocks and never fails; the outcome shows
     * in [status] and [overview]. Example: `syncNowButton.onClick { syncClient.requestSync() }`.
     */
    fun requestSync() {
        wakeups.trySend(Unit)
    }

    /** Counts [reportReachable] calls: a backoff wait ends early when it changes. */
    private val networkBack = MutableStateFlow(0L)

    /**
     * The platform knows the server can't be reached before a request fails (web: the browser's `offline` event, or a
     * failed liveness check): the device shows offline at once. A running cycle goes on and ends by itself; nothing
     * changes while sync is blocked. Example: `window.onoffline = { syncClient.reportUnreachable("No internet connection") }`.
     */
    fun reportUnreachable(reason: String) {
        val retrying = SyncPhase.Retrying(reason, clock.now())
        updateStatus { if (it.phase is SyncPhase.Blocked) it else it.copy(phase = retrying, unreachable = retrying, connected = false) }
    }

    /**
     * The network is back (web: the browser's `online` event, or a liveness check that got through): a sync starts now
     * instead of after the remaining backoff. Example: `window.ononline = { syncClient.reportReachable() }`.
     */
    fun reportReachable() {
        networkBack.update { it + 1 }
        requestSync()
    }

    /** Waits [wait], or less if [reportReachable] is called meanwhile. */
    private suspend fun backoff(wait: Duration) {
        val seen = networkBack.value
        withTimeoutOrNull(wait) { networkBack.first { it != seen } }
    }

    /**
     * Clears a [SyncPhase.Blocked] state (e.g. after updating the server or entering a new token) and retries: "Try
     * again" in the needs-attention details. Example: `if (overview is SyncOverview.NeedsAttention) syncClient.resume()`.
     */
    fun resume() {
        blockedReason = null
        pushPausedUntil = null
        deletesRefused = false
        updateStatus { it.copy(phase = SyncPhase.Idle) }
        requestSync()
    }

    /**
     * The user saw the refused operations [operationIds] and closed the list (**Done**): they are kept (Export my
     * changes) but stop needing attention for good ([SyncStorage.acknowledgeRejected]), and [status] follows at once:
     * with nothing else pending the overview returns to up to date. Also refreshes the count after a discard (empty
     * [operationIds]).
     *
     * Example: `dialog.onDone { scope.launch { syncClient.acknowledgeRejections(shown.map { it.operationId }) } }`.
     */
    suspend fun acknowledgeRejections(operationIds: Collection<OperationId>) {
        storage.acknowledgeRejected(operationIds)
        val needingAttention = storage.unacknowledgedRejectedCount()
        updateStatus { it.copy(rejectedOperations = needingAttention) }
    }

    /**
     * The user confirmed "Use the server's workspace?" (§7, [BlockedReason.WorkspaceChanged]): on the next cycle the
     * pending operations are pushed to the new server first (those that don't apply there are rejected and kept in
     * `rejected_operations`, recoverable), then its whole state replaces this device's confirmed rows.
     *
     * Example: `dialog.onConfirm { scope.launch { syncClient.adoptServerWorkspace() } }`.
     */
    suspend fun adoptServerWorkspace() {
        storage.forgetWorkspace()
        acknowledgedThrough = 0
        liveJournal.clear()
        resume()
    }

    /** One full cycle (§6.3): push, then the feed. Transport failures are thrown; blocking conditions are returned. */
    suspend fun syncOnce(): SyncCycleOutcome = cycleMutex.withLock {
        blockedReason?.let { return@withLock SyncCycleOutcome.Blocked(it) }
        updateStatus { it.copy(phase = SyncPhase.Syncing) }
        val outcome = try {
            runCycle()
        } catch (failure: SyncTransportException.Unauthorized) {
            SyncCycleOutcome.Blocked(BlockedReason.Unauthorized)
        } catch (failure: SyncTransportException.SessionEnded) {
            SyncCycleOutcome.Blocked(BlockedReason.SessionEnded(failure.reason, failure.endedAt, failure.endedByDevice))
        } catch (failure: SyncTransportException.WorkspaceNotFound) {
            SyncCycleOutcome.Blocked(BlockedReason.WorkspaceLost(failure.workspaceId))
        } catch (failure: SyncTransportException.SyncPathNotFound) {
            SyncCycleOutcome.Blocked(BlockedReason.NotOnServer)
        } catch (failure: SyncTransportException.ServerTooOld) {
            SyncCycleOutcome.Blocked(BlockedReason.ServerTooOld)
        } catch (failure: SyncTransportException.UpgradeRequired) {
            SyncCycleOutcome.Blocked(BlockedReason.UpdateRequired)
        } catch (failure: SyncTransportException.WorkspaceChanged) {
            SyncCycleOutcome.Blocked(BlockedReason.WorkspaceChanged(storage.syncState().workspaceId, failure.serverWorkspaceId))
        }
        val pending = storage.pendingCount()
        val rejected = storage.unacknowledgedRejectedCount()
        updateStatus { current ->
            when (outcome) {
                is SyncCycleOutcome.Blocked -> {
                    blockedReason = outcome.reason
                    acknowledgedThrough = 0
                    current.copy(phase = SyncPhase.Blocked(outcome.reason))
                }
                is SyncCycleOutcome.Synced -> current.copy(
                    phase = SyncPhase.Idle,
                    lastSyncedAt = clock.now(),
                    feedsApplied = current.feedsApplied + 1,
                    lastFeedRows = outcome.receivedRows + outcome.removals,
                )
            }.copy(pendingOperations = pending, rejectedOperations = rejected, unreachable = null)
        }
        outcome
    }

    private suspend fun runCycle(): SyncCycleOutcome {
        val state = storage.syncState()
        val push = pushOutbox(state.workspaceId)
        if (push.rejections.isNotEmpty()) integrateRejections(push.rejections)
        updateStatus { it.copy(warning = push.warning, storageFull = push.storageFull) }
        // RTC R3: live operations that arrive after this point may be newer than the feed's rows (the join below).
        val feedRequestedAt = liveJournal.lastArrival()
        val firstFeed = state.cursor.isNullOrEmpty()
        if (firstFeed) mutableReceivingFirstFeed.value = true
        val feed: ReceivedFeed
        val rejectedByFeed: List<OperationId>
        try {
            feed = try {
                receiveFeed(state)
            } catch (tooNew: FeedTooNew) {
                return SyncCycleOutcome.Blocked(BlockedReason.UpdateRequired)
            }
            rejectedByFeed = integrateFeed(feed, feedRequestedAt)
        } finally {
            if (firstFeed) mutableReceivingFirstFeed.value = false
        }
        liveJournal.forgetThrough(feedRequestedAt)
        if (rejectedByFeed.isNotEmpty()) {
            val ids = rejectedByFeed.toHashSet()
            onOperationsRejected(storage.rejectedOperations().filter { it.operation.operationId in ids })
        }
        if (push.storageFull && !deletesRefused) moveDeletesAhead()
        return SyncCycleOutcome.Synced(
            pushed = push.pushed,
            receivedRows = feed.end.rowCount,
            removals = feed.end.removalCount,
            rejected = push.rejections.size + rejectedByFeed.size,
            replaced = feed.access.replace,
            retryAfter = push.retryAfter,
        )
    }

    private class PushSummary(
        val pushed: Int,
        val rejections: List<Pair<OperationId, PushResult.Rejected>>,
        val warning: String?,
        /** The server's push limit stopped the push here (429): the rest waits this long. */
        val retryAfter: Duration? = null,
        /** The workspace is over its quota (413): nothing more is pushed for [QUOTA_PAUSE]. */
        val storageFull: Boolean = false,
    )

    /**
     * Step 1: the whole outbox in order, in batches below the server's limits. A35's limits stop it part-way without
     * failing the cycle: the feed still runs (it confirms what was accepted, so nothing is sent twice), then a 429 waits
     * for its `Retry-After`.
     *
     * A 413 `quotaExceeded` (deploy.md D2) means the workspace is full: for [QUOTA_PAUSE] only the outbox's leading
     * deletes are pushed (a full workspace takes them; the server refuses a mixed push as a whole, so they go alone),
     * right away and in every cycle until then; after the feed, [moveDeletesAhead] brings deletes stuck behind refused
     * operations to the front. If even deletes are refused, nothing is pushed until the pause ends.
     */
    private suspend fun pushOutbox(workspaceId: String?): PushSummary {
        val rejections = ArrayList<Pair<OperationId, PushResult.Rejected>>()
        var pushed = 0
        // RTC R3: what the server already answered isn't sent again (live typing would resend it on every cycle).
        var afterDeviceSequence = acknowledgedThrough
        var full = false
        pushPausedUntil?.let { until ->
            if (clock.now() < until) {
                if (deletesRefused) return PushSummary(pushed, rejections, warning = null, storageFull = true)
                full = true
            } else {
                pushPausedUntil = null
                deletesRefused = false
            }
        }
        while (true) {
            val entries = storage.outboxAfter(afterDeviceSequence, SyncApi.MAX_OPERATIONS_PER_PUSH)
            if (entries.isEmpty()) break
            val sendable = if (full) entries.takeWhile(::mayPushWhenFull) else entries
            if (sendable.isEmpty()) break
            val batch = takeWithinBodyLimit(sendable)
            val results = try {
                transport.push(batch.map { it.operationJson }, workspaceId)
            } catch (limited: SyncTransportException.RateLimited) {
                return PushSummary(pushed, rejections, warning = null, retryAfter = limited.retryAfter, storageFull = full)
            } catch (refused: SyncTransportException.QuotaExceeded) {
                pushPausedUntil = clock.now() + QUOTA_PAUSE
                if (full) {
                    // Only deletes were sent: the server's grace above the quota is used up too.
                    deletesRefused = true
                    return PushSummary(pushed, rejections, warning = null, storageFull = true)
                }
                // The same place again, now with only what a full workspace takes.
                full = true
                continue
            }
            for ((entry, result) in batch.zip(results)) {
                when (result) {
                    // Their effect arrives as rows; they leave the outbox when the feed confirms their device sequence.
                    PushResult.Accepted, PushResult.Duplicate -> acknowledge(entry.deviceSequence)
                    is PushResult.Rejected -> {
                        rejections += entry.operationId to result
                        acknowledge(entry.deviceSequence)
                    }
                    // Nothing after it was applied; the next cycle resends from the start of the outbox (§6.1).
                    is PushResult.OutOfOrder -> {
                        acknowledgedThrough = 0
                        return PushSummary(pushed, rejections, "Out-of-order push at device sequence ${entry.deviceSequence}, " +
                            "server expected ${result.expectedDeviceSequence}")
                    }
                }
                pushed++
            }
            afterDeviceSequence = batch.last().deviceSequence
        }
        return PushSummary(pushed, rejections, warning = null, storageFull = full)
    }

    private fun acknowledge(deviceSequence: Long) {
        if (deviceSequence > acknowledgedThrough) acknowledgedThrough = deviceSequence
    }

    /**
     * RTC R3 (docs/rtc.md §4.2): pushes the outbox over the live socket right after local commits, one push at a time
     * with the HTTP cycle ([cycleMutex]: never both in flight, which could reorder them). Anything the socket can't take
     * (not live, too large, refused, no answer) goes to the normal cycle over HTTP. The outbox stays the durable record;
     * the feed confirms what was pushed (the server's lazy nudge).
     */
    private suspend fun runLivePusher() {
        for (request in livePushRequests) {
            val needsCycle = try {
                cycleMutex.withLock { pushLive() }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Exception) {
                true
            }
            if (needsCycle) requestSync()
        }
    }

    /** One live push of everything not yet answered; true when the HTTP cycle must take over. */
    private suspend fun pushLive(): Boolean {
        if (blockedReason != null) return false
        if (pushPausedUntil != null || !transport.live.value) return true
        val workspaceId = storage.syncState().workspaceId ?: return true
        while (true) {
            val entries = storage.outboxAfter(acknowledgedThrough, SyncApi.MAX_OPERATIONS_PER_PUSH)
            if (entries.isEmpty()) return false
            val batch = takeWithinLiveFrame(entries) ?: return true
            val outcome = transport.pushLive(batch.map { it.operationJson }, workspaceId) ?: return true
            val results = (outcome as? LivePushOutcome.Results)?.results ?: return true
            val rejections = ArrayList<Pair<OperationId, PushResult.Rejected>>()
            for ((entry, result) in batch.zip(results)) {
                when (result) {
                    PushResult.Accepted, PushResult.Duplicate -> acknowledge(entry.deviceSequence)
                    is PushResult.Rejected -> {
                        rejections += entry.operationId to result
                        acknowledge(entry.deviceSequence)
                    }
                    is PushResult.OutOfOrder -> {
                        acknowledgedThrough = 0
                        if (rejections.isNotEmpty()) integrateRejections(rejections)
                        return true
                    }
                }
            }
            if (rejections.isNotEmpty()) integrateRejections(rejections)
        }
    }

    /** The leading entries that fit one socket frame; null when even the first doesn't (it goes over HTTP). */
    private fun takeWithinLiveFrame(entries: List<OutboxEntry>): List<OutboxEntry>? {
        var bytes = LIVE_FRAME_ENVELOPE_BYTES
        val batch = ArrayList<OutboxEntry>(entries.size)
        for (entry in entries) {
            val size = entry.operationJson.encodeToByteArray().size + 1
            if (bytes + size > io.hiki.core.sync.LiveProtocol.MAX_OP_FRAME_BYTES) break
            batch += entry
            bytes += size
        }
        return batch.ifEmpty { null }
    }

    /**
     * RTC R3: other devices' operations on pages open here, applied to the confirmed state at once inside a rebase
     * (pending operations unwound, the operation applied, pending ones re-applied: their before-images now hold it).
     * Best effort: one that doesn't apply here is dropped; the feed brings its rows. The editor hears of it through the
     * store's rebase event, like a feed.
     */
    private suspend fun watchLiveOperations() {
        transport.liveOperations().collect { live ->
            try {
                integrateLive(live)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Exception) {
                // Never expected: the feed brings the operation's rows.
            }
        }
    }

    private suspend fun integrateLive(live: io.hiki.core.sync.SocketLive) {
        val operation = live.operation
        // My own operations (another tab of this device) are in my outbox already.
        if (operation.deviceId == store.writer.deviceId) return
        val stored = storage.syncState().workspaceId
        if (stored == null || stored != live.workspaceId || blockedReason != null) return
        val arrival = liveJournal.nextArrival()
        val at = clock.now()
        // Block text and titles (docs/rtc-r5.md §6).
        val deltas = operation.changes.filter(io.hiki.core.operations.TextChanges::isTextDelta)
        val applied = store.writer.rebase {
            with(LiveIntegration) { applyLive(operation, emptyList(), at) }?.also { versions ->
                liveJournal.record(LiveJournalEntry(arrival, deltas, versions))
            }
        }.integrationResult
        if (applied != null || deltas.isEmpty()) return
        // Typing right after my own characters names them; the server has them (acknowledged), the confirmed state not
        // yet: integrate my acknowledged deltas of those blocks first, in the same rebase.
        val targets = deltas.mapNotNullTo(HashSet(), io.hiki.core.operations.TextChanges::targetOf)
        val acknowledged = acknowledgedThrough
        val ownDeltas = storage.outboxAfter(0, Int.MAX_VALUE)
            .filter { it.deviceSequence <= acknowledged }
            .flatMap { entry ->
                runCatching { HikiJson.client.decodeFromString(Operation.serializer(), entry.operationJson) }.getOrNull()
                    ?.changes.orEmpty().filter { change -> io.hiki.core.operations.TextChanges.targetOf(change) in targets }
            }
        if (ownDeltas.isEmpty()) return
        try {
            store.writer.rebase {
                with(LiveIntegration) { applyLive(operation, ownDeltas, at) }?.also { versions ->
                    liveJournal.record(LiveJournalEntry(arrival, ownDeltas + deltas, versions))
                }
            }
        } catch (notApplicable: LiveNotApplicable) {
            // Rolled back; the feed brings it.
        }
    }

    /** True if a full workspace takes [entry] (only deletes, [FullWorkspaceRules]); unreadable JSON: false. */
    private fun mayPushWhenFull(entry: OutboxEntry): Boolean =
        runCatching { FullWorkspaceRules.mayPushWhenFull(HikiJson.client.decodeFromString(Operation.serializer(), entry.operationJson)) }
            .getOrDefault(false)

    /**
     * deploy.md D2: after a feed settled the outbox (so nothing in it was accepted), moves deletes stuck behind
     * operations the full workspace refuses to the front where that is safe ([RebaseScope.moveDeletesAheadForFullWorkspace]),
     * and asks for another cycle to push them.
     */
    private suspend fun moveDeletesAhead() {
        if (!storage.mayMoveDeletesAhead()) return
        val moved = store.writer.rebase { moveDeletesAheadForFullWorkspace() }.integrationResult
        if (moved > 0) {
            // The outbox was renumbered: start the next push from its beginning.
            acknowledgedThrough = 0
            requestSync()
        }
    }

    /** As many entries as fit in one request body (at least one: a single oversized one is the server's to refuse). */
    private fun takeWithinBodyLimit(entries: List<OutboxEntry>): List<OutboxEntry> {
        var bytes = PUSH_ENVELOPE_BYTES
        val batch = ArrayList<OutboxEntry>(entries.size)
        for (entry in entries) {
            val size = entry.operationJson.encodeToByteArray().size + 1
            if (batch.isNotEmpty() && bytes + size > SyncApi.MAX_BODY_BYTES) break
            batch += entry
            bytes += size
        }
        return batch
    }

    /** §6.4 "when the server rejects": out of the outbox into `rejected_operations`, unwind and re-apply without them. */
    private suspend fun integrateRejections(rejections: List<Pair<OperationId, PushResult.Rejected>>) {
        val rejectedAt = clock.now()
        store.writer.rebase {
            for ((operationId, rejection) in rejections) rejectPending(operationId, rejection.reason, rejection.detail, rejectedAt)
        }
        val rejectedIds = rejections.mapTo(HashSet()) { it.first }
        onOperationsRejected(storage.rejectedOperations().filter { it.operation.operationId in rejectedIds })
    }

    /** The feed comes from a server with a newer [CoreProtocol.OPS_VERSION]: update Hiki to store its rows faithfully. */
    private class FeedTooNew(serverOpsVersion: Int) : Exception("feed of operations version $serverOpsVersion")

    /** A received feed, complete: its rows are in [rows] or (large ones) in the staging tables. */
    private class ReceivedFeed(
        val access: FeedAccess,
        val end: FeedEnd,
        val rows: List<Row>,
        val staged: Boolean,
        val removedScopes: List<FeedScope>,
        val removedRows: List<RowKey>,
        val levels: List<FeedLevel>,
        /** The removed page scopes that moved where the user can view them, with the target workspace (§2.5). */
        val movedOut: Map<FeedScope, String> = emptyMap(),
    )

    /**
     * Streams the feed (A18). Rows stay in memory up to [FEED_MEMORY_ROWS]; beyond that, and always for a feed that
     * replaces the whole state, they go to the staging tables in transactions of [FEED_STAGE_BATCH] rows (the UI keeps
     * working). A stream without its end line, or with other counts than it states, is discarded.
     */
    private suspend fun receiveFeed(state: StoredSyncState): ReceivedFeed {
        var access: FeedAccess? = null
        var end: FeedEnd? = null
        val rows = ArrayList<Row>()
        val removedScopes = ArrayList<FeedScope>()
        val removedRows = ArrayList<RowKey>()
        val levels = ArrayList<FeedLevel>()
        val movedOut = LinkedHashMap<FeedScope, String>()
        var staging = false
        var stagedCount = 0L
        var received = 0L
        // Lines of row kinds this build doesn't know, skipped (they still count towards the end line's totals).
        var skippedRows = 0L
        var skippedRemovals = 0L
        suspend fun stage() {
            if (rows.isEmpty()) return
            storage.stageFeedRows(rows.toList())
            stagedCount += rows.size
            rows.clear()
        }
        suspend fun consume(line: FeedLine) {
            if (end != null) throw SyncTransportException.Protocol("feed lines after the end line")
            val header = line.access
            if (access == null) {
                if (header == null) throw SyncTransportException.Protocol("feed without its access line")
                // A newer server's rows may hold fields this build can't store; applying them would lose those.
                if (header.requiredOpsVersion > CoreProtocol.OPS_VERSION) throw FeedTooNew(header.requiredOpsVersion)
                if (state.workspaceId != null && state.workspaceId != header.workspaceId) {
                    throw SyncTransportException.WorkspaceChanged(header.workspaceId)
                }
                access = header
                // Already staging (the worker emptied the tables and staged its rows): nothing to empty.
                if (header.replace && !staging) {
                    staging = true
                    storage.clearStagedFeed()
                }
                return
            }
            val row = line.row
            when {
                row != null -> {
                    rows += row
                    received++
                    if (!staging && rows.size >= FEED_MEMORY_ROWS) {
                        staging = true
                        storage.clearStagedFeed()
                    }
                    if (staging && rows.size >= FEED_STAGE_BATCH) stage()
                }
                line.remove != null -> {
                    val removal = line.remove!!
                    removedScopes += removal.scope
                    // Only a page can move to another workspace; the field is absent for everyone who can't see it there.
                    val target = removal.targetWorkspaceId
                    if (target != null && removal.scope.kind == FeedScopeKind.Page) movedOut[removal.scope] = target
                }
                line.level != null -> levels += line.level!!
                line.removeRow != null -> {
                    val removal = line.removeRow!!
                    val kind = runCatching { EntityKind.fromStorageName(removal.entityKind) }.getOrNull()
                    // A row kind of a newer Hiki (the server leaves out the kinds it knows this version lacks, so this is
                    // a safety net): skipped, never a reason to stop syncing for good.
                    if (kind == null) skippedRemovals++ else removedRows += RowKey(kind, removal.entityId)
                }
                line.end != null -> end = line.end
                // A row line of a kind this build doesn't know (see removeRow above): skipped, counted as a row.
                else -> skippedRows++
            }
        }
        // A first feed (no cursor) on the web: the database's worker fetches it and stages its pages and blocks itself;
        // the main thread gets only the other lines (docs/web-load-perf.md P1). Anything but a 200 from the server: the
        // usual request below, with its error handling.
        val stager = store.feedStager
        val workerRequest = if (stager != null && state.cursor.isNullOrEmpty()) {
            transport.feedRequest(state.cursor, store.writer.deviceId, state.workspaceId)
        } else {
            null
        }
        val stagedByWorker = workerRequest?.let { stager?.stageFeed(it) }
        if (stagedByWorker != null) {
            // The worker emptied the staging tables first and staged its rows: they count as received and staged.
            staging = true
            stagedCount += stagedByWorker.stagedRows
            received += stagedByWorker.stagedRows
            for (text in stagedByWorker.lines) {
                val decoded = try {
                    HikiJson.client.decodeFromString(FeedLine.serializer(), text)
                } catch (failure: kotlinx.serialization.SerializationException) {
                    throw SyncTransportException.Protocol("Undecodable feed line", failure)
                } catch (failure: IllegalArgumentException) {
                    throw SyncTransportException.Protocol("Undecodable feed line", failure)
                }
                consume(decoded)
            }
        } else {
            transport.feed(state.cursor, store.writer.deviceId, state.workspaceId) { line -> consume(line) }
        }
        val header = access ?: throw SyncTransportException.Protocol("empty feed")
        val last = end ?: throw SyncTransportException.Protocol("the feed was cut off")
        if (received + skippedRows != last.rowCount || (removedScopes.size + removedRows.size).toLong() + skippedRemovals != last.removalCount || levels.size.toLong() != last.levelCount) {
            throw SyncTransportException.Protocol("the feed's counts don't match its end line")
        }
        if (staging) {
            stage()
            if (storage.stagedRowCount() != stagedCount) throw SyncTransportException.Protocol("staged feed rows went missing")
        }
        return ReceivedFeed(header, last, rows, staging, removedScopes, removedRows, levels, movedOut)
    }

    /**
     * A18 "Client integration" in one transaction: unwind, apply the rows and removals, settle the outbox, re-apply the
     * pending operations, store the cursor. Returns the operations the feed reported rejected (now kept).
     */
    private suspend fun integrateFeed(feed: ReceivedFeed, feedRequestedAt: Long): List<OperationId> {
        val settledAt = clock.now()
        return store.writer.rebase {
            if (!feed.access.replace) {
                for (scope in feed.removedScopes) {
                    removeScope(scope)
                    feed.movedOut[scope]?.let { target -> recordMovedOut(scope, target) }
                }
                for (key in feed.removedRows) removeRow(key)
            }
            if (feed.staged) applyStagedFeed(replace = feed.access.replace) else applyFeedRows(feed.rows)
            // RTC R3 (rtc.md §3): text that arrived live after the feed was requested joins its rows instead of being
            // lost. Read here, on the writer: every live operation applied before this rebase has its entry.
            with(LiveIntegration) { rejoin(liveJournal.after(feedRequestedAt)) }
            storeAccess(feed.access, feed.levels, replace = feed.access.replace, at = settledAt)
            val rejected = confirmThrough(feed.end.confirmedDeviceSequence, feed.end.rejected, settledAt)
            storeFeedPosition(feed.end.cursor, feed.access.workspaceId)
            rejected
        }.integrationResult
    }

    private suspend fun runLoop() {
        var failures = 0
        for (wakeup in wakeups) {
            try {
                val outcome = syncOnce()
                failures = 0
                // A35: the push stopped at the server's limit; the rest goes after its Retry-After.
                val retryAfter = (outcome as? SyncCycleOutcome.Synced)?.retryAfter
                if (retryAfter != null) {
                    delay(retryAfter)
                    requestSync()
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (limited: SyncTransportException.RateLimited) {
                // Not a failure (no backoff, not offline): wait as long as the server asked, then go on.
                delay(limited.retryAfter)
                requestSync()
            } catch (failure: Exception) {
                failures++
                val wait = retryPolicy.delayAfter(failures)
                val retrying = SyncPhase.Retrying(failure.message ?: failure::class.simpleName.orEmpty(), clock.now() + wait)
                updateStatus { it.copy(phase = retrying, unreachable = retrying) }
                backoff(wait)
                requestSync()
            }
        }
    }

    /** A new outbox entry triggers a cycle 200 ms after the last of a burst of commits (§6.3). */
    private suspend fun watchLocalCommits(): Unit = coroutineScope {
        var pendingTrigger: Job? = null
        // A plain collect subscribes right away (collectLatest would subscribe from another coroutine, later).
        store.writer.events.collect { event ->
            if (event is StoreEvent.OperationCommitted) {
                pendingTrigger?.cancel()
                // RTC R3: live, the commit goes out over the socket now; the feed follows the server's lazy nudge.
                val live = transport.live.value
                if (live) livePushRequests.trySend(Unit)
                pendingTrigger = launch {
                    val pending = storage.pendingCount()
                    updateStatus { it.copy(pendingOperations = pending) }
                    if (live) return@launch
                    delay(LOCAL_COMMIT_DEBOUNCE)
                    requestSync()
                }
            }
        }
    }

    /** Keeps the WebSocket open; every nudge, and every reconnect, triggers a cycle. */
    private suspend fun watchNotifications() {
        var failures = 0
        while (scope.isActive) {
            try {
                transport.notifications().collect {
                    failures = 0
                    if (!mutableStatus.value.connected) updateStatus { status -> status.copy(connected = true) }
                    requestSync()
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Exception) {
                // Reconnect below.
            }
            updateStatus { it.copy(connected = false) }
            failures++
            backoff(retryPolicy.delayAfter(failures))
            requestSync()
        }
    }

    private companion object {
        /** Feeds up to this many rows are applied from memory; larger ones are staged (A18). */
        const val FEED_MEMORY_ROWS = 2_000
        const val FEED_STAGE_BATCH = 1_000

        /** `{"operations":[` and `]}` plus slack. */
        const val PUSH_ENVELOPE_BYTES = 64L

        /** `{"op":{"workspaceId":"<uuid>","operations":[` and `]}}` plus slack (RTC R3). */
        const val LIVE_FRAME_ENVELOPE_BYTES = 128
        val LOCAL_COMMIT_DEBOUNCE: Duration = 200.milliseconds

        /** After 413 `quotaExceeded`, pushes wait this long (the feed goes on; [resume] tries at once). */
        val QUOTA_PAUSE: Duration = 5.minutes
    }
}
