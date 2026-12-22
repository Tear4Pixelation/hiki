package io.hiki.server.workspaces

import io.hiki.core.model.PageId
import io.hiki.core.sync.SyncApi
import io.hiki.server.SERVER_DATABASE_FILE
import io.hiki.server.SyncService
import io.hiki.server.SyncServiceKey
import io.hiki.server.TestDevice
import io.hiki.server.TestServer
import io.hiki.server.createPage
import io.hiki.server.feed
import io.hiki.server.feedOf
import io.hiki.server.hikiModule
import io.hiki.server.newServerSecret
import io.hiki.server.openSqlDriver
import io.hiki.server.parseFeed
import io.hiki.server.testClient
import io.hiki.core.model.Page
import io.hiki.core.operations.CoreProtocol
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A12 step 2 (M8.4b): an M3–M8.4a data directory's `hiki-server.db` becomes `workspaces/<id>.db` with the same id,
 * atomically and resumably, **always tested on a copy** of a fixture directory written in the old layout.
 */
class WorkspaceMigrationTest {
    /** An old-layout data directory: `hiki-server.db` (WAL mode), `server-token`. */
    private fun oldLayoutFixture(titles: List<String>): Pair<File, String> {
        val directory = Files.createTempDirectory("hiki-m84a-fixture").toFile()
        TestServer(io.hiki.server.ServerConfig(dataDirectory = directory.absolutePath))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val service = SyncService.open(openSqlDriver(directory.absolutePath, SERVER_DATABASE_FILE), scope, newServerSecret())
        val device = TestDevice()
        runBlocking { for (title in titles) service.push(listOf(device.operation(createPage(PageId.generate(), title)))) }
        val workspaceId = service.workspaceId
        service.close()
        scope.cancel()
        return directory to workspaceId
    }

    /** A copy of [fixture] (the migration never runs on the fixture itself). */
    private fun copyOf(fixture: File): File {
        val copy = Files.createTempDirectory("hiki-m84a-copy").toFile()
        fixture.copyRecursively(copy, overwrite = true)
        return copy
    }

