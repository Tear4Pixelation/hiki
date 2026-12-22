package io.hiki.storage

import io.hiki.core.sync.PresenceViewer
import io.hiki.core.sync.SocketPage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** Presence through the shared socket (A28, M8.9): announcing, pacing, heartbeats, reconnects, the viewers flow. */
class SyncSocketHubPresenceTest {
    private class FakeSocket : SyncSocketConnection {
        val fromServer = Channel<String>(Channel.UNLIMITED)
        val sent = MutableStateFlow<List<Pair<TimeSource.Monotonic.ValueTimeMark, String>>>(emptyList())
        override val incoming: ReceiveChannel<String> = fromServer

        override suspend fun send(text: String) {
            sent.value = sent.value + (TimeSource.Monotonic.markNow() to text)
        }

        fun presence(): List<String> = sent.value.map { it.second }.filter { it.startsWith("{\"presence\"") }
    }

    private class FakeConnector : SyncSocketConnector {
        val sockets = MutableStateFlow<List<FakeSocket>>(emptyList())

        override suspend fun connect(session: suspend (SyncSocketConnection) -> Unit) {
            val socket = FakeSocket()
            sockets.value = sockets.value + socket
            session(socket)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val connector = FakeConnector()
    private val hub = SyncSocketHub(
        connector, scope,
        retryPolicy = RetryPolicy(initialDelay = 10.milliseconds, maximumDelay = 50.milliseconds, random = Random(1)),
        linger = 200.milliseconds,
        subscribeDebounce = 20.milliseconds,
        messageBudget = 100,
        presenceMinInterval = 100.milliseconds,
        presenceHeartbeat = 400.milliseconds,
    )

    @AfterTest
    fun tearDown() {
        hub.close()
        scope.cancel()
    }

    private suspend fun socket(index: Int): FakeSocket = connector.sockets.first { it.size > index }[index]

    private suspend fun FakeSocket.awaitPresence(count: Int): List<String> = sent.first { list -> list.count { it.second.startsWith("{\"presence\"") } >= count }
        .map { it.second }.filter { it.startsWith("{\"presence\"") }

    private val pageOne = SocketPage("workspace-a", "page-1")
    private val pageTwo = SocketPage("workspace-a", "page-2")

    @Test
    fun theAnnouncedPageIsSentPacedWithHeartbeatsAndWithdrawn(): Unit = runBlocking {
        withTimeout(10.seconds) {
            // Nothing is announced without the page's subscription.
            hub.announce(pageOne)
            delay(150)
            hub.openPage("workspace-a", "page-1")
            val socket = socket(0)
            val first = socket.awaitPresence(1)
            assertEquals("""{"presence":{"workspaceId":"workspace-a","pageId":"page-1"}}""", first.single())
            val opens = socket.sent.value.indexOfFirst { it.second.startsWith("{\"open\"") }
            val presence = socket.sent.value.indexOfFirst { it.second.startsWith("{\"presence\"") }
            assertTrue(opens in 0 until presence, "the subscription goes first")

            // A heartbeat follows while it stands.
            assertEquals(first.single(), socket.awaitPresence(2)[1])

            // Quick switches are paced: never two within the interval, and the last one wins.
            hub.openPage("workspace-a", "page-2")
            repeat(5) { index ->
                hub.announce(if (index % 2 == 0) pageTwo else pageOne)
                delay(10)
            }
            delay(300)
            val marks = socket.sent.value.filter { it.second.startsWith("{\"presence\"") }.map { it.first }
            for (i in 1 until marks.size) assertTrue(marks[i] - marks[i - 1] >= 90.milliseconds, "paced: ${marks.map { it.elapsedNow() }}")
            assertEquals("""{"presence":{"workspaceId":"workspace-a","pageId":"page-2"}}""", socket.presence().last())

            // Withdrawn (window hidden, or "Show others" off): one `pageId` null, then silence (no heartbeats).
            hub.announce(null)
            val withdrawn = socket.sent.first { list -> list.last().second.contains("\"presence\"") && !list.last().second.contains("pageId") }
            assertEquals("""{"presence":{"workspaceId":"workspace-a"}}""", withdrawn.last().second)
            val count = socket.presence().size
            delay(600)
            assertEquals(count, socket.presence().size)
        }
    }

    @Test
    fun aReconnectAnnouncesAgainAndViewersFollowTheServer(): Unit = runBlocking {
        withTimeout(10.seconds) {
            val nudges = scope.launch {
                try {
                    hub.workspaceNudges("workspace-a").collect {}
                } catch (dropped: SyncTransportException.Network) {
                    // Reconnects by itself.
                }
            }
            hub.openPage("workspace-a", "page-1")
            hub.announce(pageOne)
            val socket = socket(0)
            socket.awaitPresence(1)
            val anna = PresenceViewer("anna", "Anna", 3)
            val guest = PresenceViewer("opaque", "Visitor", 5, guest = true)
            socket.fromServer.send("""{"presence":{"workspaceId":"workspace-a","pageId":"page-1","viewers":[{"id":"anna","displayName":"Anna","colorIndex":3},{"id":"opaque","displayName":"Visitor","colorIndex":5,"guest":true,"blockId":"later"}]}}""")
            assertEquals(listOf(anna, guest), hub.viewersOf("workspace-a", "page-1").first { it.isNotEmpty() }, "unknown fields (RTC's later) are ignored")
            // A list for a page that isn't open here is ignored.
            socket.fromServer.send("""{"presence":{"workspaceId":"workspace-a","pageId":"page-9","viewers":[{"id":"anna","displayName":"Anna","colorIndex":3}]}}""")
            socket.fromServer.send("""{"presence":{"workspaceId":"workspace-a","pageId":"page-1","viewers":[{"id":"anna","displayName":"Anna","colorIndex":3}]}}""")
            assertEquals(listOf(anna), hub.viewersOf("workspace-a", "page-1").first { it.size == 1 })
            assertEquals(setOf(pageOne), hub.viewers.value.keys)

            // The socket drops: the lists clear (stale), and the new socket is told the page again.
            socket.fromServer.close()
            hub.viewers.first { it.isEmpty() }
            val second = socket(1)
            assertEquals("""{"presence":{"workspaceId":"workspace-a","pageId":"page-1"}}""", second.awaitPresence(1).first())
            second.fromServer.send("""{"presence":{"workspaceId":"workspace-a","pageId":"page-1","viewers":[{"id":"anna","displayName":"Anna","colorIndex":3}]}}""")
            hub.viewers.first { it.isNotEmpty() }
            // Access lost: the page's list goes with its subscription.
            second.fromServer.send("""{"access":{"workspaceId":"workspace-a","pageId":"page-1","status":"lost"}}""")
            hub.viewers.first { it.isEmpty() }
            nudges.cancel()
        }
    }
}
