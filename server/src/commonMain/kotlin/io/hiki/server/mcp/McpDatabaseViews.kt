package io.hiki.server.mcp

import io.hiki.core.access.isTags
import io.hiki.core.databases.DatabaseConfig
import io.hiki.core.databases.FieldKind
import io.hiki.core.databases.RowMode
import io.hiki.core.databases.SavedViewState
import io.hiki.core.databases.StoredCode
import io.hiki.core.databases.ViewConfig
import io.hiki.core.databases.ViewKind
import io.hiki.core.databases.ViewSlot
import io.hiki.core.databases.ViewSlotId
import io.hiki.core.databases.liveSlots
import io.hiki.core.databases.parseDatabaseBlock
import io.hiki.core.databases.savedViewState
import io.hiki.core.lang.HIKI_SYNTAX
import io.hiki.core.lang.LangValue
import io.hiki.core.lang.formatNumber
import io.hiki.core.model.Block
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.TypeId
import io.hiki.core.query.CellResult
import io.hiki.core.query.CellState
import io.hiki.core.query.ColumnResult
import io.hiki.core.query.QueryIndex
import io.hiki.core.query.RowResult
import io.hiki.core.query.ViewEvaluator
import io.hiki.core.query.ViewRequest
import io.hiki.core.query.ViewResult
import io.hiki.core.query.ViewStatus
import io.hiki.core.search.TextSearch
import io.hiki.core.sql.RowSql
import io.hiki.core.sql.SqlExecutor
import io.hiki.core.sql.SqlStateView
import io.hiki.core.sql.SqlValue

/**
 * **Database views for agents** (MCP `read_page`, `query_database`, `update_database_view`; docs/accounts.md "MCP").
 *
 * An agent's views are evaluated with core's D4 engine ([QueryIndex], [ViewEvaluator]) over an index that holds only
 * what the agent may see, as its own device would (A23 "closed world per principal"): pages it can view that are in
 * the tree (not trashed, no trashed ancestor, no description pages), projected like the feed does (a hidden parent is
 * dropped), types and properties of its schema closure, memberships of those, and value rows only of pages whose
 * property values it may see (tags always: they are in the page's scope), never a value of a property it can't see.
 * So rows, counts, groups, computed properties and aggregations are computed from visible data only: a hidden row or
 * value can't show, not even as a count.
 */
