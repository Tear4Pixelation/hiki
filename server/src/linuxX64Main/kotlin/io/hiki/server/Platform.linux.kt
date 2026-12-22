package io.hiki.server

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.readBytes
import platform.posix.readlink
import platform.linux.M_ARENA_MAX
import platform.linux.malloc_trim
import platform.linux.mallopt
import platform.posix.chmod
import kotlin.native.runtime.GC
import kotlin.native.runtime.NativeRuntimeApi

/**
 * glibc gives every thread that calls malloc (SQLite, cinterop buffers) its own arena, up to 8 per core, and
 * keeps their freed memory. CIO runs on up to 64 Dispatchers.IO threads, so under load that added ~30 MB RSS.
 */
private const val MALLOC_ARENAS = 2

@OptIn(ExperimentalForeignApi::class)
actual fun tuneRuntime() {
    mallopt(M_ARENA_MAX, MALLOC_ARENAS)
}

@OptIn(ExperimentalForeignApi::class, NativeRuntimeApi::class)
actual fun releaseUnusedMemory() {
    // Pages a collection finds empty are unmapped at the start of the next one, so collect twice.
    repeat(2) { GC.collect() }
    malloc_trim(0u)
}

actual fun defaultDataDirectory(): String =
    linuxDataDirectory(environmentVariable("XDG_DATA_HOME"), environmentVariable("HOME"))

@OptIn(ExperimentalForeignApi::class)
actual fun restrictToOwner(path: String, isDirectory: Boolean) {
    val mode = if (isDirectory) "700".toUInt(8) else "600".toUInt(8)
    check(chmod(path, mode) == 0) { "chmod failed for $path" }
}

actual val reusesListenAddress: Boolean = true

@OptIn(ExperimentalForeignApi::class)
actual fun executablePath(): String? = memScoped {
    val capacity = 4096
    val buffer = allocArray<ByteVar>(capacity)
    val length = readlink("/proc/self/exe", buffer, (capacity - 1).convert())
    if (length <= 0) null else buffer.readBytes(length.toInt()).decodeToString()
}
