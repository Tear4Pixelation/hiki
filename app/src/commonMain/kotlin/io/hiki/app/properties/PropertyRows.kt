package io.hiki.app.properties

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.selectAll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInParent
import androidx.compose.ui.layout.onGloballyPositioned
import io.hiki.app.ui.menu.consumeSecondaryPresses
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.PropertySymbols
import io.hiki.app.ui.menu.HikiMenu
import io.hiki.core.model.ValueType

// region Collapsed preview

/**
 * The collapsed preview (spec "Preview properties"): a two-column grid, the type's name then its items, 16 dp between
 * the columns, 4 dp between lines, 8 dp above and below (they shrink with it). One line per type, ellipsized; on narrow
 * windows ([wraps]) the values wrap.
 */
@Composable
internal fun PreviewGrid(lines: List<PreviewLine>, wraps: Boolean, modifier: Modifier = Modifier) {
    val colorScheme = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodyMedium
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val dotWidth = remember(style, measurer) { measurer.measure(AnnotatedString("·"), style).size.width }
    val dotSlot = with(density) { (PropertiesMetrics.PreviewDotMargin * 2).toPx() + dotWidth }
    val inlineContent = mapOf(
        DOT_ID to InlineTextContent(
            Placeholder(
                width = with(density) { dotSlot.toSp() },
                height = style.lineHeight,
                placeholderVerticalAlign = PlaceholderVerticalAlign.TextCenter,
            ),
        ) {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { Text("·", style = style, color = colorScheme.outline) }
        },
        // A computed value's `fx` marker ("grade fx 2.3", ui-properties.md "Computed properties on pages").
        FX_ID to InlineTextContent(
            Placeholder(
                width = with(density) { fxMarkerWidth(measurer).toSp() },
                height = style.lineHeight,
                placeholderVerticalAlign = PlaceholderVerticalAlign.TextCenter,
            ),
        ) {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { FxMarker() }
        },
    )
    Layout(
        modifier = modifier.padding(
            start = PropertiesMetrics.PreviewPaddingStart,
            top = PropertiesMetrics.PreviewPaddingVertical,
            bottom = PropertiesMetrics.PreviewPaddingVertical,
        ),
        content = {
            for (line in lines) {
                Text(line.label, style = MaterialTheme.typography.labelLarge, color = colorScheme.onSurfaceVariant, maxLines = 1)
                Text(
                    previewText(line.items, colorScheme),
                    style = style,
                    color = colorScheme.onSurface,
                    inlineContent = inlineContent,
                    maxLines = if (wraps) Int.MAX_VALUE else 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
    ) { measurables, constraints ->
        val columnGap = PropertiesMetrics.PreviewColumnGap.roundToPx()
        val rowGap = PropertiesMetrics.PreviewRowGap.roundToPx()
        val labels = measurables.filterIndexed { index, _ -> index % 2 == 0 }.map { it.measure(Constraints()) }
        val labelWidth = labels.maxOfOrNull { it.width } ?: 0
        val valueWidth = (constraints.maxWidth - labelWidth - columnGap).coerceAtLeast(0)
        val values = measurables.filterIndexed { index, _ -> index % 2 == 1 }.map { it.measure(Constraints(maxWidth = valueWidth)) }
        val lineHeights = labels.indices.map { maxOf(labels[it].height, values[it].height) }
        val height = lineHeights.sum() + rowGap * (lineHeights.size - 1).coerceAtLeast(0)
        layout(constraints.maxWidth, height) {
            var top = 0
            for (index in labels.indices) {
                labels[index].place(0, top)
                values[index].place(labelWidth + columnGap, top)
                top += lineHeights[index] + rowGap
            }
        }
    }
}

private const val DOT_ID = "dot"

private const val FX_ID = "fx"

private fun previewText(items: List<PreviewItem>, colorScheme: androidx.compose.material3.ColorScheme): AnnotatedString = buildAnnotatedString {
    items.forEachIndexed { index, item ->
        if (index > 0) appendInlineContent(DOT_ID, "·")
        when (item) {
            is PreviewItem.Value -> {
                withStyle(SpanStyle(color = colorScheme.onSurfaceVariant)) { append(item.name) }
                append(" ")
                append(item.text)
            }
            is PreviewItem.Checkbox -> append(item.text)
            is PreviewItem.Missing -> {
                withStyle(SpanStyle(color = colorScheme.onSurfaceVariant)) { append(item.name) }
                append(" ")
                withStyle(SpanStyle(color = colorScheme.error)) { append("missing") }
            }
            is PreviewItem.Empty -> {
                withStyle(SpanStyle(color = colorScheme.onSurfaceVariant)) { append(item.name) }
                append(" ")
                withStyle(SpanStyle(color = colorScheme.outline)) { append("empty") }
            }
            is PreviewItem.Computed -> {
                withStyle(SpanStyle(color = colorScheme.onSurfaceVariant)) { append(item.name) }
                append(" ")
                appendInlineContent(FX_ID, "fx")
                append(" ")
                if (item.error) withStyle(SpanStyle(color = colorScheme.error)) { append(item.text) } else append(item.text)
            }
        }
    }
}

// endregion

// region Expanded body

/** Everything below the header segment: one segment per type, then own properties (always last). */
@Composable
internal fun PropertiesBody(state: PagePropertiesState, view: PropertiesView, context: PropertiesUiContext) {
    // Entry order from the top (spec "Motion"): each segment's header and rows, then "Add property".
    val headIndices = ArrayList<Int>()
    var nextIndex = 0
    for (section in view.types) {
        headIndices += nextIndex
        nextIndex += 1 + section.rows.size
    }
    val ownHeadIndex = nextIndex
    val footIndex = nextIndex + if (view.own.isEmpty()) 0 else 1 + view.own.size
    // Restricted viewers never add properties: no foot, and no own segment without own properties (the last type's
    // segment then ends the stack).
    val addsProperties = LocalPropertyCapabilities.current.editPageTypes
    val ownSegment = addsProperties || view.own.isNotEmpty()
    Column(
        Modifier.fillMaxWidth().padding(top = PropertiesMetrics.SegmentGap),
        verticalArrangement = Arrangement.spacedBy(PropertiesMetrics.SegmentGap),
    ) {
        view.types.forEachIndexed { segmentIndex, section ->
            Segment(isLast = !ownSegment && segmentIndex == view.types.lastIndex, modifier = Modifier.entryMotion(segmentEntryDelay(segmentIndex), scaleFrom = null)) {
                GroupHead(
                    title = section.name,
                    missingCount = section.missingCount,
                    isOwn = false,
                    typeSymbol = section.icon,
                    modifier = Modifier.entryMotion(rowEntryDelay(headIndices[segmentIndex]), PropertiesMetrics.RowStartScale),
                )
                SegmentedRows(state, section.rows, context, firstEntryIndex = headIndices[segmentIndex] + 1)
            }
        }
        if (ownSegment) Segment(isLast = true, modifier = Modifier.entryMotion(segmentEntryDelay(view.types.size), scaleFrom = null)) {
            if (view.own.isNotEmpty()) {
                GroupHead(
                    title = "Own properties",
                    missingCount = 0,
                    isOwn = true,
                    modifier = Modifier.entryMotion(rowEntryDelay(ownHeadIndex), PropertiesMetrics.RowStartScale),
                )
                SegmentedRows(state, view.own, context, firstEntryIndex = ownHeadIndex + 1)
            }
            if (addsProperties) {
                AddPropertyFoot(
                    state,
                    view,
                    modifier = Modifier.entryMotion(rowEntryDelay(footIndex), PropertiesMetrics.RowStartScale),
                )
            }
        }
    }
}

/** One segment of the stack: `surfaceContainer`, 4 dp corners (24 dp at the bottom of the last), 8 dp padding. */
@Composable
private fun Segment(isLast: Boolean, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val bottom = if (isLast) PropertiesMetrics.OuterCorner else PropertiesMetrics.InnerCorner
    Column(
        modifier
            .fillMaxWidth()
            .background(
                MaterialTheme.colorScheme.surfaceContainer,
                RoundedCornerShape(
                    topStart = PropertiesMetrics.InnerCorner,
                    topEnd = PropertiesMetrics.InnerCorner,
                    bottomEnd = bottom,
                    bottomStart = bottom,
                ),
            )
            .padding(PropertiesMetrics.SegmentPadding),
    ) { content() }
}

/** A segment's header: 32 dp, the type's 16 dp icon + name in Label Medium, `⚠ N missing` in `error`. */
@Composable
private fun GroupHead(title: String, missingCount: Int, isOwn: Boolean, modifier: Modifier = Modifier, typeSymbol: String? = null) {
    val colorScheme = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.labelMedium
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = PropertiesMetrics.GroupHeadHeight)
            .padding(start = PropertiesMetrics.GroupHeadPaddingStart, end = PropertiesMetrics.GroupHeadPaddingEnd),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(PropertiesMetrics.GroupHeadGap),
    ) {
        Icon(
            if (isOwn) PropertySymbols.EditNote else typeIcon(typeSymbol),
            contentDescription = null,
            tint = colorScheme.onSurfaceVariant,
            modifier = Modifier.size(PropertiesMetrics.GroupHeadIcon),
        )
        Text(title, style = style, color = colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (missingCount > 0) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(PropertiesMetrics.GroupHeadWarningGap)) {
                Icon(PropertySymbols.Warning, null, tint = colorScheme.error, modifier = Modifier.size(PropertiesMetrics.GroupHeadIcon))
                Text("$missingCount missing", style = style, color = colorScheme.error, maxLines = 1)
            }
        }
    }
}

