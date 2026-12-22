package io.hiki.app.comments

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.hiki.core.comments.CommentId
import io.hiki.core.comments.ThreadId
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/** The panel's filter (§3): open threads, or resolved ones with Reopen. */
enum class CommentsFilter { Open, Resolved }

/** A thread being started: what it is about and the quote shown above the field. */
data class CommentDraft(val target: CommentTarget, val quote: String?)

/** The phone's bottom sheet (§2 "Phone"): one block's threads, all threads, or a new comment. */
sealed interface CommentsSheet {
    data class Block(val blockId: BlockId) : CommentsSheet

    data object All : CommentsSheet

    data object Draft : CommentsSheet
}

/** "Share this page with Tom?" (§6): the person picked without access, and what happens after the choice. */
class MentionShareRequest(val candidate: MentionCandidate, val pageTitle: String, val canShare: Boolean, val onDecided: (shared: Boolean) -> Unit)

/** What a comment action tells the user (a snackbar), with Undo where there is one. */
fun interface CommentsMessages {
    fun show(message: String, actionLabel: String?, onAction: () -> Unit)
}

/**
 * The comments of one open page as the UI shows them (hiki/docs/comments.md §2, §3): the threads and the caller's
 * rights from the [repository], which thread is open, the drafts, the panel's filter, the popover and the phone sheet.
 * Every write goes through the repository; refusals and Undo go to [messages]. Snapshot state: composables read it.
 */
