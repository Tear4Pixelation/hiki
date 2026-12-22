package io.hiki.core.iterations

import io.hiki.core.databases.DatabaseConfig
import io.hiki.core.databases.parseDatabaseBlock
import io.hiki.core.model.Block
import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.model.blockOrder
import io.hiki.core.model.pageOrder
import io.hiki.core.operations.HikiJson
import io.hiki.core.operations.TreeReader

/**
 * Builds a [Snapshot] of one page from a state (docs/iterations.md §2.2, §6): materialized values only. The server
 * runs it on its confirmed state inside the transaction that applies `page.saveIteration`; a device runs it on its
 * local state to diff "now". Pure apart from reading [TreeReader].
 *
 * Database rows come from [FrozenRowSource] (the server's query engine as the author, §8.2); without one, database
 * blocks are captured by their setup only.
 */
object SnapshotCapture {
    /** Captures the frozen row table of one database block; null = not captured. */
    fun interface FrozenRowSource {
        suspend fun rows(block: Block, config: DatabaseConfig, budget: Int): SnapshotDatabase?
    }

    /** Null when the page doesn't exist. */
    suspend fun capture(
        reader: TreeReader,
        pageId: PageId,
        atSequence: Long = 0,
        capturedAt: Long = 0,
        rows: FrozenRowSource? = null,
    ): Snapshot? {
        val page = reader.page(pageId) ?: return null
        val blocks = reader.blocksOfPage(pageId).filter { !it.deleted }.sortedWith(blockOrder)
        val memberships = reader.membershipsOfPage(pageId).filter { !it.deleted }
            .sortedWith(compareBy<io.hiki.core.model.TypeMembership, String?>(nullsFirst()) { it.position?.key }.thenBy { it.typeId.value })
        val types = memberships.mapNotNull { membership ->
            val type = reader.type(membership.typeId)?.takeIf { !it.deleted } ?: return@mapNotNull null
            SnapshotType(type.id.value, type.name)
        }
        val definitions = HashMap<PropertyId, PropertyDefinition?>()
        suspend fun definition(propertyId: PropertyId): PropertyDefinition? =
            definitions.getOrPut(propertyId) { reader.property(propertyId) }
        val values = reader.valuesOfPage(pageId).filter { !it.deleted }
            .sortedWith(compareBy<PropertyValueRow> { it.path.depth }.thenBy { it.position?.key ?: "" }.thenBy { it.path.storageKey })
        val properties = values.map { row -> property(row, definition = row.propertyId?.let { definition(it) }) }
        val subpages = reader.childPages(pageId).filter { !it.deleted && !it.isTypeDescription }.sortedWith(pageOrder)
            .map { SnapshotSubpage(it.id, it.title) }
        val databases = ArrayList<SnapshotDatabase>()
        if (rows != null) {
            var budget = IterationLimits.MAX_ROWS_PER_ITERATION
            for (block in blocks) {
                val config = parseDatabaseBlock(block.text) ?: continue
                val table = rows.rows(block, config, minOf(budget, IterationLimits.MAX_ROWS_PER_DATABASE)) ?: continue
                budget = (budget - table.rows.size).coerceAtLeast(0)
                databases += table
            }
        }
        return Snapshot(
            pageId = pageId,
            title = page.title,
            layout = page.layout,
            types = types,
            properties = properties,
            blocks = blocks.map { SnapshotBlock(it.id, it.text, it.canvas) },
            subpages = subpages,
            databases = databases,
            atSequence = atSequence,
            capturedAt = capturedAt,
        )
    }

    /** One stored value as a [SnapshotProperty]. */
    fun property(row: PropertyValueRow, definition: PropertyDefinition?): SnapshotProperty {
        val name = definition?.name ?: nameOf(row.path)
        val kind = definition?.valueType?.let(::kindName) ?: row.declaredType?.let(::kindName) ?: row.value.valueKind.name.lowercase()
        return SnapshotProperty(
            path = row.path.storageKey,
            propertyId = row.propertyId?.value,
            name = name,
            kind = kind,
            raw = encodeValue(row.value),
            display = display(row.value, definition?.valueType ?: row.declaredType),
            computed = false,
            position = row.position?.key,
        )
    }

    private fun nameOf(path: ValuePath): String = when (val segment = path.last) {
        is PathSegment.Name -> segment.name
        is PathSegment.Shared -> segment.name
        is PathSegment.Element -> "Item"
        is PathSegment.Property -> "Property"
        null -> ""
    }

    /**
     * The value path a frozen column's field ([SnapshotColumn.key]) writes on a row page, for restoring row values;
     * null for titles, tags, nested and held fields, and computed or deleted properties.
     */
    suspend fun columnPath(key: String, reader: TreeReader): ValuePath? = when (val field = io.hiki.core.databases.parseFieldKey(key)) {
        is io.hiki.core.databases.FieldRef.Property -> {
            if (field.holder != null || field.path.size != 1) {
                null
            } else {
                reader.property(field.path.single())?.takeIf { !it.deleted && !it.isComputed }?.let { ValuePath.of(it.slotSegment) }
            }
        }
        is io.hiki.core.databases.FieldRef.Shared -> ValuePath.of(PathSegment.Shared(field.name, field.shareKey))
        else -> null
    }

    fun kindName(type: ValueType): String = when (type) {
        ValueType.Text -> "text"
        ValueType.Number -> "number"
        ValueType.Checkbox -> "checkbox"
        ValueType.Date -> "date"
        ValueType.DateTime -> "dateTime"
        is ValueType.Select -> "select"
        ValueType.Tag -> "tag"
        is ValueType.ListOf -> "list"
        is ValueType.TypeRef -> "instance"
        ValueType.Group -> "group"
        ValueType.Computed -> "formula"
    }

    fun encodeValue(value: PropertyValue): String = HikiJson.client.encodeToString(PropertyValue.serializer(), value)

    fun decodeValue(raw: String?): PropertyValue? =
        raw?.let { runCatching { HikiJson.client.decodeFromString(PropertyValue.serializer(), it) }.getOrNull() }

    /** What the live page would show for [value] (choice labels for selects; containers show nothing themselves). */
    fun display(value: PropertyValue, type: ValueType?): String = when (value) {
        is PropertyValue.Text -> value.text
        is PropertyValue.Number -> value.number
        is PropertyValue.Checkbox -> if (value.checked) "Yes" else "No"
        is PropertyValue.Date -> value.date
        is PropertyValue.DateTime -> value.dateTime
        is PropertyValue.Select -> (type as? ValueType.Select)?.choices?.firstOrNull { it.id == value.choiceId }?.label ?: "—"
        is PropertyValue.Tag -> "#" + value.tag
        PropertyValue.Empty -> "—"
        PropertyValue.Group, PropertyValue.ListValue, is PropertyValue.Instance -> ""
    }
}
