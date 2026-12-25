package io.hiki.app.shell

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalWideNavigationRail
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.WideNavigationRailValue
import androidx.compose.material3.rememberWideNavigationRailState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.testTag
import io.hiki.app.comments.toggleAllThreads
import io.hiki.app.platform.LocalPointerScrollbarInsets
import io.hiki.app.theme.ContentPaneMetrics
import io.hiki.app.theme.ContentPaneTheme
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.hiki.app.editor.HistoryArea
import io.hiki.app.editor.PageEditing
import io.hiki.app.editor.findSeed
import io.hiki.app.files.pickAndUpload
import io.hiki.app.icons.MaterialSymbols
import io.hiki.app.platform.horizontalResizePointerIcon
import io.hiki.app.platform.primaryInputKind
import io.hiki.app.data.SearchLocalSettings
import io.hiki.app.commands.CommandPaletteOverlay
import io.hiki.app.commands.CommandPaletteState
import io.hiki.app.commands.CommandScope
import io.hiki.app.commands.PaletteCommand
import io.hiki.app.commands.commandShortcutLabel
import io.hiki.app.search.PageSearchSource
import io.hiki.app.search.SearchOverlay
import io.hiki.app.search.SearchScope
import io.hiki.app.search.SearchState
import io.hiki.app.search.TreeTitleSearchSource
import io.hiki.app.sidebar.CollapsedRailContent
import io.hiki.app.sidebar.ExpandedSidebarContent
import io.hiki.app.sidebar.InputKind
import io.hiki.app.sidebar.PageId
import io.hiki.app.sidebar.PageTreeEdits
import io.hiki.app.sidebar.PageTreeStore
import io.hiki.app.sidebar.RailIconButton
import io.hiki.app.sidebar.ScrollbarHitRegions
import io.hiki.app.sidebar.SidebarActions
import io.hiki.app.sidebar.SidebarContentState
import io.hiki.app.sidebar.SidebarHost
import io.hiki.app.sidebar.SidebarIdentity
import io.hiki.app.sidebar.PlainSidebarIdentity
import io.hiki.app.sidebar.SidebarLocalSettings
import io.hiki.app.sidebar.SidebarMetrics
import io.hiki.app.sidebar.SidebarNode
import io.hiki.app.sidebar.DeleteMode
import io.hiki.app.sidebar.HistoryConflict
import io.hiki.app.sidebar.HistoryOutcome
import io.hiki.app.sidebar.collapsedRailEntries
import io.hiki.app.sidebar.flattenSidebar
import io.hiki.app.sync.SessionSync
import io.hiki.app.sync.SyncIndicator
import io.hiki.app.sync.SubpropertyConflictActions
import io.hiki.app.sync.SubpropertyConflictDialog
import io.hiki.app.sync.SubpropertyConflictDialogState
import io.hiki.app.sync.UnsavedOperation
import io.hiki.app.data.toSidebar
import io.hiki.app.properties.LocalOpenType
import io.hiki.app.sidebar.FilesHeaderModel
import io.hiki.app.sidebar.TypesHeaderModel
import io.hiki.app.types.Breadcrumb
import io.hiki.app.types.TypeEditing
import io.hiki.app.types.TypeTexts
import io.hiki.app.search.TypeSearchEntry
import io.hiki.app.types.TypeMessages
import io.hiki.app.types.TypeNavigation
import io.hiki.app.types.TypeDescriptionHost
import io.hiki.app.types.TypesContent
import io.hiki.app.types.createAndOpen
import io.hiki.app.types.typeBreadcrumbs
import io.hiki.app.types.typeScreenTitle
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import io.hiki.app.ui.snackbar.HikiSnackbarHost
import io.hiki.app.ui.snackbar.HostStateSnackbars
import io.hiki.app.ui.snackbar.LocalHikiSnackbars
import io.hiki.app.ui.snackbar.HikiSnackbarPlacement
import io.hiki.app.ui.snackbar.LocalHikiSnackbarPlacement
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/** The dialog currently shown on top of the shell. */
private sealed interface ShellDialog {
    data class Rename(val pageId: PageId) : ShellDialog

    /** "Move to…" or, with [mode] Copy, "Copy to…" (another workspace only; move-across-workspaces.md §7). */
    data class Move(val pageId: PageId, val mode: io.hiki.app.move.MoveVerb = io.hiki.app.move.MoveVerb.Move) : ShellDialog

    /** "Move to trash" on a page with subpages: trash them too, or flatten. */
    data class Delete(val pageId: PageId) : ShellDialog

    /** Multiselect's "Move N pages to…" or "Copy N pages to…" (ui-sidebar.md "Multiselect"). */
    data class MovePages(val pageIds: Set<PageId>, val mode: io.hiki.app.move.MoveVerb = io.hiki.app.move.MoveVerb.Move) : ShellDialog

    /** Multiselect's "Delete N pages?": one With subpages / Flatten choice per page with subpages (variant B). */
    data class DeletePages(val pageIds: Set<PageId>) : ShellDialog

    data class Conflict(val conflict: HistoryConflict) : ShellDialog

    data object Trash : ShellDialog

    /** The sync indicator's details. */
    data object SyncDetails : ShellDialog

    /** Changes the server refused ("Show" in the snackbar or the details). */
    data class UnsavedChanges(val operations: List<UnsavedOperation>) : ShellDialog
}

/**
 * The app shell: the sidebar rail on the left and the page content on the right. Below 600 dp window
 * width the rail becomes a modal opened from a top app bar (spec "Narrow windows").
 */
