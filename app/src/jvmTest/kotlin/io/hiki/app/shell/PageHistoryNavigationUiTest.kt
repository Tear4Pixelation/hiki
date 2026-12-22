package io.hiki.app.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.MouseButton
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.unit.dp
import io.hiki.app.commands.CommandPaletteTestTags
import io.hiki.app.data.InMemoryKeyValueStorage
import io.hiki.app.data.PersistedSidebarLocalSettings
import io.hiki.app.sidebar.InMemoryPageTreeStore
import io.hiki.app.sidebar.PageId
import io.hiki.app.sidebar.SidebarController
import io.hiki.app.sidebar.SidebarNode
import io.hiki.app.theme.HikiTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** Back and forward through visited pages in the real shell (headless desktop): Alt+←/→, the mouse's side buttons, the palette. */
@OptIn(ExperimentalTestApi::class)
class PageHistoryNavigationUiTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun cancelScope() = scope.cancel()

    private val pageTree = InMemoryPageTreeStore(
        listOf(
            SidebarNode(PageId("inbox"), "Inbox", iconKey = null),
            SidebarNode(PageId("notes"), "Notes", iconKey = null),
            SidebarNode(PageId("ideas"), "Ideas", iconKey = null),
        ),
    )

    private val controller = SidebarController(
        pageTree,
        PersistedSidebarLocalSettings(InMemoryKeyValueStorage()),
        initialPageId = PageId("inbox"),
        scope = scope,
    )

    private val openPage: PageId? get() = controller.currentPageId.value

    private fun ComposeUiTest.showShellAndOpenNotes() {
        val shortcuts = ShellShortcuts()
        setContent {
            HikiTheme(darkTheme = false) {
                // As the desktop window does (Main.kt): the shortcuts see every key before focus dispatch.
                Box(Modifier.size(1280.dp, 800.dp).onPreviewKeyEvent(shortcuts::dispatch)) {
                    AppShell(
                        store = pageTree,
                        settings = PersistedSidebarLocalSettings(InMemoryKeyValueStorage()),
                        actions = controller,
                        workspaceName = "Test",
                        shortcuts = shortcuts,
                    )
                }
            }
        }
        waitForIdle()
        runOnIdle { controller.open(PageId("notes")) }
        waitForIdle()
    }

    private fun ComposeUiTest.pressAlt(key: Key) {
        onNode(isFocused()).performKeyInput { withKeyDown(Key.AltLeft) { pressKey(key) } }
        waitForIdle()
    }

    @Test
    fun altArrowsGoBackAndForward() = runComposeUiTest {
        showShellAndOpenNotes()
        pressAlt(Key.DirectionLeft)
        assertEquals(PageId("inbox"), openPage)
        pressAlt(Key.DirectionRight)
        assertEquals(PageId("notes"), openPage)
    }

    @Test
    fun mouseSideButtonsGoBackAndForward() = runComposeUiTest {
        showShellAndOpenNotes()
        val back = MouseButton(3)
        val forward = MouseButton(4)
        onRoot().performMouseInput {
            moveTo(center)
            press(back)
            release(back)
        }
        waitForIdle()
        assertEquals(PageId("inbox"), openPage)
        onRoot().performMouseInput {
            press(forward)
            release(forward)
        }
        waitForIdle()
        assertEquals(PageId("notes"), openPage)
    }

    @Test
    fun thePaletteOffersBackAndRunsIt() = runComposeUiTest {
        showShellAndOpenNotes()
        // Nothing ahead of Notes: the palette offers Back only.
        onNode(isFocused()).performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.Slash) } }
        waitForIdle()
        // Navigate is the palette's last scope: filtered, so its rows are in view.
        onNodeWithTag(CommandPaletteTestTags.FIELD).performTextInput("navigate")
        waitForIdle()
        onNodeWithTag(CommandPaletteTestTags.command("navigate.forward")).assertDoesNotExist()
        onNodeWithTag(CommandPaletteTestTags.command("navigate.back")).performClick()
        waitForIdle()
        assertEquals(PageId("inbox"), openPage)
    }

    @Test
    fun aDeletedPageIsSkipped() = runComposeUiTest {
        showShellAndOpenNotes()
        runOnIdle { controller.open(PageId("ideas")) }
        waitForIdle()
        // Inbox, Notes, Ideas: with Notes in the trash, back goes to Inbox.
        kotlinx.coroutines.runBlocking { controller.delete(PageId("notes")) }
        waitForIdle()
        pressAlt(Key.DirectionLeft)
        assertEquals(PageId("inbox"), openPage)
    }
}
