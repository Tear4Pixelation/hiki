package io.hiki.app.platform

/** The block field's key handler gets Backspace from [AppKeysTextInput], from both keyboards; nothing to intercept. */
actual fun installBackspaceInterceptor(handler: () -> Boolean): () -> Unit = {}
