package io.hiki.storage

import io.hiki.core.databases.SavedViewId
import io.hiki.core.databases.SavedViewUse
import io.hiki.core.databases.collectSavedViewUses
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.sql.RowSql
import io.hiki.core.sql.SqlExecutor
import io.hiki.core.sql.SqlStateView
import io.hiki.core.sql.SqlValue

/**
 * "Used on N pages" (docs/databases.md D11.3, proposed 37): no derived table; the live database blocks are found by
 * their fence (`LIKE '```hiki-database%'`, and `instr` of the id when only one saved view is asked about), parsed, and
 * kept where a live slot shows the saved view on a visible page (not in the trash, no trashed ancestor).
 */
internal object SavedViewQueries {
    suspend fun uses(executor: SqlExecutor, view: SqlStateView, mentioning: SavedViewId?): Map<SavedViewId, List<SavedViewUse>> {
        val blocks = if (mentioning == null) {
            executor.query(ClientSql.SELECT_DATABASE_BLOCK_ROWS, readRow = RowSql::readBlock)
        } else {
            executor.query(ClientSql.SELECT_DATABASE_BLOCKS_MENTIONING, listOf(SqlValue.Text(mentioning.value)), RowSql::readBlock)
        }
        if (blocks.isEmpty()) return emptyMap()
        val pages: Map<PageId, Page> = view.allPages().associateBy { it.id }
        return collectSavedViewUses(blocks, pages)
    }
}
