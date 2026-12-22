package io.hiki.server.sync

import io.hiki.core.databases.DatabaseConfig
import io.hiki.core.databases.SavedViewId
import io.hiki.core.databases.StoredCode
import io.hiki.core.databases.ViewConfig
import io.hiki.core.databases.ViewSlot
import io.hiki.core.databases.ViewSlotId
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

/**
 * OPS 20's rewrite of row sorts and row wheres after `.group(…)` (databases.md D2.1, D2.8, decided 2026-11-25), through the real sync client
 * and server: an OPS 19 workspace whose stored queries read `.group(k).sort(s)` (rows sorted within groups) is rewritten
 * to `.sort(s).group(k)` by the start-up sweep; a query of the old shape pushed later is rewritten in the same commit;
 * real group sorts are left alone; both devices converge on the server's rows, and a restart rewrites nothing more.
 */
class GroupSortMigrationSyncTest {
    private val directory: File = File("build/test-tmp").apply { mkdirs() }.let { Files.createTempDirectory(it.toPath(), "hiki-group-sort").toFile() }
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

        suspend fun query(blockId: BlockId, slotId: ViewSlotId): String =
            (parseDatabaseBlock(store.stateView.block(blockId)!!.text)!!.views.getValue(slotId) as ViewSlot.Local).view.query.text
    }

    private suspend fun converge(vararg devices: Device) {
        repeat(2) { for (device in devices) device.syncOnce() }
        val serverState = server.service.replicaState()
        for (device in devices) assertEquals(serverState, device.store.replicaState())
    }

    private val assessment = TypeId.generate()
    private val kind = PropertyId.generate()
    private val grade = PropertyId.generate()
    private val written = SelectChoice(ChoiceId.generate(), "written")
    private val oral = SelectChoice(ChoiceId.generate(), "oral")

    private fun schema(page: PageId): List<Change> = listOf(
        Change.TypeCreate(assessment, "Assessment"),
        Change.PropertyCreate(kind, assessment, "kind", ValueType.Select(listOf(written, oral)), mayBeEmpty = true, position = FractionalIndex("a0")),
        Change.PropertyCreate(grade, assessment, "grade", ValueType.Number, mayBeEmpty = true, position = FractionalIndex("a1")),
        Change.PageCreate(page, null, FractionalIndex("a0"), "School"),
    )

    private val oldRowSort = "pages(Assessment)\n  .where(it.grade > 1)\n  .group(it.kind)\n  .sort(desc(it.grade), it.title())"
    private val rewritten = "pages(Assessment)\n  .where(it.grade > 1)\n  .sort(desc(it.grade), it.title())\n  .group(it.kind)"
    private val groupSort = "pages(Assessment)\n  .group(it.kind)\n  .sort(desc(it.avg(it.grade)))"

    // After .group everything is about groups (2026-11-25): an OPS 19 row where (and a sort) after the group moves
    // before it; a group filter is left alone.
    private val oldRowWhere = "pages(Assessment)\n  .group(it.kind)\n  .where(it.grade > 1)\n  .sort(desc(it.grade))"
    private val rewrittenWhere = "pages(Assessment)\n  .where(it.grade > 1)\n  .sort(desc(it.grade))\n  .group(it.kind)"
    private val groupFilter = "pages(Assessment)\n  .group(it.kind)\n  .where(it.count() > 1)\n  .sort(it.key)"

    @Test
    fun anOps19WorkspaceIsRewrittenAtStartAndConvergesOnTwoDevices() = runBlocking<Unit> {
        val laptop = Device("laptop")
        val phone = Device("phone")
        val page = PageId.generate()
        val blockId = BlockId.generate()
        val rowSlot = ViewSlotId.generate()
        val groupSlot = ViewSlotId.generate()
        val whereSlot = ViewSlotId.generate()
        val filterSlot = ViewSlotId.generate()
        fun config(rowQuery: String, whereQuery: String) = DatabaseConfig(
            views = mapOf(
                rowSlot to ViewSlot.Local(FractionalIndex("a0"), view = ViewConfig("Rows", query = StoredCode(rowQuery))),
                groupSlot to ViewSlot.Local(FractionalIndex("a1"), view = ViewConfig("Groups", query = StoredCode(groupSort))),
                whereSlot to ViewSlot.Local(FractionalIndex("a2"), view = ViewConfig("Where", query = StoredCode(whereQuery))),
                filterSlot to ViewSlot.Local(FractionalIndex("a3"), view = ViewConfig("Filter", query = StoredCode(groupFilter))),
            ),
        )
        laptop.store.commit(*(schema(page) + Change.BlockCreate(blockId, page, FractionalIndex("a0"), renderDatabaseBlock(config("pages(Assessment)", "pages(Assessment)")))).toTypedArray())
        converge(laptop, phone)
        // The server's stored row as an OPS 19 server holds it: a row sort written after the group (a second
        // connection; the server restarts right after, as a deploy does).
        openSqlDriver(serverDirectory.absolutePath, SERVER_DATABASE_FILE).use { driver ->
            driver.execute(null, "UPDATE blocks SET text = ? WHERE id = ?", 2) {
                bindString(0, renderDatabaseBlock(config(oldRowSort, oldRowWhere)))
                bindString(1, blockId.value)
            }
        }
        server.restart()
        assertEquals(2, server.service.awaitBoardAdoption(), "two views rewritten; the group sort and group filter are left alone")
        converge(laptop, phone)
        for (device in listOf(laptop, phone)) {
            assertEquals(rewritten, device.query(blockId, rowSlot))
            assertEquals(groupSort, device.query(blockId, groupSlot))
            assertEquals(rewrittenWhere, device.query(blockId, whereSlot))
            assertEquals(groupFilter, device.query(blockId, filterSlot))
        }
        // A restart rewrites nothing more.
        server.restart()
        assertEquals(0, server.service.awaitBoardAdoption())
        converge(laptop, phone)
    }

    @Test
    fun aPushedOldShapeIsRewrittenInTheSameCommitAndReachesEveryDevice() = runBlocking<Unit> {
        assertEquals(0, server.service.awaitBoardAdoption())
        val laptop = Device("laptop-push")
        val phone = Device("phone-push")
        val page = PageId.generate()
        val blockId = BlockId.generate()
        val rowSlot = ViewSlotId.generate()
        val groupSlot = ViewSlotId.generate()
        val whereSlot = ViewSlotId.generate()
        val savedViewId = SavedViewId.generate()
        val config = DatabaseConfig(
            views = mapOf(
                rowSlot to ViewSlot.Local(FractionalIndex("a0"), view = ViewConfig("Rows", query = StoredCode(oldRowSort))),
                groupSlot to ViewSlot.Local(FractionalIndex("a1"), view = ViewConfig("Groups", query = StoredCode(groupSort))),
                whereSlot to ViewSlot.Local(FractionalIndex("a2"), view = ViewConfig("Where", query = StoredCode(oldRowWhere))),
            ),
        )
        // What an outbox written by an OPS 19 build holds when it is pushed after the update.
        laptop.store.commit(
            *(schema(page) + listOf(
                Change.BlockCreate(blockId, page, FractionalIndex("a0"), renderDatabaseBlock(config)),
                planCreateSavedView(savedViewId, ViewConfig("Saved", query = StoredCode(oldRowSort))),
            )).toTypedArray(),
        )
        converge(laptop, phone)
        for (device in listOf(laptop, phone)) {
            assertEquals(rewritten, device.query(blockId, rowSlot))
            assertEquals(groupSort, device.query(blockId, groupSlot))
            assertEquals(rewrittenWhere, device.query(blockId, whereSlot))
            assertEquals(rewritten, device.store.loadSavedViews(listOf(savedViewId)).getValue(savedViewId).view!!.query.text)
        }
        server.restart()
        assertEquals(0, server.service.awaitBoardAdoption())
        converge(laptop, phone)
    }
}
