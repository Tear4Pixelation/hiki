package io.hiki.core.markdown

import io.hiki.core.editing.BlockEditing
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.ordering.FractionalIndex
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Table blocks (docs/ui-tables.md): GFM parsing, the canonical form, edits and lists in cells. */
class TableMarkdownTest {
    private val sample = """
        | Item    | Cost | Booked |
        | ------- | ---: | :----: |
        | Flights | 412  | yes    |
        | Hotel   | 285  | no     |
    """.trimIndent()

    @Test
    fun detectsTables() {
        assertTrue(TableMarkdown.isTable(sample))
        assertEquals(BlockKind.Table, BlockSyntax.of(sample).kind)
        assertTrue(TableMarkdown.isTable("| a |\n|---|"))
        assertFalse(TableMarkdown.isTable("| a |"), "no delimiter row")
        assertFalse(TableMarkdown.isTable("| a | b |\n| --- |"), "delimiter cells must match the header")
        assertFalse(TableMarkdown.isTable("a | b\n--- | ---"), "the first line must start with a pipe")
        assertFalse(TableMarkdown.isTable("| pipes | in prose\nnext line"))
        assertEquals(BlockKind.Paragraph, BlockSyntax.of("| pipes | in prose").kind)
    }

    @Test
    fun parsesCellsAndAlignment() {
        val table = TableMarkdown.parse(sample)!!
        assertEquals(listOf(ColumnAlignment.Start, ColumnAlignment.End, ColumnAlignment.Center), table.alignments)
        assertEquals(listOf("Item", "Cost", "Booked"), table.rows[0])
        assertEquals("285", table.cell(2, 1))
    }

    @Test
    fun rendersTheCanonicalForm() {
        val table = TableMarkdown.parse(sample)!!
        assertEquals(
            """
            | Item    | Cost | Booked |
            | ------- | ---: | :----: |
            | Flights |  412 |  yes   |
            | Hotel   |  285 |   no   |
            """.trimIndent(),
            TableMarkdown.render(table),
        )
        assertEquals(table, TableMarkdown.parse(TableMarkdown.render(table)))
    }

    @Test
    fun escapesPipesAndLineBreaks() {
        val table = Table.empty(2, 2).withCell(1, 0, "a | b").withCell(1, 1, "- one\n- two")
        val text = TableMarkdown.render(table)
        assertTrue("a \\| b" in text)
        assertTrue("- one<br>- two" in text)
        assertEquals(table, TableMarkdown.parse(text))
        assertEquals("x\ny", TableMarkdown.unescapeCell("x<BR/>y"))
    }

    @Test
    fun readsLenientlyLikeGfm() {
        val table = TableMarkdown.parse("| a | b |\n|---|---|\nonly one\n| 1 | 2 | 3 |")!!
        assertEquals(listOf("only one", ""), table.rows[1])
        assertEquals(listOf("1", "2"), table.rows[2])
    }

    @Test
    fun sourceErrorsSayWhatIsWrong() {
        assertFailsWith<TableSyntaxError> { TableMarkdown.parseOrThrow("| a |") }
        val error = assertFailsWith<TableSyntaxError> { TableMarkdown.parseOrThrow("| a | b |\n| bad |") }
        assertTrue("(2)" in error.message!!)
    }

    @Test
    fun rowEdits() {
        val table = TableMarkdown.parse(sample)!!
        assertEquals(4, table.insertingRow(0).rowCount)
        assertEquals(listOf("", "", ""), table.insertingRow(0).rows[1])
        assertEquals("Hotel", table.movingRow(2, 1).cell(1, 0))
        assertEquals(table, table.movingRow(0, 2), "the header stays")
        assertEquals(table.rows[1], table.duplicatingRow(1).rows[2])
        assertEquals(2, table.deletingRow(1).rowCount)
        assertEquals(2, table.deletingRow(1).deletingRow(1).rowCount, "one body row stays")
    }

