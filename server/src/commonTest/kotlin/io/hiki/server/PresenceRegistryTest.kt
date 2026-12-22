package io.hiki.server

import io.hiki.core.model.PageId
import io.hiki.core.sync.FeedScope
import io.hiki.core.sync.PresenceColors
import io.hiki.core.sync.PresenceViewer
import io.hiki.core.sync.SocketServerMessage
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Presence (accounts.md A28, proposal (53)) at the registry: only to current viewers, only current viewers listed, own
 * devices left out, one-sided hiding, link guests as "Visitor" with opaque ids, expiry, conflation; and a randomized
 * run against a model of who may see what.
 */
class PresenceRegistryTest {
    private val workspaceId = "0190a1b2-0000-7000-8000-00000000aaaa"
    private val pageA = PageId.generate().value
    private val pageB = PageId.generate().value

    /** A socket that records what it was sent. */
    private class FakeSocket(override val peer: SocketPeer) : PresenceSocket {
        val received = ArrayList<SocketServerMessage>()

        override fun deliver(outgoing: Outgoing) {
            received += json.decodeFromString(SocketServerMessage.serializer(), outgoing.text)
        }

        fun lastViewers(pageId: String): List<PresenceViewer>? = received.lastOrNull { it.presence?.pageId == pageId }?.presence?.viewers

        fun takeAll(): List<SocketServerMessage> = received.toList().also { received.clear() }
    }

    /** Who may view which page now (the access snapshot the gates are built from), and a clock. */
    private class World {
        val visible = HashMap<String, MutableSet<String>>()
        var now = 0L
        private var nextSocketId = 0L

        val registry = PresenceRegistry(
            names = { peer ->
                if (peer.principalKey.startsWith("l:")) PresenceName(io.hiki.core.sync.linkGuestName(null), guest = true) else PresenceName("Name of ${peer.principalKey}", guest = false)
            },
            nowMillis = { now },
        )

        fun socket(principalKey: String, connectionKey: String = "session:${principalKey}-${nextSocketId + 1}") =
            FakeSocket(SocketPeer(++nextSocketId, connectionKey, principalKey))

        fun grant(principalKey: String, vararg pageIds: String) {
            visible.getOrPut(principalKey) { HashSet() } += pageIds
        }

        fun revoke(principalKey: String, pageId: String) {
            visible[principalKey]?.remove(pageId)
        }

        fun canView(principalKey: String, pageId: String): Boolean = pageId in visible[principalKey].orEmpty()

        fun gateOf(principalKey: String): () -> DeviceGate = {
            DeviceGate.forScopes(principalKey, visible[principalKey].orEmpty().mapTo(HashSet()) { FeedScope.page(PageId(it)) })
        }

        suspend fun open(socket: FakeSocket, workspaceId: String, pageId: String) =
            registry.pageOpened(socket, workspaceId, pageId, gateOf(socket.peer.principalKey))
    }

    @Test
    fun othersAreListedOwnDevicesAreNotAndOnePersonIsListedOnce() = runBlocking {
        val world = World()
        world.grant("u:anna", pageA)
        world.grant("u:ben", pageA)
        val annaLaptop = world.socket("u:anna")
        val annaPhone = world.socket("u:anna")
        val ben = world.socket("u:ben")
        for (socket in listOf(annaLaptop, annaPhone, ben)) world.open(socket, workspaceId, pageA)
        world.registry.presence(annaLaptop, workspaceId, pageA)
        world.registry.presence(annaPhone, workspaceId, pageA)
        world.registry.presence(ben, workspaceId, pageA)
        world.registry.flush()

        assertEquals(listOf(PresenceViewer("anna", "Name of u:anna", PresenceColors.indexOf("anna"))), ben.lastViewers(pageA), "Anna once, though on two devices")
        assertEquals(listOf("ben"), annaLaptop.lastViewers(pageA)?.map { it.id }, "her own phone is left out")
        assertEquals(listOf("ben"), annaPhone.lastViewers(pageA)?.map { it.id })
        val sent = ben.received.single().presence!!
        assertEquals(workspaceId, sent.workspaceId)

        // Nothing changed: nothing is sent again.
        ben.takeAll()
        world.registry.flush()
        assertEquals(emptyList(), ben.takeAll())
    }

