package io.hiki.app.databases

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.editor.PageEditor
import io.hiki.app.theme.HikiTheme
import io.hiki.core.databases.BlockHeight
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The height handle and the column resize handle follow the pointer frame by frame (ui-databases.md "Height",
 * "Columns: reorder, resize, hide"): a drag in small steps moves the edge and the handle monotonically, exactly with the
 * pointer (within the whole-dp rounding), never back and forth; holding still moves nothing; no tooltip while held, on
 * mouse and on touch (long press). Every sample is taken after one frame.
 */
@OptIn(ExperimentalTestApi::class)
class DatabaseResizeHandleTest {

    private val heightTooltip = "Drag to change the height · double-click to reset"

    private fun ComposeUiTest.show(fixture: DatabasesFixture) {
        setContent {
            HikiTheme(darkTheme = false) {
                PageEditor(
                    editor = fixture.editor,
                    pageTitle = { "Grades" },
                    onOpenPage = {},
                    onHistoryShortcut = { false },
                    contentPadding = PaddingValues(16.dp),
                    linkablePages = emptyList(),
                    storedTitle = "Grades",
                    modifier = Modifier.size(1200.dp, 1400.dp),
                    header = {},
                )
            }
        }
        waitUntil(timeoutMillis = 10_000) { fixture.block.result.rows.size == 5 }
        runOnIdle { fixture.block.selectView(fixture.allSlot) }
        waitForIdle()
    }

    /** Unclipped layout bounds in the root. */
    private fun SemanticsNode.bounds(): Rect = layoutInfo.coordinates.let { coordinates ->
        Rect(coordinates.positionInRoot(), coordinates.size.let { Size(it.width.toFloat(), it.height.toFloat()) })
    }

    private fun ComposeUiTest.heightHandle(): SemanticsNodeInteraction = onNodeWithTag(DATABASE_HEIGHT_HANDLE_TAG, useUnmergedTree = true)

    private fun ComposeUiTest.tooltipShown(text: String) = onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()

    /** One sample per frame: the value under test (dp) and where the handle is (dp), against the pointer (dp). */
    private data class Sample(val value: Float, val handle: Float, val pointer: Float)

    /**
     * Checks a run of samples: the value and the handle never step against [direction] (no back and forth), and the
     * handle keeps its offset to the pointer within [tolerance] dp (it follows the pointer, it does not lag or jump).
     */
    private fun assertFollows(label: String, samples: List<Sample>, direction: Int, tolerance: Float) {
        val offset = samples.first().handle - samples.first().pointer
        samples.zipWithNext().forEachIndexed { index, (before, after) ->
            assertTrue((after.value - before.value) * direction >= -0.01f, "$label: value went back at frame ${index + 1}: ${before.value} → ${after.value}\n$samples")
            assertTrue((after.handle - before.handle) * direction >= -0.01f, "$label: handle went back at frame ${index + 1}: ${before.handle} → ${after.handle}\n$samples")
        }
        for ((index, sample) in samples.withIndex()) {
            val drift = sample.handle - sample.pointer - offset
            assertTrue(kotlin.math.abs(drift) <= tolerance, "$label: frame $index, handle ${sample.handle} dp is ${drift} dp off the pointer ${sample.pointer} dp\n$samples")
        }
    }

    private fun assertStill(label: String, samples: List<Sample>) {
        val first = samples.first()
        for ((index, sample) in samples.withIndex()) {
            assertEquals(first.value, sample.value, "$label: value moved at frame $index while held still\n$samples")
            assertEquals(first.handle, sample.handle, "$label: handle moved at frame $index while held still\n$samples")
        }
    }

    @Test
    fun heightHandleFollowsAMouseDragFrameByFrame() = runComposeUiTest {
        DatabasesFixture().open().use { fixture ->
            show(fixture)
            runOnIdle { fixture.block.setHeight(BlockHeight.Fixed(300)) }
            waitForIdle()
            val px = density.density
            val start = heightHandle().fetchSemanticsNode().bounds()
            var pointer = start.center.y / px
            fun sample() = Sample(fixture.block.gridHeightPx / px, heightHandle().fetchSemanticsNode().bounds().center.y / px, pointer)

            mainClock.autoAdvance = false
            heightHandle().performMouseInput { moveTo(center); press() }
            // Held still past the long-press timeout: nothing moves, no tooltip.
            val held = List(40) { mainClock.advanceTimeByFrame(); assertTrue(!tooltipShown(heightTooltip), "tooltip while pressed"); sample() }
            assertStill("mouse press held", held)

            // Past the 3 dp drag threshold, then down in 1.5 dp steps (finer than the dp rounding), one per frame.
            heightHandle().performMouseInput { moveBy(Offset(0f, 4f * px)) }
            pointer += 4f
            mainClock.advanceTimeByFrame()
            val down = mutableListOf(sample())
            repeat(48) {
                heightHandle().performMouseInput { moveBy(Offset(0f, 1.5f * px)) }
                pointer += 1.5f
                mainClock.advanceTimeByFrame()
                assertTrue(!tooltipShown(heightTooltip), "tooltip while dragging")
                down += sample()
            }
            assertFollows("mouse drag down", down, direction = 1, tolerance = 0.5f)
            assertEquals(72f, down.last().value - down.first().value, 0.51f, "height after 72 dp of travel")

            // Held still mid-drag (the relayout's synthetic moves must not shift anything).
            val stillMid = List(30) { mainClock.advanceTimeByFrame(); sample() }
            assertStill("mouse held after drag", stillMid)

            val up = mutableListOf(sample())
            repeat(30) {
                heightHandle().performMouseInput { moveBy(Offset(0f, -2f * px)) }
                pointer -= 2f
                mainClock.advanceTimeByFrame()
                up += sample()
            }
            assertFollows("mouse drag up", up, direction = -1, tolerance = 0.5f)
            heightHandle().performMouseInput { release() }
            mainClock.autoAdvance = true
            waitForIdle()
            val height = fixture.block.config.height
            assertIs<BlockHeight.Fixed>(height)
            assertEquals(316, height.px, "300 dp + 4 dp + 72 dp − 60 dp")
            println("height mouse samples, down (grid dp, handle centre dp, pointer dp): " + down.joinToString { "%.1f/%.1f/%.1f".format(it.value, it.handle, it.pointer) })
            println("height mouse samples, up: " + up.joinToString { "%.1f/%.1f/%.1f".format(it.value, it.handle, it.pointer) })
        }
    }

