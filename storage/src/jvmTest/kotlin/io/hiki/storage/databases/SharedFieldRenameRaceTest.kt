package io.hiki.storage.databases

import io.hiki.storage.applyAsFeed
import io.hiki.core.databases.AggregateKind
import io.hiki.core.databases.ColumnConfig
import io.hiki.core.databases.DatabaseConfig
import io.hiki.core.databases.DatabaseField
import io.hiki.core.databases.FieldRef
import io.hiki.core.databases.FooterCell
import io.hiki.core.databases.SavedViewId
import io.hiki.core.databases.StoredCode
import io.hiki.core.databases.ViewConfig
import io.hiki.core.databases.ViewField
import io.hiki.core.databases.ViewSlot
import io.hiki.core.databases.ViewSlotId
import io.hiki.core.databases.fieldKey
import io.hiki.core.databases.fieldValue
import io.hiki.core.databases.mentionsSharedField
import io.hiki.core.databases.parseDatabaseBlock
import io.hiki.core.databases.parseSavedViewConfig
import io.hiki.core.databases.planFormulaRewrites
import io.hiki.core.databases.planSharedFieldRenames
import io.hiki.core.databases.renderDatabaseBlock
import io.hiki.core.databases.savedViewValue
import io.hiki.core.lang.schemaRenamesOf
import io.hiki.core.model.BlockId
import io.hiki.core.model.DeviceId
import io.hiki.core.model.OperationId
import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyId
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.operations.HikiJson
import io.hiki.core.operations.Operation
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.properties.planRenameProperty
import io.hiki.storage.SqliteHikiStore
import io.hiki.storage.commit
import io.hiki.storage.newTestDirectory
import io.hiki.storage.openTestStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.time.Instant

/**
 * G22 end to end: device A renames the shareable `due` of Book and Task to `deadline` (with the view changes the
 * planners add); device B, not having seen the rename, adds a footer on the old shared key in a database block and a
 * column on it in a saved view. The server orders them either way; each device integrates the server's log, its engine
 * follows up, the follow-ups are pushed too. Both devices converge with B's additions under the new key and no view
 * naming the old one.
 */
class SharedFieldRenameRaceTest {
    private val directory = newTestDirectory()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val receivedAt = Instant.parse("2026-11-15T10:00:00Z")

    private val book = TypeId.generate()
    private val task = TypeId.generate()
    private val bookDue = PropertyId.generate()
    private val taskDue = PropertyId.generate()
    private val page = PageId.generate()
    private val databaseBlock = BlockId.generate()
    private val slot = ViewSlotId.generate()
    private val savedView = SavedViewId.generate()

    @AfterTest
    fun cleanUp() {
        scope.cancel()
        directory.deleteRecursively()
    }

    private val log = ArrayList<Operation>()
    private val integrated = HashMap<SqliteHikiStore, Int>()

    private suspend fun sync(store: SqliteHikiStore) {
        val from = integrated[store] ?: 0
        if (from == log.size) return
        // A18: the device receives the rows the server wrote (never the operations); its own are settled by sequence.
        store.writer.rebase {
            for (index in from until log.size) {
                val operation = log[index]
                val result = applyAsFeed(operation, index + 1L, receivedAt)
                if (operation.deviceId == store.writer.deviceId) {
                    val rejections = if (result is io.hiki.core.operations.ApplyResult.Rejected) {
                        listOf(io.hiki.core.sync.FeedRejection(operation.operationId, operation.deviceSequence, "malformed", result.detail))
                    } else {
                        emptyList()
                    }
                    confirmThrough(operation.deviceSequence, rejections, receivedAt)
                }
            }
        }
        integrated[store] = log.size
    }

    private suspend fun push(store: SqliteHikiStore) {
        store.awaitIdle()
        for (entry in store.syncStorage.outboxAfter(0, 100)) {
            val operation = HikiJson.client.decodeFromString(Operation.serializer(), entry.operationJson)
            if (log.none { it.operationId == operation.operationId }) log += operation
        }
    }

    private suspend fun SqliteHikiStore.blockView(): ViewConfig =
        (parseDatabaseBlock(stateView.block(databaseBlock)!!.text)!!.views.getValue(slot) as ViewSlot.Local).view

    private suspend fun SqliteHikiStore.savedConfig(): ViewConfig = parseSavedViewConfig(stateView.savedView(savedView)!!.config)!!

    @Test
    fun aViewEditOrderedBeforeTheRenameMovesWithIt() = race(editFirst = true)

    @Test
    fun aViewEditOrderedAfterTheRenameIsMovedByTheFollowUp() = race(editFirst = false)

