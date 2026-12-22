package io.hiki.app.types

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.PropertySymbols
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.properties.typeIcon
import io.hiki.app.theme.withThemeFontFamily
import io.hiki.storage.TypeSummary
import io.hiki.app.ui.focusIndicatorSemantics
import io.hiki.app.ui.focusVisible
import io.hiki.core.model.TypeId
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/** Test tags of the type editor. */
object TypesTestTags {
    const val OVERVIEW = "types-overview"
    const val FILTER = "types-filter"
    const val NEW_TYPE_FAB = "types-new-type"
    const val SIDEBAR_HEADER = "types-sidebar-header"
    const val SIDEBAR_ADD = "types-sidebar-add"
    const val SCREEN = "type-screen"
    const val NAME = "type-name"
    const val ICON_BUTTON = "type-icon-button"
    const val ICON_PICKER = "type-icon-picker"
    const val ICON_SEARCH = "type-icon-search"
    const val MORE = "type-more"
    const val USED_BY_LINK = "type-used-by-link"
    const val USED_BY = "type-used-by"
    const val ADD_PROPERTY = "type-add-property"
    const val DESCRIPTION = "type-description"
    const val DESCRIPTION_EDITOR = "type-description-editor"
    const val ADD_DIALOG = "type-add-dialog"
    const val FILL_VALUE = "type-fill-value"
    const val RETYPE_DIALOG = "type-retype-dialog"
    const val RETYPE_SUBPROPERTIES = "type-retype-subproperties"
    const val REMOVE_DIALOG = "type-remove-dialog"
    const val DELETE_DIALOG = "type-delete-dialog"
    const val CRUMB_TYPES = "type-crumb-types"
    const val CONVERT_GROUP_DIALOG = "type-convert-group-dialog"
    const val GROUP_VALUES_NAME = "type-group-values-name"
    const val GROUP_VALUES_ROWS = "type-group-values-rows"
    const val GROUP_VALUES_NAME_ERROR = "type-group-values-name-error"
    const val GROUP_VALUES_CONFIRM = "type-group-values-confirm"
    const val RETYPE_TO_COMPUTED_DIALOG = "type-retype-to-computed-dialog"
    const val FUNCTIONS_SHEET = "type-functions-sheet"
    const val PREVIEW_PAGE = "type-formula-preview-page"
    const val PREVIEW_VALUE = "type-formula-preview-value"
    const val PREVIEW_STATE = "type-formula-preview-state"

    /** A computed property's formula section, its Functions button and its type text ("Computed · Number"). */
    fun formula(name: String) = "type-property-formula-$name"
    fun functionsButton(name: String) = "type-property-functions-$name"
    fun typeText(name: String) = "type-property-type-text-$name"

    /** A row of the Functions sheet, by its example code. */
    fun functionsExample(code: String) = "type-functions-example-$code"

    /** An option of the "what happens to the values" list of a conversion to Group. */
    fun groupValuesOption(option: GroupValuesOption) = "type-group-values-${option.name}"

    fun overviewRow(name: String) = "types-row-$name"
    fun property(name: String) = "type-property-$name"
    fun propertyName(name: String) = "type-property-name-$name"
    fun propertyType(name: String) = "type-property-type-$name"
    fun switch(name: String, setting: String) = "type-property-$setting-$name"
    fun removeProperty(name: String) = "type-property-remove-$name"
    fun done(name: String) = "type-property-done-$name"
    fun marker(name: String, marker: String) = "type-property-marker-$marker-$name"
    fun iconCell(icon: String) = "type-icon-$icon"
    fun usedByRow(title: String) = "type-used-by-$title"
    fun choiceField(name: String) = "type-choice-field-$name"
    fun defaultField(name: String) = "type-default-$name"
    /** A Group property's + next to its chevron. */
    fun addSubproperty(name: String) = "type-property-add-sub-$name"
    /** "Add subproperty" in a Group property's expanded settings. */
    fun addSubpropertyAction(name: String) = "type-property-add-sub-action-$name"
    /** The indented column of a Group property's subproperties (and its add row). */
    fun subproperties(name: String) = "type-property-children-$name"
    fun subpropertyAddRow(name: String) = "type-property-add-row-$name"
    fun previewName(name: String) = "type-property-preview-name-$name"
}

/**
 * The Types overview (spec "Types overview"): breadcrumb (drawn by the shell), the title, a subtitle, the filter and the
 * segmented alphabetical list, and the "New type" extended FAB at the bottom end of the content area.
 */
