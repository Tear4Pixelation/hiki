package io.hiki.server

import io.hiki.core.sync.SyncApi
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem

/**
 * The app files this server hands out for "Update Hiki" (docs/update-flow.md §4.4): the admin puts this release's
 * Android APK and desktop archive into the data directory's `downloads/`, and the apps' update dialog links to them.
 * Only what is there is offered (`/api/v1/health`'s `downloads`); nothing there, no button. The files are the public
 * apps (no user data), so no sign-in is needed, like the web app's own files.
 */
class AppDownloads(dataDirectory: String) {
    private val directory = Path(dataDirectory, DIRECTORY)

    /** One kind of download: its [path] on this server, the [fileName] in `downloads/`, and how it is sent. */
    enum class Kind(val wireName: String, val path: String, val fileName: String, val contentType: ContentType, private val extension: String) {
        Android("android", SyncApi.ANDROID_DOWNLOAD_PATH, "hiki-android.apk", ContentType("application", "vnd.android.package-archive"), "apk"),
        DesktopLinux("desktopLinux", SyncApi.DESKTOP_LINUX_DOWNLOAD_PATH, "hiki-desktop-linux-x64.tar.gz", ContentType("application", "gzip"), "linux-x64.tar.gz"),
        ;

        /** The name the browser saves it under: with this release's version, as the release archive names it. */
        val savedName: String get() = if (this == Android) "hiki-$SERVER_VERSION.$extension" else "hiki-desktop-$SERVER_VERSION-$extension"
    }

    /** The file of [kind] if the admin put it there. */
    fun fileOf(kind: Kind): Path? = Path(directory, kind.fileName).takeIf { SystemFileSystem.metadataOrNull(it)?.isRegularFile == true }

    /** `/api/v1/health`'s `downloads`: wire name → path, for the files present. */
    fun available(): Map<String, String> = Kind.entries.filter { fileOf(it) != null }.associate { it.wireName to it.path }

    companion object {
        const val DIRECTORY = "downloads"
    }
}

/** `GET /download/android`, `/download/desktop-linux`: the file, or 404 when the admin didn't put it there. */
internal fun Route.appDownloadRoutes(downloads: AppDownloads) {
    for (kind in AppDownloads.Kind.entries) {
        get(kind.path) {
            val file = downloads.fileOf(kind) ?: return@get call.respondError(io.ktor.http.HttpStatusCode.NotFound, "notFound")
            call.response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"${kind.savedName}\"")
            call.response.header(HttpHeaders.CacheControl, "no-cache")
            call.response.header("X-Content-Type-Options", "nosniff")
            call.respond(FileContent(file, kind.contentType))
        }
    }
}
