package io.hiki.core.operations

import io.hiki.core.model.BlockId
import io.hiki.core.model.DeviceId
import io.hiki.core.text.BlockText
import io.hiki.core.text.CharId
import io.hiki.core.text.TextClocks
import io.hiki.core.text.TextDeleteRange
import io.hiki.core.text.TextDelta
import io.hiki.core.text.TextInsert

/**
 * What a device's writer does to the text changes of an operation right before it applies them locally and puts them
 * in the outbox (docs/rtc.md §2.4, "the client rule"). Storage's `LocalOperationWriter` runs it on every operation,
 * after [TextUndo.resolve].
 *
 * - **`block.editText` becomes `block.textDelta`** (only with `fullTextAsDeltas`, which the page editor asks for). A
 *   full-text write from the editor's commands (Enter, merge, paste, formatting, indent, tables…) would otherwise be
 *   diffed again on the server, against the server's state, under the device's `~diff` replica, where the ids can
 *   differ from the ones the device's optimistic diff picked; a later delta of the device would then name characters
 *   that mean something else on the server (text lands in the wrong place, can even split a surrogate pair). Diffed
 *   here, against the device's local optimistic state with the device's own replica, the server integrates exactly
 *   the local ids, and concurrent edits merge. A **stale** write ([detectTextConflict] on the local state: it was made
 *   on an older text than another device's newer one here) becomes the same delta plus the conflict copy the server
 *   would have made (§6.5: the block's text before, right after it), so the editor never leaves `~diff` ids of its
 *   own. Its label is the unnamed form: the copied text is another device's, whose person this device can't name
 *   (docs/rtc.md §2.5 "Labels": no name rather than a guess).
 *   Kept as `block.editText`: a block an earlier change of the same operation rewrote in a way not tracked here
 *   (`block.create`, `database.set`, `formula.rewrite`, `view.renameSharedField`, an unknown kind), a missing or
 *   unreadable block, an unchanged text, a full replica table. Other local writers keep their diffs of the `~diff`
 *   replica: only the editor coordinates its in-memory replica with the store (it never holds unwritten ids of the
 *   device in a block when it submits), and another writer's own ids could collide with the editor's unwritten ones.
 * - **A delta's typed runs are coalesced** ([TextDelta.coalesced]): the editor batches keystrokes into one delta of
 *   one insert each; merged, a run of typing is one insert, as the state stores it (docs/rtc-r5.md §2). Same result.
 * - **A delta that reuses one of the device's clocks gets fresh ids.** Impossible by construction since every id of
 *   the device comes from its one counter ([clocks], a [io.hiki.core.text.DeviceTextClocks]; docs/rtc.md §2.4, "Clock
 *   allocation"), kept as a backstop: an insert under an existing id would be skipped everywhere as a duplicate (the
 *   typed text would silently vanish). Re-numbered, it at worst lands next to a character it did not mean.
 *
 * Every id this picks (diffs, undo re-inserts, re-numbered inserts) comes from [clocks], inside the writer's
 * transaction.
 */
object LocalTextWrites {
    suspend fun prepare(
        changes: List<Change>,
        view: StateView,
        deviceId: DeviceId,
        fullTextAsDeltas: Boolean,
        clocks: TextClocks = TextClocks.PerState,
        replacements: MutableList<TextReplacement> = ArrayList(),
    ): List<Change> {
        val resolved = withSeenRanges(TextUndo.resolve(changes, view, deviceId, clocks, replacements), view)
            .let { withTitles -> preparedTitles(withTitles, view, deviceId, fullTextAsDeltas, clocks) }
        if (resolved.none { it is Change.BlockEditText || it is Change.BlockTextDelta }) return resolved
        val states = HashMap<BlockId, BlockText?>()
        val untracked = HashSet<BlockId>()
        var everyBlockUntracked = false
        suspend fun stateOf(blockId: BlockId): BlockText? {
            if (everyBlockUntracked || blockId in untracked) return null
            if (blockId in states) return states[blockId]
            return view.block(blockId)?.let(BlockTexts::stateOf).also { states[blockId] = it }
        }
        val copied = HashSet<BlockId>()
        val conflictCopies = ArrayList<Change.BlockCreate>()
        val prepared = resolved.map { change ->
            when (change) {
                is Change.BlockEditText -> {
                    val state = if (fullTextAsDeltas) stateOf(change.blockId) else null
                    val block = view.block(change.blockId)
                    val delta = if (state != null && block != null) asDelta(change, state, deviceId, clocks) else null
                    if (delta == null) {
                        // Applied as a diff of the `~diff` replica: the tracked state no longer matches.
                        untracked += change.blockId
                        return@map change
                    }
                    if (block != null && detectTextConflict(block, change, deviceId) && block.text.isNotEmpty() && copied.add(block.id)) {
                        conflictCopies += conflictCopyChanges(block, copyBound(view, block, resolved), author = null, BlockId::generate)
                    }
                    delta
                }
                is Change.BlockTextDelta -> {
                    val state = stateOf(change.blockId) ?: return@map change
                    // One insert per typed run instead of one per keystroke (docs/rtc-r5.md §2, "Coalescing").
                    val delta = withoutReusedClocks(state, change.delta.coalesced(), deviceId, clocks)
                    state.applyDelta(delta)
                    if (delta === change.delta) change else Change.BlockTextDelta(change.blockId, delta)
                }
                is Change.BlockCreate -> change.also { untracked += it.blockId }
                is Change.DatabaseSet -> change.also { untracked += it.blockId }
                is Change.RewriteFormula, is Change.RenameSharedField, is Change.Unknown -> change.also { everyBlockUntracked = true }
                else -> change
            }
        }
        return prepared + conflictCopies
    }

