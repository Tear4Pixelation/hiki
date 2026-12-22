package io.hiki.app.platform

import androidx.compose.runtime.Composable

@Composable
internal actual fun NavigationBackHandler(enabled: Boolean, onBack: () -> Unit) = Unit
