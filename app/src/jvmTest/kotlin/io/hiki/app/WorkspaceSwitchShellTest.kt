package io.hiki.app

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runDesktopComposeUiTest
import io.hiki.app.data.HikiSession
import io.hiki.app.data.InMemoryKeyValueStorage
import io.hiki.app.shell.ShellShortcuts
import io.hiki.app.shell.WorkspaceSwitchMotion
import io.hiki.app.sidebar.PlainSidebarIdentity
import io.hiki.storage.openDesktopStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Roadmap bug "Long Workspace Switch Time when Offline" and the user's request of 2026-12-01: a workspace switch never
 * blanks the window. The old workspace's rows and page leave, the shell (rail, workspace button, content pane) stays
 * composed in every frame while the next workspace opens, and the next workspace's sidebar and page come in.
 */
@OptIn(ExperimentalTestApi::class)
class WorkspaceSwitchShellTest {
    private val directory = Files.createTempDirectory("hiki-switch-shell-test").toFile()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun tearDown() {
        scope.cancel()
        directory.deleteRecursively()
    }

    private fun session(name: String, pageTitle: String): HikiSession = runBlocking {
        val session = HikiSession.open(openDesktopStore(directory, name), InMemoryKeyValueStorage(), scope)
        session.pageTree.rename(assertNotNull(session.pageTree.createPage(null)), pageTitle)
        session
    }

    @Test
    fun theShellStaysComposedThroughoutASwitch() = runDesktopComposeUiTest(width = 1280, height = 800) {
        val alpha = session("alpha.db", "Alpha plans")
        val beta = session("beta.db", "Beta plans")
        var state by mutableStateOf<SessionState>(SessionState.Ready(alpha))
        var switching by mutableStateOf(false)
        val motion = WorkspaceSwitchMotion()
        setContent {
            val shortcuts = remember { ShellShortcuts() }
            HikiApp(state, shortcuts, sidebarIdentity = PlainSidebarIdentity("Team wiki"), switchMotion = motion)
            // As the platforms do: the exit before closing, the entry while the next workspace opens.
            LaunchedEffect(switching) {
                if (switching) {
                    motion.exit()
                    state = SessionState.Opening
                    launch { motion.enter() }
                }
            }
        }
        waitForIdle()
        onNodeWithText("Alpha plans").assertIsDisplayed()
        // What both workspaces have stays put through the switch (user, 2026-12-01): the Types and Files rows, the Pages header and
        // the top bar's sync button, never leaving, re-entering or moving.
        val fixed = listOf("types-sidebar-header", io.hiki.app.files.FileTestTags.SIDEBAR_HEADER, "sync-status-button")
        fun boundsOf(tag: String) = onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().singleOrNull()?.boundsInRoot
        fun pagesHeader() = onAllNodesWithText("Pages").fetchSemanticsNodes().singleOrNull()?.boundsInRoot
        val before = fixed.associateWith { tag -> assertNotNull(boundsOf(tag), tag) }
        val pagesBefore = assertNotNull(pagesHeader(), "Pages header")
        fun assertFixedInPlace(frame: String) {
            for ((tag, bounds) in before) assertEquals(bounds, boundsOf(tag), "$tag stays in place ($frame)")
            assertEquals(pagesBefore, pagesHeader(), "the Pages header stays in place ($frame)")
        }

        mainClock.autoAdvance = false
        switching = true
        // Every frame of the exit and of the opening: the shell is there (the workspace button and the content pane).
        repeat(40) {
            mainClock.advanceTimeByFrame()
            assertTrue(onAllNodesWithText("Team wiki").fetchSemanticsNodes().isNotEmpty(), "the workspace button stays (frame $it)")
            assertTrue(onAllNodesWithTag("content-pane", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty(), "the content pane stays (frame $it)")
            assertFixedInPlace("closing, frame $it")
        }
        onNodeWithTag("opening-shell").assertExists()

        state = SessionState.Ready(beta)
        repeat(40) {
            mainClock.advanceTimeByFrame()
            assertTrue(onAllNodesWithText("Team wiki").fetchSemanticsNodes().isNotEmpty(), "the workspace button stays (frame $it)")
            assertFixedInPlace("opened, frame $it")
        }
        mainClock.autoAdvance = true
        waitForIdle()
        onNodeWithTag("opening-shell").assertDoesNotExist()
        onNodeWithText("Beta plans").assertIsDisplayed()
        runBlocking {
            alpha.close()
            beta.close()
        }
    }
}
