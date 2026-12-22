package io.hiki.app.platform

/** Android delivers hardware Backspace to Compose key handlers; nothing to intercept. */
actual fun installBackspaceInterceptor(handler: () -> Boolean): () -> Unit = {}
