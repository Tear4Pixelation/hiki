package io.hiki.app.databases

import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.hiki.app.code.AppLanguage
import io.hiki.app.code.EmptyAnalysis
import io.hiki.core.databases.BlockHeight
import io.hiki.core.databases.BuilderQuery
import io.hiki.core.databases.Condition
import io.hiki.core.databases.DatabaseConfig
import io.hiki.core.databases.DatabaseField
import io.hiki.core.databases.FieldRef
import io.hiki.core.databases.GroupKey
import io.hiki.core.databases.ROWS
import io.hiki.core.databases.StoredCode
import io.hiki.core.databases.ViewConfig
import io.hiki.core.databases.ViewKind
import io.hiki.core.databases.ViewSlot
import io.hiki.core.databases.ViewSlotId
import io.hiki.core.databases.defaultViewName
import io.hiki.core.databases.LaneTarget
import io.hiki.core.databases.newViewDraft
import io.hiki.core.databases.normalizeBoard
import io.hiki.core.databases.renderDatabaseBlock
import io.hiki.core.databases.withCopiedQuery
import io.hiki.core.databases.withKind
import io.hiki.core.databases.BoardMove
import io.hiki.core.databases.NewPagePlan
import io.hiki.core.databases.diffBlockHeight
import io.hiki.core.databases.diffViewConfig
import io.hiki.core.databases.fieldValue
import io.hiki.core.databases.isDatabaseBlockText
import io.hiki.core.databases.liveSlots
import io.hiki.core.databases.parseDatabaseBlock
import io.hiki.core.databases.planAddView
import io.hiki.core.databases.planDuplicateView
import io.hiki.core.databases.planRemoveSlot
import io.hiki.core.databases.planBoardMove
import io.hiki.core.databases.planCellEdit
import io.hiki.core.databases.planSetHeight
import io.hiki.core.databases.SavedViewId
import io.hiki.core.databases.SavedViewState
import io.hiki.core.databases.SavedViewSummary
import io.hiki.core.databases.UNNAMED_SAVED_VIEW
import io.hiki.core.databases.ViewTarget
import io.hiki.core.databases.planDeleteSavedView
import io.hiki.core.databases.planInsertSavedView
import io.hiki.core.databases.planRenameSavedView
import io.hiki.core.databases.planRestoreSavedView
import io.hiki.core.databases.planSaveAsReusableView
import io.hiki.core.databases.renderSavedViewConfig
import io.hiki.core.databases.savedViewRefs
import io.hiki.core.databases.savedViewState
import io.hiki.core.databases.viewWithField
import io.hiki.core.model.SavedView
import io.hiki.core.databases.withField
import io.hiki.core.lang.Analysis
import io.hiki.core.lang.Diagnostic
import io.hiki.core.lang.FormulaPlace
import io.hiki.core.lang.LANGUAGE_VERSION
import io.hiki.core.lang.LangContext
import io.hiki.core.lang.LangSchema
import io.hiki.core.lang.LangType
import io.hiki.core.lang.SourceRange
import io.hiki.core.model.BlockId
import io.hiki.core.model.ChoiceId
import io.hiki.core.model.ElementId
import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.properties.TypeRegistry
import io.hiki.core.properties.planSetTags
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.query.ViewRequest
import io.hiki.storage.SubmitResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** What a database block asks of the page around it. */
interface DatabaseHost {
    val hostPageId: PageId

    /**
     * The host page is read only (no Edit: Can comment, Can view): values show read only, no cell editor, picker or
     * settings opens and nothing is written; switching views (a viewer's own) still works.
     */
    val readOnly: Boolean get() = false

    /** The block's text as the editor holds it (a snapshot read: it changes with every config change); null once gone. */
    val blockText: String?

    /**
     * Submits [changes] as one operation and one undo step on the host page (config changes, cell edits, + New). The
     * editor applies a `database.set` to the block's text at once, so the block shows it before the store commits.
     * [label] names the step for the undo snackbars ("Undone: Edit grade", D10.1).
     */
    fun submit(changes: List<Change>, label: String? = null): Deferred<SubmitResult>?

    /** Opens [pageId] (the open-page button, a card, a group page). */
    fun openPage(pageId: PageId)

    /** Removes the block (Cancel of a new block's first settings dialog). */
    fun removeBlock()

    /**
     * Writes the block that `/database` showed but didn't write (ui-databases.md "Creating a database block", decided
     * V9): one `block.create` with [text], one undo step named [label]. Null when the block isn't a pending one.
     */
    fun createBlock(text: String, label: String): Deferred<SubmitResult>? = null

    /** A snackbar's Undo: undoes [operationId] only while it is the host page's newest step. */
    suspend fun undoIfNewest(operationId: io.hiki.core.model.OperationId): io.hiki.app.sidebar.HistoryOutcome
}

/** Which menu or popover of the block is open (one at a time). */
sealed interface DatabaseOverlay {
    data object ViewMenu : DatabaseOverlay
    data object AddViewMenu : DatabaseOverlay
    data object FilterMenu : DatabaseOverlay
    data object NewMenu : DatabaseOverlay
    data class HeaderMenu(val field: FieldRef) : DatabaseOverlay
    data class FooterMenu(val field: FieldRef, val groupKey: String?) : DatabaseOverlay
    data class CustomFooter(val field: FieldRef) : DatabaseOverlay
    data class FilterPopover(val index: Int, val underHeader: FieldRef?) : DatabaseOverlay
    /** [item]: the computed value's item (a page, or an embedded instance in per-instance rows); null with no page. */
    data class Formula(val field: FieldRef, val pageId: PageId?, val item: io.hiki.core.lang.ItemRef? = null) : DatabaseOverlay
    data class SelectCell(val rowKey: String, val field: FieldRef, val itemIndex: Int) : DatabaseOverlay
    data class DateCell(val rowKey: String, val field: FieldRef, val itemIndex: Int) : DatabaseOverlay

    /** A Tag cell's tag picker (G30). */
    data class TagCell(val rowKey: String, val field: FieldRef, val itemIndex: Int) : DatabaseOverlay
}

/** A cell being edited in place (text, number, title, tags). */
data class CellEditor(val rowKey: String, val field: FieldRef, val itemIndex: Int)

/**
 * A database block's UI state (hiki/docs/ui-databases.md). Its configuration is the block's text
 * (`parseDatabaseBlock`, D1); every change is a `database.set` operation planned by core and submitted through
 * [DatabaseHost.submit], so Ctrl+Z undoes it like any edit of the page. The settings dialog, the filter popover and
 * drags edit a local [draft] that the block renders; Done (or the end of the gesture) submits the fields that changed
 * (`diffViewConfig`) as one operation.
 */
