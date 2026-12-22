package io.hiki.core.access

import io.hiki.core.access.AccessFixtures.ana
import io.hiki.core.access.AccessFixtures.ben
import io.hiki.core.access.AccessFixtures.page
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * docs/accounts.md A8–A10, A13, A30 (M8.6): organization roles in resolution. Table tests for [resolveMembership], an
 * exhaustive comparison with a naive oracle, a fuzz run through [resolveAccess] against [NaiveAccess] with
 * organization-derived facts, and the isolation property: one server is one organization (item 14, M9.1), and its roles
 * give nothing in anyone's personal workspace.
 */
class OrganizationAccessTest {
    private val anaId = UserId("ana")
    private val benId = UserId("ben")
    /** The server's one organization (item 14). */
    private val orgA = OrgId("org-1")

    // ---- Table tests ----

    @Test
    fun theOwnerOfAPersonalWorkspaceIsItsAdminWhateverTheirOrganizationRole() {
        for (orgRole in OrgRole.entries + listOf(null)) {
            val membership = resolveMembership(anaId, WorkspaceOwner.Person(anaId), storedRole = null, orgRole = orgRole)
            assertEquals(WorkspaceRole.Admin, membership.role)
            assertEquals(MembershipSource.OwnerUser, membership.source)
            assertEquals(setOf(ana, Subject.WorkspaceMembers), membership.subjects, "no OrgMembers subject in a personal workspace")
        }
    }

    @Test
    fun organizationAdminsNeverReadPersonalWorkspaces() {
        for (orgRole in OrgRole.entries) {
            val membership = resolveMembership(anaId, WorkspaceOwner.Person(benId), storedRole = null, orgRole = orgRole)
            assertEquals(null, membership.role, "$orgRole")
            assertEquals(setOf<Subject>(ana), membership.subjects)
        }
    }

    @Test
    fun ownersAndAdminsOfTheOwningOrganizationAreImplicitAdmins() {
        for (orgRole in listOf(OrgRole.Owner, OrgRole.Admin)) {
            val membership = resolveMembership(anaId, WorkspaceOwner.Organization(orgA), storedRole = WorkspaceRole.Viewer, orgRole = orgRole)
            assertEquals(WorkspaceRole.Admin, membership.role)
            assertEquals(MembershipSource.OrgAdmin, membership.source)
            assertEquals(setOf(ana, Subject.WorkspaceMembers, Subject.OrgMembers(orgA)), membership.subjects)
        }
    }

    @Test
    fun aStoredRoleInAnOrganizationWorkspaceNeedsOrganizationMembershipOrGuestStatus() {
        val member = resolveMembership(anaId, WorkspaceOwner.Organization(orgA), WorkspaceRole.Editor, OrgRole.Member)
        assertEquals(WorkspaceRole.Editor, member.role)
        assertEquals(MembershipSource.Direct, member.source)
        // Decided 2026-11-17: someone outside the organization added to one of its workspaces is its guest there.
        val guest = resolveMembership(anaId, WorkspaceOwner.Organization(orgA), WorkspaceRole.Editor, OrgRole.Guest)
        assertEquals(WorkspaceRole.Editor, guest.role)
        assertEquals(MembershipSource.Direct, guest.source)
        assertEquals(setOf(ana, Subject.WorkspaceMembers), guest.subjects, "a guest is never everyone in the organization")
        val stale = resolveMembership(anaId, WorkspaceOwner.Organization(orgA), WorkspaceRole.Editor, null)
        assertEquals(null, stale.role, "a member row of someone no longer in the organization counts for nothing")
        assertEquals(setOf<Subject>(ana), stale.subjects)
    }

    @Test
    fun guestsAreNotEveryoneInTheOrganization() {
        val guest = resolveMembership(anaId, WorkspaceOwner.Organization(orgA), null, OrgRole.Guest)
        assertFalse(Subject.OrgMembers(orgA) in guest.subjects)
        val member = resolveMembership(anaId, WorkspaceOwner.Organization(orgA), null, OrgRole.Member)
        assertEquals(null, member.role, "a member who hasn't joined has no role")
        assertTrue(Subject.OrgMembers(orgA) in member.subjects)
    }

