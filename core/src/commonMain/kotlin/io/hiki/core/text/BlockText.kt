package io.hiki.core.text

import io.hiki.core.model.DeviceId

/**
 * The text CRDT of one block (docs/rtc.md §2): a FugueMax sequence CRDT over UTF-16 code units (Weidner, Gentle &
 * Kleppmann, "The Art of the Fugue", 2023; the same ordering as Yjs's YATA without its interleaving anomaly, as
 * implemented by the "YjsMod" integration of josephg/reference-crdts).
 *
 * ## Model
 * - Characters are kept in document order as run-length encoded runs `(replica, clock, length, originLeft,
 *   originRight, content | deleted length)`. A character's id is `(replica, clock + offset)` ([CharId]).
 * - Replicas are device ids, listed once per state and referred to by index ([replicaIds]); at most [MAX_REPLICAS].
 * - Deleted characters stay as tombstones that keep their id and length but drop their content.
 * - [text] is the concatenation of the live characters.
 *
 * ## Editing
 * Local edits ([insert], [delete], [diffToDelta], [undoInsert], [undoDelete]) apply at once and return the
 * [TextDelta] to send to other replicas. Remote deltas are integrated with [applyDelta], which is idempotent and
 * commutative: every replica that has integrated the same set of deltas (in any order, with duplicates) holds the
 * same text and the same [TextCodec.encode] bytes, provided every delta is delivered after the deltas whose
 * characters it references (causal delivery; the server's total order gives this for free, docs/rtc.md §2.1).
 *
 * A replica must never reuse its own clocks: a device's local state must include all of its own earlier edits to
 * the block (including ones still in its outbox) before it edits again, since a second insert under an existing id
 * is skipped as a duplicate everywhere else.
 *
 * ## Seeding
 * A block without a stored state has the implicit state [seed] `(text, textVersion)` (docs/rtc.md §2.4); every
 * replica derives identical ids from it.
 *
 * This class is not thread-safe. Lookups are linear in the number of runs, which stays small for typical typing
 * (consecutive keystrokes of one replica merge into one run).
 */
class BlockText private constructor(seedVersion: Long) {
    /** Text version of the seed this state started from ([seed]); local deltas carry it as [TextDelta.seed]. */
    var seedVersion: Long = seedVersion
        private set

    internal val replicas = ArrayList<DeviceId>()
    private val replicaIndexByName = HashMap<String, Int>()

    /** Per replica index: one past the highest clock of that replica in this state (its next free clock). */
    internal val nextClocks = ArrayList<Long>()

    internal val runs = ArrayList<Run>()

    private var cachedText: String? = null

    /** Number of visible characters (UTF-16 code units); equals `text.length`. */
    var length: Int = 0
        private set

    /** The materialized visible text. Cached until the next change. */
    val text: String
        get() = cachedText ?: buildString(length) { for (run in runs) run.content?.let { append(it) } }
            .also { cachedText = it }

    /** The replica table: every device that has characters (visible or deleted) in this state, in first-seen order. */
    val replicaIds: List<DeviceId> get() = replicas.toList()

    /** The next clock [replica] would use here: one past its highest clock in this state, 0 if it has none. */
    fun nextClockOf(replica: DeviceId): Long = replicaIndexByName[replica.value]?.let { nextClocks[it] } ?: 0L

    /** Number of runs (internal granularity; for size checks and tests). */
    val runCount: Int get() = runs.size

    /** A deep copy that can be edited independently. */
    fun copy(): BlockText {
        val duplicate = BlockText(seedVersion)
        for (replica in replicas) duplicate.addReplica(replica)
        for (i in nextClocks.indices) duplicate.nextClocks[i] = nextClocks[i]
        for (run in runs) duplicate.runs.add(run.copy())
        duplicate.length = length
        duplicate.cachedText = cachedText
        return duplicate
    }

    // ---------------------------------------------------------------- local editing

    /**
     * Inserts [insertedText] at visible [index] (0..[length]) as [replica]'s next characters and returns the delta.
     * The new characters go directly before the visible character at [index] (after any tombstones in between).
     *
     * [clocks] picks the new characters' clocks (docs/rtc.md §2.4, "Clock allocation"; a device passes its
     * [DeviceTextClocks]).
     *
     * @throws IllegalArgumentException if [index] is out of range or [replica] is the seed replica.
     * @throws IllegalStateException if [replica] would be the replica table's 257th entry ([MAX_REPLICAS]).
     */
    fun insert(replica: DeviceId, index: Int, insertedText: String, clocks: TextClocks = TextClocks.PerState, afterVisible: Boolean = false): TextDelta {
        require(index in 0..length) { "insert index $index outside 0..$length" }
        require(replica != SEED_REPLICA) { "the seed replica cannot edit" }
        if (insertedText.isEmpty()) return TextDelta(seedVersion)
        val replicaIndex = replicaIndexOrAdd(replica)
        val originRight: CharId?
        val originLeft: CharId?
        if (index == length && afterVisible) {
            // [afterVisible]: right after the last visible character, before the tombstones behind it, which may be
            // characters a split moved to another block (docs/rtc-r5.md §5.2): the server routes an insert anchored on one
            // of them there. Both origins are set, so the place is fixed (an open right origin let a tie-break put the text
            // behind those tombstones, where a later split point treated it unlike what the user saw).
            originLeft = lastVisibleId()
            originRight = if (originLeft == null) runs.firstOrNull()?.let { idOf(it, 0) } else idAfter(originLeft)
        } else if (index == length) {
            originRight = null
            originLeft = runs.lastOrNull()?.let { idOf(it, it.length - 1) }
        } else {
            val location = locateVisible(index)
            val run = runs[location.runIndex]
            originRight = idOf(run, location.offset)
            originLeft = when {
                location.offset > 0 -> idOf(run, location.offset - 1)
                location.runIndex > 0 -> runs[location.runIndex - 1].let { idOf(it, it.length - 1) }
                else -> null
            }
        }
        val textInsert = TextInsert(CharId(replica, allocateClocks(clocks, replicaIndex, insertedText.length)), originLeft, originRight, insertedText)
        integrateInsert(textInsert)
        return TextDelta(seedVersion, inserts = listOf(textInsert))
    }

