package io.hiki.app.platform

import androidx.compose.runtime.Composable

/**
 * Android: while [enabled], the system Back (gesture or button) calls [onBack] instead of leaving the app; at default
 * priority, so overlays (Settings) still take it first. Elsewhere nothing (the desktop and web have their own inputs).
 */
@Composable
internal expect fun NavigationBackHandler(enabled: Boolean, onBack: () -> Unit)