@Composable
internal fun TypesOverview(
    editing: TypeEditing,
    onOpenType: (TypeId) -> Unit,
    onNewType: () -> Unit,
    horizontalPadding: Dp,
    topPadding: Dp,
    compact: Boolean,
    header: @Composable () -> Unit = {},
) {
    val colorScheme = MaterialTheme.colorScheme
    LaunchedEffect(editing) {
        // The first signal is the first load (after subscribing, so no change is missed).
        editing.source.usageChanges.collectLatest { editing.loadSummaries() }
    }
    val filter = rememberTextFieldState()
    val query = filter.text.toString().trim()
    val summaries = editing.summaries
    Box(Modifier.fillMaxSize().testTag(TypesTestTags.OVERVIEW)) {
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(start = horizontalPadding, end = horizontalPadding, top = topPadding, bottom = TypeMetrics.ContentBottom),
        ) {
            Column(Modifier.widthIn(max = TypeMetrics.ContentMaxWidth).fillMaxWidth()) {
                header()
                Text(TypeTexts.OVERVIEW_TITLE, style = io.hiki.app.editor.pageTitleTextStyle(), color = colorScheme.onSurface)
                Spacer(Modifier.height(TypeMetrics.TitleToSubtitle))
                Text(
                    // While loading, the registry's count (the same number) so the line doesn't jump.
                    TypeTexts.overviewSubtitle(summaries?.size ?: editing.registry?.allTypes?.count { !it.deleted } ?: 0),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(TypeMetrics.SubtitleToFilter))
                FilterField(filter)
                Spacer(Modifier.height(TypeMetrics.FilterToList))
                if (summaries != null) {
                    val matches = summaries.filter { it.name.contains(query, ignoreCase = true) }
                    if (matches.isEmpty() && query.isNotEmpty()) {
                        Text(
                            TypeTexts.noFilterMatch(query),
                            style = MaterialTheme.typography.bodyMedium,
                            color = colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = TypeMetrics.EmptyPaddingHorizontal, vertical = TypeMetrics.EmptyPaddingVertical),
                        )
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(TypeMetrics.ListGap)) {
                            matches.forEachIndexed { index, summary ->
                                OverviewRow(summary, segmentShape(index, matches.size, TypeMetrics.ListOuterCorner, TypeMetrics.ListInnerCorner)) { onOpenType(summary.typeId) }
                            }
                        }
                    }
                }
            }
        }
        NewTypeFab(
            onClick = onNewType,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(if (compact) TypeMetrics.FabCompactInset else TypeMetrics.FabInset),
        )
    }
}

/** A segment of a segmented list: [outer] corners at the ends of the list, [inner] between. */
internal fun segmentShape(index: Int, count: Int, outer: Dp, inner: Dp): RoundedCornerShape {
    val top = if (index == 0) outer else inner
    val bottom = if (index == count - 1) outer else inner
    return RoundedCornerShape(topStart = top, topEnd = top, bottomEnd = bottom, bottomStart = bottom)
}

/** `.filter`: 48 dp, fully rounded, `surfaceContainerHigh`, `search`, "Filter types". */
@Composable
private fun FilterField(state: androidx.compose.foundation.text.input.TextFieldState) {
    val colorScheme = MaterialTheme.colorScheme
    BasicTextField(
        state = state,
        textStyle = MaterialTheme.typography.bodyLarge.copy(color = colorScheme.onSurface),
        cursorBrush = SolidColor(colorScheme.primary),
        lineLimits = TextFieldLineLimits.SingleLine,
        modifier = Modifier.fillMaxWidth().height(TypeMetrics.FilterHeight).testTag(TypesTestTags.FILTER),
        decorator = { innerTextField ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(colorScheme.surfaceContainerHigh, RoundedCornerShape(TypeMetrics.FilterHeight / 2))
                    .padding(horizontal = TypeMetrics.FilterPadding),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(TypeMetrics.FilterGap),
            ) {
                Icon(PropertySymbols.Search, null, tint = colorScheme.onSurfaceVariant, modifier = Modifier.size(24.dp))
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (state.text.isEmpty()) Text("Filter types", style = MaterialTheme.typography.bodyLarge, color = colorScheme.onSurfaceVariant, maxLines = 1)
                    innerTextField()
                }
            }
        },
    )
}

