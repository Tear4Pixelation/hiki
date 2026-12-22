package io.hiki.app.canvas

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.runComposeUiTest
import io.hiki.core.canvas.ConnectorEnd
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.Test

/**
 * Review screenshots of C2 and the C1 gaps (docs/canvas.md §6.3, §6.4, §4.2) into build/canvas-screenshots/, light and
 * dark, desktop and phone: arrows with a selected arrow's toolbar and end handles, drawing an arrow from a side handle,
 * the selection toolbar's group and align, and the formatting bar over an edited card.
 */
@OptIn(ExperimentalTestApi::class)
class CanvasC2ScreenshotTest {
    private val fixture = CanvasFixture("canvas-c2-shots")
    private val outputDirectory = File("build/canvas-screenshots").apply { mkdirs() }
    private lateinit var canvas: CanvasState

    @AfterTest
    fun cleanUp() = fixture.close()

    private fun ComposeUiTest.capture(name: String) {
        waitForIdle()
        Thread.sleep(200)
        waitForIdle()
        ImageIO.write(onAllNodes(isRoot()).onFirst().captureToImage().toAwtImage(), "png", File(outputDirectory, "$name.png"))
    }

    private fun ComposeUiTest.open(dark: Boolean, width: Int = 1000, height: Int = 740) {
        val editor = fixture.open(withArrows = true)
        showCanvas(fixture, editor, dark = dark, width = width, height = height, onCanvas = { canvas = it })
        waitUntil(timeoutMillis = 5_000) { ::canvas.isInitialized && canvas.loaded && canvas.scene.items.size == 9 }
        waitForIdle()
    }

    private fun ComposeUiTest.place(zoom: Float, panX: Float, panY: Float) {
        runOnIdle {
            canvas.camera.zoomTo(zoom)
            canvas.camera.panX = panX
            canvas.camera.panY = panY
        }
        waitForIdle()
    }

    private fun suffix(dark: Boolean) = if (dark) "dark" else "light"

    private fun ComposeUiTest.arrows(dark: Boolean) {
        open(dark)
        place(0.8f, 40f, 90f)
        runOnIdle { canvas.selection = setOf(fixture.arrow) }
        capture("canvas-arrows-desktop-${suffix(dark)}")
        // Drawing a new arrow from the amber card's right handle toward the page card.
        runOnIdle {
            canvas.selection = setOf(fixture.amber)
            val target = canvas.rects.getValue(fixture.pageCard)
            canvas.arrowDraft = CanvasArrowDraft(ConnectorEnd.OnItem(fixture.amber), target.centerX, target.bottom + 40, null)
        }
        capture("canvas-arrow-draw-desktop-${suffix(dark)}")
        // Two items: the selection toolbar with Align and Group.
        runOnIdle {
            canvas.arrowDraft = null
            canvas.selection = setOf(fixture.amber, fixture.idea)
        }
        capture("canvas-group-align-desktop-${suffix(dark)}")
    }

    @Test
    fun arrowsLight() = runComposeUiTest { arrows(dark = false) }

    @Test
    fun arrowsDark() = runComposeUiTest { arrows(dark = true) }

    private fun ComposeUiTest.cardTools(dark: Boolean) {
        open(dark)
        place(1f, -560f, 40f)
        val rect = canvas.rects.getValue(fixture.amber)
        val card = Offset(canvas.camera.screenX(rect.centerX), canvas.camera.screenY(rect.centerY))
        onNodeWithTag("canvas-screen").performMouseInput { doubleClick(card) }
        waitUntil(timeoutMillis = 5_000) { canvas.editor.activeBlockId == fixture.amber }
        runOnIdle { canvas.editor.selectInActiveBlock(fixture.amber, 0, 7) }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(androidx.compose.ui.test.hasTestTag(CANVAS_FORMATTING_BAR_TAG)).fetchSemanticsNodes().isNotEmpty() }
        capture("canvas-card-formatting-bar-${suffix(dark)}")
    }

    @Test
    fun cardToolsLight() = runComposeUiTest { cardTools(dark = false) }

    @Test
    fun cardToolsDark() = runComposeUiTest { cardTools(dark = true) }

    private fun ComposeUiTest.phone(dark: Boolean) {
        open(dark, width = 400, height = 740)
        place(0.45f, 8f, 120f)
        runOnIdle { canvas.selection = setOf(fixture.arrow) }
        capture("canvas-arrows-phone-${suffix(dark)}")
    }

    @Test
    fun phoneLight() = runComposeUiTest { phone(dark = false) }

    @Test
    fun phoneDark() = runComposeUiTest { phone(dark = true) }
}
