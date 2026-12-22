package io.hiki.core.access

import io.hiki.core.access.AccessFixtures.page
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * docs/accounts.md §7a (GR1–GR13), core part (GR-M1): groups in membership and resolution, blocks, the person-level
 * restriction, the group and block policies, previews and the share dialog's group rows. The oracle is a plain
 * restatement of GR2 and GR13 written from the spec; the properties are GR3's "Core" list.
 */
class GroupAccessTest {
    private val anaId = UserId("ana")
    private val benId = UserId("ben")
    private val orgA = OrgId("org-a")
    private val orgB = OrgId("org-b")
    private val engineering = GroupId("engineering")
    private val reviewers = GroupId("reviewers")
    private val owners = listOf(
        WorkspaceOwner.Person(anaId), WorkspaceOwner.Person(benId), WorkspaceOwner.Organization(orgA), WorkspaceOwner.Organization(orgB),
        WorkspaceOwner.Unregistered,
    )

    // ---- Membership: the oracle ----

    /**
     * GR2 + GR13 + accounts.md 15 and 17 restated: the highest of implicit, stored and group roles; group roles only for
     * organization members in organization workspaces; in a personal workspace nobody but the owner has a role (M9.2);
     * "may add agents" for Admins, or a counting person's or group's flag (M9.3).
     */
    private fun naiveMembership(
        userId: UserId,
        owner: WorkspaceOwner,
        stored: WorkspaceRole?,
        orgRole: OrgRole?,
        groups: Map<GroupId, WorkspaceRole?>,
        blocked: BlockedBy?,
        agentFlags: Set<Subject> = emptySet(),
    ): Membership {
        if (blocked != null) return Membership(null, null, setOf(Subject.User(userId)), blocked = blocked)
        val owningOrg = (owner as? WorkspaceOwner.Organization)?.orgId
        val personal = owner is WorkspaceOwner.Person
        val ownerUser = owner is WorkspaceOwner.Person && owner.userId == userId
        val orgAdmin = owningOrg != null && (orgRole == OrgRole.Owner || orgRole == OrgRole.Admin)
        val orgMember = owningOrg != null && orgRole != null && orgRole != OrgRole.Guest
        val storedCounts = !personal && stored != null && (owningOrg == null || orgRole != null)
        val groupsCount = !personal && (owningOrg == null || orgMember)
        val candidates = mutableListOf<WorkspaceRole>()
        if (ownerUser || orgAdmin) candidates += WorkspaceRole.Admin
        if (storedCounts) candidates += stored!!
        val counting = if (groupsCount) groups.filterValues { it != null } else emptyMap()
        candidates += counting.values.filterNotNull()
        val role = candidates.minByOrNull { it.ordinal }
        val source = when {
            role == null -> null
            ownerUser -> MembershipSource.OwnerUser
            orgAdmin -> MembershipSource.OrgAdmin
            storedCounts && stored == role -> MembershipSource.Direct
            else -> MembershipSource.Group
        }
        val subjects = buildSet<Subject> {
            add(Subject.User(userId))
            if (role != null) add(Subject.WorkspaceMembers)
            if (orgMember) add(Subject.OrgMembers(owningOrg!!))
            groups.keys.forEach { add(Subject.Group(it)) }
        }
        val agentsVia = buildSet<Subject> {
            if (role == WorkspaceRole.Admin) return@buildSet
            if (!personal && (owningOrg == null || orgRole != null) && Subject.User(userId) in agentFlags) add(Subject.User(userId))
            if (groupsCount) groups.keys.filter { Subject.Group(it) in agentFlags }.forEach { add(Subject.Group(it)) }
        }
        return Membership(role, source, subjects, counting.keys, null, mayAddAgents = role == WorkspaceRole.Admin || agentsVia.isNotEmpty(), mayAddAgentsVia = agentsVia)
    }

    private val roleChoices: List<WorkspaceRole?> = WorkspaceRole.entries + listOf(null)

    /** "May add agents" flags of the workspace (M9.3): none, Ana's own, a group's, someone else's and a link (ignored). */
    private val agentFlagChoices: List<Set<Subject>> = listOf(
        emptySet(),
        setOf(Subject.User(anaId)),
        setOf(Subject.Group(reviewers)),
        setOf(Subject.User(benId), Subject.Group(GroupId("other"))),
    )

