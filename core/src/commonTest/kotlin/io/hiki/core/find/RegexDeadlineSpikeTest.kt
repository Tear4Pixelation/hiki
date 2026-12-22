package io.hiki.core.find

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/**
 * The spike of docs/ui-find-replace.md §5.3 (result in docs/find-replace-progress.md): does a deadline checked in
 * `CharSequence.get` stop a runaway `kotlin.text.Regex` on every platform? Run on the JVM and on wasm (Node).
 */
class RegexDeadlineSpikeTest {
    /**
     * `(.*a){25}` on 24 a's backtracks combinatorially: about a second on JDK 21 without the deadline. (The textbook
     * `(a+)+$` is no test: JDK 9+ memoizes such loops and fails it at once.)
     */
    private val runaway = Regex("(.*a){25}")
    private val input = "a".repeat(24)

    @Test
    fun runawayPatternStopsAtTheDeadline() {
        val started = TimeSource.Monotonic.markNow()
        assertFailsWith<FindTimeout> {
            runaway.find(DeadlineCharSequence(input, FindDeadline(50.milliseconds)))
        }
        val elapsed = started.elapsedNow()
        // It really ran until the budget (so the engine was reading through the wrapper while backtracking) and no longer.
        assertTrue(elapsed >= 50.milliseconds && elapsed < 1000.milliseconds, "stopped after $elapsed")
    }

    @Test
    fun ordinaryMatchingThroughTheWrapperIsUnchanged() {
        val text = DeadlineCharSequence("release notes, Release 2", FindDeadline.unlimited())
        val matches = Regex("(?<word>[Rr]elease) ?(\\d)?").findAll(text).toList()
        assertEquals(listOf("release ", "Release 2"), matches.map { it.value })
        assertEquals("2", matches[1].groupValues[2])
    }
}
