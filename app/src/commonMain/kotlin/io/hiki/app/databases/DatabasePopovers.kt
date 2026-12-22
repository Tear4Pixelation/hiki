package io.hiki.app.databases

import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import io.hiki.app.code.HikiCodeField
import io.hiki.app.code.rememberHikiCodeFieldState
import io.hiki.app.icons.DatabaseSymbols
import io.hiki.app.properties.PropertiesTextButton
import io.hiki.core.databases.FieldKind
import io.hiki.core.databases.fieldKey
import io.hiki.core.databases.FieldRef
import io.hiki.core.databases.FooterCell
import io.hiki.core.databases.ViewConfig

/** Test tags. */
const val FILTER_POPOVER_TAG = "database-filter-popover"
const val CUSTOM_FOOTER_TAG = "database-custom-footer"
const val FORMULA_POPOVER_TAG = "database-formula-popover"
const val CUSTOM_FOOTER_PREVIEW_TAG = "database-custom-footer-preview"

/** The Custom… popover evaluates its formula once typing pauses this long. */
private const val CUSTOM_PREVIEW_DEBOUNCE_MILLIS = 150L

/** A popover's surface: `surfaceContainerHigh`, 20 dp corners, level 3, width min([width], window − 32 dp). */
@Composable
private fun PopoverSurface(width: Dp, tag: String, alignEnd: Boolean, onDismiss: () -> Unit, content: @Composable () -> Unit) {
    val gap = with(LocalDensity.current) { 4.dp.roundToPx() }
    val windowWidth = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() }
    val actualWidth = if (windowWidth > 0.dp) minOf(width, windowWidth - DatabaseMetrics.PopoverMargin * 2) else width
    Popup(popupPositionProvider = remember(alignEnd, gap) { BelowAnchor(alignEnd, gap) }, onDismissRequest = onDismiss, properties = PopupProperties(focusable = true)) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = RoundedCornerShape(DatabaseMetrics.PopoverCorner),
            shadowElevation = 6.dp,
            modifier = Modifier.width(actualWidth).testTag(tag),
        ) { content() }
    }
}

/**
 * The filter popover (ui-databases.md "Filter popover"): one condition row, applied live to the block (a draft);
 * closing it writes the changes as one operation (one undo step). A condition left without a value is dropped.
 */