    @Test
    fun heightHandleFollowsATouchLongPressDragFrameByFrame() = runComposeUiTest {
        DatabasesFixture().open().use { fixture ->
            show(fixture)
            runOnIdle { fixture.block.setHeight(BlockHeight.Fixed(300)) }
            waitForIdle()
            val px = density.density
            var pointer = heightHandle().fetchSemanticsNode().bounds().center.y / px
            fun sample() = Sample(fixture.block.gridHeightPx / px, heightHandle().fetchSemanticsNode().bounds().center.y / px, pointer)

            mainClock.autoAdvance = false
            heightHandle().performTouchInput { down(center) }
            // A long press (past the 500 ms timeout): no movement and no tooltip.
            val held = List(60) { mainClock.advanceTimeByFrame(); assertTrue(!tooltipShown(heightTooltip), "tooltip on the long press"); sample() }
            assertStill("touch long press", held)

            heightHandle().performTouchInput { moveBy(Offset(0f, 4f * px)) }
            pointer += 4f
            mainClock.advanceTimeByFrame()
            val drag = mutableListOf(sample())
            repeat(40) {
                heightHandle().performTouchInput { moveBy(Offset(0f, 1.5f * px)) }
                pointer += 1.5f
                mainClock.advanceTimeByFrame()
                assertTrue(!tooltipShown(heightTooltip), "tooltip while dragging by touch")
                drag += sample()
            }
            assertFollows("touch drag down", drag, direction = 1, tolerance = 0.5f)
            val still = List(30) { mainClock.advanceTimeByFrame(); sample() }
            assertStill("touch held after drag", still)
            heightHandle().performTouchInput { up() }
            mainClock.autoAdvance = true
            waitForIdle()
            assertEquals(BlockHeight.Fixed(364), fixture.block.config.height)
            println("height touch samples (grid dp, handle centre dp, pointer dp): " + drag.joinToString { "%.1f/%.1f/%.1f".format(it.value, it.handle, it.pointer) })
        }
    }

    @Test
    fun columnResizeHandleFollowsTheDragFrameByFrame() = runComposeUiTest {
        DatabasesFixture().open().use { fixture ->
            show(fixture)
            val px = density.density
            // The handles left to right: Title's, then the first shown column's (semantics order is not layout order).
            val handles = onAllNodesWithTag(DATABASE_RESIZE_HANDLE_TAG, useUnmergedTree = true)
            val columnIndex = handles.fetchSemanticsNodes().withIndex().sortedBy { it.value.bounds().center.x }[1].index
            fun handle() = handles[columnIndex]
            fun width() = fixture.block.activeView.shownColumns().first().width.toFloat()
            val startWidth = runOnIdle { width() }
            var pointer = handle().fetchSemanticsNode().bounds().center.x / px
            fun sample() = Sample(width(), handle().fetchSemanticsNode().bounds().center.x / px, pointer)

            mainClock.autoAdvance = false
            handle().performMouseInput { moveTo(center); press() }
            val held = List(30) { mainClock.advanceTimeByFrame(); sample() }
            assertStill("column press held", held)

            val widen = mutableListOf(sample())
            repeat(40) {
                handle().performMouseInput { moveBy(Offset(1.5f * px, 0f)) }
                pointer += 1.5f
                mainClock.advanceTimeByFrame()
                widen += sample()
            }
            assertFollows("column widen", widen, direction = 1, tolerance = 0.5f)
            val still = List(30) { mainClock.advanceTimeByFrame(); sample() }
            assertStill("column held after drag", still)

            val narrow = mutableListOf(sample())
            repeat(20) {
                handle().performMouseInput { moveBy(Offset(-2f * px, 0f)) }
                pointer -= 2f
                mainClock.advanceTimeByFrame()
                narrow += sample()
            }
            assertFollows("column narrow", narrow, direction = -1, tolerance = 0.5f)
            handle().performMouseInput { release() }
            mainClock.autoAdvance = true
            waitForIdle()
            assertEquals(startWidth + 60f - 40f, width(), "the stored width after 60 dp right and 40 dp left")
            println("column samples, widen (width dp, handle centre dp, pointer dp): " + widen.joinToString { "%.1f/%.1f/%.1f".format(it.value, it.handle, it.pointer) })
            println("column samples, narrow: " + narrow.joinToString { "%.1f/%.1f/%.1f".format(it.value, it.handle, it.pointer) })
        }
    }
}
