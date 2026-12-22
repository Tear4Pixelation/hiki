package io.hiki.core.operations

import io.hiki.core.model.Block
import io.hiki.core.model.DeviceId
import io.hiki.core.operations.OperationFixtures.Companion.RECEIVED_AT
import io.hiki.core.operations.OperationFixtures.Companion.block
import io.hiki.core.operations.OperationFixtures.Companion.page
import io.hiki.core.operations.OperationFixtures.Companion.uuid
import io.hiki.core.text.BlockText
import io.hiki.core.text.CharId
import io.hiki.core.text.TextCodec
import io.hiki.core.text.TextDelta
import io.hiki.core.text.TextInsert
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `block.textDelta` apply, `block.editText` as a diff delta, other writers, and selective text undo (docs/rtc.md R2). */
class TextDeltaApplyTest {
    private val alice = DeviceId(uuid(0xA1))
    private val bob = DeviceId(uuid(0xB0))
    private val aliceOps = OperationFixtures(alice)
    private val bobOps = OperationFixtures(bob)
    private val pageOne = page(aliceOps.pageId())
    private val plain = block(aliceOps.blockId(), pageOne.id, text = "hello").copy(textVersion = 3)

    private fun view(vararg blocks: Block) = InMemoryStateView(listOf(pageOne), blocks.toList())

    private fun confirmed(sequence: Long) = ApplyContext.confirmed(sequence, RECEIVED_AT)

    private suspend fun InMemoryStateView.stateOf(block: Block): BlockText = BlockTexts.stateOf(block(block.id)!!)!!

    @Test
    fun aDeltaOnAPlainBlockIntegratesIntoItsSeed() = runTest {
        val view = view(plain)
        val delta = BlockTexts.stateOf(plain)!!.insert(alice, 5, " world")
        assertEquals(3L, delta.seed, "made against the implicit seed at the block's version")
        view.applyOrFail(aliceOps.operation(Change.BlockTextDelta(plain.id, delta)))
        val local = view.block(plain.id)!!
        assertEquals("hello world", local.text)
        assertEquals(3L, local.textVersion, "a local apply keeps the version")
        val state = assertNotNull(local.textState)
        assertEquals("hello world", (TextCodec.decodeBase64(state) as io.hiki.core.text.TextDecodeResult.Ok).value.text)

        val server = view(plain)
        server.applyOrFail(aliceOps.operation(Change.BlockTextDelta(plain.id, delta)), confirmed(10))
        val confirmedBlock = server.block(plain.id)!!
        assertEquals(4L, confirmedBlock.textVersion)
        assertEquals(alice, confirmedBlock.textDeviceId)
        assertEquals(local.textState, confirmedBlock.textState, "the same state on every replica")
    }

    @Test
    fun concurrentDeltasMergeInEitherOrder() = runTest {
        val aliceDelta = BlockTexts.stateOf(plain)!!.insert(alice, 5, " world")
        val bobDelta = BlockTexts.stateOf(plain)!!.insert(bob, 0, "Oh, ")
        val first = view(plain)
        first.applyOrFail(aliceOps.operation(Change.BlockTextDelta(plain.id, aliceDelta)), confirmed(1))
        first.applyOrFail(bobOps.operation(Change.BlockTextDelta(plain.id, bobDelta)), confirmed(2))
        val second = view(plain)
        second.applyOrFail(bobOps.operation(Change.BlockTextDelta(plain.id, bobDelta)), confirmed(1))
        second.applyOrFail(aliceOps.operation(Change.BlockTextDelta(plain.id, aliceDelta)), confirmed(2))
        assertEquals("Oh, hello world", first.block(plain.id)!!.text)
        assertEquals(first.block(plain.id)!!.textState, second.block(plain.id)!!.textState)
        assertEquals(5L, first.block(plain.id)!!.textVersion)
    }

    @Test
    fun aDuplicateDeltaWritesNothing() = runTest {
        val view = view(plain)
        val delta = BlockTexts.stateOf(plain)!!.insert(alice, 5, "!")
        view.applyOrFail(aliceOps.operation(Change.BlockTextDelta(plain.id, delta)), confirmed(1))
        val again = applyOperation(view, aliceOps.operation(Change.BlockTextDelta(plain.id, delta)), confirmed(2))
        assertIs<ApplyResult.Applied>(again)
        assertTrue(again.rowWrites.isEmpty())
    }

