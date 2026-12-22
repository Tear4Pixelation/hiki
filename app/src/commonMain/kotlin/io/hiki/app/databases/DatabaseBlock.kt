package io.hiki.app.databases

import androidx.compose.ui.graphics.drawscope.inset
import io.hiki.app.properties.formatDate
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.drawBehind
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.selectAll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import io.hiki.app.HikiFonts
import io.hiki.app.icons.DatabaseSymbols
import io.hiki.app.properties.PropertiesTextButton
import io.hiki.app.properties.focusRing
import io.hiki.app.properties.hoverLayer
import io.hiki.app.ui.menu.HikiMenuDefaults
import io.hiki.app.ui.snackbar.LocalHikiSnackbars
import io.hiki.core.databases.BlockHeight
import io.hiki.core.databases.Condition
import io.hiki.core.databases.ConditionOp
import io.hiki.core.databases.FieldKind
import io.hiki.core.databases.FieldRef
import io.hiki.core.databases.GroupKey
import io.hiki.core.databases.parseFieldKey
import io.hiki.core.databases.Operand
import io.hiki.core.databases.RowMode
import io.hiki.core.databases.SavedViewState
import io.hiki.core.databases.SavedViewUse
import io.hiki.core.databases.isSavedViewInBlock
import io.hiki.core.databases.savedViewRefs
import io.hiki.core.databases.ViewKind
import io.hiki.core.databases.ViewSlot
import io.hiki.core.databases.columnLabel
import io.hiki.core.databases.operatorsFor
import io.hiki.core.lang.LangValue
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** Test tags. */
const val DATABASE_BLOCK_TAG = "database-block"
const val DATABASE_SUMMARY_TAG = "database-summary"
const val DATABASE_HEIGHT_HANDLE_TAG = "database-height-handle"
const val DATABASE_UNREADABLE_TAG = "database-unreadable"

/**
 * A database block in the page (hiki/docs/ui-databases.md "The database block"): `surfaceContainer`, 24 dp corners, the
 * view bar with the tools, the summary line, the table or board, the notes, and the height handle on the bottom edge.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DatabaseBlock(state: DatabaseBlockState, modifier: Modifier = Modifier) {
    if (state.unreadable) {
        UnreadableDatabaseBlock(modifier)
        return
    }
    DatabaseLoading(state)
    val blockHover = remember { MutableInteractionSource() }
    val blockHovered by blockHover.collectIsHoveredAsState()
    BoxWithConstraints(
        modifier
            .testTag(DATABASE_BLOCK_TAG)
            .padding(top = DatabaseMetrics.BlockSpacingAbove, bottom = DatabaseMetrics.BlockSpacingBelow)
            .widthIn(max = DatabaseMetrics.BlockMaxWidth)
            .fillMaxWidth(),
    ) {
        val phone = maxWidth < 600.dp
        val narrow = maxWidth <= 900.dp
        val windowHeight = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() }
        Box(
            Modifier
                .then(if (phone) Modifier.bleed(DatabaseMetrics.PhoneBleed) else Modifier)
                .hoverable(blockHover)
                .pointerInput(state) {
                    // Notes Shift at each press without consuming it: "+ New" reads it (stays on the database).
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        state.shiftAtPress = currentEvent.keyboardModifiers.isShiftPressed
                    }
                },
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainer, RoundedCornerShape(DatabaseMetrics.BlockCorner))
                    .padding(
                        start = DatabaseMetrics.BlockPaddingSide,
                        end = DatabaseMetrics.BlockPaddingSide,
                        top = DatabaseMetrics.BlockPaddingTop,
                        bottom = DatabaseMetrics.BlockPaddingBottom,
                    ),
            ) {
                ViewBar(state, narrow = narrow, phone = phone)
                // A saved slot showing a placeholder has no query to summarize.
                if (state.activeSavedState.let { it == null || it is SavedViewState.Live }) SummaryLine(state)
                val view = state.activeView
                val gridLimit: Dp? = when (val height = state.config.height) {
                    BlockHeight.Fit -> if (windowHeight > 0.dp) windowHeight * 0.5f else null
                    is BlockHeight.Fixed -> height.px.dp
                    BlockHeight.All -> null
                }
                val fixed = state.config.height is BlockHeight.Fixed
                val saved = state.activeSavedState
                when {
                    // A saved slot before its saved view was read: nothing yet (not "isn't available").
                    saved != null && !state.savedRowsLoaded -> Spacer(Modifier.height(DatabaseMetrics.ValueMinHeight))
                    saved != null && saved !is SavedViewState.Live -> SavedViewPlaceholder(state, saved)
                    view.kind == ViewKind.Table -> DatabaseTable(state, view, gridLimit, fixed)
                    else -> DatabaseBoard(state, view, gridLimit, fixed, phone)
                }
                if (saved == null || saved is SavedViewState.Live) Notes(state)
            }
            HeightHandle(state, visible = blockHovered, modifier = Modifier.align(Alignment.BottomCenter))
        }
    }
    if (state.settingsOpen) DatabaseSettingsDialog(state)
    if (state.saveDialogOpen) SaveViewDialog(state)
    if (state.manageSavedOpen) ManageSavedViewsDialog(state)
}

/**
 * Loads the registry (the language's schema), the host page, the catalogue and the rows, and reloads them when the
 * view or the data change; reads and saves the device's active view (D1 `local_block_state`).
 */
@Composable
private fun DatabaseLoading(state: DatabaseBlockState) {
    val query = state.activeQuery
    val sources = query.sources
    val editScope = androidx.compose.runtime.rememberCoroutineScope()
    androidx.compose.runtime.SideEffect { state.editScope = editScope }
    // Back on the page after "+ New" opened a page: the tip (ui-databases.md "+ New opens the page").
    val tips = rememberDatabaseTips()
    val snackbars = LocalHikiSnackbars.current
    androidx.compose.runtime.SideEffect { state.tips = tips }
    LaunchedEffect(state) { state.showShiftNewTipIfDue(snackbars) }
    LaunchedEffect(state) {
        suspend fun load() {
            state.registry = state.backend.registry()
            state.pageCounts = state.backend.pageCounts()
            state.hostPage = state.backend.hostPage(state.hostPageId)
        }
        // The first signal is the first load (after subscribing, so a commit during it is not missed).
        state.backend.invalidations.collect { load() }
    }
    LaunchedEffect(state) {
        state.backend.activeSlot(state.blockId)?.let { stored -> if (state.activeSlotOverride == null) state.activeSlotOverride = stored }
        androidx.compose.runtime.snapshotFlow { state.activeSlotOverride }.collect { slotId -> if (slotId != null) state.backend.setActiveSlot(state.blockId, slotId) }
    }
    LaunchedEffect(state, sources, state.registry) {
        state.catalogue = state.backend.catalogue(sources)
    }
    // D11: the saved views the slots show (again when the slots change or a saved view is written), and every saved
    // view's uses while a menu or dialog that names them is open ("Used on N pages", Insert, Manage).
    val savedIds = savedViewRefs(state.config)
    LaunchedEffect(state, savedIds) { state.loadSavedRows() }
    LaunchedEffect(state) {
        // The first signal comes once subscribed: the rows are read again then (the effect above may have read them
        // before the subscription existed, and a commit in between would be missed), the summaries only for a block
        // that names saved views (they scan every database block). Later signals reload both.
        var first = true
        state.backend.savedViewChanges.collect {
            state.loadSavedRows()
            if (!first || savedViewRefs(state.config).isNotEmpty()) state.loadSavedSummaries()
            first = false
        }
    }
    val namesSavedViews = state.settingsOpen || state.manageSavedOpen ||
        state.overlay == DatabaseOverlay.ViewMenu || state.overlay == DatabaseOverlay.AddViewMenu
    LaunchedEffect(state, namesSavedViews) { if (namesSavedViews) state.loadSavedSummaries() }
    // D4: the engine's live result of the active view (the dialog's draft while it is open, so the table previews
    // it), with the pages kept visible after edits. Evaluated off the main thread; the last result stays until the
    // next one arrives.
    val request = state.request
    LaunchedEffect(state, request) {
        state.backend.observeRows(request).collect { state.result = it }
    }
}

