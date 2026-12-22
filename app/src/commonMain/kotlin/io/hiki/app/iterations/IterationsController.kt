package io.hiki.app.iterations

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import io.hiki.app.editor.PageEditorState
import io.hiki.app.ui.snackbar.HikiSnackbars
import io.hiki.core.iterations.IterationId
import io.hiki.core.iterations.IterationLimits
import io.hiki.core.iterations.RowDiff
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * An old iteration on screen (docs/ui-iterations.md §4, §5): [iterationId] is the one the banner names (the "from"
 * side); with [showChanges] the page area shows the comparison [iterationId] → [compareTo], else the iteration read-only.
 */
data class IterationScreen(val iterationId: IterationId, val showChanges: Boolean, val compareTo: IterationRef = IterationRef.Now)

/** Something that loads: the old iteration's snapshot, a comparison. */
sealed interface Loadable<out T> {
    data object Loading : Loadable<Nothing>

    data class Ready<T>(val value: T) : Loadable<T>

    /** [message] is the backend's UI-ready refusal ("Connect to view this iteration."). */
    data class Failed(val message: String) : Loadable<Nothing>
}

/** The dialogs of the feature (docs/ui-iterations.md §2, §3, §6). */
sealed interface IterationDialog {
    data object Save : IterationDialog

    data class Restore(val iterationId: IterationId) : IterationDialog

    data class EditMessage(val iterationId: IterationId) : IterationDialog

    data class Delete(val iterationId: IterationId) : IterationDialog

    data object NotAvailableOffline : IterationDialog
}

/** Where the feature has a place in back/forward (docs/ui-iterations.md §4 "Ways out"): an old view, or the phone list. */
enum class IterationsPlace { List, View }

/**
 * The shell's Iterations state (docs/ui-iterations.md): the panel, the old iteration or comparison on screen, the
 * dialogs, "Compare with…" picking, and the actions on [backend]. One per shell, for the open page ([pageId]).
 */
