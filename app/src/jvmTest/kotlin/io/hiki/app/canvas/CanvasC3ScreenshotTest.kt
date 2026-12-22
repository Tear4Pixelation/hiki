package io.hiki.app.canvas

import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.theme.HikiTheme
import io.hiki.core.operations.Change
import kotlinx.coroutines.runBlocking
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.Test

/**
 * Review screenshots of C3 and the C2 follow-ups into build/canvas-screenshots/, light and dark: an embed card with its
 * source's live blocks (desktop, Compact, phone), arrows behind cards, an arrow to a deleted item with Reattach and the
 * elbow's bend handle, and a canvas as the embed source picker (pick mode).
 */
@OptIn(ExperimentalTestApi::class)
class CanvasC3ScreenshotTest {
    private val fixture = CanvasFixture("canvas-c3-shots")
    private val outputDirectory = File("build/canvas-screenshots").apply { mkdirs() }
    private lateinit var canvas: CanvasState

    @AfterTest
    fun cleanUp() = fixture.close()

    private fun ComposeUiTest.capture(name: String) {
        waitForIdle()
        Thread.sleep(300)
        waitForIdle()
        ImageIO.write(onAllNodes(isRoot()).onFirst().captureToImage().toAwtImage(), "png", File(outputDirectory, "$name.png"))
    }

    /** A dialog is a root of its own: the canvas under it and the dialog, drawn into one picture. */
    private fun ComposeUiTest.captureLastRoot(name: String) {
        waitForIdle()
        Thread.sleep(300)
        waitForIdle()
        val under = onAllNodes(isRoot()).onFirst().captureToImage().toAwtImage()
        val dialog = onAllNodes(isRoot()).onLast().captureToImage().toAwtImage()
        val picture = java.awt.image.BufferedImage(under.getWidth(null), under.getHeight(null), java.awt.image.BufferedImage.TYPE_INT_ARGB)
        val graphics = picture.createGraphics()
        graphics.drawImage(under, 0, 0, null)
        // The scrim the app's Dialog puts behind the content.
        graphics.color = java.awt.Color(0, 0, 0, 82)
        graphics.fillRect(0, 0, picture.width, picture.height)
        graphics.drawImage(dialog, (picture.width - dialog.getWidth(null)) / 2, (picture.height - dialog.getHeight(null)) / 2, null)
        graphics.dispose()
        ImageIO.write(picture, "png", File(outputDirectory, "$name.png"))
    }

