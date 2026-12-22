package io.hiki.core.move

import io.hiki.core.comments.AnchorResolution
import io.hiki.core.comments.CommentAnchors
import io.hiki.core.comments.CommentAuthorRef
import io.hiki.core.comments.TextRange
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.notifications.CommentLevel
import io.hiki.core.operations.Change

/**
 * The comments of a move across workspaces (docs/comments.md §4.2 "Move a page across workspaces"): the threads of the
 * moved pages come along with their ids, authors, times, resolved state and reactions. The target's blocks get new
 * character ids (the move recreates them), so a text anchor travels as offsets resolved in the source and becomes ids
 * where it applies; one that doesn't resolve to a range (its text deleted) becomes a block thread. A deleted first
 * comment stays "Comment deleted". The changes are the **server's** (system: they name other people as authors and
 * keep original times, `importedAt`), committed after the moved content.
 */
fun planMoveComments(export: MoveExport, placement: MovePlacement): List<Change> {
    if (export.commentThreads.isEmpty()) return emptyList()
    fun pageIdOf(source: PageId): PageId = placement.pageIds[source] ?: source
    fun blockIdOf(source: BlockId): BlockId = placement.blockIds[source] ?: source
    val blocks = export.blocks.associateBy { it.id }
    val commentsByThread = export.comments.groupBy { it.threadId }
    val changes = ArrayList<Change>()
    for (thread in export.commentThreads) {
        val comments = commentsByThread[thread.id].orEmpty().sortedBy { it.createdAt }
        val first = comments.firstOrNull { it.id == thread.firstCommentId } ?: comments.firstOrNull() ?: continue
        val block = thread.blockId?.let { blocks[it] }
        val range = if (thread.level == CommentLevel.Text && block != null) {
            thread.anchor?.let { anchor -> CommentAnchors.resolve(block, anchor) as? AnchorResolution.Range }
                ?.let { TextRange(it.start, it.endExclusive) }
        } else {
            null
        }
        // A block that didn't come along (deleted in the source): the thread is about the whole page there.
        val level = when {
            thread.level == CommentLevel.Page || block == null -> CommentLevel.Page
            thread.level == CommentLevel.Text && range != null -> CommentLevel.Text
            else -> CommentLevel.Block
        }
        changes += Change.CommentCreate(
            threadId = thread.id,
            pageId = pageIdOf(thread.pageId),
            level = level,
            commentId = first.id,
            author = first.author,
            body = if (first.deleted) DELETED_PLACEHOLDER else first.body,
            blockId = block?.takeIf { level != CommentLevel.Page }?.let { blockIdOf(it.id) },
            range = range.takeIf { level == CommentLevel.Text },
            importedAt = first.createdAt,
        )
        // Every comment first, then the deletes: a thread left without a live comment would go with its last one.
        for (comment in comments) {
            if (comment.id != first.id) {
                changes += Change.CommentReply(thread.id, comment.id, comment.author, if (comment.deleted) DELETED_PLACEHOLDER else comment.body, importedAt = comment.createdAt)
            }
        }
        for (comment in comments) {
            if (comment.deleted) changes += Change.CommentDelete(comment.id, comment.deletedBy ?: CommentAuthorRef.System)
            for (reaction in comment.reactions) {
                for (userId in reaction.userIds) changes += Change.CommentReact(comment.id, reaction.emoji, userId, on = true)
            }
        }
        val resolvedBy = thread.resolvedBy
        if (thread.isResolved && resolvedBy != null) changes += Change.CommentResolve(thread.id, true, resolvedBy)
    }
    return changes
}

/** The stand-in body of a deleted comment while it is recreated (deleted right after, so it never shows). */
private const val DELETED_PLACEHOLDER = "(deleted)"
