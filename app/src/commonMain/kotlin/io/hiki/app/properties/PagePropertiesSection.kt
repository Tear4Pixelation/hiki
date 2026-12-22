package io.hiki.app.properties

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hiki.app.icons.PropertySymbols
import io.hiki.app.platform.primaryInputKind
import io.hiki.app.sidebar.InputKind
import io.hiki.app.ui.menu.HikiMenu
import io.hiki.app.ui.snackbar.LocalHikiSnackbars
import kotlinx.coroutines.launch

/** Test tags of the properties section. */
object PropertiesTestTags {
    const val SECTION = "properties-section"
    const val SET_EMPTY = "properties-set-empty"
    const val PROPERTIES_LINE = "properties-line"
    const val BADGE = "properties-badge"
    const val PREVIEW = "properties-preview"
    const val BODY = "properties-body"
    const val TAGS_LINE = "properties-tags"
    const val ADD_TYPE = "properties-add-type"
    const val ADD_PROPERTY = "properties-add-property"
    const val EMPTY_ACTIONS = "properties-empty-actions"
    /** The empty header's chips (overlaying its gap). */
    const val EMPTY_CHIPS = "properties-empty-chips"
    const val EMPTY_ADD_PROPERTY = "properties-empty-add-property"
    const val ADD_TAGS = "properties-add-tags"
    const val TAG_SEARCH = "properties-tag-search"
    const val TAG_VALUE = "properties-tag-value"
    const val CHIPS_AND_CONTAINER = "properties-chips-and-container"
    const val ADD_NAME = "properties-add-name"
    const val ADD_TYPE_FIELD = "properties-add-type-field"
    const val ADD_CONFIRM = "properties-add-confirm"
    const val ADD_CANCEL = "properties-add-cancel"
    const val TYPE_DROPDOWN = "properties-type-dropdown"
    const val TYPE_SEARCH = "properties-type-search"
    const val CHOICE_SEARCH = "properties-choice-search"
    const val CHOOSE_TYPE_DIALOG = "properties-choose-type"
    const val REMOVE_TYPE_DIALOG = "properties-remove-type"

    fun typeChip(name: String) = "properties-type-chip-$name"
    fun typeChipWarning(name: String) = "properties-type-chip-warning-$name"
    fun removeType(name: String) = "properties-remove-type-$name"
    fun row(name: String) = "properties-row-$name"
    fun children(name: String) = "properties-children-$name"
    fun value(name: String) = "properties-value-$name"
    fun more(name: String) = "properties-more-$name"

    /** A computed property's value button (opens the formula popover). */
    fun computed(name: String) = "properties-computed-$name"
}

/**
 * The page's properties under its title (hiki/docs/ui-properties.md): the tags line, the type chips and the segmented
 * container (header segment with the Properties line and the collapsed preview; one segment per type; own properties).
 * A page with no tags, types or properties takes only a small gap under the title, which its chips overlay while the
 * title is hovered or focused (spec "Empty header", decided 2026-11-17).
 * Starts right below the title (it draws the title's 2 dp bottom margin) and ends with the container's margin.
 */
