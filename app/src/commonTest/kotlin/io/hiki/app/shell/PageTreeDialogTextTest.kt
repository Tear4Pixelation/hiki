package io.hiki.app.shell

import io.hiki.app.sidebar.ChangedAspect
import io.hiki.app.sidebar.HistoryDirection
import io.hiki.app.sidebar.PageId
import io.hiki.app.sidebar.RemoteChange
import kotlin.test.Test
import kotlin.test.assertEquals

/** Texts of the delete, undo-conflict and trash dialogs. */
class PageTreeDialogTextTest {
    @Test
    fun remoteRenameDescription() {
        val change = RemoteChange(PageId("design"), "Design", ChangedAspect.Title, newTitle = "Design v2")
        assertEquals(
            "“Design” was renamed to “Design v2” on another device after your change.",
            describeRemoteChange(change, HistoryDirection.Undo),
        )
    }

    @Test
    fun deletedAgo() {
        val now = 10L * 24 * 3_600_000
        assertEquals("Deleted just now", formatDeletedAgo(now - 30_000, now))
        assertEquals("Deleted 5 min ago", formatDeletedAgo(now - 5 * 60_000, now))
        assertEquals("Deleted 3 h ago", formatDeletedAgo(now - 3 * 3_600_000, now))
        assertEquals("Deleted yesterday", formatDeletedAgo(now - 30 * 3_600_000, now))
        assertEquals("Deleted 4 days ago", formatDeletedAgo(now - 4 * 24 * 3_600_000, now))
    }

    @Test
    fun trashSupportingText() {
        assertEquals(
            "In “Hiki” · 3 subpages · Deleted just now",
            trashEntrySupportingText(3, "Deleted just now", originalParentTitle = "Hiki", trashedParentTitle = null),
        )
        assertEquals(
            "“Hiki” is in the trash too · Deleted just now",
            trashEntrySupportingText(0, "Deleted just now", originalParentTitle = null, trashedParentTitle = "Hiki"),
        )
    }

    @Test
    fun deleteBodyCountsSubpages() {
        assertEquals(
            "This page has 1 subpage. Move it to the trash too, or flatten: only this page goes to the trash " +
                "and its subpages move up to its place.",
            deleteDialogBody(1),
        )
    }
}