    @Test
    fun hidingIsOneSided() = runBlocking {
        val world = World()
        world.grant("u:anna", pageA)
        world.grant("u:ben", pageA)
        val anna = world.socket("u:anna")
        val ben = world.socket("u:ben")
        world.open(anna, workspaceId, pageA)
        world.open(ben, workspaceId, pageA)
        // Ben's "Show others when I'm on a page" is off: his app sends `pageId` null (or nothing); he still sees Anna.
        world.registry.presence(anna, workspaceId, pageA)
        world.registry.presence(ben, workspaceId, null)
        world.registry.flush()
        assertEquals(listOf("anna"), ben.lastViewers(pageA)?.map { it.id })
        assertEquals(null, anna.lastViewers(pageA), "Anna is never told about Ben")

        // Anna hides herself (or her window): Ben's list empties.
        world.registry.presence(anna, workspaceId, null)
        world.registry.flush()
        assertEquals(emptyList(), ben.lastViewers(pageA))
    }

    @Test
    fun aViewerWhoLosesAccessDisappearsAndStopsReceivingAtOnce() = runBlocking {
        val world = World()
        world.grant("u:anna", pageA)
        world.grant("u:ben", pageA)
        val anna = world.socket("u:anna")
        val ben = world.socket("u:ben")
        world.open(anna, workspaceId, pageA)
        world.open(ben, workspaceId, pageA)
        world.registry.presence(anna, workspaceId, pageA)
        world.registry.presence(ben, workspaceId, pageA)
        world.registry.flush()
        assertEquals(listOf("ben"), anna.lastViewers(pageA)?.map { it.id })
        anna.takeAll()
        ben.takeAll()

        // Revoked (a revoke, a block, a group removal, a link revocation: all reach the access snapshot). The socket's own
        // re-check hasn't dropped Ben's subscription yet, but the next message is checked against the snapshot already.
        world.revoke("u:ben", pageA)
        world.registry.flush()
        assertEquals(emptyList(), anna.lastViewers(pageA), "Ben is gone from Anna's list")
        assertEquals(emptyList(), ben.takeAll(), "and Ben hears nothing more about the page")

        // Anna leaves and comes back while Ben still (racily) holds the subscription: Ben still hears nothing.
        world.registry.presence(anna, workspaceId, null)
        world.registry.flush()
        world.registry.presence(anna, workspaceId, pageA)
        world.registry.flush()
        assertEquals(emptyList(), ben.takeAll())
        // Then the re-check drops it for good.
        world.registry.pageClosed(ben, workspaceId, pageA)
        assertEquals(1 to 1, world.registry.counts())
    }

    @Test
    fun aSocketWithoutAccessToThePageNeverLearnsWhoIsOnIt() = runBlocking {
        val world = World()
        world.grant("u:anna", pageA)
        world.grant("l:link1", pageB)
        val anna = world.socket("u:anna")
        val guest = world.socket("l:link1")
        world.open(anna, workspaceId, pageA)
        // A subscription the guest may not hold (it can't open one; here it is forced, as a race would): nothing.
        world.open(guest, workspaceId, pageA)
        world.registry.presence(anna, workspaceId, pageA)
        world.registry.presence(guest, workspaceId, pageA)
        world.registry.flush()
        assertEquals(emptyList(), guest.received)
        assertEquals(null, anna.lastViewers(pageA), "and it isn't listed either")
        // Presence for a page the socket never opened is ignored.
        world.registry.presence(guest, workspaceId, pageB)
        world.registry.flush()
        assertEquals(null, anna.lastViewers(pageB))
    }