    private fun titlesIn(directory: File, workspaceId: String): List<String> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val files = WorkspaceFiles(directory.absolutePath)
        val service = SyncService.open(openSqlDriver(files.directory, files.fileName(workspaceId)), scope, newServerSecret(), expectedWorkspaceId = workspaceId)
        try {
            return runBlocking { service.feedOf().rows.filterIsInstance<Page>().map { it.title } }
        } finally {
            service.close()
            scope.cancel()
        }
    }

    @Test
    fun theWorkspaceFileMovesUnderItsOwnIdWithEveryRow() {
        val titles = (1..40).map { "Migrated page $it" }
        val (fixture, workspaceId) = oldLayoutFixture(titles)
        val copy = copyOf(fixture)
        try {
            val migration = migrateLegacyWorkspace(WorkspaceFiles(copy.absolutePath))
            assertEquals(LegacyMigration.Moved(workspaceId), migration)
            assertFalse(File(copy, SERVER_DATABASE_FILE).exists(), "the old name is gone")
            for (suffix in listOf("-wal", "-shm")) assertFalse(File(copy, SERVER_DATABASE_FILE + suffix).exists(), "no stale $suffix")
            assertTrue(File(copy, "workspaces/$workspaceId.db").exists())
            assertEquals(titles.sorted(), titlesIn(copy, workspaceId).sorted(), "every row is kept")
            assertTrue(File(fixture, SERVER_DATABASE_FILE).exists(), "the fixture itself is untouched")
        } finally {
            copy.deleteRecursively()
            fixture.deleteRecursively()
        }
    }

    @Test
    fun theMigrationIsResumableAndNeverOverwrites() {
        val (fixture, workspaceId) = oldLayoutFixture(listOf("Only page"))
        val copy = copyOf(fixture)
        try {
            val files = WorkspaceFiles(copy.absolutePath)
            // A crash after the checkpoint but before the rename leaves the old file where it was: the next start redoes it.
            migrateLegacyWorkspace(files)
            assertEquals(LegacyMigration.NothingToDo, migrateLegacyWorkspace(files), "after the rename there is nothing left to do")
            assertEquals(listOf("Only page"), titlesIn(copy, workspaceId))

            // Both names present (a hand-made copy): refused, nothing changed.
            File(fixture, SERVER_DATABASE_FILE).copyTo(File(copy, SERVER_DATABASE_FILE))
            val before = File(copy, "workspaces/$workspaceId.db").readBytes()
            assertFailsWith<WorkspaceMigrationException> { migrateLegacyWorkspace(files) }
            assertTrue(File(copy, SERVER_DATABASE_FILE).exists())
            assertTrue(before.contentEquals(File(copy, "workspaces/$workspaceId.db").readBytes()), "the target was not overwritten")
        } finally {
            copy.deleteRecursively()
            fixture.deleteRecursively()
        }
    }

    @Test
    fun aFileNamedForAnotherWorkspaceIsRefused() {
        val (fixture, workspaceId) = oldLayoutFixture(listOf("Page"))
        val copy = copyOf(fixture)
        try {
            val files = WorkspaceFiles(copy.absolutePath)
            migrateLegacyWorkspace(files)
            val otherId = "0190f0f0-0000-7000-8000-00000000abcd"
            File(files.directory, "$workspaceId.db").renameTo(File(files.directory, "$otherId.db"))
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                assertFailsWith<IllegalStateException> {
                    SyncService.open(openSqlDriver(files.directory, "$otherId.db"), scope, newServerSecret(), expectedWorkspaceId = otherId)
                }
            } finally {
                scope.cancel()
            }
        } finally {
            copy.deleteRecursively()
            fixture.deleteRecursively()
        }
    }

    /** A local-mode server started on an old-layout directory serves the same workspace on old and new paths. */
    @Test
    fun aLocalServerUpgradesInPlaceAndServesBothPaths() {
        val (fixture, workspaceId) = oldLayoutFixture(listOf("Before the upgrade"))
        val copy = copyOf(fixture)
        try {
            val server = TestServer(io.hiki.server.ServerConfig(dataDirectory = copy.absolutePath))
            testApplication {
                application { hikiModule(server.config) }
                val client = testClient(server)
                startApplication()
                assertEquals(workspaceId, application.attributes[SyncServiceKey].workspaceId, "same workspace id (A12)")
                val oldPath = client.feed()
                assertTrue(oldPath.rows.filterIsInstance<Page>().any { it.title == "Before the upgrade" })
                val newPath = client.get(SyncApi.workspaceFeedPath(workspaceId)) {
                    header(SyncApi.DEVICE_HEADER, io.hiki.server.FEED_READER.value)
                    header(CoreProtocol.OPS_VERSION_HEADER, CoreProtocol.OPS_VERSION.toString())
                }
                assertEquals(HttpStatusCode.OK, newPath.status)
                assertTrue(parseFeed(newPath.bodyAsText()).rows.filterIsInstance<Page>().any { it.title == "Before the upgrade" })
                val workspaces = client.get(SyncApi.WORKSPACES_PATH).bodyAsText()
                assertTrue(workspaceId in workspaces, workspaces)
                val unknown = client.get(SyncApi.workspaceFeedPath("0190f0f0-0000-7000-8000-00000000abcd")) {
                    header(SyncApi.DEVICE_HEADER, io.hiki.server.FEED_READER.value)
                }
                assertEquals(HttpStatusCode.NotFound, unknown.status, "local mode serves its one workspace only")
            }
            assertIs<LegacyMigration.NothingToDo>(migrateLegacyWorkspace(WorkspaceFiles(copy.absolutePath)))
        } finally {
            copy.deleteRecursively()
            fixture.deleteRecursively()
        }
    }
}
