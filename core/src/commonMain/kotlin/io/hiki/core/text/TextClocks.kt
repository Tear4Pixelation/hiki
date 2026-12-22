package io.hiki.core.text

import io.hiki.core.model.DeviceId
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Where a replica's new character clocks come from (docs/rtc.md §2.4, "Clock allocation"). An insert under an id that
 * exists anywhere is skipped as a duplicate, so a replica must never hand out a clock twice in one block.
 *
 * Example: `state.insert(deviceId, 0, "hi", clocks)` takes two clocks from [clocks], at least the state's next free one.
 */
fun interface TextClocks {
    /**
     * The first of [count] fresh clocks of [replica] (`start until start + count`), never below [atLeast] (the block
     * state's next free clock of [replica]).
     */
    fun allocate(replica: DeviceId, count: Int, atLeast: Long): Long

    companion object {
        /**
         * The state's next free clock. Only for a writer whose state holds every id the replica ever used in the block
         * and which writes them before anyone else allocates: the server's diffs (`~diff` replicas, applied where they
         * are picked), tests, previews that are thrown away.
         */
        val PerState: TextClocks = TextClocks { _, _, atLeast -> atLeast }
    }
}

/**
 * The device's one monotonic clock counter for its own replica [deviceId], shared by everything on the device that
 * picks ids (the editor's in-memory replica, the writer's diffs and undo re-inserts, the clock-reuse guard). Every
 * allocation takes clocks at or above both the counter and the block state's next free clock, and moves the counter
 * past them, so two allocations never overlap, whichever block or state they were made on: clocks can't be reused by
 * construction, not even by two editors on one store or a writer allocating while the editor holds unwritten ids.
 * Storage persists [next] with every commit (`device.next_text_clock`), so ids of an operation the server rejected (no
 * longer in any state) are not handed out again after a restart either. Clocks of other replicas (the `~diff` ones)
 * come from the state ([TextClocks.PerState]). Thread-safe.
 */
@OptIn(ExperimentalAtomicApi::class)
class DeviceTextClocks(val deviceId: DeviceId, initial: Long = 0) : TextClocks {
    private val counter = AtomicLong(initial.coerceAtLeast(0))

    /** The next clock this counter hands out (at least). */
    val next: Long get() = counter.load()

    override fun allocate(replica: DeviceId, count: Int, atLeast: Long): Long {
        require(count >= 0) { "negative clock count $count" }
        if (replica != deviceId) return atLeast
        while (true) {
            val current = counter.load()
            val start = maxOf(current, atLeast)
            if (counter.compareAndSet(current, start + count)) return start
        }
    }

    /** Moves the counter to at least [clock] (a written clock that did not come from here, e.g. a test's delta). */
    fun advanceTo(clock: Long) {
        while (true) {
            val current = counter.load()
            if (current >= clock || counter.compareAndSet(current, clock)) return
        }
    }
}