@Stable
class PageComments(
    val pageId: PageId,
    private val repository: CommentsRepository,
    private val scope: CoroutineScope,
    private val messages: CommentsMessages,
    private val copyText: (String) -> Unit,
    /** The page's title for the share-or-remove dialog. */
    private val pageTitle: () -> String,
) {
    var threads: List<CommentThread> by mutableStateOf(emptyList())
        private set
    var rights: CommentRights? by mutableStateOf(null)
        private set

    /** The page's threads have come in at least once. */
    var loaded: Boolean by mutableStateOf(false)
        private set

    val canComment: Boolean get() = rights?.canComment == true

    /** The open thread: elevated in the margin, tinted strongly on the page. */
    var activeThreadId: ThreadId? by mutableStateOf(null)
    var draft: CommentDraft? by mutableStateOf(null)
        private set
    val draftField = TextFieldState()
    private val replyFields = HashMap<ThreadId, TextFieldState>()
    var editingCommentId: CommentId? by mutableStateOf(null)
        private set
    val editField = TextFieldState()

    var filter: CommentsFilter by mutableStateOf(CommentsFilter.Open)

    /** Badges: the block whose popover is open. */
    var popoverBlock: BlockId? by mutableStateOf(null)
    var sheet: CommentsSheet? by mutableStateOf(null)
    var discussionExpanded: Boolean by mutableStateOf(false)

    var mentionShare: MentionShareRequest? by mutableStateOf(null)
        private set

    /**
     * What an Inbox item opened (notifications-api.md: scroll to it and highlight it for 2 s): a thread, one comment
     * of it, or a block with a mention of you. Cleared after [InboxHighlight.MILLIS].
     */
    var highlight: InboxHighlight? by mutableStateOf(null)

    /** The current raw text of a block of the page (set by the editor), for quotes and live ranges. */
    var blockText: (BlockId) -> String? = { null }

    /** The pages comments link to and show (set by the shell); embedded comments use their host page's. */
    var ownLinkPages: CommentLinkPages? by mutableStateOf(null)

    /** The pages a comment can link to, with the titles this viewer may see. */
    val linkPages: CommentLinkPages get() = ownLinkPages ?: host?.linkPages ?: CommentLinkPages.NONE

    /** Bumped when the draft or a reply field should take focus. */
    var focusRequest: Int by mutableStateOf(0)
        private set

    /** Follows the repository while the page shows. */
    suspend fun collect() = kotlinx.coroutines.coroutineScope {
        launch { repository.rights(pageId).collectLatest { rights = it } }
        repository.threads(pageId).collectLatest { latest ->
            threads = latest
            loaded = true
            if (activeThreadId != null && latest.none { it.id == activeThreadId && !it.resolved }) activeThreadId = null
        }
    }

    // region What shows where

    val openThreads: List<CommentThread> get() = threads.filter { !it.resolved }
    val resolvedThreads: List<CommentThread> get() = threads.filter { it.resolved }.sortedByDescending { it.resolvedAt }
    val pageThreads: List<CommentThread> get() = openThreads.filter { it.placement == ThreadPlacement.OnPage }.sortedBy { it.createdAt }

    /** Open threads on blocks and text (the margin, badges, pills, highlights). */
    val placedThreads: List<CommentThread> get() = openThreads.filter { it.blockOf() != null }

    /** Open threads whose block is gone: the panel's "Not on the page". */
    val orphanedThreads: List<CommentThread> get() = openThreads.filter { it.placement == ThreadPlacement.Orphaned }

    fun threadsOn(blockId: BlockId): List<CommentThread> = placedThreads.filter { it.blockOf() == blockId }

    fun thread(threadId: ThreadId): CommentThread? = threads.firstOrNull { it.id == threadId }

    fun replyField(threadId: ThreadId): TextFieldState = replyFields.getOrPut(threadId) { TextFieldState() }

    /** The panel's Open list: page threads and placed ones, newest activity first (Notion). */
    val panelOpenThreads: List<CommentThread> get() = openThreads.filter { it.placement != ThreadPlacement.Orphaned }.sortedByDescending { it.lastActivity }

    // endregion

    // region Starting a thread

    /** Starts a thread on [target] (§2): the draft card opens with its field focused. */
    fun start(target: CommentTarget, quote: String? = null) {
        if (!canComment) return
        quietOthers()
        if (target == CommentTarget.Page) {
            // The title's 💬 opens the discussion; with page threads the composer is the existing one.
            discussionExpanded = true
        }
        draft = CommentDraft(target, quote)
        activeThreadId = null
        popoverBlock = (target as? CommentTarget.Block)?.blockId ?: (target as? CommentTarget.Text)?.blockId
        focusRequest++
    }

    fun cancelDraft() {
        draft = null
        draftField.clearText()
        if (sheet == CommentsSheet.Draft) sheet = null
    }

    fun postDraft() {
        val current = draft ?: return
        val body = draftField.text.toString().trim()
        if (body.isEmpty()) return
        scope.launch {
            when (val result = repository.createThread(pageId, current.target, body)) {
                is CommentCall.Ok -> {
                    draft = null
                    draftField.clearText()
                    activeThreadId = result.value.takeIf { current.target != CommentTarget.Page }
                    if (sheet == CommentsSheet.Draft) sheet = (current.target as? CommentTarget.Block)?.let { CommentsSheet.Block(it.blockId) } ?: (current.target as? CommentTarget.Text)?.let { CommentsSheet.Block(it.blockId) }
                }
                is CommentCall.Refused -> messages.show(result.message, null) {}
            }
        }
    }

    // endregion

    // region Thread actions

    fun activate(threadId: ThreadId?) {
        if (threadId != null) quietOthers()
        activeThreadId = threadId
        if (threadId != null) draft = null
    }

    fun reply(threadId: ThreadId) {
        val field = replyField(threadId)
        val body = field.text.toString().trim()
        if (body.isEmpty()) return
        scope.launch {
            when (val result = repository.reply(threadId, body)) {
                is CommentCall.Ok -> field.clearText()
                is CommentCall.Refused -> messages.show(result.message, null) {}
            }
        }
    }

    fun cancelReply(threadId: ThreadId) {
        replyField(threadId).clearText()
        if (activeThreadId == threadId) activeThreadId = null
    }

    fun setResolved(threadId: ThreadId, resolved: Boolean) {
        scope.launch {
            when (val result = repository.setResolved(threadId, resolved)) {
                is CommentCall.Ok -> {
                    if (resolved && activeThreadId == threadId) activeThreadId = null
                    messages.show(if (resolved) "Thread resolved" else "Thread reopened", "Undo") {
                        scope.launch { repository.setResolved(threadId, !resolved) }
                    }
                }
                is CommentCall.Refused -> messages.show(result.message, null) {}
            }
        }
    }

    fun startEdit(comment: Comment) {
        editingCommentId = comment.id
        editField.setTextAndPlaceCursorAtEnd(comment.body)
        focusRequest++
    }

    fun cancelEdit() {
        editingCommentId = null
    }

    fun saveEdit() {
        val commentId = editingCommentId ?: return
        val body = editField.text.toString().trim()
        if (body.isEmpty()) return
        scope.launch {
            when (val result = repository.edit(commentId, body)) {
                is CommentCall.Ok -> editingCommentId = null
                is CommentCall.Refused -> messages.show(result.message, null) {}
            }
        }
    }

    /** Delete (own) or Delete comment (Full access, resolved thread); the snackbar offers Undo (§3). */
    fun delete(thread: CommentThread, comment: Comment) {
        val first = thread.comments.firstOrNull()?.id == comment.id
        val othersReplied = thread.comments.drop(1).any { it.author.id != comment.author.id }
        scope.launch {
            when (val result = repository.delete(comment.id)) {
                is CommentCall.Ok -> {
                    val message = when {
                        first && !othersReplied -> "Thread deleted"
                        first -> "Comment deleted. The replies stay."
                        else -> "Comment deleted"
                    }
                    messages.show(message, "Undo") { scope.launch { repository.restore(comment.id) } }
                }
                is CommentCall.Refused -> messages.show(result.message, null) {}
            }
        }
    }

    /** Delete thread (Full access, resolved; §5). */
    fun deleteThread(thread: CommentThread) {
        scope.launch {
            when (val result = repository.deleteThread(thread.id)) {
                is CommentCall.Ok -> {
                    if (activeThreadId == thread.id) activeThreadId = null
                    val first = thread.comments.firstOrNull()
                    messages.show("Thread deleted", if (first != null) "Undo" else null) {
                        if (first != null) scope.launch { repository.restore(first.id) }
                    }
                }
                is CommentCall.Refused -> messages.show(result.message, null) {}
            }
        }
    }

    fun react(comment: Comment, emoji: String) {
        val on = comment.reactions.none { it.emoji == emoji && it.mine }
        scope.launch {
            val result = repository.react(comment.id, emoji, on)
            if (result is CommentCall.Refused) messages.show(result.message, null) {}
        }
    }

    fun setMuted(thread: CommentThread, muted: Boolean) {
        scope.launch {
            when (val result = repository.setMuted(thread.id, muted)) {
                is CommentCall.Ok -> messages.show(
                    if (muted) "Replies in this thread won’t reach your Inbox. Mentions still do." else "Replies in this thread reach your Inbox again",
                    null,
                ) {}
                is CommentCall.Refused -> messages.show(result.message, null) {}
            }
        }
    }

    fun copyLink(thread: CommentThread) {
        copyText(repository.threadLink(pageId, thread.id))
        messages.show("Link to the comment copied", null) {}
    }

    // endregion

    // region Threads on embedded blocks (docs/embeds.md §6.1)

    /** The page's title (the share-or-remove dialog; the panel's "In embedded blocks · *Title*"). */
    val title: String get() = pageTitle()

    /** The page whose embed shows this page's blocks (these are its embedded comments), or null. */
    var host: PageComments? = null
        private set

    private val embeddedComments = mutableStateMapOf<PageId, PageComments>()
    private val embeddedUsers = HashMap<PageId, Int>()
    private val embeddedJobs = HashMap<PageId, Job>()

    /**
     * The embeds on this page that show a source's blocks now (registered by each embed while shown): the comment layer
     * draws their threads at those blocks and the panel lists them under "In embedded blocks".
     */
    val embedViews = mutableStateListOf<EmbedCommentsView>()

    /**
     * The comments of source page [sourcePageId] shown in an embed on this page: its threads, written to it with the
     * viewer's access on it (rows of the source page, comments.md §7). One per source, shared by its embeds; release
     * it with [releaseEmbedded].
     */
    fun acquireEmbedded(sourcePageId: PageId, sourceTitle: () -> String): PageComments {
        embeddedUsers[sourcePageId] = (embeddedUsers[sourcePageId] ?: 0) + 1
        embeddedComments[sourcePageId]?.let { return it }
        val source = PageComments(sourcePageId, repository, scope, messages, copyText, sourceTitle)
        source.host = this
        embeddedComments[sourcePageId] = source
        embeddedJobs[sourcePageId] = scope.launch { source.collect() }
        return source
    }

    fun releaseEmbedded(sourcePageId: PageId) {
        val users = (embeddedUsers[sourcePageId] ?: return) - 1
        if (users > 0) {
            embeddedUsers[sourcePageId] = users
            return
        }
        embeddedUsers.remove(sourcePageId)
        embeddedJobs.remove(sourcePageId)?.cancel()
        embeddedComments.remove(sourcePageId)
    }

    /** The comments of an embedded source page shown on this page now, or null. Read in composition. */
    fun embeddedFor(sourcePageId: PageId): PageComments? = embeddedComments[sourcePageId]

    /** Every source page's comments shown on this page now. */
    val embedded: Collection<PageComments> get() = embeddedComments.values

    /**
     * The open threads of [source] (one of [embedded]) on blocks its embeds show here now: the margin, the badges and the
     * panel's group. Threads on the source's other blocks stay on the source page.
     */
    fun shownEmbeddedThreads(source: PageComments, resolved: Boolean = false): List<CommentThread> {
        val shown = embedViews.filter { it.comments === source }.flatMapTo(HashSet()) { it.blockIds }
        val threads = if (resolved) source.resolvedThreads else source.placedThreads
        return threads.filter { thread -> thread.blockOf() in shown }
    }

    /** One open thread or draft at a time across this page and its embedded sources: the others close theirs. */
    private fun quietOthers() {
        val root = host ?: this
        for (other in listOf(root) + root.embedded) {
            if (other === this) continue
            other.activeThreadId = null
            other.popoverBlock = null
            if (other.draft != null) other.cancelDraft()
        }
    }

    // endregion

    // region What the caller may do (§5)

    fun isOwn(comment: Comment): Boolean = rights?.me?.value == comment.author.id

    /**
     * Full access on someone else's comment: Delete thread (first comment) or Delete comment, enabled only once the
     * thread is resolved; null when the item is not offered at all.
     */
    fun othersDeleteEnabled(thread: CommentThread, comment: Comment): Boolean? {
        if (isOwn(comment) || rights?.fullAccess != true || comment.deleted) return null
        return thread.resolved
    }

    // endregion

    // region @mentions

    suspend fun mentionCandidates(query: String): List<MentionCandidate> = MentionSyntax.sorted(repository.mentionCandidates(pageId, query))

    /**
     * A person picked in an @ menu: with access, [insert] runs at once; without, the share-or-remove dialog opens and
     * Share and mention grants View first (online only), then [insert]s; Remove mention runs [remove].
     */
    fun pickMention(candidate: MentionCandidate, insert: (MentionCandidate) -> Unit, remove: () -> Unit) {
        if (candidate.hasAccess) {
            insert(candidate)
            return
        }
        mentionShare = MentionShareRequest(candidate, pageTitle(), canShare = rights?.fullAccess == true) { shared ->
            mentionShare = null
            if (!shared) {
                remove()
                return@MentionShareRequest
            }
            scope.launch {
                when (val result = repository.shareForMention(pageId, candidate.userId)) {
                    is CommentCall.Ok -> {
                        insert(candidate)
                        messages.show("Shared with ${candidate.displayName} (Can view) and mentioned", null) {}
                    }
                    is CommentCall.Refused -> {
                        remove()
                        messages.show(result.message, null) {}
                    }
                }
            }
        }
    }

    // endregion
}

