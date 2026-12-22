package io.hiki.core.text

/**
 * One epoch reset of a block (docs/rtc-r5.md §3.3): the state at the moment of the reset ([oldState], whose
 * [BlockText.seedVersion] stale deltas carry) and the text version the reset gave the block ([reseedVersion], the seed
 * version of everything after it). The reset kept the text, so the character visible at index `i` of [oldState] is
 * `seed@(reseedVersion · 2³² + i)` afterwards.
 *
 * Built once per archive row; lookups are binary searches over the old state's runs.
 */
class TextEpoch(val oldState: BlockText, val reseedVersion: Long) {
    /** Per replica name: its runs in the old state as (clock, length, visible characters before it, visible?), by clock. */
    private val runsByReplica: Map<String, List<EpochRun>>

    /** Visible characters of the old state (the text at the reset). */
    val length: Int = oldState.length

    init {
        val byReplica = HashMap<String, ArrayList<EpochRun>>()
        var visibleBefore = 0
        for (run in oldState.runs) {
            val name = oldState.replicas[run.replica].value
            byReplica.getOrPut(name) { ArrayList() } += EpochRun(run.clock, run.length, visibleBefore, run.content != null)
            if (run.content != null) visibleBefore += run.length
        }
        for (runs in byReplica.values) runs.sortBy { it.clock }
        runsByReplica = byReplica
    }

    /** Where character [id] was in the old state, or null when it isn't one of its characters. */
    fun locate(id: CharId): Located? {
        val runs = runsByReplica[id.replica.value] ?: return null
        var low = 0
        var high = runs.size - 1
        while (low <= high) {
            val middle = (low + high) ushr 1
            val run = runs[middle]
            when {
                id.clock < run.clock -> high = middle - 1
                id.clock >= run.clock + run.length -> low = middle + 1
                else -> return if (run.visible) {
                    Located.Visible(run.visibleBefore + (id.clock - run.clock).toInt())
                } else {
                    Located.Deleted(run.visibleBefore)
                }
            }
        }
        return null
    }

    /** The id the reset gave the character visible at [index] of the old state. */
    fun seedIdAt(index: Int): CharId = CharId(BlockText.SEED_REPLICA, (reseedVersion shl 32) + index)

    /**
     * The caret position (0..[length]) of an anchor on [id] with [side] in the old state: before a visible character is
     * its index, after it its index + 1, a deleted one where it was. Null when [id] isn't in the old state.
     */
    fun positionOf(id: CharId, side: CaretSide): Int? = when (val located = locate(id)) {
        null -> null
        is Located.Visible -> if (side == CaretSide.Before) located.index else located.index + 1
        is Located.Deleted -> located.visibleBefore
    }

    /** Where an id sits in the old state. */
    sealed interface Located {
        /** Visible at [index]. */
        data class Visible(val index: Int) : Located

        /** A tombstone with [visibleBefore] visible characters before it. */
        data class Deleted(val visibleBefore: Int) : Located
    }

    private class EpochRun(val clock: Long, val length: Int, val visibleBefore: Int, val visible: Boolean)
}

/** What [EpochTranslation.translate] made of a stale delta. */
sealed interface EpochTranslationResult {
    /** The delta on the current epoch: carries the current seed, every old id replaced. */
    data class Translated(val delta: TextDelta) : EpochTranslationResult

    /** The delta's seed isn't the first epoch of the chain (an archive row is missing, e.g. older than 90 days). */
    data object NoArchive : EpochTranslationResult
}

/**
 * Translation of old-epoch ids onto the current epoch (docs/rtc-r5.md §3.4), pure and deterministic: only the server
 * translates, so every device ends up with the same result. Ids are unique across a block's epochs (device ids per
 * device, seed ids per version, `~diff` ids start at `seedVersion · 2³²` since R5.2), so an id is either a character of
 * an epoch's old state or something later; per epoch of the chain, oldest first:
 *
 * 1. not a character of the epoch's old state → unchanged (typed after the reset, or inserted by this delta: inserted
 *    characters keep their own ids, which are unique per device);
 * 2. visible in the old state at index `i` → `seed@(reseedVersion · 2³² + i)`;
 * 3. a tombstone in the old state → for a left origin the nearest character visible at the reset on its left, for a
 *    right origin the nearest on its right (none: block start / end); for a delete, dropped (it was deleted already);
 *    an insert of a character the old state holds is dropped too (it was integrated before the reset).
 *
 * An id unknown everywhere stays as it is, so applying the result rejects it (rule 4: kept for recovery, a bug).
 */