/** Rows as a segmented list: each its own `surfaceContainerHigh` surface, 2 dp gaps, 16 dp outer / 4 dp inner corners. */
@Composable
private fun SegmentedRows(state: PagePropertiesState, rows: List<PropertyRow>, context: PropertiesUiContext, firstEntryIndex: Int) {
    if (rows.isEmpty()) return
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(PropertiesMetrics.RowGap)) {
        rows.forEachIndexed { index, row ->
            val top = if (index == 0) PropertiesMetrics.RowOuterCorner else PropertiesMetrics.RowInnerCorner
            val bottom = if (index == rows.lastIndex) PropertiesMetrics.RowOuterCorner else PropertiesMetrics.RowInnerCorner
            val shape = RoundedCornerShape(topStart = top, topEnd = top, bottomEnd = bottom, bottomStart = bottom)
            Column(
                Modifier
                    .entryMotion(rowEntryDelay(firstEntryIndex + index), PropertiesMetrics.RowStartScale)
                    .fillMaxWidth()
                    .clip(shape)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh),
            ) {
                RowLine(state, row, context, shape, PropertiesMetrics.RowMinHeight)
                OpenChildren(state, row, context)
            }
        }
    }
}

/**
 * An opened instance or group expands inside its row's surface, children indented 20 dp per level; "Add subproperty"
 * opens the add row after them, at the children's indentation (user decision: a subproperty needs a type too).
 */
