package io.hiki.app.ui.snackbar

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.theme.HikiTheme
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking

/** The app's one snackbar (docs/ui-snackbar.md): message, action, dismiss, size and placement. */
@OptIn(ExperimentalTestApi::class)
class HikiSnackbarUiTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun cancelScope() = scope.cancel()

    @Test
    fun showsTheMessageAndTheActionReportsActionPerformed() = runComposeUiTest {
        val hostState = SnackbarHostState()
        setContent { Host(hostState) }
        val result = scope.async { hostState.showSnackbar("“Notes” moved to trash", actionLabel = "Undo", duration = SnackbarDuration.Long) }
        waitUntil { hostState.currentSnackbarData != null }

        onNodeWithText("“Notes” moved to trash").assertIsDisplayed()
        // One line: the formatting bar's 48 dp.
        onNodeWithTag(HIKI_SNACKBAR_TAG).assertHeightIsEqualTo(HikiSnackbarDefaults.Height)
        onNodeWithText("Undo").performClick()

        waitUntil { result.isCompleted }
        assertEquals(SnackbarResult.ActionPerformed, runBlocking { result.await() })
        waitForIdle()
        onNodeWithText("“Notes” moved to trash").assertDoesNotExist()
    }

    @Test
    fun aClickLeavesTheFocusInThePageButTabReachesTheButton() = runComposeUiTest {
        lateinit var focusManager: FocusManager
        setContent {
            focusManager = LocalFocusManager.current
            Column {
                BasicTextField(rememberTextFieldState(), Modifier.testTag("page"))
                HikiSnackbar("Check spelling?", "Download", onAction = {}, onDismiss = null)
            }
        }
        onNodeWithTag("page").performClick()
        // A key press: from now on clickable things take the focus.
        onNodeWithTag("page").performKeyInput { pressKey(Key.A) }
        onNodeWithText("Download").performMouseInput { click() }
        onNodeWithTag("page").assertIsFocused()
        onNodeWithTag("page").performKeyInput { pressKey(Key.A) }
        runOnIdle { focusManager.moveFocus(FocusDirection.Next) }
        onNodeWithText("Download").assertIsFocused()
    }

    @Test
    fun theCloseButtonDismisses() = runComposeUiTest {
        val hostState = SnackbarHostState()
        setContent { Host(hostState) }
        val result = scope.async {
            hostState.showSnackbar("2 changes couldn't be saved", actionLabel = "Show", withDismissAction = true, duration = SnackbarDuration.Long)
        }
        waitUntil { hostState.currentSnackbarData != null }

        onNodeWithText("Show").assertIsDisplayed()
        onNodeWithContentDescription("Dismiss").performClick()

        waitUntil { result.isCompleted }
        assertEquals(SnackbarResult.Dismissed, runBlocking { result.await() })
        waitForIdle()
        onNodeWithText("2 changes couldn't be saved").assertDoesNotExist()
    }

    @Test
    fun twoLinesStayAtTheToolbarHeight() = runComposeUiTest {
        val hostState = SnackbarHostState()
        setContent { Host(hostState) }
        val message = "This browser doesn't keep data for sites that are not installed or bookmarked; your pages may be lost"
        scope.async { hostState.showSnackbar(message, withDismissAction = true, duration = SnackbarDuration.Indefinite) }
        waitUntil { hostState.currentSnackbarData != null }

        // Two 20 dp lines plus 12 dp above and below fill the 64 dp floating toolbar height exactly.
        onNodeWithTag(HIKI_SNACKBAR_TAG).assertHeightIsEqualTo(HikiSnackbarDefaults.Height)
    }

    @Test
    fun withoutDismissActionThereIsNoCloseButton() = runComposeUiTest {
        val hostState = SnackbarHostState()
        setContent { Host(hostState) }
        scope.async { hostState.showSnackbar("Saved", duration = SnackbarDuration.Indefinite) }
        waitUntil { hostState.currentSnackbarData != null }

        onNodeWithText("Saved").assertIsDisplayed()
        onNodeWithContentDescription("Dismiss").assertDoesNotExist()
    }

    @Test
    fun staysAboveWhatIsDockedAtTheBottom() = runComposeUiTest {
        val hostState = SnackbarHostState()
        val placement = HikiSnackbarPlacement()
        setContent { Host(hostState, placement) }
        scope.async { hostState.showSnackbar("Saved", duration = SnackbarDuration.Indefinite) }
        waitUntil { hostState.currentSnackbarData != null }
        waitForIdle()

        fun gapBelowSnackbar() = onNodeWithTag(CONTAINER_TAG).getBoundsInRoot().bottom - onNodeWithTag(HIKI_SNACKBAR_TAG).getBoundsInRoot().bottom
        assertEquals(HikiSnackbarDefaults.BottomMargin, gapBelowSnackbar())

        // The touch formatting bar: 48 dp plus its 16 dp margin.
        placement.bottomClearance = 64.dp
        waitForIdle()
        assertEquals(64.dp + HikiSnackbarDefaults.GapAboveDocked, gapBelowSnackbar())
    }

    @Composable
    private fun Host(hostState: SnackbarHostState, placement: HikiSnackbarPlacement? = null) {
        HikiTheme(darkTheme = false) {
            Box(Modifier.size(400.dp, 300.dp).testTag(CONTAINER_TAG)) {
                HikiSnackbarHost(hostState, Modifier.align(Alignment.BottomCenter), placement)
            }
        }
    }

    private companion object {
        const val CONTAINER_TAG = "snackbar-container"
    }
}
