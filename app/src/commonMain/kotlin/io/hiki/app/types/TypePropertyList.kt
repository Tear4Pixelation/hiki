package io.hiki.app.types

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import io.hiki.app.icons.PropertySymbols
import io.hiki.app.icons.TypeEditorSymbols
import io.hiki.app.platform.localToday
import io.hiki.app.properties.AddRow
import io.hiki.app.properties.CalendarDate
import io.hiki.app.properties.ChooseTypeDialog
import io.hiki.app.properties.DockedDatePicker
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.properties.PropertiesTextButton
import io.hiki.app.properties.SmallIconButton
import io.hiki.app.properties.TypeDropdown
import io.hiki.app.properties.TypeField
import io.hiki.app.properties.compactFilledField
import io.hiki.app.properties.focusRing
import io.hiki.app.properties.formatDate
import io.hiki.app.properties.hoverLayer
import io.hiki.app.properties.icon
import io.hiki.app.properties.normalizeNumber
import io.hiki.app.properties.vector
import io.hiki.app.ui.menu.HikiMenu
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValueType
import io.hiki.core.properties.TypeRegistry
import kotlin.math.roundToInt

/**
 * The type's properties (spec "Properties"): one `surfaceContainer` container (24 dp corners, 8 dp padding), the
 * "Properties" header with the count, the properties (2 dp apart), each collapsed or expanded (one at a time), and
 * "+ Add property" or the add row.
 */
@Composable
internal fun PropertiesContainer(state: TypeScreenState, compact: Boolean, touch: Boolean, onOpenType: (TypeId) -> Unit) {
    val colorScheme = MaterialTheme.colorScheme
    val registry = state.registry ?: return
    val properties = state.properties
    Column(
        Modifier
            .fillMaxWidth()
            .background(colorScheme.surfaceContainer, RoundedCornerShape(TypeMetrics.ContainerCorner))
            .padding(TypeMetrics.ContainerPadding),
    ) {
        Row(
            Modifier.fillMaxWidth().height(TypeMetrics.HeaderHeight).padding(start = TypeMetrics.HeaderPaddingStart, end = TypeMetrics.HeaderPaddingEnd),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(TypeMetrics.HeaderGap),
        ) {
            Text("Properties", style = MaterialTheme.typography.titleSmall, color = colorScheme.onSurfaceVariant)
            Text(
                properties.size.toString(),
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Normal),
                color = colorScheme.onSurfaceVariant.copy(alpha = TypeMetrics.CountAlpha),
            )
        }
        if (properties.isEmpty()) {
            Text(
                TypeTexts.NO_PROPERTIES,
                style = MaterialTheme.typography.bodyMedium,
                color = colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(
                    start = TypeMetrics.EmptyListPaddingHorizontal,
                    end = TypeMetrics.EmptyListPaddingHorizontal,
                    top = TypeMetrics.EmptyListPaddingTop,
                    bottom = TypeMetrics.EmptyListPaddingBottom,
                ),
            )
        } else {
            ReorderableProperties(state, properties, registry, compact, touch, onOpenType)
        }
        Row(Modifier.fillMaxWidth().padding(top = TypeMetrics.FootTop), verticalAlignment = Alignment.CenterVertically) {
            // A subproperty's add row shows under its Group property instead.
            val draft = state.addDraft?.takeIf { state.addParentId == null }
            if (draft == null) {
                PropertiesTextButton("Add property", icon = PropertySymbols.Add, onClick = state::startAdding, modifier = Modifier.testTag(TypesTestTags.ADD_PROPERTY))
            } else {
                AddRow(state, draft, state.typeChoices)
            }
        }
    }
}

/**
 * The properties of one level (the top level, or one Group property's subproperties), 2 dp apart; a drag on a handle
 * moves one among its siblings (it follows the pointer above the others, with its subproperties; dropped, it takes the
 * place its centre is over: `property.move`). Each property is followed by its subproperties, indented 20 dp.
 */
@Composable
private fun ReorderableProperties(
    state: TypeScreenState,
    properties: List<PropertyDefinition>,
    registry: TypeRegistry,
    compact: Boolean,
    touch: Boolean,
    onOpenType: (TypeId) -> Unit,
) {
    val heights = remember { mutableStateMapOf<PropertyId, Int>() }
    var draggedId by remember { mutableStateOf<PropertyId?>(null) }
    var dragOffset by remember { mutableFloatStateOf(0f) }
    var gapPx by remember { mutableIntStateOf(0) }
    fun dropTarget(): Int {
        val fromIndex = properties.indexOfFirst { it.id == draggedId }
        if (fromIndex < 0) return -1
        // Centres of the rows as laid out, and the dragged row's centre where the pointer took it.
        var top = 0f
        val centres = properties.map { property ->
            val height = heights[property.id] ?: 0
            (top + height / 2f).also { top += height + gapPx }
        }
        val draggedCentre = centres[fromIndex] + dragOffset
        return centres.indices.filter { it != fromIndex }.count { centres[it] < draggedCentre }
    }
    Column(
        Modifier.fillMaxWidth().layoutGap { gapPx = it },
        verticalArrangement = Arrangement.spacedBy(TypeMetrics.PropertyGap),
    ) {
        properties.forEach { property ->
            val dragging = draggedId == property.id
            Column(
                Modifier
                    .fillMaxWidth()
                    .onSizeChanged { heights[property.id] = it.height }
                    .then(if (dragging) Modifier.zIndex(1f).graphicsLayer { translationY = dragOffset } else Modifier),
                verticalArrangement = Arrangement.spacedBy(TypeMetrics.PropertyGap),
            ) {
                PropertyItem(
                    state = state,
                    property = property,
                    registry = registry,
                    open = state.openPropertyId == property.id,
                    compact = compact,
                    touch = touch,
                    dragging = dragging,
                    onOpenType = onOpenType,
                    dragHandle = Modifier.pointerInput(property.id, properties) {
                        detectDragGestures(
                            onDragStart = {
                                draggedId = property.id
                                dragOffset = 0f
                            },
                            onDragEnd = {
                                val target = dropTarget()
                                val fromIndex = properties.indexOfFirst { it.id == property.id }
                                draggedId = null
                                dragOffset = 0f
                                if (target >= 0 && fromIndex >= 0 && target != fromIndex) state.moveProperty(fromIndex, target, properties)
                            },
                            onDragCancel = {
                                draggedId = null
                                dragOffset = 0f
                            },
                        ) { change, amount ->
                            change.consume()
                            dragOffset += amount.y
                        }
                    },
                    modifier = Modifier.testTag(TypesTestTags.property(property.name)),
                )
                Subproperties(state, property, registry, compact, touch, onOpenType)
            }
        }
    }
}

