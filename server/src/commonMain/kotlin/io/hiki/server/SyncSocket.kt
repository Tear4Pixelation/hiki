package io.hiki.server


import io.hiki.core.model.PageId
import io.hiki.core.model.isValidUuid
import io.hiki.core.operations.HikiJson
import io.hiki.core.sync.FeedScope
import io.hiki.core.sync.ScopeLevel
import io.hiki.core.sync.SocketAuthentication
import io.hiki.core.sync.SocketClientMessage
import io.hiki.core.sync.SocketErrors
import io.hiki.core.sync.LiveProtocol
import io.hiki.core.sync.SocketLimits
import io.hiki.core.sync.SocketOperations
import io.hiki.core.sync.SocketPage
import io.hiki.core.sync.SyncApi
import io.hiki.core.sync.SyncErrors
import io.hiki.server.workspaces.OpenWorkspace
import io.hiki.server.workspaces.WorkspaceLease
import io.hiki.server.workspaces.WorkspaceOpening
import io.hiki.server.workspaces.Workspaces
import io.ktor.server.routing.Route
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Who is behind one socket (the registry's keys; presence and live relay use it later). */
class SocketPeer internal constructor(
    /** Unique per socket in this process. */
    val socketId: Long,
    /** The credential's key: `session:<sessionId>` for a session, `token` for local mode's access token. */
    val connectionKey: String,
    /** The principal the socket acts for (`u:<userId>`, [LOCAL_OWNER_PRINCIPAL], later `l:<linkId>`). */
    val principalKey: String,
)

/**
 * **Presence (A28, M8.9).** The socket calls these on page subscriptions, presence messages and close; [PresenceRegistry]
 * keeps who is on which page in memory and sends `{"presence":…}` to current viewers only ([NONE] keeps nothing). Calls
 * happen after the page's access was checked (≥ View, now); [pageOpened]'s `gate` builds the socket principal's
 * [DeviceGate] at the workspace's current access snapshot, for the checks every presence message gets.
 */
interface PresenceHooks {
    suspend fun pageOpened(socket: PresenceSocket, workspaceId: String, pageId: String, gate: () -> DeviceGate) {}

    suspend fun pageClosed(socket: PresenceSocket, workspaceId: String, pageId: String) {}

    /**
     * `{"presence":{"workspaceId","pageId"}}` for an open page, or `pageId` null (window hidden, or the user hides).
     * [caret] (RTC R4): where the socket's caret is on that page now (null: none); already checked well-formed.
     */
    suspend fun presence(socket: PresenceSocket, workspaceId: String, pageId: String?, caret: io.hiki.core.sync.SocketCaret? = null) {}

    suspend fun disconnected(socket: PresenceSocket) {}

    companion object {
        val NONE: PresenceHooks = object : PresenceHooks {}
    }
}

/**
 * Socket caps (A27, A35, A37): 64 per user, 300 on the server (16 per session is [ServerSecurity]'s counter). Sockets
 * still waiting for their first-message credential (up to 5 s) are capped too (deploy.md S7): before this, anyone could
 * hold any number of them open: [pendingPerNetwork] per client network ([io.hiki.server.accounts.ClientAddress.limitKey]),
 * [pendingServerWide] in all.
 */
data class SocketCaps(val perUser: Int = 64, val serverWide: Int = 300, val pendingPerNetwork: Int = 8, val pendingServerWide: Int = 128)

/**
 * **The registry of live sockets** (A27): keyed by session (revocation closes them at once, A3, G39) and by
 * `(workspace, page)` (the page subscriptions presence and the live relay will use, A28, A29). One per server.
 */
@OptIn(ExperimentalAtomicApi::class)
class SyncSockets internal constructor(
    internal val workspaces: Workspaces,
    internal val security: ServerSecurity,
    internal val localMode: Boolean,
    internal val presence: PresenceHooks = PresenceHooks.NONE,
    private val caps: SocketCaps = SocketCaps(),
    /** RTC R3: the live relay's kill switch (docs/rtc.md §0); on by default. */
    internal val liveSwitch: LiveSwitch = LiveSwitch(forcedOff = false, initialSetting = true),
    /** RTC R3: the checks a socket `{"op"}` passes before the writer, the same as the HTTP push's ([PushAdmission]). */
    internal val pushAdmission: PushAdmission = PushAdmission(null, { null }, { null }),
    /** The served web build's version for `hello`'s answer (docs/update-flow.md §4.2); null without a web app. */
    internal val webBuild: () -> String? = { null },
) {
    /**
     * Where a page that is no longer visible went (move-across-workspaces.md §2.8): (principal key, source workspace,
     * page id) → the target workspace, only if the principal can view the page there now; null otherwise or when moves
     * aren't served. Set by the module from the move coordinator.
     */
    internal var movedTarget: (suspend (String, String, String) -> String?)? = null

    /** How often each socket re-checks its session (the backstop to [revokeSession]); tests shorten it. */
    internal var sessionRecheckInterval: kotlin.time.Duration = SESSION_RECHECK_INTERVAL

    private val mutex = Mutex()
    private val byConnection = HashMap<String, MutableSet<SocketConnection>>()
    private val byPrincipal = HashMap<String, Int>()
    private val byPage = HashMap<SocketPage, MutableSet<SocketConnection>>()
    private val nextSocketId = AtomicLong(0)
    private var total = 0

    /**
     * RTC R3: [byPage] as an immutable copy, published on every change under [mutex], so the writer can read the
     * subscribers of a page without suspending ([relay]).
     */
    private val livePages = kotlin.concurrent.atomics.AtomicReference<Map<SocketPage, List<SocketConnection>>>(emptyMap())

    private fun publishLivePages() {
        livePages.store(byPage.mapValues { it.value.toList() })
    }

    /** The pages of [workspaceId] some socket has open now (docs/rtc-r5.md §3.2: the soft reset leaves them alone). */
    internal fun openPageIds(workspaceId: String): Set<String> =
        livePages.load().keys.filter { it.workspaceId == workspaceId }.mapTo(HashSet()) { it.pageId }

    private val pendingByNetwork = HashMap<String, Int>()
    private var pendingTotal = 0

    /** A socket starts waiting for its first-message credential; false (refuse it) if [SocketCaps]' pending caps are full. */
    internal suspend fun tryBeginPending(network: String): Boolean = mutex.withLock {
        val current = pendingByNetwork[network] ?: 0
        if (pendingTotal >= caps.pendingServerWide || current >= caps.pendingPerNetwork) return@withLock false
        pendingByNetwork[network] = current + 1
        pendingTotal++
        true
    }

    internal suspend fun endPending(network: String) = mutex.withLock {
        val remaining = (pendingByNetwork[network] ?: 1) - 1
        if (remaining <= 0) pendingByNetwork.remove(network) else pendingByNetwork[network] = remaining
        pendingTotal--
    }

    internal fun newPeer(connectionKey: String, principalKey: String): SocketPeer =
        SocketPeer(nextSocketId.incrementAndFetch(), connectionKey, principalKey)

    /** Adds [connection] unless a cap is reached. */
    internal suspend fun register(connection: SocketConnection): Boolean = mutex.withLock {
        val peer = connection.peer
        if (total >= caps.serverWide || (byPrincipal[peer.principalKey] ?: 0) >= caps.perUser) return@withLock false
        total++
        byPrincipal[peer.principalKey] = (byPrincipal[peer.principalKey] ?: 0) + 1
        byConnection.getOrPut(peer.connectionKey) { LinkedHashSet() } += connection
        true
    }

    internal suspend fun unregister(connection: SocketConnection) = mutex.withLock {
        val peer = connection.peer
        if (byConnection[peer.connectionKey]?.remove(connection) != true) return@withLock
        if (byConnection[peer.connectionKey].isNullOrEmpty()) byConnection.remove(peer.connectionKey)
        total--
        val remaining = (byPrincipal[peer.principalKey] ?: 1) - 1
        if (remaining <= 0) byPrincipal.remove(peer.principalKey) else byPrincipal[peer.principalKey] = remaining
        byPage.values.forEach { it.remove(connection) }
        byPage.entries.removeAll { it.value.isEmpty() }
        publishLivePages()
    }

    internal suspend fun pageOpened(connection: SocketConnection, page: SocketPage) = mutex.withLock {
        byPage.getOrPut(page) { LinkedHashSet() } += connection
        publishLivePages()
    }

    internal suspend fun pageClosed(connection: SocketConnection, page: SocketPage) = mutex.withLock {
        byPage[page]?.remove(connection)
        if (byPage[page].isNullOrEmpty()) byPage.remove(page)
        publishLivePages()
    }

    /**
     * **The live relay (RTC R3, docs/rtc.md §4.1, A29)**, the [LiveRelayHook] of every open workspace: on the writer,
     * right after a commit's access snapshot is published. Each candidate goes, in commit order, to every *other* socket
     * that holds its page's subscription and asked for live operations (`hello`), as a `{"live"}` made by that socket's
     * [DeviceGate] at the new snapshot (so a revoke, block or removal in the same commit already stops it). Returns,
     * per page scope that only live operations touched ([otherScopes] excluded), the sockets that hold all of them
     * (received, or pushed them): their nudge for it becomes lazy. Nothing when the kill switch is off.
     */
    internal fun relay(service: SyncService, candidates: List<LiveCandidate>, otherScopes: Set<FeedScope>): Map<FeedScope, Set<Long>> {
        if (!liveSwitch.enabled.value) return emptyMap()
        val pages = livePages.load()
        val gates = HashMap<String, DeviceGate>()
        val holders = LinkedHashMap<FeedScope, MutableSet<Long>>()
        for (candidate in candidates) {
            val received = HashSet<Long>()
            candidate.originSocketId?.let(received::add)
            val recipients = pages[SocketPage(service.workspaceId, candidate.pageId.value)].orEmpty()
            if (recipients.isNotEmpty()) {
                val operationJson = HikiJson.server.encodeToString(io.hiki.core.operations.Operation.serializer(), candidate.operation)
                if (operationJson.length <= MAX_LIVE_OPERATION_CHARS) {
                    // A socket whose client doesn't know a kind of it (docs/rtc-r5.md §7) gets the feed nudge instead.
                    val minOpsVersion = LiveProtocol.minOpsVersionOf(candidate.operation)
                    for (connection in recipients) {
                        if (connection.peer.socketId == candidate.originSocketId || !connection.liveRequested) continue
                        if (connection.helloOpsVersion < minOpsVersion) continue
                        val gate = gates.getOrPut(connection.peer.principalKey) { service.gateFor(connection.peer.principalKey) }
                        val outgoing = gate.liveOperation(service.workspaceId, candidate.pageId.value, operationJson) ?: continue
                        if (connection.deliverLive(outgoing)) received += connection.peer.socketId
                    }
                }
            }
            val scope = candidate.scope
            val held = holders[scope]
            if (held == null) holders[scope] = received else held.retainAll(received)
        }
        return holders.filterKeys { it !in otherScopes }
    }

    /**
     * RTC R3: the kill switch changed: sockets that asked for live operations get `{"liveOff":{}}` (off) or
     * `{"hello":{"live":true}}` (back on).
     */
    internal suspend fun liveSwitched(on: Boolean) {
        val connections = mutex.withLock { byConnection.values.flatten() }
        for (connection in connections) {
            if (connection.liveRequested) connection.deliverLive(if (on) DeviceGate.socketHello(true) else DeviceGate.socketLiveOff())
        }
    }

    /**
     * Session [sessionId] ended (A3): each of its sockets gets `{"session":"revoked"}` and closes, now. Fed by
     * `SessionService.revocations`; a 60 s re-check per socket backs it up (expiry, revocations by the CLI).
     */
    suspend fun revokeSession(sessionId: String) {
        val connections = mutex.withLock { byConnection["session:$sessionId"]?.toList().orEmpty() }
        connections.forEach { it.revoke() }
    }

    /**
     * Workspace [workspaceId]'s metadata changed (its icon or name): every socket following it whose principal the
     * workspace still lists (a member or a guest, who both see the icon since 2026-11-17) gets
     * `{"workspace":{"workspaceId"}}` (G-ID3).
     */
    suspend fun workspaceChanged(workspaceId: String) {
        val connections = mutex.withLock { byConnection.values.flatten() }
        connections.forEach { it.workspaceChanged(workspaceId) }
    }

    /** A file of [workspaceId] was renamed or deleted: the sockets whose principal may see it get [DeviceGate.socketFilesChanged]. */
    internal suspend fun filesChanged(workspaceId: String, facts: io.hiki.server.files.FileFacts) {
        val connections = mutex.withLock { byConnection.values.flatten() }
        connections.forEach { it.filesChanged(workspaceId, facts) }
    }

    /**
     * §7a GR5: user [principalKey]'s hidden set changed (version [version]): each of their sockets gets
     * `{"me":{"hiddenChanged":<version>}}`, and a hidden workspace ([hiddenWorkspace]) stops nudging them (it isn't
     * synced to their devices; Show brings it back with the next subscribe).
     */
    suspend fun hiddenChanged(principalKey: String, version: Long, hiddenWorkspace: String?) {
        val connections = mutex.withLock { byConnection.values.flatten().filter { it.peer.principalKey == principalKey } }
        for (connection in connections) connection.hiddenChanged(version, hiddenWorkspace)
    }

    /** User [principalKey]'s inbox changed (notifications-api.md §8): each of their sockets gets `{"me":{"inboxChanged":<version>}}`. */
    suspend fun inboxChanged(principalKey: String, version: Long) {
        val connections = mutex.withLock { byConnection.values.flatten().filter { it.peer.principalKey == principalKey } }
        for (connection in connections) connection.inboxChanged(version)
    }

    /** The sockets with page [pageId] of [workspaceId] open (A29's live relay, later; presence keeps its own, A28). */
    suspend fun subscribersOf(workspaceId: String, pageId: String): List<SocketPeer> =
        mutex.withLock { byPage[SocketPage(workspaceId, pageId)]?.map { it.peer }.orEmpty() }

    /** Live sockets (tests, health). */
    suspend fun openSocketCount(): Int = mutex.withLock { total }

    /**
     * A restore (A33) replaces workspace [workspaceId]'s file (null: the whole server): every socket following it (null:
     * every socket) closes with `restoring` and no message; the apps reconnect, and their next feed meets the new
     * incarnation ("Use the server's workspace?").
     */
    suspend fun closeForRestore(workspaceId: String?) {
        val connections = mutex.withLock { byConnection.values.flatten() }
        for (connection in connections) if (workspaceId == null || connection.follows(workspaceId)) connection.closeForRestore()
    }
}

/**
 * `WS /api/v1/sync`: **the one multiplexed socket per device** (A27; the protocol is in core's `SocketProtocol.kt`).
 * Authenticated by the upgrade request's bearer header or session cookie, or a first message `{"token": …}` within
 * [SOCKET_AUTH_TIMEOUT]; never by URL (§8). Then:
 *
 * - **feed nudges** per subscribed workspace (`subscribe`; local mode subscribes its one workspace on connect), only for
 *   workspaces the principal is listed for ([Workspaces.open]; others are left out silently), each conflated to one per
 *   [NOTIFICATION_INTERVAL] and sent only when something the principal can see changed (A18, [FeedNotifier]);
 * - **page subscriptions** (`open`/`close`, at most [SocketLimits.MAX_OPEN_PAGES]): level ≥ View at that moment, and
 *   **re-checked on every published access snapshot** of the workspace: a page that is no longer visible gets
 *   `{"access":{…,"status":"lost"}}` and its subscription ends at once; a changed level `"changed"`; a workspace the
 *   principal is no longer listed for gets `{"access":{"workspaceId","status":"lost"}}` and every subscription in it ends;
 * - **revocation**: the session's sockets get `{"session":"revoked"}` and close at once ([SyncSockets.revokeSession]);
 * - **presence** (A28): `{"presence":…}` for an open page goes to [PresenceHooks] ([PresenceRegistry]), which sends
 *   the other viewers of each open page, checked per message against the current access snapshot; with RTC R4 the
 *   message may carry the socket's caret, relayed as `{"carets":…}` under the same checks.
 *
 * Every message is made by [DeviceGate] and carries only ids the client sent and constants. More than
 * [SocketLimits.MESSAGE_BURST] inbound messages per [SocketLimits.MESSAGE_WINDOW_SECONDS] s close the socket; presence
 * messages with a caret first use their own [SocketLimits.CARET_BURST] per [SocketLimits.CARET_WINDOW_MILLIS] ms.
 */
internal fun Route.syncSocket(sockets: SyncSockets) {
    webSocket(SyncApi.SYNC_SOCKET_PATH) {
        val security = sockets.security
        val authentication = security.authenticateDetailed(call)
        if (authentication is Authentication.AnotherAccount) {
            // G-W1: the browser's cookie belongs to another user than this tab's account; tell it as a revocation (the
            // app then asks `/me`, which names the reason) and never follow anything as the cookie's user.
            send(Frame.Text(DeviceGate.socketSessionRevoked().text))
            close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, SyncErrors.SESSION_REVOKED))
            return@webSocket
        }
        val credential = (authentication as? Authentication.Authenticated)?.credential ?: run {
            val network = security.clientAddress(call).limitKey
            if (!sockets.tryBeginPending(network)) {
                close(CloseReason(CloseReason.Codes.TRY_AGAIN_LATER, "too many connections"))
                return@webSocket
            }
            try {
                val first = withTimeoutOrNull(SOCKET_AUTH_TIMEOUT) { incoming.receiveCatching().getOrNull() }
                val presented = (first as? Frame.Text)?.readText()?.takeUnless { JsonLimits.exceedsJsonDepth(it) }?.let { text ->
                    try {
                        HikiJson.server.decodeFromString(SocketAuthentication.serializer(), text).token
                    } catch (failure: SerializationException) {
                        null
                    } catch (failure: IllegalArgumentException) {
                        null
                    }
                }
                presented?.let { security.authenticateSecret(it) }
            } finally {
                sockets.endPending(network)
            }
        }
        // M9.4: an agent key never opens the socket (it reads as no credential).
        if (credential == null || credential is io.hiki.server.Credential.Agent) {
            close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "unauthorized"))
            return@webSocket
        }
        // Hosted: the session's user (a debug header closes the socket); local: the token's owner or the debug header.
        val principalKey = call.syncPrincipalKey(sockets.localMode, credential) ?: run {
            close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, DEBUG_REFUSED))
            return@webSocket
        }
        if (!security.tryAcquireSocket(credential)) {
            close(CloseReason(CloseReason.Codes.TRY_AGAIN_LATER, "too many connections"))
            return@webSocket
        }
        val connection = SocketConnection(sockets, sockets.newPeer(credential.connectionKey, principalKey), this, credential)
        try {
            if (!sockets.register(connection)) {
                close(CloseReason(CloseReason.Codes.TRY_AGAIN_LATER, "too many connections"))
                return@webSocket
            }
            connection.run()
        } finally {
            sockets.unregister(connection)
            security.releaseSocket(credential)
        }
    }
}

