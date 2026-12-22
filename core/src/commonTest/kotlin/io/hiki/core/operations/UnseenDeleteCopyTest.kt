package io.hiki.core.operations

import io.hiki.core.model.Block
import io.hiki.core.model.DeviceId
import io.hiki.core.operations.OperationFixtures.Companion.RECEIVED_AT
import io.hiki.core.operations.OperationFixtures.Companion.block
import io.hiki.core.operations.OperationFixtures.Companion.page
import io.hiki.core.operations.OperationFixtures.Companion.uuid
import io.hiki.core.text.BlockText
import io.hiki.core.text.TextSeenRanges
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * docs/rtc.md §2.5, "Deleting text you haven't seen": `block.delete` carries the ids the deleter's state held (seen ranges), and the
 * text it doesn't cover is what the server copies out of the deleted block.
 */
class UnseenDeleteCopyTest {
    private val alice = DeviceId(uuid(0xA1))
    private val bob = DeviceId(uuid(0xB0))
    private val carol = DeviceId(uuid(0xC0))
    private val aliceOps = OperationFixtures(alice)
    private val bobOps = OperationFixtures(bob)
    private val carolOps = OperationFixtures(carol)
    private val pageOne = page(aliceOps.pageId())
    private val plain = block(aliceOps.blockId(), pageOne.id, text = "hello").copy(textVersion = 3)

    private fun view(vararg blocks: Block) = InMemoryStateView(listOf(pageOne), blocks.toList())

    private fun confirmed(sequence: Long) = ApplyContext.confirmed(sequence, RECEIVED_AT)

    private suspend fun InMemoryStateView.state(): BlockText = BlockTexts.stateOf(block(plain.id)!!)!!

    private suspend fun InMemoryStateView.type(fixtures: OperationFixtures, index: Int, text: String, sequence: Long) {
        val delta = state().insert(fixtures.deviceId, index, text)
        applyOrFail(fixtures.operation(Change.BlockTextDelta(plain.id, delta)), confirmed(sequence))
    }

    /** The server deletes with [seen] as [fixtures]' device and returns the copy's text (null: no copy). */
    private suspend fun InMemoryStateView.deleteAndCopy(fixtures: OperationFixtures, seen: List<TextSeenRanges>?, sequence: Long): String? {
        val change = Change.BlockDelete(plain.id, seen)
        applyOrFail(fixtures.operation(change), confirmed(sequence))
        val deleted = block(plain.id)!!
        assertTrue(deleted.deleted)
        return unseenTextCopyOf(deleted, change, fixtures.deviceId)?.text
    }

    @Test
    fun textTypedAfterTheDeleterLastHeardIsCopied() = runTest {
        val server = view(plain)
        server.type(bobOps, 5, " A", 1)
        val aliceSaw = server.state().seenRanges() // alice pulls here
        server.type(bobOps, 7, " B", 2)
        server.type(carolOps, 0, "C ", 3)
        assertEquals("C hello A B", server.state().text)
        assertEquals("C  B", server.deleteAndCopy(aliceOps, aliceSaw, 4), "carol's and bob's later text, in document order")
        // The label names the copied text's authors (docs/rtc.md §2.5 "Labels"), never the deleter.
        val deleted = server.block(plain.id)!!
        assertEquals(setOf(carol, bob), unseenTextAuthorsOf(deleted, Change.BlockDelete(plain.id, aliceSaw), alice))
    }

    /**
     * Found by the live multi-editor fuzz: the live relay is best effort, so a device can hold a replica's later
     * characters without earlier ones it missed (a dropped socket). The ranges say exactly what it held; a "highest
     * clock" per replica would have claimed the missed ones as seen and sent them to the trash.
     */
    @Test
    fun aMissedEarlierInsertIsCopiedThoughLaterOnesOfTheSameReplicaWereSeen() = runTest {
        val server = view(plain)
        val missed = server.state().insert(bob, 5, " missed")
        server.applyOrFail(bobOps.operation(Change.BlockTextDelta(plain.id, missed)), confirmed(1))
        val later = server.state().insert(bob, 0, "seen ")
        server.applyOrFail(bobOps.operation(Change.BlockTextDelta(plain.id, later)), confirmed(2))
        // Alice got only the later insert live (its origins don't need the missed one).
        val alice = BlockTexts.stateOf(plain)!!
        alice.applyDelta(later)
        val aliceSaw = alice.seenRanges()
        assertEquals(listOf(TextSeenRanges(BlockText.SEED_REPLICA, listOf(3L shl 32, 5)), TextSeenRanges(bob, listOf(later.inserts.single().id.clock, 5))), aliceSaw)
        assertEquals(" missed", server.deleteAndCopy(aliceOps, aliceSaw, 3))
    }

    @Test
    fun rangesAreMergedAndUnsortedInputIsNormalized() {
        val state = BlockTexts.stateOf(plain)!!
        state.insert(bob, 0, "ab")
        state.insert(bob, 2, "cd")
        assertEquals(listOf(0L, 4L), state.seenRanges().single { it.replica == bob }.ranges, "consecutive clocks merge into one range")
        val shuffled = listOf(TextSeenRanges(bob, listOf(2, 2)), TextSeenRanges(bob, listOf(0, 1)), TextSeenRanges(BlockText.SEED_REPLICA, listOf(3L shl 32, 5)))
        assertEquals("b", state.unseenText(shuffled) { false }, "only bob@1 is outside")
    }