internal class AgentQueryIndex private constructor(
    private val policy: io.hiki.core.access.AccessPolicy,
    private val executor: SqlExecutor,
    val index: QueryIndex,
    /** The pages the agent can read (the index holds exactly these). */
    val readable: Set<PageId>,
    private val visibleProperties: Set<PropertyId>,
) {
    val evaluator = ViewEvaluator()

    /** True if the agent may see [pageId]'s property values (A16 property access, capped at its owner's). */
    fun valuesVisible(pageId: PageId): Boolean = policy.canViewPropertyValues(pageId)

    /** Evaluates [request] after loading (filtered) what it reads, as the device engine's `ensureRequirements` does. */
    suspend fun evaluate(request: ViewRequest): ViewResult {
        val requirements = evaluator.requirements(index, request)
        if (requirements.allPages && !index.allValuesLoaded) {
            index.loadAllValues(executor.query(SELECT_LIVE_VALUES, emptyList(), RowSql::readValue).filter(::admits))
        }
        for (typeId in requirements.types) loadType(typeId)
        for (pageId in requirements.pages) {
            if (pageId !in readable || index.hasValues(pageId)) continue
            index.loadPageValues(pageId, executor.query(RowSql.SELECT_VALUES_OF_PAGE, listOf(SqlValue.Text(pageId.value)), RowSql::readValue).filter(::admits))
        }
        return evaluator.evaluate(index, request)
    }

    private suspend fun loadType(typeId: TypeId) {
        if (index.isLoaded(typeId)) return
        val arguments = listOf(SqlValue.Text(typeId.value), SqlValue.Text(typeId.value))
        val pages = executor.query(SELECT_TYPE_PAGES, arguments) { PageId(it.text(0)) }.filter { it in readable }
        val rows = executor.query(SELECT_TYPE_VALUES, arguments, RowSql::readValue).filter(::admits)
        index.loadType(typeId, pages, rows)
    }

    /** Whether the agent's device would hold [row]: a readable page's tags, or a value it may see of a visible property. */
    private fun admits(row: PropertyValueRow): Boolean {
        if (row.deleted || row.pageId !in readable) return false
        if (row.path.isTags) return true
        if (!valuesVisible(row.pageId)) return false
        return row.path.segments.all { segment -> segment !is PathSegment.Property || segment.propertyId in visibleProperties }
    }

    /** A page's title for display (only readable pages are in the index). */
    fun titleOf(pageId: PageId): String = index.pageOf(pageId)?.title?.ifBlank { "Untitled" } ?: "(unavailable page)"

    companion object {
        private const val MAX_DEPTH = 300

        private const val SELECT_TYPE_PAGES =
            "SELECT page_id FROM type_memberships WHERE type_id = ? AND deleted = 0 " +
                "UNION SELECT page_id FROM property_values WHERE instance_type_id = ? AND deleted = 0"
        private const val SELECT_TYPE_VALUES =
            "SELECT ${RowSql.VALUE_COLUMNS} FROM property_values WHERE deleted = 0 AND page_id IN ($SELECT_TYPE_PAGES)"
        private const val SELECT_LIVE_VALUES = "SELECT ${RowSql.VALUE_COLUMNS} FROM property_values WHERE deleted = 0"

        /** The agent's index over [view] (a reader's current rows), with [today] for `today()`. */
        suspend fun build(place: McpPlace, view: SqlStateView, executor: SqlExecutor, today: String): AgentQueryIndex =
            build(place.policy, view, executor, today)

        /** The same over any principal's [policy] (an iteration's frozen rows are captured as its author, docs/iterations.md §8.2). */
        suspend fun build(policy: io.hiki.core.access.AccessPolicy, view: SqlStateView, executor: SqlExecutor, today: String): AgentQueryIndex {
            val pages = view.allPages()
            val byId = pages.associateBy { it.id }
            val inTree = HashMap<PageId, Boolean>()
            fun isInTree(page: Page): Boolean {
                inTree[page.id]?.let { return it }
                // Walk up to the first page already known (or the top), then mark the walked chain.
                val chain = ArrayList<Page>()
                var current: Page? = page
                var answer = true
                while (current != null) {
                    val known = inTree[current.id]
                    if (known != null) {
                        answer = known
                        break
                    }
                    chain += current
                    if (current.deleted || chain.size > MAX_DEPTH) {
                        answer = false
                        break
                    }
                    val parentId = current.parentId ?: break
                    current = byId[parentId]
                    if (current == null) {
                        answer = false
                        break
                    }
                }
                for (walked in chain) inTree[walked.id] = answer && !walked.deleted
                return inTree.getValue(page.id)
            }
            val readablePages = pages.filter { !it.isTypeDescription && isInTree(it) && policy.canView(it.id) }
            val readable = readablePages.mapTo(HashSet()) { it.id }
            // Projected as the feed sends pages (A15): a parent the agent can't see is never named.
            val projected = readablePages.map { page -> if (page.parentId != null && page.parentId !in readable) page.copy(parentId = null) else page }
            val types = view.allTypes().filter { policy.canViewSchema(it.id) }
            val typeIds = types.mapTo(HashSet()) { it.id }
            val properties = view.allProperties().filter { it.typeId in typeIds }
            val memberships = view.allMemberships().filter { it.pageId in readable && it.typeId in typeIds }
            val previews = view.allPreviews().filter { it.pageId in readable && policy.canViewPropertyValues(it.pageId) }
            val index = QueryIndex(types, properties, projected, memberships, today, previews)
            return AgentQueryIndex(policy, executor, index, readable, properties.mapTo(HashSet()) { it.id })
        }
    }
}

/** One view of a database block as the agent may see it: [view] null when it can't be shown, with [problem] saying why. */
internal class AgentView(val slotId: ViewSlotId, val slot: ViewSlot, val view: ViewConfig?, val problem: String?) {
    val isSaved: Boolean get() = slot is ViewSlot.Saved
    val name: String get() = view?.name ?: "unavailable view"
}

/** A database block of a page and its views. */
internal class AgentDatabase(val block: Block, val config: DatabaseConfig?, val views: List<AgentView>)

/**
 * Reading database views for agents, filter first (user decision 2026-11-24): `get_database` gives the setup (views,
 * queries, properties with their types and choices, row counts; no rows), `query_database` the rows matching a filter
 * or search (at most [QUERY_MAX_MATCHING_ROWS]), and only when really needed `read_database_rows` reads without a
 * filter (at most [BULK_MAX_MATCHING_ROWS], paged). `read_page` shows tiny views inline. The agent's access is applied
 * by [AgentQueryIndex].
 */
internal object McpDatabaseViews {
    /** read_page shows a view inline only up to this many rows (a board: cards) … */
    const val INLINE_MAX_ROWS: Int = 20

    /** … and up to this many characters of table; beyond either it shows the count and points to get_database. */
    const val INLINE_MAX_CHARS: Int = 6_000

