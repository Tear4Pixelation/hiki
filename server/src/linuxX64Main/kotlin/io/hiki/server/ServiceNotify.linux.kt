package io.hiki.server

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.AF_UNIX
import platform.posix.MSG_NOSIGNAL
import platform.posix.SOCK_CLOEXEC
import platform.posix.SOCK_DGRAM
import platform.posix.close
import platform.posix.errno
import platform.posix.memset
import platform.posix.sa_family_tVar
import platform.posix.sendto
import platform.linux.sockaddr_un
import platform.posix.socket
import platform.posix.strerror

@OptIn(ExperimentalForeignApi::class)
internal actual fun sendNotifyDatagram(address: ByteArray, message: String): String? = memScoped {
    val descriptor = socket(AF_UNIX, SOCK_DGRAM or SOCK_CLOEXEC, 0)
    if (descriptor < 0) return@memScoped "socket: ${strerror(errno)?.toKString()}"
    try {
        val socketAddress = alloc<sockaddr_un>()
        memset(socketAddress.ptr, 0, sizeOf<sockaddr_un>().convert())
        socketAddress.sun_family = AF_UNIX.convert()
        address.forEachIndexed { i, byte -> socketAddress.sun_path[i] = byte }
        // An abstract name's length is exact (its bytes may be anything); a path's includes its terminating NUL.
        val pathLength = if (address.first() == 0.toByte()) address.size else address.size + 1
        val addressLength = sizeOf<sa_family_tVar>() + pathLength
        val payload = message.encodeToByteArray()
        val sent = payload.usePinned { pinned ->
            sendto(descriptor, pinned.addressOf(0), payload.size.convert(), MSG_NOSIGNAL, socketAddress.ptr.reinterpret(), addressLength.convert())
        }
        if (sent < 0) "sendto: ${strerror(errno)?.toKString()}" else null
    } finally {
        close(descriptor)
    }
}
