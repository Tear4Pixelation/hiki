package io.hiki.app.platform

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.Dp

/** The keyboard's height above the home indicator, whose strip [platformSafeArea] already keeps free. */
@Composable
internal actual fun onScreenKeyboardBottomInset(): Dp =
    WindowInsets.ime.exclude(WindowInsets.navigationBars).asPaddingValues().calculateBottomPadding()

internal actual val showsKeyboardFromTap: Boolean = false

internal actual fun holdKeyboardForTap() = Unit

internal actual val imeDebugEnabled: Boolean = false

internal actual fun imeDebugLog(message: String) = Unit
