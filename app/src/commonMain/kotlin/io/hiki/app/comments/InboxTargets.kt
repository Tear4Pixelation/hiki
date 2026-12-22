package io.hiki.app.comments

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import io.hiki.app.editor.HEADER_ITEM_COUNT
import io.hiki.app.editor.PageEditorState
import io.hiki.app.inbox.InboxPageTargets
import io.hiki.core.comments.CommentId
import io.hiki.core.comments.ThreadId
import io.hiki.core.model.BlockId
import io.hiki.core.notifications.NotificationTarget
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

/*
 * Opening a page from the Inbox (notifications-api.md, the inbox's `InboxPageTargets`): scroll to the thread, the
 * comment or the mention it names and highlight it for 2 s.
 */

/** Where an Inbox target is on the page. */
sealed interface TargetPlace {
    /** A page thread: the discussion below the title. */
    data object Header : TargetPlace

    /** On or in [blockId] (a placed thread, a mention in page text). */
    data class Block(val blockId: BlockId) : TargetPlace

    /** Resolved or orphaned: shown in the panel. */
    data object Panel : TargetPlace

    /** Nothing of it on this page any more. */
    data object Missing : TargetPlace
}

/**
 * Applies [target] to the page's comments: the thread opens (resolved and orphaned ones in the panel, with its
 * filter), the highlight is set; returns where to scroll.
 */
fun PageComments.applyInboxTarget(target: NotificationTarget): TargetPlace {
    val thread = target.threadId?.let { thread(ThreadId(it)) }
    if (thread != null) {
        highlight = InboxHighlight(threadId = thread.id, commentId = target.commentId?.let(::CommentId))
        return when {
            thread.resolved -> {
                filter = CommentsFilter.Resolved
                TargetPlace.Panel
            }
            thread.placement == ThreadPlacement.Orphaned -> {
                filter = CommentsFilter.Open
                TargetPlace.Panel
            }
            thread.placement == ThreadPlacement.OnPage -> {
                discussionExpanded = true
                TargetPlace.Header
            }
            else -> {
                activate(thread.id)
                TargetPlace.Block(thread.blockOf()!!)
            }
        }
    }
    // A mention in page text: its id is `<blockId>/<replica>@<clock>`.
    val blockId = target.blockId ?: target.mentionId?.substringBefore('/')?.takeIf { it.isNotEmpty() }
    if (blockId != null) {
        highlight = InboxHighlight(blockId = BlockId(blockId))
        return TargetPlace.Block(BlockId(blockId))
    }
    return TargetPlace.Missing
}

/** Follows [InboxPageTargets] while this page shows: scrolls, opens what is needed, highlights for 2 s. */
@Composable
internal fun InboxTargetEffect(editor: PageEditorState, listState: LazyListState, comments: PageComments, lane: CommentsLane) {
    val shell = LocalShellComments.current
    LaunchedEffect(editor, comments) {
        // Not collectLatest: consuming the request sets the flow back to null, which must not cancel the scroll.
        InboxPageTargets.pending.collect { request ->
            if (request == null || request.pageId != comments.pageId.value) return@collect
            // The page's threads must be in first.
            snapshotFlow { comments.loaded }.first { it }
            InboxPageTargets.consume(request)
            when (val place = comments.applyInboxTarget(request.target)) {
                TargetPlace.Header -> listState.animateScrollToItem(0)
                is TargetPlace.Block -> {
                    val index = editor.indexOf(place.blockId)
                    if (index >= 0) listState.animateScrollToItem(index + HEADER_ITEM_COUNT)
                    if (lane == CommentsLane.Pills && request.target.threadId != null) comments.sheet = CommentsSheet.Block(place.blockId)
                }
                TargetPlace.Panel -> if (lane == CommentsLane.Pills) comments.sheet = CommentsSheet.All else shell?.panelOpen = true
                TargetPlace.Missing -> Unit
            }
            val shown = comments.highlight
            delay(InboxHighlight.MILLIS)
            if (comments.highlight == shown) comments.highlight = null
        }
    }
}
