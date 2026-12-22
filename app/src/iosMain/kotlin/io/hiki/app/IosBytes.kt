@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)

package io.hiki.app

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.allocArrayOf
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.usePinned
import platform.Foundation.NSData
import platform.Foundation.create
import platform.posix.memcpy

internal fun NSData.toByteArray(): ByteArray {
    val size = length.toInt()
    if (size == 0) return ByteArray(0)
    return ByteArray(size).also { target -> target.usePinned { pinned -> memcpy(pinned.addressOf(0), bytes, length) } }
}

/** A copy: the array may change or be collected afterwards. */
internal fun ByteArray.toNSData(): NSData = memScoped { NSData.create(bytes = allocArrayOf(this@toNSData), length = size.toULong()) }
