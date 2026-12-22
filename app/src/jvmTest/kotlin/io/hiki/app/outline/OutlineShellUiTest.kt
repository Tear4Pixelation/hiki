package io.hiki.app.outline

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.commands.CommandPaletteTestTags
import io.hiki.app.shell.AppShell
import io.hiki.app.shell.ShellShortcut
import io.hiki.app.shell.ShellShortcuts
import io.hiki.app.sidebar.PageId
import io.hiki.app.theme.HikiTheme
import io.hiki.app.types.TypesFixture
import io.hiki.core.model.BlockId
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import kotlinx.coroutines.runBlocking
import kotlin.test.Test

/** The outline in the app's shell over a real local session: "Page: Outline" and Ctrl+Shift+O open the menu (docs/ui-outline.md). */
@OptIn(ExperimentalTestApi::class)
class OutlineShellUiTest {
    private val shortcuts = ShellShortcuts()

    @Test
    fun pageOutlineFromThePaletteLeavesTheFocusInTheMenusSearch() = TypesFixture().open().use { fixture ->
        runBlocking {
            // Two headings on the Hobbit page, after its blocks.
            val last = fixture.store.loadBlocks(fixture.hobbit).maxOfOrNull { it.position }
            val first = FractionalIndex.between(last, null)
            val second = FractionalIndex.between(first, null)
            fixture.store.writer.submit(
                listOf(
                    Change.BlockCreate(BlockId.generate(), fixture.hobbit, first, "# Plot"),
                    Change.BlockCreate(BlockId.generate(), fixture.hobbit, second, "## Characters"),
                ),
            )
            fixture.store.awaitIdle()
        }
        runComposeUiTest {
            val session = fixture.session
            val hobbit = PageId(fixture.hobbit.value)
            session.controller.open(hobbit)
            setContent {
                HikiTheme(darkTheme = false) {
                    Box(Modifier.size(1280.dp, 800.dp).onPreviewKeyEvent(shortcuts::dispatch)) {
                        AppShell(
                            store = session.pageTree,
                            settings = session.settings,
                            actions = session.controller,
                            workspaceName = "My workspace",
                            shortcuts = shortcuts,
                            sync = session.sync,
                            editing = session.editing,
                            search = session.search,
                            searchSettings = session.searchSettings,
                        )
                    }
                }
            }
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag(OutlineTestTags.BUTTON).fetchSemanticsNodes().isNotEmpty() }

            runOnIdle { shortcuts.dispatch(ShellShortcut.CommandPalette) }
            waitForIdle()
            onNodeWithTag(CommandPaletteTestTags.FIELD).performTextInput("outline")
            waitForIdle()
            onNodeWithTag(CommandPaletteTestTags.command("page.outline")).performClick()
            waitForIdle()
            onNodeWithTag(CommandPaletteTestTags.FIELD).assertDoesNotExist()
            onNodeWithTag(OutlineTestTags.MENU).assertExists()
            onNodeWithTag(OutlineTestTags.SEARCH).assertIsFocused()

            // Ctrl+Shift+O closes it again, and opens it with the focus in the search field.
            runOnIdle { shortcuts.dispatch(ShellShortcut.Outline) }
            waitForIdle()
            onNodeWithTag(OutlineTestTags.MENU).assertDoesNotExist()
            runOnIdle { shortcuts.dispatch(ShellShortcut.Outline) }
            waitForIdle()
            onNodeWithTag(OutlineTestTags.SEARCH).assertIsFocused()
        }
    }
}