object EpochTranslation {
    /** Longest delete range translated character by character (a state holds far fewer characters). */
    private const val MAX_TRANSLATED_RANGE = 10_000_000

    /**
     * [delta] (made on the state of [chain]'s first epoch, `delta.seed == chain.first().oldState.seedVersion`) carried
     * through every reset of [chain] (consecutive: each epoch's [TextEpoch.reseedVersion] is the next one's old seed),
     * ending with [currentSeed]. Inserts keep their order, so an insert whose origin is an earlier insert of the same
     * delta still finds it.
     */
    fun translate(delta: TextDelta, chain: List<TextEpoch>, currentSeed: Long): EpochTranslationResult {
        if (chain.isEmpty() || delta.seed != chain.first().oldState.seedVersion) return EpochTranslationResult.NoArchive
        var inserts = delta.inserts
        var deletes = delta.deletes
        for (epoch in chain) {
            inserts = inserts.flatMap { translateInsert(it, epoch) }
            deletes = translateDeletes(deletes, epoch)
        }
        return EpochTranslationResult.Translated(TextDelta(currentSeed, inserts, deletes).coalesced())
    }

    /** The same as [translate] for the convenient case of one reset: [oldState] reset at [reseedVersion] into the current state. */
    fun translate(delta: TextDelta, oldState: BlockText, currentState: BlockText, reseedVersion: Long): EpochTranslationResult =
        when (val result = translate(delta, listOf(TextEpoch(oldState, reseedVersion)), currentState.seedVersion)) {
            is EpochTranslationResult.Translated -> EpochTranslationResult.Translated(uncrossed(result.delta, currentState))
            EpochTranslationResult.NoArchive -> result
        }

    /**
     * [delta] (translated, on [current]'s epoch) with no insert whose origins are crossed. A translated left origin can
     * be the delta's own earlier character, which the CRDT placed after the translated right origin in the new epoch
     * (others' text the device had received sat between them; the reset made it seed text with other tie-breaks).
     * Integrating such an insert would put a run after its right origin, a state no decoder accepts. A crossed insert
     * keeps its left origin and takes the character right after it as its right origin, as if typed right there.
     * Inserts are checked in order against [current] plus the earlier inserts ([current] itself is not changed).
     */
    fun uncrossed(delta: TextDelta, current: BlockText): TextDelta {
        if (delta.inserts.isEmpty()) return delta
        val scratch = current.copy()
        var changed = false
        val inserts = delta.inserts.map { insert ->
            val left = insert.originLeft
            val right = insert.originRight
            val fixed = if (left != null && right != null && scratch.contains(left) && scratch.contains(right) &&
                scratch.sequenceIndexOf(left)!! >= scratch.sequenceIndexOf(right)!!
            ) {
                changed = true
                insert.copy(originRight = scratch.idAfter(left))
            } else {
                insert
            }
            scratch.applyDelta(TextDelta(scratch.seedVersion, listOf(fixed)))
            fixed
        }
        return if (changed) delta.copy(inserts = inserts) else delta
    }

    /**
     * A `block.delete`'s [seen] ranges (docs/rtc.md §2.5) made on an older epoch, with the seed ids of every character
     * they cover that was visible at each reset of [chain] added (oldest first, so later resets see the added ids).
     * Without this a stale delete would copy the whole block as "unseen". Ranges are only ever added.
     */
    fun translateSeen(seen: List<TextSeenRanges>, chain: List<TextEpoch>): List<TextSeenRanges> {
        if (chain.isEmpty()) return seen
        val byReplica = LinkedHashMap<String, ArrayList<Long>>()
        for (entry in seen) byReplica.getOrPut(entry.replica.value) { ArrayList() } += entry.ranges.take(entry.ranges.size / 2 * 2)
        for (epoch in chain) {
            val covered = byReplica.mapValues { (name, pairs) -> TextSeenRanges(io.hiki.core.model.DeviceId(name), mergeRanges(pairs)) }
            val seedClocks = ArrayList<Long>()
            var visibleIndex = 0
            for (run in epoch.oldState.runs) {
                if (run.content == null) continue
                val ranges = covered[epoch.oldState.replicas[run.replica].value]
                if (ranges != null) {
                    for (offset in 0 until run.length) {
                        if (ranges.covers(run.clock + offset)) {
                            seedClocks += (epoch.reseedVersion shl 32) + visibleIndex + offset
                            seedClocks += 1L
                        }
                    }
                }
                visibleIndex += run.length
            }
            if (seedClocks.isNotEmpty()) byReplica.getOrPut(BlockText.SEED_REPLICA.value) { ArrayList() } += seedClocks
        }
        return byReplica.map { (name, pairs) -> TextSeenRanges(io.hiki.core.model.DeviceId(name), mergeRanges(pairs)) }
    }

