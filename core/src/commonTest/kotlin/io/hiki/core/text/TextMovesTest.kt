package io.hiki.core.text

import io.hiki.core.model.BlockId
import io.hiki.core.model.DeviceId
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/** Moving characters with their ids between blocks (docs/rtc-r5.md §5, R5.4): [TextMoves] and [TextRouting]. */
class TextMovesTest {
    private val alice = DeviceId("0195a1a1-0000-7000-8000-00000000a11c")
    private val bob = DeviceId("0195b0b0-0000-7000-8000-000000000b0b")
    private val blockA = BlockId("0195aaaa-0000-7000-8000-00000000000a")
    private val blockB = BlockId("0195bbbb-0000-7000-8000-00000000000b")
    private val blockC = BlockId("0195cccc-0000-7000-8000-00000000000c")

    private fun empty() = BlockText.seed("", 1)

    private fun decodes(state: BlockText): BlockText {
        val decoded = TextCodec.decode(TextCodec.encode(state))
        return (decoded as? TextDecodeResult.Ok)?.value ?: fail("state doesn't decode: $decoded")
    }

    @Test
    fun qualifiedNamesFitWhatOlderAppsAcceptInSeen() {
        assertEquals(22, TextMoves.blockTag(blockA).length)
        val diff = TextMoves.qualified(DeviceId(alice.value + "~diff"), blockA)
        assertTrue(diff.value.length <= 64, "${diff.value.length}")
        assertEquals(DeviceId(alice.value + "~diff"), TextMoves.baseIn(diff, blockA))
        assertNull(TextMoves.baseIn(diff, blockB))
        assertEquals(alice, io.hiki.core.operations.BlockTexts.deviceOfReplica(diff))
        assertTrue(TextMoves.isBlockLocal(BlockText.SEED_REPLICA))
        assertTrue(!TextMoves.isBlockLocal(TextMoves.qualified(BlockText.SEED_REPLICA, blockA)))
    }

    @Test
    fun splitMovesTheTailWithItsIdsAndMergeRevivesItInPlace() {
        val source = BlockText.seed("hello world", 3)
        source.insert(alice, 5, ",")
        val after = source.idAt(5) // the comma
        val split = assertNotNull(TextMoves.split(source, blockA, after, empty(), blockB))
        assertEquals("hello,", split.source.text)
        assertEquals(" world", split.target.text)
        // Seed ids are qualified with their block, so they can't collide with B's own seed ids.
        assertTrue(split.target.visibleIds().all { it.replica == TextMoves.qualified(BlockText.SEED_REPLICA, blockA) })
        decodes(split.source)
        decodes(split.target)
        val merged = TextMoves.merge(split.target, blockB, split.source, blockA)
        assertTrue(merged.revived)
        assertEquals("hello, world", merged.target.text)
        assertEquals(source.allIds(), merged.target.allIds(), "the same characters in the same places")
        assertEquals("", merged.source.text)
    }

    @Test
    fun typingInTheMovedTailIsRoutedToWhereItWent() {
        val source = BlockText.seed("abcdef", 2)
        // Bob types between 'd' and 'e' on the state before Alice's Enter after 'c'.
        val bobsState = source.copy()
        val bobsDelta = bobsState.insert(bob, 4, "X")
        val split = assertNotNull(TextMoves.split(source, blockA, source.idAt(2), empty(), blockB))
        val log = TextMoveLog(split.ranges.map { TextMoveLog.Entry(blockA, it.replica, it.clock, it.length, blockB, it.toReplica, 1, 7) })
        val routed = TextRouting.route(blockA, bobsDelta, log)
        assertTrue(routed.getValue(blockA).isEmpty)
        val forB = assertNotNull(routed[blockB])
        assertEquals(1L, forB.seed)
        val target = split.target
        assertTrue(target.applyDelta(forB) is TextDeltaResult.Applied)
        assertEquals("dXef", target.text)
        // Bob's own state, moved the same way, agrees.
        val bobsMoved = assertNotNull(TextMoves.split(bobsState, blockA, bobsState.idAt(2), empty(), blockB))
        assertEquals(TextCodec.encode(bobsMoved.target).toList(), TextCodec.encode(target).toList())
    }

    @Test
    fun anInsertRightAtTheSplitPointStaysInTheFirstBlock() {
        val source = BlockText.seed("abcdef", 2)
        val bobsDelta = source.copy().insert(bob, 3, "X")
        val split = assertNotNull(TextMoves.split(source, blockA, source.idAt(2), empty(), blockB))
        val log = TextMoveLog(split.ranges.map { TextMoveLog.Entry(blockA, it.replica, it.clock, it.length, blockB, it.toReplica, 1, 7) })
        val routed = TextRouting.route(blockA, bobsDelta, log)
        assertEquals(setOf(blockA), routed.keys)
        assertTrue(split.source.applyDelta(routed.getValue(blockA)) is TextDeltaResult.Applied)
        assertEquals("abcX", split.source.text)
    }

    @Test
    fun aSecondMergeOfTheSameBlockMovesNothingVisible() {
        val first = BlockText.seed("one", 2)
        val second = BlockText.seed("two", 2)
        val merged = TextMoves.merge(second, blockB, first, blockA)
        assertEquals("onetwo", merged.target.text)
        val again = TextMoves.merge(merged.source, blockB, merged.target, blockA)
        assertEquals("onetwo", again.target.text, "no duplicate (concurrentMergeDuplicates)")
        assertTrue(!again.targetChanged && !again.sourceChanged)
    }

