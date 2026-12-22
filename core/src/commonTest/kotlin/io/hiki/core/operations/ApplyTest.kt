package io.hiki.core.operations

import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.DeviceId
import io.hiki.core.model.EntityKind
import io.hiki.core.model.OperationId
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.operations.OperationFixtures.Companion.CREATED_AT
import io.hiki.core.operations.OperationFixtures.Companion.RECEIVED_AT
import io.hiki.core.operations.OperationFixtures.Companion.block
import io.hiki.core.operations.OperationFixtures.Companion.page
import io.hiki.core.operations.OperationFixtures.Companion.position
import io.hiki.core.operations.OperationFixtures.Companion.uuid
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ApplyTest {
    private val fixtures = OperationFixtures()
    private val rootId = fixtures.pageId()
    private val otherPageId = fixtures.pageId()
    private val blockId = fixtures.blockId()
    private val root = page(rootId, key = "a0", title = "Root")
    private val otherPage = page(otherPageId, key = "a1", title = "Other")
    private val existingBlock = block(blockId, rootId, key = "a0", text = "original")

    private fun state() = InMemoryStateView(listOf(root, otherPage), listOf(existingBlock))

    private suspend fun rejectionOf(view: StateView, vararg changes: Change): ApplyResult.Rejected =
        assertIs<ApplyResult.Rejected>(applyOperation(view, fixtures.operation(*changes), ApplyContext.Local))

    /** Applies [change], undoes it, and checks the state is back to the start. Returns the state after the change. */
    private suspend fun assertUndoRestores(change: Change, initial: InMemoryStateView = state()): StateSnapshot {
        val before = initial.snapshot()
        val applied = initial.applyOrFail(fixtures.operation(change))
        val after = initial.snapshot()
        assertIs<UndoPlan.Ready>(initial.undo(applied, fixtures), "undo of $change")
        assertEquals(logicalState(before, before), logicalState(initial.snapshot(), before), "undo of $change")
        return after
    }

    /**
     * Once [interference] has run, the undo of [change] reports a conflict of [aspect] and changes nothing; forcing it
     * then applies the inverse anyway.
     */
    private suspend fun assertPreconditionChecked(
        change: Change,
        interference: Change,
        aspect: ConflictAspect,
        initial: InMemoryStateView = state(),
    ) {
        val applied = initial.applyOrFail(fixtures.operation(change))
        initial.applyOrFail(fixtures.operation(interference))
        val interfered = initial.snapshot()
        for (undoChange in applied.inverse) assertFalse(undoChange.precondition.holds(initial), "precondition of $undoChange")
        val conflicted = assertIs<UndoPlan.Conflicted>(initial.undo(applied, fixtures))
        assertEquals(listOf(aspect), conflicted.conflicts.map { it.aspect })
        assertEquals(interfered, initial.snapshot(), "a conflicting undo changes nothing")
        val forced = initial.undo(applied, fixtures, force = true)
        assertTrue(forced is UndoPlan.Ready || forced is UndoPlan.NothingApplicable, "forced undo of $change: $forced")
    }

    // page.create

    @Test
    fun pageCreate() = runTest {
        val newId = fixtures.pageId()
        val after = assertUndoRestores(Change.PageCreate(newId, rootId, position("a0"), "Child"))
        assertEquals(Page(newId, rootId, position("a0"), "Child"), after.pages[newId])
    }

    @Test
    fun pageCreateValidation() = runTest {
        val view = state()
        assertEquals(RejectionReason.AlreadyExists, rejectionOf(view, Change.PageCreate(rootId, null, position("a5"), "X")).reason)
        assertEquals(RejectionReason.NotFound, rejectionOf(view, Change.PageCreate(fixtures.pageId(), fixtures.pageId(), position("a5"), "X")).reason)
        assertEquals(RejectionReason.Malformed, rejectionOf(view, Change.PageCreate(PageId("not-a-uuid"), null, position("a5"), "X")).reason)
        assertEquals(RejectionReason.Malformed, rejectionOf(view, Change.PageCreate(fixtures.pageId(), null, position("a5"), "bell\u0007")).reason)
        assertEquals(RejectionReason.Malformed, rejectionOf(view, Change.PageCreate(fixtures.pageId(), null, position("a5"), "x".repeat(1001))).reason)
        assertEquals(RejectionReason.Malformed, rejectionOf(view, Change.PageCreate(fixtures.pageId(), null, position("a" + "1".repeat(1024)), "X")).reason)
    }

    @Test
    fun pageCreateUndoHasNoPrecondition() = runTest {
        val newId = fixtures.pageId()
        val view = state()
        val applied = view.applyOrFail(fixtures.operation(Change.PageCreate(newId, null, position("a5"), "New")))
        view.applyOrFail(fixtures.operation(Change.PageRename(newId, "Renamed elsewhere")))
        assertIs<UndoPlan.Ready>(view.undo(applied, fixtures))
        assertTrue(view.page(newId)!!.deleted)
    }

    // page.rename

    @Test
    fun pageRename() = runTest {
        assertEquals("New title", assertUndoRestores(Change.PageRename(rootId, "New title")).pages[rootId]?.title)
    }

    @Test
    fun pageRenameValidation() = runTest {
        assertEquals(RejectionReason.NotFound, rejectionOf(state(), Change.PageRename(fixtures.pageId(), "T")).reason)
        assertEquals(RejectionReason.Malformed, rejectionOf(state(), Change.PageRename(rootId, "a\u0000b")).reason)
    }

    @Test
    fun pageRenamePreconditionCheck() = runTest {
        assertPreconditionChecked(Change.PageRename(rootId, "Mine"), Change.PageRename(rootId, "Theirs"), ConflictAspect.Title)
    }

    @Test
    fun titlesMayContainNewlinesAndTabs() = runTest {
        state().applyOrFail(fixtures.operation(Change.PageRename(rootId, "two\nlines\tand tab")))
    }

    // page.move

    @Test
    fun pageMove() = runTest {
        val after = assertUndoRestores(Change.PageMove(otherPageId, rootId, position("a3")))
        assertEquals(rootId, after.pages[otherPageId]?.parentId)
    }

    @Test
    fun pageMoveValidation() = runTest {
        assertEquals(RejectionReason.NotFound, rejectionOf(state(), Change.PageMove(fixtures.pageId(), null, position("a3"))).reason)
        assertEquals(RejectionReason.NotFound, rejectionOf(state(), Change.PageMove(rootId, fixtures.pageId(), position("a3"))).reason)
        assertEquals(RejectionReason.Cycle, rejectionOf(state(), Change.PageMove(rootId, rootId, position("a3"))).reason)
    }

    @Test
    fun pageMovePreconditionCheck() = runTest {
        assertPreconditionChecked(
            Change.PageMove(otherPageId, rootId, position("a3")),
            Change.PageMove(otherPageId, rootId, position("a4")),
            ConflictAspect.Position,
        )
    }

    // page.delete

    @Test
    fun pageDelete() = runTest {
        val after = assertUndoRestores(Change.PageDelete(rootId))
        assertTrue(after.pages.getValue(rootId).deleted)
        assertEquals(CREATED_AT, after.pages.getValue(rootId).deletedAt, "local delete uses createdAt provisionally")
    }

    @Test
    fun confirmedDeleteUsesReceivedAt() = runTest {
        val view = state()
        view.applyOrFail(fixtures.operation(Change.PageDelete(rootId)), ApplyContext.confirmed(3, RECEIVED_AT))
        assertEquals(RECEIVED_AT, view.page(rootId)?.deletedAt)
    }

    @Test
    fun pageDeleteValidation() = runTest {
        assertEquals(RejectionReason.NotFound, rejectionOf(state(), Change.PageDelete(fixtures.pageId())).reason)
    }

    @Test
    fun deletingADeletedPageChangesNothing() = runTest {
        val view = state()
        view.applyOrFail(fixtures.operation(Change.PageDelete(rootId)))
        val again = view.applyOrFail(fixtures.operation(Change.PageDelete(rootId)))
        assertEquals(emptyList(), again.rowWrites)
        assertEquals(emptyList(), again.inverse)
    }

    @Test
    fun pageDeletePreconditionCheck() = runTest {
        assertPreconditionChecked(Change.PageDelete(rootId), Change.PageRestore(rootId), ConflictAspect.DeletedState)
    }

    // page.restore

    @Test
    fun pageRestoreInPlace() = runTest {
        val view = InMemoryStateView(listOf(root.copy(deleted = true, deletedAt = CREATED_AT)))
        val after = assertUndoRestores(Change.PageRestore(rootId), view)
        assertEquals(root, after.pages[rootId])
    }

    @Test
    fun pageRestoreToNewParent() = runTest {
        val childId = fixtures.pageId()
        val view = InMemoryStateView(listOf(root.copy(deleted = true), otherPage, page(childId, rootId, title = "Child", deleted = true)))
        val after = assertUndoRestores(Change.PageRestore(childId, null, position("a9")), view)
        val restored = after.pages.getValue(childId)
        assertEquals(null, restored.parentId)
        assertFalse(restored.deleted)
    }

    @Test
    fun pageRestoreValidation() = runTest {
        assertEquals(RejectionReason.NotFound, rejectionOf(state(), Change.PageRestore(fixtures.pageId())).reason)
        assertEquals(RejectionReason.Malformed, rejectionOf(state(), Change.PageRestore(rootId, otherPageId, null)).reason)
        assertEquals(RejectionReason.Cycle, rejectionOf(state(), Change.PageRestore(rootId, rootId, position("a1"))).reason)
    }

    @Test
    fun pageRestorePreconditionCheck() = runTest {
        assertPreconditionChecked(
            Change.PageRestore(rootId),
            Change.PageDelete(rootId),
            ConflictAspect.DeletedState,
            InMemoryStateView(listOf(root.copy(deleted = true))),
        )
    }

    // block.create

    @Test
    fun blockCreate() = runTest {
        val newId = fixtures.blockId()
        val after = assertUndoRestores(Change.BlockCreate(newId, rootId, position("a1"), "new"))
        assertEquals(Block(newId, rootId, position("a1"), "new"), after.blocks[newId])
    }

    @Test
    fun blockCreateValidation() = runTest {
        assertEquals(RejectionReason.AlreadyExists, rejectionOf(state(), Change.BlockCreate(blockId, rootId, position("a1"), "x")).reason)
        assertEquals(RejectionReason.NotFound, rejectionOf(state(), Change.BlockCreate(fixtures.blockId(), fixtures.pageId(), position("a1"), "x")).reason)
        assertEquals(RejectionReason.Malformed, rejectionOf(state(), Change.BlockCreate(BlockId("b"), rootId, position("a1"), "x")).reason)
        assertEquals(RejectionReason.Malformed, rejectionOf(state(), Change.BlockCreate(fixtures.blockId(), rootId, position("a1"), "x".repeat(100_001))).reason)
    }

    @Test
    fun confirmedCreateSetsTextVersion() = runTest {
        val newId = fixtures.blockId()
        val view = state()
        val operation = fixtures.operation(Change.BlockCreate(newId, rootId, position("a1"), "new"))
        view.applyOrFail(operation, ApplyContext.confirmed(12, RECEIVED_AT))
        assertEquals(1, view.block(newId)?.textVersion, "row-local (A18): a new block's first confirmed write is 1, not the sequence")
        assertEquals(operation.deviceId, view.block(newId)?.textDeviceId)
    }

    // block.editText

    @Test
    fun blockEditText() = runTest {
        assertEquals("edited", assertUndoRestores(Change.BlockEditText(blockId, "edited", 0)).blocks[blockId]?.text)
    }

    @Test
    fun blockEditTextVersions() = runTest {
        val view = state()
        view.applyOrFail(fixtures.operation(Change.BlockEditText(blockId, "local", 0)))
        assertEquals(0, view.block(blockId)?.textVersion, "local apply leaves the version unchanged")
        assertNull(view.block(blockId)?.textDeviceId)
        val remoteDevice = DeviceId(uuid(0xEE))
        view.applyOrFail(
            fixtures.operation(listOf(Change.BlockEditText(blockId, "remote", 0)), remoteDevice),
            ApplyContext.confirmed(40, RECEIVED_AT),
        )
        assertEquals(1, view.block(blockId)?.textVersion, "row-local (A18): one more than before, not the sequence 40")
        assertEquals(remoteDevice, view.block(blockId)?.textDeviceId)
        view.applyOrFail(
            fixtures.operation(listOf(Change.BlockEditText(blockId, "again", 1)), remoteDevice),
            ApplyContext.confirmed(41, RECEIVED_AT),
        )
        assertEquals(2, view.block(blockId)?.textVersion)
    }

    /** A block confirmed before OPS_VERSION 14 keeps its sequence-valued version and counts on from it (A12, A18). */
    @Test
    fun aBlockWithASequenceVersionCountsOnFromIt() = runTest {
        val view = state()
        view.put(view.block(blockId)!!.copy(textVersion = 5_000, textDeviceId = DeviceId(uuid(0xEF))))
        view.applyOrFail(fixtures.operation(Change.BlockEditText(blockId, "next", 5_000)), ApplyContext.confirmed(7, RECEIVED_AT))
        assertEquals(5_001, view.block(blockId)?.textVersion)
    }

    @Test
    fun blockEditTextValidation() = runTest {
        assertEquals(RejectionReason.NotFound, rejectionOf(state(), Change.BlockEditText(fixtures.blockId(), "x", 0)).reason)
        assertEquals(RejectionReason.Malformed, rejectionOf(state(), Change.BlockEditText(blockId, "x", -1)).reason)
        assertEquals(RejectionReason.Malformed, rejectionOf(state(), Change.BlockEditText(blockId, "esc\u001b", 0)).reason)
    }

    @Test
    fun blockEditTextPreconditionCheck() = runTest {
        assertPreconditionChecked(Change.BlockEditText(blockId, "mine", 0), Change.BlockEditText(blockId, "theirs", 0), ConflictAspect.Text)
    }

    @Test
    fun undoOfTextEditUsesCurrentVersionAsBase() = runTest {
        val view = state()
        val applied = view.applyOrFail(fixtures.operation(Change.BlockEditText(blockId, "mine", 0)))
        view.put(view.block(blockId)!!.copy(textVersion = 77))
        val resolved = assertIs<Change.BlockEditText>(resolveForUndo(applied.inverse.single(), view))
        assertEquals(77, resolved.baseTextVersion)
        assertEquals("original", resolved.text)
    }

    // block.move

    @Test
    fun blockMoveBetweenPages() = runTest {
        val after = assertUndoRestores(Change.BlockMove(blockId, otherPageId, position("a5")))
        assertEquals(otherPageId, after.blocks[blockId]?.pageId)
    }

    @Test
    fun blockMoveValidation() = runTest {
        assertEquals(RejectionReason.NotFound, rejectionOf(state(), Change.BlockMove(fixtures.blockId(), rootId, position("a5"))).reason)
        assertEquals(RejectionReason.NotFound, rejectionOf(state(), Change.BlockMove(blockId, fixtures.pageId(), position("a5"))).reason)
    }

    @Test
    fun blockMovePreconditionCheck() = runTest {
        assertPreconditionChecked(
            Change.BlockMove(blockId, rootId, position("a5")),
            Change.BlockMove(blockId, otherPageId, position("a5")),
            ConflictAspect.Position,
        )
    }

    // block.delete and block.restore

    @Test
    fun blockDelete() = runTest {
        assertTrue(assertUndoRestores(Change.BlockDelete(blockId)).blocks.getValue(blockId).deleted)
    }

    @Test
    fun blockDeleteValidation() = runTest {
        assertEquals(RejectionReason.NotFound, rejectionOf(state(), Change.BlockDelete(fixtures.blockId())).reason)
    }

    @Test
    fun blockDeletePreconditionCheck() = runTest {
        assertPreconditionChecked(Change.BlockDelete(blockId), Change.BlockRestore(blockId), ConflictAspect.DeletedState)
    }

    @Test
    fun blockRestore() = runTest {
        val view = InMemoryStateView(listOf(root), listOf(existingBlock.copy(deleted = true)))
        assertFalse(assertUndoRestores(Change.BlockRestore(blockId), view).blocks.getValue(blockId).deleted)
    }

    @Test
    fun blockRestoreValidation() = runTest {
        assertEquals(RejectionReason.NotFound, rejectionOf(state(), Change.BlockRestore(fixtures.blockId())).reason)
    }

    @Test
    fun blockRestorePreconditionCheck() = runTest {
        assertPreconditionChecked(
            Change.BlockRestore(blockId),
            Change.BlockDelete(blockId),
            ConflictAspect.DeletedState,
            InMemoryStateView(listOf(root), listOf(existingBlock.copy(deleted = true))),
        )
    }

    // Envelope, overlay and atomicity

    @Test
    fun envelopeValidation() = runTest {
        val valid = fixtures.operation(Change.PageRename(rootId, "T"))
        assertEquals(RejectionReason.UnsupportedFormatVersion, (applyOperation(state(), valid.copy(formatVersion = 2), ApplyContext.Local) as ApplyResult.Rejected).reason)
        assertEquals(RejectionReason.Malformed, (applyOperation(state(), valid.copy(operationId = OperationId("x")), ApplyContext.Local) as ApplyResult.Rejected).reason)
        assertEquals(RejectionReason.Malformed, (applyOperation(state(), valid.copy(deviceId = DeviceId("x")), ApplyContext.Local) as ApplyResult.Rejected).reason)
        assertEquals(RejectionReason.Malformed, (applyOperation(state(), valid.copy(deviceSequence = 0), ApplyContext.Local) as ApplyResult.Rejected).reason)
        assertEquals(RejectionReason.Malformed, (applyOperation(state(), valid.copy(changes = emptyList()), ApplyContext.Local) as ApplyResult.Rejected).reason)
        val tooMany = List(501) { Change.PageRename(rootId, "T$it") }
        val rejected = applyOperation(state(), valid.copy(changes = tooMany), ApplyContext.Local) as ApplyResult.Rejected
        assertEquals(RejectionReason.TooManyChanges, rejected.reason)
        assertNull(rejected.changeIndex)
    }

    @Test
    fun laterChangesSeeEarlierOnes() = runTest {
        val pageId = fixtures.pageId()
        val newBlockId = fixtures.blockId()
        val view = state()
        val applied = view.applyOrFail(
            fixtures.operation(
                Change.PageCreate(pageId, null, position("a5"), "P"),
                Change.BlockCreate(newBlockId, pageId, position("a0"), "one"),
                Change.BlockEditText(newBlockId, "two", 0),
            ),
        )
        assertEquals(2, applied.rowWrites.size, "one write per row")
        val blockWrite = applied.rowWrites.single { it.entityKind == EntityKind.Block }
        assertNull(blockWrite.before)
        assertEquals("two", (blockWrite.after as Block).text)
    }

    @Test
    fun allOrNothing() = runTest {
        val view = state()
        val before = view.snapshot()
        val result = applyOperation(
            view,
            fixtures.operation(Change.PageRename(rootId, "renamed"), Change.BlockEditText(fixtures.blockId(), "x", 0)),
            ApplyContext.Local,
        )
        val rejected = assertIs<ApplyResult.Rejected>(result)
        assertEquals(1, rejected.changeIndex)
        assertEquals(before, view.snapshot())
    }

    @Test
    fun trashNeverRejects() = runTest {
        val view = InMemoryStateView(listOf(root.copy(deleted = true), otherPage), listOf(existingBlock))
        val childId = fixtures.pageId()
        view.applyOrFail(
            fixtures.operation(
                Change.PageCreate(childId, rootId, position("a0"), "In trash"),
                Change.BlockCreate(fixtures.blockId(), childId, position("a0"), "x"),
                Change.BlockEditText(blockId, "edited in trash", 0),
                Change.PageMove(otherPageId, rootId, position("a1")),
            ),
        )
    }

    @Test
    fun unknownKindIsRejected() = runTest {
        val unknown = Change.Unknown("type.define", JsonObject(mapOf("kind" to JsonPrimitive("type.define"))))
        assertEquals(RejectionReason.UnsupportedKind, rejectionOf(state(), unknown).reason)
    }

    @Test
    fun beforeImagesRestoreExactly() = runTest {
        val view = state()
        val before = view.snapshot()
        val applied = view.applyOrFail(
            fixtures.operation(
                Change.PageRename(rootId, "x"),
                Change.BlockCreate(fixtures.blockId(), rootId, position("a1"), "y"),
                Change.BlockDelete(blockId),
            ),
        )
        view.restoreBeforeImages(applied.rowWrites)
        assertEquals(before, view.snapshot())
    }

    @Test
    fun rowCodecRoundTrip() {
        val page = Page(rootId, otherPageId, position("a0"), "T", deleted = true, deletedAt = CREATED_AT)
        val block = Block(blockId, rootId, position("a1"), "x", textVersion = 9, textDeviceId = DeviceId(uuid(11)), deleted = true)
        assertEquals(page, RowCodec.decode(EntityKind.Page, RowCodec.encode(page)))
        assertEquals(block, RowCodec.decode(EntityKind.Block, RowCodec.encode(block)))
    }
}
