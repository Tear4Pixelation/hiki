package io.hiki.app.accounts

import io.hiki.app.data.InMemoryKeyValueStorage
import io.hiki.core.accounts.SessionEndReasons
import io.hiki.core.model.DeviceId
import io.hiki.server.EmbeddedHikiServer
import io.hiki.storage.HttpSyncTransport
import io.hiki.storage.SyncCredentials
import io.hiki.storage.SyncSocketConnector
import io.hiki.storage.SyncTransportException
import io.hiki.storage.accounts.AccountHttpApi
import io.hiki.storage.createSyncHttpClient
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.header
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The web app's accounts backend (the **same-origin cookie strategy**, its home server only) against [FakeHostedServer]
 * with a cookie session: the cookie's account is adopted with `/me`, nothing can be added, another user signing in in the
 * same browser gets their own account and databases while the first is marked signed out and never syncs with the other
 * user's cookie, Sign in again goes to `/login` with the username, and Sign out ends the cookie's session on the server.
 */
class WebAccountsTest {
    private val directory: File = Files.createTempDirectory("hiki-web-accounts-test").toFile()
    private val embedded = runBlocking { EmbeddedHikiServer.start(File(directory, "server").apply { mkdirs() }.absolutePath, port = 0) }
    private val hosted = FakeHostedServer(embedded)
    private val clientDirectory = File(directory, "client").apply { mkdirs() }

    /** The browser's session cookie (what `/login` set), sent with every request as a browser would. */
    @Volatile
    private var cookie: String? = null

    /** Where "Sign in" sent the page (`login_hint` of the cookie strategy). */
    private val signInPages = ArrayList<String?>()

    @AfterTest
    fun tearDown() {
        hosted.close()
        embedded.stop(0, 500)
        directory.deleteRecursively()
    }

    private fun CoroutineScope.webBackend(settings: InMemoryKeyValueStorage) = HikiAccountBackend(
        settings = settings,
        tokenStore = NoTokenStore,
        databaseFiles = DirectoryDatabaseFiles(clientDirectory),
        signInPlatform = null,
        scope = this,
        apiFactory = { baseUrl, credentials ->
            AccountHttpApi(baseUrl, credentials, createSyncHttpClient().config { defaultRequest { cookie?.let { header("Cookie", "hiki_session=$it") } } })
        },
        connectorFactory = { _, _ -> SyncSocketConnector { awaitCancellation() } },
        capabilities = AccountCapabilities.homeServerOnly,
        cookieSignIn = CookieSignInPlatform { hint -> synchronized(signInPages) { signInPages += hint } },
    )

    private suspend fun HikiAccountBackend.registerHome(): String =
        registerLocalServer(ServerKind.Web, hosted.baseUrl, SyncCredentials.BrowserSession(), legacyDatabaseName = null, serverKey = ClientDatabaseNames.WEB_SERVER_KEY, mode = "hosted")

