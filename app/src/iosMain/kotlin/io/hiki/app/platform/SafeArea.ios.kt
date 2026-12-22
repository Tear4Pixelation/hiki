package io.hiki.app.platform

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/** Without the keyboard: the editor makes room for it itself ([onScreenKeyboardBottomInset]). */
@Composable
internal actual fun Modifier.platformSafeArea(): Modifier =
    background(MaterialTheme.colorScheme.surface).windowInsetsPadding(WindowInsets.safeDrawing.exclude(WindowInsets.ime))
