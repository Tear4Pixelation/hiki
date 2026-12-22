package io.hiki.core.query

import io.hiki.core.lang.Analysis
import io.hiki.core.lang.CheckedProgram
import io.hiki.core.lang.CodeReference
import io.hiki.core.lang.Diagnostic
import io.hiki.core.lang.EvaluationLimits
import io.hiki.core.lang.FormulaPlace
import io.hiki.core.lang.HikiLanguage
import io.hiki.core.lang.LangContext
import io.hiki.core.lang.LangSchema
import io.hiki.core.lang.LangType
import io.hiki.core.lang.RefTarget
import io.hiki.core.lang.SourceRange
import io.hiki.core.lang.cycleMessage
import io.hiki.core.lang.hikiLanguage
import io.hiki.core.lang.queryShape
import io.hiki.core.lang.referencesOf
import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.TypeId
import io.hiki.core.properties.TypeRegistry

/**
 * What a computed formula reads (docs/databases.md D5.3). [types]: the types it reads items of or names (`pages(T)`,
 * `children(T)`, `it.T.f`); [properties]: every property it reads; [pages]: pages read by id (`page(id)`);
 * [computed]: the computed properties among [properties] (the edges of the cycle check).
 */
data class FormulaDependencies(
    val types: Set<TypeId>,
    val properties: Set<PropertyId>,
    val pages: Set<PageId>,
    val readsTitles: Boolean,
    val readsTags: Boolean,
    val readsChildren: Boolean,
    val readsToday: Boolean,
    val computed: Set<PropertyId>,
    /** `pages()`: every page. */
    val readsAllPages: Boolean = false,
) {
    companion object {
        val NONE: FormulaDependencies = FormulaDependencies(emptySet(), emptySet(), emptySet(), false, false, false, false, emptySet())
    }
}

/** The dependencies of a checked formula; [registry] tells which properties are computed. */
fun dependenciesOf(program: CheckedProgram, registry: TypeRegistry): FormulaDependencies {
    val shape = program.queryShape()
    return FormulaDependencies(
        types = shape.readTypes,
        properties = shape.readProperties,
        pages = shape.pageIds,
        readsTitles = shape.readsTitles,
        readsTags = shape.readsTags,
        readsChildren = shape.readsChildren,
        readsToday = shape.readsToday,
        computed = shape.readProperties.filterTo(LinkedHashSet()) { registry.property(it)?.isComputed == true },
        readsAllPages = shape.readsAllPages,
    )
}

/** The dependencies a formula's references show (a formula with an error: those before the error). */
private fun dependenciesOf(references: List<CodeReference>, registry: TypeRegistry): FormulaDependencies {
    val types = LinkedHashSet<TypeId>()
    val properties = LinkedHashSet<PropertyId>()
    for (reference in references) {
        when (val target = reference.target) {
            is RefTarget.Type -> types += target.typeId
            is RefTarget.Property -> properties += target.propertyId
            is RefTarget.Choice -> properties += target.propertyId
        }
    }
    val computed = properties.filterTo(LinkedHashSet()) { registry.property(it)?.isComputed == true }
    return FormulaDependencies(types, properties, emptySet(), false, false, false, false, computed)
}

/**
 * The cycles among computed formulas (D5.3): an edge A → B when A's formula reads computed B. Each cycle once, as the
 * path around it starting and ending at its smallest property id (`[grade, total, grade]`); a formula reading itself is
 * the checker's error, not a cycle here.
 */
fun computedCycles(formulas: Map<PropertyId, FormulaDependencies>): List<List<PropertyId>> {
    val result = LinkedHashMap<Set<PropertyId>, List<PropertyId>>()
    for (start in formulas.keys.sortedBy { it.value }) {
        // The shortest way back to start, breadth first, in id order: deterministic on every device.
        val previous = HashMap<PropertyId, PropertyId>()
        val pending = ArrayDeque<PropertyId>()
        pending += start
        var found = false
        while (pending.isNotEmpty() && !found) {
            val next = pending.removeFirst()
            for (read in formulas[next]?.computed.orEmpty().sortedBy { it.value }) {
                if (read !in formulas) continue
                if (read == start) {
                    if (next == start) continue // reads itself: the checker reports it
                    val path = ArrayList<PropertyId>()
                    var step = next
                    while (step != start) {
                        path += step
                        step = previous.getValue(step)
                    }
                    val cycle = listOf(start) + path.asReversed() + start
                    val members = cycle.toSet()
                    if (members.minByOrNull { it.value } == start) result.getOrPut(members) { cycle }
                    found = true
                    break
                }
                if (read in previous || read == start) continue
                previous[read] = next
                pending += read
            }
        }
    }
    return result.values.toList()
}

