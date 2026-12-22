package io.hiki.core.lang

import io.hiki.core.model.ChoiceId
import io.hiki.core.model.PropertyId
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.properties.TypeRegistry

/**
 * A schema change that renames something formulas refer to by name (docs/databases.md D12, G20: formulas are plain
 * text; a rename rewrites them in the same operation).
 */
sealed interface SchemaRename {
    data class TypeRenamed(val typeId: TypeId, val name: String) : SchemaRename
    data class PropertyRenamed(val propertyId: PropertyId, val name: String) : SchemaRename
    data class ChoiceRelabelled(val propertyId: PropertyId, val choiceId: ChoiceId, val label: String) : SchemaRename
}

/**
 * The renames [changes] make, judged against [before] (the registry before them). Several renames of one target
 * collapse into the last one, so a whole operation is rewritten in one pass against [before].
 */
fun schemaRenamesOf(changes: List<Change>, before: TypeRegistry): List<SchemaRename> {
    val types = LinkedHashMap<TypeId, String>()
    val properties = LinkedHashMap<PropertyId, String>()
    val choices = LinkedHashMap<Pair<PropertyId, ChoiceId>, String>()
    for (change in changes) {
        when (change) {
            is Change.TypeRename -> types[change.typeId] = change.name
            is Change.PropertyRename -> properties[change.propertyId] = change.name
            is Change.PropertyRenameWithValues -> properties[change.propertyId] = change.name
            is Change.PropertySetValueType -> {
                val select = change.valueType as? ValueType.Select ?: continue
                for (choice in select.choices) choices[change.propertyId to choice.id] = choice.label
            }
            else -> Unit
        }
    }
    val renames = ArrayList<SchemaRename>()
    for ((typeId, name) in types) if (before.type(typeId)?.name != name) renames += SchemaRename.TypeRenamed(typeId, name)
    for ((propertyId, name) in properties) if (before.property(propertyId)?.name != name) renames += SchemaRename.PropertyRenamed(propertyId, name)
    for ((key, label) in choices) {
        val (propertyId, choiceId) = key
        val old = (before.property(propertyId)?.valueType as? ValueType.Select)?.choices?.firstOrNull { it.id == choiceId } ?: continue
        if (old.label != label) renames += SchemaRename.ChoiceRelabelled(propertyId, choiceId, label)
    }
    return renames
}

/**
 * The result of rewriting one formula. [complete] false: the code has an error, and only the names before it could be
 * resolved and rewritten (the rest is left as written). [unwritable]: a new name or label that the language can't
 * write at that place (a choice label with a quote) was left as it was.
 */
data class FormulaRewrite(val text: String, val changed: Boolean, val complete: Boolean, val unwritable: Boolean)

/**
 * Rewrites [text] for [renames] (D12, G20). [context] must describe the schema **before** the renames, so the old names
 * resolve. Only the resolved names change: layout and comments stay. A new property name that becomes ambiguous where
 * it stands (two source types now have a `due`) is qualified (`it.Book.due`).
 */
fun rewriteForRenames(text: String, context: LangContext, renames: List<SchemaRename>, syntax: Syntax = HIKI_SYNTAX): FormulaRewrite {
    if (renames.isEmpty() || text.isBlank()) return FormulaRewrite(text, changed = false, complete = true, unwritable = false)
    val checker = Checker(context, syntax)
    val complete = try {
        checker.check(parse(text, syntax))
        true
    } catch (error: LangError) {
        false
    }
    val typeNames = renames.filterIsInstance<SchemaRename.TypeRenamed>().associate { it.typeId to it.name }
    val propertyNames = renames.filterIsInstance<SchemaRename.PropertyRenamed>().associate { it.propertyId to it.name }
    val choiceLabels = renames.filterIsInstance<SchemaRename.ChoiceRelabelled>().associate { (it.propertyId to it.choiceId) to it.label }
    val schema = context.schema
    val dot = syntax.operator(Operator.Dot)
    fun newTypeName(typeId: TypeId): String = typeNames[typeId] ?: schema.typeName(typeId)
    val replacements = LinkedHashMap<SourceRange, String>()
    var unwritable = false
    for (reference in checker.referencesSoFar) {
        if (reference.range in replacements) continue
        when (val target = reference.target) {
            is RefTarget.Type -> typeNames[target.typeId]?.let { replacements[reference.range] = syntax.name(it) }
            is RefTarget.Property -> {
                val name = propertyNames[target.propertyId] ?: continue
                val owner = schema.property(target.propertyId)?.typeId
                val clash = owner != null && reference.receiverTypes.any { other ->
                    other != owner && schema.properties(other).any { sibling -> (propertyNames[sibling.id] ?: sibling.name) == name }
                }
                replacements[reference.range] = if (clash) syntax.name(newTypeName(owner!!)) + dot + syntax.name(name) else syntax.name(name)
            }
            is RefTarget.Choice -> {
                val label = choiceLabels[target.propertyId to target.choiceId] ?: continue
                val literal = syntax.textLiteral(label)
                if (literal == null) unwritable = true else replacements[reference.range] = literal
            }
        }
    }
    if (replacements.isEmpty()) return FormulaRewrite(text, changed = false, complete = complete, unwritable = unwritable)
    val builder = StringBuilder()
    var copied = 0
    for ((range, replacement) in replacements.entries.sortedBy { it.key.start }) {
        builder.append(text, copied, range.start).append(replacement)
        copied = range.end
    }
    val rewritten = builder.append(text, copied, text.length).toString()
    return FormulaRewrite(rewritten, changed = rewritten != text, complete = complete, unwritable = unwritable)
}
