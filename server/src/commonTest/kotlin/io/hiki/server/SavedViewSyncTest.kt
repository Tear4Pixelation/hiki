package io.hiki.server

import io.hiki.core.databases.SavedViewId
import io.hiki.core.databases.ViewConfig
import io.hiki.core.databases.ViewField
import io.hiki.core.databases.planCreateSavedView
import io.hiki.core.databases.planDeleteSavedView
import io.hiki.core.databases.planRenameSavedView
import io.hiki.core.databases.renderSavedViewConfig
import io.hiki.core.model.SavedView
import io.hiki.core.operations.Change
import io.hiki.core.operations.RejectionReason
import io.hiki.core.sql.SharedSchema
import io.hiki.core.sql.SqlValue
import io.hiki.core.sync.PushResult
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** Saved views on the server (docs/databases.md D11): push, pull, rejections, snapshot lines, schema migration. */
class SavedViewSyncTest {
    private val savedViewId = SavedViewId.generate()
    private val view = ViewConfig("Class tests")

    @Test
    fun savedViewsArePushedPulledAndInTheSnapshot() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val client = testClient(server)
        val device = TestDevice()
        val create = device.operation(planCreateSavedView(savedViewId, view))
        assertEquals(listOf(PushResult.Accepted), client.push(create).results)
        val rename = device.operation(planRenameSavedView(savedViewId, "Tests"))
        val delete = device.operation(planDeleteSavedView(savedViewId))
        assertEquals(listOf(PushResult.Accepted, PushResult.Accepted), client.push(rename, delete).results)
        assertEquals(listOf(create, rename, delete), serverLog(after = 0).operations.map { it.operation })

        val lines = client.fullFeedLines()
        assertEquals(listOf(SavedView(savedViewId, renderSavedViewConfig(ViewConfig("Tests")), deleted = true)), lines.mapNotNull { it.savedView })
        assertEquals(1, lines.count { it.savedView != null })
    }

    @Test
    fun invalidSavedViewChangesAreRejected() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val client = testClient(server)
        val device = TestDevice()
        client.push(device.operation(planCreateSavedView(savedViewId, view)))
        val cases = listOf(
            planCreateSavedView(savedViewId, view) to RejectionReason.AlreadyExists,
            planCreateSavedView(SavedViewId.generate(), view.copy(name = "")) to RejectionReason.Malformed,
            Change.SavedViewSet(savedViewId, ViewField.Name, null) to RejectionReason.Malformed,
            Change.SavedViewSet(SavedViewId.generate(), ViewField.Name, JsonPrimitive("x")) to RejectionReason.NotFound,
            Change.SavedViewDelete(SavedViewId("not-a-uuid")) to RejectionReason.Malformed,
        )
        for ((change, reason) in cases) {
            val result = assertIs<PushResult.Rejected>(client.push(device.operation(change)).results.single(), "$change")
            assertEquals(reason, result.reason, "$change")
        }
        assertEquals(1, serverLog(after = 0).latestSequence, "nothing was logged")
    }

    @Test
    fun aVersion7ServerDatabaseMigratesToSavedViews() {
        val dataDirectory = freshDataDirectory()
        SystemFileSystem.createDirectories(Path(dataDirectory))
        // A database as phase A left it: schema 7 with a page; no saved_views table.
        val version7 = openSqlDriver(dataDirectory, SERVER_DATABASE_FILE)
        val executor = DriverSqlExecutor(version7)
        for (statement in ServerSchema.createAll.filterNot { it in ServerSchema.rowFeedM8 + SharedSchema.savedViewsM7 + SharedSchema.computedPropertiesM7 }) executor.executeBlocking(statement)
        executor.executeBlocking(ServerSchema.UPSERT_META, listOf(SqlValue.Text(ServerSchema.SCHEMA_VERSION_KEY), SqlValue.Text("7")))
        executor.executeBlocking(ServerSchema.UPSERT_META, listOf(SqlValue.Text(ServerSchema.OPS_VERSION_KEY), SqlValue.Text("9")))
        executor.executeBlocking("INSERT INTO pages(id, parent_id, position, title, deleted) VALUES ('00000000-0000-7000-8000-000000000001', NULL, 'a0', 'Kept', 0)")
        version7.close()

        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            SyncService.open(openSqlDriver(dataDirectory, SERVER_DATABASE_FILE), scope).close()
            scope.cancel()
        }
        val migratedDriver = openSqlDriver(dataDirectory, SERVER_DATABASE_FILE)
        val migrated = DriverSqlExecutor(migratedDriver)
        val version = migrated.queryBlocking(ServerSchema.SELECT_META, listOf(SqlValue.Text(ServerSchema.SCHEMA_VERSION_KEY))) { it.text(0) }
        assertEquals(listOf(ServerSchema.VERSION.toString()), version)
        assertEquals(listOf("Kept"), migrated.queryBlocking("SELECT title FROM pages") { it.text(0) })
        assertEquals(listOf(0L), migrated.queryBlocking("SELECT COUNT(*) FROM saved_views") { it.long(0) })
        migratedDriver.close()
    }
}
