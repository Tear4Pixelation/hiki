package io.hiki.core.operations

import io.hiki.core.model.DeviceId
import io.hiki.core.text.BlockText
import io.hiki.core.text.CharId
import io.hiki.core.text.RemovedSpan
import io.hiki.core.text.TextDeleteRange
import io.hiki.core.text.TextDelta
import io.hiki.core.text.TextClocks
import io.hiki.core.text.TextInsert

/**
 * Selective text undo (docs/rtc.md §4.4): undoing a `block.textDelta` reverts only that delta's own effect. The
 * characters it inserted are deleted again (by id, wherever they are now), and the text it deleted is typed again
 * right after the tombstone it left. Everyone else's edits in between stay, so a text undo never asks "Undo anyway?",
 * except after an epoch reset of the block (docs/rtc-r5.md §3.5): its ids are gone, and the forced undo writes the
 * block's text from before the change back ([UndoPrecondition.TextEpochIs]).
 *
 * The inverse can't be a ready delta: re-inserted text needs fresh ids of the device that runs the undo, picked from
 * the state at undo time (the clock-reuse invariant, [BlockTexts]). So [inverseOf] returns a **template**, a
 * `block.textDelta` whose re-inserts use the placeholder replica [PLACEHOLDER_REPLICA] (anchor in `originLeft`, the
 * text to type again), and [resolve] turns templates into real deltas right before they are written: in the undo
 * preview (`planUndo`) and in the device's writer (storage's `LocalOperationWriter`). An unresolved template is
 * rejected by apply (its inserts don't use the operation's device), so it can never be written by mistake.
 */
object TextUndo {
    /** The replica of a template's re-inserts; never a device id. */
    val PLACEHOLDER_REPLICA: DeviceId = DeviceId("undo")

    /** True if [change] is a template that [resolve] must turn into a real delta first. */
    fun isTemplate(change: Change): Boolean =
        TextChanges.deltaOf(change)?.inserts?.any { it.id.replica == PLACEHOLDER_REPLICA } == true

    /**
     * The undo of [change] (a `block.textDelta` or, docs/rtc-r5.md §6, a `page.titleDelta`: selective title undo) as one
     * [UndoChange] with [UndoPrecondition.Always], computed from [viewBefore] (the state just before it applies): delete
     * the characters it inserts (those not already in the state), re-type the visible text it deletes. Empty when it
     * changes nothing that could be undone, or the row or its state can't be read.
     */
    suspend fun inverseOf(change: Change, viewBefore: RowReader): List<UndoChange> {
        val target = TextChanges.targetOf(change) ?: return emptyList()
        val delta = TextChanges.deltaOf(change) ?: return emptyList()
        val before = TextChanges.stateOf(viewBefore, target) ?: return emptyList()
        val deletes = delta.inserts
            .filter { !before.contains(it.id) }
            .map { TextDeleteRange(it.id.replica, it.id.clock, it.text.length) }
        val reinserts = before.removedSpans(delta.deletes).mapIndexed { index, span ->
            TextInsert(CharId(PLACEHOLDER_REPLICA, index.toLong()), originLeft = span.anchor, text = span.text)
        }
        if (deletes.isEmpty() && reinserts.isEmpty()) return emptyList()
        val template = TextChanges.changeOf(target, TextDelta(seed = null, inserts = reinserts, deletes = deletes))
        val precondition = when (target) {
            // docs/rtc-r5.md §3.5: after an epoch reset the ids are gone; "Undo anyway" then writes the text before back.
            is TextTarget.OfBlock -> UndoPrecondition.TextEpochIs(target.blockId, before.seedVersion, before.text)
            // Titles are never reset (title reseeds are not built, docs/rtc-r5.md §6): their ids stay.
            is TextTarget.OfTitle -> UndoPrecondition.Always
        }
        return listOf(UndoChange(template, precondition))
    }

