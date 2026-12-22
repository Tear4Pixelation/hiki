package io.hiki.app.canvas

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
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
import io.hiki.app.editor.INLINE_MENU_TAG
import io.hiki.app.editor.select.PAGE_PICKER_FIELD_TAG
import io.hiki.app.inbox.InboxPageTargets
import io.hiki.app.inbox.PageTargetRequest
import io.hiki.core.canvas.CanvasPlacement
import io.hiki.core.canvas.ConnectorEnd
import io.hiki.core.canvas.ConnectorHeads
import io.hiki.core.canvas.ConnectorRoute
import io.hiki.core.canvas.ItemKind
import io.hiki.core.canvas.isPageCardText
import io.hiki.core.canvas.pageCardTarget
import io.hiki.core.model.BlockId
import io.hiki.core.notifications.NotificationTarget
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * C2 and the C1 gaps in the app (docs/canvas.md §4.2, §4.4, §6.2–§6.4): arrows (Arrow tool, side handles, toolbar,
 * reattach, attached while moving, deleted with their items), groups, align, the page picker of the Page card tool, the
 * editor's tools in a card, zooming to a search hit, the palette's commands.
 */
@OptIn(ExperimentalTestApi::class)
class CanvasC2UiTest {
    private val fixture = CanvasFixture("canvas-c2-ui")
    private lateinit var canvas: CanvasState

    @AfterTest
    fun cleanUp() = fixture.close()

    private fun ComposeUiTest.open(withArrows: Boolean = false) {
        val editor = fixture.open(withArrows = withArrows)
        showCanvas(fixture, editor, onCanvas = { canvas = it })
        waitUntil(timeoutMillis = 5_000) { ::canvas.isInitialized && canvas.loaded && canvas.scene.items.size == (if (withArrows) 9 else 7) }
        waitForIdle()
        runOnIdle { canvas.camera.fit(canvas.contentBounds!!, 1000, 740) }
        waitForIdle()
    }

    private fun pointOf(itemId: BlockId, fx: Double = 0.5, fy: Double = 0.5): Offset {
        val rect = canvas.rects.getValue(itemId)
        return Offset(canvas.camera.screenX(rect.x + rect.width * fx), canvas.camera.screenY(rect.y + rect.height * fy))
    }

    private fun ComposeUiTest.clickAt(at: Offset) {
        onNodeWithTag("canvas-screen").performMouseInput { click(at) }
        waitForIdle()
    }

    private fun ComposeUiTest.drag(from: Offset, to: Offset) {
        onNodeWithTag("canvas-screen").performMouseInput {
            moveTo(from)
            press()
            for (step in 1..10) moveTo(from + (to - from) * (step / 10f))
            release()
        }
        waitForIdle()
    }

    private fun ComposeUiTest.awaitStore(condition: () -> Boolean) {
        waitUntil(timeoutMillis = 5_000) { condition() }
        waitForIdle()
    }

    private fun arrows(): List<CanvasPlacement.Item> = fixture.liveBlocks().mapNotNull { fixture.placementOf(it.id) as? CanvasPlacement.Item }.filter { it.kind == ItemKind.Connector }

    @Test
    fun theArrowToolDrawsAnArrowBetweenTwoItems() = runComposeUiTest {
        open()
        onNodeWithTag("canvas-tool-arrow").performClick()
        waitForIdle()
        assertEquals(CanvasTool.Arrow, canvas.tool)
        drag(pointOf(fixture.idea), pointOf(fixture.amber))
        awaitStore { arrows().size == 1 }
        assertEquals(fixture.idea, (arrows().single().connector!!.from as ConnectorEnd.OnItem).item)
        assertEquals(fixture.amber, (arrows().single().connector!!.to as ConnectorEnd.OnItem).item)
        assertEquals(ConnectorRoute.Elbow, arrows().single().connector!!.route, "elbow by default (decided 7)")
        awaitStore { canvas.selection.singleOrNull()?.let(canvas::item)?.type == io.hiki.core.canvas.CanvasItemType.Connector }
        onNodeWithTag("canvas-arrow-toolbar").assertExists()
        assertEquals(CanvasTool.Select, canvas.tool)
    }

