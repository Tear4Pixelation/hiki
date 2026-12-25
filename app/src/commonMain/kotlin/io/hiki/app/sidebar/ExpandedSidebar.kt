package io.hiki.app.sidebar

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import io.hiki.app.platform.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.CollectionInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.collectionInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.ui.draw.clip
import io.hiki.app.ui.menu.HikiMenu
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.toSize
import io.hiki.app.icons.MaterialSymbols
import io.hiki.app.shell.LocalSidebarSkeletonRows
import io.hiki.app.shell.workspaceSwitchRow
import io.hiki.app.theme.withThemeFontFamily
import kotlin.math.roundToInt
import io.hiki.app.ui.menu.HikiMenuDefaults
import io.hiki.app.ui.menu.HikiMenuScope
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first

/** What the expanded rail shows; collected from the store, settings and controller by the shell. */
internal data class SidebarContentState(
    val workspaceName: String,
    val rows: SidebarRows,
    val currentPageId: PageId?,
    val pinnedPageIds: List<PageId>,
    /** Number of entries in the trash (tops of deleted subtrees), shown next to "Trash". */
    val trashCount: Int = 0,
    /** The page tree the rows show (multiselect and drag rules: roots, subtrees, drop targets). */
    val tree: List<SidebarNode> = emptyList(),
    /** The open Inbox takes the selection: the open page's row isn't drawn selected (ui-inbox.md "Entry point"). */
    val pageSelectionHidden: Boolean = false,
)

/** Requests that need a dialog or a snackbar, handled by the app shell. */
internal interface SidebarHost {
    fun requestRename(pageId: PageId)

    fun requestMove(pageId: PageId)

    /** Whether "Copy to…" is offered: the app can reach other workspaces (a hosted workspace's move seam). */
    val canCopy: Boolean get() = false

    /** "Copy to…": the Move dialog in Copy mode (other workspaces only) for [pageId]. */
    fun requestCopy(pageId: PageId) {}

    /** The toolbar's "Copy N pages to…" for the picked pages. */
    fun requestCopyPages(pageIds: Set<PageId>) {}

    /**
     * "Move to trash" (menu or Delete key). Pages with subpages get a dialog first (docs/ui-sidebar.md,
     * "Delete dialog"). Returns `true` if the page was trashed right away.
     */
    fun requestDelete(pageId: PageId): Boolean

    fun openTrash()

    /** TEMPORARY: debug entry "Debug: simulate remote edit" (see PageTreeStore.simulateRemoteEdit). */
    fun simulateRemoteEdit(pageId: PageId)

    /** Whether the "More" menu offers "Export…" (docs/export.md): the app has a page exporter. */
    val canExport: Boolean get() = false

    /** "Export…": the Export dialog for [pageId]. */
    fun requestExport(pageId: PageId) {}

    /** Whether the "More" menu offers "Save iteration…" and "Iterations" (docs/ui-iterations.md §1). */
    val canIterate: Boolean get() = false

    /** The server keeps no iterations yet: both items show disabled with "Needs a newer server". */
    val iterationsNeedNewerServer: Boolean get() = false

    /** "Save iteration…": opens [pageId] and its Save dialog. */
    fun requestSaveIteration(pageId: PageId) {}

    /** "Iterations": opens [pageId] and its Iterations panel. */
    fun requestIterations(pageId: PageId) {}

    fun openSearch()

    // Multiselect and drag and drop (docs/ui-sidebar.md "Multiselect", "Drag and drop").

    /** What the user may change: bulk actions skip the rest, drops are refused with a reason. */
    val access: PageChangeAccess get() = PageChangeAccess.Unrestricted

    /** The toolbar's Move to… / M: "Move N pages to…" for the picked pages. */
    fun requestMovePages(pageIds: Set<PageId>) {}

    /**
     * The toolbar's trash / Del / a drop on Trash: the delete dialog (one choice per page with subpages) if any picked
     * page has subpages, else trashed at once with Undo. Returns `true` if the pages were trashed right away.
     */
    fun requestDeletePages(pageIds: Set<PageId>): Boolean = false

    /** Alt+Shift+arrows: moves [roots] to [destination] (one undo step, announced). */
    fun movePages(roots: List<PageId>, destination: MoveDestination) {}

    /** The toolbar's Pin / Unpin. */
    fun pinPages(pageIds: Set<PageId>, pin: Boolean) {}

    /** A drag ended on an allowed [target] at [windowPosition] (the editor needs it to place the links). */
    fun dropPages(pageIds: Set<PageId>, target: DropTarget, windowPosition: androidx.compose.ui.geometry.Offset) {}

    /** Whether links may be dropped into the open page's editor (it shows a page the user may edit). */
    fun editorDropVerdict(): DropVerdict = DropVerdict.Refused("Open a page to insert links")
}

/** Section header text: 14 sp medium, `onSurfaceVariant` (mockup line height ≈ 16 px). */
private val SectionHeaderTextStyle = TextStyle(
    fontSize = 14.sp,
    fontWeight = FontWeight.Medium,
    lineHeight = 16.sp,
    lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None),
)

private data class FocusRequest(val target: SidebarRowKey, val serial: Long)

/**
 * The expanded rail's content: top row (workspace button, search, menu toggle), the fixed "Pinned" section, the
 * scrolling "Pages" section, then the user row pinned at the bottom.
 */
@Composable
internal fun ExpandedSidebarContent(
    state: SidebarContentState,
    actions: SidebarActions,
    host: SidebarHost,
    inputKind: InputKind,
    toggleIcon: ImageVector,
    toggleDescription: String,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    /** Where the rail's scrollbars are, for the rail resize zone (wide layout only). */
    scrollbarHitRegions: ScrollbarHitRegions? = null,
    /** The "Types" header above "Pages" (hiki/docs/ui-types.md); null where there is no type editor. */
    typesHeader: TypesHeaderModel? = null,
    /** The workspace button, user row and banner (ui-app-identity.md); plain (name and initials only) by default. */
    identity: SidebarIdentity = remember(state.workspaceName) { PlainSidebarIdentity(state.workspaceName) },
    /** The multiselect and drag state, shared with the shell (dialogs, editor drop); a local one by default. */
    multiselect: SidebarMultiselectState = remember { SidebarMultiselectState() },
    /** The "Inbox" row under the top row, above Pinned (ui-inbox.md "Entry point"); null: no inbox (signed out, local). */
    inboxRow: (@Composable () -> Unit)? = null,
) {
    BoxWithConstraints(modifier.fillMaxSize()) {
        val railContentWidth = maxWidth - SidebarMetrics.RailPaddingHorizontal * 2
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = SidebarMetrics.RailPaddingTop, bottom = SidebarMetrics.RailPaddingBottom),
        ) {
            // Header order A (ui-app-identity.md §1, decided): workspace button · search · menu toggle. The workspace
            // icon's left edge is 24 dp from the rail's edge, the row icons' and the footer avatar's edge.
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = SidebarMetrics.RailPaddingHorizontal)
                    .padding(bottom = SidebarMetrics.TopBarBottomMargin),
            ) {
                Box(Modifier.weight(1f)) { identity.WorkspaceButton(railContentWidth, Modifier) }
                RailIconButton(icon = MaterialSymbols.Search, contentDescription = "Search (Ctrl+K)", onClick = host::openSearch)
                RailIconButton(icon = toggleIcon, contentDescription = toggleDescription, onClick = onToggle)
            }
            if (inboxRow != null) {
                Box(Modifier.fillMaxWidth().padding(horizontal = SidebarMetrics.RailPaddingHorizontal)) { inboxRow() }
            }
            PageTreeSections(
                pagesTitle = identity.pagesSectionTitle,
                workspaceActions = identity.showsWorkspaceActions,
                sharedWithMe = { identity.SharedWithMe() },
                state = state,
                actions = actions,
                host = host,
                inputKind = inputKind,
                scrollbarHitRegions = scrollbarHitRegions,
                typesHeader = typesHeader,
                multiselect = multiselect,
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
            // The user row: pinned below the pages, 8 dp above it (§5).
            Box(Modifier.fillMaxWidth().padding(horizontal = SidebarMetrics.RailPaddingHorizontal).padding(top = 8.dp)) {
                identity.UserRow(Modifier)
            }
        }
        // The selection toolbar floats over the user row (mockup section 3); it hides while dragging.
        val selection = multiselect.selection
        val toolbarState = remember(selection, state.tree, state.pinnedPageIds, host.access) {
            selectionToolbarState(state.tree, selection.pageIds, state.pinnedPageIds, host.access)
        }
        SelectionToolbar(
            visible = selection.isActive && multiselect.drag == null,
            count = selection.count,
            allPinned = toolbarState.allPinned,
            moveDisabledReason = toolbarState.moveDisabledReason,
            trashDisabledReason = toolbarState.trashDisabledReason,
            onClear = multiselect::clear,
            onMove = { host.requestMovePages(selection.pageIds) },
            onCopy = if (host.canCopy) ({ host.requestCopyPages(selection.pageIds) }) else null,
            onTogglePin = { host.pinPages(selection.pageIds, pin = !toolbarState.allPinned) },
            onTrash = { host.requestDeletePages(selection.pageIds) },
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = SidebarMetrics.RailPaddingBottom),
        )
    }
}

