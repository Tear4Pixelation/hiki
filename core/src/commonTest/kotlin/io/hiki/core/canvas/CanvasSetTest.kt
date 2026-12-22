package io.hiki.core.canvas

import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.DeviceId
import io.hiki.core.model.EntityKind
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.model.copiedBlockIdOf
import io.hiki.core.operations.ApplyContext
import io.hiki.core.operations.ApplyResult
import io.hiki.core.operations.Change
import io.hiki.core.operations.ChangeSerializer
import io.hiki.core.operations.ConflictAspect
import io.hiki.core.operations.ConflictedEntity
import io.hiki.core.operations.HikiJson
import io.hiki.core.operations.InMemoryStateView
import io.hiki.core.operations.OperationFixtures
import io.hiki.core.operations.OperationFixtures.Companion.RECEIVED_AT
import io.hiki.core.operations.OperationFixtures.Companion.uuid
import io.hiki.core.operations.RejectionReason
import io.hiki.core.operations.SubmittedOperation
import io.hiki.core.operations.UndoManager
import io.hiki.core.operations.UndoOutcome
import io.hiki.core.operations.UndoScope
import io.hiki.core.operations.UndoSubmitter
import io.hiki.core.operations.applyOperation
import io.hiki.core.operations.applyOrFail
import io.hiki.core.ordering.FractionalIndex
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** docs/canvas.md §2: `Page.layout`, `blocks.canvas` and `canvas.set` (apply, validation, LWW, undo with soft geometry). */
class CanvasSetTest {
    private val fixtures = OperationFixtures()
    private val canvasPage = PageId(uuid(1))
    private val documentPage = PageId(uuid(2))
    private val card = BlockId(uuid(3))
    private val second = BlockId(uuid(4))
    private val frame = BlockId(uuid(5))
    private val documentBlock = BlockId(uuid(6))
    private val position = FractionalIndex.between(null, null)
    private val state = InMemoryStateView()
    private val remoteDevice = DeviceId(uuid(0xEE))
    private var nextServerSequence = 100L
    private val scope = UndoScope.OnPage(canvasPage)
    private val undoManager = UndoManager()
    private val submit: UndoSubmitter = { changes ->
        val operation = fixtures.operation(changes)
        SubmittedOperation(operation.operationId, state.applyOrFail(operation).inverse)
    }

    private fun item(kind: ItemKind = ItemKind.Text, at: CanvasAt = CanvasAt(null, 40.0, 80.0), z: String = "a0", color: ItemColor? = null) =
        CanvasPlacement.Item(kind, at, null, FractionalIndex(z), color = color)

    private fun place(blockId: BlockId, placement: CanvasPlacement?) = Change.CanvasSet(blockId, CanvasField.Placement, CanvasJson.placementValue(placement))
    private fun move(blockId: BlockId, at: CanvasAt) = Change.CanvasSet(blockId, CanvasField.At, CanvasJson.element(CanvasAt.serializer(), at))
    private fun color(blockId: BlockId, color: ItemColor?) =
        Change.CanvasSet(blockId, CanvasField.Color, color?.let { CanvasJson.element(ItemColor.serializer(), it) })

    private suspend fun setUp() {
        state.applyOrFail(
            fixtures.operation(
                Change.PageCreate(canvasPage, null, position, "Board", layout = PageLayout.Canvas),
                Change.PageCreate(documentPage, null, FractionalIndex("a1"), "Notes"),
                Change.BlockCreate(card, canvasPage, FractionalIndex("a0"), "Idea"),
                Change.BlockCreate(second, canvasPage, FractionalIndex("a1"), "more"),
                Change.BlockCreate(frame, canvasPage, FractionalIndex("a2"), "Frame"),
                Change.BlockCreate(documentBlock, documentPage, FractionalIndex("a0"), "Text"),
                place(card, item()),
                place(frame, item(kind = ItemKind.Frame, at = CanvasAt(null, 0.0, 0.0))),
            ),
        )
    }

    private suspend fun placement(blockId: BlockId): CanvasPlacement? = CanvasJson.parse(state.block(blockId)!!.canvas)
    private suspend fun itemOf(blockId: BlockId): CanvasPlacement.Item = assertIs<CanvasPlacement.Item>(placement(blockId))

