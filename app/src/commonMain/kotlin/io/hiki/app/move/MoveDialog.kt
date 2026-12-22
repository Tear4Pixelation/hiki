package io.hiki.app.move

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import io.hiki.app.theme.appTitle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hiki.app.icons.DatabaseSymbols
import io.hiki.app.icons.FontSymbols
import io.hiki.app.icons.PageIcons
import io.hiki.app.icons.SearchSymbols
import io.hiki.app.icons.ShareSymbols
import io.hiki.app.identity.IdentityText
import io.hiki.app.identity.WorkspaceAvatar
import io.hiki.app.identity.WorkspaceAvatarSize
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.sharing.ConfirmButton
import io.hiki.app.sharing.DialogTextButton
import io.hiki.app.sharing.GroupOption
import io.hiki.app.sharing.ShareBanner
import io.hiki.app.sharing.ShareBannerTone
import io.hiki.app.sharing.ShareButtonGroup
import io.hiki.app.sharing.ShareEntryHost
import io.hiki.app.sharing.ShareSwitch
import io.hiki.app.sharing.ShareText
import io.hiki.app.sharing.ShareZoneEntryScope
import io.hiki.app.sharing.boldMarked
import io.hiki.app.sharing.shareRowEntry
import io.hiki.app.sharing.shareZoneEntry
import io.hiki.app.ui.menu.HikiMenu
import io.hiki.app.ui.menu.HikiMenuDefaults
import io.hiki.app.ui.menu.HikiMenuPlacement
import kotlinx.coroutines.launch

/*
 * The Move dialog (hiki/docs/move-across-workspaces.md §7, mockups/move-dialog.html; decisions 2026-11-24): today's
 * Move dialog (an M3 basic dialog on `surfaceContainerHigh`, 28 dp corners, 24 dp padding, rows with a 20 dp icon,
 * Label Large, 16 dp indent per level, 20 dp corners, at most 360 dp of list, only Cancel) with, under the headline,
 * the workspace picker (variant A: an M3 filled field as an exposed dropdown, its HikiMenu as wide as the field), the
 * Tags and Sort filter chips, the conflict pop-ups (agents, shares) and the review step.
 *
 * Opening (as ShareEntry.kt): the card and its top zone (headline, picker, actions) enter on the click; the chips and
 * the list (laid out from the start at their final size, the open workspace's list is local) fade and scale in after
 * the picker's data is in, row after row. Nothing resizes while entering. The review and the pop-ups enter the same way.
 */

internal object MoveMetrics {
    val DialogWidth: Dp = 560.dp
    val PopupWidth: Dp = 440.dp
    val WindowMargin: Dp = 16.dp
    val WindowMarginVertical: Dp = 24.dp
    val Corner: Dp = 28.dp
    val Padding: Dp = 24.dp
    val FieldHeight: Dp = 56.dp
    val FieldCorner: Dp = 4.dp
    val ListMaxHeight: Dp = 360.dp

    /** Copy to…'s top edge sits where a card this tall (about a full list) would be centred ([moveCardTop]). */
    val AnchorHeight: Dp = 640.dp
    val RowCorner: Dp = 20.dp
    val Indent: Dp = 16.dp
    val ChipGap: Dp = 8.dp
}

private object MoveText {
    /** The dialog's title: the app title (headlineLarge). */
    @Composable
    fun headline(): TextStyle = MaterialTheme.typography.appTitle

    @Composable
    fun fieldLabel(): TextStyle = MaterialTheme.typography.bodySmall

    @Composable
    fun fieldValue(): TextStyle = MaterialTheme.typography.bodyLarge

    /** The small tags: Personal, a page's #tag (11/16 medium, 0.5 letter spacing). */
    @Composable
    fun pill(): TextStyle = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium)
}

/** The dialog over the window (its own 32 % scrim); Escape closes the pop-up, leaves the review, or closes. */
@Composable
fun MoveDialog(state: MoveDialogState, onDismiss: () -> Unit) {
    LaunchedEffect(state) { state.load() }
    val rootFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        withFrameNanos { }
        runCatching { rootFocus.requestFocus() }
    }
    val back = {
        when (state.step) {
            MoveStep.Conflict -> state.cancelConflict()
            MoveStep.Review -> state.backToList()
            MoveStep.List -> onDismiss()
        }
    }
    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.32f))
            .pointerInput(state) { detectTapGestures { if (state.step != MoveStep.Conflict) onDismiss() } }
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                    back()
                    true
                } else {
                    false
                }
            }
            .focusRequester(rootFocus)
            .focusable()
            .testTag("move-dialog-scrim"),
        contentAlignment = Alignment.Center,
    ) {
        val width = minOf(MoveMetrics.DialogWidth, maxWidth - MoveMetrics.WindowMargin * 2)
        val cardMaxHeight = maxHeight - MoveMetrics.WindowMarginVertical * 2
        if (state.step == MoveStep.Review) {
            ShareEntryHost(loaded = true) { ReviewCard(state, width, cardMaxHeight, onDismiss) }
        } else if (state.mode == MoveVerb.Copy) {
            // Copy to… grows once a workspace is picked: its top edge is fixed (as the share dialog's), so it grows down.
            val top = moveCardTop(maxHeight)
            ShareEntryHost(loaded = state.loaded) {
                ListCard(state, width, maxHeight - top - MoveMetrics.WindowMarginVertical, onDismiss, Modifier.align(Alignment.TopCenter).padding(top = top))
            }
        } else {
            ShareEntryHost(loaded = state.loaded) { ListCard(state, width, cardMaxHeight, onDismiss) }
        }
        if (state.step == MoveStep.Conflict) {
            val popupWidth = minOf(MoveMetrics.PopupWidth, maxWidth - MoveMetrics.WindowMargin * 2)
            Box(
                Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.32f))
                    .pointerInput(Unit) { detectTapGestures { } },
                contentAlignment = Alignment.Center,
            ) {
                ShareEntryHost(loaded = true) { ConflictCard(state, popupWidth, cardMaxHeight) }
            }
        }
    }
}