/**
 * A Group property's subproperties (full property rows, reorderable among themselves) and, while adding one, the add
 * row: indented 20 dp per level, as nested rows on a page (ui-properties.md).
 */
@Composable
private fun Subproperties(
    state: TypeScreenState,
    parent: PropertyDefinition,
    registry: TypeRegistry,
    compact: Boolean,
    touch: Boolean,
    onOpenType: (TypeId) -> Unit,
) {
    val children = state.childrenOf(parent)
    val draft = state.addDraft?.takeIf { state.addParentId == parent.id }
    if (children.isEmpty() && draft == null) return
    Column(
        Modifier.fillMaxWidth().padding(start = TypeMetrics.SubpropertyIndent).testTag(TypesTestTags.subproperties(parent.name)),
        verticalArrangement = Arrangement.spacedBy(TypeMetrics.PropertyGap),
    ) {
        if (children.isNotEmpty()) ReorderableProperties(state, children, registry, compact, touch, onOpenType)
        if (draft != null) {
            Row(Modifier.fillMaxWidth().testTag(TypesTestTags.subpropertyAddRow(parent.name)), verticalAlignment = Alignment.CenterVertically) {
                AddRow(state, draft, state.typeChoices)
            }
        }
    }
}

/** Reports the 2 dp gap in pixels (for the drop target). */
@Composable
private fun Modifier.layoutGap(onGap: (Int) -> Unit): Modifier {
    val density = androidx.compose.ui.platform.LocalDensity.current
    val gap = with(density) { TypeMetrics.PropertyGap.roundToPx() }
    LaunchedEffect(gap) { onGap(gap) }
    return this
}

/**
 * One property: the collapsed row (16 dp corners, 8 % hover; a click anywhere, Enter or Space toggles) and, while open,
 * its settings; the surface turns `surfaceContainerHigh` (fast effects). The detail grows in with a fade (default
 * spatial) and shrinks out (emphasized, 300 ms).
 */
@Composable
private fun PropertyItem(
    state: TypeScreenState,
    property: PropertyDefinition,
    registry: TypeRegistry,
    open: Boolean,
    compact: Boolean,
    touch: Boolean,
    dragging: Boolean,
    onOpenType: (TypeId) -> Unit,
    dragHandle: Modifier,
    modifier: Modifier,
) {
    val colorScheme = MaterialTheme.colorScheme
    val motionScheme = MaterialTheme.motionScheme
    val reducedMotion = LocalReducedMotion.current
    val shape = RoundedCornerShape(TypeMetrics.PropertyCorner)
    val surface by animateColorAsState(
        when {
            open || dragging -> colorScheme.surfaceContainerHigh
            else -> colorScheme.surfaceContainerHigh.copy(alpha = 0f)
        },
        if (reducedMotion) snap() else motionScheme.fastEffectsSpec(),
    )
    Column(modifier.fillMaxWidth().background(surface, shape)) {
        CollapsedRow(state, property, registry, open, touch, dragging, dragHandle)
        val enter = if (reducedMotion) EnterTransition.None else expandVertically(motionScheme.defaultSpatialSpec(), expandFrom = Alignment.Top) + fadeIn(motionScheme.defaultEffectsSpec())
        val exit = if (reducedMotion) {
            ExitTransition.None
        } else {
            shrinkVertically(tween(TypeMetrics.CollapseDurationMillis, easing = TypeMetrics.EmphasizedEasing), shrinkTowards = Alignment.Top) +
                fadeOut(tween(TypeMetrics.CollapseDurationMillis, easing = TypeMetrics.EmphasizedEasing))
        }
        AnimatedVisibility(visible = open, enter = enter, exit = exit) {
            PropertyDetail(state, property, registry, compact, onOpenType)
        }
    }
}

