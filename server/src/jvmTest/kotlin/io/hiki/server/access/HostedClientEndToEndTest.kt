package io.hiki.server.access

import io.hiki.core.accounts.SessionEndReasons
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.operations.CoreProtocol
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.sql.SqlValue
import io.hiki.core.sync.SyncApi
import io.hiki.server.FEED_READER
import io.hiki.server.accounts.Browser
import io.hiki.server.accounts.TEST_HOST
import io.hiki.server.accounts.TEST_ORIGIN
import io.hiki.server.sync.commit
import io.hiki.server.sync.openClientStore
import io.hiki.storage.HttpSyncTransport
import io.hiki.storage.KtorSyncSocketConnector
import io.hiki.storage.SyncClient
import io.hiki.storage.SyncCredentials
import io.hiki.storage.SyncSocketEvent
import io.hiki.storage.SyncSocketHub
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The real client stack against the real hosted server (M8.4b): the storage `SyncClient` with the workspace-scoped
 * `HttpSyncTransport` and one shared `SyncSocketHub` per device, signed in by session cookie (as the web app). The owner's
 * edits reach a guest through the socket's nudge, exactly within the guest's grant; after the grant is revoked the
 * guest's client stops with the workspace lost, and nothing it never could see is in its database.
 */
class HostedClientEndToEndTest {
    /** A client of the test host carrying [browser]'s session cookie, our `Origin` and `Host`, with WebSockets. */
    private fun ApplicationTestBuilder.clientOf(browser: Browser): HttpClient =
        clientWith(browser.address) { browser.cookies.entries.joinToString("; ") { "${it.key}=${it.value}" } }

    /** As [clientOf], for a tab whose cookie jar another tab may switch ([TabCookies]). */
    private fun ApplicationTestBuilder.clientOf(tab: TabCookies, address: String): HttpClient = clientWith(address) { tab.current }

    private fun ApplicationTestBuilder.clientWith(address: String, cookieHeader: () -> String): HttpClient = createClient {
        install(WebSockets)
        install(HttpTimeout)
        defaultRequest {
            header(HttpHeaders.Host, TEST_HOST)
            header(HttpHeaders.Origin, TEST_ORIGIN)
            header("X-Forwarded-For", address)
            header(HttpHeaders.Cookie, cookieHeader())
        }
    }

    @Test
    fun anOwnersEditsReachAGuestExactlyWithinTheGrant() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val directory = Files.createTempDirectory("hiki-hosted-clients").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val baseUrl = "http://localhost"
            suspend fun device(browser: Browser, file: String): Pair<SyncClient, io.hiki.storage.SqliteHikiStore> {
                val http = clientOf(browser)
                val hub = SyncSocketHub(KtorSyncSocketConnector(baseUrl, SyncCredentials.BrowserSession(), http), scope)
                val store = openClientStore(File(directory, file))
                val transport = HttpSyncTransport(baseUrl, SyncCredentials.BrowserSession(), http, workspaceId = fixture.workspaceA, socketHub = hub)
                return SyncClient(store, transport, scope) to store
            }
            val (ownerSync, ownerStore) = device(fixture.admin, "owner.db")
            val (guestSync, guestStore) = device(fixture.gina, "guest.db")
            ownerSync.start()
            guestSync.start()
            val shared = fixture.canaryWorkspace.shared
            val forGuest = PageId.generate()
            val notForGuest = PageId.generate()
            withTimeout(30.seconds) {
                ownerSync.status.first { it.lastSyncedAt != null }
                guestSync.status.first { it.lastSyncedAt != null }
                ownerStore.commit(Change.PageCreate(forGuest, shared, FractionalIndex("a5"), "For the guest"))
                ownerStore.commit(Change.PageCreate(notForGuest, null, FractionalIndex("a9"), "CANARYxNOTFORGUESTZ"))
                // No explicit sync: the shared socket's nudge brings it.
                while (guestStore.loadAllPages().none { it.id == forGuest }) delay(100)
            }
            val guestPages = guestStore.loadAllPages()
            assertTrue(guestPages.none { it.id == notForGuest || it.title == "CANARYxNOTFORGUESTZ" }, "a page outside the grant reached the guest")
            val oracle = fixture.oracleFor(fixture.ginaId)
            assertTrue(guestPages.all { oracle(io.hiki.core.sync.FeedScope.page(it.id)) }, "every page the guest holds is one she may see")