    @Test
    fun membershipWithGroupsAndBlocksAgreesWithTheOracleOnEveryCombination() {
        val groupChoices = listOf(
            emptyMap(),
            mapOf(engineering to null),
        ) + roleChoices.flatMap { first -> roleChoices.map { second -> mapOf(engineering to first, reviewers to second) } }
        for (owner in owners) for (stored in roleChoices) for (orgRole in OrgRole.entries + listOf(null)) for (groups in groupChoices) {
            for (blocked in listOf(null, BlockedBy.Workspace, BlockedBy.Org(orgA))) for (flags in agentFlagChoices) {
                assertEquals(
                    naiveMembership(anaId, owner, stored, orgRole, groups, blocked, flags),
                    resolveMembership(anaId, owner, stored, orgRole, groups, blocked, flags),
                    "$owner $stored $orgRole $groups $blocked $flags",
                )
            }
        }
    }

    @Test
    fun aMemberOnlyThroughAGroupIsAMember() {
        val membership = resolveMembership(anaId, WorkspaceOwner.Organization(orgA), null, OrgRole.Member, mapOf(engineering to WorkspaceRole.Editor))
        assertEquals(WorkspaceRole.Editor, membership.role)
        assertEquals(MembershipSource.Group, membership.source)
        assertEquals(setOf(engineering), membership.viaGroups)
        assertTrue(Subject.WorkspaceMembers in membership.subjects)
        val guest = resolveMembership(anaId, WorkspaceOwner.Organization(orgA), null, OrgRole.Guest, mapOf(reviewers to WorkspaceRole.Editor))
        assertNull(guest.role, "a group's workspace role counts only for organization members (GR-3)")
        assertTrue(Subject.Group(reviewers) in guest.subjects, "the guest keeps the group's page and type grants")
    }

    @Test
    fun resolutionWithGroupsAgreesWithTheNaiveOracleOnRandomTrees() {
        for (seed in 0 until 3_000) {
            val random = Random(seed)
            val tree = randomAccessTree(random, maxPages = if (seed % 50 == 0) 300 else 30, corrupt = seed % 7 == 0, descriptions = seed % 3 == 0)
            val owner = owners[random.nextInt(owners.size)]
            val stored = roleChoices[random.nextInt(roleChoices.size)]
            val orgRole = (OrgRole.entries + listOf(null))[random.nextInt(OrgRole.entries.size + 1)]
            val groups = buildMap {
                if (random.nextBoolean()) put(GroupId("group-1"), roleChoices[random.nextInt(roleChoices.size)])
                if (random.nextBoolean()) put(GroupId("group-2"), roleChoices[random.nextInt(roleChoices.size)])
            }
            val blocked = if (random.nextInt(10) == 0) BlockedBy.Workspace else null
            val settings = WorkspaceSettings(random.nextBoolean(), random.nextBoolean())
            val facts = membershipFacts(resolveMembership(anaId, owner, stored, orgRole, groups, blocked), settings, links = setOf(LinkId("link-1")))
            val naive = naiveMembership(anaId, owner, stored, orgRole, groups, blocked)
            val naiveFacts = PrincipalFacts(if (blocked != null) naive.subjects else naive.subjects + AccessFixtures.link, naive.role, settings, blocked = blocked)
            val all = resolveAll(facts, tree)
            for (pageId in tree.pageIds()) {
                val expected = NaiveAccess.level(naiveFacts, pageId, tree)
                assertEquals(expected, resolveAccess(facts, pageId, tree), "seed $seed $owner $stored $orgRole $groups $pageId")
                assertEquals(expected, all.levelOf(pageId), "seed $seed resolveAll")
                assertEquals(expected, explainAccess(facts, pageId, tree).level, "seed $seed explainAccess")
            }
        }
    }

    // ---- GR3's properties ----

