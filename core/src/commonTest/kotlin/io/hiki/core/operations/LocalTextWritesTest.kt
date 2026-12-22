package io.hiki.core.operations

import io.hiki.core.model.Block
import io.hiki.core.model.DeviceId
import io.hiki.core.operations.OperationFixtures.Companion.block
import io.hiki.core.operations.OperationFixtures.Companion.page
import io.hiki.core.operations.OperationFixtures.Companion.uuid
import io.hiki.core.text.CharId
import io.hiki.core.text.DeviceTextClocks
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The device writer's text rule (docs/rtc.md §2.4): the editor's full-text writes as deltas, and no reused clocks. */
class LocalTextWritesTest {
    private val alice = DeviceId(uuid(0xA1))
    private val bob = DeviceId(uuid(0xB0))
    private val aliceOps = OperationFixtures(alice)
    private val pageOne = page(aliceOps.pageId())
    private val plain = block(aliceOps.blockId(), pageOne.id, text = "make this bold").copy(textVersion = 3, textDeviceId = alice)

    private fun view(vararg blocks: Block) = InMemoryStateView(listOf(pageOne), blocks.toList())

    @Test
    fun aCurrentFullTextWriteBecomesADeltaOfTheDevicesOwnIds() = runTest {
        val view = view(plain)
        val edit = Change.BlockEditText(plain.id, "make this **bold**", baseTextVersion = 3)
        val delta = assertIs<Change.BlockTextDelta>(LocalTextWrites.prepare(listOf(edit), view, alice, fullTextAsDeltas = true).single())
        assertTrue(delta.delta.inserts.all { it.id.replica == alice }, "the device's own replica, not its ~diff one")
        assertEquals(listOf("**", "**"), delta.delta.inserts.map { it.text })
        view.applyOrFail(aliceOps.operation(delta))
        assertEquals("make this **bold**", view.block(plain.id)!!.text)
    }

    @Test
    fun otherWritersKeepTheirFullTextWrites() = runTest {
        val edit = Change.BlockEditText(plain.id, "make this **bold**", baseTextVersion = 3)
        assertEquals(listOf<Change>(edit), LocalTextWrites.prepare(listOf(edit), view(plain), alice, fullTextAsDeltas = false))
    }

    @Test
    fun anUnchangedTextAndAMissingBlockStayFullTextWrites() = runTest {
        val same = Change.BlockEditText(plain.id, plain.text, baseTextVersion = 3)
        val missing = Change.BlockEditText(aliceOps.blockId(), "x", baseTextVersion = 0)
        assertEquals(listOf<Change>(same, missing), LocalTextWrites.prepare(listOf(same, missing), view(plain), alice, fullTextAsDeltas = true))
    }

    @Test
    fun aStaleFullTextWriteMergesAndCopiesTheTextItOverwrote() = runTest {
        // Bob's newer text arrived; the editor wrote a full text made on version 3.
        val bobsText = plain.copy(text = "make this bold, Bob says", textVersion = 4, textDeviceId = bob, textState = null)
        val view = view(bobsText)
        val edit = Change.BlockEditText(plain.id, "make this **bold**", baseTextVersion = 3)
        val prepared = LocalTextWrites.prepare(listOf(edit), view, alice, fullTextAsDeltas = true)
        val delta = assertIs<Change.BlockTextDelta>(prepared[0])
        val copy = assertIs<Change.BlockCreate>(prepared[1])
        // Unnamed: the text is Bob's, and this device can't name Bob's person (docs/rtc.md §2.5 "Labels").
        assertEquals(CONFLICT_COPY_PREFIX + "make this bold, Bob says", copy.text, "what the server's conflict rule would copy")
        assertTrue(copy.position > plain.position)
        view.applyOrFail(aliceOps.operation(prepared))
        assertEquals("make this **bold**", view.block(plain.id)!!.text)
        assertTrue(delta.delta.inserts.all { it.id.replica == alice })
    }

