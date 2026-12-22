package io.hiki.app.iterations

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.hiki.app.ui.menu.HikiMenu
import io.hiki.app.ui.menu.HikiMenuDefaults
import io.hiki.app.ui.menu.HikiMenuPlacement
import io.hiki.app.ui.menu.HikiMenuScope
import io.hiki.core.iterations.IterationId
import io.hiki.core.iterations.IterationKind

/** Sizes of the Iterations panel (docs/ui-iterations.md §3; the comments panel's side sheet). */
object IterationsMetrics {
    val PanelWidth: Dp = 360.dp
    /** Below this width the dialogs dock to the bottom (phones; the app's compact threshold). */
    val PhoneWidth: Dp = 600.dp
    val RowMinHeight: Dp = 64.dp
    val RowMinHeightTouch: Dp = 72.dp
    val LeadSize: Dp = 40.dp
}

object IterationsTestTags {
    const val TOP_BAR_BUTTON = "iterations-top-bar-button"
    const val PANEL = "iterations-panel"
    const val PHONE_LIST = "iterations-phone-list"
    const val CLOSE = "iterations-close"
    const val NOW_ROW = "iterations-now-row"
    const val NOW_COMPARE = "iterations-now-compare"
    const val NOW_SAVE = "iterations-now-save"
    const val ROW = "iterations-row"
    const val ROW_MENU = "iterations-row-menu"
    const val GROUP = "iterations-group"
    const val FOOTER = "iterations-footer"
    const val PICK_BANNER = "iterations-pick-banner"
    const val BANNER = "iterations-banner"
    const val BANNER_BACK = "iterations-banner-back"
    const val BANNER_CHANGES = "iterations-banner-changes"
    const val BANNER_RESTORE = "iterations-banner-restore"
    const val SNAPSHOT_VIEW = "iterations-snapshot-view"
    const val DIFF_VIEW = "iterations-diff-view"
    const val DIFF_SUMMARY = "iterations-diff-summary"
    const val DIFF_BLOCK = "iterations-diff-block"
    const val BLOCK_RESTORE = "iterations-block-restore"
    const val VALUE_RESTORE = "iterations-value-restore"
    const val ROW_RESTORE = "iterations-row-restore"
    const val UNCHANGED_RUN = "iterations-unchanged-run"
    const val FROZEN_TABLE = "iterations-frozen-table"
    const val PHONE_BAR_BACK = "iterations-phone-bar-back"
    const val ITERATION_CANVAS = "iterations-canvas"
    const val CARD_MARK = "iterations-card-mark"
    const val CARD_RESTORE = "iterations-card-restore"
    fun row(id: IterationId) = "$ROW-${id.value}"
}

/** "Ctrl+Alt+H" (⌥⌘H on Apple). */
internal fun iterationShortcutLabel(key: String, isApple: Boolean): String = if (isApple) "⌥⌘$key" else "Ctrl+Alt+$key"

/**
 * The top bar's Iterations button (docs/ui-iterations.md §1): a 40 dp `history` icon button that toggles the panel,
 * `secondaryContainer` (selected) while it is open; tooltip "Iterations (Ctrl+Alt+H)".
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun IterationsTopBarButton(controller: IterationsController, modifier: Modifier = Modifier) {
    if (controller.pageId == null) return
    val isApple = remember { io.hiki.app.platform.isApplePlatform() }
    val colors = MaterialTheme.colorScheme
    val on = controller.panelOpen
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
        tooltip = { PlainTooltip { Text("Iterations (${iterationShortcutLabel("H", isApple)})") } },
        state = rememberTooltipState(),
    ) {
        IconButton(
            onClick = controller::togglePanel,
            modifier = modifier.testTag(IterationsTestTags.TOP_BAR_BUTTON).semantics { selected = on },
            colors = if (on) {
                IconButtonDefaults.iconButtonColors(containerColor = colors.secondaryContainer, contentColor = colors.onSecondaryContainer)
            } else {
                IconButtonDefaults.iconButtonColors(contentColor = colors.onSurfaceVariant)
            },
        ) { Icon(IterationSymbols.History, contentDescription = "Iterations") }
    }
}

/**
 * The Iterations side sheet (wide and medium windows; docs/ui-iterations.md §3): 360 dp on `surfaceContainerLow`, head
 * "Iterations" and Close; [overlay] when it floats over the page (elevation, start corners).
 */
