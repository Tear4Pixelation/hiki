package io.hiki.app.types

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hiki.app.HikiFonts
import io.hiki.app.code.AppLanguage
import io.hiki.app.code.HikiCodeField
import io.hiki.app.icons.DatabaseSymbols
import io.hiki.app.icons.PropertySymbols
import io.hiki.app.icons.TypeEditorSymbols
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.properties.computedResultText
import io.hiki.app.properties.focusRing
import io.hiki.app.properties.hoverLayer
import io.hiki.app.properties.typeIcon
import io.hiki.app.ui.menu.HikiMenu
import io.hiki.core.databases.ComputedResult
import io.hiki.core.lang.Analysis
import io.hiki.core.lang.ItemRef
import io.hiki.core.lang.Operator
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.query.FormulaPreview
import kotlinx.coroutines.delay

/*
 * A computed property's settings in the type editor (hiki/docs/ui-types.md "Computed properties"): the formula field
 * with its label row, error note, "Returns" and live preview on a chosen page; the note in place of the default value;
 * and the Functions side sheet.
 */

/** The preview waits for typing to pause this long. */
private const val PREVIEW_DEBOUNCE_MILLIS = 150L

/**
 * The Formula part (ui-types.md "Formula field"): the label row ("Formula", `error` while the formula has an error,
 * and the Functions button), then the shared code field (4 lines, no inner label) with the error note, "Returns" and the
 * preview. Every edit that checks is saved (one undo step per focus session); a broken text stays as the draft.
 */
@Composable
internal fun FormulaSection(state: TypeScreenState, property: PropertyDefinition) {
    val context = state.formulaContext(property) ?: return
    val field = remember(property.id) { state.formulaField(property) }
    val focusRequester = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    val stored = property.formula?.text
    LaunchedEffect(stored, focused) { state.syncFormulaField(property, field, focused) }
    val focusTarget = state.focusFormulaOf
    LaunchedEffect(focusTarget) {
        if (focusTarget == property.id) {
            // Once the expanded settings are laid out.
            withFrameNanos { }
            focusRequester.requestFocus()
        }
    }
    val colorScheme = MaterialTheme.colorScheme
    // Checked here too: the field's own analysis is first written while it composes, after this label has read it.
    val text = field.text
    val invalid = remember(text, context) { AppLanguage.analyze(text, context).error != null }
    Column(Modifier.fillMaxWidth().testTag(TypesTestTags.formula(property.name)), verticalArrangement = Arrangement.spacedBy(TypeMetrics.FormulaGap)) {
        // min 32 dp, drawn 6 dp into the gap above and 2 dp into the field's gap below (`.fx-labels` margins).
        Row(
            Modifier
                .fillMaxWidth()
                .layout { measurable, constraints ->
                    val placeable = measurable.measure(constraints)
                    val above = TypeMetrics.FormulaLabelPullTop.roundToPx()
                    val below = TypeMetrics.FormulaLabelPullBottom.roundToPx()
                    layout(placeable.width, (placeable.height - above - below).coerceAtLeast(0)) { placeable.place(0, -above) }
                }
                .heightIn(min = TypeMetrics.FormulaLabelRowHeight),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                "Formula",
                style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.5.sp),
                color = if (invalid) colorScheme.error else colorScheme.onSurfaceVariant,
            )
            SmallTextButton(
                text = "Functions",
                icon = TypeEditorSymbols.MenuBook,
                selected = state.functionsOpen,
                onClick = { state.functionsOpen = !state.functionsOpen },
                modifier = Modifier.testTag(TypesTestTags.functionsButton(property.name)),
            )
        }
        val dot = AppLanguage.syntax.operator(Operator.Dot)
        HikiCodeField(
            state = field,
            language = AppLanguage,
            context = context,
            multiline = true,
            minLines = 4,
            placeholder = "e.g. pages(Task)${dot}where(done)${dot}count()",
            accessibilityLabel = "Formula for ${property.name}",
            errorNote = TypeTexts.FORMULA_ERROR_NOTE,
            focusRequester = focusRequester,
            preview = { analysis -> FormulaPreviewSlot(state, property, field.text, analysis) },
            onChange = { text, analysis -> state.onFormulaChange(property, text, analysis) },
            onEscape = { state.onFormulaEscape() },
            onFocusChange = { isFocused ->
                if (isFocused != focused) {
                    focused = isFocused
                    state.onFormulaFocus(property, field, isFocused)
                }
            },
        )
    }
}

/**
 * The preview after "Returns" (ui-types.md "Preview", one page + picker): "On [Physics ▾] → **2.3**", or one of the
 * states ("Write a formula…", "No Subject pages…", "No preview until…").
 */
