package io.hiki.server

import io.hiki.core.model.BlockId
import io.hiki.core.model.DeviceId
import io.hiki.core.text.TextMoveLog

/**
 * RTC R5.4, block moves (docs/rtc-r5.md §5.2, workspace schema 25): `text_moves`, server-only, never in the feed. One
 * row per moved range of a `block.split` or `block.merge`: source ids `clock until clock + length` of `replica` left
 * `from_target` for `to_target`, where they are named `to_replica` (qualified seed and `~diff` ids, §5.3); `to_seed` is
 * the target's seed version right after the move (what a delta routed there carries, so a later reset of the target is
 * translated like any stale delta). The writer routes late deltas through it ([TextMoveLog]); kept 90 days like the
 * epoch archive, pruned by the same job. Targets are `b:<blockId>` ([EpochSchema.blockTarget]).
 */
internal object TextMoveSchema {
    val migration: List<String> = listOf(
        """CREATE TABLE IF NOT EXISTS text_moves(
            from_target TEXT NOT NULL,
            replica TEXT NOT NULL,
            clock INTEGER NOT NULL,
            length INTEGER NOT NULL,
            to_target TEXT NOT NULL,
            to_replica TEXT NOT NULL,
            to_seed INTEGER NOT NULL,
            at_sequence INTEGER NOT NULL,
            at_time INTEGER NOT NULL)""",
        "CREATE INDEX IF NOT EXISTS text_moves_from ON text_moves(from_target)",
        "CREATE INDEX IF NOT EXISTS text_moves_time ON text_moves(at_time)",
        "CREATE INDEX IF NOT EXISTS text_moves_to ON text_moves(to_target)",
        "CREATE INDEX IF NOT EXISTS text_moves_id ON text_moves(replica, clock)",
    )

    /** The blocks a character left (for an id a device names in a block whose own view put it there). */
    const val SELECT_SOURCES_OF_ID =
        "SELECT DISTINCT from_target FROM text_moves WHERE replica = ? AND clock <= ? AND clock + length > ? ORDER BY from_target"

    /** The blocks characters moved from into a target (for ids a device names there on an older epoch of their source). */
    const val SELECT_SOURCES_OF = "SELECT DISTINCT from_target FROM text_moves WHERE to_target = ?"

    const val INSERT_MOVE =
        "INSERT INTO text_moves(from_target, replica, clock, length, to_target, to_replica, to_seed, at_sequence, at_time) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)"
    const val SELECT_MOVES_FROM =
        "SELECT replica, clock, length, to_target, to_replica, to_seed, at_sequence FROM text_moves WHERE from_target = ?"
    const val PRUNE_MOVES = "DELETE FROM text_moves WHERE at_time < ?"
    const val COUNT_MOVES = "SELECT COUNT(*) FROM text_moves"

    /** The most blocks a routing follows from one source (a guard; a real chain is a handful). */
    const val MAX_BLOCKS = 64

    /** The block of a `b:<blockId>` target, or null for another target. */
    fun blockOf(target: String): BlockId? = if (target.startsWith("b:")) BlockId(target.removePrefix("b:")) else null

    /**
     * The moves out of [start] and, transitively, out of the blocks they went to ([MAX_BLOCKS] at most), as a
     * [TextMoveLog]. [rowsFrom] reads the rows of one source target.
     */
    fun logFrom(start: BlockId, rowsFrom: (String) -> List<Row>): TextMoveLog {
        val entries = ArrayList<TextMoveLog.Entry>()
        val queue = ArrayDeque(listOf(start))
        val seen = HashSet<String>()
        while (queue.isNotEmpty() && seen.size < MAX_BLOCKS) {
            val block = queue.removeFirst()
            if (!seen.add(block.value)) continue
            for (row in rowsFrom(EpochSchema.blockTarget(block))) {
                val to = blockOf(row.toTarget) ?: continue
                entries += TextMoveLog.Entry(block, DeviceId(row.replica), row.clock, row.length, to, DeviceId(row.toReplica), row.toSeed, row.atSequence)
                if (to.value !in seen) queue.addLast(to)
            }
        }
        return TextMoveLog(entries)
    }

    /** One row of `text_moves` without its source. */
    class Row(val replica: String, val clock: Long, val length: Int, val toTarget: String, val toReplica: String, val toSeed: Long, val atSequence: Long)
}