    @Test
    fun insertsMustUseTheAuthorsDevice() = runTest {
        val bobsIds = BlockTexts.stateOf(plain)!!.insert(bob, 0, "x")
        assertRejected(view(plain), aliceOps.operation(Change.BlockTextDelta(plain.id, bobsIds)))
        val seedIds = TextDelta(3, listOf(TextInsert(CharId(BlockText.SEED_REPLICA, 99), text = "x")))
        assertRejected(view(plain), aliceOps.operation(Change.BlockTextDelta(plain.id, seedIds)))
        val undoPlaceholder = TextDelta(3, listOf(TextInsert(CharId(TextUndo.PLACEHOLDER_REPLICA, 0), text = "x")))
        assertRejected(view(plain), aliceOps.operation(Change.BlockTextDelta(plain.id, undoPlaceholder)))
    }

    @Test
    fun textRulesAndLimitsApplyToTheResult() = runTest {
        val control = BlockTexts.stateOf(plain)!!.insert(alice, 0, "\u0007")
        assertRejected(view(plain), aliceOps.operation(Change.BlockTextDelta(plain.id, control)))
        val long = block(aliceOps.blockId(), pageOne.id, text = "x".repeat(OperationLimits.MAX_TEXT_LENGTH))
        val tooLong = BlockTexts.stateOf(long)!!.insert(alice, 0, "y")
        assertRejected(view(long), aliceOps.operation(Change.BlockTextDelta(long.id, tooLong)))
        val stale = BlockText.seed("hello", 2).insert(alice, 0, "x")
        assertRejected(view(plain), aliceOps.operation(Change.BlockTextDelta(plain.id, stale)))
    }

    @Test
    fun aStateLargerThanItsLimitIsRejected() = runTest {
        // Many tombstone runs between short visible runs: the state outgrows 4 × text + 64 KB.
        val state = BlockText.seed("", 0)
        repeat(12_000) { state.insert(alice, state.length, "ab"); state.delete(state.length - 2, 1) }
        assertTrue(TextCodec.encode(state).size > BlockTexts.maxStateBytes(state.length), "the fixture is over the limit")
        val bloated = block(aliceOps.blockId(), pageOne.id, text = state.text).copy(textState = TextCodec.encodeBase64(state))
        val next = state.copy().insert(alice, 0, "z")
        assertRejected(view(bloated), aliceOps.operation(Change.BlockTextDelta(bloated.id, next)), confirmed(1))
        // docs/rtc-r5.md §3.2 "Hard, inline": the server (lenient, resetting in the same commit) and a device's local
        // optimistic apply (replaced by the server's rows) keep the write; the stored state is then over the limit.
        val lenient = ApplyContext.confirmed(1, RECEIVED_AT, allowsOverLimitText = true)
        for (context in listOf(lenient, ApplyContext.Local)) {
            val server = view(bloated)
            server.applyOrFail(aliceOps.operation(Change.BlockTextDelta(bloated.id, next)), context)
            assertTrue(BlockTexts.exceedsLimit(server.block(bloated.id)!!))
            assertEquals("z" + state.text, server.block(bloated.id)!!.text)
        }
    }

    @Test
    fun reseedMakesTheBlockPlainAtTheNextVersionAndIsANoOpOtherwise() = runTest {
        // docs/rtc-r5.md §3.1: text kept, state dropped, version + 1 recorded as reseededAt; pure (replays do nothing).
        val view = view(plain)
        view.applyOrFail(aliceOps.operation(Change.BlockTextDelta(plain.id, view.stateOf(plain).insert(alice, 5, "!"))), confirmed(1))
        val typed = view.block(plain.id)!!
        assertTrue(typed.textState != null)
        val reseed = Change.BlockReseed(plain.id, typed.textVersion)
        view.applyOrFail(aliceOps.operation(reseed), confirmed(2))
        val reseeded = view.block(plain.id)!!
        assertEquals(typed.copy(textState = null, textVersion = typed.textVersion + 1, reseededAt = typed.textVersion + 1), reseeded)
        assertEquals(BlockText.seed(typed.text, typed.textVersion + 1).text, BlockTexts.stateOf(reseeded)!!.text)
        // Again (a duplicate), at another version, or on a plain block: nothing changes.
        val again = applyOperation(view, aliceOps.operation(reseed), confirmed(3))
        assertIs<ApplyResult.Applied>(again)
        assertTrue(again.rowWrites.isEmpty())
        assertTrue(Change.BlockReseed(plain.id, 99).let { applyOperation(view, aliceOps.operation(it), confirmed(3)) as ApplyResult.Applied }.rowWrites.isEmpty())
    }

