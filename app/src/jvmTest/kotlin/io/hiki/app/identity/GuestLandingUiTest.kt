package io.hiki.app.identity

import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.theme.HikiTheme
import kotlin.test.Test
import kotlin.test.assertEquals

/** "No access yet" (guest-accounts.md §4, approved as mocked 2026-11-30): desktop sidebar + pane, phone drawer, the states. */
@OptIn(ExperimentalTestApi::class)
class GuestLandingUiTest {
    private val model = GuestLandingModel(
        displayName = "Lukas Gruber", username = "lukas.g", serverName = "Ontic", host = "cloud.onticlabs.io", invitedBy = "Mira Kovač",
    )

    @Test
    fun desktopShowsTheSidebarAndNothingSharedYet() = runComposeUiTest {
        var settingsOpened = 0
        var inboxOpened = 0
        setContent {
            HikiTheme {
                GuestLanding(model, onOpenSettings = { settingsOpened++ }, onOpenInbox = { inboxOpened++ }, modifier = Modifier.size(1200.dp, 800.dp))
            }
        }
        onNodeWithTag(GuestLandingTags.SIDEBAR).assertIsDisplayed()
        onNodeWithText("Nothing shared with you yet").assertIsDisplayed()
        onNodeWithText("You’re a guest on Ontic. When someone shares a page or a workspace with you, it appears here and in your inbox.").assertIsDisplayed()
        onNodeWithText("@lukas.g").assertIsDisplayed()
        onNodeWithTag(GuestLandingTags.INVITER).assertIsDisplayed()
        onNodeWithText("Guest").assertIsDisplayed()
        onNodeWithTag(GuestLandingTags.SHARED_EMPTY).assertIsDisplayed()
        // A guest gets no workspace creation, New page or Templates here.
        assertEquals(0, onAllNodesWithTextCount("New page") + onAllNodesWithTextCount("New shared workspace…") + onAllNodesWithTextCount("Templates"))
        onNodeWithTag(GuestLandingTags.SETTINGS).performClick()
        onNodeWithTag(GuestLandingTags.INBOX).performClick()
        assertEquals(1, settingsOpened)
        assertEquals(1, inboxOpened)
    }

    @Test
    fun everythingUnsharedSaysSoAndThePhoneHasADrawer() = runComposeUiTest {
        setContent {
            HikiTheme {
                GuestLanding(model.copy(state = GuestLandingState.NothingAnyMore), onOpenSettings = {}, onOpenInbox = {}, modifier = Modifier.size(380.dp, 800.dp))
            }
        }
        onNodeWithText("Nothing is shared with you any more").assertIsDisplayed()
        onNodeWithTag(GuestLandingTags.MENU).assertIsDisplayed()
        onNodeWithTag(GuestLandingTags.MENU).performClick()
        waitForIdle()
        onNodeWithTag(GuestLandingTags.SIDEBAR).assertIsDisplayed()
    }

    @Test
    fun theOpenInboxTakesThePane() = runComposeUiTest {
        setContent {
            HikiTheme {
                GuestLanding(model, onOpenSettings = {}, onOpenInbox = {}, modifier = Modifier.size(1200.dp, 800.dp), inbox = { androidx.compose.material3.Text("Inbox content") })
            }
        }
        onNodeWithText("Inbox content").assertIsDisplayed()
        assertEquals(0, onAllNodesWithTextCount("Nothing shared with you yet"))
    }

    private fun androidx.compose.ui.test.ComposeUiTest.onAllNodesWithTextCount(text: String): Int =
        onAllNodes(androidx.compose.ui.test.hasText(text)).fetchSemanticsNodes().size
}
