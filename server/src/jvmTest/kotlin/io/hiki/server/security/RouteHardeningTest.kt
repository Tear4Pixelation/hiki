package io.hiki.server.security

import io.hiki.core.sync.SyncApi
import io.hiki.server.TestServer
import io.hiki.server.access.call
import io.hiki.server.access.nextText
import io.hiki.server.access.routesOf
import io.hiki.server.accounts.HostedServer
import io.hiki.server.accounts.browser
import io.hiki.server.accounts.firstAdminThroughSetup
import io.hiki.server.freshDataDirectory
import io.hiki.server.hikiModule
import io.hiki.server.loadOrCreateAccessToken
import io.hiki.server.loadOrCreateServerSecret
import io.hiki.server.prepareDataDirectory
import io.hiki.server.testClient
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.get
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * JVM parts of the security regression suite (docs/deploy.md "Security review"): every route **enumerated from the
 * routing tree** carries the baseline headers and is never cacheable by a shared cache (S3), for an anonymous caller and
 * a signed-in one; the socket refuses deep and fuzzed messages (S1); data directory and secrets are tightened (S8).
 */
class RouteHardeningTest {
    private val baseline = listOf(
        "X-Content-Type-Options", "X-Frame-Options", "Referrer-Policy", "Cache-Control", "Content-Security-Policy",
        "Cross-Origin-Resource-Policy", "Permissions-Policy", "Strict-Transport-Security",
    )

    /** Public, content-hashed or by-hash files that may be cached (they hold no account or workspace data). */
    private val publicCacheable = setOf(
        "GET /_hiki/{file}", "GET /_hiki/fonts/{file}", "GET /server-icon", "GET /admin/assets/{file}",
        // The published sites (docs/publish.md §3): anonymous, sessionless and public by design; no cookie is read or set.
        "GET /robots.txt", "GET /p/{...}", "GET /_hiki/site/hiki-site.{file}", "GET /_hiki/site/fonts/latinmodern-math.{file}",
    )

    @Test
    fun everyRouteAnswersWithTheBaselineHeaders() = testApplication {
        val server = HostedServer()
        server.install(this)
        startApplication()
        val admin = browser()
        firstAdminThroughSetup(server, admin)
        assertEquals(HttpStatusCode.OK, admin.request(HttpMethod.Get, SyncApi.WORKSPACES_PATH).status)
        val workspaceId = Json.parseToJsonElement(admin.lastBody).jsonObject["workspaces"]!!.jsonArray.first().jsonObject["id"]!!.jsonPrimitive.content
        val anonymous = browser("192.0.2.98")
        val endsSession = setOf("POST /logout", "POST /api/v1/session/logout")
        val routes = routesOf(application).filter { it != "GET ${SyncApi.SYNC_SOCKET_PATH}" }.sortedBy { it in endsSession }
        assertTrue(routes.size > 50, "the enumeration sees the routing tree: $routes")
        val problems = ArrayList<String>()
        for (caller in listOf(anonymous, admin)) {
            for (route in routes) {
                val (method, template) = route.split(' ', limit = 2)
                val path = template.replace("{workspaceId}", workspaceId).replace("{pageId}", "01933b6e-0000-7000-8000-000000000001")
                    .replace("{userId}", "01933b6e-0000-7000-8000-000000000002").replace("{id}", "01933b6e-0000-7000-8000-000000000003")
                    .replace("{token}", "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA").replace("{file}", "nothing.css").replace("{area}", "overview")
                val response = caller.call(HttpMethod.parse(method), path)
                val who = if (caller === admin) "admin" else "anonymous"
                val missing = baseline.filter { response.headers[it] == null }
                if (missing.isNotEmpty()) problems += "$who $route (${response.status.value}) lacks $missing"
                val cache = response.headers[HttpHeaders.CacheControl].orEmpty()
                val cacheable = "public" in cache || (cache.isNotEmpty() && "no-store" !in cache && "private" !in cache && "no-cache" !in cache)
                if (cacheable && route !in publicCacheable) problems += "$who $route (${response.status.value}) is cacheable: $cache"
                if (response.status.value >= 500) problems += "$who $route → ${response.status.value}: ${caller.lastBody.take(200)}"
                if (listOf("Exception", "at io.", ".kt:").any { it in caller.lastBody }) problems += "$who $route leaks an exception: ${caller.lastBody.take(200)}"
            }
        }
        assertTrue(problems.isEmpty(), problems.joinToString("\n"))
    }

