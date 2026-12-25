package io.hiki.app.inbox

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import io.hiki.app.files.icon
import io.hiki.app.icons.DatabaseSymbols
import io.hiki.app.icons.FontSymbols
import io.hiki.app.icons.InboxSymbols
import io.hiki.app.icons.MaterialSymbols
import io.hiki.app.icons.PageIcons
import io.hiki.app.icons.SearchSymbols
import io.hiki.app.icons.ShareSymbols
import io.hiki.app.platform.onPreviewKeyEvent
import io.hiki.app.sharing.PersonAvatar
import io.hiki.app.ui.menu.HikiMenu
import io.hiki.app.ui.menu.HikiMenuContent
import io.hiki.app.ui.menu.HikiMenuGroupScope
import io.hiki.app.ui.menu.HikiMenuPlacement
import io.hiki.app.ui.snackbar.LocalHikiSnackbars
import io.hiki.core.files.FileType
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** How the Inbox is shown (hiki/docs/ui-inbox.md "Panel (default) and Expand", "Phone"). */
enum class InboxPresentation {
    /** Beside the sidebar on expanded windows, pushing the content pane (the pane's tone, no shadow). */
    Docked,

    /** Over the content on medium windows (< 840 dp): `surfaceContainerLow`, elevation 3. */
    Floating,

    /** Expand: the whole content area, a page with the title "Inbox" (max width 760 dp). */
    Expanded,

    /** Phone: a full-screen destination with a top app bar (back, "Inbox", Mark all as read, ⋯). */
    Phone,
}

/** Test tags of the Inbox. */
object InboxTestTags {
    const val PANEL = "inbox-panel"
    const val SEARCH = "inbox-search"
    const val LIST = "inbox-list"
    const val ROW = "inbox-row"
    const val GROUP_HEADING = "inbox-group-heading"
    const val ROW_TOOLBAR = "inbox-row-toolbar"
    const val ROW_TEXT = "inbox-row-text"
    const val ROW_AVATAR = "inbox-row-avatar"
    const val SUGGESTIONS = "inbox-suggestions"
    const val EMPTY = "inbox-empty"
    const val SIDEBAR_ROW = "inbox-sidebar-row"
}

/** The Inbox's numbers (ui-inbox.md; the mockup's CSS where the spec is silent). */
internal object InboxMetrics {
    val PanelWidth = 420.dp
    val PanelGap = 8.dp
    val PanelCorner = 28.dp
    val ExpandedMaxWidth = 760.dp
    val HeaderMinHeight = 64.dp
    val SearchHeight = 48.dp
    val ChipHeight = 32.dp
    val RowOuterCorner = 16.dp
    val RowInnerCorner = 4.dp
    val RowGap = 2.dp
    val AvatarSize = 32.dp
    val SecondAvatarSize = 24.dp
    val EmptyDisc = 80.dp
    val ToolbarButton = 32.dp

    /** The medium/expanded breakpoint: below it the panel floats over the content. */
    val FloatingBelowWidth = 840.dp
}

/**
 * The Inbox's content in any [presentation]: header, the always-shown solid search field, the filter chips, the
 * grouped list, the row and header menus, the empty states and the invitation dialog. The caller places it (the
 * panel's frame, the content pane, the phone screen) and provides the background ([inboxBackground]).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InboxContent(controller: InboxController, presentation: InboxPresentation, modifier: Modifier = Modifier, onBack: () -> Unit = controller::close) {
    val state by controller.repository.state.collectAsState()
    val snackbars = LocalHikiSnackbars.current
    SideEffect { controller.snackbars = snackbars }
    val now by produceState(currentMillis()) {
        while (true) {
            delay(60_000)
            value = currentMillis()
        }
    }
    val query = controller.query()
    val result = remember(state.items, query) { InboxSearch.apply(state.items, query) }
    val groups = remember(result) { InboxList.group(result.items) }
    val archivedGroups = remember(result) { InboxList.group(result.archivedMatches) }
    val visibleRows = remember(groups, archivedGroups) { InboxList.rows(groups) + InboxList.rows(archivedGroups) }
    val scopedUnread = remember(state.items, query.workspaceId) { InboxSearch.unreadCount(state.items, query.workspaceId) }
    val listState = rememberLazyListState()
    val coroutineScope = rememberCoroutineScope()
    val rowFocus = remember { HashMap<String, FocusRequester>() }
    val closeAfterOpen = presentation == InboxPresentation.Phone

    fun focusRow(row: InboxRow?) {
        row ?: return
        controller.focusedRowKey = row.key
        coroutineScope.launch {
            val index = lazyIndexOf(groups, archivedGroups, row.key)
            if (index >= 0) listState.animateScrollToItem(index, scrollOffset = -120)
            runCatching { rowFocus[row.key]?.requestFocus() }
        }
    }

    Column(
        modifier = modifier
            .testTag(InboxTestTags.PANEL)
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                if (event.key == Key.F && (event.isCtrlPressed || event.isMetaPressed)) {
                    runCatching { controller.searchFocusRequester.requestFocus() }
                    true
                } else {
                    false
                }
            }
            .onKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) controller.escape() else false
            },
    ) {
        val mainActions: @Composable () -> Unit = {
            HeaderActions(controller, presentation, visible = result.items)
        }
        when (presentation) {
            InboxPresentation.Docked, InboxPresentation.Floating -> PanelHeader(controller, mainActions)
            InboxPresentation.Expanded -> ExpandedHeader(controller, mainActions)
            InboxPresentation.Phone -> PhoneHeader(controller, onBack, mainActions)
        }
        val sideMargin = when (presentation) {
            InboxPresentation.Expanded -> 0.dp
            else -> 16.dp
        }
        InboxSearchField(
            controller = controller,
            items = state.items,
            onMoveToList = { focusRow(visibleRows.firstOrNull()) },
            modifier = Modifier.padding(start = sideMargin, end = sideMargin, top = if (presentation == InboxPresentation.Expanded) 0.dp else 4.dp, bottom = if (presentation == InboxPresentation.Expanded) 12.dp else 8.dp),
        )
        if (controller.archivedView) ArchivedBar(controller, Modifier.padding(horizontal = if (presentation == InboxPresentation.Expanded) 0.dp else 8.dp))
        InboxFilterChips(
            controller = controller,
            scopedUnread = scopedUnread,
            modifier = Modifier.padding(start = sideMargin, end = sideMargin, top = if (presentation == InboxPresentation.Expanded) 0.dp else 4.dp, bottom = if (presentation == InboxPresentation.Expanded) 12.dp else 8.dp),
        )
        val listPadding = when (presentation) {
            InboxPresentation.Expanded -> PaddingValues(bottom = 24.dp)
            InboxPresentation.Phone -> PaddingValues(start = 8.dp, end = 8.dp, bottom = 24.dp)
            else -> PaddingValues(start = 12.dp, end = 12.dp, bottom = 24.dp)
        }
        val tile = rowTileColor(presentation)
        if (!state.loaded) {
            Spacer(Modifier.weight(1f))
        } else if (groups.isEmpty() && archivedGroups.isEmpty() && !(query.reminders && (upcomingReminders(controller).isNotEmpty() || doneReminders(controller).isNotEmpty()))) {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                InboxEmpty(inboxEmptyState(query, state.items.isNotEmpty()), controller, Modifier.align(Alignment.TopCenter))
            }
        } else {
            InboxList(
                controller = controller,
                groups = groups,
                archivedGroups = archivedGroups,
                searching = query.isSearch,
                capped = state.capped,
                query = query,
                now = now,
                tile = tile,
                listState = listState,
                rowFocus = rowFocus,
                contentPadding = listPadding,
                closeAfterOpen = closeAfterOpen,
                onMove = { row, step ->
                    val index = visibleRows.indexOfFirst { it.key == row.key }
                    if (step < 0 && index == 0) {
                        runCatching { controller.searchFocusRequester.requestFocus() }
                    } else {
                        focusRow(visibleRows.getOrNull((index + step).coerceIn(0, visibleRows.lastIndex)))
                    }
                },
                onArchiveFromKeyboard = { row ->
                    val index = visibleRows.indexOfFirst { it.key == row.key }
                    val next = visibleRows.getOrNull(index + 1) ?: visibleRows.getOrNull(index - 1)
                    controller.toggleArchived(row)
                    focusRow(next)
                },
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
        }
    }
    controller.invitation?.let { invitation -> JoinWorkspaceDialog(invitation, controller) }
}

/** The background of the inbox's frame in [presentation] (inside ContentPaneTheme except on phones). */
@Composable
fun inboxBackground(presentation: InboxPresentation): Color {
    val colors = MaterialTheme.colorScheme
    return when (presentation) {
        InboxPresentation.Floating -> colors.surfaceContainerLow
        else -> colors.surface
    }
}

