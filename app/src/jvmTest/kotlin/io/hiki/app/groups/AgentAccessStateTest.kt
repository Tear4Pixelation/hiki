package io.hiki.app.groups

import io.hiki.app.sharing.ShareCall
import io.hiki.core.accounts.GroupScopeRef
import io.hiki.core.accounts.GroupSummary
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * M9.2 and M9.3 in Members & Groups (hiki/docs/ui-agents.md §1–§2) over the TEMPORARY stub: the one Add, roles on
 * every group row, May add agents, invite links carrying it, and Who has access of a personal workspace.
 */
class AgentAccessStateTest {
    @Test
    fun addOpensWithViewerAndAgentsOffAndAddsPeopleAndGroupsInOneStep() {
        val backend = StubGroupsBackend()
        val host = RecordingGroupsHost()
        val state = stubGroupsState(backend, host)
        state.openAdd()
        assertIs<GroupsDialog.Add>(state.dialog)
        val form = state.addForm
        assertEquals("viewer", form.role, "the role defaults to Viewer (as approved in the mockup)")
        assertFalse(form.mayAddAgents)
        assertFalse(form.agentsShown)

        // Groups are offered before anything is typed; Engineering has a role here and can't be picked again.
        val engineering = state.addGroupCandidates().first { it.group.id == StubGroupsBackend.ENGINEERING }
        assertEquals("viewer", engineering.role)
        val guild = state.addGroupCandidates().first { it.group.id == StubGroupsBackend.DESIGN_GUILD }
        assertFalse(guild.here)

        form.query = "olga"
        runBlocking { state.findPeopleToAdd(form.query) }
        val olga = state.addPeopleCandidates().single()
        state.pickToAdd(AddPick.Person(olga.userId, olga.username, olga.name))
        assertEquals("", form.query, "after a pick the list hides until typing again")
        assertTrue(state.addGroupCandidates().isEmpty())
        state.pickToAdd(AddPick.Group(guild.group))
        form.role = "editor"
        form.mayAddAgents = true
        state.confirmAdd()

        assertNull(state.dialog)
        assertEquals("add olga,${StubGroupsBackend.DESIGN_GUILD} editor true", backend.calls.single())
        assertEquals("Added Olga Brenner and Design guild as editors, who may add agents. Nobody gets an invitation; they have access now" to "Undo", host.snackbars.last())
        assertEquals(MembersTab.Members, state.tab)
        assertTrue(state.members!!.members.any { it.username == "olga.b" && it.role == "editor" })
        assertTrue(state.groups!!.organization.any { it.group.id == StubGroupsBackend.DESIGN_GUILD && it.role == "editor" })
        assertTrue("olga" in state.agentPermissions.people && StubGroupsBackend.DESIGN_GUILD in state.agentPermissions.groups)
    }

    @Test
    fun undoOfAddTakesItAllBackAndAdminNeverSendsTheSwitch() {
        val backend = StubGroupsBackend()
        val host = RecordingGroupsHost().apply { useActions = true }
        val state = stubGroupsState(backend, host)
        state.openAdd()
        val guild = state.addGroupCandidates().first { it.group.id == StubGroupsBackend.DESIGN_GUILD }.group
        state.pickToAdd(AddPick.Group(guild))
        state.addForm.role = "admin"
        assertTrue(state.addForm.agentsShown, "Admins always may add agents")
        state.confirmAdd()
        assertEquals("add ${StubGroupsBackend.DESIGN_GUILD} admin false", backend.calls.first())
        assertEquals(MembersTab.Groups, state.tab, "only groups added: the Groups tab")
        assertEquals("removeGroupHere ${StubGroupsBackend.DESIGN_GUILD}", backend.calls.last(), "Undo: a group that wasn't here leaves")
        assertTrue(state.groups!!.organization.none { it.group.id == StubGroupsBackend.DESIGN_GUILD })
    }

    @Test
    fun noRoleAddsPeopleToTheNoRoleList() {
        val backend = StubGroupsBackend()
        val host = RecordingGroupsHost()
        val state = stubGroupsState(backend, host)
        state.openAdd()
        state.addForm.query = "@olga.b"
        state.pickTypedToAdd()
        state.addForm.role = null
        assertEquals("Only pages shared with them", roleOrNoneDescription(state.addForm.role))
        state.confirmAdd()
        assertTrue(state.members!!.guests.any { it.username == "olga.b" })
        assertTrue(host.snackbars.last().first.startsWith("Added @olga.b with no role"), host.snackbars.last().first)
    }

