package io.hiki.core.text

import io.hiki.core.model.DeviceId
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * [TextDelta.coalesced] (docs/rtc-r5.md §2, "Coalescing"): a batch of typing merged into one insert per run applies
 * exactly like the batch it came from, on every replica, in every delivery order, also mixed with the uncoalesced form
 * and with duplicates and partial deliveries.
 */
class TextDeltaCoalescingTest {
    private val typist = DeviceId("0190a1b2-c3d4-7e5f-8a9b-0c1d2e3f4a5b")

    @Test
    fun typingCharacterByCharacterBecomesOneInsert() {
        val state = BlockText.seed("ab", 3)
        val clocks = DeviceTextClocks(typist, 1_000_000)
        var batch = TextDelta(state.seedVersion)
        for ((offset, character) in "hello".withIndex()) batch += state.insert(typist, 1 + offset, character.toString(), clocks)
        val merged = batch.coalesced()
        assertEquals(1, merged.inserts.size)
        assertEquals(batch.inserts.first().copy(text = "hello"), merged.inserts.single())
        assertSameResult(BlockText.seed("ab", 3), batch, merged)
        assertEquals("ahellob", state.text)
    }

    @Test
    fun backspacesBecomeOneDeleteRangeAndTypingAfterThemStaysOneRun() {
        val state = BlockText.seed("", 0)
        val clocks = DeviceTextClocks(typist, 500)
        var batch = TextDelta(state.seedVersion)
        for ((offset, character) in "words".withIndex()) batch += state.insert(typist, offset, character.toString(), clocks)
        for (i in 0 until 3) batch += state.delete(state.length - 1, 1)
        for ((offset, character) in "rld".withIndex()) batch += state.insert(typist, 2 + offset, character.toString(), clocks)
        val merged = batch.coalesced()
        assertEquals("world", state.text)
        assertEquals(1, merged.inserts.size, "the deleted characters stay left origins: one run")
        assertEquals(listOf(TextDeleteRange(typist, 502, 3)), merged.deletes)
        assertSameResult(BlockText.seed("", 0), batch, merged)
    }

    @Test
    fun surrogatePairsAndJumpsKeepSeparateRuns() {
        val state = BlockText.seed("0123456789", 1)
        val clocks = DeviceTextClocks(typist, 0)
        var batch = TextDelta(state.seedVersion)
        batch += state.insert(typist, 2, "a", clocks)
        batch += state.insert(typist, 3, "😀", clocks)
        batch += state.insert(typist, 5, "b", clocks)
        batch += state.insert(typist, 9, "c", clocks) // a jump: another place, another run
        batch += state.insert(typist, 10, "d", clocks)
        val merged = batch.coalesced()
        assertEquals(listOf("a😀b", "cd"), merged.inserts.map { it.text })
        assertSameResult(BlockText.seed("0123456789", 1), batch, merged)
    }

    @Test
    fun nothingToMergeReturnsTheSameObject() {
        val state = BlockText.seed("x", 0)
        val delta = state.insert(typist, 0, "abc")
        assertSame(delta, delta.coalesced())
        val empty = TextDelta()
        assertSame(empty, empty.coalesced())
    }

    @Test
    fun anotherRightOriginIsAnotherRun() {
        // Not made by local typing, but valid on the wire: the same left origin chain with another right origin.
        val state = BlockText.seed("xy", 0)
        val first = state.insert(typist, 1, "a").inserts.single()
        val second = TextInsert(CharId(typist, first.id.clock + 1), first.id, null, "b")
        val delta = TextDelta(0, listOf(first, second))
        assertSame(delta, delta.coalesced())
        val merged = TextDelta(0, listOf(first.copy(text = "ab")))
        val plainState = BlockText.seed("xy", 0)
        val mergedState = BlockText.seed("xy", 0)
        plainState.applyDelta(delta)
        mergedState.applyDelta(merged)
        assertEquals(plainState.text, mergedState.text)
        assertTrue(!TextCodec.encode(plainState).contentEquals(TextCodec.encode(mergedState)), "the stored origins differ")
    }

    @Test
    fun invalidInsertsStayInvalid() {
        val state = BlockText.seed("", 0)
        val empty = TextInsert(CharId(typist, 5), null, null, "")
        val after = TextInsert(CharId(typist, 5), CharId(typist, 4), null, "x")
        val delta = TextDelta(0, listOf(empty, after))
        assertSame(delta, delta.coalesced())
        assertTrue(state.applyDelta(delta) is TextDeltaResult.Rejected)
    }

