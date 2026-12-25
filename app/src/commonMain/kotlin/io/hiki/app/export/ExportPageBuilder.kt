package io.hiki.app.export

import io.hiki.app.databases.Catalogue
import io.hiki.app.databases.CatalogueField
import io.hiki.app.databases.CellItem
import io.hiki.app.databases.DatabaseBackend
import io.hiki.app.databases.DatabaseResult
import io.hiki.app.databases.DatabaseRow
import io.hiki.app.databases.displayValue
import io.hiki.app.databases.shownColumns
import io.hiki.app.properties.FORMULA_ERROR
import io.hiki.app.properties.PagePropertiesSource
import io.hiki.app.properties.PropertyRow
import io.hiki.app.properties.RowDisplay
import io.hiki.app.properties.TagPicker
import io.hiki.app.properties.buildPropertiesView
import io.hiki.app.properties.computedValueText
import io.hiki.core.databases.FieldKind
import io.hiki.core.databases.FieldRef
import io.hiki.core.databases.ViewSlot
import io.hiki.core.databases.parseDatabaseBlock
import io.hiki.core.databases.resolveSlots
import io.hiki.core.databases.savedViewRefs
import io.hiki.core.embeds.EmbedConfigCodec
import io.hiki.core.embeds.EmbedContent
import io.hiki.core.embeds.EmbedResolution
import io.hiki.core.embeds.EmbedResolver
import io.hiki.core.embeds.EmbedSource
import io.hiki.core.embeds.InlineFormulas
import io.hiki.core.files.FileId
import io.hiki.core.markdown.FileLinkSyntax
import io.hiki.core.markdown.PageLinkSyntax
import io.hiki.core.export.ExportBlock
import io.hiki.core.export.ExportPage
import io.hiki.core.export.ExportProperty
import io.hiki.core.markdown.BlockSyntax
import io.hiki.core.markdown.ColumnAlignment
import io.hiki.core.markdown.Table
import io.hiki.core.model.Block
import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.blockOrder
import io.hiki.core.model.pageOrder
import io.hiki.core.operations.StateView
import io.hiki.core.query.CellState
import io.hiki.core.query.ClosedWorldQueries
import io.hiki.core.query.InlineFormulaRequest
import io.hiki.core.query.InlineFormulaResult
import io.hiki.core.query.InlineFormulaState
import io.hiki.core.lang.LangValue
import io.hiki.core.query.RowResult
import io.hiki.core.query.ValueRef
import io.hiki.core.query.ViewRequest
import io.hiki.core.query.ViewResult
import io.hiki.core.query.ViewStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * What a page export contains besides the page's own blocks (the future Export dialog's switches).
 *
 * @property includeSubpages the page's live subpages, recursively, in sidebar order (type description pages never).
 * @property includeProperties the page's tags and properties as display text, the way the properties panel shows them.
 * @property inlineFormulaValues every inline formula `{= … }` replaced by its current value (as its chip shows it); off,
 *   or for a formula without a value (an error, or no query engine), the formula's code is exported as written.
 * @property includeLinkedPages the pages the exported page (and its exported subpages) link to, appended after
 *   everything else (docs/export.md "Linked pages"): one level deep, each once, only pages this device holds (filtered
 *   sync: exactly the pages the user can read), never deleted ones or type descriptions.
 */
