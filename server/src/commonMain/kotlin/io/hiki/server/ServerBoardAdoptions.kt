package io.hiki.server

import io.hiki.core.databases.DatabaseBlockSource
import io.hiki.core.databases.holdsLegacyBoard
import io.hiki.core.databases.isDatabaseBlockText
import io.hiki.core.databases.isLegacyBoardConfig
import io.hiki.core.databases.planBoardAdoptions
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.model.SavedView
import io.hiki.core.model.TypeId
import io.hiki.core.operations.Change
import io.hiki.core.operations.RowWrite
import io.hiki.core.properties.TypeRegistry
import io.hiki.core.sql.SqlStateView
import io.hiki.core.sql.SqlValue

/**
 * The all-at-once conversion of boards from before OPS 18 (ui-databases.md "Migration (production)", decided
 * 2026-11-24): a board whose config has no `board` options gets them (its query's select group becomes its columns),
 * planned by core's pure [planBoardAdoptions] over **every** database block and saved view of the workspace and
 * committed by the writer as a server-authored operation, like the rename follow-ups. It runs when the sync service
 * starts (before any push) and after any operation that wrote a legacy board (a late push of a pre-18 build, pasted
 * text). Planned and applied in the same writer transaction, so nothing comes between; idempotent (a converted board
 * is planned no more).
 */
internal object ServerBoardAdoptions {
    /** Whether [rowWrites] wrote a legacy board (a block's local view or a saved view): only then is the follow-up planned. */
    fun wroteLegacyBoard(rowWrites: List<RowWrite>): Boolean = rowWrites.any { write ->
        when (val row = write.after) {
            is Block -> !row.deleted && holdsLegacyBoard(row.text)
            is SavedView -> isLegacyBoardConfig(row.config)
            else -> false
        }
    }

    /** The conversion changes for the whole workspace as it is now; empty when no legacy board is left. */
    suspend fun plan(executor: DriverSqlExecutor): List<Change> {
        val blocks = executor.queryBlocking(SELECT_DATABASE_BLOCKS) { row -> Triple(BlockId(row.text(0)), PageId(row.text(1)), row.text(2)) }
            .filter { isDatabaseBlockText(it.third) }
        val view = SqlStateView(executor)
        val savedViews = view.allSavedViews()
        if (blocks.none { holdsLegacyBoard(it.third) } && savedViews.none { isLegacyBoardConfig(it.config) }) return emptyList()
        val registry = TypeRegistry(view.allTypes(), view.allProperties())
        val typesByPage = HashMap<PageId, Set<TypeId>>()
        fun hostTypes(pageId: PageId): Set<TypeId> = typesByPage.getOrPut(pageId) {
            executor.queryBlocking(SELECT_PAGE_TYPE_IDS, listOf(SqlValue.Text(pageId.value))) { TypeId(it.text(0)) }.filter(registry::isActive).toSet()
        }
        val sources = blocks.map { (blockId, pageId, text) -> DatabaseBlockSource(blockId, text, hostTypes(pageId)) }
        return planBoardAdoptions(sources, savedViews, registry)
    }

    private const val SELECT_DATABASE_BLOCKS = "SELECT id, page_id, text FROM blocks WHERE deleted = 0 AND text LIKE '```hiki-database%' ORDER BY id"
    private const val SELECT_PAGE_TYPE_IDS = "SELECT type_id FROM type_memberships WHERE page_id = ? AND deleted = 0 ORDER BY type_id"
}
