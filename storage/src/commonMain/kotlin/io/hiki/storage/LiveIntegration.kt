package io.hiki.storage

import io.hiki.core.model.Block
import io.hiki.core.model.DeviceId
import io.hiki.core.model.Page
import io.hiki.core.model.Row
import io.hiki.core.operations.ApplyContext
import io.hiki.core.operations.ApplyResult
import io.hiki.core.operations.BlockTexts
import io.hiki.core.operations.Change
import io.hiki.core.operations.Operation
import io.hiki.core.operations.PageTitles
import io.hiki.core.operations.TextChanges
import io.hiki.core.operations.TextTarget
import io.hiki.core.operations.applyOperation
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Instant

/**
 * A text's version after a live operation was applied here ([LiveJournal]): a block's text version and device, or a
 * page's title version ([textDeviceId] null; docs/rtc-r5.md §6).
 */
internal data class LiveTextVersion(val textVersion: Long, val textDeviceId: DeviceId?)

/**
 * One live operation applied to the confirmed state (RTC R3): its text deltas (`block.textDelta` and, docs/rtc-r5.md §6,
 * `page.titleDelta`) and the text versions they left, and [arrival], its place in the order the socket delivered live
 * operations.
 */
internal class LiveJournalEntry(
    val arrival: Long,
    val deltas: List<Change>,
    val versions: Map<TextTarget, LiveTextVersion>,
)

/**
 * **The feed join for live text (RTC R3, docs/rtc.md §3).** The confirmed state holds feed rows plus the live
 * operations applied since. A feed whose request started before a live operation arrived may hold an older row of its
 * block; written as it is, it would drop the live characters until the next feed. So every live operation's text deltas
 * are kept here, numbered by arrival, and re-integrated into the rows a feed brings ([rejoin]: a CRDT union, the text
 * version the larger of the two). A feed requested after the operation arrived holds it already (the server commits
 * before it relays, and reads the feed after the request), so [forgetThrough] drops entries up to the arrival number
 * taken when the feed was requested. Only text joins; other fields of such an older row win until the next feed (at
 * most a lazy nudge away). Titles (docs/rtc-r5.md §6) join exactly like block text.
 */
internal class LiveJournal(private val capacity: Int = 2_000) {
    private val mutex = Mutex()
    private val entries = ArrayDeque<LiveJournalEntry>()
    private var arrivals = 0L

    /** The next arrival number (a live operation was received). */
    suspend fun nextArrival(): Long = mutex.withLock { ++arrivals }

    /** The last arrival number handed out: taken right before a feed is requested. */
    suspend fun lastArrival(): Long = mutex.withLock { arrivals }

    suspend fun record(entry: LiveJournalEntry) = mutex.withLock {
        if (entry.deltas.isEmpty()) return@withLock
        entries.addLast(entry)
        while (entries.size > capacity) entries.removeFirst()
    }

    /** The entries that arrived after [arrival] (a feed requested at [arrival] may not hold them). */
    suspend fun after(arrival: Long): List<LiveJournalEntry> = mutex.withLock { entries.filter { it.arrival > arrival } }

    /** A feed requested at [arrival] was integrated: what arrived until then is in the rows. */
    suspend fun forgetThrough(arrival: Long) = mutex.withLock { entries.removeAll { it.arrival <= arrival } }

    /** Everything (the workspace was replaced or adopted). */
    suspend fun clear() = mutex.withLock { entries.clear() }
}

/** Thrown inside a live rebase to roll it back: the live operation doesn't apply here (the feed brings it). */
internal class LiveNotApplicable : Exception("live operation not applicable")

