package io.hiki.app.shell

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasParent
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.runDesktopComposeUiTest
import io.hiki.app.sync.SyncDetails
import io.hiki.app.sync.SyncIndicator
import io.hiki.app.theme.HikiTheme
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The full workspace's details dialog (ui-storage.md): the **Storage** row ("1.02 GB of 1 GB") only when the notice
 * carries the figure, which the server gives to workspace Admins and server admins alone; members and guests get none.
 */
@OptIn(ExperimentalTestApi::class)
class StorageFullDetailsTest {
    private fun ComposeUiTest.details(role: StorageFullRole, storageUsage: String?) = setContent {
        HikiTheme(darkTheme = false) {
            SyncDetailsDialog(
                details = SyncDetails(SyncIndicator.StorageFull, serverUrl = "https://hiki.onticlabs.io", pendingChanges = 4),
                nowEpochMillis = 0,
                actions = SyncDetailsActions(onTryAgain = null, onSignIn = null, onReviewWorkspaceChange = null, onShowUnsavedChanges = null),
                onDismiss = {},
                storageFull = StorageFullNotice("Ontic Labs", 4, StorageFullViewer(role), storageUsage) {},
            )
        }
    }

    @Test
    fun anAdminSeesTheStorageRow() = runDesktopComposeUiTest {
        details(StorageFullRole.ServerAdmin, "1.02 GB of 1 GB")
        val row = hasParent(hasTestTag("storage-full-details-usage"))
        onNode(row and hasText("Storage"), useUnmergedTree = true).assertExists()
        onNode(row and hasText("1.02 GB of 1 GB"), useUnmergedTree = true).assertExists()
    }

    @Test
    fun membersAndGuestsSeeNoStorageRow() = runDesktopComposeUiTest {
        details(StorageFullRole.Member, null)
        assertEquals(0, onAllNodesWithTag("storage-full-details-usage", useUnmergedTree = true).fetchSemanticsNodes().size)
        assertEquals(0, onAllNodesWithText("Storage", useUnmergedTree = true).fetchSemanticsNodes().size)
    }
}
