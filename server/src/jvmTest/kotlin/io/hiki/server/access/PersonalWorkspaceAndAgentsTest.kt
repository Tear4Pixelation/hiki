package io.hiki.server.access

import io.hiki.core.access.AccessCommand
import io.hiki.core.access.WorkspaceRole
import io.hiki.core.sync.SyncApi
import io.hiki.server.accounts.Browser
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days

/**
 * M9.2 and M9.3 on a real hosted server (docs/accounts.md items 15–18; ui-agents.md §1, §2): a personal workspace gives
 * roles to nobody but its owner (every role route refuses, old rows count for nothing), its "Who has access" listing,
 * the one Add for people and groups with its Undo, the "May add agents" switches and permission, and invite links
 * carrying the switch. The fixture's A is a shared workspace of the server's organization; B is Felix's personal one.
 */
class PersonalWorkspaceAndAgentsTest {
    private fun body(browser: Browser): JsonObject = Json.parseToJsonElement(browser.lastBody).jsonObject

    private fun JsonObject.text(key: String): String? = this[key]?.jsonPrimitive?.content

    private suspend fun Browser.share(workspace: String, pageId: io.hiki.core.model.PageId, subjectKind: String, subjectId: String, level: String): HttpStatusCode = json(
        HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/$workspace/access/commands",
        """{"commands":[{"kind":"setEntry","pageId":"${pageId.value}","subject":{"kind":"$subjectKind","id":"$subjectId"},"level":"$level"}]}""",
    ).status

    private fun refusedPersonal(browser: Browser, status: HttpStatusCode, what: String) {
        assertEquals(HttpStatusCode.Conflict, status, "$what: ${browser.lastBody}")
        assertTrue("personalWorkspace" in browser.lastBody, "$what: ${browser.lastBody}")
    }

