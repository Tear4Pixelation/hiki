@file:OptIn(ExperimentalWasmJsInterop::class)

package io.hiki.app

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import io.hiki.app.data.BrowserLocalStorage
import io.hiki.app.data.HikiSession
import io.hiki.app.settings.DevicePreferences
import io.hiki.app.sharing.HttpLinkSessionBackend
import io.hiki.app.sharing.HttpTemplateLinkBackend
import io.hiki.app.sharing.ScopedLinkSession
import io.hiki.app.sharing.ScopedSidebarIdentity
import io.hiki.app.sharing.ShareCall
import io.hiki.app.sharing.TemplateImportScreen
import io.hiki.app.sharing.TemplateImportState
import io.hiki.app.theme.HikiTheme
import io.hiki.core.accounts.LinkTargetKinds
import io.hiki.app.sharing.rememberClipboardWriter
import io.hiki.app.shell.ShellShortcuts
import io.hiki.app.sync.SyncTarget
import io.hiki.storage.SyncCredentials
import io.hiki.storage.accounts.AccountHttpApi
import io.hiki.storage.openWebStore

/*
 * The scoped link view's web start (ui-share.md §4, docs/accounts.md A25 step 5; M8.5). The server answers `/s/<token>`
 * with a link session and a redirect to `/s/l/<linkId>`, so the token never reaches this page. Here the app asks
 * `GET /api/v1/link-session` who this tab is:
 *
 * - an **anonymous holder** (`kind = link`): an **in-memory** replica (no OPFS file, nothing kept on the device, A25
 *   (46)) that syncs the link's pages with the browser's link cookie, every request and the socket pinned to
 *   `l:<linkId>` (`Hiki-Expect-User`, so a cookie that changed link stops this tab instead of mixing two links), the
 *   scoped rail ([ScopedSidebarIdentity]), the prompt before leaving while changes aren't on the server;
 * - a **signed-in holder** (`kind = user`): the normal app, where the link is in their workspaces (A25 (45));
 * - anything else: "This link no longer works".
 */

/** The address's path (`/s/l/<linkId>`). */
internal fun currentPathname(): String = js("window.location.pathname")

private fun currentOriginForLink(): String = js("window.location.origin")

private fun replaceLocation(path: String): Unit = js("window.location.replace(path)")

private fun encodeForQuery(text: String): String = js("encodeURIComponent(text)")

/** The scoped app for the link [linkId] (the `/s/l/<linkId>` page). */
@Composable
internal fun ScopedLinkWebApp(linkId: String) {
    val uiScope = rememberCoroutineScope()
    val localStorage = remember { BrowserLocalStorage() }
    val preferences = remember { DevicePreferences(BrowserLocalStorage()) }
    val shortcuts = remember { ShellShortcuts().apply { useBrowserNavigationHistory() } }
    val exportChanges = rememberClipboardWriter()
    var sessionState by remember { mutableStateOf<SessionState>(SessionState.Opening) }
    var identity by remember { mutableStateOf<ScopedSidebarIdentity?>(null) }
    // A26: a template link's holder (always signed in) imports it; the link opens no workspace.
    var templateImport by remember { mutableStateOf<TemplateImportState?>(null) }
    LaunchedEffect(linkId) {
        val origin = currentOriginForLink()
        // Who is this tab? (No user pinned yet: a signed-in holder's cookie answers as that user.)
        val answer = HttpLinkSessionBackend(AccountHttpApi(origin, SyncCredentials.BrowserSession()), linkId).linkSession()
        val link = (answer as? ShareCall.Ok)?.value
        if (link == null) {
            sessionState = SessionState.Failed(
                title = "This link no longer works",
                message = "Whoever shared it stopped sharing it, or it expired. Ask them for a new link.",
            )
            return@LaunchedEffect
        }
        if (link.target.kind == LinkTargetKinds.TYPE_TEMPLATE) {
            val api = AccountHttpApi(origin, SyncCredentials.BrowserSession())
            templateImport = TemplateImportState(HttpTemplateLinkBackend(api, linkId), uiScope).also { it.load() }
            return@LaunchedEffect
        }
        if (link.kind != "link") {
            // A signed-in holder: the link is one of their workspaces now; the normal app opens it.
            replaceLocation("/")
            return@LaunchedEffect
        }
        val pinned = SyncCredentials.BrowserSession(expectedUserId = "l:$linkId")
        val linkBackend = HttpLinkSessionBackend(AccountHttpApi(origin, pinned), linkId)
        val scoped = ScopedLinkSession(link)
        sessionState = openSessionState {
            val store = openWebStore("link-$linkId.db", inMemory = true)
            HikiSession.open(store, localStorage, uiScope, syncTarget = SyncTarget(origin, pinned, signInUrl = null, workspaceId = link.workspaceId))
        }
        val session = (sessionState as? SessionState.Ready)?.session
        identity = ScopedSidebarIdentity(
            link = scoped,
            sync = session?.sync,
            // Signing in continues to the same link and keeps it (A25 (45)): the server keeps it for the user then.
            onSignIn = { replaceLocation("/login?next=" + encodeForQuery("/s/l/$linkId")) },
            onName = { name -> linkBackend.setDisplayName(name) },
            onExport = exportChanges,
        )
        // Closing the tab while changes aren't on the server asks first (they live in memory only).
        promptBeforeUnloadWhile { ((sessionState as? SessionState.Ready)?.session?.sync?.details?.value?.pendingChanges ?: 0) > 0 }
    }
    val importing = templateImport
    if (importing != null) {
        val themeMode by preferences.theme.collectAsState()
        val systemDark = isSystemInDarkTheme()
        val darkTheme = when (themeMode) {
            io.hiki.app.settings.ThemeMode.System -> systemDark
            io.hiki.app.settings.ThemeMode.Light -> false
            io.hiki.app.settings.ThemeMode.Dark -> true
        }
        HikiTheme(darkTheme = darkTheme, fontTheme = preferences.fontTheme.collectAsState().value) {
            TemplateImportScreen(importing, onClose = { replaceLocation("/") })
        }
        return
    }
    HikiApp(sessionState, shortcuts, preferences = preferences, sidebarIdentity = identity)
}
