package io.hiki.server

import io.hiki.server.accounts.AttemptLimiter
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.util.AttributeKey
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * A35's DoS limits of a hosted server (deploy.md D2). Every number is configurable through the environment
 * ([fromEnvironment]); 0 switches that limit off. Local mode (one implicit owner, A36) applies none of them.
 */
data class ServerLimits(
    /** `HIKI_LIMIT_PUSH_OPERATIONS_PER_MINUTE`: operations a signed-in session may push a minute (a token bucket). */
    val pushOperationsPerMinute: Int = 600,
    /** `HIKI_LIMIT_FULL_FEEDS_PER_SESSION`: full diffs (feeds without a usable cursor) one session streams at once. */
    val fullFeedsPerSession: Int = 1,
    /** `HIKI_LIMIT_FULL_FEEDS`: full diffs streamed at once server-wide; more wait in line (first come, first served). */
    val fullFeedsServerWide: Int = 4,
    /** `HIKI_LIMIT_INCREMENTAL_FEEDS_PER_MINUTE`: incremental feeds a minute per replica (a device's copy). */
    val incrementalFeedsPerMinute: Int = 60,
    /** `HIKI_LIMIT_ACCESS_COMMANDS_PER_MINUTE`: changes through the sharing, member, group and link APIs a minute per user. */
    val accessCommandsPerMinute: Int = 120,
    /**
     * `HIKI_WORKSPACE_QUOTA_MB`: the storage quota of a workspace without its own (A35: 1 GB), until a server admin sets
     * another default in `/admin/storage`; 0: no quota.
     */
    val workspaceQuotaBytes: Long = 1_000_000_000,
    /** `HIKI_LIMIT_FEED_QUEUE_SECONDS`: how long a full diff waits for its turn before 429 `rateLimited`. */
    val fullFeedQueueWait: Duration = 20.seconds,
    /**
     * `HIKI_STORAGE_LIMITS` (`on` or `off`): whether storage quotas are enforced at all, until a server admin flips the
     * switch in `/admin/storage`. Off: no push or upload is refused for size; usage is still measured and shown.
     */
    val storageLimitsOn: Boolean = true,
    /** `HIKI_LIMIT_MCP_READS_PER_MINUTE`: MCP requests other than writes an agent may make a minute (M9.5, its keys together). */
    val mcpReadsPerMinute: Int = 120,
    /** `HIKI_LIMIT_MCP_WRITES_PER_MINUTE`: MCP write tool calls an agent may make a minute (M9.5). */
    val mcpWritesPerMinute: Int = 30,
    /**
     * `HIKI_LIMIT_LIVE_TEXT_OPERATIONS_PER_MINUTE`: `block.textDelta` operations a session may push a minute over the
     * socket (RTC R3, docs/rtc.md §4.1; live typing writes about 10 a second). Other pushes keep [pushOperationsPerMinute].
     */
    val liveTextOperationsPerMinute: Int = io.hiki.core.sync.LiveProtocol.TEXT_OPERATIONS_PER_MINUTE,
    /** `HIKI_LIMIT_MOVES_PER_MINUTE`: moves and copies to another workspace a user may commit a minute (move doc §5.3). */
    val movesPerMinute: Int = 10,
    /** `HIKI_LIMIT_MOVE_PREVIEWS_PER_MINUTE`: move previews a user may ask for a minute (each plans the whole subtree). */
    val movePreviewsPerMinute: Int = 60,
    /**
     * `HIKI_LIMIT_FULL_FEEDS_PER_HOUR`: full diffs a session may start an hour (security review 2026-11-28 S4: each
     * one records a new replica, so a loop grew the workspace file until its quota refused everyone).
     */
    val fullFeedsPerHour: Int = 120,
    /**
     * `HIKI_LIMIT_UPLOADS_PER_MINUTE`: image uploads (and their variants) one principal may send a minute; and
     * `HIKI_LIMIT_UPLOADS`: uploads read into memory at once server-wide, more wait in line (security review 2026-11-28
     * F4: each holds up to 10 MB a few times over).
     */
    val uploadsPerMinute: Int = 120,
    val uploadsServerWide: Int = 4,
) {
    companion object {
        /** Reads the `HIKI_LIMIT_*` variables, `HIKI_WORKSPACE_QUOTA_MB` and `HIKI_STORAGE_LIMITS`; unset or malformed ones keep the default. */
        fun fromEnvironment(read: (String) -> String? = ::environmentVariable): ServerLimits {
            val defaults = ServerLimits()
            fun count(name: String, default: Int) = read(name)?.trim()?.toIntOrNull()?.takeIf { it >= 0 } ?: default
            return ServerLimits(
                pushOperationsPerMinute = count("HIKI_LIMIT_PUSH_OPERATIONS_PER_MINUTE", defaults.pushOperationsPerMinute),
                fullFeedsPerSession = count("HIKI_LIMIT_FULL_FEEDS_PER_SESSION", defaults.fullFeedsPerSession),
                fullFeedsServerWide = count("HIKI_LIMIT_FULL_FEEDS", defaults.fullFeedsServerWide),
                incrementalFeedsPerMinute = count("HIKI_LIMIT_INCREMENTAL_FEEDS_PER_MINUTE", defaults.incrementalFeedsPerMinute),
                accessCommandsPerMinute = count("HIKI_LIMIT_ACCESS_COMMANDS_PER_MINUTE", defaults.accessCommandsPerMinute),
                workspaceQuotaBytes = read("HIKI_WORKSPACE_QUOTA_MB")?.trim()?.toLongOrNull()?.takeIf { it >= 0 }?.times(1_000_000)
                    ?: defaults.workspaceQuotaBytes,
                fullFeedQueueWait = count("HIKI_LIMIT_FEED_QUEUE_SECONDS", defaults.fullFeedQueueWait.inWholeSeconds.toInt()).seconds,
                storageLimitsOn = when (read("HIKI_STORAGE_LIMITS")?.trim()?.lowercase()) {
                    "off", "false", "0", "no" -> false
                    "on", "true", "1", "yes" -> true
                    else -> defaults.storageLimitsOn
                },
                mcpReadsPerMinute = count("HIKI_LIMIT_MCP_READS_PER_MINUTE", defaults.mcpReadsPerMinute),
                mcpWritesPerMinute = count("HIKI_LIMIT_MCP_WRITES_PER_MINUTE", defaults.mcpWritesPerMinute),
                liveTextOperationsPerMinute = count("HIKI_LIMIT_LIVE_TEXT_OPERATIONS_PER_MINUTE", defaults.liveTextOperationsPerMinute),
                movesPerMinute = count("HIKI_LIMIT_MOVES_PER_MINUTE", defaults.movesPerMinute),
                movePreviewsPerMinute = count("HIKI_LIMIT_MOVE_PREVIEWS_PER_MINUTE", defaults.movePreviewsPerMinute),
                fullFeedsPerHour = count("HIKI_LIMIT_FULL_FEEDS_PER_HOUR", defaults.fullFeedsPerHour),
                uploadsPerMinute = count("HIKI_LIMIT_UPLOADS_PER_MINUTE", defaults.uploadsPerMinute),
                uploadsServerWide = count("HIKI_LIMIT_UPLOADS", defaults.uploadsServerWide),
            )
        }

        /** No limit at all (tests that measure something else). */
        val NONE = ServerLimits(0, 0, 0, 0, 0, 0, mcpReadsPerMinute = 0, mcpWritesPerMinute = 0, liveTextOperationsPerMinute = 0, movesPerMinute = 0, movePreviewsPerMinute = 0, fullFeedsPerHour = 0, uploadsPerMinute = 0, uploadsServerWide = 0)
    }
}