@Composable
private fun FormulaPreviewSlot(state: TypeScreenState, property: PropertyDefinition, text: String, analysis: Analysis) {
    val colorScheme = MaterialTheme.colorScheme
    var preview by remember { mutableStateOf<FormulaPreview?>(null) }
    var loaded by remember { mutableStateOf(false) }
    val previewItem = state.previewItem
    val schema = state.editing.computedSchema
    LaunchedEffect(text, previewItem, schema) {
        delay(PREVIEW_DEBOUNCE_MILLIS)
        preview = state.previewFormula(property, text)
        loaded = true
    }
    val typeName = state.type?.name.orEmpty()
    val current = preview
    val stateText = when {
        analysis.empty -> TypeTexts.PREVIEW_WRITE
        loaded && current != null && current.pages.isEmpty() -> TypeTexts.previewNoPages(typeName)
        analysis.error != null -> TypeTexts.PREVIEW_BROKEN
        else -> null
    }
    if (stateText != null) {
        Text(stateText, color = colorScheme.onSurfaceVariant, modifier = Modifier.testTag(TypesTestTags.PREVIEW_STATE))
        return
    }
    if (current == null || current.pages.isEmpty()) return
    val shownItem = current.item ?: current.pages.first().item
    val shownPage = current.pages.firstOrNull { it.item == shownItem } ?: current.pages.first()
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(TypeMetrics.PreviewGap)) {
        Text("On", color = colorScheme.onSurfaceVariant)
        PreviewPagePicker(state, property, text, current, shownPage.item, pageLabel(shownPage.title, shownPage.holder))
        Icon(TypeEditorSymbols.ArrowForward, null, tint = colorScheme.onSurfaceVariant, modifier = Modifier.size(TypeMetrics.PreviewArrowIcon))
        when (val value = current.value) {
            is ComputedResult.Error -> Text(value.message, color = colorScheme.error, modifier = Modifier.testTag(TypesTestTags.PREVIEW_VALUE))
            else -> Text(
                computedResultText(value).orEmpty(),
                style = MaterialTheme.typography.bodyLarge.copy(fontSize = 16.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold),
                color = colorScheme.onSurface,
                modifier = Modifier.testTag(TypesTestTags.PREVIEW_VALUE),
            )
        }
    }
}

/** "Physics", or "Physics · review" for an embedded instance. */
private fun pageLabel(title: String, holder: String?): String = if (holder == null) title else "$title · $holder"

/**
 * The preview's page picker: a 32 dp outlined button (8 dp corners, `outlineVariant`, 12 / 4 dp padding, Label Large
 * `onSurfaceVariant`, `arrow_drop_down` 20 dp turning 180° while open; open: `secondaryContainer`, no border). Its menu
 * lists the type's pages (type icon, title, the value there as hint, the current one selected).
 */
@Composable
private fun PreviewPagePicker(state: TypeScreenState, property: PropertyDefinition, text: String, preview: FormulaPreview, current: ItemRef, label: String) {
    val colorScheme = MaterialTheme.colorScheme
    var open by remember { mutableStateOf(false) }
    var everyPage by remember { mutableStateOf<FormulaPreview?>(null) }
    LaunchedEffect(open, text) { if (open) everyPage = state.previewFormula(property, text, all = true) }
    val rotation by animateFloatAsState(
        if (open) 180f else 0f,
        if (LocalReducedMotion.current) snap() else MaterialTheme.motionScheme.fastSpatialSpec(),
    )
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(TypeMetrics.PreviewPageCorner)
    val content = if (open) colorScheme.onSecondaryContainer else colorScheme.onSurfaceVariant
    Box {
        Row(
            Modifier
                .height(TypeMetrics.PreviewPageHeight)
                .then(if (open) Modifier.background(colorScheme.secondaryContainer, shape) else Modifier.border(1.dp, colorScheme.outlineVariant, shape))
                .hoverLayer(interactionSource, shape, color = content)
                .focusRing(interactionSource, shape)
                .clickable(interactionSource, indication = null, role = Role.Button) { open = !open }
                .semantics { contentDescription = "Preview on $label" }
                .testTag(TypesTestTags.PREVIEW_PAGE)
                .padding(start = TypeMetrics.PreviewPagePaddingStart, end = TypeMetrics.PreviewPagePaddingEnd),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(label, style = MaterialTheme.typography.labelLarge, color = content, maxLines = 1)
            Icon(PropertySymbols.ArrowDropDown, null, tint = content, modifier = Modifier.size(20.dp).graphicsLayer { rotationZ = rotation })
        }
        val typeSymbol = state.type?.icon
        val values = everyPage?.perPage?.toMap().orEmpty()
        HikiMenu(expanded = open, onDismissRequest = { open = false }) {
            group {
                for (page in preview.pages) {
                    item(
                        pageLabel(page.title, page.holder),
                        leadingIcon = { Icon(typeIcon(typeSymbol), null) },
                        trailingText = values[page.item]?.let { computedResultText(it) ?: "Error" },
                        selected = page.item == current,
                        onClick = {
                            open = false
                            state.previewItem = page.item
                        },
                    )
                }
            }
        }
    }
}

/**
 * In place of the default value (ui-types.md "Expanded settings" 4): `info` 16 dp and the note, 12 / 16 sp
 * `onSurfaceVariant`, 4 dp side padding; the operator and the example in monospace, from the language.
 */