    @Test
    fun theCookiesAccountIsAdoptedAndTwoUsersOfOneBrowserNeverMix(): Unit = runBlocking {
        withTimeout(2.minutes) {
            val settings = InMemoryKeyValueStorage()
            val jan = hosted.user("u-jan", "jan")
            cookie = hosted.createBrowserSession(jan)
            val first = webBackend(settings)
            assertEquals(ClientDatabaseNames.WEB_SERVER_KEY, first.registerHome())
            val janRow = first.servers.value.single()
            assertEquals("jan", janRow.account?.username)
            assertEquals("Hiki at home", janRow.displayName, "the home server's name from /health")
            assertEquals(ClientDatabaseNames.WEB_SERVER_KEY, janRow.accountKey)

            // Home server only: no other servers, no other accounts.
            assertFalse(first.accountSwitcher.value.canAddServer)
            assertFalse(first.accountSwitcher.value.servers.single().canAddAccount)
            assertEquals(SignInOutcome.NotAvailable, first.addAccount(ClientDatabaseNames.WEB_SERVER_KEY))
            assertEquals(SignInOutcome.NotAvailable, first.signIn(ServerCheck.Found("https://other.example", "other.example", null, null, insecureHttp = false)))

            val janOpening = assertNotNull(first.startWorkspace(ClientDatabaseNames.WEB_SERVER_KEY))
            assertEquals(ClientDatabaseNames.of("web", hosted.workspaceId), janOpening.databaseName)
            assertEquals(SyncCredentials.BrowserSession(expectedUserId = "u-jan"), janOpening.syncTarget?.credentials, "pinned to Jan (G-W1)")
            assertEquals(hosted.workspaceId, janOpening.syncTarget?.workspaceId)

            // Another user signs in in this browser (a new page load): their own account and databases; Jan's account is
            // signed out, never syncs with Maria's cookie, and (the privacy fix of 2026-11-17) nothing of his shows:
            // his names left browser storage, his pages stay on this device for his next sign-in.
            val mariaCookie = hosted.createBrowserSession(hosted.user("u-maria", "maria"))
            cookie = mariaCookie
            val second = webBackend(settings)
            second.registerHome()
            val rows = second.servers.value
            assertEquals(listOf("maria"), rows.map { it.account?.username }, "Jan's account isn't listed")
            assertNull(rows.single().signedOut)
            val mariaKey = rows.single().accountKey
            assertNotEquals(ClientDatabaseNames.WEB_SERVER_KEY, mariaKey)
            val mariaOpening = assertNotNull(second.startWorkspace(ClientDatabaseNames.WEB_SERVER_KEY))
            assertEquals(mariaKey, mariaOpening.accountKey, "the cookie's account opens")
            assertEquals(ClientDatabaseNames.of("web", mariaKey, hosted.workspaceId), mariaOpening.databaseName)
            assertNotEquals(janOpening.databaseName, mariaOpening.databaseName)
            assertEquals("maria", second.currentIdentity.value?.user?.username)
            assertNoTraceOf("jan", "Jan", second, settings)
            assertNull(second.openWorkspace(ClientDatabaseNames.WEB_SERVER_KEY, hosted.workspaceId), "Jan's workspace can't be opened under Maria")
            assertTrue(janOpening.databaseName in settings.read(AccountRegistry.KEY).orEmpty(), "Jan's local copy stays known (by its database name only)")

            // Sign out (Maria): the server's logout with the cookie ends her session there; her names leave too.
            assertTrue(second.signOut(mariaKey, removeLocalData = false) is SignOutOutcome.SignedOut)
            assertTrue(mariaCookie in hosted.loggedOut)
            assertNull(second.currentWorkspace.value, "her workspace closed")
            val signedOutRow = second.servers.value.single()
            assertNull(signedOutRow.account)
            assertEquals(SignedOutReason.SignedOutHere, signedOutRow.signedOut?.reason)
            assertNoTraceOf("maria", "Maria", second, settings)
            assertNoTraceOf("jan", "Jan", second, settings)

            // Jan signs in again (a new page load): his account comes back with his own databases; still no Maria.
            cookie = hosted.createBrowserSession(jan)
            val third = webBackend(settings)
            third.registerHome()
            assertEquals(listOf("jan"), third.servers.value.map { it.account?.username })
            val janBack = assertNotNull(third.startWorkspace(ClientDatabaseNames.WEB_SERVER_KEY))
            assertEquals(ClientDatabaseNames.WEB_SERVER_KEY, janBack.accountKey, "his own slot")
            assertEquals(janOpening.databaseName, janBack.databaseName, "his own pages")
            assertEquals("Personal", third.switcher.value.single().personal.single().name, "his names come back from the server")
            assertNoTraceOf("maria", "Maria", third, settings)

            // Sign in again after a sign-out: the server's /login page (no username of anyone: none is kept).
            assertTrue(third.signOut(ClientDatabaseNames.WEB_SERVER_KEY, removeLocalData = false) is SignOutOutcome.SignedOut)
            val leaving = launch { third.signInAgain(ClientDatabaseNames.WEB_SERVER_KEY) }
            withTimeout(5.seconds) { while (synchronized(signInPages) { signInPages.isEmpty() }) delay(10) }
            leaving.cancel()
            assertEquals(listOf<String?>(null), synchronized(signInPages) { signInPages.toList() })
            coroutineContext[kotlinx.coroutines.Job]?.children?.forEach { it.cancel() }
        }
    }

