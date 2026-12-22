package io.hiki.app.commands

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onAllNodesWithTag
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
import io.hiki.app.search.SearchTestTags
import io.hiki.app.settings.DevicePreferences
import io.hiki.app.settings.LocalSettingsHost
import io.hiki.app.settings.SettingsController
import io.hiki.app.settings.SettingsHost
import io.hiki.app.sharing.ShareBackend
import io.hiki.app.sharing.ShellSharing
import io.hiki.app.sharing.StubShareBackend
import io.hiki.app.shell.AppShell
import io.hiki.app.shell.ShellShortcut
import io.hiki.app.shell.ShellShortcuts
import io.hiki.app.sidebar.PageId
import io.hiki.app.sidebar.SidebarNode
import io.hiki.app.theme.HikiTheme
import io.hiki.app.types.ContentDestination
import io.hiki.app.types.TypeNavigation
import io.hiki.app.types.TypesFixture
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.PageCapabilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Clicks every command the palette offers, in the app's shell over a real local session (editor, undo, types, local
 * sync) with a stub server for Share, and checks that each one did what its name says.
 */
@OptIn(ExperimentalTestApi::class)
class CommandPaletteClickThroughTest {
    private val sharing = object : ShellSharing {
        override val backend: ShareBackend = StubShareBackend()
        override val serverName: String = "Test server"
        override val workspaceName: String = "My workspace"

        override suspend fun capabilities(pageId: String): PageCapabilities =
            PageCapabilities(AccessLevel.Edit, view = true, comment = true, edit = true, share = true, createSubpages = true)

        override fun copyText(text: String) = Unit
    }

    private val shortcuts = ShellShortcuts()

