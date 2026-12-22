package io.hiki.app.canvas

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.click
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.comments.LocalShellComments
import io.hiki.app.comments.PageComments
import io.hiki.app.comments.ShellComments
import io.hiki.app.theme.HikiTheme
import io.hiki.app.ui.snackbar.HikiSnackbarPlacement
import io.hiki.app.ui.snackbar.LocalHikiSnackbarPlacement
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Canvas review round 1 (the user, 2026-12-05): a new card is typed into at once, a card keeps its size and its text's
 * place when edited and left, a double-click puts the caret where it landed, and snackbars sit above the toolbar.
 */
@OptIn(ExperimentalTestApi::class)
class CanvasReviewUiTest {
    private val fixture = CanvasFixture("canvas-review-ui")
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

    private fun pointOf(fx: Double, fy: Double): Offset {
        val rect = canvas.rects.getValue(fixture.amber)
        return Offset(canvas.camera.screenX(rect.x + rect.width * fx), canvas.camera.screenY(rect.y + rect.height * fy))
    }

    @Test
    fun aNewTextCardHasTheKeyboardFocus() = runComposeUiTest {
        open()
        onNodeWithTag("canvas-tool-text").performClick()
        waitForIdle()
        onNodeWithTag("canvas-screen").performMouseInput { click(Offset(canvas.camera.screenX(canvas.rects.getValue(fixture.amber).x), canvas.camera.screenY(canvas.rects.getValue(fixture.amber).bottom + 120))) }
        runCatching { waitUntil(timeoutMillis = 5_000) { canvas.editingItemId != null && canvas.editor.isBlockFieldFocused } }.onFailure {
            kotlin.test.fail("editing ${canvas.editingItemId}, active ${canvas.editor.activeBlockId}, focused ${canvas.editor.isBlockFieldFocused}, blocks ${canvas.editor.blocks.size}, tool ${canvas.tool}")
        }
        onNode(isFocused()).assertExists()
    }

    @Test
    fun editingKeepsTheCardsSizeAndLeavingRestoresIt() = runComposeUiTest {
        open()
        waitUntil(timeoutMillis = 5_000) { canvas.measuredHeights[fixture.amber] != null }
        val shownHeight = canvas.rects.getValue(fixture.amber).height
        onNodeWithTag("canvas-screen").performMouseInput { doubleClick(pointOf(0.5, 0.5)) }
        waitUntil(timeoutMillis = 5_000) { canvas.editor.activeBlockId == fixture.amber }
        waitForIdle()
        val editedHeight = canvas.rects.getValue(fixture.amber).height
        assertTrue(abs(editedHeight - shownHeight) < 1.5, "edited $editedHeight vs shown $shownHeight")
        onNode(isFocused()).performKeyInput { pressKey(Key.Escape) }
        waitUntil(timeoutMillis = 5_000) { canvas.editingItemId == null }
        waitUntil(timeoutMillis = 5_000) { canvas.measuredHeights[fixture.amber] != null }
        waitForIdle()
        assertTrue(abs(canvas.rects.getValue(fixture.amber).height - shownHeight) < 0.5, "left ${canvas.rects.getValue(fixture.amber).height} vs $shownHeight")
    }

    @Test
    fun aDoubleClickPutsTheCaretWhereItLanded() = runComposeUiTest {
        open()
        waitUntil(timeoutMillis = 5_000) { canvas.measuredHeights[fixture.amber] != null }
        // "Ship C1 before the holidays": near the start of the first line, not at the end.
        val rect = canvas.rects.getValue(fixture.amber)
        val nearStart = Offset(canvas.camera.screenX(rect.x + CanvasMetrics.CARD_PADDING + 14), canvas.camera.screenY(rect.y + CanvasMetrics.CARD_PADDING + 10))
        onNodeWithTag("canvas-screen").performMouseInput { doubleClick(nearStart) }
        waitUntil(timeoutMillis = 5_000) { canvas.editor.activeBlockId == fixture.amber }
        waitForIdle()
        val caret = canvas.editor.blockField.selection
        assertTrue(caret.start in 1..4, "caret at ${caret.start}")
    }

    @Test
    fun snackbarsStayAboveTheToolbar() = runComposeUiTest {
        val editor = fixture.open()
        val placement = HikiSnackbarPlacement()
        setContent {
            HikiTheme {
                val scope = rememberCoroutineScope()
                val comments = remember { PageComments(fixture.canvasId, fixture.repository, scope, messages = { _, _, _ -> }, copyText = {}, pageTitle = { "Product brainstorm" }) }
                LaunchedEffect(comments) { comments.collect() }
                CompositionLocalProvider(LocalShellComments provides ShellComments(), LocalHikiSnackbarPlacement provides placement) {
                    val host = remember(editor) { CanvasHost(editor = editor, store = fixture.editing.editorStore, comments = comments, pageTitle = { fixture.titles[it] }, onOpenPage = {}, onHistoryShortcut = { false }) }
                    CanvasScreen(host, Modifier.size(1000.dp, 740.dp))
                }
            }
        }
        waitForIdle()
        assertEquals(canvasToolbarClearance(phone = false), placement.bottomClearance)
        val toolbar = onNodeWithTag("canvas-toolbar").fetchSemanticsNode().boundsInRoot
        val clearancePx = with(density) { placement.bottomClearance.toPx() }
        assertTrue(740 * density.density - clearancePx <= toolbar.top, "the snackbar's bottom (${740 * density.density - clearancePx}) is above the toolbar (${toolbar.top})")
    }

