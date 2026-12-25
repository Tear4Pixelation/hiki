package io.hiki.server

import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.server.access.json
import io.hiki.server.access.push
import io.hiki.server.access.workspaceFeed
import io.hiki.server.access.workspaceIds
import io.hiki.server.accounts.HostedServer
import io.hiki.server.accounts.browser
import io.hiki.server.accounts.firstAdminThroughSetup
import io.hiki.server.accounts.signInThroughLogin
import io.hiki.server.admin.backups.BackupKind
import io.hiki.server.accounts.AccountsSchema
import io.ktor.client.request.setBody
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import java.io.File
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * **Schema fixtures: real databases of released schema versions must keep opening.** Each directory under
 * `src/jvmTest/resources/schema-fixtures/` is a server data directory as SQL dumps (`accounts.sql`,
 * `workspace-<id>.sql`) plus its `server-secret.key`, written by a real server of that version (see [writeFixture]).
 * The test loads each one, starts the current server on it (migrating it if older, after the pre-update backup), and
 * checks the data is intact: the admin signs in with the fixture's password, and the workspace's page and block are served.
 *
 * **Every schema change ([ServerSchema.VERSION], [AccountsSchema.VERSION]) must keep this test passing.** Never edit
 * an existing fixture; when a version with a new schema is released, add a fixture for it (run [writeFixture], then
 * `sqlite3 <file> .dump`), so each released format stays tested against every later server.
 */
class SchemaFixtureTest {
    @Test
    fun everyFixtureOpensAndKeepsItsData() {
        val fixtures = fixtureDirectories()
        assertTrue(fixtures.isNotEmpty(), "no schema fixtures found")
        assertTrue(
            fixtures.any { it.name == "server${ServerSchema.VERSION}-accounts${AccountsSchema.VERSION}" },
            "no fixture of the current schemas (server ${ServerSchema.VERSION}, accounts ${AccountsSchema.VERSION}): add one",
        )
        for (fixture in fixtures) checkFixture(fixture)
    }

