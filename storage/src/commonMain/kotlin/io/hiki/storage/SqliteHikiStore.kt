package io.hiki.storage

import androidx.sqlite.SQLiteDriver
import androidx.sqlite.async.open
import io.hiki.core.databases.DatabaseBlockSource
import io.hiki.core.databases.SavedViewId
import io.hiki.core.databases.SavedViewSummary
import io.hiki.core.databases.SavedViewUse
import io.hiki.core.databases.searchSavedViews
import io.hiki.core.databases.summarizeSavedViews
import io.hiki.core.model.SavedView
import io.hiki.core.databases.InlineFormulaBlockSource
import io.hiki.core.databases.ViewSlotId
import io.hiki.core.databases.isDatabaseBlockText
import io.hiki.core.embeds.InlineFormulas
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.DeviceId
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.model.PagePreviewOverride
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.TypeDefinition
import io.hiki.core.model.TypeId
import io.hiki.core.model.TypeMembership
import io.hiki.core.model.ValuePath
import io.hiki.core.model.descriptionPageIdOf
import io.hiki.core.operations.StateView
import io.hiki.core.properties.RemovePropertyPreview
import io.hiki.core.properties.TypeDuplication
import io.hiki.core.properties.duplicateTypeName
import io.hiki.core.properties.planDuplicateType
import io.hiki.core.properties.previewRemoveProperty
import io.hiki.core.properties.PageProperties
import io.hiki.core.properties.OwnElementTally
import io.hiki.core.properties.OwnValueTally
import io.hiki.core.properties.PropertyUsage
import io.hiki.core.properties.TypeDeletionPreview
import io.hiki.core.properties.previewTypeDeletion
import io.hiki.core.properties.collectPropertyUsage
import io.hiki.core.sql.RowSql
import io.hiki.core.sql.SqlExecutor
import io.hiki.core.sql.SqlValue
import io.hiki.core.properties.PagePreview
import io.hiki.core.properties.resolvePreview
import io.hiki.core.properties.TypeInstance
import io.hiki.core.properties.TypeRegistry
import io.hiki.core.properties.findInstances
import io.hiki.core.properties.resolvePageProperties
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.sql.SqlStateView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlin.time.Clock

/**
 * [HikiStore] on top of androidx.sqlite. One implementation for all platforms: only the [SQLiteDriver] differs
 * (bundled native SQLite on desktop/Android, a Web Worker on web).
 */