/** The steps of applying live operations, inside a [LocalOperationWriter.rebase] (pending operations unwound). */
internal object LiveIntegration {
    /**
     * Applies another device's committed [operation] to the confirmed state as the server did (a confirmed apply: text
     * versions count up), recorded like feed rows. [ownDeltas]: this device's own text deltas the server already
     * accepted (acked, not yet confirmed by a feed) on the blocks or titles [operation] touches, integrated first:
     * another device's typing right after mine names my characters, which the confirmed state doesn't hold yet. Returns
     * the text versions written, or null when it doesn't apply (nothing written). Throws [LiveNotApplicable] when
     * [ownDeltas] were written but the operation still doesn't apply (the caller's rebase rolls back).
     */
    suspend fun RebaseScope.applyLive(operation: Operation, ownDeltas: List<Change>, at: Instant): Map<TextTarget, LiveTextVersion>? {
        if (movesArrivedAlready(operation)) return null
        if (ownDeltas.isNotEmpty()) {
            val joined = LinkedHashMap<TextTarget, Row>()
            for (change in ownDeltas) {
                val target = TextChanges.targetOf(change) ?: continue
                val delta = TextChanges.deltaOf(change) ?: continue
                val row = joined[target] ?: rowOf(target) ?: continue
                integrated(row, delta)?.let { joined[target] = it }
            }
            if (joined.isNotEmpty()) applyFeedRows(joined.values.toList())
        }
        return when (val result = applyOperation(confirmedView, operation, ApplyContext.confirmed(0, at))) {
            is ApplyResult.Rejected -> if (ownDeltas.isEmpty()) null else throw LiveNotApplicable()
            is ApplyResult.Applied -> {
                applyFeedRows(result.rowWrites.map { it.after })
                result.rowWrites.mapNotNull { write ->
                    when (val after = write.after) {
                        is Block -> TextTarget.OfBlock(after.id) to LiveTextVersion(after.textVersion, after.textDeviceId)
                        is Page -> TextTarget.OfTitle(after.id) to LiveTextVersion(after.titleVersion, null)
                        else -> null
                    }
                }.toMap()
            }
        }
    }

    /**
     * The join after a feed's rows were written: [entries] (live operations that arrived after the feed was requested)
     * are integrated again into their blocks and titles as the feed left them; the text version is the larger one.
     * Idempotent: a delta the row holds already changes nothing.
     */
    suspend fun RebaseScope.rejoin(entries: List<LiveJournalEntry>) {
        if (entries.isEmpty()) return
        val joined = LinkedHashMap<TextTarget, Row>()
        for (entry in entries) {
            for (change in entry.deltas) {
                val target = TextChanges.targetOf(change) ?: continue
                val delta = TextChanges.deltaOf(change) ?: continue
                val row = joined[target] ?: rowOf(target) ?: continue
                var next = integrated(row, delta) ?: row
                val version = entry.versions[target]
                if (version != null) next = withLargerVersion(next, version)
                if (next != row) joined[target] = next
            }
        }
        if (joined.isNotEmpty()) applyFeedRows(joined.values.toList())
    }

    /**
     * True when [operation] holds a move (docs/rtc-r5.md §5) whose effect the confirmed state shows already: a split whose
     * new block exists, a merge whose block is in the trash. A relay can arrive after a feed that already holds its
     * operation (the server commits, a feed reads, then the relay lands): text deltas, deletes and restores apply again
     * harmlessly, a move doesn't (a split replayed after later edits moves their text out again and restores its block;
     * live editor fuzz seed 266). Such an operation is left to the feed, which has it. A restore-split (the undo of a
     * merge, whose block exists in the trash) is left to the feed too.
     */
    private suspend fun RebaseScope.movesArrivedAlready(operation: Operation): Boolean = operation.changes.any { change ->
        when (change) {
            is Change.BlockSplit -> confirmedView.block(change.newBlockId) != null
            is Change.BlockMerge -> confirmedView.block(change.blockId)?.deleted == true
            else -> false
        }
    }

    private suspend fun RebaseScope.rowOf(target: TextTarget): Row? = when (target) {
        is TextTarget.OfBlock -> confirmedView.block(target.blockId)
        is TextTarget.OfTitle -> confirmedView.page(target.pageId)
    }

    /** [row] with [delta] integrated into its text (a block's) or title (a page's); null when nothing was written. */
    private fun integrated(row: Row, delta: io.hiki.core.text.TextDelta): Row? = when (row) {
        is Block -> (BlockTexts.integrate(row, delta) as? BlockTexts.TextWrite.Written)?.let { row.copy(text = it.text, textState = it.textState) }
        is Page -> (PageTitles.integrate(row, delta) as? BlockTexts.TextWrite.Written)?.let { PageTitles.written(row, it) }
        else -> null
    }

    private fun withLargerVersion(row: Row, version: LiveTextVersion): Row = when {
        row is Block && version.textVersion > row.textVersion -> row.copy(textVersion = version.textVersion, textDeviceId = version.textDeviceId)
        row is Page && version.textVersion > row.titleVersion -> row.copy(titleVersion = version.textVersion)
        else -> row
    }
}
