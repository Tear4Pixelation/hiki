package io.hiki.core.operations

import io.hiki.core.model.OperationId

/** How the server treats a pushed operation before applying it (docs/operations.md §2, §6.1). */
sealed interface PushClassification {
    /** Next in the device's sequence and never seen: apply it. */
    data object New : PushClassification

    /**
     * Already in the log: answer with its sequence and apply nothing. [serverSequence] is 0 if the operation's part of
     * the log was compacted away (its effect is in every snapshot since).
     */
    data class Duplicate(val serverSequence: Long) : PushClassification

    /** A gap or a reordering: the client must resend from the start of its outbox. */
    data class OutOfOrder(val expectedDeviceSequence: Long) : PushClassification
}

/** What the server remembers about one device's pushes. */
data class DeviceProgress(
    /** Highest device sequence accepted or rejected so far. */
    val lastDeviceSequence: Long,
    /** Highest device sequence whose log entry was compacted away (0 if none). */
    val compactedDeviceSequence: Long = 0,
)

/**
 * Classifies a pushed [operation]. [knownServerSequence] is the log's sequence for its `operationId` (null if unknown),
 * [device] what the server stored for its device (null if the device never pushed).
 *
 * A device's first push may start at any sequence: after a server reset (new workspace) a client keeps its outbox,
 * whose head is not 1. Within one device the client always pushes from the head of its outbox, in order.
 */
fun classifyPushedOperation(
    operation: Operation,
    knownServerSequence: Long?,
    device: DeviceProgress?,
): PushClassification = when {
    knownServerSequence != null -> PushClassification.Duplicate(knownServerSequence)
    device == null -> PushClassification.New
    operation.deviceSequence <= device.compactedDeviceSequence -> PushClassification.Duplicate(0)
    operation.deviceSequence == device.lastDeviceSequence + 1 -> PushClassification.New
    else -> PushClassification.OutOfOrder(expectedDeviceSequence = device.lastDeviceSequence + 1)
}

/** A client applies a pulled operation only if it is newer than everything it has applied (§2). */
fun shouldApplyPulled(serverSequence: Long, lastAppliedSequence: Long): Boolean = serverSequence > lastAppliedSequence

/**
 * Confirmed state kept in memory: applies confirmed operations exactly once. The model of the server and of a
 * fast-path client in tests and in the convergence simulation (§9); storage implements the same rules on SQLite.
 */
class InMemoryReplica(val state: InMemoryStateView = InMemoryStateView()) {
    private val appliedOperationIds = HashSet<OperationId>()

    var lastAppliedSequence: Long = 0
        private set

    /**
     * Applies [confirmed] unless it was applied already (same `operationId`, or not newer than [lastAppliedSequence]).
     * A rejected operation still advances the sequence: the server logged it, every replica rejects it the same way.
     */
    suspend fun applyConfirmed(confirmed: ConfirmedOperation): ReplicaOutcome {
        val operationId = confirmed.operation.operationId
        if (!shouldApplyPulled(confirmed.serverSequence, lastAppliedSequence) || operationId in appliedOperationIds) {
            return ReplicaOutcome.AlreadyApplied
        }
        val context = ApplyContext.confirmed(confirmed.serverSequence, confirmed.receivedAt)
        val result = applyOperation(state, confirmed.operation, context)
        lastAppliedSequence = confirmed.serverSequence
        appliedOperationIds.add(operationId)
        return when (result) {
            is ApplyResult.Applied -> {
                state.write(result.rowWrites)
                ReplicaOutcome.Applied(result.rowWrites)
            }
            is ApplyResult.Rejected -> ReplicaOutcome.Rejected(result)
        }
    }
}

sealed interface ReplicaOutcome {
    data class Applied(val rowWrites: List<RowWrite>) : ReplicaOutcome
    data class Rejected(val rejection: ApplyResult.Rejected) : ReplicaOutcome
    data object AlreadyApplied : ReplicaOutcome
}