    /**
     * An anchor position on [id] with [side] carried through [chain]: the caret position after the last reset, or the
     * unchanged pair when [id] isn't a character of the first epoch that names it (typed later). Null when [id] is in
     * no epoch of the chain and the caller must look elsewhere.
     */
    fun translatePosition(id: CharId, side: CaretSide, chain: List<TextEpoch>): Pair<CharId, CaretSide>? {
        var currentId = id
        var currentSide = side
        var found = false
        for (epoch in chain) {
            val position = epoch.positionOf(currentId, currentSide) ?: continue
            found = true
            val ref = refAt(epoch, position, currentSide) ?: return null
            currentId = ref.first
            currentSide = ref.second
        }
        return if (found) currentId to currentSide else null
    }

    /**
     * A seed character of [epoch]'s reset and a side that resolve to caret [position] (0..length), preferring [side]:
     * before the character at [position], or after the one before it. Null for an empty text.
     */
    fun refAt(epoch: TextEpoch, position: Int, side: CaretSide): Pair<CharId, CaretSide>? {
        val length = epoch.length
        return when {
            side == CaretSide.Before && position < length -> epoch.seedIdAt(position) to CaretSide.Before
            side == CaretSide.After && position > 0 -> epoch.seedIdAt(position - 1) to CaretSide.After
            position < length -> epoch.seedIdAt(position) to CaretSide.Before
            position > 0 -> epoch.seedIdAt(position - 1) to CaretSide.After
            else -> null
        }
    }

    private fun translateInsert(insert: TextInsert, epoch: TextEpoch): List<TextInsert> {
        val length = insert.text.length
        // Characters the old state holds were integrated before the reset (a duplicate): only the others are inserted.
        val present = BooleanArray(length) { offset -> epoch.locate(CharId(insert.id.replica, insert.id.clock + offset)) != null }
        val result = ArrayList<TextInsert>(1)
        var offset = 0
        while (offset < length) {
            if (present[offset]) {
                offset++
                continue
            }
            var end = offset
            while (end < length && !present[end]) end++
            val originLeft = if (offset == 0) insert.originLeft else CharId(insert.id.replica, insert.id.clock + offset - 1)
            result += TextInsert(
                id = CharId(insert.id.replica, insert.id.clock + offset),
                originLeft = originLeft?.let { mapOrigin(it, epoch, leftSide = true) },
                originRight = insert.originRight?.let { mapOrigin(it, epoch, leftSide = false) },
                text = insert.text.substring(offset, end),
            )
            offset = end
        }
        return result
    }

    /** Rules 1–3 for an origin. Null: the block's start (left) or end (right). */
    private fun mapOrigin(id: CharId, epoch: TextEpoch, leftSide: Boolean): CharId? = when (val located = epoch.locate(id)) {
        null -> id
        is TextEpoch.Located.Visible -> epoch.seedIdAt(located.index)
        is TextEpoch.Located.Deleted -> if (leftSide) {
            if (located.visibleBefore > 0) epoch.seedIdAt(located.visibleBefore - 1) else null
        } else {
            if (located.visibleBefore < epoch.length) epoch.seedIdAt(located.visibleBefore) else null
        }
    }

    private fun translateDeletes(deletes: List<TextDeleteRange>, epoch: TextEpoch): List<TextDeleteRange> {
        val result = ArrayList<TextDeleteRange>(deletes.size)
        fun add(range: TextDeleteRange) {
            val last = result.lastOrNull()
            if (last != null && last.replica == range.replica && last.clock + last.length == range.clock) {
                result[result.size - 1] = last.copy(length = last.length + range.length)
            } else {
                result += range
            }
        }
        for (range in deletes) {
            // A range longer than any state can hold names ids no state has: left as it is (apply rejects it).
            if (range.length <= 0 || range.length > MAX_TRANSLATED_RANGE || range.clock < 0 || range.clock > Long.MAX_VALUE - range.length) {
                result += range
                continue
            }
            for (offset in 0 until range.length) {
                val id = CharId(range.replica, range.clock + offset)
                when (val located = epoch.locate(id)) {
                    null -> add(TextDeleteRange(range.replica, id.clock, 1))
                    is TextEpoch.Located.Visible -> add(TextDeleteRange(BlockText.SEED_REPLICA, epoch.seedIdAt(located.index).clock, 1))
                    is TextEpoch.Located.Deleted -> Unit
                }
            }
        }
        return result
    }
}