    private suspend fun remote(vararg changes: Change) {
        state.applyOrFail(fixtures.operation(changes.toList(), remoteDevice), ApplyContext.confirmed(nextServerSequence++, RECEIVED_AT))
    }

    private suspend fun rejection(vararg changes: Change): RejectionReason =
        assertIs<ApplyResult.Rejected>(applyOperation(state, fixtures.operation(changes.toList()), ApplyContext.Local)).reason

    @Test
    fun aCanvasPageAndItsItemsAreStoredAndSerializedAdditively() = runTest {
        setUp()
        assertEquals(PageLayout.Canvas, state.page(canvasPage)!!.layout)
        assertEquals(PageLayout.Document, state.page(documentPage)!!.layout)
        assertEquals(item(), placement(card))
        // Additive JSON: a document page and a block without placement serialize as before (no new keys).
        val documentJson = HikiJson.client.encodeToString(Page.serializer(), state.page(documentPage)!!)
        assertFalse("layout" in documentJson, documentJson)
        assertTrue("\"layout\":\"canvas\"" in HikiJson.client.encodeToString(Page.serializer(), state.page(canvasPage)!!))
        assertFalse("canvas" in HikiJson.client.encodeToString(Block.serializer(), state.block(documentBlock)!!))
        // A document page.create carries no layout key, so older servers and clients read it as before.
        assertFalse("layout" in HikiJson.client.encodeToString(ChangeSerializer, Change.PageCreate(documentPage, null, position, "x")))
        // Canonical JSON: sorted keys, defaults left out.
        assertEquals("""{"at":{"x":40.0,"y":80.0},"kind":"text","z":"a0"}""", state.block(card)!!.canvas)
    }

    @Test
    fun fieldsAreWrittenOneAtATimeAndConcurrentWritesOfOtherFieldsBothSurvive() = runTest {
        setUp()
        remote(move(card, CanvasAt(null, 300.0, 120.0)))
        state.applyOrFail(fixtures.operation(Change.CanvasSet(card, CanvasField.Size, CanvasJson.element(CanvasSize.serializer(), CanvasSize(400.0)))))
        state.applyOrFail(fixtures.operation(color(card, ItemColor.Amber)))
        val written = itemOf(card)
        assertEquals(CanvasAt(null, 300.0, 120.0), written.at, "the move survives the resize")
        assertEquals(CanvasSize(400.0), written.size)
        assertEquals(ItemColor.Amber, written.color)
        // The later `at` wins whole: frame and coordinates never mix.
        remote(move(card, CanvasAt(frame, 10.0, 20.0)))
        remote(move(card, CanvasAt(null, -5.0, 7.0)))
        assertEquals(CanvasAt(null, -5.0, 7.0), itemOf(card).at)
        // Clearing an optional field, a style key.
        state.applyOrFail(fixtures.operation(color(card, null), Change.CanvasSet(card, CanvasField.Style("textAlign"), JsonPrimitive("center"))))
        assertNull(itemOf(card).color)
        assertEquals(mapOf("textAlign" to "center"), itemOf(card).style)
    }

    @Test
    fun aSetOnADocumentBlockOrAFieldThePlacementLacksIsAnAcceptedNoOp() = runTest {
        setUp()
        state.applyOrFail(fixtures.operation(place(documentBlock, item())))
        assertNull(state.block(documentBlock)!!.canvas, "a block of a document page takes no placement")
        state.applyOrFail(fixtures.operation(place(second, CanvasPlacement.Member(card))))
        state.applyOrFail(fixtures.operation(move(second, CanvasAt(null, 1.0, 1.0))))
        assertEquals(CanvasPlacement.Member(card), placement(second), "`at` on a member does nothing")
        // Removing the placement: the block goes back to the Unplaced lane.
        state.applyOrFail(fixtures.operation(place(second, null)))
        assertNull(state.block(second)!!.canvas)
    }