data class ExportOptions(
    val includeSubpages: Boolean = false,
    val includeProperties: Boolean = true,
    val inlineFormulaValues: Boolean = true,
    val includeLinkedPages: Boolean = false,
    /** PDF only: the paper the pages are laid out on. */
    val paperSize: io.hiki.core.export.PaperSize = io.hiki.core.export.PaperSize.A4,
    /**
     * The title at the top of the file: `ExportHeader()` is the page title, `ExportHeader("Week 47")` another text,
     * null leaves it out (the Export dialog's Header group; subpages keep their own titles).
     */
    val header: io.hiki.core.export.ExportHeader? = io.hiki.core.export.ExportHeader(),
    /** PDF only: fonts, page breaks, table of contents, header and footer ([PdfExportSettings]). */
    val pdf: PdfExportSettings = PdfExportSettings(),
    /**
     * Publishing (docs/publish.md §2.1, "computed values only from published pages"): the pages of the site. When set,
     * nothing of other pages reaches the export: database views, computed cells and properties (rollups, formulas,
     * counts) and inline formula values are evaluated where only these pages exist ([DatabaseBackend.closedWorld]), so
     * a relation to another page drops out and a total counts the site's pages only; database rows of other pages are
     * left out. Where that evaluation is impossible (no query engine, a formula linking a page outside the site, an
     * error) the value reads [NOT_PUBLISHED]. Null: a normal export.
     */
    val publishedPages: Set<PageId>? = null,
    /**
     * Embeds (docs/embeds.md §6.3) are inlined as ordinary blocks; on, a `> From [Release notes](…)` line goes before
     * each embed's blocks ("Mark embedded content", off by default).
     */
    val markEmbeddedContent: Boolean = false,
) {
    companion object {
        /** What a value computed from pages becomes on a published site. */
        const val NOT_PUBLISHED: String = "Not published"
    }
}

/**
 * Builds the platform-free [ExportPage] the core exporters lay out (docs/export.md) from the app's data: the page and
 * its blocks from [pages] (the store's state view), database blocks evaluated with [databases] (the view each block
 * currently shows on this device, as a table of its visible columns), properties read with [properties] and shown as
 * the properties panel shows them (computed values included).
 *
 * [databases] and [properties] are null where the session has no SQLite store: database blocks then export as a "could
 * not be exported" note, properties are left out and inline formulas keep their code.
 */
