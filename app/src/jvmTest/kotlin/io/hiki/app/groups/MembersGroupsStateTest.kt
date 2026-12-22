package io.hiki.app.groups

import io.hiki.core.accounts.GroupRef
import io.hiki.core.accounts.GroupScopeRef
import io.hiki.core.accounts.MemberRoleSources
import io.hiki.core.accounts.MemberSummary
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A Members & Groups host for tests: snackbars and navigation are recorded; [useActions] uses every Undo. */
class RecordingGroupsHost : MembersGroupsHost {
    val snackbars = mutableListOf<Pair<String, String?>>()
    val opened = mutableListOf<String>()
    var useActions = false

    override suspend fun showSnackbar(message: String, actionLabel: String?): Boolean {
        snackbars += message to actionLabel
        return useActions && actionLabel != null
    }

    override fun openGroup(groupId: String) {
        opened += "group $groupId"
    }

    override fun openMember(userId: String) {
        opened += "member $userId"
    }

    override fun backToList() {
        opened += "list"
    }
}

/** The state over the TEMPORARY stub; calls run at once (the stub never suspends), so tests read results directly. */
fun stubGroupsState(
    backend: StubGroupsBackend = StubGroupsBackend(),
    host: RecordingGroupsHost = RecordingGroupsHost(),
    administers: Boolean = true,
    personal: Boolean = false,
): MembersGroupsState = MembersGroupsState(
    backend = backend.also { it.personal = personal },
    workspaceName = if (personal) "Jan’s notes" else "Ontic Labs",
    organization = if (personal) null else OrganizationContext(StubGroupsBackend.ORG, "Ontic", administers),
    serverName = "Ontic cloud",
    myUsername = "jan",
    host = host,
    scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
).also { it.load() }

/** Members & Groups' logic and words (ui-groups.md §1.1–§1.7) over the TEMPORARY stub of the reference's people. */
class MembersGroupsStateTest {
    @Test
    fun theMembersListPutsImplicitAndDirectFirstAndFoldsLongGroups() {
        val state = stubGroupsState()
        val plan = planMembers(state.members!!.members)
        // Jan (Admin via Ontic), then direct by role: Mira (Admin), Tomás (Editor), Ben (Viewer); then three of Engineering.
        assertEquals(listOf("jan", "mira.k", "tomas", "ben.h", "felix.w", "ines", "kai"), plan.rows.map { it.username })
        assertEquals(listOf("Engineering" to 4), plan.more.map { (group, count) -> group.name to count })
    }

    @Test
    fun aMemberRowSaysWhereTheRoleComesFrom() {
        val state = stubGroupsState()
        val now = StubGroupsBackend.NOW
        fun line(username: String) = memberSupport(state.members!!.members.first { it.username == username }, "Ontic", now, state::groupRole)
        assertEquals("@jan · Admin via Ontic", line("jan"))
        assertEquals("@mira.k · since 3 October", line("mira.k"))
        assertEquals("@tomas · since 12 October · also Viewer via Engineering", line("tomas"))
        assertEquals("@lea · Viewer via Engineering", line("lea"))
    }

    @Test
    fun theHeadCountsMembersGuestsGroupsAndBlocked() {
        val state = stubGroupsState()
        assertEquals("Ontic Labs · 11 members, 2 without a role, 3 groups, 2 blocked", headSubtitle(state.workspaceName, state.members, state.groups, personal = false))
        assertEquals(
            "Jan’s notes · only you",
            headSubtitle("Jan’s notes", state.members!!.copy(members = state.members!!.members.take(1), guests = emptyList(), blocked = emptyList()), null, personal = true),
        )
    }

    @Test
    fun removingAGroupHerePreviewsAndAGuestsRemoveNamesTheirGroups() {
        val backend = StubGroupsBackend()
        val state = stubGroupsState(backend)
        val engineering = state.groups!!.organization.first { it.group.id == StubGroupsBackend.ENGINEERING }
        state.askRemoveGroupHere(engineering)
        val confirm = state.dialog as GroupsDialog.Confirm
        assertEquals("Remove Engineering from Ontic Labs?", confirm.title)
        assertTrue(confirm.preview != null, "What changes comes from the group's deletion preview for this workspace")
        kotlinx.coroutines.runBlocking { confirm.action() }
        assertTrue("removeGroupHere ${StubGroupsBackend.ENGINEERING}" in backend.calls)

        val guest = state.members!!.guests.first().copy(viaGroups = listOf(io.hiki.core.accounts.GroupRef("g", "Reviewers", io.hiki.core.accounts.GroupScopeRef("workspace", "w", "Ontic Labs"))))
        state.askRemoveGuest(guest)
        val ask = state.dialog as GroupsDialog.Confirm
        assertTrue("Reviewers" in ask.lede, ask.lede)
        kotlinx.coroutines.runBlocking { ask.action() }
        assertTrue("removeGuest ${guest.userId}" in backend.calls)
    }

