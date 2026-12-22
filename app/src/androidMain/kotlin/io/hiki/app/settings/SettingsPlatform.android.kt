package io.hiki.app.settings

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.window.BackEvent
import android.window.OnBackAnimationCallback
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext

internal actual fun supportsDynamicColor(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

@Composable
internal actual fun dynamicColorSchemeOrNull(dark: Boolean): ColorScheme? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
    val context = LocalContext.current
    return if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/**
 * Android 13+: a callback on the window's [OnBackInvokedDispatcher] at overlay priority, ahead of the activity's own
 * (Android 14+ gets the gesture's progress for the predictive animation). Older versions deliver the Back key, which
 * the settings dialog handles in its key handler.
 */
@Composable
internal actual fun SystemBackHandler(enabled: Boolean, onProgress: (Float) -> Unit, onCancel: () -> Unit, onBack: () -> Unit) {
    val currentProgress = rememberUpdatedState(onProgress)
    val currentCancel = rememberUpdatedState(onCancel)
    val currentBack = rememberUpdatedState(onBack)
    val activity = LocalContext.current.findActivity()
    DisposableEffect(enabled, activity) {
        if (!enabled || activity == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return@DisposableEffect onDispose { }
        val dispatcher = activity.onBackInvokedDispatcher
        val callback: OnBackInvokedCallback = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            object : OnBackAnimationCallback {
                override fun onBackStarted(backEvent: BackEvent) = currentProgress.value(0f)

                override fun onBackProgressed(backEvent: BackEvent) = currentProgress.value(backEvent.progress)

                override fun onBackCancelled() = currentCancel.value()

                override fun onBackInvoked() = currentBack.value()
            }
        } else {
            OnBackInvokedCallback { currentBack.value() }
        }
        dispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_OVERLAY, callback)
        onDispose { dispatcher.unregisterOnBackInvokedCallback(callback) }
    }
}

internal actual fun supportsAutocorrect(): Boolean = true

internal actual fun hasInterfaceScaleKeys(): Boolean = false

/** The system's 24-hour setting (`DateFormat.is24HourFormat`), set when the app starts; null: the locale decides. */
@Volatile
internal var androidUses24HourTime: Boolean? = null

internal actual fun platformMediumDate(year: Int, month: Int, day: Int): String? = runCatching {
    java.time.LocalDate.of(year, month, day).format(
        java.time.format.DateTimeFormatter.ofLocalizedDate(java.time.format.FormatStyle.MEDIUM).withLocale(java.util.Locale.getDefault()),
    )
}.getOrNull()

internal actual fun platformUses24HourTime(): Boolean = androidUses24HourTime ?: runCatching {
    val pattern = java.time.format.DateTimeFormatterBuilder.getLocalizedDateTimePattern(
        null, java.time.format.FormatStyle.SHORT, java.time.chrono.IsoChronology.INSTANCE, java.util.Locale.getDefault(),
    )
    'a' !in pattern && 'h' !in pattern && 'K' !in pattern
}.getOrDefault(true)
