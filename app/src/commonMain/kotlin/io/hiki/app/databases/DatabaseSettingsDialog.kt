package io.hiki.app.databases

import io.hiki.app.properties.formatDate
import androidx.compose.ui.input.key.type
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import io.hiki.app.theme.appTitle
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.hiki.app.HikiFonts
import io.hiki.app.code.AppLanguage
import io.hiki.app.code.HikiCodeField
import io.hiki.app.code.rememberHikiCodeFieldState
import io.hiki.app.icons.DatabaseSymbols
import io.hiki.app.properties.CalendarDate
import io.hiki.app.properties.DockedDatePicker
import io.hiki.app.properties.PropertiesTextButton
import io.hiki.app.properties.SmallIconButton
import io.hiki.app.properties.focusRing
import io.hiki.app.properties.hoverLayer
import io.hiki.app.ui.snackbar.LocalHikiSnackbars
import io.hiki.core.databases.BlockHeight
import io.hiki.core.databases.Condition
import io.hiki.core.databases.ConditionOp
import io.hiki.core.databases.FieldKind
import io.hiki.core.databases.FieldRef
import io.hiki.core.databases.FooterCell
import io.hiki.core.databases.GroupKey
import io.hiki.core.databases.GroupOrder
import io.hiki.core.databases.GroupOrderBy
import io.hiki.core.databases.GroupTotal
import io.hiki.core.databases.Operand
import io.hiki.core.databases.RowMode
import io.hiki.core.databases.SortKey
import io.hiki.core.databases.ViewKind
import io.hiki.core.databases.fieldKey
import io.hiki.core.lang.FormulaPlace
import io.hiki.core.lang.LangValue
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** Test tags. */
const val SETTINGS_DIALOG_TAG = "database-settings"
const val SETTINGS_DONE_TAG = "database-settings-done"
const val SETTINGS_CANCEL_TAG = "database-settings-cancel"
const val EDIT_AS_TEXT_TAG = "database-edit-as-text"
const val EDIT_AS_TEXT_FIELD_TAG = "database-edit-as-text-field"

/**
 * The "Database settings" dialog (ui-databases.md "Database settings dialog"): source types, conditions, sort / group,
 * shown properties and options. Every change applies at once to the block behind it (the block renders the draft);
 * Done keeps it, Cancel / ✕ / Esc / the scrim restore everything.
 */
@Composable
internal fun DatabaseSettingsDialog(state: DatabaseBlockState) {
    Dialog(
        onDismissRequest = { state.cancelSettings() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val phone = maxWidth <= 600.dp
            val twoColumns = maxWidth > 900.dp
            val dialogModifier = if (phone) {
                Modifier.fillMaxSize()
            } else {
                Modifier
                    .padding(24.dp)
                    .widthIn(max = 1000.dp)
                    .fillMaxWidth()
                    .heightIn(max = maxHeight - 48.dp)
            }
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = if (phone) RoundedCornerShape(0.dp) else RoundedCornerShape(28.dp),
                    shadowElevation = 6.dp,
                    modifier = dialogModifier
                        .testTag(SETTINGS_DIALOG_TAG)
                        .onKeyEvent { event ->
                            // Esc cancels (a focused code field consumes its own first Esc: two steps, proposed 22).
                            if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                                state.cancelSettings()
                                true
                            } else {
                                false
                            }
                        },
                ) {
                    Column {
                        SettingsHead(state, phone)
                        ViewEditorRow(state, phone)
                        SavedBand(state, phone)
                        Column(
                            Modifier
                                .weight(1f, fill = false)
                                .verticalScroll(rememberScrollState())
                                .padding(horizontal = if (phone) 12.dp else 24.dp, vertical = if (phone) 4.dp else 8.dp),
                        ) {
                            if (twoColumns) {
                                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                    Column(Modifier.weight(1.1f)) { QueryColumn(state) }
                                    Column(Modifier.weight(1f)) {
                                        PropertiesColumn(state)
                                        Spacer(Modifier.height(8.dp))
                                        OptionsColumn(state)
                                    }
                                }
                            } else {
                                QueryColumn(state)
                                Spacer(Modifier.height(8.dp))
                                PropertiesColumn(state)
                                Spacer(Modifier.height(8.dp))
                                OptionsColumn(state)
                            }
                        }
                        SettingsActions(state, phone)
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsHead(state: DatabaseBlockState, phone: Boolean) {
    val colors = MaterialTheme.colorScheme
    val view = state.activeView
    Column(Modifier.padding(start = if (phone) 4.dp else 24.dp, end = if (phone) 8.dp else 24.dp, top = if (phone) 8.dp else 20.dp, bottom = if (phone) 4.dp else 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (phone) {
                SmallIconButton(DatabaseSymbols.Close, "Cancel", { state.cancelSettings() }, size = 48.dp, iconSize = 24.dp, tint = colors.onSurface)
                Spacer(Modifier.width(4.dp))
            }
            Text(
                when (state.editorMode) {
                    EditorMode.Edit -> "Edit view"
                    EditorMode.NewView -> "New view"
                    EditorMode.NewDatabase -> "New database"
                },
                style = if (phone) MaterialTheme.typography.titleLarge else MaterialTheme.typography.appTitle,
                color = colors.onSurface,
            )
        }
        Spacer(Modifier.height(4.dp))
        // The kind icon (`dataset_linked` for a saved view) + "View" + the name as an inline field + "on ‹page›".
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(start = if (phone) 12.dp else 0.dp)) {
            val savedSlot = state.activeSlot is io.hiki.core.databases.ViewSlot.Saved
            Icon(if (savedSlot) DatabaseSymbols.DatasetLinked else kindIcon(view.kind), null, tint = colors.onSurfaceVariant, modifier = Modifier.size(18.dp))
            Text("View", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            ViewNameField(state)
            Text("on ${state.hostPage?.title?.ifEmpty { "Untitled" } ?: "this page"}", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        }
        val saved = state.activeSavedId?.takeIf { state.editorMode == EditorMode.Edit }
        if (saved != null) {
            // D11: the settings change the shared definition (`savedView.set`s on Done) on every page using it.
            val pages = state.savedSummary(saved)?.pages.orEmpty().map { it.pageTitle.ifEmpty { "Untitled" } }
            Spacer(Modifier.height(2.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(start = if (phone) 12.dp else 0.dp)) {
                Icon(DatabaseSymbols.DatasetLinked, null, tint = colors.primary, modifier = Modifier.size(18.dp))
                Text(
                    "Saved view: changes apply on ${pagesLabel(pages.size)} (${pages.joinToString(", ")})",
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                    color = colors.primary,
                )
            }
        }
    }
}

@Composable
private fun SettingsActions(state: DatabaseBlockState, phone: Boolean) {
    val colors = MaterialTheme.colorScheme
    val snackbars = LocalHikiSnackbars.current
    val scope = rememberCoroutineScope()
    val mode = state.editorMode
    // A new view or database needs a source type (a linked saved view has its own).
    val ready = mode == EditorMode.Edit || state.linkedSaved || state.activeQuery.sources.isNotEmpty()
    val confirm = when (mode) {
        EditorMode.Edit -> "Done"
        EditorMode.NewView -> if (state.linkedSaved) "Insert view" else "Add view"
        EditorMode.NewDatabase -> "Create database"
    }
    Box(Modifier.fillMaxWidth().height(1.dp).background(colors.outlineVariant))
    Row(
        Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 12.dp, bottom = if (phone) 12.dp else 20.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (mode != EditorMode.Edit) {
            Text("Nothing is created until you confirm.", style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp), color = colors.onSurfaceVariant, modifier = Modifier.weight(1f))
        } else {
            Spacer(Modifier.weight(1f))
        }
        TextButton(onClick = { state.cancelSettings() }, modifier = Modifier.testTag(SETTINGS_CANCEL_TAG)) { Text("Cancel") }
        val button: @Composable () -> Unit = {
            FilledTonalButton(
                onClick = {
                    state.finishSettings()?.let { (submitted, message) -> offerUndo(state, submitted, message, snackbars, scope) }
                },
                enabled = ready,
                modifier = Modifier.testTag(SETTINGS_DONE_TAG),
            ) { Text(confirm) }
        }
        if (ready) button() else DatabaseTooltip("Choose at least one source type") { button() }
    }
}

// region Layout pieces

/** A column head: min 40 dp, padding 4 4 0 8 dp, the title 16 / 24 sp semibold, then [trailing]. */
@Composable
private fun ColumnHead(title: String, trailing: @Composable () -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 40.dp).padding(start = 8.dp, end = 4.dp, top = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold), color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
        trailing()
    }
}

/** A section: `surfaceContainer`, 20 dp corners, padding 4 / 8 / 8 dp, 8 dp apart; its header min 36 dp, 12 sp medium. */
@Composable
private fun Section(title: String, note: String? = null, modifier: Modifier = Modifier, trailing: @Composable () -> Unit = {}, content: @Composable ColumnScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier
            .padding(top = 8.dp)
            .fillMaxWidth()
            .background(colors.surfaceContainer, RoundedCornerShape(20.dp))
            .padding(start = 8.dp, end = 8.dp, top = 4.dp, bottom = 8.dp),
    ) {
        if (title.isEmpty()) {
            Spacer(Modifier.height(4.dp))
        } else Row(Modifier.fillMaxWidth().heightIn(min = 36.dp).padding(start = 8.dp, end = 8.dp, top = 8.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = SectionHeaderStyle(), color = colors.onSurfaceVariant)
            Text(note.orEmpty(), style = SectionHeaderStyle().copy(fontWeight = FontWeight.Normal, letterSpacing = 0.2.sp), color = colors.onSurfaceVariant, modifier = Modifier.weight(1f))
            trailing()
        }
        content()
    }
}

