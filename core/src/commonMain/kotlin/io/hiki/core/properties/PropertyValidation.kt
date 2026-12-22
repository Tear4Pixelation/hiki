package io.hiki.core.properties

import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.model.isValidUuid
import io.hiki.core.operations.isAcceptableText
import kotlin.time.Instant

/** Limits of the property model (docs/properties.md §1.2–§1.4, §3), identical on client and server. */
object PropertyLimits {
    const val MAX_NAME_LENGTH: Int = 200
    const val MAX_PATH_DEPTH: Int = 32
    const val MAX_CHOICES: Int = 500
    const val MAX_VALUE_TYPE_DEPTH: Int = 8

    /**
     * How deep subproperties nest: a top-level property is level 1, its subproperty level 2, … (docs/properties.md
     * §1.8). The same bound as value types; each level adds one path segment, far within [MAX_PATH_DEPTH].
     */
    const val MAX_PROPERTY_NESTING: Int = MAX_VALUE_TYPE_DEPTH
    const val MAX_NUMBER_LENGTH: Int = 64

    /** A share key nests at most [MAX_VALUE_TYPE_DEPTH] lists around a type id, far below this. */
    const val MAX_SHARE_KEY_LENGTH: Int = 200

    /** A `Tag` value's length (docs/properties.md §1.10, proposed: like a name). */
    const val MAX_TAG_LENGTH: Int = 200
}

/** Property names with a fixed meaning (ui-properties.md B4). */
object ReservedProperties {
    /** The page's tags: the own property `n:tags`, a list of text, shown as the `#tag` line (never as a row). */
    const val TAGS: String = "tags"

    /** The tags' path: `["n:tags"]`. */
    val TAGS_PATH: ValuePath = ValuePath.of(PathSegment.Name(TAGS))
}

private val typeIconPattern = Regex("^[a-z0-9_]{1,64}$")

/** True if [icon] can be a type's icon: a Material Symbols name, `[a-z0-9_]`, 1–64 characters. */
fun isValidTypeIcon(icon: String): Boolean = typeIconPattern.matches(icon)

/** True if a type's property may not be called [name]: `tags`, in any case and with surrounding spaces. */
fun isReservedPropertyName(name: String): Boolean = name.trim().equals(ReservedProperties.TAGS, ignoreCase = true)

/** True if [path] is the tags list or lies inside it. */
fun isTagsPath(path: ValuePath): Boolean = path.segments.firstOrNull() == PathSegment.Name(ReservedProperties.TAGS)

/**
 * Why [value] may not be stored at [path] because of the built-in tags (ui-properties.md B4), or null: `n:tags` holds
 * only a list header, its children only text elements, and nothing lies deeper.
 */
fun tagsProblem(path: ValuePath, value: PropertyValue): String? {
    if (!isTagsPath(path)) return null
    return when {
        path.depth == 1 -> if (value == PropertyValue.ListValue) null else "the tags are a list"
        path.depth == 2 && path.last is PathSegment.Element -> if (value is PropertyValue.Text) null else "a tag is text"
        else -> "the tags are a flat list of text"
    }
}

private val numberPattern = Regex("^-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?$")
private val datePattern = Regex("^([0-9]{4})-([0-9]{2})-([0-9]{2})$")

/** True if [text] is a number in the stored syntax (docs/properties.md §1.3). */
fun isNumberText(text: String): Boolean = text.length <= PropertyLimits.MAX_NUMBER_LENGTH && numberPattern.matches(text)

/** True if [text] is `YYYY-MM-DD` and a real calendar date. */
fun isDateText(text: String): Boolean {
    val match = datePattern.matchEntire(text) ?: return false
    val year = match.groupValues[1].toInt()
    val month = match.groupValues[2].toInt()
    val day = match.groupValues[3].toInt()
    if (month !in 1..12 || day < 1) return false
    val leap = (year % 4 == 0 && year % 100 != 0) || year % 400 == 0
    val daysInMonth = when (month) {
        2 -> if (leap) 29 else 28
        4, 6, 9, 11 -> 30
        else -> 31
    }
    return day <= daysInMonth
}

/** The canonical form of an ISO-8601 instant, or null if [text] is not one. */
fun canonicalDateTimeOrNull(text: String): String? = try {
    Instant.parse(text).toString()
} catch (invalid: Exception) {
    // Parse errors are IllegalArgumentException; out-of-range instants may raise others. Any of them: not valid.
    null
}

/** True if [text] is a UTC instant in canonical form, as dateTime values are stored. */
fun isCanonicalDateTime(text: String): Boolean = canonicalDateTimeOrNull(text) == text

/** Why [name] is not an acceptable type or property name, or null if it is. */
fun nameProblem(name: String, field: String): String? = when {
    name.isBlank() -> "$field is blank"
    name.length > PropertyLimits.MAX_NAME_LENGTH -> "$field longer than ${PropertyLimits.MAX_NAME_LENGTH}"
    name.any { it.isISOControl() } -> "$field contains control characters"
    else -> null
}

