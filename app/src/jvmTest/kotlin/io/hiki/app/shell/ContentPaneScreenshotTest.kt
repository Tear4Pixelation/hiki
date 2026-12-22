package io.hiki.app.shell

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import io.hiki.app.data.toSidebar
import io.hiki.app.databases.DatabasesFixture
import io.hiki.app.editor.HikiEditorStore
import io.hiki.app.editor.PageEditing
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.sidebar.InMemoryPageTreeStore
import io.hiki.app.sidebar.InMemorySidebarLocalSettings
import io.hiki.app.sidebar.PageId
import io.hiki.app.sidebar.SidebarController
import io.hiki.app.sidebar.SidebarNode
import io.hiki.app.theme.HikiTheme
import io.hiki.app.ui.TrackInputModality
import io.hiki.core.operations.UndoManager
import kotlinx.coroutines.runBlocking
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The shell with its content pane (ui-sidebar.md "Content pane (requested 2026-11-17)") rendered headlessly in light
 * and dark, desktop (1280 × 800), medium (720 × 800) and phone (412 × 915), into build/content-pane-screenshots/ for
 * review: a text page, a database page, the search overlay and the collapsed rail. Not a pixel comparison: it checks
 * that every image was written. Each scene is closed by its test runner; images are converted and dropped at once.
 */
@OptIn(ExperimentalTestApi::class)
class ContentPaneScreenshotTest {
    private val outputDirectory = File("build/content-pane-screenshots").apply { mkdirs() }

    private enum class Size(val width: Int, val height: Int) { Desktop(1280, 800), Medium(720, 800), Phone(412, 915) }

    private fun themeName(dark: Boolean) = if (dark) "dark" else "light"

    private fun DesktopComposeUiTest.save(name: String) {
        waitForIdle()
        val file = File(outputDirectory, "$name.png")
        ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", file)
        assertTrue(file.length() > 0)
    }

    /** Renders the fixture's host page in the shell, waits for [waitForText], then [afterLoad] and saves. */
    private fun render(
        name: String,
        fixture: DatabasesFixture,
        size: Size,
        dark: Boolean,
        railExpanded: Boolean = true,
        waitForText: String,
        afterLoad: DesktopComposeUiTest.(ShellShortcuts) -> Unit = {},
    ) = runDesktopComposeUiTest(width = size.width, height = size.height) {
        val editing = PageEditing(
            HikiEditorStore(fixture.store), UndoManager(), fixture.sessionScope,
            pageTitle = { id -> runBlocking { fixture.store.stateView.page(id)?.title } },
            databaseBackend = fixture.backend,
        )
        val hostId = fixture.hostPageId.toSidebar()
        val tree = listOf(
            SidebarNode(PageId("inbox"), "Inbox", "inbox"),
            SidebarNode(PageId("school"), "School", "school", children = listOf(SidebarNode(hostId, "Grades", "grading"))),
            SidebarNode(PageId("handbook"), "Team handbook", "auto_stories"),
        )
        val shortcuts = ShellShortcuts()
        setContent {
            HikiTheme(darkTheme = dark) {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    TrackInputModality {
                        val store = remember { InMemoryPageTreeStore(tree, initialPinnedPageIds = listOf(PageId("handbook"))) }
                        val settings = remember { InMemorySidebarLocalSettings(initialExpandedPageIds = setOf(PageId("school")), initialRailExpanded = railExpanded) }
                        val controller = remember { SidebarController(store, settings, hostId, fixture.sessionScope) }
                        AppShell(store, settings, controller, workspaceName = "Acme wiki", shortcuts = shortcuts, editing = editing)
                    }
                }
            }
        }
        waitUntil(timeoutMillis = 10_000) { onAllNodesWithText(waitForText, substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        // The database's queries and images settle.
        repeat(5) {
            Thread.sleep(100)
            waitForIdle()
        }
        afterLoad(shortcuts)
        save(name)
        runBlocking {
            editing.flush()
            editing.cancelAll()
        }
    }

    private fun eachVariant(block: (size: Size, dark: Boolean) -> Unit) {
        for (dark in listOf(false, true)) for (size in Size.entries) block(size, dark)
    }

    @Test
    fun textPage() = DatabasesFixture(withBlock = false).open().use { fixture ->
        eachVariant { size, dark ->
            render("page-${size.name.lowercase()}-${themeName(dark)}", fixture, size, dark, waitForText = "Grades of this school year.")
        }
    }

    @Test
    fun databasePage() = DatabasesFixture().open().use { fixture ->
        eachVariant { size, dark ->
            render("database-${size.name.lowercase()}-${themeName(dark)}", fixture, size, dark, waitForText = "Notes below the database.")
        }
    }

    @Test
    fun searchOverlay() = DatabasesFixture(withBlock = false).open().use { fixture ->
        eachVariant { size, dark ->
            render("search-${size.name.lowercase()}-${themeName(dark)}", fixture, size, dark, waitForText = "Grades of this school year.") { shortcuts ->
                runOnIdle { shortcuts.dispatch(ShellShortcut.Search) }
                repeat(3) {
                    Thread.sleep(100)
                    waitForIdle()
                }
            }
        }
    }

    /** The command palette (Ctrl+/): every command, then filtered by "trash". */
    @Test
    fun commandPalette() = DatabasesFixture(withBlock = false).open().use { fixture ->
        for (dark in listOf(false, true)) for (size in listOf(Size.Desktop, Size.Phone)) for (query in listOf("", "trash")) {
            val name = "palette${if (query.isEmpty()) "" else "-$query"}-${size.name.lowercase()}-${themeName(dark)}"
            render(name, fixture, size, dark, waitForText = "Grades of this school year.") { shortcuts ->
                runOnIdle { shortcuts.dispatch(ShellShortcut.CommandPalette) }
                if (query.isNotEmpty()) onNodeWithTag(io.hiki.app.commands.CommandPaletteTestTags.FIELD).performTextInput(query)
                repeat(3) {
                    Thread.sleep(100)
                    waitForIdle()
                }
            }
        }
    }

    @Test
    fun collapsedRail() = DatabasesFixture().open().use { fixture ->
        for (dark in listOf(false, true)) for (size in listOf(Size.Desktop, Size.Medium)) {
            render("collapsed-${size.name.lowercase()}-${themeName(dark)}", fixture, size, dark, railExpanded = false, waitForText = "Notes below the database.")
        }
    }
}
