package io.hiki.core.query

import io.hiki.core.embeds.InlineFormulas
import io.hiki.core.embeds.LinkedProperty
import io.hiki.core.lang.Diagnostic
import io.hiki.core.lang.EvaluationResult
import io.hiki.core.lang.EvaluationScope
import io.hiki.core.lang.Evaluator
import io.hiki.core.lang.FormulaPlace
import io.hiki.core.lang.HikiLanguage
import io.hiki.core.lang.ItemRef
import io.hiki.core.lang.LangContext
import io.hiki.core.lang.LangSchema
import io.hiki.core.lang.LangValue
import io.hiki.core.lang.SourceRange
import io.hiki.core.lang.formatValue
import io.hiki.core.lang.hikiLanguage
import io.hiki.core.lang.isEmpty
import io.hiki.core.lang.queryShape
import io.hiki.core.model.PageId
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType

/** One inline formula to show (D9): its code as written in a block of [hostPageId] (`this` = that page). */
data class InlineFormulaRequest(val hostPageId: PageId, val code: String)

/** An inline formula's value, or why it has none. */
sealed interface InlineFormulaState {
    /** [display]: the chip's text (numbers as shown, a page by its title, text without quotes, "–" for empty). */
    data class Value(val value: LangValue, val display: String) : InlineFormulaState

    /** The code has an error (an unknown name after a rename, a removed property): "Formula error" + the message. */
    data class Error(val diagnostic: Diagnostic) : InlineFormulaState

    /** Evaluation failed (the step limit, D3.6). */
    data class Failed(val message: String) : InlineFormulaState
}

/**
 * A `/link-property` chip's parts (ui-databases.md "Property chips"): the source page's current title, the property's
 * current name (subproperties as `group.name`), its value, and where to edit it in place ([ref]; null when it can't
 * be edited there: inside an instance or a list, or a page that doesn't implement the type). [broken]: the page is
 * gone or in the trash, or the property was removed: the chip shows the stored [label] as broken.
 */
data class LinkedValue(
    val label: String?,
    val pageId: PageId,
    val pageTitle: String?,
    val propertyName: String?,
    val state: CellState,
    val ref: ValueRef?,
    val broken: Boolean,
)

/** What a chip shows (D9.2 "Live values"): the formula's state, and for a `/link-property` embed its parts. */
data class InlineFormulaResult(
    val request: InlineFormulaRequest,
    val state: InlineFormulaState,
    val linked: LinkedValue?,
    val dependencies: ViewDependencies,
)

/**
 * Evaluates inline formulas over a [QueryIndex] (D9 through D4): pure, non-suspending, like [ViewEvaluator]. The
 * formula is checked with [FormulaPlace.InlineFormula] and `this` = the host page; the engine makes sure the index
 * holds its [requirements] first and re-evaluates it when its [InlineFormulaResult.dependencies] change.
 */