@Composable
fun IterationsPanel(controller: IterationsController, modifier: Modifier = Modifier, overlay: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    val shape = if (overlay) RoundedCornerShape(topStart = 16.dp, bottomStart = 16.dp) else RoundedCornerShape(topStart = 16.dp)
    Column(
        modifier
            .width(IterationsMetrics.PanelWidth)
            .fillMaxHeight()
            .then(if (overlay) Modifier.shadow(2.dp, shape) else Modifier)
            .clip(shape)
            .background(colors.surfaceContainerLow)
            .onKeyEvent { event ->
                // Esc inside the panel: cancels "Compare with…", else closes the panel.
                if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                    if (controller.comparePick != null) controller.comparePick = null else controller.closePanel()
                    true
                } else {
                    false
                }
            }
            .testTag(IterationsTestTags.PANEL),
    ) {
        Row(
            Modifier.fillMaxWidth().height(64.dp).padding(start = 24.dp, end = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Iterations", style = MaterialTheme.typography.titleLarge, color = colors.onSurface, modifier = Modifier.weight(1f))
            IconButton(onClick = controller::closePanel, modifier = Modifier.testTag(IterationsTestTags.CLOSE)) {
                Icon(IterationSymbols.Close, contentDescription = "Close", tint = colors.onSurfaceVariant)
            }
        }
        IterationsListContent(controller, Modifier.weight(1f), touch = false)
        IterationsFooter(controller)
    }
}

/** Phones: the list full screen with "← Iterations" (docs/ui-iterations.md §3); ← and the back gesture close it. */
@Composable
fun IterationsPhoneList(controller: IterationsController, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Column(modifier.fillMaxSize().background(colors.surface).testTag(IterationsTestTags.PHONE_LIST)) {
        Row(Modifier.fillMaxWidth().height(64.dp).padding(start = 4.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = controller::closePanel, modifier = Modifier.testTag(IterationsTestTags.CLOSE)) {
                Icon(IterationSymbols.ArrowBack, contentDescription = "Back", tint = colors.onSurface)
            }
            Text("Iterations", style = MaterialTheme.typography.titleLarge, color = colors.onSurface, modifier = Modifier.padding(start = 4.dp))
        }
        IterationsListContent(controller, Modifier.weight(1f), touch = true)
        IterationsFooter(controller)
    }
}

/** The Now row, the day groups and their rows; "Compare with…" asks for the second row above them. */
@Composable
private fun IterationsListContent(controller: IterationsController, modifier: Modifier, touch: Boolean) {
    val now = controller.nowMillis()
    val entries = controller.list?.entries.orEmpty()
    // Waiting ones first, under their own label; the others by day.
    val groups = remember(entries, now / 3_600_000L) {
        val grouped = LinkedHashMap<String, MutableList<IterationEntry>>()
        for (entry in entries) {
            val label = if (entry.state == IterationState.Waiting) "Waiting to sync" else IterationTexts.day(entry.createdAt, now)
            grouped.getOrPut(label) { ArrayList() }.add(entry)
        }
        grouped.toList()
    }
    LazyColumn(modifier.fillMaxWidth(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 96.dp)) {
        controller.comparePick?.let { picking ->
            item(key = "pick") { PickBanner(controller, picking) }
        }
        item(key = "now") { NowRow(controller, touch) }
        for ((label, items) in groups) {
            item(key = "group-$label") {
                Text(
                    label,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 8.dp, end = 8.dp, top = 16.dp, bottom = 6.dp).testTag(IterationsTestTags.GROUP),
                )
            }
            items(items, key = { it.id.value }) { entry ->
                val index = items.indexOf(entry)
                IterationRow(controller, entry, segmentShape(index, items.size), touch)
                if (index < items.lastIndex) Spacer(Modifier.height(2.dp))
            }
        }
    }
}

/** The segmented list's corners: 16 dp outside, 4 dp between rows. */
private fun segmentShape(index: Int, count: Int): Shape {
    val top = if (index == 0) 16.dp else 4.dp
    val bottom = if (index == count - 1) 16.dp else 4.dp
    return RoundedCornerShape(topStart = top, topEnd = top, bottomStart = bottom, bottomEnd = bottom)
}

@Composable
private fun PickBanner(controller: IterationsController, picking: IterationId) {
    val colors = MaterialTheme.colorScheme
    val message = controller.entry(picking)?.let(IterationTexts::title).orEmpty()
    Row(
        Modifier
            .padding(top = 4.dp, bottom = 4.dp)
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(colors.secondaryContainer)
            .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp)
            .testTag(IterationsTestTags.PICK_BANNER),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "Pick an iteration to compare with “$message”",
            style = MaterialTheme.typography.bodyMedium,
            color = colors.onSecondaryContainer,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = { controller.comparePick = null }) { Text("Cancel", style = MaterialTheme.typography.labelLarge, color = colors.onSecondaryContainer) }
    }
}