@Composable
private fun SectionHeaderStyle(): TextStyle = MaterialTheme.typography.labelMedium.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.5.sp)

/** A segmented list row: 4 dp corners, 12 dp at the list's ends, 2 dp apart. */
private fun segmentShape(index: Int, count: Int): RoundedCornerShape {
    val top = if (index == 0) 12.dp else 4.dp
    val bottom = if (index == count - 1) 12.dp else 4.dp
    return RoundedCornerShape(topStart = top, topEnd = top, bottomStart = bottom, bottomEnd = bottom)
}

@Composable
private fun EmptyNote(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp), color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 8.dp, end = 8.dp, top = 4.dp, bottom = 6.dp))
}

/**
 * A compact filled field (40 dp, `surfaceContainerHigh`, 1 dp `onSurfaceVariant` indicator, 4 dp top corners, padding
 * 0 4 0 12 dp, 14 sp); open or focused: a 2 dp `primary` indicator.
 */
@Composable
internal fun CompactField(
    label: String,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    placeholder: Boolean = false,
    open: Boolean = false,
    /** True when [modifier] gives the field its width (the label then takes the room); false: it wraps its content. */
    fill: Boolean = true,
    trailing: @Composable () -> Unit = {},
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()
    val shape = RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp)
    Row(
        modifier
            .height(40.dp)
            .background(colors.surfaceContainerHigh, shape)
            .hoverLayer(interactionSource, shape)
            .bottomLine(if (open || focused) 2.dp else 1.dp, if (open || focused) colors.primary else colors.onSurfaceVariant)
            .clickable(interactionSource, indication = null, role = Role.Button, onClick = onClick)
            .padding(start = 12.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (icon != null) Icon(icon, null, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
        Row(if (fill) Modifier.weight(1f) else Modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(label, style = MaterialTheme.typography.bodyMedium, color = if (placeholder) colors.onSurfaceVariant else colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = if (fill) Modifier.weight(1f, fill = false) else Modifier)
            trailing()
        }
        Icon(DatabaseSymbols.ArrowDropDown, null, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
    }
}

/**
 * A small connected button group (40 dp, 20 / 8 dp corners, `surfaceContainerHigh`; the selected one
 * `secondaryContainer` and fully round), as the sort direction, Rows and Height options use.
 */
@Composable
internal fun ConnectedToggleGroup(options: List<Pair<String, ImageVector?>>, selected: Int, onSelect: (Int) -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val spec = MaterialTheme.motionScheme.fastSpatialSpec<Dp>()
    @OptIn(ExperimentalLayoutApi::class)
    FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        options.forEachIndexed { index, (label, icon) ->
            val isSelected = index == selected
            val start by animateDpAsState(if (isSelected || index == 0) 20.dp else 8.dp, spec)
            val end by animateDpAsState(if (isSelected || index == options.lastIndex) 20.dp else 8.dp, spec)
            val shape = RoundedCornerShape(topStart = start, bottomStart = start, topEnd = end, bottomEnd = end)
            val interactionSource = remember { MutableInteractionSource() }
            val content = if (isSelected) colors.onSecondaryContainer else colors.onSurface
            Row(
                Modifier
                    .height(40.dp)
                    .background(if (isSelected) colors.secondaryContainer else colors.surfaceContainerHigh, shape)
                    .hoverLayer(interactionSource, shape, content)
                    .focusRing(interactionSource, shape)
                    .clickable(interactionSource, indication = null, role = Role.RadioButton) { onSelect(index) }
                    .semantics { contentDescription = label }
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (icon != null) Icon(icon, null, tint = content, modifier = Modifier.size(18.dp))
                Text(label, style = MaterialTheme.typography.labelLarge, color = content, maxLines = 1)
            }
        }
    }
}

// endregion

// region Query column

@Composable
private fun QueryColumn(state: DatabaseBlockState) {
    val query = state.activeQuery
    var editAsText by remember { mutableStateOf(state.settingsSection == SettingsSection.EditAsText || query.isTextOnly) }
    // A query that became text-only while typing locks the switch on.
    if (query.isTextOnly && !editAsText) editAsText = true
    val snackbars = LocalHikiSnackbars.current
    val scope = rememberCoroutineScope()
    val linked = state.linkedSaved
    ColumnHead("Query") {
        if (!linked) CopyFromButton(state)
        EditAsTextSwitch(
            checked = editAsText,
            locked = query.isTextOnly,
            onToggle = {
                if (query.isTextOnly) {
                    scope.launch { snackbars?.show("This query can only be edited as text", null, SnackbarDuration.Short) }
                } else {
                    editAsText = !editAsText
                }
            },
        )
    }
    if (state.editorMode == EditorMode.NewView && !linked && state.copyNotice == null) {
        Text(
            "A new view starts with the source only. Use “Copy from” to start from another view’s query.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 8.dp, end = 8.dp, top = 2.dp),
        )
    }
    CopyNotice(state)
    // A linked saved view (decided V7): its query is shown at 38 % and edited after inserting it.
    Column(
        if (linked) {
            Modifier.graphicsLayer { alpha = 0.38f }.pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(pass = androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                    down.consume()
                }
            }
        } else {
            Modifier
        },
    ) {
        if (editAsText) {
            EditAsTextSection(state)
        } else {
            SourceSection(state)
            ConditionsSection(state)
            SortSection(state)
        }
    }
}

/** "Edit as text" + an M3 switch (52 × 32 dp) in a 40 dp pill button; locked (38 %) for a text-only query. */
@Composable
private fun EditAsTextSwitch(checked: Boolean, locked: Boolean, onToggle: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(20.dp)
    Row(
        Modifier
            .testTag(EDIT_AS_TEXT_TAG)
            .height(40.dp)
            .hoverLayer(interactionSource, shape)
            .focusRing(interactionSource, shape)
            .clickable(interactionSource, indication = null, role = Role.Switch, onClick = onToggle)
            .padding(start = 12.dp, end = 4.dp)
            .graphicsLayer { alpha = if (locked) 0.38f else 1f },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("Edit as text", style = MaterialTheme.typography.labelLarge, color = colors.onSurface)
        Switch(checked = checked, onCheckedChange = { onToggle() })
    }
}

