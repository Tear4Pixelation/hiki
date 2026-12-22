package io.hiki.core.text

import io.hiki.core.model.BlockId
import io.hiki.core.model.DeviceId

/**
 * The moves of characters between blocks that routing needs (docs/rtc-r5.md §5.2, the server's `text_moves`): each
 * [Entry] says that ids `clock until clock + length` of `replica` left block `from` at sequence `atSequence` for block
 * `to`, where they are named `toReplica`.
 */
class TextMoveLog(entries: List<Entry>) {
    data class Entry(
        val from: BlockId,
        val replica: DeviceId,
        val clock: Long,
        val length: Int,
        val to: BlockId,
        val toReplica: DeviceId,
        val toSeed: Long,
        val atSequence: Long,
    )

    /** Where a character is now: block [block], named [id] there; [seed] is that block's seed when it moved there. */
    data class Location(val block: BlockId, val id: CharId, val seed: Long)

    private val byBlock: Map<String, List<Entry>> = entries.groupBy { it.from.value }

    val isEmpty: Boolean get() = byBlock.isEmpty()

    /**
     * Where character [id], named by someone who saw it in [block], is now: the moves are followed in sequence order
     * (from [block], the earliest move covering the id, then from its target the earliest later one, …). Null when it
     * never moved out of [block].
     */
    fun locate(block: BlockId, id: CharId): Location? {
        var current = Location(block, id, seed = -1)
        var sequence = Long.MIN_VALUE
        var moved = false
        repeat(MAX_HOPS) {
            val next = byBlock[current.block.value]
                ?.filter { it.atSequence > sequence && it.replica == current.id.replica && current.id.clock >= it.clock && current.id.clock - it.clock < it.length }
                ?.minByOrNull { it.atSequence }
                ?: return if (moved) current else null
            current = Location(next.to, CharId(next.toReplica, current.id.clock), next.toSeed)
            sequence = next.atSequence
            moved = true
        }
        return current
    }

    private companion object {
        const val MAX_HOPS = 64
    }
}

/**
 * Routing of a late `block.textDelta` (docs/rtc-r5.md §5.2): a delta for block A written by someone who didn't know that
 * some of A's characters moved names them in A, where only their tombstones are left. Pure; the server does it before
 * apply, the store doesn't (a device's rebase puts such text at A's tombstones until the feed brings the server's rows).
 *
 * - An **insert** goes to the block that now holds its left origin (renamed as it is named there). Its right origin is
 *   kept when it is in that block too (or an earlier insert of the delta that went there), else dropped (the block end).
 *   An insert whose left origin stayed in A stays in A, also one right at a split point; an insert at the very start of
 *   a block that was merged away ([sourceMergedAway]) goes where its right origin went. An insert whose left origin is an
 *   earlier insert of the same delta follows it.
 * - A **delete** of a moved id goes to the block holding it.
 *
 * Returns the delta per block: A's (possibly empty) under [block], the routed parts under their blocks with the seed the
 * target had when the characters moved there (a later reset of the target is translated like any stale delta).
 */
object TextRouting {
    /**
     * [delta] made applicable to [state] whatever ids it names that [state] doesn't hold (docs/rtc-r5.md §5: a move
     * between the delta's making and here): an insert's unknown origin is dropped (the other origin or the block's end
     * places it), a delete of an unknown character is dropped, then crossed origins are uncrossed. Typed text is never
     * lost and nothing the user didn't delete is deleted. The delta's seed becomes [state]'s.
     */
    fun anchoredIn(delta: TextDelta, state: BlockText): TextDelta {
        val inserts = delta.inserts
        fun known(id: CharId, before: Int): Boolean =
            state.contains(id) || (0 until before).any { i -> inserts[i].id.replica == id.replica && id.clock - inserts[i].id.clock in 0 until inserts[i].text.length }
        val fixedInserts = inserts.mapIndexed { i, insert ->
            insert.copy(originLeft = insert.originLeft?.takeIf { known(it, i) }, originRight = insert.originRight?.takeIf { known(it, i) })
        }
        val fixedDeletes = delta.deletes.flatMap { range ->
            (0 until range.length).mapNotNull { offset ->
                CharId(range.replica, range.clock + offset).takeIf { known(it, inserts.size) }?.let { TextDeleteRange(it.replica, it.clock, 1) }
            }
        }
        return EpochTranslation.uncrossed(TextDelta(state.seedVersion, fixedInserts, fixedDeletes), state).coalesced()
    }