/** One socket's state: its workspace channels (nudges and open pages), its outbound queue, its jobs. */
@OptIn(ExperimentalAtomicApi::class)
internal class SocketConnection(
    private val sockets: SyncSockets,
    override val peer: SocketPeer,
    private val session: DefaultWebSocketServerSession,
    private val credential: Credential,
) : PresenceSocket {
    private val workspaces get() = sockets.workspaces
    private val principalKey get() = peer.principalKey

    /** Frames to send, in order; [Close] sends its message and closes. */
    private sealed interface Outbound {
        class Message(val outgoing: Outgoing) : Outbound

        class Close(val outgoing: Outgoing?, val reason: CloseReason) : Outbound
    }

    /**
     * Unlimited as a channel, but bounded by [enqueue]: more than [MAX_QUEUED_FRAMES] frames or [MAX_QUEUED_BYTES]
     * waiting closes the socket as a slow consumer (security review S2: a peer that stops reading grew it without end).
     */
    private val outbound = Channel<Outbound>(Channel.UNLIMITED)
    private val queuedFrames = AtomicLong(0)
    private val queuedBytes = AtomicLong(0)
    private val slowConsumer = AtomicBoolean(false)
    private val state = Mutex()
    private val channels = LinkedHashMap<String, WorkspaceChannel>()

    /** One workspace this socket follows: a lease (keeps it open), the nudge job if subscribed, the open pages. */
    private inner class WorkspaceChannel(val lease: WorkspaceLease) {
        val workspace: OpenWorkspace get() = lease.workspace
        var nudgeJob: Job? = null
        val pages = LinkedHashMap<String, ScopeLevel>()
        lateinit var watchJob: Job
    }

    /**
     * Set by [revoke], before the close is queued: from then on this socket acts on no message, including ones already
     * received and waiting behind the close (an `op` must never commit for an ended session), and gets nothing more.
     */
    @kotlin.concurrent.Volatile
    private var ended = false

    fun revoke() {
        ended = true
        enqueue(Outbound.Close(DeviceGate.socketSessionRevoked(), CloseReason(CloseReason.Codes.VIOLATED_POLICY, "sessionRevoked")))
    }

    /**
     * Queues [item]; false if the socket is closing. Over the queue's bounds, the queue is dropped and the socket closed
     * as a slow consumer: live operations and presence are only an accelerator, so a client that reconnects pulls the
     * feed (it does on every connect) and resends its unacknowledged operations from its outbox.
     */
    private fun enqueue(item: Outbound): Boolean {
        if (slowConsumer.load()) return false
        val size = when (item) {
            is Outbound.Message -> item.outgoing.bytes.size
            is Outbound.Close -> item.outgoing?.bytes?.size ?: 0
        }
        val frames = queuedFrames.addAndFetch(1)
        val bytes = queuedBytes.addAndFetch(size.toLong())
        if (item is Outbound.Message && (frames > MAX_QUEUED_FRAMES || bytes > MAX_QUEUED_BYTES)) {
            dropSlowConsumer()
            return false
        }
        if (outbound.trySend(item).isSuccess) return true
        dequeued(size)
        return false
    }

    private fun dequeued(size: Int) {
        queuedFrames.addAndFetch(-1)
        queuedBytes.addAndFetch(-size.toLong())
    }

    private fun dropSlowConsumer() {
        if (!slowConsumer.compareAndSet(false, true)) return
        ended = true
        // Frees the queued frames now; the sender stops after the frame it is writing.
        outbound.cancel()
        // The close frame waits behind that frame; a peer that never reads is ended by the ping timeout instead.
        session.launch { session.close(CloseReason(CloseReason.Codes.TRY_AGAIN_LATER, SLOW_CONSUMER)) }
    }

    /**
     * RTC §6 "nothing is authorized once per socket": whether the socket's session is valid **now**, checked before
     * every message that acts (an `op`, presence and carets, subscribing, opening a page), exactly as an HTTP request
     * authenticates each time. Read from the accounts database per message (one row; no cache, so no window): a
     * revocation here or by the CLI, expiry, or a disabled user stops the very next message, not 60 s later.
     */
    private suspend fun sessionStillValid(): Boolean {
        if (ended) return false
        val accounts = sockets.security.accounts
        return when (val presented = credential) {
            is Credential.Account -> accounts?.sessions?.isCurrentlyValid(presented.authenticated.userId, presented.authenticated.sessionId) ?: true
            is Credential.LinkSession -> accounts?.links?.isLive(presented.session.sessionId) ?: true
            is Credential.Session -> sockets.security.isLocalSessionValid(presented.sessionId)
            else -> true
        }
    }

    /** A restore replaces a workspace this socket follows, or the whole server (A33): close with `restoring`, no message. */
    fun closeForRestore() {
        enqueue(Outbound.Close(null, CloseReason(CloseReason.Codes.GOING_AWAY, "restoring")))
    }

    suspend fun follows(workspaceId: String): Boolean = state.withLock { workspaceId in channels }

    /** Tells this socket's principal that [workspaceId]'s metadata changed, if it follows it and is still listed. */
    suspend fun workspaceChanged(workspaceId: String) {
        val listed = state.withLock {
            val channel = channels[workspaceId] ?: return@withLock false
            val visibility = channel.workspace.service.visibilityOf(principalKey)
            visibility.role != null || visibility.levels.isNotEmpty()
        }
        if (listed) send(DeviceGate.socketWorkspaceChanged(workspaceId))
    }

    /** Tells this socket's principal that a file it may see ([facts], where it was) changed. */
    suspend fun filesChanged(workspaceId: String, facts: io.hiki.server.files.FileFacts) {
        val sees = state.withLock {
            val channel = channels[workspaceId] ?: return@withLock false
            io.hiki.core.files.FileAccess.maySee(channel.workspace.service.gateFor(principalKey).fileUse(facts))
        }
        if (sees) send(DeviceGate.socketFilesChanged(workspaceId))
    }

    /** True if this socket's user hid [workspaceId] (`user_hidden`, from memory). */
    private fun hiddenByOwner(workspaceId: String): Boolean {
        val userId = Workspaces.userIdOf(principalKey) ?: return false
        return sockets.security.accounts?.consent?.hiddenOf(userId)?.hidesWorkspace(workspaceId) == true
    }

    /** The owner's inbox changed. */
    suspend fun inboxChanged(version: Long) {
        send(DeviceGate.socketInboxChanged(version))
    }

    /** The owner's hidden set changed: tell the socket, and stop nudging for a workspace that was just hidden. */
    suspend fun hiddenChanged(version: Long, hiddenWorkspace: String?) {
        if (hiddenWorkspace != null) {
            state.withLock {
                val channel = channels[hiddenWorkspace] ?: return@withLock
                channel.nudgeJob?.cancel()
                channel.nudgeJob = null
                if (channel.pages.isEmpty()) closeChannel(channel)
            }
        }
        send(DeviceGate.socketHiddenChanged(version))
    }

    private fun send(outgoing: Outgoing) {
        if (ended) return
        enqueue(Outbound.Message(outgoing))
    }

    /** Presence (A28): a gate-made `{"presence":…}` for this socket. */
    override fun deliver(outgoing: Outgoing) = send(outgoing)

    /** RTC R3: the client's `hello` asked for live operations (whether the switch is on is checked per relay). */
    @kotlin.concurrent.Volatile
    var liveRequested: Boolean = false
        private set

    /**
     * The ops version the client's `hello` named (0 before it): live operations of newer kinds (a `page.titleDelta`,
     * docs/rtc-r5.md §7) go only to sockets that know them ([io.hiki.core.sync.LiveProtocol.minOpsVersionOf]).
     */
    @kotlin.concurrent.Volatile
    var helloOpsVersion: Int = 0
        private set

    /** RTC R3: queues a gate-made `{"live"}` (or a switch message) without suspending; false if the socket is closing. */
    fun deliverLive(outgoing: Outgoing): Boolean = !ended && enqueue(Outbound.Message(outgoing))

    suspend fun run() {
        val sender = session.launch {
            for (item in outbound) {
                when (item) {
                    is Outbound.Message -> session.send(Frame.Text(item.outgoing.text)).also { dequeued(item.outgoing.bytes.size) }
                    is Outbound.Close -> {
                        item.outgoing?.let { session.send(Frame.Text(it.text)) }
                        session.close(item.reason)
                        break
                    }
                }
            }
        }
        val liveness = when (credential) {
            is Credential.Account -> session.launch { watchSession(credential) }
            is Credential.LinkSession -> session.launch { watchLinkSession(credential) }
            else -> null
        }
        try {
            // Proposal (51): old local clients never subscribe; the one workspace is theirs.
            if (sockets.localMode) workspaces.localWorkspaceIdOrNull()?.let { subscribe(listOf(it)) }
            // Durations from MonotonicClock, not TimeMarks: see MonotonicClock (K/N release crash 2026-11-27).
            val recentMessages = ArrayDeque<Duration>()
            val caretBudget = CaretBudget()
            val recentOperations = ArrayDeque<Duration>()
            for (frame in session.incoming) {
                // Budgets go by the decoded message, never by how its text starts (security review 2026-11-28 S3:
                // `{"op":null,"subscribe":…}` was charged as an op, and any frame naming "caret" as a caret).
                val text = (frame as? Frame.Text)?.readText()
                val message = text?.let(::decode)
                val kind = message?.let(::budgetKindOf) ?: BudgetKind.Control
                // RTC R4: caret updates (up to 10 per second) use their own budget first; beyond it they count below.
                if (kind == BudgetKind.Caret && caretBudget.take(text!!)) {
                    handle(message)
                    continue
                }
                val now = MonotonicClock.now()
                // RTC R3: `{"op"}` messages have their own budget (30 a second), so typing never uses up the control one.
                if (kind == BudgetKind.Operation) {
                    recentOperations.addLast(now)
                    while (now - recentOperations.first() > OP_MESSAGE_WINDOW) recentOperations.removeFirst()
                    if (recentOperations.size > LiveProtocol.OP_MESSAGES_PER_SECOND) {
                        session.close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "too many messages"))
                        break
                    }
                    handle(message)
                    continue
                }
                recentMessages.addLast(now)
                while (now - recentMessages.first() > SOCKET_MESSAGE_WINDOW) recentMessages.removeFirst()
                if (recentMessages.size > SocketLimits.MESSAGE_BURST) {
                    session.close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "too many messages"))
                    break
                }
                if (text == null) continue
                handle(message)
            }
        } finally {
            liveness?.cancel()
            sender.cancel()
            outbound.close()
            // A28: the socket's presence ends with it (first, while its workspaces are still leased).
            withContext(NonCancellable) { sockets.presence.disconnected(this@SocketConnection) }
            state.withLock {
                for (channel in channels.values) closeChannel(channel, notifyPresence = false)
                channels.clear()
            }
        }
    }

    /** A 60 s backstop to the revocation flow: an expired session, or one revoked by the CLI, closes the socket too. */
    private suspend fun watchSession(account: Credential.Account) {
        val accounts = sockets.security.accounts ?: return
        while (true) {
            delay(sockets.sessionRecheckInterval)
            val live = accounts.sessions.liveSessionOf(account.authenticated.userId, account.authenticated.sessionId)
            if (live == null) {
                revoke()
                return
            }
        }
    }

    /** The same backstop for an anonymous link session (A25): its session ended, or its link stopped working (expiry). */
    private suspend fun watchLinkSession(link: Credential.LinkSession) {
        val accounts = sockets.security.accounts ?: return
        while (true) {
            delay(sockets.sessionRecheckInterval)
            if (!accounts.links.isLive(link.session.sessionId)) {
                revoke()
                return
            }
        }
    }

    private fun decode(text: String): SocketClientMessage? = if (JsonLimits.exceedsJsonDepth(text)) null else try {
        HikiJson.server.decodeFromString(SocketClientMessage.serializer(), text)
    } catch (failure: SerializationException) {
        null
    } catch (failure: IllegalArgumentException) {
        null
    }

    private suspend fun handle(message: SocketClientMessage?) {
        val fields = listOfNotNull(message?.subscribe, message?.open, message?.close, message?.presence, message?.hello, message?.op)
        if (message == null || fields.size != 1) return send(DeviceGate.socketError(SocketErrors.INVALID_MESSAGE))
        val subscription = message.subscribe
        val opening = message.open
        val closing = message.close
        val presence = message.presence
        val hello = message.hello
        val operations = message.op
        // Every message that acts is authorized against the session as it is now (closing a page only lets go).
        if (closing == null && !sessionStillValid()) {
            // A refused push names why (nothing applied); then `{"session":"revoked"}` and the close, as on revocation.
            operations?.let { send(DeviceGate.socketAckRefused(it.workspaceId, SyncErrors.SESSION_REVOKED)) }
            return revoke()
        }
        when {
            hello != null -> {
                // RTC R3: live operations only for a client that understands them and asked; the switch decides the answer.
                helloOpsVersion = hello.opsVersion
                liveRequested = hello.live && hello.opsVersion >= LiveProtocol.MIN_OPS_VERSION
                send(DeviceGate.socketHello(liveRequested && sockets.liveSwitch.enabled.value, sockets.webBuild()))
            }
            operations != null -> pushOperations(operations)
            subscription != null -> {
                val ids = subscription.workspaces
                if (ids.size > SocketLimits.MAX_SUBSCRIBE_IDS) return send(DeviceGate.socketError(SocketErrors.TOO_MANY_WORKSPACES))
                subscribe(ids.filter(::isValidUuid).distinct())
            }
            opening != null -> openPage(opening)
            closing != null -> closePage(closing)
            presence != null -> {
                val pageId = presence.pageId
                // A28: presence requires an open page subscription (checked against the current access snapshot).
                val allowed = state.withLock {
                    val channel = channels[presence.workspaceId] ?: return@withLock false
                    pageId == null || (pageId in channel.pages && levelOf(channel.workspace, pageId) != null)
                }
                if (allowed) sockets.presence.presence(this, presence.workspaceId, pageId, presence.caret?.takeIf { pageId != null && it.isWellFormed() })
            }
        }
    }

    /**
     * RTC R3 `{"op"}`: the push pipeline of `POST …/operations` ([PushAdmission], then the writer, which authorizes each
     * change, A19), for a workspace this socket follows; answered with one `{"ack"}` in order. Operations it commits
     * are relayed to the page's other sockets, never back to this one ([LiveCandidate.originSocketId]).
     */
    private suspend fun pushOperations(request: SocketOperations) {
        val workspaceId = request.workspaceId
        if (!isValidUuid(workspaceId)) return send(DeviceGate.socketError(SocketErrors.INVALID_MESSAGE))
        // Followed (subscribed or a page open) means listed for it now; anything else reads as not found.
        val workspace = state.withLock { channels[workspaceId]?.workspace }
            ?: return send(DeviceGate.socketAckRefused(workspaceId, SyncErrors.NOT_FOUND))
        val service = workspace.service
        val verdict = sockets.pushAdmission.admit(principalOf(credential), service, request.operations, overSocket = true)
        if (verdict is PushVerdict.Refused) {
            return send(DeviceGate.socketAckRefused(workspaceId, verdict.error, verdict.retryAfter?.inWholeSeconds?.coerceAtLeast(1)?.toInt()))
        }
        var results = try {
            service.push(
                request.operations, principalKey, originSocketId = peer.socketId,
                sessionId = peer.connectionKey.takeIf { it.startsWith("session:") }?.removePrefix("session:"),
            )
        } catch (failure: IllegalStateException) {
            // The workspace closed meanwhile (a restore, shutdown): the client pushes over HTTP instead.
            return send(DeviceGate.socketAckRefused(workspaceId, SyncErrors.NOT_FOUND))
        }
        // As the HTTP push (move-across-workspaces.md §2.6): `moved` for a page this signed-in user can view in its target.
        sockets.movedTarget?.let { lookup -> results = movedRejections(results, request.operations) { id -> lookup(principalKey, workspaceId, id) } }
        send(service.gateFor(principalKey).socketAck(workspaceId, results))
    }

    /** The principal of [credential] for [PushAdmission]'s budgets; null for local mode (never limited). */
    private fun principalOf(credential: Credential): Principal? = when (credential) {
        is Credential.Account -> credential.principal
        is Credential.LinkSession -> credential.principal
        else -> null
    }

    /** Replaces the set of workspaces with feed nudges by [workspaceIds] (unlisted ones left out silently). */
    private suspend fun subscribe(workspaceIds: List<String>) = state.withLock {
        val wanted = workspaceIds.toSet()
        for (channel in channels.values.toList()) {
            if (channel.workspace.id !in wanted && channel.nudgeJob != null) {
                channel.nudgeJob?.cancel()
                channel.nudgeJob = null
                if (channel.pages.isEmpty()) closeChannel(channel)
            }
        }
        for (workspaceId in workspaceIds) {
            // §7a GR5: a workspace the user hid isn't synced to their devices: no nudges (the feed itself still answers).
            if (hiddenByOwner(workspaceId)) continue
            val channel = channels[workspaceId] ?: openChannel(workspaceId) ?: continue
            if (channel.nudgeJob == null) channel.nudgeJob = startNudges(channel.workspace)
        }
    }

    private suspend fun openPage(page: SocketPage) {
        if (!isValidUuid(page.workspaceId) || !isValidUuid(page.pageId)) return send(DeviceGate.socketPageLost(page.workspaceId, page.pageId))
        val reply = state.withLock {
            val alreadyOpen = channels[page.workspaceId]?.pages?.containsKey(page.pageId) == true
            if (!alreadyOpen && channels.values.sumOf { it.pages.size } >= SocketLimits.MAX_OPEN_PAGES) {
                return@withLock DeviceGate.socketError(SocketErrors.TOO_MANY_OPEN_PAGES)
            }
            val channel = channels[page.workspaceId] ?: openChannel(page.workspaceId)
                ?: return@withLock DeviceGate.socketPageLost(page.workspaceId, page.pageId)
            // A27: authorized with resolveAccess ≥ View at this moment; hidden and missing read the same.
            val level = levelOf(channel.workspace, page.pageId)
            if (level == null) {
                if (channel.pages.isEmpty() && channel.nudgeJob == null) closeChannel(channel)
                return@withLock DeviceGate.socketPageLost(page.workspaceId, page.pageId)
            }
            channel.pages[page.pageId] = level
            if (!alreadyOpen) {
                sockets.pageOpened(this, page)
                val workspace = channel.workspace
                sockets.presence.pageOpened(this, page.workspaceId, page.pageId) { workspace.service.gateFor(principalKey) }
            }
            DeviceGate.socketPageOpened(page.workspaceId, page.pageId)
        }
        send(reply)
    }

    private suspend fun closePage(page: SocketPage) = state.withLock {
        val channel = channels[page.workspaceId] ?: return@withLock
        if (channel.pages.remove(page.pageId) == null) return@withLock
        sockets.pageClosed(this, page)
        sockets.presence.pageClosed(this, page.workspaceId, page.pageId)
        if (channel.pages.isEmpty() && channel.nudgeJob == null) closeChannel(channel)
    }

    /** Under [state]: a channel for [workspaceId] if the principal may use it now, else null (nothing sent). */
    private suspend fun openChannel(workspaceId: String): WorkspaceChannel? {
        val opening = workspaces.open(principalKey, workspaceId) as? WorkspaceOpening.Opened ?: return null
        val channel = WorkspaceChannel(opening.lease)
        channels[workspaceId] = channel
        // A21: every published access snapshot re-checks this workspace's subscriptions; the first runs at once.
        channel.watchJob = session.launch {
            channel.workspace.service.accessSnapshots.collect { recheck(channel) }
        }
        return channel
    }

    /** Under [state]: ends [channel] (nudges, pages, the watcher, the lease). */
    private suspend fun closeChannel(channel: WorkspaceChannel, notifyPresence: Boolean = true) {
        channel.nudgeJob?.cancel()
        channel.watchJob.cancel()
        for (pageId in channel.pages.keys) {
            sockets.pageClosed(this, SocketPage(channel.workspace.id, pageId))
            if (notifyPresence) sockets.presence.pageClosed(this, channel.workspace.id, pageId)
        }
        channel.pages.clear()
        channels.remove(channel.workspace.id)
        channel.lease.close()
    }

    /** The access check after an access change (A21, A27): drop what is no longer visible, report level changes. */
    private suspend fun recheck(channel: WorkspaceChannel) = state.withLock {
        if (channels[channel.workspace.id] !== channel) return@withLock
        val workspaceId = channel.workspace.id
        if (!workspaces.isListedNow(channel.workspace, principalKey)) {
            for (pageId in channel.pages.keys) send(DeviceGate.socketPageLost(workspaceId, pageId))
            send(DeviceGate.socketWorkspaceLost(workspaceId))
            closeChannel(channel)
            return@withLock
        }
        for ((pageId, before) in channel.pages.entries.toList()) {
            val now = levelOf(channel.workspace, pageId)
            when {
                now == null -> {
                    channel.pages.remove(pageId)
                    sockets.pageClosed(this, SocketPage(workspaceId, pageId))
                    sockets.presence.pageClosed(this, workspaceId, pageId)
                    val target = sockets.movedTarget?.invoke(principalKey, workspaceId, pageId)
                    send(if (target != null) DeviceGate.socketPageMoved(workspaceId, pageId, target) else DeviceGate.socketPageLost(workspaceId, pageId))
                }
                now != before -> {
                    channel.pages[pageId] = now
                    send(DeviceGate.socketPageChanged(workspaceId, pageId))
                }
            }
        }
        if (channel.pages.isEmpty() && channel.nudgeJob == null) closeChannel(channel)
    }

    /** The principal's level on page [pageId] of [workspace] at the current access snapshot, or null if not visible. */
    private fun levelOf(workspace: OpenWorkspace, pageId: String): ScopeLevel? =
        workspace.service.visibilityOf(principalKey).levels[FeedScope.page(PageId(pageId))]

    /** A18 "Notifications": one nudge now, then only after changes this principal can see; conflated. */
    private fun startNudges(workspace: OpenWorkspace): Job = session.launch {
        val subscription = workspace.service.subscribeNudges(principalKey, peer.socketId)
        try {
            val nudge = workspace.service.gateFor(principalKey).nudge(workspace.id)
            send(nudge)
            // RTC R3: commits this socket got live in full nudge lazily: after LAZY_NUDGE_QUIET of quiet, at most
            // LAZY_NUDGE_MAX after the first, so the cursor advances and the outbox is confirmed without a feed per keystroke.
            // Monotonic Durations (MonotonicClock), NO_LAZY while none is pending. Not `TimeMark?`: in the optimized
            // K/N release binary its elapsedNow() threw "Unexpected receiver type" on every live edit (2026-11-27).
            var firstLazy = NO_LAZY
            var lastLazy = NO_LAZY
            while (isActive) {
                delay(NOTIFICATION_INTERVAL)
                val since = firstLazy
                val latest = lastLazy
                val decision = if (since == NO_LAZY || latest == NO_LAZY) {
                    subscription.awaitDecision()
                } else {
                    val now = MonotonicClock.now()
                    val wait = minOf(LAZY_NUDGE_QUIET - (now - latest), LAZY_NUDGE_MAX - (now - since))
                    if (wait.isPositive()) withTimeoutOrNull(wait) { subscription.awaitDecision() } else null
                }
                if (decision == FeedNotifier.Decision.Lazy) {
                    lastLazy = MonotonicClock.now()
                    if (firstLazy == NO_LAZY) firstLazy = lastLazy
                    continue
                }
                // Now, or the lazy nudge is due.
                firstLazy = NO_LAZY
                lastLazy = NO_LAZY
                send(nudge)
            }
        } finally {
            subscription.close()
        }
    }
}

