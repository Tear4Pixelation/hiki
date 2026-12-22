package io.hiki.app.comments

import io.hiki.app.sharing.ShareBackend
import io.hiki.app.sharing.ShareCall
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.AccessPolicy
import io.hiki.core.access.UserId
import io.hiki.core.accounts.AccessCommandBody
import io.hiki.core.accounts.AccessCommandKinds
import io.hiki.core.accounts.PersonKinds
import io.hiki.core.accounts.SubjectRef
import io.hiki.core.comments.AnchorResolution
import io.hiki.core.comments.CommentAnchors
import io.hiki.core.comments.CommentAuthorRef
import io.hiki.core.comments.CommentId
import io.hiki.core.comments.CommentLimits
import io.hiki.core.comments.TextRange
import io.hiki.core.comments.ThreadId
import io.hiki.core.model.CommentRow
import io.hiki.core.model.CommentThreadRow
import io.hiki.core.model.EntityKind
import io.hiki.core.model.PageId
import io.hiki.core.notifications.CommentLevel
import io.hiki.core.operations.Change
import io.hiki.core.operations.RejectionReason
import io.hiki.storage.HikiStore
import io.hiki.storage.StoreEvent
import io.hiki.storage.SubmitResult
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Who is commenting on this device: the signed-in person (`local` and "You" for a local-only workspace). */
data class CommentIdentity(val userId: UserId, val displayName: String) {
    val author: CommentAuthorRef get() = CommentAuthorRef.Person(userId.value)

    companion object {
        val LOCAL: CommentIdentity = CommentIdentity(UserId("local"), "You")
    }
}

/**
 * The comments data layer of one open workspace (docs/comments.md), over the device's local store: threads are synced
 * rows read from it and refreshed on every store event that touches comments or blocks; every action is a `comment.*`
 * operation through the store's writer, so it works offline and syncs like any edit. Comment actions are not on the
 * page's undo stack (§8); [restore] is the snackbar's Undo of [delete].
 *
 * [share] is the workspace's share API (hosted servers), used for the @ menu's people and "Share and mention"; null for a
 * local-only workspace. [accessPolicy] is the device's replica of its access (null: no limits known, local only).
 */
