package io.hiki.core.model

import io.hiki.core.comments.CommentAuthorRef
import io.hiki.core.comments.CommentId
import io.hiki.core.comments.TextAnchor
import io.hiki.core.comments.ThreadId
import io.hiki.core.comments.ThreadNote
import io.hiki.core.notifications.CommentLevel
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * A comment thread (docs/comments.md §1, §7): side data of page [pageId], in the page's scope, never written into the
 * page's Markdown. [level] says what it is about: the whole page, block [blockId], or the characters of [anchor] in
 * that block. [blockId] is set for block and text threads ([anchor]'s block for text). A thread whose block is deleted
 * is kept ("Not on the page", §4.4); restoring the block brings it back.
 *
 * [firstCommentId] is the comment `comment.create` wrote with the thread. [note] is set by the healing pass when a text
 * thread fell back to its block ([ThreadNote.TextChanged], §4.3). Times are epoch milliseconds (the server's receive
 * time once confirmed).
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
@SerialName("commentThread")
data class CommentThreadRow(
    val id: ThreadId,
    val pageId: PageId,
    val level: CommentLevel,
    val firstCommentId: CommentId,
    val createdBy: CommentAuthorRef,
    val createdAt: Long,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val blockId: BlockId? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val anchor: TextAnchor? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val note: ThreadNote? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val resolvedBy: CommentAuthorRef? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val resolvedAt: Long? = null,
    override val deleted: Boolean = false,
) : Row {
    override val entityKind: EntityKind get() = EntityKind.CommentThread
    override val entityId: String get() = id.value

    val isResolved: Boolean get() = resolvedAt != null
}

/** One emoji on a comment and the people who reacted with it (set semantics per (comment, user, emoji), §8). */
@Serializable
data class CommentReaction(val emoji: String, val userIds: List<String>)

/**
 * One comment of thread [threadId] (docs/comments.md §7): a Markdown [body] (at most 10,000 characters, @mentions as
 * `[@Name](hiki:user/<id>)`), in the scope of page [pageId] like its thread. A deleted comment keeps its row
 * (tombstone, empty body) so a deleted first comment shows "Comment deleted" while others' replies stay; [deletedBy]
 * says who deleted it, for `comment.restore` (Undo). [reactions] are sorted by emoji, each list by user id, so every
 * replica writes identical rows.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
@SerialName("comment")
data class CommentRow(
    val id: CommentId,
    val threadId: ThreadId,
    val pageId: PageId,
    val author: CommentAuthorRef,
    val body: String,
    val createdAt: Long,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val editedAt: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val reactions: List<CommentReaction> = emptyList(),
    @EncodeDefault(EncodeDefault.Mode.NEVER) val deletedBy: CommentAuthorRef? = null,
    /**
     * A check value of the body before the delete ([bodyCheckOf]), never the text itself: a deleted comment's text must
     * not live on (notifications-api.md §3). `comment.restore` (Undo) brings the body from the deleter's device; one
     * restored by someone other than its author must match it, so nobody can restore other words under another name.
     */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val deletedBodyCheck: String? = null,
    override val deleted: Boolean = false,
) : Row {
    override val entityKind: EntityKind get() = EntityKind.Comment
    override val entityId: String get() = id.value

    companion object {
        /** The [deletedBodyCheck] of comment [commentId] with [body]: a derived hash, identical on every replica. */
        fun bodyCheckOf(commentId: CommentId, body: String): String = derivedUuid("commentBody:" + commentId.value + ":" + body)
    }
}
