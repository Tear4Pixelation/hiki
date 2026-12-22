package io.hiki.app.accounts

import io.hiki.app.data.HikiSession
import io.hiki.app.data.InMemoryKeyValueStorage
import io.hiki.app.sidebar.SidebarNode
import io.hiki.app.sync.SyncTarget
import io.hiki.server.EmbeddedHikiServer
import io.hiki.storage.SyncCredentials
import io.hiki.storage.SyncPhase
import io.hiki.storage.SyncSocketConnector
import io.hiki.storage.openDesktopStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * The pre-M8.4b single database `client.db` becomes its workspace's `client-<serverKey>-<workspaceId>.db` without data
 * loss, once its workspace id is known; never-synced, unclean and conflicting databases are left alone.
 */
class LegacyDatabaseMigrationTest {
    private val directory: File = Files.createTempDirectory("hiki-migration-test").toFile()
    private val clientDirectory = File(directory, "client").apply { mkdirs() }
    private val servers = ArrayList<EmbeddedHikiServer>()

    @AfterTest
    fun tearDown() {
        servers.forEach { it.stop(0, 500) }
        directory.deleteRecursively()
    }

    private suspend fun startServer(): EmbeddedHikiServer =
        EmbeddedHikiServer.start(File(directory, "server").apply { mkdirs() }.absolutePath, port = 0).also(servers::add)

    private fun titles(session: HikiSession): Set<String> {
        fun collect(nodes: List<SidebarNode>): List<String> = nodes.flatMap { listOf(it.title) + collect(it.children) }
        return collect(session.pageTree.tree.value).toSet()
    }

    private suspend fun eventually(description: String, condition: suspend () -> Boolean) {
        try {
            withTimeout(1.minutes) { while (!condition()) delay(25) }
        } catch (failure: Exception) {
            throw AssertionError("Timed out waiting for: $description", failure)
        }
    }

    private suspend fun CoroutineScope.session(fileName: String, target: SyncTarget?): HikiSession =
        HikiSession.open(openDesktopStore(clientDirectory, fileName), InMemoryKeyValueStorage(), this, syncTarget = target)

    private suspend fun HikiSession.createPage(title: String) {
        val pageId = assertNotNull(pageTree.createPage(null))
        pageTree.rename(pageId, title)
    }

    private fun runTest(body: suspend CoroutineScope.() -> Unit): Unit = runBlocking {
        withTimeout(5.minutes) {
            try {
                body()
            } finally {
                coroutineContext[Job]?.children?.forEach { it.cancel() }
            }
        }
    }