@Composable
fun PagePropertiesSection(
    state: PagePropertiesState,
    modifier: Modifier = Modifier,
    /** Below the container (spec: 24 dp; the editor subtracts its blocks' own padding). */
    bottomSpacing: Dp = PropertiesMetrics.ContainerBottom,
    /** Hover of the area around the section (the title): hover-only actions show while it is hovered too. */
    areaHoverSource: MutableInteractionSource? = null,
    /** Whether the title has focus: the empty header's chips show while it has (on touch, the only way). */
    areaFocused: Boolean = false,
) {
    val view = state.view
    val snackbars = LocalHikiSnackbars.current
    val coroutineScope = rememberCoroutineScope()
    LaunchedEffect(state, snackbars) {
        state.messages.collect { message ->
            if (snackbars == null) return@collect
            // Each in its own coroutine: a newer message replaces the one on screen instead of waiting for it.
            coroutineScope.launch {
                val acted = snackbars.show(message.text, message.action?.label)
                when (val action = message.action) {
                    is PropertiesMessageAction.Undo -> if (acted) snackbars.runHistoryStep { state.undo(action) }
                    is PropertiesMessageAction.KeepSeparate -> if (acted) state.keepSeparate(action)
                    null -> Unit
                }
            }
        }
    }
    var touchMode by remember { mutableStateOf(primaryInputKind() == InputKind.Touch) }
    val hoverSource = remember { MutableInteractionSource() }
    val sectionHovered by hoverSource.collectIsHoveredAsState()
    val areaHovered = areaHoverSource?.collectIsHoveredAsState()?.value ?: false
    val density = LocalDensity.current
    val narrow = with(density) { LocalWindowInfo.current.containerSize.width.toDp() } < PropertiesMetrics.NarrowWindow
    val context = PropertiesUiContext(touchMode = touchMode, narrow = narrow)
    Column(
        modifier
            .fillMaxWidth()
            .testTag(PropertiesTestTags.SECTION)
            .hoverable(hoverSource)
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val change = event.changes.firstOrNull() ?: continue
                        touchMode = change.type == PointerType.Touch
                    }
                }
            },
    ) {
        Spacer(Modifier.height(PropertiesMetrics.TitleBottom))
        if (view == null) {
            // Loading takes a few milliseconds; most pages have no properties, so it holds the empty header's gap.
            Spacer(Modifier.height(PropertiesMetrics.EmptyHeaderGap))
            return@Column
        }
        // Hover-only actions ("# Add tags", the empty page's row): while the pointer is over the title or the section,
        // always on touch.
        val revealed = sectionHovered || areaHovered || touchMode
        // Restricted viewers (ui-properties.md "Restricted viewers"): what their share allows.
        val capabilities = LocalPropertyCapabilities.current
        // No tags: the line takes no space at all; "# Add tags" opens the field here (user decision).
        if (view.tags.isNotEmpty() || state.editingTags) {
            TagsRow(state, view.tags, capabilities)
            Spacer(Modifier.height(PropertiesMetrics.TagsToChips))
        }
        // Without Can view properties the values never reach this client (pageValues purged): the page says so from
        // the capability, even when nothing else (tags, types) is left to show.
        val bare = view.isBare && capabilities.viewPropertyValues
        val reducedMotion = LocalReducedMotion.current
        val sizeSpec = MaterialTheme.motionScheme.defaultSpatialSpec<IntSize>()
        val fadeSpec = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
        val enter = if (reducedMotion) EnterTransition.None else fadeIn(fadeSpec) + expandVertically(sizeSpec, expandFrom = Alignment.Top)
        val exit = if (reducedMotion) ExitTransition.None else fadeOut(fadeSpec) + shrinkVertically(sizeSpec, shrinkTowards = Alignment.Top)
        // The empty header and the full layout replace each other in one motion (height and fade), never a snap.
        AnimatedVisibility(visible = bare, enter = enter, exit = exit) {
            // Not on touch by itself: there the chips show while the title is focused (no hover).
            val hovered = (sectionHovered || areaHovered) && !touchMode
            if (capabilities.editPageTypes) {
                EmptyHeader(state, view, revealed = hovered || areaFocused, bottomSpacing = bottomSpacing)
            } else {
                // Nothing to start for someone outside the workspace: only the gap.
                Spacer(Modifier.fillMaxWidth().height(PropertiesMetrics.EmptyHeaderGap))
            }
        }
        AnimatedVisibility(visible = !bare, enter = enter, exit = exit) {
            Column(Modifier.fillMaxWidth().testTag(PropertiesTestTags.CHIPS_AND_CONTAINER)) {
                TypeChipsRow(state, view, offerTags = view.tags.isEmpty() && !state.editingTags && capabilities.editPropertyValues, revealed = revealed, editTypes = capabilities.editPageTypes)
                Spacer(Modifier.height(PropertiesMetrics.ChipsToContainer))
                if (capabilities.viewPropertyValues) SegmentedContainer(state, view, context) else PropertiesHiddenLine()
                Spacer(Modifier.height(bottomSpacing))
            }
        }
    }
    state.removeTypeRequest?.let { request ->
        RemoveTypeDialog(request, onConfirm = state::confirmRemoveType, onDismiss = state::dismissRemoveType)
    }
}

