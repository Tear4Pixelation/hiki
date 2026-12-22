package io.hiki.core.databases

import io.hiki.core.model.PropertyId
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValueType
import io.hiki.core.model.shareKey
import io.hiki.core.properties.TypeRegistry

/**
 * One "Group by ▸ Matching page" entry (VISION §4, G3, G21): the pages of [typeId] whose Tag property [propertyId] is
 * among a row's tags, e.g. "Subject (whose subjectTag is in tags)" with [typeName] "Subject" and [propertyName]
 * "subjectTag". [groupKey] is what the builder stores; `BuilderQuery.toCode` prints
 * `.group(pages(Subject).filter(s -> s.subjectTag in it.tags()))` (`?: "label"` with a fallback).
 */
data class MatchingPageOption(val typeId: TypeId, val propertyId: PropertyId, val typeName: String, val propertyName: String) {
    fun groupKey(fallback: String? = null): GroupKey.MatchingPage = GroupKey.MatchingPage(typeId, propertyId, fallback)
}

/**
 * What the builder offers under "Group by ▸ Matching page" (ui-databases.md "What a table can group by"): every live
 * top-level `Tag` property of every live type, whether or not the type is a source of the view; by type name (ignoring
 * case), then the type's property order. **Proposed** (G21): only single Tag properties (a `[Tag]` list can't be
 * written as `s.p in it.tags()`), only top-level ones (`MatchingPage` names one property, not a path). A query that
 * matches on a Text property still reads back into the builder (`fromAst` accepts it); it just isn't offered.
 */
fun matchingPageOptions(registry: TypeRegistry): List<MatchingPageOption> =
    registry.allTypes
        .filter { !it.deleted }
        .sortedWith(compareBy({ it.name.lowercase() }, { it.id.value }))
        .flatMap { type ->
            registry.liveDefinitions(type.id)
                .filter { it.parentId == null && it.valueType == ValueType.Tag }
                .map { MatchingPageOption(type.id, it.id, type.name, it.name) }
        }

/**
 * Whether [field] holds `Tag` values (G21): the builder's value menu then offers the workspace's tags (like `tags has`)
 * instead of a text field. Its operators are the text ones ([fieldKind] is [FieldKind.Text]).
 */
fun isTagField(field: FieldRef, registry: TypeRegistry): Boolean = when (field) {
    FieldRef.Title, FieldRef.Tags -> false
    is FieldRef.Property -> registry.property(field.path.last())?.valueType == ValueType.Tag
    is FieldRef.Shared -> field.shareKey == ValueType.Tag.shareKey
}