    private fun ComposeUiTest.dragNode(tag: String, to: Offset) {
        val node = onNodeWithTag(tag)
        val from = node.fetchSemanticsNode().boundsInRoot.center
        node.performMouseInput {
            moveTo(center)
            press()
            for (step in 1..10) moveTo(center + (to - from) * (step / 10f))
            release()
        }
        waitForIdle()
    }

    private fun arrows(): List<io.hiki.core.canvas.CanvasConnector> = fixture.liveBlocks().mapNotNull { (fixture.placementOf(it.id) as? io.hiki.core.canvas.CanvasPlacement.Item)?.connector }

    @Test
    fun arrowEndsSnapMagneticallyFromOutsideTheCardAndNearADot() = runComposeUiTest {
        open()
        onNodeWithTag("canvas-tool-arrow").performClick()
        waitForIdle()
        val amber = canvas.rects.getValue(fixture.amber)
        val idea = canvas.rects.getValue(fixture.idea)
        fun drawArrow(from: Offset, to: Offset) {
            onNodeWithTag("canvas-screen").performMouseInput {
                moveTo(from)
                press()
                for (step in 1..10) moveTo(from + (to - from) * (step / 10f))
                release()
            }
            waitForIdle()
        }
        // 1. Released 20 dp below the idea card (outside it): the arrow ends on its nearest point, not loose.
        val ideaBottomMiddle = io.hiki.core.canvas.CanvasRouting.connectionPoints(idea).first { it.side == io.hiki.core.canvas.ConnectorSide.Bottom && it.t == 0.5 }
        drawArrow(pointOf(0.5, 0.5), Offset(canvas.camera.screenX(ideaBottomMiddle.point.x + 4), canvas.camera.screenY(idea.bottom + 20)))
        waitUntil(timeoutMillis = 5_000) { arrows().size == 1 }
        assertEquals(ideaBottomMiddle.endOn(fixture.idea), arrows().single().to)
        // 2. A few dp off a dot inside the card: that dot.
        onNodeWithTag("canvas-tool-arrow").performClick()
        waitForIdle()
        val ideaRightQuarter = io.hiki.core.canvas.CanvasRouting.connectionPoints(idea).first { it.side == io.hiki.core.canvas.ConnectorSide.Right && it.t == 0.25 }
        drawArrow(pointOf(0.2, 0.8), Offset(canvas.camera.screenX(ideaRightQuarter.point.x - 6), canvas.camera.screenY(ideaRightQuarter.point.y + 5)))
        waitUntil(timeoutMillis = 5_000) { arrows().size == 2 }
        assertTrue(arrows().any { it.to == ideaRightQuarter.endOn(fixture.idea) }, "${arrows().map { it.to }}")
        // Far from everything (beyond the capture radius): a loose end.
        assertNull(canvas.arrowTargetAt(amber.right + 200, amber.y + 300, null))
    }

    @Test
    fun anArrowPressedOutsideACardStartsAttachedToItsNearestPoint() = runComposeUiTest {
        open()
        onNodeWithTag("canvas-tool-arrow").performClick()
        waitForIdle()
        val amber = canvas.rects.getValue(fixture.amber)
        val idea = canvas.rects.getValue(fixture.idea)
        // 20 dp left of the amber card's middle, dragged onto the idea card.
        val from = Offset(canvas.camera.screenX(amber.x - 20), canvas.camera.screenY(amber.centerY))
        val to = Offset(canvas.camera.screenX(idea.centerX), canvas.camera.screenY(idea.centerY))
        onNodeWithTag("canvas-screen").performMouseInput {
            moveTo(from)
            press()
            for (step in 1..10) moveTo(from + (to - from) * (step / 10f))
            release()
        }
        waitForIdle()
        waitUntil(timeoutMillis = 5_000) { arrows().size == 1 }
        val arrow = arrows().single()
        assertEquals(io.hiki.core.canvas.ConnectorEnd.OnItem(fixture.amber, io.hiki.core.canvas.ConnectorSide.Left, 0.5), arrow.from)
        assertEquals(fixture.idea, (arrow.to as io.hiki.core.canvas.ConnectorEnd.OnItem).item)
    }