    /**
     * The production bug of 2026-11-23 (a second computer's browser): an earlier visit that didn't adopt an account (no
     * session, offline, an app from before the web accounts) left the "Workspace" placeholder of the pre-account
     * database ([HikiAccountBackend.UNSYNCED_WORKSPACE_ID]) in the browser's first account slot. Signing in then adopted
     * that slot, skipped `/workspaces` (the slot "had" a workspace) and opened the placeholder, which synced on the
     * single-workspace paths a hosted server doesn't have: "Offline · …404" instead of the personal workspace.
     *
     * Now the account's real workspaces open (personal first), the placeholder goes the A21 way (its unsynced changes
     * copied out for Export my changes, the local copy removed; nothing uploaded), and a placeholder on a hosted server
     * never gets a sync target.
     */
    @Test
    fun aStaleLocalWorkspaceNeverHidesTheSignedInAccountsWorkspaces(): Unit = runBlocking {
        withTimeout(2.minutes) {
            val settings = InMemoryKeyValueStorage()
            // The earlier visit: no session (the browser hadn't signed in, or the app predates the web accounts).
            cookie = null
            val earlier = webBackend(settings)
            earlier.registerLocalServer(ServerKind.Web, hosted.baseUrl, SyncCredentials.BrowserSession(), legacyDatabaseName = ClientDatabaseNames.LEGACY_WEB_NAME, serverKey = ClientDatabaseNames.WEB_SERVER_KEY, mode = "hosted")
            val placeholder = assertNotNull(earlier.startWorkspace(ClientDatabaseNames.WEB_SERVER_KEY))
            assertEquals(ClientDatabaseNames.LEGACY_WEB_NAME, placeholder.databaseName)
            assertNull(placeholder.syncTarget, "a hosted server has no single-workspace paths: the placeholder never syncs (nor uploads)")

            // Today: signed in in this browser (the page only loads with a session).
            cookie = hosted.createBrowserSession(hosted.user("u-jan", "jan"))
            val today = webBackend(settings)
            today.registerLocalServer(ServerKind.Web, hosted.baseUrl, SyncCredentials.BrowserSession(), legacyDatabaseName = ClientDatabaseNames.LEGACY_WEB_NAME, serverKey = ClientDatabaseNames.WEB_SERVER_KEY, mode = "hosted")
            val opening = assertNotNull(today.startWorkspace(ClientDatabaseNames.WEB_SERVER_KEY))
            assertEquals(hosted.workspaceId, opening.workspaceId, "the account's personal workspace opens, not the placeholder")
            assertEquals(hosted.workspaceId, opening.syncTarget?.workspaceId)
            assertEquals("Personal", today.currentIdentity.value?.workspace?.name)
            val slot = assertNotNull(AccountRegistry(settings).locate(opening.accountKey)).slot
            assertTrue(slot.workspaces.none { it.id == HikiAccountBackend.UNSYNCED_WORKSPACE_ID }, "the placeholder left the account: ${slot.workspaces}")
            assertEquals(HikiAccountBackend.UNSYNCED_WORKSPACE_ID, today.lostWorkspaceNotice.value?.workspaceId, "A21: shown as gone, with its changes kept for export")
            assertFalse(today.lostWorkspaceNotice.value!!.wasOpen)
            assertTrue(hosted.requests.none { it.endsWith("/api/v1/operations") || it.endsWith("/api/v1/feed") }, "no single-workspace sync calls: ${hosted.requests}")
            coroutineContext[kotlinx.coroutines.Job]?.children?.forEach { it.cancel() }
        }
    }

