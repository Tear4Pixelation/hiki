package io.hiki.server

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ServiceNotifyTest {
    @Test
    fun pathIsUsedAsIs() {
        assertContentEquals("/run/user/1000/systemd/notify".encodeToByteArray(), notifySocketAddress("/run/user/1000/systemd/notify"))
    }

    @Test
    fun abstractNameGetsLeadingNul() {
        assertContentEquals(byteArrayOf(0) + "hiki/notify".encodeToByteArray(), notifySocketAddress("@hiki/notify"))
    }

    @Test
    fun unsupportedOrTooLongAddressesAreRefused() {
        assertNull(notifySocketAddress("relative/path"))
        assertNull(notifySocketAddress("vsock:2:1234"))
        assertNull(notifySocketAddress("@"))
        assertNull(notifySocketAddress(""))
        assertNull(notifySocketAddress("/" + "x".repeat(107)))
        assertEquals(107, notifySocketAddress("/" + "x".repeat(106))?.size)
    }

    @Test
    fun readyMessageHasOneStatusLine() {
        assertEquals("READY=1\nSTATUS=Serving on http://127.0.0.1:8090 now", readyMessage("Serving on http://127.0.0.1:8090\nnow"))
    }
}
