package io.hiki.server.sync

import io.hiki.core.databases.BoardOptions
import io.hiki.core.databases.DatabaseConfig
import io.hiki.core.databases.FieldRef
import io.hiki.core.databases.SavedViewId
import io.hiki.core.databases.StoredCode
import io.hiki.core.databases.ViewConfig
import io.hiki.core.databases.ViewKind
import io.hiki.core.databases.ViewSlot
import io.hiki.core.databases.ViewSlotId
import io.hiki.core.databases.fieldKey
import io.hiki.core.databases.parseDatabaseBlock
import io.hiki.core.databases.planCreateSavedView
import io.hiki.core.databases.renderDatabaseBlock
import io.hiki.core.model.BlockId
import io.hiki.core.model.ChoiceId
import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyId
import io.hiki.core.model.SelectChoice
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import io.hiki.server.SERVER_DATABASE_FILE
import io.hiki.server.openSqlDriver
import io.hiki.storage.SqliteHikiStore
import io.hiki.storage.SyncClient
import io.hiki.storage.SyncCycleOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/**
 * The all-at-once conversion of OPS 17 boards (ui-databases.md "Migration (production)"), through the real sync client
 * and server: a legacy board pushed by a device is converted by the server's follow-up in the same commit; one already
 * stored is converted by the start-up sweep; both devices converge on the same converted rows, and a second start
 * converts nothing more.
 */
class BoardMigrationSyncTest {
    private val directory: File = Files.createTempDirectory("hiki-board-migration").toFile()
    private val serverDirectory = File(directory, "server").apply { mkdirs() }
    private val server = RestartableServer(serverDirectory)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val stores = ArrayList<SqliteHikiStore>()

    @AfterTest
    fun cleanUp() = runBlocking<Unit> {
        stores.forEach { it.close() }
        server.close()
        scope.cancel()
        directory.deleteRecursively()
        Unit
    }

    private inner class Device(name: String) {
        val store: SqliteHikiStore = runBlocking { openClientStore(File(directory, "$name.db")) }.also(stores::add)
        private val sync = SyncClient(store, InProcessTransport({ server.service }), scope)

        suspend fun syncOnce() {
            assertIs<SyncCycleOutcome.Synced>(sync.syncOnce())
        }

        suspend fun view(blockId: BlockId, slotId: ViewSlotId): ViewConfig =
            (parseDatabaseBlock(store.stateView.block(blockId)!!.text)!!.views.getValue(slotId) as ViewSlot.Local).view
    }

    private suspend fun converge(vararg devices: Device) {
        repeat(2) { for (device in devices) device.syncOnce() }
        val serverState = server.service.replicaState()
        for (device in devices) assertEquals(serverState, device.store.replicaState())
    }

    private val assessment = TypeId.generate()
    private val kind = PropertyId.generate()
    private val written = SelectChoice(ChoiceId.generate(), "written")
    private val oral = SelectChoice(ChoiceId.generate(), "oral")
    private val kindKey get() = FieldRef.Property(assessment, listOf(kind)).fieldKey

    /** An OPS 17 board: `kind = board`, no options, its columns are the query's select group. */
    private fun legacyBoard(name: String) = ViewConfig(name, ViewKind.Board, StoredCode("pages(Assessment)\n  .where(it.kind != null)\n  .group(it.kind)"))

    private fun schema(page: PageId): List<Change> = listOf(
        Change.TypeCreate(assessment, "Assessment"),
        Change.PropertyCreate(kind, assessment, "kind", ValueType.Select(listOf(written, oral)), mayBeEmpty = true, position = FractionalIndex("a0")),
        Change.PageCreate(page, null, FractionalIndex("a0"), "School"),
    )

    @Test
    fun aPushedLegacyBoardIsConvertedInTheSameCommitAndReachesEveryDevice() = runBlocking<Unit> {
        assertEquals(0, server.service.awaitBoardAdoption())
        val laptop = Device("laptop")
        val phone = Device("phone")
        val page = PageId.generate()
        val blockId = BlockId.generate()
        val slotId = ViewSlotId.generate()
        val tableSlot = ViewSlotId.generate()
        val savedViewId = SavedViewId.generate()
        val config = DatabaseConfig(
            views = mapOf(
                slotId to ViewSlot.Local(FractionalIndex("a0"), view = legacyBoard("Board")),
                tableSlot to ViewSlot.Local(FractionalIndex("a1"), view = ViewConfig("Grouped", query = StoredCode("pages(Assessment).group(it.kind)"))),
            ),
        )
        laptop.store.commit(*(schema(page) + listOf(Change.BlockCreate(blockId, page, FractionalIndex("a0"), renderDatabaseBlock(config)), planCreateSavedView(savedViewId, legacyBoard("Saved board")))).toTypedArray())
        converge(laptop, phone)
        for (device in listOf(laptop, phone)) {
            val board = device.view(blockId, slotId)
            assertEquals(BoardOptions(columns = kindKey), board.board)
            assertEquals("pages(Assessment)\n  .where(it.kind != null)", board.query.text)
            // A grouped table is not a board: untouched.
            assertNull(device.view(blockId, tableSlot).board)
            val saved = device.store.loadSavedViews(listOf(savedViewId)).getValue(savedViewId).view!!
            assertEquals(BoardOptions(columns = kindKey), saved.board)
        }
        // Nothing is left for a later start.
        server.restart()
        assertEquals(0, server.service.awaitBoardAdoption())
        converge(laptop, phone)
    }

    @Test
    fun aStoredLegacyBoardIsConvertedByTheStartUpSweep() = runBlocking<Unit> {
        val laptop = Device("laptop-sweep")
        val phone = Device("phone-sweep")
        val page = PageId.generate()
        val blockId = BlockId.generate()
        val slotId = ViewSlotId.generate()
        // A table first (nothing to convert), synced to both devices.
        val table = DatabaseConfig(views = mapOf(slotId to ViewSlot.Local(FractionalIndex("a0"), view = ViewConfig("Board", query = StoredCode("pages(Assessment)\n  .where(it.kind != null)\n  .group(it.kind)")))))
        laptop.store.commit(*(schema(page) + Change.BlockCreate(blockId, page, FractionalIndex("a0"), renderDatabaseBlock(table))).toTypedArray())
        converge(laptop, phone)
        // The server's stored row becomes an OPS 17 board, as production holds them before the update (a second
        // connection; the server restarts right after, as a deploy does).
        val legacy = renderDatabaseBlock(DatabaseConfig(views = mapOf(slotId to ViewSlot.Local(FractionalIndex("a0"), view = legacyBoard("Board")))))
        openSqlDriver(serverDirectory.absolutePath, SERVER_DATABASE_FILE).use { driver ->
            driver.execute(null, "UPDATE blocks SET text = ? WHERE id = ?", 2) {
                bindString(0, legacy)
                bindString(1, blockId.value)
            }
        }
        server.restart()
        assertEquals(2, server.service.awaitBoardAdoption())
        converge(laptop, phone)
        for (device in listOf(laptop, phone)) {
            val board = device.view(blockId, slotId)
            assertEquals(ViewKind.Board, board.kind)
            assertEquals(BoardOptions(columns = kindKey), board.board)
            assertEquals("pages(Assessment)\n  .where(it.kind != null)", board.query.text)
        }
        server.restart()
        assertEquals(0, server.service.awaitBoardAdoption())
    }
}