@Composable
private fun OpenChildren(state: PagePropertiesState, row: PropertyRow, context: PropertiesUiContext) {
    if (!row.canOpen || state.openPaths[row.path] != true) return
    val draft = state.addDraft?.takeIf { it.parent == row.path }
    if (row.children.isEmpty() && draft == null) return
    Column(Modifier.fillMaxWidth().padding(bottom = PropertiesMetrics.ChildrenPaddingBottom).testTag(PropertiesTestTags.children(row.name))) {
        for (child in row.children) {
            RowLine(state, child, context, RoundedCornerShape(PropertiesMetrics.NestedRowCorner), PropertiesMetrics.NestedRowMinHeight)
            OpenChildren(state, child, context)
        }
        if (draft != null) {
            AddRow(
                state,
                draft,
                state.view?.typeChoices.orEmpty(),
                // Where a child's icon starts: the row's padding, one more indent step and the chevron slot.
                startPadding = PropertiesMetrics.RowPaddingStart + PropertiesMetrics.IndentStep * (row.depth + 1) +
                    PropertiesMetrics.LabelChevronSlot + PropertiesMetrics.LabelChevronToIcon,
                endPadding = PropertiesMetrics.RowPaddingEnd,
            )
        }
    }
}

/**
 * One row: label column, value, and the ⋮ menu (visible on hover/focus, always on touch). A right-click on the row
 * opens the same menu, except inside a value that is being edited (its text field keeps its own menu).
 */
