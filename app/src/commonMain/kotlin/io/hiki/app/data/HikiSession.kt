package io.hiki.app.data

import io.hiki.app.editor.HikiEditorStore
import io.hiki.app.editor.HistoryArea
import io.hiki.app.editor.PageEditing
import io.hiki.app.properties.StorePageProperties
import io.hiki.app.search.PageSearchSource
import io.hiki.app.search.StorePageSearchSource
import io.hiki.app.sidebar.PageTreeEdits
import io.hiki.app.sidebar.SidebarController
import io.hiki.app.sync.SessionSync
import io.hiki.app.sync.SyncTarget
import io.hiki.storage.HikiStore
import io.hiki.storage.SqliteHikiStore
import io.hiki.core.operations.UndoManager
import io.hiki.storage.SyncTransport
import io.hiki.app.sidebar.HistoryOutcome
import io.hiki.app.types.StoreTypeEditorSource
import io.hiki.app.types.TypeEditing
import io.hiki.app.types.TypeEditorHost
import io.hiki.core.model.OperationId
import io.hiki.core.operations.Change
import io.hiki.storage.SubmitResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * One open local workspace: the store, the sidebar's store-backed page tree, the local settings, the
 * sidebar controller and sync. Platforms open one per process (web: per tab that owns the database) and keep
 * it across UI recreation (Android configuration changes).
 */
