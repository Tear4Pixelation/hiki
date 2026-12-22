package io.hiki.app.shell

import io.hiki.app.icons.MaterialSymbols
import io.hiki.app.sync.SyncIndicator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Texts and icons of the sync indicator and its dialogs (docs/ui-sync.md). */
class SyncStatusTextTest {
    @Test
    fun everyStateHasItsIconAndTooltip() {
        assertEquals(MaterialSymbols.CloudDoneSize24, syncIcon(SyncIndicator.Synced))
        assertEquals(MaterialSymbols.SyncSize24, syncIcon(SyncIndicator.Syncing))
        assertEquals(MaterialSymbols.CloudOffSize24, syncIcon(SyncIndicator.Offline))
        assertEquals(MaterialSymbols.CloudOffSize24, syncIcon(SyncIndicator.LocalOnly))
        assertEquals(MaterialSymbols.SyncProblemSize24, syncIcon(SyncIndicator.Problem))
        assertEquals("Offline: changes are kept on this device", syncTooltip(SyncIndicator.Offline))
        assertEquals("Not syncing: saved on this device only", syncTooltip(SyncIndicator.LocalOnly))
        assertEquals("Sync stopped", syncTitle(SyncIndicator.Problem))
    }

    @Test
    fun countsAndTimes() {
        assertEquals("1 change couldn't be saved", unsavedChangesMessage(1))
        assertEquals("3 changes couldn't be saved", unsavedChangesMessage(3))
        val now = 10L * 24 * 60 * 60_000
        assertEquals("just now", formatAgo(now - 30_000, now))
        assertEquals("5 min ago", formatAgo(now - 5 * 60_000, now))
        assertEquals("2 h ago", formatAgo(now - 2 * 60 * 60_000, now))
        assertEquals("yesterday", formatAgo(now - 30 * 60 * 60_000, now))
        assertEquals("3 days ago", formatAgo(now - 3 * 24 * 60 * 60_000, now))
    }

    @Test
    fun workspaceChangeNamesTheServerAndTheConsequence() {
        assertTrue("http://127.0.0.1:18741" in workspaceChangeExplanation("http://127.0.0.1:18741"))
        assertTrue("replaces the pages on this device" in WORKSPACE_CHANGE_CONSEQUENCE)
    }
}