class ExportPageBuilder(
    private val pages: StateView,
    private val databases: DatabaseBackend?,
    private val properties: PagePropertiesSource?,
    /** A file's current name for its chips (docs/files.md §9); null: not known, the stored name stays. */
    private val fileName: (FileId) -> String? = { null },
) {
    /**
     * The export model of page [pageId] with [options] (only `includeSubpages`, `includeProperties` and
     * `inlineFormulaValues` are read here).
     *
     * - Blocks: the live blocks in their order; a database block becomes [ExportBlock.Database] holding the table its
     *   active view shows (header = column names, Title first; `table` null when the view can't be evaluated, e.g. it
     *   has no sources yet or its query has an error); every other block its Markdown text as stored.
     * - The title is passed as stored ("" for an untitled page; core shows "Untitled").
     *
     * Never fails for a single block, property or formula (those degrade as described); throws
     * [IllegalArgumentException] when [pageId] doesn't exist or is in the trash.
     */
    suspend fun build(pageId: PageId, options: ExportOptions = ExportOptions()): ExportPage = buildAll(listOf(pageId), options).single()

    /**
     * [build] of each of [pageIds] (a workspace site's top-level pages): when publishing, one closed world over
     * `options.publishedPages` serves them all.
     */
    suspend fun buildAll(pageIds: List<PageId>, options: ExportOptions = ExportOptions()): List<ExportPage> {
        val publishing = options.publishedPages?.let(::Publishing)
        return pageIds.map { pageId ->
            val page = buildPage(pageId, options, publishing)
            if (options.includeLinkedPages && publishing == null) page.copy(linkedPages = linkedPages(page, options)) else page
        }
    }

    /**
     * The pages [page] and its exported subpages link to, in the order the links appear, each once and none already in
     * the export; pages this device doesn't hold (not readable), deleted ones and type descriptions are left out. Built
     * without their own subpages or linked pages (one level).
     */
    private suspend fun linkedPages(page: ExportPage, options: ExportOptions): List<ExportPage> {
        val included = page.allPages().map { it.id }.toMutableSet()
        val targets = LinkedHashSet<PageId>()
        for (exported in page.allPages()) {
            for (block in exported.blocks) {
                if (block !is ExportBlock.Text) continue
                for (link in PageLinkSyntax.linksIn(block.markdown)) if (link.target !in included) targets += link.target
            }
        }
        val linkedOptions = options.copy(includeSubpages = false, includeLinkedPages = false)
        return targets.mapNotNull { target ->
            val linked = pages.page(target)
            if (linked == null || linked.deleted || linked.isTypeDescription) return@mapNotNull null
            included += target
            buildPage(target, linkedOptions, publishing = null)
        }
    }

    private suspend fun buildPage(pageId: PageId, options: ExportOptions, publishing: Publishing?): ExportPage {
        val page = pages.page(pageId)
        require(page != null && !page.deleted && !page.isTypeDescription) { "page $pageId can't be exported (missing or deleted)" }
        // A canvas exports in reading order, frames as `##` headings (docs/canvas.md §7.1).
        val ordered = if (page.isCanvas) {
            io.hiki.core.canvas.CanvasFallback.blocksInReadingOrder(pages.blocksOfPage(pageId))
        } else {
            pages.blocksOfPage(pageId).filter { !it.deleted }.sortedWith(blockOrder)
        }
        val blocks = ordered.flatMap { block -> exportBlocks(pageId, block, options, publishing) }
        val exportProperties = if (options.includeProperties) propertiesOf(pageId, publishing) else emptyList()
        val subpages = if (options.includeSubpages) {
            pages.childPages(pageId).filter { !it.deleted && !it.isTypeDescription }.sortedWith(pageOrder).map { child -> buildPage(child.id, options, publishing) }
        } else {
            emptyList()
        }
        return ExportPage(id = pageId, title = page.title, properties = exportProperties, blocks = blocks, subpages = subpages)
    }

    /**
     * One publishing build: the site's [pages] and the closed world over them, read on first use (a site without
     * computed values never reads it). [closedWorld] null: no query engine, or reading it failed.
     */
    private inner class Publishing(val pages: Set<PageId>) {
        private var read = false
        private var queries: ClosedWorldQueries? = null

        suspend fun closedWorld(): ClosedWorldQueries? {
            if (!read) {
                read = true
                queries = databases?.let { backend -> guarded { backend.closedWorld(pages) } }
            }
            return queries
        }

        /** [action] on the closed world, off the caller's thread (evaluation is CPU work); null without one or on failure. */
        suspend fun <Result> evaluate(action: (ClosedWorldQueries) -> Result): Result? {
            val queries = closedWorld() ?: return null
            return guarded { withContext(Dispatchers.Default) { action(queries) } }
        }
    }

    // region Blocks

    /**
     * [block] as exported: itself ([exportBlock]), or for an embed (docs/embeds.md §6.3) the source's blocks it shows,
     * inlined with the exporter's access (nested embeds to the depth cap; a source this device doesn't hold, one in the
     * trash, an empty range or a cycle exports nothing). Publishing inlines only sources that are part of the site (they
     * are public anyway); any other embed becomes the line "Not published", styled like links to unpublished pages.
     */
    private suspend fun exportBlocks(pageId: PageId, block: Block, options: ExportOptions, publishing: Publishing?, stack: List<EmbedSource> = emptyList()): List<ExportBlock> {
        val config = if (BlockSyntax.of(block.text).isEmbed) EmbedConfigCodec.parse(block.text) else null
        if (config == null) return listOf(exportBlock(pageId, block, options, publishing))
        val sourceId = config.source.pageId
        if (publishing != null && sourceId !in publishing.pages) {
            return listOf(ExportBlock.Text(PageLinkSyntax.write(sourceId, ExportOptions.NOT_PUBLISHED, custom = true)))
        }
        val resolution = guarded { EmbedContent.resolve(config, pages, stack = stack) } as? EmbedResolution.Blocks ?: return emptyList()
        val inner = EmbedResolver.nested(stack, config.source)
        val content = resolution.blocks.flatMap { embedded -> exportBlocks(sourceId, embedded, options, publishing, inner) }
        if (!options.markEmbeddedContent || content.isEmpty()) return content
        val title = pages.page(sourceId)?.title?.ifBlank { "Untitled" } ?: "Untitled"
        return listOf(ExportBlock.Text("> From " + PageLinkSyntax.write(sourceId, title, custom = false))) + content
    }

    private suspend fun exportBlock(pageId: PageId, block: Block, options: ExportOptions, publishing: Publishing?): ExportBlock {
        val syntax = BlockSyntax.of(block.text)
        if (syntax.isDatabase) return databaseBlock(pageId, block, publishing)
        val text = FileLinkSyntax.refreshSnapshots(withCurrentLinkTitles(block.text), fileName)
        if (!text.contains("{=")) return ExportBlock.Text(text)
        val formulas = InlineFormulas.of(text)
        if (formulas.isEmpty()) return ExportBlock.Text(text)
        if (publishing != null) return publishedFormulas(pageId, text, formulas.map { it.source.trim() }, options, publishing)
        if (!options.inlineFormulaValues) return ExportBlock.Text(text)
        val values = HashMap<String, String?>()
        for (formula in formulas) {
            val code = formula.source.trim()
            if (code !in values) values[code] = formulaValue(pageId, code)
        }
        return ExportBlock.Text(InlineFormulas.export(text) { formula -> values[formula.source.trim()] })
    }

    /**
     * A published page's inline formulas: their values over the site's pages; [ExportOptions.NOT_PUBLISHED] where none
     * can be computed from them (no closed world, an error, a linked property of a page outside the site).
     */
    private suspend fun publishedFormulas(pageId: PageId, text: String, codes: List<String>, options: ExportOptions, publishing: Publishing): ExportBlock.Text {
        if (publishing.closedWorld() == null) return ExportBlock.Text(InlineFormulas.export(text) { ExportOptions.NOT_PUBLISHED })
        if (!options.inlineFormulaValues) return ExportBlock.Text(text)
        val values = HashMap<String, String>()
        for (code in codes) {
            if (code in values) continue
            val result = publishing.evaluate { queries -> queries.evaluateInlineFormula(InlineFormulaRequest(pageId, code)) }
            values[code] = result?.let(::formulaText) ?: ExportOptions.NOT_PUBLISHED
        }
        return ExportBlock.Text(InlineFormulas.export(text) { formula -> values[formula.source.trim()] ?: ExportOptions.NOT_PUBLISHED })
    }

    /** [text] with default page links labelled by their target's current title (docs/links.md §1.3); custom links as written. */
    private suspend fun withCurrentLinkTitles(text: String): String {
        val targets = PageLinkSyntax.defaultLinkTargets(text)
        if (targets.isEmpty()) return text
        val titles = targets.associateWith { target -> pages.page(target)?.takeIf { !it.deleted }?.title?.ifBlank { "Untitled" } }
        return PageLinkSyntax.refreshSnapshots(text) { titles[it] }
    }

    /** The value an inline formula's chip shows ("–" when empty), or null to keep its code (an error, no engine). */
    private suspend fun formulaValue(pageId: PageId, code: String): String? {
        val backend = databases ?: return null
        val result = guarded { withTimeoutOrNull(EVALUATION_TIMEOUT_MILLIS) { backend.observeInlineFormula(InlineFormulaRequest(pageId, code)).first() } } ?: return null
        return formulaText(result)
    }

    /** [result] as its chip shows it ("–" when empty), or null to keep the formula's code (an error, a broken link). */
    private fun formulaText(result: InlineFormulaResult): String? {
        val linked = result.linked
        if (linked != null && linked.broken) return null
        return when (val state = result.state) {
            is InlineFormulaState.Value -> {
                // A linked property's display starts with its label ("Grade: 1.7"); the export keeps the whole text.
                state.display.ifEmpty { EMPTY_VALUE }
            }
            is InlineFormulaState.Error, is InlineFormulaState.Failed -> null
        }
    }

    /**
     * A database block as the table its active view shows on this device (the view chosen in its tab row, else the
     * first): Title, then the view's shown columns in order; rows in display order (groups one after another; a board
     * the same way, column by column); in "one row per instance", each instance row after its page's row.
     */
    private suspend fun databaseBlock(pageId: PageId, block: Block, publishing: Publishing?): ExportBlock.Database {
        val backend = databases ?: return ExportBlock.Database("", null)
        val config = parseDatabaseBlock(block.text) ?: return ExportBlock.Database("", null)
        return guarded {
            val slots = resolveSlots(config, backend.savedViewRows(savedViewRefs(config)))
            val stored = backend.activeSlot(block.id)
            val active = slots.firstOrNull { it.slotId == stored } ?: slots.firstOrNull()
            val view = active?.view ?: return@guarded ExportBlock.Database(active?.let { slotName(it.slot) }.orEmpty(), null)
            val request = ViewRequest(block.id, pageId, view)
            val published = publishing?.pages
            // Publishing: the view over the site's pages only. Without a closed world its rows are filtered below and its
            // computed cells, which may aggregate any page, read "Not published".
            val closedWorld = publishing?.closedWorld()
            val result = if (publishing != null && closedWorld != null) {
                publishing.evaluate { queries -> queries.evaluate(request) }
            } else {
                withTimeoutOrNull(EVALUATION_TIMEOUT_MILLIS) { backend.evaluate(request) }
            }
            val computedHidden = publishing != null && closedWorld == null
            if (result == null || result.status != ViewStatus.Ready) return@guarded ExportBlock.Database(view.name, null)
            val registry = backend.registry()
            val catalogue = backend.catalogue(result.sourceTypes)
            val shown = DatabaseResult.of(result, registry, storedNumbers(backend, result))
            val columns = buildList {
                add(Catalogue.TitleField)
                for (column in view.shownColumns()) catalogue.field(column.field)?.let(::add)
            }
            val header = columns.map { it.name }
            val rows = ArrayList<List<String>>()
            val rowPages = ArrayList<PageId?>()
            fun addRow(row: DatabaseRow, title: String) {
                rows += columns.map { field ->
                    when {
                        field.ref == FieldRef.Title -> title
                        computedHidden && field.computed -> ExportOptions.NOT_PUBLISHED
                        else -> cellText(row, field)
                    }
                }
                rowPages += row.pageId
            }
            // Publishing: a row whose page isn't published is left out (its title and values are the unpublished page's;
            // a closed world has no such rows, this guards the fallback).
            for (row in shown.rows.filter { published == null || it.pageId in published }) {
                addRow(row, row.title)
                for (instance in row.instances) addRow(instance, "${row.title} · ${instance.instanceName.orEmpty()}".trimEnd(' ', '·'))
            }
            val alignments = columns.map { if (it.kind == FieldKind.Number && !it.computed) ColumnAlignment.End else ColumnAlignment.Start }
            ExportBlock.Database(view.name, Table(alignments, listOf(header) + rows), if (published != null) rowPages else emptyList())
        } ?: ExportBlock.Database("", null)
    }

    /**
     * The stored text of every number [result] shows (the index keeps doubles): a cell shows "2.0" as entered, as in
     * `StoreDatabaseBackend.observeRows`.
     */
    private suspend fun storedNumbers(backend: DatabaseBackend, result: ViewResult): Map<ValueRef, String> {
        val refs = HashSet<ValueRef>()
        fun collect(row: RowResult) {
            for (cell in row.cells.values) for (value in cell.values) {
                val ref = value.ref ?: continue
                if ((value.state as? CellState.Present)?.value is LangValue.Number) refs += ref
            }
            row.instanceRows.forEach(::collect)
        }
        result.rows.forEach(::collect)
        for (group in result.groups) group.rows.forEach(::collect)
        val texts = HashMap<ValueRef, String>()
        for ((pageId, pageRefs) in refs.groupBy { it.pageId }) {
            val stored = backend.pageRows(pageId).filter { !it.deleted }.associateBy { it.path }
            for (ref in pageRefs) (stored[ref.path]?.value as? PropertyValue.Number)?.let { texts[ref] = it.number }
        }
        return texts
    }

    private fun slotName(slot: ViewSlot): String = (slot as? ViewSlot.Local)?.view?.name.orEmpty()

    /** A cell as the table shows it (DatabaseCells' `ValueCell`): several values as `label: value`, joined by "; ". */
    private fun cellText(row: DatabaseRow, field: CatalogueField): String {
        if (field.ref == FieldRef.Tags) return row.tags.joinToString(" ") { TagPicker.label(it) }
        val items = row.cells[field.ref] ?: return ""
        if (items.size == 1 && items[0].label == null) return itemText(items[0], field)
        return items.joinToString("; ") { item ->
            val text = itemText(item, field)
            if (item.label == null) text else "${item.label}: $text"
        }
    }

    private fun itemText(item: CellItem, field: CatalogueField): String {
        if (field.computed) {
            return when (val state = item.cell?.state) {
                is CellState.Error -> FORMULA_ERROR
                is CellState.Computed -> computedValueText(state.value)
                else -> EMPTY_VALUE
            }
        }
        val value = item.value
        if (item.missing || (value == null && !field.mayBeEmpty)) return MISSING
        if (value == null || value == PropertyValue.Empty) return ""
        val shown = if (value == PropertyValue.ListValue) item.listTexts.joinToString(", ") else displayValue(value, field.definition?.valueType)
        return if (field.isTag && shown.isNotEmpty()) TagPicker.label(shown) else shown
    }

    // endregion

    // region Properties

    /**
     * The page's tags (one "Tags" line) and properties as the properties panel lists them: each type's properties in
     * the page's type order, then its own properties; groups and instances with their fields as children.
     */
    private suspend fun propertiesOf(pageId: PageId, publishing: Publishing?): List<ExportProperty> {
        val source = properties ?: return emptyList()
        return guarded {
            val loaded = source.load(pageId)
            // Publishing: computed values over the site's pages only; without a closed world they read "Not published".
            var computedHidden = false
            val snapshot = if (loaded.properties.entries.any { it.computed }) {
                val computed = if (publishing == null) {
                    withTimeoutOrNull(EVALUATION_TIMEOUT_MILLIS) { source.observeComputed(pageId).first() }
                } else {
                    publishing.evaluate { queries -> queries.computedValues(pageId) }.also { computedHidden = it == null }
                }
                loaded.copy(computedValues = computed.orEmpty())
            } else {
                loaded
            }
            val view = buildPropertiesView(snapshot)
            buildList {
                if (view.tags.isNotEmpty()) add(ExportProperty("Tags", view.tags.joinToString(" ") { TagPicker.label(it) }))
                for (section in view.types) section.rows.forEach { add(propertyOf(it, computedHidden)) }
                view.own.forEach { add(propertyOf(it, computedHidden)) }
            }
        }.orEmpty()
    }

    private fun propertyOf(row: PropertyRow, computedHidden: Boolean = false): ExportProperty {
        if (row.isContainer && row.children.isNotEmpty()) return ExportProperty(row.name, "", row.children.map { propertyOf(it, computedHidden) })
        // Publishing without a closed world: a computed property (rollup, formula) may aggregate unpublished pages.
        if (computedHidden && row.display is RowDisplay.Computed) return ExportProperty(row.name, ExportOptions.NOT_PUBLISHED)
        val text = when (val display = row.display) {
            is RowDisplay.Text -> display.text
            is RowDisplay.Checkbox -> if (display.checked) "Yes" else "No"
            is RowDisplay.Date -> display.text
            is RowDisplay.Select -> display.label
            is RowDisplay.Tag -> TagPicker.label(display.tag)
            is RowDisplay.Items -> display.items.joinToString(", ") { it.text }
            is RowDisplay.Container -> display.summary
            RowDisplay.Empty -> ""
            RowDisplay.Missing -> MISSING
            is RowDisplay.Mismatch -> display.text
            is RowDisplay.Computed -> if (display.error != null) FORMULA_ERROR else display.text
        }
        return ExportProperty(row.name, text)
    }

    // endregion

    /** [action]'s result, or null when it failed (one block or the properties never fail the export). */
    private suspend fun <Result> guarded(action: suspend () -> Result): Result? = try {
        action()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failed: Exception) {
        println("Hiki: export: $failed")
        null
    }

    private companion object {
        /** How long one database view, inline formula or computed value may take before it is left out. */
        const val EVALUATION_TIMEOUT_MILLIS = 10_000L
        const val EMPTY_VALUE = "–"
        const val MISSING = "Missing"
    }
}
