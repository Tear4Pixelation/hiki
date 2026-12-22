package io.hiki.storage

import io.hiki.core.model.DeviceId
import io.hiki.core.model.OperationId
import io.hiki.core.operations.ApplyContext
import io.hiki.core.operations.ApplyResult
import io.hiki.core.operations.Change
import io.hiki.core.operations.InMemoryStateView
import io.hiki.core.operations.Operation
import io.hiki.core.operations.RandomChanges
import io.hiki.core.operations.StateView
import io.hiki.core.operations.applyOperation
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Instant

/**
 * The same seeded random operation sequence on the in-memory and the SQLite [StateView] gives identical state and
 * identical query answers (docs/operations.md §9). JVM only: storage has no browser test runner yet.
 */
class DifferentialStateViewTest {
    private val directory = newTestDirectory()

    @AfterTest
    fun deleteDirectory() {
        directory.deleteRecursively()
    }

    private fun probeOperation(changes: List<Change>) = Operation(
        operationId = OperationId.generate(),
        deviceId = DeviceId.generate(),
        deviceSequence = 1,
        createdAt = Instant.parse("2026-11-13T10:00:00Z"),
        changes = changes,
    )

    @Test
    fun inMemoryAndSqliteAgree() = runTest {
        for (seed in 0 until 12) {
            val store = openTestStore(directory, "differential-$seed.db")
            val model = InMemoryStateView()
            val generator = RandomChanges(seed)
            for (step in 0 until 60) {
                val changes = generator.operationChanges(model)
                when (val result = store.writer.submit(changes)) {
                    is SubmitResult.Committed -> {
                        val modelResult = applyOperation(model, result.operation, ApplyContext.Local)
                        val applied = assertIs<ApplyResult.Applied>(modelResult, "seed $seed step $step")
                        assertEquals(applied.rowWrites, result.rowWrites, "seed $seed step $step")
                        model.write(applied.rowWrites)
                    }
                    is SubmitResult.Rejected -> {
                        val modelResult = applyOperation(model, probeOperation(changes), ApplyContext.Local)
                        val rejected = assertIs<ApplyResult.Rejected>(modelResult, "seed $seed step $step")
                        assertEquals(rejected.reason, result.rejection.reason, "seed $seed step $step")
                    }
                }
                assertEquals(model.snapshot(), store.snapshot(), "seed $seed step $step")
                if (step % 10 == 9) assertSameAnswers(model, store.stateView, "seed $seed step $step")
            }
            store.close()
        }
    }

    private suspend fun assertSameAnswers(model: InMemoryStateView, sqlite: StateView, context: String) {
        val pageIds = model.allPages.map { it.id }
        assertEquals(
            model.childPages(null).sortedBy { it.id.value },
            sqlite.childPages(null).sortedBy { it.id.value },
            "$context top level",
        )
        for (pageId in pageIds) {
            assertEquals(model.parentChain(pageId), sqlite.parentChain(pageId), "$context parentChain $pageId")
            assertEquals(
                model.childPages(pageId).sortedBy { it.id.value },
                sqlite.childPages(pageId).sortedBy { it.id.value },
                "$context childPages $pageId",
            )
        }
        for (block in model.allBlocks) {
            assertEquals(model.nextSiblingPosition(block.id), sqlite.nextSiblingPosition(block.id), "$context next of ${block.id}")
        }
    }
}