/**
 * The rate limits of [ServerLimits] in memory (a restart forgets them), shared by the routes of one hosted server:
 * token buckets ([AttemptLimiter]) for pushes per session, incremental feeds per replica and access commands per user,
 * and [FullFeedGate] for full diffs. Refusals are 429 `rateLimited` with `Retry-After` and a constant body: they say
 * nothing about the workspace, only that the caller itself went too fast.
 */
class DosLimits(val limits: ServerLimits, clock: Clock = Clock.System) {
    private val pushes = limits.pushOperationsPerMinute.takeIf { it > 0 }?.let { AttemptLimiter(clock, listOf(it to 1.minutes), maxKeys = 20_000) }
    private val incrementalFeeds = limits.incrementalFeedsPerMinute.takeIf { it > 0 }?.let { AttemptLimiter(clock, listOf(it to 1.minutes), maxKeys = 20_000) }
    private val accessCommands = limits.accessCommandsPerMinute.takeIf { it > 0 }?.let { AttemptLimiter(clock, listOf(it to 1.minutes), maxKeys = 20_000) }
    private val mcpReads = limits.mcpReadsPerMinute.takeIf { it > 0 }?.let { AttemptLimiter(clock, listOf(it to 1.minutes), maxKeys = 20_000) }
    private val mcpWrites = limits.mcpWritesPerMinute.takeIf { it > 0 }?.let { AttemptLimiter(clock, listOf(it to 1.minutes), maxKeys = 20_000) }
    private val liveText = limits.liveTextOperationsPerMinute.takeIf { it > 0 }?.let { AttemptLimiter(clock, listOf(it to 1.minutes), maxKeys = 20_000) }

