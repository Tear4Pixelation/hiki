package io.hiki.app.editor

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.hiki.app.properties.PagePropertiesSource
import io.hiki.app.properties.PagePropertiesState
import io.hiki.app.properties.PropertiesHost
import io.hiki.app.sidebar.HistoryOutcome
import io.hiki.app.sidebar.NewPageFocus
import io.hiki.core.model.OperationId
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.operations.UndoManager
import io.hiki.storage.SubmitResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.launch
import kotlin.time.TimeSource

/** Which part of the window the user worked in last: it decides which undo stack Ctrl+Z and the buttons use. */
enum class HistoryArea { PageTree, Editor }

/**
 * The page editors of a session: opens one [PageEditorState] per shown page, flushes it with the session
 * (docs/operations.md §5.3), and remembers whether undo goes to the page or to the page tree (§4: focus picks the
 * scope).
 */
class PageEditing(
    private val store: EditorStore,
    private val undoManager: UndoManager,
    private val sessionScope: CoroutineScope,
    private val pageTitle: (PageId) -> String?,
    private val nowMillis: () -> Long = monotonicMillis(),
    /** A position for a new last subpage of a page (`/page`); the session asks the page tree. */
    private val subpagePosition: (PageId) -> FractionalIndex = { FractionalIndex.between(null, null) },
    /** Shows a title being typed in the page tree before it is written; the session asks the page tree. */
    private val titlePreview: (PageId, String?) -> Unit = { _, _ -> },
    /** The page properties' backend (docs/ui-properties.md); null: the store has none, no properties are shown. */
    private val propertiesBackend: PagePropertiesSource? = null,
    /** The databases' backend seam (docs/ui-databases.md); null: no database blocks (`/database` is not offered). */
    private val databaseBackend: io.hiki.app.databases.DatabaseBackend? = null,
) {
    /** The store the editors write through (a canvas reads its placements from it, docs/canvas.md §2). */
    val editorStore: EditorStore get() = store

    /** This device's collapsed headings (docs/editor.md §16); the session sets one kept in the device's storage. */
    var headingFolds: HeadingFoldMemory = HeadingFoldMemory()

    /** The editor of the page on screen, or null. */
    /**
     * The workspace's images (docs/images-api.md): its files and the device's codec; set by the session once its
     * sync is up. Null: image blocks show "Image not found" and nothing inserts images.
     */
    var images: io.hiki.app.images.PageImages? = null

    /** The workspace's files of any type (docs/ui-files.md); set by the session. Null: nothing adds files. */
    var files: io.hiki.app.files.FilesController? = null

    /**
     * The features of the session's server (`/health`, io.hiki.app.sync.ServerCapabilities); the session sets them.
     * Creating embeds needs [io.hiki.core.sync.ServerFeatures.EMBEDS] (docs/embeds.md §7). Default: every feature
     * (no server, or a test).
     */
    var serverFeatures: Set<String> by mutableStateOf(io.hiki.app.sync.ServerCapabilities.ALL)

    /** Whether new embeds may be made (`/embed`, Embed elsewhere, Copy as embed, Paste as Embed). */
    val canCreateEmbeds: Boolean get() = io.hiki.core.sync.ServerFeatures.EMBEDS in serverFeatures

    /**
     * The workspace's record of the last cut across blocks, shared by its editors: a paste of the cut on any page of
     * this workspace re-attaches the cut blocks' comments (docs/comments.md §4.2); another workspace has its own.
     */
    val cutClipboard = CutClipboard()

    /** The workspace's record of copied blocks' page and range (docs/embeds.md §1.3 "Paste as"), shared by its editors. */
    val rangeClipboard = BlockRangeClipboard()

    var current: PageEditorState? by mutableStateOf(null)
        private set

    /** Set to [HistoryArea.Editor] when an editor field gains focus, to [HistoryArea.PageTree] by the sidebar. */
    var historyArea: HistoryArea by mutableStateOf(HistoryArea.PageTree)

    /** The area before the latest pointer press in the sidebar, and how many presses there were (see [restoreAreaBeforeSidebarPress]). */
    private var areaBeforeSidebarPress = HistoryArea.PageTree
    private var sidebarPresses = 0

    private val editorJobs = HashMap<PageEditorState, Job>()

    /**
     * RTC R3: whether someone else has a page open (presence, `SessionSync.viewersOf`), for the editors' adaptive
     * batching ([PageEditorState.othersPresent]). Set by the shell once sync is known; until then nobody is.
     */
    val othersPresentSource = kotlinx.coroutines.flow.MutableStateFlow<(PageId) -> kotlinx.coroutines.flow.Flow<Boolean>> { kotlinx.coroutines.flow.flowOf(false) }

    /** Pages opened in this session, most recent first (the `[[` picker lists them first); not persisted. */
    private val recentPageIds = ArrayList<PageId>()

    /** A pointer press anywhere in the sidebar: the page tree's history becomes the one undo uses. */
    fun onSidebarPressed() {
        areaBeforeSidebarPress = historyArea
        sidebarPresses++
        historyArea = HistoryArea.PageTree
    }

    /** Identifies the latest sidebar press, for [restoreAreaBeforeSidebarPress]. */
    val sidebarPressCount: Int get() = sidebarPresses

    /**
     * TEMPORARY (the debug "simulate remote edit" in the sidebar's More menu): opening that menu is a press in the
     * sidebar, which switched undo to the page tree, so the undo buttons showed the page tree's (often empty) history
     * and looked disabled. The debug action is not work in the sidebar: put back the area from before the press,
     * unless the user pressed in the sidebar again since [pressCount] was taken.
     */
    fun restoreAreaBeforeSidebarPress(pressCount: Int) {
        if (pressCount == sidebarPresses) historyArea = areaBeforeSidebarPress
    }

    /** The editor whose history the undo shortcuts and buttons should use now, or null for the page tree. */
    val historyTarget: PageEditorState? get() = (focusedEmbedded ?: current)?.takeIf { historyArea == HistoryArea.Editor }

    /**
     * The source editor of the embed the user is typing in (docs/embeds.md §5 A), or null: undo and redo go to the
     * source page's history while the caret is there, the open page's once it is back in the page.
     */
    var focusedEmbedded: PageEditorState? by mutableStateOf(null)
        private set

    /**
     * Whether the user may edit page [pageId] (the session's access policy; the shell sets it). An embed's blocks are
     * editable in place only where the user may edit the source (docs/embeds.md §4.4). Default: every page (local).
     */
    var canEditPage: (PageId) -> Boolean by mutableStateOf({ _: PageId -> true })

    /**
     * Live updates and carets of embedded source pages (docs/embeds.md §2.3): the shell sets it once sync is known.
     * Null: the embeds follow the feed only.
     */
    var embedLive: io.hiki.app.embeds.EmbedLiveSources? = null

    /** True while typed text waits for its debounced write (web: prompt before unload). */
    val hasPendingText: Boolean get() = current?.hasPendingText == true

    /** A page just created to be opened: its editor focuses the empty title (or the body) once shown (editor.md §11). */
    private var newPageId: PageId? = null
    private var newPageFocus: NewPageFocus = NewPageFocus.Title

    /**
     * Tags and types for the next page created ("Create page" in search with chips, hiki/docs/ui-search-filters.md):
     * taken by the next [onPageCreated], applied once that page's properties load.
     */
    var nextNewPageFilters: NewPageFilters? = null

    private var newPageFilters: NewPageFilters? = null

    /** [pageId] was just created and is about to open: the caret goes into its title, or its body ([focus]). */
    fun onPageCreated(pageId: PageId, focus: NewPageFocus = NewPageFocus.Title) {
        newPageId = pageId
        newPageFocus = focus
        newPageFilters = nextNewPageFilters
        nextNewPageFilters = null
    }

    /** Loads [pageId]'s blocks and returns its editor, which becomes [current]. */
    suspend fun open(pageId: PageId): PageEditorState = open(pageId, store, typeDescription = false)

    /**
     * A type's description page (ui-types.md T1) in the block editor, writing through [descriptionStore] (which creates
     * the page with the first block write). It becomes [current] (undo, flush), but it is not a page of the tree: no
     * properties, no inline title, no subpages, and it is not one of the `[[` picker's recent pages.
     */
    suspend fun openTypeDescription(pageId: PageId, descriptionStore: EditorStore): PageEditorState =
        open(pageId, descriptionStore, typeDescription = true)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun open(pageId: PageId, store: EditorStore, typeDescription: Boolean): PageEditorState {
        val job = SupervisorJob(sessionScope.coroutineContext[Job])
        val editorScope = CoroutineScope(sessionScope.coroutineContext + job)
        // Rebases are watched from before the blocks are read until the editor's own subscription exists (its
        // constructor makes it): one landing in between (sync integrating another device's edit of this page) would
        // otherwise be emitted to nobody, and the editor would show the page as it was until the next rebase.
        val rebasedWhileOpening = CompletableDeferred<Unit>()
        val watcher = editorScope.launch(start = CoroutineStart.UNDISPATCHED) {
            store.rebases.first()
            rebasedWhileOpening.complete(Unit)
        }
        val editor = try {
            PageEditorState(
                pageId, store.loadBlocks(pageId), store, undoManager, editorScope, nowMillis, pageTitle, subpagePosition, titlePreview,
                isTypeDescription = typeDescription,
            )
        } catch (failure: Throwable) {
            job.cancel()
            throw failure
        }
        watcher.cancel()
        if (rebasedWhileOpening.isCompleted) editorScope.launch { editor.reloadFromStore() }
        // RTC R3: typing is written every 100 ms while someone else is on the page (docs/rtc.md §4.2).
        editorScope.launch {
            othersPresentSource.flatMapLatest { source -> source(pageId) }.collect { present -> editor.othersPresent = present }
        }
        editor.onFocused = {
            historyArea = HistoryArea.Editor
            focusedEmbedded = null
        }
        editor.headingFolds = headingFolds
        editor.images = images
        editor.files = files
        editor.cutClipboard = cutClipboard
        editor.rangeClipboard = rangeClipboard
        if (typeDescription) {
            editor.recentPageIds = recentPageIds.toList()
            editorJobs[editor] = job
            current = editor
            return editor
        }
        val isNewPage = newPageId == pageId
        if (isNewPage) {
            newPageId = null
            when (newPageFocus) {
                NewPageFocus.Title -> editor.focusTitleWhenShown = true
                NewPageFocus.Body -> editor.focusBodyWhenShown = true
            }
        }
        if (propertiesBackend != null) {
            val host = object : PropertiesHost {
                override fun submit(changes: List<Change>): Deferred<SubmitResult>? {
                    // Working on the page's properties: undo goes to this page, like typing in it.
                    historyArea = HistoryArea.Editor
                    return editor.submitPropertyChanges(changes)
                }

                override suspend fun undoIfNewest(operationId: OperationId): HistoryOutcome = editor.undoIfNewest(operationId)
            }
            val properties = PagePropertiesState(pageId, propertiesBackend, host, editorScope)
            editor.properties = properties
            // A page created from search with chips gets their tags and types.
            if (isNewPage) newPageFilters?.let { filters -> properties.addTagsAndTypes(filters.tags, filters.typeIds) }
        }
        if (isNewPage) newPageFilters = null
        if (databaseBackend != null) {
            editor.databases = io.hiki.app.databases.PageDatabases(databaseBackend) { blockId ->
                object : io.hiki.app.databases.DatabaseHost {
                    override val hostPageId: PageId get() = pageId

                    override val blockText: String? get() = editor.blocks.firstOrNull { it.id == blockId }?.text

                    override val readOnly: Boolean get() = editor.readOnly

                    override fun submit(changes: List<Change>, label: String?): Deferred<SubmitResult>? {
                        // Database edits (config changes included) are this page's undo steps (databases.md proposal
                        // 36), like its properties; [label] names the step for the undo snackbars (D10.1).
                        historyArea = HistoryArea.Editor
                        return editor.submitDatabaseChanges(changes, label)
                    }

                    override fun openPage(pageId: PageId) {
                        editor.databases?.openPage?.invoke(pageId)
                    }

                    override fun removeBlock() {
                        editor.removeDatabaseBlock(blockId)
                    }

                    override fun createBlock(text: String, label: String): Deferred<SubmitResult>? {
                        historyArea = HistoryArea.Editor
                        return editor.createPendingDatabase(blockId, text, label)
                    }

                    override suspend fun undoIfNewest(operationId: OperationId): HistoryOutcome = editor.undoIfNewest(operationId)
                }
            }
        }
        editor.embeds = io.hiki.app.embeds.PageEmbeds(
            scope = editorScope,
            openSource = ::openEmbedded,
            closeSource = ::closeEmbedded,
            loadPage = store::loadPage,
            changesOf = ::changesOf,
            pageTitle = pageTitle,
            canCreate = { canCreateEmbeds },
            canEditSource = { sourceId -> canEditPage(sourceId) },
            live = { embedLive },
        ).also { pageEmbeds -> pageEmbeds.host = editor }
        editor.recentPageIds = recentPageIds.toList()
        recentPageIds.remove(pageId)
        recentPageIds.add(0, pageId)
        if (recentPageIds.size > MAX_RECENT_PAGES) recentPageIds.removeAt(recentPageIds.lastIndex)
        editorJobs[editor] = job
        current = editor
        return editor
    }

    /**
     * A source page's editor for its embeds (docs/embeds.md §2.3): read only, not [current], not a recent page. It
     * follows the store like any editor (feed rows and rebases), so an embed updates when its source changes. Null when
     * the device has no row of [pageId] (no access, or not in this workspace). Close it with [closeEmbedded].
     */
    suspend fun openEmbedded(pageId: PageId): PageEditorState? {
        if (store.loadPage(pageId) == null) return null
        val job = SupervisorJob(sessionScope.coroutineContext[Job])
        val editorScope = CoroutineScope(sessionScope.coroutineContext + job)
        val editor = try {
            PageEditorState(pageId, store.loadBlocks(pageId), store, undoManager, editorScope, nowMillis, pageTitle, subpagePosition, titlePreview)
        } catch (failure: Throwable) {
            job.cancel()
            throw failure
        }
        editor.readOnly = true
        editor.headingFolds = headingFolds
        editor.images = images
        editor.files = files
        editor.cutClipboard = cutClipboard
        editor.rangeClipboard = rangeClipboard
        editor.recentPageIds = recentPageIds.toList()
        // Its tags (`#` in its blocks, edited in place) are the source page's (docs/embeds.md §5 A).
        if (propertiesBackend != null) {
            val host = object : PropertiesHost {
                override fun submit(changes: List<Change>): Deferred<SubmitResult>? {
                    historyArea = HistoryArea.Editor
                    return editor.submitPropertyChanges(changes)
                }

                override suspend fun undoIfNewest(operationId: OperationId): HistoryOutcome = editor.undoIfNewest(operationId)
            }
            editor.properties = PagePropertiesState(pageId, propertiesBackend, host, editorScope)
        }
        // Typing in the embed (edit in place, §5 A): undo goes to the source's history.
        editor.onFocused = {
            historyArea = HistoryArea.Editor
            focusedEmbedded = editor
        }
        // RTC R3: typing is written every 100 ms while someone else is on the source page.
        editorScope.launch {
            othersPresentSource.flatMapLatest { source -> source(pageId) }.collect { present -> editor.othersPresent = present }
        }
        embeddedJobs[editor] = job
        return editor
    }

    /**
     * An old iteration of [pageId] in the editor's read-only mode (docs/ui-iterations.md §4): [blocks] are the
     * snapshot's, served by a store that has nothing else and writes nothing. Not [current], not a recent page; it
     * follows nothing. Close it with [closeSnapshot].
     */
    fun openSnapshot(pageId: PageId, blocks: List<io.hiki.core.model.Block>): PageEditorState {
        val job = SupervisorJob(sessionScope.coroutineContext[Job])
        val editorScope = CoroutineScope(sessionScope.coroutineContext + job)
        val snapshotStore = SnapshotEditorStore(store, blocks)
        val editor = PageEditorState(pageId, blocks, snapshotStore, undoManager, editorScope, nowMillis, pageTitle, subpagePosition)
        editor.readOnly = true
        editor.headingFolds = headingFolds
        editor.images = images
        editor.files = files
        snapshotJobs[editor] = job
        snapshotStores[editor] = snapshotStore
        return editor
    }

    /** The read-only store of an old iteration's [editor] (a canvas page's plane reads its blocks from it). */
    fun snapshotStore(editor: PageEditorState): EditorStore? = snapshotStores[editor]

    private val snapshotStores = HashMap<PageEditorState, EditorStore>()

    /** The old iteration's editor left the screen. */
    fun closeSnapshot(editor: PageEditorState) {
        snapshotJobs.remove(editor)?.cancel()
        snapshotStores.remove(editor)
    }

    private val snapshotJobs = HashMap<PageEditorState, Job>()

    /** An embed's source editor is no longer shown: writes its pending text (edited in place), then stops it. */
    fun closeEmbedded(editor: PageEditorState) {
        if (focusedEmbedded === editor) focusedEmbedded = null
        val job = embeddedJobs.remove(editor) ?: return
        sessionScope.launch {
            try {
                if (!editor.readOnly) editor.flush()
            } finally {
                job.cancel()
            }
        }
    }

    /** The page row of [pageId] as this device has it (an embed's source: visible, in the trash), or null. */
    suspend fun loadPage(pageId: PageId): io.hiki.core.model.Page? = store.loadPage(pageId)

    /** Notices of the store having changed [pageId] (an embed's source page moving to the trash). */
    fun changesOf(pageId: PageId): kotlinx.coroutines.flow.Flow<Unit> = kotlinx.coroutines.flow.merge(store.rebasesOf(pageId), store.commitsOf(pageId))

    private val embeddedJobs = HashMap<PageEditorState, Job>()

    /** The editor left the screen: writes its pending text, then stops it. */
    fun close(editor: PageEditorState) {
        if (current === editor) current = null
        editor.embeds?.dispose()
        val job = editorJobs.remove(editor) ?: return
        sessionScope.launch {
            try {
                editor.flush()
            } finally {
                job.cancel()
            }
        }
    }

    /**
     * Iterations (docs/iterations.md §9): writes [operations] in order (each one operation) as ONE undo group labelled
     * [label] in [pageId]'s undo scope, so the editor's Ctrl+Z undoes them together. Stops at the first refusal and
     * returns the results so far (the last one is the refusal). Flushes the open editors first.
     */
    suspend fun submitAsOneUndoStep(pageId: PageId, operations: List<List<Change>>, label: String): List<io.hiki.storage.SubmitResult> {
        flush()
        val scope = io.hiki.core.operations.UndoScope.OnPage(pageId)
        val results = ArrayList<io.hiki.storage.SubmitResult>()
        var first = true
        for (changes in operations) {
            if (changes.isEmpty()) continue
            val result = store.enqueue(changes).await()
            results += result
            if (result !is io.hiki.storage.SubmitResult.Committed) break
            val grouping = if (first) io.hiki.core.operations.UndoGrouping.Separate else io.hiki.core.operations.UndoGrouping.ContinuePrevious
            undoManager.recordLocal(scope, result.asSubmitted(), grouping, label = label)
            if (result.asSubmitted().inverse.isNotEmpty()) first = false
        }
        return results
    }

    /** Undoes [pageId]'s newest undo group (a restore's snackbar Undo, the same as Ctrl+Z right after it). */
    suspend fun undoNewest(pageId: PageId): Boolean {
        flush()
        val outcome = undoManager.undo(io.hiki.core.operations.UndoScope.OnPage(pageId), store.undoRunner)
        return outcome is io.hiki.core.operations.UndoOutcome.Done
    }

    /** Emits the open editor's pending text and waits until its operations are written. */
    suspend fun flush() {
        current?.flush()
        focusedEmbedded?.takeIf { !it.readOnly }?.flush()
    }

    /**
     * Stops every editor and waits until their coroutines have finished (the session is closing; [flush] first). The
     * wait matters: a page's properties may be reloading (an invalidation), and the store must not close under it.
     */
    suspend fun cancelAll() {
        val jobs = editorJobs.values.toList() + embeddedJobs.values.toList()
        editorJobs.clear()
        embeddedJobs.clear()
        current = null
        jobs.forEach { it.cancel() }
        jobs.joinAll()
    }
}

