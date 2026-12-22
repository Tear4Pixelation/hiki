package io.hiki.core.databases

import io.hiki.core.lang.LANGUAGE_VERSION
import io.hiki.core.model.PropertyId
import io.hiki.core.model.TypeId
import io.hiki.core.model.isValidUuid
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * A field of a view's items (docs/databases.md D8.1): what a column, a condition, a sort or a footer cell is about.
 * Ids only, so renames never touch a config (except [Shared], which is keyed by its name like the values it reads).
 */
@Serializable
sealed interface FieldRef {
    @Serializable @SerialName("title")
    data object Title : FieldRef

    @Serializable @SerialName("tags")
    data object Tags : FieldRef

    /**
     * A property of source type [typeId]; [path] goes from it through Group subproperties and type-valued properties
     * (`ka.num`, `review.due`). [holder]: only instances of [typeId] held at this property chain from a page root (the
     * mockup's "only “review”"); null = every item.
     */
    @Serializable @SerialName("property")
    data class Property(val typeId: TypeId, val path: List<PropertyId>, val holder: List<PropertyId>? = null) : FieldRef

    /** Shareable properties with the same share key and name on several source types: one column (proposed 30). */
    @Serializable @SerialName("shared")
    data class Shared(val shareKey: String, val name: String) : FieldRef
}

/** A [FieldRef]'s canonical string ([fieldKey]): the key of a view's columns and footer cells. */
typealias FieldKey = String

/**
 * `title`, `tags`, `p:<typeId>:<id>.<id>` (+ `@<id>.<id>` for a holder), `s:<shareKey>:<name>`. Share keys never
 * contain `:` (properties.md §1.4), so the name may.
 */
val FieldRef.fieldKey: FieldKey
    get() = when (this) {
        FieldRef.Title -> "title"
        FieldRef.Tags -> "tags"
        is FieldRef.Property -> "p:${typeId.value}:${path.joinToString(".") { it.value }}" +
            (holder?.let { "@" + it.joinToString(".") { id -> id.value } } ?: "")
        is FieldRef.Shared -> "s:$shareKey:$name"
    }

/** Parses a [FieldKey]; null if it isn't well-formed (D1 validation, `malformed`). */
fun parseFieldKey(key: FieldKey): FieldRef? {
    when {
        key == "title" -> return FieldRef.Title
        key == "tags" -> return FieldRef.Tags
        key.startsWith("p:") -> {
            val rest = key.substring(2)
            val typeEnd = rest.indexOf(':')
            if (typeEnd < 0) return null
            val typeId = rest.substring(0, typeEnd)
            val pathAndHolder = rest.substring(typeEnd + 1).split('@')
            if (pathAndHolder.size > 2) return null
            fun ids(text: String): List<PropertyId>? {
                val parts = text.split('.')
                if (parts.isEmpty() || parts.size > MAX_FIELD_PATH || parts.any { !isValidUuid(it) }) return null
                return parts.map(::PropertyId)
            }
            if (!isValidUuid(typeId)) return null
            val path = ids(pathAndHolder[0]) ?: return null
            val holder = if (pathAndHolder.size == 2) ids(pathAndHolder[1]) ?: return null else null
            return FieldRef.Property(TypeId(typeId), path, holder)
        }
        key.startsWith("s:") -> {
            val rest = key.substring(2)
            val separator = rest.indexOf(':')
            if (separator <= 0) return null
            val name = rest.substring(separator + 1)
            if (name.isEmpty() || name.length > 200 || name.any { it.isISOControl() }) return null
            return FieldRef.Shared(rest.substring(0, separator), name)
        }
        else -> return null
    }
}

/** Longest property path of a field: nesting of groups and type-valued properties (properties.md, 8 levels) twice. */
const val MAX_FIELD_PATH: Int = 16

/**
 * Code in the formula language as stored (D12, G20: plain text everywhere). [v] is the language version (D3.8); a
 * device that can't read a version shows the code as an error, never rewrites it.
 */
@Serializable
data class StoredCode(val text: String, val v: Int = LANGUAGE_VERSION) {
    companion object {
        val EMPTY: StoredCode = StoredCode("")
    }
}
