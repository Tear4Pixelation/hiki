package io.hiki.core.find

import io.hiki.core.markdown.ImageMarkdown
import io.hiki.core.markdown.Table
import io.hiki.core.markdown.TableMarkdown
import io.hiki.core.markdown.TextRange
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId

/** A replacement in a block of another page, shown here by an embed (§3.2, Q19 proposed). */
data class EmbeddedBlockEdit(val pageId: PageId, val blockId: BlockId, val text: String, val baseTextVersion: Long)

/**
 * What a Replace or Replace all writes (docs/ui-find-replace.md §6): the new texts of this page's blocks, the new title,
 * and edits of embedded blocks' source pages. The app writes it as one compound operation, one undo step.
 */
data class FindReplacePlan(
    /** New full text per changed block of this page, in page order. */
    val blockTexts: Map<BlockId, String>,
    /** The new title, or null when it doesn't change. */
    val title: String?,
    val embeddedEdits: List<EmbeddedBlockEdit>,
    /** Matches replaced (all pages). */
    val replaced: Int,
    /** Matches found but not replaceable (page links, chips, view-only embeds): " · 2 skipped" (§6.3). */
    val skipped: Int,
    /** Replacements per other page ("Replaced 17 (3 in Deploy guide)", Q19). */
    val replacedInOtherPages: Map<PageId, Int>,
) {
    val isEmpty: Boolean get() = blockTexts.isEmpty() && title == null && embeddedEdits.isEmpty()
}

/** What [FindReplacePlanner] needs to plan: the page's current state, what is searched, and the query. */
data class FindRequest(
    val page: FindPage,
    val query: FindQuery,
    val scope: FindScope = FindScope.Default,
    val context: FindContext,
)

/**
 * Plans replacements from the page **as it is now** (§6.4: never from stale offsets): the units are rebuilt and the
 * query re-run on them, then each match is written by [MarkdownReplacement], last first so earlier offsets hold.
 */
object FindReplacePlanner {
    /**
     * Replace one (§6.2): the match of [request] in unit [key] at [range] (the current match the user saw). Null when
     * that match is no longer there unchanged, or isn't replaceable.
     */
    fun replaceOne(request: FindRequest, key: FindUnitKey, range: TextRange, replacement: String): FindReplacePlan? {
        val (pattern, _) = FindPattern.compile(request.query)
        pattern ?: return null
        val units = FindUnits.of(request.page, request.scope, request.context)
        val unitIndex = units.indexOfFirst { it.key == key }
        if (unitIndex < 0) return null
        val unit = units[unitIndex]
        val match = FindMatcher.matchesIn(unit, unitIndex, pattern, FindDeadline.unlimited()).firstOrNull { it.range == range } ?: return null
        if (!match.replaceable) return null
        return plan(request, units, listOf(match), skipped = 0, replacement)
    }

    /**
     * Replace all (§6.3): every replaceable match, beyond the display cap; [deadline] bounds the search as find's does
     * (a pattern too slow to find is too slow to replace). Null for an empty or invalid query or a timeout.
     */
    fun replaceAll(request: FindRequest, replacement: String, deadline: FindDeadline = FindDeadline(FindDeadline.DEFAULT_BUDGET)): FindReplacePlan? {
        val units = FindUnits.of(request.page, request.scope, request.context)
        val result = FindMatcher.find(units, request.query, deadline, limit = Int.MAX_VALUE) as? FindResult.Found ?: return null
        val (replaceable, notReplaceable) = result.matches.partition { it.replaceable }
        return plan(request, units, replaceable, notReplaceable.size, replacement)
    }

    private fun plan(request: FindRequest, units: List<FindUnit>, matches: List<FindMatch>, skipped: Int, replacement: String): FindReplacePlan {
        val pageBlockIds = request.page.blocks.mapTo(HashSet()) { it.id }
        val blockTexts = LinkedHashMap<BlockId, String>()
        val tables = LinkedHashMap<BlockId, Table>()
        val embeddedTexts = LinkedHashMap<BlockId, EmbeddedBlockEdit>()
        val perOtherPage = LinkedHashMap<PageId, Int>()
        var title: String? = null
        var replaced = 0
        var skippedCount = skipped
        for ((unitIndex, unitMatches) in matches.groupBy { it.unitIndex }) {
            val unit = units[unitIndex]
            var source = unit.source
            for (match in unitMatches.sortedByDescending { it.range.start }) {
                val text = ReplacementExpander.expand(replacement, match, request.query.regex)
                source = MarkdownReplacement.apply(unit.withSource(source), match.range, text)
            }
            when (val key = unit.key) {
                FindUnitKey.Title -> title = source
                is FindUnitKey.Block -> blockTexts[key.blockId] = source
                is FindUnitKey.TableCell -> {
                    val table = tables[key.blockId]
                        ?: request.page.blocks.firstOrNull { it.id == key.blockId }?.let { TableMarkdown.parse(it.text) }
                        ?: continue
                    tables[key.blockId] = table.withCell(key.row, key.column, source)
                }
                is FindUnitKey.ImageCaption -> {
                    val block = request.page.blocks.firstOrNull { it.id == key.blockId } ?: continue
                    ImageMarkdown.withAlt(block.text, source)?.let { blockTexts[key.blockId] = it }
                }
                is FindUnitKey.Embedded -> {
                    // A block embedded twice, or from this page, is written once (through its own unit).
                    if (key.sourceBlockId in pageBlockIds || key.sourceBlockId in embeddedTexts) {
                        skippedCount += unitMatches.size
                        continue
                    }
                    embeddedTexts[key.sourceBlockId] = EmbeddedBlockEdit(key.sourcePageId, key.sourceBlockId, source, unit.sourceTextVersion)
                    perOtherPage[key.sourcePageId] = (perOtherPage[key.sourcePageId] ?: 0) + unitMatches.size
                }
            }
            replaced += unitMatches.size
        }
        for ((blockId, table) in tables) blockTexts[blockId] = TableMarkdown.render(table)
        // Page order, unchanged texts dropped (a table re-rendered to the same Markdown).
        val ordered = LinkedHashMap<BlockId, String>()
        for (block in request.page.blocks) {
            val text = blockTexts[block.id] ?: continue
            if (text != block.text) ordered[block.id] = text
        }
        return FindReplacePlan(
            blockTexts = ordered,
            title = title?.takeIf { it != request.page.title },
            embeddedEdits = embeddedTexts.values.toList(),
            replaced = replaced,
            skipped = skippedCount,
            replacedInOtherPages = perOtherPage,
        )
    }
}
