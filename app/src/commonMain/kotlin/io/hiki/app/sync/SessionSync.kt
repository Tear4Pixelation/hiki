package io.hiki.app.sync

import io.hiki.app.data.StorePageTreeStore
import io.hiki.core.model.DeviceId
import io.hiki.core.model.OperationId
import io.hiki.core.model.descriptionPageIdOf
import io.hiki.core.operations.Change
import io.hiki.core.operations.HikiJson
import io.hiki.core.operations.Operation
import io.hiki.core.sync.PushResult
import io.hiki.storage.BlockedReason
import io.hiki.storage.HttpSyncTransport
import io.hiki.storage.RejectedOperation
import io.hiki.storage.SqliteHikiStore
import io.hiki.storage.SyncClient
import io.hiki.storage.SyncCredentials
import io.hiki.storage.SyncPhase
import io.hiki.storage.SyncStatus
import io.hiki.storage.SyncOverview
import io.hiki.storage.SyncTransport
import io.hiki.storage.SyncSocketHub
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.time.Duration
import kotlin.time.Clock
import kotlin.time.ExperimentalTime
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Where this device syncs to: the server's origin and how to authenticate. [signInUrl] (web) is where the user signs
 * in again when the browser session has ended.
 *
 * M8.4b: [workspaceId] syncs that workspace through `/api/v1/w/{id}/…` (hosted servers; null keeps a local-mode
 * server's single-workspace paths); [socketHub] is the server's one shared socket (null: a socket of this session's
 * own); [observer] hears about the session's sync (the accounts backend: signed out, workspace lost, resume after
 * signing in again).
 */
data class SyncTarget(
    val baseUrl: String,
    val credentials: SyncCredentials,
    val signInUrl: String? = null,
    val workspaceId: String? = null,
    val socketHub: SyncSocketHub? = null,
    val observer: SyncObserver? = null,
    /** The signed-in user this database syncs for: recorded in it after its first successful sync (`claimOwner`). */
    val ownerUserId: String? = null,
    /**
     * The server's `/health` features when they are known without asking (the desktop's embedded server is this build:
     * `io.hiki.core.sync.ServerFeatures.ALL`); null: the session asks `/health` (docs/embeds.md §7).
     */
    val knownFeatures: Set<String>? = null,
)

/** The unsynced work of a workspace's database, for "Export my changes" before it is deleted (A21). */
interface LocalChanges {
    /** Operations in the outbox plus refused ones still kept. */
    suspend fun unsyncedCount(): Int

    /** Markdown of the user's own typed text and titles in them (`recoverableChangesMarkdown`). */
    suspend fun markdown(): String
}

/** What a session's sync tells the accounts layer (the real `AccountBackend`). */
interface SyncObserver {
    /** Sync started; [resume] retries a blocked sync (called after signing in again). */
    fun onStarted(resume: () -> Unit) {}

    /** Sync stopped for [reason] (session ended, workspace lost, …); [changes] reads what is unsynced. */
    fun onBlocked(reason: BlockedReason, changes: LocalChanges) {}

    /** Sync stopped for good (the session closed). */
    fun onStopped() {}

    /** The indicator's state changed (the sidebar footer's status). */
    fun onOverview(overview: SyncOverview) {}
}

/** The sync indicator's state (docs/ui-sync.md). */
enum class SyncIndicator {
    /** No sync server configured: data stays on this device. */
    LocalOnly,

    /** Everything on this device is on the server. */
    Synced,

    /** Changes are on their way, or the first sync is running. */
    Syncing,

    /** The server can't be reached; sync retries by itself. */
    Offline,

    /** Sync stopped and needs the user (see [SyncDetails.problem]). */
    Problem,

    /**
     * The workspace is over its storage limit (`SyncStatus.storageFull`, ui-storage.md): changes wait on this device,
     * deletes and the server's changes still sync. `cloud_off` in `error`; the content pane shows the full banner.
     */
    StorageFull,
}

/** What the sync details dialog shows. */
data class SyncDetails(
    val indicator: SyncIndicator,
    val serverUrl: String? = null,
    val lastSyncedAt: Instant? = null,
    /** Local changes the server has not confirmed yet. */
    val pendingChanges: Int = 0,
    /** Changes the server refused, kept on this device. */
    val unsavedChanges: Int = 0,
    /** Why sync is offline or stopped, for the user; null when fine. */
    val problem: String? = null,
    /** The user can fix [problem] by signing in again (web: the browser session ended). */
    val canSignIn: Boolean = false,
    /** Sync stopped over versions (docs/update-flow.md §4.4): the details offer Update, and the too-old dialog opens. */
    val updateNeed: io.hiki.app.update.UpdateNeed? = null,
)

/** The server holds another workspace than this device (a reset or a different server): ask before adopting it. */
data class WorkspaceChange(val serverUrl: String)

/** Changes the server just refused, for the "couldn't be saved" snackbar. */
data class RejectionNotice(val operations: List<UnsavedOperation>) {
    val changeCount: Int get() = operations.sumOf { it.changes.size }
}

/**
 * The access-change dialogs (docs/accounts.md A21, §12 "Access-change dialogs", M8.3): what this device just lost
 * access to, or where it became view-only, since the shell last showed it. Everything here is about pages the device
 * held, so it reveals nothing new.
 *
 * - [lostPages]: pages removed from the device (no longer shared, link revoked, moved somewhere hidden). An open editor
 *   on one closes with "You no longer have access to this page"; their content is already gone from the device.
 * - [nowViewOnly]: pages the device still holds that it could edit before and can only view now ("This page became
 *   view-only"). Unsaved changes on them come back as refused changes ([SessionSync.rejectionNotice]), kept for
 *   **Export my changes**.
 * - [movedPages]: those of [lostPages] that moved to another workspace where the user can view them now, with that
 *   workspace's id (move-across-workspaces.md §2.5, §2.8): the editor says "This page was moved to …" with **Open**
 *   instead. Only the server's optional `targetWorkspaceId` fills it, so every other loss reads as before.
 */
