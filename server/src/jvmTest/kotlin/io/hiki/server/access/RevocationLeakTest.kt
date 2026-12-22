package io.hiki.server.access

import io.hiki.core.operations.HikiJson
import io.hiki.core.operations.Operation
import io.hiki.core.sql.SqlValue
import io.hiki.core.sync.SyncApi
import io.hiki.server.SyncSocketsKey
import io.hiki.server.accounts.Browser
import io.hiki.server.accounts.GOOD_PASSWORD
import io.hiki.server.accounts.browser
import io.hiki.server.accounts.signInThroughLogin
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * **A35 suite 7, revocation** (M8.4b): after a revoked grant, a role change, a removal, a revoked session, a password
 * change or an expired session, every request that worked before fails within the same second, and the socket's
 * subscriptions are dropped (`{"access":…,"status":"lost"}`) or the socket is closed (`{"session":"revoked"}`), at once.
 */
class RevocationLeakTest {
    private val within = 1.seconds

    /** Opens [browser]'s socket, runs [setUp] on it, then [revoke] while it is open, and returns what arrived after. */
    private suspend fun ApplicationTestBuilder.socketThrough(
        browser: Browser,
        setUp: suspend io.ktor.client.plugins.websocket.DefaultClientWebSocketSession.() -> Unit,
        revoke: suspend () -> Unit,
    ): List<String> {
        val ready = CompletableDeferred<Unit>()
        val received = CompletableDeferred<List<String>>()
        coroutineScope {
            val socket = async {
                socketAs(browser) {
                    setUp()
                    ready.complete(Unit)
                    received.complete(textsWithin(within))
                }
            }
            ready.await()
            revoke()
            withTimeout(10.seconds) { socket.await() }
        }
        return received.await()
    }

