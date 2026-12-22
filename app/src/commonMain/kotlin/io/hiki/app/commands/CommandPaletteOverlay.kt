package io.hiki.app.commands

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.background
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.SearchSymbols
import io.hiki.app.search.HighlightedText
import io.hiki.app.search.LeadingButton
import io.hiki.app.search.MessageLine
import io.hiki.app.search.PointerTracker
import io.hiki.app.search.SearchListItem
import io.hiki.app.search.SearchMetrics
import io.hiki.app.search.SearchScrollbar
import io.hiki.app.search.SectionHeader
import io.hiki.app.search.blockingTap
import io.hiki.app.search.rememberEntry
import io.hiki.app.search.scrollIntoView
import io.hiki.app.search.tapWithoutFocus
import io.hiki.app.shell.ShellShortcut
import io.hiki.app.shell.shellShortcutFor
import io.hiki.app.sidebar.InputKind
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/** Test tags of the command palette (desktop UI tests). */
object CommandPaletteTestTags {
    const val FIELD = "command-palette-field"
    const val BAR = "command-palette-bar"
    const val RESULTS = "command-palette-results"
    const val SCRIM = "command-palette-scrim"

    fun command(id: String): String = "command-palette-command-$id"
}

/** The palette's own measurement; everything else is search's ([SearchMetrics]). */
private object PaletteMetrics {
    /** Between the label and the shortcut ("Ctrl+Z"). */
    val ShortcutGap: Dp = 12.dp
}

/**
 * The command palette (Ctrl+/, or `>` typed first in search): search's scrim, bar and joined results (ui-search.md),
 * listing actions instead of pages. Enter or a click runs the selected command through [onRun] (the shell closes the
 * palette first, then runs it); [onDismiss] closes without running (Esc, the scrim, `arrow_back`, Ctrl+/);
 * Backspace in the empty field goes to page search ([onSwitchToSearch]), as deleting VS Code's `>` does.
 */
