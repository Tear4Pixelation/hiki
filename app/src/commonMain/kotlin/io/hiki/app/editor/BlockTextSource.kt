package io.hiki.app.editor

import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.operations.BlockTexts
import io.hiki.core.operations.Change
import io.hiki.core.text.BlockText
import io.hiki.core.text.TextDelta

/**
 * The editor's one seam between stored blocks and the text CRDT (docs/rtc.md §2.4, §4.3): the CRDT state of a stored
 * block, and the change that writes the editor's local text edits.
 */
internal object BlockTextSource {
    /**
     * The CRDT state of [block] as the store holds it (its `textState`, or the implicit seed of a plain block): a new
     * copy each time (the caller edits it). Null when the state can't be read (never expected): typing is then written
     * as full text, which makes the block plain again. [block] must be the store's row, not a locally edited copy.
     */
    fun stateOf(block: Block): BlockText? = BlockTexts.stateOf(block)

    /** The change that writes [delta], the editor's local edits to [blockId] made on a state from [stateOf]. */
    fun changeFor(blockId: BlockId, delta: TextDelta): Change = Change.BlockTextDelta(blockId, delta)
}
