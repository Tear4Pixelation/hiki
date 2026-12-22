package io.hiki.server.sync

import io.hiki.core.databases.DatabaseConfig
import io.hiki.core.databases.SavedViewId
import io.hiki.core.databases.SavedViewState
import io.hiki.core.databases.ViewConfig
import io.hiki.core.databases.ViewField
import io.hiki.core.databases.ViewSlot
import io.hiki.core.databases.ViewSlotId
import io.hiki.core.databases.parseDatabaseBlock
import io.hiki.core.databases.planCreateSavedView
import io.hiki.core.databases.planDeleteSavedView
import io.hiki.core.databases.planEditSavedView
import io.hiki.core.databases.planInsertSavedView
import io.hiki.core.databases.planRestoreSavedView
import io.hiki.core.databases.planSaveAsReusableView
import io.hiki.core.databases.renderDatabaseBlock
import io.hiki.core.databases.resolveSlots
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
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
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Two devices racing on saved views (docs/databases.md D11.5): "delete everywhere" vs. inserting the view into a block,
 * delete vs. edit, and two devices saving the same view. Both server orders, through the real sync client and server;
 * the replicas must converge, nothing is lost, and a block showing a deleted view gets the placeholder.
 */
class SavedViewRaceTest {
    private val directory: File = Files.createTempDirectory("hiki-saved-view-race").toFile()
    private val server = RestartableServer(File(directory, "server").apply { mkdirs() })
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

