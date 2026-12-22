package io.hiki.app.move

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import io.hiki.app.accounts.HikiAccountBackend
import io.hiki.app.data.HikiSession
import io.hiki.app.sidebar.PageId
import io.hiki.app.sidebar.PageTreeEdits
import io.hiki.core.properties.PageValueTree
import io.hiki.core.properties.isTagsPath
import io.hiki.core.properties.tagsOf
import io.hiki.storage.SqliteHikiStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/*
 * The app's wiring of [HttpMoveBackend] (hiki/docs/move-api.md): one per open hosted workspace, with the open session's
 * tags, its outbox flush before a preview, and "open this page in that workspace" (switch, then open the page once the
 * target's replica has it).
 */

/** How long Open waits for a moved page to arrive in the target's replica before giving up (the workspace stays open). */
private const val OPEN_WAIT_MILLIS = 30_000L

/** How long a preview waits for the outbox to reach the server (then it previews anyway: the server answers `moveChanged` if needed). */
private const val FLUSH_WAIT_MILLIS = 5_000L

/** The `n:tags` of the session's pages by page id, from the local replica (the source list's Tags filter). */
suspend fun HikiSession.localPageTags(): Map<String, List<String>> {
    val sqlite = store as? SqliteHikiStore ?: return emptyMap()
    return sqlite.loadAllValues()
        .filter { !it.deleted && isTagsPath(it.path) }
        .groupBy { it.pageId }
        .mapNotNull { (pageId, rows) -> tagsOf(PageValueTree(pageId, rows)).takeIf { it.isNotEmpty() }?.let { pageId.value to it } }
        .toMap()
}

/** Writes the session's pending edits and pushes its outbox, so the server previews the device's latest state. */
suspend fun HikiSession.flushBeforeMove() {
    flush(FLUSH_WAIT_MILLIS)
    if (sync.isLocalOnly) return
    sync.syncNow()
    withTimeoutOrNull(FLUSH_WAIT_MILLIS) { sync.details.first { it.pendingChanges == 0 } }
}

/** A page to open once its workspace is the open one (the snackbar's Open, link forwarding). */
data class PendingPageOpen(val workspaceId: String, val pageId: String)

/**
 * The open hosted workspace's [MoveBackend], or null (no account, a server without accounts, a local-only workspace).
 * [accountKey] and [workspaceId] are the open workspace's; [session] is the open session (read when called).
 * [pendingOpen] receives the page Open asks for; [OpenPendingPage] opens it.
 */
@Composable
fun rememberHostedMoveBackend(
    backend: io.hiki.app.accounts.AccountBackend?,
    accountKey: String?,
    workspaceId: String?,
    session: State<HikiSession?>,
    pendingOpen: androidx.compose.runtime.MutableState<PendingPageOpen?>,
): MoveBackend? {
    val moveBackend by produceState<MoveBackend?>(null, backend, accountKey, workspaceId) {
        val hosted = backend as? HikiAccountBackend
        value = if (hosted == null || accountKey == null || workspaceId == null) {
            null
        } else {
            hosted.moveBackend(
                accountKey,
                workspaceId,
                localTags = { session.value?.localPageTags().orEmpty() },
                beforeMove = { session.value?.flushBeforeMove() },
                open = { targetWorkspaceId, pageId ->
                    pendingOpen.value = PendingPageOpen(targetWorkspaceId, pageId)
                    if (targetWorkspaceId != workspaceId) hosted.openWorkspace(accountKey, targetWorkspaceId)
                },
            )
        }
    }
    return moveBackend
}

/** Opens [pendingOpen]'s page once [openWorkspaceId] is its workspace and [session]'s replica has the page. */
@Composable
fun OpenPendingPage(pendingOpen: androidx.compose.runtime.MutableState<PendingPageOpen?>, openWorkspaceId: String?, session: HikiSession?) {
    val pending = pendingOpen.value
    LaunchedEffect(pending, openWorkspaceId, session) {
        if (pending == null || session == null || pending.workspaceId != openWorkspaceId) return@LaunchedEffect
        val pageId = PageId(pending.pageId)
        val arrived = withTimeoutOrNull(OPEN_WAIT_MILLIS) { session.pageTree.tree.first { PageTreeEdits.find(it, pageId) != null } }
        if (pendingOpen.value == pending) pendingOpen.value = null
        if (arrived != null) session.controller.open(pageId)
    }
}

/** A holder for [PendingPageOpen], remembered by the caller. */
@Composable
fun rememberPendingPageOpen(): androidx.compose.runtime.MutableState<PendingPageOpen?> = remember { mutableStateOf(null) }
