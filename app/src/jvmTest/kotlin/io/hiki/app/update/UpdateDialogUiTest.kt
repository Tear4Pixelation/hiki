package io.hiki.app.update

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import io.hiki.app.theme.HikiTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** "Update Hiki to keep syncing" (docs/update-flow.md §4.4): its buttons per state and platform. */
@OptIn(ExperimentalTestApi::class)
class UpdateDialogUiTest {
    private val server = ServerUpdateInfo(
        "https://hronopik.de",
        Release("26.12.4.0", "2026-12-02"),
        mapOf("android" to "/download/android", "desktopLinux" to "/download/desktop-linux"),
    )
    private val oldApp = Release("26.11.1.1", "2026-11-27")

    @Test
    fun theWebOffersUpdateNowAndLater() = runComposeUiTest {
        var updates = 0
        var dismissals = 0
        val state = updateDialogState(UpdateNeed.AppTooOld, UpdatePlatform.Web, server, app = oldApp)
        setContent { HikiTheme { UpdateDialog(state, UpdateDialogActions(onDismiss = { dismissals++ }, onUpdateNow = { updates++ })) } }
        onNodeWithText("Update Hiki to keep syncing").assertIsDisplayed()
        onNodeWithText("Hiki 26.11.1.1 · 27 Nov 2026").assertIsDisplayed()
        onNodeWithText("Update now").performClick()
        onNodeWithText("Later").performClick()
        assertEquals(1, updates)
        assertEquals(1, dismissals)
    }

    @Test
    fun updatingHasProgressAndNoButtons() = runComposeUiTest {
        val state = updateDialogState(
            UpdateNeed.AppTooOld, UpdatePlatform.Web, server, app = oldApp,
            webUpdate = WebBuildUpdate.Downloading(2_600_000, 4_900_000), webUpdateStarted = true,
        )
        setContent { HikiTheme { UpdateDialog(state, UpdateDialogActions(onDismiss = {}, onUpdateNow = {})) } }
        onNodeWithText("Updating Hiki").assertIsDisplayed()
        onNodeWithText("2.6 of 4.9 MB").assertIsDisplayed()
        onNodeWithTag("update-progress").assertIsDisplayed()
        assertTrue(onAllNodesWithTagCount("update-dialog-confirm") == 0 && onAllNodesWithTagCount("update-dialog-later") == 0)
    }

    @Test
    fun theDesktopShowsItsStepsAndOpensTheArchive() = runComposeUiTest {
        val opened = mutableListOf<String>()
        val copied = mutableListOf<String>()
        val state = updateDialogState(UpdateNeed.AppTooOld, UpdatePlatform.Desktop, server, app = oldApp, desktopInstallKind = DesktopInstallKind.Script)
        setContent { HikiTheme { UpdateDialog(state, UpdateDialogActions(onDismiss = {}, onOpenUrl = { opened += it }, onCopy = { copied += it })) } }
        onNodeWithText("How to update").performClick()
        onNodeWithText("Download hiki-desktop-26.12.4.0-linux-x64.tar.gz").assertIsDisplayed()
        onNodeWithTag("update-desktop-download").performClick()
        onNodeWithTag("update-desktop-copy").performClick()
        onNodeWithText("Done").assertIsDisplayed()
        assertEquals(listOf("https://hronopik.de/download/desktop-linux"), opened)
        assertEquals(listOf(UpdateTexts.desktopInstallCommand("26.12.4.0")), copied)
    }

    @Test
    fun androidDownloadsTheServersApk() = runComposeUiTest {
        val opened = mutableListOf<String>()
        val state = updateDialogState(UpdateNeed.AppTooOld, UpdatePlatform.Android, server, app = oldApp)
        setContent { HikiTheme { UpdateDialog(state, UpdateDialogActions(onDismiss = {}, onOpenUrl = { opened += it })) } }
        onNodeWithText("Download update").performClick()
        assertEquals(listOf("https://hronopik.de/download/android"), opened)
    }

    @Test
    fun aServerAdminCanOpenTheAdminPanel() = runComposeUiTest {
        val opened = mutableListOf<String>()
        val older = ServerUpdateInfo("https://hronopik.de", Release("26.11.3.1", "2026-11-28"))
        val state = updateDialogState(UpdateNeed.ServerTooOld, UpdatePlatform.Web, older, app = Release("26.12.4.0", "2026-12-02"), adminPanelUrl = "https://hronopik.de/admin")
        setContent { HikiTheme { UpdateDialog(state, UpdateDialogActions(onDismiss = {}, onOpenUrl = { opened += it })) } }
        onNodeWithText("The server needs an update").assertIsDisplayed()
        onNodeWithText("Open admin panel").performClick()
        onNodeWithText("Close").assertIsDisplayed()
        assertEquals(listOf("https://hronopik.de/admin"), opened)
    }

    private fun androidx.compose.ui.test.ComposeUiTest.onAllNodesWithTagCount(tag: String): Int =
        onAllNodes(androidx.compose.ui.test.hasTestTag(tag)).fetchSemanticsNodes().size
}
