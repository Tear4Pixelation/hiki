package io.hiki.app.accounts

import io.hiki.app.data.HikiSession
import io.hiki.app.data.InMemoryKeyValueStorage
import io.hiki.app.sidebar.SidebarNode
import io.hiki.app.sync.SyncTarget
import io.hiki.core.accounts.SessionEndReasons
import io.hiki.server.EmbeddedHikiServer
import io.hiki.storage.SyncCredentials
import io.hiki.storage.SyncPhase
import io.hiki.storage.SyncSocketConnector
import io.hiki.storage.openDesktopStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import io.hiki.storage.SyncSocketConnection
import io.hiki.core.accounts.WorkspaceSummary
import java.util.Collections
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * The real [HikiAccountBackend] end to end against [FakeHostedServer] (which forwards sync to an in-process local-mode
 * server): add server, browser sign-in with PKCE over the loopback, a per-workspace database that syncs, rotation,
 * revocation with its reason, offline editing while signed out, signing in again, another account refused, a workspace
 * lost and its database deleted.
 */
class HostedAccountsTest {
    private val directory: File = Files.createTempDirectory("hiki-hosted-accounts-test").toFile()
    private val embedded = runBlocking { EmbeddedHikiServer.start(File(directory, "server").apply { mkdirs() }.absolutePath, port = 0) }
    private val hosted = FakeHostedServer(embedded)
    private val clientDirectory = File(directory, "client").apply { mkdirs() }

    @AfterTest
    fun tearDown() {
        hosted.close()
        embedded.stop(0, 500)
        directory.deleteRecursively()
    }

    /** "The browser" approves at once (the user signs in as [FakeHostedServer.nextUser]). */
    private inner class ApprovingPlatform : BrowserSignInPlatform {
        override val deviceName = "Hiki on test"

        override fun randomBytes(count: Int): ByteArray = ByteArray(count).also(SecureRandom()::nextBytes)

        override suspend fun openRedirect(serverOrigin: String): SignInRedirect = LoopbackRedirectReceiver.start()

        override fun openBrowser(url: String): Boolean {
            val callback = hosted.approve(url)
            thread(isDaemon = true) { (URI(callback).toURL().openConnection() as HttpURLConnection).inputStream.use { it.readBytes() } }
            return true
        }
    }

    /** The fake server has no WebSocket: sync works over HTTP alone. */
    private val neverConnects = SyncSocketConnector { awaitCancellation() }

    private fun CoroutineScope.backend(
        settings: InMemoryKeyValueStorage = InMemoryKeyValueStorage(),
        connector: SyncSocketConnector = neverConnects,
        openAccountRefreshGap: Duration = HikiAccountBackend.OPEN_ACCOUNT_REFRESH_GAP,
    ) = HikiAccountBackend(
        settings = settings,
        tokenStore = FileTokenStore(clientDirectory),
        databaseFiles = DirectoryDatabaseFiles(clientDirectory),
        signInPlatform = ApprovingPlatform(),
        scope = this,
        connectorFactory = { _, _ -> connector },
        openAccountRefreshGap = openAccountRefreshGap,
    )

    /** A socket the test opens and drops: each connect stays open until [drop] closes it (nothing ever arrives). */
    private class DroppableSocket : SyncSocketConnector {
        private val open = Collections.synchronizedList(ArrayList<Channel<String>>())

        @Volatile
        var connects = 0
            private set

        override suspend fun connect(session: suspend (SyncSocketConnection) -> Unit) {
            val frames = Channel<String>()
            open += frames
            connects++
            session(object : SyncSocketConnection {
                override val incoming: ReceiveChannel<String> = frames
                override suspend fun send(text: String) = Unit
            })
        }

        /** Closes the open socket (the network went away); the hub reconnects. */
        fun drop() {
            synchronized(open) { open.forEach { it.close() }; open.clear() }
        }
    }

    /** Two organization workspaces the server lists from now on (the user was added to them after signing in here). */
    private fun addSharedWorkspaces() {
        hosted.extraWorkspaces += WorkspaceSummary("w-team", "Team", "member", "editor", ownerKind = "org", organizationId = "acme", organizationName = "Acme")
        hosted.extraWorkspaces += WorkspaceSummary("w-design", "Design", "member", "viewer", ownerKind = "org", organizationId = "acme", organizationName = "Acme")
    }

