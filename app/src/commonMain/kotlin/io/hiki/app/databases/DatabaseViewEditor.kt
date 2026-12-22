package io.hiki.app.databases

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hiki.app.icons.DatabaseSymbols
import io.hiki.app.properties.PropertiesTextButton
import io.hiki.app.properties.bottomIndicator
import io.hiki.app.properties.focusRing
import io.hiki.app.properties.hoverLayer
import io.hiki.app.ui.menu.HikiMenuScope
import io.hiki.core.databases.BoardOptions
import io.hiki.core.databases.CardSize
import io.hiki.core.databases.EmptyColumns
import io.hiki.core.databases.FieldRef
import io.hiki.core.databases.GroupKey
import io.hiki.core.databases.parseFieldKey
import io.hiki.core.databases.RowMode
import io.hiki.core.databases.ViewConfig
import io.hiki.core.databases.ViewKind
import io.hiki.core.databases.ViewSlot
import io.hiki.core.databases.fieldKey
import io.hiki.core.databases.isSavedViewInBlock
import kotlinx.coroutines.flow.distinctUntilChanged

// The view editor's own parts (ui-databases.md "The view editor", approved 2026-11-24): the view row (kind dropdown,
// kind options as chips, the "More" menu), the saved band, "Copy from" and its notice, the inline name field.

/** Test tags. */
const val KIND_DROPDOWN_TAG = "database-kind-dropdown"
const val KIND_OPTION_TAG = "database-kind-option"
const val KIND_MORE_TAG = "database-kind-more"
const val COPY_FROM_TAG = "database-copy-from"

/** A kind's setting in the view row: its chip (icon, name, value) and the menu it opens. */
internal class KindSetting(
    val name: String,
    val icon: ImageVector,
    val value: String,
    val error: Boolean = false,
    val menu: HikiMenuScope.(close: () -> Unit) -> Unit,
)

/**
 * The view row (under the head): the kind dropdown, a 1 × 24 dp `outlineVariant` divider, then the kind's settings as
 * chips; those that don't fit move, from the end, into "More" (decided V1/V2). Padding 12 / 24 / 8 dp (phones 8 / 12).
 */
@Composable
internal fun ViewEditorRow(state: DatabaseBlockState, phone: Boolean) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().padding(start = if (phone) 12.dp else 24.dp, end = if (phone) 12.dp else 24.dp, top = if (phone) 8.dp else 12.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        KindDropdown(state)
        if (!state.linkedSaved) {
            val settings = kindSettings(state)
            if (settings.isNotEmpty()) {
                Box(Modifier.width(1.dp).height(24.dp).background(colors.outlineVariant))
                KindOptions(state, settings, Modifier.weight(1f))
            }
        }
    }
}

/**
 * The kind dropdown (ui-databases.md "Kind dropdown"): an M3 Expressive menu button in tertiary, fully round closed and
 * 12 dp corners while its menu is open (fast spatial), its arrow turned 180°. Its menu: "Show as" the kinds; in a new
 * view or database also "Start from a saved view".
 */
