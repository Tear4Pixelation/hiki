package io.hiki.app.sidebar

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest

/**
 * The revealed path (roadmap "Dont Force Expand on Subpage Open"): the open page is shown inside collapsed ancestors
 * with just its direct line, never by expanding them.
 */
class RevealedPathTest {
    /** roadmap(r1, r2, r3(deep(leaf), other), r4), notes */
    private val roadmapTree = listOf(
        node("roadmap", node("r1"), node("r2"), node("r3", node("deep", node("leaf")), node("other")), node("r4")),
        node("notes"),
    )

    private fun visibleIds(rows: SidebarRows) = rows.pages.map { it.pageId.value }

    private fun row(rows: SidebarRows, id: String) = rows.pages.single { it.pageId.value == id }

    @Test
    fun deepPageInCollapsedAncestorsShowsOnlyTheDirectLine() {
        val rows = flattenSidebar(roadmapTree, emptySet(), emptyList(), activePageId = PageId("deep"))
        assertEquals(listOf("roadmap", "r3", "deep", "notes"), visibleIds(rows))
        assertEquals(listOf(0, 1, 2, 0), rows.pages.map { it.depth })
        assertEquals(pagesKey("r3"), row(rows, "deep").parentKey)
        // The ancestors stay collapsed, say they reveal the path and how much they hide.
        val roadmap = row(rows, "roadmap")
        assertFalse(roadmap.isExpanded)
        assertTrue(roadmap.revealsActivePath)
        assertEquals(3, roadmap.hiddenChildCount)
        val r3 = row(rows, "r3")
        assertFalse(r3.isExpanded)
        assertTrue(r3.revealsActivePath)
        assertEquals(1, r3.hiddenChildCount)
        // The active page's own subpages follow its own (collapsed) state.
        val deep = row(rows, "deep")
        assertFalse(deep.isExpanded)
        assertFalse(deep.revealsActivePath)
        assertEquals(0, deep.hiddenChildCount)
    }

    @Test
    fun expandedAncestorShowsAllItsChildrenAndCollapsedOnesTheLine() {
        val rows = flattenSidebar(roadmapTree, pageIds("roadmap"), emptyList(), activePageId = PageId("deep"))
        assertEquals(listOf("roadmap", "r1", "r2", "r3", "deep", "r4", "notes"), visibleIds(rows))
        assertTrue(row(rows, "roadmap").isExpanded)
        assertFalse(row(rows, "roadmap").revealsActivePath)
        assertEquals(0, row(rows, "roadmap").hiddenChildCount)
        assertTrue(row(rows, "r3").revealsActivePath)
    }

    @Test
    fun explicitExpansionStillShowsAllChildren() {
        val rows = flattenSidebar(roadmapTree, pageIds("roadmap", "r3"), emptyList(), activePageId = PageId("deep"))
        assertEquals(listOf("roadmap", "r1", "r2", "r3", "deep", "other", "r4", "notes"), visibleIds(rows))
        assertTrue(rows.pages.none { it.revealsActivePath })
    }

    @Test
    fun switchingTheActivePageDropsThePreviousLine() {
        val onDeep = flattenSidebar(roadmapTree, emptySet(), emptyList(), activePageId = PageId("deep"))
        assertEquals(listOf("roadmap", "r3", "deep", "notes"), visibleIds(onDeep))
        val onR1 = flattenSidebar(roadmapTree, emptySet(), emptyList(), activePageId = PageId("r1"))
        assertEquals(listOf("roadmap", "r1", "notes"), visibleIds(onR1))
        val onTopLevel = flattenSidebar(roadmapTree, emptySet(), emptyList(), activePageId = PageId("notes"))
        assertEquals(listOf("roadmap", "notes"), visibleIds(onTopLevel))
        assertTrue(onTopLevel.pages.none { it.revealsActivePath })
    }

    @Test
    fun unknownActivePageRevealsNothing() {
        val rows = flattenSidebar(roadmapTree, emptySet(), emptyList(), activePageId = PageId("missing"))
        assertEquals(listOf("roadmap", "notes"), visibleIds(rows))
    }