/** Copy to…'s fixed top edge: where a card of [MoveMetrics.AnchorHeight] would be centred, at least 24 dp from the top. */
internal fun moveCardTop(windowHeight: Dp): Dp = maxOf(MoveMetrics.WindowMarginVertical, (windowHeight - MoveMetrics.AnchorHeight) / 2)

/**
 * The dialog's card: 28 dp corners on `surfaceContainerHigh`, 24 dp top and bottom padding, its own entry. [growing]:
 * its height animates (spatial spec) when content arrives later, as Copy to…'s list after the pick.
 */
@Composable
private fun DialogCard(
    width: Dp,
    maxHeight: Dp,
    title: String,
    testTag: String,
    modifier: Modifier = Modifier,
    growing: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(MoveMetrics.Corner)
    val reducedMotion = LocalReducedMotion.current
    val sizeSpec = MaterialTheme.motionScheme.defaultSpatialSpec<IntSize>()
    Column(
        modifier
            .width(width)
            .heightIn(max = maxHeight)
            .shareZoneEntry(0)
            .shadow(6.dp, shape)
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .then(if (growing && !reducedMotion) Modifier.animateContentSize(sizeSpec) else Modifier)
            .pointerInput(Unit) { detectTapGestures { } }
            .padding(vertical = MoveMetrics.Padding)
            .semantics { paneTitle = title }
            .testTag(testTag),
        content = content,
    )
}

// ---------------------------------------------------------------------------------------------------------------
// The list step.

@Composable
private fun ListCard(state: MoveDialogState, width: Dp, maxHeight: Dp, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    val title = state.title
    val copying = state.mode == MoveVerb.Copy
    // Copy to… shows the chips and the list once a workspace is picked and its list is in (or failed); from then on
    // they stay, and another pick swaps the list as in Move to….
    var lowerEntered by remember { mutableStateOf(!copying) }
    val lowerReady = lowerEntered || (state.selected != null && !state.listLoading)
    SideEffect { if (lowerReady) lowerEntered = true }
    DialogCard(width, maxHeight, title, "move-dialog", modifier, growing = copying) {
        ShareZoneEntryScope(0) {
            Column(Modifier.fillMaxWidth().padding(horizontal = MoveMetrics.Padding)) {
                Text(
                    title,
                    style = MoveText.headline(),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("move-title"),
                )
                state.skipNotice?.let { notice ->
                    Text(notice, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 16.dp).testTag("move-skip-notice"))
                }
                Spacer(Modifier.height(16.dp))
                WorkspacePicker(state, loadingInLine = copying && !lowerReady && state.listLoading)
            }
        }
        if (copying) {
            // Its own opening (ShareEntry.kt): the zone, then its rows, enter as the dialog's lower zone does on open.
            if (lowerReady) {
                ShareEntryHost(loaded = true) { LowerZone(state) }
            }
        } else {
            LowerZone(state)
        }
        Row(
            horizontalArrangement = Arrangement.End,
            modifier = Modifier.fillMaxWidth().padding(start = MoveMetrics.Padding, end = MoveMetrics.Padding, top = MoveMetrics.Padding),
        ) {
            DialogTextButton("Cancel", onDismiss, modifier = Modifier.testTag("move-cancel"))
        }
    }
}

/** The chips and the destination list (zone 1). */
@Composable
private fun ColumnScope.LowerZone(state: MoveDialogState) {
    ShareZoneEntryScope(1) {
        Column(Modifier.weight(1f, fill = false).shareZoneEntry(1)) {
            ChipRow(state, Modifier.padding(start = MoveMetrics.Padding, end = MoveMetrics.Padding, top = 12.dp, bottom = 8.dp))
            DestinationList(state, Modifier.weight(1f, fill = false))
        }
    }
}

/**
 * The workspace picker (variant A): the filled field, its support line, and its HikiMenu as wide as the field. Move to…
 * lists this workspace, then the others (disabled with "Use Copy to…" for members); Copy to… lists only the others.
 * [loadingInLine]: Copy to…'s first list is loading, shown in the support line (the list isn't there yet).
 */
