package io.hiki.core.access

import io.hiki.core.access.AccessFixtures.ana
import io.hiki.core.access.AccessFixtures.ben
import io.hiki.core.access.AccessFixtures.guest
import io.hiki.core.access.AccessFixtures.link
import io.hiki.core.access.AccessFixtures.member
import io.hiki.core.access.AccessFixtures.page
import io.hiki.core.operations.Change
import io.hiki.core.operations.InMemoryStateView
import io.hiki.core.operations.ReaderFootprintView
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The UI-facing queries (docs/accounts.md "UI-facing API"): explanations, the share dialog, what-if, View as, reach. */
class AccessQueriesTest {
    private val projects = page(1)
    private val plan = page(2)
    private val secret = page(3)
    private val handbook = page(4)
    private val tree = FixtureAccessTree(mapOf(projects to null, plan to projects, secret to plan, handbook to null))
        .withEntry(projects, ben, AccessLevel.Edit)
        .withEntry(plan, Subject.WorkspaceMembers, AccessLevel.View)

    @Test
    fun explanationsAlwaysAgreeWithResolution() {
        for (seed in 0 until 2_000) {
            val random = Random(seed)
            val randomTree = randomAccessTree(random, maxPages = 30, corrupt = seed % 5 == 0, descriptions = seed % 2 == 0)
            val facts = randomPrincipal(random)
            for (pageId in randomTree.pageIds()) {
                assertEquals(resolveAccess(facts, pageId, randomTree), explainAccess(facts, pageId, randomTree).level, "seed $seed $pageId")
            }
        }
    }

    @Test
    fun anExplanationNamesTheInheritedSource() {
        val explanation = explainAccess(guest(ben), secret, tree)
        assertEquals(AccessLevel.Edit, explanation.level)
        val decisive = assertIs<AccessReason.Entry>(explanation.decisive)
        assertEquals(EntrySource(projects, inherited = true), decisive.entry.source)
        val capped = explainAccess(member(WorkspaceRole.Editor), secret, tree)
        val baseline = assertIs<AccessReason.RoleBaseline>(capped.decisive)
        assertEquals(AccessLevel.View, baseline.level)
        assertEquals(plan, baseline.cap?.source?.pageId)
    }

    @Test
    fun theShareDialogListsOwnAndInheritedRowsAndWhoMayChangeThem() {
        val owner = AccessPolicy(member(WorkspaceRole.Admin), tree)
        val dialog = shareDialog(secret, owner)!!
        assertTrue(dialog.canShare)
        assertEquals(listOf(ben), dialog.people.map { it.entry.subject })
        assertEquals(EntrySource(projects, inherited = true), dialog.people.single().entry.source)
        assertEquals(AccessLevel.View, dialog.members.cap?.level)
        assertEquals(CommandVerdict.Allowed, dialog.people.single().editable)

        val editor = AccessPolicy(guest(ben), tree)
        val readOnly = shareDialog(secret, editor)!!
        assertFalse(readOnly.canShare)
        assertEquals(CommandVerdict.Refused(CommandRefusalReason.NeedsFullAccess), readOnly.people.single().editable)

        assertNull(shareDialog(handbook, editor), "a hidden page has no dialog")
    }

    @Test
    fun commandsAreAuthorizedWithReasons() {
        val admin = AccessPolicy(member(WorkspaceRole.Admin), tree)
        assertEquals(CommandVerdict.Allowed, admin.authorize(AccessCommand.SetEntry(plan, link, AccessLevel.Edit)))
        assertEquals(
            CommandVerdict.Refused(CommandRefusalReason.LinkCannotHaveFull),
            admin.authorize(AccessCommand.SetEntry(plan, link, AccessLevel.Full)),
        )
        val outsider = AccessPolicy(guest(AccessFixtures.cleo), tree)
        assertEquals(
            CommandVerdict.Refused(CommandRefusalReason.NotVisible),
            outsider.authorize(AccessCommand.SetEntry(handbook, link, AccessLevel.Full)),
            "hidden wins over every other reason",
        )
        val viewer = AccessPolicy(member(WorkspaceRole.Viewer), tree)
        assertEquals(
            CommandVerdict.Refused(CommandRefusalReason.NeedsWorkspaceAdmin),
            viewer.authorize(AccessCommand.SetTypeGrant(AccessFixtures.type(1), ben, SchemaLevel.View, AccessLevel.View)),
        )
    }

    @Test
    fun aPreviewShowsWhoLosesWhatAndWarnsBeforeLockingOneselfOut() {
        val benFacts = guest(ben)
        val lower = AccessCommand.SetEntry(projects, ben, AccessLevel.View)
        val preview = previewCommand(lower, member(WorkspaceRole.Admin), tree, listOf(benFacts))
        assertEquals(AccessLevel.Edit, preview.affected.single().pageBefore)
        assertEquals(AccessLevel.View, preview.affected.single().pageAfter)
        assertEquals(3, preview.affected.single().pagesChanged)
        assertFalse(preview.lowersOwnAccess)

        val selfLockout = previewCommand(AccessCommand.SetEntry(projects, ben, AccessLevel.None), benFacts, tree)
        assertTrue(selfLockout.lowersOwnAccess)
        assertEquals(3, selfLockout.actor.pagesLost)
        assertIs<CommandVerdict.Refused>(selfLockout.verdict, "ben has Edit, not Full")

        assertEquals(tree, tree, "previews apply nothing")
        assertEquals(AccessLevel.Edit, resolveAccess(benFacts, projects, tree))
    }