    @Test
    fun aDoubleTapOnEmptyPlaneOffersEveryItemToAddThere() = runComposeUiTest {
        open()
        val amber = canvas.rects.getValue(fixture.amber)
        val spot = Offset(canvas.camera.screenX(amber.x), canvas.camera.screenY(amber.bottom + 160))
        // Touch keeps the Add list (a desktop double-click opens the pie: CanvasPieUiTest).
        onNodeWithTag("canvas-screen").performTouchInput { doubleClick(spot) }
        waitForIdle()
        for (kind in listOf("text", "page", "embed", "frame", "image")) onNodeWithTag("canvas-add-$kind").assertExists()
        onNodeWithTag("canvas-add-frame").performClick()
        waitForIdle()
        waitUntil(timeoutMillis = 5_000) { canvas.scene.items.count { it.type == io.hiki.core.canvas.CanvasItemType.Frame } == 2 }
        val frame = canvas.scene.items.first { it.type == io.hiki.core.canvas.CanvasItemType.Frame && it.id != fixture.frame }
        val rect = canvas.rects.getValue(frame.id)
        assertTrue(abs(rect.centerX - canvas.camera.planeX(spot.x)) <= 8.0 && abs(rect.centerY - canvas.camera.planeY(spot.y)) <= 8.0, "centred on the spot: $rect")
        // A double-click on an item still edits it.
        onNodeWithTag("canvas-screen").performMouseInput { doubleClick(pointOf(0.5, 0.5)) }
        waitUntil(timeoutMillis = 5_000) { canvas.editingItemId == fixture.amber }
    }

    @Test
    fun framesHaveArrowHandlesAndAnArrowFromACardInAFrameNeverEndsOnThatFrame() = runComposeUiTest {
        open()
        runOnIdle { canvas.camera.fit(canvas.contentBounds!!, 1000, 740) }
        waitForIdle()
        // #10: a selected frame has side handles.
        runOnIdle { canvas.selection = setOf(fixture.frame) }
        waitForIdle()
        onNodeWithTag("canvas-arrow-handle-right").assertExists()
        // #11: from the interview card (in the frame) to empty space inside the frame: a loose end, not the frame.
        runOnIdle { canvas.selection = setOf(fixture.interview) }
        waitForIdle()
        val frameRect = canvas.rects.getValue(fixture.frame)
        val insideFrame = Offset(canvas.camera.screenX(frameRect.x + 200), canvas.camera.screenY(frameRect.bottom - 40))
        dragNode("canvas-arrow-handle-bottom", insideFrame)
        waitUntil(timeoutMillis = 5_000) { arrows().size == 1 }
        val arrow = arrows().single()
        assertEquals(io.hiki.core.canvas.ConnectorEnd.OnItem(fixture.interview, io.hiki.core.canvas.ConnectorSide.Bottom, 0.5), arrow.from)
        assertTrue(arrow.to is io.hiki.core.canvas.ConnectorEnd.Free, "${arrow.to}")
    }

    @Test
    fun theArrowToolShowsConnectionPointsAndSnapsToTheClosest() = runComposeUiTest {
        open()
        onNodeWithTag("canvas-tool-arrow").performClick()
        waitForIdle()
        val amber = canvas.rects.getValue(fixture.amber)
        // #13: hovering the amber card shows its twelve points.
        onNodeWithTag("canvas-screen").performMouseInput { moveTo(pointOf(0.2, 0.1)) }
        waitForIdle()
        onNodeWithTag("canvas-connection-points").assertExists()
        // Approaching from outside (within 64 dp of the edge): the points show too, the item not yet in focus.
        onNodeWithTag("canvas-screen").performMouseInput { moveTo(Offset(canvas.camera.screenX(amber.right + 30), canvas.camera.screenY(amber.centerY))) }
        waitForIdle()
        onNodeWithTag("canvas-connection-points").assertExists()
        assertTrue(fixture.amber in nearbyItems(canvas, io.hiki.core.canvas.PlanePoint(amber.right + 30, amber.centerY), 64.0))
        assertTrue(fixture.amber !in nearbyItems(canvas, io.hiki.core.canvas.PlanePoint(amber.right + 100, amber.centerY), 64.0))
        // #12: drawn from near the top-left quarter of the amber card to near the idea card's bottom: both ends snap.
        val idea = canvas.rects.getValue(fixture.idea)
        val from = Offset(canvas.camera.screenX(amber.x + amber.width * 0.25 + 4), canvas.camera.screenY(amber.y + 6))
        val to = Offset(canvas.camera.screenX(idea.x + idea.width * 0.75), canvas.camera.screenY(idea.bottom - 6))
        onNodeWithTag("canvas-screen").performMouseInput {
            moveTo(from)
            press()
            for (step in 1..10) moveTo(from + (to - from) * (step / 10f))
            release()
        }
        waitForIdle()
        waitUntil(timeoutMillis = 5_000) { arrows().size == 1 }
        val arrow = arrows().single()
        assertEquals(io.hiki.core.canvas.ConnectorEnd.OnItem(fixture.amber, io.hiki.core.canvas.ConnectorSide.Top, 0.25), arrow.from)
        assertEquals(io.hiki.core.canvas.ConnectorEnd.OnItem(fixture.idea, io.hiki.core.canvas.ConnectorSide.Bottom, 0.75), arrow.to)
    }
}