    private fun checkFixture(fixture: File) = testApplication {
        val dataDirectory = loadFixture(fixture)
        val workspaceId = File(dataDirectory, "workspaces").list()!!.single { it.endsWith(".db") }.removeSuffix(".db")
        val older = schemaVersion(File(dataDirectory, "workspaces/$workspaceId.db")) < ServerSchema.VERSION ||
            schemaVersion(File(dataDirectory, "accounts.db")) < AccountsSchema.VERSION
        val server = HostedServer(dataDirectory = dataDirectory.path)
        server.install(this)
        startApplication()
        assertNull(server.announcedSetupPath, "${fixture.name}: setup is done, no setup link")
        val admin = browser()
        assertEquals(HttpStatusCode.SeeOther, signInThroughLogin(admin, FIXTURE_ADMIN, FIXTURE_PASSWORD).status, "${fixture.name}: the admin signs in")
        assertEquals(listOf(workspaceId), admin.workspaceIds(), fixture.name)
        assertEquals(HttpStatusCode.OK, admin.workspaceFeed(workspaceId).status, fixture.name)
        assertTrue(FIXTURE_PAGE_TITLE in admin.lastBody && FIXTURE_BLOCK_TEXT in admin.lastBody, "${fixture.name}: ${admin.lastBody.take(300)}")
        assertEquals(ServerSchema.VERSION, schemaVersion(File(dataDirectory, "workspaces/$workspaceId.db")))
        assertEquals(AccountsSchema.VERSION, schemaVersion(File(dataDirectory, "accounts.db")))
        // Schema 13 (M9.3): who may add agents, a table of its own (older files get it empty).
        assertTrue(tableExists(File(dataDirectory, "workspaces/$workspaceId.db"), "access_agent_adders"), "${fixture.name}: access_agent_adders")
        // Schema 14 and accounts.db 6 (M9.4): agents' workspace-level grants; agents, their keys, where they hold grants.
        assertTrue(tableExists(File(dataDirectory, "workspaces/$workspaceId.db"), "access_agent_grants"), "${fixture.name}: access_agent_grants")
        for (table in listOf("agents", "agent_keys", "agent_workspaces")) assertTrue(tableExists(File(dataDirectory, "accounts.db"), table), "${fixture.name}: $table")
        // accounts.db 8 (M9.8): OAuth clients, requests, connections, codes and tokens (older files get them empty).
        for (table in listOf("oauth_clients", "oauth_requests", "oauth_connections", "oauth_codes", "oauth_tokens")) {
            assertTrue(tableExists(File(dataDirectory, "accounts.db"), table), "${fixture.name}: $table")
        }
        // Schema 16 and accounts.db 9 (moves across workspaces): `moved_out` and `workspace_moves` (older files get them empty).
        assertTrue(tableExists(File(dataDirectory, "workspaces/$workspaceId.db"), "moved_out"), "${fixture.name}: moved_out")
        assertTrue(tableExists(File(dataDirectory, "accounts.db"), "workspace_moves"), "${fixture.name}: workspace_moves")
        // Schema 17 (images in pages, docs/images.md §5): the file tables (older files get them empty).
        for (table in listOf("file_blobs", "files", "file_variants")) {
            assertTrue(tableExists(File(dataDirectory, "workspaces/$workspaceId.db"), table), "${fixture.name}: $table")
        }
        // accounts.db 10 (account preferences, ui-settings.md §8.2): `user_preferences`, empty after the migration, and
        // the migrated admin stores and reads their own font theme.
        assertTrue(tableExists(File(dataDirectory, "accounts.db"), "user_preferences"), "${fixture.name}: user_preferences")
        assertEquals(HttpStatusCode.OK, admin.get(io.hiki.core.accounts.AccountPreferences.PATH).status, "${fixture.name}: ${admin.lastBody}")
        assertTrue("\"values\":{}" in admin.lastBody, "${fixture.name}: ${admin.lastBody}")
        val stored = admin.json(io.ktor.http.HttpMethod.Patch, io.hiki.core.accounts.AccountPreferences.PATH, """{"set":{"font.theme":"classic"}}""")
        assertEquals(HttpStatusCode.OK, stored.status, "${fixture.name}: ${admin.lastBody}")
        assertTrue("\"font.theme\":\"classic\"" in admin.lastBody, "${fixture.name}: ${admin.lastBody}")
        // Schema 18 (docs/rtc.md R2): blocks.text_state; older blocks stay plain (NULL).
        assertTrue(columnExists(File(dataDirectory, "workspaces/$workspaceId.db"), "blocks", "text_state"), "${fixture.name}: blocks.text_state")
        // accounts.db 11 (the Inbox, notifications-api.md §7): keyed, versioned notifications; follows, mutes, tombstones.
        for (table in listOf("page_follows", "thread_mutes", "notification_tombstones", "inbox_versions")) {
            assertTrue(tableExists(File(dataDirectory, "accounts.db"), table), "${fixture.name}: $table")
        }
        assertTrue(columnExists(File(dataDirectory, "accounts.db"), "notifications", "source_key"), "${fixture.name}: notifications.source_key")
        assertEquals(HttpStatusCode.OK, admin.get(io.hiki.core.notifications.InboxApi.PATH).status, "${fixture.name}: ${admin.lastBody}")
        assertTrue("\"full\":true" in admin.lastBody, "${fixture.name}: ${admin.lastBody}")
        // accounts.db 12 (published sites, docs/publish.md §2.2): the publish tables (older files get them empty).
        for (table in listOf("publications", "publication_slugs", "published_versions", "published_files", "published_pages", "published_page_slugs", "workspace_publish_settings")) {
            assertTrue(tableExists(File(dataDirectory, "accounts.db"), table), "${fixture.name}: $table")
        }
        // Schema 20 (docs/rtc-r5.md R5.1): the log's dating and page activity; every logged minute is dated and every
        // device that logged an operation knows its author (backfilled from the log), so departures and copy labels
        // no longer need the log.
        val workspaceFile = File(dataDirectory, "workspaces/$workspaceId.db")
        for (table in listOf("sequence_times", "page_activity")) assertTrue(tableExists(workspaceFile, table), "${fixture.name}: $table")
        assertTrue(columnExists(workspaceFile, "devices", "author_id"), "${fixture.name}: devices.author_id")
        assertTrue(count(workspaceFile, "SELECT COUNT(*) FROM sequence_times") >= 1, "${fixture.name}: sequence_times backfilled")
        assertEquals(
            count(workspaceFile, "SELECT COUNT(DISTINCT device_id) FROM operations"),
            count(workspaceFile, "SELECT COUNT(*) FROM devices WHERE author_id IS NOT NULL AND device_id IN (SELECT device_id FROM operations)"),
            "${fixture.name}: devices.author_id backfilled",
        )
        // Schema 21 (docs/rtc-r5.md R5.2): blocks.reseeded_at (NULL: never reset) and the epoch archive (older files get
        // it empty); the block with a text state keeps it.
        assertTrue(columnExists(workspaceFile, "blocks", "reseeded_at"), "${fixture.name}: blocks.reseeded_at")
        assertTrue(tableExists(workspaceFile, "text_epochs"), "${fixture.name}: text_epochs")
        assertEquals(0L, count(workspaceFile, "SELECT COUNT(*) FROM blocks WHERE reseeded_at IS NOT NULL AND text_state IS NOT NULL"), fixture.name)
        // Schema 22 (docs/rtc-r5.md §6, live titles): pages.title_version and title_state; older titles stay plain (0 / NULL).
        for (column in listOf("title_version", "title_state")) assertTrue(columnExists(workspaceFile, "pages", column), "${fixture.name}: pages.$column")
        // Schema 23 (security review S1): every device that logged a client's operation belongs to that operation's author.
        assertTrue(columnExists(workspaceFile, "devices", "principal_key"), "${fixture.name}: devices.principal_key")
        assertEquals(
            count(workspaceFile, "SELECT COUNT(*) FROM devices WHERE author_id IS NOT NULL AND author_id <> 'system'"),
            count(workspaceFile, "SELECT COUNT(*) FROM devices WHERE principal_key = author_id"),
            "${fixture.name}: devices.principal_key backfilled",
        )
        // Schema 24 (accounts.md 17, 2026-11-30): page-level "May add agents" on entries, off for every existing one.
        assertTrue(columnExists(workspaceFile, "access_entries", "may_add_agents"), "${fixture.name}: access_entries.may_add_agents")
        assertEquals(0L, count(workspaceFile, "SELECT COUNT(*) FROM access_entries WHERE may_add_agents <> 0"), "${fixture.name}: existing entries off")
        // Schema 25 (docs/rtc-r5.md §5, R5.4 block moves): the routing table `text_moves` (older files get it empty).
        assertTrue(tableExists(workspaceFile, "text_moves"), "${fixture.name}: text_moves")
        // Schema 26 (docs/canvas.md §2): pages.layout and blocks.canvas; older pages are documents and older blocks unplaced.
        assertTrue(columnExists(workspaceFile, "pages", "layout"), "${fixture.name}: pages.layout")
        assertTrue(columnExists(workspaceFile, "blocks", "canvas"), "${fixture.name}: blocks.canvas")
        if (schemaVersionOf(fixture) < 26) {
            assertEquals(0L, count(workspaceFile, "SELECT COUNT(*) FROM pages WHERE layout IS NOT NULL"), "${fixture.name}: no canvases")
            assertEquals(0L, count(workspaceFile, "SELECT COUNT(*) FROM blocks WHERE canvas IS NOT NULL"), "${fixture.name}: no placements")
        } else {
            assertEquals(1L, count(workspaceFile, "SELECT COUNT(*) FROM pages WHERE layout = 'canvas'"), "${fixture.name}: the canvas")
            assertEquals(1L, count(workspaceFile, "SELECT COUNT(*) FROM blocks WHERE canvas LIKE '%\"amber\"%'"), "${fixture.name}: the placement")
        }
        // Schema 27 (docs/iterations.md §15): page_iterations, iteration_objects, iteration_files; older databases have none.
        for (table in listOf("page_iterations", "iteration_objects", "iteration_files")) assertTrue(tableExists(workspaceFile, table), "${fixture.name}: $table")
        if (schemaVersionOf(fixture) < 27) {
            assertEquals(0L, count(workspaceFile, "SELECT COUNT(*) FROM page_iterations"), "${fixture.name}: no iterations")
        } else {
            assertEquals(1L, count(workspaceFile, "SELECT COUNT(*) FROM page_iterations"), "${fixture.name}: the iteration")
            assertTrue(count(workspaceFile, "SELECT COUNT(*) FROM iteration_objects WHERE ref_count > 0") >= 2, "${fixture.name}: its objects")
        }
        // Schema 28 (docs/files.md): files have a name, a home, "kept until" and "deleted at"; older files have no name.
        for (column in listOf("name", "home_page_id", "on_files", "kept_until", "deleted_at")) assertTrue(columnExists(workspaceFile, "files", column), "${fixture.name}: files.$column")
        if (schemaVersionOf(fixture) >= 28) assertEquals(1L, count(workspaceFile, "SELECT COUNT(*) FROM files WHERE name = 'fixture.txt' AND on_files = 1"), "${fixture.name}: the file")
        // accounts.db 13 (guest accounts, docs/guest-accounts.md §10): every existing account is a member's, with no
        // remove-after date or inviter; the admin still signs in (above).
        val accountsFile = File(dataDirectory, "accounts.db")
        for (column in listOf("account_type", "remove_after", "invited_by")) assertTrue(columnExists(accountsFile, "users", column), "${fixture.name}: users.$column")
        assertEquals(0L, count(accountsFile, "SELECT COUNT(*) FROM users WHERE account_type <> 'member' OR remove_after IS NOT NULL"), "${fixture.name}: existing accounts are members")
        // accounts.db 14 (guest-accounts.md Q2, 2026-11-30): no account is marked as without access by the migration.
        assertTrue(columnExists(accountsFile, "users", "no_access_since"), "${fixture.name}: users.no_access_since")
        assertEquals(0L, count(accountsFile, "SELECT COUNT(*) FROM users WHERE no_access_since IS NOT NULL"), "${fixture.name}: none marked")
        // accounts.db 15 (docs/scheduler.md §3.1, §4.1, §4.2): the job table, link usage and check findings (older files
        // get them empty; a migrated server seeds its system jobs at startup).
        for (table in listOf("scheduled_jobs", "link_usage", "check_findings")) assertTrue(tableExists(accountsFile, table), "${fixture.name}: $table")
        assertEquals(0L, count(accountsFile, "SELECT COUNT(*) FROM scheduled_jobs WHERE owner_id IS NOT NULL"), "${fixture.name}: no user jobs")
        // accounts.db 16 (iterations, docs/iterations.md §12): published versions point at their "Published" iteration.
        assertTrue(columnExists(accountsFile, "published_versions", "iteration_id"), "${fixture.name}: published_versions.iteration_id")
        // accounts.db 17 (custom addresses, docs/publish.md §11.7): the new tables and columns, and the fixture's address.
        assertTrue(tableExists(accountsFile, "publish_addresses") && tableExists(accountsFile, "slug_history"), "${fixture.name}: address tables")
        assertTrue(columnExists(accountsFile, "publications", "address_id") && columnExists(accountsFile, "published_page_slugs", "pinned"), "${fixture.name}: address columns")
        if (fixture.name.substringAfter("-accounts").toInt() >= 17) {
            assertEquals(1L, count(accountsFile, "SELECT COUNT(*) FROM publish_addresses WHERE host = '$FIXTURE_ADDRESS'"), "${fixture.name}: the address")
        }
        // A migration is preceded by exactly one pre-update backup; a current fixture needs none.
        val preUpdate = File(dataDirectory, "backups").list().orEmpty().filter { it.contains("-${BackupKind.PreUpdate.wireName}") }
        assertEquals(if (older) 1 else 0, preUpdate.size, fixture.name)
    }

