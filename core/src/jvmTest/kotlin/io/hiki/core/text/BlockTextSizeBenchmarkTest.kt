package io.hiki.core.text

import io.hiki.core.model.BlockId
import io.hiki.core.model.DeviceId
import io.hiki.core.operations.Change
import io.hiki.core.operations.HikiJson
import io.hiki.core.operations.BlockTexts
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue

/**
 * R5.0's measurement (docs/rtc-r5.md §2, §8): CRDT state sizes with the real codec ([TextCodec.encode]) for the
 * scenarios §2 first modelled, and the size of a batched `block.textDelta` operation before and after coalescing.
 * Prints the tables §2 quotes; asserts only coarse bounds, so it stays a test of the measurement, not of the numbers.
 *
 * One "edit" is a change at a new spot by a random person: typing a word, deleting a few characters, or replacing a
 * word (continuous typing at one spot stays one run and costs almost nothing). Clocks are realistic: device counters
 * around 10⁶ ([DeviceTextClocks]), seed clocks around 2³⁷ (text version 32).
 */
class BlockTextSizeBenchmarkTest {
    private class Scenario(val state: BlockText, val people: List<DeviceId>, val clocks: List<DeviceTextClocks>)

    private fun scenario(random: Random, text: String, peopleCount: Int): Scenario {
        val people = List(peopleCount) { DeviceId(uuidLike(random)) }
        return Scenario(BlockText.seed(text, SEED_VERSION), people, people.map { DeviceTextClocks(it, 1_000_000L + random.nextLong(0, 500_000)) })
    }

    private fun stateBytes(state: BlockText): Int = TextCodec.encode(state).size

    /** One edit at a random spot of a paragraph-like block, keeping its length near [targetLength]. */
    private fun proseEdit(random: Random, scenario: Scenario, targetLength: Int) {
        val state = scenario.state
        val person = random.nextInt(scenario.people.size)
        val replica = scenario.people[person]
        val clocks = scenario.clocks[person]
        val length = state.length
        val kind = when {
            length < targetLength * 0.95 -> 0
            length > targetLength * 1.05 -> 1
            else -> random.nextInt(3)
        }
        val spot = if (length == 0) 0 else random.nextInt(length + 1)
        when (kind) {
            0 -> state.insert(replica, spot, word(random) + " ", clocks)
            1 -> if (length > 0) state.delete(minOf(spot, length - 1), minOf(random.nextInt(1, 6), length - minOf(spot, length - 1)))
            else -> {
                val start = minOf(spot, maxOf(0, length - 8))
                val removed = minOf(random.nextInt(3, 9), length - start)
                if (removed > 0) state.delete(start, removed)
                state.insert(replica, start, word(random), clocks)
            }
        }
    }

    private class Growth(val editsToHardLimit: Int?, val bytesAt1000: Int, val runsAt1000: Int, val textAt1000: Int)

    /** Edits until the hard limit (4 × text + 64 KB, [BlockTexts.maxStateBytes]), checked every [checkEvery] edits. */
    private fun grow(scenario: Scenario, maxEdits: Int, checkEvery: Int, edit: () -> Unit): Growth {
        var at1000: Triple<Int, Int, Int>? = null
        for (edits in 1..maxEdits) {
            edit()
            if (edits == 1000) at1000 = Triple(stateBytes(scenario.state), scenario.state.runCount, scenario.state.length)
            if (edits % checkEvery == 0 && stateBytes(scenario.state) > BlockTexts.maxStateBytes(scenario.state.length)) {
                val reached = at1000 ?: Triple(stateBytes(scenario.state), scenario.state.runCount, scenario.state.length)
                return Growth(edits, reached.first, reached.second, reached.third)
            }
        }
        val reached = at1000!!
        return Growth(null, reached.first, reached.second, reached.third)
    }

    @Test
    fun stateSizesOfTheSection2Scenarios() {
        val random = Random(2026_11_28)
        val rows = ArrayList<String>()
        fun row(name: String, growth: Growth) {
            val limit = growth.editsToHardLimit?.let { "%,d edits".format(it) } ?: "not within the run"
            rows += "| $name | $limit | ${kb(growth.bytesAt1000)}, ${growth.runsAt1000} runs (${growth.textAt1000} chars) |"
        }
        for (people in listOf(1, 5)) {
            val paragraph = scenario(random, prose(random, 600), people)
            row("Paragraph, 600 chars, $people ${if (people == 1) "person" else "people"}", grow(paragraph, 20_000, 25) { proseEdit(random, paragraph, 600) })
        }
        val long = scenario(random, prose(random, 5_000), 3)
        row("Long block, 5,000 chars, 3 people", grow(long, 20_000, 25) { proseEdit(random, long, 5_000) })
        val table = scenario(random, tableText(random, 4_000), 4)
        row("Table block, 4,000 chars, cell edits, 4 people", grow(table, 20_000, 25) { cellEdit(random, table) })
        val log = scenario(random, logText(random, 3_000), 2)
        row("Rolling log, 3,000 chars, append + trim oldest", grow(log, 40_000, 100) { logEdit(random, log, 3_000) })
        println("| Block, edits by | Hard limit reached after | At 1,000 edits |\n|---|---|---|\n" + rows.joinToString("\n"))

        // Where the bytes go: a 1,700-character block, 3 people.
        val breakdown = scenario(random, prose(random, 1_700), 3)
        val lines = ArrayList<String>()
        var edits = 0
        for (checkpoint in listOf(200, 1_000, 2_000)) {
            while (edits < checkpoint) {
                proseEdit(random, breakdown, 1_700)
                edits++
            }
            val state = breakdown.state
            val encoded = TextCodec.encode(state)
            assertContentEquals(encoded, TextCodec.encode(TextCodec.decode(encoded).valueOrNull()!!))
            val liveRuns = state.runs.count { it.content != null }
            val tombstoneRuns = state.runs.size - liveRuns
            val tombstoneChars = state.runs.filter { it.content == null }.sumOf { it.length }
            val seedBytes = TextCodec.encode(BlockText.seed(state.text, SEED_VERSION)).size
            lines += "| ${"%,d".format(checkpoint)} | $liveRuns | $tombstoneRuns ($tombstoneChars chars) | ${kb(encoded.size)} | ${kb(seedBytes)} | ${kb(TextCodec.encodeBase64(state).length)} |"
        }
        println("| Edits | Live runs | Tombstone runs | State | Seed of the same text | Feed row (base64) |\n|---|---|---|---|---|---|\n" + lines.joinToString("\n"))
        assertTrue(stateBytes(breakdown.state) > 0)
    }

