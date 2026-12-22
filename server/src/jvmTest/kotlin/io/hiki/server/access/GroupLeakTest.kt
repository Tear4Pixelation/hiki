package io.hiki.server.access

import io.hiki.core.model.PageId
import io.hiki.core.sync.SyncApi
import io.hiki.server.TestDevice
import io.hiki.server.accounts.Browser
import io.hiki.server.createPage
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Groups and blocks on a real hosted server (docs/accounts.md §7a GR3's leak table, M8.7): a group's grant reaches its
 * members and a removal purges at once (`RevocationLeakTest` category Group); groups of other scopes are unusable
 * (`WorkspaceIsolationLeakTest` category Group); group members are disclosed by GR7 only (`SessionLeakTest`, picker); the
 * reach of a group is bounded by the caller's view (`GroupReachLeakTest`); a block beats every route and reads as a
 * stranger (`BlockLeakTest`); the block policy (`BlockPolicyTest`); deletion leaves nothing behind; promotion drops
 * guests (`PromoteTest`).
 */
class GroupLeakTest {
    /** The organization of the fixture (the admin is its Owner) with Maria and Felix as Members, and one closed workspace. */
    private class Scenario(val fixture: HostedCanaryFixture, val workspace: String, val plan: PageId, val secret: PageId, val design: String) {
        val org get() = "/api/v1/orgs/${fixture.orgId}"
        val workspacePath get() = "${SyncApi.WORKSPACE_PREFIX}/$workspace"
    }

    private suspend fun scenario(fixture: HostedCanaryFixture): Scenario {
        val admin = fixture.admin
        val org = "/api/v1/orgs/${fixture.orgId}"
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Post, "$org/members", """{"username":"maria","role":"member"}""").status, admin.lastBody)
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Post, "$org/members", """{"username":"felix","role":"member"}""").status, admin.lastBody)
        assertEquals(HttpStatusCode.Created, admin.json(HttpMethod.Post, SyncApi.WORKSPACES_PATH, """{"name":"Engineering","organizationId":"${fixture.orgId}","orgAccess":"closed"}""").status, admin.lastBody)
        val workspace = Json.parseToJsonElement(admin.lastBody).jsonObject["id"]!!.jsonPrimitive.content
        val plan = PageId.generate()
        val secret = PageId.generate()
        assertEquals(HttpStatusCode.OK, admin.push(workspace, TestDevice(), createPage(plan, "PLANxTITLE"), createPage(secret, "SECRETxTITLE", key = "a1")).status, admin.lastBody)
        assertEquals(HttpStatusCode.Created, admin.json(HttpMethod.Post, "$org/groups", """{"name":"Design"}""").status, admin.lastBody)
        val design = Json.parseToJsonElement(admin.lastBody).jsonObject["id"]!!.jsonPrimitive.content
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Post, "/api/v1/groups/$design/members", """{"username":"maria"}""").status, admin.lastBody)
        return Scenario(fixture, workspace, plan, secret, design)
    }

    private suspend fun Browser.share(workspace: String, pageId: PageId, subjectKind: String, subjectId: String, level: String?): HttpStatusCode {
        val levelJson = level?.let { "\"$it\"" } ?: "null"
        return json(
            HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/$workspace/access/commands",
            """{"commands":[{"kind":"setEntry","pageId":"${pageId.value}","subject":{"kind":"$subjectKind","id":"$subjectId"},"level":$levelJson}]}""",
        ).status
    }

    private suspend fun ApplicationTestBuilder.socketThrough(
        browser: Browser,
        setUp: suspend io.ktor.client.plugins.websocket.DefaultClientWebSocketSession.() -> Unit,
        change: suspend () -> Unit,
    ): List<String> {
        val ready = CompletableDeferred<Unit>()
        val received = CompletableDeferred<List<String>>()
        coroutineScope {
            val socket = async {
                socketAs(browser) {
                    setUp()
                    ready.complete(Unit)
                    received.complete(textsWithin(1.seconds))
                }
            }
            ready.await()
            change()
            withTimeout(10.seconds) { socket.await() }
        }
        return received.await()
    }

    private fun body(browser: Browser): JsonObject = Json.parseToJsonElement(browser.lastBody).jsonObject

    @Test
    fun aGroupGrantReachesItsMembersAndARemovalPurgesAtOnce() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val scenario = scenario(fixture)
        val workspace = scenario.workspace
        assertEquals(HttpStatusCode.NotFound, fixture.maria.workspaceFeed(workspace).status, "nothing before the grant")
        assertEquals(HttpStatusCode.OK, fixture.admin.share(workspace, scenario.plan, "group", scenario.design, "edit"), fixture.admin.lastBody)
        assertTrue(workspace in fixture.maria.workspaceIds(), "a member of the group sees the workspace")
        assertEquals(HttpStatusCode.OK, fixture.maria.workspaceFeed(workspace).status)
        val feed = fixture.maria.lastBody
        assertTrue(scenario.plan.value in feed && "SECRETxTITLE" !in feed && scenario.secret.value !in feed, feed.take(500))
        assertFalse(workspace in fixture.felix.workspaceIds(), "Felix isn't in the group")
        assertEquals(HttpStatusCode.NotFound, fixture.felix.workspaceFeed(workspace).status)
        // The share dialog names the group with its scope; its members for a member caller.
        assertEquals(HttpStatusCode.OK, fixture.admin.get("${scenario.workspacePath}/pages/${scenario.plan.value}/share").status, fixture.admin.lastBody)
        val row = body(fixture.admin)["people"]!!.jsonArray.map { it.jsonObject }.single { it["subject"]!!.jsonObject["kind"]!!.jsonPrimitive.content == "group" }
        assertEquals("Design", row["name"]!!.jsonPrimitive.content)
        assertEquals("Canary org", row["groupScope"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals(listOf("maria"), row["groupMembers"]!!.jsonArray.map { it.jsonObject["username"]!!.jsonPrimitive.content })
        // Why the group can edit (ui-groups.md §2.4), and why Maria can: through the group.
        assertEquals(HttpStatusCode.OK, fixture.admin.get("${scenario.workspacePath}/pages/${scenario.plan.value}/access/explain?subject=group:${scenario.design}").status, fixture.admin.lastBody)
        assertEquals("group", body(fixture.admin)["reasons"]!!.jsonArray.first { it.jsonObject["decides"]?.jsonPrimitive?.content == "true" }.jsonObject["kind"]!!.jsonPrimitive.content)
        assertEquals(HttpStatusCode.OK, fixture.admin.get("${scenario.workspacePath}/pages/${scenario.plan.value}/access/explain?subject=user:${fixture.mariaId.value}").status)
        assertTrue("\"kind\":\"group\"" in fixture.admin.lastBody && "Design" in fixture.admin.lastBody, fixture.admin.lastBody)
        // Removal from the group: the page and the workspace are lost at once on her socket (GroupsChanged).
        val messages = socketThrough(fixture.maria, setUp = {
            send(Frame.Text("""{"open":{"workspaceId":"$workspace","pageId":"${scenario.plan.value}"}}"""))
            assertEquals("""{"opened":{"workspaceId":"$workspace","pageId":"${scenario.plan.value}"}}""", nextText())
        }) {
            assertEquals(HttpStatusCode.OK, fixture.admin.request(HttpMethod.Delete, "/api/v1/groups/${scenario.design}/members/${fixture.mariaId.value}").status, fixture.admin.lastBody)
        }
        assertTrue("""{"access":{"workspaceId":"$workspace","pageId":"${scenario.plan.value}","status":"lost"}}""" in messages, "$messages")
        assertTrue("""{"access":{"workspaceId":"$workspace","status":"lost"}}""" in messages, "$messages")
        assertEquals(HttpStatusCode.NotFound, fixture.maria.workspaceFeed(workspace).status)
        assertFalse(workspace in fixture.maria.workspaceIds())
    }

    @Test
    fun aGroupsWorkspaceRoleMakesMembersListedWithTheGroup() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val scenario = scenario(fixture)
        val path = scenario.workspacePath
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Put, "$path/members/groups/${scenario.design}", """{"role":"viewer"}""").status, fixture.admin.lastBody)
        assertEquals(HttpStatusCode.OK, fixture.maria.workspaceFeed(scenario.workspace).status)
        assertTrue(scenario.secret.value in fixture.maria.lastBody, "a Viewer through the group sees every page")
        assertEquals(HttpStatusCode.OK, fixture.admin.get("$path/members").status)
        val maria = body(fixture.admin)["members"]!!.jsonArray.map { it.jsonObject }.single { it["username"]!!.jsonPrimitive.content == "maria" }
        assertEquals("group", maria["roleSource"]!!.jsonPrimitive.content)
        assertEquals("viewer", maria["role"]!!.jsonPrimitive.content)
        assertEquals(listOf("Design"), maria["viaGroups"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content })
        // The member page: why, her groups, no direct role.
        assertEquals(HttpStatusCode.OK, fixture.admin.get("$path/members/${fixture.mariaId.value}").status, fixture.admin.lastBody)
        val detail = body(fixture.admin)
        assertTrue("group" in detail["roleReasons"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("true", detail["blockable"]!!.jsonPrimitive.content)
        // The picker: groups for members, filtered by kind.
        assertEquals(HttpStatusCode.OK, fixture.maria.get("$path/people?query=des&kind=groups").status, fixture.maria.lastBody)
        assertEquals(listOf("Design"), body(fixture.maria)["groups"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content })
        assertEquals(HttpStatusCode.OK, fixture.maria.get("$path/people?query=des&kind=people").status)
        assertTrue(body(fixture.maria)["groups"]?.jsonArray.isNullOrEmpty())
        // Lowering the group's role reaches its members; removing it ends their membership.
        assertEquals(HttpStatusCode.OK, fixture.admin.request(HttpMethod.Delete, "$path/members/groups/${scenario.design}").status, fixture.admin.lastBody)
        assertEquals(HttpStatusCode.NotFound, fixture.maria.workspaceFeed(scenario.workspace).status)
    }

    @Test
    fun groupsOfOtherScopesAreUnusableAndNeverListed() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val scenario = scenario(fixture)
        // A workspace group of Felix's personal workspace B (a personal group, item 14: no other organization exists).
        val personalPath = "${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceB}"
        assertEquals(HttpStatusCode.Created, fixture.felix.json(HttpMethod.Post, "$personalPath/groups", """{"name":"Family"}""").status, fixture.felix.lastBody)
        val family = body(fixture.felix)["id"]!!.jsonPrimitive.content
        assertEquals(HttpStatusCode.NotFound, fixture.admin.share(scenario.workspace, scenario.plan, "group", family, "view"), fixture.admin.lastBody)
        assertEquals(HttpStatusCode.NotFound, fixture.admin.json(HttpMethod.Put, "${scenario.workspacePath}/members/groups/$family", """{"role":"viewer"}""").status)
        // M9.2 (accounts.md 16, reversing GR-4): the server's groups are usable in a personal workspace, for pages only.
        val personalPage = fixture.workspaceBPage
        assertEquals(HttpStatusCode.OK, fixture.felix.share(fixture.workspaceB, personalPage, "group", scenario.design, "view"), fixture.felix.lastBody)
        assertEquals(HttpStatusCode.Conflict, fixture.felix.json(HttpMethod.Put, "$personalPath/members/groups/${scenario.design}", """{"role":"viewer"}""").status, "no roles there")
        assertEquals(HttpStatusCode.OK, fixture.felix.share(fixture.workspaceB, personalPage, "group", family, "view"), fixture.felix.lastBody)
        // A personal group stays in its own workspace: not in the organization's shared workspace A either.
        assertEquals(HttpStatusCode.NotFound, fixture.admin.share(fixture.workspaceA, fixture.canaryWorkspace.shared, "group", family, "view"))
        // The picker lists only usable groups.
        assertEquals(HttpStatusCode.OK, fixture.admin.get("${scenario.workspacePath}/people?query=d").status)
        assertEquals(listOf("Design"), body(fixture.admin)["groups"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content })
        // Someone outside the organization (Gina, a guest) gets 404 for the group and the organization's lists.
        assertEquals(HttpStatusCode.NotFound, fixture.gina.get("/api/v1/groups/${scenario.design}").status)
        assertEquals(HttpStatusCode.NotFound, fixture.gina.get("${scenario.org}/groups").status)
    }

    /**
     * M9.2 (accounts.md 16): a personal page shared with one of the server's groups reaches the group's members while
     * "Members may share personal pages with groups" is on, the owner is in the organization and the member isn't blocked
     * from it; the organization's admins never read the personal workspace (A30), not even through the group's reach.
     */
    @Test
    fun aServerGroupReachesAPersonalPageOnlyWhileTheRulesAllowIt() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val scenario = scenario(fixture)
        val canary = fixture.workspaceBCanaries.first()
        suspend fun mariaReads(): Boolean {
            val response = fixture.maria.workspaceFeed(fixture.workspaceB)
            return response.status == HttpStatusCode.OK && canary in fixture.maria.lastBody
        }
        assertFalse(mariaReads(), "nothing before the share")
        assertEquals(HttpStatusCode.OK, fixture.felix.share(fixture.workspaceB, fixture.workspaceBPage, "group", scenario.design, "view"), fixture.felix.lastBody)
        assertTrue(mariaReads(), "Design's member reads Felix's shared page")
        assertTrue(fixture.workspaceB in fixture.maria.workspaceIds(), "listed for her as shared with her")
        // The organization's Owner (the admin) isn't in Design and never reads a personal workspace (A30).
        assertEquals(HttpStatusCode.NotFound, fixture.admin.workspaceFeed(fixture.workspaceB).status)
        assertEquals(HttpStatusCode.OK, fixture.admin.get("/api/v1/groups/${scenario.design}/access").status, fixture.admin.lastBody)
        assertFalse(fixture.workspaceB in fixture.admin.lastBody || canary in fixture.admin.lastBody, "the group's reach doesn't show a personal page: ${fixture.admin.lastBody}")
        // M9.7: sharing personal pages with the server's groups always works; the setting that could turn it off is gone.
        assertEquals(HttpStatusCode.NotFound, fixture.admin.json(HttpMethod.Put, "/api/v1/admin/settings/groups", """{"personalPageSharing":false}""").status, "the setting's route is gone")
        assertTrue(mariaReads())
        // An organization block ends what the organization gives her, here too.
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Put, "${scenario.org}/blocks/${fixture.mariaId.value}", "{}").status, fixture.admin.lastBody)
        assertFalse(mariaReads(), "blocked from the organization: its groups reach her nowhere")
        assertEquals(HttpStatusCode.OK, fixture.admin.request(HttpMethod.Delete, "${scenario.org}/blocks/${fixture.mariaId.value}").status, fixture.admin.lastBody)
        assertTrue(mariaReads())
        // The owner leaves the organization: its groups are no longer usable in his personal workspace.
        fixture.makeGuest(fixture.felixId)
        fixture.workspaces.organizationChanged(io.hiki.core.access.OrgId(fixture.orgId))
        assertFalse(mariaReads(), "the owner isn't a member of the server's organization any more")
    }

    @Test
    fun guestsSeeAGroupsNameAndSizeButNeverItsMembers() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val scenario = scenario(fixture)
        assertEquals(HttpStatusCode.OK, fixture.admin.share(scenario.workspace, scenario.plan, "group", scenario.design, "edit"))
        // Gina, outside the organization, with Full on the page (a guest of the organization).
        assertEquals(HttpStatusCode.OK, fixture.admin.share(scenario.workspace, scenario.plan, "user", fixture.ginaId.value, "full"), fixture.admin.lastBody)
        assertEquals(HttpStatusCode.OK, fixture.gina.get("${scenario.workspacePath}/pages/${scenario.plan.value}/share").status, fixture.gina.lastBody)
        val dialog = fixture.gina.lastBody
        val row = body(fixture.gina)["people"]!!.jsonArray.map { it.jsonObject }.single { it["subject"]!!.jsonObject["kind"]!!.jsonPrimitive.content == "group" }
        assertEquals("Design", row["name"]!!.jsonPrimitive.content)
        assertEquals(1, row["memberCount"]!!.jsonPrimitive.content.toInt())
        assertTrue("groupMembers" !in row, "members are absent for a guest, never an empty list: $row")
        assertFalse("maria" in dialog, "no member's name reaches a guest")
        assertEquals(HttpStatusCode.NotFound, fixture.gina.get("${scenario.workspacePath}/groups").status)
        assertEquals(HttpStatusCode.NotFound, fixture.gina.get("/api/v1/groups/${scenario.design}").status)
        // A guest can't name a group in a command (GR11), even one she can see in the dialog.
        assertEquals(HttpStatusCode.NotFound, fixture.gina.share(scenario.workspace, scenario.plan, "group", scenario.design, "view"))
        // Stored as an Editor (the organization's guest with a role): her picker finds people by exact username, never groups.
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Post, "${scenario.workspacePath}/members", """{"username":"gina","role":"editor"}""").status, fixture.admin.lastBody)
        assertEquals(HttpStatusCode.OK, fixture.gina.get("${scenario.workspacePath}/people?query=des").status, fixture.gina.lastBody)
        assertTrue(body(fixture.gina)["groups"]?.jsonArray.isNullOrEmpty(), fixture.gina.lastBody)
        assertEquals(HttpStatusCode.NotFound, fixture.gina.get("${scenario.workspacePath}/groups").status)
    }

    @Test
    fun aGroupsReachIsBoundedByTheCallersViewWithOneBoolean() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val scenario = scenario(fixture)
        assertEquals(HttpStatusCode.OK, fixture.admin.share(scenario.workspace, scenario.plan, "group", scenario.design, "edit"))
        assertEquals(HttpStatusCode.OK, fixture.admin.share(scenario.workspace, scenario.secret, "group", scenario.design, "view"))
        // Felix manages Design but sees nothing of the workspace.
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Post, "/api/v1/groups/${scenario.design}/managers", """{"username":"felix"}""").status, fixture.admin.lastBody)
        assertEquals(HttpStatusCode.OK, fixture.felix.get("/api/v1/groups/${scenario.design}/access").status, fixture.felix.lastBody)
        val reach = fixture.felix.lastBody
        assertEquals("true", body(fixture.felix)["hidden"]!!.jsonPrimitive.content)
        assertTrue(body(fixture.felix)["entries"]!!.jsonArray.isEmpty(), reach)
        assertFalse(scenario.plan.value in reach || scenario.secret.value in reach || "TITLE" in reach, reach)
        // Maria (in the group) sees both pages through it; the organization's Owner sees both with titles.
        assertEquals(HttpStatusCode.OK, fixture.admin.get("/api/v1/groups/${scenario.design}/access").status)
        assertEquals(setOf("PLANxTITLE", "SECRETxTITLE"), body(fixture.admin)["entries"]!!.jsonArray.map { it.jsonObject["title"]!!.jsonPrimitive.content }.toSet())
        assertEquals("false", body(fixture.admin)["hidden"]!!.jsonPrimitive.content)
        // Felix manages it: he may add members, but can't delete it (GR-5).
        assertEquals(HttpStatusCode.OK, fixture.felix.json(HttpMethod.Post, "/api/v1/groups/${scenario.design}/members", """{"username":"felix"}""").status, fixture.felix.lastBody)
        assertEquals(HttpStatusCode.Forbidden, fixture.felix.request(HttpMethod.Delete, "/api/v1/groups/${scenario.design}").status)
    }

    @Test
    fun aWorkspaceBlockBeatsEveryRouteReadsAsAStrangerAndUnblockRestores() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val scenario = scenario(fixture)
        val workspace = scenario.workspace
        val path = scenario.workspacePath
        // Maria holds a group role, a page entry of her own and the organization's members entry at once.
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Put, "$path/members/groups/${scenario.design}", """{"role":"editor"}""").status)
        assertEquals(HttpStatusCode.OK, fixture.admin.share(workspace, scenario.plan, "user", fixture.mariaId.value, "full"))
        assertEquals(HttpStatusCode.OK, fixture.admin.share(workspace, scenario.secret, "orgMembers", fixture.orgId, "edit"))
        assertEquals(HttpStatusCode.OK, fixture.maria.workspaceFeed(workspace).status)
        // The preview counts what she loses (within the admin's view).
        assertEquals(HttpStatusCode.OK, fixture.admin.get("$path/blocks/${fixture.mariaId.value}/preview").status, fixture.admin.lastBody)
        assertEquals(2, body(fixture.admin)["changes"]!!.jsonArray.single().jsonObject["pagesLost"]!!.jsonPrimitive.content.toInt())
        val messages = socketThrough(fixture.maria, setUp = {
            send(Frame.Text("""{"open":{"workspaceId":"$workspace","pageId":"${scenario.plan.value}"}}"""))
            assertEquals("""{"opened":{"workspaceId":"$workspace","pageId":"${scenario.plan.value}"}}""", nextText())
        }) {
            assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Put, "$path/blocks/${fixture.mariaId.value}", """{"note":"NOTExTEXT"}""").status, fixture.admin.lastBody)
        }
        assertTrue("""{"access":{"workspaceId":"$workspace","status":"lost"}}""" in messages, "$messages")
        assertFalse(messages.any { "blocked" in it }, "a block never names itself: $messages")
        // Every route reads as for a stranger (Felix has nothing here): the same status and the same bytes.
        for (route in listOf("", "/feed", "/members", "/people?query=a", "/groups", "/pages/${scenario.plan.value}/share", "/members/${fixture.adminId.value}")) {
            val blocked = fixture.maria.get("$path$route")
            val blockedBody = fixture.maria.lastBody
            val stranger = fixture.felix.get("$path$route")
            assertEquals(stranger.status, blocked.status, route)
            assertEquals(fixture.felix.lastBody, blockedBody, route)
        }
        assertFalse(workspace in fixture.maria.workspaceIds())
        fixture.maria.get(SyncApi.WORKSPACES_PATH)
        assertFalse(workspace in fixture.maria.lastBody, "nor in her organization's directory (Closed workspaces she could ask for)")
        // Admins see her under Blocked, with the note; the audit keeps the note's length only.
        assertEquals(HttpStatusCode.OK, fixture.admin.get("$path/members").status)
        val members = body(fixture.admin)
        assertFalse(members["members"]!!.jsonArray.any { it.jsonObject["username"]!!.jsonPrimitive.content == "maria" })
        assertEquals("NOTExTEXT", members["blocked"]!!.jsonArray.single().jsonObject["note"]!!.jsonPrimitive.content)
        val audit = fixture.accounts.organizations.auditEvents(io.hiki.core.access.OrgId(fixture.orgId)).map { it.second }
        assertTrue(audit.any { it.action == "access.blocked" })
        assertFalse(audit.any { "NOTExTEXT" in it.detailJson })
        // Exempt: the organization's Owner; nobody blocks themselves; Felix (no role) gets 404.
        assertEquals(HttpStatusCode.Forbidden, fixture.admin.json(HttpMethod.Put, "$path/blocks/${fixture.adminId.value}", "{}").status)
        assertTrue("cannotBlock" in fixture.admin.lastBody)
        assertEquals(HttpStatusCode.NotFound, fixture.felix.json(HttpMethod.Put, "$path/blocks/${fixture.adminId.value}", "{}").status)
        // Unblock: everything she held applies again (nothing was reconstructed).
        assertEquals(HttpStatusCode.OK, fixture.admin.request(HttpMethod.Delete, "$path/blocks/${fixture.mariaId.value}").status, fixture.admin.lastBody)
        assertEquals(HttpStatusCode.OK, fixture.maria.workspaceFeed(workspace).status)
        assertTrue(scenario.plan.value in fixture.maria.lastBody && scenario.secret.value in fixture.maria.lastBody)
    }

    @Test
    fun aManagersRightsEndWithTheirStandingInTheOrganization() = testApplication {
        // Security review 2026-11-28 A2: a manager who isn't a member kept managing after leaving the organization.
        val fixture = HostedCanaryFixture.build(this)
        val scenario = scenario(fixture)
        val members = "/api/v1/groups/${scenario.design}/members"
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Post, "/api/v1/groups/${scenario.design}/managers", """{"username":"felix"}""").status, fixture.admin.lastBody)
        assertEquals(HttpStatusCode.OK, fixture.felix.get("/api/v1/groups/${scenario.design}/access").status, fixture.felix.lastBody)
        // Blocked: no manager rights while it lasts.
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Put, "${scenario.org}/blocks/${fixture.felixId.value}", "{}").status, fixture.admin.lastBody)
        assertTrue(fixture.felix.json(HttpMethod.Post, members, """{"username":"felix"}""").status.value in 400..499, fixture.felix.lastBody)
        assertTrue(fixture.admin.request(HttpMethod.Delete, "${scenario.org}/blocks/${fixture.felixId.value}").status.value in 200..299)
        // Removed from the organization: the manager row goes, and with it every right to the group.
        assertTrue(fixture.admin.request(HttpMethod.Delete, "${scenario.org}/members/${fixture.felixId.value}").status.value in 200..299)
        assertFalse(fixture.accounts.groups.current().isManager(io.hiki.core.access.GroupId(scenario.design), fixture.felixId), "the manager row went with the membership")
        assertTrue(fixture.felix.json(HttpMethod.Post, members, """{"username":"felix"}""").status.value in 400..499, fixture.felix.lastBody)
        assertFalse(fixture.felixId in fixture.accounts.groups.current().membersOf(io.hiki.core.access.GroupId(scenario.design)))
    }

    @Test
    fun anOrganizationBlockHidesTheOrganizationAndFollowsThePolicy() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val scenario = scenario(fixture)
        val org = scenario.org
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Put, "${scenario.workspacePath}/members/groups/${scenario.design}", """{"role":"editor"}""").status)
        assertEquals(HttpStatusCode.OK, fixture.maria.workspaceFeed(scenario.workspace).status)
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Put, "$org/blocks/${fixture.mariaId.value}", "{}").status, fixture.admin.lastBody)
        assertEquals(HttpStatusCode.NotFound, fixture.maria.workspaceFeed(scenario.workspace).status)
        assertFalse(scenario.workspace in fixture.maria.workspaceIds())
        for (route in listOf(org, "$org/groups", "/api/v1/groups/${scenario.design}")) {
            assertEquals(HttpStatusCode.NotFound, fixture.maria.get(route).status, route)
        }
        fixture.maria.get(SyncApi.WORKSPACES_PATH)
        assertFalse(fixture.orgId in fixture.maria.lastBody, "the organization is gone from her list")
        // An Open workspace of the organization: joining reads as unknown (GR13: never "you are blocked").
        assertEquals(HttpStatusCode.Created, fixture.admin.json(HttpMethod.Post, SyncApi.WORKSPACES_PATH, """{"name":"Open","organizationId":"${fixture.orgId}","orgAccess":"open"}""").status)
        val open = body(fixture.admin)["id"]!!.jsonPrimitive.content
        assertEquals(HttpStatusCode.NotFound, fixture.maria.json(HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/$open/join", "{}").status, fixture.maria.lastBody)
        // Promoting a blocked person is refused; Owners can't be blocked; an Admin only by an Owner, which ends the role.
        assertEquals(HttpStatusCode.NotFound, fixture.admin.json(HttpMethod.Patch, "$org/members/${fixture.mariaId.value}", """{"role":"admin"}""").status)
        assertEquals(HttpStatusCode.Forbidden, fixture.admin.json(HttpMethod.Put, "$org/blocks/${fixture.adminId.value}", "{}").status)
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Patch, "$org/members/${fixture.felixId.value}", """{"role":"admin"}""").status, fixture.admin.lastBody)
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Post, "$org/members", """{"username":"gina","role":"admin"}""").status, fixture.admin.lastBody)
        assertEquals(HttpStatusCode.Forbidden, fixture.felix.json(HttpMethod.Put, "$org/blocks/${fixture.ginaId.value}", "{}").status)
        assertTrue("needsOrgOwner" in fixture.felix.lastBody, fixture.felix.lastBody)
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Put, "$org/blocks/${fixture.ginaId.value}", "{}").status)
        assertEquals(io.hiki.core.access.OrgRole.Member, fixture.accounts.organizations.roleOf(io.hiki.core.access.OrgId(fixture.orgId), fixture.ginaId), "the block ended her Admin role")
        // The Blocked list; unblocking restores Maria's group role.
        assertEquals(HttpStatusCode.OK, fixture.admin.get("$org/blocks").status)
        assertEquals(setOf("maria", "gina"), body(fixture.admin)["blocked"]!!.jsonArray.map { it.jsonObject["username"]!!.jsonPrimitive.content }.toSet())
        assertEquals(HttpStatusCode.OK, fixture.admin.request(HttpMethod.Delete, "$org/blocks/${fixture.mariaId.value}").status)
        assertEquals(HttpStatusCode.OK, fixture.maria.workspaceFeed(scenario.workspace).status)
    }

    /** GR-3: removal from the organization removes the user from its groups in the same step (audited `orgLeft`). */
    @Test
    fun leavingTheOrganizationLeavesItsGroupsAndTheirGrants() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val scenario = scenario(fixture)
        assertEquals(HttpStatusCode.OK, fixture.admin.share(scenario.workspace, scenario.plan, "group", scenario.design, "view"))
        assertEquals(HttpStatusCode.OK, fixture.maria.workspaceFeed(scenario.workspace).status)
        assertEquals(HttpStatusCode.OK, fixture.admin.request(HttpMethod.Delete, "${scenario.org}/members/${fixture.mariaId.value}").status, fixture.admin.lastBody)
        assertEquals(HttpStatusCode.NotFound, fixture.maria.workspaceFeed(scenario.workspace).status, "the group's page grant ends with her membership")
        assertFalse(fixture.mariaId in fixture.accounts.groups.current().membersOf(io.hiki.core.access.GroupId(scenario.design)))
        val audit = fixture.accounts.organizations.auditEvents(io.hiki.core.access.OrgId(fixture.orgId)).map { it.second }
        assertTrue(audit.any { it.action == "group.memberRemoved" && "orgLeft" in it.detailJson })
    }

    @Test
    fun deletingAGroupLeavesNothingBehindAndPromotionDropsGuests() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val scenario = scenario(fixture)
        val path = scenario.workspacePath
        // A workspace group with Maria and Gina (a guest of the organization).
        assertEquals(HttpStatusCode.Created, fixture.admin.json(HttpMethod.Post, "$path/groups", """{"name":"Reviewers"}""").status, fixture.admin.lastBody)
        val reviewers = body(fixture.admin)["id"]!!.jsonPrimitive.content
        for (username in listOf("maria", "gina")) {
            assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Post, "/api/v1/groups/$reviewers/members", """{"username":"$username"}""").status, fixture.admin.lastBody)
        }
        assertEquals(HttpStatusCode.OK, fixture.admin.share(scenario.workspace, scenario.plan, "group", reviewers, "view"))
        assertEquals(HttpStatusCode.OK, fixture.gina.workspaceFeed(scenario.workspace).status, "a workspace group reaches its guest")
        // Promotion keeps the id (the entry stays valid) and drops the guest (GR-3).
        assertEquals(HttpStatusCode.OK, fixture.admin.request(HttpMethod.Post, "/api/v1/groups/$reviewers/promote").status, fixture.admin.lastBody)
        assertEquals("org", body(fixture.admin)["summary"]!!.jsonObject["scope"]!!.jsonObject["kind"]!!.jsonPrimitive.content)
        assertEquals(listOf("maria"), body(fixture.admin)["members"]!!.jsonArray.map { it.jsonObject["username"]!!.jsonPrimitive.content })
        assertEquals(HttpStatusCode.NotFound, fixture.gina.workspaceFeed(scenario.workspace).status)
        assertEquals(HttpStatusCode.OK, fixture.maria.workspaceFeed(scenario.workspace).status)
        // Delete: the entry goes from the workspace first; Maria loses the page.
        assertEquals(HttpStatusCode.OK, fixture.admin.request(HttpMethod.Delete, "/api/v1/groups/$reviewers").status, fixture.admin.lastBody)
        val access = fixture.open(scenario.workspace).service.accessSnapshot.tree.access
        assertFalse(access.entries.values.any { entries -> entries.keys.any { it is io.hiki.core.access.Subject.Group && it.groupId.value == reviewers } })
        assertEquals(HttpStatusCode.NotFound, fixture.maria.workspaceFeed(scenario.workspace).status)
        assertEquals(HttpStatusCode.NotFound, fixture.admin.get("/api/v1/groups/$reviewers").status)
    }

    /** G-GR3: View as a group, with the group as the only extra subject, for callers with Full; unusable groups are 404. */
    @Test
    fun viewAsAGroupShowsWhatAMemberOfItAloneSees() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val scenario = scenario(fixture)
        val workspace = scenario.workspace
        val preview = { pageId: PageId, group: String -> "${scenario.workspacePath}/access/preview?pageId=${pageId.value}&subject=group:$group" }
        assertEquals(HttpStatusCode.OK, fixture.admin.share(workspace, scenario.plan, "group", scenario.design, "view"), fixture.admin.lastBody)
        assertEquals(HttpStatusCode.OK, fixture.admin.get(preview(scenario.plan, scenario.design)).status, fixture.admin.lastBody)
        val levels = body(fixture.admin)["levels"]!!.jsonArray.map { it.jsonObject["pageId"]!!.jsonPrimitive.content }
        assertEquals(listOf(scenario.plan.value), levels, "only the page shared with the group")
        assertTrue("Design" in body(fixture.admin)["name"]!!.jsonPrimitive.content)
        // The group's workspace role counts too (a member of the group with nothing else).
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Put, "${scenario.workspacePath}/members/groups/${scenario.design}", """{"role":"viewer"}""").status, fixture.admin.lastBody)
        assertEquals(HttpStatusCode.OK, fixture.admin.get(preview(scenario.secret, scenario.design)).status, fixture.admin.lastBody)
        assertTrue(scenario.secret.value in fixture.admin.lastBody)
        // Without Full on the page (Maria views it through the group): refused; outsiders and unusable groups: 404.
        assertEquals(HttpStatusCode.Forbidden, fixture.maria.get(preview(scenario.plan, scenario.design)).status, fixture.maria.lastBody)
        assertEquals(HttpStatusCode.NotFound, fixture.felix.get(preview(scenario.plan, scenario.design)).status)
        assertEquals(HttpStatusCode.Created, fixture.admin.json(HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceA}/groups", """{"name":"Elsewhere"}""").status)
        val elsewhere = body(fixture.admin)["id"]!!.jsonPrimitive.content
        assertEquals(HttpStatusCode.NotFound, fixture.admin.get(preview(scenario.plan, elsewhere)).status, "another workspace's group isn't usable here")
        assertEquals(HttpStatusCode.NotFound, fixture.admin.get(preview(scenario.plan, "0190f0f0-0000-7000-8000-00000000dead")).status)
    }

    /**
     * The Members & Groups screens' follow-ups: previews of a group's role, a member's role and a deletion; removing a
     * group or a guest from one workspace; who created a group and who shared a page with it; the blocked list's scope
     * and groups; a guest's groups.
     */
    @Test
    fun previewsRemovalsAndTheDetailsTheScreensShow() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val scenario = scenario(fixture)
        val admin = fixture.admin
        val path = scenario.workspacePath
        assertEquals(HttpStatusCode.OK, admin.share(scenario.workspace, scenario.plan, "group", scenario.design, "edit"))
        // Who created the group, who shared the page with it.
        assertEquals(HttpStatusCode.OK, admin.get("/api/v1/groups/${scenario.design}").status)
        assertEquals("The Admin", body(admin)["createdByName"]!!.jsonPrimitive.content)
        assertEquals(HttpStatusCode.OK, admin.get("/api/v1/groups/${scenario.design}/access").status)
        assertEquals("The Admin", body(admin)["entries"]!!.jsonArray.single().jsonObject["sharedByName"]!!.jsonPrimitive.content)
        // A guest only through a group is listed with it.
        assertEquals(HttpStatusCode.OK, admin.get("$path/members").status)
        val guest = body(admin)["guests"]!!.jsonArray.map { it.jsonObject }.single { it["username"]!!.jsonPrimitive.content == "maria" }
        assertEquals(listOf("Design"), guest["viaGroups"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content })
        // Previews: a group's role here, a member's direct role, a deletion in this workspace.
        assertEquals(HttpStatusCode.OK, admin.get("$path/members/groups/${scenario.design}/preview?role=viewer").status, admin.lastBody)
        assertEquals(1, body(admin)["changes"]!!.jsonArray.size, "Maria gains the workspace: ${admin.lastBody}")
        assertEquals(HttpStatusCode.OK, admin.get("/api/v1/groups/${scenario.design}/preview?workspace=${scenario.workspace}&delete=true").status, admin.lastBody)
        assertEquals(1, body(admin)["changes"]!!.jsonArray.single().jsonObject["pagesLost"]!!.jsonPrimitive.content.toInt())
        assertEquals(HttpStatusCode.OK, admin.get("$path/members/${fixture.felixId.value}/preview?role=editor").status, admin.lastBody)
        assertEquals(HttpStatusCode.BadRequest, admin.get("$path/members/${fixture.felixId.value}/preview?role=owner").status)
        assertEquals(HttpStatusCode.NotFound, fixture.maria.get("$path/members/groups/${scenario.design}/preview?role=viewer").status, "a guest: 404")
        assertEquals(HttpStatusCode.Forbidden, fixture.felix.get("/api/v1/groups/${scenario.design}/preview?workspace=${scenario.workspace}&delete=true").status, "a member of the organization, not its admin")
        // Remove the group from this workspace: its entries go, the group stays.
        assertEquals(HttpStatusCode.OK, admin.request(HttpMethod.Delete, "$path/groups/${scenario.design}").status, admin.lastBody)
        assertEquals(HttpStatusCode.NotFound, fixture.maria.workspaceFeed(scenario.workspace).status)
        assertEquals(HttpStatusCode.OK, admin.get("/api/v1/groups/${scenario.design}").status)
        // A guest's Remove here: her own page entries go; members are refused.
        assertEquals(HttpStatusCode.OK, admin.share(scenario.workspace, scenario.plan, "user", fixture.mariaId.value, "view"))
        assertEquals(HttpStatusCode.OK, admin.request(HttpMethod.Delete, "$path/guests/${fixture.mariaId.value}").status, admin.lastBody)
        assertEquals(HttpStatusCode.NotFound, fixture.maria.workspaceFeed(scenario.workspace).status)
        assertEquals(HttpStatusCode.Conflict, admin.request(HttpMethod.Delete, "$path/guests/${fixture.adminId.value}").status)
        // The Blocked list: each row's scope, and the person's groups here.
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Post, "/api/v1/groups/${scenario.design}/members", """{"username":"felix"}""").status)
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Put, "${scenario.org}/blocks/${fixture.felixId.value}", "{}").status, admin.lastBody)
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Put, "$path/blocks/${fixture.mariaId.value}", "{}").status, admin.lastBody)
        assertEquals(HttpStatusCode.OK, admin.get("$path/blocks").status)
        val rows = body(admin)["blocked"]!!.jsonArray.map { it.jsonObject }.associateBy { it["username"]!!.jsonPrimitive.content }
        assertEquals("org", rows.getValue("felix")["scope"]!!.jsonPrimitive.content)
        assertEquals("workspace", rows.getValue("maria")["scope"]?.jsonPrimitive?.content ?: "workspace")
        assertEquals(listOf("Design"), rows.getValue("felix")["groups"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content })
    }

    /** One workspace of the caller's list (`GET /api/v1/workspaces`). */
    private suspend fun Browser.listed(workspace: String): JsonObject? {
        assertEquals(HttpStatusCode.OK, get(SyncApi.WORKSPACES_PATH).status, lastBody)
        return body(this)["workspaces"]!!.jsonArray.map { it.jsonObject }.firstOrNull { it["id"]!!.jsonPrimitive.content == workspace }
    }

    /**
     * §7a GR5, GR-M6 (GR3's "Hiding becomes a way to gain something" and "Hidden state leaks"): a page shared through a
     * group lands as New with the group named; hiding it subtracts it (and only it) from the guest's feed at once, the
     * other devices hear `me.hiddenChanged`, nobody else sees a thing, and Show backfills it. Members can't hide their
     * workspace's pages; nobody hides their own personal workspace; workspaces the user made or joined aren't New.
     */
    @Test
    fun hidingSubtractsFromTheGuestsFeedOnlyAndNobodyElseNotices() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val scenario = scenario(fixture)
        val workspace = scenario.workspace
        assertEquals(false, fixture.admin.listed(workspace)!!["isNew"]?.jsonPrimitive?.content?.toBoolean() ?: false, "the creator's own workspace isn't New")
        assertEquals(HttpStatusCode.OK, fixture.admin.share(workspace, scenario.plan, "group", scenario.design, "view"), fixture.admin.lastBody)
        val listed = fixture.maria.listed(workspace)!!
        assertEquals("true", listed["isNew"]!!.jsonPrimitive.content, "reached through a group: New")
        assertEquals(listOf("Design"), listed["reachedVia"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content })
        val adminBefore = fixture.admin.workspaceFeed(workspace).let { fixture.admin.lastBody }
        assertTrue(scenario.plan.value in fixture.maria.workspaceFeed(workspace).let { fixture.maria.lastBody })
        // Hide the page: her other device hears it; the feed leaves the page out; the admin's feed is byte-identical.
        val messages = socketThrough(fixture.maria, setUp = {
            send(Frame.Text("""{"subscribe":{"workspaces":["$workspace"]}}"""))
            textsWithin(500.milliseconds)
        }) {
            assertEquals(HttpStatusCode.OK, fixture.maria.json(HttpMethod.Put, "/api/v1/me/hidden/pages/$workspace/${scenario.plan.value}", "{}").status, fixture.maria.lastBody)
        }
        assertTrue(messages.any { it.startsWith("""{"me":{"hiddenChanged":""") }, "$messages")
        assertEquals(listOf(scenario.plan.value), body(fixture.maria)["pages"]!!.jsonArray.map { it.jsonObject["pageId"]!!.jsonPrimitive.content })
        val hiddenFeed = fixture.maria.workspaceFeed(workspace).let { fixture.maria.lastBody }
        assertFalse(scenario.plan.value in hiddenFeed, hiddenFeed.take(400))
        assertEquals(adminBefore.substringBefore("\"end\""), fixture.admin.workspaceFeed(workspace).let { fixture.admin.lastBody }.substringBefore("\"end\""))
        // Nobody else sees the hidden state: not the admin's share dialog, members, or her member page.
        for (path in listOf("${scenario.workspacePath}/pages/${scenario.plan.value}/share", "${scenario.workspacePath}/members", "/api/v1/groups/${scenario.design}")) {
            assertEquals(HttpStatusCode.OK, fixture.admin.get(path).status, path)
            assertFalse("hidden" in fixture.admin.lastBody.lowercase().replace("\"hidden\":false", ""), "$path: ${fixture.admin.lastBody.take(300)}")
        }
        // Show: back in her feed.
        assertEquals(HttpStatusCode.OK, fixture.maria.request(HttpMethod.Delete, "/api/v1/me/hidden/pages/$workspace/${scenario.plan.value}").status)
        assertTrue(scenario.plan.value in fixture.maria.workspaceFeed(workspace).let { fixture.maria.lastBody })
        // A member can't hide a page of her workspace; a page she can't see reads as missing.
        assertEquals(HttpStatusCode.Conflict, fixture.admin.json(HttpMethod.Put, "/api/v1/me/hidden/pages/$workspace/${scenario.plan.value}", "{}").status)
        assertTrue("notAGuestPage" in fixture.admin.lastBody)
        assertEquals(HttpStatusCode.NotFound, fixture.maria.json(HttpMethod.Put, "/api/v1/me/hidden/pages/$workspace/${scenario.secret.value}", "{}").status)
        assertEquals(HttpStatusCode.NotFound, fixture.felix.json(HttpMethod.Put, "/api/v1/me/hidden/workspaces/$workspace", "{}").status, "not reached: 404")
        // Hide the workspace: flagged, not New any more; the own personal workspace can't be hidden.
        assertEquals(HttpStatusCode.OK, fixture.maria.json(HttpMethod.Put, "/api/v1/me/hidden/workspaces/$workspace", "{}").status, fixture.maria.lastBody)
        val hiddenRow = fixture.maria.listed(workspace)!!
        assertEquals("true", hiddenRow["hidden"]!!.jsonPrimitive.content)
        assertEquals(false, hiddenRow["isNew"]?.jsonPrimitive?.content?.toBoolean() ?: false)
        assertEquals(HttpStatusCode.OK, fixture.maria.workspaceFeed(workspace).status, "GR5: hiding never revokes; a direct open still works")
        val personal = body(fixture.maria.also { it.get(SyncApi.WORKSPACES_PATH) })["workspaces"]!!.jsonArray.map { it.jsonObject }
            .first { it["ownedByMe"]?.jsonPrimitive?.content == "true" }["id"]!!.jsonPrimitive.content
        assertEquals(HttpStatusCode.Conflict, fixture.maria.json(HttpMethod.Put, "/api/v1/me/hidden/workspaces/$personal", "{}").status)
        assertEquals(HttpStatusCode.OK, fixture.maria.request(HttpMethod.Delete, "/api/v1/me/hidden/workspaces/$workspace").status)
        assertEquals(false, fixture.maria.listed(workspace)!!["hidden"]?.jsonPrimitive?.content?.toBoolean() ?: false)
        // Seen.
        assertEquals(HttpStatusCode.NotFound, fixture.felix.json(HttpMethod.Post, "/api/v1/me/seen/workspaces/$workspace", "{}").status)
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Post, "/api/v1/me/seen/workspaces/$workspace", "{}").status)
    }
}
