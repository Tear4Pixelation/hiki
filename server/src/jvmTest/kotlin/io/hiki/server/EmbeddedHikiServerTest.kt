package io.hiki.server

import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.sync.SyncApi
import io.hiki.server.sync.commit
import io.hiki.server.sync.openClientStore
import io.hiki.storage.HttpSyncTransport
import io.hiki.storage.SyncClient
import io.hiki.storage.SyncCredentials
import io.hiki.storage.createSyncHttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.net.ConnectException
import java.net.Socket
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The in-process server of the desktop app, over real sockets (CIO server and client, WebSocket included). */
class EmbeddedHikiServerTest {
    @Test
    fun startsOnAFreeLoopbackPortSyncsTwoClientsAndStops() = runBlocking {
        val directory = Files.createTempDirectory("hiki-embedded").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val server = EmbeddedHikiServer.start(File(directory, "data").absolutePath)
        try {
            assertTrue(server.baseUrl.startsWith("http://127.0.0.1:"))
            assertTrue(server.port > 0)
            assertTrue(server.token !in server.toString())
            val http = createSyncHttpClient()
            assertEquals(HttpStatusCode.OK, http.get(server.baseUrl + SyncApi.HEALTH_PATH).status)
            assertEquals(HttpStatusCode.Unauthorized, http.get(server.baseUrl + SyncApi.FEED_PATH).status)
            val rebound = http.get(server.baseUrl + SyncApi.HEALTH_PATH) { header(HttpHeaders.Host, "evil.example:${server.port}") }
            assertEquals(HttpStatusCode.Forbidden, rebound.status, "DNS rebinding guard on the bound port")

            val desktop = openClientStore(File(directory, "desktop.db"))
            val second = openClientStore(File(directory, "second.db"))
            val credentials = SyncCredentials.Bearer(server.token)
            val desktopSync = SyncClient(desktop, HttpSyncTransport(server.baseUrl, credentials), scope)
            val secondSync = SyncClient(second, HttpSyncTransport(server.baseUrl, credentials), scope)
            desktopSync.start()
            secondSync.start()
            withTimeout(15.seconds) {
                secondSync.status.first { it.lastSyncedAt != null }
                desktop.commit(Change.PageCreate(PageId.generate(), null, FractionalIndex("a0"), "Over real sockets"))
                // Reaches the second client through the WebSocket notification, without an explicit sync.
                secondSync.status.first { second.loadAllPages().isNotEmpty() }
            }
            assertEquals(listOf("Over real sockets"), second.loadAllPages().map { it.title })
            desktopSync.stop()
            secondSync.stop()
            desktop.close()
            second.close()
            http.close()
        } finally {
            server.stop()
            scope.cancel()
        }
        assertFailsWith<ConnectException> { Socket("127.0.0.1", server.port).close() }
        // A restart on the same data keeps the token and the data.
        val restarted = EmbeddedHikiServer.start(File(directory, "data").absolutePath)
        try {
            assertEquals(server.token, restarted.token)
            val logged = createSyncHttpClient()
            val response = logged.get(restarted.baseUrl + SyncApi.FEED_PATH) {
                header(HttpHeaders.Authorization, "Bearer ${restarted.token}")
                header(SyncApi.DEVICE_HEADER, io.hiki.core.model.DeviceId.generate().value)
            }
            assertTrue(response.status == HttpStatusCode.OK)
            assertTrue("Over real sockets" in response.bodyAsText(), "the data survived the restart")
            logged.close()
        } finally {
            restarted.stop()
            directory.deleteRecursively()
        }
    }
}