@Composable
private fun CollapsedRow(
    state: TypeScreenState,
    property: PropertyDefinition,
    registry: TypeRegistry,
    open: Boolean,
    touch: Boolean,
    dragging: Boolean,
    dragHandle: Modifier,
) {
    val colorScheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(TypeMetrics.PropertyCorner)
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val chevronRotation by animateFloatAsState(
        if (open) 180f else 0f,
        if (LocalReducedMotion.current) snap() else MaterialTheme.motionScheme.defaultSpatialSpec(),
    )
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // A subproperty's name column gives up its indentation, so the type labels of all levels line up (as values
        // do on a page; proposed).
        val nameMinWidth = (TypeMetrics.NameMinWidth - TypeMetrics.SubpropertyIndent * state.depthOf(property)).coerceAtLeast(TypeMetrics.NestedNameMinWidth)
        val nameMaxWidth = (maxWidth * TypeMetrics.NameMaxFraction).coerceAtLeast(nameMinWidth)
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = TypeMetrics.RowMinHeight)
                .hoverLayer(interactionSource, shape)
                .focusRing(interactionSource, shape)
                .clickable(interactionSource, indication = null, role = Role.Button, onClickLabel = if (open) "Collapse" else "Expand") {
                    state.toggleOpen(property.id)
                }
                .onKeyEvent { event ->
                    if (event.type == KeyEventType.KeyDown && event.key == Key.Spacebar) {
                        state.toggleOpen(property.id)
                        true
                    } else {
                        false
                    }
                }
                .semantics { stateDescription = if (open) "Expanded" else "Collapsed" }
                .padding(horizontal = TypeMetrics.RowPaddingHorizontal),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(TypeMetrics.RowGap),
        ) {
            // Visible on hover, while expanded or dragged, and always on touch.
            val handleVisible = hovered || open || touch || dragging
            Box(
                dragHandle
                    .width(TypeMetrics.DragSlotWidth)
                    .height(TypeMetrics.DragSlotHeight)
                    .graphicsLayer { alpha = if (handleVisible) 1f else 0f }
                    .semantics { contentDescription = "Drag to reorder" },
                contentAlignment = Alignment.Center,
            ) {
                Icon(TypeEditorSymbols.DragIndicator, null, tint = colorScheme.onSurfaceVariant, modifier = Modifier.size(TypeMetrics.DragIcon))
            }
            Icon(property.valueType.icon(registry).vector(), null, tint = colorScheme.onSurfaceVariant, modifier = Modifier.size(TypeMetrics.PrimitiveIcon))
            Text(
                property.name,
                style = MaterialTheme.typography.labelLarge,
                color = colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(min = nameMinWidth, max = nameMaxWidth),
            )
            TypeAndMarkers(
                typeLabel = { TypeLabelText(propertyTypeLabel(property.valueType, registry, state.resultTypeLabel(property)), Modifier.testTag(TypesTestTags.typeText(property.name))) },
                markers = markerViews(property),
                modifier = Modifier.weight(1f),
            )
            if (state.offersSubproperties(property)) {
                // Like the drag handle: on hover, while expanded and always on touch; and while it has focus.
                AddSubpropertyButton(
                    property = property,
                    rowShowsAffordances = hovered || open || touch || dragging,
                    onClick = { state.startAddingSubproperty(property) },
                )
            }
            Box(Modifier.size(TypeMetrics.ChevronSlot), contentAlignment = Alignment.Center) {
                Icon(
                    PropertySymbols.ExpandMore,
                    null,
                    tint = colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(TypeMetrics.ChevronIcon).graphicsLayer { rotationZ = chevronRotation },
                )
            }
        }
    }
}

/**
 * A Group property's + next to its chevron (40 dp slot, 20 dp `add`, circular 8 % hover): adds a subproperty. Shown
 * with the row's other affordances or while focused (keyboard).
 */
@Composable
private fun AddSubpropertyButton(property: PropertyDefinition, rowShowsAffordances: Boolean, onClick: () -> Unit) {
    val colorScheme = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()
    val visible = rowShowsAffordances || focused
    val shape = androidx.compose.foundation.shape.CircleShape
    Box(
        Modifier
            .size(TypeMetrics.ChevronSlot)
            .graphicsLayer { alpha = if (visible) 1f else 0f }
            .hoverLayer(interactionSource, shape)
            .focusRing(interactionSource, shape)
            .clickable(interactionSource, indication = null, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = "Add subproperty to ${property.name}" }
            .testTag(TypesTestTags.addSubproperty(property.name)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            PropertySymbols.Add,
            null,
            tint = colorScheme.onSurfaceVariant,
            modifier = Modifier.size(TypeMetrics.AddSubpropertyIcon),
        )
    }
}