@OptIn(ExperimentalTime::class)
@Composable
fun AppShell(
    store: PageTreeStore,
    settings: SidebarLocalSettings,
    actions: SidebarActions,
    workspaceName: String,
    /** Window-level delivery of Ctrl+Z / Ctrl+Shift+Z / Ctrl+Y (see [ShellShortcuts]). */
    shortcuts: ShellShortcuts,
    /** A storage problem to tell the user once (e.g. no persistent storage in this browser), or null. */
    startupWarning: String? = null,
    /** The session's sync (indicator, rejected changes, workspace change); null in previews without a session. */
    sync: SessionSync? = null,
    /** Opens the server's sign-in page (web, when the browser session ended); null where there is none. */
    onSignIn: (() -> Unit)? = null,
    /** The session's page editors; null in previews (the content area then shows only the page's title). */
    editing: PageEditing? = null,
    /** Global search over the local store; null in previews (titles of the tree only). */
    search: PageSearchSource? = null,
    /** Search's persisted scope and recently opened pages; null in previews (nothing persisted, no recents). */
    searchSettings: SearchLocalSettings? = null,
    /** The type editor (hiki/docs/ui-types.md); null where the store has none (previews): no "Types" header. */
    types: TypeEditing? = null,
    /** Where the content area is (a page, the Types overview, a type); the shell's own unless a test provides one. */
    typeNavigation: TypeNavigation = remember { TypeNavigation() },
    /**
     * The workspace button and switcher, the user row and account menu, and the signed-out banner
     * (hiki/docs/ui-app-identity.md); null: the workspace's name and initials only.
     */
    identity: SidebarIdentity? = null,
    /** Sharing in this workspace (hiki/docs/ui-share.md); null: local-only or embedded, no Share button. */
    sharing: io.hiki.app.sharing.ShellSharing? = null,
    /**
     * A notice shown in the pane instead of the page (ui-share.md §5 "Lost the whole workspace"); [onPaneNoticeLeft]
     * runs once the user opens another page, which ends it.
     */
    paneNotice: (@Composable () -> Unit)? = null,
    onPaneNoticeLeft: () -> Unit = {},
    /** The page export (docs/export.md): the "More" menu's "Export…" opens the Export dialog; null: no Export. */
    pageExporter: io.hiki.app.export.PageExporter? = null,
) {
    val sidebarIdentity = identity ?: remember(workspaceName) { PlainSidebarIdentity(workspaceName) }
    // Sharing (ui-share.md §1, §1.8): the page whose Share dialog is open, and View as (the app as someone else).
    var sharePageId by remember { mutableStateOf<PageId?>(null) }
    // The page whose Export dialog is open (docs/export.md "Export dialog").
    var exportPageId by remember { mutableStateOf<PageId?>(null) }
    var viewAs by remember { mutableStateOf<io.hiki.app.sharing.ViewAsSession?>(null) }
    // A workspace switch: the next shell shows what the last one did beside the tree until it knows (Share, sync,
    // Types, the comment count), so nothing animates or appears late but what changes (WorkspaceSwitchMotion.memory).
    val switchMotion = LocalWorkspaceSwitchMotion.current
    val isOpeningPlaceholder = LocalOpeningPlaceholder.current
    var shareVisible by remember { mutableStateOf(switchMotion?.memory?.shareVisible ?: false) }
    // guest-accounts.md §13: "Share: Invite a guest" needs the share right on the open page; the dialog then opens on
    // the invite view.
    var pageShareable by remember { mutableStateOf(false) }
    var shareStartsOnInvite by remember { mutableStateOf(false) }
    LaunchedEffect(sharePageId) { if (sharePageId == null) shareStartsOnInvite = false }
    // Opened from Workspace settings → Public site (publish.md §11.4): the Publish tab, maybe on the whole workspace.
    var sharePublishStart by remember { mutableStateOf<io.hiki.app.sharing.SharePublishStart?>(null) }
    LaunchedEffect(sharePageId) { if (sharePageId == null) sharePublishStart = null }
    // Access-change notices (ui-share.md §5): pages lost and pages now view-only (by id), their last known titles and
    // parents, the unsaved changes kept on this device, and the notice dialog that is open.
    var lostPages by remember { mutableStateOf<Set<String>>(emptySet()) }
    // Pages that moved to another workspace where the user can view them (page id → target workspace id;
    // move-across-workspaces.md §2.6): the pane says "This page was moved to …" with Open instead of the lost-access text.
    var movedPages by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    // Pages this device moved itself: their move-done snackbar (Undo, Open) already tells it.
    val ownMovedPages = remember { mutableSetOf<String>() }
    var viewOnlyPages by remember { mutableStateOf<Set<String>>(emptySet()) }
    var unsavedChanges by remember { mutableStateOf(0) }
    var noticeDialog by remember { mutableStateOf<io.hiki.app.sharing.NoticeDialog?>(null) }
    val knownPages = remember { mutableMapOf<String, Pair<String, String?>>() }
    // The type share dialog (ui-share.md §2): the type's id, name and page count.
    var shareType by remember { mutableStateOf<Triple<String, String, Int>?>(null) }
    // The account's Inbox (ui-inbox.md), above the shell so it outlives a workspace switch; null: no Inbox row.
    val inbox = io.hiki.app.inbox.LocalInbox.current
    // Every way of opening a page (sidebar, search, links) goes back to the page from the types' screens, and leaves
    // the expanded inbox (ui-inbox.md "Leaving expanded"; opening an item collapses it to the panel first).
    @Suppress("NAME_SHADOWING")
    val actions: SidebarActions = remember(actions, typeNavigation, inbox) {
        NavigatingSidebarActions(actions) {
            typeNavigation.showPage()
            inbox?.onPageOpenedElsewhere()
        }
    }
    if (inbox != null) {
        DisposableEffect(inbox, actions) {
            val open: (String) -> Unit = { pageId -> actions.open(PageId(pageId)) }
            inbox.openInCurrentWorkspace = open
            onDispose { if (inbox.openInCurrentWorkspace === open) inbox.openInCurrentWorkspace = null }
        }
    }
    val tree by store.tree.collectAsState()
    val pinnedPageIds by store.pinnedPageIds.collectAsState()
    val expandedPageIds by settings.expandedPageIds.collectAsState()
    val currentPageId by actions.currentPageId.collectAsState()
    // View as: the rail shows only their tree (§1.8).
    val shownTree = remember(tree, viewAs) { viewAs?.let { view -> io.hiki.app.sharing.treeAsSeenBy(tree, view.visiblePages) } ?: tree }
    // The open page is always visible: collapsed ancestors show just the line down to it (the revealed path).
    val revealedPageId = currentPageId.takeIf { !(types != null && typeNavigation.showsTypes) }
    val rows = remember(shownTree, expandedPageIds, pinnedPageIds, revealedPageId) {
        flattenSidebar(shownTree, expandedPageIds, pinnedPageIds, revealedPageId)
    }
    // The Share button shows only when capabilitiesOn(page).view (§1).
    // ui-properties.md "Restricted viewers": what the viewer may do with the page's properties, from the same policy.
    var propertyCapabilities by remember { mutableStateOf(io.hiki.app.properties.PropertyCapabilities.Member) }
    LaunchedEffect(sharing, currentPageId) {
        if (isOpeningPlaceholder) return@LaunchedEffect
        val pageId = currentPageId
        val capabilities = if (sharing != null && pageId != null) sharing.capabilities(pageId.value) else null
        shareVisible = capabilities?.view == true
        pageShareable = capabilities?.share == true
        propertyCapabilities = capabilities?.let(io.hiki.app.properties.PropertyCapabilities::of) ?: io.hiki.app.properties.PropertyCapabilities.Member
    }
    val trash by store.trash.collectAsState()
    val showsTypes = types != null && typeNavigation.showsTypes
    // The workspace's files (docs/ui-files.md); a link session has no Files page, only its pages' chips.
    val files = editing?.files
    val hasFilesPage = files != null && types != null && identity?.showsWorkspaceActions != false
    // Presence (A28): the page in view has a page subscription; the user is announced on it while the window is
    // visible and "Show others when I'm on a page" is on. The facepile (ui-presence.md, alternative A) shows the others.
    val editorPreferences = io.hiki.app.settings.LocalDevicePreferences.current?.editor
    val showMe = editorPreferences?.settings?.collectAsState()?.value?.showPresence ?: true
    val presenceViewers by remember(sync, currentPageId, showsTypes) {
        val pageId = currentPageId
        if (sync == null || pageId == null || showsTypes) {
            kotlinx.coroutines.flow.flowOf(emptyList())
        } else {
            sync.viewersOf(io.hiki.core.model.PageId(pageId.value))
        }
    }.collectAsState(emptyList())
    // RTC R4 (ui-rtc-carets.md): the others' carets on the page in view, named from the presence list, and the user's
    // own caret sent along with presence (the hub sends it only while the user is announced: never when hidden).
    val pageCarets = remember(sync, currentPageId, showsTypes) {
        if (sync != null && currentPageId != null && !showsTypes) io.hiki.app.presence.PageCarets() else null
    }
    val remoteCarets by remember(sync, currentPageId, showsTypes) {
        val pageId = currentPageId
        if (sync == null || pageId == null || showsTypes) {
            kotlinx.coroutines.flow.flowOf(emptyList())
        } else {
            sync.caretsOf(io.hiki.core.model.PageId(pageId.value))
        }
    }.collectAsState(emptyList())
    if (pageCarets != null && sync != null) {
        val caretPeople = remember(presenceViewers) { io.hiki.app.presence.caretPeople(presenceViewers) }
        val shown = remember(remoteCarets, caretPeople) { io.hiki.app.presence.shownCarets(remoteCarets, caretPeople) }
        val caretScope = rememberCoroutineScope()
        androidx.compose.runtime.SideEffect {
            if (pageCarets.carets != shown) pageCarets.carets = shown
            val pageId = currentPageId
            pageCarets.reportLocal = { caret ->
                if (pageId != null) caretScope.launch { sync.reportCaret(io.hiki.core.model.PageId(pageId.value), caret) }
            }
        }
    }
    // RTC R3: editors write typing every 100 ms while someone else is on their page (docs/rtc.md §4.2).
    LaunchedEffect(sync, editing) {
        val session = sync ?: return@LaunchedEffect
        editing?.othersPresentSource?.value = { pageId ->
            session.viewersOf(pageId).map { viewers -> viewers.isNotEmpty() }.distinctUntilChanged()
        }
        // Embeds (docs/embeds.md §2.3): a live subscription per source page shown, and the others' carets on it.
        editing?.embedLive = object : io.hiki.app.embeds.EmbedLiveSources {
            override suspend fun subscribe(pageId: io.hiki.core.model.PageId): Boolean = session.openEmbedSubscription(pageId)

            override suspend fun unsubscribe(pageId: io.hiki.core.model.PageId) = session.closeEmbedSubscription(pageId)

            override fun carets(pageId: io.hiki.core.model.PageId): kotlinx.coroutines.flow.Flow<List<io.hiki.app.presence.ShownCaret>> =
                kotlinx.coroutines.flow.combine(session.caretsOf(pageId), session.viewersOf(pageId)) { carets, viewers ->
                    io.hiki.app.presence.shownCarets(carets, io.hiki.app.presence.caretPeople(viewers))
                }
        }
    }
    val windowVisible by io.hiki.app.sync.AppVisibility.visible.collectAsState()
    LaunchedEffect(sync, currentPageId, showsTypes, showMe, windowVisible) {
        sync?.showPage(currentPageId.takeIf { !showsTypes }?.let { io.hiki.core.model.PageId(it.value) }, announce = showMe && windowVisible)
    }
    // While the overview or a type is open, the "Types" header is selected and no page row is.
    val contentState = SidebarContentState(workspaceName, rows, currentPageId.takeIf { !showsTypes }, pinnedPageIds, trash.size, shownTree, pageSelectionHidden = inbox?.isOpen == true)

    // Multiselect and drag and drop (ui-sidebar.md): the selection outlives the rail (compact modal, collapse) but
    // forgets pages that left the tree.
    val multiselect = remember { io.hiki.app.sidebar.SidebarMultiselectState() }
    LaunchedEffect(shownTree) { multiselect.selection = multiselect.selection.keepOnly(shownTree) }
    // What the user may change, from the session's access policy (docs/accounts.md A20); local workspaces: everything.
    var pageAccess by remember { mutableStateOf(io.hiki.app.sidebar.PageChangeAccess.Unrestricted) }
    // Boards: who may drag a column (the page that holds the view, or the type that holds the choices).
    var boardEditRights by remember { mutableStateOf(io.hiki.app.databases.BoardEditRights.Unrestricted) }
    // Rebuilt when pages are added, moved or removed (not on every title keystroke: it reads the replica's access state).
    val treeShape = remember(tree) {
        buildList {
            fun walk(nodes: List<io.hiki.app.sidebar.SidebarNode>, parent: PageId?) {
                nodes.forEach { node ->
                    add(node.id to parent)
                    walk(node.children, node.id)
                }
            }
            walk(tree, null)
        }
    }
    LaunchedEffect(sync, treeShape) {
        val policy = sync?.accessPolicy()
        boardEditRights = if (policy == null) {
            io.hiki.app.databases.BoardEditRights.Unrestricted
        } else {
            object : io.hiki.app.databases.BoardEditRights {
                override fun canEditPage(pageId: io.hiki.core.model.PageId) = policy.canEdit(pageId)
                override fun canEditType(typeId: io.hiki.core.model.TypeId) = policy.canEditSchema(typeId)
            }
        }
        // Embeds are edited in place only where the user may edit the source (docs/embeds.md §4.4).
        editing?.canEditPage = if (policy == null) ({ _ -> true }) else ({ pageId -> policy.canEdit(pageId) })
        pageAccess = if (policy == null) {
            io.hiki.app.sidebar.PageChangeAccess.Unrestricted
        } else {
            object : io.hiki.app.sidebar.PageChangeAccess {
                override fun canEdit(pageId: PageId): Boolean = policy.canEdit(io.hiki.core.model.PageId(pageId.value))
                override val canCreateTopLevel: Boolean = policy.canCreateTopLevel
            }
        }
    }

    // Every snackbar goes through this state and HikiSnackbarHost, the app's one snackbar (docs/ui-snackbar.md).
    val snackbarHostState = remember { SnackbarHostState() }
    val updateFlow = remember { io.hiki.app.update.UpdateFlowController() }
    // The editor's docked formatting bar (touch) reports itself here, so the snackbar stays above it.
    val snackbarPlacement = remember { HikiSnackbarPlacement() }
    val coroutineScope = rememberCoroutineScope()
    // Iterations (docs/ui-iterations.md): the open page's saved snapshots, their panel, views and dialogs; null without
    // a backend.
    val iterationsBackend = io.hiki.app.iterations.LocalIterationsBackend.current
    val iterations = remember(iterationsBackend) {
        iterationsBackend?.let { backend -> io.hiki.app.iterations.IterationsController(backend, coroutineScope) { Clock.System.now().toEpochMilliseconds() } }
    }
    val iterationsPageId = currentPageId.takeIf { !showsTypes }?.let { io.hiki.core.model.PageId(it.value) }
    LaunchedEffect(iterations, iterationsPageId) { iterations?.showPage(iterationsPageId) }
    // Web links' favicons through this account's server (docs/links.md §3.5); globes without a session.
    val faviconImages = remember(sync) { sync?.let { io.hiki.app.links.FaviconImages(it.favicons, coroutineScope) } }
    var dialog by remember { mutableStateOf<ShellDialog?>(null) }

    fun dismissUndoSnackbar() {
        snackbarHostState.currentSnackbarData?.dismiss()
    }

    // Moving and copying to other workspaces (hiki/docs/move-across-workspaces.md §7): the seam, null without one.
    val moveBackend = io.hiki.app.move.LocalMoveBackend.current
    // "Copy to…" needs the seam (it only goes to other workspaces); the remembered SidebarHost reads it through this.
    val currentMoveBackend by androidx.compose.runtime.rememberUpdatedState(moveBackend)

    /**
     * After a move or copy to another workspace: "Moved “X” to Ontic Labs. Book: brought a copy" with **Open** and
     * **Undo** (decided 2026-11-24). Undo is offered for 10 minutes ([MoveResult.undoUntilEpochMillis]): the snackbar
     * stays that long unless another one replaces it or it is closed. Ctrl+Z doesn't undo it.
     */
    fun showMoveDone(result: io.hiki.app.move.MoveResult, singleTitle: String?, count: Int) {
        val backend = moveBackend ?: return
        dismissUndoSnackbar()
        coroutineScope.launch {
            val window = result.undoUntilEpochMillis - Clock.System.now().toEpochMilliseconds()
            val visuals = io.hiki.app.ui.snackbar.HikiSnackbarVisuals(
                message = io.hiki.app.move.MoveTexts.doneText(result, singleTitle, count),
                actionLabel = "Undo",
                secondaryActionLabel = "Open",
                onSecondaryAction = {
                    result.rootPageIds.firstOrNull()?.let { root -> coroutineScope.launch { backend.openIn(result.targetWorkspaceId, root) } }
                },
                withDismissAction = true,
                duration = SnackbarDuration.Indefinite,
            )
            val undo = kotlinx.coroutines.withTimeoutOrNull(window.coerceAtLeast(0L)) {
                snackbarHostState.showSnackbar(visuals) == SnackbarResult.ActionPerformed
            } == true
            if (!undo) return@launch
            val message = when (val call = backend.undo(result.moveId)) {
                is io.hiki.app.move.MoveCall.Done -> io.hiki.app.move.MoveTexts.undoneText(result, singleTitle, count)
                else -> io.hiki.app.move.MoveTexts.failureText(call, result.targetWorkspaceName).orEmpty()
            }
            snackbarHostState.showSnackbar(message)
        }
    }

    /** Link forwarding (§3.3): a link to a page that isn't here offers "Open in <workspace>" when the caller can open it there. */
    fun forwardLink(pageId: String) {
        val backend = moveBackend ?: return
        dismissUndoSnackbar()
        coroutineScope.launch {
            val location = backend.locate(pageId)
            val forward = io.hiki.app.move.MoveForwarding.snackbar(location)
            val open = snackbarHostState.showSnackbar(forward.message, forward.actionLabel, duration = SnackbarDuration.Long) == SnackbarResult.ActionPerformed
            if (open && location != null) backend.openIn(location.workspaceId, pageId)
        }
    }

    /**
     * Pages that moved to another workspace while another page is open (move-across-workspaces.md §2.6): "“Reading list”
     * was moved to Ontic Labs" with **Open**. Only the moved roots are named (their subpages went along); nothing when
     * the open page is among them (the pane says it) or this device made the move (its own snackbar has Undo and Open).
     */
    fun showMovedElsewhere(moved: Map<String, String>) {
        val backend = moveBackend ?: return
        val open = currentPageId?.value
        if (open != null && open in moved) return
        val roots = moved.keys.filter { pageId ->
            val known = knownPages[pageId] ?: return@filter false
            val parent = known.second
            (parent == null || parent !in moved) && pageId !in ownMovedPages
        }
        val target = roots.firstOrNull()?.let(moved::getValue) ?: return
        val sameTarget = roots.filter { moved[it] == target }
        coroutineScope.launch {
            val message = io.hiki.app.sharing.movedPagesSnackbarText(sameTarget.mapNotNull { knownPages[it]?.first }, backend.workspaceName(target))
            dismissUndoSnackbar()
            val result = snackbarHostState.showSnackbar(message, actionLabel = "Open", withDismissAction = true, duration = SnackbarDuration.Long)
            if (result == SnackbarResult.ActionPerformed) backend.openIn(target, sameTarget.first())
        }
    }

    /**
     * Runs an undo or redo; a conflict opens the "Changed on another device" dialog. A step with a label (database
     * edits, databases.md D10.1) shows "Undone: ‹label›" with Redo / "Redone: ‹label›" with Undo when [opposite] (the
     * other direction in the same history) is given (ui-databases.md "Undo and redo", proposed).
     */
    fun runLabelledHistoryStep(step: suspend () -> HistoryOutcome, opposite: (suspend () -> HistoryOutcome)?) {
        dismissUndoSnackbar()
        coroutineScope.launch {
            val outcome = step()
            if (outcome is HistoryOutcome.Conflict) dialog = ShellDialog.Conflict(outcome.conflict)
            val labelled = io.hiki.app.ui.snackbar.labelledHistorySnackbar(outcome)
            if (labelled != null && opposite != null) {
                val result = snackbarHostState.showSnackbar(
                    message = labelled.first,
                    actionLabel = labelled.second,
                    duration = SnackbarDuration.Long,
                )
                if (result == SnackbarResult.ActionPerformed) runLabelledHistoryStep(opposite, step)
            }
        }
    }

    /** Runs an undo or redo without the labelled snackbar (a snackbar's Undo, Undo anyway). */
    fun runHistoryStep(step: suspend () -> HistoryOutcome) = runLabelledHistoryStep(step, opposite = null)

    /** Trashes the page and offers Undo, which goes through the undo stack like Ctrl+Z. */
    fun trash(pageId: PageId, title: String, mode: DeleteMode) {
        coroutineScope.launch {
            if (!actions.delete(pageId, mode)) return@launch
            dismissUndoSnackbar()
            val result = snackbarHostState.showSnackbar(
                message = when (mode) {
                    DeleteMode.WithSubpages -> "“$title” moved to trash"
                    DeleteMode.Flatten -> "“$title” moved to trash, subpages kept"
                },
                actionLabel = "Undo",
                duration = SnackbarDuration.Long,
            )
            // Any later change or undo dismisses this snackbar first, so the newest group is still this one.
            if (result == SnackbarResult.ActionPerformed) runHistoryStep(actions::undo)
        }
    }

    /**
     * A bulk result in the snackbar: the skipped picks first (decision 4: "2 of 5 are skipped: …"), then what happened,
     * with Undo (one undo group) when something changed.
     */
    fun showBulkResult(skipNotice: String?, done: String?) {
        val message = listOfNotNull(skipNotice, done).joinToString(" ")
        if (message.isEmpty()) return
        dismissUndoSnackbar()
        coroutineScope.launch {
            val result = snackbarHostState.showSnackbar(
                message = message,
                actionLabel = if (done != null) "Undo" else null,
                withDismissAction = done == null,
                duration = SnackbarDuration.Long,
            )
            if (result == SnackbarResult.ActionPerformed) runHistoryStep(actions::undo)
        }
    }

    /** Multiselect's trash with the dialog's [choices] (pages without subpages: With subpages). */
    fun trashPages(pageIds: Set<PageId>, choices: Map<PageId, DeleteMode>) {
        val currentTree = store.tree.value
        val plan = io.hiki.app.sidebar.BulkPageRules.planDelete(currentTree, pageIds, pageAccess)
        val notice = io.hiki.app.sidebar.BulkPageRules.skipNotice(plan.skipped, plan.pickedCount)
        val steps = io.hiki.app.sidebar.BulkPageRules.deleteSteps(currentTree, plan.deletable, choices)
        multiselect.clear()
        if (steps.isEmpty()) {
            showBulkResult(notice, null)
            return
        }
        coroutineScope.launch {
            val trashed = actions.deleteAll(steps)
            if (trashed == 0) return@launch
            val pages = io.hiki.app.sidebar.pagesText(plan.deletable.size)
            val kept = if (steps.any { it.second == DeleteMode.Flatten }) ", some subpages kept" else ""
            showBulkResult(notice, "$pages moved to trash$kept")
        }
    }

    /** Multiselect's move of [pageIds] (their roots) under [parentId] before [beforePageId]. */
    fun moveSelectedPages(pageIds: Set<PageId>, parentId: PageId?, beforePageId: PageId?) {
        val currentTree = store.tree.value
        val plan = io.hiki.app.sidebar.BulkPageRules.planMove(currentTree, pageIds, pageAccess)
        val notice = io.hiki.app.sidebar.BulkPageRules.skipNotice(plan.skipped, plan.pickedCount)
        val roots = plan.roots.filter { root -> parentId == null || !PageTreeEdits.isSelfOrDescendant(currentTree, root, parentId) }
        multiselect.clear()
        if (roots.isEmpty()) {
            showBulkResult(notice, null)
            return
        }
        val before = io.hiki.app.sidebar.SidebarDropRules.resolveBefore(currentTree, parentId, beforePageId, roots.toSet())
        coroutineScope.launch {
            val moved = actions.moveAll(roots, parentId, before)
            if (moved == 0) return@launch
            val where = parentId?.let { "to “${PageTreeEdits.find(store.tree.value, it)?.title.orEmpty()}”" } ?: "to the top level"
            val what = if (moved == 1) "“${PageTreeEdits.find(store.tree.value, roots.first())?.title.orEmpty()}”" else "$moved pages"
            showBulkResult(notice, "$what moved $where")
        }
    }

    /** Trash for picked pages: the dialog if any deletable one has subpages, else at once. True if trashed at once. */
    fun requestTrashPages(pageIds: Set<PageId>): Boolean {
        val plan = io.hiki.app.sidebar.BulkPageRules.planDelete(store.tree.value, pageIds, pageAccess)
        if (plan.questions.isNotEmpty()) {
            dialog = ShellDialog.DeletePages(pageIds)
            return false
        }
        trashPages(pageIds, emptyMap())
        return plan.deletable.isNotEmpty()
    }

    // Changes the server refused: tell the user once, with a way to see their content.
    LaunchedEffect(sync) {
        sync?.rejectionNotice?.filterNotNull()?.collect { notice ->
            sync.consumeRejectionNotice(notice)
            dismissUndoSnackbar()
            // ui-share.md §5: changes refused after a reconnect because access changed get "… because you no longer have
            // access" with Export; every other refusal keeps the generic snackbar with Show.
            val aboutAccess = notice.operations.isNotEmpty() && notice.operations.all { it.accessRefused }
            val result = snackbarHostState.showSnackbar(
                message = if (aboutAccess) io.hiki.app.sharing.refusedAfterReconnectText(notice.changeCount) else unsavedChangesMessage(notice.changeCount),
                actionLabel = if (aboutAccess) "Export" else "Show",
                withDismissAction = true,
                duration = SnackbarDuration.Long,
            )
            if (result == SnackbarResult.ActionPerformed) {
                if (aboutAccess) {
                    val count = sync.localChanges.unsyncedCount()
                    noticeDialog = io.hiki.app.sharing.NoticeDialog.Export("your pages", count, sync.localChanges.markdown(), "you no longer have access")
                } else {
                    dialog = ShellDialog.UnsavedChanges(notice.operations)
                }
            }
        }
    }
    // Remember every page's title and parent, so a lost page can still be named and its parent offered (§5).
    LaunchedEffect(tree) {
        fun remember(nodes: List<io.hiki.app.sidebar.SidebarNode>, parent: String?) {
            nodes.forEach { node ->
                knownPages[node.id.value] = node.title to parent
                remember(node.children, node.id.value)
            }
        }
        remember(tree, null)
    }
    // Access-change notices (§5): merged until shown; a reconnect's refused changes count as unsaved.
    LaunchedEffect(sync) {
        sync?.accessNotice?.filterNotNull()?.collect { notice ->
            sync.consumeAccessNotice(notice)
            val moved = notice.movedPages.entries.associate { (pageId, target) -> pageId.value to target }
            lostPages = lostPages + notice.lostPages.map { it.value }.filterNot { it in moved }
            movedPages = movedPages + moved
            viewOnlyPages = viewOnlyPages + notice.nowViewOnly.map { it.value }
            unsavedChanges = sync.localChanges.unsyncedCount()
            if (moved.isNotEmpty()) showMovedElsewhere(moved)
        }
    }
    // Pages that moved out shortly before this shell opened (a workspace switch and back): opened again, they still say so.
    LaunchedEffect(sync) {
        val recent = sync?.recentlyMovedOut().orEmpty()
        if (recent.isNotEmpty()) movedPages = recent.entries.associate { (pageId, target) -> pageId.value to target } + movedPages
    }
    // A refused subproperty under a property another device changed away from Group: a dialog (VISION §3).
    val subpropertyConflict = sync?.subpropertyConflicts?.collectAsState()?.value?.firstOrNull()
    val conflictBackend = sync?.conflictBackend
    if (sync != null && conflictBackend != null && subpropertyConflict != null) {
        val conflictState = remember(subpropertyConflict) { SubpropertyConflictDialogState(subpropertyConflict) }
        val conflictActions = remember(conflictBackend) { SubpropertyConflictActions(conflictBackend) }
        fun closeIf(done: Boolean) {
            if (done) sync.consumeSubpropertyConflict(subpropertyConflict)
        }
        SubpropertyConflictDialog(
            state = conflictState,
            onDiscard = { coroutineScope.launch { closeIf(conflictActions.discard(conflictState)) } },
            onMakeGroupAgain = { coroutineScope.launch { closeIf(conflictActions.makeGroupAgain(conflictState)) } },
            onConfirmValues = { choice -> coroutineScope.launch { closeIf(conflictActions.confirmValues(conflictState, choice)) } },
            // Dismissed: the refused change stays among the unsaved changes (sync details → Show).
            onDismiss = { sync.consumeSubpropertyConflict(subpropertyConflict) },
        )
    }
    val workspaceChangeState = sync?.workspaceChange?.collectAsState()
    val workspaceChange = workspaceChangeState?.value
    val syncDetails = sync?.details?.collectAsState()?.value
    // After a switch the icon keeps the last shell's state until the new one has lasted a moment (no blink).
    val shownSyncIndicator = rememberSwitchSettledIndicator(syncDetails?.indicator, switchMotion.takeIf { !isOpeningPlaceholder })

    LaunchedEffect(startupWarning) {
        if (startupWarning != null) {
            snackbarHostState.showSnackbar(startupWarning, withDismissAction = true, duration = SnackbarDuration.Indefinite)
        }
    }

    /**
     * TEMPORARY: the debug "simulate remote edit" for [pageId] (null: the open page). It leaves the undo area as it
     * was before the More menu was opened (PageEditing.restoreAreaBeforeSidebarPress) and says so when nothing
     * changed (e.g. offline).
     */
    fun runSimulatedRemoteEdit(pageId: PageId?) {
        val pressCount = editing?.sidebarPressCount
        coroutineScope.launch {
            val renamed = actions.simulateRemoteEdit(pageId)
            // After the menu closed and focus settled (focus returning to the sidebar would switch the area again).
            withFrameNanos { }
            withFrameNanos { }
            if (pageId != null && pressCount != null) editing.restoreAreaBeforeSidebarPress(pressCount)
            if (!renamed) snackbarHostState.showSnackbar("Debug: no remote edit simulated (no page, or the server can't be reached)")
        }
    }

    val rootFocusRequester = remember { FocusRequester() }

    // Global search (docs/ui-search.md): Ctrl+K, the sidebar's search button; drawn over the whole app.
    val searchState = remember(searchSettings) {
        SearchState(searchSettings?.scope?.value ?: SearchScope.All, onScopeChanged = { scope -> searchSettings?.setScope(scope) })
    }
    val searchSource = search ?: remember(store) { TreeTitleSearchSource { store.tree.value } }
    val recentPageIds = searchSettings?.recentPageIds?.collectAsState()?.value.orEmpty()
    val visitCounts = searchSettings?.visitCounts?.collectAsState()?.value.orEmpty()

    // The command palette (Ctrl+/): search's look with actions; it and search replace each other in place.
    val paletteState = remember { CommandPaletteState() }
    // The open page's outline (docs/ui-outline.md): its page registers it; the top bar, the phone title and Ctrl+Shift+O open it.
    val outlineHost = remember { io.hiki.app.outline.PageOutlineHost() }
    // The open page's spelling: its page registers it; the top bar, F7, the palette and the phone's ⋮ open the sidebar.
    val shellSpelling = remember { ShellSpelling() }
    fun openOutline() {
        if (outlineHost.toggle()) return
        coroutineScope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(io.hiki.app.outline.PageOutline.NO_HEADINGS_MESSAGE)
        }
    }

    fun showSearch() {
        if (searchState.isOpen || dialog != null) return
        // Esc puts the focus back where it was (the editor's caret, a tree row); coming from the palette it is saved.
        if (paletteState.isOpen) paletteState.close() else rootFocusRequester.saveFocusedChild()
        searchState.open()
        // At once, not a frame later: keys typed right after Ctrl+K must not reach the editor.
        searchState.focusField()
    }

    fun closeSearch() {
        if (!searchState.isOpen) return
        searchState.close()
        if (!rootFocusRequester.restoreFocusedChild()) rootFocusRequester.requestFocus()
    }

    /** Opens the palette with [initialQuery] (search's `>` hands over what followed it). */
    fun showPalette(initialQuery: String = "") {
        if (paletteState.isOpen || dialog != null) return
        if (searchState.isOpen) searchState.close() else rootFocusRequester.saveFocusedChild()
        paletteState.open(initialQuery)
        paletteState.focusField()
    }

    fun closePalette() {
        if (!paletteState.isOpen) return
        paletteState.close()
        if (!rootFocusRequester.restoreFocusedChild()) rootFocusRequester.requestFocus()
    }

    /** Runs a palette command where the palette was opened: the focus goes back first (it picks the undo history). */
    fun runPaletteCommand(command: PaletteCommand) {
        if (command.disabledReason != null) return
        closePalette()
        command.run()
    }

    // `>` typed first in search switches to the palette with the rest of the query, as in VS Code.
    LaunchedEffect(searchState) {
        snapshotFlow { searchState.query.text.toString() }.collect { text ->
            if (searchState.isOpen && text.startsWith(">")) {
                searchState.query.clearText()
                showPalette(text.drop(1))
            }
        }
    }

    fun openPageFromSearch(pageId: PageId) {
        searchState.close()
        actions.open(pageId)
        rootFocusRequester.requestFocus()
    }

    /** Search's "Create page “query”": a top-level page with that title, opened with the caret in its body. */
    fun createPageFromSearch(title: String, filters: List<io.hiki.app.search.SearchFilter>) {
        searchState.close()
        rootFocusRequester.requestFocus()
        // With chips the new page gets their tags and types (hiki/docs/ui-search-filters.md), once its editor opens.
        if (filters.isNotEmpty()) {
            editing?.nextNewPageFilters = io.hiki.app.editor.NewPageFilters(
                tags = filters.filterIsInstance<io.hiki.app.search.SearchFilter.Tag>().map { it.name },
                typeIds = filters.filterIsInstance<io.hiki.app.search.SearchFilter.Type>().map { it.typeId },
            )
        }
        actions.newTopLevelPage(title)
    }

    // Back and forward through the pages and types' screens this window showed in this workspace session (roadmap
    // "Navigating page history"): Alt+← / Alt+→ (⌘[ / ⌘] on macOS), the mouse's side buttons, the palette, and on the
    // web the browser's own history ([PlatformNavigationHistory]).
    val navigationHistory = remember { NavigationHistory() }
    val platformHistory = shortcuts.platformHistory
    // The place back or forward is opening: when the content area gets there, it is not recorded as a new visit.
    var pendingNavigation by remember { mutableStateOf<NavigationEntry?>(null) }

    /** The page's Iterations place on top of [entry] (an old view, the phone list), when it is that page's. */
    fun withIterations(entry: NavigationEntry?): NavigationEntry? {
        val controller = iterations ?: return entry
        val place = controller.place ?: return entry
        val page = (entry as? NavigationEntry.Page)?.pageId ?: return entry
        return if (controller.pageId?.value == page.value) NavigationEntry.Iterations(page, place) else entry
    }

    fun locationNow(): NavigationEntry? {
        val pageId = actions.currentPageId.value
        return withIterations(if (types != null) NavigationEntry.of(typeNavigation.destination, pageId) else pageId?.let(NavigationEntry::Page))
    }

    /** Deleted, lost and moved pages and deleted types are skipped. */
    fun isNavigable(entry: NavigationEntry): Boolean = when (entry) {
        is NavigationEntry.Page -> entry.pageId.value !in lostPages && PageTreeEdits.find(store.tree.value, entry.pageId) != null
        NavigationEntry.TypesOverview -> types != null
        NavigationEntry.Files -> types != null && files != null
        is NavigationEntry.Type -> types?.registry?.type(entry.typeId) != null
        is NavigationEntry.Iterations -> iterations != null && entry.pageId.value !in lostPages && PageTreeEdits.find(store.tree.value, entry.pageId) != null
    }

    fun show(entry: NavigationEntry) {
        if (entry == locationNow()) return
        pendingNavigation = entry
        // Back from an old iteration or the phone's list to the page (or the list) leaves that place first.
        val controller = iterations
        if (controller != null && controller.place != null && (entry !is NavigationEntry.Iterations || entry.place != controller.place)) {
            if (controller.place == io.hiki.app.iterations.IterationsPlace.View) controller.leaveScreen() else controller.leavePanel()
        }
        when (entry) {
            is NavigationEntry.Page -> actions.open(entry.pageId)
            NavigationEntry.TypesOverview -> typeNavigation.showOverview()
            NavigationEntry.Files -> typeNavigation.showFiles()
            is NavigationEntry.Type -> typeNavigation.showType(entry.typeId)
            is NavigationEntry.Iterations -> {
                actions.open(entry.pageId)
                if (controller?.pageId?.value == entry.pageId.value && controller.place != entry.place) controller.returnTo(entry.place)
            }
        }
    }

    fun goBackNow() {
        navigationHistory.back(::isNavigable)?.let(::show)
    }

    fun goForwardNow() {
        navigationHistory.forward(::isNavigable)?.let(::show)
    }

    /** Back (Alt+←, the mouse's Back button, "Navigate: Back"); false if there is nothing to go back to. */
    fun navigateBack(): Boolean {
        if (!navigationHistory.canGoBack(::isNavigable)) return false
        platformHistory?.requestBack() ?: goBackNow()
        return true
    }

    fun navigateForward(): Boolean {
        if (!navigationHistory.canGoForward(::isNavigable)) return false
        platformHistory?.requestForward() ?: goForwardNow()
        return true
    }

    val location = withIterations(if (showsTypes) NavigationEntry.of(typeNavigation.destination, currentPageId) else currentPageId?.let(NavigationEntry::Page))
    LaunchedEffect(location) {
        val visited = location ?: return@LaunchedEffect
        val expected = pendingNavigation
        pendingNavigation = null
        if (visited == expected) return@LaunchedEffect
        // The first place of the session is the platform history's starting entry, not a new one.
        val isFirst = navigationHistory.current == null
        if (navigationHistory.record(visited) && !isFirst) platformHistory?.pushed()
    }
    DisposableEffect(platformHistory) {
        val platform = platformHistory ?: return@DisposableEffect onDispose { }
        platform.reset()
        val unregister = platform.listen(onBack = ::goBackNow, onForward = ::goForwardNow)
        onDispose { unregister() }
    }
    // Android: system Back goes to the previous page before it leaves the app.
    io.hiki.app.platform.NavigationBackHandler(enabled = navigationHistory.canGoBack(::isNavigable)) { goBackNow() }
    // The Iterations places go back through this history when they are its current entry (browser and system back too).
    if (iterations != null) {
        SideEffect {
            iterations.requestBack = { place ->
                val current = navigationHistory.current
                if (current is NavigationEntry.Iterations && current.place == place && navigationHistory.canGoBack(::isNavigable)) navigateBack() else false
            }
        }
    }

    /**
     * Ctrl+F / Ctrl+H (⌘⌥F) / F3 / Ctrl+G for the page on screen (docs/ui-find-replace.md §1): opens its find bar (seeded
     * from a one-line selection in the editor) or steps through the matches while it is open. False when no page editor
     * is shown (a type, the inbox expanded) or, for the steps, while the bar is closed: the key then goes on (the browser).
     */
    fun openPageFind(shortcut: ShellShortcut): Boolean {
        if (showsTypes || inbox?.let { it.isOpen && it.isExpanded } == true) return false
        val editor = editing?.current ?: return false
        val bar = editor.findBar ?: return false
        return when (shortcut) {
            ShellShortcut.FindNext -> bar.isOpen.also { open -> if (open) bar.next() }
            ShellShortcut.FindPrevious -> bar.isOpen.also { open -> if (open) bar.previous() }
            ShellShortcut.FindMatchCase -> bar.isOpen.also { open -> if (open) bar.options { toggleMatchCase() } }
            ShellShortcut.FindWholeWord -> bar.isOpen.also { open -> if (open) bar.options { toggleWholeWord() } }
            ShellShortcut.FindRegex -> bar.isOpen.also { open -> if (open) bar.options { toggleRegex() } }
            else -> {
                bar.open(replace = shortcut == ShellShortcut.Replace, seed = editor.findSeed())
                true
            }
        }
    }

    /**
     * Runs a shell shortcut; false (not handled) while a dialog is open, so its text fields keep their own
     * Ctrl+Z and nothing changes underneath a modal dialog.
     */
    fun handleShortcut(shortcut: ShellShortcut): Boolean {
        // Read through the State: the window-level handler is registered once and outlives this composition.
        if (dialog != null || workspaceChangeState?.value != null) return false
        // While the Share dialog is open its fields keep their own keys, and nothing changes underneath.
        if (sharePageId != null) return false
        // Likewise while the Export dialog is open.
        if (exportPageId != null) return false
        // And while an Iterations dialog is open (docs/ui-iterations.md §2, §6).
        if (iterations?.dialog != null) return false
        if (shortcut == ShellShortcut.Export) {
            val pageId = actions.currentPageId.value
            if (pageExporter == null || pageId == null || showsTypes || searchState.isOpen || paletteState.isOpen) return false
            exportPageId = pageId
            return true
        }
        if (shortcut == ShellShortcut.Share) {
            val pageId = actions.currentPageId.value
            if (!shareVisible || pageId == null || searchState.isOpen || paletteState.isOpen) return false
            viewAs = null
            sharePageId = pageId
            return true
        }
        if (shortcut == ShellShortcut.Search) {
            if (searchState.isOpen) closeSearch() else showSearch()
            return true
        }
        if (shortcut == ShellShortcut.CommandPalette) {
            if (paletteState.isOpen) closePalette() else showPalette()
            return true
        }
        // While search or the palette is open its field keeps its own Ctrl+Z, and nothing changes underneath.
        if (searchState.isOpen || paletteState.isOpen) return false
        if (shortcut == ShellShortcut.Outline) {
            // Not for the page hidden behind the expanded inbox.
            if (showsTypes || actions.currentPageId.value == null || inbox?.let { it.isOpen && it.isExpanded } == true) return false
            openOutline()
            return true
        }
        if (shortcut == ShellShortcut.Spelling || shortcut == ShellShortcut.SpellingCorrections) {
            if (showsTypes || inbox?.let { it.isOpen && it.isExpanded } == true) return false
            if (shortcut == ShellShortcut.Spelling) return shellSpelling.toggle()
            val spelling = shellSpelling.current?.takeIf { it.isAvailableNow() } ?: return false
            spelling.requestCorrections()
            return true
        }
        if (shortcut == ShellShortcut.SaveIteration || shortcut == ShellShortcut.Iterations) {
            // docs/ui-iterations.md §1: Ctrl+Alt+S (⌥⌘S) Save iteration…, Ctrl+Alt+H (⌥⌘H) the panel; pages only.
            val controller = iterations ?: return false
            if (showsTypes || controller.pageId == null || inbox?.let { it.isOpen && it.isExpanded } == true) return false
            if (shortcut == ShellShortcut.SaveIteration) {
                if (!controller.canEdit) return false
                controller.openSave()
            } else {
                controller.togglePanel()
            }
            return true
        }
        // In-page find & replace (docs/ui-find-replace.md §1): the open page's bar, when no overlay claimed the key.
        if (shortcut == ShellShortcut.Find || shortcut == ShellShortcut.Replace || shortcut == ShellShortcut.FindNext || shortcut == ShellShortcut.FindPrevious ||
            shortcut == ShellShortcut.FindMatchCase || shortcut == ShellShortcut.FindWholeWord || shortcut == ShellShortcut.FindRegex
        ) {
            return openPageFind(shortcut)
        }
        // Focus picks the history (docs/operations.md §4): the open page's after working in the editor.
        val editorHistory = editing?.historyTarget
        when (shortcut) {
            ShellShortcut.Undo -> runLabelledHistoryStep(editorHistory?.let { editor -> editor::undo } ?: actions::undo, editorHistory?.let { editor -> editor::redo } ?: actions::redo)
            ShellShortcut.Redo -> runLabelledHistoryStep(editorHistory?.let { editor -> editor::redo } ?: actions::redo, editorHistory?.let { editor -> editor::undo } ?: actions::undo)
            ShellShortcut.SimulateRemoteEdit -> runSimulatedRemoteEdit(null)
            ShellShortcut.NavigateBack -> return navigateBack()
            ShellShortcut.NavigateForward -> return navigateForward()
            ShellShortcut.Search, ShellShortcut.Share, ShellShortcut.CommandPalette, ShellShortcut.Export, ShellShortcut.Outline,
            ShellShortcut.SaveIteration, ShellShortcut.Iterations, ShellShortcut.Spelling, ShellShortcut.SpellingCorrections -> Unit
            ShellShortcut.Settings, ShellShortcut.WorkspaceSettings, ShellShortcut.Find, ShellShortcut.Replace, ShellShortcut.FindNext, ShellShortcut.FindPrevious,
            ShellShortcut.FindMatchCase, ShellShortcut.FindWholeWord, ShellShortcut.FindRegex,
            -> return false
            // The app root handles these (ShellShortcuts.registerInterfaceScale).
            ShellShortcut.InterfaceScaleUp, ShellShortcut.InterfaceScaleDown, ShellShortcut.InterfaceScaleReset -> return false
        }
        return true
    }
    // Desktop and web deliver the shortcuts from the window level, whatever has focus (ShellShortcuts).
    DisposableEffect(shortcuts) {
        val handler: (ShellShortcut) -> Boolean = { shortcut -> handleShortcut(shortcut) }
        shortcuts.register(handler)
        onDispose { shortcuts.unregister(handler) }
    }

    // At start and whenever a dialog closes, the shell takes focus. This is only the fallback path for
    // platforms without a window-level key hook (Android with a hardware keyboard).
    LaunchedEffect(dialog == null && workspaceChange == null) {
        if (dialog == null && workspaceChange == null) {
            withFrameNanos { }
            rootFocusRequester.requestFocus()
        }
    }
    val shortcutModifier = Modifier
        .onKeyEvent { event ->
            // Esc leaves an old iteration or comparison, cancels "Compare with…", closes the phone's list (ui-iterations.md §4).
            if (event.type == androidx.compose.ui.input.key.KeyEventType.KeyDown && event.key == androidx.compose.ui.input.key.Key.Escape && iterations?.handleEscape() == true) {
                return@onKeyEvent true
            }
            shellShortcutFor(event)?.let { shortcuts.dispatch(it) } ?: false
        }
        // The mouse's Back and Forward buttons, wherever the pointer is (the web leaves them to the browser's history).
        .then(if (platformHistory == null) Modifier.navigationMouseButtons(shortcuts) else Modifier)
        .focusRequester(rootFocusRequester)
        .focusable()

    val pageTreeCanUndo = actions.canUndo.collectAsState().value
    val pageTreeCanRedo = actions.canRedo.collectAsState().value
    val editorHistory = editing?.historyTarget
    val undoRedo = UndoRedoState(
        canUndo = editorHistory?.canUndo ?: pageTreeCanUndo,
        canRedo = editorHistory?.canRedo ?: pageTreeCanRedo,
        onUndo = { handleShortcut(ShellShortcut.Undo) },
        onRedo = { handleShortcut(ShellShortcut.Redo) },
    )

    val host = remember(actions, snackbarHostState) {
        object : SidebarHost {
            override fun requestRename(pageId: PageId) {
                dialog = ShellDialog.Rename(pageId)
            }

            override fun requestMove(pageId: PageId) {
                dialog = ShellDialog.Move(pageId)
            }

            override val canCopy: Boolean get() = currentMoveBackend != null

            override fun requestCopy(pageId: PageId) {
                dialog = ShellDialog.Move(pageId, io.hiki.app.move.MoveVerb.Copy)
            }

            override fun requestCopyPages(pageIds: Set<PageId>) {
                dialog = ShellDialog.MovePages(pageIds, io.hiki.app.move.MoveVerb.Copy)
            }

            override fun requestDelete(pageId: PageId): Boolean {
                val node = PageTreeEdits.find(store.tree.value, pageId) ?: return false
                if (node.children.isNotEmpty()) {
                    dialog = ShellDialog.Delete(pageId)
                    return false
                }
                trash(pageId, node.title, DeleteMode.WithSubpages)
                return true
            }

            override fun openTrash() {
                dialog = ShellDialog.Trash
            }

            override fun simulateRemoteEdit(pageId: PageId) {
                runSimulatedRemoteEdit(pageId)
            }

            override val canExport: Boolean get() = pageExporter != null

            override fun requestExport(pageId: PageId) {
                exportPageId = pageId
            }

            override val canIterate: Boolean get() = iterations != null

            override val iterationsNeedNewerServer: Boolean get() = iterations?.needsNewerServer == true

            override fun requestSaveIteration(pageId: PageId) {
                val controller = iterations ?: return
                actions.open(pageId)
                controller.request(io.hiki.core.model.PageId(pageId.value), save = true)
            }

            override fun requestIterations(pageId: PageId) {
                val controller = iterations ?: return
                actions.open(pageId)
                controller.request(io.hiki.core.model.PageId(pageId.value), save = false)
            }

            override fun openSearch() {
                showSearch()
            }

            override val access: io.hiki.app.sidebar.PageChangeAccess get() = pageAccess

            override fun requestMovePages(pageIds: Set<PageId>) {
                dialog = ShellDialog.MovePages(pageIds)
            }

            override fun requestDeletePages(pageIds: Set<PageId>): Boolean = requestTrashPages(pageIds)

            override fun movePages(roots: List<PageId>, destination: io.hiki.app.sidebar.MoveDestination) {
                moveSelectedPages(roots.toSet(), destination.parentId, destination.beforePageId)
            }

            override fun pinPages(pageIds: Set<PageId>, pin: Boolean) {
                // In tree order, so the pinned list reads like the tree.
                io.hiki.app.sidebar.BulkPageRules.inTreeOrder(store.tree.value, pageIds).forEach { pageId ->
                    if (pin) actions.pin(pageId) else actions.unpin(pageId)
                }
                multiselect.clear()
            }

            override fun dropPages(pageIds: Set<PageId>, target: io.hiki.app.sidebar.DropTarget, windowPosition: androidx.compose.ui.geometry.Offset) {
                when (target) {
                    is io.hiki.app.sidebar.DropTarget.Into -> moveSelectedPages(pageIds, target.pageId, beforePageId = null)
                    is io.hiki.app.sidebar.DropTarget.Between -> moveSelectedPages(pageIds, target.parentId, target.beforePageId)
                    io.hiki.app.sidebar.DropTarget.Trash -> requestTrashPages(pageIds)
                    io.hiki.app.sidebar.DropTarget.Pin -> pinPages(pageIds, pin = true)
                    io.hiki.app.sidebar.DropTarget.Editor -> {
                        val editor = editing?.current ?: return
                        val links = io.hiki.app.sidebar.BulkPageRules.inTreeOrder(store.tree.value, pageIds).mapNotNull { pageId ->
                            PageTreeEdits.find(store.tree.value, pageId)?.let { node -> io.hiki.core.model.PageId(pageId.value) to node.title }
                        }
                        if (editor.pageLinkDrop?.invoke(windowPosition, links) == true) multiselect.clear()
                    }
                }
            }

            override fun editorDropVerdict(): io.hiki.app.sidebar.DropVerdict {
                val pageId = actions.currentPageId.value
                return when {
                    (types != null && typeNavigation.showsTypes) || pageId == null || editing?.current?.pageLinkDrop == null ->
                        io.hiki.app.sidebar.DropVerdict.Refused("Open a page to insert links")
                    !pageAccess.canEdit(pageId) -> io.hiki.app.sidebar.DropVerdict.Refused("Can’t insert links: this page is view only")
                    else -> io.hiki.app.sidebar.DropVerdict.Allowed
                }
            }
        }
    }

    val syncButton: @Composable () -> Unit = {
        if (syncDetails != null && shownSyncIndicator != null) {
            SyncStatusButton(shownSyncIndicator, onClick = { dialog = ShellDialog.SyncDetails }, workspaceName = workspaceName)
        } else if (isOpeningPlaceholder) {
            switchMotion?.memory?.syncIndicator?.let { indicator -> SyncStatusButton(indicator, onClick = {}, workspaceName = workspaceName) }
        }
    }
    // The Share button (40 dp tonal; `person_add` on phones) before the sync icon; View as shows their level tag instead.
    // "Show others when I'm on a page" from the facepile's list, confirmed by a snackbar (ui-presence.md).
    val changeShowMe: ((Boolean) -> Unit)? = editorPreferences?.let { preferences ->
        { enabled ->
            preferences.setShowPresence(enabled)
            coroutineScope.launch {
                snackbarHostState.currentSnackbarData?.dismiss()
                snackbarHostState.showSnackbar(if (enabled) "Others can see you on pages again" else "Others no longer see you or your cursor")
            }
        }
    }
    val shareAndSync: @Composable () -> Unit = {
        val view = viewAs
        val pageId = currentPageId
        // Spelling (docs/ui-spelling.md): the first one, so that a growing number moves none of the others.
        if (pageId != null && !showsTypes) {
            SpellingTopBarButton(shellSpelling, keepsPlace = isOpeningPlaceholder || switchMotion?.isSwitching == true)
        }
        // Presence before Share (ui-presence.md, alternative A); View as keeps it the user's own (ui-share.md §1.8).
        if (pageId != null && !showsTypes) {
            io.hiki.app.presence.PresenceFacepile(
                model = io.hiki.app.presence.facepileModel(presenceViewers, compact = false, showMe),
                compact = false,
                showMe = showMe,
                onShowMeChange = changeShowMe,
            )
        }
        // Comments (docs/comments.md §2): the open-thread count, opening the panel; before Share.
        val shellComments = io.hiki.app.comments.LocalShellComments.current
        if (pageId != null && !showsTypes && shellComments != null) {
            // Through a switch the button stays (the last count) until the next page has its comments; only the number changes.
            val fallbackCount = switchMotion?.takeIf { isOpeningPlaceholder || it.isSwitching }?.memory?.commentsCount
            io.hiki.app.comments.CommentsTopBarButton(shellComments, compact = false, fallbackCount = fallbackCount)
            if (!isOpeningPlaceholder && switchMotion != null) {
                val liveCount = shellComments.current?.openThreads?.size
                SideEffect { if (liveCount != null) switchMotion.memory.commentsCount = liveCount }
            }
        }
        // Iterations (docs/ui-iterations.md §1): between Comments and Share; toggles the panel (the phone's list).
        if (pageId != null && !showsTypes && iterations != null) io.hiki.app.iterations.IterationsTopBarButton(iterations)
        if (view != null && pageId != null) {
            io.hiki.app.sharing.LevelTag(view.levelOf(pageId.value), Modifier.padding(end = 8.dp))
        } else if (pageId != null && pageId.value in viewOnlyPages && pageId.value !in lostPages) {
            io.hiki.app.sharing.LevelTag("viewOnly", Modifier.padding(end = 8.dp))
        } else if (shareVisible && !showsTypes && pageId != null) {
            io.hiki.app.sharing.ShareTopBarButton(compact = false, onClick = { sharePageId = pageId })
        }
        syncButton()
    }

    // The phone's top bar: Sync, and everything else of [shareAndSync] in ⋮, so the title has room.
    val phonePageMenu: @Composable () -> Unit = {
        val view = viewAs
        val pageId = currentPageId?.takeIf { !showsTypes }
        val shellComments = io.hiki.app.comments.LocalShellComments.current
        val fallbackCount = switchMotion?.takeIf { isOpeningPlaceholder || it.isSwitching }?.memory?.commentsCount
        val liveCount = shellComments?.current?.openThreads?.size
        if (!isOpeningPlaceholder && switchMotion != null) {
            SideEffect { if (pageId != null && liveCount != null) switchMotion.memory.commentsCount = liveCount }
        }
        val level = when {
            pageId == null -> null
            view != null -> view.levelOf(pageId.value)
            pageId.value in viewOnlyPages && pageId.value !in lostPages -> "viewOnly"
            else -> null
        }
        PhonePageMenu(
            page = PhonePageActions(
                onShare = if (pageId != null && level == null && shareVisible) ({ sharePageId = pageId }) else null,
                levelText = level?.let { io.hiki.app.sharing.levelTagText(it) },
                comments = if (pageId == null || shellComments == null) {
                    null
                } else {
                    (liveCount ?: fallbackCount)?.let { count -> PhoneComments(count) { shellComments.toggleAllThreads() } }
                },
                onIterations = iterations?.takeIf { pageId != null && it.pageId != null }?.let { it::togglePanel },
                people = if (pageId == null) {
                    null
                } else {
                    io.hiki.app.presence.facepileModel(presenceViewers, compact = true, showMe)?.let { model -> PhonePeople(model, showMe, changeShowMe) }
                },
                spelling = if (pageId == null) {
                    null
                } else {
                    shellSpelling.available()?.let { spelling -> PhoneSpelling(spelling.session.pageIssues.collectAsState().value.size) { shellSpelling.toggle() } }
                },
            ),
            undoRedo = undoRedo,
        )
    }

    val currentPath = currentPageId?.let { PageTreeEdits.pathTo(tree, it) }.orEmpty()
    val pageBreadcrumbs = currentPath.map { it.title }
    val pageTitle = currentPath.lastOrNull()?.title
    // The types' screens have their own breadcrumbs ("Types / Book", "Types" a link) and title.
    val breadcrumbs = if (showsTypes && types != null) {
        typeBreadcrumbs(typeNavigation.destination, types, typeNavigation)
    } else {
        if (pageTitle == null) emptyList() else pageBreadcrumbs.map { Breadcrumb(it) }
    }
    val currentTitle = if (showsTypes && types != null) typeScreenTitle(typeNavigation.destination, types) else pageTitle
    val pageContent: @Composable (PageContentPlacement) -> Unit = { placement ->
        if (showsTypes && typeNavigation.showsFiles && files != null) {
            // Phones have the title in the top app bar.
            io.hiki.app.files.FilesPage(files, placement.horizontalPadding, placement.topPadding, showTitle = !placement.showBreadcrumbs)
        } else if (showsTypes && types != null) {
            TypesContent(
                editing = types,
                navigation = typeNavigation,
                onOpenPage = { pageId -> actions.open(pageId.toSidebar()) },
                horizontalPadding = placement.horizontalPadding,
                topPadding = placement.topPadding,
                compact = placement.showBreadcrumbs,
                touch = remember { primaryInputKind() } == InputKind.Touch,
                description = editing?.let { pageEditing ->
                    val linkablePages = remember(tree) { linkablePagesOf(tree) }
                    val titles = remember(linkablePages) { linkablePages.associate { it.id to it.title } }
                    TypeDescriptionHost(pageEditing, linkablePages, titles::get, ::handleShortcut)
                },
                header = {
                    if (placement.showBreadcrumbs) {
                        BreadcrumbLine(breadcrumbs)
                        Spacer(Modifier.height(8.dp))
                    }
                },
            )
        } else {
            PageContent(
                editing = editing,
                pageId = currentPageId.takeIf { pageTitle != null },
                breadcrumbs = pageBreadcrumbs,
                title = pageTitle,
                tree = tree,
                onOpenPage = actions::open,
                onHistoryShortcut = ::handleShortcut,
                horizontalPadding = placement.horizontalPadding,
                topPadding = placement.topPadding,
                showBreadcrumbs = placement.showBreadcrumbs,
                outlineHost = outlineHost,
                allowMinimap = placement.minimap,
                // Without Edit on the page (Can comment, Can view) the editor is read only too.
                readOnly = placement.readOnly || currentPageId?.let { !pageAccess.canEdit(it) } == true,
            )
        }
    }
    // View as (§1.8): the banner under the top bar, and the content read-only below Can edit.
    val noticeClipboard = androidx.compose.ui.platform.LocalClipboard.current
    fun openExport(pageTitle: String, reason: String) {
        coroutineScope.launch {
            val currentSync = sync ?: return@launch
            noticeDialog = io.hiki.app.sharing.NoticeDialog.Export(pageTitle, currentSync.localChanges.unsyncedCount(), currentSync.localChanges.markdown(), reason)
        }
    }
    // The pane notice stays until the user opens another page.
    if (paneNotice != null) {
        val shownWith = remember(paneNotice) { currentPageId }
        LaunchedEffect(currentPageId, paneNotice) { if (currentPageId != shownWith) onPaneNoticeLeft() }
    }
    val switchedPageContent: @Composable (PageContentPlacement) -> Unit = { placement ->
        val view = viewAs
        val openPageId = currentPageId?.value
        val movedTarget = openPageId?.let { movedPages[it] }?.takeIf { PageTreeEdits.find(tree, PageId(openPageId)) == null }
        if (paneNotice != null) {
            paneNotice()
        } else if (showsTypes && typeNavigation.showsFiles) {
            // The open page's notices and rights are the page's; every file has its own.
            pageContent(placement)
        } else if (openPageId != null && movedTarget != null) {
            // Moved to a workspace the user can view (move-across-workspaces.md §2.6): the editor closes, the pane says
            // where, and Open goes there. Back in this workspace (Undo), the page is in the tree again and opens as usual.
            val targetName by androidx.compose.runtime.produceState<String?>(null, movedTarget, moveBackend) {
                value = moveBackend?.workspaceName(movedTarget)
            }
            io.hiki.app.sharing.MovedPagePane(
                pageTitle = knownPages[openPageId]?.first,
                workspaceName = targetName,
                onOpen = moveBackend?.let { backend -> { coroutineScope.launch { backend.openIn(movedTarget, openPageId) } } },
                unsaved = unsavedChanges,
                onExport = { openExport(knownPages[openPageId]?.first ?: "this page", "the page moved to another workspace") },
                onDiscard = { noticeDialog = io.hiki.app.sharing.NoticeDialog.Discard(unsavedChanges) },
            )
        } else if (openPageId != null && openPageId in lostPages) {
            // Lost access (§5, alternative A): the editor closes, the pane says so.
            val (title, parent) = knownPages[openPageId] ?: ("this page" to null)
            val parentTitle = parent?.let { knownPages[it]?.first }
            io.hiki.app.sharing.LostAccessPane(
                pageTitles = lostPages.filter { it == openPageId || lostPages.size > 1 }.mapNotNull { knownPages[it]?.first }.ifEmpty { listOf(title) },
                parentTitle = parentTitle?.takeIf { parent !in lostPages },
                unsaved = unsavedChanges,
                onGoTo = parent?.let { parentId -> { actions.open(PageId(parentId)) } },
                onExport = { openExport(title, "you no longer have access") },
                onDiscard = { noticeDialog = io.hiki.app.sharing.NoticeDialog.Discard(unsavedChanges) },
            )
        } else if (view == null && openPageId != null && openPageId in viewOnlyPages) {
            Column(Modifier.fillMaxSize()) {
                io.hiki.app.sharing.ViewOnlyBanner(
                    unsaved = unsavedChanges,
                    onExport = { openExport(knownPages[openPageId]?.first ?: "this page", "this page is now view-only") },
                    onDiscard = { noticeDialog = io.hiki.app.sharing.NoticeDialog.Discard(unsavedChanges) },
                    horizontalPadding = if (placement.showBreadcrumbs) 16.dp else 24.dp,
                )
                // A page: the editor's read-only mode (selection, copy, comments); the types' screens keep the guard.
                if (showsTypes) io.hiki.app.sharing.ReadOnlyGuard(active = true) { pageContent(placement) } else pageContent(placement.copy(readOnly = true))
            }
        } else if (view == null) {
            pageContent(placement)
        } else {
            Column(Modifier.fillMaxSize()) {
                io.hiki.app.sharing.ViewAsBanner(
                    view,
                    onExit = {
                        viewAs = null
                        sharePageId = PageId(view.pageId)
                    },
                    horizontalPadding = if (placement.showBreadcrumbs) 16.dp else 24.dp,
                )
                val level = currentPageId?.let { io.hiki.app.sharing.levelOfWire(view.levelOf(it.value)) } ?: io.hiki.core.access.AccessLevel.None
                val belowEdit = level < io.hiki.core.access.AccessLevel.Edit
                if (showsTypes) io.hiki.app.sharing.ReadOnlyGuard(active = belowEdit) { pageContent(placement) } else pageContent(placement.copy(readOnly = belowEdit))
            }
        }
    }
    // A workspace switch fades the page out and the next workspace's page in (WorkspaceSwitchMotion).
    val shownPageContent: @Composable (PageContentPlacement) -> Unit = { placement ->
        Box(Modifier.fillMaxSize().workspaceSwitchPage()) { switchedPageContent(placement) }
    }
    fun openFiles() {
        typeNavigation.showFiles()
        inbox?.onPageOpenedElsewhere()
    }
    val typesHeader = types?.let { editor ->
        TypesHeaderModel(
            selected = showsTypes && !typeNavigation.showsFiles,
            onOpen = typeNavigation::showOverview,
            onNewType = { editor.createAndOpen(typeNavigation, coroutineScope) },
            files = if (hasFilesPage) FilesHeaderModel(selected = showsTypes && typeNavigation.showsFiles, onOpen = ::openFiles) else null,
        )
    } ?: if (isOpeningPlaceholder && switchMotion?.memory?.hasTypes == true) TypesHeaderModel(
        selected = false, onOpen = {}, onNewType = {},
        files = if (switchMotion.memory.hasFiles) FilesHeaderModel(selected = false, onOpen = {}) else null,
    ) else null
    if (!isOpeningPlaceholder && switchMotion != null) {
        val indicator = shownSyncIndicator
        SideEffect {
            switchMotion.memory.hasTypes = types != null
            switchMotion.memory.hasFiles = hasFilesPage
            switchMotion.memory.shareVisible = shareVisible
            switchMotion.memory.syncIndicator = indicator
        }
    }
    // Working in the sidebar makes Ctrl+Z and the undo buttons act on the page tree again.
    val sidebarInteraction = Modifier
        .pointerInput(editing) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                editing?.onSidebarPressed()
            }
        }
        .onFocusChanged { state -> if (state.hasFocus) editing?.historyArea = HistoryArea.PageTree }

    val snackbars = remember(snackbarHostState) { HostStateSnackbars(snackbarHostState, coroutineScope) { step -> runHistoryStep(step) } }
    // A full workspace (ui-storage.md): the banner's and the details' actions per role.
    val storageFullViewer = sidebarIdentity.storageFullViewer()
    val clipboard = androidx.compose.ui.platform.LocalClipboard.current
    val uriHandler = androidx.compose.ui.platform.LocalUriHandler.current
    val storageUsage = sidebarIdentity.workspaceStorageText(workspaceFull = syncDetails?.indicator == SyncIndicator.StorageFull)
    val storageFullNotice = if (syncDetails?.indicator == SyncIndicator.StorageFull) {
        StorageFullNotice(workspaceName, syncDetails.pendingChanges, storageFullViewer, storageUsage) { action ->
            when (action) {
                StorageFullAction.Details -> dialog = ShellDialog.SyncDetails
                StorageFullAction.AskAdmin -> coroutineScope.launch {
                    io.hiki.app.platform.writeClipboardText(clipboard, askAdminMessage(workspaceName, serverHostOf(syncDetails.serverUrl)))
                    snackbars.show(ASK_ADMIN_COPIED_TEXT, actionLabel = null)
                }
                StorageFullAction.MakeRoom -> storageFullViewer.adminStorageUrl?.let(uriHandler::openUri)
                // The trash, where Empty trash and Delete forever free space (the largest-pages dialog comes later).
                StorageFullAction.FreeUpSpace -> dialog = ShellDialog.Trash
            }
        }
    } else {
        null
    }
    // The command palette's actions: only those that can run now, in the order of each section.
    val settingsHost = io.hiki.app.settings.LocalSettingsHost.current
    val isApple = remember { io.hiki.app.platform.isApplePlatform() }
    val railExpanded by settings.railExpanded.collectAsState()
    val devicePreferences = io.hiki.app.settings.LocalDevicePreferences.current
    val interfaceScale = devicePreferences?.interfaceScale?.collectAsState()?.value ?: io.hiki.app.settings.InterfaceScale.DEFAULT
    val fontThemeDialogs = io.hiki.app.fonts.LocalFontThemeDialogs.current
    val hasCustomFontTheme = fontThemeDialogs?.backend?.customTheme?.collectAsState()?.value != null
    val paletteUriHandler = androidx.compose.ui.platform.LocalUriHandler.current
    val inviteCommands = remember(sharing, currentPageId, paletteState.isOpen) { sharing?.inviteCommands() }
    val filePlatform = io.hiki.app.images.rememberImagePlatform()
    val paletteCommands = buildList {
        val pageId = currentPageId.takeIf { !showsTypes && pageTitle != null }
        if (pageId != null) {
            val canEditPage = pageAccess.canEdit(pageId)
            // In-page find & replace (docs/ui-find-replace.md §7): Replace only where the page can be edited.
            val findEditor = editing?.current?.takeIf { it.findBar != null }
            if (findEditor != null) {
                add(PaletteCommand("page.find", CommandScope.Page, "Find", io.hiki.app.icons.FindSymbols.Search, commandShortcutLabel("F", isApple), listOf("search", "regex", "regular expression", "in page")) { openPageFind(ShellShortcut.Find) })
                if (canEditPage && !findEditor.readOnly) {
                    add(PaletteCommand("page.replace", CommandScope.Page, "Replace", io.hiki.app.icons.FindSymbols.FindReplace, if (isApple) "⌥⌘F" else "Ctrl+H", listOf("replace", "substitute", "search", "regex", "regular expression")) { openPageFind(ShellShortcut.Replace) })
                }
            }
            if (shareVisible && viewAs == null) {
                add(PaletteCommand("page.share", CommandScope.Page, "Share", io.hiki.app.icons.ShareSymbols.Share, commandShortcutLabel("S", isApple, shift = true), listOf("invite", "link", "access", "permissions")) { sharePageId = pageId })
            }
            // guest-accounts.md §13 item 4 (★D3, ★D4): with a page open that the caller may share, disabled with the reason.
            if (inviteCommands != null && shareVisible && pageShareable && viewAs == null) {
                add(
                    PaletteCommand(
                        "share.inviteGuest", CommandScope.Share, "Invite a guest", io.hiki.app.icons.ShareSymbols.PersonPinCircle,
                        keywords = listOf("guest", "new", "someone", "link", "invitation"),
                        disabledReason = inviteCommands.guestInviteDisabledReason,
                    ) {
                        shareStartsOnInvite = true
                        sharePageId = pageId
                    },
                )
            }
            if (canEditPage) {
                add(PaletteCommand("page.rename", CommandScope.Page, "Rename", io.hiki.app.icons.MaterialSymbols.Edit, keywords = listOf("title")) { host.requestRename(pageId) })
                add(PaletteCommand("page.move", CommandScope.Page, "Move", io.hiki.app.icons.MaterialSymbols.DriveFileMove, keywords = listOf("parent")) { host.requestMove(pageId) })
                if (moveBackend != null) {
                    add(PaletteCommand("page.copy", CommandScope.Page, "Copy to another workspace", io.hiki.app.icons.ShareSymbols.ContentCopy, keywords = listOf("duplicate", "workspace")) { host.requestCopy(pageId) })
                }
                add(PaletteCommand("page.subpage", CommandScope.Page, "Add subpage", io.hiki.app.icons.MaterialSymbols.Add, keywords = listOf("new", "child", "create")) { actions.addSubpage(pageId) })
            }
            if (pageId in pinnedPageIds) {
                add(PaletteCommand("page.unpin", CommandScope.Page, "Unpin", io.hiki.app.icons.MaterialSymbols.KeepOff, keywords = listOf("favorite")) { actions.unpin(pageId) })
            } else {
                add(PaletteCommand("page.pin", CommandScope.Page, "Pin", io.hiki.app.icons.MaterialSymbols.Keep, keywords = listOf("favorite")) { actions.pin(pageId) })
            }
            // View-only pages export too (docs/export.md).
            if (pageExporter != null) {
                add(PaletteCommand("page.export", CommandScope.Page, "Export…", io.hiki.app.icons.ShareSymbols.Download, commandShortcutLabel("E", isApple, shift = true), listOf("download", "pdf", "markdown", "html", "save", "print")) { exportPageId = pageId })
            }
            // docs/ui-iterations.md §1: "Page: Save iteration" (Edit on the page) and "Page: Iterations".
            if (iterations != null && iterations.pageId?.value == pageId.value && !iterations.needsNewerServer) {
                if (iterations.canEdit) {
                    add(PaletteCommand("page.saveIteration", CommandScope.Page, "Save iteration", io.hiki.app.icons.FontSymbols.Commit, io.hiki.app.iterations.iterationShortcutLabel("S", isApple), listOf("commit", "snapshot", "version", "checkpoint")) { iterations.openSave() })
                }
                add(PaletteCommand("page.iterations", CommandScope.Page, "Iterations", io.hiki.app.icons.FontSymbols.History, io.hiki.app.iterations.iterationShortcutLabel("H", isApple), listOf("history", "versions", "compare", "restore", "snapshots")) { iterations.openPanel() })
            }
            // docs/ui-outline.md: only while the page has an outline (the palette lists what can run now).
            if (outlineHost.isShown && inbox?.let { it.isOpen && it.isExpanded } != true) {
                add(PaletteCommand("page.outline", CommandScope.Page, "Outline", io.hiki.app.icons.MaterialSymbols.TocSize24, commandShortcutLabel("O", isApple, shift = true), listOf("headings", "table of contents", "toc", "sections", "jump")) { outlineHost.open() })
            }
            // docs/ui-spelling.md: only while the page is checked.
            if (shellSpelling.available() != null) {
                add(PaletteCommand("page.spelling", CommandScope.Page, "Spelling", io.hiki.app.icons.SpellingSymbols.Spellcheck, "F7", listOf("spellcheck", "grammar", "mistakes", "corrections", "typos")) { shellSpelling.toggle() })
            }
            if (canEditPage) {
                add(PaletteCommand("page.trash", CommandScope.Page, "Move to trash", io.hiki.app.icons.MaterialSymbols.Delete, keywords = listOf("delete", "remove")) { host.requestDelete(pageId) })
            }
        }
        // docs/canvas.md §4.4: the open canvas's zoom commands (Shift+1, Shift+2 on the canvas itself).
        io.hiki.app.canvas.ActiveCanvas.current?.let { canvas ->
            add(PaletteCommand("canvas.zoomToFit", CommandScope.Canvas, "Zoom to fit", io.hiki.app.icons.CanvasSymbols.Frame, "Shift+1", listOf("fit all", "overview", "whole canvas")) { canvas.zoomToFit() })
            add(
                PaletteCommand(
                    "canvas.zoomToSelection", CommandScope.Canvas, "Zoom to selection", io.hiki.app.icons.CanvasSymbols.CenterFocus, "Shift+2", listOf("fit selection", "selected items"),
                    disabledReason = if (canvas.hasSelection) null else "Select items on the canvas first",
                ) { canvas.zoomToSelection() },
            )
        }
        if (pageAccess.canCreateTopLevel) {
            add(PaletteCommand("page.new", CommandScope.Page, "New", io.hiki.app.icons.EditorSymbols.NoteAdd, keywords = listOf("add", "create")) { actions.newTopLevelPage() })
            // docs/canvas.md §1: a new canvas among the pages.
            add(PaletteCommand("page.newCanvas", CommandScope.Page, "New canvas", io.hiki.app.icons.CanvasSymbols.DashboardCustomize, keywords = listOf("add", "create", "board", "whiteboard")) { actions.newCanvas(null) })
        }
        // §13: Owners and Admins only (★D4: members don't see it), the People page with Invite someone, in the browser.
        val peopleInviteUrl = inviteCommands?.peopleInviteUrl
        if (peopleInviteUrl != null) {
            add(
                PaletteCommand(
                    "people.invite", CommandScope.People, "Invite someone", io.hiki.app.icons.ShareSymbols.PersonPinCircle,
                    keywords = listOf("member", "guest", "new", "account", "invitation", "organization"),
                    disabledReason = inviteCommands.peopleInviteDisabledReason,
                ) { runCatching { paletteUriHandler.openUri(peopleInviteUrl) } },
            )
        }
        if (undoRedo.canUndo) add(PaletteCommand("edit.undo", CommandScope.Edit, "Undo", io.hiki.app.icons.EditorSymbols.Undo, undoShortcutLabel(isApple)) { undoRedo.onUndo() })
        if (undoRedo.canRedo) add(PaletteCommand("edit.redo", CommandScope.Edit, "Redo", io.hiki.app.icons.EditorSymbols.Redo, redoShortcutLabel(isApple)) { undoRedo.onRedo() })
        add(PaletteCommand("search.pages", CommandScope.Search, "Pages", io.hiki.app.icons.MaterialSymbols.Search, commandShortcutLabel("K", isApple), listOf("find", "open")) { showSearch() })
        if (types != null) {
            add(PaletteCommand("type.new", CommandScope.Type, "New", io.hiki.app.icons.MaterialSymbols.Add, keywords = listOf("add", "create", "database")) { types.createAndOpen(typeNavigation, coroutineScope) })
            add(PaletteCommand("type.all", CommandScope.Type, "Show all types", io.hiki.app.icons.ShareSymbols.Category, keywords = listOf("databases", "properties", "overview")) { typeNavigation.showOverview() })
        }
        if (files != null && hasFilesPage) {
            add(PaletteCommand("files.open", CommandScope.Files, "Open", io.hiki.app.icons.FileSymbols.FolderOpen, keywords = listOf("attachments", "uploads", "documents", "images", "storage")) { openFiles() })
            if (files.listing?.mayUpload == true) {
                add(PaletteCommand("files.upload", CommandScope.Files, "Upload", io.hiki.app.icons.FileSymbols.Upload, keywords = listOf("add", "attach", "import")) {
                    openFiles()
                    files.pickAndUpload(filePlatform, coroutineScope)
                })
            }
        }
        add(PaletteCommand("trash.open", CommandScope.Trash, "Open", io.hiki.app.icons.MaterialSymbols.Delete, keywords = listOf("deleted", "restore", "bin")) { dialog = ShellDialog.Trash })
        if (syncDetails != null) {
            add(PaletteCommand("sync.details", CommandScope.Sync, "Show details", io.hiki.app.icons.MaterialSymbols.SyncAlt, keywords = listOf("offline", "server", "status")) { dialog = ShellDialog.SyncDetails })
        }
        if (settingsHost != null) {
            // ui-settings-split.md §2.5: your Settings and its pages, then the open workspace's settings.
            val settingsController = settingsHost.controller
            add(PaletteCommand("settings.open", CommandScope.Settings, "Open", io.hiki.app.icons.DatabaseSymbols.Settings, commandShortcutLabel(",", isApple), listOf("preferences", "options", "theme")) { settingsController.open(io.hiki.app.settings.SettingsScope.Personal) })
            add(PaletteCommand("settings.account", CommandScope.Settings, "Account", io.hiki.app.icons.IdentitySymbols.Person, keywords = listOf("profile", "password", "security", "devices", "privacy", "sign out")) { settingsController.open(io.hiki.app.settings.SettingsDestination.Server) })
            add(PaletteCommand("settings.appearance", CommandScope.Settings, "Appearance", io.hiki.app.icons.MaterialSymbols.Palette, keywords = listOf("theme", "dark", "colours", "colors", "text size", "font")) { settingsController.open(io.hiki.app.settings.SettingsDestination.Appearance) })
            add(PaletteCommand("settings.editing", CommandScope.Settings, "Editing", io.hiki.app.icons.PropertySymbols.EditNote, keywords = listOf("typing", "quotes", "code", "dates", "comments")) { settingsController.open(io.hiki.app.settings.SettingsDestination.Editing) })
            val hints = settingsController.hints
            if (hints.hasSpelling) {
                add(PaletteCommand("settings.spelling", CommandScope.Settings, "Spelling", io.hiki.app.icons.SpellingSymbols.Spellcheck, keywords = listOf("spell check", "grammar", "languages", "dictionary")) { settingsController.open(io.hiki.app.settings.SettingsDestination.Spelling) })
            }
            if (hints.hasAccount) {
                add(PaletteCommand("settings.agents", CommandScope.Settings, "Agents", io.hiki.app.icons.FontSymbols.SmartToy, keywords = listOf("mcp", "ai", "keys", "bot")) { settingsController.open(io.hiki.app.settings.SettingsDestination.AccountAgents) })
            }
            if (settingsController.workspaceSettingsAvailable) {
                add(PaletteCommand("workspace.settings", CommandScope.Workspace, "Open settings", io.hiki.app.icons.IdentitySymbols.Tune, commandShortcutLabel(",", isApple, shift = true), listOf("workspace settings", "name", "icon", "storage")) { settingsController.open(io.hiki.app.settings.SettingsScope.Workspace) })
                if (hints.workspaceHasMembers) {
                    add(PaletteCommand("workspace.members", CommandScope.Workspace, if (hints.personalWorkspace) "Who has access" else "Members & Groups", io.hiki.app.icons.IdentitySymbols.Group, keywords = listOf("people", "roles", "invite", "groups", "guests")) { settingsController.open(io.hiki.app.settings.SettingsDestination.WorkspaceMembers) })
                    add(PaletteCommand("workspace.sharing", CommandScope.Workspace, "Sharing", io.hiki.app.icons.ShareSymbols.Share, keywords = listOf("publish", "public", "agents allowed")) { settingsController.open(io.hiki.app.settings.SettingsDestination.WorkspaceSharing) })
                    // ui-share.md §7: every share link of the workspace (Admins), or your own.
                    add(PaletteCommand("workspace.links", CommandScope.Workspace, "Links", io.hiki.app.icons.ShareSymbols.Link, keywords = listOf("share links", "public links", "revoke", "link settings")) { settingsController.open(io.hiki.app.settings.SettingsDestination.WorkspaceLinks) })
                }
            }
        }
        // Settings → Appearance → Interface scale (ui-settings.md §2.1): only the steps that can be taken now.
        if (devicePreferences != null) {
            val scaleKeys = io.hiki.app.settings.hasInterfaceScaleKeys()
            val scaleKeywords = listOf("zoom", "ui scale", "interface size", "density", "dpi")
            if (interfaceScale < io.hiki.app.settings.InterfaceScale.steps.last()) {
                add(PaletteCommand("appearance.scaleUp", CommandScope.Appearance, "Increase interface scale", io.hiki.app.icons.MaterialSymbols.Add, if (scaleKeys) commandShortcutLabel("=", isApple) else null, scaleKeywords + listOf("bigger", "larger", "zoom in")) { devicePreferences.increaseInterfaceScale() })
            }
            if (interfaceScale > io.hiki.app.settings.InterfaceScale.steps.first()) {
                add(PaletteCommand("appearance.scaleDown", CommandScope.Appearance, "Decrease interface scale", io.hiki.app.icons.MaterialSymbols.Remove, if (scaleKeys) commandShortcutLabel("−", isApple) else null, scaleKeywords + listOf("smaller", "zoom out")) { devicePreferences.decreaseInterfaceScale() })
            }
            if (interfaceScale != io.hiki.app.settings.InterfaceScale.DEFAULT) {
                add(PaletteCommand("appearance.scaleReset", CommandScope.Appearance, "Reset interface scale", io.hiki.app.icons.MaterialSymbols.Palette, if (scaleKeys) commandShortcutLabel("0", isApple) else null, scaleKeywords + listOf("100", "default", "actual size")) { devicePreferences.resetInterfaceScale() })
            }
        }
        // Settings → Appearance → Font theme (ui-settings.md §2.1.1): the theme grid and the custom flow.
        if (fontThemeDialogs != null) {
            val fontKeywords = listOf("font", "typeface", "typography", "fonts", "theme")
            add(PaletteCommand("appearance.fontTheme", CommandScope.Appearance, "Choose font theme", io.hiki.app.icons.FontSymbols.Style, keywords = fontKeywords) { fontThemeDialogs.chooseTheme() })
            add(
                PaletteCommand(
                    "appearance.customFontTheme", CommandScope.Appearance,
                    if (hasCustomFontTheme) "Edit custom font theme" else "Create custom font theme",
                    io.hiki.app.icons.FontSymbols.Tune, keywords = fontKeywords + listOf("custom", "weights", "heading font", "body font", "code font"),
                ) { fontThemeDialogs.customTheme() },
            )
        }
        if (railExpanded) {
            add(PaletteCommand("sidebar.collapse", CommandScope.Sidebar, "Collapse", io.hiki.app.icons.MaterialSymbols.MenuOpen, keywords = listOf("hide", "rail")) { settings.setRailExpanded(false) })
        } else {
            add(PaletteCommand("sidebar.expand", CommandScope.Sidebar, "Expand", io.hiki.app.icons.MaterialSymbols.Menu, keywords = listOf("show", "rail")) { settings.setRailExpanded(true) })
        }
        if (navigationHistory.canGoBack(::isNavigable)) {
            add(PaletteCommand("navigate.back", CommandScope.Navigate, "Back", io.hiki.app.icons.SearchSymbols.ArrowBack, navigationShortcutLabel(back = true, isApple), listOf("previous", "history", "last page")) { navigateBack() })
        }
        if (navigationHistory.canGoForward(::isNavigable)) {
            add(PaletteCommand("navigate.forward", CommandScope.Navigate, "Forward", io.hiki.app.icons.TypeEditorSymbols.ArrowForward, navigationShortcutLabel(back = false, isApple), listOf("next", "history")) { navigateForward() })
        }
    }
    Box(Modifier.fillMaxSize()) {
        Surface(color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxSize().then(shortcutModifier)) {
            if (types != null) TypeMessages(types, snackbars)
            if (files != null) {
                val memberNames = io.hiki.app.images.LocalMemberNames.current
                val selfUserId = remember(sharing) {
                    (sharing as? io.hiki.app.sharing.HostedShellSharing)?.let { hosted -> hosted.accountBackend?.registry?.locate(hosted.accountKey)?.slot?.account?.userId }
                }
                val titles = remember(tree) { linkablePagesOf(tree).associate { it.id to it.title } }
                val filesWorkspaceName = inbox?.currentWorkspaceName ?: "this workspace"
                SideEffect {
                    files.memberNames = memberNames
                    files.selfUserId = selfUserId
                    files.pageTitle = titles::get
                    files.workspaceName = filesWorkspaceName
                    files.openPage = { pageId -> actions.open(pageId.toSidebar()) }
                    files.snackbars = snackbars
                    files.openFilesPage = if (hasFilesPage) ({ query ->
                        files.pageState.showOnly(query)
                        openFiles()
                    }) else null
                }
                // Going somewhere else closes a chip's or a row's details.
                LaunchedEffect(location) { files.details = null }
                // "Show in Files" of an Inbox item, maybe of another workspace that just opened.
                val request = io.hiki.app.files.ShowInFiles.request
                val openWorkspaceId = inbox?.currentWorkspaceId
                LaunchedEffect(request, openWorkspaceId, hasFilesPage) {
                    if (request != null && hasFilesPage && request.workspaceId == openWorkspaceId) {
                        io.hiki.app.files.ShowInFiles.request = null
                        files.openFilesPage?.invoke(request.name)
                    }
                }
            }
            // A type chip's body on a page opens that type's screen (hiki/docs/ui-types.md "A page's type chips").
            val openType: ((io.hiki.core.model.TypeId) -> Unit)? = if (types != null) { typeId -> typeNavigation.showType(typeId) } else null
            // A row's "Edit type" and the formula popover's "Edit in type …": the type's screen at that property.
            val openTypeProperty: ((io.hiki.core.model.TypeId, io.hiki.core.model.PropertyId?) -> Unit)? =
                if (types != null) { typeId, propertyId -> typeNavigation.showType(typeId, openProperty = propertyId) } else null
            val shellComments = remember { io.hiki.app.comments.ShellComments() }
            if (iterations != null) {
                // One side sheet at a time: the Iterations panel and the comments panel close each other.
                SideEffect {
                    iterations.snackbars = snackbars
                    iterations.openPage = { pageId -> actions.open(PageId(pageId.value)) }
                    iterations.onPanelOpened = {
                        shellComments.panelOpen = false
                        shellSpelling.close(returnFocus = false)
                    }
                }
                LaunchedEffect(shellComments.panelOpen) { if (shellComments.panelOpen) iterations.leavePanel() }
            }
            // Spelling's sidebar is one of them too.
            LaunchedEffect(shellComments.panelOpen) { if (shellComments.panelOpen) shellSpelling.close(returnFocus = false) }
            LaunchedEffect(shellSpelling.panelOpen) {
                if (!shellSpelling.panelOpen) return@LaunchedEffect
                shellComments.panelOpen = false
                iterations?.leavePanel()
            }
            SideEffect { shellSpelling.openSettings = settingsHost?.let { host -> { host.controller.open(io.hiki.app.settings.SettingsDestination.Spelling) } } }
            CompositionLocalProvider(
                io.hiki.app.comments.LocalShellComments provides shellComments,
                io.hiki.app.iterations.LocalShellIterations provides iterations,
                LocalShellSpelling provides shellSpelling,
                LocalHikiSnackbarPlacement provides snackbarPlacement,
                io.hiki.app.presence.LocalPageCarets provides pageCarets,
                LocalHikiSnackbars provides snackbars,
                io.hiki.app.files.LocalFiles provides files,
                io.hiki.app.databases.LocalBoardEditRights provides boardEditRights,
                LocalStorageFullNotice provides storageFullNotice,
                LocalOpenType provides openType,
                io.hiki.app.properties.LocalOpenTypeProperty provides openTypeProperty,
                io.hiki.app.sidebar.LocalOpenSyncDetails provides { if (syncDetails != null) dialog = ShellDialog.SyncDetails },
                io.hiki.app.sharing.LocalShareType provides if (sharing != null) { typeId, name, pages -> shareType = Triple(typeId, name, pages) } else null,
                io.hiki.app.properties.LocalPropertyCapabilities provides (io.hiki.app.properties.DebugPropertyAccess.override ?: propertyCapabilities),
                io.hiki.app.move.LocalUnavailableLinkHandler provides moveBackend?.let { { pageId: String -> forwardLink(pageId) } },
                io.hiki.app.links.LocalFaviconImages provides faviconImages,
                io.hiki.app.editor.LocalLinkTrash provides remember(trash, pageAccess) {
                    io.hiki.app.editor.LinkTrash(
                        trashedTitles = trash.associate { entry -> io.hiki.core.model.PageId(entry.node.id.value) to entry.node.title },
                        canRestore = { pageId -> pageAccess.canRestore(PageId(pageId.value)) },
                    ) { pageId ->
                        coroutineScope.launch { actions.restoreFromTrash(PageId(pageId.value), false) }
                    }
                },
            ) {
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val compact = maxWidth < SidebarMetrics.CompactWidthThreshold
                    if (iterations != null) SideEffect { iterations.phone = compact }
                    if (compact) {
                        CompactShell(contentState, actions, host, currentTitle, syncButton, phonePageMenu, shownPageContent, sidebarInteraction, typesHeader, sidebarIdentity, multiselect, inbox, outlineHost = outlineHost)
                        HikiSnackbarHost(snackbarHostState, Modifier.align(Alignment.BottomCenter), standing = io.hiki.app.spelling.spellDownloadSnackbar(compact = true))
                    } else {
                        // The snackbar sits at the bottom of the content area.
                        WideShell(contentState, shownTree, actions, settings, host, breadcrumbs, undoRedo, shareAndSync, shownPageContent, sidebarInteraction, typesHeader, sidebarIdentity, multiselect, inbox, floatingInbox = maxWidth < io.hiki.app.inbox.InboxMetrics.FloatingBelowWidth, outlineHost = outlineHost) {
                            HikiSnackbarHost(snackbarHostState, Modifier.align(Alignment.BottomCenter), standing = io.hiki.app.spelling.spellDownloadSnackbar(compact = false))
                        }
                    }
                }
                // docs/scheduler.md §2.5: a reminder that fires while the app runs (snackbar, or an OS notification).
                io.hiki.app.reminders.ReminderArrivals()
                // docs/ui-iterations.md §2, §6: Save, Restore, Edit message, Delete, Not available offline.
                if (iterations != null) io.hiki.app.iterations.IterationDialogs(iterations)
                // docs/ui-files.md: a file's details, preview and dialogs, for chips and Files alike.
                if (files != null) io.hiki.app.files.FileOverlays(files)
                // After the shell, so a full-screen overlay (the scoped view's "This link no longer works") covers it.
                sidebarIdentity.Overlays()
            }
        }
        SearchOverlay(
            state = searchState,
            source = searchSource,
            tree = tree,
            recentPageIds = recentPageIds,
            visitCounts = visitCounts,
            inputKind = remember { primaryInputKind() },
            onOpenPage = ::openPageFromSearch,
            onCreatePage = ::createPageFromSearch,
            // A hit on a canvas opens it zoomed to the hit's item (docs/canvas.md §4.4); other pages open as before.
            onOpenBlock = { pageId, blockId ->
                if (PageTreeEdits.find(tree, pageId)?.iconKey == io.hiki.app.icons.PageIcons.CANVAS_KEY) {
                    io.hiki.app.editor.PageRoutes.open(io.hiki.app.editor.PageRoutes.Route(io.hiki.core.model.PageId(pageId.value), blockId)) { openPageFromSearch(pageId) }
                } else {
                    // An "In content" hit opens the page with its find bar seeded at that hit (ui-find-replace.md §7, Q9).
                    val terms = io.hiki.core.search.SearchQueries.parse(
                        io.hiki.core.search.TextSearch.normalizeQuery(searchState.query.text.toString()),
                        io.hiki.core.search.QueryGrammar.Search,
                    ).contentTerms
                    io.hiki.app.editor.find.FindSeedRequests.request(io.hiki.core.model.PageId(pageId.value), terms.joinToString(" "), blockId)
                    openPageFromSearch(pageId)
                }
            },
            onDismiss = ::closeSearch,
            onShellShortcut = { shortcut -> shortcuts.dispatch(shortcut) },
            typeSource = types?.let { editor ->
                {
                    editor.loadSummaries().map { summary ->
                        TypeSearchEntry(summary.typeId, summary.name, summary.icon, TypeTexts.searchDetail(summary), summary.pageCount)
                    }
                }
            },
            onOpenType = { typeId ->
                searchState.close()
                typeNavigation.showType(typeId)
                rootFocusRequester.requestFocus()
            },
        )
        CommandPaletteOverlay(
            state = paletteState,
            commands = paletteCommands,
            inputKind = remember { primaryInputKind() },
            onRun = ::runPaletteCommand,
            onDismiss = ::closePalette,
            onSwitchToSearch = ::showSearch,
            onShellShortcut = { shortcut -> shortcuts.dispatch(shortcut) },
        )
        when (val shownNotice = noticeDialog) {
            is io.hiki.app.sharing.NoticeDialog.Export -> io.hiki.app.sharing.ExportChangesDialog(
                pageTitle = shownNotice.pageTitle,
                count = shownNotice.count,
                markdown = shownNotice.markdown,
                reason = shownNotice.reason,
                onDiscard = { noticeDialog = io.hiki.app.sharing.NoticeDialog.Discard(shownNotice.count) },
                onCopy = {
                    coroutineScope.launch {
                        io.hiki.app.platform.writeClipboardText(noticeClipboard, shownNotice.markdown)
                        snackbarHostState.showSnackbar("Copied your changes")
                    }
                },
                onSave = {},
                onDismiss = { noticeDialog = null },
            )
            is io.hiki.app.sharing.NoticeDialog.Discard -> io.hiki.app.sharing.DiscardChangesDialog(
                count = shownNotice.count,
                onDiscard = {
                    noticeDialog = null
                    coroutineScope.launch {
                        sync?.discardRefused()
                        unsavedChanges = sync?.localChanges?.unsyncedCount() ?: 0
                    }
                },
                onDismiss = { noticeDialog = null },
            )
            null -> Unit
        }
        val sharedType = shareType
        if (sharing != null && sharedType != null) {
            io.hiki.app.sharing.ShellTypeShareOverlay(sharing, sharedType.first, sharedType.second, sharedType.third, onClose = { shareType = null })
        }
        val sharedPage = sharePageId
        val settingsHostForGroups = io.hiki.app.settings.LocalSettingsHost.current
        // Share links (ui-share.md §7) leaves Settings for a page or its Share dialog.
        val settingsShellRequest = settingsHostForGroups?.controller?.shellRequest
        LaunchedEffect(settingsShellRequest) {
            val request = settingsShellRequest ?: return@LaunchedEffect
            settingsHostForGroups.controller.shellRequest = null
            when (request) {
                is io.hiki.app.settings.SettingsShellRequest.OpenPage -> actions.open(PageId(request.pageId))
                is io.hiki.app.settings.SettingsShellRequest.OpenPageSharing -> sharePageId = PageId(request.pageId)
                is io.hiki.app.settings.SettingsShellRequest.OpenTypeSharing -> if (sharing != null) shareType = Triple(request.typeId, request.name, 0)
                // docs/publish.md §11.4: Public site's "Publish the whole workspace", or an offline site's Publish again.
                is io.hiki.app.settings.SettingsShellRequest.OpenPublishing -> {
                    val target = request.pageId?.let(::PageId) ?: tree.firstOrNull()?.id
                    if (target != null) {
                        sharePublishStart = if (request.wholeWorkspace) io.hiki.app.sharing.SharePublishStart.WholeWorkspace else io.hiki.app.sharing.SharePublishStart.Publish
                        sharePageId = target
                    }
                }
            }
        }
        if (sharing != null && sharedPage != null) {
            val path = PageTreeEdits.pathTo(tree, sharedPage)
            io.hiki.app.sharing.ShellShareOverlay(
                sharing = sharing,
                page = io.hiki.app.sharing.SharedPageInfo(
                    pageId = sharedPage.value,
                    title = path.lastOrNull()?.title?.ifBlank { null } ?: "Untitled",
                    // The workspace, then the visible ancestors (ui-share.md §1.1).
                    path = (listOf(sharing.workspaceName) + path.dropLast(1).map { it.title }).joinToString(" › "),
                    iconKey = path.lastOrNull()?.iconKey,
                ),
                titleOf = { id -> PageTreeEdits.find(tree, PageId(id))?.title },
                onViewAs = { view ->
                    sharePageId = null
                    viewAs = view
                },
                onOpenSharingOf = { id -> sharePageId = PageId(id) },
                // "Open <site root>" (publish.md §11.11): go to the root page and show its Publish tab (the dialog is
                // made anew for that page, starting on Publish).
                onOpenPublishing = { id ->
                    val target = PageId(id)
                    actions.open(target)
                    sharePublishStart = io.hiki.app.sharing.SharePublishStart.Publish
                    sharePageId = target
                },
                startOnGuestInvite = shareStartsOnInvite,
                startOnPublish = sharePublishStart != null,
                publishWholeWorkspace = sharePublishStart == io.hiki.app.sharing.SharePublishStart.WholeWorkspace,
                // docs/publish.md §11.5: "n more published pages" leaves the dialog for Workspace settings → Public site.
                onOpenPublicSite = settingsHostForGroups?.let { settingsHost ->
                    { publicationId ->
                        sharePageId = null
                        settingsHost.controller.open(io.hiki.app.settings.SettingsDestination.WorkspacePublicSitePages(publicationId))
                    }
                },
                onClose = {
                    sharePageId = null
                    rootFocusRequester.requestFocus()
                },
                // ui-groups.md §1 "Opens from": "Open <group>" leaves the dialog for the group's page in Settings.
                onOpenGroup = settingsHostForGroups?.let { settingsHost ->
                    { groupId ->
                        sharePageId = null
                        settingsHost.controller.open(io.hiki.app.settings.SettingsDestination.WorkspaceGroup(groupId))
                    }
                },
                // docs/publish.md §1: "Publishing is off" (the workspace switch) leaves the dialog for Workspace settings →
                // Sharing (ui-settings-split.md §2.5), with "Allow publishing" highlighted.
                onOpenPublishingSetting = settingsHostForGroups?.let { settingsHost ->
                    {
                        sharePageId = null
                        settingsHost.controller.open(io.hiki.app.settings.SettingsDestination.WorkspaceSharing)
                        settingsHost.controller.reveal(io.hiki.app.settings.AllowPublishingEntry)
                    }
                },
                // docs/publish.md §1: the Publish diff's "Open page" leaves the dialog for that page.
                onOpenPage = { id ->
                    sharePageId = null
                    actions.open(PageId(id))
                    rootFocusRequester.requestFocus()
                },
            )
        }
        // The Move dialog (one for "Move to…", "Copy to…" and multiselect's "Move / Copy N pages to…"; move-across-workspaces.md §7). In this
        // workspace a choice moves at once (page.move, Ctrl+Z); another workspace goes through the move seam.
        val movedPicks = when (val shownDialog = dialog) {
            is ShellDialog.Move -> setOf(shownDialog.pageId)
            is ShellDialog.MovePages -> shownDialog.pageIds
            else -> null
        }
        if (movedPicks != null) {
            val single = (dialog as? ShellDialog.Move)?.pageId
            val moveMode = (dialog as? ShellDialog.Move)?.mode ?: (dialog as? ShellDialog.MovePages)?.mode ?: io.hiki.app.move.MoveVerb.Move
            val moveState = remember(movedPicks, moveBackend, moveMode) {
                val plan = io.hiki.app.sidebar.BulkPageRules.planMove(tree, movedPicks, pageAccess)
                val singleTitle = plan.roots.singleOrNull()?.let { PageTreeEdits.find(tree, it)?.title }
                io.hiki.app.move.MoveDialogState(
                    backend = moveBackend,
                    scope = coroutineScope,
                    sourceName = workspaceName,
                    rootPageIds = plan.roots.map { it.value },
                    singleTitle = singleTitle,
                    sourceDestinations = io.hiki.app.move.MoveLists.source(tree, plan.roots.toSet(), pageAccess, emptyMap()),
                    sourceRecents = recentPageIds.map { it.value },
                    onMoveHere = { parentId ->
                        dialog = null
                        val newParent = parentId?.let(::PageId)
                        if (single != null) actions.moveTo(single, newParent) else moveSelectedPages(movedPicks, newParent, beforePageId = null)
                    },
                    onDone = { result ->
                        dialog = null
                        // This device's own move: its snackbar tells it, so the moved-elsewhere snackbar stays quiet.
                        if (result.verb == io.hiki.app.move.MoveVerb.Move) {
                            fun collect(node: io.hiki.app.sidebar.SidebarNode) {
                                ownMovedPages += node.id.value
                                node.children.forEach(::collect)
                            }
                            plan.roots.forEach { root -> PageTreeEdits.find(tree, root)?.let(::collect) }
                        }
                        rootFocusRequester.requestFocus()
                        showMoveDone(result, singleTitle, plan.roots.size)
                    },
                    skipNotice = io.hiki.app.sidebar.BulkPageRules.skipNotice(plan.skipped, plan.pickedCount),
                    mode = moveMode,
                )
            }
            io.hiki.app.move.MoveDialog(
                moveState,
                onDismiss = {
                    dialog = null
                    rootFocusRequester.requestFocus()
                },
            )
        }
        val exportedPage = exportPageId
        val exportedNode = exportedPage?.let { PageTreeEdits.find(tree, it) }
        if (pageExporter != null && exportedPage != null && exportedNode != null) {
            io.hiki.app.export.ExportOverlay(
                exporter = pageExporter,
                pageId = io.hiki.core.model.PageId(exportedPage.value),
                pageTitle = exportedNode.title.ifBlank { "Untitled" },
                subpageCount = descendantCount(exportedNode),
                onClose = {
                    exportPageId = null
                    rootFocusRequester.requestFocus()
                },
                organization = { sidebarIdentity.exportOrganization() },
            )
        }
    }

    when (val shownDialog = dialog) {
        is ShellDialog.Rename -> RenamePageDialog(
            initialTitle = PageTreeEdits.find(tree, shownDialog.pageId)?.title.orEmpty(),
            onConfirm = { newTitle ->
                actions.rename(shownDialog.pageId, newTitle)
                dialog = null
            },
            onDismiss = { dialog = null },
        )
        // Move and MovePages: the Move dialog is an overlay (see "The Move dialog" above).
        is ShellDialog.Move -> Unit
        is ShellDialog.Delete -> {
            val node = PageTreeEdits.find(tree, shownDialog.pageId)
            if (node == null) {
                dialog = null
            } else {
                DeletePageDialog(
                    pageTitle = node.title,
                    subpageCount = PageTreeEdits.countDescendants(node),
                    onMoveToTrashWithSubpages = {
                        dialog = null
                        trash(node.id, node.title, DeleteMode.WithSubpages)
                    },
                    onFlatten = {
                        dialog = null
                        trash(node.id, node.title, DeleteMode.Flatten)
                    },
                    onDismiss = { dialog = null },
                )
            }
        }
        is ShellDialog.MovePages -> Unit
        is ShellDialog.DeletePages -> DeletePagesDialog(
            tree = tree,
            pageIds = shownDialog.pageIds,
            access = pageAccess,
            onConfirm = { choices ->
                dialog = null
                trashPages(shownDialog.pageIds, choices)
            },
            onDismiss = { dialog = null },
        )
        is ShellDialog.Conflict -> HistoryConflictDialog(
            conflict = shownDialog.conflict,
            onApplyAnyway = {
                dialog = null
                val conflict = shownDialog.conflict
                val editor = editing?.current?.takeIf { conflict.editedPageId?.value == it.pageId.value }
                when {
                    editor != null -> runHistoryStep { editor.applyAnyway(conflict) }
                    // The page whose history it was is no longer open: nothing to apply it to.
                    conflict.editedPageId != null -> Unit
                    else -> runHistoryStep { actions.applyAnyway(conflict) }
                }
            },
            onDismiss = { dialog = null },
        )
        ShellDialog.Trash -> TrashDialog(
            trash = trash,
            tree = tree,
            nowEpochMillis = remember { Clock.System.now().toEpochMilliseconds() },
            onRestore = { pageId, toTopLevel ->
                dismissUndoSnackbar()
                coroutineScope.launch { actions.restoreFromTrash(pageId, toTopLevel) }
            },
            onDeleteForever = { pageId ->
                dismissUndoSnackbar()
                coroutineScope.launch { actions.deleteForever(pageId) }
            },
            onEmptyTrash = {
                dismissUndoSnackbar()
                coroutineScope.launch { actions.emptyTrash() }
            },
            onDismiss = { dialog = null },
            access = pageAccess,
        )
        ShellDialog.SyncDetails -> if (sync != null && syncDetails != null) {
            SyncDetailsDialog(
                details = syncDetails,
                nowEpochMillis = Clock.System.now().toEpochMilliseconds(),
                actions = SyncDetailsActions(
                    onTryAgain = {
                        sync.syncNow()
                        dialog = null
                    },
                    onSignIn = onSignIn,
                    onReviewWorkspaceChange = if (sync.isWorkspaceChanged()) {
                        {
                            dialog = null
                            sync.reviewWorkspaceChange()
                        }
                    } else {
                        null
                    },
                    onShowUnsavedChanges = {
                        coroutineScope.launch { dialog = ShellDialog.UnsavedChanges(sync.keptUnsavedOperations()) }
                    },
                    onUpdate = {
                        dialog = null
                        updateFlow.reopen()
                    },
                ),
                onDismiss = { dialog = null },
                storageFull = storageFullNotice,
            )
        } else {
            dialog = null
        }
        is ShellDialog.UnsavedChanges -> UnsavedChangesDialog(
            operations = shownDialog.operations,
            nowEpochMillis = remember { Clock.System.now().toEpochMilliseconds() },
            onDismiss = {
                dialog = null
                // Seen: these no longer keep the sync status at "Sync stopped" (their content stays for Export).
                if (sync != null) coroutineScope.launch { sync.acknowledgeRefused(shownDialog.operations) }
            },
        )
        null -> if (sync != null && workspaceChange != null) {
            WorkspaceChangeDialog(
                serverUrl = workspaceChange.serverUrl,
                onUseServerWorkspace = { coroutineScope.launch { sync.adoptServerWorkspace() } },
                onNotNow = { sync.dismissWorkspaceChange() },
            )
        }
    }
    // docs/update-flow.md: the web's "A new version of Hiki is ready" toast, and "Update Hiki to keep syncing".
    io.hiki.app.update.UpdateFlow(syncDetails, updateFlow, snackbarHostState, sidebarIdentity.serverAdminPanelUrl())
}

