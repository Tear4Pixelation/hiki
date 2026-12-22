package io.hiki.app.update

import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalUriHandler
import io.hiki.app.platform.writeClipboardText
import io.hiki.app.sync.SyncDetails
import io.hiki.storage.accounts.AccountHttpApi
import io.hiki.storage.accounts.valueOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/** Lets the Sync stopped details open the too-old dialog again after Later (docs/update-flow.md §4.4). */
class UpdateFlowController {
    internal var reopenCount by mutableIntStateOf(0)
        private set

    fun reopen() {
        UpdateSessionMemory.tooOldDialogDismissed = false
        reopenCount++
    }
}

/** The text of the toast for a downloaded web build (docs/update-flow.md §4.2). */
const val NEW_VERSION_READY_MESSAGE = "A new version of Hiki is ready"

/**
 * The update flow of a running shell (docs/update-flow.md §4.2, §4.4):
 * - web: "A new version of Hiki is ready · Reload" once a new build waits (ignored: hiki-loader.js switches when the
 *   tab is next hidden);
 * - sync stopped over versions: the too-old dialog with the server's release (from `/api/v1/health`), once per session
 *   unless reopened from the sync details; on the web it starts updating at once and shows the progress.
 */
@Composable
fun UpdateFlow(
    details: SyncDetails?,
    controller: UpdateFlowController,
    snackbarHostState: SnackbarHostState,
    /** The admin panel for a server admin ("Open admin panel" when the server is too old); null for everyone else. */
    adminPanelUrl: String?,
) {
    val updater = LocalAppUpdater.current
    val uriHandler = LocalUriHandler.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val webUpdate by (updater?.webBuildUpdate ?: remember { MutableStateFlow<WebBuildUpdate>(WebBuildUpdate.Idle) }).collectAsState()
    val need = details?.updateNeed

    LaunchedEffect(webUpdate == WebBuildUpdate.Ready, need) {
        if (webUpdate != WebBuildUpdate.Ready || need != null || UpdateSessionMemory.webUpdateStarted || UpdateSessionMemory.readyToastShown) return@LaunchedEffect
        UpdateSessionMemory.readyToastShown = true
        val result = snackbarHostState.showSnackbar(
            NEW_VERSION_READY_MESSAGE,
            actionLabel = "Reload",
            withDismissAction = true,
            duration = SnackbarDuration.Indefinite,
        )
        if (result == SnackbarResult.ActionPerformed) updater?.reloadIntoNewBuild()
    }

    val serverUrl = details?.serverUrl
    if (need == null || serverUrl == null) return
    val serverInfo by produceState<ServerUpdateInfo?>(null, serverUrl) { value = fetchServerUpdateInfo(serverUrl) }
    var dismissed by remember(controller.reopenCount) { mutableStateOf(UpdateSessionMemory.tooOldDialogDismissed) }
    var webStarted by remember { mutableStateOf(UpdateSessionMemory.webUpdateStarted) }
    var webDeclined by remember { mutableStateOf(false) }
    val platform = updater?.platform
    val startWebUpdate: (Boolean) -> Unit = { again ->
        UpdateSessionMemory.webUpdateStarted = true
        webStarted = true
        webDeclined = false
        scope.launch { if (updater?.startUpdate(again) == false) webDeclined = true }
    }
    // Web (decided 2026-12-02): too old updates at once, as before, but visibly.
    LaunchedEffect(need, platform) {
        if (need == UpdateNeed.AppTooOld && platform == UpdatePlatform.Web && !UpdateSessionMemory.webUpdateStarted) startWebUpdate(false)
    }
    val server = serverInfo ?: return
    val state = updateDialogState(
        need = need,
        platform = platform,
        server = server,
        webUpdate = webUpdate,
        webUpdateStarted = webStarted,
        webUpdateDeclined = webDeclined,
        desktopInstallKind = updater?.desktopInstallKind,
        adminPanelUrl = adminPanelUrl,
    )
    if (dismissed && state !is UpdateDialogState.Updating) return
    UpdateDialog(
        state = state,
        actions = UpdateDialogActions(
            onDismiss = {
                UpdateSessionMemory.tooOldDialogDismissed = true
                dismissed = true
            },
            onUpdateNow = if (platform == UpdatePlatform.Web) ({ startWebUpdate(state is UpdateDialogState.Failed) }) else null,
            onOpenUrl = { url -> uriHandler.openUri(url) },
            onCopy = { text -> scope.launch { writeClipboardText(clipboard, text) } },
        ),
    )
}

/** The server's release and downloads from its public `/api/v1/health`; unknown (nulls) when it doesn't answer. */
private suspend fun fetchServerUpdateInfo(serverUrl: String): ServerUpdateInfo {
    val health = try {
        AccountHttpApi(serverUrl).health().valueOrNull()
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        null
    }
    return ServerUpdateInfo(serverUrl, Release(health?.version, health?.releaseDate), health?.downloads.orEmpty())
}
