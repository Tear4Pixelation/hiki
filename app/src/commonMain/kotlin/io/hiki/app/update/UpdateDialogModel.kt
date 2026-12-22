package io.hiki.app.update

import io.hiki.core.HikiRelease
import io.hiki.core.ReleaseAge

/** Why sync stopped over versions (docs/update-flow.md §4.4): this app is too old, or the server is. */
enum class UpdateNeed { AppTooOld, ServerTooOld }

/** A release: its version and day (`yyyy-mm-dd`), either possibly unknown (an older server tells neither). */
data class Release(val version: String?, val releaseDate: String?) {
    companion object {
        /** This app's own release. */
        val ThisApp: Release = Release(HikiRelease.VERSION, HikiRelease.RELEASE_DATE)
    }
}

/** The server as `/api/v1/health` describes it: [baseUrl] (`https://hronopik.de`), its release, its app downloads. */
data class ServerUpdateInfo(val baseUrl: String, val release: Release, val downloads: Map<String, String> = emptyMap()) {
    /** "hronopik.de": the address without scheme or trailing slash. */
    val host: String get() = baseUrl.substringAfter("://").trimEnd('/')

    fun downloadUrl(kind: String): String? = downloads[kind]?.let { path -> baseUrl.trimEnd('/') + path }

    companion object {
        const val ANDROID_DOWNLOAD = "android"
        const val DESKTOP_LINUX_DOWNLOAD = "desktopLinux"
    }
}

/** What the "Update" button does on this platform with this server. */
sealed interface UpdateAction {
    /** Web: download the new build with its progress, then restart into it. */
    data object UpdateNow : UpdateAction

    /** Android: the server's APK ([url]); Android asks to install it. */
    data class DownloadAndroid(val url: String) : UpdateAction

    /** Desktop: "How to update", the steps for [installKind], with the server's archive ([downloadUrl]) if it has one. */
    data class DesktopSteps(val downloadUrl: String?, val installKind: DesktopInstallKind) : UpdateAction

    /** Nothing this app can do itself (an Android app on a server without the APK): ask whoever runs the server. */
    data object AskServerAdmin : UpdateAction
}

/** The too-old dialog's states (docs/update-flow.md §4.4, mockups/update-flow.html). */
sealed interface UpdateDialogState {
    data class OutOfDate(
        val daysBehind: Int?,
        val app: Release,
        val server: ServerUpdateInfo,
        val action: UpdateAction,
    ) : UpdateDialogState

    /** Web: downloading ([loadedBytes] of [totalBytes]; 0 total until known), then [restarting]. */
    data class Updating(val serverVersion: String?, val loadedBytes: Long, val totalBytes: Long, val restarting: Boolean) : UpdateDialogState

    /** Web: the download stopped (or was declined: tried a moment ago). */
    data class Failed(val serverVersion: String?) : UpdateDialogState

    /** The server is older than this app: only its admin can fix it ([adminPanelUrl], null for everyone else). */
    data class ServerOutOfDate(
        val daysBehind: Int?,
        val app: Release,
        val server: ServerUpdateInfo,
        val adminPanelUrl: String?,
    ) : UpdateDialogState
}

/**
 * The dialog's state for [need] on [platform]. [server]: what the server told (its release may be unknown).
 * Web: once the update was started ([webUpdateStarted]) the dialog follows [webUpdate]; [webUpdateDeclined] (the
 * loader's loop guard said no) shows "Couldn't update" with Try again.
 */
fun updateDialogState(
    need: UpdateNeed,
    platform: UpdatePlatform?,
    server: ServerUpdateInfo,
    app: Release = Release.ThisApp,
    webUpdate: WebBuildUpdate = WebBuildUpdate.Idle,
    webUpdateStarted: Boolean = false,
    webUpdateDeclined: Boolean = false,
    desktopInstallKind: DesktopInstallKind? = null,
    adminPanelUrl: String? = null,
): UpdateDialogState {
    if (need == UpdateNeed.ServerTooOld) {
        return UpdateDialogState.ServerOutOfDate(ReleaseAge.daysBehind(server.release.releaseDate, app.releaseDate), app, server, adminPanelUrl)
    }
    if (platform == UpdatePlatform.Web && (webUpdateStarted || webUpdateDeclined)) {
        return when {
            webUpdateDeclined || webUpdate == WebBuildUpdate.Failed -> UpdateDialogState.Failed(server.release.version)
            webUpdate is WebBuildUpdate.Downloading -> UpdateDialogState.Updating(
                server.release.version,
                webUpdate.loadedBytes,
                webUpdate.totalBytes,
                restarting = webUpdate.totalBytes > 0 && webUpdate.loadedBytes >= webUpdate.totalBytes,
            )
            // Downloaded: it takes over and the page reloads.
            webUpdate == WebBuildUpdate.Ready -> UpdateDialogState.Updating(server.release.version, 0, 0, restarting = true)
            else -> UpdateDialogState.Updating(server.release.version, 0, 0, restarting = false)
        }
    }
    val action = when (platform) {
        UpdatePlatform.Web -> UpdateAction.UpdateNow
        UpdatePlatform.Android -> server.downloadUrl(ServerUpdateInfo.ANDROID_DOWNLOAD)?.let(UpdateAction::DownloadAndroid) ?: UpdateAction.AskServerAdmin
        UpdatePlatform.Desktop -> UpdateAction.DesktopSteps(
            server.downloadUrl(ServerUpdateInfo.DESKTOP_LINUX_DOWNLOAD),
            desktopInstallKind ?: DesktopInstallKind.Unknown,
        )
        null -> UpdateAction.AskServerAdmin
    }
    return UpdateDialogState.OutOfDate(ReleaseAge.daysBehind(app.releaseDate, server.release.releaseDate), app, server, action)
}

