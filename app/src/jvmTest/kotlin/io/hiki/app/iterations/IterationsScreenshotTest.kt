package io.hiki.app.iterations

import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import io.hiki.app.HikiApp
import io.hiki.app.SessionState
import io.hiki.app.data.HikiSession
import io.hiki.app.data.InMemoryKeyValueStorage
import io.hiki.app.settings.DevicePreferences
import io.hiki.app.settings.PreferenceKeys
import io.hiki.app.shell.ShellShortcuts
import io.hiki.app.sidebar.PlainSidebarIdentity
import io.hiki.core.iterations.IterationId
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import io.hiki.storage.openDesktopStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Review screenshots of Iterations (docs/ui-iterations.md; compare with Protiki/iterations/iterations.html) in
 * build/iterations-screenshots/: the panel (phone: the full-screen list), the Save dialog, an old iteration read-only,
 * the comparison and the Restore dialog, light and dark, desktop (1280 × 800; wide 1600 × 900 for the panel beside the
 * page) and phone (412 × 915). The data is the UI's TEMPORARY fake backend's demo history.
 */
@OptIn(ExperimentalTestApi::class)
class IterationsScreenshotTest {
    private val outputDirectory = File("build/iterations-screenshots").apply { mkdirs() }
    private val directory = File("build/test-tmp/iterations-shots-${System.nanoTime()}").apply { mkdirs() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val sessions = ArrayList<HikiSession>()

    private enum class Size(val width: Int, val height: Int) { Desktop(1280, 800), Wide(1600, 900), Phone(412, 915) }

    @AfterTest
    fun tearDown() {
        runBlocking { sessions.forEach { runCatching { it.close() } } }
        scope.cancel()
        directory.deleteRecursively()
    }

    private fun session(name: String): Pair<HikiSession, PageId> = runBlocking {
        val session = HikiSession.open(openDesktopStore(directory, "$name.db"), InMemoryKeyValueStorage(), scope)
        sessions.add(session)
        val pageId = assertNotNull(session.pageTree.createPage(null))
        session.pageTree.rename(pageId, "Onboarding plan")
        val texts = listOf(
            "# Welcome to the team",
            "Your first week starts with the laptop setup and accounts.",
            "Meet your buddy on Tuesday for a coffee and questions.",
            "## First week",
            "Read the handbook before Friday afternoon please.",
            "- Laptop and accounts on Monday",
            "- Team lunch on Wednesday",
            "Ask in the team channel when something is unclear.",
        )
        val corePage = PageId(pageId.value)
        val positions = FractionalIndex.nBetween(null, null, texts.size)
        session.store.writer.submit(texts.mapIndexed { index, text -> Change.BlockCreate(BlockId.generate(), corePage, positions[index], text) })
        session.controller.open(pageId)
        session to corePage
    }

    private fun render(name: String, size: Size, dark: Boolean, steps: DesktopComposeUiTest.(PageId) -> Unit) =
        runDesktopComposeUiTest(width = size.width, height = size.height) {
            val (session, pageId) = session("$name-${size.name}-$dark")
            val preferences = DevicePreferences(
                InMemoryKeyValueStorage(
                    mapOf(
                        PreferenceKeys.FONT_THEME to io.hiki.app.fonts.FontRegistry.CLASSIC,
                        PreferenceKeys.THEME to if (dark) "dark" else "light",
                        PreferenceKeys.MOTION to "reduced",
                    ),
                ),
            )
            setContent {
                WithFakeIterations {
                    HikiApp(SessionState.Ready(session), remember { ShellShortcuts() }, preferences = preferences, sidebarIdentity = PlainSidebarIdentity("Team wiki"))
                }
            }
            waitUntil(timeoutMillis = 10_000) {
                listOf(IterationsTestTags.TOP_BAR_BUTTON, io.hiki.app.shell.PHONE_PAGE_MENU_TAG).any { tag -> onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
            }
            steps(pageId)
            repeat(5) {
                Thread.sleep(100)
                waitForIdle()
            }
            val file = File(outputDirectory, "$name-${size.name.lowercase()}-${if (dark) "dark" else "light"}.png")
            // A dialog or tooltip is a second root; the first one's capture is the whole window with its popups.
            ImageIO.write(onAllNodes(isRoot())[0].captureToImage().toAwtImage(), "png", file)
            assertTrue(file.length() > 0)
            runBlocking { session.editing.flush() }
        }

    private fun DesktopComposeUiTest.waitForTag(tag: String) =
        waitUntil(timeoutMillis = 10_000) { onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }

    private fun outline(pageId: PageId) = IterationsTestTags.row(IterationId("demo-i2-${pageId.value}"))

    private fun DesktopComposeUiTest.openList(pageId: PageId) {
        if (onAllNodesWithTag(IterationsTestTags.TOP_BAR_BUTTON).fetchSemanticsNodes().isNotEmpty()) {
            onNodeWithTag(IterationsTestTags.TOP_BAR_BUTTON).performClick()
        } else {
            // Phones: in the top bar's ⋮.
            onNodeWithTag(io.hiki.app.shell.PHONE_PAGE_MENU_TAG).performClick()
            waitForIdle()
            onAllNodes(androidx.compose.ui.test.hasText("Iterations"))[0].performClick()
        }
        waitForTag(outline(pageId))
    }

    private fun DesktopComposeUiTest.openOutline(pageId: PageId) {
        openList(pageId)
        onNodeWithTag(outline(pageId)).performClick()
        waitForTag(IterationsTestTags.SNAPSHOT_VIEW)
    }

    private fun each(sizes: List<Size>, block: (Size, Boolean) -> Unit) {
        for (dark in listOf(false, true)) for (size in sizes) block(size, dark)
    }

    @Test
    fun panelAndList() = each(listOf(Size.Desktop, Size.Wide, Size.Phone)) { size, dark ->
        render("panel", size, dark) { pageId -> openList(pageId) }
    }

    @Test
    fun saveDialog() = each(listOf(Size.Desktop, Size.Phone)) { size, dark ->
        render("save", size, dark) { pageId ->
            openList(pageId)
            onNodeWithTag(IterationsTestTags.NOW_SAVE).performClick()
            waitForTag(IterationDialogTags.SAVE_FIELD)
            onNodeWithTag(IterationDialogTags.SAVE_FIELD).performTextInput("Ready for Mia's review")
        }
    }

    @Test
    fun oldIteration() = each(listOf(Size.Desktop, Size.Phone)) { size, dark ->
        render("old-view", size, dark) { pageId -> openOutline(pageId) }
    }

    @Test
    fun comparison() = each(listOf(Size.Desktop, Size.Wide, Size.Phone)) { size, dark ->
        render("compare", size, dark) { pageId ->
            openOutline(pageId)
            onNodeWithTag(IterationsTestTags.BANNER_CHANGES).performClick()
            waitForTag(IterationsTestTags.DIFF_SUMMARY)
        }
    }

    @Test
    fun restoreDialog() = each(listOf(Size.Desktop, Size.Phone)) { size, dark ->
        render("restore", size, dark) { pageId ->
            openOutline(pageId)
            onNodeWithTag(IterationsTestTags.BANNER_RESTORE).performClick()
            waitForTag(IterationDialogTags.RESTORE_CONFIRM)
        }
    }
}
