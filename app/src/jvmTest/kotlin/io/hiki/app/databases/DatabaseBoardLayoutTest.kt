package io.hiki.app.databases

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.editor.PageEditor
import io.hiki.app.theme.HikiTheme
import io.hiki.core.databases.BlockHeight
import kotlin.test.Test
import kotlin.test.assertTrue

/** The board's layout in the block: the "All rows" size mode, the scrollbar and the summary line. */
@OptIn(ExperimentalTestApi::class)
class DatabaseBoardLayoutTest {

    /** Unclipped layout bounds (`boundsInRoot` is cut by the editor's viewport). */
    private fun SemanticsNode.bounds(): Rect = layoutInfo.coordinates.let { coordinates ->
        Rect(coordinates.positionInRoot(), Size(coordinates.size.width.toFloat(), coordinates.size.height.toFloat()))
    }

    private fun ComposeUiTest.showEditor(fixture: DatabasesFixture, height: Int = 1000) {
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
                    modifier = Modifier.size(1200.dp, height.dp),
                    header = {},
                )
            }
        }
        waitUntil(timeoutMillis = 10_000) { fixture.block.result.rows.size == 5 }
        runOnIdle { fixture.block.selectView(fixture.boardSlot) }
        waitForIdle()
    }

    private fun ComposeUiTest.columnAndCards(label: String, cardKeys: List<String>): Pair<Rect, List<Rect>> {
        val column = onNodeWithTag("$BOARD_COLUMN_TAG-$label").fetchSemanticsNode().bounds()
        val cards = cardKeys.map { onNodeWithTag("database-card-$it").fetchSemanticsNode().bounds() }
        return column to cards
    }

    /** The summary line's content (its texts and icons) is centred vertically in its container, in a table and a board. */
    @Test
    fun summaryLineIsCentredVerticallyInItsContainer() = runComposeUiTest {
        DatabasesFixture().open().use { fixture ->
            showEditor(fixture)
            fun assertCentred(state: String) {
                val summary = onNodeWithTag(DATABASE_SUMMARY_TAG, useUnmergedTree = true).fetchSemanticsNode()
                val container = summary.bounds()
                val children = summary.children.map { it.bounds() }
                assertTrue(children.isNotEmpty(), "$state: summary has content")
                val contentCentre = (children.minOf { it.top } + children.maxOf { it.bottom }) / 2f
                assertTrue(kotlin.math.abs(contentCentre - container.center.y) <= 0.5f, "$state: content centre $contentCentre vs container centre ${container.center.y}")
            }
            assertCentred("board")
            runOnIdle { fixture.block.selectView(fixture.allSlot) }
            waitForIdle()
            assertCentred("table")
        }
    }

    /** "All rows": no column is cut off, every card sits fully inside its column, which grows to hold them. */
    @Test
    fun allRowsShowsEveryCardOfEveryColumn() = runComposeUiTest {
        DatabasesFixture().open().use { fixture ->
            showEditor(fixture, height = 300)
            runOnIdle { fixture.block.setHeight(BlockHeight.All) }
            waitForIdle()
            val groups = fixture.block.result.groups!!
            for (group in groups.filter { it.rows.isNotEmpty() }) {
                val label = if (group.noValue) "No value" else group.label
                val (column, cards) = columnAndCards(label, group.rows.map { it.key })
                for (card in cards) {
                    assertTrue(card.height > 20f, "$label: card has height ${card.height}")
                    assertTrue(card.bottom <= column.bottom + 1f, "$label: card bottom ${card.bottom} inside column bottom ${column.bottom}")
                }
            }
        }
    }
}
