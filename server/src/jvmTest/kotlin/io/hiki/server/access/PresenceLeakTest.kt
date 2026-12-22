package io.hiki.server.access

import io.hiki.core.model.PageId
import io.hiki.core.sync.SocketServerMessage
import io.hiki.core.sync.SyncApi
import io.hiki.server.PresenceRegistryKey
import io.hiki.server.accounts.browser
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * Presence on a hosted server (A28, proposal (53)) with a real anonymous link session: the guest appears as
 * "Visitor" with an opaque id (never the link's or the session's id), sees the owner on the page the link shares,
 * never learns who is on a page outside the link, and disappears from the owner's list when the link is revoked.
 */
class PresenceLeakTest {
    @Test
    fun aLinkGuestSeesAndIsSeenOnlyOnItsPagesAndRevocationRemovesIt() = testApplication {
        val builder = this
        val fixture = HostedCanaryFixture.build(this)
        val presence = application.attributes[PresenceRegistryKey]
        val workspaceId = fixture.workspaceA
        val shared = fixture.canaryWorkspace.shared
        val hidden = fixture.canaryWorkspace.hidden
        val response = fixture.admin.json(
            HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/$workspaceId/links",
            """{"target":{"kind":"page","id":"${shared.value}"},"audience":"anyone","level":"view"}""",
        )
        assertEquals(HttpStatusCode.Created, response.status, fixture.admin.lastBody)
        val body = Json.parseToJsonElement(fixture.admin.lastBody).jsonObject
        val linkId = body["link"]!!.jsonObject["linkId"]!!.jsonPrimitive.content
        val token = body["url"]!!.jsonPrimitive.content.substringAfterLast("/s/")
        val visitor = browser("198.51.100.7")
        assertEquals(HttpStatusCode.SeeOther, visitor.get("/s/$token").status, visitor.lastBody)
        val sessionCookies = visitor.cookies.values.toList()

        fun open(pageId: PageId) = Frame.Text("""{"open":{"workspaceId":"$workspaceId","pageId":"${pageId.value}"}}""")
        fun announce(pageId: PageId) = Frame.Text("""{"presence":{"workspaceId":"$workspaceId","pageId":"${pageId.value}"}}""")
        suspend fun DefaultClientWebSocketSession.presenceMessages() =
            textsWithin(400.milliseconds).filter { it.startsWith("{\"presence\"") }.map { Json.decodeFromString(SocketServerMessage.serializer(), it).presence!! }

        socketAs(fixture.admin) {
            val owner = this
            builder.socketAs(visitor) {
                val guest = this
                owner.send(open(shared))
                owner.send(open(hidden))
                guest.send(open(shared))
                assertTrue(guest.textsWithin(400.milliseconds).any { "opened" in it })
                // A page outside the link reads as missing, and the guest's presence for it is ignored.
                guest.send(open(hidden))
                assertTrue(guest.textsWithin(400.milliseconds).any { "\"lost\"" in it })
                guest.send(announce(hidden))
                owner.textsWithin(300.milliseconds)

                owner.send(announce(shared))
                guest.send(announce(shared))
                kotlinx.coroutines.delay(300)
                presence.flush()
                val ownerSees = owner.presenceMessages()
                assertEquals(1, ownerSees.size, "$ownerSees")
                val guestViewer = ownerSees.single().viewers.single()
                assertTrue(guestViewer.guest)
                assertEquals("Visitor", guestViewer.displayName)
                assertTrue(linkId !in guestViewer.id && sessionCookies.none { guestViewer.id in it }, "an opaque id: ${guestViewer.id}")
                val guestSees = guest.presenceMessages()
                assertEquals(listOf(shared.value), guestSees.map { it.pageId })
                assertEquals(listOf(fixture.adminId.value), guestSees.single().viewers.map { it.id })
                assertTrue(guestSees.single().viewers.none { it.guest })

                // The owner moves to the page outside the link: the guest's list empties; it never hears about `hidden`.
                owner.send(announce(hidden))
                kotlinx.coroutines.delay(200)
                presence.flush()
                val afterMove = guest.presenceMessages()
                assertEquals(listOf(shared.value), afterMove.map { it.pageId })
                assertEquals(emptyList(), afterMove.single().viewers)
                owner.send(announce(shared))
                kotlinx.coroutines.delay(200)
                presence.flush()
                assertEquals(1, guest.presenceMessages().single().viewers.size)

                // Revoked: the guest's socket closes, and it leaves the owner's list.
                assertEquals(HttpStatusCode.OK, fixture.admin.request(HttpMethod.Delete, "${SyncApi.WORKSPACE_PREFIX}/$workspaceId/links/$linkId").status, fixture.admin.lastBody)
                val guestAfterRevoke = guest.textsWithin(1_000.milliseconds)
                assertTrue(guestAfterRevoke.none { it.startsWith("{\"presence\"") }, "$guestAfterRevoke")
                presence.flush()
                val ownerAfterRevoke = owner.presenceMessages()
                assertEquals(listOf(emptyList()), ownerAfterRevoke.map { it.viewers }, "$ownerAfterRevoke")
            }
        }
    }