@Composable
internal fun FilterPopover(state: DatabaseBlockState, index: Int) {
    val close = { state.overlay = null }
    androidx.compose.runtime.DisposableEffect(state) {
        state.beginDraft()
        onDispose { state.endFilterPopover() }
    }
    PopoverSurface(DatabaseMetrics.FilterPopoverWidth, FILTER_POPOVER_TAG, alignEnd = true, onDismiss = close) {
        Column(Modifier.padding(start = 8.dp, end = 8.dp, top = 4.dp, bottom = 8.dp)) {
            Row(Modifier.fillMaxWidth().height(44.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Filter", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                Text("applies right away", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            ConditionRow(state, index, RoundedCornerShape(12.dp))
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                PropertiesTextButton("All settings…", onClick = { state.openSettings(SettingsSection.Conditions) }, icon = DatabaseSymbols.Settings, height = 32.dp)
                Spacer(Modifier.weight(1f))
                FilledTonalButton(onClick = close) { Text("Done") }
            }
        }
    }
}

/**
 * The custom footer popover (ui-databases.md "Custom footer popover"): a label and the shared code field (single-line,
 * `rows` in scope), the status line with the live preview, Cancel / Done. Done does nothing while the formula is empty.
 */
@Composable
internal fun CustomFooterPopover(state: DatabaseBlockState, view: ViewConfig, field: CatalogueField) {
    val cell = view.footerCell(field.ref) as? FooterCell.Custom
    // D6.4 `footerExample`: a formula that works in this view.
    val example = remember(field) {
        state.registry?.let { registry -> io.hiki.core.databases.footerExample(view, field.ref, registry, state.queryOf(view).sources) } ?: "rows.count()"
    }
    val formula = rememberHikiCodeFieldState(cell?.formula?.text ?: example)
    var label by remember { mutableStateOf(cell?.label.orEmpty()) }
    // The live preview: the view with this formula in the cell, evaluated by the engine (debounced while typing).
    var preview by remember { mutableStateOf<io.hiki.core.databases.ComputedResult?>(null) }
    val formulaText = formula.text
    androidx.compose.runtime.LaunchedEffect(formulaText) {
        if (formulaText.isBlank() || formula.analysis.error != null) {
            preview = null
            return@LaunchedEffect
        }
        kotlinx.coroutines.delay(CUSTOM_PREVIEW_DEBOUNCE_MILLIS)
        val previewView = view.withFooterCell(field.ref, FooterCell.Custom("", io.hiki.core.databases.StoredCode(formulaText.trim()))).copy(footer = true)
        val evaluated = state.backend.evaluate(io.hiki.core.query.ViewRequest(state.blockId, state.hostPageId, previewView))
        preview = (evaluated.footer?.cells?.get(field.ref.fieldKey) as? io.hiki.core.databases.FooterValue.Custom)?.result
    }
    val close = { state.overlay = null }
    fun done() {
        if (formula.text.isBlank() || formula.analysis.error != null) return
        state.overlay = null
        val custom = FooterCell.Custom(label.trim().take(io.hiki.core.databases.DatabaseLimits.MAX_FOOTER_LABEL_LENGTH), io.hiki.core.databases.StoredCode(formula.text.trim()))
        state.updateView { it.withFooterCell(field.ref, custom) }
    }
    // `rows` = the view's rows (D6.2): a list of the source types' pages.
    val context = state.languageContext(io.hiki.core.lang.FormulaPlace.FooterCustom, rowTypes = state.queryOf(view).sources.toSet())
    val colors = MaterialTheme.colorScheme
    PopoverSurface(DatabaseMetrics.CustomPopoverWidth, CUSTOM_FOOTER_TAG, alignEnd = false, onDismiss = close) {
        Column(Modifier.padding(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "Custom footer · ${if (field.ref == FieldRef.Title) "title column" else field.name}",
                style = MaterialTheme.typography.titleSmall,
                color = colors.onSurface,
            )
            Text("rows = the rows of the table (a group’s rows in its footer)", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            TextField(value = label, onValueChange = { label = it }, label = { Text("Label") }, placeholder = { Text("e.g. oral ⌀") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            if (context != null) HikiCodeField(
                state = formula,
                language = io.hiki.app.code.AppLanguage,
                context = context,
                multiline = false,
                label = "Formula",
                onSubmit = { _, _ -> done() },
                preview = {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FxMarker()
                        val current = preview
                        Text(
                            buildAnnotatedString {
                                if (current is io.hiki.core.databases.ComputedResult.Error) {
                                    withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = colors.error)) { append("Formula error") }
                                    append(": ${current.message}")
                                } else {
                                    val value = (current as? io.hiki.core.databases.ComputedResult.Value)?.value ?: io.hiki.core.lang.LangValue.Empty
                                    withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = colors.onSurface)) { append(footerText(value, null, decimals = true)) }
                                    append(" over ${state.result.matchingCount} rows here, and per group in the group footers")
                                }
                            },
                            modifier = Modifier.testTag(CUSTOM_FOOTER_PREVIEW_TAG),
                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp),
                            color = colors.onSurfaceVariant,
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                TextButton(onClick = close) { Text("Cancel") }
                FilledTonalButton(onClick = ::done) { Text("Done") }
            }
        }
    }
}

/**
 * The formula popover of a computed column (ui-databases.md "Computed values and the formula popover"), the shared
 * component of [io.hiki.app.properties.FormulaPopover]: on a cell, the page and property, the formula, its inputs and
 * value on [item] (`engine.traceComputed`), "Edit in type …" and "Open ‹page›"; from the header ("Show formula") the
 * type and property without a value.
 */
@Composable
internal fun FormulaPopover(state: DatabaseBlockState, field: CatalogueField, pageTitle: String?, item: io.hiki.core.lang.ItemRef? = null, pageId: io.hiki.core.model.PageId? = null) {
    val close = { state.overlay = null }
    val definition = field.definition
    val typeName = field.typeName.orEmpty()
    val openTypeProperty = io.hiki.app.properties.LocalOpenTypeProperty.current
    var content by remember(field.ref, item) { mutableStateOf<io.hiki.app.properties.FormulaPopoverContent?>(null) }
    androidx.compose.runtime.LaunchedEffect(field.ref, item) {
        val schema = state.backend.computedSchema()
        val trace = if (item != null && definition != null) state.backend.traceComputed(item, definition.id) else null
        val context = definition?.let { property -> schema?.contextFor(property) }
        content = io.hiki.app.properties.FormulaPopoverContent(
            title = "${pageTitle ?: typeName} · ${field.name}",
            icon = typeIconOf(field.typeId?.let { state.registry?.type(it)?.icon }),
            sub = "Computed by the $typeName type, read-only. Defined once on the type, so every $typeName page has it.",
            formula = definition?.formula?.text,
            context = context,
            inputs = trace?.inputs.orEmpty(),
            result = if (item == null) null else trace?.result ?: io.hiki.core.databases.ComputedResult.NoFormula,
            typeName = typeName.takeIf { definition != null },
            openPageTitle = pageTitle?.takeIf { pageId != null && pageId != state.hostPageId },
        )
    }
    val shown = content ?: return
    io.hiki.app.properties.FormulaPopover(
        content = shown,
        onDismiss = close,
        onEditInType = if (openTypeProperty != null && definition != null) {
            {
                close()
                openTypeProperty(definition.typeId, definition.id)
            }
        } else {
            null
        },
        onOpenPage = pageId?.let { target ->
            {
                close()
                state.host.openPage(target)
            }
        },
        testTag = FORMULA_POPOVER_TAG,
    )
}

