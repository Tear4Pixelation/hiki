package io.hiki.core.query

import io.hiki.core.lang.FormulaData
import io.hiki.core.lang.ItemRef
import io.hiki.core.lang.LangValue
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.model.PagePreviewOverride
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.Row
import io.hiki.core.model.TypeDefinition
import io.hiki.core.model.TypeId
import io.hiki.core.model.TypeMembership
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.operations.RowKey
import io.hiki.core.properties.CompletenessIssue
import io.hiki.core.properties.PageValueTree
import io.hiki.core.properties.ReservedProperties
import io.hiki.core.properties.TypeRegistry
import io.hiki.core.properties.instanceIssues
import io.hiki.core.properties.kindMatches
import io.hiki.core.properties.tagsOfRows

/** A row's state after a write (docs/databases.md D4.3): [after] null means the row is gone (an unwound create). */
data class RowState(val key: RowKey, val after: Row?)

/** An item of a type (D2.4) and whether it is complete for that type (properties.md §1.5). */
data class IndexedItem(val ref: ItemRef, val complete: Boolean)

/**
 * What one page's change touched (D4.3), for matching against the dependency sets of live queries. [itemTypes]: the
 * types the page holds items of, before or after; [properties] / [sharedSlots]: the typed and shared slots written
 * (at any depth); [parents]: its parent before and after.
 */
class PageChange internal constructor(val pageId: PageId) {
    var title: Boolean = false
        internal set
    var placement: Boolean = false
        internal set
    var tags: Boolean = false
        internal set
    var previews: Boolean = false
        internal set
    val memberships: MutableSet<TypeId> = LinkedHashSet()
    val itemTypes: MutableSet<TypeId> = LinkedHashSet()
    val properties: MutableSet<PropertyId> = LinkedHashSet()
    val sharedSlots: MutableSet<String> = LinkedHashSet()
    val parents: MutableSet<PageId?> = LinkedHashSet()
}

/**
 * What [QueryIndex.apply] changed (D4.3). [schemaChanged]: a type or property row was written (the registry epoch
 * moved; every live query is re-checked). [pagesToLoad]: pages that became relevant to a loaded type (a membership or
 * an instance appeared on a page whose values the index doesn't hold); the engine reads them and calls
 * [QueryIndex.loadPageValues].
 */
class IndexDelta internal constructor(
    val pages: Map<PageId, PageChange>,
    val schemaChanged: Boolean,
    val blocks: Set<BlockId>,
    val pagesToLoad: Set<PageId>,
) {
    val isEmpty: Boolean get() = pages.isEmpty() && !schemaChanged && blocks.isEmpty()
}

/**
 * The in-memory, derived type-instance index of one device (docs/databases.md D4.2, proposed 18): never persisted,
 * rebuilt per session. It always holds every page (title, place, trash state), every membership and the type
 * registry; the values of a page only once a loaded type needs them. A type is loaded on first use and stays loaded
 * (proposed 19): every page that implements it or holds an instance of it then has its values here, and [apply] keeps
 * it that way (asking for [IndexDelta.pagesToLoad]).
 *
 * It is the [FormulaData] of the evaluator: pure and non-suspending. [items] returns complete items only (incomplete
 * pages are excluded from type-based views, VISION §3); [allItems] includes the incomplete ones.
 */
