package io.hiki.app.iterations

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import io.hiki.app.canvas.CanvasFixture
import io.hiki.app.theme.HikiTheme
import io.hiki.core.canvas.CanvasAt
import io.hiki.core.canvas.CanvasJson
import io.hiki.core.canvas.CanvasPlacement
import io.hiki.core.canvas.PageLayout
import io.hiki.core.iterations.IterationDiff
import io.hiki.core.iterations.Snapshot
import io.hiki.core.iterations.SnapshotBlock
import io.hiki.core.model.BlockId
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A canvas page's old iteration and comparison on the canvas (docs/ui-iterations.md §5.1): the comparison's cards and
 * marks from the core diff (added, changed, removed, moved with its old place), and the plane read only with the
 * marks and per-card restore. Screenshots: [IterationCanvasScreenshotTest].
 */
@OptIn(ExperimentalTestApi::class)
class IterationCanvasTest {
    private val fixture = CanvasFixture("iterations-canvas")

    @AfterTest
    fun tearDown() = fixture.close()

    internal fun snapshot(blocks: List<SnapshotBlock>) = Snapshot(pageId = fixture.canvasId, title = "Product brainstorm", layout = PageLayout.Canvas, blocks = blocks)

    /** The fixture's canvas then, and now: the idea card moved, the amber card reworded, the page card removed, one card added. */
    internal fun sides(): Pair<Snapshot, Snapshot> {
        fixture.open()
        val then = fixture.liveBlocks().map { SnapshotBlock(it.id, it.text, it.canvas) }
        val moved = (CanvasJson.parse(then.first { it.id == fixture.idea }.canvas) as CanvasPlacement.Item).let { it.copy(at = CanvasAt(null, it.at.x, it.at.y + 360.0)) }
        val added = SnapshotBlock(BlockId("added-card"), "Ask design for a review", CanvasJson.encode(
            (CanvasJson.parse(then.first { it.id == fixture.amber }.canvas) as CanvasPlacement.Item).copy(at = CanvasAt(null, 1100.0, 260.0), color = null),
        ))
        val now = then.filter { it.id != fixture.pageCard }.map { block ->
            when (block.id) {
                fixture.idea -> block.copy(canvas = CanvasJson.encode(moved))
                fixture.amber -> block.copy(text = "Ship C1 before the January release")
                else -> block
            }
        } + added
        return snapshot(then) to snapshot(now)
    }

    @Test
    fun theComparisonMarksAddedChangedRemovedAndMovedCards() {
        val (then, now) = sides()
        val comparison = canvasComparison(fixture.canvasId, IterationDiff.diff(then, now))
        assertEquals(CardChange.Moved, comparison.marks[fixture.idea]?.change)
        assertNotNull(comparison.marks[fixture.idea]?.oldRect, "a moved card knows its old place")
        assertEquals(CardChange.Changed, comparison.marks[fixture.amber]?.change)
        assertEquals(CardChange.Removed, comparison.marks[fixture.pageCard]?.change)
        assertEquals(CardChange.Added, comparison.marks[BlockId("added-card")]?.change)
        assertEquals(null, comparison.marks[fixture.frame], "unchanged cards have no mark")
        // The removed card is on the plane where it was; the added one too.
        assertTrue(comparison.blocks.any { it.id == fixture.pageCard } && comparison.blocks.any { it.id == BlockId("added-card") })
    }

    @Composable
    internal fun Comparison(comparison: CanvasComparison, touch: Boolean, onRestore: (BlockId) -> Unit) {
        IterationCanvas(
            editing = fixture.editing,
            pageId = fixture.canvasId,
            blocks = comparison.blocks,
            marks = comparison.marks,
            onRestore = onRestore,
            touch = touch,
            pageTitle = { fixture.titles[it] },
            onOpenPage = {},
            onHistoryShortcut = { false },
            linkablePages = emptyList(),
            modifier = Modifier.fillMaxSize(),
        )
    }

    @Test
    fun thePlaneShowsTheMarksAndRestoresOneCard() = runDesktopComposeUiTest(width = 1280, height = 800) {
        val (then, now) = sides()
        val comparison = canvasComparison(fixture.canvasId, IterationDiff.diff(then, now))
        val restored = ArrayList<BlockId>()
        setContent { HikiTheme(darkTheme = false) { Comparison(comparison, touch = false) { restored.add(it) } } }
        waitUntil(timeoutMillis = 10_000) { onAllNodesWithTag(IterationsTestTags.CARD_MARK).fetchSemanticsNodes().size == 4 }
        for (label in listOf("Added", "Changed", "Removed", "Moved")) onNodeWithText(label).assertExists()
        // The app's canvas renderer draws the plane (its cards' text is drawn, not semantics; see the screenshots).
        onNodeWithTag("canvas-screen").assertExists()
        assertEquals(4, onAllNodesWithTag(IterationsTestTags.CARD_RESTORE).fetchSemanticsNodes().size)
        onAllNodesWithTag(IterationsTestTags.CARD_RESTORE)[0].performClick()
        waitForIdle()
        assertEquals(1, restored.size)
        assertTrue(restored.single() in comparison.marks.keys)
        assertEquals(fixture.liveBlocks().map { it.text }.toSet(), then.blocks.map { it.text }.toSet(), "the live page is untouched")
        // The old plane never takes over the page's remembered viewport (it is saved after 600 ms of stillness).
        Thread.sleep(900)
        waitForIdle()
        assertEquals(null, io.hiki.app.canvas.CanvasViewports.of(fixture.canvasId))
    }
}