    @Test
    fun aSideHandleDrawsAnArrowAndMovingAnItemKeepsItAttached() = runComposeUiTest {
        open()
        clickAt(pointOf(fixture.amber))
        val handle = onNodeWithTag("canvas-arrow-handle-right")
        handle.assertExists()
        val target = pointOf(fixture.pageCard)
        val handleCentre = handle.fetchSemanticsNode().boundsInRoot.center
        handle.performMouseInput {
            moveTo(center)
            press()
            for (step in 1..10) moveTo(center + (target - handleCentre) * (step / 10f))
            release()
        }
        waitForIdle()
        awaitStore { arrows().size == 1 }
        val created = fixture.liveBlocks().single { (fixture.placementOf(it.id) as? CanvasPlacement.Item)?.kind == ItemKind.Connector }.id
        assertEquals(fixture.pageCard, (arrows().single().connector!!.to as ConnectorEnd.OnItem).item)
        // Move the page card: the route's end follows its side.
        val before = canvas.connectorPath(created)!!.end
        drag(pointOf(fixture.pageCard), pointOf(fixture.pageCard) + Offset(0f, 160f))
        awaitStore { canvas.connectorPath(created)!!.end != before }
        val rect = canvas.rects.getValue(fixture.pageCard)
        val end = canvas.connectorPath(created)!!.end
        assertTrue(rect.contains(end.x, end.y) || end.x in rect.x..rect.right || end.y in rect.y..rect.bottom, "ends on the moved card: $end / $rect")
    }

    @Test
    fun theArrowToolbarSetsRouteHeadsAndDashAndDeletingAnItemDeletesItsArrows() = runComposeUiTest {
        open(withArrows = true)
        runOnIdle { canvas.selection = setOf(fixture.arrow) }
        waitForIdle()
        onNodeWithTag("canvas-route-curved").performClick()
        awaitStore { (fixture.placementOf(fixture.arrow) as CanvasPlacement.Item).connector!!.route == ConnectorRoute.Curved }
        onNodeWithTag("canvas-heads-both").performClick()
        awaitStore { (fixture.placementOf(fixture.arrow) as CanvasPlacement.Item).connector!!.heads == ConnectorHeads.Both }
        onNodeWithTag("canvas-dash").performClick()
        awaitStore { (fixture.placementOf(fixture.arrow) as CanvasPlacement.Item).connector!!.dash }
        // Deleting the idea card takes both its arrows along, in one undo step.
        runOnIdle { canvas.select(fixture.idea, extend = false) }
        waitForIdle()
        assertEquals(setOf(fixture.idea), canvas.selection)
        onNodeWithTag("canvas-delete").performClick()
        awaitStore { fixture.block(fixture.arrow)?.deleted == true && fixture.block(fixture.dashedArrow)?.deleted == true && fixture.block(fixture.idea)?.deleted == true }
        runBlocking { canvas.editor.undo() }
        awaitStore { fixture.block(fixture.arrow)?.deleted == false && fixture.block(fixture.dashedArrow)?.deleted == false }
    }

    @Test
    fun clickingAnArrowSelectsItAndItsEndHandleReattaches() = runComposeUiTest {
        open(withArrows = true)
        val path = canvas.connectorPath(fixture.arrow)!!
        // A point of the route that no card covers (arrows run behind cards since C3).
        val open = path.points.zipWithNext().flatMap { (first, second) ->
            (1..19).map { step -> io.hiki.core.canvas.PlanePoint(first.x + (second.x - first.x) * step / 20, first.y + (second.y - first.y) * step / 20) }
        }.first { point -> canvas.boxAt(point.x, point.y)?.let { it.type == io.hiki.core.canvas.CanvasItemType.Frame } != false }
        clickAt(Offset(canvas.camera.screenX(open.x), canvas.camera.screenY(open.y)))
        assertEquals(setOf(fixture.arrow), canvas.selection)
        val endHandle = onNodeWithTag("canvas-arrow-end-end")
        val handleCentre = endHandle.fetchSemanticsNode().boundsInRoot.center
        val target = pointOf(fixture.amber)
        endHandle.performMouseInput {
            moveTo(center)
            press()
            for (step in 1..10) moveTo(center + (target - handleCentre) * (step / 10f))
            release()
        }
        waitForIdle()
        awaitStore { (fixture.placementOf(fixture.arrow) as CanvasPlacement.Item).connector!!.to.let { it is ConnectorEnd.OnItem && it.item == fixture.amber } }
    }