class QueryIndex(
    types: Collection<TypeDefinition>,
    properties: Collection<PropertyDefinition>,
    pages: Collection<Page>,
    memberships: Collection<TypeMembership>,
    today: String,
    previews: Collection<PagePreviewOverride> = emptyList(),
    /** The limits of computed properties' evaluations (D3.6); tests lower them. */
    private val computedLimits: io.hiki.core.lang.EvaluationLimits = io.hiki.core.lang.EvaluationLimits.DEFAULT,
) : FormulaData {
    /** The device's local date; setting another one drops computed values that read `today()` (D5.3). */
    override var today: String = today
        set(value) {
            if (field == value) return
            field = value
            computedMemo?.todayChanged()
        }

    private var computedMemo: ComputedProperties? = null

    /**
     * The computed properties' formulas and values over this index (docs/databases.md D5.3): [field] reads a computed
     * property through it, so `it.grade` is transparent to queries, sorts, groups and footers.
     */
    val computed: ComputedProperties
        get() = computedMemo ?: ComputedProperties(this, limits = computedLimits).also { computedMemo = it }

    private val previewsOf = HashMap<PageId, HashMap<String, PagePreviewOverride>>()
    private val typeRows = HashMap<TypeId, TypeDefinition>()
    private val propertyRows = HashMap<PropertyId, PropertyDefinition>()
    private val pageRows = HashMap<PageId, Page>()
    private val childrenOf = HashMap<PageId?, MutableSet<PageId>>()
    private val membershipsOf = HashMap<PageId, HashMap<TypeId, TypeMembership>>()
    private val membersOf = HashMap<TypeId, MutableSet<PageId>>()
    private val values = HashMap<PageId, PageValues>()
    private val pathIntern = HashMap<String, ValuePath>()
    private val valueIntern = HashMap<PropertyValue, PropertyValue>()
    private val jsonIntern = HashMap<String, PropertyValue>()
    private val instancesOf = HashMap<TypeId, HashMap<PageId, MutableSet<ValuePath>>>()
    private val loadedTypes = HashSet<TypeId>()

    private var registryMemo: TypeRegistry? = null
    private var trashMemo: Set<PageId>? = null
    private val treeMemo = HashMap<PageId, PageValueTree>()
    private val tagsMemo = HashMap<PageId, List<String>>()
    /** Every live item of a type, in [refOrder]; completeness is not computed here (G24: only for what is read). */
    private val itemsMemo = HashMap<TypeId, List<ItemRef>>()

    /** The complete items of a type, in [refOrder] ([items]); patched for a page whose values changed. */
    private val completeMemo = HashMap<TypeId, List<ItemRef>>()
    private val issuesMemo = HashMap<PageId, ArrayList<Pair<ItemRef, List<CompletenessIssue>>>>()
    private val langMemo = HashMap<PropertyValue, LangValue>()
    private val typesMemo = HashMap<PageId, List<TypeId>>()
    private var tagIndex: HashMap<String, MutableSet<PageId>>? = null

    /** Counts schema changes; a query checked against an older epoch must be checked again. */
    var schemaEpoch: Long = 0
        private set

    init {
        types.forEach { typeRows[it.id] = it }
        properties.forEach { propertyRows[it.id] = it }
        pages.forEach(::putPage)
        memberships.forEach(::putMembership)
        previews.forEach(::putPreview)
    }

    val registry: TypeRegistry
        get() = registryMemo ?: TypeRegistry(typeRows.values, propertyRows.values).also { registryMemo = it }

    /** Types whose pages' values are here (D4.2). */
    val loaded: Set<TypeId> get() = loadedTypes

    fun isLoaded(typeId: TypeId): Boolean = typeId in loadedTypes

    /** Whether the values of [pageId] are here. */
    fun hasValues(pageId: PageId): Boolean = pageId in values

    /** Whether the values of every page are here, pages created later included (`pages()` reads every page's tags). */
    var allValuesLoaded: Boolean = false
        private set

    // ---- Loading ----

    /**
     * Marks [typeId] loaded with the values of [pageIds] (the pages that implement it or hold an instance of it, one
     * SQL read, D4.2): [rows] are all their value rows. Pages already here are replaced (the read is newer).
     */
    fun loadType(typeId: TypeId, pageIds: Collection<PageId>, rows: Collection<PropertyValueRow>, compacted: Boolean = false) {
        val byPage = rows.groupBy { it.pageId }
        for (pageId in pageIds) loadPageValues(pageId, byPage[pageId].orEmpty(), compacted)
        loadedTypes += typeId
        forgetItems(typeId)
        // Values computed while the type wasn't here read too little.
        computedMemo?.clear()
    }

    /**
     * Puts the values of every page whose values aren't here yet ([rows]: every live value row, one SQL read) and keeps
     * the values of pages created from now on ([allValuesLoaded]).
     */
    fun loadAllValues(rows: Collection<PropertyValueRow>) {
        val byPage = rows.groupBy { it.pageId }
        for (pageId in pageRows.keys.toList()) if (pageId !in values) loadPageValues(pageId, byPage[pageId].orEmpty())
        allValuesLoaded = true
    }

    /** Puts every value row of [pageId] (replacing what the index had). */
    fun loadPageValues(pageId: PageId, rows: Collection<PropertyValueRow>, compacted: Boolean = false) {
        values[pageId]?.rows?.forEach { dropInstance(it) }
        val pageValues = PageValues()
        val seen = HashSet<String>()
        for (row in rows) {
            if (row.pageId != pageId || row.deleted) continue
            val compact = if (compacted) row else compact(row)
            // A page's rows from one read have distinct paths; a duplicate (never from the store) keeps the last.
            if (seen.add(compact.path.storageKey)) pageValues.add(compact) else pageValues.put(compact)
            addInstance(compact)
        }
        values[pageId] = pageValues
        tagIndex = null
        forgetPage(pageId)
        computedMemo?.clear()
    }

    /**
     * The row as the index keeps it (D4.4 memory): page, path, value and position only (versions, devices and bulk
     * marks are the planners', which read the store), with shared path and value objects.
     */
    fun compact(row: PropertyValueRow): PropertyValueRow = PropertyValueRow(
        pageId = pageRows[row.pageId]?.id ?: row.pageId,
        path = internPath(row.path),
        value = internValue(row.value),
        position = row.position,
    )

    /** One shared [ValuePath] per slot path (paths with list elements are unique and not shared). */
    fun internPath(path: ValuePath): ValuePath {
        if (path.segments.any { it is PathSegment.Element }) {
            // Unique per element; built on its shared parent so the list's path exists once.
            val parent = path.parent ?: return path
            return internPath(parent).child(path.last!!)
        }
        return pathIntern.getOrPut(path.storageKey) { path }
    }

    /** The path stored as [storageKey], shared like [internPath]. */
    fun internPath(storageKey: String): ValuePath = pathIntern[storageKey] ?: internPath(ValuePath.fromStorageKey(storageKey))

    /** The id of [pageId] as the index holds it (one string per page, D4.4 memory). */
    fun canonicalPageId(pageId: PageId): PageId = pageRows[pageId]?.id ?: pageId

    /** A stored value's JSON decoded, with repeated values decoded once (D4.4 load time). */
    fun decodeValue(json: String): PropertyValue = jsonIntern[json] ?: internValue(
        decodeStoredValue(json) ?: io.hiki.core.operations.HikiJson.client.decodeFromString(PropertyValue.serializer(), json),
    ).also { if (jsonIntern.size < INTERN_LIMIT) jsonIntern[json] = it }

    private fun internValue(value: PropertyValue): PropertyValue = valueIntern[value]
        ?: value.also { if (valueIntern.size < INTERN_LIMIT) valueIntern[it] = it }

    // ---- FormulaData ----

    override fun items(types: Set<TypeId>): List<ItemRef> =
        if (types.size == 1) completeOfType(types.single()) else types.flatMap(::completeOfType).sortedWith(refOrder)

    /**
     * The items of [types], incomplete ones included ("Show incomplete", the hidden count, a view's plain source).
     * Completeness isn't computed for them (G24): a view checks it only for the items its query matched.
     */
    fun allItems(types: Set<TypeId>): List<ItemRef> =
        if (types.size == 1) itemsOfType(types.single()) else types.flatMap(::itemsOfType).sortedWith(refOrder)

    /** Items of [types] with their completeness, ordered by page id, then path (D3.2). */
    fun itemsOf(types: Set<TypeId>): List<IndexedItem> = allItems(types).map { IndexedItem(it, isComplete(it)) }

    private fun itemsOfType(typeId: TypeId): List<ItemRef> = itemsMemo.getOrPut(typeId) {
        if (!registry.isActive(typeId)) return@getOrPut emptyList()
        val trash = trash()
        val result = ArrayList<ItemRef>()
        for (pageId in membersOf[typeId].orEmpty()) {
            if (visible(pageId, trash)) result += ItemRef(pageId, ValuePath.ROOT, typeId)
        }
        for ((pageId, paths) in instancesOf[typeId].orEmpty()) {
            if (!visible(pageId, trash)) continue
            for (path in paths) result += ItemRef(pageId, path, typeId)
        }
        result.sortWith(refOrder)
        result
    }

    private fun completeOfType(typeId: TypeId): List<ItemRef> =
        completeMemo.getOrPut(typeId) { itemsOfType(typeId).filter(::isComplete) }

    /** The items of [typeId] are stale (membership, instances, trash, load). */
    private fun forgetItems(typeId: TypeId) {
        itemsMemo.remove(typeId)
        completeMemo.remove(typeId)
    }

    private fun forgetAllItems() {
        itemsMemo.clear()
        completeMemo.clear()
    }

    /** Whether [item] is complete for its type (a container without a type always is). */
    fun isComplete(item: ItemRef): Boolean = issues(item).isEmpty()

    /** Why [item] is incomplete for its type (properties.md §1.5); empty if it is complete or has no type. */
    fun issues(item: ItemRef): List<CompletenessIssue> {
        val typeId = item.typeId ?: return emptyList()
        val known = issuesMemo.getOrPut(item.pageId) { ArrayList(2) }
        for ((ref, issues) in known) if (ref == item) return issues
        return instanceIssues(tree(item.pageId), item.path, typeId, registry).also { known += item to it }
    }

    override fun children(pageId: PageId, typeId: TypeId?): List<ItemRef> {
        val trash = trash()
        return childrenOf[pageId].orEmpty()
            .filter { visible(it, trash) }
            .filter { typeId == null || (registry.isActive(typeId) && membershipsOf[it]?.get(typeId)?.deleted == false) }
            .filter { typeId == null || isComplete(ItemRef(it, ValuePath.ROOT, typeId)) }
            .sortedBy { it.value }
            .map { ItemRef(it, ValuePath.ROOT, typeId) }
    }

    override fun allPages(): List<ItemRef> {
        val trash = trash()
        return pageRows.keys.filter { visible(it, trash) }.sortedBy { it.value }.map { ItemRef(it) }
    }

    override fun page(pageId: PageId): ItemRef? = if (visible(pageId, trash())) ItemRef(pageId) else null

    override fun field(container: ItemRef, propertyId: PropertyId): LangValue {
        val property = registry.property(propertyId) ?: return LangValue.Empty
        if (property.isComputed) return computed.read(container, property)
        if (property.isGroup) return LangValue.Item(ItemRef(container.pageId, container.path.child(property.slotSegment), null))
        val row = values[container.pageId]?.at(container.path, property.slotSegment) ?: return LangValue.Empty
        return langValueOf(row, property.valueType, property)
    }

    override fun title(item: ItemRef): String = pageRows[item.pageId]?.title.orEmpty()

    override fun tags(item: ItemRef): List<String> = tagsMemo.getOrPut(item.pageId) {
        values[item.pageId]?.let { tagsOfRows(it.rows) } ?: emptyList()
    }

    /** The value of [row] read as [valueType] in the language: a list reads its elements; a wrong kind is empty. */
    fun langValueOf(row: PropertyValueRow, valueType: ValueType, property: PropertyDefinition? = null): LangValue {
        val value = row.value
        return when (valueType) {
            is ValueType.ListOf -> if (value == PropertyValue.ListValue) {
                LangValue.ListValue(
                    tree(row.pageId).children(row.path)
                        .filter { it.path.last is PathSegment.Element }
                        .map { langValueOf(it, valueType.element, property) }
                        .filter { it != LangValue.Empty },
                )
            } else {
                LangValue.Empty
            }
            is ValueType.TypeRef ->
                if (value is PropertyValue.Instance && value.typeId == valueType.typeId) LangValue.Item(ItemRef(row.pageId, row.path, valueType.typeId)) else LangValue.Empty
            ValueType.Group -> if (value == PropertyValue.Group || value == PropertyValue.Empty) LangValue.Item(ItemRef(row.pageId, row.path, null)) else LangValue.Empty
            ValueType.Number, ValueType.Text, ValueType.Date, ValueType.DateTime, ValueType.Checkbox, ValueType.Tag ->
                if (!kindMatches(value, valueType)) {
                    LangValue.Empty
                } else {
                    langMemo[value] ?: primitiveLangValue(value, valueType).also { if (langMemo.size < INTERN_LIMIT) langMemo[value] = it }
                }
            else -> primitiveLangValue(value, valueType)
        }
    }

    /**
     * The pages (with values here) tagged [tag], ignoring case (D4.2's secondary index for `"x" in it.tags()`, proposed
     * 20). Built on first use; a change to any tags drops it.
     */
    override fun pagesTagged(tag: String): Set<PageId> {
        val index = tagIndex ?: HashMap<String, MutableSet<PageId>>().also { built ->
            for (pageId in values.keys) for (pageTag in tags(ItemRef(pageId))) built.getOrPut(pageTag.lowercase()) { HashSet() } += pageId
            tagIndex = built
        }
        return index[tag.lowercase()].orEmpty()
    }

    // ---- Pages ----

    fun pageOf(pageId: PageId): Page? = pageRows[pageId]

    val allPages: Collection<Page> get() = pageRows.values

    /** The live value rows of [pageId] (empty if its values aren't here). */
    fun rowsOf(pageId: PageId): Collection<PropertyValueRow> = values[pageId]?.rows.orEmpty()

    /** The live row at [path] of [pageId] (null if missing or the page's values aren't here). */
    fun valueAt(pageId: PageId, path: ValuePath): PropertyValueRow? {
        val parent = path.parent ?: return null
        return values[pageId]?.at(parent, path.last!!)
    }

    fun tree(pageId: PageId): PageValueTree = treeMemo.getOrPut(pageId) {
        if (treeMemo.size >= TREE_MEMO_LIMIT) treeMemo.clear()
        PageValueTree(pageId, values[pageId]?.rows.orEmpty())
    }

    /** The active types [pageId] implements, by membership order (empty for an unknown page). */
    fun typesOf(pageId: PageId): List<TypeId> = typesMemo.getOrPut(pageId) {
        membershipsOf[pageId].orEmpty().values
            .filter { !it.deleted && registry.isActive(it.typeId) }
            .sortedWith(compareBy<TypeMembership, String?>(nullsLast()) { it.position?.key }.thenBy { it.typeId.value })
            .map { it.typeId }
    }

    /** [pageId]'s membership rows (deleted ones included). */
    fun membershipsOf(pageId: PageId): Collection<TypeMembership> = membershipsOf[pageId]?.values.orEmpty()

    /** Every item on [pageId], of any type: the page's own types and its embedded instances. */
    fun itemsOnPage(pageId: PageId): List<ItemRef> {
        val result = ArrayList<ItemRef>()
        for (typeId in typesOf(pageId)) result += ItemRef(pageId, ValuePath.ROOT, typeId)
        for ((typeId, byPage) in instancesOf) {
            if (!registry.isActive(typeId)) continue
            byPage[pageId]?.forEach { result += ItemRef(pageId, it, typeId) }
        }
        return result.sortedWith(compareBy { it.path.storageKey })
    }

    /** Pages that have an item of [typeId] (membership or instance), whether visible or not. */
    fun pagesHolding(typeId: TypeId): Set<PageId> = membersOf[typeId].orEmpty() + instancesOf[typeId]?.keys.orEmpty()

    /** Live, not in the trash, not a type's description page (D4.3 "Trash"). */
    fun isVisible(pageId: PageId): Boolean = visible(pageId, trash())

    /** In the trash: deleted, or under a deleted ancestor (operations.md §6.6). */
    fun isTrashed(pageId: PageId): Boolean = pageId in trash()

    /**
     * Which property chains (from a page root) hold instances of [typeId] (D8 holders: "due · only “review”"): the
     * property ids of each instance's path, list elements left out.
     */
    fun holdersOf(typeId: TypeId): Set<List<PropertyId>> = instancesOf[typeId].orEmpty().values.flatten()
        .map { path -> path.segments.mapNotNull { (it as? PathSegment.Property)?.propertyId } }
        .filter { it.isNotEmpty() }
        .toSet()

    // ---- Incremental updates ----

    /**
     * Applies row states after a commit or a rebase (D4.3) and reports what changed. Rows of pages whose values aren't
     * here are skipped (except where they make the page relevant to a loaded type: [IndexDelta.pagesToLoad]).
     */
    fun apply(states: Collection<RowState>): IndexDelta {
        val changes = LinkedHashMap<PageId, PageChange>()
        fun change(pageId: PageId) = changes.getOrPut(pageId) { PageChange(pageId) }
        var schemaChanged = false
        var placementChanged = false
        val blocks = LinkedHashSet<BlockId>()
        val toLoad = LinkedHashSet<PageId>()
        val trashBefore = if (states.any { it.key.entityKind == io.hiki.core.model.EntityKind.Page }) trash() else null
        for (state in states) {
            when (state.key.entityKind) {
                io.hiki.core.model.EntityKind.Page -> {
                    val pageId = PageId(state.key.entityId)
                    val before = pageRows[pageId]
                    val after = state.after as Page?
                    val pageChange = change(pageId)
                    pageChange.itemTypes += itemTypesOf(pageId)
                    pageChange.parents += before?.parentId
                    pageChange.parents += after?.parentId
                    if (before?.title != after?.title) pageChange.title = true
                    if (before == null || after == null || before.parentId != after.parentId || before.deleted != after.deleted ||
                        before.descriptionOf != after.descriptionOf
                    ) {
                        pageChange.placement = true
                        placementChanged = true
                    }
                    if (before != null) childrenOf[before.parentId]?.remove(pageId)
                    if (after == null) pageRows.remove(pageId) else putPage(after)
                    if (allValuesLoaded && after != null && pageId !in values) values[pageId] = PageValues()
                }
                io.hiki.core.model.EntityKind.Block -> {
                    // Block text never feeds a query; blocks are reported for observers of a database block's config.
                    blocks += BlockId(state.key.entityId)
                }
                io.hiki.core.model.EntityKind.Type -> {
                    val after = state.after as TypeDefinition?
                    if (after == null) typeRows.remove(io.hiki.core.model.TypeId(state.key.entityId)) else typeRows[after.id] = after
                    schemaChanged = true
                }
                io.hiki.core.model.EntityKind.Property -> {
                    val after = state.after as PropertyDefinition?
                    if (after == null) propertyRows.remove(PropertyId(state.key.entityId)) else propertyRows[after.id] = after
                    schemaChanged = true
                }
                io.hiki.core.model.EntityKind.Membership -> {
                    val after = state.after as TypeMembership?
                    val (pageId, typeId) = after?.let { it.pageId to it.typeId } ?: membershipKey(state.key.entityId) ?: continue
                    val pageChange = change(pageId)
                    pageChange.itemTypes += itemTypesOf(pageId)
                    pageChange.memberships += typeId
                    membershipsOf[pageId]?.remove(typeId)
                    membersOf[typeId]?.remove(pageId)
                    typesMemo.remove(pageId)
                    if (after != null) putMembership(after)
                    if (typeId in loadedTypes && after?.deleted == false && pageId !in values) toLoad += pageId
                    forgetItems(typeId)
                    pageChange.itemTypes += itemTypesOf(pageId)
                }
                io.hiki.core.model.EntityKind.Value -> {
                    val after = state.after as PropertyValueRow?
                    val pageId = after?.pageId ?: PageId(state.key.entityId.substringBefore(':'))
                    val storageKey = after?.path?.storageKey ?: state.key.entityId.substringAfter(':')
                    val path = after?.path ?: ValuePath.fromStorageKey(storageKey)
                    val pageChange = change(pageId)
                    noteSlots(path, pageChange)
                    if (path == ReservedProperties.TAGS_PATH || ReservedProperties.TAGS_PATH.isPrefixOf(path)) {
                        pageChange.tags = true
                        tagIndex = null
                    }
                    val pageValues = values[pageId] ?: if (allValuesLoaded) PageValues().also { values[pageId] = it } else null
                    if (pageValues == null) {
                        val instanceType = (after?.value as? PropertyValue.Instance)?.typeId
                        if (instanceType != null && instanceType in loadedTypes && !after.deleted) toLoad += pageId
                        continue
                    }
                    pageChange.itemTypes += itemTypesOf(pageId)
                    val removed = pageValues.remove(path)?.also { dropInstance(it) }
                    val live = after?.takeIf { !it.deleted }
                    if (live != null) {
                        val compact = compact(live)
                        pageValues.put(compact)
                        addInstance(compact)
                    }
                    // Only an instance row added or removed changes which items there are; any other value changes
                    // at most the completeness of the page's items, patched in place (D4.4 edit latency).
                    val structural = removed?.value is PropertyValue.Instance || live?.value is PropertyValue.Instance
                    forgetPage(pageId, structural)
                    pageChange.itemTypes += itemTypesOf(pageId)
                }
                io.hiki.core.model.EntityKind.Preview -> {
                    val after = state.after as PagePreviewOverride?
                    val pageId = after?.pageId ?: PageId(state.key.entityId.substringBefore(':'))
                    previewsOf[pageId]?.remove(state.key.entityId.substringAfter(':'))
                    if (after != null) putPreview(after)
                    change(pageId).previews = true
                }
                io.hiki.core.model.EntityKind.SavedView -> {
                    // A saved view's config is not data a query reads; blocks showing it follow it through
                    // `DatabaseEngine.observeBlock` (D11), and its views re-evaluate when their config changes.
                }
                io.hiki.core.model.EntityKind.CommentThread, io.hiki.core.model.EntityKind.Comment -> {
                    // Comments are side data, never in queries, search or exports (docs/comments.md §8).
                }
                io.hiki.core.model.EntityKind.PageIteration -> {
                    // Iterations are side data too (docs/iterations.md §7.4).
                }
            }
        }
        if (placementChanged) {
            val before = trashBefore ?: emptySet()
            trashMemo = null
            val after = trash()
            for (pageId in (before - after) + (after - before)) {
                val pageChange = change(pageId)
                pageChange.placement = true
                pageChange.itemTypes += itemTypesOf(pageId)
            }
            forgetAllItems()
        }
        if (schemaChanged) {
            schemaEpoch++
            registryMemo = null
            typesMemo.clear()
            forgetAllItems()
            issuesMemo.clear()
        }
        return IndexDelta(changes, schemaChanged, blocks, toLoad).also { computedMemo?.invalidate(it) }
    }

    // ---- Internals ----

    private fun putPage(page: Page) {
        pageRows[page.id] = page
        childrenOf.getOrPut(page.parentId) { LinkedHashSet() } += page.id
        trashMemo = null
    }

    private fun putPreview(preview: PagePreviewOverride) {
        if (preview.deleted) return
        previewsOf.getOrPut(preview.pageId) { HashMap() }[preview.path.storageKey] = preview
    }

    /** [pageId]'s own preview choices (ui-properties.md B2), for group headers (D6). */
    fun previewOverrides(pageId: PageId): Collection<PagePreviewOverride> = previewsOf[pageId]?.values.orEmpty()

    private fun putMembership(membership: TypeMembership) {
        membershipsOf.getOrPut(membership.pageId) { HashMap() }[membership.typeId] = membership
        if (!membership.deleted) membersOf.getOrPut(membership.typeId) { LinkedHashSet() } += membership.pageId
    }

    private fun membershipKey(entityId: String): Pair<PageId, TypeId>? {
        val separator = entityId.indexOf(':')
        if (separator < 0) return null
        return PageId(entityId.substring(0, separator)) to TypeId(entityId.substring(separator + 1))
    }

    private fun addInstance(row: PropertyValueRow) {
        val typeId = (row.value as? PropertyValue.Instance)?.typeId ?: return
        instancesOf.getOrPut(typeId) { HashMap() }.getOrPut(row.pageId) { LinkedHashSet() } += row.path
        forgetItems(typeId)
    }

    private fun dropInstance(row: PropertyValueRow) {
        val typeId = (row.value as? PropertyValue.Instance)?.typeId ?: return
        val byPage = instancesOf[typeId] ?: return
        byPage[row.pageId]?.let { paths ->
            paths.remove(row.path)
            if (paths.isEmpty()) byPage.remove(row.pageId)
        }
        forgetItems(typeId)
    }

    /** The page's values changed: its derived data is stale, and so are the items of every type it holds. */
    private fun forgetPage(pageId: PageId, structural: Boolean = true) {
        treeMemo.remove(pageId)
        tagsMemo.remove(pageId)
        issuesMemo.remove(pageId)
        for (typeId in itemTypesOf(pageId)) {
            if (structural) forgetItems(typeId) else patchItems(typeId, pageId)
        }
    }

    /**
     * Recomputes which of [pageId]'s items of [typeId] are complete in the memoized complete items (sorted by page id;
     * D4.4 edit latency). A new list: one handed out before stays as it was.
     */
    private fun patchItems(typeId: TypeId, pageId: PageId) {
        val complete = completeMemo[typeId] ?: return
        val items = itemsMemo[typeId] ?: run {
            completeMemo.remove(typeId)
            return
        }
        val start = firstOfPage(complete, pageId)
        var end = start
        while (end < complete.size && complete[end].pageId == pageId) end++
        var position = firstOfPage(items, pageId)
        val patched = ArrayList<ItemRef>(complete.size + 1)
        patched.addAll(complete.subList(0, start))
        while (position < items.size && items[position].pageId == pageId) {
            val ref = items[position]
            if (isComplete(ref)) patched += ref
            position++
        }
        patched.addAll(complete.subList(end, complete.size))
        completeMemo[typeId] = patched
    }

    /** The position of [pageId]'s first item in [items] (sorted by page id), or where it would go. */
    private fun firstOfPage(items: List<ItemRef>, pageId: PageId): Int {
        var low = 0
        var high = items.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (items[middle].pageId.value < pageId.value) low = middle + 1 else high = middle
        }
        return low
    }

    private fun itemTypesOf(pageId: PageId): Set<TypeId> {
        val result = LinkedHashSet<TypeId>()
        membershipsOf[pageId]?.values?.forEach { if (!it.deleted) result += it.typeId }
        for ((typeId, byPage) in instancesOf) if (byPage[pageId]?.isNotEmpty() == true) result += typeId
        return result
    }

    private fun noteSlots(path: ValuePath, change: PageChange) {
        for (segment in path.segments) {
            when (segment) {
                is PathSegment.Property -> change.properties += segment.propertyId
                is PathSegment.Shared -> change.sharedSlots += segment.wire
                else -> Unit
            }
        }
    }

    private fun visible(pageId: PageId, trash: Set<PageId>): Boolean {
        val page = pageRows[pageId] ?: return false
        return !page.isTypeDescription && pageId !in trash
    }

    private fun trash(): Set<PageId> = trashMemo ?: computeTrash().also { trashMemo = it }

    private fun computeTrash(): Set<PageId> {
        val result = HashSet<PageId>()
        val pending = ArrayDeque<PageId>()
        for (page in pageRows.values) if (page.deleted) pending += page.id
        while (pending.isNotEmpty()) {
            val next = pending.removeFirst()
            if (!result.add(next)) continue
            childrenOf[next]?.let { pending.addAll(it) }
        }
        return result
    }

    /**
     * The values of one page: a flat list (a page has a dozen rows, D4.4 memory), with a map by container and slot
     * once it holds more than [MAP_THRESHOLD] rows (long lists).
     */
    private class PageValues {
        private val list = ArrayList<PropertyValueRow>(8)
        private var byContainer: HashMap<String, HashMap<PathSegment, PropertyValueRow>>? = null

        val rows: List<PropertyValueRow> get() = list

        fun at(container: ValuePath, segment: PathSegment): PropertyValueRow? {
            byContainer?.let { return it[container.storageKey]?.get(segment) }
            val key = container.storageKey
            val hash = segment.hashCode()
            for (row in list) {
                val last = row.path.last!!
                if (last.hashCode() != hash || last != segment) continue
                val parent = row.path.parent!!
                if (parent === container || parent.storageKey == key) return row
            }
            return null
        }

        /** Adds a row whose path isn't here yet. */
        fun add(row: PropertyValueRow) {
            list += row
            index(row)
        }

        fun put(row: PropertyValueRow) {
            remove(row.path)
            list += row
            index(row)
        }

        private fun index(row: PropertyValueRow) {
            val map = byContainer
            if (map != null) {
                map.getOrPut(row.path.parent!!.storageKey) { HashMap(4) }[row.path.last!!] = row
            } else if (list.size > MAP_THRESHOLD) {
                byContainer = HashMap<String, HashMap<PathSegment, PropertyValueRow>>().also { built ->
                    for (each in list) built.getOrPut(each.path.parent!!.storageKey) { HashMap(4) }[each.path.last!!] = each
                }
            }
        }

        fun remove(path: ValuePath): PropertyValueRow? {
            val parent = path.parent ?: return null
            val existing = at(parent, path.last!!) ?: return null
            list.remove(existing)
            byContainer?.get(parent.storageKey)?.remove(path.last!!)
            return existing
        }

        private companion object {
            const val MAP_THRESHOLD = 32
        }
    }

    companion object {
        /** Entries of the shared-value tables; values beyond it (unique texts, mostly) are kept unshared. */
        private const val INTERN_LIMIT = 5_000

        /** Page trees kept for reuse; completeness is memoized separately, so this only bounds memory (D4.4). */
        private const val TREE_MEMO_LIMIT = 1_000


        val itemOrder: Comparator<IndexedItem> =
            compareBy<IndexedItem> { it.ref.pageId.value }.thenBy { it.ref.path.storageKey }.thenBy { it.ref.typeId?.value }

        /** [itemOrder] of the refs themselves. */
        val refOrder: Comparator<ItemRef> =
            compareBy<ItemRef> { it.pageId.value }.thenBy { it.path.storageKey }.thenBy { it.typeId?.value }
    }
}

