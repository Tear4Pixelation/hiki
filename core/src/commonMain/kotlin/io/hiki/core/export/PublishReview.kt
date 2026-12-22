package io.hiki.core.export

import io.hiki.core.files.FileId
import io.hiki.core.markdown.ImageTarget
import io.hiki.core.publish.BundlePage
import io.hiki.core.publish.PublishBundles

/**
 * The publisher's review before publishing (docs/publish.md §1, §7): "Before you publish" (links to unpublished
 * pages, images without alt text, databases, formulas shown as images) and the changes since the last version, each
 * page with a block diff. Pure, so the app computes it from the bundle it is about to upload and the last version's.
 */
object PublishReview {
    /** A link from [fromPageId] to a page outside the site; [label] is the link's text. */
    data class UnpublishedLink(val label: String, val fromPageId: String, val fromTitle: String, val toPageId: String)

    data class PageCheck(val pageId: String, val title: String, val unpublishedLinks: Int, val databases: Int)

    data class Checks(
        val pages: List<PageCheck>,
        val unpublishedLinks: List<UnpublishedLink>,
        val databaseCount: Int,
        val imageIds: Set<FileId>,
        val imagesWithoutAlt: Int,
        /** Formulas the MathML converter can't express (the `isSupported` given): fallback images. */
        val formulasAsImages: Set<MathKey>,
        /** Every formula of the pages. */
        val formulas: Set<MathKey> = emptySet(),
    )

    /** [isSupported]: whether the MathML converter expresses a formula (the server's; unknown in the app: all). */
    fun checks(pages: List<BundlePage>, isSupported: (MathKey) -> Boolean = { true }): Checks {
        val ids = pages.map { it.id }.toSet()
        val links = ArrayList<UnpublishedLink>()
        val pageChecks = ArrayList<PageCheck>()
        var databases = 0
        val images = LinkedHashSet<FileId>()
        var withoutAlt = 0
        val fallbacks = LinkedHashSet<MathKey>()
        val formulas = LinkedHashSet<MathKey>()
        for (page in pages) {
            val exported = ExportPage(io.hiki.core.model.PageId(page.id), page.title, blocks = page.blocks.map(PublishBundles::exportBlockOf))
            val nodes = ExportDocument.nodes(exported)
            var pageLinks = 0
            var pageDatabases = 0
            fun runs(runs: List<InlineRun>) {
                for (run in runs) {
                    val target = run.linkTarget ?: continue
                    if (target.value !in ids) {
                        links += UnpublishedLink(run.text, page.id, exported.displayTitle, target.value)
                        pageLinks++
                    }
                }
            }
            fun table(table: TableNode?) = table?.rows?.forEach { row -> row.forEach { cell -> cell.lines.forEach { runs(it.runs) } } }
            fun visit(nodes: List<DocNode>) {
                for (node in nodes) {
                    when (node) {
                        is DocNode.Heading -> runs(node.runs)
                        is DocNode.Paragraph -> runs(node.runs)
                        is DocNode.ListItem -> runs(node.runs)
                        is DocNode.Container -> {
                            node.callout?.let { runs(it.title) }
                            visit(node.children)
                        }
                        is DocNode.TableBlock -> table(node.table)
                        is DocNode.Database -> {
                            pageDatabases++
                            table(node.table)
                        }
                        is DocNode.Image -> {
                            (node.image.target as? ImageTarget.File)?.let { images += it.id }
                            if (node.image.alt.isBlank()) withoutAlt++
                        }
                        is DocNode.Code, is DocNode.Math, DocNode.Divider -> Unit
                    }
                }
            }
            visit(nodes)
            databases += pageDatabases
            pageChecks += PageCheck(page.id, exported.displayTitle, pageLinks, pageDatabases)
            for (key in ExportDocument.mathSources(exported)) {
                formulas += key
                if (!isSupported(key)) fallbacks += key
            }
        }
        return Checks(pageChecks, links, databases, images, withoutAlt, fallbacks, formulas)
    }