    /**
     * Deletes the visible characters `index until index + deleteLength` and returns the delta.
     *
     * @param removed if given, receives the removed text as one [RemovedSpan] (for [undoDelete]).
     * @throws IllegalArgumentException if the range is outside the text.
     */
    fun delete(index: Int, deleteLength: Int, removed: MutableList<RemovedSpan>? = null): TextDelta {
        require(index >= 0 && deleteLength >= 0 && index + deleteLength <= length) {
            "delete range $index+$deleteLength outside 0..$length"
        }
        if (deleteLength == 0) return TextDelta(seedVersion)
        val ranges = ArrayList<TextDeleteRange>()
        var remaining = deleteLength
        var location = locateVisible(index)
        var runIndex = location.runIndex
        var offset = location.offset
        var lastId: CharId? = null
        while (remaining > 0) {
            val run = runs[runIndex]
            if (run.content != null && offset < run.length) {
                val take = minOf(run.length - offset, remaining)
                val replica = replicas[run.replica]
                val clock = run.clock + offset
                val previous = ranges.lastOrNull()
                if (previous != null && previous.replica == replica && previous.clock + previous.length == clock) {
                    ranges[ranges.size - 1] = previous.copy(length = previous.length + take)
                } else {
                    ranges.add(TextDeleteRange(replica, clock, take))
                }
                remaining -= take
                lastId = CharId(replica, clock + take - 1)
            }
            runIndex++
            offset = 0
        }
        removed?.add(RemovedSpan(lastId!!, text.substring(index, index + deleteLength)))
        for (range in ranges) deleteRange(replicaIndexByName.getValue(range.replica.value), range.clock, range.length)
        return TextDelta(seedVersion, deletes = ranges)
    }

    /**
     * Turns a full-text replacement into CRDT edits (docs/rtc.md §2.4, `block.editText` → delta): a deterministic
     * diff from [text] to [newText] (common prefix and suffix, then Myers on the middle; very large middles fall back
     * to one replacement), applied here as [replica]'s edits. Afterwards [text] equals [newText].
     *
     * @param removed if given, receives the removed text per replaced hunk (for [undoDelete]).
     */
    fun diffToDelta(newText: String, replica: DeviceId, removed: MutableList<RemovedSpan>? = null, clocks: TextClocks = TextClocks.PerState, afterVisible: Boolean = false): TextDelta {
        val hunks = TextDiff.hunks(text, newText)
        var inserts = emptyList<TextInsert>()
        var deletes = emptyList<TextDeleteRange>()
        // Right to left, so earlier hunks' indices stay valid.
        for (hunk in hunks.asReversed()) {
            if (hunk.deleteLength > 0) deletes = deletes + delete(hunk.start, hunk.deleteLength, removed).deletes
            if (hunk.insertText.isNotEmpty()) inserts = inserts + insert(replica, hunk.start, hunk.insertText, clocks, afterVisible).inserts
        }
        return TextDelta(seedVersion, inserts, deletes)
    }

    /**
     * Selective undo of one of my inserts (docs/rtc.md §4.4): deletes the still-visible characters that [delta]
     * inserted, keeping everyone else's edits. Returns the delta (empty when nothing is left to delete).
     *
     * @param removed if given, receives the removed text (to redo with [undoDelete]).
     */
    fun undoInsert(delta: TextDelta, removed: MutableList<RemovedSpan>? = null): TextDelta {
        val visibleIndices = ArrayList<Int>()
        for (textInsert in delta.inserts) {
            val replicaIndex = replicaIndexByName[textInsert.id.replica.value] ?: continue
            collectVisibleIndices(replicaIndex, textInsert.id.clock, textInsert.text.length, visibleIndices)
        }
        visibleIndices.sort()
        // Group consecutive indices into ranges; delete right to left so indices stay valid.
        val ranges = ArrayList<IntArray>()
        for (visibleIndex in visibleIndices) {
            val last = ranges.lastOrNull()
            if (last != null && last[0] + last[1] == visibleIndex) last[1]++ else ranges.add(intArrayOf(visibleIndex, 1))
        }
        var result = TextDelta(seedVersion)
        val spans = ArrayList<RemovedSpan>()
        for (range in ranges.asReversed()) result = delete(range[0], range[1], spans) + result
        removed?.addAll(spans.asReversed())
        return result
    }

