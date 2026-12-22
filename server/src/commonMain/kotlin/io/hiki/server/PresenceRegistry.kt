package io.hiki.server

import io.hiki.core.model.PageId
import io.hiki.core.sync.CaretTiming
import io.hiki.core.sync.FeedScope
import io.hiki.core.sync.PresenceCaret
import io.hiki.core.sync.PresenceColors
import io.hiki.core.sync.PresenceTiming
import io.hiki.core.sync.PresenceViewer
import io.hiki.core.sync.SocketCaret
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/** A socket as presence sees it: who is behind it, and how to queue a message for it (never blocks). */
interface PresenceSocket {
    val peer: SocketPeer

    fun deliver(outgoing: Outgoing)
}

/** How a viewer is shown to others: [displayName] as written, [guest] for an anonymous link holder. */
data class PresenceName(val displayName: String, val guest: Boolean)

/** Looks up a socket's name for presence (the account's display name, or a link guest's "Visitor"). */
fun interface PresenceNames {
    suspend fun nameOf(peer: SocketPeer): PresenceName
}

/**
 * **Presence (accounts.md A28, M8.9)**: who has which page open, in memory only. Nothing is persisted or logged.
 *
 * - **Viewers** are sockets that announced a page with `{"presence":{"workspaceId","pageId"}}` while holding its page
 *   subscription (the socket checks both before calling [presence]). One page per socket; `pageId` null removes it. An
 *   announcement lives until the page is closed, the socket closes, or [PresenceTiming.EXPIRY_SECONDS] pass without a
 *   heartbeat.
 * - **Recipients** are the sockets holding the page's subscription, whether or not they announce themselves (hiding
 *   oneself is one-sided: "Show others when I'm on a page" off still shows others).
 * - **Every message is checked when it is made** ([flush]), against the workspace's current access snapshot: the
 *   recipient must view the page now (the message is made by its [DeviceGate], which refuses otherwise), and each listed
 *   viewer must view it now. A revoke, a block, a group removal or a link revocation therefore removes a viewer from
 *   every list, and stops a recipient's presence, in the next flush, even before the socket's own access re-check drops
 *   its subscription (which then removes it here for good via [pageClosed]).
 * - The recipient's own devices (the same user; for a link guest, the same link session) are left out, and one user on
 *   several sockets is listed once.
 * - **Conflation:** changes are sent by [flush], once per [PresenceTiming.MIN_INTERVAL_MILLIS], and only when a
 *   recipient's list changed. Presence messages from one socket faster than that only move its page (latest wins); the
 *   name is looked up at most once per heartbeat.
 *
 * Link guests get an opaque id per link session (random, forgotten with their last socket), never the link's id.
 *
 * **Carets (RTC R4, docs/rtc.md §5):** an announcement carries the socket's caret (block, anchor and focus as character
 * ids with a side), replaced by every presence message (latest wins, memory only). Carets go out as `{"carets":…}`
 * under exactly the presence rules (the recipient's gate, viewers who can view the page now, never the recipient's own
 * devices; a hidden socket has no announcement, so no caret), one per socket with an opaque random session id. A page
 * whose carets changed is flushed within [CaretTiming.RELAY_INTERVAL_MILLIS] ([flushCarets]); the once-a-second
 * [flush] re-checks every page's carets too, so a revoke drops a caret as fast as the viewer.
 */
