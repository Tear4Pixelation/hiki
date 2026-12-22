package io.hiki.core.text

import io.hiki.core.model.DeviceId
import io.hiki.core.text.BlockTextConvergenceTest.Companion.mutate
import io.hiki.core.text.BlockTextConvergenceTest.Companion.randomText
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BlockTextTest {
    private val alice = DeviceId("alice")
    private val bob = DeviceId("bob")

    private fun exchange(first: BlockText, firstDelta: TextDelta, second: BlockText, secondDelta: TextDelta) {
        assertEquals(TextDeltaResult.Applied(true), first.applyDelta(secondDelta))
        assertEquals(TextDeltaResult.Applied(true), second.applyDelta(firstDelta))
        assertEquals(first.text, second.text)
        assertContentEquals(TextCodec.encode(first), TextCodec.encode(second))
    }

    // ---------------------------------------------------------------- reference model

    @Test
    fun sequentialEditsMatchPlainStringOperations() {
        for (seed in 0 until 200) {
            val random = Random(seed)
            val initial = randomText(random, random.nextInt(10))
            val state = BlockText.seed(initial, 3)
            val replay = BlockText.seed(initial, 3)
            val model = StringBuilder(initial)
            repeat(60) {
                val delta = if (model.isEmpty() || random.nextInt(3) > 0) {
                    val index = random.nextInt(model.length + 1)
                    val inserted = randomText(random, 1 + random.nextInt(5))
                    model.insert(index, inserted)
                    state.insert(if (random.nextBoolean()) alice else bob, index, inserted)
                } else {
                    val index = random.nextInt(model.length)
                    val count = 1 + random.nextInt(minOf(5, model.length - index))
                    model.deleteRange(index, index + count)
                    state.delete(index, count)
                }
                assertEquals(model.toString(), state.text, "seed $seed")
                assertEquals(model.length, state.length)
                assertEquals(TextDeltaResult.Applied(true), replay.applyDelta(delta))
            }
            assertContentEquals(TextCodec.encode(state), TextCodec.encode(replay), "seed $seed")
            for (i in 0 until state.length) {
                val id = state.idAt(i)
                assertEquals(i, state.indexOf(id, CaretSide.Before))
                assertEquals(i + 1, state.indexOf(id, CaretSide.After))
            }
        }
    }

    @Test
    fun typingMergesIntoFewRuns() {
        val state = BlockText.seed("", 0)
        for (i in 0 until 1000) state.insert(alice, i, "x")
        assertEquals(1, state.runCount)
        // Typing in the middle of the seed text: one run for the typed word plus the split seed.
        val middle = BlockText.seed("hello world", 1)
        for ((offset, character) in "big ".withIndex()) middle.insert(alice, 6 + offset, character.toString())
        assertEquals("hello big world", middle.text)
        assertEquals(3, middle.runCount)
    }

    // ---------------------------------------------------------------- non-interleaving

    @Test
    fun concurrentWordsAtTheSamePlaceDoNotInterleave() {
        for (backwards in listOf(false, true)) {
            for ((firstName, secondName) in listOf("alice" to "bob", "bob" to "alice")) {
                val first = BlockText.seed("ab", 1)
                val second = BlockText.seed("ab", 1)
                val firstDeltas = typeWord(first, DeviceId(firstName), 1, "hello", backwards)
                val secondDeltas = typeWord(second, DeviceId(secondName), 1, "world", backwards)
                // Deliver keystroke by keystroke, interleaved.
                for (i in 0 until 5) {
                    first.applyDelta(secondDeltas[i])
                    second.applyDelta(firstDeltas[i])
                }
                assertEquals(first.text, second.text)
                assertTrue(
                    first.text == "ahelloworldb" || first.text == "aworldhellob",
                    "interleaved: ${first.text} (backwards=$backwards)",
                )
            }
        }
    }

    private fun typeWord(state: BlockText, device: DeviceId, index: Int, word: String, backwards: Boolean): List<TextDelta> =
        if (backwards) {
            word.reversed().map { state.insert(device, index, it.toString()) }
        } else {
            word.mapIndexed { offset, character -> state.insert(device, index + offset, character.toString()) }
        }

    @Test
    fun concurrentInsertAndDeleteMerge() {
        val first = BlockText.seed("hello world", 2)
        val second = BlockText.seed("hello world", 2)
        val firstDelta = first.delete(0, 6)
        val secondDelta = second.insert(bob, 11, "!")
        exchange(first, firstDelta, second, secondDelta)
        assertEquals("world!", first.text)
    }

    // ---------------------------------------------------------------- seeding

    @Test
    fun seedingIsDeterministic() {
        val first = BlockText.seed("hello", 7)
        val second = BlockText.seed("hello", 7)
        assertContentEquals(TextCodec.encode(first), TextCodec.encode(second))
        assertEquals(CharId(BlockText.SEED_REPLICA, 7L shl 32), first.idAt(0))
        assertEquals(CharId(BlockText.SEED_REPLICA, (7L shl 32) + 4), first.idAt(4))
        assertEquals(7L, first.seedVersion)
        // Two devices typing into the same old block offline agree.
        exchange(first, first.insert(alice, 5, " A"), second, second.insert(bob, 0, "B "))
        assertEquals("B hello A", first.text)
    }

    @Test
    fun deltaAgainstAnotherSeedIsStale() {
        val state = BlockText.seed("hello", 7)
        val other = BlockText.seed("hello", 8)
        val delta = other.insert(alice, 0, "x")
        assertEquals(TextDeltaResult.Rejected(TextDeltaError.StaleSeed(7, 8)), state.applyDelta(delta))
        assertEquals("hello", state.text)
    }

    // ---------------------------------------------------------------- validation

    @Test
    fun unknownOriginIsRejectedWithoutPartialApply() {
        val state = BlockText.seed("abc", 1)
        val before = TextCodec.encode(state)
        val valid = TextInsert(CharId(alice, 0), state.idAt(0), state.idAt(1), "x")
        val invalid = TextInsert(CharId(alice, 1), CharId(bob, 99), null, "y")
        val result = state.applyDelta(TextDelta(1, listOf(valid, invalid)))
        assertEquals(TextDeltaResult.Rejected(TextDeltaError.UnknownOrigin(CharId(bob, 99))), result)
        assertContentEquals(before, TextCodec.encode(state))
        val missingDelete = state.applyDelta(TextDelta(1, listOf(valid), listOf(TextDeleteRange(bob, 0, 1))))
        assertEquals(TextDeltaResult.Rejected(TextDeltaError.UnknownDeleteTarget(CharId(bob, 0))), missingDelete)
        assertContentEquals(before, TextCodec.encode(state))
    }

    @Test
    fun structurallyInvalidDeltasAreRejected() {
        val state = BlockText.seed("abc", 1)
        val first = state.idAt(0)
        val last = state.idAt(2)
        val cases = listOf(
            TextDelta(inserts = listOf(TextInsert(CharId(alice, 0), null, null, ""))),
            TextDelta(inserts = listOf(TextInsert(CharId(alice, -1), null, null, "x"))),
            TextDelta(inserts = listOf(TextInsert(CharId(alice, Long.MAX_VALUE), null, null, "xy"))),
            TextDelta(inserts = listOf(TextInsert(CharId(alice, 0), last, first, "x"))),
            TextDelta(inserts = listOf(TextInsert(CharId(alice, 0), CharId(alice, 1), null, "xyz"))),
            TextDelta(deletes = listOf(TextDeleteRange(alice, 0, 0))),
        )
        for (delta in cases) {
            val result = state.applyDelta(delta)
            assertTrue(result is TextDeltaResult.Rejected && (result.error is TextDeltaError.Invalid || result.error is TextDeltaError.CrossedOrigins), "$delta → $result")
        }
        assertEquals("abc", state.text)
    }

    @Test
    fun deltasMayReferenceTheirOwnEarlierInserts() {
        val source = BlockText.seed("ab", 0)
        val combined = source.insert(alice, 1, "xy") + source.insert(alice, 2, "Z") + source.delete(0, 1)
        val target = BlockText.seed("ab", 0)
        assertEquals(TextDeltaResult.Applied(true), target.applyDelta(combined))
        assertEquals("xZyb", target.text)
        assertEquals(TextDeltaResult.Applied(false), target.applyDelta(combined))
    }

    @Test
    fun replicaTableIsCapped() {
        val state = BlockText.seed("a", 0)
        for (i in 1 until BlockText.MAX_REPLICAS) {
            val delta = TextDelta(inserts = listOf(TextInsert(CharId(DeviceId("d$i"), 0), null, null, "x")))
            assertEquals(TextDeltaResult.Applied(true), state.applyDelta(delta))
        }
        val overflow = TextDelta(inserts = listOf(TextInsert(CharId(DeviceId("one-too-many"), 0), null, null, "x")))
        assertEquals(TextDeltaResult.Rejected(TextDeltaError.TooManyReplicas(BlockText.MAX_REPLICAS)), state.applyDelta(overflow))
    }

    // ---------------------------------------------------------------- mapping

    @Test
    fun indexOfDeletedCharacterCollapsesToItsPlace() {
        val state = BlockText.seed("hello", 0)
        val id = state.idAt(2)
        state.delete(1, 3)
        assertEquals(1, state.indexOf(id, CaretSide.Before))
        assertEquals(1, state.indexOf(id, CaretSide.After))
        assertNull(state.indexOf(CharId(alice, 5), CaretSide.Before))
        assertFalse(state.contains(CharId(alice, 5)))
        assertTrue(state.contains(id))
    }

    // ---------------------------------------------------------------- diff

    @Test
    fun diffToDeltaProducesTheNewText() {
        val alphabetWithSurrogates = listOf("a", "b", " ", "\n", "😀", "😁", "é")
        for (seed in 0 until 300) {
            val random = Random(seed)
            val old = if (seed % 2 == 0) {
                randomText(random, random.nextInt(30))
            } else {
                buildString { repeat(random.nextInt(20)) { append(alphabetWithSurrogates.random(random)) } }
            }
            val new = when (seed % 3) {
                0 -> mutate(random, old)
                1 -> buildString { repeat(random.nextInt(20)) { append(alphabetWithSurrogates.random(random)) } }
                else -> old
            }
            val state = BlockText.seed(old, 4)
            state.insert(bob, 0, "q")
            state.delete(0, 1)
            val receiver = state.copy()
            val sameDiff = state.copy()
            val delta = state.diffToDelta(new, alice)
            assertEquals(new, state.text, "seed $seed")
            assertEquals(delta, sameDiff.diffToDelta(new, alice), "diff is deterministic")
            assertTrue(receiver.applyDelta(delta) is TextDeltaResult.Applied)
            assertEquals(new, receiver.text, "seed $seed")
            if (old == new) assertTrue(delta.isEmpty)
        }
    }

    @Test
    fun diffKeepsUnchangedCharactersAndFallsBackOnHugeEdits() {
        val state = BlockText.seed("the quick brown fox", 0)
        val keptId = state.idAt(4) // 'q'
        val delta = state.diffToDelta("the quack brown fax", alice)
        assertEquals("the quack brown fax", state.text)
        assertEquals(4, state.indexOf(keptId, CaretSide.Before))
        assertEquals(2, delta.inserts.size)
        assertEquals(2, delta.deletes.sumOf { it.length })
        val random = Random(1)
        val big = BlockText.seed(randomText(random, 3000), 0)
        val replacement = randomText(random, 3000)
        big.diffToDelta(replacement, alice)
        assertEquals(replacement, big.text)
    }

    // ---------------------------------------------------------------- selective undo

    @Test
    fun undoInsertKeepsOthersEdits() {
        val mine = BlockText.seed("hello", 0)
        val theirs = BlockText.seed("hello", 0)
        val inserted = mine.insert(alice, 5, " world")
        theirs.applyDelta(inserted)
        val exclamation = theirs.insert(bob, 11, "!")
        val inside = theirs.insert(bob, 8, "_")
        mine.applyDelta(exclamation)
        mine.applyDelta(inside)
        assertEquals("hello wo_rld!", mine.text)
        val removed = ArrayList<RemovedSpan>()
        val undo = mine.undoInsert(inserted, removed)
        assertEquals("hello_!", mine.text)
        theirs.applyDelta(undo)
        assertEquals(mine.text, theirs.text)
        // Redo restores the text (new ids).
        val redo = mine.undoDelete(removed, alice)
        assertEquals("hello wo_rld!", mine.text)
        theirs.applyDelta(redo)
        assertContentEquals(TextCodec.encode(mine), TextCodec.encode(theirs))
    }

    @Test
    fun undoDeleteReinsertsAtTheSameAnchors() {
        val mine = BlockText.seed("hello", 0)
        val theirs = BlockText.seed("hello", 0)
        val removed = ArrayList<RemovedSpan>()
        val deleted = mine.delete(1, 3, removed)
        assertEquals(listOf(RemovedSpan(CharId(BlockText.SEED_REPLICA, 3), "ell")), removed)
        theirs.applyDelta(deleted)
        val typed = theirs.insert(bob, 1, "Z")
        assertEquals("hZo", theirs.text)
        mine.applyDelta(typed)
        val restore = mine.undoDelete(removed, alice)
        assertEquals("hellZo", mine.text)
        theirs.applyDelta(restore)
        assertEquals("hellZo", theirs.text)
    }
}
