package io.hiki.app.sharing

import io.hiki.app.sync.MovedOutPages
import io.hiki.core.model.PageId
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** "Moved to <workspace>" (move-across-workspaces.md §2.6): the words and the short-lived record of moved pages. */
class MovedNoticeTest {
    @AfterTest
    fun forget() = MovedOutPages.clear()

    @Test
    fun theNoticesNameTheTargetOrFallBackToAnotherWorkspace() {
        assertEquals("This page was moved to Ontic Labs", movedPageTitle("Ontic Labs"))
        assertEquals("This page was moved to another workspace", movedPageTitle(null))
        assertEquals("This page was moved to another workspace", movedPageTitle(" "))
        assertEquals("“Reading list” was moved to Ontic Labs", movedPagesSnackbarText(listOf("Reading list"), "Ontic Labs"))
        assertEquals("3 pages were moved to another workspace", movedPagesSnackbarText(listOf("A", "B", "C"), null))
    }

    @Test
    fun movedPagesAreRememberedPerSourceWorkspaceForADay() {
        val page = PageId("page-1")
        val other = PageId("page-2")
        MovedOutPages.record("w-a", mapOf(page to "w-b"), nowMillis = 0)
        MovedOutPages.record("w-c", mapOf(other to "w-b"), nowMillis = 0)
        assertEquals(mapOf(page to "w-b"), MovedOutPages.of("w-a", nowMillis = 60_000))
        assertEquals(mapOf(other to "w-b"), MovedOutPages.of("w-c", nowMillis = 60_000))
        // A day later the record is gone: the page reads as missing, as before.
        assertTrue(MovedOutPages.of("w-a", nowMillis = 24L * 60 * 60 * 1000 + 1).isEmpty())
    }
}
