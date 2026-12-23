package io.hiki.app.editor

import androidx.compose.runtime.remember
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.graphics.toAwtImage
import io.hiki.app.HikiApp
import io.hiki.app.data.HikiSession
import io.hiki.app.SessionState
import io.hiki.app.sidebar.PlainSidebarIdentity
import io.hiki.app.shell.PHONE_PAGE_MENU_TAG
import io.hiki.app.shell.ShellShortcuts
import io.hiki.app.iterations.WithFakeIterations
import io.hiki.app.data.InMemoryKeyValueStorage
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
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertNotNull

/** The app on a phone (393 × 852) and a tablet (820 × 1180): the docked bar, its menus and the phone's ⋮. In build/docked-bar/. */
@OptIn(ExperimentalTestApi::class)
class DockedFormattingBarScreenshotTest {
    private val directory: File = Files.createTempDirectory("hiki-docked-bar-shots-test").toFile()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val sessions = mutableListOf<HikiSession>()
    private val outputDirectory = File("build/docked-bar").also { it.mkdirs() }

    @AfterTest
    fun tearDown() {
        runBlocking { sessions.forEach { runCatching { it.close() } } }
        scope.cancel()
        directory.deleteRecursively()
    }

    private fun DesktopComposeUiTest.settle() = repeat(4) {
        Thread.sleep(100)
        waitForIdle()
        mainClock.advanceTimeBy(500)
    }

    private fun DesktopComposeUiTest.tap(tag: String) {
        onNodeWithTag(tag).performTouchInput { click(center) }
        settle()
    }

    private fun DesktopComposeUiTest.shoot(name: String) {
        settle()
        ImageIO.write(onAllNodes(isRoot())[0].captureToImage().toAwtImage(), "png", File(outputDirectory, "$name.png"))
    }

    private fun DesktopComposeUiTest.showApp(name: String): PageEditorState {
        val session = runBlocking {
            val session = HikiSession.open(openDesktopStore(directory, "$name.db"), InMemoryKeyValueStorage(), scope).also(sessions::add)
            val pageId = assertNotNull(session.pageTree.createPage(null))
            session.pageTree.rename(pageId, "Weekend at the cabin")
            val texts = listOf("Things to sort out before we leave on Friday.", "- Book the ferry", "- Pack", "  - Rain jackets", "- Ask Mira about the keys")
            val positions = FractionalIndex.nBetween(null, null, texts.size)
            session.store.writer.submit(texts.mapIndexed { index, text -> Change.BlockCreate(BlockId.generate(), PageId(pageId.value), positions[index], text) })
            session.controller.open(pageId)
            session
        }
        setContent { WithFakeIterations { HikiApp(SessionState.Ready(session), remember { ShellShortcuts() }, sidebarIdentity = PlainSidebarIdentity("Team wiki")) } }
        waitUntil(timeoutMillis = 10_000) { session.editing.current?.blocks?.size == 5 }
        settle()
        onAllNodes(isRoot())[0].performTouchInput { click(androidx.compose.ui.geometry.Offset(width / 2f, height * 0.7f)) }
        settle()
        return assertNotNull(session.editing.current)
    }

    @Test
    fun phone() = runDesktopComposeUiTest(width = 393, height = 852) {
        val editor = showApp("phone")
        runOnIdle { editor.activate(editor.blocks[3].id, CaretPlacement.AtOffset(4, 8)) }
        shoot("phone-1-first-page")
        tap(DOCKED_NEXT_TAG)
        shoot("phone-2-second-page")
        tap(DOCKED_INDENT_TAG)
        shoot("phone-3-indent-menu")
        onAllNodes(isRoot())[0].performTouchInput { click(androidx.compose.ui.geometry.Offset(width / 2f, height * 0.3f)) }
        settle()
        tap(DOCKED_INSERT_TAG)
        shoot("phone-4-insert")
        onNodeWithTag(INSERT_MENU_SCRIM_TAG).performTouchInput { click(androidx.compose.ui.geometry.Offset(20f, 20f)) }
        settle()
        tap(PHONE_PAGE_MENU_TAG)
        shoot("phone-5-page-menu")
    }

    @Test
    fun tablet() = runDesktopComposeUiTest(width = 1180, height = 820) {
        val editor = showApp("tablet")
        runOnIdle { editor.activate(editor.blocks[3].id, CaretPlacement.AtOffset(4, 8)) }
        shoot("tablet-1-bar")
        if (onAllNodesWithTag(DOCKED_INSERT_TAG).fetchSemanticsNodes().isNotEmpty()) tap(DOCKED_INSERT_TAG)
        shoot("tablet-2-insert")
    }
}
