package io.hiki.app.accounts

import io.hiki.app.data.HikiSession
import io.hiki.app.data.InMemoryKeyValueStorage
import io.hiki.app.sidebar.SidebarNode
import io.hiki.server.EmbeddedHikiServer
import io.hiki.storage.SqliteHikiStore
import io.hiki.storage.SyncPhase
import io.hiki.storage.SyncSocketConnector
import io.hiki.storage.openDesktopStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.security.SecureRandom
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeSource

/**
 * Roadmap bug "Long Workspace Switch Time when Offline" (2026-12-01): switching workspaces shows the target workspace from
 * its local database at once; nothing on the way waits for the server (it may be unreachable, or stall without an
 * answer). The web's exclusive SAH pool can't read a closed database while another is open, so there the owner check of
 * security review S1 runs on the opened database ([HikiAccountBackend.relocateForeignDatabase]) instead of on a worker of
 * its own before opening (which waited ~5 s for the pool the open session holds, then gave up).
 */
class OfflineWorkspaceSwitchTest {
    private val directory: File = Files.createTempDirectory("hiki-offline-switch-test").toFile()
    private val embedded = runBlocking { EmbeddedHikiServer.start(File(directory, "server").apply { mkdirs() }.absolutePath, port = 0) }
    private val hosted = FakeHostedServer(embedded)
    private val clientDirectory = File(directory, "client").apply { mkdirs() }

    @AfterTest
    fun tearDown() {
        hosted.close()
        embedded.stop(0, 500)
        directory.deleteRecursively()
    }

    /** "The browser" approves at once as [FakeHostedServer.nextUser]. */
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

    /**
     * The web's databases as the accounts backend sees them: none can be read while another is open (the SAH pool is
     * exclusive), so [ownerCheckedOnOpen]; reading one anyway fails as the web's worker does after its retries.
     */
    private inner class ExclusiveDatabaseFiles : ClientDatabaseFiles by DirectoryDatabaseFiles(clientDirectory) {
        val ownerReads = ArrayList<String>()
        override val ownerCheckedOnOpen: Boolean = true

        override suspend fun storedOwnerUserId(name: String): String? {
            ownerReads += name
            error("the pool is held by the open database")
        }
    }

    private val neverConnects = SyncSocketConnector { awaitCancellation() }

    private fun CoroutineScope.backend(settings: InMemoryKeyValueStorage, files: ClientDatabaseFiles = DirectoryDatabaseFiles(clientDirectory)) = HikiAccountBackend(
        settings = settings,
        tokenStore = FileTokenStore(clientDirectory),
        databaseFiles = files,
        signInPlatform = ApprovingPlatform(),
        scope = this,
        connectorFactory = { _, _ -> neverConnects },
    )

