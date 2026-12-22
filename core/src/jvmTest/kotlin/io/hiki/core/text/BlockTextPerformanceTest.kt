package io.hiki.core.text

import io.hiki.core.model.DeviceId
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.TimeSource

/** Performance sanity (JVM only): long typing sessions stay fast. */
class BlockTextPerformanceTest {
    @Test
    fun typingOneHundredThousandCharactersWithRandomDeletes() {
        val random = Random(42)
        val device = DeviceId("typist")
        val state = BlockText.seed("", 0)
        val remote = BlockText.seed("", 0)
        val model = StringBuilder()
        val started = TimeSource.Monotonic.markNow()
        var caret = 0
        for (i in 0 until 100_000) {
            val character = ('a' + random.nextInt(26)).toString()
            val delta = state.insert(device, caret, character)
            model.insert(caret, character)
            caret++
            remote.applyDelta(delta)
            if (i % 100 == 99) {
                // A random delete elsewhere, then the caret moves somewhere new now and then.
                val index = random.nextInt(model.length)
                remote.applyDelta(state.delete(index, 1))
                model.deleteRange(index, index + 1)
                if (index < caret) caret--
                if (random.nextInt(10) == 0) caret = random.nextInt(model.length + 1)
            }
        }
        val elapsed = started.elapsedNow()
        assertEquals(model.toString(), state.text)
        assertEquals(state.text, remote.text)
        val encoded = TextCodec.encode(state)
        assertEquals(state.text, TextCodec.decode(encoded).valueOrNull()?.text)
        println("100k keystrokes + 1k deletes: $elapsed, ${state.runCount} runs, ${encoded.size} bytes")
        assertTrue(elapsed.inWholeMilliseconds < 5_000, "took $elapsed")
    }
}