    @Test
    fun aFullTextWriteBasedRightBeforeAResetIsNotAConflict() = runTest {
        // docs/rtc-r5.md §3.1 "Why reseededAt": base = reseededAt − 1 is current while the block is at reseededAt.
        val reset = plain.copy(textVersion = 8, reseededAt = 8, textDeviceId = bob)
        assertFalse(detectTextConflict(reset, Change.BlockEditText(plain.id, "x", baseTextVersion = 7), alice))
        assertTrue(detectTextConflict(reset, Change.BlockEditText(plain.id, "x", baseTextVersion = 6), alice))
        assertTrue(detectTextConflict(reset.copy(textVersion = 9), Change.BlockEditText(plain.id, "x", baseTextVersion = 7), alice))
    }

    @Test
    fun diffWritesAfterAResetNeverReuseAnOlderEpochsIds() = runTest {
        // docs/rtc-r5.md §3.4: `~diff` clocks start at seedVersion · 2³², so ids stay unique across epochs.
        val written = assertNotNull(BlockTexts.diffOrPlain(plain.copy(textVersion = 5), "hello there", alice))
        val diffIds = BlockTexts.stateOf(written)!!.visibleIds().filter { it.replica == BlockTexts.diffReplicaOf(alice) }
        assertTrue(diffIds.isNotEmpty() && diffIds.all { it.clock >= 5L shl 32 })
    }

    @Test
    fun editTextAppliesAsADeterministicDiffThatMergesWithDeltas() = runTest {
        // Bob types offline against the plain block; Alice replaces the text with a current base.
        val bobDelta = BlockTexts.stateOf(plain)!!.insert(bob, 5, "!")
        val server = view(plain)
        server.applyOrFail(aliceOps.operation(Change.BlockEditText(plain.id, "help", baseTextVersion = 3)), confirmed(1))
        val afterEdit = server.block(plain.id)!!
        assertEquals("help", afterEdit.text)
        assertEquals(4L, afterEdit.textVersion)
        val replicas = server.stateOf(plain).replicaIds
        assertTrue(BlockTexts.diffReplicaOf(alice) in replicas && alice !in replicas, "diff writes use the diff replica")
        // The same edit applied elsewhere (the device's own optimistic apply) gives the same state.
        val device = view(plain)
        device.applyOrFail(aliceOps.operation(Change.BlockEditText(plain.id, "help", baseTextVersion = 3)))
        assertEquals(afterEdit.textState, device.block(plain.id)!!.textState)
        // Bob's delta still integrates: "hel" + "p" from Alice, Bob's "!" after the deleted "o".
        server.applyOrFail(bobOps.operation(Change.BlockTextDelta(plain.id, bobDelta)), confirmed(2))
        assertEquals("help!", server.block(plain.id)!!.text)
    }

    @Test
    fun aStaleEditTextStillOverwrites() = runTest {
        val server = view(plain)
        server.applyOrFail(bobOps.operation(Change.BlockTextDelta(plain.id, BlockTexts.stateOf(plain)!!.insert(bob, 0, "> "))), confirmed(1))
        server.applyOrFail(aliceOps.operation(Change.BlockEditText(plain.id, "replaced", baseTextVersion = 3)), confirmed(2))
        val block = server.block(plain.id)!!
        assertEquals("replaced", block.text)
        assertEquals("replaced", BlockTexts.stateOf(block)!!.text)
    }

    @Test
    fun otherTextWritersKeepTheStateInStep() = runTest {
        val server = view(plain)
        server.applyOrFail(bobOps.operation(Change.BlockTextDelta(plain.id, BlockTexts.stateOf(plain)!!.insert(bob, 5, " {=1+1}"))), confirmed(1))
        val target = io.hiki.core.databases.BlockFormulaTarget.Inline(plain.id)
        server.applyOrFail(aliceOps.operation(Change.RewriteFormula(target, "1+1", "2+2")), confirmed(2))
        val block = server.block(plain.id)!!
        assertEquals("hello {=2+2}", block.text)
        assertEquals(block.text, assertNotNull(BlockTexts.stateOf(block), "the state materializes to the text").text)
        // Bob's later typing still merges into the rewritten text.
        server.applyOrFail(bobOps.operation(Change.BlockTextDelta(plain.id, server.stateOf(plain).insert(bob, 0, "> "))), confirmed(3))
        assertEquals("> hello {=2+2}", server.block(plain.id)!!.text)
    }

