package io.hiki.server.admin

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import platform.posix.localtime_r
import platform.linux.statvfs
import platform.posix.time_tVar
import platform.posix.tm

@OptIn(ExperimentalForeignApi::class)
internal actual fun localUtcOffsetSeconds(epochSeconds: Long): Int = memScoped {
    val time = alloc<time_tVar>()
    time.value = epochSeconds
    val broken = alloc<tm>()
    if (localtime_r(time.ptr, broken.ptr) == null) 0 else broken.tm_gmtoff.toInt()
}

@OptIn(ExperimentalForeignApi::class)
internal actual fun diskSpaceOf(path: String): DiskSpace? = memScoped {
    val stats = alloc<statvfs>()
    if (statvfs(path, stats.ptr) != 0) return@memScoped null
    val blockSize = stats.f_frsize.toLong()
    DiskSpace(total = stats.f_blocks.toLong() * blockSize, free = stats.f_bavail.toLong() * blockSize)
}
