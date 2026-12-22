package io.hiki.app.platform

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * iOS: keeps the app clear of the status bar, the notch and the home indicator, on the theme's surface colour (the
 * window itself reaches under them). The insets count as consumed inside. Elsewhere nothing: Android is left as it was.
 */
@Composable
internal expect fun Modifier.platformSafeArea(): Modifier
