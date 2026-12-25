package io.hiki.storage

import io.hiki.core.sync.SocketLimits
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The shared socket (A27, M8.4b) against a fake server: routing, subscriptions, page subscriptions, revocation. */
class SyncSocketHubTest {
    /** One fake socket: what the client sent, and a channel the test pushes server frames into. */
    private class FakeSocket(private val beforeSend: suspend (String) -> Unit = {}) : SyncSocketConnection {
        val fromServer = Channel<String>(Channel.UNLIMITED)
        val sent = MutableStateFlow<List<String>>(emptyList())
        override val incoming: ReceiveChannel<String> = fromServer

        override suspend fun send(text: String) {
            beforeSend(text)
            sent.value = sent.value + text
        }
    }

    /** Hands out a new [FakeSocket] per connect; [sockets] lists them. [beforeSend] runs before each frame goes out. */
    private class FakeConnector(private val beforeSend: suspend (String) -> Unit = {}) : SyncSocketConnector {
        val sockets = MutableStateFlow<List<FakeSocket>>(emptyList())

        override suspend fun connect(session: suspend (SyncSocketConnection) -> Unit) {
            val socket = FakeSocket(beforeSend)
            sockets.value = sockets.value + socket
            session(socket)
        }
    }

    /** Uncaught failures of the hub's (or the test's) coroutines: none are expected. */
    private val uncaught = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + kotlinx.coroutines.CoroutineExceptionHandler { _, failure -> uncaught += failure })
    private val connector = FakeConnector()
    private val hub = SyncSocketHub(
        connector, scope,
        retryPolicy = RetryPolicy(initialDelay = 10.milliseconds, maximumDelay = 50.milliseconds, random = Random(1)),
        linger = 200.milliseconds,
        subscribeDebounce = 20.milliseconds,
        // The pacing itself isn't under test here; a reconnect re-sends 9 messages at once.
        messageBudget = 100,
    )

    @AfterTest
    fun tearDown() {
        hub.close()
        scope.cancel()
        assertTrue(uncaught.isEmpty(), "uncaught: $uncaught")
    }

    private suspend fun socket(index: Int): FakeSocket = connector.sockets.first { it.size > index }[index]

    private suspend fun FakeSocket.awaitSent(predicate: (String) -> Boolean): String = sent.first { list -> list.any(predicate) }.first(predicate)

    @Test
    fun nudgesAreRoutedToTheirWorkspaceAndTheSocketIsSubscribedToBoth(): Unit = runBlocking {
        withTimeout(10.seconds) {
            val firstNudges = Channel<Unit>(Channel.UNLIMITED)
            val secondNudges = Channel<Unit>(Channel.UNLIMITED)
            val first = scope.launch { hub.workspaceNudges("workspace-a").collect { firstNudges.send(Unit) } }
            val second = scope.launch { hub.workspaceNudges("workspace-b").collect { secondNudges.send(Unit) } }
            val socket = socket(0)
            // One nudge each on connect; one socket for both.
            firstNudges.receive()
            secondNudges.receive()
            socket.awaitSent { "workspace-a" in it && "workspace-b" in it && it.startsWith("{\"subscribe\"") }
            assertEquals(1, connector.sockets.value.size)
            // No null fields on the wire: exactly one field per message.
            assertTrue(socket.sent.value.none { "null" in it })

            socket.fromServer.send("""{"feed":{"workspaceId":"workspace-b"}}""")
            secondNudges.receive()
            assertTrue(firstNudges.tryReceive().isFailure)
            socket.fromServer.send("""{"feed":{"workspaceId":"workspace-a"}}""")
            firstNudges.receive()
            assertTrue(secondNudges.tryReceive().isFailure)

            // A workspace that stops syncing leaves the subscription.
            second.cancel()
            socket.awaitSent { it == """{"subscribe":{"workspaces":["workspace-a"]}}""" }
            first.cancel()
        }
    }

    /**
     * User report 2026-11-28 (an agent's writes stayed out of the open app until restart): a workspace that starts
     * syncing while a new connection is still sending its first messages (here: the editor's page subscription, which
     * opened the socket) must still be subscribed. A hosted server nudges only subscribed workspaces, so a missed
     * `subscribe` meant no live changes for the whole connection.
     */
    @Test
    fun aWorkspaceRegisteredWhileTheConnectionStartsIsStillSubscribed(): Unit = runBlocking {
        withTimeout(10.seconds) {
            val openSending = CompletableDeferred<Unit>()
            val releaseOpen = CompletableDeferred<Unit>()
            val gatedConnector = FakeConnector { text ->
                if (text.startsWith("{\"open\"")) {
                    openSending.complete(Unit)
                    releaseOpen.await()
                }
            }
            val gatedHub = SyncSocketHub(gatedConnector, scope, linger = 200.milliseconds, subscribeDebounce = 20.milliseconds, messageBudget = 100)
            try {
                // The page subscription opens the socket; its first subscribe names no workspace yet.
                assertEquals(PageSubscriptionResult.Requested, gatedHub.openPage("workspace-a", "page-1"))
                openSending.await()
                // The workspace's sync starts listening while the connection is still sending its page subscription.
                val listener = scope.launch { gatedHub.workspaceNudges("workspace-a").collect {} }
                val socket = gatedConnector.sockets.first { it.isNotEmpty() }.first()
                kotlinx.coroutines.delay(50)
                releaseOpen.complete(Unit)
                socket.awaitSent { it == """{"subscribe":{"workspaces":["workspace-a"]}}""" }
                listener.cancel()
            } finally {
                gatedHub.close()
            }
        }
    }

    /**
     * A page opened while the connection is still sending its first messages: [SyncSocketHub.openPage] returns at once
     * (it used to wait on the send lock behind them, which deadlocked the test above whenever the connection won the
     * race), and the page is opened exactly once on the connection (it used to be sent both by openPage and by the
     * connection's start).
     */
    @Test
    fun aPageOpenedWhileTheConnectionStartsIsOpenedOnceAndNeverWaits(): Unit = runBlocking {
        withTimeout(10.seconds) {
            val subscribeSending = CompletableDeferred<Unit>()
            val releaseSubscribe = CompletableDeferred<Unit>()
            val gatedConnector = FakeConnector { text ->
                if (text.startsWith("{\"subscribe\"") && !subscribeSending.isCompleted) {
                    subscribeSending.complete(Unit)
                    releaseSubscribe.await()
                }
            }
            val gatedHub = SyncSocketHub(gatedConnector, scope, linger = 200.milliseconds, subscribeDebounce = 20.milliseconds, messageBudget = 100)
            try {
                // The workspace's sync opens the socket; its first subscribe is held mid-send.
                val listener = scope.launch { gatedHub.workspaceNudges("workspace-a").collect {} }
                subscribeSending.await()
                val result = withTimeout(2.seconds) { gatedHub.openPage("workspace-a", "page-1") }
                assertEquals(PageSubscriptionResult.Requested, result)
                releaseSubscribe.complete(Unit)
                val socket = gatedConnector.sockets.first { it.isNotEmpty() }.first()
                val open = """{"open":{"workspaceId":"workspace-a","pageId":"page-1"}}"""
                socket.awaitSent { it == open }
                kotlinx.coroutines.delay(200)
                assertEquals(1, socket.sent.value.count { it == open }, "opened once: ${socket.sent.value}")
                listener.cancel()
            } finally {
                gatedHub.close()
            }
        }
    }

    @Test
    fun hiddenChangedOnAnotherDeviceIsReported(): Unit = runBlocking {
        withTimeout(10.seconds) {
            val events = Channel<SyncSocketEvent>(Channel.UNLIMITED)
            scope.launch { hub.events.collect { events.send(it) } }
            val nudges = scope.launch { hub.workspaceNudges("workspace-a").collect {} }
            val socket = socket(0)
            socket.fromServer.send("""{"me":{"hiddenChanged":7}}""")
            assertEquals(SyncSocketEvent.HiddenChanged(7), events.receive())
            socket.fromServer.send("""{"files":{"workspaceId":"workspace-a"}}""")
            assertEquals(SyncSocketEvent.FilesChanged("workspace-a"), events.receive())
            nudges.cancel()
        }
    }

    @Test
    fun accessLostOnAnOpenPageDropsItsSubscriptionAndIsReported(): Unit = runBlocking {
        withTimeout(10.seconds) {
            val events = Channel<SyncSocketEvent>(Channel.UNLIMITED)
            scope.launch { hub.events.collect { events.send(it) } }
            val nudges = scope.launch { hub.workspaceNudges("workspace-a").collect {} }
            assertEquals(PageSubscriptionResult.Requested, hub.openPage("workspace-a", "page-1"))
            val socket = socket(0)
            socket.awaitSent { it == """{"open":{"workspaceId":"workspace-a","pageId":"page-1"}}""" }
            socket.fromServer.send("""{"opened":{"workspaceId":"workspace-a","pageId":"page-1"}}""")
            assertEquals(SyncSocketEvent.PageOpened("workspace-a", "page-1"), events.receive())
            socket.fromServer.send("""{"access":{"workspaceId":"workspace-a","pageId":"page-1","status":"lost"}}""")
            assertEquals(SyncSocketEvent.AccessChanged("workspace-a", "page-1", lost = true), events.receive())
            assertTrue(hub.openPages.value.isEmpty())
            nudges.cancel()
        }
    }

    @Test
    fun aPageMovedWhereTheUserCanSeeItCarriesItsTargetWorkspace(): Unit = runBlocking {
        withTimeout(10.seconds) {
            val events = Channel<SyncSocketEvent>(Channel.UNLIMITED)
            scope.launch { hub.events.collect { events.send(it) } }
            val nudges = scope.launch { hub.workspaceNudges("workspace-a").collect {} }
            assertEquals(PageSubscriptionResult.Requested, hub.openPage("workspace-a", "page-1"))
            val socket = socket(0)
            socket.awaitSent { it == """{"open":{"workspaceId":"workspace-a","pageId":"page-1"}}""" }
            socket.fromServer.send("""{"opened":{"workspaceId":"workspace-a","pageId":"page-1"}}""")
            assertEquals(SyncSocketEvent.PageOpened("workspace-a", "page-1"), events.receive())
            socket.fromServer.send("""{"access":{"workspaceId":"workspace-a","pageId":"page-1","status":"lost","targetWorkspaceId":"workspace-b"}}""")
            assertEquals(SyncSocketEvent.AccessChanged("workspace-a", "page-1", lost = true, targetWorkspaceId = "workspace-b"), events.receive())
            // Still a loss: the subscription is dropped as before.
            assertTrue(hub.openPages.value.isEmpty())
            nudges.cancel()
        }
    }

    @Test
    fun atMostEightPagesAreOpenAndTheyAreReopenedAfterAReconnect(): Unit = runBlocking {
        withTimeout(10.seconds) {
            // The drop below fails this flow (as it fails a SyncClient's, which reconnects); expected here.
            val nudges = scope.launch {
                try {
                    hub.workspaceNudges("workspace-a").collect {}
                } catch (dropped: SyncTransportException.Network) {
                    // The page subscriptions keep the socket wanted; the hub reconnects by itself.
                }
            }
            repeat(SocketLimits.MAX_OPEN_PAGES) { index -> assertEquals(PageSubscriptionResult.Requested, hub.openPage("workspace-a", "page-$index")) }
            assertEquals(PageSubscriptionResult.TooManyOpenPages, hub.openPage("workspace-a", "page-9"))
            assertEquals(PageSubscriptionResult.AlreadyOpen, hub.openPage("workspace-a", "page-0"))
            hub.closePage("workspace-a", "page-0")
            assertEquals(PageSubscriptionResult.Requested, hub.openPage("workspace-a", "page-9"))
            // The server drops the socket: the hub reconnects and re-sends the subscription and every open page.
            socket(0).fromServer.close()
            val second = socket(1)
            second.awaitSent { it.startsWith("{\"subscribe\"") }
            val reopened = second.sent.first { list -> list.count { it.startsWith("{\"open\"") } == SocketLimits.MAX_OPEN_PAGES }
            assertTrue(reopened.any { "page-9" in it })
            assertFalse(reopened.any { "\"page-0\"" in it })
            nudges.cancel()
        }
    }

    @Test
    fun aDroppedSocketFailsTheWorkspaceFlowSoSyncMarksItselfDisconnected(): Unit = runBlocking {
        withTimeout(10.seconds) {
            val failed = CompletableDeferred<Throwable>()
            val connected = CompletableDeferred<Unit>()
            scope.launch {
                try {
                    hub.workspaceNudges("workspace-a").collect { connected.complete(Unit) }
                } catch (failure: SyncTransportException) {
                    failed.complete(failure)
                }
            }
            connected.await()
            socket(0).fromServer.close()
            assertTrue(failed.await() is SyncTransportException.Network)
        }
    }

    @Test
    fun aRevokedSessionClosesTheSocketAndItStaysClosedUntilResumed(): Unit = runBlocking {
        withTimeout(10.seconds) {
            val events = Channel<SyncSocketEvent>(Channel.UNLIMITED)
            scope.launch { hub.events.collect { events.send(it) } }
            val listener = scope.launch {
                while (true) {
                    try {
                        hub.workspaceNudges("workspace-a").collect {}
                    } catch (failure: SyncTransportException) {
                        kotlinx.coroutines.delay(20)
                    }
                }
            }
            socket(0).fromServer.send("""{"session":"revoked"}""")
            assertEquals(SyncSocketEvent.SessionRevoked, events.receive())
            assertTrue(hub.revoked.value)
            kotlinx.coroutines.delay(300)
            assertEquals(1, connector.sockets.value.size)
            hub.resume()
            socket(1)
            assertFalse(hub.revoked.value)
            listener.cancel()
        }
    }
}
