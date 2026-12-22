package io.hiki.server.security

import io.hiki.core.operations.HikiJson
import io.hiki.core.sync.FeedLine
import io.hiki.core.sync.SyncApi
import io.hiki.core.sync.SyncErrors
import io.hiki.server.DosLimitsKey
import io.hiki.server.FullFeedGate
import io.hiki.server.ServerLimits
import io.hiki.server.accounts.AttemptLimiter
import io.hiki.server.accounts.Browser
import io.hiki.server.accounts.HostedServer
import io.hiki.server.accounts.TestClock
import io.hiki.server.accounts.browser
import io.hiki.server.accounts.firstAdminThroughSetup
import io.hiki.server.isAccessCommand
import io.hiki.server.workspaces.ME_SEEN_PATH
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * A35's DoS limits (deploy.md D2), on JVM and linuxX64: the token buckets, the full-diff gate, the configuration, and
 * the routes' 429 `rateLimited` with `Retry-After` and a constant body.
 */
class DosLimitsTest {
    private val device = "01933b6e-0000-7000-8000-0000000000d1"

    private fun hostedTest(limits: ServerLimits, body: suspend ApplicationTestBuilder.(HostedServer, Browser, String) -> Unit) = testApplication {
        val server = HostedServer(limits = limits)
        server.install(this)
        startApplication()
        val admin = browser()
        firstAdminThroughSetup(server, admin)
        assertEquals(HttpStatusCode.OK, admin.request(HttpMethod.Get, SyncApi.WORKSPACES_PATH).status, admin.lastBody)
        val workspaceId = Json.parseToJsonElement(admin.lastBody).jsonObject["workspaces"]!!.jsonArray.first().jsonObject["id"]!!.jsonPrimitive.content
        body(server, admin, workspaceId)
    }

    private suspend fun Browser.push(workspaceId: String): HttpResponse = request(HttpMethod.Post, SyncApi.workspaceOperationsPath(workspaceId)) {
        contentType(ContentType.Application.Json)
        setBody("""{"operations":[]}""")
    }

    private suspend fun Browser.feed(workspaceId: String, cursor: String?): HttpResponse =
        request(HttpMethod.Get, SyncApi.workspaceFeedPath(workspaceId) + (cursor?.let { "?${SyncApi.CURSOR_PARAMETER}=$it" } ?: "")) {
            headers.append(SyncApi.DEVICE_HEADER, device)
        }

    private fun cursorOf(body: String): String =
        assertNotNull(body.lines().filter { it.isNotBlank() }.map { HikiJson.client.decodeFromString(FeedLine.serializer(), it) }.last().end?.cursor, body)

    private fun assertRateLimited(response: HttpResponse, body: String) {
        assertEquals(HttpStatusCode.TooManyRequests, response.status, body)
        assertTrue((response.headers[HttpHeaders.RetryAfter]?.toLongOrNull() ?: 0) >= 1, "Retry-After: ${response.headers[HttpHeaders.RetryAfter]}")
        // Constant: nothing about the workspace, its size or other callers.
        val fields = Json.parseToJsonElement(body).jsonObject
        assertEquals(SyncErrors.RATE_LIMITED, fields["error"]?.jsonPrimitive?.content)
        assertEquals(setOf("error", "serverOpsVersion"), fields.keys, body)
    }

    // ---- Units ----

    @Test
    fun aPushTakesOneTokenPerOperation() = runBlocking<Unit> {
        val clock = TestClock()
        val limiter = AttemptLimiter(clock, listOf(600 to 1.minutes))
        repeat(6) { assertNull(limiter.tryAcquire("s:one", 100), "push ${it + 1} of 100 fits") }
        val wait = assertNotNull(limiter.tryAcquire("s:one", 100), "the 7th hundred is over 600 a minute")
        assertEquals(10.seconds, wait, "100 operations refill in 10 s")
        assertNull(limiter.tryAcquire("s:other", 100), "buckets are per session")
        clock.advance(10.seconds)
        assertNull(limiter.tryAcquire("s:one", 100))
        // An operation count above the capacity counts as the capacity (it fits once the bucket is full).
        val small = AttemptLimiter(clock, listOf(5 to 1.minutes))
        assertNull(small.tryAcquire("k", 50))
        assertNotNull(small.tryAcquire("k", 1))
    }