    /**
     * A typical batch of typing, as the editor emits it (one insert per keystroke, concatenated): a 48-keystroke
     * sentence typed into the middle of a 600-character paragraph, with two typos fixed by Backspace. The
     * `block.textDelta` change's JSON (the operation log's payload) before and after [TextDelta.coalesced].
     */
    @Test
    fun typingOperationSizeBeforeAndAfterCoalescing() {
        val random = Random(7)
        val device = DeviceId(uuidLike(random))
        val clocks = DeviceTextClocks(device, 1_234_567)
        val state = BlockText.seed(prose(random, 600), SEED_VERSION)
        val blockId = BlockId(uuidLike(random))
        val reference = state.copy()
        var batch = TextDelta(state.seedVersion)
        var caret = 300
        val typed = "The quick brown fox jumpd" // a typo: Backspace, then the rest
        for (character in typed) batch += state.insert(device, caret++, character.toString(), clocks)
        batch += state.delete(--caret, 1)
        for (character in "ed over the lazy dgo") batch += state.insert(device, caret++, character.toString(), clocks)
        repeat(2) { batch += state.delete(--caret, 1) }
        for (character in "og. ") batch += state.insert(device, caret++, character.toString(), clocks)
        val merged = batch.coalesced()
        val plainJson = HikiJson.client.encodeToString(Change.serializer(), Change.BlockTextDelta(blockId, batch))
        val mergedJson = HikiJson.client.encodeToString(Change.serializer(), Change.BlockTextDelta(blockId, merged))
        val plainState = reference.copy()
        plainState.applyDelta(batch)
        reference.applyDelta(merged)
        assertContentEquals(TextCodec.encode(plainState), TextCodec.encode(reference))
        println(
            "typing batch: ${batch.inserts.size} inserts + ${batch.deletes.size} deletes, ${plainJson.length} bytes " +
                "(${plainJson.length / batch.inserts.size} per insert) → ${merged.inserts.size} inserts + " +
                "${merged.deletes.size} deletes, ${mergedJson.length} bytes (${100 - mergedJson.length * 100 / plainJson.length} % smaller)",
        )
        assertTrue(mergedJson.length * 4 < plainJson.length, "coalescing should shrink typing: ${plainJson.length} → ${mergedJson.length}")
    }

    private fun cellEdit(random: Random, scenario: Scenario) {
        val state = scenario.state
        val text = state.text
        val pipes = text.indices.filter { text[it] == '|' }
        val cell = random.nextInt(pipes.size - 1)
        val start = pipes[cell] + 2
        val end = pipes[cell + 1] - 1
        if (text.substring(pipes[cell], pipes[cell + 1]).contains('\n') || end <= start) return
        val person = random.nextInt(scenario.people.size)
        state.delete(start, end - start)
        state.insert(scenario.people[person], start, word(random).take(end - start + 2), scenario.clocks[person])
    }

    private fun logEdit(random: Random, scenario: Scenario, targetLength: Int) {
        val state = scenario.state
        val person = random.nextInt(scenario.people.size)
        state.insert(scenario.people[person], state.length, logLine(random), scenario.clocks[person])
        while (state.length > targetLength) {
            val firstLineEnd = state.text.indexOf('\n') + 1
            state.delete(0, if (firstLineEnd > 0) firstLineEnd else state.length - targetLength)
        }
    }

    private fun word(random: Random): String = String(CharArray(random.nextInt(3, 9)) { 'a' + random.nextInt(26) })

    private fun prose(random: Random, length: Int): String = buildString {
        while (this.length < length) append(word(random)).append(' ')
    }.take(length)

    private fun tableText(random: Random, length: Int): String = buildString {
        while (this.length < length) {
            append('|')
            repeat(4) { append(' ').append(word(random)).append(" |") }
            append('\n')
        }
    }

    private fun logLine(random: Random): String = "2026-11-28 ${random.nextInt(10, 24)}:${random.nextInt(10, 60)} ${word(random)} ${word(random)} ${word(random)}\n"

    private fun logText(random: Random, length: Int): String = buildString { while (this.length < length) append(logLine(random)) }

    private fun uuidLike(random: Random): String {
        val hex = "0123456789abcdef"
        return "0190" + (1..28).map { hex[random.nextInt(16)] }.joinToString("").let {
            "${it.take(4)}-${it.substring(4, 8)}-7${it.substring(8, 11)}-8${it.substring(11, 14)}-${it.substring(14, 26)}"
        }
    }

    private fun kb(bytes: Int): String = if (bytes < 1024) "$bytes B" else "%.1f KB".format(bytes / 1024.0)

    private companion object {
        const val SEED_VERSION: Long = 32 // seed clocks 32 · 2³² = 2³⁷
    }
}
