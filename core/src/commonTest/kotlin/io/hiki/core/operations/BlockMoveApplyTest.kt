package io.hiki.core.operations

import io.hiki.core.comments.AnchorResolution
import io.hiki.core.comments.CommentAnchors
import io.hiki.core.comments.CommentAuthorRef
import io.hiki.core.comments.CommentId
import io.hiki.core.comments.TextRange
import io.hiki.core.comments.ThreadId
import io.hiki.core.model.Block
import io.hiki.core.model.CommentThreadRow
import io.hiki.core.model.DeviceId
import io.hiki.core.notifications.CommentLevel
import io.hiki.core.operations.OperationFixtures.Companion.RECEIVED_AT
import io.hiki.core.operations.OperationFixtures.Companion.block
import io.hiki.core.operations.OperationFixtures.Companion.page
import io.hiki.core.operations.OperationFixtures.Companion.uuid
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.text.BlockText
import io.hiki.core.text.TextMoves
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** `block.split` and `block.merge` apply, undo and comment carrying (docs/rtc-r5.md §5, R5.4). */
class BlockMoveApplyTest {
    private val alice = DeviceId(uuid(0xA1))
    private val bob = DeviceId(uuid(0xB0))
    private val aliceOps = OperationFixtures(alice)
    private val bobOps = OperationFixtures(bob)
    private val pageOne = page(aliceOps.pageId())
    private val first = block(aliceOps.blockId(), pageOne.id, key = "a0", text = "hello world").copy(textVersion = 3)
    private val second = block(aliceOps.blockId(), pageOne.id, key = "a2", text = "- next").copy(textVersion = 2)
    private val newBlock = aliceOps.blockId()

    private fun view(vararg extra: io.hiki.core.model.Row) = InMemoryStateView(listOf(pageOne), listOf(first, second), extra.toList())

    private fun confirmed(sequence: Long) = ApplyContext.confirmed(sequence, RECEIVED_AT)

    private suspend fun InMemoryStateView.stateOf(id: io.hiki.core.model.BlockId): BlockText = BlockTexts.stateOf(block(id)!!)!!

    private fun splitAfter(index: Int): Change.BlockSplit =
        Change.BlockSplit(first.id, newBlock, FractionalIndex("a1"), after = BlockTexts.stateOf(first)!!.idAt(index).toString())

    @Test
    fun aSplitMovesTheTailWithItsIdsIntoANewBlock() = runTest {
        val server = view()
        server.applyOrFail(aliceOps.operation(splitAfter(4)), confirmed(10))
        val head = server.block(first.id)!!
        val tail = server.block(newBlock)!!
        assertEquals("hello", head.text)
        assertEquals(" world", tail.text)
        assertEquals(4L, head.textVersion)
        assertEquals(1L, tail.textVersion, "a new block's first confirmed version")
        assertEquals(pageOne.id, tail.pageId)
        val tailState = server.stateOf(newBlock)
        assertEquals(1L, tailState.seedVersion)
        assertEquals(TextMoves.qualified(BlockText.SEED_REPLICA, first.id), tailState.idAt(0).replica)
        // The same rows on a device (local apply) except the versions.
        val local = view()
        local.applyOrFail(aliceOps.operation(splitAfter(4)))
        assertEquals(tail.textState, local.block(newBlock)!!.textState)
        // Typing into the new block names its moved ids and its seed.
        val typing = server.stateOf(newBlock).insert(bob, 6, "!")
        assertEquals(1L, typing.seed)
        server.applyOrFail(bobOps.operation(Change.BlockTextDelta(newBlock, typing)), confirmed(11))
        assertEquals(" world!", server.block(newBlock)!!.text)
    }

