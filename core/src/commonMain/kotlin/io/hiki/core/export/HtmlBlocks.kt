package io.hiki.core.export

import io.hiki.core.markdown.BlockKind
import io.hiki.core.markdown.ColumnAlignment
import io.hiki.core.model.PageId

/**
 * Writes a page's blocks ([DocNode]s) as HTML: the layout the HTML export and the published site share (headings
 * shifted down one level under the page's `<h1>`, nested lists, tables, quotes and callouts). What differs between them
 * is a hook: page links ([linkTag]), formulas ([math]), images ([image]), code blocks ([code]) and databases
 * ([database]). Everything written is escaped with [escape].
 */
internal abstract class HtmlBlockWriter(protected val out: StringBuilder) {
    /** The element a page link to [target] opens (tag and attributes, starting with a space), or null for plain text. */
    protected abstract fun linkTag(target: PageId): Pair<String, String>?

    protected abstract fun math(latex: String, display: Boolean)

    protected abstract fun image(node: DocNode.Image)

    protected open fun code(node: DocNode.Code) {
        out.append("<pre><code")
        if (node.language.isNotEmpty()) out.append(" class=\"language-").append(escape(node.language)).append('"')
        out.append('>').append(escape(node.text)).append("</code></pre>\n")
    }

    protected open fun database(node: DocNode.Database) {
        out.append("<figure class=\"database\">")
        if (node.title.isNotBlank()) out.append("<figcaption>").append(escape(node.title.trim())).append("</figcaption>")
        val table = node.table
        if (table == null) out.append("<p class=\"note\">This database view could not be exported.</p>") else table(table)
        out.append("</figure>\n")
    }

    /** The attribute that aligns a table cell (with a leading space), or empty. */
    protected open fun alignment(alignment: ColumnAlignment): String = when (alignment) {
        ColumnAlignment.Center -> " style=\"text-align:center\""
        ColumnAlignment.End -> " style=\"text-align:right\""
        ColumnAlignment.Start -> ""
    }

    fun properties(properties: List<ExportProperty>) {
        for (property in properties) {
            out.append("<dt>").append(escape(property.name)).append("</dt><dd>")
            if (property.children.isNotEmpty()) {
                out.append("<dl>")
                properties(property.children)
                out.append("</dl>")
            } else {
                out.append(escape(property.value))
            }
            out.append("</dd>\n")
        }
    }

    fun blocks(nodes: List<DocNode>) {
        var index = 0
        while (index < nodes.size) {
            val node = nodes[index]
            if (node is DocNode.ListItem) {
                val end = (index until nodes.size).firstOrNull { nodes[it] !is DocNode.ListItem } ?: nodes.size
                list(nodes.subList(index, end).map { (it as DocNode.ListItem).marker to it.runs })
                index = end
                continue
            }
            when (node) {
                is DocNode.Heading -> {
                    // The page title is the h1; block headings take h2–h4.
                    val tag = "h${node.level + 1}"
                    out.append('<').append(tag).append('>')
                    runs(node.runs)
                    out.append("</").append(tag).append(">\n")
                }
                is DocNode.Paragraph -> {
                    out.append("<p>")
                    runs(node.runs)
                    out.append("</p>\n")
                }
                is DocNode.Container -> container(node)
                is DocNode.Code -> code(node)
                is DocNode.Math -> {
                    out.append("<div class=\"math-block\">")
                    math(node.latex, display = true)
                    out.append("</div>\n")
                }
                DocNode.Divider -> out.append("<hr>\n")
                is DocNode.TableBlock -> table(node.table)
                is DocNode.Database -> database(node)
                is DocNode.Image -> image(node)
                is DocNode.ListItem -> Unit
            }
            index++
        }
    }

    /**
     * A quote as `<blockquote>`; a callout as a `<div class="callout callout-note">` with a title row, or, when it
     * folds, as `<details>` that starts open unless its marker is `-` (docs/callouts.md §7).
     */
    private fun container(node: DocNode.Container) {
        val callout = node.callout
        if (callout == null) {
            out.append("<blockquote>\n")
            blocks(node.children)
            out.append("</blockquote>\n")
            return
        }
        val typeClass = "callout callout-" + callout.type.name.lowercase()
        val tag = if (callout.foldable) "details" else "div"
        out.append('<').append(tag).append(" class=\"").append(typeClass).append('"')
        if (callout.foldable && !callout.collapsed) out.append(" open")
        out.append('>')
        out.append(if (callout.foldable) "<summary class=\"callout-title\">" else "<div class=\"callout-title\">")
        runs(callout.title)
        out.append(if (callout.foldable) "</summary>\n" else "</div>\n")
        blocks(node.children)
        out.append("</").append(tag).append(">\n")
    }

