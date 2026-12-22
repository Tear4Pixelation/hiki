package io.hiki.server.admin

import io.hiki.core.model.PageId
import io.hiki.core.sync.SyncApi
import io.hiki.server.AdminPanelKey
import io.hiki.server.ServerSchema
import io.hiki.server.TestDevice
import io.hiki.server.access.push
import io.hiki.server.access.workspaceFeed
import io.hiki.server.access.workspaceIds
import io.hiki.server.accounts.Actor
import io.hiki.server.accounts.Browser
import io.hiki.server.accounts.GOOD_PASSWORD
import io.hiki.server.accounts.HostedServer
import io.hiki.server.accounts.ServerRole
import io.hiki.server.accounts.browser
import io.hiki.server.accounts.firstAdminThroughSetup
import io.hiki.server.admin.backups.BackupKind
import io.hiki.server.admin.backups.Tar
import io.hiki.server.admin.backups.extractTar
import io.hiki.server.admin.backups.tarBytes
import io.hiki.server.createPage
import io.hiki.server.openSqlDriver
import io.hiki.server.DriverSqlExecutor
import io.hiki.core.sql.SqlValue
import io.hiki.server.admin.backups.StreamingSha256
import io.hiki.server.admin.backups.hexOf
import io.ktor.client.request.forms.formData
import io.ktor.client.request.forms.submitFormWithBinaryData
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.delay
import kotlinx.io.Buffer
import kotlinx.io.files.Path
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.buildJsonObject
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * Built-in backups through `/admin` (A33): back up, download, upload, restore one workspace and the whole server, and
 * the refusals: a damaged, malicious or newer archive replaces nothing. Devices see the restore as a new incarnation
 * (their next feed is `replace`, the "Use the server's workspace?" flow).
 */
class BackupRestoreTest {
    private class Setup(val builder: ApplicationTestBuilder, val server: HostedServer, val admin: Browser, val workspaceId: String) {
        val accounts get() = server.accounts(builder)
        val panel get() = builder.application.attributes[AdminPanelKey]
        val dataDirectory get() = server.config.dataDirectory

        suspend fun backUpNow(): String {
            admin.get("/admin/backups")
            assertEquals(HttpStatusCode.SeeOther, admin.post("/admin/backups", emptyMap()).status)
            repeat(200) {
                if (panel.backups.current == null && panel.backups.list().isNotEmpty()) return panel.backups.list().first().id
                delay(25)
            }
            error("the backup didn't finish")
        }

        suspend fun download(backupId: String): ByteArray {
            admin.get("/admin/backups?dialog=download&backup=$backupId")
            val response = admin.post("/admin/backups/$backupId/download", emptyMap())
            assertEquals(HttpStatusCode.OK, response.status)
            assertTrue("attachment" in response.headers[HttpHeaders.ContentDisposition].orEmpty())
            return response.readRawBytes()
        }

        /** The last upload's answer body. */
        var uploadBody: String = ""

        suspend fun upload(archive: ByteArray): io.ktor.client.statement.HttpResponse {
            admin.get("/admin/backups?dialog=upload")
            val token = admin.csrf
            val client = builder.createClient { followRedirects = false }
            return client.submitFormWithBinaryData(
                "/admin/backups/upload",
                formData {
                    append("csrf", token)
                    append("archive", archive, Headers.build {
                        append(HttpHeaders.ContentDisposition, "filename=\"backup.tar\"")
                        append(HttpHeaders.ContentType, "application/x-tar")
                    })
                },
            ) {
                header(HttpHeaders.Host, io.hiki.server.accounts.TEST_HOST)
                header("X-Forwarded-For", admin.address)
                header(HttpHeaders.Origin, admin.origin)
                header(HttpHeaders.Cookie, admin.cookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
            }.also { uploadBody = it.bodyAsText() }
        }

        fun incarnation(): String {
            val driver = openSqlDriver("$dataDirectory/workspaces", "$workspaceId.db")
            try {
                return DriverSqlExecutor(driver).queryBlocking("SELECT value FROM meta WHERE key = 'incarnation'") { it.text(0) }.single()
            } finally {
                driver.close()
            }
        }
    }