data class AccessNotice(
    val lostPages: Set<io.hiki.core.model.PageId>,
    val nowViewOnly: Set<io.hiki.core.model.PageId>,
    val movedPages: Map<io.hiki.core.model.PageId, String> = emptyMap(),
)

/**
 * Pages that moved out of a workspace recently (source workspace id → page id → target workspace id), kept in memory
 * for [KEEP_MILLIS] so a page opened shortly after the move (recents, a link, a sidebar not yet refreshed, or after
 * switching workspaces and back) still gets the "Moved to …" notice. Not persisted: after a restart the page reads as
 * missing, as before. Only pages the server said the user can view in the target are recorded.
 */
object MovedOutPages {
    private const val KEEP_MILLIS = 24L * 60 * 60 * 1000
    private const val MAX_RECORDS = 500

    private data class Record(val targetWorkspaceId: String, val atMillis: Long)

    private val records = LinkedHashMap<Pair<String, String>, Record>()

    fun record(sourceWorkspaceId: String, moved: Map<io.hiki.core.model.PageId, String>, nowMillis: Long = kotlin.time.Clock.System.now().toEpochMilliseconds()) {
        for ((pageId, target) in moved) {
            val key = sourceWorkspaceId to pageId.value
            records.remove(key)
            records[key] = Record(target, nowMillis)
        }
        while (records.size > MAX_RECORDS) records.remove(records.keys.first())
    }

    fun of(sourceWorkspaceId: String, nowMillis: Long = kotlin.time.Clock.System.now().toEpochMilliseconds()): Map<io.hiki.core.model.PageId, String> {
        records.entries.removeAll { nowMillis - it.value.atMillis > KEEP_MILLIS }
        return records.entries
            .filter { it.key.first == sourceWorkspaceId }
            .associate { io.hiki.core.model.PageId(it.key.second) to it.value.targetWorkspaceId }
    }

    /** Tests only: forgets everything. */
    fun clear() {
        records.clear()
    }
}

/**
 * The session's sync (docs/operations.md §6.3): a [SyncClient] against [SyncTarget] in the background, its status
 * mapped for the UI, rejected operations forwarded to the undo history on the UI thread, and the workspace-change
 * confirmation. Without a target ([localOnly]) it only reports [SyncIndicator.LocalOnly].
 */
