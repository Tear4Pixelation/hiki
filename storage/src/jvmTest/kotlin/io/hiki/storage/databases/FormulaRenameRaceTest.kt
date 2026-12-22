package io.hiki.storage.databases

import io.hiki.storage.applyAsFeed
import io.hiki.core.databases.DatabaseConfig
import io.hiki.core.databases.DatabaseField
import io.hiki.core.databases.StoredCode
import io.hiki.core.databases.ViewConfig
import io.hiki.core.databases.ViewField
import io.hiki.core.databases.ViewSlot
import io.hiki.core.databases.ViewSlotId
import io.hiki.core.databases.fieldValue
import io.hiki.core.databases.parseDatabaseBlock
import io.hiki.core.databases.planFormulaRewrites
import io.hiki.core.databases.planInlineFormulaRewrites
import io.hiki.core.databases.renderDatabaseBlock
import io.hiki.core.lang.schemaRenamesOf
import io.hiki.core.model.BlockId
import io.hiki.core.model.DeviceId
import io.hiki.core.model.OperationId
import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyId
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.operations.HikiJson
import io.hiki.core.operations.Operation
import io.hiki.core.ordering.FractionalIndex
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
import kotlin.time.Instant

/**
 * G23 end to end (decided 2026-11-15: "the rename is re-applied to the edited text"): device A renames `grade` while
 * device B edits a database query and an inline formula that use it. The server orders them either way; each device
 * integrates the server's log and its engine runs the follow-up; the follow-ups are pushed too. Both devices end with
 * B's edits written with A's new name.
 */
class FormulaRenameRaceTest {
    private val directory = newTestDirectory()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val receivedAt = Instant.parse("2026-11-15T10:00:00Z")

    private val assessment = TypeId.generate()
    private val grade = PropertyId.generate()
    private val page = PageId.generate()
    private val databaseBlock = BlockId.generate()
    private val textBlock = BlockId.generate()
    private val slot = ViewSlotId.generate()

    @AfterTest
    fun cleanUp() {
        scope.cancel()
        directory.deleteRecursively()
    }

    /** The server: its log in order; each device has integrated a prefix of it. */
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

    /** Pushes [store]'s outbox to the server (in order). */
    private suspend fun push(store: SqliteHikiStore) {
        store.awaitIdle()
        for (entry in store.syncStorage.outboxAfter(0, 100)) {
            val operation = HikiJson.client.decodeFromString(Operation.serializer(), entry.operationJson)
            if (log.none { it.operationId == operation.operationId }) log += operation
        }
    }

    private suspend fun SqliteHikiStore.query(): String =
        (parseDatabaseBlock(stateView.block(databaseBlock)!!.text)!!.views.getValue(slot) as ViewSlot.Local).view.query.text

    @Test
    fun anEditOrderedBeforeTheRenameSurvivesWithTheNewName() = race(editFirst = true)

    @Test
    fun anEditOrderedAfterTheRenameSurvivesWithTheNewName() = race(editFirst = false)

    private fun race(editFirst: Boolean) = runBlocking {
        withTimeout(60_000) {
            val deviceA = openTestStore(directory, "a.db")
            val deviceB = openTestStore(directory, "b.db")
            val config = DatabaseConfig(views = mapOf(slot to ViewSlot.Local(FractionalIndex("a0"), view = ViewConfig(name = "Table", query = StoredCode("pages(Assessment).where(it.grade < 3)")))))
            log += Operation(
                operationId = OperationId.generate(), deviceId = DeviceId.generate(), deviceSequence = 1, createdAt = receivedAt,
                changes = listOf(
                    Change.TypeCreate(assessment, "Assessment"),
                    Change.PropertyCreate(grade, assessment, "grade", ValueType.Number, position = FractionalIndex("a0")),
                    Change.PageCreate(page, null, FractionalIndex("a0"), "Physics"),
                    Change.BlockCreate(databaseBlock, page, FractionalIndex("a0"), renderDatabaseBlock(config)),
                    Change.BlockCreate(textBlock, page, FractionalIndex("a1"), "Mean {= pages(Assessment).avg(it.grade) } here"),
                ),
            )
            sync(deviceA)
            sync(deviceB)
            val engineA = DatabaseEngine(deviceA, scope, { "2026-11-15" })
            val engineB = DatabaseEngine(deviceB, scope, { "2026-11-15" })

            // A renames (with the rewrites it plans); B edits, not having seen the rename.
            val before = deviceA.loadTypeRegistry()
            val renameChange = Change.PropertyRename(grade, "score")
            val renames = schemaRenamesOf(listOf(renameChange), before)
            deviceA.commit(
                listOf(renameChange) +
                    planFormulaRewrites(deviceA.loadDatabaseBlocks(), before, renames).changes +
                    planInlineFormulaRewrites(deviceA.loadInlineFormulaBlocks(), before, renames).changes,
            )
            val base = deviceB.stateView.block(textBlock)!!.textVersion
            deviceB.commit(
                listOf(
                    Change.DatabaseSet(databaseBlock, DatabaseField.View(slot, ViewField.Query), fieldValue(StoredCode.serializer(), StoredCode("pages(Assessment).where(it.grade < 3 && it.grade > 1)"))),
                    Change.BlockEditText(textBlock, "Mean {= pages(Assessment).max(it.grade) } here", base),
                ),
            )
            if (editFirst) {
                push(deviceB)
                push(deviceA)
            } else {
                push(deviceA)
                push(deviceB)
            }
            // Integrate, let each engine follow up, push the follow-ups, until nothing is left.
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
                assertEquals("score", device.loadTypeRegistry().property(grade)!!.name)
                assertEquals("pages(Assessment).where(it.score < 3 && it.score > 1)", device.query())
                assertEquals("Mean {= pages(Assessment).max(it.score) } here", device.stateView.block(textBlock)!!.text)
                assertEquals(0, device.pendingOperationCount())
            }
            engineA.close()
            engineB.close()
            deviceA.close()
            deviceB.close()
        }
    }
}