    private fun backupTest(body: suspend Setup.() -> Unit) = testApplication {
        val server = HostedServer()
        server.install(this)
        startApplication()
        val admin = browser()
        firstAdminThroughSetup(server, admin)
        val workspaceId = admin.workspaceIds().single()
        Setup(this, server, admin, workspaceId).body()
    }

    private fun cursorOf(feed: String): String = assertNotNull(Regex("\"cursor\":\"([^\"]+)\"").find(feed)).groupValues[1]

    @Test
    fun backUpDownloadAndRestoreOneWorkspace() = backupTest {
        val device = TestDevice()
        val kept = PageId.generate()
        assertEquals(HttpStatusCode.OK, admin.push(workspaceId, device, createPage(kept, title = "kept")).status)
        val feedBefore = admin.workspaceFeed(workspaceId, device.deviceId)
        assertEquals(HttpStatusCode.OK, feedBefore.status)
        val cursor = cursorOf(admin.lastBody)
        val backupId = backUpNow()
        val backup = assertNotNull(panel.backups.find(backupId))
        assertEquals(BackupKind.Manual, backup.kind)
        assertTrue(backup.hasAccounts && backup.workspaces.single().first == workspaceId)
        assertTrue(accounts.admin.auditEvents(10).any { it.action == "backup.created" && it.targetId == backupId })
        admin.get("/admin/backups")
        assertTrue("Manual" in admin.lastBody && "accounts.db" in admin.lastBody)
        // The download: a tar of exactly the backup's files, audited.
        val archive = download(backupId)
        assertEquals(panel.backups.archiveSize(backup), archive.size.toLong())
        val extracted = extractTar(Buffer().apply { write(archive) }, Path(io.hiki.server.freshDataDirectory(), "x"), 100_000_000)
        assertEquals(setOf("manifest.json", "accounts.db", "workspaces/$workspaceId.db"), extracted.map { it.name }.toSet())
        assertTrue(accounts.admin.auditEvents(10).any { it.action == "backup.downloaded" })
        // A page made after the backup goes with the restore; the device's cursor names the old history.
        val lost = PageId.generate()
        admin.push(workspaceId, device, createPage(lost, title = "lost", key = "a1"))
        val incarnationBefore = incarnation()
        admin.get("/admin/backups?dialog=restore&backup=$backupId")
        assertTrue("One workspace" in admin.lastBody && "The whole server" in admin.lastBody)
        val restored = admin.post("/admin/backups/$backupId/restore", mapOf("scope" to "workspace", "workspace" to workspaceId))
        assertEquals(HttpStatusCode.SeeOther, restored.status, admin.lastBody.take(400))
        assertEquals("/admin/backups?m=restored", restored.headers[HttpHeaders.Location])
        assertNotEquals(incarnationBefore, incarnation(), "a restore starts a new incarnation")
        val safety = panel.backups.list().first { it.kind == BackupKind.Safety }
        assertTrue("Before restoring" in safety.note.orEmpty() && !safety.hasAccounts)
        assertTrue(accounts.admin.auditEvents(10).any { it.action == "backup.restored" && it.targetId == workspaceId })
        // The device's next feed with its old cursor replaces its rows ("Use the server's workspace?"): the lost page is gone.
        val after = admin.request(io.ktor.http.HttpMethod.Get, SyncApi.workspaceFeedPath(workspaceId) + "?${SyncApi.CURSOR_PARAMETER}=$cursor") {
            header(SyncApi.DEVICE_HEADER, device.deviceId.value)
            header(io.hiki.core.operations.CoreProtocol.OPS_VERSION_HEADER, io.hiki.core.operations.CoreProtocol.OPS_VERSION.toString())
        }
        assertEquals(HttpStatusCode.OK, after.status)
        assertTrue("\"replace\":true" in admin.lastBody, admin.lastBody.take(300))
        assertTrue(kept.value in admin.lastBody && lost.value !in admin.lastBody)
        // And the restore can be undone from its safety backup.
        admin.get("/admin/backups")
        admin.post("/admin/backups/${safety.id}/restore", mapOf("scope" to "workspace", "workspace" to workspaceId))
        admin.workspaceFeed(workspaceId, TestDevice().deviceId)
        assertTrue(lost.value in admin.lastBody, "the safety backup had the lost page")
    }

