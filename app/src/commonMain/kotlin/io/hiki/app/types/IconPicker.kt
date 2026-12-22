package io.hiki.app.types

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import io.hiki.app.icons.PropertySymbols
import io.hiki.app.properties.BelowAnchorWithGap
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.properties.typeIcon
import io.hiki.app.search.SearchScrollbar
import io.hiki.app.ui.LocalInputModality
import io.hiki.app.ui.trackInputModality
import kotlinx.coroutines.launch

/** One line of the picker's scrolling body: a section title or a row of up to 8 cells. */
private sealed interface PickerLine {
    val key: String

    data class Title(val text: String) : PickerLine {
        override val key: String get() = "title:$text"
    }

    /** [firstCell]: the index of the row's first icon among all cells (for the arrow keys). */
    data class Cells(val sectionIndex: Int, val rowIndex: Int, val icons: List<String>, val firstCell: Int, val topPadding: Boolean) : PickerLine {
        override val key: String get() = "cells:$sectionIndex:$rowIndex"
    }
}

/**
 * The icon picker (spec "Icon picker"): a popover under the icon button (376 dp, `surfaceContainerHigh`, 16 dp corners,
 * level 3), "Search icons" focused on open, the 8-column grid in a 296 dp body with the search overlay's scrollbar,
 * and the count. ↑/↓/←/→ move, Enter picks, Esc closes; picking sets the icon and closes.
 */
@Composable
internal fun IconPicker(typeName: String, current: String?, onPick: (String) -> Unit, onDismiss: () -> Unit) {
    val gap = with(LocalDensity.current) { TypeMetrics.PopupGap.roundToPx() }
    Popup(
        popupPositionProvider = remember(gap) { BelowAnchorWithGap(gap) },
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true),
    ) {
        // A popup gets its input apart from the window: its presses and keys decide focus-visible too.
        Box(Modifier.trackInputModality(LocalInputModality.current)) {
            IconPickerCard(typeName, current, onPick, onDismiss)
        }
    }
}

