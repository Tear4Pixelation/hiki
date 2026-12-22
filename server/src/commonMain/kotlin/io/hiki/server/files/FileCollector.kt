package io.hiki.server.files

import io.hiki.server.workspaces.OpenWorkspace
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import io.hiki.server.MonotonicClock

/**
 * When the open workspaces' files are collected (docs/images.md §7), driven by the registry's sweeper (every minute):
 * a workspace is swept when it was never swept since it opened, every [sweepEvery], and after a purge committed. A
 * sweep after a purge in a **full** workspace ([full]) uses no grace, so "Empty trash" frees the images in the trash at
 * once; every other sweep keeps the graces of [FileStore].
 */
internal class FileCollector(
    private val now: () -> Long,
    private val log: (String) -> Unit = {},
    private val sweepEvery: Duration = 6.hours,
) {
    /** [at]: a MonotonicClock reading (not a TimeMark: see MonotonicClock). */
    private class Swept(val at: Duration, val purges: Long)

    private val swept = HashMap<String, Swept>()

    /** Sweeps [open] if due; [full] says whether its workspace is at or over its quota now. */
    suspend fun sweepIfDue(open: OpenWorkspace, full: suspend () -> Boolean) {
        val purges = open.service.purgesCommitted
        val before = swept[open.id]
        val purged = before != null && before.purges != purges
        if (before != null && !purged && MonotonicClock.since(before.at) < sweepEvery) return
        val immediate = purged && full()
        val deleted = FileStore(open.service, now).collect(
            referencedGraceMillis = if (immediate) 0 else FileStore.REFERENCED_GRACE_MILLIS,
            neverReferencedGraceMillis = if (immediate) 0 else FileStore.NEVER_REFERENCED_GRACE_MILLIS,
        )
        swept[open.id] = Swept(MonotonicClock.now(), purges)
        if (deleted > 0) log("Workspace ${open.id}: collected $deleted unreferenced files${if (immediate) " (full, after emptying the trash)" else ""}")
    }

    /** Forgets workspaces that are no longer open (their next opening sweeps again). */
    fun retain(openIds: Set<String>) {
        swept.keys.retainAll(openIds)
    }
}
