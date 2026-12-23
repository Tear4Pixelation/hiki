package io.hiki.app.platform

import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

@Composable
internal actual fun onScreenKeyboardBottomInset(): Dp = 0.dp

internal actual val showsKeyboardFromTap: Boolean = false

internal actual fun holdKeyboardForTap() = Unit

internal actual val imeDebugEnabled: Boolean = false

internal actual fun imeDebugLog(message: String) = Unit

@Composable
internal actual fun isExternalKeyboardConnected(): Boolean = false
