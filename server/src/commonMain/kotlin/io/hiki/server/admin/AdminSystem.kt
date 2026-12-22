package io.hiki.server.admin

import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readString

/** The file system holding a path: its size and what an unprivileged process may still write. */
internal data class DiskSpace(val total: Long, val free: Long) {
    val usedPercent: Int get() = if (total <= 0) 0 else (((total - free).toDouble() / total) * 100).toInt().coerceIn(0, 100)
}

/** The disk of [path] (`statvfs` on Linux, `File.totalSpace` on the JVM), or null where it can't be read. */
internal expect fun diskSpaceOf(path: String): DiskSpace?

/** The process's memory, as the Overview's "Memory (RSS)" tile shows it (Linux `/proc`; null elsewhere). */
internal data class ProcessMemory(val residentBytes: Long, val totalBytes: Long?)

internal object ProcessInfo {
    /** VmRSS of this process and MemTotal of the machine, from `/proc` (JVM and native on Linux). */
    fun memory(): ProcessMemory? {
        val resident = kilobytesFrom("/proc/self/status", "VmRSS:") ?: return null
        return ProcessMemory(resident * 1024, kilobytesFrom("/proc/meminfo", "MemTotal:")?.times(1024))
    }

    private fun kilobytesFrom(file: String, key: String): Long? = runCatching {
        val path = Path(file)
        if (!SystemFileSystem.exists(path)) return null
        val text = SystemFileSystem.source(path).buffered().use { it.readString() }
        text.lineSequence().firstOrNull { it.startsWith(key) }?.removePrefix(key)?.trim()?.removeSuffix("kB")?.trim()?.toLongOrNull()
    }.getOrNull()
}