/**
 * A database block this version can't read (strict parsing, D1.7 proposed 51: a newer Hiki added fields): shown, never
 * edited, so nothing it holds is lost. **Proposed** look: the block's container with an `info` icon, the title
 * "Made with a newer version of Hiki" and "Update Hiki to see and change this database."
 */
@Composable
private fun UnreadableDatabaseBlock(modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier
            .testTag(DATABASE_UNREADABLE_TAG)
            .padding(top = DatabaseMetrics.BlockSpacingAbove, bottom = DatabaseMetrics.BlockSpacingBelow)
            .widthIn(max = DatabaseMetrics.BlockMaxWidth)
            .fillMaxWidth()
            .background(colors.surfaceContainer, RoundedCornerShape(DatabaseMetrics.BlockCorner))
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(DatabaseSymbols.Info, null, tint = colors.onSurfaceVariant, modifier = Modifier.size(24.dp))
        Column {
            Text("Made with a newer version of Hiki", style = MaterialTheme.typography.titleSmall, color = colors.onSurface)
            Text("Update Hiki to see and change this database.", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        }
    }
}

/** Lets the block start [amount] before its slot and end [amount] after it (phones: it bleeds into the margins). */
private fun Modifier.bleed(amount: Dp): Modifier = layout { measurable, constraints ->
    val extra = amount.roundToPx()
    val placeable = measurable.measure(
        if (constraints.hasBoundedWidth) constraints.copy(minWidth = constraints.minWidth + 2 * extra, maxWidth = constraints.maxWidth + 2 * extra) else constraints,
    )
    layout(placeable.width - 2 * extra, placeable.height) { placeable.place(-extra, 0) }
}

// region View bar

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ViewBar(state: DatabaseBlockState, narrow: Boolean, phone: Boolean) {
    val views: @Composable () -> Unit = {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ViewButtonGroup(state, Modifier.weight(1f, fill = false))
            Spacer(Modifier.width(DatabaseMetrics.ViewGroupGap))
            AddViewButton(state)
        }
    }
    if (narrow) {
        // ≤ 900 dp the bar wraps; the tools move to the end of their own line (≤ 600 dp the views take a full line).
        FlowRow(
            Modifier.fillMaxWidth().heightIn(min = DatabaseMetrics.ViewBarMinHeight).padding(start = DatabaseMetrics.ViewBarStartPadding),
            horizontalArrangement = Arrangement.spacedBy(DatabaseMetrics.ViewBarGap),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Box(if (phone) Modifier.fillMaxWidth() else Modifier) { views() }
            Spacer(Modifier.weight(1f))
            Tools(state)
        }
    } else {
        Row(
            Modifier.fillMaxWidth().heightIn(min = DatabaseMetrics.ViewBarMinHeight).padding(start = DatabaseMetrics.ViewBarStartPadding),
            horizontalArrangement = Arrangement.spacedBy(DatabaseMetrics.ViewBarGap),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // The views take the room left by the tools (scrolling when they overflow), at least 8 dp from them.
            Box(Modifier.weight(1f).padding(end = 8.dp)) { views() }
            Tools(state)
        }
    }
}

/**
 * The views as an M3 Expressive connected button group (ui-databases.md "Views"): 40 dp buttons, 2 dp gaps, 8 dp inner
 * corners and 20 dp at the group's ends; the selected one morphs to fully round and shows its menu arrow.
 */
@Composable
private fun ViewButtonGroup(state: DatabaseBlockState, modifier: Modifier) {
    val slots = state.slots
    Row(
        modifier.horizontalScroll(rememberScrollState()).padding(vertical = DatabaseMetrics.ViewGroupVerticalPadding),
        horizontalArrangement = Arrangement.spacedBy(DatabaseMetrics.ViewGroupGap),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        slots.forEachIndexed { index, (slotId, slot) ->
            val view = state.viewOf(slot)
            val selected = slotId == state.activeSlotId
            if (state.renamingSlotId == slotId) {
                RenameField(view.name, onDone = { name -> state.renameView(slotId, name) }, onCancel = { state.renamingSlotId = null })
            } else {
                Box {
                    ViewButton(
                        label = view.name,
                        icon = if (slot is ViewSlot.Saved) DatabaseSymbols.DatasetLinked else if (view.kind == ViewKind.Board) DatabaseSymbols.ViewKanban else DatabaseSymbols.TableRows,
                        tooltip = (slot as? ViewSlot.Saved)?.let { saved ->
                            state.savedSummary(saved.savedViewId)?.let { "Saved view, used on ${pagesLabel(it.pageCount)}" } ?: "Saved view"
                        },
                        selected = selected,
                        first = index == 0,
                        last = index == slots.lastIndex,
                        onClick = { if (selected) state.overlay = DatabaseOverlay.ViewMenu else state.selectView(slotId) },
                    )
                    if (selected) ViewMenu(state)
                }
            }
        }
    }
}

@Composable
private fun ViewButton(label: String, icon: ImageVector, tooltip: String?, selected: Boolean, first: Boolean, last: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val spec = MaterialTheme.motionScheme.fastSpatialSpec<Dp>()
    val outer = DatabaseMetrics.ViewButtonOuterCorner
    val inner = DatabaseMetrics.ViewButtonInnerCorner
    val start by animateDpAsState(if (selected || first) outer else inner, spec)
    val end by animateDpAsState(if (selected || last) outer else inner, spec)
    val shape = RoundedCornerShape(topStart = start, bottomStart = start, topEnd = end, bottomEnd = end)
    val interactionSource = remember { MutableInteractionSource() }
    val container = if (selected) colors.secondaryContainer else colors.surfaceContainerHighest
    val content = if (selected) colors.onSecondaryContainer else colors.onSurface
    val button: @Composable () -> Unit = {
        Row(
            Modifier
                .height(DatabaseMetrics.ViewButtonHeight)
                .background(container, shape)
                .hoverLayer(interactionSource, shape, content)
                .focusRing(interactionSource, shape)
                .clickable(interactionSource, indication = null, role = Role.Button, onClick = onClick)
                .semantics { this.contentDescription = label; this.selected = selected }
                .padding(horizontal = DatabaseMetrics.ViewButtonPadding),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, null, tint = content, modifier = Modifier.size(DatabaseMetrics.ViewButtonIcon))
            Spacer(Modifier.width(DatabaseMetrics.ViewButtonIconGap))
            Text(label, style = MaterialTheme.typography.labelLarge, color = content, maxLines = 1)
            if (selected) {
                // The mockup's `.tab .more`: 18 dp, pulled in 4 dp before and 6 dp after.
                Spacer(Modifier.width(4.dp))
                Icon(DatabaseSymbols.ArrowDropDown, null, tint = content, modifier = Modifier.offset(x = 0.dp).size(DatabaseMetrics.ViewButtonDropDown).layout { measurable, constraints ->
                    val placeable = measurable.measure(constraints)
                    layout(placeable.width - 10.dp.roundToPx(), placeable.height) { placeable.place(-4.dp.roundToPx(), 0) }
                })
            }
        }
    }
    if (tooltip != null) DatabaseTooltip(tooltip) { button() } else button()
}