    @Test
    fun invitesLinksAreForAdminsOnly() {
        val state = stubGroupsState()
        assertEquals(MembersTab.entries, state.tabs)
        state.tab = MembersTab.Groups
        assertEquals(MembersTab.Groups, state.tab)
    }

    @Test
    fun raisingAGroupAppliesAtOnceWithUndoAndLoweringPreviewsFirst() {
        val host = RecordingGroupsHost().apply { useActions = true }
        val backend = StubGroupsBackend()
        val state = stubGroupsState(backend, host)
        val engineering = state.groups!!.organization.first { it.group.id == StubGroupsBackend.ENGINEERING }
        state.setGroupRole(engineering, "editor")
        assertEquals("Engineering is an editor of Ontic Labs now" to "Undo", host.snackbars.last())
        // Undo set it back.
        assertEquals(listOf("setGroupRole engineering editor", "setGroupRole engineering viewer"), backend.calls)
        assertEquals("viewer", state.groupRole(StubGroupsBackend.ENGINEERING))

        state.setGroupRole(state.groups!!.organization.first { it.group.id == StubGroupsBackend.ENGINEERING }, null)
        val confirm = assertIs<GroupsDialog.Confirm>(state.dialog)
        assertEquals("Take Engineering’s role in Ontic Labs?", confirm.title)
        assertEquals("Lea Brandt", confirm.preview!!.changes.single().name)
        state.confirm()
        assertNull(state.groupRole(StubGroupsBackend.ENGINEERING))
        assertEquals("setGroupRole engineering none", backend.calls.last())
    }

    @Test
    fun addAGroupGivesViewerAndSaysNobodyIsInvited() {
        val host = RecordingGroupsHost()
        val state = stubGroupsState(host = host)
        val guild = state.groups!!.usable.first { it.id == StubGroupsBackend.DESIGN_GUILD }
        state.addGroupHere(guild)
        assertEquals("Design guild: Viewer of Ontic Labs. Its 5 members have access now; nobody gets an invitation", host.snackbars.last().first)
        assertEquals("viewer", state.groupRole(StubGroupsBackend.DESIGN_GUILD))
    }

    @Test
    fun removingSomeoneFromAGroupHasUndo() {
        val host = RecordingGroupsHost().apply { useActions = true }
        val backend = StubGroupsBackend()
        val state = stubGroupsState(backend, host)
        state.removeFromGroup(StubGroupsBackend.REVIEWERS, StubGroupsBackend.BEN, "Ben Hartmann", "Reviewers")
        assertEquals("Removed Ben from Reviewers. They lose what they reached only through it" to "Undo", host.snackbars.last())
        assertEquals(listOf("removeGroupMember reviewers ben", "addGroupMember reviewers ben"), backend.calls)
        assertTrue(state.groupDetails[StubGroupsBackend.REVIEWERS]!!.members!!.any { it.userId == StubGroupsBackend.BEN })
    }

    @Test
    fun newGroupChecksItsNameAndOpensTheGroup() {
        val host = RecordingGroupsHost()
        val backend = StubGroupsBackend()
        val state = stubGroupsState(backend, host)
        var error: String? = null
        state.createGroup("  ", GroupHome.Workspace, emptyList()) { error = it }
        assertEquals("Give the group a name", error)
        state.createGroup("x".repeat(61), GroupHome.Workspace, emptyList()) { error = it }
        assertEquals("At most 60 characters", error)
        state.createGroup("Reviewers", GroupHome.Workspace, emptyList()) { error = it }
        assertEquals("Ontic Labs already has a group called Reviewers", error)
        error = null
        state.dialog = GroupsDialog.NewGroup
        state.createGroup("Writers", GroupHome.Organization, listOf(PickedPerson(StubGroupsBackend.BEN, "ben.h", "Ben Hartmann"))) { error = it }
        assertNull(error)
        assertNull(state.dialog)
        assertTrue("createGroup Writers organization" in backend.calls)
        assertTrue(host.opened.last().startsWith("group g-"))
        assertEquals("Writers created with 1 member. Nobody gets an invitation", host.snackbars.last().first)
    }

