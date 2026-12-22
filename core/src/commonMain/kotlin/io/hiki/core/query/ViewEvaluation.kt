package io.hiki.core.query

import io.hiki.core.databases.AggregateKind
import io.hiki.core.databases.BuilderQuery
import io.hiki.core.databases.ColumnConfig
import io.hiki.core.databases.ColumnLabel
import io.hiki.core.databases.ComputedResult
import io.hiki.core.databases.Condition
import io.hiki.core.databases.FieldKey
import io.hiki.core.databases.FieldKind
import io.hiki.core.databases.FieldRef
import io.hiki.core.databases.FooterCell
import io.hiki.core.databases.FooterPart
import io.hiki.core.databases.FooterResult
import io.hiki.core.databases.FooterValue
import io.hiki.core.databases.GroupHeaderConfig
import io.hiki.core.databases.ROWS
import io.hiki.core.databases.RowMode
import io.hiki.core.databases.TITLE_COLUMN_WIDTH
import io.hiki.core.databases.ViewConfig
import io.hiki.core.databases.ViewKind
import io.hiki.core.databases.aggregate
import io.hiki.core.databases.aggregateError
import io.hiki.core.databases.columnLabel
import io.hiki.core.databases.fieldKey
import io.hiki.core.databases.fieldKind
import io.hiki.core.databases.parseFieldKey
import io.hiki.core.databases.sharedKeyOf
import io.hiki.core.lang.CheckedProgram
import io.hiki.core.lang.Conjunct
import io.hiki.core.lang.Diagnostic
import io.hiki.core.lang.EvaluationResult
import io.hiki.core.lang.EvaluationScope
import io.hiki.core.lang.Evaluator
import io.hiki.core.lang.FormulaData
import io.hiki.core.lang.FormulaPlace
import io.hiki.core.lang.HikiLanguage
import io.hiki.core.lang.ItemRef
import io.hiki.core.lang.LangContext
import io.hiki.core.lang.LangSchema
import io.hiki.core.lang.LangType
import io.hiki.core.lang.LangValue
import io.hiki.core.lang.QueryGroup
import io.hiki.core.lang.QueryShape
import io.hiki.core.lang.Severity
import io.hiki.core.lang.SourceRange
import io.hiki.core.lang.compareTitles
import io.hiki.core.lang.compareValues
import io.hiki.core.lang.formatNumber
import io.hiki.core.lang.hikiLanguage
import io.hiki.core.lang.isEmpty
import io.hiki.core.lang.queryShape
import io.hiki.core.model.BlockId
import io.hiki.core.model.ChoiceId
import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.properties.CompletenessIssue
import io.hiki.core.properties.PreviewValue
import io.hiki.core.properties.TypeRegistry
import io.hiki.core.properties.kindMatches
import io.hiki.core.properties.resolvePageProperties
import io.hiki.core.properties.resolvePreview

/**
 * What to show (D4.3): a stored view, or the settings dialog's draft (D10), with `this` bound to [hostPageId].
 * [keepVisible]: pages created or edited in this view since it was opened; they stay with "doesn't match this view"
 * (D7.2; device-local, never stored).
 */
data class ViewRequest(
    val blockId: BlockId?,
    val hostPageId: PageId,
    val view: ViewConfig,
    val keepVisible: Set<PageId> = emptySet(),
)

sealed interface ViewStatus {
    data object Ready : ViewStatus

    /** The view has no source types yet (a new block, G1): "Choose source types". */
    data object NoSource : ViewStatus

    /** The query has an error: the banner "This view's query has an error" with the message (proposed 40). */
    data class QueryError(val diagnostic: Diagnostic) : ViewStatus

    /** Evaluation failed (the step limit, D3.6): shown like a query error. */
    data class Failed(val message: String, val range: SourceRange?) : ViewStatus

    /** The engine hasn't produced a result yet. */
    data object Loading : ViewStatus
}

/** Where a cell's value lives, for editing it (D7): the page and the full path of the slot. */
data class ValueRef(val pageId: PageId, val path: ValuePath)

/** A cell value's state (ui-databases.md "Values"). */
sealed interface CellState {
    /** A value of the property's kind (a list property: the list of its elements). */
    data class Present(val value: LangValue) : CellState

    /** Explicitly empty, and the property may be empty. */
    data object Empty : CellState

    /** No value, or an empty one where the property may not be empty: "Missing" (the page is incomplete). */
    data object Missing : CellState

    /** A value of another kind kept aside after a retype (properties.md §2.3); the page is incomplete. */
    data class Invalid(val value: PropertyValue) : CellState

    /** A computed property's value (D5). */
    data class Computed(val value: LangValue) : CellState

    /** A computed property whose formula fails (D12.2): "Formula error". */
    data class Error(val message: String) : CellState
}

/**
 * One value in a cell. [ref] is where it is stored (null for the title, tags and computed values, which are edited
 * otherwise); [item] the item it was read from; [label] names the holder when a cell has several values ("review",
 * "page", D4.3); [property] is the property whose slot [ref] is.
 */
data class CellValue(
    val ref: ValueRef?,
    val item: ItemRef?,
    val label: String?,
    val state: CellState,
    val property: PropertyId? = null,
)

/** A cell: several values in per-page mode on a page with several instances (each edited separately). */
data class CellResult(val values: List<CellValue>)

/** Why a row kept visible doesn't match the view (D7.2). */
data class MatchExplanation(val reasons: List<MismatchReason>)

sealed interface MismatchReason {
    data class Incomplete(val issues: List<CompletenessIssue>) : MismatchReason

    /** A condition of the query fails: [conditionText] as written, and the builder's condition when it has one. */
    data class ConditionFails(val conditionText: String, val range: SourceRange, val condition: Condition? = null) : MismatchReason

    /** The page no longer implements (or holds an instance of) a source type. */
    data object NotInSource : MismatchReason

    data object Trashed : MismatchReason

    /** The query leaves it out for another reason (a group key without a fallback, a text-only query's logic). */
    data object LeftOut : MismatchReason
}

/**
 * One row (D4.3): a page, its matching items' values per column. In per-instance mode [instanceRows] are its matching
 * instances (the page row's own cells then read the page's own items only). [instanceLabel] names an instance row's
 * holder ("review"). [matches] is false only for [ViewRequest.keepVisible] pages, with [mismatch] saying why.
 * [groupIndex] is the row's group in [ViewResult.groups] (a page in several groups has a row in each).
 */
data class RowResult(
    val pageId: PageId,
    val item: ItemRef?,
    val title: String,
    val typeIds: List<TypeId>,
    val issues: List<CompletenessIssue>,
    val matches: Boolean,
    val mismatch: MatchExplanation?,
    val cells: Map<FieldKey, CellResult>,
    val instanceRows: List<RowResult> = emptyList(),
    val instanceLabel: String? = null,
    val groupIndex: Int? = null,
    /** A board card's swimlane in [ViewResult.lanes] (its column is [groupIndex]); null without swimlanes. */
    val laneIndex: Int? = null,
)

/**
 * One swimlane of a board (ui-databases.md "Board: columns and swimlanes"): a group of the query, crossing every
 * column. [cells] hold its cards per column, aligned with [ViewResult.groups] (the columns). [count]: its cards.
 */
data class LaneResult(
    val key: String,
    val label: String,
    val value: LangValue,
    val page: PageId?,
    val icon: String?,
    val isNoValue: Boolean,
    val count: Int,
    val cells: List<List<RowResult>>,
)

/** A column of the view, in order (the title first): its label, width, value kind and sort direction (null: unsorted). */
data class ColumnResult(
    val key: FieldKey,
    val field: FieldRef?,
    val label: ColumnLabel,
    val width: Int,
    val kind: FieldKind,
    val descending: Boolean?,
)

/** A value in a group header (D6.2): the group page's preview property or a configured field. */
data class HeaderValue(val label: String, val value: CellValue)