    @Test
    fun nothingUnseenMeansNoCopy() = runTest {
        val server = view(plain)
        server.type(bobOps, 5, " A", 1)
        assertNull(server.deleteAndCopy(aliceOps, server.state().seenRanges(), 2))
    }

    @Test
    fun theDeletersOwnTextAndDeletedTextAreNeverCopied() = runTest {
        val server = view(plain)
        val aliceSaw = server.state().seenRanges()
        server.type(aliceOps, 5, " mine", 1)
        server.type(bobOps, 0, "gone ", 2)
        val bobsIds = server.state().copy()
        val delete = bobsIds.delete(0, 5)
        server.applyOrFail(bobOps.operation(Change.BlockTextDelta(plain.id, delete)), confirmed(3))
        assertNull(server.deleteAndCopy(aliceOps, aliceSaw, 4), "alice's own typing and bob's deleted text: nothing lost")
    }

    @Test
    fun aDeleteWithoutAVectorCopiesNothingAsBefore() = runTest {
        val server = view(plain)
        server.type(bobOps, 5, " unseen", 1)
        assertNull(server.deleteAndCopy(aliceOps, null, 2))
    }

    @Test
    fun anEmptyVectorMeansTheDeleterSawNothing() = runTest {
        val server = view(plain)
        server.type(bobOps, 5, "!", 1)
        assertEquals("hello!", server.deleteAndCopy(aliceOps, emptyList(), 2))
    }

    @Test
    fun whitespaceOnlyIsNotCopied() = runTest {
        val server = view(plain)
        val aliceSaw = server.state().seenRanges()
        server.type(bobOps, 5, "  \n", 1)
        assertNull(server.deleteAndCopy(aliceOps, aliceSaw, 2))
    }

    @Test
    fun theWriterAddsTheLocalVectorToEveryDelete() = runTest {
        val local = view(plain)
        local.type(bobOps, 5, " B", 1)
        val missing = aliceOps.blockId()
        val explicit = listOf(TextSeenRanges(bob, listOf(0, 1)))
        val prepared = LocalTextWrites.prepare(
            listOf(Change.BlockDelete(plain.id), Change.BlockDelete(missing), Change.BlockDelete(plain.id, explicit)),
            local,
            alice,
            fullTextAsDeltas = false,
        )
        assertEquals(Change.BlockDelete(plain.id, local.state().seenRanges()), prepared[0])
        assertEquals(Change.BlockDelete(missing), prepared[1], "a block that isn't here gets no vector")
        assertEquals(Change.BlockDelete(plain.id, explicit), prepared[2], "a vector the caller set is kept")
    }

    @Test
    fun theVectorIsLeftOutOfTheJsonWhenAbsentAndRoundTrips() {
        val without = Change.BlockDelete(plain.id)
        val withSeen = Change.BlockDelete(plain.id, listOf(TextSeenRanges(bob, listOf(0, 7, 9, 2))))
        val json = HikiJson.server
        assertEquals("""{"kind":"block.delete","blockId":"${plain.id.value}"}""", json.encodeToString(Change.serializer(), without))
        val encoded = json.encodeToString(Change.serializer(), withSeen)
        assertEquals("""{"kind":"block.delete","blockId":"${plain.id.value}","seen":[{"replica":"${bob.value}","ranges":[0,7,9,2]}]}""", encoded)
        assertEquals(withSeen, json.decodeFromString(Change.serializer(), encoded))
    }

    @Test
    fun badVectorsAreRejected() = runTest {
        val tooManyReplicas = (0..BlockText.MAX_REPLICAS).map { i -> TextSeenRanges(DeviceId("r$i"), listOf(0, 1)) }
        val tooManyRanges = listOf(TextSeenRanges(bob, (0..TextSeenRanges.MAX_RANGES).flatMap { i -> listOf(2L * i, 1L) }))
        val bad = listOf(
            tooManyReplicas, tooManyRanges,
            listOf(TextSeenRanges(bob, listOf(-1, 1))), listOf(TextSeenRanges(bob, listOf(0, 0))), listOf(TextSeenRanges(bob, listOf(0))),
            listOf(TextSeenRanges(bob, listOf(Long.MAX_VALUE, 2))), listOf(TextSeenRanges(DeviceId(""), listOf(0, 1))),
            listOf(TextSeenRanges(DeviceId("x".repeat(65)), listOf(0, 1))),
        )
        for (seen in bad) {
            val result = applyOperation(view(plain), aliceOps.operation(Change.BlockDelete(plain.id, seen)), ApplyContext.Local)
            assertIs<ApplyResult.Rejected>(result)
        }
    }

    @Test
    fun undoRestoresTheBlockAndTheVectorDoesNotChangeTheInverse() = runTest {
        val server = view(plain)
        server.type(bobOps, 5, " B", 1)
        val applied = server.applyOrFail(aliceOps.operation(Change.BlockDelete(plain.id, emptyList())), confirmed(2))
        assertEquals(listOf(Change.BlockRestore(plain.id)), applied.inverse.map { it.change })
        server.undo(applied, aliceOps)
        assertEquals(false, server.block(plain.id)!!.deleted)
        assertEquals("hello B", server.block(plain.id)!!.text)
    }
}
