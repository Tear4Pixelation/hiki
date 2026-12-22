package io.hiki.core.operations

import io.hiki.core.model.DeviceId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.ValuePath
import io.hiki.core.properties.PropertyLimits

/**
 * The server's conflict rule for property values (docs/properties.md §4.2), the counterpart of [detectTextConflict]:
 * a `value.set` made without seeing a newer write by another device overwrites a live, non-empty **text** value that
 * a person wrote (not a bulk change) with something else. Other kinds are last writer wins without a copy.
 */
fun detectValueConflict(row: PropertyValueRow, set: Change.ValueSet, editingDeviceId: DeviceId): Boolean {
    val overwritten = row.value as? PropertyValue.Text ?: return false
    return !row.deleted && row.bulkMark == null && row.version > set.baseVersion && row.deviceId != editingDeviceId &&
        overwritten.text.isNotEmpty() && row.value != set.value
}

/**
 * The change the server appends after a conflicting value write: a new ad-hoc text property
 * `⚠ Conflict copy from Anna: <name>` ([conflictCopyPrefix] of [author], who wrote the overwritten value; the
 * unnamed `⚠ Conflict copy: <name>` when no name is known) at the page's top level holding the overwritten text, with
 * ` (2)`, ` (3)`, … if that name is taken. [overwritten] is the row before the write; [takenNames] collects names
 * already used by copies of the same server operation.
 */
suspend fun valueConflictCopyChange(view: RowReader, overwritten: PropertyValueRow, author: String?, takenNames: MutableSet<String>): Change.ValueSet {
    val text = (overwritten.value as PropertyValue.Text).text
    val base = (conflictCopyPrefix(author) + displayName(view, overwritten.path)).take(PropertyLimits.MAX_NAME_LENGTH - SUFFIX_ROOM).trimEnd()
    var candidate = base
    var number = 2
    while (candidate in takenNames || view.value(overwritten.pageId, ValuePath.of(PathSegment.Name(candidate)))?.deleted == false) {
        candidate = "$base ($number)"
        number++
    }
    takenNames += candidate
    return Change.ValueSet(overwritten.pageId, ValuePath.of(PathSegment.Name(candidate)), PropertyValue.Text(text))
}

/** Room for a ` (n)` suffix within the name limit. */
private const val SUFFIX_ROOM = 8

/** A readable name for a value: its property's name, with ` item` for list elements. */
private suspend fun displayName(view: RowReader, path: ValuePath): String {
    val named = path.segments.lastOrNull { it !is PathSegment.Element }
    val name = when (named) {
        is PathSegment.Name -> named.name
        is PathSegment.Shared -> named.name
        is PathSegment.Property -> view.property(named.propertyId)?.name ?: "value"
        else -> "value"
    }
    return if (path.last is PathSegment.Element) "$name item" else name
}