    @Test
    fun columnEdits() {
        val table = TableMarkdown.parse(sample)!!
        val inserted = table.insertingColumn(1)
        assertEquals(listOf("Item", "", "Cost", "Booked"), inserted.rows[0])
        assertEquals(ColumnAlignment.Start, inserted.alignments[1])
        val moved = table.movingColumn(0, 2)
        assertEquals(listOf("Cost", "Booked", "Item"), moved.rows[0])
        assertEquals(listOf(ColumnAlignment.End, ColumnAlignment.Center, ColumnAlignment.Start), moved.alignments)
        assertEquals(2, table.deletingColumn(0).columnCount)
        assertEquals(1, Table.empty(1, 2).deletingColumn(0).columnCount)
        assertEquals(listOf("Item", "", ""), table.clearingColumn(0).rows.map { it[0] })
    }

    @Test
    fun sortsNaturallyWithEmptyCellsLast() {
        val table = Table(listOf(ColumnAlignment.Start), listOf(listOf("h"), listOf("€ 39"), listOf(""), listOf("€ 412"), listOf("€ 9")))
        assertEquals(listOf("h", "€ 9", "€ 39", "€ 412", ""), table.sortedBy(0, descending = false).rows.map { it[0] })
        assertEquals("h", table.sortedBy(0, descending = true).rows[0][0])
    }

    @Test
    fun rangesPasteAndCopy() {
        val table = Table.empty(2, 2)
        val pasted = table.pasting(1, 1, Table.gridFromTsv("a\tb\nc\td\n")!!)
        assertEquals(3, pasted.columnCount)
        assertEquals(3, pasted.rowCount)
        assertEquals("d", pasted.cell(2, 2))
        assertEquals("a\tb\nc\td", pasted.rangeAsTsv(1, 1, 2, 2))
        assertEquals("", pasted.clearingRange(2, 2, 1, 1).cell(1, 1))
        assertNull(Table.gridFromTsv("no tabs"))
    }

    @Test
    fun listsInCellsContinueAndEnd() {
        assertEquals(TableCellLists.Edited("- a\n- ", 6), TableCellLists.enter("- a", 3))
        assertEquals(TableCellLists.Edited("1. a\n2. ", 8), TableCellLists.enter("1. a", 4))
        assertEquals(TableCellLists.Edited("- [x] a\n- [ ] ", 14), TableCellLists.enter("- [x] a", 7))
        assertEquals(TableCellLists.Edited("- a\n", 4), TableCellLists.enter("- a\n- ", 6), "an empty item ends the list")
        assertNull(TableCellLists.enter("plain", 5), "Enter on a plain line goes to the cell below")
        assertEquals(TableCellLists.Edited("- a\n  - b", 9), TableCellLists.indent("- a\n- b", 7, outdent = false))
        assertEquals(TableCellLists.Edited("- a\n- b", 7), TableCellLists.indent("- a\n  - b", 9, outdent = true))
        assertNull(TableCellLists.indent("- a", 3, outdent = true))
        assertEquals("x\n- [x] done", TableCellLists.toggleCheckbox("x\n- [ ] done", 1))
    }

    @Test
    fun tablesNeverMergeWithText() {
        val page = PageId.generate()
        val blocks = listOf(
            Block(BlockId.generate(), page, FractionalIndex.between(null, null), sample),
            Block(BlockId.generate(), page, FractionalIndex.between(FractionalIndex.between(null, null), null), "text"),
        )
        val result = BlockEditing.mergeWithPrevious(blocks, 1)!!
        assertEquals(blocks, result.blocks)
    }

    @Test
    fun pastedTablesStayOneBlock() {
        val pasted = "Intro\n| a | b |\n|---|---|\n| 1 | 2 |\nAfter"
        val blocks = BlockEditing.pastedBlocks(pasted)
        assertEquals(listOf("Intro", "| a | b |\n|---|---|\n| 1 | 2 |", "After"), blocks)
        assertEquals(BlockKind.Table, BlockSyntax.of(blocks[1]).kind)
    }
}