@Stable
class IterationsController(
    val backend: IterationsBackend,
    private val scope: CoroutineScope,
    val nowMillis: () -> Long,
) {
    /** The open page (the shell sets it with [showPage]). */
    var pageId: PageId? by mutableStateOf(null)
        private set

    /** Phones (< 600 dp): the list is full screen and the top bar shows the view's title (the shell sets it). */
    var phone: Boolean by mutableStateOf(false)

    var panelOpen: Boolean by mutableStateOf(false)
        private set

    var screen: IterationScreen? by mutableStateOf(null)
        private set

    var dialog: IterationDialog? by mutableStateOf(null)

    /** "Compare with…" is picking the second iteration for this one. */
    var comparePick: IterationId? by mutableStateOf(null)

    /** The open page's list (null until it arrives). */
    var list: IterationList? by mutableStateOf(null)
        private set

    /** The Now row and the Save dialog's counts. */
    var nowState: NowState by mutableStateOf(NowState.Loading)
        private set

    /** The old iteration the banner names ([screen]'s), and the comparison shown with Show changes. */
    var view: Loadable<IterationView> by mutableStateOf(Loadable.Loading)
        private set
    var comparison: Loadable<IterationComparison> by mutableStateOf(Loadable.Loading)
        private set

    /** The Restore dialog's "Also restore values of N changed rows" (null while it is counted). */
    var restoreRowCount: Int? by mutableStateOf(null)
        private set

    /** The live page's editor (the page registers it): Save writes its pending text first. */
    var liveEditor: PageEditorState? = null

    /** The shell's snackbars. */
    var snackbars: HikiSnackbars? = null

    /** Opens a page (Copy to new page's Open). */
    var openPage: (PageId) -> Unit = {}

    /**
     * Asks the shell to go back when the current history entry is this feature's [place]; false when it isn't (then the
     * place is left directly). The shell sets it (NavigationHistory; the browser's history on the web).
     */
    var requestBack: (IterationsPlace) -> Boolean = { false }

    /** Opening the panel closes the comments panel (one side sheet at a time); the shell sets it. */
    var onPanelOpened: () -> Unit = {}

    private var lastScreen: IterationScreen? = null

    /** A request for a page that is still opening (the sidebar's menu): Save iteration… (true) or the panel (false). */
    private var pending: Pair<PageId, Boolean>? = null
    private var screenFromList = false
    private var pageJobs: List<Job> = emptyList()
    private var screenJob: Job? = null

    init {
        scope.launch {
            backend.events.collect { event ->
                if (event.pageId != pageId) return@collect
                if (event is IterationEvent.Deleted && screen?.iterationId == event.id) leaveScreen()
            }
        }
    }

    /** Where back and forward should know this feature is (null: the page itself). */
    val place: IterationsPlace?
        get() = when {
            screen != null -> IterationsPlace.View
            phone && panelOpen -> IterationsPlace.List
            else -> null
        }

    val rights: IterationRights? get() = list?.rights

    /** Save and Restore: Edit on the page and a server that keeps iterations. */
    val canEdit: Boolean get() = list?.let { it.rights.canEdit && it.availability != IterationsAvailability.NeedsNewerServer } ?: false

    val needsNewerServer: Boolean get() = list?.availability == IterationsAvailability.NeedsNewerServer

    val online: Boolean get() = list?.online ?: true

    fun entry(id: IterationId): IterationEntry? = list?.entries?.firstOrNull { it.id == id }

    /** The newest saved iteration. */
    val latest: IterationEntry? get() = list?.entries?.firstOrNull { it.state == IterationState.Saved }

    // region The open page

    /** The shell's open page (or nothing): follows its list and Now state. */
    fun showPage(newPageId: PageId?) {
        if (newPageId == pageId) return
        pageId = newPageId
        screen = null
        lastScreen = null
        dialog = null
        comparePick = null
        list = null
        nowState = NowState.Loading
        pageJobs.forEach { it.cancel() }
        screenJob?.cancel()
        if (phone) panelOpen = false
        val page = newPageId ?: return
        pageJobs = listOf(
            scope.launch {
                backend.iterations(page).collect { next ->
                    if (pageId != page) return@collect
                    list = next
                    val request = pending
                    if (request != null && request.first == page) {
                        pending = null
                        if (request.second) openSave() else openPanel()
                    }
                }
            },
            scope.launch { backend.now(page).collect { if (pageId == page) nowState = it } },
        )
    }

    // endregion

    // region Panel and screens

    fun togglePanel() {
        if (panelOpen) closePanel() else openPanel()
    }

    fun openPanel() {
        if (pageId == null) return
        panelOpen = true
        onPanelOpened()
    }

    /** Closes the panel; on phones through back when the list is the current history entry. */
    fun closePanel() {
        comparePick = null
        if (phone && screen == null && requestBack(IterationsPlace.List)) return
        panelOpen = false
    }

    /** The panel without history (the shell's back; another side sheet opened). */
    fun leavePanel() {
        comparePick = null
        panelOpen = false
    }

    /** A row: the iteration read-only (one not on this device while offline says so instead). */
    fun open(id: IterationId) {
        val entry = entry(id) ?: return
        if (entry.state != IterationState.Saved) return
        if (!entry.availableOffline && !online) {
            dialog = IterationDialog.NotAvailableOffline
            return
        }
        show(IterationScreen(id, showChanges = false))
    }

    fun compare(from: IterationId, to: IterationRef) {
        comparePick = null
        show(IterationScreen(from, showChanges = true, compareTo = to))
    }

    fun previousOf(id: IterationId): IterationEntry? {
        val entries = list?.entries ?: return null
        val index = entries.indexOfFirst { it.id == id }
        if (index < 0) return null
        return entries.drop(index + 1).firstOrNull { it.state == IterationState.Saved }
    }

    /** "Compare with previous": the previous saved iteration → this one. */
    fun compareWithPrevious(id: IterationId) {
        val previous = previousOf(id) ?: return
        compare(previous.id, IterationRef.Of(id))
    }

    /** The Now row's Compare: latest → now. */
    fun compareLatestWithNow() {
        val newest = latest ?: return
        compare(newest.id, IterationRef.Now)
    }

    /** "Compare with…": picking the other row; the older one → the newer one. */
    fun pick(id: IterationId) {
        val first = comparePick ?: return
        comparePick = null
        if (first == id) return
        val entries = list?.entries.orEmpty()
        val firstIndex = entries.indexOfFirst { it.id == first }
        val secondIndex = entries.indexOfFirst { it.id == id }
        if (firstIndex < secondIndex) compare(id, IterationRef.Of(first)) else compare(first, IterationRef.Of(id))
    }

    private fun show(next: IterationScreen) {
        if (screen == null) screenFromList = phone && panelOpen
        val sameIteration = screen?.iterationId == next.iterationId
        screen = next
        lastScreen = next
        if (phone) panelOpen = false
        load(next, reloadView = !sameIteration)
    }

    private fun load(next: IterationScreen, reloadView: Boolean) {
        val page = pageId ?: return
        screenJob?.cancel()
        if (reloadView) view = Loadable.Loading
        comparison = Loadable.Loading
        screenJob = scope.launch {
            if (reloadView || view !is Loadable.Ready) {
                view = when (val read = backend.read(page, next.iterationId)) {
                    is IterationCall.Ok -> Loadable.Ready(read.value)
                    is IterationCall.Refused -> Loadable.Failed(read.message)
                }
            }
            if (next.showChanges) refreshComparison(page, next)
        }
    }

    private suspend fun refreshComparison(page: PageId, shown: IterationScreen) {
        val answer = backend.diff(page, IterationRef.Of(shown.iterationId), shown.compareTo)
        if (screen != shown) return
        comparison = when (answer) {
            is IterationCall.Ok -> Loadable.Ready(answer.value)
            is IterationCall.Refused -> Loadable.Failed(answer.message)
        }
    }

    /** The banner's Show changes / Hide changes (Show compares with now). */
    fun toggleChanges() {
        val current = screen ?: return
        val next = if (current.showChanges) current.copy(showChanges = false) else current.copy(showChanges = true, compareTo = IterationRef.Now)
        screen = next
        lastScreen = next
        if (next.showChanges) load(next, reloadView = false)
    }

    /** The banner's back arrow, Esc, the phone bar's ←: back when the view is the current history entry. */
    fun closeScreen() {
        if (screen == null) return
        if (requestBack(IterationsPlace.View)) return
        leaveScreen()
    }

    /**
     * Esc (docs/ui-iterations.md §4): cancels "Compare with…", leaves the old view or comparison, closes the phone's
     * list; false when none of them is open (a dialog handles its own Esc).
     */
    fun handleEscape(): Boolean {
        if (dialog != null) return false
        when {
            comparePick != null -> comparePick = null
            screen != null -> closeScreen()
            phone && panelOpen -> closePanel()
            else -> return false
        }
        return true
    }

    /** Leaves the view without history (the shell's back went there): to the list it came from on phones. */
    fun leaveScreen() {
        if (screen == null) return
        screen = null
        screenJob?.cancel()
        if (screenFromList) panelOpen = true
        screenFromList = false
    }

    /** Forward to the view or list again (the shell's history). */
    fun returnTo(place: IterationsPlace) {
        when (place) {
            IterationsPlace.List -> {
                screen = null
                panelOpen = true
            }
            IterationsPlace.View -> lastScreen?.let { previous -> if (entry(previous.iterationId) != null) show(previous) }
        }
    }

    // endregion

    // region Actions

    /**
     * The sidebar's "Save iteration…" / "Iterations" for [page], which the shell opens first: runs once its list is
     * here (the rights decide Save).
     */
    fun request(page: PageId, save: Boolean) {
        if (page == pageId && list != null) {
            if (save) openSave() else openPanel()
        } else {
            pending = page to save
        }
    }

    fun openSave() {
        if (pageId == null || !canEdit) return
        dialog = IterationDialog.Save
    }

    /** Save is enabled for this text (the message is required, decision 3). */
    fun canSave(message: String): Boolean = IterationLimits.normalizeMessage(message) != null

    fun save(message: String) {
        val page = pageId ?: return
        val normalized = IterationLimits.normalizeMessage(message) ?: return
        dialog = null
        scope.launch {
            liveEditor?.takeIf { it.pageId == page }?.flush()
            when (val saved = backend.save(page, normalized)) {
                is IterationCall.Refused -> snackbars?.post(saved.message, null)
                is IterationCall.Ok -> when {
                    !online -> snackbars?.post("Saves when you’re online", null)
                    panelOpen -> snackbars?.post("Iteration saved “$normalized”", null)
                    else -> snackbars?.post("Iteration saved “$normalized”", "Show") { openPanel() }
                }
            }
        }
    }

    /** "Review changes" in the Save dialog: latest → now. */
    fun reviewChanges() {
        dialog = null
        compareLatestWithNow()
    }

    fun editMessage(id: IterationId, message: String) {
        IterationLimits.normalizeMessage(message) ?: return
        dialog = null
        call { backend.editMessage(id, message) }
    }

    fun delete(id: IterationId) {
        dialog = null
        if (screen?.iterationId == id) leaveScreen()
        call(done = "Iteration deleted") { backend.delete(id) }
    }

    fun toggleKeep(id: IterationId) {
        val entry = entry(id) ?: return
        call(done = if (entry.kept) "Goes after ${IterationLimits.AUTOMATIC_RETENTION_DAYS} days" else "Kept until you delete it") { backend.setKept(id, !entry.kept) }
    }

    fun cancelPending(id: IterationId) = call(done = "Won’t be saved") { backend.cancelPending(id) }

    fun dismissFailed(id: IterationId) {
        scope.launch { backend.dismissFailed(id) }
    }

    fun copyToNewPage(id: IterationId) {
        val page = pageId ?: return
        scope.launch {
            when (val copied = backend.copyToNewPage(page, id)) {
                is IterationCall.Refused -> snackbars?.post(copied.message, null)
                is IterationCall.Ok -> snackbars?.post("Copied to a new page", "Open") { openPage(copied.value) }
            }
        }
    }

    private fun call(done: String? = null, action: suspend () -> IterationCall<Unit>) {
        scope.launch {
            when (val answer = action()) {
                is IterationCall.Refused -> snackbars?.post(answer.message, null)
                is IterationCall.Ok -> if (done != null) snackbars?.post(done, null)
            }
        }
    }

    fun openRestore(id: IterationId) {
        val page = pageId ?: return
        if (!canEdit) return
        restoreRowCount = null
        dialog = IterationDialog.Restore(id)
        scope.launch {
            val answer = backend.diff(page, IterationRef.Of(id), IterationRef.Now)
            restoreRowCount = (answer as? IterationCall.Ok)?.value?.diff?.databases?.sumOf { it.rowsChanged } ?: 0
        }
    }

    /** The whole page (docs/iterations.md §9): the backend saves "Before restoring" first; one undo step. */
    fun restore(id: IterationId, withRows: Boolean) {
        dialog = null
        restoreWith(id, RestoreTarget.Page(rowValues = withRows), leave = true) { result ->
            if (result.changed) "Restored “${result.message}”" else "Already the same as “${result.message}”"
        }
    }

    fun restoreBlock(id: IterationId, blockId: BlockId) = restoreWith(id, RestoreTarget.Block(blockId)) { "Block restored" }

    fun restoreValue(id: IterationId, path: String) = restoreWith(id, RestoreTarget.Property(path)) { "Value restored" }

    fun restoreRow(id: IterationId, databaseBlockId: BlockId, row: RowDiff) = restoreWith(id, RestoreTarget.Row(databaseBlockId, row.pageId)) {
        val title = when (row) {
            is RowDiff.Added -> row.row.title
            is RowDiff.Removed -> row.row.title
            is RowDiff.Changed -> row.new.title
        }.ifBlank { "Untitled" }
        if (row is RowDiff.Removed) "“$title” restored" else "Values of “$title” restored"
    }

    private fun restoreWith(id: IterationId, target: RestoreTarget, leave: Boolean = false, message: (RestoreResult) -> String) {
        val page = pageId ?: return
        scope.launch {
            when (val answer = backend.restore(page, id, target)) {
                is IterationCall.Refused -> snackbars?.post(answer.message, null)
                is IterationCall.Ok -> {
                    val result = answer.value
                    if (leave) leaveScreen() else screen?.let { shown -> if (shown.showChanges) refreshComparison(page, shown) }
                    if (result.rowsSkipped > 0) {
                        snackbars?.post("${result.rowsSkipped} ${if (result.rowsSkipped == 1) "row" else "rows"} skipped: you can’t edit them", null)
                    }
                    if (!result.changed) {
                        snackbars?.post(message(result), null)
                        return@launch
                    }
                    snackbars?.post(message(result), "Undo") {
                        scope.launch {
                            when (val undone = backend.undoRestore(result)) {
                                is IterationCall.Refused -> snackbars?.post(undone.message, null)
                                is IterationCall.Ok -> {
                                    screen?.let { shown -> if (shown.showChanges) refreshComparison(page, shown) }
                                    if (result.beforeRestore != null) snackbars?.post("Restore undone. The “Before restoring” iteration stays.", null)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // endregion
}

/** The shell's [IterationsController]; null: no iterations here. */
val LocalShellIterations = staticCompositionLocalOf<IterationsController?> { null }

/**
 * How the read-only editor of an old iteration shows what the editor itself has no data for (docs/ui-iterations.md §4):
 * the frozen properties under the title, and database blocks as their frozen tables.
 */
interface SnapshotPresentation {
    @Composable
    fun Properties()

    /** The frozen table of block [blockId]; null: the block renders as usual. */
    fun blockContent(blockId: BlockId): (@Composable () -> Unit)?
}