private val SOCKET_AUTH_TIMEOUT = 5.seconds

/** RTC R3: an operation longer than this (JSON characters) isn't relayed live; the feed brings it. */
private const val MAX_LIVE_OPERATION_CHARS = 256 * 1024

/** Which per-socket budget a client message counts against (RTC R3 ops, R4 carets, the control budget for the rest). */
internal enum class BudgetKind { Operation, Caret, Control }

/**
 * The budget of a decoded [message]: an op batch and nothing else is an operation, a presence with a caret and nothing
 * else a caret, everything else (and anything that combines fields, which [SocketConnection] refuses) control.
 */
internal fun budgetKindOf(message: SocketClientMessage): BudgetKind {
    val onlyOperation = message.op != null && message.subscribe == null && message.open == null && message.close == null &&
        message.presence == null && message.hello == null
    if (onlyOperation) return BudgetKind.Operation
    val onlyCaret = message.presence?.caret != null && message.subscribe == null && message.open == null && message.close == null &&
        message.hello == null && message.op == null
    return if (onlyCaret) BudgetKind.Caret else BudgetKind.Control
}

private val OP_MESSAGE_WINDOW = 1.seconds

/** Security review S2: a socket's send queue holds at most this many frames and bytes; beyond, it closes. */
private const val MAX_QUEUED_FRAMES = 512L
private const val MAX_QUEUED_BYTES = 4L * 1024 * 1024
private const val SLOW_CONSUMER = "slow consumer"
private val LAZY_NUDGE_QUIET = LiveProtocol.LAZY_NUDGE_QUIET_MILLIS.milliseconds
private val LAZY_NUDGE_MAX = LiveProtocol.LAZY_NUDGE_MAX_MILLIS.milliseconds

