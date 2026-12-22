package io.hiki.app.editor

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.hiki.app.data.KeyValueStorage
import io.hiki.core.model.BlockId

/**
 * The collapsed headings of this device (docs/editor.md §16), by block id: remembered across pages and restarts in the
 * device's storage, never synced (like the sidebar's expanded pages). Block ids are unique across pages, so one set
 * serves every page. In memory without a storage (tests, previews). Snapshot state: the editors recompose on changes.
 */
class HeadingFoldMemory(private val storage: KeyValueStorage? = null) {
    private var folded: Set<BlockId> by mutableStateOf(decode(storage?.read(KEY)))

    fun isFolded(blockId: BlockId): Boolean = blockId in folded

    /** True if nothing is folded on this device (lets the editor skip the fold pass). */
    val isEmpty: Boolean get() = folded.isEmpty()

    fun set(blockId: BlockId, collapsed: Boolean) {
        // The stored set, not the in-memory one: other web tabs share it, and writing this tab's older copy back would
        // undo their folds.
        val stored = storage?.let { decode(it.read(KEY)) } ?: folded
        val after = LinkedHashSet(stored).apply {
            remove(blockId)
            if (collapsed) add(blockId)
        }
        // The oldest folds go first once there are many (deleted headings are never cleaned up otherwise).
        val kept = if (after.size > MAX_REMEMBERED) after.drop(after.size - MAX_REMEMBERED).toSet() else after
        if (kept != stored) storage?.write(KEY, kept.joinToString(",") { it.value })
        folded = kept
    }

    private companion object {
        const val KEY = "editor.foldedHeadings"
        const val MAX_REMEMBERED = 5000

        fun decode(text: String?): Set<BlockId> =
            text?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.mapTo(LinkedHashSet()) { BlockId(it) }.orEmpty()
    }
}
