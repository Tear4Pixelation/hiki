package io.hiki.app.editor

import io.hiki.core.model.DeviceId
import io.hiki.core.operations.Change
import io.hiki.core.operations.HikiJson
import io.hiki.core.operations.Operation
import io.hiki.core.sync.PresenceCaret
import io.hiki.core.sync.PresenceColors
import io.hiki.core.sync.PresenceViewer
import io.hiki.core.sync.SocketAck
import io.hiki.core.sync.SocketCaret
import io.hiki.core.sync.SocketCaretList
import io.hiki.core.sync.SocketClientMessage
import io.hiki.core.sync.SocketHelloReply
import io.hiki.core.sync.SocketLiveOff
import io.hiki.core.sync.SocketPage
import io.hiki.core.sync.SocketPresenceList
import io.hiki.core.sync.SocketServerMessage
import io.hiki.core.text.CharId
import io.hiki.server.LOCAL_OWNER_PRINCIPAL
import io.hiki.server.LiveRelayHook
import io.hiki.storage.SyncSocketConnection
import io.hiki.storage.SyncSocketConnector
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * The server end of the sync socket (A27, RTC R3/R4) for [MultiEditorFuzzTest]'s live mode, in process.
 *
 * **Real:** the client side end to end (`SyncSocketHub`: `hello`, socket pushes and their acks, `live` messages,
 * `liveOff`, reconnects; `SyncClient`'s live pusher, `LiveIntegration`, the feed join; the editor's 100 ms batching and
 * caret references), and on the server `SyncService.push` with the socket's id as origin and the writer's own relay
 * candidates ([LiveRelayHook], chosen by the real `LiveRelayRule` after the real commit, in commit order).
 * **Simulated here (the hosted `SyncSockets`/`SocketConnection` need Ktor's WebSocket session):** the frame handling
 * (`hello` → `{"hello":{"live"}}`, `op` → push → `ack`, `open` → `opened`, `presence` with a caret → `carets` and
 * `presence` lists for the page's other sockets, sent at once instead of the registry's 100 ms/1 s flushes), the relay's
 * fan-out (the same rule as `SyncSockets.relay`: kill switch, page subscription, `hello` with live, never the origin
 * socket; `DeviceGate` is the owner's, which admits everything), and the kill switch ([setLive]). Budgets
 * (`PushAdmission`, op and caret rates) and lazy feed nudges are not modelled: the fuzz runs the feed cycles itself.
 *
 * The push blocks the calling (test) thread while the server's writer works, like [FuzzTransport]; the writer delivers
 * `live` frames to the other sockets' channels before it answers, so every seed replays the same interleaving.
 */
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
internal class FuzzSocketServer(private val server: FuzzServer) {
    private val json = Json(HikiJson.server) { explicitNulls = false }
    private val sockets = CopyOnWriteArrayList<FuzzServerSocket>()
    private val nextSocketId = AtomicLong(1_000)

    /** The kill switch (`rtc.liveEditing`): off answers `hello` with false, relays nothing, sends `liveOff`. */
    @Volatile
    var liveEnabled: Boolean = true
        private set

    /** Order of every delivery and commit the fuzz records (the oracle's "received live before it wrote"). */
    val clock = AtomicLong(0)

    /** Per device, the characters a `live` message brought it, with the [clock] value when it was delivered. */
    private val receivedLive = ConcurrentHashMap<DeviceId, ConcurrentHashMap<CharId, Long>>()

    /** `live` messages delivered (statistics). */
    val delivered = AtomicLong(0)

    init {
        server.service.liveRelay = LiveRelayHook { service, candidates, _ ->
            if (liveEnabled) {
                for (candidate in candidates) {
                    val page = SocketPage(service.workspaceId, candidate.pageId.value)
                    val operationJson = HikiJson.server.encodeToString(Operation.serializer(), candidate.operation)
                    val text = "{\"live\":{\"workspaceId\":${json.encodeToString(String.serializer(), page.workspaceId)}," +
                        "\"pageId\":${json.encodeToString(String.serializer(), page.pageId)},\"operation\":$operationJson}}"
                    for (socket in sockets) {
                        if (socket.socketId == candidate.originSocketId || !socket.liveRequested || page !in socket.openPages) continue
                        if (socket.deliver(text)) {
                            delivered.incrementAndGet()
                            recordReceived(socket.deviceId, candidate.operation)
                        }
                    }
                }
            }
            emptyMap()
        }
    }

    private fun recordReceived(deviceId: DeviceId, operation: Operation) {
        val at = clock.incrementAndGet()
        val received = receivedLive.getOrPut(deviceId) { ConcurrentHashMap() }
        for (insert in operation.changes.filterIsInstance<Change.BlockTextDelta>().flatMap { it.delta.inserts }) {
            for (offset in insert.text.indices) received.putIfAbsent(CharId(insert.id.replica, insert.id.clock + offset), at)
        }
    }

    /** Diagnostics: the clocks of [replica]'s characters [deviceId] got live, with when. */
    fun receivedFrom(deviceId: DeviceId, replica: DeviceId): List<Pair<Long, Long>> =
        receivedLive[deviceId].orEmpty().filterKeys { it.replica == replica }.map { (id, at) -> id.clock to at }.sortedBy { it.first }

    /** When [deviceId] got character [id] over the live relay ([clock]), or null. */
    fun receivedAt(deviceId: DeviceId, id: CharId): Long? = receivedLive[deviceId]?.get(id)

    /** The kill switch flipped at runtime: live sockets get `liveOff`, or `hello` live again. */
    fun setLive(on: Boolean) {
        if (liveEnabled == on) return
        liveEnabled = on
        val message = if (on) SocketServerMessage(hello = SocketHelloReply(true)) else SocketServerMessage(liveOff = SocketLiveOff())
        for (socket in sockets) if (socket.liveRequested) socket.deliver(encode(message))
    }

    /** Diagnostics: the server's sockets of [viewerName] (id, closed, announced page, caret). */
    fun describe(viewerName: String): String =
        sockets.filter { it.viewerName == viewerName }.joinToString { "${it.socketId}(closed=${it.isClosed} announced=${it.announced != null} caret=${it.caret?.focus})" }

    /** Closes [deviceId]'s sockets from the server side (a dropped connection). */
    fun drop(deviceId: DeviceId) {
        for (socket in sockets) if (socket.deviceId == deviceId) socket.close()
    }

    fun encode(message: SocketServerMessage): String = json.encodeToString(SocketServerMessage.serializer(), message)

    /** [SyncSocketConnector] for one participant: refuses while [online] is false, like a dropped network. */
    fun connector(deviceId: DeviceId, viewerName: String, online: () -> Boolean): SyncSocketConnector = SyncSocketConnector { session ->
        if (!online()) throw java.io.IOException("offline (simulated)")
        val socket = FuzzServerSocket(nextSocketId.incrementAndGet(), deviceId, viewerName)
        sockets += socket
        try {
            session(socket)
        } finally {
            socket.close()
            sockets -= socket
            broadcastPresence(socket.openPages.toList())
        }
    }

    /** Everyone else's carets and the viewers of [pages], to every socket that has the page open. */
    private fun broadcastPresence(pages: Collection<SocketPage>) {
        for (page in pages) {
            for (recipient in sockets) {
                if (page !in recipient.openPages) continue
                val others = sockets.filter { it !== recipient && it.announced == page }
                val viewers = others.map { PresenceViewer(it.viewerName, it.viewerName, PresenceColors.indexOf(it.viewerName)) }.distinct()
                recipient.deliver(encode(SocketServerMessage(presence = SocketPresenceList(page.workspaceId, page.pageId, viewers))))
                val carets = others.mapNotNull { other ->
                    val caret = other.caret ?: return@mapNotNull null
                    PresenceCaret(other.viewerName, "session-${other.socketId}", caret.blockId, caret.anchor, caret.focus, caret.anchorBlockId, caret.typing)
                }
                recipient.deliver(encode(SocketServerMessage(carets = SocketCaretList(page.workspaceId, page.pageId, carets))))
            }
        }
    }

    inner class FuzzServerSocket(val socketId: Long, val deviceId: DeviceId, val viewerName: String) : SyncSocketConnection {
        private val toClient = Channel<String>(Channel.UNLIMITED)
        override val incoming: ReceiveChannel<String> = toClient

        @Volatile
        var liveRequested = false
        val openPages: MutableSet<SocketPage> = ConcurrentHashMap.newKeySet()

        @Volatile
        var announced: SocketPage? = null

        @Volatile
        var caret: SocketCaret? = null

        @Volatile
        private var closed = false

        val isClosed: Boolean get() = closed

        fun deliver(text: String): Boolean = !closed && toClient.trySend(text).isSuccess

        fun close() {
            closed = true
            toClient.close()
        }

        override suspend fun send(text: String) {
            if (closed) throw java.io.IOException("socket closed (simulated)")
            val message = HikiJson.server.decodeFromString(SocketClientMessage.serializer(), text)
            message.hello?.let { hello ->
                liveRequested = hello.live
                deliver(encode(SocketServerMessage(hello = SocketHelloReply(hello.live && liveEnabled))))
            }
            message.open?.let { page ->
                openPages += page
                deliver(encode(SocketServerMessage(opened = page)))
                broadcastPresence(listOf(page))
            }
            message.close?.let { page ->
                openPages -= page
                if (announced == page) announced = null
                broadcastPresence(listOf(page))
            }
            message.presence?.let { presence ->
                val previous = announced
                announced = presence.pageId?.let { SocketPage(presence.workspaceId, it) }?.takeIf { it in openPages }
                caret = presence.caret?.takeIf { announced != null && it.isWellFormed() }
                broadcastPresence(listOfNotNull(previous, announced).distinct())
            }
            message.op?.let { request ->
                // The same writer pipeline as the HTTP push, with this socket as the origin (never relayed back to it).
                val results = runBlocking { server.service.push(request.operations, LOCAL_OWNER_PRINCIPAL, originSocketId = socketId) }
                deliver(encode(SocketServerMessage(ack = SocketAck(request.workspaceId, results))))
            }
        }
    }
}