    /**
     * Selective undo of one of my deletes (docs/rtc.md §4.4): re-inserts each removed span as new characters of
     * [replica], directly after the tombstone of its [RemovedSpan.anchor]. Spans whose anchor is not in this state
     * (only after an epoch reset) are skipped. Returns the delta.
     */
    fun undoDelete(spans: List<RemovedSpan>, replica: DeviceId, clocks: TextClocks = TextClocks.PerState): TextDelta {
        require(replica != SEED_REPLICA) { "the seed replica cannot edit" }
        val inserts = ArrayList<TextInsert>()
        for (span in spans) {
            if (span.text.isEmpty()) continue
            val anchorReplica = replicaIndexByName[span.anchor.replica.value] ?: continue
            val anchorRun = findRun(anchorReplica, span.anchor.clock)
            if (anchorRun < 0) continue
            val run = runs[anchorRun]
            val offset = (span.anchor.clock - run.clock).toInt()
            val originRight = when {
                offset + 1 < run.length -> idOf(run, offset + 1)
                anchorRun + 1 < runs.size -> idOf(runs[anchorRun + 1], 0)
                else -> null
            }
            val replicaIndex = replicaIndexOrAdd(replica)
            val textInsert = TextInsert(CharId(replica, allocateClocks(clocks, replicaIndex, span.text.length)), span.anchor, originRight, span.text)
            integrateInsert(textInsert)
            inserts.add(textInsert)
        }
        return TextDelta(seedVersion, inserts = inserts)
    }

    /**
     * The visible text the [deletes] would remove from this state, as [RemovedSpan]s for [undoDelete] (docs/rtc.md
     * §4.4: the inverse of a delta is computed from the state before it). A span is a run of removed characters that
     * are stored next to each other (no tombstone between them) and have consecutive ids of one replica; its anchor is
     * its last character, so its characters are exactly `anchor.clock − text.length + 1 … anchor.clock` (selective undo
     * records which characters a re-insert stands for, [io.hiki.core.operations.TextReplacement]). A tombstone splits a
     * span because text may come back there later: a span is typed again right after its anchor, so text typed between
     * two of its characters (deleted now, brought back by a redo) would land before the whole copy instead of in it.
     * Characters already deleted, or not in this state, contribute nothing.
     */
    fun removedSpans(deletes: List<TextDeleteRange>): List<RemovedSpan> {
        if (deletes.isEmpty()) return emptyList()
        val rangesByReplica = deletes.groupBy { it.replica.value }
        val spans = ArrayList<RemovedSpan>()
        val spanText = StringBuilder()
        var spanAnchor: CharId? = null
        fun flush() {
            val anchor = spanAnchor
            if (anchor != null && spanText.isNotEmpty()) spans.add(RemovedSpan(anchor, spanText.toString()))
            spanText.clear()
            spanAnchor = null
        }
        for (run in runs) {
            val content = run.content
            if (content == null) {
                flush()
                continue
            }
            val replica = replicas[run.replica]
            val ranges = rangesByReplica[replica.value]?.filter { it.clock < run.clock + run.length && it.clock + it.length > run.clock }
            if (ranges.isNullOrEmpty()) {
                flush()
                continue
            }
            for (offset in 0 until run.length) {
                val clock = run.clock + offset
                if (ranges.any { clock >= it.clock && clock - it.clock < it.length }) {
                    val previous = spanAnchor
                    if (previous != null && (previous.replica != replica || previous.clock + 1 != clock)) flush()
                    spanText.append(content[offset])
                    spanAnchor = CharId(replica, clock)
                } else {
                    flush()
                }
            }
        }
        flush()
        return spans
    }

    /**
     * The still-visible characters among the ids `first.clock … first.clock + count − 1` of `first.replica`, in document
     * order (for example what an insert put into a block that someone deleted, docs/rtc.md §2.5).
     */
    fun visibleText(first: CharId, count: Int): String {
        val replicaIndex = replicaIndexByName[first.replica.value] ?: return ""
        val indices = ArrayList<Int>()
        collectVisibleIndices(replicaIndex, first.clock, count, indices)
        val visible = text
        return buildString(indices.size) { for (index in indices.sorted()) append(visible[index]) }
    }

    // ---------------------------------------------------------------- remote deltas

    /**
     * Integrates a delta from any replica (including an echo of my own). Idempotent and commutative; validated in
     * full before anything changes, so a rejected delta leaves the state untouched. Never throws.
     */
    fun applyDelta(delta: TextDelta): TextDeltaResult {
        val error = try {
            validate(delta)
        } catch (exception: Exception) {
            TextDeltaError.Internal(exception.toString())
        }
        if (error != null) return TextDeltaResult.Rejected(error)
        return try {
            var changed = false
            for (textInsert in delta.inserts) changed = integrateInsert(textInsert) || changed
            for (range in delta.deletes) {
                changed = deleteRange(replicaIndexByName.getValue(range.replica.value), range.clock, range.length) || changed
            }
            TextDeltaResult.Applied(changed)
        } catch (exception: Exception) {
            TextDeltaResult.Rejected(TextDeltaError.Internal(exception.toString()))
        }
    }

