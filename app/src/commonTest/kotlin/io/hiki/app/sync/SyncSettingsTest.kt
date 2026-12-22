package io.hiki.app.sync

import io.hiki.app.data.InMemoryKeyValueStorage
import io.hiki.storage.SyncCredentials
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SyncSettingsTest {
    @Test
    fun aRemoteServerNeedsUrlAndToken() {
        val settings = SyncSettings.read(InMemoryKeyValueStorage(mapOf("serverUrl" to " https://hiki.example.com/ ", "token" to "secret")))
        assertEquals(SyncTarget("https://hiki.example.com", SyncCredentials.Bearer("secret")), settings.remoteTarget)
        assertNull(SyncSettings.read(InMemoryKeyValueStorage(mapOf("serverUrl" to "https://hiki.example.com"))).remoteTarget)
        assertNull(SyncSettings.read(InMemoryKeyValueStorage(mapOf("serverUrl" to "hiki.example.com", "token" to "secret"))).remoteTarget)
    }

    @Test
    fun embeddedServerSettings() {
        val settings = SyncSettings.read(InMemoryKeyValueStorage(mapOf("embeddedServerPort" to "19000", "webDirectory" to "/srv/hiki")))
        assertEquals(19000, settings.embeddedServerPort)
        assertEquals("/srv/hiki", settings.webDirectory)
        assertNull(SyncSettings.read(InMemoryKeyValueStorage(mapOf("embeddedServerPort" to "99999"))).embeddedServerPort)
        assertEquals(SyncSettings(), SyncSettings.read(InMemoryKeyValueStorage()))
    }

    @Test
    fun theTemplateSetsNothing() {
        val keys = SyncSettings.TEMPLATE.lines().filter { it.isNotBlank() && !it.startsWith("#") }
        assertTrue(keys.isEmpty(), "every line of the template is a comment: $keys")
    }
}