/** The selection toolbar's per-selection state: Pin or Unpin, and why Move / trash are off (none of the picks allow). */
internal data class SelectionToolbarState(val allPinned: Boolean, val moveDisabledReason: String?, val trashDisabledReason: String?)

internal fun selectionToolbarState(
    tree: List<SidebarNode>,
    picked: Set<PageId>,
    pinnedPageIds: List<PageId>,
    access: PageChangeAccess,
): SelectionToolbarState {
    val single = picked.singleOrNull()?.let { PageTreeEdits.find(tree, it)?.title }
    val move = BulkPageRules.planMove(tree, picked, access)
    val delete = BulkPageRules.planDelete(tree, picked, access)
    return SelectionToolbarState(
        allPinned = picked.isNotEmpty() && picked.all { it in pinnedPageIds },
        moveDisabledReason = if (move.roots.isEmpty() && picked.isNotEmpty()) {
            if (single != null) "Needs edit access to move “$single”" else "Needs edit access to move these pages"
        } else {
            null
        },
        trashDisabledReason = if (delete.deletable.isEmpty() && picked.isNotEmpty()) {
            if (single != null) "Needs edit access to “$single” and all its subpages" else "Needs edit access to these pages and all their subpages"
        } else {
            null
        },
    )
}

/** 48 dp icon button with a 24 dp glyph, as in the mockup's top row. */
@Composable
internal fun RailIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    IconButton(
        onClick = onClick,
        colors = IconButtonDefaults.iconButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant),
        shape = CircleShape,
        modifier = modifier.size(SidebarMetrics.TopBarIconButtonSize),
    ) {
        Icon(icon, contentDescription = contentDescription, modifier = Modifier.size(SidebarMetrics.TopBarIconSize))
    }
}

/**
 * "Pinned" (header and rows, fixed at the top; the rows scroll on their own when they would take more
 * than [SidebarMetrics.PinnedRowsMaxHeightFraction] of the height) and "Pages" (header and tree, the part
 * that scrolls). Both are one keyboard-navigable tree (roving focus across the two lists).
 */
