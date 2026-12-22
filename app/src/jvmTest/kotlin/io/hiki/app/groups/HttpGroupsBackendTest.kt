package io.hiki.app.groups

import com.sun.net.httpserver.HttpServer
import io.hiki.app.sharing.ShareCall
import io.hiki.core.accounts.AccessCommandKinds
import io.hiki.core.accounts.AccessCommandsRequest
import io.hiki.core.accounts.AccessHoldersResponse
import io.hiki.core.accounts.AgentWorkspaceGrantRequest
import io.hiki.core.accounts.AgentWorkspaceGrantResponse
import io.hiki.core.accounts.MemberAgentsResponse
import io.hiki.core.accounts.SubjectRef
import io.hiki.core.accounts.AddToWorkspaceRequest
import io.hiki.core.accounts.AddToWorkspaceResponse
import io.hiki.core.accounts.CreateInviteLinkRequest
import io.hiki.core.accounts.GroupScopeRef
import io.hiki.core.accounts.GroupSummary
import io.hiki.core.accounts.GroupWithRole
import io.hiki.core.accounts.GuestSummary
import io.hiki.core.accounts.HolderAgent
import io.hiki.core.accounts.HolderGroup
import io.hiki.core.accounts.HolderPage
import io.hiki.core.accounts.HolderPagesResponse
import io.hiki.core.accounts.HolderPerson
import io.hiki.core.accounts.InviteLinkCreated
import io.hiki.core.accounts.InviteLinkScopeRef
import io.hiki.core.accounts.InviteLinkSummary
import io.hiki.core.accounts.InviteLinksResponse
import io.hiki.core.accounts.MayAddAgentsResponse
import io.hiki.core.accounts.MayAddAgentsSources
import io.hiki.core.accounts.MemberSummary
import io.hiki.core.accounts.MembersResponse
import io.hiki.core.accounts.PeopleResponse
import io.hiki.core.accounts.PersonKinds
import io.hiki.core.accounts.PersonSummary
import io.hiki.core.accounts.SetMayAddAgentsRequest
import io.hiki.core.accounts.SetWorkspaceAccessRequest
import io.hiki.core.accounts.SubjectKinds
import io.hiki.core.accounts.WorkspaceAccessChange
import io.hiki.core.accounts.WorkspaceGroupsResponse
import io.hiki.core.operations.HikiJson
import io.hiki.storage.SyncCredentials
import io.hiki.storage.accounts.AccountHttpApi
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.KSerializer
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertIs
import kotlin.test.assertNull

/**
 * [HttpGroupsBackend]'s M9.2/M9.3 calls against a recording HTTP server (the JDK's, as `FakeHostedServer`): which
 * route each call takes, the JSON it sends, and how the answers and refusals map onto the app's models.
 */
class HttpGroupsBackendTest {
    private class Recorded(val method: String, val path: String, val body: String)

    private val requests = ArrayList<Recorded>()

    /** "METHOD path?query" → status and JSON body. */
    private val answers = HashMap<String, Pair<Int, String>>()

