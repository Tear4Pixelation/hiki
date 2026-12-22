package io.hiki.app.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.theme.HikiTheme
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The full banner's layout (ui-storage.md, alternative A): the actions are vertically centred in the banner's surface
 * (equal space above and below), beside the text on desktop and stacked on phones; each role sees its actions.
 */
@OptIn(ExperimentalTestApi::class)
class StorageFullBannerLayoutTest {
    private fun ComposeUiTest.bounds(tag: String): Rect = onNodeWithTag(tag, useUnmergedTree = true).getUnclippedBoundsInRoot().let {
        Rect(it.left.value, it.top.value, it.right.value, it.bottom.value)
    }

    private fun ComposeUiTest.banner(role: StorageFullRole, stacked: Boolean, width: Int, onAction: (StorageFullAction) -> Unit = {}) = setContent {
        HikiTheme(darkTheme = false) {
            Surface(color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxSize()) {
                Box(Modifier.width(width.dp)) {
                    StorageFullBanner(
                        title = storageFullTitle("Ontic Labs"),
                        body = storageFullBody(4, role),
                        actions = storageFullActions(role),
                        onAction = onAction,
                        stacked = stacked,
                    )
                }
            }
        }
    }

    private fun ComposeUiTest.assertActionsCentred(what: String) {
        val banner = bounds("storage-full-banner")
        val actions = bounds("storage-full-actions")
        val above = actions.top - banner.top
        val below = banner.bottom - actions.bottom
        assertTrue(abs(above - below) <= 1f, "$what: actions $above dp from the top, $below dp from the bottom")
    }

    @Test
    fun desktopActionsAreVerticallyCentred() = runDesktopComposeUiTest(width = 1200, height = 400) {
        banner(StorageFullRole.Member, stacked = false, width = 1100)
        assertActionsCentred("desktop member")
        onAllNodesWithTag("storage-full-action-AskAdmin", useUnmergedTree = true).assertCountEquals(1)
        onAllNodesWithTag("storage-full-action-FreeUpSpace", useUnmergedTree = true).assertCountEquals(1)
    }

    @Test
    fun phoneActionsStackAndStayCentred() = runDesktopComposeUiTest(width = 412, height = 400) {
        banner(StorageFullRole.ServerAdmin, stacked = true, width = 388)
        assertActionsCentred("phone server admin")
        onNodeWithText("Make room").assertExists()
    }

    @Test
    fun guestOnlySeesDetails() = runDesktopComposeUiTest(width = 1200, height = 400) {
        var clicked: StorageFullAction? = null
        banner(StorageFullRole.Guest, stacked = false, width = 1100) { clicked = it }
        assertActionsCentred("desktop guest")
        onNodeWithText("Ask an admin").assertDoesNotExist()
        onNodeWithText("Details").performClick()
        assertEquals(StorageFullAction.Details, clicked)
    }
}