    /**
     * Writes through the JSON API outside the access-command bucket (D2): pushes and icon uploads have their own limits
     * (operations a minute, the quota); the session and app-token routes act on the caller's own session and sit
     * before authentication (credential paths have A4's limits); a kept link is the caller's own list; the link session
     * belongs to anonymous link holders (the gate's 60 a minute per network); the debug API is refused outright. A guest account deleting itself (`DELETE /api/v1/account`,
     * guest-accounts.md ★Q9) acts on the caller's own account like the session routes and needs a recent sign-in.
     */
    private val ownLimitWrites = setOf(
        "POST /api/v1/w/{workspaceId}/operations", "PUT /api/v1/w/{workspaceId}/icon", "POST /api/v1/operations",
        "POST /api/v1/auth/app/token", "POST /api/v1/session/rotate", "POST /api/v1/session/logout",
        "DELETE /api/v1/sessions/{id}", "POST /api/v1/sessions/revoke-others", "DELETE /api/v1/links/{linkId}/keep",
        "PATCH /api/v1/link-session", "POST /api/v1/debug/access", "DELETE /api/v1/account",
        // docs/files.md §6: a read (the names of a page's file chips), asked for with every page that shows one.
        "POST /api/v1/w/{workspaceId}/files/names",
    )

    /**
     * D2 (A35): every write of the JSON API, **enumerated from the routing tree**, takes a token of the caller's
     * access-command bucket: with the bucket empty, each answers 429 `rateLimited` with `Retry-After` before it does
     * anything, unless it is listed in [ownLimitWrites] with its reason.
     */
    @Test
    fun everyJsonWriteIsUnderTheAccessCommandLimit() = testApplication {
        val server = HostedServer(limits = io.hiki.server.ServerLimits(accessCommandsPerMinute = 1))
        server.install(this)
        startApplication()
        val admin = browser()
        firstAdminThroughSetup(server, admin)
        assertEquals(HttpStatusCode.OK, admin.request(HttpMethod.Get, SyncApi.WORKSPACES_PATH).status)
        val workspaceId = Json.parseToJsonElement(admin.lastBody).jsonObject["workspaces"]!!.jsonArray.first().jsonObject["id"]!!.jsonPrimitive.content
        val writes = routesOf(application).filter { route ->
            val (method, template) = route.split(' ', limit = 2)
            method != "GET" && template.startsWith(SyncApi.PREFIX + "/")
        }
        assertTrue(writes.size > 30, "the enumeration sees the API's writes: $writes")
        val problems = ArrayList<String>()
        var firstSpent = false
        for (route in writes.sorted()) {
            if (route in ownLimitWrites) continue
            val (method, template) = route.split(' ', limit = 2)
            val path = template.replace("{workspaceId}", workspaceId).replace(Regex("\\{[A-Za-z]+\\}"), "01933b6e-0000-7000-8000-000000000009")
            val response = admin.call(HttpMethod.parse(method), path)
            // The first write spends the one token the bucket holds.
            if (!firstSpent && response.status != HttpStatusCode.TooManyRequests) {
                firstSpent = true
                continue
            }
            if (response.status != HttpStatusCode.TooManyRequests || response.headers[HttpHeaders.RetryAfter] == null) {
                problems += "$route → ${response.status.value}: ${admin.lastBody.take(120)}"
            }
        }
        assertTrue(problems.isEmpty(), "writes outside the access-command limit (add a reason to ownLimitWrites):\n" + problems.joinToString("\n"))
    }

