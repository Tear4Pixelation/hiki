package io.hiki.app.iterations

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.runDesktopComposeUiTest
import io.hiki.app.theme.HikiTheme
import io.hiki.core.iterations.IterationDiff
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Review screenshots of a canvas page's old iteration and comparison on the canvas (docs/ui-iterations.md §5.1) in
 * build/iterations-screenshots/canvas-*: light and dark, desktop (1280 × 800) and phone (412 × 915).
 */
@OptIn(ExperimentalTestApi::class)
class IterationCanvasScreenshotTest {
    private val scenes = IterationCanvasTest()
    private val outputDirectory = File("build/iterations-screenshots").apply { mkdirs() }

    @AfterTest
    fun tearDown() = scenes.tearDown()

    private fun DesktopComposeUiTest.save(name: String) {
        repeat(5) {
            Thread.sleep(100)
            waitForIdle()
        }
        val file = File(outputDirectory, "$name.png")
        ImageIO.write(onAllNodes(isRoot())[0].captureToImage().toAwtImage(), "png", file)
        assertTrue(file.length() > 0)
    }

    @Test
    fun oldViewAndComparison() {
        val (then, now) = scenes.sides()
        val comparison = canvasComparison(then.pageId, IterationDiff.diff(then, now))
        val oldView = CanvasComparison(snapshotBlocks(then.pageId, then.blocks), emptyMap())
        for (dark in listOf(false, true)) for ((size, width, height) in listOf(Triple("desktop", 1280, 800), Triple("phone", 412, 915))) {
            val theme = if (dark) "dark" else "light"
            runDesktopComposeUiTest(width = width, height = height) {
                setContent { HikiTheme(darkTheme = dark) { scenes.Comparison(comparison, touch = size == "phone") {} } }
                waitUntil(timeoutMillis = 10_000) { onAllNodesWithTag(IterationsTestTags.CARD_MARK).fetchSemanticsNodes().isNotEmpty() }
                save("canvas-compare-$size-$theme")
            }
            runDesktopComposeUiTest(width = width, height = height) {
                setContent { HikiTheme(darkTheme = dark) { scenes.Comparison(oldView, touch = size == "phone") {} } }
                waitUntil(timeoutMillis = 10_000) { onAllNodesWithTag("canvas-screen").fetchSemanticsNodes().isNotEmpty() }
                save("canvas-old-view-$size-$theme")
            }
        }
    }
}