    @Test
    fun linkGuestsAreGuestsWithOpaqueIdsPerSession() = runBlocking {
        val world = World()
        world.grant("u:anna", pageA)
        world.grant("l:link1", pageA)
        val anna = world.socket("u:anna")
        val firstGuest = world.socket("l:link1", connectionKey = "session:s1")
        val firstGuestSecondTab = world.socket("l:link1", connectionKey = "session:s1")
        val secondGuest = world.socket("l:link1", connectionKey = "session:s2")
        for (socket in listOf(anna, firstGuest, firstGuestSecondTab, secondGuest)) {
            world.open(socket, workspaceId, pageA)
            world.registry.presence(socket, workspaceId, pageA)
        }
        world.registry.flush()
        val seenByAnna = anna.lastViewers(pageA)!!
        assertEquals(2, seenByAnna.size, "two link sessions, two guests: $seenByAnna")
        assertTrue(seenByAnna.all { it.guest && it.displayName == "Visitor" })
        assertTrue(seenByAnna.none { "link1" in it.id }, "never the link's id")
        assertNotEquals(seenByAnna[0].id, seenByAnna[1].id)
        // A guest's own other tab is left out; the other guest is listed.
        assertEquals(listOf("anna", seenByAnna[1].id), firstGuest.lastViewers(pageA)?.map { it.id })
        assertEquals(listOf("anna", seenByAnna[0].id), secondGuest.lastViewers(pageA)?.map { it.id })
        // Ids are stable while the session is there.
        world.registry.presence(firstGuest, workspaceId, null)
        world.registry.flush()
        world.registry.presence(firstGuest, workspaceId, pageA)
        world.registry.flush()
        assertEquals(seenByAnna.map { it.id }.toSet(), anna.lastViewers(pageA)?.map { it.id }?.toSet())
    }

    @Test
    fun announcementsExpireWithoutHeartbeatAndEndWithTheSocket() = runBlocking {
        val world = World()
        world.grant("u:anna", pageA)
        world.grant("u:ben", pageA)
        world.grant("u:cleo", pageA)
        val anna = world.socket("u:anna")
        val ben = world.socket("u:ben")
        val cleo = world.socket("u:cleo")
        for (socket in listOf(anna, ben, cleo)) {
            world.open(socket, workspaceId, pageA)
            world.registry.presence(socket, workspaceId, pageA)
        }
        world.registry.flush()
        assertEquals(listOf("ben", "cleo"), anna.lastViewers(pageA)?.map { it.id })
        // Ben keeps sending heartbeats, Cleo goes silent.
        for (step in 1..3) {
            world.now += 25_000
            world.registry.presence(ben, workspaceId, pageA)
            world.registry.flush()
        }
        assertEquals(listOf("ben"), anna.lastViewers(pageA)?.map { it.id }, "Cleo expired after 60 s")
        world.registry.disconnected(ben)
        world.registry.flush()
        assertEquals(emptyList(), anna.lastViewers(pageA), "Ben's socket closed")
    }

    @Test
    fun changesWithinOneSecondAreConflated() = runBlocking {
        val world = World()
        world.grant("u:anna", pageA, pageB)
        world.grant("u:ben", pageA, pageB)
        val anna = world.socket("u:anna")
        val ben = world.socket("u:ben")
        for (socket in listOf(anna, ben)) {
            world.open(socket, workspaceId, pageA)
            world.open(socket, workspaceId, pageB)
        }
        world.registry.presence(anna, workspaceId, pageA)
        world.registry.presence(anna, workspaceId, pageB)
        world.registry.presence(anna, workspaceId, pageA)
        world.registry.flush()
        assertEquals(1, ben.received.size, "one message: ${ben.received}")
        assertEquals(listOf("anna"), ben.lastViewers(pageA)?.map { it.id })
        assertEquals(null, ben.lastViewers(pageB))
    }

    /**
     * Random sockets, page subscriptions, announcements, hiding, access changes (with and without the socket's re-check
     * catching up), disconnects and time; after every flush, every message and every recipient's latest list must match
     * a model of who may see whom now.
     */
    @Test
    fun randomHistoriesNeverShowAnyoneToSomeoneWhoMayNotSeeThePage() = runBlocking {
        val seeds = 200
        var messages = 0
        for (seed in 1..seeds) {
            try {
                messages += randomRun(seed)
            } catch (failure: AssertionError) {
                throw AssertionError("presence seed $seed: ${failure.message}", failure)
            }
        }
        assertTrue(messages > seeds, "messages were checked ($messages)")
    }

