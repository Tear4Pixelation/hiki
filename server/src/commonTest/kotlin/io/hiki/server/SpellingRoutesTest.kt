package io.hiki.server

import io.ktor.client.HttpClient
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.write
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/** The spelling engine's files for the web app: precompressed, versioned, without sign-in like the bundle. */
class SpellingRoutesTest {
    /** Bigger than one streaming chunk. */
    private val brotliBytes = ByteArray(150_000) { index -> (index * 31).toByte() }
    private val gzipBytes = byteArrayOf(5, 6, 7)

    private fun writeFile(path: Path, bytes: ByteArray) {
        SystemFileSystem.sink(path).buffered().use { sink -> sink.write(bytes) }
    }

    private fun createWebDirectory(withSpelling: Boolean = true): String {
        val directory = Path(freshDataDirectory() + "-web")
        SystemFileSystem.createDirectories(directory)
        writeFile(Path(directory, "index.html"), "<!doctype html>".encodeToByteArray())
        if (withSpelling) {
            val spelling = Path(directory, "spelling")
            SystemFileSystem.createDirectories(Path(spelling, "v1"))
            for ((folder, name) in listOf(spelling to "manifest.json", Path(spelling, "v1") to "de_rules.bin", Path(spelling, "v1") to "engine.wasm")) {
                writeFile(Path(folder, "$name.br"), brotliBytes)
                writeFile(Path(folder, "$name.gz"), gzipBytes)
            }
            writeFile(Path(directory, "secret.bin.br"), byteArrayOf(9))
        }
        return directory.toString()
    }

    private fun ApplicationTestBuilder.startServer(webDirectory: String): HttpClient {
        val server = TestServer(freshConfig().copy(webDirectory = webDirectory))
        application { hikiModule(server.config) }
        return createClient { defaultRequest { header(HttpHeaders.Host, "localhost:$DEFAULT_PORT") } }
    }

    private suspend fun HttpClient.request(path: String, acceptEncoding: String?): HttpResponse =
        get(path) { if (acceptEncoding != null) header(HttpHeaders.AcceptEncoding, acceptEncoding) }

    @Test
    fun aVersionedFileIsServedInTheBestEncodingAndCachedForGood() = testApplication {
        val client = startServer(createWebDirectory())
        val brotli = client.request("/spelling/v1/de_rules.bin", "gzip, deflate, br, zstd")
        assertEquals(HttpStatusCode.OK, brotli.status)
        assertEquals("br", brotli.headers[HttpHeaders.ContentEncoding])
        assertEquals("public, max-age=31536000, immutable", brotli.headers[HttpHeaders.CacheControl])
        assertEquals(HttpHeaders.AcceptEncoding, brotli.headers[HttpHeaders.Vary])
        assertEquals(brotliBytes.size.toString(), brotli.headers[HttpHeaders.ContentLength])
        assertEquals("application/octet-stream", brotli.headers[HttpHeaders.ContentType])
        assertEquals(WebAppPolicy.file("ws://localhost:$DEFAULT_PORT"), brotli.headers["Content-Security-Policy"])
        assertEquals("same-origin", brotli.headers["Cross-Origin-Resource-Policy"])
        assertContentEquals(brotliBytes, brotli.bodyAsBytes())

        for (acceptEncoding in listOf("gzip, deflate", "br;q=0, gzip", null)) {
            val gzip = client.request("/spelling/v1/de_rules.bin", acceptEncoding)
            assertEquals("gzip", gzip.headers[HttpHeaders.ContentEncoding], acceptEncoding)
            assertContentEquals(gzipBytes, gzip.bodyAsBytes())
        }
        assertEquals("application/wasm", client.request("/spelling/v1/engine.wasm", "br").headers[HttpHeaders.ContentType])
        val neither = client.request("/spelling/v1/de_rules.bin", "identity")
        assertEquals(HttpStatusCode.NotAcceptable, neither.status)
        assertEquals("no-store", neither.headers[HttpHeaders.CacheControl])
    }

    @Test
    fun theManifestIsRevalidated() = testApplication {
        val manifest = startServer(createWebDirectory()).request("/spelling/manifest.json", "br")
        assertEquals(HttpStatusCode.OK, manifest.status)
        assertEquals("no-cache", manifest.headers[HttpHeaders.CacheControl])
        assertEquals("br", manifest.headers[HttpHeaders.ContentEncoding])
        assertEquals("application/json", manifest.headers[HttpHeaders.ContentType])
    }

    @Test
    fun otherAddressesAreNotFoundAndNotCached() = testApplication {
        val client = startServer(createWebDirectory())
        for (path in listOf("/spelling/v2/de_rules.bin", "/spelling/v1/fr_rules.bin", "/spelling/v1/de_rules.bin.br", "/spelling/%2e%2e/secret.bin", "/spelling/v1/..%2Fmanifest.json")) {
            val response = client.request(path, "br")
            assertEquals(HttpStatusCode.NotFound, response.status, path)
            assertEquals("no-store", response.headers[HttpHeaders.CacheControl], path)
        }
    }

    @Test
    fun aServerWithoutTheFilesAnswersNotFound() = testApplication {
        val client = startServer(createWebDirectory(withSpelling = false))
        assertEquals(HttpStatusCode.NotFound, client.request("/spelling/manifest.json", "br").status)
    }
}
