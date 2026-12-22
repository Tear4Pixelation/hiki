package io.hiki.core.iterations

import io.hiki.core.model.PageId
import io.hiki.core.model.PageIterationRow
import io.hiki.core.sync.SyncApi
import kotlinx.serialization.Serializable

/**
 * The iterations HTTP API (docs/iterations.md §15; docs/iterations-api.md §4), under the workspace prefix. The app reads
 * the list from the feed and fetches snapshots here; MCP and thin clients use all three. An older server answers 404.
 *
 * - `GET …/pages/{pageId}/iterations` → [IterationListResponse]
 * - `GET …/pages/{pageId}/iterations/{iterationId}` → [Snapshot] (redacted for the caller; `ETag` = the manifest hash)
 * - `GET …/pages/{pageId}/iterations/{iterationId}/diff?to={iterationId|now}` → [PageDiff]
 */
object IterationApi {
    fun listPath(workspaceId: String, pageId: PageId): String = "${SyncApi.WORKSPACE_PREFIX}/$workspaceId/pages/${pageId.value}/iterations"

    fun snapshotPath(workspaceId: String, pageId: PageId, iterationId: IterationId): String = listPath(workspaceId, pageId) + "/" + iterationId.value

    fun diffPath(workspaceId: String, pageId: PageId, from: IterationId, to: IterationId?): String =
        snapshotPath(workspaceId, pageId, from) + "/diff?to=" + (to?.value ?: NOW)

    const val NOW: String = "now"
}

@Serializable
data class IterationListResponse(val iterations: List<PageIterationRow>, val totalBytes: Long = 0)
