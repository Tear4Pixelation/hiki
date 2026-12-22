package io.hiki.app.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.unit.dp
import io.hiki.app.data.InMemoryKeyValueStorage
import io.hiki.app.data.PersistedSidebarLocalSettings
import io.hiki.app.data.SearchLocalSettings
import io.hiki.app.properties.StorePageProperties
import io.hiki.app.search.SearchTestTags
import io.hiki.app.shell.AppShell
import io.hiki.app.shell.ShellShortcuts
import io.hiki.app.sidebar.InMemoryPageTreeStore
import io.hiki.app.sidebar.SidebarController
import io.hiki.app.sidebar.SidebarNode
import io.hiki.app.theme.HikiTheme
import io.hiki.core.model.BlockId
import io.hiki.core.model.ElementId
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.operations.UndoManager
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.properties.planSetTags
import io.hiki.storage.SqliteHikiStore
import io.hiki.storage.openDesktopStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue
import io.hiki.app.sidebar.PageId as SidebarPageId

/**
 * Screenshots for visual review (light and dark) into build/tags-search-screenshots/: the `#tag` menu in the editor,
 * and search with hits plus "Create page" and with no hits plus "Create page". Only checks that the images were written.
 */
@OptIn(ExperimentalTestApi::class)
class TagsSearchScreenshotTest {
    private val outputDirectory = File("build/tags-search-screenshots").apply { mkdirs() }
    private val dataDirectories = ArrayList<File>()
    private val stores = ArrayList<SqliteHikiStore>()
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun cleanUp() {
        sessionScope.cancel()
        runBlocking { stores.forEach { runCatching { it.close() } } }
        dataDirectories.forEach { it.deleteRecursively() }
    }

    private fun ComposeUiTest.save(name: String) {
        waitForIdle()
        val file = File(outputDirectory, "$name.png")
        ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", file)
        assertTrue(file.length() > 0)
    }

    private fun themeName(dark: Boolean) = if (dark) "dark" else "light"

    @Test
    fun tagMenuLight() = tagMenu(dark = false)

    @Test
    fun tagMenuDark() = tagMenu(dark = true)

    private fun tagMenu(dark: Boolean) = runComposeUiTest {
        val pageId = PageId.generate()
        val editor = runBlocking {
            val directory = Files.createTempDirectory("hiki-tags-shot").toFile().also { dataDirectories += it }
            val store = (openDesktopStore(directory) as SqliteHikiStore).also { stores += it }
            val first = FractionalIndex.between(null, null)
            val others = List(3) { PageId.generate() }
            store.writer.submit(
                listOf(
                    Change.PageCreate(pageId, null, first, "Reading list"),
                    Change.BlockCreate(BlockId.generate(), pageId, first, "A long walk through Middle-earth, read aloud."),
                ) + others.mapIndexed { index, other -> Change.PageCreate(other, null, FractionalIndex.between(first, null), "Other $index") },
            )
            store.writer.submit(planSetTags(others[0], listOf("fantasy", "favourite", "travel"), emptyList()) { ElementId.generate() })
            store.writer.submit(planSetTags(others[1], listOf("fantasy", "family"), emptyList()) { ElementId.generate() })
            store.writer.submit(planSetTags(others[2], listOf("fantasy"), emptyList()) { ElementId.generate() })
            val editing = PageEditing(HikiEditorStore(store), UndoManager(), sessionScope, pageTitle = { "Reading list" }, propertiesBackend = StorePageProperties(store))
            editing.open(pageId).also { opened -> withTimeout(5_000) { while (opened.properties?.snapshot == null) delay(5) } }
        }
        setContent {
            HikiTheme(darkTheme = dark) {
                Box(Modifier.size(720.dp, 420.dp).background(MaterialTheme.colorScheme.surface)) {
                    PageEditor(
                        editor = editor,
                        pageTitle = { "Reading list" },
                        onOpenPage = {},
                        onHistoryShortcut = { false },
                        contentPadding = PaddingValues(24.dp),
                        linkablePages = emptyList(),
                        storedTitle = "Reading list",
                        modifier = Modifier.size(720.dp, 420.dp),
                        header = {},
                    )
                }
            }
        }
        onNodeWithText(editor.blocks.single().text).performClick()
        waitForIdle()
        runOnIdle { editor.activate(editor.blocks.single().id, CaretPlacement.AtOffset(editor.blocks.single().text.length)) }
        waitForIdle()
        onNode(isFocused() and hasSetTextAction()).performTextInput(" #fa")
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("fantasy")).fetchSemanticsNodes().isNotEmpty() }
        onNode(isFocused()).performKeyInput { pressKey(Key.DirectionDown) }
        save("tag-menu-${themeName(dark)}")
    }

    @Test
    fun searchLight() = search(dark = false)

    @Test
    fun searchDark() = search(dark = true)

    private fun search(dark: Boolean) = runComposeUiTest {
        val tree = listOf(
            SidebarNode(
                SidebarPageId("projects"), "Projects", iconKey = null,
                children = listOf(SidebarNode(SidebarPageId("trek"), "Trek planner", iconKey = null)),
            ),
            SidebarNode(SidebarPageId("inbox"), "Inbox", iconKey = null),
            SidebarNode(SidebarPageId("treks"), "Treks we did", iconKey = null),
        )
        val pageTree = InMemoryPageTreeStore(tree)
        val controller = SidebarController(pageTree, PersistedSidebarLocalSettings(InMemoryKeyValueStorage()), SidebarPageId("inbox"), sessionScope)
        val shortcuts = ShellShortcuts()
        setContent {
            HikiTheme(darkTheme = dark) {
                Box(Modifier.size(1000.dp, 560.dp).onPreviewKeyEvent(shortcuts::dispatch)) {
                    AppShell(
                        store = pageTree,
                        settings = PersistedSidebarLocalSettings(InMemoryKeyValueStorage()),
                        actions = controller,
                        workspaceName = "Test",
                        shortcuts = shortcuts,
                        searchSettings = SearchLocalSettings(InMemoryKeyValueStorage()),
                    )
                }
            }
        }
        waitForIdle()
        onNode(isFocused()).performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.K) } }
        waitForIdle()
        onNodeWithTag(SearchTestTags.FIELD).performTextInput("trek")
        waitForIdle()
        // The create row selected, to show its selected state.
        onNodeWithTag(SearchTestTags.FIELD).performKeyInput { pressKey(Key.DirectionUp) }
        save("search-hits-create-${themeName(dark)}")
        onNodeWithTag(SearchTestTags.FIELD).performTextReplacement("Garden ideas")
        save("search-no-hits-create-${themeName(dark)}")
    }
}