    @Test
    fun keyboardWalksThePartlyShownChildren() {
        val rows = flattenSidebar(roadmapTree, emptySet(), emptyList(), activePageId = PageId("deep"))
        // ↓ from the collapsed ancestor reaches the revealed child; ← goes back to the parent row.
        assertEquals(TreeKeyResult.MoveFocus(pagesKey("r3")), TreeKeyboardNavigation.handle(TreeKey.Down, rows, pagesKey("roadmap")))
        assertEquals(TreeKeyResult.MoveFocus(pagesKey("r3")), TreeKeyboardNavigation.handle(TreeKey.Left, rows, pagesKey("deep")))
        // The ancestors are collapsed: → expands them, ← goes to their parent instead of collapsing.
        assertEquals(TreeKeyResult.Expand(PageId("r3")), TreeKeyboardNavigation.handle(TreeKey.Right, rows, pagesKey("r3")))
        assertEquals(TreeKeyResult.MoveFocus(pagesKey("roadmap")), TreeKeyboardNavigation.handle(TreeKey.Left, rows, pagesKey("r3")))
        // Deleting the ancestor removes its shown line too: focus goes to the next row outside it.
        assertEquals(
            TreeKeyResult.Delete(PageId("roadmap"), focusAfterwards = pagesKey("notes")),
            TreeKeyboardNavigation.handle(TreeKey.Delete, rows, pagesKey("roadmap")),
        )
    }

    @Test
    fun dropsBetweenRevealedRowsLandAtTheirTreePosition() {
        val rows = flattenSidebar(roadmapTree, emptySet(), emptyList(), activePageId = PageId("deep"))
        val gapAboveDeep = rows.pages.indexOfFirst { it.pageId.value == "deep" }
        // Between "r3" and its revealed child: as r3's first subpage.
        assertEquals(
            DropTarget.Between(PageId("r3"), PageId("deep"), 2, pagesKey("r3"), lineBelow = true),
            SidebarDropRules.between(roadmapTree, rows.pages, gapAboveDeep, requestedDepth = 2),
        )
        // Below "deep" at its level: right after it among its (partly hidden) siblings.
        assertEquals(
            DropTarget.Between(PageId("r3"), PageId("other"), 2, pagesKey("deep"), lineBelow = true),
            SidebarDropRules.between(roadmapTree, rows.pages, gapAboveDeep + 1, requestedDepth = 2),
        )
        // Below "deep" at r3's level: after r3, before the hidden r4.
        assertEquals(
            DropTarget.Between(PageId("roadmap"), PageId("r4"), 1, pagesKey("deep"), lineBelow = true),
            SidebarDropRules.between(roadmapTree, rows.pages, gapAboveDeep + 1, requestedDepth = 1),
        )
    }

    @Test
    fun addingASubpageLeavesACollapsedParentCollapsedAndRevealsTheNewPage() = runTest {
        val settings = InMemorySidebarLocalSettings()
        val store = InMemoryPageTreeStore(roadmapTree)
        val controller = SidebarController(store, settings, initialPageId = PageId("notes"), scope = this)
        controller.addSubpage(PageId("roadmap"))
        advanceUntilIdle()
        val created = assertNotNull(controller.currentPageId.value)
        assertEquals(emptySet(), settings.expandedPageIds.value)
        val rows = flattenSidebar(store.tree.value, settings.expandedPageIds.value, emptyList(), controller.currentPageId.value)
        assertEquals(listOf("roadmap", created.value, "notes"), visibleIds(rows))
        assertEquals(4, row(rows, "roadmap").hiddenChildCount)
    }

    @Test
    fun collapsingAnAncestorOfTheOpenPageKeepsItsLine() = runTest {
        val settings = InMemorySidebarLocalSettings(initialExpandedPageIds = pageIds("roadmap", "r3"))
        val store = InMemoryPageTreeStore(roadmapTree)
        val controller = SidebarController(store, settings, initialPageId = PageId("leaf"), scope = this)
        controller.toggleExpanded(PageId("roadmap"))
        // Collapsing is stored as such; the revealed line is not stored as "expanded".
        assertEquals(pageIds("r3"), settings.expandedPageIds.value)
        val rows = flattenSidebar(store.tree.value, settings.expandedPageIds.value, emptyList(), controller.currentPageId.value)
        // roadmap shows only r3; r3 is still explicitly expanded, so all its children show (deep is collapsed: leaf is
        // revealed under it).
        assertEquals(listOf("roadmap", "r3", "deep", "leaf", "other", "notes"), visibleIds(rows))
        assertTrue(row(rows, "roadmap").revealsActivePath)
        assertTrue(row(rows, "r3").isExpanded)
        assertTrue(row(rows, "deep").revealsActivePath)
        // Expanding again shows every child.
        controller.toggleExpanded(PageId("roadmap"))
        val expanded = flattenSidebar(store.tree.value, settings.expandedPageIds.value, emptyList(), controller.currentPageId.value)
        assertEquals(listOf("roadmap", "r1", "r2", "r3", "deep", "leaf", "other", "r4", "notes"), visibleIds(expanded))
    }
}
