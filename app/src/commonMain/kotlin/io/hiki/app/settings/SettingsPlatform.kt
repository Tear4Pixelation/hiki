package io.hiki.app.settings

import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Composable

/** True where the platform has wallpaper colours (Android 12 and later). */
internal expect fun supportsDynamicColor(): Boolean

/** The platform's dynamic colour scheme (Android 12+: from the wallpaper), or null where there is none. */
@Composable
internal expect fun dynamicColorSchemeOrNull(dark: Boolean): ColorScheme?

/**
 * The system back gesture while [enabled] (Android; desktop and web use Esc). [onProgress] follows a predictive back
 * gesture from 0 to 1 (Android 14+), [onCancel] ends it without going back, [onBack] goes back.
 */
@Composable
internal expect fun SystemBackHandler(enabled: Boolean, onProgress: (Float) -> Unit, onCancel: () -> Unit, onBack: () -> Unit)

/**
 * True where Ctrl+= / Ctrl+− / Ctrl+0 change the interface scale (desktop); the browser keeps them for its zoom and
 * Android has no window hook for them, so there only the setting and the command palette do.
 */
internal expect fun hasInterfaceScaleKeys(): Boolean

/** True on platforms with a soft keyboard's autocorrect (Android): Settings → Editing shows "Autocorrect". */
internal expect fun supportsAutocorrect(): Boolean

/**
 * The platform locale's medium date for a calendar day ("17 Nov 2026" in en-GB, "17.11.2026" in de, "Nov 17, 2026" in
 * en-US): Date format "System". Null where the platform has none.
 */
internal expect fun platformMediumDate(year: Int, month: Int, day: Int): String?

/** True when the platform writes 24-hour times (Android: the system's 24-hour setting; elsewhere the locale's). */
internal expect fun platformUses24HourTime(): Boolean