class PresenceRegistry(
    private val names: PresenceNames,
    /** Milliseconds on a monotonic clock (tests pass their own). */
    private val nowMillis: () -> Long = monotonicMillis(),
) : PresenceHooks {
    private class PageKey(val workspaceId: String, val pageId: String) {
        override fun equals(other: Any?): Boolean = other is PageKey && other.workspaceId == workspaceId && other.pageId == pageId
        override fun hashCode(): Int = workspaceId.hashCode() * 31 + pageId.hashCode()
    }

    /** A socket's page subscription: where its messages go, the gate of its principal, the list it was last sent. */
    private class Subscription(val socket: PresenceSocket, val gate: () -> DeviceGate) {
        var lastSent: List<PresenceViewer> = emptyList()
        var lastSentCarets: List<PresenceCaret> = emptyList()
    }

    /** A socket's announced page, and its caret there (RTC R4; null: none). */
    private class Announcement(val socket: PresenceSocket, val page: PageKey, val since: Long, var lastSeen: Long, var caret: SocketCaret? = null)

    /** What a socket is called, and when that was looked up. */
    private class Naming(val name: PresenceName, val at: Long)

    private val mutex = Mutex()
    private val subscriptions = HashMap<PageKey, LinkedHashMap<Long, Subscription>>()
    private val announcements = HashMap<Long, Announcement>()
    private val namings = HashMap<Long, Naming>()

    /** Opaque viewer ids of link guests, by [identityKey]. */
    private val guestIds = HashMap<String, String>()

    /** RTC R4: each announcing socket's opaque caret session id (random, forgotten with the socket). */
    private val caretSessions = HashMap<Long, String>()

    /** RTC R4: pages whose carets changed since the last [flushCarets] or [flush]. */
    private val caretsChanged = HashSet<PageKey>()

    /**
     * Flushes carets every [CaretTiming.RELAY_INTERVAL_MILLIS] (pages whose carets changed) and everything every
     * [PresenceTiming.MIN_INTERVAL_MILLIS] in [scope] until it ends.
     */
    fun start(scope: CoroutineScope): Job = scope.launch {
        val ticksPerFlush = (PresenceTiming.MIN_INTERVAL_MILLIS / CaretTiming.RELAY_INTERVAL_MILLIS).coerceAtLeast(1)
        var tick = 0L
        while (isActive) {
            delay(CaretTiming.RELAY_INTERVAL_MILLIS.milliseconds)
            tick++
            if (tick % ticksPerFlush == 0L) flush() else flushCarets()
        }
    }

    override suspend fun pageOpened(socket: PresenceSocket, workspaceId: String, pageId: String, gate: () -> DeviceGate) {
        mutex.withLock {
            subscriptions.getOrPut(PageKey(workspaceId, pageId)) { LinkedHashMap() }[socket.peer.socketId] = Subscription(socket, gate)
        }
    }

    override suspend fun pageClosed(socket: PresenceSocket, workspaceId: String, pageId: String) {
        mutex.withLock {
            val page = PageKey(workspaceId, pageId)
            val socketId = socket.peer.socketId
            subscriptions[page]?.remove(socketId)
            if (subscriptions[page].isNullOrEmpty()) subscriptions.remove(page)
            if (announcements[socketId]?.page == page) {
                announcements.remove(socketId)
                caretsChanged += page
            }
        }
    }

    override suspend fun presence(socket: PresenceSocket, workspaceId: String, pageId: String?, caret: SocketCaret?) {
        val socketId = socket.peer.socketId
        val now = nowMillis()
        // The name is looked up (outside the lock: it reads accounts.db) at most once per heartbeat.
        val stale = mutex.withLock {
            val naming = namings[socketId]
            pageId != null && (naming == null || now - naming.at >= NAME_REFRESH_MILLIS)
        }
        val fresh = if (stale) names.nameOf(socket.peer) else null
        mutex.withLock {
            if (fresh != null) namings[socketId] = Naming(fresh, now)
            if (pageId == null) {
                announcements.remove(socketId)?.let { withdrawn -> caretsChanged += withdrawn.page }
                return@withLock
            }
            val page = PageKey(workspaceId, pageId)
            // Only a page this socket holds (the socket checked; a close may have raced this call).
            if (subscriptions[page]?.containsKey(socketId) != true) return@withLock
            val wellFormed = caret?.takeIf { it.isWellFormed() }
            val current = announcements[socketId]
            if (current != null && current.page == page) {
                current.lastSeen = now
                if (current.caret != wellFormed) {
                    current.caret = wellFormed
                    caretsChanged += page
                }
            } else {
                current?.let { previous -> caretsChanged += previous.page }
                announcements[socketId] = Announcement(socket, page, now, now, wellFormed)
                if (wellFormed != null) caretsChanged += page
            }
        }
    }

    override suspend fun disconnected(socket: PresenceSocket) {
        mutex.withLock {
            val socketId = socket.peer.socketId
            announcements.remove(socketId)?.let { gone -> caretsChanged += gone.page }
            namings.remove(socketId)
            caretSessions.remove(socketId)
            for (subscribers in subscriptions.values) subscribers.remove(socketId)
            subscriptions.entries.removeAll { it.value.isEmpty() }
            val identity = identityKey(socket.peer)
            val stillThere = subscriptions.values.any { subscribers -> subscribers.values.any { identityKey(it.socket.peer) == identity } }
            if (!stillThere) guestIds.remove(identity)
        }
    }

    /**
     * Sends each recipient its page's viewers if they changed since its last message. Run once per second by [start];
     * tests call it directly. Expired announcements are dropped first.
     */
    suspend fun flush() = mutex.withLock {
        val now = nowMillis()
        announcements.entries.removeAll { now - it.value.lastSeen > EXPIRY_MILLIS }
        val announcedOn = announcements.values.groupBy { it.page }
        caretsChanged.clear()
        for ((page, subscribers) in subscriptions) {
            val announced = announcedOn[page].orEmpty()
            if (announced.isEmpty() && subscribers.values.all { it.lastSent.isEmpty() && it.lastSentCarets.isEmpty() }) continue
            flushPage(page, subscribers, announced, viewersToo = true)
        }
    }

    /**
     * RTC R4: sends each recipient of a page whose carets changed since the last flush its carets, if they differ from
     * what it was last sent. Run every [CaretTiming.RELAY_INTERVAL_MILLIS] by [start]; tests call it directly.
     */
    suspend fun flushCarets() = mutex.withLock {
        if (caretsChanged.isEmpty()) return@withLock
        val pages = caretsChanged.toList()
        caretsChanged.clear()
        for (page in pages) {
            val subscribers = subscriptions[page] ?: continue
            flushPage(page, subscribers, announcements.values.filter { it.page == page }, viewersToo = false)
        }
    }

    /** Under [mutex]: one page's messages (its viewers when [viewersToo], and its carets), each made by the recipient's gate. */
    private fun flushPage(page: PageKey, subscribers: Map<Long, Subscription>, announced: List<Announcement>, viewersToo: Boolean) {
        val scope = FeedScope.page(PageId(page.pageId))
        // Gates per principal at the current snapshot (a socket's gate is its principal's).
        val gates = HashMap<String, DeviceGate>()
        fun gateOf(subscription: Subscription): DeviceGate = gates.getOrPut(subscription.socket.peer.principalKey) { subscription.gate() }
        // Viewers who can view the page now (and still hold its subscription).
        val viewers = announced
            .filter { announcement -> subscribers[announcement.socket.peer.socketId]?.let { gateOf(it).admits(scope) } == true }
            .sortedWith(compareBy<Announcement> { it.since }.thenBy { it.socket.peer.socketId })
        for (subscription in subscribers.values) {
            val recipient = identityKey(subscription.socket.peer)
            val others = viewers.filter { identityKey(it.socket.peer) != recipient }
            if (viewersToo) {
                val list = others.map { viewerOf(it) }.distinctBy { it.id }
                if (list != subscription.lastSent) {
                    // The gate refuses a recipient who can't view the page now; its subscription is about to be dropped.
                    val outgoing = gateOf(subscription).presence(page.workspaceId, page.pageId, list)
                    if (outgoing != null) {
                        subscription.socket.deliver(outgoing)
                        subscription.lastSent = list
                    }
                }
            }
            val carets = others.mapNotNull { announcement -> announcement.caret?.let { caret -> caretOf(announcement, caret) } }
            if (carets == subscription.lastSentCarets) continue
            val outgoing = gateOf(subscription).carets(page.workspaceId, page.pageId, carets) ?: continue
            subscription.socket.deliver(outgoing)
            subscription.lastSentCarets = carets
        }
    }

    /** Under [mutex]: [announcement]'s [caret] as recipients see it (the viewer's presence id, an opaque session id). */
    private fun caretOf(announcement: Announcement, caret: SocketCaret): PresenceCaret {
        val sessionId = caretSessions.getOrPut(announcement.socket.peer.socketId) { randomViewerId() }
        return PresenceCaret(viewerOf(announcement).id, sessionId, caret.blockId, caret.anchor, caret.focus, caret.anchorBlockId, caret.typing)
    }

    /** Sockets that announced a page, and page subscriptions (tests, health). */
    suspend fun counts(): Pair<Int, Int> = mutex.withLock { announcements.size to subscriptions.values.sumOf { it.size } }

    /** Under [mutex]: the list entry of [announcement]'s socket. */
    private fun viewerOf(announcement: Announcement): PresenceViewer {
        val peer = announcement.socket.peer
        val name = namings[peer.socketId]?.name ?: PresenceName(if (isGuest(peer)) io.hiki.core.sync.linkGuestName(null) else UNKNOWN_NAME, isGuest(peer))
        val id = if (isGuest(peer)) guestIds.getOrPut(identityKey(peer)) { randomViewerId() } else peer.principalKey.removePrefix(LocalPrincipals.USER_PREFIX)
        return PresenceViewer(id, name.displayName, PresenceColors.indexOf(id), guest = isGuest(peer))
    }

    private companion object {
        val EXPIRY_MILLIS: Long = PresenceTiming.EXPIRY_SECONDS * 1_000L

        /** A heartbeat's interval minus slack: the name follows a rename within one heartbeat. */
        val NAME_REFRESH_MILLIS: Long = (PresenceTiming.HEARTBEAT_SECONDS - 5) * 1_000L

        const val UNKNOWN_NAME = "Someone"

        fun isGuest(peer: SocketPeer): Boolean = peer.principalKey.startsWith(LocalPrincipals.LINK_PREFIX)

        /**
         * Whose devices are "the same person's": a user's every socket; for a link guest (one principal per link,
         * shared by every anonymous holder) only the sockets of one link session.
         */
        fun identityKey(peer: SocketPeer): String = if (isGuest(peer)) "${peer.principalKey}|${peer.connectionKey}" else peer.principalKey

        /** A random (v4) id: unlike a v7 id it carries no time. */
        @OptIn(ExperimentalUuidApi::class)
        fun randomViewerId(): String = Uuid.random().toString()

        fun monotonicMillis(): () -> Long {
            val start = MonotonicClock.now()
            return { MonotonicClock.since(start).inWholeMilliseconds }
        }
    }
}