    @Test
    fun aServerWithoutTheRouteSaysSoInsideTheDialog() {
        val backend = object : GroupsBackend by StubGroupsBackend() {
            override suspend fun add(request: AddRequest): ShareCall<AddResult> = ShareCall.Refused("notPossible", NOT_AVAILABLE_YET)
        }
        val state = stubGroupsState(StubGroupsBackend()).let { stub ->
            MembersGroupsState(backend, stub.workspaceName, stub.organization, stub.serverName, stub.myUsername, RecordingGroupsHost(), stub.scope).also { it.load() }
        }
        state.openAdd()
        state.pickToAdd(AddPick.Person("olga", "olga.b", "Olga Brenner"))
        state.addForm.mayAddAgents = true
        state.confirmAdd()
        assertIs<GroupsDialog.Add>(state.dialog, "the dialog stays open")
        assertEquals("Ontic cloud can’t give May add agents yet. Turn it off to add now", state.addForm.error)
    }

    @Test
    fun everyGroupHasARoleIncludingWorkspaceGroups() {
        val backend = StubGroupsBackend()
        val state = stubGroupsState(backend)
        val reviewers = state.groups!!.own.single { it.group.id == StubGroupsBackend.REVIEWERS }
        state.setGroupRole(reviewers, "editor")
        assertTrue("setGroupRole ${StubGroupsBackend.REVIEWERS} editor" in backend.calls)
        assertEquals("editor", state.groupRole(StubGroupsBackend.REVIEWERS))
        assertEquals("This workspace · 3 members · Editor of Ontic Labs · 2 pages", groupRowSupport(state.groups!!.own.single { it.group.id == StubGroupsBackend.REVIEWERS }, state.workspaceName))
    }

    @Test
    fun mayAddAgentsTogglesWithUndoAndAdminsAlwaysMay() {
        val backend = StubGroupsBackend()
        val host = RecordingGroupsHost()
        val state = stubGroupsState(backend, host)
        val members = state.members!!.members
        assertTrue(state.mayAddAgents(members.first { it.username == "mira.k" }), "an admin always may")
        assertTrue(state.mayAddAgents(members.first { it.username == "tomas" }))
        val ben = members.first { it.username == "ben.h" }
        assertFalse(state.mayAddAgents(ben))

        state.setMayAddAgents(AccessHolder.Person(ben.userId), "Ben Hartmann", true)
        assertTrue(state.mayAddAgents(ben))
        assertEquals("Ben may now add agents in Ontic Labs" to "Undo", host.snackbars.last())

        val engineering = state.groups!!.organization.first { it.group.id == StubGroupsBackend.ENGINEERING }
        assertFalse(state.mayAddAgents(engineering))
        host.useActions = true
        state.setMayAddAgents(AccessHolder.Group(engineering.group.id), "Engineering", true)
        assertEquals(listOf("setMayAddAgents ben true", "setMayAddAgents engineering true", "setMayAddAgents engineering false"), backend.calls)
        assertFalse(state.mayAddAgents(engineering), "Undo turned it off again")
        assertTrue(state.mayAddAgents(engineering.copy(role = "admin")))
    }

    @Test
    fun theHttpDefaultsSayNotAvailableYet() {
        val bare = object : GroupsBackend by StubGroupsBackend() {
            override suspend fun setMayAddAgents(holder: AccessHolder, mayAddAgents: Boolean): ShareCall<Unit> = ShareCall.Refused("notPossible", NOT_AVAILABLE_YET)
        }
        val host = RecordingGroupsHost()
        val stub = stubGroupsState()
        val state = MembersGroupsState(bare, stub.workspaceName, stub.organization, stub.serverName, stub.myUsername, host, stub.scope).also { it.load() }
        state.setMayAddAgents(AccessHolder.Person("ben"), "Ben Hartmann", true)
        assertEquals("Ontic cloud can’t change May add agents yet" to null, host.snackbars.last())
    }

    @Test
    fun inviteLinksCarryMayAddAgentsAndSayNoRole() {
        val backend = StubGroupsBackend()
        val state = stubGroupsState(backend)
        val invites = state.invites
        invites.load()
        val reviewersLink = invites.response!!.links.first { it.id == StubGroupsBackend.L_REVIEWERS }
        assertTrue(invites.mayAddAgents(reviewersLink))
        assertEquals("No role · Family", inviteLinkTitle(reviewersLink.copy(role = null, groups = listOf(io.hiki.core.accounts.GroupRef("f", "Family", GroupScopeRef("workspace", "w", "x"))))))
        invites.startNew()
        invites.form.role = "viewer"
        invites.form.mayAddAgents = true
        invites.create()
        assertTrue(backend.calls.any { it.startsWith("linkMayAddAgents") }, backend.calls.toString())
    }