/** "Text", "Select (4 choices)" (the count lighter) or an embedded type's tag. */
@Composable
private fun TypeLabelText(label: PropertyTypeLabel, modifier: Modifier = Modifier) {
    val colorScheme = MaterialTheme.colorScheme
    when (label) {
        is PropertyTypeLabel.Plain -> Text(label.text, style = MaterialTheme.typography.bodyMedium, color = colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = modifier)
        // "Computed · Number", or "Computed · no formula yet" (that part at 70 %, upright as in the mockup).
        is PropertyTypeLabel.Computed -> Text(
            buildAnnotatedString {
                append("Computed · ")
                val result = label.resultType
                if (result != null) {
                    append(result)
                } else {
                    withStyle(SpanStyle(color = colorScheme.onSurfaceVariant.copy(alpha = colorScheme.onSurfaceVariant.alpha * TypeMetrics.NoFormulaAlpha))) {
                        append("no formula yet")
                    }
                }
            },
            style = MaterialTheme.typography.bodyMedium,
            color = colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = modifier,
        )
        is PropertyTypeLabel.Select -> Text(
            buildAnnotatedString {
                append("Select ")
                withStyle(SpanStyle(color = colorScheme.onSurfaceVariant.copy(alpha = colorScheme.onSurfaceVariant.alpha * TypeMetrics.ChoiceCountAlpha))) {
                    append("(${TypeTexts.count(label.choiceCount, "choice", "choices")})")
                }
            },
            style = MaterialTheme.typography.bodyMedium,
            color = colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        is PropertyTypeLabel.Embedded -> SmallTag(label.typeName, colorScheme.surfaceContainerHighest, colorScheme.onSurfaceVariant)
    }
}

/** 20 dp, 6 dp corners, Label Small 11 sp medium: a type tag or a marker. */
@Composable
private fun SmallTag(text: String, container: Color, content: Color, modifier: Modifier = Modifier, icon: androidx.compose.ui.graphics.vector.ImageVector? = null) {
    Row(
        modifier
            .height(TypeMetrics.TagHeight)
            .background(container, RoundedCornerShape(TypeMetrics.TagCorner))
            .padding(horizontal = TypeMetrics.TagPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(TypeMetrics.MarkerIconGap),
    ) {
        if (icon != null) Icon(icon, null, tint = content, modifier = Modifier.size(TypeMetrics.MarkerIcon))
        Text(text, style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.5.sp), color = content, maxLines = 1)
    }
}

/** The switches that are on, read-only: Preview (`primaryContainer`, `visibility`), Can be empty, Shared. */
private fun markerViews(property: PropertyDefinition): List<@Composable () -> Unit> {
    val markers = property.markers
    return buildList {
        if (markers.preview) {
            add {
                val colorScheme = MaterialTheme.colorScheme
                SmallTag("Preview", colorScheme.primaryContainer, colorScheme.onPrimaryContainer, Modifier.testTag(TypesTestTags.marker(property.name, "preview")), icon = PropertySymbols.Visibility)
            }
        }
        if (markers.canBeEmpty) {
            add {
                val colorScheme = MaterialTheme.colorScheme
                SmallTag("Can be empty", colorScheme.surfaceContainerHighest, colorScheme.onSurfaceVariant, Modifier.testTag(TypesTestTags.marker(property.name, "empty")))
            }
        }
        if (markers.shared) {
            add {
                val colorScheme = MaterialTheme.colorScheme
                SmallTag("Shared", colorScheme.surfaceContainerHighest, colorScheme.onSurfaceVariant, Modifier.testTag(TypesTestTags.marker(property.name, "shared")))
            }
        }
    }
}

/**
 * The type label at the start and the markers at the end (4 dp apart). The type comes first: it takes its width
 * (ellipsized if there is none left); the markers get the rest, and a marker that doesn't fit whole is left out, last
 * first, so the chevron always keeps its slot on narrow widths (proposed — for user review).
 */
@Composable
private fun TypeAndMarkers(typeLabel: @Composable () -> Unit, markers: List<@Composable () -> Unit>, modifier: Modifier = Modifier) {
    androidx.compose.ui.layout.Layout(
        contents = listOf(typeLabel) + markers,
        modifier = modifier,
    ) { measurables, constraints ->
        val gap = TypeMetrics.MarkerGap.roundToPx()
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val markerPlaceables = measurables.drop(1).map { it.first().measure(loose.copy(maxWidth = androidx.compose.ui.unit.Constraints.Infinity)) }
        // A gap of the row (12 dp) between the type and the markers when both show.
        val typeGap = TypeMetrics.RowGap.roundToPx()
        val typeMeasurable = measurables.first().first()
        val typeNatural = typeMeasurable.maxIntrinsicWidth(constraints.maxHeight)
        val typeWidth = typeNatural.coerceAtMost(constraints.maxWidth)
        var room = constraints.maxWidth - typeWidth - typeGap
        // Keep markers from the start while they fit whole.
        val shown = ArrayList<androidx.compose.ui.layout.Placeable>()
        for (placeable in markerPlaceables) {
            val needed = placeable.width + if (shown.isEmpty()) 0 else gap
            if (needed > room) break
            shown += placeable
            room -= needed
        }
        val typePlaceable = typeMeasurable.measure(loose.copy(maxWidth = typeWidth))
        val height = maxOf(typePlaceable.height, shown.maxOfOrNull { it.height } ?: 0)
        layout(constraints.maxWidth, height) {
            typePlaceable.placeRelative(0, (height - typePlaceable.height) / 2)
            var x = constraints.maxWidth - (shown.sumOf { it.width } + gap * (shown.size - 1).coerceAtLeast(0))
            for (placeable in shown) {
                placeable.placeRelative(x, (height - placeable.height) / 2)
                x += placeable.width + gap
            }
        }
    }
}

// region Expanded detail

/**
 * Every setting (spec "Expanded detail"): Name + Type, the choices of a select, the three switches, the default value,
 * Remove property and Done. Padding 4 / 16 / 12 dp, 44 dp from the start (12 dp on compact widths), 12 dp between parts.
 */
@Composable
private fun PropertyDetail(state: TypeScreenState, property: PropertyDefinition, registry: TypeRegistry, compact: Boolean, onOpenType: (TypeId) -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(
            start = if (compact) TypeMetrics.DetailCompactPaddingStart else TypeMetrics.DetailPaddingStart,
            end = TypeMetrics.DetailPaddingEnd,
            top = TypeMetrics.DetailPaddingTop,
            bottom = TypeMetrics.DetailPaddingBottom,
        ),
    ) {
        NameAndType(state, property)
        if (property.valueType is ValueType.Select) {
            Spacer(Modifier.height(TypeMetrics.DetailGap))
            LabeledField("Choices") { Choices(state, property, property.valueType as ValueType.Select) }
        }
        if (property.isComputed) {
            // ui-types.md "Expanded settings": the formula, only "Show in preview", and the note instead of a default.
            Spacer(Modifier.height(TypeMetrics.DetailGap))
            FormulaSection(state, property)
            Spacer(Modifier.height(TypeMetrics.DetailGap))
            Switches(state, property)
            Spacer(Modifier.height(TypeMetrics.DetailGap))
            ComputedNote()
        } else {
            Spacer(Modifier.height(TypeMetrics.DetailGap))
            Switches(state, property)
            Spacer(Modifier.height(TypeMetrics.DetailGap))
            DefaultValue(state, property, registry, onOpenType)
        }
        // `.detail-foot` margin-top: -4 dp.
        Spacer(Modifier.height(TypeMetrics.DetailGap - TypeMetrics.FootPull))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            PropertiesTextButton(
                "Remove property",
                icon = PropertySymbols.Delete,
                color = MaterialTheme.colorScheme.error,
                onClick = { state.requestRemove(property) },
                modifier = Modifier.testTag(TypesTestTags.removeProperty(property.name)),
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (state.offersSubproperties(property)) {
                    // The same add row as the collapsed row's +.
                    PropertiesTextButton(
                        "Add subproperty",
                        icon = PropertySymbols.Add,
                        onClick = { state.startAddingSubproperty(property) },
                        modifier = Modifier.testTag(TypesTestTags.addSubpropertyAction(property.name)),
                    )
                }
                PropertiesTextButton("Done", onClick = { state.toggleOpen(property.id) }, modifier = Modifier.testTag(TypesTestTags.done(property.name)))
            }
        }
    }
}

