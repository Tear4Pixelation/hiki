package io.hiki.server.sync

import io.hiki.core.model.DeviceId
import io.hiki.core.model.OperationId
import io.hiki.core.operations.HikiJson
import io.hiki.core.operations.Operation
import io.hiki.core.sync.FeedLine
import io.hiki.core.sync.PushResult
import io.hiki.server.FeedRequest
import io.hiki.server.SyncService
import io.hiki.storage.SyncTransport
import io.hiki.storage.SyncTransportException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import java.io.ByteArrayOutputStream

/** Faults a [InProcessTransport] injects into the next exchanges; the simulation sets them per call. */
class TransportFaults {
    /** The push reaches the server, but its response is lost. */
    var dropPushResponse = false

    /** The push request is delivered twice (a retry by the network stack); the client sees the second answer. */
    var duplicatePush = false

    /** The feed request is lost before it reaches the server. */
    var dropFeed = false

    /**
     * The server streams the whole feed (and records the replica's next generation), but the response is lost: the
     * client must ask again with its old cursor and get the same diff (A18 step 5).
     */
    var dropFeedResponse = false

    /** The feed stream breaks before its end line. */
    var cutFeed = false

    fun clear() {
        dropPushResponse = false
        duplicatePush = false
        dropFeed = false
        dropFeedResponse = false
        cutFeed = false
    }
}

/**
 * [SyncTransport] straight into a [SyncService], through the same encodings as HTTP: operations are decoded strictly
 * from the stored outbox JSON, feeds are the streamed NDJSON decoded leniently. [service] is read on every call, so
 * the server can be restarted underneath. Records what the server acknowledged.
 */
class InProcessTransport(
    private val service: () -> SyncService,
    val faults: TransportFaults = TransportFaults(),
    /** The principal this device syncs as (M8.3: its pushes are authorized and its feeds filtered for it). */
    private val principalKey: String = io.hiki.server.LOCAL_OWNER_PRINCIPAL,
) : SyncTransport {
    /** Every operation id the server answered Accepted or Duplicate for, whether or not the answer arrived. */
    val acknowledgedByServer = HashSet<OperationId>()

    override suspend fun push(operationJsons: List<String>, expectedWorkspaceId: String?): List<PushResult> {
        val server = service()
        if (expectedWorkspaceId != null && expectedWorkspaceId != server.workspaceId) {
            throw SyncTransportException.WorkspaceChanged(server.workspaceId)
        }
        val operations = operationJsons.map { HikiJson.server.decodeFromString(Operation.serializer(), it) }
        var results = server.push(operations, principalKey)
        if (faults.duplicatePush) results = server.push(operations, principalKey)
        operations.zip(results).forEach { (operation, result) ->
            if (result is PushResult.Accepted || result is PushResult.Duplicate) acknowledgedByServer += operation.operationId
        }
        if (faults.dropPushResponse) throw SyncTransportException.Network("push response lost (simulated)")
        return results
    }

    override suspend fun feed(
        cursor: String?,
        deviceId: DeviceId,
        expectedWorkspaceId: String?,
        consume: suspend (FeedLine) -> Unit,
    ) {
        if (faults.dropFeed) throw SyncTransportException.Network("feed request lost (simulated)")
        val server = service()
        if (expectedWorkspaceId != null && expectedWorkspaceId != server.workspaceId) {
            throw SyncTransportException.WorkspaceChanged(server.workspaceId)
        }
        val bytes = ByteArrayOutputStream()
        server.streamFeed(FeedRequest(cursor, deviceId, principalKey)) { chunk -> bytes.write(chunk) }
        if (faults.dropFeedResponse) throw SyncTransportException.Network("feed response lost (simulated)")
        var lines = bytes.toString(Charsets.UTF_8).lineSequence().filter { it.isNotEmpty() }.toList()
        if (faults.cutFeed) lines = lines.dropLast(1 + lines.size / 3)
        for (line in lines) consume(HikiJson.client.decodeFromString(FeedLine.serializer(), line))
    }

    override fun notifications(): Flow<Unit> = emptyFlow()
}