/**
 * The store of an old iteration's read-only editor ([PageEditing.openSnapshot]): the snapshot's [blocks], no page row
 * (the title follows the snapshot's, passed as the stored title), no rebases, and every write refused (the editor is
 * read only, so none is tried).
 */
private class SnapshotEditorStore(private val live: EditorStore, private val blocks: List<io.hiki.core.model.Block>) : EditorStore {
    override val deviceId: io.hiki.core.model.DeviceId get() = live.deviceId
    override val textClocks: io.hiki.core.text.TextClocks get() = live.textClocks

    override suspend fun loadBlocks(pageId: PageId): List<io.hiki.core.model.Block> = blocks

    override fun enqueue(changes: List<Change>): Deferred<SubmitResult> =
        CompletableDeferred<SubmitResult>().apply { completeExceptionally(IllegalStateException("An old iteration is read only")) }

    override suspend fun awaitIdle() = Unit

    override val undoRunner: io.hiki.core.operations.UndoTransactionRunner get() = live.undoRunner

    override val rebases: kotlinx.coroutines.flow.Flow<Unit> = kotlinx.coroutines.flow.emptyFlow()
}

/** How many recently opened pages the `[[` picker ranks first. */
private const val MAX_RECENT_PAGES = 20

/** The tags and types a new page gets ("Create page" in search with chips). */
data class NewPageFilters(val tags: List<String>, val typeIds: List<io.hiki.core.model.TypeId>)

private fun monotonicMillis(): () -> Long {
    val start = TimeSource.Monotonic.markNow()
    return { start.elapsedNow().inWholeMilliseconds }
}