/** A two-line row: the icon tile, the name and `6 properties · used by 6 pages · …`, and `chevron_right`. */
@Composable
private fun OverviewRow(summary: TypeSummary, shape: RoundedCornerShape, onClick: () -> Unit) {
    val colorScheme = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val keyboardFocused = focusVisible(interactionSource)
    val container = if (hovered || keyboardFocused) colorScheme.onSurface.copy(alpha = 0.08f).compositeOver(colorScheme.surfaceContainer) else colorScheme.surfaceContainer
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = TypeMetrics.OverviewRowMinHeight)
            .background(container, shape)
            .focusIndicatorSemantics(keyboardFocused)
            .hoverable(interactionSource)
            .clickable(interactionSource, indication = null, role = Role.Button, onClick = onClick)
            .padding(
                start = TypeMetrics.OverviewRowPaddingStart,
                end = TypeMetrics.OverviewRowPaddingEnd,
                top = TypeMetrics.OverviewRowPaddingVertical,
                bottom = TypeMetrics.OverviewRowPaddingVertical,
            )
            .testTag(TypesTestTags.overviewRow(summary.name)),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(TypeMetrics.OverviewRowGap),
    ) {
        TypeTile(summary.icon)
        Column(Modifier.weight(1f)) {
            Text(
                summary.name,
                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                color = colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                TypeTexts.overviewSupportingLine(summary),
                style = MaterialTheme.typography.bodyMedium,
                color = colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(
            PropertySymbols.ChevronRight,
            null,
            tint = colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(end = TypeMetrics.ChevronEndMargin).size(24.dp),
        )
    }
}

/** `.type-tile`: 40 dp, 12 dp corners, `secondaryContainer`, the type's icon at 24 dp. */
@Composable
internal fun TypeTile(icon: String?) {
    val colorScheme = MaterialTheme.colorScheme
    Box(
        Modifier.size(TypeMetrics.TileSize).background(colorScheme.secondaryContainer, RoundedCornerShape(TypeMetrics.TileCorner)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(typeIcon(icon), null, tint = colorScheme.onSecondaryContainer, modifier = Modifier.size(TypeMetrics.TileIcon))
    }
}

/**
 * "New type": the M3 Expressive small extended FAB (56 dp, 16 dp corners, 16 dp leading / 20 dp trailing padding,
 * 12 dp icon → label, Title Medium label), `primaryContainer`, level 3 (4 hovered, with an 8 % layer); it scales in
 * when the overview opens (fast spatial). Keyboard focus: a 2 dp `secondary` outline 2 dp outside.
 */
@Composable
internal fun NewTypeFab(onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colorScheme = MaterialTheme.colorScheme
    val motionScheme = MaterialTheme.motionScheme
    val reducedMotion = LocalReducedMotion.current
    val scale = remember { Animatable(if (reducedMotion) 1f else TypeMetrics.FabStartScale) }
    val alpha = remember { Animatable(if (reducedMotion) 1f else 0f) }
    LaunchedEffect(Unit) {
        if (reducedMotion) return@LaunchedEffect
        launch { alpha.animateTo(1f, motionScheme.fastEffectsSpec()) }
        scale.animateTo(1f, motionScheme.fastSpatialSpec())
    }
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val keyboardFocused = focusVisible(interactionSource)
    val elevation by animateDpAsState(if (hovered) TypeMetrics.FabHoverElevation else TypeMetrics.FabElevation, motionScheme.fastEffectsSpec())
    val shape = RoundedCornerShape(TypeMetrics.FabCorner)
    val ringColor = colorScheme.secondary
    Surface(
        onClick = onClick,
        shape = shape,
        color = colorScheme.primaryContainer,
        contentColor = colorScheme.onPrimaryContainer,
        shadowElevation = elevation,
        interactionSource = interactionSource,
        modifier = modifier
            .graphicsLayer {
                scaleX = scale.value
                scaleY = scale.value
                this.alpha = alpha.value
                transformOrigin = TransformOrigin.Center
            }
            .drawBehind {
                if (!keyboardFocused) return@drawBehind
                // `outline: 2px solid secondary; outline-offset: 2px`: the stroke's centre 3 dp outside the edge.
                val outset = 3.dp.toPx()
                drawRoundRect(
                    color = ringColor,
                    topLeft = Offset(-outset, -outset),
                    size = Size(size.width + 2 * outset, size.height + 2 * outset),
                    cornerRadius = CornerRadius(TypeMetrics.FabCorner.toPx() + outset),
                    style = Stroke(2.dp.toPx()),
                )
            }
            .focusIndicatorSemantics(keyboardFocused)
            .testTag(TypesTestTags.NEW_TYPE_FAB),
    ) {
        Row(
            Modifier
                .height(TypeMetrics.FabHeight)
                .background(if (hovered) colorScheme.onPrimaryContainer.copy(alpha = 0.08f) else colorScheme.onPrimaryContainer.copy(alpha = 0f))
                .padding(start = TypeMetrics.FabPaddingStart, end = TypeMetrics.FabPaddingEnd),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(PropertySymbols.Add, null, modifier = Modifier.size(TypeMetrics.FabIcon))
            Spacer(Modifier.width(TypeMetrics.FabIconGap))
            Text("New type", style = MaterialTheme.typography.titleMedium, maxLines = 1)
        }
    }
}
