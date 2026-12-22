package io.hiki.server

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * Real-browser test 2026-11-27 (Server 26.11.3.0, linuxX64 release binary): every live edit made the server log
 * `RuntimeException: Unexpected receiver type: kotlin.time.TimeSource.Monotonic.ValueTimeMark` from
 * `SocketConnection.startNudges`, and every socket that got the commit live closed ~100 ms after the ack. The cause
 * was its lazy-nudge state, `var firstLazy/lastLazy: TimeMark?` read with `elapsedNow()` after a suspension: the K/N
 * optimizer's devirtualization miscompiled that interface call (release only; see [MonotonicClock]). A copy of that
 * loop with `TimeMark?` failed `:server:linuxX64ReleaseTest` and passed `:server:linuxX64Test` and the JVM.
 *
 * These copy the shapes the server uses now (MonotonicClock Durations), so `:server:linuxX64ReleaseTest`
 * (docs/deploy.md, pre-deploy for socket/timing changes) catches a regression of the pattern in the optimized binary.
 */
class LazyNudgeTimeMarkTest {
    private enum class Decision { Now, Lazy }

    /** startNudges' loop shape: Duration marks with a sentinel, read again after suspensions. */
    @Test
    fun lazyNudgeLoopSurvivesALazyDecision() = runBlocking {
        val decisions = Channel<Decision>(Channel.UNLIMITED)
        val sent = mutableListOf<String>()
        decisions.send(Decision.Lazy)
        decisions.send(Decision.Lazy)
        decisions.send(Decision.Now)
        val job = launch {
            var firstLazy = NONE
            var lastLazy = NONE
            var rounds = 0
            while (rounds < 3) {
                rounds++
                delay(10.milliseconds)
                val since = firstLazy
                val latest = lastLazy
                val decision = if (since == NONE || latest == NONE) {
                    decisions.receive()
                } else {
                    val now = MonotonicClock.now()
                    val wait = minOf(QUIET - (now - latest), MAX - (now - since))
                    if (wait.isPositive()) withTimeoutOrNull(wait) { decisions.receive() } else null
                }
                if (decision == Decision.Lazy) {
                    lastLazy = MonotonicClock.now()
                    if (firstLazy == NONE) firstLazy = lastLazy
                    continue
                }
                firstLazy = NONE
                lastLazy = NONE
                sent += "nudge"
            }
        }
        job.join()
        // Round 1: Lazy (marks set). Round 2: reads the marks, gets Lazy. Round 3: Now, one nudge.
        assertEquals(listOf("nudge"), sent)
    }

    /** The lazy nudge falls due by itself (the timeout path) once QUIET has passed. */
    @Test
    fun lazyNudgeFallsDueAfterTheQuietTime() = runBlocking {
        val decisions = Channel<Decision>(Channel.UNLIMITED)
        decisions.send(Decision.Lazy)
        var firstLazy = NONE
        var lastLazy = NONE
        var nudges = 0
        while (nudges == 0) {
            delay(10.milliseconds)
            val since = firstLazy
            val latest = lastLazy
            val decision = if (since == NONE || latest == NONE) {
                decisions.receive()
            } else {
                val now = MonotonicClock.now()
                val wait = minOf(QUIET - (now - latest), MAX - (now - since))
                if (wait.isPositive()) withTimeoutOrNull(wait) { decisions.receive() } else null
            }
            if (decision == Decision.Lazy) {
                lastLazy = MonotonicClock.now()
                if (firstLazy == NONE) firstLazy = lastLazy
                continue
            }
            nudges++
        }
        assertEquals(1, nudges)
    }

    /** The socket loop's sliding windows (ArrayDeque of Durations across suspensions) and the caret budget. */
    @Test
    fun slidingWindowsAndCaretBudgetWork() = runBlocking {
        val recent = ArrayDeque<Duration>()
        repeat(3) {
            val now = MonotonicClock.now()
            recent.addLast(now)
            while (now - recent.first() > 5.milliseconds) recent.removeFirst()
            delay(10.milliseconds)
        }
        assertEquals(1, recent.size)
        val budget = CaretBudget()
        val caret = """{"presence":{"workspaceId":"w","pageId":"p","caret":{"blockId":"b","offset":1}}}"""
        assertTrue(budget.take(caret))
        delay(5.milliseconds)
        assertTrue(budget.take(caret))
        assertTrue(MonotonicClock.since(MonotonicClock.now()) >= Duration.ZERO)
    }

    private companion object {
        val NONE = (-1).milliseconds
        val QUIET = 50.milliseconds
        val MAX = 200.milliseconds
    }
}
