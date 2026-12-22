package io.hiki.server.access

import io.hiki.core.access.UserId
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyId
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.sync.SyncApi
import io.hiki.server.TestDevice
import io.hiki.server.accounts.Browser
import io.hiki.server.createBlock
import io.hiki.server.createPage
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * **The organization never leaks** (M8.6; A8, A9, A30, A35; the user's top rule: no client receives data it may not
 * view). One server is one organization (accounts.md item 14); on top of [HostedCanaryFixture]:
 *
 * - **Ontic** (the server's organization, Owner `admin`): Admin `olga`, Members `maria` and `felix`; workspaces
 *   **Open**, **Closed** and **Secret** (Private), each with canary pages; `gina` is a guest of Open through one page
 *   grant;
 * - Felix's personal workspace B (the fixture's canaries): private from everyone else, the organization's admins included;
 * - `otto`, an account taken out of the organization (a guest without grants).
 *
 * Every response body of every check is searched for every canary the caller may not have, and for the ids of
 * workspaces it may not know.
 */
class OrganizationLeakTest {
    private class World(val fixture: HostedCanaryFixture) {
        lateinit var olga: Browser
        lateinit var otto: Browser
        var olgaId = UserId("")
        var ottoId = UserId("")
        lateinit var open: String
        lateinit var closed: String
        lateinit var secret: String
        val canaries = HashMap<String, MutableList<String>>()
        val openShared: PageId = PageId.generate()
        val bookType = TypeId(java.util.UUID.randomUUID().toString())
        val secretType = TypeId(java.util.UUID.randomUUID().toString())
        val orgId get() = fixture.orgId
        val admin get() = fixture.admin
        val maria get() = fixture.maria
        val gina get() = fixture.gina
        val felix get() = fixture.felix

        fun all(): List<String> = canaries.values.flatten() + fixture.workspaceBCanaries

        /** Canaries in [body] outside [allowed] workspaces' lists. */
        fun leaks(body: String, vararg allowed: String): List<String> {
            val permitted = allowed.flatMap { canaries[it].orEmpty() }.toSet()
            return all().filter { it in body && it !in permitted }
        }

        suspend fun createWorkspace(owner: Browser, organization: String, name: String, access: String): String {
            val created = owner.json(HttpMethod.Post, SyncApi.WORKSPACES_PATH, """{"name":"$name","organizationId":"$organization","orgAccess":"$access"}""")
            assertEquals(HttpStatusCode.Created, created.status, owner.lastBody)
            return Json.parseToJsonElement(owner.lastBody).jsonObject["id"]!!.jsonPrimitive.content
        }

        suspend fun fill(owner: Browser, workspaceId: String, label: String, extraPage: PageId? = null) {
            val device = TestDevice()
            val list = canaries.getOrPut(workspaceId) { ArrayList() }
            repeat(2) { index ->
                val pageId = if (index == 0 && extraPage != null) extraPage else PageId.generate()
                val title = "CANARY${list.size}x${label}Z".also { list += it }
                val text = "CANARY${list.size}x${label}Z".also { list += it }
                val pushed = owner.push(workspaceId, device, createPage(pageId, title), createBlock(BlockId.generate(), pageId, text))
                assertEquals(HttpStatusCode.OK, pushed.status, owner.lastBody)
            }
        }
    }