    /**
     * Random typing sessions by 3 replicas in rounds (each session on the replica's own lagging state, like a batch of
     * typing between two emits), delivered to every replica in a random causal order. Three worlds get the same
     * deliveries: uncoalesced, coalesced, and mixed (either form at random, duplicates in the other form, sometimes a
     * prefix of a batch first). The uncoalesced and coalesced worlds must hold the same bytes after every step, give
     * the same apply results, and the mixed world must equal them once a round is delivered; every world converges.
     */
    @Test
    fun coalescedBatchesApplyExactlyLikeTheOriginalsInEveryOrder() {
        var insertsBefore = 0
        var insertsAfter = 0
        for (seed in 0 until SEEDS) {
            val counts = runSession(seed)
            insertsBefore += counts.first
            insertsAfter += counts.second
        }
        println("coalescing fuzz: $SEEDS seeds, inserts $insertsBefore → $insertsAfter")
        assertTrue(insertsAfter * 3 < insertsBefore, "typing should coalesce: $insertsBefore → $insertsAfter")
    }

    private class Batch(val author: Int, val plain: TextDelta, val merged: TextDelta)

    private fun runSession(seed: Int): Pair<Int, Int> {
        val random = Random(seed)
        val replicaIds = List(REPLICAS) { i -> DeviceId("0190a1b2-0000-7000-8000-00000000000$i") }.shuffled(random)
        val clocks = replicaIds.map { DeviceTextClocks(it, random.nextLong(0, 2_000_000)) }
        val initialText = randomText(random, random.nextInt(0, 30))
        val version = random.nextLong(0, 40)
        val plainWorld = List(REPLICAS) { BlockText.seed(initialText, version) }
        val mergedWorld = List(REPLICAS) { BlockText.seed(initialText, version) }
        val mixedWorld = List(REPLICAS) { BlockText.seed(initialText, version) }
        var insertsBefore = 0
        var insertsAfter = 0
        // Batches not yet delivered, per receiver; kept across rounds, so later sessions type on states that lack some
        // of them, and batches can arrive before their causes (rejected, retried later).
        val pending = List(REPLICAS) { ArrayList<Batch>() }
        val delivered = List(REPLICAS) { ArrayList<Batch>() }
        repeat(ROUNDS) { round ->
            val context = "seed $seed round $round"
            for (author in (0 until REPLICAS).filter { random.nextInt(4) != 0 }) {
                val session = plainWorld[author].copy()
                val plain = typingSession(random, session, replicaIds[author], clocks[author])
                if (plain.isEmpty) continue
                val merged = plain.coalesced()
                insertsBefore += plain.inserts.size
                insertsAfter += merged.inserts.size
                val batch = Batch(author, plain, merged)
                // The author's own state already holds its typing; the others receive it later.
                assertEquals(TextDeltaResult.Applied(true), plainWorld[author].applyDelta(plain), context)
                assertEquals(TextDeltaResult.Applied(true), mergedWorld[author].applyDelta(merged), context)
                val mixedResult = mixedWorld[author].applyDelta(if (random.nextBoolean()) plain else merged)
                assertTrue(mixedResult is TextDeltaResult.Applied, "$context: $mixedResult")
                val sessionBytes = TextCodec.encode(session)
                assertContentEquals(sessionBytes, TextCodec.encode(plainWorld[author]), context)
                assertContentEquals(sessionBytes, TextCodec.encode(mergedWorld[author]), context)
                delivered[author] += batch
                for (receiver in 0 until REPLICAS) if (receiver != author) pending[receiver] += batch
            }
            val drain = round == ROUNDS - 1 || round % 3 == 2
            for (receiver in 0 until REPLICAS) {
                val queue = pending[receiver]
                var attempts = if (drain) Int.MAX_VALUE else random.nextInt(0, queue.size + 2)
                var stuck = 0
                while (queue.isNotEmpty() && attempts-- > 0) {
                    val batch = queue.removeAt(random.nextInt(queue.size))
                    if (random.nextInt(6) == 0) {
                        // A prefix of the batch's inserts first (a partial delivery), in the mixed world only.
                        val prefix = TextDelta(batch.plain.seed, batch.plain.inserts.take(random.nextInt(0, batch.plain.inserts.size + 1)))
                        if (prefix.inserts.isNotEmpty()) mixedWorld[receiver].applyDelta(prefix)
                    }
                    val plainResult = plainWorld[receiver].applyDelta(batch.plain)
                    val mergedResult = mergedWorld[receiver].applyDelta(batch.merged)
                    // The mixed world may hold more (prefixes), so it may apply what the others still reject.
                    mixedWorld[receiver].applyDelta(if (random.nextBoolean()) batch.plain else batch.merged)
                    assertEquals(plainResult::class, mergedResult::class, context)
                    if (plainResult is TextDeltaResult.Rejected) {
                        val mergedError = (mergedResult as TextDeltaResult.Rejected).error
                        assertEquals(plainResult.error::class, mergedError::class, context)
                        assertTrue(plainResult.error is TextDeltaError.UnknownOrigin || plainResult.error is TextDeltaError.UnknownDeleteTarget, "$context: ${plainResult.error}")
                        queue += batch // its causes have not arrived yet
                        stuck++
                        check(stuck < 100_000) { "$context: undeliverable" }
                    } else {
                        assertEquals(plainResult, mergedResult, context)
                        delivered[receiver] += batch
                    }
                    assertContentEquals(TextCodec.encode(plainWorld[receiver]), TextCodec.encode(mergedWorld[receiver]), context)
                    if (delivered[receiver].isNotEmpty() && random.nextInt(5) == 0) {
                        // A duplicate, in either form.
                        val again = delivered[receiver][random.nextInt(delivered[receiver].size)]
                        val duplicate = if (random.nextBoolean()) again.plain else again.merged
                        assertEquals(TextDeltaResult.Applied(false), plainWorld[receiver].applyDelta(duplicate), context)
                        assertEquals(TextDeltaResult.Applied(false), mergedWorld[receiver].applyDelta(duplicate), context)
                        mixedWorld[receiver].applyDelta(duplicate)
                    }
                }
            }
            if (drain) {
                val converged = TextCodec.encode(plainWorld[0])
                for (world in listOf(plainWorld, mergedWorld, mixedWorld)) {
                    for (state in world) assertContentEquals(converged, TextCodec.encode(state), "$context: converged")
                }
            }
        }
        return insertsBefore to insertsAfter
    }

