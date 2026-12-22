package io.hiki.server

import io.hiki.core.databases.ColumnConfig
import io.hiki.core.databases.DatabaseConfig
import io.hiki.core.databases.DatabaseField
import io.hiki.core.databases.SavedViewId
import io.hiki.core.databases.SharedFieldTarget
import io.hiki.core.databases.StoredCode
import io.hiki.core.databases.ViewConfig
import io.hiki.core.databases.ViewField
import io.hiki.core.databases.ViewSlot
import io.hiki.core.databases.ViewSlotId
import io.hiki.core.databases.fieldValue
import io.hiki.core.databases.parseDatabaseBlock
import io.hiki.core.databases.renderDatabaseBlock
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.operations.CoreProtocol
import io.hiki.core.operations.RejectionReason
import io.hiki.core.ordering.FractionalIndex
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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * G22 on the server: `view.renameSharedField` (OPS_VERSION 13) is validated and applied like `formula.rewrite` — a
 * compare-and-set on the old key, an edit ordered first moves with it — and a database written at OPS 12 accepts it.
 */
class SharedFieldRenameSyncTest {
    private val page = PageId.generate()
    private val block = BlockId.generate()
    private val slot = ViewSlotId.generate()
    private val position = FractionalIndex("a0")

    private fun setup(device: TestDevice) = device.operation(
        Change.PageCreate(page, null, position, "Reading"),
        Change.BlockCreate(
            block, page, position,
            renderDatabaseBlock(DatabaseConfig(views = mapOf(slot to ViewSlot.Local(position, view = ViewConfig("Table", query = StoredCode("pages(Book)"), columns = mapOf("s:date:due" to ColumnConfig(position, 150))))))),
        ),
    )

    private fun columnsOf(text: String) = (parseDatabaseBlock(text)!!.views.getValue(slot) as ViewSlot.Local).view.columns

    @Test
    fun anEditOrderedBeforeTheRenameMovesWithItAndStaleRenamesAreNoOps() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val client = testClient(server)
        val device = TestDevice()
        client.push(setup(device))
        val resize = device.operation(Change.DatabaseSet(block, DatabaseField.View(slot, ViewField.Column("s:date:due")), fieldValue(ColumnConfig.serializer(), ColumnConfig(position, 300))))
        val rename = device.operation(Change.RenameSharedField(SharedFieldTarget.Block(block), "date", "due", "deadline"))
        val stale = device.operation(Change.RenameSharedField(SharedFieldTarget.Block(block), "date", "due", "deadline"))
        assertEquals(listOf(PushResult.Accepted, PushResult.Accepted, PushResult.Accepted), client.push(resize, rename, stale).results)
        val text = client.fullFeedLines().mapNotNull { it.block }.single { it.id == block }.text
        assertEquals(mapOf("s:date:deadline" to ColumnConfig(position, 300)), columnsOf(text))
    }

    @Test
    fun malformedOrMissingTargetsAreRejected() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val client = testClient(server)
        val device = TestDevice()
        client.push(setup(device))
        val cases = listOf(
            Change.RenameSharedField(SharedFieldTarget.Block(block), "da:te", "due", "deadline") to RejectionReason.Malformed,
            Change.RenameSharedField(SharedFieldTarget.Block(block), "date", "due", "") to RejectionReason.Malformed,
            Change.RenameSharedField(SharedFieldTarget.SavedView(SavedViewId.generate()), "date", "due", "deadline") to RejectionReason.NotFound,
        )
        for ((change, reason) in cases) {
            val result = assertIs<PushResult.Rejected>(client.push(device.operation(change)).results.single(), "$change")
            assertEquals(reason, result.reason, "$change")
        }
    }

    @Test
    fun aServerDatabaseWrittenAtOpsVersion12AcceptsTheNewKind() {
        val dataDirectory = freshDataDirectory()
        SystemFileSystem.createDirectories(Path(dataDirectory))
        val previous = openSqlDriver(dataDirectory, SERVER_DATABASE_FILE)
        val executor = DriverSqlExecutor(previous)
        for (statement in ServerSchema.createAll) executor.executeBlocking(statement)
        executor.executeBlocking(ServerSchema.UPSERT_META, listOf(SqlValue.Text(ServerSchema.SCHEMA_VERSION_KEY), SqlValue.Text(ServerSchema.VERSION.toString())))
        executor.executeBlocking(ServerSchema.UPSERT_META, listOf(SqlValue.Text(ServerSchema.OPS_VERSION_KEY), SqlValue.Text("12")))
        previous.close()
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            SyncService.open(openSqlDriver(dataDirectory, SERVER_DATABASE_FILE), scope).close()
            scope.cancel()
        }
        val reopened = openSqlDriver(dataDirectory, SERVER_DATABASE_FILE)
        val stored = DriverSqlExecutor(reopened).queryBlocking(ServerSchema.SELECT_META, listOf(SqlValue.Text(ServerSchema.OPS_VERSION_KEY))) { it.text(0) }
        assertEquals(listOf(CoreProtocol.OPS_VERSION.toString()), stored)
        assertTrue(CoreProtocol.OPS_VERSION > 12, "the stored version is raised to the current one")
        reopened.close()
    }
}