    @Test
    fun groupsSelectAndMoveTogetherAndAlignLinesThemUp() = runComposeUiTest {
        open()
        clickAt(pointOf(fixture.idea))
        runOnIdle { canvas.select(fixture.amber, extend = true) }
        waitForIdle()
        onNodeWithTag("canvas-group").performClick()
        awaitStore { (fixture.placementOf(fixture.idea) as CanvasPlacement.Item).group != null }
        val group = (fixture.placementOf(fixture.idea) as CanvasPlacement.Item).group
        assertEquals(group, (fixture.placementOf(fixture.amber) as CanvasPlacement.Item).group)
        // A click on one selects the group.
        clickAt(Offset(canvas.camera.screenX(100.0), canvas.camera.screenY(700.0)))
        clickAt(pointOf(fixture.amber))
        assertEquals(setOf(fixture.idea, fixture.amber), canvas.selection)
        // Align right: both end at the selection's right edge.
        onNodeWithTag("canvas-align").performClick()
        waitForIdle()
        onNodeWithTag("canvas-align-right").performClick()
        awaitStore { canvas.rects.getValue(fixture.idea).right == canvas.rects.getValue(fixture.amber).right }
        onNodeWithTag("canvas-ungroup").performClick()
        awaitStore { (fixture.placementOf(fixture.idea) as CanvasPlacement.Item).group == null }
    }

    @Test
    fun thePageToolPicksAPageWithThePagePicker() = runComposeUiTest {
        open()
        onNodeWithTag("canvas-tool-page").performClick()
        waitForIdle()
        onNodeWithTag(PAGE_PICKER_FIELD_TAG).assertExists()
        onNodeWithTag(PAGE_PICKER_FIELD_TAG).performTextInput("Onboard")
        waitForIdle()
        onNodeWithTag(PAGE_PICKER_FIELD_TAG).performKeyInput { pressKey(Key.Enter) }
        awaitStore { fixture.liveBlocks().count { isPageCardText(it.text) } == 2 }
        val created = fixture.liveBlocks().single { isPageCardText(it.text) && it.id != fixture.pageCard }
        assertEquals(fixture.linkedId, pageCardTarget(created.text))
        assertTrue(fixture.placementOf(created.id) is CanvasPlacement.Item)
    }

    @Test
    fun aCardBeingEditedGetsTheFormattingBarAndTheSlashMenu() = runComposeUiTest {
        open()
        val card = pointOf(fixture.amber)
        clickAt(card)
        clickAt(card)
        onNodeWithTag("canvas-screen").performMouseInput { doubleClick(card) }
        waitForIdle()
        awaitStore { canvas.editingItemId == fixture.amber && canvas.editor.activeBlockId == fixture.amber }
        runOnIdle { canvas.editor.selectInActiveBlock(fixture.amber, 0, 4) }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasTestTag(CANVAS_FORMATTING_BAR_TAG)).fetchSemanticsNodes().isNotEmpty() }
        // A collapsed caret at the end, then "/": the slash menu at the caret.
        runOnIdle { canvas.editor.selectInActiveBlock(fixture.amber, canvas.editor.blockField.text.length, canvas.editor.blockField.text.length) }
        waitForIdle()
        onNode(isFocused()).performTextInput(" /")
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasTestTag(INLINE_MENU_TAG)).fetchSemanticsNodes().isNotEmpty() }
        // Esc closes the menu first, the card stays edited.
        onNode(isFocused()).performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        assertEquals(fixture.amber, canvas.editingItemId)
    }

    @Test
    fun aSearchHitOrItemLinkZoomsToTheItemAndThePaletteCommandsWork() = runComposeUiTest {
        open()
        runOnIdle { canvas.camera.zoomTo(0.3f) }
        waitForIdle()
        InboxPageTargets.request(PageTargetRequest("", fixture.canvasId.value, NotificationTarget(blockId = fixture.ideaMore.value), serial = 4242))
        waitUntil(timeoutMillis = 5_000) { canvas.selection == setOf(fixture.idea) }
        waitUntil(timeoutMillis = 5_000) { canvas.camera.zoom >= 0.9f }
        val commands = assertNotNull(ActiveCanvas.current)
        assertTrue(commands.hasSelection)
        runOnIdle { commands.zoomToFit() }
        waitForIdle()
        assertTrue(canvas.camera.zoom < 0.9f)
        assertNull(InboxPageTargets.pending.value)
    }

    @Test
    fun limitsGiveAFriendlyMessage() {
        assertEquals("This canvas is full: it holds at most 5,000 items. Delete some to add more.", friendlyRefusal("a canvas holds at most 5000 items"))
        assertTrue("arrows" in friendlyRefusal("a canvas holds at most 2000 arrows"))
    }
}
