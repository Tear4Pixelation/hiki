package io.hiki.app.editor

import io.hiki.core.comments.CommentReanchoring
import io.hiki.core.editing.BlockEditing
import io.hiki.core.editing.Caret
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.CommentThreadRow
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.text.BlockText

/**
 * Hiki's own clipboard beside the system one (docs/comments.md §4.2 "Cut and paste"): the last cut across blocks, with
 * the cut blocks' ids, so a paste **of that cut** re-attaches their comment threads to the pasted blocks in the paste's
 * own operation (one undo step). The system clipboard keeps plain Markdown; this only remembers what that Markdown was.
 *
 * One per workspace session ([PageEditing]): a paste into another workspace finds nothing here. A paste matches only
 * when its text is exactly the cut's Markdown, so external text, or anything copied since, never re-attaches. The first
 * matching paste uses the record up (a cut moves once; pasting it again is a copy, and copies never carry comments).
 */
class CutClipboard {
    /** One cut block: [block] as it was, the part `start until end` that the cut took, [blockStays] for the first block. */
    internal class CutPiece(val block: Block, val start: Int, val end: Int, val blockStays: Boolean, val state: BlockText?)

    /** A cut on page [pageId]: the [markdown] the system clipboard got, its [pieces] in paste order, their [threads]. */
    internal class Cut(val pageId: PageId, val markdown: String, val pieces: List<CutPiece>, val threads: List<CommentThreadRow>)

    internal var last: Cut? = null
        private set

    /**
     * Remembers a cut of [markdown] from page [pageId] ([BlockEditing.copyRange] of [selectionStart] to [selectionEnd]
     * in [blocks]): [threads] are the page's threads, [stateOf] a block's text state now. Remembers nothing (and forgets
     * the last cut) when the Markdown doesn't split back into the cut texts or no thread is on the cut blocks.
     */
    internal fun recordCut(
        pageId: PageId,
        markdown: String,
        blocks: List<Block>,
        selectionStart: Caret,
        selectionEnd: Caret,
        threads: List<CommentThreadRow>,
        stateOf: (Block) -> BlockText?,
    ) {
        last = null
        val startIndex = blocks.indexOfFirst { it.id == selectionStart.blockId }
        val endIndex = blocks.indexOfFirst { it.id == selectionEnd.blockId }
        if (startIndex < 0 || endIndex <= startIndex) return
        val pieces = (startIndex..endIndex).map { index ->
            val block = blocks[index]
            val start = if (index == startIndex) selectionStart.offset else 0
            val end = if (index == endIndex) selectionEnd.offset else block.text.length
            CutPiece(block, start, end, blockStays = index == startIndex, state = stateOf(block))
        }.filter { piece -> piece.end > piece.start }
        // The paste splits the Markdown again (BlockEditing.insertText); part i must be piece i's text.
        val parts = BlockEditing.pastedBlocks(markdown)
        if (parts != pieces.map { piece -> piece.block.text.substring(piece.start, piece.end) }) return
        val cutIds = pieces.mapTo(HashSet()) { it.block.id }
        val cutThreads = threads.filter { it.blockId in cutIds }
        if (cutThreads.isEmpty()) return
        last = Cut(pageId, markdown, pieces, cutThreads)
    }

    /**
     * The `comment.reanchor` changes for a paste of [text] on page [pageId] at [at] in [before] that gave [after], or an
     * empty list when it isn't a paste of the last cut. [currentThreads] (the page's threads now) replace the cut's
     * remembered ones when the paste is on the cut's page; [isOnPage] says whether a block is on that page now (a cut
     * block that came back, by an undo, holds its threads again). A matching paste uses the record up.
     */
    internal fun reanchorsForPaste(
        pageId: PageId,
        text: String,
        before: List<Block>,
        at: Caret,
        after: List<Block>,
        currentThreads: List<CommentThreadRow>,
        isOnPage: (BlockId) -> Boolean,
    ): List<Change> {
        val cut = last ?: return emptyList()
        if (normalizeLineBreaks(text) != cut.markdown) return emptyList()
        last = null
        val samePage = pageId == cut.pageId
        if (samePage && cut.pieces.any { piece -> !piece.blockStays && isOnPage(piece.block.id) }) return emptyList()
        // Where each part landed (BlockEditing.insertText): the first at the caret, the others in the new blocks.
        val beforeIds = before.mapTo(HashSet()) { it.id }
        val created = after.filter { it.id !in beforeIds }
        if (created.size != cut.pieces.size - 1) return emptyList()
        val caretBlock = after.firstOrNull { it.id == at.blockId } ?: return emptyList()
        val pasted = cut.pieces.mapIndexedNotNull { index, piece ->
            val target = if (index == 0) caretBlock else created[index - 1]
            val offset = if (index == 0) at.offset else 0
            val cutText = piece.block.text.substring(piece.start, piece.end)
            if (!target.text.startsWith(cutText, offset)) return@mapIndexedNotNull null
            CommentReanchoring.PastedCut(piece.block, target.id, offset, piece.start, piece.end, piece.blockStays)
        }
        val threads = if (samePage) {
            val current = currentThreads.associateBy { it.id }
            // Only threads still on the cut block: anything since (deleted, moved) wins.
            cut.threads.mapNotNull { remembered -> current[remembered.id]?.takeIf { it.blockId == remembered.blockId } }
        } else {
            cut.threads
        }
        val states = cut.pieces.associate { it.block.id to it.state }
        return CommentReanchoring.afterPasteOfCut(threads, pasted) { block -> states[block.id] }
    }

    /** Page [pageId] reloaded (undo, another device): a cut block that is back holds its threads, so the cut is no move any more. */
    internal fun pageReloaded(pageId: PageId, blocks: List<Block>) {
        val cut = last ?: return
        if (cut.pageId != pageId) return
        val ids = blocks.mapTo(HashSet()) { it.id }
        if (cut.pieces.any { piece -> !piece.blockStays && piece.block.id in ids }) last = null
    }

    private fun normalizeLineBreaks(text: String): String = text.replace("\r\n", "\n").replace('\r', '\n')
}
