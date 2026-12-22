package io.hiki.core.operations

import io.hiki.core.editing.BlockEditResult
import io.hiki.core.editing.BlockEditing
import io.hiki.core.editing.BlockFormatting
import io.hiki.core.editing.Caret
import io.hiki.core.editing.TextWithSelection
import io.hiki.core.markdown.BlockKind
import io.hiki.core.markdown.BlockSyntax
import io.hiki.core.markdown.Table
import io.hiki.core.markdown.TableMarkdown
import io.hiki.core.markdown.InlineParser
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.ordering.FractionalIndex

/**
 * An editor command as operations: the new block list and caret, and the changes of one or more operations. More
 * than one only for pastes larger than [OperationLimits.MAX_CHANGES_PER_OPERATION]; they share one undo group (§2, §4).
 */
data class CompoundEdit(val result: BlockEditResult, val operations: List<List<Change>>) {
    val changes: List<Change> get() = operations.flatten()
}

/**
 * Editor commands built from primitive changes (docs/operations.md §1.2), from the [BlockEditing] results:
 * split = `[editText(head), create(tail)]`, merge = `[editText(joined), delete(second)]`,
 * paste = `[editText(current), create × N]`, `/page` = `[page.create(child), editText(current with link)]`.
 */
object CompoundEdits {
    /**
     * The changes that turn the blocks of one page [before] into [after]: text edits and moves of existing blocks
     * first (in [after] order), then creates (in [after] order), then deletes of blocks that disappeared.
     * Text edits carry the block's current text version as their base.
     */
    fun changesBetween(before: List<Block>, after: List<Block>): List<Change> {
        val beforeById = before.associateBy { it.id }
        val afterIds = after.mapTo(HashSet()) { it.id }
        val updates = ArrayList<Change>()
        val creates = ArrayList<Change>()
        for (block in after) {
            val previous = beforeById[block.id]
            if (previous == null) {
                creates.add(Change.BlockCreate(block.id, block.pageId, block.position, block.text))
                continue
            }
            if (previous.text != block.text) {
                updates.add(Change.BlockEditText(block.id, block.text, baseTextVersion = previous.textVersion))
            }
            if (previous.pageId != block.pageId || previous.position != block.position) {
                updates.add(Change.BlockMove(block.id, block.pageId, block.position))
            }
        }
        val deletes = before.filter { it.id !in afterIds }.map { Change.BlockDelete(it.id) }
        return updates + creates + deletes
    }

    /** Enter at [offset] in block [blockIndex]. */
    fun split(blocks: List<Block>, blockIndex: Int, offset: Int, newBlockId: BlockId): CompoundEdit =
        compound(blocks, BlockEditing.split(blocks, blockIndex, offset, newBlockId))

    /** Enter with a text selection in block [blockIndex]: split, or a line break / exit in a code block. */
    fun enter(blocks: List<Block>, blockIndex: Int, selectionStart: Int, selectionEnd: Int, newBlockId: BlockId): CompoundEdit =
        compound(blocks, BlockEditing.enter(blocks, blockIndex, selectionStart, selectionEnd, newBlockId))

    /** Ctrl+Enter in a code block: `[block.create(empty paragraph below)]`. */
    fun exitCodeBlock(blocks: List<Block>, blockIndex: Int, newBlockId: BlockId): CompoundEdit =
        compound(blocks, BlockEditing.exitCodeBlock(blocks, blockIndex, newBlockId))

    /** Tab / Shift+Tab on list items: one `block.editText` per moved item; null if nothing can move. */
    fun indent(blocks: List<Block>, blockIndices: IntRange, outdent: Boolean, caret: Caret?): CompoundEdit? =
        BlockEditing.indent(blocks, blockIndices, outdent, caret)?.let { compound(blocks, it) }

    /** Clicking a checkbox: `[block.editText(ticked or unticked)]`; null if [blockIndex] is not a checkbox item. */
    fun toggleCheckbox(blocks: List<Block>, blockIndex: Int): CompoundEdit? =
        BlockEditing.toggleCheckbox(blocks, blockIndex)?.let { toggled ->
            compound(blocks, BlockEditResult(toggled, Caret(blocks[blockIndex].id, 0)))
        }

    /** Replaces the text of block [blockIndex] (formatting shortcuts, generic text commands). */
    fun editText(blocks: List<Block>, blockIndex: Int, newText: String, caret: Caret): CompoundEdit {
        val updated = blocks.toMutableList().also { it[blockIndex] = it[blockIndex].copy(text = newText) }
        return compound(blocks, BlockEditResult(updated, caret))
    }

    /** Backspace at offset 0; null at the first block. */
    fun mergeWithPrevious(blocks: List<Block>, blockIndex: Int): CompoundEdit? =
        BlockEditing.mergeWithPrevious(blocks, blockIndex)?.let { compound(blocks, it) }

    /** Delete at the end; null at the last block. */
    fun mergeWithNext(blocks: List<Block>, blockIndex: Int): CompoundEdit? =
        BlockEditing.mergeWithNext(blocks, blockIndex)?.let { compound(blocks, it) }

