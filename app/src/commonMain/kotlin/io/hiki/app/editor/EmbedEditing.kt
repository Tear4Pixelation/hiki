package io.hiki.app.editor

import io.hiki.core.embeds.BlockRange
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.operations.Change
import io.hiki.core.operations.CompoundEdit
import io.hiki.core.ordering.FractionalIndex

/**
 * Editing in place inside an embed (docs/embeds.md §5 A, decided): a source page's editor shows the blocks of one
 * embed's [range] on the host page, and its caret must never cross the embed's edge. Set on the source editor while its
 * caret is in that embed ([PageEditorState.embedEdge]):
 * - Enter at the end of the last embedded block creates a block inside the range (before its end bound);
 * - Backspace at the start of the first embedded block and Delete at the end of the last don't merge across the edge;
 * - ↑/↓/←/→ past the edge leave the embed: [leave] puts the caret into the host page's neighbouring block;
 * - a selection across blocks spans the embed's blocks only; blocks created after the last one stay inside;
 * - the host page draws the editing tools (slash and inline menus, link picker, formatting bar) at these blocks.
 */
class EmbedEdge(
    /** The stretch of the source page the embed shows (its stored bounds). */
    val range: BlockRange,
    /** The caret leaves the embed upwards ([up]) or downwards at horizontal position [x] (null: a ← or → at the edge). */
    val leave: (up: Boolean, x: Float?) -> Unit,
    /** The host page's embeds: `/embed` inside this embed goes through them (null: not offered). */
    val hostEmbeds: io.hiki.app.embeds.PageEmbeds? = null,
    /** The page this embed is on and its embed block: an embed written inside must not show them again (cycle, §6.6). */
    val hostPageId: io.hiki.core.model.PageId? = null,
    val hostBlockId: BlockId? = null,
    /**
     * Extra changes for blocks an edit creates inside the edge (Enter, a paste, a slash command's block), written in the
     * edit's own operation and undo step: a canvas card makes them members of its item (docs/canvas.md §2.2). Null:
     * none (an embed).
     */
    val createdBlockChanges: ((List<BlockId>) -> List<io.hiki.core.operations.Change>)? = null,
) {
    fun contains(block: Block): Boolean = range.contains(block)

    /**
     * The position a block created right after [previous] (the last embedded block) must have to stay inside: strictly
     * before the end bound's position. Null when [created] is inside already or no such position exists.
     */
    internal fun clampedPosition(previous: Block, created: Block): FractionalIndex? {
        val until = range.until ?: return null
        if (until.compareToKeyOf(created) > 0) return null
        if (previous.position >= until.position) return null
        return FractionalIndex.between(previous.position, until.position)
    }
}

/** [this] edit with the block [blockId] it creates moved to [position] (its row and its create or split change). */
internal fun CompoundEdit.withCreatedPosition(blockId: BlockId, position: FractionalIndex): CompoundEdit = copy(
    result = result.copy(blocks = result.blocks.map { block -> if (block.id == blockId) block.copy(position = position) else block }),
    operations = operations.map { changes ->
        changes.map { change ->
            when {
                change is Change.BlockCreate && change.blockId == blockId -> change.copy(position = position)
                change is Change.BlockSplit && change.newBlockId == blockId -> change.copy(position = position)
                else -> change
            }
        }
    },
)
