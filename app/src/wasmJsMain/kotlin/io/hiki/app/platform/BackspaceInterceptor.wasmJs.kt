@file:OptIn(ExperimentalWasmJsInterop::class)

package io.hiki.app.platform

// Capture-phase listener on the document: runs before Compose's listener on its hidden input element.
private fun addBackspaceListener(handler: () -> Boolean): JsAny = js(
    """{
        const listener = (event) => {
            if (event.key !== 'Backspace' || event.isComposing) return;
            if (event.ctrlKey || event.metaKey || event.altKey || event.shiftKey) return;
            if (handler()) {
                event.preventDefault();
                event.stopImmediatePropagation();
            }
        };
        document.addEventListener('keydown', listener, true);
        return listener;
    }""",
)

private fun removeBackspaceListener(listener: JsAny): Unit = js("document.removeEventListener('keydown', listener, true)")

actual fun installBackspaceInterceptor(handler: () -> Boolean): () -> Unit {
    val listener = addBackspaceListener(handler)
    return { removeBackspaceListener(listener) }
}
