package io.hiki.core.operations

import io.hiki.core.comments.CharRef
import io.hiki.core.comments.CommentAnchors
import io.hiki.core.comments.CommentAuthorRef
import io.hiki.core.comments.CommentId
import io.hiki.core.comments.CommentLimits
import io.hiki.core.comments.TextAnchor
import io.hiki.core.comments.TextRange
import io.hiki.core.comments.ThreadId
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.CommentReaction
import io.hiki.core.model.CommentRow
import io.hiki.core.model.CommentThreadRow
import io.hiki.core.model.PageId
import io.hiki.core.model.isValidUuid
import io.hiki.core.notifications.CommentLevel

/**
 * Applies the comment kinds (docs/comments.md §8) to the [overlay]. Who may do what is the footprint's (`Need.Author`,
 * `Need.Person`, `Need.AnyOf`); apply checks shape and existence, the same on every replica. Writes to a deleted
 * comment or thread are accepted no-ops (an edit after a delete is ignored, §8), so concurrent actions never reject.
 * Times: the server's receive time once confirmed, the operation's creation time locally.
 */
internal class CommentChangeApplier(
    private val overlay: OverlayView,
    private val operation: Operation,
    private val context: ApplyContext,
) {
    private val now: Long get() = (context.receivedAt ?: operation.createdAt).toEpochMilliseconds()

    suspend fun apply(change: Change) {
        when (change) {
            is Change.CommentCreate -> create(change)
            is Change.CommentReply -> reply(change)
            is Change.CommentEdit -> edit(change)
            is Change.CommentDelete -> delete(change)
            is Change.CommentRestore -> restore(change)
            is Change.CommentDeleteThread -> deleteThread(change)
            is Change.CommentResolve -> resolve(change)
            is Change.CommentReact -> react(change)
            is Change.CommentReanchor -> reanchor(change)
            else -> throw IllegalArgumentException("not a comment change: ${change.kind}")
        }
    }

    private suspend fun create(change: Change.CommentCreate) {
        requireUuid(change.threadId.value, "threadId")
        requireUuid(change.commentId.value, "commentId")
        requirePageId(change.pageId, "pageId")
        requireAuthor(change.author)
        requireBody(change.body)
        if (overlay.commentThread(change.threadId) != null) reject(RejectionReason.AlreadyExists, "thread ${change.threadId}")
        if (overlay.comment(change.commentId) != null) reject(RejectionReason.AlreadyExists, "comment ${change.commentId}")
        val page = overlay.page(change.pageId) ?: reject(RejectionReason.NotFound, "page ${change.pageId}")
        if (page.isTypeDescription) reject(RejectionReason.Malformed, "a type's description page has no comments")
        val placed = placement(change.pageId, change.level, change.blockId, change.anchor, change.range, quote = null)
        val createdAt = change.importedAt ?: now
        val thread = CommentThreadRow(
            id = change.threadId,
            pageId = change.pageId,
            level = placed.level,
            firstCommentId = change.commentId,
            createdBy = change.author,
            createdAt = createdAt,
            blockId = placed.blockId,
            anchor = placed.anchor,
        )
        overlay.write(null, thread)
        overlay.write(null, CommentRow(change.commentId, change.threadId, change.pageId, change.author, change.body, createdAt))
    }

    private suspend fun reply(change: Change.CommentReply) {
        requireUuid(change.commentId.value, "commentId")
        requireAuthor(change.author)
        requireBody(change.body)
        val thread = existingThread(change.threadId)
        if (overlay.comment(change.commentId) != null) reject(RejectionReason.AlreadyExists, "comment ${change.commentId}")
        if (thread.deleted) reject(RejectionReason.NotFound, "thread ${change.threadId}")
        overlay.write(null, CommentRow(change.commentId, change.threadId, thread.pageId, change.author, change.body, change.importedAt ?: now))
    }

    private suspend fun edit(change: Change.CommentEdit) {
        requireBody(change.body)
        val comment = existingComment(change.commentId)
        if (comment.deleted || comment.body == change.body) return
        overlay.write(comment, comment.copy(body = change.body, editedAt = now))
    }

    private suspend fun delete(change: Change.CommentDelete) {
        requireAuthor(change.deletedBy)
        val comment = existingComment(change.commentId)
        if (comment.deleted) return
        overlay.write(
            comment,
            comment.copy(body = "", deleted = true, deletedBy = change.deletedBy, deletedBodyCheck = CommentRow.bodyCheckOf(comment.id, comment.body), reactions = emptyList()),
        )
        // A thread left without a live comment goes with it ("the first comment … without others' replies", §8).
        val thread = overlay.commentThread(comment.threadId) ?: return
        if (!thread.deleted && overlay.commentsOfThread(thread.id).none { !it.deleted }) overlay.write(thread, thread.copy(deleted = true))
    }

    private suspend fun restore(change: Change.CommentRestore) {
        requireAuthor(change.restoredBy)
        requireBody(change.body)
        val comment = existingComment(change.commentId)
        if (!comment.deleted) return
        // Someone else's words come back only as they were (the check value), never as new text under their name.
        if (change.restoredBy != comment.author && CommentRow.bodyCheckOf(comment.id, change.body) != comment.deletedBodyCheck) {
            reject(RejectionReason.Malformed, "the restored body isn't the deleted one")
        }
        overlay.write(comment, comment.copy(body = change.body, deleted = false, deletedBy = null, deletedBodyCheck = null))
        val thread = overlay.commentThread(comment.threadId) ?: return
        if (thread.deleted) overlay.write(thread, thread.copy(deleted = false))
    }

    private suspend fun deleteThread(change: Change.CommentDeleteThread) {
        requireAuthor(change.deletedBy)
        val thread = existingThread(change.threadId)
        for (comment in overlay.commentsOfThread(thread.id).sortedBy { it.id.value }) {
            if (comment.deleted) continue
            overlay.write(
                comment,
                comment.copy(body = "", deleted = true, deletedBy = change.deletedBy, deletedBodyCheck = CommentRow.bodyCheckOf(comment.id, comment.body), reactions = emptyList()),
            )
        }
        if (!thread.deleted) overlay.write(thread, thread.copy(deleted = true))
    }

    private suspend fun resolve(change: Change.CommentResolve) {
        requireAuthor(change.by)
        val thread = existingThread(change.threadId)
        if (thread.deleted || thread.isResolved == change.resolved) return
        val updated = if (change.resolved) thread.copy(resolvedBy = change.by, resolvedAt = now) else thread.copy(resolvedBy = null, resolvedAt = null)
        overlay.write(thread, updated)
    }

    private suspend fun react(change: Change.CommentReact) {
        if (!isPrincipalId(change.userId)) reject(RejectionReason.Malformed, "bad userId")
        val emoji = change.emoji
        if (emoji.isEmpty() || emoji.length > CommentLimits.MAX_EMOJI_LENGTH || emoji.any { it.isWhitespace() || it.isISOControl() }) {
            reject(RejectionReason.Malformed, "not an emoji")
        }
        requireText(emoji, CommentLimits.MAX_EMOJI_LENGTH, "emoji", wholeText = true)
        val comment = existingComment(change.commentId)
        if (comment.deleted) return
        val byEmoji = comment.reactions.associate { it.emoji to it.userIds.toMutableSet() }.toMutableMap()
        val users = byEmoji.getOrPut(emoji) { mutableSetOf() }
        val changed = if (change.on) users.add(change.userId) else users.remove(change.userId)
        if (!changed) return
        val reactions = byEmoji.filterValues { it.isNotEmpty() }.entries.sortedBy { it.key }
            .map { (key, userIds) -> CommentReaction(key, userIds.sorted()) }
        if (reactions.size > CommentLimits.MAX_REACTION_KINDS) reject(RejectionReason.Malformed, "more than ${CommentLimits.MAX_REACTION_KINDS} reactions")
        overlay.write(comment, comment.copy(reactions = reactions))
    }

    private suspend fun reanchor(change: Change.CommentReanchor) {
        change.quote?.let { requireText(it, TextAnchor.MAX_QUOTE, "quote", wholeText = true) }
        val thread = existingThread(change.threadId)
        // A paste of a cut may bring the thread's text to another page (the footprint needs Edit on both): it follows.
        val placed = placement(thread.pageId, change.level, change.blockId, change.anchor, change.range, change.quote, samePage = false)
        val pageId = placed.pageId ?: thread.pageId
        val updated = thread.copy(pageId = pageId, level = placed.level, blockId = placed.blockId, anchor = placed.anchor, note = change.note)
        if (updated == thread) return
        overlay.write(thread, updated)
        if (pageId != thread.pageId) {
            for (comment in overlay.commentsOfThread(thread.id).sortedBy { it.id.value }) {
                if (comment.pageId != pageId) overlay.write(comment, comment.copy(pageId = pageId))
            }
        }
    }

    /**
     * What a thread is about, checked: [level], its block and its anchor (given, or built from [range]); [pageId] is the
     * block's page (null for a page thread).
     */
    private class Placement(val level: CommentLevel, val blockId: BlockId?, val anchor: TextAnchor?, val pageId: PageId? = null)

    private suspend fun placement(
        pageId: PageId,
        level: CommentLevel,
        blockId: BlockId?,
        anchor: TextAnchor?,
        range: TextRange?,
        quote: String?,
        samePage: Boolean = true,
    ): Placement {
        if (level == CommentLevel.Page) {
            if (blockId != null || anchor != null || range != null) reject(RejectionReason.Malformed, "a page thread has no block")
            return Placement(level, null, null)
        }
        if (blockId == null) reject(RejectionReason.Malformed, "a ${level.name.lowercase()} thread needs a block")
        if (!isValidUuid(blockId.value)) reject(RejectionReason.Malformed, "blockId is not a UUID")
        val block = overlay.block(blockId) ?: reject(RejectionReason.NotFound, "block $blockId")
        if (samePage && block.pageId != pageId) reject(RejectionReason.Malformed, "block $blockId is not on page $pageId")
        if (level == CommentLevel.Block) {
            if (anchor != null || range != null) reject(RejectionReason.Malformed, "a block thread has no text anchor")
            return Placement(level, blockId, null, block.pageId)
        }
        if ((anchor == null) == (range == null)) reject(RejectionReason.Malformed, "a text thread needs exactly one of anchor and range")
        val built = anchor?.also { validateAnchor(it, blockId) } ?: anchorFrom(block, range!!)
        return Placement(level, blockId, if (quote != null) built.copy(quote = quote) else built, block.pageId)
    }

    private fun anchorFrom(block: Block, range: TextRange): TextAnchor {
        if (range.start < 0 || range.isEmpty || range.endExclusive > block.text.length) {
            reject(RejectionReason.Malformed, "range [${range.start}, ${range.endExclusive}) outside the block's text")
        }
        return CommentAnchors.anchorOf(block, range) ?: reject(RejectionReason.Malformed, "block ${block.id} has an unreadable text state")
    }

    private fun validateAnchor(anchor: TextAnchor, blockId: BlockId) {
        if (anchor.blockId != blockId) reject(RejectionReason.Malformed, "the anchor is on another block")
        requireText(anchor.quote, TextAnchor.MAX_QUOTE, "quote", wholeText = true)
        requireText(anchor.before, TextAnchor.MAX_CONTEXT, "before", wholeText = true)
        requireText(anchor.after, TextAnchor.MAX_CONTEXT, "after", wholeText = true)
        requireCharRef(anchor.start)
        requireCharRef(anchor.end)
    }

    private fun requireCharRef(ref: CharRef) {
        if (ref.id.length > MAX_CHAR_REF_LENGTH || ref.charId == null) reject(RejectionReason.Malformed, "bad character id")
    }

    private fun requireBody(body: String) {
        requireText(body, CommentLimits.MAX_BODY, "body", wholeText = true)
        if (body.isBlank()) reject(RejectionReason.Malformed, "an empty comment")
    }

    private fun requireAuthor(author: CommentAuthorRef) {
        val valid = when (author) {
            is CommentAuthorRef.Person -> isPrincipalId(author.userId)
            is CommentAuthorRef.Agent -> isPrincipalId(author.agentId) && isPrincipalId(author.ownerUserId)
            is CommentAuthorRef.Link -> isPrincipalId(author.linkId) && author.displayName.length <= OperationLimits.MAX_TITLE_LENGTH
            CommentAuthorRef.System -> true
        }
        if (!valid) reject(RejectionReason.Malformed, "bad author")
    }

    /** A user, agent or link id: a UUID in hosted mode, `local` for a self-hosted owner; never empty or odd. */
    private fun isPrincipalId(value: String): Boolean =
        value.isNotEmpty() && value.length <= MAX_PRINCIPAL_ID_LENGTH && value.all { it.isLetterOrDigit() || it == '-' || it == '_' }

    private fun requireUuid(value: String, field: String) {
        if (!isValidUuid(value)) reject(RejectionReason.Malformed, "$field is not a UUID")
    }

    private suspend fun existingThread(threadId: ThreadId): CommentThreadRow {
        requireUuid(threadId.value, "threadId")
        return overlay.commentThread(threadId) ?: reject(RejectionReason.NotFound, "thread $threadId")
    }

    private suspend fun existingComment(commentId: CommentId): CommentRow {
        requireUuid(commentId.value, "commentId")
        return overlay.comment(commentId) ?: reject(RejectionReason.NotFound, "comment $commentId")
    }

    companion object {
        /** A device id (UUID) with the `~diff` suffix, `@`, and a 64-bit clock fits easily. */
        private const val MAX_CHAR_REF_LENGTH = 128

        private const val MAX_PRINCIPAL_ID_LENGTH = 64
    }
}

