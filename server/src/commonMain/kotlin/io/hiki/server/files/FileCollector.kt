package io.hiki.server.files

import io.hiki.server.MonotonicClock
import io.hiki.server.workspaces.OpenWorkspace
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

/**
 * When the open workspaces' files are swept ([FileStore.track], docs/files.md §5), driven by the registry's sweeper
 * (every minute): a workspace is swept when it was never swept since it opened, every [sweepEvery], and after a purge
 * committed. A sweep records since when a file is on no page and drops declared uploads whose bytes never came and that
 * nothing names; it never deletes a stored file, also not in a full workspace.
 */
internal class FileCollector(
    private val now: () -> Long,
    private val log: (String) -> Unit = {},
    private val sweepEvery: Duration = 6.hours,
) {
    /** [at]: a MonotonicClock reading (not a TimeMark: see MonotonicClock). */
    private class Swept(val at: Duration, val purges: Long)

    private val swept = HashMap<String, Swept>()

    /** Sweeps [open] if due. */
    suspend fun sweepIfDue(open: OpenWorkspace) {
        val purges = open.service.purgesCommitted
        val before = swept[open.id]
        if (before != null && before.purges == purges && MonotonicClock.since(before.at) < sweepEvery) return
        val removed = FileStore(open.service, now).track()
        swept[open.id] = Swept(MonotonicClock.now(), purges)
        if (removed > 0) log("Workspace ${open.id}: dropped $removed declared uploads that never came")
    }

    /** Forgets workspaces that are no longer open (their next opening sweeps again). */
    fun retain(openIds: Set<String>) {
        swept.keys.retainAll(openIds)
    }
}
