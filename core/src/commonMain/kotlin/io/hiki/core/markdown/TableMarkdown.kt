package io.hiki.core.markdown

/** A column's alignment, from its delimiter cell: `---` / `:---` start, `:---:` centre, `---:` end. */
enum class ColumnAlignment { Start, Center, End }

/**
 * A table block's content (docs/ui-tables.md): a GFM pipe table. [rows] holds the header row first (GFM always has
 * one); every row has [columnCount] cells. A cell's text is unescaped: `|` is a plain pipe, a line break is `\n`.
 * Every edit returns a new table; [TableMarkdown.render] writes it back as the block's text.
 */
data class Table(val alignments: List<ColumnAlignment>, val rows: List<List<String>>) {
    init {
        require(rows.isNotEmpty()) { "a table has a header row" }
        require(rows.all { it.size == alignments.size }) { "every row has ${alignments.size} cells" }
    }

    val columnCount: Int get() = alignments.size
    val rowCount: Int get() = rows.size

    fun cell(row: Int, column: Int): String = rows[row][column]

    fun withCell(row: Int, column: Int, text: String): Table =
        copy(rows = rows.mapIndexed { index, cells -> if (index == row) cells.replacing(column, text) else cells })

    /** A new empty row at [index] (never above the header). */
    fun insertingRow(index: Int): Table {
        val at = index.coerceIn(1, rowCount)
        return copy(rows = rows.toMutableList().also { it.add(at, List(columnCount) { "" }) })
    }

    fun duplicatingRow(row: Int): Table {
        if (row == 0) return this
        return copy(rows = rows.toMutableList().also { it.add(row + 1, rows[row]) })
    }

    /** Removes a body row; the header and the last body row stay (a table keeps one row under its header). */
    fun deletingRow(row: Int): Table {
        if (row == 0 || rowCount <= 2) return this
        return copy(rows = rows.toMutableList().also { it.removeAt(row) })
    }

    /** Moves body row [from] so that it ends up at index [to] (both ≥ 1). */
    fun movingRow(from: Int, to: Int): Table {
        if (from == 0 || from == to) return this
        val target = to.coerceIn(1, rowCount - 1)
        return copy(rows = rows.toMutableList().also { it.add(target, it.removeAt(from)) })
    }

    fun clearingRow(row: Int): Table = copy(rows = rows.mapIndexed { index, cells -> if (index == row) cells.map { "" } else cells })

    fun insertingColumn(index: Int): Table {
        val at = index.coerceIn(0, columnCount)
        return Table(alignments.toMutableList().also { it.add(at, ColumnAlignment.Start) }, rows.map { cells -> cells.toMutableList().also { it.add(at, "") } })
    }

    /** Removes a column; the last one stays. */
    fun deletingColumn(column: Int): Table {
        if (columnCount <= 1) return this
        return Table(alignments.toMutableList().also { it.removeAt(column) }, rows.map { cells -> cells.toMutableList().also { it.removeAt(column) } })
    }

    fun movingColumn(from: Int, to: Int): Table {
        if (from == to) return this
        val target = to.coerceIn(0, columnCount - 1)
        fun <T> List<T>.moved(): List<T> = toMutableList().also { it.add(target, it.removeAt(from)) }
        return Table(alignments.moved(), rows.map { it.moved() })
    }

    /** Empties a column's body cells (the header stays). */
    fun clearingColumn(column: Int): Table =
        copy(rows = rows.mapIndexed { index, cells -> if (index == 0) cells else cells.replacing(column, "") })

    fun aligning(column: Int, alignment: ColumnAlignment): Table = copy(alignments = alignments.replacing(column, alignment))

    /** Sorts the body rows by [column]: natural order (numbers by value), ignoring case; the header stays on top. */
    fun sortedBy(column: Int, descending: Boolean): Table {
        val sorted = rows.drop(1).sortedWith { first, second -> naturalCompare(first[column], second[column]) }
        return copy(rows = listOf(rows[0]) + if (descending) sorted.reversed() else sorted)
    }