        suspend fun config(blockId: BlockId): DatabaseConfig = parseDatabaseBlock(store.stateView.block(blockId)!!.text)!!
    }

    private suspend fun converge(vararg devices: Device) {
        repeat(2) { for (device in devices) device.syncOnce() }
        val serverState = server.service.replicaState()
        for (device in devices) assertEquals(serverState, device.store.replicaState())
    }

    private val view = ViewConfig("Class tests")

    private class Setup(val savedViewId: SavedViewId, val physicsBlock: BlockId, val mathsBlock: BlockId, val maths: PageId)

    /** Physics shows the saved view "Class tests"; Maths has a database block without it. */
    private suspend fun setup(laptop: Device, phone: Device): Setup {
        val physics = PageId.generate()
        val maths = PageId.generate()
        val physicsBlock = BlockId.generate()
        val mathsBlock = BlockId.generate()
        val savedViewId = SavedViewId.generate()
        val physicsConfig = DatabaseConfig(views = mapOf(ViewSlotId.generate() to ViewSlot.Saved(FractionalIndex("a0"), savedViewId = savedViewId)))
        val mathsConfig = DatabaseConfig(views = mapOf(ViewSlotId.generate() to ViewSlot.Local(FractionalIndex("a0"), view = ViewConfig("Table"))))
        laptop.store.commit(
            Change.PageCreate(physics, null, FractionalIndex("a0"), "Physics"),
            Change.PageCreate(maths, null, FractionalIndex("a1"), "Maths"),
            planCreateSavedView(savedViewId, view),
            Change.BlockCreate(physicsBlock, physics, FractionalIndex("a0"), renderDatabaseBlock(physicsConfig)),
            Change.BlockCreate(mathsBlock, maths, FractionalIndex("a0"), renderDatabaseBlock(mathsConfig)),
        )
        converge(laptop, phone)
        return Setup(savedViewId, physicsBlock, mathsBlock, maths)
    }

    @Test
    fun deleteEverywhereWhileAnotherDeviceInsertsTheViewInEitherOrder() = runBlocking<Unit> {
        for (deleteFirst in listOf(true, false)) {
            val laptop = Device("laptop-delete-$deleteFirst")
            val phone = Device("phone-delete-$deleteFirst")
            val setup = setup(laptop, phone)
            // Offline: the laptop deletes the saved view everywhere; the phone inserts it on Maths.
            laptop.store.commit(planDeleteSavedView(setup.savedViewId))
            val newSlot = ViewSlotId.generate()
            phone.store.commit(planInsertSavedView(setup.mathsBlock, phone.config(setup.mathsBlock), setup.savedViewId, newSlot))
            if (deleteFirst) {
                laptop.syncOnce()
                phone.syncOnce()
            } else {
                phone.syncOnce()
                laptop.syncOnce()
            }
            converge(laptop, phone)
            for (device in listOf(laptop, phone)) {
                val savedViews = device.store.loadSavedViews(listOf(setup.savedViewId))
                assertTrue(savedViews.getValue(setup.savedViewId).deleted)
                val maths = resolveSlots(device.config(setup.mathsBlock), savedViews)
                assertEquals(SavedViewState.Deleted("Class tests"), maths.single { it.slotId == newSlot }.saved, "the inserted view shows the placeholder")
                assertEquals(1, device.store.savedViewUsage(setup.savedViewId).count { it.pageId == setup.maths })
                assertTrue(device.store.loadSavedViews().none { it.id == setup.savedViewId }, "not listed as live")
            }
            // Restore (the placeholder's button) brings it back on every page.
            phone.store.commit(planRestoreSavedView(setup.savedViewId))
            converge(laptop, phone)
            val restored = laptop.store.loadSavedViews().single { it.id == setup.savedViewId }
            assertEquals("Class tests" to 2, restored.name to restored.pageCount)
        }
    }

    @Test
    fun deleteVersusEditKeepsTheEditOnTheTombstone() = runBlocking<Unit> {
        for (deleteFirst in listOf(true, false)) {
            val laptop = Device("laptop-edit-$deleteFirst")
            val phone = Device("phone-edit-$deleteFirst")
            val setup = setup(laptop, phone)
            laptop.store.commit(planDeleteSavedView(setup.savedViewId))
            phone.store.commit(*planEditSavedView(setup.savedViewId, view, view.copy(name = "Tests", showIncomplete = true)).toTypedArray())
            if (deleteFirst) {
                laptop.syncOnce()
                phone.syncOnce()
            } else {
                phone.syncOnce()
                laptop.syncOnce()
            }
            converge(laptop, phone)
            val row = laptop.store.loadSavedView(setup.savedViewId)!!
            assertTrue(row.deleted)
            assertEquals(view.copy(name = "Tests", showIncomplete = true), row.view)
        }
    }

    @Test
    fun twoDevicesEditingDifferentFieldsBothSurvive() = runBlocking<Unit> {
        val laptop = Device("laptop-fields")
        val phone = Device("phone-fields")
        val setup = setup(laptop, phone)
        laptop.store.commit(*planEditSavedView(setup.savedViewId, view, view.copy(name = "Tests")).toTypedArray())
        phone.store.commit(*planEditSavedView(setup.savedViewId, view, view.copy(footer = true)).toTypedArray())
        converge(laptop, phone)
        assertEquals(view.copy(name = "Tests", footer = true), phone.store.loadSavedView(setup.savedViewId)!!.view)
        assertEquals(listOf(ViewField.Name), planEditSavedView(setup.savedViewId, view, view.copy(name = "x")).map { it.field })
    }

    @Test
    fun twoDevicesSavingTheSameViewKeepBothSavedViews() = runBlocking<Unit> {
        val laptop = Device("laptop-save")
        val phone = Device("phone-save")
        val setup = setup(laptop, phone)
        val slotId = phone.config(setup.mathsBlock).views.keys.single()
        val fromLaptop = SavedViewId.generate()
        val fromPhone = SavedViewId.generate()
        laptop.store.commit(*planSaveAsReusableView(setup.mathsBlock, laptop.config(setup.mathsBlock), slotId, fromLaptop, "Maths tests").toTypedArray())
        phone.store.commit(*planSaveAsReusableView(setup.mathsBlock, phone.config(setup.mathsBlock), slotId, fromPhone, "Maths overview").toTypedArray())
        converge(laptop, phone)
        // The slot shows the later one (server order: the phone synced last); the other stays saved, used nowhere.
        val shown = (laptop.config(setup.mathsBlock).views.getValue(slotId) as ViewSlot.Saved).savedViewId
        assertEquals(fromPhone, shown)
        val summaries = laptop.store.loadSavedViews().associateBy { it.name }
        assertEquals(1, summaries.getValue("Maths overview").pageCount)
        assertEquals(0, summaries.getValue("Maths tests").pageCount)
        assertFalse(summaries.getValue("Maths tests").deleted)
    }
}
