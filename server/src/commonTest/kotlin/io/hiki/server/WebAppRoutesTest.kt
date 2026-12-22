package io.hiki.server

import io.hiki.core.sync.SyncApi
import io.ktor.client.HttpClient
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.write
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The web app served at `/` from `HIKI_WEB_DIR` (same origin as the sync API, so the session cookie works). */
class WebAppRoutesTest {
    private val indexHtml = "<!doctype html><title>Hiki</title><script src=\"hiki.js\"></script>"

    /** Bigger than one streaming chunk, so the chunked copy is exercised. */
    private val wasmBytes = ByteArray(150_000) { index -> (index * 31).toByte() }

    private fun writeFile(path: Path, bytes: ByteArray) {
        SystemFileSystem.sink(path).buffered().use { sink -> sink.write(bytes) }
    }

    private fun createWebDirectory(): String {
        val directory = Path(freshDataDirectory() + "-web")
        SystemFileSystem.createDirectories(Path(directory, "assets"))
        writeFile(Path(directory, "index.html"), indexHtml.encodeToByteArray())
        writeFile(Path(directory, "hiki.wasm"), wasmBytes)
        writeFile(Path(directory, "assets", "Inter.ttf"), byteArrayOf(1, 2, 3))
        writeFile(Path(directory, ".hidden"), byteArrayOf(4))
        writeFile(Path(directory, "sw.js"), "importScripts('/service-worker.js');".encodeToByteArray())
        writeFile(Path(directory, "manifest.webmanifest"), "{\"name\":\"Hiki\"}".encodeToByteArray())
        return directory.toString()
    }

    /** The offline web app (deploy.md "Offline web app"): its service worker and manifest, public like the bundle. */
    @Test
    fun theServiceWorkerAndTheManifestAreServedWithTheirTypes() = testApplication {
        startServer(createWebDirectory())
        val worker = browser().get("/sw.js")
        assertEquals(HttpStatusCode.OK, worker.status)
        assertEquals("text/javascript; charset=utf-8", worker.headers[HttpHeaders.ContentType])
        // Revalidated every time, so the browser notices a new build.
        assertEquals("no-cache", worker.headers[HttpHeaders.CacheControl])
        val manifest = browser().get("/manifest.webmanifest")
        assertEquals(HttpStatusCode.OK, manifest.status)
        assertEquals("application/manifest+json", manifest.headers[HttpHeaders.ContentType])
    }

    private fun ApplicationTestBuilder.startServer(webDirectory: String?): TestServer {
        val server = TestServer(freshConfig().copy(webDirectory = webDirectory))
        application { hikiModule(server.config) }
        return server
    }

    /** A browser without a token that does not follow redirects. */
    private fun ApplicationTestBuilder.browser(cookie: String? = null): HttpClient = createClient {
        followRedirects = false
        defaultRequest {
            header(HttpHeaders.Host, "localhost:$DEFAULT_PORT")
            if (cookie != null) header(HttpHeaders.Cookie, cookie)
        }
    }

    private suspend fun ApplicationTestBuilder.signIn(server: TestServer): String {
        val response = browser().submitForm("/login", parameters { append("token", server.token) }) {
            header(HttpHeaders.Origin, "http://localhost:$DEFAULT_PORT")
        }
        return response.headers[HttpHeaders.SetCookie]!!.substringBefore(";")
    }

    @Test
    fun theAppPageNeedsASessionAndItsFilesAreServed() = testApplication {
        val server = startServer(createWebDirectory())
        val signedOut = browser().get("/")
        assertEquals(HttpStatusCode.SeeOther, signedOut.status)
        assertEquals("/login", signedOut.headers[HttpHeaders.Location])

        val signedIn = browser(signIn(server))
        val page = signedIn.get("/")
        assertEquals(HttpStatusCode.OK, page.status)
        assertEquals(indexHtml, page.bodyAsText())
        assertEquals("no-cache", page.headers[HttpHeaders.CacheControl])

        val wasm = browser().get("/hiki.wasm")
        assertEquals(HttpStatusCode.OK, wasm.status)
        assertEquals("application/wasm", wasm.headers[HttpHeaders.ContentType])
        assertContentEquals(wasmBytes, wasm.bodyAsBytes())
        assertEquals("font/ttf", browser().get("/assets/Inter.ttf").headers[HttpHeaders.ContentType])

        // index.html only behind the session check at `/`.
        assertEquals("/", browser().get("/index.html").headers[HttpHeaders.Location])
    }

    /** D3 / G14: the page and every bundle file carry the web app's full policy (verified against the wasm bundle). */
    @Test
    fun thePageAndTheBundleCarryTheWebAppPolicy() = testApplication {
        val server = startServer(createWebDirectory())
        val socket = "ws://localhost:$DEFAULT_PORT"
        val page = browser(signIn(server)).get("/")
        val pagePolicy = page.headers["Content-Security-Policy"]!!
        assertEquals(
            "default-src 'self'; script-src 'self' 'wasm-unsafe-eval'; worker-src 'self'; connect-src 'self' $socket; " +
                "img-src 'self' blob:; style-src 'self' '${WebAppPolicy.COMPOSE_STYLE_HASH}'; font-src 'self'; object-src 'none'; " +
                "base-uri 'none'; form-action 'self'; frame-ancestors 'none'; require-trusted-types-for 'script'; trusted-types default",
            pagePolicy,
        )
        assertEquals("DENY", page.headers["X-Frame-Options"])
        assertEquals("nosniff", page.headers["X-Content-Type-Options"])
        for (directive in listOf("'unsafe-inline'", "'unsafe-eval'", "blob:", "data:", "*")) {
            // blob: only for images (an SVG with text, drawn by the browser: docs/images.md §9.1), never scripts or workers.
            val directives = pagePolicy.split("; ").filterNot { directive == "blob:" && it.startsWith("img-src ") }
            assertFalse(directives.any { it.split(' ').contains(directive) }, "no $directive")
        }

        // Bundle files: the same policy without Trusted Types (SQLite's workers run under their script's policy).
        for (path in listOf("/hiki.wasm", "/assets/Inter.ttf")) {
            val response = browser().get(path)
            assertEquals(WebAppPolicy.file(socket), response.headers["Content-Security-Policy"], path)
            assertEquals("nosniff", response.headers["X-Content-Type-Options"], path)
        }
        assertEquals(pagePolicy, WebAppPolicy.page(socket))
        assertFalse("trusted-types" in WebAppPolicy.file(socket))
    }