    private fun knownWorkspaceIds(backend: HikiAccountBackend, accountKey: String): Set<String> =
        backend.registry.locate(accountKey)?.slot?.workspaces.orEmpty().mapTo(HashSet()) { it.id }

    /** What the workspace's sync does: listens for its nudges (keeping the socket up), again after each drop. */
    private fun CoroutineScope.listenForNudges(hub: io.hiki.storage.SyncSocketHub, workspaceId: String) = launch {
        while (true) {
            try {
                hub.workspaceNudges(workspaceId).collect {}
            } catch (dropped: io.hiki.storage.SyncTransportException) {
                delay(20)
            }
        }
    }

    private fun workspaceListRequests(): Int = hosted.requests.count { it == "GET /api/v1/workspaces" }

    private suspend fun CoroutineScope.open(opening: WorkspaceOpening): HikiSession = HikiSession.open(
        store = openDesktopStore(clientDirectory, opening.databaseName),
        localStorage = InMemoryKeyValueStorage(),
        uiScope = this,
        syncTarget = opening.syncTarget,
    )

    /** A device syncing with the in-process server directly (what the server holds). */
    private suspend fun CoroutineScope.observer(): HikiSession = HikiSession.open(
        store = openDesktopStore(File(directory, "observer").apply { mkdirs() }),
        localStorage = InMemoryKeyValueStorage(),
        uiScope = this,
        syncTarget = SyncTarget(embedded.baseUrl, SyncCredentials.Bearer(embedded.token)),
    )

    private suspend fun eventually(description: String, timeout: Duration = 1.minutes, condition: suspend () -> Boolean) {
        try {
            withTimeout(timeout) { while (!condition()) delay(25) }
        } catch (failure: Exception) {
            throw AssertionError("Timed out waiting for: $description", failure)
        }
    }

    private fun titles(session: HikiSession): Set<String> {
        fun collect(nodes: List<SidebarNode>): List<String> = nodes.flatMap { listOf(it.title) + collect(it.children) }
        return collect(session.pageTree.tree.value).toSet()
    }

    private suspend fun createPage(session: HikiSession, title: String) {
        val pageId = assertNotNull(session.pageTree.createPage(null))
        session.pageTree.rename(pageId, title)
    }

    private suspend fun awaitSynced(session: HikiSession) = eventually("synced") {
        val status = session.sync.status.value
        status.lastSyncedAt != null && status.phase == SyncPhase.Idle && session.store.pendingOperationCount() == 0
    }

    private fun runTest(body: suspend CoroutineScope.(sessions: MutableList<HikiSession>) -> Unit): Unit = runBlocking {
        withTimeout(5.minutes) {
            val sessions = ArrayList<HikiSession>()
            try {
                body(sessions)
            } finally {
                sessions.forEach { it.close() }
                coroutineContext[kotlinx.coroutines.Job]?.children?.forEach { it.cancel() }
            }
        }
    }

