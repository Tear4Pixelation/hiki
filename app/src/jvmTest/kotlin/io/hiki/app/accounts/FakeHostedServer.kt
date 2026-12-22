package io.hiki.app.accounts

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.hiki.core.accounts.AppTokenRequest
import io.hiki.core.accounts.AppTokenResponse
import io.hiki.core.accounts.MeResponse
import io.hiki.core.accounts.RevokedResponse
import io.hiki.core.accounts.RotateResponse
import io.hiki.core.accounts.SessionEndReasons
import io.hiki.core.accounts.SessionEndedBody
import io.hiki.core.accounts.WorkspaceSummary
import io.hiki.core.accounts.WorkspacesResponse
import io.hiki.core.operations.CoreProtocol
import io.hiki.core.operations.HikiJson
import io.hiki.core.sync.SyncApi
import io.hiki.server.EmbeddedHikiServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * A stand-in for M8.4b's hosted server while the real one is being built (test only): the JDK's HTTP server with
 * `/health` (hosted), the PKCE code exchange, rotation, logout, `/me`, `/sessions`, `/workspaces`, and the workspace
 * sync paths `/api/v1/w/{id}/operations|feed`, which it forwards to [backend] (a local-mode in-process server) with that
 * server's own token. Sessions can be revoked with a reason and workspaces lost (404), as the real server would.
 * No WebSocket: the tests use a socket connector that never connects.
 */
class FakeHostedServer(private val backend: EmbeddedHikiServer) : AutoCloseable {
    private class Session(val user: MeResponse, var token: String, var revoked: SessionEndedBody? = null)

    private class PendingCode(val challenge: String, val redirect: String, val user: MeResponse)

    val workspaceId: String = backend.syncService.workspaceId
    private val counter = AtomicInteger()
    private val codes = Collections.synchronizedMap(HashMap<String, PendingCode>())
    private val sessions = Collections.synchronizedList(ArrayList<Session>())

    /** Rotated-away tokens and their sessions (reuse detection). */
    private val retiredTokens: MutableMap<String, Session> = Collections.synchronizedMap(HashMap())
    private val forwardClient: HttpClient = HttpClient.newHttpClient()

    /** Every request as "METHOD path" (no query, no token), for assertions. */
    val requests: MutableList<String> = Collections.synchronizedList(ArrayList())

    /** Bearer tokens presented, in order. */
    val presentedTokens: MutableList<String> = Collections.synchronizedList(ArrayList())

    /** Tokens that were logged out. */
    val loggedOut: MutableList<String> = Collections.synchronizedList(ArrayList())

    /** More workspaces `GET /workspaces` lists after the personal one (shared ones added on the server later, say). */
    val extraWorkspaces: MutableList<WorkspaceSummary> = Collections.synchronizedList(ArrayList())

    /** Workspaces that answer 404 now. */
    val lostWorkspaces: MutableSet<String> = Collections.synchronizedSet(HashSet())

    /** The workspace's icon (PNG bytes) and organization, as the contract's `GET /w/{id}` would tell them. */
    @Volatile
    var icon: ByteArray? = null

    @Volatile
    var organizationName: String? = null

    /** False: icon changes answer 403 `readOnly` (not a workspace Admin). */
    @Volatile
    var isWorkspaceAdmin: Boolean = true

    private fun iconHash(): String? = icon?.let { bytes ->
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }

    private fun metadata() = io.hiki.core.accounts.WorkspaceMetadata(
        workspaceId, "Personal", "member", "admin", ownedByMe = organizationName == null,
        ownerKind = if (organizationName == null) "user" else "org",
        organizationId = organizationName?.lowercase(), organizationName = organizationName,
        icon = iconHash()?.let { io.hiki.core.accounts.WorkspaceIcon(SyncApi.workspaceIconPath(workspaceId) + "?v=$it", it) },
    )

    /** Whether newly issued sessions are due for rotation at once. */
    @Volatile
    var issueDueForRotation: Boolean = false

