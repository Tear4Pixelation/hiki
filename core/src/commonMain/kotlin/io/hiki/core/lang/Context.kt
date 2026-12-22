package io.hiki.core.lang

import io.hiki.core.model.ChoiceId
import io.hiki.core.model.PropertyId
import io.hiki.core.model.TypeId

/** Where a formula is used, which decides the result types it may give (docs/databases.md D3.7). */
enum class FormulaPlace {
    /** A database view's query: must give a list of pages (`Items`). */
    Query,

    /** A computed property: a value or a list of values; not pages (proposed 17: "add .count()"). */
    Computed,

    /** A footer's Custom… formula over `rows`: anything printable; pages show their count. */
    FooterCustom,

    /** An inline formula in page text (D9): as a computed property. */
    InlineFormula,

    /** No restriction (tests, previews of parts). */
    Any,
}

/**
 * What a formula can see (ui-code-field.md "Context"). [thisTypes] null: there is no `this` here; empty: `this` is a
 * page without a type. [editing]: the computed property being written (it can't use itself). [predefined]: names such
 * as `rows` (a footer's rows).
 */
data class LangContext(
    val schema: LangSchema,
    val thisTypes: Set<TypeId>? = null,
    val editing: PropertyId? = null,
    val predefined: Map<String, LangType> = emptyMap(),
    val place: FormulaPlace = FormulaPlace.Any,
)

enum class Severity { Error, Warning }

/** One message about the code; [suggestion] is a "Did you mean" replacement for [range], when there is one. */
data class Diagnostic(val range: SourceRange, val message: String, val severity: Severity = Severity.Error, val suggestion: String? = null)

/** What a name in the code resolved to, for the reference index (D12): renames rewrite these ranges. */
sealed interface RefTarget {
    data class Type(val typeId: TypeId) : RefTarget
    data class Property(val propertyId: PropertyId) : RefTarget

    /** A text literal compared with a select: renaming the choice rewrites the literal. */
    data class Choice(val propertyId: PropertyId, val choiceId: ChoiceId) : RefTarget
}

/**
 * A range of the source and what it refers to. A name with several targets (a shared property) has several.
 * [receiverTypes]: for a property name read on items or pages of several types, those types (a rename may then need
 * to qualify the new name, `it.Book.due`); empty otherwise.
 */
data class CodeReference(val range: SourceRange, val target: RefTarget, val receiverTypes: Set<TypeId> = emptySet())

/** The result of [HikiLanguage.analyze]: at most one diagnostic (the first error, D3.4, proposed 15). */
data class Analysis(
    val empty: Boolean,
    val diagnostics: List<Diagnostic>,
    val resultType: LangType?,
    val program: CheckedProgram?,
) {
    val error: Diagnostic? get() = diagnostics.firstOrNull { it.severity == Severity.Error }
    val isValid: Boolean get() = !empty && program != null
}