@Composable
private fun WorkspacePicker(state: MoveDialogState, loadingInLine: Boolean) {
    var open by remember { mutableStateOf(false) }
    var fieldWidth by remember { mutableStateOf(0.dp) }
    val density = LocalDensity.current
    val targets = state.targets
    val workspace = state.shownWorkspace
    val copying = state.mode == MoveVerb.Copy
    val others = state.otherWorkspaces
    Column(Modifier.fillMaxWidth()) {
        Box(Modifier.fillMaxWidth().onSizeChanged { size -> fieldWidth = with(density) { size.width.toDp() } }) {
            // Copy to…'s menu has nothing to offer before the targets are in.
            WorkspaceField(workspace, open = open, showTag = targets != null, onClick = { if (targets != null || !copying) open = !open })
            HikiMenu(
                expanded = open,
                onDismissRequest = { open = false },
                placement = HikiMenuPlacement.BelowWithGap,
                leadingSlotWidth = WorkspaceAvatarSize.Menu.size,
                width = fieldWidth,
                modifier = Modifier.testTag("move-workspace-menu"),
            ) {
                if (!copying) {
                    val source = targets?.source ?: workspace ?: MoveWorkspace("", state.sourceName, personal = false, role = "")
                    group("This workspace") {
                        workspaceItem(source, selected = state.selected == null, enabled = true) {
                            state.selectWorkspace(null)
                            open = false
                        }
                    }
                }
                if (targets != null && (others.isNotEmpty() || copying)) {
                    group(MoveTexts.otherWorkspacesLabel(state.mode)) {
                        if (others.isEmpty()) item(MoveTexts.NO_COPY_TARGETS, onClick = {}, enabled = false)
                        others.forEach { other ->
                            workspaceItem(other, selected = state.selected?.id == other.id, enabled = state.othersEnabled) {
                                state.selectWorkspace(other)
                                open = false
                            }
                        }
                        if (others.isNotEmpty()) {
                            custom { colors ->
                                val note = if (targets.online && !copying && !state.canMoveOut) MoveTexts.adminsOnlyMoveOut(targets.source.name) else MoveTexts.menuNote(state.mode, targets.online)
                                Text(
                                    note,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.itemText.copy(alpha = 0.8f),
                                    modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 10.dp).testTag("move-menu-note"),
                                )
                            }
                        }
                    }
                }
            }
        }
        val support = targets?.let { MoveTexts.supportText(state.selected != null, state.verb, it.online, it.unavailableReason) }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().heightIn(min = 20.dp).padding(start = 16.dp, end = 16.dp, top = 4.dp),
        ) {
            if (support != null) {
                val icon = when {
                    targets?.online == false -> ShareSymbols.CloudOff
                    state.selected != null -> FontSymbols.SwapHoriz
                    else -> null
                }
                if (loadingInLine) {
                    CircularProgressIndicator(Modifier.size(16.dp).testTag("move-picker-loading"), strokeWidth = 2.dp)
                    Spacer(Modifier.width(6.dp))
                } else if (icon != null) {
                    Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                }
                Text(support, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("move-picker-support"))
            }
        }
    }
}

private fun io.hiki.app.ui.menu.HikiMenuGroupScope.workspaceItem(workspace: MoveWorkspace, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    item(
        text = workspace.name,
        onClick = onClick,
        leadingIcon = { WorkspaceAvatar(io.hiki.app.accounts.initialsOf(workspace.name), null, WorkspaceAvatarSize.Menu) },
        trailingText = if (workspace.personal) "Personal" else roleText(workspace.role),
        selected = selected,
        enabled = enabled,
        trailingIcon = if (selected) SearchSymbols.Check else null,
        modifier = Modifier.testTag("move-workspace-${workspace.id.ifEmpty { "source" }}"),
    )
}

private fun roleText(role: String): String? = role.takeIf { it.isNotEmpty() }?.replaceFirstChar { it.uppercase() }

/**
 * The M3 filled field as an exposed dropdown: 56 dp, `surfaceContainerHighest`, 4 dp top corners, the indicator line.
 * Without a [workspace] (Copy to… before a pick) it is empty: the label rests in the value's place (Body Large).
 */
@Composable
private fun WorkspaceField(workspace: MoveWorkspace?, open: Boolean, showTag: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    val interaction = remember { MutableInteractionSource() }
    val layer by stateLayerAlpha(interaction)
    val arrowTurn by animateFloatAsState(if (open) 180f else 0f, motion.fastSpatialSpec())
    val indicator = if (open) colors.primary else colors.onSurfaceVariant
    val indicatorWidth = if (open) 2.dp else 1.dp
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .height(MoveMetrics.FieldHeight)
            .clip(RoundedCornerShape(topStart = MoveMetrics.FieldCorner, topEnd = MoveMetrics.FieldCorner))
            .background(colors.surfaceContainerHighest)
            .drawBehind {
                drawRect(colors.onSurface.copy(alpha = layer))
                val stroke = indicatorWidth.toPx()
                drawRect(indicator, topLeft = Offset(0f, size.height - stroke), size = androidx.compose.ui.geometry.Size(size.width, stroke))
            }
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, role = Role.DropdownList, onClick = onClick)
            .padding(horizontal = 12.dp)
            .testTag("move-workspace-field"),
    ) {
        if (workspace == null) {
            Text(
                "Workspace",
                style = MoveText.fieldValue(),
                color = if (open) colors.primary else colors.onSurfaceVariant,
                maxLines = 1,
                modifier = Modifier.weight(1f).padding(start = 4.dp).testTag("move-workspace-empty"),
            )
            Icon(DatabaseSymbols.ArrowDropDown, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(24.dp).rotate(arrowTurn))
            return@Row
        }
        WorkspaceAvatar(io.hiki.app.accounts.initialsOf(workspace.name), null, WorkspaceAvatarSize.Menu)
        Column(Modifier.weight(1f)) {
            Text("Workspace", style = MoveText.fieldLabel(), color = if (open) colors.primary else colors.onSurfaceVariant, maxLines = 1)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    workspace.name,
                    style = MoveText.fieldValue(),
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false).testTag("move-workspace-name"),
                )
                if (showTag && workspace.personal) Pill("Personal", colors.secondaryContainer, colors.onSecondaryContainer)
            }
        }
        Icon(DatabaseSymbols.ArrowDropDown, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(24.dp).rotate(arrowTurn))
    }
}

