package io.hiki.app.sidebar

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The sidebar's multiselect: selection model, bulk move/delete rules (decisions 3 and 4) and drop targets. */
class SidebarMultiselectTest {
    private fun node(id: String, vararg children: SidebarNode) = SidebarNode(PageId(id), id, null, children.toList())

    // inbox · projects(budget(q3, vendors), roadmap, hiring(roles)) · meetings(m1, m2) · reading
    private val tree = listOf(
        node("inbox"),
        node("projects", node("budget", node("q3"), node("vendors")), node("roadmap"), node("hiring", node("roles"))),
        node("meetings", node("m1"), node("m2")),
        node("reading"),
    )

    private fun ids(vararg values: String) = values.map(::PageId)
    private fun idSet(vararg values: String) = values.mapTo(LinkedHashSet(), ::PageId)
    private fun pagesKey(id: String) = SidebarRowKey(SidebarSection.Pages, PageId(id))

    private fun childrenOf(nodes: List<SidebarNode>, id: String?): List<String> =
        (if (id == null) nodes else PageTreeEdits.find(nodes, PageId(id))!!.children).map { it.id.value }

    private val rows = flattenSidebar(tree, expandedPageIds = idSet("projects", "budget"), pinnedPageIds = ids("reading"))

    private class Access(private val readOnly: Set<PageId>, override val canCreateTopLevel: Boolean = true) : PageChangeAccess {
        override fun canEdit(pageId: PageId): Boolean = pageId !in readOnly
    }

    // region Selection model

    @Test
    fun toggleAddsRemovesAndTheLastUnpickEndsSelection() {
        val first = SidebarSelection().toggle(pagesKey("inbox"))
        assertEquals(idSet("inbox"), first.pageIds)
        val second = first.toggle(pagesKey("meetings"))
        assertEquals(idSet("inbox", "meetings"), second.pageIds)
        assertEquals(pagesKey("meetings"), second.anchor)
        val ended = second.toggle(pagesKey("inbox")).toggle(pagesKey("meetings"))
        assertTrue(!ended.isActive)
        assertNull(ended.anchor)
    }

    @Test
    fun shiftClickPicksVisibleRowsFromTheAnchorOnly() {
        val range = SidebarSelection().toggle(pagesKey("projects")).selectRange(rows, pagesKey("hiring"), additive = false)
        // Visible rows only: Budget's q3 and vendors are shown (expanded), Hiring plan's "roles" is collapsed.
        assertEquals(idSet("projects", "budget", "q3", "vendors", "roadmap", "hiring"), range.pageIds)
        assertEquals(pagesKey("projects"), range.anchor)
    }

    @Test
    fun shiftClickWithoutAnchorStartsAtTheOpenPageAndCtrlShiftAdds() {
        val fromOpenPage = SidebarSelection().selectRange(rows, pagesKey("meetings"), additive = false, fallbackAnchor = pagesKey("hiring"))
        assertEquals(idSet("hiring", "meetings"), fromOpenPage.pageIds)
        val added = SidebarSelection().toggle(pagesKey("inbox")).selectRange(rows, pagesKey("inbox"), additive = true)
            .toggle(pagesKey("reading")).selectRange(rows, pagesKey("meetings"), additive = true)
        assertEquals(idSet("inbox", "reading", "meetings"), added.pageIds)
    }

    @Test
    fun shiftArrowExtendsFromTheAnchorAndCtrlAPicksThePagesSection() {
        val (extended, focus) = SidebarSelection().extend(rows, pagesKey("roadmap"), down = true)!!
        assertEquals(pagesKey("hiring"), focus)
        assertEquals(idSet("roadmap", "hiring"), extended.pageIds)
        val (back, _) = extended.extend(rows, focus, down = false)!!
        assertEquals(idSet("roadmap"), back.pageIds)
        val all = SidebarSelection().selectAllPages(rows)
        assertEquals(rows.pages.map { it.pageId }.toSet(), all.pageIds)
    }

    @Test
    fun selectionForgetsPagesThatLeftTheTree() {
        val selection = SidebarSelection(idSet("inbox", "q3"))
        val kept = selection.keepOnly(PageTreeEdits.remove(tree, PageId("budget")))
        assertEquals(idSet("inbox"), kept.pageIds)
    }

    // endregion

    // region Bulk move (decision 3: roots move, picked descendants keep their place)

    @Test
    fun moveUsesTheSelectionsRoots() {
        val plan = BulkPageRules.planMove(tree, idSet("roadmap", "projects", "q3", "reading"), PageChangeAccess.Unrestricted)
        assertEquals(ids("projects", "reading"), plan.roots)
        assertTrue(plan.skipped.isEmpty())
        assertEquals(4, plan.pickedCount)
    }

