package io.hiki.core.operations

import io.hiki.core.model.Block
import io.hiki.core.model.PageId
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Seeded property-based tests over random states and operations (docs/operations.md §9). A failure message names the
 * seed and step; rerun with that seed to reproduce.
 */
class OperationPropertyTest {
    private val seeds = 0 until 40
    private val stepsPerSeed = 40

    /** Runs [check] for every step of every seed, on a state grown by the applied operations. */
    private suspend fun forEachStep(
        check: suspend (seed: Int, step: Int, view: InMemoryStateView, operation: Operation) -> Unit,
    ) {
        for (seed in seeds) {
            val generator = RandomChanges(seed, textDeviceId = OperationFixtures().deviceId, withEmbeds = true, withCanvas = true)
            val fixtures = OperationFixtures()
            val view = InMemoryStateView()
            for (step in 0 until stepsPerSeed) {
                val operation = fixtures.operation(generator.operationChanges(view))
                check(seed, step, view, operation)
                val result = applyOperation(view, operation, ApplyContext.Local)
                if (result is ApplyResult.Applied) view.write(result.rowWrites)
                assertTreeInvariants(view, "seed $seed step $step")
            }
        }
    }

    private val missingPage = io.hiki.core.model.PageId(OperationFixtures.uuid(0xDEAD))

    @Test
    fun applyThenInverseIsTheIdentity() = runTest {
        var applied = 0
        forEachStep { seed, step, view, operation ->
            val scratch = view.copy()
            val before = scratch.snapshot()
            val result = applyOperation(scratch, operation, ApplyContext.Local)
            if (result !is ApplyResult.Applied) return@forEachStep
            applied++
            if (result.inverse.isEmpty()) {
                assertEquals(emptyList(), result.rowWrites, "seed $seed step $step: no inverse means no effect")
                return@forEachStep
            }
            scratch.write(result.rowWrites)
            val plan = planUndo(result.inverse, scratch, force = false)
            val ready = assertIs<UndoPlan.Ready>(plan, "seed $seed step $step: undo right after apply must be clean")
            val undoFixtures = OperationFixtures()
            val resolved = TextUndo.resolve(ready.changes, scratch, undoFixtures.deviceId)
            // Text typed and deleted again in one operation: its undo has nothing left to do (resolve drops no-ops).
            val undoOperation = undoFixtures.operation(resolved.ifEmpty { listOf(Change.PageRename(missingPage, "-")) })
            if (resolved.isNotEmpty()) {
                val undone = applyOperation(scratch, undoOperation, ApplyContext.Local)
                if (undone !is ApplyResult.Applied) fail("seed $seed step $step: undo rejected: $undone")
                scratch.write(undone.rowWrites)
            }
            assertEquals(logicalState(before, before), logicalState(scratch.snapshot(), before), "seed $seed step $step: ${operation.changes.map { if (it is Change.BlockSplit || it is Change.BlockMerge) it.toString() else it.kind }} undo ${undoOperation.changes.map { it.kind }}")
        }
        assertTrue(applied > seeds.count() * stepsPerSeed / 2, "most generated operations apply ($applied)")
    }

    @Test
    fun restoringBeforeImagesUndoesApplyExactly() = runTest {
        forEachStep { seed, step, view, operation ->
            val scratch = view.copy()
            val before = scratch.snapshot()
            val result = applyOperation(scratch, operation, ApplyContext.confirmed(step + 1L, OperationFixtures.RECEIVED_AT))
            if (result !is ApplyResult.Applied) {
                assertEquals(before, scratch.snapshot(), "seed $seed step $step: a rejection writes nothing")
                return@forEachStep
            }
            assertEquals(result.rowWrites.size, result.rowWrites.map { it.entityKind to it.entityId }.toSet().size)
            scratch.write(result.rowWrites)
            scratch.restoreBeforeImages(result.rowWrites)
            assertEquals(before, scratch.snapshot(), "seed $seed step $step")
        }
    }

    @Test
    fun applyingTheSameOperationTwiceIsANoOp() = runTest {
        for (seed in seeds) {
            val generator = RandomChanges(seed, textDeviceId = OperationFixtures().deviceId, withEmbeds = true, withCanvas = true)
            val fixtures = OperationFixtures()
            val replica = InMemoryReplica()
            var serverSequence = 0L
            for (step in 0 until stepsPerSeed) {
                val operation = fixtures.operation(generator.operationChanges(replica.state))
                val confirmed = ConfirmedOperation(++serverSequence, OperationFixtures.RECEIVED_AT, operation = operation)
                replica.applyConfirmed(confirmed)
                val afterFirst = replica.state.snapshot()
                assertEquals(ReplicaOutcome.AlreadyApplied, replica.applyConfirmed(confirmed), "seed $seed step $step")
                // The same operationId delivered again under a later sequence is recognised too.
                val redelivered = confirmed.copy(serverSequence = serverSequence + 1)
                assertEquals(ReplicaOutcome.AlreadyApplied, replica.applyConfirmed(redelivered))
                assertEquals(afterFirst, replica.state.snapshot())
                serverSequence++
            }
        }
    }

    @Test
    fun confirmedTextWritesCountTheirRowVersionUp() = runTest {
        forEachStep { seed, step, view, operation ->
            val sequence = 1000L + step
            val result = applyOperation(view.copy(), operation, ApplyContext.confirmed(sequence, OperationFixtures.RECEIVED_AT))
            if (result !is ApplyResult.Applied) return@forEachStep
            val textChanged = operation.changes.mapNotNull {
                when (it) {
                    is Change.BlockEditText -> it.blockId.value
                    is Change.BlockTextDelta -> it.blockId.value
                    is Change.BlockCreate -> it.blockId.value
                    else -> null
                }
            }.toSet()
            for (rowWrite in result.rowWrites) {
                val after = rowWrite.after as? Block ?: continue
                if (after.id.value in textChanged) {
                    // Row-local (OPS_VERSION 14, accounts.md A18): above the block's own version before, never the sequence.
                    val before = (rowWrite.before as? Block)?.textVersion ?: 0L
                    assertTrue(after.textVersion > before, "seed $seed step $step")
                    assertTrue(after.textVersion != sequence || before + 1 == sequence, "seed $seed step $step: not the server sequence")
                    assertEquals(operation.deviceId, after.textDeviceId)
                }
            }
        }
    }

    /** No cycles, every parent and every block's page exists, depth within the limit. */
    private fun assertTreeInvariants(view: InMemoryStateView, context: String) {
        val pages = view.snapshot().pages
        for (page in pages.values) {
            val visited = HashSet<PageId>()
            var current = page
            var depth = 1
            while (true) {
                assertTrue(visited.add(current.id), "$context: cycle through ${current.id}")
                val parentId = current.parentId ?: break
                current = pages[parentId] ?: fail("$context: parent $parentId of ${current.id} is missing")
                depth++
            }
            assertTrue(depth <= OperationLimits.MAX_TREE_DEPTH, "$context: depth $depth")
        }
        for (block in view.allBlocks) {
            assertTrue(block.pageId in pages, "$context: page of block ${block.id} is missing")
        }
    }
}
