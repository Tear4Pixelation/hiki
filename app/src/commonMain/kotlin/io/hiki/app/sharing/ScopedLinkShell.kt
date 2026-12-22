package io.hiki.app.sharing

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.unit.Dp
import io.hiki.app.sidebar.CollapsedWorkspaceIcon
import io.hiki.app.sidebar.SidebarIdentity
import io.hiki.app.sync.SessionSync
import io.hiki.app.sync.SyncIndicator
import kotlinx.coroutines.launch

/**
 * The rail's identity parts in **scoped mode** (ui-share.md §4, A25 step 5): the web app opened through a share link.
 *
 * - header: the workspace's avatar and name, **not a button** (no switcher);
 * - footer: "Visitor" / "Lukas (visitor)", "Not signed in", **Sign in** ([onSignIn]: the server's sign-in, which
 *   continues to the same link and keeps it);
 * - under the top bar: "Not connected. Changes will be lost if you close this tab." with **Retry** while the server
 *   can't be reached (anonymous holders have no offline copy, A25 (46));
 * - the name prompt for an anonymous Can edit holder once their first change is queued (G-SH4, [onName] sends it);
 * - "This link no longer works" over everything once the server ended the session (revoked, expired, a new password),
 *   with **Export my changes** while the in-memory outbox holds some ([onExport] gets the Markdown).
 */
class ScopedSidebarIdentity(
    private val link: ScopedLinkSession,
    private val sync: SessionSync?,
    private val onSignIn: () -> Unit,
    private val onName: suspend (String) -> Unit,
    private val onExport: (String) -> Unit,
) : SidebarIdentity {
    /** §4: the link's tree only, under "Shared with you"; no Trash, no New page. */
    override val pagesSectionTitle: String get() = "Shared with you"
    override val showsWorkspaceActions: Boolean get() = false

    @Composable
    override fun WorkspaceButton(railContentWidth: Dp, modifier: Modifier) {
        ScopedRailHeader(link.session.workspaceName, modifier)
    }

    @Composable
    override fun CollapsedWorkspaceButton(modifier: Modifier) {
        CollapsedWorkspaceIcon(name = link.session.workspaceName, image = null, onClick = null, modifier = modifier)
    }

    @Composable
    override fun UserRow(modifier: Modifier) {
        if (link.anonymous) ScopedRailFooter(link, onSignIn, modifier) else Box(modifier)
    }

    @Composable
    override fun CollapsedUserButton(modifier: Modifier) = Box(modifier)

    @Composable
    override fun ColumnScope.ContentBanner(horizontalPadding: Dp) {
        val details = sync?.details?.collectAsState()?.value
        val offline = details?.indicator == SyncIndicator.Offline
        LaunchedEffect(offline) { link.connected = !offline }
        if (offline && !link.revoked) NotConnectedBanner(onRetry = { sync?.syncNow() }, horizontalPadding = horizontalPadding)
    }

    @Composable
    override fun Overlays() {
        val details = sync?.details?.collectAsState()?.value
        val scope = rememberCoroutineScope()
        // The server ended the session (401 sessionRevoked, or the socket's revocation): sync stops with a sign-in problem.
        // In the scoped view any stop is the link session ending (revoked, expired, a new password, another link's
        // session in this browser): nothing to sign in to here.
        val ended = details?.indicator == SyncIndicator.Problem
        LaunchedEffect(ended) { if (ended) link.revoked = true }
        if (link.revoked) {
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
                LinkRevokedPane(unsaved = (details?.pendingChanges ?: 0) + (details?.unsavedChanges ?: 0)) {
                    scope.launch { sync?.localChanges?.markdown()?.let(onExport) }
                }
            }
            return
        }
        // Open question 7, decided: ask on the first edit (here: once the first change is queued), never for view links.
        val pending = (details?.pendingChanges ?: 0) > 0
        if (pending && link.asksNameBeforeEdit()) {
            NamePromptDialog(
                onStay = { link.namePromptAnswered = true },
                onContinue = { name ->
                    link.namePromptAnswered = true
                    link.displayName = name
                    scope.launch { onName(name) }
                },
            )
        }
    }
}

/** Copies [text] with the platform clipboard (the scoped app's Export my changes). */
@Composable
fun rememberClipboardWriter(): (String) -> Unit {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    return { text -> scope.launch { io.hiki.app.platform.writeClipboardText(clipboard, text) } }
}