/**
 * One group (D6.3). [key] is stable across evaluations; [value] the group key (a page as [LangValue.Item]);
 * [page] set when the group is a page (its header opens it); [isNoValue] for "No value" / a fallback label.
 */
data class GroupResult(
    val key: String,
    val label: String,
    val value: LangValue,
    val page: PageId?,
    val icon: String?,
    val isNoValue: Boolean,
    val count: Int,
    val rows: List<RowResult>,
    val headerValues: List<HeaderValue>,
    val footer: FooterResult?,
)

/** A page left out because it is incomplete ("2 incomplete pages hidden (Snow Crash, Tax return)"). */
data class HiddenPage(val pageId: PageId, val title: String)

/**
 * A view's result (D4.3). [rows] in display order (grouped rows carry their group index; [groups] hold the same rows
 * per group); [builder] the builder's model when the query has one ([textOnly] otherwise). A board ([ViewKind.Board])
 * has one group per choice of [boardProperty] plus "No value", empty ones included; [boardNeedsSelect] when its query
 * has no select group ("Choose a property for the columns").
 */
data class ViewResult(
    val status: ViewStatus,
    val textOnly: Boolean,
    val builder: BuilderQuery?,
    val sourceTypes: List<TypeId>,
    val columns: List<ColumnResult>,
    val rows: List<RowResult>,
    val grouped: Boolean,
    val groups: List<GroupResult>,
    val footer: FooterResult?,
    val hiddenIncomplete: List<HiddenPage>,
    val unboundThis: List<String>,
    val warnings: List<Diagnostic>,
    val boardProperty: PropertyId? = null,
    val boardNeedsSelect: Boolean = false,
    val dependencies: ViewDependencies = ViewDependencies.NONE,
    /**
     * A board's swimlanes (the query's group, OPS 18), each with its cards per column ([groups] are the columns, their
     * counts across every lane); empty without swimlanes (one band: [groups] hold the cards).
     */
    val lanes: List<LaneResult> = emptyList(),
    /** A board's layout: its columns, lanes and options ([io.hiki.core.databases.effectiveBoard]); null for a table. */
    val board: io.hiki.core.databases.EffectiveBoard? = null,
    /**
     * The field a card changes when it moves to another swimlane: the lanes group by a select or text property of the
     * cards' type (`.group(it.priority)`); null when cards can't change lanes (Tags, a matching page, a formula).
     */
    val laneField: FieldRef.Property? = null,
) {
    /** "N incomplete pages hidden". */
    val hiddenIncompleteCount: Int get() = hiddenIncomplete.size
}

/**
 * What a live view reads (D4.3), to decide whether an [IndexDelta] re-evaluates it. [types] with the types they embed
 * (completeness reads those too); [pages] read whole (the host, group pages, `page(id)`); [childrenOf]: `children()`.
 * [childrenOfPages]: pages whose subpages a computed formula the view shows reads with `children()` (G47);
 * [anyChildren]: a computed formula it reads reads `children()` of pages not known in advance (a nested read), so a
 * change to any subpage counts.
 */
class ViewDependencies(
    val types: Set<TypeId>,
    val pages: Set<PageId>,
    val childrenOf: PageId?,
    val readsToday: Boolean,
    val childrenOfPages: Set<PageId> = emptySet(),
    val anyChildren: Boolean = false,
    /** `pages()`: any page's title, tags, types or placement (created, moved, trashed). */
    val allPages: Boolean = false,
) {
    fun affectedBy(delta: IndexDelta, registry: TypeRegistry): Boolean {
        if (delta.schemaChanged) return true
        if (types.isEmpty() && pages.isEmpty() && childrenOf == null && childrenOfPages.isEmpty() && !anyChildren && !allPages) return false
        for (change in delta.pages.values) {
            if (change.pageId in pages) return true
            if (allPages && (change.title || change.placement || change.tags || change.memberships.isNotEmpty())) return true
            if (childrenOf != null && childrenOf in change.parents) return true
            if (anyChildren && change.parents.any { it != null }) return true
            if (childrenOfPages.isNotEmpty() && change.parents.any { it in childrenOfPages }) return true
            if (change.itemTypes.none { it in types } && change.memberships.none { it in types }) continue
            if (change.title || change.placement || change.tags || change.memberships.isNotEmpty()) return true
            if (change.properties.any { registry.property(it)?.typeId in types }) return true
            if (change.sharedSlots.any { slot -> registry.allProperties.any { !it.deleted && it.slotSegment.wire == slot && it.typeId in types } }) return true
        }
        return false
    }

    companion object {
        val NONE: ViewDependencies = ViewDependencies(emptySet(), emptySet(), null, false)

        fun of(
            types: Set<TypeId>,
            pages: Set<PageId>,
            childrenOf: PageId?,
            readsToday: Boolean,
            registry: TypeRegistry,
            childrenOfPages: Set<PageId> = emptySet(),
            anyChildren: Boolean = false,
            allPages: Boolean = false,
        ): ViewDependencies {
            val closure = LinkedHashSet<TypeId>()
            for (typeId in types) {
                closure += typeId
                closure += registry.embeddedTransitively(typeId)
            }
            return ViewDependencies(closure, pages, childrenOf, readsToday, childrenOfPages, anyChildren, allPages)
        }
    }
}

/**
 * Evaluates views over a [QueryIndex] (D4, D6, D7.2): pure, non-suspending. The engine makes sure the index has the
 * types and pages a view reads ([requirements]) before calling [evaluate]. Keeps the [LangSchema] of the index's
 * current schema epoch.
 */
