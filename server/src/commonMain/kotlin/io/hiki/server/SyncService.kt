package io.hiki.server

import app.cash.sqldelight.TransacterImpl
import app.cash.sqldelight.db.SqlDriver
import io.hiki.core.access.AccessCommand
import io.hiki.core.access.mayHoldAgentFlag
import io.hiki.core.access.AccessPolicy
import io.hiki.core.access.CommandVerdict
import io.hiki.core.access.authorize
import io.hiki.core.sync.FeedVisibility
import io.hiki.core.sync.ScopeLevel
import io.hiki.core.sync.isCompletePrincipal
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.DeviceId
import io.hiki.core.model.OperationId
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.newUuidV7
import io.hiki.core.operations.ApplyContext
import io.hiki.core.operations.ApplyResult
import io.hiki.core.operations.Change
import io.hiki.core.operations.ConfirmedOperation
import io.hiki.core.operations.CoreProtocol
import io.hiki.core.operations.DeviceProgress
import io.hiki.core.operations.HikiJson
import io.hiki.core.operations.Operation
import io.hiki.core.operations.PushClassification
import io.hiki.core.operations.Purge
import io.hiki.core.operations.RejectionReason
import io.hiki.core.operations.RowWrite
import io.hiki.core.operations.applyOperation
import io.hiki.core.operations.classifyPushedOperation
import io.hiki.core.operations.conflictCopyChanges
import io.hiki.core.operations.unseenTextAuthorsOf
import io.hiki.core.operations.unseenTextCopyOf
import io.hiki.core.operations.detectTextConflict
import io.hiki.core.operations.detectValueConflict
import io.hiki.core.operations.valueConflictCopyChange
import io.hiki.core.operations.valueSetTarget
import io.hiki.core.sql.RowSql
import io.hiki.core.sql.SqlStateView
import io.hiki.core.sql.SqlValue
import io.hiki.core.sync.FeedEnd
import io.hiki.core.sync.FeedPlan
import io.hiki.core.sync.FeedScope
import io.hiki.core.sync.FeedScopeKind
import io.hiki.core.sync.PushResult
import io.hiki.core.sync.feedScopeOf
import io.hiki.core.access.carriesPropertyAccess
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

/**
 * Upper bound of operations committed in one transaction when concurrent pushes are grouped. A push is never
 * split, so a group can exceed this by at most [io.hiki.core.sync.SyncApi.MAX_OPERATIONS_PER_PUSH] - 1.
 */
const val MAX_OPERATIONS_PER_COMMIT = 500

/** How long a push or access command touching pages being moved waits before the writer answers `moving` (§2.4). */
const val FREEZE_WAIT_MILLIS = 30_000L

/** Log retention (docs/operations.md §7): the last 90 days or 1M operations, whichever keeps less. */
const val DEFAULT_MAX_LOG_OPERATIONS = 1_000_000L
val DEFAULT_MAX_LOG_AGE: Duration = 90.days

/**
 * How long row departures are kept (A18): 90 days, by time, independent of the log's operation count, so a device
 * that was offline for weeks still syncs incrementally (offline-first).
 */
val DEFAULT_FEED_RETENTION: Duration = 90.days

/**
 * How long a replica nobody fetched a feed for is kept (A18, §11.2): 90 days. A device that comes back later gets the
 * whole state (`replace`) under its outbox, which survives.
 */
val DEFAULT_REPLICA_RETENTION: Duration = 90.days

/**
 * The principal of every local-mode request: the owner of the single access token. Hosted mode (M8.4a) uses
 * `u:<userId>` from the session instead ([syncPrincipalKey], [AccountPrincipals]); `l:<linkId>` for link sessions (A18).
 */
const val LOCAL_OWNER_PRINCIPAL: String = "u:local"

/** `access_members` bookkeeping of one member: [addedBy] is the actor's principal key (or null), [addedAtMillis] epoch ms. */
data class MemberDetail(val addedBy: String?, val addedAtMillis: Long)

/** One `access_blocks` row (§7a GR13): who blocked [userId] here (a user, or null for the system) and when. */
data class WorkspaceBlockDetail(val userId: io.hiki.core.access.UserId, val blockedBy: io.hiki.core.access.UserId?, val blockedAt: Long, val note: String?)

/** Who asks for a feed (A18 step 1–2). */
data class FeedRequest(
    /** The cursor of the last feed this device applied; null or empty: none (a full feed that replaces). */
    val cursor: String?,
    val deviceId: DeviceId,
    val principalKey: String = LOCAL_OWNER_PRINCIPAL,
    /** Page id → target workspace of moved pages this principal can view there now ([SyncService.movedOutHeld], §2.5). */
    val movedTargets: Map<String, String> = emptyMap(),
    /**
     * The client's `Hiki-Ops-Version` (the current one when it sends none: tools, tests). Below
     * [CoreProtocol.COMMENTS_OPS_VERSION] its feed leaves comments out ([withComments]).
     */
    val opsVersion: Int = CoreProtocol.OPS_VERSION,
) {
    /**
     * docs/comments.md §8: an OPS-21 client ends its sync on a feed line it doesn't know, so it gets no comment rows
     * and no removals of them; it keeps syncing everything else. Its cursors are marked, and a newer client presenting
     * one gets the whole state again (a `replace` feed brings the comments it never received).
     */
    val withComments: Boolean get() = opsVersion >= CoreProtocol.COMMENTS_OPS_VERSION

    /**
     * docs/rtc-r5.md §6: a client before live titles stores page rows without their title state (it ignores the
     * fields). Its feed is the same, but its cursor is marked: a client that keeps title states presenting it (the same
     * install after an update) gets the whole state again, so it never seeds a title from a stale plain row.
     */
    val withTitleStates: Boolean get() = opsVersion >= CoreProtocol.LIVE_TITLES_OPS_VERSION

    /**
     * docs/canvas.md §2: a client before canvases stores page and block rows without `layout` and `canvas` (it ignores
     * the fields). Its feed is the same, but its cursor is marked: an updated client presenting it gets the whole state.
     */
    val withCanvas: Boolean get() = opsVersion >= CoreProtocol.CANVAS_OPS_VERSION

    /**
     * docs/iterations.md §7.7: a client before iterations ends its sync on a feed line it doesn't know, so it gets no
     * iteration rows and no removals of them (like comments); its cursor is marked, and an updated client presenting it
     * gets the whole state again.
     */
    val withIterations: Boolean get() = opsVersion >= CoreProtocol.ITERATIONS_OPS_VERSION
}

/**
 * The server's sync state on SQLite (WAL mode), through SQLDelight's driver API and core's shared SQL
 * (docs/operations.md §7, accounts.md A18).
 *
 * **Writes** run on one dedicated writer thread. Pushes that arrive while a commit runs are grouped into the next
 * transaction (group commit); each push still gets its own results, in order. Per operation: dedupe by operation id,
 * per-device order, [applyOperation] against the materialized tables, `row_versions` and `row_departures` for every
 * row written, append to the log with the next gap-free server sequence (internal; never sent), and a
 * server-generated conflict copy (§6.5) in the same transaction. Feed bookkeeping (replicas, CVR generations) goes
 * through the same writer.
 *
 * **Reads** (feeds) run on a small view of `Dispatchers.IO` ([READER_CONNECTIONS] threads), on the driver's reader
 * connections; a feed is a single statement, so it sees one consistent WAL snapshot.
 */
