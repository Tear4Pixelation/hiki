package io.hiki.server

import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * The server's monotonic clock: the time since its first use in this process, as a plain [Duration] (a Long of
 * nanoseconds). Timing state that is kept (in fields, collections or `var`s that live across suspensions) stores these
 * Durations, never `kotlin.time.TimeMark`.
 *
 * Why: in the optimized Kotlin/Native release binary (linuxX64, Kotlin 2.4.21) `elapsedNow()` called through the
 * `TimeMark` interface on a boxed `TimeSource.Monotonic.ValueTimeMark` was devirtualized wrongly and threw
 * `RuntimeException: Unexpected receiver type: kotlin.time.TimeSource.Monotonic.ValueTimeMark` (real-browser test
 * 2026-11-27: `SocketConnection.startNudges` failed on every live edit and dropped the page's sockets). Debug and JVM
 * builds were fine. It is the devirtualization family of KT-57791 ("Unexpected receiver type: kotlin.String", release
 * only). Durations have no interface dispatch at all, and the one mark here is typed as the value class itself, so its
 * call is a direct one. `:server:linuxX64ReleaseTest` (docs/deploy.md) runs the tests in a release-built binary.
 */
internal object MonotonicClock {
    private val origin: TimeSource.Monotonic.ValueTimeMark = TimeSource.Monotonic.markNow()

    /** Now, as the time since [origin]. */
    fun now(): Duration = origin.elapsedNow()

    /** The time elapsed since [stamp] (an earlier [now]). */
    fun since(stamp: Duration): Duration = now() - stamp
}
