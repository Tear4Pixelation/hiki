package io.hiki.server

import io.hiki.server.accounts.ClientAddresses
import io.hiki.server.accounts.setupLinkBlock
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** deploy.md "Quick start": the URL given once is stored; the environment overrides; the URL never changes silently. */
class StartupSettingsTest {
    private val dataDirectory = "/srv/hiki-data"

    private fun resolve(
        options: ServerOptions = ServerOptions(),
        environment: Map<String, String> = emptyMap(),
        stored: StoredSettings = StoredSettings(),
        bundledWeb: String? = null,
    ) = resolveServerConfig(options, { environment[it] }, { stored }, { dataDirectory }) { bundledWeb }

    @Test
    fun theOptionWinsOverTheEnvironmentWhichWinsOverTheStoredSettingWhichWinsOverTheDefault() {
        val stored = StoredSettings(url = "https://stored.example.com", port = 9001, host = "127.0.0.2")
        val environment = mapOf("HIKI_PUBLIC_ORIGIN" to "https://env.example.com/", "HIKI_PORT" to "9002", "HIKI_HOST" to "127.0.0.3")
        val options = ServerOptions(url = "https://option.example.com", port = 9003, host = "127.0.0.4")

        val fromOptions = resolve(options, environment, stored)
        assertEquals(Triple("https://option.example.com", 9003, "127.0.0.4"), Triple(fromOptions.publicOrigin, fromOptions.port, fromOptions.host))
        val fromEnvironment = resolve(ServerOptions(), environment, stored)
        assertEquals(Triple("https://env.example.com", 9002, "127.0.0.3"), Triple(fromEnvironment.publicOrigin, fromEnvironment.port, fromEnvironment.host))
        val fromStored = resolve(ServerOptions(), emptyMap(), stored)
        assertEquals(Triple("https://stored.example.com", 9001, "127.0.0.2"), Triple(fromStored.publicOrigin, fromStored.port, fromStored.host))
    }

    @Test
    fun theDefaultPortIs8090WithAUrlAndTheLocalPortWithout() {
        assertEquals(HOSTED_DEFAULT_PORT, resolve(stored = StoredSettings(url = "https://hiki.example.com")).port)
        assertEquals(8090, HOSTED_DEFAULT_PORT)
        val local = resolve()
        assertEquals(DEFAULT_PORT, local.port)
        assertNull(local.publicOrigin)
        assertEquals(DEFAULT_HOST, local.host)
        assertEquals(dataDirectory, local.dataDirectory)
        assertEquals("/other", resolve(ServerOptions(dataDirectory = "/other")).dataDirectory)
        assertEquals("/env", resolve(environment = mapOf("HIKI_DATA_DIR" to "/env")).dataDirectory)
    }

    @Test
    fun theWebAppNextToTheBinaryIsServedUnlessHikiWebDirSaysOtherwise() {
        assertEquals("/opt/hiki/web", resolve(bundledWeb = "/opt/hiki/web").webDirectory)
        assertEquals("/srv/web", resolve(environment = mapOf("HIKI_WEB_DIR" to "/srv/web"), bundledWeb = "/opt/hiki/web").webDirectory)
        assertNull(resolve().webDirectory)
    }

    @Test
    fun theLocalProxyIsTrustedOnlyWhenListeningOnLoopback() {
        assertEquals(setOf("127.0.0.1", "::1"), resolve().trustedProxies, "default host 127.0.0.1")
        assertEquals(setOf("127.0.0.1", "::1"), resolve(ServerOptions(host = "::1")).trustedProxies)
        assertEquals(emptySet(), resolve(ServerOptions(host = "0.0.0.0")).trustedProxies, "reachable from outside: nobody by default")
        assertEquals(emptySet(), resolve(ServerOptions(host = "192.168.1.5")).trustedProxies)
        assertEquals(setOf("10.0.0.0/8"), resolve(environment = mapOf("HIKI_TRUSTED_PROXIES" to " 10.0.0.0/8 ,")).trustedProxies)
        assertEquals(emptySet(), resolve(environment = mapOf("HIKI_TRUSTED_PROXIES" to "none")).trustedProxies)
        assertEquals(emptySet(), resolve(environment = mapOf("HIKI_TRUSTED_PROXIES" to "")).trustedProxies, "set but empty: nobody")
    }

    @Test
    fun anHttpUrlOnAPublicHostIsRefusedUnlessAllowed() {
        assertFailsWith<IllegalArgumentException> { resolve(environment = mapOf("HIKI_PUBLIC_ORIGIN" to "http://hiki.example.com")) }
        assertEquals("http://hiki.example.com",
            resolve(environment = mapOf("HIKI_PUBLIC_ORIGIN" to "http://hiki.example.com", "HIKI_ALLOW_INSECURE" to "1")).publicOrigin)
    }

