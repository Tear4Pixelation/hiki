package io.hiki.server.workspaces

import io.hiki.server.PrincipalDirectory
import io.hiki.server.SyncService
import io.hiki.server.openSqlDriver
import io.hiki.server.prepareServerDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds
import io.hiki.server.MonotonicClock

/** How often an opening waiting in line looks again without a release (a slot freed by eviction elsewhere). */
private val QUEUE_POLL = 250.milliseconds

/** The registry's caps (A37, proposal (65)): 32 open workspaces, closed after 10 minutes without a lease. */
data class WorkspaceLimits(
    val maxOpen: Int = 32,
    val idleTimeout: Duration = 10.minutes,
    /** How often idle workspaces are looked for. */
    val sweepInterval: Duration = 1.minutes,
    /**
     * M8.10 (G45): with [maxOpen] workspaces open and all in use, an opening waits in line (first come, first served)
     * this long for one to become idle before it answers [WorkspaceOpening.Busy].
     */
    val queueWait: Duration = 5.seconds,
    /** At most this many openings wait in line; more are [WorkspaceOpening.Busy] at once. */
    val maxWaiting: Int = 64,
)

/**
 * Which workspaces exist and who resolves their principals: `accounts.db`'s registry in hosted mode, the one workspace
 * in local mode. The registry asks before opening anything, so an unknown id never touches the disk.
 */
fun interface WorkspaceCatalog {
    /** The principal directory of live workspace [workspaceId], or null if there is no such workspace. */
    suspend fun principalsOf(workspaceId: String): PrincipalDirectory?
}

/**
 * One open workspace (A11's `WorkspaceService`): its [service] (the writer, the access state, the live replicas) and
 * [principals]. Reached only through a [WorkspaceLease]; never cached by callers beyond the lease.
 */
@OptIn(ExperimentalAtomicApi::class)
class OpenWorkspace internal constructor(val id: String, val service: SyncService, val principals: PrincipalDirectory) {
    internal val leases = AtomicInt(0)
    @kotlin.concurrent.Volatile
    /** MonotonicClock nanoseconds (not a TimeMark: see MonotonicClock). */
    internal var lastReleasedNanos: Long = MonotonicClock.now().inWholeNanoseconds
    internal val sinceReleased: Duration get() = MonotonicClock.since(lastReleasedNanos.nanoseconds)
    internal var pinned = false
}

/**
 * A reference to an [OpenWorkspace] held by a request or a socket subscription: the workspace stays open until every
 * lease is closed (A11 "reference counted by requests and sockets"). Closing twice is harmless.
 */
@OptIn(ExperimentalAtomicApi::class)
class WorkspaceLease internal constructor(val workspace: OpenWorkspace, private val onRelease: (OpenWorkspace) -> Unit) : AutoCloseable {
    private val released = AtomicBoolean(false)

    override fun close() {
        if (released.compareAndSet(expectedValue = false, newValue = true)) onRelease(workspace)
    }
}

/** What [WorkspaceRegistry.acquire] found. */
sealed interface WorkspaceOpening {
    data class Opened(val lease: WorkspaceLease) : WorkspaceOpening

    /** No such workspace (or its file is missing): the routes answer 404, like a workspace the caller isn't listed for. */
    data object NotFound : WorkspaceOpening

    /** [WorkspaceLimits.maxOpen] workspaces are open and all in use: 503 `busy`, retry later. */
    data object Busy : WorkspaceOpening
}

/**
 * **`WorkspaceRegistry`** (accounts.md A11, A37): owns the open workspaces of this server, one `workspaces/<id>.db` and
 * one [SyncService] each. Workspaces open lazily on the first [acquire], are **reference counted** by leases (requests
 * and socket subscriptions), close after [WorkspaceLimits.idleTimeout] without a lease, and are **capped** at
 * [WorkspaceLimits.maxOpen]: opening one more closes the least recently used idle workspace, and when every open
 * workspace is in use the answer is [WorkspaceOpening.Busy].
 *
 * Isolation: each service holds only its own file, so one workspace's request can never read another's rows (A11). The
 * registry hands out the service of exactly the id asked for (the mutation check of M8.4b breaks this on purpose to
 * show the leak tests catch it).
 *
 * [onOpened] runs once per opening, with a lease held (hosted mode reconciles `workspace_index` from the file there).
 */
