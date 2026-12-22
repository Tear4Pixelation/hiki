package io.hiki.app.shell

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runDesktopComposeUiTest
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.sidebar.InMemorySidebarLocalSettings
import io.hiki.app.sidebar.PageId
import io.hiki.app.sidebar.PlainSidebarIdentity
import io.hiki.app.sidebar.SidebarMetrics
import io.hiki.app.sidebar.SidebarNode
import io.hiki.app.theme.HikiTheme
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Roadmap bug "Long Workspace Switch Time when Offline" (2026-12-01): while the next workspace's database opens, the
 * real shell stays (the rail at this device's width with the target workspace's button, the content pane), with the
 * target's cached sidebar or placeholder rows, never a blank window; a loading indicator only after a while.
 */
@OptIn(ExperimentalTestApi::class)
class OpeningShellTest {
    private fun DesktopComposeUiTest.openingShell(railExpanded: Boolean, cachedTree: List<SidebarNode>?, railWidthDp: Float = SidebarMetrics.DefaultRailWidthDp) {
        mainClock.autoAdvance = false
        setContent {
            HikiTheme(darkTheme = true) {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    val settings = InMemorySidebarLocalSettings(initialRailExpanded = railExpanded, initialRailWidthDp = railWidthDp)
                    OpeningShell(settings, PlainSidebarIdentity("Team wiki"), cachedTree?.let { WorkspaceSidebarCache.Entry(it, emptyList(), emptyList(), it.firstOrNull()?.id) })
                }
            }
        }
        mainClock.advanceTimeByFrame()
    }

    @Test
    fun theCachedSidebarShowsInTheShellAndTheIndicatorOnlyAfterAWhile() = runDesktopComposeUiTest(width = 1280, height = 800) {
        openingShell(railExpanded = true, cachedTree = listOf(SidebarNode(PageId("roadmap"), "Roadmap", null), SidebarNode(PageId("notes"), "Meeting notes", null)), railWidthDp = 320f)
        onNodeWithText("Team wiki").assertIsDisplayed()
        // The cached open page: its row (selected) and its title in the top bar.
        assertTrue(onAllNodesWithText("Roadmap").fetchSemanticsNodes().size >= 2)
        onNodeWithText("Meeting notes").assertIsDisplayed()
        assertEquals(0, onAllNodesWithTag("sidebar-skeleton-row", useUnmergedTree = true).fetchSemanticsNodes().size)
        val pane = onNodeWithTag(ContentPaneTestTag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue(abs(pane.left - 320f) <= 1f, "the pane starts at the rail's width: ${pane.left}")
        onNodeWithTag("opening-indicator", useUnmergedTree = true).assertDoesNotExist()
        mainClock.advanceTimeBy(700)
        onNodeWithTag("opening-indicator", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun withoutACachedSidebarPlaceholderRowsShow() = runDesktopComposeUiTest(width = 1280, height = 800) {
        openingShell(railExpanded = true, cachedTree = null)
        onNodeWithText("Team wiki").assertIsDisplayed()
        assertTrue(onAllNodesWithTag("sidebar-skeleton-row", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
    }

    @Test
    fun aCollapsedRailStaysCollapsed() = runDesktopComposeUiTest(width = 1280, height = 800) {
        openingShell(railExpanded = false, cachedTree = null)
        val pane = onNodeWithTag(ContentPaneTestTag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue(abs(pane.left - SidebarMetrics.CollapsedRailWidth.value) <= 1f, "the pane starts at the collapsed rail: ${pane.left}")
    }
}
