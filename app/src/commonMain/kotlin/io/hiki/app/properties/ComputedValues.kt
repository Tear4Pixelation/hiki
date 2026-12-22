package io.hiki.app.properties

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.material3.PlainTooltip
import androidx.compose.foundation.horizontalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import io.hiki.app.HikiFonts
import io.hiki.app.code.AppLanguage
import io.hiki.app.code.HikiCode
import io.hiki.app.icons.DatabaseSymbols
import io.hiki.app.icons.PropertySymbols
import io.hiki.core.databases.ComputedResult
import io.hiki.core.lang.FormulaInput
import io.hiki.core.lang.LangContext
import io.hiki.core.lang.LangType
import io.hiki.core.lang.LangValue
import io.hiki.core.lang.formatNumber
import io.hiki.core.model.PropertyId
import io.hiki.core.model.TypeId

/*
 * Computed values wherever they show (ui-databases.md "Computed values and the formula popover", ui-properties.md
 * "Computed properties on pages"): the `fx` marker, the value's text and the one formula popover used by page rows,
 * database cells and headers.
 */

/** Opens the type editor of a type at one of its properties ("Edit in type “Subject”", a row's "Edit type"). */
val LocalOpenTypeProperty = staticCompositionLocalOf<((TypeId, PropertyId?) -> Unit)?> { null }

/**
 * A computed value as a page row, a cell or the preview shows it: numbers with at most 2 decimals (the language's
 * `format`), choices by label, dates as "20 Nov 2026", texts as they are, "–" when there is nothing to compute.
 */
fun computedValueText(value: LangValue): String = when (value) {
    LangValue.Empty -> "–"
    is LangValue.Number -> formatNumber(value.value)
    is LangValue.Text -> value.value.ifEmpty { "–" }
    is LangValue.Checkbox -> if (value.value) "Yes" else "No"
    is LangValue.Date -> CalendarDate.parse(value.value)?.let(::formatDate) ?: value.value
    is LangValue.DateTime -> formatDateTime(value.value) ?: value.value
    is LangValue.Choice -> value.label
    is LangValue.ListValue -> if (value.values.isEmpty()) "–" else value.values.joinToString(", ", transform = ::computedValueText)
    else -> AppLanguage.format(value)
}

/** A computed result's text: the value, "–" without a formula; null for an error (shown as "Formula error"). */
fun computedResultText(result: ComputedResult?): String? = when (result) {
    is ComputedResult.Value -> computedValueText(result.value)
    is ComputedResult.Error -> null
    ComputedResult.NoFormula, null -> "–"
}

/** "Formula error": what a broken computed value shows in a row, a cell or a chip (the message in the popover). */
const val FORMULA_ERROR: String = "Formula error"

/** The icon of a computed property's row on a page: its result type's (a Number's `tag`; ui-properties.md). */
fun computedIcon(resultType: LangType?): PropertyIcon = when (resultType) {
    LangType.Number -> PropertyIcon.Number
    LangType.Checkbox -> PropertyIcon.Checkbox
    LangType.Date -> PropertyIcon.Date
    LangType.DateTime -> PropertyIcon.DateTime
    is LangType.Select -> PropertyIcon.Select
    is LangType.ListOf, is LangType.Items -> PropertyIcon.List
    else -> PropertyIcon.Text
}

private val FxTextStyle: TextStyle
    @Composable get() = TextStyle(fontFamily = HikiFonts.monospace, fontSize = 10.sp, fontWeight = FontWeight.Bold, lineHeight = 16.sp)