    private suspend fun ApplicationTestBuilder.world(): World {
        val fixture = HostedCanaryFixture.build(this)
        val world = World(fixture)
        world.olga = fixture.newUser("olga", "192.0.2.83")
        world.olgaId = fixture.accounts.userByUsername("olga")!!.id
        world.otto = fixture.newUser("otto", "192.0.2.85")
        world.ottoId = fixture.accounts.userByUsername("otto")!!.id
        fixture.makeGuest(world.ottoId)
        val membersPath = "/api/v1/orgs/${fixture.orgId}/members"
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Post, membersPath, """{"username":"olga","role":"admin"}""").status, fixture.admin.lastBody)
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Post, membersPath, """{"username":"maria","role":"member"}""").status, fixture.admin.lastBody)
        world.open = world.createWorkspace(fixture.admin, fixture.orgId, "Open space", "open")
        world.closed = world.createWorkspace(fixture.admin, fixture.orgId, "Closed space", "closed")
        world.secret = world.createWorkspace(fixture.admin, fixture.orgId, "Secret space", "private")
        world.fill(fixture.admin, world.open, "ORGAOPEN", extraPage = world.openShared)
        world.fill(fixture.admin, world.closed, "ORGACLOSED")
        world.fill(fixture.admin, world.secret, "ORGASECRET")
        // Types in Open: Book (shared as a template later) names a secret type through a property.
        val typed = fixture.admin.push(
            world.open, TestDevice(),
            Change.TypeCreate(world.bookType, "Book"),
            Change.TypeCreate(world.secretType, "CANARY0xSECRETTYPEZ"),
            Change.PropertyCreate(PropertyId(java.util.UUID.randomUUID().toString()), world.bookType, "Pages", ValueType.Number, position = FractionalIndex("a0")),
            Change.PropertyCreate(PropertyId(java.util.UUID.randomUUID().toString()), world.bookType, "CANARY1xSECRETTYPEZ", ValueType.TypeRef(world.secretType), position = FractionalIndex("a1")),
        )
        assertEquals(HttpStatusCode.OK, typed.status, fixture.admin.lastBody)
        world.canaries.getOrPut("secretType") { ArrayList() } += listOf("CANARY0xSECRETTYPEZ", "CANARY1xSECRETTYPEZ")
        // Gina: a guest of Ontic through one page of Open.
        val granted = fixture.admin.json(HttpMethod.Put, pageAccessPath(world.open, world.openShared, fixture.ginaId), """{"level":"view"}""")
        assertEquals(HttpStatusCode.OK, granted.status, fixture.admin.lastBody)
        return world
    }

    private fun idsIn(body: String, vararg ids: String): List<String> = ids.filter { it in body }

    @Test
    fun personalWorkspacesAndTheOrganizationStayApart() = testApplication {
        val world = world()
        val problems = ArrayList<String>()
        val personal = world.fixture.workspaceB
        // Felix's personal workspace: nothing of it for a member, nor for the organization's Admin (item 15, A30).
        for ((caller, name) in listOf(world.maria to "maria (member)", world.olga to "olga (organization admin)")) {
            for ((method, path) in listOf(HttpMethod.Get to "${SyncApi.WORKSPACE_PREFIX}/$personal", HttpMethod.Get to "${SyncApi.WORKSPACE_PREFIX}/$personal/members", HttpMethod.Post to "${SyncApi.WORKSPACE_PREFIX}/$personal/join")) {
                val response = caller.call(method, path)
                if (response.status != HttpStatusCode.NotFound) problems += "$name $method $path → ${response.status}"
                world.leaks(caller.lastBody).let { if (it.isNotEmpty()) problems += "$name $path → canaries $it" }
            }
            val feed = caller.workspaceFeed(personal)
            if (feed.status != HttpStatusCode.NotFound) problems += "$name feed of B → ${feed.status}"
            world.leaks(caller.lastBody).let { if (it.isNotEmpty()) problems += "$name feed of B → canaries $it" }
            caller.get(SyncApi.WORKSPACES_PATH)
            idsIn(caller.lastBody, personal).let { if (it.isNotEmpty()) problems += "$name lists B" }
        }
        // Otto, outside the organization: nothing of it, not even its id.
        val otto = world.otto
        val organizationIds = arrayOf(world.open, world.closed, world.secret, world.orgId)
        val paths = listOf(SyncApi.WORKSPACES_PATH, "/api/v1/orgs", "/api/v1/orgs/${world.orgId}", "/api/v1/orgs/${world.orgId}/members", "/api/v1/orgs/${world.orgId}/guests", "/api/v1/orgs/${world.orgId}/workspaces", "/admin/o/${world.orgId}", "/admin/o/${world.orgId}/workspaces", "/admin")
        for (path in paths) {
            val response = otto.get(path)
            world.leaks(otto.lastBody).let { if (it.isNotEmpty()) problems += "otto $path → canaries $it" }
            idsIn(otto.lastBody, *organizationIds).let { if (it.isNotEmpty()) problems += "otto $path → ids $it" }
            if (path != SyncApi.WORKSPACES_PATH && path != "/api/v1/orgs" && response.status != HttpStatusCode.NotFound) problems += "otto $path → ${response.status}"
        }
        for (workspaceId in listOf(world.open, world.closed, world.secret)) {
            for ((method, path) in listOf(HttpMethod.Get to "${SyncApi.WORKSPACE_PREFIX}/$workspaceId", HttpMethod.Get to "${SyncApi.WORKSPACE_PREFIX}/$workspaceId/members", HttpMethod.Post to "${SyncApi.WORKSPACE_PREFIX}/$workspaceId/join")) {
                val response = otto.call(method, path)
                if (response.status != HttpStatusCode.NotFound) problems += "otto $method $path → ${response.status}"
                world.leaks(otto.lastBody).let { if (it.isNotEmpty()) problems += "otto $path → canaries $it" }
            }
            val feed = otto.workspaceFeed(workspaceId)
            if (feed.status != HttpStatusCode.NotFound) problems += "otto feed of $workspaceId → ${feed.status}"
            world.leaks(otto.lastBody).let { if (it.isNotEmpty()) problems += "otto feed → canaries $it" }
        }
        assertTrue(problems.isEmpty(), problems.joinToString("\n"))
    }

    @Test
    fun privateWorkspacesAreInvisibleToNonMembersAndOpenOnesJoinable() = testApplication {
        val world = world()
        val maria = world.maria
        assertEquals(HttpStatusCode.OK, maria.get(SyncApi.WORKSPACES_PATH).status)
        val list = Json.parseToJsonElement(maria.lastBody).jsonObject
        assertFalse(world.secret in maria.lastBody, "a Private workspace is never listed to a non-member: ${maria.lastBody}")
        assertEquals(listOf(world.open), list["joinable"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content })
        assertEquals(listOf(world.closed), list["listed"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content })
        assertEquals(listOf("Canary org"), list["organizations"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content })
        assertEquals(emptyList(), world.leaks(maria.lastBody))
        // Private and Closed can't be joined; Private reads exactly like a missing workspace.
        assertEquals(HttpStatusCode.NotFound, maria.json(HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/${world.secret}/join", "{}").status)
        val missing = maria.lastBody
        assertEquals(HttpStatusCode.NotFound, maria.json(HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/0190f0f0-0000-7000-8000-00000000dead/join", "{}").status)
        assertEquals(missing, maria.lastBody)
        assertEquals(HttpStatusCode.Forbidden, maria.json(HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/${world.closed}/join", "{}").status)
        assertTrue("needsInvitation" in maria.lastBody, maria.lastBody)
        for (workspaceId in listOf(world.secret, world.closed)) {
            assertEquals(HttpStatusCode.NotFound, maria.workspaceFeed(workspaceId).status)
            assertEquals(emptyList(), world.leaks(maria.lastBody))
        }
        // Joining Open: its pages arrive, nothing of Closed, Secret or anyone's personal workspace.
        assertEquals(HttpStatusCode.OK, maria.json(HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/${world.open}/join", "{}").status, maria.lastBody)
        assertEquals(HttpStatusCode.OK, maria.workspaceFeed(world.open).status)
        val feed = maria.lastBody
        assertTrue(world.canaries.getValue(world.open).all { it in feed }, "a joined Open workspace syncs whole")
        assertEquals(emptyList(), world.leaks(feed, world.open, "secretType"), "members see the whole schema of a workspace they're in (A16)")
        maria.get(SyncApi.WORKSPACES_PATH)
        assertFalse(world.secret in maria.lastBody)
        // Gina, a guest of Ontic: no directory, no joining.
        assertEquals(HttpStatusCode.NotFound, world.gina.json(HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/${world.open}/join", "{}").status)
        world.gina.get(SyncApi.WORKSPACES_PATH)
        assertEquals(emptyList(), idsIn(world.gina.lastBody, world.closed, world.secret, world.orgId))
    }

    @Test
    fun aGuestGetsOnlyTheirPages() = testApplication {
        val world = world()
        val gina = world.gina
        gina.get(SyncApi.WORKSPACES_PATH)
        val entry = Json.parseToJsonElement(gina.lastBody).jsonObject["workspaces"]!!.jsonArray.map { it.jsonObject }.single { it["id"]!!.jsonPrimitive.content == world.open }
        assertEquals("guest", entry["relation"]!!.jsonPrimitive.content)
        // Decided 2026-11-17: a guest sees the organization's name (footer, switcher) and nothing more of it: not its id,
        // its access setting, its other workspaces, its people.
        assertEquals("Canary org", entry["organizationName"]!!.jsonPrimitive.content)
        assertFalse("organizationId" in entry || "orgAccess" in entry, "the name only: $entry")
        val directory = Json.parseToJsonElement(gina.lastBody).jsonObject
        for (list in listOf("organizations", "joinable", "listed")) assertEquals(0, directory[list]?.jsonArray?.size ?: 0, "$list: ${gina.lastBody}")
        assertEquals(emptyList(), idsIn(gina.lastBody, world.closed, world.secret, world.orgId, world.olgaId.value, world.fixture.mariaId.value, "Olga", "Closed space", "Secret space"))
        assertEquals(HttpStatusCode.OK, gina.get("${SyncApi.WORKSPACE_PREFIX}/${world.open}").status)
        val metadata = Json.parseToJsonElement(gina.lastBody).jsonObject
        assertEquals("Canary org", metadata["organizationName"]!!.jsonPrimitive.content)
        assertFalse("organizationId" in metadata || "orgAccess" in metadata, "the name only: $metadata")
        assertEquals(emptyList(), world.leaks(gina.lastBody))
        assertEquals(HttpStatusCode.OK, gina.get("/api/v1/orgs").status)
        assertFalse(world.orgId in gina.lastBody)
        assertEquals(HttpStatusCode.OK, gina.workspaceFeed(world.open).status)
        val feed = gina.lastBody
        val shared = world.canaries.getValue(world.open).take(2)
        assertTrue(shared.all { it in feed }, "her page arrives")
        assertEquals(emptyList(), world.all().filter { it in feed && it !in shared }, "nothing else of Open, nor of any other workspace")
        for (path in listOf("/api/v1/orgs/${world.orgId}", "/api/v1/orgs/${world.orgId}/members", "/admin", "/admin/people", "${SyncApi.WORKSPACE_PREFIX}/${world.open}/members")) {
            assertEquals(HttpStatusCode.NotFound, gina.get(path).status, path)
            assertEquals(emptyList(), world.leaks(gina.lastBody), path)
        }
        // A guest an admin added to a workspace (with a role there, 2026-11-17) gets that workspace, the organization's
        // name, and still no list of the organization's people nor any other workspace.
        assertEquals(HttpStatusCode.OK, world.admin.json(HttpMethod.Post, SyncApi.workspaceMembersPath(world.closed), """{"username":"otto","role":"viewer"}""").status, world.admin.lastBody)
        val otto = world.otto
        assertEquals(HttpStatusCode.OK, otto.workspaceFeed(world.closed).status, otto.lastBody)
        assertEquals(emptyList(), world.leaks(otto.lastBody, world.closed), "Closed whole, nothing else")
        otto.get(SyncApi.WORKSPACES_PATH)
        assertEquals(emptyList(), idsIn(otto.lastBody, world.open, world.secret, world.orgId, world.olgaId.value, "Olga", "Open space", "Secret space"))
        assertTrue("Canary org" in otto.lastBody)
        for (path in listOf("${SyncApi.WORKSPACE_PREFIX}/${world.closed}/members", "/api/v1/orgs/${world.orgId}", "/api/v1/orgs/${world.orgId}/members", "/admin", "/admin/people")) {
            assertEquals(HttpStatusCode.NotFound, otto.get(path).status, path)
        }
        assertEquals(HttpStatusCode.OK, otto.get("${SyncApi.WORKSPACE_PREFIX}/${world.closed}/people?query=o").status)
        assertEquals(emptyList(), idsIn(otto.lastBody, world.olgaId.value, "Olga"), "no prefix search of the organization's people")
        for (workspaceId in listOf(world.open, world.secret)) assertEquals(HttpStatusCode.NotFound, otto.workspaceFeed(workspaceId).status)
        // allowGuests off: new grants to outsiders are refused; members can still be given pages.
        assertEquals(HttpStatusCode.OK, world.admin.json(HttpMethod.Patch, "/api/v1/orgs/${world.orgId}", """{"allowGuests":false}""").status, world.admin.lastBody)
        val refused = world.admin.json(HttpMethod.Put, pageAccessPath(world.open, world.openShared, world.ottoId), """{"level":"view"}""")
        assertEquals(HttpStatusCode.Forbidden, refused.status)
        assertTrue("guestsNotAllowed" in world.admin.lastBody, world.admin.lastBody)
        // A caller without Full on the page learns nothing about the setting: the share check comes first.
        assertEquals(HttpStatusCode.Forbidden, gina.json(HttpMethod.Put, pageAccessPath(world.open, world.openShared, world.ottoId), """{"level":"view"}""").status)
        assertTrue("needsFullAccess" in gina.lastBody && "guestsNotAllowed" !in gina.lastBody, gina.lastBody)
        // Removing the guest from the organization removes every grant: her feed of Open is gone.
        assertEquals(HttpStatusCode.OK, world.admin.request(HttpMethod.Delete, "/api/v1/orgs/${world.orgId}/guests/${world.fixture.ginaId.value}").status, world.admin.lastBody)
        assertEquals(HttpStatusCode.NotFound, gina.workspaceFeed(world.open).status)
    }

    @Test
    fun organizationAdminsReadTheirOrganizationButNothingElse() = testApplication {
        val world = world()
        val olga = world.olga
        for (workspaceId in listOf(world.open, world.closed, world.secret)) {
            assertEquals(HttpStatusCode.OK, olga.workspaceFeed(workspaceId).status, "olga reads $workspaceId")
            val feed = olga.lastBody
            assertTrue(world.canaries.getValue(workspaceId).all { it in feed })
            assertEquals(emptyList(), world.leaks(feed, workspaceId, "secretType"))
        }
        // Visible: "Admins via Canary org" in the member list, and an audit event per workspace, once.
        assertEquals(HttpStatusCode.OK, olga.get("${SyncApi.WORKSPACE_PREFIX}/${world.secret}/members").status)
        val members = Json.parseToJsonElement(olga.lastBody).jsonObject
        assertEquals("Canary org", members["organizationName"]!!.jsonPrimitive.content)
        assertTrue(members["members"]!!.jsonArray.any { it.jsonObject["userId"]!!.jsonPrimitive.content == world.olgaId.value && it.jsonObject["roleSource"]!!.jsonPrimitive.content == "orgAdmin" })
        olga.workspaceFeed(world.secret)
        val audited = world.fixture.accounts.organizations.auditEvents(io.hiki.core.access.OrgId(world.orgId), limit = 500)
            .filter { it.second.action == "org.adminAccess" && it.second.actorUserId == world.olgaId.value }
        assertEquals(3, audited.size, "one org.adminAccess per workspace, written once")
        // Nothing of anyone's personal workspace (the fixture's A is a shared workspace of the organization since M9.2).
        for (workspaceId in listOf(world.fixture.workspaceB)) {
            assertEquals(HttpStatusCode.NotFound, olga.workspaceFeed(workspaceId).status, workspaceId)
            assertEquals(emptyList(), world.leaks(olga.lastBody))
            assertEquals(HttpStatusCode.NotFound, olga.get("${SyncApi.WORKSPACE_PREFIX}/$workspaceId/members").status)
        }
        // Below the routes too: Felix's personal workspace's own principal directory gives the Admin nothing.
        val personalView = world.fixture.workspaces.registry.withWorkspace(world.fixture.workspaceB) { it.service.visibilityOf("u:${world.olgaId.value}") }
        val visibility = (personalView as io.hiki.server.workspaces.WorkspaceUse.Done).value
        assertEquals(null, visibility.role, "an Admin of the organization is nobody in a personal workspace")
        assertTrue(visibility.levels.isEmpty(), "no scope of the personal workspace: ${visibility.levels}")
        // M9.7: the admin account's sections aren't hers.
        for (path in listOf("/admin/storage", "/admin/backups", "/admin/users")) {
            assertEquals(HttpStatusCode.NotFound, olga.get(path).status, path)
        }
        // Her organization's pages of the one admin area: names and counts, no page content.
        for (area in listOf("", "/people", "/people?filter=guests", "/workspaces", "/links", "/access", "/agents", "/settings", "/audit")) {
            assertEquals(HttpStatusCode.OK, olga.get("/admin$area").status, area)
            assertEquals(emptyList(), world.leaks(olga.lastBody), area)
            assertEquals(emptyList(), idsIn(olga.lastBody, world.fixture.workspaceB))
        }
        // Demoted to Member: the implicit Admin role ends at once (no stored rows: Secret and Closed are gone).
        socketAs(olga) {
            send(Frame.Text("""{"subscribe":{"workspaces":["${world.secret}"]}}"""))
            assertEquals(listOf("""{"feed":{"workspaceId":"${world.secret}"}}"""), textsWithin(800.milliseconds))
            assertEquals(HttpStatusCode.OK, world.admin.json(HttpMethod.Patch, "/api/v1/orgs/${world.orgId}/members/${world.olgaId.value}", """{"role":"member"}""").status, world.admin.lastBody)
            val after = textsWithin(1_000.milliseconds)
            assertTrue(after.any { "lost" in it && world.secret in it }, "the socket hears the workspace is lost: $after")
        }
        for (workspaceId in listOf(world.secret, world.closed, world.open)) {
            assertEquals(HttpStatusCode.NotFound, olga.workspaceFeed(workspaceId).status, workspaceId)
            assertEquals(emptyList(), world.leaks(olga.lastBody))
        }
    }

    @Test
    fun serverAdminsReadNoPersonalWorkspaceAndThePanelShowsNoContent() = testApplication {
        val world = world()
        val admin = world.admin
        // The server admin is the organization's Owner (setup), never a reader of someone's personal workspace.
        assertEquals(HttpStatusCode.NotFound, admin.workspaceFeed(world.fixture.workspaceB).status)
        assertEquals(emptyList(), world.leaks(admin.lastBody, world.open, world.closed, world.secret, "secretType"))
        // The admin account's sections: names and counts, never a page title or text; the organization's pages aren't its
        // (M9.7, ui-admin-merged.md: one admin area, the account decides the sections).
        val adminAccount = world.fixture.adminAccount
        for (path in listOf("/admin", "/admin/audit", "/admin/storage", "/admin/users", "/admin/owners")) {
            assertEquals(HttpStatusCode.OK, adminAccount.get(path).status, path)
            assertEquals(emptyList(), world.leaks(adminAccount.lastBody), path)
        }
        for (path in listOf("/admin/workspaces", "/admin/access", "/admin/links", "/admin/people")) {
            assertEquals(HttpStatusCode.NotFound, adminAccount.get(path).status, path)
        }
        // Item 14: no list of organizations any more.
        assertEquals(HttpStatusCode.NotFound, adminAccount.get("/admin/organizations").status)
    }

    @Test
    fun removingAMemberFromTheOrganizationEndsTheirAccessAtOnce() = testApplication {
        val world = world()
        val maria = world.maria
        assertEquals(HttpStatusCode.OK, maria.json(HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/${world.open}/join", "{}").status)
        socketAs(maria) {
            send(Frame.Text("""{"subscribe":{"workspaces":["${world.open}"]}}"""))
            assertEquals(listOf("""{"feed":{"workspaceId":"${world.open}"}}"""), textsWithin(800.milliseconds))
            assertEquals(HttpStatusCode.OK, world.admin.request(HttpMethod.Delete, "/api/v1/orgs/${world.orgId}/members/${world.fixture.mariaId.value}").status, world.admin.lastBody)
            val after = textsWithin(1_000.milliseconds)
            assertTrue(after.any { "lost" in it && world.open in it }, "the socket hears Open is lost: $after")
        }
        assertEquals(HttpStatusCode.NotFound, maria.workspaceFeed(world.open).status)
        maria.get(SyncApi.WORKSPACES_PATH)
        assertEquals(emptyList(), idsIn(maria.lastBody, world.open, world.closed, world.secret, world.orgId))
    }

    @Test
    fun templateSharesCarryOnlyTheSharedTypesToTheirAudience() = testApplication {
        val world = world()
        val path = "${SyncApi.WORKSPACE_PREFIX}/${world.open}/templates"
        assertEquals(HttpStatusCode.Created, world.admin.json(HttpMethod.Post, path, """{"typeIds":["${world.bookType.value}"],"audience":"organization"}""").status, world.admin.lastBody)
        val shareId = Json.parseToJsonElement(world.admin.lastBody).jsonObject["shareId"]!!.jsonPrimitive.content
        // Ontic's members (not in Open): the bundle, without the type Book's property names.
        assertEquals(HttpStatusCode.OK, world.maria.get("/api/v1/templates/$shareId").status, world.maria.lastBody)
        val bundle = world.maria.lastBody
        assertTrue("Book" in bundle && "Pages" in bundle)
        assertFalse(world.secretType.value in bundle, "the unshared type's id never travels")
        assertEquals(emptyList(), world.leaks(bundle), "nor its name, nor anything of a page")
        for (outsider in listOf(world.otto, world.gina)) {
            assertEquals(HttpStatusCode.NotFound, outsider.get("/api/v1/templates/$shareId").status)
            assertFalse("Book" in outsider.lastBody)
        }
        // Signed-in audience: anyone with an account; a non-admin can't share; revoking ends it.
        assertEquals(HttpStatusCode.Created, world.admin.json(HttpMethod.Post, path, """{"typeIds":["${world.bookType.value}"],"audience":"signedIn"}""").status)
        val publicShare = Json.parseToJsonElement(world.admin.lastBody).jsonObject["shareId"]!!.jsonPrimitive.content
        assertEquals(HttpStatusCode.OK, world.otto.get("/api/v1/templates/$publicShare").status)
        assertEquals(emptyList(), world.leaks(world.otto.lastBody))
        assertEquals(HttpStatusCode.NotFound, world.maria.json(HttpMethod.Post, path, """{"typeIds":["${world.bookType.value}"]}""").status, "not in Open: 404")
        assertEquals(HttpStatusCode.OK, world.admin.request(HttpMethod.Delete, "$path/$publicShare").status)
        assertEquals(HttpStatusCode.NotFound, world.otto.get("/api/v1/templates/$publicShare").status)
        // Type grants: Admins only; the dialog's list names the people.
        val grants = "${SyncApi.WORKSPACE_PREFIX}/${world.open}/types/${world.bookType.value}/grants"
        assertEquals(HttpStatusCode.OK, world.admin.json(HttpMethod.Put, grants, """{"subject":"orgMembers","schema":"view","pages":"view"}""").status, world.admin.lastBody)
        assertTrue("orgMembers" in world.admin.lastBody)
        assertEquals(HttpStatusCode.OK, world.maria.json(HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/${world.open}/join", "{}").status)
        assertEquals(HttpStatusCode.Forbidden, world.maria.json(HttpMethod.Put, grants, """{"subject":"workspaceMembers","schema":"edit","pages":"edit"}""").status)
    }

}