@Composable
private fun WideShell(
    contentState: SidebarContentState,
    tree: List<SidebarNode>,
    actions: SidebarActions,
    settings: SidebarLocalSettings,
    host: SidebarHost,
    breadcrumbs: List<Breadcrumb>,
    undoRedo: UndoRedoState,
    syncButton: @Composable () -> Unit,
    pageContent: @Composable (PageContentPlacement) -> Unit,
    sidebarModifier: Modifier,
    typesHeader: TypesHeaderModel?,
    identity: SidebarIdentity,
    multiselect: io.hiki.app.sidebar.SidebarMultiselectState,
    inbox: io.hiki.app.inbox.InboxController?,
    /** Medium windows (< 840 dp): the inbox panel floats over the content instead of pushing it aside. */
    floatingInbox: Boolean,
    outlineHost: io.hiki.app.outline.PageOutlineHost,
    contentOverlay: @Composable BoxScope.() -> Unit,
) {
    val inputKind = remember { primaryInputKind() }
    val railExpanded by settings.railExpanded.collectAsState()
    val storedRailWidthDp by settings.railWidthDp.collectAsState()
    var isResizing by remember { mutableStateOf(false) }
    var liveRailWidthDp by remember { mutableFloatStateOf(storedRailWidthDp) }
    val expandedWidth = (if (isResizing) liveRailWidthDp else storedRailWidthDp).dp

    val motionScheme = MaterialTheme.motionScheme
    val railWidth by animateDpAsState(
        targetValue = if (railExpanded) expandedWidth else SidebarMetrics.CollapsedRailWidth,
        // Follow the pointer directly while dragging; spring otherwise (spec "Motion").
        animationSpec = if (isResizing) snap() else motionScheme.fastSpatialSpec(),
    )

    // Rail resize (pointer only, expanded rail only): see RailResize.kt.
    val showsResizeHandle = railExpanded && inputKind == InputKind.Pointer
    val scrollbarHitRegions = remember { ScrollbarHitRegions() }
    val resizeHandleInteraction = remember { MutableInteractionSource() }
    var isPointerNearRailEdge by remember { mutableStateOf(false) }
    var isPointerOnResizeTarget by remember { mutableStateOf(false) }
    LaunchedEffect(showsResizeHandle) {
        isPointerNearRailEdge = false
        isPointerOnResizeTarget = false
    }
    val resizeModifier = if (showsResizeHandle) {
        rememberRailResizeZoneModifier(
            railWidth = { railWidth },
            scrollbarHitRegions = scrollbarHitRegions,
            interactionSource = resizeHandleInteraction,
            onPointerZoneChanged = { isNearEdge, isOnResizeTarget ->
                isPointerNearRailEdge = isNearEdge
                isPointerOnResizeTarget = isOnResizeTarget
            },
            onResizeStart = {
                liveRailWidthDp = storedRailWidthDp
                isResizing = true
                storedRailWidthDp
            },
            onResize = { widthDp -> liveRailWidthDp = SidebarMetrics.clampRailWidthDp(widthDp) },
            onResizeEnd = {
                settings.setRailWidthDp(liveRailWidthDp)
                isResizing = false
            },
        )
    } else {
        Modifier
    }
    val resizeCursorModifier = if (showsResizeHandle && (isPointerOnResizeTarget || isResizing)) {
        // Overrides the cursor of whatever lies under the zone (rail padding, content margin).
        Modifier.pointerHoverIcon(horizontalResizePointerIcon, overrideDescendants = true)
    } else {
        Modifier
    }

    // The window is the sidebar's surface; the content sits in a raised pane (ui-sidebar.md "Content pane").
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainer).then(resizeModifier).then(resizeCursorModifier)) {
        Row(Modifier.fillMaxSize()) {
            Box(
                modifier = Modifier
                    .width(railWidth)
                    .fillMaxHeight()
                    .then(sidebarModifier)
                    .clipToBounds(),
            ) {
                // The content is laid out at its final width and revealed/clipped by the animating container,
                // so rows do not re-wrap on every frame of the expand/collapse animation.
                val contentWidth = if (railExpanded) expandedWidth else SidebarMetrics.CollapsedRailWidth
                val contentModifier = Modifier.fixedWidthAtStart(contentWidth)
                if (railExpanded) {
                    ExpandedSidebarContent(
                        state = contentState,
                        actions = actions,
                        host = host,
                        inputKind = inputKind,
                        toggleIcon = MaterialSymbols.MenuOpen,
                        toggleDescription = "Collapse sidebar",
                        onToggle = { settings.setRailExpanded(false) },
                        modifier = contentModifier,
                        scrollbarHitRegions = scrollbarHitRegions,
                        typesHeader = typesHeader,
                        identity = identity,
                        multiselect = multiselect,
                        inboxRow = inbox?.let { controller -> { io.hiki.app.inbox.InboxSidebarRow(controller, inputKind) } },
                    )
                } else {
                    CollapsedRailContent(
                        entries = collapsedRailEntries(tree, contentState.pinnedPageIds, contentState.currentPageId),
                        // The open inbox takes the selection from the page (as the expanded rail's row does).
                        currentPageId = contentState.currentPageId.takeIf { inbox?.isOpen != true },
                        onOpen = actions::open,
                        onExpandRail = { settings.setRailExpanded(true) },
                        modifier = contentModifier,
                        identity = identity,
                        topItems = {
                            if (inbox != null) {
                                val unread = io.hiki.app.inbox.inboxUnreadCount(inbox)
                                io.hiki.app.sidebar.CollapsedRailItem(
                                    title = "Inbox",
                                    selected = inbox.isOpen,
                                    icon = { io.hiki.app.inbox.InboxRailIcon(inbox) },
                                    onClick = inbox::toggle,
                                    modifier = Modifier.semantics { contentDescription = io.hiki.app.inbox.inboxEntryDescription(unread) },
                                )
                            }
                            typesHeader?.files?.let { filesHeader ->
                                io.hiki.app.sidebar.CollapsedRailItem(
                                    title = "Files",
                                    selected = filesHeader.selected && inbox?.isOpen != true,
                                    icon = { Icon(io.hiki.app.icons.FileSymbols.FolderOpen, contentDescription = null) },
                                    onClick = filesHeader.onOpen,
                                    modifier = Modifier.testTag(io.hiki.app.files.FileTestTags.SIDEBAR_HEADER),
                                )
                            }
                        },
                    )
                }
                // No FAB any more (user decision 2026-11-15, ui-sidebar.md): new pages come from the `+` on "Pages",
                // the rows' `+` and the slash menu.
            }
            // The docked inbox (ui-inbox.md "Panel"): a second pane beside the sidebar that pushes the content pane (its
            // start margin grows by 428 dp, default spatial spring), laid out at its final width and revealed by the slot.
            if (inbox != null) {
                val docked = inbox.isOpen && !inbox.isExpanded && !floatingInbox
                val dockWidth by animateDpAsState(
                    targetValue = if (docked) io.hiki.app.inbox.InboxMetrics.PanelWidth + io.hiki.app.inbox.InboxMetrics.PanelGap else 0.dp,
                    animationSpec = motionScheme.defaultSpatialSpec(),
                )
                if (dockWidth > 0.dp) {
                    Box(Modifier.width(dockWidth).fillMaxHeight().clipToBounds()) {
                        io.hiki.app.inbox.InboxPanelFrame(
                            controller = inbox,
                            floating = false,
                            modifier = Modifier
                                .fixedWidthAtStart(io.hiki.app.inbox.InboxMetrics.PanelWidth)
                                .fillMaxHeight()
                                .padding(vertical = ContentPaneMetrics.Margin),
                        )
                    }
                }
            }
            // The content pane is where pages dragged from the sidebar can be dropped as links (ui-sidebar.md).
            DisposableEffect(multiselect) { onDispose { multiselect.editorBounds = null } }
            ContentPane(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .onGloballyPositioned { multiselect.editorBounds = it.boundsInWindow() },
            ) {
                val inboxExpanded = inbox != null && inbox.isOpen && inbox.isExpanded
                Column(Modifier.fillMaxSize()) {
                    ContentTopBar(
                        // The expanded inbox is the content: no page path above it.
                        breadcrumbs = if (inboxExpanded) emptyList() else breadcrumbs,
                        undoRedo = undoRedo,
                        leadingActions = syncButton,
                        topPadding = ContentPaneMetrics.TopBarTopPadding,
                        // The outline belongs to the hidden page: no Outline button while the inbox fills the pane.
                        trailingActions = { if (!inboxExpanded) io.hiki.app.outline.OutlineTopBarButton(outlineHost) },
                    )
                    with(identity) { ContentBanner(horizontalPadding = 24.dp) }
                    StorageFullBannerSlot(horizontalPadding = 24.dp, stacked = false)
                    if (inbox != null && inboxExpanded) {
                        // Expand: the inbox as a page in the content area, this time only (max width 760 dp).
                        Box(Modifier.fillMaxSize().padding(horizontal = 40.dp), contentAlignment = Alignment.TopCenter) {
                            io.hiki.app.inbox.InboxContent(
                                controller = inbox,
                                presentation = io.hiki.app.inbox.InboxPresentation.Expanded,
                                modifier = Modifier.widthIn(max = io.hiki.app.inbox.InboxMetrics.ExpandedMaxWidth).fillMaxSize(),
                            )
                        }
                    } else {
                        pageContent(PageContentPlacement(horizontalPadding = 40.dp, topPadding = 0.dp, showBreadcrumbs = false, minimap = true))
                    }
                }
                contentOverlay()
            }
        }
        // Medium windows: the panel floats over the content (elevation 3, `surfaceContainerLow`).
        if (inbox != null && floatingInbox && inbox.isOpen && !inbox.isExpanded) {
            io.hiki.app.inbox.InboxPanelFrame(
                controller = inbox,
                floating = true,
                modifier = Modifier
                    .padding(start = railWidth, top = ContentPaneMetrics.Margin, bottom = ContentPaneMetrics.Margin)
                    .width(io.hiki.app.inbox.InboxMetrics.PanelWidth)
                    .fillMaxHeight(),
            )
        }
        if (showsResizeHandle) {
            RailDragHandle(
                railWidth = railWidth,
                isShown = isPointerNearRailEdge || isResizing,
                currentWidthDp = storedRailWidthDp,
                interactionSource = resizeHandleInteraction,
            )
        }
    }
}