    @Test
    fun limitsAreReadFromTheEnvironment() {
        val environment = mapOf(
            "HIKI_LIMIT_PUSH_OPERATIONS_PER_MINUTE" to "1200",
            "HIKI_LIMIT_FULL_FEEDS" to "8",
            "HIKI_LIMIT_FULL_FEEDS_PER_SESSION" to "0",
            "HIKI_LIMIT_INCREMENTAL_FEEDS_PER_MINUTE" to "nonsense",
            "HIKI_LIMIT_ACCESS_COMMANDS_PER_MINUTE" to "-3",
            "HIKI_WORKSPACE_QUOTA_MB" to "250",
            "HIKI_LIMIT_FEED_QUEUE_SECONDS" to "5",
        )
        val limits = ServerLimits.fromEnvironment { environment[it] }
        assertEquals(ServerLimits(1200, 0, 8, 60, 120, 250_000_000, 5.seconds), limits)
        assertEquals(ServerLimits(), ServerLimits.fromEnvironment { null }, "defaults: A35's numbers")
        assertEquals(ServerLimits(600, 1, 4, 60, 120, 1_000_000_000), ServerLimits())
        // HIKI_STORAGE_LIMITS: on by default; off turns quotas off until an admin flips the switch; nonsense keeps on.
        assertTrue(ServerLimits().storageLimitsOn)
        assertFalse(ServerLimits.fromEnvironment { if (it == "HIKI_STORAGE_LIMITS") "off" else null }.storageLimitsOn)
        assertFalse(ServerLimits.fromEnvironment { if (it == "HIKI_STORAGE_LIMITS") " FALSE " else null }.storageLimitsOn)
        assertTrue(ServerLimits.fromEnvironment { if (it == "HIKI_STORAGE_LIMITS") "on" else null }.storageLimitsOn)
        assertTrue(ServerLimits.fromEnvironment { if (it == "HIKI_STORAGE_LIMITS") "sometimes" else null }.storageLimitsOn)
    }

    @Test
    fun fullDiffsWaitInLineAndGiveUpAfterTheQueueWait() = runBlocking<Unit> {
        val gate = FullFeedGate(perSession = 1, serverWide = 2, queueWait = 200.milliseconds)
        val first = assertNotNull(gate.enter("s:a"))
        assertNull(gate.enter("s:a"), "one full diff per session")
        val second = assertNotNull(gate.enter("s:b"))
        assertEquals(2, gate.running)
        assertNull(gate.enter("s:c"), "two server-wide")
        // A waiting caller gets the turn once one ends.
        coroutineScope {
            val waiting = async { gate.enter("s:c") }
            yield()
            first.release()
            first.release()
            assertNotNull(waiting.await()).release()
        }
        second.release()
        assertEquals(0, gate.running)
        assertEquals(0, gate.trackedSessions(), "no session bookkeeping is left behind")
        val unlimited = FullFeedGate(perSession = 0, serverWide = 0, queueWait = 1.milliseconds)
        repeat(10) { assertNotNull(unlimited.enter("s:a")) }
    }

    @Test
    fun accessCommandsAreTheJsonApisWritesExceptPushesAndIcons() {
        assertTrue(isAccessCommand(HttpMethod.Post, "/api/v1/w/x/access/commands"))
        assertTrue(isAccessCommand(HttpMethod.Delete, "/api/v1/w/x/members/y"))
        assertTrue(isAccessCommand(HttpMethod.Put, "/api/v1/me/hidden/workspaces/x"))
        assertFalse(isAccessCommand(HttpMethod.Get, "/api/v1/w/x/members"))
        assertFalse(isAccessCommand(HttpMethod.Post, "/api/v1/w/x/operations"))
        assertFalse(isAccessCommand(HttpMethod.Put, "/api/v1/w/x/icon"))
        assertFalse(isAccessCommand(HttpMethod.Post, "/admin/settings"), "the admin panel's forms are not the JSON API")
    }