@Composable
fun CommandPaletteOverlay(
    state: CommandPaletteState,
    commands: List<PaletteCommand>,
    /** Touch hides the shortcut labels, as search hides its Tab cap. */
    inputKind: InputKind,
    onRun: (PaletteCommand) -> Unit,
    onDismiss: () -> Unit,
    onSwitchToSearch: () -> Unit,
    /** Ctrl+/, Ctrl+K and the other shell shortcuts typed in the field on platforms without a window-level key hook. */
    onShellShortcut: (ShellShortcut) -> Boolean = { false },
) {
    val motionScheme = MaterialTheme.motionScheme
    val transition = updateTransition(state.isOpen, label = "command palette")
    // Closed, only the text field stays composed (zero-sized, clipped, without semantics), so opening can focus it at
    // once and the first keys typed after Ctrl+/ land in it, not in the editor.
    val isVisible = transition.currentState || transition.targetState

    // The rows follow the query and the commands the shell offers right now.
    val currentCommands by rememberUpdatedState(commands)
    if (isVisible) LaunchedEffect(state) {
        snapshotFlow { buildPaletteList(currentCommands, state.query.text.toString()) }
            .distinctUntilChanged()
            .collect { items -> state.showItems(items) }
    }
    LaunchedEffect(state) {
        snapshotFlow { state.query.text.toString() }.distinctUntilChanged().drop(1).collect { state.onQueryChanged() }
    }

    val isDark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val scrimAlpha by transition.animateFloat(transitionSpec = { motionScheme.fastEffectsSpec() }, label = "scrim") { open ->
        if (!open) 0f else if (isDark) SearchMetrics.DarkScrimAlpha else SearchMetrics.LightScrimAlpha
    }
    val closingAlpha by transition.animateFloat(
        transitionSpec = { if (targetState) snap() else motionScheme.fastEffectsSpec() },
        label = "closing alpha",
    ) { open -> if (open) 1f else 0f }
    val closingProgress by transition.animateFloat(
        transitionSpec = { if (targetState) snap() else motionScheme.fastSpatialSpec() },
        label = "closing transform",
    ) { open -> if (open) 0f else 1f }

    fun runSelected() {
        state.selectedCommand?.takeIf { it.disabledReason == null }?.let(onRun)
    }

    Box(if (isVisible) Modifier.fillMaxSize() else Modifier.size(0.dp).clipToBounds().clearAndSetSemantics { }) {
        if (isVisible) {
            Box(
                Modifier
                    .fillMaxSize()
                    .testTag(CommandPaletteTestTags.SCRIM)
                    .graphicsLayer { alpha = scrimAlpha }
                    .background(Color.Black)
                    .then(if (state.isOpen) Modifier.blockingTap(onDismiss) else Modifier),
            )
        }
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val width = minOf(SearchMetrics.MaxWidth, maxWidth - SearchMetrics.SideMargin * 2).coerceAtLeast(0.dp)
            val top = if (maxWidth < SearchMetrics.NarrowWindowWidth) SearchMetrics.NarrowTop else SearchMetrics.Top
            val maxScrollHeight = minOf(SearchMetrics.MaxScrollHeight, maxHeight - SearchMetrics.ScrollHeightReserve)
                .coerceAtLeast(SearchMetrics.RowMinHeight)
            Column(
                Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = top)
                    .width(width)
                    .graphicsLayer {
                        alpha = closingAlpha
                        val scale = 1f - (1f - SearchMetrics.ClosedScale) * closingProgress
                        scaleX = scale
                        scaleY = scale
                        translationY = SearchMetrics.ClosedOffset.toPx() * closingProgress
                        transformOrigin = TransformOrigin(0.5f, 0f)
                    },
            ) {
                PaletteBar(state, attached = state.items.isNotEmpty(), onDismiss, onSwitchToSearch, ::runSelected, onShellShortcut)
                if (isVisible) {
                    Spacer(Modifier.height(SearchMetrics.Gap))
                    PaletteResults(state, maxScrollHeight, showsShortcuts = inputKind == InputKind.Pointer, onRun)
                }
            }
        }
    }
}

