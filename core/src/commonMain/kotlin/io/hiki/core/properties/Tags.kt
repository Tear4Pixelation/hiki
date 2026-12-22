package io.hiki.core.properties

import io.hiki.core.model.ElementId
import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex

/*
 * The built-in tags (ui-properties.md B4): the reserved own property `n:tags`, a list of text. They are shown as the
 * `#tag #tag` line above the type chips, never as a property row.
 */

/** A tag as stored: trimmed, without leading `#`s. Empty if nothing is left. */
fun normalizeTag(tag: String): String = tag.trim().trimStart('#').trim()

/**
 * [tags] normalized, without blanks and duplicates (case-insensitive, the first spelling wins), order kept. Shared by
 * the planner and the display, so two devices that both added `Fantasy` show it once.
 */
fun distinctTags(tags: List<String>): List<String> {
    val seen = HashSet<String>()
    return tags.map(::normalizeTag).filter { it.isNotEmpty() && seen.add(it.lowercase()) }
}

/** The page's tags in display order (by position), deduplicated; empty if it has none. */
fun tagsOf(tree: PageValueTree): List<String> = tagsOfRows(tree.liveRows)

/**
 * [tagsOf] over one page's live rows (unique paths), without building a [PageValueTree]: the query index reads every
 * page's tags for its tag index (docs/databases.md G49), and a tree per page costs more than the tags.
 */
fun tagsOfRows(rows: Collection<PropertyValueRow>): List<String> {
    // TAGS_PATH is one segment (`n:tags`): compare segments, not whole paths (this runs for every row of every page).
    val tagsSegment = ReservedProperties.TAGS_PATH.segments.single()
    var isList = false
    val elements = ArrayList<PropertyValueRow>()
    for (row in rows) {
        if (row.deleted) continue
        val segments = row.path.segments
        when (segments.size) {
            1 -> if (segments[0] == tagsSegment) isList = row.value == PropertyValue.ListValue
            2 -> if (segments[1] is PathSegment.Element && segments[0] == tagsSegment) elements += row
        }
    }
    if (!isList) return emptyList()
    elements.sortWith(valueChildOrder)
    return distinctTags(elements.mapNotNull { (it.value as? PropertyValue.Text)?.text })
}

/**
 * Sets [pageId]'s tags to [tags] in one operation (ui-properties.md B4): deduplicated, order kept. Elements whose text
 * stays are kept (only moved if the order changed), the others are deleted, new ones created with [newElementId].
 * Creates the list if the page has none. Empty if nothing changes.
 */
fun planSetTags(
    pageId: PageId,
    tags: List<String>,
    pageRows: Collection<PropertyValueRow>,
    newElementId: () -> ElementId,
): List<Change> {
    val wanted = distinctTags(tags)
    val tree = PageValueTree(pageId, pageRows)
    val changes = ArrayList<Change>()
    val header = tree.live(ReservedProperties.TAGS_PATH)
    val existing = if (header?.value == PropertyValue.ListValue) {
        tree.children(ReservedProperties.TAGS_PATH).filter { it.path.last is PathSegment.Element }
    } else {
        emptyList()
    }
    if (header?.value != PropertyValue.ListValue) {
        if (wanted.isEmpty()) return emptyList()
        val stored = pageRows.firstOrNull { it.pageId == pageId && it.path == ReservedProperties.TAGS_PATH }
        changes += Change.ValueSet(pageId, ReservedProperties.TAGS_PATH, PropertyValue.ListValue, baseVersion = stored?.version ?: 0)
    }

    // Keep the first element of each wanted text; everything else goes.
    val unused = existing.toMutableList()
    val kept: List<PropertyValueRow?> = wanted.map { tag ->
        unused.firstOrNull { (it.value as? PropertyValue.Text)?.text?.let(::normalizeTag) == tag }?.also { unused.remove(it) }
    }
    for (row in unused) changes += Change.ValueDelete(pageId, row.path)

    val keptPositions = kept.mapNotNull { it?.position }
    val inOrder = keptPositions.size == kept.count { it != null } && keptPositions.zipWithNext().all { (first, second) -> first < second }
    if (inOrder) {
        // Insert new tags between their kept neighbours.
        var previous: FractionalIndex? = null
        for ((index, tag) in wanted.withIndex()) {
            val keptRow = kept[index]
            if (keptRow != null) {
                previous = keptRow.position
                continue
            }
            val next = kept.subList(index + 1, kept.size).firstNotNullOfOrNull { it?.position }
            val position = FractionalIndex.between(previous, next)
            changes += Change.ValueSet(pageId, ReservedProperties.TAGS_PATH.child(PathSegment.Element(newElementId())), PropertyValue.Text(tag), position)
            previous = position
        }
    } else {
        val positions = FractionalIndex.nBetween(null, null, wanted.size)
        for ((index, tag) in wanted.withIndex()) {
            val keptRow = kept[index]
            if (keptRow == null) {
                val path = ReservedProperties.TAGS_PATH.child(PathSegment.Element(newElementId()))
                changes += Change.ValueSet(pageId, path, PropertyValue.Text(tag), positions[index])
            } else if (keptRow.position != positions[index]) {
                changes += Change.ValueMove(pageId, keptRow.path, positions[index])
            }
        }
    }
    return changes
}