/** A field's label above it: 12 sp medium, `onSurfaceVariant`, 4 dp gap. */
@Composable
private fun LabeledField(label: String, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(TypeMetrics.FieldLabelGap)) {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.5.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        content()
    }
}

/** Name (flex 1, at least 200 dp) and Type (220 dp, at least 180), side by side, wrapping when there's no room. */
@Composable
private fun NameAndType(state: TypeScreenState, property: PropertyDefinition) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val available = maxWidth
        val typeWidth = TypeMetrics.TypeFieldBasis.coerceAtMost(available).coerceAtLeast(TypeMetrics.TypeFieldMinWidth.coerceAtMost(available))
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(TypeMetrics.FieldRowGap),
            verticalArrangement = Arrangement.spacedBy(TypeMetrics.FieldRowGap),
        ) {
            LabeledField("Name", Modifier.weight(1f).widthIn(min = TypeMetrics.NameFieldBasis.coerceAtMost(available))) {
                PropertyNameField(state, property)
            }
            LabeledField("Type", Modifier.width(typeWidth)) { PropertyTypeField(state, property) }
        }
    }
}

/** A filled field (`.filled`): 40 dp, `surfaceContainerHighest`, 1 dp indicator (2 dp `primary` focused), 14 sp. */
@Composable
private fun FilledTextField(
    fieldState: TextFieldState,
    placeholder: String?,
    onCommit: () -> Unit,
    modifier: Modifier = Modifier,
    onEscape: (() -> Unit)? = null,
    enabled: Boolean = true,
    isError: Boolean = false,
) {
    val colorScheme = MaterialTheme.colorScheme
    val focusManager = LocalFocusManager.current
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()
    var hadFocus by remember { mutableStateOf(false) }
    BasicTextField(
        state = fieldState,
        enabled = enabled,
        textStyle = MaterialTheme.typography.bodyMedium.copy(color = if (enabled) colorScheme.onSurface else colorScheme.onSurface.copy(alpha = TypeMetrics.DisabledAlpha)),
        cursorBrush = SolidColor(colorScheme.primary),
        lineLimits = TextFieldLineLimits.SingleLine,
        interactionSource = interactionSource,
        modifier = modifier
            .fillMaxWidth()
            .height(TypeMetrics.FieldHeight)
            .onFocusChanged { focus ->
                if (focus.isFocused) {
                    hadFocus = true
                } else if (hadFocus) {
                    hadFocus = false
                    onCommit()
                }
            }
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (event.key) {
                    Key.Enter, Key.NumPadEnter -> {
                        focusManager.clearFocus()
                        true
                    }
                    Key.Escape -> if (onEscape != null) {
                        onEscape()
                        focusManager.clearFocus()
                        true
                    } else {
                        false
                    }
                    else -> false
                }
            },
        decorator = { innerTextField ->
            Box(Modifier.fillMaxWidth().compactFilledField(active = focused, isError = isError).padding(horizontal = TypeMetrics.FieldPadding), contentAlignment = Alignment.CenterStart) {
                if (placeholder != null && fieldState.text.isEmpty()) {
                    Text(
                        placeholder,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (enabled) colorScheme.onSurfaceVariant else colorScheme.onSurface.copy(alpha = TypeMetrics.DisabledAlpha),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                innerTextField()
            }
        },
    )
}

/** Renames on Enter or blur (with values: `property.rename`, shareable: `property.renameWithValues`). */
@Composable
private fun PropertyNameField(state: TypeScreenState, property: PropertyDefinition) {
    val field = rememberTextFieldState(property.name)
    LaunchedEffect(property.name) { if (field.text.toString() != property.name) field.setTextAndPlaceCursorAtEnd(property.name) }
    FilledTextField(
        fieldState = field,
        placeholder = null,
        onCommit = {
            if (!state.renameProperty(property, field.text.toString())) field.setTextAndPlaceCursorAtEnd(property.name)
        },
        onEscape = { field.setTextAndPlaceCursorAtEnd(property.name) },
        modifier = Modifier.testTag(TypesTestTags.propertyName(property.name)),
    )
}

/** The searchable type dropdown of the add row (no type that would close a cycle); a pick starts the retype flow. */
@Composable
private fun PropertyTypeField(state: TypeScreenState, property: PropertyDefinition) {
    var dropdownOpen by remember { mutableStateOf(false) }
    var dialogOpen by remember { mutableStateOf(false) }
    val choices = state.typeChoices
    val currentKey = choiceKeyOf(property.valueType)
    fun pick(key: io.hiki.app.properties.TypeChoiceKey) {
        dropdownOpen = false
        dialogOpen = false
        state.requestRetype(property, key)
    }
    Box {
        TypeField(
            choice = choices.firstOrNull { it.key == currentKey },
            open = dropdownOpen,
            onClick = { dropdownOpen = !dropdownOpen },
            modifier = Modifier.fillMaxWidth(),
            testTag = TypesTestTags.propertyType(property.name),
        )
        if (dropdownOpen) {
            TypeDropdown(
                choices = choices,
                selected = currentKey,
                onPick = ::pick,
                onShowAll = {
                    dropdownOpen = false
                    dialogOpen = true
                },
                onDismiss = { dropdownOpen = false },
            )
        }
    }
    if (dialogOpen) ChooseTypeDialog(choices = choices, selected = currentKey, onPick = ::pick, onDismiss = { dialogOpen = false })
}

/**
 * A select's choices (ui-select.md "The choices editor"): chips with the colour circle, the icon button, the label and
 * ✕, dragged to reorder, then "Add choice…" (32 dp; Enter adds).
 */
@Composable
private fun Choices(state: TypeScreenState, property: PropertyDefinition, select: ValueType.Select) {
    val actions = remember(state, property) { state.choiceActions(property) }
    io.hiki.app.select.ChoiceEditor(select.choices, actions) {
        AddChoiceField(onAdd = { label -> state.addChoice(property, label) }, modifier = Modifier.testTag(TypesTestTags.choiceField(property.name)))
    }
}

@Composable
private fun AddChoiceField(onAdd: (String) -> Unit, modifier: Modifier = Modifier) {
    val colorScheme = MaterialTheme.colorScheme
    val field = rememberTextFieldState()
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()
    val shape = RoundedCornerShape(TypeMetrics.InputChipCorner)
    BasicTextField(
        state = field,
        textStyle = MaterialTheme.typography.bodyMedium.copy(color = colorScheme.onSurface),
        cursorBrush = SolidColor(colorScheme.primary),
        lineLimits = TextFieldLineLimits.SingleLine,
        interactionSource = interactionSource,
        modifier = modifier
            .width(TypeMetrics.ChoiceFieldWidth)
            .height(TypeMetrics.InputChipHeight)
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && (event.key == Key.Enter || event.key == Key.NumPadEnter)) {
                    val text = field.text.toString()
                    if (text.isNotBlank()) {
                        onAdd(text)
                        field.clearText()
                    }
                    true
                } else {
                    false
                }
            },
        decorator = { innerTextField ->
            Box(
                Modifier
                    .background(colorScheme.surfaceContainerHighest, shape)
                    .border(if (focused) 2.dp else 1.dp, if (focused) colorScheme.primary else colorScheme.outlineVariant, shape)
                    .padding(horizontal = TypeMetrics.ChoiceFieldPadding),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (field.text.isEmpty()) Text("Add choice…", style = MaterialTheme.typography.bodyMedium, color = colorScheme.onSurfaceVariant, maxLines = 1)
                innerTextField()
            }
        },
    )
}