    private fun ComposeUiTest.open(dark: Boolean, width: Int = 1000, height: Int = 740) {
        val editor = fixture.open(withArrows = true, withEmbed = true)
        showCanvas(fixture, editor, dark = dark, width = width, height = height, onCanvas = { canvas = it })
        waitUntil(timeoutMillis = 5_000) { ::canvas.isInitialized && canvas.loaded && canvas.scene.items.size == 10 }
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

    private fun ComposeUiTest.embeds(dark: Boolean) {
        open(dark)
        place(0.75f, 20f, 40f)
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("Welcome", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        capture("canvas-embed-card-desktop-${suffix(dark)}")
        place(0.4f, 80f, 120f)
        capture("canvas-embed-compact-${suffix(dark)}")
        // The idea card deleted on another device: its arrows go dashed to its last place, with Reattach; the "feeds"
        // arrow selected shows its end handles and the bend handle.
        runBlocking { fixture.store.writer.submit(listOf(Change.BlockDelete(fixture.idea), Change.BlockDelete(fixture.ideaMore))) }
        waitUntil(timeoutMillis = 5_000) { canvas.item(fixture.idea) == null }
        place(0.8f, 40f, 90f)
        runOnIdle { canvas.selection = setOf(fixture.arrow) }
        capture("canvas-arrow-reattach-bend-${suffix(dark)}")
    }

    /** Review round 1, #13: the Arrow tool over a card shows its twelve connection points, the snapped one filled. */
    private fun ComposeUiTest.connectionPoints(dark: Boolean) {
        open(dark)
        place(0.9f, -300f, 40f)
        runOnIdle {
            canvas.tool = CanvasTool.Arrow
            val amber = canvas.rects.getValue(fixture.amber)
            canvas.arrowHover = io.hiki.core.canvas.PlanePoint(amber.right - 20, amber.y + 8)
        }
        capture("canvas-connection-points-${suffix(dark)}")
        // Approaching the amber card from outside, near the idea card too: neutral dots on both, nothing in focus.
        runOnIdle {
            val amber = canvas.rects.getValue(fixture.amber)
            canvas.arrowHover = io.hiki.core.canvas.PlanePoint(amber.right + 28, amber.y - 20)
        }
        capture("canvas-connection-points-approach-${suffix(dark)}")
    }

    /**
     * The approved sizing: a fixed card that scrolls (thumb on selection, edge fade) with Fit content | Fixed size in the
     * toolbar, the same card edited (Open in full), and the dialog (desktop) or full screen (phone).
     */
    private fun ComposeUiTest.sizing(dark: Boolean, phone: Boolean) {
        open(dark, width = if (phone) 400 else 1000, height = 740)
        runBlocking { fixture.store.writer.submit(listOf(io.hiki.core.canvas.CanvasPlanners.sizeChange(fixture.interview, io.hiki.core.canvas.CanvasSize(296.0, 64.0)))) }
        waitUntil(timeoutMillis = 5_000) { canvas.item(fixture.interview)?.let(canvas::isFixed) == true && canvas.overflow(fixture.interview) > 0 }
        val suffix = suffix(dark) + if (phone) "-phone" else ""
        runOnIdle {
            canvas.camera.zoomTo(1f)
            canvas.camera.panX = if (phone) 20f else 120f
            canvas.camera.panY = 160f
            canvas.cardScroll[fixture.interview] = 12.0
            canvas.selection = setOf(fixture.interview)
        }
        if (!phone) capture("canvas-fixed-card-$suffix")
        runOnIdle { canvas.selection = emptySet() }
        val rect = canvas.rects.getValue(fixture.interview)
        onNodeWithTag("canvas-screen").performMouseInput { doubleClick(androidx.compose.ui.geometry.Offset(canvas.camera.screenX(rect.centerX), canvas.camera.screenY(rect.centerY))) }
        waitUntil(timeoutMillis = 5_000) { canvas.editingItemId == fixture.interview }
        if (!phone) capture("canvas-fixed-card-editing-$suffix")
        onNodeWithTag("canvas-open-full").performClick()
        waitForIdle()
        captureLastRoot("canvas-card-dialog-$suffix")
    }

    /** Elbow routing (user 2026-12-05): corner to side, side to bottom, bottom to top; the bends halfway along the gaps. */
    private fun ComposeUiTest.routing(dark: Boolean) {
        open(dark)
        fun arrow(from: io.hiki.core.canvas.ConnectorEnd, to: io.hiki.core.canvas.ConnectorEnd): List<io.hiki.core.operations.Change> {
            val id = io.hiki.core.model.BlockId.generate()
            return io.hiki.core.canvas.CanvasPlanners.connect(fixture.canvasId, id, canvas.blocks, canvas.scene, from, to, io.hiki.core.canvas.CanvasAt(null, 0.0, 0.0))
                .map { change -> if (change is io.hiki.core.operations.Change.BlockCreate) change.copy(position = io.hiki.core.ordering.FractionalIndex.between(canvas.blocks.maxOf { it.position }, null)) else change }
        }
        runBlocking {
            fixture.store.writer.submit(arrow(io.hiki.core.canvas.ConnectorEnd.OnItem(fixture.amber, io.hiki.core.canvas.ConnectorSide.Top, 1.0), io.hiki.core.canvas.ConnectorEnd.OnItem(fixture.pageCard, io.hiki.core.canvas.ConnectorSide.Left, 0.5)))
        }
        waitUntil(timeoutMillis = 5_000) { canvas.connectors.size == 3 }
        runBlocking {
            fixture.store.writer.submit(arrow(io.hiki.core.canvas.ConnectorEnd.OnItem(fixture.amber, io.hiki.core.canvas.ConnectorSide.Right, 0.5), io.hiki.core.canvas.ConnectorEnd.OnItem(fixture.embedCard, io.hiki.core.canvas.ConnectorSide.Top, 0.75)))
        }
        waitUntil(timeoutMillis = 5_000) { canvas.connectors.size == 4 }
        place(0.8f, -360f, 60f)
        capture("canvas-elbow-routing-${suffix(dark)}")
    }

    @Test
    fun routingLight() = runComposeUiTest { routing(dark = false) }

    @Test
    fun routingDark() = runComposeUiTest { routing(dark = true) }

    /** A double-tap on empty plane (touch): the add menu at the finger. */
    private fun ComposeUiTest.addMenu(dark: Boolean) {
        open(dark)
        place(0.8f, 40f, 90f)
        onNodeWithTag("canvas-screen").performTouchInput { doubleClick(androidx.compose.ui.geometry.Offset(300f, 560f)) }
        waitForIdle()
        Thread.sleep(300)
        waitForIdle()
        val under = onAllNodes(isRoot()).onFirst().captureToImage().toAwtImage()
        val menuRoot = onAllNodes(isRoot()).onLast()
        val menu = menuRoot.captureToImage().toAwtImage()
        val bounds = menuRoot.fetchSemanticsNode().boundsInWindow
        val picture = java.awt.image.BufferedImage(under.getWidth(null), under.getHeight(null), java.awt.image.BufferedImage.TYPE_INT_ARGB)
        val graphics = picture.createGraphics()
        graphics.drawImage(under, 0, 0, null)
        graphics.drawImage(menu, bounds.left.toInt(), bounds.top.toInt(), null)
        graphics.dispose()
        ImageIO.write(picture, "png", File(outputDirectory, "canvas-add-menu-${suffix(dark)}.png"))
    }

    /** The pie menu: a double-click on empty plane, the pointer toward Image (north-east), the wedge and line. */
    private fun ComposeUiTest.pie(dark: Boolean) {
        open(dark)
        place(0.8f, 40f, 90f)
        val spot = androidx.compose.ui.geometry.Offset(520f, 520f)
        onNodeWithTag("canvas-screen").performMouseInput { doubleClick(spot) }
        waitForIdle()
        onNodeWithTag("canvas-screen").performMouseInput { for (step in 1..6) moveTo(spot + androidx.compose.ui.geometry.Offset(10f * step, -12f * step)) }
        Thread.sleep(500)
        capture("canvas-pie-${suffix(dark)}")
    }

    @Test
    fun pieLight() = runComposeUiTest { pie(dark = false) }

    @Test
    fun pieDark() = runComposeUiTest { pie(dark = true) }

    @Test
    fun addMenuLight() = runComposeUiTest { addMenu(dark = false) }

    @Test
    fun addMenuDark() = runComposeUiTest { addMenu(dark = true) }

    @Test
    fun sizingLight() = runComposeUiTest { sizing(dark = false, phone = false) }

    @Test
    fun sizingDark() = runComposeUiTest { sizing(dark = true, phone = false) }

    @Test
    fun sizingPhoneLight() = runComposeUiTest { sizing(dark = false, phone = true) }

    @Test
    fun sizingPhoneDark() = runComposeUiTest { sizing(dark = true, phone = true) }

    @Test
    fun connectionPointsLight() = runComposeUiTest { connectionPoints(dark = false) }

    @Test
    fun connectionPointsDark() = runComposeUiTest { connectionPoints(dark = true) }

    @Test
    fun embedsLight() = runComposeUiTest { embeds(dark = false) }

    @Test
    fun embedsDark() = runComposeUiTest { embeds(dark = true) }

    private fun ComposeUiTest.picker(dark: Boolean) {
        val editor = fixture.open()
        var pickerState: CanvasState? = null
        val picker = AppCanvasSourcePicker(fixture.editing.editorStore, canvasPage = { it == fixture.canvasId }, pageTitle = { fixture.titles[it] }, onState = { pickerState = it })
        setContent {
            HikiTheme(darkTheme = dark) {
                androidx.compose.foundation.layout.Box(Modifier.size(1000.dp, 740.dp)) {
                    picker.Picker(editor, embedsHost = fixture.linkedId, onPick = {}, onCancel = {})
                }
            }
        }
        waitUntil(timeoutMillis = 5_000) { pickerState?.loaded == true && pickerState!!.scene.items.size == 7 }
        runOnIdle {
            pickerState!!.camera.zoomTo(0.8f)
            pickerState!!.camera.panX = 40f
            pickerState!!.camera.panY = 60f
            pickerState!!.selection = setOf(fixture.idea)
        }
        capture("canvas-pick-source-${suffix(dark)}")
    }

    @Test
    fun pickerLight() = runComposeUiTest { picker(dark = false) }

    @Test
    fun pickerDark() = runComposeUiTest { picker(dark = true) }

    private fun ComposeUiTest.phone(dark: Boolean) {
        open(dark, width = 400, height = 740)
        place(0.7f, -470f, -180f)
        runOnIdle { canvas.selection = setOf(fixture.embedCard) }
        capture("canvas-embed-phone-${suffix(dark)}")
    }

    @Test
    fun phoneLight() = runComposeUiTest { phone(dark = false) }

    @Test
    fun phoneDark() = runComposeUiTest { phone(dark = true) }
}
