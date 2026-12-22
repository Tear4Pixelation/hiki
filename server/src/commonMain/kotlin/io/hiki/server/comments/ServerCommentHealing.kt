package io.hiki.server.comments

import io.hiki.core.comments.CommentAnchors
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.model.blockOrder
import io.hiki.core.operations.Change
import io.hiki.core.operations.Operation
import io.hiki.core.operations.RowWrite
import io.hiki.core.operations.TreeReader

/**
 * The server's healing pass (docs/comments.md §4.3): after an operation that deleted blocks, created blocks, or rewrote
 * a block's text without character ids (`block.editText` and the other full-text writers, which the server applies as
 * a `~diff` delta), every open text thread on a touched block is checked and re-found or set back to its block
 * ([CommentAnchors.heal]). The writer commits the result right after, as a server operation (author: system), so every
 * replica receives the same rows. Clients never guess.
 */
internal object ServerCommentHealing {
    /** The `comment.reanchor` changes [operation] (applied, writing [rowWrites]) calls for; empty almost always. */
    suspend fun plan(view: TreeReader, operation: Operation, rowWrites: List<RowWrite>): List<Change> {
        val rewritten = operation.changes.mapNotNullTo(HashSet()) { change ->
            when (change) {
                is Change.BlockEditText -> change.blockId
                is Change.DatabaseSet -> change.blockId
                is Change.RewriteFormula -> (change.target as? io.hiki.core.databases.BlockFormulaTarget)?.blockId
                is Change.RenameSharedField -> (change.target as? io.hiki.core.databases.SharedFieldTarget.Block)?.blockId
                else -> null
            }
        }
        val touched = LinkedHashSet<BlockId>()
        val created = LinkedHashSet<BlockId>()
        val edited = LinkedHashSet<BlockId>()
        val pages = LinkedHashSet<PageId>()
        for (write in rowWrites) {
            val after = write.after as? Block ?: continue
            val before = write.before as Block?
            when {
                before == null -> created += after.id
                after.deleted && !before.deleted -> touched += after.id
                after.text != before.text -> if (after.id in rewritten) touched += after.id else edited += after.id
                else -> continue
            }
            pages += after.pageId
            before?.pageId?.let { pages += it }
        }
        // A split or merge someone made without knowing a thread (§4.2): its blocks' text moved under new ids. The
        // editor that knows writes its own re-anchoring in the operation, which leaves those threads healthy here.
        if (created.isNotEmpty() || touched.isNotEmpty()) touched += edited
        if (touched.isEmpty()) return emptyList()
        val result = ArrayList<Change>()
        for (pageId in pages) {
            val threads = view.commentThreadsOfPage(pageId)
            if (threads.none { !it.deleted && it.anchor != null }) continue
            val blocks = view.blocksOfPage(pageId).sortedWith(blockOrder)
            result += CommentAnchors.heal(threads.sortedBy { it.id.value }, blocks, touched, created.filterTo(HashSet()) { id -> blocks.any { it.id == id } })
        }
        return result
    }
}