    // ---------------------------------------------------------------- id ↔ index mapping

    /**
     * The id of the visible character at [index] (0 until [length]).
     *
     * @throws IllegalArgumentException if [index] is out of range.
     */
    fun idAt(index: Int): CharId {
        require(index in 0 until length) { "index $index outside 0 until $length" }
        val location = locateVisible(index)
        return idOf(runs[location.runIndex], location.offset)
    }

    /**
     * The visible caret index for an anchor on character [id] (docs/rtc.md §5): before a visible character is its
     * index, after it is its index + 1. A deleted character collapses to where it was (the number of visible
     * characters before it), whichever [side]. Null when [id] is not in this state.
     */
    fun indexOf(id: CharId, side: CaretSide): Int? {
        val replicaIndex = replicaIndexByName[id.replica.value] ?: return null
        var visibleBefore = 0
        for (run in runs) {
            if (run.replica == replicaIndex && id.clock >= run.clock && id.clock < run.clock + run.length) {
                if (run.content == null) return visibleBefore
                val index = visibleBefore + (id.clock - run.clock).toInt()
                return if (side == CaretSide.Before) index else index + 1
            }
            if (run.content != null) visibleBefore += run.length
        }
        return null
    }

    /** The ids of the visible characters, in document order (`visibleIds()[i]` is [idAt] `i`), in one pass. */
    fun visibleIds(): List<CharId> {
        val ids = ArrayList<CharId>(length)
        for (run in runs) {
            if (run.content == null) continue
            val replica = replicas[run.replica]
            for (offset in 0 until run.length) ids.add(CharId(replica, run.clock + offset))
        }
        return ids
    }

    /** The id of the last visible character, or null when nothing is visible. */
    private fun lastVisibleId(): CharId? {
        for (runIndex in runs.indices.reversed()) {
            val run = runs[runIndex]
            if (run.content != null) return idOf(run, run.length - 1)
        }
        return null
    }

    /** The ids of every character, visible and deleted, in sequence order. */
    fun allIds(): List<CharId> {
        val ids = ArrayList<CharId>()
        for (run in runs) {
            val replica = replicas[run.replica]
            for (offset in 0 until run.length) ids.add(CharId(replica, run.clock + offset))
        }
        return ids
    }

    /**
     * What this state holds, per replica in the table: its character ids (visible and deleted) as ascending, merged
     * `[start, length, …]` clock ranges (docs/rtc.md §2.5). What a device's `block.delete` carries, so the server can
     * tell exactly which characters it had not received.
     */
    fun seenRanges(): List<TextSeenRanges> {
        val intervals = List(replicas.size) { ArrayList<Long>() }
        for (run in runs) {
            intervals[run.replica] += run.clock
            intervals[run.replica] += run.length.toLong()
        }
        return replicas.mapIndexed { index, replica -> TextSeenRanges(replica, mergeRanges(intervals[index])) }
    }

    /**
     * The visible characters a holder of [seen] had not received (an id outside its replica's ranges; a replica not in
     * [seen] was not received at all), in document order, skipping replicas for which [isOwn] is true (the deleter's own
     * writes, which it has seen by definition even where the server placed them under other clocks). [seen] may list a
     * replica more than once and its ranges in any order (a sender's input: normalized here). [onUnseen] hears the
     * replica of every character it returns (conflict copy labels, docs/rtc.md §2.5).
     */
    fun unseenText(seen: List<TextSeenRanges>, onUnseen: (DeviceId) -> Unit = {}, isOwn: (DeviceId) -> Boolean): String {
        val pairsByReplica = HashMap<String, ArrayList<Long>>(seen.size * 2)
        for (entry in seen) pairsByReplica.getOrPut(entry.replica.value) { ArrayList() } += entry.ranges.take(entry.ranges.size / 2 * 2)
        val seenByReplica = pairsByReplica.mapValues { (name, pairs) -> TextSeenRanges(DeviceId(name), mergeRanges(pairs)) }
        return buildString {
            for (run in runs) {
                val content = run.content ?: continue
                val replica = replicas[run.replica]
                if (isOwn(replica)) continue
                val ranges = seenByReplica[replica.value]
                for (offset in 0 until run.length) {
                    if (ranges == null || !ranges.covers(run.clock + offset)) {
                        append(content[offset])
                        onUnseen(replica)
                    }
                }
            }
        }
    }

    /** The index of character [id] in the whole sequence (deleted characters counted), or null when it isn't here. */
    fun sequenceIndexOf(id: CharId): Int? {
        val replicaIndex = replicaIndexByName[id.replica.value] ?: return null
        var before = 0
        for (run in runs) {
            if (run.contains(replicaIndex, id.clock)) return before + (id.clock - run.clock).toInt()
            before += run.length
        }
        return null
    }

