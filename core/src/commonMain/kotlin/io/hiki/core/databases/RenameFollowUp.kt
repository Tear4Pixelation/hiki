package io.hiki.core.databases

import io.hiki.core.lang.HIKI_SYNTAX
import io.hiki.core.lang.SchemaRename
import io.hiki.core.lang.Syntax
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.TypeDefinition
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.operations.RowWrite
import io.hiki.core.properties.TypeRegistry

/** Renames that arrived by sync ([renames]) and the registry as it was before them ([before]). */
data class PulledRenames(val renames: List<SchemaRename>, val before: TypeRegistry)

/**
 * The type, property and choice renames among [pulled] (the writes of a rebase's pulled operations, D4.3 G17), judged
 * against the registry before the first of them; [current] is the registry now. Null if nothing was renamed.
 */
fun pulledRenames(pulled: List<RowWrite>, current: TypeRegistry): PulledRenames? {
    val oldTypes = LinkedHashMap<TypeId, TypeDefinition>()
    val oldProperties = LinkedHashMap<PropertyId, PropertyDefinition>()
    for (write in pulled) {
        when (val before = write.before) {
            is TypeDefinition -> if (before.id !in oldTypes) oldTypes[before.id] = before
            is PropertyDefinition -> if (before.id !in oldProperties) oldProperties[before.id] = before
            else -> Unit
        }
    }
    val renames = ArrayList<SchemaRename>()
    for ((typeId, old) in oldTypes) {
        val now = current.type(typeId) ?: continue
        if (now.name != old.name) renames += SchemaRename.TypeRenamed(typeId, now.name)
    }
    for ((propertyId, old) in oldProperties) {
        val now = current.property(propertyId) ?: continue
        if (now.name != old.name) renames += SchemaRename.PropertyRenamed(propertyId, now.name)
        val oldChoices = (old.valueType as? ValueType.Select)?.choices.orEmpty()
        val newChoices = (now.valueType as? ValueType.Select)?.choices.orEmpty()
        for (choice in newChoices) {
            val previous = oldChoices.firstOrNull { it.id == choice.id } ?: continue
            if (previous.label != choice.label) renames += SchemaRename.ChoiceRelabelled(propertyId, choice.id, choice.label)
        }
    }
    if (renames.isEmpty()) return null
    val before = TypeRegistry(
        current.allTypes.map { oldTypes[it.id] ?: it },
        current.allProperties.map { oldProperties[it.id] ?: it },
    )
    return PulledRenames(renames, before)
}

/**
 * D12 after a sync race (G20, G23): a rename and a formula edit on two devices crossed. Either the edit was ordered
 * after the rename (its text names what no longer exists), or before it (the rename's compare-and-set found the
 * edited text and left it, G23). Both leave a formula with an error now: for each formula of [blocks],
 * [inlineBlocks] and [savedViews] (D11) that has one, the rename of [pulled] is re-applied to its current text against the schema before the
 * renames, and kept if it then checks — as a `formula.rewrite` from the current text, so a later edit still wins.
 * Formulas that check are never touched, so every device that runs this plans the same changes (only the first to
 * reach the server writes; the others find the new text and do nothing), and a formula broken for another reason
 * stays as it is.
 */
fun planRenameFollowUps(
    blocks: List<DatabaseBlockSource>,
    current: TypeRegistry,
    pulled: PulledRenames,
    syntax: Syntax = HIKI_SYNTAX,
    inlineBlocks: List<InlineFormulaBlockSource> = emptyList(),
    savedViews: Collection<io.hiki.core.model.SavedView> = emptyList(),
    computedSites: List<FormulaSite> = emptyList(),
): List<Change.RewriteFormula> {
    val sites = blocks.flatMap { databaseFormulaSites(it, syntax) } + inlineBlocks.flatMap(::inlineFormulaSites) +
        savedViewFormulaSites(savedViews, syntax) + computedSites
    return planSiteFollowUps(sites, current, pulled, syntax)
}
