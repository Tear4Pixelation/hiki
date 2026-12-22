package io.hiki.core.text

import io.hiki.core.model.DeviceId
import kotlinx.serialization.Serializable

/**
 * Identifier of one character in a [BlockText] (docs/rtc.md §2.2): the replica (device) that typed it and that
 * replica's clock for it. A run of `n` characters typed at once by one replica has the ids `clock … clock + n − 1`.
 *
 * Ids never change and are never reused: a deleted character keeps its id as a tombstone, so carets and other
 * replicas can keep referring to it.
 */
@Serializable
data class CharId(val replica: DeviceId, val clock: Long) {
    override fun toString(): String = "$replica@$clock"
}

/** Which side of a character a caret anchor sticks to (docs/rtc.md §5). */
enum class CaretSide {
    /** The caret sits directly before the character. */
    Before,

    /** The caret sits directly after the character. */
    After,
}

/**
 * One inserted run of a [TextDelta] (docs/rtc.md §2.3).
 *
 * The characters of [text] get the ids `id.clock … id.clock + text.length − 1` of `id.replica`. Character `k > 0` has
 * the previous character of this run as its left origin; every character shares [originRight]. [originLeft] and
 * [originRight] are the neighbours the run was typed between (null = start / end of the block); they may be deleted
 * characters.
 *
 * Text is counted in UTF-16 code units, like Kotlin strings and Compose text offsets.
 */
@Serializable
data class TextInsert(
    val id: CharId,
    val originLeft: CharId? = null,
    val originRight: CharId? = null,
    val text: String,
)

/**
 * What a deleter's state of a block held of one replica (docs/rtc.md §2.5, "Deleting text you haven't seen"): the
 * character ids of [replica] in it, visible or deleted, as `[start, length, start, length, …]` (clocks), ascending and
 * merged ([BlockText.seenRanges]). `block.delete` carries one per replica of the deleter's state; a character not in
 * them was typed by someone the deleter hadn't received yet, and the server copies it out of the deleted block.
 *
 * Ranges, not one "highest clock" per replica: the live relay is best effort, so a device can hold a replica's later
 * characters without an earlier one it missed (the multi-editor fuzz found this), and a clock bound would claim it.
 */
@Serializable
data class TextSeenRanges(val replica: DeviceId, val ranges: List<Long>) {
    /** True when [clock] is in [ranges] (which must be ascending, as [BlockText.seenRanges] makes them). */
    fun covers(clock: Long): Boolean {
        var low = 0
        var high = ranges.size / 2 - 1
        while (low <= high) {
            val middle = (low + high) ushr 1
            val start = ranges[2 * middle]
            when {
                clock < start -> high = middle - 1
                clock >= start + ranges[2 * middle + 1] -> low = middle + 1
                else -> return true
            }
        }
        return false
    }

    companion object {
        /** At most this many ranges in one `block.delete` (all replicas); a device with more sends none ("saw nothing"). */
        const val MAX_RANGES: Int = 4_096
    }
}

/** A range of character ids `clock … clock + length − 1` of one replica to delete (docs/rtc.md §2.3). */
@Serializable
data class TextDeleteRange(val replica: DeviceId, val clock: Long, val length: Int)

/**
 * The wire form of one text change to one block: `block.textDelta`'s payload (docs/rtc.md §2.3).
 *
 * Integration ([BlockText.applyDelta]) is idempotent and commutative: inserts whose ids exist are skipped, deletes of
 * already deleted characters are skipped. Inserts are integrated first, in list order (a later insert may use an
 * earlier one's characters as origins), then the deletes (which may target characters inserted by this delta).
 *
 * @property seed the text version of the seed state this delta was made against ([BlockText.seedVersion]); a receiver
 *   whose state was seeded at another version rejects it as stale. Null: no seed check.
 */
@Serializable
data class TextDelta(
    val seed: Long? = null,
    val inserts: List<TextInsert> = emptyList(),
    val deletes: List<TextDeleteRange> = emptyList(),
) {
    /** True when the delta changes nothing (no inserts, no deletes). */
    val isEmpty: Boolean get() = inserts.isEmpty() && deletes.isEmpty()

    /** This delta followed by [other]: their inserts and deletes concatenated in order. Keeps this delta's [seed]. */
    operator fun plus(other: TextDelta): TextDelta =
        TextDelta(seed ?: other.seed, inserts + other.inserts, deletes + other.deletes)

    /**
     * The same delta in fewer entries (docs/rtc-r5.md §2, "Coalescing"; no format change): an insert that continues the
     * insert right before it in the list (same replica, its first clock right after the previous insert's last, its
     * left origin that last character, the same right origin) is merged into it, exactly as [BlockText]'s runs store
     * such characters; a delete range of one replica that touches the range right before it (typing forwards or
     * Backspace backwards) is merged into it. A batch of typed keystrokes then travels as one insert per run instead of
     * one per character.
     *
     * Semantically identical: [BlockText.applyDelta] gives every character of a merged insert the same origins as the
     * separate inserts did (character `k > 0` of an insert has character `k − 1` as left origin, all share the right
     * origin), integrates the same characters in the same list order, and deletes the same set of ids; so the result,
     * its encoded bytes and whether the delta is rejected are the same on every state. Only adjacent entries merge, so
     * the order of every other entry is kept. The same object when nothing merges.
     */
    fun coalesced(): TextDelta {
        val mergedInserts = coalescedInserts(inserts)
        val mergedDeletes = coalescedDeletes(deletes)
        if (mergedInserts == null && mergedDeletes == null) return this
        return TextDelta(seed, mergedInserts ?: inserts, mergedDeletes ?: deletes)
    }
}

