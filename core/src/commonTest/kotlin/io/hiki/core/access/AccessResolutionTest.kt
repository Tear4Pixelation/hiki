package io.hiki.core.access

import io.hiki.core.access.AccessFixtures.ana
import io.hiki.core.access.AccessFixtures.ben
import io.hiki.core.access.AccessFixtures.group
import io.hiki.core.access.AccessFixtures.guest
import io.hiki.core.access.AccessFixtures.link
import io.hiki.core.access.AccessFixtures.member
import io.hiki.core.access.AccessFixtures.org
import io.hiki.core.access.AccessFixtures.page
import io.hiki.core.access.AccessFixtures.type
import io.hiki.core.model.PageId
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * docs/accounts.md A14: table tests for each rule, an oracle (a naive reference implementation) on random trees, and the
 * properties of resolution. The most heavily tested code of M8. A failure names the seed.
 */
class AccessResolutionTest {
    // Projects (1) ─ Plan (2) ─ Secret (3); Handbook (4) at the top level.
    private val projects = page(1)
    private val plan = page(2)
    private val secret = page(3)
    private val handbook = page(4)
    private val baseTree = FixtureAccessTree(mapOf(projects to null, plan to projects, secret to plan, handbook to null))

    private fun level(facts: PrincipalFacts, pageId: PageId, tree: AccessTree = baseTree) = resolveAccess(facts, pageId, tree)

    // ---- Table tests, one per rule ----

    @Test
    fun inactivePrincipalsAndMissingPagesGetNothing() {
        assertEquals(AccessLevel.None, level(member(WorkspaceRole.Admin).copy(active = false), projects))
        assertEquals(AccessLevel.None, level(member(WorkspaceRole.Admin), page(99)))
    }

    @Test
    fun roleBaselinesFollowTheCapabilityTable() {
        assertEquals(AccessLevel.Full, level(member(WorkspaceRole.Admin), secret))
        assertEquals(AccessLevel.Full, level(member(WorkspaceRole.Editor), secret))
        assertEquals(AccessLevel.Edit, level(member(WorkspaceRole.Editor, settings = WorkspaceSettings(editorsMayShare = false)), secret))
        assertEquals(AccessLevel.Comment, level(member(WorkspaceRole.Commenter), secret))
        assertEquals(AccessLevel.View, level(member(WorkspaceRole.Viewer), secret))
        assertEquals(AccessLevel.None, level(guest(ben), secret))
    }

    @Test
    fun aGrantIsInheritedDownTheTree() {
        val tree = baseTree.withEntry(projects, ben, AccessLevel.Edit)
        assertEquals(AccessLevel.Edit, level(guest(ben), projects, tree))
        assertEquals(AccessLevel.Edit, level(guest(ben), secret, tree))
        assertEquals(AccessLevel.None, level(guest(ben), handbook, tree))
    }

    @Test
    fun theNearestEntryPerSubjectWinsUpOrDown() {
        val down = baseTree.withEntry(projects, ben, AccessLevel.Edit).withEntry(plan, ben, AccessLevel.None)
        assertEquals(AccessLevel.Edit, level(guest(ben), projects, down))
        assertEquals(AccessLevel.None, level(guest(ben), plan, down))
        assertEquals(AccessLevel.None, level(guest(ben), secret, down))
        val up = baseTree.withEntry(projects, ben, AccessLevel.View).withEntry(secret, ben, AccessLevel.Full)
        assertEquals(AccessLevel.View, level(guest(ben), plan, up))
        assertEquals(AccessLevel.Full, level(guest(ben), secret, up))
    }

    @Test
    fun thePrincipalGetsTheHighestLevelOverItsSubjects() {
        val tree = baseTree.withEntry(projects, org, AccessLevel.Edit).withEntry(plan, link, AccessLevel.None)
        assertEquals(AccessLevel.Edit, level(guest(link, org), plan, tree), "a restriction of one route removes nothing another grants")
        val groupRestricted = baseTree.withEntry(projects, org, AccessLevel.Edit).withEntry(plan, group, AccessLevel.None)
        assertEquals(AccessLevel.Edit, level(guest(ben, org, group), plan, groupRestricted), "a group's restriction is only for that route")
    }