/** The dialog's texts, one place (tests check them; mockups/update-flow.html says the same). */
object UpdateTexts {
    fun title(state: UpdateDialogState): String = when (state) {
        is UpdateDialogState.OutOfDate -> "Update Hiki to keep syncing"
        is UpdateDialogState.Updating -> if (state.restarting) "Restarting Hiki…" else "Updating Hiki"
        is UpdateDialogState.Failed -> "Couldn’t update Hiki"
        is UpdateDialogState.ServerOutOfDate -> "The server needs an update"
    }

    /** "5 days older" / "older": the age, when both dates are known. */
    private fun older(daysBehind: Int?): String = if (daysBehind != null) "${ReleaseAge.daysText(daysBehind)} older" else "older"

    /** The first paragraph. */
    fun body(state: UpdateDialogState, stepsShown: Boolean = false): String = when (state) {
        is UpdateDialogState.OutOfDate -> {
            val age = "This version of Hiki is ${older(state.daysBehind)} than the one on ${state.server.host}."
            val action = state.action
            if (stepsShown && action is UpdateAction.DesktopSteps && action.installKind == DesktopInstallKind.Script) {
                "$age It was installed with the install script; update it in three steps. Your changes stay on this device meanwhile."
            } else {
                "$age Sync is paused until you update. Your changes stay on this device and sync after the update."
            }
        }
        is UpdateDialogState.Updating -> "Downloading ${hikiVersion(state.serverVersion)}. Hiki restarts when it’s done; nothing you wrote is lost."
        is UpdateDialogState.Failed ->
            "The download of ${hikiVersion(state.serverVersion)} stopped. Check the connection and try again. Sync stays paused; your changes stay on this device."
        is UpdateDialogState.ServerOutOfDate ->
            "${state.server.host} runs a version of Hiki that is ${older(state.daysBehind)} than this app. Sync is paused until the server is updated. Your changes stay on this device."
    }

    /** The small print under the versions, or null. */
    fun note(state: UpdateDialogState): String? = when (state) {
        is UpdateDialogState.OutOfDate -> when (state.action) {
            UpdateAction.UpdateNow -> "Hiki restarts by itself when it’s done."
            is UpdateAction.DownloadAndroid -> "${androidFileName(state.server.release.version)} from ${state.server.host}. Android asks to install it."
            UpdateAction.AskServerAdmin -> "Ask whoever runs ${state.server.host} for the new version of Hiki."
            is UpdateAction.DesktopSteps -> null
        }
        is UpdateDialogState.ServerOutOfDate -> if (state.adminPanelUrl == null) "Let whoever runs ${state.server.host} know." else null
        else -> null
    }

    /** "2.6 of 4.9 MB", or null while the size isn't known yet. */
    fun progress(loadedBytes: Long, totalBytes: Long): String? {
        if (totalBytes <= 0) return null
        return "${megabytes(loadedBytes.coerceAtMost(totalBytes))} of ${megabytes(totalBytes)} MB"
    }

    /** "This device" / the server's row: "Hiki 26.11.1.1 · 27 Nov 2026" (or "An older version of Hiki" unknown). */
    fun releaseLine(release: Release): String = ReleaseAge.releaseLine(release.version, release.releaseDate) ?: "Version unknown"

    /** The desktop archive's name as the release names it. */
    fun desktopArchiveName(serverVersion: String?): String = "hiki-desktop-${serverVersion ?: "<version>"}-linux-x64.tar.gz"

    /** The install script's command for that archive, run in the download folder. */
    fun desktopInstallCommand(serverVersion: String?): String {
        val folder = "hiki-desktop-${serverVersion ?: "<version>"}"
        return "tar xzf ${desktopArchiveName(serverVersion)} && $folder/install-desktop.sh --from $folder/Hiki"
    }

    private fun androidFileName(serverVersion: String?): String = if (serverVersion != null) "hiki-$serverVersion.apk" else "The app"

    private fun hikiVersion(version: String?): String = if (version != null) "Hiki $version" else "the new version of Hiki"

    private fun megabytes(bytes: Long): String {
        val tenths = (bytes + 50_000) / 100_000
        return "${tenths / 10}.${tenths % 10}"
    }
}