/** Row tiles: `surfaceContainer` in the panel and on phones, `surfaceContainerLow` when expanded. */
@Composable
private fun rowTileColor(presentation: InboxPresentation): Color =
    if (presentation == InboxPresentation.Expanded) MaterialTheme.colorScheme.surfaceContainerLow else MaterialTheme.colorScheme.surfaceContainer

private fun currentMillis(): Long = kotlin.time.Clock.System.now().toEpochMilliseconds()

/** The LazyColumn index of the row [rowKey] (the list's items: per group a heading and its rows; the archived label). */
private fun lazyIndexOf(groups: List<InboxGroup>, archivedGroups: List<InboxGroup>, rowKey: String): Int {
    var index = 0
    for (group in groups) {
        index++
        for (row in group.rows) {
            if (row.key == rowKey) return index
            index++
        }
    }
    if (archivedGroups.isNotEmpty()) index++
    for (group in archivedGroups) {
        index++
        for (row in group.rows) {
            if (row.key == rowKey) return index
            index++
        }
    }
    return -1
}

// -------------------------------------------------------------------------------------------------------------------
// Header.

@Composable
private fun PanelHeader(controller: InboxController, actions: @Composable () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier.fillMaxWidth().heightIn(min = InboxMetrics.HeaderMinHeight).padding(start = 24.dp, end = 8.dp, top = 12.dp),
    ) {
        Text(
            text = if (controller.archivedView) "Archive" else "Inbox",
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            modifier = Modifier.weight(1f).semantics { heading() },
        )
        actions()
        InboxIconButton(MaterialSymbols.Close, "Close inbox", tooltip = "Close", onClick = controller::close)
    }
}

@Composable
private fun ExpandedHeader(controller: InboxController, actions: @Composable () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier.fillMaxWidth().padding(top = 24.dp, bottom = 16.dp),
    ) {
        Text(
            text = if (controller.archivedView) "Archive" else "Inbox",
            style = io.hiki.app.editor.pageTitleTextStyle(),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            modifier = Modifier.weight(1f).semantics { heading() },
        )
        actions()
    }
}

@Composable
private fun PhoneHeader(controller: InboxController, onBack: () -> Unit, actions: @Composable () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().height(64.dp).padding(horizontal = 4.dp),
    ) {
        InboxIconButton(ShareSymbols.ArrowBack, "Back", tooltip = null, onClick = onBack, iconSize = 24.dp, buttonSize = 48.dp)
        Text(
            text = if (controller.archivedView) "Archive" else "Inbox",
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            modifier = Modifier.weight(1f).padding(start = 4.dp).semantics { heading() },
        )
        actions()
    }
}

/** Mark all as read · ⋯ · Expand / Collapse (not on phones). */
@Composable
private fun HeaderActions(controller: InboxController, presentation: InboxPresentation, visible: List<InboxItem>) {
    val canMarkAll = !controller.archivedView && visible.any { it.unread }
    InboxIconButton(InboxSymbols.DoneAll, "Mark all as read", tooltip = "Mark all as read", enabled = canMarkAll, onClick = { controller.markAllRead(visible) })
    var menuOpen by remember { mutableStateOf(false) }
    Box {
        InboxIconButton(ShareSymbols.MoreVert, "More", tooltip = "More", onClick = { menuOpen = true })
        HikiMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }, placement = HikiMenuPlacement.BelowWithGap) {
            group {
                item(
                    text = if (controller.archivedView) "Back to inbox" else "Archived",
                    leadingIcon = { MenuIcon(MaterialSymbols.Archive) },
                    onClick = {
                        menuOpen = false
                        controller.showArchived(!controller.archivedView)
                    },
                )
                if (!controller.archivedView) {
                    item(
                        text = "Archive all read",
                        leadingIcon = { MenuIcon(InboxSymbols.Unarchive) },
                        enabled = visible.any { !it.unread },
                        onClick = {
                            menuOpen = false
                            controller.archiveAllRead(visible)
                        },
                    )
                }
            }
        }
    }
    when (presentation) {
        InboxPresentation.Docked, InboxPresentation.Floating ->
            InboxIconButton(DatabaseSymbols.OpenInFull, "Expand inbox", tooltip = "Expand to full width", onClick = controller::expand)
        InboxPresentation.Expanded ->
            InboxIconButton(InboxSymbols.CloseFullscreen, "Collapse inbox", tooltip = "Collapse to the panel (Esc)", onClick = controller::collapse)
        InboxPresentation.Phone -> Unit
    }
}

@Composable
private fun MenuIcon(icon: ImageVector) {
    Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp))
}

