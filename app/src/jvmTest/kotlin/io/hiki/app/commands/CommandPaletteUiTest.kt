package io.hiki.app.commands

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.unit.dp
import io.hiki.app.data.InMemoryKeyValueStorage
import io.hiki.app.data.PersistedSidebarLocalSettings
import io.hiki.app.data.SearchLocalSettings
import io.hiki.app.search.SearchTestTags
import io.hiki.app.shell.AppShell
import io.hiki.app.shell.ShellShortcuts
import io.hiki.app.sidebar.InMemoryPageTreeStore
import io.hiki.app.sidebar.PageId
import io.hiki.app.sidebar.SidebarController
import io.hiki.app.sidebar.SidebarNode
import io.hiki.app.theme.HikiTheme
import io.hiki.app.sharing.DebugStubSharing
import io.hiki.app.sharing.InviteCommands
import io.hiki.app.sharing.ShellSharing
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.onAllNodesWithTag
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The command palette in the real app shell (headless desktop): Ctrl+/ opens it with the focus in the field and the
 * open page's actions listed, typing filters, Enter runs, Esc closes; it and search switch in place (`>`, Backspace,
 * Ctrl+K).
 */
@OptIn(ExperimentalTestApi::class)
class CommandPaletteUiTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun cancelScope() = scope.cancel()

    private val pageTree = InMemoryPageTreeStore(
        listOf(
            SidebarNode(PageId("inbox"), "Inbox", iconKey = null),
            SidebarNode(PageId("notes"), "Notes", iconKey = null),
        ),
    )

    private val controller = SidebarController(
        pageTree,
        PersistedSidebarLocalSettings(InMemoryKeyValueStorage()),
        initialPageId = PageId("inbox"),
        scope = scope,
    )

    private fun ComposeUiTest.showShell(sharing: ShellSharing? = null, uriHandler: UriHandler? = null) {
        val shortcuts = ShellShortcuts()
        setContent {
            HikiTheme(darkTheme = false) {
                // As the desktop window does (Main.kt): the shortcuts see every key before focus dispatch.
                Box(Modifier.size(1280.dp, 800.dp).onPreviewKeyEvent(shortcuts::dispatch)) {
                    CompositionLocalProvider(LocalUriHandler provides (uriHandler ?: LocalUriHandler.current)) {
                        AppShell(
                            store = pageTree,
                            settings = PersistedSidebarLocalSettings(InMemoryKeyValueStorage()),
                            actions = controller,
                            workspaceName = "Test",
                            shortcuts = shortcuts,
                            searchSettings = SearchLocalSettings(InMemoryKeyValueStorage()),
                            sharing = sharing,
                        )
                    }
                }
            }
        }
        waitForIdle()
    }

    /** The debug stub's sharing with [commands] as the account's invite commands (guest-accounts.md §13). */
    private class InviteSharing(base: ShellSharing, private val commands: InviteCommands) : ShellSharing by base {
        override fun inviteCommands(): InviteCommands = commands
    }

    private fun inviteSharing(commands: InviteCommands): ShellSharing = InviteSharing(DebugStubSharing("Test", { pageNodes }), commands)

    private val pageNodes = listOf(SidebarNode(PageId("inbox"), "Inbox", iconKey = null), SidebarNode(PageId("notes"), "Notes", iconKey = null))

    /** Opens the palette once the open page's capabilities are known (the invite command needs the share right). */
    private fun ComposeUiTest.openPaletteWith(commandId: String) {
        waitUntil(timeoutMillis = 5_000) {
            if (onAllNodesWithTag(CommandPaletteTestTags.FIELD).fetchSemanticsNodes().isEmpty()) pressCtrl(Key.Slash)
            val found = onAllNodesWithTag(CommandPaletteTestTags.command(commandId)).fetchSemanticsNodes().isNotEmpty()
            if (!found) pressCtrl(Key.Slash)
            found
        }
    }

    @Test
    fun theInviteCommandsAreListedDisabledWithTheirReason() = runComposeUiTest {
        val opened = mutableListOf<String>()
        val handler = object : UriHandler {
            override fun openUri(uri: String) {
                opened += uri
            }
        }
        val reason = "Your organization doesn't let members invite guests"
        showShell(inviteSharing(InviteCommands(guestInviteDisabledReason = reason, peopleInviteUrl = "https://hiki.test/admin/people?dialog=invite")), handler)
        openPaletteWith("share.inviteGuest")
        onNodeWithTag(CommandPaletteTestTags.FIELD).performTextInput("invite")
        waitForIdle()
        onNodeWithText("Share: Invite a guest", useUnmergedTree = true).assertExists()
        onNodeWithTag(CommandPaletteTestTags.command("share.inviteGuest") + "-reason", useUnmergedTree = true).assertTextEquals(reason)
        // Disabled: a click doesn't run it and the palette stays.
        onNodeWithTag(CommandPaletteTestTags.command("share.inviteGuest")).performClick()
        waitForIdle()
        onNodeWithTag(CommandPaletteTestTags.FIELD).assertExists()
        onNodeWithTag(CommandPaletteTestTags.command("people.invite")).performClick()
        waitForIdle()
        assertEquals(listOf("https://hiki.test/admin/people?dialog=invite"), opened)
    }

    @Test
    fun shareInviteAGuestOpensTheShareDialogOnTheInviteView() = runComposeUiTest {
        showShell(inviteSharing(InviteCommands()))
        openPaletteWith("share.inviteGuest")
        // Members: no "People: Invite someone" (★D4).
        onNodeWithTag(CommandPaletteTestTags.command("people.invite")).assertDoesNotExist()
        onNodeWithTag(CommandPaletteTestTags.command("share.inviteGuest")).performClick()
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("share-invite").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag("share-invite-lede", useUnmergedTree = true).assertExists()
    }

    private fun ComposeUiTest.pressCtrl(key: Key) {
        onNode(isFocused()).performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(key) } }
        waitForIdle()
    }

    @Test
    fun ctrlSlashOpensWithTheOpenPagesActionsAndEnterRunsTheFirstMatch() = runComposeUiTest {
        showShell()
        pressCtrl(Key.Slash)
        onNodeWithTag(CommandPaletteTestTags.FIELD).assertIsFocused()
        onNodeWithText("Page: Pin").assertExists()
        onNodeWithTag(CommandPaletteTestTags.command("page.pin")).assertExists()
        onNodeWithTag(CommandPaletteTestTags.command("search.pages")).assertExists()
        onNodeWithTag(CommandPaletteTestTags.FIELD).performTextInput("pin")
        waitForIdle()
        onNodeWithTag(CommandPaletteTestTags.command("trash.open")).assertDoesNotExist()
        onNodeWithTag(CommandPaletteTestTags.FIELD).performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        onNodeWithTag(CommandPaletteTestTags.FIELD).assertDoesNotExist()
        assertTrue(PageId("inbox") in pageTree.pinnedPageIds.value)
        // Pinned now: the palette offers Unpin instead.
        pressCtrl(Key.Slash)
        onNodeWithTag(CommandPaletteTestTags.command("page.unpin")).assertExists()
        onNodeWithTag(CommandPaletteTestTags.command("page.pin")).assertDoesNotExist()
    }

    @Test
    fun escAndCtrlSlashCloseAndAClickRuns() = runComposeUiTest {
        showShell()
        pressCtrl(Key.Slash)
        onNodeWithTag(CommandPaletteTestTags.FIELD).performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        onNodeWithTag(CommandPaletteTestTags.FIELD).assertDoesNotExist()
        pressCtrl(Key.Slash)
        pressCtrl(Key.Slash)
        onNodeWithTag(CommandPaletteTestTags.FIELD).assertDoesNotExist()
        // Reopening starts empty, with every command.
        pressCtrl(Key.Slash)
        onNodeWithTag(CommandPaletteTestTags.FIELD).assertTextEquals("Run a command", "")
        onNodeWithTag(CommandPaletteTestTags.command("search.pages")).performClick()
        waitForIdle()
        onNodeWithTag(CommandPaletteTestTags.FIELD).assertDoesNotExist()
        onNodeWithTag(SearchTestTags.FIELD).assertIsFocused()
        assertEquals(PageId("inbox"), controller.currentPageId.value)
    }

    @Test
    fun searchAndThePaletteSwitchInPlace() = runComposeUiTest {
        showShell()
        pressCtrl(Key.K)
        // `>` first in search: the palette, with what followed it.
        onNodeWithTag(SearchTestTags.FIELD).performTextInput(">tra")
        waitForIdle()
        onNodeWithTag(SearchTestTags.FIELD).assertDoesNotExist()
        onNodeWithTag(CommandPaletteTestTags.FIELD).assertIsFocused().assertTextEquals("tra")
        onNodeWithTag(CommandPaletteTestTags.command("trash.open")).assertExists()
        // Backspace in the empty field: back to search.
        onNodeWithTag(CommandPaletteTestTags.FIELD).performKeyInput { repeat(4) { pressKey(Key.Backspace) } }
        waitForIdle()
        onNodeWithTag(CommandPaletteTestTags.FIELD).assertDoesNotExist()
        onNodeWithTag(SearchTestTags.FIELD).assertIsFocused().assertTextEquals("Search pages", "")
        // Ctrl+/ from search and Ctrl+K from the palette switch too.
        pressCtrl(Key.Slash)
        onNodeWithTag(CommandPaletteTestTags.FIELD).assertIsFocused()
        onNodeWithTag(SearchTestTags.FIELD).assertDoesNotExist()
        pressCtrl(Key.K)
        onNodeWithTag(SearchTestTags.FIELD).assertIsFocused()
        onNodeWithTag(CommandPaletteTestTags.FIELD).assertDoesNotExist()
    }
}
