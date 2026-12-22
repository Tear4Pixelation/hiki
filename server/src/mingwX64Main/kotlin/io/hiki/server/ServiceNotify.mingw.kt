package io.hiki.server

/** Windows has no systemd: nothing is sent. */
internal actual fun sendNotifyDatagram(address: ByteArray, message: String): String? = null