    private suspend fun randomRun(seed: Int): Int {
        val random = Random(seed)
        val world = World()
        val pages = listOf(pageA, pageB, PageId.generate().value)
        val principals = listOf("u:anna", "u:ben", "u:cleo", "l:link1", "l:link2")
        for (principal in principals) for (pageId in pages) if (random.nextBoolean()) world.grant(principal, pageId)
        val sockets = ArrayList<FakeSocket>()
        val subscriptions = HashMap<FakeSocket, MutableSet<String>>()
        class Announced(val pageId: String, var lastSeen: Long)
        val announced = HashMap<FakeSocket, Announced>()
        var checked = 0

        fun identityOf(socket: FakeSocket) = if (socket.peer.principalKey.startsWith("l:")) "${socket.peer.principalKey}|${socket.peer.connectionKey}" else socket.peer.principalKey

        repeat(120) {
            when (random.nextInt(10)) {
                0 -> if (sockets.size < 8) {
                    val principal = principals.random(random)
                    val session = if (principal.startsWith("l:")) "session:${principal}-${random.nextInt(2)}" else "session:${principal}-${random.nextInt(3)}"
                    sockets += world.socket(principal, session)
                }
                1, 2 -> sockets.randomOrNull(random)?.let { socket ->
                    // The socket opens only pages it may view now (A27); the registry trusts that.
                    val pageId = pages.random(random)
                    if (world.canView(socket.peer.principalKey, pageId) && subscriptions[socket]?.contains(pageId) != true) {
                        world.open(socket, workspaceId, pageId)
                        subscriptions.getOrPut(socket) { HashSet() } += pageId
                    }
                }
                3 -> sockets.randomOrNull(random)?.let { socket ->
                    val pageId = subscriptions[socket]?.randomOrNull(random) ?: return@let
                    world.registry.pageClosed(socket, workspaceId, pageId)
                    subscriptions[socket]?.remove(pageId)
                    socket.received.removeAll { it.presence?.pageId == pageId }
                    if (announced[socket]?.pageId == pageId) announced.remove(socket)
                }
                4, 5 -> sockets.randomOrNull(random)?.let { socket ->
                    // The socket passes on presence only for a page it holds whose access holds now (A28).
                    val pageId = if (random.nextInt(4) == 0) null else subscriptions[socket]?.randomOrNull(random)
                    if (pageId != null && !world.canView(socket.peer.principalKey, pageId)) return@let
                    world.registry.presence(socket, workspaceId, pageId)
                    if (pageId == null) {
                        announced.remove(socket)
                    } else {
                        val current = announced[socket]
                        if (current != null && current.pageId == pageId) current.lastSeen = world.now else announced[socket] = Announced(pageId, world.now)
                    }
                }
                6 -> {
                    // An access change; half the time the sockets' re-check drops what is no longer visible right away.
                    val principal = principals.random(random)
                    val pageId = pages.random(random)
                    if (world.canView(principal, pageId)) world.revoke(principal, pageId) else world.grant(principal, pageId)
                    if (random.nextBoolean()) {
                        for (socket in sockets.filter { it.peer.principalKey == principal }) {
                            if (subscriptions[socket]?.contains(pageId) == true && !world.canView(principal, pageId)) {
                                world.registry.pageClosed(socket, workspaceId, pageId)
                                subscriptions[socket]?.remove(pageId)
                                socket.received.removeAll { it.presence?.pageId == pageId }
                                if (announced[socket]?.pageId == pageId) announced.remove(socket)
                            }
                        }
                    }
                }
                7 -> sockets.randomOrNull(random)?.let { socket ->
                    world.registry.disconnected(socket)
                    sockets.remove(socket)
                    subscriptions.remove(socket)
                    announced.remove(socket)
                }
                8 -> world.now += random.nextLong(1_000, 30_000)
                else -> {
                    world.registry.flush()
                    announced.entries.removeAll { world.now - it.value.lastSeen > 60_000 }
                    for (socket in sockets) {
                        for (message in socket.takeAll()) {
                            val presence = message.presence ?: fail("only presence messages: $message")
                            checked++
                            if (!world.canView(socket.peer.principalKey, presence.pageId)) fail("${socket.peer.principalKey} can't view ${presence.pageId} but got $presence")
                            if (presence.pageId !in subscriptions[socket].orEmpty()) fail("${socket.peer.principalKey} got presence for a page it doesn't hold")
                            assertEquals(presence.viewers.size, presence.viewers.map { it.id }.toSet().size, "each viewer once")
                            socket.received += message
                        }
                        // The latest list for each held page the socket may view is exactly who may be shown to it now.
                        for (pageId in subscriptions[socket].orEmpty()) {
                            if (!world.canView(socket.peer.principalKey, pageId)) continue
                            val expected = announced.filter { (viewer, announcement) ->
                                announcement.pageId == pageId &&
                                    pageId in subscriptions[viewer].orEmpty() &&
                                    world.canView(viewer.peer.principalKey, pageId) &&
                                    identityOf(viewer) != identityOf(socket)
                            }.keys.map { viewer -> viewer.peer.principalKey.takeIf { !it.startsWith("l:") }?.removePrefix("u:") ?: identityOf(viewer) }.toSet()
                            val shown = socket.lastViewers(pageId).orEmpty()
                            val shownKeys = shown.map { viewer -> if (viewer.guest) "guest" else viewer.id }
                            val expectedKeys = expected.map { if (it.startsWith("l:")) "guest" else it }
                            assertEquals(expectedKeys.sorted(), shownKeys.sorted(), "${socket.peer.principalKey} on $pageId")
                        }
                        socket.received.removeAll { message -> message.presence?.pageId !in subscriptions[socket].orEmpty() }
                    }
                }
            }
        }
        return checked
    }

