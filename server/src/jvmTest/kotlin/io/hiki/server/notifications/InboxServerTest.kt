package io.hiki.server.notifications

import io.hiki.core.notifications.InboxApi
import io.hiki.core.notifications.InboxDelta
import io.hiki.core.notifications.NotificationKind
import io.hiki.core.operations.Change
import io.hiki.core.sync.SyncApi
import io.hiki.server.access.HostedCanaryFixture
import io.hiki.server.access.json
import io.hiki.server.access.push
import io.hiki.server.access.socketAs
import io.hiki.server.access.textsWithin
import io.hiki.server.accounts.Browser
import io.hiki.server.TestDevice
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The Inbox on a real hosted server (notifications-api.md §4, §5, §8): sharing a page notifies the person through the
 * workspace file's access (PageShared), their sockets hear `me.inboxChanged`, the routes answer only the user about
 * themselves, and purging the page removes the item.
 */
class InboxServerTest {
    private val json = Json { ignoreUnknownKeys = true }

    private suspend fun Browser.inbox(since: Long = 0, accessHash: String? = null): InboxDelta {
        val path = InboxApi.PATH + "?since=$since" + (accessHash?.let { "&accessHash=$it" } ?: "")
        assertEquals(HttpStatusCode.OK, get(path).status, lastBody)
        return json.decodeFromString(InboxDelta.serializer(), lastBody)
    }

    private suspend fun Browser.share(workspace: String, pageId: io.hiki.core.model.PageId, userId: String, level: String): HttpStatusCode = json(
        HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/$workspace/access/commands",
        """{"commands":[{"kind":"setEntry","pageId":"${pageId.value}","subject":{"kind":"user","id":"$userId"},"level":"$level"}]}""",
    ).status

    private suspend fun ApplicationTestBuilder.socketThrough(
        browser: Browser,
        setUp: suspend DefaultClientWebSocketSession.() -> Unit,
        change: suspend () -> Unit,
    ): List<String> {
        val ready = CompletableDeferred<Unit>()
        val received = CompletableDeferred<List<String>>()
        coroutineScope {
            val socket = async {
                socketAs(browser) {
                    setUp()
                    ready.complete(Unit)
                    received.complete(textsWithin(1.seconds))
                }
            }
            ready.await()
            change()
            withTimeout(10.seconds) { socket.await() }
        }
        return received.await()
    }

    @Test
    fun sharingNotifiesThroughTheSocketAndPurgingRemovesTheItem() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspace = fixture.workspaceB
        val page = fixture.workspaceBPage
        assertTrue(fixture.maria.inbox().items.isEmpty())
        val messages = socketThrough(fixture.maria, setUp = {
            send(Frame.Text("""{"subscribe":{"workspaces":["${fixture.workspaceA}"]}}"""))
            textsWithin(500.milliseconds)
        }) {
            assertEquals(HttpStatusCode.OK, fixture.felix.share(workspace, page, fixture.mariaId.value, "edit"), fixture.felix.lastBody)
        }
        assertTrue(messages.any { it.startsWith("""{"me":{"inboxChanged":""") }, "$messages")

        val delta = fixture.maria.inbox()
        val item = delta.items.single()
        assertEquals(NotificationKind.PageShared.name, item.kind)
        assertEquals("shared:$workspace:${page.value}", item.sourceKey)
        assertEquals("Can edit", item.excerpt)
        assertEquals("Felix", item.actor?.name)
        assertEquals(fixture.workspaceBCanaries.first(), item.pageTitle)
        assertEquals(1, delta.unread)
        // Felix (the actor) hears nothing; an agent's or a link's session gets the generic 404 (not tested here: no route for them).
        assertTrue(fixture.felix.inbox().items.isEmpty())

        // State changes answer the version and are idempotent.
        assertEquals(HttpStatusCode.OK, fixture.maria.json(HttpMethod.Post, InboxApi.ARCHIVE_PATH, """{"ids":["${item.id}"]}""").status, fixture.maria.lastBody)
        assertEquals(HttpStatusCode.OK, fixture.maria.json(HttpMethod.Post, InboxApi.ARCHIVE_PATH, """{"ids":["${item.id}"]}""").status)
        val archived = fixture.maria.inbox(delta.version, delta.accessHash)
        assertTrue(archived.items.single().archivedAt != null && !archived.full, "$archived")
        assertTrue(fixture.maria.post(InboxApi.READ_PATH, mapOf("ids" to item.id), csrf = null).status.value >= 400, "a form never reaches the inbox")
        assertEquals(HttpStatusCode.OK, fixture.maria.get(InboxApi.QUERY_PATH + "?archived&q=can+EDIT").status, fixture.maria.lastBody)
        assertTrue(item.id in fixture.maria.lastBody)
        assertEquals(HttpStatusCode.NoContent, fixture.maria.json(HttpMethod.Post, InboxApi.FOLLOWS_PATH, """{"workspaceId":"$workspace","pageId":"${page.value}","state":"follow"}""").status)
        assertEquals(HttpStatusCode.BadRequest, fixture.maria.json(HttpMethod.Post, InboxApi.FOLLOWS_PATH, """{"workspaceId":"$workspace","pageId":"${page.value}","state":"loud"}""").status)

        // Trash: hidden, not retracted. Purge: gone for good.
        val device = TestDevice()
        assertEquals(HttpStatusCode.OK, fixture.felix.push(workspace, device, Change.PageDelete(page)).status, fixture.felix.lastBody)
        assertTrue(fixture.maria.inbox().items.isEmpty())
        assertEquals(1L, fixture.accounts.database.transaction { count("SELECT COUNT(*) FROM notifications WHERE page_id = ?", page.value) })
        assertEquals(HttpStatusCode.OK, fixture.felix.push(workspace, device, Change.PagePurge(page)).status, fixture.felix.lastBody)
        withTimeout(5.seconds) {
            while (fixture.accounts.database.transaction { count("SELECT COUNT(*) FROM notifications WHERE page_id = ?", page.value) } > 0) delay(20)
        }
        assertEquals(0L, fixture.accounts.database.transaction { count("SELECT COUNT(*) FROM page_follows WHERE page_id = ?", page.value) })
    }
}
