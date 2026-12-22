package io.hiki.server

/**
 * A workspace file's side of moves across workspaces (docs/move-across-workspaces.md §2.4, workspace schema 16):
 * `moved_out` remembers where each page that left this file went (90 days, then pruned), for the `moved` rejection of a
 * late push and for link forwarding. The coordinator's record lives in `accounts.db` (`workspace_moves`).
 */
internal object MoveSchema {
    val migration: List<String> = listOf(
        """CREATE TABLE moved_out(
            page_id TEXT PRIMARY KEY NOT NULL,
            move_id TEXT NOT NULL,
            target_id TEXT NOT NULL,
            at INTEGER NOT NULL)""",
    )

    const val UPSERT_MOVED_OUT = "INSERT OR REPLACE INTO moved_out(page_id, move_id, target_id, at) VALUES (?, ?, ?, ?)"
    const val SELECT_MOVED_OUT = "SELECT target_id, at FROM moved_out WHERE page_id = ?"
    const val DELETE_MOVED_OUT = "DELETE FROM moved_out WHERE page_id = ?"
    const val PRUNE_MOVED_OUT = "DELETE FROM moved_out WHERE at < ?"
    const val ANY_MOVED_OUT = "SELECT EXISTS(SELECT 1 FROM moved_out)"
    /** The rows of the page ids in ?1 (a JSON array): (page id, target id). */
    const val SELECT_MOVED_OUT_OF = "SELECT m.page_id, m.target_id FROM json_each(?) j JOIN moved_out m ON m.page_id = j.value"

    /** How long `moved_out` rows are kept (§2.6: as `row_departures`). */
    const val KEEP_MILLIS: Long = 90L * 24 * 60 * 60 * 1000
}