            // The grant is revoked: the guest's client stops with the workspace lost (A21), never with a leak.
            assertEquals(HttpStatusCode.OK, fixture.admin.request(HttpMethod.Delete, pageAccessPath(fixture.workspaceA, shared, fixture.ginaId)).status)
            withTimeout(30.seconds) {
                guestSync.requestSync()
                guestSync.overview.first { (it as? io.hiki.storage.SyncOverview.NeedsAttention)?.reason is io.hiki.storage.BlockedReason.WorkspaceLost }
            }
            assertTrue(guestStore.loadAllPages().none { it.title == "CANARYxNOTFORGUESTZ" })
            ownerSync.stop()
            guestSync.stop()
            ownerStore.close()
            guestStore.close()
        } finally {
            scope.cancel()
            directory.deleteRecursively()
        }
    }

    /**
     * G-W1 against the real server: a web tab whose account is the admin's (its credentials pin `adminId`) keeps
     * running while Maria, an Editor of the same workspace, signs in in another tab, so the browser's one cookie is
     * hers. The tab's push is refused with 401 `sessionRevoked`/`anotherAccount` and never applied as Maria; a socket
     * the tab opens gets `{"session":"revoked"}` instead of following anything as her.
     *
     * The tab's edit goes over HTTP here (no live socket: not connected yet, or down), the path that carries the
     * cookie. With a live socket opened before the switch the edit goes out over that socket as the admin's own edit,
     * which is correct ([anEditOverTheTabsOpenSocketIsTheTabUsersNeverTheCookiesNewUsers]). This test used to share
     * one socket hub and so took either path, depending on whether the socket's `hello` had finished in time (the
     * rare failure "PINNEDxEDITxNOTMARIAS in the admin's feed", 2026-11-28: the admin's edit, not a leak).
     */
    @Test
    fun aTabPinnedToItsUserIsNeverServedAsTheCookiesNewUser() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val directory = Files.createTempDirectory("hiki-hosted-pinned").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val baseUrl = "http://localhost"
            val tab = TabCookies(fixture.admin)
            val http = clientOf(tab, fixture.admin.address)
            val pinned = SyncCredentials.BrowserSession(expectedUserId = fixture.adminId.value)
            val store = openClientStore(File(directory, "tab.db"))
            val transport = HttpSyncTransport(baseUrl, pinned, http, workspaceId = fixture.workspaceA)
            val sync = SyncClient(store, transport, scope)
            sync.start()
            withTimeout(30.seconds) { sync.status.first { it.lastSyncedAt != null } }
            val sequenceAtSwitch = fixture.latestSequence()

            // Another tab: Maria signs in, the cookie is hers now.
            tab.switchTo(fixture.maria)
            val page = PageId.generate()
            store.commit(Change.PageCreate(page, null, FractionalIndex("a7"), "PINNEDxEDITxNOTMARIAS"))
            val blocked = withTimeout(30.seconds) {
                sync.requestSync()
                sync.overview.first { (it as? io.hiki.storage.SyncOverview.NeedsAttention)?.reason is io.hiki.storage.BlockedReason.SessionEnded }
            } as io.hiki.storage.SyncOverview.NeedsAttention
            assertEquals(SessionEndReasons.ANOTHER_ACCOUNT, (blocked.reason as io.hiki.storage.BlockedReason.SessionEnded).reason)
            // The outbox itself (the overview's count may lag the commit by a moment under load).
            assertEquals(1, store.pendingOperationCount(), "the edit waits on the device")
            // Nobody's feed has it: it was never applied (as Maria or anyone).
            val feed = fixture.admin.request(HttpMethod.Get, SyncApi.workspaceFeedPath(fixture.workspaceA)) {
                header(SyncApi.DEVICE_HEADER, FEED_READER.value)
                header(CoreProtocol.OPS_VERSION_HEADER, CoreProtocol.OPS_VERSION.toString())
            }
            assertEquals(HttpStatusCode.OK, feed.status)
            assertFalse("PINNEDxEDITxNOTMARIAS" in fixture.admin.lastBody)
            assertEquals(emptyList(), fixture.loggedSince(sequenceAtSwitch), "nothing was committed after the switch")

            // The tab's socket, opened now: told the session ended, never following anything as Maria.
            val freshHub = SyncSocketHub(KtorSyncSocketConnector(baseUrl, pinned, http), scope)
            // Subscribed before the socket connects (undispatched), or a fast revocation is missed.
            val revoked = scope.async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(30.seconds) { freshHub.events.first { it == SyncSocketEvent.SessionRevoked } }
            }
            // The nudge flow ends with "socket closed" once revoked: expected, not a failure of the test.
            freshHub.workspaceNudges(fixture.workspaceA).catch { }.launchIn(scope)
            assertEquals(SyncSocketEvent.SessionRevoked, revoked.await())
            freshHub.close()

            // The same cookie unpinned (Maria's own tab) works: the refusal is about the pin, not the session.
            val mariaTransport = HttpSyncTransport(baseUrl, SyncCredentials.BrowserSession(expectedUserId = fixture.mariaId.value), http, workspaceId = fixture.workspaceA)
            mariaTransport.feed(null, io.hiki.core.model.DeviceId.generate(), null) { }
            sync.stop()
            store.close()
        } finally {
            scope.cancel()
            directory.deleteRecursively()
        }
    }

    /**
     * G-W1 with RTC R3's live path: the admin's tab has a live socket, authenticated as the admin's session (pinned to
     * `adminId`) before Maria's sign-in replaced the cookie. A socket never reads the cookie after its upgrade, so an
     * edit the tab makes right after the switch goes out over that socket as the **admin's** edit, under the admin's
     * still-valid session: the tab's own user's edit, attributed to them, reaching exactly the feeds the admin's edits
     * reach. It is never authored by, or accepted as, Maria. The first HTTP request then carries Maria's cookie and is
     * refused (`anotherAccount`), and from then on nothing of the tab goes out, not even over the socket still open.
     */
    @Test
    fun anEditOverTheTabsOpenSocketIsTheTabUsersNeverTheCookiesNewUsers() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val directory = Files.createTempDirectory("hiki-hosted-pinned-live").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val baseUrl = "http://localhost"
            val tab = TabCookies(fixture.admin)
            val http = clientOf(tab, fixture.admin.address)
            val pinned = SyncCredentials.BrowserSession(expectedUserId = fixture.adminId.value)
            val hub = SyncSocketHub(KtorSyncSocketConnector(baseUrl, pinned, http), scope)
            val store = openClientStore(File(directory, "tab.db"))
            val transport = HttpSyncTransport(baseUrl, pinned, http, workspaceId = fixture.workspaceA, socketHub = hub)
            val sync = SyncClient(store, transport, scope)
            sync.start()
            withTimeout(30.seconds) {
                sync.status.first { it.lastSyncedAt != null }
                transport.live.first { it }
                // No cycle in flight (it would hold the live push behind it and meet the new cookie first): 1 s idle.
                var quietSince = System.nanoTime()
                while (System.nanoTime() - quietSince < 1_000_000_000L) {
                    if (sync.status.value.phase != io.hiki.storage.SyncPhase.Idle) quietSince = System.nanoTime()
                    delay(20)
                }
            }
            val sequenceAtSwitch = fixture.latestSequence()
            val admin = "u:${fixture.adminId.value}"

            // Another tab: Maria signs in, the cookie is hers now. The tab edits at once: live, over its open socket.
            tab.switchTo(fixture.maria)
            store.commit(Change.PageCreate(PageId.generate(), null, FractionalIndex("a7"), "PINNEDxLIVExEDITxOFxADMIN"))
            val logged = withTimeout(30.seconds) {
                var rows = fixture.loggedSince(sequenceAtSwitch)
                while (rows.none { "PINNEDxLIVExEDITxOFxADMIN" in it.second }) {
                    delay(50)
                    rows = fixture.loggedSince(sequenceAtSwitch)
                }
                rows
            }
            assertEquals(listOf<String?>(admin), logged.map { it.first }.distinct(), "the live edit is the admin's, never Maria's")

            // The first request over HTTP carries Maria's cookie: refused, and the tab stops for good.
            val blocked = withTimeout(30.seconds) {
                sync.requestSync()
                sync.overview.first { (it as? io.hiki.storage.SyncOverview.NeedsAttention)?.reason is io.hiki.storage.BlockedReason.SessionEnded }
            } as io.hiki.storage.SyncOverview.NeedsAttention
            assertEquals(SessionEndReasons.ANOTHER_ACCOUNT, (blocked.reason as io.hiki.storage.BlockedReason.SessionEnded).reason)
            assertTrue(transport.live.value, "the admin's socket is still open")
            store.commit(Change.PageCreate(PageId.generate(), null, FractionalIndex("a8"), "PINNEDxAFTERxBLOCKxNOTSENT"))
            sync.requestSync()
            delay(1_000)
            val afterBlock = fixture.loggedSince(sequenceAtSwitch)
            assertTrue(afterBlock.none { "PINNEDxAFTERxBLOCKxNOTSENT" in it.second }, "nothing goes out once the tab is blocked")
            assertTrue(afterBlock.all { it.first == admin }, "nothing was ever committed as Maria")
            sync.stop()
            store.close()
        } finally {
            scope.cancel()
            directory.deleteRecursively()
        }
    }
}