    /** Takes [operations] `block.textDelta` operations pushed over the socket from [sessionKey]'s live text bucket (RTC R3). */
    suspend fun takeLiveText(sessionKey: String, operations: Int): Duration? = liveText?.tryAcquire(sessionKey, operations)
    private val moves = limits.movesPerMinute.takeIf { it > 0 }?.let { AttemptLimiter(clock, listOf(it to 1.minutes), maxKeys = 20_000) }
    private val movePreviews = limits.movePreviewsPerMinute.takeIf { it > 0 }?.let { AttemptLimiter(clock, listOf(it to 1.minutes), maxKeys = 20_000) }

    /** Full diffs: per session and server-wide, waiting in line up to [ServerLimits.fullFeedQueueWait]. */
    val fullFeeds = FullFeedGate(limits.fullFeedsPerSession, limits.fullFeedsServerWide, limits.fullFeedQueueWait)

    /** Takes [operations] from [sessionKey]'s push bucket; null if allowed, else the wait (`Retry-After`). */
    suspend fun takePush(sessionKey: String, operations: Int): Duration? = pushes?.tryAcquire(sessionKey, operations)

    private val fullFeedStarts = limits.fullFeedsPerHour.takeIf { it > 0 }?.let { AttemptLimiter(clock, listOf(it to 1.hours), maxKeys = 20_000) }

    private val uploads = limits.uploadsPerMinute.takeIf { it > 0 }?.let { AttemptLimiter(clock, listOf(it to 1.minutes), maxKeys = 20_000) }
    private val uploadSlots = limits.uploadsServerWide.takeIf { it > 0 }?.let { Semaphore(it) }

    /** One upload by [principalKey]; null if allowed, else the wait. */
    suspend fun takeUpload(principalKey: String): Duration? = uploads?.tryAcquire(principalKey)

    /**
     * Waits up to [UPLOAD_QUEUE_WAIT] for one of the server-wide upload slots: true when taken (release it with
     * [releaseUploadSlot]) or when there is no such limit; false when none came free.
     */
    suspend fun enterUploadSlot(): Boolean {
        val slots = uploadSlots ?: return true
        return withTimeoutOrNull(UPLOAD_QUEUE_WAIT) { slots.acquire() } != null
    }

    fun releaseUploadSlot() {
        uploadSlots?.release()
    }

    /** One full diff started by [sessionKey]; null if allowed, else the wait. */
    suspend fun takeFullFeed(sessionKey: String): Duration? = fullFeedStarts?.tryAcquire(sessionKey)

    /** One incremental feed of replica [replicaId]; null if allowed, else the wait. */
    suspend fun takeIncrementalFeed(replicaId: String): Duration? = incrementalFeeds?.tryAcquire(replicaId)

    /** One access command of [userKey]; null if allowed, else the wait. */
    suspend fun takeAccessCommand(userKey: String): Duration? = accessCommands?.tryAcquire(userKey)

    /** One MCP request of agent [agentKey] (`a:<agentId>`) that writes nothing; null if allowed, else the wait (M9.5). */
    suspend fun takeMcpRead(agentKey: String): Duration? = mcpReads?.tryAcquire(agentKey)

    /** One MCP write tool call of agent [agentKey]; null if allowed, else the wait (M9.5). */
    suspend fun takeMcpWrite(agentKey: String): Duration? = mcpWrites?.tryAcquire(agentKey)

    /** One move or copy committed by [userKey] (`u:<userId>`); null if allowed, else the wait. */
    suspend fun takeMove(userKey: String): Duration? = moves?.tryAcquire(userKey)

    /** One move preview of [userKey]; null if allowed, else the wait. */
    suspend fun takeMovePreview(userKey: String): Duration? = movePreviews?.tryAcquire(userKey)
}

/**
 * At most [perSession] full diffs of one session and [serverWide] of the whole server stream at once (A35, A37: a full
 * diff reads every visible row). Callers wait in line, first come first served (kotlinx [Semaphore]s are fair), up to
 * [queueWait]; then [enter] gives up (429). 0 switches the respective limit off.
 */
@OptIn(ExperimentalAtomicApi::class)
class FullFeedGate(private val perSession: Int, private val serverWide: Int, private val queueWait: Duration) {
    /** One session's turns; dropped from [sessions] when nobody holds or waits for them. */
    internal class SessionSlots(val semaphore: Semaphore) {
        var holders = 0
    }

    private val mutex = Mutex()
    private val sessions = HashMap<String, SessionSlots>()
    private val serverSlots = serverWide.takeIf { it > 0 }?.let { Semaphore(it) }

    /** A full diff's turn; [release] (idempotent) ends it. */
    inner class Permit internal constructor(private val sessionKey: String, private val slots: SessionSlots?) {
        private val released = AtomicBoolean(false)

        suspend fun release() {
            if (!released.compareAndSet(expectedValue = false, newValue = true)) return
            serverSlots?.release()
            if (slots != null) {
                slots.semaphore.release()
                leave(sessionKey, slots)
            }
        }
    }

