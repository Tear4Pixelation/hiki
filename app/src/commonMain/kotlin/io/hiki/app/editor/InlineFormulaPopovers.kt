package io.hiki.app.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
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
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import io.hiki.app.code.AppLanguage
import io.hiki.app.code.HikiCode
import io.hiki.app.code.HikiCodeField
import io.hiki.app.code.rememberHikiCodeFieldState
import io.hiki.app.databases.DatabaseBackend
import io.hiki.app.databases.FxMarker
import io.hiki.app.icons.DatabaseSymbols
import io.hiki.app.icons.EditorSymbols
import io.hiki.app.icons.SearchSymbols
import io.hiki.app.ui.ClaimEditorKeys
import io.hiki.app.ui.keepsFocusInside
import io.hiki.app.ui.menu.HikiMenu
import io.hiki.app.ui.menu.HikiMenuDefaults
import io.hiki.core.databases.planCellEdit
import io.hiki.core.embeds.InlineFormulas
import io.hiki.core.embeds.LinkableProperty
import io.hiki.core.lang.FormulaPlace
import io.hiki.core.lang.LangContext
import io.hiki.core.lang.LangSchema
import io.hiki.core.lang.formatValue
import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.ValueType
import io.hiki.core.properties.TypeRegistry
import io.hiki.core.query.CellState
import io.hiki.core.query.CellValue
import io.hiki.core.query.InlineFormulaRequest
import io.hiki.core.query.InlineFormulaState
import io.hiki.core.query.LinkedValue
import kotlinx.coroutines.launch

/*
 * The editor's inline formula UI (docs/editor.md §13, ui-databases.md "Properties and formulas in page text"): the live
 * values, the `{=` / Edit formula code field, the chip popover (formula popover; a linked property's value edited in
 * place on its page) and the `/link-property` picker (page → property → optional label).
 */

/** Test tags. */
const val FORMULA_FIELD_POPOVER_TAG = "inline-formula-field"
const val FORMULA_FIELD_DONE_TAG = "inline-formula-done"
const val CHIP_POPOVER_TAG = "inline-formula-popover"
const val CHIP_VALUE_EDITOR_TAG = "inline-formula-value"
const val LINK_PROPERTY_PICKER_TAG = "link-property-picker"

/**
 * Keeps [InlineFormulaValues] of [editor] up to date: one engine flow per distinct formula on the page (D9.3), started
 * when a formula appears and stopped when it is gone.
 */
@Composable
internal fun ObserveInlineFormulas(editor: PageEditorState, backend: DatabaseBackend) {
    val cache = remember(editor) { HashMap<String, List<String>>() }
    val codes = run {
        val seen = LinkedHashSet<String>()
        val texts = HashSet<String>()
        for (block in editor.blocks) {
            val text = block.text
            if (!text.contains("{=")) continue
            texts += text
            seen += cache.getOrPut(text) { InlineFormulas.of(text).map { InlineFormulaValues.chipKey(it.source) } }
        }
        cache.keys.retainAll(texts)
        seen
    }
    for (code in codes) {
        key(code) {
            LaunchedEffect(editor, backend, code) {
                backend.observeInlineFormula(InlineFormulaRequest(editor.pageId, code)).collect { result -> editor.formulaValues.put(code, result) }
            }
        }
    }
}

/** Opens a popup at [rect] (in its parent's coordinates): below it, above when there is no room, inside the window. */
internal class AtRect(private val rect: IntRect, private val gap: Int) : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset {
        val margin = 8
        val left = anchorBounds.left + rect.left
        val below = anchorBounds.top + rect.bottom + gap
        val above = anchorBounds.top + rect.top - gap - popupContentSize.height
        val y = if (below + popupContentSize.height <= windowSize.height - margin || above < margin) below else above
        // Inside the window and the editor (its box is the popup's parent).
        val right = minOf(windowSize.width, anchorBounds.right) - margin
        val x = left.coerceIn(margin, (right - popupContentSize.width).coerceAtLeast(margin))
        return IntOffset(x, y)
    }
}

/**
 * A popover surface at [anchor]: `surfaceContainerHigh`, 20 dp corners, level 3, width min([width], window − 32 dp).
 * It claims the editor's keys while shown and keeps the focus inside (io.hiki.app.ui.PopoverKeyGuard: keys never reach
 * the block under it); Esc that nothing inside took runs [onEscape].
 */