    /** The character (visible or deleted) right after [id] in the sequence; null at the end or when [id] isn't here. */
    fun idAfter(id: CharId): CharId? {
        val replicaIndex = replicaIndexByName[id.replica.value] ?: return null
        val runIndex = findRun(replicaIndex, id.clock)
        if (runIndex < 0) return null
        val run = runs[runIndex]
        val offset = (id.clock - run.clock).toInt()
        if (offset + 1 < run.length) return idOf(run, offset + 1)
        return runs.getOrNull(runIndex + 1)?.let { next -> idOf(next, 0) }
    }

    /** True when character [id] is in this state (visible or deleted). */
    fun contains(id: CharId): Boolean {
        val replicaIndex = replicaIndexByName[id.replica.value] ?: return false
        return findRun(replicaIndex, id.clock) >= 0
    }

    // ---------------------------------------------------------------- integration internals

    private fun validate(delta: TextDelta): TextDeltaError? {
        val deltaSeed = delta.seed
        if (deltaSeed != null && deltaSeed != seedVersion) return TextDeltaError.StaleSeed(seedVersion, deltaSeed)
        val newReplicas = HashSet<String>()
        for (textInsert in delta.inserts) {
            if (textInsert.id.replica.value !in replicaIndexByName) newReplicas.add(textInsert.id.replica.value)
        }
        if (replicas.size + newReplicas.size > MAX_REPLICAS) return TextDeltaError.TooManyReplicas(MAX_REPLICAS)
        for ((insertIndex, textInsert) in delta.inserts.withIndex()) {
            val clock = textInsert.id.clock
            val insertLength = textInsert.text.length
            if (insertLength == 0) return TextDeltaError.Invalid("empty insert ${textInsert.id}")
            if (clock < 0 || clock > Long.MAX_VALUE - insertLength) {
                return TextDeltaError.Invalid("clock out of range ${textInsert.id}")
            }
            val originLeft = textInsert.originLeft
            val originRight = textInsert.originRight
            for (origin in listOfNotNull(originLeft, originRight)) {
                if (origin.replica == textInsert.id.replica && origin.clock >= clock && origin.clock - clock < insertLength) {
                    return TextDeltaError.Invalid("insert ${textInsert.id} has its own character as origin")
                }
                if (!contains(origin) && !insertedBy(delta.inserts, insertIndex, origin.replica, origin.clock)) {
                    return TextDeltaError.UnknownOrigin(origin)
                }
            }
            if (originLeft != null && originRight != null && contains(originLeft) && contains(originRight) &&
                positionOf(originLeft) >= positionOf(originRight)
            ) {
                return TextDeltaError.CrossedOrigins(textInsert.id)
            }
        }
        crossedAmongOwnInserts(delta)?.let { return TextDeltaError.CrossedOrigins(it) }
        for (range in delta.deletes) {
            if (range.length <= 0 || range.clock < 0 || range.clock > Long.MAX_VALUE - range.length) {
                return TextDeltaError.Invalid("bad delete range $range")
            }
            val replicaIndex = replicaIndexByName[range.replica.value]
            val end = range.clock + range.length
            var current = range.clock
            while (current < end) {
                val runIndex = if (replicaIndex == null) -1 else findRun(replicaIndex, current)
                if (runIndex >= 0) {
                    current = runs[runIndex].clock + runs[runIndex].length
                    continue
                }
                val covering = delta.inserts.firstOrNull {
                    it.id.replica == range.replica && current >= it.id.clock && current - it.id.clock < it.text.length
                } ?: return TextDeltaError.UnknownDeleteTarget(CharId(range.replica, current))
                current = covering.id.clock + covering.text.length
            }
        }
        return null
    }

    /**
     * The first insert whose origins are crossed once the delta's earlier inserts are in place (an origin that is the
     * delta's own character, which the check in [validate] can't place before integrating). Integrating it would put a
     * run after its right origin, a state no decoder accepts (docs/rtc-r5.md §3.4, found as editor fuzz seed 72 for
     * translated deltas; a malicious or buggy client could send one directly). Null when none is crossed. Checked on a
     * copy, and only for a delta with such an origin (never in ordinary typing), so the state stays untouched.
     */
    private fun crossedAmongOwnInserts(delta: TextDelta): CharId? {
        val inserts = delta.inserts
        val needsCheck = inserts.withIndex().any { (index, textInsert) ->
            textInsert.originLeft != null && textInsert.originRight != null &&
                listOfNotNull(textInsert.originLeft, textInsert.originRight).any { insertedBy(inserts, index, it.replica, it.clock) }
        }
        if (!needsCheck) return null
        val scratch = copy()
        for (textInsert in inserts) {
            val left = textInsert.originLeft
            val right = textInsert.originRight
            if (left != null && right != null && scratch.contains(left) && scratch.contains(right) &&
                scratch.positionOf(left) >= scratch.positionOf(right)
            ) {
                return textInsert.id
            }
            scratch.integrateInsert(textInsert)
        }
        return null
    }

    private fun insertedBy(inserts: List<TextInsert>, before: Int, replica: DeviceId, clock: Long): Boolean {
        for (i in 0 until before) {
            val textInsert = inserts[i]
            if (textInsert.id.replica == replica && clock >= textInsert.id.clock &&
                clock - textInsert.id.clock < textInsert.text.length
            ) {
                return true
            }
        }
        return false
    }

