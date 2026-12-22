package io.hiki.core.operations

import io.hiki.core.model.Block
import io.hiki.core.model.DeviceId
import io.hiki.core.operations.OperationFixtures.Companion.RECEIVED_AT
import io.hiki.core.operations.OperationFixtures.Companion.block
import io.hiki.core.operations.OperationFixtures.Companion.page
import io.hiki.core.operations.OperationFixtures.Companion.uuid
import io.hiki.core.text.BlockText
import io.hiki.core.text.CharId
import io.hiki.core.text.Surrogates
import io.hiki.core.text.TextDeleteRange
import io.hiki.core.text.TextDelta
import io.hiki.core.text.TextDeltaResult
import io.hiki.core.text.TextInsert
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * docs/rtc.md §2.3, "Surrogates": the server never stores a lone surrogate (its SQLite would keep `?`). Apply rejects a
 * write that would leave one; code-point edits merged in any order never do.
 */
class SurrogateApplyTest {
    private val devices = (0 until 3).map { DeviceId(uuid(0xA0L + it)) }
    private val fixtures = devices.associateWith { OperationFixtures(it) }
    private val pageOne = page(OperationFixtures().pageId())
    private val emptyBlock = block(OperationFixtures().blockId(), pageOne.id, text = "").copy(textVersion = 1)

    private suspend fun InMemoryStateView.applyAs(device: DeviceId, change: Change, sequence: Long): ApplyResult {
        val result = applyOperation(this, fixtures.getValue(device).operation(change), ApplyContext.confirmed(sequence, RECEIVED_AT))
        if (result is ApplyResult.Applied) write(result.rowWrites)
        return result
    }

    private suspend fun InMemoryStateView.text(): String = block(emptyBlock.id)!!.text

    private suspend fun InMemoryStateView.state(): BlockText = BlockTexts.stateOf(block(emptyBlock.id)!!)!!

    @Test
    fun anInsertBetweenTheHalvesOfAnEmojiIsRejected() = runTest {
        val server = InMemoryStateView(listOf(pageOne), listOf(emptyBlock.copy(text = "a😀b")))
        val state = server.state()
        val high = state.idAt(1)
        val low = state.idAt(2)
        val split = TextDelta(state.seedVersion, inserts = listOf(TextInsert(CharId(devices[0], 0), high, low, "x")))
        val rejected = assertIs<ApplyResult.Rejected>(server.applyAs(devices[0], Change.BlockTextDelta(emptyBlock.id, split), 1))
        assertEquals(RejectionReason.Malformed, rejected.reason)
        assertEquals("a😀b", server.text(), "nothing changed")
    }

    @Test
    fun deletingHalfAnEmojiIsRejected() = runTest {
        val server = InMemoryStateView(listOf(pageOne), listOf(emptyBlock.copy(text = "a😀b")))
        val high = server.state().idAt(1)
        val half = TextDelta(server.state().seedVersion, deletes = listOf(TextDeleteRange(high.replica, high.clock, 1)))
        assertIs<ApplyResult.Rejected>(server.applyAs(devices[0], Change.BlockTextDelta(emptyBlock.id, half), 1))
        assertEquals("a😀b", server.text())
    }

    @Test
    fun aLoneSurrogateInAFullTextOrNewBlockIsRejected() = runTest {
        val server = InMemoryStateView(listOf(pageOne), listOf(emptyBlock.copy(text = "a😀b")))
        assertIs<ApplyResult.Rejected>(server.applyAs(devices[0], Change.BlockEditText(emptyBlock.id, "a\uD83D", 1), 1))
        val created = Change.BlockCreate(OperationFixtures().blockId(), pageOne.id, OperationFixtures.position("a1"), "x\uDE00")
        assertIs<ApplyResult.Rejected>(server.applyAs(devices[0], created, 2))
        assertIs<ApplyResult.Rejected>(server.applyAs(devices[0], Change.PageRename(pageOne.id, "\uD83D title"), 3))
        assertIs<ApplyResult.Applied>(server.applyAs(devices[0], Change.BlockEditText(emptyBlock.id, "a😀b😃", 1), 4), "whole pairs are fine")
    }

    @Test
    fun aCodeUnitHunkThatCompletesAPairIsAccepted() = runTest {
        // "😀" → "😃" as a code-unit change list reports it: the low half replaced, the high half kept.
        val server = InMemoryStateView(listOf(pageOne), listOf(emptyBlock.copy(text = "a😀b")))
        val state = server.state()
        val delta = state.delete(2, 1) + state.insert(devices[1], 2, "\uDE03")
        assertIs<ApplyResult.Applied>(server.applyAs(devices[1], Change.BlockTextDelta(emptyBlock.id, delta), 1))
        assertEquals("a😃b", server.text())
    }

