package io.hiki.app.editor

import io.hiki.core.markdown.Table
import io.hiki.core.markdown.TableMarkdown
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Raw table offsets ↔ cell positions (RTC R4: carets in table cells), escapes and padding included. */
class TableCaretMapTest {
    private val table = Table.empty(columns = 2, rows = 2)
        .withCell(0, 0, "Name").withCell(0, 1, "Notes")
        .withCell(1, 0, "a|b").withCell(1, 1, "one\ntwo")
    private val text = TableMarkdown.render(table)

    @Test
    fun everyCellOffsetRoundTrips() {
        for (row in 0 until table.rowCount) {
            for (column in 0 until table.columnCount) {
                val cell = table.cell(row, column)
                for (offset in 0..cell.length) {
                    val raw = TableCaretMap.rawOffsetOf(text, row, column, offset)!!
                    assertEquals(TableCaretMap.CellPosition(row, column, offset), TableCaretMap.cellAt(text, raw), "$row/$column/$offset in\n$text")
                }
            }
        }
    }

    @Test
    fun escapesCountAsOneCharacterAndPaddingSnapsToTheCell() {
        val pipe = TableCaretMap.rawOffsetOf(text, 1, 0, 1)!!
        assertEquals("\\|", text.substring(pipe, pipe + 2))
        val lineBreak = TableCaretMap.rawOffsetOf(text, 1, 1, 3)!!
        assertEquals("<br>", text.substring(lineBreak, lineBreak + 4))
        // Inside `<br>`: before the line break.
        assertEquals(TableCaretMap.CellPosition(1, 1, 3), TableCaretMap.cellAt(text, lineBreak + 2))
        // In the padding after a short cell: the cell's end.
        val nameEnd = TableCaretMap.rawOffsetOf(text, 0, 0, 4)!!
        assertEquals(TableCaretMap.CellPosition(0, 0, 4), TableCaretMap.cellAt(text, nameEnd + 1))
        // The delimiter row holds no caret; no such cell.
        assertNull(TableCaretMap.cellAt(text, text.indexOf("---") + 1))
        assertNull(TableCaretMap.rawOffsetOf(text, 5, 0, 0))
    }
}