    @Test
    fun badValuesAndReferencesAreMalformed() = runTest {
        setUp()
        assertEquals(RejectionReason.Malformed, rejection(Change.CanvasSet(card, CanvasField.Size, CanvasJson.element(CanvasSize.serializer(), CanvasSize(5.0)))))
        assertEquals(RejectionReason.Malformed, rejection(move(card, CanvasAt(null, 2_000_000.0, 0.0))))
        assertEquals(RejectionReason.Malformed, rejection(Change.CanvasSet(card, CanvasField.At, null)))
        assertEquals(RejectionReason.Malformed, rejection(Change.CanvasSet(card, CanvasField.Style("font"), JsonPrimitive("x"))))
        assertEquals(RejectionReason.Malformed, rejection(Change.CanvasSet(card, CanvasField.Placement, kotlinx.serialization.json.buildJsonObject { put("kind", JsonPrimitive("text")); put("bogus", JsonPrimitive(1)) })))
        // A frame must be a frame of the same page, frames don't nest, a member's head is on the same page.
        assertEquals(RejectionReason.Malformed, rejection(move(frame, CanvasAt(card, 0.0, 0.0))))
        assertEquals(RejectionReason.Malformed, rejection(move(second, CanvasAt(card, 0.0, 0.0)), place(second, item(at = CanvasAt(card, 0.0, 0.0)))))
        assertEquals(RejectionReason.Malformed, rejection(place(second, item(at = CanvasAt(documentBlock, 0.0, 0.0)))))
        assertEquals(RejectionReason.Malformed, rejection(place(second, CanvasPlacement.Member(documentBlock))))
        assertEquals(RejectionReason.Malformed, rejection(place(second, CanvasPlacement.Member(second))))
        assertEquals(RejectionReason.NotFound, rejection(place(second, CanvasPlacement.Member(BlockId(uuid(99))))))
        // Moving a card into the frame is fine.
        state.applyOrFail(fixtures.operation(move(card, CanvasAt(frame, 16.0, 48.0))))
        assertEquals(frame, itemOf(card).at.frame)
    }

    @Test
    fun undoSkipsGeometrySomeoneElseChangedSilentlyButAsksForColour() = runTest {
        setUp()
        undoManager.recordLocal(scope, submit(listOf(move(card, CanvasAt(null, 500.0, 500.0)), color(card, ItemColor.Blue)))!!, io.hiki.core.operations.UndoGrouping.Separate)
        remote(move(card, CanvasAt(null, 900.0, 900.0)))
        // The move was changed since: skipped silently; the colour wasn't: undone.
        assertIs<UndoOutcome.Done>(undoManager.undo(scope, state, submit))
        assertEquals(CanvasAt(null, 900.0, 900.0), itemOf(card).at, "their newer move stays")
        assertNull(itemOf(card).color)

        undoManager.recordLocal(scope, submit(listOf(color(card, ItemColor.Green)))!!, io.hiki.core.operations.UndoGrouping.Separate)
        remote(color(card, ItemColor.Red))
        val conflict = assertIs<UndoOutcome.Conflict>(undoManager.undo(scope, state, submit)).conflict
        assertEquals(listOf(ConflictedEntity(EntityKind.Block, card.value, ConflictAspect.Position)), conflict.conflicts)
        assertIs<UndoOutcome.Done>(undoManager.force(conflict, state, submit))
        assertNull(itemOf(card).color)
    }

    @Test
    fun aGroupWhoseGeometryWasAllChangedIsConsumedAsANoOp() = runTest {
        setUp()
        undoManager.recordLocal(scope, submit(listOf(move(card, CanvasAt(null, 1.0, 2.0))))!!, io.hiki.core.operations.UndoGrouping.Separate)
        remote(move(card, CanvasAt(null, 3.0, 4.0)))
        assertIs<UndoOutcome.NothingApplicable>(undoManager.undo(scope, state, submit))
        assertEquals(CanvasAt(null, 3.0, 4.0), itemOf(card).at)
        assertTrue(undoManager.undoGroups(scope).isEmpty())
    }

