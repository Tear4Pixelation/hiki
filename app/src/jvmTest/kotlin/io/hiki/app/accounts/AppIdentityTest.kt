package io.hiki.app.accounts

import io.hiki.app.data.HikiSession
import io.hiki.app.data.InMemoryKeyValueStorage
import io.hiki.core.accounts.SessionEndReasons
import io.hiki.server.EmbeddedHikiServer
import io.hiki.storage.SyncSocketConnector
import io.hiki.storage.openDesktopStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * App identity on the real backend (ui-app-identity.md): the sign-in card's states, workspace icons (fetch, cache,
 * initials, set and remove with refusals), the sidebar footer's identity and status, and the switcher's groups.
 */
class AppIdentityTest {
    private val directory: File = Files.createTempDirectory("hiki-identity-test").toFile()
    private val embedded = runBlocking { EmbeddedHikiServer.start(File(directory, "server").apply { mkdirs() }.absolutePath, port = 0) }
    private val hosted = FakeHostedServer(embedded)
    private val clientDirectory = File(directory, "client").apply { mkdirs() }

    @AfterTest
    fun tearDown() {
        hosted.close()
        embedded.stop(0, 500)
        directory.deleteRecursively()
    }

    /** "The browser": opened URLs are kept; [approveNow] answers the latest like a user who signed in. */
    private inner class ManualBrowserPlatform : BrowserSignInPlatform {
        val openedUrls = CopyOnWriteArrayList<String>()

        override val deviceName = "Hiki on test"

        override fun randomBytes(count: Int): ByteArray = ByteArray(count).also(SecureRandom()::nextBytes)

        override suspend fun openRedirect(serverOrigin: String): SignInRedirect = LoopbackRedirectReceiver.start()

        override fun openBrowser(url: String): Boolean {
            openedUrls += url
            return true
        }

        fun approveNow() {
            val callback = hosted.approve(openedUrls.last())
            thread(isDaemon = true) { (URI(callback).toURL().openConnection() as HttpURLConnection).inputStream.use { it.readBytes() } }
        }
    }

    private val platform = ManualBrowserPlatform()

    private fun CoroutineScope.backend() = HikiAccountBackend(
        settings = InMemoryKeyValueStorage(),
        tokenStore = FileTokenStore(clientDirectory),
        databaseFiles = DirectoryDatabaseFiles(clientDirectory),
        signInPlatform = platform,
        scope = this,
        connectorFactory = { _, _ -> SyncSocketConnector { awaitCancellation() } },
    )

    private fun runTest(body: suspend CoroutineScope.() -> Unit): Unit = runBlocking {
        withTimeout(5.minutes) {
            try {
                body()
            } finally {
                coroutineContext[Job]?.children?.forEach { it.cancel() }
            }
        }
    }

    @Test
    fun theSignInCardGoesFromTheButtonToWaitingToSignedIn() = runTest {
        val backend = backend()
        assertEquals(AppSignInState.NotSignedIn, backend.signInState.value)
        val check = assertIs<ServerCheck.Found>(backend.checkServer(hosted.baseUrl))
        backend.beginSignIn(check)
        val waiting = assertIs<AppSignInState.WaitingForBrowser>(backend.signInState.first { it is AppSignInState.WaitingForBrowser })
        assertEquals("Hiki at home", waiting.serverName)
        // "Open browser again" opens the same URL.
        assertTrue(waiting.reopenBrowser())
        assertEquals(2, platform.openedUrls.size)
        assertEquals(platform.openedUrls[0], platform.openedUrls[1])
        platform.approveNow()
        val signedIn = assertIs<AppSignInState.SignedIn>(backend.signInState.first { it is AppSignInState.SignedIn })
        assertEquals("jan", signedIn.server.account?.username)
        backend.resetSignIn()
        assertEquals(AppSignInState.NotSignedIn, backend.signInState.value)
    }

    @Test
    fun cancelWhileWaitingIsSignInCancelledAndTryAgainWorks() = runTest {
        val backend = backend()
        val check = assertIs<ServerCheck.Found>(backend.checkServer(hosted.baseUrl))
        backend.beginSignIn(check)
        val waiting = assertIs<AppSignInState.WaitingForBrowser>(backend.signInState.first { it is AppSignInState.WaitingForBrowser })
        waiting.cancel()
        assertEquals(AppSignInState.Failed(SignInFailure.Cancelled), backend.signInState.value)
        // The listener is gone: the late answer of the cancelled sign-in reaches nobody.
        val redirect = LoopbackRedirectReceiver.parseQuery(URI(platform.openedUrls.last()).rawQuery).getValue("redirect")
        withTimeout(10_000) {
            while (runCatching { (URI(redirect).toURL().openConnection() as HttpURLConnection).responseCode }.isSuccess) kotlinx.coroutines.delay(25)
        }
        // Try again.
        backend.resetSignIn()
        backend.beginSignIn(check)
        backend.signInState.first { it is AppSignInState.WaitingForBrowser }
        platform.approveNow()
        assertIs<AppSignInState.SignedIn>(backend.signInState.first { it is AppSignInState.SignedIn })
    }

    @Test
    fun anotherAccountFailsTheCardWithItsReason() = runTest {
        val backend = backend()
        val check = assertIs<ServerCheck.Found>(backend.checkServer(hosted.baseUrl))
        backend.beginSignIn(check)
        backend.signInState.first { it is AppSignInState.WaitingForBrowser }
        platform.approveNow()
        val serverKey = assertIs<AppSignInState.SignedIn>(backend.signInState.first { it is AppSignInState.SignedIn }).server.serverKey
        backend.signOut(serverKey, removeLocalData = false)
        hosted.nextUser = hosted.user("u-eve", "eve")
        backend.beginSignInAgain(serverKey)
        backend.signInState.first { it is AppSignInState.WaitingForBrowser }
        platform.approveNow()
        assertEquals(AppSignInState.Failed(SignInFailure.DifferentAccount("jan")), backend.signInState.first { it is AppSignInState.Failed })
    }

