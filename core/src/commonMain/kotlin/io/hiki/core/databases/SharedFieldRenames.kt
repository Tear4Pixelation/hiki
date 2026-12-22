package io.hiki.core.databases

import io.hiki.core.lang.SchemaRename
import io.hiki.core.model.BlockId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.SavedView
import io.hiki.core.operations.Change
import io.hiki.core.properties.TypeRegistry
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/**
 * Where a [Change.RenameSharedField] rewrites view configs (G22): every local view of a database block (tombstoned ones
 * too, so undoing their removal brings back working columns), or one saved view (D11).
 */
@Serializable
sealed interface SharedFieldTarget {
    @Serializable @SerialName("block")
    data class Block(val blockId: BlockId) : SharedFieldTarget

    @Serializable @SerialName("savedView")
    data class SavedView(val savedViewId: SavedViewId) : SharedFieldTarget
}

/**
 * G22: [view] with the shared field `s:<shareKey>:<from>` renamed to `s:<shareKey>:<to>` — its column and footer
 * cell, and unless [keep], every footer cell's split and the group header's fields. A column or footer cell already at
 * the new key stays (nothing is overwritten) and the old one goes. [keep] (another shareable property still reads the
 * old key): the column and footer cell are copied, the old ones stay. The same view if nothing names the old key.
 */
fun renameSharedField(view: ViewConfig, shareKey: String, from: String, to: String, keep: Boolean): ViewConfig {
    if (from == to) return view
    val old = FieldRef.Shared(shareKey, from)
    val new = FieldRef.Shared(shareKey, to)
    val oldKey = old.fieldKey
    val newKey = new.fieldKey
    var columns = view.columns
    columns[oldKey]?.let { column ->
        if (newKey !in columns) columns = columns + (newKey to column)
        if (!keep) columns = columns - oldKey
    }
    var footerCells = view.footerCells
    footerCells[oldKey]?.let { cell ->
        if (newKey !in footerCells) footerCells = footerCells + (newKey to cell)
        if (!keep) footerCells = footerCells - oldKey
    }
    var groupHeader = view.groupHeader
    if (!keep) {
        footerCells = footerCells.mapValues { (_, cell) ->
            if (cell is FooterCell.Preset && cell.splitBy == old) cell.copy(splitBy = new) else cell
        }
        val header = groupHeader
        if (header is GroupHeaderConfig.Fields && old in header.fields) {
            groupHeader = GroupHeaderConfig.Fields(header.fields.map { if (it == old) new else it }.distinct())
        }
    }
    return view.copy(columns = columns, footerCells = footerCells, groupHeader = groupHeader)
}

/** True if [view] names the shared field `s:<shareKey>:<name>` anywhere [renameSharedField] looks. */
fun mentionsSharedField(view: ViewConfig, shareKey: String, name: String): Boolean {
    val field = FieldRef.Shared(shareKey, name)
    val key = field.fieldKey
    return key in view.columns || key in view.footerCells ||
        view.footerCells.values.any { it is FooterCell.Preset && it.splitBy == field } ||
        (view.groupHeader as? GroupHeaderConfig.Fields)?.fields?.contains(field) == true
}

/**
 * The view fields [renameSharedField] writes, as field-level sets (each value canonical JSON, null: removed): what the
 * change's inverse sets back with `database.set` / `savedView.set` (G22).
 */
fun sharedFieldRenameWrites(before: ViewConfig, after: ViewConfig): List<Pair<ViewField, JsonElement?>> {
    val writes = ArrayList<Pair<ViewField, JsonElement?>>()
    for (key in (before.columns.keys + after.columns.keys).sorted()) {
        if (before.columns[key] != after.columns[key]) writes += ViewField.Column(key) to viewFieldValue(after, ViewField.Column(key))
    }
    for (key in (before.footerCells.keys + after.footerCells.keys).sorted()) {
        if (before.footerCells[key] != after.footerCells[key]) writes += ViewField.FooterCell(key) to viewFieldValue(after, ViewField.FooterCell(key))
    }
    if (before.groupHeader != after.groupHeader) writes += ViewField.GroupHeader to viewFieldValue(after, ViewField.GroupHeader)
    return writes
}

/** Well-formedness of a [Change.RenameSharedField] on its own (D1.3: the same on every replica); null if fine. */
fun validateSharedFieldRename(change: Change.RenameSharedField): String? {
    val key = change.shareKey
    if (key.isEmpty() || key.length > 200 || ':' in key || key.any { it.isISOControl() }) return "bad share key"
    for (name in listOf(change.from, change.to)) {
        if (name.isEmpty() || name.length > 200 || name.any { it.isISOControl() }) return "bad property name"
    }
    return null
}

/** One shareable property's rename as the shared fields see it: `s:<shareKey>:<from>` → `s:<shareKey>:<to>`. */
private data class SharedRename(val shareKey: String, val from: String, val to: String, val keep: Boolean)

private fun sharedSlot(property: PropertyDefinition): PathSegment.Shared? =
    if (property.isShareable) property.slotSegment as? PathSegment.Shared else null