    /**
     * Titles (docs/rtc-r5.md §6), as block text above: with [fullTextAsDeltas] (the page editor) a `page.rename` becomes
     * a `page.titleDelta` of the device's own ids, diffed against the local optimistic title (no conflict copy: titles
     * have none), so the editor never leaves `~diff` title ids of its own. Every `page.titleDelta` is coalesced and gets
     * fresh ids if it reuses a clock. Kept as `page.rename` (applied as a `~diff` diff, with its "Undo anyway"
     * precondition): other writers (the sidebar's rename dialog, database row titles, imports), a page an earlier
     * change of the operation created, a missing or unreadable title, an unchanged one, a full replica table.
     */
    private suspend fun preparedTitles(changes: List<Change>, view: StateView, deviceId: DeviceId, fullTextAsDeltas: Boolean, clocks: TextClocks): List<Change> {
        if (changes.none { it is Change.PageTitleDelta || (fullTextAsDeltas && it is Change.PageRename) }) return changes
        val states = HashMap<io.hiki.core.model.PageId, BlockText?>()
        val untracked = HashSet<io.hiki.core.model.PageId>()
        var everyPageUntracked = false
        suspend fun stateOf(pageId: io.hiki.core.model.PageId): BlockText? {
            if (everyPageUntracked || pageId in untracked) return null
            if (pageId in states) return states[pageId]
            return view.page(pageId)?.let(PageTitles::stateOf).also { states[pageId] = it }
        }
        return changes.map { change ->
            when (change) {
                is Change.PageRename -> {
                    val state = if (fullTextAsDeltas) stateOf(change.pageId) else null
                    if (state == null || state.text == change.title) {
                        untracked += change.pageId
                        return@map change
                    }
                    val delta = try {
                        state.copy().diffToDelta(change.title, deviceId, clocks = clocks)
                    } catch (exception: IllegalStateException) {
                        null // the replica table is full
                    } catch (exception: IllegalArgumentException) {
                        null
                    }
                    if (delta == null) {
                        untracked += change.pageId
                        return@map change
                    }
                    state.applyDelta(delta)
                    Change.PageTitleDelta(change.pageId, delta)
                }
                is Change.PageTitleDelta -> {
                    val state = stateOf(change.pageId) ?: return@map change
                    val delta = withoutReusedClocks(state, change.delta.coalesced(), deviceId, clocks)
                    state.applyDelta(delta)
                    if (delta === change.delta) change else Change.PageTitleDelta(change.pageId, delta)
                }
                is Change.PageCreate -> change.also { untracked += it.pageId }
                is Change.Unknown -> change.also { everyPageUntracked = true }
                else -> change
            }
        }
    }