/** Test tag of [OpeningShell]. */
internal const val OpeningShellTestTag = "opening-shell"

/** How long [OpeningShell] stays without its indicator: a quick switch never flashes one. */
private const val OPENING_INDICATOR_DELAY_MILLIS = 600L

/** Placeholder rows of a workspace opening without a cached sidebar. */
private const val SKELETON_ROWS = 8

/** The open page of [OpeningShell] when the workspace has no cached sidebar (not in its tree; its content is hidden). */
private val OPENING_PAGE_ID = PageId("hiki-opening")

/**
 * The shell while a workspace opens after a switch (roadmap bug "Long Workspace Switch Time when Offline", 2026-12-01):
 * the real [AppShell] over the target's [cachedTree] (the sidebar it showed when last open in this window; null:
 * placeholder rows), at this device's rail ([settings], copied: nothing here is saved), with the target workspace's
 * button and user row from [identity] (the accounts backend names the target before its database opens). Its rows
 * enter with the switch's staggered motion ([LocalWorkspaceSwitchMotion]), the open workspace's shell continues it.
 * It takes no input (a moment long); a loading indicator only after a while.
 */
@Composable
internal fun OpeningShell(settings: SidebarLocalSettings, identity: SidebarIdentity?, cached: WorkspaceSidebarCache.Entry?) {
    val scope = rememberCoroutineScope()
    val placeholderSettings = remember(settings) {
        io.hiki.app.sidebar.InMemorySidebarLocalSettings(settings.expandedPageIds.value, settings.railExpanded.value, settings.railWidthDp.value)
    }
    val cachedTree = cached?.tree
    val store = remember(cached) {
        io.hiki.app.sidebar.InMemoryPageTreeStore(cachedTree.orEmpty(), cached?.pinnedPageIds.orEmpty(), cached?.trash.orEmpty())
    }
    // A page is open from the first frame (the cached one, else a stand-in whose content stays hidden), so the top bar
    // keeps its buttons through the switch.
    val controller = remember(store) {
        io.hiki.app.sidebar.SidebarController(store, placeholderSettings, cached?.currentPageId ?: OPENING_PAGE_ID, scope)
    }
    val showIndicator by androidx.compose.runtime.produceState(false) {
        kotlinx.coroutines.delay(OPENING_INDICATOR_DELAY_MILLIS)
        value = true
    }
    Box(Modifier.fillMaxSize().testTag(OpeningShellTestTag)) {
        CompositionLocalProvider(
            LocalSidebarSkeletonRows provides if (cachedTree.isNullOrEmpty()) SKELETON_ROWS else 0,
            LocalOpeningPlaceholder provides true,
        ) {
            AppShell(store, placeholderSettings, controller, workspaceName = "", shortcuts = remember { ShellShortcuts() }, identity = identity)
        }
        Box(
            Modifier.matchParentSize().pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                }
            },
        )
        if (showIndicator) {
            androidx.compose.material3.CircularProgressIndicator(Modifier.align(Alignment.Center).size(40.dp).testTag("opening-indicator"))
        }
    }
}