    @Test
    fun addingAUserToAGroupNeverLowersAnythingAndRemovingNeverRaises() {
        for (seed in 0 until 2_000) {
            val random = Random(seed)
            val tree = randomAccessTree(random, maxPages = 30, descriptions = random.nextBoolean())
            val owner = owners[random.nextInt(owners.size)]
            val stored = roleChoices[random.nextInt(roleChoices.size)]
            val orgRole = (OrgRole.entries + listOf(null))[random.nextInt(OrgRole.entries.size + 1)]
            val base = MembershipInputs(anaId, owner, stored, orgRole, if (random.nextBoolean()) mapOf(GroupId("group-2") to roleChoices.random(random)) else emptyMap())
            val withGroup = base.copy(groups = base.groups + (GroupId("group-1") to roleChoices.random(random)))
            val before = resolveAll(base.facts(), tree)
            val after = resolveAll(withGroup.facts(), tree)
            for (pageId in tree.pageIds()) {
                assertTrue(after.levelOf(pageId) >= before.levelOf(pageId), "seed $seed $pageId: joining lowered ${before.levelOf(pageId)} to ${after.levelOf(pageId)}")
            }
            val policyBefore = AccessPolicy(base.facts(), tree)
            val policyAfter = AccessPolicy(withGroup.facts(), tree)
            for (typeId in tree.typeIds()) assertTrue(policyAfter.schemaLevel(typeId) >= policyBefore.schemaLevel(typeId), "seed $seed schema $typeId")
        }
    }

    /** "A group is a shorthand": a group's (non-restricting) entries and grants equal the same entries for its only member. */
    @Test
    fun aGroupEqualsItsMembersEquivalentPersonalEntries() {
        val group = Subject.Group(GroupId("group-1"))
        val user = Subject.User(UserId("member"))
        for (seed in 0 until 2_000) {
            val random = Random(seed)
            val tree = randomAccessTree(random, maxPages = 30)
            val asGroup = tree.copy(
                entryMap = tree.entryMap.mapValues { (_, entries) -> entries.filterKeys { it != user && !(it == group && entries[it] == AccessLevel.None) } },
                grants = tree.grants.mapValues { (_, grants) -> grants - user },
            )
            fun Subject.rewritten(): Subject = if (this == group) user else this
            val asPerson = asGroup.copy(
                entryMap = asGroup.entryMap.mapValues { (_, entries) -> entries.mapKeys { it.key.rewritten() } },
                grants = asGroup.grants.mapValues { (typeId, grants) ->
                    grants.entries.associate { (subject, grant) -> subject.rewritten() to grant.copy(subject = subject.rewritten(), typeId = typeId) }
                },
            )
            val role = roleChoices[random.nextInt(roleChoices.size)]
            val subjects = setOfNotNull(user, Subject.WorkspaceMembers.takeIf { role != null })
            val inGroup = PrincipalFacts(subjects + group, role)
            val alone = PrincipalFacts(subjects, role)
            assertEquals(resolveAll(alone, asPerson), resolveAll(inGroup, asGroup), "seed $seed")
        }
    }

    @Test
    fun aBlockedPrincipalResolvesAsAStrangerWhateverItHolds() {
        for (seed in 0 until 1_000) {
            val random = Random(seed)
            val tree = randomAccessTree(random, maxPages = 30, descriptions = true)
            val facts = randomPrincipal(random).copy(active = true, blocked = BlockedBy.Org(orgA))
            assertEquals(AccessMap(emptyMap()), resolveAll(facts, tree), "seed $seed")
            for (typeId in tree.typeIds()) assertEquals(SchemaLevel.None, AccessPolicy(facts, tree).schemaLevel(typeId))
            assertEquals(io.hiki.core.sync.FeedVisibility.NOTHING, io.hiki.core.sync.feedVisibility(facts, tree))
            assertFalse(io.hiki.core.sync.isCompletePrincipal(facts.copy(workspaceRole = WorkspaceRole.Admin), tree))
        }
    }

    @Test
    fun unblockingRestoresExactlyThePreviousResolution() {
        for (seed in 0 until 500) {
            val random = Random(seed)
            val tree = randomAccessTree(random, maxPages = 30)
            val inputs = MembershipInputs(anaId, owners.random(random), roleChoices.random(random), OrgRole.entries.random(random), mapOf(GroupId("group-1") to roleChoices.random(random)), links = setOf(LinkId("link-1")))
            val before = resolveAll(inputs.facts(), tree)
            val blocked = inputs.after(AccessCommand.Block(anaId))
            assertEquals(AccessMap(emptyMap()), resolveAll(blocked.facts(), tree))
            assertEquals(before, resolveAll(blocked.after(AccessCommand.Unblock(anaId)).facts(), tree), "seed $seed")
        }
    }

    // ---- Usability, policies ----

