package io.hiki.app.update

import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Where this app runs, for "Update Hiki" (docs/update-flow.md §4.4): what its update button does. */
enum class UpdatePlatform { Web, Android, Desktop }

/** How the desktop app was installed (the installer writes `install-kind` beside the app image): its update steps. */
enum class DesktopInstallKind {
    /** `install-desktop.sh` (Linux): download the archive, run the script from it, restart. */
    Script,

    /** Anything else (a package, a build run from the IDE): "install it the way you installed this one". */
    Unknown,
}

/**
 * The web app's new build (docs/update-flow.md §4.2), as hiki-loader.js reports it: nothing, downloading (bytes so far
 * and in all; the total is 0 until the worker said it), downloaded and waiting (the toast), or failed (a forced update).
 */
sealed interface WebBuildUpdate {
    data object Idle : WebBuildUpdate
    data class Downloading(val loadedBytes: Long, val totalBytes: Long) : WebBuildUpdate
    data object Ready : WebBuildUpdate
    data object Failed : WebBuildUpdate

    companion object {
        /** hiki-loader.js's `(phase, loaded, total)`. */
        fun of(phase: String, loadedBytes: Double, totalBytes: Double): WebBuildUpdate = when (phase) {
            "downloading" -> Downloading(loadedBytes.toLong().coerceAtLeast(0), totalBytes.toLong().coerceAtLeast(0))
            "ready" -> Ready
            "failed" -> Failed
            else -> Idle
        }
    }
}

/**
 * The platform's part of updating (docs/update-flow.md): provided by each app's entry point through [LocalAppUpdater];
 * without one (previews, tests) the dialog still explains but offers no platform action.
 */
interface AppUpdater {
    val platform: UpdatePlatform

    /** Web: the new build hiki-loader.js found and downloads; always [WebBuildUpdate.Idle] elsewhere. */
    val webBuildUpdate: StateFlow<WebBuildUpdate> get() = IDLE

    /** Desktop: how this app was installed; null elsewhere. */
    val desktopInstallKind: DesktopInstallKind? get() = null

    /** Web: switch to the downloaded build now ("A new version of Hiki is ready · Reload"), once everything is flushed. */
    fun reloadIntoNewBuild() {}

    /**
     * Web: the server needs a newer app: flush everything typed, then download the new build and restart into it (the
     * dialog shows "Updating"). False when it was declined: tried a moment ago (hiki-loader.js's loop guard) and not
     * [again] (Try again).
     */
    suspend fun startUpdate(again: Boolean): Boolean = false

    private companion object {
        val IDLE: StateFlow<WebBuildUpdate> = MutableStateFlow(WebBuildUpdate.Idle)
    }
}

/** This app's [AppUpdater]; null in previews and tests. */
val LocalAppUpdater = staticCompositionLocalOf<AppUpdater?> { null }

/**
 * What the update flow remembers for this run of the app (not per workspace: a switch keeps it), docs/update-flow.md
 * §4.4: "Later" closes the too-old dialog for the rest of the session, and the new-build toast shows once per build.
 */
object UpdateSessionMemory {
    /** The too-old dialog was closed with Later (or OK) this session: the Sync stopped details keep its button. */
    var tooOldDialogDismissed: Boolean = false

    /** The web's forced update was started this session (the dialog then shows its progress, not "Out of date"). */
    var webUpdateStarted: Boolean = false

    /** The toast for the waiting build was shown this session. */
    var readyToastShown: Boolean = false
}