/** What depends on the device and window (spec "Narrow windows and touch"). */
internal data class PropertiesUiContext(val touchMode: Boolean, val narrow: Boolean) {
    val labelWidth get() = if (narrow) PropertiesMetrics.NarrowLabelWidth else PropertiesMetrics.LabelWidth
}

// region Tags line

/** The tags line, or its field while editing; only composed while the page has tags or they are being edited. */
@Composable
private fun TagsRow(state: PagePropertiesState, tags: List<String>, capabilities: PropertyCapabilities) {
    Box(Modifier.fillMaxWidth().heightIn(min = PropertiesMetrics.TagsRowHeight), contentAlignment = Alignment.CenterStart) {
        when {
            !capabilities.editPropertyValues -> ReadOnlyWithLock(capabilities.pageEditable, RestrictedPropertiesTags.TAGS_LOCK) { TagsLine(state, tags, editable = false) }
            state.editingTags -> TagsField(state, tags)
            else -> TagsLine(state, tags)
        }
    }
}

/** The tags; [editable] false (a restricted viewer without Can edit properties): no hover layer, no click. */
@Composable
private fun TagsLine(state: PagePropertiesState, tags: List<String>, editable: Boolean = true) {
    val colorScheme = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(PropertiesMetrics.TagsLineCorner)
    FlowRow(
        modifier = Modifier
            .overhang(start = PropertiesMetrics.TagsLinePaddingHorizontal)
            .testTag(PropertiesTestTags.TAGS_LINE)
            .then(
                if (editable) {
                    Modifier
                        .hoverLayer(interactionSource, shape, alpha = PropertiesMetrics.TagsHoverAlpha)
                        .focusRing(interactionSource, shape)
                        .clickable(interactionSource, indication = null, role = Role.Button, onClickLabel = "Edit tags") { state.editingTags = true }
                } else {
                    Modifier
                },
            )
            .padding(horizontal = PropertiesMetrics.TagsLinePaddingHorizontal, vertical = PropertiesMetrics.TagsLinePaddingVertical),
        horizontalArrangement = Arrangement.spacedBy(PropertiesMetrics.TagGap),
    ) {
        val style = MaterialTheme.typography.bodyMedium
        for (tag in tags) {
            val tagInteraction = remember { MutableInteractionSource() }
            val hovered by tagInteraction.collectIsHoveredAsState()
            Text(
                "#$tag",
                style = style,
                color = if (hovered && editable) colorScheme.onSurface else colorScheme.onSurfaceVariant,
                textDecoration = if (hovered && editable) TextDecoration.Underline else null,
                // Clicking a tag is reserved for tag pages (later); it edits the line for now.
                modifier = Modifier.hoverable(tagInteraction),
            )
        }
    }
}

@Composable
private fun TagsField(state: PagePropertiesState, tags: List<String>) {
    val colorScheme = MaterialTheme.colorScheme
    val fieldState = rememberTextFieldState(tags.joinToString(" ") { "#$it" })
    val focusRequester = remember { FocusRequester() }
    var hadFocus by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        withFrameNanos { }
        focusRequester.requestFocus()
    }
    BasicTextField(
        state = fieldState,
        textStyle = MaterialTheme.typography.bodyMedium.copy(color = colorScheme.onSurface),
        cursorBrush = SolidColor(colorScheme.primary),
        lineLimits = TextFieldLineLimits.SingleLine,
        modifier = Modifier
            .overhang(start = PropertiesMetrics.TagsLinePaddingHorizontal)
            .widthIn(max = PropertiesMetrics.TagsFieldMaxWidth)
            .fillMaxWidth()
            .focusRequester(focusRequester)
            .onFocusChanged { focus ->
                if (focus.isFocused) hadFocus = true else if (hadFocus && state.editingTags) state.commitTags(fieldState.text.toString())
            }
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (event.key) {
                    Key.Enter, Key.NumPadEnter -> {
                        state.commitTags(fieldState.text.toString())
                        true
                    }
                    Key.Escape -> {
                        state.editingTags = false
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
                    .padding(horizontal = PropertiesMetrics.TagsLinePaddingHorizontal, vertical = PropertiesMetrics.TagsLinePaddingVertical),
            ) {
                if (fieldState.text.isEmpty()) Text("#tag #another", style = MaterialTheme.typography.bodyMedium, color = colorScheme.outline)
                innerTextField()
            }
        },
    )
}