/** Source: the types as input chips (✕ only with more than one) and "+ Type". */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SourceSection(state: DatabaseBlockState) {
    val view = state.activeView
    val sources = state.activeQuery.sources
    val registry = state.registry
    val snackbars = LocalHikiSnackbars.current
    val scope = rememberCoroutineScope()
    var typeMenu by remember { mutableStateOf(false) }
    // A new block's dialog: "+ Type" is focused (ui-databases.md "Inserting a block").
    val addTypeFocus = remember { androidx.compose.ui.focus.FocusRequester() }
    if (state.isNewBlock && sources.isEmpty()) LaunchedEffect(Unit) { runCatching { addTypeFocus.requestFocus() } }
    Section("Source", note = "pages that implement a type, and instances of it embedded in pages") {
        FlowRow(Modifier.padding(start = 4.dp, end = 4.dp, top = 2.dp, bottom = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (typeId in sources) {
                val type = registry?.type(typeId)
                InputChip(
                    label = type?.name ?: "Removed type",
                    icon = typeIconOf(type?.icon),
                    removable = sources.size > 1,
                    onRemove = {
                        // Removing a type drops its columns, conditions and sorts (D8.2, the mockup's `syncColumnsToTypes`).
                        val catalogue = state.catalogue
                        val removedRefs = catalogue.fields.filter { it.typeId == typeId }.map { it.ref }.toSet()
                        val query = state.activeQuery
                        var group = query.group
                        if (view.kind == ViewKind.Board && (group as? GroupKey.Field)?.field in removedRefs) {
                            val other = catalogue.selects.firstOrNull { it.typeId != typeId }
                            if (other == null) {
                                scope.launch { snackbars?.show("The board groups by a property of ${type?.name}", null, SnackbarDuration.Short) }
                                return@InputChip
                            }
                            group = GroupKey.Field(other.ref)
                        }
                        state.updateQuery { current ->
                            current.copy(
                                sources = current.sources - typeId,
                                conditions = current.conditions.filter { it.field !in removedRefs },
                                sorts = current.sorts.filter { it.field !in removedRefs },
                                group = group.takeUnless { it is GroupKey.Field && it.field in removedRefs },
                            )
                        }
                        state.updateView { it.withoutColumns(removedRefs) }
                    },
                )
            }
            Box {
                AssistChip("+ Type", onClick = { typeMenu = true }, highlighted = typeMenu, modifier = Modifier.focusRequester(addTypeFocus))
                val others = registry?.allTypes?.filter { !it.deleted && it.id !in sources }?.sortedBy { it.name.lowercase() }.orEmpty()
                AnchoredMenu(expanded = typeMenu, onDismiss = { typeMenu = false }, maxHeight = 400.dp) {
                    group(label = "Types") {
                        if (others.isEmpty()) item("No other types", onClick = {}, enabled = false)
                        for (type in others) {
                            item(type.name, onClick = {
                                typeMenu = false
                                scope.launch {
                                    // Adding a type adds its preview properties as columns (D8.2 default columns).
                                    val newSources = state.activeQuery.sources + type.id
                                    val catalogue = state.backend.catalogue(newSources)
                                    val added = catalogue.fields.filter { it.typeId == type.id && it.preview && it.holderName == null }
                                    state.catalogue = catalogue
                                    val board = state.activeView.kind == ViewKind.Board && state.activeQuery.group == null
                                    state.updateQuery { current ->
                                        current.copy(
                                            sources = newSources,
                                            group = if (board) catalogue.selects.firstOrNull()?.ref?.let(GroupKey::Field) else current.group,
                                        )
                                    }
                                    state.updateView { current ->
                                        val withColumns = current.withColumns(added.map { it.ref }) { ref -> DatabaseDefaults.width(catalogue.field(ref)?.kind ?: FieldKind.Text) }
                                        if (withColumns.footerCells.isEmpty()) withColumns.withFooterCell(FieldRef.Title, footerCellOf(FooterPreset.Count)).copy(footer = current.footer) else withColumns
                                    }
                                }
                            }, leadingIcon = menuIcon(typeIconOf(type.icon)))
                        }
                    }
                }
            }
        }
    }
}

/** An input chip (32 dp, 8 dp corners, `secondaryContainer`, 18 dp type icon, ✕ when removable). */
@Composable
private fun InputChip(label: String, icon: ImageVector, removable: Boolean, onRemove: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.height(32.dp).background(colors.secondaryContainer, RoundedCornerShape(8.dp)).padding(start = 8.dp, end = if (removable) 2.dp else 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(icon, null, tint = colors.onSecondaryContainer, modifier = Modifier.size(18.dp))
        Text(label, style = MaterialTheme.typography.labelLarge, color = colors.onSecondaryContainer, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
        if (removable) SmallIconButton(DatabaseSymbols.Close, "Remove $label", onRemove, size = 28.dp, iconSize = 18.dp, tint = colors.onSecondaryContainer, hoverColor = colors.onSecondaryContainer)
    }
}

/** An outlined assist chip (32 dp, 8 dp corners, 1 dp `outline`). */
@Composable
private fun AssistChip(label: String, onClick: () -> Unit, highlighted: Boolean = false, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(8.dp)
    Box(
        modifier
            .height(32.dp)
            .border(1.dp, colors.outline, shape)
            .hoverLayer(interactionSource, shape, forced = highlighted)
            .focusRing(interactionSource, shape)
            .clickable(interactionSource, indication = null, role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, style = MaterialTheme.typography.labelLarge, color = colors.onSurface)
    }
}

@Composable
private fun ConditionsSection(state: DatabaseBlockState) {
    val conditions = state.shownConditions()
    var addOpen by remember { mutableStateOf(false) }
    Section("Conditions", note = if (conditions.size >= 2) "all must match" else null) {
        if (conditions.isEmpty()) {
            EmptyNote("No conditions: every page of the source types shows.")
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                conditions.forEachIndexed { index, _ ->
                    ConditionRow(state, index, segmentShape(index, conditions.size))
                }
            }
        }
        Box(Modifier.padding(top = 2.dp)) {
            PropertiesTextButton("+ Add condition", onClick = { addOpen = true }, height = 32.dp)
            AnchoredMenu(expanded = addOpen, onDismiss = { addOpen = false }, maxHeight = 420.dp) {
                propertyMenuGroups(state.catalogue, filterable = true) { field ->
                    addOpen = false
                    state.addCondition(newCondition(field, state))
                }
            }
        }
    }
}

/**
 * A condition row (min 52 dp, padding 6 / 4 / 6 / 8 dp, `surfaceContainerHighest`, wrapping, 8 dp between fields):
 * property, operator, value (or a "this page" chip), ✕.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ConditionRow(state: DatabaseBlockState, index: Int, shape: RoundedCornerShape) {
    val condition = state.shownConditions().getOrNull(index)?.condition ?: return
    val colors = MaterialTheme.colorScheme
    val field = state.catalogue.field(condition.field)
    val kind = field?.kind ?: FieldKind.Text
    var propertyMenu by remember { mutableStateOf(false) }
    var operatorMenu by remember { mutableStateOf(false) }
    fun update(transform: (Condition) -> Condition) {
        state.updateCondition(index, transform = transform)
    }
    FlowRow(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .background(colors.surfaceContainerHighest, shape)
            .padding(start = 8.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        // The mockup's flex bases: property 170 dp (up to 230), operator 96, value 140; the row wraps below that.
        Box(Modifier.weight(1f).widthIn(min = 170.dp, max = 230.dp)) {
            CompactField(
                label = field?.name ?: "Removed property",
                icon = fieldIcon(kind),
                open = propertyMenu,
                trailing = {
                    if (field?.ambiguous == true && field.typeName != null) TypeLabel(field.typeName)
                    if (field?.computed == true) FxMarker()
                },
                onClick = { propertyMenu = true },
                modifier = Modifier.fillMaxWidth(),
            )
            AnchoredMenu(expanded = propertyMenu, onDismiss = { propertyMenu = false }, maxHeight = 420.dp) {
                propertyMenuGroups(state.catalogue, filterable = true) { picked ->
                    propertyMenu = false
                    update { newCondition(picked, state) }
                }
            }
        }
        Box(Modifier.widthIn(min = 96.dp)) {
            CompactField(label = condition.op.words(kind), open = operatorMenu, fill = false, onClick = { operatorMenu = true }, modifier = Modifier.widthIn(min = 96.dp))
            AnchoredMenu(expanded = operatorMenu, onDismiss = { operatorMenu = false }) {
                group {
                    for (op in operatorsOf(condition.field, state)) {
                        item(op.words(kind), onClick = {
                            operatorMenu = false
                            update { current -> current.copy(op = op, operand = if (op.takesValue) current.operand.takeIf { it != Operand.None } ?: defaultOperand(kind) else Operand.None) }
                        }, trailingText = op.symbol, selected = op == condition.op)
                    }
                }
            }
        }
        if (condition.op.takesValue) {
            Box(Modifier.weight(1f).widthIn(min = 140.dp)) { ConditionValue(state, condition, kind, field, ::update) }
        } else {
            Spacer(Modifier.weight(1f))
        }
        SmallIconButton(DatabaseSymbols.Close, "Remove filter", {
            state.removeCondition(index)
            if (state.overlay is DatabaseOverlay.FilterPopover) state.overlay = null
        }, size = 32.dp, iconSize = 20.dp, tint = colors.onSurfaceVariant)
    }
}

/** The value of a condition: a field (text / number), a menu (select, tags), the date picker, or the "this page" chip. */
@Composable
private fun ConditionValue(state: DatabaseBlockState, condition: Condition, kind: FieldKind, field: CatalogueField?, update: ((Condition) -> Condition) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val operand = condition.operand
    val literal = (operand as? Operand.Literal)?.value
    var menu by remember { mutableStateOf(false) }
    if (operand is Operand.ThisField) {
        ThisPageChip(state, operand, onClear = { update { it.copy(operand = Operand.None) } })
        return
    }
    when (kind) {
        FieldKind.Select -> {
            val chosen = (literal as? LangValue.Choice)
            val label = chosen?.let { state.catalogue.choiceLabel(condition.field, it.choiceId) ?: it.label }
            CompactField(label ?: "Choose…", placeholder = label == null, open = menu, onClick = { menu = true }, modifier = Modifier.fillMaxWidth())
            AnchoredMenu(expanded = menu, onDismiss = { menu = false }) {
                group {
                    for (choice in field?.choices.orEmpty()) {
                        item(choice.label, onClick = { menu = false; update { it.copy(operand = Operand.Literal(LangValue.Choice(choice.id, choice.label))) } }, selected = chosen?.choiceId == choice.id)
                    }
                }
            }
        }
        FieldKind.Checkbox -> {
            val checked = (literal as? LangValue.Checkbox)?.value
            CompactField(when (checked) { true -> "Yes"; false -> "No"; null -> "Choose…" }, placeholder = checked == null, open = menu, onClick = { menu = true }, modifier = Modifier.fillMaxWidth())
            AnchoredMenu(expanded = menu, onDismiss = { menu = false }) {
                group {
                    for (value in listOf(true, false)) {
                        item(if (value) "Yes" else "No", onClick = { menu = false; update { it.copy(operand = Operand.Literal(LangValue.Checkbox(value))) } }, selected = checked == value)
                    }
                }
            }
        }
        FieldKind.Date -> {
            val date = (literal as? LangValue.Date)?.value
            val label = when {
                operand == Operand.Today -> "Today (relative)"
                date != null -> CalendarDate.parse(date)?.let(::formatDate) ?: date
                else -> null
            }
            Box {
                CompactField(label ?: "Pick a date", icon = DatabaseSymbols.CalendarToday, placeholder = label == null, open = menu, onClick = { menu = true }, modifier = Modifier.fillMaxWidth())
                if (menu) {
                    DockedDatePicker(
                        selected = date?.let(CalendarDate::parse),
                        allowsEmpty = false,
                        onPick = { picked -> menu = false; if (picked != null) update { it.copy(operand = Operand.Literal(LangValue.Date(picked.iso))) } },
                        onDismiss = { menu = false },
                        onRelativeToday = { menu = false; update { it.copy(operand = Operand.Today) } },
                    )
                }
            }
        }
        FieldKind.Tags, FieldKind.List -> {
            val label = (literal as? LangValue.Text)?.value
            LaunchedEffect(Unit) { if (state.workspaceTags.isEmpty()) state.workspaceTags = state.backend.workspaceTags() }
            CompactField(label?.let { "#$it" } ?: "Choose a tag", placeholder = label == null, open = menu, onClick = { menu = true }, modifier = Modifier.fillMaxWidth())
            AnchoredMenu(expanded = menu, onDismiss = { menu = false }, maxHeight = 400.dp) {
                group(label = "Tags") {
                    for (tag in state.workspaceTags) item("#$tag", onClick = { menu = false; update { it.copy(operand = Operand.Literal(LangValue.Text(tag))) } }, selected = tag == label)
                }
                thisPageGroup(state, kind) { ref -> menu = false; update { it.copy(operand = Operand.ThisField(ref)) } }
            }
        }
        else -> {
            // Text and number: a field plus a 32 dp `link` button "Use a value of this page".
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                val numeric = kind == FieldKind.Number
                val text = when (literal) {
                    is LangValue.Text -> literal.value
                    is LangValue.Number -> numberText(literal.value)
                    else -> ""
                }
                val fieldState = rememberTextFieldState(text)
                LaunchedEffect(fieldState) {
                    // Applied as typed; a number applies once it reads as one (a half-typed "-" or "1e" waits).
                    snapshotFlow { fieldState.text.toString() }.collect { typed ->
                        if (typed == text) return@collect
                        val value = if (numeric) typed.trim().toDoubleOrNull()?.let { LangValue.Number(it) } else LangValue.Text(typed)
                        if (value != null) update { it.copy(operand = Operand.Literal(value)) }
                    }
                }
                val interactionSource = remember { MutableInteractionSource() }
                val focused by interactionSource.collectIsFocusedAsState()
                Box(
                    Modifier
                        .weight(1f)
                        .height(40.dp)
                        .background(colors.surfaceContainerHigh, RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp))
                        .bottomLine(if (focused) 2.dp else 1.dp, if (focused) colors.primary else colors.onSurfaceVariant)
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (fieldState.text.isEmpty()) Text(if (kind == FieldKind.Number) "Number" else "Value", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                    BasicTextField(
                        state = fieldState,
                        interactionSource = interactionSource,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface),
                        cursorBrush = SolidColor(colors.primary),
                        lineLimits = TextFieldLineLimits.SingleLine,
                        modifier = Modifier.fillMaxWidth().testTag("condition-value"),
                    )
                }
                Box {
                    DatabaseTooltip("Use a value of this page") {
                        SmallIconButton(DatabaseSymbols.Link, "Use a value of this page", { menu = true }, size = 32.dp, iconSize = 20.dp, tint = colors.onSurfaceVariant)
                    }
                    AnchoredMenu(expanded = menu, onDismiss = { menu = false }, alignEnd = true) {
                        thisPageGroup(state, kind) { ref -> menu = false; update { it.copy(operand = Operand.ThisField(ref)) } }
                    }
                }
            }
        }
    }
}

