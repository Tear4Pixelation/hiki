package io.hiki.server.iterations

import io.hiki.core.model.DeviceId
import io.hiki.core.model.OperationId
import io.hiki.core.model.derivedUuid
import io.hiki.core.operations.Change
import io.hiki.core.operations.Operation
import io.hiki.core.operations.OperationLimits
import io.hiki.core.operations.RejectionReason
import io.hiki.core.sync.PushResult
import io.hiki.server.SyncService
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Instant

/**
 * The server's own iteration operations (publishing's "Published" iteration, retention's deletes, a published version's
 * delete), pushed as system operations from a device derived from [purpose] and the workspace. One at a time per
 * device, so their sequences never race.
 */
internal object IterationSystemWrites {
    private val lock = Mutex()

    /** What a [push] did: every operation applied, or the first refusal. */
    sealed interface Outcome {
        data object Applied : Outcome

        data class Refused(val reason: RejectionReason?) : Outcome
    }

    suspend fun push(service: SyncService, workspaceId: String, purpose: String, changes: List<Change>, now: Long): Outcome = lock.withLock {
        if (changes.isEmpty()) return@withLock Outcome.Applied
        val device = DeviceId(derivedUuid("hiki-iterations|$purpose|$workspaceId"))
        var sequence = service.lastDeviceSequence(device) + 1
        val createdAt = Instant.fromEpochMilliseconds(now)
        // A save must be alone in its operation; deletes and keeps go up to the operation limit.
        val chunks = if (changes.any { it is Change.PageSaveIteration }) changes.map { listOf(it) } else changes.chunked(OperationLimits.MAX_CHANGES_PER_OPERATION)
        for (chunk in chunks) {
            var attempts = 0
            while (true) {
                val operation = Operation(operationId = OperationId.generate(), deviceId = device, deviceSequence = sequence, createdAt = createdAt, changes = chunk)
                when (val result = service.pushAsSystem(listOf(operation)).single()) {
                    PushResult.Accepted, PushResult.Duplicate -> {
                        sequence++
                        break
                    }
                    is PushResult.OutOfOrder -> {
                        if (++attempts > 3) return@withLock Outcome.Refused(null)
                        sequence = result.expectedDeviceSequence
                    }
                    is PushResult.Rejected -> return@withLock Outcome.Refused(result.reason)
                }
            }
        }
        Outcome.Applied
    }
}
