package io.hiki.core.databases

import io.hiki.core.model.PropertyId
import io.hiki.core.model.TypeId

/**
 * What a database config names by id (docs/accounts.md A16, A20): the types and properties of its fields
 * (`FieldRef.Property` in columns, footer cells, footer splits and group headers) and the saved views its slots show.
 * Query code names types by name, which the device resolves over its own replica (closed world, A23); it is not a
 * reference here.
 */
data class ConfigReferences(
    val typeIds: Set<TypeId> = emptySet(),
    val propertyIds: Set<PropertyId> = emptySet(),
    val savedViewIds: Set<SavedViewId> = emptySet(),
) {
    operator fun plus(other: ConfigReferences): ConfigReferences = ConfigReferences(
        typeIds + other.typeIds,
        propertyIds + other.propertyIds,
        savedViewIds + other.savedViewIds,
    )

    val isEmpty: Boolean get() = typeIds.isEmpty() && propertyIds.isEmpty() && savedViewIds.isEmpty()

    companion object {
        val NONE: ConfigReferences = ConfigReferences()
    }
}

/** Every reference of a database block's [config], deleted slots included (a restore brings them back). */
fun configReferences(config: DatabaseConfig): ConfigReferences =
    config.views.values.fold(ConfigReferences.NONE) { references, slot -> references + slotReferences(slot) }

fun slotReferences(slot: ViewSlot): ConfigReferences = when (slot) {
    is ViewSlot.Local -> viewReferences(slot.view)
    is ViewSlot.Saved -> ConfigReferences(savedViewIds = setOf(slot.savedViewId))
}

/** The fields a view names: its columns, footer cells (and their splits) and group header fields. */
fun viewReferences(view: ViewConfig): ConfigReferences {
    val fields = ArrayList<FieldRef>()
    view.columns.keys.mapNotNullTo(fields, ::parseFieldKey)
    for ((key, cell) in view.footerCells) {
        parseFieldKey(key)?.let(fields::add)
        if (cell is FooterCell.Preset) cell.splitBy?.let(fields::add)
    }
    (view.groupHeader as? GroupHeaderConfig.Fields)?.let { fields += it.fields }
    view.board?.columns?.let(::parseFieldKey)?.let(fields::add)
    return fieldReferences(fields)
}

fun fieldReferences(fields: Collection<FieldRef>): ConfigReferences {
    val typeIds = LinkedHashSet<TypeId>()
    val propertyIds = LinkedHashSet<PropertyId>()
    for (field in fields) {
        if (field !is FieldRef.Property) continue
        typeIds += field.typeId
        propertyIds += field.path
        field.holder?.let { propertyIds += it }
    }
    return ConfigReferences(typeIds, propertyIds)
}

/** The references of a database block's text; none for any other block or a config this build can't read. */
fun blockTextReferences(text: String): ConfigReferences =
    if (isDatabaseBlockText(text)) parseDatabaseBlock(text)?.let(::configReferences) ?: ConfigReferences.NONE else ConfigReferences.NONE

/**
 * What a database block's [text] contributes to a guest's schema closure and to the saved views shown on its page
 * (docs/accounts.md A16 rule 3): its live slots only, unless [io.hiki.core.access.AccessDisclosure.CLOSURE_COUNTS_DELETED_SLOTS]
 * (G25) says deleted slots count too. Footprints keep using [blockTextReferences] (every slot: writing a reference
 * needs the right to it, wherever it sits).
 */
fun blockClosureReferences(text: String): ConfigReferences {
    if (!isDatabaseBlockText(text)) return ConfigReferences.NONE
    val config = parseDatabaseBlock(text) ?: return ConfigReferences.NONE
    if (io.hiki.core.access.AccessDisclosure.CLOSURE_COUNTS_DELETED_SLOTS) return configReferences(config)
    return config.views.values.filter { !it.deleted }.fold(ConfigReferences.NONE) { references, slot -> references + slotReferences(slot) }
}

/** The references of a saved view's config text; none if this build can't read it. */
fun savedViewReferences(config: String): ConfigReferences =
    parseSavedViewConfig(config)?.let(::viewReferences) ?: ConfigReferences.NONE

/**
 * The references a `database.set` of [field] to [value] adds: a whole slot, a column or footer cell key (and a footer
 * split), group header fields. A value this build can't decode names nothing (apply rejects it as `malformed`).
 */
fun fieldValueReferences(field: DatabaseField, value: kotlinx.serialization.json.JsonElement?): ConfigReferences {
    fun <Decoded> decoded(serializer: kotlinx.serialization.KSerializer<Decoded>): Decoded? =
        value?.let { runCatching { DatabaseJson.decodeFromJsonElement(serializer, it) }.getOrNull() }
    return when (field) {
        is DatabaseField.Slot -> decoded(ViewSlot.serializer())?.let(::slotReferences) ?: ConfigReferences.NONE
        is DatabaseField.View -> viewFieldReferences(field.field, value)
        DatabaseField.Height, is DatabaseField.SlotPosition, is DatabaseField.SlotDeleted -> ConfigReferences.NONE
    }
}

/** The references a set of one view [field] to [value] adds (a database block's local view, or a saved view). */
fun viewFieldReferences(field: ViewField, value: kotlinx.serialization.json.JsonElement?): ConfigReferences {
    fun <Decoded> decoded(serializer: kotlinx.serialization.KSerializer<Decoded>): Decoded? =
        value?.let { runCatching { DatabaseJson.decodeFromJsonElement(serializer, it) }.getOrNull() }
    return when (field) {
        is ViewField.Column -> fieldReferences(listOfNotNull(parseFieldKey(field.key)))
        is ViewField.FooterCell -> {
            val split = (decoded(FooterCell.serializer()) as? FooterCell.Preset)?.splitBy
            fieldReferences(listOfNotNull(parseFieldKey(field.key), split))
        }
        ViewField.GroupHeader -> fieldReferences((decoded(GroupHeaderConfig.serializer()) as? GroupHeaderConfig.Fields)?.fields.orEmpty())
        ViewField.Board -> fieldReferences(listOfNotNull(decoded(BoardOptions.serializer())?.columns?.let(::parseFieldKey)))
        ViewField.Name, ViewField.Kind, ViewField.Query, ViewField.RowMode, ViewField.ShowIncomplete, ViewField.Footer,
        ViewField.GroupFooter, ViewField.BoardColumnOrder,
        -> ConfigReferences.NONE
    }
}