    /** Integrates a validated insert, skipping characters that already exist. Returns whether anything was added. */
    private fun integrateInsert(textInsert: TextInsert): Boolean {
        val replicaIndex = replicaIndexOrAdd(textInsert.id.replica)
        val insertLength = textInsert.text.length
        val startClock = textInsert.id.clock
        val endClock = startClock + insertLength
        val originRight = textInsert.originRight?.let { refOf(it) }
        var changed = false
        var clock = startClock
        while (clock < endClock) {
            // Clocks at or past the replica's next free clock can't exist yet (the common case, no scan).
            val existing = if (clock >= nextClocks[replicaIndex]) -1 else findRun(replicaIndex, clock)
            if (existing >= 0) {
                clock = minOf(endClock, runs[existing].clock + runs[existing].length)
                continue
            }
            val segmentEnd = minOf(endClock, nextExistingClock(replicaIndex, clock))
            val left = if (clock == startClock) textInsert.originLeft?.let { refOf(it) } else Ref(replicaIndex, clock - 1)
            val content = textInsert.text.substring((clock - startClock).toInt(), (segmentEnd - startClock).toInt())
            integrateRun(
                Run(
                    replica = replicaIndex,
                    clock = clock,
                    length = content.length,
                    leftReplica = left?.replica ?: NONE,
                    leftClock = left?.clock ?: 0,
                    rightReplica = originRight?.replica ?: NONE,
                    rightClock = originRight?.clock ?: 0,
                    content = StringBuilder(content),
                ),
            )
            changed = true
            clock = segmentEnd
        }
        return changed
    }

    /**
     * Places a new run by the FugueMax rule ("YjsMod" in josephg/reference-crdts): scan right from the left origin
     * up to the right origin; runs whose left origin lies left of ours end the scan; runs with the same left origin
     * are ordered by their right origin (one further right goes first) and, on a full tie, by replica id.
     */
    private fun integrateRun(newRun: Run) {
        if (newRun.rightReplica != NONE) ensureRunStartsAt(newRun.rightReplica, newRun.rightClock)
        if (newRun.leftReplica != NONE) ensureRunEndsAt(newRun.leftReplica, newRun.leftClock)
        val leftRunIndex = if (newRun.leftReplica == NONE) -1 else findRun(newRun.leftReplica, newRun.leftClock)
        val rightRunIndex = if (newRun.rightReplica == NONE) runs.size else findRun(newRun.rightReplica, newRun.rightClock)
        val leftPosition = if (leftRunIndex < 0) START else position(leftRunIndex, runs[leftRunIndex].length - 1)
        val rightPosition = if (newRun.rightReplica == NONE) END else position(rightRunIndex, 0)
        var destination = leftRunIndex + 1
        var scanning = false
        var index = leftRunIndex + 1
        while (true) {
            if (!scanning) destination = index
            if (index == runs.size || index == rightRunIndex) break
            val other = runs[index]
            val otherLeft = if (other.leftReplica == NONE) START else positionOf(other.leftReplica, other.leftClock)
            if (otherLeft < leftPosition) break
            if (otherLeft == leftPosition) {
                val otherRight = if (other.rightReplica == NONE) END else positionOf(other.rightReplica, other.rightClock)
                if (otherRight < rightPosition) {
                    scanning = true
                } else if (otherRight == rightPosition) {
                    if (compareIds(newRun, other) < 0) break
                    scanning = false
                } else {
                    scanning = false
                }
            }
            index++
        }
        runs.add(destination, newRun)
        if (newRun.clock + newRun.length > nextClocks[newRun.replica]) {
            nextClocks[newRun.replica] = newRun.clock + newRun.length
        }
        length += newRun.length
        cachedText = null
        mergeWithNext(destination)
        mergeWithNext(destination - 1)
    }

    /** Marks the characters `clock until clock + count` of a replica deleted (all must exist). */
    private fun deleteRange(replicaIndex: Int, clock: Long, count: Int): Boolean {
        val end = clock + count
        var current = clock
        var changed = false
        while (current < end) {
            var runIndex = findRun(replicaIndex, current)
            check(runIndex >= 0) { "delete target $replicaIndex@$current missing" }
            var run = runs[runIndex]
            if (run.content == null) {
                current = run.clock + run.length
                continue
            }
            if (current > run.clock) {
                split(runIndex, (current - run.clock).toInt())
                runIndex++
                run = runs[runIndex]
            }
            if (end < run.clock + run.length) split(runIndex, (end - run.clock).toInt())
            length -= run.length
            run.content = null
            cachedText = null
            changed = true
            current = run.clock + run.length
            mergeWithNext(runIndex)
            mergeWithNext(runIndex - 1)
        }
        return changed
    }

    private fun collectVisibleIndices(replicaIndex: Int, clock: Long, count: Int, into: MutableList<Int>) {
        val end = clock + count
        var visibleBefore = 0
        for (run in runs) {
            val content = run.content
            if (content != null) {
                if (run.replica == replicaIndex) {
                    val from = maxOf(clock, run.clock)
                    val until = minOf(end, run.clock + run.length)
                    var current = from
                    while (current < until) {
                        into.add(visibleBefore + (current - run.clock).toInt())
                        current++
                    }
                }
                visibleBefore += run.length
            }
        }
    }

