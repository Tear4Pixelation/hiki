package io.hiki.server

import io.hiki.core.databases.DatabaseBlockSource
import io.hiki.core.databases.InlineFormulaBlockSource
import io.hiki.core.embeds.InlineFormulas
import io.hiki.core.databases.computedFormulaSites
import io.hiki.core.databases.isDatabaseBlockText
import io.hiki.core.databases.planRenameFollowUps
import io.hiki.core.databases.planSharedFieldFollowUps
import io.hiki.core.databases.pulledRenames
import io.hiki.core.databases.sharedFieldRenamesPossible
import io.hiki.core.model.BlockId
import io.hiki.core.model.EntityKind
import io.hiki.core.model.PageId
import io.hiki.core.model.TypeId
import io.hiki.core.operations.Change
import io.hiki.core.operations.RowWrite
import io.hiki.core.properties.TypeRegistry
import io.hiki.core.sql.SqlStateView
import io.hiki.core.sql.SqlValue

/**
 * Rename follow-ups planned by the server (docs/accounts.md A22, proposed (39)): a device plans the formula rewrites
 * of a type, property or choice rename over the targets it can see; the targets it can't see (formulas on hidden pages,
 * saved views and computed properties outside its closure) would stay broken. Right after an operation that renamed
 * something, the writer runs core's pure planners ([planRenameFollowUps], [planSharedFieldFollowUps], the D12 step-3
 * planners) over **every** formula site of the workspace and appends what they find as a server-authored operation in
 * the same commit, like a conflict copy. The planners touch only formulas that fail now and check after the rewrite, so
 * targets the author's device already rewrote are left alone, and every device that later runs its own step 3 finds
 * nothing to do (compare-and-set).
 */
internal object ServerRenameFollowUps {
    /** The follow-up changes for an operation that wrote [rowWrites]; empty if it renamed nothing. */
    suspend fun plan(executor: DriverSqlExecutor, rowWrites: List<RowWrite>): List<Change> {
        if (rowWrites.none { it.entityKind == EntityKind.Type || it.entityKind == EntityKind.Property }) return emptyList()
        val view = SqlStateView(executor)
        val registry = TypeRegistry(view.allTypes(), view.allProperties())
        val renames = pulledRenames(rowWrites, registry) ?: return emptyList()
        val typesByPage = HashMap<PageId, Set<TypeId>>()
        fun hostTypes(pageId: PageId): Set<TypeId> = typesByPage.getOrPut(pageId) {
            executor.queryBlocking(SELECT_PAGE_TYPE_IDS, listOf(SqlValue.Text(pageId.value))) { TypeId(it.text(0)) }.filter(registry::isActive).toSet()
        }
        val databaseBlocks = executor.queryBlocking(SELECT_DATABASE_BLOCKS) { row -> Triple(BlockId(row.text(0)), PageId(row.text(1)), row.text(2)) }
            .filter { isDatabaseBlockText(it.third) }
            .map { (blockId, pageId, text) -> DatabaseBlockSource(blockId, text, hostTypes(pageId)) }
        val inlineBlocks = executor.queryBlocking(SELECT_INLINE_FORMULA_BLOCKS) { row -> Triple(BlockId(row.text(0)), PageId(row.text(1)), row.text(2)) }
            .filter { (_, _, text) -> !isDatabaseBlockText(text) && InlineFormulas.of(text).isNotEmpty() }
            .map { (blockId, pageId, text) -> InlineFormulaBlockSource(blockId, text, hostTypes(pageId)) }
        val savedViews = view.allSavedViews()
        val shared = if (sharedFieldRenamesPossible(renames)) planSharedFieldFollowUps(databaseBlocks, savedViews, registry, renames) else emptyList()
        return planRenameFollowUps(
            databaseBlocks, registry, renames,
            inlineBlocks = inlineBlocks, savedViews = savedViews, computedSites = computedFormulaSites(registry),
        ) + shared
    }

    private const val SELECT_DATABASE_BLOCKS = "SELECT id, page_id, text FROM blocks WHERE deleted = 0 AND text LIKE '```hiki-database%' ORDER BY id"
    private const val SELECT_INLINE_FORMULA_BLOCKS = "SELECT id, page_id, text FROM blocks WHERE deleted = 0 AND instr(text, '{=') > 0 ORDER BY id"
    private const val SELECT_PAGE_TYPE_IDS = "SELECT type_id FROM type_memberships WHERE page_id = ? AND deleted = 0 ORDER BY type_id"
}
