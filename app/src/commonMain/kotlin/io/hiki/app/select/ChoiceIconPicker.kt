package io.hiki.app.select

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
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
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import io.hiki.app.icons.PropertySymbols
import io.hiki.app.icons.TypeSymbols
import io.hiki.app.properties.BelowAnchorWithGap
import io.hiki.app.types.iconMatches
import kotlinx.coroutines.launch

/** Test tags of the choice editor and its pickers. */
object SelectTestTags {
    const val ICON_PICKER = "choice-icon-picker"
    const val SHEET = "choice-picker-sheet"
    const val ICON_SEARCH = "choice-icon-search"
    const val PALETTE = "choice-palette"
    const val CUSTOM_COLOR = "choice-custom-color"
    const val HUE_SLIDER = "choice-hue-slider"
    fun cell(glyph: String) = "choice-icon-cell-$glyph"
    fun tab(name: String) = "choice-icon-tab-$name"
    fun swatch(color: String?) = "choice-swatch-${color ?: "none"}"
    fun chip(label: String) = "choice-chip-$label"
    fun colorButton(label: String) = "choice-color-$label"
    fun iconButton(label: String) = "choice-icon-$label"
}

private object PickerMetrics {
    val Width = 376.dp
    val Padding = 12.dp
    val Corner = 16.dp
    val Elevation = 3.dp
    val SearchHeight = 48.dp
    val BodyHeight = 296.dp
    val Cell = 40.dp
    val CellCorner = 12.dp
    const val COLUMNS = 8
}

/** Which half of the picker shows (ui-select.md "Emoji + Icons"). */
enum class IconTab { Emoji, Icons }

/**
 * The choice icon picker (ui-select.md "Emoji picker"): the type icon picker's popover with "Emoji | Icons" tabs,
 * search, Recent and the emoji sections (or the curated Material Symbols), and "Remove icon" when there is one.
 * [onPick] gets an emoji or a symbol name, or null for Remove.
 */
@Composable
fun ChoiceIconPicker(current: String?, onPick: (String?) -> Unit, onDismiss: () -> Unit) {
    if (rememberPickersAsSheets()) {
        // Phones: a bottom sheet with the same card (ui-select.md "Emoji picker").
        ChoiceBottomSheet(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh, onDismiss = onDismiss) {
            ChoiceIconPickerCard(current, onPick, onDismiss, inSheet = true, modifier = Modifier.sheetInsets())
        }
        return
    }
    val gap = with(LocalDensity.current) { 4.dp.roundToPx() }
    Popup(
        popupPositionProvider = remember(gap) { BelowAnchorWithGap(gap) },
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true),
    ) {
        ChoiceIconPickerCard(current, onPick, onDismiss)
    }
}

/** One line of the body: a section title or a row of up to 8 cells (emoji glyphs or symbol names). */
private sealed interface Line {
    val key: String

    data class Title(val text: String) : Line {
        override val key: String get() = "title:$text"
    }

    data class Cells(val id: String, val cells: List<String>) : Line {
        override val key: String get() = "cells:$id"
    }
}

private fun linesOf(tab: IconTab, query: String, recentEmoji: List<String>): List<Line> {
    val wanted = query.trim().lowercase()
    fun rows(prefix: String, cells: List<String>) = cells.chunked(PickerMetrics.COLUMNS).mapIndexed { index, row -> Line.Cells("$prefix:$index", row) }
    return when {
        tab == IconTab.Icons -> rows("icons", TypeSymbols.pickerNames.filter { wanted.isEmpty() || iconMatches(it, wanted) })
        wanted.isNotEmpty() -> rows("hits", EmojiCatalog.search(wanted).map { it.glyph })
        else -> listOf<Line>(Line.Title("Recent")) + rows("recent", recentEmoji) +
            EmojiCatalog.sections.flatMap { section -> listOf(Line.Title(section.name)) + rows(section.name, section.emoji.map { it.glyph }) }
    }
}