    @Test
    fun undoAndRedoOfAMoveRoundTrip() = runTest {
        setUp()
        undoManager.recordLocal(scope, submit(listOf(move(card, CanvasAt(frame, 8.0, 8.0))))!!, io.hiki.core.operations.UndoGrouping.Separate)
        assertIs<UndoOutcome.Done>(undoManager.undo(scope, state, submit))
        assertEquals(item(), placement(card))
        assertIs<UndoOutcome.Done>(undoManager.redo(scope, state, submit))
        assertEquals(CanvasAt(frame, 8.0, 8.0), itemOf(card).at)
    }

    @Test
    fun copyingBlocksRemapsPlacements() = runTest {
        setUp()
        state.applyOrFail(fixtures.operation(move(card, CanvasAt(frame, 8.0, 8.0)), place(second, CanvasPlacement.Member(card))))
        val target = PageId(uuid(20))
        state.applyOrFail(fixtures.operation(Change.PageCreate(target, null, FractionalIndex("a5"), "Copy", layout = PageLayout.Canvas), Change.PageCopyBlocks(canvasPage, target)))
        val copiedCard = copiedBlockIdOf(target, card)
        assertEquals(CanvasAt(copiedBlockIdOf(target, frame), 8.0, 8.0), itemOf(copiedCard).at)
        assertEquals(CanvasPlacement.Member(copiedCard), placement(copiedBlockIdOf(target, second)))
    }

    @Test
    fun remapDropsMissingReferences() {
        val stored = CanvasJson.encode(item(at = CanvasAt(frame, 1.0, 2.0)))
        assertEquals(CanvasAt(null, 1.0, 2.0), (CanvasJson.parse(remapPlacement(stored, emptyMap())) as CanvasPlacement.Item).at)
        assertNull(remapPlacement(CanvasJson.encode(CanvasPlacement.Member(card)), emptyMap()))
    }

    @Test
    fun aNewerWritersUnknownFieldsAreReadLeniently() {
        val stored = """{"at":{"x":1.0,"y":2.0},"kind":"text","z":"a0","shape":"star"}"""
        assertEquals(CanvasAt(null, 1.0, 2.0), (CanvasJson.parse(stored) as CanvasPlacement.Item).at)
        assertNull(CanvasJson.parse("not json"))
    }

    @Test
    fun aCanvasRefusesToGrowPastTheConnectorLimit() = runTest {
        setUp()
        fun connector(number: Long): List<Change> {
            val blockId = BlockId(uuid(0x10000 + number))
            val ends = CanvasConnector(ConnectorEnd.OnItem(card), ConnectorEnd.OnItem(frame))
            return listOf(
                Change.BlockCreate(blockId, canvasPage, FractionalIndex("a5"), ""),
                place(blockId, CanvasPlacement.Item(ItemKind.Connector, CanvasAt(null, 0.0, 0.0), null, FractionalIndex("a0"), connector = ends)),
            )
        }
        var number = 0L
        repeat(CanvasLimits.MAX_CONNECTORS / 250) {
            state.applyOrFail(fixtures.operation((0 until 250).flatMap { connector(number++) }))
        }
        assertEquals(CanvasLimits.MAX_CONNECTORS, CanvasCounts.of(state.blocksOfPage(canvasPage)).connectors)
        val over = assertIs<ApplyResult.Rejected>(applyOperation(state, fixtures.operation(connector(number++)), ApplyContext.Local))
        assertEquals(RejectionReason.Malformed, over.reason)
        assertTrue("arrows" in over.detail)
        // Text and other items still go on (only connectors are full).
        state.applyOrFail(fixtures.operation(Change.BlockCreate(BlockId(uuid(0x9999)), canvasPage, FractionalIndex("a6"), "Note")))
    }

    @Test
    fun countsLeaveDeletedBlocksOut() {
        val placed = Block(card, canvasPage, position, "Idea", canvas = CanvasJson.encode(item()))
        val gone = Block(second, canvasPage, position, "x", canvas = CanvasJson.encode(item()), deleted = true)
        assertEquals(CanvasCounts(1, 1, 0), CanvasCounts.of(listOf(placed, gone)))
        assertNull(CanvasCounts(1, 1, 0).exceededSince(null))
        assertEquals(null, CanvasCounts(CanvasLimits.MAX_BLOCKS + 1, 0, 0).exceededSince(CanvasCounts(CanvasLimits.MAX_BLOCKS + 2, 0, 0)))
    }
}