    @Test
    fun aPersonalWorkspaceRefusesRolesAndIgnoresOldRows() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val felix = fixture.felix
        val personal = "${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceB}"
        refusedPersonal(felix, felix.json(HttpMethod.Post, "$personal/members", """{"username":"maria","role":"editor"}""").status, "add a member")
        refusedPersonal(felix, felix.json(HttpMethod.Patch, "$personal/members/${fixture.mariaId.value}", """{"role":"viewer"}""").status, "change a role")
        refusedPersonal(felix, felix.json(HttpMethod.Put, "$personal/members/groups/${fixture.orgGroupId}", """{"role":"viewer"}""").status, "a group's role")
        refusedPersonal(felix, felix.json(HttpMethod.Post, "$personal/members/add", """{"people":["${fixture.mariaId.value}"],"role":"viewer"}""").status, "the Add")
        refusedPersonal(felix, felix.json(HttpMethod.Put, "$personal/members/${fixture.mariaId.value}/may-add-agents", """{"allowed":true}""").status, "a switch")
        val expires = (fixture.server.clock.now() + 7.days).toEpochMilliseconds()
        refusedPersonal(felix, felix.json(HttpMethod.Post, "$personal/invite-links", """{"role":"editor","maxUses":5,"expiresAt":$expires}""").status, "a link with a role")
        // A personal group's link (No role) is fine.
        assertEquals(HttpStatusCode.Created, felix.json(HttpMethod.Post, "$personal/groups", """{"name":"Family"}""").status, felix.lastBody)
        val family = body(felix).text("id")!!
        assertEquals(HttpStatusCode.Created, felix.json(HttpMethod.Post, "$personal/invite-links", """{"groups":["$family"],"maxUses":5,"expiresAt":$expires}""").status, felix.lastBody)
        // The members list says it is personal: only the owner.
        assertEquals(HttpStatusCode.OK, felix.get("$personal/members").status)
        assertEquals(true, body(felix)["personal"]?.jsonPrimitive?.boolean)
        assertEquals(listOf(fixture.felixId.value), body(felix)["members"]!!.jsonArray.map { it.jsonObject.text("userId") })
        // A row written before M9.2 counts for nothing: Maria reads nothing of B.
        val open = fixture.open(fixture.workspaceB)
        open.service.applyAccessCommand("u:${fixture.felixId.value}", AccessCommand.SetMember(fixture.mariaId, WorkspaceRole.Editor), preAuthorized = true)
        assertEquals(HttpStatusCode.NotFound, fixture.maria.workspaceFeed(fixture.workspaceB).status)
        assertEquals(emptyList(), fixture.leaks(fixture.maria.lastBody, { false }, mayHaveWorkspaceB = false))
        // The owner may add agents there; nobody else.
        assertEquals(HttpStatusCode.OK, felix.get("$personal/agents/permission").status)
        assertEquals("admin", body(felix).text("source"))
        assertEquals(true, body(felix)["mayAddAgents"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun whoHasAccessListsPeopleAndGroupsWithTheirPages() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val felix = fixture.felix
        val personal = "${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceB}"
        assertEquals(HttpStatusCode.Created, felix.json(HttpMethod.Post, "$personal/groups", """{"name":"Family"}""").status, felix.lastBody)
        val family = body(felix).text("id")!!
        assertEquals(HttpStatusCode.OK, felix.share(fixture.workspaceB, fixture.workspaceBPage, "user", fixture.mariaId.value, "edit"), felix.lastBody)
        assertEquals(HttpStatusCode.OK, felix.share(fixture.workspaceB, fixture.workspaceBPage, "group", fixture.orgGroupId, "view"), felix.lastBody)
        assertEquals(HttpStatusCode.OK, felix.get("$personal/access/holders").status, felix.lastBody)
        val holders = body(felix)
        assertEquals(true, holders["personal"]!!.jsonPrimitive.boolean)
        assertFalse("personalGroupSharing" in holders, "M9.7 removed the setting and its field")
        val maria = holders["people"]!!.jsonArray.map { it.jsonObject }.single()
        assertEquals("maria", maria.text("username"))
        assertEquals(1, maria["pageCount"]!!.jsonPrimitive.int)
        assertEquals(1, maria["editableCount"]!!.jsonPrimitive.int)
        assertEquals(fixture.workspaceBPage.value, maria["pages"]!!.jsonArray.single().jsonObject.text("pageId"))
        // The Pages dialog of one holder.
        assertEquals(HttpStatusCode.OK, felix.get("$personal/access/holders/users/${fixture.mariaId.value}/pages").status, felix.lastBody)
        assertEquals("edit", body(felix)["pages"]!!.jsonArray.single().jsonObject.text("level"))
        assertEquals(HttpStatusCode.OK, felix.get("$personal/access/holders/groups/${fixture.orgGroupId}/pages").status, felix.lastBody)
        assertEquals(true, body(felix)["pages"]!!.jsonArray.single().jsonObject["explicit"]!!.jsonPrimitive.boolean)
        assertEquals(HttpStatusCode.NotFound, felix.get("$personal/access/holders/users/${fixture.ginaId.value}/pages").status, "no page of B")
        assertEquals(HttpStatusCode.NotFound, fixture.maria.get("$personal/access/holders/users/${fixture.mariaId.value}/pages").status)
        val groups = holders["groups"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf(family, fixture.orgGroupId), groups.map { it["group"]!!.jsonObject.text("id") }, "personal groups first, then the server's")
        assertEquals(listOf(0, 1), groups.map { it["pageCount"]!!.jsonPrimitive.int })
        // Nobody else gets the list: Maria (who has a page there) 404, the organization's Owner 404.
        assertEquals(HttpStatusCode.NotFound, fixture.maria.get("$personal/access/holders").status)
        assertEquals(HttpStatusCode.NotFound, fixture.admin.get("$personal/access/holders").status)
        // In a shared workspace: Admins only.
        assertEquals(HttpStatusCode.OK, fixture.admin.get("${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceA}/access/holders").status, fixture.admin.lastBody)
        assertTrue(body(fixture.admin)["people"]!!.jsonArray.any { it.jsonObject.text("username") == "gina" }, fixture.admin.lastBody)
        assertEquals(HttpStatusCode.Forbidden, fixture.maria.get("${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceA}/access/holders").status)
    }

    @Test
    fun oneAddGivesPeopleAndGroupsARoleAndTheSwitchAndUndoTakesItBack() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val admin = fixture.admin
        val shared = "${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceA}"
        assertEquals(HttpStatusCode.Created, admin.json(HttpMethod.Post, "$shared/groups", """{"name":"Reviewers"}""").status, admin.lastBody)
        val reviewers = body(admin).text("id")!!
        val request = """{"people":["${fixture.felixId.value}"],"groups":["${fixture.orgGroupId}","$reviewers"],"role":"editor","mayAddAgents":true}"""
        // What changes first: Felix gains A's pages.
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Post, "$shared/members/add/preview", request).status, admin.lastBody)
        assertTrue(body(admin)["changes"]!!.jsonArray.any { it.jsonObject["pagesGained"]!!.jsonPrimitive.int > 0 }, admin.lastBody)
        // Only Admins add.
        assertEquals(HttpStatusCode.Forbidden, fixture.maria.json(HttpMethod.Post, "$shared/members/add", request).status)
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Post, "$shared/members/add", request).status, admin.lastBody)
        val added = body(admin)
        val applied = added["applied"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("editor", "editor", "editor"), applied.map { it.text("role") })
        val undo = added["undo"]!!.jsonArray
        assertTrue(undo.all { it.jsonObject["role"] == null && it.jsonObject["mayAddAgents"]?.jsonPrimitive?.boolean != true }, "nothing before: $undo")
        val felixRow = added["members"]!!.jsonObject["members"]!!.jsonArray.map { it.jsonObject }.single { it.text("username") == "felix" }
        assertEquals("editor", felixRow.text("role"))
        assertEquals(true, felixRow["mayAddAgents"]!!.jsonPrimitive.boolean)
        assertEquals("direct", felixRow.text("mayAddAgentsSource"))
        // Felix: an Editor of A who may add agents (metadata and the permission route agree).
        assertEquals(HttpStatusCode.OK, fixture.felix.get(shared).status)
        assertEquals("editor", body(fixture.felix).text("role"))
        assertEquals(true, body(fixture.felix)["mayAddAgents"]!!.jsonPrimitive.boolean)
        // Both groups have the role and the switch (organization and workspace groups alike).
        assertEquals(HttpStatusCode.OK, admin.get("$shared/groups").status)
        val rows = (body(admin)["own"]!!.jsonArray + body(admin)["organization"]!!.jsonArray).map { it.jsonObject }
        for (groupId in listOf(fixture.orgGroupId, reviewers)) {
            val row = rows.single { it["group"]!!.jsonObject.text("id") == groupId }
            assertEquals("editor", row.text("role"), "$row")
            assertEquals(true, row["mayAddAgents"]!!.jsonPrimitive.boolean, "$row")
        }
        // Audited.
        val events = fixture.accounts.organizations.auditEvents(io.hiki.core.access.OrgId(fixture.orgId), limit = 100).map { it.second.action }
        assertTrue("workspace.memberAdded" in events && "group.roleSet" in events && "workspace.mayAddAgentsSet" in events, "$events")
        // Undo: previewable, then everything as before.
        val undoBody = """{"changes":$undo}"""
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Post, "$shared/members/set/preview", undoBody).status, admin.lastBody)
        assertTrue(body(admin)["changes"]!!.jsonArray.any { it.jsonObject["pagesLost"]!!.jsonPrimitive.int > 0 }, admin.lastBody)
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Post, "$shared/members/set", undoBody).status, admin.lastBody)
        assertTrue(body(admin)["members"]!!.jsonArray.none { it.jsonObject.text("username") == "felix" })
        assertEquals(HttpStatusCode.NotFound, fixture.felix.workspaceFeed(fixture.workspaceA).status)
        val access = fixture.open(fixture.workspaceA).service.accessSnapshot.tree.access
        assertTrue(access.mayAddAgents.isEmpty() && access.groupRoles.isEmpty(), "${access.mayAddAgents} ${access.groupRoles}")
        // No role: someone with only the switch, no workspace role.
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Post, "$shared/members/add", """{"people":["${fixture.ginaId.value}"],"mayAddAgents":true}""").status, admin.lastBody)
        assertEquals(HttpStatusCode.OK, fixture.gina.get("$shared/agents/permission").status)
        assertEquals(true, body(fixture.gina)["mayAddAgents"]!!.jsonPrimitive.boolean, "Gina, the organization's guest with a page, holds the switch")
        assertEquals(null, fixture.open(fixture.workspaceA).service.accessSnapshot.tree.access.members[fixture.ginaId], "no role")
        // Bad requests.
        assertEquals(HttpStatusCode.BadRequest, admin.json(HttpMethod.Post, "$shared/members/add", """{"people":["${fixture.felixId.value}"],"role":"owner"}""").status)
        assertEquals(HttpStatusCode.NotFound, admin.json(HttpMethod.Post, "$shared/members/add", """{"groups":["0190f0f0-0000-7000-8000-00000000beef"],"role":"viewer"}""").status)
    }

    @Test
    fun mayAddAgentsSwitchesPermissionAndInviteLinks() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val admin = fixture.admin
        val shared = "${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceA}"
        // Maria, an Editor without the switch: no.
        assertEquals(HttpStatusCode.OK, fixture.maria.get("$shared/agents/permission").status)
        assertEquals(false, body(fixture.maria)["mayAddAgents"]!!.jsonPrimitive.boolean)
        assertEquals("noPermission", body(fixture.maria).text("reason"))
        // Only Admins switch it; an Admin's is static.
        assertEquals(HttpStatusCode.Forbidden, fixture.maria.json(HttpMethod.Put, "$shared/members/${fixture.mariaId.value}/may-add-agents", """{"allowed":true}""").status)
        assertEquals(HttpStatusCode.Conflict, admin.json(HttpMethod.Put, "$shared/members/${fixture.adminId.value}/may-add-agents", """{"allowed":false}""").status)
        assertTrue("adminsAlways" in admin.lastBody, admin.lastBody)
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Put, "$shared/members/${fixture.mariaId.value}/may-add-agents", """{"allowed":true}""").status, admin.lastBody)
        assertEquals(true, body(admin)["mayAddAgents"]!!.jsonPrimitive.boolean)
        assertEquals(HttpStatusCode.OK, fixture.maria.get("$shared/agents/permission").status)
        assertEquals("direct", body(fixture.maria).text("source"))
        assertEquals(HttpStatusCode.OK, admin.get("$shared/members/${fixture.mariaId.value}").status, admin.lastBody)
        assertEquals(true, body(admin)["directMayAddAgents"]!!.jsonPrimitive.boolean)
        // Through a group: Felix in the organization's group, the group with a role and the switch.
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Post, "/api/v1/groups/${fixture.orgGroupId}/members", """{"username":"felix"}""").status, admin.lastBody)
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Put, "$shared/members/groups/${fixture.orgGroupId}", """{"role":"viewer","mayAddAgents":true}""").status, admin.lastBody)
        assertEquals(HttpStatusCode.OK, fixture.felix.get("$shared/agents/permission").status, fixture.felix.lastBody)
        assertEquals("group", body(fixture.felix).text("source"))
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Put, "$shared/members/groups/${fixture.orgGroupId}/may-add-agents", """{"allowed":false}""").status, admin.lastBody)
        fixture.felix.get("$shared/agents/permission")
        assertEquals(false, body(fixture.felix)["mayAddAgents"]!!.jsonPrimitive.boolean)
        // A block beats it.
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Put, "$shared/blocks/${fixture.mariaId.value}", "{}").status, admin.lastBody)
        assertEquals(false, fixture.open(fixture.workspaceA).let { (it.principals as io.hiki.server.AccountPrincipals).mayAddAgents(fixture.mariaId, it.service.accessSnapshot.tree.access) })
        assertEquals(HttpStatusCode.OK, admin.request(HttpMethod.Delete, "$shared/blocks/${fixture.mariaId.value}").status)

        // An invite link carries the switch: whoever joins through it may add agents.
        val expires = (fixture.server.clock.now() + 7.days).toEpochMilliseconds()
        assertEquals(HttpStatusCode.Created, admin.json(HttpMethod.Post, "$shared/invite-links", """{"role":"viewer","mayAddAgents":true,"maxUses":5,"expiresAt":$expires}""").status, admin.lastBody)
        val link = body(admin)
        assertEquals(true, link["link"]!!.jsonObject["mayAddAgents"]!!.jsonPrimitive.boolean)
        val token = link["url"]!!.jsonPrimitive.content.substringAfterLast('/')
        val olga = fixture.newUser("olga", "192.0.2.91")
        assertEquals(HttpStatusCode.OK, olga.get("/join/$token").status, olga.lastBody)
        assertEquals(HttpStatusCode.SeeOther, olga.post("/join/$token", emptyMap()).status, olga.lastBody)
        assertEquals(HttpStatusCode.OK, olga.get("$shared/agents/permission").status, olga.lastBody)
        assertEquals(true, body(olga)["mayAddAgents"]!!.jsonPrimitive.boolean)
        assertEquals("direct", body(olga).text("source"))
        // Organization links don't carry it.
        assertEquals(
            HttpStatusCode.Conflict,
            admin.json(HttpMethod.Post, "/api/v1/orgs/${fixture.orgId}/invite-links", """{"orgRole":"member","mayAddAgents":true,"maxUses":5,"expiresAt":$expires}""").status,
        )
    }
}