/**
 * The Now row (§3): "Now", "*n* changes since “*message*”", then Compare and Save end-aligned on their own line (the
 * row itself does nothing). End padding 12 dp: Save lines up with the rows' ⋮.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NowRow(controller: IterationsController, touch: Boolean) {
    val colors = MaterialTheme.colorScheme
    val state = controller.nowState
    val (line, canCompare) = when (state) {
        NowState.Loading -> "Comparing with the last iteration…" to false
        NowState.NoIterations -> "No iterations yet" to false
        is NowState.Unavailable -> "Changes since “${IterationTexts.title(state.since)}” aren’t known offline" to false
        is NowState.Changes -> {
            val total = state.diff.summary.counts.total
            (if (total == 0) "No changes since the last iteration" else "${IterationTexts.changes(total).replaceFirstChar { it.uppercase() }} since “${IterationTexts.title(state.since)}”") to (total > 0)
        }
    }
    Column(
        Modifier
            .padding(top = 8.dp)
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(colors.surfaceContainer)
            .padding(start = 16.dp, end = 12.dp, top = 12.dp, bottom = 8.dp)
            .testTag(IterationsTestTags.NOW_ROW),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Lead(IterationSymbols.Now, colors.surfaceContainerHighest, colors.onSurfaceVariant)
            Column(Modifier.weight(1f)) {
                Text("Now", style = MaterialTheme.typography.bodyLarge, color = colors.onSurface)
                Text(line, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            }
        }
        FlowRow(
            Modifier.fillMaxWidth().padding(top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        ) {
            TextButton(
                onClick = controller::compareLatestWithNow,
                enabled = canCompare,
                contentPadding = PaddingValues(start = 12.dp, end = 16.dp),
                modifier = Modifier.testTag(IterationsTestTags.NOW_COMPARE),
            ) {
                Icon(IterationSymbols.Compare, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Compare", style = MaterialTheme.typography.labelLarge)
            }
            if (controller.rights?.canEdit != false) {
                FilledTonalButton(
                    onClick = controller::openSave,
                    enabled = controller.canEdit,
                    contentPadding = PaddingValues(start = 12.dp, end = 16.dp),
                    modifier = Modifier.testTag(IterationsTestTags.NOW_SAVE),
                ) {
                    Icon(IterationSymbols.Commit, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Save", style = MaterialTheme.typography.labelLarge)
                }
            }
        }
        if (touch) Spacer(Modifier.height(4.dp))
    }
}

/** A 40 dp lead circle. */
@Composable
private fun Lead(icon: ImageVector, container: Color, content: Color, outlined: Boolean = false, modifier: Modifier = Modifier) {
    Box(
        modifier
            .size(IterationsMetrics.LeadSize)
            .clip(CircleShape)
            .background(if (outlined) Color.Transparent else container)
            .then(if (outlined) Modifier.border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, tint = content, modifier = Modifier.size(20.dp))
    }
}

/**
 * One iteration (§3): lead, message, the kind pill and "Jan · 14:02 · 4 changes"; the whole row opens it read-only
 * (or picks it for "Compare with…"); ⋮, a long press and a right click open its menu.
 */
