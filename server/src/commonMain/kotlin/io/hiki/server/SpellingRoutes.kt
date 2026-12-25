package io.hiki.server

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem

/**
 * The web app's spelling engine and languages (docs/spellcheck.md "Web"), in `spelling/` of the web directory:
 * `manifest.json` and `<version>/<file>`, each stored only compressed, as `<name>.br` and `<name>.gz`
 * (tools/spelling-web/package.mjs makes them). The version is in the address, so a file never changes under it.
 * Like the bundle's other files they hold no user data and need no sign-in. Without the directory every address is a
 * 404, and the web app offers no languages.
 */
internal class SpellingFiles(webDirectory: String) {
    private val root = Path(webDirectory, DIRECTORY)

    /** The compressed file of [name] in the encoding [encoding], or null if there is none. */
    fun resolve(version: String?, name: String, encoding: SpellingEncoding): Path? {
        if (!SAFE_NAME.matches(name) || (version != null && !SAFE_VERSION.matches(version))) return null
        val directory = if (version == null) root else Path(root, version)
        return Path(directory, name + encoding.extension).takeIf { SystemFileSystem.metadataOrNull(it)?.isRegularFile == true }
    }

    private companion object {
        const val DIRECTORY = "spelling"
        val SAFE_VERSION = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
        val SAFE_NAME = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,63}\\.(json|wasm|bin)")
    }
}

/** How a spelling file is compressed, best first. */
internal enum class SpellingEncoding(val contentEncoding: String, val extension: String) {
    Brotli("br", ".br"),
    Gzip("gzip", ".gz"),
    ;

    companion object {
        /**
         * The best encoding [acceptEncoding] (the request's header) allows, or null if it allows neither: there is no
         * uncompressed copy, and every browser accepts gzip. Without the header any encoding is acceptable (RFC 9110
         * §12.5.3); gzip is the one everything understands.
         */
        fun negotiate(acceptEncoding: String?): SpellingEncoding? {
            if (acceptEncoding == null) return Gzip
            val accepted = acceptEncoding.split(',').associate { entry ->
                val parts = entry.split(';').map { it.trim().lowercase() }
                val quality = parts.drop(1).firstOrNull { it.startsWith("q=") }?.removePrefix("q=")?.toDoubleOrNull() ?: 1.0
                parts.first() to (quality > 0)
            }
            return entries.firstOrNull { accepted[it.contentEncoding] ?: accepted["*"] ?: false }
        }
    }
}

/** `GET /spelling/manifest.json` and `GET /spelling/{version}/{file}`. */
internal fun Route.spellingRoutes(spelling: SpellingFiles, webApp: WebAppFiles) {
    get("/spelling/manifest.json") {
        call.respondSpellingFile(spelling, webApp, version = null, name = "manifest.json", cacheControl = "no-cache")
    }
    get("/spelling/{version}/{file}") {
        call.respondSpellingFile(
            spelling,
            webApp,
            version = call.parameters["version"].orEmpty(),
            name = call.parameters["file"].orEmpty(),
            cacheControl = "public, max-age=31536000, immutable",
        )
    }
}

/** Streams the file with the browser's encoding (the languages are megabytes; [FileContent] sends 64 KB at a time). */
private suspend fun ApplicationCall.respondSpellingFile(
    spelling: SpellingFiles,
    webApp: WebAppFiles,
    version: String?,
    name: String,
    cacheControl: String,
) {
    response.header(HttpHeaders.Vary, HttpHeaders.AcceptEncoding)
    val encoding = SpellingEncoding.negotiate(request.headers.getAll(HttpHeaders.AcceptEncoding)?.joinToString(","))
        ?: return respondError(HttpStatusCode.NotAcceptable, "notAcceptable")
    val file = spelling.resolve(version, name, encoding) ?: return respondError(HttpStatusCode.NotFound, "notFound")
    response.header(HttpHeaders.CacheControl, cacheControl)
    response.header(HttpHeaders.ContentEncoding, encoding.contentEncoding)
    response.header("X-Content-Type-Options", "nosniff")
    response.header("Content-Security-Policy", WebAppPolicy.file(webApp.socketOrigin(request.headers[HttpHeaders.Host])))
    respond(FileContent(file, WebAppFiles.contentTypeOf(name)))
}
