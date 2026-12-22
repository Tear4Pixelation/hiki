package io.hiki.core.text

import io.hiki.core.model.DeviceId
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/** Convergence fuzz (docs/rtc.md §8): N replicas, random edits, causal delivery in random order with duplicates. */
class BlockTextConvergenceTest {
    private class Replica(val device: DeviceId, val state: BlockText) {
        val known = HashSet<Int>()
    }

    private class Sent(val delta: TextDelta, val dependencies: Set<Int>)

    @Test
    fun replicasConvergeUnderRandomCausalDelivery() {
        for (seed in 0 until SEEDS) {
            try {
                runScenario(seed)
            } catch (error: AssertionError) {
                fail("seed $seed: ${error.message}")
            }
        }
    }

    private fun runScenario(seed: Int) {
        val random = Random(seed)
        val replicaCount = 2 + random.nextInt(4)
        val initialText = randomText(random, random.nextInt(0, 12))
        val textVersion = random.nextLong(0, 50)
        val replicas = List(replicaCount) { i ->
            // Names in random order so tie-breaks by replica id don't line up with creation order.
            Replica(DeviceId("device-${random.nextInt(1000)}-$i"), BlockText.seed(initialText, textVersion))
        }
        val sent = ArrayList<Sent>()
        val steps = 20 + random.nextInt(60)
        repeat(steps) {
            if (random.nextInt(3) == 0) {
                deliverOne(random, replicas, sent, allowDuplicate = true)
            } else {
                val author = replicas[random.nextInt(replicaCount)]
                val delta = randomLocalEdit(random, author)
                if (!delta.isEmpty) {
                    val dependencies = author.known.toSet()
                    sent.add(Sent(delta, dependencies))
                    author.known.add(sent.size - 1)
                }
            }
        }
        // Drain: every replica receives everything, in random causal order.
        while (replicas.any { it.known.size < sent.size }) deliverOne(random, replicas, sent, allowDuplicate = false)
        val expectedText = replicas[0].state.text
        val expectedBytes = TextCodec.encode(replicas[0].state)
        for (replica in replicas) {
            assertEquals(expectedText, replica.state.text, "text of ${replica.device}")
            assertEquals(expectedText.length, replica.state.length)
            assertContentEquals(expectedBytes, TextCodec.encode(replica.state), "encoding of ${replica.device}")
        }
        // A fresh replica receiving everything in plain send order agrees too.
        val fresh = BlockText.seed(initialText, textVersion)
        for (message in sent) assertTrue(fresh.applyDelta(message.delta) is TextDeltaResult.Applied)
        assertContentEquals(expectedBytes, TextCodec.encode(fresh))
    }

    private fun deliverOne(random: Random, replicas: List<Replica>, sent: List<Sent>, allowDuplicate: Boolean) {
        val receiver = replicas[random.nextInt(replicas.size)]
        if (allowDuplicate && receiver.known.isNotEmpty() && random.nextInt(4) == 0) {
            val duplicate = receiver.known.random(random)
            val result = receiver.state.applyDelta(sent[duplicate].delta)
            assertEquals(TextDeltaResult.Applied(changed = false), result, "duplicate delivery")
            return
        }
        val deliverable = sent.indices.filter { it !in receiver.known && receiver.known.containsAll(sent[it].dependencies) }
        if (deliverable.isEmpty()) return
        val chosen = deliverable.random(random)
        val result = receiver.state.applyDelta(sent[chosen].delta)
        assertTrue(result is TextDeltaResult.Applied, "delivery rejected: $result")
        receiver.known.add(chosen)
    }

    private fun randomLocalEdit(random: Random, author: Replica): TextDelta {
        val state = author.state
        return when (random.nextInt(10)) {
            in 0..4 -> state.insert(author.device, random.nextInt(state.length + 1), randomText(random, 1 + random.nextInt(4)))
            in 5..7 -> {
                if (state.length == 0) return TextDelta()
                val index = random.nextInt(state.length)
                state.delete(index, 1 + random.nextInt(minOf(4, state.length - index)))
            }
            8 -> state.diffToDelta(mutate(random, state.text), author.device)
            else -> {
                // Undo of an own insert made just now.
                val inserted = state.insert(author.device, random.nextInt(state.length + 1), randomText(random, 3))
                inserted + state.undoInsert(inserted)
            }
        }
    }

    companion object {
        const val SEEDS: Int = 200

        fun randomText(random: Random, length: Int): String =
            buildString { repeat(length) { append(ALPHABET[random.nextInt(ALPHABET.length)]) } }

        /** A few random edits of [text]. */
        fun mutate(random: Random, text: String): String {
            val builder = StringBuilder(text)
            repeat(1 + random.nextInt(3)) {
                if (builder.isNotEmpty() && random.nextBoolean()) {
                    val start = random.nextInt(builder.length)
                    builder.deleteRange(start, minOf(builder.length, start + 1 + random.nextInt(3)))
                } else {
                    builder.insert(random.nextInt(builder.length + 1), randomText(random, 1 + random.nextInt(3)))
                }
            }
            return builder.toString()
        }

        private const val ALPHABET = "abcde xyz\n"
    }
}