    /** Empties every cell in the rectangle between the two corners (inclusive). */
    fun clearingRange(fromRow: Int, fromColumn: Int, toRow: Int, toColumn: Int): Table {
        val rowRange = minOf(fromRow, toRow)..maxOf(fromRow, toRow)
        val columnRange = minOf(fromColumn, toColumn)..maxOf(fromColumn, toColumn)
        return copy(rows = rows.mapIndexed { row, cells -> if (row in rowRange) cells.mapIndexed { column, text -> if (column in columnRange) "" else text } else cells })
    }

    /**
     * Pastes a grid of cells with its top-left corner at ([row], [column]), adding rows and columns as needed (a
     * paste that starts in the header fills body rows below it).
     */
    fun pasting(row: Int, column: Int, grid: List<List<String>>): Table {
        if (grid.isEmpty()) return this
        var result = this
        val neededColumns = column + grid.maxOf { it.size }
        while (result.columnCount < neededColumns) result = result.insertingColumn(result.columnCount)
        while (result.rowCount < row + grid.size) result = result.insertingRow(result.rowCount)
        grid.forEachIndexed { rowOffset, cells ->
            cells.forEachIndexed { columnOffset, text -> result = result.withCell(row + rowOffset, column + columnOffset, text) }
        }
        return result
    }

    /** The cells in the rectangle as tab-separated lines (a cell's line breaks become spaces), for the clipboard. */
    fun rangeAsTsv(fromRow: Int, fromColumn: Int, toRow: Int, toColumn: Int): String =
        (minOf(fromRow, toRow)..maxOf(fromRow, toRow)).joinToString("\n") { row ->
            (minOf(fromColumn, toColumn)..maxOf(fromColumn, toColumn)).joinToString("\t") { column -> rows[row][column].replace('\n', ' ').replace('\t', ' ') }
        }

    companion object {
        /** A new table: [columns] × [rows] (the header included), all empty. */
        fun empty(columns: Int = 3, rows: Int = 3): Table = Table(List(columns) { ColumnAlignment.Start }, List(rows) { List(columns) { "" } })

        /** Splits tab-separated text (a spreadsheet's clipboard) into a grid; null if it has no tab. */
        fun gridFromTsv(text: String): List<List<String>>? {
            val trimmed = text.trimEnd('\n', '\r')
            if ('\t' !in trimmed) return null
            return trimmed.split('\n').map { line -> line.trimEnd('\r').split('\t') }
        }

        private fun <T> List<T>.replacing(index: Int, value: T): List<T> = toMutableList().also { it[index] = value }

        /** Case-insensitive comparison where runs of digits compare by value ("€ 9" before "€ 39"). Empty cells go last. */
        internal fun naturalCompare(first: String, second: String): Int {
            if (first.isBlank() != second.isBlank()) return if (first.isBlank()) 1 else -1
            val left = first.lowercase()
            val right = second.lowercase()
            var leftIndex = 0
            var rightIndex = 0
            while (leftIndex < left.length && rightIndex < right.length) {
                if (left[leftIndex].isDigit() && right[rightIndex].isDigit()) {
                    val leftEnd = (leftIndex until left.length).firstOrNull { !left[it].isDigit() } ?: left.length
                    val rightEnd = (rightIndex until right.length).firstOrNull { !right[it].isDigit() } ?: right.length
                    val leftDigits = left.substring(leftIndex, leftEnd).trimStart('0')
                    val rightDigits = right.substring(rightIndex, rightEnd).trimStart('0')
                    if (leftDigits.length != rightDigits.length) return leftDigits.length - rightDigits.length
                    val byValue = leftDigits.compareTo(rightDigits)
                    if (byValue != 0) return byValue
                    leftIndex = leftEnd
                    rightIndex = rightEnd
                } else {
                    if (left[leftIndex] != right[rightIndex]) return left[leftIndex].compareTo(right[rightIndex])
                    leftIndex++
                    rightIndex++
                }
            }
            return (left.length - leftIndex) - (right.length - rightIndex)
        }
    }
}

/** Why a text is not a table (the source view's error line). */
class TableSyntaxError(message: String) : Exception(message)

