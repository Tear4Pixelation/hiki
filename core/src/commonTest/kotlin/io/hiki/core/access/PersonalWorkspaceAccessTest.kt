package io.hiki.core.access

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * M9.2 and M9.3 (docs/accounts.md "Decided by the user, 2026-11-19", items 15–17): a personal workspace gives no role to
 * anyone but its owner (stored rows and group roles count for nothing there), the server's organization groups reach its
 * pages through entries, and "may add agents" is resolved from people's and groups' flags, Admins always, a block first.
 */
class PersonalWorkspaceAccessTest {
    private val ownerId = UserId("owner")
    private val anaId = UserId("ana")
    private val orgId = OrgId("ontic")
    private val engineering = GroupId("engineering")
    private val family = GroupId("family")
    private val personal = WorkspaceOwner.Person(ownerId)
    private val shared = WorkspaceOwner.Organization(orgId)

    @Test
    fun aPersonalWorkspaceIgnoresStoredAndGroupRoles() {
        val membership = resolveMembership(anaId, personal, WorkspaceRole.Editor, OrgRole.Member, mapOf(engineering to WorkspaceRole.Admin, family to WorkspaceRole.Viewer))
        assertNull(membership.role, "no workspace role for anyone but the owner (accounts.md 15)")
        assertNull(membership.source)
        assertFalse(Subject.WorkspaceMembers in membership.subjects, "no members row in a personal workspace")
        assertTrue(Subject.Group(engineering) in membership.subjects && Subject.Group(family) in membership.subjects, "groups still reach pages")
        assertTrue(membership.viaGroups.isEmpty())
        val owner = resolveMembership(ownerId, personal, null, null)
        assertEquals(WorkspaceRole.Admin, owner.role)
        assertEquals(MembershipSource.OwnerUser, owner.source)
        val unregistered = resolveMembership(anaId, WorkspaceOwner.Unregistered, WorkspaceRole.Editor, null, mapOf(family to WorkspaceRole.Admin))
        assertEquals(WorkspaceRole.Admin, unregistered.role, "a file without a registry owner keeps the earlier rule")
    }

    @Test
    fun anOrganizationGroupSharesAPersonalPageButGivesNoRole() {
        val page = AccessFixtures.page(1)
        val other = AccessFixtures.page(2)
        val tree = FixtureAccessTree(
            parents = mapOf(page to null, other to null),
            entryMap = mapOf(page to mapOf(Subject.Group(engineering) to AccessLevel.Edit)),
        )
        val facts = membershipFacts(resolveMembership(anaId, personal, WorkspaceRole.Viewer, OrgRole.Member, mapOf(engineering to WorkspaceRole.Editor)), WorkspaceSettings())
        assertEquals(AccessLevel.Edit, resolveAccess(facts, page, tree))
        assertEquals(AccessLevel.None, resolveAccess(facts, other, tree), "the stored Viewer row and the group's role give nothing else")
    }

    @Test
    fun mayAddAgentsComesFromAdminsFlagsAndCountingGroups() {
        val flags = setOf<Subject>(Subject.User(anaId), Subject.Group(engineering))
        // Admins always (computed, not stored).
        assertTrue(resolveMembership(ownerId, personal, null, null).mayAddAgents)
        assertTrue(resolveMembership(anaId, shared, null, OrgRole.Admin).mayAddAgents)
        // A person's own flag, with no role at all.
        val noRole = resolveMembership(anaId, shared, null, OrgRole.Member, agentFlags = setOf(Subject.User(anaId)))
        assertNull(noRole.role)
        assertTrue(noRole.mayAddAgents)
        assertEquals(setOf<Subject>(Subject.User(anaId)), noRole.mayAddAgentsVia)
        // A group's flag.
        val viaGroup = resolveMembership(anaId, shared, WorkspaceRole.Viewer, OrgRole.Member, mapOf(engineering to null), agentFlags = setOf(Subject.Group(engineering)))
        assertTrue(viaGroup.mayAddAgents)
        assertEquals(setOf<Subject>(Subject.Group(engineering)), viaGroup.mayAddAgentsVia)
        // Nobody else.
        assertFalse(resolveMembership(anaId, shared, WorkspaceRole.Editor, OrgRole.Member).mayAddAgents, "an Editor without the flag")
        assertFalse(resolveMembership(anaId, shared, null, null, agentFlags = flags).mayAddAgents, "someone outside the organization, not its guest")
        // A block beats it, the organization's and the workspace's.
        assertFalse(resolveMembership(anaId, shared, WorkspaceRole.Editor, OrgRole.Member, mapOf(engineering to null), BlockedBy.Org(orgId), flags).mayAddAgents)
        assertFalse(resolveMembership(anaId, shared, WorkspaceRole.Editor, OrgRole.Member, emptyMap(), BlockedBy.Workspace, flags).mayAddAgents)
        // In a personal workspace only the owner.
        assertFalse(resolveMembership(anaId, personal, WorkspaceRole.Editor, OrgRole.Member, mapOf(engineering to null), agentFlags = flags).mayAddAgents)
    }