/** A standard M3 icon button (40 dp, 24 dp icon, `onSurfaceVariant`) with a plain tooltip. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun InboxIconButton(
    icon: ImageVector,
    contentDescription: String,
    tooltip: String?,
    onClick: () -> Unit,
    enabled: Boolean = true,
    iconSize: Dp = 24.dp,
    buttonSize: Dp = 40.dp,
    modifier: Modifier = Modifier,
) {
    val button: @Composable () -> Unit = {
        IconButton(
            onClick = onClick,
            enabled = enabled,
            colors = IconButtonDefaults.iconButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant),
            modifier = modifier.size(buttonSize),
        ) {
            Icon(icon, contentDescription = contentDescription, modifier = Modifier.size(iconSize))
        }
    }
    if (tooltip == null) {
        button()
    } else {
        TooltipBox(
            positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
            tooltip = { PlainTooltip { Text(tooltip) } },
            state = rememberTooltipState(),
        ) { button() }
    }
}

@Composable
private fun ArchivedBar(controller: InboxController, modifier: Modifier) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = modifier.fillMaxWidth().padding(bottom = 4.dp)) {
        InboxIconButton(ShareSymbols.ArrowBack, "Back to inbox", tooltip = "Back to inbox", onClick = { controller.showArchived(false) })
        Text("Archived", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

// -------------------------------------------------------------------------------------------------------------------
// Search.

/**
 * The search field (ui-inbox.md "Search"): M3 search-bar look scaled to the panel, 48 dp, full corners,
 * `surfaceContainerHighest`, always solid (no outline or ring on focus; the `primary` caret shows focus); words, `@`
 * and `in:` chips with the suggestion menu; Backspace in an empty field removes the last chip; ↓ moves to the list.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun InboxSearchField(controller: InboxController, items: List<InboxItem>, onMoveToList: () -> Unit, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val token = controller.suggestionToken
    val people by produceState<List<InboxPerson>>(emptyList(), token?.kind, token?.needle) {
        value = if (token?.kind == InboxChipKind.Person) runCatching { controller.repository.people(token.needle) }.getOrDefault(emptyList()) else emptyList()
    }
    val takenPeople = controller.chips.filter { it.kind == InboxChipKind.Person }.map { it.id }.toSet()
    val takenPages = controller.chips.filter { it.kind == InboxChipKind.Page }.map { it.id }.toSet()
    val suggestions: List<InboxChip> = when (token?.kind) {
        InboxChipKind.Person -> inboxPeopleSuggestions(token.needle, items, people, takenPeople).map { person ->
            InboxChip(InboxChipKind.Person, person.userId, person.name, person.avatarUrl, person.isAgent, detail = person.ownerName?.takeIf { person.isAgent }?.let { "$it’s agent" })
        }
        InboxChipKind.Page -> inboxPageSuggestions(token.needle, items, takenPages).map { page ->
            InboxChip(InboxChipKind.Page, page.pageId, page.title, pageIcon = page.icon, detail = page.workspaceName.takeIf { page.workspaceId != controller.currentWorkspaceId })
        }
        null -> emptyList()
    }
    val placeholder = when {
        controller.chips.isNotEmpty() -> ""
        controller.archivedView -> "Search the archive"
        else -> "Search · @person · in:page"
    }
    fun pick(index: Int) {
        suggestions.getOrNull(index)?.let(controller::addChip)
    }
    Box(modifier) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = InboxMetrics.SearchHeight)
                .clip(CircleShape)
                .background(colors.surfaceContainerHighest)
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                    runCatching { controller.searchFocusRequester.requestFocus() }
                }
                .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
        ) {
            Icon(MaterialSymbols.Search, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(24.dp))
            Spacer(Modifier.width(8.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
                itemVerticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f),
            ) {
                controller.chips.forEach { chip -> SearchInputChip(chip, onRemove = { controller.removeChip(chip) }) }
                Box(Modifier.widthIn(min = 120.dp).weight(1f).height(40.dp), contentAlignment = Alignment.CenterStart) {
                    if (controller.searchField.text.isEmpty() && placeholder.isNotEmpty()) {
                        Text(placeholder, style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    BasicTextField(
                        value = controller.searchField,
                        onValueChange = controller::onSearchChange,
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
                        cursorBrush = SolidColor(colors.primary),
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(controller.searchFocusRequester)
                            .testTag(InboxTestTags.SEARCH)
                            .semantics { contentDescription = "Search notifications" }
                            .onPreviewKeyEvent { event ->
                                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                val open = controller.suggestionsOpen && suggestions.isNotEmpty()
                                when (event.key) {
                                    Key.DirectionDown -> if (open) {
                                        controller.suggestionHighlight = (controller.suggestionHighlight + 1).coerceAtMost(suggestions.lastIndex)
                                        true
                                    } else {
                                        onMoveToList()
                                        true
                                    }
                                    Key.DirectionUp -> if (open) {
                                        controller.suggestionHighlight = (controller.suggestionHighlight - 1).coerceAtLeast(0)
                                        true
                                    } else {
                                        false
                                    }
                                    Key.Enter, Key.NumPadEnter, Key.Tab -> if (open) {
                                        pick(controller.suggestionHighlight)
                                        true
                                    } else {
                                        event.key != Key.Tab
                                    }
                                    Key.Backspace -> controller.removeLastChip()
                                    Key.Escape -> controller.escape()
                                    else -> false
                                }
                            },
                    )
                }
            }
            if (controller.isSearching) {
                InboxIconButton(MaterialSymbols.Close, "Clear search", tooltip = "Clear search", onClick = controller::clearSearch, buttonSize = 40.dp)
            }
        }
        if (controller.suggestionsOpen && token != null) {
            SuggestionMenu(controller, token.kind, suggestions, onPick = ::pick)
        }
    }
}

/** The `@` / `in:` suggestions: the vertical menu below the field, not taking focus (the field keeps it). */
@Composable
private fun SuggestionMenu(controller: InboxController, kind: InboxChipKind, suggestions: List<InboxChip>, onPick: (Int) -> Unit) {
    val positionProvider = remember { BelowFieldPositionProvider() }
    Popup(popupPositionProvider = positionProvider, properties = PopupProperties(focusable = false)) {
        HikiMenuContent(modifier = Modifier.testTag(InboxTestTags.SUGGESTIONS), arrowKeysMoveFocus = false, width = 280.dp) {
            group {
                if (suggestions.isEmpty()) {
                    item(
                        text = if (kind == InboxChipKind.Person) "No people match" else "No pages match",
                        leadingIcon = { MenuIcon(ShareSymbols.SearchOff) },
                        enabled = false,
                        onClick = {},
                    )
                }
                suggestions.forEachIndexed { index, chip -> suggestionItem(chip, controller.suggestionHighlight == index) { onPick(index) } }
            }
        }
    }
}

private fun HikiMenuGroupScope.suggestionItem(chip: InboxChip, highlighted: Boolean, onClick: () -> Unit) {
    item(
        text = chip.label,
        highlighted = highlighted,
        trailingText = chip.detail,
        leadingIcon = { ChipLeading(chip, size = 24.dp) },
        onClick = onClick,
    )
}

/** Opens 4 dp below the anchor, start-aligned (above when it does not fit). */
private class BelowFieldPositionProvider : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: androidx.compose.ui.unit.IntRect,
        windowSize: androidx.compose.ui.unit.IntSize,
        layoutDirection: androidx.compose.ui.unit.LayoutDirection,
        popupContentSize: androidx.compose.ui.unit.IntSize,
    ): IntOffset {
        val gap = 8
        val below = anchorBounds.bottom + gap
        val y = if (below + popupContentSize.height <= windowSize.height) below else (anchorBounds.top - gap - popupContentSize.height).coerceAtLeast(0)
        val x = anchorBounds.left.coerceAtMost((windowSize.width - popupContentSize.width).coerceAtLeast(0))
        return IntOffset(x, y)
    }
}

@Composable
private fun ChipLeading(chip: InboxChip, size: Dp) {
    when (chip.kind) {
        InboxChipKind.Person -> ActorAvatar(chip.label, chip.isAgent, size)
        InboxChipKind.Page -> Icon(PageIcons.forKey(chip.pageIcon, filled = false), contentDescription = null, modifier = Modifier.size(if (size > 20.dp) 20.dp else 18.dp))
    }
}

