package io.hiki.app.shell

import io.hiki.app.sidebar.PageId
import io.hiki.app.sidebar.SidebarNode
import io.hiki.app.sidebar.TrashEntry
import io.hiki.app.sidebar.TreePosition
import kotlin.test.Test
import kotlin.test.assertEquals

/** What "Delete forever" and "Empty trash" ask before they purge: destructive wording, counts, the confirming label. */
class TrashPurgeConfirmationTest {
    private fun entry(title: String, subpages: Int) = TrashEntry(
        node = SidebarNode(
            PageId(title),
            title,
            iconKey = null,
            children = List(subpages) { i -> SidebarNode(PageId("$title-$i"), "Sub $i", iconKey = null) },
        ),
        originalPosition = TreePosition(parentId = null, index = 0),
        deletedAtEpochMillis = 0,
    )

    @Test
    fun deleteForeverNamesThePageAndItsSubpages() {
        val alone = TrashPurgeConfirmation.One(entry("Plan", subpages = 0))
        assertEquals("Delete “Plan” forever?", alone.title)
        assertEquals("This page will be deleted permanently. You can't undo this.", alone.text)
        assertEquals("Delete forever", alone.confirmLabel)
        assertEquals(
            "This page and its subpage will be deleted permanently. You can't undo this.",
            TrashPurgeConfirmation.One(entry("Plan", subpages = 1)).text,
        )
        assertEquals(
            "This page and its 3 subpages will be deleted permanently. You can't undo this.",
            TrashPurgeConfirmation.One(entry("Plan", subpages = 3)).text,
        )
    }

    @Test
    fun emptyTrashCountsEveryPageThatGoes() {
        val all = TrashPurgeConfirmation.All(listOf(entry("Plan", subpages = 2), entry("Notes", subpages = 0)))
        assertEquals(4, all.pageCount)
        assertEquals("Empty trash?", all.title)
        assertEquals("All 4 pages in the trash will be deleted permanently. You can't undo this.", all.text)
        assertEquals("Empty trash", all.confirmLabel)
        assertEquals(
            "The page in the trash will be deleted permanently. You can't undo this.",
            TrashPurgeConfirmation.All(listOf(entry("Notes", subpages = 0))).text,
        )
    }
}
