package io.hiki.app.canvas

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.click
import androidx.compose.ui.test.runComposeUiTest
import io.hiki.app.comments.ShellComments
import io.hiki.core.canvas.CanvasAt
import io.hiki.core.canvas.CanvasPlacement
import io.hiki.core.canvas.ItemColor
import io.hiki.core.model.BlockId
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The canvas in the app (docs/canvas.md §6): selection, move with the grid and frames, undo, the creating tools, delete,
 * colours, resize, the marquee, the unplaced lane and comment pins, against a real local store.
 */
@OptIn(ExperimentalTestApi::class)
class CanvasUiTest {
    private val fixture = CanvasFixture("canvas-ui")
    private lateinit var canvas: CanvasState

    @AfterTest
    fun cleanUp() = fixture.close()

    private fun ComposeUiTest.open(shell: ShellComments = ShellComments()) {
        val editor = fixture.open()
        showCanvas(fixture, editor, shell = shell, onCanvas = { canvas = it })
        waitUntil(timeoutMillis = 5_000) { ::canvas.isInitialized && canvas.loaded && canvas.scene.items.size == 7 }
        waitForIdle()
        // First open showed the first frame at 70 % (fitting everything would drop below Full, §6.2).
        assertEquals(0.7f, canvas.camera.zoom)
        // Everything in view for the gestures below.
        runOnIdle { canvas.camera.fit(canvas.contentBounds!!, 1000, 740) }
        waitForIdle()
    }

    /** The screen point (px) of plane point inside [itemId] at ([fx], [fy]) of its rect. */
    private fun pointOf(itemId: BlockId, fx: Double = 0.5, fy: Double = 0.5): Offset {
        val rect = canvas.rects.getValue(itemId)
        return Offset(canvas.camera.screenX(rect.x + rect.width * fx), canvas.camera.screenY(rect.y + rect.height * fy))
    }

    private fun ComposeUiTest.clickAt(at: Offset) {
        onNodeWithTag("canvas-screen").performMouseInput { click(at) }
        waitForIdle()
    }

    private fun ComposeUiTest.drag(from: Offset, by: Offset) {
        onNodeWithTag("canvas-screen").performMouseInput {
            moveTo(from)
            press()
            for (step in 1..10) moveTo(from + by * (step / 10f))
            release()
        }
        waitForIdle()
    }

    private fun ComposeUiTest.awaitStore(condition: () -> Boolean) {
        waitUntil(timeoutMillis = 5_000) { condition() }
        waitForIdle()
    }

    @Test
    fun itemsShowAndAClickSelectsWithTheItemToolbar() = runComposeUiTest {
        open()
        // Seven items: frame, two cards in it, a two-block card, a coloured card, a page card, the unplaced block.
        assertEquals(listOf(fixture.idea, fixture.ideaMore), canvas.item(fixture.idea)!!.blocks.map { it.id })
        assertTrue(canvas.item(fixture.unplaced)!!.isUnplaced)
        clickAt(pointOf(fixture.idea))
        assertEquals(setOf(fixture.idea), canvas.selection)
        onNodeWithTag("canvas-item-toolbar").assertExists()
        onNodeWithTag("canvas-selection-toolbar").assertExists()
        // Clicking empty plane clears it.
        clickAt(Offset(canvas.camera.screenX(100.0), canvas.camera.screenY(600.0)))
        assertTrue(canvas.selection.isEmpty())
    }

    @Test
    fun aDragMovesOnTheGridAndUndoPutsItBack() = runComposeUiTest {
        open()
        val start = pointOf(fixture.idea)
        drag(start, Offset(103f, 61f))
        awaitStore { (fixture.placementOf(fixture.idea) as CanvasPlacement.Item).at != CanvasAt(null, 720.0, 40.0) }
        val moved = (fixture.placementOf(fixture.idea) as CanvasPlacement.Item).at
        assertEquals(0.0, moved.x % 8.0, "snapped to the 8 dp grid or an edge: $moved")
        assertNull(moved.frame)
        // The member follows its head: still a member.
        assertEquals(CanvasPlacement.Member(fixture.idea), fixture.placementOf(fixture.ideaMore))
        runBlocking { canvas.editor.undo() }
        awaitStore { (fixture.placementOf(fixture.idea) as CanvasPlacement.Item).at == CanvasAt(null, 720.0, 40.0) }
    }

    @Test
    fun droppingACardOnAFrameMakesItAChildAndMovingTheFrameMovesIt() = runComposeUiTest {
        open()
        val amber = pointOf(fixture.amber)
        val frameRect = canvas.rects.getValue(fixture.frame)
        val target = Offset(canvas.camera.screenX(frameRect.x + 200), canvas.camera.screenY(frameRect.y + 330))
        drag(amber, target - amber)
        awaitStore { (fixture.placementOf(fixture.amber) as CanvasPlacement.Item).at.frame == fixture.frame }
        val childBefore = canvas.rects.getValue(fixture.amber)
        // Move the frame by its title area: the child moves with it (frame-relative), with no write of its own.
        val frameAt = Offset(canvas.camera.screenX(frameRect.x + 300), canvas.camera.screenY(frameRect.y + 20))
        drag(frameAt, Offset(80f, 40f))
        awaitStore { (fixture.placementOf(fixture.frame) as CanvasPlacement.Item).at != CanvasAt(null, 0.0, 0.0) }
        awaitStore { canvas.rects.getValue(fixture.amber) != childBefore }
        assertEquals(fixture.frame, (fixture.placementOf(fixture.amber) as CanvasPlacement.Item).at.frame)
    }

