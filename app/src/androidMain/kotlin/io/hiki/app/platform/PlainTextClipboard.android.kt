package io.hiki.app.platform

import android.content.ClipData
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.toClipEntry

actual suspend fun writeClipboardText(clipboard: Clipboard, text: String) {
    clipboard.setClipEntry(ClipData.newPlainText("Hiki", text).toClipEntry())
}

actual suspend fun readClipboardText(clipboard: Clipboard): String? {
    val clipData = clipboard.getClipEntry()?.clipData ?: return null
    if (clipData.itemCount == 0) return null
    return clipData.getItemAt(0).text?.toString()
}

actual suspend fun clipboardHasText(clipboard: Clipboard): Boolean? =
    runCatching { !readClipboardText(clipboard).isNullOrEmpty() }.getOrDefault(false)