    @Test
    fun undoOfASplitMergesBackAndRedoSplitsAgain() = runTest {
        val view = view()
        val split = view.applyOrFail(aliceOps.operation(splitAfter(4)), confirmed(10))
        assertIs<Change.BlockMerge>(split.inverse.single().change)
        // Bob types into the tail meanwhile: it moves back along and stays.
        view.applyOrFail(bobOps.operation(Change.BlockTextDelta(newBlock, view.stateOf(newBlock).insert(bob, 6, "!"))), confirmed(11))
        val plan = assertIs<UndoPlan.Ready>(planUndo(split.inverse, view, force = false))
        val undone = view.applyOrFail(aliceOps.operation(plan.changes), confirmed(12))
        assertEquals("hello world!", view.block(first.id)!!.text)
        assertTrue(view.block(newBlock)!!.deleted)
        // The seed ids are back in place, unqualified.
        assertEquals(BlockText.SEED_REPLICA, view.stateOf(first.id).idAt(6).replica)
        val redo = assertIs<UndoPlan.Ready>(planUndo(undone.inverse, view, force = false))
        assertIs<Change.BlockSplit>(redo.changes.single())
        view.applyOrFail(aliceOps.operation(redo.changes), confirmed(13))
        assertEquals("hello", view.block(first.id)!!.text)
        assertEquals(" world!", view.block(newBlock)!!.text)
        assertTrue(!view.block(newBlock)!!.deleted)
    }

    @Test
    fun aMergeMovesTheTextAndASecondMergeDuplicatesNothing() = runTest {
        val view = view()
        val merged = view.applyOrFail(aliceOps.operation(Change.BlockMerge(second.id, into = first.id)), confirmed(10))
        assertEquals("hello world- next", view.block(first.id)!!.text)
        assertTrue(view.block(second.id)!!.deleted)
        assertEquals("", view.block(second.id)!!.text)
        // Bob merged the same block at the same time (concurrentMergeDuplicates): nothing more arrives.
        val again = view.applyOrFail(bobOps.operation(Change.BlockMerge(second.id, into = first.id)), confirmed(11))
        assertTrue(again.rowWrites.isEmpty(), "${again.rowWrites}")
        assertEquals("hello world- next", view.block(first.id)!!.text)
        // Undo: a split back into the restored block.
        val plan = assertIs<UndoPlan.Ready>(planUndo(merged.inverse, view, force = false))
        view.applyOrFail(aliceOps.operation(plan.changes), confirmed(12))
        assertEquals("hello world", view.block(first.id)!!.text)
        assertEquals("- next", view.block(second.id)!!.text)
        assertTrue(!view.block(second.id)!!.deleted)
        assertEquals(BlockText.SEED_REPLICA, view.stateOf(second.id).idAt(0).replica)
    }

    @Test
    fun markupDeltasInTheSameOperationApplyToTheMovedState() = runTest {
        val view = view()
        // Backspace at the start of "- next": drop the marker, then merge.
        val dropMarker = view.stateOf(second.id).delete(0, 2)
        view.applyOrFail(aliceOps.operation(Change.BlockTextDelta(second.id, dropMarker), Change.BlockMerge(second.id, into = first.id)), confirmed(10))
        assertEquals("hello worldnext", view.block(first.id)!!.text)
    }

    @Test
    fun badSplitsAreRejected() = runTest {
        val view = view()
        val unknown = applyOperation(view, aliceOps.operation(Change.BlockSplit(first.id, newBlock, FractionalIndex("a1"), after = "${bob.value}@5")), confirmed(1))
        assertEquals(RejectionReason.NotFound, assertIs<ApplyResult.Rejected>(unknown).reason)
        val malformed = applyOperation(view, aliceOps.operation(Change.BlockSplit(first.id, newBlock, FractionalIndex("a1"), after = "nonsense")), confirmed(1))
        assertEquals(RejectionReason.Malformed, assertIs<ApplyResult.Rejected>(malformed).reason)
        val itself = applyOperation(view, aliceOps.operation(Change.BlockMerge(first.id, first.id)), confirmed(1))
        assertEquals(RejectionReason.Malformed, assertIs<ApplyResult.Rejected>(itself).reason)
    }

    @Test
    fun aDeleteSeesQualifiedReplicas() = runTest {
        val view = view()
        view.applyOrFail(aliceOps.operation(splitAfter(4)), confirmed(10))
        val seen = view.stateOf(newBlock).seenRanges()
        assertTrue(seen.all { it.replica.value.length <= MAX_SEEN_REPLICA_LENGTH })
        view.applyOrFail(aliceOps.operation(Change.BlockDelete(newBlock, seen)), confirmed(11))
    }

