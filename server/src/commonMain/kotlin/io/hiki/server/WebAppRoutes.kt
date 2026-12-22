package io.hiki.server

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem

/**
 * The web app's production bundle (`app/build/dist/wasmJs/productionExecutable`), served by the server itself so the
 * app and the sync API share one origin: the browser then sends the HttpOnly session cookie from `/login` with the
 * app's sync requests (docs/operations.md §8). Configured with `HIKI_WEB_DIR` (absolute) or, in the desktop app,
 * the embedded server's settings.
 *
 * `/` (the app's `index.html`) needs a signed-in session and redirects to `/login` otherwise (see [loginRoutes]);
 * the other files are the app's public code and assets (no user data) and are served to anyone who passes the
 * Host check. Every file carries the web app's Content-Security-Policy ([WebAppPolicy]); [publicOrigin] is the
 * server's ([ServerConfig.publicOrigin]), which names the socket's origin in `connect-src` (null in local mode: the
 * request's checked `Host`).
 */
class WebAppFiles(directory: String, private val publicOrigin: String? = null) {
    private val root = Path(directory)

    /** The `ws:`/`wss:` origin of this server's sync socket as the browser reaches it, or null if it can't be told. */
    internal fun socketOrigin(hostHeader: String?): String? {
        if (publicOrigin != null) return publicOrigin.trimEnd('/').replaceFirst("http", "ws")
        // Local mode: the Host already passed HostOriginGuard (`localhost:<port>` or `127.0.0.1:<port>`); checked
        // again here so nothing else can ever reach the header.
        return hostHeader?.takeIf { SAFE_HOST.matches(it) }?.let { "ws://$it" }
    }

    /** True if the directory holds a built web app. */
    val isAvailable: Boolean get() = SystemFileSystem.metadataOrNull(Path(root, INDEX_FILE))?.isRegularFile == true

    /** The file for a request path's [segments], or null if there is none (or the path tries to leave the root). */
    internal fun resolve(segments: List<String>): Path? {
        if (segments.isEmpty() || segments.any { !isSafeSegment(it) }) return null
        val path = Path(root, *segments.toTypedArray())
        return path.takeIf { SystemFileSystem.metadataOrNull(it)?.isRegularFile == true }
    }

    internal fun index(): Path? = resolve(listOf(INDEX_FILE))

    /**
     * The served web build's version (the hash `sw.js` caches it under, docs/update-flow.md §4.2), or null without a
     * production build. Read on every call (its first 4 KB): the directory can be swapped under a running server.
     */
    fun buildVersion(): String? {
        val serviceWorker = resolve(listOf(SERVICE_WORKER_FILE)) ?: return null
        val head = try {
            SystemFileSystem.source(serviceWorker).buffered().use { source ->
                val bytes = ByteArray(SERVICE_WORKER_READ_LIMIT)
                val read = source.readAtMostTo(bytes, 0, bytes.size)
                if (read <= 0) return null
                bytes.decodeToString(0, read)
            }
        } catch (unreadable: Exception) {
            return null
        }
        return BUILD_VERSION.find(head)?.groupValues?.get(1)
    }

