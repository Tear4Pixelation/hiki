package io.hiki.app.platform

import androidx.compose.runtime.Composable

/** iOS has no system Back button; the edge swipe isn't wired up yet (docs/ios.md). */
@Composable
internal actual fun NavigationBackHandler(enabled: Boolean, onBack: () -> Unit) = Unit