/**
 * GFM pipe tables as block text (docs/ui-tables.md "Storage"). A block is a table when its first line starts with `|`
 * and its second line is a delimiter row with one cell per header cell. Reading is lenient (no outer pipes on later
 * rows, ragged rows: missing cells are empty, extra cells are dropped, as GFM does); [render] writes the canonical
 * form: outer pipes, cells padded so the pipes line up, `:---` style delimiters. In a cell `|` is stored as `\|` and a
 * line break as `<br>`.
 */
object TableMarkdown {
    private const val LINE_BREAK = "<br>"
    private val lineBreakPattern = Regex("<br\\s*/?>", RegexOption.IGNORE_CASE)

    /** Whether [text] is a table block (cheap: only its first two lines are looked at). */
    fun isTable(text: String): Boolean {
        if (!text.startsWith('|')) return false
        val firstEnd = text.indexOf('\n')
        if (firstEnd < 0) return false
        val secondEnd = text.indexOf('\n', firstEnd + 1).let { if (it < 0) text.length else it }
        val delimiter = splitRow(text.substring(firstEnd + 1, secondEnd).trimEnd('\r'))
        return delimiter.all { isDelimiterCell(it) } && splitRow(text.substring(0, firstEnd).trimEnd('\r')).size == delimiter.size
    }

    /** The table in [text], or null if it is not one. */
    fun parse(text: String): Table? = runCatching { parseOrThrow(text) }.getOrNull()

    /** The table in [text] (the source view); a [TableSyntaxError] says what is wrong. */
    fun parseOrThrow(text: String): Table {
        val lines = text.split('\n').map { it.trimEnd('\r') }.filter { it.isNotBlank() }
        if (lines.size < 2) throw TableSyntaxError("A table needs a header row and a delimiter row.")
        val header = splitRow(lines[0])
        val delimiter = splitRow(lines[1])
        if (delimiter.size != header.size || !delimiter.all { isDelimiterCell(it) }) {
            throw TableSyntaxError("Line 2 must be the delimiter row, one |---| per column (${header.size}).")
        }
        val alignments = delimiter.map { cell ->
            val trimmed = cell.trim()
            when {
                trimmed.startsWith(':') && trimmed.endsWith(':') -> ColumnAlignment.Center
                trimmed.endsWith(':') -> ColumnAlignment.End
                else -> ColumnAlignment.Start
            }
        }
        val body = lines.drop(2).map { line ->
            val cells = splitRow(line)
            List(header.size) { index -> cells.getOrElse(index) { "" } }
        }
        return Table(alignments, (listOf(header) + body).map { row -> row.map(::unescapeCell) })
    }

    /** The canonical Markdown of [table]. */
    fun render(table: Table): String {
        val cells = table.rows.map { row -> row.map(::escapeCell) }
        val widths = (0 until table.columnCount).map { column -> maxOf(3, cells.maxOf { it[column].length }) }
        fun line(row: List<String>): String = row.mapIndexed { column, text ->
            val padding = widths[column] - text.length
            when (table.alignments[column]) {
                ColumnAlignment.End -> " ".repeat(padding) + text
                ColumnAlignment.Center -> " ".repeat(padding / 2) + text + " ".repeat(padding - padding / 2)
                ColumnAlignment.Start -> text + " ".repeat(padding)
            }
        }.joinToString(" | ", prefix = "| ", postfix = " |")
        val delimiter = widths.mapIndexed { column, width ->
            when (table.alignments[column]) {
                ColumnAlignment.Center -> ":" + "-".repeat(width - 2) + ":"
                ColumnAlignment.End -> "-".repeat(width - 1) + ":"
                ColumnAlignment.Start -> "-".repeat(width)
            }
        }.joinToString(" | ", prefix = "| ", postfix = " |")
        return (listOf(line(cells[0]), delimiter) + cells.drop(1).map(::line)).joinToString("\n")
    }

    /** A cell as stored: `|` escaped, line breaks as `<br>`, no surrounding spaces. */
    fun escapeCell(text: String): String = text.trim().replace("|", "\\|").replace("\r", "").replace("\n", LINE_BREAK)

    fun unescapeCell(text: String): String = text.trim().replace("\\|", "|").replace(lineBreakPattern, "\n")