    private suspend fun CoroutineScope.open(opening: WorkspaceOpening): HikiSession = HikiSession.open(
        store = openDesktopStore(clientDirectory, opening.databaseName),
        localStorage = InMemoryKeyValueStorage(),
        uiScope = this,
        syncTarget = opening.syncTarget,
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
                hosted.stalled = false
                sessions.forEach { it.close() }
                coroutineContext[kotlinx.coroutines.Job]?.children?.forEach { it.cancel() }
            }
        }
    }

    private suspend fun signInTwoAccounts(backend: HikiAccountBackend): Pair<String, String> {
        val check = assertIs<ServerCheck.Found>(backend.checkServer(hosted.baseUrl))
        val jan = assertIs<SignInOutcome.SignedIn>(backend.signIn(check)).server
        hosted.nextUser = hosted.user("u-maria", "maria")
        val maria = assertIs<SignInOutcome.SignedIn>(backend.addAccount(jan.serverKey)).server
        return jan.accountKey to maria.accountKey
    }

    /** Opens [accountKey]'s workspace, writes a page titled [title] and syncs it; returns the open session. */
    private suspend fun CoroutineScope.syncedWorkspaceWith(backend: HikiAccountBackend, accountKey: String, title: String): HikiSession {
        val session = open(assertNotNull(backend.openWorkspace(accountKey, hosted.workspaceId)))
        awaitSynced(session)
        session.pageTree.rename(assertNotNull(session.pageTree.createPage(null)), title)
        awaitSynced(session)
        return session
    }

    @Test
    fun switchingWhileTheServerStallsOpensTheLocalDataWithoutWaitingForIt() = runTest { sessions ->
        val backend = backend(InMemoryKeyValueStorage())
        val (jan, maria) = signInTwoAccounts(backend)
        syncedWorkspaceWith(backend, maria, "Maria's notes").close()
        val janSession = syncedWorkspaceWith(backend, jan, "Jan's notes").also(sessions::add)

        // Offline the worst way: every request (sync, `/w/{id}`, `/me`, …) hangs without an answer.
        hosted.stalled = true
        val clock = TimeSource.Monotonic
        val started = clock.markNow()
        val mariaOpening = assertNotNull(backend.openWorkspace(maria, hosted.workspaceId))
        val chosen = started.elapsedNow()
        janSession.close()
        sessions.remove(janSession)
        val closed = started.elapsedNow()
        val mariaSession = open(mariaOpening).also(sessions::add)
        val shown = started.elapsedNow()
        println("Offline switch: backend ${chosen.inWholeMilliseconds} ms, close ${(closed - chosen).inWholeMilliseconds} ms, open ${(shown - closed).inWholeMilliseconds} ms")

        assertTrue("Maria's notes" in titles(mariaSession), "the target workspace shows from its local database")
        assertNotNull(mariaSession.controller.currentPageId.value, "a page is open at once")
        assertTrue(shown < 1_500.milliseconds, "the switch took $shown; nothing may wait for the server")
        assertEquals(maria, backend.currentWorkspace.value?.accountKey)

        // Back online: the switched-to workspace syncs in the background, as before.
        hosted.stalled = false
        mariaSession.sync.syncNow()
        eventually("Maria's workspace syncs once the server answers again") { "Jan's notes" in titles(mariaSession) }
    }

    @Test
    fun withAnExclusivePoolTheOwnerIsCheckedOnTheOpenedDatabaseNotBeforeOpening() = runTest { sessions ->
        val files = ExclusiveDatabaseFiles()
        val backend = backend(InMemoryKeyValueStorage(), files)
        val (jan, maria) = signInTwoAccounts(backend)
        val janSession = syncedWorkspaceWith(backend, jan, "Jan's notes").also(sessions::add)
        eventually("Jan's database records its owner") { (janSession.store as SqliteHikiStore).syncStorage.ownerUserId() == "u-jan" }

        // The switch never tries to read the closed database (on the web: a worker waiting ~5 s for the held pool).
        val mariaOpening = assertNotNull(backend.openWorkspace(maria, hosted.workspaceId))
        assertEquals(emptyList(), files.ownerReads)
        janSession.close()
        sessions.remove(janSession)
        // Maria's database is new (no owner yet): nothing to relocate.
        val mariaStore = openDesktopStore(clientDirectory, mariaOpening.databaseName) as SqliteHikiStore
        assertNull(backend.relocateForeignDatabase(mariaOpening, mariaStore.syncStorage.ownerUserId()))
        mariaStore.close()

        // Maria's registry entry names Jan's file (a reused name, as a removed account's leftover copy could): opened, its
        // owner is Jan, so it is left alone and a fresh database is registered and becomes the current workspace's.
        val janDatabase = backend.registry.locate(jan)!!.slot.workspaces.single { it.id == hosted.workspaceId }.databaseName
        backend.registry.updateSlot(maria) { slot -> slot.copy(workspaces = backend.registry.locate(jan)!!.slot.workspaces) }
        val reused = assertNotNull(backend.openWorkspace(maria, hosted.workspaceId))
        assertEquals(janDatabase, reused.databaseName)
        val foreign = openDesktopStore(clientDirectory, reused.databaseName) as SqliteHikiStore
        val owner = foreign.syncStorage.ownerUserId()
        foreign.close()
        val fresh = assertNotNull(backend.relocateForeignDatabase(reused, owner))
        assertNotEquals(janDatabase, fresh)
        assertEquals(fresh, backend.registry.locate(maria)!!.slot.workspaces.single { it.id == hosted.workspaceId }.databaseName)
        val reopened = assertNotNull(backend.openWorkspace(maria, hosted.workspaceId))
        assertEquals(fresh, reopened.databaseName)
        assertEquals(fresh, backend.currentWorkspace.value?.databaseName)
        assertTrue(File(clientDirectory, janDatabase).exists(), "the other user's file is kept, not deleted")
        assertEquals(emptyList(), files.ownerReads)
    }
}
