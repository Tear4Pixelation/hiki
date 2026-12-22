package io.hiki.server

/** The JVM build doesn't run as a systemd service (and the JDK has no unix datagram sockets): nothing is sent. */
internal actual fun sendNotifyDatagram(address: ByteArray, message: String): String? = null