    /**
     * The privacy fix of 2026-11-17: nothing that names [username] (display name [displayName]) in what the UI shows
     * (servers, switchers, the open identity) nor in browser storage ([settings]: the registry JSON). The user's opaque
     * id may stay (it finds their local databases again).
     */
    private fun assertNoTraceOf(username: String, displayName: String, backend: HikiAccountBackend, settings: InMemoryKeyValueStorage) {
        val shown = listOf(
            backend.servers.value.toString(),
            backend.switcher.value.toString(),
            backend.accountSwitcher.value.toString(),
            backend.currentIdentity.value.toString(),
        )
        for (text in shown) {
            assertFalse("username=$username," in text || "displayName=$displayName" in text, "@$username in the UI: $text")
        }
        val stored = settings.read(AccountRegistry.KEY).orEmpty()
        assertFalse(""""username":"$username"""" in stored || """"displayName":"$displayName"""" in stored, "@$username in browser storage: $stored")
        if (backend.servers.value.none { it.account != null }) {
            assertFalse(""""name":"Personal"""" in stored, "no workspace names while nobody is signed in: $stored")
        }
    }


    /**
     * G-W1: Jan's tab is open when Maria signs in in another tab (the browser's one cookie becomes hers). Jan's tab's
     * next requests carry `Hiki-Expect-User: u-jan`, so the server refuses them instead of serving Maria: Jan's account
     * shows "another account signed in", his sync stops with that reason, and nothing of Maria's reaches his tab.
     */
    @Test
    fun aCookieSwitchingUsersUnderAnOpenTabSignsItsAccountOut(): Unit = runBlocking {
        withTimeout(2.minutes) {
            val jan = hosted.user("u-jan", "jan")
            cookie = hosted.createBrowserSession(jan)
            val tabSettings = InMemoryKeyValueStorage()
            val tab = webBackend(tabSettings)

            tab.registerHome()
            val opening = assertNotNull(tab.startWorkspace(ClientDatabaseNames.WEB_SERVER_KEY))
            val target = assertNotNull(opening.syncTarget)
            assertEquals(SyncCredentials.BrowserSession(expectedUserId = "u-jan"), target.credentials)

            // Another tab: Maria signs in; this tab hasn't noticed (no reload, no socket revocation yet).
            cookie = hosted.createBrowserSession(hosted.user("u-maria", "maria"))

            // The sync transport of Jan's open workspace: refused with the distinct reason, never served as Maria.
            val transport = HttpSyncTransport(
                target.baseUrl,
                target.credentials,
                createSyncHttpClient().config { defaultRequest { cookie?.let { header("Cookie", "hiki_session=$it") } } },
                workspaceId = target.workspaceId,
            )
            val refused = assertFailsWith<SyncTransportException.SessionEnded> { transport.feed(null, DeviceId.generate(), null) { } }
            assertEquals(SessionEndReasons.ANOTHER_ACCOUNT, refused.reason)

            // The account calls (the 15-minute refresh, Settings): the same answer marks Jan's account signed out.
            val settings = tabSettings
            tab.workspaces(ClientDatabaseNames.WEB_SERVER_KEY)
            val janRow = tab.servers.value.single()
            assertEquals(SignedOutReason.AnotherAccount, janRow.signedOut?.reason)
            assertTrue(tab.servers.value.none { it.account != null }, "Maria isn't adopted under Jan's open tab")
            // The privacy fix of 2026-11-17: whoever holds this browser now sees nothing of Jan; his workspace closed (the
            // sign-in card shows), his pages stay on this device for his own next sign-in.
            assertNull(tab.currentWorkspace.value)
            assertNoTraceOf("jan", "Jan", tab, settings)
            assertNull(tab.openWorkspace(ClientDatabaseNames.WEB_SERVER_KEY, hosted.workspaceId), "nothing to open, nothing to sync with Maria's cookie")
            assertTrue(opening.databaseName in settings.read(AccountRegistry.KEY).orEmpty(), "his local copy stays known (by its database name only)")
            coroutineContext[kotlinx.coroutines.Job]?.children?.forEach { it.cancel() }
        }
    }
}
