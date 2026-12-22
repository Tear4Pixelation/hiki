package io.hiki.server.admin

import io.hiki.server.accounts.AuthAssets
import io.hiki.server.accounts.respondAuthAsset
import io.hiki.server.crypto.sha256
import io.hiki.server.crypto.toHex
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlin.io.encoding.Base64

/**
 * The admin panel's static files (ui-admin.md "Delivery"): its stylesheet and **its one first-party script**, embedded at
 * build time like the sign-in pages' files ([AuthAssets]) and served by the server itself under `/admin/assets/` with
 * content-hashed names and a year-long immutable cache. The fonts are the sign-in pages' (`/_hiki/fonts/…`).
 *
 * The script is allowed in the CSP by the SHA-256 of the exact bytes served ([scriptSource], computed here from those
 * bytes) and loaded with the same hash as `integrity` (the user's decision of 2026-11-16: one first-party script by hash,
 * no inline or third-party scripts, no `eval`).
 */
internal object AdminAssets {
    const val PREFIX: String = "/admin/assets/"

    val script: AuthAssets.Asset by lazy {
        val bytes = AuthAssets.decode("hiki-admin.js")
        AuthAssets.Asset("${PREFIX}admin.${sha256(bytes).toHex().take(12)}.js", bytes, ContentType("text", "javascript").withParameter("charset", "utf-8"))
    }

    /** `sha256-<base64>` of the script's bytes: the page's `integrity` and, quoted, its CSP `script-src`. */
    val scriptIntegrity: String by lazy { "sha256-" + Base64.encode(sha256(script.bytes)) }

    val scriptSource: String get() = "'$scriptIntegrity'"

    val stylesheet: AuthAssets.Asset by lazy {
        val bytes = AuthAssets.decode("hiki-admin.css").decodeToString().replace("__FONT_VERSION__", AuthAssets.fontVersion).encodeToByteArray()
        AuthAssets.Asset("${PREFIX}admin.${sha256(bytes).toHex().take(12)}.css", bytes, ContentType.Text.CSS.withParameter("charset", "utf-8"))
    }

    /** `GET /admin/assets/<hashed name>`: public (no data, the same for everyone), so not behind the admin check. */
    fun Route.adminAssetRoutes() {
        get("$PREFIX{file}") {
            val requested = PREFIX + call.parameters["file"].orEmpty()
            val asset = listOf(stylesheet, script).firstOrNull { it.path == requested }
            if (asset == null) {
                call.respondAuthAsset(AuthAssets.Asset("", ByteArray(0), ContentType.Text.Plain), HttpStatusCode.NotFound)
            } else {
                call.respondAuthAsset(asset)
            }
        }
    }
}

/**
 * The CSP of every admin page (A31): the one script by hash, the panel's stylesheet and the served fonts only, images
 * from this server (and `blob:` for the chosen server image's crop preview), `fetch` to this server only (the script
 * loads dialogs from the same pages), forms only to this server, no framing, no base.
 */
internal fun adminPagePolicy(): String =
    "default-src 'none'; script-src ${AdminAssets.scriptSource}; style-src 'self'; font-src 'self'; img-src 'self' blob:; " +
        "connect-src 'self'; form-action 'self'; frame-ancestors 'none'; base-uri 'none'"