@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
private fun IterationRow(controller: IterationsController, entry: IterationEntry, shape: Shape, touch: Boolean) {
    val colors = MaterialTheme.colorScheme
    var menuOpen by remember { mutableStateOf(false) }
    var menuAtRow by remember { mutableStateOf(false) }
    val viewing = controller.screen?.iterationId == entry.id
    val comparedFrom = viewing && controller.screen?.showChanges == true
    val offlineGone = !entry.availableOffline && !controller.online && entry.state == IterationState.Saved
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()
    val focused by interaction.collectIsFocusedAsState()
    val stateLayer = when {
        offlineGone || entry.state != IterationState.Saved -> 0f
        pressed || focused -> 0.10f
        hovered -> 0.08f
        else -> 0f
    }
    val background = if (viewing) colors.secondaryContainer else colors.surfaceContainer
    val onBackground = if (viewing) colors.onSecondaryContainer else colors.onSurface
    val secondary = if (viewing) colors.onSecondaryContainer else colors.onSurfaceVariant
    Box(
        Modifier
            .fillMaxWidth()
            .heightIn(min = if (touch) IterationsMetrics.RowMinHeightTouch else IterationsMetrics.RowMinHeight)
            .clip(shape)
            .background(background)
            .drawBehind { drawRect(onBackground.copy(alpha = stateLayer)) }
            .then(if (comparedFrom) Modifier.border(2.dp, colors.primary, shape) else Modifier)
            .hoverable(interaction)
            .combinedClickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
                onClickLabel = if (controller.comparePick != null) "Compare" else "Open",
                onLongClickLabel = "More options",
                onLongClick = {
                    menuAtRow = true
                    menuOpen = true
                },
                onClick = {
                    when {
                        controller.comparePick != null -> controller.pick(entry.id)
                        else -> controller.open(entry.id)
                    }
                },
            )
            .semantics { selected = viewing }
            .testTag(IterationsTestTags.row(entry.id)),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val dim = Modifier.alpha(if (offlineGone) 0.38f else 1f)
            when {
                entry.state == IterationState.Waiting -> Lead(IterationSymbols.Waiting, io.hiki.app.sharing.ShareTones.warnContainer(), io.hiki.app.sharing.ShareTones.onWarnContainer(), modifier = dim)
                entry.state is IterationState.Failed -> Lead(IterationSymbols.Error, colors.errorContainer, colors.onErrorContainer, modifier = dim)
                IterationTexts.isPublished(entry) -> Lead(IterationSymbols.Published, colors.tertiaryContainer, colors.onTertiaryContainer, modifier = dim)
                // Unpublished: the same glyph, outlined and neutral (not the Published colour).
                IterationTexts.isUnpublished(entry) -> Lead(IterationSymbols.Published, Color.Transparent, secondary, outlined = true, modifier = dim)
                entry.kind == IterationKind.Agent -> Lead(IterationSymbols.Agent, Color.Transparent, secondary, outlined = true, modifier = dim)
                entry.kind == IterationKind.BeforeRestore -> Lead(IterationSymbols.Restore, Color.Transparent, secondary, outlined = true, modifier = dim)
                else -> Lead(IterationSymbols.Commit, colors.surfaceContainerHighest, colors.onSurfaceVariant, modifier = dim)
            }
            Column(Modifier.weight(1f)) {
                Text(
                    IterationTexts.title(entry),
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (entry.kind.automatic && !viewing) colors.onSurfaceVariant else onBackground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = dim,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.Center) {
                    val pill = when (entry.state) {
                        IterationState.Waiting -> "Waiting to sync"
                        is IterationState.Failed -> null
                        IterationState.Saved -> IterationTexts.pillOf(entry)
                    }
                    if (pill != null) KindPill(pill, published = IterationTexts.isPublished(entry) && entry.state == IterationState.Saved)
                    val second = when (val state = entry.state) {
                        IterationState.Waiting -> "Saves when you’re online"
                        is IterationState.Failed -> "Couldn’t save: ${state.reason}"
                        IterationState.Saved -> if (offlineGone) {
                            "Not available offline"
                        } else {
                            "${entry.author.shownName} · ${IterationTexts.time(entry.createdAt)} · ${IterationTexts.changes(entry.counts.total)}" +
                                (entry.restoredFromMessage?.let { " · Restored from “$it”" } ?: "") +
                                (entry.movedFrom?.let { " · Moved from $it" } ?: "")
                        }
                    }
                    Text(
                        second,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (entry.state is IterationState.Failed) colors.error else secondary,
                        modifier = Modifier.align(Alignment.CenterVertically),
                    )
                }
            }
            Box {
                IconButton(
                    onClick = {
                        menuAtRow = false
                        menuOpen = true
                    },
                    modifier = Modifier.testTag(IterationsTestTags.ROW_MENU),
                ) { Icon(IterationSymbols.MoreVert, contentDescription = "More", tint = secondary) }
                if (!menuAtRow) {
                    HikiMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }, placement = HikiMenuPlacement.BelowEndWithGap) {
                        rowMenu(controller, entry, offlineGone) { menuOpen = false }
                    }
                }
            }
        }
        if (menuAtRow) {
            Box(Modifier.align(Alignment.BottomStart).padding(start = 16.dp)) {
                HikiMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    rowMenu(controller, entry, offlineGone) { menuOpen = false }
                }
            }
        }
    }
}

/** The automatic kinds' and Published's label (the mockup's `.lbl`). */
@Composable
private fun KindPill(text: String, published: Boolean) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier
            .height(20.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(if (published) colors.tertiaryContainer else colors.surfaceContainerHighest)
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = MaterialTheme.typography.labelSmall, color = if (published) colors.onTertiaryContainer else colors.onSurfaceVariant, maxLines = 1)
    }
}

@Composable
private fun MenuIcon(icon: ImageVector) {
    Icon(icon, contentDescription = null, modifier = Modifier.size(HikiMenuDefaults.IconSize))
}