    @Test
    fun movingRootsKeepsPickedDescendantsUnderTheirParent() = runTest {
        val store = InMemoryPageTreeStore(tree)
        val plan = BulkPageRules.planMove(store.tree.value, idSet("projects", "budget", "reading"), PageChangeAccess.Unrestricted)
        assertEquals(2, store.moveAll(plan.roots, PageId("meetings"), beforePageId = null))
        assertEquals(listOf("m1", "m2", "projects", "reading"), childrenOf(store.tree.value, "meetings"))
        assertEquals(listOf("budget", "roadmap", "hiring"), childrenOf(store.tree.value, "projects"))
        // One undo group for the whole batch.
        store.undo()
        assertEquals(tree, store.tree.value)
    }

    @Test
    fun moveAllKeepsOrderBeforeAnAnchorAndSkipsCycles() = runTest {
        val store = InMemoryPageTreeStore(tree)
        assertEquals(2, store.moveAll(ids("reading", "inbox"), null, beforePageId = PageId("projects")))
        assertEquals(listOf("reading", "inbox", "projects", "meetings"), childrenOf(store.tree.value, null))
        assertEquals(0, store.moveAll(ids("projects"), PageId("q3"), beforePageId = null))
    }

    @Test
    fun readOnlyPicksAreSkippedFromMove() {
        val access = Access(readOnly = idSet("budget", "inbox"))
        val plan = BulkPageRules.planMove(tree, idSet("inbox", "budget", "q3", "reading"), access)
        // Budget can't move, so its picked subpage q3 moves on its own.
        assertEquals(ids("q3", "reading"), plan.roots)
        assertEquals(ids("inbox", "budget"), plan.skipped.map { it.pageId })
        assertEquals("2 of 4 are skipped: you don't have edit access to them.", BulkPageRules.skipNotice(plan.skipped, plan.pickedCount))
    }

    // endregion

    // region Bulk delete (decisions 2, 3, 4)

    @Test
    fun deleteAsksOnlyAboutPagesWithSubpages() {
        val plan = BulkPageRules.planDelete(tree, idSet("inbox", "projects", "meetings", "reading"), PageChangeAccess.Unrestricted)
        assertEquals(ids("inbox", "projects", "meetings", "reading"), plan.deletable)
        assertEquals(ids("projects", "meetings"), plan.questions.map { it.pageId })
        assertEquals(6, plan.questions.first().subpageCount)
    }

    @Test
    fun withSubpagesCarriesPickedDescendantsAlong() {
        val deletable = ids("projects", "budget", "roadmap")
        val steps = BulkPageRules.deleteSteps(tree, deletable, emptyMap())
        assertEquals(listOf(PageId("projects") to DeleteMode.WithSubpages), steps)
        assertEquals(PageId("projects"), BulkPageRules.carriedBy(tree, deletable, emptyMap(), PageId("budget")))
    }

    @Test
    fun flattenedParentThenTrashesItsPickedSubpagesWithTheirOwnChoice() = runTest {
        val deletable = ids("projects", "budget", "roadmap")
        val choices = mapOf(PageId("projects") to DeleteMode.Flatten, PageId("budget") to DeleteMode.Flatten)
        assertNull(BulkPageRules.carriedBy(tree, deletable, choices, PageId("budget")))
        val steps = BulkPageRules.deleteSteps(tree, deletable, choices)
        assertEquals(
            listOf(PageId("projects") to DeleteMode.Flatten, PageId("budget") to DeleteMode.Flatten, PageId("roadmap") to DeleteMode.WithSubpages),
            steps,
        )
        val store = InMemoryPageTreeStore(tree)
        assertEquals(3, store.moveAllToTrash(steps))
        // Projects' subpages moved up to its place; the picked ones went to the trash, Budget's subpages moved up again.
        assertEquals(listOf("inbox", "q3", "vendors", "hiring", "meetings", "reading"), childrenOf(store.tree.value, null))
        assertEquals(listOf("roles"), childrenOf(store.tree.value, "hiring"))
        store.undo()
        assertEquals(tree, store.tree.value)
    }

    @Test
    fun aPageNeedsEditAccessToAllOfItsSubpagesToBeTrashed() {
        val access = Access(readOnly = idSet("vendors"))
        val plan = BulkPageRules.planDelete(tree, idSet("projects", "inbox", "meetings", "vendors"), access)
        assertEquals(ids("inbox", "meetings"), plan.deletable)
        assertEquals(
            listOf(SkippedPage(PageId("projects"), SkipReason.SubpageReadOnly), SkippedPage(PageId("vendors"), SkipReason.PageReadOnly)),
            plan.skipped,
        )
        assertEquals(
            "2 of 4 are skipped: you don't have edit access to them or to all of their subpages.",
            BulkPageRules.skipNotice(plan.skipped, plan.pickedCount),
        )
    }

    @Test
    fun flattenNeedsAccessToTheParent() {
        val plan = BulkPageRules.planDelete(tree, idSet("budget", "meetings"), Access(readOnly = idSet("projects"), canCreateTopLevel = false))
        assertEquals(listOf(false, false), plan.questions.map { it.flattenAllowed })
        val allowed = BulkPageRules.planDelete(tree, idSet("budget"), PageChangeAccess.Unrestricted)
        assertTrue(allowed.questions.single().flattenAllowed)
    }

    // endregion

    // region Drop targets (decision 5)

