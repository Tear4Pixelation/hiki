package io.hiki.server

import kotlin.native.runtime.GC
import kotlin.native.runtime.NativeRuntimeApi

/** The Windows CRT heap has no per-thread arenas to cap. */
actual fun tuneRuntime() = Unit

@OptIn(NativeRuntimeApi::class)
actual fun releaseUnusedMemory() {
    // Pages a collection finds empty are unmapped at the start of the next one, so collect twice.
    repeat(2) { GC.collect() }
}

actual fun defaultDataDirectory(): String = windowsDataDirectory(environmentVariable("APPDATA"))

/** Windows has no POSIX modes; `%APPDATA%` is already private to the user by its ACL. */
actual fun restrictToOwner(path: String, isDirectory: Boolean) = Unit

/** Windows `SO_REUSEADDR` would let a second listener take a port that is in use. */
actual val reusesListenAddress: Boolean = false

/** Not looked up on Windows; the web app comes from `HIKI_WEB_DIR`. */
actual fun executablePath(): String? = null