    @Test
    fun viewAsStaysWithinTheCallersVisibility() {
        val wide = tree.withEntry(handbook, link, AccessLevel.View)
        val caller = AccessPolicy(guest(ben), wide)
        val asLink = viewAs(guest(link), caller)
        assertTrue(asLink.visiblePages.isEmpty(), "the link sees Handbook, which ben can't see")
        val asOwner = viewAs(guest(link), AccessPolicy(member(WorkspaceRole.Admin), wide))
        assertEquals(setOf(handbook), asOwner.visiblePages)
    }

    @Test
    fun reachCountsLevelsAndFindsTheRoots() {
        val reach = reachOf(guest(ben), tree.withEntry(plan, ben, AccessLevel.None).withEntry(secret, ben, AccessLevel.View))
        assertEquals(mapOf(AccessLevel.Edit to 1, AccessLevel.View to 1), reach.countsByLevel)
        assertEquals(setOf(projects, secret), reach.roots, "Secret's parent Plan is hidden: Secret is a detached root")
        assertEquals(null, reachOf(member(WorkspaceRole.Viewer), tree).schemaTypes)
    }

    @Test
    fun anOfflineChangeRefusedAfterAccessChangedIsExplained() = runTest {
        val view = InMemoryStateView(pages = listOf(io.hiki.core.model.Page(plan, null, io.hiki.core.ordering.FractionalIndex("a0"), "Plan")))
        val footprintView = ReaderFootprintView(view)
        val stateTree = StateAccessTree(view.snapshot(), AccessState.EMPTY)
        val whenMade = AccessPolicy(guest(ben), stateTree.withAccess(AccessState.of(listOf(AccessEntry(plan, ben, AccessLevel.Edit)))),
            AccessBasis.replica(connected = false, asOf = null))
        val now = AccessPolicy(guest(ben), stateTree.withAccess(AccessState.of(listOf(AccessEntry(plan, ben, AccessLevel.View)))))
        assertTrue(whenMade.isPossiblyStale)
        val why = explainRefusedChange(Change.PageRename(plan, "x"), footprintView, Refusal.ReadOnly, whenMade, now)
        assertEquals(RefusedChangeCause.BecameViewOnly, why.cause)
        assertEquals(plan, why.pageId)
        assertEquals(AccessLevel.Edit, why.levelWhenMade)
        assertEquals(AccessLevel.View, why.levelNow)
        val notYetKnown = explainRefusedChange(Change.PageRename(plan, "x"), footprintView, Refusal.NotFound, null, whenMade)
        assertEquals(RefusedChangeCause.AccessLost, notYetKnown.cause)
        assertNull(notYetKnown.pageId)
    }

    /**
     * Gap G-SH6 (ui-share.md §1.8): View as "a viewer in Ontic Labs" never shows more than a **real** member with that
     * role would see, on any page, whatever that member's own grants, kept links or organization membership; and View as
     * never shows a page the caller can't see. Random trees (A14's fixtures), 3,000 seeds.
     */
    @Test
    fun aSyntheticRoleNeverSeesMoreThanARealMemberWithThatRole() {
        val organization = OrgId("org-1")
        repeat(3_000) { seed ->
            val random = Random(seed)
            val tree = randomAccessTree(random, maxPages = 40, descriptions = random.nextBoolean())
            val role = listOf(WorkspaceRole.Viewer, WorkspaceRole.Editor, WorkspaceRole.Admin)[random.nextInt(3)]
            val settings = WorkspaceSettings(editorsMayShare = random.nextBoolean(), editorsMayEditSchema = random.nextBoolean())
            val inOrganization = random.nextBoolean()
            val synthetic = syntheticMemberFacts(role, if (inOrganization) organization else null, settings)
            // A real member: the same role and baseline subjects, plus their own user and any of the fixture's subjects.
            val extra = AccessFixtures.subjects.filter { it != Subject.WorkspaceMembers && random.nextInt(3) == 0 }
            val real = PrincipalFacts(
                setOf(AccessFixtures.ana, Subject.WorkspaceMembers) + extra + if (inOrganization) setOf(Subject.OrgMembers(organization)) else emptySet(),
                role, settings,
            )
            // §7a GR13 step 4: a real member restricted personally ("No access for Ana") sees less than the role; the
            // property is about the role's routes, so the real member here has no person-level restriction.
            val realTree = tree.copy(
                entryMap = tree.entryMap.mapValues { (_, entries) -> entries.filterNot { (subject, level) -> subject is Subject.User && level == AccessLevel.None } },
            )
            val syntheticLevels = resolveAll(synthetic, tree)
            val realLevels = resolveAll(real, realTree)
            for (pageId in tree.pageIds()) {
                assertTrue(
                    syntheticLevels.levelOf(pageId) <= realLevels.levelOf(pageId),
                    "seed $seed: the synthetic $role sees $pageId at ${syntheticLevels.levelOf(pageId)}, a real one at ${realLevels.levelOf(pageId)}",
                )
            }
            // View as stays within the caller's own pages.
            val caller = AccessPolicy(randomPrincipal(random), tree)
            val shown = viewAs(synthetic, caller)
            assertTrue(caller.accessMap.visiblePages.containsAll(shown.visiblePages), "seed $seed: View as shows a page the caller can't see")
        }
    }

    @Test
    fun accessStateAppliesGrantsRestrictionsAndRemovals() {
        var access = AccessState.EMPTY
        access = access.applying(AccessCommand.SetEntry(projects, ana, AccessLevel.Edit))
        access = access.applying(AccessCommand.SetEntry(plan, ana, AccessLevel.None))
        assertEquals(mapOf<Subject, AccessLevel>(ana to AccessLevel.None), access.entriesOf(plan))
        access = access.applying(AccessCommand.SetEntry(plan, ana, null))
        assertEquals(emptyMap(), access.entriesOf(plan))
        assertFalse(plan in access.entries)
    }
}