    @Test
    fun theFlagIsStoredAppliedAndRemovedWithItsHolder() {
        var access = AccessState.EMPTY
        access = access.applying(AccessCommand.SetMayAddAgents(Subject.User(anaId), true))
        access = access.applying(AccessCommand.SetMayAddAgents(Subject.Group(engineering), true))
        access = access.applying(AccessCommand.SetMayAddAgents(Subject.WorkspaceMembers, true))
        assertEquals(setOf<Subject>(Subject.User(anaId), Subject.Group(engineering)), access.mayAddAgents, "only people and groups hold it")
        assertEquals(setOf<Subject>(Subject.Group(engineering)), access.applying(AccessCommand.RemoveMember(anaId)).mayAddAgents)
        assertEquals(setOf<Subject>(Subject.Group(engineering)), access.applying(AccessCommand.RemoveUserAccess(anaId)).mayAddAgents)
        assertEquals(setOf<Subject>(Subject.User(anaId)), access.applying(AccessCommand.RemoveGroupAccess(engineering)).mayAddAgents)
        assertEquals(setOf<Subject>(Subject.Group(engineering)), access.applying(AccessCommand.SetMayAddAgents(Subject.User(anaId), false)).mayAddAgents)
        // A role change leaves the flag alone (it is its own permission).
        assertEquals(access.mayAddAgents, access.applying(AccessCommand.SetMember(anaId, WorkspaceRole.Viewer)).mayAddAgents)
    }

    @Test
    fun membershipInputsFollowTheFlagCommands() {
        val inputs = MembershipInputs(anaId, shared, WorkspaceRole.Editor, OrgRole.Member, mapOf(engineering to null))
        assertFalse(inputs.membership().mayAddAgents)
        val allowed = inputs.after(AccessCommand.SetMayAddAgents(Subject.Group(engineering), true))
        assertTrue(allowed.membership().mayAddAgents)
        assertFalse(allowed.after(AccessCommand.RemoveGroupAccess(engineering)).membership().mayAddAgents)
        assertFalse(allowed.after(AccessCommand.Block(anaId)).membership().mayAddAgents, "a block beats it")
    }

    @Test
    fun onlyWorkspaceAdminsSetTheFlagAndOnlyForPeopleAndGroups() {
        val tree = FixtureAccessTree(parents = emptyMap())
        val admin = AccessPolicy(PrincipalFacts(setOf(Subject.User(ownerId)), WorkspaceRole.Admin, WorkspaceSettings()), tree)
        val editor = AccessPolicy(PrincipalFacts(setOf(Subject.User(anaId), Subject.WorkspaceMembers), WorkspaceRole.Editor, WorkspaceSettings()), tree)
        assertEquals(CommandVerdict.Allowed, admin.authorize(AccessCommand.SetMayAddAgents(Subject.User(anaId), true)))
        assertEquals(CommandVerdict.Allowed, admin.authorize(AccessCommand.SetMayAddAgents(Subject.Group(engineering), false)))
        assertEquals(CommandVerdict.Refused(CommandRefusalReason.NotAnAgentSubject), admin.authorize(AccessCommand.SetMayAddAgents(Subject.Link(LinkId("link")), true)))
        assertEquals(CommandVerdict.Refused(CommandRefusalReason.NeedsWorkspaceAdmin), editor.authorize(AccessCommand.SetMayAddAgents(Subject.User(anaId), true)))
    }
}