@Composable
fun ChoiceIconPickerCard(current: String?, onPick: (String?) -> Unit, onDismiss: () -> Unit, inSheet: Boolean = false, modifier: Modifier = Modifier) {
    val colorScheme = MaterialTheme.colorScheme
    var tab by remember { mutableStateOf(if (current != null && isSymbolIcon(current)) IconTab.Icons else IconTab.Emoji) }
    val searchState = rememberTextFieldState()
    val query = searchState.text.toString()
    val recents = rememberChoiceRecents()
    val lines = remember(tab, query) { linesOf(tab, query, recents.recentEmoji) }
    val cellCount = lines.sumOf { (it as? Line.Cells)?.cells?.size ?: 0 }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    LaunchedEffect(tab, query) { listState.scrollToItem(0) }
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        withFrameNanos { }
        focusRequester.requestFocus()
    }
    fun pick(glyph: String) {
        if (!isSymbolIcon(glyph)) recents.emojiUsed(glyph)
        onPick(glyph)
    }
    Surface(
        // In a sheet the sheet is the container: no card of its own, the full width.
        color = if (inSheet) Color.Transparent else colorScheme.surfaceContainerHigh,
        contentColor = colorScheme.onSurface,
        shape = RoundedCornerShape(PickerMetrics.Corner),
        shadowElevation = if (inSheet) 0.dp else PickerMetrics.Elevation,
        modifier = modifier.then(if (inSheet) Modifier.fillMaxWidth() else Modifier.width(PickerMetrics.Width)).testTag(SelectTestTags.ICON_PICKER),
    ) {
        Column(Modifier.padding(PickerMetrics.Padding), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            BasicTextField(
                state = searchState,
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = colorScheme.onSurface),
                cursorBrush = SolidColor(colorScheme.primary),
                lineLimits = TextFieldLineLimits.SingleLine,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(PickerMetrics.SearchHeight)
                    .focusRequester(focusRequester)
                    .testTag(SelectTestTags.ICON_SEARCH)
                    .onPreviewKeyEvent { event ->
                        if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when (event.key) {
                            Key.Enter, Key.NumPadEnter -> lines.firstNotNullOfOrNull { (it as? Line.Cells)?.cells?.firstOrNull() }?.let(::pick)
                            Key.Escape -> onDismiss()
                            else -> return@onPreviewKeyEvent false
                        }
                        true
                    },
                decorator = { innerTextField ->
                    Row(
                        Modifier.fillMaxWidth().background(colorScheme.surfaceContainerHighest, RoundedCornerShape(PickerMetrics.SearchHeight / 2)).padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(PropertySymbols.Search, null, tint = colorScheme.onSurfaceVariant, modifier = Modifier.size(24.dp))
                        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                            if (searchState.text.isEmpty()) {
                                Text(if (tab == IconTab.Icons) "Search icons" else "Search emoji", style = MaterialTheme.typography.bodyLarge, color = colorScheme.onSurfaceVariant, maxLines = 1)
                            }
                            innerTextField()
                        }
                    }
                },
            )
            // "Emoji | Icons": a connected button group (32 dp; selected secondary).
            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                for (option in IconTab.entries) {
                    val selected = tab == option
                    val shape = when {
                        selected -> RoundedCornerShape(16.dp)
                        option.ordinal == 0 -> RoundedCornerShape(topStart = 16.dp, bottomStart = 16.dp, topEnd = 8.dp, bottomEnd = 8.dp)
                        else -> RoundedCornerShape(topStart = 8.dp, bottomStart = 8.dp, topEnd = 16.dp, bottomEnd = 16.dp)
                    }
                    Box(
                        Modifier
                            .weight(1f)
                            .height(32.dp)
                            .background(if (selected) colorScheme.secondary else colorScheme.surfaceContainerHighest, shape)
                            .clickable(role = Role.Tab) {
                                tab = option
                                searchState.edit { replace(0, length, "") }
                            }
                            .semantics { this.selected = selected }
                            .testTag(SelectTestTags.tab(option.name)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(option.name, style = MaterialTheme.typography.labelLarge, color = if (selected) colorScheme.onSecondary else colorScheme.onSurfaceVariant)
                    }
                }
            }
            // Sections (emoji, no query): a tab per section that scrolls the body to it.
            if (tab == IconTab.Emoji && query.isBlank()) {
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    val titles = listOf("Recent" to "🕒") + EmojiCatalog.sections.map { it.name to it.emoji.first().glyph }
                    for ((title, glyph) in titles) {
                        Box(
                            Modifier
                                .size(width = 36.dp, height = 32.dp)
                                .clickable(role = Role.Tab) {
                                    val index = lines.indexOfFirst { it == Line.Title(title) }
                                    if (index >= 0) scope.launch { listState.animateScrollToItem(index) }
                                }
                                .semantics { contentDescription = title },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(glyph, fontSize = 18.sp)
                        }
                    }
                }
            }
            Box(Modifier.fillMaxWidth().height(PickerMetrics.BodyHeight)) {
                if (cellCount == 0) {
                    Text(
                        if (tab == IconTab.Icons) "No icon matches “${query.trim()}”" else "No emoji matches “${query.trim()}”",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp),
                    )
                } else {
                    LazyColumn(state = listState, modifier = Modifier.fillMaxWidth()) {
                        items(lines, key = { it.key }) { line ->
                            when (line) {
                                is Line.Title -> Text(
                                    line.text,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(start = 4.dp, top = 8.dp, bottom = 4.dp),
                                )
                                is Line.Cells -> Row(Modifier.fillMaxWidth().padding(bottom = 2.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                                    for (index in 0 until PickerMetrics.COLUMNS) {
                                        val glyph = line.cells.getOrNull(index)
                                        if (glyph == null) Spacer(Modifier.size(PickerMetrics.Cell)) else PickerCell(glyph, glyph == current) { pick(glyph) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                val countText = when {
                    tab == IconTab.Icons -> "$cellCount icons · Material Symbols"
                    query.isNotBlank() -> if (cellCount == 1) "1 match" else "$cellCount matches"
                    else -> "${EmojiCatalog.count} emoji"
                }
                Text(countText, style = MaterialTheme.typography.bodySmall, color = colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                if (current != null) {
                    Text(
                        "Remove icon",
                        style = MaterialTheme.typography.labelLarge,
                        color = colorScheme.primary,
                        modifier = Modifier.clickable(role = Role.Button) { onPick(null) }.padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
            }
        }
    }
}

/** A 40 dp cell (12 dp corners): hover 8 %, the current icon `secondaryContainer`. */
@Composable
private fun PickerCell(glyph: String, isCurrent: Boolean, onClick: () -> Unit) {
    val colorScheme = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val shape = RoundedCornerShape(PickerMetrics.CellCorner)
    val container = when {
        isCurrent -> colorScheme.secondaryContainer
        hovered -> colorScheme.onSurface.copy(alpha = 0.08f)
        else -> colorScheme.onSurface.copy(alpha = 0f)
    }
    Box(
        Modifier
            .size(PickerMetrics.Cell)
            .background(container, shape)
            .hoverable(interactionSource)
            .clickable(interactionSource, indication = null, role = Role.Button, onClick = onClick)
            .semantics {
                contentDescription = if (isSymbolIcon(glyph)) glyph.replace('_', ' ') else glyph
                selected = isCurrent
            }
            .testTag(SelectTestTags.cell(glyph)),
        contentAlignment = Alignment.Center,
    ) {
        ChoiceIcon(glyph, emojiSize = 24.sp, symbolSize = 24.dp, tint = if (isCurrent) colorScheme.onSecondaryContainer else colorScheme.onSurfaceVariant)
    }
}