/** The `fx` marker (ui-databases.md "Computed values"): 16 dp high, 4 dp padding and corners, `primary` 14 %, monospace 10 sp bold. */
@Composable
fun FxMarker(modifier: Modifier = Modifier) {
    val primary = MaterialTheme.colorScheme.primary
    Box(
        modifier
            .height(16.dp)
            .background(primary.copy(alpha = 0.14f), RoundedCornerShape(4.dp))
            .padding(horizontal = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text("fx", style = FxTextStyle, color = primary)
    }
}

/** The marker's width in pixels (for inline placeholders in text). */
@Composable
internal fun fxMarkerWidth(measurer: androidx.compose.ui.text.TextMeasurer): Float {
    val style = FxTextStyle
    val density = LocalDensity.current
    val textWidth = remember(measurer, style) { measurer.measure(androidx.compose.ui.text.AnnotatedString("fx"), style).size.width }
    return textWidth + with(density) { 8.dp.toPx() }
}

/**
 * A computed property's value on a page (ui-properties.md "Computed properties on pages"): a borderless button (6 / 8 dp
 * padding pulled to the value column's start, 8 dp corners, hover 8 %) with the `fx` marker, the value ("–" when there
 * is nothing to compute; "Formula error" in `error`) and "read-only" (12 sp `onSurfaceVariant`); a click opens the
 * formula popover for this page.
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
internal fun ComputedValueButton(state: PagePropertiesState, row: PropertyRow) {
    val colors = MaterialTheme.colorScheme
    val display = row.display as? RowDisplay.Computed ?: RowDisplay.Computed("–")
    val typeName = row.definition?.let { state.snapshot?.registry?.type(it.typeId)?.name }.orEmpty()
    val interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val shape = RoundedCornerShape(PropertiesMetrics.ValueButtonCorner)
    val open = state.formulaPopoverPath == row.path
    var content by androidx.compose.runtime.remember(row.path) { androidx.compose.runtime.mutableStateOf<FormulaPopoverContent?>(null) }
    // Read when it opens (the trace of this page's value), and again when the value changes while it is open.
    androidx.compose.runtime.LaunchedEffect(open, display) {
        content = if (open) state.formulaPopover(row) else null
    }
    val openTypeProperty = LocalOpenTypeProperty.current
    Box {
        androidx.compose.material3.TooltipBox(
            positionProvider = androidx.compose.material3.TooltipDefaults.rememberTooltipPositionProvider(androidx.compose.material3.TooltipAnchorPosition.Below),
            tooltip = { PlainTooltip { Text("Computed by the $typeName type, read-only: click for the formula") } },
            state = androidx.compose.material3.rememberTooltipState(),
        ) {
            Row(
                Modifier
                    .overhang(start = PropertiesMetrics.ValueFieldPull, vertical = 2.dp)
                    .hoverLayer(interactionSource, shape, forced = open)
                    .focusRing(interactionSource, shape)
                    .clickable(interactionSource, indication = null, role = Role.Button) { state.formulaPopoverPath = row.path }
                    .testTag(PropertiesTestTags.computed(row.name))
                    .padding(horizontal = PropertiesMetrics.ValueFieldPaddingHorizontal, vertical = PropertiesMetrics.ValueFieldPaddingVertical),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(PropertiesMetrics.ValueButtonGap),
            ) {
                FxMarker()
                if (display.error != null) {
                    Icon(DatabaseSymbols.Error, null, tint = colors.error, modifier = Modifier.size(16.dp))
                    Text(FORMULA_ERROR, style = MaterialTheme.typography.bodyMedium, color = colors.error, maxLines = 1)
                } else {
                    Text(display.text, style = MaterialTheme.typography.bodyMedium, color = colors.onSurface, maxLines = 1)
                }
                Text("read-only", style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 16.sp), color = colors.onSurfaceVariant, maxLines = 1)
            }
        }
        val shown = content
        if (open && shown != null) {
            val definition = row.definition
            FormulaPopover(
                content = shown,
                onDismiss = { state.formulaPopoverPath = null },
                onEditInType = if (openTypeProperty != null && definition != null) {
                    {
                        state.formulaPopoverPath = null
                        openTypeProperty(definition.typeId, definition.id)
                    }
                } else {
                    null
                },
            )
        }
    }
}

/** Test tag of the formula popover. */
const val FORMULA_POPOVER_TAG = "formula-popover"

/** What the formula popover shows (ui-databases.md "Formula popover"). */
data class FormulaPopoverContent(
    /** "Physics · grade" (the page and the property), or "Subject · grade" without a page. */
    val title: String,
    /** The page's (or type's) icon. */
    val icon: ImageVector,
    /** "Computed by the Subject type, read-only. Defined once on the type, so every Subject page has it." */
    val sub: String,
    /** The formula text; null: none yet. */
    val formula: String?,
    /** What the formula is highlighted with (its type's schema); null: plain. */
    val context: LangContext?,
    /** Its error (cycles included), drawn under the code and in place of the value. */
    val error: String? = null,
    /** The values of its top-level `val`s on this page ("Inputs"). */
    val inputs: List<FormulaInput> = emptyList(),
    /** Its value on this page; null without a page (a column header's "Show formula"). */
    val result: ComputedResult? = null,
    /** "Edit in type “Subject”": opens the type editor at the property. */
    val typeName: String? = null,
    /** "Open Physics" when the page isn't the current one. */
    val openPageTitle: String? = null,
)

/**
 * The formula popover (ui-databases.md "Computed values and the formula popover"), one component for page rows,
 * cells, headers and chips: anchored under what was clicked; `surfaceContainerHigh`, 20 dp corners, level 3, width
 * min(460 dp, window − 32 dp), padding 14 / 16 / 8 dp; role dialog.
 */
@Composable
fun FormulaPopover(
    content: FormulaPopoverContent,
    onDismiss: () -> Unit,
    onEditInType: (() -> Unit)? = null,
    onOpenPage: (() -> Unit)? = null,
    testTag: String = FORMULA_POPOVER_TAG,
) {
    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val gap = with(density) { 4.dp.roundToPx() }
    val windowWidth = with(density) { LocalWindowInfo.current.containerSize.width.toDp() }
    val width = if (windowWidth > 0.dp) minOf(460.dp, windowWidth - 32.dp) else 460.dp
    Popup(
        popupPositionProvider = remember(gap) { io.hiki.app.databases.BelowAnchor(alignEnd = false, gap = gap) },
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true),
    ) {
        Surface(
            color = colors.surfaceContainerHigh,
            shape = RoundedCornerShape(20.dp),
            shadowElevation = 6.dp,
            // A dialog for assistive technology (Compose has no dialog role): a pane titled by its head.
            modifier = Modifier.width(width).semantics { paneTitle = content.title }.testTag(testTag),
        ) {
            Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(content.icon, null, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
                    Text(content.title, style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold), color = colors.onSurface)
                    FxMarker()
                }
                Text(
                    content.sub,
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 16.sp),
                    color = colors.onSurfaceVariant,
                    modifier = Modifier.padding(start = 28.dp, top = 2.dp, bottom = 10.dp),
                )
                FormulaCode(content)
                if (content.inputs.isNotEmpty()) FormulaInputs(content.inputs)
                content.result?.let { FormulaResult(it) }
                Row(
                    Modifier.fillMaxWidth().padding(top = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (content.typeName != null && onEditInType != null) {
                        PropertiesTextButton("Edit in type “${content.typeName}”", onClick = onEditInType, icon = PropertySymbols.EditNote)
                    }
                    if (content.openPageTitle != null && onOpenPage != null) {
                        PropertiesTextButton("Open ${content.openPageTitle}", onClick = onOpenPage, icon = DatabaseSymbols.OpenInNew)
                    }
                    Spacer(Modifier.weight(1f))
                    PropertiesTextButton("Close", onClick = onDismiss)
                }
            }
        }
    }
}