@Composable
internal fun ComputedNote() {
    val colorScheme = MaterialTheme.colorScheme
    val elvis = AppLanguage.syntax.operator(Operator.Elvis)
    val code = SpanStyle(fontFamily = HikiFonts.monospace, fontSize = 12.sp)
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(DatabaseSymbols.Info, null, tint = colorScheme.onSurfaceVariant, modifier = Modifier.size(16.dp))
        Text(
            buildAnnotatedString {
                for ((part, isCode) in TypeTexts.computedNote(elvis)) {
                    if (isCode) withStyle(code) { append(part) } else append(part)
                }
            },
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 16.sp),
            color = colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * A small text button (M3 XS: 32 dp, 16 dp corners, 8 / 12 dp padding, 6 dp gap, 18 dp icon, Label Large `primary`,
 * hover 8 %); [selected] keeps the hover layer while what it opens is open.
 */
@Composable
private fun SmallTextButton(text: String, icon: androidx.compose.ui.graphics.vector.ImageVector, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colorScheme = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(16.dp)
    Row(
        modifier
            .height(32.dp)
            .hoverLayer(interactionSource, shape, color = colorScheme.primary, forced = selected)
            .focusRing(interactionSource, shape)
            .clickable(interactionSource, indication = null, role = Role.Button, onClick = onClick)
            .padding(start = 8.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(icon, null, tint = colorScheme.primary, modifier = Modifier.size(18.dp))
        Text(text, style = MaterialTheme.typography.labelLarge, color = colorScheme.primary, maxLines = 1)
    }
}

// region Functions sheet

/**
 * The Functions reference as an M3 standard side sheet (ui-types.md "Functions reference"): 360 dp, full height,
 * `surfaceContainerLow`, 16 dp corners on its start side, level 2. Head "Functions" with a close button, the sub line,
 * the language's `reference()` in sections, and the foot. Clicking an example inserts it at the caret of the last
 * focused formula field (the click doesn't take the focus); operator lists aren't clickable. Esc while it has the focus
 * closes it.
 */
@Composable
internal fun FunctionsSheet(state: TypeScreenState, modifier: Modifier = Modifier) {
    val colorScheme = MaterialTheme.colorScheme
    val sections = remember { AppLanguage.reference() }
    Surface(
        color = colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(topStart = 16.dp, bottomStart = 16.dp),
        shadowElevation = 3.dp,
        modifier = modifier
            .width(TypeMetrics.FunctionsSheetWidth)
            .fillMaxHeight()
            .focusRequester(state.functionsFocus)
            .focusable()
            .onKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                    state.functionsOpen = false
                    true
                } else {
                    false
                }
            }
            .semantics { paneTitle = "Functions" }
            .testTag(TypesTestTags.FUNCTIONS_SHEET),
    ) {
        Column(Modifier.fillMaxHeight()) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(start = 24.dp, end = 12.dp, top = 12.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("Functions", style = MaterialTheme.typography.titleLarge.copy(fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.Normal), color = colorScheme.onSurface, modifier = Modifier.weight(1f))
                io.hiki.app.properties.SmallIconButton(
                    icon = PropertySymbols.Close,
                    contentDescription = "Close",
                    onClick = { state.functionsOpen = false },
                    size = 40.dp,
                    iconSize = 24.dp,
                    tint = colorScheme.onSurfaceVariant,
                )
            }
            Text(
                TypeTexts.FUNCTIONS_SUB,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 16.sp),
                color = colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 24.dp, end = 24.dp, bottom = 8.dp),
            )
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(start = 12.dp, end = 12.dp, bottom = 24.dp)) {
                for (section in sections) {
                    Text(
                        section.title,
                        style = MaterialTheme.typography.titleSmall.copy(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.1.sp),
                        color = colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 14.dp, bottom = 4.dp),
                    )
                    for (entry in section.entries) {
                        ReferenceRow(entry.code, entry.description, entry.insert?.let { insertion -> { state.insertExample(insertion) } })
                    }
                }
                Text(
                    TypeTexts.FUNCTIONS_FOOT,
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 16.sp),
                    color = colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 12.dp),
                )
            }
        }
    }
}

/** One example: padding 8 / 12 dp, 12 dp corners, hover 8 %; the code in monospace 13 / 20 sp, its description 12 / 16 sp. */
@Composable
private fun ReferenceRow(code: String, description: String, onInsert: (() -> Unit)?) {
    val colorScheme = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(12.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .then(
                if (onInsert == null) {
                    Modifier
                } else {
                    // Not focusable (a tap, not `clickable`): the click must leave the focus in the formula field.
                    Modifier
                        .hoverLayer(interactionSource, shape)
                        .pointerInput(onInsert) { detectTapGestures { onInsert() } }
                        .semantics {
                            role = Role.Button
                            onClick { onInsert(); true }
                        }
                        .testTag(TypesTestTags.functionsExample(code))
                },
            )
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(code, style = TextStyle(fontFamily = HikiFonts.monospace, fontSize = 13.sp, lineHeight = 20.sp, fontFeatureSettings = io.hiki.app.code.NoLigatures), color = colorScheme.onSurface)
        Text(description, style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 16.sp), color = colorScheme.onSurfaceVariant)
    }
}

// endregion