    companion object {
        const val INDEX_FILE = "index.html"
        const val SERVICE_WORKER_FILE = "sw.js"

        /** `sw.js` starts with its version (app/webpack.config.d/service-worker-manifest.js); the rest is its file list. */
        private const val SERVICE_WORKER_READ_LIMIT = 4096
        /** As emitted (`{"version":"…"`) and as the production build minifies it (`self.HIKI_BUILD={version:"…"`). */
        private val BUILD_VERSION = Regex("""HIKI_BUILD\s*=\s*\{\s*"?version"?\s*:\s*"([0-9a-f]{8,64})"""")

        private val SAFE_HOST = Regex("^[A-Za-z0-9.-]+(:[0-9]{1,5})?$|^\\[[0-9A-Fa-f:]+](:[0-9]{1,5})?$")

        /** One path segment that names a file inside the root: no `.`/`..`, no hidden files, no separators. */
        internal fun isSafeSegment(segment: String): Boolean =
            segment.isNotEmpty() && !segment.startsWith('.') && segment.none { it == '/' || it == '\\' || it == '\u0000' || it == ':' }

        /** Content types of the files the web build produces. */
        internal fun contentTypeOf(fileName: String): ContentType = when (fileName.substringAfterLast('.', "").lowercase()) {
            "html" -> ContentType.Text.Html.withParameter("charset", "utf-8")
            "js", "mjs" -> ContentType("text", "javascript").withParameter("charset", "utf-8")
            "wasm" -> ContentType("application", "wasm")
            "css" -> ContentType.Text.CSS.withParameter("charset", "utf-8")
            "json", "map" -> ContentType.Application.Json
            // The installable web app's manifest (docs/deploy.md "Offline web app").
            "webmanifest" -> ContentType("application", "manifest+json")
            "svg" -> ContentType("image", "svg+xml")
            "png" -> ContentType.Image.PNG
            "ico" -> ContentType("image", "x-icon")
            "ttf" -> ContentType("font", "ttf")
            "otf" -> ContentType("font", "otf")
            "woff" -> ContentType("font", "woff")
            "woff2" -> ContentType("font", "woff2")
            "txt" -> ContentType.Text.Plain.withParameter("charset", "utf-8")
            else -> ContentType.Application.OctetStream
        }
    }
}

/** `GET /{path...}`: the web app's files. More specific routes (API, login, `/`) take precedence. */
internal fun Route.webAppFileRoutes(webApp: WebAppFiles) {
    get("/{path...}") {
        val segments = call.parameters.getAll("path").orEmpty()
        // The app page itself lives at `/`, behind the session check.
        if (segments == listOf(WebAppFiles.INDEX_FILE)) {
            call.response.header(HttpHeaders.Location, "/")
            return@get call.respondText("", status = HttpStatusCode.Found)
        }
        val file = webApp.resolve(segments) ?: return@get call.respondError(HttpStatusCode.NotFound, "notFound")
        call.respondWebAppFile(webApp, file)
    }
}

/**
 * Streams [file] in chunks (the `.wasm` is megabytes; RAM is a hard budget). `no-cache`: the bundle's file names are
 * not content-hashed, so the browser revalidates instead of running a stale app after an update. The page gets
 * [WebAppPolicy.page], every other file [WebAppPolicy.file] (a worker script runs under its own response's policy).
 */
internal suspend fun ApplicationCall.respondWebAppFile(webApp: WebAppFiles, file: Path) {
    val socketOrigin = webApp.socketOrigin(request.headers[HttpHeaders.Host])
    val isPage = file.name == WebAppFiles.INDEX_FILE
    response.header(HttpHeaders.CacheControl, "no-cache")
    response.header("X-Content-Type-Options", "nosniff")
    response.header("Content-Security-Policy", if (isPage) WebAppPolicy.page(socketOrigin) else WebAppPolicy.file(socketOrigin))
    if (isPage) response.header("X-Frame-Options", "DENY")
    respond(FileContent(file))
}

/**
 * The web app's Content-Security-Policy (accounts.md A35, gap G14; deploy.md D3), verified against the production
 * wasm bundle in Chromium (no violation while signing in, syncing and editing). Each directive:
 *
 * - `default-src 'self'`: anything not listed below comes from this origin only.
 * - `script-src 'self' 'wasm-unsafe-eval'`: the bundle's own files only, no inline script, no `eval`.
 *   `'wasm-unsafe-eval'` is required: the Kotlin/Wasm loader, Skiko and SQLite compile their modules with
 *   `WebAssembly.instantiateStreaming`, which a policy without it blocks; it allows compiling WebAssembly, not JS `eval`.
 * - `worker-src 'self'`: SQLite's workers (OPFS) are the bundle's own scripts; no `blob:` workers.
 * - `connect-src 'self' <ws origin>`: `fetch` of the API, the `.wasm` modules and fonts, and the sync socket. CSP3
 *   browsers count same-host `ws:`/`wss:` as `'self'`; the explicit socket origin covers the others.
 * - `img-src 'self' blob:`: the favicon; the app draws everything else on its canvas (icons are decoded in wasm),
 *   except an SVG with text: the browser's SVG renderer draws it from a `blob:` of its bytes in a detached `<img>`
 *   (docs/images.md §9.1; an SVG image runs no script and loads nothing else).
 * - `style-src 'self' <hash>`: the page's `hiki.css`, plus the one `<style>` Compose writes into its shadow root,
 *   allowed by the hash of its fixed text ([COMPOSE_STYLE_HASH]) instead of `'unsafe-inline'`. Compose's `style`
 *   attributes are set through CSSOM, which CSP doesn't restrict.
 * - `font-src 'self'`: nothing loads fonts through CSS today (Skiko fetches them); kept to this origin.
 * - `object-src 'none'`, `base-uri 'none'`, `form-action 'self'`, `frame-ancestors 'none'`: no plugins, no `<base>`
 *   to redirect relative script URLs, forms only to this server, never framed (clickjacking).
 * - `require-trusted-types-for 'script'; trusted-types default`: DOM XSS sinks (`innerHTML`, `eval`, script URLs)
 *   take only Trusted Types. The bundle sets only script URLs (webpack's chunk loader, `new Worker`); the page's
 *   `trusted-types.js` defines the one `default` policy, which passes same-origin script URLs and refuses everything
 *   else (it has no HTML or script factory, so those sinks always throw).
 *
 * [file] is the same without Trusted Types: worker scripts run under it, and their `importScripts` can't see the
 * page's policy.
 */
internal object WebAppPolicy {
    /**
     * The hash of the `<style>` Compose Multiplatform's web viewport adds to its shadow root (`:host`, `canvas`,
     * `.compose-backing-field`). A Compose update that changes the text changes it: `:app:wasmJsVerifyDistribution`
     * fails the build until this is updated (it searches the app's `.wasm` for text with this hash).
     */
    const val COMPOSE_STYLE_HASH: String = "sha256-Hm/tualSbYtFIS/krGDX1T6/lqsNMaVM5uCgDTlC8o4="