@OptIn(ExperimentalAtomicApi::class)
class WorkspaceRegistry(
    val files: WorkspaceFiles,
    private val scope: CoroutineScope,
    private val secret: ByteArray,
    private val catalog: WorkspaceCatalog,
    private val log: (String) -> Unit = {},
    val limits: WorkspaceLimits = WorkspaceLimits(),
    private val clock: Clock = Clock.System,
    private val onOpened: suspend (OpenWorkspace) -> Unit = {},
) : AutoCloseable {
    private val mutex = Mutex()
    private val open = LinkedHashMap<String, OpenWorkspace>()

    /** Workspaces whose file a restore is swapping (A33): opening them answers [WorkspaceOpening.Busy] meanwhile. */
    private val replacingIds = HashSet<String>()
    private var replacingAll = false

    /** Counts lease releases (and line changes): openings waiting in line watch it. */
    private val releases = MutableStateFlow(0L)

    /** The line of openings waiting for a slot (under [mutex]): tickets [servingTicket] until [nextTicket]. */
    private var nextTicket = 0L
    private var servingTicket = 0L
    private val abandonedTickets = HashSet<Long>()
    /**
     * Whether an open workspace is full (hosted mode's quotas set it): the file collector then frees a purge's files at
     * once (docs/images.md §7). Null: never full (local mode).
     */
    @kotlin.concurrent.Volatile
    var isFull: (suspend (OpenWorkspace) -> Boolean)? = null

    /** Told after a commit of a workspace purged pages (the inbox drops their items, notifications-api.md §3). */
    @kotlin.concurrent.Volatile
    var onPagesPurged: (suspend (workspaceId: String, pageIds: List<String>) -> Unit)? = null

    private val fileCollector = io.hiki.server.files.FileCollector({ clock.now().toEpochMilliseconds() }, log)

    private val sweeper = scope.launch {
        while (isActive) {
            delay(limits.sweepInterval)
            closeIdle()
            collectFiles()
        }
    }

    /** One file collection pass over the open workspaces (each only when due, [io.hiki.server.files.FileCollector]). */
    internal suspend fun collectFiles() {
        val ids = openWorkspaceIds()
        fileCollector.retain(ids)
        for (id in ids) {
            try {
                withWorkspace(id) { open -> fileCollector.sweepIfDue(open) { isFull?.invoke(open) == true } }
            } catch (cancellation: kotlinx.coroutines.CancellationException) {
                throw cancellation
            } catch (failure: Exception) {
                log("Workspace $id: file collection failed: ${failure.message}")
            }
        }
    }

    /**
     * A lease on workspace [workspaceId], opening it if needed. The caller closes the lease when done (`use`), also
     * when it fails. Unknown ids and missing files are [WorkspaceOpening.NotFound] without touching the disk beyond a
     * file check.
     */
    suspend fun acquire(workspaceId: String): WorkspaceOpening {
        val principals = catalog.principalsOf(workspaceId) ?: return WorkspaceOpening.NotFound
        // M8.10 (G45): at the cap, openings wait in line for a workspace to become idle, in the order they came.
        var ticket: Long? = null
        val waitingSince = MonotonicClock.now()
        try {
            while (true) {
                val seenReleases = releases.value
                val attempt = tryAcquire(workspaceId, principals, ticket)
                if (attempt != null) {
                    if (attempt.servedTicket) ticket = null
                    return attempt.opening
                }
                if (ticket == null) {
                    ticket = mutex.withLock {
                        if (nextTicket - servingTicket - abandonedTickets.size >= limits.maxWaiting) null else nextTicket++
                    } ?: return WorkspaceOpening.Busy
                }
                val remaining = limits.queueWait - MonotonicClock.since(waitingSince)
                if (remaining <= Duration.ZERO) return WorkspaceOpening.Busy
                // Woken by a release; the poll also covers a slot freed by eviction elsewhere.
                withTimeoutOrNull(minOf(remaining, QUEUE_POLL)) { releases.first { it != seenReleases } }
            }
        } finally {
            ticket?.let { abandoned -> withContext(NonCancellable) { mutex.withLock { leaveLine(abandoned) } } }
        }
    }

    /** One try of [acquire]: null when there is no slot (yet) for this caller; else the answer. */
    private class Attempt(val opening: WorkspaceOpening, val servedTicket: Boolean = false)

    private suspend fun tryAcquire(workspaceId: String, principals: PrincipalDirectory, ticket: Long?): Attempt? {
        var opened: OpenWorkspace? = null
        val lease = mutex.withLock {
            if (replacingAll || workspaceId in replacingIds) return Attempt(WorkspaceOpening.Busy)
            val existing = open[workspaceId]
            // An open workspace needs no slot: no line for it.
            if (existing != null) return@withLock leaseOf(existing)
            if (!files.exists(workspaceId)) {
                log("Workspace $workspaceId is registered but its file is missing")
                return Attempt(WorkspaceOpening.NotFound)
            }
            // Fairness: while others wait, only the first in line may take a slot.
            val lineWaiting = servingTicket < nextTicket
            if (if (ticket == null) lineWaiting else ticket != servingTicket) return null
            if (open.size >= limits.maxOpen && !evictOneIdle()) return null
            val workspace = withContext(Dispatchers.IO) {
                val driver = openSqlDriver(files.directory, files.fileName(workspaceId))
                OpenWorkspace(
                    workspaceId,
                    SyncService.open(driver, scope, secret, clock, log, principals, expectedWorkspaceId = workspaceId),
                    principals,
                )
            }
            workspace.service.onPagesPurged = { pageIds -> onPagesPurged?.invoke(workspaceId, pageIds.map { it.value }) }
            open[workspaceId] = workspace
            opened = workspace
            if (ticket != null) advanceLine()
            leaseOf(workspace)
        }
        opened?.let { onOpened(it) }
        return Attempt(WorkspaceOpening.Opened(lease), servedTicket = ticket != null && opened != null)
    }

    /** Under [mutex]: [ticket] leaves the line without a slot (it timed out, was cancelled, or needed none). */
    private fun leaveLine(ticket: Long) {
        if (ticket == servingTicket) advanceLine() else if (ticket > servingTicket) abandonedTickets += ticket
    }

    /** Under [mutex]: the next ticket still waiting is served. */
    private fun advanceLine() {
        servingTicket++
        while (servingTicket in abandonedTickets) abandonedTickets.remove(servingTicket++)
        // The new first in line may find a slot that is already free.
        releases.update { it + 1 }
    }

    /** Runs [block] with workspace [workspaceId] open, or returns the [WorkspaceOpening] that prevented it. */
    suspend fun <Result> withWorkspace(workspaceId: String, block: suspend (OpenWorkspace) -> Result): WorkspaceUse<Result> =
        when (val opening = acquire(workspaceId)) {
            is WorkspaceOpening.Opened -> opening.lease.use { WorkspaceUse.Done(block(it.workspace)) }
            WorkspaceOpening.NotFound -> WorkspaceUse.NotFound
            WorkspaceOpening.Busy -> WorkspaceUse.Busy
        }

    /** Keeps workspace [workspaceId] open for the server's lifetime (local mode's one workspace; the desktop's handle). */
    suspend fun pin(workspaceId: String): OpenWorkspace? {
        val opening = acquire(workspaceId) as? WorkspaceOpening.Opened ?: return null
        opening.lease.use { lease ->
            mutex.withLock { lease.workspace.pinned = true }
            return lease.workspace
        }
    }

    /**
     * Creates the file of a new workspace with id [workspaceId] (server schema, meta, the id), closed. A11's write order:
     * the file (the authority) exists before anything in `accounts.db` names it.
     */
    suspend fun createFile(workspaceId: String): Unit = withContext(Dispatchers.IO) {
        files.prepare()
        check(!files.exists(workspaceId)) { "workspace $workspaceId exists already" }
        val driver = openSqlDriver(files.directory, files.fileName(workspaceId))
        try {
            prepareServerDatabase(driver, expectedWorkspaceId = workspaceId)
        } finally {
            driver.close()
        }
    }

    /**
     * A restore (A33) swaps the files of [workspaceIds] (null: every workspace) in [block]: they are closed first, even
     * with leases (requests and sockets still holding the old service get errors; the restore closes those sockets), and
     * opening them answers [WorkspaceOpening.Busy] (503) until [block] returns. They open again on the next [acquire].
     */
    suspend fun <Result> replacing(workspaceIds: Set<String>?, block: suspend () -> Result): Result {
        val closing = mutex.withLock {
            if (workspaceIds == null) replacingAll = true else replacingIds += workspaceIds
            val victims = open.values.filter { workspaceIds == null || it.id in workspaceIds }
            victims.forEach { open.remove(it.id) }
            victims
        }
        try {
            closeServices(closing)
            return block()
        } finally {
            mutex.withLock { if (workspaceIds == null) replacingAll = false else replacingIds -= workspaceIds }
            releases.update { it + 1 }
        }
    }

    /** The principal directory of live workspace [workspaceId] from the catalog (null: no such workspace); opens nothing. */
    suspend fun principalsOf(workspaceId: String): PrincipalDirectory? = catalog.principalsOf(workspaceId)

    /** The ids of the open workspaces (tests, health). */
    suspend fun openWorkspaceIds(): Set<String> = mutex.withLock { open.keys.toSet() }

    /** The open workspace [workspaceId] without taking a lease (tests and diagnostics only), or null if it is closed. */
    internal suspend fun openOrNull(workspaceId: String): OpenWorkspace? = mutex.withLock { open[workspaceId] }

    /** Closes every unpinned workspace without a lease that has been idle for [WorkspaceLimits.idleTimeout]. */
    suspend fun closeIdle(idleFor: Duration = limits.idleTimeout) {
        val closing = mutex.withLock {
            val idle = open.values.filter { !it.pinned && it.leases.load() == 0 && it.sinceReleased >= idleFor }
            idle.forEach { open.remove(it.id) }
            idle
        }
        closeServices(closing)
    }

    private fun leaseOf(workspace: OpenWorkspace): WorkspaceLease {
        workspace.leases.incrementAndFetch()
        return WorkspaceLease(workspace, ::release)
    }

    private fun release(workspace: OpenWorkspace) {
        workspace.lastReleasedNanos = MonotonicClock.now().inWholeNanoseconds
        if (workspace.leases.decrementAndFetch() == 0) releases.update { it + 1 }
    }

    /** Under [mutex]: closes the least recently released idle workspace; false if every open one is in use or pinned. */
    private suspend fun evictOneIdle(): Boolean {
        val victim = open.values.filter { !it.pinned && it.leases.load() == 0 }.minByOrNull { it.lastReleasedNanos } ?: return false
        open.remove(victim.id)
        closeServices(listOf(victim))
        return true
    }

    private suspend fun closeServices(workspaces: List<OpenWorkspace>) {
        if (workspaces.isEmpty()) return
        withContext(Dispatchers.IO) {
            for (workspace in workspaces) {
                runCatching { workspace.service.close() }.onFailure { log("Closing workspace ${workspace.id} failed: ${it::class.simpleName}") }
            }
        }
    }

    override fun close() {
        sweeper.cancel()
        val all = open.values.toList()
        open.clear()
        for (workspace in all) runCatching { workspace.service.close() }
    }
}

/** What [WorkspaceRegistry.withWorkspace] returned. */
sealed interface WorkspaceUse<out Result> {
    data class Done<Result>(val value: Result) : WorkspaceUse<Result>

    data object NotFound : WorkspaceUse<Nothing>

    data object Busy : WorkspaceUse<Nothing>
}