    @Test
    fun signInSyncSignedOutOfflineEditsThenSignInAgainSyncsTheSameDatabase() = runTest { sessions ->
        hosted.issueDueForRotation = true
        val backend = backend()
        val check = assertIs<ServerCheck.Found>(backend.checkServer(hosted.baseUrl))
        assertEquals("Hiki at home", check.name)
        assertTrue(check.insecureHttp)
        val signedIn = assertIs<SignInOutcome.SignedIn>(backend.signIn(check))
        val serverKey = signedIn.server.serverKey
        assertEquals("jan", signedIn.server.account?.username)
        assertEquals(listOf(hosted.workspaceId), signedIn.workspaces.map { it.id })

        // The token is in a 0600 file, never in the registry.
        val tokenFile = File(clientDirectory, "accounts/$serverKey.json")
        assertTrue(tokenFile.isFile)
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(tokenFile.toPath())))
        assertFalse(backend.registry.state.value.toString().contains("token-"))

        val opening = assertNotNull(backend.openWorkspace(serverKey, hosted.workspaceId))
        assertEquals(ClientDatabaseNames.of(serverKey, hosted.workspaceId), opening.databaseName)
        assertEquals(hosted.workspaceId, opening.syncTarget?.workspaceId)
        val session = open(opening).also(sessions::add)
        awaitSynced(session)
        // Rotated at the first request: the stored token is the new one, and the issued one was never presented again.
        val issued = hosted.presentedTokens.first()
        val stored = tokenFile.readText()
        assertFalse(issued in stored)
        val rotationIndex = hosted.requests.indexOf("POST /api/v1/session/rotate")
        assertTrue(rotationIndex >= 0)
        createPage(session, "Before")
        awaitSynced(session)
        val observer = observer().also(sessions::add)
        eventually("the server has Before") { "Before" in titles(observer) }
        assertEquals(1, hosted.presentedTokens.count { it == issued })

        // Signed out from another device: sync stops with the reason; editing goes on.
        hosted.revokeSessionsOf("jan", SessionEndReasons.REVOKED_BY_USER, "Firefox on Linux")
        session.sync.syncNow()
        val signedOut = backend.signedOut.first { it != null }!!
        assertEquals(SignedOutReason.RevokedByUser, signedOut.reason)
        assertEquals("Firefox on Linux", signedOut.endedByDevice)
        assertEquals("jan", signedOut.username)
        assertFalse(tokenFile.exists())
        assertIs<AccountCallResult.SignedOut>(backend.devices(serverKey))
        createPage(session, "Offline")
        eventually("the offline edit waits in the outbox") { session.store.pendingOperationCount() > 0 }
        delay(300)
        assertTrue(session.store.pendingOperationCount() > 0)
        assertFalse("Offline" in titles(observer))

        // Signing in again as the same account resumes the same database.
        assertIs<SignInOutcome.SignedIn>(backend.signInAgain(serverKey))
        assertNull(backend.signedOut.value)
        awaitSynced(session)
        eventually("the server has Offline") { "Offline" in titles(observer) }

        val devices = assertIs<AccountCallResult.Done<List<DeviceSummary>>>(backend.devices(serverKey)).value
        assertTrue(devices.first().isThisDevice)
    }

    @Test
    fun anotherAccountIsRefusedAndItsSessionEndedAtOnce() = runTest { _ ->
        val backend = backend()
        val check = assertIs<ServerCheck.Found>(backend.checkServer(hosted.baseUrl))
        val serverKey = assertIs<SignInOutcome.SignedIn>(backend.signIn(check)).server.serverKey
        assertIs<SignOutOutcome.SignedOut>(backend.signOut(serverKey, removeLocalData = false))
        assertEquals(SignedOutReason.SignedOutHere, backend.servers.value.single().signedOut?.reason)
        hosted.nextUser = hosted.user("u-eve", "eve")
        val outcome = backend.signInAgain(serverKey)
        assertEquals(SignInOutcome.DifferentAccount("jan"), outcome)
        assertEquals(2, hosted.loggedOut.size)
        assertEquals("jan", backend.servers.value.single().account?.username)
        assertFalse(File(clientDirectory, "accounts/$serverKey.json").exists())
    }

    @Test
    fun aLostWorkspaceIsPurgedAtOnceAndReportedWithItsChanges() = runTest { sessions ->
        val backend = backend()
        val serverKey = assertIs<SignInOutcome.SignedIn>(backend.signIn(assertIs(backend.checkServer(hosted.baseUrl)))).server.serverKey
        val opening = assertNotNull(backend.openWorkspace(serverKey, hosted.workspaceId))
        var session: HikiSession? = open(opening).also(sessions::add)
        awaitSynced(session!!)
        backend.workspaceHost = WorkspaceHost { name ->
            if (name == opening.databaseName) {
                session?.close()
                sessions.remove(session)
                session = null
            }
        }
        val lostEvent = async(start = CoroutineStart.UNDISPATCHED) { backend.workspaceLost.first() }
        hosted.lostWorkspaces += hosted.workspaceId
        createPage(session!!, "Typed before the loss")
        val lost = withTimeout(1.minutes) { lostEvent.await() }
        assertEquals(hosted.workspaceId, lost.workspaceId)
        assertEquals(opening.databaseName, lost.databaseName)
        assertTrue(lost.unsyncedChanges > 0)
        assertTrue("Typed before the loss" in lost.exportChanges())
        // The security rule: the copy is gone the moment the loss is noticed (no dialog first), the session closed.
        assertNull(session)
        assertFalse(File(clientDirectory, opening.databaseName).exists())
        assertTrue(backend.registry.locate(serverKey)!!.slot.workspaces.none { it.id == hosted.workspaceId })
        assertNull(backend.currentWorkspace.value)
        // The pane's notice keeps only the unsynced changes, copied out before the deletion.
        val notice = assertNotNull(backend.lostWorkspaceNotice.value)
        assertEquals(hosted.workspaceId, notice.workspaceId)
        assertEquals(lost.unsyncedChanges, notice.unsavedChanges)
        assertTrue("Typed before the loss" in notice.changesMarkdown)
        assertNull(notice.nextWorkspaceName)
        backend.dismissLostWorkspace()
        assertNull(backend.lostWorkspaceNotice.value)
    }

    @Test
    fun aWorkspaceLostInTheBackgroundIsPurgedAndReportedWithoutThePane() = runTest { sessions ->
        val backend = backend()
        val serverKey = assertIs<SignInOutcome.SignedIn>(backend.signIn(assertIs(backend.checkServer(hosted.baseUrl)))).server.serverKey
        val opening = assertNotNull(backend.openWorkspace(serverKey, hosted.workspaceId))
        sessions += open(opening)
        // A second workspace this device holds but hasn't open, with an unsynced change in its outbox.
        val goneName = ClientDatabaseNames.of(serverKey, "w-gone")
        val gone = HikiSession.open(store = openDesktopStore(clientDirectory, goneName), localStorage = InMemoryKeyValueStorage(), uiScope = this, syncTarget = null)
        createPage(gone, "Typed in the background")
        gone.close()
        backend.registry.updateSlot(serverKey) { slot ->
            slot.copy(workspaces = slot.workspaces + RegisteredWorkspace("w-gone", "Research", relation = "member", databaseName = goneName))
        }
        // The server no longer lists it and answers 404: purged at once, the open workspace stays, no pane.
        assertIs<AccountCallResult.Done<*>>(backend.workspaces(serverKey, refresh = true))
        val notice = assertNotNull(backend.lostWorkspaceNotice.value)
        assertEquals("Research", notice.workspaceName)
        assertFalse(notice.wasOpen)
        assertTrue(notice.unsavedChanges > 0)
        assertTrue("Typed in the background" in notice.changesMarkdown)
        assertFalse(File(clientDirectory, goneName).exists())
        assertEquals(opening.databaseName, backend.currentWorkspace.value?.databaseName)
        assertTrue(backend.registry.locate(serverKey)!!.slot.workspaces.none { it.id == "w-gone" })
    }

    /**
     * The production bug of 2026-12-02: a slot that knew only Personal (signed in before the user was added to two
     * organization workspaces) never learned them. A start asks the open account's list again, in the background.
     */
    @Test
    fun aSlotThatKnowsOnlyPersonalLearnsTheSharedWorkspacesAtStart() = runTest { _ ->
        val settings = InMemoryKeyValueStorage()
        val backend = backend(settings)
        val accountKey = assertIs<SignInOutcome.SignedIn>(backend.signIn(assertIs(backend.checkServer(hosted.baseUrl)))).server.accountKey
        val personal = assertNotNull(backend.openWorkspace(accountKey, hosted.workspaceId))
        assertEquals(setOf(hosted.workspaceId), knownWorkspaceIds(backend, accountKey))
        // Opening asks for the workspace's metadata in the background: let it land before the "restart".
        eventually("the opened workspace's metadata was fetched") { "GET /api/v1/w/${hosted.workspaceId}" in hosted.requests }

        addSharedWorkspaces()
        val restarted = backend(settings)
        val requestsBefore = workspaceListRequests()
        val opening = assertNotNull(restarted.startWorkspace())
        assertEquals(personal.databaseName, opening.databaseName, "the last opened workspace opens, without waiting for the list")
        eventually("the shared workspaces are learned") { knownWorkspaceIds(restarted, accountKey) == setOf(hosted.workspaceId, "w-team", "w-design") }
        assertEquals(1, workspaceListRequests() - requestsBefore, "one light request")
        assertEquals(personal.databaseName, restarted.currentWorkspace.value?.databaseName)
        assertNull(restarted.lostWorkspaceNotice.value)
        val section = assertNotNull(restarted.switcher.value.firstOrNull { it.server.accountKey == accountKey })
        assertEquals(setOf(hosted.workspaceId, "w-team", "w-design"), section.listedWorkspaces.mapTo(HashSet()) { it.id })
    }

    /** Workspaces added while the socket was down show up when it reconnects (no other refresh in between). */
    @Test
    fun aSocketReconnectLearnsWorkspacesAddedMeanwhile() = runTest { _ ->
        val socket = DroppableSocket()
        val backend = backend(connector = socket, openAccountRefreshGap = Duration.ZERO)
        val accountKey = assertIs<SignInOutcome.SignedIn>(backend.signIn(assertIs(backend.checkServer(hosted.baseUrl)))).server.accountKey
        val opening = assertNotNull(backend.openWorkspace(accountKey, hosted.workspaceId))
        val hub = assertNotNull(opening.syncTarget?.socketHub)
        val requestsBefore = workspaceListRequests()
        // The workspace's sync keeps the socket up.
        listenForNudges(hub, hosted.workspaceId)
        eventually("the socket connected") { socket.connects == 1 && hub.connected.value }
        eventually("the connect asked for the list") { workspaceListRequests() > requestsBefore }
        delay(300) // its answer stored
        assertEquals(setOf(hosted.workspaceId), knownWorkspaceIds(backend, accountKey))

        addSharedWorkspaces()
        socket.drop()
        eventually("the socket dropped") { !hub.connected.value }
        assertEquals(setOf(hosted.workspaceId), knownWorkspaceIds(backend, accountKey), "nothing asks while it is down")
        hub.reconnectNow()
        eventually("the reconnect learned the shared workspaces") { knownWorkspaceIds(backend, accountKey) == setOf(hosted.workspaceId, "w-team", "w-design") }
        assertEquals(opening.databaseName, backend.currentWorkspace.value?.databaseName, "nothing re-opened")
    }

    /** A reconnect storm (the web's flaky networks) asks once per gap, not once per connect. */
    @Test
    fun reconnectsWithinTheGapAskForTheListOnce() = runTest { _ ->
        val socket = DroppableSocket()
        val backend = backend(connector = socket)
        val accountKey = assertIs<SignInOutcome.SignedIn>(backend.signIn(assertIs(backend.checkServer(hosted.baseUrl)))).server.accountKey
        val opening = assertNotNull(backend.openWorkspace(accountKey, hosted.workspaceId))
        val hub = assertNotNull(opening.syncTarget?.socketHub)
        val requestsBefore = workspaceListRequests()
        listenForNudges(hub, hosted.workspaceId)
        repeat(4) { round ->
            eventually("connect ${round + 1}") { socket.connects == round + 1 && hub.connected.value }
            socket.drop()
            eventually("drop ${round + 1}") { !hub.connected.value }
            hub.reconnectNow()
        }
        eventually("the last reconnect") { socket.connects == 5 && hub.connected.value }
        // The sign-in's own list answered just now: no connect asks again within the gap.
        assertEquals(0, workspaceListRequests() - requestsBefore)
        // The switcher opening within the gap doesn't either.
        assertNull(backend.refreshOpenAccountWorkspaces())
        assertEquals(0, workspaceListRequests() - requestsBefore)
    }

    @Test
    fun healthAnswersBecomeTheAddServerErrors() = runTest { _ ->
        val backend = backend()
        val ops = io.hiki.core.operations.CoreProtocol.OPS_VERSION
        fun judge(health: io.hiki.storage.accounts.ServerHealth) = backend.judgeHealth(health, "https://h", "h", secure = true)
        val hostedHealth = io.hiki.storage.accounts.ServerHealth("ok", mode = "hosted", version = "0.8.0", opsVersion = ops, minOpsVersion = ops)
        assertIs<ServerCheck.Found>(judge(hostedHealth))
        assertEquals(ServerCheck.LocalMode, judge(hostedHealth.copy(mode = "local")))
        assertEquals(ServerCheck.SetupRequired, judge(hostedHealth.copy(setupRequired = true)))
        assertEquals(ServerCheck.ServerTooOld("0.7.4"), judge(hostedHealth.copy(opsVersion = ops - 1, version = "0.7.4")))
        assertEquals(ServerCheck.AppTooOld("0.9.1"), judge(hostedHealth.copy(minOpsVersion = ops + 1, version = "0.9.1")))
        assertEquals(ServerCheck.NotHiki, judge(hostedHealth.copy(status = "maintenance")))
        assertEquals(ServerCheck.InsecurePublicAddress("hiki.example.com"), backend.checkServer("http://hiki.example.com"))
        assertEquals(ServerCheck.Unreachable("127.0.0.1"), backend.checkServer("http://127.0.0.1:1"))
        assertEquals(ServerCheck.LocalMode, backend.checkServer(embedded.baseUrl))
        // Already signed in there: "You're already connected".
        val check = assertIs<ServerCheck.Found>(backend.checkServer(hosted.baseUrl))
        backend.signIn(check)
        assertIs<ServerCheck.AlreadyConnected>(backend.checkServer(hosted.baseUrl))
    }
}