    /** §7a GR13 step 4 (GR12 q6, decided "yes"): a person's own "No access" beats every route of theirs, never Admin. */
    @Test
    fun aPersonLevelNoAccessBeatsGroupsBaselineOrganizationTypeGrantsAndLinks() {
        val tree = baseTree.withEntry(projects, org, AccessLevel.Edit).withEntry(projects, group, AccessLevel.Full)
            .withEntry(projects, link, AccessLevel.Edit).withEntry(plan, ben, AccessLevel.None)
        assertEquals(AccessLevel.None, level(guest(ben, org, group, link), plan, tree))
        assertEquals(AccessLevel.None, level(guest(ben, org, group, link), secret, tree), "and in subpages")
        assertEquals(AccessLevel.Full, level(guest(ben, org, group, link), projects, tree), "not above it")
        val member = PrincipalFacts(setOf(ben, Subject.WorkspaceMembers, group), WorkspaceRole.Editor)
        assertEquals(AccessLevel.None, level(member, plan, tree), "the members baseline too")
        assertEquals(AccessLevel.Full, level(member.copy(workspaceRole = WorkspaceRole.Admin), plan, tree), "never an Admin")
        val regranted = tree.withEntry(secret, ben, AccessLevel.View)
        assertEquals(AccessLevel.Full, level(guest(ben, org, group, link), secret, regranted), "a nearer own grant lifts it: every route counts again")
    }

    /** §7a GR13 step 1: a blocked principal gets nothing, through any subject, Admin included. */
    @Test
    fun aBlockBeatsEveryRouteAdminIncluded() {
        val tree = baseTree.withEntry(projects, org, AccessLevel.Edit).withEntry(projects, group, AccessLevel.Full).withEntry(projects, ana, AccessLevel.Full)
        for (role in WorkspaceRole.entries + listOf(null)) {
            val facts = PrincipalFacts(setOf(ana, org, group, link, Subject.WorkspaceMembers), role, blocked = BlockedBy.Workspace)
            for (page in tree.pageIds()) assertEquals(AccessLevel.None, level(facts, page, tree), "$role $page")
            assertEquals(AccessMap(emptyMap()), resolveAll(facts, tree))
            assertEquals(false, AccessPolicy(facts, tree).canAdministerWorkspace)
            assertEquals(false, AccessPolicy(facts, tree).canCreateTopLevel)
        }
    }

    @Test
    fun workspaceMembersIsACapNotAGrant() {
        val capped = baseTree.withEntry(plan, Subject.WorkspaceMembers, AccessLevel.View)
        assertEquals(AccessLevel.View, level(member(WorkspaceRole.Editor), secret, capped))
        assertEquals(AccessLevel.Full, level(member(WorkspaceRole.Editor), projects, capped))
        val raised = baseTree.withEntry(plan, Subject.WorkspaceMembers, AccessLevel.Full)
        assertEquals(AccessLevel.View, level(member(WorkspaceRole.Viewer), plan, raised), "a cap above the baseline grants nothing")
        assertEquals(AccessLevel.None, level(guest(ben), plan, raised), "guests have no baseline to cap")
        val explicit = capped.withEntry(plan, ana, AccessLevel.Edit)
        assertEquals(AccessLevel.Edit, level(member(WorkspaceRole.Viewer), secret, explicit), "a user grant lifts a capped viewer")
    }

    @Test
    fun workspaceAdminsAreNeverCapped() {
        val tree = baseTree.withEntry(projects, Subject.WorkspaceMembers, AccessLevel.None).withEntry(projects, ana, AccessLevel.None)
        assertEquals(AccessLevel.Full, level(member(WorkspaceRole.Admin), secret, tree))
    }

    @Test
    fun linksAreCappedAtEdit() {
        val tree = baseTree.withEntry(projects, link, AccessLevel.Full)
        assertEquals(AccessLevel.Edit, level(guest(link), plan, tree))
        val excluded = baseTree.withEntry(projects, link, AccessLevel.View).withEntry(plan, link, AccessLevel.None)
        assertEquals(AccessLevel.View, level(guest(link), projects, excluded))
        assertEquals(AccessLevel.None, level(guest(link), secret, excluded))
    }

    @Test
    fun typeGrantsReachPagesOfTheTypeButNotTheirSubpages() {
        val book = type(1)
        val tree = baseTree.copy(
            liveTypes = mapOf(plan to setOf(book)),
            grants = mapOf(book to mapOf(ben to TypeGrant(book, ben, SchemaLevel.None, AccessLevel.Edit))),
        )
        assertEquals(AccessLevel.Edit, level(guest(ben), plan, tree))
        assertEquals(AccessLevel.None, level(guest(ben), secret, tree))
        assertEquals(AccessLevel.None, level(guest(ben), projects, tree))
    }