/** A row's ⋮ menu (§3): view and compare; restore and copy; message, keep, delete. */
private fun HikiMenuScope.rowMenu(controller: IterationsController, entry: IterationEntry, offlineGone: Boolean, close: () -> Unit) {
    fun run(action: () -> Unit): () -> Unit = {
        close()
        action()
    }
    when (val state = entry.state) {
        IterationState.Waiting -> {
            group {
                item("Edit message", run { controller.dialog = IterationDialog.EditMessage(entry.id) }, leadingIcon = { MenuIcon(IterationSymbols.Edit) }, enabled = entry.canEditMessage)
                item("Don’t save", run { controller.cancelPending(entry.id) }, leadingIcon = { MenuIcon(IterationSymbols.Close) }, danger = true)
            }
            return
        }
        is IterationState.Failed -> {
            group { item("Dismiss", run { controller.dismissFailed(entry.id) }, leadingIcon = { MenuIcon(IterationSymbols.Close) }, supportingText = state.reason) }
            return
        }
        IterationState.Saved -> Unit
    }
    val reason = when {
        offlineGone -> "Not available offline"
        else -> null
    }
    val serverReason = if (controller.needsNewerServer) "Needs a newer server" else null
    val previous = controller.previousOf(entry.id)
    group {
        item("Open", run { controller.open(entry.id) }, leadingIcon = { MenuIcon(IterationSymbols.Open) }, enabled = reason == null, supportingText = reason)
        item("Compare with now", run { controller.compare(entry.id, IterationRef.Now) }, leadingIcon = { MenuIcon(IterationSymbols.Compare) }, enabled = reason == null, supportingText = reason)
        item("Compare with previous", run { controller.compareWithPrevious(entry.id) }, leadingIcon = { MenuIcon(IterationSymbols.Difference) }, enabled = reason == null && previous != null, supportingText = reason)
        item("Compare with…", run { controller.comparePick = entry.id }, leadingIcon = { MenuIcon(IterationSymbols.Compare) }, enabled = reason == null && (controller.list?.entries?.count { it.state == IterationState.Saved } ?: 0) > 1, supportingText = reason)
    }
    group {
        if (controller.rights?.canEdit != false) {
            item("Restore…", run { controller.openRestore(entry.id) }, leadingIcon = { MenuIcon(IterationSymbols.Restore) }, enabled = reason == null && serverReason == null, supportingText = reason ?: serverReason)
        }
        item("Copy to new page", run { controller.copyToNewPage(entry.id) }, leadingIcon = { MenuIcon(IterationSymbols.ContentCopy) }, enabled = reason == null && serverReason == null, supportingText = reason ?: serverReason)
    }
    group {
        if (entry.canEditMessage) {
            item("Edit message", run { controller.dialog = IterationDialog.EditMessage(entry.id) }, leadingIcon = { MenuIcon(IterationSymbols.Edit) })
        }
        if (IterationTexts.expires(entry) && controller.rights?.canEdit != false) {
            item(
                if (entry.kept) "Don’t keep" else "Keep",
                run { controller.toggleKeep(entry.id) },
                leadingIcon = { MenuIcon(if (entry.kept) IterationSymbols.Unkeep else IterationSymbols.Keep) },
                supportingText = if (entry.kept) "Kept until deleted" else if (entry.unpublished) "Unpublished ones go after 90 days" else "Automatic ones go after 90 days",
            )
        }
        if (entry.canDelete || IterationTexts.isPublished(entry)) {
            item(
                "Delete",
                run { controller.dialog = IterationDialog.Delete(entry.id) },
                leadingIcon = { MenuIcon(IterationSymbols.Delete) },
                danger = true,
                enabled = entry.canDelete,
                supportingText = if (IterationTexts.isPublished(entry) && !entry.canDelete) "Delete the published version first" else null,
            )
        }
    }
}

/** "12 iterations · 84 KB"; offline and old-server notes (§3). */
@Composable
private fun IterationsFooter(controller: IterationsController) {
    val list = controller.list ?: return
    val colors = MaterialTheme.colorScheme
    val (icon, text) = when {
        list.availability == IterationsAvailability.NeedsNewerServer -> IterationSymbols.Info to "This server is older and doesn’t keep iterations yet. Ask your admin to update Hiki."
        !list.online -> IterationSymbols.CloudOff to "Offline. Iterations saved here wait for the connection; iterations you opened before can be viewed."
        else -> IterationSymbols.CloudDone to "${IterationTexts.iterations(list.entries.size)} · ${IterationTexts.size(list.totalBytes)}"
    }
    Row(
        Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 12.dp, bottom = 16.dp).testTag(IterationsTestTags.FOOTER),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(icon, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(18.dp))
        Text(text, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
    }
}
