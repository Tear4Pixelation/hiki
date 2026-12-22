package io.hiki.app.platform

/** Desktop delivers Backspace to Compose key handlers; nothing to intercept. */
actual fun installBackspaceInterceptor(handler: () -> Boolean): () -> Unit = {}
