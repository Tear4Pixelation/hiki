package io.hiki.storage.databases

import io.hiki.core.databases.DatabaseConfig
import io.hiki.core.databases.FormulaReferenceIndex
import io.hiki.core.databases.oldNamesOf
import io.hiki.core.lang.SchemaRename
import io.hiki.core.model.Row
import io.hiki.core.databases.FieldRef
import io.hiki.core.databases.NewPagePlan
import io.hiki.core.databases.newPageParent
import io.hiki.core.databases.planNewInView
import io.hiki.core.databases.PropertyCatalogue
import io.hiki.core.databases.ResolvedSlot
import io.hiki.core.databases.resolveSlots
import io.hiki.core.databases.savedViewRefs
import io.hiki.core.databases.ViewSlot
import io.hiki.core.databases.ViewSlotId
import io.hiki.core.databases.isDatabaseBlockText
import io.hiki.core.databases.liveSlots
import io.hiki.core.databases.parseDatabaseBlock
import io.hiki.core.databases.planRenameFollowUps
import io.hiki.core.databases.propertyCatalogue
import io.hiki.core.databases.pulledRenames
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.EntityKind
import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.TypeId
import io.hiki.core.operations.RowKey
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.operations.rowKey
import io.hiki.core.properties.TypeRegistry
import io.hiki.core.query.ClosedWorldQueries
import io.hiki.core.query.IndexDelta
import io.hiki.core.query.InlineFormulaEvaluator
import io.hiki.core.query.InlineFormulaRequest
import io.hiki.core.query.InlineFormulaResult
import io.hiki.core.query.MatchExplanation
import io.hiki.core.query.QueryIndex
import io.hiki.core.query.RowState
import io.hiki.core.query.ViewEvaluator
import io.hiki.core.query.ViewRequest
import io.hiki.core.query.ViewResult
import io.hiki.core.query.ComputedSchema
import io.hiki.core.query.ComputedTrace
import io.hiki.core.query.ComputedValue
import io.hiki.core.query.FormulaPreview
import io.hiki.core.query.FormulaPreviewRequest
import io.hiki.core.query.pageComputedRequirements
import io.hiki.core.query.previewRequirements
import io.hiki.core.lang.ItemRef
import io.hiki.core.model.ValuePath
import io.hiki.core.sql.RowSql
import io.hiki.core.sql.SqlExecutor
import io.hiki.core.sql.SqlStateView
import io.hiki.core.sql.SqlValue
import io.hiki.storage.SqliteHikiStore
import io.hiki.storage.StoreEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * A database block as stored (D4.3 `observeBlock`): its text, the parsed config (null: unreadable), its live slots and
 * the same slots [resolved] (a saved slot with its saved view's current config or placeholder state, D11.4).
 */
data class DatabaseBlockState(
    val blockId: BlockId,
    val pageId: PageId,
    val text: String,
    val config: DatabaseConfig?,
    val slots: List<Pair<ViewSlotId, ViewSlot>>,
    val deleted: Boolean,
    val resolved: List<ResolvedSlot> = emptyList(),
)

/**
 * The query engine of one device (docs/databases.md D4.1–D4.3): an in-memory [QueryIndex] over the client store,
 * kept current from the writer's [StoreEvent]s, and live view results. Types load into the index when a view first
 * reads them (one SQL read each) and stay loaded. Each live view keeps the dependency set of its last evaluation; an
 * event whose [IndexDelta] doesn't intersect it re-evaluates nothing. Results are conflated: a burst of changes gives
 * one evaluation per idle moment.
 *
 * [today] is the device's local date (`YYYY-MM-DD`, proposed 14), read at start and checked every minute; views that
 * use `today()` re-evaluate when it changes. [followRenames]: after a rebase that pulled renames, rewrite this
 * device's formulas that still use the old names (D12 after a sync race; one operation, not undoable).
 */
class DatabaseEngine(
    private val store: SqliteHikiStore,
    private val scope: CoroutineScope,
    private val today: () -> String,
    private val followRenames: Boolean = true,
) {
    private val mutex = Mutex()
    private var index: QueryIndex? = null
    private val evaluator = ViewEvaluator()
    private val subscriptions = LinkedHashSet<Subscription>()
    private var lastEventNumber = 0L
    private val queue = Channel<StoreEvent>(Channel.UNLIMITED)

    private val inlineEvaluator = InlineFormulaEvaluator()

    /** A live view or inline formula: re-evaluated when an event touches its [dependencies] (null: not evaluated yet). */
    private class Subscription {
        val dirty = Channel<Unit>(Channel.CONFLATED)
        var dependencies: io.hiki.core.query.ViewDependencies? = null
    }

    /** First a result, then one per change of what it read; [evaluate] runs under the engine's lock. */
    private fun <Result> observe(evaluate: suspend () -> Pair<Result, io.hiki.core.query.ViewDependencies>): Flow<Result> = channelFlow {
        val subscription = Subscription()
        mutex.withLock { subscriptions += subscription }
        subscription.dirty.trySend(Unit)
        try {
            for (signal in subscription.dirty) {
                val result = mutex.withLock {
                    val (value, dependencies) = evaluate()
                    subscription.dependencies = dependencies
                    value
                }
                send(result)
            }
        } finally {
            withContext(NonCancellable) { mutex.withLock { subscriptions -= subscription } }
        }
    }.conflate()

    private val collector: Job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        store.writer.events.collect { queue.send(it) }
    }

    /**
     * The number of the last event processed. Read after the collector subscribed: events from before count as
     * processed (the index is read from the store later anyway), an event emitted in between is still collected.
     */
    private val processed = MutableStateFlow(store.writer.lastEventNumber.value)

    private val processor: Job = scope.launch {
        for (event in queue) process(event)
    }
    private val ticker: Job = scope.launch {
        while (isActive) {
            delay(TODAY_CHECK_MILLIS)
            refreshToday()
        }
    }

    /**
     * The live result of [request] (D4.3): a first result, then one whenever something it reads changes. Collecting
     * starts the subscription; cancelling ends it.
     */
    fun observeView(request: ViewRequest): Flow<ViewResult> = observe {
        evaluateLocked(request).let { it to it.dependencies }
    }

    // ---- Computed properties (D5) ----

    /**
     * The computed values of [pageId], live (D5.4): a first map, then one whenever something they read changes
     * (conflated). Keyed by the slot path each computed property has on the page (its own types' at the root, an
     * embedded instance's below the instance), so `PropertyEntry.path` / `PreviewItem.path` find theirs; each value
     * names its item. The page-properties UI merges them into its entries ([PropertyEntry.computed]).
     */
    fun observeComputed(pageId: PageId): Flow<Map<ValuePath, ComputedValue>> = observe {
        val current = ensureIndex()
        ensurePage(current, pageId)
        val (requirements, dependencies) = pageComputedRequirements(current, pageId)
        ensure(current, requirements)
        current.computed.valuesOfPage(pageId) to dependencies
    }.distinctUntilChanged()

    /** The computed values of [pageId] now (one-shot [observeComputed]). */
    suspend fun computedValues(pageId: PageId): Map<ValuePath, ComputedValue> = mutex.withLock {
        val current = ensureIndex()
        ensurePage(current, pageId)
        ensure(current, pageComputedRequirements(current, pageId).first)
        current.computed.valuesOfPage(pageId)
    }

    /**
     * Every computed formula of the current schema, inferred (D5.1): result types ("Computed · Number"), errors and
     * cycles for the type editor, the [ComputedSchema.contextFor] a formula field is checked in, and the schema with
     * computed result types (for `propertyCatalogue`, `presetsFor`, `fieldKind`).
     */
    suspend fun computedSchema(): ComputedSchema = mutex.withLock { ensureIndex().computed.schema() }

    /**
     * The formula popover of [propertyId] on [item] (ui-databases.md "Computed values and the formula popover", D5.4):
     * its value and the values of its top-level `val`s ("Inputs"). [item] is the page item (`ItemRef(page, ROOT,
     * type)`) or an embedded instance's ([ComputedValue.item]).
     */
    suspend fun traceComputed(item: ItemRef, propertyId: PropertyId): ComputedTrace = mutex.withLock {
        val current = ensureIndex()
        ensurePage(current, item.pageId)
        ensure(current, pageComputedRequirements(current, item.pageId).first)
        current.computed.trace(item, propertyId)
    }

    /**
     * Evaluates a draft formula without saving it (D5.4; the type editor's preview "On Physics ▾ → 2.3", with every
     * page's value for the picker when [FormulaPreviewRequest.all]).
     */
    suspend fun previewFormula(request: FormulaPreviewRequest): FormulaPreview = mutex.withLock {
        val current = ensureIndex()
        ensureType(current, request.typeId)
        ensure(current, previewRequirements(current, request))
        request.item?.let { ensurePage(current, it.pageId) }
        io.hiki.core.query.previewFormula(current, request)
    }

    private suspend fun ensure(current: QueryIndex, requirements: ViewEvaluator.Requirements) {
        if (requirements.allPages) ensureAllValues(current)
        for (typeId in requirements.types) ensureType(current, typeId)
        for (pageId in requirements.pages) ensurePage(current, pageId)
    }

    /** One evaluation of [request] now. */
    suspend fun evaluate(request: ViewRequest): ViewResult = mutex.withLock { evaluateLocked(request) }

    /**
     * The live value of an inline formula (D9.2 "Live values"): a first result, then one whenever something it reads
     * changes (the host page, pages it names by id, the types it reads, `today()`). One flow per chip.
     */
    fun observeInlineFormula(request: InlineFormulaRequest): Flow<InlineFormulaResult> = observe {
        evaluateInlineLocked(request).let { it to it.dependencies }
    }

    /** One evaluation of an inline formula now (export with values, tests). */
    suspend fun evaluateInlineFormula(request: InlineFormulaRequest): InlineFormulaResult = mutex.withLock { evaluateInlineLocked(request) }

    private suspend fun evaluateInlineLocked(request: InlineFormulaRequest): InlineFormulaResult {
        val current = ensureIndex()
        val requirements = inlineEvaluator.requirements(current, request)
        if (requirements.allPages) ensureAllValues(current)
        for (typeId in requirements.types) ensureType(current, typeId)
        for (pageId in requirements.pages) ensurePage(current, pageId)
        return inlineEvaluator.evaluate(current, request)
    }

    /**
     * Queries over [pageSet] only, read from the store now (publishing, docs/publish.md §2.1: computed values from the
     * published pages only): one read of the schema, pages, memberships, previews and live values, of which only
     * [pageSet]'s are kept ([ClosedWorldQueries.of]). A snapshot, apart from the live index.
     */
    suspend fun closedWorld(pageSet: Set<PageId>): ClosedWorldQueries = store.read { executor ->
        val view = SqlStateView(executor)
        val values = executor.query(SELECT_LIVE_VALUE_ROWS, emptyList(), RowSql::readValue).filter { it.pageId in pageSet }
        ClosedWorldQueries.of(view.allTypes(), view.allProperties(), view.allPages(), view.allMemberships(), view.allPreviews(), values, today(), pageSet)
    }

    /** Why [pageId] doesn't match [request]'s view (D7.2 tooltip); null if it matches. */
    suspend fun explain(request: ViewRequest, pageId: PageId): MatchExplanation? = mutex.withLock {
        val current = ensureIndex()
        ensureRequirements(current, request)
        ensurePage(current, pageId)
        evaluator.explain(current, request, pageId)
    }

    /**
     * "+ New" in [request]'s view (D7.1): a new page implementing [typeId] (one of `newPageTypes(result, registry)`),
     * after the last subpage of the host (top level for a type description page), with the values the query's
     * conditions ask for, "this page" values read from the host, and [presets] (a board column's value). Submit
     * [NewPagePlan.changes] as one operation in the host page's undo scope, then add the page to the view's
     * [ViewRequest.keepVisible] so it shows with "Doesn't match this view" if it doesn't match (D7.2). A query with an
     * error fills nothing (the page gets the type and its defaults).
     */
    suspend fun planNewInView(
        request: ViewRequest,
        typeId: TypeId,
        presets: Map<FieldRef, PropertyValue> = emptyMap(),
        title: String = "",
        newPageId: PageId = PageId.generate(),
    ): NewPagePlan {
        val (program, registry, date) = mutex.withLock {
            val current = ensureIndex()
            Triple(evaluator.check(current, request)?.takeIf { it.error == null }?.program, current.registry, current.today)
        }
        val host = requireNotNull(store.stateView.page(request.hostPageId)) { "unknown host page ${request.hostPageId}" }
        val hostRows = store.stateView.valuesOfPage(host.id)
        val parentId = newPageParent(host)
        val last = store.stateView.childPages(parentId).filter { !it.deleted && !it.isTypeDescription }.maxOfOrNull { it.position }
        return planNewInView(program, typeId, host, hostRows, registry, date, newPageId, FractionalIndex.between(last, null), presets, title)
    }

    /** The stored value rows of [pageId] (deleted ones included): the input of the D7 planners. */
    suspend fun pageRows(pageId: PageId): List<PropertyValueRow> = store.stateView.valuesOfPage(pageId)

    /** Which property chains hold instances of each of [types] (D8 holders), from the index. */
    suspend fun holders(types: Collection<TypeId>): Map<TypeId, Set<List<PropertyId>>> = mutex.withLock {
        val current = ensureIndex()
        for (typeId in types) ensureType(current, typeId)
        types.associateWith { current.holdersOf(it) }
    }

    /** The property catalogue of a view over [sources] (D8) with its per-holder entries. */
    suspend fun catalogue(sources: List<TypeId>): PropertyCatalogue {
        val holders = holders(sources)
        val (registry, schema) = mutex.withLock { ensureIndex().let { it.registry to it.computed.langSchema } }
        // Computed entries are marked and have their result type (D5).
        return propertyCatalogue(sources, registry, holders, schema)
    }

    /** The type registry as the index has it (the schema views are checked against). */
    suspend fun registry(): TypeRegistry = mutex.withLock { ensureIndex().registry }

    /**
     * The stored block [blockId] as a database block, live: again after each write to it or to a saved view (D4.3
     * `observeBlock`, D11: saved slots are resolved with [resolveSlots]; saved views are few and rarely written, so any
     * saved-view write re-reads the block and [distinctUntilChanged] drops what didn't change).
     */
    fun observeBlock(blockId: BlockId): Flow<DatabaseBlockState?> = channelFlow {
        val signals = Channel<Unit>(Channel.CONFLATED)
        val key = RowKey(EntityKind.Block, blockId.value)
        launch(start = CoroutineStart.UNDISPATCHED) {
            store.writer.events.collect { event ->
                val touches = when (event) {
                    is StoreEvent.OperationCommitted ->
                        event.rowWrites.any { it.rowKey == key || it.rowKey.entityKind == EntityKind.SavedView }
                    is StoreEvent.Rebased ->
                        event.touched?.let { touched -> key in touched || touched.keys.any { it.entityKind == EntityKind.SavedView } } ?: true
                }
                if (touches) signals.trySend(Unit)
            }
        }
        signals.trySend(Unit)
        for (signal in signals) send(readBlock(blockId))
    }.distinctUntilChanged()

    /** Checks the device's date now (also done every minute); views using `today()` re-evaluate when it changed. */
    suspend fun refreshToday() {
        mutex.withLock {
            val current = index ?: return
            val now = today()
            if (current.today == now) return
            current.today = now
            for (subscription in subscriptions) {
                if (subscription.dependencies?.readsToday != false) subscription.dirty.trySend(Unit)
            }
        }
    }

    /**
     * Waits until every write queued so far is committed and its event processed (index updated, views marked):
     * for tests, and before an evaluation that must see a write.
     */
    suspend fun awaitApplied() {
        store.awaitIdle()
        val target = store.writer.lastEventNumber.value
        processed.first { it >= target }
    }

    fun close() {
        collector.cancel()
        processor.cancel()
        ticker.cancel()
        queue.close()
    }

    // ---- Internals ----

    private suspend fun process(event: StoreEvent) {
        try {
            mutex.withLock {
                val gap = lastEventNumber != 0L && event.number != lastEventNumber + 1
                lastEventNumber = event.number
                updateReferences(event, gap)
                val current = index ?: return@withLock
                if (gap) return@withLock reset()
                val delta = when (event) {
                    is StoreEvent.OperationCommitted -> current.apply(event.rowWrites.map { RowState(it.rowKey, it.after) })
                    is StoreEvent.Rebased -> {
                        val touched = event.touched ?: return@withLock reset()
                        current.apply(touched.map { (key, row) -> RowState(key, row) })
                    }
                }
                for (pageId in delta.pagesToLoad) loadPage(current, pageId)
                notify(current, delta)
            }
            // A large (staged) feed touches "everything" but still carries its schema writes: renames are followed up
            // after it too (G5: the renames come from the row diff, never from another device's operations).
            if (followRenames && event is StoreEvent.Rebased && (event.touched != null || event.pulled.isNotEmpty())) followRenames(event)
        } finally {
            processed.value = event.number
        }
    }

    /** Drops the index (missed events, a snapshot): the next evaluation rebuilds it; every view re-evaluates. */
    private fun reset() {
        index = null
        for (subscription in subscriptions) subscription.dirty.trySend(Unit)
    }

    private fun notify(current: QueryIndex, delta: IndexDelta) {
        if (delta.isEmpty) return
        val registry = current.registry
        for (subscription in subscriptions) {
            val dependencies = subscription.dependencies
            if (dependencies == null || dependencies.affectedBy(delta, registry)) subscription.dirty.trySend(Unit)
        }
    }

    private suspend fun evaluateLocked(request: ViewRequest): ViewResult {
        val current = ensureIndex()
        ensureRequirements(current, request)
        return evaluator.evaluate(current, request)
    }

    private suspend fun ensureRequirements(current: QueryIndex, request: ViewRequest) {
        val requirements = evaluator.requirements(current, request)
        if (requirements.allPages) ensureAllValues(current)
        for (typeId in requirements.types) ensureType(current, typeId)
        for (pageId in requirements.pages + request.keepVisible) ensurePage(current, pageId)
    }

    private suspend fun ensureIndex(): QueryIndex = index ?: store.read { executor ->
        val view = SqlStateView(executor)
        QueryIndex(view.allTypes(), view.allProperties(), view.allPages(), view.allMemberships(), today(), view.allPreviews())
    }.also { index = it }

    private suspend fun ensureType(current: QueryIndex, typeId: TypeId) {
        if (current.isLoaded(typeId)) return
        val (pages, rows) = store.read { executor -> loadTypeRows(executor, typeId, current) }
        current.loadType(typeId, pages, rows, compacted = true)
    }

    /** `pages()` (D4.2): the values of every page, one SQL read; the index keeps them for pages created later. */
    private suspend fun ensureAllValues(current: QueryIndex) {
        if (current.allValuesLoaded) return
        val rows = store.read { executor ->
            val pageIds = HashMap<String, PageId>()
            executor.query(SELECT_ALL_VALUES, emptyList()) { row ->
                val pageText = row.text(0)
                PropertyValueRow(
                    pageId = pageIds.getOrPut(pageText) { current.canonicalPageId(PageId(pageText)) },
                    path = current.internPath(row.text(1)),
                    value = current.decodeValue(row.text(2)),
                    position = row.textOrNull(3)?.let(::FractionalIndex),
                )
            }
        }
        current.loadAllValues(rows)
    }

    private suspend fun ensurePage(current: QueryIndex, pageId: PageId) {
        if (current.hasValues(pageId) || current.pageOf(pageId) == null) return
        loadPage(current, pageId)
    }

    private suspend fun loadPage(current: QueryIndex, pageId: PageId) {
        val rows = store.read { executor -> executor.query(RowSql.SELECT_VALUES_OF_PAGE, listOf(SqlValue.Text(pageId.value)), RowSql::readValue) }
        current.loadPageValues(pageId, rows)
    }

    private suspend fun readBlock(blockId: BlockId): DatabaseBlockState? {
        val block: Block = store.stateView.block(blockId) ?: return null
        val config = parseDatabaseBlock(block.text)
        val resolved = config?.let { resolveSlots(it, store.loadSavedViews(savedViewRefs(it))) }.orEmpty()
        return DatabaseBlockState(block.id, block.pageId, block.text, config, config?.let(::liveSlots).orEmpty(), block.deleted, resolved)
    }

    /**
     * D12 after a sync race, G23: see [planRenameFollowUps]. The renames are those of the rebase's pulled writes (another
     * device renamed) and of its re-applied ones (this device's pending rename, whose compare-and-sets may have found
     * text another device edited first). The formulas looked at are those whose text mentions an old name, from the
     * reference index (G20): also blocks the rebase didn't write (the edit came first and the rewrite left it). Saved
     * views (D11) aren't in the index: they are few, so all of them are looked at.
     */
    private suspend fun followRenames(event: StoreEvent.Rebased) {
        val registry = store.loadTypeRegistry()
        val renames = pulledRenames(event.pulled + event.reapplied, registry) ?: return
        val candidates = formulaBlocksMentioning(renames.renames, renames.before)
        val savedViews = store.loadAllSavedViews()
        // Computed formulas (D5) are in the registry: all of them are sites; only those failing now are touched.
        val computedSites = io.hiki.core.databases.computedFormulaSites(registry)
        // G22: a shareable property's rename crossed with a view edit that re-created its old shared key. Shared keys
        // are config, not formula text, so the reference index doesn't list them: every database block is looked at.
        val sharedFollowUps = if (io.hiki.core.databases.sharedFieldRenamesPossible(renames)) {
            io.hiki.core.databases.planSharedFieldFollowUps(store.loadDatabaseBlocks(), savedViews, registry, renames)
        } else {
            emptyList()
        }
        if (candidates.isEmpty() && savedViews.isEmpty() && computedSites.isEmpty() && sharedFollowUps.isEmpty()) return
        val blocks = if (candidates.isEmpty()) emptyList() else store.loadDatabaseBlocks().filter { it.blockId in candidates }
        val inlineBlocks = if (candidates.isEmpty()) emptyList() else store.loadInlineFormulaBlocks(candidates)
        val changes = planRenameFollowUps(
            blocks, registry, renames, inlineBlocks = inlineBlocks, savedViews = savedViews, computedSites = computedSites,
        ) + sharedFollowUps
        if (changes.isNotEmpty()) store.writer.submit(changes)
    }

    // ---- The reference index (G20) ----

    private var references: FormulaReferenceIndex? = null

    /**
     * The blocks whose formulas (database queries and footers, inline formulas) mention a name that [renames] take away
     * from [before]: the candidates a rename rewrites (G20's reference index; built on first use from one scan, then
     * kept current from the store's events, never stored).
     */
    suspend fun formulaBlocksMentioning(renames: List<SchemaRename>, before: TypeRegistry): Set<BlockId> = mutex.withLock {
        val current = references ?: FormulaReferenceIndex().also { built ->
            for ((blockId, text) in store.loadFormulaBlockTexts()) built.update(blockId, text)
            references = built
        }
        current.blocksMentioning(oldNamesOf(renames, before))
    }

    private fun updateReferences(event: StoreEvent, gap: Boolean) {
        val current = references ?: return
        if (gap) {
            references = null
            return
        }
        fun update(key: RowKey, row: Row?) {
            if (key.entityKind != EntityKind.Block) return
            current.update(BlockId(key.entityId), (row as? Block)?.takeIf { !it.deleted }?.text)
        }
        when (event) {
            is StoreEvent.OperationCommitted -> for (write in event.rowWrites) update(write.rowKey, write.after)
            is StoreEvent.Rebased -> {
                val touched = event.touched
                if (touched == null) references = null else for ((key, row) in touched) update(key, row)
            }
        }
    }

    internal companion object {
        const val TODAY_CHECK_MILLIS = 60_000L

        /** The pages implementing [typeId] or holding an instance of it, and their value rows (D4.2: one read). */
        const val SELECT_TYPE_PAGES =
            "SELECT page_id FROM type_memberships WHERE type_id = ? AND deleted = 0 " +
                "UNION SELECT page_id FROM property_values WHERE instance_type_id = ? AND deleted = 0"

        /**
         * Only what the index keeps (page, path, value, position) of live rows. Own (`n:`) values stay: an own value
         * can hold an embedded instance, which is an item of its type (VISION §3, as `findInstances`).
         */
        /** Every live value row, as [SELECT_TYPE_VALUES] keeps them (`pages()`). */
        const val SELECT_ALL_VALUES = "SELECT page_id, path, value, position FROM property_values WHERE deleted = 0"

        /** Every live value row, whole ([closedWorld]). */
        const val SELECT_LIVE_VALUE_ROWS = "SELECT ${RowSql.VALUE_COLUMNS} FROM property_values WHERE deleted = 0"

        const val SELECT_TYPE_VALUES =
            "SELECT page_id, path, value, position FROM property_values WHERE deleted = 0 AND page_id IN ($SELECT_TYPE_PAGES)"

        suspend fun loadTypeRows(executor: SqlExecutor, typeId: TypeId, index: QueryIndex): Pair<List<PageId>, List<PropertyValueRow>> {
            val arguments = listOf(SqlValue.Text(typeId.value), SqlValue.Text(typeId.value))
            val pages = executor.query(SELECT_TYPE_PAGES, arguments) { PageId(it.text(0)) }
            val pageIds = HashMap<String, PageId>()
            val rows = executor.query(SELECT_TYPE_VALUES, arguments) { row ->
                val pageText = row.text(0)
                PropertyValueRow(
                    pageId = pageIds.getOrPut(pageText) { index.canonicalPageId(PageId(pageText)) },
                    path = index.internPath(row.text(1)),
                    value = index.decodeValue(row.text(2)),
                    position = row.textOrNull(3)?.let(::FractionalIndex),
                )
            }
            return pages to rows
        }
    }
}