    /**
     * Ctrl+/ into the focused node; with nothing focused (the test opened a page itself), as the window-level hook
     * delivers it (desktop Window.onPreviewKeyEvent, the web's keydown listener).
     */
    private fun ComposeUiTest.pressCtrlSlash() {
        if (onAllNodes(isFocused()).fetchSemanticsNodes().isEmpty()) {
            runOnIdle { shortcuts.dispatch(ShellShortcut.CommandPalette) }
        } else {
            onNode(isFocused()).performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.Slash) } }
        }
        waitForIdle()
    }

    /** Ctrl+/, types [query], checks the row shows "<scope>: <action>" and clicks it. */
    private fun ComposeUiTest.click(commandId: String, query: String, label: String) {
        pressCtrlSlash()
        onNodeWithTag(CommandPaletteTestTags.FIELD).assertIsFocused().performTextInput(query)
        waitForIdle()
        onNodeWithText(label, useUnmergedTree = true).assertExists()
        onNodeWithTag(CommandPaletteTestTags.command(commandId)).performClick()
        waitForIdle()
        onNodeWithTag(CommandPaletteTestTags.FIELD).assertDoesNotExist()
    }

    private fun ComposeUiTest.awaitTrue(condition: () -> Boolean) = waitUntil(timeoutMillis = 5_000) { condition() }

    private fun nodeIn(tree: List<SidebarNode>, title: String): SidebarNode? {
        for (node in tree) {
            if (node.title == title) return node
            nodeIn(node.children, title)?.let { return it }
        }
        return null
    }

    @Test
    fun everyCommandDoesWhatItSays() = TypesFixture().open().use { fixture ->
        runComposeUiTest {
            val session = fixture.session
            val pageTree = session.pageTree
            val hobbit = PageId(fixture.hobbit.value)
            session.controller.open(hobbit)
            val navigation = TypeNavigation()
            val settingsController = SettingsController()
            setContent {
                HikiTheme(darkTheme = false) {
                    val settingsHost = SettingsHost(settingsController, DevicePreferences(InMemoryKeyValueStorage()), sidebar = null, shortcuts = null)
                    CompositionLocalProvider(LocalSettingsHost provides settingsHost) {
                        Box(Modifier.size(1280.dp, 800.dp).onPreviewKeyEvent(shortcuts::dispatch)) {
                            AppShell(
                                store = pageTree,
                                settings = session.settings,
                                actions = session.controller,
                                workspaceName = "My workspace",
                                shortcuts = shortcuts,
                                sync = session.sync,
                                editing = session.editing,
                                search = session.search,
                                searchSettings = session.searchSettings,
                                types = session.types,
                                typeNavigation = navigation,
                                sharing = sharing,
                                pageExporter = session.pageExporter(),
                            )
                        }
                    }
                }
            }
            waitForIdle()
            awaitTrue { session.controller.currentPageId.value == hobbit }

            // Page: Share opens the Share dialog for the open page; Esc closes it.
            awaitTrue { onAllNodesWithTag("share-button").fetchSemanticsNodes().isNotEmpty() }
            click("page.share", "share", "Page: Share")
            onNodeWithTag("share-card").assertExists()
            onNode(hasText("The Hobbit", substring = true) and hasAnyAncestor(hasTestTag("share-card"))).assertExists()
            onNodeWithTag("share-card").performKeyInput { pressKey(Key.Escape) }
            waitForIdle()
            onNodeWithTag("share-card").assertDoesNotExist()

            // Page: Export… opens the Export dialog for the open page; Cancel closes it.
            click("page.export", "export", "Page: Export…")
            awaitTrue { onAllNodesWithTag("export-dialog").fetchSemanticsNodes().isNotEmpty() }
            onNodeWithTag("export-page-title").assertTextEquals("The Hobbit")
            onNodeWithTag("export-cancel").performClick()
            waitForIdle()
            onNodeWithTag("export-dialog").assertDoesNotExist()
            // Ctrl+Shift+E opens it too (the palette row shows the shortcut).
            runOnIdle { shortcuts.dispatch(ShellShortcut.Export) }
            awaitTrue { onAllNodesWithTag("export-dialog").fetchSemanticsNodes().isNotEmpty() }
            onNodeWithTag("export-cancel").performClick()
            waitForIdle()
            onNodeWithTag("export-dialog").assertDoesNotExist()

            // Page: Rename and Page: Move open their dialogs for the open page.
            click("page.rename", "rename", "Page: Rename")
            onNodeWithText("Rename page").assertExists()
            onNodeWithText("Cancel").performClick()
            waitForIdle()
            click("page.move", "page move", "Page: Move")
            onNodeWithText("Move “The Hobbit” to…").assertExists()
            onNodeWithText("Cancel").performClick()
            waitForIdle()

            // Page: Add subpage adds a child under the open page.
            val childrenBefore = nodeIn(pageTree.tree.value, "The Hobbit")!!.children.size
            click("page.subpage", "subpage", "Page: Add subpage")
            awaitTrue { (nodeIn(pageTree.tree.value, "The Hobbit")?.children?.size ?: 0) == childrenBefore + 1 }
            // The new subpage opened; back to the Hobbit.
            runOnIdle { session.controller.open(hobbit) }
            waitForIdle()

            // Page: Pin, then Page: Unpin.
            click("page.pin", "pin", "Page: Pin")
            awaitTrue { hobbit in pageTree.pinnedPageIds.value }
            click("page.unpin", "unpin", "Page: Unpin")
            awaitTrue { hobbit !in pageTree.pinnedPageIds.value }

            // Page: New adds a top-level page; Edit: Undo takes it away again, Edit: Redo brings it back.
            val topLevelBefore = pageTree.tree.value.size
            click("page.new", "page new", "Page: New")
            awaitTrue { pageTree.tree.value.size == topLevelBefore + 1 }
            // Undo acts on the page tree's history from the sidebar (as after clicking it).
            runOnIdle { session.editing.historyArea = io.hiki.app.editor.HistoryArea.PageTree }
            click("edit.undo", "undo", "Edit: Undo")
            awaitTrue { pageTree.tree.value.size == topLevelBefore }
            click("edit.redo", "redo", "Edit: Redo")
            awaitTrue { pageTree.tree.value.size == topLevelBefore + 1 }

            // Page: Move to trash on the Hobbit (it has a subpage now: the with-or-without-subpages dialog).
            runOnIdle { session.controller.open(hobbit) }
            waitForIdle()
            click("page.trash", "trash", "Page: Move to trash")
            onNodeWithText("Move to trash with subpages").performClick()
            awaitTrue { pageTree.trash.value.any { it.node.id == hobbit } }

            // Trash: Open shows the trash, with the Hobbit in it.
            click("trash.open", "trash open", "Trash: Open")
            // The dialog's title and the Hobbit's row in it (the sidebar no longer lists it).
            onNode(hasText("Trash") and hasAnyAncestor(isDialog())).assertExists()
            onNode(hasText("The Hobbit", substring = true) and hasAnyAncestor(isDialog())).assertExists()
            onNodeWithText("Done", useUnmergedTree = true).let { done ->
                if (runCatching { done.assertExists() }.isSuccess) done.performClick() else onNodeWithText("Close").performClick()
            }
            waitForIdle()

            // Search: Pages switches to page search.
            click("search.pages", "search", "Search: Pages")
            onNodeWithTag(SearchTestTags.FIELD).assertIsFocused().performKeyInput { pressKey(Key.Escape) }
            waitForIdle()

            // Sync: Show details: this local workspace says it is not connected to a server.
            click("sync.details", "sync", "Sync: Show details")
            onNodeWithText("This device is not connected to a sync server", substring = true).assertExists()
            onNodeWithText("Done").performClick()
            waitForIdle()

            // Settings: Open.
            click("settings.open", "settings", "Settings: Open")
            assertTrue(settingsController.isOpen)
            runOnIdle { settingsController.close() }

            // Sidebar: Collapse, then Sidebar: Expand.
            assertTrue(session.settings.railExpanded.value)
            click("sidebar.collapse", "collapse", "Sidebar: Collapse")
            awaitTrue { !session.settings.railExpanded.value }
            click("sidebar.expand", "expand", "Sidebar: Expand")
            awaitTrue { session.settings.railExpanded.value }

            // Type: Show all types opens the overview; Type: New creates a type and opens its screen.
            click("type.all", "types", "Type: Show all types")
            assertEquals(ContentDestination.TypesOverview, navigation.destination)
            val typesBefore = fixture.registry().allTypes.count { !it.deleted }
            click("type.new", "type new", "Type: New")
            awaitTrue { navigation.destination is ContentDestination.Type }
            assertIs<ContentDestination.Type>(navigation.destination)
            fixture.awaitStore { fixture.registry().allTypes.count { !it.deleted } == typesBefore + 1 }
            assertNotNull(navigation.destination)
            assertFalse(settingsController.isOpen)
        }
    }
}
