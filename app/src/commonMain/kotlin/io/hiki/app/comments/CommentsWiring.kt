package io.hiki.app.comments

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import io.hiki.app.data.HikiSession
import io.hiki.app.sharing.HostedShellSharing
import io.hiki.app.sharing.ShellSharing
import io.hiki.core.access.UserId

/**
 * The open workspace's comments for [LocalCommentsRepository] (docs/comments.md): one [StoreCommentsRepository] per
 * session over its local store, commenting as the signed-in person of [sharing]'s account (a hosted workspace) or as
 * the local owner (a local-only workspace, no share API). Provide it around the app shell:
 * ```
 * CompositionLocalProvider(LocalCommentsRepository provides rememberCommentsRepository(session, sharing)) { AppShell(…) }
 * ```
 */
@Composable
fun rememberCommentsRepository(session: HikiSession, sharing: ShellSharing?): CommentsRepository {
    // "Mute replies" goes to the account's inbox (notifications-api.md §6), when there is one.
    val inbox = io.hiki.app.inbox.LocalInbox.current
    // Authors' names from the workspace's members list (guest-accounts.md §8), as the image blocks get theirs.
    val members = io.hiki.app.images.LocalMemberNames.current
    return remember(session, sharing, inbox, members) {
        commentsRepositoryOf(
            session, sharing, inbox?.let { controller -> { pageId, threadId, muted -> controller.setThreadMuted(pageId.value, threadId.value, muted) } },
            memberNames = members::nameOf,
        )
    }
}

/** [rememberCommentsRepository] outside composition (tests, other shells). */
fun commentsRepositoryOf(
    session: HikiSession,
    sharing: ShellSharing?,
    threadMutes: (suspend (io.hiki.core.model.PageId, io.hiki.core.comments.ThreadId, Boolean) -> Boolean)? = null,
    memberNames: (suspend (String) -> String?)? = null,
): CommentsRepository {
    val hosted = sharing as? HostedShellSharing
    val account = hosted?.accountBackend?.registry?.locate(hosted.accountKey)?.slot?.account
    val identity = account?.let { CommentIdentity(UserId(it.userId), it.displayName) } ?: CommentIdentity.LOCAL
    return StoreCommentsRepository(
        store = session.store,
        identity = identity,
        accessPolicy = { session.sync.accessPolicy() },
        share = sharing?.backend,
        threadMutes = threadMutes.takeIf { hosted != null },
        memberNames = memberNames.takeIf { hosted != null },
    )
}