/** True when [next] continues [previous] as one run (both non-empty, so invalid inserts stay separate). */
private fun continuesRun(previous: TextInsert, next: TextInsert): Boolean {
    if (previous.text.isEmpty() || next.text.isEmpty()) return false
    if (next.id.replica != previous.id.replica || previous.id.clock > Long.MAX_VALUE - previous.text.length) return false
    val lastClock = previous.id.clock + previous.text.length - 1
    return next.id.clock == lastClock + 1 &&
        next.originLeft == CharId(previous.id.replica, lastClock) &&
        next.originRight == previous.originRight
}

/** [inserts] with runs merged, or null when nothing merges. */
private fun coalescedInserts(inserts: List<TextInsert>): List<TextInsert>? {
    if ((1 until inserts.size).none { i -> continuesRun(inserts[i - 1], inserts[i]) }) return null
    val merged = ArrayList<TextInsert>(inserts.size)
    var runStart = inserts[0]
    val runText = StringBuilder(runStart.text)
    var runLast = runStart
    for (i in 1 until inserts.size) {
        val insert = inserts[i]
        if (continuesRun(runLast, insert)) {
            runText.append(insert.text)
        } else {
            merged += if (runLast === runStart) runStart else runStart.copy(text = runText.toString())
            runStart = insert
            runText.setLength(0)
            runText.append(insert.text)
        }
        runLast = insert
    }
    merged += if (runLast === runStart) runStart else runStart.copy(text = runText.toString())
    return merged
}

/** [deletes] with touching neighbours of one replica merged, or null when nothing merges. */
private fun coalescedDeletes(deletes: List<TextDeleteRange>): List<TextDeleteRange>? {
    fun mergedOrNull(previous: TextDeleteRange, next: TextDeleteRange): TextDeleteRange? {
        if (previous.replica != next.replica || previous.length <= 0 || next.length <= 0) return null
        if (previous.clock < 0 || next.clock < 0) return null
        val total = previous.length.toLong() + next.length
        if (total > Int.MAX_VALUE) return null
        return when {
            previous.clock <= Long.MAX_VALUE - previous.length && next.clock == previous.clock + previous.length ->
                TextDeleteRange(previous.replica, previous.clock, total.toInt())
            next.clock <= Long.MAX_VALUE - next.length && previous.clock == next.clock + next.length ->
                TextDeleteRange(previous.replica, next.clock, total.toInt())
            else -> null
        }
    }
    if ((1 until deletes.size).none { i -> mergedOrNull(deletes[i - 1], deletes[i]) != null }) return null
    val merged = ArrayList<TextDeleteRange>(deletes.size)
    for (range in deletes) {
        val combined = merged.lastOrNull()?.let { mergedOrNull(it, range) }
        if (combined != null) merged[merged.size - 1] = combined else merged += range
    }
    return merged
}

/**
 * Visible text removed by one local edit, captured before its content was dropped (tombstones keep no text), so an
 * undo stack can restore it with [BlockText.undoDelete] (docs/rtc.md §4.4).
 *
 * @property anchor the id of the last removed character of this contiguous span; the restored text is re-inserted
 *   (with new ids) directly after that tombstone.
 * @property text the removed text, in document order.
 */
data class RemovedSpan(val anchor: CharId, val text: String)

/** Why [BlockText.applyDelta] rejected a delta. A rejected delta changed nothing. */
sealed class TextDeltaError {
    /** An insert's origin is neither in the state nor inserted earlier in the same delta. */
    data class UnknownOrigin(val origin: CharId) : TextDeltaError()

    /** A delete targets a character that is neither in the state nor inserted by the same delta. */
    data class UnknownDeleteTarget(val target: CharId) : TextDeltaError()

    /** The delta was made against a seed at another text version than this state's (docs/rtc.md §2.4). */
    data class StaleSeed(val stateSeed: Long, val deltaSeed: Long) : TextDeltaError()

    /** Integrating would grow the replica table past [BlockText.MAX_REPLICAS]. */
    data class TooManyReplicas(val limit: Int) : TextDeltaError()

    /** The delta is structurally invalid (empty text, negative clock or length, overflow, …). */
    data class Invalid(val reason: String) : TextDeltaError()

    /**
     * Insert [insert]'s left origin is not before its right origin (also counting the delta's own earlier inserts):
     * integrating it would store a state no decoder accepts (docs/rtc-r5.md §3.4).
     */
    data class CrossedOrigins(val insert: CharId) : TextDeltaError()

    /** A bug threw during integration. The state may be inconsistent: the caller reloads it from the store. */
    data class Internal(val message: String) : TextDeltaError()
}

/** Outcome of [BlockText.applyDelta]. */
sealed class TextDeltaResult {
    /** Integrated. [changed] is false when every insert and delete was already present (a duplicate). */
    data class Applied(val changed: Boolean) : TextDeltaResult()

    /** Rejected; nothing was applied (except for [TextDeltaError.Internal], see there). */
    data class Rejected(val error: TextDeltaError) : TextDeltaResult()
}
