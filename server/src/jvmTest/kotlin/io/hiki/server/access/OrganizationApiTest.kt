package io.hiki.server.access

import io.hiki.core.sync.SyncApi
import io.hiki.server.TestDevice
import io.hiki.server.createPage
import io.hiki.server.accounts.browser
import io.hiki.core.model.PageId
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The organization JSON API (M8.6; A8, A9, A32; "UI-facing API" Organization settings): roles and their rules, settings,
 * joining, leaving, re-authentication, the admin frame's forms; the server's one organization (item 14). Leaks are `OrganizationLeakTest`'s.
 */
class OrganizationApiTest {
    /** Ages every session's last password entry (signing in counts as one, A31's 10 minutes). */
    private suspend fun forgetRecentAuth(fixture: HostedCanaryFixture) {
        fixture.accounts.database.transaction { execute("UPDATE sessions SET recent_auth_at = NULL") }
        fixture.accounts.sessions.evictAll()
    }

    @Test
    fun rolesFollowTheOrganizationTable() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val org = "/api/v1/orgs/${fixture.orgId}"
        val admin = fixture.admin
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Post, "$org/members", """{"username":"maria","role":"admin"}""").status, admin.lastBody)
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Post, "$org/members", """{"username":"felix","role":"member"}""").status)
        // An Admin can't make an Owner, nor demote one; a Member can't change roles; the last Owner stays.
        assertEquals(HttpStatusCode.Forbidden, fixture.maria.json(HttpMethod.Patch, "$org/members/${fixture.felixId.value}", """{"role":"owner"}""").status)
        assertTrue("needsOrgOwner" in fixture.maria.lastBody)
        assertEquals(HttpStatusCode.Forbidden, fixture.maria.json(HttpMethod.Patch, "$org/members/${fixture.adminId.value}", """{"role":"member"}""").status)
        assertEquals(HttpStatusCode.Forbidden, fixture.felix.json(HttpMethod.Patch, "$org/members/${fixture.mariaId.value}", """{"role":"member"}""").status)
        assertTrue("needsOrgAdmin" in fixture.felix.lastBody)
        assertEquals(HttpStatusCode.Conflict, admin.json(HttpMethod.Patch, "$org/members/${fixture.adminId.value}", """{"role":"admin"}""").status)
        assertTrue("lastOwner" in admin.lastBody)
        assertEquals(HttpStatusCode.OK, fixture.maria.json(HttpMethod.Patch, "$org/members/${fixture.felixId.value}", """{"role":"admin"}""").status)
        // A Member sees the organization but not its member list.
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Patch, "$org/members/${fixture.felixId.value}", """{"role":"member"}""").status)
        assertEquals(HttpStatusCode.OK, fixture.felix.get(org).status)
        assertEquals(HttpStatusCode.Forbidden, fixture.felix.get("$org/members").status)
        // Unknown usernames and deeply nested bodies.
        assertEquals(HttpStatusCode.NotFound, admin.json(HttpMethod.Post, "$org/members", """{"username":"nobody-here","role":"member"}""").status)
        val nested = "[".repeat(200) + "]".repeat(200)
        assertEquals(HttpStatusCode.BadRequest, admin.json(HttpMethod.Post, "$org/members", nested).status)
        // Renaming is the Owners'; switches the Admins'.
        assertEquals(HttpStatusCode.Forbidden, fixture.maria.json(HttpMethod.Patch, org, """{"name":"Mine now"}""").status)
        assertEquals(HttpStatusCode.OK, fixture.maria.json(HttpMethod.Patch, org, """{"membersMayCreateWorkspaces":false}""").status, fixture.maria.lastBody)
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Patch, org, """{"name":"Ontic"}""").status)
        assertEquals("Ontic", Json.parseToJsonElement(admin.lastBody).jsonObject["name"]!!.jsonPrimitive.content)
        // Members may not create workspaces now; Admins may.
        val create = """{"name":"Engineering","organizationId":"${fixture.orgId}","orgAccess":"open"}"""
        assertEquals(HttpStatusCode.Forbidden, fixture.felix.json(HttpMethod.Post, SyncApi.WORKSPACES_PATH, create).status)
        assertTrue("cannotCreateWorkspaces" in fixture.felix.lastBody)
        assertEquals(HttpStatusCode.Created, fixture.maria.json(HttpMethod.Post, SyncApi.WORKSPACES_PATH, create).status, fixture.maria.lastBody)
        val workspace = Json.parseToJsonElement(fixture.maria.lastBody).jsonObject
        assertEquals("orgAdmin", workspace["roleSource"]!!.jsonPrimitive.content)
        assertEquals("Ontic", workspace["organizationName"]!!.jsonPrimitive.content)
        // Item 14: one server is one organization. Nobody deletes it or creates another, its Owner and server admin included.
        assertFalse(admin.request(HttpMethod.Delete, org).status.isSuccess(), admin.lastBody)
        assertEquals(HttpStatusCode.OK, admin.get(org).status)
        assertFalse(admin.json(HttpMethod.Post, "/api/v1/orgs", """{"name":"Another"}""").status.isSuccess(), admin.lastBody)
        assertEquals(listOf(fixture.orgId), fixture.accounts.organizations.all().map { it.id.value })
    }

    /** M8.6 applies an invite's organization and workspace part (M8.4a stored it): the new account is in both at once. */
    @Test
    fun anInviteWithAnOrganizationAndAWorkspacePutsTheNewAccountInBoth() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val admin = fixture.admin
        assertEquals(HttpStatusCode.Created, admin.json(HttpMethod.Post, SyncApi.WORKSPACES_PATH, """{"name":"Closed","organizationId":"${fixture.orgId}"}""").status)
        val workspaceId = Json.parseToJsonElement(admin.lastBody).jsonObject["id"]!!.jsonPrimitive.content
        val invite = (fixture.accounts.admin.createInvite(
            io.hiki.server.accounts.InvitePayload(orgId = fixture.orgId, orgRole = "owner", workspaceId = workspaceId, workspaceRole = "viewer"),
            actor = io.hiki.server.accounts.Actor.Person(fixture.adminId, null),
        ) as io.hiki.server.accounts.AdminResult.Done).value
        val newcomer = browser("192.0.2.88")
        newcomer.get(invite.path)
        val joined = newcomer.post(invite.path, mapOf("username" to "nora", "displayName" to "Nora", "password" to io.hiki.server.accounts.GOOD_PASSWORD, "confirm" to io.hiki.server.accounts.GOOD_PASSWORD))
        assertEquals(HttpStatusCode.SeeOther, joined.status, newcomer.lastBody)
        val nora = fixture.accounts.userByUsername("nora")!!.id
        // An invite never makes an Owner: Member instead; the workspace as a Viewer.
        assertEquals(io.hiki.core.access.OrgRole.Member, fixture.accounts.organizations.roleOf(io.hiki.core.access.OrgId(fixture.orgId), nora))
        assertEquals(HttpStatusCode.OK, newcomer.workspaceFeed(workspaceId).status, newcomer.lastBody)
        newcomer.get(SyncApi.WORKSPACES_PATH)
        val entry = Json.parseToJsonElement(newcomer.lastBody).jsonObject["workspaces"]!!.jsonArray.map { it.jsonObject }.single { it["id"]!!.jsonPrimitive.content == workspaceId }
        assertEquals("viewer", entry["role"]!!.jsonPrimitive.content)
    }

    @Test
    fun joiningUsesTheJoinRoleAndLeavingRemovesOnlyTheMemberRow() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val admin = fixture.admin
        // The fixture's A is a shared workspace (M9.2): Gina's page there makes her the organization's guest; this test
        // needs her outside it.
        assertEquals(HttpStatusCode.OK, fixture.admin.request(HttpMethod.Delete, pageAccessPath(fixture.workspaceA, fixture.canaryWorkspace.shared, fixture.ginaId)).status)
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Post, "/api/v1/orgs/${fixture.orgId}/members", """{"username":"maria","role":"member"}""").status)
        assertEquals(HttpStatusCode.Created, admin.json(HttpMethod.Post, SyncApi.WORKSPACES_PATH, """{"name":"Open","organizationId":"${fixture.orgId}","orgAccess":"open"}""").status)
        val workspaceId = Json.parseToJsonElement(admin.lastBody).jsonObject["id"]!!.jsonPrimitive.content
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Patch, "${SyncApi.WORKSPACE_PREFIX}/$workspaceId/settings", """{"joinRole":"viewer"}""").status, admin.lastBody)
        assertEquals(HttpStatusCode.OK, admin.push(workspaceId, TestDevice(), createPage(PageId.generate(), "Welcome")).status)
        // Joining needs a JSON body (a cross-site form can't send one).
        assertEquals(HttpStatusCode.UnsupportedMediaType, fixture.maria.request(HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/$workspaceId/join").status)
        assertEquals(HttpStatusCode.OK, fixture.maria.json(HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/$workspaceId/join", "{}").status, fixture.maria.lastBody)
        assertEquals("viewer", Json.parseToJsonElement(fixture.maria.lastBody).jsonObject["role"]!!.jsonPrimitive.content)
        // The members list: the Owner as "Admin via", Maria as a Viewer; an implicit admin's role can't be changed here.
        assertEquals(HttpStatusCode.OK, admin.get("${SyncApi.WORKSPACE_PREFIX}/$workspaceId/members").status)
        val members = Json.parseToJsonElement(admin.lastBody).jsonObject["members"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("orgAdmin", "direct"), members.map { it["roleSource"]!!.jsonPrimitive.content })
        assertEquals(HttpStatusCode.Conflict, admin.json(HttpMethod.Patch, "${SyncApi.WORKSPACE_PREFIX}/$workspaceId/members/${fixture.adminId.value}", """{"role":"viewer"}""").status)
        assertTrue("orgAdminRole" in admin.lastBody)
        // Someone outside the organization (Gina) joins as its guest (decided 2026-11-17; it was refused `notInOrganization`).
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Post, SyncApi.workspaceMembersPath(workspaceId), """{"username":"gina","role":"editor"}""").status, admin.lastBody)
        assertEquals(io.hiki.core.access.OrgRole.Guest, fixture.accounts.organizations.roleOf(io.hiki.core.access.OrgId(fixture.orgId), fixture.ginaId))
        // Leaving: the member row goes; the implicit admin can't leave. A guest who leaves stops being one.
        assertEquals(HttpStatusCode.OK, fixture.maria.json(HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/$workspaceId/leave", "{}").status)
        assertEquals(HttpStatusCode.NotFound, fixture.maria.workspaceFeed(workspaceId).status)
        assertEquals(HttpStatusCode.Conflict, admin.json(HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/$workspaceId/leave", "{}").status)
        assertEquals(HttpStatusCode.OK, fixture.gina.json(HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/$workspaceId/leave", "{}").status, fixture.gina.lastBody)
        assertEquals(HttpStatusCode.NotFound, fixture.gina.workspaceFeed(workspaceId).status)
        assertEquals(null, fixture.accounts.organizations.roleOf(io.hiki.core.access.OrgId(fixture.orgId), fixture.ginaId))
    }

    /**
     * The user's decision of 2026-11-17: adding someone outside the organization to one of its workspaces makes them the
     * organization's **guest** with that role there; an Owner or Admin of the organization may instead add them to the
     * organization as a Member at the same time. Both are audited; "Allow guests" off refuses the guest.
     */
    @Test
    fun addingSomeoneOutsideTheOrganizationMakesThemAGuest() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val admin = fixture.admin
        // The fixture's A is a shared workspace (M9.2): Gina's page there makes her the organization's guest; this test
        // needs her outside it.
        assertEquals(HttpStatusCode.OK, fixture.admin.request(HttpMethod.Delete, pageAccessPath(fixture.workspaceA, fixture.canaryWorkspace.shared, fixture.ginaId)).status)
        val orgId = io.hiki.core.access.OrgId(fixture.orgId)
        val directory = fixture.accounts.organizations
        // Felix leaves the organization (item 14: every account joins it; outside it, an account is a guest).
        fixture.makeGuest(fixture.felixId)
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Post, "/api/v1/orgs/${fixture.orgId}/members", """{"username":"maria","role":"member"}""").status)
        // Maria, a Member, creates a workspace: its (stored) Admin, not an organization admin.
        assertEquals(HttpStatusCode.Created, fixture.maria.json(HttpMethod.Post, SyncApi.WORKSPACES_PATH, """{"name":"Team","organizationId":"${fixture.orgId}"}""").status, fixture.maria.lastBody)
        val team = Json.parseToJsonElement(fixture.maria.lastBody).jsonObject["id"]!!.jsonPrimitive.content
        assertEquals(HttpStatusCode.OK, fixture.maria.push(team, TestDevice(), createPage(PageId.generate(), "Team notes")).status)
        val membersPath = SyncApi.workspaceMembersPath(team)
        assertEquals(HttpStatusCode.OK, fixture.maria.get(membersPath).status)
        val before = Json.parseToJsonElement(fixture.maria.lastBody).jsonObject
        assertTrue("canAddToOrganization" !in before, "no organization box any more (2026-12-01): $before")

        // Felix: added as a guest, an Editor of Team.
        assertEquals(HttpStatusCode.OK, fixture.maria.json(HttpMethod.Post, membersPath, """{"username":"felix","role":"editor"}""").status, fixture.maria.lastBody)
        assertEquals(io.hiki.core.access.OrgRole.Guest, directory.roleOf(orgId, fixture.felixId))
        val felixRow = Json.parseToJsonElement(fixture.maria.lastBody).jsonObject["members"]!!.jsonArray.map { it.jsonObject }
            .single { it["userId"]!!.jsonPrimitive.content == fixture.felixId.value }
        assertEquals("editor", felixRow["role"]!!.jsonPrimitive.content)
        assertEquals("true", felixRow["orgGuest"]!!.jsonPrimitive.content)
        assertEquals(HttpStatusCode.OK, fixture.felix.workspaceFeed(team).status, fixture.felix.lastBody)
        assertTrue("Team notes" in fixture.felix.lastBody, "the guest's role gives the workspace's pages")
        assertEquals(HttpStatusCode.OK, fixture.felix.push(team, TestDevice(), createPage(PageId.generate(), "From Felix")).status, "an Editor edits")
        fixture.felix.get(SyncApi.WORKSPACES_PATH)
        val entry = Json.parseToJsonElement(fixture.felix.lastBody).jsonObject["workspaces"]!!.jsonArray.map { it.jsonObject }
            .single { it["id"]!!.jsonPrimitive.content == team }
        assertEquals("guest", entry["relation"]!!.jsonPrimitive.content)
        assertEquals("editor", entry["role"]!!.jsonPrimitive.content)
        assertEquals("Canary org", entry["organizationName"]!!.jsonPrimitive.content)
        assertTrue("organizationId" !in entry && "orgAccess" !in entry, "the name only: $entry")
        // No member list for a guest; no organization.
        assertEquals(HttpStatusCode.NotFound, fixture.felix.get(membersPath).status)
        assertEquals(HttpStatusCode.NotFound, fixture.felix.get("/api/v1/orgs/${fixture.orgId}").status)

        // An old client's "addToOrganization" (the box is gone, 2026-12-01) is ignored: Gina joins as a guest even for
        // an organization admin; making her a member is the organization's own Add people / Make member.
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Post, membersPath, """{"username":"gina","role":"viewer","addToOrganization":true}""").status, admin.lastBody)
        assertEquals(io.hiki.core.access.OrgRole.Guest, directory.roleOf(orgId, fixture.ginaId))
        assertEquals(HttpStatusCode.OK, fixture.gina.workspaceFeed(team).status)
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Post, "/api/v1/orgs/${fixture.orgId}/members", """{"username":"gina","role":"member"}""").status, admin.lastBody)
        assertEquals(io.hiki.core.access.OrgRole.Member, directory.roleOf(orgId, fixture.ginaId))
        assertEquals(HttpStatusCode.OK, fixture.gina.workspaceFeed(team).status)

        // Audited.
        val events = directory.auditEvents(orgId, limit = 200).map { it.second }
        val added = events.filter { it.action == "workspace.memberAdded" }.associateBy { it.targetId }
        assertTrue(""""as":"guest"""" in added.getValue(fixture.felixId.value).detailJson, added.toString())
        val ginaAdded = added.getValue(fixture.ginaId.value).detailJson
        assertTrue(""""as":"guest"""" in ginaAdded && "addedToOrganization" !in ginaAdded, ginaAdded)
        // Her guest row becomes a Member row.
        assertTrue(events.any { it.action == "org.roleChanged" && it.targetId == fixture.ginaId.value && """"to":"member"""" in it.detailJson }, events.toString())

        // "Allow guests" off: no new guests (members still).
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Patch, "/api/v1/orgs/${fixture.orgId}", """{"allowGuests":false}""").status)
        fixture.newUser("otto", "192.0.2.89")
        fixture.makeGuest(fixture.accounts.userByUsername("otto")!!.id)
        assertEquals(HttpStatusCode.Forbidden, admin.json(HttpMethod.Post, membersPath, """{"username":"otto","role":"viewer"}""").status)
        assertTrue("guestsNotAllowed" in admin.lastBody, admin.lastBody)

        // Removing the guest from the organization ends their access to Team at once.
        assertEquals(HttpStatusCode.OK, admin.request(HttpMethod.Delete, "/api/v1/orgs/${fixture.orgId}/guests/${fixture.felixId.value}").status, admin.lastBody)
        assertEquals(HttpStatusCode.NotFound, fixture.felix.workspaceFeed(team).status)
        assertEquals(null, directory.roleOf(orgId, fixture.felixId))
    }

    /**
     * An invite into an organization workspace without its organization part: the new account is a member of the
     * organization all the same (item 14: every account that joins the server is one) and joins the workspace as one.
     */
    @Test
    fun anInviteIntoAnOrganizationWorkspaceAloneMakesAMember() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val admin = fixture.admin
        assertEquals(HttpStatusCode.Created, admin.json(HttpMethod.Post, SyncApi.WORKSPACES_PATH, """{"name":"Closed","organizationId":"${fixture.orgId}"}""").status)
        val workspaceId = Json.parseToJsonElement(admin.lastBody).jsonObject["id"]!!.jsonPrimitive.content
        val invite = (fixture.accounts.admin.createInvite(
            io.hiki.server.accounts.InvitePayload(workspaceId = workspaceId, workspaceRole = "editor"),
            actor = io.hiki.server.accounts.Actor.Person(fixture.adminId, null),
        ) as io.hiki.server.accounts.AdminResult.Done).value
        val newcomer = browser("192.0.2.90")
        newcomer.get(invite.path)
        val joined = newcomer.post(invite.path, mapOf("username" to "nina", "displayName" to "Nina", "password" to io.hiki.server.accounts.GOOD_PASSWORD, "confirm" to io.hiki.server.accounts.GOOD_PASSWORD))
        assertEquals(HttpStatusCode.SeeOther, joined.status, newcomer.lastBody)
        val nina = fixture.accounts.userByUsername("nina")!!.id
        val orgId = io.hiki.core.access.OrgId(fixture.orgId)
        assertEquals(io.hiki.core.access.OrgRole.Member, fixture.accounts.organizations.roleOf(orgId, nina))
        assertEquals(HttpStatusCode.OK, newcomer.workspaceFeed(workspaceId).status, newcomer.lastBody)
        val audited = fixture.accounts.organizations.auditEvents(orgId, limit = 100).map { it.second }
            .single { it.action == "workspace.memberAdded" && it.targetId == nina.value }
        assertTrue(""""via":"invite"""" in audited.detailJson && """"as":"member"""" in audited.detailJson, audited.detailJson)
    }

    /**
     * Page-access changes of organization workspaces go to the organization's audit log (2026-11-17): grant, change,
     * restrict, revoke, with the actor, the page id, the subject and the levels; never a title.
     */
    @Test
    fun pageAccessChangesAreInTheOrganizationsAuditLogWithoutContent() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val admin = fixture.admin
        assertEquals(HttpStatusCode.Created, admin.json(HttpMethod.Post, SyncApi.WORKSPACES_PATH, """{"name":"Audited","organizationId":"${fixture.orgId}"}""").status)
        val workspaceId = Json.parseToJsonElement(admin.lastBody).jsonObject["id"]!!.jsonPrimitive.content
        val pageId = PageId.generate()
        assertEquals(HttpStatusCode.OK, admin.push(workspaceId, TestDevice(), createPage(pageId, "CANARY0xAUDITTITLEZ")).status)
        val path = pageAccessPath(workspaceId, pageId, fixture.mariaId)
        for (level in listOf("view", "edit", "none")) assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Put, path, """{"level":"$level"}""").status, admin.lastBody)
        assertEquals(HttpStatusCode.OK, admin.request(HttpMethod.Delete, path).status)
        // A personal workspace's changes aren't the organization's (Felix's B; the fixture's A is a shared workspace).
        assertEquals(HttpStatusCode.OK, fixture.felix.json(HttpMethod.Put, pageAccessPath(fixture.workspaceB, fixture.workspaceBPage, fixture.mariaId), """{"level":"edit"}""").status, fixture.felix.lastBody)
        val orgId = io.hiki.core.access.OrgId(fixture.orgId)
        // The fixture's own share with Gina in A is audited too; this workspace's events are the ones here.
        val events = fixture.accounts.organizations.auditEvents(orgId, limit = 100).map { it.second }
            .filter { it.action.startsWith("page.") && it.targetId != fixture.canaryWorkspace.shared.value }.reversed()
        assertEquals(listOf("page.accessGranted", "page.accessChanged", "page.accessRestricted", "page.accessRevoked"), events.map { it.action })
        assertTrue(events.all { it.targetKind == "page" && it.targetId == pageId.value && it.actorUserId == fixture.adminId.value })
        val subject = """"subject":"user:${fixture.mariaId.value}""""
        assertTrue(events.all { subject in it.detailJson }, events.map { it.detailJson }.toString())
        assertTrue(""""from":"inherited"""" in events[0].detailJson && """"to":"view"""" in events[0].detailJson, events[0].detailJson)
        assertTrue(""""from":"view"""" in events[1].detailJson && """"to":"edit"""" in events[1].detailJson)
        assertTrue(""""to":"none"""" in events[2].detailJson && """"to":"inherited"""" in events[3].detailJson)
        assertTrue(events.none { "CANARY" in it.detailJson })
        // The organization's audit page (its Owners', M9.7: the admin account doesn't get it): the events, never the title.
        val panel = fixture.builder.application.attributes[io.hiki.server.AdminPanelKey]
        panel.directory.makeOwner(io.hiki.server.accounts.Actor.Person(fixture.adminId, null), fixture.mariaId, null)
        assertEquals(HttpStatusCode.NotFound, fixture.adminAccount.get("/admin/people").status)
        assertEquals(HttpStatusCode.OK, fixture.maria.get("/admin/audit").status)
        assertTrue("page.accessRestricted" in fixture.maria.lastBody)
        assertTrue("CANARY0xAUDITTITLEZ" !in fixture.maria.lastBody)
    }

    @Test
    fun theOrganizationsAdminPagesWorkAsForms() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val admin = fixture.admin
        val panel = fixture.builder.application.attributes[io.hiki.server.AdminPanelKey]
        // M9.7: the admin account (the setup's admin) doesn't get the organization's pages; its Owners and Admins do.
        assertEquals(HttpStatusCode.NotFound, fixture.adminAccount.get("/admin/people").status)
        panel.directory.makeOwner(io.hiki.server.accounts.Actor.Person(fixture.adminId, null), fixture.mariaId, null)
        val owner = fixture.maria
        assertEquals(HttpStatusCode.OK, owner.get("/admin/people").status)
        assertTrue("Canary org" in owner.lastBody && "Organization · Owner" in owner.lastBody, "the sidebar names the organization")
        // Felix becomes an Admin through the role menu's form.
        assertEquals(HttpStatusCode.SeeOther, owner.post("/admin/members/${fixture.felixId.value}/role", mapOf("value" to "admin")).status, owner.lastBody)
        val orgAdmin = fixture.felix
        assertEquals(HttpStatusCode.OK, orgAdmin.get("/admin").status)
        assertTrue("Server administration" !in orgAdmin.lastBody && "Organization · Admin" in orgAdmin.lastBody, "no server sections for an Admin")
        assertEquals(HttpStatusCode.NotFound, orgAdmin.get("/admin/backups").status)
        assertEquals(HttpStatusCode.NotFound, fixture.gina.get("/admin").status)
        // A workspace through the form, then Private; the organization's settings switch.
        orgAdmin.get("/admin/workspaces?dialog=new")
        assertEquals(HttpStatusCode.SeeOther, orgAdmin.post("/admin/workspaces", mapOf("name" to "Research", "access" to "closed")).status, orgAdmin.lastBody)
        val workspace = fixture.accounts.workspaces.ofOrganization(io.hiki.core.access.OrgId(fixture.orgId)).single { it.name == "Research" }
        orgAdmin.get("/admin/workspaces")
        assertEquals(HttpStatusCode.SeeOther, orgAdmin.post("/admin/workspaces/${workspace.id}/access", mapOf("value" to "private")).status)
        assertEquals(io.hiki.core.access.OrgAccess.Private, fixture.accounts.workspaces.registered(workspace.id)!!.orgAccess)
        orgAdmin.get("/admin/settings")
        assertEquals(HttpStatusCode.SeeOther, orgAdmin.post("/admin/settings", mapOf("key" to "allowGuests", "value" to "false")).status)
        assertEquals(false, fixture.accounts.organizations.organization(io.hiki.core.access.OrgId(fixture.orgId))!!.settings.allowGuests)
        // Moving to the trash asks "Confirm it's you" first and changes nothing before.
        forgetRecentAuth(fixture)
        orgAdmin.get("/admin/workspaces")
        assertEquals(HttpStatusCode.Forbidden, orgAdmin.post("/admin/workspaces/${workspace.id}/trash", emptyMap()).status)
        assertTrue("Confirm it’s you" in orgAdmin.lastBody)
        assertTrue(fixture.accounts.workspaces.registered(workspace.id) != null)
        // Item 14: there is no Organizations area, no way to create or delete one.
        assertEquals(HttpStatusCode.NotFound, fixture.adminAccount.get("/admin/organizations").status)
        for (path in listOf("/admin/organizations", "/admin/o/${fixture.orgId}/delete", "/admin/delete")) {
            owner.get("/admin/settings") // a page with the form token
            val status = owner.post(path, mapOf("name" to "Family", "owner" to "felix")).status
            assertTrue(!status.isSuccess() && status != HttpStatusCode.SeeOther, "$path → $status")
        }
        assertEquals(listOf(fixture.orgId), fixture.accounts.organizations.all().map { it.id.value })
    }
}
