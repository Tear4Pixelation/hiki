package io.hiki.app.platform

import androidx.compose.ui.platform.Clipboard
import platform.UIKit.UIPasteboard

actual suspend fun writeClipboardText(clipboard: Clipboard, text: String) {
    UIPasteboard.generalPasteboard.string = text
}

/** iOS may ask the user to allow the paste when another app copied the text. */
actual suspend fun readClipboardText(clipboard: Clipboard): String? = UIPasteboard.generalPasteboard.string

/** `hasStrings` never asks the user. */
actual suspend fun clipboardHasText(clipboard: Clipboard): Boolean? = UIPasteboard.generalPasteboard.hasStrings
