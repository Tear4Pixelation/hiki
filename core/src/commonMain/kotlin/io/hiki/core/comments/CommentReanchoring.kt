package io.hiki.core.comments

import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.CommentThreadRow
import io.hiki.core.notifications.CommentLevel
import io.hiki.core.operations.BlockTexts
import io.hiki.core.operations.Change
import io.hiki.core.operations.CompoundEdit
import io.hiki.core.text.BlockText

/**
 * The editor's own re-anchoring (docs/comments.md §4.2): Enter and Backspace move text between blocks under new character
 * ids (rtc.md §2.6), and a paste of a cut brings blocks back under new ids, so the editor that made the edit writes
 * `comment.reanchor` for the threads whose text moved, **in the same operation** (one undo step). Append the result to
 * the last operation of the [CompoundEdit]. Each re-anchoring carries raw offsets in the target block's new text
 * ([TextRange]); apply turns them into character ids against the block's state where it applies, so the ids a writer
 * assigns later (a merge's insert) are named correctly.
 *
 * [stateOf] gives a block's text CRDT as the editor holds it (defaults to the row's stored state or seed); anchors are
 * resolved in it before the edit. Pure; returns nothing to do as an empty list. Copy and Duplicate call nothing: comments
 * stay on the original (§4.2).
 */
object CommentReanchoring {
    /**
     * After Enter in block [blockIndex] of [before] with the selection `selectionStart until selectionEnd` (what
     * `CompoundEdits.enter` got): text threads wholly in the moved tail go to the new block at the same text; a range
     * across the split point stays in the first block, shortened; block threads stay.
     */
    fun afterEnter(
        threads: List<CommentThreadRow>,
        before: List<Block>,
        edit: CompoundEdit,
        blockIndex: Int,
        selectionStart: Int,
        selectionEnd: Int,
        stateOf: (Block) -> BlockText? = BlockTexts::stateOf,
    ): List<Change> {
        val first = before.getOrNull(blockIndex) ?: return emptyList()
        val beforeIds = before.mapTo(HashSet()) { it.id }
        val created = edit.result.blocks.firstOrNull { it.id !in beforeIds } ?: return emptyList()
        val firstAfter = edit.result.blocks.firstOrNull { it.id == first.id } ?: return emptyList()
        val selectionLength = (selectionEnd - selectionStart).coerceAtLeast(0)
        val withoutSelection = if (selectionLength == 0) first.text else first.text.removeRange(selectionStart, selectionEnd)
        // Where the tail starts in the text without the selection: the first block keeps what is before it.
        val splitAt = when {
            withoutSelection.startsWith(firstAfter.text) && created.text.endsWith(withoutSelection.substring(firstAfter.text.length)) -> firstAfter.text.length
            created.text.endsWith(withoutSelection) -> 0
            else -> return emptyList()
        }
        val tailLength = withoutSelection.length - splitAt
        if (tailLength == 0) return emptyList()
        val shift = created.text.length - tailLength - splitAt
        fun withoutSelectionOffset(offset: Int): Int = when {
            offset >= selectionEnd -> offset - selectionLength
            offset > selectionStart -> selectionStart
            else -> offset
        }
        val state = stateOf(first) ?: return emptyList()
        val result = ArrayList<Change>()
        for (thread in live(threads, first.id)) {
            if (thread.level != CommentLevel.Text) continue
            val anchor = thread.anchor ?: continue
            val range = CommentAnchors.resolve(state, anchor) as? AnchorResolution.Range ?: continue
            val start = withoutSelectionOffset(range.start)
            val end = withoutSelectionOffset(range.endExclusive)
            if (end <= start) continue
            if (start < splitAt) {
                // Across the split: it stays in the first block, shortened to what is left there, which becomes its quote
                // (so the server's healing pass sees a healthy thread, §4.3).
                if (end > splitAt) {
                    val kept = TextRange(start, splitAt)
                    result += Change.CommentReanchor(thread.id, CommentLevel.Text, blockId = first.id, range = kept, quote = withoutSelection.substring(start, splitAt))
                }
                continue
            }
            result += Change.CommentReanchor(thread.id, CommentLevel.Text, blockId = created.id, range = TextRange(start + shift, end + shift), quote = anchor.quote)
        }
        return result
    }

    /**
     * After Backspace at the start of block [blockIndex] (`CompoundEdits.mergeWithPrevious(before, blockIndex)`; for
     * Delete at the end of block `i`, `mergeWithNext(before, i)`, pass `i + 1`): the second block's text threads go to the
     * same text in the first; its block threads become text threads on the merged-in span (they were about exactly that
     * text). A block removed whole (an empty one, a divider) hands its threads to the other as block threads.
     */
    fun afterMerge(
        threads: List<CommentThreadRow>,
        before: List<Block>,
        edit: CompoundEdit,
        blockIndex: Int,
        stateOf: (Block) -> BlockText? = BlockTexts::stateOf,
    ): List<Change> {
        val first = before.getOrNull(blockIndex - 1) ?: return emptyList()
        val second = before.getOrNull(blockIndex) ?: return emptyList()
        val afterById = edit.result.blocks.associateBy { it.id }
        val firstAfter = afterById[first.id]
        val secondAfter = afterById[second.id]
        return when {
            firstAfter == null && secondAfter != null -> asBlockThreads(threads, first.id, second.id)
            firstAfter != null && secondAfter == null && firstAfter.text == first.text -> asBlockThreads(threads, second.id, first.id)
            firstAfter != null && secondAfter == null -> joined(threads, first, second, firstAfter, stateOf)
            else -> emptyList()
        }
    }