/** The read-only formula, highlighted: `surfaceContainerHighest`, 12 dp corners, padding 10 / 12 dp, monospace 12.5 / 19 sp, scrolls. */
@Composable
private fun FormulaCode(content: FormulaPopoverContent) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier
            .fillMaxWidth()
            .background(colors.surfaceContainerHighest, RoundedCornerShape(12.dp))
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        val formula = content.formula
        val context = content.context
        when {
            formula.isNullOrBlank() -> Text("No formula yet.", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            context == null -> Text(formula, style = TextStyle(fontFamily = HikiFonts.monospace, fontSize = 12.5.sp, lineHeight = 19.sp), color = colors.onSurface)
            else -> {
                val errors = remember(formula, context) { AppLanguage.analyze(formula, context).diagnostics.filter { it.severity == io.hiki.core.lang.Severity.Error } }
                HikiCode(formula, AppLanguage, context, fontSize = 12.5.sp, lineHeight = 19.sp, errors = errors)
            }
        }
    }
}

/** The formula's named values on this page: a segmented list of 36 dp rows (12 / 4 dp corners), name in monospace 12 sp (min 120 dp). */
@Composable
private fun FormulaInputs(inputs: List<FormulaInput>) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        inputs.forEachIndexed { index, input ->
            val top = if (index == 0) 12.dp else 4.dp
            val bottom = if (index == inputs.lastIndex) 12.dp else 4.dp
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 36.dp)
                    .background(colors.surfaceContainerHighest, RoundedCornerShape(topStart = top, topEnd = top, bottomStart = bottom, bottomEnd = bottom))
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    input.name,
                    style = TextStyle(fontFamily = HikiFonts.monospace, fontSize = 12.sp, lineHeight = 18.sp),
                    color = colors.onSurfaceVariant,
                    modifier = Modifier.widthIn(min = 120.dp),
                )
                Text(
                    computedValueText(input.value),
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold),
                    color = colors.onSurface,
                )
            }
        }
    }
}

/** "Value **2.33**" (13 / 18 sp, the value 16 sp semibold); an error: its message in `error`. */
@Composable
private fun FormulaResult(result: ComputedResult) {
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 18.sp)
    Row(Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        when (result) {
            is ComputedResult.Error -> {
                Icon(DatabaseSymbols.Error, null, tint = colors.error, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(buildAnnotatedString {
                    withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(FORMULA_ERROR) }
                    append(": ")
                    append(result.message)
                }, style = style, color = colors.error)
            }
            else -> FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                Text("Value", style = style, color = colors.onSurfaceVariant)
                Text(
                    computedResultText(result).orEmpty(),
                    style = style.copy(fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold),
                    color = colors.onSurface,
                )
            }
        }
    }
}