/**
 * The shared-field renames of [renames] (property renames of shareable properties), judged against [before].
 * [keep]: true where another live shareable property of [before] still reads the old key after the renames.
 */
private fun sharedRenamesOf(renames: List<SchemaRename>, before: TypeRegistry): List<SharedRename> {
    val renamed = renames.filterIsInstance<SchemaRename.PropertyRenamed>().associate { it.propertyId to it.name }
    val result = LinkedHashSet<SharedRename>()
    for ((propertyId, name) in renamed) {
        val property = before.property(propertyId) ?: continue
        val slot = sharedSlot(property) ?: continue
        if (slot.name == name) continue
        val keep = before.allProperties.any { other ->
            !other.deleted && other.id !in renamed && sharedSlot(other)?.let { it.shareKey == slot.shareKey && it.name == slot.name } == true
        }
        result += SharedRename(slot.shareKey, slot.name, name, keep)
    }
    return result.toList()
}

private fun changesFor(
    sharedRenames: List<SharedRename>,
    blocks: List<DatabaseBlockSource>,
    savedViews: Collection<SavedView>,
): List<Change.RenameSharedField> {
    if (sharedRenames.isEmpty()) return emptyList()
    val changes = ArrayList<Change.RenameSharedField>()
    for (block in blocks.sortedBy { it.blockId.value }) {
        val views = parseDatabaseBlock(block.text)?.views?.values?.mapNotNull { (it as? ViewSlot.Local)?.view }.orEmpty()
        for (rename in sharedRenames) {
            if (views.any { mentionsSharedField(it, rename.shareKey, rename.from) }) {
                changes += Change.RenameSharedField(SharedFieldTarget.Block(block.blockId), rename.shareKey, rename.from, rename.to, rename.keep)
            }
        }
    }
    for (savedView in savedViews.sortedBy { it.id.value }) {
        val view = parseSavedViewConfig(savedView.config) ?: continue
        for (rename in sharedRenames) {
            if (mentionsSharedField(view, rename.shareKey, rename.from)) {
                changes += Change.RenameSharedField(SharedFieldTarget.SavedView(savedView.id), rename.shareKey, rename.from, rename.to, rename.keep)
            }
        }
    }
    return changes
}

/**
 * G22: the `view.renameSharedField`s that make every database block in [blocks] and saved view in [savedViews] follow
 * the renames of shareable properties among [renames] (whose values move from `s:<key>:<old>` to `s:<key>:<new>`,
 * `property.renameWithValues`): columns, footer cells, footer splits and group header fields. To go into the rename's
 * operation (one undo step); [before] is the registry **before** the renames. Each is a compare-and-set on the old
 * key at apply time, so a concurrent edit ordered first moves with it; one ordered after is fixed by
 * [planSharedFieldFollowUps]. [planFormulaRewrites] already includes the ones for its blocks.
 */
fun planSharedFieldRenames(
    blocks: List<DatabaseBlockSource>,
    savedViews: Collection<SavedView>,
    before: TypeRegistry,
    renames: List<SchemaRename>,
): List<Change.RenameSharedField> = changesFor(sharedRenamesOf(renames, before), blocks, savedViews)

/**
 * G22 after a sync race: a shareable property was renamed by [pulled] (another device, or this device's re-applied
 * rename) and a view still names its old shared key `s:<key>:<old>` that nothing reads any more (an edit ordered after
 * the rename re-created it). Renames it to the property's current name, as a compare-and-set: every device that runs
 * this plans the same changes; only the first to reach the server writes. An old key another property still reads is
 * left alone. [current]: the registry now.
 */
fun planSharedFieldFollowUps(
    blocks: List<DatabaseBlockSource>,
    savedViews: Collection<SavedView>,
    current: TypeRegistry,
    pulled: PulledRenames,
): List<Change.RenameSharedField> {
    val renames = pulled.renames.filterIsInstance<SchemaRename.PropertyRenamed>().mapNotNull { rename ->
        val old = pulled.before.property(rename.propertyId)?.let(::sharedSlot) ?: return@mapNotNull null
        val now = current.property(rename.propertyId)?.let(::sharedSlot) ?: return@mapNotNull null
        if (now.shareKey != old.shareKey || now.name == old.name) return@mapNotNull null
        val stillRead = current.allProperties.any { other ->
            !other.deleted && sharedSlot(other)?.let { it.shareKey == old.shareKey && it.name == old.name } == true
        }
        if (stillRead) null else SharedRename(old.shareKey, old.name, now.name, keep = false)
    }.distinct()
    return changesFor(renames, blocks, savedViews)
}

/** True if [pulled] renames a shareable property: only then can [planSharedFieldFollowUps] find anything (a cheap pre-check). */
fun sharedFieldRenamesPossible(pulled: PulledRenames): Boolean =
    pulled.renames.any { rename -> rename is SchemaRename.PropertyRenamed && pulled.before.property(rename.propertyId)?.let(::sharedSlot) != null }