@OptIn(ExperimentalCoroutinesApi::class, DelicateCoroutinesApi::class, ExperimentalAtomicApi::class)
class SyncService private constructor(
    private val driver: SqlDriver,
    metadata: ServerMetadata,
    secret: ByteArray,
    private val scope: CoroutineScope,
    private val clock: Clock,
    private val log: (String) -> Unit,
    private val principals: PrincipalDirectory,
) : AutoCloseable {
    private val executor = DriverSqlExecutor(driver)
    private val transacter = object : TransacterImpl(driver) {}

    // SQLDelight binds a transaction to the thread that opened it, so all writes stay on one thread.
    private val writerContext = newSingleThreadContext("hiki-server-writer")
    private val readerDispatcher = Dispatchers.IO.limitedParallelism(READER_CONNECTIONS)
    private val requests = Channel<WriterRequest>(Channel.UNLIMITED)

    /** Identifies this server's data; a client that sees it change asks the user before adopting it (§7). */
    val workspaceId: String = metadata.workspaceId

    /** The device id of server-generated operations (conflict copies). Clients may not use it. */
    val serverDeviceId: DeviceId = metadata.serverDeviceId

    /** Changes when the workspace is restored from a backup (A33): cursors of before don't open any more. */
    val incarnation: String = metadata.incarnation

    private val cursors = FeedCursorSealer(secret, workspaceId, incarnation)

    /** Last sequence written by the writer; only the writer touches it after construction. */
    private var lastWrittenSequence: Long = queryLatestSequence()

    /**
     * The access state the writer keeps current (A14, A37): every row it writes and every access command it applies go
     * into it, journaled so a refused operation or a failed commit rolls back. Only the writer touches it after
     * construction; readers use the published [snapshots].
     */
    private val accessIndex: AccessIndex = AccessIndex.load(executor)

    /** `access_log`'s largest id: the access version of the published snapshot (G28). */
    private var accessVersion: Long = executor.queryBlocking(AccessSchema.SELECT_ACCESS_VERSION) { it.long(0) }.first()
    private var publishedIndexVersion: Long = accessIndex.version
    private val snapshots = MutableStateFlow(AccessSnapshot(lastWrittenSequence, accessVersion, accessIndex.freeze()))
    private val visibilities = VisibilityCache(principals)
    private val notifier = FeedNotifier({ snapshots.value }, visibilities::visibilityOf)

    /**
     * Test seam for G28: runs on the reader after the access snapshot was taken and before the feed statement reads, so
     * a test can commit or revoke in between. Never set outside tests.
     */
    internal var beforeFeedRead: (suspend () -> Unit)? = null
    private val mutableCommits = MutableStateFlow(0L)
    private val mutableCompactedBefore = MutableStateFlow(metadata.compactedBefore)

    /** Departures below this sequence were pruned (A18): an older cursor gets every row of its scopes again. */
    @kotlin.concurrent.Volatile
    private var departuresKeptFrom: Long = readMetaLong(DEPARTURES_KEPT_FROM_KEY) ?: 0L

    /**
     * Counts commits that wrote rows since the server started (a pulse, never a sequence): WebSocket sessions turn each
     * change into a `{"feed":…}` nudge (A18 "Notifications"). Conflated.
     */
    val commits: StateFlow<Long> = mutableCommits.asStateFlow()

    /** Every operation below this sequence has been removed from the log. */
    val compactedBefore: StateFlow<Long> = mutableCompactedBefore.asStateFlow()

    /** The minute `sequence_times` holds for the latest commit (the writer's thread only; -1: none since the start). */
    private var recordedMinute: Long = -1

    private val replicaLocks = HashMap<String, Mutex>()
    private val replicaLocksGuard = Mutex()
    /** Each device's last push since the server started (written by the writer, read by [health]). */
    private val lastPushAt = MutableStateFlow<Map<String, Long>>(emptyMap())
    private val counters = Counters()
    private val purgeCommits = AtomicLong(0)

    /** The pages the current commit purged (the writer's thread only), handed to [onPagesPurged] after the commit. */
    private val purgedInCommit = ArrayList<io.hiki.core.model.PageId>()

    /**
     * Called after a commit that purged pages for real (`page.purge`), off the writer: the inbox removes their items
     * (notifications-api.md §3). Set by the registry when the workspace opens.
     */
    @kotlin.concurrent.Volatile
    var onPagesPurged: (suspend (List<io.hiki.core.model.PageId>) -> Unit)? = null

    /**
     * Who conflict copies name (`⚠ Conflict copy from Anna: …`, docs/rtc.md §2.5 "Labels": the author of the copied
     * text): asked by the writer only when an operation makes a copy. Set by the registry when the workspace opens
     * (hosted mode: `accounts.db`); [ConflictAuthorNames.NONE] (local mode, tests): unnamed copies.
     */
    @kotlin.concurrent.Volatile
    var conflictAuthorNames: ConflictAuthorNames = ConflictAuthorNames.NONE

    /**
     * docs/rtc-r5.md §3.2: the epoch reset's switch and thresholds ([configuredReseedSettings]: `HIKI_RTC_RESEED…`).
     * Tests and the simulation set their own.
     */
    @kotlin.concurrent.Volatile
    var reseedSettings: ReseedSettings = configuredReseedSettings

    /**
     * The pages some socket has open now (page ids), which the soft reset leaves alone (§3.2: an open page holds live
     * replicas of the old ids). Set by the server when the workspace opens; none by default.
     */
    @kotlin.concurrent.Volatile
    var openPageIds: () -> Set<String> = { emptySet() }

    /** What the reset did since the start (§4.3). */
    private class EpochCounters {
        val soft = AtomicLong(0)
        val hard = AtomicLong(0)
        val translated = AtomicLong(0)
        val fallbacks = AtomicLong(0)
    }

    private val epochCounters = EpochCounters()

    /**
     * The principal (and session, for a link guest's typed name) of each device that pushed since the server started,
     * the writer's thread only: who wrote a block's or value's text, for conflict copy labels. Bounded; a device
     * missing here is looked up in the log ([authorKeyOfDevice]).
     */
    private val deviceAuthors = LinkedHashMap<DeviceId, Pair<String, String?>>()

    /**
     * How many commits held a purge (`page.purge`) since the server started: a storage quota's measurement taken before
     * the latest one is stale (the purge freed pages), see `StorageQuotas`.
     */
    val purgesCommitted: Long get() = purgeCommits.load()

    private val writer: Job = scope.launch(writerContext) { runWriter() }

    /**
     * The conversion of boards from before OPS 18 (ui-databases.md "Migration (production)"): queued as the writer's
     * first request, so it runs before any push; completes with the number of changes it wrote (0: nothing left).
     */
    private val boardAdoption = WriterRequest.AdoptBoards()

    /** Completes once the start-up conversion of legacy boards has run (tests, diagnostics). */
    internal suspend fun awaitBoardAdoption(): Int = boardAdoption.result.await()

    init {
        send(boardAdoption)
        // If the writer stops (shutdown or a bug), nobody may wait forever for a commit.
        writer.invokeOnCompletion { cause ->
            requests.close()
            val failure = cause ?: IllegalStateException("The sync service is closed")
            while (true) requests.tryReceive().getOrNull()?.fail(failure) ?: break
        }
    }

    /**
     * Processes [operations] of [principalKey]'s device in order (§6.2): one result each; a rejection does not stop the
     * rest. Each operation is authorized change by change at its place in the order (A19): a change that needs a page,
     * type or saved view the principal can't see is refused `notFound`, one it can see but not edit `readOnly`, both
     * without detail; apply's own reasons reach a principal who isn't complete only as `notPossible` (A19 (35)).
     */
    suspend fun push(
        operations: List<Operation>,
        principalKey: String = LOCAL_OWNER_PRINCIPAL,
        originSocketId: Long? = null,
        /** The pushing session, if any: a link guest's conflict copies carry the name typed there (G-SH4). */
        sessionId: String? = null,
    ): List<PushResult> {
        // A move freezes its pages (move-across-workspaces.md §2.4): a push touching them waits until the move is over,
        // so it lands before the export or after the commit, never in between. Check and send are atomic with the
        // freeze's barrier; the writer still answers `moving` for anything that slips past (a block created meanwhile).
        val deadline = clock.now().toEpochMilliseconds() + FREEZE_WAIT_MILLIS
        while (true) {
            val generation = unfreezes.value
            val request = freezeGate.withLock {
                if (frozen.isNotEmpty() && clock.now().toEpochMilliseconds() < deadline && touchesFrozen(operations)) null
                else WriterRequest.Push(operations, principalKey, originSocketId, sessionId = sessionId).also(::send)
            }
            if (request != null) return request.results.await()
            withTimeoutOrNull(FREEZE_WAIT_MILLIS) { unfreezes.first { it != generation } }
        }
    }

    /**
     * Pushes [operations] as the server itself (no principal, no footprint: the system principal), for the server's own
     * writers that must name other people as authors: the comments a move across workspaces brings along
     * (docs/comments.md §4.2). Never reachable from a request: callers are server code.
     */
    internal suspend fun pushAsSystem(operations: List<Operation>): List<PushResult> {
        val request = WriterRequest.Push(operations, SYSTEM_PRINCIPAL, system = true)
        send(request)
        return request.results.await()
    }

    // ---- Moves across workspaces (docs/move-across-workspaces.md) ----

    /** Pages frozen by a running move, each with the move's devices (whose pushes may still touch them). */
    @kotlin.concurrent.Volatile
    private var frozen: Map<io.hiki.core.model.PageId, Set<DeviceId>> = emptyMap()
    private val freezeGate = Mutex()
    private val unfreezes = MutableStateFlow(0L)

    private suspend fun touchesFrozen(operations: List<Operation>): Boolean {
        val snapshot = frozen
        if (snapshot.isEmpty()) return false
        return withContext(readerDispatcher) {
            val view = io.hiki.core.operations.ReaderFootprintView(SqlStateView(executor))
            operations.any { operation -> frozenPagesOf(operation, view, snapshot).isNotEmpty() }
        }
    }

    /** The frozen pages [operation] needs (from its footprint) that its device isn't allowed to touch. */
    private suspend fun frozenPagesOf(
        operation: Operation,
        view: io.hiki.core.operations.FootprintView,
        snapshot: Map<io.hiki.core.model.PageId, Set<DeviceId>>,
    ): Set<io.hiki.core.model.PageId> {
        val touched = LinkedHashSet<io.hiki.core.model.PageId>()
        for (change in operation.changes) {
            val footprint = runCatching { change.footprint(view) }.getOrNull() ?: continue
            for (need in footprint.needs) {
                val pageId = when (need) {
                    is io.hiki.core.operations.Need.Page -> need.pageId
                    is io.hiki.core.operations.Need.PageValues -> need.pageId
                    is io.hiki.core.operations.Need.PageShape -> need.pageId
                    else -> null
                } ?: continue
                val allowed = snapshot[pageId] ?: continue
                if (operation.deviceId !in allowed) touched += pageId
            }
        }
        return touched
    }

    /**
     * Freezes [pageIds] for a move whose own operations come from [moveDevices]: other pushes touching them wait (and
     * access commands on them, [awaitUnfrozen]); returns once every push sent before is applied, so a read after this
     * sees the pages' last state.
     */
    suspend fun freezePages(pageIds: Collection<io.hiki.core.model.PageId>, moveDevices: Set<DeviceId>) {
        freezeGate.withLock {
            frozen = frozen + pageIds.associateWith { moveDevices }
            runOnWriter { }
        }
    }

    /** Lifts the freeze of [pageIds]: waiting pushes go on (to the source's `moved` answer if the pages left). */
    suspend fun unfreezePages(pageIds: Collection<io.hiki.core.model.PageId>) {
        freezeGate.withLock { frozen = frozen - pageIds.toSet() }
        unfreezes.value = unfreezes.value + 1
    }

    /** Waits (bounded) until none of [pageIds] is frozen: access commands on moving pages wait like pushes. */
    private suspend fun awaitUnfrozen(pageIds: Collection<io.hiki.core.model.PageId>) {
        val deadline = clock.now().toEpochMilliseconds() + FREEZE_WAIT_MILLIS
        while (pageIds.any { it in frozen } && clock.now().toEpochMilliseconds() < deadline) {
            val generation = unfreezes.value
            if (pageIds.none { it in frozen }) return
            withTimeoutOrNull(FREEZE_WAIT_MILLIS) { unfreezes.first { it != generation } }
        }
    }

    /** Runs [block] on the writer thread in its own transaction, between other requests (moves' bookkeeping). */
    suspend fun <Result> runOnWriter(block: (DriverSqlExecutor) -> Result): Result {
        val request = WriterRequest.Task { block(executor) }
        send(request)
        @Suppress("UNCHECKED_CAST")
        return request.result.await() as Result
    }

    /** Runs [block] on a reader (the uploaded files' reads, `files.FileStore`); it must not write. */
    suspend fun <Result> runOnReader(block: (DriverSqlExecutor) -> Result): Result = withContext(readerDispatcher) { block(executor) }

    private val fileReferenceCache = io.hiki.server.files.FileReferenceCache()

    /** Which files the blocks and iterations name now (docs/files.md §4), read at most once per commit. */
    internal suspend fun fileReferences(): io.hiki.server.files.FileReferenceIndex =
        fileReferenceCache.at(snapshots.value.sequence) { runOnReader { executor -> io.hiki.server.files.FileReferenceIndex.load(executor) } }

    /** Reads [roots] and their subtrees on a reader (core `exportSubtrees`). */
    suspend fun exportSubtrees(roots: List<io.hiki.core.model.PageId>): io.hiki.core.move.MoveExport =
        withContext(readerDispatcher) { io.hiki.core.move.exportSubtrees(SqlStateView(executor), roots) }

    /** The definitions of [propertyIds] (live or not), on a reader. */
    suspend fun propertyDefinitions(propertyIds: Collection<io.hiki.core.model.PropertyId>): Map<io.hiki.core.model.PropertyId, io.hiki.core.model.PropertyDefinition> =
        withContext(readerDispatcher) {
            val view = SqlStateView(executor)
            propertyIds.distinct().mapNotNull { id -> view.property(id)?.let { id to it } }.toMap()
        }

    /** Which of [pageIds] and [blockIds] already exist here (trashed included): a move's id clashes (decision 1). */
    suspend fun existingIds(
        pageIds: Collection<io.hiki.core.model.PageId>,
        blockIds: Collection<BlockId>,
    ): Pair<Set<io.hiki.core.model.PageId>, Set<BlockId>> = withContext(readerDispatcher) {
        val view = SqlStateView(executor)
        pageIds.filter { view.page(it) != null }.toSet() to blockIds.filter { view.block(it) != null }.toSet()
    }

    /** The positions of [parentId]'s live children in order (a move's root positions), on a reader. */
    suspend fun childPositions(parentId: io.hiki.core.model.PageId?): List<Pair<io.hiki.core.model.PageId, io.hiki.core.ordering.FractionalIndex>> =
        withContext(readerDispatcher) {
            SqlStateView(executor).childPages(parentId).filter { it.descriptionOf == null }.sortedBy { it.position }.map { it.id to it.position }
        }

    /**
     * Every live page of the tree (not trashed, no trashed ancestor, no description pages) in tree order: parents before
     * children, siblings by position. A move's destination list; the caller filters by visibility.
     */
    suspend fun liveTreeOrder(): List<io.hiki.core.model.Page> = withContext(readerDispatcher) {
        val view = SqlStateView(executor)
        val pages = ArrayList<io.hiki.core.model.Page>()
        suspend fun walk(parentId: io.hiki.core.model.PageId?, depth: Int) {
            if (depth > io.hiki.core.operations.OperationLimits.MAX_TREE_DEPTH) return
            for (page in view.childPages(parentId).sortedBy { it.position }) {
                if (page.deleted || page.descriptionOf != null) continue
                pages += page
                walk(page.id, depth + 1)
            }
        }
        walk(null, 0)
        pages
    }

    /** The `n:tags` of [pageIds] (plain text, in their order), on a reader; pages without tags are absent. */
    suspend fun pageTags(pageIds: Collection<io.hiki.core.model.PageId>): Map<io.hiki.core.model.PageId, List<String>> = withContext(readerDispatcher) {
        val view = SqlStateView(executor)
        pageIds.mapNotNull { pageId ->
            val tags = view.valuesOfPage(pageId)
                .filter { row -> !row.deleted && (row.path.segments.firstOrNull() as? io.hiki.core.model.PathSegment.Name)?.name == "tags" && row.path.depth == 2 }
                .sortedBy { it.position }
                .mapNotNull { (it.value as? io.hiki.core.model.PropertyValue.Tag)?.tag ?: (it.value as? io.hiki.core.model.PropertyValue.Text)?.text }
            if (tags.isEmpty()) null else pageId to tags
        }.toMap()
    }

    /**
     * The pages of [request]'s replica (its acknowledged page scopes) that moved out of this workspace and are gone
     * here: page id → target workspace (§2.5). Empty for a full diff (nothing to remove). One cheap read, no lock; the
     * feed itself decides which removals it sends.
     */
    suspend fun movedOutHeld(request: FeedRequest): Map<String, String> = withContext(readerDispatcher) {
        val presented = openCursor(request) ?: return@withContext emptyMap()
        // Almost always: nothing ever moved out of this workspace (or it was pruned), and nothing more is read.
        if (executor.queryBlocking(MoveSchema.ANY_MOVED_OUT) { it.long(0) }.single() == 0L) return@withContext emptyMap()
        val stored = loadReplica(presented.replicaId)
            ?.takeIf { it.principalKey == request.principalKey && it.deviceId == request.deviceId.value } ?: return@withContext emptyMap()
        val pages = feedBasis(presented, stored).acknowledged.filter { it.kind == FeedScopeKind.Page }.map { it.id }
        if (pages.isEmpty()) return@withContext emptyMap()
        val tree = snapshots.value.tree
        executor.queryBlocking(
            MoveSchema.SELECT_MOVED_OUT_OF,
            listOf(SqlValue.Text(JsonArray(pages.map { JsonPrimitive(it) }).toString())),
        ) { it.text(0) to it.text(1) }
            .filter { (pageId, _) -> !tree.exists(io.hiki.core.model.PageId(pageId)) }
            .toMap()
    }

    /** Where [pageId] went if it moved out of this workspace in the last 90 days: (target workspace id, when). */
    suspend fun movedOut(pageId: io.hiki.core.model.PageId): Pair<String, Long>? = withContext(readerDispatcher) {
        executor.queryBlocking(MoveSchema.SELECT_MOVED_OUT, listOf(SqlValue.Text(pageId.value))) { it.text(0) to it.long(1) }.firstOrNull()
    }

    /**
     * Turns "Agents allowed" (move-across-workspaces.md decision 4) on or off for [actorKey], a workspace Admin; refused
     * [io.hiki.core.access.CommandRefusalReason.NeedsWorkspaceAdmin] for anyone else. Publishes a new snapshot: agents'
     * visibility changes at once (their feeds purge or backfill).
     */
    suspend fun setAgentsAllowed(actorKey: String, allowed: Boolean): AccessCommandResult {
        val request = WriterRequest.Task {
            val facts = principals.factsOf(actorKey, accessIndex.access, accessIndex.settings)
            if (!AccessPolicy(facts, accessIndex).canAdministerWorkspace) {
                AccessCommandResult.Refused(io.hiki.core.access.CommandRefusalReason.NeedsWorkspaceAdmin)
            } else {
                executor.executeBlocking(AccessSchema.UPSERT_SETTING, listOf(SqlValue.Text(AccessSchema.AGENTS_ALLOWED), SqlValue.Text(allowed.toString())))
                accessIndex.applySettings(accessIndex.settings.copy(agentsAllowed = allowed))
                AccessCommandResult.Applied
            }
        }
        send(request)
        return request.result.await() as AccessCommandResult
    }

    /**
     * Applies an access command (docs/accounts.md A13: grant, change, restrict or revoke an entry; a type grant; a member
     * and role) for [actorKey], authorized with `AccessPolicy.authorize` against the current access state. The writer
     * applies it between operations in the total order, records it in `access_log`, publishes the new access snapshot
     * and nudges exactly the replicas whose visible scopes or levels changed (A21); their next feed backfills what they
     * gained and purges what they lost. Never queued offline, never rebased: it takes effect now or is refused.
     *
     * Example (tests and the local-mode debug API; M8.4–M8.6 serve it through the share dialog's JSON API):
     * ```
     * when (val result = service.applyAccessCommand("u:local", AccessCommand.SetEntry(page, Subject.User(UserId("ana")), AccessLevel.Edit))) {
     *     AccessCommandResult.Applied -> …                       // Ana's devices are nudged; their next feed brings the page
     *     is AccessCommandResult.Refused -> show(result.reason)  // e.g. NeedsFullAccess; NotVisible reads "not found"
     * }
     * ```
     */
    suspend fun applyAccessCommand(actorKey: String, command: AccessCommand, preAuthorized: Boolean = false): AccessCommandResult {
        if (command is AccessCommand.SetEntry && !preAuthorized) awaitUnfrozen(listOf(command.pageId))
        val request = WriterRequest.Access(actorKey, command, preAuthorized)
        send(request)
        return request.result.await()
    }

    /**
     * Applies [commands] **as one** (ui-share.md gap G-SH3, "Keep my access": `SetEntry(page, User(me), Full)` then the
     * restriction): each is authorized against the access state after the ones before it, all are written in one
     * transaction and one snapshot is published; the first refusal refuses the whole batch and nothing is applied, so
     * no device ever sees the state between them. One command is exactly [applyAccessCommand].
     *
     * Example: `service.applyAccessCommands("u:jan", listOf(SetEntry(page, User(jan), Full), SetEntry(page, WorkspaceMembers, None)))`.
     */
    suspend fun applyAccessCommands(actorKey: String, commands: List<AccessCommand>): AccessCommandResult {
        if (commands.size == 1) return applyAccessCommand(actorKey, commands.single())
        awaitUnfrozen(commands.filterIsInstance<AccessCommand.SetEntry>().map { it.pageId })
        val request = WriterRequest.AccessBatch(actorKey, commands)
        send(request)
        return request.result.await()
    }

    /**
     * Who wrote the explicit entry of [subject] on [pageId] and when (ui-share.md gap G-SH2: "Shared with Ben on
     * Projects by Jan, 3 October"): the actor's principal key (`u:<id>`) and the time, read from `access_entries` on a
     * reader; null if there is no such entry. The caller decides who may know it.
     */
    suspend fun entryProvenance(pageId: io.hiki.core.model.PageId, subject: io.hiki.core.access.Subject): Pair<String?, Long>? = withContext(readerDispatcher) {
        executor.queryBlocking(
            "SELECT set_by, set_at FROM access_entries WHERE page_id = ? AND subject_kind = ? AND subject_id = ?",
            listOf(SqlValue.Text(pageId.value), SqlValue.Text(SubjectColumns.kind(subject)), SqlValue.Text(SubjectColumns.id(subject))),
        ) { (if (it.isNull(0)) null else it.text(0)) to it.long(1) }.firstOrNull()
    }

    /**
     * The title and trash state of [pageIds] that exist (purged ones are absent), read on a reader: the link gate's
     * "target trashed" check (A24 "Lifetime") and the preview title of an Anyone link (A25 proposed (48)). Titles never
     * go to a principal through this; callers decide.
     */
    suspend fun pageFacts(pageIds: Collection<io.hiki.core.model.PageId>): Map<io.hiki.core.model.PageId, Pair<String, Boolean>> = withContext(readerDispatcher) {
        val view = io.hiki.core.sql.SqlStateView(executor)
        pageIds.distinct().mapNotNull { pageId -> view.page(pageId)?.let { page -> pageId to (page.title to page.deleted) } }.toMap()
    }

    /**
     * The Inbox's facts about [pageIds] that exist (purged ones are absent), read on a reader
     * (notifications-api.md §5): the title, whether the page or an ancestor is in the trash, and its ancestors (root
     * first) with their titles. Titles never go to a principal through this; the inbox checks visibility first.
     */
    suspend fun inboxPageFacts(pageIds: Collection<io.hiki.core.model.PageId>): Map<io.hiki.core.model.PageId, InboxPageFacts> = withContext(readerDispatcher) {
        val view = io.hiki.core.sql.SqlStateView(executor)
        pageIds.distinct().mapNotNull { pageId ->
            val page = view.page(pageId) ?: return@mapNotNull null
            val ancestors = ArrayList<Pair<io.hiki.core.model.PageId, String>>()
            var trashed = page.deleted
            var parentId = page.parentId
            while (parentId != null && ancestors.size <= io.hiki.core.operations.OperationLimits.MAX_TREE_DEPTH) {
                val parent = view.page(parentId) ?: break
                trashed = trashed || parent.deleted
                ancestors.add(0, parent.id to parent.title)
                parentId = parent.parentId
            }
            pageId to InboxPageFacts(page.title, trashed, ancestors)
        }.toMap()
    }

    /**
     * The names of live [typeIds] (deleted and unknown ones are absent), read on a reader: the share dialogs' type rows
     * and schema note. The caller decides who may know them (types the caller's schema closure holds).
     */
    suspend fun typeNames(typeIds: Collection<io.hiki.core.model.TypeId>): Map<io.hiki.core.model.TypeId, String> = withContext(readerDispatcher) {
        val view = io.hiki.core.sql.SqlStateView(executor)
        typeIds.distinct().mapNotNull { typeId -> view.type(typeId)?.takeIf { !it.deleted }?.let { typeId to it.name } }.toMap()
    }

    /**
     * Re-evaluates every principal against the current access state after something outside this file changed who
     * they are (docs/accounts.md A11 `OrgRolesChanged`: an organization role, a removed organization member): the
     * writer publishes a fresh access snapshot between operations, so visibility caches start over, devices whose
     * visibility changed are nudged (their next feed backfills or purges) and sockets re-check their subscriptions.
     * Returns once the snapshot is published.
     */
    suspend fun refreshPrincipals() {
        val request = WriterRequest.RefreshPrincipals()
        send(request)
        request.done.await()
    }

    /**
     * The template bundle of [typeIds] (docs/accounts.md A26): the live definitions of those types and their properties,
     * read from this workspace's file on a reader. The caller decided who may have it (the template share's audience);
     * types outside [typeIds] never appear in it.
     */
    suspend fun templateBundle(
        typeIds: Collection<io.hiki.core.model.TypeId>,
        description: Boolean = false,
        savedViews: Boolean = false,
        savedViewVisible: (io.hiki.core.databases.SavedViewId) -> Boolean = { true },
    ): io.hiki.core.properties.TemplateBundle? = withContext(readerDispatcher) {
        val view = SqlStateView(executor)
        val extras = io.hiki.core.properties.TemplateExtras(
            description = description,
            schema = if (savedViews) liveRegistry(view) else null,
            savedViews = if (savedViews) view.allSavedViews().filter { savedViewVisible(it.id) } else emptyList(),
        )
        io.hiki.core.properties.buildTemplateBundle(view, typeIds, extras)
    }

    /** [typeId]'s saved views (those [savedViewVisible]) with the [dependencies] each needs to travel in a template (core `templateSavedViewNeeds`). */
    suspend fun templateSavedViewNeeds(
        typeId: io.hiki.core.model.TypeId,
        dependencies: Collection<io.hiki.core.model.TypeId>,
        savedViewVisible: (io.hiki.core.databases.SavedViewId) -> Boolean,
    ): List<io.hiki.core.properties.TemplateSavedViewNeeds> = withContext(readerDispatcher) {
        val view = SqlStateView(executor)
        io.hiki.core.properties.templateSavedViewNeeds(view, liveRegistry(view), view.allSavedViews().filter { savedViewVisible(it.id) }, typeId, dependencies)
    }

    private suspend fun liveRegistry(view: SqlStateView): io.hiki.core.properties.TypeRegistry =
        io.hiki.core.properties.TypeRegistry(view.allTypes().filter { !it.deleted }, view.allProperties().filter { !it.deleted })

    /** The other live types [typeId]'s properties use, with the first property using each (core `templateDependencies`). */
    suspend fun templateDependencies(typeId: io.hiki.core.model.TypeId): Map<io.hiki.core.model.TypeId, String> =
        withContext(readerDispatcher) { io.hiki.core.properties.templateDependencies(SqlStateView(executor), typeId) }

    /** The names of the live types of this workspace (an import's name collisions, "Book 2"). */
    suspend fun liveTypeNames(): Set<String> = typeNames(accessSnapshot.tree.typeIds()).values.toSet()

    /** The live types and properties of this workspace (a move's view mapping, move-across-workspaces.md §3.2). */
    suspend fun liveSchema(): io.hiki.core.properties.TypeRegistry = withContext(readerDispatcher) { liveRegistry(SqlStateView(executor)) }

    /** Every saved view row of this workspace, deleted ones included, by id. The caller filters what the mover may see. */
    suspend fun savedViewRows(): Map<io.hiki.core.databases.SavedViewId, io.hiki.core.model.SavedView> =
        withContext(readerDispatcher) { SqlStateView(executor).allSavedViews().associateBy { it.id } }

    /**
     * The pages whose live database blocks show each of [savedViewIds] (live slots; pages not deleted), read on a reader:
     * a move's "and 2 other pages". Blocks are found by the id in their text, then parsed.
     */
    suspend fun savedViewPages(savedViewIds: Collection<io.hiki.core.databases.SavedViewId>): Map<io.hiki.core.databases.SavedViewId, Set<io.hiki.core.model.PageId>> =
        withContext(readerDispatcher) {
            val view = SqlStateView(executor)
            savedViewIds.distinct().associateWith { savedViewId ->
                executor.query(
                    "SELECT ${io.hiki.core.sql.RowSql.BLOCK_COLUMNS} FROM blocks WHERE deleted = 0 AND instr(text, ?) > 0",
                    listOf(SqlValue.Text(savedViewId.value)),
                    readRow = io.hiki.core.sql.RowSql::readBlock,
                ).filter { block ->
                    val config = if (io.hiki.core.databases.isDatabaseBlockText(block.text)) io.hiki.core.databases.parseDatabaseBlock(block.text) else null
                    config != null && savedViewId in io.hiki.core.databases.savedViewRefs(config) && view.page(block.pageId)?.deleted == false
                }.mapTo(LinkedHashSet()) { it.pageId }
            }
        }

    /**
     * Watches for feed notifications of [principalKey] (A18 "Notifications"): the subscription's `awaitNudge` returns
     * when a commit or an access command changed something this principal can see, or what it can see. Close it when
     * the socket closes.
     */
    internal fun subscribeNudges(principalKey: String, socketId: Long? = null): FeedNotifier.Subscription = notifier.subscribe(principalKey, socketId)

    /**
     * RTC R3 (docs/rtc.md §4.1): the live relay, called by the writer after each commit (see [LiveRelayHook]); null
     * relays nothing. Set by the server when the workspace opens.
     */
    @kotlin.concurrent.Volatile
    var liveRelay: LiveRelayHook? = null

    /**
     * The comments side's notification producer (docs/notifications-api.md §1), set by the server once the inbox's
     * notifier exists; null: nothing is produced. Candidates are planned in the commit's transaction and delivered after
     * it, outside the writer.
     */
    var commentNotifications: io.hiki.server.comments.CommentNotifications? = null

    /** The current commit's planned notifications (writer thread only; dropped if the commit fails). */
    private val plannedNotifications = ArrayList<io.hiki.server.comments.PlannedNotification>()

    /** The access snapshot readers use now (tests, diagnostics). */
    internal val accessSnapshot: AccessSnapshot get() = snapshots.value

    /**
     * Every published access snapshot (after commits that changed what resolution reads, and after access commands):
     * the multiplexed socket re-checks its page subscriptions on each one (A21, A27), so a revoke drops them at once.
     */
    internal val accessSnapshots: StateFlow<AccessSnapshot> get() = snapshots

    /** What [principalKey] may see now (tests, the debug API): its scopes and levels at the current snapshot. */
    fun visibilityOf(principalKey: String): FeedVisibility = visibilities.visibilityOf(snapshots.value, principalKey)

    /**
     * Would [command] by [principalKey] be authorized against the current snapshot (`AccessPolicy.authorize`)? Null if
     * yes, else the reason. A pre-check for routes that add their own refusal after it (an organization's
     * `allowGuests`), so a caller who may not share the page never learns about anything else first.
     */
    fun authorizeAccessCommand(principalKey: String, command: AccessCommand): io.hiki.core.access.CommandRefusalReason? {
        val tree = snapshots.value.tree
        val verdict = AccessPolicy(principals.factsOf(principalKey, tree.access, tree.settings), tree).authorize(command)
        return (verdict as? CommandVerdict.Refused)?.reason ?: principals.capRefusalOf(command)
    }

    /**
     * Streams the row feed for [request] (A18) as NDJSON chunks to [sink]: the access header, removals, every row the
     * replica lacks, the end line with the next cursor. One SQL statement reads everything (one consistent state);
     * rows are never collected in memory. The replica's bookkeeping (a new replica, the next CVR generation) is
     * committed by the writer before the end line is written, so a client never holds a cursor the server can't
     * resolve. [sink] runs on a reader thread and may block (back pressure); throwing aborts (no end line).
     *
     * Feeds of one replica run one at a time.
     */
    suspend fun streamFeed(request: FeedRequest, sink: (ByteArray) -> Unit) {
        val presented = openCursor(request)
        if (presented == null && !request.cursor.isNullOrEmpty()) counters.cursorsRefused.addAndFetch(1)
        val replicaId = presented?.replicaId ?: newUuidV7()
        replicaLock(replicaId).withLock {
            try {
                withContext(readerDispatcher) { streamFeedLocked(request, presented, sink) }
            } catch (failure: Throwable) {
                counters.feedsAborted.addAndFetch(1)
                throw failure
            }
        }
    }

    /**
     * The replica [request] continues, or null when it would be a full diff (no cursor, or one that doesn't open or
     * names another principal, device or a forgotten replica: [streamFeed] then sends the whole state). The DoS limits
     * (A35) count the two kinds apart before the answer starts; one cheap read, no lock.
     */
    /**
     * [request]'s cursor, or null when it doesn't open, or when it was issued to a client that got no comments
     * ([FeedRequest.withComments]) and this request takes them: that replica must receive the whole state again.
     */
    private fun openCursor(request: FeedRequest): FeedCursor? =
        cursors.open(request.cursor)?.takeUnless {
            (it.withoutComments && request.withComments) || (it.withoutTitleStates && request.withTitleStates) ||
                (it.withoutCanvas && request.withCanvas) || (it.withoutIterations && request.withIterations)
        }

    suspend fun continuedReplica(request: FeedRequest): String? {
        val presented = openCursor(request) ?: return null
        val stored = withContext(readerDispatcher) { loadReplica(presented.replicaId) } ?: return null
        return stored.id.takeIf { stored.principalKey == request.principalKey && stored.deviceId == request.deviceId.value }
    }

    /**
     * Bytes the workspace's database holds (A35's storage quota): its pages minus the free list, so deleted content
     * counts as freed before any `VACUUM`. One cheap read of SQLite's own counters.
     */
    suspend fun storedBytes(): Long = withContext(readerDispatcher) {
        executor.queryBlocking(
            "SELECT (page_count - freelist_count) * page_size FROM pragma_page_count(), pragma_freelist_count(), pragma_page_size()",
        ) { row -> row.long(0) }.single()
    }

    private suspend fun streamFeedLocked(request: FeedRequest, presented: FeedCursor?, sink: (ByteArray) -> Unit) {
        val stored = presented?.let { loadReplica(it.replicaId) }
            ?.takeIf { it.principalKey == request.principalKey && it.deviceId == request.deviceId.value }
        if (presented != null && stored == null) counters.cursorsRefused.addAndFetch(1)
        val basis = feedBasis(presented, stored)
        var feedWriter: FeedWriter? = null
        var attempts = 0
        // G28: the scopes come from the access snapshot published with the commit the statement reads; if another
        // commit or access command lands in between, nothing was sent yet: take the newer snapshot and read again.
        while (feedWriter == null) {
            attempts++
            val snapshot = snapshots.value
            val visibility = visibilities.visibilityOf(snapshot, request.principalKey)
            val gate = DeviceGate.forVisibility(request.principalKey, visibility)
            val now = visibility.scopes
            val filtered = !visibility.complete || forceFilteredFeeds
            val resend = io.hiki.core.sync.reprojectedPages(
                added = now - basis.acknowledged, removed = basis.acknowledged - now, kept = now intersect basis.acknowledged,
                parentOf = snapshot.tree::parent,
            )
            val attempt = FeedWriter(
                gate, workspaceId, replace = basis.replica == null, basis.acknowledged, basis.levels, basis.since,
                snapshot.sequence, snapshot.accessVersion, snapshot.tree::parent, sink, request.movedTargets,
                withComments = request.withComments,
                withIterations = request.withIterations,
            )
            val arguments = listOf(
                SqlValue.Text(scopesJson(basis.acknowledged)),
                SqlValue.Integer(basis.since),
                // S1: another principal's device reads as unknown (no last sequence, no rejections).
                SqlValue.Text(if (mayPushAs(request.deviceId, request.principalKey)) request.deviceId.value else ""),
                SqlValue.Integer(presented?.takeIf { stored != null }?.confirmedDeviceSequence ?: 0L),
                if (filtered) SqlValue.Text(scopesJson(now)) else SqlValue.Null,
                SqlValue.Text(JsonArray(resend.map { JsonPrimitive(it.entityId) }).toString()),
            )
            beforeFeedRead?.invoke()
            try {
                executor.forEachRow(RowFeedSchema.FEED_QUERY, arguments, attempt::writeRow)
                feedWriter = attempt
            } catch (stale: StaleAccessSnapshot) {
                counters.staleSnapshots.addAndFetch(1)
                if (attempts >= MAX_SNAPSHOT_ATTEMPTS) throw IllegalStateException("the access snapshot kept changing under the feed", stale)
                snapshots.first { it !== snapshot }
            }
        }
        val summary = checkNotNull(feedWriter).finish()
        val recording = WriterRequest.RecordFeed(
            replicaId = basis.replica?.id ?: newUuidV7(),
            isNew = basis.replica == null,
            principalKey = request.principalKey,
            deviceId = request.deviceId.value,
            presentedGeneration = basis.generation,
            plan = summary.plan,
            levels = summary.levels,
            levelsChanged = summary.levelsChanged,
            throughSequence = summary.throughSequence,
            rowCount = summary.rowCount,
            removalCount = summary.removalCount,
        )
        send(recording)
        val generation = recording.result.await()
        val cursor = cursors.seal(
            FeedCursor(
                recording.replicaId, generation, summary.throughSequence, summary.confirmedDeviceSequence,
                withoutComments = !request.withComments, withoutTitleStates = !request.withTitleStates, withoutCanvas = !request.withCanvas,
                withoutIterations = !request.withIterations,
            ),
        )
        feedWriter.writeEnd(
            FeedEnd(cursor, summary.confirmedDeviceSequence, summary.rejections, summary.rowCount, summary.removalCount, summary.levelCount),
        )
        counters.feedsServed.addAndFetch(1)
        if (basis.replica == null) counters.fullFeeds.addAndFetch(1)
        counters.feedRowsSent.addAndFetch(summary.rowCount)
        counters.feedRemovalsSent.addAndFetch(summary.removalCount)
    }

    /**
     * The [DeviceGate] every byte for [principalKey] passes, built from what it may see at the current access snapshot
     * (push responses: only its completeness matters there; feeds build theirs from the snapshot they read with).
     */
    fun gateFor(principalKey: String): DeviceGate = DeviceGate.forVisibility(principalKey, visibilityOf(principalKey))

    /**
     * Test seam (A35 suite 5, fast-path equivalence): when true, complete principals' feeds are filtered by their scope
     * list like everyone else's instead of reading the scopes from their anchors. The two must give byte-identical feeds.
     */
    internal var forceFilteredFeeds: Boolean = false

    /** What the feed is computed against (A18 step 2): the replica, its acknowledged scopes and levels, the cursor's sequence. */
    private class FeedBasis(
        val replica: StoredReplica?,
        val generation: Long,
        val acknowledged: Set<FeedScope>,
        val since: Long,
        val levels: Map<FeedScope, ScopeLevel?> = emptyMap(),
    )

    private fun feedBasis(presented: FeedCursor?, stored: StoredReplica?): FeedBasis {
        if (presented == null || stored == null) return FeedBasis(null, 0, emptySet(), 0)
        val generation = presented.generation
        val known = generation == stored.ackedGeneration || generation == stored.pendingGeneration
        // A generation the server no longer has (it cannot happen with the protocol; a defence): the acknowledged
        // scopes, every row again. Removals stay exact either way.
        val usedGeneration = if (known) generation else stored.ackedGeneration
        var since = if (known) presented.throughSequence else 0L
        // Departures after `since` were pruned (older than 90 days): resend every row of the kept scopes instead.
        if (since > 0 && since + 1 < departuresKeptFrom) {
            since = 0
            counters.staleCursors.addAndFetch(1)
        }
        val levels = loadScopes(stored.id, usedGeneration)
        return FeedBasis(stored, usedGeneration, levels.keys, since, levels)
    }

    /**
     * Sync health for the admin dashboard (see [SyncHealth]): one read of `replicas` and `devices` plus the in-memory
     * counters. Never the text storage metrics: they name blocks, and sync health is readable by every member of the
     * workspace (CanaryLeakTest); the admin panel reads [textStorage] itself.
     */
    suspend fun health(): SyncHealth = withContext(readerDispatcher) {
        val latest = queryLatestSequence()
        val replicas = executor.queryBlocking(
            "SELECT id, principal_key, device_id, mode, created_at, last_feed_at, last_through_sequence, " +
                "(SELECT COUNT(*) FROM replica_scopes s WHERE s.replica_id = r.id AND s.generation = COALESCE(r.pending_generation, r.acked_generation)), " +
                "last_feed_rows, last_feed_removals, feed_count FROM replicas r ORDER BY last_feed_at DESC",
        ) { row ->
            ReplicaHealth(
                replicaId = row.text(0),
                principalKey = row.text(1),
                deviceId = row.textOrNull(2),
                mode = row.text(3),
                createdAtMillis = row.long(4),
                lastFeedAtMillis = row.long(5),
                lastThroughSequence = row.long(6),
                lagOperations = (latest - row.long(6)).coerceAtLeast(0),
                scopeCount = row.long(7),
                lastFeedRows = row.long(8),
                lastFeedRemovals = row.long(9),
                feedCount = row.long(10),
            )
        }
        val pushTimes = lastPushAt.value
        val devices = executor.queryBlocking(
            "SELECT device_id, last_device_sequence, (SELECT COUNT(*) FROM rejected_operations r WHERE r.device_id = d.device_id) " +
                "FROM devices d ORDER BY device_id",
        ) { row -> DeviceHealth(row.text(0), row.long(1), row.long(2), pushTimes[row.text(0)]) }
        val rowCount = executor.queryBlocking("SELECT COUNT(*) FROM row_versions") { it.long(0) }.single()
        SyncHealth(
            workspaceId, latest, mutableCompactedBefore.value, rowCount, replicas, devices, counters.snapshot(),
            textLog = textLogJob.lastReport,
            epochs = executor.queryBlocking(EpochSchema.COUNT_EPOCHS) { it.long(0) to it.long(1) }.single().let { (rows, bytes) ->
                EpochResetMetrics(
                    reseedSettings.enabled, epochCounters.soft.load(), epochCounters.hard.load(), epochCounters.translated.load(),
                    epochCounters.fallbacks.load(), rows, bytes * 3 / 4, textMoveCounters.moves.load(), textMoveCounters.routed.load(),
                    executor.queryBlocking(TextMoveSchema.COUNT_MOVES) { it.long(0) }.single(),
                )
            },
        )
    }

    /**
     * What live text editing costs this workspace's storage (docs/rtc-r5.md §4.3, [TextStorageMetrics]): log rows and
     * sizes of text deltas vs. other operations, and the largest text states. One scan of the log; no content.
     */
    suspend fun textStorage(): TextStorageMetrics = withContext(readerDispatcher) { readTextStorage() }

    private fun readTextStorage(): TextStorageMetrics {
        // An operation counts as text when any of its changes is a `block.textDelta` or `page.titleDelta` (the change's JSON "kind").
        val log = executor.queryBlocking(
            "SELECT (instr(operation_json, '\"kind\":\"block.textDelta\"') + instr(operation_json, '\"kind\":\"page.titleDelta\"')) > 0, COUNT(*), COALESCE(SUM(length(operation_json)), 0) " +
                "FROM operations GROUP BY 1",
        ) { row -> Triple(row.long(0) != 0L, row.long(1), row.long(2)) }
        val text = log.firstOrNull { it.first }
        val other = log.firstOrNull { !it.first }
        // text_state is base64: 4 characters per 3 bytes (padding ignored, at most 2 bytes off).
        val totals = executor.queryBlocking(
            "SELECT COUNT(*), COALESCE(SUM(length(text_state)), 0) FROM blocks WHERE text_state IS NOT NULL",
        ) { row -> row.long(0) to row.long(1) * 3 / 4 }.single()
        val largest = executor.queryBlocking(
            "SELECT id, length(text_state), length(text), deleted FROM blocks WHERE text_state IS NOT NULL " +
                "ORDER BY length(text_state) DESC, id LIMIT ${TextStorageMetrics.LARGEST_STATES}",
        ) { row -> TextStateSize(row.text(0), row.long(1) * 3 / 4, row.long(2), row.long(3) != 0L) }
        return TextStorageMetrics(
            textOperations = text?.second ?: 0, textOperationBytes = text?.third ?: 0,
            otherOperations = other?.second ?: 0, otherOperationBytes = other?.third ?: 0,
            blocksWithState = totals.first, stateBytes = totals.second, largestStates = largest,
        )
    }

    /**
     * The confirmed operations after [afterSequence] (at most [limit]), oldest first: the server's own log, for tests,
     * diagnostics and the page history API to come (A22, G6). **Never served to clients as is** (A18: no client sees
     * other devices' operations, and no sequence leaves the server).
     */
    suspend fun operationLog(afterSequence: Long, limit: Int): List<ConfirmedOperation> = withContext(readerDispatcher) {
        executor.queryBlocking(
            "SELECT server_sequence, received_at, operation_json FROM operations WHERE server_sequence > ? ORDER BY server_sequence LIMIT ?",
            listOf(SqlValue.Integer(afterSequence), SqlValue.Integer(limit.toLong())),
        ) { row ->
            ConfirmedOperation(
                serverSequence = row.long(0),
                receivedAt = Instant.fromEpochMilliseconds(row.long(1)),
                operation = HikiJson.client.decodeFromString(Operation.serializer(), row.text(2)),
            )
        }
    }

    /** The server's last sequence (tests, diagnostics). */
    suspend fun latestSequence(): Long = withContext(readerDispatcher) { queryLatestSequence() }

    /**
     * M9.5 (the MCP endpoint): runs [block] on a reader connection over the workspace's current rows. The caller filters
     * by an access policy itself; nothing read here may reach a client unchecked.
     */
    internal suspend fun <Result> readState(block: suspend (SqlStateView, DriverSqlExecutor) -> Result): Result =
        withContext(readerDispatcher) { block(SqlStateView(executor), executor) }

    /** M9.5: the highest device sequence the writer has seen from [deviceId] (0: none), for a server-side author's next operation. */
    internal suspend fun lastDeviceSequence(deviceId: DeviceId): Long = withContext(readerDispatcher) {
        findDevice(deviceId)?.lastDeviceSequence ?: 0L
    }

    /**
     * M9.5: the sequence of the last write that touched page [pageId]'s own rows (the page row, its blocks, types, values
     * and preview choices, or a row that left it); 0 if none. Never sent as is (A18: no sequence leaves the server): the
     * MCP endpoint turns it into an opaque version.
     */
    internal suspend fun pageSequence(pageId: io.hiki.core.model.PageId): Long = withContext(readerDispatcher) {
        val scopeKind = SqlValue.Text(io.hiki.core.sync.FeedScopeKind.Page.storageName)
        val valuesKind = SqlValue.Text(io.hiki.core.sync.FeedScopeKind.PageValues.storageName)
        val id = SqlValue.Text(pageId.value)
        executor.queryBlocking(
            """SELECT MAX(COALESCE((SELECT changed_at FROM row_versions WHERE entity_kind = 'page' AND entity_id = ?), 0),
                      COALESCE((SELECT MAX(changed_at) FROM row_versions WHERE scope_kind IN (?, ?) AND scope_id = ?), 0),
                      COALESCE((SELECT MAX(at) FROM row_departures WHERE from_scope_kind IN (?, ?) AND from_scope_id = ?), 0))""",
            listOf(id, scopeKind, valuesKind, id, scopeKind, valuesKind, id),
        ) { it.long(0) }.firstOrNull() ?: 0L
    }

    /**
     * Who added each stored member and when (`access_members.added_by`, `added_at`), for the members screen (A9). The
     * roles themselves come from the access snapshot ([visibilityOf], `accessSnapshot`); this is only the bookkeeping.
     */
    suspend fun blockDetails(): List<WorkspaceBlockDetail> = withContext(readerDispatcher) {
        executor.queryBlocking(AccessSchema.SELECT_BLOCK_DETAILS) { row ->
            val by = row.text(1).takeIf { it.startsWith(LocalPrincipals.USER_PREFIX) }?.removePrefix(LocalPrincipals.USER_PREFIX)
            WorkspaceBlockDetail(io.hiki.core.access.UserId(row.text(0)), by?.let { io.hiki.core.access.UserId(it) }, row.long(2), if (row.isNull(3)) null else row.text(3))
        }
    }

    suspend fun memberDetails(): Map<String, MemberDetail> = withContext(readerDispatcher) {
        executor.queryBlocking("SELECT user_id, added_by, added_at FROM access_members") { row ->
            row.text(0) to MemberDetail(if (row.isNull(1)) null else row.text(1), row.long(2))
        }.toMap()
    }

    /**
     * Trims the log (§7) to the last [maxOperations] operations and to those younger than [maxAge], and raises
     * [compactedBefore]; prunes row departures older than [feedRetention] and replicas unused for [replicaRetention]
     * (A18). The latest operation is
     * always kept. Returns the new [compactedBefore].
     */
    suspend fun compact(
        maxOperations: Long = DEFAULT_MAX_LOG_OPERATIONS,
        maxAge: Duration = DEFAULT_MAX_LOG_AGE,
        feedRetention: Duration = DEFAULT_FEED_RETENTION,
        replicaRetention: Duration = DEFAULT_REPLICA_RETENTION,
        textRetention: TextLogRetention = configuredTextLogRetention,
    ): Long {
        val request = WriterRequest.Compact(maxOperations, maxAge, feedRetention, replicaRetention)
        send(request)
        val compacted = request.result.await()
        // R5.1: typing older than its retention (7 days), in batches between other writes; see [TextLogJob].
        textLogJob.run(textRetention)
        // R5.2: soft epoch resets of idle blocks and the archive's 90 days (docs/rtc-r5.md §3.2, §3.3).
        reseedIdleBlocks()
        return compacted
    }

    /** R5.1: one run of the text-log job alone (tests; [compact] runs it after every compaction). */
    internal suspend fun compactTextLog(retention: TextLogRetention): TextLogReport? = textLogJob.run(retention)

    private val textLogJob = TextLogJob(this, clock, log)

    private fun send(request: WriterRequest) {
        val sent = requests.trySend(request)
        if (sent.isFailure) throw IllegalStateException("The sync service is closed", sent.exceptionOrNull())
    }

    private suspend fun replicaLock(replicaId: String): Mutex =
        replicaLocksGuard.withLock {
            // Locks of replicas nobody holds are dropped when there are many (each is a few bytes).
            if (replicaLocks.size > MAX_IDLE_REPLICA_LOCKS) replicaLocks.entries.removeAll { !it.value.isLocked }
            replicaLocks.getOrPut(replicaId) { Mutex() }
        }

    private suspend fun runWriter() {
        val group = ArrayList<WriterRequest.Push>()
        var carried: WriterRequest? = null
        while (true) {
            val first = carried ?: requests.receiveCatching().getOrNull() ?: break
            carried = null
            when (first) {
                is WriterRequest.Compact -> runCompaction(first)
                is WriterRequest.RecordFeed -> runRecordFeed(first)
                is WriterRequest.Access -> runAccessCommand(first)
                is WriterRequest.AccessBatch -> runAccessBatch(first)
                is WriterRequest.RefreshPrincipals -> runRefreshPrincipals(first)
                is WriterRequest.AdoptBoards -> runBoardAdoption(first)
                is WriterRequest.Reseed -> runReseed(first)
                is WriterRequest.Task -> runTask(first)
                is WriterRequest.Push -> {
                    group += first
                    var operationCount = first.operations.size
                    while (operationCount < MAX_OPERATIONS_PER_COMMIT) {
                        val next = requests.tryReceive().getOrNull() ?: break
                        if (next !is WriterRequest.Push) {
                            carried = next
                            break
                        }
                        group += next
                        operationCount += next.operations.size
                    }
                    commit(group)
                    group.clear()
                }
            }
        }
    }

    /** Commits [group] in one transaction; if that fails, retries each push alone so one bad push fails alone. */
    private fun commit(group: List<WriterRequest.Push>) {
        val counter = SequenceCounter(lastWrittenSequence + 1)
        // Millisecond precision: page.delete writes it into deleted_at, and clients get rows with it.
        val receivedAt = Instant.fromEpochMilliseconds(clock.now().toEpochMilliseconds())
        val groupMark = accessIndex.mark()
        val touched = LinkedHashSet<FeedScope>()
        // RTC R3: the operations that may be relayed live, and the scopes everything else in the commit touched.
        val live = LiveCollector(collecting = liveRelay != null)
        plannedNotifications.clear()
        val results: List<List<PushResult>> = try {
            transacter.transactionWithResult {
                // The work is suspend (core's apply) but never suspends here: run it on this thread, in this transaction.
                runBlocking {
                    group.map { push ->
                        push.operations.map { operation ->
                            val operationTouched = LinkedHashSet<FeedScope>()
                            val result = processOperation(operation, push.principalKey, receivedAt, counter, operationTouched, live, push.originSocketId, push.system, push.sessionId)
                            touched += operationTouched
                            result
                        }
                    }
                }.also { recordSequenceTime(counter, receivedAt) }
            }
        } catch (failure: Exception) {
            accessIndex.rollbackTo(groupMark)
            purgedInCommit.clear()
            if (group.size == 1) group.single().results.completeExceptionally(failure)
            else group.forEach { push -> commit(listOf(push)) }
            return
        }
        accessIndex.commit()
        sequenceTimeRecorded(counter, receivedAt)
        if (group.any { push -> push.operations.any(Purge::purges) }) purgeCommits.addAndFetch(1)
        if (purgedInCommit.isNotEmpty()) {
            val purged = purgedInCommit.toList()
            purgedInCommit.clear()
            onPagesPurged?.let { callback -> scope.launch { callback(purged) } }
        }
        val wroteSomething = counter.nextSequence - 1 > lastWrittenSequence
        lastWrittenSequence = counter.nextSequence - 1
        if (wroteSomething) publishSnapshot(touched, live)
        for (push in group) for (operation in push.operations) rememberPush(operation.deviceId.value, receivedAt)
        group.forEachIndexed { index, push ->
            for (result in results[index]) {
                when (result) {
                    PushResult.Accepted -> counters.accepted.addAndFetch(1)
                    PushResult.Duplicate -> counters.duplicates.addAndFetch(1)
                    is PushResult.Rejected -> counters.rejected.addAndFetch(1)
                    is PushResult.OutOfOrder -> counters.outOfOrder.addAndFetch(1)
                }
            }
        }
        // Published only after the commit, so a notified client always finds the rows.
        if (wroteSomething) mutableCommits.value = mutableCommits.value + 1
        // Handed over (on the notifier's own scope) before the pushers resume: a pusher that hears "accepted" finds its
        // candidates already on their way, never racing the writer to them.
        if (plannedNotifications.isNotEmpty()) {
            commentNotifications?.deliver(workspaceId, plannedNotifications.toList()) { failure -> log("comment notifications failed: ${failure.message}") }
            plannedNotifications.clear()
        }
        group.forEachIndexed { index, push -> push.results.complete(results[index]) }
    }

    private suspend fun processOperation(
        received: Operation,
        principalKey: String,
        receivedAt: Instant,
        counter: SequenceCounter,
        touched: MutableSet<FeedScope>,
        live: LiveCollector? = null,
        originSocketId: Long? = null,
        system: Boolean = false,
        sessionId: String? = null,
    ): PushResult {
        if (received.deviceId == serverDeviceId) {
            return PushResult.Rejected(RejectionReason.Malformed, "deviceId is reserved for the server")
        }
        // Security review S1: a device belongs to the principal that first pushed with it. Device ids are visible to
        // other viewers (live operations, rows' text replicas), so another principal pushing with one is refused before
        // anything about the device is looked at, and its sequence does not move.
        if (!system && !mayPushAs(received.deviceId, principalKey)) {
            return PushResult.Rejected(RejectionReason.Malformed, FOREIGN_DEVICE)
        }
        val knownSequence = findOperationSequence(received.operationId)
        if (knownSequence == null) findRejection(received.operationId)?.let { return it }
        when (val classification = classifyPushedOperation(received, knownSequence, findDevice(received.deviceId))) {
            is PushClassification.Duplicate -> return PushResult.Duplicate
            is PushClassification.OutOfOrder -> return PushResult.OutOfOrder(classification.expectedDeviceSequence)
            PushClassification.New -> Unit
        }

        val view = SqlStateView(executor)
        // A page being moved (move-across-workspaces.md §2.4): retry later. Not stored and the device's sequence stays,
        // so the same operation is processed anew when it comes back.
        val frozenNow = frozen
        if (frozenNow.isNotEmpty() && frozenPagesOf(received, io.hiki.core.operations.ReaderFootprintView(view), frozenNow).isNotEmpty()) {
            return PushResult.Rejected(RejectionReason.Moving, "")
        }
        // docs/rtc-r5.md §3.2, §3.4: a write that would grow a block past 256 replicas resets it first; ids of an older
        // epoch are translated (the stored and applied operation is the translated one; the original is never relayed).
        // docs/rtc-r5.md §5.2: late deltas naming characters that moved to another block go where they went (before the
        // translation, which then handles a target reset since); a split whose character moved splits its holder.
        val moves = prepareMoves(received, view)
        val epochs = prepareEpochs(moves.operation, view, receivedAt, counter, touched)
        var operation = epochs.operation
        // The conflict rule (§6.5) looks at each edited block as it was before this operation.
        val overwritten = LinkedHashMap<BlockId, Block>()
        for (change in operation.changes) {
            if (change !is Change.BlockEditText || change.blockId in overwritten) continue
            val block = view.block(change.blockId) ?: continue
            if (detectTextConflict(block, change, operation.deviceId)) overwritten[change.blockId] = block
        }
        // docs/rtc.md §2.5: text typed into a block that is deleted by now gets a conflict copy (nothing silently lost).
        val typedIntoDeleted = LinkedHashSet<BlockId>()
        for (change in operation.changes) {
            if (change !is Change.BlockTextDelta || change.delta.inserts.isEmpty()) continue
            if (view.block(change.blockId)?.deleted == true) typedIntoDeleted += change.blockId
        }
        // docs/rtc-r5.md §5.1: a merge into a block deleted by now would put the merged text into the trash: a copy too.
        val mergedIntoDeleted = LinkedHashMap<BlockId, String>()
        for (change in operation.changes) {
            if (change !is Change.BlockMerge) continue
            val merged = view.block(change.blockId)?.takeIf { !it.deleted && it.text.isNotBlank() } ?: continue
            if (view.block(change.into)?.deleted == true) mergedIntoDeleted[change.into] = (mergedIntoDeleted[change.into] ?: "") + merged.text
        }
        // §2.5, the other order: a delete that carries what its deleter had seen copies the text it hadn't.
        val deletesWithSeen = LinkedHashMap<BlockId, Change.BlockDelete>()
        for (change in operation.changes) {
            if (change !is Change.BlockDelete || change.seen == null || change.blockId in deletesWithSeen) continue
            if (view.block(change.blockId)?.deleted == false) deletesWithSeen[change.blockId] = change
        }
        // The same for text property values (docs/properties.md §4.2).
        val overwrittenValues = LinkedHashMap<String, PropertyValueRow>()
        for (change in operation.changes) {
            if (change !is Change.ValueSet) continue
            // Where the write lands: a late write of a converted property's old kind goes into its subproperty (§1.9).
            val path = valueSetTarget(view, change)
            val key = PropertyValueRow.entityIdOf(change.pageId, path)
            if (key in overwrittenValues) continue
            val row = view.value(change.pageId, path) ?: continue
            if (detectValueConflict(row, change, operation.deviceId)) overwrittenValues[key] = row
        }

        val serverSequence = counter.nextSequence
        // A19: the principal at this point of the order, and its rights over the access state as it is now.
        val facts = principals.factsOf(principalKey, accessIndex.access, accessIndex.settings)
        val complete = isCompletePrincipal(facts, accessIndex)
        val operationMark = accessIndex.mark()
        fun newAuthorizer() = if (system) null else WriterAuthorizer(facts, accessIndex, executor::bulkMark, operation.operationId) { kind ->
            counters.footprintViolations.addAndFetch(1)
            log("footprintViolation($kind) in operation ${operation.operationId}")
        }
        var authorizer = newAuthorizer()
        // docs/rtc-r5.md §3.2 "Hard, inline": with resets on, a write past the state limit is applied and reset below.
        val movedRanges = ArrayList<io.hiki.core.operations.TextMoveRecord>()
        val context = ApplyContext.confirmed(serverSequence, receivedAt, allowsOverLimitText = reseedSettings.enabled, textMoves = { movedRanges += it })
        var applied = applyOperation(view, operation, context, authorizer)
        // docs/rtc-r5.md §5: with moves, a device's view of a block can hold ids the server placed elsewhere (a move it
        // made on a stale epoch, an undo restoring a block reset in the trash). An operation with a move, or one the
        // server already rewrote, never loses typed text for that: an insert naming an unknown origin is anchored at the
        // nearest known place, a delete of an unknown character is dropped (MoveSanitizing), and it applies again.
        var sanitized = false
        if (applied is ApplyResult.Rejected && (epochs.translated || moves.routed || operation.changes.any { it is Change.BlockSplit || it is Change.BlockMerge } || touchesMovedText(operation, applied))) {
            var attempts = 0
            while (applied is ApplyResult.Rejected && attempts++ < operation.changes.size) {
                // Crossed origins only on text that really moved (a move in the operation, one the server rewrote, moved
                // ids or a block in `text_moves`); anywhere else a crossed delta stays refused (R5.2, a buggy client).
                val moved = epochs.translated || moves.routed || operation.changes.any { it is Change.BlockSplit || it is Change.BlockMerge } ||
                    touchesMovedText(operation, applied, includeOwn = false)
                val fixed = sanitizedForMoves(view, operation, applied, serverSequence, receivedAt, allowCrossed = moved) ?: break
                accessIndex.rollbackTo(operationMark)
                movedRanges.clear()
                operation = fixed
                sanitized = true
                authorizer = newAuthorizer()
                applied = applyOperation(view, operation, context, authorizer)
            }
            if (sanitized) textMoveCounters.sanitized.addAndFetch(1)
        }
        when (val result = applied) {
            is ApplyResult.Rejected -> {
                accessIndex.rollbackTo(operationMark)
                val (reason, detail) = WriterAuthorizer.redact(result.reason, result.detail, complete)
                // The device's sequence still advances: its later operations must not wait for this one.
                insertRejection(operation, reason, detail, receivedAt)
                upsertDevice(operation.deviceId, operation.deviceSequence, ownerKey = principalKey.takeUnless { system })
                log("rejected operation ${operation.operationId} (${kindsOf(operation)}): ${reasonName(result.reason)}")
                return PushResult.Rejected(reason, detail)
            }
            is ApplyResult.Applied -> {
                writeRows(view, result.rowWrites, serverSequence, touched)
                // docs/iterations.md §7.2: a saved iteration is captured here, from the state every earlier operation left.
                completeIterations(view, result.rowWrites, serverSequence, receivedAt, io.hiki.core.access.AccessPolicy(facts, accessIndex), touched)
                archiveSeedMoves(result.rowWrites, serverSequence, receivedAt)
                recordTextMoves(moves.routedInserts + movedRanges, serverSequence, receivedAt)
                if (Purge.purges(operation)) purgeRows(view, Purge.purgedPageIds(operation), serverSequence, touched)
                insertOperation(serverSequence, operation, receivedAt, principalKey)
                upsertDevice(operation.deviceId, operation.deviceSequence, authorKey = principalKey, ownerKey = principalKey.takeUnless { system })
                if (!system) rememberDeviceAuthor(operation.deviceId, principalKey, sessionId)
                counter.nextSequence++
                authorizer?.let { recordBulkMarks(view, it.bulkMarks.toList()) }
                val typed = typedIntoDeleted.mapNotNull { blockId -> typedIntoDeletedBlock(view, blockId, operation) } +
                    epochs.fallbackCopies.mapNotNull { (blockId, text) -> view.block(blockId)?.copy(text = text, textState = null) }
                val unseen = deletesWithSeen.values.mapNotNull { change ->
                    val deleted = view.block(change.blockId)?.takeIf { it.deleted } ?: return@mapNotNull null
                    unseenTextCopyOf(deleted, change, operation.deviceId)?.let { copy -> copy to unseenTextAuthorsOf(deleted, change, operation.deviceId) }
                } + mergedIntoDeleted.mapNotNull { (into, text) ->
                    // Several people's text: no name (§2.5 "No guessing").
                    view.block(into)?.copy(text = text, textState = null)?.let { copy -> copy to listOf<DeviceId>() }
                }
                if (overwritten.isNotEmpty() || overwrittenValues.isNotEmpty() || typed.isNotEmpty() || unseen.isNotEmpty()) {
                    // docs/rtc.md §2.5 "Labels": each copy names who wrote the text inside it (asked only now: conflicts are rare).
                    val names = HashMap<DeviceId, String?>()
                    val nameOf: suspend (DeviceId) -> String? = { deviceId ->
                        if (deviceId in names) names[deviceId] else authorNameOfDevice(deviceId).also { names[deviceId] = it }
                    }
                    // Text typed into a deleted block is this operation's own; unseen text is its typists' (all named, or no name).
                    val textCopies = typed.map { copy -> copy to nameOf(operation.deviceId) } + unseen.map { (copy, devices) ->
                        val authorNames = devices.map { nameOf(it) }
                        copy to if (authorNames.isEmpty() || null in authorNames) null else authorNames.filterNotNull().distinct().joinToString(", ")
                    }
                    appendConflictCopies(overwritten.values, overwrittenValues.values, receivedAt, counter, touched, textCopies, nameOf)
                }
                appendRenameFollowUps(result.rowWrites, receivedAt, counter, touched)
                // OPS 20's group-sort rewrite first: the board conversion reads queries in the new meaning.
                if (ServerGroupSortRewrites.wroteOldGroupSort(result.rowWrites)) appendGroupSortRewrites(receivedAt, counter, touched)
                if (ServerBoardAdoptions.wroteLegacyBoard(result.rowWrites)) appendBoardAdoptions(receivedAt, counter, touched)
                // docs/comments.md §4.3: re-find text threads a split, merge, delete or text rewrite left unhealthy.
                appendCommentHealing(view, operation, result.rowWrites, receivedAt, counter, touched)
                // docs/links.md "Snapshot labels": a page-link label two devices refreshed at once, back to the one title.
                appendLinkSnapshotRepair(view, operation, result.rowWrites, receivedAt, counter, touched)
                // After the repair, so a reset seeds from the block's final text.
                // docs/rtc-r5.md §3.2: a block the write took past the hard limit is reset in the same commit.
                if (reseedSettings.enabled) appendHardResets(result.rowWrites, receivedAt, counter, touched)
                if (commentNotifications != null && !system) {
                    val actor = io.hiki.server.comments.CommentNotifications.actorOf(facts)
                    plannedNotifications += io.hiki.server.comments.CommentNotifications.plan(workspaceId, actor, result.rowWrites, view, receivedAt.toEpochMilliseconds())
                }
                // RTC R3 (A29): relayable when nothing else was appended for it and it touches only one page.
                if (live != null && live.collecting) {
                    val pageId = if (counter.nextSequence == serverSequence + 1 && authorizer != null) {
                        LiveRelayRule.pageOf(operation, authorizer.footprints, result.rowWrites, touched)
                    } else {
                        null
                    }
                    // A translated operation names ids live viewers don't have (docs/rtc-r5.md §3.4): the feed brings it.
                    // A routed one (docs/rtc-r5.md §5.2) differs from what its author's device holds: the same.
                    // An iteration is never relayed live (§7.2): its row reaches others captured, through the feed.
                    val savesIteration = operation.changes.any { it is Change.PageSaveIteration }
                    if (pageId != null && !epochs.translated && !moves.routed && !sanitized && !savesIteration) live.candidates += LiveCandidate(operation, pageId, originSocketId) else live.otherScopes += touched
                }
            }
        }
        return PushResult.Accepted
    }

    // ---- Block moves (docs/rtc-r5.md §5, R5.4) ----

    /** [operation] as it is applied and stored; [routed]: some of it went elsewhere than its author wrote. */
    private class MovesPrepared(
        val operation: Operation,
        val routed: Boolean,
        /** Inserts that went to another block than their author named, recorded in `text_moves` once committed. */
        val routedInserts: List<io.hiki.core.operations.TextMoveRecord> = emptyList(),
    )

    /**
     * Before [received] applies (§5.2): each `block.textDelta` naming characters that moved out of its block is routed
     * ([io.hiki.core.text.TextRouting]) to the blocks holding them now, as deltas of those blocks in the same operation;
     * a `block.split` whose `after` moved splits the block holding it, and its new block goes right after that block.
     * Only to blocks on the same page (a target moved to another page keeps the old behaviour: the text lands at the
     * tombstones). Counted in [TextMoveCounters].
     */
    private suspend fun prepareMoves(received: Operation, view: SqlStateView): MovesPrepared {
        if (received.changes.none { it is Change.BlockTextDelta || (it is Change.BlockSplit && it.after != null) }) return MovesPrepared(received, routed = false)
        val logs = HashMap<BlockId, io.hiki.core.text.TextMoveLog>()
        fun logOf(blockId: BlockId) = logs.getOrPut(blockId) {
            TextMoveSchema.logFrom(blockId) { target ->
                executor.queryBlocking(TextMoveSchema.SELECT_MOVES_FROM, listOf(SqlValue.Text(target))) { row ->
                    TextMoveSchema.Row(row.text(0), row.long(1), row.long(2).toInt(), row.text(3), row.text(4), row.long(5), row.long(6))
                }
            }
        }
        var routed = false
        val routedInserts = ArrayList<io.hiki.core.operations.TextMoveRecord>()
        val changes = ArrayList<Change>(received.changes.size)
        // Blocks a move earlier in this operation touched: its later deltas there were made knowing that move.
        val movedHere = HashSet<BlockId>()
        for (change in received.changes) {
            when (change) {
                is Change.BlockTextDelta -> {
                    if (change.blockId in movedHere) {
                        changes += change
                        continue
                    }
                    val log = logOf(change.blockId)
                    val block = view.block(change.blockId)
                    // Device ids a device's own view put into this block (its local split or merge of typing the server
                    // had routed elsewhere): unique per workspace, so found by id wherever they moved.
                    val blockState = block?.let(io.hiki.core.operations.BlockTexts::stateOf)
                    val inserted = change.delta.inserts
                    fun ownInsert(id: io.hiki.core.text.CharId) = inserted.any { it.id.replica == id.replica && id.clock - it.id.clock in 0 until it.text.length }
                    val named = inserted.flatMap { listOfNotNull(it.originLeft, it.originRight) } + change.delta.deletes.map { io.hiki.core.text.CharId(it.replica, it.clock) }
                    val elsewhereById = blockState != null && named.any { !blockState.contains(it) && !ownInsert(it) && !io.hiki.core.text.TextMoves.isBlockLocal(io.hiki.core.text.TextMoves.unqualifiedName(it.replica)) }
                    if (log.isEmpty && !elsewhereById) {
                        changes += change
                        continue
                    }
                    val locator: (io.hiki.core.text.CharId) -> io.hiki.core.text.TextMoveLog.Location? = { id ->
                        log.locate(change.blockId, id) ?: if (blockState != null && !blockState.contains(id) && !ownInsert(id)) locateById(id, ::logOf) else null
                    }
                    val parts = io.hiki.core.text.TextRouting.route(change.blockId, change.delta, locator, sourceMergedAway = block?.deleted == true)
                    val elsewhere = parts.filter { (target, part) -> target != change.blockId && !part.isEmpty }
                    if (elsewhere.isEmpty() || elsewhere.keys.any { view.block(it)?.pageId != block?.pageId }) {
                        changes += change
                        continue
                    }
                    routed = true
                    textMoveCounters.routed.addAndFetch(1)
                    parts[change.blockId]?.takeUnless { it.isEmpty }?.let { changes += Change.BlockTextDelta(change.blockId, it) }
                    for ((target, part) in elsewhere) {
                        val state = view.block(target)?.let(io.hiki.core.operations.BlockTexts::stateOf)
                        val fixed = if (state != null && state.seedVersion == part.seed) io.hiki.core.text.EpochTranslation.uncrossed(part, state) else part
                        changes += Change.BlockTextDelta(target, fixed)
                        // The routed characters are moves too: the author's next typing names them in its old block.
                        val ranges = part.inserts.map { io.hiki.core.text.TextMoves.MovedRange(it.id.replica, it.id.clock, it.text.length, it.id.replica) }
                        if (ranges.isNotEmpty()) routedInserts += io.hiki.core.operations.TextMoveRecord(change.blockId, target, ranges, part.seed ?: state?.seedVersion ?: 1)
                    }
                }
                is Change.BlockSplit -> {
                    val after = change.afterId
                    val source = view.block(change.blockId)
                    val location = if (change.blockId in movedHere) null else after?.let { id ->
                        logOf(change.blockId).locate(change.blockId, id)
                            ?: if (source?.let(io.hiki.core.operations.BlockTexts::stateOf)?.contains(id) == false) locateById(id, ::logOf) else null
                    }
                    val holder = location?.let { view.block(it.block) }
                    // Only a split into a block that exists already, the undo of a merge (§5.5), can find its `after` in its
                    // own new block: the character moved there earlier, that block was reset since (so the merge back
                    // appended its items instead of reviving the old ids in place, and no move of those ids back is
                    // logged), and the merge being undone came after. Its author saw the merge: the split applies where
                    // it was written (`after` is the source's tombstone, the merged items right behind it). Routed, it
                    // would split the restored block into itself.
                    val intoItsOwnNewBlock = holder?.id == change.newBlockId
                    if (location == null || source == null || holder == null || holder.id == source.id || intoItsOwnNewBlock || holder.pageId != source.pageId) {
                        movedHere += change.blockId
                        movedHere += change.newBlockId
                        changes += change
                        continue
                    }
                    routed = true
                    textMoveCounters.routed.addAndFetch(1)
                    val siblings = view.blocksOfPage(holder.pageId).filter { !it.deleted || it.id == holder.id }.sortedWith(io.hiki.core.model.blockOrder)
                    val position = io.hiki.core.ordering.FractionalIndex.after(siblings.map { it.position }, siblings.indexOfFirst { it.id == holder.id })
                    movedHere += holder.id
                    movedHere += change.newBlockId
                    // The holder's seed when the character moved there: a reset of the holder since is translated (§3.4).
                    changes += change.copy(blockId = holder.id, after = location.id.toString(), position = position, seed = location.seed.takeIf { it >= 0 })
                }
                is Change.BlockMerge -> {
                    movedHere += change.blockId
                    movedHere += change.into
                    changes += change
                }
                else -> changes += change
            }
        }
        if (!routed) return MovesPrepared(received, routed = false)
        return MovesPrepared(received.copy(changes = changes), routed = true, routedInserts)
    }

    /**
     * Where a character [id] is now that left some block (any `text_moves` row covering it), followed from there; null
     * when it never moved. For a delta whose block never held [id] on the server (the device's own view put it there).
     */
    private fun locateById(id: io.hiki.core.text.CharId, logOf: (BlockId) -> io.hiki.core.text.TextMoveLog): io.hiki.core.text.TextMoveLog.Location? {
        // Only ids unique in the workspace (device ids, qualified ones): a seed or `~diff` id names a character per block.
        if (io.hiki.core.text.TextMoves.isBlockLocal(id.replica)) return null
        val sources = executor.queryBlocking(
            TextMoveSchema.SELECT_SOURCES_OF_ID,
            listOf(SqlValue.Text(id.replica.value), SqlValue.Integer(id.clock), SqlValue.Integer(id.clock)),
        ) { row -> TextMoveSchema.blockOf(row.text(0)) }.filterNotNull()
        return sources.firstNotNullOfOrNull { source -> logOf(source).locate(source, id) }
    }

    /**
     * True when the change that [rejected] [operation] is a text delta on moved text: it names a qualified id (§5.3) or
     * its block took part in a move (`text_moves`). Only those get the §5 safety net; anything else stays a rejection.
     */
    private fun touchesMovedText(operation: Operation, rejected: ApplyResult.Rejected, includeOwn: Boolean = true): Boolean {
        val change = rejected.changeIndex?.let { operation.changes.getOrNull(it) } as? Change.BlockTextDelta ?: return false
        val named = change.delta.inserts.flatMap { listOfNotNull(it.originLeft, it.originRight) }.map { it.replica } + change.delta.deletes.map { it.replica }
        if (named.any { io.hiki.core.text.TextMoves.sourceBlockOf(it) != null }) return true
        // The author's own characters, which its view of the block holds after a move it made on a view the server's
        // differs from (an Enter right after typing the server placed elsewhere).
        if (includeOwn && named.any { it == operation.deviceId }) return true
        val target = SqlValue.Text(EpochSchema.blockTarget(change.blockId))
        return executor.queryBlocking("SELECT 1 FROM text_moves WHERE from_target = ? OR to_target = ? LIMIT 1", listOf(target, target)) { 1 }.isNotEmpty()
    }

    /**
     * [operation] with the text delta that [rejected] it made applicable (§5 safety net, see the push): its block as the
     * earlier changes of the operation leave it is computed (a dry apply without recording), an insert's origin it
     * doesn't hold is dropped (the insert then goes where the other origin, or the block's end, puts it; never crossed),
     * and a delete of a character it doesn't hold is dropped. Null when the rejection isn't of that kind.
     */
    private suspend fun sanitizedForMoves(view: SqlStateView, operation: Operation, rejected: ApplyResult.Rejected, serverSequence: Long, receivedAt: Instant, allowCrossed: Boolean): Operation? {
        val index = rejected.changeIndex ?: return null
        val split = operation.changes.getOrNull(index) as? Change.BlockSplit
        if (split != null && rejected.detail.startsWith("block.split: character")) {
            // A split point no view of the server knows: the split moves nothing (the new block gets only its markup),
            // rather than refusing the Enter; the text stays where it is.
            val source = view.block(split.blockId)?.let(io.hiki.core.operations.BlockTexts::stateOf) ?: return null
            log("operation ${operation.operationId}: a split at a character block ${split.blockId} doesn't hold moves nothing")
            val last = source.allIds().lastOrNull()
            return operation.copy(changes = operation.changes.toMutableList().also { it[index] = split.copy(after = last?.toString(), seed = source.seedVersion) })
        }
        val change = operation.changes.getOrNull(index) as? Change.BlockTextDelta ?: return null
        val reasons = if (allowCrossed) listOf("UnknownOrigin", "UnknownDeleteTarget", "CrossedOrigins") else listOf("UnknownOrigin", "UnknownDeleteTarget")
        if (reasons.none { it in rejected.detail }) return null
        val block = if (index == 0) {
            view.block(change.blockId)
        } else {
            val prefix = operation.copy(changes = operation.changes.subList(0, index))
            val dry = applyOperation(view, prefix, ApplyContext.confirmed(serverSequence, receivedAt, allowsOverLimitText = true)) as? ApplyResult.Applied ?: return null
            dry.rowWrites.lastOrNull { (it.after as? Block)?.id == change.blockId }?.after as? Block ?: view.block(change.blockId)
        } ?: return null
        val state = io.hiki.core.operations.BlockTexts.stateOf(block) ?: return null
        val inserts = change.delta.inserts
        fun known(id: io.hiki.core.text.CharId, before: Int): Boolean =
            state.contains(id) || (0 until before).any { i -> inserts[i].id.replica == id.replica && id.clock - inserts[i].id.clock in 0 until inserts[i].text.length }
        val fixedInserts = inserts.mapIndexed { i, insert ->
            insert.copy(originLeft = insert.originLeft?.takeIf { known(it, i) }, originRight = insert.originRight?.takeIf { known(it, i) })
        }
        val fixedDeletes = change.delta.deletes.flatMap { range ->
            (0 until range.length).mapNotNull { offset ->
                io.hiki.core.text.CharId(range.replica, range.clock + offset).takeIf { known(it, inserts.size) }
                    ?.let { io.hiki.core.text.TextDeleteRange(it.replica, it.clock, 1) }
            }
        }
        val fixed = io.hiki.core.text.EpochTranslation.uncrossed(change.delta.copy(inserts = fixedInserts, deletes = fixedDeletes), state).coalesced()
        if (fixed == change.delta) return null
        log("operation ${operation.operationId}: a text delta naming characters block ${change.blockId} doesn't hold was re-anchored")
        return operation.copy(changes = operation.changes.toMutableList().also { it[index] = Change.BlockTextDelta(change.blockId, fixed) })
    }

    /** Records what the commit at [serverSequence] moved (§5.2), for routing later deltas. */
    private fun recordTextMoves(moves: List<io.hiki.core.operations.TextMoveRecord>, serverSequence: Long, receivedAt: Instant) {
        for (move in moves) {
            if (move.ranges.isNotEmpty()) textMoveCounters.moves.addAndFetch(1)
            for (range in move.ranges) {
                executor.executeBlocking(
                    TextMoveSchema.INSERT_MOVE,
                    listOf(
                        SqlValue.Text(EpochSchema.blockTarget(move.fromBlock)), SqlValue.Text(range.replica.value), SqlValue.Integer(range.clock),
                        SqlValue.Integer(range.length.toLong()), SqlValue.Text(EpochSchema.blockTarget(move.toBlock)), SqlValue.Text(range.toReplica.value),
                        SqlValue.Integer(move.toSeed), SqlValue.Integer(serverSequence), SqlValue.Integer(receivedAt.toEpochMilliseconds()),
                    ),
                )
            }
        }
    }

    /** Moves and routed operations since start (docs/rtc-r5.md §4.3: routed inserts are a soak signal). */
    private class TextMoveCounters {
        val moves = AtomicLong(0)
        val routed = AtomicLong(0)
        val sanitized = AtomicLong(0)
    }

    private val textMoveCounters = TextMoveCounters()

    // ---- Epoch reset (docs/rtc-r5.md §3, R5.2) ----

    /** [operation] as it is applied and stored; [fallbackCopies]: text of stale deltas whose archive is gone (block, text). */
    private class EpochPrepared(val operation: Operation, val translated: Boolean, val fallbackCopies: List<Pair<BlockId, String>>)

    /**
     * Before [received] applies: a block its deltas would grow past [io.hiki.core.text.BlockText.MAX_REPLICAS] replicas
     * is reset first (with resets on); then every id of an older epoch is translated (§3.4): stale `block.textDelta`s
     * through their archive chain (none left: the delta becomes empty and its typed text a conflict copy), `seen` of a
     * `block.delete`, and the anchors of `comment.create` / `comment.reanchor`. Pure apart from the archive reads.
     */
    private suspend fun prepareEpochs(received: Operation, view: SqlStateView, receivedAt: Instant, counter: SequenceCounter, touched: MutableSet<FeedScope>): EpochPrepared {
        if (received.changes.none { it is Change.BlockTextDelta || it is Change.BlockDelete || it is Change.CommentCreate || it is Change.CommentReanchor || it is Change.BlockSplit }) {
            return EpochPrepared(received, translated = false, fallbackCopies = emptyList())
        }
        if (reseedSettings.enabled) {
            for (change in received.changes) {
                if (change !is Change.BlockTextDelta) continue
                val block = view.block(change.blockId) ?: continue
                if (block.textState == null) continue
                val state = io.hiki.core.operations.BlockTexts.stateOf(block) ?: continue
                val known = state.replicaIds.mapTo(HashSet()) { it.value }
                val added = change.delta.inserts.mapTo(HashSet()) { it.id.replica.value }.count { it !in known }
                if (known.size + added > io.hiki.core.text.BlockText.MAX_REPLICAS) appendReseed(block.id, hard = true, receivedAt, counter, touched)
            }
        }
        val fallbacks = ArrayList<Pair<BlockId, String>>()
        var translated = false
        // docs/rtc-r5.md §5 with §3.4: a split made on an older epoch of its block names old ids in `after` and, qualified,
        // in the deltas of its new block; both are translated onto the block's current epoch.
        val staleSplits = HashMap<BlockId, Pair<Change.BlockSplit, List<io.hiki.core.text.TextEpoch>>>()
        for (change in received.changes) {
            if (change !is Change.BlockSplit) continue
            val seed = change.seed ?: continue
            val current = view.block(change.blockId)?.let(io.hiki.core.operations.BlockTexts::stateOf)?.seedVersion ?: continue
            if (seed >= current) continue
            val chain = epochChain(change.blockId, seed, current) ?: continue
            staleSplits[change.newBlockId] = change to chain
        }
        val changes = received.changes.map { change ->
            when (change) {
                is Change.BlockSplit -> {
                    val (_, chain) = staleSplits[change.newBlockId] ?: return@map change
                    val state = view.block(change.blockId)?.let(io.hiki.core.operations.BlockTexts::stateOf) ?: return@map change
                    translated = true
                    epochCounters.translated.addAndFetch(1)
                    change.copy(after = translatedSplitPoint(change.afterId, chain, state)?.toString(), seed = state.seedVersion)
                }
                is Change.BlockTextDelta -> {
                    staleSplits[change.blockId]?.let { (split, chain) ->
                        val state = view.block(split.blockId)?.let(io.hiki.core.operations.BlockTexts::stateOf) ?: return@map change
                        translated = true
                        val qualified = translatedQualified(change.delta, split, chain, state.seedVersion)
                        return@map Change.BlockTextDelta(change.blockId, ownEpochTranslated(change.blockId, qualified, view))
                    }
                    val seed = change.delta.seed ?: return@map change
                    val block = view.block(change.blockId) ?: return@map change
                    val current = io.hiki.core.operations.BlockTexts.stateOf(block)?.seedVersion ?: return@map change
                    if (seed >= current) return@map change
                    translated = true
                    val chain = epochChain(change.blockId, seed, current)
                    val result = if (chain == null) io.hiki.core.text.EpochTranslationResult.NoArchive else io.hiki.core.text.EpochTranslation.translate(change.delta, chain, current)
                    when (result) {
                        is io.hiki.core.text.EpochTranslationResult.Translated -> {
                            epochCounters.translated.addAndFetch(1)
                            val state = io.hiki.core.operations.BlockTexts.stateOf(block)
                            Change.BlockTextDelta(change.blockId, if (state == null) result.delta else io.hiki.core.text.EpochTranslation.uncrossed(result.delta, state))
                        }
                        io.hiki.core.text.EpochTranslationResult.NoArchive -> {
                            epochCounters.fallbacks.addAndFetch(1)
                            log("stale text delta of block ${change.blockId} (seed $seed, now $current) has no archive: conflict copy")
                            fallbackTextOf(change.delta).takeIf { it.isNotBlank() }?.let { fallbacks += change.blockId to it }
                            Change.BlockTextDelta(change.blockId, io.hiki.core.text.TextDelta())
                        }
                    }
                }
                is Change.BlockDelete -> {
                    val seen = change.seen ?: return@map change
                    val chain = allEpochsOf(change.blockId)
                    if (chain.isEmpty()) return@map change
                    val carried = io.hiki.core.text.EpochTranslation.translateSeen(seen, chain)
                    if (carried == seen) change else change.copy(seen = carried).also { translated = true }
                }
                is Change.CommentCreate -> {
                    val anchor = change.anchor ?: return@map change
                    val moved = translatedAnchor(anchor) ?: return@map change
                    translated = true
                    change.copy(anchor = moved)
                }
                is Change.CommentReanchor -> {
                    val anchor = change.anchor ?: return@map change
                    val moved = translatedAnchor(anchor) ?: return@map change
                    translated = true
                    change.copy(anchor = moved)
                }
                else -> change
            }
        }
        // Then moved characters named by qualified ids of an older epoch of their source block (on the delta's own epoch).
        val splitSources = changes.filterIsInstance<Change.BlockSplit>().associate { it.newBlockId to it.blockId }
        val carried = changes.map { change ->
            when (change) {
                is Change.BlockTextDelta -> if (change.blockId in staleSplits) change else staleQualified(change, view, splitSources)?.also { translated = true } ?: change
                // A split naming a moved character of an older epoch of where it came from (see MovedIdCarrier).
                is Change.BlockSplit -> {
                    val after = change.afterId ?: return@map change
                    val state = view.block(change.blockId)?.let(io.hiki.core.operations.BlockTexts::stateOf) ?: return@map change
                    if (state.contains(after)) return@map change
                    val (id, side) = MovedIdCarrier(change.blockId, state).position(after, io.hiki.core.text.CaretSide.After) ?: return@map change
                    translated = true
                    val point = if (side == io.hiki.core.text.CaretSide.After) id else state.allIds().let { ids -> ids.getOrNull(ids.indexOf(id) - 1) }
                    change.copy(after = point?.toString(), seed = state.seedVersion)
                }
                else -> change
            }
        }
        if (!translated) return EpochPrepared(received, translated = false, fallbackCopies = emptyList())
        return EpochPrepared(received.copy(changes = carried), translated = true, fallbackCopies = fallbacks)
    }

    /**
     * [change] when it names moved characters by qualified ids of an older epoch of their source block (§5.3 with §3.4):
     * a device that moved them before it saw a reset of the source keeps typing into the target with those names until
     * its feed catches up. A qualified name says its source block, so each unknown one is carried through that block's
     * resets (an origin to the character at the same place; a delete of a character visible at the reset to its new
     * id, of one deleted already dropped) and qualified again. Null when the delta names no such id (or nothing changes).
     */
    private suspend fun staleQualified(change: Change.BlockTextDelta, view: SqlStateView, splitSources: Map<BlockId, BlockId> = emptyMap()): Change.BlockTextDelta? {
        val delta = change.delta
        // A split's new block (created by this operation) holds what the split moves from its source: carried as there.
        val holder = if (view.block(change.blockId) == null) splitSources[change.blockId] ?: return null else change.blockId
        val state = view.block(holder)?.let(io.hiki.core.operations.BlockTexts::stateOf) ?: return null
        val named = delta.inserts.flatMap { listOfNotNull(it.originLeft, it.originRight) } + delta.deletes.map { io.hiki.core.text.CharId(it.replica, it.clock) }
        if (named.all { state.contains(it) || delta.inserts.any { insert -> insert.id.replica == it.replica && it.clock - insert.id.clock in 0 until insert.text.length } }) return null
        val carrier = MovedIdCarrier(holder, state)
        var changed = false
        fun carried(id: io.hiki.core.text.CharId, side: io.hiki.core.text.CaretSide) = carrier.position(id, side)
        val inserts = delta.inserts.map { insert ->
            var left = insert.originLeft
            var right = insert.originRight
            insert.originLeft?.let { id -> carried(id, io.hiki.core.text.CaretSide.After) }?.let { (id, side) ->
                changed = true
                if (side == io.hiki.core.text.CaretSide.After) left = id else { left = null; if (right == null) right = id }
            }
            insert.originRight?.let { id -> carried(id, io.hiki.core.text.CaretSide.Before) }?.let { (id, side) ->
                changed = true
                right = if (side == io.hiki.core.text.CaretSide.Before) id else null
            }
            insert.copy(originLeft = left, originRight = right)
        }
        val deletes = delta.deletes.flatMap { range ->
            if (state.contains(io.hiki.core.text.CharId(range.replica, range.clock))) return@flatMap listOf(range)
            val pieces = (0 until range.length).map { offset -> carrier.deleted(io.hiki.core.text.CharId(range.replica, range.clock + offset)) }
            if (pieces.all { it == Carried.Unknown }) return@flatMap listOf(range)
            changed = true
            pieces.mapIndexedNotNull { offset, piece ->
                when (piece) {
                    Carried.Unknown -> io.hiki.core.text.TextDeleteRange(range.replica, range.clock + offset, 1)
                    Carried.Gone -> null
                    is Carried.To -> io.hiki.core.text.TextDeleteRange(piece.id.replica, piece.id.clock, 1).takeIf { state.contains(piece.id) }
                }
            }
        }
        if (!changed) return null
        val carriedDelta = delta.copy(inserts = inserts, deletes = deletes)
        return Change.BlockTextDelta(change.blockId, if (holder == change.blockId) io.hiki.core.text.EpochTranslation.uncrossed(carriedDelta, state) else carriedDelta)
    }

    /** What [MovedIdCarrier.deleted] made of an id. */
    private sealed interface Carried {
        data object Unknown : Carried
        data object Gone : Carried
        data class To(val id: io.hiki.core.text.CharId) : Carried
    }

    /**
     * Carries ids a device names in block [blockId] that [state] (its current epoch) doesn't hold (§5 with §3.4): moved
     * characters of an older epoch of the block they came from, which a device that moved them before it saw that
     * block's reset still names (its own move was translated, its copy of the target was not). The candidate sources are
     * the block a qualified name says and every block whose characters moved into [blockId] (`text_moves`); the first
     * whose epoch archive holds the id wins, and a seed or `~diff` result is qualified with that source again.
     */
    private inner class MovedIdCarrier(private val blockId: BlockId, private val state: io.hiki.core.text.BlockText) {
        private val chains = HashMap<BlockId, List<io.hiki.core.text.TextEpoch>>()
        /** Blocks whose characters moved into [blockId], also through other blocks (nearest first; at most a handful). */
        private val sourcesInto: List<BlockId> by lazy {
            val found = LinkedHashSet<BlockId>()
            var frontier = listOf(blockId)
            while (frontier.isNotEmpty() && found.size < TextMoveSchema.MAX_BLOCKS) {
                frontier = frontier.flatMap { target ->
                    executor.queryBlocking(TextMoveSchema.SELECT_SOURCES_OF, listOf(SqlValue.Text(EpochSchema.blockTarget(target)))) { row -> TextMoveSchema.blockOf(row.text(0)) }
                        .filterNotNull().sortedBy { it.value }
                }.filter { it != blockId && found.add(it) }
            }
            found.toList()
        }

        private fun chainOf(source: BlockId) = chains.getOrPut(source) { allEpochsOf(source) }

        /** Each candidate source with the id as that source named it. */
        private fun candidates(id: io.hiki.core.text.CharId): List<Pair<BlockId, io.hiki.core.text.CharId>> {
            val qualifiedFrom = io.hiki.core.text.TextMoves.sourceBlockOf(id.replica)
            if (qualifiedFrom != null) return listOf(qualifiedFrom to io.hiki.core.text.CharId(io.hiki.core.text.TextMoves.unqualifiedName(id.replica), id.clock))
            if (id.replica.value.indexOf(':') >= 0) return emptyList()
            return sourcesInto.map { it to id }
        }

        private fun named(source: BlockId, id: io.hiki.core.text.CharId) =
            if (io.hiki.core.text.TextMoves.isBlockLocal(id.replica)) io.hiki.core.text.CharId(io.hiki.core.text.TextMoves.qualified(id.replica, source), id.clock) else id

        /** An origin or anchor on [id] with [side], carried; null when [id] is here or no source knows it. */
        fun position(id: io.hiki.core.text.CharId, side: io.hiki.core.text.CaretSide): Pair<io.hiki.core.text.CharId, io.hiki.core.text.CaretSide>? {
            if (state.contains(id)) return null
            for ((source, base) in candidates(id)) {
                val chain = chainOf(source)
                if (chain.isEmpty()) continue
                val (moved, movedSide) = io.hiki.core.text.EpochTranslation.translatePosition(base, side, chain) ?: continue
                return named(source, moved) to movedSide
            }
            return null
        }

        /** A deleted character [id], carried: its id now, gone (deleted before a reset), or unknown. */
        fun deleted(id: io.hiki.core.text.CharId): Carried {
            if (state.contains(id)) return Carried.To(id)
            for ((source, base) in candidates(id)) {
                var current = base
                var found = false
                for (epoch in chainOf(source)) {
                    when (val located = epoch.locate(current)) {
                        null -> Unit
                        is io.hiki.core.text.TextEpoch.Located.Visible -> {
                            current = epoch.seedIdAt(located.index)
                            found = true
                        }
                        is io.hiki.core.text.TextEpoch.Located.Deleted -> return Carried.Gone
                    }
                }
                if (found) return Carried.To(named(source, current))
            }
            return Carried.Unknown
        }
    }

    /**
     * [delta] of block [blockId] carried through that block's own resets since its seed (a split's new block that is a
     * restored block reset while it was in the trash); unchanged when it isn't stale or the archive is missing.
     */
    private suspend fun ownEpochTranslated(blockId: BlockId, delta: io.hiki.core.text.TextDelta, view: SqlStateView): io.hiki.core.text.TextDelta {
        val seed = delta.seed ?: return delta
        val state = view.block(blockId)?.let(io.hiki.core.operations.BlockTexts::stateOf) ?: return delta
        if (seed >= state.seedVersion) return delta
        val chain = epochChain(blockId, seed, state.seedVersion) ?: return delta
        val result = io.hiki.core.text.EpochTranslation.translate(delta, chain, state.seedVersion) as? io.hiki.core.text.EpochTranslationResult.Translated ?: return delta
        return io.hiki.core.text.EpochTranslation.uncrossed(result.delta, state)
    }

    /**
     * A split's `after` named on an older epoch, on the current one ([state], after the resets of [chain]): the character
     * at the same place (§3.4); a deleted one by where it was, so the split moves what followed it. Null: the block start.
     */
    private fun translatedSplitPoint(after: io.hiki.core.text.CharId?, chain: List<io.hiki.core.text.TextEpoch>, state: io.hiki.core.text.BlockText): io.hiki.core.text.CharId? {
        after ?: return null
        if (state.contains(after)) return after
        val (id, side) = io.hiki.core.text.EpochTranslation.translatePosition(after, io.hiki.core.text.CaretSide.After, chain) ?: return after
        if (side == io.hiki.core.text.CaretSide.After) return id
        val ids = state.allIds()
        val index = ids.indexOf(id)
        return if (index > 0) ids[index - 1] else null
    }

    /**
     * A delta of a split's new block made with a stale split (§5.3 with §3.4): the ids it names that the split moves
     * from [split]'s block are qualified with that block's tag; they are unqualified, translated like a stale delta of
     * that block through [chain], and qualified again, so they name what the translated split moves. [currentSeed] is the
     * block's seed now. The delta keeps its own seed (the new block's).
     */
    private fun translatedQualified(delta: io.hiki.core.text.TextDelta, split: Change.BlockSplit, chain: List<io.hiki.core.text.TextEpoch>, currentSeed: Long): io.hiki.core.text.TextDelta {
        val source = split.blockId
        fun inSource(id: io.hiki.core.text.CharId) = io.hiki.core.text.TextMoves.baseIn(id.replica, source)?.let { io.hiki.core.text.CharId(it, id.clock) } ?: id
        fun qualifiedAgain(id: io.hiki.core.text.CharId) =
            if (io.hiki.core.text.TextMoves.isBlockLocal(id.replica)) io.hiki.core.text.CharId(io.hiki.core.text.TextMoves.qualified(id.replica, source), id.clock) else id
        val unqualified = io.hiki.core.text.TextDelta(
            seed = chain.first().oldState.seedVersion,
            inserts = delta.inserts.map { it.copy(originLeft = it.originLeft?.let(::inSource), originRight = it.originRight?.let(::inSource)) },
            deletes = delta.deletes.map { range ->
                io.hiki.core.text.TextMoves.baseIn(range.replica, source)?.let { range.copy(replica = it) } ?: range
            },
        )
        val result = io.hiki.core.text.EpochTranslation.translate(unqualified, chain, currentSeed) as? io.hiki.core.text.EpochTranslationResult.Translated
            ?: return delta
        return io.hiki.core.text.TextDelta(
            seed = delta.seed,
            inserts = result.delta.inserts.map { it.copy(originLeft = it.originLeft?.let(::qualifiedAgain), originRight = it.originRight?.let(::qualifiedAgain)) },
            deletes = result.delta.deletes.map { range -> if (io.hiki.core.text.TextMoves.isBlockLocal(range.replica)) range.copy(replica = io.hiki.core.text.TextMoves.qualified(range.replica, source)) else range },
        )
    }

    /** [anchor] carried through its block's resets, or null when it names no character of an archived epoch. */
    private fun translatedAnchor(anchor: io.hiki.core.comments.TextAnchor): io.hiki.core.comments.TextAnchor? {
        val chain = allEpochsOf(anchor.blockId)
        if (chain.isEmpty()) return null
        return io.hiki.core.comments.CommentAnchors.translate(anchor, chain)?.takeIf { it != anchor }
    }

    /** The resets of [blockId] from seed [fromSeed] up to [currentSeed], oldest first; null when one is missing. */
    private fun epochChain(blockId: BlockId, fromSeed: Long, currentSeed: Long): List<io.hiki.core.text.TextEpoch>? {
        val chain = ArrayList<io.hiki.core.text.TextEpoch>()
        var seed = fromSeed
        while (seed != currentSeed) {
            if (chain.size >= EpochSchema.MAX_CHAIN || seed > currentSeed) return null
            val epoch = executor.queryBlocking(EpochSchema.SELECT_EPOCH, listOf(SqlValue.Text(EpochSchema.blockTarget(blockId)), SqlValue.Integer(seed))) { row ->
                archivedEpoch(row.long(0), row.text(1))
            }.firstOrNull() ?: return null
            chain += epoch
            seed = io.hiki.core.operations.BlockTexts.seedVersionOf(epoch.reseedVersion)
        }
        return chain
    }

    /** Every archived reset of [blockId], oldest first (for `seen` ranges and anchors, which carry no seed). */
    private fun allEpochsOf(blockId: BlockId): List<io.hiki.core.text.TextEpoch> =
        executor.queryBlocking(EpochSchema.SELECT_EPOCHS_OF, listOf(SqlValue.Text(EpochSchema.blockTarget(blockId)))) { row ->
            archivedEpoch(row.long(1), row.text(2))
        }.filterNotNull()

    /**
     * A plain block whose version moved on without a state and without a text change (a full-text write of the same
     * text: apply bumps the version and keeps the block plain) has a new implicit seed too, so a delta made on the old
     * one names ids that no longer exist. Such a move is archived like a reset, with the seed of the same text as its old
     * state (a few bytes), so the delta is translated instead of refused (before R5.2 it was rejected as a stale seed).
     */
    private fun archiveSeedMoves(rowWrites: List<RowWrite>, serverSequence: Long, receivedAt: Instant) {
        for (write in rowWrites) {
            val before = write.before as? Block ?: continue
            val after = write.after as? Block ?: continue
            if (before.textState != null) continue
            val oldSeed = io.hiki.core.operations.BlockTexts.seedVersionOf(before.textVersion)
            // Also when a later change of the same operation gave the block a state on the moved seed (an unchanged
            // full-text write, then a real one: found by the convergence simulation, seed 132 after R5.4).
            val newSeed = if (after.textState == null) {
                if (before.text != after.text) continue
                io.hiki.core.operations.BlockTexts.seedVersionOf(after.textVersion)
            } else {
                io.hiki.core.operations.BlockTexts.stateOf(after)?.seedVersion ?: continue
            }
            if (oldSeed == newSeed || oldSeed > io.hiki.core.text.BlockText.MAX_SEED_VERSION) continue
            executor.executeBlocking(
                EpochSchema.INSERT_EPOCH,
                listOf(
                    SqlValue.Text(EpochSchema.blockTarget(after.id)), SqlValue.Integer(oldSeed), SqlValue.Integer(newSeed),
                    SqlValue.Text(io.hiki.core.text.TextCodec.encodeBase64(io.hiki.core.text.BlockText.seed(before.text, oldSeed))),
                    SqlValue.Integer(serverSequence), SqlValue.Integer(receivedAt.toEpochMilliseconds()),
                ),
            )
        }
    }

    /**
     * The hard path (§3.2): every block [rowWrites] wrote that is past the hard limit **now** is reset right after, in
     * this commit. Read from the store, not from [rowWrites]: the server's own follow-ups of the same commit (a
     * link-label repair, docs/links.md "Snapshot labels") run first and may have changed the block again, so the reset
     * seeds from the block's final text and judges its final state.
     */
    private suspend fun appendHardResets(rowWrites: List<RowWrite>, receivedAt: Instant, counter: SequenceCounter, touched: MutableSet<FeedScope>) {
        val view = SqlStateView(executor)
        for (blockId in rowWrites.mapNotNullTo(LinkedHashSet()) { (it.after as? Block)?.id }) {
            val current = view.block(blockId) ?: continue
            if (reseedSettings.exceedsHard(current)) appendReseed(current.id, hard = true, receivedAt, counter, touched)
        }
    }

    /**
     * Resets [blockId] (§3.1, §3.5) as a server operation in this commit: `block.reseed` plus a `comment.reanchor` for
     * every open text thread on the block ([io.hiki.core.comments.CommentAnchors.remapToSeed]; a collapsed anchor in an
     * empty text becomes a block thread), the old state archived in `text_epochs`, and the inbox keys of the block's
     * mentions renamed after the commit ([io.hiki.server.comments.PlannedNotification.Rekey]). False when the block has
     * no readable state or the reset doesn't apply.
     */
    private suspend fun appendReseed(blockId: BlockId, hard: Boolean, receivedAt: Instant, counter: SequenceCounter, touched: MutableSet<FeedScope>): Boolean {
        val view = SqlStateView(executor)
        val block = view.block(blockId) ?: return false
        if (block.textState == null || block.textVersion + 1 > io.hiki.core.text.BlockText.MAX_SEED_VERSION) return false
        val oldState = io.hiki.core.operations.BlockTexts.stateOf(block) ?: return false
        val reseededAt = block.textVersion + 1
        val newState = io.hiki.core.text.BlockText.seed(block.text, reseededAt)
        val reanchors = ArrayList<Change>()
        for (thread in view.commentThreadsOfPage(block.pageId).sortedBy { it.id.value }) {
            if (thread.deleted || thread.level != io.hiki.core.notifications.CommentLevel.Text) continue
            val anchor = thread.anchor?.takeIf { it.blockId == blockId } ?: continue
            val remapped = io.hiki.core.comments.CommentAnchors.remapToSeed(anchor, oldState, newState)
            reanchors += when {
                remapped != null -> Change.CommentReanchor(thread.id, io.hiki.core.notifications.CommentLevel.Text, blockId = blockId, anchor = remapped)
                io.hiki.core.comments.CommentAnchors.resolve(oldState, anchor) is io.hiki.core.comments.AnchorResolution.Collapsed ->
                    Change.CommentReanchor(thread.id, io.hiki.core.notifications.CommentLevel.Block, blockId = blockId, note = io.hiki.core.comments.ThreadNote.TextChanged)
                else -> continue
            }
        }
        val limit = io.hiki.core.operations.OperationLimits.MAX_CHANGES_PER_OPERATION
        val first = listOf<Change>(Change.BlockReseed(blockId, block.textVersion)) + reanchors.take(limit - 1)
        if (!appendServerOperation(first, receivedAt, counter, touched)) {
            log("epoch reset of block $blockId not applicable (a bug)")
            return false
        }
        executor.executeBlocking(
            EpochSchema.INSERT_EPOCH,
            listOf(
                SqlValue.Text(EpochSchema.blockTarget(blockId)), SqlValue.Integer(oldState.seedVersion), SqlValue.Integer(reseededAt),
                SqlValue.Text(block.textState!!), SqlValue.Integer(counter.nextSequence - 1), SqlValue.Integer(receivedAt.toEpochMilliseconds()),
            ),
        )
        for (chunk in reanchors.drop(limit - 1).chunked(limit)) {
            if (!appendServerOperation(chunk, receivedAt, counter, touched)) log("comment remap after the reset of $blockId not applicable (a bug)")
        }
        if (hard) epochCounters.hard.addAndFetch(1) else epochCounters.soft.addAndFetch(1)
        // §3.5 "Mention ids": every mention got a new `[` id; the inbox renames its keys instead of retract + notify.
        if (commentNotifications != null) {
            val after = view.block(blockId)
            if (after != null) plannedNotifications += io.hiki.server.comments.CommentNotifications.rekeysOf(workspaceId, block, after)
        }
        return true
    }

    /**
     * The soft path (§3.2), run by [compact]: blocks over the soft threshold, without a text write for
     * [ReseedSettings.idle] and not open in any socket ([openPageIds]), at most [ReseedSettings.maxSoftPerRun], reset
     * in commits of [ReseedSettings.SOFT_COMMIT]; then the archive older than 90 days is pruned. Returns the resets made.
     */
    suspend fun reseedIdleBlocks(settings: ReseedSettings = reseedSettings): Int {
        val now = clock.now()
        var reset = 0
        if (settings.enabled) {
            val candidates = withContext(readerDispatcher) {
                // An idle time of zero (dev servers, the simulations): no idle requirement at all.
                val idleFrom = if (settings.idle == kotlin.time.Duration.ZERO) Long.MAX_VALUE else firstSequenceCommittedFrom((now - settings.idle).toEpochMilliseconds()) ?: Long.MAX_VALUE
                executor.queryBlocking(
                    EpochSchema.SELECT_SOFT_CANDIDATES,
                    listOf(SqlValue.Integer(settings.softFactor), SqlValue.Integer(settings.softBytes), SqlValue.Integer(idleFrom), SqlValue.Integer(settings.maxSoftPerRun.toLong())),
                ) { row -> BlockId(row.text(0)) to row.text(1) }
            }
            val open = openPageIds()
            val idle = candidates.filter { (_, pageId) -> pageId !in open }.map { it.first }
            for (chunk in idle.chunked(ReseedSettings.SOFT_COMMIT)) {
                val request = WriterRequest.Reseed(chunk, settings)
                send(request)
                reset += request.result.await()
            }
        }
        val prune = WriterRequest.Reseed(emptyList(), settings, pruneBefore = (now - ReseedSettings.ARCHIVE_RETENTION).toEpochMilliseconds())
        send(prune)
        prune.result.await()
        val metrics = epochMetrics()
        log(
            "Epoch reset $workspaceId: ${if (settings.enabled) "on" else "off"}; this run $reset soft; since start ${metrics.softResets} soft, " +
                "${metrics.hardResets} hard, ${metrics.translatedOperations} translated, ${metrics.fallbackCopies} fallback copies; " +
                "archive ${metrics.archiveRows} rows (${metrics.archiveBytes} B)",
        )
        return reset
    }

    /** [ReseedSettings] and the archive as the soak reads them (§4.3). */
    suspend fun epochMetrics(): EpochResetMetrics = withContext(readerDispatcher) {
        val (rows, bytes) = executor.queryBlocking(EpochSchema.COUNT_EPOCHS) { it.long(0) to it.long(1) }.single()
        EpochResetMetrics(
            enabled = reseedSettings.enabled,
            softResets = epochCounters.soft.load(),
            hardResets = epochCounters.hard.load(),
            translatedOperations = epochCounters.translated.load(),
            fallbackCopies = epochCounters.fallbacks.load(),
            archiveRows = rows,
            archiveBytes = bytes * 3 / 4,
            textMoves = textMoveCounters.moves.load(),
            routedOperations = textMoveCounters.routed.load(),
            moveRows = executor.queryBlocking(TextMoveSchema.COUNT_MOVES) { it.long(0) }.single(),
        )
    }

    /** The soft resets of [request] in one transaction (each block re-checked on the writer), then the archive pruning. */
    private fun runReseed(request: WriterRequest.Reseed) {
        val counter = SequenceCounter(lastWrittenSequence + 1)
        val receivedAt = Instant.fromEpochMilliseconds(clock.now().toEpochMilliseconds())
        val mark = accessIndex.mark()
        val touched = LinkedHashSet<FeedScope>()
        plannedNotifications.clear()
        val open = openPageIds()
        val made: Int = try {
            transacter.transactionWithResult<Int> {
                var count = 0
                runBlocking {
                    for (blockId in request.blockIds) {
                        val block = SqlStateView(executor).block(blockId) ?: continue
                        if (block.deleted || block.pageId.value in open || !request.settings.exceedsSoft(block)) continue
                        if (appendReseed(blockId, hard = false, receivedAt, counter, touched)) count++
                    }
                }
                request.pruneBefore?.let {
                    executor.executeBlocking(EpochSchema.PRUNE_EPOCHS, listOf(SqlValue.Integer(it)))
                    executor.executeBlocking(TextMoveSchema.PRUNE_MOVES, listOf(SqlValue.Integer(it)))
                }
                if (counter.nextSequence - 1 > lastWrittenSequence) recordSequenceTime(counter, receivedAt)
                count
            }
        } catch (failure: Exception) {
            accessIndex.rollbackTo(mark)
            plannedNotifications.clear()
            log("epoch reset failed: ${failure.message}")
            request.result.complete(0)
            return
        }
        accessIndex.commit()
        val wroteSomething = counter.nextSequence - 1 > lastWrittenSequence
        if (wroteSomething) sequenceTimeRecorded(counter, receivedAt)
        lastWrittenSequence = counter.nextSequence - 1
        if (wroteSomething) {
            publishSnapshot(touched)
            mutableCommits.value = mutableCommits.value + 1
        }
        if (plannedNotifications.isNotEmpty()) {
            commentNotifications?.deliver(workspaceId, plannedNotifications.toList()) { failure -> log("comment notifications failed: ${failure.message}") }
            plannedNotifications.clear()
        }
        request.result.complete(made)
    }

    /** A commit's live relay candidates (RTC R3) and the scopes the rest of it touched; [collecting] false: no relay. */
    private class LiveCollector(val collecting: Boolean) {
        val candidates = ArrayList<LiveCandidate>()
        val otherScopes = LinkedHashSet<FeedScope>()
    }

    /**
     * docs/rtc.md §2.5: the text [operation]'s deltas typed into [blockId], a block that was already deleted when it
     * applied, as a stand-in row for [conflictCopyChanges] (the block where it is now, holding only the typed characters
     * that are still visible). Null when nothing typed is left (deleted by the same operation, or only duplicates).
     */
    private suspend fun typedIntoDeletedBlock(view: SqlStateView, blockId: BlockId, operation: Operation): Block? {
        val block = view.block(blockId) ?: return null
        val state = io.hiki.core.operations.BlockTexts.stateOf(block) ?: return null
        val typed = operation.changes.filterIsInstance<Change.BlockTextDelta>().filter { it.blockId == blockId }
            .flatMap { it.delta.inserts }
            .joinToString("") { insert -> state.visibleText(insert.id, insert.text.length) }
        return if (typed.isBlank()) null else block.copy(text = typed, textState = null)
    }

    /**
     * The conversion of every legacy board (ui-databases.md "Migration (production)"), planned over the whole workspace
     * and committed as server operations (a block's views stay in one operation). Returns the number of changes written.
     */
    private suspend fun appendBoardAdoptions(receivedAt: Instant, counter: SequenceCounter, touched: MutableSet<FeedScope>): Int {
        val changes = ServerBoardAdoptions.plan(executor)
        if (changes.isEmpty()) return 0
        var written = 0
        for (chunk in chunkByTarget(changes, io.hiki.core.operations.OperationLimits.MAX_CHANGES_PER_OPERATION)) {
            if (!appendServerOperation(chunk, receivedAt, counter, touched)) {
                log("board conversion not applicable (a bug): ${chunk.size} changes skipped")
                continue
            }
            written += chunk.size
        }
        if (written > 0) log("converted boards to board options: $written changes")
        return written
    }

    /**
     * OPS 20's rewrite of row sorts written after `.group(…)` ([ServerGroupSortRewrites]), planned over the whole
     * workspace and committed as server operations like [appendBoardAdoptions]. Returns the number of changes written.
     */
    private suspend fun appendGroupSortRewrites(receivedAt: Instant, counter: SequenceCounter, touched: MutableSet<FeedScope>): Int {
        val changes = ServerGroupSortRewrites.plan(executor)
        if (changes.isEmpty()) return 0
        var written = 0
        for (chunk in chunkByTarget(changes, io.hiki.core.operations.OperationLimits.MAX_CHANGES_PER_OPERATION)) {
            if (!appendServerOperation(chunk, receivedAt, counter, touched)) {
                log("group sort rewrite not applicable (a bug): ${chunk.size} changes skipped")
                continue
            }
            written += chunk.size
        }
        if (written > 0) log("rewrote row sorts after .group(…) to before it: $written changes")
        return written
    }

    /** [changes] in operations of at most [limit], never splitting the changes of one block or saved view. */
    private fun chunkByTarget(changes: List<Change>, limit: Int): List<List<Change>> {
        val byTarget = LinkedHashMap<String, MutableList<Change>>()
        for (change in changes) {
            val key = when (change) {
                is Change.DatabaseSet -> "b:" + change.blockId.value
                is Change.SavedViewSet -> "s:" + change.savedViewId.value
                else -> "?"
            }
            byTarget.getOrPut(key) { ArrayList() } += change
        }
        val chunks = ArrayList<List<Change>>()
        var current = ArrayList<Change>()
        for (group in byTarget.values) {
            if (current.isNotEmpty() && current.size + group.size > limit) {
                chunks += current
                current = ArrayList()
            }
            current += group
        }
        if (current.isNotEmpty()) chunks += current
        return chunks
    }

    /**
     * The start-up conversions: OPS 20's group-sort rewrite, then OPS 18's board conversion (it reads queries in the
     * new meaning), in one transaction of server operations; a failure is logged and never stops the writer.
     */
    private fun runBoardAdoption(request: WriterRequest.AdoptBoards) {
        val counter = SequenceCounter(lastWrittenSequence + 1)
        val receivedAt = Instant.fromEpochMilliseconds(clock.now().toEpochMilliseconds())
        val mark = accessIndex.mark()
        val touched = LinkedHashSet<FeedScope>()
        val written: Int = try {
            transacter.transactionWithResult<Int> {
                runBlocking { appendGroupSortRewrites(receivedAt, counter, touched) + appendBoardAdoptions(receivedAt, counter, touched) }
                    .also { recordSequenceTime(counter, receivedAt) }
            }
        } catch (failure: Exception) {
            accessIndex.rollbackTo(mark)
            log("board conversion failed: ${failure.message}")
            request.result.complete(0)
            return
        }
        accessIndex.commit()
        sequenceTimeRecorded(counter, receivedAt)
        val wroteSomething = counter.nextSequence - 1 > lastWrittenSequence
        lastWrittenSequence = counter.nextSequence - 1
        if (wroteSomething) {
            publishSnapshot(touched)
            mutableCommits.value = mutableCommits.value + 1
        }
        request.result.complete(written)
    }

    /** A22: the origin and row count of every bulk change's mark, for `value.revertBulk`'s footprint and `BulkIntact`. */
    private suspend fun recordBulkMarks(view: SqlStateView, marks: List<Pair<String, io.hiki.core.operations.BulkMarkOrigin>>) {
        for ((mark, origin) in marks) {
            val count = view.valuesMarked(mark).size.toLong()
            if (count == 0L) continue
            // property_id stays empty: the origin (type, page) is what the footprint and BulkIntact read.
            executor.executeBlocking(
                AccessSchema.INSERT_BULK_MARK,
                listOf(SqlValue.Text(mark), SqlValue.Text(origin.typeId.value), SqlValue.Null, SqlValue.textOrNull(origin.pageId?.value), SqlValue.Integer(count)),
            )
        }
    }

    /**
     * A22 (39): the formula follow-ups of a rename on targets the author couldn't see (and any other formula the rename
     * broke), planned by the server over the whole workspace and committed right after, as a server operation.
     */
    private suspend fun appendRenameFollowUps(rowWrites: List<RowWrite>, receivedAt: Instant, counter: SequenceCounter, touched: MutableSet<FeedScope>) {
        val changes = ServerRenameFollowUps.plan(executor, rowWrites)
        for (chunk in changes.chunked(io.hiki.core.operations.OperationLimits.MAX_CHANGES_PER_OPERATION)) {
            if (!appendServerOperation(chunk, receivedAt, counter, touched)) {
                log("rename follow-up not applicable (a bug)")
                return
            }
            counters.renameFollowUps.addAndFetch(chunk.size.toLong())
        }
    }

    /**
     * The healing pass of docs/comments.md §4.3 after [operation]: its `comment.reanchor`s committed right after, as a
     * server operation (author: system). A plan that doesn't apply (a bug) is logged and skipped; it never fails a push.
     */
    private suspend fun appendCommentHealing(
        view: SqlStateView,
        operation: Operation,
        rowWrites: List<RowWrite>,
        receivedAt: Instant,
        counter: SequenceCounter,
        touched: MutableSet<FeedScope>,
    ) {
        val changes = io.hiki.server.comments.ServerCommentHealing.plan(view, operation, rowWrites)
        for (chunk in changes.chunked(io.hiki.core.operations.OperationLimits.MAX_CHANGES_PER_OPERATION)) {
            if (!appendServerOperation(chunk, receivedAt, counter, touched)) log("comment healing not applicable (a bug): ${chunk.size} changes skipped")
        }
    }

    /**
     * docs/links.md "Snapshot labels": a default page-link label that was its target's title until [operation]'s
     * merged text delta (two devices refreshing it at once) gets that title back, committed right after as a server
     * operation ([io.hiki.server.links.ServerLinkSnapshots]).
     */
    private suspend fun appendLinkSnapshotRepair(
        view: SqlStateView,
        operation: Operation,
        rowWrites: List<RowWrite>,
        receivedAt: Instant,
        counter: SequenceCounter,
        touched: MutableSet<FeedScope>,
    ) {
        val changes = io.hiki.server.links.ServerLinkSnapshots.plan(view, operation, rowWrites)
        for (chunk in changes.chunked(io.hiki.core.operations.OperationLimits.MAX_CHANGES_PER_OPERATION)) {
            if (!appendServerOperation(chunk, receivedAt, counter, touched)) log("link snapshot repair not applicable (a bug): ${chunk.size} changes skipped")
        }
    }

    /** Applies [changes] as an operation of the server's own device (system principal: audited for scope only). */
    private suspend fun appendServerOperation(changes: List<Change>, receivedAt: Instant, counter: SequenceCounter, touched: MutableSet<FeedScope>): Boolean {
        val view = SqlStateView(executor)
        val serverDeviceSequence = (findDevice(serverDeviceId)?.lastDeviceSequence ?: 0) + 1
        val operation = Operation(
            operationId = OperationId.generate(),
            deviceId = serverDeviceId,
            deviceSequence = serverDeviceSequence,
            createdAt = receivedAt,
            changes = changes,
        )
        val serverSequence = counter.nextSequence
        // Lenient like the operation it follows (docs/rtc-r5.md §3.2): a block that operation took past the state limit
        // is reset only after these follow-ups, so a repair of it must not be refused for its size.
        val context = ApplyContext.confirmed(serverSequence, receivedAt, allowsOverLimitText = reseedSettings.enabled)
        return when (val result = applyOperation(view, operation, context)) {
            is ApplyResult.Rejected -> false
            is ApplyResult.Applied -> {
                for (write in result.rowWrites) accessIndex.applyRow(write.after)
                writeRows(view, result.rowWrites, serverSequence, touched)
                insertOperation(serverSequence, operation, receivedAt, SYSTEM_PRINCIPAL)
                upsertDevice(serverDeviceId, serverDeviceSequence, authorKey = SYSTEM_PRINCIPAL)
                counter.nextSequence++
                true
            }
        }
    }

    /**
     * Writes the rows of the operation at [serverSequence] and their feed entries (A18): each row's scope now and
     * `changed_at`, and a departure when a row changed scope (a block moved to another page). The scope is read after
     * all rows are written (a new description page is there before its blocks).
     */
    private suspend fun writeRows(view: SqlStateView, rowWrites: List<RowWrite>, serverSequence: Long, touched: MutableSet<FeedScope>) {
        for (rowWrite in rowWrites) {
            RowSql.writeRow(executor, rowWrite.after)
            noteShownFiles(rowWrite.after)
        }
        for (rowWrite in rowWrites) {
            val scope = feedScopeOf(rowWrite.after) { pageId -> view.page(pageId)?.descriptionOf }
            val kind = SqlValue.Text(rowWrite.entityKind.storageName)
            val id = SqlValue.Text(rowWrite.entityId)
            val previous = executor.queryBlocking(RowFeedSchema.SELECT_ROW_SCOPE, listOf(kind, id)) { row ->
                FeedScope(FeedScopeKind.fromStorageName(row.text(0)), row.text(1))
            }.firstOrNull()
            // A18 "Notifications": the scopes this commit touched, before and after (a row leaving a scope touches it).
            touched += scope
            if (previous != null) touched += previous
            if (previous != null && previous != scope) {
                executor.executeBlocking(
                    RowFeedSchema.INSERT_DEPARTURE,
                    listOf(kind, id, SqlValue.Text(previous.kind.storageName), SqlValue.Text(previous.id), SqlValue.Integer(serverSequence)),
                )
            }
            executor.executeBlocking(
                RowFeedSchema.UPSERT_ROW_VERSION,
                listOf(kind, id, SqlValue.Text(scope.kind.storageName), SqlValue.Text(scope.id), SqlValue.Integer(serverSequence)),
            )
        }
    }

    /** docs/files.md §5: a file put on a page is in use again at once, so its unused days never run on from before. */
    private fun noteShownFiles(row: io.hiki.core.model.Row) {
        if (row !is io.hiki.core.model.Block || row.deleted) return
        for (fileId in io.hiki.core.files.FileReferences.idsIn(row.text)) {
            executor.executeBlocking(io.hiki.server.files.FileSchema.MARK_REFERENCED, listOf(SqlValue.Text(fileId.value)))
        }
    }

    /**
     * Snapshots of iterations a move is bringing in (docs/iterations.md §14), by id: the save that names one stores it
     * instead of capturing the page. Staged right before that save is pushed ([stageIterationImport]).
     */
    private val stagedIterations = HashMap<io.hiki.core.iterations.IterationId, io.hiki.core.iterations.Snapshot>()
    private val stagedIterationsGuard = Mutex()

    internal suspend fun stageIterationImport(id: io.hiki.core.iterations.IterationId, snapshot: io.hiki.core.iterations.Snapshot?) {
        stagedIterationsGuard.withLock { if (snapshot == null) stagedIterations.remove(id) else stagedIterations[id] = snapshot }
    }

    internal val iterationStore: io.hiki.server.iterations.IterationStore by lazy { io.hiki.server.iterations.IterationStore(executor) }

    /**
     * docs/iterations.md §7.2, §14: completes the rows `page.saveIteration` wrote (the snapshot captured from the
     * confirmed state in this commit, as the author for the frozen rows), written again at the same sequence so the feed
     * carries the captured row; and releases the objects of iterations this operation deleted.
     */
    private suspend fun completeIterations(
        view: SqlStateView,
        rowWrites: List<RowWrite>,
        serverSequence: Long,
        receivedAt: Instant,
        policy: io.hiki.core.access.AccessPolicy,
        touched: MutableSet<FeedScope>,
    ) {
        val completed = ArrayList<RowWrite>()
        var rows: io.hiki.server.iterations.ServerFrozenRows? = null
        for (write in rowWrites) {
            val after = write.after as? io.hiki.core.model.PageIterationRow ?: continue
            val before = write.before as? io.hiki.core.model.PageIterationRow
            if (before != null && !before.deleted && after.deleted) iterationStore.release(before)
            if (before == null && !after.captured && !after.deleted) {
                val source = rows ?: io.hiki.server.iterations.ServerFrozenRows(policy, view, executor, receivedAt.toString().take(10)).also { rows = it }
                val imported = stagedIterationsGuard.withLock { stagedIterations.remove(after.id) }
                val captured = iterationStore.capture(view, after, serverSequence, receivedAt.toEpochMilliseconds(), source, imported)
                completed += RowWrite.of(after, captured)
            }
        }
        if (completed.isNotEmpty()) writeRows(view, completed, serverSequence, touched)
    }

    /**
     * Trash purging (`page.purge`, docs/accounts.md "Trash purging"): deletes every row of [pageIds]' subtrees for real
     * ([Purge.purgedRows]), with their `row_versions` entries and the pages' access entries, and records a departure
     * per row (its scope now: none). Replicas that held the pages lose their scopes in their next feed (the removal,
     * A21); nobody else hears of it. The freed database pages lower the quota usage (`storedBytes`).
     */
    private suspend fun purgeRows(view: SqlStateView, pageIds: List<io.hiki.core.model.PageId>, serverSequence: Long, touched: MutableSet<FeedScope>) {
        val rows = Purge.purgedRows(view, pageIds)
        for (row in rows) {
            if (row is io.hiki.core.model.PageIterationRow && !row.deleted) iterationStore.release(row)
            val kind = SqlValue.Text(row.entityKind.storageName)
            val id = SqlValue.Text(row.entityId)
            val previous = executor.queryBlocking(RowFeedSchema.SELECT_ROW_SCOPE, listOf(kind, id)) { scopeRow ->
                FeedScope(FeedScopeKind.fromStorageName(scopeRow.text(0)), scopeRow.text(1))
            }.firstOrNull()
            RowSql.deleteRow(executor, row.entityKind, row.entityId)
            accessIndex.removeRow(row)
            if (previous == null) continue
            touched += previous
            executor.executeBlocking(RowFeedSchema.DELETE_ROW_VERSION, listOf(kind, id))
            executor.executeBlocking(
                RowFeedSchema.INSERT_DEPARTURE,
                listOf(kind, id, SqlValue.Text(previous.kind.storageName), SqlValue.Text(previous.id), SqlValue.Integer(serverSequence)),
            )
        }
        val purgedPages = rows.filterIsInstance<io.hiki.core.model.Page>().map { it.id }
        purgedInCommit += purgedPages
        accessIndex.purgeAccess(purgedPages)
        for (pageId in purgedPages) executor.executeBlocking(AccessSchema.DELETE_PAGE_ENTRIES, listOf(SqlValue.Text(pageId.value)))
    }

    /**
     * §6.5: one server operation with a `block.create` per overwritten text (a label and a verbatim copy for a fenced
     * block, see [conflictCopyChanges]), right after the block (where it is now), and a `value.set` of an ad-hoc
     * `⚠ Conflict copy from <author>: <name>` property per overwritten text value (docs/properties.md §4.2). Every label
     * names the author of the copied text ([nameOf] its device: the block's last text writer, the value's writer; null:
     * the unnamed form). Nothing is copied if no text is lost: the overwritten text was empty or equals the new text.
     * [textCopies] are blocks holding text typed into a deleted block or deleted unseen (docs/rtc.md §2.5), each with its
     * author's name, copied right after it the same way. The copies reach devices as rows of the page (A22).
     */
    private suspend fun appendConflictCopies(
        overwritten: Collection<Block>,
        overwrittenValues: Collection<PropertyValueRow>,
        receivedAt: Instant,
        counter: SequenceCounter,
        touched: MutableSet<FeedScope>,
        textCopies: Collection<Pair<Block, String?>>,
        nameOf: suspend (DeviceId) -> String?,
    ) {
        val view = SqlStateView(executor)
        val blockCopies = overwritten.flatMap { before ->
            val current = view.block(before.id) ?: return@flatMap emptyList()
            if (before.text.isEmpty() || before.text == current.text) return@flatMap emptyList()
            val author = before.textDeviceId?.let { nameOf(it) }
            conflictCopyChanges(view, before.copy(pageId = current.pageId, position = current.position), author, BlockId::generate)
        } + textCopies.flatMap { (copy, author) -> conflictCopyChanges(view, copy, author, BlockId::generate) }
        val takenNames = HashSet<String>()
        val valueCopies = overwrittenValues.mapNotNull { before ->
            val current = view.value(before.pageId, before.path) ?: return@mapNotNull null
            if (!current.deleted && current.value == before.value) return@mapNotNull null
            valueConflictCopyChange(view, before, before.deviceId?.let { nameOf(it) }, takenNames)
        }
        val changes = blockCopies + valueCopies
        if (changes.isEmpty()) return
        // Conflict copies are server-generated rows on the same page (A22): they reach exactly the page's viewers.
        if (appendServerOperation(changes, receivedAt, counter, touched)) counters.conflictCopies.addAndFetch(1)
        else log("conflict copy not applicable (a bug)")
    }

    /**
     * A18 step 5 on the writer: creates a new replica, or acknowledges the presented generation (the older one and any
     * stale pending one are deleted), stores the next generation when the scopes changed, and the feed's statistics.
     * Returns the generation the end line's cursor names.
     */
    private fun runRecordFeed(request: WriterRequest.RecordFeed) {
        try {
            val generation = transacter.transactionWithResult { recordFeed(request) }
            request.result.complete(generation)
        } catch (failure: Exception) {
            request.result.completeExceptionally(failure)
        }
    }

    /**
     * Keeps the newest [REPLICAS_PER_DEVICE] replicas of [principalKey]'s device [deviceId] and the newest
     * [REPLICAS_PER_PRINCIPAL] of [principalKey] overall; older ones go with their scopes (security review 2026-11-28 S4:
     * every full feed added one, kept 90 days). A dropped replica's cursor is refused, and its client takes a full feed.
     * An anonymous link principal stands for every visitor of its link, so it keeps [REPLICAS_PER_LINK].
     */
    private fun pruneReplicas(principalKey: String, deviceId: String) {
        val principal = SqlValue.Text(principalKey)
        val device = SqlValue.Text(deviceId)
        val perPrincipal = if (principalKey.startsWith(LocalPrincipals.LINK_PREFIX)) REPLICAS_PER_LINK else REPLICAS_PER_PRINCIPAL
        val limits = listOf(
            "principal_key = ? AND device_id = ?" to listOf(principal, device, SqlValue.Integer(REPLICAS_PER_DEVICE.toLong())),
            "principal_key = ?" to listOf(principal, SqlValue.Integer(perPrincipal.toLong())),
        )
        for ((condition, arguments) in limits) {
            val older = "SELECT id FROM replicas WHERE $condition ORDER BY last_feed_at DESC, created_at DESC LIMIT -1 OFFSET ?"
            executor.executeBlocking("DELETE FROM replica_scopes WHERE replica_id IN ($older)", arguments)
            executor.executeBlocking("DELETE FROM replicas WHERE id IN ($older)", arguments)
        }
    }

    private fun recordFeed(request: WriterRequest.RecordFeed): Long {
        val replica = SqlValue.Text(request.replicaId)
        val nowMillis = clock.now().toEpochMilliseconds()
        val acknowledged = if (request.isNew) {
            // A replica created by a refused cursor may already exist (another device's? never: ids are fresh).
            executor.executeBlocking("DELETE FROM replica_scopes WHERE replica_id = ?", listOf(replica))
            executor.executeBlocking(
                "INSERT OR REPLACE INTO replicas(id, principal_key, device_id, mode, acked_generation, pending_generation, " +
                    "created_at, last_feed_at) VALUES (?, ?, ?, ?, 0, NULL, ?, ?)",
                listOf(
                    replica, SqlValue.Text(request.principalKey), SqlValue.Text(request.deviceId), SqlValue.Text(MODE_FULL),
                    SqlValue.Integer(nowMillis), SqlValue.Integer(nowMillis),
                ),
            )
            pruneReplicas(request.principalKey, request.deviceId)
            0L
        } else {
            val presented = request.presentedGeneration
            executor.executeBlocking(
                "UPDATE replicas SET acked_generation = ?, pending_generation = NULL WHERE id = ?",
                listOf(SqlValue.Integer(presented), replica),
            )
            executor.executeBlocking(
                "DELETE FROM replica_scopes WHERE replica_id = ? AND generation <> ?",
                listOf(replica, SqlValue.Integer(presented)),
            )
            presented
        }
        var generation = acknowledged
        val plan: FeedPlan = request.plan
        if (plan.changesScopes || request.levelsChanged) {
            generation = acknowledged + 1
            executor.executeBlocking(
                "INSERT INTO replica_scopes(replica_id, generation, scope_kind, scope_id, level) " +
                    "SELECT replica_id, ?, scope_kind, scope_id, level FROM replica_scopes WHERE replica_id = ? AND generation = ?",
                listOf(SqlValue.Integer(generation), replica, SqlValue.Integer(acknowledged)),
            )
            for (scope in plan.removed) {
                executor.executeBlocking(
                    "DELETE FROM replica_scopes WHERE replica_id = ? AND generation = ? AND scope_kind = ? AND scope_id = ?",
                    listOf(replica, SqlValue.Integer(generation), SqlValue.Text(scope.kind.storageName), SqlValue.Text(scope.id)),
                )
            }
            // The levels the feed told: added scopes, and kept ones whose level moved (the rest are copied above).
            for ((scope, level) in request.levels) {
                executor.executeBlocking(
                    "INSERT OR REPLACE INTO replica_scopes(replica_id, generation, scope_kind, scope_id, level) VALUES (?, ?, ?, ?, ?)",
                    listOf(replica, SqlValue.Integer(generation), SqlValue.Text(scope.kind.storageName), SqlValue.Text(scope.id), SqlValue.Text(level.storageName)),
                )
            }
            executor.executeBlocking(
                "UPDATE replicas SET pending_generation = ? WHERE id = ?",
                listOf(SqlValue.Integer(generation), replica),
            )
        }
        executor.executeBlocking(
            "UPDATE replicas SET last_feed_at = ?, last_through_sequence = ?, last_feed_rows = ?, last_feed_removals = ?, " +
                "feed_count = feed_count + 1 WHERE id = ?",
            listOf(
                SqlValue.Integer(nowMillis), SqlValue.Integer(request.throughSequence), SqlValue.Integer(request.rowCount),
                SqlValue.Integer(request.removalCount), replica,
            ),
        )
        return generation
    }

    private fun runCompaction(request: WriterRequest.Compact) {
        try {
            // Departures are dated through `sequence_times` (R5.1), not the log.
            pruneFeedBookkeeping(request.feedRetention, request.replicaRetention, request.maxAge)
            val compacted = compactLog(request.maxOperations, request.maxAge)
            request.result.complete(compacted)
        } catch (failure: Exception) {
            request.result.completeExceptionally(failure)
        }
    }

    private fun compactLog(maxOperations: Long, maxAge: Duration): Long {
        val latest = lastWrittenSequence
        val current = mutableCompactedBefore.value
        if (latest == 0L) return current
        // The newest [maxOperations] rows the log holds (R5.1: typing pruned after 7 days leaves gaps, so count rows,
        // not sequences); the bound by sequences is checked first, so the row count runs only when the cap can bite.
        val byCount = when {
            latest - current + 1 <= maxOperations -> 0L
            maxOperations <= 0 -> latest + 1
            else -> executor.queryBlocking(
                "SELECT server_sequence FROM operations ORDER BY server_sequence DESC LIMIT 1 OFFSET ?",
                listOf(SqlValue.Integer(maxOperations - 1)),
            ) { it.long(0) }.firstOrNull() ?: 0L
        }
        val byAge = firstSequenceCommittedFrom(clock.now().toEpochMilliseconds() - maxAge.inWholeMilliseconds) ?: latest
        val target = minOf(maxOf(byCount, byAge), latest)
        if (target <= current) return current
        transacter.transaction {
            // Remember, per device, which sequences are gone, so a late resend still counts as a duplicate.
            executor.executeBlocking(
                """UPDATE devices SET compacted_device_sequence = MAX(compacted_device_sequence, COALESCE(
                    (SELECT MAX(device_sequence) FROM operations
                     WHERE operations.device_id = devices.device_id AND server_sequence < ?), 0))""",
                listOf(SqlValue.Integer(target)),
            )
            executor.executeBlocking("DELETE FROM operations WHERE server_sequence < ?", listOf(SqlValue.Integer(target)))
            executor.executeBlocking(
                ServerSchema.UPSERT_META,
                listOf(SqlValue.Text(ServerSchema.COMPACTED_BEFORE_KEY), SqlValue.Text(target.toString())),
            )
        }
        mutableCompactedBefore.value = target
        log("compacted the operation log below sequence $target")
        return target
    }

    /**
     * Drops row departures and replicas older than [retention] (A18), and the dating rows and page activity older than
     * the longer of [retention] and [logAge] (R5.1). Departures are dated by `sequence_times` (the first sequence of
     * each minute with commits): those committed in a minute before the cutoff go once the dating reaches back past
     * it. Before schema 20 they were dated by the log, so a log shortened by its operation count (or, with R5.1, by
     * pruned typing) never let them go and `row_departures` grew forever.
     */
    private fun pruneFeedBookkeeping(retention: Duration, replicaRetention: Duration, logAge: Duration) {
        val nowMillis = clock.now().toEpochMilliseconds()
        val cutoffMillis = nowMillis - retention.inWholeMilliseconds
        val replicaCutoffMillis = nowMillis - replicaRetention.inWholeMilliseconds
        val datingCutoffMinute = (nowMillis - maxOf(retention, logAge).inWholeMilliseconds) / LogRetentionSchema.MILLIS_PER_MINUTE
        val cutoffMinute = cutoffMillis / LogRetentionSchema.MILLIS_PER_MINUTE
        val reachesBack = executor.queryBlocking(LogRetentionSchema.HAS_MINUTE_BEFORE, listOf(SqlValue.Integer(cutoffMinute))) { it.long(0) == 1L }.first()
        transacter.transaction {
            if (reachesBack) {
                // Every sequence below it was committed before the cutoff's minute; none committed since: all of them.
                val keptFrom = firstSequenceCommittedFrom(cutoffMillis) ?: (lastWrittenSequence + 1)
                if (keptFrom > departuresKeptFrom) {
                    executor.executeBlocking("DELETE FROM row_departures WHERE at < ?", listOf(SqlValue.Integer(keptFrom)))
                    executor.executeBlocking(
                        ServerSchema.UPSERT_META,
                        listOf(SqlValue.Text(DEPARTURES_KEPT_FROM_KEY), SqlValue.Text(keptFrom.toString())),
                    )
                    departuresKeptFrom = keptFrom
                }
            }
            executor.executeBlocking(
                "DELETE FROM replica_scopes WHERE replica_id IN (SELECT id FROM replicas WHERE last_feed_at < ?)",
                listOf(SqlValue.Integer(replicaCutoffMillis)),
            )
            executor.executeBlocking("DELETE FROM replicas WHERE last_feed_at < ?", listOf(SqlValue.Integer(replicaCutoffMillis)))
            executor.executeBlocking(LogRetentionSchema.PRUNE_SEQUENCE_TIMES, listOf(SqlValue.Integer(datingCutoffMinute)))
            executor.executeBlocking(
                LogRetentionSchema.PRUNE_PAGE_ACTIVITY,
                listOf(SqlValue.Integer(datingCutoffMinute * LogRetentionSchema.MILLIS_PER_MINUTE)),
            )
        }
    }

    /**
     * The first sequence committed in [cutoffMillis]'s minute or later (null: none), from `sequence_times`: every
     * smaller sequence was committed before that minute began. Minute steps keep up to a minute more than asked.
     */
    private fun firstSequenceCommittedFrom(cutoffMillis: Long): Long? = executor.queryBlocking(
        LogRetentionSchema.FIRST_SEQUENCE_FROM_MINUTE,
        listOf(SqlValue.Integer(cutoffMillis / LogRetentionSchema.MILLIS_PER_MINUTE)),
    ) { row -> if (row.isNull(0)) null else row.long(0) }.first()

    private class StoredReplica(
        val id: String,
        val principalKey: String,
        val deviceId: String?,
        val ackedGeneration: Long,
        val pendingGeneration: Long?,
    )

    private fun loadReplica(replicaId: String): StoredReplica? = executor.queryBlocking(
        "SELECT id, principal_key, device_id, acked_generation, pending_generation FROM replicas WHERE id = ?",
        listOf(SqlValue.Text(replicaId)),
    ) { row ->
        StoredReplica(row.text(0), row.text(1), row.textOrNull(2), row.long(3), if (row.isNull(4)) null else row.long(4))
    }.firstOrNull()

    /** A CVR generation: its scopes with the level the replica was told (null: not known, stored before M8.3). */
    private fun loadScopes(replicaId: String, generation: Long): Map<FeedScope, ScopeLevel?> = executor.queryBlocking(
        "SELECT scope_kind, scope_id, level FROM replica_scopes WHERE replica_id = ? AND generation = ?",
        listOf(SqlValue.Text(replicaId), SqlValue.Integer(generation)),
    ) { row ->
        FeedScope(FeedScopeKind.fromStorageName(row.text(0)), row.text(1)) to (if (row.isNull(2)) null else ScopeLevel.fromStorageName(row.text(2)))
    }.toMap(HashMap())

    private fun scopesJson(scopes: Set<FeedScope>): String =
        JsonArray(scopes.map { JsonArray(listOf(JsonPrimitive(it.kind.storageName), JsonPrimitive(it.id))) }).toString()

    private fun findOperationSequence(operationId: OperationId): Long? = executor.queryBlocking(
        "SELECT server_sequence FROM operations WHERE operation_id = ?",
        listOf(SqlValue.Text(operationId.value)),
    ) { it.long(0) }.firstOrNull()

    private fun findRejection(operationId: OperationId): PushResult.Rejected? = executor.queryBlocking(
        "SELECT reason, detail FROM rejected_operations WHERE operation_id = ?",
        listOf(SqlValue.Text(operationId.value)),
    ) { row -> PushResult.Rejected(reasonFromName(row.text(0)), row.text(1)) }.firstOrNull()

    /**
     * What the server knows of [deviceId]'s pushes **in this incarnation**: after a restore (A33) a device is new
     * again, so its outbox (whose head may be far past what the restored database saw) is accepted, not refused as out
     * of order. Operations the restored log still has are recognised by their id as duplicates.
     */
    private fun findDevice(deviceId: DeviceId): DeviceProgress? = executor.queryBlocking(
        "SELECT last_device_sequence, compacted_device_sequence FROM devices WHERE device_id = ? AND incarnation = ?",
        listOf(SqlValue.Text(deviceId.value), SqlValue.Text(incarnation)),
    ) { row -> DeviceProgress(row.long(0), row.long(1)) }.firstOrNull()

    /**
     * Records [deviceId]'s progress. [authorKey]: the principal of a **logged** operation (R5.1: `devices.author_id`, the
     * newest one's, read by conflict-copy labels and file uploaders without the log); null for a rejection (keeps it).
     * [ownerKey]: the pushing principal, kept as `devices.principal_key` by the first push that names one (S1).
     */
    private fun upsertDevice(deviceId: DeviceId, deviceSequence: Long, authorKey: String? = null, ownerKey: String? = null) = executor.executeBlocking(
        "INSERT INTO devices(device_id, last_device_sequence, incarnation, author_id, principal_key) VALUES (?, ?, ?, ?, ?) " +
            "ON CONFLICT(device_id) DO UPDATE SET last_device_sequence = excluded.last_device_sequence, " +
            "incarnation = excluded.incarnation, author_id = COALESCE(excluded.author_id, devices.author_id), " +
            "principal_key = COALESCE(devices.principal_key, excluded.principal_key)",
        listOf(
            SqlValue.Text(deviceId.value), SqlValue.Integer(deviceSequence), SqlValue.Text(incarnation),
            authorKey?.let { SqlValue.Text(it) } ?: SqlValue.Null,
            ownerKey?.let { SqlValue.Text(it) } ?: SqlValue.Null,
        ),
    )

    /** The principal [deviceId] belongs to (`devices.principal_key`), or null: new, or not bound yet (S1). */
    private fun ownerOfDevice(deviceId: DeviceId): String? = executor.queryBlocking(
        "SELECT principal_key FROM devices WHERE device_id = ?",
        listOf(SqlValue.Text(deviceId.value)),
    ) { if (it.isNull(0)) null else it.text(0) }.firstOrNull()

    /** True if [principalKey] may push with [deviceId]: a device nobody owns yet, or its own (S1). */
    private fun mayPushAs(deviceId: DeviceId, principalKey: String): Boolean = ownerOfDevice(deviceId).let { it == null || it == principalKey }

    /** Writer only: [deviceId] pushed as [principalKey] (with [sessionId], if any); see [deviceAuthors]. */
    private fun rememberDeviceAuthor(deviceId: DeviceId, principalKey: String, sessionId: String?) {
        deviceAuthors.remove(deviceId)
        deviceAuthors[deviceId] = principalKey to sessionId
        if (deviceAuthors.size > MAX_REMEMBERED_DEVICE_AUTHORS) deviceAuthors.remove(deviceAuthors.keys.first())
    }

    /**
     * The principal of [deviceId]'s newest logged operation, or null (never logged one, or only before schema 20 and
     * compacted away). R5.1: `devices.author_id`, kept by the writer with every logged operation, so a device whose
     * typing was pruned from the log (7 days) still names its copies.
     */
    private fun authorKeyOfDevice(deviceId: DeviceId): String? = executor.queryBlocking(
        "SELECT author_id FROM devices WHERE device_id = ?",
        listOf(SqlValue.Text(deviceId.value)),
    ) { if (it.isNull(0)) null else it.text(0) }.firstOrNull()

    /** The display name of whoever wrote with [deviceId] (docs/rtc.md §2.5 "Labels"), or null when it isn't known. */
    private suspend fun authorNameOfDevice(deviceId: DeviceId): String? {
        if (deviceId == serverDeviceId) return null
        val (principalKey, sessionId) = deviceAuthors[deviceId] ?: (authorKeyOfDevice(deviceId)?.let { it to null } ?: return null)
        if (principalKey == SYSTEM_PRINCIPAL) return null
        return conflictAuthorNames.nameOf(principalKey, sessionId)
    }

    /** Appends to the log; [authorKey] (the principal, A22 history) goes into `author_id`. */
    private fun insertOperation(serverSequence: Long, operation: Operation, receivedAt: Instant, authorKey: String) = executor.executeBlocking(
        "INSERT INTO operations(server_sequence, operation_id, device_id, device_sequence, author_id, received_at, " +
            "operation_json) VALUES (?, ?, ?, ?, ?, ?, ?)",
        listOf(
            SqlValue.Integer(serverSequence),
            SqlValue.Text(operation.operationId.value),
            SqlValue.Text(operation.deviceId.value),
            SqlValue.Integer(operation.deviceSequence),
            SqlValue.Text(authorKey),
            SqlValue.Integer(receivedAt.toEpochMilliseconds()),
            SqlValue.Text(HikiJson.server.encodeToString(Operation.serializer(), operation)),
        ),
    )

    /** Stores a rejection as its device may hear it (already redacted for principals who aren't complete). */
    private fun insertRejection(operation: Operation, reason: RejectionReason, detail: String, receivedAt: Instant) =
        executor.executeBlocking(
            "INSERT OR REPLACE INTO rejected_operations(operation_id, device_id, device_sequence, reason, detail, " +
                "received_at) VALUES (?, ?, ?, ?, ?, ?)",
            listOf(
                SqlValue.Text(operation.operationId.value),
                SqlValue.Text(operation.deviceId.value),
                SqlValue.Integer(operation.deviceSequence),
                SqlValue.Text(reasonName(reason)),
                SqlValue.Text(detail),
                SqlValue.Integer(receivedAt.toEpochMilliseconds()),
            ),
        )

    /**
     * An access command on the writer (A13, A21): authorized against the current access state, written to the access
     * tables and `access_log` in one transaction, then the new snapshot is published and the replicas whose
     * visibility changed are nudged.
     */
    private fun runAccessCommand(request: WriterRequest.Access) {
        val mark = accessIndex.mark()
        try {
            val result = transacter.transactionWithResult {
                val facts = principals.factsOf(request.actorKey, accessIndex.access, accessIndex.settings)
                val authorized = if (request.preAuthorized) CommandVerdict.Allowed else AccessPolicy(facts, accessIndex).authorize(request.command)
                // guest-accounts.md ★Q5: caps no authorization lifts, after it (a caller who may not share learns nothing).
                val verdict = if (authorized == CommandVerdict.Allowed) principals.capRefusalOf(request.command)?.let { CommandVerdict.Refused(it) } ?: authorized else authorized
                when (verdict) {
                    is CommandVerdict.Refused -> AccessCommandResult.Refused(verdict.reason)
                    CommandVerdict.Allowed -> {
                        writeAccessCommand(request.actorKey, request.command)
                        accessIndex.applyAccess(request.command)
                        AccessCommandResult.Applied
                    }
                }
            }
            if (result == AccessCommandResult.Applied) {
                accessIndex.commit()
                accessVersion = executor.queryBlocking(AccessSchema.SELECT_ACCESS_VERSION) { it.long(0) }.first()
                log("access command ${request.command.describe()} by ${request.actorKey.substringBefore(':')}")
                publishSnapshot(emptySet())
            }
            request.result.complete(result)
        } catch (failure: Exception) {
            accessIndex.rollbackTo(mark)
            request.result.completeExceptionally(failure)
        }
    }

    private class BatchRefused(val reason: io.hiki.core.access.CommandRefusalReason) : RuntimeException()

    /** [applyAccessCommands] on the writer: progressive authorization, one transaction, one snapshot; all or nothing. */
    private fun runAccessBatch(request: WriterRequest.AccessBatch) {
        val mark = accessIndex.mark()
        try {
            val result: AccessCommandResult = try {
                transacter.transactionWithResult<AccessCommandResult> {
                    for (command in request.commands) {
                        val facts = principals.factsOf(request.actorKey, accessIndex.access, accessIndex.settings)
                        val authorized = AccessPolicy(facts, accessIndex).authorize(command)
                        val verdict = if (authorized == CommandVerdict.Allowed) principals.capRefusalOf(command)?.let { CommandVerdict.Refused(it) } ?: authorized else authorized
                        when (verdict) {
                            is CommandVerdict.Refused -> throw BatchRefused(verdict.reason)
                            CommandVerdict.Allowed -> {
                                writeAccessCommand(request.actorKey, command)
                                accessIndex.applyAccess(command)
                            }
                        }
                    }
                    AccessCommandResult.Applied
                }
            } catch (refused: BatchRefused) {
                accessIndex.rollbackTo(mark)
                AccessCommandResult.Refused(refused.reason)
            }
            if (result == AccessCommandResult.Applied) {
                accessIndex.commit()
                accessVersion = executor.queryBlocking(AccessSchema.SELECT_ACCESS_VERSION) { it.long(0) }.first()
                log("access batch of ${request.commands.size} (${request.commands.joinToString { it.describe() }}) by ${request.actorKey.substringBefore(':')}")
                publishSnapshot(emptySet())
            }
            request.result.complete(result)
        } catch (failure: Exception) {
            accessIndex.rollbackTo(mark)
            request.result.completeExceptionally(failure)
        }
    }

    /** [runOnWriter] and [setAgentsAllowed]: one transaction; a new snapshot if the access index changed. */
    private fun runTask(request: WriterRequest.Task) {
        val mark = accessIndex.mark()
        val versionBefore = accessIndex.version
        try {
            val result = transacter.transactionWithResult { request.block() }
            accessIndex.commit()
            if (accessIndex.version != versionBefore) {
                log("workspace settings changed")
                publishSnapshot(emptySet())
            }
            request.result.complete(result)
        } catch (failure: Exception) {
            accessIndex.rollbackTo(mark)
            request.result.completeExceptionally(failure)
        }
    }

    /** A fresh snapshot of the same access state (new identity: caches start over), then the notifier decides. */
    private fun runRefreshPrincipals(request: WriterRequest.RefreshPrincipals) {
        try {
            val snapshot = AccessSnapshot(lastWrittenSequence, accessVersion, accessIndex.freeze())
            snapshots.value = snapshot
            notifier.committed(emptySet(), snapshot)
            request.done.complete(Unit)
        } catch (failure: Exception) {
            request.done.completeExceptionally(failure)
        }
    }

    private fun subjectKeys(subject: io.hiki.core.access.Subject): List<SqlValue> =
        listOf(SqlValue.Text(SubjectColumns.kind(subject)), SqlValue.Text(SubjectColumns.id(subject)))

    private fun writeAccessCommand(actorKey: String, command: AccessCommand) {
        val nowMillis = clock.now().toEpochMilliseconds()
        when (command) {
            is AccessCommand.SetEntry -> {
                val keys = listOf(SqlValue.Text(command.pageId.value), SqlValue.Text(SubjectColumns.kind(command.subject)), SqlValue.Text(SubjectColumns.id(command.subject)))
                val level = command.level
                if (level == null) {
                    executor.executeBlocking(AccessSchema.DELETE_ENTRY, keys)
                } else {
                    val propertyAccess = command.propertyAccess?.takeIf { command.subject.carriesPropertyAccess }
                    executor.executeBlocking(
                        AccessSchema.UPSERT_ENTRY,
                        keys + listOf(
                            SqlValue.Text(level.storageName()), SqlValue.Text(actorKey), SqlValue.Integer(nowMillis),
                            propertyAccess?.let { SqlValue.Text(it.wireName) } ?: SqlValue.Null,
                            // Before applying: null keeps the own entry's flag (core `pageAgentFlagAfter`).
                            SqlValue.Integer(if (accessIndex.access.pageAgentFlagAfter(command)) 1L else 0L),
                        ),
                    )
                }
            }
            is AccessCommand.SetTypeGrant -> {
                val keys = listOf(SqlValue.Text(command.typeId.value), SqlValue.Text(SubjectColumns.kind(command.subject)), SqlValue.Text(SubjectColumns.id(command.subject)))
                if (command.schema == io.hiki.core.access.SchemaLevel.None && command.pages == io.hiki.core.access.AccessLevel.None) {
                    executor.executeBlocking(AccessSchema.DELETE_GRANT, keys)
                } else {
                    executor.executeBlocking(AccessSchema.UPSERT_GRANT, keys + listOf(SqlValue.Text(command.schema.storageName()), SqlValue.Text(command.pages.storageName())))
                }
            }
            is AccessCommand.SetMember -> executor.executeBlocking(
                AccessSchema.UPSERT_MEMBER,
                listOf(SqlValue.Text(command.userId.value), SqlValue.Text(command.role.storageName()), SqlValue.Text(actorKey), SqlValue.Integer(nowMillis)),
            )
            is AccessCommand.RemoveMember -> {
                executor.executeBlocking(AccessSchema.DELETE_MEMBER, listOf(SqlValue.Text(command.userId.value)))
                executor.executeBlocking(AccessSchema.DELETE_AGENT_ADDER, subjectKeys(io.hiki.core.access.Subject.User(command.userId)))
            }
            is AccessCommand.RemoveUserAccess -> {
                val user = listOf(SqlValue.Text(command.userId.value))
                executor.executeBlocking(AccessSchema.DELETE_MEMBER, user)
                executor.executeBlocking(AccessSchema.DELETE_USER_ENTRIES, user)
                executor.executeBlocking(AccessSchema.DELETE_USER_GRANTS, user)
                executor.executeBlocking(AccessSchema.DELETE_AGENT_ADDER, subjectKeys(io.hiki.core.access.Subject.User(command.userId)))
            }
            is AccessCommand.SetGroupRole -> {
                val role = command.role
                if (role == null) {
                    executor.executeBlocking(AccessSchema.DELETE_GROUP_ROLE, listOf(SqlValue.Text(command.groupId.value)))
                } else {
                    executor.executeBlocking(
                        AccessSchema.UPSERT_GROUP_ROLE,
                        listOf(SqlValue.Text(command.groupId.value), SqlValue.Text(role.storageName()), SqlValue.Text(actorKey), SqlValue.Integer(nowMillis)),
                    )
                }
            }
            is AccessCommand.RemoveGroupAccess -> {
                val group = listOf(SqlValue.Text(command.groupId.value))
                executor.executeBlocking(AccessSchema.DELETE_GROUP_ROLE, group)
                executor.executeBlocking(AccessSchema.DELETE_GROUP_ENTRIES, group)
                executor.executeBlocking(AccessSchema.DELETE_GROUP_GRANTS, group)
                executor.executeBlocking(AccessSchema.DELETE_AGENT_ADDER, subjectKeys(io.hiki.core.access.Subject.Group(command.groupId)))
            }
            is AccessCommand.Block -> executor.executeBlocking(
                AccessSchema.UPSERT_BLOCK,
                listOf(
                    SqlValue.Text(command.userId.value), SqlValue.Text(actorKey), SqlValue.Integer(nowMillis),
                    command.note?.let { SqlValue.Text(it) } ?: SqlValue.Null,
                ),
            )
            is AccessCommand.Unblock -> executor.executeBlocking(AccessSchema.DELETE_BLOCK, listOf(SqlValue.Text(command.userId.value)))
            is AccessCommand.SetMayAddAgents -> when {
                // Only people and groups hold the flag (authorization refuses others; as AccessState.applying, a no-op).
                !command.subject.mayHoldAgentFlag() -> Unit
                command.allowed -> executor.executeBlocking(
                    AccessSchema.UPSERT_AGENT_ADDER,
                    subjectKeys(command.subject) + listOf(SqlValue.Text(actorKey), SqlValue.Integer(nowMillis)),
                )
                else -> executor.executeBlocking(AccessSchema.DELETE_AGENT_ADDER, subjectKeys(command.subject))
            }
            is AccessCommand.SetAgentGrant -> {
                val agent = listOf(SqlValue.Text(command.agentId.value))
                val level = command.level?.takeIf { it > io.hiki.core.access.AccessLevel.None }?.let { minOf(it, io.hiki.core.access.AGENT_MAX_LEVEL) }
                if (level == null) {
                    executor.executeBlocking(AccessSchema.DELETE_AGENT_GRANT, agent)
                } else {
                    executor.executeBlocking(AccessSchema.UPSERT_AGENT_GRANT, agent + listOf(SqlValue.Text(level.storageName()), SqlValue.Text(actorKey), SqlValue.Integer(nowMillis)))
                }
            }
            is AccessCommand.RemoveAgentAccess -> {
                val agent = listOf(SqlValue.Text(command.agentId.value))
                executor.executeBlocking(AccessSchema.DELETE_AGENT_GRANT, agent)
                executor.executeBlocking(AccessSchema.DELETE_AGENT_ENTRIES, agent)
                executor.executeBlocking(AccessSchema.DELETE_AGENT_TYPE_GRANTS, agent)
            }
        }
        // A block's note is the admin's own reminder: it stays in `access_blocks`, never in the log (GR13).
        val logged = if (command is AccessCommand.Block) command.copy(note = null) else command
        executor.executeBlocking(
            AccessSchema.INSERT_LOG,
            listOf(
                SqlValue.Integer(lastWrittenSequence), SqlValue.Text(actorKey), SqlValue.Integer(nowMillis),
                SqlValue.Text(HikiJson.server.encodeToString(AccessCommand.serializer(), logged)),
            ),
        )
    }

    /**
     * Publishes the access state after a commit or an access command (A18 step 1): a new immutable snapshot at
     * ([lastWrittenSequence], [accessVersion]) (a fresh copy only if anything resolution reads changed), then the
     * commit's [touched] scopes to the notifier and the conflated commit pulse.
     */
    private fun publishSnapshot(touched: Set<FeedScope>, live: LiveCollector? = null) {
        val previous = snapshots.value
        val tree = if (accessIndex.version == publishedIndexVersion) previous.tree else accessIndex.freeze()
        publishedIndexVersion = accessIndex.version
        val snapshot = AccessSnapshot(lastWrittenSequence, accessVersion, tree)
        snapshots.value = snapshot
        // RTC R3: the live relay runs at this snapshot (a revoke in this commit already stops it), before the nudges,
        // which become lazy for sockets that got every row of a scope live. A failing relay only costs speed.
        val delivered = if (live != null && live.candidates.isNotEmpty()) {
            try {
                liveRelay?.relay(this, live.candidates.toList(), live.otherScopes.toSet()).orEmpty()
            } catch (failure: Exception) {
                log("live relay failed: ${failure::class.simpleName}")
                emptyMap()
            }
        } else {
            emptyMap()
        }
        notifier.committed(touched, snapshot, delivered)
    }

    /**
     * R5.1: dates the commit in `sequence_times` (inside its transaction) when it is the first commit of its minute
     * that wrote a sequence; one primary-key insert a minute, nothing for the other commits.
     */
    private fun recordSequenceTime(counter: SequenceCounter, receivedAt: Instant) {
        val firstSequence = lastWrittenSequence + 1
        if (counter.nextSequence <= firstSequence) return
        val minute = receivedAt.toEpochMilliseconds() / LogRetentionSchema.MILLIS_PER_MINUTE
        if (minute == recordedMinute) return
        executor.executeBlocking(LogRetentionSchema.RECORD_SEQUENCE_TIME, listOf(SqlValue.Integer(minute), SqlValue.Integer(firstSequence)))
    }

    /** After a successful commit: the minute [recordSequenceTime] dated (a rolled-back insert is retried next commit). */
    private fun sequenceTimeRecorded(counter: SequenceCounter, receivedAt: Instant) {
        if (counter.nextSequence > lastWrittenSequence + 1) recordedMinute = receivedAt.toEpochMilliseconds() / LogRetentionSchema.MILLIS_PER_MINUTE
    }

    private fun queryLatestSequence(): Long =
        executor.queryBlocking("SELECT COALESCE(MAX(server_sequence), 0) FROM operations") { it.long(0) }.first()

    private fun readMetaLong(key: String): Long? =
        executor.queryBlocking(ServerSchema.SELECT_META, listOf(SqlValue.Text(key))) { it.text(0) }.firstOrNull()?.toLongOrNull()

    private fun rememberPush(deviceId: String, at: Instant) {
        lastPushAt.update { times -> times + (deviceId to at.toEpochMilliseconds()) }
    }

    /** Stops accepting writes, lets the writer finish its current commit, then closes the database. */
    override fun close() {
        requests.close()
        runBlocking { writer.join() }
        writerContext.close()
        driver.close()
    }

    private class SequenceCounter(var nextSequence: Long)

    private class Counters {
        val feedsServed = AtomicLong(0)
        val fullFeeds = AtomicLong(0)
        val feedRowsSent = AtomicLong(0)
        val feedRemovalsSent = AtomicLong(0)
        val feedsAborted = AtomicLong(0)
        val cursorsRefused = AtomicLong(0)
        val staleCursors = AtomicLong(0)
        val accepted = AtomicLong(0)
        val duplicates = AtomicLong(0)
        val rejected = AtomicLong(0)
        val outOfOrder = AtomicLong(0)
        val conflictCopies = AtomicLong(0)
        val footprintViolations = AtomicLong(0)
        val staleSnapshots = AtomicLong(0)
        val renameFollowUps = AtomicLong(0)

        fun snapshot() = SyncCounters(
            feedsServed.load(), fullFeeds.load(), feedRowsSent.load(), feedRemovalsSent.load(), feedsAborted.load(),
            cursorsRefused.load(), staleCursors.load(), accepted.load(), duplicates.load(), rejected.load(),
            outOfOrder.load(), conflictCopies.load(), footprintViolations.load(), staleSnapshots.load(), renameFollowUps.load(),
        )
    }

    private sealed interface WriterRequest {
        fun fail(failure: Throwable)

        class Task(val block: () -> Any?) : WriterRequest {
            val result = CompletableDeferred<Any?>()
            override fun fail(failure: Throwable) {
                result.completeExceptionally(failure)
            }
        }

        class Push(
            val operations: List<Operation>,
            val principalKey: String,
            val originSocketId: Long? = null,
            val system: Boolean = false,
            val sessionId: String? = null,
        ) : WriterRequest {
            val results = CompletableDeferred<List<PushResult>>()
            override fun fail(failure: Throwable) {
                results.completeExceptionally(failure)
            }
        }

        class Access(val actorKey: String, val command: AccessCommand, val preAuthorized: Boolean = false) : WriterRequest {
            val result = CompletableDeferred<AccessCommandResult>()
            override fun fail(failure: Throwable) {
                result.completeExceptionally(failure)
            }
        }

        class AccessBatch(val actorKey: String, val commands: List<AccessCommand>) : WriterRequest {
            val result = CompletableDeferred<AccessCommandResult>()
            override fun fail(failure: Throwable) {
                result.completeExceptionally(failure)
            }
        }

        /** docs/rtc-r5.md §3.2: soft resets of [blockIds] (re-checked on the writer) and the archive pruning. */
        class Reseed(val blockIds: List<BlockId>, val settings: ReseedSettings, val pruneBefore: Long? = null) : WriterRequest {
            val result = CompletableDeferred<Int>()
            override fun fail(failure: Throwable) {
                result.completeExceptionally(failure)
            }
        }

        class AdoptBoards : WriterRequest {
            val result = CompletableDeferred<Int>()
            override fun fail(failure: Throwable) {
                result.completeExceptionally(failure)
            }
        }

        class RefreshPrincipals : WriterRequest {
            val done = CompletableDeferred<Unit>()
            override fun fail(failure: Throwable) {
                done.completeExceptionally(failure)
            }
        }

        class Compact(
            val maxOperations: Long,
            val maxAge: Duration,
            val feedRetention: Duration,
            val replicaRetention: Duration,
        ) : WriterRequest {
            val result = CompletableDeferred<Long>()
            override fun fail(failure: Throwable) {
                result.completeExceptionally(failure)
            }
        }

        class RecordFeed(
            val replicaId: String,
            val isNew: Boolean,
            val principalKey: String,
            val deviceId: String,
            val presentedGeneration: Long,
            val plan: FeedPlan,
            val levels: Map<FeedScope, ScopeLevel>,
            val levelsChanged: Boolean,
            val throughSequence: Long,
            val rowCount: Long,
            val removalCount: Long,
        ) : WriterRequest {
            val result = CompletableDeferred<Long>()
            override fun fail(failure: Throwable) {
                result.completeExceptionally(failure)
            }
        }
    }

    companion object {
        private const val MODE_FULL = "full"
        private const val DEPARTURES_KEPT_FROM_KEY = "departures_kept_from"
        private const val MAX_IDLE_REPLICA_LOCKS = 1_000

        /** Replicas kept per device and per principal ([pruneReplicas]): a few for clients sharing a device id. */
        private const val REPLICAS_PER_DEVICE = 4
        private const val REPLICAS_PER_PRINCIPAL = 64
        private const val REPLICAS_PER_LINK = 2_000

        /** How often a feed reads again when the access state keeps changing under it (G28) before it gives up. */
        private const val MAX_SNAPSHOT_ATTEMPTS = 50

        /** How many devices' authors the writer keeps in memory for conflict copy labels ([deviceAuthors]). */
        private const val MAX_REMEMBERED_DEVICE_AUTHORS = 10_000

        /** The `author_id` of server-generated operations (conflict copies, rename follow-ups). */
        const val SYSTEM_PRINCIPAL = "system"

        /** The rejection detail for a push with another principal's device (security review S1). */
        const val FOREIGN_DEVICE = "deviceId belongs to another principal"

        /**
         * Prepares the database (schema, workspace id, incarnation) and starts the writer in [scope]. [secret] seals
         * feed cursors (32 bytes, [loadOrCreateServerSecret]). [log] receives operational messages: operation ids,
         * kinds and reasons, never page text, titles or tokens (§8). [principals] says who a principal key is (M8.4
         * replaces the local rules with sessions and organizations). [expectedWorkspaceId]: the id a new file gets and an
         * existing file must hold (`workspaces/<id>.db`, A11; null: whatever the file holds, or a fresh id).
         */
        fun open(
            driver: SqlDriver,
            scope: CoroutineScope,
            secret: ByteArray = newServerSecret(),
            clock: Clock = Clock.System,
            log: (String) -> Unit = {},
            principals: PrincipalDirectory = PrincipalDirectory.LOCAL,
            expectedWorkspaceId: String? = null,
        ): SyncService {
            val metadata = try {
                prepareServerDatabase(driver, expectedWorkspaceId)
            } catch (failure: Throwable) {
                driver.close()
                throw failure
            }
            return SyncService(driver, metadata, secret, scope, clock, log, principals)
        }

        private fun reasonName(reason: RejectionReason): String =
            HikiJson.server.encodeToJsonElement(RejectionReason.serializer(), reason).jsonPrimitive.content

        private fun reasonFromName(name: String): RejectionReason =
            RejectionReason.entries.firstOrNull { reasonName(it) == name } ?: RejectionReason.Malformed

        private fun kindsOf(operation: Operation): String = operation.changes.map { it.kind }.distinct().joinToString(",")
    }
}

/** For [CoreProtocol.OPS_VERSION] checks in routes. */
internal const val SERVER_OPS_VERSION: Int = CoreProtocol.OPS_VERSION

/** See [SyncService.inboxPageFacts]. [ancestors]: root first, with their titles. */
class InboxPageFacts(val title: String, val trashed: Boolean, val ancestors: List<Pair<io.hiki.core.model.PageId, String>>)