    @Test
    fun theDirectoryListsOpenAndClosedWorkspacesToMembersOnlyAndNeverPrivateOnes() {
        for (access in OrgAccess.entries) {
            assertEquals(DirectoryListing.Hidden, directoryListing(null, access, isIn = false))
            assertEquals(DirectoryListing.Hidden, directoryListing(OrgRole.Guest, access, isIn = false))
            assertEquals(DirectoryListing.Hidden, directoryListing(OrgRole.Guest, access, isIn = true))
        }
        for (role in listOf(OrgRole.Owner, OrgRole.Admin, OrgRole.Member)) {
            assertEquals(DirectoryListing.Joinable, directoryListing(role, OrgAccess.Open, false))
            assertEquals(DirectoryListing.ListedClosed, directoryListing(role, OrgAccess.Closed, false))
            assertEquals(DirectoryListing.Hidden, directoryListing(role, OrgAccess.Private, false))
            for (access in OrgAccess.entries) assertEquals(DirectoryListing.AlreadyIn, directoryListing(role, access, true))
        }
    }

    @Test
    fun roleChangesFollowTheOrganizationTable() {
        assertEquals(RoleChangeVerdict.NeedsOrgAdmin, OrgPolicy.canChangeRole(OrgRole.Member, OrgRole.Guest, OrgRole.Member, 1))
        assertEquals(RoleChangeVerdict.NeedsOrgAdmin, OrgPolicy.canChangeRole(null, OrgRole.Member, OrgRole.Admin, 1))
        assertEquals(RoleChangeVerdict.Allowed, OrgPolicy.canChangeRole(OrgRole.Admin, OrgRole.Member, OrgRole.Admin, 1))
        assertEquals(RoleChangeVerdict.NeedsOrgOwner, OrgPolicy.canChangeRole(OrgRole.Admin, OrgRole.Member, OrgRole.Owner, 1))
        assertEquals(RoleChangeVerdict.NeedsOrgOwner, OrgPolicy.canChangeRole(OrgRole.Admin, OrgRole.Owner, OrgRole.Member, 2))
        assertEquals(RoleChangeVerdict.LastOwner, OrgPolicy.canChangeRole(OrgRole.Owner, OrgRole.Owner, OrgRole.Admin, 1))
        assertEquals(RoleChangeVerdict.LastOwner, OrgPolicy.canChangeRole(OrgRole.Owner, OrgRole.Owner, null, 1))
        assertEquals(RoleChangeVerdict.Allowed, OrgPolicy.canChangeRole(OrgRole.Owner, OrgRole.Owner, OrgRole.Admin, 2))
        assertTrue(OrgPolicy.canCreateWorkspace(OrgRole.Member, membersMayCreateWorkspaces = true))
        assertFalse(OrgPolicy.canCreateWorkspace(OrgRole.Member, membersMayCreateWorkspaces = false))
        assertTrue(OrgPolicy.canCreateWorkspace(OrgRole.Admin, membersMayCreateWorkspaces = false))
        assertFalse(OrgPolicy.canCreateWorkspace(OrgRole.Guest, membersMayCreateWorkspaces = true))
    }

    @Test
    fun removingAUsersAccessDeletesTheirEntriesGrantsAndMembershipOnly() {
        val type = AccessFixtures.type(1)
        val state = AccessState.EMPTY
            .applying(AccessCommand.SetEntry(page(1), ana, AccessLevel.Edit))
            .applying(AccessCommand.SetEntry(page(1), ben, AccessLevel.View))
            .applying(AccessCommand.SetEntry(page(2), ana, AccessLevel.None))
            .applying(AccessCommand.SetTypeGrant(type, ana, SchemaLevel.Edit, AccessLevel.View))
            .applying(AccessCommand.SetMember(anaId, WorkspaceRole.Editor))
            .applying(AccessCommand.SetMember(benId, WorkspaceRole.Viewer))
        val after = state.applying(AccessCommand.RemoveUserAccess(anaId))
        assertEquals(mapOf(page(1) to mapOf<Subject, AccessLevel>(ben to AccessLevel.View)), after.entries)
        assertEquals(emptyMap(), after.typeGrants)
        assertEquals(mapOf(benId to WorkspaceRole.Viewer), after.members)
    }

    // ---- The oracle ----