class SqliteHikiStore private constructor(
    private val database: ClientDatabase,
    override val deviceId: DeviceId,
    override val isPersistent: Boolean,
    override val warning: String?,
    private val writerScope: CoroutineScope,
    clock: Clock,
    private val afterClose: suspend () -> Unit,
    initialTextClock: Long = 0,
) : HikiStore {
    override val writer: LocalOperationWriter = LocalOperationWriter(database, deviceId, writerScope, clock, initialTextClock)

    override val stateView: StateView = LockedStateView(database)

    /** The storage side of [SyncClient]. */
    val syncStorage: SyncStorage = SyncStorage(database, writer)

    /**
     * Stages a workspace's first feed in the database's own worker (web only, docs/web-load-perf.md P1); null elsewhere.
     * Set by the opener before the session's sync starts.
     */
    var feedStager: FeedStager? = null

    /** This device's file cache (images in pages, docs/images.md §5); [io.hiki.storage.files.ClientFiles] builds on it. */
    val files: io.hiki.storage.files.ClientFileCache = io.hiki.storage.files.ClientFileCache(database, { clock.now().toEpochMilliseconds() })

    override suspend fun loadAllPages(): List<Page> {
        currentPreload()?.let { preload -> preload.pages?.let { pages -> preload.pages = null; return pages } }
        return database.read { executor -> executor.query(RowSql.SELECT_ALL_WORKSPACE_PAGES, readRow = RowSql::readPage) }
    }

    override suspend fun loadBlocks(pageId: PageId): List<Block> {
        currentPreload()?.takeIf { it.pageId == pageId }?.let { preload -> preload.blocks?.let { blocks -> preload.blocks = null; return blocks } }
        return database.read { SqlStateView(it).visibleBlocks(pageId) }
    }

    /** The page tree and one page's blocks read ahead ([preloadTree]), each handed out once while nothing was written. */
    private class Preload(val transactionCount: Long, var pages: List<Page>?, val pageId: PageId?, var blocks: List<Block>?)

    private var preload: Preload? = null

    private fun currentPreload(): Preload? {
        val current = preload ?: return null
        if (current.transactionCount == database.transactionCount && (current.pages != null || current.blocks != null)) return current
        preload = null
        return null
    }

    /**
     * Reads the page tree and the blocks of [firstPageId] (if it is a live page, else the first top-level page) ahead,
     * so the session's first [loadAllPages] and that page's [loadBlocks] answer from memory (the web start prepares the
     * remembered workspace this way while it checks the account, docs/web-load-perf.md P7). Any write before that drops
     * them: they are handed out only while they are what the database holds.
     */
    suspend fun preloadTree(firstPageId: PageId?) {
        preload = null
        val transactionsBefore = database.transactionCount
        val pages = loadAllPages()
        val live = pages.filter { !it.deleted }
        val pageId = firstPageId?.takeIf { id -> live.any { it.id == id } }
            ?: live.filter { it.parentId == null }.minWithOrNull(compareBy({ it.position.key }, { it.id.value }))?.id
        val blocks = pageId?.let { loadBlocks(it) }
        preload = Preload(transactionsBefore, pages, pageId, blocks)
    }

    override suspend fun searchPages(query: String, inTitles: Boolean, inContent: Boolean): PageSearchHits =
        database.read { executor -> PageSearch.search(executor, query, inTitles, inContent) }

    override suspend fun searchPages(request: PageSearchRequest): PageSearchResult =
        database.read { executor -> PageSearch.search(executor, request) }

    override suspend fun pendingOperationCount(): Int =
        database.read { executor -> executor.query(ClientSql.COUNT_OUTBOX) { it.long(0) }.single().toInt() }

    /**
     * Iterations (docs/iterations.md §7.4): the cached snapshot JSON of [iterationId] when its [manifestHash] still
     * matches (as fetched for this device's reader, already redacted), marking it used; null if not cached.
     */
    suspend fun cachedIteration(iterationId: String, manifestHash: String, now: Long): String? = database.transaction { executor ->
        val text = executor.query(
            "SELECT snapshot FROM iteration_cache WHERE iteration_id = ? AND manifest_hash = ?",
            listOf(SqlValue.Text(iterationId), SqlValue.Text(manifestHash)),
        ) { it.text(0) }.firstOrNull()
        if (text != null) executor.execute("UPDATE iteration_cache SET last_used = ? WHERE iteration_id = ?", listOf(SqlValue.Integer(now), SqlValue.Text(iterationId)))
        text
    }

    /** The ids of cached iterations among [iterationIds] (the list's "available offline"). */
    suspend fun cachedIterationIds(pageId: PageId): Set<String> = database.read { executor ->
        executor.query("SELECT iteration_id FROM iteration_cache WHERE page_id = ?", listOf(SqlValue.Text(pageId.value))) { it.text(0) }.toSet()
    }

    /** Caches a fetched snapshot, then drops the least recently used ones beyond [maxBytes] in all. */
    suspend fun cacheIteration(iterationId: String, pageId: PageId, manifestHash: String, snapshot: String, now: Long, maxBytes: Long) = database.transaction { executor ->
        executor.execute(
            "INSERT OR REPLACE INTO iteration_cache(iteration_id, page_id, manifest_hash, snapshot, bytes, fetched_at, last_used) VALUES (?, ?, ?, ?, ?, ?, ?)",
            listOf(
                SqlValue.Text(iterationId), SqlValue.Text(pageId.value), SqlValue.Text(manifestHash), SqlValue.Text(snapshot),
                SqlValue.Integer(snapshot.length.toLong()), SqlValue.Integer(now), SqlValue.Integer(now),
            ),
        )
        var total = executor.query("SELECT COALESCE(SUM(bytes), 0) FROM iteration_cache") { it.long(0) }.single()
        if (total <= maxBytes) return@transaction
        val oldest = executor.query("SELECT iteration_id, bytes FROM iteration_cache ORDER BY last_used") { it.text(0) to it.long(1) }
        for ((id, bytes) in oldest) {
            if (total <= maxBytes || id == iterationId) break
            executor.execute("DELETE FROM iteration_cache WHERE iteration_id = ?", listOf(SqlValue.Text(id)))
            total -= bytes
        }
    }

    /** Every page including deleted ones and the types' description pages; for tests and diagnostics. */
    suspend fun loadEveryPage(): List<Page> = database.read { SqlStateView(it).allPages() }

    /** Every comment thread and comment, deleted ones included (docs/comments.md §7). For tests and diagnostics. */
    suspend fun loadAllComments(): Pair<List<io.hiki.core.model.CommentThreadRow>, List<io.hiki.core.model.CommentRow>> =
        database.read { executor -> SqlStateView(executor).let { view -> view.allCommentThreads() to view.allComments() } }

    /** Every block including deleted ones; for tests and diagnostics, never on a large workspace's hot path. */
    suspend fun loadAllBlocks(): List<Block> = database.read { SqlStateView(it).allBlocks() }

    /** Every type and property definition, including deleted ones (docs/properties.md §1.1; there are few). */
    suspend fun loadTypeRegistry(): TypeRegistry = database.read { executor ->
        val view = SqlStateView(executor)
        TypeRegistry(view.allTypes(), view.allProperties())
    }

    /** A page's properties as it shows them: entries, completeness per type, strays (docs/properties.md §1.4, §1.5). */
    suspend fun loadPageProperties(pageId: PageId): PageProperties = database.read { executor ->
        val view = SqlStateView(executor)
        resolvePageProperties(pageId, view.membershipsOfPage(pageId), view.valuesOfPage(pageId), TypeRegistry(view.allTypes(), view.allProperties()))
    }

    /**
     * The collapsed properties view of a page (ui-properties.md B3): per type its preview properties, then the own
     * properties this page previews, with values resolved as in [loadPageProperties]. One read.
     */
    suspend fun loadPagePreview(pageId: PageId): PagePreview = database.read { executor ->
        val view = SqlStateView(executor)
        val registry = TypeRegistry(view.allTypes(), view.allProperties())
        val properties = resolvePageProperties(pageId, view.membershipsOfPage(pageId), view.valuesOfPage(pageId), registry)
        resolvePreview(properties, view.previewOverridesOfPage(pageId), registry)
    }

    /**
     * What "+ Add property" needs (ui-properties.md B5), in one read: own property names used on live pages with their
     * usual value type, and own values per dropdown entry. Load it once when the add row opens, then filter with
     * [io.hiki.core.properties.suggestPropertyNames] and rank with [io.hiki.core.properties.rankTypeChoices] in memory.
     */
    suspend fun loadPropertyUsage(): PropertyUsage = database.read { executor ->
        val values = executor.query(RowSql.SELECT_OWN_VALUE_TALLIES) { row ->
            OwnValueTally(row.text(0), row.text(1), row.textOrNull(2)?.let(::TypeId), row.long(3).toInt())
        }
        val elements = executor.query(RowSql.SELECT_OWN_ELEMENT_TALLIES) { row ->
            OwnElementTally(row.text(0), row.text(1), row.long(2).toInt())
        }
        collectPropertyUsage(values, elements)
    }

    /**
     * Whether [pageId]'s properties are expanded on this device (ui-properties.md B6; default collapsed). Local UI
     * state: never synced, not an operation, not undoable.
     */
    suspend fun isPropertiesExpanded(pageId: PageId): Boolean = database.read { executor ->
        executor.query(ClientSql.SELECT_PROPERTIES_EXPANDED, listOf(SqlValue.Text(pageId.value))) { it.boolean(0) }.firstOrNull() ?: false
    }

    /** The pages whose properties are expanded on this device (to load the state for many pages at once). */
    suspend fun expandedPropertiesPages(): Set<PageId> = database.read { executor ->
        executor.query(ClientSql.SELECT_EXPANDED_PAGES) { PageId(it.text(0)) }.toSet()
    }

    /** Remembers [pageId]'s expanded state on this device; collapsed (the default) stores nothing. */
    suspend fun setPropertiesExpanded(pageId: PageId, expanded: Boolean) = database.transaction { executor ->
        if (expanded) {
            executor.execute(ClientSql.UPSERT_PROPERTIES_EXPANDED, listOf(SqlValue.Text(pageId.value)))
        } else {
            executor.execute(ClientSql.DELETE_PAGE_STATE, listOf(SqlValue.Text(pageId.value)))
        }
    }

    /**
     * The view slot shown in database block [blockId] on this device (docs/databases.md D1.2, proposed 4); null: never
     * chosen here, show the first live slot. Local UI state: never synced, not an operation, not undoable.
     */
    suspend fun activeSlot(blockId: BlockId): ViewSlotId? = database.read { executor ->
        executor.query(ClientSql.SELECT_ACTIVE_SLOT, listOf(SqlValue.Text(blockId.value))) { it.textOrNull(0) }.firstOrNull()?.let(::ViewSlotId)
    }

    /** A read on the client database for the database engine's loads (docs/databases.md D4.2). */
    internal suspend fun <Result> read(body: suspend (SqlExecutor) -> Result): Result = database.read(body)

    /** Remembers the view slot shown in [blockId] on this device. */
    suspend fun setActiveSlot(blockId: BlockId, slotId: ViewSlotId) = database.transaction { executor ->
        executor.execute(ClientSql.UPSERT_ACTIVE_SLOT, listOf(SqlValue.Text(blockId.value), SqlValue.Text(slotId.value)))
    }

    /**
     * Every database block that isn't deleted (trashed pages included, so restoring one brings back working code), with
     * its page's active types: what a rename's formula rewrite looks at (D12, [planFormulaRewrites]). Scans the block
     * text by its fence (`LIKE '```hiki-database%'`), like "used on N pages" (D11.3).
     */
    suspend fun loadDatabaseBlocks(): List<DatabaseBlockSource> = database.read { executor ->
        val view = SqlStateView(executor)
        val registry = TypeRegistry(view.allTypes(), view.allProperties())
        val blocks = executor.query(ClientSql.SELECT_DATABASE_BLOCKS) { row -> Triple(BlockId(row.text(0)), PageId(row.text(1)), row.text(2)) }
        val typesByPage = HashMap<PageId, Set<TypeId>>()
        blocks.filter { isDatabaseBlockText(it.third) }.map { (blockId, pageId, text) ->
            val hostTypes = typesByPage.getOrPut(pageId) {
                executor.query(ClientSql.SELECT_PAGE_TYPE_IDS, listOf(SqlValue.Text(pageId.value))) { TypeId(it.text(0)) }.filter(registry::isActive).toSet()
            }
            DatabaseBlockSource(blockId, text, hostTypes)
        }
    }

    /**
     * The live embed blocks of this replica that may embed [pageId] (their text names it; docs/embeds.md §6.2): the
     * source page's "Embedded in" bracket parses them ([io.hiki.core.embeds.EmbeddedIn]). Only rows this device holds,
     * so only embedding pages its user can see.
     */
    suspend fun loadEmbedBlocksOf(pageId: PageId): List<io.hiki.core.model.Block> = database.read { executor ->
        executor.query(ClientSql.SELECT_EMBED_BLOCKS_MENTIONING, listOf(SqlValue.Text(pageId.value)), io.hiki.core.sql.RowSql::readBlock)
    }

    // ---- Saved views (docs/databases.md D11.3; G2: "Manage saved views…", Ctrl+K) ----

    /**
     * Every saved view for the "Manage saved views…" dialog and the "Insert saved view ▸" submenu, by name, each with
     * where it is used ("Used on N pages" = [SavedViewSummary.pageCount]); deleted ones only with [includeDeleted]
     * (to offer Restore). One read: the saved views plus one scan of the live database blocks (proposed 37).
     */
    suspend fun loadSavedViews(includeDeleted: Boolean = false): List<SavedViewSummary> = database.read { executor ->
        val view = SqlStateView(executor)
        summarizeSavedViews(view.allSavedViews(), SavedViewQueries.uses(executor, view, mentioning = null), includeDeleted)
    }

    /** One saved view (deleted ones included; null: none here). [savedViewState] turns it into what a block shows. */
    suspend fun loadSavedView(savedViewId: SavedViewId): SavedView? = database.read { SqlStateView(it).savedView(savedViewId) }

    /** The saved views [ids] (deleted ones included), for resolving a block's saved slots ([resolveSlots]). */
    suspend fun loadSavedViews(ids: Collection<SavedViewId>): Map<SavedViewId, SavedView> = database.read { executor ->
        val view = SqlStateView(executor)
        ids.toSet().mapNotNull { id -> view.savedView(id)?.let { id to it } }.toMap()
    }

    /**
     * Where [savedViewId] is used (D11.3): one entry per live database block on a visible page showing it, by page
     * title. "Used on N pages ▸", the settings dialog's "changes apply on 2 pages (Physics, Maths)" and the delete
     * confirmation's page names; `distinctBy { it.pageId }` for pages.
     */
    suspend fun savedViewUsage(savedViewId: SavedViewId): List<SavedViewUse> = database.read { executor ->
        SavedViewQueries.uses(executor, SqlStateView(executor), mentioning = savedViewId)[savedViewId].orEmpty()
    }

    /** Ctrl+K (G2): live saved views whose name contains [query], best first. */
    suspend fun searchSavedViews(query: String, limit: Int = 20): List<SavedViewSummary> =
        if (query.isBlank()) emptyList() else searchSavedViews(loadSavedViews(), query, limit)

    /** Every saved view, including deleted ones; also the input of [planSavedViewFormulaRewrites] on a rename. */
    suspend fun loadAllSavedViews(): List<SavedView> = database.read { SqlStateView(it).allSavedViews() }

    /**
     * Every live text block holding inline formulas (D9), with its page's active types (`this`): what a rename's
     * rewrite of inline formulas looks at ([io.hiki.core.databases.planInlineFormulaRewrites]); [ids] narrows it (the
     * reference index's candidates). Scans for `{=` like [loadDatabaseBlocks] scans for the fence.
     */
    suspend fun loadInlineFormulaBlocks(ids: Set<BlockId>? = null): List<InlineFormulaBlockSource> = database.read { executor ->
        val view = SqlStateView(executor)
        val registry = TypeRegistry(view.allTypes(), view.allProperties())
        val blocks = executor.query(ClientSql.SELECT_INLINE_FORMULA_BLOCKS) { row -> Triple(BlockId(row.text(0)), PageId(row.text(1)), row.text(2)) }
        val typesByPage = HashMap<PageId, Set<TypeId>>()
        blocks.filter { (blockId, _, text) -> (ids == null || blockId in ids) && !isDatabaseBlockText(text) && InlineFormulas.of(text).isNotEmpty() }
            .map { (blockId, pageId, text) ->
                val hostTypes = typesByPage.getOrPut(pageId) {
                    executor.query(ClientSql.SELECT_PAGE_TYPE_IDS, listOf(SqlValue.Text(pageId.value))) { TypeId(it.text(0)) }.filter(registry::isActive).toSet()
                }
                InlineFormulaBlockSource(blockId, text, hostTypes)
            }
    }

    /** The id and text of every live block that may hold a formula: what G20's reference index is built from. */
    suspend fun loadFormulaBlockTexts(): List<Pair<BlockId, String>> = database.read { executor ->
        executor.query(ClientSql.SELECT_FORMULA_BLOCKS) { row -> BlockId(row.text(0)) to row.text(1) }
    }

    /** What deleting [typeId] would affect, for its dialog (docs/properties.md §2.5), in one read. */
    suspend fun previewTypeDeletion(typeId: TypeId): TypeDeletionPreview = database.read { executor ->
        val view = SqlStateView(executor)
        previewTypeDeletion(view, TypeRegistry(view.allTypes(), view.allProperties()), typeId)
    }

    // ---- The type editor (ui-types.md T1–T6) ----

    /**
     * [typeId]'s hidden description page (T1), or null if its description was never written. Its blocks load with
     * [loadBlocks] (`descriptionPageIdOf(typeId)`), whether or not the page row is marked deleted (only an undo of its
     * creation does that). Before the first block change, put [io.hiki.core.properties.planDescriptionPage]'s changes
     * in the same operation.
     */
    suspend fun loadTypeDescriptionPage(typeId: TypeId): Page? = database.read { SqlStateView(it).page(descriptionPageIdOf(typeId)) }

    /**
     * The Types overview and the search's type rows (T2), in one read: every live type, alphabetical, with its icon,
     * property count, live pages, incomplete pages and the first line of its description.
     */
    suspend fun loadTypeSummaries(): List<TypeSummary> = database.read { executor ->
        val view = SqlStateView(executor)
        TypeEditorQueries.typeSummaries(executor, TypeRegistry(view.allTypes(), view.allProperties()))
    }

    /** A type screen's "Used by" (T3): the live pages implementing [typeId], by title, each with its completeness. */
    suspend fun pagesOfType(typeId: TypeId): List<TypePage> = database.read { executor ->
        val view = SqlStateView(executor)
        TypeEditorQueries.pagesOfType(executor, TypeRegistry(view.allTypes(), view.allProperties()), typeId)
    }

    /** The remove-property dialog's count (T4): what "Delete values" would delete, by the same function as apply. */
    suspend fun previewRemoveProperty(propertyId: PropertyId): RemovePropertyPreview =
        database.read { previewRemoveProperty(SqlStateView(it), propertyId) }

    /**
     * ⋮ → Duplicate (T5) in one read: the operation creating a copy of [typeId] called [newName] (default "Book copy",
     * "Book copy 2", …), with its properties and description. Null if it would not fit one operation (see
     * [io.hiki.core.properties.planDuplicateType]). Submit `changes` as one operation and open `typeId`.
     */
    suspend fun planDuplicateType(typeId: TypeId, newName: String? = null): TypeDuplication? = database.read { executor ->
        val view = SqlStateView(executor)
        val registry = TypeRegistry(view.allTypes(), view.allProperties())
        val type = registry.type(typeId) ?: throw IllegalArgumentException("unknown type $typeId")
        planDuplicateType(registry, typeId, newName ?: registry.duplicateTypeName(type.name), view.page(descriptionPageIdOf(typeId)))
    }

    /** Every instance of [typeId] with its completeness (docs/properties.md §1.6), in one read. */
    suspend fun findInstances(typeId: TypeId): List<TypeInstance> = database.read { executor -> findInstances(SqlStateView(executor), typeId) }

    /** Every membership, including deleted ones; for tests and diagnostics. */
    suspend fun loadAllMemberships(): List<TypeMembership> = database.read { SqlStateView(it).allMemberships() }

    /** Every preview override, including removed ones; for tests and diagnostics. */
    suspend fun loadAllPreviews(): List<PagePreviewOverride> = database.read { SqlStateView(it).allPreviews() }

    /** Every value row, including deleted ones; for tests and diagnostics, never on a hot path. */
    suspend fun loadAllValues(): List<PropertyValueRow> = database.read { SqlStateView(it).allValues() }

    override suspend fun awaitIdle() = writer.awaitIdle()

    override suspend fun close() {
        writer.close()
        writerScope.cancel()
        try {
            database.close()
        } finally {
            afterClose()
        }
    }

    companion object {
        /** The schema version this build writes. */
        val schemaVersion: Int get() = ClientMigrations.currentVersion

        /**
         * Opens (and creates or migrates) the database [fileName]. Throws [StoreIntegrityException] if
         * `PRAGMA quick_check` fails and [NewerSchemaException] if a newer app wrote it. [afterClose] runs after the
         * database is closed (the web store terminates its worker there). [writerContext]: where the single writer runs;
         * tests that drive several stores on one virtual-time scheduler pass its dispatcher (deterministic interleaving).
         */
        suspend fun open(
            driver: SQLiteDriver,
            fileName: String,
            isPersistent: Boolean = true,
            warning: String? = null,
            clock: Clock = Clock.System,
            afterClose: suspend () -> Unit = {},
            writerContext: kotlin.coroutines.CoroutineContext = Dispatchers.Default,
        ): SqliteHikiStore {
            val database = ClientDatabase(driver.open(fileName))
            val (deviceId, textClock) = try {
                val prepared = database.prepare(clock.now().toEpochMilliseconds())
                prepared to (database.read { ClientSql.deviceValue(it, ClientSql.NEXT_TEXT_CLOCK_KEY) }?.toLongOrNull() ?: 0L)
            } catch (failure: Throwable) {
                database.close()
                throw failure
            }
            val writerScope = CoroutineScope(SupervisorJob() + writerContext)
            return SqliteHikiStore(database, deviceId, isPersistent, warning, writerScope, clock, afterClose, textClock)
        }
    }
}