// endregion

// region Type chips

/**
 * The type chips, "+ Add type" and, while the page has no tags ([offerTags]), "# Add tags" (proposed): low emphasis,
 * shown while [revealed] or focused, always taking its place so nothing moves when it appears.
 */
@Composable
private fun TypeChipsRow(state: PagePropertiesState, view: PropertiesView, offerTags: Boolean, revealed: Boolean, editTypes: Boolean = true) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(PropertiesMetrics.ChipGap),
        verticalArrangement = Arrangement.spacedBy(PropertiesMetrics.ChipGap),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        // Restricted viewers never add or remove types (no ✕, no "Add type").
        for (chip in view.chips) TypeChipView(chip, onRemove = if (editTypes) ({ state.requestRemoveType(chip.typeId) }) else null)
        if (editTypes) AddTypeChip(view.addableTypes, onAdd = state::addType)
        if (offerTags) {
            val interactionSource = remember { MutableInteractionSource() }
            val focused by interactionSource.collectIsFocusedAsState()
            ActionChip(
                icon = PropertySymbols.Tag,
                label = "Add tags",
                outlined = false,
                interactionSource = interactionSource,
                onClick = { state.editingTags = true },
                modifier = Modifier.revealAlpha(revealed || focused).testTag(PropertiesTestTags.ADD_TAGS),
            )
        }
    }
}

/** Fades hover-only content in and out in place (fast effects); it keeps its size, so nothing moves. */
@Composable
private fun Modifier.revealAlpha(visible: Boolean): Modifier {
    val alpha by animateFloatAsState(
        if (visible) 1f else 0f,
        if (LocalReducedMotion.current) snap() else MaterialTheme.motionScheme.fastEffectsSpec(),
    )
    return graphicsLayer { this.alpha = alpha }
}

/**
 * The header of a page with no tags, no types and no properties (spec "Empty header", decided 2026-11-17): only a gap
 * of the chips' height under the title (no row, no container), which the three ways to start ("+ Add type",
 * "+ Add property", "# Add tags", outlined assist chips) overlay while [revealed] (the title hovered on desktop, or
 * focused), while focus is inside them or the type menu is open. The gap never changes, so nothing moves when they
 * appear; they stay on one line (scrolling sideways in a narrow window). While hidden they can't be clicked or focused,
 * so a tap on the gap does nothing. "+ Add property" turns the gap into the add row; the container replaces it all once
 * anything exists.
 */
@Composable
private fun EmptyHeader(state: PagePropertiesState, view: PropertiesView, revealed: Boolean, bottomSpacing: Dp) {
    val draft = state.addDraft?.takeIf { it.parent.isRoot }
    if (draft != null) {
        Column(Modifier.fillMaxWidth().testTag(PropertiesTestTags.EMPTY_ACTIONS)) {
            Spacer(Modifier.height(PropertiesMetrics.EmptyActionsTop))
            AddRow(state, draft, view.typeChoices, startPadding = 0.dp, endPadding = 0.dp)
            Spacer(Modifier.height(bottomSpacing))
        }
        return
    }
    var focusWithin by remember { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }
    // A press that started on shown chips completes even if it moves focus away from the title meanwhile; one that
    // started while they were hidden never clicks.
    var pressOnShown by remember { mutableStateOf(false) }
    val shown = revealed || focusWithin || menuOpen
    val currentlyShown by rememberUpdatedState(shown)
    val enabled = shown || pressOnShown
    Box(Modifier.fillMaxWidth().height(PropertiesMetrics.EmptyHeaderGap).testTag(PropertiesTestTags.EMPTY_ACTIONS)) {
        Row(
            modifier = Modifier
                .testTag(PropertiesTestTags.EMPTY_CHIPS)
                .pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            val pressed = event.changes.any { it.pressed }
                            val pressStarted = event.changes.any { it.pressed && !it.previousPressed }
                            pressOnShown = when {
                                !pressed -> false
                                pressStarted && !pressOnShown -> currentlyShown
                                else -> pressOnShown
                            }
                        }
                    }
                }
                .onFocusChanged { focusWithin = it.hasFocus }
                .revealMotion(shown)
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(PropertiesMetrics.ChipGap),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AddTypeChip(view.addableTypes, onAdd = state::addType, onMenuOpenChange = { menuOpen = it }, enabled = enabled)
            ActionChip(
                icon = PropertySymbols.Add,
                label = "Add property",
                onClick = { state.startAdding() },
                enabled = enabled,
                modifier = Modifier.testTag(PropertiesTestTags.EMPTY_ADD_PROPERTY),
            )
            ActionChip(
                icon = PropertySymbols.Tag,
                label = "Add tags",
                onClick = { state.editingTags = true },
                enabled = enabled,
                modifier = Modifier.testTag(PropertiesTestTags.ADD_TAGS),
            )
        }
    }
}