@Composable
internal fun EditorPopover(anchor: IntRect, width: Dp, tag: String, onDismiss: () -> Unit, onEscape: () -> Unit = onDismiss, content: @Composable () -> Unit) {
    val density = LocalDensity.current
    val gap = with(density) { 4.dp.roundToPx() }
    val windowWidth = with(density) { LocalWindowInfo.current.containerSize.width.toDp() }
    val actualWidth = if (windowWidth > 0.dp) minOf(width, windowWidth - 32.dp) else width
    ClaimEditorKeys()
    Popup(popupPositionProvider = remember(anchor, gap) { AtRect(anchor, gap) }, onDismissRequest = onDismiss, properties = PopupProperties(focusable = true)) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = RoundedCornerShape(20.dp),
            shadowElevation = 6.dp,
            modifier = Modifier
                .width(actualWidth)
                .testTag(tag)
                .escapeKey(onEscape)
                .keepsFocusInside(),
        ) { content() }
    }
}

/** Esc (key down) that nothing inside consumed. */
internal fun Modifier.escapeKey(onEscape: () -> Unit): Modifier = onKeyEvent { event ->
    if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
        onEscape()
        true
    } else {
        false
    }
}

/** The code's context: `this` = [pageId] (its active types), the inline formula's place (D3.7). */
private suspend fun inlineFormulaContext(backend: DatabaseBackend, pageId: PageId): LangContext {
    val registry = backend.registry()
    val types = runCatching { backend.hostPage(pageId).typeIds }.getOrDefault(emptySet())
    return LangContext(LangSchema(registry, backend.pageCounts()), thisTypes = types, place = FormulaPlace.InlineFormula)
}

private val EmptyContext = LangContext(LangSchema(TypeRegistry(emptyList(), emptyList())), place = FormulaPlace.InlineFormula)

/**
 * The single-line code field of an inline formula (ui-code-field.md "Where it is used"), under the `{=` just typed or
 * the chip being edited: Enter or Done stores it, Esc (or Cancel) leaves the text as it was. A click outside stores
 * it too ("leaving the field stores it"), unless it is blank.
 */
@Composable
internal fun FormulaFieldPopover(editor: PageEditorState, backend: DatabaseBackend, edit: PageEditorState.FormulaEdit, anchor: IntRect) {
    val initial = (edit as? PageEditorState.FormulaEdit.Existing)?.formula?.source?.trim().orEmpty()
    val state = key(edit) { rememberHikiCodeFieldState(initial) }
    var context by remember { mutableStateOf(EmptyContext) }
    LaunchedEffect(editor, backend) { context = inlineFormulaContext(backend, editor.pageId) }
    fun done() = editor.submitFormula(state.text)
    EditorPopover(anchor, 460.dp, FORMULA_FIELD_POPOVER_TAG, onDismiss = { if (state.text.isBlank()) editor.cancelFormula() else done() }, onEscape = { editor.cancelFormula() }) {
        Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    if (edit is PageEditorState.FormulaEdit.New) "Inline formula" else "Edit formula",
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                )
                FxMarker()
            }
            HikiCodeField(
                state = state,
                language = AppLanguage,
                context = context,
                multiline = false,
                placeholder = "e.g. pages(Task).where(done).count()",
                accessibilityLabel = "Inline formula",
                autofocus = true,
                onSubmit = { _, _ -> done() },
                onEscape = { editor.cancelFormula() },
                modifier = Modifier.padding(top = 10.dp).fillMaxWidth(),
            )
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                TextButton(onClick = { editor.cancelFormula() }) { Text("Cancel") }
                FilledTonalButton(onClick = ::done, modifier = Modifier.testTag(FORMULA_FIELD_DONE_TAG)) { Text("Done") }
            }
        }
    }
}

/**
 * A chip's popover (ui-databases.md "Property chips" / "Inline formulas"): a stored linked value is edited in place on
 * its page (one undo step of this page); a computed value or another formula shows the formula popover; a broken link
 * says so. Every chip can Edit formula; a linked one can open its page.
 */
