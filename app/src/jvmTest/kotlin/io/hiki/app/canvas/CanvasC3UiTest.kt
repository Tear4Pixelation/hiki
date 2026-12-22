package io.hiki.app.canvas

import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.click
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.embeds.EMBED_CONFIRM_TAG
import io.hiki.app.embeds.EMBED_WHOLE_PAGE_TAG
import io.hiki.app.editor.select.PAGE_PICKER_FIELD_TAG
import io.hiki.app.theme.HikiTheme
import io.hiki.core.canvas.CanvasPlacement
import io.hiki.core.embeds.EmbedConfigCodec
import io.hiki.core.model.BlockId
import io.hiki.core.operations.Change
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * C3 and the C2 follow-ups (docs/canvas.md §2.2, §5, §6.3): embed cards with their source's live blocks, the Embed tool
 * through the embed pickers, a canvas as an embed source picked on its plane, arrows behind cards, a one-line arrow
 * label, an arrow to a deleted item, the elbow's bend handle.
 */
@OptIn(ExperimentalTestApi::class)
class CanvasC3UiTest {
    private val fixture = CanvasFixture("canvas-c3-ui")
    private lateinit var canvas: CanvasState

    @AfterTest
    fun cleanUp() = fixture.close()

    private fun ComposeUiTest.open(withArrows: Boolean = false, withEmbed: Boolean = false) {
        val editor = fixture.open(withArrows = withArrows, withEmbed = withEmbed)
        showCanvas(fixture, editor, onCanvas = { canvas = it })
        val items = 7 + (if (withArrows) 2 else 0) + (if (withEmbed) 1 else 0)
        waitUntil(timeoutMillis = 5_000) { ::canvas.isInitialized && canvas.loaded && canvas.scene.items.size == items }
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

    private fun ComposeUiTest.awaitStore(condition: () -> Boolean) {
        waitUntil(timeoutMillis = 5_000) { condition() }
        waitForIdle()
    }

    @Test
    fun anEmbedCardShowsItsSourcesBlocksAndSelectsLikeAnyCard() = runComposeUiTest {
        open(withEmbed = true)
        assertEquals(io.hiki.core.canvas.CanvasItemType.Embed, canvas.item(fixture.embedCard)!!.type)
        // At Full (≥ 60 %) the card is the live embed card.
        runOnIdle {
            canvas.camera.zoomTo(0.9f)
            val rect = canvas.rects.getValue(fixture.embedCard)
            canvas.camera.centreOn(rect.centerX, rect.centerY, 1000, 740)
        }
        waitForIdle()
        onNodeWithTag("canvas-embed-${fixture.embedCard.value}").assertExists()
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("Welcome: three steps to a first page", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        // Not edited: a click selects the card (the canvas has the pointer).
        clickAt(pointOf(fixture.embedCard))
        assertEquals(setOf(fixture.embedCard), canvas.selection)
        onNodeWithTag("canvas-copy-embed").assertExists()
        // Its height is the live card's.
        awaitStore { canvas.measuredHeights[fixture.embedCard] != null }
    }

    @Test
    fun theEmbedToolEmbedsAWholePageAsACard() = runComposeUiTest {
        open()
        onNodeWithTag("canvas-tool-embed").performClick()
        waitForIdle()
        onNodeWithTag(PAGE_PICKER_FIELD_TAG).performTextInput("Onboard")
        waitForIdle()
        onNodeWithTag(PAGE_PICKER_FIELD_TAG).performKeyInput { pressKey(Key.Enter) }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasTestTag(EMBED_WHOLE_PAGE_TAG)).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag(EMBED_WHOLE_PAGE_TAG).performClick()
        waitForIdle()
        onNodeWithTag(EMBED_CONFIRM_TAG).performClick()
        awaitStore { fixture.liveBlocks().any { EmbedConfigCodec.isEmbedText(it.text) } }
        val created = fixture.liveBlocks().single { EmbedConfigCodec.isEmbedText(it.text) }
        assertEquals(fixture.linkedId, EmbedConfigCodec.parse(created.text)!!.source.pageId)
        assertTrue(fixture.placementOf(created.id) is CanvasPlacement.Item)
    }

    @Test
    fun aCanvasSourceIsPickedOnItsPlaneOneCardWhole() = runComposeUiTest {
        val editor = fixture.open()
        var picked: List<BlockId>? = null
        var pickerState: CanvasState? = null
        val picker = AppCanvasSourcePicker(fixture.editing.editorStore, canvasPage = { it == fixture.canvasId }, pageTitle = { fixture.titles[it] }, onState = { pickerState = it })
        setContent {
            HikiTheme {
                androidx.compose.foundation.layout.Box(Modifier.size(1000.dp, 740.dp)) {
                    picker.Picker(editor, embedsHost = fixture.linkedId, onPick = { picked = it }, onCancel = {})
                }
            }
        }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasTestTag("canvas-pick-bar")).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag("canvas-tool-select").assertDoesNotExist()
        // The two-block card: clicked, embedded whole.
        waitUntil(timeoutMillis = 5_000) { pickerState?.loaded == true && pickerState!!.scene.items.size == 7 }
        val state = pickerState!!
        runOnIdle { state.camera.fit(state.contentBounds!!, 1000, 740) }
        waitForIdle()
        val rect = state.rects.getValue(fixture.idea)
        onNodeWithTag("canvas-screen").performMouseInput { click(Offset(state.camera.screenX(rect.centerX), state.camera.screenY(rect.centerY))) }
        waitForIdle()
        onNodeWithTag("canvas-pick-embed").performClick()
        waitForIdle()
        assertEquals(listOf(fixture.idea, fixture.ideaMore), picked)
    }