@Composable
private fun PageTreeSections(
    state: SidebarContentState,
    actions: SidebarActions,
    host: SidebarHost,
    inputKind: InputKind,
    scrollbarHitRegions: ScrollbarHitRegions?,
    typesHeader: TypesHeaderModel?,
    multiselect: SidebarMultiselectState,
    modifier: Modifier = Modifier,
    /** The pages section's title and whether Trash and "+" show ([SidebarIdentity.pagesSectionTitle]). */
    pagesTitle: String = "Pages",
    workspaceActions: Boolean = true,
    /** The rail's Shared with me section, after the pages and before Trash (ui-groups.md §5.4). */
    sharedWithMe: (@Composable () -> Unit)? = null,
) {
    val rows = state.rows
    val pinnedListState = rememberLazyListState()
    val pagesListState = rememberLazyListState()
    val focusRequesters = remember { mutableStateMapOf<SidebarRowKey, FocusRequester>() }
    var activeRowKey by remember { mutableStateOf<SidebarRowKey?>(null) }
    var focusRequest by remember { mutableStateOf<FocusRequest?>(null) }
    var openMenuRowKey by remember { mutableStateOf<SidebarRowKey?>(null) }
    var menuOpenedFromKeyboard by remember { mutableStateOf(false) }
    /** The row whose leading segment has keyboard focus, `null` if focus is elsewhere. */
    var focusedRowKey by remember { mutableStateOf<SidebarRowKey?>(null) }

    // The roving tab stop: the last focused row if it still exists, else the current page's row in the
    // tree, else the first row. A function, so key handlers read the live state: several key presses can
    // arrive before the next recomposition.
    fun currentFocusTarget(): SidebarRowKey? {
        val currentPageRowKey = state.currentPageId?.let { SidebarRowKey(SidebarSection.Pages, it) }
        return activeRowKey?.takeIf { rows.indexOf(it) >= 0 }
            ?: currentPageRowKey?.takeIf { rows.indexOf(it) >= 0 }
            ?: rows.all.firstOrNull()?.key
    }
    val focusTargetKey = currentFocusTarget()

    // Lazy list layouts: pinned list = pinned rows; pages list = "Pages" header, tree rows.
    fun listStateOf(key: SidebarRowKey): LazyListState = when (key.section) {
        SidebarSection.Pinned -> pinnedListState
        SidebarSection.Pages -> pagesListState
    }
    fun lazyIndexOf(key: SidebarRowKey): Int = when (key.section) {
        SidebarSection.Pinned -> rows.pinned.indexOfFirst { it.key == key }
        SidebarSection.Pages -> rows.pages.indexOfFirst { it.key == key }.let { pageIndex -> if (pageIndex >= 0) 1 + pageIndex else -1 }
    }

    fun moveFocusTo(target: SidebarRowKey?) {
        if (target == null) return
        activeRowKey = target
        focusRequest = FocusRequest(target, (focusRequest?.serial ?: 0L) + 1)
    }

    LaunchedEffect(focusRequest) {
        val request = focusRequest ?: return@LaunchedEffect
        // A deleted row's successor may itself be gone: fall back to the current tab stop.
        val target = request.target.takeIf { rows.indexOf(it) >= 0 } ?: currentFocusTarget() ?: return@LaunchedEffect
        val lazyIndex = lazyIndexOf(target)
        val targetListState = listStateOf(target)
        if (lazyIndex >= 0 && targetListState.layoutInfo.visibleItemsInfo.none { it.index == lazyIndex }) {
            targetListState.scrollToItem(lazyIndex)
        }
        val requester = snapshotFlow { focusRequesters[target] }.filterNotNull().first()
        // The row's focus properties (roving tab stop) are applied in the frame after the state change.
        withFrameNanos { }
        requester.requestFocus()
    }

    /** The keyboard's multiselect and move keys (mockup section 6); true if [event] was one of them. */
    fun handleSelectionKey(event: KeyEvent, focusedKey: SidebarRowKey): Boolean {
        val selection = multiselect.selection
        val primary = event.isCtrlPressed || event.isMetaPressed
        when {
            event.key == Key.Escape && selection.isActive -> multiselect.clear()
            event.isShiftPressed && event.isAltPressed && !primary && event.key in moveKeys -> {
                val picked = if (selection.isActive) selection.pageIds else setOf(focusedKey.pageId)
                val roots = BulkPageRules.planMove(state.tree, picked, host.access).roots
                val step = when (event.key) {
                    Key.DirectionUp -> KeyboardMoveStep.Up
                    Key.DirectionDown -> KeyboardMoveStep.Down
                    Key.DirectionRight -> KeyboardMoveStep.Indent
                    else -> KeyboardMoveStep.Outdent
                }
                SidebarDropRules.keyboardStep(state.tree, roots, step)?.let { destination -> host.movePages(roots, destination) }
            }
            event.isShiftPressed && !primary && !event.isAltPressed && (event.key == Key.DirectionUp || event.key == Key.DirectionDown) -> {
                val (extended, newFocus) = selection.extend(rows, focusedKey, down = event.key == Key.DirectionDown) ?: return true
                multiselect.selection = extended
                moveFocusTo(newFocus)
            }
            primary && !event.isShiftPressed && !event.isAltPressed && event.key == Key.Spacebar -> multiselect.selection = selection.toggle(focusedKey)
            primary && !event.isShiftPressed && !event.isAltPressed && event.key == Key.A -> multiselect.selection = selection.selectAllPages(rows)
            selection.isActive && !primary && !event.isAltPressed && (event.key == Key.Delete || event.key == Key.Backspace) -> host.requestDeletePages(selection.pageIds)
            !primary && !event.isAltPressed && !event.isShiftPressed && event.key == Key.M -> {
                if (selection.isActive) host.requestMovePages(selection.pageIds) else host.requestMove(focusedKey.pageId)
            }
            else -> return false
        }
        return true
    }

    fun handleKey(event: KeyEvent): Boolean {
        if (event.type != KeyEventType.KeyDown) return false
        // Esc cancels a drag first (wherever focus is in the sections), else clears the selection.
        if (event.key == Key.Escape && multiselect.drag != null) {
            multiselect.drag = null
            return true
        }
        // Only while a row has focus (not e.g. the "Pages" + button inside the list).
        if (focusedRowKey == null) return false
        val focusedKey = currentFocusTarget() ?: return false
        if (handleSelectionKey(event, focusedKey)) return true
        val treeKey = treeKeyFor(event) ?: return false
        when (val result = TreeKeyboardNavigation.handle(treeKey, rows, focusedKey)) {
            is TreeKeyResult.MoveFocus -> moveFocusTo(result.target)
            is TreeKeyResult.Expand -> actions.toggleExpanded(result.pageId)
            is TreeKeyResult.Collapse -> actions.toggleExpanded(result.pageId)
            is TreeKeyResult.Open -> {
                multiselect.clear()
                actions.open(result.pageId)
            }
            is TreeKeyResult.Rename -> host.requestRename(result.pageId)
            is TreeKeyResult.Delete -> {
                if (host.requestDelete(result.pageId)) moveFocusTo(result.focusAfterwards)
            }
            is TreeKeyResult.OpenMenu -> {
                menuOpenedFromKeyboard = true
                openMenuRowKey = result.row
            }
            TreeKeyResult.None -> Unit
        }
        return true
    }

    fun closeMenu() {
        val menuRowKey = openMenuRowKey
        openMenuRowKey = null
        // Keyboard users get focus back on the row the menu belonged to.
        if (menuOpenedFromKeyboard) moveFocusTo(menuRowKey)
        menuOpenedFromKeyboard = false
    }

    /** A click on a row: Ctrl/⌘ toggles, Shift picks a range; a plain click opens (and ends selecting); on touch while selecting, a tap picks. */
    fun handleRowClick(row: SidebarRow, click: RowClick) {
        val selection = multiselect.selection
        val openPageRow = state.currentPageId?.let { SidebarRowKey(SidebarSection.Pages, it) }
        when {
            click == RowClick.Toggle -> multiselect.selection = selection.toggle(row.key)
            click == RowClick.Range || click == RowClick.AddRange ->
                multiselect.selection = selection.selectRange(rows, row.key, additive = click == RowClick.AddRange, fallbackAnchor = openPageRow)
            inputKind == InputKind.Touch && selection.isActive -> multiselect.selection = selection.toggle(row.key)
            else -> {
                multiselect.clear()
                activeRowKey = row.key
                actions.open(row.pageId)
            }
        }
    }

    // region Drag and drop (docs/ui-sidebar.md "Drag and drop"; mockup section 5)

    val density = LocalDensity.current
    var sectionsCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val autoExpanded = remember { mutableSetOf<PageId>() }
    val drag = multiselect.drag

    /** The registered row under [pointer] (window coordinates) in the Pages or Pinned list. */
    fun rowAt(pointer: Offset): Pair<SidebarRow, Rect>? {
        val area = multiselect.pagesAreaBounds
        for ((key, bounds) in multiselect.rowBounds) {
            if (!bounds.contains(pointer)) continue
            if (key.section == SidebarSection.Pages && area != null && !area.contains(pointer)) continue
            val row = rows.all.firstOrNull { it.key == key } ?: continue
            return row to bounds
        }
        return null
    }

    /** The drop target under [pointer]: Trash, Pinned, a page row (into or between), or the editor. */
    fun targetAt(pointer: Offset): DropTarget? {
        if (multiselect.trashBounds?.contains(pointer) == true) return DropTarget.Trash
        if (multiselect.sharedWithMeBounds?.contains(pointer) == true) return null
        if (multiselect.pinnedBounds?.contains(pointer) == true) return DropTarget.Pin
        val area = multiselect.pagesAreaBounds
        if (area != null && area.contains(pointer)) {
            val hit = rowAt(pointer)?.takeIf { it.first.key.section == SidebarSection.Pages }
            val indentPx = with(density) { SidebarMetrics.IndentPerLevel.toPx() }
            if (hit == null) {
                // Below the last row: the end of the tree, at the level the pointer asks for.
                val last = rows.pages.lastOrNull() ?: return null
                val lastBounds = multiselect.rowBounds[last.key] ?: return null
                // Only just below it: further down are "Shared with me" and Trash.
                if (pointer.y < lastBounds.bottom || pointer.y > lastBounds.bottom + lastBounds.height) return null
                val depth = SidebarDropRules.depthAt(pointer.x - lastBounds.left - with(density) { 8.dp.toPx() }, indentPx)
                return SidebarDropRules.between(state.tree, rows.pages, rows.pages.size, depth)
            }
            val (row, bounds) = hit
            val index = rows.pages.indexOf(row)
            return when (SidebarDropRules.zoneAt((pointer.y - bounds.top) / bounds.height.coerceAtLeast(1f))) {
                RowZone.Into -> DropTarget.Into(row.pageId)
                RowZone.Above, RowZone.Below -> {
                    val gap = if (SidebarDropRules.zoneAt((pointer.y - bounds.top) / bounds.height.coerceAtLeast(1f)) == RowZone.Above) index else index + 1
                    val depth = SidebarDropRules.depthAt(pointer.x - bounds.left - with(density) { 8.dp.toPx() }, indentPx)
                    SidebarDropRules.between(state.tree, rows.pages, gap, depth)
                }
            }
        }
        if (multiselect.editorBounds?.contains(pointer) == true) return DropTarget.Editor
        return null
    }

    fun verdictFor(pageIds: Set<PageId>, target: DropTarget): DropVerdict = when (target) {
        DropTarget.Trash -> if (BulkPageRules.planDelete(state.tree, pageIds, host.access).deletable.isEmpty()) {
            DropVerdict.Refused("Needs edit access to these pages and all their subpages")
        } else {
            DropVerdict.Allowed
        }
        DropTarget.Pin -> DropVerdict.Allowed
        DropTarget.Editor -> host.editorDropVerdict()
        is DropTarget.Into, is DropTarget.Between ->
            SidebarDropRules.verdict(state.tree, BulkPageRules.roots(state.tree, pageIds), target, host.access)
    }

    fun updateDrag(pointer: Offset) {
        val current = multiselect.drag ?: return
        val target = targetAt(pointer)
        multiselect.drag = current.copy(pointer = pointer, target = target, verdict = target?.let { verdictFor(current.pageIds, it) })
    }

    fun startDrag(row: SidebarRow, pointer: Offset) {
        openMenuRowKey = null
        multiselect.drag = SidebarDrag(pageIds = multiselect.draggedPagesFor(row), grabbed = row, pointer = pointer)
        updateDrag(pointer)
    }

    /** After a drag: auto-expanded pages collapse again unless the pages were dropped into them (or below them). */
    fun collapseAutoExpanded(droppedUnder: PageId?) {
        val keep = droppedUnder?.let { parent -> PageTreeEdits.pathTo(state.tree, parent).mapTo(HashSet()) { it.id } }.orEmpty()
        autoExpanded.filter { it !in keep }.forEach { pageId -> if (rows.all.any { it.pageId == pageId && it.isExpanded }) actions.toggleExpanded(pageId) }
        autoExpanded.clear()
    }

    fun finishDrag() {
        val current = multiselect.drag ?: return
        multiselect.drag = null
        val target = current.target
        val droppedUnder = when (target) {
            is DropTarget.Into -> target.pageId
            is DropTarget.Between -> target.parentId
            else -> null
        }
        collapseAutoExpanded(droppedUnder.takeIf { current.verdict == DropVerdict.Allowed })
        if (target != null && current.verdict == DropVerdict.Allowed) host.dropPages(current.pageIds, target, current.pointer)
    }

    fun cancelDrag() {
        if (multiselect.drag == null) return
        multiselect.drag = null
        collapseAutoExpanded(null)
    }

    // The gesture and the auto-scroll outlive recompositions (rows change while dragging): they call the newest handlers.
    val handlers by rememberUpdatedState(DragHandlers(::rowAt, ::startDrag, ::updateDrag, ::finishDrag, ::cancelDrag))

    // Auto-expand (mockup 5.5): hovering a collapsed page with subpages as a target for 600 ms expands it.
    val hoveredInto = (drag?.target as? DropTarget.Into)?.pageId?.takeIf { drag.verdict == DropVerdict.Allowed }
    LaunchedEffect(hoveredInto) {
        val pageId = hoveredInto ?: return@LaunchedEffect
        val row = rows.pages.firstOrNull { it.pageId == pageId }
        if (row == null || !row.hasChevron || row.isExpanded) return@LaunchedEffect
        kotlinx.coroutines.delay(AutoExpandDelayMillis)
        if (multiselect.drag != null) {
            actions.toggleExpanded(pageId)
            autoExpanded += pageId
        }
    }
    // Auto-scroll (mockup 5.8): within 48 dp of the Pages list's top or bottom edge, faster closer to the edge.
    LaunchedEffect(drag != null) {
        if (multiselect.drag == null) return@LaunchedEffect
        val edge = with(density) { AutoScrollEdge.toPx() }
        val maxStep = with(density) { AutoScrollMaxStep.toPx() }
        while (true) {
            withFrameNanos { }
            val current = multiselect.drag ?: break
            val area = multiselect.pagesAreaBounds ?: continue
            val pointer = current.pointer
            if (pointer.x < area.left || pointer.x > area.right) continue
            val step = when {
                pointer.y in area.top..(area.top + edge) -> -maxStep * (1f - (pointer.y - area.top) / edge)
                pointer.y in (area.bottom - edge)..area.bottom -> maxStep * (1f - (area.bottom - pointer.y) / edge)
                else -> 0f
            }
            if (step != 0f) {
                pagesListState.scrollBy(step)
                handlers.update(pointer)
            }
        }
    }

    val dragGestureModifier = Modifier
        .onGloballyPositioned { sectionsCoordinates = it }
        .pointerInput(inputKind) {
            val slop = if (inputKind == InputKind.Touch) viewConfiguration.touchSlop else DragStartDistance.toPx()
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                val coordinates = sectionsCoordinates?.takeIf { it.isAttached } ?: return@awaitEachGesture
                if (down.type == PointerType.Mouse && !currentEvent.buttons.isPrimaryPressed) return@awaitEachGesture
                val hit = handlers.rowAt(coordinates.localToWindow(down.position))
                if (hit == null) {
                    // A click on empty rail space (nothing below took it) ends the selection.
                    if (!multiselect.selection.isActive) return@awaitEachGesture
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Final)
                        val change = event.changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
                        if ((change.position - down.position).getDistance() > slop) return@awaitEachGesture
                        if (!change.pressed) {
                            if (!change.isConsumed) multiselect.clear()
                            return@awaitEachGesture
                        }
                    }
                }
                val grabbed = hit.first
                if (inputKind == InputKind.Touch) {
                    // Touch: long-press first (which also opens "More"), then move without lifting.
                    val stillDown = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            val change = event.changes.firstOrNull { it.id == down.id } ?: return@withTimeoutOrNull false
                            if (!change.pressed || (change.position - down.position).getDistance() > slop) return@withTimeoutOrNull false
                        }
                        @Suppress("UNREACHABLE_CODE")
                        false
                    }
                    if (stillDown != null) return@awaitEachGesture
                }
                // Pointer: press and move 4 dp; touch: move after the long-press.
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
                    if (!change.pressed) return@awaitEachGesture
                    if ((change.position - down.position).getDistance() > slop) {
                        change.consume()
                        handlers.start(grabbed, coordinates.localToWindow(change.position))
                        break
                    }
                }
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.firstOrNull { it.id == down.id }
                    if (change == null) {
                        handlers.cancel()
                        return@awaitEachGesture
                    }
                    change.consume()
                    if (!change.pressed) {
                        handlers.finish()
                        return@awaitEachGesture
                    }
                    // Esc cancelled the drag: swallow the rest of the gesture.
                    if (multiselect.drag != null) handlers.update(coordinates.localToWindow(change.position))
                }
            }
        }

    // endregion

    val selectionDescription = if (multiselect.selection.isActive) {
        "${multiselect.selection.count} of ${rows.all.map { it.pageId }.distinct().size} selected"
    } else {
        null
    }

    // Each row's place for a workspace switch's staggered entry (pinned first, then the tree).
    val switchIndexes = remember(rows) { rows.all.withIndex().associate { (index, row) -> row.key to index } }
    val treeRowItem: @Composable (SidebarRow) -> Unit = { row ->
        val inlineCommentsPreference = io.hiki.app.comments.LocalInlineComments.current
        val inlineComments = inlineCommentsPreference?.inline?.collectAsState()?.value
        val commentsShown = io.hiki.app.comments.LocalCommentsRepository.current != null
        val focusRequester = remember(row.key) { FocusRequester() }
        DisposableEffect(row.key, focusRequester) {
            focusRequesters[row.key] = focusRequester
            onDispose {
                if (focusRequesters[row.key] === focusRequester) focusRequesters.remove(row.key)
                multiselect.rowBounds.remove(row.key)
            }
        }
        val pageId = row.pageId
        val currentDrag = multiselect.drag
        TreeRow(
            row = row,
            modifier = Modifier.workspaceSwitchRow(switchIndexes[row.key] ?: 0).onGloballyPositioned { coordinates ->
                multiselect.rowBounds[row.key] = Rect(coordinates.positionInWindow(), coordinates.size.toSize())
            },
            isPicked = pageId in multiselect.selection,
            isSelecting = multiselect.selection.isActive,
            isDragged = currentDrag != null && pageId in currentDrag.pageIds,
            isDropTarget = currentDrag?.target == DropTarget.Into(pageId) && currentDrag.verdict == DropVerdict.Allowed &&
                row.key.section == SidebarSection.Pages,
            selectionDescription = selectionDescription,
            onRowClick = { click -> handleRowClick(row, click) },
            onSelect = { multiselect.selection = multiselect.selection.toggle(row.key) },
            // Pinned rows never show the selection (as in the mockup); the tree row does.
            isSelected = row.key.section == SidebarSection.Pages && pageId == state.currentPageId && !state.pageSelectionHidden,
            inputKind = inputKind,
            isMenuOpen = openMenuRowKey == row.key,
            isFocusTarget = row.key == focusTargetKey,
            focusRequester = focusRequester,
            onFocusChanged = { isFocused ->
                if (isFocused) {
                    activeRowKey = row.key
                    focusedRowKey = row.key
                    // Find on the page gives the focus back here when it closes (ui-find-replace.md §1).
                    io.hiki.app.editor.find.FindFocusReturn.gained(focusRequester)
                } else {
                    io.hiki.app.editor.find.FindFocusReturn.lost(focusRequester)
                    // Rows also report "not focused" when they are first attached; ignore those.
                    if (focusedRowKey == row.key) focusedRowKey = null
                }
            },
            onOpen = {
                activeRowKey = row.key
                actions.open(pageId)
            },
            onToggleExpanded = { actions.toggleExpanded(pageId) },
            onAddSubpage = { actions.addSubpage(pageId) },
            onAddSubcanvas = { actions.newCanvas(pageId) },
            onOpenMenu = {
                menuOpenedFromKeyboard = false
                openMenuRowKey = row.key
            },
            onDismissMenu = ::closeMenu,
            focusMenuFirstItem = menuOpenedFromKeyboard,
            menuContent = {
                pageMenuGroups(
                    isPinned = pageId in state.pinnedPageIds,
                    // Decision 2026-11-18: "Select" starts multiselect with this page (touch's way in; long-press stays "More").
                    onSelect = {
                        closeMenu()
                        multiselect.selection = multiselect.selection.pick(row.key)
                    },
                    onRename = {
                        closeMenu()
                        host.requestRename(pageId)
                    },
                    onMove = {
                        closeMenu()
                        host.requestMove(pageId)
                    },
                    onNewCanvas = {
                        closeMenu()
                        actions.newCanvas(pageId)
                    },
                    onCopy = if (host.canCopy) {
                        {
                            closeMenu()
                            host.requestCopy(pageId)
                        }
                    } else {
                        null
                    },
                    onTogglePin = {
                        closeMenu()
                        if (pageId in state.pinnedPageIds) actions.unpin(pageId) else actions.pin(pageId)
                    },
                    onDelete = {
                        closeMenu()
                        host.requestDelete(pageId)
                    },
                    onSimulateRemoteEdit = {
                        closeMenu()
                        host.simulateRemoteEdit(pageId)
                    },
                    onExport = if (host.canExport) {
                        {
                            closeMenu()
                            host.requestExport(pageId)
                        }
                    } else {
                        null
                    },
                    iterations = if (host.canIterate) {
                        PageMenuIterations(
                            needsNewerServer = host.iterationsNeedNewerServer,
                            onSave = {
                                closeMenu()
                                host.requestSaveIteration(pageId)
                            },
                            onOpen = {
                                closeMenu()
                                host.requestIterations(pageId)
                            },
                        )
                    } else {
                        null
                    },
                    inlineComments = inlineComments.takeIf { commentsShown },
                    onInlineComments = { choice ->
                        closeMenu()
                        inlineCommentsPreference?.setInline(choice)
                    },
                )
            },
        )
    }

    BoxWithConstraints(modifier.onPreviewKeyEvent(::handleKey).then(dragGestureModifier)) {
        val pinnedRowsMaxHeight = maxHeight * SidebarMetrics.PinnedRowsMaxHeightFraction
        Column(Modifier.fillMaxSize()) {
            if (rows.pinned.isNotEmpty()) {
                // The Pinned section (header and rows) is one drop target: dropping pins (decision 5).
                DisposableEffect(Unit) { onDispose { multiselect.pinnedBounds = null } }
                val pinTarget = drag?.target == DropTarget.Pin
                val outlineColor = MaterialTheme.colorScheme.primary
                Column(
                    Modifier
                        .onGloballyPositioned { multiselect.pinnedBounds = it.boundsInWindow() }
                        .drawWithContent {
                            drawContent()
                            if (pinTarget) {
                                val inset = SidebarMetrics.RailPaddingHorizontal.toPx() - 2.dp.toPx()
                                drawRoundRect(
                                    color = outlineColor,
                                    topLeft = Offset(inset, 0f),
                                    size = Size(size.width - inset * 2, size.height),
                                    cornerRadius = CornerRadius(20.dp.toPx()),
                                    style = Stroke(2.dp.toPx()),
                                )
                            }
                        },
                ) {
                SectionHeader(
                    title = "Pinned",
                    modifier = Modifier.padding(horizontal = SidebarMetrics.RailPaddingHorizontal),
                )
                SidebarScrollArea(
                    listState = pinnedListState,
                    inputKind = inputKind,
                    areaKey = "pinned",
                    scrollbarHitRegions = scrollbarHitRegions,
                    modifier = Modifier.fillMaxWidth().heightIn(max = pinnedRowsMaxHeight),
                ) {
                    LazyColumn(
                        state = pinnedListState,
                        contentPadding = PaddingValues(horizontal = SidebarMetrics.ScrollAreaBleed),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = SidebarMetrics.RailPaddingHorizontal - SidebarMetrics.ScrollAreaBleed)
                            .semantics { collectionInfo = CollectionInfo(rowCount = rows.pinned.size, columnCount = 1) },
                    ) {
                        items(rows.pinned, key = { lazyKeyOf(it.key) }, contentType = { "row" }) { row ->
                            treeRowItem(row)
                        }
                    }
                }
                }
            }
            if (typesHeader != null) {
                TypesSectionHeader(typesHeader, inputKind, Modifier.padding(horizontal = SidebarMetrics.RailPaddingHorizontal))
                typesHeader.files?.let { files -> FilesSectionHeader(files, Modifier.padding(horizontal = SidebarMetrics.RailPaddingHorizontal)) }
            }
            SidebarScrollArea(
                listState = pagesListState,
                inputKind = inputKind,
                areaKey = "pages",
                scrollbarHitRegions = scrollbarHitRegions,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .onGloballyPositioned { multiselect.pagesAreaBounds = it.boundsInWindow() },
            ) {
                PagesLazyColumn(
                    rows = rows,
                    listState = pagesListState,
                    inputKind = inputKind,
                    trashCount = state.trashCount,
                    onOpenTrash = host::openTrash,
                    onNewTopLevelPage = { actions.newTopLevelPage() },
                    onNewCanvas = { actions.newCanvas(null) },
                    title = pagesTitle,
                    workspaceActions = workspaceActions,
                    sharedWithMe = sharedWithMe,
                    treeRowItem = treeRowItem,
                    trashIsDropTarget = drag?.target == DropTarget.Trash && drag.verdict == DropVerdict.Allowed,
                    onTrashBounds = { bounds -> multiselect.trashBounds = bounds },
                    onSharedWithMeBounds = { bounds -> multiselect.sharedWithMeBounds = bounds },
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = SidebarMetrics.RailPaddingHorizontal - SidebarMetrics.ScrollAreaBleed),
                )
            }
        }
        // The insertion line between rows (mockup 5.3/5.4): 2 dp `primary` at the drop's level, with its level label.
        val between = (drag?.target as? DropTarget.Between)?.takeIf { drag.verdict == DropVerdict.Allowed }
        val lineBounds = between?.let { multiselect.rowBounds[it.lineRow] }
        val sections = sectionsCoordinates?.takeIf { it.isAttached }
        if (between != null && lineBounds != null && sections != null) {
            val topLeft = sections.windowToLocal(Offset(lineBounds.left, if (between.lineBelow) lineBounds.bottom else lineBounds.top))
            val indent = with(density) { (SidebarMetrics.LeadingPaddingStart + SidebarMetrics.IndentPerLevel * between.depth).toPx() }
            val label = between.parentId?.let { parent -> "In “${PageTreeEdits.find(state.tree, parent)?.title.orEmpty()}”" } ?: "Top level"
            InsertionLine(
                label = label,
                modifier = Modifier
                    .offset { IntOffset((topLeft.x + indent).roundToInt(), (topLeft.y - with(density) { 1.dp.toPx() }).roundToInt()) }
                    .width(with(density) { (lineBounds.width - indent).coerceAtLeast(0f).toDp() }),
            )
        }
        if (drag != null) SidebarDragPreview(drag, dragLabel(drag, state.tree), touch = inputKind == InputKind.Touch)
    }
}

