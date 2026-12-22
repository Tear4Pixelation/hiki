package io.hiki.server

import io.hiki.core.databases.DatabaseBlockSource
import io.hiki.core.databases.holdsOldGroupSortView
import io.hiki.core.databases.isDatabaseBlockText
import io.hiki.core.databases.isOldGroupSortConfig
import io.hiki.core.databases.planGroupSortRewrites
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.model.SavedView
import io.hiki.core.operations.Change
import io.hiki.core.operations.RowWrite
import io.hiki.core.sql.SqlStateView

/**
 * The OPS 20 conversion of queries with a row sort or row where after `.group(…)` (databases.md D2.1, D2.8, decided
 * 2026-11-25): until OPS 19 `.group(k).sort(s)` sorted the rows within groups and `.group(k).where(c)` filtered rows;
 * now everything after the group is about the groups, so every stored query of the old meaning becomes
 * `.sort(s).group(k)` / `.where(c).group(k)` (core's pure, syntactic [planGroupSortRewrites] over **every** database block
 * and saved view), committed by the writer as a server-authored operation, a sibling of [ServerBoardAdoptions] and run
 * right before it: at writer start (before any push) and after any operation that wrote such a query (an outbox an old
 * build wrote before its update, pasted text). Idempotent: a rewritten query, or a real group sort, is planned no more.
 */
internal object ServerGroupSortRewrites {
    /** Whether [rowWrites] wrote a query with a row sort after `.group(…)`: only then is the follow-up planned. */
    fun wroteOldGroupSort(rowWrites: List<RowWrite>): Boolean = rowWrites.any { write ->
        when (val row = write.after) {
            is Block -> !row.deleted && holdsOldGroupSortView(row.text)
            is SavedView -> isOldGroupSortConfig(row.config)
            else -> false
        }
    }

    /** The rewrites for the whole workspace as it is now; empty when no query of the old meaning is left. */
    suspend fun plan(executor: DriverSqlExecutor): List<Change> {
        val blocks = executor.queryBlocking(SELECT_DATABASE_BLOCKS) { row -> Triple(BlockId(row.text(0)), PageId(row.text(1)), row.text(2)) }
            .filter { isDatabaseBlockText(it.third) }
        val savedViews = SqlStateView(executor).allSavedViews()
        val sources = blocks.map { (blockId, _, text) -> DatabaseBlockSource(blockId, text, emptySet()) }
        return planGroupSortRewrites(sources, savedViews)
    }

    private const val SELECT_DATABASE_BLOCKS = "SELECT id, page_id, text FROM blocks WHERE deleted = 0 AND text LIKE '```hiki-database%' ORDER BY id"
}