    @Test
    fun commentsFollowTheMovedCharacters() = runTest {
        val tailAnchor = assertNotNull(CommentAnchors.anchorOf(first, TextRange(6, 11)))
        val acrossAnchor = assertNotNull(CommentAnchors.anchorOf(first, TextRange(2, 8)))
        fun thread(number: Int, level: CommentLevel, blockId: io.hiki.core.model.BlockId, anchor: io.hiki.core.comments.TextAnchor?) = CommentThreadRow(
            ThreadId(uuid(0x700L + number)), pageOne.id, level, CommentId(uuid(0x800L + number)), CommentAuthorRef.Person("ana"), 0,
            blockId = blockId, anchor = anchor,
        )
        val inTail = thread(1, CommentLevel.Text, first.id, tailAnchor)
        val across = thread(2, CommentLevel.Text, first.id, acrossAnchor)
        val onSecond = thread(3, CommentLevel.Block, second.id, null)
        val view = view(inTail, across, onSecond)
        view.applyOrFail(aliceOps.operation(splitAfter(4)), confirmed(10))
        val moved = view.commentThread(inTail.id)!!
        assertEquals(newBlock, moved.blockId)
        assertEquals(AnchorResolution.Range(1, 6), CommentAnchors.resolve(view.stateOf(newBlock), moved.anchor!!))
        val stayed = view.commentThread(across.id)!!
        assertEquals(first.id, stayed.blockId)
        assertEquals(AnchorResolution.Range(2, 5), CommentAnchors.resolve(view.stateOf(first.id), stayed.anchor!!), "shortened by the split")
        // A merge makes the merged block's block thread a text thread on the merged-in text.
        view.applyOrFail(aliceOps.operation(Change.BlockMerge(second.id, into = first.id)), confirmed(11))
        val carried = view.commentThread(onSecond.id)!!
        assertEquals(first.id, carried.blockId)
        assertEquals(CommentLevel.Text, carried.level)
        assertEquals(AnchorResolution.Range(5, 11), CommentAnchors.resolve(view.stateOf(first.id), carried.anchor!!))
    }

    /**
     * Convergence simulation seed 1385 (log sequences 36–41; docs/rtc-r5.md, "Seed 1385"): Bob trashes a block, Alice (not having
     * pulled that) types into it, then merges it into another block and writes that block's full text in the same
     * operation. Her typing leaves both blocks, but only her own characters go, by her own full-text write: no text of
     * anyone else is lost (and the server copied her typing into the trashed block already, rtc.md §2.5).
     */
    @Test
    fun aMergeIntoABlockTheSameOperationRewritesDropsOnlyWhatItsDeviceHadInView() = runTest {
        val view = view()
        view.applyOrFail(bobOps.operation(Change.BlockDelete(second.id)), confirmed(10))
        val typing = view.stateOf(second.id).insert(alice, 0, "c0-4")
        view.applyOrFail(aliceOps.operation(Change.BlockTextDelta(second.id, typing)), confirmed(11))
        assertEquals("c0-4- next", view.block(second.id)!!.text)
        val typedBefore = view.stateOf(second.id).visibleIds().filter { !TextMoves.isBlockLocal(TextMoves.unqualifiedName(it.replica)) }
        assertEquals(4, typedBefore.size)
        assertTrue(typedBefore.all { it.replica == alice }, "every typed character is Alice's own")

        val rewrite = Change.BlockEditText(first.id, first.text, baseTextVersion = first.textVersion)
        view.applyOrFail(aliceOps.operation(Change.BlockMerge(second.id, into = first.id), rewrite), confirmed(12))
        // The merge moved "c0-4- next" into `first`; her write of its old text in the same operation dropped it again.
        assertEquals("hello world", view.block(first.id)!!.text)
        val source = view.block(second.id)!!
        assertTrue(source.deleted)
        assertEquals("", source.text)
        // So her typed characters are neither in the source nor in the target: a check that looks for moved ids only in
        // the target after the operation, and accepts a full-text write only on the source, calls them lost.
        val visibleAnywhere = (view.stateOf(first.id).visibleIds() + view.stateOf(second.id).visibleIds()).toSet()
        assertTrue(typedBefore.none { it in visibleAnywhere })
    }

    @Test
    fun movesRoundTripTheRandomOperationFuzz() = runTest {
        // A split and its undo leave the logical state as it was (docs/operations.md §9).
        val view = view()
        val before = view.snapshot()
        val split = view.applyOrFail(aliceOps.operation(splitAfter(2)), confirmed(10))
        view.undo(split, aliceOps)
        assertEquals(logicalState(before, before), logicalState(view.snapshot(), before))
    }
}
