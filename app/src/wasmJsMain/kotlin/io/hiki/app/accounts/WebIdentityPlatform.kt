@file:OptIn(ExperimentalWasmJsInterop::class)

package io.hiki.app.accounts

import io.hiki.app.identity.IdentityPlatform
import io.hiki.app.identity.PickedImage
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/** A file the browser's picker returned: its name, its real size, and at most its first 1 MB + 1 byte. */
private external interface PickedFileJs : JsAny {
    val name: String
    val size: Double
    val bytes: JsAny
}

/**
 * Opens the browser's file picker (PNG, JPEG, WebP, and SVG so the server can say why it refuses it) and calls [onPicked]
 * with the file, or null when the user cancelled (the `cancel` event, where the browser has it). At most 1 MB + 1 byte
 * is read: enough to tell "too large" without reading a huge file.
 */
private fun pickFile(maxBytes: Int, onPicked: (PickedFileJs?) -> Unit): Unit = js(
    """{
        const input = document.createElement('input');
        input.type = 'file';
        input.accept = 'image/png,image/jpeg,image/webp,image/svg+xml,.png,.jpg,.jpeg,.webp,.svg';
        let settled = false;
        const settle = (value) => { if (!settled) { settled = true; onPicked(value); } };
        input.addEventListener('cancel', () => settle(null));
        input.addEventListener('change', () => {
            const file = input.files && input.files[0];
            if (!file) { settle(null); return; }
            file.slice(0, maxBytes).arrayBuffer()
                .then((buffer) => settle({ name: file.name, size: file.size, bytes: new Int8Array(buffer) }))
                .catch(() => settle(null));
        });
        input.click();
    }""",
)

private fun byteLength(array: JsAny): Int = js("array.length")

private fun byteAt(array: JsAny, index: Int): Byte = js("array[index]")

/**
 * The web app's identity platform: the browser's file picker for the workspace icon; first run (never shown on the
 * web, the server serves the app) would say "browser".
 */
object WebIdentityPlatform : IdentityPlatform {
    override val deviceWord: String = "browser"

    override suspend fun pickImage(): PickedImage? = suspendCancellableCoroutine { continuation ->
        pickFile(MAX_READ_BYTES) { picked ->
            if (!continuation.isActive) return@pickFile
            if (picked == null) {
                continuation.resume(null)
            } else {
                val length = byteLength(picked.bytes)
                val bytes = ByteArray(length) { i -> byteAt(picked.bytes, i) }
                continuation.resume(PickedImage(picked.name, bytes, size = picked.size.toLong()))
            }
        }
    }

    /** 1 MB plus one, as on the desktop. */
    private const val MAX_READ_BYTES = 1_000_001
}