    @Test
    fun theFirstUrlIsStoredTheSameAgainIsFineAndADifferentOneIsRefused() {
        val first = updateStoredSettings(StoredSettings(), ServerOptions(url = "https://hiki.example.com"))
        assertEquals(SettingsUpdate.Store(StoredSettings(url = "https://hiki.example.com")), first)
        val stored = StoredSettings(url = "https://hiki.example.com")
        assertEquals(SettingsUpdate.Unchanged, updateStoredSettings(stored, ServerOptions(url = "https://hiki.example.com")))
        assertEquals(SettingsUpdate.Unchanged, updateStoredSettings(stored, ServerOptions()))
        val refused = assertIs<SettingsUpdate.Refused>(updateStoredSettings(stored, ServerOptions(url = "https://other.example.com")))
        assertTrue("hiki-server set-url https://other.example.com" in refused.message, refused.message)
        assertEquals(
            SettingsUpdate.Store(stored.copy(port = 9000, host = "0.0.0.0")),
            updateStoredSettings(stored, ServerOptions(port = 9000, host = "0.0.0.0")),
            "port and host are stored whenever given",
        )
    }

    @Test
    fun urlsAreNormalized() {
        assertEquals("https://hiki.example.com", normalizePublicUrl(" HTTPS://Hiki.Example.COM/ ").getOrThrow())
        assertEquals("https://hiki.example.com:8443", normalizePublicUrl("https://hiki.example.com:8443").getOrThrow())
        assertEquals("http://127.0.0.1:8090", normalizePublicUrl("http://127.0.0.1:8090").getOrThrow())
        assertEquals("http://[::1]:8090", normalizePublicUrl("http://[::1]:8090").getOrThrow())
        for (bad in listOf("", "https://", "hiki.example.com", "https://hiki.example.com/x", "https://hiki.example.com#x", "https://a b")) {
            assertTrue(normalizePublicUrl(bad).isFailure, bad)
        }
    }

    @Test
    fun theSettingsFileRoundTripsAndStaysPrivate() {
        val directory = Path(SystemTemporaryDirectory, "hiki-settings-${Random.nextLong().toULong()}").toString()
        try {
            assertEquals(StoredSettings(), readStoredSettings(directory), "no file yet")
            assertFalse(SystemFileSystem.exists(Path(directory)), "reading creates nothing")
            val settings = StoredSettings(url = "https://hiki.example.com", port = 8090)
            writeStoredSettings(directory, settings)
            assertEquals(settings, readStoredSettings(directory))
            assertEquals(StoredSettings(url = "https://a.example.com", port = null, host = "::"),
                StoredSettings.parse("# comment\nurl = https://a.example.com\nport=99999\nhost=::\nunknown=1\n"))
        } finally {
            for (name in listOf(SETTINGS_FILE_NAME, "$SETTINGS_FILE_NAME.tmp")) {
                val path = Path(directory, name)
                if (SystemFileSystem.exists(path)) SystemFileSystem.delete(path)
            }
            if (SystemFileSystem.exists(Path(directory))) SystemFileSystem.delete(Path(directory))
        }
    }

    @Test
    fun trustedProxiesMatchAddressesAndNetworks() {
        val containerGateways = setOf("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "fc00::/7", "127.0.0.1", "::1")
        for (peer in listOf("172.17.0.1", "10.88.0.1", "192.168.65.1", "127.0.0.1", "::1", "0:0:0:0:0:0:0:1", "::ffff:172.18.0.1", "fd00::1")) {
            assertTrue(ClientAddresses.isTrustedProxy(peer, containerGateways), peer)
        }
        for (peer in listOf("172.32.0.1", "203.0.113.9", "127.0.0.2", "2001:db8::1", "localhost", "")) {
            assertFalse(ClientAddresses.isTrustedProxy(peer, containerGateways), peer)
        }
        assertFalse(ClientAddresses.isTrustedProxy("127.0.0.1", emptySet()))
        assertFalse(ClientAddresses.isTrustedProxy("10.0.0.1", setOf("10.0.0.0/33")), "an invalid prefix matches nothing")
        assertTrue(ClientAddresses.isTrustedProxy("localhost", setOf("localhost")), "other text compares as it is")
        // Through a container's gateway: the right-most hop that isn't a trusted proxy is the client.
        assertEquals("198.51.100.4", ClientAddresses.resolve("172.17.0.1", "6.6.6.6, 198.51.100.4", containerGateways).limitKey)
        assertEquals("203.0.113.9", ClientAddresses.resolve("203.0.113.9", "198.51.100.4", containerGateways).limitKey)
    }

    @Test
    fun theSetupLinkStandsOnItsOwnLine() {
        val block = setupLinkBlock("https://hiki.example.com/setup/abc")
        assertTrue(block.lines().any { it.trim() == "https://hiki.example.com/setup/abc" }, block)
        assertEquals("https://hiki.example.com/setup/abc", Regex("https://\\S*/setup/\\S*").find(block)?.value)
    }
}