/** The picker's card, without its popup (screenshots). */
@Composable
internal fun IconPickerCard(typeName: String, current: String?, onPick: (String) -> Unit, onDismiss: () -> Unit) {
    val colorScheme = MaterialTheme.colorScheme
    val motionScheme = MaterialTheme.motionScheme
    val reducedMotion = LocalReducedMotion.current
    val searchState = rememberTextFieldState()
    val query = searchState.text.toString()
    val content = remember(query, typeName) { iconPickerContent(query, typeName) }
    val lines = remember(content) { pickerLines(content) }
    val cells = remember(content) { content.cells }
    var active by remember(content) { mutableIntStateOf(0) }
    val listState = rememberLazyListState()
    val coroutineScope = rememberCoroutineScope()
    LaunchedEffect(content) { listState.scrollToItem(0) }
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        withFrameNanos { }
        focusRequester.requestFocus()
    }
    // `pop`: scale 0.92 → 1 and fade in, from the top left (fast spatial).
    val scale = remember { Animatable(if (reducedMotion) 1f else TypeMetrics.PopupStartScale) }
    val alpha = remember { Animatable(if (reducedMotion) 1f else 0f) }
    LaunchedEffect(Unit) {
        if (reducedMotion) return@LaunchedEffect
        launch { alpha.animateTo(1f, motionScheme.fastEffectsSpec()) }
        scale.animateTo(1f, motionScheme.fastSpatialSpec())
    }
    fun moveTo(target: Int) {
        if (cells.isEmpty()) return
        active = target.coerceIn(0, cells.lastIndex)
        val lineIndex = lines.indexOfFirst { it is PickerLine.Cells && active in it.firstCell until it.firstCell + it.icons.size }
        if (lineIndex >= 0) coroutineScope.launch { scrollNearest(listState, lineIndex) }
    }
    Surface(
        color = colorScheme.surfaceContainerHigh,
        contentColor = colorScheme.onSurface,
        shape = RoundedCornerShape(TypeMetrics.PickerCorner),
        shadowElevation = TypeMetrics.PickerElevation,
        modifier = Modifier
            .width(TypeMetrics.PickerWidth)
            .graphicsLayer {
                scaleX = scale.value
                scaleY = scale.value
                this.alpha = alpha.value
                transformOrigin = TransformOrigin(0f, 0f)
            }
            .testTag(TypesTestTags.ICON_PICKER),
    ) {
        Column(Modifier.padding(start = TypeMetrics.PickerPadding, end = TypeMetrics.PickerPadding, top = TypeMetrics.PickerPadding, bottom = TypeMetrics.PickerPaddingBottom)) {
            BasicTextField(
                state = searchState,
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = colorScheme.onSurface),
                cursorBrush = SolidColor(colorScheme.primary),
                lineLimits = TextFieldLineLimits.SingleLine,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(TypeMetrics.PickerSearchHeight)
                    .focusRequester(focusRequester)
                    .testTag(TypesTestTags.ICON_SEARCH)
                    .onPreviewKeyEvent { event ->
                        if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when (event.key) {
                            Key.DirectionRight -> moveTo(active + 1)
                            Key.DirectionLeft -> moveTo(active - 1)
                            Key.DirectionDown -> moveTo(verticalTarget(lines, active, down = true))
                            Key.DirectionUp -> moveTo(verticalTarget(lines, active, down = false))
                            Key.Enter, Key.NumPadEnter -> cells.getOrNull(active)?.let(onPick)
                            Key.Escape -> onDismiss()
                            else -> return@onPreviewKeyEvent false
                        }
                        true
                    },
                decorator = { innerTextField ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .background(colorScheme.surfaceContainerHighest, RoundedCornerShape(TypeMetrics.PickerSearchHeight / 2))
                            .padding(horizontal = TypeMetrics.PickerSearchPadding),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(TypeMetrics.PickerSearchGap),
                    ) {
                        Icon(PropertySymbols.Search, null, tint = colorScheme.onSurfaceVariant, modifier = Modifier.size(TypeMetrics.PickerSearchIcon))
                        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                            if (searchState.text.isEmpty()) Text("Search icons", style = MaterialTheme.typography.bodyLarge, color = colorScheme.onSurfaceVariant, maxLines = 1)
                            innerTextField()
                        }
                    }
                },
            )
            Box(Modifier.padding(top = TypeMetrics.PickerScrollTop).fillMaxWidth().height(TypeMetrics.PickerBodyHeight)) {
                if (cells.isEmpty()) {
                    Text(
                        noIconMatch(query.trim()),
                        style = MaterialTheme.typography.bodyMedium,
                        color = colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = TypeMetrics.PickerEmptyPaddingHorizontal, vertical = TypeMetrics.PickerEmptyPaddingVertical),
                    )
                } else {
                    LazyColumn(state = listState, modifier = Modifier.fillMaxWidth().heightIn(max = TypeMetrics.PickerBodyHeight)) {
                        items(lines, key = { it.key }) { line ->
                            when (line) {
                                is PickerLine.Title -> Text(
                                    line.text,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    modifier = Modifier.padding(
                                        start = TypeMetrics.PickerSectionPaddingHorizontal,
                                        end = TypeMetrics.PickerSectionPaddingHorizontal,
                                        top = TypeMetrics.PickerSectionPaddingTop,
                                        bottom = TypeMetrics.PickerSectionPaddingBottom,
                                    ),
                                )
                                is PickerLine.Cells -> CellRow(line, current = current, active = active, onPick = onPick)
                            }
                        }
                    }
                    // Over the body, its thumb in the picker's padding (`.ip-scroll .thumb{right:-10px}`).
                    SearchScrollbar(
                        listState = listState,
                        thumbColor = colorScheme.onSurface,
                        trackTopInset = TypeMetrics.PickerScrollbarInset,
                        trackBottomInset = TypeMetrics.PickerScrollbarInset,
                        modifier = Modifier.matchParentSize().offset(x = TypeMetrics.PickerScrollbarOffset),
                    )
                }
            }
            Row(
                Modifier.fillMaxWidth().heightIn(min = TypeMetrics.PickerFootMinHeight).padding(top = TypeMetrics.PickerFootTop),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(content.countText, style = MaterialTheme.typography.bodySmall, color = colorScheme.onSurfaceVariant)
                Text("Material Symbols", style = MaterialTheme.typography.bodySmall, color = colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** Scrolls the least distance that shows line [index] whole ("nearest"). */
private suspend fun scrollNearest(listState: LazyListState, index: Int) {
    val info = listState.layoutInfo
    val item = info.visibleItemsInfo.firstOrNull { it.index == index }
    when {
        item == null -> listState.scrollToItem(index)
        item.offset < info.viewportStartOffset -> listState.scrollBy((item.offset - info.viewportStartOffset).toFloat())
        item.offset + item.size > info.viewportEndOffset -> listState.scrollBy((item.offset + item.size - info.viewportEndOffset).toFloat())
    }
}

/** The sections as lines: a title, then rows of 8. */
private fun pickerLines(content: IconPickerContent): List<PickerLine> {
    val lines = ArrayList<PickerLine>()
    var cellIndex = 0
    content.sections.forEachIndexed { sectionIndex, section ->
        if (section.title != null) lines += PickerLine.Title(section.title)
        section.icons.chunked(TypeMetrics.PickerColumns).forEachIndexed { rowIndex, icons ->
            // Without a title (the query's matches) the grid starts 4 dp lower (`padding-top:4px`).
            lines += PickerLine.Cells(sectionIndex, rowIndex, icons, cellIndex, topPadding = section.title == null && rowIndex == 0)
            cellIndex += icons.size
        }
    }
    return lines
}

/** ↑/↓: the same column in the row above or below (across sections), clamped to that row's length. */
private fun verticalTarget(lines: List<PickerLine>, active: Int, down: Boolean): Int {
    val rows = lines.filterIsInstance<PickerLine.Cells>()
    val rowIndex = rows.indexOfFirst { active in it.firstCell until it.firstCell + it.icons.size }
    if (rowIndex < 0) return active
    val column = active - rows[rowIndex].firstCell
    val target = rows.getOrNull(if (down) rowIndex + 1 else rowIndex - 1) ?: return active
    return target.firstCell + column.coerceAtMost(target.icons.lastIndex)
}

/** 8 cells of 40 dp spread across the width (`justify-content: space-between`), 4 dp between rows. */
@Composable
private fun CellRow(line: PickerLine.Cells, current: String?, active: Int, onPick: (String) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(top = if (line.topPadding) TypeMetrics.PickerQueryTop else 0.dp, bottom = TypeMetrics.PickerRowGap),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        for (columnIndex in 0 until TypeMetrics.PickerColumns) {
            val icon = line.icons.getOrNull(columnIndex)
            if (icon == null) {
                Box(Modifier.size(TypeMetrics.PickerCell))
            } else {
                IconCell(icon, isCurrent = icon == current, isActive = line.firstCell + columnIndex == active) { onPick(icon) }
            }
        }
    }
}

/** A 40 dp cell (12 dp corners): hover or the keyboard's active cell 8 %, the current icon `secondaryContainer`. */
@Composable
private fun IconCell(icon: String, isCurrent: Boolean, isActive: Boolean, onClick: () -> Unit) {
    val colorScheme = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val shape = RoundedCornerShape(TypeMetrics.PickerCellCorner)
    val (container, content) = when {
        isCurrent -> colorScheme.secondaryContainer to colorScheme.onSecondaryContainer
        hovered || isActive -> colorScheme.onSurface.copy(alpha = 0.08f) to colorScheme.onSurface
        else -> colorScheme.onSurface.copy(alpha = 0f) to colorScheme.onSurfaceVariant
    }
    Box(
        Modifier
            .size(TypeMetrics.PickerCell)
            .background(container, shape)
            .hoverable(interactionSource)
            .clickable(interactionSource, indication = null, role = Role.Button, onClick = onClick)
            .semantics {
                contentDescription = icon.replace('_', ' ')
                selected = isCurrent
            }
            .testTag(TypesTestTags.iconCell(icon)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(typeIcon(icon), null, tint = content, modifier = Modifier.size(TypeMetrics.PickerCellIcon))
    }
}