    @Test
    fun aDescriptionPageFollowsItsTypesSchemaLevel() {
        val book = type(1)
        val description = page(50)
        val tree = baseTree.copy(
            parents = baseTree.parents + (description to null),
            descriptions = mapOf(description to book),
            liveTypes = mapOf(plan to setOf(book)),
        ).withEntry(plan, ben, AccessLevel.View)
        assertEquals(AccessLevel.Edit, level(member(WorkspaceRole.Admin), description, tree))
        assertEquals(AccessLevel.View, level(member(WorkspaceRole.Viewer), description, tree))
        assertEquals(AccessLevel.View, level(guest(ben), description, tree), "Book is in the guest's schema closure")
        assertEquals(AccessLevel.None, level(guest(AccessFixtures.cleo), description, tree))
        val editor = tree.copy(grants = mapOf(book to mapOf(ben to TypeGrant(book, ben, SchemaLevel.Edit, AccessLevel.None))))
        assertEquals(AccessLevel.Edit, level(guest(ben), description, editor))
    }

    @Test
    fun aCycleOrAnOverlongChainGivesNoneAndNeverThrows() {
        val cyclic = FixtureAccessTree(mapOf(page(1) to page(2), page(2) to page(1))).withEntry(page(1), ben, AccessLevel.Edit)
        assertEquals(AccessLevel.None, level(guest(ben), page(1), cyclic))
        assertEquals(AccessLevel.Full, level(member(WorkspaceRole.Admin), page(1), cyclic))
        assertEquals(AccessLevel.None, resolveAll(guest(ben), cyclic).levelOf(page(2)))
        val chain = (1..258).associate { page(it) to if (it == 1) null else page(it - 1) }
        val deep = FixtureAccessTree(chain).withEntry(page(1), ben, AccessLevel.View)
        assertEquals(AccessLevel.View, level(guest(ben), page(257), deep), "256 ancestors are fine")
        assertEquals(AccessLevel.None, level(guest(ben), page(258), deep), "257 ancestors are corrupt input")
        assertEquals(AccessLevel.None, resolveAll(guest(ben), deep).levelOf(page(258)))
        assertEquals(AccessLevel.View, resolveAll(guest(ben), deep).levelOf(page(257)))
    }

    @Test
    fun capabilitiesFollowTheRoleTable() {
        val settings = WorkspaceSettings(editorsMayEditSchema = false)
        for (role in WorkspaceRole.entries) {
            val policy = AccessPolicy(member(role, settings = settings), baseTree)
            val writer = role == WorkspaceRole.Admin || role == WorkspaceRole.Editor
            assertEquals(writer, policy.canCreateTopLevel, "$role top level")
            assertEquals(writer, policy.canEditSavedViews, "$role saved views")
            assertEquals(role == WorkspaceRole.Admin, policy.canEditSchema(type(1)), "$role schema without editorsMayEditSchema")
            assertEquals(role == WorkspaceRole.Admin, policy.canAdministerWorkspace, "$role administers")
            assertTrue(policy.canViewSchema(type(1)), "members see the whole schema")
        }
        val guestPolicy = AccessPolicy(guest(ben), baseTree)
        assertTrue(!guestPolicy.canCreateTopLevel && !guestPolicy.canEditSavedViews && !guestPolicy.canViewSchema(type(1)))
    }

    // ---- The oracle ----

    @Test
    fun resolutionAgreesWithTheNaiveOracleOnRandomTrees() {
        for (seed in 0 until 10_000) {
            val random = Random(seed)
            val tree = randomAccessTree(random, maxPages = if (seed % 50 == 0) 300 else 30, corrupt = seed % 7 == 0, descriptions = seed % 3 == 0)
            repeat(2) {
                val facts = randomPrincipal(random)
                val all = resolveAll(facts, tree)
                for (pageId in tree.pageIds()) {
                    val expected = NaiveAccess.level(facts, pageId, tree)
                    assertEquals(expected, resolveAccess(facts, pageId, tree), "seed $seed resolveAccess $pageId $facts")
                    assertEquals(expected, all.levelOf(pageId), "seed $seed resolveAll $pageId $facts")
                }
            }
        }
    }

    @Test
    fun schemaResolutionAgreesWithTheNaiveOracle() {
        for (seed in 0 until 2_000) {
            val random = Random(seed)
            val tree = randomAccessTree(random, maxPages = 30, descriptions = true)
            val facts = randomPrincipal(random)
            val policy = AccessPolicy(facts, tree)
            for (number in 1..4) {
                val typeId = type(number)
                assertEquals(NaiveAccess.schema(facts, typeId, tree), policy.schemaLevel(typeId), "seed $seed $typeId $facts")
            }
            assertEquals(
                if (facts.isMember || !facts.active) emptySet() else NaiveAccess.closure(facts, tree),
                if (facts.isMember) emptySet() else schemaClosure(facts, tree, resolveAll(facts, tree)),
                "seed $seed closure",
            )
        }
    }