    /**
     * Flat list items (with indentation levels) as nested lists. A level whose kind changes between bulleted and
     * numbered closes its list and opens the other kind; a numbered list starts at its first item's number.
     */
    private fun list(items: List<Pair<ListItemMarker, List<InlineRun>>>, inCell: Boolean = false) {
        val open = ArrayList<String>() // the tag of each open list, by level
        for ((marker, runs) in items) {
            val level = marker.level.coerceAtMost(open.size)
            val tag = if (marker.kind == BlockKind.NumberedItem) "ol" else "ul"
            while (open.size > level + 1) out.append("</li></").append(open.removeAt(open.lastIndex)).append('>')
            if (open.size == level + 1) {
                if (open[level] == tag) {
                    out.append("</li>")
                } else {
                    out.append("</li></").append(open.removeAt(level)).append('>')
                }
            }
            if (open.size == level) {
                out.append('<').append(tag)
                if (tag == "ol" && marker.number != 1) out.append(" start=\"").append(marker.number).append('"')
                if (marker.kind == BlockKind.Checkbox) out.append(" class=\"tasks\"")
                out.append('>')
                open += tag
            }
            out.append("<li")
            if (marker.kind == BlockKind.Checkbox) {
                out.append(" class=\"task\"><input type=\"checkbox\" disabled")
                if (marker.checked) out.append(" checked")
                out.append('>')
            } else {
                out.append('>')
            }
            runs(runs)
        }
        while (open.isNotEmpty()) out.append("</li></").append(open.removeAt(open.lastIndex)).append('>')
        if (!inCell) out.append('\n')
    }

    /**
     * A table; [rowLinks] (per data row, the header excluded) wraps a row's first cell in the page link of that row's
     * page, when it has one.
     */
    protected fun table(table: TableNode, rowLinks: List<PageId?> = emptyList()) {
        out.append("<div class=\"table\"><table>\n")
        table.rows.forEachIndexed { rowIndex, row ->
            if (rowIndex == 0) out.append("<thead>") else if (rowIndex == 1) out.append("<tbody>")
            out.append("<tr>")
            row.forEachIndexed { column, cell ->
                val tag = if (rowIndex == 0) "th" else "td"
                out.append('<').append(tag)
                out.append(alignment(table.alignments[column]))
                out.append('>')
                val link = if (rowIndex > 0 && column == 0) rowLinks.getOrNull(rowIndex - 1)?.let(::linkTag) else null
                if (link != null) out.append('<').append(link.first).append(link.second).append('>')
                cell(cell)
                if (link != null) out.append("</").append(link.first).append('>')
                out.append("</").append(tag).append('>')
            }
            out.append("</tr>")
            if (rowIndex == 0) out.append("</thead>\n") else out.append('\n')
        }
        if (table.rows.size > 1) out.append("</tbody>")
        out.append("</table></div>\n")
    }

    private fun cell(cell: TableNodeCell) {
        var index = 0
        val lines = cell.lines
        while (index < lines.size) {
            val line = lines[index]
            if (line.item != null) {
                val end = (index until lines.size).firstOrNull { lines[it].item == null } ?: lines.size
                list(lines.subList(index, end).map { it.item!! to it.runs }, inCell = true)
                index = end
                continue
            }
            if (index > 0 && lines[index - 1].item == null) out.append("<br>")
            runs(line.runs)
            index++
        }
    }

    protected fun runs(runs: List<InlineRun>) {
        for (run in runs) {
            if (run.math != null) {
                math(run.math, display = false)
                continue
            }
            val closing = ArrayList<String>()
            fun open(tag: String, attributes: String = "") {
                out.append('<').append(tag).append(attributes).append('>')
                closing.add(0, tag)
            }
            run.linkTarget?.let(::linkTag)?.let { (tag, attributes) -> open(tag, attributes) }
            if (run.bold) open("strong")
            if (run.italic) open("em")
            if (run.strikethrough) open("s")
            if (run.code) open("code")
            out.append(escape(run.text).replace("\n", "<br>"))
            closing.forEach { out.append("</").append(it).append('>') }
        }
    }

    companion object {
        fun escape(text: String): String = buildString(text.length) {
            for (character in text) {
                when (character) {
                    '&' -> append("&amp;")
                    '<' -> append("&lt;")
                    '>' -> append("&gt;")
                    '"' -> append("&quot;")
                    else -> append(character)
                }
            }
        }
    }
}
