package io.hiki.server.admin

/** The Windows server build has no time-zone or disk-space query yet: UTC and "unknown". */
internal actual fun localUtcOffsetSeconds(epochSeconds: Long): Int = 0

internal actual fun diskSpaceOf(path: String): DiskSpace? = null