@Stable
class DatabaseBlockState(
    val blockId: BlockId,
    val backend: DatabaseBackend,
    val host: DatabaseHost,
    /** A block just inserted with `/database`: the settings dialog opens on Source, and Cancel removes the block. */
    isNew: Boolean = false,
) {
    val hostPageId: PageId get() = host.hostPageId

    // region Configuration (the block text)

    private var parsedText: String? = null
    private var parsedConfig: DatabaseConfig? = null

    private fun parse(text: String): DatabaseConfig? {
        if (text != parsedText) {
            parsedText = text
            parsedConfig = parseDatabaseBlock(text)
        }
        return parsedConfig
    }

    /** The block is a database block whose config this version can't read (a newer Hiki wrote it): "Update Hiki". */
    val unreadable: Boolean get() = host.blockText?.let { isDatabaseBlockText(it) && parse(it) == null } == true

    /** The configuration in the block's text. */
    val stored: DatabaseConfig get() = host.blockText?.let(::parse) ?: DatabaseConfig()

    /**
     * A block whose config has no live view (an empty `{}`) shows one empty Table view; its first change writes it
     * (a whole slot).
     */
    private val fallbackSlotId = ViewSlotId.generate()
    private val fallbackSlot = ViewSlot.Local(FractionalIndex.between(null, null), view = ViewConfig(defaultViewName(ViewKind.Table)))

    /** The local edit the block renders (settings dialog, filter popover, a drag); null: the stored config. */
    var draft: DatabaseConfig? by mutableStateOf(if (isNew) stored else null)
        private set

    /** The stored config when the draft began: what Done diffs against (only changed fields are written). */
    private var draftBase: DatabaseConfig? = draft

    /** The saved views as the dialog edits them (a saved view's settings change the shared definition on Done). */
    private var draftSaved: Map<SavedViewId, ViewConfig> by mutableStateOf(emptyMap())

    /** Each saved view in [draftSaved] as it was when the draft first changed it: what Done diffs against (D10, G27). */
    private var draftSavedOpened: Map<SavedViewId, ViewConfig> = emptyMap()

    /** The configuration shown: the draft while there is one. */
    val config: DatabaseConfig get() = draft ?: stored

    /** The live views in order (one fallback view when there is none). */
    val slots: List<Pair<ViewSlotId, ViewSlot>> get() = liveSlots(config).ifEmpty { listOf(fallbackSlotId to fallbackSlot) }

    fun slot(slotId: ViewSlotId): ViewSlot? = config.views[slotId] ?: fallbackSlot.takeIf { slotId == fallbackSlotId }

    /** The active view chosen on this device (D1 `local_block_state`); loaded by the block, saved when it changes. */
    var activeSlotOverride: ViewSlotId? by mutableStateOf(null)
        internal set

    /** The active view slot (device-local; the first live slot if none was chosen or it is gone). */
    val activeSlotId: ViewSlotId get() = slots.firstOrNull { it.first == activeSlotOverride }?.first ?: slots.first().first

    val activeSlot: ViewSlot get() = slot(activeSlotId) ?: fallbackSlot

    /**
     * The view of [slot]: its own, or the saved view's definition (the dialog's draft of it while open). A saved slot
     * whose saved view isn't live shows an empty table named after it (the body shows the placeholder instead).
     */
    fun viewOf(slot: ViewSlot): ViewConfig = when (slot) {
        is ViewSlot.Local -> slot.view
        is ViewSlot.Saved -> draftSaved[slot.savedViewId] ?: when (val saved = savedState(slot)) {
            is SavedViewState.Live -> saved.view
            else -> ViewConfig(savedName(saved), ViewKind.Table)
        }
    }

    val activeView: ViewConfig get() = viewOf(activeSlot)

    /** The saved view behind the active slot, or null for a local view. */
    val activeSavedId: SavedViewId? get() = (activeSlot as? ViewSlot.Saved)?.savedViewId

    /** What the active slot shows if it is a saved view (D11.4: Live, or a placeholder); null for a local view. */
    val activeSavedState: SavedViewState? get() = (activeSlot as? ViewSlot.Saved)?.let(::savedState)

    // endregion

    // region Saved views (D11)

    /** The stored saved views this block shows (deleted and unreadable ones included), read by [loadSavedRows]. */
    var savedRows: Map<SavedViewId, SavedView> by mutableStateOf(emptyMap())
        private set

    /** [savedRows] were read once: before that a saved slot shows nothing rather than "isn't available". */
    var savedRowsLoaded: Boolean by mutableStateOf(false)
        private set

    /** Saved views as this block's submitted changes left them, until the commit is read back (no flash of the old state). */
    private var pendingSaved: Map<SavedViewId, SavedView> by mutableStateOf(emptyMap())

    /** Every saved view with its uses ("Used on N pages", the Insert submenu, the manage dialog), deleted ones included. */
    var savedSummaries: List<SavedViewSummary> by mutableStateOf(emptyList())
        private set

    /** What saved slot [slot] shows (`savedViewState`, D11.4). */
    fun savedState(slot: ViewSlot.Saved): SavedViewState = savedViewState(pendingSaved[slot.savedViewId] ?: savedRows[slot.savedViewId])

    /** The summary of saved view [id], if loaded. */
    fun savedSummary(id: SavedViewId): SavedViewSummary? = savedSummaries.firstOrNull { it.id == id }

    /** Reads the saved views the block's slots show (the shown config's and the stored one's). */
    suspend fun loadSavedRows() {
        val ids = savedViewRefs(config) + savedViewRefs(stored)
        savedRows = backend.savedViewRows(ids)
        savedRowsLoaded = true
    }

    /** Reads every saved view with its uses (one scan of the database blocks, D11.3). */
    suspend fun loadSavedSummaries() {
        savedSummaries = backend.savedViewSummaries(includeDeleted = true)
    }

    /** [rows] after the `savedView.*` changes among [changes] (what the store will hold once they commit). */
    private fun withSavedChanges(rows: Map<SavedViewId, SavedView>, changes: List<Change>): Map<SavedViewId, SavedView> {
        var result = rows
        for (change in changes) {
            when (change) {
                is Change.SavedViewCreate -> result = result + (change.savedViewId to SavedView(change.savedViewId, change.view.toString()))
                is Change.SavedViewSet -> {
                    val current = result[change.savedViewId] ?: continue
                    val view = current.view ?: continue
                    val changed = runCatching { viewWithField(view, change.field, change.value) }.getOrNull() ?: continue
                    result = result + (change.savedViewId to current.copy(config = renderSavedViewConfig(changed)))
                }
                is Change.SavedViewDelete -> result[change.savedViewId]?.let { result = result + (change.savedViewId to it.copy(deleted = true)) }
                is Change.SavedViewRestore -> result[change.savedViewId]?.let { result = result + (change.savedViewId to it.copy(deleted = false)) }
                else -> Unit
            }
        }
        return result
    }

    /**
     * Shows the `savedView.*` changes of [submitted] at once (the editor applies a `database.set` to the block text at
     * once; saved views live in their own rows), until the commit is read back by [loadSavedRows].
     */
    private fun showPendingSaved(changes: List<Change>, submitted: Deferred<SubmitResult>?) {
        if (submitted == null) return
        val ids = changes.mapNotNullTo(HashSet()) { change ->
            when (change) {
                is Change.SavedViewCreate -> change.savedViewId
                is Change.SavedViewSet -> change.savedViewId
                is Change.SavedViewDelete -> change.savedViewId
                is Change.SavedViewRestore -> change.savedViewId
                else -> null
            }
        }
        if (ids.isEmpty()) return
        val shown = withSavedChanges(savedRows + pendingSaved, changes).filterKeys { it in ids }
        pendingSaved = pendingSaved + shown
        submitted.invokeOnCompletion {
            // Only what this submission showed: a later edit of the same saved view keeps its own.
            fun drop() {
                pendingSaved = pendingSaved.filter { (id, row) -> shown[id] !== row }
            }
            val scope = editScope
            if (scope == null) {
                drop()
            } else {
                scope.launch {
                    loadSavedRows()
                    drop()
                    loadSavedSummaries()
                }
            }
        }
    }

    /** The name a saved view shows in a placeholder or a tab (its stored name, else "Saved view"). */
    private fun savedName(state: SavedViewState): String = when (state) {
        is SavedViewState.Live -> state.view.name
        is SavedViewState.Deleted -> state.name ?: UNNAMED_SAVED_VIEW
        is SavedViewState.Unreadable -> state.name ?: UNNAMED_SAVED_VIEW
        SavedViewState.Missing -> UNNAMED_SAVED_VIEW
    }

    // endregion

    // region Language and query (D3, D2)

    var registry: TypeRegistry? by mutableStateOf(null)
        internal set
    var pageCounts: Map<TypeId, Int> by mutableStateOf(emptyMap())
        internal set
    var hostPage: HostPage? by mutableStateOf(null)
        internal set

    /** The host page's types: the `this` of the block's queries. */
    val hostTypes: Set<TypeId> get() = hostPage?.typeIds.orEmpty()

    private var schemaKey: Pair<TypeRegistry, Map<TypeId, Int>>? = null
    private var schemaValue: LangSchema? = null

    /** The language's schema (once per registry, D3.10). */
    val schema: LangSchema?
        get() {
            val currentRegistry = registry ?: return null
            val key = currentRegistry to pageCounts
            if (key != schemaKey) {
                schemaKey = key
                schemaValue = LangSchema(currentRegistry, pageCounts)
                queries.clear()
            }
            return schemaValue
        }

    /** The context of the block's code: `this` = the host page; [place] decides what the code must give (D3.7). */
    fun languageContext(place: FormulaPlace, rowTypes: Set<TypeId>? = null): LangContext? {
        val currentSchema = schema ?: return null
        val predefined = if (rowTypes != null) mapOf(ROWS to LangType.Items(rowTypes)) else emptyMap()
        return LangContext(currentSchema, thisTypes = hostTypes, predefined = predefined, place = place)
    }

    private val queries = HashMap<Pair<StoredCode, Set<TypeId>>, ViewQuery>()

    /** [view]'s query as the builder and the block read it (memoized per text, registry and host types). */
    fun queryOf(view: ViewConfig): ViewQuery {
        val code = view.query
        val context = languageContext(FormulaPlace.Query) ?: return ViewQuery.loading(code.text, EmptyAnalysis)
        val currentRegistry = registry ?: return ViewQuery.loading(code.text, EmptyAnalysis)
        return queries.getOrPut(code to hostTypes) {
            if (code.v > LANGUAGE_VERSION) {
                // D3.8: code of a newer language version is shown as an error, never rewritten.
                val diagnostic = Diagnostic(SourceRange(0, code.text.length), "This query was written by a newer Hiki: update Hiki to read it")
                ViewQuery(code.text, Analysis(false, listOf(diagnostic), null, null), null, emptyList())
            } else {
                ViewQuery.of(code.text, AppLanguage.analyze(code.text, context), currentRegistry)
            }
        }
    }

    val activeQuery: ViewQuery get() = queryOf(activeView)

    /** [builder] as code with the host page's types for `this` (empty without sources); null if it can't be written. */
    fun codeOf(builder: BuilderQuery): String? {
        if (builder.sources.isEmpty()) return ""
        val currentRegistry = registry ?: return null
        return builder.toCode(currentRegistry, hostTypes)
    }

    // endregion

    /** The settings dialog is open; [settingsSection] says where it scrolled to. */
    var settingsOpen: Boolean by mutableStateOf(isNew)
        private set
    var settingsSection: SettingsSection by mutableStateOf(if (isNew) SettingsSection.Source else SettingsSection.Top)
        private set

    /** A new block's first dialog: Cancel removes the block. */
    var isNewBlock: Boolean by mutableStateOf(isNew)
        private set

    /** The device's tip counter (set by the block; in memory until then). */
    var tips: DatabaseTips = DatabaseTips.forDevice(null)

    /**
     * After "+ New" opened a page and the host page is shown again: the Shift+click tip, a few times per device, only
     * when the new page has no body content (a title alone counts as minimal); "Don't show again" hides it for good.
     */
    suspend fun showShiftNewTipIfDue(snackbars: io.hiki.app.ui.snackbar.HikiSnackbars?) {
        if (!NewPageOpening.returnedTo(hostPageId, currentMillis())) return
        val newPage = NewPageOpening.newPageId
        if (newPage != null && backend.pageHasBodyContent(newPage)) return
        val deviceTips = tips
        if (deviceTips.takeShiftNewTip()) snackbars?.post(DatabaseTips.TIP, DatabaseTips.HIDE_ACTION) { deviceTips.hideShiftNewTip() }
    }

    /** Whether Shift was held at the latest press inside the block ("+ New" then stays on the database). */
    var shiftAtPress: Boolean = false

    /** The host page is read only ([DatabaseHost.readOnly]). */
    val readOnly: Boolean get() = host.readOnly

    private var shownOverlay: DatabaseOverlay? by mutableStateOf(null)

    /** Read only: only the view menu opens (switching views is the viewer's own); every editor stays shut. */
    var overlay: DatabaseOverlay?
        get() = shownOverlay
        set(value) {
            if (value != null && readOnly && value != DatabaseOverlay.ViewMenu) return
            shownOverlay = value
        }

    private var shownCellEditor: CellEditor? by mutableStateOf(null)

    /** Read only: no cell editor opens. */
    var cellEditor: CellEditor?
        get() = shownCellEditor
        set(value) {
            if (value != null && readOnly) return
            shownCellEditor = value
        }

    /** The view being renamed in place. */
    var renamingSlotId: ViewSlotId? by mutableStateOf(null)

    /** The "Save as reusable view" dialog. */
    var saveDialogOpen: Boolean by mutableStateOf(false)

    /** The "Manage saved views…" dialog. */
    var manageSavedOpen: Boolean by mutableStateOf(false)

    // Read from the backend.
    var catalogue: Catalogue by mutableStateOf(Catalogue.Empty)
        internal set
    /** The engine's result for the active view (the settings dialog's draft while it is open). */
    var result: DatabaseResult by mutableStateOf(DatabaseResult.Empty)
        internal set

    /**
     * Pages created or edited in this view since it was shown (D7.2 `ViewRequest.keepVisible`; device-local): they
     * stay with "Doesn't match this view" when they no longer match, until the view is left (another view, another
     * page). Changing it re-subscribes the view.
     */
    var keptPages: Set<PageId> by mutableStateOf(emptySet())
        private set

    /** Keeps [pageId] visible in this view (an edit or + New through it). */
    fun keep(pageId: PageId) {
        if (pageId !in keptPages) keptPages = keptPages + pageId
    }

    /** The request the block shows: the active view (the dialog's draft while open) with the kept pages. */
    val request: ViewRequest get() = ViewRequest(blockId, hostPageId, activeView, keptPages)
    var workspaceTags: List<String> by mutableStateOf(emptyList())
        internal set

    /** Rows that flash (a 2 dp primary ring fading over 1.4 s) after an edit or + New; key → start time. */
    val flashes = mutableStateMapOf<String, Long>()

    /** The grid's (or board's) measured height in px: where a height drag starts. */
    var gridHeightPx: Float by mutableStateOf(0f)

    /** A row whose title opens for editing (after + New), by page id. */
    var editTitleOf: PageId? by mutableStateOf(null)

    /** Horizontal scroll per view (ui-databases.md "Scroll position: kept per view while switching views"). */
    private val horizontalScrolls = HashMap<ViewSlotId, ScrollState>()

    fun horizontalScroll(slotId: ViewSlotId): ScrollState = horizontalScrolls.getOrPut(slotId) { ScrollState(0) }

    // region Configuration changes

    /**
     * Submits [changes] as one operation (one undo step on the host page, named [label]); null when there is nothing to
     * write. The saved views it changes show the change at once.
     */
    private fun submit(changes: List<Change>, label: String? = null): Deferred<SubmitResult>? {
        if (changes.isEmpty()) return null
        val submitted = host.submit(changes, label)
        showPendingSaved(changes, submitted)
        return submitted
    }

    /** The changes that turn the stored [slotId] into a local slot showing [view]: its changed fields, or the whole slot. */
    private fun localSlotChanges(slotId: ViewSlotId, slot: ViewSlot.Local, view: ViewConfig): List<Change> {
        val storedView = (stored.views[slotId] as? ViewSlot.Local)?.view
        return if (storedView != null) {
            diffViewConfig(blockId, slotId, storedView, view)
        } else {
            listOf(Change.DatabaseSet(blockId, DatabaseField.Slot(slotId), fieldValue(ViewSlot.serializer(), slot.copy(view = view))))
        }
    }

    /**
     * Applies [transform] to a view: to the draft while there is one; else at once, as one operation (a local view's
     * changed fields) or as the saved view's shared definition. Returns the submission, if one was made.
     * [extraChanges] go first in the same operation (the board's "Only this board": the choice moved back, ui-select.md);
     * while a draft is open they are submitted on their own.
     */
    fun updateView(
        slotId: ViewSlotId = activeSlotId,
        label: String? = null,
        extraChanges: List<Change> = emptyList(),
        transform: (ViewConfig) -> ViewConfig,
    ): Deferred<SubmitResult>? {
        if (readOnly) return null
        val slot = slot(slotId) ?: return null
        val changed = transform(viewOf(slot))
        if (changed == viewOf(slot)) return if (extraChanges.isEmpty()) null else submit(extraChanges, label)
        val currentDraft = draft
        if (currentDraft != null && extraChanges.isNotEmpty()) submit(extraChanges, label)
        return when (slot) {
            is ViewSlot.Local -> if (currentDraft != null) {
                draft = currentDraft.copy(views = currentDraft.views + (slotId to slot.copy(view = changed)))
                null
            } else {
                submit(extraChanges + localSlotChanges(slotId, slot, changed), label)
            }
            is ViewSlot.Saved -> {
                // A saved view that isn't live (deleted, unreadable, missing) is never written (D11.6).
                val live = (savedState(slot) as? SavedViewState.Live)?.view ?: return null
                val id = slot.savedViewId
                if (currentDraft != null) {
                    if (id !in draftSavedOpened) draftSavedOpened = draftSavedOpened + (id to live)
                    draftSaved = draftSaved + (id to changed)
                    null
                } else {
                    // D10's diff onto the shared definition (G27): only the fields that changed, as `savedView.set`s.
                    submit(extraChanges + diffViewConfig(live, changed, ViewTarget.Saved(id)), label)
                }
            }
        }
    }

    // region Builder edits (D2: printed back as code)

    /**
     * Conditions being written that have no value yet, per view: they can't be written as code until they have one
     * (`== null` would read back as "is empty"), so the builder holds them here and shows them after the query's.
     */
    private var pendingConditions: Map<ViewSlotId, List<Condition>> by mutableStateOf(emptyMap())

    /** The conditions the builder shows for [slotId]: the query's, then the ones still without a value. */
    fun shownConditions(slotId: ViewSlotId = activeSlotId): List<ShownCondition> {
        val query = slot(slotId)?.let { queryOf(viewOf(it)) } ?: return emptyList()
        return query.conditions.map { ShownCondition(it, pending = false) } + pendingConditions[slotId].orEmpty().map { ShownCondition(it, pending = true) }
    }

    /** Applies [transform] to the builder's query of [slotId] and writes it as code. False if it is text-only or can't be written. */
    fun updateQuery(slotId: ViewSlotId = activeSlotId, transform: (BuilderQuery) -> BuilderQuery): Boolean {
        if (readOnly) return false
        val slot = slot(slotId) ?: return false
        val view = viewOf(slot)
        val builder = queryOf(view).builder ?: return false
        val code = codeOf(transform(builder)) ?: return false
        updateView(slotId) { it.copy(query = it.query.copy(text = code)) }
        return true
    }

    /** Adds [condition]: to the query when it is complete, else as a pending one. */
    fun addCondition(condition: Condition, slotId: ViewSlotId = activeSlotId) {
        if (readOnly) return
        if (condition.isComplete) {
            updateQuery(slotId) { it.copy(conditions = it.conditions + condition) }
        } else {
            pendingConditions = pendingConditions + (slotId to pendingConditions[slotId].orEmpty() + condition)
        }
    }

    /** Changes the shown condition at [index] (query's first, then pending); a pending one joins the query once complete. */
    fun updateCondition(index: Int, slotId: ViewSlotId = activeSlotId, transform: (Condition) -> Condition) {
        if (readOnly) return
        val written = slot(slotId)?.let { queryOf(viewOf(it)).conditions }.orEmpty()
        if (index < written.size) {
            val changed = transform(written[index])
            if (changed.isComplete) {
                updateQuery(slotId) { query -> query.copy(conditions = query.conditions.mapIndexed { conditionIndex, current -> if (conditionIndex == index) changed else current }) }
            } else {
                // A value cleared: the condition leaves the code and waits for a value.
                updateQuery(slotId) { query -> query.copy(conditions = query.conditions.filterIndexed { conditionIndex, _ -> conditionIndex != index }) }
                pendingConditions = pendingConditions + (slotId to listOf(changed) + pendingConditions[slotId].orEmpty())
            }
            return
        }
        val pending = pendingConditions[slotId].orEmpty()
        val pendingIndex = index - written.size
        val current = pending.getOrNull(pendingIndex) ?: return
        val changed = transform(current)
        val rest = pending.filterIndexed { position, _ -> position != pendingIndex }
        if (changed.isComplete && updateQuery(slotId) { it.copy(conditions = it.conditions + changed) }) {
            pendingConditions = pendingConditions + (slotId to rest)
        } else {
            pendingConditions = pendingConditions + (slotId to pending.mapIndexed { position, condition -> if (position == pendingIndex) changed else condition })
        }
    }

    fun removeCondition(index: Int, slotId: ViewSlotId = activeSlotId) {
        if (readOnly) return
        val written = slot(slotId)?.let { queryOf(viewOf(it)).conditions }.orEmpty()
        if (index < written.size) {
            updateQuery(slotId) { query -> query.copy(conditions = query.conditions.filterIndexed { conditionIndex, _ -> conditionIndex != index }) }
        } else {
            val pendingIndex = index - written.size
            pendingConditions = pendingConditions + (slotId to pendingConditions[slotId].orEmpty().filterIndexed { position, _ -> position != pendingIndex })
        }
    }

    private fun clearPending() {
        pendingConditions = emptyMap()
    }

    // endregion

    /** Sets the height: in the draft during a drag or the dialog, else as one operation. */
    fun setHeight(height: BlockHeight): Deferred<SubmitResult>? {
        if (readOnly) return null
        val currentDraft = draft
        if (currentDraft != null) {
            draft = currentDraft.copy(height = height)
            return null
        }
        if (height == stored.height) return null
        return submit(listOf(planSetHeight(blockId, height)), "Resize database")
    }

    /** Starts a local edit (a drag, the filter popover): the block renders it; [commitDraft] writes it as one step. */
    fun beginDraft() {
        if (readOnly) return
        if (draft != null) return
        draftBase = stored
        draft = stored
        draftSaved = emptyMap()
        draftSavedOpened = emptyMap()
    }

    /**
     * Writes the draft's changes as one operation named [label] (D10.1: `diffViewConfig` of each changed view +
     * `diffBlockHeight`); nothing when nothing changed. Returns the submission.
     */
    fun commitDraft(label: String? = null): Deferred<SubmitResult>? {
        if (readOnly) return null
        val edited = draft ?: return null
        val base = draftBase ?: stored
        draft = null
        draftBase = null
        val changes = ArrayList<Change>()
        for ((slotId, slot) in edited.views.entries.sortedBy { it.key.value }) {
            // A new saved slot (the editor's "New view" linked to a saved view): the whole slot.
            if (slot is ViewSlot.Saved && base.views[slotId] == null) {
                changes += Change.DatabaseSet(blockId, DatabaseField.Slot(slotId), fieldValue(ViewSlot.serializer(), slot))
                continue
            }
            if (slot !is ViewSlot.Local) continue
            val opened = base.views[slotId]
            when {
                opened is ViewSlot.Local -> changes += diffViewConfig(blockId, slotId, opened.view, slot.view)
                opened == null -> changes += Change.DatabaseSet(blockId, DatabaseField.Slot(slotId), fieldValue(ViewSlot.serializer(), slot))
            }
        }
        changes += diffBlockHeight(blockId, base.height, edited.height)
        // A saved view's settings change the shared definition, in the same operation (D11.2, G27).
        for ((id, view) in draftSaved.entries.sortedBy { it.key.value }) {
            val opened = draftSavedOpened[id] ?: continue
            changes += diffViewConfig(opened, view, ViewTarget.Saved(id))
        }
        draftSaved = emptyMap()
        draftSavedOpened = emptyMap()
        return submit(changes, label)
    }

    /** Drops the draft: everything as it was. */
    fun discardDraft() {
        draft = null
        draftBase = null
        draftSaved = emptyMap()
        draftSavedOpened = emptyMap()
    }

    /** Ends a popover's or a drag's draft as one step named [label] (never the settings dialog's, which has Done and Cancel). */
    fun endLiveEdit(label: String? = null) {
        if (!settingsOpen) commitDraft(label)
    }

    /** The filter popover closed: its changes become one step; a condition still without a value is dropped. */
    fun endFilterPopover() {
        if (settingsOpen) return
        commitDraft("Filter")
        clearPending()
    }

    // endregion

    // region Views

    fun selectView(slotId: ViewSlotId) {
        if (slotId == activeSlotId) return
        activeSlotOverride = slotId
        // Leaving a view drops its kept rows (D7.2).
        keptPages = emptySet()
        cellEditor = null
        overlay = null
    }

    /** The config with [changes] applied (to read what a planner wrote). */
    private fun applied(config: DatabaseConfig, changes: List<Change>): DatabaseConfig = changes.fold(config) { current, change ->
        if (change is Change.DatabaseSet && change.blockId == blockId) withField(current, change.field, change.value) ?: current else current
    }

    /** The stored config as a base for planners: with the fallback view written when there is no live view. */
    private fun plannerBase(): Pair<DatabaseConfig, List<Change>> {
        if (liveSlots(stored).isNotEmpty()) return stored to emptyList()
        val write = listOf(Change.DatabaseSet(blockId, DatabaseField.Slot(fallbackSlotId), fieldValue(ViewSlot.serializer(), fallbackSlot)))
        return applied(stored, write) to write
    }

    fun duplicateView(): Pair<String, Deferred<SubmitResult>?> {
        endLiveEdit()
        val (config, write) = plannerBase()
        val newSlotId = ViewSlotId.generate()
        val sourceId = if (activeSlotId == fallbackSlotId) fallbackSlotId else activeSlotId
        val savedView = (activeSavedState as? SavedViewState.Live)?.view ?: activeView
        val changes = write + planDuplicateView(blockId, config, sourceId, newSlotId, savedView = savedView)
        val name = (applied(config, changes).views[newSlotId] as? ViewSlot.Local)?.view?.name.orEmpty()
        activeSlotOverride = newSlotId
        return name to submit(changes, "Duplicate view “$name”")
    }

    /** "Insert saved view ▸" (`planInsertSavedView`): a new last view showing saved view [savedViewId], made active. */
    fun insertSavedView(savedViewId: SavedViewId, name: String): Deferred<SubmitResult>? {
        if (readOnly) return null
        endLiveEdit()
        val (config, write) = plannerBase()
        if (io.hiki.core.databases.isSavedViewInBlock(config, savedViewId)) return null
        val newSlotId = ViewSlotId.generate()
        activeSlotOverride = newSlotId
        return submit(write + planInsertSavedView(blockId, config, savedViewId, newSlotId), "Insert saved view “$name”")
    }

    /** Deletes the active view (a tombstone, or removes a saved view from this page); never the only one. */
    fun removeActiveView(): Deferred<SubmitResult>? {
        if (readOnly) return null
        endLiveEdit()
        val ordered = slots
        if (ordered.size <= 1) return null
        val index = ordered.indexOfFirst { it.first == activeSlotId }
        val (removedId, removed) = ordered[index]
        activeSlotOverride = ordered.getOrNull(index + 1)?.first ?: ordered.getOrNull(index - 1)?.first
        val label = if (removed is ViewSlot.Saved) "Remove “${viewOf(removed).name}” from this page" else "Delete view “${viewOf(removed).name}”"
        return submit(listOf(planRemoveSlot(blockId, removedId)), label)
    }

    /**
     * The placeholder's **Remove from this page** (`planRemoveSlot`, D11.4), also for the block's only view (the block
     * then shows its empty fallback table).
     */
    fun removeSlot(slotId: ViewSlotId): Deferred<SubmitResult>? {
        if (readOnly) return null
        endLiveEdit()
        val slot = stored.views[slotId] ?: return null
        val ordered = slots
        val index = ordered.indexOfFirst { it.first == slotId }
        if (slotId == activeSlotId) activeSlotOverride = ordered.getOrNull(index + 1)?.first ?: ordered.getOrNull(index - 1)?.first
        return submit(listOf(planRemoveSlot(blockId, slotId)), "Remove “${viewOf(slot).name}” from this page")
    }

    /** **Restore** of a deleted saved view (the placeholder, the manage dialog): every page showing it gets it back. */
    fun restoreSavedView(savedViewId: SavedViewId, name: String): Deferred<SubmitResult>? =
        submit(listOf(planRestoreSavedView(savedViewId)), "Restore “$name”")

    /** "Delete everywhere" (the manage dialog, after its confirmation): blocks showing it keep a placeholder (D11.4). */
    fun deleteSavedView(savedViewId: SavedViewId, name: String): Deferred<SubmitResult>? =
        submit(listOf(planDeleteSavedView(savedViewId)), "Delete “$name” everywhere")

    /** Renames saved view [savedViewId] on every page (`planRenameSavedView`); a blank or unchanged name writes nothing. */
    fun renameSavedView(savedViewId: SavedViewId, name: String): Deferred<SubmitResult>? {
        if (readOnly) return null
        val trimmed = name.trim().take(io.hiki.core.databases.DatabaseLimits.MAX_NAME_LENGTH)
        if (trimmed.isEmpty() || trimmed == savedSummary(savedViewId)?.name) return null
        return submit(listOf(planRenameSavedView(savedViewId, trimmed)), "Rename view")
    }

    fun renameView(slotId: ViewSlotId, name: String) {
        if (readOnly) return
        val trimmed = name.trim().take(io.hiki.core.databases.DatabaseLimits.MAX_NAME_LENGTH)
        val slot = slot(slotId)
        if (trimmed.isNotEmpty() && slot != null) {
            if (slot is ViewSlot.Saved && draft == null) {
                // "on every page": the saved view's name (`planRenameSavedView`), only while it is live.
                if (savedState(slot) is SavedViewState.Live && trimmed != viewOf(slot).name) {
                    submit(listOf(planRenameSavedView(slot.savedViewId, trimmed)), "Rename view")
                }
            } else {
                updateView(slotId, "Rename view") { it.copy(name = trimmed) }
            }
        }
        renamingSlotId = null
    }

    /**
     * Saves the active (local) view as a reusable view named [name] (`planSaveAsReusableView`: `savedView.create` and
     * the slot showing it, one operation); the slot then shows the saved view. Null if it isn't a local view or the
     * name is refused.
     */
    fun saveActiveAsReusable(name: String): Deferred<SubmitResult>? {
        if (readOnly) return null
        endLiveEdit()
        if (activeSlot !is ViewSlot.Local) return null
        val (config, write) = plannerBase()
        val planned = planSaveAsReusableView(blockId, config, activeSlotId, SavedViewId.generate(), name)
        if (planned.isEmpty()) return null
        return submit(write + planned, "Save as reusable view “${name.trim()}”")
    }

    /** "Duplicate as a page view": an unlinked copy of a saved view. */
    fun duplicateAsPageView(): Pair<String, Deferred<SubmitResult>?> = duplicateView()

    // endregion

    // region Settings dialog

    /** "Edit view…", the toolbar's `tune`, the summary line: the view editor on the active view ("Edit view"). */
    fun openSettings(section: SettingsSection = SettingsSection.Top) {
        if (readOnly) return
        overlay = null
        commitDraft()
        clearPending()
        beginDraft()
        editorMode = EditorMode.Edit
        startedFromSaved = null
        copyNotice = null
        normalizeActiveBoard()
        settingsSection = section
        settingsOpen = true
    }

    /**
     * A board from before OPS 18 that the server hasn't converted yet (a local database before its first sync) opens in
     * the new model ([normalizeBoard]), so Done writes its options and its query together (ui-databases.md "Migration").
     */
    private fun normalizeActiveBoard() {
        val currentRegistry = registry ?: return
        val view = activeView
        if (view.kind != ViewKind.Board || view.board != null) return
        updateView { normalizeBoard(it, currentRegistry, hostTypes) }
    }

    /**
     * Done / Add view / Insert view / Create database (ui-databases.md "The view editor"): one operation and one undo
     * step, "Edit view (‹name›)", "Add view “‹name›”" or "Create database “‹name›”"; nothing when an edit changed
     * nothing. Returns the submission and the label of its snackbar (null: no snackbar).
     */
    fun finishSettings(): Pair<Deferred<SubmitResult>, String>? {
        val name = activeView.name
        val mode = editorMode
        settingsOpen = false
        isNewBlock = false
        clearPending()
        copyNotice = null
        editorMode = EditorMode.Edit
        return when (mode) {
            EditorMode.Edit -> {
                commitDraft("Edit view ($name)")
                null
            }
            EditorMode.NewView -> {
                val linked = startedFromSaved != null && activeSlot is ViewSlot.Saved
                startedFromSaved = null
                val label = if (linked) "Insert saved view “$name”" else "Add view “$name”"
                commitDraft(label)?.let { it to if (linked) "Inserted the saved view “$name”" else "Added the view “$name”" }
            }
            EditorMode.NewDatabase -> {
                startedFromSaved = null
                val edited = draft ?: stored
                discardDraft()
                host.createBlock(renderDatabaseBlock(edited), "Create database “$name”")?.let { it to "Created the database “$name”" }
            }
        }
    }

    /** Cancel, ✕, Esc or the scrim: everything as it was; a new view or a new database is not created. */
    fun cancelSettings() {
        discardDraft()
        clearPending()
        settingsOpen = false
        copyNotice = null
        startedFromSaved = null
        if (editorMode == EditorMode.NewView) activeSlotOverride = slotBeforeNewView
        editorMode = EditorMode.Edit
        if (isNewBlock) {
            isNewBlock = false
            host.removeBlock()
        }
    }

    /** What the view editor is doing (its title and confirm button). */
    var editorMode: EditorMode by mutableStateOf(if (isNew) EditorMode.NewDatabase else EditorMode.Edit)
        private set

    /** A new view or database started from this saved view (the kind dropdown's "Start from a saved view"). */
    var startedFromSaved: SavedViewId? by mutableStateOf(null)
        private set

    /**
     * Collapsed swimlanes, per view and lane key ("‹slot›/‹lane›"): remembered on this device for the session (not
     * synced, no undo; ui-databases.md "Collapsed lanes").
     */
    val collapsedLanes = androidx.compose.runtime.mutableStateMapOf<String, Boolean>()

    /** The active view before "New view" (Cancel goes back to it). */
    private var slotBeforeNewView: ViewSlotId? = null

    /** The editor's "Copied the query of “…”" notice: the view copied from and the view as it was before (its Undo). */
    var copyNotice: Pair<String, ViewConfig>? by mutableStateOf(null)
        private set

    /** The names of the block's other live views (default names are numbered past them). */
    private fun otherNames(): List<String> = slots.filter { it.first != activeSlotId }.map { viewOf(it.second).name }

    /**
     * `+` → a kind or a saved view (ui-databases.md "Adding a view", decided V4/V5): the editor opens as "New view" on a
     * draft slot after the last one with the active view's **source types only**; nothing is written until Add view.
     */
    fun openNewView(kind: ViewKind, saved: SavedViewId? = null) {
        if (readOnly) return
        val currentRegistry = registry ?: return
        overlay = null
        commitDraft()
        clearPending()
        val sources = activeQuery.sources
        val names = slots.map { viewOf(it.second).name }
        beginDraft()
        val currentDraft = draft ?: return
        val newSlotId = ViewSlotId.generate()
        val position = FractionalIndex.between(currentDraft.views.values.maxOfOrNull { it.position }, null)
        val view = newViewDraft(sources, kind, currentRegistry, names, hostTypes)
        draft = currentDraft.copy(views = currentDraft.views + (newSlotId to ViewSlot.Local(position, view = view)))
        slotBeforeNewView = activeSlotId
        activeSlotOverride = newSlotId
        editorMode = EditorMode.NewView
        startedFromSaved = null
        copyNotice = null
        settingsSection = SettingsSection.Top
        settingsOpen = true
        if (saved != null) pickSaved(saved)
    }

    /**
     * The kind dropdown's "Show as" (ui-databases.md "Changing the kind"): [withKind] on the draft; a new view started
     * from a saved view leaves it and becomes a new local view of [kind].
     */
    fun pickKind(kind: ViewKind) {
        if (readOnly) return
        val currentRegistry = registry ?: return
        val slot = activeSlot
        if (startedFromSaved != null && editorMode != EditorMode.Edit) {
            startedFromSaved = null
            val view = newViewDraft(activeQuery.sources, kind, currentRegistry, otherNames(), hostTypes)
            replaceDraftSlot(ViewSlot.Local(slot.position, view = view))
            return
        }
        updateView { withKind(it, kind, currentRegistry, activeQuery.sources, hostTypes, otherNames()) }
    }

    /** "Start from a saved view" (new view, new database): linked by default (decided V7). */
    fun pickSaved(savedViewId: SavedViewId) {
        if (readOnly) return
        startedFromSaved = savedViewId
        replaceDraftSlot(ViewSlot.Saved(activeSlot.position, savedViewId = savedViewId))
    }

    /** The saved band's **Linked** / **As a copy**: the saved slot, or a local view with the saved view's configuration. */
    fun setLinked(linked: Boolean) {
        if (readOnly) return
        val savedViewId = startedFromSaved ?: return
        val position = activeSlot.position
        if (linked) {
            replaceDraftSlot(ViewSlot.Saved(position, savedViewId = savedViewId))
        } else {
            val view = savedRows[savedViewId]?.view ?: return
            replaceDraftSlot(ViewSlot.Local(position, view = view))
        }
    }

    /** Whether the new view shows the saved view linked (its query is read-only here). */
    val linkedSaved: Boolean get() = startedFromSaved != null && activeSlot is ViewSlot.Saved

    private fun replaceDraftSlot(slot: ViewSlot) {
        val currentDraft = draft ?: return
        draft = currentDraft.copy(views = currentDraft.views + (activeSlotId to slot))
    }

    /**
     * "Copy query from" (decided V3/V8: a one-time copy of the query only): [from]'s query replaces the active view's in
     * the editor's draft ([withCopiedQuery]); the notice's Undo restores the view as it was before.
     */
    fun copyQueryFrom(from: ViewConfig) {
        if (readOnly) return
        val currentRegistry = registry ?: return
        val before = activeView
        updateView { withCopiedQuery(it, from, currentRegistry, hostTypes) }
        copyNotice = from.name to before
    }

    /** The copy notice's **Undo**: the query (and the columns it brought or took) as before the copy. */
    fun undoCopy() {
        val (_, before) = copyNotice ?: return
        updateView { current -> current.copy(query = before.query, columns = before.columns) }
        copyNotice = null
    }

    /** The views a query can be copied from: this block's other live views (local, or live saved ones). */
    fun copyCandidates(): List<ViewConfig> = slots.filter { it.first != activeSlotId }.mapNotNull { (_, slot) ->
        when (slot) {
            is ViewSlot.Local -> slot.view
            is ViewSlot.Saved -> (savedState(slot) as? SavedViewState.Live)?.view
        }
    }

    /** The view menu's "Copy query from ▸": the editor opens ("Edit view") with the copy in its draft. */
    fun openSettingsWithCopy(from: ViewConfig) {
        if (readOnly) return
        openSettings()
        copyQueryFrom(from)
    }

    // endregion

    // region Edits through the view (D7.3: `planCellEdit`, `planBoardMove`, `planNewInView`)

    fun row(rowKey: String): DatabaseRow? = result.rows.asSequence().flatMap { sequenceOf(it) + it.instances.asSequence() }.firstOrNull { it.key == rowKey }

    /** Where edits run (the block's composition scope: on the UI thread); set by [DatabaseBlock]. */
    internal var editScope: CoroutineScope? = null

    /** Edits run one after another: each plans from the stored rows after the previous one committed. */
    private val editLock = Mutex()
    private var lastEdit: Deferred<SubmitResult>? = null

    /**
     * Plans an edit of [pageId] from its stored rows (`engine.pageRows`, D4.7 proposed 58) and submits it as one
     * operation named [label]; [onSubmitted] gets the submission (a snackbar's Undo), [onNothing] runs when the plan
     * writes nothing. The page stays in the view ([keep]) when something is written.
     */
    fun edit(
        pageId: PageId,
        label: String? = null,
        onSubmitted: (Deferred<SubmitResult>) -> Unit = {},
        onNothing: () -> Unit = {},
        plan: (List<PropertyValueRow>) -> List<Change>,
    ) {
        if (readOnly) return
        val scope = editScope ?: return
        scope.launch {
            editLock.withLock {
                lastEdit?.await()
                val changes = plan(backend.pageRows(pageId))
                if (changes.isEmpty()) {
                    onNothing()
                    return@withLock
                }
                keep(pageId)
                val submitted = host.submit(changes, label) ?: return@withLock
                lastEdit = submitted
                onSubmitted(submitted)
            }
        }
    }

    /**
     * Writes [value] into [item] (`planCellEdit`, D7.3); null clears it (Empty if allowed, else the value is deleted:
     * missing). The same value writes nothing (proposed 65).
     */
    fun setValue(row: DatabaseRow, field: CatalogueField, item: CellItem, value: PropertyValue?) {
        if (readOnly) return
        val cell = item.cell ?: return
        val currentRegistry = registry ?: return
        edit(item.pageId, label = "Edit ${field.name}") { rows -> planCellEdit(cell, value, currentRegistry, rows) }
        flash(row.key)
    }

    fun setTitle(row: DatabaseRow, title: String) {
        if (readOnly) return
        if (title == row.title) return
        keep(row.pageId)
        host.submit(listOf(Change.PageRename(row.pageId, title)), "Rename “${title.ifEmpty { "Untitled" }}”")
        flash(row.key)
    }

    fun setTags(row: DatabaseRow, tags: List<String>) {
        if (readOnly) return
        edit(row.pageId, label = "Edit tags") { rows -> planSetTags(row.pageId, tags, rows) { ElementId.generate() } }
        flash(row.key)
    }

    /**
     * Drops [card] on the board column of [to] (null: "No value"), `planBoardMove` (D7.3). [onRefused] gets the
     * property's name when it may not be empty ("status can’t be empty"); [onSubmitted] the move's submission and the
     * column's label.
     */
    fun moveCard(
        card: DatabaseRow,
        to: ChoiceId?,
        onRefused: (String) -> Unit,
        onSubmitted: (Deferred<SubmitResult>, String) -> Unit,
        lane: LaneTarget? = null,
        laneLabel: String? = null,
    ) {
        if (readOnly) return
        val property = result.boardProperty ?: return
        val currentRegistry = registry ?: return
        val definition = currentRegistry.property(property) ?: return
        val choiceLabel = to?.let { id -> (definition.valueType as? ValueType.Select)?.choices?.firstOrNull { it.id == id }?.label } ?: "No value"
        val where = if (lane != null && laneLabel != null) "$choiceLabel · $laneLabel" else choiceLabel
        var refused: String? = null
        edit(
            card.pageId,
            label = "Move “${card.title.ifEmpty { "Untitled" }}” to $where",
            onSubmitted = { onSubmitted(it, where) },
            onNothing = { refused?.let(onRefused) },
        ) { rows ->
            when (val move = planBoardMove(card.pageId, property, to, currentRegistry, rows, lane)) {
                is BoardMove.Move -> move.changes
                // The snackbar's whole text (ui-databases.md "Board").
                is BoardMove.Refused -> {
                    refused = "${move.propertyName} can’t be empty"
                    emptyList()
                }
                BoardMove.LaneNotEditable -> {
                    refused = "Cards can’t move between these swimlanes"
                    emptyList()
                }
                BoardMove.Unchanged -> emptyList()
            }
        }
    }

    /**
     * "+ New" (D7.1, D7.3): `planNewInView` on the shown request with [presets] (a board column's value), submitted as
     * one operation "New ‹Type›" (undo deletes the page); the page is kept visible (D7.2). Returns the plan and the
     * submission.
     */
    suspend fun createNew(typeId: TypeId, presets: Map<FieldRef, PropertyValue> = emptyMap()): Pair<NewPagePlan, Deferred<SubmitResult>?> {
        val typeName = registry?.type(typeId)?.name ?: catalogue.types.firstOrNull { it.id == typeId }?.name ?: "page"
        val plan = backend.planNewInView(request, typeId, presets)
        keep(plan.pageId)
        return plan to host.submit(plan.changes, "New $typeName")
    }

    fun flash(rowKey: String) {
        flashes[rowKey] = currentMillis()
    }

    // endregion
}

/** A condition that can be written as code: its operator needs no value, or it has one. */
val Condition.isComplete: Boolean get() = !op.takesValue || operand != io.hiki.core.databases.Operand.None

/** Where the settings dialog opens. */
enum class SettingsSection { Top, Source, Conditions, Properties, EditAsText }

/** The view editor's flow (ui-databases.md "The view editor"): "Edit view", "New view" (from `+`), "New database" (`/database`). */
enum class EditorMode { Edit, NewView, NewDatabase }

private val clockStart = kotlin.time.TimeSource.Monotonic.markNow()

/** Milliseconds on a monotonic clock (row flashes). */
internal fun currentMillis(): Long = clockStart.elapsedNow().inWholeMilliseconds