/**
 * A web tab's view of the browser's one cookie jar: its requests send whatever the jar holds at the time. [switchTo]
 * replaces it atomically (another tab signed in): no request ever goes out with no cookie or a half-switched jar.
 */
private class TabCookies(initial: Browser) {
    private val header = java.util.concurrent.atomic.AtomicReference(headerOf(initial))
    val current: String get() = header.get()

    fun switchTo(browser: Browser) = header.set(headerOf(browser))

    private fun headerOf(browser: Browser) = browser.cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
}

/** Workspace A's newest server sequence (0: empty). */
private suspend fun HostedCanaryFixture.latestSequence(): Long = open(workspaceA).service.readState { _, executor ->
    executor.queryBlocking("SELECT COALESCE(MAX(server_sequence), 0) FROM operations") { it.long(0) }.first()
}

/** Workspace A's logged operations after [sequence]: (author, operation JSON), in commit order. */
private suspend fun HostedCanaryFixture.loggedSince(sequence: Long): List<Pair<String?, String>> = open(workspaceA).service.readState { _, executor ->
    executor.queryBlocking(
        "SELECT author_id, operation_json FROM operations WHERE server_sequence > ? ORDER BY server_sequence",
        listOf(SqlValue.Integer(sequence)),
    ) { (if (it.isNull(0)) null else it.text(0)) to it.text(1) }
}