    private fun race(editFirst: Boolean) = runBlocking {
        withTimeout(60_000) {
            val deviceA = openTestStore(directory, "a.db")
            val deviceB = openTestStore(directory, "b.db")
            val position = FractionalIndex("a0")
            log += Operation(
                operationId = OperationId.generate(), deviceId = DeviceId.generate(), deviceSequence = 1, createdAt = receivedAt,
                changes = listOf(
                    Change.TypeCreate(book, "Book"),
                    Change.TypeCreate(task, "Task"),
                    Change.PropertyCreate(bookDue, book, "due", ValueType.Date, shareable = true, position = position),
                    Change.PropertyCreate(taskDue, task, "due", ValueType.Date, shareable = true, position = position),
                    Change.PageCreate(page, null, position, "Reading"),
                ),
            )
            sync(deviceA)
            sync(deviceB)
            val shareKey = (deviceA.loadTypeRegistry().property(bookDue)!!.slotSegment as PathSegment.Shared).shareKey
            val due = FieldRef.Shared(shareKey, "due").fieldKey
            val deadline = FieldRef.Shared(shareKey, "deadline").fieldKey
            val view = ViewConfig(name = "Table", query = StoredCode("pages(Book, Task)"), columns = mapOf(due to ColumnConfig(position, 150)))
            log += Operation(
                operationId = OperationId.generate(), deviceId = DeviceId.generate(), deviceSequence = 2, createdAt = receivedAt,
                changes = listOf(
                    Change.BlockCreate(databaseBlock, page, position, renderDatabaseBlock(DatabaseConfig(views = mapOf(slot to ViewSlot.Local(position, view = view))))),
                    Change.SavedViewCreate(savedView, savedViewValue(view.copy(columns = emptyMap()))),
                ),
            )
            sync(deviceA)
            sync(deviceB)
            val engineA = DatabaseEngine(deviceA, scope, { "2026-11-15" })
            val engineB = DatabaseEngine(deviceB, scope, { "2026-11-15" })

            // A renames both properties (as the type editor would, one operation); B adds a footer and a column on `due`.
            val before = deviceA.loadTypeRegistry()
            val renameChanges = planRenameProperty(bookDue, "deadline") + planRenameProperty(taskDue, "deadline")
            val renames = schemaRenamesOf(renameChanges, before)
            deviceA.commit(
                renameChanges + planFormulaRewrites(deviceA.loadDatabaseBlocks(), before, renames).changes +
                    planSharedFieldRenames(emptyList(), deviceA.loadAllSavedViews(), before, renames),
            )
            deviceB.commit(
                listOf(
                    Change.DatabaseSet(databaseBlock, DatabaseField.View(slot, ViewField.FooterCell(due)), fieldValue(FooterCell.serializer(), FooterCell.Preset(AggregateKind.Earliest))),
                    Change.SavedViewSet(savedView, ViewField.Column(due), fieldValue(ColumnConfig.serializer(), ColumnConfig(position, 222))),
                ),
            )
            if (editFirst) {
                push(deviceB)
                push(deviceA)
            } else {
                push(deviceA)
                push(deviceB)
            }
            repeat(3) {
                sync(deviceA)
                sync(deviceB)
                engineA.awaitApplied()
                engineB.awaitApplied()
                push(deviceA)
                push(deviceB)
            }
            sync(deviceA)
            sync(deviceB)
            for (device in listOf(deviceA, deviceB)) {
                assertEquals("deadline", device.loadTypeRegistry().property(bookDue)!!.name)
                val blockView = device.blockView()
                val saved = device.savedConfig()
                for (config in listOf(blockView, saved)) assertFalse(mentionsSharedField(config, shareKey, "due"), "the old key is gone: $config")
                assertEquals(ColumnConfig(position, 150), blockView.columns[deadline])
                assertEquals(FooterCell.Preset(AggregateKind.Earliest), blockView.footerCells[deadline], "B's footer, under the new key")
                assertEquals(ColumnConfig(position, 222), saved.columns[deadline], "B's saved view column, under the new key")
                assertEquals(0, device.pendingOperationCount())
            }
            assertEquals(deviceA.stateView.block(databaseBlock)!!.text, deviceB.stateView.block(databaseBlock)!!.text)
            assertNotNull(deviceA.stateView.savedView(savedView))
            assertEquals(deviceA.stateView.savedView(savedView)!!.config, deviceB.stateView.savedView(savedView)!!.config)
            engineA.close()
            engineB.close()
            deviceA.close()
            deviceB.close()
        }
    }
}