/** An input chip in the field: avatar or page icon, "@Anna Novak" / "in: Budget 2027", and ✕. */
@Composable
private fun SearchInputChip(chip: InboxChip, onRemove: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val label = if (chip.kind == InboxChipKind.Person) "@${chip.label}" else "in: ${chip.label}"
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier
            .height(InboxMetrics.ChipHeight)
            .clip(RoundedCornerShape(8.dp))
            .background(colors.surfaceContainerLow)
            .border(1.dp, colors.outlineVariant, RoundedCornerShape(8.dp))
            .padding(horizontal = 4.dp)
            .semantics(mergeDescendants = true) { contentDescription = label },
    ) {
        Box(Modifier.padding(start = if (chip.kind == InboxChipKind.Page) 4.dp else 0.dp)) { ChipLeading(chip, size = 24.dp) }
        Text(label, style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant, maxLines = 1)
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(24.dp)
                .clip(CircleShape)
                .clickable(role = Role.Button, onClickLabel = "Remove", onClick = onRemove)
                .semantics { contentDescription = "Remove $label" },
        ) {
            Icon(MaterialSymbols.Close, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(18.dp))
        }
    }
}

// -------------------------------------------------------------------------------------------------------------------
// Filters.

/**
 * M3 filter chips (ui-inbox.md "Filters"): the scope chip with a menu, Unread (count as trailing text) and Mentions as
 * independent toggles. The Unread chip is hidden in the Archived view.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun InboxFilterChips(controller: InboxController, scopedUnread: Int, modifier: Modifier) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp), modifier = modifier.fillMaxWidth()) {
        var scopeMenuOpen by remember { mutableStateOf(false) }
        val workspaceName = controller.currentWorkspaceName ?: "This workspace"
        Box {
            InboxFilterChip(
                selected = controller.thisWorkspaceOnly,
                label = if (controller.thisWorkspaceOnly) workspaceName else "All workspaces",
                onClick = { scopeMenuOpen = true },
                trailingIcon = DatabaseSymbols.ArrowDropDown,
            )
            HikiMenu(expanded = scopeMenuOpen, onDismissRequest = { scopeMenuOpen = false }, placement = HikiMenuPlacement.BelowWithGap) {
                group {
                    item(
                        text = "All workspaces",
                        selected = !controller.thisWorkspaceOnly,
                        leadingIcon = { MenuIcon(if (controller.thisWorkspaceOnly) ShareSymbols.RadioUnchecked else ShareSymbols.RadioChecked) },
                        onClick = {
                            controller.thisWorkspaceOnly = false
                            scopeMenuOpen = false
                        },
                    )
                    item(
                        text = "This workspace · $workspaceName",
                        selected = controller.thisWorkspaceOnly,
                        enabled = controller.currentWorkspaceId != null,
                        leadingIcon = { MenuIcon(if (controller.thisWorkspaceOnly) ShareSymbols.RadioChecked else ShareSymbols.RadioUnchecked) },
                        onClick = {
                            controller.thisWorkspaceOnly = true
                            scopeMenuOpen = false
                        },
                    )
                }
            }
        }
        if (!controller.archivedView) {
            InboxFilterChip(
                selected = controller.unreadOnly,
                label = "Unread",
                trailingText = scopedUnread.takeIf { it > 0 }?.let { if (it > 99) "99+" else it.toString() },
                onClick = { controller.unreadOnly = !controller.unreadOnly },
            )
        }
        InboxFilterChip(selected = controller.mentionsOnly, label = "Mentions", onClick = { controller.mentionsOnly = !controller.mentionsOnly })
        // docs/scheduler.md Q3: Reminders (only with a Hiki server's reminders).
        if (io.hiki.app.reminders.LocalReminders.current != null) {
            InboxFilterChip(selected = controller.remindersOnly, label = "Reminders", onClick = { controller.remindersOnly = !controller.remindersOnly })
        }
    }
}

/** An M3 filter chip (32 dp, 8 dp corners; selected: `secondaryContainer` with a leading `check`). */
@Composable
private fun InboxFilterChip(selected: Boolean, label: String, onClick: () -> Unit, trailingText: String? = null, trailingIcon: ImageVector? = null) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = {
            Text(label, maxLines = 1)
            if (trailingText != null) {
                Spacer(Modifier.width(8.dp))
                Text(trailingText, maxLines = 1, modifier = Modifier.semantics { contentDescription = "$trailingText unread" })
            }
        },
        leadingIcon = if (selected) {
            { Icon(SearchSymbols.Check, contentDescription = null, modifier = Modifier.size(FilterChipDefaults.IconSize)) }
        } else {
            null
        },
        trailingIcon = trailingIcon?.let { icon -> { Icon(icon, contentDescription = null, modifier = Modifier.size(FilterChipDefaults.IconSize)) } },
        modifier = Modifier.height(InboxMetrics.ChipHeight),
    )
}

// -------------------------------------------------------------------------------------------------------------------
// List.

