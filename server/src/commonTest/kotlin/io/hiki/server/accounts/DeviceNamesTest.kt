package io.hiki.server.accounts

import kotlin.test.Test
import kotlin.test.assertEquals

class DeviceNamesTest {
    @Test
    fun aBareDeviceNameGetsTheHikiPrefix() {
        assertEquals("Hiki on jan-thinkpad", DeviceNames.appLabel("jan-thinkpad"))
    }

    @Test
    fun anAppSentNameIsNotPrefixedTwice() {
        assertEquals("Hiki on titan", DeviceNames.appLabel("Hiki on titan"))
        assertEquals("Hiki app", DeviceNames.appLabel("Hiki app"))
    }
}