/**
 * One computed property's formula as inferred (D5.1). [text] null: no formula yet ("Computed · no formula yet").
 * [analysis] is the formula checked in its place (`this` = a page or instance of its type, `editing` = itself), with the
 * other formulas' result types; [diagnostic] its error (a cycle shows here, at the read that closes it); [resultType]
 * is Unknown without a working formula.
 */
class ComputedFormula(
    val property: PropertyDefinition,
    val text: String?,
    val analysis: Analysis?,
    val diagnostic: Diagnostic?,
    val resultType: LangType,
    val dependencies: FormulaDependencies,
    /** The cycle it is on (`[grade, total, grade]`), or null. */
    val cycle: List<PropertyId>?,
) {
    val program: CheckedProgram? get() = analysis?.program?.takeIf { diagnostic == null }
    val hasFormula: Boolean get() = text != null
    val isWorking: Boolean get() = program != null
    val error: String? get() = diagnostic?.message
}

/**
 * Every computed formula of one registry, checked in dependency order (D5.1, proposed 23: result types are inferred,
 * not stored). [schema] is the [LangSchema] every formula and query of this registry epoch is checked against: it
 * knows the computed result types, which formulas are broken and what each reads. [cycles] for the type editor.
 */
class ComputedSchema internal constructor(
    val registry: TypeRegistry,
    val schema: LangSchema,
    val formulas: Map<PropertyId, ComputedFormula>,
    val cycles: List<List<PropertyId>>,
) {
    fun formula(propertyId: PropertyId): ComputedFormula? = formulas[propertyId]

    /** The result type of a computed property's working formula ("Computed · Number"); null without one. */
    fun resultType(propertyId: PropertyId): LangType? = formulas[propertyId]?.takeIf { it.isWorking }?.resultType

    /**
     * Where the formula field of [property] is written (ui-types.md "Formula field"): `this` = a page of its type,
     * `editing` = it (it can't use itself; a cycle back to it is an error), the computed result types.
     */
    fun contextFor(property: PropertyDefinition): LangContext =
        LangContext(schema, setOf(property.typeId), editing = property.id, place = FormulaPlace.Computed)

    private val effectiveMemo = HashMap<PropertyId, EffectiveDependencies>()

    /**
     * Everything [propertyId]'s value can depend on beyond its own item's page (D5.3): its own reads and, through the
     * computed properties it reads, theirs. [types] with the types they embed.
     */
    fun effective(propertyId: PropertyId): EffectiveDependencies = effectiveMemo.getOrPut(propertyId) {
        val types = LinkedHashSet<TypeId>()
        val pages = LinkedHashSet<PageId>()
        var today = false
        var nestedChildren = false
        var allPages = false
        val seen = HashSet<PropertyId>()
        fun visit(id: PropertyId, nested: Boolean) {
            if (!seen.add(id)) return
            val formula = formulas[id] ?: return
            val dependencies = formula.dependencies
            types += dependencies.types
            pages += dependencies.pages
            today = today || dependencies.readsToday
            allPages = allPages || dependencies.readsAllPages
            if (nested && dependencies.readsChildren) nestedChildren = true
            dependencies.computed.forEach { visit(it, nested = true) }
        }
        visit(propertyId, nested = false)
        for (typeId in types.toList()) types += registry.embeddedTransitively(typeId)
        EffectiveDependencies(types, pages, today, formulas[propertyId]?.dependencies?.readsChildren == true, nestedChildren, allPages)
    }

    /** The types a view (or a formula) reading computed properties of [types] must also hold, transitively (D4.2). */
    fun typesNeededBy(types: Collection<TypeId>): Set<TypeId> {
        val result = LinkedHashSet<TypeId>(types)
        val pending = ArrayDeque(types.toList())
        while (pending.isNotEmpty()) {
            val typeId = pending.removeFirst()
            for (property in registry.liveDefinitions(typeId)) {
                if (!property.isComputed) continue
                for (needed in effective(property.id).types) if (result.add(needed)) pending += needed
            }
        }
        return result
    }
}

/**
 * [types]/[pages]: read by the formula or the computed formulas it reads; [readsToday] likewise. [readsChildren]: the
 * formula itself reads `children()` of its item's page; [nestedChildren]: a computed formula it reads does (of any page);
 * [readsAllPages]: it or one it reads uses `pages()`.
 */
data class EffectiveDependencies(
    val types: Set<TypeId>,
    val pages: Set<PageId>,
    val readsToday: Boolean,
    val readsChildren: Boolean,
    val nestedChildren: Boolean,
    val readsAllPages: Boolean = false,
)

