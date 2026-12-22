@file:OptIn(ExperimentalWasmJsInterop::class)

package io.hiki.app.platform

/**
 * The browser starts its autoscroll on a middle-button press (and would take the drag from the canvas, which pans
 * with it). A capturing `mousedown` listener cancels that default for the middle button only; pointer events still
 * reach the app. Installed once.
 */
private fun installMiddleClickGuard(): Unit = js(
    """{
        if (!window.__hikiMiddleClickGuard) {
            window.__hikiMiddleClickGuard = true;
            document.addEventListener('mousedown', (event) => { if (event.button === 1) event.preventDefault(); }, true);
        }
    }""",
)

internal actual fun preventMiddleClickAutoscroll() = installMiddleClickGuard()