    enum class ChangeKind { New, Edited, Renamed, Removed }

    data class PageChange(val pageId: String, val title: String, val kind: ChangeKind, val changeCount: Int, val previousTitle: String?)

    /** What changed between [previous] (the last version's pages, null before the first) and [current]. */
    fun changes(previous: List<BundlePage>?, current: List<BundlePage>): List<PageChange> {
        if (previous == null) return emptyList()
        val before = previous.associateBy { it.id }
        val result = ArrayList<PageChange>()
        for (page in current) {
            val old = before[page.id]
            if (old == null) {
                result += PageChange(page.id, page.title, ChangeKind.New, page.blocks.size, null)
                continue
            }
            val changed = blockChanges(old, page)
            val renamed = old.title != page.title
            when {
                renamed -> result += PageChange(page.id, page.title, ChangeKind.Renamed, changed, old.title)
                changed > 0 || old.description != page.description || old.properties != page.properties ->
                    result += PageChange(page.id, page.title, ChangeKind.Edited, changed.coerceAtLeast(1), null)
            }
        }
        val currentIds = current.map { it.id }.toSet()
        for (page in previous) {
            if (page.id !in currentIds) result += PageChange(page.id, page.title, ChangeKind.Removed, page.blocks.size, null)
        }
        return result
    }

    enum class DiffKind { Same, Added, Removed }

    data class DiffLine(val kind: DiffKind, val text: String)

    /** A line diff of a page's blocks (each block's text one or more lines; a database its title and rows). */
    fun diff(previous: BundlePage?, current: BundlePage?): List<DiffLine> {
        val before = previous?.let(::lines).orEmpty()
        val after = current?.let(::lines).orEmpty()
        return lineDiff(before, after)
    }

    private fun blockChanges(previous: BundlePage, current: BundlePage): Int {
        val diff = lineDiff(previous.blocks.map(::blockText), current.blocks.map(::blockText))
        // A replaced block is one change, not two.
        val added = diff.count { it.kind == DiffKind.Added }
        val removed = diff.count { it.kind == DiffKind.Removed }
        return maxOf(added, removed)
    }

    private fun blockText(block: io.hiki.core.publish.BundleBlock): String =
        block.markdown ?: block.database?.let { database -> database.title + "\n" + database.rows.orEmpty().joinToString("\n") { it.joinToString(" | ") } }.orEmpty()

    private fun lines(page: BundlePage): List<String> = page.blocks.flatMap { blockText(it).split('\n') }

    /** The longest-common-subsequence diff; large inputs fall back to "all removed, all added". */
    private fun lineDiff(before: List<String>, after: List<String>): List<DiffLine> {
        if (before.size.toLong() * after.size > 4_000_000L) {
            return before.map { DiffLine(DiffKind.Removed, it) } + after.map { DiffLine(DiffKind.Added, it) }
        }
        val lengths = Array(before.size + 1) { IntArray(after.size + 1) }
        for (i in before.indices.reversed()) {
            for (column in after.indices.reversed()) {
                lengths[i][column] = if (before[i] == after[column]) lengths[i + 1][column + 1] + 1 else maxOf(lengths[i + 1][column], lengths[i][column + 1])
            }
        }
        val result = ArrayList<DiffLine>()
        var i = 0
        var column = 0
        while (i < before.size && column < after.size) {
            when {
                before[i] == after[column] -> {
                    result += DiffLine(DiffKind.Same, before[i]); i++; column++
                }
                lengths[i + 1][column] >= lengths[i][column + 1] -> {
                    result += DiffLine(DiffKind.Removed, before[i]); i++
                }
                else -> {
                    result += DiffLine(DiffKind.Added, after[column]); column++
                }
            }
        }
        while (i < before.size) result += DiffLine(DiffKind.Removed, before[i++])
        while (column < after.size) result += DiffLine(DiffKind.Added, after[column++])
        return result
    }
}