/** Infers every computed formula of a registry (D5.1). */
object ComputedTypes {
    /**
     * Checks every live computed formula of [registry] once, in dependency order: first what each reads, then the
     * cycles (every property on one gets "Formula cycle: …" / "“a” and “b” use each other"), then each formula with the
     * result types of those it reads; a formula reading a broken one gets "“grade” has a formula error". Chains longer
     * than [limits]'s computed nesting (16) are errors too, so evaluation never hits that limit.
     */
    fun infer(
        registry: TypeRegistry,
        pageCounts: Map<TypeId, Int> = emptyMap(),
        language: HikiLanguage = hikiLanguage(),
        limits: EvaluationLimits = EvaluationLimits.DEFAULT,
    ): ComputedSchema {
        val computed = registry.allProperties.filter { !it.deleted && it.isComputed && registry.isApplying(it.id) }
            .sortedBy { it.id.value }
        if (computed.isEmpty()) {
            val schema = LangSchema(registry, pageCounts)
            return ComputedSchema(registry, schema, emptyMap(), emptyList())
        }
        val base = LangSchema(registry, pageCounts)
        val byId = computed.associateBy { it.id }
        // What each formula reads, also when it doesn't check (its references before the error).
        val firstReads = computed.associate { property ->
            val text = property.formula?.text?.takeIf { it.isNotBlank() }
            val references = text?.let { referencesOf(it, contextOf(base, property), language.syntax) }.orEmpty()
            property.id to dependenciesOf(references, registry)
        }
        val reads = firstReads.mapValues { (_, dependencies) -> dependencies.computed.filterTo(LinkedHashSet()) { it in byId } }
        val cycles = computedCycles(firstReads.filterKeys { it in byId })
        val onCycle = HashMap<PropertyId, List<PropertyId>>()
        for (cycle in cycles) for (member in cycle) onCycle.getOrPut(member) { cycle }
        val types = HashMap<PropertyId, LangType>()
        val errors = HashMap<PropertyId, String>()
        for ((member, cycle) in onCycle) {
            types[member] = LangType.Unknown
            errors[member] = cycleMessage(cycle, base)
        }
        // Dependency order (reads first), ignoring edges into cycles; the chain length for the nesting limit.
        val order = ArrayList<PropertyId>()
        val visited = HashSet<PropertyId>()
        fun visit(id: PropertyId) {
            if (!visited.add(id) || id in onCycle) return
            for (read in reads[id].orEmpty().sortedBy { it.value }) visit(read)
            order += id
        }
        computed.forEach { visit(it.id) }
        val chain = HashMap<PropertyId, Int>()
        val analyses = HashMap<PropertyId, Analysis>()
        for (id in order) {
            val property = byId.getValue(id)
            chain[id] = 1 + (reads[id].orEmpty().maxOfOrNull { chain[it] ?: 0 } ?: 0)
            val text = property.formula?.text?.takeIf { it.isNotBlank() }
            if (text == null) {
                types[id] = LangType.Unknown
                continue
            }
            val schema = LangSchema(registry, pageCounts, HashMap(types), HashMap(errors), reads)
            val analysis = language.analyze(text, contextOf(schema, property))
            analyses[id] = analysis
            val error = analysis.error
            when {
                error != null -> {
                    types[id] = LangType.Unknown
                    errors[id] = error.message
                }
                chain.getValue(id) > limits.maxComputedNesting -> {
                    types[id] = LangType.Unknown
                    errors[id] = "Formulas read each other too deeply (more than ${limits.maxComputedNesting} computed properties)"
                }
                else -> types[id] = analysis.resultType ?: LangType.Unknown
            }
        }
        val schema = LangSchema(registry, pageCounts, types, errors, reads)
        val formulas = LinkedHashMap<PropertyId, ComputedFormula>()
        for (property in computed) {
            val id = property.id
            val text = property.formula?.text?.takeIf { it.isNotBlank() }
            // Cycle members are checked with the whole schema: the checker reports the read that closes the cycle.
            val analysis = analyses[id] ?: text?.takeIf { id in onCycle }?.let { language.analyze(it, contextOf(schema, property)) }
            val diagnostic = when {
                text == null -> null
                id in onCycle -> analysis?.error ?: Diagnostic(SourceRange(0, 0), errors.getValue(id))
                analysis?.error != null -> analysis.error
                errors[id] != null -> Diagnostic(SourceRange(0, text.length), errors.getValue(id))
                else -> null
            }
            val dependencies = analysis?.program?.let { dependenciesOf(it, registry) } ?: firstReads.getValue(id)
            formulas[id] = ComputedFormula(property, text, analysis, diagnostic, types[id] ?: LangType.Unknown, dependencies, onCycle[id])
        }
        return ComputedSchema(registry, schema, formulas, cycles)
    }

    private fun contextOf(schema: LangSchema, property: PropertyDefinition): LangContext =
        LangContext(schema, setOf(property.typeId), editing = property.id, place = FormulaPlace.Computed)
}
