package io.hiki.app.comments

import io.hiki.core.access.UserId
import io.hiki.core.comments.CommentAuthorRef
import io.hiki.core.comments.CommentId
import io.hiki.core.comments.ThreadId
import io.hiki.core.model.CommentThreadRow
import io.hiki.core.model.PageId
import io.hiki.core.notifications.CommentLevel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map

/**
 * A test double of the comments seam, held in memory (UI tests and screenshots; the app uses [StoreCommentsRepository]).
 * Anchors are kept as given (no character ids, no healing): a thread stays on the offsets it was created with.
 * [people] are the members the @ menu offers ([MentionCandidate.hasAccess] as given); [rightsOf] the caller's rights per
 * page. Nothing persists.
 */
class StubCommentsRepository(
    private val me: CommentAuthor = CommentAuthor("me", "You"),
    private val people: List<MentionCandidate> = emptyList(),
    private val rightsOf: (PageId) -> CommentRights = { CommentRights(UserId(me.id), me.displayName, canComment = true, canEdit = true, fullAccess = true) },
    private val clock: () -> Long = { kotlin.time.Clock.System.now().toEpochMilliseconds() },
    /** Deep links: `hiki://page/<id>#comment-<thread>`. */
    private val linkBase: String = "hiki://page/",
) : CommentsRepository {
    private val allThreads = MutableStateFlow<List<CommentThread>>(emptyList())

    /** Deleted comments kept for Undo (restore), by id, with their thread's state before the delete. */
    private val deletedThreads = HashMap<CommentId, CommentThread>()
    private var nextId = 1

    private fun newId(prefix: String) = "$prefix-${nextId++}"

    /** Tests and screenshots: puts [threads] in as they are. */
    fun seed(threads: List<CommentThread>) {
        allThreads.value = allThreads.value + threads
    }

    /** Tests: moves a thread (as the backend's resolve would after an edit elsewhere). */
    fun place(threadId: ThreadId, placement: ThreadPlacement) = update(threadId) { thread -> thread.copy(placement = placement) }

    val snapshot: List<CommentThread> get() = allThreads.value

    override fun threads(pageId: PageId): Flow<List<CommentThread>> = allThreads.map { threads -> threads.filter { it.pageId == pageId } }

    override fun rights(pageId: PageId): Flow<CommentRights> = MutableStateFlow(rightsOf(pageId))

    override suspend fun createThread(pageId: PageId, target: CommentTarget, body: String): CommentCall<ThreadId> {
        if (!rightsOf(pageId).canComment) return CommentCall.Refused("You can view, but not comment")
        val now = clock()
        val threadId = ThreadId(newId("thread"))
        val (level, placement) = when (target) {
            CommentTarget.Page -> CommentLevel.Page to ThreadPlacement.OnPage
            is CommentTarget.Block -> CommentLevel.Block to ThreadPlacement.OnBlock(target.blockId)
            is CommentTarget.Text -> CommentLevel.Text to ThreadPlacement.OnText(target.blockId, target.start, target.endExclusive)
        }
        val comment = Comment(CommentId(newId("comment")), me, body, now)
        allThreads.value = allThreads.value + stubThread(threadId, pageId, level, placement, me, now, listOf(comment))
        return CommentCall.Ok(threadId)
    }

    companion object {
        /** A thread view with a stand-in synced row (the stub has no anchors). */
        fun stubThread(
            threadId: ThreadId,
            pageId: PageId,
            level: CommentLevel,
            placement: ThreadPlacement,
            author: CommentAuthor,
            createdAt: Long,
            comments: List<Comment>,
            quote: String? = null,
            orphanText: String? = null,
            resolvedBy: CommentAuthor? = null,
            resolvedAt: Long? = null,
        ): CommentThread = CommentThread(
            id = threadId, pageId = pageId, level = level, placement = placement, quote = quote, orphanText = orphanText,
            createdBy = author, createdAt = createdAt, resolvedBy = resolvedBy, resolvedAt = resolvedAt, comments = comments, muted = false,
            stored = CommentThreadRow(
                id = threadId, pageId = pageId, level = level, firstCommentId = comments.first().id,
                createdBy = CommentAuthorRef.Person(author.id), createdAt = createdAt,
                blockId = when (placement) {
                    is ThreadPlacement.OnBlock -> placement.blockId
                    is ThreadPlacement.OnText -> placement.blockId
                    is ThreadPlacement.TextDeleted -> placement.blockId
                    else -> null
                },
                resolvedAt = resolvedAt,
            ),
        )
    }

    /** The stub keeps the quote the UI knows (the real backend takes it from the block itself). */
    fun setQuote(threadId: ThreadId, quote: String) = update(threadId) { thread -> thread.copy(quote = quote) }

    override suspend fun reply(threadId: ThreadId, body: String): CommentCall<CommentId> {
        val commentId = CommentId(newId("comment"))
        val found = update(threadId) { thread -> thread.copy(comments = thread.comments + Comment(commentId, me, body, clock())) }
        return if (found) CommentCall.Ok(commentId) else CommentCall.Refused("The thread was deleted")
    }

    override suspend fun edit(commentId: CommentId, body: String): CommentCall<Unit> = updateComment(commentId) { comment ->
        if (comment.author.id != me.id) null else comment.copy(body = body, editedAt = clock())
    }

    override suspend fun delete(commentId: CommentId): CommentCall<Unit> {
        val thread = threadOf(commentId) ?: return CommentCall.Refused("Comment not found")
        val comment = thread.comments.first { it.id == commentId }
        val rights = rightsOf(thread.pageId)
        val own = comment.author.id == me.id
        if (!own && !(rights.fullAccess && thread.resolved)) return CommentCall.Refused("Resolve the thread first")
        deletedThreads[commentId] = thread
        val first = thread.comments.first().id == commentId
        val othersReplied = thread.comments.drop(1).any { it.author.id != comment.author.id }
        allThreads.value = when {
            first && !othersReplied -> allThreads.value.filterNot { it.id == thread.id }
            first -> allThreads.value.map { if (it.id == thread.id) it.copy(comments = it.comments.map { item -> if (item.id == commentId) item.copy(deleted = true) else item }) else it }
            else -> allThreads.value.map { if (it.id == thread.id) it.copy(comments = it.comments.filterNot { item -> item.id == commentId }) else it }
        }
        return CommentCall.Ok(Unit)
    }

    override suspend fun restore(commentId: CommentId): CommentCall<Unit> {
        val before = deletedThreads.remove(commentId) ?: return CommentCall.Refused("Nothing to restore")
        allThreads.value = allThreads.value.filterNot { it.id == before.id } + before
        return CommentCall.Ok(Unit)
    }

    override suspend fun deleteThread(threadId: ThreadId): CommentCall<Unit> {
        val thread = allThreads.value.firstOrNull { it.id == threadId } ?: return CommentCall.Refused("Thread not found")
        val rights = rightsOf(thread.pageId)
        val allMine = thread.comments.all { it.author.id == me.id }
        if (!allMine && !(rights.fullAccess && thread.resolved)) return CommentCall.Refused("Resolve the thread first")
        deletedThreads[thread.comments.first().id] = thread
        allThreads.value = allThreads.value.filterNot { it.id == threadId }
        return CommentCall.Ok(Unit)
    }

    override suspend fun setResolved(threadId: ThreadId, resolved: Boolean): CommentCall<Unit> {
        val found = update(threadId) { thread ->
            if (resolved) thread.copy(resolvedBy = me, resolvedAt = clock()) else thread.copy(resolvedBy = null, resolvedAt = null)
        }
        return if (found) CommentCall.Ok(Unit) else CommentCall.Refused("Thread not found")
    }

    override suspend fun react(commentId: CommentId, emoji: String, on: Boolean): CommentCall<Unit> = updateComment(commentId) { comment ->
        val existing = comment.reactions.firstOrNull { it.emoji == emoji }
        val reactions = when {
            on && existing == null -> comment.reactions + ReactionSummary(emoji, 1, mine = true, names = listOf(me.displayName))
            on && existing != null && !existing.mine -> comment.reactions.map { if (it.emoji == emoji) it.copy(count = it.count + 1, mine = true, names = it.names + me.displayName) else it }
            !on && existing != null && existing.mine -> comment.reactions.mapNotNull {
                if (it.emoji != emoji) it else if (it.count <= 1) null else it.copy(count = it.count - 1, mine = false, names = it.names - me.displayName)
            }
            else -> comment.reactions
        }
        comment.copy(reactions = reactions)
    }

    override suspend fun setMuted(threadId: ThreadId, muted: Boolean): CommentCall<Unit> {
        val found = update(threadId) { thread -> thread.copy(muted = muted) }
        return if (found) CommentCall.Ok(Unit) else CommentCall.Refused("Thread not found")
    }

    override suspend fun mentionCandidates(pageId: PageId, query: String): List<MentionCandidate> {
        val lower = query.lowercase()
        return people.filter { person ->
            person.displayName.lowercase().startsWith(lower) || person.username.lowercase().startsWith(lower) ||
                person.displayName.lowercase().split(' ').any { part -> part.startsWith(lower) }
        }
    }

    /** People granted View through [shareForMention], for tests. */
    val sharedForMention = mutableListOf<Pair<PageId, UserId>>()

    override suspend fun shareForMention(pageId: PageId, userId: UserId): CommentCall<Unit> {
        if (!rightsOf(pageId).fullAccess) return CommentCall.Refused("Only people with Full access can share this page.")
        sharedForMention += pageId to userId
        return CommentCall.Ok(Unit)
    }

    override fun threadLink(pageId: PageId, threadId: ThreadId): String = "$linkBase${pageId.value}#comment-${threadId.value}"

    private fun threadOf(commentId: CommentId): CommentThread? = allThreads.value.firstOrNull { thread -> thread.comments.any { it.id == commentId } }

    private fun update(threadId: ThreadId, change: (CommentThread) -> CommentThread): Boolean {
        var found = false
        allThreads.value = allThreads.value.map { thread -> if (thread.id == threadId) change(thread).also { found = true } else thread }
        return found
    }

    private fun updateComment(commentId: CommentId, change: (Comment) -> Comment?): CommentCall<Unit> {
        val thread = threadOf(commentId) ?: return CommentCall.Refused("Comment not found")
        val comment = thread.comments.first { it.id == commentId }
        val changed = change(comment) ?: return CommentCall.Refused("You can only change your own comments")
        update(thread.id) { current -> current.copy(comments = current.comments.map { if (it.id == commentId) changed else it }) }
        return CommentCall.Ok(Unit)
    }
}
