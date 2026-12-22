package io.hiki.app.editor

import io.hiki.core.text.BlockText
import io.hiki.core.text.CaretSide
import io.hiki.core.text.CharId
import androidx.compose.ui.text.TextRange as FieldRange

/**
 * How the active field follows remote edits (docs/rtc.md §4.3): the field shows the text of one [BlockText] and is
 * patched to another state of the same block (one that holds the same character ids plus remote edits) with minimal
 * range replaces, and its selection is mapped through the ids, never kept at its old offsets.
 */
internal object RemoteTextPatch {
    /** Replace `start until end` of the old text by [text]. */
    data class Hunk(val start: Int, val end: Int, val text: String)

    /** Above this many characters between the common prefix and suffix, the middle is replaced as one hunk. */
    private const val MAX_MIDDLE = 4_096

    /**
     * The replaces that turn [old]'s text into [new]'s, in ascending order and non-overlapping (apply them back to
     * front). Characters both states show (by id) are kept; between them, what [old] shows alone is replaced by what
     * [new] shows alone. Ids are never reordered by the CRDT, so the shared characters are in the same order in both.
     */
    fun hunks(old: BlockText, new: BlockText): List<Hunk> {
        val oldText = old.text
        val newText = new.text
        if (oldText == newText) return emptyList()
        val shorter = minOf(oldText.length, newText.length)
        var prefix = 0
        while (prefix < shorter && oldText[prefix] == newText[prefix]) prefix++
        if (prefix > 0 && oldText[prefix - 1].isHighSurrogate()) prefix--
        var suffix = 0
        val maxSuffix = shorter - prefix
        while (suffix < maxSuffix && oldText[oldText.length - 1 - suffix] == newText[newText.length - 1 - suffix]) suffix++
        if (suffix > 0 && oldText[oldText.length - suffix].isLowSurrogate()) suffix--
        val oldEnd = oldText.length - suffix
        val newEnd = newText.length - suffix
        if (oldEnd - prefix > MAX_MIDDLE || newEnd - prefix > MAX_MIDDLE) {
            return listOf(Hunk(prefix, oldEnd, newText.substring(prefix, newEnd)))
        }
        val oldIds = (prefix until oldEnd).map(old::idAt)
        val newIds = (prefix until newEnd).map(new::idAt)
        val oldIdSet = oldIds.toHashSet()
        val newIdSet = newIds.toHashSet()
        val result = ArrayList<Hunk>()
        var oldIndex = 0
        var newIndex = 0
        while (oldIndex < oldIds.size || newIndex < newIds.size) {
            if (oldIndex < oldIds.size && newIndex < newIds.size && oldIds[oldIndex] == newIds[newIndex]) {
                oldIndex++
                newIndex++
                continue
            }
            val oldStart = oldIndex
            val newStart = newIndex
            while (oldIndex < oldIds.size && oldIds[oldIndex] !in newIdSet) oldIndex++
            while (newIndex < newIds.size && newIds[newIndex] !in oldIdSet) newIndex++
            if (oldIndex == oldStart && newIndex == newStart) {
                // Not the same order after all (never for one block's states): replace the rest in one go.
                oldIndex = oldIds.size
                newIndex = newIds.size
            }
            result.add(Hunk(prefix + oldStart, prefix + oldIndex, newText.substring(prefix + newStart, prefix + newIndex)))
        }
        return result
    }

    /**
     * [selection] of a field showing [old], mapped to [new] by character ids: a caret sticks to the character before
     * it (text inserted right at it by someone else goes after it), a selection keeps exactly the characters it held
     * that are still there, and its direction is kept. A deleted character collapses to where it was.
     */
    fun mapSelection(old: BlockText, new: BlockText, selection: FieldRange): FieldRange {
        val mappedEnd = mapOffset(old, new, selection.max, stickToPrevious = true)
        val mappedStart = if (selection.collapsed) mappedEnd else mapOffset(old, new, selection.min, stickToPrevious = false).coerceAtMost(mappedEnd)
        return if (selection.reversed) FieldRange(mappedEnd, mappedStart) else FieldRange(mappedStart, mappedEnd)
    }

    private fun mapOffset(old: BlockText, new: BlockText, offset: Int, stickToPrevious: Boolean): Int {
        val clamped = offset.coerceIn(0, old.length)
        val anchor: Pair<CharId, CaretSide>? = when {
            old.length == 0 -> null
            (stickToPrevious && clamped > 0) || clamped == old.length -> old.idAt(clamped - 1) to CaretSide.After
            else -> old.idAt(clamped) to CaretSide.Before
        }
        val mapped = anchor?.let { (id, side) -> new.indexOf(id, side) }
        return (mapped ?: clamped).coerceIn(0, new.length)
    }
}
