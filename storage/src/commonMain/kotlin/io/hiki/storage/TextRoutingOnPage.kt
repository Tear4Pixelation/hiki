package io.hiki.storage

import io.hiki.core.operations.BlockTexts
import io.hiki.core.operations.Change
import io.hiki.core.operations.StateView
import io.hiki.core.operations.TextUndo
import io.hiki.core.text.BlockText
import io.hiki.core.text.CaretSide
import io.hiki.core.text.CharId
import io.hiki.core.text.TextMoveLog
import io.hiki.core.text.TextMoves
import io.hiki.core.text.TextRouting

/**
 * The store routes a device's `block.textDelta` as the server does (docs/rtc-r5.md §5.2, the server's `prepareMoves`):
 * an insert whose left origin isn't a visible character of its block any more, because a split or merge took it to
 * another block of the page, goes to that block; a delete of such a character too. That happens when a move reaches a
 * device while it types in the moved part: its next keystrokes name characters the move took away (only their
 * tombstones are left in the old block, or not even those when the server routed this device's own sent characters and
 * the feed brought its rows). Unrouted, the store put that typing at the old block's tombstones (in the trash after a
 * merge: in no live block, so the editor couldn't follow the move and ended editing, R5.4 browser scenario 2), or
 * rejected it and wrote the editor's full-text fallback, which put the moved text back into the old block on a stale
 * base, a conflict copy per write (browser 1b). A character is somewhere else only through a move (a device's ids are
 * unique; a copy gets new ones): one that isn't visible in its block and that another block of the page holds moved
 * there. Seed and `~diff` ids are looked for under their name qualified with the old block, as a move renames them.
 */
internal object TextRoutingOnPage {
    /**
     * [changes] with every such delta routed, or null when nothing is to be routed. Not an operation that splits or
     * merges itself (its deltas were made knowing that move) and not undo templates (resolved against the state later).
     */
    suspend fun routed(view: StateView, changes: List<Change>): List<Change>? {
        if (changes.none { it is Change.BlockTextDelta }) return null
        if (changes.any { it is Change.BlockSplit || it is Change.BlockMerge }) return null
        var routedAny = false
        val result = ArrayList<Change>(changes.size)
        for (change in changes) {
            if (change !is Change.BlockTextDelta || TextUndo.isTemplate(change)) {
                result += change
                continue
            }
            val block = view.block(change.blockId)
            val state = block?.let(BlockTexts::stateOf)
            if (block == null || state == null) {
                result += change
                continue
            }
            val inserted = change.delta.inserts
            fun ownInsert(id: CharId) = inserted.any { it.id.replica == id.replica && id.clock - it.id.clock in 0 until it.text.length }
            fun visible(blockState: BlockText, id: CharId) = blockState.contains(id) && blockState.indexOf(id, CaretSide.After) != blockState.indexOf(id, CaretSide.Before)
            // Cheap first: typing anchors on visible characters of its block and deletes visible ones (a right origin alone
            // never sends an insert elsewhere).
            val deleted = change.delta.deletes.flatMap { range -> (0 until range.length).map { CharId(range.replica, range.clock + it) } }
            val leftOrigins = inserted.mapNotNull { it.originLeft }
            if ((leftOrigins + deleted).all { ownInsert(it) || visible(state, it) }) {
                result += change
                continue
            }
            val others = view.blocksOfPage(block.pageId).filter { it.id != block.id && !it.deleted }.mapNotNull { other ->
                BlockTexts.stateOf(other)?.let { otherState -> other.id to otherState }
            }
            fun namesElsewhere(id: CharId): List<CharId> =
                if (TextMoves.isBlockLocal(id.replica)) listOf(CharId(TextMoves.qualified(id.replica, block.id), id.clock)) else listOf(id)
            val locator: (CharId) -> TextMoveLog.Location? = { id ->
                if (ownInsert(id) || visible(state, id)) {
                    null
                } else {
                    others.firstNotNullOfOrNull { (otherId, otherState) ->
                        namesElsewhere(id).firstOrNull(otherState::contains)?.let { name -> TextMoveLog.Location(otherId, name, otherState.seedVersion) }
                    }
                }
            }
            val parts = TextRouting.route(block.id, change.delta, locator, sourceMergedAway = block.deleted)
            val elsewhere = parts.filter { (target, part) -> target != block.id && !part.isEmpty }
            if (elsewhere.isEmpty()) {
                result += change
                continue
            }
            routedAny = true
            parts[block.id]?.takeUnless { it.isEmpty }?.let { result += Change.BlockTextDelta(block.id, it) }
            for ((target, part) in elsewhere) result += Change.BlockTextDelta(target, part)
        }
        return result.takeIf { routedAny }
    }
}