/** No lazy nudge pending (startNudges' marks; MonotonicClock never reads negative). */
private val NO_LAZY = (-1).milliseconds

/** Feed nudges per socket and workspace are conflated to one per this interval (A18). */
private val NOTIFICATION_INTERVAL = 100.milliseconds
private val SOCKET_MESSAGE_WINDOW = SocketLimits.MESSAGE_WINDOW_SECONDS.seconds

/**
 * RTC R4: the budget of caret updates, [SocketLimits.CARET_BURST] per [SocketLimits.CARET_WINDOW_MILLIS] ms per socket.
 * [take] is true for a presence frame with a caret that fits it (it is then handled without counting against the
 * control limit); false for anything else, which counts as usual (so a flood of carets still closes the socket).
 */
internal class CaretBudget {
    /** MonotonicClock Durations, not TimeMarks (see MonotonicClock). */
    private val recent = ArrayDeque<Duration>()
    private val window = SocketLimits.CARET_WINDOW_MILLIS.milliseconds

    fun take(text: String): Boolean {
        if (!isCaretFrame(text)) return false
        val now = MonotonicClock.now()
        while (recent.isNotEmpty() && now - recent.first() > window) recent.removeFirst()
        if (recent.size >= SocketLimits.CARET_BURST) return false
        recent.addLast(now)
        return true
    }

    companion object {
        /** A presence message with a caret (a cheap check before parsing; a mismatch only changes which budget counts it). */
        fun isCaretFrame(text: String): Boolean =
            text.length <= MAX_CARET_FRAME_LENGTH && text.trimStart().startsWith("{\"presence\"") && "\"caret\"" in text

        /** Far above a real caret message (a few bounded ids): longer ones count as usual. */
        private const val MAX_CARET_FRAME_LENGTH = 1_024
    }
}

/** How often a socket re-checks that its session is still live (the backstop to [SyncSockets.revokeSession]). */
private val SESSION_RECHECK_INTERVAL = 60.seconds
