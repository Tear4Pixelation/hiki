package io.hiki.server.access

import io.hiki.core.sync.SyncApi
import io.hiki.server.AdminPanelKey
import io.hiki.server.accounts.Actor
import io.hiki.server.accounts.Browser
import io.hiki.server.admin.AdminChange
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The Owners' and Admins' Groups and Invite links areas, People's Blocked sections and the "Members may create groups"
 * switch (ui-groups.md §3, §4.1; accounts.md §7a GR-M5; ui-admin-merged.md §2: one admin area at `/admin/…`), served to
 * the organization's Owners and Admins only, with their own accounts (the admin account doesn't get them).
 */
class AdminOrgGroupPagesTest {
    private suspend fun Browser.page(path: String): HttpStatusCode = get(path).status

    @Test
    fun ownersManageGroupsInviteLinksAndBlocksFromTheOneAdminArea() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val panel = fixture.builder.application.attributes[AdminPanelKey]
        // Maria, a member, becomes an Owner (the fixture's admin runs the server: it sees no organization pages).
        assertIs<AdminChange.Done>(panel.directory.makeOwner(Actor.Person(fixture.adminId, null), fixture.mariaId, null))
        val owner = fixture.maria
        // The areas exist for the Owner and are 404 for a Member and for the admin account.
        for (path in listOf("/admin/groups", "/admin/invite-links", "/admin/people?filter=blocked")) {
            assertEquals(HttpStatusCode.OK, owner.page(path), path)
            assertEquals(HttpStatusCode.NotFound, fixture.felix.page(path), path)
            assertEquals(HttpStatusCode.NotFound, fixture.adminAccount.page(path), "the admin account: $path")
        }
        owner.get("/admin/groups")
        assertTrue("Canary group" in owner.lastBody, owner.lastBody)
        // New group with a member, from the served dialog's form.
        owner.get("/admin/groups?dialog=new")
        val created = owner.post("/admin/groups", mapOf("name" to "Design", "members" to "felix", "managers" to ""))
        assertEquals(HttpStatusCode.SeeOther, created.status, owner.lastBody)
        val groupPath = created.headers[HttpHeaders.Location]!!.substringBefore('?')
        assertTrue(groupPath.startsWith("/admin/groups/"), groupPath)
        assertEquals(HttpStatusCode.OK, owner.page(groupPath))
        assertTrue("Design" in owner.lastBody && "@felix" in owner.lastBody, owner.lastBody)
        assertEquals(HttpStatusCode.NotFound, fixture.felix.page(groupPath), "a Member doesn't get the admin page")
        // Delete shows What changes first.
        assertEquals(HttpStatusCode.OK, owner.page("$groupPath?dialog=delete"))
        assertTrue("Delete Design?" in owner.lastBody, owner.lastBody)
        // A new invite link: the answer shows its address once; its page then has Copy and the uses.
        owner.get("/admin/invite-links?dialog=new")
        val linkCreated = owner.post("/admin/invite-links", mapOf("orgRole" to "member", "group" to groupPath.substringAfterLast('/'), "maxUses" to "10", "days" to "7"))
        assertEquals(HttpStatusCode.OK, linkCreated.status, owner.lastBody)
        assertTrue("Invite link created" in owner.lastBody && "https://hiki.test/join/" in owner.lastBody, owner.lastBody)
        val linkPath = Regex("""href="(/admin/invite-links/[0-9a-f-]{36})"""").find(owner.lastBody)!!.groupValues[1]
        assertEquals(HttpStatusCode.OK, owner.page(linkPath))
        assertTrue("0 of 10 used" in owner.lastBody && "Design" in owner.lastBody, owner.lastBody)
        assertEquals(HttpStatusCode.SeeOther, owner.post("$linkPath/limits", mapOf("maxUses" to "25", "days" to "")).status, owner.lastBody)
        owner.get(linkPath)
        assertTrue("0 of 25 used" in owner.lastBody, owner.lastBody)
        assertEquals(HttpStatusCode.SeeOther, owner.post("$linkPath/revoke", emptyMap()).status)
        owner.get(linkPath)
        assertTrue("This link is revoked" in owner.lastBody)
        // Block from People, then Unblock from People's Blocked section.
        assertEquals(HttpStatusCode.OK, owner.page("/admin/people?dialog=block&user=${fixture.felixId.value}"))
        assertTrue("Block Felix from Canary org?" in owner.lastBody, owner.lastBody)
        assertEquals(HttpStatusCode.SeeOther, owner.post("/admin/blocks/${fixture.felixId.value}", mapOf("note" to "")).status, owner.lastBody)
        assertEquals(HttpStatusCode.NotFound, fixture.felix.get("/api/v1/orgs/${fixture.orgId}/groups").status)
        owner.get("/admin/people?filter=blocked")
        assertTrue("Felix" in owner.lastBody, owner.lastBody)
        assertEquals(HttpStatusCode.SeeOther, owner.post("/admin/blocks/${fixture.felixId.value}/unblock", emptyMap()).status)
        assertEquals(HttpStatusCode.OK, fixture.felix.get("/api/v1/orgs/${fixture.orgId}/groups").status)
        // A workspace block shows under "Blocked in one workspace" and is lifted there too.
        val admin = fixture.admin
        assertEquals(HttpStatusCode.Created, admin.json(HttpMethod.Post, SyncApi.WORKSPACES_PATH, """{"name":"Engineering","organizationId":"${fixture.orgId}","orgAccess":"open"}""").status)
        val workspace = Json.parseToJsonElement(admin.lastBody).jsonObject["id"]!!.jsonPrimitive.content
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Put, "${SyncApi.WORKSPACE_PREFIX}/$workspace/blocks/${fixture.felixId.value}", "{}").status, admin.lastBody)
        owner.get("/admin/people?filter=blocked")
        assertTrue("Engineering" in owner.lastBody, owner.lastBody)
        assertEquals(HttpStatusCode.SeeOther, owner.post("/admin/workspaces/$workspace/blocks/${fixture.felixId.value}/unblock", emptyMap()).status, owner.lastBody)
        owner.get("/admin/people?filter=blocked")
        assertFalse("Engineering" in owner.lastBody.substringAfter("Blocked in one workspace"))
        // Settings → Members may create groups.
        owner.get("/admin/settings")
        assertTrue("Members may create groups" in owner.lastBody)
        assertEquals(HttpStatusCode.SeeOther, owner.post("/admin/settings", mapOf("key" to "membersMayCreateGroups", "value" to "true")).status)
        assertEquals(HttpStatusCode.Created, fixture.felix.json(HttpMethod.Post, "/api/v1/orgs/${fixture.orgId}/groups", """{"name":"Felix's group"}""").status, fixture.felix.lastBody)
        // Promote a workspace group.
        assertEquals(HttpStatusCode.Created, admin.json(HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/$workspace/groups", """{"name":"Reviewers"}""").status)
        val reviewers = Json.parseToJsonElement(admin.lastBody).jsonObject["id"]!!.jsonPrimitive.content
        owner.get("/admin/groups?dialog=promote&group=$reviewers")
        assertTrue("Make Reviewers a Canary org group?" in owner.lastBody, owner.lastBody)
        assertEquals(HttpStatusCode.SeeOther, owner.post("/admin/groups/$reviewers/promote", emptyMap()).status, owner.lastBody)
        assertEquals(HttpStatusCode.OK, admin.get("/api/v1/groups/$reviewers").status)
        assertEquals("org", Json.parseToJsonElement(admin.lastBody).jsonObject["summary"]!!.jsonObject["scope"]!!.jsonObject["kind"]!!.jsonPrimitive.content)
    }

    @Test
    fun peopleInvitesNewPeopleAndMakesAFormerMemberAMemberAgain() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val panel = fixture.builder.application.attributes[AdminPanelKey]
        assertIs<AdminChange.Done>(panel.directory.makeOwner(Actor.Person(fixture.adminId, null), fixture.mariaId, null))
        val owner = fixture.maria
        // Every account that joins is a member (item 14): the page action is Invite, there's no "Add people" by username.
        assertEquals(HttpStatusCode.OK, owner.page("/admin/people"))
        assertTrue("Invite" in owner.lastBody, owner.lastBody)
        assertFalse("Add people" in owner.lastBody || "dialog=add\"" in owner.lastBody, owner.lastBody)
        // Gina left the organization (an ordinary account, not a guest account): her guest row has Make member.
        val guests = owner.lastBody.substringAfter("section-title\">Guests<")
        assertTrue("dialog=make-member&amp;user=${fixture.ginaId.value}" in guests, guests)
        assertEquals(HttpStatusCode.OK, owner.page("/admin/people?dialog=make-member&user=${fixture.ginaId.value}"))
        assertTrue("joins Canary org again as a Member" in owner.lastBody, owner.lastBody)
        val made = owner.post("/admin/guests/${fixture.ginaId.value}/make-member", emptyMap())
        assertEquals(HttpStatusCode.SeeOther, made.status, owner.lastBody)
        assertEquals("member", fixture.accounts.organizations.roleOf(io.hiki.core.access.OrgId(fixture.orgId), fixture.ginaId)?.wireName)
        owner.get("/admin/people")
        assertFalse("@gina" in owner.lastBody.substringAfter("section-title\">Guests<"), owner.lastBody)
        // Already a member: 409.
        assertEquals(HttpStatusCode.Conflict, owner.post("/admin/guests/${fixture.ginaId.value}/make-member", emptyMap()).status)
    }
}
