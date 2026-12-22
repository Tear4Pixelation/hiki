package io.hiki.server.admin

import io.hiki.server.AdminPanelKey
import io.hiki.server.SERVER_VERSION
import io.hiki.server.SchemaFixtureTest
import io.hiki.server.ServerSchema
import io.hiki.server.accounts.HostedServer
import io.hiki.server.accounts.TestClock
import io.hiki.server.admin.backups.BackupKind
import io.hiki.server.admin.backups.PreUpdateBackupException
import io.hiki.server.admin.backups.backUpBeforeMigration
import io.hiki.server.freshDataDirectory
import io.hiki.server.workspaces.WorkspaceFiles
import io.ktor.server.testing.testApplication
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * The automatic backup before a database migration (deploy.md §8): written in the admin panel's format before anything
 * is migrated, listed and restorable there, the newest 3 kept; none on a normal restart or a fresh directory; a failed
 * backup stops the start with nothing migrated.
 */
class PreUpdateBackupTest {
    /** The current fixture with its workspace file taken back to schema 12 (13 added `access_agent_adders`, M9.3; 14 `access_agent_grants`, M9.4). */
    private fun olderDataDirectory(): Pair<File, String> {
        val dataDirectory = SchemaFixtureTest.loadFixture(SchemaFixtureTest.currentFixture())
        val workspace = File(dataDirectory, "workspaces").listFiles()!!.single { it.name.endsWith(".db") }
        downgrade(workspace)
        return dataDirectory to workspace.name.removeSuffix(".db")
    }

    private fun downgrade(workspace: File) = SchemaFixtureTest.runScript(
        workspace,
        "DROP TABLE IF EXISTS access_agent_grants; DROP TABLE IF EXISTS access_agent_adders; DROP TABLE IF EXISTS moved_out; DROP TABLE IF EXISTS file_variants; DROP TABLE IF EXISTS files; DROP TABLE IF EXISTS file_blobs; UPDATE meta SET value = '12' WHERE key = 'schema_version';",
    )

    @Test
    fun anOlderDatabaseIsBackedUpBeforeItIsMigrated() = testApplication {
        val (dataDirectory, workspaceId) = olderDataDirectory()
        val server = HostedServer(dataDirectory = dataDirectory.path)
        server.install(this)
        startApplication()
        val panel = application.attributes[AdminPanelKey]
        val backup = panel.backups.list().single()
        assertEquals(BackupKind.PreUpdate, backup.kind)
        assertEquals("Before update to $SERVER_VERSION", backup.note)
        assertTrue(backup.hasAccounts && backup.workspaces.single().first == workspaceId)
        assertEquals(12, backup.manifest.workspaceSchema)
        // The copy holds the old schema; the live file was migrated afterwards.
        assertEquals(12, SchemaFixtureTest.schemaVersion(File(dataDirectory, "backups/${backup.id}/workspaces/$workspaceId.db")))
        assertEquals(ServerSchema.VERSION, SchemaFixtureTest.schemaVersion(File(dataDirectory, "workspaces/$workspaceId.db")))
        // Valid for the admin panel's restore (checksums, databases), and audited.
        assertNull(panel.backups.verify(backup.id))
        assertTrue(server.accounts(this).admin.auditEvents(20).any { it.action == "backup.created" && it.targetId == backup.id })
    }

    /** docs/publish.md §10: the published sites' files `accounts.db` lists go with it; one missing on disk is left out. */
    @Test
    fun thePublishedSitesFilesGoWithThePreUpdateBackup() {
        val (dataDirectory, _) = olderDataDirectory()
        val content = "<h1>Published</h1>".encodeToByteArray()
        val hash = io.hiki.server.admin.backups.hexOf(io.hiki.server.admin.backups.StreamingSha256().apply { update(content) }.digest())
        File(dataDirectory, "published/${hash.take(2)}").mkdirs()
        File(dataDirectory, "published/${hash.take(2)}/$hash").writeBytes(content)
        val missing = "f".repeat(64)
        SchemaFixtureTest.runScript(
            File(dataDirectory, "accounts.db"),
            "INSERT INTO published_files(version_id, path, blob_hash, content_type, size) VALUES " +
                "('v1', 'index.html', '$hash', 'text/html', ${content.size}), ('v1', 'gone.html', '$missing', 'text/html', 1);",
        )
        val backup = assertNotNull(backUpBeforeMigration(dataDirectory.path, WorkspaceFiles(dataDirectory.path))).backup
        assertTrue(backup.hasPublished)
        val published = backup.manifest.files.filter { it.path.startsWith("published/") }
        assertEquals(listOf("published/${hash.take(2)}/$hash"), published.map { it.path })
        assertEquals(hash, published.single().sha256)
        assertTrue(File(dataDirectory, "backups/${backup.id}/published/${hash.take(2)}/$hash").readBytes().contentEquals(content))
    }

    @Test
    fun noBackupOnANormalRestartOrAFreshDirectory() {
        val fresh = freshDataDirectory()
        assertNull(backUpBeforeMigration(fresh, WorkspaceFiles(fresh)))
        val current = SchemaFixtureTest.loadFixture(SchemaFixtureTest.currentFixture())
        assertNull(backUpBeforeMigration(current.path, WorkspaceFiles(current.path)))
        assertTrue(!File(current, "backups").exists() || File(current, "backups").list()!!.isEmpty())
    }

    @Test
    fun onlyTheLastThreePreUpdateBackupsStayAndOthersAreNeverRemoved() {
        val (dataDirectory, _) = olderDataDirectory()
        val manual = File(dataDirectory, "backups/20200101T000000Z-manual").apply { mkdirs() }
        val clock = TestClock()
        val created = (1..4).map {
            clock.current += 1.minutes
            assertNotNull(backUpBeforeMigration(dataDirectory.path, WorkspaceFiles(dataDirectory.path), clock)).backup.id
        }
        val left = File(dataDirectory, "backups").list()!!.toSet()
        assertEquals(created.drop(1).toSet() + manual.name, left)
    }

    @Test
    fun aFailedBackupStopsTheStartWithNothingMigrated() {
        val (dataDirectory, workspaceId) = olderDataDirectory()
        // `backups` is a file: nothing can be written there.
        File(dataDirectory, "backups").writeText("not a directory")
        assertFailsWith<PreUpdateBackupException> { backUpBeforeMigration(dataDirectory.path, WorkspaceFiles(dataDirectory.path)) }
        val startFailure = runCatching {
            testApplication {
                HostedServer(dataDirectory = dataDirectory.path).install(this)
                startApplication()
            }
        }.exceptionOrNull()
        assertTrue(generateSequence(startFailure) { it.cause }.any { it is PreUpdateBackupException }, "the server must not start: $startFailure")
        assertEquals(12, SchemaFixtureTest.schemaVersion(File(dataDirectory, "workspaces/$workspaceId.db")))
    }
}