@Composable
private fun InboxList(
    controller: InboxController,
    groups: List<InboxGroup>,
    archivedGroups: List<InboxGroup>,
    searching: Boolean,
    capped: Boolean,
    query: InboxQuery,
    now: Long,
    tile: Color,
    listState: LazyListState,
    rowFocus: HashMap<String, FocusRequester>,
    contentPadding: PaddingValues,
    closeAfterOpen: Boolean,
    onMove: (InboxRow, Int) -> Unit,
    onArchiveFromKeyboard: (InboxRow) -> Unit,
    modifier: Modifier,
) {
    var olderItems by remember(query) { mutableStateOf<List<InboxItem>>(emptyList()) }
    var olderCursor by remember(query) { mutableStateOf<String?>(null) }
    var olderDone by remember(query) { mutableStateOf(false) }
    val coroutineScope = rememberCoroutineScope()
    val olderGroups = remember(olderItems) { InboxList.group(olderItems) }
    val upcoming = upcomingReminders(controller)
    val doneList = doneReminders(controller)
    LazyColumn(state = listState, contentPadding = contentPadding, modifier = modifier.testTag(InboxTestTags.LIST)) {
        fun groupItems(list: List<InboxGroup>, first: Boolean) {
            list.forEachIndexed { groupIndex, group ->
                item(key = "head:${group.key}:${if (first) "a" else "b"}") {
                    GroupHeading(group, controller, closeAfterOpen, Modifier.padding(top = if (groupIndex == 0 && first) 4.dp else 12.dp))
                }
                group.rows.forEachIndexed { rowIndex, row ->
                    item(key = "row:${row.key}") {
                        val focusRequester = remember(row.key) { FocusRequester() }
                        rowFocus[row.key] = focusRequester
                        InboxRowView(
                            row = row,
                            controller = controller,
                            now = now,
                            tile = tile,
                            isFirst = rowIndex == 0,
                            isLast = rowIndex == group.rows.lastIndex,
                            showCurrentWorkspace = true,
                            focusRequester = focusRequester,
                            closeAfterOpen = closeAfterOpen,
                            onMove = { step -> onMove(row, step) },
                            onArchiveFromKeyboard = { onArchiveFromKeyboard(row) },
                            modifier = Modifier.padding(top = if (rowIndex == 0) 0.dp else InboxMetrics.RowGap),
                        )
                    }
                }
            }
        }
        // docs/scheduler.md Q3 (A): the Reminders filter lists the upcoming ones (from the reminders list) above the fired.
        if (query.reminders && !query.archived) {
            if (upcoming.isNotEmpty()) {
                item(key = "upcoming-label") { SectionLabel("Upcoming · ${upcoming.size}", Modifier.padding(top = 4.dp)) }
                upcoming.forEachIndexed { index, reminder ->
                    item(key = "upcoming:${reminder.id}") {
                        io.hiki.app.reminders.UpcomingReminderRow(
                            reminder, tile, isFirst = index == 0, isLast = index == upcoming.lastIndex,
                            onOpen = { controller.openReminder(reminder, closeAfterOpen) },
                            modifier = Modifier.padding(top = if (index == 0) 0.dp else InboxMetrics.RowGap),
                        )
                    }
                }
                if (groups.isNotEmpty()) item(key = "fired-label") { SectionLabel("Fired · not done") }
            }
        }
        if (groups.isNotEmpty()) {
            groupItems(groups, first = true)
        } else if (searching) {
            item(key = "no-matches") { SectionLabel("No matches in the inbox", Modifier.padding(top = 8.dp)) }
        }
        // Review round 1: the Reminders filter is the place for all of the user's reminders: Upcoming, Fired, Done.
        if (query.reminders && !query.archived && doneList.isNotEmpty()) {
            item(key = "done-label") { SectionLabel("Done · ${doneList.size}") }
            doneList.forEachIndexed { index, reminder ->
                item(key = "done:${reminder.id}") {
                    io.hiki.app.reminders.UpcomingReminderRow(
                        reminder, tile, isFirst = index == 0, isLast = index == doneList.lastIndex,
                        onOpen = { controller.openReminder(reminder, closeAfterOpen) },
                        modifier = Modifier.padding(top = if (index == 0) 0.dp else InboxMetrics.RowGap),
                    )
                }
            }
        }
        if (archivedGroups.isNotEmpty()) {
            item(key = "archived-label") { SectionLabel("Archived · ${archivedGroups.sumOf { group -> group.rows.sumOf { it.items.size } }}") }
            groupItems(archivedGroups, first = false)
        }
        if (searching && capped) {
            if (olderGroups.isNotEmpty()) {
                item(key = "older-label") { SectionLabel("Older on the server") }
                olderGroups.forEach { group ->
                    item(key = "older-head:${group.key}") { GroupHeading(group, controller, closeAfterOpen, Modifier.padding(top = 12.dp)) }
                    group.rows.forEachIndexed { rowIndex, row ->
                        item(key = "older-row:${row.key}") {
                            InboxRowView(
                                row, controller, now, tile, isFirst = rowIndex == 0, isLast = rowIndex == group.rows.lastIndex, showCurrentWorkspace = true,
                                focusRequester = remember { FocusRequester() }, closeAfterOpen = closeAfterOpen, onMove = {}, onArchiveFromKeyboard = {},
                                modifier = Modifier.padding(top = if (rowIndex == 0) 0.dp else InboxMetrics.RowGap),
                            )
                        }
                    }
                }
            }
            if (!olderDone) {
                item(key = "search-older") {
                    TextButton(
                        onClick = {
                            coroutineScope.launch {
                                when (val page = controller.repository.queryServer(query, olderCursor)) {
                                    is InboxQueryResult.Page -> {
                                        olderItems = olderItems + page.items
                                        olderCursor = page.nextCursor
                                        olderDone = page.nextCursor == null
                                    }
                                    InboxQueryResult.Offline -> controller.snackbars?.post("You’re offline. Searching older notifications needs a connection.", null)
                                }
                            }
                        },
                        modifier = Modifier.padding(top = 8.dp),
                    ) { Text("Search older on the server") }
                }
            }
        }
    }
}

@Composable
private fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 16.dp, bottom = 4.dp),
    )
}