@Composable
private fun PaletteBar(
    state: CommandPaletteState,
    attached: Boolean,
    onDismiss: () -> Unit,
    onSwitchToSearch: () -> Unit,
    onRunSelected: () -> Unit,
    onShellShortcut: (ShellShortcut) -> Boolean,
) {
    val colorScheme = MaterialTheme.colorScheme
    val motionScheme = MaterialTheme.motionScheme
    val (entryAlpha, entryScale) = rememberEntry(state.openCount, plays = true, delayMillis = 0, startScale = SearchMetrics.BarStartScale)
    val bottomCorner by animateDpAsState(
        targetValue = if (attached) SearchMetrics.InnerCorner else SearchMetrics.OuterCorner,
        animationSpec = motionScheme.fastSpatialSpec(),
    )
    val barShape = RoundedCornerShape(SearchMetrics.OuterCorner, SearchMetrics.OuterCorner, bottomCorner.coerceAtLeast(0.dp), bottomCorner.coerceAtLeast(0.dp))
    LaunchedEffect(state.openCount) { if (state.isOpen) state.focusField() }

    CompositionLocalProvider(LocalContentColor provides colorScheme.onPrimaryContainer) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(SearchMetrics.BarHeight)
                .testTag(CommandPaletteTestTags.BAR)
                .graphicsLayer {
                    alpha = entryAlpha.value
                    scaleX = entryScale.value
                    scaleY = entryScale.value
                    transformOrigin = TransformOrigin(0.5f, 1f)
                }
                .background(colorScheme.primaryContainer, barShape)
                .padding(start = SearchMetrics.LeadingButtonStart, end = SearchMetrics.BarInset),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LeadingButton(
                isClearing = state.query.text.isNotEmpty(),
                onClose = onDismiss,
                onClear = { state.clearQuery() },
                subject = "commands",
            )
            Spacer(Modifier.width(SearchMetrics.BarItemGap))
            BasicTextField(
                state = state.query,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .testTag(CommandPaletteTestTags.FIELD)
                    .focusRequester(state.fieldFocusRequester)
                    .focusProperties { canFocus = state.isOpen }
                    .onPreviewKeyEvent { event ->
                        if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        shellShortcutFor(event)?.let { shortcut -> return@onPreviewKeyEvent onShellShortcut(shortcut) }
                        when (event.key) {
                            Key.Escape -> onDismiss()
                            Key.DirectionDown -> state.moveSelection(1)
                            Key.DirectionUp -> state.moveSelection(-1)
                            Key.Enter, Key.NumPadEnter -> onRunSelected()
                            // No scopes to cycle; Tab still never leaves the field while the palette is open.
                            Key.Tab -> Unit
                            Key.Backspace -> if (state.query.text.isEmpty()) onSwitchToSearch() else return@onPreviewKeyEvent false
                            else -> return@onPreviewKeyEvent false
                        }
                        true
                    },
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = colorScheme.onPrimaryContainer),
                cursorBrush = SolidColor(colorScheme.primary),
                lineLimits = TextFieldLineLimits.SingleLine,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                onKeyboardAction = KeyboardActionHandler { onRunSelected() },
                decorator = { innerField ->
                    Box(Modifier.fillMaxHeight(), contentAlignment = Alignment.CenterStart) {
                        if (state.query.text.isEmpty()) {
                            Text(
                                text = "Run a command",
                                style = MaterialTheme.typography.bodyLarge,
                                color = colorScheme.onPrimaryContainer.copy(alpha = SearchMetrics.PlaceholderAlpha),
                                maxLines = 1,
                            )
                        }
                        innerField()
                    }
                },
            )
        }
    }
}

