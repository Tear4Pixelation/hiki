package io.hiki.app.platform

import androidx.compose.ui.input.pointer.PointerIcon
import io.hiki.app.properties.CalendarDate
import io.hiki.app.sidebar.InputKind

/**
 * The device's primary input: [InputKind.Touch] on Android and on web when the primary pointer is
 * coarse (`(pointer: coarse)`), [InputKind.Pointer] otherwise. Read once at start-up.
 */
internal expect fun primaryInputKind(): InputKind

/** Horizontal-resize cursor for the rail's drag handle. */
internal expect val horizontalResizePointerIcon: PointerIcon

/** True on macOS (and Apple devices on web): shortcuts are labelled with ⌘ instead of Ctrl. */
internal expect fun isApplePlatform(): Boolean

/** True in a browser (the web app): Chrome keeps Ctrl+Shift+M there, so comments show Ctrl+Alt+M. */
internal expect fun isWebPlatform(): Boolean

/** Keeps the browser's middle-button autoscroll off (the canvas pans with a middle-button drag); elsewhere nothing. */
internal expect fun preventMiddleClickAutoscroll()

/**
 * The system's "reduce motion" setting (web: `prefers-reduced-motion: reduce`; Android: animator duration scale 0).
 * Desktop has no portable setting and reports false. Read when a page's properties are shown.
 */
internal expect fun prefersReducedMotion(): Boolean

/** Today in the device's time zone (the date picker's "Today" and its outlined day). */
internal expect fun localToday(): CalendarDate

/** Milliseconds until the next local midnight (the database engine's `today()` is refreshed then, D4.7). */
internal expect fun millisUntilLocalMidnight(): Long

/**
 * Web: whether the focused text field also has the browser's focus, through Compose's hidden DOM input (its text input
 * session). Compose can give a field its focus without starting one, and then typed keys reach nothing (the find bar
 * opened by Ctrl+F after a click in the sidebar). True elsewhere, and on the web while the page itself isn't focused.
 */
internal expect fun textInputHasDomFocus(): Boolean

/** Web: gives the browser's focus to Compose's canvas (before a field takes the focus again). Elsewhere nothing. */
internal expect fun focusComposeCanvas()

/**
 * Web: from now on, key presses (typed characters, Backspace, Enter, arrows, Ctrl/Cmd+A; not other shortcuts or Alt
 * keys) are kept in order instead of reaching anything, until [takeHeldFieldKeys] (the field is ready to type) or, at
 * the latest, 1.5 s later, when they are replayed to the page. Used while a text field's input session starts, so keys
 * typed right after Ctrl+F are not lost. Elsewhere nothing: keys wait in the window's queue.
 */
internal expect fun startFieldKeyHold()

/** Ends a [startFieldKeyHold] hold and returns the kept keys, oldest first (empty when none, and off the web). */
internal expect fun takeHeldFieldKeys(): List<HeldKey>

/** Web: sends [keys] to Compose's canvas as key presses, for the focused element to handle. Elsewhere nothing. */
internal expect fun replayKeysToPage(keys: List<HeldKey>)