/** The insertion line: 2 dp `primary` with a 6 dp dot at its start and the level ("In “Projects”", "Top level") at its end. */
@Composable
private fun InsertionLine(label: String, modifier: Modifier) {
    val colorScheme = MaterialTheme.colorScheme
    Box(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().offset(y = (-2).dp)) {
            Box(Modifier.size(6.dp).background(colorScheme.primary, CircleShape))
            Box(Modifier.weight(1f).height(2.dp).background(colorScheme.primary))
        }
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = colorScheme.onPrimary,
            maxLines = 1,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .offset(y = (-9).dp)
                .background(colorScheme.primary, RoundedCornerShape(4.dp))
                .padding(horizontal = 6.dp, vertical = 1.dp),
        )
    }
}

/** The drag preview's tooltip: what the drop does, or why it can't. */
private fun dragLabel(drag: SidebarDrag, tree: List<SidebarNode>): String? {
    (drag.verdict as? DropVerdict.Refused)?.let { return it.reason }
    val count = drag.pageIds.size
    return when (val target = drag.target) {
        is DropTarget.Into -> "Move into “${PageTreeEdits.find(tree, target.pageId)?.title.orEmpty()}”"
        is DropTarget.Between, null -> null
        DropTarget.Trash -> "Move ${pagesText(count)} to trash"
        DropTarget.Pin -> if (count == 1) "Pin" else "Pin $count pages"
        DropTarget.Editor -> if (count == 1) "Insert a link" else "Insert $count links"
    }
}

