package io.hiki.core.query

import io.hiki.core.databases.ComputedResult
import io.hiki.core.lang.Analysis
import io.hiki.core.lang.EvaluationLimits
import io.hiki.core.lang.EvaluationResult
import io.hiki.core.lang.EvaluationScope
import io.hiki.core.lang.Evaluator
import io.hiki.core.lang.FieldReadFailure
import io.hiki.core.lang.FormulaInput
import io.hiki.core.lang.HikiLanguage
import io.hiki.core.lang.HoistCache
import io.hiki.core.lang.ItemRef
import io.hiki.core.lang.LangSchema
import io.hiki.core.lang.LangValue
import io.hiki.core.lang.hikiLanguage
import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath

/** A computed value with the values of its formula's top-level `val`s (the formula popover's "Inputs", D5.4). */
data class ComputedTrace(val result: ComputedResult, val inputs: List<FormulaInput>)

/**
 * The computed properties of one [QueryIndex] (docs/databases.md D5.3): their inferred formulas per schema epoch
 * ([schema]), and their values, computed lazily when read and memoized per property and item. An [IndexDelta] drops
 * exactly the values it can change ([invalidate]): a page's own changes drop that page's values; a change to what a
 * formula reads beyond its page (the types of its `pages(…)`, `page(id)`, `today()`, and those of the computed formulas
 * it reads) drops all of that formula's values and its hoisted parts. Nothing is persisted.
 *
 * Each value is one evaluation with its own step budget (D3.6), so a value never depends on what was cached before.
 * `this` is the item the property belongs to: a page, or an embedded instance (G10, proposed 24); a computed
 * subproperty's `this` is the item holding its group.
 */