/**
 * The comment rows that follow block [block] to page [targetPageId] (`block.move`, docs/comments.md §4.2 "Drag / move a
 * block"): its threads and their comments get the new page in the same commit, so the target page's viewers see them.
 */
internal suspend fun moveCommentsWithBlock(overlay: OverlayView, block: Block, targetPageId: PageId) {
    if (block.pageId == targetPageId) return
    for (thread in overlay.commentThreadsOfPage(block.pageId).sortedBy { it.id.value }) {
        if (thread.blockId != block.id) continue
        overlay.write(thread, thread.copy(pageId = targetPageId))
        for (comment in overlay.commentsOfThread(thread.id).sortedBy { it.id.value }) {
            if (comment.pageId != targetPageId) overlay.write(comment, comment.copy(pageId = targetPageId))
        }
    }
}

/**
 * The comment rows that follow characters moved by `block.split` or `block.merge` (docs/rtc-r5.md §5.4): a text thread on
 * [source] whose start moved goes to [target] with the same character ids (renamed where the move qualified or
 * unqualified them, [io.hiki.core.text.TextMoves.targetIdOf]); a range across a split point stays, shortened by the
 * tombstones the moved characters left. [merge]: the merged block's block threads become text threads on the merged-in
 * text (a block thread of [target] when no visible text came). Comment rows get [target]'s page.
 */
