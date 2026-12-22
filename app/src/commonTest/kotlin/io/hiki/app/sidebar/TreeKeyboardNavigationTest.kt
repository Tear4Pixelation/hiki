package io.hiki.app.sidebar

import kotlin.test.Test
import kotlin.test.assertEquals

class TreeKeyboardNavigationTest {
    /** Pinned: e. Pages: a (expanded) > b (collapsed, has c) , d ; e. */
    private val rows = flattenSidebar(sampleTree, pageIds("a"), listOf(PageId("e")))

    private fun press(key: TreeKey, focused: SidebarRowKey) = TreeKeyboardNavigation.handle(key, rows, focused)

    @Test
    fun upAndDownMoveThroughBothSections() {
        assertEquals(TreeKeyResult.MoveFocus(pagesKey("a")), press(TreeKey.Down, pinnedKey("e")))
        assertEquals(TreeKeyResult.MoveFocus(pinnedKey("e")), press(TreeKey.Up, pagesKey("a")))
        assertEquals(TreeKeyResult.MoveFocus(pagesKey("d")), press(TreeKey.Down, pagesKey("b")))
    }

    @Test
    fun upOnFirstAndDownOnLastRowDoNothing() {
        assertEquals(TreeKeyResult.None, press(TreeKey.Up, pinnedKey("e")))
        assertEquals(TreeKeyResult.None, press(TreeKey.Down, pagesKey("e")))
    }

    @Test
    fun homeAndEndJumpToFirstAndLastRow() {
        assertEquals(TreeKeyResult.MoveFocus(pinnedKey("e")), press(TreeKey.Home, pagesKey("d")))
        assertEquals(TreeKeyResult.MoveFocus(pagesKey("e")), press(TreeKey.End, pagesKey("a")))
        assertEquals(TreeKeyResult.None, press(TreeKey.End, pagesKey("e")))
    }

    @Test
    fun rightExpandsCollapsedRowThenMovesToFirstChild() {
        assertEquals(TreeKeyResult.Expand(PageId("b")), press(TreeKey.Right, pagesKey("b")))
        assertEquals(TreeKeyResult.MoveFocus(pagesKey("b")), press(TreeKey.Right, pagesKey("a")))
    }

    @Test
    fun rightOnLeafAndPinnedRowDoesNothing() {
        assertEquals(TreeKeyResult.None, press(TreeKey.Right, pagesKey("d")))
        assertEquals(TreeKeyResult.None, press(TreeKey.Right, pinnedKey("e")))
    }

    @Test
    fun leftCollapsesExpandedRowElseMovesToParent() {
        assertEquals(TreeKeyResult.Collapse(PageId("a")), press(TreeKey.Left, pagesKey("a")))
        assertEquals(TreeKeyResult.MoveFocus(pagesKey("a")), press(TreeKey.Left, pagesKey("b")))
        assertEquals(TreeKeyResult.MoveFocus(pagesKey("a")), press(TreeKey.Left, pagesKey("d")))
        assertEquals(TreeKeyResult.None, press(TreeKey.Left, pagesKey("e")))
        assertEquals(TreeKeyResult.None, press(TreeKey.Left, pinnedKey("e")))
    }

    @Test
    fun commandKeysTargetTheFocusedRow() {
        assertEquals(TreeKeyResult.Open(PageId("d")), press(TreeKey.Enter, pagesKey("d")))
        assertEquals(TreeKeyResult.Rename(PageId("d")), press(TreeKey.Rename, pagesKey("d")))
        assertEquals(TreeKeyResult.OpenMenu(pinnedKey("e")), press(TreeKey.OpenMenu, pinnedKey("e")))
    }

    @Test
    fun deleteMovesFocusPastTheDeletedSubtree() {
        // Deleting a removes a, b, d; focus goes to e in the tree.
        assertEquals(TreeKeyResult.Delete(PageId("a"), pagesKey("e")), press(TreeKey.Delete, pagesKey("a")))
        // Deleting the last row moves focus to the previous one.
        assertEquals(TreeKeyResult.Delete(PageId("e"), pagesKey("d")), press(TreeKey.Delete, pagesKey("e")))
    }

    @Test
    fun deleteSkipsOtherRowsOfTheSamePage() {
        // Deleting pinned e also removes e's tree row, so focus goes to a, not to e in the tree.
        assertEquals(TreeKeyResult.Delete(PageId("e"), pagesKey("a")), press(TreeKey.Delete, pinnedKey("e")))
        val onlyE = flattenSidebar(listOf(node("e")), emptySet(), listOf(PageId("e")))
        assertEquals(
            TreeKeyResult.Delete(PageId("e"), null),
            TreeKeyboardNavigation.handle(TreeKey.Delete, onlyE, pinnedKey("e")),
        )
    }

    @Test
    fun unknownFocusedRowMovesFocusToFirstRow() {
        assertEquals(TreeKeyResult.MoveFocus(pinnedKey("e")), press(TreeKey.Down, pagesKey("c")))
    }
}