class SessionSync private constructor(
    private val store: SqliteHikiStore?,
    private val target: SyncTarget?,
    private val transport: SyncTransport?,
    private val pageTree: StorePageTreeStore?,
    uiScope: CoroutineScope,
) {
    private val uiDispatcher: ContinuationInterceptor? = uiScope.coroutineContext[ContinuationInterceptor]

    /** UI-side coroutines (status mapping); a child of the session. */
    private val uiJobs = CoroutineScope(uiScope.coroutineContext + SupervisorJob(uiScope.coroutineContext[Job]))

    /** The sync client's own coroutines, off the UI thread (pulls decode JSON; a snapshot can be large). */
    private val backgroundScope = CoroutineScope(SupervisorJob(uiScope.coroutineContext[Job]) + Dispatchers.Default)

    private val client: SyncClient? = if (store != null && transport != null) {
        SyncClient(store, transport, backgroundScope, onOperationsRejected = ::forwardRejections)
    } else {
        null
    }

    /**
     * Images in pages (docs/images-api.md §3) and files of any type (docs/files.md §8): this workspace's files over the
     * device's cache, uploaded and downloaded through the same server and credentials as the sync; null for a local-only session. Uploads run after every
     * sync cycle ([start]) and on [io.hiki.storage.files.PageFiles.retryUploads].
     */
    val files: io.hiki.storage.files.ClientFiles? = store?.let { sqlite ->
        val fileTransport = target?.let { syncTarget ->
            io.hiki.storage.files.HttpFileTransport(syncTarget.baseUrl, syncTarget.credentials, workspaceIdOf = { syncWorkspaceId() })
        }
        io.hiki.storage.files.ClientFiles(sqlite.files, fileTransport, backgroundScope)
    }

    /** Files of this workspace were renamed or deleted elsewhere (docs/files.md §6): called on the UI thread. */
    var onFilesChanged: () -> Unit = {}

    /**
     * Web links' favicons (docs/links.md §3.5): through this account's server when the workspace syncs with one, else
     * the globe ("On this computer").
     */
    val favicons: io.hiki.app.links.FaviconSource = target?.let { syncTarget ->
        val fetch = io.hiki.storage.HttpBytesFetch(syncTarget.baseUrl, syncTarget.credentials)
        io.hiki.app.links.ServerFaviconSource(
            get = { path -> fetch.get(path).let { answer -> io.hiki.app.links.FaviconHttpAnswer(answer.status, answer.bytes) } },
            nowMillis = { kotlin.time.Clock.System.now().toEpochMilliseconds() },
        )
    } ?: io.hiki.app.links.LocalFaviconSource

    init {
        // TEMPORARY: the debug "simulate remote edit" goes through the server as another device when there is one.
        if (client != null) pageTree?.otherDeviceSubmitter = ::submitAsOtherDevice
    }

    private val mutableDetails = MutableStateFlow(
        if (target == null) SyncDetails(SyncIndicator.LocalOnly) else SyncDetails(SyncIndicator.Syncing, serverUrl = target.baseUrl),
    )
    private val mutableWorkspaceChange = MutableStateFlow<WorkspaceChange?>(null)
    private val mutableRejectionNotice = MutableStateFlow<RejectionNotice?>(null)
    private val mutableSubpropertyConflicts = MutableStateFlow<List<SubpropertyConflict>>(emptyList())

    /**
     * Recognises the rejections that get their own dialog (a subproperty added under a property another device changed
     * away from Group) and answers them; null when local only (nothing is ever rejected). "Make … a Group again" is one
     * step of the workspace's undo history.
     */
    val conflictBackend: SubpropertyConflictBackend? = if (store != null && pageTree != null && client != null) {
        StoreSubpropertyConflicts(
            store = store,
            titleOf = { pageId -> pageTree.titleOf(pageId) },
            submit = { changes -> pageTree.submitWorkspaceChanges(changes) },
            onDiscarded = { client.requestSync() },
        )
    } else {
        null
    }

    /** Set once the user chose "Not now" for this workspace change, so the dialog does not reopen by itself. */
    private var dismissedWorkspaceId: String? = null

    val isLocalOnly: Boolean get() = client == null

    /** The server this session syncs with (its origin), or null when local only. */
    val serverUrl: String? get() = target?.baseUrl

    /**
     * The platform knows the server can't be reached (web: the browser's `offline` event, or a failed liveness check,
     * WebNetworkWatch): shows offline at once and closes the shared socket, which can look open for minutes on a dead
     * line. [reason] is the details dialog's "Can't reach the server: …".
     */
    fun networkLost(reason: String) {
        client?.reportUnreachable(reason)
        target?.socketHub?.dropConnection()
    }

    /** The network is back: reconnects and syncs now instead of after the remaining backoff. */
    fun networkBack() {
        target?.socketHub?.reconnectNow()
        client?.reportReachable()
    }

    /** True while the device counts as offline (the server didn't answer the last attempt). */
    val isUnreachable: Boolean get() = client?.status?.value?.unreachable != null

    /** The raw status of the sync client (tests, diagnostics); stays at the default when local only. */
    val status: StateFlow<SyncStatus> = client?.status ?: MutableStateFlow(SyncStatus())

    /**
     * The storage-level sync state for the UI (accounts.md "UI-facing API: Sync"): up to date, syncing, offline with N
     * changes kept on this device, or needs attention ([SyncOverview]); null when local only (no server, nothing to
     * show but "on this device"). [details] is the indicator's mapping of it with texts.
     *
     * Example: `session.sync.overview?.collect { banner.offline = it is SyncOverview.Offline }`.
     */
    val overview: StateFlow<SyncOverview>? = client?.overview

    /** What the indicator and its details dialog show (switches to [SyncIndicator.Syncing] only after a short delay). */
    val details: StateFlow<SyncDetails> = mutableDetails.asStateFlow()

    /** Non-null while the "Use the server's workspace?" confirmation should be shown. */
    val workspaceChange: StateFlow<WorkspaceChange?> = mutableWorkspaceChange.asStateFlow()

    /**
     * Changes the server refused that the user has not been told about yet (the "couldn't be saved" snackbar), or
     * null. Later rejections are added to it until the shell calls [consumeRejectionNotice].
     */
    val rejectionNotice: StateFlow<RejectionNotice?> = mutableRejectionNotice.asStateFlow()

    /**
     * Refused subproperty adds the user has not answered yet, oldest first: the shell shows the first as a dialog
     * (instead of the snackbar) until [consumeSubpropertyConflict].
     */
    val subpropertyConflicts: StateFlow<List<SubpropertyConflict>> = mutableSubpropertyConflicts.asStateFlow()

    /** The dialog for [conflict] closed (answered or dismissed). */
    fun consumeSubpropertyConflict(conflict: SubpropertyConflict) {
        mutableSubpropertyConflicts.value = mutableSubpropertyConflicts.value - conflict
    }

    /** The shell showed [rejectionNotice]. */
    fun consumeRejectionNotice(notice: RejectionNotice) {
        mutableRejectionNotice.compareAndSet(notice, null)
    }

    private val mutableAccessNotice = MutableStateFlow<AccessNotice?>(null)

    /**
     * Non-null while an access change should be shown (M8.3, A21): pages this device lost, pages that became view-only.
     * Later changes are merged into it until the shell calls [consumeAccessNotice]. Built from the feed's removals and
     * the device's own levels before and after it ([io.hiki.storage.StoreEvent.Rebased.removedScopes], `accessChanged`).
     *
     * Example (the shell):
     * ```
     * session.sync.accessNotice.collect { notice ->
     *     if (notice != null && editor.pageId in notice.lostPages) editor.close("You no longer have access to this page")
     * }
     * ```
     */
    val accessNotice: StateFlow<AccessNotice?> = mutableAccessNotice.asStateFlow()

    /** The shell showed [accessNotice]. */
    fun consumeAccessNotice(notice: AccessNotice) {
        mutableAccessNotice.compareAndSet(notice, null)
    }

    /**
     * The device's replica of its own access ([io.hiki.storage.SyncStorage.replicaAccess]): what the editor enables and
     * disables, decided locally, never waiting for the server. Null when local only or never synced (no limits known).
     *
     * Example: `val policy = session.sync.accessPolicy(); readOnly = policy?.canEdit(pageId) == false`.
     */
    suspend fun accessPolicy(): io.hiki.core.access.AccessPolicy? {
        val syncStorage = store?.syncStorage ?: return null
        val access = syncStorage.replicaAccess() ?: return null
        return access.policy(syncStorage.pageNodes(), connected = client?.status?.value?.connected == true)
    }

    /** True while connected to the server (the Iterations panel's offline state). */
    val isConnected: Boolean get() = client?.status?.value?.connected == true

    /**
     * Iterations (docs/iterations.md §15): GET of a workspace API path as this device's session; the body, or null
     * (local only, never synced, 404). Failures are [io.hiki.storage.SyncTransportException]s.
     */
    suspend fun workspaceGet(path: (workspaceId: String) -> String): String? {
        val syncTransport = transport ?: return null
        val syncStorage = store?.syncStorage ?: return null
        val workspaceId = withContext(Dispatchers.Default) { syncStorage.syncState().workspaceId } ?: return null
        return syncTransport.workspaceGet(workspaceId, path)
    }

    /** Compares the device's levels before and after a rebase that changed its access (A21's dialogs). */
    private var lastLevels: Map<io.hiki.core.sync.FeedScope, io.hiki.core.sync.ScopeLevel>? = null

    private suspend fun noticeAccessChange(event: io.hiki.storage.StoreEvent.Rebased) {
        val syncStorage = store?.syncStorage ?: return
        val now = syncStorage.replicaAccess()?.levels.orEmpty()
        val before = lastLevels
        lastLevels = now
        if (before == null || (!event.accessChanged && event.removedScopes.isEmpty())) return
        val lost = event.removedScopes.mapNotNullTo(LinkedHashSet()) { scope -> scope.takeIf { it.kind == io.hiki.core.sync.FeedScopeKind.Page }?.let { io.hiki.core.model.PageId(it.id) } }
        val viewOnly = LinkedHashSet<io.hiki.core.model.PageId>()
        for ((scope, level) in now) {
            if (scope.kind != io.hiki.core.sync.FeedScopeKind.Page) continue
            val previous = before[scope] ?: continue
            if (previous >= io.hiki.core.sync.ScopeLevel.Edit && level < io.hiki.core.sync.ScopeLevel.Edit) viewOnly += io.hiki.core.model.PageId(scope.id)
        }
        if (lost.isEmpty() && viewOnly.isEmpty()) return
        val moved = event.movedOut.entries
            .filter { (scope, _) -> scope.kind == io.hiki.core.sync.FeedScopeKind.Page }
            .associate { (scope, target) -> io.hiki.core.model.PageId(scope.id) to target }
        publishLoss(lost, viewOnly, moved)
    }

    /** Merges a loss into [accessNotice]; [moved] (a subset of [lost]) is also kept in [MovedOutPages] for later opens. */
    private suspend fun publishLoss(
        lost: Set<io.hiki.core.model.PageId>,
        viewOnly: Set<io.hiki.core.model.PageId>,
        moved: Map<io.hiki.core.model.PageId, String>,
    ) {
        if (moved.isNotEmpty()) syncWorkspaceId()?.let { workspaceId -> MovedOutPages.record(workspaceId, moved) }
        val current = mutableAccessNotice.value
        mutableAccessNotice.value = AccessNotice(
            lostPages = current?.lostPages.orEmpty() + lost,
            nowViewOnly = (current?.nowViewOnly.orEmpty() + viewOnly) - lost,
            movedPages = current?.movedPages.orEmpty() + moved,
        )
    }

    /**
     * The pages of this workspace that moved out recently to a workspace where the user can view them (page id →
     * target workspace id; [MovedOutPages]): a page opened from recents or a link shortly after still says "Moved to …".
     */
    suspend fun recentlyMovedOut(): Map<io.hiki.core.model.PageId, String> =
        syncWorkspaceId()?.let { MovedOutPages.of(it) }.orEmpty()

    /** Starts syncing in the background (no-op when local only). [onFirstSync] runs once after the first full cycle. */
    fun start(onFirstSync: suspend () -> Unit = {}) {
        val syncClient = client ?: return
        uiJobs.launch { syncClient.status.collectLatest(::publish) }
        store?.let { sqlite ->
            uiJobs.launch {
                // The notice is a convenience: a store closed under it (the session ending) stops it quietly.
                try {
                    lastLevels = sqlite.syncStorage.replicaAccess()?.levels.orEmpty()
                    sqlite.writer.events.collect { event -> if (event is io.hiki.storage.StoreEvent.Rebased) noticeAccessChange(event) }
                } catch (cancellation: kotlinx.coroutines.CancellationException) {
                    throw cancellation
                } catch (closed: Exception) {
                    // Nothing to tell any more.
                }
            }
        }
        val tree = pageTree
        if (store != null && tree != null) {
            // docs/web-load-perf.md P2: while a never-opened workspace's first feed streams, its staged pages show in the
            // sidebar (read only); the integration then replaces them with the live ones in one transaction.
            uiJobs.launch {
                syncClient.receivingFirstFeed.collectLatest { receiving ->
                    if (!receiving) return@collectLatest
                    var lastRowId = 0L
                    try {
                        while (true) {
                            val (pages, last) = store.syncStorage.stagedPagesAfter(lastRowId)
                            lastRowId = last
                            tree.addFirstSyncPreview(pages)
                            delay(FIRST_SYNC_PREVIEW_INTERVAL)
                        }
                    } catch (cancellation: kotlinx.coroutines.CancellationException) {
                        throw cancellation
                    } catch (closed: Exception) {
                        // A preview only: a store closed under it (the session ending) stops it quietly.
                    }
                }
            }
        }
        uiJobs.launch {
            syncClient.status.first { it.lastSyncedAt != null }
            onFirstSync()
        }
        // The database belongs to the user it first synced for: another user's session never opens it (the accounts
        // backend checks before opening, security review S1 follow-up).
        val owner = target?.ownerUserId
        if (owner != null && store != null) {
            backgroundScope.launch {
                try {
                    syncClient.status.first { it.lastSyncedAt != null }
                    store.syncStorage.claimOwner(owner)
                } catch (cancellation: kotlinx.coroutines.CancellationException) {
                    throw cancellation
                } catch (closed: Exception) {
                    // The store closed first: the next session's first sync records it.
                }
            }
        }
        // Images (docs/images.md §11): waiting uploads go after each completed sync cycle, off the UI thread.
        files?.let { clientFiles ->
            backgroundScope.launch {
                try {
                    clientFiles.restoreUploadStates()
                    syncClient.status.map { it.lastSyncedAt }.distinctUntilChanged().collect { syncedAt ->
                        if (syncedAt != null) clientFiles.uploadPending()
                    }
                } catch (cancellation: kotlinx.coroutines.CancellationException) {
                    throw cancellation
                } catch (closed: Exception) {
                    // The store closed under it (the session ending): nothing left to upload from here.
                }
            }
        }
        target?.observer?.let { observer ->
            observer.onStarted(resume = { syncClient.resume() })
            uiJobs.launch { syncClient.overview.collect(observer::onOverview) }
            uiJobs.launch {
                var reported: BlockedReason? = null
                syncClient.status.collect { status ->
                    val reason = (status.phase as? SyncPhase.Blocked)?.reason
                    if (reason != null && reason != reported) observer.onBlocked(reason, localChanges)
                    reported = reason
                }
            }
        }
        // The shared socket's per-page access changes (A27): an open page that was lost closes like a feed removal.
        target?.socketHub?.let { hub ->
            uiJobs.launch {
                hub.events.collect { event ->
                    if (event is io.hiki.storage.SyncSocketEvent.PageOpened && event.workspaceId == syncWorkspaceId()) {
                        confirmedPages += event.pageId
                        return@collect
                    }
                    if (event is io.hiki.storage.SyncSocketEvent.FilesChanged && event.workspaceId == syncWorkspaceId()) {
                        onFilesChanged()
                        return@collect
                    }
                    if (event !is io.hiki.storage.SyncSocketEvent.AccessChanged || !event.lost) return@collect
                    val pageId = event.pageId ?: return@collect
                    if (event.workspaceId != syncWorkspaceId()) return@collect
                    // A page the server never opened for us may just not be there yet (created here, not pushed): no
                    // notice, try again shortly (the feed reports a real loss anyway).
                    if (confirmedPages.remove(pageId) == false) {
                        retryUnconfirmed(pageId)
                        return@collect
                    }
                    val lost = io.hiki.core.model.PageId(pageId)
                    val moved = event.targetWorkspaceId?.let { target -> mapOf(lost to target) }.orEmpty()
                    publishLoss(setOf(lost), emptySet(), moved)
                }
            }
        }
        syncClient.start()
    }

    /** The workspace this session syncs: the target's, else the one its database synced with. */
    private suspend fun syncWorkspaceId(): String? = target?.workspaceId ?: store?.syncStorage?.syncState()?.workspaceId

    /**
     * Opens a page subscription on the server's shared socket for the editor (A27, M8.4b): the server then reports
     * `access` lost/changed for that page at once (→ [accessNotice]), and later presence and live edits. At most 8 per
     * socket ([io.hiki.storage.PageSubscriptionResult.TooManyOpenPages]: close one first). Null without a shared
     * socket (local only, old setups) or before the workspace is known.
     *
     * Example (the editor): `onPageShown { sync.openPageSubscription(pageId) }; onPageHidden { sync.closePageSubscription(pageId) }`.
     */
    suspend fun openPageSubscription(pageId: io.hiki.core.model.PageId): io.hiki.storage.PageSubscriptionResult? {
        val hub = target?.socketHub ?: return null
        val workspaceId = syncWorkspaceId() ?: return null
        return hub.openPage(workspaceId, pageId.value)
    }

    /** Ends the page subscription of [openPageSubscription]. */
    suspend fun closePageSubscription(pageId: io.hiki.core.model.PageId) {
        val hub = target?.socketHub ?: return
        val workspaceId = syncWorkspaceId() ?: return
        hub.closePage(workspaceId, pageId.value)
    }

    /** Pages the server opened for this session (`opened`); a `lost` for any other is a page it doesn't have yet. */
    private val confirmedPages = HashSet<String>()

    /** The page [showPage] follows (its subscription is open), and whether the user is announced on it. */
    private var shownPage: io.hiki.core.model.PageId? = null
    private var shownAnnounced = false
    private var unconfirmedRetries = 0

    /**
     * **Presence (A28, M8.9)**: [pageId] is the page open in the editor (null: none, e.g. the Types screens). Keeps one
     * page subscription for it (closing the previous one) and announces the user on it when [announce] (the window is
     * visible and "Show others when I'm on a page" is on); otherwise the user is withdrawn but still sees the others
     * ([viewersOf]). Heartbeats and pacing are the socket hub's. Nothing without a shared socket.
     */
    suspend fun showPage(pageId: io.hiki.core.model.PageId?, announce: Boolean) {
        val hub = target?.socketHub ?: return
        val workspaceId = syncWorkspaceId() ?: return
        if (pageId != shownPage) {
            shownPage?.let { previous ->
                // A page an embed on the new page shows stays subscribed (its live edits, docs/embeds.md §2.3).
                if (previous.value !in embedSubscriptions) hub.closePage(workspaceId, previous.value)
                confirmedPages -= previous.value
            }
            shownPage = pageId
            unconfirmedRetries = 0
            pageId?.let { hub.openPage(workspaceId, it.value) }
        }
        shownAnnounced = announce
        hub.announce(if (pageId != null && announce) io.hiki.core.sync.SocketPage(workspaceId, pageId.value) else null)
    }

    /** Source pages of embeds shown (docs/embeds.md §2.3) → how many embeds hold their subscription. */
    private val embedSubscriptions = HashMap<String, Int>()

    /**
     * Subscribes to an embed's source page [pageId] for its live edits and carets (docs/embeds.md §2.3; the server
     * checks View on it). Shared with [showPage]'s page and between embeds; at most [MAX_EMBED_SUBSCRIPTIONS] sources,
     * so the shown page always finds a free slot (8 per socket). False when not subscribed: the embed follows the feed.
     */
    suspend fun openEmbedSubscription(pageId: io.hiki.core.model.PageId): Boolean {
        val hub = target?.socketHub ?: return false
        val workspaceId = syncWorkspaceId() ?: return false
        val holders = embedSubscriptions[pageId.value] ?: 0
        if (holders == 0 && embedSubscriptions.size >= MAX_EMBED_SUBSCRIPTIONS) return false
        embedSubscriptions[pageId.value] = holders + 1
        if (holders == 0 && pageId != shownPage) hub.openPage(workspaceId, pageId.value)
        return true
    }

    /** Ends an [openEmbedSubscription] that returned true (the page stays subscribed while it is the shown page). */
    suspend fun closeEmbedSubscription(pageId: io.hiki.core.model.PageId) {
        val holders = embedSubscriptions[pageId.value] ?: return
        if (holders > 1) {
            embedSubscriptions[pageId.value] = holders - 1
            return
        }
        embedSubscriptions.remove(pageId.value)
        val hub = target?.socketHub ?: return
        val workspaceId = syncWorkspaceId() ?: return
        if (pageId != shownPage) hub.closePage(workspaceId, pageId.value)
    }

    /** A followed page the server answered `lost` before ever opening it: open it again in a few seconds (5 times). */
    private fun retryUnconfirmed(pageId: String) {
        val hub = target?.socketHub ?: return
        if (shownPage?.value != pageId || unconfirmedRetries >= UNCONFIRMED_RETRIES) return
        unconfirmedRetries++
        uiJobs.launch {
            delay(UNCONFIRMED_RETRY_DELAY)
            val workspaceId = syncWorkspaceId() ?: return@launch
            if (shownPage?.value != pageId) return@launch
            hub.openPage(workspaceId, pageId)
            if (shownAnnounced) hub.announce(io.hiki.core.sync.SocketPage(workspaceId, pageId))
        }
    }

    /**
     * The other people on [pageId] now (A28): ids, names and colours from the server, the user's own devices and anyone
     * hidden left out. Empty without a shared socket or while nobody else is there.
     */
    fun viewersOf(pageId: io.hiki.core.model.PageId): kotlinx.coroutines.flow.Flow<List<io.hiki.core.sync.PresenceViewer>> = kotlinx.coroutines.flow.flow {
        val hub = target?.socketHub
        val workspaceId = syncWorkspaceId()
        if (hub == null || workspaceId == null) {
            emit(emptyList())
            return@flow
        }
        emitAll(hub.viewersOf(workspaceId, pageId.value))
    }

    /**
     * RTC R4 (docs/ui-rtc-carets.md): the other sessions' carets on [pageId], with local receive times
     * ([io.hiki.app.presence.CaretClock]). Same gate as [viewersOf] (the server's): never the user's own sessions, nobody
     * hidden, only people who can see the page now. Empty without a shared socket.
     */
    fun caretsOf(pageId: io.hiki.core.model.PageId): kotlinx.coroutines.flow.Flow<List<io.hiki.app.presence.RemoteCaret>> = kotlinx.coroutines.flow.flow {
        val hub = target?.socketHub
        val workspaceId = syncWorkspaceId()
        if (hub == null || workspaceId == null) {
            emit(emptyList())
            return@flow
        }
        val tracker = io.hiki.app.presence.RemoteCaretTracker()
        emitAll(hub.caretsOf(workspaceId, pageId.value).map { list -> tracker.update(list, io.hiki.app.presence.CaretClock.nowMillis()) })
    }

    /**
     * RTC R4: the user's caret on [pageId] (null: none). Sent with presence only while the page is announced ([showPage]
     * with `announce`), so a hidden user sends no caret. Throttling is the socket hub's.
     */
    suspend fun reportCaret(pageId: io.hiki.core.model.PageId, caret: io.hiki.core.sync.SocketCaret?) {
        val hub = target?.socketHub ?: return
        val workspaceId = syncWorkspaceId() ?: return
        hub.reportCaret(io.hiki.core.sync.SocketPage(workspaceId, pageId.value), caret)
    }

    /** The database's unsynced work, for "Export my changes" before a lost workspace's database is deleted (A21). */
    val localChanges: LocalChanges = object : LocalChanges {
        override suspend fun unsyncedCount(): Int {
            val syncStorage = store?.syncStorage ?: return 0
            return syncStorage.pendingCount() + syncStorage.rejectedOperations().size
        }

        override suspend fun markdown(): String {
            val syncStorage = store?.syncStorage ?: return ""
            val pending = syncStorage.outboxAfter(0, Int.MAX_VALUE).mapNotNull { entry ->
                try {
                    HikiJson.client.decodeFromString(Operation.serializer(), entry.operationJson)
                } catch (failure: kotlinx.serialization.SerializationException) {
                    null
                } catch (failure: IllegalArgumentException) {
                    null
                }
            }
            val rejected = syncStorage.rejectedOperations().map { it.operation }
            return io.hiki.core.sync.recoverableChangesMarkdown(rejected + pending, { pageId -> pageTree?.titleOf(pageId) })
        }
    }

    /** "Sync now" / "Try again": resumes a stopped sync and runs a cycle soon. */
    fun syncNow() {
        val syncClient = client ?: return
        if (syncClient.status.value.phase is SyncPhase.Blocked) syncClient.resume() else syncClient.requestSync()
    }

    /** "Not now" in the workspace-change dialog: sync stays stopped; the indicator's details offer it again. */
    fun dismissWorkspaceChange() {
        val reason = (client?.status?.value?.phase as? SyncPhase.Blocked)?.reason as? BlockedReason.WorkspaceChanged
        dismissedWorkspaceId = reason?.serverWorkspaceId
        mutableWorkspaceChange.value = null
    }

    /** Shows the workspace-change dialog again (from the details dialog). */
    fun reviewWorkspaceChange() {
        val syncTarget = target ?: return
        dismissedWorkspaceId = null
        if (isWorkspaceChanged()) mutableWorkspaceChange.value = WorkspaceChange(syncTarget.baseUrl)
    }

    /** The user confirmed: replace this device's workspace with the server's (pending changes are pushed first). */
    suspend fun adoptServerWorkspace() {
        val syncClient = client ?: return
        mutableWorkspaceChange.value = null
        dismissedWorkspaceId = null
        syncClient.adoptServerWorkspace()
    }

    /**
     * TEMPORARY: the debug "simulate remote edit" (StorePageTreeStore.simulateRemoteEdit). Pushes [changes] as one
     * operation of a new, random device straight to the server, then asks for a sync: its effect comes back in the
     * feed as rows written by that other device, like any real remote edit (accounts.md A18). False if it was not accepted
     * (local only, never synced yet, offline, or refused).
     */
    @OptIn(ExperimentalTime::class)
    suspend fun submitAsOtherDevice(changes: List<Change>): Boolean {
        val syncClient = client ?: return false
        val syncTransport = transport ?: return false
        val syncStorage = store?.syncStorage ?: return false
        val accepted = withContext(Dispatchers.Default) {
            val workspaceId = syncStorage.syncState().workspaceId ?: return@withContext false
            val operation = Operation(
                operationId = OperationId.generate(),
                deviceId = DeviceId.generate(),
                deviceSequence = 1,
                createdAt = Clock.System.now(),
                changes = changes,
            )
            val operationJson = HikiJson.client.encodeToString(Operation.serializer(), operation)
            try {
                syncTransport.push(listOf(operationJson), workspaceId).singleOrNull() is PushResult.Accepted
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Exception) {
                println("Hiki: the simulated remote edit could not be pushed: $failure")
                false
            }
        }
        if (accepted) syncClient.requestSync()
        return accepted
    }

    /**
     * Discard (ui-share.md §5 "Discard: confirm"): deletes every refused change kept on this device
     * (`SyncStorage.discardRejected`); answers how many were discarded. Nothing else is touched.
     */
    suspend fun discardRefused(): Int {
        val syncStorage = store?.syncStorage ?: return 0
        val discarded = syncStorage.rejectedOperations().count { syncStorage.discardRejected(it.operation.operationId) }
        client?.acknowledgeRejections(emptyList())
        return discarded
    }

    /**
     * The user closed the "… couldn't be saved" list (**Done**) showing [operations]: they stop needing attention for
     * good (persisted, `SyncStorage.acknowledgeRejected`), so the sync status returns to OK once nothing else is
     * pending and the list doesn't come back. Their content stays kept for Export my changes.
     */
    suspend fun acknowledgeRefused(operations: List<UnsavedOperation>) {
        val operationIds = operations.mapNotNull { it.operationId }
        if (operationIds.isNotEmpty()) client?.acknowledgeRejections(operationIds)
    }

    /** Every refused change still kept on this device, newest first (the "Show" in the details dialog). */
    suspend fun keptUnsavedOperations(): List<UnsavedOperation> {
        val syncStorage = store?.syncStorage ?: return emptyList()
        return syncStorage.rejectedOperations()
            .sortedByDescending { it.rejectedAt }
            .map(describer())
    }

    /** Describes a rejected operation with the current page titles and type names (ui-types.md T1: descriptions). */
    private suspend fun describer(): (RejectedOperation) -> UnsavedOperation {
        val registry = store?.loadTypeRegistry()
        val descriptions = registry?.allTypes?.associate { descriptionPageIdOf(it.id) to it.name }.orEmpty()
        return { rejected -> UnsavedChanges.describe(rejected, { pageId -> pageTree?.titleOf(pageId) }, descriptions::get, registry) }
    }

    /** Stops syncing; a running cycle is cancelled between transactions. */
    suspend fun stop() {
        // A28: the shared socket outlives this session; leave the page and withdraw the user's presence.
        if (shownPage != null) showPage(null, announce = false)
        if (pageTree?.otherDeviceSubmitter != null) pageTree.otherDeviceSubmitter = null
        target?.observer?.onStopped()
        client?.stop()
        backgroundScope.cancel()
        uiJobs.cancel()
    }

    /** Sync is stopped because the server holds another workspace (the details dialog offers "Review"). */
    fun isWorkspaceChanged(): Boolean =
        (client?.status?.value?.phase as? SyncPhase.Blocked)?.reason is BlockedReason.WorkspaceChanged

    private suspend fun publish(status: SyncStatus) {
        val syncTarget = target ?: return
        val details = detailsFor(status, syncTarget)
        val blockedReason = (status.phase as? SyncPhase.Blocked)?.reason
        if (blockedReason is BlockedReason.WorkspaceChanged && blockedReason.serverWorkspaceId != dismissedWorkspaceId) {
            mutableWorkspaceChange.value = WorkspaceChange(syncTarget.baseUrl)
        } else if (blockedReason !is BlockedReason.WorkspaceChanged) {
            mutableWorkspaceChange.value = null
        }
        // A quick push after an edit would flash the "syncing" icon on every keystroke: show it only if it lasts.
        if (details.indicator == SyncIndicator.Syncing && mutableDetails.value.indicator == SyncIndicator.Synced) {
            mutableDetails.value = mutableDetails.value.copy(pendingChanges = details.pendingChanges)
            delay(SYNCING_INDICATOR_DELAY)
        }
        mutableDetails.value = details
    }

    /** Runs on the sync coroutine: hands the rejections to the UI thread (undo history, snackbar). */
    private suspend fun forwardRejections(rejected: List<RejectedOperation>) {
        if (rejected.isEmpty()) return
        val describe = describer()
        // A subproperty added under a property that is no longer a Group gets its dialog instead of the snackbar.
        val backend = conflictBackend
        val classified = rejected.map { it to backend?.classify(it) }
        val candidates = classified.filter { it.second != null }.map { it.first }
        val others = classified.filter { it.second == null }.map { it.first }
        val forward: suspend () -> Unit = {
            pageTree?.onOperationsRejected(rejected.map { it.operation.operationId })
            if (others.isNotEmpty()) addToRejectionNotice(others.map(describe))
        }
        if (uiDispatcher != null) withContext(uiDispatcher) { forward() } else forward()
        if (backend == null || candidates.isEmpty()) return
        // The push that was refused comes before this cycle's pull: only after it has this device seen what the other
        // device did to the parent (changed away from Group, or back already), so classify again once the cycle ended.
        uiJobs.launch {
            client?.status?.first { it.phase !is SyncPhase.Syncing }
            val settled = candidates.map { it to backend.classify(it) }
            val conflicts = settled.mapNotNull { it.second }
            if (conflicts.isNotEmpty()) mutableSubpropertyConflicts.value = mutableSubpropertyConflicts.value + conflicts
            val unclassified = settled.filter { it.second == null }.map { it.first }
            if (unclassified.isNotEmpty()) addToRejectionNotice(unclassified.map(describer()))
        }
    }

    private fun addToRejectionNotice(operations: List<UnsavedOperation>) {
        val earlier = mutableRejectionNotice.value?.operations.orEmpty()
        mutableRejectionNotice.value = RejectionNotice(earlier + operations)
    }

    companion object {
        /** How often a first sync's sidebar preview reads the newly staged pages (docs/web-load-perf.md P2). */
        private val FIRST_SYNC_PREVIEW_INTERVAL = 250.milliseconds

        /** How long "syncing" must last before the indicator shows it. */
        val SYNCING_INDICATOR_DELAY: Duration = 1.seconds

        /** A28: a page the server answered `lost` before opening (not pushed yet) is asked for again after this. */
        private val UNCONFIRMED_RETRY_DELAY: Duration = 3.seconds
        private const val UNCONFIRMED_RETRIES = 5

        /** Source pages of embeds subscribed at once (docs/embeds.md §2.3): 4 of the socket's 8; the shown page needs one. */
        private const val MAX_EMBED_SUBSCRIPTIONS = 4

        /** Sync with [target]; [store] must be the SQLite store (all platforms' stores are). */
        fun create(
            store: SqliteHikiStore,
            target: SyncTarget,
            pageTree: StorePageTreeStore,
            uiScope: CoroutineScope,
            transport: SyncTransport = HttpSyncTransport(
                target.baseUrl,
                target.credentials,
                workspaceId = target.workspaceId,
                socketHub = target.socketHub,
            ),
        ): SessionSync = SessionSync(store, target, transport, pageTree, uiScope)

        /** No server: the indicator says "local only". */
        fun localOnly(uiScope: CoroutineScope): SessionSync = SessionSync(null, null, null, null, uiScope)

        /** The details for [status] against [target] (pure; tested). */
        fun detailsFor(status: SyncStatus, target: SyncTarget): SyncDetails {
            val isBrowserSession = target.credentials is SyncCredentials.BrowserSession
            val base = SyncDetails(
                indicator = SyncIndicator.Synced,
                serverUrl = target.baseUrl,
                lastSyncedAt = status.lastSyncedAt,
                pendingChanges = status.pendingOperations,
                unsavedChanges = status.rejectedOperations,
            )
            // shownPhase: a retry while the server can't be reached stays "offline" (no flicker to "syncing").
            return when (val phase = status.shownPhase) {
                is SyncPhase.Blocked -> {
                    val reason = phase.reason
                    base.copy(
                        indicator = SyncIndicator.Problem,
                        problem = blockedText(reason, isBrowserSession),
                        updateNeed = when (reason) {
                            is BlockedReason.UpdateRequired -> io.hiki.app.update.UpdateNeed.AppTooOld
                            BlockedReason.ServerTooOld -> io.hiki.app.update.UpdateNeed.ServerTooOld
                            else -> null
                        },
                        canSignIn = (reason == BlockedReason.Unauthorized && target.signInUrl != null) ||
                            (reason is BlockedReason.SessionEnded && reason.reason != io.hiki.core.accounts.SessionEndReasons.DISABLED),
                    )
                }
                is SyncPhase.Retrying -> base.copy(indicator = SyncIndicator.Offline, problem = "Can't reach the server: ${phase.error}")
                SyncPhase.Syncing, SyncPhase.Idle -> base.copy(
                    indicator = when {
                        // Offline and Sync stopped say more (they come first above); otherwise being full outranks syncing.
                        status.storageFull -> SyncIndicator.StorageFull
                        status.lastSyncedAt == null || status.pendingOperations > 0 -> SyncIndicator.Syncing
                        else -> SyncIndicator.Synced
                    },
                )
            }
        }

        /**
         * True when the server needs a newer app ([BlockedReason.UpdateRequired]: 426 / `minOpsVersion`, or a feed too
         * new to read). The web app then updates itself at once (docs/deploy.md "Offline web app"): sync is stopped and
         * the outbox is in OPFS, so after a flush nothing is lost by reloading.
         */
        fun requiresAppUpdate(status: SyncStatus): Boolean = (status.phase as? SyncPhase.Blocked)?.reason == BlockedReason.UpdateRequired

        fun blockedText(reason: BlockedReason, isBrowserSession: Boolean): String = when (reason) {
            is BlockedReason.UpdateRequired -> "The server has changes this version of Hiki can't read. Update Hiki to keep syncing."
            BlockedReason.ServerTooOld -> "The server is older than this version of Hiki. Update the server to keep syncing."
            BlockedReason.Unauthorized ->
                if (isBrowserSession) {
                    "You were signed out of the server. Sign in again to keep syncing."
                } else {
                    "The server did not accept this device's access token."
                }
            is BlockedReason.WorkspaceChanged -> "The server holds a different workspace than this device."
            is BlockedReason.SessionEnded -> io.hiki.app.accounts.SignedOutReason.of(reason.reason).text(reason.endedByDevice) +
                " You can keep editing; your changes wait on this device."
            is BlockedReason.WorkspaceLost -> "This workspace is no longer available to you."
            BlockedReason.NotOnServer -> "The server doesn't have this workspace. Its pages stay on this device; nothing is uploaded."
        }
    }
}
