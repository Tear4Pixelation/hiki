package io.hiki.server

import io.hiki.core.access.AccessCommand
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.Subject
import io.hiki.core.access.UserId
import io.hiki.core.files.FileApi
import io.hiki.core.files.FileIds
import io.hiki.core.markdown.FileLinkSyntax
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.sync.SocketLimits
import io.hiki.core.sync.SyncApi
import io.hiki.server.access.nextText
import io.hiki.server.access.textsWithin
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.delete
import io.ktor.client.request.header
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * The multiplexed socket's page subscriptions and limits (A27), on a local-mode server where the TEMPORARY debug header
 * lets one token act as a guest: authorized ≥ View when opened, re-checked on every access change, at most 8, and the
 * message rules.
 */
class MultiplexedSocketTest {
    @Test
    fun pageSubscriptionsFollowAccessAndAreCapped() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val client = testClient(server)
        startApplication()
        val service = application.attributes[SyncServiceKey]
        val workspaceId = service.workspaceId
        val pages = (1..10).map { PageId.generate() }
        val owner = TestDevice()
        client.push(*pages.mapIndexed { index, pageId -> owner.operation(createPage(pageId, "Page $index", key = "a$index")) }.toTypedArray())
        val guest = "u:guest"
        for (pageId in pages.take(9)) service.applyAccessCommand(LOCAL_OWNER_PRINCIPAL, AccessCommand.SetEntry(pageId, Subject.User(UserId("guest")), AccessLevel.Edit))