/** A 16 dp tag: 11/16 medium, 6 dp sides, 4 dp corners (the Personal tag, a row's #tags). */
@Composable
private fun Pill(text: String, container: androidx.compose.ui.graphics.Color, content: androidx.compose.ui.graphics.Color) {
    Text(
        text,
        style = MoveText.pill(),
        color = content,
        maxLines = 1,
        modifier = Modifier.clip(RoundedCornerShape(4.dp)).background(container).padding(horizontal = 6.dp),
    )
}

/** The Tags and Sort chips (M3 filter chips with a menu, 32 dp, 8 dp corners) and the "3 of 12 pages" count. */
@Composable
private fun ChipRow(state: MoveDialogState, modifier: Modifier) {
    val view = state.view
    var tagsOpen by remember { mutableStateOf(false) }
    var sortOpen by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(MoveMetrics.ChipGap), modifier = modifier.fillMaxWidth()) {
        Box {
            val tags = state.tags.toList()
            MenuChip(
                label = MoveLists.tagChipLabel(tags),
                icon = DatabaseSymbols.FilterList,
                selected = tags.isNotEmpty(),
                open = tagsOpen,
                onClick = { tagsOpen = !tagsOpen },
                testTag = "move-tags-chip",
            )
            HikiMenu(expanded = tagsOpen, onDismissRequest = { tagsOpen = false }, placement = HikiMenuPlacement.BelowWithGap, modifier = Modifier.testTag("move-tags-menu")) {
                val all = state.allTags
                group("Pages with any of these tags") {
                    if (all.isEmpty()) {
                        item("No tags here", onClick = {}, enabled = false)
                    }
                    all.forEach { tag ->
                        checkboxItem(
                            "#$tag",
                            checked = state.tags.any { it.equals(tag, ignoreCase = true) },
                            onClick = { state.toggleTag(tag) },
                            modifier = Modifier.testTag("move-tag-$tag"),
                        )
                    }
                }
                group {
                    item(
                        "Clear filters",
                        onClick = { state.clearTags() },
                        leadingIcon = { Icon(DatabaseSymbols.FilterListOff, contentDescription = null, modifier = Modifier.size(HikiMenuDefaults.IconSize)) },
                        enabled = state.tags.isNotEmpty(),
                    )
                }
            }
        }
        Box {
            MenuChip(
                label = state.sort.label,
                icon = FontSymbols.Sort,
                selected = state.sort != MoveSort.Tree,
                open = sortOpen,
                onClick = { sortOpen = !sortOpen },
                testTag = "move-sort-chip",
            )
            HikiMenu(expanded = sortOpen, onDismissRequest = { sortOpen = false }, placement = HikiMenuPlacement.BelowWithGap, modifier = Modifier.testTag("move-sort-menu")) {
                group {
                    MoveSort.entries.forEach { option ->
                        item(
                            option.label,
                            onClick = {
                                state.chooseSort(option)
                                sortOpen = false
                            },
                            leadingIcon = { Icon(sortIcon(option), contentDescription = null, modifier = Modifier.size(HikiMenuDefaults.IconSize)) },
                            selected = state.sort == option,
                            trailingIcon = if (state.sort == option) SearchSymbols.Check else null,
                            modifier = Modifier.testTag("move-sort-${option.name.lowercase()}"),
                        )
                    }
                }
            }
        }
        Spacer(Modifier.weight(1f))
        view.countText?.let { count ->
            Text(count, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("move-match-count"))
        }
    }
}

private fun sortIcon(option: MoveSort): ImageVector = when (option) {
    MoveSort.Tree -> FontSymbols.AccountTree
    MoveSort.Title -> FontSymbols.SortByAlpha
    MoveSort.Recent -> ShareSymbols.History
}

/** A filter chip that opens a menu: leading icon (`check` when set), label, trailing `arrow_drop_down` turning up while open. */
@Composable
private fun MenuChip(label: String, icon: ImageVector, selected: Boolean, open: Boolean, onClick: () -> Unit, testTag: String) {
    val turn by animateFloatAsState(if (open) 180f else 0f, MaterialTheme.motionScheme.fastSpatialSpec())
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label, maxLines = 1) },
        leadingIcon = { Icon(if (selected) SearchSymbols.Check else icon, contentDescription = null, modifier = Modifier.size(FilterChipDefaults.IconSize)) },
        trailingIcon = { Icon(DatabaseSymbols.ArrowDropDown, contentDescription = null, modifier = Modifier.size(FilterChipDefaults.IconSize).rotate(turn)) },
        modifier = Modifier.testTag(testTag),
    )
}