    @Test
    fun arrowsAreBehindCardsAndALabelIsOneLine() = runComposeUiTest {
        open(withArrows = true)
        // The "feeds" arrow runs behind the finding card: a click there selects the card.
        val path = canvas.connectorPath(fixture.arrow)!!
        val findingRect = canvas.rects.getValue(fixture.finding)
        val crossing = path.points.zipWithNext().first { (first, second) -> first.y == second.y && first.y in findingRect.y..findingRect.bottom }
        clickAt(Offset(canvas.camera.screenX(findingRect.centerX), canvas.camera.screenY(crossing.first.y)))
        assertEquals(setOf(fixture.finding), canvas.selection)
        // Typing in the label: Enter ends it, no second block.
        val before = fixture.liveBlocks().size
        runOnIdle { canvas.selection = setOf(fixture.arrow) }
        waitForIdle()
        // The label sits behind the finding card here: open it from the arrow toolbar.
        onNodeWithTag("canvas-arrow-label").performClick()
        awaitStore { canvas.editingItemId == fixture.arrow && canvas.editor.activeBlockId == fixture.arrow }
        onNode(isFocused()).performTextInput(" more")
        onNode(isFocused()).performKeyInput { pressKey(Key.Enter) }
        awaitStore { canvas.editingItemId == null }
        awaitStore { fixture.block(fixture.arrow)!!.text == "feeds more" }
        assertEquals(before, fixture.liveBlocks().size)
    }

    @Test
    fun anArrowToADeletedItemShowsReattachAndTheBendHandleMovesTheElbow() = runComposeUiTest {
        open(withArrows = true)
        // The bend: drag the middle segment of the "feeds" elbow.
        runOnIdle { canvas.selection = setOf(fixture.arrow) }
        waitForIdle()
        onNodeWithTag("canvas-arrow-bend").performMouseInput {
            moveTo(center)
            press()
            for (step in 1..8) moveTo(center + Offset(6f * step, 0f))
            release()
        }
        waitForIdle()
        awaitStore { (fixture.placementOf(fixture.arrow) as CanvasPlacement.Item).connector!!.mid != 0.5 }
        // The idea card deleted elsewhere (its arrows stay): dashed to its last place, with Reattach.
        runBlocking { fixture.store.writer.submit(listOf(Change.BlockDelete(fixture.idea), Change.BlockDelete(fixture.ideaMore))) }
        awaitStore { canvas.item(fixture.idea) == null }
        val path = canvas.connectorPath(fixture.arrow)!!
        assertTrue(path.endGone)
        onNodeWithTag("canvas-reattach-${fixture.arrow.value}").performClick()
        waitForIdle()
        assertEquals(setOf(fixture.arrow), canvas.selection)
        assertNull(canvas.item(fixture.idea))
    }
}