@Composable
private fun RowLine(state: PagePropertiesState, row: PropertyRow, context: PropertiesUiContext, shape: Shape, minHeight: androidx.compose.ui.unit.Dp) {
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    var focusWithin by remember { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }
    var valueBounds by remember { mutableStateOf(Rect.Zero) }
    var valueFocused by remember { mutableStateOf(false) }
    // A restricted viewer without Can edit properties (ui-properties.md "Restricted viewers"): read-only, no ⋮.
    val capabilities = LocalPropertyCapabilities.current
    val readOnly = !capabilities.editPropertyValues
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = minHeight)
            .hoverLayer(interactionSource, shape, alpha = PropertiesMetrics.RowHoverAlpha)
            .onFocusChanged { focusWithin = it.hasFocus }
            .padding(start = PropertiesMetrics.RowPaddingStart, end = PropertiesMetrics.RowPaddingEnd)
            // After the padding, so positions are in the same coordinates as the value's bounds in this row.
            .pointerInput(Unit) {
                consumeSecondaryPresses(accepts = { position -> !readOnly && !(valueFocused && valueBounds.contains(position)) }) { menuOpen = true }
            }
            .testTag(PropertiesTestTags.row(row.name)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RowLabel(state, row, context)
        Spacer(Modifier.width(PropertiesMetrics.RowInnerGap))
        Box(
            Modifier
                .weight(1f)
                .onGloballyPositioned { valueBounds = it.boundsInParent() }
                .onFocusChanged { valueFocused = it.hasFocus }
                .padding(vertical = PropertiesMetrics.ValuePaddingVertical)
                .testTag(PropertiesTestTags.value(row.name)),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (readOnly && row.valueType != io.hiki.core.model.ValueType.Computed) {
                ReadOnlyValue(state, row, lock = capabilities.pageEditable)
            } else {
                PropertyValueView(state, row)
            }
        }
        Spacer(Modifier.width(PropertiesMetrics.RowInnerGap))
        if (readOnly) {
            // The ⋮'s place stays, so values line up with an editor's.
            Spacer(Modifier.width(PropertiesMetrics.MoreButton))
            return@Row
        }
        Box {
            val visible = hovered || focusWithin || menuOpen || context.touchMode
            SmallIconButton(
                icon = PropertySymbols.MoreVert,
                contentDescription = "More",
                onClick = { menuOpen = true },
                size = PropertiesMetrics.MoreButton,
                iconSize = PropertiesMetrics.MoreIcon,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.alpha(if (visible) 1f else 0f).testTag(PropertiesTestTags.more(row.name)),
            )
            RowMenu(state, row, menuOpen, onDismiss = { menuOpen = false })
        }
    }
}