/**
 * The empty header's chips appearing and leaving in place: opacity with fast effects, scale from
 * [PropertiesMetrics.EmptyChipsStartScale] with fast spatial on the way in (fast effects out), from the start edge,
 * like the search entrance; instantly with reduced motion. Only drawing changes, never the layout.
 */
@Composable
private fun Modifier.revealMotion(visible: Boolean): Modifier {
    val reducedMotion = LocalReducedMotion.current
    val scheme = MaterialTheme.motionScheme
    val alpha by animateFloatAsState(if (visible) 1f else 0f, if (reducedMotion) snap() else scheme.fastEffectsSpec())
    val scale by animateFloatAsState(
        if (visible) 1f else PropertiesMetrics.EmptyChipsStartScale,
        when {
            reducedMotion -> snap()
            visible -> scheme.fastSpatialSpec()
            else -> scheme.fastEffectsSpec()
        },
    )
    return graphicsLayer {
        this.alpha = alpha
        scaleX = scale
        scaleY = scale
        transformOrigin = TransformOrigin(0f, 0.5f)
    }
}

/**
 * An assist chip of the properties' actions: 32 dp, 8 dp corners, an 18 dp icon. [outlined]: the outlined assist chip
 * of "+ Add type" (1 dp `outlineVariant`, icon in `primary`, label `onSurface`); otherwise lower emphasis, without the
 * outline and all in `onSurfaceVariant`.
 */
@Composable
private fun ActionChip(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    outlined: Boolean = true,
    hoverForced: Boolean = false,
    /** False while hidden (the empty header): neither clickable nor focusable. */
    enabled: Boolean = true,
    interactionSource: MutableInteractionSource = remember { MutableInteractionSource() },
) {
    val colorScheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(PropertiesMetrics.ChipCorner)
    Row(
        modifier = modifier
            .height(PropertiesMetrics.ChipHeight)
            .then(if (outlined) Modifier.border(PropertiesMetrics.AddChipBorder, colorScheme.outlineVariant, shape) else Modifier)
            .hoverLayer(interactionSource, shape, forced = hoverForced)
            .focusRing(interactionSource, shape)
            .clickable(interactionSource, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(start = PropertiesMetrics.AddChipPaddingStart, end = PropertiesMetrics.AddChipPaddingEnd),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = if (outlined) colorScheme.primary else colorScheme.onSurfaceVariant, modifier = Modifier.size(PropertiesMetrics.ChipIcon))
        Spacer(Modifier.width(PropertiesMetrics.ChipInnerGap))
        Text(label, style = MaterialTheme.typography.labelLarge, color = if (outlined) colorScheme.onSurface else colorScheme.onSurfaceVariant, maxLines = 1)
    }
}

/**
 * Opens a type's screen (hiki/docs/ui-types.md "A page's type chips": a click on a type chip's body); provided by the
 * shell, null where there is no type editor (previews, tests of the page alone).
 */
val LocalOpenType = staticCompositionLocalOf<((io.hiki.core.model.TypeId) -> Unit)?> { null }