    /**
     * The headers the web app runs under, exactly, on the page and on the SQLite worker's script (a bundle `.js` file):
     * same-origin COOP and CORP, and **no** COEP. The app needs no cross-origin isolation: its SQLite uses the OPFS
     * SAH-pool VFS (storage/web-worker/worker.js), which needs no SharedArrayBuffer (the `opfs` VFS would). Adding COEP
     * is a deliberate change: every subresource must then be CORP/CORS-clean, and this test says so.
     */
    @Test
    fun theWebAppRunsWithoutCrossOriginIsolation() = testApplication {
        val webDirectory = createWebDirectory()
        writeFile(Path(webDirectory, "322.js"), "self.onmessage = () => {};".encodeToByteArray())
        val server = startServer(webDirectory)
        val socket = "ws://localhost:$DEFAULT_PORT"
        val page = browser(signIn(server)).get("/")
        val worker = browser().get("/322.js")
        assertEquals(HttpStatusCode.OK, worker.status)
        assertEquals("text/javascript; charset=utf-8", worker.headers[HttpHeaders.ContentType])
        for ((name, response) in listOf("page" to page, "worker script" to worker)) {
            assertEquals("same-origin", response.headers["Cross-Origin-Opener-Policy"], name)
            assertEquals("same-origin", response.headers["Cross-Origin-Resource-Policy"], name)
            assertEquals(null, response.headers["Cross-Origin-Embedder-Policy"], name)
            assertEquals("nosniff", response.headers["X-Content-Type-Options"], name)
            assertEquals(1, response.headers.getAll("Content-Security-Policy")?.size, name)
        }
        assertEquals(WebAppPolicy.page(socket), page.headers["Content-Security-Policy"])
        // The worker's script: workers (incl. SQLite's) only from this origin, WebAssembly compilation allowed (SQLite),
        // and no Trusted Types directive (a worker can't see the page's policy).
        assertEquals(
            "default-src 'self'; script-src 'self' 'wasm-unsafe-eval'; worker-src 'self'; connect-src 'self' $socket; " +
                "img-src 'self' blob:; style-src 'self' '${WebAppPolicy.COMPOSE_STYLE_HASH}'; font-src 'self'; object-src 'none'; " +
                "base-uri 'none'; form-action 'self'; frame-ancestors 'none'",
            worker.headers["Content-Security-Policy"],
        )
    }

    @Test
    fun theSocketOriginFollowsThePublicOriginOrTheCheckedHost() {
        assertEquals("wss://hiki.example.com", WebAppFiles("/web", "https://hiki.example.com").socketOrigin("evil.example"))
        assertEquals("ws://192.168.1.4:18740", WebAppFiles("/web", "http://192.168.1.4:18740/").socketOrigin(null))
        assertEquals("ws://127.0.0.1:18740", WebAppFiles("/web").socketOrigin("127.0.0.1:18740"))
        assertEquals("ws://[::1]:18740", WebAppFiles("/web").socketOrigin("[::1]:18740"))
        // Never anything that could end the directive or add a source.
        for (hostile in listOf("a; script-src *", "a b", "a'", "a,b", "")) assertEquals(null, WebAppFiles("/web").socketOrigin(hostile), hostile)
        assertTrue("connect-src 'self';" in WebAppPolicy.file(null))
    }

    @Test
    fun nothingOutsideTheBundleIsServed() = testApplication {
        startServer(createWebDirectory())
        val client = browser()
        for (path in listOf("/.hidden", "/missing.js", "/assets/../index.html", "/%2e%2e/%2e%2e/etc/passwd", "/assets")) {
            val response = client.get(path)
            assertTrue(response.status == HttpStatusCode.NotFound || response.status == HttpStatusCode.Found, "$path: ${response.status}")
            assertFalse(response.bodyAsText().contains("Hiki</title>"), path)
        }
        assertFalse(WebAppFiles.isSafeSegment(".."))
        assertFalse(WebAppFiles.isSafeSegment("a\\b"))
        assertFalse(WebAppFiles.isSafeSegment("C:"))
        // The API is unaffected by the catch-all file route.
        assertEquals(HttpStatusCode.Unauthorized, client.get(SyncApi.OPERATIONS_PATH).status)
    }

    @Test
    fun withoutAWebDirectoryTheSignedInPageStays() = testApplication {
        val server = startServer(webDirectory = null)
        val page = browser(signIn(server)).get("/")
        assertEquals(HttpStatusCode.OK, page.status)
        assertTrue("You are signed in." in page.bodyAsText())
        assertEquals(HttpStatusCode.NotFound, browser().get("/hiki.js").status)
    }
}
