package io.hiki.app.sharing

import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.move.StubMoveBackend
import io.hiki.app.theme.HikiTheme
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The open page moved to another workspace (move-across-workspaces.md §2.6): the pane names it and Open goes there. */
@OptIn(ExperimentalTestApi::class)
class MovedPagePaneUiTest {
    @Test
    fun thePaneNamesTheTargetAndOpenOpensThePageThere() = runDesktopComposeUiTest(width = 1000, height = 700) {
        val backend = StubMoveBackend()
        setContent {
            HikiTheme {
                val scope = rememberCoroutineScope()
                // As the shell does: the name from the account's workspace list, "another workspace" until it's known.
                val name by produceState<String?>(null) { value = backend.workspaceName(StubMoveBackend.ONTIC) }
                MovedPagePane(
                    pageTitle = "Reading list",
                    workspaceName = name,
                    onOpen = { scope.launch { backend.openIn(StubMoveBackend.ONTIC, "reading") } },
                )
            }
        }
        waitForIdle()
        onNodeWithTag("notice-title").assertTextEquals("This page was moved to Ontic Labs")
        onNodeWithText("“Reading list” now lives in Ontic Labs. Links to it keep working.").assertIsDisplayed()
        // The lede starts on the title's edge (the pane notices' 16 dp inset), as on the lost-access pane.
        val title = onNodeWithTag("notice-title").getBoundsInRoot()
        val lede = onNodeWithText("“Reading list” now lives in Ontic Labs. Links to it keep working.").getBoundsInRoot()
        assertEquals(title.left, lede.left)
        assertEquals(56.dp, title.left)
        onNodeWithTag("moved-page-open").performClick()
        waitForIdle()
        assertTrue("open:${StubMoveBackend.ONTIC}/reading" in backend.calls, backend.calls.toString())
    }

    @Test
    fun anUnknownWorkspaceReadsAsAnotherWorkspaceAndWithoutABackendThereIsNoOpen() = runDesktopComposeUiTest(width = 1000, height = 700) {
        setContent {
            HikiTheme { MovedPagePane(pageTitle = null, workspaceName = null, onOpen = null) }
        }
        waitForIdle()
        onNodeWithTag("notice-title").assertTextEquals("This page was moved to another workspace")
        onNodeWithText("It now lives in another workspace. Links to it keep working.").assertIsDisplayed()
        onNodeWithTag("moved-page-open").assertDoesNotExist()
    }
}