/** The destination rows (Top level first), the empty state, or the other workspace's loading and error. */
@Composable
private fun DestinationList(state: MoveDialogState, modifier: Modifier) {
    val view = state.view
    val swapKey = state.selected?.id
    val reducedMotion = LocalReducedMotion.current
    val swapAlpha = remember { Animatable(1f) }
    val swapOffset = remember { Animatable(0f) }
    val motion = MaterialTheme.motionScheme
    var firstKey by remember { mutableStateOf(true) }
    LaunchedEffect(swapKey) {
        // A new workspace's list slides in (8 dp up, fading), never the first one (the opening plays instead).
        if (firstKey || reducedMotion) {
            firstKey = false
            return@LaunchedEffect
        }
        swapAlpha.snapTo(0f)
        swapOffset.snapTo(8f)
        launch { swapAlpha.animateTo(1f, motion.fastEffectsSpec()) }
        swapOffset.animateTo(0f, motion.fastSpatialSpec())
    }
    val density = LocalDensity.current
    Box(
        modifier
            .fillMaxWidth()
            .heightIn(max = MoveMetrics.ListMaxHeight)
            .graphicsLayer {
                alpha = swapAlpha.value
                translationY = with(density) { swapOffset.value.dp.toPx() }
            }
            .testTag("move-list"),
    ) {
        when {
            state.listLoading -> Box(Modifier.fillMaxWidth().height(56.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 3.dp)
            }
            state.listError != null -> Text(
                state.listError.orEmpty(),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = MoveMetrics.Padding + 12.dp, vertical = 12.dp).testTag("move-list-error"),
            )
            else -> LazyColumn(Modifier.fillMaxWidth().padding(horizontal = MoveMetrics.Padding)) {
                items(view.rows, key = { row -> if (row is MoveRow.Page) row.page.id else "top" }) { row ->
                    when (row) {
                        MoveRow.TopLevel -> DestinationRow(
                            title = "Top level",
                            icon = FontSymbols.AccountTree,
                            depth = 0,
                            path = null,
                            tags = emptyList(),
                            enabled = !state.working,
                            onClick = { state.choose(null, "Top level") },
                            testTag = "move-row-top",
                        )
                        is MoveRow.Page -> DestinationRow(
                            title = row.page.title,
                            icon = PageIcons.forKey(row.page.iconKey, filled = false),
                            depth = if (row.flat) 0 else row.page.depth,
                            path = if (row.flat) MoveLists.pathText(row.page) else null,
                            tags = if (row.flat && state.tags.isNotEmpty()) row.page.tags else emptyList(),
                            enabled = !state.working,
                            onClick = { state.choose(row.page.id, row.page.title) },
                            testTag = "move-row-${row.page.id}",
                        )
                    }
                }
                if (view.empty) {
                    item(key = "empty") {
                        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("No pages here have these tags.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
                            DialogTextButton("Clear filters", { state.clearTags() }, modifier = Modifier.testTag("move-clear-inline"))
                        }
                    }
                }
            }
        }
    }
}

