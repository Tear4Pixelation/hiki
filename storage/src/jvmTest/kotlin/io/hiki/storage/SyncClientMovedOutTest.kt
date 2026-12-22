package io.hiki.storage

import io.hiki.core.model.DeviceId
import io.hiki.core.model.PageId
import io.hiki.core.operations.CoreProtocol
import io.hiki.core.sync.FeedAccess
import io.hiki.core.sync.FeedEnd
import io.hiki.core.sync.FeedLine
import io.hiki.core.sync.FeedRemoval
import io.hiki.core.sync.FeedScope
import io.hiki.core.sync.PushResult
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The feed removal's `targetWorkspaceId` (move-across-workspaces.md §2.5) reaches the app through
 * [StoreEvent.Rebased.movedOut]; a plain removal (the field absent) reads exactly as before.
 */
class SyncClientMovedOutTest {
    private val directory: File = newTestDirectory()

    @AfterTest
    fun deleteDirectory() {
        directory.deleteRecursively()
    }

    /** A server that answers one feed of [lines] (between the access line and the end line) and accepts nothing else. */
    private class OneFeedTransport(private val lines: List<FeedLine>) : SyncTransport {
        override suspend fun push(operationJsons: List<String>, expectedWorkspaceId: String?): List<PushResult> = emptyList()

        override suspend fun feed(cursor: String?, deviceId: DeviceId, expectedWorkspaceId: String?, consume: suspend (FeedLine) -> Unit) {
            consume(FeedLine(access = FeedAccess(workspaceId = "workspace-a", serverOpsVersion = CoreProtocol.OPS_VERSION, complete = true)))
            for (line in lines) consume(line)
            consume(FeedLine(end = FeedEnd(cursor = "c1", confirmedDeviceSequence = 0, rowCount = 0, removalCount = lines.size.toLong())))
        }

        override fun notifications(): Flow<Unit> = emptyFlow()
    }

    @Test
    fun aRemovalWithATargetIsToldAsMovedOutAndOneWithoutIsAPlainLoss() = runTest {
        val store = openTestStore(directory)
        val moved = FeedScope.page(PageId.generate())
        val lost = FeedScope.page(PageId.generate())
        val transport = OneFeedTransport(
            listOf(
                FeedLine(remove = FeedRemoval(moved, targetWorkspaceId = "workspace-b")),
                FeedLine(remove = FeedRemoval(lost)),
            ),
        )
        val client = SyncClient(store, transport, backgroundScope)
        val rebased = async(start = CoroutineStart.UNDISPATCHED) {
            store.writer.events.filterIsInstance<StoreEvent.Rebased>().first { it.removedScopes.isNotEmpty() }
        }
        client.syncOnce()
        val event = rebased.await()
        assertEquals(setOf(moved, lost), event.removedScopes)
        assertEquals(mapOf(moved to "workspace-b"), event.movedOut)
        store.close()
    }
}