private var androidx.compose.ui.semantics.SemanticsPropertyReceiver.selected by androidx.compose.ui.semantics.SemanticsProperties.Selected

/** The inline rename field (120 dp, Label Large, `surfaceContainerHighest`, 2 dp `primary` indicator, 4 / 8 dp padding). */
@Composable
private fun RenameField(name: String, onDone: (String) -> Unit, onCancel: () -> Unit) {
    val field = remember { TextFieldState(name) }
    val focus = remember { FocusRequester() }
    var finished by remember { mutableStateOf(false) }
    var hadFocus by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        field.edit { selectAll() }
        focus.requestFocus()
    }
    fun finish(rename: Boolean) {
        if (finished) return
        finished = true
        if (rename) onDone(field.text.toString()) else onCancel()
    }
    val colors = MaterialTheme.colorScheme
    BasicTextField(
        state = field,
        textStyle = MaterialTheme.typography.labelLarge.copy(color = colors.onSurface),
        cursorBrush = SolidColor(colors.primary),
        lineLimits = androidx.compose.foundation.text.input.TextFieldLineLimits.SingleLine,
        onKeyboardAction = { finish(rename = true) },
        modifier = Modifier
            .testTag("database-rename-view")
            .width(DatabaseMetrics.RenameFieldWidth)
            .background(colors.surfaceContainerHighest, RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp))
            .bottomLine(2.dp, colors.primary)
            .padding(horizontal = 8.dp, vertical = 4.dp)
            .focusRequester(focus)
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (event.key) {
                    Key.Escape -> { finish(rename = false); true }
                    Key.Enter, Key.NumPadEnter -> { finish(rename = true); true }
                    else -> false
                }
            }
            // Blur renames (an empty name keeps the old one).
            .onFocusChanged { focusState -> if (focusState.isFocused) hadFocus = true else if (hadFocus) finish(rename = true) },
    )
}

internal fun Modifier.bottomLine(thickness: Dp, color: Color): Modifier = this.then(
    Modifier.drawBehind {
        val height = thickness.toPx()
        drawRect(color, topLeft = androidx.compose.ui.geometry.Offset(0f, size.height - height), size = androidx.compose.ui.geometry.Size(size.width, height))
    },
)

