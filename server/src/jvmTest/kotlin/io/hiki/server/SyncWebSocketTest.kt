package io.hiki.server

import io.hiki.core.model.PageId
import io.hiki.core.sync.SyncApi
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.forms.submitForm
import io.ktor.http.parameters
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.server.testing.testApplication
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** JVM only: Ktor's test engine doesn't support WebSockets on Kotlin/Native (covered by the native smoke test). */
class SyncWebSocketTest {
    @Test
    fun webSocketIsNotifiedAfterPush() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val client = testClient(server)
        client.webSocket(SyncApi.SYNC_SOCKET_PATH) {
            assertTrue((incoming.receive() as Frame.Text).readText().startsWith("""{"feed":{"workspaceId":"""), "a nudge without a sequence (A18)")
            client.push(TestDevice().operation(createPage(PageId.generate())))
            assertTrue((incoming.receive() as Frame.Text).readText().startsWith("""{"feed":{"workspaceId":"""), "a nudge without a sequence (A18)")
        }
    }

    @Test
    fun webSocketAuthenticatesWithAFirstMessageInsteadOfAHeader() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        testClient(null).webSocket(SyncApi.SYNC_SOCKET_PATH) {
            send(Frame.Text("""{"token":"${server.token}"}"""))
            assertTrue((incoming.receive() as Frame.Text).readText().startsWith("""{"feed":{"workspaceId":"""), "a nudge without a sequence (A18)")
        }
    }

    @Test
    fun webSocketWithoutValidCredentialsIsClosed() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        testClient(null).webSocket(SyncApi.SYNC_SOCKET_PATH) {
            send(Frame.Text("""{"token":"wrong"}"""))
            assertEquals(null, incoming.receiveCatching().getOrNull(), "nothing is sent")
            assertEquals(CloseReason.Codes.VIOLATED_POLICY.code, closeReason.await()?.code)
        }
        // A token in the URL is never read.
        testClient(null).webSocket(SyncApi.SYNC_SOCKET_PATH + "?token=${server.token}") {
            send(Frame.Text("""{"hello":1}"""))
            assertEquals(null, incoming.receiveCatching().getOrNull(), "nothing is sent")
            assertEquals(CloseReason.Codes.VIOLATED_POLICY.code, closeReason.await()?.code)
        }
    }

    @Test
    fun webSocketUpgradeFromAForeignOriginIsForbidden() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        assertFailsWith<Exception> {
            testClient(server).webSocketSession(SyncApi.SYNC_SOCKET_PATH) { header(HttpHeaders.Origin, "https://evil.example") }
        }
        // The same client with our own origin connects (the guard is what refused the first one).
        testClient(server).webSocket(SyncApi.SYNC_SOCKET_PATH, { header(HttpHeaders.Origin, "http://localhost:$DEFAULT_PORT") }) {
            assertTrue((incoming.receive() as Frame.Text).readText().startsWith("""{"feed":{"workspaceId":"""), "a nudge without a sequence (A18)")
        }
    }

    @Test
    fun webSocketAuthenticatesWithTheSessionCookie() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val login = testClient(null).submitLogin(server.token)
        val sessionCookie = login.headers[HttpHeaders.SetCookie]!!.substringBefore(";")
        val browser = testClient(null) {
            header(HttpHeaders.Cookie, sessionCookie)
            header(HttpHeaders.Origin, "http://localhost:$DEFAULT_PORT")
        }
        browser.webSocket(SyncApi.SYNC_SOCKET_PATH) {
            assertTrue((incoming.receive() as Frame.Text).readText().startsWith("""{"feed":{"workspaceId":"""), "a nudge without a sequence (A18)")
        }
    }

    @Test
    fun tokenFileIsPrivateToTheOwner() {
        val server = TestServer()
        val directory = Paths.get(server.config.dataDirectory)
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(directory.resolve(TOKEN_FILE_NAME))))
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(directory)))
    }

    private suspend fun HttpClient.submitLogin(token: String) =
        submitForm("/login", parameters { append("token", token) }) {
            header(HttpHeaders.Origin, "http://localhost:$DEFAULT_PORT")
        }
}
