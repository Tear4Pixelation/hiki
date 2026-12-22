package io.hiki.core.properties

import io.hiki.core.model.PropertyValue
import io.hiki.core.model.ValueKind
import io.hiki.core.model.ValueType
import io.hiki.core.model.isContainer

/** The result of converting one value for a retype (docs/properties.md §2.3). */
sealed interface Conversion {
    /** The value already fits the new type (or is explicitly empty): nothing to write. */
    data object Unchanged : Conversion

    data class Converted(val value: PropertyValue) : Conversion

    /** Left as it is; its page becomes incomplete and the old value is kept. */
    data object NotConvertible : Conversion
}

/** True if a scalar or container [value] has the kind [valueType] declares (list contents are checked separately). */
fun kindMatches(value: PropertyValue, valueType: ValueType): Boolean = when (valueType) {
    ValueType.Text -> value is PropertyValue.Text
    ValueType.Number -> value is PropertyValue.Number
    ValueType.Checkbox -> value is PropertyValue.Checkbox
    ValueType.Date -> value is PropertyValue.Date
    ValueType.DateTime -> value is PropertyValue.DateTime
    is ValueType.Select -> value is PropertyValue.Select && valueType.choices.any { it.id == value.choiceId }
    is ValueType.ListOf -> value is PropertyValue.ListValue
    is ValueType.TypeRef -> value is PropertyValue.Instance && value.typeId == valueType.typeId
    ValueType.Group -> value is PropertyValue.Group
    // Nothing stores a computed value (D5.1): a value at a computed slot is a detached own value.
    ValueType.Computed -> false
    ValueType.Tag -> value is PropertyValue.Tag
}

/** The [ValueKind] a value of [valueType] has. */
val ValueType.expectedKind: ValueKind
    get() = when (this) {
        ValueType.Text -> ValueKind.Text
        ValueType.Number -> ValueKind.Number
        ValueType.Checkbox -> ValueKind.Checkbox
        ValueType.Date -> ValueKind.Date
        ValueType.DateTime -> ValueKind.DateTime
        is ValueType.Select -> ValueKind.Select
        is ValueType.ListOf -> ValueKind.List
        is ValueType.TypeRef -> ValueKind.Instance
        ValueType.Group -> ValueKind.Group
        // Never asked for: completeness skips computed properties (D5.1).
        ValueType.Computed -> ValueKind.Empty
        ValueType.Tag -> ValueKind.Tag
    }

/**
 * Converts one stored value (of any kind) to [toType] (docs/properties.md §2.3, rules proposed). [fromType] is the
 * property's previous declared type; it is only needed to turn a select's choice id into its label. Containers never
 * convert here; lists are converted element by element by the caller.
 */
fun convertValue(value: PropertyValue, fromType: ValueType, toType: ValueType): Conversion {
    if (value == PropertyValue.Empty || kindMatches(value, toType)) return Conversion.Unchanged
    if (value.isContainer || !toType.isScalar) return Conversion.NotConvertible
    val text = textOf(value, fromType) ?: return Conversion.NotConvertible
    val trimmed = text.trim()
    if (value is PropertyValue.Text && trimmed.isEmpty()) return Conversion.Converted(PropertyValue.Empty)
    val converted: PropertyValue? = when (toType) {
        ValueType.Text -> PropertyValue.Text(text)
        ValueType.Number -> when (value) {
            is PropertyValue.Checkbox -> PropertyValue.Number(if (value.checked) "1" else "0")
            is PropertyValue.Text -> trimmed.takeIf(::isNumberText)?.let(PropertyValue::Number)
            else -> null
        }
        ValueType.Checkbox -> when (value) {
            is PropertyValue.Text -> checkboxFromText(trimmed)?.let(PropertyValue::Checkbox)
            is PropertyValue.Number -> when (value.number) {
                "0" -> PropertyValue.Checkbox(false)
                "1" -> PropertyValue.Checkbox(true)
                else -> null
            }
            else -> null
        }
        ValueType.Date -> when (value) {
            is PropertyValue.Text -> trimmed.takeIf(::isDateText)?.let(PropertyValue::Date)
            is PropertyValue.DateTime -> PropertyValue.Date(value.dateTime.substring(0, DATE_LENGTH))
            else -> null
        }
        ValueType.DateTime -> when (value) {
            is PropertyValue.Text -> canonicalDateTimeOrNull(trimmed)?.let(PropertyValue::DateTime)
            is PropertyValue.Date -> PropertyValue.DateTime("${value.date}T00:00:00Z")
            else -> null
        }
        is ValueType.Select -> toType.choices.firstOrNull { it.label.trim().equals(trimmed, ignoreCase = true) }
            ?.let { PropertyValue.Select(it.id) }
        // Text or a select's label → the tag as the tags line stores it (`#physics` → `physics`); G21, proposed.
        ValueType.Tag -> when (value) {
            is PropertyValue.Text, is PropertyValue.Select -> normalizeTag(text).takeIf { tagProblem(it) == null }?.let(PropertyValue::Tag)
            else -> null
        }
        is ValueType.ListOf, is ValueType.TypeRef, ValueType.Group, ValueType.Computed -> null
    }
    return if (converted == null) Conversion.NotConvertible else Conversion.Converted(converted)
}

private const val DATE_LENGTH = 10

private val ValueType.isScalar: Boolean
    get() = this !is ValueType.ListOf && this !is ValueType.TypeRef && this != ValueType.Group && this != ValueType.Computed

/** A scalar's canonical text; a select's label comes from [fromType] (or from the element type of a list). */
private fun textOf(value: PropertyValue, fromType: ValueType): String? = when (value) {
    is PropertyValue.Text -> value.text
    is PropertyValue.Number -> value.number
    is PropertyValue.Checkbox -> if (value.checked) "true" else "false"
    is PropertyValue.Date -> value.date
    is PropertyValue.DateTime -> value.dateTime
    is PropertyValue.Select -> (fromType as? ValueType.Select)?.choices?.firstOrNull { it.id == value.choiceId }?.label
    is PropertyValue.Tag -> value.tag
    else -> null
}

private fun checkboxFromText(text: String): Boolean? = when (text.lowercase()) {
    "true", "yes", "1", "x" -> true
    "false", "no", "0" -> false
    else -> null
}