/** Test tag of the wide shell's content pane. */
internal const val ContentPaneTestTag = "content-pane"

/**
 * The wide shell's raised content pane (ui-sidebar.md "Content pane (requested 2026-11-17)"): 8 dp margin on the top,
 * end and bottom, 28 dp corners, the pane tone (`surfaceContainerLowest` light, `surfaceContainerHigh` dark) and the
 * pane's colour scheme ([ContentPaneTheme]) inside. Its content clips to the corners; the content's scrollbar keeps
 * clear of the bottom corner.
 */
@Composable
private fun ContentPane(modifier: Modifier, content: @Composable BoxScope.() -> Unit) {
    val shape = RoundedCornerShape(ContentPaneMetrics.Corner)
    ContentPaneTheme {
        Box(
            modifier = modifier
                .padding(top = ContentPaneMetrics.Margin, end = ContentPaneMetrics.Margin, bottom = ContentPaneMetrics.Margin)
                .clip(shape)
                .background(MaterialTheme.colorScheme.surface)
                .testTag(ContentPaneTestTag),
        ) {
            CompositionLocalProvider(
                LocalPointerScrollbarInsets provides PaddingValues(end = ContentPaneMetrics.ScrollbarEndInset, bottom = ContentPaneMetrics.ScrollbarBottomInset),
            ) {
                content()
            }
        }
    }
}