    /**
     * 27 → 28 (docs/files.md §4, §5): existing files get the page that shows them as their home (a live block before a
     * deleted one), and those on no page start their week at the upgrade. Many references don't make it slow.
     */
    @Test
    fun theMigrationTo28GivesExistingFilesAHome() = testApplication {
        val dataDirectory = loadFixture(fixtureDirectories().single { it.name == "server27-accounts17" })
        val workspaceId = File(dataDirectory, "workspaces").list()!!.single { it.endsWith(".db") }.removeSuffix(".db")
        val workspaceFile = File(dataDirectory, "workspaces/$workspaceId.db")
        fun id(number: Int) = number.toString(16).padStart(32, '0')
        val many = 5_000
        DriverManager.getConnection("jdbc:sqlite:${workspaceFile.path}").use { connection ->
            connection.autoCommit = false
            fun run(sql: String) = connection.createStatement().use { it.executeUpdate(sql) }
            run("INSERT INTO file_blobs(sha256, bytes, byte_size) VALUES('sha', x'00', 1)")
            for (number in 1..many) run("INSERT INTO files(id, state, sha256, nonce, created_by, created_at, unreferenced_since) VALUES('${id(number)}', 'ready', 'sha', 'nonce', 'u:local', 1000, 2000)")
            fun block(blockId: String, page: String, text: String, deleted: Int) = run("INSERT INTO blocks(id, page_id, position, text, deleted) VALUES('$blockId', '$page', 'a7', '$text', $deleted)")
            block("b1", "page-deleted", "![](hiki:file/${id(1)})", 1)
            block("b2", "page-live", "[a](hiki:file/${id(1)}) and [b](hiki:file/${id(2)})", 0)
            block("b3", "page-deleted", "[c](hiki:file/${id(3)})", 1)
            block("b4", "page-many", (5..many).joinToString(" ") { "[x](hiki:file/${id(it)})" }, 0)
            connection.commit()
        }
        val before = System.currentTimeMillis()
        HostedServer(dataDirectory = dataDirectory.path).install(this)
        startApplication()
        val admin = browser()
        assertEquals(HttpStatusCode.SeeOther, signInThroughLogin(admin, FIXTURE_ADMIN, FIXTURE_PASSWORD).status)
        admin.workspaceFeed(workspaceId)
        assertTrue(System.currentTimeMillis() - before < 60_000, "the migration took ${System.currentTimeMillis() - before} ms")
        fun matches(number: Int, condition: String) = assertEquals(1L, count(workspaceFile, "SELECT COUNT(*) FROM files WHERE id = '${id(number)}' AND $condition"), "$number: $condition")
        matches(1, "home_page_id = 'page-live' AND unreferenced_since IS NULL AND ever_referenced = 1 AND name = '' AND on_files = 0")
        matches(2, "home_page_id = 'page-live' AND unreferenced_since IS NULL")
        matches(3, "home_page_id = 'page-deleted' AND unreferenced_since >= ${before / 1000 * 1000}")
        matches(4, "home_page_id IS NULL AND unreferenced_since >= ${before / 1000 * 1000}")
        assertEquals((many - 4).toLong(), count(workspaceFile, "SELECT COUNT(*) FROM files WHERE home_page_id = 'page-many' AND unreferenced_since IS NULL"))
        assertTrue(!tableExists(workspaceFile, "file_home_backfill"))
    }

