package io.hiki.core.text

import io.hiki.core.model.DeviceId
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * docs/rtc-r5.md §3.4, §9 "Core: reset": an offline device's deltas made on an older epoch are translated onto the
 * current one. Random states, a stale device that keeps typing, other people typing before and after one or two resets.
 */
class EpochTranslationTest {
    private val offline = DeviceId("device-offline")
    private val others = List(3) { DeviceId("device-other-$it") }

    @Test
    fun staleDeltasTranslateAcrossResetsAndConverge() {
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
        val clocks = (others + offline).associateWith { DeviceTextClocks(it) }
        var server = BlockText.seed(randomText(random, random.nextInt(0, 30)), random.nextLong(1, 40))
        // Some history before the device goes offline.
        repeat(random.nextInt(0, 15)) { otherEdit(random, server, clocks) }
        val device = server.copy()
        val firstSeed = server.seedVersion
        val deviceDeltas = ArrayList<TextDelta>()
        // The device types offline while the others keep editing the server (in half the runs only typing, no deletes).
        val othersDelete = random.nextBoolean()
        repeat(random.nextInt(1, 12)) {
            deviceEdit(random, device, clocks)?.let(deviceDeltas::add)
            if (random.nextBoolean()) otherEdit(random, server, clocks, allowDeletes = othersDelete)
        }
        // Sometimes the first delta reached the server before the reset (the push of a cycle that failed half-way).
        val delivered = if (deviceDeltas.isNotEmpty() && random.nextInt(4) == 0) 1 else 0
        for (i in 0 until delivered) assertIs<TextDeltaResult.Applied>(server.applyDelta(deviceDeltas[i]))
        val deviceSeen = device.seenRanges()
        // One or two resets, with typing by the others in between and after.
        val chain = ArrayList<TextEpoch>()
        val resetCount = 1 + random.nextInt(2)
        val afterResets = ArrayList<TextDelta>()
        var reseedVersion = server.seedVersion + 1 + random.nextLong(0, 5)
        repeat(resetCount) { resetIndex ->
            chain += TextEpoch(server.copy(), reseedVersion)
            server = BlockText.seed(server.text, reseedVersion)
            repeat(random.nextInt(0, 8)) { otherEdit(random, server, clocks, allowDeletes = othersDelete || resetIndex == resetCount - 1)?.let { if (resetIndex == resetCount - 1) afterResets += it } }
            reseedVersion += 1 + random.nextLong(0, 5)
        }
        // Everything typed after the last reset by the others, as a separate replica would receive it.
        val atLastReset = BlockText.seed(chain.last().oldState.text, chain.last().reseedVersion)

        // As the server does it: translated through the chain, then uncrossed against the state it lands on.
        val translated = ArrayList<TextDelta>()
        for (stale in deviceDeltas.drop(delivered)) {
            assertEquals(firstSeed, stale.seed)
            val result = EpochTranslation.translate(stale, chain, server.seedVersion)
            val delta = EpochTranslation.uncrossed(assertIs<EpochTranslationResult.Translated>(result).delta, server)
            assertEquals(server.seedVersion, delta.seed)
            val applied = server.applyDelta(delta)
            assertIs<TextDeltaResult.Applied>(applied, "translated delta rejected: $applied")
            translated += delta
            // The state stays one every decoder accepts (a crossed insert would not).
            assertIs<TextDecodeResult.Ok<BlockText>>(TextCodec.decode(TextCodec.encode(server)), "state after $delta")
        }

        // Every character the device typed and didn't delete itself, never seen by anyone else, is visible.
        val undelivered = deviceDeltas.drop(delivered)
        for (insert in undelivered.flatMap { it.inserts }) {
            for (offset in insert.text.indices) {
                val id = CharId(insert.id.replica, insert.id.clock + offset)
                if (device.indexOf(id, CaretSide.Before) == null) continue
                val deletedByDevice = device.visibleIds().none { it == id }
                if (deletedByDevice) continue
                assertTrue(server.visibleIds().contains(id), "typed character $id lost")
            }
        }
        // Their order among themselves is the device's, unless the others deleted text the device typed around: two of
        // its pieces whose neighbours all became tombstones then share one gap, ordered there by the CRDT's tie-break
        // (docs/rtc-r5.md §3.4, "What the user sees").
        if (!othersDelete) {
            val ownOnDevice = device.visibleIds().filter { it.replica == offline && undelivered.any { delta -> delta.inserts.any { insert -> insert.id.replica == it.replica && it.clock >= insert.id.clock && it.clock < insert.id.clock + insert.text.length } } }
            val ownOnServer = server.visibleIds().filter { it in ownOnDevice.toSet() }
            assertEquals(ownOnDevice, ownOnServer, "the device's characters changed order")
        }
        checkIdempotenceConvergenceAndSeen(random, deviceDeltas, delivered, chain, server, afterResets, atLastReset, translated, deviceSeen, device)
    }