    private fun joined(
        threads: List<CommentThreadRow>,
        first: Block,
        second: Block,
        firstAfter: Block,
        stateOf: (Block) -> BlockText?,
    ): List<Change> {
        if (!firstAfter.text.startsWith(first.text)) return emptyList()
        val appended = firstAfter.text.substring(first.text.length)
        if (!second.text.endsWith(appended)) return emptyList()
        val contentStart = second.text.length - appended.length
        val joinAt = first.text.length
        val state = stateOf(second)
        val result = ArrayList<Change>()
        for (thread in live(threads, second.id)) {
            val range = when (thread.level) {
                CommentLevel.Text -> {
                    val anchor = thread.anchor
                    val resolved = if (anchor != null && state != null) CommentAnchors.resolve(state, anchor) as? AnchorResolution.Range else null
                    resolved?.let {
                        val start = maxOf(it.start, contentStart) - contentStart + joinAt
                        val end = it.endExclusive - contentStart + joinAt
                        TextRange(start, end).takeUnless { range -> range.isEmpty }
                    }
                }
                // A block thread was about exactly the merged-in text.
                else -> TextRange(joinAt, firstAfter.text.length).takeUnless { it.isEmpty }
            }
            result += if (range != null) {
                Change.CommentReanchor(thread.id, CommentLevel.Text, blockId = first.id, range = range, quote = thread.anchor?.quote)
            } else {
                Change.CommentReanchor(thread.id, CommentLevel.Block, blockId = first.id)
            }
        }
        return result
    }

    /**
     * After a paste of a cut in the same workspace (docs/comments.md §4.2 "Cut and paste"): the cut blocks' threads go to
     * the pasted blocks, [cutToPasted] mapping each cut block to the block that now holds its text, starting at
     * [offsetIn] of the pasted block (0 for a block pasted whole). [cutBlocks] are the cut blocks as they were (deleted
     * rows still hold their text and state). Block threads stay block threads; text threads keep their offsets.
     */
    fun afterPasteOfCut(
        threads: List<CommentThreadRow>,
        cutBlocks: List<Block>,
        cutToPasted: Map<BlockId, BlockId>,
        offsetIn: (BlockId) -> Int = { 0 },
        stateOf: (Block) -> BlockText? = BlockTexts::stateOf,
    ): List<Change> {
        val pieces = cutBlocks.mapNotNull { cut -> cutToPasted[cut.id]?.let { pasted -> PastedCut(cut, pasted, offset = offsetIn(cut.id)) } }
        return afterPasteOfCut(threads, pieces, stateOf)
    }

    /**
     * One cut block as a paste brings it back: [pasted] holds [cut]'s text `cutStart until cutEnd` (the part the cut
     * took) from [offset] on. [blockStays]: the cut block itself is still on the page (the first block of a cut across
     * blocks keeps its id and the text before the cut), so its block threads stay with it.
     */
    data class PastedCut(
        val cut: Block,
        val pasted: BlockId,
        val offset: Int = 0,
        val cutStart: Int = 0,
        val cutEnd: Int = cut.text.length,
        val blockStays: Boolean = false,
    )

    /**
     * After a paste of a cut, block by block ([pieces], the cut blocks as they were): a text thread wholly inside the cut
     * part goes to the same text in the pasted block; a text thread reaching outside it stays where it is (the editor
     * doesn't split threads). Block threads, and text threads that no longer resolve, go to the pasted block as block
     * threads unless the cut block stays.
     */
    fun afterPasteOfCut(
        threads: List<CommentThreadRow>,
        pieces: List<PastedCut>,
        stateOf: (Block) -> BlockText? = BlockTexts::stateOf,
    ): List<Change> {
        val result = ArrayList<Change>()
        for (piece in pieces) {
            val shift = piece.offset - piece.cutStart
            val state = stateOf(piece.cut)
            for (thread in live(threads, piece.cut.id)) {
                val anchor = thread.anchor
                val range = if (thread.level == CommentLevel.Text && anchor != null && state != null) {
                    CommentAnchors.resolve(state, anchor) as? AnchorResolution.Range
                } else {
                    null
                }
                when {
                    range != null -> {
                        if (range.start < piece.cutStart || range.endExclusive > piece.cutEnd) continue
                        result += Change.CommentReanchor(thread.id, CommentLevel.Text, blockId = piece.pasted, range = TextRange(range.start + shift, range.endExclusive + shift), quote = anchor?.quote)
                    }
                    !piece.blockStays -> result += Change.CommentReanchor(thread.id, CommentLevel.Block, blockId = piece.pasted)
                }
            }
        }
        return result
    }

    private fun asBlockThreads(threads: List<CommentThreadRow>, from: BlockId, to: BlockId): List<Change> =
        live(threads, from).map { Change.CommentReanchor(it.id, CommentLevel.Block, blockId = to) }

    /** The threads on [blockId] that can move: not deleted, block or text level, in id order (deterministic). */
    private fun live(threads: List<CommentThreadRow>, blockId: BlockId): List<CommentThreadRow> =
        threads.filter { !it.deleted && it.blockId == blockId && it.level != CommentLevel.Page }.sortedBy { it.id.value }
}