/**
 * Why [tag] can't be a `Tag` value (docs/properties.md §1.10), or null: a tag as pages store it ([normalizeTag]:
 * trimmed, no leading `#`), 1..[PropertyLimits.MAX_TAG_LENGTH] characters, no control characters.
 */
fun tagProblem(tag: String): String? = when {
    tag.isEmpty() -> "tag is empty"
    tag.length > PropertyLimits.MAX_TAG_LENGTH -> "tag longer than ${PropertyLimits.MAX_TAG_LENGTH}"
    tag.any { it.isISOControl() } -> "tag contains control characters"
    normalizeTag(tag) != tag -> "tag is not normalized (trimmed, no leading #)"
    else -> null
}

/** Why [value] is malformed, or null if it is well-formed. */
fun valueProblem(value: PropertyValue): String? = when (value) {
    is PropertyValue.Text -> if (isAcceptableText(value.text)) null else "text value too long or with control characters"
    is PropertyValue.Number -> if (isNumberText(value.number)) null else "not a number"
    is PropertyValue.Date -> if (isDateText(value.date)) null else "not a date"
    is PropertyValue.DateTime -> if (isCanonicalDateTime(value.dateTime)) null else "not a canonical UTC date and time"
    is PropertyValue.Select -> if (isValidUuid(value.choiceId.value)) null else "choiceId is not a UUID"
    is PropertyValue.Tag -> tagProblem(value.tag)
    is PropertyValue.Instance -> if (isValidUuid(value.typeId.value)) null else "typeId is not a UUID"
    PropertyValue.Empty, PropertyValue.Group, PropertyValue.ListValue, is PropertyValue.Checkbox -> null
}

/** Why [valueType] is malformed, or null if it is well-formed. */
fun valueTypeProblem(valueType: ValueType, depth: Int = 1): String? {
    if (depth > PropertyLimits.MAX_VALUE_TYPE_DEPTH) return "value type nests deeper than ${PropertyLimits.MAX_VALUE_TYPE_DEPTH}"
    return when (valueType) {
        is ValueType.Select -> when {
            valueType.choices.size > PropertyLimits.MAX_CHOICES -> "more than ${PropertyLimits.MAX_CHOICES} choices"
            valueType.choices.map { it.id }.toSet().size != valueType.choices.size -> "duplicate choice ids"
            else -> valueType.choices.firstNotNullOfOrNull { choice ->
                when {
                    !isValidUuid(choice.id.value) -> "choice id is not a UUID"
                    choice.color?.let(ChoiceColors::isValid) == false -> "choice color is not a preset or #rrggbb"
                    choice.icon?.let(::isValidChoiceIcon) == false -> "choice icon is not an emoji or a symbol name"
                    else -> nameProblem(choice.label, "choice label")
                }
            }
        }
        is ValueType.ListOf -> valueTypeProblem(valueType.element, depth + 1)
        is ValueType.TypeRef -> if (isValidUuid(valueType.typeId.value)) null else "typeId is not a UUID"
        ValueType.Text, ValueType.Number, ValueType.Checkbox, ValueType.Date, ValueType.DateTime, ValueType.Group, ValueType.Tag -> null
        // A computed property's own type only (docs/databases.md D5.1): nothing stores computed values.
        ValueType.Computed -> if (depth > 1) "a list can't hold computed values" else null
    }
}

/** Why [path] is malformed as a stored row's path, or null if it is well-formed. */
fun pathProblem(path: ValuePath): String? {
    if (path.isRoot) return "path is empty"
    if (path.depth > PropertyLimits.MAX_PATH_DEPTH) return "path deeper than ${PropertyLimits.MAX_PATH_DEPTH}"
    return path.segments.firstNotNullOfOrNull { segment ->
        when (segment) {
            is PathSegment.Property -> if (isValidUuid(segment.propertyId.value)) null else "path property id is not a UUID"
            is PathSegment.Element -> if (isValidUuid(segment.elementId.value)) null else "path element id is not a UUID"
            is PathSegment.Name -> nameProblem(segment.name, "path name")
            is PathSegment.Shared -> nameProblem(segment.name, "path name") ?: shareKeyProblem(segment.shareKey)
        }
    }
}

private val shareKeyPattern = Regex("^[A-Za-z0-9()#-]+$")

/** Why [shareKey] cannot be a value type's share key (docs/properties.md §1.4), or null if it is well-formed. */
fun shareKeyProblem(shareKey: String): String? = when {
    shareKey.isEmpty() || shareKey.length > PropertyLimits.MAX_SHARE_KEY_LENGTH -> "share key empty or too long"
    !shareKeyPattern.matches(shareKey) -> "share key has invalid characters"
    else -> null
}