/**
 * The settings as a segmented list of 56 dp items with an M3 switch; the whole item toggles. While "Show in preview"
 * is on, the "Preview name" item follows it (proposed: shown only then; the switch's supporting text names it while
 * off, so it stays discoverable).
 */
@Composable
private fun Switches(state: TypeScreenState, property: PropertyDefinition) {
    val showsPreviewName = property.preview
    // A Group property has no "Can be empty" (it is never empty itself; VISION §3 "Groups are containers").
    val showsCanBeEmpty = property.offersCanBeEmpty
    // A computed property has neither (nothing is stored, nothing to merge; ui-types.md "Computed properties").
    val showsShareable = property.offersShareable
    val count = 1 + (if (showsPreviewName) 1 else 0) + (if (showsCanBeEmpty) 1 else 0) + (if (showsShareable) 1 else 0)
    var index = 0
    fun shape() = segmentShape(index++, count, TypeMetrics.SwitchOuterCorner, TypeMetrics.SwitchInnerCorner)
    Column(verticalArrangement = Arrangement.spacedBy(TypeMetrics.SwitchGap)) {
        SwitchRow(
            icon = PropertySymbols.Visibility,
            title = "Show in preview",
            supporting = if (property.preview) "Shown while a page’s properties are collapsed" else "Shown while a page’s properties are collapsed, under its name or a preview name",
            checked = property.preview,
            shape = shape(),
            testTag = TypesTestTags.switch(property.name, "preview"),
        ) { state.setPreview(property, it) }
        if (showsPreviewName) PreviewNameRow(state, property, shape())
        if (showsCanBeEmpty) {
            SwitchRow(
                icon = PropertySymbols.Block,
                title = "Can be empty",
                supporting = "Pages may mark it as explicitly empty (e.g. an unknown author)",
                checked = property.mayBeEmpty,
                shape = shape(),
                testTag = TypesTestTags.switch(property.name, "empty"),
            ) { state.setMayBeEmpty(property, it) }
        }
        if (showsShareable) {
            SwitchRow(
                icon = TypeEditorSymbols.Join,
                title = "Shareable",
                supporting = "Merges with same-named shareable properties of a page’s other types",
                checked = property.shareable,
                shape = shape(),
                testTag = TypesTestTags.switch(property.name, "shared"),
            ) { state.setShareable(property, it) }
        }
    }
}

/**
 * "Preview name" (proposed): an item of the switches' list like the others (20 dp `edit` icon, title, supporting
 * text) with a filled field at the end instead of a switch; the property's name as placeholder (empty: the name is
 * used). Enter or blur sets it, Esc puts the stored one back.
 */
