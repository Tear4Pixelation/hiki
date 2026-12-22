package io.hiki.core.properties

import io.hiki.core.model.PagePreviewOverride
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath

/** A preview item's value, as `resolvePageProperties` resolved it (ui-properties.md "Preview properties"). */
sealed interface PreviewValue {
    /** No live value: shown as `due missing`. */
    data object Missing : PreviewValue

    /** Explicitly empty: shown as `series empty`. */
    data object Empty : PreviewValue

    /** A value; a container's contents are its child rows (summaries are the UI's business). */
    data class Present(val row: PropertyValueRow) : PreviewValue

    /**
     * A computed property (docs/databases.md D5.4): never missing; its value comes from
     * `DatabaseEngine.observeComputed` at the item's path ("grade fx 2.3").
     */
    data object Computed : PreviewValue
}

/**
 * One property in the collapsed view. [property] is null for an own (ad-hoc) property. [name] is the property's own
 * name (the leaf: `num`); [label] is what the preview **shows**: the property's preview name if set ("KA number"),
 * else its name with its Group ancestors' (`ka.num`, proposed), else [name] (docs/properties.md §1.8).
 */
data class PreviewItem(
    val path: ValuePath,
    val name: String,
    val property: PropertyDefinition?,
    val value: PreviewValue,
    val label: String = name,
)

/** One type's line in the collapsed view: the type's name, then its preview properties in property order. */
data class PreviewLine(val typeId: TypeId, val items: List<PreviewItem>)

/** The collapsed properties view of one page (ui-properties.md B3): a line per type, then the "Own" line. */
data class PagePreview(val typeLines: List<PreviewLine>, val ownItems: List<PreviewItem>) {
    val isEmpty: Boolean get() = typeLines.isEmpty() && ownItems.isEmpty()
}

/**
 * The page's preview properties (ui-properties.md B3, pure): for each active type (in [PageProperties.activeTypes]
 * order) its live properties that the type previews (`preview`) unless this page hides them, plus those this page
 * shows; then the own top-level properties (including values kept from a removed type) this page shows. A type's
 * properties include its subproperties (docs/properties.md §1.8), in tree order (`ka`, `ka.num`, `title`), at their
 * full path. A Group property's group is never missing (§1.9): previewed, it is `Present` (a made-up `group` row
 * where none is stored), and a subproperty without a value is `Missing` whether or not its group's row is stored
 * ("KA number missing"). Each item's [PreviewItem.label] is what to show. A
 * type with nothing to preview gets no line. [overrides] are the page's override rows (others and removed ones are
 * ignored, as are overrides on paths that name nothing); an override may name a subproperty's path (proposed).
 */
fun resolvePreview(properties: PageProperties, overrides: Collection<PagePreviewOverride>, registry: TypeRegistry): PagePreview {
    val shown: Map<String, Boolean> = overrides
        .filter { it.pageId == properties.pageId && it.show != null }
        .associate { it.path.storageKey to it.show!! }
    val rowsByPath = HashMap<String, PropertyValueRow?>()
    fun index(entries: List<PropertyEntry>) {
        for (entry in entries) {
            rowsByPath[entry.path.storageKey] = entry.row
            index(entry.children)
        }
    }
    index(properties.entries)
    val typeLines = properties.activeTypes.mapNotNull { typeId ->
        val items = registry.liveDefinitions(typeId).mapNotNull { property ->
            val path = registry.slotPathOf(property.id) ?: return@mapNotNull null
            if (!(shown[path.storageKey] ?: property.preview)) return@mapNotNull null
            val value = if (property.isComputed) PreviewValue.Computed else previewValueOf(rowsByPath[path.storageKey])
            PreviewItem(path, property.name, property, value, registry.previewLabel(property.id))
        }
        if (items.isEmpty()) null else PreviewLine(typeId, items)
    }
    val ownItems = properties.entries
        .filter { it.isAdHoc && shown[it.path.storageKey] == true }
        .map { PreviewItem(it.path, it.name, null, previewValueOf(it.row)) }
    return PagePreview(typeLines, ownItems)
}

private fun previewValueOf(row: PropertyValueRow?): PreviewValue = when {
    row == null -> PreviewValue.Missing
    row.value == PropertyValue.Empty -> PreviewValue.Empty
    else -> PreviewValue.Present(row)
}