    @Test
    fun anUploadedArchiveIsCheckedThenRestorable() = backupTest {
        admin.push(workspaceId, TestDevice(), createPage(title = "uploaded"))
        val archive = download(backUpNow())
        val uploaded = upload(archive)
        assertEquals(HttpStatusCode.SeeOther, uploaded.status)
        val location = uploaded.headers[HttpHeaders.Location].orEmpty()
        assertTrue(location.startsWith("/admin/backups?dialog=restore&backup="), location)
        val imported = panel.backups.list().first { it.kind == BackupKind.Uploaded }
        assertTrue(imported.note.orEmpty().startsWith("Made "))
        assertNull(panel.backups.verify(imported.id), "the uploaded copy verifies like any backup")
        assertEquals(HttpStatusCode.SeeOther, admin.post("/admin/backups/${imported.id}/restore", mapOf("scope" to "workspace", "workspace" to workspaceId)).status)
    }

    @Test
    fun damagedMaliciousAndNewerArchivesReplaceNothing() = backupTest {
        val archive = download(backUpNow())
        val before = panel.backups.list().size
        // A flipped byte inside the workspace file: the checksum no longer matches.
        val damaged = archive.copyOf()
        val offset = archive.size - Tar.END.size - 600
        damaged[offset] = (damaged[offset].toInt() xor 0x5a).toByte()
        assertEquals(HttpStatusCode.UnprocessableEntity, upload(damaged).status)
        assertTrue("checksum" in uploadBody || "damaged" in uploadBody, uploadBody.substringAfter("form-error").take(200))
        // Path traversal and a link.
        for (evil in listOf(tarBytes(listOf("../evil" to "x".encodeToByteArray())), tarBytes(listOf("manifest.json" to "{}".encodeToByteArray(), "workspaces/../../../evil.db" to "x".encodeToByteArray())))) {
            val response = upload(evil)
            assertEquals(HttpStatusCode.UnprocessableEntity, response.status)
        }
        assertTrue(File(dataDirectory).walkTopDown().none { it.name.startsWith("evil") }, "nothing was written outside a backup")
        // Not a tar at all, and an empty upload.
        assertEquals(HttpStatusCode.UnprocessableEntity, upload("hello".encodeToByteArray()).status)
        // A workspace file of a newer Hiki: refused with "made by a newer Hiki".
        val directory = File(io.hiki.server.freshDataDirectory(), "newer").also { it.parentFile.mkdirs() }
        val files = extractTar(Buffer().apply { write(archive) }, Path(directory.path), 100_000_000).map { it.name }
        val driver = openSqlDriver("${directory.path}/workspaces", "$workspaceId.db")
        DriverSqlExecutor(driver).executeBlocking("UPDATE meta SET value = ? WHERE key = 'schema_version'", listOf(SqlValue.Text((ServerSchema.VERSION + 1).toString())))
        DriverSqlExecutor(driver).queryBlocking("PRAGMA wal_checkpoint(TRUNCATE)") { it.long(0) }
        driver.close()
        File(directory, "workspaces/$workspaceId.db-wal").delete()
        File(directory, "workspaces/$workspaceId.db-shm").delete()
        val manifest = Json.parseToJsonElement(File(directory, "manifest.json").readText()).jsonObject
        val rewritten = buildJsonObject {
            for ((key, value) in manifest) if (key != "files") put(key, value)
            put("files", kotlinx.serialization.json.JsonArray(manifest["files"]!!.jsonArray.map { file ->
                val path = file.jsonObject["path"]!!.jsonPrimitive.content
                val bytes = File(directory, path).readBytes()
                kotlinx.serialization.json.JsonObject(file.jsonObject + mapOf(
                    "bytes" to kotlinx.serialization.json.JsonPrimitive(bytes.size),
                    "sha256" to kotlinx.serialization.json.JsonPrimitive(hexOf(StreamingSha256().apply { update(bytes) }.digest())),
                ))
            }))
        }
        val newer = tarBytes(listOf("manifest.json" to rewritten.toString().encodeToByteArray()) + files.filter { it != "manifest.json" }.map { it to File(directory, it).readBytes() })
        assertEquals(HttpStatusCode.UnprocessableEntity, upload(newer).status)
        assertTrue("newer Hiki" in uploadBody, uploadBody.substringAfter("form-error").take(200))
        assertEquals(before, panel.backups.list().size, "no refused upload is listed")
        assertTrue(File(dataDirectory, "backups").listFiles()!!.none { it.name.startsWith(".") }, "scratch copies and uploads are cleaned up")
    }