    fun file(socketOrigin: String?): String = listOf(
        "default-src 'self'",
        "script-src 'self' 'wasm-unsafe-eval'",
        "worker-src 'self'",
        "connect-src 'self'" + socketOrigin?.let { " $it" }.orEmpty(),
        "img-src 'self' blob:",
        "style-src 'self' '$COMPOSE_STYLE_HASH'",
        "font-src 'self'",
        "object-src 'none'",
        "base-uri 'none'",
        "form-action 'self'",
        "frame-ancestors 'none'",
    ).joinToString("; ")

    fun page(socketOrigin: String?): String = file(socketOrigin) + "; require-trusted-types-for 'script'; trusted-types default"
}

/** Streams [file] in chunks; its [contentType] by name unless given (the app downloads, AppDownloads.kt). */
internal class FileContent(
    private val file: Path,
    override val contentType: ContentType = WebAppFiles.contentTypeOf(file.name),
) : OutgoingContent.WriteChannelContent() {
    override val contentLength: Long? = SystemFileSystem.metadataOrNull(file)?.size
    override val status: HttpStatusCode = HttpStatusCode.OK

    override suspend fun writeTo(channel: ByteWriteChannel) {
        SystemFileSystem.source(file).buffered().use { source ->
            val chunk = ByteArray(CHUNK_BYTES)
            while (true) {
                val read = source.readAtMostTo(chunk, 0, chunk.size)
                if (read == -1) break
                channel.writeFully(chunk, 0, read)
            }
        }
        channel.flush()
    }

    private companion object {
        const val CHUNK_BYTES = 64 * 1024
    }
}
