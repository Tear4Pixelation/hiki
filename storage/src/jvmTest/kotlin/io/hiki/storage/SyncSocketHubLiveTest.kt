package io.hiki.storage

import io.hiki.core.sync.PushResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * RTC R3 in the shared socket (docs/rtc.md §4.1, §4.2) against a fake server: `hello` first, the live state from the
 * answer and `liveOff`, socket pushes matched to their acks in order (or null: the caller uses HTTP), `live` messages
 * only for open pages, and a drop that ends live and every waiting push.
 */
class SyncSocketHubLiveTest {
    private class FakeSocket : SyncSocketConnection {
        val fromServer = Channel<String>(Channel.UNLIMITED)
        val sent = MutableStateFlow<List<String>>(emptyList())
        override val incoming: ReceiveChannel<String> = fromServer

        override suspend fun send(text: String) {
            sent.value = sent.value + text
        }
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
        ackTimeout = 500.milliseconds,
    )

    @AfterTest
    fun tearDown() {
        hub.close()
        scope.cancel()
    }

    private suspend fun socket(index: Int): FakeSocket = connector.sockets.first { it.size > index }[index]

    @Test
    fun helloLiveAcksAndLiveOperations(): Unit = runBlocking {
        withTimeout(10.seconds) {
            // A drop ends the nudge flow with a network failure (the SyncClient reconnects); caught here.
            val nudges = scope.launch { runCatching { hub.workspaceNudges("workspace-a").collect {} } }
            val socket = socket(0)
            // The handshake is the first message; until the answer the socket isn't live and pushes go over HTTP.
            assertEquals("""{"hello":{"opsVersion":${io.hiki.core.operations.CoreProtocol.OPS_VERSION},"live":true}}""", socket.sent.first { it.isNotEmpty() }.first())
            assertNull(hub.pushOperations("workspace-a", listOf("{}")))
            socket.fromServer.send("""{"hello":{"live":true}}""")
            hub.live.first { it }

            // Two pushes in flight are answered in order.
            val first = async { hub.pushOperations("workspace-a", listOf("""{"a":1}""")) }
            socket.sent.first { list -> list.any { it.startsWith("{\"op\"") } }
            val second = async { hub.pushOperations("workspace-a", listOf("""{"b":2}""", """{"c":3}""")) }
            val frames = socket.sent.first { list -> list.count { it.startsWith("{\"op\"") } == 2 }.filter { it.startsWith("{\"op\"") }
            assertEquals("""{"op":{"workspaceId":"workspace-a","operations":[{"a":1}]}}""", frames[0])
            assertEquals("""{"op":{"workspaceId":"workspace-a","operations":[{"b":2},{"c":3}]}}""", frames[1])
            socket.fromServer.send("""{"ack":{"workspaceId":"workspace-a","results":[{"status":"accepted"}]}}""")
            socket.fromServer.send("""{"ack":{"workspaceId":"workspace-a","error":"rateLimited","retryAfterSeconds":3}}""")
            assertEquals(listOf<PushResult>(PushResult.Accepted), first.await()!!.results)
            assertEquals("rateLimited", second.await()!!.error)
            assertEquals(3, second.await()!!.retryAfterSeconds)

            // A frame larger than the server reads is never sent.
            assertNull(hub.pushOperations("workspace-a", listOf("\"" + "x".repeat(70_000) + "\"")))

            // Live operations only for a page open here.
            val received = Channel<io.hiki.core.sync.SocketLive>(Channel.UNLIMITED)
            scope.launch { hub.liveOperations.collect { received.send(it) } }
            hub.openPage("workspace-a", PAGE)
            val operation = """{"operationId":"$OPERATION","deviceId":"$DEVICE","deviceSequence":1,"createdAt":"2026-11-24T12:00:00Z","changes":[]}"""
            socket.fromServer.send("""{"live":{"workspaceId":"workspace-a","pageId":"$OTHER_PAGE","operation":$operation}}""")
            socket.fromServer.send("""{"live":{"workspaceId":"workspace-a","pageId":"$PAGE","operation":$operation}}""")
            assertEquals(PAGE, received.receive().pageId)
            assertTrue(received.tryReceive().isFailure)

            // `liveOff`: not live; a waiting push ends with null (it goes over HTTP).
            val waiting = async { hub.pushOperations("workspace-a", listOf("{}")) }
            socket.sent.first { list -> list.count { it.startsWith("{\"op\"") } == 3 }
            socket.fromServer.send("""{"liveOff":{}}""")
            assertNull(waiting.await())
            hub.live.first { !it }

            // Back on, then the socket drops: not live, and the next connection says hello again.
            socket.fromServer.send("""{"hello":{"live":true}}""")
            hub.live.first { it }
            val dropped = async { hub.pushOperations("workspace-a", listOf("{}")) }
            socket.sent.first { list -> list.count { it.startsWith("{\"op\"") } == 4 }
            socket.fromServer.close()
            assertNull(dropped.await())
            assertFalse(hub.live.value)
            val again = socket(1)
            again.sent.first { list -> list.firstOrNull()?.startsWith("{\"hello\"") == true }
            nudges.cancel()
        }
    }

    @Test
    fun aServerThatIsNotAskedGetsNoHello(): Unit = runBlocking {
        val quiet = SyncSocketHub(connector, scope, messageBudget = 100, askForLive = { false })
        withTimeout(10.seconds) {
            val nudges = scope.launch { quiet.workspaceNudges("workspace-a").collect {} }
            val socket = socket(0)
            socket.sent.first { list -> list.any { it.startsWith("{\"subscribe\"") } }
            assertTrue(socket.sent.value.none { it.startsWith("{\"hello\"") })
            nudges.cancel()
        }
        quiet.close()
    }

    private companion object {
        const val PAGE = "01a20000-0000-7000-8000-000000000001"
        const val OTHER_PAGE = "01a20000-0000-7000-8000-000000000002"
        const val OPERATION = "01a20000-0000-7000-8000-000000000003"
        const val DEVICE = "01a20000-0000-7000-8000-000000000004"
    }
}