    // ---------------------------------------------------------------- run helpers

    private class VisibleLocation(val runIndex: Int, val offset: Int)

    /** The run and offset of the visible character at [index] (0 until [length]). */
    private fun locateVisible(index: Int): VisibleLocation {
        if (index >= length / 2) {
            // Walk from the end: typing usually happens near the end of long blocks.
            var visibleAfter = length
            for (runIndex in runs.indices.reversed()) {
                val run = runs[runIndex]
                if (run.content == null) continue
                visibleAfter -= run.length
                if (index >= visibleAfter) return VisibleLocation(runIndex, index - visibleAfter)
            }
        }
        var remaining = index
        for ((runIndex, run) in runs.withIndex()) {
            if (run.content == null) continue
            if (remaining < run.length) return VisibleLocation(runIndex, remaining)
            remaining -= run.length
        }
        error("visible index $index outside 0 until $length")
    }

    /** Run index of the last [findRun] hit; lookups search outward from it (edits are local). */
    private var lookupHint = 0

    /** Index of the run that contains character `(replicaIndex, clock)`, or −1. */
    internal fun findRun(replicaIndex: Int, clock: Long): Int {
        val size = runs.size
        if (size == 0) return -1
        val hint = lookupHint.coerceIn(0, size - 1)
        for (distance in 0..maxOf(hint, size - 1 - hint)) {
            val after = hint + distance
            if (after < size && runs[after].contains(replicaIndex, clock)) return after.also { lookupHint = it }
            val before = hint - distance
            if (distance > 0 && before >= 0 && runs[before].contains(replicaIndex, clock)) {
                return before.also { lookupHint = it }
            }
        }
        return -1
    }

    /** The smallest clock of [replicaIndex] greater than [clock] that exists, or [Long.MAX_VALUE]. */
    private fun nextExistingClock(replicaIndex: Int, clock: Long): Long {
        if (clock >= nextClocks[replicaIndex]) return Long.MAX_VALUE
        var next = Long.MAX_VALUE
        for (run in runs) if (run.replica == replicaIndex && run.clock > clock && run.clock < next) next = run.clock
        return next
    }

    private fun ensureRunStartsAt(replicaIndex: Int, clock: Long) {
        val runIndex = findRun(replicaIndex, clock)
        val offset = (clock - runs[runIndex].clock).toInt()
        if (offset > 0) split(runIndex, offset)
    }

    private fun ensureRunEndsAt(replicaIndex: Int, clock: Long) {
        val runIndex = findRun(replicaIndex, clock)
        val offset = (clock - runs[runIndex].clock).toInt() + 1
        if (offset < runs[runIndex].length) split(runIndex, offset)
    }

    /** Splits run [runIndex] into `[0, offset)` and `[offset, length)`; 0 < offset < length. */
    private fun split(runIndex: Int, offset: Int) {
        val run = runs[runIndex]
        val content = run.content
        val tail = Run(
            replica = run.replica,
            clock = run.clock + offset,
            length = run.length - offset,
            leftReplica = run.replica,
            leftClock = run.clock + offset - 1,
            rightReplica = run.rightReplica,
            rightClock = run.rightClock,
            content = content?.let { StringBuilder(it.substring(offset)) },
        )
        content?.setLength(offset)
        run.length = offset
        runs.add(runIndex + 1, tail)
    }

    /** Merges run [runIndex] with the run after it when they are one continuous run of one replica. */
    private fun mergeWithNext(runIndex: Int): Boolean {
        if (runIndex < 0 || runIndex + 1 >= runs.size) return false
        val first = runs[runIndex]
        val second = runs[runIndex + 1]
        if (!first.canMergeWith(second)) return false
        first.length += second.length
        second.content?.let { first.content!!.append(it) }
        runs.removeAt(runIndex + 1)
        return true
    }

    /** Document position of a character as a comparable number: run index in the high bits, offset in the low. */
    private fun position(runIndex: Int, offset: Int): Long = (runIndex.toLong() shl 32) or offset.toLong()

    private fun positionOf(replicaIndex: Int, clock: Long): Long {
        val runIndex = findRun(replicaIndex, clock)
        return position(runIndex, (clock - runs[runIndex].clock).toInt())
    }

    private fun positionOf(id: CharId): Long = positionOf(replicaIndexByName.getValue(id.replica.value), id.clock)

    private fun compareIds(first: Run, second: Run): Int {
        val byReplica = replicas[first.replica].value.compareTo(replicas[second.replica].value)
        return if (byReplica != 0) byReplica else first.clock.compareTo(second.clock)
    }

    private fun idOf(run: Run, offset: Int): CharId = CharId(replicas[run.replica], run.clock + offset)

    private class Ref(val replica: Int, val clock: Long)

    private fun refOf(id: CharId): Ref = Ref(replicaIndexByName.getValue(id.replica.value), id.clock)

