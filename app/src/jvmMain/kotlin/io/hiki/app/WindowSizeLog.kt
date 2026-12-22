package io.hiki.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.window.WindowState
import java.awt.Window
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import javax.swing.RootPaneContainer

/**
 * DEBUG (HIKI_DEBUG_WINDOW=1): logs to stderr what size AWT reports for the window, the content pane and Compose's
 * window state (none on the Wayland path), with a timestamp, to see whether a tiling window manager's resize reaches
 * Java (and when).
 */
@Composable
internal fun WindowSizeLog(window: Window, windowState: WindowState? = null) {
    val content = (window as RootPaneContainer).contentPane
    fun log(event: String) {
        System.err.println(
            "%tT.%<tL %-18s window %dx%d content %dx%d state %s focused=%b".format(
                System.currentTimeMillis(), event, window.width, window.height, content.width, content.height,
                windowState?.size, window.isFocused,
            ),
        )
    }
    DisposableEffect(window) {
        val componentListener = object : ComponentAdapter() {
            override fun componentResized(event: ComponentEvent) = log("awt resized")
            override fun componentMoved(event: ComponentEvent) = log("awt moved")
        }
        val contentListener = object : ComponentAdapter() {
            override fun componentResized(event: ComponentEvent) = log("content resized")
        }
        val focusListener = object : WindowAdapter() {
            override fun windowGainedFocus(event: WindowEvent) = log("focus gained")
            override fun windowLostFocus(event: WindowEvent) = log("focus lost")
        }
        window.addComponentListener(componentListener)
        content.addComponentListener(contentListener)
        window.addWindowFocusListener(focusListener)
        log("start")
        onDispose {
            window.removeComponentListener(componentListener)
            content.removeComponentListener(contentListener)
            window.removeWindowFocusListener(focusListener)
        }
    }
    if (windowState != null) {
        LaunchedEffect(windowState) {
            snapshotFlow { windowState.size }.collect { log("state size") }
        }
    }
}
