package io.hiki.server

import kotlinx.serialization.Serializable

/**
 * What live text editing costs one workspace's storage (docs/rtc-r5.md §4.3, built in R5.0): the operation log split
 * into text deltas (`block.textDelta`) and everything else, and the largest text CRDT states. Counts and sizes only, no
 * content (block ids, never text). Read by [SyncService.textStorage]: one scan of `operations` and of the blocks with a
 * state, so it is served with [SyncHealth] (`GET …/sync/health`), on `/admin/storage` and in the hourly log line
 * ([logLine]), not on every dashboard read.
 *
 * Later R5 steps add their counters here (resets per day, translated operations, routed inserts, fallback copies);
 * the thresholds of §3.2 and §4.1 are chosen from these numbers after the soak.
 *
 * @property textOperations log rows holding at least one `block.textDelta`.
 * @property textOperationBytes their `operation_json` length (characters; the JSON is ASCII but for typed text).
 * @property otherOperations every other log row.
 * @property blocksWithState blocks with a stored `text_state` (the others are plain: their seed is implicit).
 * @property stateBytes the decoded size of all those states together.
 * @property largestStates the [LARGEST_STATES] largest states, largest first.
 */
@Serializable
data class TextStorageMetrics(
    val textOperations: Long,
    val textOperationBytes: Long,
    val otherOperations: Long,
    val otherOperationBytes: Long,
    val blocksWithState: Long,
    val stateBytes: Long,
    val largestStates: List<TextStateSize>,
) {
    /** The one line the server logs per compaction run (§4.3). */
    fun logLine(workspaceId: String): String =
        "Text storage $workspaceId: log $textOperations text ops ($textOperationBytes B), $otherOperations other ($otherOperationBytes B); " +
            "$blocksWithState states ($stateBytes B), largest " +
            (largestStates.firstOrNull()?.let { "${it.stateBytes} B for ${it.textLength} chars" } ?: "none")

    companion object {
        const val LARGEST_STATES: Int = 10
    }
}

/** One block's text state size: [stateBytes] decoded ([TextCodec][io.hiki.core.text.TextCodec] bytes), [textLength] its visible text. */
@Serializable
data class TextStateSize(val blockId: String, val stateBytes: Long, val textLength: Long, val deleted: Boolean)