@Composable
private fun PreviewNameRow(state: TypeScreenState, property: PropertyDefinition, shape: RoundedCornerShape) {
    val colorScheme = MaterialTheme.colorScheme
    val stored = property.previewName.orEmpty()
    val field = rememberTextFieldState(stored)
    LaunchedEffect(stored) { if (field.text.toString() != stored) field.setTextAndPlaceCursorAtEnd(stored) }
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = TypeMetrics.SwitchRowMinHeight)
            .background(colorScheme.surfaceContainerHighest, shape)
            .padding(start = TypeMetrics.SwitchRowPaddingStart, end = TypeMetrics.SwitchRowPaddingEnd, top = TypeMetrics.SwitchRowPaddingVertical, bottom = TypeMetrics.SwitchRowPaddingVertical),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(TypeMetrics.SwitchRowGap),
    ) {
        Icon(PropertySymbols.Edit, null, tint = colorScheme.onSurfaceVariant, modifier = Modifier.size(TypeMetrics.SwitchRowIcon))
        Column(Modifier.weight(1f)) {
            Text("Preview name", style = MaterialTheme.typography.labelLarge, color = colorScheme.onSurface)
            Text(
                "Its name in the preview; empty uses “${state.defaultPreviewLabel(property)}”",
                style = MaterialTheme.typography.bodySmall,
                color = colorScheme.onSurfaceVariant,
            )
        }
        FilledTextField(
            fieldState = field,
            placeholder = state.defaultPreviewLabel(property),
            onCommit = { state.setPreviewName(property, field.text.toString()) },
            onEscape = { field.setTextAndPlaceCursorAtEnd(stored) },
            modifier = Modifier
                .widthIn(min = TypeMetrics.PreviewNameFieldMinWidth, max = TypeMetrics.PreviewNameFieldMaxWidth)
                .semantics { contentDescription = "Preview name" }
                .testTag(TypesTestTags.previewName(property.name)),
        )
    }
}

@Composable
private fun SwitchRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    supporting: String,
    checked: Boolean,
    shape: RoundedCornerShape,
    testTag: String,
    onChange: (Boolean) -> Unit,
) {
    val colorScheme = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = TypeMetrics.SwitchRowMinHeight)
            .background(colorScheme.surfaceContainerHighest, shape)
            .hoverLayer(interactionSource, shape)
            .focusRing(interactionSource, shape)
            .clickable(interactionSource, indication = null) { onChange(!checked) }
            .semantics(mergeDescendants = true) {
                role = Role.Switch
                toggleableState = ToggleableState(checked)
            }
            .padding(start = TypeMetrics.SwitchRowPaddingStart, end = TypeMetrics.SwitchRowPaddingEnd, top = TypeMetrics.SwitchRowPaddingVertical, bottom = TypeMetrics.SwitchRowPaddingVertical)
            .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(TypeMetrics.SwitchRowGap),
    ) {
        Icon(icon, null, tint = colorScheme.onSurfaceVariant, modifier = Modifier.size(TypeMetrics.SwitchRowIcon))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.labelLarge, color = colorScheme.onSurface)
            Text(supporting, style = MaterialTheme.typography.bodySmall, color = colorScheme.onSurfaceVariant)
        }
        // The row's presses reach the switch (its handle grows to 28 dp while pressed).
        Switch(checked = checked, onCheckedChange = null, interactionSource = interactionSource)
    }
}

/**
 * "Default value": a field matching the kind, "None (missing)" when unset, and the note; an embedded type's comes from
 * that type (a link), a list or group starts empty.
 */
@Composable
private fun DefaultValue(state: TypeScreenState, property: PropertyDefinition, registry: TypeRegistry, onOpenType: (TypeId) -> Unit) {
    val colorScheme = MaterialTheme.colorScheme
    val noteStyle = MaterialTheme.typography.bodySmall
    LabeledField("Default value") {
        when (val valueType = property.valueType) {
            is ValueType.TypeRef -> {
                val typeName = registry.type(valueType.typeId)?.name.orEmpty()
                val interactionSource = remember { MutableInteractionSource() }
                val hovered by interactionSource.collectIsHoveredAsState()
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Comes from the type ", style = noteStyle, color = colorScheme.onSurfaceVariant)
                    Text(
                        typeName,
                        style = noteStyle.copy(textDecoration = if (hovered) TextDecoration.Underline else null),
                        color = colorScheme.primary,
                        modifier = Modifier
                            .hoverable(interactionSource)
                            .focusRing(interactionSource, RoundedCornerShape(4.dp))
                            .clickable(interactionSource, indication = null, role = Role.Button) { onOpenType(valueType.typeId) },
                    )
                    Text(".", style = noteStyle, color = colorScheme.onSurfaceVariant)
                }
            }
            is ValueType.ListOf, ValueType.Group -> Text(TypeTexts.STARTS_EMPTY, style = noteStyle, color = colorScheme.onSurfaceVariant)
            else -> {
                ValueField(
                    valueType = valueType,
                    value = property.defaultValue,
                    onValue = { state.setDefault(property, it) },
                    onInvalid = { state.editing.message(it) },
                    modifier = Modifier.testTag(TypesTestTags.defaultField(property.name)),
                )
                Text(TypeTexts.DEFAULT_NOTE, style = noteStyle, color = colorScheme.onSurfaceVariant)
            }
        }
    }
}

/**
 * A value of a scalar kind, edited in a filled field: text and numbers typed (empty = none), dates from the docked
 * date picker, checkboxes and selects from a menu; "None (missing)" when there is none. Also the "Set a value" field
 * of the add dialog.
 */