/** The scrolling part: the "Pages" header (with its `+`) and the tree, with room for the FAB at the end. */
@Composable
private fun PagesLazyColumn(
    rows: SidebarRows,
    listState: LazyListState,
    inputKind: InputKind,
    trashCount: Int,
    onOpenTrash: () -> Unit,
    onNewTopLevelPage: () -> Unit,
    onNewCanvas: () -> Unit,
    treeRowItem: @Composable (SidebarRow) -> Unit,
    modifier: Modifier,
    title: String = "Pages",
    workspaceActions: Boolean = true,
    sharedWithMe: (@Composable () -> Unit)? = null,
    trashIsDropTarget: Boolean = false,
    onTrashBounds: (Rect?) -> Unit = {},
    onSharedWithMeBounds: (Rect?) -> Unit = {},
) {
    val skeletonRows = if (rows.pages.isEmpty()) LocalSidebarSkeletonRows.current else 0
    LazyColumn(
        state = listState,
        contentPadding = PaddingValues(
            start = SidebarMetrics.ScrollAreaBleed,
            end = SidebarMetrics.ScrollAreaBleed,
            bottom = SidebarMetrics.ListBottomPadding,
        ),
        modifier = modifier
            .semantics { collectionInfo = CollectionInfo(rowCount = rows.pages.size, columnCount = 1) },
    ) {
        item(key = "header:pages", contentType = "header") {
            SectionHeader(
                title = title,
                // "+" a one-click New page, beside it a one-click New canvas (docs/canvas.md §1).
                trailing = if (workspaceActions) ({ NewPageAndCanvasButtons(onNewPage = onNewTopLevelPage, onNewCanvas = onNewCanvas) }) else null,
            )
        }
        items(rows.pages, key = { lazyKeyOf(it.key) }, contentType = { "row" }) { row ->
            treeRowItem(row)
        }
        // A workspace opening after a switch with no cached sidebar: placeholder rows instead of an empty list.
        if (skeletonRows > 0) {
            items(skeletonRows, key = { "skeleton:$it" }, contentType = { "skeleton" }) { index ->
                SkeletonRow(index, inputKind)
            }
        }
        if (sharedWithMe != null) {
            item(key = "shared-with-me", contentType = "shared-with-me") {
                DisposableEffect(Unit) { onDispose { onSharedWithMeBounds(null) } }
                Box(Modifier.onGloballyPositioned { onSharedWithMeBounds(it.boundsInWindow()) }) { sharedWithMe() }
            }
        }
        if (workspaceActions) {
            item(key = "trash", contentType = "trash") {
                DisposableEffect(Unit) { onDispose { onTrashBounds(null) } }
                TrashRow(
                    trashCount = trashCount,
                    inputKind = inputKind,
                    onClick = onOpenTrash,
                    isDropTarget = trashIsDropTarget,
                    modifier = Modifier.onGloballyPositioned { onTrashBounds(it.boundsInWindow()) },
                )
            }
        }
    }
}

