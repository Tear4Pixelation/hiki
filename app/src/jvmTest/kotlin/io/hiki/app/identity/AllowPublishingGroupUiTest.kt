package io.hiki.app.identity

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import io.hiki.app.accounts.AccountCallResult
import io.hiki.app.accounts.PublishingSetting
import io.hiki.app.theme.HikiTheme
import io.hiki.core.publish.PublishAvailabilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Workspace settings → General → **Allow publishing** (docs/publish.md §1, off by default since 2026-11-28): the switch
 * row for workspace Admins, read-only for others, disabled with the reason when the server or organization disallows
 * publishing, hidden without publishing, and a refused change put back.
 */
@OptIn(ExperimentalTestApi::class)
class AllowPublishingGroupUiTest {
    private val saved = ArrayList<Boolean>()

    private fun ComposeUiTest.show(
        setting: AccountCallResult<PublishingSetting>,
        canEdit: Boolean = true,
        saveResult: AccountCallResult<Unit> = AccountCallResult.Done(Unit),
    ) {
        setContent {
            HikiTheme(darkTheme = false) {
                Column {
                    AllowPublishingGroup(
                        key = "workspace", canEdit = canEdit, workspaceName = "Team notes", organizationName = "Acme",
                        load = { setting }, save = { allowed -> saved += allowed; saveResult },
                    )
                }
            }
        }
        waitForIdle()
    }

    private fun ComposeUiTest.exists(tag: String): Boolean = onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    /** The row's "On" / "Off" (SwitchRow's state description; the switch itself has no semantics while disabled). */
    private fun ComposeUiTest.assertState(expected: String) {
        onNodeWithTag("workspace-allow-publishing").assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, expected))
    }

    private fun ComposeUiTest.assertShows(text: String) {
        assertTrue(onAllNodes(hasText(text, substring = true), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty(), "shows \"$text\"")
    }

    @Test
    fun anAdminTurnsPublishingOn() = runDesktopComposeUiTest(width = 800, height = 400) {
        show(AccountCallResult.Done(PublishingSetting(allowed = false)))
        val row = onNodeWithTag("workspace-allow-publishing")
        assertShows("Allow publishing")
        assertShows("Nobody can publish pages from Team notes")
        assertState("Off")
        row.performClick()
        waitForIdle()
        assertEquals(listOf(true), saved)
        assertState("On")
        assertShows("Members with full access can publish pages to the web.")
    }

    @Test
    fun othersSeeItReadOnly() = runDesktopComposeUiTest(width = 800, height = 400) {
        show(AccountCallResult.Done(PublishingSetting(allowed = true)), canEdit = false)
        assertShows("Only workspace admins can change this.")
        onNodeWithTag("workspace-allow-publishing").performClick()
        waitForIdle()
        assertTrue(saved.isEmpty())
        assertState("On")
    }

    @Test
    fun theOrganizationOrServerOverrulesTheSwitch() {
        runDesktopComposeUiTest(width = 800, height = 400) {
            show(AccountCallResult.Done(PublishingSetting(allowed = true, overruledBy = PublishAvailabilities.ORGANIZATION_OFF)))
            assertShows("Acme doesn't allow publishing.")
            onNodeWithTag("workspace-allow-publishing").performClick()
            waitForIdle()
            assertTrue(saved.isEmpty(), "disabled while the organization disallows publishing")
        }
        runDesktopComposeUiTest(width = 800, height = 400) {
            show(AccountCallResult.Done(PublishingSetting(allowed = false, overruledBy = PublishAvailabilities.SERVER_OFF)))
            assertShows("This server doesn't allow publishing.")
            onNodeWithTag("workspace-allow-publishing").performClick()
            waitForIdle()
            assertTrue(saved.isEmpty(), "disabled while the server disallows publishing")
        }
    }

    @Test
    fun hiddenWithoutPublishing() = runDesktopComposeUiTest(width = 800, height = 400) {
        show(AccountCallResult.NoAccount)
        assertTrue(!exists("workspace-allow-publishing"))
    }

    @Test
    fun aRefusedChangeIsPutBack() = runDesktopComposeUiTest(width = 800, height = 400) {
        show(AccountCallResult.Done(PublishingSetting(allowed = false)), saveResult = AccountCallResult.Refused("needsAdmin"))
        onNodeWithTag("workspace-allow-publishing").performClick()
        waitForIdle()
        assertState("Off")
        assertTrue(exists("allow-publishing-error"))
        assertShows("Only workspace admins can change this")
    }
}