        client.webSocket(SyncApi.SYNC_SOCKET_PATH, { header(DEBUG_PRINCIPAL_HEADER, guest) }) {
            assertEquals("""{"feed":{"workspaceId":"$workspaceId"}}""", nextText(), "local mode subscribes its one workspace")
            // The tenth page isn't shared with the guest: it reads like a page that doesn't exist.
            send(Frame.Text("""{"open":{"workspaceId":"$workspaceId","pageId":"${pages[9].value}"}}"""))
            assertEquals("""{"access":{"workspaceId":"$workspaceId","pageId":"${pages[9].value}","status":"lost"}}""", nextText())
            for (pageId in pages.take(SocketLimits.MAX_OPEN_PAGES)) {
                send(Frame.Text("""{"open":{"workspaceId":"$workspaceId","pageId":"${pageId.value}"}}"""))
                assertEquals("""{"opened":{"workspaceId":"$workspaceId","pageId":"${pageId.value}"}}""", nextText())
            }
            send(Frame.Text("""{"open":{"workspaceId":"$workspaceId","pageId":"${pages[8].value}"}}"""))
            assertEquals("""{"error":"tooManyOpenPages"}""", nextText(), "at most 8 per socket")
            send(Frame.Text("""{"close":{"workspaceId":"$workspaceId","pageId":"${pages[7].value}"}}"""))
            send(Frame.Text("""{"open":{"workspaceId":"$workspaceId","pageId":"${pages[8].value}"}}"""))
            assertEquals("""{"opened":{"workspaceId":"$workspaceId","pageId":"${pages[8].value}"}}""", nextText())

            // A lowered level is "changed"; a revoke is "lost" at once, then the feed nudge.
            service.applyAccessCommand(LOCAL_OWNER_PRINCIPAL, AccessCommand.SetEntry(pages[0], Subject.User(UserId("guest")), AccessLevel.View))
            val afterLowering = textsWithin(500.milliseconds)
            assertTrue("""{"access":{"workspaceId":"$workspaceId","pageId":"${pages[0].value}","status":"changed"}}""" in afterLowering, "$afterLowering")
            service.applyAccessCommand(LOCAL_OWNER_PRINCIPAL, AccessCommand.SetEntry(pages[1], Subject.User(UserId("guest")), null))
            val afterRevoke = textsWithin(500.milliseconds)
            assertTrue("""{"access":{"workspaceId":"$workspaceId","pageId":"${pages[1].value}","status":"lost"}}""" in afterRevoke, "$afterRevoke")
            // The dropped subscription is gone: reopening reads as not visible, and the slot is free again.
            send(Frame.Text("""{"open":{"workspaceId":"$workspaceId","pageId":"${pages[1].value}"}}"""))
            assertEquals("""{"access":{"workspaceId":"$workspaceId","pageId":"${pages[1].value}","status":"lost"}}""", nextText())
            send(Frame.Text("""{"open":{"workspaceId":"$workspaceId","pageId":"${pages[7].value}"}}"""))
            assertEquals("""{"opened":{"workspaceId":"$workspaceId","pageId":"${pages[7].value}"}}""", nextText())
            // Presence for an open page is accepted silently (M8.9's seam); nothing comes back.
            send(Frame.Text("""{"presence":{"workspaceId":"$workspaceId","pageId":"${pages[7].value}"}}"""))
            assertEquals(emptyList(), textsWithin(300.milliseconds))
        }
    }

    /** Files changed (docs/files.md §6): only who sees the renamed or deleted file hears that some file changed. */
    @Test
    fun onlyThoseWhoSeeAFileHearThatFilesChanged() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val client = testClient(server)
        startApplication()
        val service = application.attributes[SyncServiceKey]
        val workspaceId = service.workspaceId
        val owner = TestDevice()
        val (sharedPage, hiddenPage) = List(2) { PageId.generate() }
        val fileIds = listOf(sharedPage, hiddenPage).mapIndexed { index, pageId ->
            client.push(owner.operation(createPage(pageId, "Page $index", key = "a$index")))
            val bytes = "file $index".encodeToByteArray()
            val nonce = FileIds.newNonce()
            val fileId = FileIds.derive(nonce, bytes)
            val upload = client.put(FileApi.filePath(workspaceId, fileId) + "?page=${pageId.value}") {
                header(FileApi.NONCE_HEADER, FileIds.nonceHex(nonce))
                header(FileApi.NAME_HEADER, FileApi.encodeName("file$index.txt"))
                setBody(bytes)
            }
            assertEquals(HttpStatusCode.Created, upload.status)
            client.push(owner.operation(createBlock(BlockId.generate(), pageId, FileLinkSyntax.write(fileId, "file$index.txt"))))
            fileId
        }
        service.applyAccessCommand(LOCAL_OWNER_PRINCIPAL, AccessCommand.SetEntry(sharedPage, Subject.User(UserId("guest")), AccessLevel.View))
        client.webSocket(SyncApi.SYNC_SOCKET_PATH, { header(DEBUG_PRINCIPAL_HEADER, "u:guest") }) {
            assertEquals("""{"feed":{"workspaceId":"$workspaceId"}}""", nextText())
            assertEquals(HttpStatusCode.NoContent, client.delete(FileApi.filePath(workspaceId, fileIds[1])).status)
            assertEquals(emptyList(), textsWithin(300.milliseconds), "a file on a page the guest can't see")
            assertEquals(HttpStatusCode.NoContent, client.delete(FileApi.filePath(workspaceId, fileIds[0])).status)
            assertEquals("""{"files":{"workspaceId":"$workspaceId"}}""", nextText())
        }
    }

    @Test
    fun malformedAndOversizedMessagesAreRefusedAndFloodsClose() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val client = testClient(server)
        client.webSocket(SyncApi.SYNC_SOCKET_PATH) {
            nextText()
            send(Frame.Text("""{"open":{"workspaceId":"a","pageId":"b"},"close":{"workspaceId":"a","pageId":"b"}}"""))
            assertEquals("""{"error":"invalidMessage"}""", nextText(), "exactly one field")
            send(Frame.Text("""{"hello":1}"""))
            assertEquals("""{"error":"invalidMessage"}""", nextText(), "unknown fields are refused")
            val ids = (1..SocketLimits.MAX_SUBSCRIBE_IDS + 1).joinToString(",") { "\"${PageId.generate().value}\"" }
            send(Frame.Text("""{"subscribe":{"workspaces":[$ids]}}"""))
            assertEquals("""{"error":"tooManyWorkspaces"}""", nextText())
            repeat(SocketLimits.MESSAGE_BURST) { send(Frame.Text("""{"subscribe":{"workspaces":[]}}""")) }
            textsWithin(500.milliseconds)
            assertEquals(CloseReason.Codes.VIOLATED_POLICY.code, closeReason.await()?.code, "a flood closes the socket")
        }
    }
}