/** The drag's entry points, read through `rememberUpdatedState` by the long-lived gesture. */
private class DragHandlers(
    val rowAt: (Offset) -> Pair<SidebarRow, Rect>?,
    val start: (SidebarRow, Offset) -> Unit,
    val update: (Offset) -> Unit,
    val finish: () -> Unit,
    val cancel: () -> Unit,
)

/** Pointer drags start after 4 dp of movement (mockup section 5). */
private val DragStartDistance = 4.dp

/** Hovering a collapsed page this long while dragging expands it. */
private const val AutoExpandDelayMillis = 600L

/** The Pages list scrolls while dragging within this distance of its top or bottom edge … */
private val AutoScrollEdge = 48.dp

/** … by up to this much per frame (at the edge). */
private val AutoScrollMaxStep = 12.dp

private val moveKeys = setOf(Key.DirectionUp, Key.DirectionDown, Key.DirectionLeft, Key.DirectionRight)

/** Lazy list keys must be saveable (a Bundle on Android), so rows are keyed by a string. */
private fun lazyKeyOf(key: SidebarRowKey): String = "${key.section.name}:${key.pageId.value}"

/** Maps a key event to the tree's keyboard model; `null` lets the event through. */
private fun treeKeyFor(event: KeyEvent): TreeKey? {
    val hasOtherModifier = event.isCtrlPressed || event.isAltPressed || event.isMetaPressed
    if (hasOtherModifier) return null
    if (event.isShiftPressed) return if (event.key == Key.F10) TreeKey.OpenMenu else null
    return when (event.key) {
        Key.DirectionUp -> TreeKey.Up
        Key.DirectionDown -> TreeKey.Down
        Key.DirectionLeft -> TreeKey.Left
        Key.DirectionRight -> TreeKey.Right
        Key.MoveHome -> TreeKey.Home
        Key.MoveEnd -> TreeKey.End
        Key.Enter, Key.NumPadEnter -> TreeKey.Enter
        Key.F2 -> TreeKey.Rename
        Key.Delete -> TreeKey.Delete
        Key.Menu -> TreeKey.OpenMenu
        else -> null
    }
}