    /** A deliberately plain restatement of the rules, written from A8/A9/A30's tables, not from the code. */
    private fun naiveMembership(userId: UserId, owner: WorkspaceOwner, storedRole: WorkspaceRole?, orgRole: OrgRole?): Membership {
        val isOwnerUser = owner is WorkspaceOwner.Person && owner.userId == userId
        val owningOrg = (owner as? WorkspaceOwner.Organization)?.orgId
        val orgAdmin = owningOrg != null && (orgRole == OrgRole.Owner || orgRole == OrgRole.Admin)
        val orgMember = owningOrg != null && (orgRole == OrgRole.Owner || orgRole == OrgRole.Admin || orgRole == OrgRole.Member)
        val orgGuest = owningOrg != null && orgRole == OrgRole.Guest
        // M9.2 (accounts.md 15): in a personal workspace nobody but the owner has a role; an unregistered file keeps stored roles.
        val storedCounts = storedRole != null && owner !is WorkspaceOwner.Person && (owningOrg == null || orgMember || orgGuest)
        val role = when {
            isOwnerUser || orgAdmin -> WorkspaceRole.Admin
            storedCounts -> storedRole
            else -> null
        }
        val source = when {
            isOwnerUser -> MembershipSource.OwnerUser
            orgAdmin -> MembershipSource.OrgAdmin
            storedCounts -> MembershipSource.Direct
            else -> null
        }
        val subjects = buildSet<Subject> {
            add(Subject.User(userId))
            if (role != null) add(Subject.WorkspaceMembers)
            if (orgMember) add(Subject.OrgMembers(owningOrg!!))
        }
        return Membership(role, source, subjects, mayAddAgents = role == WorkspaceRole.Admin)
    }

    private val owners = listOf(WorkspaceOwner.Person(anaId), WorkspaceOwner.Person(benId), WorkspaceOwner.Organization(orgA), WorkspaceOwner.Unregistered)

    @Test
    fun membershipAgreesWithTheNaiveOracleOnEveryCombination() {
        for (owner in owners) for (stored in WorkspaceRole.entries + listOf(null)) for (orgRole in OrgRole.entries + listOf(null)) {
            assertEquals(naiveMembership(anaId, owner, stored, orgRole), resolveMembership(anaId, owner, stored, orgRole), "$owner $stored $orgRole")
        }
    }

    @Test
    fun resolutionWithOrganizationFactsAgreesWithTheNaiveOracleOnRandomTrees() {
        for (seed in 0 until 3_000) {
            val random = Random(seed)
            val tree = randomAccessTree(random, maxPages = if (seed % 50 == 0) 300 else 30, corrupt = seed % 7 == 0, descriptions = seed % 3 == 0)
            val owner = owners[random.nextInt(owners.size)]
            val stored = (WorkspaceRole.entries + listOf(null))[random.nextInt(WorkspaceRole.entries.size + 1)]
            val orgRole = (OrgRole.entries + listOf(null))[random.nextInt(OrgRole.entries.size + 1)]
            val settings = WorkspaceSettings(random.nextBoolean(), random.nextBoolean())
            val facts = membershipFacts(resolveMembership(anaId, owner, stored, orgRole), settings)
            val naiveFacts = PrincipalFacts(naiveMembership(anaId, owner, stored, orgRole).let { it.subjects }, naiveMembership(anaId, owner, stored, orgRole).role, settings)
            val all = resolveAll(facts, tree)
            for (pageId in tree.pageIds()) {
                val expected = NaiveAccess.level(naiveFacts, pageId, tree)
                assertEquals(expected, resolveAccess(facts, pageId, tree), "seed $seed $owner $stored $orgRole $pageId")
                assertEquals(expected, all.levelOf(pageId), "seed $seed resolveAll")
            }
        }
    }

    /**
     * Isolation (A30, item 15): in someone else's personal workspace, no role in the server's organization changes
     * anything, on every page of random trees whose entries also name `OrgMembers(org-1)`; and in a shared workspace
     * someone outside the organization (no role) resolves exactly as their own grants say.
     */
    @Test
    fun theOrganizationsRolesGiveNothingInPersonalWorkspaces() {
        for (seed in 0 until 2_000) {
            val random = Random(seed)
            val tree = randomAccessTree(random, maxPages = 40)
            val settings = WorkspaceSettings()
            val personal = membershipFacts(resolveMembership(anaId, WorkspaceOwner.Person(benId), null, null), settings)
            for (role in OrgRole.entries) {
                val inPersonal = membershipFacts(resolveMembership(anaId, WorkspaceOwner.Person(benId), null, role), settings)
                assertEquals(resolveAll(personal, tree), resolveAll(inPersonal, tree), "seed $seed $role in a personal workspace")
                assertFalse(Subject.OrgMembers(orgA) in inPersonal.subjects)
            }
            val outsider = membershipFacts(resolveMembership(anaId, WorkspaceOwner.Organization(orgA), null, null), settings)
            assertEquals(setOf<Subject>(ana), outsider.subjects, "seed $seed: outside the organization, only her own grants")
        }
    }
}