    /**
     * Writes a new fixture's data directory: run with `HIKI_WRITE_SCHEMA_FIXTURE=<empty directory>`, then dump each
     * database into `schema-fixtures/server<V>-accounts<A>/` (`sqlite3 accounts.db .dump > accounts.sql`, the workspace
     * as `workspace-<id>.sql`) and copy `server-secret.key`. Without the variable it does nothing.
     */
    @Test
    fun writeFixture() {
        val target = System.getenv("HIKI_WRITE_SCHEMA_FIXTURE") ?: return
        testApplication {
            val server = HostedServer(dataDirectory = target)
            server.install(this)
            startApplication()
            val admin = browser()
            firstAdminThroughSetup(server, admin, FIXTURE_ADMIN, FIXTURE_PASSWORD)
            val workspaceId = admin.workspaceIds().single()
            val page = PageId.generate()
            val block = BlockId.generate()
            val device = TestDevice()
            assertEquals(HttpStatusCode.OK, admin.push(workspaceId, device, createPage(page, title = FIXTURE_PAGE_TITLE), createBlock(block, page, FIXTURE_BLOCK_TEXT)).status)
            // Since schema 18 (docs/rtc.md R2): a block with a text CRDT state, so later servers must keep reading it.
            val typed = io.hiki.core.text.BlockText.seed(FIXTURE_BLOCK_TEXT, 1).insert(device.deviceId, FIXTURE_BLOCK_TEXT.length, " (typed)")
            assertEquals(HttpStatusCode.OK, admin.push(workspaceId, device, io.hiki.core.operations.Change.BlockTextDelta(block, typed)).status)
            // Since schema 22 (docs/rtc-r5.md §6): a title with a text CRDT state (typed after the title, so it still
            // starts with FIXTURE_PAGE_TITLE).
            val titleTyped = io.hiki.core.text.BlockText.seed(FIXTURE_PAGE_TITLE, 1).insert(device.deviceId, FIXTURE_PAGE_TITLE.length, " (typed)")
            assertEquals(HttpStatusCode.OK, admin.push(workspaceId, device, io.hiki.core.operations.Change.PageTitleDelta(page, titleTyped)).status)
            // Since schema 25 (docs/rtc-r5.md §5): a split, so the block keeps FIXTURE_BLOCK_TEXT and `text_moves` has rows.
            val after = io.hiki.core.text.BlockText.seed(FIXTURE_BLOCK_TEXT, 1).idAt(FIXTURE_BLOCK_TEXT.length - 1)
            val split = io.hiki.core.operations.Change.BlockSplit(block, BlockId.generate(), io.hiki.core.ordering.FractionalIndex("a5"), after.toString())
            assertEquals(HttpStatusCode.OK, admin.push(workspaceId, device, split).status)
            // Since schema 26 (docs/canvas.md §2): a canvas page with a placed card, so later servers keep reading both.
            val canvas = PageId.generate()
            val card = BlockId.generate()
            val placement = io.hiki.core.canvas.CanvasPlacement.Item(
                io.hiki.core.canvas.ItemKind.Text, io.hiki.core.canvas.CanvasAt(null, 40.0, 80.0), null, io.hiki.core.ordering.FractionalIndex("a0"),
                color = io.hiki.core.canvas.ItemColor.Amber,
            )
            assertEquals(
                HttpStatusCode.OK,
                admin.push(
                    workspaceId, device,
                    io.hiki.core.operations.Change.PageCreate(canvas, null, io.hiki.core.ordering.FractionalIndex("a9"), "Fixture canvas", layout = io.hiki.core.canvas.PageLayout.Canvas),
                    io.hiki.core.operations.Change.BlockCreate(card, canvas, io.hiki.core.ordering.FractionalIndex("a0"), "Fixture card"),
                    io.hiki.core.operations.Change.CanvasSet(card, io.hiki.core.canvas.CanvasField.Placement, io.hiki.core.canvas.CanvasJson.placementValue(placement)),
                ).status,
            )
            // Since schema 27 (docs/iterations.md): a saved iteration of the page (its row and content-addressed objects).
            val save = io.hiki.core.operations.Change.PageSaveIteration(
                page, io.hiki.core.iterations.IterationId(io.hiki.core.model.newUuidV7()), "Fixture iteration",
                io.hiki.core.comments.CommentAuthorRef.Person(server.accounts(this).userByUsername(FIXTURE_ADMIN)!!.id.value),
            )
            assertEquals(HttpStatusCode.OK, admin.push(workspaceId, device, save).status)
            // Since schema 28 (docs/files.md): a named file that isn't a picture, uploaded on Files.
            val nonce = io.hiki.core.files.FileIds.newNonce()
            val bytes = "Fixture file".encodeToByteArray()
            val uploaded = admin.request(io.ktor.http.HttpMethod.Put, io.hiki.core.files.FileApi.filePath(workspaceId, io.hiki.core.files.FileIds.derive(nonce, bytes))) {
                headers.append(io.hiki.core.files.FileApi.NONCE_HEADER, io.hiki.core.files.FileIds.nonceHex(nonce))
                headers.append(io.hiki.core.files.FileApi.NAME_HEADER, io.hiki.core.files.FileApi.encodeName("fixture.txt"))
                setBody(bytes)
            }
            assertEquals(HttpStatusCode.Created, uploaded.status, admin.lastBody)
            // Since accounts 17 (docs/publish.md §11): a custom address (Ready by a fake DNS answer).
            val addresses = io.hiki.server.publish.AddressService(
                server.accounts(this), io.hiki.server.publish.AddressDns("hiki.test", resolve = { listOf("192.0.2.80") }), server.clock,
            )
            assertTrue(addresses.add(FIXTURE_ADDRESS, io.hiki.server.accounts.Actor.System) is io.hiki.server.publish.AddressService.AddOutcome.Added)
        }
    }