/** The label column: chevron slot, the primitive's icon, the name (`primary` for preview properties). */
@Composable
private fun RowLabel(state: PagePropertiesState, row: PropertyRow, context: PropertiesUiContext) {
    val colorScheme = MaterialTheme.colorScheme
    Row(
        Modifier.width(context.labelWidth).padding(start = PropertiesMetrics.IndentStep * row.depth),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (row.canOpen) {
            val open = state.openPaths[row.path] == true
            val rotation by animateFloatAsState(
                if (open) 90f else 0f,
                if (LocalReducedMotion.current) snap() else MaterialTheme.motionScheme.fastSpatialSpec(),
            )
            val interactionSource = remember { MutableInteractionSource() }
            Box(
                Modifier
                    .size(PropertiesMetrics.LabelChevronSlot)
                    .hoverLayer(interactionSource, CircleShape)
                    .focusRing(interactionSource, CircleShape)
                    .clickable(interactionSource, indication = null, role = Role.Button, onClickLabel = if (open) "Close" else "Open") {
                        state.toggleOpen(row.path)
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    PropertySymbols.ChevronRight,
                    contentDescription = null,
                    tint = colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(PropertiesMetrics.LabelChevronIcon).graphicsLayer { rotationZ = rotation },
                )
            }
        } else {
            Spacer(Modifier.width(PropertiesMetrics.LabelChevronSlot))
        }
        Spacer(Modifier.width(PropertiesMetrics.LabelChevronToIcon))
        Icon(row.icon.vector(), contentDescription = null, tint = colorScheme.onSurfaceVariant, modifier = Modifier.size(PropertiesMetrics.PrimitiveIcon))
        Spacer(Modifier.width(PropertiesMetrics.LabelGap))
        if (state.renamingPath == row.path) {
            RenameField(state, row, Modifier.weight(1f))
        } else {
            Text(
                row.name,
                style = MaterialTheme.typography.bodyMedium,
                color = if (row.isPreview) colorScheme.primary else colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Rename: the name becomes an inline field; Enter or blur commits, Esc cancels. */
@Composable
private fun RenameField(state: PagePropertiesState, row: PropertyRow, modifier: Modifier) {
    val colorScheme = MaterialTheme.colorScheme
    val fieldState = rememberTextFieldState(row.name)
    val focusRequester = remember { FocusRequester() }
    var hadFocus by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        withFrameNanos { }
        fieldState.edit { selectAll() }
        focusRequester.requestFocus()
    }
    BasicTextField(
        state = fieldState,
        textStyle = MaterialTheme.typography.bodyMedium.copy(color = colorScheme.onSurface),
        cursorBrush = SolidColor(colorScheme.primary),
        lineLimits = TextFieldLineLimits.SingleLine,
        modifier = modifier
            .focusRequester(focusRequester)
            .onFocusChanged { focus ->
                if (focus.isFocused) hadFocus = true else if (hadFocus && state.renamingPath == row.path) state.rename(row, fieldState.text.toString())
            }
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (event.key) {
                    Key.Enter, Key.NumPadEnter -> {
                        state.rename(row, fieldState.text.toString())
                        true
                    }
                    Key.Escape -> {
                        state.renamingPath = null
                        true
                    }
                    else -> false
                }
            },
        decorator = { innerTextField ->
            Box(
                Modifier
                    .background(colorScheme.surfaceContainerHighest, RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp))
                    .bottomIndicator(PropertiesMetrics.ValueFieldIndicator, colorScheme.primary)
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            ) { innerTextField() }
        },
    )
}

/** The row menu (spec "Row menu"), in the app's menu component. */
@Composable
private fun RowMenu(state: PagePropertiesState, row: PropertyRow, expanded: Boolean, onDismiss: () -> Unit) {
    var previewOpen by remember { mutableStateOf(false) }
    val type = row.definition?.let { definition -> state.snapshot?.registry?.type(definition.typeId) }
    val typeName = type?.name
    val typeSymbol = type?.icon
    val previewedByType = row.definition?.preview == true
    val isLeaf = !row.isContainer
    val openTypeProperty = LocalOpenTypeProperty.current
    HikiMenu(expanded = expanded, onDismissRequest = { previewOpen = false; onDismiss() }) {
        group {
            // Never on a group (typed or own): it is a container, not a value (VISION §3).
            if (row.offersSetToEmpty) {
                item("Set to empty", leadingIcon = { Icon(PropertySymbols.Block, null) }, onClick = {
                    onDismiss()
                    state.setEmpty(row)
                })
            }
            if (row.isOwn && row.valueType == ValueType.Group && row.row != null) {
                item("Add subproperty", leadingIcon = { Icon(PropertySymbols.Add, null) }, onClick = {
                    onDismiss()
                    state.addSubproperty(row)
                })
            }
            // Nested rows too: `page.setPreview` takes nested paths (docs/properties.md §1.8).
            submenu(
                text = "Preview",
                expanded = previewOpen,
                onExpandedChange = { previewOpen = it },
                leadingIcon = { Icon(PropertySymbols.Visibility, null) },
            ) {
                group {
                    if (!row.isOwn && typeName != null) {
                        item(
                            "All “$typeName” pages",
                            leadingIcon = { Icon(typeIcon(typeSymbol), null) },
                            selected = previewedByType,
                            onClick = {
                                onDismiss()
                                state.toggleTypePreview(row)
                            },
                        )
                    }
                    item(
                        "Only this page",
                        leadingIcon = { Icon(PropertySymbols.Description, null) },
                        selected = row.isPreview,
                        onClick = {
                            onDismiss()
                            state.togglePagePreview(row)
                        },
                    )
                }
            }
            if (!row.isOwn && typeName != null) {
                // The type editor, opened at this property (computed properties too: their formula is edited there).
                val definition = row.definition
                item(
                    "Edit type “$typeName”",
                    leadingIcon = { Icon(PropertySymbols.EditNote, null) },
                    enabled = openTypeProperty != null && definition != null,
                    onClick = {
                        onDismiss()
                        if (definition != null) openTypeProperty?.invoke(definition.typeId, definition.id)
                    },
                )
            }
            if (row.isOwn) {
                item("Rename", leadingIcon = { Icon(PropertySymbols.Edit, null) }, onClick = {
                    onDismiss()
                    state.renamingPath = row.path
                })
            }
        }
        if (row.isOwn) {
            group {
                item("Remove property", leadingIcon = { Icon(PropertySymbols.Delete, null) }, danger = true, onClick = {
                    onDismiss()
                    state.removeProperty(row)
                })
            }
        }
    }
}

// endregion
