package io.hiki.app.settings

import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Composable

internal actual fun supportsDynamicColor(): Boolean = false

@Composable
internal actual fun dynamicColorSchemeOrNull(dark: Boolean): ColorScheme? = null

@Composable
internal actual fun SystemBackHandler(enabled: Boolean, onProgress: (Float) -> Unit, onCancel: () -> Unit, onBack: () -> Unit) = Unit

internal actual fun supportsAutocorrect(): Boolean = false

internal actual fun hasInterfaceScaleKeys(): Boolean = true

/** The default format locale's medium date (java.time, CLDR). */
internal actual fun platformMediumDate(year: Int, month: Int, day: Int): String? = runCatching {
    java.time.LocalDate.of(year, month, day).format(
        java.time.format.DateTimeFormatter.ofLocalizedDate(java.time.format.FormatStyle.MEDIUM)
            .withLocale(java.util.Locale.getDefault(java.util.Locale.Category.FORMAT)),
    )
}.getOrNull()

/** True when the default format locale's short time pattern has no AM/PM field. */
internal actual fun platformUses24HourTime(): Boolean = runCatching {
    val pattern = java.time.format.DateTimeFormatterBuilder.getLocalizedDateTimePattern(
        null, java.time.format.FormatStyle.SHORT, java.time.chrono.IsoChronology.INSTANCE,
        java.util.Locale.getDefault(java.util.Locale.Category.FORMAT),
    )
    'a' !in pattern && 'h' !in pattern && 'K' !in pattern && 'B' !in pattern
}.getOrDefault(true)