/**
 * "This page (Physics here)": the host page's title and its properties of a matching kind, each with its current
 * value as hint (proposed 11: text, number and tags conditions only).
 */
private fun io.hiki.app.ui.menu.HikiMenuScope.thisPageGroup(state: DatabaseBlockState, kind: FieldKind, onPick: (FieldRef) -> Unit) {
    val host = state.hostPage ?: return
    val matching = host.fields.filter { (field, _) ->
        when (kind) {
            FieldKind.Tags -> field.kind == FieldKind.Tags || field.kind == FieldKind.Text || field.kind == FieldKind.Title
            FieldKind.Number -> field.kind == FieldKind.Number
            else -> field.kind == FieldKind.Text || field.kind == FieldKind.Title
        }
    }
    group(label = "This page (${host.title.ifEmpty { "Untitled" }} here)") {
        if (matching.isEmpty()) item("No matching property", onClick = {}, enabled = false)
        for ((field, value) in matching) item(field.name, onClick = { onPick(field.ref) }, leadingIcon = menuIcon(fieldIcon(field)), trailingText = value ?: "empty")
    }
}

/** The "this page" chip: 32 dp, 8 dp corners, `secondaryContainer`: the host's icon, "This page · subjectTag", its value, ✕. */
@Composable
private fun ThisPageChip(state: DatabaseBlockState, operand: Operand.ThisField, onClear: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val host = state.hostPage
    val entry = host?.fields?.firstOrNull { it.first.ref == operand.field }
    val name = entry?.first?.name ?: fieldName(operand.field, state)
    Row(
        Modifier.height(32.dp).background(colors.secondaryContainer, RoundedCornerShape(8.dp)).padding(start = 8.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(typeIconOf(host?.iconKey), null, tint = colors.onSecondaryContainer, modifier = Modifier.size(18.dp))
        Text("This page · $name", style = MaterialTheme.typography.labelLarge, color = colors.onSecondaryContainer, maxLines = 1)
        val value = entry?.second
        if (value != null) {
            Text("= $value", style = MaterialTheme.typography.labelLarge, color = colors.onSecondaryContainer.copy(alpha = 0.8f), maxLines = 1)
        } else {
            Text("not on this page", style = MaterialTheme.typography.labelLarge, color = colors.error, maxLines = 1)
        }
        SmallIconButton(DatabaseSymbols.Close, "Use a fixed value instead", onClear, size = 24.dp, iconSize = 16.dp, tint = colors.onSecondaryContainer, hoverColor = colors.onSecondaryContainer)
    }
}

/** Sort rows (property, Ascending / Descending, ✕) and Group (a table) or "Columns by" (a board). */
@Composable
private fun SortSection(state: DatabaseBlockState) {
    val query = state.activeQuery
    val colors = MaterialTheme.colorScheme
    var addOpen by remember { mutableStateOf(false) }
    Section("Sort") {
        if (query.sorts.isEmpty()) EmptyNote("Not sorted.")
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            query.sorts.forEachIndexed { index, sort ->
                var menu by remember { mutableStateOf(false) }
                val field = state.catalogue.field(sort.field)
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 52.dp).background(colors.surfaceContainerHighest, segmentShape(index, query.sorts.size)).padding(start = 8.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(Modifier.weight(1f, fill = false).widthIn(max = 200.dp)) {
                            CompactField(field?.name ?: "Removed property", icon = fieldIcon(field?.kind ?: FieldKind.Text), open = menu, onClick = { menu = true }, modifier = Modifier.fillMaxWidth())
                            AnchoredMenu(expanded = menu, onDismiss = { menu = false }, maxHeight = 420.dp) {
                                propertyMenuGroups(state.catalogue) { picked ->
                                    menu = false
                                    state.updateQuery { it.copy(sorts = it.sorts.mapIndexed { sortIndex, key -> if (sortIndex == index) key.copy(field = picked.ref) else key }) }
                                }
                            }
                        }
                        ConnectedToggleGroup(
                            listOf("Ascending" to DatabaseSymbols.ArrowUpward, "Descending" to DatabaseSymbols.ArrowDownward),
                            selected = if (sort.descending) 1 else 0,
                            onSelect = { choice -> state.updateQuery { it.copy(sorts = it.sorts.mapIndexed { sortIndex, key -> if (sortIndex == index) key.copy(descending = choice == 1) else key }) } },
                        )
                    }
                    SmallIconButton(DatabaseSymbols.Close, "Remove sort", { state.updateQuery { it.copy(sorts = it.sorts.filterIndexed { sortIndex, _ -> sortIndex != index }) } }, size = 32.dp, iconSize = 20.dp, tint = colors.onSurfaceVariant)
                }
            }
        }
        Box(Modifier.padding(top = 2.dp)) {
            PropertiesTextButton("+ Add sort", onClick = { addOpen = true }, height = 32.dp)
            AnchoredMenu(expanded = addOpen, onDismiss = { addOpen = false }, maxHeight = 420.dp) {
                propertyMenuGroups(state.catalogue) { picked ->
                    addOpen = false
                    state.updateQuery { it.copy(sorts = it.sorts + SortKey(picked.ref)) }
                }
            }
        }
        GroupPart(state)
    }
}

