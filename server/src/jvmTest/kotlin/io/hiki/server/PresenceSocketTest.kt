package io.hiki.server

import io.hiki.core.access.AccessCommand
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.Subject
import io.hiki.core.access.UserId
import io.hiki.core.model.PageId
import io.hiki.core.sync.SyncApi
import io.hiki.server.access.nextText
import io.hiki.server.access.textsWithin
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.header
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * Presence over the real socket (A28), on a local-mode server where the TEMPORARY debug header lets one token act as
 * several principals: only current viewers get it, a revoke or a block removes a viewer from the others' lists and
 * stops their presence at once, a principal without access never learns who is on the page.
 */
class PresenceSocketTest {
    @Test
    fun presenceGoesOnlyToCurrentViewersAndFollowsAccess() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val client = testClient(server)
        startApplication()
        val service = application.attributes[SyncServiceKey]
        val presence = application.attributes[PresenceRegistryKey]
        val workspaceId = service.workspaceId
        val page = PageId.generate()
        val owner = TestDevice()
        client.push(owner.operation(createPage(page, "Shared", key = "a0")))
        service.applyAccessCommand(LOCAL_OWNER_PRINCIPAL, AccessCommand.SetEntry(page, Subject.User(UserId("guest")), AccessLevel.Edit))
        service.applyAccessCommand(LOCAL_OWNER_PRINCIPAL, AccessCommand.SetEntry(page, Subject.User(UserId("viewer")), AccessLevel.View))

        fun open(pageId: PageId) = Frame.Text("""{"open":{"workspaceId":"$workspaceId","pageId":"${pageId.value}"}}""")
        fun announce(pageId: PageId?) = Frame.Text(
            if (pageId == null) """{"presence":{"workspaceId":"$workspaceId","pageId":null}}""" else """{"presence":{"workspaceId":"$workspaceId","pageId":"${pageId.value}"}}""",
        )
        fun presenceOf(viewers: String) = """{"presence":{"workspaceId":"$workspaceId","pageId":"${page.value}","viewers":[$viewers]}}"""
        fun viewer(id: String) = """{"id":"$id","displayName":"$id","colorIndex":${io.hiki.core.sync.PresenceColors.indexOf(id)}}"""

        suspend fun DefaultClientWebSocketSession.presenceWithin(): List<String> = textsWithin(300.milliseconds).filter { it.startsWith("{\"presence\"") }

        val guestReady = CompletableDeferred<DefaultClientWebSocketSession>()
        val viewerReady = CompletableDeferred<DefaultClientWebSocketSession>()
        val strangerReady = CompletableDeferred<DefaultClientWebSocketSession>()
        val done = CompletableDeferred<Unit>()
        coroutineScope {
            for ((principal, ready) in listOf("u:guest" to guestReady, "u:viewer" to viewerReady, "u:stranger" to strangerReady)) {
                launch {
                    client.webSocket(SyncApi.SYNC_SOCKET_PATH, { header(DEBUG_PRINCIPAL_HEADER, principal) }) {
                        ready.complete(this)
                        done.await()
                    }
                }
            }
            launch {
                client.webSocket(SyncApi.SYNC_SOCKET_PATH) {
                    val guest = guestReady.await()
                    val viewer = viewerReady.await()
                    val stranger = strangerReady.await()
                    for (socket in listOf(this, guest, viewer, stranger)) socket.nextText() // local mode's feed nudge
                    for (socket in listOf(this, guest, viewer)) {
                        socket.send(open(page))
                        assertEquals("""{"opened":{"workspaceId":"$workspaceId","pageId":"${page.value}"}}""", socket.nextText())
                    }
                    // The stranger can't open the page, so its presence is ignored and it never hears about the page.
                    stranger.send(open(page))
                    assertEquals("""{"access":{"workspaceId":"$workspaceId","pageId":"${page.value}","status":"lost"}}""", stranger.nextText())
                    stranger.send(announce(page))

                    // The owner and the guest are on the page; the viewer has it open but hides itself ("Show others" off).
                    send(announce(page))
                    kotlinx.coroutines.delay(50)
                    guest.send(announce(page))
                    viewer.send(announce(null))
                    kotlinx.coroutines.delay(200)
                    presence.flush()
                    assertEquals(listOf(presenceOf(viewer("guest"))), presenceWithin(), "the owner sees the guest")
                    assertEquals(listOf(presenceOf(viewer("local"))), guest.presenceWithin(), "the guest sees the owner")
                    assertEquals(presenceOf(viewer("local") + "," + viewer("guest")), viewer.presenceWithin().last(), "hidden, still sees both (a second-tick flush may have sent the owner alone first)")
                    assertEquals(emptyList(), stranger.presenceWithin())

                    // The guest is blocked: gone from the others' lists; the guest gets `lost` and no presence.
                    service.applyAccessCommand(LOCAL_OWNER_PRINCIPAL, AccessCommand.Block(UserId("guest")))
                    val guestAfterBlock = guest.textsWithin(500.milliseconds)
                    assertTrue(guestAfterBlock.any { "\"lost\"" in it }, "$guestAfterBlock")
                    presence.flush()
                    assertEquals(listOf(presenceOf("")), presenceWithin(), "the owner's list empties")
                    assertEquals(listOf(presenceOf(viewer("local"))), viewer.presenceWithin())
                    assertTrue(guest.presenceWithin().isEmpty(), "the blocked guest hears nothing")
                    // Its presence is now ignored too (no subscription).
                    guest.send(announce(page))
                    kotlinx.coroutines.delay(200)
                    presence.flush()
                    assertEquals(emptyList(), presenceWithin())

                    // The viewer's access is revoked: it stops receiving, and the owner's list stays empty.
                    service.applyAccessCommand(LOCAL_OWNER_PRINCIPAL, AccessCommand.SetEntry(page, Subject.User(UserId("viewer")), null))
                    viewer.textsWithin(500.milliseconds)
                    service.applyAccessCommand(LOCAL_OWNER_PRINCIPAL, AccessCommand.Unblock(UserId("guest")))
                    guest.send(open(page))
                    val reopened = guest.textsWithin(500.milliseconds)
                    assertTrue("""{"opened":{"workspaceId":"$workspaceId","pageId":"${page.value}"}}""" in reopened, "$reopened")
                    guest.send(announce(page))
                    kotlinx.coroutines.delay(200)
                    presence.flush()
                    assertEquals(listOf(presenceOf(viewer("guest"))), presenceWithin(), "unblocked, the guest is back")
                    assertTrue(viewer.presenceWithin().isEmpty(), "the revoked viewer hears nothing")
                    done.complete(Unit)
                }
            }
        }
    }
}