@Composable
internal fun ChipPopover(
    editor: PageEditorState,
    backend: DatabaseBackend,
    chip: PageEditorState.OpenChip,
    anchor: IntRect,
    onOpenPage: (PageId) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val code = chip.formula.source
    val result = editor.formulaValues[code]
    val linked = result?.linked
    val content = ChipContent.of(code, result)
    val close = { editor.closeChipPopover() }
    var context by remember { mutableStateOf(EmptyContext) }
    var registry by remember { mutableStateOf<TypeRegistry?>(null) }
    LaunchedEffect(editor, backend) {
        context = inlineFormulaContext(backend, editor.pageId)
        registry = context.schema.registry
    }
    EditorPopover(anchor, 460.dp, CHIP_POPOVER_TAG, onDismiss = close) {
        Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val head = when {
                    linked == null -> "Inline formula"
                    linked.broken -> linked.label?.trim()?.trimEnd(':')?.ifEmpty { null } ?: "Broken link"
                    else -> "${linked.pageTitle ?: "Untitled"} · ${linked.propertyName ?: "–"}"
                }
                if (linked != null) {
                    Icon(
                        if (linked.broken) EditorSymbols.LinkOff else SearchSymbols.pageIcon(null, filled = false),
                        contentDescription = null,
                        tint = if (linked.broken) colors.error else colors.primary,
                        modifier = Modifier.size(20.dp),
                    )
                }
                Text(head, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold), color = colors.onSurface)
                if (linked == null || content.kind == ChipKind.LinkedComputed) FxMarker()
            }
            val sub = when {
                linked == null -> "Part of this page’s text. The result updates live."
                linked.broken -> "The page or property this chip showed was deleted. Its text is still in the page."
                linked.ref != null -> "A live value of ${linked.pageTitle ?: "another page"}. Changing it here changes it there."
                content.kind == ChipKind.LinkedComputed -> "Computed on ${linked.pageTitle ?: "its page"}, read-only."
                else -> "A live value of ${linked.pageTitle ?: "another page"}, read-only here."
            }
            Text(sub, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, modifier = Modifier.padding(start = if (linked != null) 28.dp else 0.dp, top = 2.dp))
            val ref = linked?.ref
            val currentRegistry = registry
            if (linked != null && ref != null && currentRegistry != null) {
                LinkedValueEditor(editor, backend, linked, currentRegistry, onDone = close)
            } else if (linked == null || content.kind == ChipKind.LinkedComputed) {
                Box(Modifier.padding(top = 10.dp).fillMaxWidth().background(colors.surfaceContainerHighest, RoundedCornerShape(12.dp)).padding(horizontal = 12.dp, vertical = 10.dp)) {
                    HikiCode(code.trim(), AppLanguage, context)
                }
            }
            if (linked?.broken != true) {
                val valueText = when {
                    linked != null && result != null -> ChipContent.linkedValueText(linked, result)
                    else -> when (val state = result?.state) {
                        is InlineFormulaState.Value -> state.display
                        is InlineFormulaState.Error -> "Formula error: ${state.diagnostic.message}"
                        is InlineFormulaState.Failed -> "Formula error: ${state.message}"
                        null -> "…"
                    }
                }
                Text(
                    buildAnnotatedString {
                        append("Value ")
                        withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, fontSize = MaterialTheme.typography.titleMedium.fontSize)) { append(valueText) }
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurface,
                    modifier = Modifier.padding(top = 10.dp),
                )
            }
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { editor.editFormula(chip.blockId, chip.formula) }) {
                    Icon(DatabaseSymbols.EditNote, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Edit formula")
                }
                if (linked != null && !linked.broken && linked.pageId != editor.pageId) {
                    TextButton(onClick = {
                        close()
                        onOpenPage(linked.pageId)
                    }) {
                        Icon(DatabaseSymbols.OpenInNew, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Open ${linked.pageTitle ?: "page"}")
                    }
                }
                TextButton(onClick = close) { Text("Close") }
            }
        }
    }
}

/**
 * A stored linked value edited in place (D9.2 "Clicking"): text, numbers and dates in the cell editor (Enter or blur
 * saves, Esc reverts), a select's choices, a checkbox; other kinds are shown read-only. The edit is planned like a
 * cell's (`planCellEdit` over the page's stored rows) and is one undo step of this page.
 */