    private val server: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/") { exchange ->
            val target = exchange.requestURI.rawPath + (exchange.requestURI.rawQuery?.let { "?$it" } ?: "")
            val body = exchange.requestBody.readBytes().decodeToString()
            synchronized(requests) { requests += Recorded(exchange.requestMethod, target, body) }
            val (status, text) = answers["${exchange.requestMethod} $target"] ?: (404 to """{"error":"notFound"}""")
            val bytes = text.encodeToByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        start()
    }

    private val baseUrl = "http://127.0.0.1:${server.address.port}"
    private val backend = HttpGroupsBackend(WORKSPACE, "org-1", AccountHttpApi(baseUrl, SyncCredentials.Bearer("token")))

    @AfterTest
    fun stop() = server.stop(0)

    private fun <Value> answer(method: String, path: String, serializer: KSerializer<Value>, value: Value) {
        answers["$method $path"] = 200 to HikiJson.client.encodeToString(serializer, value)
    }

    private fun refuse(method: String, path: String, status: Int, error: String, reason: String) {
        answers["$method $path"] = status to """{"error":"$error","reason":"$reason"}"""
    }

    private fun <Value> sent(method: String, path: String, serializer: KSerializer<Value>): Value =
        HikiJson.client.decodeFromString(serializer, requests.last { it.method == method && it.path == path }.body)

    private val base = "/api/v1/w/$WORKSPACE"

    private val engineering = GroupSummary("g-eng", "Engineering", GroupScopeRef("org", "org-1", "Ontic"), memberCount = 12)

    private fun member(userId: String, role: String, mayAddAgents: Boolean = false, source: String? = null) =
        MemberSummary(userId, userId, userId.replaceFirstChar { it.uppercase() }, role, "direct", mayAddAgents = mayAddAgents, mayAddAgentsSource = source)

    private fun emptyMembers() = MembersResponse(members = emptyList(), canAdminister = true)

    @Test
    fun addSendsOneBatchLooksUpTypedUsernamesAndUndoSendsTheServersListBack() = runBlocking {
        answer("GET", "$base/people?query=olga.b&kind=people", PeopleResponse.serializer(), PeopleResponse(listOf(PersonSummary("u-olga", "olga.b", "Olga Brenner", PersonKinds.USER))))
        val undo = listOf(WorkspaceAccessChange(SubjectKinds.USER, "u-olga"), WorkspaceAccessChange(SubjectKinds.GROUP, "g-eng", role = "viewer"))
        answer("POST", "$base/members/add", AddToWorkspaceResponse.serializer(), AddToWorkspaceResponse(emptyMembers(), applied = emptyList(), undo = undo))
        val request = AddRequest(
            listOf(AddPick.Person(null, "@olga.b", "@olga.b"), AddPick.Person("u-ben", "ben", "Ben"), AddPick.Group(engineering)),
            role = "editor",
            mayAddAgents = true,
        )
        val result = assertIs<ShareCall.Ok<AddResult>>(backend.add(request))
        assertEquals(undo, result.value.undo)
        assertEquals(
            AddToWorkspaceRequest(people = listOf("u-olga", "u-ben"), groups = listOf("g-eng"), role = "editor", mayAddAgents = true),
            sent("POST", "$base/members/add", AddToWorkspaceRequest.serializer()),
        )

        // Admin never sends the switch; No role goes as null.
        backend.add(request.copy(picks = listOf(AddPick.Group(engineering)), role = "admin"))
        assertEquals(AddToWorkspaceRequest(groups = listOf("g-eng"), role = "admin", mayAddAgents = false), sent("POST", "$base/members/add", AddToWorkspaceRequest.serializer()))
        backend.add(request.copy(picks = listOf(AddPick.Group(engineering)), role = null, mayAddAgents = false))
        assertNull(sent("POST", "$base/members/add", AddToWorkspaceRequest.serializer()).role)

        answer("POST", "$base/members/set", MembersResponse.serializer(), emptyMembers())
        assertEquals(ShareCall.Ok(Unit), backend.setWorkspaceAccess(undo))
        assertEquals(SetWorkspaceAccessRequest(undo), sent("POST", "$base/members/set", SetWorkspaceAccessRequest.serializer()))
    }

    @Test
    fun addOfAnUnknownUsernameIsNotFoundAndAPersonalWorkspaceRefuses() = runBlocking {
        answer("GET", "$base/people?query=nobody&kind=people", PeopleResponse.serializer(), PeopleResponse(listOf(PersonSummary("u-x", "nobody2", "Prefix only", PersonKinds.USER))))
        assertEquals(ShareCall.NotFound, backend.add(AddRequest(listOf(AddPick.Person(null, "nobody", "@nobody")), "viewer", false)))
        assertEquals(0, requests.count { it.path == "$base/members/add" }, "nothing sent when a pick can't be found")

        refuse("POST", "$base/members/add", 409, "notPossible", "personalWorkspace")
        val refused = assertIs<ShareCall.Refused>(backend.add(AddRequest(listOf(AddPick.Group(engineering)), "viewer", false)))
        assertEquals("personalWorkspace", refused.reason)
        assertEquals("A personal workspace has no roles: share pages instead", groupsFailureText(refused.error, refused.reason, "Ontic cloud"))
    }

    @Test
    fun mayAddAgentsGoesToThePersonsOrGroupsRouteAndAdminsAlwaysIsWorded() = runBlocking {
        answer("PUT", "$base/members/u-ben/may-add-agents", MayAddAgentsResponse.serializer(), MayAddAgentsResponse(true, MayAddAgentsSources.DIRECT))
        answer("PUT", "$base/members/groups/g-eng/may-add-agents", MayAddAgentsResponse.serializer(), MayAddAgentsResponse(false))
        assertEquals(ShareCall.Ok(Unit), backend.setMayAddAgents(AccessHolder.Person("u-ben"), true))
        assertEquals(SetMayAddAgentsRequest(true), sent("PUT", "$base/members/u-ben/may-add-agents", SetMayAddAgentsRequest.serializer()))
        assertEquals(ShareCall.Ok(Unit), backend.setMayAddAgents(AccessHolder.Group("g-eng"), false))
        assertEquals(SetMayAddAgentsRequest(false), sent("PUT", "$base/members/groups/g-eng/may-add-agents", SetMayAddAgentsRequest.serializer()))

        refuse("PUT", "$base/members/u-mira/may-add-agents", 409, "notPossible", "adminsAlways")
        val refused = assertIs<ShareCall.Refused>(backend.setMayAddAgents(AccessHolder.Person("u-mira"), false))
        assertEquals("Admins always may add agents", groupsFailureText(refused.error, refused.reason, "Ontic cloud"))
        assertEquals(ShareCall.NotFound, backend.setMayAddAgents(AccessHolder.Agent("a-1"), true), "agents have no switch")
    }

    @Test
    fun agentPermissionsComeFromTheListsOwnSwitches() = runBlocking {
        answer(
            "GET", "$base/members", MembersResponse.serializer(),
            MembersResponse(
                members = listOf(
                    member("u-mira", "admin", mayAddAgents = true, source = MayAddAgentsSources.ADMIN),
                    member("u-tomas", "editor", mayAddAgents = true, source = MayAddAgentsSources.DIRECT),
                    member("u-lea", "viewer", mayAddAgents = true, source = MayAddAgentsSources.GROUP),
                    member("u-ben", "viewer"),
                ),
                guests = listOf(GuestSummary("u-anna", "anna", "Anna", 1, 0, mayAddAgents = true), GuestSummary("u-olga", "olga", "Olga", 1, 0)),
                canAdminister = true,
            ),
        )
        answer("GET", "$base/groups", WorkspaceGroupsResponse.serializer(), WorkspaceGroupsResponse(own = emptyList(), organization = listOf(GroupWithRole(engineering, "viewer", mayAddAgents = true))))
        val link = InviteLinkSummary("l-1", InviteLinkScopeRef("workspace", WORKSPACE, "Ontic Labs"), role = "viewer", maxUses = 10, useCount = 0, expiresAt = 1L, createdAt = 0L, status = "active", mayAddAgents = true)
        answer("GET", "$base/invite-links", InviteLinksResponse.serializer(), InviteLinksResponse(listOf(link, link.copy(id = "l-2", mayAddAgents = false))))

        val permissions = assertIs<ShareCall.Ok<AgentPermissions>>(backend.agentPermissions()).value
        assertEquals(setOf("u-mira", "u-tomas", "u-anna"), permissions.people, "Lea's comes from a group: her own switch is off")
        assertEquals(setOf("g-eng"), permissions.groups)
        assertEquals(setOf("l-1"), permissions.inviteLinks)
    }

    @Test
    fun inviteLinksCarryTheSwitchExceptForAdmins() = runBlocking {
        val link = InviteLinkSummary("l-1", InviteLinkScopeRef("workspace", WORKSPACE, "Ontic Labs"), role = "viewer", maxUses = 10, useCount = 0, expiresAt = 1L, createdAt = 0L, status = "active")
        answer("POST", "$base/invite-links", InviteLinkCreated.serializer(), InviteLinkCreated(link, "https://h/i/x"))
        val request = CreateInviteLinkRequest(role = "viewer", maxUses = 10, expiresAt = 1L)
        assertIs<ShareCall.Ok<InviteLinkCreated>>(backend.createInviteLink(request, mayAddAgents = true))
        assertEquals(true, sent("POST", "$base/invite-links", CreateInviteLinkRequest.serializer()).mayAddAgents)
        backend.createInviteLink(request.copy(role = "admin"), mayAddAgents = true)
        assertEquals(false, sent("POST", "$base/invite-links", CreateInviteLinkRequest.serializer()).mayAddAgents)
    }

    @Test
    fun whoHasAccessAndPagesComeFromTheHoldersRoutes() = runBlocking {
        val family = GroupSummary("g-fam", "Family", GroupScopeRef("workspace", WORKSPACE, "Jan’s notes"), memberCount = 4)
        answer(
            "GET", "$base/access/holders", AccessHoldersResponse.serializer(),
            AccessHoldersResponse(
                people = listOf(HolderPerson("u-mira", "mira.k", "Mira Kovač", pageCount = 3, editableCount = 1), HolderPerson("u-anna", "anna", "Anna", 1, 1, guest = true)),
                groups = listOf(HolderGroup(engineering, 2, 0), HolderGroup(family, 5, 5)),
                agents = listOf(
                    HolderAgent("a-claude", "Claude", "u-jan", "Jan", pageCount = 1, editableCount = 1, pages = listOf(HolderPage("p-1", "Budget", "edit")), yours = true),
                    HolderAgent("a-sort", "Sorting bot", "u-jan", "Jan", 0, 0, wholeWorkspace = true, wholeWorkspaceLevel = "edit", yours = true),
                ),
                personal = true,
            ),
        )
        val access = assertIs<ShareCall.Ok<WhoHasAccess>>(backend.whoHasAccess()).value
        assertEquals(listOf(PersonWithAccess("u-mira", "mira.k", "Mira Kovač", false, 3, 1), PersonWithAccess("u-anna", "anna", "Anna", true, 1, 1)), access.people)
        assertEquals(listOf(GroupWithAccess(engineering, 2), GroupWithAccess(family, 5)), access.groups)
        assertEquals("Your agent · Can edit on Budget", "${agentOwnerText(access.agents[0])} · ${agentReachText(access.agents[0])}")
        assertEquals("Whole workspace", agentReachText(access.agents[1]))

        answer("GET", "$base/access/holders/users/u-mira/pages", HolderPagesResponse.serializer(), HolderPagesResponse(listOf(HolderPage("p-hol", "Holidays 2027", "edit", explicit = true), HolderPage("p-x", null, "view")), 2, 1))
        val reach = assertIs<ShareCall.Ok<io.hiki.core.accounts.GroupReach>>(backend.pagesOf(AccessHolder.Person("u-mira"))).value
        assertEquals(listOf("Holidays 2027", null), reach.entries.map { it.title })
        assertEquals(listOf("p-hol", "p-x"), reach.entries.map { it.targetId })
        assertEquals(ReachText("Holidays 2027", "Page share", "Can edit"), reachText(reach.entries[0], "Jan’s notes"), "no workspace named for its own pages")
        assertEquals(ReachText("Untitled", "Page share", "Can view"), reachText(reach.entries[1], "Jan’s notes"))

        answer("GET", "$base/access/holders/groups/g-fam/pages", HolderPagesResponse.serializer(), HolderPagesResponse(emptyList(), 0, 0))
        assertEquals(emptyList(), assertIs<ShareCall.Ok<io.hiki.core.accounts.GroupReach>>(backend.pagesOf(AccessHolder.Group("g-fam"))).value.entries)
        // An agent's pages come inline with its row (no per-agent route); its workspace-level grant first.
        val claudePages = assertIs<ShareCall.Ok<io.hiki.core.accounts.GroupReach>>(backend.pagesOf(AccessHolder.Agent("a-claude"))).value
        assertEquals(listOf("p-1"), claudePages.entries.map { it.targetId })
        val sorterPages = assertIs<ShareCall.Ok<io.hiki.core.accounts.GroupReach>>(backend.pagesOf(AccessHolder.Agent("a-sort"))).value
        assertEquals(ReachText("Whole workspace", "Can create top-level pages and types", "Can edit"), reachText(sorterPages.entries.single(), "Jan’s notes"))
        assertEquals(ShareCall.NotFound, backend.pagesOf(AccessHolder.Agent("a-nobody")))
    }

    @Test
    fun aMembersAgentsTakeTheMemberRoute() = runBlocking {
        answer(
            "GET", "$base/members/u-mira/agents", MemberAgentsResponse.serializer(),
            MemberAgentsResponse(listOf(HolderAgent("a-help", "Research helper", "u-mira", "Mira Kovač", pageCount = 1, editableCount = 0, pages = listOf(HolderPage("p-b", "Budget", "view", explicit = true))))),
        )
        val agents = assertIs<ShareCall.Ok<List<AgentHere>>>(backend.agentsHere("u-mira")).value
        assertEquals(AgentHere("a-help", "Research helper", "Mira Kovač", yours = false, level = "view", pageCount = 1, onlyPageTitle = "Budget", ownerUserId = "u-mira"), agents.single())
        assertEquals(listOf("p-b"), assertIs<ShareCall.Ok<io.hiki.core.accounts.GroupReach>>(backend.pagesOf(AccessHolder.Agent("a-help"))).value.entries.map { it.targetId }, "from the member's list, no further call")
        assertEquals(1, requests.size)
    }

    @Test
    fun removeFromAllTakesAnAgentsWorkspaceGrantAndEachOfItsOwnEntries() = runBlocking {
        val pages = (1..23).map { HolderPage("p-$it", "Page $it", "edit", explicit = it != 2) }
        answer(
            "GET", "$base/access/holders", AccessHoldersResponse.serializer(),
            AccessHoldersResponse(emptyList(), emptyList(), agents = listOf(HolderAgent("a-bot", "Bot", "u-ben", "Ben", 23, 23, wholeWorkspace = true, wholeWorkspaceLevel = "view", pages = pages))),
        )
        answer("PUT", "$base/agents/a-bot/workspace-grant", AgentWorkspaceGrantResponse.serializer(), AgentWorkspaceGrantResponse("a-bot", null))
        answer("POST", "$base/access/commands", io.hiki.core.accounts.AccessChangeResponse.serializer(), io.hiki.core.accounts.AccessChangeResponse())
        assertEquals(ShareCall.Ok(Unit), backend.removeEverywhere(AccessHolder.Agent("a-bot")))
        assertEquals(AgentWorkspaceGrantRequest(null), sent("PUT", "$base/agents/a-bot/workspace-grant", AgentWorkspaceGrantRequest.serializer()))
        val batches = requests.filter { it.path == "$base/access/commands" }.map { HikiJson.client.decodeFromString(AccessCommandsRequest.serializer(), it.body).commands }
        assertEquals(listOf(20, 2), batches.map { it.size }, "at most 20 commands a call")
        val commands = batches.flatten()
        assertTrue(commands.all { it.subject == SubjectRef(SubjectKinds.AGENT, "a-bot") && it.level == null && it.kind == AccessCommandKinds.SET_ENTRY })
        assertFalse(commands.any { it.pageId == "p-2" }, "an inherited page has no entry of its own to remove")

        refuse("POST", "$base/access/commands", 403, "readOnly", "needsFullAccess")
        assertIs<ShareCall.Refused>(backend.removeEverywhere(AccessHolder.Agent("a-bot")))
        assertEquals(ShareCall.NotFound, backend.removeEverywhere(AccessHolder.Agent("a-nobody")))
    }

    private companion object {
        const val WORKSPACE = "w-1"
    }
}