internal suspend fun carryCommentsOnMove(overlay: OverlayView, source: Block, target: Block, moved: io.hiki.core.text.TextMoves.Moved, merge: Boolean) {
    val rangesByReplica = moved.ranges.groupBy { it.replica.value }
    fun isMoved(id: io.hiki.core.text.CharId): Boolean =
        rangesByReplica[id.replica.value]?.any { id.clock >= it.clock && id.clock - it.clock < it.length } == true
    fun renamed(ref: CharRef): CharRef {
        val id = ref.charId ?: return ref
        if (!isMoved(id)) return ref
        return CharRef.of(io.hiki.core.text.TextMoves.targetIdOf(id, source.id, moved.target, target.id), ref.side)
    }
    var mergedSpan: TextRange? = null
    if (merge) {
        val targetNames = moved.ranges.groupBy { it.toReplica.value }
        val indices = moved.target.visibleIds().withIndex().filter { (_, id) ->
            targetNames[id.replica.value]?.any { id.clock >= it.clock && id.clock - it.clock < it.length } == true
        }.map { it.index }
        if (indices.isNotEmpty()) mergedSpan = TextRange(indices.first(), indices.last() + 1)
    }
    for (thread in overlay.commentThreadsOfPage(source.pageId).sortedBy { it.id.value }) {
        if (thread.blockId != source.id || thread.deleted) continue
        val anchor = thread.anchor
        val carried = if (thread.level == CommentLevel.Text && anchor != null) {
            val start = anchor.start.charId
            if (start == null || !isMoved(start)) continue
            val end = if (anchor.end.charId?.let(::isMoved) == true) renamed(anchor.end) else renamed(anchor.start)
            thread.copy(blockId = target.id, pageId = target.pageId, anchor = anchor.copy(blockId = target.id, start = renamed(anchor.start), end = end))
        } else if (merge && thread.level == CommentLevel.Block) {
            val spanAnchor = mergedSpan?.let { CommentAnchors.anchorOf(moved.target, target.id, it) }
            if (spanAnchor != null) {
                thread.copy(blockId = target.id, pageId = target.pageId, level = CommentLevel.Text, anchor = spanAnchor)
            } else {
                thread.copy(blockId = target.id, pageId = target.pageId)
            }
        } else {
            continue
        }
        overlay.write(thread, carried)
        if (carried.pageId != thread.pageId) {
            for (comment in overlay.commentsOfThread(thread.id).sortedBy { it.id.value }) {
                if (comment.pageId != carried.pageId) overlay.write(comment, comment.copy(pageId = carried.pageId))
            }
        }
    }
}