@Composable
private fun LinkedValueEditor(editor: PageEditorState, backend: DatabaseBackend, linked: LinkedValue, registry: TypeRegistry, onDone: () -> Unit) {
    val ref = linked.ref ?: return
    val propertyId = (ref.path.last as? io.hiki.core.model.PathSegment.Property)?.propertyId
    val property = propertyId?.let { registry.property(it) } ?: return
    val scope = rememberCoroutineScope()
    fun write(value: PropertyValue?) {
        scope.launch {
            val rows = backend.pageRows(ref.pageId)
            val cell = CellValue(ref, item = null, label = null, state = linked.state, property = property.id)
            val changes = planCellEdit(cell, value, registry, rows)
            if (changes.isNotEmpty()) editor.submitPropertyChanges(changes, label = "Edit ${property.name}")
        }
    }
    val current = (linked.state as? CellState.Present)?.value
    Box(Modifier.padding(top = 10.dp).fillMaxWidth().testTag(CHIP_VALUE_EDITOR_TAG)) {
        when (val type = property.valueType) {
            ValueType.Text, ValueType.Number, ValueType.Date -> Box(Modifier.width(if (type == ValueType.Text) 280.dp else 140.dp)) {
                val initial = current?.let { value -> if (value is io.hiki.core.lang.LangValue.Text) value.value else formatValue(value) }.orEmpty()
                io.hiki.app.databases.CellTextEditor(
                    initial = initial,
                    numeric = type == ValueType.Number,
                    placeholder = if (type == ValueType.Date) "YYYY-MM-DD" else "Empty",
                    onCommit = { text -> commitTyped(type, text, initial, ::write) },
                    onClose = onDone,
                )
            }
            ValueType.Checkbox -> {
                val checked = (current as? io.hiki.core.lang.LangValue.Checkbox)?.value == true
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = checked, onCheckedChange = { write(PropertyValue.Checkbox(it)) })
                    Text(property.name, style = MaterialTheme.typography.bodyMedium)
                }
            }
            is ValueType.Select -> {
                val selected = (current as? io.hiki.core.lang.LangValue.Choice)?.choiceId
                Column {
                    for (choice in type.choices) {
                        Row(
                            Modifier.fillMaxWidth().height(36.dp)
                                .background(if (choice.id == selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(8.dp))
                                .clickable {
                                    write(PropertyValue.Select(choice.id))
                                    onDone()
                                }
                                .padding(horizontal = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) { Text(choice.label, style = MaterialTheme.typography.bodyMedium) }
                    }
                    if (property.allowsEmpty) {
                        Row(
                            Modifier.fillMaxWidth().height(36.dp).clickable {
                                write(null)
                                onDone()
                            }.padding(horizontal = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) { Text("Empty", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    }
                }
            }
            else -> Unit
        }
    }
}

/** Typed text as a value of [type]; an error message when it isn't one (the value is then kept). */
private fun commitTyped(type: ValueType, text: String, initial: String, write: (PropertyValue?) -> Unit): String? {
    val trimmed = text.trim()
    if (trimmed == initial.trim()) return null
    if (trimmed.isEmpty()) {
        write(null)
        return null
    }
    val value = when (type) {
        ValueType.Number -> {
            val normalized = trimmed.replace(',', '.')
            if (normalized.toDoubleOrNull() == null) return "“$trimmed” isn’t a number"
            PropertyValue.Number(normalized)
        }
        ValueType.Date -> {
            if (!Regex("""\d{4}-\d{2}-\d{2}""").matches(trimmed)) return "“$trimmed” isn’t a date (YYYY-MM-DD)"
            PropertyValue.Date(trimmed)
        }
        else -> PropertyValue.Text(trimmed)
    }
    write(value)
    return null
}

/**
 * The `/link-property` picker (ui-databases.md "Property chips"): a page, then one of its properties (a group opens its
 * subproperties, one level per step), then an optional label; it inserts `{= "label" + page(…).getProperty(…) }`.
 */
@Composable
internal fun LinkPropertyPicker(editor: PageEditorState, backend: DatabaseBackend, pages: List<LinkablePage>, offset: IntOffset) {
    var page by remember { mutableStateOf<LinkablePage?>(null) }
    var parent by remember { mutableStateOf<List<PropertyId>>(emptyList()) }
    var chosen by remember { mutableStateOf<LinkableProperty?>(null) }
    var properties by remember { mutableStateOf<List<LinkableProperty>?>(null) }
    var query by remember { mutableStateOf("") }
    var highlighted by remember { mutableStateOf(0) }
    var label by remember { mutableStateOf("") }
    LaunchedEffect(page) {
        val current = page ?: return@LaunchedEffect
        properties = null
        val registry = backend.registry()
        val types = runCatching { backend.hostPage(current.id).typeIds.toList() }.getOrDefault(emptyList())
        properties = InlineFormulas.linkableProperties(registry, types)
    }
    val step = when {
        page == null -> 0
        chosen == null -> 1
        else -> 2
    }
    val pageResults = remember(pages, query) { filterPages(pages, query).take(8) }
    val propertyResults = remember(properties, parent, query) {
        properties.orEmpty().filter { it.path.size == parent.size + 1 && it.path.take(parent.size) == parent }
            .filter { query.isBlank() || it.names.last().contains(query.trim(), ignoreCase = true) }
    }
    fun reset() {
        query = ""
        highlighted = 0
    }
    fun pickPage(choice: LinkablePage) {
        page = choice
        parent = emptyList()
        reset()
    }
    fun pickProperty(choice: LinkableProperty) {
        if (choice.valueType == ValueType.Group) parent = choice.path else chosen = choice
        reset()
    }
    fun insert() {
        val target = page ?: return
        val property = chosen ?: return
        editor.insertLinkedProperty(label.trim().ifEmpty { null }, target.id, property.path)
    }
    val count = if (step == 0) pageResults.size else propertyResults.size
    HikiMenu(
        expanded = true,
        onDismissRequest = { editor.cancelLinkProperty() },
        modifier = Modifier.width(HikiMenuDefaults.MaxWidth).testTag(LINK_PROPERTY_PICKER_TAG),
        arrowKeysMoveFocus = false,
        offset = offset,
    ) {
        // The field is a segment of its own (a stadium); the step's title heads the results' segment.
        field { colors ->
            key(step, parent) {
                LinkSearchField(
                    query = if (step == 2) label else query,
                    onQueryChange = { text ->
                        if (step == 2) label = text else {
                            query = text
                            highlighted = 0
                        }
                    },
                    colors = colors,
                    placeholder = when (step) {
                        0 -> "Search pages"
                        1 -> "Search properties"
                        else -> "e.g. Physics grade: "
                    },
                    onMoveHighlight = { delta -> highlighted = (highlighted + delta).coerceIn(0, (count - 1).coerceAtLeast(0)) },
                    onConfirm = {
                        when (step) {
                            0 -> pageResults.getOrNull(highlighted)?.let(::pickPage)
                            1 -> propertyResults.getOrNull(highlighted)?.let(::pickProperty)
                            else -> insert()
                        }
                    },
                )
            }
        }
        group(label = when (step) {
            0 -> "Link a property: page"
            1 -> "${page?.title ?: ""}${parent.lastOrNull()?.let { id -> properties?.firstOrNull { it.path.lastOrNull() == id }?.names?.joinToString(".")?.let { " · $it" } }.orEmpty()} · property"
            else -> "Label (optional)"
        }) {
            when (step) {
                0 -> pageResults.forEachIndexed { index, result ->
                    item(
                        text = result.title,
                        leadingIcon = menuIcon(EditorSymbols.Description),
                        supportingText = result.path.takeIf { it.isNotEmpty() }?.joinToString(" / "),
                        selected = index == highlighted,
                        onClick = { pickPage(result) },
                    )
                }
                1 -> {
                    if (properties == null) {
                        item(text = "Loading…", onClick = {}, enabled = false)
                    } else if (propertyResults.isEmpty()) {
                        item(text = if (properties.isNullOrEmpty()) "This page has no properties" else "No matching property", onClick = {}, enabled = false)
                    }
                    propertyResults.forEachIndexed { index, result ->
                        item(
                            text = result.names.last(),
                            leadingIcon = menuIcon(if (result.valueType == ValueType.Group) DatabaseSymbols.Segment else DatabaseSymbols.DatasetLinked),
                            trailingText = if (result.valueType == ValueType.Group) "›" else null,
                            selected = index == highlighted,
                            onClick = { pickProperty(result) },
                        )
                    }
                }
                else -> item(
                    text = "Insert ${page?.title ?: ""} · ${chosen?.names?.joinToString(".") ?: ""}",
                    leadingIcon = menuIcon(DatabaseSymbols.Add),
                    selected = true,
                    onClick = ::insert,
                )
            }
        }
    }
}

/** The box of [chip]'s first line in [box] coordinates, from [geometry] (null while it isn't laid out). */
internal fun chipAnchor(geometry: EditorGeometry, box: LayoutCoordinates?, chip: PageEditorState.OpenChip, density: Float): IntRect? {
    val container = box?.takeIf { it.isAttached } ?: return null
    val entry = geometry.find(chip.blockId) ?: return null
    val layout = entry.layout ?: return null
    val text = entry.text?.takeIf { it.isAttached } ?: return null
    val placed = entry.shown.chips.firstOrNull { it.formula.raw == chip.formula.raw } ?: entry.shown.chips.firstOrNull { it.formula.source == chip.formula.source } ?: return null
    val rect = chipBoxes(layout, placed, density).firstOrNull() ?: return null
    return rect.translate(container.localPositionOf(text, Offset.Zero)).toIntRect()
}

/** The caret box at raw offset [rawOffset] of block [blockId] in [box] coordinates. */
internal fun caretAnchor(geometry: EditorGeometry, box: LayoutCoordinates?, blockId: io.hiki.core.model.BlockId, rawOffset: Int): IntRect? {
    val container = box?.takeIf { it.isAttached } ?: return null
    val entry = geometry.find(blockId) ?: return null
    val layout = entry.layout ?: return null
    val text = entry.text?.takeIf { it.isAttached } ?: return null
    val caret = layout.getCursorRect(entry.layoutOffsetOf(rawOffset, layout))
    return caret.translate(container.localPositionOf(text, Offset.Zero)).toIntRect()
}

private fun Rect.toIntRect(): IntRect = IntRect(left.toInt(), top.toInt(), right.toInt(), bottom.toInt())

/** The painters chips draw: the page icon and the broken link's. */
internal class ChipIcons(val page: Painter, val broken: Painter)

@Composable
internal fun rememberChipIcons(): ChipIcons {
    val page = rememberVectorPainter(SearchSymbols.pageIcon(null, filled = false))
    val broken = rememberVectorPainter(EditorSymbols.LinkOff)
    return remember(page, broken) { ChipIcons(page, broken) }
}

/**
 * Clicks on a chip in the active field (seen before the field, which would place the caret): [onChip] opens its
 * popover. Positions are the field's own (its text layout's).
 */
internal fun Modifier.chipClicks(entry: EditorGeometry.Entry, density: Float, onChip: (PlacedChip) -> Unit): Modifier =
    pointerInput(entry) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            if (down.type == PointerType.Mouse && !currentEvent.buttons.isPrimaryPressed) return@awaitEachGesture
            val chip = entry.chipAt(down.position, density) ?: return@awaitEachGesture
            down.consume()
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                event.changes.forEach { it.consume() }
                if (event.changes.none { it.pressed }) break
            }
            onChip(chip)
        }
    }

