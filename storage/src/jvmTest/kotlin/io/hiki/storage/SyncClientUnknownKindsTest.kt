package io.hiki.storage

import io.hiki.core.model.DeviceId
import io.hiki.core.model.PageId
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.operations.CoreProtocol
import io.hiki.core.sync.FeedAccess
import io.hiki.core.sync.FeedEnd
import io.hiki.core.sync.FeedLine
import io.hiki.core.sync.FeedRowRemoval
import io.hiki.core.sync.PushResult
import io.hiki.core.operations.HikiJson
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A feed line or row removal of a kind a newer Hiki added is skipped (counted towards the end line), never a reason to
 * stop syncing for good (docs/comments.md §8: the server already leaves known-new kinds out of older clients' feeds).
 */
class SyncClientUnknownKindsTest {
    private val directory: File = newTestDirectory()

    @AfterTest
    fun deleteDirectory() {
        directory.deleteRecursively()
    }

    private class OneFeedTransport(private val rows: List<FeedLine>, private val removals: List<FeedLine>) : SyncTransport {
        override suspend fun push(operationJsons: List<String>, expectedWorkspaceId: String?): List<PushResult> = emptyList()

        override suspend fun feed(cursor: String?, deviceId: DeviceId, expectedWorkspaceId: String?, consume: suspend (FeedLine) -> Unit) {
            consume(FeedLine(access = FeedAccess(workspaceId = "workspace-a", serverOpsVersion = CoreProtocol.OPS_VERSION + 1, complete = true, feedCompatibleSince = CoreProtocol.FEED_COMPATIBLE_SINCE)))
            for (line in removals + rows) consume(line)
            consume(FeedLine(end = FeedEnd(cursor = "c1", confirmedDeviceSequence = 0, rowCount = rows.size.toLong(), removalCount = removals.size.toLong())))
        }

        override fun notifications(): Flow<Unit> = emptyFlow()
    }

    @Test
    fun linesOfUnknownKindsAreSkippedAndTheKnownOnesApplied() = runTest {
        val store = openTestStore(directory)
        val pageId = PageId.generate()
        // What the client's lenient decoder makes of `{"reminder":{…}}`: a line with none of its fields set.
        val unknownRow = HikiJson.client.decodeFromString(FeedLine.serializer(), """{"reminder":{"id":"r1"}}""")
        val page = FeedLine(page = io.hiki.core.model.Page(pageId, null, FractionalIndex("a0"), "Kept"))
        val transport = OneFeedTransport(
            rows = listOf(unknownRow, page),
            removals = listOf(FeedLine(removeRow = FeedRowRemoval("reminder", "r0"))),
        )
        SyncClient(store, transport, backgroundScope).syncOnce()
        assertEquals(listOf("Kept"), store.loadEveryPage().map { it.title })
        store.close()
    }
}