class ViewEvaluator(
    private val language: HikiLanguage = hikiLanguage(),
    private val evaluator: Evaluator = Evaluator(),
) {
    private var schema: LangSchema? = null
    private var schemaEpoch = -1L
    private var schemaIndex: QueryIndex? = null

    fun schemaOf(index: QueryIndex): LangSchema {
        val current = schema
        if (current != null && schemaEpoch == index.schemaEpoch && schemaIndex === index) return current
        // With the computed properties' inferred result types and errors (D5.1).
        return index.computed.langSchema.also {
            schema = it
            schemaEpoch = index.schemaEpoch
            schemaIndex = index
        }
    }

    /** The checked query of [request] against the index's schema; null for an empty query. */
    fun check(index: QueryIndex, request: ViewRequest): io.hiki.core.lang.Analysis? {
        if (request.view.query.text.isBlank()) return null
        val context = LangContext(schemaOf(index), index.typesOf(request.hostPageId).toSet(), place = FormulaPlace.Query)
        return language.analyze(request.view.query.text, context)
    }

    /**
     * What the index must hold to evaluate [request] (D4.2): the types it reads (its query, columns, footers) and the
     * pages whose values it reads directly (the host, `page(id)`, the host's subpages for `children()`).
     */
    fun requirements(index: QueryIndex, request: ViewRequest): Requirements {
        val types = LinkedHashSet<TypeId>()
        val pages = LinkedHashSet<PageId>()
        pages += request.hostPageId
        var allPages = false
        val analysis = check(index, request)
        val program = analysis?.program
        if (program != null) {
            val shape = program.queryShape()
            types += shape.readTypes
            pages += shape.pageIds
            if (shape.readsChildren) pages += index.allPages.filter { it.parentId == request.hostPageId }.map { it.id }
            allPages = shape.readsAllPages
        }
        for (key in request.view.columns.keys + request.view.footerCells.keys) {
            (parseFieldKey(key) as? FieldRef.Property)?.let { types += it.typeId }
        }
        val registry = index.registry
        for (typeId in types.toList()) types += registry.embeddedTransitively(typeId)
        footerPrograms(index, request, program).values.forEach { footer ->
            footer.queryShape().let { types += it.readTypes; pages += it.pageIds; allPages = allPages || it.readsAllPages }
        }
        allPages = computedRequirements(index, types, pages) || allPages
        return Requirements(types, pages, allPages)
    }

    /**
     * What the computed properties of [types] read (D5.3), added to [types] and [pages]: the types of their formulas'
     * `pages(…)` (transitively through the computed properties they read), the pages they read by id, and the subpages
     * of the pages holding them when a formula reads `children()`. True when one reads `pages()` (every page).
     */
    private fun computedRequirements(index: QueryIndex, types: MutableSet<TypeId>, pages: MutableSet<PageId>): Boolean {
        val computed = index.computed.schema()
        if (computed.formulas.isEmpty()) return false
        types += computed.typesNeededBy(types)
        val registry = index.registry
        for (typeId in types.toList()) types += registry.embeddedTransitively(typeId)
        val childrenOfHolders = HashSet<TypeId>()
        var allPages = false
        for (typeId in types.toList()) {
            for (property in registry.liveDefinitions(typeId)) {
                if (!property.isComputed) continue
                val effective = computed.effective(property.id)
                pages += effective.pages
                allPages = allPages || effective.readsAllPages
                if (effective.readsChildren || effective.nestedChildren) childrenOfHolders += typeId
            }
        }
        if (childrenOfHolders.isEmpty()) return allPages
        val holders = childrenOfHolders.flatMapTo(HashSet()) { index.pagesHolding(it) }
        pages += index.allPages.filter { it.parentId in holders }.map { it.id }
        return allPages
    }

    /** [allPages]: the values of every page must be here too (their tags, for `pages()`). */
    data class Requirements(val types: Set<TypeId>, val pages: Set<PageId>, val allPages: Boolean = false)

    /** Evaluates [request] on [index] (which holds its [requirements]). */
    fun evaluate(index: QueryIndex, request: ViewRequest): ViewResult {
        val view = request.view
        val registry = index.registry
        val analysis = check(index, request)
            ?: return emptyResult(index, request, ViewStatus.NoSource, null, emptyList())
        val program = analysis.program
        val warnings = analysis.diagnostics.filter { it.severity == Severity.Warning }
        if (program == null || analysis.error != null) {
            val diagnostic = analysis.error ?: analysis.diagnostics.firstOrNull() ?: Diagnostic(SourceRange(0, 0), "This query has an error")
            return emptyResult(index, request, ViewStatus.QueryError(diagnostic), null, emptyList()).copy(warnings = warnings)
        }
        return Evaluation(index, request, program, warnings).result()
    }

    /**
     * Why [pageId] doesn't match [request]'s view (D7.2, `engine.explain`): the trash, not a source type any more,
     * incomplete, the conditions that fail. Null if it matches (or the query has an error).
     */
    fun explain(index: QueryIndex, request: ViewRequest, pageId: PageId): MatchExplanation? {
        val program = check(index, request)?.takeIf { it.error == null }?.program ?: return null
        val evaluation = Evaluation(index, request.copy(keepVisible = setOf(pageId)), program, emptyList())
        val result = evaluation.result()
        val rows = result.rows.filter { it.pageId == pageId }
        if (rows.any { it.matches }) return null
        return rows.firstNotNullOfOrNull { it.mismatch } ?: evaluation.explanation(pageId)
    }

    private fun emptyResult(index: QueryIndex, request: ViewRequest, status: ViewStatus, builder: BuilderQuery?, sources: List<TypeId>): ViewResult =
        ViewResult(
            status = status, textOnly = false, builder = builder, sourceTypes = sources,
            columns = columnsOf(request.view, sources, index.registry, null, schemaOf(index)),
            rows = emptyList(), grouped = false, groups = emptyList(), footer = null, hiddenIncomplete = emptyList(),
            unboundThis = emptyList(), warnings = emptyList(),
            dependencies = ViewDependencies.of(emptySet(), setOf(request.hostPageId), null, false, index.registry),
        )

    /** The checked Custom footer formulas of the view, by column key (errors left out). */
    private fun footerPrograms(index: QueryIndex, request: ViewRequest, query: CheckedProgram?): Map<FieldKey, CheckedProgram> {
        val customs = request.view.footerCells.filterValues { it is FooterCell.Custom }
        if (customs.isEmpty()) return emptyMap()
        val rowTypes = (query?.resultType as? LangType.Items)?.types.orEmpty()
        val context = LangContext(
            schemaOf(index), index.typesOf(request.hostPageId).toSet(),
            predefined = mapOf(ROWS to LangType.Items(rowTypes)), place = FormulaPlace.FooterCustom,
        )
        return customs.mapNotNull { (key, cell) ->
            val analysis = language.analyze((cell as FooterCell.Custom).formula.text, context)
            analysis.program?.takeIf { analysis.error == null }?.let { key to it }
        }.toMap()
    }

    private fun footerAnalysis(index: QueryIndex, request: ViewRequest, query: CheckedProgram, formula: String): io.hiki.core.lang.Analysis {
        val rowTypes = (query.resultType as? LangType.Items)?.types.orEmpty()
        val context = LangContext(
            schemaOf(index), index.typesOf(request.hostPageId).toSet(),
            predefined = mapOf(ROWS to LangType.Items(rowTypes)), place = FormulaPlace.FooterCustom,
        )
        return language.analyze(formula, context)
    }

    /** One evaluation of one view: the steps of D4.3 in order. */
    private inner class Evaluation(
        private val index: QueryIndex,
        private val request: ViewRequest,
        private val program: CheckedProgram,
        private val warnings: List<Diagnostic>,
    ) {
        private val view = request.view
        private val registry = index.registry
        private val shape: QueryShape = program.queryShape()
        private val builder = BuilderQuery.fromAst(program, registry)
        private val sourceTypes: List<TypeId> = run {
            val result = (program.resultType as? LangType.Items)?.types.orEmpty()
            (shape.sourceTypes.filter { it in result } + result.sortedBy { it.value }).distinct()
        }
        private val hostTypes = index.typesOf(request.hostPageId)
        private val scope = EvaluationScope(ItemRef(request.hostPageId, ValuePath.ROOT, hostTypes.singleOrNull()))
        private val board = view.kind == ViewKind.Board
        private val boardLayout: io.hiki.core.databases.EffectiveBoard? =
            if (board) io.hiki.core.databases.effectiveBoard(view, shape.groupKeyType, registry) else null
        private val boardSelectId: PropertyId? = boardLayout?.columnsProperty
        private val boardType: TypeId? = boardLayout?.columns?.typeId
        private val lanesOn: Boolean = boardLayout?.lanes == true
        private val rowMode = if (board) RowMode.PerPage else view.rowMode
        private val columns = columnsOf(view, sourceTypes, registry, builder, schemaOf(index))
        private val groupPages = LinkedHashSet<PageId>()

        /** What the view's query reads: a computed value failing on one item reads as empty there (G48, proposed 99). */
        private val queryData: FormulaData = ErrorsAsEmpty(index)

        fun result(): ViewResult {
            val data: FormulaData = ErrorsAsEmpty(if (view.showIncomplete && shape.source == null) AllItems(index) else index)
            val tagged = taggedCandidates()?.mapTo(HashSet()) { it.value }
            val sourceOverride: ((Set<TypeId>) -> List<ItemRef>)? = if (shape.source != null) {
                { types -> if (tagged == null) index.allItems(types) else index.allItems(types).filter { it.pageId.value in tagged } }
            } else {
                null
            }
            val (evaluation, failure) = evaluator.evaluateQuery(program, scope, data, sourceOverride)
            if (evaluation == null) {
                return emptyResult(index, request, ViewStatus.Failed(failure?.message ?: "Formula error", failure?.range), builder, sourceTypes)
                    .copy(textOnly = builder == null, warnings = warnings, unboundThis = program.unboundThis)
            }
            // Completeness: incomplete items are left out unless the view shows them; pages left out only for it are counted.
            val matched = evaluation.items
            val kept = LinkedHashSet<ItemRef>()
            val hidden = LinkedHashMap<PageId, HiddenPage>()
            val pagesWithComplete = HashSet<PageId>()
            for (item in matched) if (index.isComplete(item)) pagesWithComplete += item.pageId
            for (item in matched) {
                if (board && !(item.path.isRoot && item.typeId == boardType)) continue
                if (view.showIncomplete || index.isComplete(item)) {
                    kept += item
                } else if (item.pageId !in pagesWithComplete) {
                    hidden.getOrPut(item.pageId) { HiddenPage(item.pageId, index.title(item)) }
                }
            }
            val keptVisible = request.keepVisible.filter { pageId -> kept.none { it.pageId == pageId } }
            val grouped = evaluation.groups != null || board
            val groups: List<GroupResult>
            val rows: List<RowResult>
            var lanes: List<LaneResult> = emptyList()
            if (board) {
                val built = buildBoard(evaluation.groups, kept, keptVisible)
                groups = built.first
                lanes = built.second
                rows = if (lanes.isEmpty()) groups.flatMap { it.rows } else lanes.flatMap { lane -> lane.cells.flatten() }
            } else if (!grouped) {
                val keptRows = keptVisible.mapNotNull(::mismatchRow)
                rows = buildRows(kept.toList(), null) + keptRows
                groups = emptyList()
            } else {
                groups = buildGroups(evaluation.groups.orEmpty(), kept, keptVisible)
                rows = groups.flatMap { it.rows }
            }
            for (pageId in keptVisible) hidden.remove(pageId)
            // A group filter's hidden groups count nowhere: the footer totals the rows shown (decided 2026-11-25).
            val footerItems = if (shape.groupFiltered) {
                val shownPages = rows.mapTo(HashSet()) { it.pageId }
                kept.filter { it.pageId in shownPages }
            } else {
                kept.toList()
            }
            val footer = if (view.footer) footerOf(rows, footerItems) else null
            return ViewResult(
                status = ViewStatus.Ready,
                textOnly = builder == null,
                builder = builder,
                sourceTypes = sourceTypes,
                columns = columns,
                rows = rows,
                grouped = grouped,
                groups = groups,
                footer = footer,
                hiddenIncomplete = hidden.values.toList(),
                unboundThis = program.unboundThis,
                warnings = warnings,
                boardProperty = boardSelectId,
                boardNeedsSelect = board && boardSelectId == null,
                dependencies = dependencies(),
                lanes = lanes,
                board = boardLayout,
                laneField = laneField(),
            )
        }

        /** The lanes' field when a card can change lanes: a select or text property of the cards' type, read directly. */
        private fun laneField(): FieldRef.Property? {
            if (!lanesOn) return null
            val field = (builder?.group as? io.hiki.core.databases.GroupKey.Field)?.field as? FieldRef.Property ?: return null
            if (field.typeId != boardType || field.holder != null) return null
            val property = registry.property(field.path.lastOrNull() ?: return null) ?: return null
            if (property.isComputed || (property.valueType !is ValueType.Select && property.valueType != ValueType.Text)) return null
            return field
        }

        // ---- Boards (OPS 18: columns from the effective board, the query's group as swimlanes) ----

        /**
         * A board's columns (one per choice of its columns select plus "No value", empty ones left out with Empty
         * columns Hidden; for a required select "No value" only while it has cards) and, when its query groups, its
         * swimlanes (ordered like table groups, empty ones left out, so a "No value" lane always has cards).
         * A card's column is its value of the columns property; its lanes are the query's groups it falls into.
         */
        private fun buildBoard(evaluated: List<QueryGroup>?, kept: Set<ItemRef>, keptVisible: List<PageId>): Pair<List<GroupResult>, List<LaneResult>> {
            val field = boardLayout?.columns ?: return emptyList<GroupResult>() to emptyList()
            val select = boardSelectId?.let { registry.property(it) } ?: return emptyList<GroupResult>() to emptyList()
            val choices = (select.valueType as? ValueType.Select)?.choices.orEmpty()
            val columnValues: List<LangValue> = choices.map { LangValue.Choice(it.id, it.label) } + LangValue.Empty
            val noValueColumn = columnValues.lastIndex
            val choiceColumn = choices.withIndex().associate { (position, choice) -> choice.id to position }
            fun columnOf(item: ItemRef): Int {
                val choiceId = readField(item, field).firstNotNullOfOrNull { value -> ((value.state as? CellState.Present)?.value as? LangValue.Choice)?.choiceId }
                return choiceId?.let(choiceColumn::get) ?: noValueColumn
            }
            // Lanes: the query's groups (a single unnamed band without them).
            data class Lane(val value: LangValue, val items: List<ItemRef>, val visible: MutableList<PageId> = ArrayList())
            val lanes = LinkedHashMap<String, Lane>()
            if (lanesOn && evaluated != null) {
                for (group in evaluated) {
                    val members = group.items.filter { it in kept }
                    if (members.isEmpty()) continue
                    val key = groupKeyOf(group.key)
                    val existing = lanes[key]
                    lanes[key] = if (existing == null) Lane(group.key, members) else existing.copy(items = existing.items + members)
                }
                // Cards the group has no key for (no tags, no value) go into the "No value" lane, last, rather than
                // off the board; page groups leave them out by design (their `?:` fallback is the lane for them).
                if (!pageGroups) {
                    val covered = lanes.values.flatMapTo(HashSet()) { it.items }
                    val rest = kept.filter { it !in covered }
                    if (rest.isNotEmpty()) {
                        val key = groupKeyOf(LangValue.Empty)
                        lanes[key] = lanes[key]?.let { it.copy(items = it.items + rest) } ?: Lane(LangValue.Empty, rest)
                    }
                }
            } else {
                lanes[""] = Lane(LangValue.Empty, kept.toList())
            }
            // Kept-visible pages: into the lanes their items fall into now, else the first lane.
            for (pageId in keptVisible) {
                val laneKeys = if (lanesOn) {
                    val items = candidateItems(pageId)
                    if (items.isEmpty()) emptyList() else evaluator.groupsOf(program, items, scope, queryData)?.map { it.key }.orEmpty()
                } else {
                    emptyList()
                }
                val targets = laneKeys.map { value -> groupKeyOf(value) to value }.ifEmpty { listOf((lanes.keys.firstOrNull() ?: "") to LangValue.Empty) }
                for ((key, value) in targets) lanes.getOrPut(key) { Lane(value, emptyList()) }.visible += pageId
            }
            val orderedLanes = if (lanesOn) {
                val shown = groupFiltered(lanes.entries.toList(), { it.value.value }, { it.value.items }, { it.value.visible.isNotEmpty() })
                groupSorted(shown.sortedWith { first, second -> compareGroups(first.value.value, second.value.value) }, { it.value.value }, { it.value.items })
            } else {
                lanes.entries.toList()
            }
            // Cards per lane and column, as items, then the columns to show.
            val laneColumns = orderedLanes.map { (_, lane) ->
                val byColumn = List(columnValues.size) { ArrayList<ItemRef>() }
                for (item in lane.items) byColumn[columnOf(item)] += item
                val visibleByColumn = List(columnValues.size) { ArrayList<PageId>() }
                for (pageId in lane.visible) {
                    val item = candidateItems(pageId).firstOrNull { it.path.isRoot && it.typeId == boardType }
                    visibleByColumn[item?.let(::columnOf) ?: noValueColumn] += pageId
                }
                byColumn to visibleByColumn
            }
            val hideEmpty = boardLayout.options.emptyColumns == io.hiki.core.databases.EmptyColumns.Hide
            // Proposal 62 (user decision 2026-11-25): a required select (may not be empty) shows "No value" only while
            // it has cards (incomplete pages lacking the value), whatever Empty columns says.
            val required = !select.allowsEmpty
            val shownColumns = columnValues.indices.filter { column ->
                val hasCards = laneColumns.any { (byColumn, visible) -> byColumn[column].isNotEmpty() || visible[column].isNotEmpty() }
                if (column == noValueColumn && required) hasCards else !hideEmpty || hasCards
            }
            val laneResults = ArrayList<LaneResult>()
            val columnRows = List(shownColumns.size) { ArrayList<RowResult>() }
            for ((laneIndex, entry) in orderedLanes.withIndex()) {
                val (key, lane) = entry
                val (byColumn, visible) = laneColumns[laneIndex]
                val cells = shownColumns.mapIndexed { columnIndex, column ->
                    val cellRows = buildRows(byColumn[column], columnIndex) +
                        visible[column].mapNotNull(::mismatchRow).map { it.copy(groupIndex = columnIndex) }
                    if (lanesOn) cellRows.map { it.copy(laneIndex = laneIndex) } else cellRows
                }
                cells.forEachIndexed { columnIndex, cellRows -> columnRows[columnIndex] += cellRows }
                if (lanesOn) {
                    val page = (lane.value as? LangValue.Item)?.ref?.pageId
                    page?.let { groupPages += it }
                    laneResults += LaneResult(
                        key = key,
                        label = groupLabel(lane.value),
                        value = lane.value,
                        page = page,
                        icon = page?.let { index.typesOf(it).firstOrNull() }?.let { registry.type(it)?.icon },
                        isNoValue = lane.value.isEmpty || (lane.value is LangValue.Text && pageGroups),
                        count = cells.sumOf { it.size },
                        cells = cells,
                    )
                }
            }
            val columns = shownColumns.mapIndexed { columnIndex, column ->
                val value = columnValues[column]
                GroupResult(
                    key = groupKeyOf(value),
                    label = if (value.isEmpty) "No value" else groupLabel(value),
                    value = value,
                    page = null,
                    icon = null,
                    isNoValue = value.isEmpty,
                    count = columnRows[columnIndex].size,
                    rows = columnRows[columnIndex],
                    headerValues = emptyList(),
                    footer = null,
                )
            }
            return columns to laneResults
        }

        /**
         * The planner of D4.2 (proposed 20): conditions `"x" in it.tags()` of the chain's `where` must hold for every
         * row, so the source is narrowed to the pages the tag index lists before anything is evaluated. Null: no such
         * condition (every item is a candidate).
         */
        private fun taggedCandidates(): Set<PageId>? {
            var result: Set<PageId>? = null
            for (conjunct in shape.conjuncts) {
                val node = conjunct.node as? io.hiki.core.lang.BinaryNode ?: continue
                if (node.operator != io.hiki.core.lang.BinaryOperator.In) continue
                val tag = (node.left as? io.hiki.core.lang.TextLiteral)?.value ?: continue
                val call = node.right as? io.hiki.core.lang.MethodNode ?: continue
                if (call.target !is io.hiki.core.lang.ItNode || call.arguments.isNotEmpty()) continue
                if (program.syntax.methodsByName[call.name] != io.hiki.core.lang.BuiltinMethod.Tags) continue
                val pages = index.pagesTagged(tag)
                result = result?.intersect(pages) ?: pages
            }
            return result
        }

        private fun dependencies(): ViewDependencies {
            val types = LinkedHashSet<TypeId>()
            types += shape.readTypes
            types += sourceTypes
            for (column in columns) (column.field as? FieldRef.Property)?.let { types += it.typeId }
            for (key in view.footerCells.keys) (parseFieldKey(key) as? FieldRef.Property)?.let { types += it.typeId }
            for (cell in view.footerCells.values) ((cell as? FooterCell.Preset)?.splitBy as? FieldRef.Property)?.let { types += it.typeId }
            val footers = footerPrograms(index, request, program)
            for (footer in footers.values) types += footer.queryShape().readTypes
            val pages = LinkedHashSet<PageId>()
            pages += request.hostPageId
            pages += shape.pageIds
            pages += request.keepVisible
            pages += groupPages
            // Computed properties of the types read: what their formulas read changes their values (D5.3).
            val computed = index.computed.schema()
            types += computed.typesNeededBy(types)
            val computedToday = types.any { typeId ->
                registry.liveDefinitions(typeId).any { it.isComputed && computed.effective(it.id).readsToday }
            }
            // Computed formulas reading `children()` (G47): a subpage's change re-evaluates the view when its parent
            // holds such a type (its items are the formula's `this`); a nested read, when any subpage changes.
            val childrenTypes = LinkedHashSet<TypeId>()
            var anyChildren = false
            var allPages = shape.readsAllPages || footers.values.any { it.queryShape().readsAllPages }
            for (typeId in types.toList()) {
                for (property in registry.liveDefinitions(typeId)) {
                    if (!property.isComputed) continue
                    val effective = computed.effective(property.id)
                    pages += effective.pages
                    allPages = allPages || effective.readsAllPages
                    if (effective.readsChildren) childrenTypes += typeId
                    if (effective.nestedChildren) anyChildren = true
                }
            }
            val childrenOfPages = if (childrenTypes.isEmpty()) emptySet() else index.allItems(childrenTypes).mapTo(HashSet()) { it.pageId }
            val readsToday = shape.readsToday || footers.values.any { it.readsToday } || computedToday
            return ViewDependencies.of(
                types, pages, request.hostPageId.takeIf { shape.readsChildren }, readsToday, registry, childrenOfPages, anyChildren, allPages,
            )
        }

        // ---- Groups ----

        private fun buildGroups(evaluated: List<QueryGroup>, kept: Set<ItemRef>, keptVisible: List<PageId>): List<GroupResult> {
            val byKey = LinkedHashMap<String, Pair<LangValue, MutableList<ItemRef>>>()
            for (group in evaluated) {
                val members = group.items.filter { it in kept }
                if (members.isEmpty()) continue
                val key = groupKeyOf(group.key)
                val entry = byKey.getOrPut(key) { group.key to ArrayList() }
                entry.second += members
            }
            // Kept-visible pages go into the groups their items fall into now (or a group of their own key).
            val keptRows = HashMap<String, MutableList<RowResult>>()
            for (pageId in keptVisible) {
                val items = candidateItems(pageId)
                val keys = if (items.isEmpty()) emptyList() else evaluator.groupsOf(program, items, scope, queryData)?.map { it.key }.orEmpty()
                val row = mismatchRow(pageId) ?: continue
                val targetKeys = keys.map(::groupKeyOf).ifEmpty { listOf(byKey.keys.firstOrNull() ?: groupKeyOf(LangValue.Empty)) }
                for ((position, key) in targetKeys.withIndex()) {
                    if (key !in byKey) byKey[key] = keys.getOrElse(position) { LangValue.Empty } to ArrayList()
                    keptRows.getOrPut(key) { ArrayList() } += row
                }
            }
            val shown = groupFiltered(byKey.entries.toList(), { it.value.first }, { it.value.second }, { it.key in keptRows })
            val ordered = groupSorted(
                shown.sortedWith { first, second -> compareGroups(first.value.first, second.value.first) },
                { it.value.first }, { it.value.second },
            )
            return ordered.mapIndexed { groupIndex, (key, entry) ->
                val (value, items) = entry
                val groupRows = buildRows(items, groupIndex) + keptRows[key].orEmpty().map { it.copy(groupIndex = groupIndex) }
                val page = (value as? LangValue.Item)?.ref?.pageId
                page?.let { groupPages += it }
                GroupResult(
                    key = key,
                    label = groupLabel(value),
                    value = value,
                    page = page,
                    icon = page?.let { index.typesOf(it).firstOrNull() }?.let { registry.type(it)?.icon },
                    isNoValue = value.isEmpty || (value is LangValue.Text && pageGroups),
                    count = groupRows.size,
                    rows = groupRows,
                    headerValues = page?.let(::headerValues).orEmpty(),
                    footer = if (view.footer && view.groupFooter) footerOf(groupRows, items) else null,
                )
            }
        }

        /** Groups of pages (`pages(S).filter(…) ?: "No subject"`): a text key is then the fallback label. */
        private val pageGroups: Boolean = shape.groupKeyType.let { it is LangType.Items || it is LangType.Item }

        private fun compareGroups(first: LangValue, second: LangValue): Int {
            val rank = groupRank(first).compareTo(groupRank(second))
            if (rank != 0) return rank
            return when {
                first is LangValue.Item && second is LangValue.Item ->
                    compareTitles(index.title(first.ref), index.title(second.ref)).takeIf { it != 0 } ?: first.ref.pageId.value.compareTo(second.ref.pageId.value)
                first is LangValue.Choice && second is LangValue.Choice -> choiceIndex(first.choiceId).compareTo(choiceIndex(second.choiceId))
                first.isEmpty || second.isEmpty -> 0
                else -> compareValues(first, second)
            }
        }

        /**
         * [ordered] (groups or swimlanes in the default order) in the order of the query's group sort
         * (`.group(k).sort(…)`, decided 2026-11-25), over each group's shown rows; "No value" and fallback groups stay
         * last whatever the sort. Unchanged without a group sort, or when it fails.
         */
        private fun <T> groupSorted(ordered: List<T>, valueOf: (T) -> LangValue, itemsOf: (T) -> List<ItemRef>): List<T> {
            if (!shape.groupSorted) return ordered
            val (sortable, last) = ordered.partition { groupRank(valueOf(it)) == 0 }
            val groups = sortable.map { QueryGroup(valueOf(it), itemsOf(it)) }
            val order = evaluator.orderGroups(program, groups, scope, queryData, Comparator(::compareGroups)) ?: return ordered
            return order.map { sortable[it] } + last
        }

        /**
         * [entries] (groups or swimlanes) without those the query's group filters hide (`.group(k).where(…)`, decided
         * 2026-11-25), judged on each group's shown rows; "No value" and fallback groups are filtered like any other.
         * Entries [holdsKeptVisible] (a page kept visible after an edit, D7.2) stay. Unchanged without a group filter.
         */
        private fun <T> groupFiltered(entries: List<T>, valueOf: (T) -> LangValue, itemsOf: (T) -> List<ItemRef>, holdsKeptVisible: (T) -> Boolean): List<T> {
            if (!shape.groupFiltered || entries.isEmpty()) return entries
            val keep = evaluator.keepGroups(program, entries.map { QueryGroup(valueOf(it), itemsOf(it)) }, scope, queryData) ?: return entries
            return entries.filterIndexed { position, entry -> keep[position] || holdsKeptVisible(entry) }
        }

        private fun groupRank(value: LangValue): Int = when {
            value.isEmpty -> 2
            value is LangValue.Text && pageGroups -> 1
            else -> 0
        }

        private fun choiceIndex(choiceId: ChoiceId): Int {
            val select = shape.groupKeyType as? LangType.Select ?: (shape.groupKeyType as? LangType.ListOf)?.element as? LangType.Select
            val choices = select?.let { (registry.property(it.propertyId)?.valueType as? ValueType.Select)?.choices ?: it.choices }.orEmpty()
            return choices.indexOfFirst { it.id == choiceId }.let { if (it < 0) Int.MAX_VALUE else it }
        }

        private fun groupLabel(value: LangValue): String = when (value) {
            LangValue.Empty -> if (shape.groupKeyType == LangType.ListOf(LangType.Text)) "No tags" else "No value"
            is LangValue.Item -> index.title(value.ref).ifEmpty { "Untitled" }
            is LangValue.Choice -> value.label
            is LangValue.Text -> value.value.ifEmpty { "No value" }
            is LangValue.Number -> formatNumber(value.value)
            is LangValue.Checkbox -> if (value.value) "Yes" else "No"
            is LangValue.Date -> value.value
            is LangValue.DateTime -> value.value
            else -> io.hiki.core.lang.formatValue(value) { index.title(it) }
        }

        private fun headerValues(pageId: PageId): List<HeaderValue> = when (val config = view.groupHeader) {
            GroupHeaderConfig.None -> emptyList()
            is GroupHeaderConfig.Fields -> config.fields.flatMap { field ->
                val items = index.itemsOnPage(pageId).filter { matchesField(it, field) }
                val label = columnLabel(field, sourceTypesFor(field), registry).name
                items.flatMap { item -> readField(item, field) }.map { HeaderValue(label, it) }
            }
            GroupHeaderConfig.Preview -> {
                val properties = resolvePageProperties(pageId, index.membershipsOf(pageId), index.rowsOf(pageId), registry)
                val preview = resolvePreview(properties, index.previewOverrides(pageId), registry)
                preview.typeLines.flatMap { line ->
                    line.items.mapNotNull { previewItem ->
                        val property = previewItem.property ?: return@mapNotNull null
                        if (property.isGroup) return@mapNotNull null
                        val state = when (val value = previewItem.value) {
                            PreviewValue.Missing -> CellState.Missing
                            PreviewValue.Empty -> if (property.allowsEmpty) CellState.Empty else CellState.Missing
                            is PreviewValue.Present -> stateOf(value.row, property)
                            PreviewValue.Computed -> computedState(pageId, previewItem.path, property)
                        }
                        val ref = if (property.isComputed) null else ValueRef(pageId, previewItem.path)
                        HeaderValue(previewItem.label, CellValue(ref, ItemRef(pageId, ValuePath.ROOT, line.typeId), null, state, property.id))
                    }
                }
            }
        }

        private fun sourceTypesFor(field: FieldRef): List<TypeId> = (field as? FieldRef.Property)?.let { listOf(it.typeId) } ?: sourceTypes

        // ---- Rows ----

        private fun buildRows(items: List<ItemRef>, groupIndex: Int?): List<RowResult> {
            val byPage = LinkedHashMap<PageId, MutableList<ItemRef>>()
            for (item in items) byPage.getOrPut(item.pageId) { ArrayList() } += item
            return byPage.map { (pageId, pageItems) -> pageRow(pageId, pageItems, groupIndex, matches = true, mismatch = null) }
        }

        private fun pageRow(pageId: PageId, items: List<ItemRef>, groupIndex: Int?, matches: Boolean, mismatch: MatchExplanation?): RowResult {
            val title = index.pageOf(pageId)?.title.orEmpty()
            val types = index.typesOf(pageId)
            return if (rowMode == RowMode.PerPage) {
                RowResult(
                    pageId = pageId, item = items.firstOrNull { it.path.isRoot } ?: items.firstOrNull(), title = title, typeIds = types,
                    issues = items.flatMap { index.issues(it) }.distinct(), matches = matches, mismatch = mismatch,
                    cells = cellsOf(pageId, items), groupIndex = groupIndex,
                )
            } else {
                val pageItems = items.filter { it.path.isRoot }
                val instanceItems = items.filter { !it.path.isRoot }
                RowResult(
                    pageId = pageId, item = pageItems.firstOrNull(), title = title, typeIds = types,
                    issues = pageItems.flatMap { index.issues(it) }.distinct(), matches = matches, mismatch = mismatch,
                    cells = cellsOf(pageId, pageItems),
                    instanceRows = instanceItems.map { item ->
                        RowResult(
                            pageId = pageId, item = item, title = title, typeIds = listOfNotNull(item.typeId),
                            issues = index.issues(item), matches = matches, mismatch = null,
                            cells = cellsOf(pageId, listOf(item)), instanceLabel = holderName(item), groupIndex = groupIndex,
                        )
                    },
                    groupIndex = groupIndex,
                )
            }
        }

        private fun cellsOf(pageId: PageId, items: List<ItemRef>): Map<FieldKey, CellResult> {
            val cells = LinkedHashMap<FieldKey, CellResult>()
            for (column in columns) {
                val field = column.field ?: continue
                val values = if (field == FieldRef.Title) {
                    listOf(CellValue(null, items.firstOrNull(), null, CellState.Present(LangValue.Text(index.pageOf(pageId)?.title.orEmpty()))))
                } else if (field == FieldRef.Tags) {
                    val tags = index.tags(ItemRef(pageId))
                    listOf(CellValue(null, items.firstOrNull(), null, if (tags.isEmpty()) CellState.Empty else CellState.Present(LangValue.ListValue(tags.map { LangValue.Text(it) }))))
                } else {
                    items.flatMap { item -> readField(item, field) }
                }
                cells[column.key] = CellResult(
                    if (values.size > 1) values.map { it.copy(label = it.item?.let(::holderName) ?: "page") } else values,
                )
            }
            return cells
        }

        /** The name of the property holding an instance ("review"); "page" for a page item. */
        private fun holderName(item: ItemRef): String {
            if (item.path.isRoot) return "page"
            val propertyId = item.path.segments.lastOrNull { it is PathSegment.Property }?.let { (it as PathSegment.Property).propertyId }
            return propertyId?.let { registry.property(it)?.name } ?: item.path.segments.last().wire
        }

        private fun matchesField(item: ItemRef, field: FieldRef): Boolean = when (field) {
            FieldRef.Title, FieldRef.Tags -> true
            is FieldRef.Property -> item.typeId == field.typeId && (field.holder == null || holderChain(item) == field.holder)
            is FieldRef.Shared -> item.typeId?.let { typeId -> sharedProperty(typeId, field) != null } == true
        }

        private fun holderChain(item: ItemRef): List<PropertyId> = item.path.segments.mapNotNull { (it as? PathSegment.Property)?.propertyId }

        private fun sharedProperty(typeId: TypeId, field: FieldRef.Shared): PropertyDefinition? =
            registry.liveProperties(typeId).firstOrNull { it.shareable && it.name == field.name && sharedKeyOf(it) == field.shareKey }

        /** The values of [field] on [item] (D4.3 cells): through groups, instances and lists of them. */
        fun readField(item: ItemRef, field: FieldRef): List<CellValue> {
            if (!matchesField(item, field)) return emptyList()
            return when (field) {
                FieldRef.Title -> listOf(CellValue(null, item, null, CellState.Present(LangValue.Text(index.title(item)))))
                FieldRef.Tags -> {
                    val tags = index.tags(item)
                    listOf(CellValue(null, item, null, if (tags.isEmpty()) CellState.Empty else CellState.Present(LangValue.ListValue(tags.map { LangValue.Text(it) }))))
                }
                is FieldRef.Shared -> {
                    val property = sharedProperty(item.typeId!!, field) ?: return emptyList()
                    listOf(cellAt(item, item.path.child(property.slotSegment), property))
                }
                is FieldRef.Property -> {
                    var containers = listOf(item.path)
                    val result = ArrayList<CellValue>()
                    for ((position, propertyId) in field.path.withIndex()) {
                        val property = registry.property(propertyId) ?: return emptyList()
                        if (property.deleted) return emptyList()
                        val last = position == field.path.lastIndex
                        val next = ArrayList<ValuePath>()
                        val pageId = item.pageId
                        for (container in containers) {
                            val slot = container.child(property.slotSegment)
                            if (last) {
                                result += cellAt(item, slot, property)
                                continue
                            }
                            when (val valueType = property.valueType) {
                                ValueType.Group -> next += slot
                                is ValueType.TypeRef -> {
                                    val row = index.valueAt(pageId, slot)
                                    if ((row?.value as? PropertyValue.Instance)?.typeId == valueType.typeId) next += slot
                                    else result += CellValue(null, item, null, CellState.Missing, propertyId)
                                }
                                is ValueType.ListOf -> if (index.valueAt(pageId, slot)?.value == PropertyValue.ListValue) {
                                    next += index.tree(pageId).children(slot).filter { it.path.last is PathSegment.Element }.map { it.path }
                                }
                                else -> Unit
                            }
                        }
                        containers = next
                    }
                    result
                }
            }
        }

        private fun cellAt(item: ItemRef, slot: ValuePath, property: PropertyDefinition): CellValue {
            // A computed value (D5.4): read-only, no stored row (a value stored at its slot isn't shown here).
            if (property.isComputed) return CellValue(null, item, null, computedState(item.pageId, slot, property), property.id)
            val row = index.valueAt(item.pageId, slot)
            val state = if (row == null) CellState.Missing else stateOf(row, property)
            return CellValue(ValueRef(item.pageId, slot), item, null, state, property.id)
        }

        /** A computed property's cell (D5.4): its value ("–" without a formula yet), or "Formula error" with the message. */
        private fun computedState(pageId: PageId, slot: ValuePath, property: PropertyDefinition): CellState =
            when (val result = index.computed.resultAt(pageId, slot.parent!!, property)) {
                is ComputedResult.Value -> CellState.Computed(result.value)
                ComputedResult.NoFormula -> CellState.Computed(LangValue.Empty)
                is ComputedResult.Error -> CellState.Error(result.message)
            }

        private fun stateOf(row: io.hiki.core.model.PropertyValueRow, property: PropertyDefinition): CellState = when {
            row.value == PropertyValue.Empty -> if (property.allowsEmpty) CellState.Empty else CellState.Missing
            !kindMatches(row.value, property.valueType) -> CellState.Invalid(row.value)
            else -> CellState.Present(index.langValueOf(row, property.valueType, property))
        }

        // ---- Doesn't match this view (D7.2) ----

        /** The items of [pageId] that a view of [sourceTypes] could show. */
        private fun candidateItems(pageId: PageId): List<ItemRef> =
            if (!index.isVisible(pageId)) emptyList() else index.itemsOnPage(pageId).filter { it.typeId in sourceTypes }
                .filter { !board || (it.path.isRoot && it.typeId == boardType) }

        private fun mismatchRow(pageId: PageId): RowResult? {
            if (index.pageOf(pageId) == null) return null
            val explanation = explanation(pageId)
            return pageRow(pageId, candidateItems(pageId), null, matches = false, mismatch = explanation)
        }

        fun explanation(pageId: PageId): MatchExplanation {
            if (!index.isVisible(pageId)) return MatchExplanation(listOf(MismatchReason.Trashed))
            val items = candidateItems(pageId)
            if (items.isEmpty()) return MatchExplanation(listOf(MismatchReason.NotInSource))
            val reasons = ArrayList<MismatchReason>()
            val complete = items.filter { index.isComplete(it) }
            if (!view.showIncomplete && complete.isEmpty()) {
                reasons += MismatchReason.Incomplete(items.flatMap { index.issues(it) }.distinct())
            }
            val candidates = if (view.showIncomplete || complete.isEmpty()) items else complete
            val conjuncts = shape.conjuncts
            val conditions = builder?.conditions?.takeIf { it.size == conjuncts.size }
            val failing = candidates.map { item ->
                conjuncts.withIndex().filter { (_, conjunct) -> !evaluator.evaluateConjunct(program, conjunct, item, scope, queryData) }
            }.minByOrNull { it.size }.orEmpty()
            for ((position, conjunct) in failing) reasons += conditionFails(conjunct, conditions?.getOrNull(position))
            if (reasons.isEmpty()) reasons += MismatchReason.LeftOut
            return MatchExplanation(reasons)
        }

        private fun conditionFails(conjunct: Conjunct, condition: Condition?) = MismatchReason.ConditionFails(conjunct.text, conjunct.range, condition)

        // ---- Footers (D6) ----

        private fun footerOf(rows: List<RowResult>, items: List<ItemRef>): FooterResult {
            val cells = LinkedHashMap<FieldKey, FooterValue>()
            val matchingRows = rows.filter { it.matches }
            for ((key, cell) in view.footerCells) {
                val column = columns.firstOrNull { it.key == key }
                val field = column?.field ?: parseFieldKey(key) ?: continue
                cells[key] = when (cell) {
                    is FooterCell.Preset -> preset(cell, field, key, matchingRows)
                    is FooterCell.Custom -> FooterValue.Custom(cell.label, custom(cell, items))
                }
            }
            return FooterResult(cells)
        }

        private fun valuesOf(rows: List<RowResult>, key: FieldKey, field: FieldRef): List<CellValue> {
            val result = ArrayList<CellValue>()
            for (row in rows) {
                row.cells[key]?.let { result += it.values } ?: result.addAll(row.item?.let { readField(it, field) }.orEmpty())
                for (instance in row.instanceRows) instance.cells[key]?.let { result += it.values }
            }
            return result
        }

        private fun preset(cell: FooterCell.Preset, field: FieldRef, key: FieldKey, rows: List<RowResult>): FooterValue {
            if (field == FieldRef.Title && cell.splitBy == null) {
                return FooterValue.Single(cell.kind, if (cell.kind == AggregateKind.Count) LangValue.Number(rows.size.toDouble()) else LangValue.Empty)
            }
            val values = if (field == FieldRef.Title) rows.map { CellValue(null, it.item, null, CellState.Present(LangValue.Text(it.title))) } else valuesOf(rows, key, field)
            val split = cell.splitBy ?: return presetError(cell.kind, values)
                ?.let { FooterValue.Single(cell.kind, LangValue.Empty, it) }
                ?: FooterValue.Single(cell.kind, aggregate(cell.kind, values))
            val select = (split as? FieldRef.Property)?.path?.lastOrNull()?.let { registry.property(it) }
            val choices = (select?.valueType as? ValueType.Select)?.choices.orEmpty()
            val parts = LinkedHashMap<ChoiceId?, MutableList<CellValue>>()
            for (choice in choices) parts[choice.id] = ArrayList()
            parts[null] = ArrayList()
            if (field == FieldRef.Title) {
                for (row in rows) {
                    val itemsOfRow = listOfNotNull(row.item) + row.instanceRows.mapNotNull { it.item }
                    val choiceIds = itemsOfRow.flatMap { item -> splitChoices(item, split) }.distinct().ifEmpty { listOf(null) }
                    for (choiceId in choiceIds) parts.getOrPut(choiceId) { ArrayList() } += CellValue(null, row.item, null, CellState.Present(LangValue.Text(row.title)))
                }
            } else {
                for (value in values) {
                    val choiceIds = value.item?.let { splitChoices(it, split) }.orEmpty().ifEmpty { listOf(null) }
                    for (choiceId in choiceIds) parts.getOrPut(choiceId) { ArrayList() } += value
                }
            }
            val name = select?.name ?: "value"
            val result = parts.filterValues { it.isNotEmpty() }.map { (choiceId, partValues) ->
                val label = choiceId?.let { id -> choices.firstOrNull { it.id == id }?.label } ?: "no $name"
                val error = presetError(cell.kind, partValues)
                val value = when {
                    error != null -> LangValue.Empty
                    field == FieldRef.Title && cell.kind == AggregateKind.Count -> LangValue.Number(partValues.size.toDouble())
                    else -> aggregate(cell.kind, partValues)
                }
                FooterPart(label, choiceId, value, error)
            }
            return FooterValue.Split(cell.kind, result)
        }

        private fun presetError(kind: AggregateKind, values: List<CellValue>): String? =
            aggregateError(kind, values) { registry.property(it)?.name }

        /** The choices of the split field on [item] (or on the page item holding it). */
        private fun splitChoices(item: ItemRef, split: FieldRef): List<ChoiceId?> {
            val source = if (matchesField(item, split)) item else index.itemsOnPage(item.pageId).firstOrNull { matchesField(it, split) } ?: return emptyList()
            return readField(source, split).mapNotNull { ((it.state as? CellState.Present)?.value as? LangValue.Choice)?.choiceId }
        }

        private fun custom(cell: FooterCell.Custom, items: List<ItemRef>): ComputedResult {
            val analysis = footerAnalysis(index, request, program, cell.formula.text)
            val formula = analysis.program
            if (formula == null || analysis.error != null) return ComputedResult.Error(analysis.error?.message ?: "Formula error")
            val formulaScope = scope.copy(predefined = mapOf(ROWS to LangValue.Items(items)))
            return when (val result = evaluator.evaluate(formula, formulaScope, index)) {
                is EvaluationResult.Value -> ComputedResult.Value(result.value)
                is EvaluationResult.Failure -> ComputedResult.Error(result.message)
            }
        }
    }
}