/**
 * The inline formula overlays of the editor's box: the values' flows, the code field (`{=`, Edit formula), a chip's
 * popover and the `/link-property` picker, each anchored at its place in the text. Only with an engine (databases).
 */
@Composable
internal fun InlineFormulaOverlays(
    editor: PageEditorState,
    geometry: EditorGeometry,
    listState: LazyListState,
    box: LayoutCoordinates?,
    pages: List<LinkablePage>,
    onOpenPage: (PageId) -> Unit,
) {
    val backend = editor.databases?.backend ?: return
    ObserveInlineFormulas(editor, backend)
    val density = LocalDensity.current
    // Follows scrolling (the anchors are in the editor's coordinates).
    listState.layoutInfo
    val edit = editor.formulaEdit
    if (edit != null) {
        val anchor = when (edit) {
            is PageEditorState.FormulaEdit.New -> caretAnchor(geometry, box, edit.blockId, edit.open)
            is PageEditorState.FormulaEdit.Existing ->
                chipAnchor(geometry, box, PageEditorState.OpenChip(edit.blockId, edit.formula), density.density)
                    ?: caretAnchor(geometry, box, edit.blockId, edit.formula.raw.start)
        }
        FormulaFieldPopover(editor, backend, edit, anchor ?: IntRect.Zero)
    }
    val chip = editor.openChip
    if (chip != null && edit == null) {
        ChipPopover(editor, backend, chip, chipAnchor(geometry, box, chip, density.density) ?: IntRect.Zero, onOpenPage)
    }
    val linkAt = editor.linkPropertyAt
    if (linkAt != null) {
        val caret = caretAnchor(geometry, box, linkAt.blockId, linkAt.offset)
        val gap = with(density) { 4.dp.roundToPx() }
        LinkPropertyPicker(editor, backend, pages, IntOffset(caret?.left ?: 0, (caret?.bottom ?: 0) + gap))
    }
}