class StoreCommentsRepository(
    private val store: HikiStore,
    private val identity: CommentIdentity,
    private val accessPolicy: suspend () -> AccessPolicy?,
    private val share: ShareBackend? = null,
    private val threadLinkBase: String = "hiki:page/",
    /**
     * The inbox's thread mutes (notifications-api.md §6): sends "Mute replies" for a thread of the open workspace;
     * false when it couldn't (no inbox). Null: muting isn't available (a local-only workspace).
     */
    private val threadMutes: (suspend (pageId: PageId, threadId: ThreadId, muted: Boolean) -> Boolean)? = null,
    /**
     * The workspace's people by user id ([io.hiki.app.images.MemberNames]: members and the guests the caller may see),
     * null for someone not listed. Null: no members list (a local-only workspace).
     */
    private val memberNames: (suspend (userId: String) -> String?)? = null,
) : CommentsRepository {
    /** Threads this device muted or unmuted (the inbox keeps the rows; it has no read API for them on the device yet). */
    private val muted = kotlinx.coroutines.flow.MutableStateFlow<Set<ThreadId>>(emptySet())

    /** Bodies of comments deleted on this device, for [restore] (the row keeps only a check value, never the text). */
    private val deletedBodies = HashMap<CommentId, String>()
    private val deletedBodiesLock = Mutex()

    /**
     * People's names by user id ("Someone" until known): from the members list and the names lookup ([resolveNames]),
     * and from the @ menu's people search.
     */
    private val names = HashMap<String, String>()
    private val namesLock = Mutex()

    /** Ids the lookups answered without a name (not asked again this session). */
    private val unnamed = HashSet<String>()

    /** False once the server answered that it has no names lookup (an older server): not asked again. */
    private var namesLookup = true

    override fun threads(pageId: PageId): Flow<List<CommentThread>> = channelFlow {
        val wake = Channel<Unit>(Channel.CONFLATED)
        launch {
            store.writer.events.collect { event -> if (concernsComments(event)) wake.trySend(Unit) }
        }
        launch { muted.collect { wake.trySend(Unit) } }
        send(load(pageId))
        for (signal in wake) send(load(pageId))
    }.conflate()

    override fun rights(pageId: PageId): Flow<CommentRights> = channelFlow {
        send(rightsNow(pageId))
        store.writer.events.collect { event -> if (event is StoreEvent.Rebased && event.accessChanged) send(rightsNow(pageId)) }
    }.conflate()

    private suspend fun rightsNow(pageId: PageId): CommentRights {
        val level = accessPolicy()?.level(pageId) ?: AccessLevel.Full
        return CommentRights(
            me = identity.userId,
            myName = identity.displayName,
            canComment = level >= AccessLevel.Comment,
            canEdit = level >= AccessLevel.Edit,
            fullAccess = level >= AccessLevel.Full,
        )
    }

    private fun concernsComments(event: StoreEvent): Boolean = when (event) {
        is StoreEvent.OperationCommitted -> event.rowWrites.any { it.entityKind == EntityKind.CommentThread || it.entityKind == EntityKind.Comment || it.entityKind == EntityKind.Block }
        is StoreEvent.Rebased -> event.touched?.keys?.any { it.entityKind == EntityKind.CommentThread || it.entityKind == EntityKind.Comment || it.entityKind == EntityKind.Block } ?: true
        else -> true
    }

    /** The page's threads as the UI shows them: every live thread, its live comments, a deleted first one as a placeholder. */
    private suspend fun load(pageId: PageId): List<CommentThread> {
        val view = store.stateView
        val threads = view.commentThreadsOfPage(pageId).filter { !it.deleted }
        resolveNames(threads.flatMap { thread -> peopleOf(thread) + view.commentsOfThread(thread.id).flatMap(::peopleOf) })
        return threads.sortedBy { it.createdAt }.map { thread ->
            val comments = view.commentsOfThread(thread.id).sortedBy { it.createdAt }
                .filter { !it.deleted || it.id == thread.firstCommentId }
                .map { comment -> viewOf(comment) }
            val block = thread.blockId?.let { view.block(it) }
            CommentThread(
                id = thread.id,
                pageId = thread.pageId,
                level = thread.level,
                placement = placementOf(thread, block),
                quote = thread.anchor?.quote,
                orphanText = block?.takeIf { it.deleted }?.text?.take(CommentLimits.MAX_ORPHAN_TEXT),
                createdBy = authorOf(thread.createdBy),
                createdAt = thread.createdAt,
                resolvedBy = thread.resolvedBy?.let { authorOf(it) },
                resolvedAt = thread.resolvedAt,
                comments = comments,
                muted = thread.id in muted.value,
                stored = thread,
            )
        }
    }

    private fun placementOf(thread: CommentThreadRow, block: io.hiki.core.model.Block?): ThreadPlacement {
        if (thread.level == CommentLevel.Page) return ThreadPlacement.OnPage
        if (block == null || block.deleted) return ThreadPlacement.Orphaned
        val note = if (thread.note != null) BlockNote.TextChanged else null
        val anchor = thread.anchor
        if (thread.level == CommentLevel.Block || anchor == null) return ThreadPlacement.OnBlock(block.id, note)
        return when (val resolved = CommentAnchors.resolve(block, anchor)) {
            is AnchorResolution.Range -> ThreadPlacement.OnText(block.id, resolved.start, resolved.endExclusive)
            is AnchorResolution.Collapsed -> ThreadPlacement.TextDeleted(block.id, resolved.at)
            AnchorResolution.Unknown -> ThreadPlacement.OnBlock(block.id)
        }
    }

    private fun viewOf(comment: CommentRow): Comment = Comment(
        id = comment.id,
        author = authorOf(comment.author),
        body = comment.body,
        createdAt = comment.createdAt,
        editedAt = comment.editedAt,
        deleted = comment.deleted,
        reactions = comment.reactions.map { reaction ->
            ReactionSummary(reaction.emoji, reaction.userIds.size, identity.userId.value in reaction.userIds, reaction.userIds.map(::nameOf))
        },
        mentionNames = mentionedIn(comment).mapNotNull { userId -> names[userId]?.let { userId to it } }.toMap(),
    )

    /** The people [comment]'s body mentions (their ids). */
    private fun mentionedIn(comment: CommentRow): List<String> =
        if (comment.deleted) emptyList() else MentionSyntax.mentionsIn(comment.body).map { it.userId.value }

    private fun authorOf(author: CommentAuthorRef): CommentAuthor = when (author) {
        is CommentAuthorRef.Person -> CommentAuthor(author.userId, nameOf(author.userId))
        is CommentAuthorRef.Agent -> CommentAuthor(author.agentId, "Agent", AuthorKind.Agent, ownerName = nameOf(author.ownerUserId))
        is CommentAuthorRef.Link -> CommentAuthor(author.linkId, author.displayName.ifBlank { "Link holder" }, AuthorKind.Link)
        CommentAuthorRef.System -> CommentAuthor("system", "Hiki")
    }

    private fun nameOf(userId: String): String = when (userId) {
        identity.userId.value -> identity.displayName
        else -> names[userId] ?: "Someone"
    }

    /** The people a thread or comment names: its author or creator, resolver, an agent's owner, the reactors. */
    private fun peopleOf(thread: CommentThreadRow): List<String> = listOfNotNull(personOf(thread.createdBy), thread.resolvedBy?.let(::personOf))

    private fun peopleOf(comment: CommentRow): List<String> = listOfNotNull(personOf(comment.author)) + comment.reactions.flatMap { it.userIds } + mentionedIn(comment)

    private fun personOf(author: CommentAuthorRef): String? = when (author) {
        is CommentAuthorRef.Person -> author.userId
        is CommentAuthorRef.Agent -> author.ownerUserId
        else -> null
    }

    /**
     * Learns the names of [userIds] not known yet (guest-accounts.md §8, the comment-author gap): the workspace's
     * members list first, then the names lookup for the rest (guests not listed to the caller, people removed since,
     * deleted accounts as "Name (deleted)"). Offline or refused: asked again on the next load.
     */
    private suspend fun resolveNames(userIds: Collection<String>) {
        val me = identity.userId.value
        val wanted = namesLock.withLock { userIds.filterTo(LinkedHashSet()) { it != me && it !in names && it !in unnamed } }
        if (wanted.isEmpty()) return
        val members = memberNames
        val found = HashMap<String, String>()
        if (members != null) for (userId in wanted) members(userId)?.let { found[userId] = it }
        val rest = wanted - found.keys
        val backend = share
        var answered: Set<String> = emptySet()
        if (rest.isNotEmpty() && backend != null && namesLookup) {
            when (val call = backend.userNames(rest)) {
                is ShareCall.Ok -> {
                    found += call.value.names.filterKeys { it in rest }
                    answered = rest.take(io.hiki.core.accounts.UserNamesResponse.MAX_IDS).toSet()
                }
                ShareCall.NotFound -> namesLookup = false
                else -> Unit
            }
        }
        namesLock.withLock {
            names += found
            unnamed += answered - found.keys
        }
    }

    // ---------------------------------------------------------------- actions

    override suspend fun createThread(pageId: PageId, target: CommentTarget, body: String): CommentCall<ThreadId> {
        val threadId = ThreadId.generate()
        val commentId = CommentId.generate()
        val change = when (target) {
            CommentTarget.Page -> Change.CommentCreate(threadId, pageId, CommentLevel.Page, commentId, identity.author, body)
            is CommentTarget.Block -> Change.CommentCreate(threadId, pageId, CommentLevel.Block, commentId, identity.author, body, blockId = target.blockId)
            is CommentTarget.Text -> {
                val range = TextRange(target.start, target.endExclusive)
                // The ids of this device's state: the server integrates the same ones, so the anchor names the same text.
                val anchor = store.stateView.block(target.blockId)?.let { CommentAnchors.anchorOf(it, range) }
                Change.CommentCreate(
                    threadId, pageId, CommentLevel.Text, commentId, identity.author, body,
                    blockId = target.blockId, anchor = anchor, range = range.takeIf { anchor == null },
                )
            }
        }
        return submit(change).map { threadId }
    }

    override suspend fun reply(threadId: ThreadId, body: String): CommentCall<CommentId> {
        val commentId = CommentId.generate()
        return submit(Change.CommentReply(threadId, commentId, identity.author, body)).map { commentId }
    }

    override suspend fun edit(commentId: CommentId, body: String): CommentCall<Unit> = submit(Change.CommentEdit(commentId, body))

    override suspend fun delete(commentId: CommentId): CommentCall<Unit> {
        val body = store.stateView.comment(commentId)?.body
        val result = submit(Change.CommentDelete(commentId, identity.author))
        if (result is CommentCall.Ok && body != null) deletedBodiesLock.withLock { deletedBodies[commentId] = body }
        return result
    }

    override suspend fun restore(commentId: CommentId): CommentCall<Unit> {
        val body = deletedBodiesLock.withLock { deletedBodies.remove(commentId) } ?: return CommentCall.Refused("This comment can't be brought back here.")
        return submit(Change.CommentRestore(commentId, body, identity.author))
    }

    override suspend fun deleteThread(threadId: ThreadId): CommentCall<Unit> = submit(Change.CommentDeleteThread(threadId, identity.author))

    override suspend fun setResolved(threadId: ThreadId, resolved: Boolean): CommentCall<Unit> =
        submit(Change.CommentResolve(threadId, resolved, identity.author))

    override suspend fun react(commentId: CommentId, emoji: String, on: Boolean): CommentCall<Unit> =
        submit(Change.CommentReact(commentId, emoji, identity.userId.value, on))

    override suspend fun setMuted(threadId: ThreadId, muted: Boolean): CommentCall<Unit> {
        val mutes = threadMutes ?: return CommentCall.Refused("Muting needs an account on a server.")
        val pageId = store.stateView.commentThread(threadId)?.pageId ?: return CommentCall.Refused("This thread is gone.")
        if (!mutes(pageId, threadId, muted)) return CommentCall.Refused("Muting needs a connection to the inbox.")
        this.muted.value = if (muted) this.muted.value + threadId else this.muted.value - threadId
        return CommentCall.Ok(Unit)
    }

    override suspend fun mentionCandidates(pageId: PageId, query: String): List<MentionCandidate> {
        val backend = share ?: return emptyList()
        val people = (backend.people(query) as? ShareCall.Ok)?.value?.people.orEmpty()
        namesLock.withLock { for (person in people) names[person.userId] = person.name }
        val dialog = (backend.shareDialog(pageId.value) as? ShareCall.Ok)?.value
        val membersSee = dialog?.members?.cap?.let { it != NONE } ?: true
        val granted = dialog?.people.orEmpty()
            .filter { it.subject.kind == USER_SUBJECT && it.level != NONE }
            .mapNotNullTo(HashSet()) { it.subject.id }
        return people.map { person ->
            val hasAccess = person.userId in granted || (person.kind == PersonKinds.MEMBER && membersSee)
            MentionCandidate(UserId(person.userId), person.name, person.username, hasAccess)
        }
    }

    override suspend fun shareForMention(pageId: PageId, userId: UserId): CommentCall<Unit> {
        val backend = share ?: return CommentCall.Refused("Pages of this workspace can't be shared.")
        if (accessPolicy()?.canShare(pageId) == false) return CommentCall.Refused(NEEDS_FULL_ACCESS)
        val command = AccessCommandBody(AccessCommandKinds.SET_ENTRY, SubjectRef(USER_SUBJECT, userId.value), pageId = pageId.value, level = VIEW)
        return when (val applied = backend.apply(listOf(command))) {
            is ShareCall.Ok -> CommentCall.Ok(Unit)
            is ShareCall.Refused -> CommentCall.Refused(if (applied.reason == "needsFullAccess") NEEDS_FULL_ACCESS else "The page couldn't be shared (${applied.reason ?: applied.error}).")
            ShareCall.Offline -> CommentCall.Refused("You're offline. Sharing needs a connection.")
            ShareCall.NotFound -> CommentCall.Refused("This page or person is gone.")
            ShareCall.SignedOut -> CommentCall.Refused("You're signed out.")
            is ShareCall.RateLimited -> CommentCall.Refused("Too many changes: try again in ${applied.retryAfterSeconds} seconds.")
        }
    }

    override fun threadLink(pageId: PageId, threadId: ThreadId): String = "$threadLinkBase${pageId.value}?thread=${threadId.value}"

    private suspend fun submit(change: Change): CommentCall<Unit> = when (val result = store.writer.submit(listOf(change))) {
        is SubmitResult.Committed -> CommentCall.Ok(Unit)
        is SubmitResult.Rejected -> CommentCall.Refused(refusalText(result.rejection.reason))
    }

    private fun refusalText(reason: RejectionReason): String = when (reason) {
        RejectionReason.NotFound -> "This comment or its page is gone."
        RejectionReason.Malformed -> "This comment can't be saved (empty, or longer than ${CommentLimits.MAX_BODY} characters)."
        else -> "This comment can't be saved."
    }

    private fun <Value> CommentCall<Unit>.map(value: () -> Value): CommentCall<Value> = when (this) {
        is CommentCall.Ok -> CommentCall.Ok(value())
        is CommentCall.Refused -> this
    }

    private companion object {
        const val NONE = "none"
        const val VIEW = "view"
        const val USER_SUBJECT = "user"
        const val NEEDS_FULL_ACCESS = "Only people with Full access can share this page."
    }
}
