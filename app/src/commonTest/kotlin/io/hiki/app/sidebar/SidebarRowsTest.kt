package io.hiki.app.sidebar

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal fun node(id: String, vararg children: SidebarNode) = SidebarNode(PageId(id), title = id, iconKey = null, children.toList())

internal fun pageIds(vararg ids: String): Set<PageId> = ids.map(::PageId).toSet()

internal fun pagesKey(id: String) = SidebarRowKey(SidebarSection.Pages, PageId(id))

internal fun pinnedKey(id: String) = SidebarRowKey(SidebarSection.Pinned, PageId(id))

/** a(b(c), d), e */
internal val sampleTree = listOf(
    node("a", node("b", node("c")), node("d")),
    node("e"),
)

class SidebarRowsTest {

    @Test
    fun collapsedTreeShowsOnlyTopLevel() {
        val rows = flattenSidebar(sampleTree, expandedPageIds = emptySet(), pinnedPageIds = emptyList())
        assertEquals(listOf("a", "e"), rows.pages.map { it.pageId.value })
        assertTrue(rows.pages[0].hasChevron)
        assertFalse(rows.pages[0].isExpanded)
        assertFalse(rows.pages[1].hasChevron)
    }

    @Test
    fun expandedPagesShowTheirChildrenWithDepthAndParent() {
        val rows = flattenSidebar(sampleTree, pageIds("a", "b"), emptyList())
        assertEquals(listOf("a", "b", "c", "d", "e"), rows.pages.map { it.pageId.value })
        assertEquals(listOf(0, 1, 2, 1, 0), rows.pages.map { it.depth })
        assertEquals(listOf(null, pagesKey("a"), pagesKey("b"), pagesKey("a"), null), rows.pages.map { it.parentKey })
        assertTrue(rows.pages[1].isExpanded)
    }

    @Test
    fun expandedChildOfCollapsedParentStaysHidden() {
        val rows = flattenSidebar(sampleTree, pageIds("b"), emptyList())
        assertEquals(listOf("a", "e"), rows.pages.map { it.pageId.value })
    }

    @Test
    fun expansionOfLeafIsIgnored() {
        val rows = flattenSidebar(sampleTree, pageIds("e"), emptyList())
        val leaf = rows.pages.single { it.pageId.value == "e" }
        assertFalse(leaf.hasChevron)
        assertFalse(leaf.isExpanded)
    }

    @Test
    fun pinnedRowsComeFirstFlatWithoutChevronsAndSkipMissingAndDuplicateIds() {
        val pinned = listOf(PageId("c"), PageId("missing"), PageId("a"), PageId("c"))
        val rows = flattenSidebar(sampleTree, emptySet(), pinned)
        assertEquals(listOf(pinnedKey("c"), pinnedKey("a")), rows.pinned.map { it.key })
        assertTrue(rows.pinned.all { it.depth == 0 && !it.hasChevron && it.parentKey == null })
        assertEquals(rows.pinned + rows.pages, rows.all)
    }

    @Test
    fun indexOfFindsRowsInBothSections() {
        val rows = flattenSidebar(sampleTree, emptySet(), listOf(PageId("e")))
        assertEquals(0, rows.indexOf(pinnedKey("e")))
        assertEquals(2, rows.indexOf(pagesKey("e")))
        assertEquals(-1, rows.indexOf(pagesKey("c")))
    }

    @Test
    fun collapsedRailListsCurrentPageThenPinnedPages() {
        val pinned = listOf(PageId("d"), PageId("e"))
        val entries = collapsedRailEntries(sampleTree, pinned, currentPageId = PageId("c"))
        assertEquals(listOf("c", "d", "e"), entries.map { it.pageId.value })
        // A pinned current page is not repeated.
        val pinnedCurrent = collapsedRailEntries(sampleTree, pinned, currentPageId = PageId("e"))
        assertEquals(listOf("d", "e"), pinnedCurrent.map { it.pageId.value })
        assertNull(collapsedRailEntries(sampleTree, emptyList(), currentPageId = null).firstOrNull())
    }
}
