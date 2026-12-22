@file:OptIn(ExperimentalWasmJsInterop::class)

package io.hiki.app.platform

import androidx.compose.ui.platform.Clipboard
import kotlinx.coroutines.await
import kotlin.js.Promise

// The async Clipboard API needs a secure context (https or localhost) and, for reading,
// the user's permission. Compose's ClipEntry on web has no plain-text constructor yet,
// so this goes to navigator.clipboard directly.

// Writing falls back to the old execCommand("copy") on a hidden textarea where navigator.clipboard is missing
// (plain http from another device, e.g. the dev server on the LAN) or refuses; focus goes back to where it was, so
// the editor keeps its field. Never rejects: the promise says whether the text was copied.
private fun jsWriteClipboardText(text: String): Promise<JsBoolean> = js(
    """(() => {
        const fallback = () => {
            const previous = document.activeElement;
            const area = document.createElement('textarea');
            area.value = text;
            area.setAttribute('readonly', '');
            area.style.position = 'fixed';
            area.style.top = '0';
            area.style.left = '0';
            area.style.opacity = '0';
            area.style.pointerEvents = 'none';
            document.body.appendChild(area);
            area.select();
            let copied = false;
            try { copied = document.execCommand('copy'); } catch (error) { copied = false; }
            document.body.removeChild(area);
            if (previous && typeof previous.focus === 'function') previous.focus({ preventScroll: true });
            return copied;
        };
        if (navigator.clipboard && navigator.clipboard.writeText) {
            return navigator.clipboard.writeText(text).then(() => true, () => fallback());
        }
        return Promise.resolve(fallback());
    })()""",
)

private fun jsReadClipboardText(): Promise<JsString> = js("navigator.clipboard.readText()")

actual suspend fun writeClipboardText(clipboard: Clipboard, text: String) {
    jsWriteClipboardText(text).await<JsBoolean>()
}

actual suspend fun readClipboardText(clipboard: Clipboard): String? =
    try {
        jsReadClipboardText().await<JsString>().toString()
    } catch (exception: Throwable) {
        // Permission denied or clipboard unavailable.
        null
    }

actual suspend fun clipboardHasText(clipboard: Clipboard): Boolean? = null