@Composable
private fun GroupPart(state: DatabaseBlockState) {
    val view = state.activeView
    val colors = MaterialTheme.colorScheme
    val board = view.kind == ViewKind.Board
    var menu by remember { mutableStateOf(false) }
    // A board's grouping is its swimlanes (ui-databases.md "Board: columns and swimlanes"); its columns are a kind setting.
    Row(Modifier.fillMaxWidth().heightIn(min = 36.dp).padding(start = 8.dp, end = 8.dp, top = 8.dp, bottom = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(if (board) "Swimlanes" else "Group", style = SectionHeaderStyle(), color = colors.onSurfaceVariant)
        if (board) Text("groups the cards into rows across the columns · optional", style = SectionHeaderStyle().copy(fontWeight = FontWeight.Normal), color = colors.onSurfaceVariant)
    }
    val group = state.activeQuery.group
    val groupName = when (group) {
        null -> null
        GroupKey.Tags -> "Tags"
        is GroupKey.Field -> fieldName(group.field, state)
        is GroupKey.MatchingPage -> state.registry?.type(group.typeId)?.name ?: "Page"
    }
    val columnsKey = view.board?.columns
    val pickMenu: @Composable () -> Unit = {
        AnchoredMenu(expanded = menu, onDismiss = { menu = false }, minWidth = 280.dp, maxHeight = 420.dp) {
            group { item(if (board) "No swimlanes" else "Don’t group", onClick = { menu = false; state.updateQuery { it.copy(group = null) } }, selected = group == null) }
            group(label = "Page") { item("Tags", onClick = { menu = false; state.updateQuery { it.copy(group = GroupKey.Tags) } }, trailingText = "a group per tag", leadingIcon = menuIcon(DatabaseSymbols.Sell), selected = group == GroupKey.Tags) }
            propertyMenuGroups(
                state.catalogue,
                only = { it.typeId != null && it.holderName == null && (it.kind == FieldKind.Select || it.kind == FieldKind.Text) && !it.computed },
                disabled = { field -> if (board && field.ref.fieldKey == columnsKey) "the columns" else null },
                selected = { field -> (group as? GroupKey.Field)?.field == field.ref },
            ) { picked ->
                menu = false
                state.updateQuery { it.copy(group = GroupKey.Field(picked.ref)) }
            }
        }
    }
    if (groupName == null) {
        EmptyNote(if (board) "No swimlanes: one row of columns." else "Not grouped.")
        Box(Modifier.padding(top = 2.dp)) {
            PropertiesTextButton(if (board) "+ Add swimlanes" else "+ Group by", onClick = { menu = true }, height = 32.dp)
            pickMenu()
        }
    } else {
        // One row (decided 2026-11-25): the group field, its Order as a connected button group at the end, the ✕.
        GroupRowLayout(
            Modifier.fillMaxWidth().testTag(GROUP_ROW_TAG).heightIn(min = 52.dp).background(colors.surfaceContainerHighest, RoundedCornerShape(12.dp)).padding(start = 8.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
            field = {
                Box {
                    CompactField(groupName, icon = DatabaseSymbols.Workspaces, open = menu, onClick = { menu = true }, modifier = Modifier.fillMaxWidth().testTag(GROUP_FIELD_TAG))
                    pickMenu()
                }
            },
            order = { GroupOrderButton(state, group!!, board) },
            remove = {
                SmallIconButton(DatabaseSymbols.Close, if (board) "No swimlanes" else "Don’t group", { state.updateQuery { it.copy(group = null, groupOrder = null) } }, size = 32.dp, iconSize = 20.dp, tint = colors.onSurfaceVariant)
            },
        )
    }
}

/** The group field's widest, and its narrowest before the Order button wraps to a second line. */
private val GROUP_FIELD_WIDTH = 230.dp
private val GROUP_FIELD_MIN_WIDTH = 120.dp

/** The Order button's label segment at its widest (a longer label ends with an ellipsis; the tooltip has it whole). */
private val GROUP_ORDER_LABEL_MAX_WIDTH = 168.dp

/** Test tags of the Group / Swimlanes part. */
const val GROUP_ROW_TAG = "database-group-row"
const val GROUP_FIELD_TAG = "database-group-field"
const val GROUP_ORDER_BUTTON_TAG = "database-group-order-button"
const val GROUP_ORDER_TAG = "database-group-order"
const val GROUP_ORDER_DIRECTION_TAG = "database-group-order-direction"

/**
 * The group row's layout: the field at the start (at most [GROUP_FIELD_WIDTH]), the ✕ at the end and the Order button
 * just before it, all centred on the row's centre line; the field shrinks to make room. When that would leave the
 * field less than [GROUP_FIELD_MIN_WIDTH], the Order button wraps to a second line, 8 dp below, at the field's start.
 */
@Composable
private fun GroupRowLayout(modifier: Modifier, field: @Composable () -> Unit, order: @Composable () -> Unit, remove: @Composable () -> Unit) {
    Layout(contents = listOf(field, order, remove), modifier = modifier) { (fieldMeasurables, orderMeasurables, removeMeasurables), constraints ->
        val gap = 8.dp.roundToPx()
        val width = constraints.maxWidth
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val removePlaceable = removeMeasurables.first().measure(loose)
        val beforeRemove = (width - removePlaceable.width - gap).coerceAtLeast(0)
        val orderPlaceable = orderMeasurables.firstOrNull()?.measure(loose.copy(maxWidth = beforeRemove))
        val orderWidth = orderPlaceable?.width ?: 0
        val sharedRoom = if (orderPlaceable == null) beforeRemove else beforeRemove - orderWidth - gap
        val wrapped = orderPlaceable != null && sharedRoom < GROUP_FIELD_MIN_WIDTH.roundToPx()
        val fieldWidth = (if (wrapped) beforeRemove else sharedRoom).coerceIn(0, GROUP_FIELD_WIDTH.roundToPx())
        val fieldPlaceable = fieldMeasurables.first().measure(loose.copy(minWidth = fieldWidth, maxWidth = fieldWidth))
        val lineItems = listOfNotNull(fieldPlaceable, removePlaceable, orderPlaceable?.takeIf { !wrapped })
        val firstLine = maxOf(lineItems.maxOf { it.height }, if (wrapped) 0 else constraints.minHeight)
        val height = maxOf(constraints.minHeight, if (wrapped) firstLine + gap + orderPlaceable!!.height else firstLine)
        layout(width, height) {
            fun centred(placeable: androidx.compose.ui.layout.Placeable) = (firstLine - placeable.height) / 2
            fieldPlaceable.place(0, centred(fieldPlaceable))
            removePlaceable.place(width - removePlaceable.width, centred(removePlaceable))
            if (orderPlaceable != null) {
                if (wrapped) orderPlaceable.place(0, firstLine + gap)
                else orderPlaceable.place(width - removePlaceable.width - gap - orderWidth, centred(orderPlaceable))
            }
        }
    }
}

/**
 * The groups' Order (decided 2026-11-25): the default order (choice order for a select), Count, or a total (Average,
 * Sum, Min, Max) of a number or date property of the rows, each ascending or descending. It writes the group `.sort(…)`
 * after `.group(…)`; "No value" stays last whatever the order. A connected button group (M3 Expressive, small: 40 dp,
 * 2 dp gap, full outer and 8 dp inner corners, `surfaceContainerHigh`) at the end of the group row: the label segment
 * opens the order menu, the arrow segment toggles the direction.
 */
@Composable
private fun GroupOrderButton(state: DatabaseBlockState, group: GroupKey, board: Boolean) {
    val colors = MaterialTheme.colorScheme
    val order = state.activeQuery.groupOrder
    var menu by remember { mutableStateOf(false) }
    var totalMenu by remember { mutableStateOf<GroupTotal?>(null) }
    val defaultLabel = defaultGroupOrderLabel(group, state)
    fun nameOf(field: FieldRef) = fieldName(field, state)
    val label = when (val by = order?.by) {
        null, GroupOrderBy.Key -> defaultLabel
        GroupOrderBy.Count -> "Count"
        is GroupOrderBy.Total -> "${by.total.shortLabel} ${nameOf(by.field)}"
    }
    val fullLabel = when (val by = order?.by) {
        is GroupOrderBy.Total -> "${by.total.label} of ${nameOf(by.field)}"
        else -> label
    }
    fun pick(by: GroupOrderBy) {
        menu = false
        totalMenu = null
        state.updateQuery { query ->
            val descending = query.groupOrder?.descending ?: false
            query.copy(groupOrder = if (by == GroupOrderBy.Key && !descending) null else GroupOrder(by, descending))
        }
    }
    val descending = order?.descending == true
    Row(Modifier.testTag(GROUP_ORDER_BUTTON_TAG), horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
        Box {
            val labelShape = RoundedCornerShape(topStart = 20.dp, bottomStart = 20.dp, topEnd = 8.dp, bottomEnd = 8.dp)
            val labelSource = remember { MutableInteractionSource() }
            val labelContent = if (menu) colors.onSecondaryContainer else colors.onSurface
            DatabaseTooltip("Order of the ${if (board) "swimlanes" else "groups"}: $fullLabel") {
                Row(
                    Modifier
                        .height(40.dp)
                        .widthIn(max = GROUP_ORDER_LABEL_MAX_WIDTH)
                        .background(if (menu) colors.secondaryContainer else colors.surfaceContainerHigh, labelShape)
                        .hoverLayer(labelSource, labelShape, labelContent)
                        .focusRing(labelSource, labelShape)
                        .clickable(labelSource, indication = null, role = Role.Button) { menu = true }
                        .semantics { contentDescription = "Order of the ${if (board) "swimlanes" else "groups"}: $fullLabel" }
                        .testTag(GROUP_ORDER_TAG)
                        .padding(start = 14.dp, end = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(label, style = MaterialTheme.typography.labelLarge, color = labelContent, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    Icon(DatabaseSymbols.ArrowDropDown, null, tint = labelContent, modifier = Modifier.size(18.dp))
                }
            }
            AnchoredMenu(expanded = menu, onDismiss = { menu = false; totalMenu = null }, minWidth = 280.dp, maxHeight = 420.dp) {
                group(label = if (board) "Order the swimlanes" else "Order the groups") {
                    item(defaultLabel, onClick = { pick(GroupOrderBy.Key) }, trailingText = "the default", selected = order == null || order.by == GroupOrderBy.Key)
                    item("Count", onClick = { pick(GroupOrderBy.Count) }, trailingText = "rows in each", selected = order?.by == GroupOrderBy.Count)
                }
                group(label = "A total of each") {
                    for (total in GroupTotal.entries) {
                        val dates = total == GroupTotal.Min || total == GroupTotal.Max
                        val fields = state.catalogue.fields.filter { field ->
                            field.typeId != null && field.holderName == null && (field.kind == FieldKind.Number || (dates && field.kind == FieldKind.Date))
                        }
                        val current = (order?.by as? GroupOrderBy.Total)?.takeIf { it.total == total }
                        submenu(
                            total.label,
                            expanded = totalMenu == total,
                            onExpandedChange = { totalMenu = if (it) total else null },
                            trailingText = current?.let { nameOf(it.field) } ?: if (dates) "number or date" else "number",
                            enabled = fields.isNotEmpty(),
                        ) {
                            group {
                                for (field in fields) {
                                    item(
                                        if (field.ambiguous && field.typeName != null) "${field.name} [${field.typeName}]" else field.name,
                                        onClick = { pick(GroupOrderBy.Total(total, field.ref)) },
                                        leadingIcon = menuIcon(fieldIcon(field)),
                                        selected = current?.field == field.ref,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        val directionShape = RoundedCornerShape(topStart = 8.dp, bottomStart = 8.dp, topEnd = 20.dp, bottomEnd = 20.dp)
        val directionSource = remember { MutableInteractionSource() }
        DatabaseTooltip(if (descending) "Descending" else "Ascending") {
            Box(
                Modifier
                    .size(40.dp)
                    .background(colors.surfaceContainerHigh, directionShape)
                    .hoverLayer(directionSource, directionShape)
                    .focusRing(directionSource, directionShape)
                    .clickable(directionSource, indication = null, role = Role.Button) {
                        state.updateQuery { query ->
                            val next = GroupOrder(query.groupOrder?.by ?: GroupOrderBy.Key, descending = !descending)
                            query.copy(groupOrder = next.takeIf { it != GroupOrder(GroupOrderBy.Key) })
                        }
                    }
                    .semantics { contentDescription = if (descending) "Descending" else "Ascending" }
                    .testTag(GROUP_ORDER_DIRECTION_TAG),
                contentAlignment = Alignment.Center,
            ) {
                Icon(if (descending) DatabaseSymbols.ArrowDownward else DatabaseSymbols.ArrowUpward, null, tint = colors.onSurface, modifier = Modifier.size(18.dp))
            }
        }
    }
}

internal val GroupTotal.label: String
    get() = when (this) {
        GroupTotal.Average -> "Average"
        GroupTotal.Sum -> "Sum"
        GroupTotal.Min -> "Min"
        GroupTotal.Max -> "Max"
    }

/** The total's name on the Order button, where room is short ("Avg estimate"). */
private val GroupTotal.shortLabel: String
    get() = if (this == GroupTotal.Average) "Avg" else label

/** The default group order's name: a select's choice order; text and tags alphabetical; pages by title; values ascending. */
private fun defaultGroupOrderLabel(group: GroupKey, state: DatabaseBlockState): String = when (group) {
    GroupKey.Tags -> "Alphabetical"
    is GroupKey.MatchingPage -> "By title"
    is GroupKey.Field -> when (state.catalogue.field(group.field)?.kind) {
        FieldKind.Select -> "Choice order"
        FieldKind.Number, FieldKind.Date -> "By value"
        else -> "Alphabetical"
    }
}

/**
 * Edit as text (ui-databases.md "Edit as text"): the shared code field (multi-line, 4 lines, label "Query", `this` =
 * the host page), its status line and the help line. Text that checks applies as you type (D2: the code is the query;
 * the builder shows it when it can, else the query is text-only); broken text isn't applied, the view keeps the last
 * working query.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EditAsTextSection(state: DatabaseBlockState) {
    val view = state.activeView
    val query = state.activeQuery
    val colors = MaterialTheme.colorScheme
    val context = state.languageContext(FormulaPlace.Query)
    val field = rememberHikiCodeFieldState(view.query.text)
    // "Back to the builder's query": the query the dialog opened with, when the builder could show it.
    val builderText = remember { view.query.text.takeIf { query.builder != null } }
    // One section with the code field; its label "Query" names it (no section header).
    Section("") {
        if (context == null) {
            EmptyNote("Loading…")
            return@Section
        }
        HikiCodeField(
            state = field,
            language = AppLanguage,
            context = context,
            label = "Query",
            showResultType = false,
            autofocus = true,
            onChange = { text, analysis -> if (analysis.error == null) state.updateView { it.copy(query = it.query.copy(text = text)) } },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp).testTag(EDIT_AS_TEXT_FIELD_TAG),
        )
        val fieldError = field.analysis.error
        Row(Modifier.padding(start = 16.dp, end = 8.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            val statusStyle = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 16.sp)
            when {
                fieldError != null -> {
                    Icon(DatabaseSymbols.Error, null, tint = colors.error, modifier = Modifier.size(16.dp))
                    Text("${fieldError.message.trimEnd('.')}. Not applied yet.", style = statusStyle, color = colors.error, modifier = Modifier.weight(1f, fill = false))
                }
                query.isTextOnly -> {
                    Icon(DatabaseSymbols.Lock, null, tint = colors.tertiary, modifier = Modifier.size(16.dp))
                    Text("This query can only be edited as text", style = statusStyle.copy(fontWeight = FontWeight.Medium), color = colors.tertiary)
                    if (builderText != null && builderText != view.query.text) {
                        PropertiesTextButton("Back to the builder’s query", onClick = {
                            field.setText(builderText)
                            state.updateView { it.copy(query = it.query.copy(text = builderText)) }
                        }, height = 28.dp)
                    }
                }
                else -> {
                    Icon(DatabaseSymbols.Sync, null, tint = colors.onSurfaceVariant, modifier = Modifier.size(16.dp))
                    Text("Same query as the builder: changes apply as you type", style = statusStyle, color = colors.onSurfaceVariant)
                }
            }
        }
        FlowRow(
            Modifier.padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            val helpStyle = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 16.sp)
            Text("Examples:", style = helpStyle, color = colors.onSurfaceVariant)
            for (example in listOf("pages(Type)", ".where(a && b)", "\"school\" in it.tags()", "this.subjectTag in it.tags()", "it.due > today()", "it.author == null", ".group(it.kind)", ".sort(desc(it.grade))")) {
                Box(Modifier.background(colors.surfaceContainerHighest, RoundedCornerShape(6.dp)).padding(horizontal = 6.dp, vertical = 2.dp)) {
                    Text(example, style = TextStyle(fontFamily = HikiFonts.monospace, fontSize = 12.sp, color = colors.onSurface, fontFeatureSettings = io.hiki.app.code.NoLigatures))
                }
            }
            Text("Ctrl+Space for suggestions. With ||, !, val or a formula the query can only be edited as text.", style = helpStyle, color = colors.onSurfaceVariant)
        }
    }
}

// endregion

// region Properties column

/** The properties picker (ui-databases.md "Properties column"): search, "Shown" (click hides, drag reorders), "Hidden". */
@Composable
private fun PropertiesColumn(state: DatabaseBlockState) {
    val view = state.activeView
    val colors = MaterialTheme.colorScheme
    val board = view.kind == ViewKind.Board
    ColumnHead(if (board) "Card properties" else "Properties") {
        Text("${view.shownColumns().size + 1} shown", style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp), color = colors.onSurfaceVariant, modifier = Modifier.padding(end = 8.dp))
    }
    val search = rememberTextFieldState()
    val query = search.text.toString().trim().lowercase()
    fun matches(field: CatalogueField) = query.isEmpty() || field.name.lowercase().contains(query) || field.typeName?.lowercase()?.contains(query) == true
    // Search: 48 dp, fully rounded, `surfaceContainerHighest`.
    Row(
        Modifier.padding(top = 8.dp).fillMaxWidth().height(48.dp).background(colors.surfaceContainerHighest, CircleShape).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(DatabaseSymbols.Search, null, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
        Box(Modifier.weight(1f)) {
            if (search.text.isEmpty()) Text("Search properties", style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant)
            BasicTextField(search, textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface), cursorBrush = SolidColor(colors.primary), lineLimits = TextFieldLineLimits.SingleLine, modifier = Modifier.fillMaxWidth())
        }
    }
    val shownFields = view.shownColumns().mapNotNull { column -> state.catalogue.field(column.field) }
    Section("Shown", note = "click to hide · drag to reorder") {
        val visible = (listOf(Catalogue.TitleField) + shownFields).filter { matches(it) }
        if (visible.isEmpty()) {
            EmptyNote("No shown property matches.")
        } else {
            ShownList(state, visible, board)
        }
    }
    val hidden = state.catalogue.fields.filter { field -> !view.isShown(field.ref) }
    Section("Hidden", note = "click to show") {
        if (hidden.isEmpty()) {
            EmptyNote("All shown")
            return@Section
        }
        val groups = buildList {
            add(Triple<String?, String?, List<CatalogueField>>("Page", null, state.catalogue.fields.filter { it.typeId == null && it.ref != FieldRef.Title }))
            for (type in state.catalogue.types) add(Triple(type.name, type.icon, state.catalogue.fields.filter { it.typeId == type.id }))
        }
        var anyMatch = false
        for ((name, icon, fields) in groups) {
            val hiddenHere = fields.filter { it in hidden && matches(it) }
            if (hiddenHere.isEmpty()) continue
            anyMatch = true
            val shownCount = fields.count { it !in hidden }
            Row(Modifier.fillMaxWidth().heightIn(min = 40.dp).padding(start = 8.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (icon != null || name != "Page") Icon(typeIconOf(icon), null, tint = colors.onSurfaceVariant, modifier = Modifier.size(18.dp))
                Text(name.orEmpty(), style = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold), color = colors.onSurface)
                Text("$shownCount of ${fields.size} shown", style = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp), color = colors.onSurfaceVariant)
                Spacer(Modifier.weight(1f))
                if (shownCount > 0) PropertiesTextButton("Hide all", onClick = { state.updateView { view -> view.withoutColumns(fields.map { it.ref }) } }, height = 32.dp)
                PropertiesTextButton("Show all", onClick = { state.updateView { view -> view.withColumns(hiddenHere.map { it.ref }) { ref -> DatabaseDefaults.width(state.catalogue.field(ref)?.kind ?: FieldKind.Text) } } }, height = 32.dp)
            }
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                hiddenHere.forEachIndexed { index, field ->
                    PickerRow(field, shown = false, shape = segmentShape(index, hiddenHere.size), onClick = {
                        state.updateView { view -> view.withColumns(listOf(field.ref)) { DatabaseDefaults.width(field.kind) } }
                    })
                }
            }
        }
        if (!anyMatch) EmptyNote("No hidden property matches.")
    }
}

/** The "Shown" list: Title pinned first, then the shown properties; click hides; drag reorders (6 dp threshold). */
@Composable
private fun ShownList(state: DatabaseBlockState, fields: List<CatalogueField>, board: Boolean) {
    val density = LocalDensity.current
    var dragIndex by remember { mutableIntStateOf(-1) }
    var dragOffset by remember { mutableFloatStateOf(0f) }
    val rowHeightPx = with(density) { 46.dp.toPx() }
    val target = if (dragIndex > 0) (dragIndex + (dragOffset / rowHeightPx).roundToInt()).coerceIn(1, fields.lastIndex) else -1
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        fields.forEachIndexed { index, field ->
            val title = field.ref == FieldRef.Title
            Box(
                Modifier
                    .then(if (index == dragIndex) Modifier.graphicsLayer { translationY = dragOffset; shadowElevation = 6.dp.toPx(); shape = RoundedCornerShape(12.dp) } else Modifier)
                    .then(
                        if (title) {
                            Modifier
                        } else {
                            Modifier.pointerInput(field.ref) {
                                awaitEachGesture {
                                    val down = awaitFirstDown(requireUnconsumed = false)
                                    val threshold = 6.dp.toPx()
                                    var dragging = false
                                    while (true) {
                                        val event = awaitPointerEvent()
                                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                        if (!change.pressed) break
                                        val dy = change.position.y - down.position.y
                                        if (!dragging && kotlin.math.abs(dy) > threshold) {
                                            dragging = true
                                            dragIndex = index
                                        }
                                        if (dragging) {
                                            change.consume()
                                            dragOffset = dy
                                        }
                                    }
                                    if (dragging) {
                                        val to = (index + (dragOffset / rowHeightPx).roundToInt()).coerceIn(1, fields.lastIndex)
                                        dragIndex = -1
                                        dragOffset = 0f
                                        if (to != index) {
                                            state.updateView { view -> view.withColumnMoved(field.ref, to - 1) }
                                        }
                                    }
                                }
                            }
                        },
                    ),
            ) {
                PickerRow(
                    field,
                    shown = true,
                    pinnedNote = if (title) (if (board) "card title" else "always first") else null,
                    shape = segmentShape(index, fields.size),
                    onClick = { if (!title) state.updateView { view -> view.withoutColumns(listOf(field.ref)) } },
                )
                if (target == index && dragIndex != index && dragIndex > 0) {
                    Box(Modifier.align(if (target > dragIndex) Alignment.BottomCenter else Alignment.TopCenter).fillMaxWidth().height(3.dp).background(MaterialTheme.colorScheme.primary, RoundedCornerShape(2.dp)))
                }
            }
        }
    }
}

/**
 * A picker row (44 dp, padding 4 / 8 dp, 10 dp gaps, hover 6 %): drag handle (shown) or nothing, the kind icon, the name
 * with type label and `fx`, and the eye (`visibility` in `primary` / `visibility_off`). Title is pinned (`lock`).
 */
@Composable
private fun PickerRow(field: CatalogueField, shown: Boolean, shape: RoundedCornerShape, pinnedNote: String? = null, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .background(colors.surfaceContainerHighest, shape)
            .then(if (hovered && pinnedNote == null) Modifier.background(colors.onSurface.copy(alpha = 0.06f), shape) else Modifier)
            .hoverable(interactionSource)
            .focusRing(interactionSource, shape)
            .clickable(interactionSource, indication = null, enabled = pinnedNote == null, role = Role.Button, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (shown) Icon(if (pinnedNote != null) DatabaseSymbols.Lock else DatabaseSymbols.DragIndicator, null, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
        Icon(fieldIcon(field), null, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(field.name, style = MaterialTheme.typography.bodyMedium, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            if (field.ambiguous && field.typeName != null) TypeLabel(field.typeName, container = colors.surfaceContainerHigh)
            if (field.computed) FxMarker()
            if (pinnedNote != null) Text(pinnedNote, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
        if (pinnedNote == null) {
            Icon(if (shown) DatabaseSymbols.Visibility else DatabaseSymbols.VisibilityOff, if (shown) "Shown" else "Hidden", tint = if (shown) colors.primary else colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
        }
    }
}

// endregion

// region Options column

/** Options (ui-databases.md "Options column"): a segmented list of 44 dp rows. */
@Composable
private fun OptionsColumn(state: DatabaseBlockState) {
    val view = state.activeView
    ColumnHead("Options")
    // Rows and the footers moved into the view row (the kind's settings); what isn't kind-specific stays here.
    val rows = buildList<@Composable (RoundedCornerShape) -> Unit> {
        add { shape ->
            OptionRow(DatabaseSymbols.Warning, "Show incomplete pages", shape = shape) {
                Switch(view.showIncomplete, onCheckedChange = { checked -> state.updateView { it.copy(showIncomplete = checked) } })
            }
        }
        add { shape ->
            OptionRow(DatabaseSymbols.Height, "Height", note = "this block, every view", shape = shape, wrap = true) {
                val height = state.config.height
                ConnectedToggleGroup(
                    listOf("Up to ½ screen" to null, "Fixed · ${(height as? BlockHeight.Fixed)?.px ?: DatabaseDefaults.FixedHeightDefault} px" to null, "All rows" to null),
                    when (height) {
                        BlockHeight.Fit -> 0
                        is BlockHeight.Fixed -> 1
                        BlockHeight.All -> 2
                    },
                    { choice ->
                        state.setHeight(
                            when (choice) {
                                0 -> BlockHeight.Fit
                                1 -> (height as? BlockHeight.Fixed) ?: BlockHeight.Fixed(DatabaseDefaults.FixedHeightDefault)
                                else -> BlockHeight.All
                            },
                        )
                    },
                )
            }
        }
    }
    Column(Modifier.padding(top = 8.dp).background(MaterialTheme.colorScheme.surfaceContainer, RoundedCornerShape(20.dp)).padding(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        rows.forEachIndexed { index, row -> row(segmentShape(index, rows.size)) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OptionRow(icon: ImageVector?, label: String, shape: RoundedCornerShape, note: String? = null, indent: Dp = 0.dp, wrap: Boolean = false, control: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    FlowRow(
        Modifier.fillMaxWidth().heightIn(min = 44.dp).background(colors.surfaceContainerHighest, shape).padding(start = 12.dp + indent, end = 8.dp, top = 4.dp, bottom = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Row(Modifier.heightIn(min = 36.dp).weight(1f, fill = !wrap), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (icon != null) Icon(icon, null, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
            Column {
                Text(label, style = MaterialTheme.typography.bodyMedium, color = colors.onSurface)
                if (note != null) Text(note, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
        }
        control()
    }
}

// endregion

@Suppress("unused")
private val unusedColor = Color.Unspecified

@Suppress("unused")
private fun unusedOffset() = Modifier.offset(0.dp)

/** A condition's starting value for an operator that takes one: today for dates, an empty text for texts; else none yet. */
internal fun defaultOperand(kind: FieldKind): Operand = when (kind) {
    FieldKind.Date -> Operand.Today
    FieldKind.Text, FieldKind.Title -> Operand.Literal(LangValue.Text(""))
    else -> Operand.None
}