/**
 * One embed on a page while it shows a source's blocks (docs/embeds.md §6.1): the source's [editor] and [comments],
 * where its blocks are laid out ([geometry]) and which of them it shows ([blockIds]). [hostBlockId]: the embed block.
 */
@Stable
class EmbedCommentsView internal constructor(
    val hostBlockId: BlockId,
    val editor: io.hiki.app.editor.PageEditorState,
    internal val geometry: io.hiki.app.editor.EditorGeometry,
    val comments: PageComments,
) {
    var blockIds: Set<BlockId> by mutableStateOf(emptySet())
}

/** What the Inbox asked to show: a thread (and one of its comments) or a block (a mention in page text). */
data class InboxHighlight(val threadId: ThreadId? = null, val commentId: CommentId? = null, val blockId: BlockId? = null) {
    companion object {
        const val MILLIS = 2_000L
    }
}

/** The block a placed thread is on, or null (page threads, orphaned ones). */
fun CommentThread.blockOf(): BlockId? = when (val where = placement) {
    is ThreadPlacement.OnBlock -> where.blockId
    is ThreadPlacement.OnText -> where.blockId
    is ThreadPlacement.TextDeleted -> where.blockId
    ThreadPlacement.OnPage, ThreadPlacement.Orphaned -> null
}

/** The shell's side of comments: the panel, and the open page's comments for the top bar's button. */
@Stable
class ShellComments {
    var panelOpen: Boolean by mutableStateOf(false)

    /** The open page's comments, registered by the page while it shows. */
    var current: PageComments? by mutableStateOf(null)
}

val LocalShellComments = androidx.compose.runtime.staticCompositionLocalOf<ShellComments?> { null }