/** Page icon + title (titleSmall) + the workspace (labelMedium) when it isn't the current one; opens the page. */
@Composable
private fun GroupHeading(group: InboxGroup, controller: InboxController, closeAfterOpen: Boolean, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val clickable = group.kind == InboxGroupKind.Page
    val title = when (group.kind) {
        InboxGroupKind.Page -> group.pageTitle ?: "Untitled"
        InboxGroupKind.Files -> "Files"
        InboxGroupKind.Account -> "Account"
        InboxGroupKind.Invitations -> "Invitations"
    }
    val icon = when (group.kind) {
        InboxGroupKind.Page -> PageIcons.forKey(group.pageIcon, filled = false)
        InboxGroupKind.Files -> io.hiki.app.icons.FileSymbols.FolderOpen
        InboxGroupKind.Account -> ShareSymbols.Person
        InboxGroupKind.Invitations -> DatabaseSymbols.Workspaces
    }
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 40.dp)
            .clip(CircleShape)
            .then(
                if (clickable) {
                    Modifier
                        .background(colors.onSurface.copy(alpha = if (hovered) 0.08f else 0f))
                        .hoverable(interaction)
                        .clickable(role = Role.Button, onClickLabel = "Open $title") { controller.openGroupPage(group, closeAfterOpen) }
                } else {
                    Modifier
                },
            )
            .testTag(InboxTestTags.GROUP_HEADING)
            .padding(start = 12.dp, end = 4.dp),
    ) {
        Icon(icon, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
        Text(title, style = MaterialTheme.typography.titleSmall, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
        val workspaceName = group.workspaceName
        if (group.kind == InboxGroupKind.Page && workspaceName != null && group.workspaceId != controller.currentWorkspaceId) {
            Text(workspaceName, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant, maxLines = 1)
        }
    }
}

/** The row menu's items (⋯, right-click, long-press): Mark as read/unread (U) · Archive (E) | Mute this thread · Unfollow. */
private fun rowMenu(scope: io.hiki.app.ui.menu.HikiMenuScope, row: InboxRow, controller: InboxController, close: () -> Unit) {
    scope.group {
        item(
            text = if (row.unread) "Mark as read" else "Mark as unread",
            trailingText = "U",
            leadingIcon = { MenuIcon(if (row.unread) InboxSymbols.MarkEmailRead else InboxSymbols.MarkEmailUnread) },
            onClick = {
                close()
                controller.toggleRead(row)
            },
        )
        item(
            text = if (row.archived) "Move to inbox" else "Archive",
            trailingText = if (row.archived) null else "E",
            leadingIcon = { MenuIcon(if (row.archived) InboxSymbols.Unarchive else MaterialSymbols.Archive) },
            onClick = {
                close()
                controller.toggleArchived(row)
            },
        )
    }
    val pageTitle = row.lead.pageTitle
    if (row.threadId != null || pageTitle != null) {
        scope.group {
            if (row.threadId != null) {
                item(text = "Mute this thread", leadingIcon = { MenuIcon(InboxSymbols.NotificationsOff) }, onClick = {
                    close()
                    controller.muteThread(row)
                })
            }
            if (row.lead.pageId != null) {
                item(text = "Unfollow “${pageTitle ?: "Untitled"}”", leadingIcon = { MenuIcon(ShareSymbols.VisibilityOff) }, onClick = {
                    close()
                    controller.unfollowPage(row)
                })
            }
        }
    }
}

/**
 * One row of the segmented list (ui-inbox.md "List"): the whole row is the target (click/Enter/Space open it), the
 * hover/focus toolbar (Archive, ⋯), right-click and long-press open the row menu, ↑/↓/E/U from the keyboard.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun InboxRowView(
    row: InboxRow,
    controller: InboxController,
    now: Long,
    tile: Color,
    isFirst: Boolean,
    isLast: Boolean,
    showCurrentWorkspace: Boolean,
    focusRequester: FocusRequester,
    closeAfterOpen: Boolean,
    onMove: (Int) -> Unit,
    onArchiveFromKeyboard: () -> Unit,
    modifier: Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    var focused by remember { mutableStateOf(false) }
    var menuOffset by remember { mutableStateOf<IntOffset?>(null) }
    var toolbarMenuOpen by remember { mutableStateOf(false) }
    val keyboardFocus = focused && io.hiki.app.ui.LocalInputModality.current.keyboard
    val stateLayer by animateFloatAsState(
        targetValue = when {
            keyboardFocus || controller.focusedRowKey == row.key && focused -> 0.10f
            hovered -> 0.08f
            else -> 0f
        },
        animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
    )
    val top = if (isFirst) InboxMetrics.RowOuterCorner else InboxMetrics.RowInnerCorner
    val bottom = if (isLast) InboxMetrics.RowOuterCorner else InboxMetrics.RowInnerCorner
    val shape = RoundedCornerShape(topStart = top, topEnd = top, bottomStart = bottom, bottomEnd = bottom)
    val unread = row.unread
    val background = if (unread) colors.primary.copy(alpha = 0.08f).compositeOver(tile) else tile
    val what = InboxText.what(row)
    val sentence = InboxText.plain(what)
    val time = InboxText.time(row.at, now)
    val showToolbar = hovered || focused || toolbarMenuOpen
    val quote = InboxText.quote(row)
    val earlier = InboxText.earlier(row)
    val invited = row.lead.kind == io.hiki.core.notifications.NotificationKind.Invited
    val excerpts = InboxText.excerpts(row)
    // Nothing under the first line: the text is centred on the avatar (ui-inbox.md "Row").
    val oneLine = quote == null && earlier == null && !invited && excerpts.isEmpty() && !row.lead.kind.isCheck
    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(background)
            .drawBehind { drawRect(colors.onSurface.copy(alpha = stateLayer)) }
            .then(if (keyboardFocus) Modifier.border(2.dp, colors.secondary, shape) else Modifier)
            .hoverable(interaction)
            .focusRequester(focusRequester)
            .onFocusChanged { focusState ->
                focused = focusState.hasFocus
                if (focusState.isFocused) controller.focusedRowKey = row.key
            }
            .pointerInput(row.key) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        if (event.type == PointerEventType.Press && event.buttons.isSecondaryPressed) {
                            val position = event.changes.first().position
                            event.changes.forEach { it.consume() }
                            menuOffset = IntOffset(position.x.toInt(), position.y.toInt())
                        }
                    }
                }
            }
            .onKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                when (event.key) {
                    Key.DirectionDown -> {
                        onMove(1)
                        true
                    }
                    Key.DirectionUp -> {
                        onMove(-1)
                        true
                    }
                    Key.E -> {
                        onArchiveFromKeyboard()
                        true
                    }
                    Key.U -> {
                        controller.toggleRead(row)
                        true
                    }
                    Key.Spacebar -> {
                        controller.openRow(row, closeAfterOpen)
                        true
                    }
                    else -> false
                }
            }
            .combinedClickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
                onClickLabel = "Open",
                onLongClickLabel = "More options",
                onLongClick = { menuOffset = IntOffset(0, 0) },
                onClick = { controller.openRow(row, closeAfterOpen) },
            )
            .semantics(mergeDescendants = true) {
                contentDescription = (if (unread) "Unread. " else "") + "$sentence, $time"
                stateDescription = if (unread) "Unread" else "Read"
                customActions = listOf(
                    CustomAccessibilityAction(if (unread) "Mark as read" else "Mark as unread") { controller.toggleRead(row); true },
                    CustomAccessibilityAction(if (row.archived) "Move to inbox" else "Archive") { controller.toggleArchived(row); true },
                    CustomAccessibilityAction("More options") { menuOffset = IntOffset(0, 0); true },
                )
            }
            .testTag(InboxTestTags.ROW),
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = if (oneLine) Alignment.CenterVertically else Alignment.Top,
            // A reminder row (review round 1) has the M3 list item's 16 dp at the end too: its time and its actions.
            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = if (row.lead.kind == io.hiki.core.notifications.NotificationKind.Reminder) 16.dp else 8.dp, top = 12.dp, bottom = 12.dp),
        ) {
            RowAvatar(row, tile = background, unread = unread, topInset = if (oneLine) 0.dp else 2.dp)
            Column(Modifier.weight(1f).testTag(InboxTestTags.ROW_TEXT)) {
                Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = whatText(what, unread),
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = time,
                        style = MaterialTheme.typography.labelSmall,
                        color = when {
                            row.unreadMention -> colors.error
                            unread -> colors.primary
                            else -> colors.onSurfaceVariant
                        },
                        maxLines = 1,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
                quote?.let { QuoteLine(it) }
                earlier?.let {
                    Text(it, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
                }
                if (invited) {
                    Text("You aren’t a member yet.", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
                }
                excerpts.forEachIndexed { index, (author, excerpt) ->
                    Text(
                        text = excerptText(author, excerpt, controller.currentUserName) { linked ->
                            row.lead.workspaceId?.let { workspaceId -> controller.openLinkedPage(workspaceId, linked.value, closeAfterOpen) }
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurface,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = if (index == 0) 4.dp else 2.dp),
                    )
                }
                // docs/scheduler.md §2.5: Snooze ▾ · Done on a fired reminder; done (archived), Mark as not done (review round 1).
                if (row.lead.kind == io.hiki.core.notifications.NotificationKind.Reminder) {
                    io.hiki.app.reminders.ReminderRowActions(row.lead.sourceKey, Modifier.padding(top = 8.dp))
                }
                // docs/scheduler.md §4.3: a check's facts and its actions (Revoke · Keep, Expire in 30 days · Keep, …).
                if (row.lead.kind.isCheck) {
                    InboxText.checkDetail(row.lead)?.let { detail ->
                        Text(detail, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
                    }
                    if (!row.archived) io.hiki.app.reminders.CheckRowActions(row.lead, controller.snackbars, Modifier.padding(top = 8.dp))
                }
            }
        }
        if (showToolbar) {
            RowToolbar(
                row = row,
                controller = controller,
                menuOpen = toolbarMenuOpen,
                onMenuOpenChange = { toolbarMenuOpen = it },
                modifier = Modifier.align(Alignment.TopEnd).padding(top = 6.dp, end = 8.dp),
            )
        }
        Box(Modifier.align(Alignment.TopStart)) {
            HikiMenu(expanded = menuOffset != null, onDismissRequest = { menuOffset = null }, offset = menuOffset) {
                rowMenu(this, row, controller) { menuOffset = null }
            }
        }
    }
}

/** Archive (or Move to inbox) and ⋯ at the row's top end: `surfaceContainerHigh`, elevation 2. */
@Composable
private fun RowToolbar(row: InboxRow, controller: InboxController, menuOpen: Boolean, onMenuOpenChange: (Boolean) -> Unit, modifier: Modifier) {
    val shape = RoundedCornerShape(18.dp)
    Row(
        modifier = modifier
            .shadow(2.dp, shape)
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .padding(2.dp)
            .testTag(InboxTestTags.ROW_TOOLBAR),
    ) {
        val archiveLabel = if (row.archived) "Move to inbox" else "Archive"
        InboxIconButton(
            if (row.archived) InboxSymbols.Unarchive else MaterialSymbols.Archive,
            archiveLabel,
            tooltip = archiveLabel,
            onClick = { controller.toggleArchived(row) },
            iconSize = 20.dp,
            buttonSize = InboxMetrics.ToolbarButton,
        )
        Box {
            InboxIconButton(ShareSymbols.MoreVert, "More", tooltip = "More", onClick = { onMenuOpenChange(true) }, iconSize = 20.dp, buttonSize = InboxMetrics.ToolbarButton)
            HikiMenu(expanded = menuOpen, onDismissRequest = { onMenuOpenChange(false) }, placement = HikiMenuPlacement.BelowWithGap) {
                rowMenu(this, row, controller) { onMenuOpenChange(false) }
            }
        }
    }
}

/** The commented text: bodySmall, a 3 dp `tertiary` bar, one line. */
@Composable
private fun QuoteLine(quote: String) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.padding(top = 6.dp).height(androidx.compose.foundation.layout.IntrinsicSize.Min)) {
        Box(Modifier.width(3.dp).fillMaxSize().background(colors.tertiary))
        Text(
            text = quote,
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = 10.dp),
        )
    }
}