class ComputedProperties internal constructor(
    private val index: QueryIndex,
    private val language: HikiLanguage = hikiLanguage(),
    private val limits: EvaluationLimits = EvaluationLimits.DEFAULT,
) {
    private val evaluator = Evaluator(limits)
    private var schemaMemo: ComputedSchema? = null
    private var schemaEpoch = -1L
    private val values = HashMap<PropertyId, HashMap<ItemRef, ComputedResult>>()
    private val hoists = HashMap<PropertyId, HoistCache>()
    private val stack = ArrayList<Pair<PropertyId, ItemRef>>()

    /** Evaluations run so far (tests: a cached value isn't evaluated again). */
    var evaluations: Long = 0
        private set

    /** Hoisting of `this`-independent parts (D5.3, proposed 26); off only to compare with the plain evaluation. */
    var hoisting: Boolean = true
        set(value) {
            field = value
            clear()
        }

    /** The inferred formulas of the index's current registry (rebuilt when the schema epoch moves). */
    fun schema(): ComputedSchema {
        val current = schemaMemo
        if (current != null && schemaEpoch == index.schemaEpoch) return current
        clear()
        return ComputedTypes.infer(index.registry, language = language, limits = limits).also {
            schemaMemo = it
            schemaEpoch = index.schemaEpoch
        }
    }

    /** The [LangSchema] every formula and query of the current epoch is checked against (computed result types included). */
    val langSchema: LangSchema get() = schema().schema

    /**
     * The value of [propertyId] on [item] (`this`: a page item `ItemRef(page, ROOT, type)` or an instance item).
     * [ComputedResult.NoFormula] without a working formula yet, [ComputedResult.Error] for a formula with an error (the
     * checker's message, a cycle's) or one that fails on this item (too long); an item that isn't of the property's
     * type reads as empty.
     */
    fun result(item: ItemRef, propertyId: PropertyId): ComputedResult {
        val property = index.registry.property(propertyId) ?: return ComputedResult.Value(LangValue.Empty)
        val formula = schema().formula(propertyId) ?: return ComputedResult.NoFormula
        if (!formula.hasFormula) return ComputedResult.NoFormula
        formula.diagnostic?.let { return ComputedResult.Error(it.message) }
        val program = formula.program ?: return ComputedResult.NoFormula
        val thisItem = normalized(item, property) ?: return ComputedResult.Value(LangValue.Empty)
        values[propertyId]?.get(thisItem)?.let { return it }
        val key = propertyId to thisItem
        if (key in stack) return ComputedResult.Error(cycleOnStack(propertyId))
        if (stack.size >= limits.maxComputedNesting) {
            return ComputedResult.Error("Formulas read each other too deeply (more than ${limits.maxComputedNesting} computed properties)")
        }
        stack += key
        val outcome = try {
            evaluations++
            val hoist = if (hoisting) hoists.getOrPut(propertyId) { HoistCache() } else null
            when (val evaluated = evaluator.evaluate(program, EvaluationScope(thisItem), index, hoist)) {
                is EvaluationResult.Value -> ComputedResult.Value(evaluated.value)
                is EvaluationResult.Failure -> ComputedResult.Error(evaluated.message)
            }
        } finally {
            stack.removeAt(stack.lastIndex)
        }
        values.getOrPut(propertyId) { HashMap() }[thisItem] = outcome
        return outcome
    }

    /** The value of [property] in the container at [containerPath] of [pageId] (a cell, a page entry at that path). */
    fun resultAt(pageId: PageId, containerPath: ValuePath, property: PropertyDefinition): ComputedResult =
        thisOf(ItemRef(pageId, containerPath, null), property)?.let { result(it, property.id) } ?: ComputedResult.Value(LangValue.Empty)

    /**
     * Every computed value on [pageId] (D5.4 `observeComputed`), by the slot path the property would have (the page's
     * own types at their slots, embedded instances' types below their instance paths), so the page's property entries
     * ([io.hiki.core.properties.PropertyEntry.path]) find theirs.
     */
    fun valuesOfPage(pageId: PageId): Map<ValuePath, ComputedValue> {
        val registry = index.registry
        val result = LinkedHashMap<ValuePath, ComputedValue>()
        for (item in index.itemsOnPage(pageId)) {
            val typeId = item.typeId ?: continue
            for (property in registry.liveDefinitions(typeId)) {
                if (!property.isComputed) continue
                val slot = registry.slotPathOf(property.id) ?: continue
                val path = ValuePath(item.path.segments + slot.segments)
                result[path] = ComputedValue(item, property.id, result(item, property.id))
            }
        }
        return result
    }

    /** [result] with the values of the formula's top-level `val`s (the formula popover's inputs, D5.4). */
    fun trace(item: ItemRef, propertyId: PropertyId): ComputedTrace {
        val result = result(item, propertyId)
        val program = schema().formula(propertyId)?.program ?: return ComputedTrace(result, emptyList())
        val property = index.registry.property(propertyId) ?: return ComputedTrace(result, emptyList())
        val thisItem = normalized(item, property) ?: return ComputedTrace(result, emptyList())
        val trace = evaluator.trace(program, EvaluationScope(thisItem), index, if (hoisting) hoists.getOrPut(propertyId) { HoistCache() } else null)
        return ComputedTrace(result, trace.inputs)
    }

    /**
     * A draft formula's value on [item] without saving it (the type editor's "On Physics ▾ → 2.3", D5.4): [analysis] is
     * the draft checked with [ComputedSchema.contextFor]. Null when it doesn't check. Not cached; the draft's own reads
     * of other computed properties use their cached values.
     */
    fun preview(analysis: Analysis, item: ItemRef, typeId: TypeId): ComputedResult? {
        val program = analysis.program?.takeIf { analysis.error == null } ?: return null
        val thisItem = if (item.typeId == typeId) item else item.copy(typeId = typeId)
        return when (val evaluated = evaluator.evaluate(program, EvaluationScope(thisItem), index)) {
            is EvaluationResult.Value -> ComputedResult.Value(evaluated.value)
            is EvaluationResult.Failure -> ComputedResult.Error(evaluated.message)
        }
    }

    /** [FormulaData.field] of a computed property: its value, or a [FieldReadFailure] the reading formula fails with. */
    internal fun read(container: ItemRef, property: PropertyDefinition): LangValue {
        if (!index.registry.isApplying(property.id)) return LangValue.Empty
        val thisItem = thisOf(container, property) ?: return LangValue.Empty
        return when (val result = result(thisItem, property.id)) {
            is ComputedResult.Value -> result.value
            ComputedResult.NoFormula -> LangValue.Empty
            is ComputedResult.Error -> throw FieldReadFailure("“${property.name}” has a formula error")
        }
    }

    /**
     * Drops what [delta] can change (D5.3): everything after a schema change; a formula's values and hoisted parts
     * when something it reads beyond its item changed; the values on each changed page; for formulas reading
     * `children()`, those of the changed pages' parents.
     */
    fun invalidate(delta: IndexDelta) {
        if (delta.isEmpty) return
        if (delta.schemaChanged) {
            clear()
            return
        }
        val current = schemaMemo ?: return
        val registry = index.registry
        val changedPages = delta.pages.keys
        val parents = delta.pages.values.flatMapTo(HashSet()) { change -> change.parents.filterNotNull() }
        for ((propertyId, formula) in current.formulas) {
            if (!formula.isWorking) continue
            val effective = current.effective(propertyId)
            val global = ViewDependencies(effective.types, effective.pages, null, effective.readsToday, allPages = effective.readsAllPages).affectedBy(delta, registry) ||
                (effective.nestedChildren && parents.isNotEmpty())
            if (global) {
                values.remove(propertyId)
                hoists[propertyId]?.clear()
                continue
            }
            val cached = values[propertyId] ?: continue
            val pages = if (effective.readsChildren) changedPages + parents else changedPages
            cached.keys.removeAll { it.pageId in pages }
        }
    }

    /** The local date changed: values of formulas that read `today()` are stale. */
    internal fun todayChanged() {
        val current = schemaMemo ?: return
        for ((propertyId, _) in current.formulas) {
            if (current.effective(propertyId).readsToday) {
                values.remove(propertyId)
                hoists[propertyId]?.clear()
            }
        }
    }

    /** Drops every value and hoisted part (a load of new values, a schema change). */
    fun clear() {
        values.clear()
        hoists.clear()
    }

    /** How many values are cached (tests, measurements). */
    val cachedValues: Int get() = values.values.sumOf { it.size }

    // ---- Internals ----

    /** [item] as the property's `this`: an item of its type as it is; anything else read as a container ([thisOf]). */
    private fun normalized(item: ItemRef, property: PropertyDefinition): ItemRef? =
        if (item.typeId == property.typeId) item else thisOf(item, property)

    /**
     * The item [property] belongs to, read from [container]: a page or instance of its type, or (for a subproperty) the
     * group inside one, whose group segments are stripped. Null if the container isn't one.
     */
    private fun thisOf(container: ItemRef, property: PropertyDefinition): ItemRef? {
        val registry = index.registry
        val groups = registry.propertyChain(property.id).dropLast(1)
        var path = container.path
        if (groups.isNotEmpty()) {
            if (path.depth < groups.size) return null
            if (path.segments.takeLast(groups.size) != groups.map { it.slotSegment }) return null
            path = ValuePath(path.segments.dropLast(groups.size))
        }
        val typeId = property.typeId
        val page = container.pageId
        return if (path.isRoot) {
            if (typeId in index.typesOf(page)) ItemRef(page, ValuePath.ROOT, typeId) else null
        } else {
            val header = index.valueAt(page, path)?.value as? PropertyValue.Instance
            if (header?.typeId == typeId) ItemRef(page, index.internPath(path), typeId) else null
        }
    }

    private fun cycleOnStack(propertyId: PropertyId): String {
        val start = stack.indexOfFirst { it.first == propertyId }
        val names = (stack.drop(start).map { it.first } + propertyId).map { index.registry.property(it)?.name ?: "?" }
        return "Formula cycle: " + names.joinToString(" → ")
    }
}

/** One computed value of a page (D5.4): the item it belongs to ([ItemRef.path] ROOT for the page's own types). */
data class ComputedValue(val item: ItemRef, val propertyId: PropertyId, val result: ComputedResult)
