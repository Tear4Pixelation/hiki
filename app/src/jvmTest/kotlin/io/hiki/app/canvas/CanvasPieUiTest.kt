package io.hiki.app.canvas

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import io.hiki.core.canvas.CanvasItemType
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The pie menu (user 2026-12-05): hold C, move, release makes the item; release in the dead-zone cancels; a desktop
 * double-click opens it in click mode, where × / Esc / a click outside cancel, a flick or a letter picks; C while typing
 * in a card is just a letter.
 */
@OptIn(ExperimentalTestApi::class)
class CanvasPieUiTest {
    private val fixture = CanvasFixture("canvas-pie-ui")
    private lateinit var canvas: CanvasState

    @AfterTest
    fun cleanUp() = fixture.close()

    private fun ComposeUiTest.open() {
        val editor = fixture.open()
        showCanvas(fixture, editor, onCanvas = { canvas = it })
        waitUntil(timeoutMillis = 5_000) { ::canvas.isInitialized && canvas.loaded && canvas.scene.items.size == 7 }
        waitForIdle()
        runOnIdle {
            canvas.camera.zoomTo(1f)
            // The empty plane under the amber card in the middle of the view, so the pie is not moved in from an edge.
            val rect = canvas.rects.getValue(fixture.amber)
            canvas.camera.centreOn(rect.x, rect.bottom + 200, 1000, 740)
        }
        waitForIdle()
    }

    /** Empty plane under the amber card, with room for the pie. */
    private fun emptySpot(): Offset {
        val amber = canvas.rects.getValue(fixture.amber)
        return Offset(canvas.camera.screenX(amber.x), canvas.camera.screenY(amber.bottom + 200))
    }

    private fun count(type: CanvasItemType) = canvas.scene.items.count { it.type == type }

    private fun ComposeUiTest.pieShown() = onAllNodes(hasTestTag("canvas-pie")).fetchSemanticsNodes().isNotEmpty()

    /** A click on empty plane gives the canvas the keys; the pointer stays there. */
    private fun ComposeUiTest.focusAt(spot: Offset) {
        onNodeWithTag("canvas-screen").performMouseInput { click(spot) }
        waitForIdle()
        // Past the double-click time, so the next click is a click of its own.
        Thread.sleep(600)
    }

    @Test
    fun directionsHaveADeadZoneASectorAndHysteresis() {
        val text = CanvasPieGeometry.slots.first { it.tool == CanvasTool.Text }
        val image = CanvasPieGeometry.slots.first { it.tool == CanvasTool.Image }
        assertNull(CanvasPieGeometry.toward(0f, -10f, null), "inside the 22 dp dead-zone")
        assertEquals(text, CanvasPieGeometry.toward(0f, -60f, null))
        // 64°: nearer Image (45°) than Text (90°), but Text stays while it is within 8° of being the nearest.
        val dx = (kotlin.math.cos(Math.toRadians(64.0)) * 60).toFloat()
        val dy = (-kotlin.math.sin(Math.toRadians(64.0)) * 60).toFloat()
        assertEquals(image, CanvasPieGeometry.toward(dx, dy, null))
        assertEquals(text, CanvasPieGeometry.toward(dx, dy, text))
        // 120° (toward the empty north-west slot): Text is 30° away, the nearest within 45°.
        assertEquals(text, CanvasPieGeometry.toward(-30f, -52f, null))
    }

    @Test
    fun itemsAreCentredByTheirDefaultOrKnownSize() {
        assertEquals(-140.0 to -44.0, CanvasState.topLeftCentredOn(CanvasTool.Page, 0.0, 0.0, null))
        assertEquals(-200.0 to -80.0, CanvasState.topLeftCentredOn(CanvasTool.Embed, 0.0, 0.0, null))
        assertEquals(-320.0 to -200.0, CanvasState.topLeftCentredOn(CanvasTool.Frame, 0.0, 0.0, null))
        // An image's (or a card's) real size wins over the default.
        assertEquals(-50.0 to -30.0, CanvasState.topLeftCentredOn(CanvasTool.Image, 0.0, 0.0, io.hiki.core.canvas.CanvasSize(100.0, 60.0)))
    }

    @Test
    fun holdingCMovingAndReleasingMakesTheItemThere() = runComposeUiTest {
        open()
        val spot = emptySpot()
        focusAt(spot)
        val texts = count(CanvasItemType.Text)
        onNode(isFocused()).performKeyInput { keyDown(Key.C) }
        waitUntil(timeoutMillis = 3_000) { pieShown() }
        onNodeWithTag("canvas-pie-text").assertIsNotSelected()
        onNodeWithTag("canvas-screen").performMouseInput { for (step in 1..8) moveTo(spot + Offset(0f, -10f * step)) }
        waitForIdle()
        onNodeWithTag("canvas-pie-text").assertIsSelected()
        onNodeWithTag("canvas-pie-page").assertIsNotSelected()
        // Auto-repeat while held (the test input repeats a held key as time passes) never reopens or closes it.
        onNode(isFocused()).performKeyInput { advanceEventTime(900) }
        waitForIdle()
        assertTrue(pieShown())
        onNode(isFocused()).performKeyInput { keyUp(Key.C) }
        waitUntil(timeoutMillis = 5_000) { count(CanvasItemType.Text) == texts + 1 }
        assertTrue(!pieShown())
        val made = canvas.scene.items.last { it.type == CanvasItemType.Text }
        val rect = canvas.rects.getValue(made.id)
        // Centred on the pie's centre by its default size (320 wide, one line: 56 high).
        assertTrue(abs(rect.centerX - canvas.camera.planeX(spot.x)) <= 8.0 && abs(rect.y + 28 - canvas.camera.planeY(spot.y)) <= 8.0, "centred on the pie's centre: $rect")
    }