    @Test
    fun groupsAreUsableOnlyInTheirScope() {
        val orgWorkspace = WorkspaceOwner.Organization(orgA)
        assertTrue(groupUsableIn(GroupScope.Org(orgA), orgWorkspace, "w1"))
        assertFalse(groupUsableIn(GroupScope.Org(orgA), WorkspaceOwner.Organization(orgB), "w1"), "another organization's workspace")
        // accounts.md 16 (M9.2, reverses GR-4): the server's organization groups are usable in a personal workspace only
        // when the caller passes that organization (the setting is on and the owner is its member).
        assertFalse(groupUsableIn(GroupScope.Org(orgA), WorkspaceOwner.Person(anaId), "w1"), "a personal workspace without the server's organization")
        assertTrue(groupUsableIn(GroupScope.Org(orgA), WorkspaceOwner.Person(anaId), "w1", personalOrgGroups = orgA), "a personal workspace, sharing on")
        assertFalse(groupUsableIn(GroupScope.Org(orgB), WorkspaceOwner.Person(anaId), "w1", personalOrgGroups = orgA), "never another organization's groups")
        assertFalse(groupUsableIn(GroupScope.Org(orgA), WorkspaceOwner.Unregistered, "w1", personalOrgGroups = orgA))
        assertFalse(groupUsableIn(GroupScope.Org(orgA), WorkspaceOwner.Organization(orgB), "w1", personalOrgGroups = orgA), "the setting is for personal workspaces")
        assertTrue(groupUsableIn(GroupScope.Workspace("w1"), WorkspaceOwner.Person(anaId), "w1"))
        assertFalse(groupUsableIn(GroupScope.Workspace("w1"), orgWorkspace, "w2"))
    }

    @Test
    fun groupPolicyFollowsGr2AndGr7() {
        val orgScope = GroupScope.Org(orgA)
        assertTrue(GroupPolicy.canCreate(orgScope, OrgRole.Admin, membersMayCreateGroups = false, workspaceAdmin = false))
        assertFalse(GroupPolicy.canCreate(orgScope, OrgRole.Member, membersMayCreateGroups = false, workspaceAdmin = true), "workspace owners use organization groups, they don't create them")
        assertTrue(GroupPolicy.canCreate(orgScope, OrgRole.Member, membersMayCreateGroups = true, workspaceAdmin = false))
        assertFalse(GroupPolicy.canCreate(orgScope, OrgRole.Guest, membersMayCreateGroups = true, workspaceAdmin = false))
        assertTrue(GroupPolicy.canCreate(GroupScope.Workspace("w1"), null, false, workspaceAdmin = true))
        assertFalse(GroupPolicy.canCreate(GroupScope.Workspace("w1"), OrgRole.Owner, false, workspaceAdmin = false))
        val synced = GroupRecord(engineering, orgScope, "Engineering", sso = SsoGroupLink("okta", "ext-1", "claim"))
        assertFalse(GroupPolicy.canEditMembers(synced, isManager = true, isScopeAdmin = true), "SSO groups' members are the provider's")
        assertTrue(GroupPolicy.canEditMembers(synced.copy(sso = null), isManager = true, isScopeAdmin = false))
        assertFalse(GroupPolicy.canDelete(isScopeAdmin = false), "managers don't delete (GR-5)")
        val workspaceGroup = GroupRecord(reviewers, GroupScope.Workspace("w1"), "Reviewers")
        assertTrue(GroupPolicy.canPromote(workspaceGroup, WorkspaceOwner.Organization(orgA), OrgRole.Admin))
        assertFalse(GroupPolicy.canPromote(workspaceGroup, WorkspaceOwner.Organization(orgA), OrgRole.Member))
        assertFalse(GroupPolicy.canPromote(workspaceGroup, WorkspaceOwner.Person(anaId), OrgRole.Owner))
        assertFalse(GroupPolicy.canSeeMembers(orgScope, OrgRole.Guest, workspaceMember = true, isManager = false, isScopeAdmin = false), "guests: names and sizes only")
        assertTrue(GroupPolicy.canSeeMembers(orgScope, OrgRole.Member, workspaceMember = false, isManager = false, isScopeAdmin = false))
        assertFalse(GroupPolicy.canSeeMembers(GroupScope.Workspace("w1"), OrgRole.Member, workspaceMember = false, isManager = false, isScopeAdmin = false))
        assertEquals("engineering", GroupNames.key("  Engineering "))
        assertNull(GroupNames.normalized("   "))
        assertNull(GroupNames.normalized("x".repeat(61)))
    }

