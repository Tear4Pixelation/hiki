package io.hiki.app.platform

import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.Dp

/**
 * How much of the window's bottom the on-screen keyboard covers, for the docked formatting bar and the editor's
 * bottom padding on touch (docs/ui-formatting-bar.md: "docked above the keyboard"; docs/ime-web-research.md F3a/F3b).
 *
 * Web: the larger of Compose's `WindowInsets.ime` and Hiki's own value from `window.visualViewport`, which also follows
 * Safari's pan of the visual viewport (`scroll`), not only its `resize`. Desktop and Android: 0 (unchanged there).
 */
@Composable
internal expect fun onScreenKeyboardBottomInset(): Dp

/**
 * Web on iPadOS shows the keyboard only for a focus made during the user's tap, so a tap on the block already being
 * edited shows it from the tap handler itself (ime-web-research.md F2b). False where the platform needs no help.
 */
internal expect val showsKeyboardFromTap: Boolean

/**
 * Called during a touch tap that activates a block whose text field is composed only in the next frame: keeps the
 * on-screen keyboard up until that field takes the focus (ime-web-research.md F2c). No-op off the web.
 */
internal expect fun holdKeyboardForTap()

/** Whether the `?debugIme=1` keyboard overlay is on (web only; false elsewhere and by default). */
internal expect val imeDebugEnabled: Boolean

/** One line in the keyboard debug overlay. Callers check [imeDebugEnabled] first, so building [message] costs nothing when off. */
internal expect fun imeDebugLog(message: String)

/** Whether an external keyboard is connected, so that there is no on-screen keyboard to hide or show (iOS; else false). */
@Composable
internal expect fun isExternalKeyboardConnected(): Boolean
