package io.hiki.app.platform

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/**
 * Android 13+: a callback on the window's [OnBackInvokedDispatcher] at default priority (the settings dialog's overlay
 * callback still comes first). Older versions keep the system's Back (leaving the app).
 */
@Composable
internal actual fun NavigationBackHandler(enabled: Boolean, onBack: () -> Unit) {
    val currentBack = rememberUpdatedState(onBack)
    val activity = LocalContext.current.findActivity()
    DisposableEffect(enabled, activity) {
        if (!enabled || activity == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return@DisposableEffect onDispose { }
        val dispatcher = activity.onBackInvokedDispatcher
        val callback = OnBackInvokedCallback { currentBack.value() }
        dispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback)
        onDispose { dispatcher.unregisterOnBackInvokedCallback(callback) }
    }
}
