package io.hiki.core.sync

import io.hiki.core.operations.Change
import io.hiki.core.operations.Operation

/**
 * What a workspace at its storage quota still accepts (deploy.md D2 "When a workspace is full", A35), shared by the
 * server's push check and the client's outbox, so both draw the line in the same place.
 *
 * **Accepted when full:** operations whose every change only marks something deleted or clears a field, and purges.
 * Such a change rewrites one existing row in place with the same columns (a flag, or a value set to null): it adds no
 * row and makes no row longer, so the workspace's stored size can't grow from it beyond the server's own bookkeeping
 * (the operation log line, a row version), which the server bounds with a small grace above the quota. A purge
 * (`page.purge`, "Delete forever" / "Empty trash") removes rows: it is how a full workspace makes room, and it is
 * accepted even past the grace ([shrinksStorage]).
 *
 * **Refused when full:** everything else, including restores, renames, moves, text edits that make text shorter (the
 * row's new text is a new value, and the server can't tell cheaply that it is smaller), bulk changes (they record bulk
 * marks for undo), and unknown kinds. A push that mixes both is refused as a whole; the client then pushes only the
 * accepted operations ([FullWorkspaceRules.mayPushWhenFull] on each, see `io.hiki.storage.SyncClient`).
 *
 * Deleted things go to the trash; they leave the database (and free space) when the trash is purged.
 */
object FullWorkspaceRules {
    /**
     * True if [change] can't grow stored data: `page.delete`, `block.delete`, `savedView.delete`, `type.delete`,
     * `property.delete`, `value.delete`, `page.removeType`, `type.setIcon` without an icon, and `page.purge`.
     */
    fun mayApplyWhenFull(change: Change): Boolean = when (change) {
        is Change.PageDelete, is Change.BlockDelete, is Change.SavedViewDelete, is Change.TypeDelete, is Change.PropertyDelete,
        is Change.ValueDelete, is Change.PageRemoveType, is Change.PagePurge,
        // A comment delete empties the body and marks the row (docs/comments.md §8): it never grows the row.
        is Change.CommentDelete, is Change.CommentDeleteThread,
        // An iteration delete releases its snapshot's objects (docs/iterations.md §14: they count by unique bytes).
        is Change.IterationDelete,
        -> true
        is Change.TypeSetIcon -> change.icon == null
        is Change.IterationKeep -> !change.keep
        else -> false
    }

    /** True if every change of [operation] [mayApplyWhenFull]: a full workspace accepts it. */
    fun mayPushWhenFull(operation: Operation): Boolean = operation.changes.isNotEmpty() && operation.changes.all(::mayApplyWhenFull)

    /**
     * True if [operation] only purges (`page.purge`): it frees space, so even a workspace past its grace takes it (the
     * one way out short of an admin raising the quota).
     */
    fun shrinksStorage(operation: Operation): Boolean = operation.changes.isNotEmpty() && operation.changes.all { it is Change.PagePurge || it is Change.IterationDelete }

    /**
     * True if [change] may move ahead of refused operations in a full workspace's outbox (the client's reordering, when
     * it touches nothing they touch): the deletes of content (pages, blocks, values, memberships, saved views) and
     * purges (a refused operation inside the purged subtree names an ancestor, the purged page, so the purge waits for
     * it). Schema deletes (`type.delete`, `property.delete`) and icon removals are pushed when full only in their place,
     * since their effect reaches rows the operations ahead of them don't name.
     */
    fun mayMoveAheadWhenFull(change: Change): Boolean = when (change) {
        is Change.PageDelete, is Change.BlockDelete, is Change.SavedViewDelete, is Change.ValueDelete, is Change.PageRemoveType,
        is Change.PagePurge,
        -> true
        else -> false
    }
}