    @Test
    fun aPersonalWorkspaceShowsWhoHasAccessWithoutRoles() {
        val backend = StubGroupsBackend()
        val state = stubGroupsState(backend, personal = true)
        assertTrue(state.personal)
        assertEquals("Who has access", state.pageName)
        assertFalse(state.canAdminister, "no role buttons, no Add in a personal workspace")
        val access = assertNotNull(state.whoHasAccess)
        assertEquals("Jan’s notes · personal workspace · 3 people, 2 groups, 2 agents", whoHasAccessSubtitle(state.workspaceName, access))
        assertEquals("3 pages, 1 editable", pagesWithEditable(3, 1))
        assertEquals("1 page, editable", pagesWithEditable(1, 1))
        assertEquals(listOf("Ontic", "Your group"), access.groups.map { personalScopeName(it.group) })
        assertEquals("Your agent · Can edit on 4 pages", "${agentOwnerText(access.agents[0])} · ${agentReachText(access.agents[0])}")
        assertEquals("Whole workspace", agentReachText(access.agents[1]))
        assertEquals(
            "Engineering follows Ontic’s membership: people who join get your pages, people who leave lose them. Family is yours alone.",
            groupsNote(access),
        )

        state.openPages(AccessHolder.Person(StubGroupsBackend.MIRA), "Mira Kovač")
        val pages = assertIs<GroupsDialog.Pages>(state.dialog)
        assertEquals(listOf("Holidays 2027", "Recipes"), pages.reach!!.entries.map { it.title })
        state.openPages(AccessHolder.Agent("claude"), "Claude")
        assertTrue((state.dialog as GroupsDialog.Pages).missing, "no list from the server yet: the dialog says so")

        state.askRemoveEverywhere(AccessHolder.Person(StubGroupsBackend.TOMAS), "Tomás Ruiz")
        val confirm = assertIs<GroupsDialog.Confirm>(state.dialog)
        assertEquals("Remove Tomás from Jan’s notes?", confirm.title)
        runBlocking { confirm.action() }
        assertTrue("removeEverywhere Person(userId=tomas)" in backend.calls)
    }

    @Test
    fun aMemberPageListsTheirAgentsHere() {
        val state = stubGroupsState()
        state.loadMember(StubGroupsBackend.MIRA)
        val agent = state.agentsHere[StubGroupsBackend.MIRA]!!.single()
        assertEquals("Can view on Budget", agentReachText(agent))
        state.loadMember(StubGroupsBackend.BEN)
        assertTrue(state.agentsHere[StubGroupsBackend.BEN]!!.isEmpty(), "none: the section stays hidden")
    }

    @Test
    fun theHeadCountsPeopleWithoutARole() {
        val state = stubGroupsState()
        assertTrue(headSubtitle(state.workspaceName, state.members, state.groups, personal = false).contains("2 without a role"))
        assertEquals("Engineering · Ontic", groupLabel("Engineering", GroupSummary("e", "Engineering", GroupScopeRef("org", "o", "Ontic"), memberCount = 1).scope))
    }

    @Test
    fun someoneAllowedOnlyThroughAGroupReadsSoOnTheirPage() {
        val state = stubGroupsState()
        val lea = state.members!!.members.first { it.userId == StubGroupsBackend.LEA }
        val engineering = io.hiki.core.accounts.GroupRef(StubGroupsBackend.ENGINEERING, "Engineering", GroupScopeRef("org", StubGroupsBackend.ORG, "Ontic"))
        val board = io.hiki.core.accounts.GroupRef(StubGroupsBackend.BOARD, "Board", GroupScopeRef("org", StubGroupsBackend.ORG, "Ontic"))
        val detail = io.hiki.core.accounts.MemberDetail(lea, roleReasons = listOf("group"), groups = emptyList(), mayAddAgents = true, mayAddAgentsSource = "group", mayAddAgentsViaGroups = listOf(engineering))
        assertEquals("Through Engineering", state.mayAddAgentsThroughGroups(detail))
        assertEquals("Through Engineering and Board", state.mayAddAgentsThroughGroups(detail.copy(mayAddAgentsViaGroups = listOf(engineering, board))))
        assertNull(state.mayAddAgentsThroughGroups(detail.copy(mayAddAgentsViaGroups = emptyList(), mayAddAgents = false)))
        // Their own switch on: the switch row, not the group's words.
        state.setMayAddAgents(AccessHolder.Person(StubGroupsBackend.LEA), "Lea Brandt", true)
        assertNull(state.mayAddAgentsThroughGroups(detail))
    }

    @Test
    fun personalComesFromTheServerNotTheSwitcher() {
        val backend = StubGroupsBackend().also { it.personal = true }
        // The switcher named an organization; the members' answer says personal.
        val state = MembersGroupsState(backend, "Jan’s notes", OrganizationContext(StubGroupsBackend.ORG, "Ontic", true), "Ontic cloud", "jan", RecordingGroupsHost(), stubGroupsState().scope).also { it.load() }
        assertTrue(state.personal)
        assertFalse(state.canAdminister)
        assertNotNull(state.whoHasAccess, "Who has access loads once the server says personal")
        val shared = stubGroupsState(StubGroupsBackend().also { it.personal = false })
        assertFalse(shared.personal)
    }
}