/** A stored primitive as a language value; a value of another kind (kept aside after a retype) is empty. */
fun primitiveLangValue(value: PropertyValue, valueType: ValueType): LangValue = when (valueType) {
    ValueType.Text -> (value as? PropertyValue.Text)?.let { LangValue.Text(it.text) } ?: LangValue.Empty
    ValueType.Number -> (value as? PropertyValue.Number)?.number?.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { LangValue.Number(it) } ?: LangValue.Empty
    ValueType.Checkbox -> (value as? PropertyValue.Checkbox)?.let { LangValue.Checkbox(it.checked) } ?: LangValue.Empty
    ValueType.Date -> (value as? PropertyValue.Date)?.let { LangValue.Date(it.date) } ?: LangValue.Empty
    ValueType.DateTime -> (value as? PropertyValue.DateTime)?.let { LangValue.DateTime(it.dateTime) } ?: LangValue.Empty
    is ValueType.Select -> (value as? PropertyValue.Select)?.let { selected ->
        valueType.choices.firstOrNull { it.id == selected.choiceId }?.let { LangValue.Choice(it.id, it.label) }
    } ?: LangValue.Empty
    // A tag reads as its text (G21, properties.md §1.10: no `LangType.Tag`).
    ValueType.Tag -> (value as? PropertyValue.Tag)?.let { LangValue.Text(it.tag) } ?: LangValue.Empty
    else -> LangValue.Empty
}