    @Test
    fun aBlockThatAlreadyHoldsALoneSurrogateStaysWritable() = runTest {
        val server = InMemoryStateView(listOf(pageOne), listOf(emptyBlock.copy(text = "old \uD83D data")))
        val delta = server.state().insert(devices[0], 0, "still ")
        assertIs<ApplyResult.Applied>(server.applyAs(devices[0], Change.BlockTextDelta(emptyBlock.id, delta), 1))
        assertIs<ApplyResult.Applied>(server.applyAs(devices[0], Change.BlockEditText(emptyBlock.id, "fixed", 2), 2))
    }

    /** One device's copy of the block: the server's state plus its own deltas not pushed yet (as a rebase keeps them). */
    private class Replica(val device: DeviceId, var local: BlockText) {
        val outbox = ArrayList<TextDelta>()
    }

    private val pieces = listOf("a", "bc", " ", "😀", "👍🏽", "é", "🇩🇪", "你好", "x😃y", "\n", "👨‍👩‍👧", "ü", "🙂🙂")

    /** A random index of [text] that is not inside a surrogate pair. */
    private fun codePointIndex(random: Random, text: String): Int {
        var index = random.nextInt(text.length + 1)
        if (Surrogates.splitsPair(text, index)) index--
        return index
    }

    /** Emoji-heavy fuzz: three devices edit whole code points, push and pull in random order; adversarial deltas in between. */
    @Test
    fun codePointEditsMergedInAnyOrderNeverSplitAPairAndBadDeltasAreRejected() = runTest {
        var adversarialRejected = 0
        for (seed in 1..60) {
            val random = Random(seed)
            val server = InMemoryStateView(listOf(pageOne), listOf(emptyBlock))
            var sequence = 1L
            val replicas = devices.map { Replica(it, server.state()) }

            suspend fun push(replica: Replica) {
                for (delta in replica.outbox) {
                    val result = server.applyAs(replica.device, Change.BlockTextDelta(emptyBlock.id, delta), sequence++)
                    if (result !is ApplyResult.Applied) fail("seed $seed: a code-point edit was rejected: $result")
                }
                replica.outbox.clear()
                assertEquals(0, Surrogates.unpairedCount(server.text()), "seed $seed: the server holds a lone surrogate")
            }

            suspend fun pull(replica: Replica) {
                val fresh = server.state()
                for (delta in replica.outbox) assertIs<TextDeltaResult.Applied>(fresh.applyDelta(delta), "seed $seed: rebase")
                replica.local = fresh
                assertEquals(0, Surrogates.unpairedCount(fresh.text), "seed $seed: a replica holds a lone surrogate")
            }

            repeat(250) {
                val replica = replicas[random.nextInt(replicas.size)]
                val roll = random.nextInt(100)
                val local = replica.local
                when {
                    roll < 55 -> {
                        val text = local.text
                        if (text.isNotEmpty() && random.nextInt(3) == 0) {
                            val start = codePointIndex(random, text)
                            var end = (start + 1 + random.nextInt(4)).coerceAtMost(text.length)
                            if (Surrogates.splitsPair(text, end)) end++
                            if (end > start) replica.outbox += local.delete(start, end - start)
                        } else {
                            replica.outbox += local.insert(replica.device, codePointIndex(random, text), pieces[random.nextInt(pieces.size)])
                        }
                    }
                    roll < 75 -> push(replica)
                    roll < 93 -> pull(replica)
                    else -> {
                        // A buggy client: an insert between the halves of a pair, or a delete of one half.
                        val state = server.state()
                        val text = state.text
                        val pairAt = (0 until text.length - 1).filter { text[it].isHighSurrogate() && text[it + 1].isLowSurrogate() }
                        if (pairAt.isEmpty()) return@repeat
                        val index = pairAt[random.nextInt(pairAt.size)]
                        val half = if (random.nextBoolean()) state.idAt(index) else state.idAt(index + 1)
                        val bad = if (random.nextBoolean()) {
                            TextDelta(state.seedVersion, inserts = listOf(TextInsert(CharId(replica.device, state.nextClockOf(replica.device) + 1_000_000), state.idAt(index), state.idAt(index + 1), "!")))
                        } else {
                            TextDelta(state.seedVersion, deletes = listOf(TextDeleteRange(half.replica, half.clock, 1)))
                        }
                        val before: Block = server.block(emptyBlock.id)!!
                        assertIs<ApplyResult.Rejected>(server.applyAs(replica.device, Change.BlockTextDelta(emptyBlock.id, bad), sequence++), "seed $seed")
                        assertEquals(before, server.block(emptyBlock.id), "seed $seed: a rejected delta changed the block")
                        adversarialRejected++
                    }
                }
            }
            for (replica in replicas) push(replica)
            for (replica in replicas) pull(replica)
            val texts = replicas.map { it.local.text }.toSet()
            assertEquals(setOf(server.text()), texts, "seed $seed: converged")
        }
        assertTrue(adversarialRejected > 50, "the adversarial bucket ran ($adversarialRejected)")
    }
}
