package io.hiki.app.canvas

import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.runComposeUiTest
import io.hiki.app.comments.ShellComments
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.Test

/**
 * Review screenshots of the canvas (mockups/canvas.html), light and dark, desktop and phone, into
 * build/canvas-screenshots/: the plane at Full with a selection, its item toolbar and comment pins; Compact and
 * Overview; the comments panel; a card being edited; the phone with its toolbar and a thread sheet.
 */
@OptIn(ExperimentalTestApi::class)
class CanvasScreenshotTest {
    private val fixture = CanvasFixture("canvas-shots")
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

    private fun ComposeUiTest.open(dark: Boolean, width: Int = 1000, height: Int = 740, shell: ShellComments = ShellComments()) {
        fixture.seedComments()
        val editor = fixture.open()
        showCanvas(fixture, editor, dark = dark, width = width, height = height, shell = shell, onCanvas = { canvas = it })
        waitUntil(timeoutMillis = 5_000) { ::canvas.isInitialized && canvas.loaded && canvas.scene.items.size == 7 }
        waitForIdle()
    }

    private fun ComposeUiTest.zoomTo(zoom: Float) {
        runOnIdle {
            val bounds = canvas.contentBounds!!
            canvas.camera.zoomTo(zoom)
            canvas.camera.centreOn(bounds.centerX, bounds.centerY, 1000, 740)
        }
        waitForIdle()
    }

    private fun suffix(dark: Boolean) = if (dark) "dark" else "light"

    private fun ComposeUiTest.desktop(dark: Boolean) {
        open(dark)
        runOnIdle {
            canvas.camera.zoomTo(0.8f)
            canvas.camera.panX = 40f
            canvas.camera.panY = 60f
            canvas.selection = setOf(fixture.idea)
        }
        capture("canvas-desktop-${suffix(dark)}")
        zoomTo(0.45f)
        capture("canvas-compact-${suffix(dark)}")
        zoomTo(0.18f)
        capture("canvas-overview-${suffix(dark)}")
    }

    @Test
    fun desktopLight() = runComposeUiTest { desktop(dark = false) }

    @Test
    fun desktopDark() = runComposeUiTest { desktop(dark = true) }

    private fun ComposeUiTest.panel(dark: Boolean) {
        val shell = ShellComments()
        open(dark, shell = shell)
        runOnIdle {
            canvas.camera.zoomTo(0.7f)
            canvas.camera.panX = 24f
            canvas.camera.panY = 60f
            shell.panelOpen = true
        }
        capture("canvas-comments-panel-${suffix(dark)}")
    }

    @Test
    fun panelLight() = runComposeUiTest { panel(dark = false) }

    @Test
    fun panelDark() = runComposeUiTest { panel(dark = true) }

    private fun ComposeUiTest.editing(dark: Boolean) {
        open(dark)
        runOnIdle {
            canvas.camera.zoomTo(1f)
            canvas.camera.panX = -560f
            canvas.camera.panY = 80f
            canvas.selection = setOf(fixture.idea)
            canvas.editingItemId = fixture.idea
        }
        capture("canvas-editing-${suffix(dark)}")
    }

    @Test
    fun editingLight() = runComposeUiTest { editing(dark = false) }

    @Test
    fun editingDark() = runComposeUiTest { editing(dark = true) }

    private fun ComposeUiTest.phone(dark: Boolean) {
        val shell = ShellComments()
        open(dark, width = 400, height = 740, shell = shell)
        runOnIdle {
            canvas.camera.zoomTo(0.6f)
            canvas.camera.panX = 12f
            canvas.camera.panY = 80f
            canvas.selection = setOf(fixture.interview)
        }
        capture("canvas-phone-${suffix(dark)}")
        runOnIdle { shell.panelOpen = true }
        capture("canvas-phone-comments-${suffix(dark)}")
    }

    @Test
    fun phoneLight() = runComposeUiTest { phone(dark = false) }

    @Test
    fun phoneDark() = runComposeUiTest { phone(dark = true) }
}