/**
 * A stored value's JSON as `PropertyValue`'s serializer writes it (`{"kind":"number","number":"7"}`), read without the
 * general decoder (D4.4: loading a type decodes ~100k of them). Null when the text isn't in exactly that shape (an
 * escape in a string, another field order, an unknown kind): the caller then uses the serializer, so this is only
 * ever a faster path to the same result.
 */
internal fun decodeStoredValue(json: String): PropertyValue? {
    val kindPrefix = "{\"kind\":\""
    if (!json.startsWith(kindPrefix)) return null
    val kindEnd = json.indexOf('"', kindPrefix.length)
    if (kindEnd < 0) return null
    val kind = json.substring(kindPrefix.length, kindEnd)
    val rest = json.substring(kindEnd + 1)
    fun text(field: String): String? {
        val prefix = ",\"$field\":\""
        if (!rest.startsWith(prefix) || !rest.endsWith("\"}") || rest.length < prefix.length + 2) return null
        val value = rest.substring(prefix.length, rest.length - 2)
        return if ('"' in value || '\\' in value) null else value
    }
    return when (kind) {
        "empty" -> if (rest == "}") PropertyValue.Empty else null
        "group" -> if (rest == "}") PropertyValue.Group else null
        "list" -> if (rest == "}") PropertyValue.ListValue else null
        "text" -> text("text")?.let { PropertyValue.Text(it) }
        "number" -> text("number")?.let { PropertyValue.Number(it) }
        "date" -> text("date")?.let { PropertyValue.Date(it) }
        "dateTime" -> text("dateTime")?.let { PropertyValue.DateTime(it) }
        "select" -> text("choiceId")?.let { PropertyValue.Select(io.hiki.core.model.ChoiceId(it)) }
        "tag" -> text("tag")?.let { PropertyValue.Tag(it) }
        "instance" -> text("typeId")?.let { PropertyValue.Instance(TypeId(it)) }
        "checkbox" -> when (rest) {
            ",\"checked\":true}" -> PropertyValue.Checkbox(true)
            ",\"checked\":false}" -> PropertyValue.Checkbox(false)
            else -> null
        }
        else -> null
    }
}