/** [SqlStateView] where every call takes the database lock, for use outside the writer. */
private class LockedStateView(private val database: ClientDatabase) : StateView {
    override suspend fun page(pageId: PageId): Page? = database.read { SqlStateView(it).page(pageId) }

    override suspend fun block(blockId: BlockId): Block? = database.read { SqlStateView(it).block(blockId) }

    override suspend fun parentChain(pageId: PageId): List<PageId> = database.read { SqlStateView(it).parentChain(pageId) }

    override suspend fun childPages(parentId: PageId?): List<Page> = database.read { SqlStateView(it).childPages(parentId) }

    override suspend fun blocksOfPage(pageId: PageId): List<Block> = database.read { SqlStateView(it).blocksOfPage(pageId) }

    override suspend fun nextSiblingPosition(blockId: BlockId): FractionalIndex? =
        database.read { SqlStateView(it).nextSiblingPosition(blockId) }

    override suspend fun type(typeId: TypeId): TypeDefinition? = database.read { SqlStateView(it).type(typeId) }

    override suspend fun property(propertyId: PropertyId): PropertyDefinition? =
        database.read { SqlStateView(it).property(propertyId) }

    override suspend fun membership(pageId: PageId, typeId: TypeId): TypeMembership? =
        database.read { SqlStateView(it).membership(pageId, typeId) }

