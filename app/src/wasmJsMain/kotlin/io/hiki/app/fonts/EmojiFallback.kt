@file:OptIn(ExperimentalWasmJsInterop::class, InternalComposeApi::class)

package io.hiki.app.fonts

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.InternalComposeApi
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.text.UnresolvedSymbolsRegistry
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.platform.Font
import androidx.compose.ui.text.platform.WebUnresolvedSymbolsRegistry
import io.hiki.app.images.bytesOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.await
import kotlinx.coroutines.launch
import kotlin.js.Promise

/**
 * Colour emoji on the web (ui-settings.md "Fallbacks"): the wasm canvas has no system emoji font, and Compose's own
 * fallback download (fonts.gstatic.com) is off (`fontFallbackUrl = null` in Main.kt: our CSP blocks it, and no request
 * may leave the server). Instead the bundled Noto Color Emoji (COLRv1, WOFF2, ≈ 2 MB; hiki/tools/fonts/fonts.json) is
 * fetched from this origin the first time text lays out an emoji no loaded font has (a comment reaction, the emoji
 * picker opening, an emoji typed or synced into a page), registered with the font resolver (every font it has loaded
 * is a glyph fallback, as the symbol fallbacks) and the waiting text is laid out again, the same way Compose's own
 * downloader does it. Never before: most sessions show no emoji and never pay for it.
 */
@Composable
internal fun InstallEmojiFallback() {
    val fontFamilyResolver = LocalFontFamilyResolver.current
    val scope = rememberCoroutineScope()
    DisposableEffect(fontFamilyResolver) {
        // The registry keeps its listeners weakly: this effect holds it until disposed.
        val listener = object : UnresolvedSymbolsRegistry.Listener {
            override fun onUnresolvedCodepoints(codepoints: Set<Int>) {
                if (EmojiFallback.state != EmojiFallback.State.NotLoaded || codepoints.none(EmojiFallback::isEmoji)) return
                EmojiFallback.state = EmojiFallback.State.Loading
                scope.launch {
                    try {
                        val bytes = bytesOf(fetchFontBytes(EmojiFallback.PATH).await<JsAny>())
                        fontFamilyResolver.preload(FontFamily(Font(EmojiFallback.IDENTITY, bytes)))
                        EmojiFallback.state = EmojiFallback.State.Loaded
                        // Every paragraph that had an unresolved glyph is laid out again (now with the emoji font).
                        WebUnresolvedSymbolsRegistry.onNewFontInstalled()
                    } catch (cancelled: CancellationException) {
                        EmojiFallback.state = EmojiFallback.State.NotLoaded
                        throw cancelled
                    } catch (failure: Throwable) {
                        // Offline before it was ever cached, say: tried again with the next new emoji, never in a loop.
                        EmojiFallback.state = EmojiFallback.State.NotLoaded
                        io.hiki.app.consoleError("Hiki: the emoji font did not load: $failure")
                    }
                }
            }
        }
        WebUnresolvedSymbolsRegistry.addListener(listener)
        onDispose { WebUnresolvedSymbolsRegistry.removeListener(listener) }
    }
}

internal object EmojiFallback {
    /** Served from app/src/wasmJsMain/resources/fonts (the service worker caches it on first use, not at install). */
    const val PATH = "/fonts/noto-color-emoji.woff2"
    const val IDENTITY = "Noto Color Emoji"

    enum class State { NotLoaded, Loading, Loaded }

    var state: State = State.NotLoaded

    /**
     * Whether [codePoint] calls for the emoji font: the emoji and pictograph blocks (flags, faces, hands, objects), the
     * miscellaneous symbols and dingbats the symbol fallbacks lack in colour, and the joiners and selectors of emoji
     * sequences (ZWJ, VS16, keycap, tags). Any other missing glyph (CJK, say) loads nothing.
     */
    fun isEmoji(codePoint: Int): Boolean =
        codePoint in 0x1F000..0x1FAFF || codePoint in 0x2600..0x27BF || codePoint in 0x2B00..0x2BFF ||
            codePoint == 0x200D || codePoint == 0xFE0F || codePoint == 0x20E3 || codePoint in 0xE0020..0xE007F ||
            codePoint == 0x00A9 || codePoint == 0x00AE || codePoint == 0x2122 || codePoint in 0x2190..0x21FF ||
            codePoint in 0x2300..0x23FF || codePoint == 0x3030 || codePoint == 0x303D || codePoint == 0x3297 || codePoint == 0x3299
}

/** The bytes of same-origin [path] as an `Int8Array`; rejects on a network error or a non-2xx answer. */
private fun fetchFontBytes(path: String): Promise<JsAny> = js(
    """fetch(path, { credentials: 'same-origin' }).then((response) => {
        if (!response.ok) throw new Error('HTTP ' + response.status);
        return response.arrayBuffer();
    }).then((buffer) => new Int8Array(buffer))""",
)