@Composable
private fun TypeChipView(chip: TypeChip, onRemove: (() -> Unit)?) {
    val colorScheme = MaterialTheme.colorScheme
    val openType = LocalOpenType.current
    val shape = RoundedCornerShape(PropertiesMetrics.ChipCorner)
    val interactionSource = remember { MutableInteractionSource() }
    Row(
        modifier = Modifier
            .height(PropertiesMetrics.ChipHeight)
            .background(colorScheme.secondaryContainer, shape)
            .then(
                if (openType == null) {
                    Modifier
                } else {
                    // The body opens the type; the ✕ (its own button) still removes it from the page.
                    Modifier
                        .hoverLayer(interactionSource, shape, colorScheme.onSecondaryContainer)
                        .focusRing(interactionSource, shape)
                        .clickable(interactionSource, indication = null, role = Role.Button, onClickLabel = "Open the type") { openType(chip.typeId) }
                },
            )
            .padding(start = PropertiesMetrics.TypeChipPaddingStart, end = PropertiesMetrics.TypeChipPaddingEnd)
            .testTag(PropertiesTestTags.typeChip(chip.name))
            .semantics { if (chip.isIncomplete) stateDescription = "${chip.name}: required properties missing" },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(typeIcon(chip.icon), null, tint = colorScheme.onSecondaryContainer, modifier = Modifier.size(PropertiesMetrics.ChipIcon))
        Spacer(Modifier.width(PropertiesMetrics.ChipInnerGap))
        Text(chip.name, style = MaterialTheme.typography.labelLarge, color = colorScheme.onSecondaryContainer, maxLines = 1)
        if (chip.isIncomplete) {
            Spacer(Modifier.width(PropertiesMetrics.ChipWarningGap))
            Icon(
                PropertySymbols.Warning,
                contentDescription = "Incomplete",
                tint = colorScheme.error,
                modifier = Modifier.size(PropertiesMetrics.ChipIcon).testTag(PropertiesTestTags.typeChipWarning(chip.name)),
            )
        }
        if (onRemove == null) {
            // Without the ✕ the chip ends like a plain chip: its start padding at the end too.
            Spacer(Modifier.width(PropertiesMetrics.TypeChipPaddingStart - PropertiesMetrics.TypeChipPaddingEnd))
            return@Row
        }
        Spacer(Modifier.width(PropertiesMetrics.ChipInnerGap))
        SmallIconButton(
            icon = PropertySymbols.Close,
            contentDescription = "Remove ${chip.name}",
            onClick = onRemove,
            size = PropertiesMetrics.ChipCloseTarget,
            iconSize = PropertiesMetrics.ChipIcon,
            tint = colorScheme.onSecondaryContainer,
            hoverColor = colorScheme.onSecondaryContainer,
            hoverAlpha = PropertiesMetrics.ChipCloseHoverAlpha,
            modifier = Modifier.testTag(PropertiesTestTags.removeType(chip.name)),
        )
    }
}

@Composable
private fun AddTypeChip(
    addable: List<AddableType>,
    onAdd: (io.hiki.core.model.TypeId) -> Unit,
    onMenuOpenChange: (Boolean) -> Unit = {},
    enabled: Boolean = true,
) {
    var menuOpen by remember { mutableStateOf(false) }
    LaunchedEffect(menuOpen) { onMenuOpenChange(menuOpen) }
    Box {
        ActionChip(
            icon = PropertySymbols.Add,
            label = "Add type",
            onClick = { menuOpen = true },
            hoverForced = menuOpen,
            enabled = enabled || menuOpen,
            modifier = Modifier.testTag(PropertiesTestTags.ADD_TYPE),
        )
        HikiMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            group {
                if (addable.isEmpty()) {
                    // Creating types belongs to the type editor (a separate mockup).
                    item("No other types", onClick = {}, enabled = false)
                }
                for (type in addable) {
                    item(
                        text = type.name,
                        supportingText = type.hint.ifEmpty { null },
                        leadingIcon = { Icon(typeIcon(type.icon), null) },
                        onClick = {
                            menuOpen = false
                            onAdd(type.typeId)
                        },
                    )
                }
            }
        }
    }
}

// endregion

// region Segmented container