/**
 * "Pinned" / "Pages" header: 14 sp medium, padding 16 start, 16 top, 6 bottom, laid out across the same
 * width as the rows. The trailing button is centred on the rows' trailing-button column
 * ([SidebarMetrics.SectionHeaderPaddingEnd]).
 */
@Composable
internal fun SectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    trailingIcon: ImageVector? = null,
    trailingDescription: String? = null,
    onTrailingClick: () -> Unit = {},
    /** Instead of [trailingIcon]: a trailing control of its own (the Pages header's New split button). */
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            .padding(
                start = SidebarMetrics.SectionHeaderPaddingStart,
                end = SidebarMetrics.SectionHeaderPaddingEnd,
                top = SidebarMetrics.SectionHeaderPaddingTop,
                bottom = SidebarMetrics.SectionHeaderPaddingBottom,
            ),
    ) {
        Text(
            text = title,
            style = SectionHeaderTextStyle.withThemeFontFamily(),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f).semantics { heading() },
        )
        if (trailing != null) {
            trailing()
        } else if (trailingIcon != null) {
            SmallHeaderButton(trailingIcon, trailingDescription ?: title, onTrailingClick)
        }
    }
}

/** Test tags of the Pages header's New buttons. */
internal object NewButtonTags {
    const val NEW_PAGE = "sidebar-new-page"
    const val NEW_CANVAS = "sidebar-new-canvas"
}

/**
 * The Pages header's New buttons (docs/canvas.md §1, user 2026-12-05: two plain icon buttons, no menu): "+" is a
 * one-click New page as before, the canvas icon a one-click New canvas (tooltip "New canvas"). Same on phone.
 */
@Composable
internal fun NewPageAndCanvasButtons(onNewPage: () -> Unit, onNewCanvas: () -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
        HeaderTooltip("New canvas") {
            SmallHeaderButton(io.hiki.app.icons.CanvasSymbols.DashboardCustomize, "New canvas", onNewCanvas, tag = NewButtonTags.NEW_CANVAS)
        }
        SmallHeaderButton(MaterialSymbols.Add, "New page", onNewPage, tag = NewButtonTags.NEW_PAGE)
    }
}

/** The app's plain M3 tooltip below a header button. */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun HeaderTooltip(text: String, content: @Composable () -> Unit) {
    androidx.compose.material3.TooltipBox(
        positionProvider = androidx.compose.material3.TooltipDefaults.rememberTooltipPositionProvider(androidx.compose.material3.TooltipAnchorPosition.Below),
        tooltip = { PlainTooltip { Text(text) } },
        state = androidx.compose.material3.rememberTooltipState(),
        content = content,
    )
}

/**
 * The sidebar's "Types" header: [selected] while the overview or a type is open; [onOpen] the overview, [onNewType] its
 * `+`. [files]: the "Files" header under it (docs/ui-files.md), null where there is no Files page.
 */
internal class TypesHeaderModel(val selected: Boolean, val onOpen: () -> Unit, val onNewType: () -> Unit, val files: FilesHeaderModel? = null)

/** The sidebar's "Files" header: [selected] while the Files page is open. */
internal class FilesHeaderModel(val selected: Boolean, val onOpen: () -> Unit)

/** Test tags of the "Types" header (kept in sync with io.hiki.app.types.TypesTestTags). */
internal object TypesHeaderTestTags {
    const val HEADER = "types-sidebar-header"
    const val ADD = "types-sidebar-add"
}

/**
 * "Types" (hiki/docs/ui-types.md "Sidebar: Types header"): a section header you can click, above "Pages", with no list
 * under it. The whole row (40 dp, fully rounded, 8 % hover, keyboard focus ring) opens the Types overview; selected
 * (`secondaryContainer`) while the overview or a type is open. Its `+` (the 28 dp trailing button of section headers)
 * shows only on hover or focus within, always on touch, and creates a type.
 */
@Composable
internal fun TypesSectionHeader(model: TypesHeaderModel, inputKind: InputKind, modifier: Modifier = Modifier) {
    val colorScheme = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val isHovered by interactionSource.collectIsHoveredAsState()
    val keyboardFocused = io.hiki.app.ui.focusVisible(interactionSource)
    var focusWithin by remember { mutableStateOf(false) }
    val shape = androidx.compose.foundation.shape.RoundedCornerShape(SidebarTypesMetrics.Height / 2)
    val container = when {
        model.selected -> colorScheme.secondaryContainer
        isHovered -> colorScheme.onSurface.copy(alpha = 0.08f)
        else -> colorScheme.onSurface.copy(alpha = 0f)
    }
    val plusVisible = isHovered || focusWithin || inputKind == InputKind.Touch
    val plusAlpha by androidx.compose.animation.core.animateFloatAsState(
        if (plusVisible) 1f else 0f,
        MaterialTheme.motionScheme.fastEffectsSpec(),
    )
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .padding(top = SidebarTypesMetrics.Top)
            .fillMaxWidth()
            .heightIn(min = SidebarTypesMetrics.Height)
            .background(container, shape)
            // The sidebar's focus ring: 2 dp `secondary`, inside (`box-shadow: inset 0 0 0 2px`).
            .then(if (keyboardFocused) Modifier.border(2.dp, colorScheme.secondary, shape) else Modifier)
            .onFocusChanged { focusWithin = it.hasFocus }
            .hoverable(interactionSource)
            .clickable(interactionSource = interactionSource, indication = null, role = Role.Button, onClick = model.onOpen)
            .semantics { heading() }
            .padding(start = SidebarMetrics.SectionHeaderPaddingStart, end = SidebarMetrics.SectionHeaderPaddingEnd)
            .testTag(TypesHeaderTestTags.HEADER),
    ) {
        Text(
            text = "Types",
            style = SectionHeaderTextStyle.withThemeFontFamily(),
            color = if (model.selected) colorScheme.onSecondaryContainer else colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        Box(Modifier.graphicsLayer { alpha = plusAlpha }.testTag(TypesHeaderTestTags.ADD)) {
            SmallHeaderButton(MaterialSymbols.Add, "New type", model.onNewType)
        }
    }
}

/** "Files" under "Types": the same header row without a `+`, 2 dp below it. */
@Composable
private fun FilesSectionHeader(model: FilesHeaderModel, modifier: Modifier = Modifier) {
    val colorScheme = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val isHovered by interactionSource.collectIsHoveredAsState()
    val keyboardFocused = io.hiki.app.ui.focusVisible(interactionSource)
    val shape = androidx.compose.foundation.shape.RoundedCornerShape(SidebarTypesMetrics.Height / 2)
    val container = when {
        model.selected -> colorScheme.secondaryContainer
        isHovered -> colorScheme.onSurface.copy(alpha = 0.08f)
        else -> colorScheme.onSurface.copy(alpha = 0f)
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .padding(top = SidebarTypesMetrics.FilesTop)
            .fillMaxWidth()
            .heightIn(min = SidebarTypesMetrics.Height)
            .background(container, shape)
            .then(if (keyboardFocused) Modifier.border(2.dp, colorScheme.secondary, shape) else Modifier)
            .hoverable(interactionSource)
            .clickable(interactionSource = interactionSource, indication = null, role = Role.Button, onClick = model.onOpen)
            .semantics { heading() }
            .padding(start = SidebarMetrics.SectionHeaderPaddingStart, end = SidebarMetrics.SectionHeaderPaddingEnd)
            .testTag(io.hiki.app.files.FileTestTags.SIDEBAR_HEADER),
    ) {
        Text(
            text = "Files",
            style = SectionHeaderTextStyle.withThemeFontFamily(),
            color = if (model.selected) colorScheme.onSecondaryContainer else colorScheme.onSurfaceVariant,
        )
    }
}