    private suspend fun CoroutineScope.signedIn(backend: HikiAccountBackend): String {
        val check = assertIs<ServerCheck.Found>(backend.checkServer(hosted.baseUrl))
        backend.beginSignIn(check)
        backend.signInState.first { it is AppSignInState.WaitingForBrowser }
        platform.approveNow()
        return assertIs<AppSignInState.SignedIn>(backend.signInState.first { it is AppSignInState.SignedIn }).server.serverKey
    }

    @Test
    fun iconsAreFetchedOnceByHashAndInitialsStandIn() = runTest {
        val backend = backend()
        val serverKey = signedIn(backend)
        val workspaceId = hosted.workspaceId
        assertEquals(WorkspaceIconImage.Initials("P"), backend.workspaceIcon(serverKey, workspaceId))

        // Not an admin: refused.
        hosted.isWorkspaceAdmin = false
        assertEquals(IconChange.NotAllowed, backend.setWorkspaceIcon(serverKey, workspaceId, byteArrayOf(1, 2, 3)))
        hosted.isWorkspaceAdmin = true
        assertEquals(IconChange.Refused(IconProblem.TooLarge, 2L * 1024 * 1024), backend.setWorkspaceIcon(serverKey, workspaceId, ByteArray(2 * 1024 * 1024)))
        assertEquals(IconChange.Refused(IconProblem.Svg, null), backend.setWorkspaceIcon(serverKey, workspaceId, "<svg/>".encodeToByteArray()))

        val png = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10, 1, 2, 3)
        val done = assertIs<IconChange.Done>(backend.setWorkspaceIcon(serverKey, workspaceId, png))
        val hash = assertNotNull(done.workspace.iconHash)
        assertTrue(hosted.requests.any { it == "PUT /api/v1/w/$workspaceId/icon" })
        val image = assertIs<WorkspaceIconImage.Image>(backend.workspaceIcon(serverKey, workspaceId))
        assertContentEquals(png, image.png)
        assertEquals(hash, image.hash)
        backend.workspaceIcon(serverKey, workspaceId)
        assertEquals(1, hosted.requests.count { it == "GET /api/v1/w/$workspaceId/icon" })

        assertIs<IconChange.Done>(backend.removeWorkspaceIcon(serverKey, workspaceId))
        assertEquals(WorkspaceIconImage.Initials("P"), backend.workspaceIcon(serverKey, workspaceId))
    }

    @Test
    fun theFooterShowsUserWorkspaceOrganizationAndStatusIncludingSignedOut() = runTest {
        hosted.organizationName = "Acme"
        val backend = backend()
        val serverKey = signedIn(backend)
        val opening = assertNotNull(backend.openWorkspace(serverKey, hosted.workspaceId))
        val session = HikiSession.open(openDesktopStore(clientDirectory, opening.databaseName), InMemoryKeyValueStorage(), this, syncTarget = opening.syncTarget)
        try {
            val synced = backend.currentIdentity.first { it?.status is IdentityStatus.UpToDate && it.organizationName != null }!!
            assertEquals(IdentityUser("Jan", "jan", "J"), synced.user)
            assertEquals("Personal", synced.workspace.name)
            assertEquals("P", synced.workspace.initials)
            assertEquals("Acme", synced.organizationLabel)

            // The switcher lists it with the server's shared workspaces (M9.1: no organization level).
            val section = backend.switcher.value.single()
            assertEquals(listOf(hosted.workspaceId), section.sharedWorkspaces.map { it.id })
            assertTrue(section.personal.isEmpty() && section.sharedWithMe.isEmpty())

            hosted.revokeSessionsOf("jan", SessionEndReasons.PASSWORD_CHANGED)
            session.sync.syncNow()
            val signedOut = backend.currentIdentity.first { it?.status is IdentityStatus.SignedOut }!!
            assertEquals(SignedOutReason.PasswordChanged, (signedOut.status as IdentityStatus.SignedOut).state.reason)
        } finally {
            session.close()
        }
    }

    @Test
    fun theSwitcherListsPersonalThenSharedThenSharedWithMe() {
        val server = ServerSummary("k", ServerKind.Hosted, "https://h", "h", "Hiki", null, null, 4)
        fun entry(id: String, guest: Boolean, ownerKind: String, organization: String? = null) =
            WorkspaceEntry("k", id, id.replaceFirstChar { it.uppercase() }, guest, if (guest) null else "admin", !guest && ownerKind == "user", ownerKind, false, organization?.lowercase(), organization)
        val section = SwitcherSection.of(
            server,
            listOf(entry("zeta", false, "user"), entry("alpha", false, "user"), entry("wiki", false, "org", "Acme"), entry("handbook", false, "org", "Acme"),
                entry("ops", false, "org", "Beta"), entry("shared", true, "org", "Acme")),
        )
        assertEquals(listOf("alpha", "zeta"), section.personal.map { it.id })
        // M9.1: one group of shared workspaces under the server's name, whatever organizations the entries name.
        assertEquals("Hiki", section.sharedLabel)
        assertEquals(listOf("handbook", "ops", "wiki"), section.sharedWorkspaces.map { it.id })
        assertEquals(listOf("shared"), section.sharedWithMe.map { it.id })
        assertEquals("TN", initialsOf("Team notes"))
        assertEquals("J", initialsOf("jan"))
        assertEquals("?", initialsOf("  "))
    }
}