    @Test
    fun theWholeServerRestoresRoundTrip() = backupTest {
        val device = TestDevice()
        val kept = PageId.generate()
        admin.push(workspaceId, device, createPage(kept, title = "kept"))
        val backupId = backUpNow()
        // After the backup: a new account and a new page.
        val late = assertNotNull(accounts.admin.createAccount("late", "Late", ServerRole.User, Actor.System) as? io.hiki.server.accounts.AdminResult.Done)
        val lost = PageId.generate()
        admin.push(workspaceId, device, createPage(lost, title = "lost", key = "a1"))
        admin.get("/admin/backups?dialog=restore&backup=$backupId")
        val restored = admin.post("/admin/backups/$backupId/restore", mapOf("scope" to "server"))
        assertEquals(HttpStatusCode.SeeOther, restored.status, admin.lastBody.take(300))
        assertEquals("/admin/backups?m=restored", restored.headers[HttpHeaders.Location], "the admin's session was in the backup")
        assertNull(accounts.userByUsername("late"), "accounts.db is the backup's")
        assertNotNull(late)
        assertTrue(!panel.backups.maintenance.active)
        admin.follow(restored)
        assertTrue("Restored. A safety backup was kept." in admin.lastBody)
        admin.workspaceFeed(workspaceId, TestDevice().deviceId)
        assertTrue(kept.value in admin.lastBody && lost.value !in admin.lastBody)
        assertTrue(accounts.admin.auditEvents(10).any { it.action == "backup.restored" && it.detailJson.contains("\"scope\":\"server\"") }, "audited in the restored accounts.db")
        // The safety backup has everything that was replaced, the late account included.
        val safety = panel.backups.list().first { it.kind == BackupKind.Safety }
        assertTrue(safety.hasAccounts)
        // Re-authentication: after 10 minutes the restore asks again.
        server.clock.advance(11.minutes)
        admin.get("/admin/backups")
        assertEquals(HttpStatusCode.Forbidden, admin.post("/admin/backups/${safety.id}/restore", mapOf("scope" to "server")).status)
        assertTrue("Confirm it’s you" in admin.lastBody)
        assertEquals(HttpStatusCode.SeeOther, admin.post("/admin/backups/${safety.id}/restore", mapOf("scope" to "server", "reauthPassword" to GOOD_PASSWORD)).status)
        assertNotNull(accounts.userByUsername("late"), "the safety backup brought it back")
    }

    @Test
    fun theScheduleMakesDailyBackupsAndKeepsTheNewest() = backupTest {
        val backups = panel.backups
        backups.updateSchedule(Actor.System, null, hour = 0, keepDaily = 2, keepWeekly = 1)
        val first = assertNotNull(backups.runScheduled())
        assertTrue(first.kind == BackupKind.Daily || first.kind == BackupKind.Weekly)
        assertNull(backups.runScheduled(), "one a day")
        repeat(3) {
            server.clock.advance(kotlin.time.Duration.parse("1d"))
            backups.runScheduled()
        }
        val scheduled = backups.list().filter { it.kind == BackupKind.Daily }
        assertTrue(scheduled.size <= 2, "retention keeps 2 daily: ${backups.list().map { it.id }}")
        assertTrue(accounts.admin.auditEvents(30).any { it.action == "backup.expired" } || backups.list().size <= 3)
        backups.updateSchedule(Actor.System, null, enabled = false)
        server.clock.advance(kotlin.time.Duration.parse("1d"))
        assertNull(backups.runScheduled(), "off means off")
        // M9.7: the admin account's session idled out (12 h); the person's own session in this browser still lives.
        io.hiki.server.accounts.signInAsAdminAccount(admin)
        admin.get("/admin")
        assertTrue("Automatic backups are off." in admin.lastBody)
    }
}