    override suspend fun value(pageId: PageId, path: ValuePath): PropertyValueRow? =
        database.read { SqlStateView(it).value(pageId, path) }

    override suspend fun valuesMarked(mark: String): List<PropertyValueRow> = database.read { SqlStateView(it).valuesMarked(mark) }

    override suspend fun propertiesOfType(typeId: TypeId): List<PropertyDefinition> =
        database.read { SqlStateView(it).propertiesOfType(typeId) }

    override suspend fun membershipsOfPage(pageId: PageId): List<TypeMembership> =
        database.read { SqlStateView(it).membershipsOfPage(pageId) }

    override suspend fun activeMembershipsOfType(typeId: TypeId): List<TypeMembership> =
        database.read { SqlStateView(it).activeMembershipsOfType(typeId) }

    override suspend fun liveInstancesOf(typeId: TypeId): List<PropertyValueRow> =
        database.read { SqlStateView(it).liveInstancesOf(typeId) }

    override suspend fun valuesOfPage(pageId: PageId): List<PropertyValueRow> =
        database.read { SqlStateView(it).valuesOfPage(pageId) }

    override suspend fun previewOverride(pageId: PageId, path: ValuePath): PagePreviewOverride? =
        database.read { SqlStateView(it).previewOverride(pageId, path) }