    /** Mutation 17: blocking an organization Admin by an Admin, or an Owner, is refused. */
    @Test
    fun blockPolicyFollowsGr13sTable() {
        val mira = UserId("mira")
        assertEquals(BlockVerdict.Allowed, BlockPolicy.inOrganization(anaId, OrgRole.Admin, mira, OrgRole.Member))
        assertEquals(BlockVerdict.Allowed, BlockPolicy.inOrganization(anaId, OrgRole.Admin, mira, OrgRole.Guest))
        assertEquals(BlockVerdict.NeedsOrgOwner, BlockPolicy.inOrganization(anaId, OrgRole.Admin, mira, OrgRole.Admin))
        assertEquals(BlockVerdict.Allowed, BlockPolicy.inOrganization(anaId, OrgRole.Owner, mira, OrgRole.Admin))
        assertEquals(BlockVerdict.Exempt, BlockPolicy.inOrganization(anaId, OrgRole.Owner, mira, OrgRole.Owner))
        assertEquals(BlockVerdict.NeedsAdmin, BlockPolicy.inOrganization(anaId, OrgRole.Member, mira, OrgRole.Member))
        assertEquals(BlockVerdict.Self, BlockPolicy.inOrganization(anaId, OrgRole.Owner, anaId, OrgRole.Owner))
        val orgWorkspace = WorkspaceOwner.Organization(orgA)
        assertEquals(BlockVerdict.Exempt, BlockPolicy.inWorkspace(benId, true, mira, resolveMembership(mira, orgWorkspace, null, OrgRole.Admin)), "organization admins can't be restricted")
        assertEquals(BlockVerdict.Exempt, BlockPolicy.inWorkspace(benId, true, anaId, resolveMembership(anaId, WorkspaceOwner.Person(anaId), null, null)), "the owner")
        assertEquals(BlockVerdict.Allowed, BlockPolicy.inWorkspace(benId, true, mira, resolveMembership(mira, orgWorkspace, WorkspaceRole.Admin, OrgRole.Member)), "a stored Admin can be blocked")
        assertEquals(BlockVerdict.NeedsAdmin, BlockPolicy.inWorkspace(benId, false, mira, resolveMembership(mira, orgWorkspace, null, OrgRole.Member)))
    }

    // ---- State, previews, the share dialog ----

    @Test
    fun removingAGroupsAccessDeletesItsEntriesGrantsAndRoleOnly() {
        val group = Subject.Group(engineering)
        val type = AccessFixtures.type(1)
        val state = AccessState.EMPTY
            .applying(AccessCommand.SetEntry(page(1), group, AccessLevel.Edit))
            .applying(AccessCommand.SetEntry(page(1), AccessFixtures.ben, AccessLevel.View))
            .applying(AccessCommand.SetTypeGrant(type, group, SchemaLevel.View, AccessLevel.View))
            .applying(AccessCommand.SetGroupRole(engineering, WorkspaceRole.Editor))
            .applying(AccessCommand.SetGroupRole(reviewers, WorkspaceRole.Viewer))
            .applying(AccessCommand.Block(benId))
        val after = state.applying(AccessCommand.RemoveGroupAccess(engineering))
        assertEquals(mapOf(page(1) to mapOf<Subject, AccessLevel>(AccessFixtures.ben to AccessLevel.View)), after.entries)
        assertEquals(emptyMap(), after.typeGrants)
        assertEquals(mapOf(reviewers to WorkspaceRole.Viewer), after.groupRoles)
        assertEquals(setOf(benId), after.blocked)
        assertEquals(emptySet(), after.applying(AccessCommand.Unblock(benId)).blocked)
        assertEquals(setOf(benId), after.applying(AccessCommand.RemoveUserAccess(benId)).blocked, "removing access never lifts a block")
    }

    private val tree = FixtureAccessTree(mapOf(page(1) to null, page(2) to page(1), page(3) to null))