class HikiSession private constructor(
    val store: HikiStore,
    val pageTree: StorePageTreeStore,
    val settings: PersistedSidebarLocalSettings,
    val controller: SidebarController,
    val sync: SessionSync,
    /** The page editors (M5); they share the page tree's [UndoManager], one undo scope per page. */
    val editing: PageEditing,
    /** Search's local state (scope, recently opened pages) and its engine over the local store. */
    val searchSettings: SearchLocalSettings,
    val search: PageSearchSource,
    /** The type editor (hiki/docs/ui-types.md); null without a SQLite store. Its changes are workspace undo steps. */
    val types: TypeEditing?,
    private val sessionScope: CoroutineScope,
    /** The databases' query engine (D4.7); null without a SQLite store. */
    private val databaseEngine: io.hiki.storage.databases.DatabaseEngine? = null,
) {
    /**
     * The storage warning the app shows at start, or null: only when data is lost on reload (no OPFS).
     * "The browser did not grant persistent storage" is not shown: browsers deny `persist()` to most sites
     * that are not installed or bookmarked, data is still saved, and a snackbar on every start would be noise.
     */
    val warning: String? get() = store.warning?.takeIf { !store.isPersistent }

    /** True while local writes are queued or typed text waits for its debounced write (web: prompt before unload). */
    val hasUnflushedWrites: Boolean get() = store.writer.queueSize.value > 0 || editing.hasPendingText

    /**
     * Waits until every queued write is committed (docs/operations.md §5.3): the open editor emits its pending
     * text edit first, then the store drains.
     */
    suspend fun flush() {
        editing.flush()
        store.awaitIdle()
    }

    /** [flush], giving up after [timeoutMillis] (window close must not hang). True if everything was written. */
    suspend fun flush(timeoutMillis: Long): Boolean = withTimeoutOrNull(timeoutMillis) { flush() } != null

    /**
     * The page export (docs/export.md) over this session's store and query engine: database views, computed values
     * and inline formulas as the app shows them; pending edits are written first (at most 5 s). [math] renders
     * formulas for HTML and PDF (null: they export as LaTeX source). See [io.hiki.app.export.rememberPageExporter].
     */
    fun pageExporter(math: io.hiki.app.export.ExportMathRenderer? = null): io.hiki.app.export.PageExporter {
        val sqlite = store as? SqliteHikiStore
        val engine = databaseEngine
        val builder = io.hiki.app.export.ExportPageBuilder(
            pages = store.stateView,
            databases = if (sqlite != null && engine != null) io.hiki.app.databases.StoreDatabaseBackend(sqlite, engine) else null,
            properties = sqlite?.let { StorePageProperties(it, engine) },
            fileName = ::fileName,
        )
        return io.hiki.app.export.PageExporter(builder, math, beforeExport = { flush(EXPORT_FLUSH_TIMEOUT_MILLIS) }, images = editing.images)
    }

    /** The current name of file [fileId] as this device knows it, or null. */
    private fun fileName(fileId: io.hiki.core.files.FileId): String? = editing.files?.files?.known?.value?.get(fileId)?.name?.ifEmpty { null }

    /**
     * Iterations (docs/iterations.md §4): this session's view engine as a frozen-row source, for
     * [io.hiki.app.iterations.StoreIterationsBackend]'s `localRows` (the Now row's row changes from local data); null
     * without a SQLite store.
     */
    fun iterationFrozenRows(): io.hiki.core.iterations.SnapshotCapture.FrozenRowSource? {
        val sqlite = store as? SqliteHikiStore ?: return null
        val engine = databaseEngine ?: return null
        return io.hiki.app.iterations.StoreIterationsBackend.localFrozenRows(sqlite, engine)
    }

    /**
     * The publish gatherer (docs/publish.md §2.1) over this session's store and query engine, the same resolution as
     * [pageExporter]; [math] renders the formulas MathML can't express (null: they stay LaTeX source on the site).
     */
    fun publishGatherer(math: io.hiki.app.export.ExportMathRenderer?, workspaceName: String): io.hiki.app.publish.PublishGatherer {
        val sqlite = store as? SqliteHikiStore
        val engine = databaseEngine
        val builder = io.hiki.app.export.ExportPageBuilder(
            pages = store.stateView,
            databases = if (sqlite != null && engine != null) io.hiki.app.databases.StoreDatabaseBackend(sqlite, engine) else null,
            properties = sqlite?.let { StorePageProperties(it, engine) },
            fileName = ::fileName,
        )
        return io.hiki.app.publish.ExportPublishGatherer(builder, store.stateView, math, workspaceName) { flush(EXPORT_FLUSH_TIMEOUT_MILLIS) }
    }

    /**
     * Writes the editor's pending text, stops the editors and sync, stops the session's coroutines and waits for them,
     * then closes the database.
     *
     * The order matters: the session's readers (the page tree, search, the sidebar, the database engine, the type
     * editor) read the store until they are cancelled, and one still running after [HikiStore.close] fails with an
     * [IllegalStateException] ("The store is closed"), uncaught on a worker thread. So the scope is cancelled and
     * joined first, and the store closes last. If the close itself is cancelled (a timeout) before the join ends, the
     * scope is still cancelled and the store still closed: a reader that is being cancelled then stops quietly
     * (ClientDatabase turns its read into a cancellation).
     */
    suspend fun close() {
        val sessionJob = sessionScope.coroutineContext.job
        try {
            editing.flush()
            editing.cancelAll()
            sync.stop()
            sessionJob.cancelAndJoin()
        } finally {
            sessionJob.cancel()
            databaseEngine?.close()
            store.close()
        }
    }

    companion object {
        /** How long an export waits for pending edits to be written before it reads the store anyway. */
        private const val EXPORT_FLUSH_TIMEOUT_MILLIS = 5_000L

        /**
         * Opens a session on [store]: seeds the welcome pages into an empty database, loads the page tree,
         * restores the last opened page and starts syncing with [syncTarget] (null: local only). [uiScope] runs
         * on the UI thread (the sidebar's actions).
         *
         * With a sync target, a device that has never synced waits for its first sync before seeding: the
         * server may already hold the workspace (another device), and a second welcome tree would be synced
         * into it. Only a workspace that is still empty after the first sync gets the welcome pages.
         */
        suspend fun open(
            store: HikiStore,
            localStorage: KeyValueStorage,
            uiScope: CoroutineScope,
            syncTarget: SyncTarget? = null,
            /** Tests: a transport to use instead of HTTP to [syncTarget]. */
            syncTransport: SyncTransport? = null,
        ): HikiSession {
            val sessionScope = CoroutineScope(uiScope.coroutineContext + SupervisorJob(uiScope.coroutineContext[Job]))
            val sqliteStore = store as? SqliteHikiStore
            val syncsWithServer = syncTarget != null && sqliteStore != null
            val hasSyncedBefore = sqliteStore != null && sqliteStore.syncStorage.syncState().workspaceId != null
            if (!syncsWithServer) WelcomePages.seedIfEmpty(store)
            val settings = PersistedSidebarLocalSettings(localStorage)
            // One undo manager for the page tree (workspace scope) and the editors (a scope per page), so a
            // rejected operation prunes whichever group holds it.
            val undoManager = UndoManager()
            // A21 purge (M8.3): undo groups that name rows the device lost access to are dropped with them (G29).
            if (sqliteStore != null) {
                sessionScope.launch {
                    sqliteStore.writer.events.collect { event ->
                        if (event is io.hiki.storage.StoreEvent.Rebased && event.removedIds.isNotEmpty()) undoManager.dropGroupsMentioning(event.removedIds)
                    }
                }
            }
            val pageTree = StorePageTreeStore.open(store, LocalPinnedPages(localStorage), sessionScope, undoManager)
            io.hiki.app.StartupMarks.mark("tree-loaded")
            // The databases' query engine (D4.7): one per session, follows renames after a rebase (D12.3).
            val databaseEngine = sqliteStore?.let { io.hiki.app.databases.startDatabaseEngine(it, sessionScope) }
            val editing = PageEditing(
                HikiEditorStore(store),
                undoManager,
                sessionScope,
                pageTitle = pageTree::titleOf,
                subpagePosition = pageTree::appendPosition,
                titlePreview = pageTree::previewTitle,
                propertiesBackend = sqliteStore?.let { StorePageProperties(it, databaseEngine) },
                databaseBackend = sqliteStore?.let { sqlite -> databaseEngine?.let { engine -> io.hiki.app.databases.StoreDatabaseBackend(sqlite, engine) } },
            )
            // What the server can do (docs/embeds.md §7): `/embed` and the other embed actions only against a server that
            // checks View on the source. A test transport is an in-process server of this build.
            val capabilityTarget = syncTarget?.takeIf { syncTransport == null }
            editing.headingFolds = io.hiki.app.editor.HeadingFoldMemory(localStorage)
            editing.serverFeatures = io.hiki.app.sync.ServerCapabilities.initial(capabilityTarget, localStorage)
            sessionScope.launch {
                io.hiki.app.sync.ServerCapabilities.refresh(capabilityTarget, localStorage, onFeatures = { features -> editing.serverFeatures = features })
            }
            val tree = pageTree.tree.value
            val initialPageId = settings.lastOpenedPageId.value?.takeIf { PageTreeEdits.find(tree, it) != null }
                ?: tree.firstOrNull()?.id
            val controller = SidebarController(pageTree, settings, initialPageId, sessionScope, onPageCreated = { pageId, focus -> editing.onPageCreated(pageId.toCore(), focus) })
            controller.canOpenPages = { !pageTree.showsFirstSyncPreview }
            sessionScope.launch { controller.currentPageId.collect(settings::setLastOpenedPageId) }
            // "Recent" in search = opened on this device (docs/ui-search.md, proposed — for user review).
            val searchSettings = SearchLocalSettings(localStorage)
            sessionScope.launch { controller.currentPageId.collect { pageId -> pageId?.let(searchSettings::recordOpened) } }
            // "Most visited": an open counts once the page has stayed open for a second (passing through does not).
            sessionScope.launch {
                controller.currentPageId.collectLatest { pageId ->
                    if (pageId == null) return@collectLatest
                    delay(SearchLocalSettings.VISIT_MIN_MILLIS)
                    searchSettings.recordVisit(pageId)
                }
            }
            val sync = if (syncTarget != null && sqliteStore != null) {
                if (syncTransport != null) {
                    SessionSync.create(sqliteStore, syncTarget, pageTree, sessionScope, syncTransport)
                } else {
                    SessionSync.create(sqliteStore, syncTarget, pageTree, sessionScope)
                }
            } else {
                SessionSync.localOnly(sessionScope)
            }
            // Images in pages (docs/images-api.md): the synced workspace's files; a local-only one keeps them on this device.
            val pageFiles = sync.files ?: sqliteStore?.let { sqlite -> io.hiki.storage.files.ClientFiles(sqlite.files, null, sessionScope) }
            editing.images = pageFiles?.let { io.hiki.app.images.PageImages(it) }
            // Files of any type (docs/ui-files.md): the same uploads as images, with the workspace's list, names and rights
            // (in memory only where the pages are too: previews and tests).
            val files = io.hiki.app.files.FilesController(pageFiles ?: io.hiki.storage.files.InMemoryWorkspaceFiles(), pageFiles, sessionScope)
            editing.files = files
            sync.onFilesChanged = files::refreshShown
            sync.start(
                onFirstSync = {
                    io.hiki.app.StartupMarks.mark("first-sync")
                    pageTree.endFirstSyncPreview()
                    if (!hasSyncedBefore && WelcomePages.seedIfEmpty(store)) pageTree.reloadFromStore()
                    // A new device shows nothing until its first sync; then open the first page.
                    if (controller.currentPageId.value == null) pageTree.tree.value.firstOrNull()?.let { controller.open(it.id) }
                },
            )
            val types = sqliteStore?.let { sqlite ->
                val host = object : TypeEditorHost {
                    /** The last queued write: the next waits for it, so saves and the group's end keep their order. */
                    private var last: kotlinx.coroutines.Job? = null

                    private fun <Result> queued(block: suspend () -> Result): Deferred<Result> {
                        val previous = last
                        return sessionScope.async {
                            previous?.join()
                            block()
                        }.also { last = it }
                    }

                    override fun submit(changes: List<Change>): Deferred<SubmitResult> {
                        // A change of the type itself: undo goes to the workspace's history, not the description's.
                        editing.historyArea = HistoryArea.PageTree
                        return queued { pageTree.submitWorkspaceChanges(changes) }
                    }

                    override fun submitEditing(changes: List<Change>, grouping: io.hiki.core.operations.UndoGrouping.Editing): Deferred<SubmitResult> {
                        editing.historyArea = HistoryArea.PageTree
                        return queued { pageTree.submitWorkspaceChanges(changes, grouping) }
                    }

                    override fun breakEditingGroup() {
                        queued { pageTree.breakWorkspaceEditingGroup() }
                    }

                    override suspend fun undoIfNewest(operationId: OperationId): HistoryOutcome =
                        if (pageTree.isNewestWorkspaceStep(operationId)) controller.undo() else HistoryOutcome.Nothing
                }
                TypeEditing(StoreTypeEditorSource(sqlite, databaseEngine, pageTree::titleOf), host, sessionScope)
            }
            return HikiSession(store, pageTree, settings, controller, sync, editing, searchSettings, StorePageSearchSource(store), types, sessionScope, databaseEngine)
        }
    }
}