    /**
     * Every `block.delete` of a block that exists here gets the ids its state holds in the local optimistic state
     * (per replica, as clock ranges) (docs/rtc.md §2.5, "Deleting text you haven't seen"), unless it carries one already: the server then copies
     * text someone else typed into it that this device hadn't received. Also when the block is deleted here already (a
     * no-op locally): someone may have restored it on the server and typed into it meanwhile. Read before the
     * operation's own text changes, which only add this device's ids (seen by definition) or delete ids it has seen.
     */
    internal suspend fun withSeenRanges(changes: List<Change>, view: StateView): List<Change> {
        if (changes.none { it is Change.BlockDelete && it.seen == null }) return changes
        return changes.map { change ->
            if (change !is Change.BlockDelete || change.seen != null) return@map change
            val block = view.block(change.blockId) ?: return@map change
            val state = BlockTexts.stateOf(block) ?: return@map change
            val ranges = state.seenRanges()
            // Too many to send: "saw nothing" (the server copies every other person's text; a spare copy, never a loss).
            change.copy(seen = if (ranges.sumOf { it.ranges.size / 2 } > io.hiki.core.text.TextSeenRanges.MAX_RANGES) emptyList() else ranges)
        }
    }

    /** [change] as a delta of [deviceId] on [state] (which is advanced by it), or null when it stays a full-text write. */
    private fun asDelta(change: Change.BlockEditText, state: BlockText, deviceId: DeviceId, clocks: TextClocks): Change.BlockTextDelta? {
        if (state.text == change.text) return null
        val delta = try {
            state.copy().diffToDelta(change.text, deviceId, clocks = clocks, afterVisible = true)
        } catch (exception: IllegalStateException) {
            return null // the replica table is full
        } catch (exception: IllegalArgumentException) {
            return null
        }
        state.applyDelta(delta)
        return Change.BlockTextDelta(change.blockId, delta)
    }

    /**
     * Where a conflict copy of [block] must end: before its next sibling, and before any block the operation itself
     * puts right after it (Enter's new block), like the server's copy that comes after the whole operation.
     */
    private suspend fun copyBound(view: StateView, block: io.hiki.core.model.Block, changes: List<Change>): io.hiki.core.ordering.FractionalIndex? {
        val placed = changes.mapNotNull { change ->
            when (change) {
                is Change.BlockCreate -> change.position.takeIf { change.pageId == block.pageId }
                is Change.BlockMove -> change.position.takeIf { change.pageId == block.pageId }
                else -> null
            }
        }.filter { it > block.position }
        return (placed + listOfNotNull(view.nextSiblingPosition(block.id))).minOrNull()
    }

    /**
     * [delta] with every insert of [deviceId] whose ids [state] already holds moved to fresh clocks (and the delta's own
     * references to them, origins and deletes, moved along). The same object when nothing is reused.
     */
    internal fun withoutReusedClocks(state: BlockText, delta: TextDelta, deviceId: DeviceId, clocks: TextClocks = TextClocks.PerState): TextDelta {
        val reused = delta.inserts.filter { insert ->
            insert.id.replica == deviceId && (0 until insert.text.length).any { offset -> state.contains(CharId(deviceId, insert.id.clock + offset)) }
        }
        if (reused.isEmpty()) return delta
        val ownEnd = delta.inserts.filter { it.id.replica == deviceId }.maxOf { it.id.clock + it.text.length }
        var atLeast = maxOf(state.nextClockOf(deviceId), ownEnd)
        val moved = reused.map { insert ->
            val clock = clocks.allocate(deviceId, insert.text.length, atLeast)
            atLeast = clock + insert.text.length
            insert to clock
        }
        fun movedId(id: CharId?): CharId? {
            if (id == null || id.replica != deviceId) return id
            for ((insert, newClock) in moved) {
                val offset = id.clock - insert.id.clock
                if (offset >= 0 && offset < insert.text.length) return CharId(deviceId, newClock + offset)
            }
            return id
        }
        val inserts = delta.inserts.map { insert ->
            TextInsert(movedId(insert.id)!!, movedId(insert.originLeft), movedId(insert.originRight), insert.text)
        }
        val deletes = ArrayList<TextDeleteRange>()
        for (range in delta.deletes) {
            if (range.replica != deviceId) {
                deletes += range
                continue
            }
            for (offset in 0 until range.length) {
                val id = movedId(CharId(deviceId, range.clock + offset))!!
                val last = deletes.lastOrNull()
                if (last != null && last.replica == deviceId && last.clock + last.length == id.clock) {
                    deletes[deletes.size - 1] = last.copy(length = last.length + 1)
                } else {
                    deletes += TextDeleteRange(deviceId, id.clock, 1)
                }
            }
        }
        println("Hiki: a text delta reused clocks of $deviceId; moved ${reused.size} insert(s) to fresh ids")
        return TextDelta(delta.seed, inserts, deletes)
    }
}