    /** Deletes the selection between two carets. */
    fun deleteRange(blocks: List<Block>, from: Caret, to: Caret): CompoundEdit =
        compound(blocks, BlockEditing.deleteRange(blocks, from, to))

    /** Pastes [pasted] at [at]; large pastes are chunked into several operations. */
    fun paste(blocks: List<Block>, at: Caret, pasted: String, newBlockId: () -> BlockId): CompoundEdit =
        compound(blocks, BlockEditing.insertText(blocks, at, pasted, newBlockId))

    /**
     * `/page` and the `[[` picker's "Create page": creates subpage [newPageId] of [parentPageId] at [subpagePosition]
     * and inserts a link to it at [at], replacing the text up to [replacedEnd] (the typed `/query` or `[[query`).
     * One operation `[page.create(child), block.editText(current with link)]`; the caret ends after the link.
     */
    fun insertSubpage(
        blocks: List<Block>,
        at: Caret,
        parentPageId: PageId,
        newPageId: PageId,
        title: String,
        subpagePosition: FractionalIndex,
        replacedEnd: Int = at.offset,
        /** `/canvas` (docs/canvas.md §1): the new subpage is a canvas. */
        layout: io.hiki.core.canvas.PageLayout? = null,
    ): CompoundEdit {
        val linked = insertPageLink(blocks, at, replacedEnd, newPageId, title)
        val changes = listOf(Change.PageCreate(newPageId, parentPageId, subpagePosition, title, layout = layout)) + linked.changes
        return CompoundEdit(linked.result, listOf(changes))
    }

    /**
     * The `[[` picker: replaces the text from [at] to [replacedEnd] (the typed `[[query`) with a link to [pageId]
     * labelled [title]: `[block.editText]`, the caret after the link.
     */
    fun insertPageLink(blocks: List<Block>, at: Caret, replacedEnd: Int, pageId: PageId, title: String): CompoundEdit {
        val blockIndex = blocks.indexOfFirst { it.id == at.blockId }
        require(blockIndex >= 0) { "caret block ${at.blockId} is not on this page" }
        val text = blocks[blockIndex].text
        require(at.offset in 0..replacedEnd && replacedEnd <= text.length) { "invalid range [${at.offset}, $replacedEnd) of ${text.length}" }
        val link = InlineParser.pageLink(title, pageId)
        val linkedText = text.substring(0, at.offset) + link + text.substring(replacedEnd)
        return editText(blocks, blockIndex, linkedText, Caret(at.blockId, at.offset + link.length))
    }

    /**
     * A slash-menu block kind: removes the typed `/query` ([queryStart], [queryEnd]) from block [blockIndex] and turns
     * the block into [kind] ("Turn into", [BlockFormatting]); the caret stays where the `/` was. A divider is a block
     * of its own (a table too, starting as an empty 3 × 3): an otherwise empty block becomes the divider and a new empty paragraph [newBlockId] follows with the
     * caret; a block with other text keeps it and gets the divider [newBlockId] right after it.
     */
    fun applySlashBlockKind(
        blocks: List<Block>,
        blockIndex: Int,
        queryStart: Int,
        queryEnd: Int,
        kind: BlockKind,
        newBlockId: BlockId,
    ): CompoundEdit {
        val block = blocks[blockIndex]
        require(queryStart in 0..queryEnd && queryEnd <= block.text.length) { "invalid query [$queryStart, $queryEnd) of ${block.text.length}" }
        val withoutQuery = block.text.removeRange(queryStart, queryEnd)
        val updated = blocks.toMutableList()
        if (kind == BlockKind.Divider || kind == BlockKind.Table) {
            // A table starts as 3 × 3 with an empty header row (docs/ui-tables.md "Inserting").
            val blockText = if (kind == BlockKind.Table) TableMarkdown.render(Table.empty()) else BlockKind.Divider.prefix
            val newPosition = FractionalIndex.after(blocks.map { it.position }, blockIndex)
            val caret = if (BlockSyntax.of(withoutQuery).isEmpty) {
                updated[blockIndex] = block.copy(text = blockText)
                updated.add(blockIndex + 1, Block(newBlockId, block.pageId, newPosition, ""))
                Caret(newBlockId, 0)
            } else {
                updated[blockIndex] = block.copy(text = withoutQuery)
                updated.add(blockIndex + 1, Block(newBlockId, block.pageId, newPosition, blockText))
                Caret(block.id, queryStart)
            }
            return compound(blocks, BlockEditResult(updated, caret))
        }
        val turned = BlockFormatting.withKind(TextWithSelection(withoutQuery, queryStart, queryStart), kind)
        updated[blockIndex] = block.copy(text = turned.text)
        return compound(blocks, BlockEditResult(updated, Caret(block.id, turned.selectionStart)))
    }

    private fun compound(before: List<Block>, result: BlockEditResult): CompoundEdit =
        CompoundEdit(result, changesBetween(before, result.blocks).chunked(OperationLimits.MAX_CHANGES_PER_OPERATION))
}
