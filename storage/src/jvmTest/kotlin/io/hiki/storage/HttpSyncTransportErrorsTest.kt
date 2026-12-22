package io.hiki.storage

import com.sun.net.httpserver.HttpServer
import io.hiki.core.accounts.SessionEndReasons
import io.hiki.core.accounts.SessionEndedBody
import io.hiki.core.model.DeviceId
import io.hiki.core.sync.SyncApi
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * [HttpSyncTransport]'s M8.4b answers against a fake hosted server (the JDK's HTTP server): workspace paths, 401
 * `sessionRevoked` with its reason (told to the token source), 404 → workspace lost, 503 `busy`.
 */
class HttpSyncTransportErrorsTest {
    private class Answer(val status: Int, val body: String, val headers: Map<String, String> = emptyMap())

    private val requests = ArrayList<String>()
    private val authorizations = ArrayList<String?>()
    private var answer = Answer(200, """{"results":[]}""")
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 4).apply {
        createContext("/") { exchange ->
            synchronized(requests) {
                requests += exchange.requestMethod + " " + exchange.requestURI.path
                authorizations += exchange.requestHeaders.getFirst("Authorization")
            }
            exchange.requestBody.readAllBytes()
            val bytes = answer.body.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            answer.headers.forEach { (name, value) -> exchange.responseHeaders.add(name, value) }
            exchange.sendResponseHeaders(answer.status, bytes.size.toLong())
            exchange.responseBody.write(bytes)
            exchange.close()
        }
        start()
    }
    private val baseUrl = "http://127.0.0.1:${server.address.port}"

    /** A token source that records what it was told. */
    private class RecordingTokens : BearerTokenSource {
        val told = ArrayList<Pair<String, SessionEndedBody?>>()

        override suspend fun currentToken(): String = "app-token"

        override suspend fun onUnauthorized(token: String, ended: SessionEndedBody?) {
            told += token to ended
        }
    }

    @AfterTest
    fun stop() {
        server.stop(0)
    }

    @Test
    fun workspacePathsAreUsedAndTheTokenIsInTheHeaderOnly(): Unit = runBlocking {
        val transport = HttpSyncTransport(baseUrl, SyncCredentials.AppSession(RecordingTokens()), workspaceId = "ws-1")
        transport.push(emptyList(), "ws-1")
        assertEquals(listOf("POST ${SyncApi.workspaceOperationsPath("ws-1")}"), requests)
        assertEquals(listOf<String?>("Bearer app-token"), authorizations)
        assertTrue(requests.none { "app-token" in it })
    }

    @Test
    fun sessionRevokedCarriesItsReasonAndIsToldToTheTokenSource(): Unit = runBlocking {
        answer = Answer(401, """{"error":"sessionRevoked","reason":"revokedByUser","endedAt":42,"endedByDevice":"Firefox on Linux"}""")
        val tokens = RecordingTokens()
        val transport = HttpSyncTransport(baseUrl, SyncCredentials.AppSession(tokens), workspaceId = "ws-1")
        val ended = assertFailsWith<SyncTransportException.SessionEnded> {
            transport.feed(null, DeviceId.generate(), "ws-1") {}
        }
        assertEquals(SessionEndReasons.REVOKED_BY_USER, ended.reason)
        assertEquals(42L, ended.endedAt)
        assertEquals("Firefox on Linux", ended.endedByDevice)
        assertEquals("app-token", tokens.told.single().first)
        assertEquals(SessionEndReasons.REVOKED_BY_USER, tokens.told.single().second?.reason)
    }

    @Test
    fun aBare401OfALocalTokenStaysUnauthorized(): Unit = runBlocking {
        answer = Answer(401, """{"error":"unauthorized"}""")
        val transport = HttpSyncTransport(baseUrl, SyncCredentials.Bearer("local-token"))
        assertFailsWith<SyncTransportException.Unauthorized> { transport.push(emptyList(), null) }
    }

    @Test
    fun notFoundOnAWorkspacePathIsTheWorkspaceLost(): Unit = runBlocking {
        answer = Answer(404, """{"error":"notFound"}""")
        val transport = HttpSyncTransport(baseUrl, SyncCredentials.AppSession(RecordingTokens()), workspaceId = "ws-gone")
        val lost = assertFailsWith<SyncTransportException.WorkspaceNotFound> { transport.feed(null, DeviceId.generate(), "ws-gone") {} }
        assertEquals("ws-gone", lost.workspaceId)
    }

    /** The production bug of 2026-11-23: a 404 on the single-workspace paths was "Offline · …404", retried forever. */
    @Test
    fun notFoundOnTheSingleWorkspacePathsIsNeverOffline(): Unit = runBlocking {
        answer = Answer(404, """{"error":"notFound"}""")
        val transport = HttpSyncTransport(baseUrl, SyncCredentials.BrowserSession())
        assertFailsWith<SyncTransportException.SyncPathNotFound> { transport.feed(null, DeviceId.generate(), null) {} }
        assertFailsWith<SyncTransportException.SyncPathNotFound> { transport.push(emptyList(), null) }
    }

    @Test
    fun busyIsRetryable(): Unit = runBlocking {
        answer = Answer(503, """{"error":"busy"}""")
        val transport = HttpSyncTransport(baseUrl, SyncCredentials.AppSession(RecordingTokens()), workspaceId = "ws-1")
        assertFailsWith<SyncTransportException.Busy> { transport.push(emptyList(), "ws-1") }
    }

    @Test
    fun rateLimitedCarriesTheServersRetryAfter(): Unit = runBlocking {
        val transport = HttpSyncTransport(baseUrl, SyncCredentials.AppSession(RecordingTokens()), workspaceId = "ws-1")
        answer = Answer(429, """{"error":"rateLimited"}""", mapOf("Retry-After" to "7"))
        assertEquals(7.seconds, assertFailsWith<SyncTransportException.RateLimited> { transport.push(emptyList(), "ws-1") }.retryAfter)
        assertEquals(7.seconds, assertFailsWith<SyncTransportException.RateLimited> { transport.feed("c", DeviceId.generate(), "ws-1") {} }.retryAfter)
        // Missing or absurd: half a minute, at most an hour.
        answer = Answer(429, """{"error":"rateLimited"}""")
        assertEquals(30.seconds, assertFailsWith<SyncTransportException.RateLimited> { transport.push(emptyList(), "ws-1") }.retryAfter)
        answer = Answer(429, """{"error":"rateLimited"}""", mapOf("Retry-After" to "99999999"))
        assertEquals(1.hours, assertFailsWith<SyncTransportException.RateLimited> { transport.push(emptyList(), "ws-1") }.retryAfter)
    }

    @Test
    fun quotaExceededIsItsOwnRefusal(): Unit = runBlocking {
        val transport = HttpSyncTransport(baseUrl, SyncCredentials.AppSession(RecordingTokens()), workspaceId = "ws-1")
        answer = Answer(413, """{"error":"quotaExceeded"}""")
        assertFailsWith<SyncTransportException.QuotaExceeded> { transport.push(emptyList(), "ws-1") }
        // Another 413 (the body limit) stays a protocol error.
        answer = Answer(413, """{"error":"tooLarge"}""")
        assertFailsWith<SyncTransportException.Protocol> { transport.push(emptyList(), "ws-1") }
    }
}
