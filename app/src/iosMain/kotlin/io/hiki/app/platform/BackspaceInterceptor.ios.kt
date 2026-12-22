package io.hiki.app.platform

// Not verified on a device yet (docs/ios.md): Backspace at the start of a block, on the on-screen keyboard.
actual fun installBackspaceInterceptor(handler: () -> Boolean): () -> Unit = {}
