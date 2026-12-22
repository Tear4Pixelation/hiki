package io.hiki.server.sync

import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.CONFLICT_COPY_PREFIX
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import io.hiki.server.DEFAULT_PORT
import io.hiki.server.SyncServiceKey
import io.hiki.server.TestServer
import io.hiki.server.hikiModule
import io.hiki.storage.BlockedReason
import io.hiki.storage.HttpSyncTransport
import io.hiki.storage.SqliteHikiStore
import io.hiki.storage.SyncClient
import io.hiki.storage.SyncCredentials
import io.hiki.storage.SyncCycleOutcome
import io.hiki.storage.SyncPhase
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * The real client stack (SyncClient, HttpSyncTransport, SQLite store) against the Ktor test host: the automated
 * two-client offline sync test of IMPLEMENTATION.md M3, and WebSocket-triggered background sync.
 */
class HttpSyncTest {
    private class Device(val store: SqliteHikiStore, val sync: SyncClient)

    private suspend fun ApplicationTestBuilder.device(directory: File, name: String, token: String, scope: CoroutineScope): Device {
        // The test host answers on localhost:80; the server's Host check wants the configured port.
        val httpClient = createClient {
            install(WebSockets)
            defaultRequest { header(HttpHeaders.Host, "localhost:$DEFAULT_PORT") }
        }
        val transport = HttpSyncTransport("http://localhost", SyncCredentials.Bearer(token), httpClient)
        val store = openClientStore(File(directory, "$name.db"))
        return Device(store, SyncClient(store, transport, scope))
    }

    @Test
    fun twoClientsSyncOfflineWorkOverHttp() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val directory = Files.createTempDirectory("hiki-http-sync").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val laptop = device(directory, "laptop", server.token, scope)
        val phone = device(directory, "phone", server.token, scope)
        try {
            val pageId = PageId.generate()
            val blockId = BlockId.generate()
            laptop.store.commit(Change.PageCreate(pageId, null, FractionalIndex("a0"), "Notes"), Change.BlockCreate(blockId, pageId, FractionalIndex("a0"), "v1"))
            assertIs<SyncCycleOutcome.Synced>(laptop.sync.syncOnce())
            assertIs<SyncCycleOutcome.Synced>(phone.sync.syncOnce())

            phone.store.commit(Change.BlockEditText(blockId, "phone", 1))
            laptop.store.commit(Change.BlockEditText(blockId, "laptop", 1))
            laptop.store.commit(Change.PageRename(pageId, "Notes (renamed)"))
            assertIs<SyncCycleOutcome.Synced>(phone.sync.syncOnce())
            assertIs<SyncCycleOutcome.Synced>(laptop.sync.syncOnce())
            assertIs<SyncCycleOutcome.Synced>(phone.sync.syncOnce())

            val expected = application.attributes[SyncServiceKey].replicaState()
            assertEquals(expected, laptop.store.replicaState())
            assertEquals(expected, phone.store.replicaState())
            assertEquals(setOf("laptop", CONFLICT_COPY_PREFIX + "phone"), expected.blocks.map { it.text }.toSet())
        } finally {
            laptop.store.close()
            phone.store.close()
            scope.cancel()
            directory.deleteRecursively()
        }
    }

    @Test
    fun backgroundSyncFollowsLocalCommitsAndWebSocketNotifications() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val directory = Files.createTempDirectory("hiki-http-sync").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val writer = device(directory, "writer", server.token, scope)
        val watcher = device(directory, "watcher", server.token, scope)
        try {
            writer.sync.start()
            watcher.sync.start()
            withContext(Dispatchers.Default) {
                withTimeoutOrNull(15.seconds) {
                    // Both bootstrap at start; then a local commit on one reaches the other without any explicit sync.
                    watcher.sync.status.first { it.lastSyncedAt != null }
                    writer.store.commit(Change.PageCreate(PageId.generate(), null, FractionalIndex("a0"), "Pushed in the background"))
                    watcher.sync.status.first { watcher.store.loadAllPages().isNotEmpty() }
                    writer.sync.status.first { it.pendingOperations == 0 && it.feedsApplied > 1 }
                } ?: fail("timed out: writer ${writer.sync.status.value}, watcher ${watcher.sync.status.value}")
            }
            assertEquals(listOf("Pushed in the background"), watcher.store.loadAllPages().map { it.title })
            assertEquals(0, writer.store.pendingOperationCount())
            writer.sync.stop()
            watcher.sync.stop()
        } finally {
            writer.store.close()
            watcher.store.close()
            scope.cancel()
            directory.deleteRecursively()
        }
    }

    @Test
    fun aWrongTokenBlocksSync() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val directory = Files.createTempDirectory("hiki-http-sync").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val intruder = device(directory, "intruder", server.token + "x", scope)
        try {
            assertEquals(SyncCycleOutcome.Blocked(BlockedReason.Unauthorized), intruder.sync.syncOnce())
            assertEquals(SyncPhase.Blocked(BlockedReason.Unauthorized), intruder.sync.status.value.phase)
        } finally {
            intruder.store.close()
            scope.cancel()
            directory.deleteRecursively()
        }
    }
}