    @Test
    fun theCopyGoesBeforeABlockTheSameOperationPutsAfterTheEditedOne() = runTest {
        val next = block(aliceOps.blockId(), pageOne.id, text = "next").copy(position = io.hiki.core.ordering.FractionalIndex.between(plain.position, null))
        val bobsText = plain.copy(text = "theirs", textVersion = 4, textDeviceId = bob)
        val split = io.hiki.core.ordering.FractionalIndex.between(plain.position, next.position)
        val changes = listOf(
            Change.BlockEditText(plain.id, "mine", baseTextVersion = 3),
            Change.BlockCreate(aliceOps.blockId(), pageOne.id, split, "tail"),
        )
        val copy = LocalTextWrites.prepare(changes, view(bobsText, next), alice, fullTextAsDeltas = true).filterIsInstance<Change.BlockCreate>().last()
        assertTrue(copy.position > plain.position && copy.position < split, "between the block and the operation's new block")
    }

    @Test
    fun aDeltaReusingTheDevicesClocksGetsFreshIds() = runTest {
        val view = view(plain)
        val first = BlockTexts.stateOf(plain)!!.insert(alice, 14, "!")
        view.applyOrFail(aliceOps.operation(Change.BlockTextDelta(plain.id, first)))
        // A replica that missed the first delta picks the same clock for its own typing, then types inside it.
        val stale = BlockTexts.stateOf(plain)!!
        var reused = stale.insert(alice, 0, "Do ")
        reused += stale.insert(alice, 2, "ne")
        assertEquals(first.inserts.single().id, reused.inserts.first().id)
        val prepared = assertIs<Change.BlockTextDelta>(LocalTextWrites.prepare(listOf(Change.BlockTextDelta(plain.id, reused)), view, alice, fullTextAsDeltas = true).single())
        val ids = prepared.delta.inserts.map { it.id }
        assertTrue(ids.none { BlockTexts.stateOf(view.block(plain.id)!!)!!.contains(it) }, "no id the state already holds")
        assertEquals(CharId(alice, ids[0].clock + 1), prepared.delta.inserts[1].originLeft, "its own references move along")
        assertEquals(CharId(alice, ids[0].clock + 2), prepared.delta.inserts[1].originRight, "its own references move along")
        view.applyOrFail(aliceOps.operation(prepared))
        assertEquals("Done make this bold!", view.block(plain.id)!!.text)
    }

    /** docs/rtc-r5.md §2: a batch of keystrokes leaves the writer as one insert per typed run. */
    @Test
    fun typedKeystrokesLeaveAsOneInsert() = runTest {
        val state = BlockTexts.stateOf(plain)!!
        var typed = state.insert(alice, 0, "N", DeviceTextClocks(alice, 100))
        for ((offset, character) in "ow ".withIndex()) typed += state.insert(alice, 1 + offset, character.toString(), DeviceTextClocks(alice, 101L + offset))
        val view = view(plain)
        val prepared = assertIs<Change.BlockTextDelta>(LocalTextWrites.prepare(listOf(Change.BlockTextDelta(plain.id, typed)), view, alice, fullTextAsDeltas = true).single())
        assertEquals(listOf("Now "), prepared.delta.inserts.map { it.text })
        assertEquals(typed.inserts.first().id, prepared.delta.inserts.single().id)
        view.applyOrFail(aliceOps.operation(prepared))
        assertEquals("Now make this bold", view.block(plain.id)!!.text)
    }

    @Test
    fun aDeltaWithFreshIdsIsLeftAsItIs() = runTest {
        val change = Change.BlockTextDelta(plain.id, BlockTexts.stateOf(plain)!!.insert(alice, 0, "A "))
        assertSame(change, LocalTextWrites.prepare(listOf(change), view(plain), alice, fullTextAsDeltas = true).single())
    }
}