    // ------------------------------------------------------------------ RTC R4: carets

    private fun caretAt(clock: Int, block: String = "block-1") =
        io.hiki.core.sync.SocketCaret(block, io.hiki.core.sync.SocketCharRef("dev@$clock", "after"), io.hiki.core.sync.SocketCharRef("dev@$clock", "after"))

    private fun FakeSocket.lastCarets(pageId: String): List<io.hiki.core.sync.PresenceCaret>? =
        received.lastOrNull { it.carets?.pageId == pageId }?.carets?.carets

    @Test
    fun caretsGoOnlyToPermittedViewersPerSessionNeverToOwnDevices() = runBlocking {
        val world = World()
        world.grant("u:anna", pageA)
        world.grant("u:ben", pageA)
        world.grant("u:carl", pageA)
        val annaLaptop = world.socket("u:anna")
        val annaPhone = world.socket("u:anna")
        val ben = world.socket("u:ben")
        val carl = world.socket("u:carl")
        for (socket in listOf(annaLaptop, annaPhone, ben, carl)) world.open(socket, workspaceId, pageA)
        // Carl loses access before anything is said; he still (racily) holds the subscription.
        world.revoke("u:carl", pageA)
        world.registry.presence(annaLaptop, workspaceId, pageA, caretAt(1))
        world.registry.presence(annaPhone, workspaceId, pageA, caretAt(7))
        world.registry.presence(ben, workspaceId, pageA)
        world.registry.flushCarets()

        val benSees = ben.lastCarets(pageA)!!
        assertEquals(listOf("anna", "anna"), benSees.map { it.viewerId }, "one caret per session: Anna's laptop and phone")
        assertEquals(listOf("dev@1", "dev@7"), benSees.map { it.focus.id })
        assertEquals(2, benSees.map { it.sessionId }.toSet().size)
        assertTrue(benSees.none { caret -> caret.sessionId == annaLaptop.peer.socketId.toString() || caret.sessionId == annaPhone.peer.socketId.toString() }, "opaque session ids")
        assertEquals(null, annaLaptop.lastCarets(pageA), "her own phone's caret never reaches her laptop")
        assertEquals(null, annaPhone.lastCarets(pageA))
        assertEquals(emptyList(), carl.received, "no access: no carets")

        // Conflation: many updates between flushes send only the latest; no change sends nothing.
        ben.takeAll()
        for (clock in 2..20) world.registry.presence(annaLaptop, workspaceId, pageA, caretAt(clock))
        world.registry.flushCarets()
        val messages = ben.takeAll()
        assertEquals(1, messages.size)
        assertEquals("dev@20", messages.single().carets!!.carets.first().focus.id)
        world.registry.flushCarets()
        world.registry.flush()
        assertEquals(emptyList(), ben.takeAll().filter { it.carets != null })
    }

