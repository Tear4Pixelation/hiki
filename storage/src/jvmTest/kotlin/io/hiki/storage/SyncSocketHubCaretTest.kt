package io.hiki.storage

import io.hiki.core.sync.PresenceCaret
import io.hiki.core.sync.SocketCaret
import io.hiki.core.sync.SocketCharRef
import io.hiki.core.sync.SocketClientMessage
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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** Carets through the shared socket (RTC R4): sent with presence, throttled to 10/s and conflated, only while announced. */
class SyncSocketHubCaretTest {
    private class FakeSocket : SyncSocketConnection {
        val fromServer = Channel<String>(Channel.UNLIMITED)
        val sent = MutableStateFlow<List<Pair<TimeSource.Monotonic.ValueTimeMark, String>>>(emptyList())
        override val incoming: ReceiveChannel<String> = fromServer

        override suspend fun send(text: String) {
            sent.value = sent.value + (TimeSource.Monotonic.markNow() to text)
        }

        fun presence(): List<Pair<TimeSource.Monotonic.ValueTimeMark, SocketClientMessage>> = sent.value
            .filter { it.second.startsWith("{\"presence\"") }
            .map { it.first to json.decodeFromString(SocketClientMessage.serializer(), it.second) }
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
        // A small control budget: carets must not use it up.
        messageBudget = 4,
        presenceMinInterval = 1_000.milliseconds,
        presenceHeartbeat = 25.seconds,
        caretMinInterval = 100.milliseconds,
        // No live handshake: `hello` would take one of the four control messages this test counts on.
        askForLive = { false },
    )

    @AfterTest
    fun tearDown() {
        hub.close()
        scope.cancel()
    }

    private val page = SocketPage("workspace-a", "page-1")

    private fun caretAt(clock: Int) = SocketCaret("block-1", SocketCharRef("dev@$clock", "after"), SocketCharRef("dev@$clock", "after"))

    @Test
    fun caretChangesAreThrottledConflatedAndSentOnlyWhileAnnounced(): Unit = runBlocking {
        withTimeout(10.seconds) {
            hub.openPage(page.workspaceId, page.pageId)
            val socket = connector.sockets.first { it.isNotEmpty() }[0]
            // Not announced (hidden): the caret is never sent.
            hub.reportCaret(page, caretAt(0))
            delay(250)
            assertEquals(emptyList(), socket.presence())

            hub.announce(page)
            val first = socket.sent.first { list -> list.any { it.second.startsWith("{\"presence\"") } }
            val announced = socket.presence().single().second.presence!!
            assertEquals(caretAt(0), announced.caret, "the first presence carries the caret")
            assertTrue(first.isNotEmpty())

            // 50 changes within ~1 s: at most ~10 messages, at least 90 ms apart, and the last one wins.
            repeat(50) { index ->
                hub.reportCaret(page, caretAt(index + 1))
                delay(20)
            }
            delay(300)
            val messages = socket.presence()
            val caretMessages = messages.drop(1)
            assertTrue(caretMessages.size in 5..13, "throttled to 10/s: ${caretMessages.size}")
            for (i in 1 until messages.size) assertTrue(messages[i].first - messages[i - 1].first >= 90.milliseconds, "paced")
            assertEquals(caretAt(50), messages.last().second.presence!!.caret)
            assertTrue(messages.all { it.second.presence!!.pageId == page.pageId })

            // The caret leaves the page's text: one message without it.
            hub.reportCaret(page, null)
            socket.sent.first { list -> list.last().second.startsWith("{\"presence\"") && "caret" !in list.last().second }

            // Hidden again: the withdrawal carries no caret, and nothing more follows.
            hub.reportCaret(page, caretAt(99))
            delay(150)
            hub.announce(null)
            socket.sent.first { list -> list.last().second == """{"presence":{"workspaceId":"workspace-a"}}""" }
            val count = socket.presence().size
            hub.reportCaret(page, caretAt(100))
            delay(300)
            assertEquals(count, socket.presence().size)
        }
    }

    @Test
    fun caretsFromTheServerAreKeptPerOpenPageAndCleared(): Unit = runBlocking {
        withTimeout(10.seconds) {
            hub.openPage(page.workspaceId, page.pageId)
            val socket = connector.sockets.first { it.isNotEmpty() }[0]
            socket.fromServer.send("""{"carets":{"workspaceId":"workspace-a","pageId":"page-1","carets":[{"viewerId":"anna","sessionId":"s1","blockId":"b","anchor":{"id":"d@1"},"focus":{"id":"d@3","side":"after"},"typing":true}]}}""")
            val carets = hub.caretsOf(page.workspaceId, page.pageId).first { it.isNotEmpty() }
            assertEquals(listOf(PresenceCaret("anna", "s1", "b", SocketCharRef("d@1", "before"), SocketCharRef("d@3", "after"), typing = true)), carets)
            // Not open here: ignored.
            socket.fromServer.send("""{"carets":{"workspaceId":"workspace-a","pageId":"page-9","carets":[{"viewerId":"anna","sessionId":"s1","blockId":"b","anchor":{},"focus":{}}]}}""")
            socket.fromServer.send("""{"access":{"workspaceId":"workspace-a","pageId":"page-1","status":"lost"}}""")
            hub.carets.first { it.isEmpty() }
        }
    }

    private companion object {
        val json = Json { ignoreUnknownKeys = true }
    }
}
