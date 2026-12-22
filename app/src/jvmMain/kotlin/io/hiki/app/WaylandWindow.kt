package io.hiki.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.awt.ComposePanel
import io.hiki.app.shell.ShellShortcuts
import io.hiki.app.shell.shellShortcutFor
import io.hiki.app.sync.AppVisibility
import java.awt.GraphicsEnvironment
import java.awt.KeyEventDispatcher
import java.awt.KeyboardFocusManager
import java.awt.event.KeyEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.io.File
import javax.swing.JFrame
import javax.swing.SwingUtilities
import javax.swing.WindowConstants

/**
 * Native Wayland (README.md, Build and run): on a JetBrains Runtime that has the Wayland toolkit (WLToolkit), under a
 * Wayland session, the app runs as a Wayland client instead of through XWayland, so tiling compositors resize it at
 * once and its input follows the compositor's real outputs (XWayland can hold a stale screen size and drop clicks
 * below it, 2026-11-26). HIKI_X11=1 opts out. Without Vulkan, [main] restarts it on X11 ([waylandRendersOnGpu]).
 * Must run before anything touches AWT: the toolkit is chosen on first use.
 */
internal fun enableWaylandIfAvailable(): Boolean {
    // (The JBR presets awt.toolkit.name to XToolkit, so the property itself says nothing about a choice.)
    val runtimeHasWayland = File(System.getProperty("java.home"), "lib/libawt_wlawt.so").exists()
    if (System.getenv("WAYLAND_DISPLAY") == null || System.getenv("HIKI_X11") != null || !runtimeHasWayland) return false
    System.setProperty("awt.toolkit.name", "WLToolkit")
    // Compose's own window can't render on WLToolkit (Skiko: "Can't lock DrawingSurface"); a ComposePanel drawing
    // through Swing graphics can.
    System.setProperty("compose.swing.render.on.graphics", "true")
    // Each frame then goes Skia (GPU) -> pixels -> Swing graphics -> window. Without Vulkan that last step is software
    // blitting into shared memory and animations stutter (2026-11-19: visibly worse than X11); the JBR's Vulkan
    // pipeline does it on the GPU. HIKI_VULKAN=0 leaves it off.
    if (System.getenv("HIKI_VULKAN") != "0") System.setProperty("sun.java2d.vulkan", "true")
    return true
}

/**
 * Whether Swing graphics on WLToolkit run on the JBR's Vulkan pipeline. The JBR silently falls back to software
 * (`WLSMGraphicsConfig`) when Vulkan is off or fails to start (no driver, no device); with it the screen's
 * configuration implements `sun.java2d.vulkan.VKGraphicsConfig`. Starts AWT.
 */
internal fun waylandRendersOnGpu(): Boolean {
    val configuration = GraphicsEnvironment.getLocalGraphicsEnvironment().defaultScreenDevice.defaultConfiguration
    return generateSequence<Class<*>>(configuration.javaClass) { it.superclass }
        .flatMap { it.interfaces.asSequence() }
        .any { it.name == "sun.java2d.vulkan.VKGraphicsConfig" }
}

/**
 * Starts the installed app again on X11 (HIKI_X11=1, so it can't loop), for a Wayland session whose toolkit came up
 * without GPU rendering: AWT is already running, so the toolkit can't change in this process. Through the jpackage
 * launcher (`jpackage.app-path`); the app takes no arguments. False outside a packaged app or if the start failed; the
 * caller then stays on Wayland.
 */
internal fun relaunchOnX11(): Boolean {
    val launcher = System.getProperty("jpackage.app-path")?.takeIf { File(it).canExecute() } ?: return false
    return runCatching {
        ProcessBuilder(launcher).inheritIO()
            .apply {
                environment()["HIKI_X11"] = "1"
                // The launcher's mark for its own re-exec stage; inherited, the new launcher skips straight to a bare
                // JVM without the app's main class ("Usage: java ...").
                environment().remove("_JPACKAGE_LAUNCHER")
            }
            .start()
    }.isSuccess
}

/**
 * The app's window on Wayland: a JFrame holding a ComposePanel, with what `Window {}` gives the X11 path (title,
 * 1200x800, close request, window-level shortcuts, minimized -> [AppVisibility]).
 */
@Composable
internal fun WaylandWindow(
    title: String,
    onCloseRequest: () -> Unit,
    shortcuts: ShellShortcuts,
    content: @Composable () -> Unit,
) {
    val currentContent by rememberUpdatedState(content)
    val currentOnCloseRequest by rememberUpdatedState(onCloseRequest)
    val frame = remember { JFrame(title) }
    if (System.getenv("HIKI_DEBUG_WINDOW") != null) WindowSizeLog(frame)
    DisposableEffect(frame) {
        val panel = ComposePanel()
        panel.setContent { currentContent() }
        frame.defaultCloseOperation = WindowConstants.DO_NOTHING_ON_CLOSE
        frame.addWindowListener(object : WindowAdapter() {
            override fun windowClosing(event: WindowEvent) = currentOnCloseRequest()
            // A28: a minimized window withdraws the user's presence (ui-presence.md question 6).
            override fun windowIconified(event: WindowEvent) = AppVisibility.report(false)
            override fun windowDeiconified(event: WindowEvent) = AppVisibility.report(true)
        })
        // Undo/redo work whatever has focus: the window sees every key event before focus dispatch.
        val shortcutDispatcher = KeyEventDispatcher { event ->
            SwingUtilities.getWindowAncestor(event.component) == frame && dispatchShellShortcut(event, shortcuts)
        }
        val focusManager = KeyboardFocusManager.getCurrentKeyboardFocusManager()
        focusManager.addKeyEventDispatcher(shortcutDispatcher)
        frame.contentPane.add(panel)
        frame.setSize(1200, 800)
        frame.setLocationRelativeTo(null)
        frame.isVisible = true
        onDispose {
            focusManager.removeKeyEventDispatcher(shortcutDispatcher)
            frame.dispose()
        }
    }
}

/** [ShellShortcuts.dispatch] for an AWT key event (key down only); true if a shortcut used it. */
private fun dispatchShellShortcut(event: KeyEvent, shortcuts: ShellShortcuts): Boolean {
    if (event.id != KeyEvent.KEY_PRESSED) return false
    val letter = when (event.keyCode) {
        KeyEvent.VK_Z -> 'z'
        KeyEvent.VK_Y -> 'y'
        KeyEvent.VK_D -> 'd'
        KeyEvent.VK_K -> 'k'
        KeyEvent.VK_COMMA -> ','
        KeyEvent.VK_F -> 'f'
        KeyEvent.VK_S -> 's'
        KeyEvent.VK_SLASH -> '/'
        KeyEvent.VK_EQUALS, KeyEvent.VK_PLUS, KeyEvent.VK_ADD -> '='
        KeyEvent.VK_MINUS, KeyEvent.VK_SUBTRACT -> '-'
        KeyEvent.VK_0, KeyEvent.VK_NUMPAD0 -> '0'
        else -> return false
    }
    val shortcut = shellShortcutFor(letter, event.isControlDown || event.isMetaDown, event.isShiftDown, event.isAltDown)
    return shortcut != null && shortcuts.dispatch(shortcut)
}
