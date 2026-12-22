package io.hiki.server.access

import io.hiki.core.access.UserId
import io.hiki.core.model.BlockId
import io.hiki.core.model.DeviceId
import io.hiki.core.model.PageId
import io.hiki.core.operations.CoreProtocol
import io.hiki.core.operations.HikiJson
import io.hiki.core.sync.PushRequest
import io.hiki.core.sync.SyncApi
import io.hiki.server.TestDevice
import io.hiki.server.WorkspacesKey
import io.hiki.server.accounts.Actor
import io.hiki.server.accounts.AdminResult
import io.hiki.server.accounts.Browser
import io.hiki.server.accounts.GOOD_PASSWORD
import io.hiki.server.accounts.HostedServer
import io.hiki.server.accounts.InvitePayload
import io.hiki.server.accounts.TEST_HOST
import io.hiki.server.accounts.browser
import io.hiki.server.accounts.firstAdminThroughSetup
import io.hiki.server.accounts.signInThroughLogin
import io.hiki.server.createBlock
import io.hiki.server.createPage
import io.hiki.server.workspaces.OpenWorkspace
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.header
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.Application
import io.ktor.server.application.plugin
import io.ktor.server.routing.RoutingRoot
import io.ktor.server.routing.getAllRoutes
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * A hosted server with **two workspaces full of canaries** (A35 suite 2, extended to workspaces in M8.4b):
 *
 * - **A**, a local server's canary workspace ([canaries], every row kind and field) upgraded to hosted mode (A12), first
 *   the admin's personal workspace, then made a **shared workspace** of the server's organization ([shareWithOrganization],
 *   M9.2: a personal workspace gives roles to nobody but its owner), with M8.3's grants
 *   ([CanaryServerWorkspace.shareWithEveryone]); the admin, the organization's Owner, is its implicit Admin;
 * - **B**, the personal workspace of `felix` (created on first use), holding canaries `CANARY…xWORKSPACEBZ` in titles and
 *   block text that nobody but Felix may ever receive;
 * - `maria`, an Editor member of A (through the members API), and `gina`, a guest of A with View on [CanaryServerWorkspace.shared]
 *   (through the page access API) and no membership;
 * - the server's one organization (accounts.md item 14), renamed "Canary org": `admin` its Owner, `felix` and `maria`
 *   Members (every new account joins it), `gina` taken out of it (a guest).
 */