    // ---- Properties ----

    @Test
    fun addingAHigherEntryNeverLowersAnyone() {
        forRandomTrees { seed, random, tree ->
            val pageId = tree.parents.keys.random(random)
            val subject = AccessFixtures.subjects.random(random)
            val level = AccessLevel.entries.random(random)
            val current = effectiveEntries(pageId, tree).firstOrNull { it.subject == subject }?.level
                ?: if (subject == Subject.WorkspaceMembers) AccessLevel.Full else AccessLevel.None
            if (current >= level) return@forRandomTrees
            val changed = tree.withEntry(pageId, subject, level)
            repeat(3) {
                val facts = randomPrincipal(random)
                val before = resolveAll(facts, tree)
                val after = resolveAll(facts, changed)
                for (page in tree.pageIds()) {
                    assertTrue(after.levelOf(page) >= before.levelOf(page), "seed $seed: $subject → $level on $pageId lowered $page")
                }
            }
        }
    }

    @Test
    fun anEntryChangesNothingOutsideItsSubtree() {
        forRandomTrees { seed, random, tree ->
            val pageId = tree.parents.keys.random(random)
            val changed = tree.withEntry(pageId, AccessFixtures.subjects.random(random), AccessLevel.entries.random(random))
            val facts = randomPrincipal(random)
            val before = resolveAll(facts, tree)
            val after = resolveAll(facts, changed)
            for (page in tree.pageIds()) {
                val inSubtree = NaiveAccess.chain(page, tree)?.contains(pageId) ?: true
                if (!inSubtree) assertEquals(before.levelOf(page), after.levelOf(page), "seed $seed: entry on $pageId changed $page")
            }
        }
    }

    @Test
    fun aMovedPageWithoutOwnEntriesHasItsNewParentsAccess() {
        forRandomTrees { seed, random, tree ->
            val moved = page(5_000)
            val reference = page(5_001)
            val newParent = tree.parents.keys.random(random)
            val withPages = tree.withParent(moved, tree.parents.keys.random(random)).withParent(reference, newParent)
            val afterMove = withPages.withParent(moved, newParent)
            val facts = randomPrincipal(random)
            assertEquals(resolveAccess(facts, reference, afterMove), resolveAccess(facts, moved, afterMove), "seed $seed")
        }
    }

    @Test
    fun adminsAlwaysGetFull() {
        forRandomTrees(corrupt = true) { seed, random, tree ->
            val facts = randomPrincipal(random).copy(workspaceRole = WorkspaceRole.Admin, active = true, blocked = null)
            val all = resolveAll(facts, tree)
            for (page in tree.pageIds()) assertEquals(AccessLevel.Full, all.levelOf(page), "seed $seed $page")
        }
    }

    @Test
    fun anEntryForSubjectsThePrincipalLacksChangesNothingForIt() {
        forRandomTrees { seed, random, tree ->
            val facts = randomPrincipal(random)
            val foreign = AccessFixtures.subjects.filter { it !in facts.subjects && !(it == Subject.WorkspaceMembers && facts.isMember) }
            if (foreign.isEmpty()) return@forRandomTrees
            val changed = tree.withEntry(tree.parents.keys.random(random), foreign.random(random), AccessLevel.entries.random(random))
            assertEquals(resolveAll(facts, tree), resolveAll(facts, changed), "seed $seed")
        }
    }

    @Test
    fun resolutionIsTotalOnCorruptInput() {
        forRandomTrees(corrupt = true, seeds = 2_000) { _, random, tree ->
            val facts = randomPrincipal(random)
            resolveAll(facts, tree)
            for (page in tree.pageIds()) resolveAccess(facts, page, tree)
            explainAccess(facts, tree.parents.keys.random(random), tree)
        }
    }

    private fun forRandomTrees(
        corrupt: Boolean = false,
        seeds: Int = 1_000,
        check: (seed: Int, random: Random, tree: FixtureAccessTree) -> Unit,
    ) {
        for (seed in 0 until seeds) {
            val random = Random(seed)
            check(seed, random, randomAccessTree(random, maxPages = 40, corrupt = corrupt))
        }
    }
}