/** The first line: names bold (SemiBold while unread, Medium once read) in `onSurface`, the rest `onSurfaceVariant`. */
@Composable
private fun whatText(parts: List<InboxTextPart>, unread: Boolean): AnnotatedString {
    val strong = SpanStyle(fontWeight = if (unread) FontWeight.SemiBold else FontWeight.Medium, color = MaterialTheme.colorScheme.onSurface)
    val late = SpanStyle(color = MaterialTheme.colorScheme.error)
    return buildAnnotatedString {
        parts.forEach { part ->
            when {
                part.strong -> withStyle(strong) { append(part.text) }
                part.late -> withStyle(late) { append(part.text) }
                else -> append(part.text)
            }
        }
    }
}

/** A person mentioned as "@First Last" (or "@Name"). */
private val MentionPattern = Regex("@[\\p{Lu}][\\p{L}'’-]*(?: [\\p{Lu}][\\p{L}'’-]*)?")

/** The excerpt: "Ben: …" in a thread; mentions as the mention chip (`primary`, the user's own on a light tint). */
@Composable
private fun excerptText(author: String?, excerpt: String, currentUserName: String?, onOpenPage: (io.hiki.core.model.PageId) -> Unit): AnnotatedString {
    val colors = MaterialTheme.colorScheme
    val mention = SpanStyle(color = colors.primary, fontWeight = FontWeight.Medium)
    val mine = mention.copy(background = colors.primary.copy(alpha = 0.12f))
    return buildAnnotatedString {
        if (author != null) {
            withStyle(SpanStyle(fontWeight = FontWeight.Medium)) { append("$author:") }
            append(' ')
        }
        fun appendMentions(text: String) {
            var position = 0
            for (match in MentionPattern.findAll(text)) {
                append(text.substring(position, match.range.first))
                val name = match.value.removePrefix("@")
                val isMe = currentUserName != null && (currentUserName == name || currentUserName.substringBefore(' ') == name)
                withStyle(if (isMe) mine else mention) { append(match.value) }
                position = match.range.last + 1
            }
            append(text.substring(position))
        }
        // Page links come titled for this reader by the server (CommentLinks.forViewer): no text means no access.
        var position = 0
        for (link in io.hiki.core.comments.CommentLinks.pageLinksIn(excerpt)) {
            appendMentions(excerpt.substring(position, link.start))
            if (link.label.isEmpty()) {
                withStyle(SpanStyle(color = colors.onSurfaceVariant)) { append(io.hiki.app.comments.CommentPageLinkSyntax.NO_ACCESS) }
            } else {
                val target = link.target
                pushLink(androidx.compose.ui.text.LinkAnnotation.Clickable("page:${target.value}", androidx.compose.ui.text.TextLinkStyles(SpanStyle(color = colors.primary))) { onOpenPage(target) })
                append(link.label)
                pop()
            }
            position = link.endExclusive
        }
        appendMentions(excerpt.substring(position))
    }
}

/**
 * Avatar 32 dp; two overlapping for several actors (the second 24 dp with a 2 dp ring in the tile colour). While
 * [unread], every leading avatar is `primary` with its initials or icon in `onPrimary` (it replaces the unread dot).
 * [topInset] lines it up with the first line of a multi-line row; a one-line row centres it (0 dp).
 */
@Composable
private fun RowAvatar(row: InboxRow, tile: Color, unread: Boolean, topInset: Dp) {
    val lead = row.lead
    val colors = MaterialTheme.colorScheme
    val unreadColors = if (unread) colors.primary to colors.onPrimary else null
    val modifier = Modifier.testTag(InboxTestTags.ROW_AVATAR)
    when {
        lead.kind == io.hiki.core.notifications.NotificationKind.NewSignIn || lead.kind == io.hiki.core.notifications.NotificationKind.ResetLinkCreated -> IconAvatar(InboxSymbols.Devices, unreadColors, topInset, modifier)
        // Nothing is wrong with the file: its type's icon, in the colours of every other avatar.
        lead.isFileCheck -> IconAvatar(FileType.of(lead.check?.subjectName.orEmpty()).icon, unreadColors, topInset, modifier)
        lead.kind.isCheck -> IconAvatar(
            when (lead.kind) {
                io.hiki.core.notifications.NotificationKind.GuestCheck -> InboxSymbols.Devices
                else -> io.hiki.app.icons.EditorSymbols.LinkOff
            },
            colors.errorContainer to colors.onErrorContainer, topInset, modifier,
        )
        // docs/scheduler.md §2.5: `alarm` in a `tertiaryContainer` disc.
        lead.kind == io.hiki.core.notifications.NotificationKind.Reminder ->
            IconAvatar(io.hiki.app.icons.ReminderSymbols.Alarm, colors.tertiaryContainer to colors.onTertiaryContainer, topInset, modifier)
        row.actors.size >= 2 -> Box(modifier.width(InboxMetrics.AvatarSize).height(InboxMetrics.AvatarSize + 8.dp + topInset)) {
            ActorAvatar(row.actors[0].name, row.actors[0].isAgent, InboxMetrics.AvatarSize, Modifier.padding(top = topInset), unreadColors)
            Box(
                Modifier
                    .offset(x = 12.dp, y = 12.dp + topInset)
                    .size(InboxMetrics.SecondAvatarSize + 4.dp)
                    .clip(if (row.actors[1].isAgent) RoundedCornerShape(8.dp) else CircleShape)
                    .background(tile)
                    .padding(2.dp),
            ) { ActorAvatar(row.actors[1].name, row.actors[1].isAgent, InboxMetrics.SecondAvatarSize, colorsOverride = unreadColors) }
        }
        lead.actor != null -> ActorAvatar(lead.actor.name, lead.actor.isAgent, InboxMetrics.AvatarSize, modifier.padding(top = topInset), unreadColors)
        else -> IconAvatar(ShareSymbols.Person, unreadColors, topInset, modifier)
    }
}

