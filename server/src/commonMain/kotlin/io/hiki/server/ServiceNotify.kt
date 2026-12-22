package io.hiki.server

/**
 * systemd's readiness notification (`sd_notify(3)`, deploy.md §8): once migrations, the pre-update backup and the
 * listener are done, `READY=1` goes to the datagram socket in `$NOTIFY_SOCKET`. With `Type=notify` (hiki.service) or
 * Quadlet's `Notify=true`, a server that exits before that counts as a failed start, so `podman auto-update` rolls
 * the update back. Without `$NOTIFY_SOCKET` (a terminal, compose) nothing is sent. A failure is logged and never
 * stops the server.
 */
internal fun notifyServiceReady(status: String, log: (String) -> Unit = ::println) {
    val socket = environmentVariable("NOTIFY_SOCKET") ?: return
    val address = notifySocketAddress(socket)
    if (address == null) {
        log("hiki-server: NOTIFY_SOCKET is not a unix socket path ('$socket'); readiness not sent")
        return
    }
    sendNotifyDatagram(address, readyMessage(status))?.let { problem -> log("hiki-server: readiness not sent to $socket: $problem") }
}

/** The `sd_notify` message: `READY=1` and a one-line `STATUS=`. */
internal fun readyMessage(status: String): String = "READY=1\nSTATUS=${status.replace('\n', ' ')}"

/**
 * The `sun_path` bytes of [socket]: an absolute path as is, an abstract name (`@name`) with a leading NUL instead of
 * the `@`; null for anything else (`vsock:` and relative paths are not supported) or a name too long for `sun_path`.
 */
internal fun notifySocketAddress(socket: String): ByteArray? {
    val bytes = when {
        socket.startsWith("/") -> socket.encodeToByteArray()
        socket.startsWith("@") && socket.length > 1 -> byteArrayOf(0) + socket.substring(1).encodeToByteArray()
        else -> return null
    }
    // sun_path is 108 bytes on Linux; a path needs room for its terminating NUL.
    return bytes.takeIf { it.size < SUN_PATH_SIZE }
}

private const val SUN_PATH_SIZE = 108

/**
 * Sends [message] as one datagram to the unix socket whose `sun_path` is [address] (exactly those bytes; an abstract
 * name starts with NUL). Returns null when sent, else what went wrong. No-op (null) where there is no systemd.
 */
internal expect fun sendNotifyDatagram(address: ByteArray, message: String): String?