/** A destination row, as today's Move dialog: 20 dp icon, Label Large, 12 dp padding (+16 dp per level), 20 dp corners. */
@Composable
private fun DestinationRow(
    title: String,
    icon: ImageVector,
    depth: Int,
    path: String?,
    tags: List<String>,
    enabled: Boolean,
    onClick: () -> Unit,
    testTag: String,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .shareRowEntry()
            .fillMaxWidth()
            .heightIn(min = 40.dp)
            .clip(RoundedCornerShape(MoveMetrics.RowCorner))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(start = 12.dp + MoveMetrics.Indent * depth, end = 12.dp, top = 10.dp, bottom = 10.dp)
            .testTag(testTag),
    ) {
        Icon(icon, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.labelLarge, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (path != null) {
                Text(path, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (tags.isNotEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.padding(start = 8.dp)) {
                tags.forEach { tag -> Pill("#$tag", colors.surfaceContainerHighest, colors.onSurfaceVariant) }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------
// The conflict pop-ups.

/** "Agents aren’t allowed in X" / "You can’t share pages in X": a small dialog with a hero icon over the Move dialog. */
@Composable
private fun ConflictCard(state: MoveDialogState, width: Dp, maxHeight: Dp) {
    val preview = state.preview ?: return
    val kind = state.conflict ?: return
    val workspaceName = state.selected?.name.orEmpty()
    val title: String
    val lede: String
    val icon: ImageVector
    val subjects: List<MoveSubject>
    val confirm: String
    when (kind) {
        ConflictKind.Agents -> {
            val conflict = preview.agentConflict!!
            title = MoveTexts.agentsTitle(conflict, workspaceName)
            lede = MoveTexts.agentsLede(state.singleTitle, state.count, workspaceName, state.verb)
            icon = FontSymbols.SmartToy
            subjects = conflict.agents
            confirm = "Remove agents"
        }
        ConflictKind.Shares -> {
            title = MoveTexts.sharesTitle(workspaceName)
            lede = MoveTexts.sharesLede(workspaceName)
            icon = FontSymbols.LockPerson
            subjects = preview.shareConflict!!.subjects
            confirm = "Remove shares"
        }
    }
    val confirmFocus = remember { FocusRequester() }
    LaunchedEffect(kind) {
        withFrameNanos { }
        runCatching { confirmFocus.requestFocus() }
    }
    DialogCard(width, maxHeight, title, "move-conflict") {
        ShareZoneEntryScope(0) {
            Column(Modifier.fillMaxWidth().padding(horizontal = MoveMetrics.Padding), horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.secondary, modifier = Modifier.size(24.dp))
                Spacer(Modifier.height(16.dp))
                Text(title, style = MoveText.headline(), color = MaterialTheme.colorScheme.onSurface, textAlign = TextAlign.Center, modifier = Modifier.testTag("move-conflict-title"))
                Spacer(Modifier.height(16.dp))
                Text(boldMarked(lede, MaterialTheme.colorScheme.onSurface), style = IdentityText.supporting(), color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.fillMaxWidth())
            }
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(start = MoveMetrics.Padding, end = MoveMetrics.Padding, top = 8.dp)) {
                subjects.forEach { subject -> SubjectRow(subject, removed = false) }
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                modifier = Modifier.fillMaxWidth().padding(start = MoveMetrics.Padding, end = MoveMetrics.Padding, top = MoveMetrics.Padding),
            ) {
                DialogTextButton("Cancel ${MoveTexts.verb(state.verb).lowercase()}", state::cancelConflict, modifier = Modifier.testTag("move-conflict-cancel"))
                ConfirmButton(confirm, state::confirmConflict, modifier = Modifier.focusRequester(confirmFocus).testTag("move-conflict-confirm"))
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------
// The review.

@Composable
private fun ReviewCard(state: MoveDialogState, width: Dp, maxHeight: Dp, onDismiss: () -> Unit) {
    val preview = state.preview ?: return
    val workspace = state.selected ?: return
    val verb = state.verb
    val title = MoveTexts.reviewTitle(verb, workspace.name)
    val confirmFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        withFrameNanos { }
        runCatching { confirmFocus.requestFocus() }
    }
    DialogCard(width, maxHeight, title, "move-review") {
        ShareZoneEntryScope(0) {
            Column(Modifier.fillMaxWidth().padding(horizontal = MoveMetrics.Padding)) {
                // The back arrow's 40 dp button sits 8 dp into the padding, so its glyph lines up with the text edge.
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.offset(x = (-8).dp)) {
                    IconButton(onClick = state::backToList, modifier = Modifier.size(40.dp).testTag("move-review-back")) {
                        Icon(FontSymbols.ArrowBack, contentDescription = "Back", tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(24.dp))
                    }
                    Text(title, style = MoveText.headline(), color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("move-review-title"))
                }
                DestinationCard(workspace, state.destinationTitle, preview.summary, Modifier.padding(top = 16.dp).shareRowEntry())
            }
        }
        ShareZoneEntryScope(1) {
            Column(
                Modifier
                    .weight(1f, fill = false)
                    .shareZoneEntry(1)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = MoveMetrics.Padding)
                    .testTag("move-review-body"),
            ) {
                state.error?.let { error ->
                    ShareBanner(error, ShareSymbols.Info, ShareBannerTone.Error, modifier = Modifier.padding(top = 16.dp).testTag("move-review-error"))
                }
                ReviewSections(state, preview)
            }
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            modifier = Modifier.fillMaxWidth().padding(start = MoveMetrics.Padding, end = MoveMetrics.Padding, top = MoveMetrics.Padding),
        ) {
            DialogTextButton("Cancel", onDismiss, modifier = Modifier.testTag("move-review-cancel"))
            ConfirmButton(
                MoveTexts.verb(verb),
                state::commit,
                enabled = !state.working,
                modifier = Modifier.focusRequester(confirmFocus).testTag("move-review-confirm"),
            )
        }
    }
}

/** "Ontic Labs › Research" with the summary under it, on `surfaceContainerHighest` with 16 dp corners. */
@Composable
private fun DestinationCard(workspace: MoveWorkspace, destination: String, summary: String, modifier: Modifier) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .testTag("move-review-destination"),
    ) {
        WorkspaceAvatar(io.hiki.app.accounts.initialsOf(workspace.name), null, WorkspaceAvatarSize.Menu)
        Column(Modifier.weight(1f)) {
            Text("${workspace.name} › $destination", style = IdentityText.headline(), color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun ReviewSections(state: MoveDialogState, preview: MovePreview) {
    val choices = state.choices
    val sharesRemoved = preview.shareConflict != null && choices.removeShares
    val agentsRemoved = preview.agentConflict != null && choices.removeAgents
    // People, groups and links: kept, or all removed (the share pop-up's Remove shares).
    if (sharesRemoved) {
        val removed = preview.shareConflict!!.subjects.filter { it.kind != SubjectKind.Agent }
        if (removed.isNotEmpty()) Section("Removed") { removed.forEach { SubjectRow(it, removed = true) } }
    } else if (preview.keeps.isNotEmpty() || preview.workspaceGroups.isNotEmpty()) {
        Section("Keep their access") {
            preview.keeps.forEach { SubjectRow(it, removed = false) }
            preview.workspaceGroups.forEach { group ->
                SubjectRow(group.group, removed = false)
                ChoiceBlock(MoveTexts.groupQuestion(group)) {
                    val selected = choices.groups[group.group.id] ?: GroupChoice.ShareWithEachPerson
                    ShareButtonGroup(
                        options = listOf(
                            GroupOption(GroupChoice.ShareWithEachPerson, "Share with each person", icon = checkIf(selected == GroupChoice.ShareWithEachPerson), testTag = "move-group-people"),
                            GroupOption(GroupChoice.Remove, "Remove", icon = checkIf(selected == GroupChoice.Remove), testTag = "move-group-remove"),
                        ),
                        selected = selected,
                        onSelect = { state.chooseGroup(group.group.id, it) },
                    )
                }
            }
        }
    }
    // Agents: removed by a pop-up, or coming along.
    val removedAgents = buildList {
        if (agentsRemoved) addAll(preview.agentConflict!!.agents)
        if (sharesRemoved) addAll(preview.shareConflict!!.subjects.filter { it.kind == SubjectKind.Agent && none { agent -> agent.id == it.id } })
    }
    val keptAgents = preview.agents.filter { agent -> removedAgents.none { it.id == agent.id } }
    if (removedAgents.isNotEmpty() || keptAgents.isNotEmpty()) {
        Section("Agents") {
            keptAgents.forEach { SubjectRow(it, removed = false) }
            removedAgents.forEach { SubjectRow(it, removed = true) }
        }
    }
    if (preview.gains.isNotEmpty()) {
        Section("Gain access") {
            preview.gains.forEach { gain ->
                ReviewRow(
                    lead = { LeadCircle(gainIcon(gain.kind), LeadTone.Neutral) },
                    headline = gain.title,
                    supporting = gain.supporting,
                    trailing = gain.level,
                    removed = false,
                )
            }
        }
    }
    if (preview.types.isNotEmpty()) {
        Section("Types") {
            preview.types.forEach { type ->
                ReviewRow(
                    lead = { LeadCircle(PageIcons.forKey(type.iconKey, filled = false), LeadTone.Neutral) },
                    headline = type.name,
                    supporting = type.summary,
                    trailing = null,
                    removed = false,
                )
                val selected = state.choices.types[type.typeId] ?: type.default
                ChoiceBlock(null) {
                    ShareButtonGroup(
                        options = type.options.map { option ->
                            GroupOption(option.choice, typeChoiceLabel(option.choice), icon = checkIf(selected == option.choice), enabled = option.enabled, testTag = "move-type-${type.typeId}-${option.choice.name}")
                        },
                        selected = selected,
                        onSelect = { state.chooseType(type.typeId, it) },
                    )
                    val option = type.options.firstOrNull { it.choice == selected }
                    val disabled = type.options.firstOrNull { !it.enabled }?.disabledReason
                    Text(
                        listOfNotNull(option?.explanation, disabled).joinToString(" "),
                        style = IdentityText.supporting(),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp).testTag("move-type-${type.typeId}-explanation"),
                    )
                }
            }
        }
    }
    val savedViewRows = state.savedViewRows
    if (savedViewRows.isNotEmpty()) {
        Section("Saved views") {
            savedViewRows.forEach { row ->
                ReviewRow(
                    lead = { LeadCircle(if (row.view.kind == SavedViewKind.Board) DatabaseSymbols.ViewKanban else DatabaseSymbols.TableRows, LeadTone.Neutral) },
                    headline = row.view.name,
                    supporting = row.supporting,
                    trailing = row.trailing,
                    removed = row.stays,
                    testTag = "move-saved-view-${row.view.id}",
                )
            }
            SavedViewsSwitchRow(
                checked = state.bringSavedViews,
                enabled = state.savedViewsAllowed,
                supporting = state.savedViewsText,
                onToggle = state::toggleSavedViews,
            )
        }
    }
    if (preview.notes.isNotEmpty()) {
        Section("Good to know") {
            preview.notes.forEach { note ->
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth().shareRowEntry().padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Icon(noteIcon(note.kind), contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
                    Text(boldMarked(note.text, MaterialTheme.colorScheme.onSurface), style = IdentityText.supporting(), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

private fun typeChoiceLabel(choice: TypeChoice): String = when (choice) {
    TypeChoice.UseTheirs -> "Use theirs"
    TypeChoice.BringCopy -> "Bring a copy"
    TypeChoice.KeepAsProperties -> "Keep as page properties"
}

private fun checkIf(on: Boolean): ImageVector? = if (on) SearchSymbols.Check else null

private fun gainIcon(kind: GainKind): ImageVector = when (kind) {
    GainKind.Members -> ShareSymbols.Groups
    GainKind.Admins -> FontSymbols.ShieldPerson
    GainKind.Owner -> ShareSymbols.Person
}

private fun noteIcon(kind: NoteKind): ImageVector = when (kind) {
    NoteKind.Database -> FontSymbols.TableChart
    NoteKind.Links -> ShareSymbols.Link
    NoteKind.Undo -> ShareSymbols.History
    NoteKind.Info -> ShareSymbols.Info
}

/** A section: 20 dp above, its header (14/20 medium, `onSurfaceVariant`, 16 dp in), 4 dp below it. */
@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().padding(top = 20.dp)) {
        Text(
            title,
            style = IdentityText.groupHeader(),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.shareRowEntry().padding(start = 16.dp, end = 16.dp, bottom = 4.dp),
        )
        content()
    }
}

/** A question with its connected button group (8 × 16 dp padding, 12 dp below). */
@Composable
private fun ChoiceBlock(question: String?, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().shareRowEntry().padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 12.dp)) {
        if (question != null) {
            Text(boldMarked(question, MaterialTheme.colorScheme.onSurface), style = IdentityText.supporting(), color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.padding(bottom = 8.dp))
        }
        content()
    }
}

private enum class LeadTone { Person, Agent, Group, Neutral }

/** The 40 dp lead circle with a 20 dp glyph. */
@Composable
private fun LeadCircle(icon: ImageVector, tone: LeadTone) {
    val (container, content) = leadColors(tone)
    Box(Modifier.size(40.dp).clip(CircleShape).background(container), contentAlignment = Alignment.Center) {
        Icon(icon, contentDescription = null, tint = content, modifier = Modifier.size(20.dp))
    }
}

@Composable
private fun leadColors(tone: LeadTone): Pair<androidx.compose.ui.graphics.Color, androidx.compose.ui.graphics.Color> {
    val colors = MaterialTheme.colorScheme
    return when (tone) {
        LeadTone.Person -> colors.primaryContainer to colors.onPrimaryContainer
        LeadTone.Agent -> colors.tertiaryContainer to colors.onTertiaryContainer
        LeadTone.Group -> colors.secondaryContainer to colors.onSecondaryContainer
        LeadTone.Neutral -> colors.surfaceContainerHighest to colors.onSurfaceVariant
    }
}

/** A subject row: a person's letter, an agent's, group's or link's glyph; the Agent badge; Removed rows struck through. */
@Composable
private fun SubjectRow(subject: MoveSubject, removed: Boolean) {
    ReviewRow(
        lead = {
            when (subject.kind) {
                SubjectKind.Person -> {
                    val (container, content) = leadColors(LeadTone.Person)
                    Box(Modifier.size(40.dp).clip(CircleShape).background(container), contentAlignment = Alignment.Center) {
                        Text(io.hiki.app.accounts.initialsOf(subject.name).take(1), style = IdentityText.headline().copy(fontWeight = FontWeight.Medium), color = content)
                    }
                }
                SubjectKind.Agent -> LeadCircle(FontSymbols.SmartToy, LeadTone.Agent)
                SubjectKind.Group -> LeadCircle(ShareSymbols.Groups, LeadTone.Group)
                SubjectKind.Link -> LeadCircle(ShareSymbols.Link, LeadTone.Neutral)
            }
        },
        headline = subject.name,
        supporting = subject.note,
        trailing = if (removed) "Removed" else subject.level,
        removed = removed,
        agent = subject.kind == SubjectKind.Agent,
        testTag = "move-subject-${subject.id}",
    )
}

/** A review row: min 56 dp, 8 × 16 dp padding, 16 dp gaps; headline 16/24, supporting 14/20, trailing 14/20. */
@Composable
private fun ReviewRow(
    lead: @Composable () -> Unit,
    headline: String,
    supporting: String?,
    trailing: String?,
    removed: Boolean,
    agent: Boolean = false,
    testTag: String? = null,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        modifier = Modifier
            .shareRowEntry()
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .then(if (testTag != null) Modifier.testTag(testTag) else Modifier),
    ) {
        lead()
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    headline,
                    style = IdentityText.headline().copy(textDecoration = if (removed) TextDecoration.LineThrough else null),
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (agent) Pill("Agent", colors.tertiaryContainer, colors.onTertiaryContainer)
            }
            if (supporting != null) Text(supporting, style = IdentityText.supporting(), color = colors.onSurfaceVariant)
        }
        if (trailing != null) Text(trailing, style = IdentityText.supporting(), color = colors.onSurfaceVariant, maxLines = 1)
    }
}

/**
 * "Bring copies of saved views" (variant A, approved 2026-11-25): a review row whose whole surface toggles the trailing
 * M3 switch (check in the thumb when on). Without the right to add saved views there, the row isn't clickable and the
 * switch is disabled; the supporting text says why.
 */
@Composable
private fun SavedViewsSwitchRow(checked: Boolean, enabled: Boolean, supporting: String, onToggle: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        modifier = Modifier
            .shareRowEntry()
            .fillMaxWidth()
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = { onToggle() })
            .heightIn(min = 56.dp)
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .testTag("move-saved-views-row"),
    ) {
        LeadCircle(ShareSymbols.ContentCopy, LeadTone.Neutral)
        Column(Modifier.weight(1f)) {
            Text("Bring copies of saved views", style = IdentityText.headline(), color = colors.onSurface)
            Text(supporting, style = IdentityText.supporting(), color = colors.onSurfaceVariant, modifier = Modifier.testTag("move-saved-views-text"))
        }
        // The row toggles; the switch only shows the state (null onCheckedChange: one click target, as the settings' rows).
        ShareSwitch(checked, onCheckedChange = null, enabled = enabled, modifier = Modifier.testTag("move-saved-views-switch"))
    }
}

/** The flat state layer of the field: hover 8 %, focus and press 10 %. */
@Composable
private fun stateLayerAlpha(interaction: MutableInteractionSource): androidx.compose.runtime.State<Float> {
    val hovered by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()
    val focused by interaction.collectIsFocusedAsState()
    return animateFloatAsState(
        when {
            pressed || focused -> HikiMenuDefaults.PressedAlpha
            hovered -> HikiMenuDefaults.HoverAlpha
            else -> 0f
        },
        MaterialTheme.motionScheme.fastEffectsSpec(),
    )
}