    @Test
    fun rowZones() {
        assertEquals(RowZone.Above, SidebarDropRules.zoneAt(0.1f))
        assertEquals(RowZone.Into, SidebarDropRules.zoneAt(0.5f))
        assertEquals(RowZone.Below, SidebarDropRules.zoneAt(0.9f))
    }

    @Test
    fun betweenRowsOffersOnlyRealLevels() {
        val pages = rows.pages
        // Below Hiring plan (level 1, collapsed) and above Meeting notes (level 0): levels 0 and 1.
        val gap = pages.indexOfFirst { it.pageId == PageId("meetings") }
        assertEquals(0..1, SidebarDropRules.levelsBetween(pages[gap - 1], pages[gap]))
        val inProjects = SidebarDropRules.between(tree, pages, gap, requestedDepth = 1)!!
        assertEquals(PageId("projects"), inProjects.parentId)
        assertNull(inProjects.beforePageId)
        val topLevel = SidebarDropRules.between(tree, pages, gap, requestedDepth = 5)!!
        assertEquals(1, topLevel.depth)
        val left = SidebarDropRules.between(tree, pages, gap, requestedDepth = 0)!!
        assertEquals(null, left.parentId)
        assertEquals(PageId("meetings"), left.beforePageId)
    }

    @Test
    fun belowAnExpandedRowTheDropBecomesItsFirstSubpage() {
        val pages = rows.pages
        val gap = pages.indexOfFirst { it.pageId == PageId("budget") }
        val target = SidebarDropRules.between(tree, pages, gap, requestedDepth = 0)!!
        assertEquals(PageId("projects"), target.parentId)
        assertEquals(PageId("budget"), target.beforePageId)
        val first = SidebarDropRules.between(tree, pages, 0, requestedDepth = 3)!!
        assertEquals(null, first.parentId)
        assertEquals(PageId("inbox"), first.beforePageId)
    }

    @Test
    fun forbiddenDrops() {
        val roots = ids("projects")
        val unrestricted = PageChangeAccess.Unrestricted
        assertIs<DropVerdict.Refused>(SidebarDropRules.verdict(tree, roots, DropTarget.Into(PageId("projects")), unrestricted))
        assertIs<DropVerdict.Refused>(SidebarDropRules.verdict(tree, roots, DropTarget.Into(PageId("q3")), unrestricted))
        val insideOwnSubtree = DropTarget.Between(PageId("budget"), null, 2, pagesKey("vendors"), lineBelow = true)
        assertEquals(
            DropVerdict.Refused("Can’t move “projects” into its own subpage"),
            SidebarDropRules.verdict(tree, roots, insideOwnSubtree, unrestricted),
        )
        assertEquals(DropVerdict.Allowed, SidebarDropRules.verdict(tree, roots, DropTarget.Into(PageId("meetings")), unrestricted))
        val viewOnlyTarget = Access(readOnly = idSet("vendors"))
        assertEquals(
            DropVerdict.Refused("Can’t add subpages to “vendors”: view only"),
            SidebarDropRules.verdict(tree, ids("inbox"), DropTarget.Into(PageId("vendors")), viewOnlyTarget),
        )
        assertIs<DropVerdict.Refused>(SidebarDropRules.verdict(tree, ids("budget"), DropTarget.Into(PageId("inbox")), Access(idSet("budget"))))
        assertEquals(DropVerdict.Allowed, SidebarDropRules.verdict(tree, roots, DropTarget.Pin, unrestricted))
        assertIs<DropVerdict.Refused>(
            SidebarDropRules.verdict(tree, ids("q3"), DropTarget.Between(null, null, 0, pagesKey("reading"), true), Access(emptySet(), canCreateTopLevel = false)),
        )
    }

    @Test
    fun resolveBeforeSkipsMovedSiblings() {
        assertEquals(PageId("meetings"), SidebarDropRules.resolveBefore(tree, null, PageId("projects"), idSet("projects")))
        assertNull(SidebarDropRules.resolveBefore(tree, null, PageId("reading"), idSet("reading")))
    }

    @Test
    fun keyboardSteps() {
        assertEquals(MoveDestination(null, PageId("inbox")), SidebarDropRules.keyboardStep(tree, ids("projects"), KeyboardMoveStep.Up))
        assertEquals(MoveDestination(null, PageId("reading")), SidebarDropRules.keyboardStep(tree, ids("projects"), KeyboardMoveStep.Down))
        assertEquals(MoveDestination(PageId("budget"), null), SidebarDropRules.keyboardStep(tree, ids("roadmap"), KeyboardMoveStep.Indent))
        assertEquals(MoveDestination(null, PageId("meetings")), SidebarDropRules.keyboardStep(tree, ids("roadmap"), KeyboardMoveStep.Outdent))
        assertNull(SidebarDropRules.keyboardStep(tree, ids("inbox"), KeyboardMoveStep.Up))
        assertNull(SidebarDropRules.keyboardStep(tree, ids("inbox", "q3"), KeyboardMoveStep.Down))
    }

    // endregion
}
