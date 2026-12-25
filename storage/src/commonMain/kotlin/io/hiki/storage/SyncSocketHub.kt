package io.hiki.storage

import io.hiki.core.operations.CoreProtocol
import io.hiki.core.operations.HikiJson
import io.hiki.core.sync.LiveProtocol
import io.hiki.core.sync.SocketAck
import io.hiki.core.sync.SocketHello
import io.hiki.core.sync.SocketLive
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.builtins.serializer
import io.hiki.core.sync.SocketAccessStatus
import io.hiki.core.sync.SocketAuthentication
import io.hiki.core.sync.SocketClientMessage
import io.hiki.core.sync.SocketErrors
import io.hiki.core.sync.SocketLimits
import io.hiki.core.sync.SocketPage
import io.hiki.core.sync.CaretTiming
import io.hiki.core.sync.PresenceCaret
import io.hiki.core.sync.PresenceTiming
import io.hiki.core.sync.PresenceViewer
import io.hiki.core.sync.SocketCaret
import io.hiki.core.sync.SocketPresence
import io.hiki.core.sync.SocketServerMessage
import io.hiki.core.sync.SocketSessionStatus
import io.hiki.core.sync.SocketSubscribe
import io.hiki.core.sync.SyncApi
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** One open socket, as the hub sees it: text frames in, text frames out. */
interface SyncSocketConnection {
    /** The server's text frames; closed when the socket closes. */
    val incoming: ReceiveChannel<String>

    /** Sends one text frame. */
    suspend fun send(text: String)
}

/**
 * Opens `WS /api/v1/sync` (authenticated) and runs [SyncSocketConnector.connect]'s block on it. Tests plug in a fake.
 */
fun interface SyncSocketConnector {
    /** Opens one authenticated socket and runs [session] until it returns or the socket closes; throws if it can't open. */
    suspend fun connect(session: suspend (SyncSocketConnection) -> Unit)
}

/**
 * The real connector: Ktor's WebSocket to `<baseUrl>/api/v1/sync`. A bearer token (local-mode access token, or an app
 * session's current token) goes in the first message ([SocketAuthentication]), never in the URL; the web app's
 * cookie travels by itself.
 */
class KtorSyncSocketConnector(
    baseUrl: String,
    private val credentials: SyncCredentials,
    private val httpClient: HttpClient = createSyncHttpClient(),
) : SyncSocketConnector {
    private val socketUrl = baseUrl.trimEnd('/').replaceFirst("http", "ws") + SyncApi.SYNC_SOCKET_PATH

    override suspend fun connect(session: suspend (SyncSocketConnection) -> Unit) {
        val token = bearerTokenOf(credentials)
        try {
            httpClient.webSocket(socketUrlFor(socketUrl, credentials)) {
                if (token != null) {
                    send(Frame.Text(HikiJson.client.encodeToString(SocketAuthentication.serializer(), SocketAuthentication(token))))
                }
                val texts = Channel<String>(Channel.BUFFERED)
                val reader = launch {
                    try {
                        for (frame in incoming) if (frame is Frame.Text) texts.send(frame.readText())
                    } finally {
                        texts.close()
                    }
                }
                val socket = this
                session(
                    object : SyncSocketConnection {
                        override val incoming: ReceiveChannel<String> = texts
                        override suspend fun send(text: String) = socket.send(Frame.Text(text))
                    },
                )
                reader.cancel()
            }
        } catch (failure: SyncTransportException) {
            throw failure
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            throw SyncTransportException.Network(failure.message ?: "WebSocket failed", failure)
        }
    }
}

/** What the shared socket reports beyond feed nudges (A21, A27). */
sealed interface SyncSocketEvent {
    /**
     * `{"access":…}`: [pageId] lost ([lost] true: close the editor on it, "You no longer have access to this page") or
     * its level changed ([lost] false: the next feed brings the new level). [pageId] null with [lost]: the whole
     * workspace is gone (the next feed answers 404).
     *
     * [targetWorkspaceId] (move-across-workspaces.md §2.8): with [lost] on a page, the page moved to that workspace,
     * where the user can view it now ("Moved to …" with Open). Null for every other loss, which reads as before.
     */
    data class AccessChanged(val workspaceId: String, val pageId: String?, val lost: Boolean, val targetWorkspaceId: String? = null) : SyncSocketEvent

    /** `{"session":"revoked"}`: the session ended; the socket closed and is not reopened until [SyncSocketHub.resume]. */
    data object SessionRevoked : SyncSocketEvent