@Composable
internal fun ValueField(
    valueType: ValueType,
    value: PropertyValue?,
    onValue: (PropertyValue?) -> Unit,
    onInvalid: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = TypeTexts.NONE_MISSING,
    commitOnEveryChange: Boolean = false,
    isError: Boolean = false,
) {
    when (valueType) {
        ValueType.Text, ValueType.Number -> {
            val shown = when (value) {
                is PropertyValue.Text -> value.text
                is PropertyValue.Number -> value.number
                else -> ""
            }
            val field = rememberTextFieldState(shown)
            LaunchedEffect(shown) { if (field.text.toString() != shown && !commitOnEveryChange) field.setTextAndPlaceCursorAtEnd(shown) }
            fun parsed(): PropertyValue? {
                val text = field.text.toString().trim()
                if (text.isEmpty()) return null
                return if (valueType == ValueType.Number) normalizeNumber(text)?.let(PropertyValue::Number) else PropertyValue.Text(text)
            }
            if (commitOnEveryChange) {
                LaunchedEffect(field) {
                    androidx.compose.runtime.snapshotFlow { field.text.toString() }.collect { onValue(parsed()) }
                }
            }
            FilledTextField(
                fieldState = field,
                placeholder = placeholder,
                onCommit = {
                    if (commitOnEveryChange) return@FilledTextField
                    val text = field.text.toString().trim()
                    val next = parsed()
                    if (text.isNotEmpty() && next == null) {
                        onInvalid("“$text” isn’t a number.")
                        field.setTextAndPlaceCursorAtEnd(shown)
                    } else {
                        onValue(next)
                    }
                },
                modifier = modifier,
                isError = isError,
            )
        }
        ValueType.Date, ValueType.DateTime -> {
            var open by remember { mutableStateOf(false) }
            val selected = when (value) {
                is PropertyValue.Date -> CalendarDate.parse(value.date)
                is PropertyValue.DateTime -> CalendarDate.parse(value.dateTime)
                else -> null
            }
            Box(modifier) {
                MenuField(text = value?.let { valueText(it, valueType) }, placeholder = placeholder, open = open, onClick = { open = true }, trailing = PropertySymbols.CalendarToday)
                if (open) {
                    DockedDatePicker(
                        selected = selected,
                        allowsEmpty = true,
                        onPick = { date ->
                            open = false
                            onValue(
                                when {
                                    date == null -> null
                                    valueType == ValueType.DateTime -> {
                                        val time = (value as? PropertyValue.DateTime)?.dateTime?.substringAfter('T', "")?.takeIf { it.isNotEmpty() } ?: "09:00:00Z"
                                        PropertyValue.DateTime("${date.iso}T$time")
                                    }
                                    else -> PropertyValue.Date(date.iso)
                                },
                            )
                        },
                        onDismiss = { open = false },
                        today = remember { localToday() },
                    )
                }
            }
        }
        ValueType.Checkbox -> {
            var open by remember { mutableStateOf(false) }
            Box(modifier) {
                MenuField(text = value?.let { valueText(it, valueType) }, placeholder = placeholder, open = open, onClick = { open = true })
                HikiMenu(expanded = open, onDismissRequest = { open = false }) {
                    group {
                        item(TypeTexts.NONE_MISSING, onClick = { open = false; onValue(null) }, selected = value == null)
                        item("Unchecked", onClick = { open = false; onValue(PropertyValue.Checkbox(false)) }, selected = value == PropertyValue.Checkbox(false))
                        item("Checked", onClick = { open = false; onValue(PropertyValue.Checkbox(true)) }, selected = value == PropertyValue.Checkbox(true))
                    }
                }
            }
        }
        is ValueType.Select -> {
            var open by remember { mutableStateOf(false) }
            Box(modifier) {
                MenuField(text = value?.let { valueText(it, valueType) }, placeholder = placeholder, open = open, onClick = { open = true })
                HikiMenu(expanded = open, onDismissRequest = { open = false }, leadingSlotWidth = io.hiki.app.select.SelectMetrics.MenuLeadingWidth) {
                    group {
                        item(TypeTexts.NONE_MISSING, onClick = { open = false; onValue(null) }, selected = value == null)
                        for (choice in valueType.choices) {
                            // ui-select.md "Select menus": dot + label + trailing icon.
                            item(
                                choice.label,
                                leadingIcon = { io.hiki.app.select.ChoiceMenuLeading(choice) }, trailingContent = io.hiki.app.select.choiceMenuTrailing(choice),
                                onClick = { open = false; onValue(PropertyValue.Select(choice.id)) },
                                selected = value == PropertyValue.Select(choice.id),
                            )
                        }
                    }
                }
            }
        }
        else -> Unit
    }
}

/** A filled field that opens a menu or picker: the value (or [placeholder]) and a trailing icon. */
@Composable
private fun MenuField(text: String?, placeholder: String, open: Boolean, onClick: () -> Unit, trailing: androidx.compose.ui.graphics.vector.ImageVector = PropertySymbols.ArrowDropDown) {
    val colorScheme = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val keyboardFocused = io.hiki.app.ui.focusVisible(interactionSource)
    Row(
        Modifier
            .fillMaxWidth()
            .height(TypeMetrics.FieldHeight)
            .compactFilledField(active = open || keyboardFocused, hovered = hovered)
            .hoverable(interactionSource)
            .clickable(interactionSource, indication = null, role = Role.DropdownList, onClick = onClick)
            .padding(start = TypeMetrics.FieldPadding, end = TypeMetrics.FieldPadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text ?: placeholder,
            style = MaterialTheme.typography.bodyMedium,
            color = if (text == null) colorScheme.onSurfaceVariant else colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Icon(trailing, null, tint = colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
    }
}

// endregion
