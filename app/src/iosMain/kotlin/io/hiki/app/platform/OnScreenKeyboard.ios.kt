package io.hiki.app.platform

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.ime
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.Dp

/**
 * From the window's bottom edge, the home indicator's strip included: the editor subtracts what lies below it itself.
 * Leaving the strip out here too put the docked bar 34 dp (iPhone) or 20 dp (iPad) under the keyboard's top.
 */
@Composable
internal actual fun onScreenKeyboardBottomInset(): Dp = WindowInsets.ime.asPaddingValues().calculateBottomPadding()

internal actual val showsKeyboardFromTap: Boolean = false

internal actual fun holdKeyboardForTap() = Unit

internal actual val imeDebugEnabled: Boolean = false

internal actual fun imeDebugLog(message: String) = Unit
