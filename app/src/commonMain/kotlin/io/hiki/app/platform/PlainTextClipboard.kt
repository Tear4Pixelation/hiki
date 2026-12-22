package io.hiki.app.platform

import androidx.compose.ui.platform.Clipboard

/** Writes plain text. Used for cross-block copy, which happens outside any text field. */
expect suspend fun writeClipboardText(clipboard: Clipboard, text: String)

/** Reads plain text, or null if the clipboard is empty, holds no text, or access was denied. */
expect suspend fun readClipboardText(clipboard: Clipboard): String?

/**
 * Whether the clipboard holds text, for enabling a menu's Paste; null when that cannot be known without asking the
 * user (the web, where reading needs a permission prompt): Paste then stays enabled.
 */
expect suspend fun clipboardHasText(clipboard: Clipboard): Boolean?