    fun route(block: BlockId, delta: TextDelta, log: TextMoveLog, sourceMergedAway: Boolean = false): Map<BlockId, TextDelta> {
        if (log.isEmpty) return mapOf(block to delta)
        return route(block, delta, { id -> log.locate(block, id) }, sourceMergedAway)
    }

    /**
     * [route] with [locator] saying where a character named in [block] is now (null: still there, or not known to have
     * moved). The server also finds there characters a device's own view put into [block] that went elsewhere.
     */
    fun route(block: BlockId, delta: TextDelta, locator: (CharId) -> TextMoveLog.Location?, sourceMergedAway: Boolean = false): Map<BlockId, TextDelta> {
        val log = object {
            fun locate(@Suppress("UNUSED_PARAMETER") from: BlockId, id: CharId): TextMoveLog.Location? = locator(id)
        }
        val result = LinkedHashMap<BlockId, TextDelta>()
        result[block] = TextDelta(delta.seed)
        val seeds = HashMap<BlockId, Long>()
        // Where each earlier insert of the delta went.
        val insertedTo = ArrayList<Pair<TextInsert, BlockId>>()
        fun destinationOfOwn(id: CharId): BlockId? = insertedTo.firstOrNull { (insert, _) ->
            insert.id.replica == id.replica && id.clock >= insert.id.clock && id.clock - insert.id.clock < insert.text.length
        }?.second
        fun add(target: BlockId, part: TextDelta, seed: Long?) {
            if (target != block && seed != null && target !in seeds) seeds[target] = seed
            val existing = result[target] ?: TextDelta(if (target == block) delta.seed else seeds[target])
            result[target] = existing + part
        }
        for (insert in delta.inserts) {
            val left = insert.originLeft
            val right = insert.originRight
            val ownLeft = left?.let(::destinationOfOwn)
            val leftLocation = if (left != null && ownLeft == null) log.locate(block, left) else null
            val rightLocation = if (right != null && destinationOfOwn(right) == null) log.locate(block, right) else null
            val target: BlockId
            var newLeft = left
            var seed: Long? = null
            // A right origin that stayed in [block] (not moved, not an earlier insert that went elsewhere): the insert was
            // made after the move, between characters both still there, so it stays (its left origin is a tombstone the
            // move left behind).
            val rightStayed = right != null && rightLocation == null && destinationOfOwn(right).let { it == null || it == block }
            when {
                ownLeft != null -> target = ownLeft
                leftLocation != null && rightStayed -> target = block
                leftLocation != null -> {
                    target = leftLocation.block
                    newLeft = leftLocation.id
                    seed = leftLocation.seed
                }
                left == null && sourceMergedAway && rightLocation != null -> {
                    target = rightLocation.block
                    seed = rightLocation.seed
                }
                else -> target = block
            }
            val newRight = when {
                right == null -> null
                target == block -> right
                destinationOfOwn(right) == target -> right
                rightLocation != null && rightLocation.block == target -> rightLocation.id
                else -> null
            }
            val routed = insert.copy(originLeft = newLeft, originRight = newRight)
            insertedTo += routed to target
            add(target, TextDelta(inserts = listOf(routed)), seed)
        }
        for (range in delta.deletes) {
            var start = range.clock
            var current: Pair<BlockId, DeviceId>? = null
            var currentSeed: Long? = null
            fun flush(end: Long) {
                val (target, replica) = current ?: return
                if (end > start) add(target, TextDelta(deletes = listOf(TextDeleteRange(replica, start, (end - start).toInt()))), currentSeed)
            }
            for (offset in 0 until range.length) {
                val clock = range.clock + offset
                val id = CharId(range.replica, clock)
                val own = destinationOfOwn(id)
                val location = if (own == null) log.locate(block, id) else null
                val here = when {
                    own != null -> own to range.replica
                    location != null -> location.block to location.id.replica
                    else -> block to range.replica
                }
                if (here != current) {
                    flush(clock)
                    current = here
                    currentSeed = location?.seed
                    start = clock
                }
            }
            flush(range.clock + range.length)
        }
        for ((target, seed) in seeds) result[target] = result.getValue(target).copy(seed = seed)
        return result
    }
}