    /** `{"opened":…}`: a page subscription is open. */
    data class PageOpened(val workspaceId: String, val pageId: String) : SyncSocketEvent

    /** `{"error":…}`: the server refused a message ([io.hiki.core.sync.SocketErrors]). */
    data class Refused(val error: String) : SyncSocketEvent

    /**
     * `{"me":{"hiddenChanged":v}}` (accounts.md §7a GR5): the user hid or showed a workspace or page on another device;
     * fetch `GET /api/v1/me/hidden` and the workspace list again.
     */
    data class HiddenChanged(val version: Long) : SyncSocketEvent

    /** `{"me":{"inboxChanged":v}}` (notifications-api.md §8): the user's inbox changed; fetch its delta. */
    data class InboxChanged(val version: Long) : SyncSocketEvent

    /** `{"files":…}` (docs/files.md §6): files of the workspace were renamed or deleted; ask again for the names shown. */
    data class FilesChanged(val workspaceId: String) : SyncSocketEvent
}

/** The answer of [SyncSocketHub.openPage]. */
enum class PageSubscriptionResult {
    /** Asked for (sent now, or on the next connect); `PageOpened` or `AccessChanged(lost)` follows. */
    Requested,

    /** Already open. */
    AlreadyOpen,

    /** [SocketLimits.MAX_OPEN_PAGES] are open: close one first. Nothing was sent. */
    TooManyOpenPages,
}

/**
 * **One socket per server** (A27, M8.4b), shared by every workspace's [SyncClient] on this device: it subscribes the
 * socket to the workspaces being synced (`{"subscribe":{"workspaces":[…]}}`, replaced as they change), routes each
 * `{"feed":{"workspaceId"}}` nudge to that workspace's sync, carries the editor's page subscriptions (`open`/`close`,
 * at most [SocketLimits.MAX_OPEN_PAGES], re-sent after a reconnect) and reports [events]: access lost or changed,
 * the session revoked, refusals.
 *
 * The socket is open while any workspace listens ([workspaceNudges]) or a page is open, and closes [linger] after the
 * last one leaves. It reconnects with [retryPolicy]'s backoff; after `{"session":"revoked"}` it stays closed until
 * [resume] (signed in again). Outgoing messages are paced below the server's limit ([messageBudget] per
 * [SocketLimits.MESSAGE_WINDOW_SECONDS]).
 *
 * **Presence** (A28, M8.9): [announce] names the page in view (null: none, the window is hidden, or the user hides
 * themselves); the hub sends `{"presence":…}` when it changes, at most one per [presenceMinInterval], repeats it every
 * [presenceHeartbeat] while it stands, and re-sends it after a reconnect. Only a page with a subscription is announced.
 * The server's lists of who else is on each open page arrive in [viewers] ([viewersOf] for one page); a closed or lost
 * page, and a dropped socket, clear theirs.
 *
 * **Carets** (RTC R4, docs/rtc.md §5): [reportCaret] sets where the user's caret is on the announced page; every
 * presence message carries it, and a change alone is sent within [caretMinInterval] (10 per second, conflated, outside
 * the control pace: the server gives carets their own budget). Only while the page is announced: a hidden user sends
 * none. The other viewers' carets arrive in [carets] ([caretsOf] for one page), cleared like [viewers].
 */