    /**
     * One replica's typing between two emits, on [state] (which it edits), as the editor batches it: one delta per
     * keystroke, concatenated. Mostly typing at the caret, with backspaces, forward deletes, caret jumps and arrows,
     * pastes, selection deletes and replacements, word deletes; emoji (surrogate pairs) and accented letters.
     */
    private fun typingSession(random: Random, state: BlockText, replica: DeviceId, clocks: TextClocks): TextDelta {
        var batch = TextDelta(state.seedVersion)
        var caret = randomBoundary(random, state.text)
        repeat(random.nextInt(1, 70)) {
            val text = state.text
            when (random.nextInt(100)) {
                in 0 until 55 -> {
                    batch += state.insert(replica, caret, ('a' + random.nextInt(26)).toString().let { if (random.nextInt(8) == 0) " " else it }, clocks)
                    caret++
                }
                in 55 until 61 -> {
                    val emoji = EMOJI[random.nextInt(EMOJI.size)]
                    batch += state.insert(replica, caret, emoji, clocks)
                    caret += emoji.length
                }
                in 61 until 64 -> {
                    batch += state.insert(replica, caret, "é", clocks)
                    caret++
                }
                in 64 until 76 -> if (caret > 0) {
                    val start = previousBoundary(text, caret)
                    batch += state.delete(start, caret - start)
                    caret = start
                }
                in 76 until 80 -> if (caret < text.length) {
                    batch += state.delete(caret, nextBoundary(text, caret) - caret)
                }
                in 80 until 87 -> caret = randomBoundary(random, text)
                in 87 until 90 -> caret = if (random.nextBoolean()) previousBoundary(text, caret) else nextBoundary(text, caret)
                in 90 until 94 -> {
                    val pasted = randomText(random, random.nextInt(2, 12))
                    batch += state.insert(replica, caret, pasted, clocks)
                    caret += pasted.length
                }
                in 94 until 97 -> if (text.isNotEmpty()) {
                    val first = randomBoundary(random, text)
                    val second = randomBoundary(random, text)
                    val start = minOf(first, second)
                    val end = maxOf(first, second)
                    if (end > start) batch += state.delete(start, end - start)
                    caret = start
                    if (random.nextBoolean()) {
                        batch += state.insert(replica, caret, "x", clocks)
                        caret++
                    }
                }
                else -> {
                    var start = caret
                    repeat(random.nextInt(1, 7)) { if (start > 0) start = previousBoundary(text, start) }
                    if (start < caret) batch += state.delete(start, caret - start)
                    caret = start
                }
            }
        }
        return batch
    }

    private fun assertSameResult(initial: BlockText, plain: TextDelta, merged: TextDelta) {
        val other = initial.copy()
        assertEquals(initial.applyDelta(plain), other.applyDelta(merged))
        assertContentEquals(TextCodec.encode(initial), TextCodec.encode(other))
    }

    private fun randomText(random: Random, length: Int): String = buildString {
        while (this.length < length) {
            if (random.nextInt(10) == 0) append(EMOJI[random.nextInt(EMOJI.size)]) else append('a' + random.nextInt(26))
        }
    }

    private fun isBoundary(text: String, index: Int): Boolean =
        index <= 0 || index >= text.length || !(text[index].isLowSurrogate() && text[index - 1].isHighSurrogate())

    private fun randomBoundary(random: Random, text: String): Int {
        var index = random.nextInt(text.length + 1)
        while (!isBoundary(text, index)) index--
        return index
    }

    private fun previousBoundary(text: String, index: Int): Int {
        var previous = maxOf(0, index - 1)
        while (!isBoundary(text, previous)) previous--
        return previous
    }

    private fun nextBoundary(text: String, index: Int): Int {
        var next = minOf(text.length, index + 1)
        while (!isBoundary(text, next)) next++
        return next
    }

    private companion object {
        const val SEEDS = 200
        const val REPLICAS = 3
        const val ROUNDS = 6
        val EMOJI = listOf("😀", "👍", "🎉", "🤔")
    }
}
