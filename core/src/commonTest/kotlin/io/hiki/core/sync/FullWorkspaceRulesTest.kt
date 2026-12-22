package io.hiki.core.sync

import io.hiki.core.model.BlockId
import io.hiki.core.model.DeviceId
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.model.OperationId
import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyId
import io.hiki.core.model.TypeId
import io.hiki.core.operations.Change
import io.hiki.core.operations.Operation
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant

/** deploy.md D2 "When a workspace is full": only changes that can't grow stored data pass. */
class FullWorkspaceRulesTest {
    private val pageId = PageId.generate()
    private val blockId = BlockId.generate()
    private val typeId = TypeId.generate()
    private val position = FractionalIndex("a0")

    private fun operation(vararg changes: Change) =
        Operation(operationId = OperationId.generate(), deviceId = DeviceId.generate(), deviceSequence = 1, createdAt = Instant.fromEpochSeconds(0), changes = changes.toList())

    @Test
    fun deletesPassAndEverythingThatCouldGrowIsRefused() {
        val passing = listOf(
            Change.PageDelete(pageId), Change.BlockDelete(blockId), Change.TypeDelete(typeId), Change.PropertyDelete(PropertyId.generate()),
            Change.PageRemoveType(pageId, typeId), Change.TypeSetIcon(typeId, null),
        )
        for (change in passing) assertTrue(FullWorkspaceRules.mayApplyWhenFull(change), change.kind)
        val refused = listOf(
            Change.PageCreate(PageId.generate(), null, position, "New"), Change.PageRename(pageId, "x"), Change.PageRestore(pageId),
            Change.BlockEditText(blockId, "", 1), Change.BlockRestore(blockId), Change.TypeSetIcon(typeId, "star"),
            Change.PageMove(pageId, null, position), Change.PropertyDeleteValues(PropertyId.generate()),
        )
        for (change in refused) assertFalse(FullWorkspaceRules.mayApplyWhenFull(change), change.kind)
        assertTrue(FullWorkspaceRules.mayPushWhenFull(operation(Change.PageDelete(pageId), Change.BlockDelete(blockId))))
        assertFalse(FullWorkspaceRules.mayPushWhenFull(operation(Change.PageDelete(pageId), Change.PageRename(pageId, "x"))), "mixed")
    }

    @Test
    fun onlyContentDeletesMoveAheadOfRefusedOperations() {
        assertTrue(FullWorkspaceRules.mayMoveAheadWhenFull(Change.PageDelete(pageId)))
        assertTrue(FullWorkspaceRules.mayMoveAheadWhenFull(Change.BlockDelete(blockId)))
        assertFalse(FullWorkspaceRules.mayMoveAheadWhenFull(Change.TypeDelete(typeId)), "a schema delete reaches rows it doesn't name")
        assertFalse(FullWorkspaceRules.mayMoveAheadWhenFull(Change.TypeSetIcon(typeId, null)))
    }
}