    /**
     * RTC R4: carets follow presence's gate on a hosted server. The guest's caret reaches the owner under the guest's
     * opaque id; the owner's caret on a page outside the link never reaches the guest (nor its block ids); revoking the
     * link removes the guest's caret from the owner's page.
     */
    @Test
    fun caretsReachOnlyViewersOfThePageAndRevocationRemovesThem() = testApplication {
        val builder = this
        val fixture = HostedCanaryFixture.build(this)
        val presence = application.attributes[PresenceRegistryKey]
        val workspaceId = fixture.workspaceA
        val shared = fixture.canaryWorkspace.shared
        val hidden = fixture.canaryWorkspace.hidden
        val response = fixture.admin.json(
            HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/$workspaceId/links",
            """{"target":{"kind":"page","id":"${shared.value}"},"audience":"anyone","level":"view"}""",
        )
        assertEquals(HttpStatusCode.Created, response.status, fixture.admin.lastBody)
        val body = Json.parseToJsonElement(fixture.admin.lastBody).jsonObject
        val linkId = body["link"]!!.jsonObject["linkId"]!!.jsonPrimitive.content
        val token = body["url"]!!.jsonPrimitive.content.substringAfterLast("/s/")
        val visitor = browser("198.51.100.8")
        assertEquals(HttpStatusCode.SeeOther, visitor.get("/s/$token").status, visitor.lastBody)

        fun open(pageId: PageId) = Frame.Text("""{"open":{"workspaceId":"$workspaceId","pageId":"${pageId.value}"}}""")
        fun caretOn(pageId: PageId, blockId: String, clock: Int) = Frame.Text(
            """{"presence":{"workspaceId":"$workspaceId","pageId":"${pageId.value}","caret":{"blockId":"$blockId","anchor":{"id":"d@$clock"},"focus":{"id":"d@$clock","side":"after"}}}}""",
        )
        suspend fun DefaultClientWebSocketSession.caretMessages() =
            textsWithin(400.milliseconds).filter { it.startsWith("{\"carets\"") }.map { Json.decodeFromString(SocketServerMessage.serializer(), it).carets!! }

        socketAs(fixture.admin) {
            val owner = this
            builder.socketAs(visitor) {
                val guest = this
                owner.send(open(shared))
                owner.send(open(hidden))
                guest.send(open(shared))
                assertTrue(guest.textsWithin(400.milliseconds).any { "opened" in it })
                owner.textsWithin(300.milliseconds)

                // The owner's caret is on the page outside the link: nothing reaches the guest, not even the block id.
                owner.send(caretOn(hidden, "secret-block", 1))
                guest.send(caretOn(shared, "shared-block", 2))
                kotlinx.coroutines.delay(300)
                presence.flushCarets()
                presence.flush()
                val guestSees = guest.textsWithin(400.milliseconds)
                assertTrue(guestSees.none { "secret-block" in it }, "$guestSees")
                val ownerSees = owner.caretMessages().lastOrNull { it.pageId == shared.value }
                val guestCaret = ownerSees?.carets?.single()
                assertEquals("shared-block", guestCaret?.blockId, "$ownerSees")
                assertTrue(linkId !in guestCaret!!.viewerId && linkId !in guestCaret.sessionId, "opaque ids")

                // The owner moves to the shared page: the guest gets the owner's caret.
                owner.send(caretOn(shared, "shared-block", 3))
                kotlinx.coroutines.delay(200)
                presence.flushCarets()
                assertEquals(listOf(fixture.adminId.value), guest.caretMessages().last().carets.map { it.viewerId })

                // Revoked: the guest's caret leaves the owner's page, and the guest hears no more carets.
                assertEquals(HttpStatusCode.OK, fixture.admin.request(HttpMethod.Delete, "${SyncApi.WORKSPACE_PREFIX}/$workspaceId/links/$linkId").status, fixture.admin.lastBody)
                val guestAfterRevoke = guest.textsWithin(1_000.milliseconds)
                presence.flush()
                assertTrue(guestAfterRevoke.none { it.startsWith("{\"carets\"") }, "$guestAfterRevoke")
                assertEquals(listOf(emptyList()), owner.caretMessages().filter { it.pageId == shared.value }.map { it.carets }, "the guest's caret is gone")
            }
        }
    }
}
