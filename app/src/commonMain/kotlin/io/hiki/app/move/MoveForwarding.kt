package io.hiki.app.move

import androidx.compose.runtime.staticCompositionLocalOf

/*
 * Link forwarding (hiki/docs/move-across-workspaces.md §3.3, D8): Ctrl/Cmd+click on a link whose page isn't in the open
 * workspace asks [MoveBackend.locate]. If the caller can open it in another workspace, the snackbar offers
 * "Open in <workspace>"; otherwise it says the page isn't available (hidden and missing read the same, A23). The link's
 * label stays the author's text: titles of other workspaces never enter this replica.
 */

/** The app's [MoveBackend]; null: no cross-workspace moves (the dialog offers this workspace only, no Agents switch). */
val LocalMoveBackend = staticCompositionLocalOf<MoveBackend?> { null }

/** The editor's handler for a Ctrl/Cmd+click on a link to a page that isn't here (its id); null: such clicks do nothing. */
val LocalUnavailableLinkHandler = staticCompositionLocalOf<((String) -> Unit)?> { null }

/** The snackbar of a forwarded link: its message and action ("Open in Ontic Labs"), or only a message when not found. */
data class ForwardSnackbar(val message: String, val actionLabel: String?)

object MoveForwarding {
    fun snackbar(location: PageLocation?): ForwardSnackbar =
        if (location == null) {
            ForwardSnackbar("This page isn’t available", null)
        } else {
            ForwardSnackbar("This page isn’t in this workspace", "Open in ${location.workspaceName}")
        }
}
