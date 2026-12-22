package io.hiki.server.access

import io.hiki.core.accounts.MembersResponse
import io.hiki.core.accounts.PeopleResponse
import io.hiki.core.accounts.WorkspacesResponse
import io.hiki.core.sync.SyncApi
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The members API (A9, "UI-facing API" Members, M8.4b): who sees what, who may change what, and the refusals. */
class WorkspaceMembersTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun membersRolesGuestsAndRefusals() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspaceA = fixture.workspaceA
        val membersPath = SyncApi.workspaceMembersPath(workspaceA)

        // The admin (the organization's Owner: A is a shared workspace of it since M9.2's fixture) sees the implicit Admin
        // first, the members, the guests with their reach, and last activity.
        assertEquals(HttpStatusCode.OK, fixture.admin.request(HttpMethod.Get, membersPath).status)
        val forAdmin = json.decodeFromString(MembersResponse.serializer(), fixture.admin.lastBody)
        assertTrue(forAdmin.canAdminister)
        assertEquals("orgAdmin", forAdmin.members.first().roleSource)
        assertEquals(fixture.adminId.value, forAdmin.members.first().userId)
        val maria = forAdmin.members.single { it.username == "maria" }
        assertEquals("editor", maria.role)
        assertEquals("direct", maria.roleSource)
        assertEquals(fixture.adminId.value, maria.addedBy)
        assertTrue(forAdmin.members.none { it.username == "gina" }, "a guest isn't a member")
        val gina = forAdmin.guests.single { it.username == "gina" }
        assertTrue(gina.pagesVisible >= 1 && gina.pagesEditable == 0, "$gina")

        // A member sees the members, not the guests, no activity, and can't change anything.
        assertEquals(HttpStatusCode.OK, fixture.maria.request(HttpMethod.Get, membersPath).status)
        val forMember = json.decodeFromString(MembersResponse.serializer(), fixture.maria.lastBody)
        assertTrue(!forMember.canAdminister && forMember.guests.isEmpty() && forMember.members.all { it.lastActiveAt == null })
        assertEquals(HttpStatusCode.Forbidden, fixture.maria.json(HttpMethod.Patch, SyncApi.workspaceMemberPath(workspaceA, fixture.mariaId.value), """{"role":"admin"}""").status)
        assertTrue("needsWorkspaceAdmin" in fixture.maria.lastBody, fixture.maria.lastBody)
        assertEquals(HttpStatusCode.Forbidden, fixture.maria.json(HttpMethod.Post, membersPath, """{"username":"no-such-user","role":"viewer"}""").status, "no username probing for non-admins")
        assertEquals(HttpStatusCode.Forbidden, fixture.maria.json(HttpMethod.Post, membersPath, """{"username":"felix","role":"viewer"}""").status)

        // The implicit Admin's role ("Admins via Canary org") can't be changed or removed here.
        val ownerPath = SyncApi.workspaceMemberPath(workspaceA, fixture.adminId.value)
        assertEquals(HttpStatusCode.Conflict, fixture.admin.json(HttpMethod.Patch, ownerPath, """{"role":"viewer"}""").status)
        assertTrue("orgAdminRole" in fixture.admin.lastBody)
        assertEquals(HttpStatusCode.Conflict, fixture.admin.request(HttpMethod.Delete, ownerPath).status)

        // Bad input and unknown people.
        assertEquals(HttpStatusCode.BadRequest, fixture.admin.json(HttpMethod.Post, membersPath, """{"username":"felix","role":"owner"}""").status)
        assertEquals(HttpStatusCode.BadRequest, fixture.admin.json(HttpMethod.Post, membersPath, """{"username":"felix","role":"commenter"}""").status, "reserved (A13)")
        assertEquals(HttpStatusCode.NotFound, fixture.admin.json(HttpMethod.Post, membersPath, """{"username":"nobody-here","role":"viewer"}""").status)
        assertEquals(HttpStatusCode.NotFound, fixture.admin.request(HttpMethod.Delete, SyncApi.workspaceMemberPath(workspaceA, fixture.felixId.value)).status, "not a member")

        // Adding Felix lists A for him as a member, with his role.
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Post, membersPath, """{"username":"felix","role":"viewer"}""").status)
        assertEquals(HttpStatusCode.OK, fixture.felix.request(HttpMethod.Get, SyncApi.WORKSPACES_PATH).status)
        val felixWorkspaces = json.decodeFromString(WorkspacesResponse.serializer(), fixture.felix.lastBody).workspaces
        val listed = felixWorkspaces.single { it.id == workspaceA }
        assertEquals("member", listed.relation)
        assertEquals("viewer", listed.role)
        assertTrue(!listed.ownedByMe && felixWorkspaces.single { it.id == fixture.workspaceB }.ownedByMe)
        assertEquals(HttpStatusCode.OK, fixture.felix.workspaceFeed(workspaceA).status)

        // People picker: members by prefix, plus an exact username; never for guests.
        assertEquals(HttpStatusCode.OK, fixture.admin.request(HttpMethod.Get, "${SyncApi.WORKSPACE_PREFIX}/$workspaceA/people?query=ma").status)
        val people = json.decodeFromString(PeopleResponse.serializer(), fixture.admin.lastBody).people
        assertEquals(listOf("maria"), people.map { it.username })
        fixture.admin.request(HttpMethod.Get, "${SyncApi.WORKSPACE_PREFIX}/$workspaceA/people?query=gina")
        // M8.5: someone who already has page access here is a guest of the workspace (PersonKinds.GUEST).
        assertEquals(listOf("guest"), json.decodeFromString(PeopleResponse.serializer(), fixture.admin.lastBody).people.map { it.kind })
        assertEquals(HttpStatusCode.NotFound, fixture.gina.request(HttpMethod.Get, "${SyncApi.WORKSPACE_PREFIX}/$workspaceA/people?query=ma").status)

        // Page access for a guest: an unknown user and a hidden page read the same.
        val unknownUser = pageAccessPath(workspaceA, fixture.canaryWorkspace.shared, io.hiki.core.access.UserId("0190f0f0-0000-7000-8000-00000000beef"))
        assertEquals(HttpStatusCode.NotFound, fixture.admin.json(HttpMethod.Put, unknownUser, """{"level":"view"}""").status)
        assertEquals(HttpStatusCode.NotFound, fixture.gina.json(HttpMethod.Put, pageAccessPath(workspaceA, fixture.canaryWorkspace.hidden, fixture.felixId), """{"level":"view"}""").status)
        assertEquals(HttpStatusCode.Forbidden, fixture.gina.json(HttpMethod.Put, pageAccessPath(workspaceA, fixture.canaryWorkspace.shared, fixture.felixId), """{"level":"view"}""").status)
        assertTrue("needsFullAccess" in fixture.gina.lastBody, fixture.gina.lastBody)
    }

    /** Item 14: "New workspace" makes a shared workspace of the server's organization; the personal one stays the only one. */
    @Test
    fun aNewWorkspaceIsASharedWorkspaceOfTheOrganization() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val created = fixture.felix.json(HttpMethod.Post, SyncApi.WORKSPACES_PATH, """{"name":"  Side project  "}""")
        assertEquals(HttpStatusCode.Created, created.status, fixture.felix.lastBody)
        val summary = Json.parseToJsonElement(fixture.felix.lastBody) as kotlinx.serialization.json.JsonObject
        assertEquals("\"Side project\"", summary["name"].toString())
        assertEquals("\"org\"", summary["ownerKind"].toString())
        assertEquals("\"${fixture.orgId}\"", summary["organizationId"].toString())
        assertEquals("\"admin\"", summary["role"].toString(), "the Member who creates it is its Admin")
        val newId = summary["id"].toString().trim('"')
        assertTrue(newId in fixture.felix.workspaceIds())
        assertEquals(HttpStatusCode.OK, fixture.felix.workspaceFeed(newId).status)
        assertEquals(HttpStatusCode.OK, fixture.admin.workspaceFeed(newId).status, "the organization's Owner is an Admin of its workspaces (A30)")
        assertEquals(HttpStatusCode.NotFound, fixture.gina.workspaceFeed(newId).status, "a guest isn't in it")
        assertEquals(1, fixture.accounts.workspaces.ownedBy(fixture.felixId).size, "no second personal workspace")
        // A guest can't create one; another organization's id is unknown.
        assertEquals(HttpStatusCode.NotFound, fixture.gina.json(HttpMethod.Post, SyncApi.WORKSPACES_PATH, """{"name":"Mine"}""").status)
        assertEquals(HttpStatusCode.NotFound, fixture.felix.json(HttpMethod.Post, SyncApi.WORKSPACES_PATH, """{"name":"Elsewhere","organizationId":"0190f0f0-0000-7000-8000-00000000beef"}""").status)
        assertEquals(HttpStatusCode.BadRequest, fixture.felix.json(HttpMethod.Post, SyncApi.WORKSPACES_PATH, """{"name":"   "}""").status)
        assertEquals(HttpStatusCode.BadRequest, fixture.felix.json(HttpMethod.Post, SyncApi.WORKSPACES_PATH, """{"name":"${"x".repeat(101)}"}""").status)
    }
}