@Composable
private fun IconAvatar(icon: ImageVector, colorsOverride: Pair<Color, Color>?, topInset: Dp, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val (container, content) = colorsOverride ?: (colors.secondaryContainer to colors.onSecondaryContainer)
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier.padding(top = topInset).size(InboxMetrics.AvatarSize).clip(CircleShape).background(container),
    ) {
        Icon(icon, contentDescription = null, tint = content, modifier = Modifier.size(18.dp))
    }
}

/** A person's circle with initials, or an agent's rounded square with `smart_toy`. */
@Composable
internal fun ActorAvatar(name: String, isAgent: Boolean, size: Dp, modifier: Modifier = Modifier, colorsOverride: Pair<Color, Color>? = null) {
    if (isAgent) {
        val colors = MaterialTheme.colorScheme
        val (container, content) = colorsOverride ?: (colors.tertiaryContainer to colors.onTertiaryContainer)
        Box(
            contentAlignment = Alignment.Center,
            modifier = modifier.size(size).clip(RoundedCornerShape(if (size >= 32.dp) 8.dp else 6.dp)).background(container),
        ) {
            Icon(FontSymbols.SmartToy, contentDescription = null, tint = content, modifier = Modifier.size(if (size >= 32.dp) 18.dp else 14.dp))
        }
    } else {
        PersonAvatar(name, modifier = modifier, size = size, colorsOverride = colorsOverride)
    }
}

// -------------------------------------------------------------------------------------------------------------------
// Empty states and the invitation dialog.

@Composable
private fun InboxEmpty(empty: InboxEmptyState, controller: InboxController, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val (icon, title) = when (empty) {
        InboxEmptyState.NoMatches -> ShareSymbols.SearchOff to "No notifications match"
        InboxEmptyState.NoUnreadMentions -> InboxSymbols.AlternateEmail to "No unread mentions"
        InboxEmptyState.NothingArchived -> MaterialSymbols.Archive to "Nothing archived"
        InboxEmptyState.NoUnread -> InboxSymbols.DoneAll to "No unread notifications"
        InboxEmptyState.NoMentions -> InboxSymbols.AlternateEmail to "No mentions"
        InboxEmptyState.CaughtUp -> MaterialSymbols.Inbox to "You’re all caught up"
        InboxEmptyState.NoReminders -> io.hiki.app.icons.ReminderSymbols.Alarm to "No reminders"
    }
    val body = when (empty) {
        InboxEmptyState.NoMatches -> "Archived notifications were searched too."
        InboxEmptyState.NoUnreadMentions -> "Nobody is waiting for you."
        InboxEmptyState.NothingArchived -> "Archived notifications stay here for 90 days."
        InboxEmptyState.NoUnread -> "You’ve read everything."
        InboxEmptyState.NoMentions -> "When someone writes @${controller.currentUserName?.substringBefore(' ') ?: "you"} in a page or a comment, it shows up here."
        InboxEmptyState.CaughtUp -> "Mentions, replies to your comments, comments on pages you follow and pages shared with you show up here."
        InboxEmptyState.NoReminders -> "Type /remind in a page to set one. It shows up here, and in the Inbox when it’s due."
    }
    val action: Pair<String, () -> Unit>? = when (empty) {
        InboxEmptyState.NoMatches -> "Clear search" to controller::clearSearch
        InboxEmptyState.NoUnreadMentions -> "Clear filters" to controller::clearFilters
        InboxEmptyState.NoUnread -> "Show all" to controller::clearFilters
        else -> null
    }
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier.padding(horizontal = 24.dp, vertical = 64.dp).widthIn(max = 320.dp).testTag(InboxTestTags.EMPTY),
    ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.size(InboxMetrics.EmptyDisc).clip(CircleShape).background(colors.secondaryContainer)) {
            Icon(icon, contentDescription = null, tint = colors.onSecondaryContainer, modifier = Modifier.size(40.dp))
        }
        Spacer(Modifier.height(16.dp))
        Text(title, style = MaterialTheme.typography.titleMedium, color = colors.onSurface, textAlign = TextAlign.Center)
        Spacer(Modifier.height(4.dp))
        Text(body, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, textAlign = TextAlign.Center)
        if (action != null) {
            TextButton(onClick = action.second) { Text(action.first) }
        }
    }
}

/** "Join <workspace>?" (Not now / **Join**, FilledTonalButton). */
@Composable
private fun JoinWorkspaceDialog(invitation: InboxItem, controller: InboxController) {
    val workspace = invitation.workspaceName ?: "this workspace"
    AlertDialog(
        onDismissRequest = controller::dismissInvitation,
        title = { Text("Join $workspace?") },
        text = { Text("${invitation.actor?.name ?: "Someone"} invited you as a member. You’ll see its shared pages in your sidebar’s workspace switcher.") },
        confirmButton = { FilledTonalButton(onClick = controller::joinInvitation) { Text("Join") } },
        dismissButton = { TextButton(onClick = controller::dismissInvitation) { Text("Not now") } },
    )
}

/** The Inbox's frame beside the sidebar ([InboxPresentation.Docked] / [InboxPresentation.Floating]), 28 dp corners. */
@Composable
fun InboxPanelFrame(controller: InboxController, floating: Boolean, modifier: Modifier = Modifier) {
    val presentation = if (floating) InboxPresentation.Floating else InboxPresentation.Docked
    val shape = RoundedCornerShape(InboxMetrics.PanelCorner)
    io.hiki.app.theme.ContentPaneTheme {
        Surface(
            shape = shape,
            color = inboxBackground(presentation),
            shadowElevation = if (floating) 6.dp else 0.dp,
            tonalElevation = 0.dp,
            modifier = modifier.semantics { contentDescription = "Inbox" },
        ) {
            CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
                InboxContent(controller, presentation, Modifier.fillMaxSize())
            }
        }
    }
}

/** The reminders the Reminders filter lists as Done, latest due first (review round 1). */
@Composable
private fun doneReminders(controller: InboxController): List<io.hiki.core.reminders.ReminderItem> {
    val reminders = io.hiki.app.reminders.LocalReminders.current ?: return emptyList()
    val scope = controller.currentWorkspaceId.takeIf { controller.thisWorkspaceOnly }
    return reminders.items
        .filter { it.state == io.hiki.core.reminders.ReminderState.Done.wire }
        .filter { scope == null || it.workspaceId == scope }
        .sortedByDescending { it.dueAt }
}

/** The reminders the Reminders filter lists as Upcoming (pending or snoozed), soonest first. */
@Composable
private fun upcomingReminders(controller: InboxController): List<io.hiki.core.reminders.ReminderItem> {
    val reminders = io.hiki.app.reminders.LocalReminders.current ?: return emptyList()
    val scope = controller.currentWorkspaceId.takeIf { controller.thisWorkspaceOnly }
    return reminders.items
        .filter { it.state == io.hiki.core.reminders.ReminderState.Upcoming.wire || it.state == io.hiki.core.reminders.ReminderState.Snoozed.wire }
        .filter { scope == null || it.workspaceId == scope }
        .sortedBy { it.nextAt }
}