    /** Rows per call of query_database and read_database_rows: the most, and each one's default. */
    const val PAGE_MAX_LIMIT: Int = 100
    const val QUERY_DEFAULT_LIMIT: Int = 100
    const val BULK_DEFAULT_LIMIT: Int = 50

    /** query_database (filter or search required) refuses, asking to narrow it, when more rows than this match. */
    const val QUERY_MAX_MATCHING_ROWS: Int = 100

    /** read_database_rows (no filter needed, not recommended) refuses when more rows than this match. */
    const val BULK_MAX_MATCHING_ROWS: Int = 500

    /** get_database describes at most this many database blocks of one page (each has its block_id for the rest). */
    const val SETUP_MAX_DATABASES: Int = 10

    /** Characters of one query_database or read_database_rows answer's rows; the rest comes with the next offset. */
    const val QUERY_MAX_CHARS: Int = 40_000

    /** Characters of one cell (read_page, query_database). */
    const val INLINE_CELL_CHARS: Int = 120
    const val QUERY_CELL_CHARS: Int = 400

    /** Filter, sort and search texts. */
    const val MAX_FILTER_LENGTH: Int = 2_000
    const val MAX_SEARCH_LENGTH: Int = 200

    const val CLOSED_WORLD_NOTE: String = "calculated from the pages you can see"

    /** The database blocks of [pageId] (live, in page order) with their views resolved for the agent. */
    suspend fun databasesOf(place: McpPlace, view: SqlStateView, pageId: PageId): List<AgentDatabase> =
        McpPlaces.liveBlocks(view, pageId).filter(McpMarkdown::isDatabase).map { block -> databaseOf(place, view, block) }

    suspend fun databaseOf(place: McpPlace, view: SqlStateView, block: Block): AgentDatabase {
        val config = parseDatabaseBlock(block.text) ?: return AgentDatabase(block, null, emptyList())
        val views = liveSlots(config).map { (slotId, slot) ->
            when (slot) {
                is ViewSlot.Local -> AgentView(slotId, slot, slot.view, null)
                is ViewSlot.Saved -> {
                    // A16: a saved view shown on a page the agent can see is visible to it; checked anyway.
                    if (!place.policy.canViewSavedView(slot.savedViewId)) {
                        AgentView(slotId, slot, null, "a saved view you can't see")
                    } else {
                        when (val state = savedViewState(view.savedView(slot.savedViewId))) {
                            is SavedViewState.Live -> AgentView(slotId, slot, state.view, null)
                            is SavedViewState.Deleted -> AgentView(slotId, slot, null, "a saved view that was deleted")
                            is SavedViewState.Unreadable -> AgentView(slotId, slot, null, "a saved view written by a newer Hiki")
                            SavedViewState.Missing -> AgentView(slotId, slot, null, "a saved view that isn't available")
                        }
                    }
                }
            }
        }
        return AgentDatabase(block, config, views)
    }

    /** What picking a block and view by the tool's arguments gave. */
    sealed interface Picked {
        class Found(val database: AgentDatabase, val view: AgentView) : Picked

        class Problem(val message: String) : Picked
    }