@Composable
private fun AddViewButton(state: DatabaseBlockState) {
    Box {
        DatabaseTooltip("Add view") {
            io.hiki.app.properties.SmallIconButton(
                icon = DatabaseSymbols.Add,
                contentDescription = "Add view",
                onClick = { state.overlay = DatabaseOverlay.AddViewMenu },
                size = DatabaseMetrics.AddViewButton,
                iconSize = DatabaseMetrics.AddViewIcon,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        AddViewMenu(state)
    }
}

// endregion

// region Menus of the view bar

@Composable
private fun ViewMenu(state: DatabaseBlockState) {
    val snackbars = LocalHikiSnackbars.current
    val scope = rememberCoroutineScope()
    val savedId = state.activeSavedId
    val savedState = state.activeSavedState
    // A saved slot showing a placeholder (deleted, unreadable, missing) offers only Remove and Manage.
    val saved = savedId?.takeIf { savedState is SavedViewState.Live }
    var usedOnOpen by remember { mutableStateOf(false) }
    var copyOpen by remember { mutableStateOf(false) }
    // ui-share.md §2 "Opens from: … a database's type menu": Share <type> for each source type, where the app shares.
    val shareType = io.hiki.app.sharing.LocalShareType.current
    fun close() {
        state.overlay = null
    }
    AnchoredMenu(expanded = state.overlay == DatabaseOverlay.ViewMenu, onDismiss = ::close) {
        if (savedId != null && saved == null) {
            group {
                item("Remove from this page", onClick = {
                    close()
                    val name = state.activeView.name
                    state.removeSlot(state.activeSlotId)?.let { offerUndo(state, it, "Removed “$name” from this page", snackbars, scope) }
                }, leadingIcon = menuIcon(DatabaseSymbols.RemoveCircleOutline))
                item("Manage saved views…", onClick = { close(); state.manageSavedOpen = true }, leadingIcon = menuIcon(DatabaseSymbols.ManageSearch))
            }
            return@AnchoredMenu
        }
        if (saved != null) {
            val pages = state.savedSummary(saved)?.pages.orEmpty()
            group(label = "Saved view") {
                submenu(
                    text = "Used on ${pagesLabel(pages.size)}",
                    expanded = usedOnOpen,
                    onExpandedChange = { usedOnOpen = it },
                    leadingIcon = menuIcon(DatabaseSymbols.DatasetLinked),
                    trailingText = pages.joinToString(", ") { it.pageTitle.ifEmpty { "Untitled" } }.take(40),
                ) {
                    group(label = "“${state.activeView.name}” is on") {
                        for (page in pages) usedOnItem(state, page, onOpen = ::close)
                    }
                }
            }
        }
        // ui-databases.md "View menu": Edit view… and Copy query from ▸ (this database's other views).
        group {
            item("Edit view…", onClick = { state.openSettings() }, leadingIcon = menuIcon(DatabaseSymbols.Tune))
            val candidates = state.copyCandidates()
            if (candidates.isNotEmpty()) {
                submenu(
                    "Copy query from",
                    expanded = copyOpen,
                    onExpandedChange = { copyOpen = it },
                    leadingIcon = menuIcon(DatabaseSymbols.ContentPasteGo),
                ) {
                    copyQueryGroup(state, candidates) { view -> copyOpen = false; state.openSettingsWithCopy(view) }
                }
            }
        }
        group {
            item(
                "Rename view",
                onClick = { close(); state.renamingSlotId = state.activeSlotId },
                leadingIcon = menuIcon(DatabaseSymbols.Edit),
                trailingText = if (saved != null) "on every page" else null,
            )
            if (saved != null) {
                item("Duplicate as a page view", onClick = {
                    close()
                    val (name, submitted) = state.duplicateAsPageView()
                    submitted?.let { offerUndo(state, it, "Duplicated as “$name”", snackbars, scope) }
                }, leadingIcon = menuIcon(DatabaseSymbols.ContentCopy))
            } else {
                item("Duplicate view", onClick = {
                    close()
                    val (name, submitted) = state.duplicateView()
                    submitted?.let { offerUndo(state, it, "Duplicated as “$name”", snackbars, scope) }
                }, leadingIcon = menuIcon(DatabaseSymbols.ContentCopy))
                item("Save as reusable view…", onClick = { close(); state.saveDialogOpen = true }, leadingIcon = menuIcon(DatabaseSymbols.BookmarkAdd))
            }
            if (state.config.height != BlockHeight.Fit) {
                item("Reset height", onClick = { close(); resetHeight(state, snackbars, scope) }, leadingIcon = menuIcon(DatabaseSymbols.Height), trailingText = "up to ½ screen")
            }
            if (saved != null) item("Manage saved views…", onClick = { close(); state.manageSavedOpen = true }, leadingIcon = menuIcon(DatabaseSymbols.ManageSearch))
        }
        val sourceTypes = state.activeQuery.sources.mapNotNull { typeId -> state.registry?.type(typeId)?.takeIf { !it.deleted } }
        if (shareType != null && sourceTypes.isNotEmpty()) {
            group {
                for (type in sourceTypes) {
                    item(
                        "Share ${type.name}…",
                        onClick = {
                            close()
                            shareType(type.id.value, type.name, state.result.rows.size)
                        },
                        leadingIcon = menuIcon(io.hiki.app.icons.ShareSymbols.Share),
                        trailingText = "type",
                        modifier = Modifier.testTag("database-share-type-${type.id.value}"),
                    )
                }
            }
        }
        group {
            val only = state.slots.size <= 1
            val name = state.activeView.name
            if (saved != null) {
                item("Remove from this page", onClick = {
                    close()
                    state.removeActiveView()?.let { offerUndo(state, it, "Removed “$name” from this page. It stays saved.", snackbars, scope) }
                }, leadingIcon = menuIcon(DatabaseSymbols.RemoveCircleOutline), trailingText = "stays saved", enabled = !only)
            } else {
                item("Delete view", onClick = {
                    close()
                    state.removeActiveView()?.let { offerUndo(state, it, "Deleted view “$name”", snackbars, scope) }
                }, leadingIcon = menuIcon(DatabaseSymbols.Delete), enabled = !only, danger = true)
            }
        }
    }
}

@Composable
private fun AddViewMenu(state: DatabaseBlockState) {
    val snackbars = LocalHikiSnackbars.current
    val scope = rememberCoroutineScope()
    var savedOpen by remember { mutableStateOf(false) }
    fun close() {
        state.overlay = null
        savedOpen = false
    }
    AnchoredMenu(expanded = state.overlay == DatabaseOverlay.AddViewMenu, onDismiss = ::close) {
        // ui-databases.md "Adding a view" (decided V4): every pick opens the view editor as "New view"; nothing is
        // created until Add view / Insert view.
        group {
            for (kind in ViewKind.entries) {
                item(
                    kind.label,
                    onClick = {
                        close()
                        state.openNewView(kind)
                    },
                    leadingIcon = menuIcon(if (kind == ViewKind.Table) DatabaseSymbols.TableRows else DatabaseSymbols.ViewKanban),
                    trailingText = if (kind == ViewKind.Table) "grid of pages" else "cards in columns",
                )
            }
        }
        val saved = state.savedSummaries.filter { !it.deleted && it.readable }
        if (saved.isNotEmpty()) {
            group {
                submenu(
                    "Insert saved view",
                    expanded = savedOpen,
                    onExpandedChange = { savedOpen = it },
                    leadingIcon = menuIcon(DatabaseSymbols.DatasetLinked),
                ) {
                    group(label = "Saved views") {
                        for (view in saved) {
                            val here = isSavedViewInBlock(state.config, view.id)
                            item(
                                view.name,
                                onClick = {
                                    close()
                                    state.openNewView(view.kind ?: ViewKind.Table, saved = view.id)
                                },
                                leadingIcon = menuIcon(if (view.kind == ViewKind.Board) DatabaseSymbols.ViewKanban else DatabaseSymbols.TableRows),
                                trailingText = if (here) "already here" else "on ${pagesLabel(view.pageCount)}",
                                enabled = !here,
                            )
                        }
                    }
                }
                item("Manage saved views…", onClick = { close(); state.manageSavedOpen = true }, leadingIcon = menuIcon(DatabaseSymbols.ManageSearch))
            }
        }
    }
}

internal fun menuIcon(icon: ImageVector): @Composable () -> Unit = {
    Icon(icon, contentDescription = null, modifier = Modifier.size(HikiMenuDefaults.IconSize))
}

internal fun pagesLabel(count: Int): String = if (count == 1) "1 page" else "$count pages"

/**
 * A page using a saved view, in a "“…” is on" menu: opens it ([onOpen] closes the menu first); this page is disabled
 * ("this page"), and a type's description page too ("type description", **proposed**: the type editor can't be opened
 * from a block yet).
 */
internal fun io.hiki.app.ui.menu.HikiMenuGroupScope.usedOnItem(state: DatabaseBlockState, use: SavedViewUse, onOpen: () -> Unit) {
    val here = use.pageId == state.hostPageId
    val description = use.descriptionOf != null
    item(
        use.pageTitle.ifEmpty { "Untitled" },
        onClick = { onOpen(); state.host.openPage(use.pageId) },
        enabled = !here && !description,
        trailingText = when {
            here -> "this page"
            description -> "type description"
            else -> null
        },
    )
}

// endregion

// region Toolbar

@Composable
private fun Tools(state: DatabaseBlockState) {
    val query = state.activeQuery
    Row(horizontalArrangement = Arrangement.spacedBy(DatabaseMetrics.ToolGap), verticalAlignment = Alignment.CenterVertically) {
        Box {
            val count = query.conditions.size + query.sorts.size
            val badge = when {
                query.isTextOnly -> "fx"
                count > 0 -> count.toString()
                else -> null
            }
            ToolButton(DatabaseSymbols.FilterList, "Filters and sort", badge) { state.overlay = DatabaseOverlay.FilterMenu }
            QuickFilterMenu(state)
        }
        ToolButton(DatabaseSymbols.Tune, "Edit view", null) { state.openSettings() }
        Box {
            NewButton(state)
            NewMenu(state)
        }
    }
}

/** A 40 dp icon button with a tooltip and an optional count badge (top 2 dp, end 0). */
@Composable
private fun ToolButton(icon: ImageVector, label: String, badge: String?, onClick: () -> Unit) {
    DatabaseTooltip(label) {
        Box {
            io.hiki.app.properties.SmallIconButton(
                icon = icon,
                contentDescription = label,
                onClick = onClick,
                size = DatabaseMetrics.ToolButton,
                iconSize = 24.dp,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (badge != null) {
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .offset(y = DatabaseMetrics.BadgeTop)
                        .heightIn(min = DatabaseMetrics.BadgeMin)
                        .widthIn(min = DatabaseMetrics.BadgeMin)
                        .background(MaterialTheme.colorScheme.primary, RoundedCornerShape(DatabaseMetrics.BadgeCorner))
                        .padding(horizontal = DatabaseMetrics.BadgePadding),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        badge,
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = DatabaseMetrics.BadgeFontSize, fontWeight = FontWeight.SemiBold, lineHeight = androidx.compose.ui.unit.TextUnit(16f, androidx.compose.ui.unit.TextUnitType.Sp)),
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                }
            }
        }
    }
}

/** "+ New": filled tonal, 40 dp, 20 dp corners, 12 / 16 dp padding; a trailing arrow when the table has several source types. */
@Composable
private fun NewButton(state: DatabaseBlockState) {
    // D7.3 `newPageTypes`: a board's grouping type, else the live sources; several open the menu.
    val types = state.result.newTypes
    val colors = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(DatabaseMetrics.NewButtonCorner)
    val several = types.size > 1
    val enabled = types.isNotEmpty()
    val content = if (enabled) colors.onSecondaryContainer else colors.onSurface.copy(alpha = 0.38f)
    val scope = rememberCoroutineScope()
    val snackbars = LocalHikiSnackbars.current
    Row(
        Modifier
            .height(DatabaseMetrics.NewButtonHeight)
            .background(if (enabled) colors.secondaryContainer else colors.onSurface.copy(alpha = 0.12f), shape)
            .then(if (enabled) Modifier.hoverLayer(interactionSource, shape, colors.onSecondaryContainer) else Modifier)
            .focusRing(interactionSource, shape)
            .clickable(interactionSource, indication = null, enabled = enabled, role = Role.Button) {
                if (several) {
                    state.overlay = DatabaseOverlay.NewMenu
                } else {
                    scope.launch { createNew(state, types.first(), emptyMap(), snackbars) }
                }
            }
            .padding(start = DatabaseMetrics.NewButtonStart, end = if (several) 8.dp else DatabaseMetrics.NewButtonEnd),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(DatabaseSymbols.Add, null, tint = content, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        Text("New", style = MaterialTheme.typography.labelLarge, color = content)
        if (several) Icon(DatabaseSymbols.ArrowDropDown, null, tint = content, modifier = Modifier.size(20.dp))
    }
}

@Composable
private fun NewMenu(state: DatabaseBlockState) {
    val scope = rememberCoroutineScope()
    val snackbars = LocalHikiSnackbars.current
    val hostTitle = state.hostPage?.title ?: ""
    AnchoredMenu(expanded = state.overlay == DatabaseOverlay.NewMenu, onDismiss = { state.overlay = null }, alignEnd = true, minWidth = 240.dp) {
        group(label = "New subpage of “$hostTitle”") {
            for (type in state.result.newTypes.mapNotNull { typeId -> state.registry?.type(typeId) }) {
                item("New ${type.name}", onClick = {
                    state.overlay = null
                    scope.launch { createNew(state, type.id, emptyMap(), snackbars) }
                }, leadingIcon = menuIcon(typeIconOf(type.icon)))
            }
        }
    }
}

/**
 * "+ New" (ui-databases.md "+ New", D7.3): the engine's plan (`planNewInView`: the type, its defaults, the values the
 * query asks for, [presets] for a board column) as one operation; the page stays visible ("Doesn't match this view").
 * Table: the row flashes and its title opens for editing. Board: a snackbar with Undo.
 */
internal suspend fun createNew(
    state: DatabaseBlockState,
    typeId: io.hiki.core.model.TypeId,
    presets: Map<FieldRef, io.hiki.core.model.PropertyValue>,
    snackbars: io.hiki.app.ui.snackbar.HikiSnackbars?,
) {
    val stay = state.shiftAtPress
    state.shiftAtPress = false
    val (plan, submitted) = state.createNew(typeId, presets)
    val result = submitted?.await() as? io.hiki.storage.SubmitResult.Committed ?: return
    if (!stay && snackbars != null) {
        // Plain click: open the new page (it can be lost in a grouped or filtered view) with a way back.
        val hostPageId = state.hostPageId
        val viewName = state.activeView.name.ifBlank { state.hostPage?.title ?: "this page" }
        NewPageOpening.opened(hostPageId, currentMillis(), plan.pageId)
        // Posted from the shell's scope: this block leaves the composition when the page opens.
        snackbars.post("Added “Untitled” to $viewName", "Go back") {
            state.host.openPage(hostPageId)
            // The snackbar's action doesn't suspend and this block may be gone by then: the check gets its own scope.
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch { state.showShiftNewTipIfDue(snackbars) }
        }
        state.host.openPage(plan.pageId)
    } else if (state.activeView.kind == ViewKind.Table) {
        state.flash(plan.pageId.value)
        state.editTitleOf = plan.pageId
    } else {
        val typeName = state.registry?.type(typeId)?.name ?: "new"
        if (snackbars?.show("Created a $typeName page in ${state.hostPage?.title ?: "this page"}", "Undo") == true) {
            snackbars.runHistoryStep { state.host.undoIfNewest(result.operation.operationId) }
        }
    }
}

// endregion

// region Quick filter menu

@Composable
private fun QuickFilterMenu(state: DatabaseBlockState) {
    val query = state.activeQuery
    val conditions = state.shownConditions()
    var addOpen by remember { mutableStateOf(false) }
    fun close() {
        state.overlay = null
        addOpen = false
    }
    AnchoredMenu(expanded = state.overlay == DatabaseOverlay.FilterMenu, onDismiss = ::close, alignEnd = true, minWidth = DatabaseMetrics.QuickFilterMinWidth) {
        if (query.isTextOnly) {
            group(label = "Query") {
                item("Edited as text", onClick = { state.openSettings(SettingsSection.EditAsText) }, leadingIcon = menuIcon(DatabaseSymbols.Code), trailingText = "in settings")
            }
        } else {
            if (conditions.isNotEmpty()) {
                group(label = "Filters") {
                    conditions.forEachIndexed { index, shown ->
                        custom { menuColors ->
                            QuickMenuRow(
                                icon = DatabaseSymbols.FilterAlt,
                                text = conditionSummary(shown.condition, state),
                                trailing = null,
                                color = menuColors.itemText,
                                onClick = { state.overlay = DatabaseOverlay.FilterPopover(index, null) },
                                onRemove = { state.removeCondition(index) },
                                removeLabel = "Remove filter",
                            )
                        }
                    }
                }
            }
            if (query.sorts.isNotEmpty()) {
                group(label = "Sort") {
                    query.sorts.forEachIndexed { index, sort ->
                        custom { menuColors ->
                            QuickMenuRow(
                                icon = if (sort.descending) DatabaseSymbols.ArrowDownward else DatabaseSymbols.ArrowUpward,
                                text = buildAnnotatedString { append(fieldName(sort.field, state)) },
                                trailing = if (sort.descending) "descending" else "ascending",
                                color = menuColors.itemText,
                                // Clicking flips the direction and keeps the menu open.
                                onClick = { state.updateQuery { it.copy(sorts = it.sorts.mapIndexed { sortIndex, key -> if (sortIndex == index) key.copy(descending = !key.descending) else key }) } },
                                onRemove = { state.updateQuery { it.copy(sorts = it.sorts.filterIndexed { sortIndex, _ -> sortIndex != index }) } },
                                removeLabel = "Remove sort",
                            )
                        }
                    }
                }
            }
            if (conditions.isEmpty() && query.sorts.isEmpty()) {
                group { item("No filters or sort", onClick = {}, enabled = false, leadingIcon = menuIcon(DatabaseSymbols.FilterListOff)) }
            }
        }
        group {
            if (!query.isTextOnly) {
                submenu("Add filter", expanded = addOpen, onExpandedChange = { addOpen = it }, leadingIcon = menuIcon(DatabaseSymbols.FilterAlt)) {
                    propertyMenuGroups(state.catalogue, filterable = true) { field ->
                        close()
                        val index = conditions.size
                        state.beginDraft()
                        state.addCondition(newCondition(field, state))
                        state.overlay = DatabaseOverlay.FilterPopover(index, null)
                    }
                }
            }
            item("All settings…", onClick = { state.openSettings(SettingsSection.Conditions) }, leadingIcon = menuIcon(DatabaseSymbols.Settings))
        }
    }
    val popover = state.overlay as? DatabaseOverlay.FilterPopover
    if (popover != null && popover.underHeader == null) FilterPopover(state, popover.index)
}

/** A quick menu row with a trailing ✕ (the mockup's `.qm-item` with `.x`). */
@Composable
private fun QuickMenuRow(
    icon: ImageVector,
    text: androidx.compose.ui.text.AnnotatedString,
    trailing: String?,
    color: Color,
    onClick: () -> Unit,
    onRemove: () -> Unit,
    removeLabel: String,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(HikiMenuDefaults.ItemInnerCorner)
    Row(
        Modifier
            .fillMaxWidth()
            .height(HikiMenuDefaults.ItemHeight)
            .hoverLayer(interactionSource, shape, color)
            .clickable(interactionSource, indication = null, role = Role.Button, onClick = onClick)
            .padding(start = HikiMenuDefaults.ItemHorizontalPadding, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = color, modifier = Modifier.size(HikiMenuDefaults.IconSize))
        Spacer(Modifier.width(HikiMenuDefaults.IconLabelGap))
        Text(text, style = MaterialTheme.typography.bodyLarge, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (trailing != null) Text(trailing, style = MaterialTheme.typography.labelSmall, color = color, modifier = Modifier.padding(horizontal = 8.dp))
        io.hiki.app.properties.SmallIconButton(DatabaseSymbols.Close, removeLabel, onRemove, size = 32.dp, iconSize = 18.dp, tint = color, hoverColor = color)
    }
}

/** A property menu's groups: "Page" (Title, Tags) and one per source type ([filterable]: not instance-only columns). */
internal fun io.hiki.app.ui.menu.HikiMenuScope.propertyMenuGroups(
    catalogue: Catalogue,
    filterable: Boolean = false,
    only: (CatalogueField) -> Boolean = { true },
    /** A field offered but not pickable, with why as its hint (a board's columns in the Swimlanes menu: "the columns"). */
    disabled: (CatalogueField) -> String? = { null },
    selected: (CatalogueField) -> Boolean = { false },
    onPick: (CatalogueField) -> Unit,
) {
    val page = catalogue.fields.filter { it.typeId == null && only(it) }
    if (page.isNotEmpty()) {
        group(label = "Page") { for (field in page) item(field.name, onClick = { onPick(field) }, leadingIcon = menuIcon(fieldIcon(field)), selected = selected(field)) }
    }
    for (type in catalogue.types) {
        val fields = catalogue.fields.filter { it.typeId == type.id && only(it) && (!filterable || it.holderName == null) }
        if (fields.isEmpty()) continue
        group(label = type.name) {
            for (field in fields) {
                val why = disabled(field)
                val trailing = when {
                    why != null -> why
                    field.computed -> "fx"
                    field.holderName != null -> "only “${field.holderName}”"
                    else -> null
                }
                item(field.name, onClick = { onPick(field) }, leadingIcon = menuIcon(fieldIcon(field)), trailingText = trailing, enabled = why == null, selected = selected(field))
            }
        }
    }
}

/** The operators the builder offers for [field] (D2 `operatorsFor`); the first is a new condition's. */
internal fun operatorsOf(field: FieldRef, state: DatabaseBlockState): List<ConditionOp> =
    state.registry?.let { operatorsFor(field, it) } ?: listOf(ConditionOp.IsEmpty, ConditionOp.IsNotEmpty)

/** A new condition on [field]: the kind's first operator; a date starts at "today". */
internal fun newCondition(field: CatalogueField, state: DatabaseBlockState): Condition {
    val op = operatorsOf(field.ref, state).first()
    return Condition(field.ref, op, if (op.takesValue) defaultOperand(field.kind) else Operand.None)
}

internal fun fieldName(field: FieldRef, state: DatabaseBlockState): String = state.catalogue.field(field)?.name ?: when (field) {
    FieldRef.Title -> "title"
    FieldRef.Tags -> "tags"
    is FieldRef.Shared -> field.name
    is FieldRef.Property -> state.registry?.let { registry -> columnLabel(field, state.activeQuery.sources, registry).name } ?: "removed property"
}

/** "status **is not** Done" (operator in `primary`, medium); a "this page" value reads "this page’s subjectTag". */
@Composable
internal fun conditionSummary(condition: Condition, state: DatabaseBlockState): androidx.compose.ui.text.AnnotatedString {
    val primary = MaterialTheme.colorScheme.primary
    val kind = state.catalogue.field(condition.field)?.kind ?: FieldKind.Text
    return buildAnnotatedString {
        append(fieldName(condition.field, state).lowercase().takeIf { condition.field == FieldRef.Title || condition.field == FieldRef.Tags } ?: fieldName(condition.field, state))
        append(" ")
        withStyle(SpanStyle(color = primary, fontWeight = FontWeight.Medium)) { append(condition.op.words(kind)) }
        val value = operandText(condition, state)
        if (value != null) {
            append(" ")
            append(value)
        }
    }
}

internal fun operandText(condition: Condition, state: DatabaseBlockState): String? = when (val operand = condition.operand) {
    Operand.None -> if (condition.op.takesValue) "…" else null
    is Operand.Literal -> literalText(operand.value, condition.field, state)
    Operand.Today -> "today"
    is Operand.ThisField -> "this page’s ${state.hostPage?.fields?.firstOrNull { it.first.ref == operand.field }?.first?.name ?: fieldName(operand.field, state)}"
}

/** A condition's value as the builder shows it. */
internal fun literalText(value: LangValue, field: FieldRef, state: DatabaseBlockState): String = when (value) {
    is LangValue.Text -> value.value.ifEmpty { "…" }
    is LangValue.Number -> numberText(value.value)
    is LangValue.Checkbox -> if (value.value) "Yes" else "No"
    is LangValue.Date -> io.hiki.app.properties.CalendarDate.parse(value.value)?.let(::formatDate) ?: value.value
    is LangValue.Choice -> state.catalogue.choiceLabel(field, value.choiceId) ?: value.label
    else -> "…"
}

// endregion

// region Summary line and notes

/**
 * The one-line summary of the setup under the views (ui-databases.md "Summary line"); clicking it (or Enter) opens the
 * settings dialog.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SummaryLine(state: DatabaseBlockState) {
    val view = state.activeView
    val query = state.activeQuery
    val colors = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(DatabaseMetrics.SummaryCorner)
    val style = MaterialTheme.typography.bodySmall.copy(fontSize = DatabaseMetrics.SummaryFontSize, lineHeight = DatabaseMetrics.SummaryLineHeight, color = colors.onSurfaceVariant)
    val focused by interactionSource.collectIsFocusedAsState()
    // The container is the hover / click area (min 32 dp); the content is centred in it (equal 4 dp padding, so a
    // wrapped summary keeps the same space above and below).
    Box(
        Modifier
            .testTag(DATABASE_SUMMARY_TAG)
            .bleed(DatabaseMetrics.SummaryOutset)
            .fillMaxWidth()
            .padding(bottom = 2.dp)
            .heightIn(min = DatabaseMetrics.SummaryMinHeight)
            .hoverLayer(interactionSource, shape)
            .then(if (focused && io.hiki.app.ui.focusVisible(interactionSource)) Modifier.innerRing(colors.primary, shape) else Modifier)
            .clickable(interactionSource, indication = null, role = Role.Button) { state.openSettings() },
        contentAlignment = Alignment.CenterStart,
    ) {
    FlowRow(
        Modifier
            .fillMaxWidth()
            .padding(start = DatabaseMetrics.SummaryPaddingSide, end = DatabaseMetrics.SummaryPaddingSide, top = DatabaseMetrics.SummaryPaddingVertical, bottom = DatabaseMetrics.SummaryPaddingVertical),
        horizontalArrangement = Arrangement.spacedBy(DatabaseMetrics.SummaryColumnGap),
        verticalArrangement = Arrangement.spacedBy(DatabaseMetrics.SummaryRowGap),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        val separator: @Composable () -> Unit = { Text("·", style = style.copy(color = colors.outline)) }
        if (query.sources.isEmpty() && !query.isTextOnly) {
            Text("No source yet: choose the types to show", style = style)
            return@FlowRow
        }
        query.sources.forEachIndexed { index, typeId ->
            val type = state.registry?.type(typeId)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Icon(typeIconOf(type?.icon), null, tint = colors.onSurfaceVariant, modifier = Modifier.size(DatabaseMetrics.SummaryIcon))
                Text(type?.name ?: "Removed type", style = style.copy(color = colors.onSurface, fontWeight = FontWeight.Medium))
            }
            if (index < query.sources.lastIndex) separator()
        }
        if (query.isTextOnly) {
            separator()
            if (query.error != null) {
                SummaryFlag(DatabaseSymbols.Error, "Formula error", style.copy(color = colors.error))
            } else {
                Text(query.text.replace('\n', ' '), style = style.copy(fontFamily = HikiFonts.monospace, fontSize = DatabaseMetrics.SummaryCodeFontSize, fontFeatureSettings = io.hiki.app.code.NoLigatures), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            return@FlowRow
        }
        if (query.conditions.isNotEmpty()) {
            separator()
            query.conditions.forEachIndexed { index, condition ->
                Text(conditionSummary(condition, state), style = style, maxLines = 1)
                if (index < query.conditions.lastIndex) Text("and", style = style)
            }
        }
        if (query.sorts.isNotEmpty()) {
            separator()
            SummaryFlag(DatabaseSymbols.SwapVert, query.sorts.joinToString(", ") { "${fieldName(it.field, state)} ${if (it.descending) "↓" else "↑"}" }, style)
        }
        // A board's columns come from its board options; the query's group is its swimlanes (ui-databases.md "View kinds").
        val boardColumns = view.board?.columns?.takeIf { view.kind == ViewKind.Board }?.let(::parseFieldKey)
        if (boardColumns != null) {
            separator()
            SummaryFlag(DatabaseSymbols.ViewKanban, "by ${fieldName(boardColumns, state)}", style)
        }
        val group = query.group
        if (group != null) {
            separator()
            val name = when (group) {
                GroupKey.Tags -> "tags"
                is GroupKey.Field -> fieldName(group.field, state)
                is GroupKey.MatchingPage -> state.registry?.type(group.typeId)?.name ?: "page"
            }
            SummaryFlag(DatabaseSymbols.Workspaces, if (view.kind == ViewKind.Board) "grouped by $name" else "by $name", style)
        }
        if (view.kind == ViewKind.Table && view.rowMode == RowMode.PerInstance) {
            separator()
            SummaryFlag(DatabaseSymbols.Segment, "one row per instance", style)
        }
        if (view.showIncomplete) {
            separator()
            SummaryFlag(DatabaseSymbols.Warning, "incomplete shown", style)
        }
    }
    }
}

@Composable
private fun SummaryFlag(icon: ImageVector, text: String, style: TextStyle) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Icon(icon, null, tint = style.color, modifier = Modifier.size(DatabaseMetrics.SummaryIcon))
        Text(text, style = style)
    }
}

/** A 2 dp ring inside the bounds (`outline-offset: -2px`). */
private fun Modifier.innerRing(color: Color, shape: androidx.compose.ui.graphics.Shape): Modifier = drawRing(color, shape)

internal fun Modifier.drawRing(color: Color, shape: androidx.compose.ui.graphics.Shape): Modifier = this.then(
    Modifier.drawWithContent {
        drawContent()
        val stroke = 2.dp.toPx()
        inset(stroke / 2f) {
            drawOutline(shape.createOutline(size, layoutDirection, this), color, style = androidx.compose.ui.graphics.drawscope.Stroke(stroke))
        }
    },
)

/** The notes under the body (ui-databases.md "Notes under the body"). */
@Composable
private fun Notes(state: DatabaseBlockState) {
    val result = state.result
    val colors = MaterialTheme.colorScheme
    val noteStyle = MaterialTheme.typography.bodySmall.copy(fontSize = DatabaseMetrics.NotesFontSize)
    @Composable
    fun Note(icon: ImageVector, tint: Color, text: String, tag: String, action: (@Composable () -> Unit)? = null) {
        Row(
            Modifier.fillMaxWidth().testTag(tag).padding(start = DatabaseMetrics.NotesPaddingStart, end = DatabaseMetrics.NotesPaddingEnd, top = DatabaseMetrics.NotesPaddingTop),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(icon, null, tint = tint, modifier = Modifier.size(DatabaseMetrics.NotesIcon))
            Text(text, style = noteStyle, color = colors.onSurfaceVariant, modifier = Modifier.weight(1f, fill = false))
            action?.invoke()
        }
    }
    // Pages that match everything but completeness (D4 `hiddenIncomplete`).
    val hidden = result.hiddenIncomplete
    if (hidden.isNotEmpty() && !state.activeView.showIncomplete) {
        val count = hidden.size
        Note(
            DatabaseSymbols.Warning, colors.error,
            "$count incomplete ${if (count == 1) "page" else "pages"} hidden (${hidden.joinToString(", ") { it.title.ifEmpty { "Untitled" } }})",
            DATABASE_HIDDEN_NOTE_TAG,
        ) { PropertiesTextButton("Show", onClick = { state.updateView { it.copy(showIncomplete = true) } }, height = 32.dp) }
    }
    // `this.x` the host page doesn't have (D2.3, `unboundThis`): nothing matches here.
    val unbound = result.unboundThis
    if (unbound.isNotEmpty()) {
        val host = state.hostPage?.title?.ifEmpty { "Untitled" } ?: "this page"
        Note(
            DatabaseSymbols.Info, colors.onSurfaceVariant,
            "This view filters on “this page”, but $host has no ${unbound.joinToString(", ")}, so nothing matches here.",
            DATABASE_THIS_NOTE_TAG,
        )
    }
    // Other warnings of the query (the unbound `this` ones are said above).
    for (warning in result.warnings.filter { warning -> unbound.none { "“$it”" in warning.message } }.distinctBy { it.message }) {
        Note(DatabaseSymbols.Info, colors.onSurfaceVariant, warning.message, DATABASE_WARNING_NOTE_TAG)
    }
}

/** Test tags of the notes under the body. */
const val DATABASE_HIDDEN_NOTE_TAG = "database-note-hidden"
const val DATABASE_THIS_NOTE_TAG = "database-note-this"
const val DATABASE_WARNING_NOTE_TAG = "database-note-warning"

// endregion

// region Height handle

/**
 * The height handle on the block's bottom edge (ui-databases.md "Height"): a 72 × 20 dp hit area overlapping the edge
 * by 10 dp, a 32 × 4 dp pill (40 dp and 80 % on hover or while dragging); shown while the block is hovered or the
 * handle focused, always on touch. Drag sets a fixed height; double-click or Enter resets; ↑ / ↓ change it by 40 dp.
 */
@Composable
private fun HeightHandle(state: DatabaseBlockState, visible: Boolean, modifier: Modifier) {
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val focused by interactionSource.collectIsFocusedAsState()
    var dragging by remember { mutableStateOf(false) }
    var touch by remember { mutableStateOf(false) }
    val active = hovered || dragging
    val spec = MaterialTheme.motionScheme.fastSpatialSpec<Dp>()
    val pillWidth by animateDpAsState(if (active) DatabaseMetrics.HandlePillWidthActive else DatabaseMetrics.HandlePillWidth, spec)
    val pillAlpha by animateFloatAsState(if (active) 0.8f else 0.4f, MaterialTheme.motionScheme.fastEffectsSpec())
    val shown = visible || focused || dragging || touch
    val alpha by animateFloatAsState(if (shown) 1f else 0f, MaterialTheme.motionScheme.fastEffectsSpec())
    val snackbars = LocalHikiSnackbars.current
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val viewConfiguration = LocalViewConfiguration.current
    // The last press's time, for a double-click (null: none yet; a clock may start near 0, as a test's does).
    var lastTap by remember { mutableStateOf<Long?>(null) }
    // No tooltip while the handle is held: a touch long press or the mouse hover would otherwise show it mid-drag.
    val tooltip = remember { TooltipHold() }
    // The block's `align(BottomCenter)` goes on a plain box around the tooltip: the tooltip wraps its anchor in boxes
    // of its own, so on the handle (or on the tooltip) it would align nothing and the handle would sit at the top.
    Box(modifier.offset(y = DatabaseMetrics.HandleOverlap)) {
        DatabaseTooltip("Drag to change the height · double-click to reset", tooltip) {
            Box(
                Modifier
                    .size(DatabaseMetrics.HandleHitWidth, DatabaseMetrics.HandleHitHeight)
                    .testTag(DATABASE_HEIGHT_HANDLE_TAG)
                    .semantics { role = Role.Button; contentDescription = "Database height" }
                    .hoverable(interactionSource)
                    .focusable(interactionSource = interactionSource)
                    .onKeyEvent { event ->
                        if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                        when (event.key) {
                            Key.Enter, Key.NumPadEnter -> { resetHeight(state, snackbars, scope); true }
                            Key.DirectionUp, Key.DirectionDown -> {
                                val current = (state.config.height as? BlockHeight.Fixed)?.px ?: with(density) { state.gridHeightPx.toDp().value.roundToInt() }
                                val step = if (event.key == Key.DirectionUp) -DatabaseDefaults.HeightKeyStep else DatabaseDefaults.HeightKeyStep
                                state.setHeight(BlockHeight.Fixed((current + step).clampTo(DatabaseDefaults.MinHeight..DatabaseDefaults.MaxHeight)))
                                true
                            }
                            else -> false
                        }
                    }
                    .pointerInput(state) {
                        awaitEachGesture {
                            val down = awaitFirstDown(pass = PointerEventPass.Initial)
                            touch = down.type == PointerType.Touch
                            val now = down.uptimeMillis
                            val previous = lastTap
                            if (previous != null && now - previous < viewConfiguration.doubleTapTimeoutMillis) {
                                lastTap = null
                                down.consume()
                                resetHeight(state, snackbars, scope)
                                return@awaitEachGesture
                            }
                            lastTap = now
                            tooltip.held = true
                            val threshold = DatabaseMetrics.HandleDragThreshold.toPx()
                            val startHeight = state.gridHeightPx
                            var moved = false
                            // The pointer's travel since the press. The handle sits on the block's bottom edge, so it
                            // moves with every height it sets: a change's `position` is in the handle's coordinates
                            // *now*, and `position - down.position` would subtract the handle's own movement and feed
                            // it back (each frame undoing the last one, also on the synthetic moves after a relayout
                            // while held still). `position - previousPosition` are both mapped through the current
                            // coordinates, so their sum is the pointer's travel on screen, whatever the handle did.
                            var travel = 0f
                            try {
                                while (true) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                    if (!change.pressed) break
                                    travel += change.position.y - change.previousPosition.y
                                    if (!moved && kotlin.math.abs(travel) > threshold) {
                                        moved = true
                                        dragging = true
                                        // The drag edits a draft; its end writes the height once (one undo step).
                                        state.beginDraft()
                                    }
                                    if (moved) {
                                        change.consume()
                                        val heightDp = ((startHeight + travel) / density.density).roundToInt()
                                        state.setHeight(BlockHeight.Fixed(heightDp.clampTo(DatabaseDefaults.MinHeight..DatabaseDefaults.MaxHeight)))
                                    }
                                }
                            } finally {
                                tooltip.held = false
                                dragging = false
                                if (moved) state.endLiveEdit("Resize database")
                            }
                        }
                    }
                    .graphicsAlpha(alpha),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .size(pillWidth, DatabaseMetrics.HandlePillHeight)
                        .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = pillAlpha), RoundedCornerShape(2.dp))
                        .then(if (focused && io.hiki.app.ui.focusVisible(interactionSource)) Modifier.drawRing(MaterialTheme.colorScheme.primary, RoundedCornerShape(2.dp)) else Modifier),
                )
            }
        }
    }
}

private fun Modifier.graphicsAlpha(alpha: Float): Modifier = this.graphicsLayer { this.alpha = alpha }

internal fun resetHeight(state: DatabaseBlockState, snackbars: io.hiki.app.ui.snackbar.HikiSnackbars?, scope: kotlinx.coroutines.CoroutineScope) {
    state.setHeight(BlockHeight.Fit)
    scope.launch { snackbars?.show("Height reset: up to half the screen", null, SnackbarDuration.Short) }
}

// endregion