/** The view's columns in order, the title first (D8): labels, widths, kinds and the builder's sorts. */
fun columnsOf(view: ViewConfig, sources: List<TypeId>, registry: TypeRegistry, builder: BuilderQuery?, schema: LangSchema? = null): List<ColumnResult> {
    val sorts = builder?.sorts.orEmpty().associate { it.field.fieldKey to it.descending }
    val title = ColumnResult("title", FieldRef.Title, ColumnLabel("Title"), view.columns["title"]?.width ?: TITLE_COLUMN_WIDTH, FieldKind.Title, sorts["title"])
    val others = view.columns.entries
        .filter { it.key != "title" }
        .sortedWith(compareBy<Map.Entry<FieldKey, ColumnConfig>> { it.value.position }.thenBy { it.key })
        .map { (key, config) ->
            val field = parseFieldKey(key)
            ColumnResult(
                key = key,
                field = field,
                label = field?.let { columnLabel(it, sources, registry) } ?: ColumnLabel(key, removed = true),
                width = config.width,
                kind = field?.let { fieldKind(it, registry, schema) } ?: FieldKind.Other,
                descending = sorts[key],
            )
        }
    return listOf(title) + others
}

/** A stable key of a group value (D6.3 `GroupResult.key`). */
fun groupKeyOf(value: LangValue): String = when (value) {
    LangValue.Empty -> "empty"
    is LangValue.Choice -> "c:${value.choiceId.value}"
    is LangValue.Item -> "p:${value.ref.pageId.value}:${value.ref.path.storageKey}"
    is LangValue.Text -> if (value.value.isEmpty()) "empty" else "t:${value.value.lowercase()}"
    is LangValue.Number -> "n:${formatNumber(value.value, 6)}"
    is LangValue.Checkbox -> "b:${value.value}"
    is LangValue.Date -> "d:${value.value}"
    is LangValue.DateTime -> "dt:${value.value}"
    is LangValue.ListValue -> "l:" + value.values.joinToString(",") { groupKeyOf(it) }
    is LangValue.Items -> "i:" + value.items.joinToString(",") { it.pageId.value }
}

/**
 * [FormulaData] of a view's query (G48, **proposed** 99): a computed property that fails on one item (the step limit,
 * a failing read of another one) reads as empty in the query's conditions, sorts and group keys, so the other rows
 * still evaluate; the failing item's cell shows the error ([CellState.Error]). Custom footers and formulas read
 * through the index and fail as before (an aggregation over an error is an error, proposed 100).
 */
private class ErrorsAsEmpty(private val data: FormulaData) : FormulaData by data {
    override fun field(container: ItemRef, propertyId: PropertyId): LangValue = try {
        data.field(container, propertyId)
    } catch (failure: io.hiki.core.lang.FieldReadFailure) {
        LangValue.Empty
    }
}

/** [FormulaData] that lets incomplete items through everywhere ("Show incomplete" on a query without a plain source). */
private class AllItems(private val index: QueryIndex) : FormulaData by index {
    override fun items(types: Set<TypeId>): List<ItemRef> = index.allItems(types)
}