    @Test
    fun previewingAGroupDeletionCountsItsMembersLossesAndTheActorsOwn() {
        val orgWorkspace = WorkspaceOwner.Organization(orgA)
        val withEntry = tree.withEntry(page(1), Subject.Group(engineering), AccessLevel.Edit)
        val admin = MembershipInputs(UserId("admin"), orgWorkspace, null, OrgRole.Admin)
        val member = MembershipInputs(benId, orgWorkspace, null, OrgRole.Member, mapOf(engineering to null))
        val preview = previewGroupChange(AccessCommand.RemoveGroupAccess(engineering), admin, withEntry, listOf(member))
        assertEquals(CommandVerdict.Allowed, preview.verdict)
        assertEquals(2, preview.affected.single().pagesLost)
        assertFalse(preview.lowersOwnAccess)
        // An Editor through the group lowering the group's role to Viewer locks herself out of editing.
        val editor = MembershipInputs(anaId, orgWorkspace, null, OrgRole.Member, mapOf(engineering to WorkspaceRole.Admin))
        val lowering = previewGroupChange(AccessCommand.SetGroupRole(engineering, WorkspaceRole.Viewer), editor, tree, listOf(editor))
        assertTrue(lowering.lowersOwnAccess || lowering.actor.pagesChanged > 0)
        assertEquals(3, lowering.affected.single().pagesChanged)
    }

    @Test
    fun previewingABlockCountsOnlyPagesTheActorSees() {
        val restricted = tree.withEntry(page(3), Subject.WorkspaceMembers, AccessLevel.None)
        // A shared workspace: a personal one gives Ben no role to lose (M9.2).
        val target = MembershipInputs(benId, WorkspaceOwner.Organization(orgA), WorkspaceRole.Editor, OrgRole.Member)
        val viewer = PrincipalFacts(setOf(Subject.User(UserId("cleo")), Subject.WorkspaceMembers), WorkspaceRole.Viewer)
        val preview = previewBlock(target, BlockedBy.Workspace, viewer, restricted)
        assertEquals(2, preview.affected.single().pagesLost, "page 3 is hidden from the viewer and isn't counted")
        val owner = MembershipInputs(anaId, WorkspaceOwner.Organization(orgA), null, OrgRole.Owner).facts()
        assertEquals(CommandVerdict.Allowed, previewBlock(target, BlockedBy.Workspace, owner, restricted).verdict)
        assertEquals(CommandVerdict.Refused(CommandRefusalReason.NeedsWorkspaceAdmin), preview.verdict)
    }

    @Test
    fun theShareDialogListsGroupsApartWithTheirSizeAndMembersOnlyWhenGiven() {
        val shared = tree.withEntry(page(1), Subject.Group(engineering), AccessLevel.Edit).withEntry(page(2), Subject.Group(reviewers), AccessLevel.View)
            .withEntry(page(1), AccessFixtures.ben, AccessLevel.View)
        val owner = AccessPolicy(MembershipInputs(anaId, WorkspaceOwner.Person(anaId), null, null).facts(), shared)
        val dialog = shareDialog(page(2), owner) { groupId ->
            if (groupId == engineering) GroupRowInfo(3, listOf(benId)) else GroupRowInfo(2, null)
        }!!
        assertEquals(listOf(AccessFixtures.ben), dialog.people.map { it.entry.subject })
        assertEquals(listOf(Subject.Group(reviewers), Subject.Group(engineering)), dialog.groups.map { it.entry.subject }, "own entries first")
        assertNull(dialog.groups[0].members, "members are null when the caller may not see them, never empty")
        assertEquals(listOf(benId), dialog.groups[1].members)
        assertEquals(3, dialog.groups[1].memberCount)
    }

    @Test
    fun explanationsNameGroupsBlocksAndPersonalRestrictions() {
        val shared = tree.withEntry(page(1), Subject.Group(engineering), AccessLevel.Edit)
        val member = PrincipalFacts(setOf(Subject.User(benId), Subject.Group(engineering)), null)
        val explained = explainAccess(member, page(2), shared)
        assertEquals(AccessLevel.Edit, explained.level)
        assertEquals(engineering, (explained.decisive as AccessReason.ViaGroup).groupId)
        val restricted = shared.withEntry(page(2), Subject.User(benId), AccessLevel.None)
        assertTrue(explainAccess(member, page(2), restricted).decisive == null)
        assertTrue(explainAccess(member, page(2), restricted).reasons.single() is AccessReason.PersonRestricted)
        assertEquals(listOf(AccessReason.Blocked(BlockedBy.Workspace)), explainAccess(member.copy(blocked = BlockedBy.Workspace), page(2), shared).reasons)
    }
}