    @Test
    fun theTextToolCreatesACardOpenForTyping() = runComposeUiTest {
        open()
        onNodeWithTag("canvas-tool-text").performClick()
        waitForIdle()
        clickAt(Offset(canvas.camera.screenX(300.0), canvas.camera.screenY(650.0)))
        awaitStore { fixture.liveBlocks().size == 9 }
        val created = fixture.liveBlocks().single { block -> block.id !in setOf(fixture.frame, fixture.interview, fixture.finding, fixture.idea, fixture.ideaMore, fixture.amber, fixture.pageCard, fixture.unplaced) }
        val placement = fixture.placementOf(created.id) as CanvasPlacement.Item
        assertEquals(0.0, placement.at.x % 8.0)
        awaitStore { canvas.editingItemId == created.id }
        onNodeWithTag("canvas-edited-card").assertExists()
        assertEquals(CanvasTool.Select, canvas.tool)
    }

    @Test
    fun deleteColourAndUndo() = runComposeUiTest {
        open()
        clickAt(pointOf(fixture.idea))
        onNodeWithTag("canvas-color-circle").performClick()
        waitForIdle()
        onNodeWithTag("canvas-palette-blue").performClick()
        awaitStore { (fixture.placementOf(fixture.idea) as CanvasPlacement.Item).color == ItemColor.Blue }
        onNodeWithTag("canvas-delete").performClick()
        // Both blocks of the card go, in one step.
        awaitStore { fixture.block(fixture.idea)?.deleted == true && fixture.block(fixture.ideaMore)?.deleted == true }
        runBlocking { canvas.editor.undo() }
        awaitStore { fixture.block(fixture.idea)?.deleted == false && fixture.block(fixture.ideaMore)?.deleted == false }
        assertEquals(ItemColor.Blue, (fixture.placementOf(fixture.idea) as CanvasPlacement.Item).color)
    }

    @Test
    fun aCornerHandleResizes() = runComposeUiTest {
        open()
        clickAt(pointOf(fixture.finding))
        val before = canvas.rects.getValue(fixture.finding)
        onNodeWithTag("canvas-resize-right").performMouseInput {
            moveTo(center)
            press()
            for (step in 1..8) moveTo(center + Offset(10f * step, 0f))
            release()
        }
        waitForIdle()
        awaitStore { (fixture.placementOf(fixture.finding) as CanvasPlacement.Item).size?.w != 280.0 }
        val size = (fixture.placementOf(fixture.finding) as CanvasPlacement.Item).size!!
        assertTrue(size.w > before.width, "wider: $size")
        assertNull(size.h, "a text card keeps its height automatic")
    }

    @Test
    fun aMarqueeSelectsAndTheUnplacedBlockMovesOntoThePlane() = runComposeUiTest {
        open()
        val everything = canvas.contentBounds!!
        val from = Offset(canvas.camera.screenX(everything.x - 30), canvas.camera.screenY(everything.y - 30))
        val to = Offset(canvas.camera.screenX(everything.right + 30), canvas.camera.screenY(everything.bottom + 30))
        drag(from, to - from)
        assertEquals(7, canvas.selection.size, "${canvas.selection}")
        clickAt(Offset(canvas.camera.screenX(200.0), canvas.camera.screenY(700.0)))
        drag(pointOf(fixture.unplaced), Offset(0f, 120f))
        awaitStore { fixture.placementOf(fixture.unplaced) is CanvasPlacement.Item }
        waitUntil(timeoutMillis = 5_000) { canvas.item(fixture.unplaced)?.isUnplaced == false }
        assertTrue(canvas.item(fixture.unplaced)!!.isUnplaced.not())
    }

    @Test
    fun commentPinsCountOpenThreadsAndThePanelListsThem() = runComposeUiTest {
        fixture.seedComments()
        val shell = ShellComments()
        open(shell)
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasTestTag("canvas-pin-${fixture.interview.value}")).fetchSemanticsNodes().isNotEmpty() }
        onAllNodes(hasTestTag("canvas-pin-${fixture.idea.value}")).assertCountEquals(1)
        onNodeWithTag("canvas-pin-${fixture.idea.value}").performClick()
        waitForIdle()
        onNodeWithTag("canvas-thread-popover").assertExists()
        shell.panelOpen = true
        waitForIdle()
        onNodeWithTag("canvas-comments-panel").assertExists()
        assertNotEquals(0, onAllNodes(hasText("Canvas discussion")).fetchSemanticsNodes().size)
        assertNotEquals(0, onAllNodes(hasText("On the canvas")).fetchSemanticsNodes().size)
        assertNotNull(onAllNodes(hasTestTag("canvas-panel-row-${fixture.interview.value}")).fetchSemanticsNodes().firstOrNull())
    }
}