    @Test
    fun aDeltaIntoADeletedBlockIsAccepted() = runTest {
        val view = view(plain.copy(deleted = true))
        view.applyOrFail(aliceOps.operation(Change.BlockTextDelta(plain.id, BlockTexts.stateOf(plain)!!.insert(alice, 5, "!"))))
        assertEquals("hello!", view.block(plain.id)!!.text)
    }

    @Test
    fun undoRevertsOnlyMyOwnInsert() = runTest {
        val view = view(plain)
        val mine = view.applyOrFail(aliceOps.operation(Change.BlockTextDelta(plain.id, view.stateOf(plain).insert(alice, 5, " world"))))
        view.applyOrFail(bobOps.operation(Change.BlockTextDelta(plain.id, view.stateOf(plain).insert(bob, 0, "Oh, "))))
        assertEquals("Oh, hello world", view.block(plain.id)!!.text)
        // No "Undo anyway" for text: the precondition only fails after an epoch reset (docs/rtc-r5.md §3.5).
        assertIs<UndoPrecondition.TextEpochIs>(mine.inverse.single().precondition)
        assertTrue(mine.inverse.single().precondition.holds(view))
        val plan = planUndo(mine.inverse, view, force = false)
        assertIs<UndoPlan.Ready>(plan)
        assertTrue(TextUndo.isTemplate(plan.changes.single()) || plan.changes.single() is Change.BlockTextDelta)
        val undone = view.applyOrFail(aliceOps.operation(TextUndo.resolve(plan.changes, view, alice)))
        assertEquals("Oh, hello", view.block(plain.id)!!.text, "Bob's edit stays")
        // Redo brings my text back, with new ids of mine.
        val redo = planUndo(undone.inverse, view, force = false)
        assertIs<UndoPlan.Ready>(redo)
        view.applyOrFail(aliceOps.operation(TextUndo.resolve(redo.changes, view, alice)))
        assertEquals("Oh, hello world", view.block(plain.id)!!.text)
    }

    @Test
    fun undoOfADeleteTypesTheTextAgainAtItsPlace() = runTest {
        val view = view(plain)
        val mine = view.applyOrFail(aliceOps.operation(Change.BlockTextDelta(plain.id, view.stateOf(plain).delete(2, 3))))
        assertEquals("he", view.block(plain.id)!!.text)
        view.applyOrFail(bobOps.operation(Change.BlockTextDelta(plain.id, view.stateOf(plain).insert(bob, 0, "X"))))
        view.applyOrFail(bobOps.operation(Change.BlockTextDelta(plain.id, view.stateOf(plain).insert(bob, 3, "Y"))))
        assertEquals("XheY", view.block(plain.id)!!.text)
        val plan = planUndo(mine.inverse, view, force = false)
        assertIs<UndoPlan.Ready>(plan)
        val resolved = TextUndo.resolve(plan.changes, view, alice)
        val reinserted = (resolved.single() as Change.BlockTextDelta).delta.inserts
        assertTrue(reinserted.all { it.id.replica == alice }, "re-inserts use my device's fresh ids")
        view.applyOrFail(aliceOps.operation(resolved))
        assertEquals("XhelloY", view.block(plain.id)!!.text)
    }

    @Test
    fun twoTemplatesForOneBlockGetDistinctClocks() = runTest {
        val view = view(plain)
        val first = view.applyOrFail(aliceOps.operation(Change.BlockTextDelta(plain.id, view.stateOf(plain).delete(0, 1))))
        val second = view.applyOrFail(aliceOps.operation(Change.BlockTextDelta(plain.id, view.stateOf(plain).delete(3, 1))))
        assertEquals("ell", view.block(plain.id)!!.text)
        val resolved = TextUndo.resolve(second.inverse.map { it.change } + first.inverse.map { it.change }, view, alice)
        val clocks = resolved.flatMap { (it as Change.BlockTextDelta).delta.inserts }.map { it.id }
        assertEquals(clocks.size, clocks.toSet().size)
        view.applyOrFail(aliceOps.operation(resolved))
        assertEquals("hello", view.block(plain.id)!!.text)
    }

    @Test
    fun editTextKeepsItsTextPrecondition() = runTest {
        val view = view(plain)
        val applied = view.applyOrFail(aliceOps.operation(Change.BlockEditText(plain.id, "bye", 3)))
        assertIs<UndoPrecondition.BlockTextIs>(applied.inverse.single().precondition)
        assertNull(TextUndo.resolve(listOf(applied.inverse.single().change), view, alice).singleOrNull { TextUndo.isTemplate(it) })
    }

