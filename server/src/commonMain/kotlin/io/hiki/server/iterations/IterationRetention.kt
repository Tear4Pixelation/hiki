package io.hiki.server.iterations

import io.hiki.core.comments.CommentAuthorRef
import io.hiki.core.iterations.IterationLimits
import io.hiki.core.model.DeviceId
import io.hiki.core.model.derivedUuid
import io.hiki.core.operations.Change
import io.hiki.core.operations.Operation
import io.hiki.core.model.OperationId
import io.hiki.core.operations.OperationLimits
import io.hiki.core.sql.RowSql
import io.hiki.core.sync.PushResult
import io.hiki.server.SyncService
import io.hiki.server.scheduler.Cadence
import io.hiki.server.scheduler.JobOutcome
import io.hiki.server.scheduler.SystemJob
import kotlin.time.Instant

/**
 * Retention (docs/iterations.md §14, decision 15): automatic iterations ("Before restoring", "Agent") are deleted
 * [IterationLimits.AUTOMATIC_RETENTION_DAYS] days after they were saved unless kept; Manual and Published ones stay
 * until someone deletes them. The deletes are the server's own `iteration.delete` operations (so devices learn of
 * them through the feed and the objects are released like any delete), from a device derived per workspace.
 */
internal object IterationRetention {
    const val KIND = "iterationRetention"
    private const val JOB_ID = "system:iteration-retention"
    private const val DAY_MILLIS = 24L * 60 * 60 * 1000

    /** The daily system job over every registered workspace ([workspaceIds], [inWorkspace] opens one). */
    fun systemJob(
        workspaceIds: suspend () -> List<String>,
        inWorkspace: suspend (String, suspend (SyncService) -> Int) -> Int?,
        log: (String) -> Unit,
    ): SystemJob = SystemJob(
        id = JOB_ID, kind = KIND, label = "Expire automatic iterations", cadence = Cadence.DailyAt(4, 30), iconName = "history",
    ) { _, now ->
        var expired = 0
        for (workspaceId in workspaceIds()) {
            expired += inWorkspace(workspaceId) { service -> expire(service, workspaceId, now) } ?: 0
        }
        if (expired > 0) log("iterations: $expired automatic iterations expired")
        JobOutcome.Done()
    }

    /** Deletes [service]'s expired automatic iterations as of [now]; returns how many. */
    suspend fun expire(service: SyncService, workspaceId: String, now: Long): Int {
        val cutoff = now - IterationLimits.AUTOMATIC_RETENTION_DAYS * DAY_MILLIS
        val expired = service.readState { _, executor ->
            executor.query(RowSql.SELECT_ALL_PAGE_ITERATIONS) { RowSql.readPageIteration(it) }
                .filter { !it.deleted && it.automatic && !it.keep && it.retentionFrom < cutoff }
        }
        if (expired.isEmpty()) return 0
        val device = DeviceId(derivedUuid("hiki-iteration-retention|$workspaceId"))
        var sequence = service.lastDeviceSequence(device) + 1
        val createdAt = Instant.fromEpochMilliseconds(now)
        var deleted = 0
        for (chunk in expired.chunked(OperationLimits.MAX_CHANGES_PER_OPERATION)) {
            val operation = Operation(
                operationId = OperationId.generate(),
                deviceId = device,
                deviceSequence = sequence,
                createdAt = createdAt,
                changes = chunk.map { Change.IterationDelete(it.id, CommentAuthorRef.System) },
            )
            when (service.pushAsSystem(listOf(operation)).single()) {
                PushResult.Accepted, PushResult.Duplicate -> {
                    sequence++
                    deleted += chunk.size
                }
                is PushResult.Rejected -> sequence++
                is PushResult.OutOfOrder -> return deleted
            }
        }
        return deleted
    }
}