/** Where the content area sits: the wide shell shows breadcrumbs in its top bar, the compact one above the title. */
private data class PageContentPlacement(
    val horizontalPadding: Dp,
    val topPadding: Dp,
    val showBreadcrumbs: Boolean,
    val minimap: Boolean = false,
    /** The page's editor is read only (View as below Edit, a page that became view-only; also without Edit). */
    val readOnly: Boolean = false,
)

/** Measures the content at exactly [width] and places it at the start, whatever the container's width. */
private fun Modifier.fixedWidthAtStart(width: Dp): Modifier = layout { measurable, constraints ->
    val widthPx = width.roundToPx()
    val placeable = measurable.measure(constraints.copy(minWidth = widthPx, maxWidth = widthPx))
    layout(constraints.maxWidth, placeable.height) { placeable.placeRelative(0, 0) }
}

/** Narrow windows: top app bar with a menu button; the sidebar opens as a modal wide navigation rail. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CompactShell(
    contentState: SidebarContentState,
    actions: SidebarActions,
    host: SidebarHost,
    currentTitle: String?,
    syncButton: @Composable () -> Unit,
    pageMenu: @Composable () -> Unit,
    pageContent: @Composable (PageContentPlacement) -> Unit,
    sidebarModifier: Modifier,
    typesHeader: TypesHeaderModel?,
    identity: SidebarIdentity,
    multiselect: io.hiki.app.sidebar.SidebarMultiselectState,
    inbox: io.hiki.app.inbox.InboxController?,
    outlineHost: io.hiki.app.outline.PageOutlineHost,
) {
    val railState = rememberWideNavigationRailState(WideNavigationRailValue.Collapsed)
    val coroutineScope = rememberCoroutineScope()
    val closeRail: () -> Unit = { coroutineScope.launch { railState.collapse() } }
    // Opening or creating a page closes the modal so the page is visible.
    val modalActions = remember(actions, inbox) {
        ClosingSidebarActions(actions) {
            closeRail()
            // A page opened from the drawer replaces the full-screen inbox.
            if (inbox?.isOpen == true) inbox.close()
        }
    }
    // Search opens over the content, so the modal closes first (its page would otherwise stay covered).
    val modalHost = remember(host) {
        object : SidebarHost by host {
            override fun openSearch() {
                closeRail()
                host.openSearch()
            }

            // The Export dialog opens over the content too.
            override fun requestExport(pageId: PageId) {
                closeRail()
                host.requestExport(pageId)
            }

            // And the Iterations dialog and list (docs/ui-iterations.md §1).
            override fun requestSaveIteration(pageId: PageId) {
                closeRail()
                host.requestSaveIteration(pageId)
            }

            override fun requestIterations(pageId: PageId) {
                closeRail()
                host.requestIterations(pageId)
            }
        }
    }
    val iterations = io.hiki.app.iterations.LocalShellIterations.current
    val iterationScreen = iterations?.screen

    if (inbox != null && inbox.isOpen) {
        // Phone: the inbox is a full-screen destination (ui-inbox.md "Phone"); opening an item closes it.
        Surface(color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxSize()) {
            io.hiki.app.inbox.InboxContent(inbox, io.hiki.app.inbox.InboxPresentation.Phone, Modifier.fillMaxSize())
        }
    } else if (iterations != null && iterations.panelOpen && iterationScreen == null) {
        // Phone: the Iterations list is full screen (docs/ui-iterations.md §3); back, Esc and its ← close it.
        Surface(color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxSize()) {
            io.hiki.app.iterations.IterationsPhoneList(iterations, Modifier.fillMaxSize())
        }
    } else Column(Modifier.fillMaxSize()) {
        if (iterations != null && iterationScreen != null) {
            // An old iteration or a comparison (§4): the bar is "← message" ("Changes · message"); ← goes back.
            val message = iterations.entry(iterationScreen.iterationId)?.let(io.hiki.app.iterations.IterationTexts::title).orEmpty()
            TopAppBar(
                title = {
                    androidx.compose.material3.Text(
                        if (iterationScreen.showChanges) "Changes · $message" else message,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    androidx.compose.material3.IconButton(
                        onClick = iterations::closeScreen,
                        modifier = Modifier.testTag(io.hiki.app.iterations.IterationsTestTags.PHONE_BAR_BACK),
                    ) { androidx.compose.material3.Icon(io.hiki.app.icons.FontSymbols.ArrowBack, contentDescription = "Back to the page") }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
            )
            pageContent(PageContentPlacement(horizontalPadding = 16.dp, topPadding = 24.dp, showBreadcrumbs = true))
            return@Column
        }
        TopAppBar(
            // With an outline, the title (with ▾) opens it in a bottom sheet (docs/ui-outline.md §6).
            title = { io.hiki.app.outline.OutlineTitle(currentTitle ?: "Hiki", outlineHost) },
            navigationIcon = {
                val unread = inbox?.let { io.hiki.app.inbox.inboxUnreadCount(it) } ?: 0
                io.hiki.app.inbox.InboxMenuBadge(inbox) {
                    RailIconButton(
                        icon = MaterialSymbols.Menu,
                        contentDescription = io.hiki.app.inbox.inboxMenuDescription("Open sidebar", unread),
                        onClick = { coroutineScope.launch { railState.expand() } },
                    )
                }
            },
            actions = {
                syncButton()
                pageMenu()
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
        )
        with(identity) { ContentBanner(horizontalPadding = 16.dp) }
        StorageFullBannerSlot(horizontalPadding = 12.dp, stacked = true)
        pageContent(PageContentPlacement(horizontalPadding = 16.dp, topPadding = 24.dp, showBreadcrumbs = true))
    }
    ModalWideNavigationRail(
        state = railState,
        hideOnCollapse = true,
        expandedShape = RoundedCornerShape(topEnd = 16.dp, bottomEnd = 16.dp),
        contentPadding = PaddingValues(0.dp),
    ) {
        Box(Modifier.fillMaxSize().then(sidebarModifier)) {
            ExpandedSidebarContent(
                state = contentState,
                actions = modalActions,
                host = modalHost,
                inputKind = InputKind.Touch,
                toggleIcon = MaterialSymbols.MenuOpen,
                toggleDescription = "Close sidebar",
                onToggle = closeRail,
                // Opening the overview or creating a type closes the modal too.
                typesHeader = typesHeader?.let { header ->
                    TypesHeaderModel(
                        selected = header.selected,
                        onOpen = {
                            header.onOpen()
                            closeRail()
                        },
                        onNewType = {
                            header.onNewType()
                            closeRail()
                        },
                        files = header.files?.let { filesHeader ->
                            FilesHeaderModel(filesHeader.selected) {
                                filesHeader.onOpen()
                                closeRail()
                            }
                        },
                    )
                },
                identity = identity,
                multiselect = multiselect,
                inboxRow = inbox?.let { controller ->
                    {
                        io.hiki.app.inbox.InboxSidebarRow(controller, InputKind.Touch, onClick = {
                            closeRail()
                            controller.open()
                        })
                    }
                },
            )
        }
    }
}

/** Delegates to [delegate] and calls [onOpenPage] whenever a page is opened (the content area shows a page again). */
private class NavigatingSidebarActions(
    private val delegate: SidebarActions,
    private val onOpenPage: () -> Unit,
) : SidebarActions by delegate {
    override fun open(pageId: PageId) {
        onOpenPage()
        delegate.open(pageId)
    }

    override fun addSubpage(parentId: PageId) {
        onOpenPage()
        delegate.addSubpage(parentId)
    }

    override fun newTopLevelPage() {
        onOpenPage()
        delegate.newTopLevelPage()
    }

    override fun newCanvas(parentId: PageId?) {
        onOpenPage()
        delegate.newCanvas(parentId)
    }

    override fun newTopLevelPage(title: String) {
        onOpenPage()
        delegate.newTopLevelPage(title)
    }

    override fun newPageNextToCurrent() {
        onOpenPage()
        delegate.newPageNextToCurrent()
    }
}

/** Delegates to [delegate] and calls [onNavigated] after every action that opens a page. */
private class ClosingSidebarActions(
    private val delegate: SidebarActions,
    private val onNavigated: () -> Unit,
) : SidebarActions by delegate {
    override fun open(pageId: PageId) {
        delegate.open(pageId)
        onNavigated()
    }

    override fun addSubpage(parentId: PageId) {
        delegate.addSubpage(parentId)
        onNavigated()
    }

    override fun newTopLevelPage() {
        delegate.newTopLevelPage()
        onNavigated()
    }

    override fun newCanvas(parentId: PageId?) {
        delegate.newCanvas(parentId)
        onNavigated()
    }

    override fun newTopLevelPage(title: String) {
        delegate.newTopLevelPage(title)
        onNavigated()
    }

    override fun newPageNextToCurrent() {
        delegate.newPageNextToCurrent()
        onNavigated()
    }
}

/** Every subpage of [node], all levels (the Export dialog's Subpages row). */
private fun descendantCount(node: io.hiki.app.sidebar.SidebarNode): Int = node.children.sumOf { 1 + descendantCount(it) }