internal class HostedCanaryFixture private constructor(
    val builder: ApplicationTestBuilder,
    val server: HostedServer,
    val canaryWorkspace: CanaryServerWorkspace,
) {
    lateinit var admin: Browser

    /**
     * The browser that ran the setup (M9.7: the admin account's session under `/admin`, before M9.7 the first admin's):
     * the admin area's server sections.
     */
    lateinit var adminAccount: Browser
    lateinit var felix: Browser
    lateinit var maria: Browser
    lateinit var gina: Browser
    lateinit var workspaceA: String
    lateinit var workspaceB: String
    var adminId: UserId = UserId("")
    var felixId: UserId = UserId("")
    var mariaId: UserId = UserId("")
    var ginaId: UserId = UserId("")

    /** The server's organization (item 14; no workspaces yet), so `{orgId}` routes have one to name. */
    var orgId: String = ""

    /** M8.7: a group of that organization (no members), so `{groupId}` routes have one to name. */
    var orgGroupId: String = ""

    /** Canaries of workspace B (nobody but its owner may receive them). */
    val workspaceBCanaries = ArrayList<String>()
    val workspaceBPage: PageId = PageId.generate()

    val accounts get() = server.accounts(builder)
    val workspaces get() = builder.application.attributes[WorkspacesKey]

    /** Workspace [workspaceId] open in the registry (test access: the oracle reads its service). */
    suspend fun open(workspaceId: String): OpenWorkspace = assertNotNull(workspaces.registry.openOrNull(workspaceId), "$workspaceId isn't open")

    /** The M8.1 oracle for [userId] in workspace A, over the state as A's owner (the admin) reads it. */
    suspend fun oracleFor(userId: UserId): (io.hiki.core.sync.FeedScope) -> Boolean =
        canaryWorkspace.oracle("u:${userId.value}", open(workspaceA).service, ownerKey = "u:${adminId.value}")

    /** Every canary of either workspace found in [bytes] that [principalMaySee] doesn't allow (for A's canaries). */
    fun leaks(bytes: String, principalMaySee: (io.hiki.core.sync.FeedScope) -> Boolean, mayHaveWorkspaceB: Boolean = false): List<String> =
        canaryWorkspace.leaks(bytes, principalMaySee) + if (mayHaveWorkspaceB) emptyList() else workspaceBCanaries.filter { it in bytes }

    /**
     * Makes registered workspace [workspaceId] a shared (organization) workspace of the server's organization, closed in
     * its directory: test set-up for workspaces that need members with roles (M9.2, accounts.md 15). The workspace is
     * closed while its registry row changes, so it opens again with the organization's principal directory.
     */
    suspend fun shareWithOrganization(workspaceId: String) {
        workspaces.registry.replacing(setOf(workspaceId)) {
            accounts.database.transaction {
                execute("UPDATE workspaces SET owner_kind = 'org', owner_id = ?, org_access = 'closed' WHERE id = ?", orgId, workspaceId)
            }
        }
        workspaces.organizationChanged(io.hiki.core.access.OrgId(orgId))
    }

    /** Takes [userId] out of the server's organization: an account that isn't a member is a guest (item 14). */
    suspend fun makeGuest(userId: UserId) {
        accounts.organizations.remove(io.hiki.core.access.OrgId(orgId), userId, Actor.System)
    }

    /**
     * A new user signed in through an invite: a Member of the server's organization (item 14; once it exists), no
     * workspace membership, no grants, a personal workspace on first use.
     */
    suspend fun newUser(username: String, address: String): Browser {
        val adminUser = accounts.userByUsername("admin")!!
        val invite = (accounts.admin.createInvite(InvitePayload(), actor = Actor.Person(adminUser.id, null)) as AdminResult.Done).value
        val user = builder.browser(address)
        user.get(invite.path)
        val joined = user.post(invite.path, mapOf("username" to username, "displayName" to username.replaceFirstChar { it.uppercase() }, "password" to GOOD_PASSWORD, "confirm" to GOOD_PASSWORD))
        assertEquals(HttpStatusCode.SeeOther, joined.status, user.lastBody)
        return user
    }

    companion object {
        /** Builds the fixture on [builder] (the application starts here). */
        suspend fun build(builder: ApplicationTestBuilder): HostedCanaryFixture {
            val local = AccessTestServer()
            val canaryWorkspace = CanaryServerWorkspace(local)
            canaryWorkspace.build()
            canaryWorkspace.shareWithEveryone()
            local.closeKeepingFiles()
            val server = HostedServer(dataDirectory = local.directory.absolutePath)
            server.install(builder)
            builder.startApplication()
            val fixture = HostedCanaryFixture(builder, server, canaryWorkspace)
            fixture.populate()
            return fixture
        }
    }

    private suspend fun populate() {
        adminAccount = builder.browser("192.0.2.20")
        firstAdminThroughSetup(server, adminAccount)
        admin = builder.browser("192.0.2.21")
        assertEquals(HttpStatusCode.SeeOther, signInThroughLogin(admin, "admin").status, admin.lastBody)
        workspaceA = assertNotNull(admin.workspaceIds().firstOrNull(), "the migrated workspace is the admin's")
        adminId = accounts.userByUsername("admin")!!.id
        orgId = assertNotNull(accounts.organizations.serverOrganization(), "setup creates the organization").id.value
        shareWithOrganization(workspaceA)

        felix = newUser("felix", "192.0.2.80")
        felixId = accounts.userByUsername("felix")!!.id
        workspaceB = assertNotNull(felix.workspaceIds().firstOrNull(), "Felix's personal workspace")
        val device = TestDevice()
        val blockId = BlockId.generate()
        val title = "CANARY${workspaceBCanaries.size}xWORKSPACEBZ".also { workspaceBCanaries += it }
        val text = "CANARY${workspaceBCanaries.size}xWORKSPACEBZ".also { workspaceBCanaries += it }
        val pushed = felix.push(workspaceB, device, createPage(workspaceBPage, title), createBlock(blockId, workspaceBPage, text))
        assertEquals(HttpStatusCode.OK, pushed.status, felix.lastBody)

        maria = newUser("maria", "192.0.2.81")
        mariaId = accounts.userByUsername("maria")!!.id
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Post, SyncApi.workspaceMembersPath(workspaceA), """{"username":"maria","role":"editor"}""").status, admin.lastBody)

        gina = newUser("gina", "192.0.2.82")
        ginaId = accounts.userByUsername("gina")!!.id
        val granted = admin.json(HttpMethod.Put, pageAccessPath(workspaceA, canaryWorkspace.shared, ginaId), """{"level":"view"}""")
        assertEquals(HttpStatusCode.OK, granted.status, admin.lastBody)

        // Item 14: setup created the server's one organization, the admin its Owner and everyone after a Member. Gina
        // leaves it: an account that isn't a member is a guest (she reaches pages through grants only).
        accounts.organizations.rename(io.hiki.core.access.OrgId(orgId), "Canary org", Actor.System)
        makeGuest(ginaId)
        val created = accounts.groups.create(io.hiki.core.access.GroupScope.Org(io.hiki.core.access.OrgId(orgId)), "Canary group", null, Actor.System, io.hiki.core.access.OrgId(orgId))
        orgGroupId = (created as io.hiki.server.accounts.GroupDirectory.NameResult.Done).group.id.value
    }
}