class InlineFormulaEvaluator(
    private val language: HikiLanguage = hikiLanguage(),
    private val evaluator: Evaluator = Evaluator(),
) {
    private var schema: LangSchema? = null
    private var schemaEpoch = -1L
    private var schemaIndex: QueryIndex? = null

    private fun schemaOf(index: QueryIndex): LangSchema {
        val current = schema
        if (current != null && schemaEpoch == index.schemaEpoch && schemaIndex === index) return current
        return index.computed.langSchema.also {
            schema = it
            schemaEpoch = index.schemaEpoch
            schemaIndex = index
        }
    }

    private fun context(index: QueryIndex, hostPageId: PageId): LangContext =
        LangContext(schemaOf(index), index.typesOf(hostPageId).toSet(), place = FormulaPlace.InlineFormula)

    /** The types and pages [request] reads: what the index must hold before [evaluate]. */
    fun requirements(index: QueryIndex, request: InlineFormulaRequest): ViewEvaluator.Requirements {
        val types = LinkedHashSet<TypeId>()
        val pages = LinkedHashSet<PageId>()
        pages += request.hostPageId
        var allPages = false
        val program = language.analyze(request.code, context(index, request.hostPageId)).program
        if (program != null) {
            val shape = program.queryShape()
            types += shape.readTypes
            pages += shape.pageIds
            if (shape.readsChildren) pages += index.allPages.filter { it.parentId == request.hostPageId }.map { it.id }
            allPages = shape.readsAllPages
        }
        InlineFormulas.linkedPropertyOf(request.code, language.syntax)?.let { linked ->
            pages += linked.pageId
            // A linked computed property (D5) reads what its formula reads.
            linked.path.lastOrNull()?.let { index.registry.property(it) }?.takeIf { it.isComputed }?.let { types += it.typeId }
        }
        val registry = index.registry
        // Computed properties of the types read, and what their formulas read (D5.3).
        val computed = index.computed.schema()
        types += computed.typesNeededBy(types)
        for (typeId in types.toList()) types += registry.embeddedTransitively(typeId)
        allPages = allPages || types.any { typeId -> registry.liveDefinitions(typeId).any { it.isComputed && computed.effective(it.id).readsAllPages } }
        return ViewEvaluator.Requirements(types, pages, allPages)
    }

    /** Evaluates [request] on [index] (which holds its [requirements]). */
    fun evaluate(index: QueryIndex, request: InlineFormulaRequest): InlineFormulaResult {
        val registry = index.registry
        val context = context(index, request.hostPageId)
        val analysis = language.analyze(request.code, context)
        val program = analysis.program
        val linked = InlineFormulas.linkedPropertyOf(request.code, language.syntax)?.let { linkedValue(index, request, it) }
        if (program == null || analysis.error != null) {
            val diagnostic = analysis.error ?: Diagnostic(SourceRange(0, 0), "Empty formula")
            val dependencies = ViewDependencies.of(emptySet(), setOfNotNull(request.hostPageId, linked?.pageId), null, false, registry)
            return InlineFormulaResult(request, InlineFormulaState.Error(diagnostic), linked, dependencies)
        }
        val shape = program.queryShape()
        val scope = EvaluationScope(ItemRef(request.hostPageId, ValuePath.ROOT, context.thisTypes?.singleOrNull()))
        val state = when (val result = evaluator.evaluate(program, scope, index)) {
            is EvaluationResult.Value -> InlineFormulaState.Value(result.value, display(result.value, index))
            is EvaluationResult.Failure -> InlineFormulaState.Failed(result.message)
        }
        val pages = LinkedHashSet<PageId>().apply {
            add(request.hostPageId)
            addAll(shape.pageIds)
        }
        val readTypes = LinkedHashSet(shape.readTypes)
        InlineFormulas.linkedPropertyOf(request.code, language.syntax)?.path?.lastOrNull()
            ?.let { registry.property(it) }?.takeIf { it.isComputed }?.let { readTypes += it.typeId }
        val computed = index.computed.schema()
        readTypes += computed.typesNeededBy(readTypes)
        val allPages = shape.readsAllPages ||
            readTypes.any { typeId -> registry.liveDefinitions(typeId).any { it.isComputed && computed.effective(it.id).readsAllPages } }
        val dependencies = ViewDependencies.of(readTypes, pages, request.hostPageId.takeIf { shape.readsChildren }, shape.readsToday, registry, allPages = allPages)
        return InlineFormulaResult(request, state, linked, dependencies)
    }

    private fun display(value: LangValue, index: QueryIndex): String = when {
        value.isEmpty -> "–"
        value is LangValue.Text -> value.value
        else -> formatValue(value) { index.title(it) }
    }

    private fun linkedValue(index: QueryIndex, request: InlineFormulaRequest, linked: LinkedProperty): LinkedValue {
        val registry = index.registry
        val visible = index.pageOf(linked.pageId) != null && index.isVisible(linked.pageId)
        val properties = linked.path.map { registry.property(it) }
        val propertyName = properties.takeIf { list -> list.all { it != null } }?.joinToString(".") { it!!.name }
        // The value alone, without the label: the chip shows label, page, property and value apart.
        val reference = InlineFormulas.linkPropertyCode(null, linked.pageId, linked.path, language.syntax)
        val analysis = language.analyze(reference, context(index, request.hostPageId))
        val program = analysis.program
        val broken = !visible || program == null || analysis.error != null
        // A computed property (D5, G42): `fx` and the formula popover, never edited in place.
        val computed = properties.lastOrNull()?.isComputed == true
        val state = when {
            !visible -> CellState.Missing
            program == null || analysis.error != null -> CellState.Error(analysis.error?.message ?: "Formula error")
            else -> when (val result = evaluator.evaluate(program, EvaluationScope(ItemRef(request.hostPageId)), index)) {
                is EvaluationResult.Value -> when {
                    computed -> CellState.Computed(result.value)
                    result.value.isEmpty -> CellState.Empty
                    else -> CellState.Present(result.value)
                }
                is EvaluationResult.Failure -> CellState.Error(result.message)
            }
        }
        // Editable in place (D9.2 "Clicking"): a property of a type the page implements, through groups only.
        var ref: ValueRef? = null
        val first = properties.firstOrNull()
        if (!broken && !computed && first != null && first.typeId in index.typesOf(linked.pageId) &&
            properties.dropLast(1).all { it?.valueType == ValueType.Group }
        ) {
            var slot = ValuePath.ROOT
            for (property in properties) slot = slot.child(property!!.slotSegment)
            ref = ValueRef(linked.pageId, slot)
        }
        val title = if (visible) index.pageOf(linked.pageId)?.title else null
        return LinkedValue(linked.label, linked.pageId, title, propertyName, state, ref, broken)
    }
}