    private fun isDelimiterCell(cell: String): Boolean {
        val trimmed = cell.trim().removePrefix(":").removeSuffix(":")
        return trimmed.isNotEmpty() && trimmed.all { it == '-' }
    }

    /** The cells of one row: outer pipes optional, `\|` is no separator (it stays escaped). */
    private fun splitRow(line: String): List<String> {
        var text = line.trim()
        if (text.startsWith('|')) text = text.substring(1)
        if (text.endsWith('|') && !text.endsWith("\\|")) text = text.substring(0, text.length - 1)
        val cells = ArrayList<String>()
        val current = StringBuilder()
        var index = 0
        while (index < text.length) {
            val character = text[index]
            if (character == '\\' && index + 1 < text.length && text[index + 1] == '|') {
                current.append("\\|")
                index += 2
                continue
            }
            if (character == '|') {
                cells.add(current.toString())
                current.clear()
            } else {
                current.append(character)
            }
            index++
        }
        cells.add(current.toString())
        return cells
    }
}

/**
 * Lists inside a table cell (docs/ui-tables.md "Lists in cells"): a cell's lines are list items when they start with
 * list syntax, read with [BlockSyntax.of] like list blocks. These are the cell editor's Enter and Tab rules; null means
 * the key is not a list edit (Enter goes to the cell below, Tab to the next cell).
 */
object TableCellLists {
    /** A cell text with its caret after an edit. */
    data class Edited(val text: String, val caret: Int)

    /** Enter at [caret]: continues the list on a list line; on an empty item it ends the list (the marker goes). */
    fun enter(text: String, caret: Int): Edited? {
        val lineStart = text.lastIndexOf('\n', caret - 1) + 1
        val lineEnd = text.indexOf('\n', caret).let { if (it < 0) text.length else it }
        val line = text.substring(lineStart, lineEnd)
        val syntax = BlockSyntax.of(line)
        // A cell has no quotes (docs/callouts.md): "> - x" is text there.
        if (!syntax.kind.isListItem || syntax.containerDepth > 0 || caret - lineStart < syntax.prefixEnd) return null
        if (syntax.isEmpty) {
            return Edited(text.removeRange(lineStart, lineEnd), lineStart)
        }
        val indentation = " ".repeat(syntax.indentationLength)
        val marker = when (syntax.kind) {
            BlockKind.NumberedItem -> "${syntax.writtenNumber + 1}. "
            BlockKind.Checkbox -> BlockKind.Checkbox.prefix
            else -> syntax.marker
        }
        val inserted = "\n" + indentation + marker
        return Edited(text.substring(0, caret) + inserted + text.substring(caret), caret + inserted.length)
    }

    /** Tab ([outdent]: Shift+Tab) on a list line: indents or outdents it by one level. */
    fun indent(text: String, caret: Int, outdent: Boolean): Edited? {
        val lineStart = text.lastIndexOf('\n', caret - 1) + 1
        val lineEnd = text.indexOf('\n', caret).let { if (it < 0) text.length else it }
        val syntax = BlockSyntax.of(text.substring(lineStart, lineEnd))
        if (!syntax.kind.isListItem || syntax.containerDepth > 0) return null
        val unit = BlockSyntax.INDENT_UNIT
        if (!outdent) return Edited(text.substring(0, lineStart) + unit + text.substring(lineStart), caret + unit.length)
        if (syntax.indentLevel == 0) return null
        return Edited(text.removeRange(lineStart, lineStart + unit.length), (caret - unit.length).coerceAtLeast(lineStart))
    }

    /** Ticks or unticks the checkbox on line [line] of a cell (a click in the table). */
    fun toggleCheckbox(text: String, line: Int): String {
        val lines = text.split('\n').toMutableList()
        val target = lines.getOrNull(line) ?: return text
        val syntax = BlockSyntax.of(target)
        if (syntax.kind != BlockKind.Checkbox || syntax.containerDepth > 0) return text
        val box = syntax.indentationLength + 3
        lines[line] = target.substring(0, box) + (if (syntax.checked) ' ' else 'x') + target.substring(box + 1)
        return lines.joinToString("\n")
    }
}
