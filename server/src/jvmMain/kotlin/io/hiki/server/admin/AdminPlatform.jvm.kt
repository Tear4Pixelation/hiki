package io.hiki.server.admin

import java.io.File
import java.time.Instant
import java.time.ZoneId

internal actual fun localUtcOffsetSeconds(epochSeconds: Long): Int =
    ZoneId.systemDefault().rules.getOffset(Instant.ofEpochSecond(epochSeconds)).totalSeconds

internal actual fun diskSpaceOf(path: String): DiskSpace? {
    val file = File(path)
    val total = file.totalSpace
    return if (total <= 0L) null else DiskSpace(total = total, free = file.usableSpace)
}
