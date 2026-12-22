package io.hiki.app.accounts

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.Desktop
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.security.SecureRandom
import java.util.concurrent.Executors

/**
 * The desktop's sign-in redirect (A36, RFC 8252 §7.3): a one-shot HTTP listener on `127.0.0.1` and a random port,
 * path `/callback`, with the JDK's built-in `com.sun.net.httpserver` (no dependency). The first GET to `/callback`
 * delivers its query parameters; the browser gets a short page telling the user to return to Hiki. Nothing is logged.
 */
class LoopbackRedirectReceiver private constructor(private val server: HttpServer) : SignInRedirect {
    private val callback = CompletableDeferred<Map<String, String>>()

    override val redirectUri: String = "http://127.0.0.1:${server.address.port}$CALLBACK_PATH"

    init {
        server.createContext("/") { exchange -> handle(exchange) }
    }

    private fun handle(exchange: HttpExchange) {
        try {
            if (exchange.requestMethod != "GET" || exchange.requestURI.path != CALLBACK_PATH) {
                exchange.sendResponseHeaders(404, -1)
                return
            }
            val parameters = parseQuery(exchange.requestURI.rawQuery)
            val first = callback.complete(parameters)
            val message = when {
                !first -> "This sign-in has already finished. You can close this tab."
                parameters["error"] != null -> "Sign-in cancelled. You can close this tab and return to Hiki."
                else -> "You're signed in. You can close this tab and return to Hiki."
            }
            val body = "<!doctype html><meta charset=\"utf-8\"><title>Hiki</title><p style=\"font-family:sans-serif\">$message</p>".toByteArray()
            exchange.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            exchange.responseHeaders.add("Cache-Control", "no-store")
            exchange.responseHeaders.add("Referrer-Policy", "no-referrer")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.write(body)
        } finally {
            exchange.close()
        }
    }

    override suspend fun awaitCallback(): Map<String, String> = callback.await()

    override fun close() {
        server.stop(0)
    }

    companion object {
        const val CALLBACK_PATH = "/callback"

        /** Starts listening on 127.0.0.1 and a free port. */
        fun start(): LoopbackRedirectReceiver {
            val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 4)
            server.executor = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "hiki-sign-in-callback").apply { isDaemon = true } }
            server.start()
            return LoopbackRedirectReceiver(server)
        }

        /** `code=…&state=…` → map (first value of each name). */
        fun parseQuery(rawQuery: String?): Map<String, String> {
            if (rawQuery.isNullOrEmpty()) return emptyMap()
            val parameters = LinkedHashMap<String, String>()
            for (pair in rawQuery.split('&')) {
                if (pair.isEmpty()) continue
                val separator = pair.indexOf('=')
                val name = URLDecoder.decode(if (separator < 0) pair else pair.substring(0, separator), Charsets.UTF_8)
                val value = if (separator < 0) "" else URLDecoder.decode(pair.substring(separator + 1), Charsets.UTF_8)
                parameters.putIfAbsent(name, value)
            }
            return parameters
        }
    }
}

/** The desktop's [BrowserSignInPlatform]: `SecureRandom`, the loopback redirect, the system browser. */
class DesktopSignInPlatform(
    override val deviceName: String = defaultDeviceName(),
) : BrowserSignInPlatform {
    private val random = SecureRandom()

    override fun randomBytes(count: Int): ByteArray = ByteArray(count).also(random::nextBytes)

    override suspend fun openRedirect(serverOrigin: String): SignInRedirect = withContext(Dispatchers.IO) { LoopbackRedirectReceiver.start() }

    override fun openBrowser(url: String): Boolean {
        try {
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                Desktop.getDesktop().browse(URI(url))
                return true
            }
        } catch (failure: Exception) {
            // Fall through to the platform's opener.
        }
        val command = when {
            System.getProperty("os.name").orEmpty().startsWith("Windows") -> listOf("rundll32", "url.dll,FileProtocolHandler", url)
            System.getProperty("os.name").orEmpty().startsWith("Mac") -> listOf("open", url)
            else -> listOf("xdg-open", url)
        }
        return try {
            ProcessBuilder(command).redirectErrorStream(true).start()
            true
        } catch (failure: IOException) {
            false
        }
    }

    companion object {
        /** "Hiki on jan-thinkpad". */
        fun defaultDeviceName(): String {
            val host = try {
                InetAddress.getLocalHost().hostName
            } catch (failure: Exception) {
                null
            }
            return "Hiki on " + (host?.substringBefore('.')?.takeIf { it.isNotBlank() } ?: System.getProperty("os.name", "desktop"))
        }
    }
}
