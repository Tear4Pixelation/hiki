package io.hiki.app.platform

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.ime
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.Dp
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.GameController.GCKeyboard
import platform.GameController.GCKeyboardDidConnectNotification
import platform.GameController.GCKeyboardDidDisconnectNotification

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

@Composable
internal actual fun isExternalKeyboardConnected(): Boolean {
    var connected by remember { mutableStateOf(GCKeyboard.coalescedKeyboard != null) }
    DisposableEffect(Unit) {
        val center = NSNotificationCenter.defaultCenter
        val observers = listOf(GCKeyboardDidConnectNotification, GCKeyboardDidDisconnectNotification).map { name ->
            center.addObserverForName(name, `object` = null, queue = NSOperationQueue.mainQueue) { _ ->
                connected = GCKeyboard.coalescedKeyboard != null
            }
        }
        onDispose { observers.forEach(center::removeObserver) }
    }
    return connected
}