    /** Full diffs streaming now server-wide (tests). */
    val running: Int get() = serverSlots?.let { serverWide - it.availablePermits } ?: 0

    /** Sessions holding or waiting for a turn (tests: the map doesn't grow). */
    internal suspend fun trackedSessions(): Int = mutex.withLock { sessions.size }

    /** Waits for a turn of [sessionKey]; null when none came within the queue wait. */
    suspend fun enter(sessionKey: String): Permit? {
        val slots = if (perSession > 0) {
            mutex.withLock { sessions.getOrPut(sessionKey) { SessionSlots(Semaphore(perSession)) }.also { it.holders++ } }
        } else {
            null
        }
        var sessionAcquired = false
        val admitted = withTimeoutOrNull(queueWait) {
            slots?.semaphore?.acquire()
            sessionAcquired = true
            serverSlots?.acquire()
            true
        }
        if (admitted == null) {
            if (slots != null) {
                if (sessionAcquired) slots.semaphore.release()
                leave(sessionKey, slots)
            }
            return null
        }
        return Permit(sessionKey, slots)
    }

    private suspend fun leave(sessionKey: String, slots: SessionSlots) = mutex.withLock {
        slots.holders--
        if (slots.holders <= 0 && sessions[sessionKey] === slots) sessions.remove(sessionKey)
    }
}

/** The server's [DosLimits] (hosted mode; absent in local mode). */
val DosLimitsKey: AttributeKey<DosLimits> = AttributeKey("HikiDosLimits")

/** The hosted request's [DosLimits], or null (local mode). */
internal val ApplicationCall.dosLimits: DosLimits? get() = application.attributes.getOrNull(DosLimitsKey)

/**
 * The key a session's limits are counted under: the session of a signed-in user or a link holder; null for local
 * mode's owner (no limits).
 */
internal val Principal.limitSessionKey: String?
    get() = when (this) {
        is Principal.User -> "s:$sessionId"
        is Principal.LinkHolder -> "l:$sessionId"
        // M9.4: an agent's own limits, shared by its keys.
        is Principal.Agent -> "a:${agentId.value}"
        Principal.LocalOwner -> null
    }

/** Answers 429 `rateLimited` with `Retry-After` (whole seconds, at least 1) and a constant body. */
internal suspend fun ApplicationCall.refuseTooManyRequests(wait: Duration) {
    response.header(HttpHeaders.RetryAfter, wait.inWholeSeconds.coerceAtLeast(1).toString())
    respondError(HttpStatusCode.TooManyRequests, io.hiki.core.sync.SyncErrors.RATE_LIMITED)
}

/**
 * A35 "access commands: 120 per minute per user": every change a signed-in user makes through the authenticated JSON
 * API (sharing, members, groups, blocks, links, invite links, organizations, workspace settings, hide and seen) takes
 * one token; pushes and icon uploads have their own limits. Reads (`GET`) are free. Installed on the authenticated
 * routes after [RequireAuthentication], so the principal is known.
 */
internal val AccessCommandLimit = createRouteScopedPlugin("HikiAccessCommandLimit") {
    onCall { call ->
        val limits = call.dosLimits ?: return@onCall
        val user = call.hikiPrincipal as? Principal.User ?: return@onCall
        if (!isAccessCommand(call.request.httpMethod, call.request.path())) return@onCall
        val wait = limits.takeAccessCommand(user.userId.value) ?: return@onCall
        call.refuseTooManyRequests(wait)
    }
}

/** True for a write through the JSON API that counts as an access command (see [AccessCommandLimit]). */
internal fun isAccessCommand(method: HttpMethod, path: String): Boolean {
    if (method == HttpMethod.Get || method == HttpMethod.Head || method == HttpMethod.Options) return false
    if (!path.startsWith(io.hiki.core.sync.SyncApi.PREFIX + "/")) return false
    // Pushes (their own bucket) and icon uploads (the quota and the image rules) are not access commands.
    // File uploads (docs/images.md) have the quota and the image rules too.
    if (method == HttpMethod.Put && io.hiki.core.files.FileApi.ROUTE_SUFFIX.containsMatchIn(path)) return false
    // The chips' names (docs/files.md §6) are a read, asked for with every page that shows one.
    if (method == HttpMethod.Post && path.endsWith("/files/names")) return false
    return !path.endsWith("/operations") && !(method == HttpMethod.Put && path.endsWith("/icon"))
}

/** How long an upload waits in line for a server-wide slot ([DosLimits.enterUploadSlot]) before a 429. */
internal val UPLOAD_QUEUE_WAIT: Duration = 30.seconds