    @Test
    fun releasingCInTheDeadZoneCancels() = runComposeUiTest {
        open()
        val spot = emptySpot()
        focusAt(spot)
        val items = canvas.scene.items.size
        onNode(isFocused()).performKeyInput { keyDown(Key.C) }
        waitUntil(timeoutMillis = 3_000) { pieShown() }
        onNodeWithTag("canvas-screen").performMouseInput { moveTo(spot + Offset(6f, -4f)) }
        onNode(isFocused()).performKeyInput { keyUp(Key.C) }
        waitUntil(timeoutMillis = 3_000) { !pieShown() }
        Thread.sleep(200)
        waitForIdle()
        assertEquals(items, canvas.scene.items.size)
    }

    @Test
    fun aDoubleClickOpensThePieAndItsCrossClosesIt() = runComposeUiTest {
        open()
        val spot = emptySpot()
        val items = canvas.scene.items.size
        onNodeWithTag("canvas-screen").performMouseInput { doubleClick(spot) }
        waitUntil(timeoutMillis = 3_000) { pieShown() }
        onNodeWithTag("canvas-add-menu").assertDoesNotExist()
        onNodeWithTag("canvas-pie-close").performClick()
        waitUntil(timeoutMillis = 3_000) { !pieShown() }
        // Esc and a click outside close it too.
        onNodeWithTag("canvas-screen").performMouseInput { doubleClick(spot) }
        waitUntil(timeoutMillis = 3_000) { pieShown() }
        onNode(isFocused()).performKeyInput { pressKey(Key.Escape) }
        waitUntil(timeoutMillis = 3_000) { !pieShown() }
        Thread.sleep(600)
        onNodeWithTag("canvas-screen").performMouseInput { doubleClick(spot) }
        waitUntil(timeoutMillis = 3_000) { pieShown() }
        onNodeWithTag("canvas-screen").performMouseInput { click(spot + Offset(-60f, 40f)) }
        waitUntil(timeoutMillis = 3_000) { !pieShown() }
        waitForIdle()
        assertEquals(items, canvas.scene.items.size)
    }

    @Test
    fun aFlickPastTheRadiusPicks() = runComposeUiTest {
        open()
        val spot = emptySpot()
        val frames = count(CanvasItemType.Frame)
        onNodeWithTag("canvas-screen").performMouseInput { doubleClick(spot) }
        waitUntil(timeoutMillis = 3_000) { pieShown() }
        val pieCentre = spot
        // Straight down (Frame, south), in steps past 130 dp.
        onNodeWithTag("canvas-screen").performMouseInput { for (step in 1..20) moveTo(pieCentre + Offset(0f, 10f * step)) }
        waitUntil(timeoutMillis = 5_000) { count(CanvasItemType.Frame) == frames + 1 }
        assertTrue(!pieShown())
    }

    @Test
    fun aLetterPicks() = runComposeUiTest {
        open()
        val spot = emptySpot()
        val frames = count(CanvasItemType.Frame)
        onNodeWithTag("canvas-screen").performMouseInput { doubleClick(spot) }
        waitUntil(timeoutMillis = 3_000) { pieShown() }
        onNode(isFocused()).performKeyInput { pressKey(Key.F) }
        waitUntil(timeoutMillis = 5_000) { count(CanvasItemType.Frame) == frames + 1 }
        assertTrue(!pieShown())
        // The letter picked; it did not also switch the tool.
        assertEquals(CanvasTool.Select, canvas.tool)
    }

    @Test
    fun cWhileTypingInACardIsALetter() = runComposeUiTest {
        open()
        val amber = canvas.rects.getValue(fixture.amber)
        onNodeWithTag("canvas-screen").performMouseInput { doubleClick(Offset(canvas.camera.screenX(amber.centerX), canvas.camera.screenY(amber.centerY))) }
        waitUntil(timeoutMillis = 5_000) { canvas.editingItemId == fixture.amber && canvas.editor.isBlockFieldFocused }
        onNode(isFocused()).performTextInput("c")
        onNode(isFocused()).performKeyInput { keyDown(Key.C); keyUp(Key.C) }
        waitForIdle()
        assertTrue(!pieShown())
        assertEquals(fixture.amber, canvas.editingItemId)
        assertNull(onAllNodes(hasTestTag("canvas-pie-text")).fetchSemanticsNodes().firstOrNull())
    }
}