    @Test
    fun aRevokedGrantDropsTheGuestsPageAndWorkspaceAtOnce() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspaceA = fixture.workspaceA
        val shared = fixture.canaryWorkspace.shared.value
        assertEquals(HttpStatusCode.OK, fixture.gina.workspaceFeed(workspaceA).status)
        // A's icon reaches its guest while she has a page there (the user, 2026-11-17), and stops with her last grant.
        val iconPath = SyncApi.workspaceIconPath(workspaceA)
        val uploaded = fixture.admin.request(HttpMethod.Put, iconPath) {
            contentType(ContentType.Image.PNG)
            setBody(testIconUpload(0x336699))
        }
        assertEquals(HttpStatusCode.OK, uploaded.status, fixture.admin.lastBody)
        assertEquals(HttpStatusCode.OK, fixture.gina.request(HttpMethod.Get, iconPath).status, "a guest gets the icon")
        val messages = socketThrough(fixture.gina, setUp = {
            send(Frame.Text("""{"subscribe":{"workspaces":["$workspaceA"]}}"""))
            assertEquals("""{"feed":{"workspaceId":"$workspaceA"}}""", nextText())
            send(Frame.Text("""{"open":{"workspaceId":"$workspaceA","pageId":"$shared"}}"""))
            assertEquals("""{"opened":{"workspaceId":"$workspaceA","pageId":"$shared"}}""", nextText())
        }) {
            assertEquals(HttpStatusCode.OK, fixture.admin.request(HttpMethod.Delete, pageAccessPath(workspaceA, fixture.canaryWorkspace.shared, fixture.ginaId)).status, fixture.admin.lastBody)
        }
        assertTrue("""{"access":{"workspaceId":"$workspaceA","pageId":"$shared","status":"lost"}}""" in messages, "$messages")
        assertTrue("""{"access":{"workspaceId":"$workspaceA","status":"lost"}}""" in messages, "$messages")
        assertEquals(HttpStatusCode.NotFound, fixture.gina.workspaceFeed(workspaceA).status, "her last grant is gone: the workspace is gone (A21)")
        assertTrue(workspaceA !in fixture.gina.workspaceIds())
        assertEquals(HttpStatusCode.NotFound, fixture.gina.request(HttpMethod.Get, iconPath).status, "no grant left: no icon either")
        // Only the ids she sent herself (the page she opened) may come back.
        for (message in messages) assertEquals(emptyList(), fixture.leaks(message, { it == io.hiki.core.sync.FeedScope.page(fixture.canaryWorkspace.shared) }))
    }

    @Test
    fun aRoleChangeAndARemovalReachTheMembersSocketAtOnce() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspaceA = fixture.workspaceA
        val openPage = fixture.canaryWorkspace.open.value
        val memberPath = SyncApi.workspaceMemberPath(workspaceA, fixture.mariaId.value)
        val changed = socketThrough(fixture.maria, setUp = {
            send(Frame.Text("""{"open":{"workspaceId":"$workspaceA","pageId":"$openPage"}}"""))
            assertEquals("""{"opened":{"workspaceId":"$workspaceA","pageId":"$openPage"}}""", nextText())
        }) {
            assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Patch, memberPath, """{"role":"viewer"}""").status, fixture.admin.lastBody)
        }
        assertTrue("""{"access":{"workspaceId":"$workspaceA","pageId":"$openPage","status":"changed"}}""" in changed, "$changed")

        val removed = socketThrough(fixture.maria, setUp = {
            send(Frame.Text("""{"open":{"workspaceId":"$workspaceA","pageId":"$openPage"}}"""))
            assertEquals("""{"opened":{"workspaceId":"$workspaceA","pageId":"$openPage"}}""", nextText())
        }) {
            assertEquals(HttpStatusCode.OK, fixture.admin.request(HttpMethod.Delete, memberPath).status, fixture.admin.lastBody)
        }
        assertTrue("""{"access":{"workspaceId":"$workspaceA","pageId":"$openPage","status":"lost"}}""" in removed, "$removed")
        assertTrue("""{"access":{"workspaceId":"$workspaceA","status":"lost"}}""" in removed, "$removed")
        assertEquals(HttpStatusCode.NotFound, fixture.maria.workspaceFeed(workspaceA).status, "removed: 404 at once")
        assertEquals(HttpStatusCode.NotFound, fixture.maria.request(HttpMethod.Get, SyncApi.workspaceMembersPath(workspaceA)).status)
    }

    @Test
    fun aRevokedSessionAPasswordChangeAndExpiryCloseTheSocketAtOnce() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspaceB = fixture.workspaceB
        val subscribe: suspend io.ktor.client.plugins.websocket.DefaultClientWebSocketSession.() -> Unit = {
            send(Frame.Text("""{"subscribe":{"workspaces":["$workspaceB"]}}"""))
            assertEquals("""{"feed":{"workspaceId":"$workspaceB"}}""", nextText())
        }
        val revoked = """{"session":"revoked"}"""

        // Signed out from another device (A3, G39).
        val laptop = browser("192.0.2.140")
        signInThroughLogin(laptop, "felix")
        val laptopSession = laptop.sessionId()
        val afterRevoke = socketThrough(laptop, setUp = subscribe) {
            assertEquals(HttpStatusCode.OK, fixture.felix.request(HttpMethod.Delete, "${SyncApi.PREFIX}/sessions/$laptopSession").status)
        }
        assertEquals(listOf(revoked), afterRevoke)
        assertEquals(HttpStatusCode.Unauthorized, laptop.workspaceFeed(workspaceB).status)
        assertTrue("revokedByUser" in laptop.lastBody, laptop.lastBody)

        // A password change signs every other device out.
        val phone = browser("192.0.2.141")
        signInThroughLogin(phone, "felix")
        val afterPassword = socketThrough(phone, setUp = subscribe) {
            fixture.felix.get("/account/password")
            val changed = fixture.felix.post("/account/password", mapOf("current" to GOOD_PASSWORD, "password" to "$GOOD_PASSWORD-new", "confirm" to "$GOOD_PASSWORD-new"))
            assertTrue(changed.status.value < 400, fixture.felix.lastBody)
        }
        assertEquals(listOf(revoked), afterPassword)
        assertEquals(HttpStatusCode.Unauthorized, phone.workspaceFeed(workspaceB).status)

        // Expiry is noticed by the socket's own re-check (no revocation event announces it).
        fixture.builder.application.attributes[SyncSocketsKey].sessionRecheckInterval = 100.milliseconds
        val tablet = browser("192.0.2.142")
        signInThroughLogin(tablet, "felix", "$GOOD_PASSWORD-new")
        val afterExpiry = socketThrough(tablet, setUp = subscribe) { fixture.server.clock.advance(8.days) }
        assertEquals(listOf(revoked), afterExpiry)
        assertEquals(HttpStatusCode.Unauthorized, tablet.workspaceFeed(workspaceB).status)
    }

    /**
     * RTC §6 "nothing is authorized once per socket": every `op` (and presence, carets) is checked against the session
     * as it is **now**, like an HTTP push, not only when the socket opened. A revocation nothing in this process
     * announces (the CLI, another process), a message that arrives after the socket was told (queued behind the close),
     * and expiry each refuse the next message: `ack` with `sessionRevoked`, then `{"session":"revoked"}`, and nothing
     * is committed or shown to anyone. The 60 s re-check stays only for sockets that send nothing.
     */
    @Test
    fun everySocketMessageIsAuthorizedAgainstTheSessionAsItIsNow() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val builder = this
        val workspaceB = fixture.workspaceB
        val revoked = """{"session":"revoked"}"""
        val sockets = application.attributes[SyncSocketsKey]
        val presence = application.attributes[io.hiki.server.PresenceRegistryKey]
        suspend fun signedIn(address: String): Browser = browser(address).also { signInThroughLogin(it, "felix") }
        fun opFrame(device: io.hiki.server.TestDevice, title: String) = Frame.Text(
            """{"op":{"workspaceId":"$workspaceB","operations":[""" +
                HikiJson.client.encodeToString(Operation.serializer(), device.operation(io.hiki.server.createPage(title = title))) + "]}}",
        )
        val workspaceA = fixture.workspaceA
        val openPage = fixture.canaryWorkspace.open.value
        fun caretFrame(blockId: String) = Frame.Text(
            """{"presence":{"workspaceId":"$workspaceA","pageId":"$openPage","caret":{"blockId":"$blockId","anchor":{"id":"d@1"},"focus":{"id":"d@1","side":"after"}}}}""",
        )
        suspend fun committed(title: String): Long = fixture.open(workspaceB).service.readState { _, executor ->
            executor.queryBlocking("SELECT COUNT(*) FROM operations WHERE operation_json LIKE ?", listOf(SqlValue.Text("%$title%"))) { it.long(0) }.first()
        }
        suspend fun revokeLikeTheCli(sessionId: String) = fixture.accounts.database.transaction {
            execute("UPDATE sessions SET revoked_at = ?, revoked_reason = ? WHERE id = ?", 1L, "revokedByUser", sessionId)
        }
        suspend fun io.ktor.client.plugins.websocket.DefaultClientWebSocketSession.subscribe() {
            send(Frame.Text("""{"subscribe":{"workspaces":["$workspaceB"]}}"""))
            assertEquals("""{"feed":{"workspaceId":"$workspaceB"}}""", nextText())
        }
        fun List<String>.refusedForTheSession() = any { it.startsWith("{\"ack\"") && "\"sessionRevoked\"" in it } && revoked in this

        // Revoked by the CLI (another process): this process announces nothing, the socket stays open; its next op is refused.
        val desk = signedIn("192.0.2.150")
        val deskSession = desk.sessionId()
        socketAs(desk) {
            val device = io.hiki.server.TestDevice()
            subscribe()
            send(opFrame(device, "SOCKETxBEFOREx_REVOKE"))
            assertTrue(textsWithin(within).any { it.startsWith("{\"ack\"") && "\"accepted\"" in it }, "a valid session's op is accepted")
            revokeLikeTheCli(deskSession)
            send(opFrame(device, "SOCKETxAFTERxCLIxREVOKE"))
            val after = textsWithin(within)
            assertTrue(after.refusedForTheSession(), "$after")
        }
        assertEquals(1, committed("SOCKETxBEFOREx_REVOKE"))
        assertEquals(0, committed("SOCKETxAFTERxCLIxREVOKE"), "never committed for a revoked session")

        // Told to close (the revocation reached the socket), with ops still arriving behind the close: none is acted on,
        // even though the session row is still valid here (only the socket's own "ended" stops them).
        val laptop = signedIn("192.0.2.151")
        val laptopSession = laptop.sessionId()
        socketAs(laptop) {
            val device = io.hiki.server.TestDevice()
            subscribe()
            sockets.revokeSession(laptopSession)
            repeat(5) { runCatching { send(opFrame(device, "SOCKETxQUEUEDxBEHINDxCLOSE")) } }
            val after = textsWithin(within)
            assertTrue(revoked in after && after.none { "\"accepted\"" in it }, "$after")
        }
        assertEquals(0, committed("SOCKETxQUEUEDxBEHINDxCLOSE"))

        // Presence and carets stop too: a revoked session's caret reaches nobody (Maria's, watched by the owner).
        val phone = browser("192.0.2.152").also { signInThroughLogin(it, "maria") }
        val phoneSession = phone.sessionId()
        socketAs(fixture.admin) {
            val observer = this
            builder.socketAs(phone) {
                val revokedTab = this
                for (socket in listOf(observer, revokedTab)) {
                    socket.send(Frame.Text("""{"open":{"workspaceId":"$workspaceA","pageId":"$openPage"}}"""))
                    assertTrue(socket.textsWithin(400.milliseconds).any { "opened" in it })
                }
                revokedTab.send(caretFrame("caret-while-valid"))
                kotlinx.coroutines.delay(200)
                presence.flushCarets()
                presence.flush()
                assertTrue(observer.textsWithin(400.milliseconds).any { "caret-while-valid" in it }, "carets work while valid")
                revokeLikeTheCli(phoneSession)
                revokedTab.send(caretFrame("caret-after-revoke"))
                assertTrue(revoked in revokedTab.textsWithin(within))
                kotlinx.coroutines.delay(200)
                presence.flushCarets()
                presence.flush()
                val seen = observer.textsWithin(400.milliseconds)
                assertTrue(seen.none { "caret-after-revoke" in it }, "$seen")
            }
        }

        // Expiry (last: the clock moves for everyone). The 60 s re-check hasn't run; the next op is refused anyway.
        val tablet = signedIn("192.0.2.153")
        socketAs(tablet) {
            val device = io.hiki.server.TestDevice()
            subscribe()
            fixture.server.clock.advance(8.days)
            send(opFrame(device, "SOCKETxAFTERxEXPIRY"))
            val after = textsWithin(within)
            assertTrue(after.refusedForTheSession(), "$after")
        }
        assertEquals(0, committed("SOCKETxAFTERxEXPIRY"))
    }
}
