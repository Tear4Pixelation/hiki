package io.hiki.core.find

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/** Thrown when a search runs past its [FindDeadline] (docs/ui-find-replace.md §5.3, "This pattern takes too long"). */
class FindTimeout : RuntimeException("This pattern takes too long")

/**
 * A time budget for one search (§5.3). Kotlin regexes can't be cancelled, so the budget is enforced from inside the
 * match: the engine reads its input through [DeadlineCharSequence], whose `get` calls [check].
 *
 * Spike result (2026-12-13, docs/find-replace-progress.md): both engines behind `kotlin.text.Regex` read the input
 * through `CharSequence.get` while backtracking — `java.util.regex` on the JVM and Android, Kotlin's own engine on wasm
 * (and Native) — so a catastrophic pattern ends with [FindTimeout] on every platform.
 */
class FindDeadline(private val budget: Duration, private val timeSource: TimeSource = TimeSource.Monotonic) {
    private val start = timeSource.markNow()
    private var calls = 0

    /** Throws [FindTimeout] once the budget is spent. Reads the clock every [CHECK_EVERY] calls (it is called per character read). */
    fun check() {
        calls++
        if (calls and (CHECK_EVERY - 1) != 0) return
        checkNow()
    }

    /** Reads the clock now (between units, where a check is cheap). */
    fun checkNow() {
        if (start.elapsedNow() > budget) throw FindTimeout()
    }

    companion object {
        /** The approved budget per query (§13 Q14). */
        val DEFAULT_BUDGET: Duration = 250.milliseconds

        /** A power of two. */
        private const val CHECK_EVERY = 1024

        /** No limit (tests, replace planning of matches already found). */
        fun unlimited(): FindDeadline = FindDeadline(Duration.INFINITE)
    }
}

/** [text] for the regex engine: every character read checks [deadline] (§5.3). */
class DeadlineCharSequence(private val text: CharSequence, private val deadline: FindDeadline) : CharSequence {
    override val length: Int get() = text.length

    override fun get(index: Int): Char {
        deadline.check()
        return text[index]
    }

    override fun subSequence(startIndex: Int, endIndex: Int): CharSequence =
        DeadlineCharSequence(text.subSequence(startIndex, endIndex), deadline)

    override fun toString(): String = text.toString()
}
