package io.hiki.app.comments

import androidx.compose.runtime.staticCompositionLocalOf
import io.hiki.core.access.UserId
import io.hiki.core.comments.CommentId
import io.hiki.core.comments.ThreadId
import io.hiki.core.model.BlockId
import io.hiki.core.model.CommentThreadRow
import io.hiki.core.model.PageId
import io.hiki.core.notifications.CommentLevel
import kotlinx.coroutines.flow.Flow

/*
 * The seam between the comments UI and the comments data layer (docs/comments.md), agreed by both agents 2026-11-27.
 * The UI names raw Markdown offsets in a block's text; the data layer builds and resolves the TextAnchor (§4.1) and
 * writes the `comment.*` operations. Model rows and anchors live in core (`io.hiki.core.comments`,
 * `io.hiki.core.model.CommentThreadRow` / `CommentRow`); these are the UI's views of them.
 */

/** What the UI asks to comment on (§2). Offsets are raw Markdown offsets in the block's text. */
sealed interface CommentTarget {
    data object Page : CommentTarget

    data class Block(val blockId: BlockId) : CommentTarget

    data class Text(val blockId: BlockId, val start: Int, val endExclusive: Int) : CommentTarget
}

/** Where a thread shows now: `CommentAnchors.resolve` (§4.1), in raw Markdown offsets. */
sealed interface ThreadPlacement {
    /** A page thread: the discussion below the title. */
    data object OnPage : ThreadPlacement

    /**
     * On a block; [note] when a text thread fell back to its block (§4.3 step 3). A text thread whose character ids this
     * device doesn't know yet (§4.2 "offline") also shows here, without a note, until they arrive.
     */
    data class OnBlock(val blockId: BlockId, val note: BlockNote? = null) : ThreadPlacement

    data class OnText(val blockId: BlockId, val start: Int, val endExclusive: Int) : ThreadPlacement

    /** Every commented character deleted: a collapsed marker at [at], "Text deleted" with the quote struck through. */
    data class TextDeleted(val blockId: BlockId, val at: Int) : ThreadPlacement

    /** The block is gone: listed under "Not on the page" (§4.4). */
    data object Orphaned : ThreadPlacement
}

enum class BlockNote { TextChanged }

enum class AuthorKind { User, Agent, Link }

/** Who wrote a comment; an agent shows as "Research agent, for Jan" ([ownerName]). */
data class CommentAuthor(val id: String, val displayName: String, val kind: AuthorKind = AuthorKind.User, val ownerName: String? = null) {
    val shownName: String get() = if (kind == AuthorKind.Agent && ownerName != null) "$displayName, for $ownerName" else displayName
}

data class ReactionSummary(val emoji: String, val count: Int, val mine: Boolean, val names: List<String>)

data class Comment(
    val id: CommentId,
    val author: CommentAuthor,
    /** Markdown with mentions as `[@Name](hiki:user/<uuid>)` (§6). */
    val body: String,
    val createdAt: Long,
    val editedAt: Long? = null,
    /** A deleted first comment with replies stays as "Comment deleted". */
    val deleted: Boolean = false,
    val reactions: List<ReactionSummary> = emptyList(),
    /**
     * The current shown names of the people [body] mentions, by user id (guest-accounts.md §8: a chip shows "Name
     * (deleted)" once the account is gone; the Markdown keeps the name as typed). Missing: the typed name shows.
     */
    val mentionNames: Map<String, String> = emptyMap(),
)

data class CommentThread(
    val id: ThreadId,
    val pageId: PageId,
    val level: CommentLevel,
    val placement: ThreadPlacement,
    /** The commented text at creation (text threads), at most 1,000 characters. */
    val quote: String?,
    /** A deleted block's last text (block threads, §4.4). */
    val orphanText: String?,
    val createdBy: CommentAuthor,
    val createdAt: Long,
    val resolvedBy: CommentAuthor?,
    val resolvedAt: Long?,
    val comments: List<Comment>,
    /** The Inbox's thread mute (notifications-api.md §6), the caller's own. */
    val muted: Boolean,
    /**
     * The synced row behind this view. The editor passes it to `io.hiki.core.comments.CommentReanchoring` (Enter,
     * Backspace merge, paste of a cut) and never reads its internals.
     */
    val stored: CommentThreadRow,
) {
    val resolved: Boolean get() = resolvedAt != null
    val lastActivity: Long get() = comments.maxOfOrNull { comment -> comment.editedAt ?: comment.createdAt } ?: createdAt
}

/** The caller's rights on one page (§5). */
data class CommentRights(val me: UserId, val myName: String, val canComment: Boolean, val canEdit: Boolean, val fullAccess: Boolean) {
    companion object {
        fun viewOnly(me: UserId, myName: String) = CommentRights(me, myName, canComment = false, canEdit = false, fullAccess = false)
    }
}

/** A person the @ menu offers; [hasAccess]: View or more on the page. */
data class MentionCandidate(val userId: UserId, val displayName: String, val username: String, val hasAccess: Boolean)

/** Every write's answer: never throws for a refusal. */
sealed interface CommentCall<out T> {
    data class Ok<T>(val value: T) : CommentCall<T>

    data class Refused(val message: String) : CommentCall<Nothing>
}

/** Comments of the pages of one workspace, as the signed-in caller. */
interface CommentsRepository {
    /** Every thread of the page (open, resolved, orphaned), live; deleted threads are left out. */
    fun threads(pageId: PageId): Flow<List<CommentThread>>

    fun rights(pageId: PageId): Flow<CommentRights>

    suspend fun createThread(pageId: PageId, target: CommentTarget, body: String): CommentCall<ThreadId>

    suspend fun reply(threadId: ThreadId, body: String): CommentCall<CommentId>

    suspend fun edit(commentId: CommentId, body: String): CommentCall<Unit>

    /** comment.delete (§8): the first comment without others' replies deletes the thread. */
    suspend fun delete(commentId: CommentId): CommentCall<Unit>

    /** The snackbar's Undo of [delete] (`comment.restore`), by whoever deleted it, on this device. */
    suspend fun restore(commentId: CommentId): CommentCall<Unit>

    suspend fun deleteThread(threadId: ThreadId): CommentCall<Unit>

    suspend fun setResolved(threadId: ThreadId, resolved: Boolean): CommentCall<Unit>

    suspend fun react(commentId: CommentId, emoji: String, on: Boolean): CommentCall<Unit>

    suspend fun setMuted(threadId: ThreadId, muted: Boolean): CommentCall<Unit>

    /** The @ menu: people whose name or username starts with [query]; the UI sorts those without access last. */
    suspend fun mentionCandidates(pageId: PageId, query: String): List<MentionCandidate>

    /**
     * "Share and mention" (§6): `SetEntry(page, User(userId), View)` through the access API. Needs a connection (access
     * changes are never queued offline); answers Ok only once the server committed the grant, so the mention the UI
     * inserts afterwards reaches the person. Refused without Full access.
     */
    suspend fun shareForMention(pageId: PageId, userId: UserId): CommentCall<Unit>

    /** Copy link: a deep link to the thread. */
    fun threadLink(pageId: PageId, threadId: ThreadId): String
}

/** The open workspace's comments; null: no comments UI (local-only stores, previews). */
val LocalCommentsRepository = staticCompositionLocalOf<CommentsRepository?> { null }
