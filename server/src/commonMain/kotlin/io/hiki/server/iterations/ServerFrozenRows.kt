package io.hiki.server.iterations

import io.hiki.core.access.AccessPolicy
import io.hiki.core.databases.DatabaseConfig
import io.hiki.core.iterations.SnapshotCapture
import io.hiki.core.iterations.SnapshotDatabase
import io.hiki.core.iterations.ViewFrozenRows
import io.hiki.core.model.Block
import io.hiki.core.model.ValuePath
import io.hiki.core.sql.SqlExecutor
import io.hiki.core.sql.SqlStateView
import io.hiki.server.mcp.AgentQueryIndex

/**
 * The frozen row tables of an iteration on the server (docs/iterations.md §8.2): [ViewFrozenRows] over the server's
 * engine **as the author** (closed world: only what the author may see, the MCP engine's index, built once per commit).
 */
internal class ServerFrozenRows(
    private val policy: AccessPolicy,
    private val view: SqlStateView,
    private val executor: SqlExecutor,
    private val today: String,
) : SnapshotCapture.FrozenRowSource {
    private var index: AgentQueryIndex? = null

    private suspend fun index(): AgentQueryIndex = index ?: AgentQueryIndex.build(policy, view, executor, today).also { index = it }

    override suspend fun rows(block: Block, config: DatabaseConfig, budget: Int): SnapshotDatabase? {
        val agentIndex = index()
        return ViewFrozenRows(
            reader = view,
            evaluate = { request -> agentIndex.evaluate(request) },
            valuesVisible = { pageId -> agentIndex.valuesVisible(pageId) },
            titleOf = { pageId -> agentIndex.titleOf(pageId) },
        ).rows(block, config, budget)
    }

    /** The value path a column's field writes on a row page; null for titles, tags, nested and held fields. */
    suspend fun pathOf(key: String): ValuePath? = SnapshotCapture.columnPath(key, view)
}
