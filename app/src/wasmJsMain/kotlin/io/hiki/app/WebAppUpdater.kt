package io.hiki.app

import io.hiki.app.update.AppUpdater
import io.hiki.app.update.UpdatePlatform
import io.hiki.app.update.WebBuildUpdate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The web app's updates (docs/update-flow.md §4.2): hiki-loader.js downloads new builds in the background and reports
 * them here; the toast's Reload and the too-old dialog's Update now go back to it. [flushAll] writes everything typed
 * (the outbox lives in OPFS, so after it a reload loses nothing).
 */
internal class WebAppUpdater(private val flushAll: suspend () -> Unit) : AppUpdater {
    override val platform: UpdatePlatform = UpdatePlatform.Web

    private val state = MutableStateFlow<WebBuildUpdate>(WebBuildUpdate.Idle)
    override val webBuildUpdate: StateFlow<WebBuildUpdate> = state.asStateFlow()

    init {
        onAppUpdateState { phase, loadedBytes, totalBytes -> state.value = WebBuildUpdate.of(phase, loadedBytes, totalBytes) }
    }

    override fun reloadIntoNewBuild() = reloadIntoDownloadedBuild()

    override suspend fun startUpdate(again: Boolean): Boolean {
        flushAll()
        if (again) forgetRecentAppUpdate()
        val started = requestAppUpdate()
        if (!started) println("Hiki: this version is too old for the server; it was updated a moment ago, so it isn't reloaded again now.")
        return started
    }
}