    @Test
    fun deletingAGroupPreviewsThenGoesBackToTheList() {
        val host = RecordingGroupsHost()
        val backend = StubGroupsBackend()
        val state = stubGroupsState(backend, host)
        state.askDeleteGroup(StubGroupsBackend.REVIEWERS)
        val dialog = assertIs<GroupsDialog.Delete>(state.dialog)
        assertEquals(2, dialog.pageCount)
        assertNotNull(dialog.preview)
        state.deleteGroup()
        assertEquals("list", host.opened.last())
        assertTrue(state.groups!!.own.isEmpty())
    }

    @Test
    fun withoutTheServersPreviewsTheDialogsConfirmWithoutAList() {
        val state = stubGroupsState(StubGroupsBackend(previewsAvailable = false))
        state.askDeleteGroup(StubGroupsBackend.REVIEWERS)
        val dialog = assertIs<GroupsDialog.Delete>(state.dialog)
        assertNull(dialog.preview)
        assertTrue(dialog.previewMissing)
    }

    @Test
    fun blockingFromTheWholeOrganizationAndUndo() {
        val host = RecordingGroupsHost().apply { useActions = true }
        val backend = StubGroupsBackend()
        val state = stubGroupsState(backend, host)
        state.askBlock(StubGroupsBackend.LEA, "Lea Brandt", organizationBlockable = true)
        assertEquals(214, assertIs<GroupsDialog.Block>(state.dialog).preview!!.changes.single().pagesLost)
        state.setBlockScope(BlockScope.Organization)
        assertEquals(260, assertIs<GroupsDialog.Block>(state.dialog).preview!!.changes.single().pagesLost)
        state.setBlockNote("Left the company")
        state.block()
        assertEquals("Lea Brandt is blocked from all of Ontic. Access ended on every device" to "Undo", host.snackbars.last())
        assertEquals(listOf("block lea organization Left the company", "unblock lea organization"), backend.calls)
        assertTrue(state.members!!.members.any { it.userId == StubGroupsBackend.LEA })
    }

    @Test
    fun organizationBlocksAreToldApartForTheOrganizationsAdmins() {
        val state = stubGroupsState()
        assertTrue(state.isOrganizationBlock(StubGroupsBackend.HENRIK))
        assertFalse(state.isOrganizationBlock(StubGroupsBackend.NOAH))
        val notAdmin = stubGroupsState(administers = false)
        assertFalse(notAdmin.isOrganizationBlock(StubGroupsBackend.HENRIK))
    }

    @Test
    fun givingAGroupOnlyMemberADirectRoleAppliesAtOnceAndRemovingADirectRoleAsks() {
        val host = RecordingGroupsHost()
        val backend = StubGroupsBackend()
        val state = stubGroupsState(backend, host)
        val lea = state.member(StubGroupsBackend.LEA)!!
        assertTrue(isGroupOnly(lea))
        state.setMemberRole(lea, "editor")
        assertEquals("Lea Brandt has a direct role now: Editor. The highest wins" to "Undo", host.snackbars.last())
        val ben = state.member(StubGroupsBackend.BEN)!!
        state.setMemberRole(ben, null)
        val confirm = assertIs<GroupsDialog.Confirm>(state.dialog)
        assertEquals("Remove Ben Hartmann from Ontic Labs?", confirm.title)
        state.confirm()
        assertEquals("removeMember ben", backend.calls.last())
    }

    @Test
    fun theGroupMenuOffersWorkspaceGroupsAndTheOrganizationsForItsAdmins() {
        val state = stubGroupsState()
        val (own, organization) = state.groupMenuChoices()
        assertEquals(listOf("Reviewers"), own.map { it.name })
        assertEquals(listOf("Board", "Design guild", "Engineering"), organization.map { it.name })
    }

    @Test
    fun roleRanksAndLowering() {
        assertTrue(isLowering("viewer", null))
        assertTrue(isLowering("admin", "editor"))
        assertFalse(isLowering(null, "viewer"))
        assertFalse(isLowering("viewer", "editor"))
        val member = MemberSummary("x", "x", "X", "viewer", MemberRoleSources.GROUP, viaGroups = listOf(GroupRef("g", "Engineering", GroupScopeRef("org", "o", "Ontic")), GroupRef("h", "Design guild", GroupScopeRef("org", "o", "Ontic"))))
        assertEquals("Viewer via Engineering and Design guild", viaGroupsText(member))
        assertEquals("Viewer of Ontic Labs through Engineering and Design guild", memberRoleLine(member, "Ontic Labs", "Ontic"))
    }
}
