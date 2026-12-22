package io.hiki.server.accounts

import io.hiki.server.crypto.sha256
import io.hiki.server.crypto.toHex
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlin.io.encoding.Base64

/**
 * The served pages' static files (ui-login.md "Delivery"): one stylesheet, **one first-party script** and the app's
 * own Inter and JetBrains Mono files, embedded at build time (`:server:generateAuthAssets`) and served by the server
 * itself under `/_hiki/` with content-hashed names and a year-long immutable cache.
 *
 * The script is allowed in the CSP by the SHA-256 of its exact bytes ([scriptSource]), computed here at startup from
 * the bytes that are served, so the hash and the file can never disagree. Pages load it with the same hash as
 * `integrity`. No inline script or style anywhere; no third-party files.
 */
internal object AuthAssets {
    /** A served file: its URL [path], bytes and type. */
    class Asset(val path: String, val bytes: ByteArray, val contentType: ContentType)

    /** An embedded file's bytes by its published name (also the admin panel's files, `AdminAssets`). */
    internal fun decode(name: String): ByteArray =
        Base64.decode(requireNotNull(GeneratedAuthAssets.base64(name)) { "no embedded asset $name" }.joinToString(""))

    private const val PREFIX = "/_hiki/"

    /** Font files by their published stem: Inter as one variable file (every weight), JetBrains Mono Regular. */
    private val FONTS = listOf("inter-variable", "jetbrains-mono-400")

    /** One version for all font files (the start of the SHA-256 over them), in their URLs and the stylesheet. */
    internal val fontVersion: String by lazy {
        sha256(FONTS.joinToString("") { stem -> sha256(decode("$stem.ttf")).toHex() }.encodeToByteArray()).toHex().take(12)
    }

    val script: Asset by lazy {
        val bytes = decode("hiki.js")
        Asset("${PREFIX}hiki.${sha256(bytes).toHex().take(12)}.js", bytes, ContentType("text", "javascript").withParameter("charset", "utf-8"))
    }

    /** `sha256-<base64>` of the script's exact bytes: the page's `integrity` and, quoted, its CSP `script-src`. */
    val scriptIntegrity: String by lazy { "sha256-" + Base64.encode(sha256(script.bytes)) }

    /** The CSP source that allows exactly [script]. */
    val scriptSource: String get() = "'$scriptIntegrity'"

    val stylesheet: Asset by lazy {
        val bytes = decode("hiki-auth.css").decodeToString().replace("__FONT_VERSION__", fontVersion).encodeToByteArray()
        Asset("${PREFIX}hiki-auth.${sha256(bytes).toHex().take(12)}.css", bytes, ContentType.Text.CSS.withParameter("charset", "utf-8"))
    }

    /** A font by its published file name (`inter-variable.<version>.ttf`), decoded per request (the browser caches it a year). */
    fun font(fileName: String): Asset? {
        val stem = FONTS.firstOrNull { fileName == "$it.$fontVersion.ttf" } ?: return null
        return Asset("${PREFIX}fonts/$fileName", decode("$stem.ttf"), ContentType("font", "ttf"))
    }

    /** `GET /_hiki/<hashed name>` and `GET /_hiki/fonts/<name>`; anything else is 404. Public: they hold no data. */
    fun Route.authAssetRoutes() {
        get("${PREFIX}{file}") {
            val requested = PREFIX + call.parameters["file"].orEmpty()
            val asset = listOf(stylesheet, script).firstOrNull { it.path == requested }
            if (asset == null) call.respondAuthAssetMissing() else call.respondAuthAsset(asset)
        }
        get("${PREFIX}fonts/{file}") {
            val asset = font(call.parameters["file"].orEmpty())
            if (asset == null) call.respondAuthAssetMissing() else call.respondAuthAsset(asset)
        }
    }

    private suspend fun io.ktor.server.application.ApplicationCall.respondAuthAssetMissing() =
        respondAuthAsset(Asset("", ByteArray(0), ContentType.Text.Plain), HttpStatusCode.NotFound)
}
