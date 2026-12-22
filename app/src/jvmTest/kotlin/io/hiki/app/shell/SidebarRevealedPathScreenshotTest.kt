package io.hiki.app.shell

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.runDesktopComposeUiTest
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.sidebar.InMemoryPageTreeStore
import io.hiki.app.sidebar.InMemorySidebarLocalSettings
import io.hiki.app.sidebar.PageId
import io.hiki.app.sidebar.SidebarController
import io.hiki.app.theme.HikiTheme
import io.hiki.app.ui.TrackInputModality
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The sidebar's revealed path (roadmap "Dont Force Expand on Subpage Open") rendered headlessly in light and dark into
 * build/sidebar-screenshots/ for review: a page two levels deep inside collapsed ancestors, and the same page with
 * "Roadmap" expanded but "Editor" collapsed. Not a pixel comparison: it checks that every image was written.
 */
@OptIn(ExperimentalTestApi::class)
class SidebarRevealedPathScreenshotTest {
    private val outputDirectory = File("build/sidebar-screenshots").apply { mkdirs() }

    private fun render(name: String, dark: Boolean, expandedPageIds: Set<PageId>) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            runDesktopComposeUiTest(width = 1000, height = 640) {
                setContent {
                    HikiTheme(darkTheme = dark) {
                        CompositionLocalProvider(LocalReducedMotion provides true) {
                            TrackInputModality {
                                val store = remember { InMemoryPageTreeStore(revealedPathTree()) }
                                val settings = remember { InMemorySidebarLocalSettings(initialExpandedPageIds = expandedPageIds) }
                                val controller = remember { SidebarController(store, settings, PageId("formulas"), scope) }
                                AppShell(store, settings, controller, workspaceName = "Acme wiki", shortcuts = remember { ShellShortcuts() })
                            }
                        }
                    }
                }
                waitForIdle()
                val file = File(outputDirectory, "$name-${if (dark) "dark" else "light"}.png")
                ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", file)
                assertTrue(file.length() > 0)
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun revealedPath() {
        for (dark in listOf(false, true)) {
            render("revealed-path-collapsed", dark, expandedPageIds = emptySet())
            render("revealed-path-parent-expanded", dark, expandedPageIds = setOf(PageId("roadmap")))
        }
    }
}