@Composable
private fun PaletteResults(state: CommandPaletteState, maxScrollHeight: Dp, showsShortcuts: Boolean, onRun: (PaletteCommand) -> Unit) {
    val colorScheme = MaterialTheme.colorScheme
    val motionScheme = MaterialTheme.motionScheme
    val density = LocalDensity.current
    val listState = rememberLazyListState()
    val openCount = state.openCount
    // As search: the results start 60 ms after the bar, fade in and unroll downwards.
    val resultsAlpha = remember(openCount) { Animatable(0f) }
    val unroll = remember(openCount) { Animatable(0f) }
    LaunchedEffect(openCount) {
        listState.scrollToItem(0)
        delay(SearchMetrics.ResultsDelayMillis)
        launch { resultsAlpha.animateTo(1f, motionScheme.fastEffectsSpec()) }
        unroll.animateTo(1f, motionScheme.defaultSpatialSpec())
    }
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }.collect { scrolling -> if (scrolling) state.onUserScroll() }
    }
    LaunchedEffect(state.keyboardSelectionCount) {
        if (state.keyboardSelectionCount == 0) return@LaunchedEffect
        withFrameNanos { }
        scrollIntoView(listState, state.selectedItemIndex, isFirstRow = state.selectedIndex == 0)
    }
    val pointer = remember { PointerTracker() }

    val outerCorner = with(density) { SearchMetrics.OuterCorner.toPx() }
    val innerCorner = with(density) { SearchMetrics.InnerCorner.toPx() }
    val shape = RoundedCornerShape(SearchMetrics.InnerCorner, SearchMetrics.InnerCorner, SearchMetrics.OuterCorner, SearchMetrics.OuterCorner)
    Box(
        Modifier
            .fillMaxWidth()
            .testTag(CommandPaletteTestTags.RESULTS)
            .graphicsLayer { alpha = resultsAlpha.value }
            .drawWithContent {
                val visibleHeight = (size.height * unroll.value).coerceAtLeast(0f)
                val clip = Path().apply {
                    addRoundRect(
                        RoundRect(
                            left = 0f,
                            top = 0f,
                            right = size.width,
                            bottom = visibleHeight,
                            topLeftCornerRadius = CornerRadius(innerCorner),
                            topRightCornerRadius = CornerRadius(innerCorner),
                            bottomRightCornerRadius = CornerRadius(outerCorner),
                            bottomLeftCornerRadius = CornerRadius(outerCorner),
                        ),
                    )
                }
                clipPath(clip) { this@drawWithContent.drawContent() }
            }
            .background(colorScheme.surfaceContainer, shape)
            .pointerInput(pointer) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val position = event.changes.firstOrNull()?.position ?: continue
                        pointer.moved = event.type == PointerEventType.Move && position != pointer.lastPosition
                        pointer.lastPosition = position
                    }
                }
            },
    ) {
        CompositionLocalProvider(LocalContentColor provides colorScheme.onSurface) {
            Box(Modifier.padding(SearchMetrics.ResultsPadding)) {
                val scrollShape = RoundedCornerShape(
                    topStart = (SearchMetrics.InnerCorner - SearchMetrics.ResultsPadding).coerceAtLeast(0.dp),
                    topEnd = (SearchMetrics.InnerCorner - SearchMetrics.ResultsPadding).coerceAtLeast(0.dp),
                    bottomEnd = SearchMetrics.OuterCorner - SearchMetrics.ResultsPadding,
                    bottomStart = SearchMetrics.OuterCorner - SearchMetrics.ResultsPadding,
                )
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxWidth().heightIn(max = maxScrollHeight).clip(scrollShape),
                ) {
                    val commandIndexByItem = HashMap<Int, Int>()
                    var commandCount = 0
                    state.items.forEachIndexed { itemIndex, item -> if (item is PaletteListItem.Command) commandIndexByItem[itemIndex] = commandCount++ }
                    itemsIndexed(state.items, key = { _, item -> item.key }) { itemIndex, item ->
                        val isAfterRow = item is PaletteListItem.Command && state.items.getOrNull(itemIndex - 1) is PaletteListItem.Command
                        val (entryAlpha, entryScale) = rememberEntry(
                            openCount = openCount,
                            plays = state.isEntering,
                            delayMillis = SearchMetrics.RowsDelayMillis + SearchMetrics.RowStaggerMillis * itemIndex,
                            startScale = SearchMetrics.RowStartScale,
                        )
                        Box(
                            Modifier
                                .padding(top = if (isAfterRow) SearchMetrics.RowGap else 0.dp)
                                .graphicsLayer {
                                    alpha = entryAlpha.value
                                    scaleX = entryScale.value
                                    scaleY = entryScale.value
                                    transformOrigin = TransformOrigin(0.5f, 0f)
                                },
                        ) {
                            when (item) {
                                is PaletteListItem.Header -> SectionHeader(SearchListItem.Header(item.label, item.count))
                                is PaletteListItem.Message -> MessageLine(item.text)
                                is PaletteListItem.Command -> {
                                    val commandIndex = commandIndexByItem[itemIndex] ?: 0
                                    CommandRow(
                                        row = item,
                                        isSelected = commandIndex == state.selectedIndex,
                                        showsShortcut = showsShortcuts,
                                        onPointerMoved = { if (pointer.moved) state.selectByPointer(commandIndex) },
                                        onClick = { onRun(item.command) },
                                    )
                                }
                            }
                        }
                    }
                }
            }
            SearchScrollbar(listState, modifier = Modifier.matchParentSize())
        }
    }
}

/**
 * A command: search's row (selection, hover, corners, return icon) on one line — the icon, the label with the matched
 * characters highlighted and the shortcut, if any, before the return icon.
 */