    // ---- Routes ----

    @Test
    fun pushesOverTheSessionsBucketAre429WithRetryAfter() = hostedTest(ServerLimits(pushOperationsPerMinute = 2)) { server, admin, workspaceId ->
        repeat(2) { assertEquals(HttpStatusCode.OK, admin.push(workspaceId).status, admin.lastBody) }
        assertRateLimited(admin.push(workspaceId), admin.lastBody)
        server.clock.advance(1.minutes)
        assertEquals(HttpStatusCode.OK, admin.push(workspaceId).status, "the bucket refilled")
        // A workspace the caller can't see is 404 before any bucket is looked at.
        admin.request(HttpMethod.Post, SyncApi.workspaceOperationsPath("01933b6e-0000-7000-8000-00000000dead")) {
            contentType(ContentType.Application.Json)
            setBody("""{"operations":[]}""")
        }.let { assertEquals(HttpStatusCode.NotFound, it.status) }
    }

    @Test
    fun incrementalFeedsAreLimitedPerReplicaAndFullDiffsEndTheirTurn() =
        hostedTest(ServerLimits(incrementalFeedsPerMinute = 2, fullFeedsPerSession = 1, fullFeedsServerWide = 1)) { server, admin, workspaceId ->
            // Full diffs one after another: each ends its turn (one per session, one server-wide).
            repeat(3) { assertEquals(HttpStatusCode.OK, admin.feed(workspaceId, cursor = null).status, admin.lastBody) }
            val limits = application.attributes[DosLimitsKey]
            assertEquals(0, limits.fullFeeds.running)
            var cursor = cursorOf(admin.lastBody)
            repeat(2) {
                assertEquals(HttpStatusCode.OK, admin.feed(workspaceId, cursor).status, admin.lastBody)
                cursor = cursorOf(admin.lastBody)
            }
            assertRateLimited(admin.feed(workspaceId, cursor), admin.lastBody)
            // A tampered cursor is a full diff (its own gate), not a way around the replica's bucket.
            assertEquals(HttpStatusCode.OK, admin.feed(workspaceId, "AAAA").status, admin.lastBody)
            server.clock.advance(1.minutes)
            assertEquals(HttpStatusCode.OK, admin.feed(workspaceId, cursor).status, admin.lastBody)
        }

    @Test
    fun aFullDiffWithoutATurnIs429() = hostedTest(ServerLimits(fullFeedsServerWide = 1, fullFeedQueueWait = 50.milliseconds)) { _, admin, workspaceId ->
        val gate = application.attributes[DosLimitsKey].fullFeeds
        val held = assertNotNull(gate.enter("s:someone-else"))
        assertRateLimited(admin.feed(workspaceId, cursor = null), admin.lastBody)
        held.release()
        assertEquals(HttpStatusCode.OK, admin.feed(workspaceId, cursor = null).status, admin.lastBody)
    }

    @Test
    fun accessCommandsArePerUserAndReadsStayFree() = hostedTest(ServerLimits(accessCommandsPerMinute = 2)) { server, admin, workspaceId ->
        suspend fun markSeen() = admin.request(HttpMethod.Post, "$ME_SEEN_PATH/workspaces/$workspaceId") {
            contentType(ContentType.Application.Json)
            setBody("{}")
        }
        repeat(2) { assertTrue(markSeen().status.value < 300, admin.lastBody) }
        assertRateLimited(markSeen(), admin.lastBody)
        assertEquals(HttpStatusCode.OK, admin.request(HttpMethod.Get, SyncApi.WORKSPACES_PATH).status, "reads are free")
        assertEquals(HttpStatusCode.OK, admin.push(workspaceId).status, "pushes have their own bucket")
        server.clock.advance(1.minutes)
        assertTrue(markSeen().status.value < 300, admin.lastBody)
    }
}