    /**
     * True: every request hangs without an answer until this is false again or the server closes (a device that is
     * offline in the worst way: requests neither fail nor answer, as behind a captive Wi-Fi).
     */
    @Volatile
    var stalled: Boolean = false

    @Volatile
    private var closed: Boolean = false

    /** Who signs in at the next approval. */
    @Volatile
    var nextUser: MeResponse = user("u-jan", "jan")

    private val server: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 16).apply {
        executor = Executors.newFixedThreadPool(4) { runnable -> Thread(runnable, "fake-hosted").apply { isDaemon = true } }
        createContext("/") { exchange ->
            try {
                while (stalled && !closed) Thread.sleep(20)
                handle(exchange)
            } catch (failure: Exception) {
                respond(exchange, 500, """{"error":"fake failure: ${failure::class.simpleName}"}""")
            } finally {
                exchange.close()
            }
        }
        start()
    }

    val baseUrl: String = "http://127.0.0.1:${server.address.port}"

    fun user(id: String, username: String) = MeResponse(id, username, username.replaceFirstChar { it.uppercase() }, "User", 0, null, false, 0)

    /**
     * "The user approves in the browser": a one-time code for [nextUser] bound to the URL's challenge and redirect, as
     * `/login/app` + Approve would issue. Returns the callback URL the browser would be sent to.
     */
    fun approve(signInUrl: String): String {
        val parameters = LoopbackRedirectReceiver.parseQuery(URI(signInUrl).rawQuery)
        val code = "code-${counter.incrementAndGet()}"
        codes[code] = PendingCode(parameters.getValue("challenge"), parameters.getValue("redirect"), nextUser)
        return parameters.getValue("redirect") + "?code=$code&state=" + java.net.URLEncoder.encode(parameters.getValue("state"), Charsets.UTF_8)
    }

    /** Ends every live session of [username] with [reason] (`revokedByUser` from [byDevice], `possibleTheft`, …). */
    fun revokeSessionsOf(username: String, reason: String, byDevice: String? = null) {
        synchronized(sessions) {
            sessions.filter { it.user.username == username && it.revoked == null }
                .forEach { it.revoked = SessionEndedBody(reason = reason, endedAt = 1_700_000_000_000, endedByDevice = byDevice) }
        }
    }

    private fun handle(exchange: HttpExchange) {
        val path = exchange.requestURI.path
        val method = exchange.requestMethod
        requests += "$method $path"
        val body = exchange.requestBody.readAllBytes()
        when {
            method == "GET" && path == SyncApi.HEALTH_PATH -> respond(
                exchange, 200,
                """{"status":"ok","platform":"jvm","mode":"hosted","version":"0.8.0-test","opsVersion":${CoreProtocol.OPS_VERSION},""" +
                    """"minOpsVersion":${CoreProtocol.OPS_VERSION},"formatVersion":1,"setupRequired":false,"name":"Hiki at home"}""",
            )
            method == "POST" && path == "/api/v1/auth/app/token" -> exchangeCode(exchange, body.decodeToString())
            else -> {
                val session = authenticate(exchange) ?: return
                when {
                    method == "POST" && path == "/api/v1/session/rotate" -> {
                        val token = newToken()
                        retiredTokens[session.token] = session
                        session.token = token
                        respond(exchange, 200, json(RotateResponse.serializer(), RotateResponse(token, Long.MAX_VALUE / 2, Long.MAX_VALUE / 2)))
                    }
                    method == "POST" && path == "/api/v1/session/logout" -> {
                        loggedOut += session.token
                        session.revoked = SessionEndedBody(reason = "revokedByUser")
                        respond(exchange, 200, json(RevokedResponse.serializer(), RevokedResponse(1)))
                    }
                    method == "GET" && path == "/api/v1/me" -> respond(exchange, 200, json(MeResponse.serializer(), session.user))
                    method == "GET" && path == "/api/v1/sessions" -> respond(
                        exchange, 200,
                        """{"sessions":[{"sessionId":"s1","kind":"App","deviceName":"Hiki on test","createdAt":1,"lastSeenAt":2,"ipPrefix":null,"current":true},""" +
                            """{"sessionId":"s2","kind":"Browser","deviceName":"Firefox on Linux","createdAt":1,"lastSeenAt":3,"current":false,"userId":"x"}]}""",
                    )
                    method == "GET" && path == SyncApi.WORKSPACES_PATH -> {
                        val described = metadata()
                        val summary = WorkspaceSummary(
                            workspaceId, "Personal", "member", "admin", ownedByMe = described.ownedByMe, ownerKind = described.ownerKind,
                            organizationId = described.organizationId, organizationName = described.organizationName, icon = described.icon,
                        )
                        respond(exchange, 200, json(WorkspacesResponse.serializer(), WorkspacesResponse(listOf(summary) + synchronized(extraWorkspaces) { extraWorkspaces.toList() })))
                    }
                    path == SyncApi.workspacePath(workspaceId) && method == "GET" ->
                        respond(exchange, 200, json(io.hiki.core.accounts.WorkspaceMetadata.serializer(), metadata()))
                    path == SyncApi.workspaceIconPath(workspaceId) -> handleIcon(exchange, method, body)
                    path.startsWith(SyncApi.WORKSPACE_PREFIX + "/") -> forwardSync(exchange, method, path, body)
                    else -> respond(exchange, 404, """{"error":"notFound"}""")
                }
            }
        }
    }

    /** The icon routes of the contract (`SyncApi.workspaceIconPath`): GET the PNG, PUT a new one (Admins), DELETE it. */
    private fun handleIcon(exchange: HttpExchange, method: String, body: ByteArray) {
        when (method) {
            "GET" -> {
                val bytes = icon ?: return respond(exchange, 404, """{"error":"notFound"}""")
                exchange.responseHeaders.add("Content-Type", "image/png")
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.write(bytes)
            }
            "PUT", "DELETE" -> when {
                !isWorkspaceAdmin -> respond(exchange, 403, """{"error":"needsWorkspaceAdmin"}""")
                method == "DELETE" -> {
                    icon = null
                    respond(exchange, 200, json(io.hiki.core.accounts.WorkspaceMetadata.serializer(), metadata()))
                }
                body.size > 1024 * 1024 -> respond(exchange, 422, """{"error":"imageTooLarge","bytes":${body.size}}""")
                body.decodeToString().trimStart().startsWith("<") -> respond(exchange, 422, """{"error":"imageSvg"}""")
                else -> {
                    icon = body
                    respond(exchange, 200, json(io.hiki.core.accounts.WorkspaceMetadata.serializer(), metadata()))
                }
            }
            else -> respond(exchange, 405, """{"error":"methodNotAllowed"}""")
        }
    }

    private fun exchangeCode(exchange: HttpExchange, body: String) {
        val request = HikiJson.client.decodeFromString(AppTokenRequest.serializer(), body)
        val pending = codes.remove(request.code)
        if (pending == null || Pkce.challengeOf(request.verifier) != pending.challenge || pending.redirect != request.redirect) {
            respond(exchange, 400, """{"error":"invalidGrant"}""")
            return
        }
        val session = Session(pending.user, newToken())
        sessions += session
        val rotateAfter = if (issueDueForRotation) 0L else Long.MAX_VALUE / 2
        respond(exchange, 200, json(AppTokenResponse.serializer(), AppTokenResponse(session.token, "session-${sessions.size}", rotateAfter, Long.MAX_VALUE / 2, pending.user)))
    }

    /**
     * The username whose session [token] is (or was, before a rotation), or null: which account a request came from.
     */
    fun usernameOf(token: String): String? = synchronized(sessions) { sessions.firstOrNull { it.token == token }?.user?.username } ?: retiredTokens[token]?.user?.username

    /** A browser session for [user] (what `/login` would set as the cookie); returns the cookie's value. */
    fun createBrowserSession(user: MeResponse): String = newToken().also { token -> sessions += Session(user, token) }

    /**
     * The session of the request's bearer token or `hiki_session` cookie (the web app), or a 401 answer (with the reason
     * of an ended session) and null.
     */
    private fun authenticate(exchange: HttpExchange): Session? {
        val cookie = exchange.requestHeaders.getFirst("Cookie")?.split(';')?.map { it.trim() }
            ?.firstOrNull { it.startsWith("hiki_session=") }?.removePrefix("hiki_session=")?.takeIf { it.isNotEmpty() }
        val token = exchange.requestHeaders.getFirst("Authorization")?.removePrefix("Bearer ") ?: cookie
        if (token != null) presentedTokens += token
        // Reuse detection (A3): a rotated-away token presented again ends its session as possible theft (no grace here).
        retiredTokens[token]?.let { reused ->
            if (reused.revoked == null) reused.revoked = SessionEndedBody(reason = "possibleTheft", endedAt = 1_700_000_000_000)
            respond(exchange, 401, json(SessionEndedBody.serializer(), reused.revoked!!))
            return null
        }
        val session = synchronized(sessions) { sessions.firstOrNull { it.token == token } }
        when {
            session == null -> respond(exchange, 401, """{"error":"unauthorized"}""")
            session.revoked != null -> respond(exchange, 401, json(SessionEndedBody.serializer(), session.revoked!!))
            // G-W1, as the real server: a request pinned to another user than its session's is refused.
            exchange.requestHeaders.getFirst(SyncApi.EXPECT_USER_HEADER).let { it != null && it != session.user.id } ->
                respond(exchange, 401, json(SessionEndedBody.serializer(), SessionEndedBody(reason = SessionEndReasons.ANOTHER_ACCOUNT)))
            else -> return session
        }
        return null
    }

    private fun forwardSync(exchange: HttpExchange, method: String, path: String, body: ByteArray) {
        val rest = path.removePrefix(SyncApi.WORKSPACE_PREFIX + "/")
        val requestedWorkspace = rest.substringBefore('/')
        if (requestedWorkspace != workspaceId || requestedWorkspace in lostWorkspaces) {
            respond(exchange, 404, """{"error":"notFound"}""")
            return
        }
        val target = when (rest.substringAfter('/')) {
            "operations" -> SyncApi.OPERATIONS_PATH
            "feed" -> SyncApi.FEED_PATH
            else -> return respond(exchange, 404, """{"error":"notFound"}""")
        }
        val query = exchange.requestURI.rawQuery?.let { "?$it" }.orEmpty()
        val builder = HttpRequest.newBuilder(URI(backend.baseUrl + target + query)).header("Authorization", "Bearer ${backend.token}")
        for ((name, values) in exchange.requestHeaders) {
            if (name.startsWith("Hiki-", ignoreCase = true) || name.equals("Content-Type", ignoreCase = true)) values.forEach { builder.header(name, it) }
        }
        val request = if (method == "POST") builder.POST(HttpRequest.BodyPublishers.ofByteArray(body)).build() else builder.GET().build()
        val response = forwardClient.send(request, HttpResponse.BodyHandlers.ofByteArray())
        exchange.responseHeaders.add("Content-Type", response.headers().firstValue("Content-Type").orElse("application/json"))
        exchange.sendResponseHeaders(response.statusCode(), if (response.body().isEmpty()) -1 else response.body().size.toLong())
        if (response.body().isNotEmpty()) exchange.responseBody.write(response.body())
    }

    private fun newToken(): String = "token-${counter.incrementAndGet()}-" + java.util.UUID.randomUUID()

    private fun <Value> json(serializer: kotlinx.serialization.KSerializer<Value>, value: Value): String = HikiJson.client.encodeToString(serializer, value)

    private fun respond(exchange: HttpExchange, status: Int, body: String) {
        val bytes = body.toByteArray()
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.write(bytes)
    }

    override fun close() {
        closed = true
        server.stop(0)
    }
}