@Composable
private fun KindDropdown(state: DatabaseBlockState) {
    val colors = MaterialTheme.colorScheme
    var open by remember { mutableStateOf(false) }
    val spec = MaterialTheme.motionScheme.fastSpatialSpec<androidx.compose.ui.unit.Dp>()
    val corner by animateDpAsState(if (open) 12.dp else 20.dp, spec)
    val turn by animateFloatAsState(if (open) 180f else 0f, MaterialTheme.motionScheme.fastSpatialSpec())
    val view = state.activeView
    val picked = state.startedFromSaved?.takeIf { state.linkedSaved }
    val shape = RoundedCornerShape(corner)
    val interactionSource = remember { MutableInteractionSource() }
    Box {
        Row(
            Modifier
                .testTag(KIND_DROPDOWN_TAG)
                .height(40.dp)
                .background(colors.tertiaryContainer, shape)
                .hoverLayer(interactionSource, shape, colors.onTertiaryContainer)
                .focusRing(interactionSource, shape)
                .clickable(interactionSource, indication = null, role = Role.DropdownList) { open = true }
                .padding(start = 12.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(if (picked != null) DatabaseSymbols.DatasetLinked else kindIcon(view.kind), null, tint = colors.onTertiaryContainer, modifier = Modifier.size(20.dp))
            Text(if (picked != null) view.name else view.kind.label, style = MaterialTheme.typography.labelLarge, color = colors.onTertiaryContainer, maxLines = 1)
            Icon(DatabaseSymbols.ArrowDropDown, null, tint = colors.onTertiaryContainer, modifier = Modifier.size(20.dp).rotate(turn))
        }
        AnchoredMenu(expanded = open, onDismiss = { open = false }, minWidth = 280.dp, maxHeight = 480.dp) {
            group(label = "Show as") {
                for (kind in ViewKind.entries) {
                    item(
                        kind.label,
                        onClick = { open = false; state.pickKind(kind) },
                        leadingIcon = menuIcon(kindIcon(kind)),
                        trailingText = if (kind == ViewKind.Table) "grid of pages" else "cards in columns",
                        selected = picked == null && view.kind == kind,
                    )
                }
            }
            val saved = state.savedSummaries.filter { !it.deleted && it.readable }
            if (state.editorMode != EditorMode.Edit && saved.isNotEmpty()) {
                group(label = "Start from a saved view") {
                    for (summary in saved) {
                        val here = isSavedViewInBlock(state.stored, summary.id)
                        item(
                            summary.name,
                            onClick = { open = false; state.pickSaved(summary.id) },
                            leadingIcon = menuIcon(kindIcon(summary.kind ?: ViewKind.Table)),
                            trailingText = if (here) "already here" else "on ${pagesLabel(summary.pageCount)}",
                            enabled = !here,
                            selected = state.startedFromSaved == summary.id,
                        )
                    }
                }
            }
        }
    }
}

internal fun kindIcon(kind: ViewKind): ImageVector = if (kind == ViewKind.Board) DatabaseSymbols.ViewKanban else DatabaseSymbols.TableRows

/** The active view's kind settings, in priority order (ui-databases.md "Kind options in the view row"). */
@Composable
private fun kindSettings(state: DatabaseBlockState): List<KindSetting> {
    val view = state.activeView
    return if (view.kind == ViewKind.Board) boardSettings(state, view) else tableSettings(state, view)
}

private fun tableSettings(state: DatabaseBlockState, view: ViewConfig): List<KindSetting> {
    val grouped = state.queryOf(view).group != null
    val footer = when {
        !view.footer -> "Off"
        view.groupFooter && grouped -> "Under the table and each group"
        else -> "Under the table"
    }
    return listOf(
        KindSetting("Rows", DatabaseSymbols.Segment, if (view.rowMode == RowMode.PerPage) "One per page" else "One per instance") { close ->
            group {
                item("One per page", onClick = { close(); state.updateView { it.copy(rowMode = RowMode.PerPage) } }, selected = view.rowMode == RowMode.PerPage)
                item("One per instance", onClick = { close(); state.updateView { it.copy(rowMode = RowMode.PerInstance) } }, selected = view.rowMode == RowMode.PerInstance, trailingText = "each instance its own row")
            }
        },
        KindSetting("Footer", DatabaseSymbols.Functions, footer) { close ->
            group {
                item("Off", onClick = { close(); state.updateView { it.copy(footer = false, groupFooter = false) } }, selected = !view.footer)
                item("Under the table", onClick = { close(); state.updateView { it.copy(footer = true, groupFooter = false) } }, selected = view.footer && !(view.groupFooter && grouped))
                item(
                    "Under the table and each group",
                    onClick = { close(); state.updateView { it.copy(footer = true, groupFooter = true) } },
                    selected = view.footer && view.groupFooter && grouped,
                    enabled = grouped,
                    trailingText = if (grouped) null else "when grouped",
                )
            }
        },
    )
}

private fun boardSettings(state: DatabaseBlockState, view: ViewConfig): List<KindSetting> {
    val options = view.board ?: BoardOptions()
    val selects = state.catalogue.selects
    val columns = options.columns
    val laneKey = ((state.queryOf(view).group as? GroupKey.Field)?.field)?.fieldKey
    val columnsField = columns?.let { key -> selects.firstOrNull { it.ref.fieldKey == key } }
    fun setOptions(transform: (BoardOptions) -> BoardOptions) = state.updateView { it.copy(board = transform(it.board ?: BoardOptions())) }
    val cardFields = state.catalogue.fields.filter { it.ref != FieldRef.Title && it.ref.fieldKey != columns && it.ref.fieldKey != laneKey }
    val shownCount = cardFields.count { view.isShown(it.ref) }
    return listOf(
        KindSetting("Columns", DatabaseSymbols.ViewColumn, columnsField?.name ?: "Choose…", error = columnsField == null) { close ->
            group {
                if (selects.isEmpty()) item("No select property in the sources", onClick = {}, enabled = false)
                for (select in selects) {
                    val key = select.ref.fieldKey
                    item(
                        if (select.ambiguous && select.typeName != null) "${select.name} [${select.typeName}]" else select.name,
                        onClick = {
                            close()
                            // Another select: its own choice order (a stale column order is dropped); the swimlanes'
                            // own property as columns removes the swimlanes.
                            state.updateView { current ->
                                current.copy(board = (current.board ?: BoardOptions()).copy(columns = key), boardColumnOrder = if (key == columns) current.boardColumnOrder else null)
                            }
                            if (key == laneKey) state.updateQuery { it.copy(group = null) }
                        },
                        leadingIcon = menuIcon(fieldIcon(select)),
                        trailingText = if (key == laneKey) "swimlanes now" else select.choices.joinToString(", ") { it.label }.take(40).ifEmpty { null },
                        selected = key == columns,
                    )
                }
            }
        },
        KindSetting("Card properties", DatabaseSymbols.ViewAgenda, if (shownCount == 0) "None" else "$shownCount shown") { _ ->
            group {
                if (cardFields.isEmpty()) item("No other property", onClick = {}, enabled = false)
                for (field in cardFields) {
                    checkboxItem(
                        if (field.ambiguous && field.typeName != null) "${field.name} [${field.typeName}]" else field.name,
                        checked = state.activeView.isShown(field.ref),
                        onClick = { show ->
                            state.updateView { current ->
                                if (show) current.withColumns(listOf(field.ref)) { DatabaseDefaults.width(field.kind) } else current.withoutColumns(listOf(field.ref))
                            }
                        },
                    )
                }
            }
        },
        KindSetting("Card size", DatabaseSymbols.CropPortrait, options.cardSize.label) { close ->
            group {
                for ((size, hint) in listOf(CardSize.Small to "title only", CardSize.Medium to "title and card properties", CardSize.Large to "one property per line")) {
                    item(size.label, onClick = { close(); setOptions { it.copy(cardSize = size) } }, selected = options.cardSize == size, trailingText = hint)
                }
            }
        },
        KindSetting("Empty columns", DatabaseSymbols.ViewWeek, if (options.emptyColumns == EmptyColumns.Show) "Shown" else "Hidden") { close ->
            group {
                item("Shown", onClick = { close(); setOptions { it.copy(emptyColumns = EmptyColumns.Show) } }, selected = options.emptyColumns == EmptyColumns.Show, trailingText = "every choice and No value")
                item("Hidden", onClick = { close(); setOptions { it.copy(emptyColumns = EmptyColumns.Hide) } }, selected = options.emptyColumns == EmptyColumns.Hide, trailingText = "only columns with cards")
            }
        },
    )
}

internal val CardSize.label: String
    get() = when (this) {
        CardSize.Small -> "Small"
        CardSize.Medium -> "Medium"
        CardSize.Large -> "Large"
    }

/**
 * The settings chips, measured: those that fit are placed from the start; the rest (from the end of the priority list)
 * move into the "More" chip. Nothing is ever cut or ellipsized (ui-databases.md "When the settings don't fit").
 */
@Composable
private fun KindOptions(state: DatabaseBlockState, settings: List<KindSetting>, modifier: Modifier) {
    SubcomposeLayout(modifier) { constraints ->
        val gap = 6.dp.roundToPx()
        val free = Constraints()
        val chips = settings.mapIndexed { index, setting -> subcompose("chip-$index-${setting.name}") { OptionChip(setting) }.first().measure(free) }
        val total = chips.sumOf { it.width } + gap * (chips.size - 1).coerceAtLeast(0)
        var shown = chips.size
        var more: androidx.compose.ui.layout.Placeable? = null
        if (total > constraints.maxWidth) {
            val probe = subcompose("more-probe") { MoreChipFace(open = false) }.first().measure(free)
            var used = probe.width
            shown = 0
            for (chip in chips) {
                if (used + gap + chip.width > constraints.maxWidth) break
                used += gap + chip.width
                shown++
            }
            val moved = settings.drop(shown)
            more = subcompose("more") { MoreChip(state, moved) }.first().measure(free)
        }
        val height = (chips.take(shown).maxOfOrNull { it.height } ?: 0).coerceAtLeast(more?.height ?: 0)
        layout(constraints.maxWidth.coerceAtMost(if (constraints.hasBoundedWidth) constraints.maxWidth else total), height) {
            var x = 0
            for (chip in chips.take(shown)) {
                chip.place(x, (height - chip.height) / 2)
                x += chip.width + gap
            }
            more?.place(x, (height - more.height) / 2)
        }
    }
}

/**
 * A setting's chip: 32 dp, 8 dp corners, 1 dp `outlineVariant`, padding 0 4 0 8 dp, 6 dp gaps: icon 18 dp, the name
 * (`onSurfaceVariant`, regular) + its value (`onSurface`, medium), `arrow_drop_down`; hover 8 %; open:
 * `secondaryContainer` without the outline. A required setting without a value: outline and text in `error`.
 */
@Composable
private fun OptionChip(setting: KindSetting) {
    val colors = MaterialTheme.colorScheme
    var open by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(8.dp)
    val interactionSource = remember { MutableInteractionSource() }
    val nameColor = when {
        setting.error -> colors.error
        open -> colors.onSecondaryContainer
        else -> colors.onSurfaceVariant
    }
    val valueColor = when {
        setting.error -> colors.error
        open -> colors.onSecondaryContainer
        else -> colors.onSurface
    }
    Box {
        Row(
            Modifier
                .testTag("$KIND_OPTION_TAG-${setting.name}")
                .height(32.dp)
                .then(if (open) Modifier.background(colors.secondaryContainer, shape) else Modifier.border(1.dp, if (setting.error) colors.error else colors.outlineVariant, shape))
                .hoverLayer(interactionSource, shape, valueColor)
                .focusRing(interactionSource, shape)
                .clickable(interactionSource, indication = null, role = Role.DropdownList) { open = true }
                .padding(start = 8.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(setting.icon, null, tint = nameColor, modifier = Modifier.size(18.dp))
            Text(
                buildAnnotatedString {
                    withStyle(SpanStyle(color = nameColor, fontWeight = FontWeight.Normal)) { append(setting.name) }
                    append(" ")
                    withStyle(SpanStyle(color = valueColor, fontWeight = FontWeight.Medium)) { append(setting.value) }
                },
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                softWrap = false,
            )
            Icon(DatabaseSymbols.ArrowDropDown, null, tint = nameColor, modifier = Modifier.size(18.dp))
        }
        AnchoredMenu(expanded = open, onDismiss = { open = false }, minWidth = 240.dp, maxHeight = 420.dp) {
            setting.menu(this) { open = false }
        }
    }
}

/** The "More" chip's face: 32 dp, fully round, `surfaceContainerHighest`, the gear (decided V2) + "More". */
@Composable
private fun MoreChipFace(open: Boolean, interactionSource: MutableInteractionSource? = null, onClick: (() -> Unit)? = null) {
    val colors = MaterialTheme.colorScheme
    val source = interactionSource ?: remember { MutableInteractionSource() }
    Row(
        Modifier
            .testTag(KIND_MORE_TAG)
            .height(32.dp)
            .background(if (open) colors.secondaryContainer else colors.surfaceContainerHighest, CircleShape)
            .hoverLayer(source, CircleShape)
            .focusRing(source, CircleShape)
            .then(if (onClick != null) Modifier.clickable(source, indication = null, role = Role.Button, onClick = onClick) else Modifier)
            .padding(start = 8.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(DatabaseSymbols.Settings, null, tint = if (open) colors.onSecondaryContainer else colors.onSurfaceVariant, modifier = Modifier.size(18.dp))
        Text("More", style = MaterialTheme.typography.labelLarge, color = if (open) colors.onSecondaryContainer else colors.onSurface, maxLines = 1, softWrap = false)
    }
}

/** "More": a menu (min 280 dp, "‹Kind› settings") listing each moved setting with its value; each opens its own menu. */
@Composable
private fun MoreChip(state: DatabaseBlockState, moved: List<KindSetting>) {
    var open by remember { mutableStateOf(false) }
    var expanded by remember { mutableIntStateOf(-1) }
    Box {
        DatabaseTooltip(moved.joinToString(", ") { it.name }) {
            MoreChipFace(open = open, onClick = { open = true })
        }
        AnchoredMenu(expanded = open, onDismiss = { open = false; expanded = -1 }, minWidth = 280.dp) {
            group(label = "${state.activeView.kind.label} settings") {
                moved.forEachIndexed { index, setting ->
                    submenu(
                        setting.name,
                        expanded = expanded == index,
                        onExpandedChange = { expanded = if (it) index else -1 },
                        leadingIcon = menuIcon(setting.icon),
                        trailingText = setting.value,
                    ) {
                        setting.menu(this) { open = false; expanded = -1 }
                    }
                }
            }
        }
    }
}

/**
 * The saved band (a new view or database started from a saved view): `surfaceContainer`, 16 dp corners, padding
 * 8 / 8 / 8 / 16 dp: "‹name› is a saved view on N pages. Use it" + **Linked** (default) / **As a copy**.
 */
@Composable
internal fun SavedBand(state: DatabaseBlockState, phone: Boolean) {
    val savedViewId = state.startedFromSaved ?: return
    val colors = MaterialTheme.colorScheme
    val summary = state.savedSummary(savedViewId)
    androidx.compose.foundation.layout.FlowRow(
        Modifier
            .padding(horizontal = if (phone) 12.dp else 24.dp)
            .padding(bottom = 8.dp)
            .fillMaxWidth()
            .background(colors.surfaceContainer, RoundedCornerShape(16.dp))
            .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Row(Modifier.weight(1f, fill = false).heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(DatabaseSymbols.DatasetLinked, null, tint = colors.primary, modifier = Modifier.size(20.dp))
            Text(
                buildAnnotatedString {
                    withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(summary?.name ?: state.activeView.name) }
                    append(" is a saved view on ${pagesLabel(summary?.pageCount ?: 0)}. Use it")
                },
                style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurface,
            )
        }
        ConnectedToggleGroup(
            listOf("Linked" to DatabaseSymbols.Link, "As a copy" to DatabaseSymbols.ContentCopy),
            selected = if (state.linkedSaved) 0 else 1,
            onSelect = { choice -> state.setLinked(choice == 0) },
        )
    }
    LaunchedEffect(savedViewId) { state.loadSavedRows() }
}

/** A view's query in a few words for the copy menu: "1 filter · by Status · sorted", "all pages", "text query". */
internal fun copyHint(state: DatabaseBlockState, view: ViewConfig): String {
    val query = state.queryOf(view)
    if (query.isTextOnly) return "text query"
    val parts = buildList {
        val conditions = query.conditions.size
        if (conditions > 0) add(if (conditions == 1) "1 filter" else "$conditions filters")
        // A board: "by" its columns property, "grouped by" its swimlanes (the query's group).
        val board = view.kind == ViewKind.Board
        if (board) view.board?.columns?.let(::parseFieldKey)?.let { columns -> add("by ${fieldName(columns, state)}") }
        val by = if (board) "grouped by" else "by"
        when (val group = query.group) {
            null -> Unit
            GroupKey.Tags -> add("$by Tags")
            is GroupKey.Field -> add("$by ${fieldName(group.field, state)}")
            is GroupKey.MatchingPage -> add("$by ${state.registry?.type(group.typeId)?.name ?: "page"}")
        }
        if (query.sorts.isNotEmpty()) add("sorted")
    }
    return parts.joinToString(" · ").ifEmpty { "all pages" }
}

/**
 * "Copy from ▾" (`content_paste_go`) in the Query column's head, before Edit as text; hidden when there is nothing to
 * copy. Its menu (min 300 dp): "Views of this database".
 */
@Composable
internal fun CopyFromButton(state: DatabaseBlockState) {
    val candidates = state.copyCandidates()
    if (candidates.isEmpty()) return
    val colors = MaterialTheme.colorScheme
    var open by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(20.dp)
    val interactionSource = remember { MutableInteractionSource() }
    Box {
        Row(
            Modifier
                .testTag(COPY_FROM_TAG)
                .height(40.dp)
                .hoverLayer(interactionSource, shape, colors.primary)
                .focusRing(interactionSource, shape)
                .clickable(interactionSource, indication = null, role = Role.DropdownList) { open = true }
                .padding(start = 12.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(DatabaseSymbols.ContentPasteGo, null, tint = colors.primary, modifier = Modifier.size(18.dp))
            Text("Copy from", style = MaterialTheme.typography.labelLarge, color = colors.primary, maxLines = 1)
            Icon(DatabaseSymbols.ArrowDropDown, null, tint = colors.primary, modifier = Modifier.size(18.dp))
        }
        AnchoredMenu(expanded = open, onDismiss = { open = false }, minWidth = 300.dp, maxHeight = 420.dp) {
            copyQueryGroup(state, candidates) { view -> open = false; state.copyQueryFrom(view) }
        }
    }
}

/** The copy menu's group "Views of this database": each with its kind icon (or `dataset_linked`), name and hint. */
internal fun HikiMenuScope.copyQueryGroup(state: DatabaseBlockState, candidates: List<ViewConfig>, onPick: (ViewConfig) -> Unit) {
    val savedNames = state.slots.mapNotNull { (_, slot) -> (slot as? ViewSlot.Saved)?.let { state.viewOf(it).name } }.toSet()
    group(label = "Views of this database") {
        for (view in candidates) {
            item(
                view.name,
                onClick = { onPick(view) },
                leadingIcon = menuIcon(if (view.name in savedNames) DatabaseSymbols.DatasetLinked else kindIcon(view.kind)),
                trailingText = copyHint(state, view),
            )
        }
    }
}

/**
 * After a copy: `secondaryContainer`, 12 dp corners, min 44 dp: `content_paste_go` + "Copied the query of “‹view›”.
 * Edit it freely: the other view doesn’t change." + **Undo**.
 */
@Composable
internal fun CopyNotice(state: DatabaseBlockState) {
    val (name, _) = state.copyNotice ?: return
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.padding(top = 8.dp).fillMaxWidth().heightIn(min = 44.dp).background(colors.secondaryContainer, RoundedCornerShape(12.dp)).padding(start = 12.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(DatabaseSymbols.ContentPasteGo, null, tint = colors.onSecondaryContainer, modifier = Modifier.size(20.dp))
        Text(
            "Copied the query of “$name”. Edit it freely: the other view doesn’t change.",
            style = MaterialTheme.typography.bodyMedium,
            color = colors.onSecondaryContainer,
            modifier = Modifier.weight(1f).padding(vertical = 8.dp),
        )
        PropertiesTextButton("Undo", onClick = { state.undoCopy() }, height = 36.dp)
    }
}

/**
 * The view's name as an inline field in the head's sub line: Label-weight text, 4 dp top corners; hover: an 8 % layer
 * and a 1 dp `onSurfaceVariant` underline; focus: `surfaceContainerHighest` and a 2 dp `primary` indicator; as wide
 * as its text. Renaming is part of the editor's confirm.
 */
@Composable
internal fun ViewNameField(state: DatabaseBlockState) {
    val colors = MaterialTheme.colorScheme
    val name = state.activeView.name
    val field = rememberTextFieldState(name)
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val focused by interactionSource.collectIsFocusedAsState()
    val shape = RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp)
    LaunchedEffect(field) {
        snapshotFlow { field.text.toString() }.distinctUntilChanged().collect { text ->
            val trimmed = text.trim().take(io.hiki.core.databases.DatabaseLimits.MAX_NAME_LENGTH)
            if (trimmed.isNotEmpty() && trimmed != state.activeView.name) state.updateView { it.copy(name = trimmed) }
        }
    }
    BasicTextField(
        field,
        textStyle = MaterialTheme.typography.labelLarge.copy(color = colors.onSurface, fontSize = 14.sp),
        cursorBrush = SolidColor(colors.primary),
        lineLimits = TextFieldLineLimits.SingleLine,
        interactionSource = interactionSource,
        modifier = Modifier
            .testTag("database-view-name")
            .hoverable(interactionSource)
            .width(IntrinsicSize.Min)
            .widthIn(min = 24.dp)
            .then(
                when {
                    focused -> Modifier.background(colors.surfaceContainerHighest, shape).bottomIndicator(2.dp, colors.primary)
                    hovered -> Modifier.background(colors.onSurface.copy(alpha = 0.08f), shape).bottomIndicator(1.dp, colors.onSurfaceVariant)
                    else -> Modifier
                },
            )
            .padding(horizontal = 4.dp, vertical = 2.dp),
    )
}