    /** The block ([blockInput], or the page's only database) and view ([viewInput]: a view id or name, or the first). */
    fun pick(databases: List<AgentDatabase>, blockInput: String?, viewInput: String?): Picked {
        if (databases.isEmpty()) return Picked.Problem("This page has no database. read_page shows a database's block_id where there is one.")
        val database = when (blockInput) {
            null -> databases.singleOrNull() ?: return Picked.Problem(
                "This page has ${databases.size} databases: pass block_id (one of ${databases.joinToString { it.block.id.value }}).",
            )
            else -> databases.firstOrNull { it.block.id.value == blockInput.trim() }
                ?: return Picked.Problem("block_id ${blockInput.take(64)} is not a database block of this page. read_page lists its databases with their block_id.")
        }
        if (database.config == null) return Picked.Problem("This database was written by a newer version of Hiki and can't be read here.")
        if (database.views.isEmpty()) return Picked.Problem("This database has no views.")
        val view = when (viewInput) {
            null -> database.views.first()
            else -> {
                val wanted = viewInput.trim()
                database.views.firstOrNull { it.slotId.value == wanted }
                    ?: database.views.filter { it.view?.name == wanted }.singleOrNull()
                    ?: database.views.filter { it.view?.name.equals(wanted, ignoreCase = true) }.singleOrNull()
                    ?: return Picked.Problem(
                        "This database has no view \"${wanted.take(80)}\". Its views: ${database.views.joinToString { "\"${it.name}\" (view_id ${it.slotId.value})" }}.",
                    )
            }
        }
        return Picked.Found(database, view)
    }

    // ---- Selecting rows ----

    /** One row in display order, with the label of its group (null: ungrouped). */
    class ShownRow(val group: String?, val row: RowResult)

    /** A view's rows after the agent's filter, search and sort. */
    class Selection(
        val result: ViewResult,
        val rows: List<ShownRow>,
        val groupCounts: Map<String, Int>,
        val emptyGroups: List<String>,
        /** A board with swimlanes: per column (group label), its cards per lane ("Low: 3 · High: 0"), every lane in order. */
        val laneCounts: Map<String, String> = emptyMap(),
    )

    sealed interface Selected {
        class Rows(val selection: Selection) : Selected

        /** The view (or the agent's filter or sort) can't be evaluated: [message] says why. */
        class Problem(val message: String) : Selected
    }

    /** The rows of [view] on [hostPageId] in [agentIndex], narrowed by [filter], [search] and reordered by [sort]. */
    suspend fun select(
        agentIndex: AgentQueryIndex,
        blockId: io.hiki.core.model.BlockId,
        hostPageId: PageId,
        view: ViewConfig,
        filter: String?,
        sort: String?,
        search: String?,
    ): Selected {
        val result = agentIndex.evaluate(ViewRequest(blockId, hostPageId, view))
        viewProblem(result, view)?.let { return Selected.Problem(it) }
        var keepPages: Set<PageId>? = null
        var keepItems: Set<Pair<PageId, String>>? = null
        var order: Map<PageId, Int>? = null
        if (filter != null || sort != null) {
            val composed = composeQuery(agentIndex, result.sourceTypes, filter, sort)
            val composedView = ViewConfig(name = "query", kind = ViewKind.Table, query = StoredCode(composed.text), rowMode = view.rowMode, showIncomplete = view.showIncomplete)
            val narrowed = agentIndex.evaluate(ViewRequest(blockId, hostPageId, composedView))
            when (val status = narrowed.status) {
                is ViewStatus.QueryError -> return Selected.Problem(composed.explain(status.diagnostic.range.start, status.diagnostic.range.end, status.diagnostic.message))
                is ViewStatus.Failed -> return Selected.Problem("The filter couldn't be evaluated: ${status.message}")
                ViewStatus.NoSource -> return Selected.Problem("This view has no source types, so it can't be filtered.")
                else -> Unit
            }
            if (filter != null) {
                keepPages = narrowed.rows.mapTo(HashSet()) { it.pageId }
                if (view.rowMode == RowMode.PerInstance) {
                    keepItems = narrowed.rows.flatMap { it.instanceRows }.mapNotNullTo(HashSet()) { row -> row.item?.let { row.pageId to it.path.storageKey } }
                }
            }
            if (sort != null) order = narrowed.rows.withIndex().reversed().associate { (index, row) -> row.pageId to index }
        }
        val query = search?.let(TextSearch::normalizeQuery)?.takeIf { it.isNotEmpty() }
        val columns = shownColumns(result)

        fun narrow(row: RowResult): RowResult? {
            if (keepPages != null && row.pageId !in keepPages) return null
            val instances = if (keepItems == null) row.instanceRows else row.instanceRows.filter { instance -> instance.item?.let { (instance.pageId to it.path.storageKey) in keepItems } ?: true }
            val narrowed = row.copy(instanceRows = instances)
            if (query != null) {
                val texts = (listOf(narrowed) + instances).flatMap { rowTexts(agentIndex, it, columns, Int.MAX_VALUE) }
                if (texts.none { TextSearch.contains(it, query) }) return null
            }
            return narrowed
        }

        fun ordered(rows: List<RowResult>): List<RowResult> =
            if (order == null) rows else rows.sortedBy { order[it.pageId] ?: Int.MAX_VALUE }

        val shown = ArrayList<ShownRow>()
        val groupCounts = LinkedHashMap<String, Int>()
        val emptyGroups = ArrayList<String>()
        val laneCounts = LinkedHashMap<String, String>()
        if (result.grouped) {
            for (group in result.groups) {
                val rows = ordered(group.rows.mapNotNull(::narrow))
                if (rows.isEmpty()) {
                    emptyGroups += group.label
                    continue
                }
                groupCounts[group.label] = rows.size
                // Swimlanes (user decision 2026-11-25): each lane's share of the column, counted from the rows shown.
                if (result.lanes.isNotEmpty()) {
                    laneCounts[group.label] = result.lanes.withIndex().joinToString(" · ") { (laneIndex, lane) ->
                        "${lane.label.ifEmpty { "No value" }}: ${rows.count { it.laneIndex == laneIndex }}"
                    }
                }
                rows.forEach { shown += ShownRow(group.label, it) }
            }
        } else {
            ordered(result.rows.mapNotNull(::narrow)).forEach { shown += ShownRow(null, it) }
        }
        return Selected.Rows(Selection(result, shown, groupCounts, emptyGroups, laneCounts))
    }

    /** Why [result] has no rows to show, if it can't be evaluated. */
    private fun viewProblem(result: ViewResult, view: ViewConfig): String? = when (val status = result.status) {
        ViewStatus.NoSource -> "This view has no source types yet (its query is empty)."
        is ViewStatus.QueryError -> "This view's query has an error at character ${status.diagnostic.range.start + 1}: ${status.diagnostic.message}. Its query: ${oneLine(view.query.text)}"
        is ViewStatus.Failed -> "This view couldn't be evaluated: ${status.message}"
        else -> null
    }

    /** The agent's filter and sort as a query over the view's sources, with where each part starts. */
    private class Composed(val text: String, val filterStart: Int, val filter: String?, val sortStart: Int, val sort: String?) {
        fun explain(start: Int, end: Int, message: String): String {
            fun at(part: String, partStart: Int, label: String): String {
                val from = (start - partStart).coerceIn(0, part.length)
                val to = (end - partStart).coerceIn(from, part.length)
                val marker = " ".repeat(from) + "^".repeat((to - from).coerceAtLeast(1))
                return "The $label has an error at character ${from + 1}: $message\n  $part\n  $marker"
            }
            return when {
                filter != null && start >= filterStart && start <= filterStart + filter.length -> at(filter, filterStart, "filter")
                sort != null && start >= sortStart && start <= sortStart + sort.length -> at(sort, sortStart, "sort")
                else -> "The filter or sort isn't a complete expression (check brackets and quotes): $message"
            }
        }
    }

    private fun composeQuery(agentIndex: AgentQueryIndex, sources: List<TypeId>, filter: String?, sort: String?): Composed {
        val syntax = HIKI_SYNTAX
        val names = sources.mapNotNull { agentIndex.index.registry.type(it)?.name }.map(syntax::name)
        val builder = StringBuilder("${syntax.function(io.hiki.core.lang.BuiltinFunction.Pages)}(${names.joinToString(", ")})")
        var filterStart = -1
        var sortStart = -1
        if (filter != null) {
            builder.append("\n.${syntax.method(io.hiki.core.lang.BuiltinMethod.Where)}(")
            filterStart = builder.length
            builder.append(filter).append(')')
        }
        if (sort != null) {
            builder.append("\n.${syntax.method(io.hiki.core.lang.BuiltinMethod.Sort)}(")
            sortStart = builder.length
            builder.append(sort).append(')')
        }
        return Composed(builder.toString(), filterStart, filter, sortStart, sort)
    }

    // ---- Rendering ----

    /** The columns shown: the title first, then the view's columns the agent can see (a removed or hidden one is left out). */
    fun shownColumns(result: ViewResult): List<ColumnResult> = result.columns.filter { !it.label.removed }

    /** The cell texts of [row], in [columns] order. */
    private fun rowTexts(agentIndex: AgentQueryIndex, row: RowResult, columns: List<ColumnResult>, cellChars: Int): List<String> {
        val valuesVisible = agentIndex.valuesVisible(row.pageId)
        return columns.map { column ->
            val text = when {
                column.kind == FieldKind.Title -> row.instanceLabel?.let { "↳ $it" } ?: row.title.ifBlank { "Untitled" }
                // Property access Hidden (A16): only the title and tags; never a value, computed or not.
                !valuesVisible && column.kind != FieldKind.Tags -> "(hidden)"
                else -> cellText(agentIndex, row.cells[column.key])
            }
            clip(text, cellChars)
        }
    }

    private fun cellText(agentIndex: AgentQueryIndex, cell: CellResult?): String {
        if (cell == null) return ""
        return cell.values.joinToString("; ") { value ->
            val text = when (val state = value.state) {
                is CellState.Present -> valueText(agentIndex, state.value)
                CellState.Empty -> ""
                CellState.Missing -> "(missing)"
                is CellState.Invalid -> "(invalid value)"
                is CellState.Computed -> valueText(agentIndex, state.value)
                is CellState.Error -> "(formula error)"
            }
            if (value.label != null && cell.values.size > 1) "${value.label}: $text" else text
        }
    }

    private fun valueText(agentIndex: AgentQueryIndex, value: LangValue): String = when (value) {
        LangValue.Empty -> ""
        is LangValue.Number -> formatNumber(value.value)
        is LangValue.Text -> value.value
        is LangValue.Checkbox -> if (value.value) "yes" else "no"
        is LangValue.Date -> value.value
        is LangValue.DateTime -> value.value
        is LangValue.Choice -> value.label
        is LangValue.ListValue -> value.values.joinToString(", ") { valueText(agentIndex, it) }
        is LangValue.Items -> "${value.items.size} page${if (value.items.size == 1) "" else "s"}"
        is LangValue.Item -> agentIndex.titleOf(value.ref.pageId)
    }

    private fun clip(text: String, chars: Int): String {
        val oneLine = text.replace('\r', ' ').replace('\n', ' ')
        return if (oneLine.length <= chars) oneLine else oneLine.take(chars - 1) + "…"
    }

    private fun cell(text: String): String = text.replace("\\", "\\\\").replace("|", "\\|")

    fun oneLine(code: String): String = code.lines().joinToString(" ") { it.trim() }.trim()

    /** The header lines of a view: name, kind, ids, query and the block's other views. */
    fun viewHeader(database: AgentDatabase, shown: AgentView, view: ViewConfig): String = buildString {
        append("**Database view \"${view.name}\"** (${kindName(view.kind)}, ${if (view.rowMode == RowMode.PerInstance) "one row per item" else "one row per page"})")
        append(" · block_id ${database.block.id.value} · view_id ${shown.slotId.value}")
        if (shown.isSaved) append(" · saved view (shared by every page that shows it)")
        append('\n')
        append("- query: `${oneLine(view.query.text).ifEmpty { "(none)" }}`\n")
        val others = database.views.filter { it.slotId != shown.slotId }
        if (others.isNotEmpty()) {
            append("- other views: ")
            append(others.joinToString { other -> "\"${other.name}\" (${other.view?.let { kindName(it.kind) } ?: other.problem}, view_id ${other.slotId.value})" })
            append('\n')
        }
    }

    fun kindName(kind: ViewKind): String = when (kind) {
        ViewKind.Table -> "table"
        ViewKind.Board -> "board"
    }

    /** The count line: rows, groups, incomplete pages left out; always the closed-world note (A23: never only when something was cut). */
    fun countLine(selection: Selection): String = buildString {
        val rows = selection.rows.size
        append("- $rows row${if (rows == 1) "" else "s"}")
        if (selection.groupCounts.isNotEmpty()) append(" in ${selection.groupCounts.size} group${if (selection.groupCounts.size == 1) "" else "s"}")
        append(" ($CLOSED_WORLD_NOTE)")
        val incomplete = selection.result.hiddenIncompleteCount
        if (incomplete > 0 && !selection.result.status.let { it is ViewStatus.QueryError }) append("; $incomplete incomplete page${if (incomplete == 1) "" else "s"} left out")
        append('\n')
        if (selection.emptyGroups.isNotEmpty()) append("- empty ${if (selection.result.boardNeedsSelect) "groups" else "columns"}: ${selection.emptyGroups.joinToString { "\"$it\"" }}\n")
        if (selection.result.boardNeedsSelect) append("- note: this board has no columns yet (set them with update_database_view and a query ending in .group(it.<a select property>))\n")
        for (warning in selection.result.warnings) append("- warning: ${warning.message}\n")
    }

    /** [rows] as Markdown tables (a heading per group), each row with its page_id; null if it would exceed [maxChars]. */
    fun table(agentIndex: AgentQueryIndex, selection: Selection, rows: List<ShownRow>, cellChars: Int, maxChars: Int): Pair<String, Int> {
        val columns = shownColumns(selection.result)
        val header = "| " + (columns.map { column -> cell(column.label.name + (column.label.typeChip?.let { " ($it)" } ?: "")) } + "page_id").joinToString(" | ") + " |\n" +
            "|" + "---|".repeat(columns.size + 1) + "\n"
        val out = StringBuilder()
        var group: String? = null
        var started = false
        var shownCount = 0
        for (shownRow in rows) {
            val lines = StringBuilder()
            if (!started || shownRow.group != group) {
                if (started) lines.append('\n')
                if (shownRow.group != null) {
                    lines.append("#### ${shownRow.group} (${selection.groupCounts[shownRow.group] ?: 0})\n")
                    selection.laneCounts[shownRow.group]?.let { lines.append("swimlanes: ").append(it).append("\n\n") }
                }
                lines.append(header)
            }
            for (row in listOf(shownRow.row) + shownRow.row.instanceRows) {
                lines.append("| ").append((rowTexts(agentIndex, row, columns, cellChars).map(::cell) + row.pageId.value).joinToString(" | ")).append(" |\n")
            }
            if (out.length + lines.length > maxChars && shownCount > 0) break
            out.append(lines)
            group = shownRow.group
            started = true
            shownCount++
        }
        return out.toString() to shownCount
    }

    /**
     * A database block as `read_page` shows it: the first view's header, and its rows inline only when tiny
     * ([INLINE_MAX_ROWS], [INLINE_MAX_CHARS]); otherwise the count and the filter-first way on (get_database, then
     * query_database). Tiny views stay inline so a page with a short list reads as it looks.
     */
    suspend fun inline(agentIndex: AgentQueryIndex, database: AgentDatabase, hostPageId: PageId): String = buildString {
        if (database.config == null) {
            append("[Database] (written by a newer version of Hiki; it can't be read here)")
            return@buildString
        }
        val first = database.views.firstOrNull()
        if (first == null) {
            append("[Database] (no views) · block_id ${database.block.id.value}")
            return@buildString
        }
        val view = first.view
        if (view == null) {
            append("[Database view: ${first.problem}] · block_id ${database.block.id.value} · view_id ${first.slotId.value}\n")
            val others = database.views.drop(1)
            if (others.isNotEmpty()) append("- other views: ${others.joinToString { "\"${it.name}\" (view_id ${it.slotId.value})" }}\n")
            return@buildString
        }
        append(viewHeader(database, first, view))
        when (val selected = select(agentIndex, database.block.id, hostPageId, view, filter = null, sort = null, search = null)) {
            is Selected.Problem -> append("- ${selected.message}\n")
            is Selected.Rows -> {
                val selection = selected.selection
                append(countLine(selection))
                val rowCount = selection.rows.sumOf { 1 + it.row.instanceRows.size }
                val (table, shown) = if (rowCount > INLINE_MAX_ROWS) "" to 0 else table(agentIndex, selection, selection.rows, INLINE_CELL_CHARS, INLINE_MAX_CHARS)
                when {
                    selection.rows.isEmpty() -> append("(no rows)\n")
                    rowCount > INLINE_MAX_ROWS || shown < selection.rows.size -> append(
                        "Rows not shown here: ${selection.rows.size} rows (read_page shows at most $INLINE_MAX_ROWS rows or $INLINE_MAX_CHARS characters). " +
                            "Call get_database with block_id ${database.block.id.value} for its properties and choices, then query_database " +
                            "with a filter to read the rows you need.\n",
                    )
                    else -> append(table)
                }
            }
        }
    }

    // ---- Setup (get_database) ----

    /**
     * A database block's setup for `get_database`: every view (name, kind, view_id, query, row count) and the
     * properties of the views' source types (how to write each in a filter, its value type, a select's choices), with
     * a filter example; no rows. Types and properties are those of the agent's schema closure, counts of visible rows.
     */
    suspend fun setup(agentIndex: AgentQueryIndex, database: AgentDatabase, hostPageId: PageId): String = buildString {
        append("## Database · block_id ${database.block.id.value}\n")
        if (database.config == null) {
            append("Written by a newer version of Hiki; it can't be read here.\n")
            return@buildString
        }
        if (database.views.isEmpty()) {
            append("It has no views.\n")
            return@buildString
        }
        val sources = LinkedHashSet<TypeId>()
        append("Views (the first is the default; pass a view's view_id or name as `view`):\n")
        for (agentView in database.views) {
            val view = agentView.view
            if (view == null) {
                append("- \"${agentView.name}\" · view_id ${agentView.slotId.value}: ${agentView.problem}\n")
                continue
            }
            append("- \"${view.name}\" (${kindName(view.kind)}, ${if (view.rowMode == RowMode.PerInstance) "one row per item" else "one row per page"})")
            append(" · view_id ${agentView.slotId.value}")
            if (agentView.isSaved) append(" · saved view")
            append('\n')
            append("  - query: `${oneLine(view.query.text).ifEmpty { "(none)" }}`\n")
            // OPS 18: a board's columns live in its board options, not in the query's `.group(…)` (that is swimlanes).
            boardColumns(agentIndex.index.registry, view)?.let { columns -> append("  - board columns: `$columns`\n") }
            when (val selected = select(agentIndex, database.block.id, hostPageId, view, filter = null, sort = null, search = null)) {
                is Selected.Problem -> append("  - ${selected.message}\n")
                is Selected.Rows -> {
                    val selection = selected.selection
                    sources += selection.result.sourceTypes
                    val rows = selection.rows.size
                    append("  - $rows row${if (rows == 1) "" else "s"}")
                    if (selection.groupCounts.isNotEmpty()) {
                        append(" in ${selection.groupCounts.size} group${if (selection.groupCounts.size == 1) "" else "s"} (")
                        append(selection.groupCounts.entries.joinToString { (label, count) -> "\"$label\": $count" })
                        append(')')
                    }
                    append(" ($CLOSED_WORLD_NOTE)")
                    val incomplete = selection.result.hiddenIncompleteCount
                    if (incomplete > 0) append("; $incomplete incomplete page${if (incomplete == 1) "" else "s"} left out")
                    append('\n')
                    for ((column, lanes) in selection.laneCounts) append("    - \"$column\" by swimlane: $lanes\n")
                }
            }
        }
        val registry = agentIndex.index.registry
        val syntax = HIKI_SYNTAX
        val element = "it"
        var example: String? = null
        if (sources.isNotEmpty()) {
            append("\nProperties of its source types, as a filter on `$element` writes them:\n")
            for (typeId in sources) {
                val type = registry.type(typeId) ?: continue
                append("- type ${syntax.name(type.name)}:\n")
                append("  - `$element.${syntax.method(io.hiki.core.lang.BuiltinMethod.Title)}()`: the page title (text)\n")
                for (property in registry.liveDefinitions(typeId)) {
                    val path = registry.propertyChain(property.id).joinToString(".") { syntax.name(it.name) }
                    val written = "$element.$path"
                    append("  - `$written`: ${describeValueType(registry, property.valueType)}")
                    if (property.valueType == io.hiki.core.model.ValueType.Computed) {
                        property.formula?.text?.let { formula -> append(" = `${clip(oneLine(formula), FORMULA_CHARS)}`") }
                    }
                    append('\n')
                    if (example == null) {
                        val select = property.valueType as? io.hiki.core.model.ValueType.Select
                        val literal = select?.choices?.firstNotNullOfOrNull { syntax.textLiteral(it.label) }
                        if (literal != null) example = "$written == $literal"
                    }
                }
            }
        }
        val filterExample = example ?: "${syntax.textLiteral("word")} in $element.${syntax.method(io.hiki.core.lang.BuiltinMethod.Title)}()"
        append("\nNext: write a filter on `$element` (get_formula_docs explains the language), e.g. `$filterExample`, and ")
        append("call query_database with page_id, block_id ${database.block.id.value} and that filter (or a search). It returns at most ")
        append("$QUERY_MAX_MATCHING_ROWS matching rows.\n")
    }

    private const val FORMULA_CHARS = 200

    /** A board's columns as a filter on `it` writes them (`it.status`), from its board options; null for tables and unset columns. */
    private fun boardColumns(registry: io.hiki.core.properties.TypeRegistry, view: ViewConfig): String? {
        if (view.kind != ViewKind.Board) return null
        val key = view.board?.columns ?: return null
        val syntax = HIKI_SYNTAX
        return when (val field = io.hiki.core.databases.parseFieldKey(key)) {
            io.hiki.core.databases.FieldRef.Title -> "it.${syntax.method(io.hiki.core.lang.BuiltinMethod.Title)}()"
            io.hiki.core.databases.FieldRef.Tags -> "it.tags"
            is io.hiki.core.databases.FieldRef.Property ->
                field.path.lastOrNull()?.let { last -> "it." + registry.propertyChain(last).joinToString(".") { syntax.name(it.name) } }
            is io.hiki.core.databases.FieldRef.Shared -> "it.${syntax.name(field.name)}"
            null -> null
        }
    }

    /** A value type as get_database names it. */
    internal fun describeValueType(registry: io.hiki.core.properties.TypeRegistry, valueType: io.hiki.core.model.ValueType): String = when (valueType) {
        io.hiki.core.model.ValueType.Text -> "text"
        io.hiki.core.model.ValueType.Number -> "number"
        io.hiki.core.model.ValueType.Checkbox -> "checkbox (true or false)"
        io.hiki.core.model.ValueType.Date -> "date (YYYY-MM-DD; compare with today())"
        io.hiki.core.model.ValueType.DateTime -> "date-time"
        io.hiki.core.model.ValueType.Tag -> "tag"
        io.hiki.core.model.ValueType.Group -> "group (its subproperties follow)"
        io.hiki.core.model.ValueType.Computed -> "computed"
        is io.hiki.core.model.ValueType.Select ->
            if (valueType.choices.isEmpty()) "select (no choices yet)" else "select, choices ${valueType.choices.joinToString { "\"${it.label}\"" }}"
        is io.hiki.core.model.ValueType.ListOf -> "list of ${describeValueType(registry, valueType.element)}"
        is io.hiki.core.model.ValueType.TypeRef -> "an embedded ${registry.type(valueType.typeId)?.name?.let { "\"$it\"" } ?: "type"} (its properties: .<name>)"
    }
}