    /** [count] fresh clocks of the replica at [replicaIndex] from [clocks]: never below its next free clock here. */
    private fun allocateClocks(clocks: TextClocks, replicaIndex: Int, count: Int): Long {
        val next = nextClocks[replicaIndex]
        val clock = clocks.allocate(replicas[replicaIndex], count, next)
        check(clock >= next && clock <= Long.MAX_VALUE - count) { "clock allocation $clock below the next free clock $next" }
        return clock
    }

    private fun replicaIndexOrAdd(replica: DeviceId): Int {
        replicaIndexByName[replica.value]?.let { return it }
        check(replicas.size < MAX_REPLICAS) { "a block text holds at most $MAX_REPLICAS replicas" }
        return addReplica(replica)
    }

    internal fun addReplica(replica: DeviceId): Int {
        replicas.add(replica)
        nextClocks.add(0)
        replicaIndexByName[replica.value] = replicas.size - 1
        return replicas.size - 1
    }

    /** For the decoder: installs decoded runs, recomputing derived fields. */
    internal fun installRuns(decoded: List<Run>) {
        runs.clear()
        runs.addAll(decoded)
        length = 0
        for (run in runs) {
            if (run.content != null) length += run.length
            if (run.clock + run.length > nextClocks[run.replica]) nextClocks[run.replica] = run.clock + run.length
        }
        cachedText = null
    }

    companion object {
        /** The replica table's capacity (docs/rtc.md §7). */
        const val MAX_REPLICAS: Int = 256

        /** The pseudo replica whose characters come from [seed] (docs/rtc.md §2.4). */
        val SEED_REPLICA: DeviceId = DeviceId("seed")

        /** Highest text version [seed] accepts (its clocks are `textVersion · 2³² + i`). */
        const val MAX_SEED_VERSION: Long = Int.MAX_VALUE.toLong()

        internal const val NONE: Int = -1
        private const val START: Long = -1L
        private const val END: Long = Long.MAX_VALUE

        /**
         * The implicit state of a plain block with [text] at [textVersion] (docs/rtc.md §2.4): one run of replica
         * [SEED_REPLICA] with clocks `textVersion · 2³² + 0 … text.length − 1`. Every replica seeding the same
         * `(text, textVersion)` gets identical ids and an identical encoding.
         *
         * @throws IllegalArgumentException if [textVersion] is outside `0..MAX_SEED_VERSION`.
         */
        fun seed(text: String, textVersion: Long): BlockText {
            require(textVersion in 0..MAX_SEED_VERSION) { "seed text version $textVersion out of range" }
            val state = BlockText(textVersion)
            val seedIndex = state.addReplica(SEED_REPLICA)
            if (text.isNotEmpty()) {
                state.installRuns(
                    listOf(
                        Run(seedIndex, textVersion shl 32, text.length, NONE, 0, NONE, 0, StringBuilder(text)),
                    ),
                )
            }
            return state
        }

        /** For the decoder: an empty state with [seedVersion] and the given replica table. */
        internal fun empty(seedVersion: Long, replicaTable: List<DeviceId>): BlockText {
            val state = BlockText(seedVersion)
            for (replica in replicaTable) state.addReplica(replica)
            return state
        }
    }
}

/**
 * Flat `[start, length, …]` clock ranges sorted by start with overlapping and touching ones merged (empty or negative
 * lengths dropped): the form [TextSeenRanges.covers] searches.
 */
internal fun mergeRanges(flat: List<Long>): List<Long> {
    val pairs = (0 until flat.size / 2).map { i -> flat[2 * i] to flat[2 * i + 1] }.filter { it.second > 0 }.sortedBy { it.first }
    val merged = ArrayList<Long>(pairs.size * 2)
    for ((start, length) in pairs) {
        val last = merged.size - 2
        if (last >= 0 && merged[last] + merged[last + 1] >= start) {
            merged[last + 1] = maxOf(merged[last] + merged[last + 1], start + length) - merged[last]
        } else {
            merged += start
            merged += length
        }
    }
    return merged
}

/**
 * One run of consecutive characters of one replica (`clock … clock + length − 1`). Character `k > 0` has character
 * `k − 1` as left origin; all share the right origin. [content] is null for tombstones.
 */
internal class Run(
    val replica: Int,
    val clock: Long,
    var length: Int,
    val leftReplica: Int,
    val leftClock: Long,
    val rightReplica: Int,
    val rightClock: Long,
    var content: StringBuilder?,
) {
    fun contains(replicaIndex: Int, characterClock: Long): Boolean =
        replica == replicaIndex && characterClock >= clock && characterClock < clock + length

    fun copy(): Run =
        Run(replica, clock, length, leftReplica, leftClock, rightReplica, rightClock, content?.let { StringBuilder(it) })

    /** True when [next] continues this run character by character (same replica, clocks, origins and deletedness). */
    fun canMergeWith(next: Run): Boolean =
        next.replica == replica &&
            next.clock == clock + length &&
            next.leftReplica == replica &&
            next.leftClock == clock + length - 1 &&
            next.rightReplica == rightReplica &&
            (rightReplica == BlockText.NONE || next.rightClock == rightClock) &&
            (next.content == null) == (content == null)
}
