package io.hiki.app.platform

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.asAwtTransferable
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection

@OptIn(ExperimentalComposeUiApi::class)
actual suspend fun writeClipboardText(clipboard: Clipboard, text: String) {
    clipboard.setClipEntry(ClipEntry(StringSelection(text)))
}

@OptIn(ExperimentalComposeUiApi::class)
actual suspend fun readClipboardText(clipboard: Clipboard): String? {
    val transferable = clipboard.getClipEntry()?.asAwtTransferable ?: return null
    if (!transferable.isDataFlavorSupported(DataFlavor.stringFlavor)) return null
    return transferable.getTransferData(DataFlavor.stringFlavor) as? String
}

actual suspend fun clipboardHasText(clipboard: Clipboard): Boolean? =
    runCatching { !readClipboardText(clipboard).isNullOrEmpty() }.getOrDefault(false)