    /**
     * Random worlds of three blocks: typing, deletes, splits and merges in one order (the server's), plus late deltas made
     * on old states and routed. Every state decodes; no id is visible in two blocks; no block holds an id twice; every
     * character a late delta inserted is visible exactly once unless deleted.
     */
    @Test
    fun randomMovesKeepIdsUniqueAndRoutedTypingSurvives() {
        repeat(200) { seed ->
            val random = Random(seed)
            val devices = listOf(alice, bob, DeviceId("0195c0c0-0000-7000-8000-00000000c0c0"))
            val blocks = LinkedHashMap<BlockId, BlockText>()
            val deleted = HashSet<BlockId>()
            blocks[blockA] = BlockText.seed("The quick brown fox", 2)
            blocks[blockB] = BlockText.seed("jumps over", 3)
            blocks[blockC] = BlockText.seed("", 1)
            val entries = ArrayList<TextMoveLog.Entry>()
            var sequence = 0L
            var blockNumber = 0
            val clocks = HashMap<DeviceId, Long>()
            val deviceClocks = TextClocks { device, count, atLeast ->
                val next = maxOf(clocks[device] ?: 0, atLeast)
                clocks[device] = next + count
                next
            }
            val snapshots = ArrayList<Pair<BlockId, BlockText>>()
            val lateInserted = HashSet<CharId>()
            val lateDeleted = HashSet<CharId>()
            repeat(40) { step ->
                sequence++
                val live = blocks.keys.filter { it !in deleted }
                val blockId = live[random.nextInt(live.size)]
                val state = blocks.getValue(blockId)
                when (random.nextInt(6)) {
                    0, 1 -> {
                        val device = devices[random.nextInt(devices.size)]
                        state.insert(device, random.nextInt(state.length + 1), "x${step}y", deviceClocks)
                    }
                    2 -> if (state.length > 0) {
                        val start = random.nextInt(state.length)
                        state.delete(start, random.nextInt(1, minOf(4, state.length - start) + 1))
                    }
                    3 -> {
                        val ids = state.allIds()
                        val after = if (ids.isEmpty() || random.nextInt(4) == 0) null else ids[random.nextInt(ids.size)]
                        val newBlock = BlockId("0195dddd-0000-7000-8000-${(blockNumber++).toString().padStart(12, '0')}")
                        val moved = assertNotNull(TextMoves.split(state, blockId, after, empty(), newBlock))
                        blocks[blockId] = moved.source
                        blocks[newBlock] = moved.target
                        moved.ranges.forEach { entries += TextMoveLog.Entry(blockId, it.replica, it.clock, it.length, newBlock, it.toReplica, moved.target.seedVersion, sequence) }
                    }
                    4 -> if (live.size > 1) {
                        val into = live.filter { it != blockId }.let { it[random.nextInt(it.size)] }
                        val moved = TextMoves.merge(state, blockId, blocks.getValue(into), into)
                        blocks[blockId] = moved.source
                        blocks[into] = moved.target
                        deleted += blockId
                        moved.ranges.forEach { entries += TextMoveLog.Entry(blockId, it.replica, it.clock, it.length, into, it.toReplica, moved.target.seedVersion, sequence) }
                    }
                    else -> snapshots += blockId to state.copy()
                }
                // Now and then, a late delta made on an old snapshot arrives and is routed.
                if (snapshots.isNotEmpty() && random.nextInt(3) == 0) {
                    val (oldBlock, old) = snapshots.removeAt(random.nextInt(snapshots.size))
                    val device = devices[random.nextInt(devices.size)]
                    val delta = if (old.length > 0 && random.nextBoolean()) {
                        val start = random.nextInt(old.length)
                        old.delete(start, 1).also { d -> d.deletes.forEach { lateDeleted += CharId(it.replica, it.clock) } }
                    } else {
                        old.insert(device, random.nextInt(old.length + 1), "L$step", deviceClocks).also { d ->
                            d.inserts.forEach { insert -> insert.text.indices.forEach { lateInserted += CharId(insert.id.replica, insert.id.clock + it) } }
                        }
                    }
                    val routed = TextRouting.route(oldBlock, delta.copy(seed = null), TextMoveLog(entries), sourceMergedAway = oldBlock in deleted)
                    for ((target, part) in routed) {
                        if (part.isEmpty) continue
                        val targetState = blocks.getValue(target)
                        val fixed = EpochTranslation.uncrossed(part.copy(seed = null), targetState)
                        val result = targetState.applyDelta(fixed)
                        if (result !is TextDeltaResult.Applied) fail("seed $seed step $step: routed delta refused: $result")
                    }
                }
                // Invariants after every step.
                for ((id, text) in blocks) {
                    assertEquals(text.text, decodes(text).text)
                    val all = text.allIds()
                    assertEquals(all.size, all.toSet().size, "seed $seed step $step: duplicate id in $id")
                }
                // Globally unique ids (device ids, qualified ids) are visible in one block at most.
                val visible = blocks.values.flatMap { it.visibleIds() }.filter { !TextMoves.isBlockLocal(it.replica) }
                assertEquals(visible.size, visible.toSet().size, "seed $seed step $step: an id visible in two blocks")
            }
            // Every late-inserted character nobody deleted is visible exactly once.
            val everywhere = blocks.values.flatMap { it.visibleIds() }.toSet()
            val deletedAnywhere = blocks.values.flatMap { it.allIds() }.toSet() - everywhere
            for (id in lateInserted) {
                if (id !in everywhere) assertTrue(id in deletedAnywhere || id in lateDeleted, "seed $seed: late $id lost")
            }
        }
    }
}