@Composable
private fun SegmentedContainer(state: PagePropertiesState, view: PropertiesView, context: PropertiesUiContext) {
    val colorScheme = MaterialTheme.colorScheme
    val reducedMotion = LocalReducedMotion.current
    val motion = rememberExpandMotion(state.expanded)
    val bottomCorner by animateDpAsState(
        if (state.expanded) PropertiesMetrics.InnerCorner else PropertiesMetrics.OuterCorner,
        if (reducedMotion) snap() else MaterialTheme.motionScheme.fastSpatialSpec(),
    )
    Column(Modifier.fillMaxWidth()) {
        Column(
            Modifier
                .fillMaxWidth()
                .background(
                    colorScheme.surfaceContainer,
                    RoundedCornerShape(
                        topStart = PropertiesMetrics.OuterCorner,
                        topEnd = PropertiesMetrics.OuterCorner,
                        bottomEnd = bottomCorner,
                        bottomStart = bottomCorner,
                    ),
                )
                .padding(PropertiesMetrics.SegmentPadding),
        ) {
            PropertiesLine(state, view)
            if (motion.showsPreview && view.preview.isNotEmpty()) {
                PreviewGrid(
                    view.preview,
                    wraps = context.narrow,
                    modifier = Modifier
                        .fractionalHeight { motion.previewFraction.value }
                        .graphicsLayer { alpha = motion.previewAlpha.value }
                        .testTag(PropertiesTestTags.PREVIEW),
                )
            }
        }
        if (motion.showsBody) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .fractionalHeight { motion.bodyFraction.value }
                    .graphicsLayer { alpha = motion.bodyAlpha.value }
                    .testTag(PropertiesTestTags.BODY),
            ) {
                key(state.entryGeneration) {
                    val window = remember { EntryWindow(plays = state.entryGeneration > 0) }
                    LaunchedEffect(Unit) {
                        withFrameNanos { }
                        window.open = false
                    }
                    CompositionLocalProvider(LocalEntryWindow provides window) {
                        PropertiesBody(state, view, context)
                    }
                }
            }
        }
    }
}

/** The Properties line: label, ! badge, chevron; the whole line toggles (user decision). */
@Composable
private fun PropertiesLine(state: PagePropertiesState, view: PropertiesView) {
    val colorScheme = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(PropertiesMetrics.LineCorner)
    val reducedMotion = LocalReducedMotion.current
    val rotation by animateFloatAsState(
        if (state.expanded) 180f else 0f,
        if (reducedMotion) snap() else MaterialTheme.motionScheme.defaultSpatialSpec(),
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = PropertiesMetrics.LineHeight)
            .hoverLayer(interactionSource, shape, alpha = PropertiesMetrics.LineHoverAlpha)
            .focusRing(interactionSource, shape)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                role = Role.Button,
                onClickLabel = if (state.expanded) "Hide properties" else "Show properties",
                onClick = state::toggleExpanded,
            )
            .semantics { stateDescription = if (state.expanded) "Expanded" else "Collapsed" }
            .padding(start = PropertiesMetrics.LinePaddingStart)
            .testTag(PropertiesTestTags.PROPERTIES_LINE),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(PropertiesMetrics.LineGap),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(PropertiesMetrics.LabelBadgeGap)) {
            Text("Properties", style = MaterialTheme.typography.labelLarge, color = colorScheme.onSurfaceVariant)
            if (view.issueCount > 0) IncompleteBadge(view.issueCount)
        }
        Spacer(Modifier.weight(1f))
        Box(Modifier.size(PropertiesMetrics.ChevronSlot), contentAlignment = Alignment.Center) {
            Icon(
                PropertySymbols.ExpandMore,
                contentDescription = null,
                tint = colorScheme.onSurfaceVariant,
                modifier = Modifier.size(24.dp).graphicsLayer { rotationZ = rotation },
            )
        }
    }
}

/** M3 large badge: 16 dp, `error` / `onError`, "!" (11 sp medium); tooltip "N required properties missing". */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun IncompleteBadge(issueCount: Int) {
    val colorScheme = MaterialTheme.colorScheme
    val message = "$issueCount required propert${if (issueCount == 1) "y" else "ies"} missing"
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
        tooltip = { PlainTooltip { Text(message) } },
        state = rememberTooltipState(),
    ) {
        Box(
            Modifier
                .heightIn(min = PropertiesMetrics.BadgeSize)
                .widthIn(min = PropertiesMetrics.BadgeSize)
                .background(colorScheme.error, RoundedCornerShape(PropertiesMetrics.BadgeSize / 2))
                .padding(horizontal = PropertiesMetrics.BadgePaddingHorizontal)
                .testTag(PropertiesTestTags.BADGE)
                .semantics { contentDescription = message },
            contentAlignment = Alignment.Center,
        ) {
            Text("!", style = MaterialTheme.typography.labelSmall, color = colorScheme.onError)
        }
    }
}


// endregion