/** `…/w/{id}/pages/{pageId}/access/{userId}`. */
internal fun pageAccessPath(workspaceId: String, pageId: PageId, userId: UserId): String =
    "${SyncApi.WORKSPACE_PREFIX}/$workspaceId/pages/${pageId.value}/access/${userId.value}"

/** The ids of the signed-in user's workspaces, in the server's order. */
internal suspend fun Browser.workspaceIds(): List<String> {
    val response = request(HttpMethod.Get, SyncApi.WORKSPACES_PATH)
    if (response.status != HttpStatusCode.OK) return emptyList()
    return Json.parseToJsonElement(lastBody).jsonObject["workspaces"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content }
}

/** A JSON request. */
internal suspend fun Browser.json(method: HttpMethod, path: String, body: String): HttpResponse = request(method, path) {
    contentType(ContentType.Application.Json)
    setBody(body)
}

/** `GET /w/{id}/feed` as [device]. */
internal suspend fun Browser.workspaceFeed(workspaceId: String, device: DeviceId = DeviceId.generate(), extraHeader: Pair<String, String>? = null): HttpResponse =
    request(HttpMethod.Get, SyncApi.workspaceFeedPath(workspaceId)) {
        header(SyncApi.DEVICE_HEADER, device.value)
        header(CoreProtocol.OPS_VERSION_HEADER, CoreProtocol.OPS_VERSION.toString())
        if (extraHeader != null) header(extraHeader.first, extraHeader.second)
    }

/** `POST /w/{id}/operations` with one operation of [device] holding [changes]. */
internal suspend fun Browser.push(workspaceId: String, device: TestDevice, vararg changes: io.hiki.core.operations.Change): HttpResponse =
    json(
        HttpMethod.Post, SyncApi.workspaceOperationsPath(workspaceId),
        HikiJson.client.encodeToString(PushRequest.serializer(), PushRequest(listOf(device.operation(*changes)))),
    )

/**
 * Opens the sync socket as [browser] (its session cookie, the test host, its address) and runs [block]. The client sends
 * no `Origin`, as a native app wouldn't.
 */
internal suspend fun ApplicationTestBuilder.socketAs(browser: Browser, block: suspend DefaultClientWebSocketSession.() -> Unit) {
    val client = createClient { install(WebSockets) }
    client.webSocket(SyncApi.SYNC_SOCKET_PATH, request = {
        header(HttpHeaders.Host, TEST_HOST)
        header("X-Forwarded-For", browser.address)
        header(HttpHeaders.Cookie, browser.cookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
    }) { block() }
}

/** The next text frame within [timeout], or null (closed, or nothing arrived). */
internal suspend fun DefaultClientWebSocketSession.nextText(timeout: Duration = 2_000.milliseconds): String? =
    withTimeoutOrNull(timeout) {
        while (true) {
            val frame = incoming.receiveCatching().getOrNull() ?: return@withTimeoutOrNull null
            if (frame is Frame.Text) return@withTimeoutOrNull frame.readText()
        }
        @Suppress("UNREACHABLE_CODE")
        null
    }

/** Every text frame that arrives within [window] (stops early when the socket closes). */
internal suspend fun DefaultClientWebSocketSession.textsWithin(window: Duration): List<String> {
    val texts = ArrayList<String>()
    withTimeoutOrNull(window) {
        while (true) {
            val frame = incoming.receiveCatching().getOrNull() ?: break
            if (frame is Frame.Text) texts += frame.readText()
        }
    }
    return texts
}

/** `METHOD /path/{param}` of every route with a handler, from the routing tree (A35 suite 1's enumeration). */
internal fun routesOf(application: Application): List<String> =
    application.plugin(RoutingRoot).getAllRoutes().map { route ->
        val segments = route.toString().split('/').filter { it.isNotEmpty() }
        val method = segments.firstNotNullOfOrNull { Regex("""^\(method:([A-Z]+)\)$""").find(it)?.groupValues?.get(1) } ?: "ANY"
        val path = "/" + segments.filter { !it.startsWith("(") }.joinToString("/")
        "$method $path"
    }.distinct()