@Composable
private fun CommandRow(row: PaletteListItem.Command, isSelected: Boolean, showsShortcut: Boolean, onPointerMoved: () -> Unit, onClick: () -> Unit) {
    val colorScheme = MaterialTheme.colorScheme
    val motionScheme = MaterialTheme.motionScheme
    val interactionSource = remember { MutableInteractionSource() }
    val isHovered by interactionSource.collectIsHoveredAsState()
    val corner by animateDpAsState(if (isSelected) SearchMetrics.SelectedRowCorner else SearchMetrics.RowCorner, motionScheme.fastSpatialSpec())
    val container by animateColorAsState(
        targetValue = when {
            isSelected -> colorScheme.secondaryContainer
            isHovered -> colorScheme.onSurface.copy(alpha = SearchMetrics.StateLayerAlpha)
            else -> colorScheme.onSurface.copy(alpha = 0f)
        },
        animationSpec = motionScheme.fastEffectsSpec(),
    )
    val content by animateColorAsState(if (isSelected) colorScheme.onSecondaryContainer else colorScheme.onSurface, motionScheme.fastEffectsSpec())
    val returnAlpha by animateFloatAsState(if (isSelected) SearchMetrics.SelectedReturnAlpha else 0f, motionScheme.fastEffectsSpec())
    val secondary = if (isSelected) content.copy(alpha = SearchMetrics.SelectedSecondaryAlpha) else colorScheme.onSurfaceVariant
    val command = row.command
    // guest-accounts.md §13 ★D4: a command that can't run now is listed disabled, its reason under the label.
    val reason = command.disabledReason
    val enabledAlpha = if (reason == null) 1f else 0.38f
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = SearchMetrics.RowMinHeight)
            .background(container, RoundedCornerShape(corner.coerceAtLeast(0.dp)))
            .hoverable(interactionSource)
            .pointerInput(onPointerMoved) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        if (event.type == PointerEventType.Move) onPointerMoved()
                    }
                }
            }
            .pointerInput(onClick, reason) { if (reason == null) tapWithoutFocus(onClick) }
            .semantics(mergeDescendants = true) {
                role = Role.Button
                selected = isSelected
                if (reason != null) disabled() else onClick { onClick(); true }
            }
            .testTag(CommandPaletteTestTags.command(command.id))
            .padding(horizontal = SearchMetrics.RowHorizontalPadding, vertical = SearchMetrics.RowVerticalPadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = command.icon,
            contentDescription = null,
            tint = if (isSelected) content else colorScheme.onSurfaceVariant,
            modifier = Modifier.size(SearchMetrics.RowIconSize).graphicsLayer { alpha = enabledAlpha },
        )
        Spacer(Modifier.width(SearchMetrics.RowIconGap))
        Column(Modifier.weight(1f)) {
            Box(Modifier.graphicsLayer { alpha = enabledAlpha }) {
                HighlightedText(
                    text = command.label,
                    highlights = row.labelHighlights,
                    style = MaterialTheme.typography.bodyLarge,
                    color = content,
                    highlightColor = if (isSelected) null else colorScheme.primary,
                    underline = isSelected,
                    underlineColor = content,
                )
            }
            if (reason != null) {
                Text(reason, style = MaterialTheme.typography.bodyMedium, color = secondary, modifier = Modifier.testTag(CommandPaletteTestTags.command(command.id) + "-reason"))
            }
        }
        if (showsShortcut && command.shortcut != null) {
            Spacer(Modifier.width(PaletteMetrics.ShortcutGap))
            Text(command.shortcut, style = MaterialTheme.typography.labelLarge, color = secondary, maxLines = 1)
        }
        Spacer(Modifier.width(SearchMetrics.RowIconGap))
        Icon(
            imageVector = SearchSymbols.KeyboardReturn,
            contentDescription = null,
            tint = content,
            modifier = Modifier.size(SearchMetrics.ReturnIconSize).graphicsLayer { alpha = returnAlpha },
        )
    }
}