    companion object {
        const val FIXTURE_ADMIN = "admin"
        const val FIXTURE_PASSWORD = "a long and unusual passphrase"
        const val FIXTURE_PAGE_TITLE = "Fixture page"
        const val FIXTURE_BLOCK_TEXT = "Fixture block text"
        const val FIXTURE_ADDRESS = "docs.fixture.example"

        /** Every fixture, oldest schema first. */
        internal fun fixtureDirectories(): List<File> {
            val root = SchemaFixtureTest::class.java.classLoader.getResource("schema-fixtures") ?: return emptyList()
            return File(root.toURI()).listFiles().orEmpty().filter { it.isDirectory }.sortedBy { it.name }
        }

        /** The workspace schema a fixture directory (`server<V>-accounts<A>`) was written with. */
        internal fun schemaVersionOf(fixture: File): Int = fixture.name.removePrefix("server").substringBefore("-").toInt()

        /** The fixture of the current schemas. */
        internal fun currentFixture(): File = fixtureDirectories().single { it.name == "server${ServerSchema.VERSION}-accounts${AccountsSchema.VERSION}" }

        /** A fresh data directory holding [fixture]'s databases (`accounts.db`, `workspaces/<id>.db`) and server key. */
        internal fun loadFixture(fixture: File): File {
            val dataDirectory = File(freshDataDirectory())
            File(dataDirectory, "workspaces").mkdirs()
            for (dump in fixture.listFiles()!!) {
                when {
                    dump.name == "accounts.sql" -> runScript(File(dataDirectory, "accounts.db"), dump.readText())
                    dump.name.startsWith("workspace-") -> runScript(File(dataDirectory, "workspaces/${dump.name.removePrefix("workspace-").removeSuffix(".sql")}.db"), dump.readText())
                    dump.name == "server-secret.key" -> dump.copyTo(File(dataDirectory, dump.name))
                }
            }
            return dataDirectory
        }

        internal fun runScript(database: File, script: String) {
            DriverManager.getConnection("jdbc:sqlite:${database.path}").use { connection -> connection.createStatement().use { it.executeUpdate(script) } }
        }

        internal fun tableExists(database: File, table: String): Boolean =
            DriverManager.getConnection("jdbc:sqlite:${database.path}").use { connection ->
                connection.prepareStatement("SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = ?").use { statement ->
                    statement.setString(1, table)
                    statement.executeQuery().use { result -> result.next(); result.getInt(1) == 1 }
                }
            }

        internal fun columnExists(database: File, table: String, column: String): Boolean =
            DriverManager.getConnection("jdbc:sqlite:${database.path}").use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery("PRAGMA table_info($table)").use { result ->
                        var found = false
                        while (result.next()) if (result.getString("name") == column) found = true
                        found
                    }
                }
            }

        internal fun count(database: File, sql: String): Long =
            DriverManager.getConnection("jdbc:sqlite:${database.path}").use { connection ->
                connection.createStatement().use { statement -> statement.executeQuery(sql).use { result -> result.next(); result.getLong(1) } }
            }

        internal fun schemaVersion(database: File): Int =
            DriverManager.getConnection("jdbc:sqlite:${database.path}").use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT value FROM meta WHERE key = 'schema_version'").use { result -> result.next(); result.getString(1).toInt() }
                }
            }
    }
}
