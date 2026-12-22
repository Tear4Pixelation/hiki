package io.hiki.app.settings

import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Composable

internal actual fun supportsDynamicColor(): Boolean = false

@Composable
internal actual fun dynamicColorSchemeOrNull(dark: Boolean): ColorScheme? = null

@Composable
internal actual fun SystemBackHandler(enabled: Boolean, onProgress: (Float) -> Unit, onCancel: () -> Unit, onBack: () -> Unit) = Unit

internal actual fun supportsAutocorrect(): Boolean = false

internal actual fun hasInterfaceScaleKeys(): Boolean = false

internal actual fun platformMediumDate(year: Int, month: Int, day: Int): String? = browserMediumDate(year, month, day)

internal actual fun platformUses24HourTime(): Boolean = browserUses24HourTime()

/** The browser locale's medium date (`Intl`), for the UTC day. */
private fun browserMediumDate(year: Int, month: Int, day: Int): String =
    js("new Date(Date.UTC(year, month - 1, day)).toLocaleDateString(undefined, { year: 'numeric', month: 'short', day: 'numeric', timeZone: 'UTC' })")

/** True when the browser locale's hour cycle is h23 or h24. */
private fun browserUses24HourTime(): Boolean =
    js("['h23', 'h24'].indexOf(new Intl.DateTimeFormat(undefined, { hour: 'numeric' }).resolvedOptions().hourCycle) >= 0")