class SyncSocketHub(
    private val connector: SyncSocketConnector,
    private val scope: CoroutineScope,
    private val retryPolicy: RetryPolicy = RetryPolicy(),
    private val linger: Duration = 5.seconds,
    private val subscribeDebounce: Duration = 100.milliseconds,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    /** Outgoing messages per [SocketLimits.MESSAGE_WINDOW_SECONDS]: just under the server's limit (more closes the socket). */
    private val messageBudget: Int = SocketLimits.MESSAGE_BURST - 2,
    /** At most one presence message per this interval (A28; the server conflates faster ones). */
    private val presenceMinInterval: Duration = PresenceTiming.MIN_INTERVAL_MILLIS.milliseconds,
    /** The presence heartbeat while a page is announced (the server forgets a viewer after 60 s). */
    private val presenceHeartbeat: Duration = PresenceTiming.HEARTBEAT_SECONDS.seconds,
    /** RTC R4: at most one caret change per this interval (10 per second). */
    private val caretMinInterval: Duration = CaretTiming.MIN_INTERVAL_MILLIS.milliseconds,
    /**
     * RTC R3: whether to ask this server for the live path (`hello`): its ops version is at least
     * [LiveProtocol.MIN_OPS_VERSION] (an app syncs only with a server at least as new as itself, so the default asks).
     * False: the socket behaves exactly as before R3.
     */
    private val askForLive: suspend () -> Boolean = { true },
    /** RTC R3: `op` messages per second this hub sends at most (the server closes the socket above 30). */
    private val operationBudgetPerSecond: Int = LiveProtocol.OP_MESSAGES_PER_SECOND - 5,
    /** RTC R3: how long a socket push waits for its `ack` before the caller falls back to HTTP. */
    private val ackTimeout: Duration = 10.seconds,
) {
    /** How many listeners each workspace has; the key null listens to every nudge (a local-mode server's one workspace). */
    private val registrations = MutableStateFlow<Map<String?, Int>>(emptyMap())
    private val mutableOpenPages = MutableStateFlow<Set<SocketPage>>(emptySet())
    private val mutableConnected = MutableStateFlow(false)
    private val mutableRevoked = MutableStateFlow(false)
    private val mutableEvents = MutableSharedFlow<SyncSocketEvent>(extraBufferCapacity = 64)
    private val presenceTarget = MutableStateFlow<SocketPage?>(null)
    private val mutableViewers = MutableStateFlow<Map<SocketPage, List<PresenceViewer>>>(emptyMap())

    /** RTC R4: the user's caret and the page it is on (sent only while that page is announced). */
    private val caretTarget = MutableStateFlow<Pair<SocketPage, SocketCaret>?>(null)
    private val mutableCarets = MutableStateFlow<Map<SocketPage, List<PresenceCaret>>>(emptyMap())

    /** Internal signals to the workspace flows: connected (with its generation), a nudge, disconnected. */
    private sealed interface Signal {
        data class Connected(val generation: Long) : Signal
        data class Nudge(val workspaceId: String) : Signal
        data class Disconnected(val generation: Long) : Signal
    }

    private val signals = MutableSharedFlow<Signal>(extraBufferCapacity = 256)

    private val mutableLive = MutableStateFlow(false)
    private val mutableServerWebBuild = MutableStateFlow<String?>(null)
    private val mutableLiveOperations = MutableSharedFlow<SocketLive>(extraBufferCapacity = 256)

    /** RTC R3: socket pushes waiting for their `ack`, per workspace, in send order (acks come in order). */
    private val pendingAcks = HashMap<String, ArrayDeque<CompletableDeferred<SocketAck?>>>()
    private val ackMutex = Mutex()
    private val operationMutex = Mutex()
    private val operationMarks = ArrayDeque<kotlin.time.TimeMark>()

    /**
     * RTC R3 (docs/rtc.md §4.2): true while the open socket relays live operations (the server answered `hello` with
     * `live:true` and hasn't sent `liveOff`). Then [pushOperations] pushes over the socket and [liveOperations] carries
     * other devices' operations on open pages. False on every disconnect.
     */
    val live: StateFlow<Boolean> = mutableLive.asStateFlow()

    /**
     * The web build the server serves, as its latest `hello` answer said (docs/update-flow.md §4.2); null until one did
     * (or the server has no web app). Kept across reconnects: a web tab compares it with the last one it saw.
     */
    val serverWebBuild: StateFlow<String?> = mutableServerWebBuild.asStateFlow()

    /**
     * RTC R3: `{"live"}` messages: operations other devices committed on pages open here, in commit order. Best effort:
     * anything missed arrives with the feed.
     */
    val liveOperations: SharedFlow<SocketLive> = mutableLiveOperations.asSharedFlow()

    /**
     * RTC R3: pushes [operationJsons] (stored outbox JSON, in device sequence order) of [workspaceId] over the socket
     * and waits for the `ack`: the same results as an HTTP push, or a refusal ([SocketAck.error]). Null when the socket
     * isn't live, the frame would be too large ([LiveProtocol.MAX_OP_FRAME_BYTES]), it dropped, or no ack came within
     * the timeout: the caller pushes over HTTP instead (the server takes a resend as a duplicate).
     */
    suspend fun pushOperations(workspaceId: String, operationJsons: List<String>): SocketAck? {
        if (!mutableLive.value || operationJsons.isEmpty()) return null
        val socket = connection ?: return null
        val prefix = "{\"op\":{\"workspaceId\":" + socketJson.encodeToString(String.serializer(), workspaceId) + ",\"operations\":["
        val text = operationJsons.joinToString(",", prefix = prefix, postfix = "]}}")
        if (text.encodeToByteArray().size > LiveProtocol.MAX_OP_FRAME_BYTES) return null
        val answer = CompletableDeferred<SocketAck?>()
        ackMutex.withLock { pendingAcks.getOrPut(workspaceId) { ArrayDeque() }.addLast(answer) }
        try {
            sendOperationFrame(socket, text)
        } catch (cancellation: CancellationException) {
            answer.complete(null)
            throw cancellation
        } catch (failure: Exception) {
            // The socket is closing; its disconnect completes the waiting acks.
            answer.complete(null)
            return null
        }
        // A late ack still pops this (abandoned) entry, so later acks stay matched to their pushes.
        return withTimeoutOrNull(ackTimeout) { answer.await() }
    }

    /** Sends one `op` frame, paced to [operationBudgetPerSecond] (its own budget; control messages keep theirs). */
    private suspend fun sendOperationFrame(socket: SyncSocketConnection, text: String) = operationMutex.withLock {
        val window = 1.seconds
        while (operationMarks.isNotEmpty() && operationMarks.first().elapsedNow() > window) operationMarks.removeFirst()
        if (operationMarks.size >= operationBudgetPerSecond) {
            delay(window - operationMarks.first().elapsedNow())
            operationMarks.removeFirst()
        }
        operationMarks.addLast(timeSource.markNow())
        socket.send(text)
    }

    /** Completes every waiting socket push with null (the socket dropped, or the server refused a frame). */
    private suspend fun failPendingAcks() {
        val waiting = ackMutex.withLock {
            val all = pendingAcks.values.flatten()
            pendingAcks.clear()
            all
        }
        for (answer in waiting) answer.complete(null)
    }
    private var generation = 0L
    private val loopMutex = Mutex()
    private var loop: Job? = null

    /** The socket currently open, for sending (null while disconnected). */
    private var connection: SyncSocketConnection? = null
    private val sendMutex = Mutex()

    /**
     * Control messages wait for the message budget ([sendNow]) under this lock, in the order they came, but not under
     * [sendMutex]: a caret update (RTC R4, its own budget on the server) goes out while they wait. Holding [sendMutex]
     * through the wait held every caret back for up to [SocketLimits.MESSAGE_WINDOW_SECONDS] after a burst of pushes
     * (found by the editor fuzz once its seeds repeated: a caret cleared during a flush never reached the others).
     */
    private val paceMutex = Mutex()
    private val sendMarks = ArrayDeque<kotlin.time.TimeMark>()

    /** True while the socket is open and authenticated (the details dialog's "live connection"). */
    val connected: StateFlow<Boolean> = mutableConnected.asStateFlow()

    /** True after `{"session":"revoked"}` until [resume]. */
    val revoked: StateFlow<Boolean> = mutableRevoked.asStateFlow()

    /** Page subscriptions held (sent, or to be sent on connect). */
    val openPages: StateFlow<Set<SocketPage>> = mutableOpenPages.asStateFlow()

    /** Access changes, session revocation, page openings and refusals, as they arrive. */
    val events: SharedFlow<SyncSocketEvent> = mutableEvents.asSharedFlow()

    /** Who else is on each open page (A28), as the server last said; pages without anyone are left out. */
    val viewers: StateFlow<Map<SocketPage, List<PresenceViewer>>> = mutableViewers.asStateFlow()

    /** The page announced as "in view" ([announce]), or null. */
    val announced: StateFlow<SocketPage?> = presenceTarget.asStateFlow()

    /** The other viewers of page [pageId] of [workspaceId] (empty: nobody else, or not open). */
    fun viewersOf(workspaceId: String, pageId: String): Flow<List<PresenceViewer>> {
        val page = SocketPage(workspaceId, pageId)
        return mutableViewers.map { it[page].orEmpty() }.distinctUntilChanged()
    }

    /**
     * Presence (A28): [page] is the page in view and the user may be shown on it; null when there is none, the window
     * is hidden, or "Show others when I'm on a page" is off. Needs [page]'s subscription ([openPage]); sent paced, with
     * heartbeats, and again after a reconnect.
     */
    fun announce(page: SocketPage?) {
        presenceTarget.value = page
    }

    /** The other viewers' carets on each open page (RTC R4), as the server last said; pages without any are left out. */
    val carets: StateFlow<Map<SocketPage, List<PresenceCaret>>> = mutableCarets.asStateFlow()

    /** The other viewers' carets on page [pageId] of [workspaceId] (empty: none, or not open). */
    fun caretsOf(workspaceId: String, pageId: String): Flow<List<PresenceCaret>> {
        val page = SocketPage(workspaceId, pageId)
        return mutableCarets.map { it[page].orEmpty() }.distinctUntilChanged()
    }

    /**
     * RTC R4: the user's caret on [page] is [caret] (null: none, e.g. the focus left the page's text). Sent with the
     * presence of [page] while it is announced; a change alone at most once per [caretMinInterval], latest wins.
     */
    fun reportCaret(page: SocketPage, caret: SocketCaret?) {
        caretTarget.value = caret?.let { page to it }
    }

    /**
     * The nudges for [workspaceId] (null: every nudge, for a local-mode server whose workspace isn't known yet): one
     * when the socket is (or gets) connected, then one per `{"feed":{"workspaceId"}}`. While collected, the hub keeps
     * the socket open and subscribed to the workspace. Fails with [SyncTransportException.Network] when an open socket
     * drops (the [SyncClient] marks itself disconnected and collects again after its backoff).
     */
    fun workspaceNudges(workspaceId: String?): Flow<Unit> = channelFlow {
        var seenGeneration = -1L
        try {
            signals
                .onSubscription {
                    register(workspaceId)
                    if (mutableConnected.value) {
                        seenGeneration = generation
                        send(Unit)
                    }
                }
                .collect { signal ->
                    when (signal) {
                        // Subscribed between `connected` and this signal: that connection's nudge was sent already.
                        is Signal.Connected -> if (signal.generation != seenGeneration) {
                            seenGeneration = signal.generation
                            send(Unit)
                        }
                        is Signal.Nudge -> if (workspaceId == null || signal.workspaceId == workspaceId) send(Unit)
                        is Signal.Disconnected ->
                            if (signal.generation == seenGeneration) throw SyncTransportException.Network("The sync socket closed")
                    }
                }
        } finally {
            unregister(workspaceId)
        }
    }

    /**
     * Opens a page subscription for the editor (A27): the server authorizes it (level ≥ View) and answers
     * [SyncSocketEvent.PageOpened], or [SyncSocketEvent.AccessChanged] with `lost` when the page isn't visible. At most
     * [SocketLimits.MAX_OPEN_PAGES] at a time ([PageSubscriptionResult.TooManyOpenPages]: close one first). Held across
     * reconnects; dropped when access to the page is lost.
     *
     * Example: `if (hub.openPage(workspaceId, pageId) == PageSubscriptionResult.TooManyOpenPages) hub.closePage(oldest…)`.
     */
    suspend fun openPage(workspaceId: String, pageId: String): PageSubscriptionResult {
        val page = SocketPage(workspaceId, pageId)
        var result = PageSubscriptionResult.Requested
        mutableOpenPages.update { current ->
            when {
                page in current -> current.also { result = PageSubscriptionResult.AlreadyOpen }
                current.size >= SocketLimits.MAX_OPEN_PAGES -> current.also { result = PageSubscriptionResult.TooManyOpenPages }
                else -> current + page
            }
        }
        // The connection sends the `open` (runConnection's page sync): never here, so a page is opened once per
        // connection and this call never waits behind the connection's own first messages.
        if (result == PageSubscriptionResult.Requested) ensureLoop()
        return result
    }

    /** Ends a page subscription (the editor closed the page). */
    suspend fun closePage(workspaceId: String, pageId: String) {
        val page = SocketPage(workspaceId, pageId)
        if (page !in mutableOpenPages.value) return
        mutableOpenPages.update { it - page }
        mutableViewers.update { it - page }
        mutableCarets.update { it - page }
        // The connection's page sync sends the `close`.
    }

    /** Signed in again after [revoked]: the socket may open again. */
    fun resume() {
        mutableRevoked.value = false
        scope.launch { ensureLoop() }
    }

    /** The current connection attempt or open socket ([dropConnection] cancels it). */
    private var attempt: Job? = null

    /** Counts [reconnectNow] calls: the wait before a reconnect ends early when it changes. */
    private val reconnectRequests = MutableStateFlow(0L)

    /**
     * Closes the socket now and reconnects after the usual backoff: the network is known to be gone (web: the browser's
     * `offline` event or a failed liveness check), and a dead socket can look open for minutes.
     */
    fun dropConnection() {
        attempt?.cancel()
    }

    /** Reconnects now instead of after the remaining backoff (the network is back). */
    fun reconnectNow() {
        reconnectRequests.update { it + 1 }
    }

    /** Closes the socket for good (the server was removed, or the app quits). */
    fun close() {
        loop?.cancel()
        loop = null
        mutableConnected.value = false
    }

    private suspend fun register(workspaceId: String?) {
        registrations.update { it + (workspaceId to ((it[workspaceId] ?: 0) + 1)) }
        ensureLoop()
    }

    private fun unregister(workspaceId: String?) {
        registrations.update { current ->
            val count = (current[workspaceId] ?: 0) - 1
            if (count <= 0) current - workspaceId else current + (workspaceId to count)
        }
    }

    private fun isWanted(): Boolean = registrations.value.isNotEmpty() || mutableOpenPages.value.isNotEmpty()

    private suspend fun ensureLoop() = loopMutex.withLock {
        if (loop?.isActive == true) return@withLock
        loop = scope.launch { runLoop() }
    }

    private suspend fun runLoop() {
        var failures = 0
        while (scope.isActive) {
            if (mutableRevoked.value) return
            if (!isWanted()) {
                // Linger: a workspace that collects again right after a drop keeps the socket.
                val wantedAgain = withTimeoutOrNull(linger) {
                    registrations.first { it.isNotEmpty() || mutableOpenPages.value.isNotEmpty() }
                }
                if (wantedAgain == null) return
            }
            var opened = false
            // A child job, so [dropConnection] can close this socket without ending the loop.
            coroutineScope {
                val current = launch {
                    try {
                        connector.connect { socket ->
                            opened = true
                            failures = 0
                            runConnection(socket)
                        }
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (failure: Exception) {
                        // Reconnect below; the workspaces' sync keeps working over HTTP meanwhile.
                    }
                }
                attempt = current
                current.join()
                attempt = null
            }
            connection = null
            mutableLive.value = false
            failPendingAcks()
            mutableViewers.value = emptyMap()
            mutableCarets.value = emptyMap()
            if (mutableConnected.value || opened) {
                mutableConnected.value = false
                signals.emit(Signal.Disconnected(generation))
            }
            if (mutableRevoked.value) return
            failures++
            val seen = reconnectRequests.value
            withTimeoutOrNull(retryPolicy.delayAfter(failures)) { reconnectRequests.first { it != seen } }
        }
    }

    private suspend fun runConnection(socket: SyncSocketConnection) = coroutineScope {
        generation++
        connection = socket
        mutableLive.value = false
        // RTC R3: the version handshake first, so the server knows this socket wants live operations.
        if (askForLive()) sendNow(socket, SocketClientMessage(hello = SocketHello(CoreProtocol.OPS_VERSION, live = true)))
        // What the server was told, never re-read from [registrations]: a workspace registered while this connection
        // sends its first messages (they suspend) must still be compared against what was sent, or it is never
        // subscribed, and a hosted server nudges only subscribed workspaces (no live changes until a reconnect).
        var subscribed = subscribedWorkspaces(registrations.value)
        sendNow(socket, subscribeMessage(subscribed))
        // The pages the server was told are open on this connection. Only this connection's page sync (below) sends
        // `open` and `close`, comparing against it: a page is opened once per connection, and one opened or closed
        // while the first messages are still being sent is caught up as soon as they are out. (openPage sending as
        // well opened a page twice when it raced the connection's start, and could wait behind its first messages.)
        var opened = mutableOpenPages.value
        for (page in opened) sendNow(socket, SocketClientMessage(open = page))
        mutableConnected.value = true
        signals.emit(Signal.Connected(generation))
        val pageSync = launch {
            mutableOpenPages.collect { wanted ->
                for (page in opened - wanted) sendNow(socket, SocketClientMessage(close = page))
                for (page in wanted - opened) sendNow(socket, SocketClientMessage(open = page))
                opened = wanted
            }
        }
        // The subscribed set follows the workspaces being synced (debounced: switching workspaces sends one message).
        val subscriber = launch {
            registrations.collect { current ->
                if (subscribedWorkspaces(current) == subscribed) return@collect
                delay(subscribeDebounce)
                val settled = subscribedWorkspaces(registrations.value)
                if (settled != subscribed) {
                    sendNow(socket, subscribeMessage(settled))
                    subscribed = settled
                }
            }
        }
        val announcer = launch { announcePresence(socket) }
        try {
            for (text in socket.incoming) {
                if (!handle(text)) break
            }
        } finally {
            pageSync.cancel()
            subscriber.cancel()
            announcer.cancel()
        }
    }

    /** One server message; false when the socket must close (the session was revoked). */
    private suspend fun handle(text: String): Boolean {
        val message = try {
            HikiJson.client.decodeFromString(SocketServerMessage.serializer(), text)
        } catch (failure: SerializationException) {
            return true
        } catch (failure: IllegalArgumentException) {
            return true
        }
        message.feed?.let { signals.emit(Signal.Nudge(it.workspaceId)) }
        message.access?.let { access ->
            val lost = access.status == SocketAccessStatus.LOST
            if (access.pageId != null && lost) {
                val page = SocketPage(access.workspaceId, access.pageId!!)
                mutableOpenPages.update { it - page }
                mutableViewers.update { it - page }
                mutableCarets.update { it - page }
            }
            if (access.pageId == null && lost) {
                mutableOpenPages.update { pages -> pages.filterTo(HashSet()) { it.workspaceId != access.workspaceId } }
                mutableViewers.update { viewers -> viewers.filterKeys { it.workspaceId != access.workspaceId } }
                mutableCarets.update { carets -> carets.filterKeys { it.workspaceId != access.workspaceId } }
            }
            val movedTo = access.targetWorkspaceId?.takeIf { lost && access.pageId != null }
            mutableEvents.emit(SyncSocketEvent.AccessChanged(access.workspaceId, access.pageId, lost, movedTo))
            // The feed brings the change (the removal, the new level, or the 404 of a lost workspace).
            signals.emit(Signal.Nudge(access.workspaceId))
        }
        message.opened?.let { mutableEvents.emit(SyncSocketEvent.PageOpened(it.workspaceId, it.pageId)) }
        message.presence?.let { presence ->
            val page = SocketPage(presence.workspaceId, presence.pageId)
            // Only for a page still open here (a list can cross a close on the wire).
            if (page in mutableOpenPages.value) {
                mutableViewers.update { if (presence.viewers.isEmpty()) it - page else it + (page to presence.viewers) }
            }
        }
        message.carets?.let { list ->
            val page = SocketPage(list.workspaceId, list.pageId)
            if (page in mutableOpenPages.value) {
                mutableCarets.update { if (list.carets.isEmpty()) it - page else it + (page to list.carets) }
            }
        }
        message.error?.let { error ->
            // RTC R3: a frame the server couldn't read may have been an `op`: its push falls back to HTTP.
            if (error == SocketErrors.INVALID_MESSAGE) failPendingAcks()
            mutableEvents.emit(SyncSocketEvent.Refused(error))
        }
        message.hello?.let { reply ->
            mutableLive.value = reply.live
            reply.webBuild?.let {
                mutableServerWebBuild.value = it
                latestWebBuild.value = it
            }
        }
        if (message.liveOff != null) {
            mutableLive.value = false
            failPendingAcks()
        }
        message.ack?.let { ack ->
            val answer = ackMutex.withLock { pendingAcks[ack.workspaceId]?.removeFirstOrNull() }
            answer?.complete(ack)
        }
        message.live?.let { live ->
            // Only for a page still open here (a message can cross a close on the wire).
            if (SocketPage(live.workspaceId, live.pageId) in mutableOpenPages.value) mutableLiveOperations.emit(live)
        }
        message.me?.hiddenChanged?.let { version -> mutableEvents.emit(SyncSocketEvent.HiddenChanged(version)) }
        message.me?.inboxChanged?.let { version -> mutableEvents.emit(SyncSocketEvent.InboxChanged(version)) }
        message.files?.let { mutableEvents.emit(SyncSocketEvent.FilesChanged(it.workspaceId)) }
        if (message.session == SocketSessionStatus.REVOKED) {
            mutableRevoked.value = true
            mutableEvents.emit(SyncSocketEvent.SessionRevoked)
            return false
        }
        return true
    }

    /**
     * Sends presence for this connection (A28): the announced page when it changes or a heartbeat is due, `pageId` null
     * once when it is withdrawn; never two within [presenceMinInterval]. The server knows nothing on a new connection.
     */
    private suspend fun announcePresence(socket: SyncSocketConnection) {
        var told: SocketPage? = null
        var toldCaret: SocketCaret? = null
        var sentAt: kotlin.time.TimeMark? = null
        var caretSentAt: kotlin.time.TimeMark? = null
        // The announced page (if subscribed), and the caret on it (RTC R4; only on that page).
        val wanted = combine(presenceTarget, mutableOpenPages, caretTarget) { target, open, caret ->
            val page = target?.takeIf { it in open }
            page to caret?.takeIf { it.first == page }?.second
        }
        while (true) {
            val current = wanted.first()
            val (target, caret) = current
            val lastSent = sentAt
            val heartbeatDue = lastSent != null && lastSent.elapsedNow() >= presenceHeartbeat
            val withdrawn = told
            val needed = (target != null && (target != withdrawn || heartbeatDue)) || (target == null && withdrawn != null)
            if (needed) {
                val wait = lastSent?.let { presenceMinInterval - it.elapsedNow() }
                if (wait != null && wait.isPositive()) {
                    delay(wait)
                    continue
                }
                val message = if (target != null) SocketPresence(target.workspaceId, target.pageId, caret) else SocketPresence(withdrawn!!.workspaceId, null)
                sendNow(socket, SocketClientMessage(presence = message))
                told = target
                toldCaret = if (target != null) caret else null
                sentAt = timeSource.markNow()
                caretSentAt = sentAt
                continue
            }
            // RTC R4: a caret change on the announced page, 10 per second at most (latest wins), outside the control pace.
            if (target != null && caret != toldCaret) {
                val wait = caretSentAt?.let { caretMinInterval - it.elapsedNow() }
                if (wait != null && wait.isPositive()) {
                    delay(wait)
                    continue
                }
                sendCaretNow(socket, SocketClientMessage(presence = SocketPresence(target.workspaceId, target.pageId, caret)))
                toldCaret = caret
                caretSentAt = timeSource.markNow()
                continue
            }
            // Wait for a change, or for the heartbeat while a page is announced.
            val untilHeartbeat = if (withdrawn != null && lastSent != null) presenceHeartbeat - lastSent.elapsedNow() else Duration.INFINITE
            withTimeoutOrNull(untilHeartbeat) { wanted.first { it != current } }
        }
    }

    /** RTC R4: a caret update, outside the control pace (the server counts carets in their own budget). */
    private suspend fun sendCaretNow(socket: SyncSocketConnection, message: SocketClientMessage) = sendMutex.withLock {
        socket.send(socketJson.encodeToString(SocketClientMessage.serializer(), message))
    }

    /** The workspaces a `subscribe` names for [current] registrations (the null key, a local-mode listener, names none). */
    private fun subscribedWorkspaces(current: Map<String?, Int>): List<String> =
        current.keys.filterNotNull().sorted().take(SocketLimits.MAX_SUBSCRIBE_IDS)

    private fun subscribeMessage(workspaces: List<String>): SocketClientMessage = SocketClientMessage(subscribe = SocketSubscribe(workspaces))

    private suspend fun sendIfConnected(message: SocketClientMessage) {
        val socket = connection ?: return
        try {
            sendNow(socket, message)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            // The socket is closing; the message is re-sent from the state on the next connect.
        }
    }

    /** Sends [message], waiting first if the pace limit would be exceeded. */
    private suspend fun sendNow(socket: SyncSocketConnection, message: SocketClientMessage) = paceMutex.withLock {
        val window = SocketLimits.MESSAGE_WINDOW_SECONDS.seconds
        val allowed = messageBudget
        while (sendMarks.isNotEmpty() && sendMarks.first().elapsedNow() > window) sendMarks.removeFirst()
        if (sendMarks.size >= allowed) {
            delay(window - sendMarks.first().elapsedNow())
            sendMarks.removeFirst()
        }
        sendMarks.addLast(timeSource.markNow())
        sendMutex.withLock { socket.send(socketJson.encodeToString(SocketClientMessage.serializer(), message)) }
    }

    companion object {
        private val latestWebBuild = MutableStateFlow<String?>(null)

        /**
         * The web build the last `hello` answer of any hub named: what the web app watches (it has one server, its own
         * origin), to check for a new build after a deploy restarted the server (docs/update-flow.md §4.2).
         */
        val latestServerWebBuild: StateFlow<String?> = latestWebBuild.asStateFlow()

        /** Exactly one field per message: unset (null) fields are left out, not sent as `null`. */
        private val socketJson: Json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = false
            explicitNulls = false
        }
    }
}