    override suspend fun previewOverridesOfPage(pageId: PageId): List<PagePreviewOverride> =
        database.read { SqlStateView(it).previewOverridesOfPage(pageId) }

    override suspend fun savedView(savedViewId: SavedViewId): SavedView? = database.read { SqlStateView(it).savedView(savedViewId) }

    override suspend fun commentThread(threadId: io.hiki.core.comments.ThreadId): io.hiki.core.model.CommentThreadRow? =
        database.read { SqlStateView(it).commentThread(threadId) }

    override suspend fun comment(commentId: io.hiki.core.comments.CommentId): io.hiki.core.model.CommentRow? =
        database.read { SqlStateView(it).comment(commentId) }

    override suspend fun commentsOfThread(threadId: io.hiki.core.comments.ThreadId): List<io.hiki.core.model.CommentRow> =
        database.read { SqlStateView(it).commentsOfThread(threadId) }

    override suspend fun commentThreadsOfPage(pageId: PageId): List<io.hiki.core.model.CommentThreadRow> =
        database.read { SqlStateView(it).commentThreadsOfPage(pageId) }

    // Iterations (docs/iterations.md §7.4): without these the client's list read the interface's empty defaults.
    override suspend fun pageIteration(iterationId: io.hiki.core.iterations.IterationId): io.hiki.core.model.PageIterationRow? =
        database.read { SqlStateView(it).pageIteration(iterationId) }

    override suspend fun pageIterationsOfPage(pageId: PageId): List<io.hiki.core.model.PageIterationRow> =
        database.read { SqlStateView(it).pageIterationsOfPage(pageId) }
}