    /**
     * [changes] with every template ([isTemplate]) turned into a real delta of [deviceId], in order, against the
     * states [reader] holds now plus the earlier changes' text deltas (so two templates for one block get distinct
     * clocks). Deletes of characters this state doesn't hold are dropped; spans whose anchor it doesn't hold are
     * skipped ([BlockText.undoDelete]). A template for a block that is gone or unreadable stays as it is (apply then
     * rejects it). Other changes pass through unchanged. [clocks]: where the re-inserts' clocks come from (the device's
     * writer passes its [io.hiki.core.text.DeviceTextClocks]; a preview that is thrown away may use the state's).
     *
     * [replacements]: the characters earlier undo changes of the same undo step typed again ([TextReplacement]); each
     * change is [translated] by them first, and every re-insert resolved here is added (the caller keeps them for the
     * undo steps still on its stacks, [UndoManager]).
     */
    suspend fun resolve(
        changes: List<Change>,
        reader: RowReader,
        deviceId: DeviceId,
        clocks: TextClocks = TextClocks.PerState,
        replacements: MutableList<TextReplacement> = ArrayList(),
    ): List<Change> {
        if (changes.none { isTemplate(it) || TextChanges.deltaOf(it)?.seed == null && TextChanges.isTextDelta(it) }) return changes
        val states = HashMap<TextTarget, BlockText?>()
        suspend fun stateOf(target: TextTarget): BlockText? =
            if (target in states) states[target] else TextChanges.stateOf(reader, target).also { states[target] = it }
        return changes.map { original ->
            val change = translated(original, replacements)
            val target = TextChanges.targetOf(change) ?: return@map change
            val delta = TextChanges.deltaOf(change) ?: return@map change
            val state = stateOf(target) ?: return@map change
            if (!isTemplate(change)) {
                state.applyDelta(delta)
                // A block delta without a seed (an undo's deletes) names ids of this state's epoch: say so, so the server
                // can translate it if the block is reset before it arrives (docs/rtc-r5.md §3.4). Titles have no epochs.
                return@map if (change is Change.BlockTextDelta && delta.seed == null) change.copy(delta = delta.copy(seed = state.seedVersion)) else change
            }
            val deletes = delta.deletes.filter {
                state.contains(CharId(it.replica, it.clock)) && state.contains(CharId(it.replica, it.clock + it.length - 1))
            }
            val spans = delta.inserts.mapNotNull { insert -> insert.originLeft?.let { RemovedSpan(it, insert.text) } }
            val reinserts = ArrayList<TextInsert>(spans.size)
            val typedAgain = ArrayList<TextReplacement>(spans.size)
            try {
                for (span in spans) {
                    val reinsert = state.undoDelete(listOf(span), deviceId, clocks).inserts.singleOrNull() ?: continue
                    reinserts += reinsert
                    // The span's characters have consecutive ids ending at its anchor ([BlockText.removedSpans]).
                    val length = span.text.length
                    typedAgain += TextReplacement(target, CharId(span.anchor.replica, span.anchor.clock - length + 1), reinsert.id, length)
                }
            } catch (exception: IllegalStateException) {
                return@map change // the replica table is full: apply rejects the template
            }
            replacements += typedAgain
            val resolved = TextDelta(state.seedVersion, reinserts, deletes)
            state.applyDelta(TextDelta(deletes = deletes))
            TextChanges.changeOf(target, resolved)
        }
    }

    /**
     * [change] (an undo change: a template, or a delta without a seed) with its deletes moved to the characters that
     * [replacements] typed again in place of the ones it names, in order (a later replacement may replace an earlier
     * one's characters). Any other change is returned as it is.
     *
     * Why: undoing a delete types its text again under new ids ([resolve]); an older undo step that deletes the same
     * text (the undo of the typing that inserted it) names the old ids, which are tombstones by then, and would delete
     * nothing: typed text came back after undoing everything (user report: Ctrl+Backspace, then undo twice).
     */
    fun translated(change: Change, replacements: List<TextReplacement>): Change {
        if (replacements.isEmpty()) return change
        val target = TextChanges.targetOf(change) ?: return change
        val delta = TextChanges.deltaOf(change) ?: return change
        if (delta.seed != null || delta.deletes.isEmpty()) return change
        var deletes = delta.deletes
        for (replacement in replacements) {
            if (replacement.target != target) continue
            deletes = deletes.flatMap { range -> replacement.applyTo(range) }
        }
        if (deletes == delta.deletes) return change
        return TextChanges.changeOf(target, delta.copy(deletes = deletes))
    }
}

/**
 * Selective undo typed the characters `old.clock … old.clock + length − 1` of [old]'s replica in [target] again, as the
 * new characters `new.clock … new.clock + length − 1` of [new]'s replica ([TextUndo.resolve]). The old ones stay
 * tombstones; undo steps that name them mean the new ones now ([TextUndo.translated]).
 */
data class TextReplacement(val target: TextTarget, val old: CharId, val new: CharId, val length: Int) {
    /** [range] with the ids this replacement covers moved to their new characters (split where it covers only part). */
    fun applyTo(range: TextDeleteRange): List<TextDeleteRange> {
        if (range.replica != old.replica) return listOf(range)
        val overlapStart = maxOf(range.clock, old.clock)
        val overlapEnd = minOf(range.clock + range.length, old.clock + length)
        if (overlapStart >= overlapEnd) return listOf(range)
        val pieces = ArrayList<TextDeleteRange>(3)
        if (range.clock < overlapStart) pieces += TextDeleteRange(range.replica, range.clock, (overlapStart - range.clock).toInt())
        pieces += TextDeleteRange(new.replica, new.clock + (overlapStart - old.clock), (overlapEnd - overlapStart).toInt())
        if (overlapEnd < range.clock + range.length) pieces += TextDeleteRange(range.replica, overlapEnd, (range.clock + range.length - overlapEnd).toInt())
        return pieces
    }
}
