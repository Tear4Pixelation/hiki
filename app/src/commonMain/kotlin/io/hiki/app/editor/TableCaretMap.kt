package io.hiki.app.editor

/**
 * Raw offsets in a table block's Markdown ↔ positions in its cells' text (RTC R4, ui-rtc-carets.md "Tables"): a caret
 * in a table is sent as character ids of the table's raw text and drawn in the cell, so both directions follow
 * `TableMarkdown`'s rules (`|` escaped as `\|`, line breaks as `<br>`, cells trimmed, the delimiter row skipped).
 */
internal object TableCaretMap {
    /** A caret at [offset] in the text of the cell in [row] and [column] (row 0 is the header). */
    data class CellPosition(val row: Int, val column: Int, val offset: Int)

    /** One cell's raw content: [start] until [end] (trimmed), and per unescaped character its raw start. */
    private class CellSource(val row: Int, val column: Int, val start: Int, val end: Int, val rawStarts: IntArray)

    /** The cell position of raw [offset] in table [text]; null on the delimiter row or outside any cell. */
    fun cellAt(text: String, offset: Int): CellPosition? {
        val cells = cellsOf(text)
        val cell = cells.firstOrNull { offset >= it.start && offset <= it.end }
            ?: cells.lastOrNull { it.start <= offset && sameLine(text, it.end, offset) }?.takeIf { offset > it.end }
            ?: return null
        val clamped = offset.coerceIn(cell.start, cell.end)
        // Unescaped characters that end at or before the offset (an offset inside `<br>` or `\|` counts as before it).
        val index = cell.rawStarts.indices.count { i -> (if (i + 1 < cell.rawStarts.size) cell.rawStarts[i + 1] else cell.end) <= clamped }
        return CellPosition(cell.row, cell.column, index)
    }

    /** The raw offset in table [text] of [offset] in the text of cell [row], [column]; null when there is no such cell. */
    fun rawOffsetOf(text: String, row: Int, column: Int, offset: Int): Int? {
        val cell = cellsOf(text).firstOrNull { it.row == row && it.column == column } ?: return null
        val clamped = offset.coerceIn(0, cell.rawStarts.size)
        return if (clamped == cell.rawStarts.size) cell.end else cell.rawStarts[clamped]
    }

    private fun sameLine(text: String, from: Int, to: Int): Boolean = text.substring(minOf(from, to).coerceAtMost(text.length), maxOf(from, to).coerceAtMost(text.length)).indexOf('\n') < 0

    private fun cellsOf(text: String): List<CellSource> {
        val cells = ArrayList<CellSource>()
        var lineStart = 0
        var nonBlankIndex = 0
        while (lineStart <= text.length) {
            val newline = text.indexOf('\n', lineStart).let { if (it < 0) text.length else it }
            var lineEnd = newline
            if (lineEnd > lineStart && text[lineEnd - 1] == '\r') lineEnd--
            val line = text.substring(lineStart, lineEnd)
            if (line.isNotBlank()) {
                if (nonBlankIndex != 1) {
                    val row = if (nonBlankIndex == 0) 0 else nonBlankIndex - 1
                    addCells(text, lineStart, lineEnd, row, cells)
                }
                nonBlankIndex++
            }
            if (newline >= text.length) break
            lineStart = newline + 1
        }
        return cells
    }

    /** The cells of one row line, mirroring `TableMarkdown.splitRow` (outer pipes optional, `\|` no separator). */
    private fun addCells(text: String, lineStart: Int, lineEnd: Int, row: Int, into: MutableList<CellSource>) {
        var start = lineStart
        var end = lineEnd
        while (start < end && text[start].isWhitespace()) start++
        while (end > start && text[end - 1].isWhitespace()) end--
        if (start < end && text[start] == '|') start++
        if (end > start && text[end - 1] == '|' && !(end - 2 >= start && text[end - 2] == '\\')) end--
        var column = 0
        var cellStart = start
        var index = start
        while (index <= end) {
            if (index == end || (text[index] == '|' && !(index > start && text[index - 1] == '\\'))) {
                into += cellOf(text, cellStart, index, row, column)
                column++
                cellStart = index + 1
            }
            index++
        }
    }

    private fun cellOf(text: String, from: Int, to: Int, row: Int, column: Int): CellSource {
        var start = from
        var end = to
        while (start < end && text[start].isWhitespace()) start++
        while (end > start && text[end - 1].isWhitespace()) end--
        val rawStarts = ArrayList<Int>()
        var index = start
        while (index < end) {
            rawStarts += index
            index += when {
                text[index] == '\\' && index + 1 < end && text[index + 1] == '|' -> 2
                else -> lineBreakLength(text, index, end).takeIf { it > 0 } ?: 1
            }
        }
        return CellSource(row, column, start, end, rawStarts.toIntArray())
    }

    /** The length of a `<br>`, `<br/>` or `<br />` (any case) at [index], else 0. */
    private fun lineBreakLength(text: String, index: Int, end: Int): Int {
        if (text[index] != '<' || index + 3 >= end + 1) return 0
        if (!text.regionMatches(index, "<br", 0, 3, ignoreCase = true)) return 0
        var cursor = index + 3
        while (cursor < end && text[cursor].isWhitespace()) cursor++
        if (cursor < end && text[cursor] == '/') cursor++
        return if (cursor < end && text[cursor] == '>') cursor + 1 - index else 0
    }
}