    @Test
    fun aSyncedClientDatabaseMovesToItsWorkspaceNameAndKeepsSyncing() = runTest {
        val server = startServer()
        val target = SyncTarget(server.baseUrl, SyncCredentials.Bearer(server.token))
        // Today's app: client.db synced with the built-in server, with a page of the user's.
        val legacy = session(ClientDatabaseNames.LEGACY_NAME, target)
        legacy.createPage("Mine before M8.4b")
        eventually("synced") { legacy.sync.status.value.let { it.lastSyncedAt != null && it.phase == SyncPhase.Idle } && legacy.store.pendingOperationCount() == 0 }
        legacy.close()

        val backend = HikiAccountBackend(
            InMemoryKeyValueStorage(), NoTokenStore, DirectoryDatabaseFiles(clientDirectory), signInPlatform = null, scope = this,
            connectorFactory = { _, _ -> SyncSocketConnector { awaitCancellation() } },
        )
        val serverKey = backend.registerLocalServer(ServerKind.Embedded, server.baseUrl, target.credentials, ClientDatabaseNames.LEGACY_NAME, ClientDatabaseNames.EMBEDDED_SERVER_KEY)
        val workspaceId = server.syncService.workspaceId
        val expectedName = ClientDatabaseNames.of(serverKey, workspaceId)
        assertFalse(File(clientDirectory, ClientDatabaseNames.LEGACY_NAME).exists())
        assertTrue(File(clientDirectory, expectedName).isFile)
        val opening = assertNotNull(backend.startWorkspace(serverKey))
        assertEquals(expectedName, opening.databaseName)
        // Local mode keeps the single-workspace paths (and the workspace-changed check).
        assertEquals(null, opening.syncTarget?.workspaceId)

        val reopened = session(opening.databaseName, opening.syncTarget)
        try {
            assertTrue("Mine before M8.4b" in titles(reopened))
            reopened.createPage("After the move")
            eventually("synced after the move") { reopened.store.pendingOperationCount() == 0 && reopened.sync.status.value.phase == SyncPhase.Idle }
            assertEquals(workspaceId, (reopened.store as io.hiki.storage.SqliteHikiStore).syncStorage.syncState().workspaceId)
        } finally {
            reopened.close()
        }
        // A second start finds nothing to move and opens the same database.
        val again = HikiAccountBackend(backend.let { InMemoryKeyValueStorage(mapOf(AccountRegistry.KEY to storageOf(it))) }, NoTokenStore, DirectoryDatabaseFiles(clientDirectory), null, this,
            connectorFactory = { _, _ -> SyncSocketConnector { awaitCancellation() } })
        again.registerLocalServer(ServerKind.Embedded, server.baseUrl, target.credentials, ClientDatabaseNames.LEGACY_NAME, ClientDatabaseNames.EMBEDDED_SERVER_KEY)
        assertEquals(expectedName, again.startWorkspace(serverKey)?.databaseName)
    }

    @Test
    fun aDatabaseThatNeverSyncedIsKeptUntilItsWorkspaceIsKnown() = runTest {
        val local = session(ClientDatabaseNames.LEGACY_NAME, target = null)
        local.createPage("Offline only")
        local.close()
        val files = DirectoryDatabaseFiles(clientDirectory)
        assertEquals(LegacyMigration.KeptUntilKnown(ClientDatabaseNames.LEGACY_NAME), LegacyDatabaseMigration.migrate(files, ClientDatabaseNames.LEGACY_NAME, "local"))
        assertTrue(File(clientDirectory, ClientDatabaseNames.LEGACY_NAME).isFile)
    }

    @Test
    fun anExistingTargetIsNeverOverwrittenAndAnUncleanDatabaseIsNotMoved() = runTest {
        val server = startServer()
        val target = SyncTarget(server.baseUrl, SyncCredentials.Bearer(server.token))
        val legacy = session(ClientDatabaseNames.LEGACY_NAME, target)
        eventually("synced") { legacy.sync.status.value.lastSyncedAt != null }
        legacy.close()
        val files = DirectoryDatabaseFiles(clientDirectory)
        val workspaceId = server.syncService.workspaceId
        val targetName = ClientDatabaseNames.of("local", workspaceId)

        // A write-ahead log left behind: not moved this time.
        File(clientDirectory, "client.db-wal").writeBytes(ByteArray(16))
        assertEquals(LegacyMigration.KeptUntilKnown(ClientDatabaseNames.LEGACY_NAME), LegacyDatabaseMigration.migrate(files, ClientDatabaseNames.LEGACY_NAME, "local"))
        File(clientDirectory, "client.db-wal").delete()

        // The target exists already: both stay.
        File(clientDirectory, targetName).writeText("someone else's")
        val conflict = assertIs<LegacyMigration.Conflict>(LegacyDatabaseMigration.migrate(files, ClientDatabaseNames.LEGACY_NAME, "local"))
        assertEquals(targetName, conflict.existingName)
        assertTrue(File(clientDirectory, ClientDatabaseNames.LEGACY_NAME).isFile)
        assertEquals("someone else's", File(clientDirectory, targetName).readText())
    }

    private fun storageOf(backend: HikiAccountBackend): String =
        kotlinx.serialization.json.Json.encodeToString(AccountRegistryState.serializer(), backend.registry.state.value)
}
