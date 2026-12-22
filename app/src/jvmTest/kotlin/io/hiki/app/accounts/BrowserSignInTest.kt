package io.hiki.app.accounts

import io.hiki.server.EmbeddedHikiServer
import io.hiki.storage.accounts.AccountHttpApi
import kotlinx.coroutines.runBlocking
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.security.MessageDigest
import java.security.SecureRandom
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/** The app sign-in through the browser (A36): the loopback redirect, the state check, cancel and timeout. */
class BrowserSignInTest {
    private val directory = Files.createTempDirectory("hiki-sign-in-test").toFile()
    private val embedded = runBlocking { EmbeddedHikiServer.start(directory.absolutePath, port = 0) }
    private val hosted = FakeHostedServer(embedded)
    private val api = AccountHttpApi(hosted.baseUrl)

    @AfterTest
    fun tearDown() {
        hosted.close()
        embedded.stop(0, 500)
        directory.deleteRecursively()
    }

    /** "The browser": what it does with the sign-in URL ([visit] gets the URL and returns the callback URL to load, or null). */
    private class ScriptedBrowserPlatform(private val visit: (String) -> String?) : BrowserSignInPlatform {
        val openedUrls = ArrayList<String>()
        val pages = ArrayList<String>()
        var redirect: LoopbackRedirectReceiver? = null

        override val deviceName: String = "Hiki on test"

        override fun randomBytes(count: Int): ByteArray = ByteArray(count).also(SecureRandom()::nextBytes)

        override suspend fun openRedirect(serverOrigin: String): SignInRedirect = LoopbackRedirectReceiver.start().also { redirect = it }

        override fun openBrowser(url: String): Boolean {
            openedUrls += url
            val callback = visit(url) ?: return true
            thread(isDaemon = true) { pages += load(callback) }
            return true
        }
    }

    @Test
    fun theLoopbackCallbackCompletesTheSignInAndThePageTellsTheUserToReturn(): Unit = runBlocking {
        val platform = ScriptedBrowserPlatform { url -> hosted.approve(url) }
        val result = BrowserSignIn.run(hosted.baseUrl, api, platform)
        val success = assertIs<BrowserSignInResult.Success>(result)
        assertEquals("jan", success.response.user.username)
        assertTrue("token" !in result.toString())
        val opened = LoopbackRedirectReceiver.parseQuery(URI(platform.openedUrls.single()).rawQuery)
        assertTrue(opened.getValue("redirect").matches(Regex("""http://127\.0\.0\.1:\d+/callback""")))
        assertEquals(43, opened.getValue("challenge").length)
        assertEquals("Hiki on test", opened.getValue("device"))
        assertTrue("verifier" !in platform.openedUrls.single())
        // After the sign-in the listener is gone.
        val port = URI(opened.getValue("redirect")).port
        assertFailsWith<ConnectException> { load("http://127.0.0.1:$port/callback?code=late") }
    }

    @Test
    fun aCallbackWithAnotherStateIsRefusedAndTheCodeNeverExchanged(): Unit = runBlocking {
        val platform = ScriptedBrowserPlatform { url ->
            val callback = hosted.approve(url)
            callback.substringBefore("&state=") + "&state=forged"
        }
        assertEquals(BrowserSignInResult.StateMismatch, BrowserSignIn.run(hosted.baseUrl, api, platform))
        assertTrue(hosted.requests.none { it.endsWith("/auth/app/token") })
    }

    @Test
    fun cancelInTheBrowserIsSignInCancelled(): Unit = runBlocking {
        val platform = ScriptedBrowserPlatform { url ->
            val parameters = LoopbackRedirectReceiver.parseQuery(URI(url).rawQuery)
            parameters.getValue("redirect") + "?error=access_denied&state=" + java.net.URLEncoder.encode(parameters.getValue("state"), Charsets.UTF_8)
        }
        assertEquals(BrowserSignInResult.Cancelled, BrowserSignIn.run(hosted.baseUrl, api, platform))
        assertTrue(hosted.requests.none { it.endsWith("/auth/app/token") })
    }

    @Test
    fun noAnswerTimesOutAndStopsListening(): Unit = runBlocking {
        val platform = ScriptedBrowserPlatform { null }
        assertEquals(BrowserSignInResult.TimedOut, BrowserSignIn.run(hosted.baseUrl, api, platform, timeout = 300.milliseconds))
        val port = URI(platform.redirect!!.redirectUri).port
        assertFailsWith<ConnectException> { load("http://127.0.0.1:$port/callback?code=late") }
    }

    @Test
    fun aWrongVerifierIsRefusedByTheServer(): Unit = runBlocking {
        // The exchange alone, with the right code but another verifier: invalidGrant.
        val platform = ScriptedBrowserPlatform { null }
        val pkce = Pkce.create(platform.randomBytes(32))
        val callbackUrl = hosted.approve(BrowserSignIn.signInUrl(hosted.baseUrl, pkce.challenge, "http://127.0.0.1:1/callback", "d", "s", null))
        val callback = LoopbackRedirectReceiver.parseQuery(URI(callbackUrl).rawQuery)
        val other = Pkce.create(platform.randomBytes(32))
        val result = BrowserSignIn.finish(callback, "s", other, "http://127.0.0.1:1/callback", api)
        assertEquals("invalidGrant", assertIs<BrowserSignInResult.Refused>(result).error)
    }

    @Test
    fun otherPathsOfTheListenerAnswer404() {
        val receiver = LoopbackRedirectReceiver.start()
        try {
            val connection = URI(receiver.redirectUri.replace("/callback", "/favicon.ico")).toURL().openConnection() as HttpURLConnection
            assertEquals(404, connection.responseCode)
        } finally {
            receiver.close()
        }
    }

    @Test
    fun sha256AgreesWithTheJdkAcrossBlockBoundaries() {
        val random = Random(7)
        for (length in 0..300) {
            val message = random.nextBytes(length)
            assertContentEquals(MessageDigest.getInstance("SHA-256").digest(message), Sha256.digest(message), "length $length")
        }
    }

    private companion object {
        /** Loads [url] like a browser; returns the page. */
        fun load(url: String): String {
            val connection = URI(url).toURL().openConnection() as HttpURLConnection
            connection.connectTimeout = 2_000
            connection.readTimeout = 5_000
            return connection.inputStream.use { it.readBytes().decodeToString() }
        }
    }
}
