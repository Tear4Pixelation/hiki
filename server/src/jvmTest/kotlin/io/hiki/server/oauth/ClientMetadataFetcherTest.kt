package io.hiki.server.oauth

import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import io.hiki.server.accounts.ClientLookup
import io.hiki.server.accounts.PinnedMetadataTransport
import io.hiki.server.accounts.PinnedTunnel
import io.hiki.server.accounts.SocketAddressText
import io.hiki.server.accounts.accountsTest
import io.ktor.client.HttpClient
import io.ktor.client.engine.ProxyBuilder
import io.ktor.client.engine.java.Java
import io.ktor.http.Url
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.aSocket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import java.net.InetSocketAddress as JavaSocketAddress
import java.net.Socket
import java.security.KeyStore
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The production metadata document fetch ([PinnedMetadataTransport], here with the JVM's Java engine) against a local
 * HTTPS server whose certificate names `metadata.test`, a name no resolver knows: a fetch that works was pinned to the
 * address it was given. Also: no redirects, the size cap, the timeout, the certificate's name, the tunnel's refusals,
 * and the registry's SSRF refusals with the real transport (nothing is fetched).
 */
class ClientMetadataFetcherTest {
    private val directory = File("build/test-tmp/cimd-${System.nanoTime()}").apply { mkdirs() }
    private lateinit var server: HttpsServer
    private lateinit var clientContext: SSLContext
    private val documentHits = AtomicInteger()
    private var port = 0

    private fun document(url: String) = """{"client_id":"$url","client_name":"Pinned","redirect_uris":["https://metadata.test/callback"]}"""

    @BeforeTest
    fun startServer() {
        val keystore = File(directory, "server.p12")
        val keytool = File(System.getProperty("java.home"), "bin/keytool").path
        val generated = ProcessBuilder(
            keytool, "-genkeypair", "-alias", "metadata", "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=metadata.test",
            "-ext", "SAN=dns:metadata.test", "-validity", "2", "-keystore", keystore.path, "-storetype", "PKCS12", "-storepass", "changeit", "-keypass", "changeit",
        ).redirectErrorStream(true).start()
        assertEquals(0, generated.waitFor(), generated.inputStream.bufferedReader().readText())
        val store = KeyStore.getInstance("PKCS12").apply { keystore.inputStream().use { load(it, "changeit".toCharArray()) } }
        val serverContext = SSLContext.getInstance("TLS").apply {
            init(KeyManagerFactory.getInstance("PKIX").apply { init(store, "changeit".toCharArray()) }.keyManagers, null, null)
        }
        clientContext = SSLContext.getInstance("TLS").apply {
            init(null, TrustManagerFactory.getInstance("PKIX").apply { init(store) }.trustManagers, null)
        }
        server = HttpsServer.create(JavaSocketAddress("127.0.0.1", 0), 0)
        server.httpsConfigurator = HttpsConfigurator(serverContext)
        server.createContext("/client.json") { exchange ->
            documentHits.incrementAndGet()
            val body = document("https://metadata.test:$port/client.json").toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.responseHeaders.add("Cache-Control", "max-age=600")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/big.json") { exchange ->
            val body = ByteArray(50_000) { 'x'.code.toByte() }
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { runCatching { it.write(body) } }
        }
        server.createContext("/redirect.json") { exchange ->
            exchange.responseHeaders.add("Location", "https://metadata.test:$port/client.json")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        server.createContext("/slow.json") { exchange ->
            Thread.sleep(3_000)
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        server.executor = java.util.concurrent.Executors.newFixedThreadPool(4)
        server.start()
        port = server.address.port
    }

    @AfterTest
    fun stopServer() {
        server.stop(0)
        directory.deleteRecursively()
    }

    /** The production transport with a client that trusts the test certificate (and the JDK's hostname check). */
    private fun transport(resolver: (String) -> List<String> = { emptyList() }) = PinnedMetadataTransport(
        { proxyUrl ->
            HttpClient(Java) {
                engine {
                    proxy = ProxyBuilder.http(Url(proxyUrl))
                    config { sslContext(clientContext) }
                }
                followRedirects = false
                expectSuccess = false
            }
        },
        resolver,
    )

    @Test
    fun aDocumentIsFetchedOverTlsFromTheGivenAddressOnly() = runBlocking {
        val url = "https://metadata.test:$port/client.json"
        val response = assertNotNull(transport().get(url, "127.0.0.1", 10_000, 5.seconds), "metadata.test resolves nowhere: pinned to 127.0.0.1")
        assertEquals(200, response.status)
        assertEquals("application/json", response.contentType)
        assertEquals("max-age=600", response.cacheControl)
        assertEquals(document(url), response.body.decodeToString())
        assertFalse(response.truncated)
        // Another loopback address the server doesn't listen on: refused, never resolved anew.
        assertNull(transport().get(url, "127.0.0.2", 10_000, 5.seconds))
        // The certificate names metadata.test only: another name through the same address fails the engine's check.
        assertNull(transport().get("https://other.test:$port/client.json", "127.0.0.1", 10_000, 5.seconds))
        // Plain http is never fetched.
        assertNull(transport().get("http://metadata.test:$port/client.json", "127.0.0.1", 10_000, 5.seconds))
    }

    @Test
    fun noRedirectsAndTheSizeAndTimeCaps() = runBlocking {
        val hitsBefore = documentHits.get()
        val redirected = assertNotNull(transport().get("https://metadata.test:$port/redirect.json", "127.0.0.1", 10_000, 5.seconds))
        assertEquals(302, redirected.status, "the redirect is the answer; it isn't followed")
        assertEquals(hitsBefore, documentHits.get())
        val big = assertNotNull(transport().get("https://metadata.test:$port/big.json", "127.0.0.1", 10_000, 5.seconds))
        assertTrue(big.truncated && big.body.size == 10_000)
        assertNull(transport().get("https://metadata.test:$port/slow.json", "127.0.0.1", 10_000, 1.seconds), "gives up after its timeout")
    }

    @Test
    fun theTunnelAnswersOnlyItsOwnConnectOnce() = runBlocking {
        val selector = SelectorManager(Dispatchers.IO)
        try {
            val listener = aSocket(selector).tcp().bind("127.0.0.1", 0)
            val proxyPort = (listener.localAddress as InetSocketAddress).port
            val tunnel = PinnedTunnel("metadata.test", port, "127.0.0.1")
            val serving = async { runCatching { tunnel.serveOnce(listener, selector) } }
            val answer = withContext(Dispatchers.IO) {
                Socket("127.0.0.1", proxyPort).use { socket ->
                    socket.getOutputStream().write("CONNECT 169.254.169.254:80 HTTP/1.1\r\nHost: 169.254.169.254:80\r\n\r\n".toByteArray())
                    socket.getInputStream().bufferedReader().readLine()
                }
            }
            assertEquals("HTTP/1.1 403 Forbidden", answer)
            serving.await()
            assertFalse(tunnel.used)
            // One connection only: the listener is closed after the first.
            val second = withContext(Dispatchers.IO) { runCatching { Socket("127.0.0.1", proxyPort).close() } }
            assertTrue(second.isFailure, "a second connection is refused")
        } finally {
            selector.close()
        }
    }

    @Test
    fun theRegistryStillRefusesSpecialUseAddressesWithTheRealTransport() = accountsTest {
        val registry = accounts.oauth.clients
        registry.transport = transport { host -> if (host == "metadata.test") listOf("127.0.0.1") else emptyList() }
        assertTrue(registry.metadataDocumentsSupported)
        val refused = assertIs<ClientLookup.Refused>(registry.lookup("https://metadata.test:$port/client.json"))
        assertEquals("forbiddenAddress", refused.reason)
        assertEquals(0, documentHits.get(), "nothing was fetched")
    }

    @Test
    fun resolvedSocketAddressesReadAsText() {
        val ipv4 = byteArrayOf(2, 0, 1, -69, 93.toByte(), (184).toByte(), (215).toByte(), 14, 0, 0, 0, 0, 0, 0, 0, 0)
        assertEquals("93.184.215.14", SocketAddressText.of(16) { ipv4[it] })
        val ipv6 = ByteArray(28).also { bytes ->
            listOf(0x20, 0x01, 0x0d, 0xb8).forEachIndexed { index, value -> bytes[8 + index] = value.toByte() }
            bytes[23] = 1
        }
        assertEquals("2001:db8:0:0:0:0:0:1", SocketAddressText.of(28) { ipv6[it] })
        assertNull(SocketAddressText.of(110) { 0 })
    }
}
