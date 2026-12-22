package io.hiki.app.canvas

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.MouseButton
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.runComposeUiTest
import io.hiki.core.canvas.CanvasPlacement
import io.hiki.core.canvas.CanvasPlanners
import io.hiki.core.canvas.CanvasSize
import kotlinx.coroutines.runBlocking
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The approved sizing mockup (review round 1, #6) and its follow-ups: Fit content / Fixed size in the toolbar, edge
 * handles (bottom fixes a height, double-click fits again), a fixed card scrolls inside with the wheel, editing keeps
 * its size and opens in full, and a middle-button drag pans.
 */
@OptIn(ExperimentalTestApi::class)
class CanvasSizingUiTest {
    private val fixture = CanvasFixture("canvas-sizing-ui")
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
            val rect = canvas.rects.getValue(fixture.amber)
            canvas.camera.centreOn(rect.centerX, rect.centerY, 1000, 740)
        }
        waitForIdle()
    }

    private fun sizeOf(blockId: io.hiki.core.model.BlockId): CanvasSize? = (fixture.placementOf(blockId) as CanvasPlacement.Item).size

    private fun ComposeUiTest.awaitStore(condition: () -> Boolean) {
        waitUntil(timeoutMillis = 5_000) { condition() }
        waitForIdle()
    }

    @Test
    fun theToolbarSwitchesBetweenFitContentAndFixedSize() = runComposeUiTest {
        open()
        waitUntil(timeoutMillis = 5_000) { canvas.measuredHeights[fixture.amber] != null }
        runOnIdle { canvas.selection = setOf(fixture.amber) }
        waitForIdle()
        assertEquals(false, canvas.selectionFixed)
        onNodeWithTag("canvas-size-fixed").performClick()
        awaitStore { sizeOf(fixture.amber)?.h != null }
        assertTrue(abs(sizeOf(fixture.amber)!!.h!! - canvas.rects.getValue(fixture.amber).height) < 1.0, "fixed at the height it had")
        onNodeWithTag("canvas-size-fit").performClick()
        awaitStore { sizeOf(fixture.amber)?.h == null }
    }

    @Test
    fun theBottomHandleFixesAHeightAndADoubleClickFitsAgain() = runComposeUiTest {
        open()
        runOnIdle { canvas.selection = setOf(fixture.amber) }
        waitForIdle()
        // Fitting: no top handle, a (quiet) bottom handle.
        onNodeWithTag("canvas-resize-top").assertDoesNotExist()
        onNodeWithTag("canvas-resize-bottom", useUnmergedTree = true).performMouseInput {
            moveTo(center)
            press()
            for (step in 1..6) moveTo(center + Offset(0f, 10f * step))
            release()
        }
        waitForIdle()
        awaitStore { sizeOf(fixture.amber)?.h != null }
        onNodeWithTag("canvas-resize-top").assertExists()
        onNodeWithTag("canvas-resize-bottom", useUnmergedTree = true).performMouseInput { doubleClick(center) }
        awaitStore { sizeOf(fixture.amber)?.h == null }
    }

    @Test
    fun aFixedCardScrollsInsideAndKeepsItsSizeWhileEditedAndOpensInFull() = runComposeUiTest {
        open()
        runBlocking { fixture.store.writer.submit(listOf(CanvasPlanners.sizeChange(fixture.interview, CanvasSize(296.0, 48.0)))) }
        waitUntil(timeoutMillis = 5_000) { canvas.isFixed(canvas.item(fixture.interview)!!) && canvas.overflow(fixture.interview) > 0 }
        runOnIdle {
            val rect = canvas.rects.getValue(fixture.interview)
            canvas.camera.centreOn(rect.centerX, rect.centerY, 1000, 740)
        }
        waitForIdle()
        val rect = canvas.rects.getValue(fixture.interview)
        val centre = Offset(canvas.camera.screenX(rect.centerX), canvas.camera.screenY(rect.centerY))
        val panBefore = canvas.camera.panY
        // The wheel over it scrolls the card, not the plane.
        onNodeWithTag("canvas-screen").performMouseInput {
            moveTo(centre)
            scroll(1f)
        }
        waitForIdle()
        assertTrue((canvas.cardScroll[fixture.interview] ?: 0.0) > 0.0, "the card scrolled")
        assertEquals(panBefore, canvas.camera.panY)
        // Edited: the same size; Open in full and back.
        onNodeWithTag("canvas-screen").performMouseInput { doubleClick(centre) }
        waitUntil(timeoutMillis = 5_000) { canvas.editingItemId == fixture.interview }
        waitForIdle()
        assertEquals(48.0, canvas.rects.getValue(fixture.interview).height)
        onNodeWithTag("canvas-open-full").performClick()
        waitForIdle()
        onNodeWithTag("canvas-card-dialog").assertExists()
        onNodeWithTag("canvas-card-dialog-close").performClick()
        waitForIdle()
        onNodeWithTag("canvas-card-dialog").assertDoesNotExist()
        assertEquals(fixture.interview, canvas.editingItemId)
        assertNull(canvas.poppedOutItemId)
    }

    @Test
    fun aMiddleButtonDragPans() = runComposeUiTest {
        open()
        val amber = canvas.rects.getValue(fixture.amber)
        val onCard = Offset(canvas.camera.screenX(amber.centerX), canvas.camera.screenY(amber.centerY))
        val panBefore = canvas.camera.panX
        onNodeWithTag("canvas-screen").performMouseInput {
            moveTo(onCard)
            press(MouseButton.Tertiary)
            for (step in 1..8) moveTo(onCard + Offset(15f * step, 0f))
            release(MouseButton.Tertiary)
        }
        waitForIdle()
        assertTrue(canvas.camera.panX - panBefore > 100f, "panned ${canvas.camera.panX - panBefore}")
        // The card under the pointer didn't move.
        assertEquals(amber, canvas.rects.getValue(fixture.amber))
    }

    @Test
    fun connectionPointsFadeWithDistance() {
        assertEquals(1f, connectionPointAlpha(0f, 160f))
        assertEquals(0.5f, connectionPointAlpha(80f, 160f))
        assertEquals(0.15f, connectionPointAlpha(500f, 160f))
    }
}