    private fun checkIdempotenceConvergenceAndSeen(
        random: Random,
        deviceDeltas: List<TextDelta>,
        delivered: Int,
        chain: List<TextEpoch>,
        server: BlockText,
        afterResets: List<TextDelta>,
        atLastReset: BlockText,
        translated: List<TextDelta>,
        deviceSeen: List<TextSeenRanges>,
        device: BlockText,
    ) {
        // Idempotent: translating and applying again changes nothing.
        for (delta in deviceDeltas.drop(delivered)) {
            val again = assertIs<EpochTranslationResult.Translated>(EpochTranslation.translate(delta, chain, server.seedVersion)).delta
            assertEquals(TextDeltaResult.Applied(changed = false), server.applyDelta(again))
        }

        // Convergence: a replica that got the others' typing and the translated deltas interleaved in any order.
        val replica = atLastReset.copy()
        val queues = listOf(ArrayDeque(afterResets), ArrayDeque(translated))
        while (queues.any { it.isNotEmpty() }) {
            val queue = queues.filter { it.isNotEmpty() }.random(random)
            assertIs<TextDeltaResult.Applied>(replica.applyDelta(queue.removeFirst()))
        }
        assertEquals(server.text, replica.text)
        assertContentEquals(TextCodec.encode(server), TextCodec.encode(replica))

        // `seen` of a delete made by the device: everything it had seen that was visible at a reset is seen after it.
        val translatedSeen = EpochTranslation.translateSeen(deviceSeen, chain)
        val seedRanges = translatedSeen.filter { it.replica == BlockText.SEED_REPLICA }
        val covered = TextSeenRanges(BlockText.SEED_REPLICA, mergeRanges(seedRanges.flatMap { it.ranges }))
        val firstEpoch = chain.first()
        val visibleAtFirstReset = firstEpoch.oldState.visibleIds()
        val deviceIds = device.seenRanges().associateBy { it.replica }
        for ((index, id) in visibleAtFirstReset.withIndex()) {
            val sawIt = deviceIds[id.replica]?.covers(id.clock) == true
            if (sawIt) assertTrue(covered.covers(firstEpoch.seedIdAt(index).clock), "seen character $id not carried over")
        }
        // A delete right after the reset, by a device that saw everything, copies nothing.
        val fresh = BlockText.seed(firstEpoch.oldState.text, firstEpoch.reseedVersion)
        val sawAll = EpochTranslation.translateSeen(firstEpoch.oldState.seenRanges(), listOf(firstEpoch))
        assertEquals("", fresh.unseenText(sawAll) { false })
    }

    @Test
    fun aMissingArchiveIsReported() {
        val old = BlockText.seed("hello", 3)
        val delta = old.insert(offline, 5, "!")
        assertEquals(EpochTranslationResult.NoArchive, EpochTranslation.translate(delta, emptyList(), 9))
        val wrongEpoch = TextEpoch(BlockText.seed("hello", 4), 9)
        assertEquals(EpochTranslationResult.NoArchive, EpochTranslation.translate(delta, listOf(wrongEpoch), 9))
    }

    @Test
    fun originsOnTombstonesMoveToTheNearestVisibleCharacter() {
        val old = BlockText.seed("abcdef", 2)
        val device = old.copy()
        old.delete(2, 2) // "abef": c and d are tombstones at the reset
        val typed = device.insert(offline, 3, "X") // between c and d on the device
        val epoch = TextEpoch(old, 5)
        val current = BlockText.seed(old.text, 5)
        val translated = assertIs<EpochTranslationResult.Translated>(EpochTranslation.translate(typed, listOf(epoch), 5)).delta
        assertIs<TextDeltaResult.Applied>(current.applyDelta(translated))
        assertEquals("abXef", current.text)
    }

    @Test
    fun deletesOfVisibleCharactersFollowAndDeletedOnesAreDropped() {
        val old = BlockText.seed("abcdef", 2)
        val device = old.copy()
        old.delete(0, 1) // a deleted at the server before the reset
        val removed = device.delete(0, 3) // the device deletes a, b, c
        val current = BlockText.seed(old.text, 7)
        val translated = assertIs<EpochTranslationResult.Translated>(EpochTranslation.translate(removed, listOf(TextEpoch(old, 7)), 7)).delta
        assertIs<TextDeltaResult.Applied>(current.applyDelta(translated))
        assertEquals("def", current.text)
    }

    private fun otherEdit(random: Random, state: BlockText, clocks: Map<DeviceId, DeviceTextClocks>, allowDeletes: Boolean = true): TextDelta? {
        val author = others.random(random)
        return randomEdit(random, state, author, clocks.getValue(author), allowDeletes)
    }

    private fun deviceEdit(random: Random, state: BlockText, clocks: Map<DeviceId, DeviceTextClocks>): TextDelta? =
        randomEdit(random, state, offline, clocks.getValue(offline))

    private fun randomEdit(random: Random, state: BlockText, author: DeviceId, clocks: TextClocks, allowDeletes: Boolean = true): TextDelta? {
        val delta = if (allowDeletes && state.length > 0 && random.nextInt(3) == 0) {
            val index = random.nextInt(state.length)
            state.delete(index, 1 + random.nextInt(minOf(4, state.length - index)))
        } else {
            state.insert(author, random.nextInt(state.length + 1), randomText(random, 1 + random.nextInt(5)), clocks)
        }
        return delta.takeIf { !it.isEmpty }
    }

    private fun randomText(random: Random, length: Int): String = buildString { repeat(length) { append('a' + random.nextInt(26)) } }

    private companion object {
        const val SEEDS = 200
    }
}