    @Test
    fun aHiddenViewerSendsNoCaretAndHidingClearsIt() = runBlocking {
        val world = World()
        world.grant("u:anna", pageA)
        world.grant("u:ben", pageA)
        val anna = world.socket("u:anna")
        val ben = world.socket("u:ben")
        world.open(anna, workspaceId, pageA)
        world.open(ben, workspaceId, pageA)
        // Ben hides himself: a caret with `pageId` null is no caret (his app sends none anyway).
        world.registry.presence(ben, workspaceId, null, caretAt(3))
        world.registry.presence(anna, workspaceId, pageA, caretAt(1))
        world.registry.flushCarets()
        world.registry.flush()
        assertEquals(null, anna.lastCarets(pageA), "Anna never learns where Ben is")
        assertEquals(listOf("anna"), ben.lastCarets(pageA)?.map { it.viewerId }, "Ben still sees Anna's caret")

        // Anna hides herself: her caret goes at once (next caret flush), along with her presence.
        world.registry.presence(anna, workspaceId, null)
        world.registry.flushCarets()
        assertEquals(emptyList(), ben.lastCarets(pageA))
    }

    @Test
    fun revokingAccessDropsCaretsBothWaysInTheNextFlush() = runBlocking {
        val world = World()
        world.grant("u:anna", pageA)
        world.grant("u:ben", pageA)
        val anna = world.socket("u:anna")
        val ben = world.socket("u:ben")
        world.open(anna, workspaceId, pageA)
        world.open(ben, workspaceId, pageA)
        world.registry.presence(anna, workspaceId, pageA, caretAt(1))
        world.registry.presence(ben, workspaceId, pageA, caretAt(2))
        world.registry.flush()
        assertEquals(1, anna.lastCarets(pageA)?.size)
        anna.takeAll()
        ben.takeAll()

        world.revoke("u:ben", pageA)
        // Ben keeps moving his caret before the socket's re-check drops him: none of it reaches Anna, nothing reaches Ben.
        world.registry.presence(ben, workspaceId, pageA, caretAt(5))
        world.registry.presence(anna, workspaceId, pageA, caretAt(6))
        world.registry.flushCarets()
        world.registry.flush()
        assertEquals(emptyList(), anna.lastCarets(pageA), "Ben's caret is gone from Anna's page")
        assertEquals(emptyList(), ben.takeAll(), "and Ben hears no more carets")
    }

    @Test
    fun malformedCaretsAreNotRelayed() = runBlocking {
        val world = World()
        world.grant("u:anna", pageA)
        world.grant("u:ben", pageA)
        val anna = world.socket("u:anna")
        val ben = world.socket("u:ben")
        world.open(anna, workspaceId, pageA)
        world.open(ben, workspaceId, pageA)
        world.registry.presence(ben, workspaceId, pageA)
        val tooLong = io.hiki.core.sync.SocketCaret("x".repeat(500), io.hiki.core.sync.SocketCharRef(), io.hiki.core.sync.SocketCharRef())
        val badSide = io.hiki.core.sync.SocketCaret("b", io.hiki.core.sync.SocketCharRef("d@1", "middle"), io.hiki.core.sync.SocketCharRef())
        for (caret in listOf(tooLong, badSide)) {
            world.registry.presence(anna, workspaceId, pageA, caret)
            world.registry.flushCarets()
            world.registry.flush()
            assertEquals(null, ben.lastCarets(pageA), "$caret")
        }
    }

    @Test
    fun caretUpdatesHaveTheirOwnBudget() {
        val budget = CaretBudget()
        val caretFrame = """{"presence":{"workspaceId":"w","pageId":"p","caret":{"blockId":"b","anchor":{},"focus":{}}}}"""
        repeat(io.hiki.core.sync.SocketLimits.CARET_BURST) { assertTrue(budget.take(caretFrame), "within the budget") }
        assertEquals(false, budget.take(caretFrame), "beyond it, carets count against the control limit")
        assertEquals(false, CaretBudget().take("""{"presence":{"workspaceId":"w","pageId":"p"}}"""), "presence without a caret counts as usual")
        assertEquals(false, CaretBudget().take("""{"open":{"workspaceId":"w","pageId":"caret"}}"""))
    }

    private companion object {
        val json = Json { ignoreUnknownKeys = false }
    }
}
