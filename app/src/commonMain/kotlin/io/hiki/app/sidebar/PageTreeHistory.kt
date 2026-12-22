package io.hiki.app.sidebar

import kotlinx.coroutines.flow.StateFlow

// UI-side view of the workspace (sidebar) undo stack, also used for the page editor's per-page stack. Maps onto core's UndoManager (docs/operations.md
// §4): `undo()`/`redo()` either apply a group or return an `UndoConflict` that lists the affected entities
// and what changed; "Undo anyway" applies the group ignoring the preconditions, "Cancel" keeps it.

/** Undo and redo for the page tree (the workspace scope of docs/operations.md §4). */
interface PageTreeHistory {
    val canUndo: StateFlow<Boolean>
    val canRedo: StateFlow<Boolean>

    /** Undoes the newest group, unless a precondition fails: then nothing changes. */
    suspend fun undo(): HistoryOutcome

    /** Redoes the newest undone group, unless a precondition fails: then nothing changes. */
    suspend fun redo(): HistoryOutcome

    /**
     * Applies the group of [conflict] ignoring its preconditions ("Undo anyway"). The values it overwrites
     * are captured, so the forced step can itself be reverted (redo after a forced undo, and vice versa).
     * Returns [HistoryOutcome.Nothing] if the history changed since the conflict was reported.
     */
    suspend fun applyAnyway(conflict: HistoryConflict): HistoryOutcome
}

enum class HistoryDirection { Undo, Redo }

sealed interface HistoryOutcome {
    /**
     * The group was applied. [subjectPageId] is the page it was mainly about (e.g. to reveal it); [label] names the step
     * when its maker gave one (database edits: "Undone: Edit grade" / "Redone: …", databases.md D10.1).
     */
    data class Applied(val direction: HistoryDirection, val subjectPageId: PageId?, val label: String? = null) : HistoryOutcome

    /** Preconditions failed; nothing was applied. */
    data class Conflict(val conflict: HistoryConflict) : HistoryOutcome

    /** The stack was empty (or stale). */
    data object Nothing : HistoryOutcome
}

/**
 * An undo (or redo) whose preconditions no longer hold because another device changed the pages involved
 * after the local change. [groupSerial] identifies the stack entry, so "Undo anyway" applies exactly the
 * group the user saw in the dialog.
 */
data class HistoryConflict(
    val direction: HistoryDirection,
    val changes: List<RemoteChange>,
    val groupSerial: Long,
    /** Set for the page editor's history (the page's own undo scope); null for the page tree. */
    val editedPageId: PageId? = null,
)

/** What changed on another device, per page. */
data class RemoteChange(
    val pageId: PageId,
    /** The page's title as of the local change (what the user knows it as). */
    val titleAtLocalChange: String,
    val aspect: ChangedAspect,
    /** For [ChangedAspect.Title]: the new title. */
    val newTitle: String? = null,
)

enum class ChangedAspect {
    Title,
    Position,

    /** Expected in the tree, but it was moved to the trash. */
    Trashed,

    /** Expected in the trash, but it was restored. */
    Restored,

    /** The undo can no longer be applied at all, e.g. moving the page back would now create a cycle. */
    NoLongerApplicable,

    /** The page's content (its blocks) was edited, moved or deleted (the page editor's history). */
    ContentEdited,
}
