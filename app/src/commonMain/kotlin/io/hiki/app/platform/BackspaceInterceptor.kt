package io.hiki.app.platform

/**
 * Lets the editor see Backspace before the platform's text input does.
 *
 * Needed on web only: Compose for web applies Backspace through the browser's `beforeinput` event and
 * does not forward the `keydown` to Compose key handlers (JetBrains issue CMP-8773). At offset 0 there
 * is nothing to delete, so the editor would never learn that it should merge with the previous block.
 *
 * [handler] returns true if it handled the key; the platform event is then cancelled.
 * Returns a function that removes the interceptor. No-op on platforms that deliver the key event.
 */
expect fun installBackspaceInterceptor(handler: () -> Boolean): () -> Unit
