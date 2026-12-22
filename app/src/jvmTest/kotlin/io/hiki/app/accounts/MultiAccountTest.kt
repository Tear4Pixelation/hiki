package io.hiki.app.accounts

import io.hiki.app.data.HikiSession
import io.hiki.app.data.InMemoryKeyValueStorage
import io.hiki.app.sidebar.SidebarNode
import io.hiki.core.accounts.SessionEndReasons
import io.hiki.server.EmbeddedHikiServer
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
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * Several accounts per server and several servers (the user's decision of 2026-11-17), with the real
 * [HikiAccountBackend] against [FakeHostedServer]s: adding a second account on the same server, switching between
 * accounts, each with its own token file and databases; signing one out (or removing it) leaves the others; token
 * reuse ends exactly the account whose token was reused; the background refresh notices another account's ended
 * session; a restart restores every account.
 */
class MultiAccountTest {
    private val directory: File = Files.createTempDirectory("hiki-multi-account-test").toFile()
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

    private val neverConnects = SyncSocketConnector { awaitCancellation() }

    private fun CoroutineScope.backend(settings: InMemoryKeyValueStorage) = HikiAccountBackend(
        settings = settings,
        tokenStore = FileTokenStore(clientDirectory),
        databaseFiles = DirectoryDatabaseFiles(clientDirectory),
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
                sessions.forEach { it.close() }
                coroutineContext[kotlinx.coroutines.Job]?.children?.forEach { it.cancel() }
            }
        }
    }

    /** Signs in as jan (the server's first account), then adds maria on the same server; returns both account keys. */
    private suspend fun signInTwoAccounts(backend: HikiAccountBackend): Pair<String, String> {
        val check = assertIs<ServerCheck.Found>(backend.checkServer(hosted.baseUrl))
        val jan = assertIs<SignInOutcome.SignedIn>(backend.signIn(check)).server
        assertEquals(jan.serverKey, jan.accountKey, "the first account has the server's key (M8.4b's names stay valid)")
        hosted.nextUser = hosted.user("u-maria", "maria")
        val maria = assertIs<SignInOutcome.SignedIn>(backend.addAccount(jan.serverKey)).server
        assertEquals(jan.serverKey, maria.serverKey)
        assertNotEquals(jan.accountKey, maria.accountKey)
        assertEquals("maria", maria.account?.username)
        return jan.accountKey to maria.accountKey
    }

    @Test
    fun aSecondAccountOnTheSameServerHasItsOwnTokenAndDatabasesAndSwitchingSyncsIt() = runTest { sessions ->
        val settings = InMemoryKeyValueStorage()
        val backend = backend(settings)
        val (jan, maria) = signInTwoAccounts(backend)

        // Two rows for one server, grouped as one server with two accounts, "Add account" offered.
        assertEquals(listOf("jan", "maria"), backend.servers.value.map { it.account?.username })
        val grouped = backend.accountSwitcher.value
        assertEquals(1, grouped.servers.size)
        assertEquals(listOf(jan, maria), grouped.servers.single().accounts.map { it.accountKey })
        assertTrue(grouped.servers.single().canAddAccount)
        assertTrue(grouped.canAddServer)

        // Each account's token in its own 0600 file, never the same token.
        val janTokenFile = File(clientDirectory, "accounts/$jan.json")
        val mariaTokenFile = File(clientDirectory, "accounts/$maria.json")
        assertTrue(janTokenFile.isFile && mariaTokenFile.isFile)
        assertNotEquals(janTokenFile.readText(), mariaTokenFile.readText())

        // The same workspace for both users, in two databases.
        val janOpening = assertNotNull(backend.openWorkspace(jan, hosted.workspaceId))
        assertEquals(ClientDatabaseNames.of(jan, hosted.workspaceId), janOpening.databaseName)
        assertEquals(jan, janOpening.accountKey)
        val janSession = open(janOpening).also(sessions::add)
        awaitSynced(janSession)
        val janPage = assertNotNull(janSession.pageTree.createPage(null))
        janSession.pageTree.rename(janPage, "Written by Jan")
        awaitSynced(janSession)
        assertEquals("jan", backend.currentIdentity.value?.user?.username)
        assertEquals(jan, backend.accountSwitcher.value.activeAccount?.accountKey)
        janSession.close()
        sessions.remove(janSession)

        // Switch to Maria: her own database file, synced with her own token.
        val mariaDatabase = ClientDatabaseNames.of(janOpening.serverKey, maria, hosted.workspaceId)
        assertFalse(File(clientDirectory, mariaDatabase).exists(), "nothing of Maria's yet")
        val presentedBefore = hosted.presentedTokens.size
        val mariaOpening = assertNotNull(backend.openWorkspace(maria, hosted.workspaceId))
        assertEquals(mariaDatabase, mariaOpening.databaseName)
        assertEquals(maria, mariaOpening.accountKey)
        val mariaSession = open(mariaOpening).also(sessions::add)
        awaitSynced(mariaSession)
        eventually("Maria's database gets the shared page from the server") { "Written by Jan" in titles(mariaSession) }
        val presentedSince = hosted.presentedTokens.drop(presentedBefore).mapNotNull(hosted::usernameOf).toSet()
        assertEquals(setOf("maria"), presentedSince, "only Maria's token syncs Maria's database")
        assertEquals("maria", backend.currentIdentity.value?.user?.username)
        assertEquals(maria, backend.accountSwitcher.value.activeAccount?.accountKey)
        assertTrue(File(clientDirectory, janOpening.databaseName).exists() && File(clientDirectory, mariaDatabase).exists())

        // A restart restores both accounts with their own tokens.
        val restarted = backend(settings)
        assertEquals(listOf(jan, maria), restarted.servers.value.map { it.accountKey })
        assertEquals("maria", assertIs<AccountCallResult.Done<AccountDetails>>(restarted.account(maria)).value.account.username)
        assertEquals("jan", assertIs<AccountCallResult.Done<AccountDetails>>(restarted.account(jan)).value.account.username)
        assertEquals(maria, restarted.startWorkspace()?.accountKey, "the last opened account opens again")
    }

    @Test
    fun signingOutOrRemovingOneAccountLeavesTheOthers() = runTest { _ ->
        val backend = backend(InMemoryKeyValueStorage())
        val (jan, maria) = signInTwoAccounts(backend)
        val mariaOpening = assertNotNull(backend.openWorkspace(maria, hosted.workspaceId))
        File(clientDirectory, mariaOpening.databaseName).writeText("stand-in database")

        assertIs<SignOutOutcome.SignedOut>(backend.signOut(jan, removeLocalData = false))
        val rows = backend.servers.value.associateBy { it.accountKey }
        assertEquals(SignedOutReason.SignedOutHere, rows.getValue(jan).signedOut?.reason)
        assertNull(rows.getValue(maria).signedOut)
        assertFalse(File(clientDirectory, "accounts/$jan.json").exists())
        assertTrue(File(clientDirectory, "accounts/$maria.json").exists())
        assertIs<AccountCallResult.SignedOut>(backend.devices(jan))
        assertIs<AccountCallResult.Done<List<DeviceSummary>>>(backend.devices(maria))
        assertEquals(1, hosted.loggedOut.size, "only Jan's session was ended on the server")

        // Signing in again as Jan resumes Jan's account, not a third one.
        hosted.nextUser = hosted.user("u-jan", "jan")
        assertIs<SignInOutcome.SignedIn>(backend.signInAgain(jan))
        assertEquals(listOf(jan, maria), backend.servers.value.map { it.accountKey })
        assertNull(backend.servers.value.first { it.accountKey == jan }.signedOut)

        // Removing Maria deletes her databases and token and forgets her; Jan stays.
        backend.removeAccount(maria)
        assertEquals(listOf(jan), backend.servers.value.map { it.accountKey })
        assertFalse(File(clientDirectory, mariaOpening.databaseName).exists())
        assertFalse(File(clientDirectory, "accounts/$maria.json").exists())
        assertIs<AccountCallResult.Done<AccountDetails>>(backend.account(jan))
    }

    /**
     * Security review S1 follow-up: "Sign out and remove" retires the account key, so whoever signs in next on this
     * device gets other database names (never the removed account's leftover copies, which the server would also
     * refuse to sync: devices belong to one user).
     */
    @Test
    fun removingLocalDataNeverHandsTheAccountKeyOutAgain() = runTest { _ ->
        val backend = backend(InMemoryKeyValueStorage())
        val (jan, _) = signInTwoAccounts(backend)
        val janOpening = assertNotNull(backend.openWorkspace(jan, hosted.workspaceId))
        File(clientDirectory, janOpening.databaseName).writeText("stand-in database")

        assertIs<SignOutOutcome.SignedOut>(backend.signOut(jan, removeLocalData = true))
        val state = backend.registry.state.value
        assertTrue(jan in state.retiredAccountKeys)
        assertTrue(janOpening.databaseName in state.removedDatabaseNames)
        assertTrue(state.servers.flatMap { it.slots }.none { it.accountKey == jan }, "the slot came back under a fresh key")
        assertFalse(File(clientDirectory, janOpening.databaseName).exists())

        // Someone else signs in on this device: a key and database names of their own.
        hosted.nextUser = hosted.user("u-olga", "olga")
        val olga = assertIs<SignInOutcome.SignedIn>(backend.addAccount(janOpening.serverKey)).server.accountKey
        assertNotEquals(jan, olga)
        val olgaOpening = assertNotNull(backend.openWorkspace(olga, hosted.workspaceId))
        assertNotEquals(janOpening.databaseName, olgaOpening.databaseName)
    }

    /** Security review S1 follow-up: a database whose first sync recorded another user is never opened; a fresh one is. */
    @Test
    fun aDatabaseOfAnotherUserIsLeftAloneAndAFreshOneOpens() = runTest { sessions ->
        val backend = backend(InMemoryKeyValueStorage())
        val (jan, maria) = signInTwoAccounts(backend)
        val janOpening = assertNotNull(backend.openWorkspace(jan, hosted.workspaceId))
        val janSession = open(janOpening).also(sessions::add)
        awaitSynced(janSession)
        eventually("Jan's database records its owner") { janSession.store.let { it as io.hiki.storage.SqliteHikiStore }.syncStorage.ownerUserId() == "u-jan" }
        janSession.close()
        sessions.remove(janSession)

        // Maria's registry entry names Jan's file (a reused name, as a removed account's leftover copy could).
        backend.registry.updateSlot(maria) { slot -> slot.copy(workspaces = backend.registry.locate(jan)!!.slot.workspaces) }
        val mariaOpening = assertNotNull(backend.openWorkspace(maria, hosted.workspaceId))
        assertNotEquals(janOpening.databaseName, mariaOpening.databaseName)
        assertTrue(File(clientDirectory, janOpening.databaseName).exists(), "the other user's file is kept, not deleted")
        assertEquals(mariaOpening.databaseName, backend.registry.locate(maria)!!.slot.workspaces.single { it.id == hosted.workspaceId }.databaseName)
    }

    @Test
    fun tokenReuseEndsOnlyTheAccountWhoseTokenWasReused() = runTest { _ ->
        hosted.issueDueForRotation = true
        val backend = backend(InMemoryKeyValueStorage())
        // Both rotated at their first request after signing in (each its own token source): the first token presented was
        // Jan's issued one, presented once to rotate it, and never kept.
        val (jan, maria) = signInTwoAccounts(backend)
        assertIs<AccountCallResult.Done<AccountDetails>>(backend.account(jan))
        assertIs<AccountCallResult.Done<AccountDetails>>(backend.account(maria))
        val rotatedAway = hosted.presentedTokens.first()
        assertEquals("jan", hosted.usernameOf(rotatedAway))
        assertFalse(rotatedAway in File(clientDirectory, "accounts/$jan.json").readText())
        assertEquals(2, hosted.requests.count { it == "POST /api/v1/session/rotate" }, "one rotation per account")

        // Someone presents Jan's rotated-away token: the server ends Jan's session as possible theft.
        val connection = URI(hosted.baseUrl + "/api/v1/me").toURL().openConnection() as HttpURLConnection
        connection.setRequestProperty("Authorization", "Bearer $rotatedAway")
        assertEquals(401, connection.responseCode)
        connection.disconnect()

        val janAnswer = assertIs<AccountCallResult.SignedOut>(backend.account(jan))
        assertEquals(SignedOutReason.PossibleTheft, janAnswer.state.reason)
        assertEquals(jan, janAnswer.state.accountKey)
        assertIs<AccountCallResult.Done<AccountDetails>>(backend.account(maria))
        val rows = backend.servers.value.associateBy { it.accountKey }
        assertEquals(SignedOutReason.PossibleTheft, rows.getValue(jan).signedOut?.reason)
        assertNull(rows.getValue(maria).signedOut)
        assertTrue(File(clientDirectory, "accounts/$maria.json").exists())
    }

    @Test
    fun theBackgroundRefreshNoticesAnotherAccountsEndedSession() = runTest { _ ->
        val backend = backend(InMemoryKeyValueStorage())
        val (jan, maria) = signInTwoAccounts(backend)
        assertNotNull(backend.openWorkspace(jan, hosted.workspaceId))
        // Opening asks for the workspace's metadata in the background: let it land first.
        eventually("the opened workspace's metadata was fetched") { "GET /api/v1/w/${hosted.workspaceId}" in hosted.requests }
        hosted.revokeSessionsOf("maria", SessionEndReasons.REVOKED_BY_ADMIN)
        val requestsBefore = hosted.requests.size
        backend.refreshBackgroundAccounts()
        val rows = backend.servers.value.associateBy { it.accountKey }
        assertEquals(SignedOutReason.RevokedByAdmin, rows.getValue(maria).signedOut?.reason)
        assertNull(rows.getValue(jan).signedOut, "the open account isn't touched")
        assertNull(backend.signedOut.value, "the open account's banner stays away")
        assertEquals(listOf("GET /api/v1/workspaces"), hosted.requests.drop(requestsBefore), "one light request for the account in the background")
    }
}