    @Test
    fun localModeSendsNoHstsButTheOtherHeaders() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val client = testClient(server)
        startApplication()
        val response = client.get(SyncApi.HEALTH_PATH)
        assertEquals(null, response.headers["Strict-Transport-Security"], "http://localhost must not pin https")
        assertEquals("nosniff", response.headers["X-Content-Type-Options"])
        assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
    }

    @Test
    fun socketMessagesNestedTooDeeplyOrFuzzedAreRefusedWithoutClosingTheServer() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val client = testClient(server)
        startApplication()
        client.webSocket(SyncApi.SYNC_SOCKET_PATH) {
            assertTrue(nextText().orEmpty().startsWith("""{"feed":"""), "local mode subscribes its workspace")
            send(Frame.Text("""{"subscribe":""" + "[".repeat(30_000) + "]".repeat(30_000) + "}"))
            assertEquals("""{"error":"invalidMessage"}""", nextText())
        }
        // A short fuzz of the socket protocol: each message mutated from a valid one, a fresh socket per burst (the
        // message limit closes a socket after 20 in 10 s). Every answer is a known message or a close, never a crash.
        val seeds = listOf("""{"subscribe":["01933b6e-0000-7000-8000-000000000001"]}""", """{"open":{"workspaceId":"w","pageId":"p"}}""",
            """{"close":{"workspaceId":"w","pageId":"p"}}""", """{"presence":{"workspaceId":"w","pageId":null}}""")
        val random = Random(1117)
        repeat(10) {
            client.webSocket(SyncApi.SYNC_SOCKET_PATH) {
                nextText()
                repeat(15) {
                    val seed = seeds.random(random)
                    val at = random.nextInt(seed.length)
                    val mutated = when (random.nextInt(4)) {
                        0 -> seed.substring(0, at)
                        1 -> seed.substring(0, at) + listOf("{", "[", "\"", "}", "]", ",", "\\").random(random) + seed.substring(at)
                        2 -> seed.substring(0, at) + "[".repeat(random.nextInt(100, 20_000)) + seed.substring(at)
                        else -> seed.replace("\"w\"", "\"" + "x".repeat(random.nextInt(1, 5000)) + "\"")
                    }
                    send(Frame.Text(mutated))
                }
            }
        }
        assertEquals(HttpStatusCode.OK, client.get(SyncApi.HEALTH_PATH).status)
    }

    /**
     * S2: before the fix any request carrying an `Upgrade` header counted as a WebSocket handshake: the Origin rule let it
     * through without `Origin` even with a session cookie, and the body limit was lifted (64 MB were read into memory).
     * Over a raw socket against the real CIO engine, because Ktor's clients refuse to set `Upgrade`.
     */
    @Test
    fun anUpgradeHeaderNeitherSkipsTheOriginCheckNorTheBodyLimit() {
        val config = io.hiki.server.ServerConfig(dataDirectory = freshDataDirectory(), port = 0, publicOrigin = "https://hiki.test")
        val engine = io.ktor.server.engine.embeddedServer(io.ktor.server.cio.CIO, port = 0, host = "127.0.0.1") { hikiModule(config, announce = {}) }
        engine.start(wait = false)
        try {
            val port = kotlinx.coroutines.runBlocking { engine.engine.resolvedConnectors().first().port }
            fun exchange(head: String, body: ByteArray): String = java.net.Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 20_000
                val output = socket.getOutputStream()
                output.write((head + "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n").toByteArray())
                try {
                    var offset = 0
                    while (offset < body.size) {
                        val length = minOf(64 * 1024, body.size - offset)
                        output.write(body, offset, length)
                        offset += length
                    }
                    output.flush()
                } catch (failure: java.io.IOException) {
                    // The server may answer and close before the whole body is sent (413).
                }
                socket.getInputStream().readBytes().decodeToString()
            }
            val crossSite = exchange(
                "POST ${SyncApi.WORKSPACES_PATH} HTTP/1.1\r\nHost: hiki.test\r\nUpgrade: h2c\r\nCookie: __Host-hiki_session=x\r\nContent-Type: application/json\r\n",
                """{"name":"cross-site"}""".toByteArray(),
            )
            assertTrue(crossSite.startsWith("HTTP/1.1 403") && "forbiddenOrigin" in crossSite, "a cookie request without Origin is refused, Upgrade or not: ${crossSite.take(300)}")
            val oversized = exchange(
                "POST /login HTTP/1.1\r\nHost: hiki.test\r\nOrigin: https://hiki.test\r\nUpgrade: websocket\r\nContent-Type: application/x-www-form-urlencoded\r\n",
                ("a=" + "x".repeat(3 * 1024 * 1024)).toByteArray(),
            )
            assertTrue(oversized.startsWith("HTTP/1.1 413"), "only a GET handshake on the socket path is exempt from the body limit: ${oversized.take(300)}")
        } finally {
            engine.stop(100, 1_000)
        }
    }

    @Test
    fun anExistingLooseDataDirectoryAndSecretAreTightened() {
        val directory = Path.of(freshDataDirectory())
        Files.createDirectories(directory)
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwxr-xr-x"))
        prepareDataDirectory(directory.toString())
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(directory)))
        loadOrCreateServerSecret(directory.toString())
        loadOrCreateAccessToken(directory.toString())
        for (name in listOf("server-secret.key", "server-token")) {
            val file = directory.resolve(name)
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"))
        }
        loadOrCreateServerSecret(directory.toString())
        loadOrCreateAccessToken(directory.toString())
        for (name in listOf("server-secret.key", "server-token")) {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(directory.resolve(name))), name)
        }
    }
}