private object SidebarTypesMetrics {
    val FilesTop = 2.dp

    /** `.types-head{margin-top:6px;height:40px}`. */
    val Top = 6.dp
    val Height = 40.dp
}

/** The 28 dp round "+" next to "Pages" (18 dp glyph). */
@Composable
private fun SmallHeaderButton(icon: ImageVector, contentDescription: String, onClick: () -> Unit, tag: String? = null) {
    val interactionSource = remember { MutableInteractionSource() }
    val isHovered by interactionSource.collectIsHoveredAsState()
    val isFocused by interactionSource.collectIsFocusedAsState()
    val colorScheme = MaterialTheme.colorScheme
    val stateLayerAlpha = when {
        isFocused -> 0.10f
        isHovered -> 0.08f
        else -> 0f
    }
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(SidebarMetrics.SectionHeaderButtonSize)
            .background(colorScheme.onSurface.copy(alpha = stateLayerAlpha), CircleShape)
            .then(if (isFocused) Modifier.border(2.dp, colorScheme.secondary, CircleShape) else Modifier)
            .clickable(interactionSource = interactionSource, indication = null, role = Role.Button, onClick = onClick)
            .semantics { this.contentDescription = contentDescription }
            .then(if (tag != null) Modifier.testTag(tag) else Modifier),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = colorScheme.onSurfaceVariant,
            modifier = Modifier.size(SidebarMetrics.SectionHeaderIconSize),
        )
    }
}

/** The page menu's Iterations items (docs/ui-iterations.md §1). */
internal class PageMenuIterations(val needsNewerServer: Boolean, val onSave: () -> Unit, val onOpen: () -> Unit)

/**
 * The "More" menu (spec: rename, move to…, pin/unpin, delete to trash) as [HikiMenu] groups: the page
 * edits, then "Export…" (docs/export.md; when [onExport] is set), then the destructive "Move to trash" in its own group.
 */
private fun HikiMenuScope.pageMenuGroups(
    isPinned: Boolean,
    onSelect: () -> Unit,
    onRename: () -> Unit,
    onMove: () -> Unit,
    onTogglePin: () -> Unit,
    onDelete: () -> Unit,
    onSimulateRemoteEdit: () -> Unit,
    onExport: (() -> Unit)? = null,
    /** "Copy to…" (another workspace only); null: no other workspaces reachable. */
    onCopy: (() -> Unit)? = null,
    /** "Inline comments" (docs/comments.md §3, this viewer's own choice); null: no comments here. */
    inlineComments: io.hiki.app.comments.InlineComments? = null,
    onInlineComments: (io.hiki.app.comments.InlineComments) -> Unit = {},
    /** "New canvas" inside this page (docs/canvas.md §1); null: not offered. */
    onNewCanvas: (() -> Unit)? = null,
    /** "Save iteration…" and "Iterations" (docs/ui-iterations.md §1); null: no iterations here. */
    iterations: PageMenuIterations? = null,
) {
    group {
        item(text = "Select", onClick = onSelect, leadingIcon = { MenuIcon(MaterialSymbols.CheckCircleFilled) })
        item(text = "Rename", onClick = onRename, leadingIcon = { MenuIcon(MaterialSymbols.Edit) }, trailingText = "F2")
        item(text = "Move to…", onClick = onMove, leadingIcon = { MenuIcon(MaterialSymbols.DriveFileMove) })
        if (onCopy != null) {
            item(text = "Copy to…", onClick = onCopy, leadingIcon = { MenuIcon(io.hiki.app.icons.ShareSymbols.ContentCopy) }, modifier = Modifier.testTag("page-menu-copy"))
        }
        item(
            text = if (isPinned) "Unpin" else "Pin",
            onClick = onTogglePin,
            leadingIcon = { MenuIcon(if (isPinned) MaterialSymbols.KeepOff else MaterialSymbols.Keep) },
        )
        if (onNewCanvas != null) {
            item(text = "New canvas", onClick = onNewCanvas, leadingIcon = { MenuIcon(io.hiki.app.icons.CanvasSymbols.DashboardCustomize) }, modifier = Modifier.testTag("page-menu-new-canvas"))
        }
    }
    if (onExport != null) {
        group {
            item(text = "Export…", onClick = onExport, leadingIcon = { MenuIcon(io.hiki.app.icons.ShareSymbols.Download) }, modifier = Modifier.testTag("page-menu-export"))
        }
    }
    if (iterations != null) {
        group {
            val isApple = io.hiki.app.platform.isApplePlatform()
            val note = if (iterations.needsNewerServer) "Needs a newer server" else null
            item(
                text = "Save iteration…",
                onClick = iterations.onSave,
                leadingIcon = { MenuIcon(io.hiki.app.icons.FontSymbols.Commit) },
                trailingText = io.hiki.app.iterations.iterationShortcutLabel("S", isApple).takeIf { note == null },
                enabled = note == null,
                supportingText = note,
                modifier = Modifier.testTag("page-menu-save-iteration"),
            )
            item(
                text = "Iterations",
                onClick = iterations.onOpen,
                leadingIcon = { MenuIcon(io.hiki.app.icons.FontSymbols.History) },
                trailingText = io.hiki.app.iterations.iterationShortcutLabel("H", isApple).takeIf { note == null },
                enabled = note == null,
                supportingText = note,
                modifier = Modifier.testTag("page-menu-iterations"),
            )
        }
    }
    if (inlineComments != null) {
        group(label = "Inline comments") {
            for (choice in io.hiki.app.comments.InlineComments.entries) {
                item(
                    text = choice.label,
                    onClick = { onInlineComments(choice) },
                    selected = choice == inlineComments,
                    modifier = Modifier.testTag("page-menu-inline-comments-${choice.key}"),
                )
            }
        }
    }
    group {
        item(text = "Move to trash", onClick = onDelete, leadingIcon = { MenuIcon(MaterialSymbols.Delete) }, trailingText = "Del", danger = true)
    }
    // TEMPORARY: renames the page as another device would, to try the undo-conflict dialog; goes once two-device testing replaced it.
    group {
        item(text = "Debug: simulate remote edit", onClick = onSimulateRemoteEdit, leadingIcon = { MenuIcon(MaterialSymbols.SyncAlt) })
    }
}

/** Widths of the skeleton rows' title bars, in turn, so the placeholder reads as a list of pages. */
private val SkeletonTitleFractions = listOf(0.62f, 0.44f, 0.71f, 0.53f, 0.38f, 0.66f, 0.49f, 0.58f)

/** A page row's placeholder while a workspace opens without a cached sidebar: icon and title as quiet shapes. */
@Composable
private fun SkeletonRow(index: Int, inputKind: InputKind) {
    val tone = MaterialTheme.colorScheme.surfaceContainerHighest
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .workspaceSwitchRow(index)
            .fillMaxWidth()
            .padding(vertical = SidebarMetrics.RowVerticalMargin)
            .height(SidebarMetrics.rowHeight(inputKind))
            .padding(start = SidebarMetrics.LeadingPaddingStart, end = SidebarMetrics.LeadingPaddingStart)
            .testTag("sidebar-skeleton-row"),
    ) {
        Box(Modifier.size(SidebarMetrics.PageIconSize).background(tone, RoundedCornerShape(6.dp)))
        Box(Modifier.width(12.dp))
        Box(
            Modifier
                .fillMaxWidth(SkeletonTitleFractions[index % SkeletonTitleFractions.size])
                .height(12.dp)
                .background(tone, RoundedCornerShape(6.dp)),
        )
    }
}

/** A menu item's leading icon at the menu's icon size (20 dp). */
@Composable
private fun MenuIcon(icon: ImageVector) {
    Icon(icon, contentDescription = null, modifier = Modifier.size(HikiMenuDefaults.IconSize))
}