    @Test
    fun undoAfterAResetAsksAndThenWritesTheTextBack() = runTest {
        // docs/rtc-r5.md §3.5 "Undo templates": the ids are gone; "Undo anyway" falls back to the full-text undo.
        val view = view(plain)
        val mine = view.applyOrFail(aliceOps.operation(Change.BlockTextDelta(plain.id, view.stateOf(plain).insert(alice, 5, " world"))), confirmed(1))
        val typed = view.block(plain.id)!!
        view.applyOrFail(bobOps.operation(Change.BlockReseed(plain.id, typed.textVersion)), confirmed(2))
        view.applyOrFail(bobOps.operation(Change.BlockTextDelta(plain.id, view.stateOf(view.block(plain.id)!!).insert(bob, 0, "Oh, "))), confirmed(3))
        assertIs<UndoPlan.Conflicted>(planUndo(mine.inverse, view, force = false))
        val forced = assertIs<UndoPlan.Ready>(planUndo(mine.inverse, view, force = true))
        view.applyOrFail(aliceOps.operation(forced.changes), confirmed(4))
        assertEquals("hello", view.block(plain.id)!!.text)
    }

    /**
     * docs/rtc-r5.md §3.4: a delta whose insert has crossed origins, also when its left origin is the delta's own earlier
     * character, would store a state no decoder accepts. Apply refuses it everywhere the same way (pure), for block text
     * and titles, and leaves the row untouched; a malicious or buggy client can't corrupt a block.
     */
    @Test
    fun aDeltaWithCrossedOriginsIsRefusedWithoutTouchingTheRow() = runTest {
        val seedState = BlockTexts.stateOf(plain)!!
        val first = seedState.idAt(0)
        val second = seedState.idAt(1)
        val ownX = CharId(alice, 0)
        // "x" between h and e, then "y" left of its own x but right-bounded by h, which comes before x: crossed.
        val crossedOwn = TextDelta(
            3,
            listOf(TextInsert(ownX, first, second, "x"), TextInsert(CharId(alice, 1), ownX, first, "y")),
        )
        val crossedSeed = TextDelta(3, listOf(TextInsert(ownX, second, first, "x")))
        for (delta in listOf(crossedOwn, crossedSeed)) {
            val direct = BlockTexts.stateOf(plain)!!.applyDelta(delta)
            assertIs<io.hiki.core.text.TextDeltaResult.Rejected>(direct)
            assertIs<io.hiki.core.text.TextDeltaError.CrossedOrigins>(direct.error)
            val write = assertIs<BlockTexts.TextWrite.Failed>(BlockTexts.integrate(plain, delta, allowOverLimit = true))
            assertEquals(BlockTexts.TextWriteFailure.CrossedOrigins, write.kind)
            for (context in listOf(ApplyContext.Local, confirmed(1), ApplyContext.confirmed(1, RECEIVED_AT, allowsOverLimitText = true))) {
                val view = view(plain)
                val result = assertIs<ApplyResult.Rejected>(applyOperation(view, aliceOps.operation(Change.BlockTextDelta(plain.id, delta)), context))
                assertEquals(RejectionReason.Malformed, result.reason)
                assertTrue(result.detail.contains("CrossedOrigins"), result.detail)
                assertEquals(plain, view.block(plain.id))
            }
        }
        // The same for a title (docs/rtc-r5.md §6).
        val titled = pageOne.copy(title = "hello", titleVersion = 3)
        val titleView = InMemoryStateView(listOf(titled), emptyList())
        val titleResult = assertIs<ApplyResult.Rejected>(applyOperation(titleView, aliceOps.operation(Change.PageTitleDelta(titled.id, crossedOwn)), confirmed(1)))
        assertEquals(RejectionReason.Malformed, titleResult.reason)
        assertEquals(titled, titleView.page(titled.id))
        // A well-formed delta with an origin of its own still applies.
        val fine = TextDelta(3, listOf(TextInsert(ownX, first, second, "x"), TextInsert(CharId(alice, 1), ownX, second, "y")))
        val view = view(plain)
        view.applyOrFail(aliceOps.operation(Change.BlockTextDelta(plain.id, fine)), confirmed(1))
        assertEquals("hxyello", view.block(plain.id)!!.text)
    }

    private suspend fun assertRejected(view: InMemoryStateView, operation: Operation, context: ApplyContext = ApplyContext.Local) {
        val result = applyOperation(view, operation, context)
        assertIs<ApplyResult.Rejected>(result, "expected a rejection")
    }
}
