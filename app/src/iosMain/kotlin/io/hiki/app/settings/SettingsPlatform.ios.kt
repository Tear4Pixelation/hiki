package io.hiki.app.settings

import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Composable
import platform.Foundation.NSCalendar
import platform.Foundation.NSCalendarIdentifierGregorian
import platform.Foundation.NSDateComponents
import platform.Foundation.NSDateFormatter
import platform.Foundation.NSDateFormatterMediumStyle
import platform.Foundation.NSDateFormatterNoStyle
import platform.Foundation.NSLocale
import platform.Foundation.currentLocale

internal actual fun supportsDynamicColor(): Boolean = false

@Composable
internal actual fun dynamicColorSchemeOrNull(dark: Boolean): ColorScheme? = null

/** No system Back on iOS; dialogs have their own close buttons. */
@Composable
internal actual fun SystemBackHandler(enabled: Boolean, onProgress: (Float) -> Unit, onCancel: () -> Unit, onBack: () -> Unit) = Unit

internal actual fun supportsAutocorrect(): Boolean = true

internal actual fun hasInterfaceScaleKeys(): Boolean = false

internal actual fun platformMediumDate(year: Int, month: Int, day: Int): String? {
    val components = NSDateComponents().apply {
        this.year = year.toLong()
        this.month = month.toLong()
        this.day = day.toLong()
        // Noon: a day whose midnight a daylight-saving change skips still exists.
        this.hour = 12
    }
    val date = NSCalendar(calendarIdentifier = NSCalendarIdentifierGregorian).dateFromComponents(components) ?: return null
    return NSDateFormatter().apply {
        dateStyle = NSDateFormatterMediumStyle
        timeStyle = NSDateFormatterNoStyle
    }.stringFromDate(date)
}

/** The `j` template is the hour as the user's locale and the system's 24-hour switch write it. */
internal actual fun platformUses24HourTime(): Boolean {
    val pattern = NSDateFormatter.dateFormatFromTemplate("j", options = 0u, locale = NSLocale.currentLocale) ?: return true
    return 'a' !in pattern && 'h' !in pattern && 'K' !in pattern && 'B' !in pattern
}
