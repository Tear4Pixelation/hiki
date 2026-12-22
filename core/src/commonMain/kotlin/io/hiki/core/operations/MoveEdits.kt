package io.hiki.core.operations

import io.hiki.core.editing.BlockEditing
import io.hiki.core.editing.Caret
import io.hiki.core.markdown.BlockKind
import io.hiki.core.markdown.BlockSyntax
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.DeviceId
import io.hiki.core.text.BlockText
import io.hiki.core.text.TextClocks
import io.hiki.core.text.TextMoves

/**
 * The editor's Enter, Backspace merge, Delete-at-end merge and cross-block delete as moves (docs/rtc-r5.md §5.5,
 * OPS_VERSION 25): the same blocks and caret as [CompoundEdits] (from [BlockEditing]), written as `block.split` /
 * `block.merge` with the markup each block needs as `block.textDelta`s of [device] in the same operation, so the moved
 * characters keep their ids (typing others do in the moved text meanwhile follows it; comments follow by id).
 *
 * Every function returns null where the move doesn't apply and the caller keeps [CompoundEdits]: code and math blocks,
 * tables and other atomic blocks, callout titles, an empty block removed whole, a list item or quote line that ends
 * instead of splitting, and any block whose state with ids [stateOf] doesn't know (it must return the state that shows
 * exactly the block's text, or null). Paste and the outline paths keep creating blocks (§11, question 8).
 */
object MoveEdits {
    /** Enter with the selection `[selectionStart, selectionEnd)` in block [blockIndex]. */
    fun enter(
        blocks: List<Block>,
        blockIndex: Int,
        selectionStart: Int,
        selectionEnd: Int,
        newBlockId: BlockId,
        stateOf: (Block) -> BlockText?,
        device: DeviceId,
        clocks: TextClocks,
    ): CompoundEdit? {
        val block = blocks[blockIndex]
        val text = block.text
        if (BlockSyntax.of(text).callout != null) return null
        val textWithoutSelection = if (selectionStart == selectionEnd) text else text.removeRange(selectionStart, selectionEnd)
        val syntax = BlockSyntax.of(textWithoutSelection)
        if (syntax.kind.isFenced || syntax.kind.isAtomic || syntax.callout != null) return null
        val result = BlockEditing.enter(blocks, blockIndex, selectionStart, selectionEnd, newBlockId)
        val created = result.blocks.firstOrNull { it.id == newBlockId } ?: return null
        val head = result.blocks.firstOrNull { it.id == block.id } ?: return null
        val splitAt = if (selectionStart in 1 until syntax.prefixEnd) syntax.prefixEnd else selectionStart
        if (!created.text.endsWith(textWithoutSelection.substring(splitAt))) return null
        val state = stateOf(block)?.copy()?.takeIf { it.text == text } ?: return null
        val changes = ArrayList<Change>()
        if (selectionEnd > selectionStart) changes += Change.BlockTextDelta(block.id, state.delete(selectionStart, selectionEnd - selectionStart))
        val after = if (splitAt > 0) state.idAt(splitAt - 1) else null
        val moved = TextMoves.split(state, block.id, after, BlockText.seed("", BlockTexts.seedVersionOf(0)), newBlockId) ?: return null
        changes += Change.BlockSplit(block.id, newBlockId, created.position, after?.toString(), seed = state.seedVersion)
        markup(block.id, moved.source, head.text, device, clocks)?.let { changes += it }
        markup(newBlockId, moved.target, created.text, device, clocks)?.let { changes += it }
        return CompoundEdit(result, listOf(changes))
    }

    /** Backspace at the start of block [blockIndex]: it joins the block before. */
    fun mergeWithPrevious(blocks: List<Block>, blockIndex: Int, stateOf: (Block) -> BlockText?): CompoundEdit? {
        if (blockIndex <= 0) return null
        val result = BlockEditing.mergeWithPrevious(blocks, blockIndex) ?: return null
        return joined(blocks, blockIndex - 1, result, stateOf)
    }

    /** Delete at the end of block [blockIndex]: the next block joins it. */
    fun mergeWithNext(blocks: List<Block>, blockIndex: Int, stateOf: (Block) -> BlockText?): CompoundEdit? {
        if (blockIndex >= blocks.lastIndex) return null
        val result = BlockEditing.mergeWithNext(blocks, blockIndex) ?: return null
        return joined(blocks, blockIndex, result, stateOf)
    }

    /**
     * The merge of block `firstIndex + 1` into [firstIndex] when [result] is the join ([BlockEditing]'s last case: the
     * first block's text followed by the second's without its prefix); null for every other outcome.
     */
    private fun joined(blocks: List<Block>, firstIndex: Int, result: io.hiki.core.editing.BlockEditResult, stateOf: (Block) -> BlockText?): CompoundEdit? {
        val first = blocks[firstIndex]
        val second = blocks[firstIndex + 1]
        if (first.text.isEmpty() || second.text.isEmpty() || result.blocks.any { it.id == second.id }) return null
        val firstSyntax = BlockSyntax.of(first.text)
        val secondSyntax = BlockSyntax.of(second.text)
        if (firstSyntax.kind == BlockKind.Divider || secondSyntax.kind == BlockKind.Divider) return null
        val joinedText = result.blocks.firstOrNull { it.id == first.id }?.text ?: return null
        if (joinedText != first.text + second.text.substring(secondSyntax.prefixEnd)) return null
        val state = stateOf(second)?.copy()?.takeIf { it.text == second.text } ?: return null
        val changes = ArrayList<Change>()
        if (secondSyntax.prefixEnd > 0) changes += Change.BlockTextDelta(second.id, state.delete(0, secondSyntax.prefixEnd))
        changes += Change.BlockMerge(second.id, into = first.id)
        return CompoundEdit(result, listOf(changes))
    }

    /** Deleting the range between [from] and [to] across blocks: the inner blocks go, the last one's rest joins the first. */
    fun deleteRange(blocks: List<Block>, from: Caret, to: Caret, stateOf: (Block) -> BlockText?): CompoundEdit? {
        val (start, end) = BlockEditing.ordered(blocks, from, to)
        val startIndex = blocks.indexOfFirst { it.id == start.blockId }
        val endIndex = blocks.indexOfFirst { it.id == end.blockId }
        if (startIndex < 0 || endIndex <= startIndex) return null
        val first = blocks[startIndex]
        val last = blocks[endIndex]
        val firstState = stateOf(first)?.copy()?.takeIf { it.text == first.text } ?: return null
        val lastState = stateOf(last)?.copy()?.takeIf { it.text == last.text } ?: return null
        val result = BlockEditing.deleteRange(blocks, from, to)
        val changes = ArrayList<Change>()
        if (start.offset < first.text.length) changes += Change.BlockTextDelta(first.id, firstState.delete(start.offset, first.text.length - start.offset))
        for (index in startIndex + 1 until endIndex) changes += Change.BlockDelete(blocks[index].id)
        if (end.offset > 0) changes += Change.BlockTextDelta(last.id, lastState.delete(0, end.offset))
        changes += Change.BlockMerge(last.id, into = first.id)
        if (changes.size > OperationLimits.MAX_CHANGES_PER_OPERATION) return null
        return CompoundEdit(result, listOf(changes))
    }

    /** The delta that turns [state] into [desired] as [device]'s edits, or null when it shows [desired] already. */
    private fun markup(blockId: BlockId, state: BlockText, desired: String, device: DeviceId, clocks: TextClocks): Change? {
        if (state.text == desired) return null
        return Change.BlockTextDelta(blockId, state.diffToDelta(desired, device, clocks = clocks, afterVisible = true))
    }
}
