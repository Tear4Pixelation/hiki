package io.hiki.app.sharing

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import io.hiki.app.icons.ShareSymbols
import io.hiki.app.identity.IdentityText
import io.hiki.app.theme.withThemeFontFamily
import io.hiki.app.ui.menu.HikiMenu
import io.hiki.app.ui.menu.HikiMenuContent
import io.hiki.app.ui.menu.HikiMenuDefaults
import io.hiki.app.ui.menu.HikiMenuScope
import io.hiki.app.ui.menu.HikiPanelMenu
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.PropertyAccess
import io.hiki.core.accounts.AccessReasonKinds
import io.hiki.core.accounts.AccessReasonRow
import io.hiki.core.accounts.AccessExplanationResponse
import io.hiki.core.accounts.PersonKinds
import io.hiki.core.accounts.ShareDialogResponse
import io.hiki.core.accounts.ShareSubjectRow
import io.hiki.core.accounts.SubjectKinds
import io.hiki.core.accounts.SubjectRef
import io.hiki.core.accounts.LinkSummary

/*
 * The People zone of the share dialog (hiki/docs/ui-share.md §1.3 the picker, §1.4 Who has access, §1.9 read-only):
 * the picker pinned at the top, the rows scrolling below it.
 */

// ---------------------------------------------------------------------------------------------------------------
// The picker (§1.3)

/**
 * The pinned picker: one segmented filled field (`person_add`, the floating label "Add people", chips), then, while
 * people are picked, the guest note segment and the level-and-confirm segment. Its zone padding (24 dp, 16 dp gap at
 * the bottom) is applied by the caller.
 */
@Composable
internal fun SharePicker(state: ShareDialogState, modifier: Modifier = Modifier, compact: Boolean = false) {
    val picker = state.picker
    val guest = picker.picked.firstOrNull { it.becomesGuest }
    val pickedGroup = picker.picked.firstOrNull { it.isGroup }.takeIf { guest == null }
    val agentsInfo = pickedAgentsInfo(state)
    val agentsPicked = agentsInfo != null
    // guest-accounts.md Q2: a name no account has, for someone who may invite guests here.
    val unknownName = picker.unknownName.takeIf { picker.picked.isEmpty() }
    val count = 1 + (if (guest != null || pickedGroup != null) 1 else 0) + (if (agentsPicked) 1 else 0) + (if (picker.picked.isNotEmpty()) 1 else 0) +
        (if (unknownName != null) 1 else 0)
    ConnectedList(modifier.shareRowEntry().testTag("share-picker")) {
        // ui-agents.md §3 (variant A): Agent joined to the field, 2 dp apart, the same tone; always the field's height
        // (it grows with chips and the error line), on every width. guest-accounts.md §13 entry A: the Invite (plus)
        // button joined after it; on a phone both are 56 dp icon buttons, so the field keeps its room.
        val agentShown = state.agents.available && state.typeId == null
        val inviteShown = state.inviteEntryShown
        if (agentShown || inviteShown) {
            var rowBounds by remember { mutableStateOf<IntRect?>(null) }
            val endBottom = if (count == 1) ShareMetrics.RowCorner else ShareMetrics.RowInnerCorner
            FieldWithJoinedButtons(
                field = { PickerField(state, index = 0, count = count, joinedEnd = true, dropdownBounds = rowBounds) },
                buttons = listOfNotNull(
                    if (agentShown) ({
                        AgentButton(
                            state,
                            top = if (inviteShown) ShareMetrics.RowInnerCorner else ShareMetrics.RowCorner,
                            bottom = if (inviteShown) ShareMetrics.RowInnerCorner else endBottom,
                            modifier = Modifier.fillMaxHeight(),
                            iconOnly = compact,
                        )
                    }) else null,
                    if (inviteShown) ({ InviteJoinedButton(state, top = ShareMetrics.RowCorner, bottom = endBottom, modifier = Modifier.fillMaxHeight()) }) else null,
                ),
                modifier = Modifier.onGloballyPositioned { coordinates ->
                    val position = coordinates.positionInWindow()
                    rowBounds = IntRect(position.x.toInt(), position.y.toInt(), position.x.toInt() + coordinates.size.width, position.y.toInt() + coordinates.size.height)
                },
            )
        } else {
            PickerField(state, index = 0, count = count)
        }
        if (unknownName != null) GuestInviteSegment(state, unknownName, index = 1, count = count)
        if (guest != null) {
            val organization = state.organizationName ?: state.response?.members?.workspaceName ?: ""
            val workspace = state.response?.members?.workspaceName ?: ""
            // The info segment (the reference's `citem info`): secondaryContainer, the info glyph on the start edge.
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .clip(rowShape(1, count))
                    .background(MaterialTheme.colorScheme.secondaryContainer)
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                    .testTag("share-picker-guest"),
            ) {
                Icon(ShareSymbols.Info, contentDescription = null, tint = MaterialTheme.colorScheme.onSecondaryContainer, modifier = Modifier.size(20.dp))
                Text(
                    "${guest.name} isn't in $organization and becomes a guest of $workspace. Guests see this page, its subpages and the types they use.",
                    style = IdentityText.supporting(),
                    color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.85f),
                    modifier = Modifier.weight(1f),
                )
            }
        } else if (pickedGroup != null) {
            // ui-groups.md §2.1: the info segment for a picked group (no invitation, ever).
            val workspace = state.response?.members?.workspaceName ?: ""
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .clip(rowShape(1, count))
                    .background(MaterialTheme.colorScheme.secondaryContainer)
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                    .testTag("share-picker-group-info"),
            ) {
                Icon(ShareSymbols.Info, contentDescription = null, tint = MaterialTheme.colorScheme.onSecondaryContainer, modifier = Modifier.size(20.dp))
                Text(
                    "${pickedGroup.name}’s ${memberCountText(pickedGroup.memberCount ?: 0)} get access at once. Nobody gets an invitation; people outside $workspace find it in Shared with me.",
                    style = IdentityText.supporting(),
                    color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.85f),
                    modifier = Modifier.weight(1f),
                )
            }
        }
        if (agentsInfo != null) {
            // ui-agents.md §3: what the picked agents can do, with `smart_toy`.
            val agentsIndex = 1 + (if (guest != null || pickedGroup != null) 1 else 0)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .clip(rowShape(agentsIndex, count))
                    .background(MaterialTheme.colorScheme.secondaryContainer)
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                    .testTag("share-picker-agent-info"),
            ) {
                Icon(AgentGlyph, contentDescription = null, tint = MaterialTheme.colorScheme.onSecondaryContainer, modifier = Modifier.size(20.dp))
                Text(agentsInfo, style = IdentityText.supporting(), color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.85f), modifier = Modifier.weight(1f))
            }
        }
        if (picker.picked.isNotEmpty()) {
            // §1.3: the level button on the start edge, Cancel and Share at the end; when both don't fit (a phone with
            // "Can edit, properties read-only"), Cancel and Share wrap to a line of their own, so no label is cut and
            // no button is squeezed.
            PickerActionsLayout(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .clip(rowShape(count - 1, count))
                    .background(shareRowTone())
                    .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp)
                    .testTag("share-picker-actions"),
                level = {
                    // The user's layout (2026-11-30): the level, then the agents dropdown, on the start edge.
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.offset(x = (-12).dp)) {
                    Box {
                        // §1.10: with people outside the workspace picked, the button names their property access too.
                        val outside = picker.anyOutsideWorkspace
                        LevelButton(
                            if (outside) accessSummary(picker.level, picker.propertyAccess) else levelLabel(picker.level),
                            onClick = { state.openMenu = OpenMenu.PickerLevel },
                            testTag = "share-picker-level",
                        )
                        // ui-agents.md "Common rules": agents never get Full, so with an agent picked the menu stops at Can edit.
                        val label = if (agentsPicked) "Agents: at most Can edit" else null
                        val levels = if (agentsPicked) state.agents.agentLevels else listOf(AccessLevel.Full, AccessLevel.Edit, AccessLevel.Comment, AccessLevel.View)
                        if (outside) {
                            PanelLevelMenu(
                                expanded = state.openMenu == OpenMenu.PickerLevel,
                                onDismiss = { state.openMenu = null },
                                label = label,
                                levels = levels,
                                selected = picker.level,
                                onPick = state::choosePickerLevel,
                                access = picker.propertyAccess,
                                onAccess = state::choosePickerPropertyAccess,
                            )
                        } else {
                            LevelMenu(
                                expanded = state.openMenu == OpenMenu.PickerLevel,
                                onDismiss = { state.openMenu = null },
                                label = label,
                                levels = levels,
                                selected = picker.level,
                                onPick = state::choosePickerLevel,
                            )
                        }
                    }
                    if (state.pickerAgentsShown) {
                        Box {
                            AgentsButton(picker.mayAddAgents, onClick = { state.openMenu = OpenMenu.PickerAgents }, testTag = "share-picker-agents")
                            AgentsMenu(
                                expanded = state.openMenu == OpenMenu.PickerAgents,
                                on = picker.mayAddAgents,
                                onDismiss = { state.openMenu = null },
                                onPick = state::choosePickerAgents,
                                testTagPrefix = "share-picker-agents",
                            )
                        }
                    }
                    }
                },
                actions = {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { state.picker.clear() }, contentPadding = PaddingValues(horizontal = 12.dp)) { Text("Cancel", style = ShareText.label(), maxLines = 1) }
                        FilledTonalButton(onClick = state::sharePicked, modifier = Modifier.testTag("share-picker-share")) { Text("Share", style = ShareText.label(), maxLines = 1) }
                    }
                },
            )
        }
    }
}

/**
 * The people field with Agent and Invite joined at its end (ui-agents.md §3, guest-accounts.md §13), each 2 dp apart:
 * the buttons keep their own widths and are always exactly as tall as the field, which grows with chips and its error
 * line (the user's bug of 2026-11-30: the button stayed 56 dp). The field takes the rest of the width, on a phone too.
 */
@Composable
private fun FieldWithJoinedButtons(field: @Composable () -> Unit, buttons: List<@Composable () -> Unit>, modifier: Modifier = Modifier) {
    androidx.compose.ui.layout.Layout(contents = listOf(field) + buttons, modifier = modifier.fillMaxWidth()) { measurables, constraints ->
        val gap = 2.dp.roundToPx()
        val buttonMeasurables = measurables.drop(1).map { it.first() }
        val budget = constraints.maxWidth / 2
        val buttonWidths = buttonMeasurables.map { it.maxIntrinsicWidth(56.dp.roundToPx()).coerceAtMost(budget / buttonMeasurables.size.coerceAtLeast(1)) }
        val buttonsWidth = buttonWidths.sum() + gap * buttonWidths.size
        val fieldWidth = (constraints.maxWidth - buttonsWidth).coerceAtLeast(0)
        val fieldPlaceable = measurables.first().first().measure(androidx.compose.ui.unit.Constraints(minWidth = fieldWidth, maxWidth = fieldWidth))
        val buttonPlaceables = buttonMeasurables.mapIndexed { i, measurable -> measurable.measure(androidx.compose.ui.unit.Constraints.fixed(buttonWidths[i], fieldPlaceable.height)) }
        layout(constraints.maxWidth, fieldPlaceable.height) {
            fieldPlaceable.placeRelative(0, 0)
            var start = fieldWidth
            buttonPlaceables.forEach { placeable ->
                placeable.placeRelative(start + gap, 0)
                start += gap + placeable.width
            }
        }
    }
}

/**
 * The picker's action row (§1.3): [level] on the start edge and [actions] (Cancel, Share) on the end edge of one line,
 * 8 dp apart at least, centred vertically. When they don't fit side by side, [actions] go on a second line 8 dp below,
 * still on the end edge: the buttons keep their full size and the level label stays whole (M3: button labels are one
 * line and aren't cut; actions that don't fit stack). Only a label wider than the whole line is ellipsized.
 */
@Composable
private fun PickerActionsLayout(level: @Composable () -> Unit, actions: @Composable () -> Unit, modifier: Modifier = Modifier) {
    androidx.compose.ui.layout.Layout(
        contents = listOf(level, actions),
        modifier = modifier,
    ) { (levelMeasurables, actionMeasurables), constraints ->
        val gap = 8.dp.roundToPx()
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val actionPlaceables = actionMeasurables.map { it.measure(loose) }
        val actionsWidth = actionPlaceables.maxOfOrNull { it.width } ?: 0
        val actionsHeight = actionPlaceables.maxOfOrNull { it.height } ?: 0
        val levelPlaceables = levelMeasurables.map { it.measure(loose) }
        val levelWidth = levelPlaceables.maxOfOrNull { it.width } ?: 0
        val levelHeight = levelPlaceables.maxOfOrNull { it.height } ?: 0
        val width = if (constraints.hasBoundedWidth) constraints.maxWidth else levelWidth + gap + actionsWidth
        val oneLine = levelWidth + gap + actionsWidth <= width
        val contentHeight = if (oneLine) maxOf(levelHeight, actionsHeight) else levelHeight + gap + actionsHeight
        val height = contentHeight.coerceIn(constraints.minHeight, constraints.maxHeight)
        layout(width, height) {
            if (oneLine) {
                val lineTop = (height - maxOf(levelHeight, actionsHeight)) / 2
                levelPlaceables.forEach { it.placeRelative(0, lineTop + (maxOf(levelHeight, actionsHeight) - it.height) / 2) }
                actionPlaceables.forEach { it.placeRelative(width - it.width, lineTop + (maxOf(levelHeight, actionsHeight) - it.height) / 2) }
            } else {
                val top = (height - contentHeight) / 2
                levelPlaceables.forEach { it.placeRelative(0, top) }
                actionPlaceables.forEach { it.placeRelative(width - it.width, top + levelHeight + gap) }
            }
        }
    }
}

/**
 * The picker's field (ui-login.md segmented filled field): 56 dp, `surfaceContainerHighest`; the label floats to
 * 12/16 at the top while focused or filled; the placeholder "Name or username" shows only focused and empty; chips
 * (32 dp) wrap before the input; the indicator shows on focus only (inset to the straight edge), red with an error,
 * whose line sits inside the segment.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PickerField(state: ShareDialogState, index: Int, count: Int, joinedEnd: Boolean = false, dropdownBounds: IntRect? = null) {
    val picker = state.picker
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val focusRequester = remember { FocusRequester() }
    val hasChips = picker.picked.isNotEmpty()
    val up = focused || hasChips || picker.query.isNotEmpty()
    val error = picker.error
    val motion = MaterialTheme.motionScheme
    val labelTop by animateDpAsState(if (up) 8.dp else 16.dp, motion.fastEffectsSpec())
    val labelSize by animateFloatAsState(if (up) 12f else 16f, motion.fastEffectsSpec())
    val lineFraction by animateFloatAsState(if (focused || error != null) 1f else 0f, motion.fastSpatialSpec())
    // Joined to Agent (ui-agents.md §3): the end corners are the inner ones.
    val shape = rowShape(index, count).let { if (joinedEnd) it.copy(topEnd = androidx.compose.foundation.shape.CornerSize(ShareMetrics.RowInnerCorner), bottomEnd = androidx.compose.foundation.shape.CornerSize(ShareMetrics.RowInnerCorner)) else it }
    val bottomInset = if (index == count - 1) 16.dp else 4.dp
    var fieldBounds by remember { mutableStateOf<IntRect?>(null) }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.surfaceContainerHighest)
            .drawBehind {
                if (lineFraction > 0f) {
                    val thickness = 2.dp.toPx()
                    val inset = bottomInset.toPx()
                    val full = size.width - 2 * inset
                    val length = full * lineFraction
                    val start = inset + (full - length) / 2f
                    val y = size.height - thickness / 2f
                    drawLine(if (error != null) colors.error else colors.primary, Offset(start, y), Offset(start + length, y), strokeWidth = thickness)
                }
            }
            .onGloballyPositioned { coordinates ->
                val position = coordinates.positionInWindow()
                fieldBounds = IntRect(position.x.toInt(), position.y.toInt(), position.x.toInt() + coordinates.size.width, position.y.toInt() + coordinates.size.height)
            }
            .testTag("share-picker-field"),
    ) {
        Box {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 16.dp, end = 4.dp),
            ) {
                Icon(ShareSymbols.PersonAdd, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f).padding(top = if (hasChips) 28.dp else 24.dp, bottom = if (hasChips) 10.dp else 8.dp, end = 12.dp),
                ) {
                    picker.picked.forEach { picked ->
                        when {
                            picked.isGroup -> GroupChip(picked.name, onRemove = { state.unpick(picked) })
                            picked.isAgent -> AgentChip(picked.name, onRemove = { state.unpick(picked) })
                            else -> PersonChip(picked.name, onRemove = { state.unpick(picked) })
                        }
                    }
                    BasicTextField(
                        value = picker.query,
                        onValueChange = state::onQueryChange,
                        // Agents only (no Full here): the field holds agent chips and takes no names.
                        enabled = !state.agentsOnly,
                        singleLine = true,
                        interactionSource = interaction,
                        textStyle = TextStyle(fontSize = 16.sp, lineHeight = 24.sp, color = colors.onSurface).withThemeFontFamily(),
                        cursorBrush = SolidColor(if (error != null) colors.error else colors.primary),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { state.submitQuery() }),
                        modifier = Modifier
                            .widthIn(min = 80.dp)
                            .weight(1f)
                            .height(24.dp)
                            .focusRequester(focusRequester)
                            .onPreviewKeyEvent { event ->
                                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                when (event.key) {
                                    Key.Enter, Key.NumPadEnter -> {
                                        state.submitQuery()
                                        true
                                    }
                                    Key.Backspace -> if (picker.query.isEmpty() && picker.picked.isNotEmpty()) {
                                        state.removeLastPicked()
                                        true
                                    } else false
                                    else -> false
                                }
                            }
                            .semantics {
                                contentDescription = if (state.inviteEntryShown) "Add people or groups by name, username or group name, or invite someone new" else "Add people or groups by name, username or group name"
                                if (error != null) error(error)
                            }
                            .testTag("share-picker-input"),
                        decorationBox = { inner ->
                            Box {
                                if (focused && picker.query.isEmpty()) {
                                    Text(if (state.inviteEntryShown) "Name, username, group or email" else "Name, username or group", style = TextStyle(fontSize = 16.sp, lineHeight = 24.sp).withThemeFontFamily(), color = colors.onSurfaceVariant, maxLines = 1)
                                }
                                inner()
                            }
                        },
                    )
                }
                if (error != null) {
                    Icon(ShareSymbols.Error, contentDescription = null, tint = colors.error, modifier = Modifier.padding(end = 12.dp).size(20.dp))
                }
            }
            Text(
                // guest-accounts.md §13 ★D1: where a guest may be invited (cut on a phone, accepted).
                when {
                    state.agentsOnly -> "Add your agents"
                    state.inviteEntryShown -> "Add people, or invite someone new"
                    else -> "Add people or groups"
                },
                style = TextStyle(fontSize = labelSize.sp, lineHeight = (labelSize + if (labelSize > 14f) 8f else 4f).sp).withThemeFontFamily(),
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                color = when {
                    error != null -> colors.error
                    focused -> colors.primary
                    else -> colors.onSurfaceVariant
                },
                modifier = Modifier.padding(start = 52.dp, end = 16.dp).offset(y = labelTop),
            )
        }
        if (error != null) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp).offset(y = (-4).dp).testTag("share-picker-error"),
            ) {
                Text(error, style = IdentityText.note(), color = colors.error)
            }
        }
    }
    // §13: the dropdown is as wide as the field with its joined buttons.
    PickerResults(state, fieldBounds?.let { field -> dropdownBounds?.let { IntRect(it.left, field.top, it.right, field.bottom) } ?: field })
}

/** The picker's results (§1.3): below the field when they fit, else on the side with more room, capped to it. */
@Composable
private fun PickerResults(state: ShareDialogState, field: IntRect?) {
    val picker = state.picker
    if (!picker.resultsOpen || field == null || picker.query.isBlank()) return
    val density = LocalDensity.current
    val windowHeight = LocalWindowInfo.current.containerSize.height
    val gap = with(density) { 12.dp.roundToPx() }
    val margin = with(density) { 12.dp.roundToPx() }
    val below = windowHeight - field.bottom - gap - margin
    val above = field.top - gap - margin
    val opensBelow = below >= with(density) { 200.dp.roundToPx() } || below >= above
    val maxHeight = with(density) { (if (opensBelow) below else above).coerceAtLeast(0).toDp() }
    val width = with(density) { field.width.toDp() }
    val kind = picker.kind
    val members = if (kind == PickerKind.Groups) emptyList() else state.pickerMembers()
    val outside = if (kind == PickerKind.Groups) emptyList() else state.pickerOutside()
    val groups = if (kind == PickerKind.People) emptyList() else state.pickerGroups()
    // Everyone in <organization> stays last, in the Groups filter too (ui-groups.md §2.1).
    val everyone = picker.results?.everyone?.takeIf { result -> state.picker.picked.none { it.subject.kind == SubjectKinds.ORG_MEMBERS && it.subject.id == result.orgId } }
        ?.takeIf { kind != PickerKind.People }
    // Only members are offered groups; a filter row shows only when there are groups to tell apart (GR11).
    val showKinds = !picker.results?.groups.isNullOrEmpty() || kind != PickerKind.All
    val workspace = state.response?.members?.workspaceName ?: ""
    Popup(
        popupPositionProvider = remember(field, opensBelow, gap) { FieldDropdownPosition(field, opensBelow, gap) },
        onDismissRequest = { picker.resultsOpen = false },
        properties = PopupProperties(focusable = false),
    ) {
        HikiMenuContent(width = width, maxHeight = maxHeight, modifier = Modifier.testTag("share-picker-results")) {
            if (showKinds) {
                group { custom { colors -> PickerKindChips(state, colors) } }
            }
            if (members.isNotEmpty()) {
                group(label = if (state.personal) "People on ${state.organizationName ?: state.serverName}" else "Members of $workspace") {
                    members.forEach { person ->
                        item(
                            text = person.name,
                            supportingText = listOfNotNull("@${person.username}", person.role ?: if (person.kind == PersonKinds.GUEST) "Guest" else null).joinToString(" · "),
                            leadingIcon = { PersonAvatar(person.name, size = 24.dp) },
                            onClick = { state.pick(person) },
                            modifier = Modifier.testTag("share-picker-result-${person.username}"),
                        )
                    }
                }
            }
            if (outside.isNotEmpty()) {
                group(label = "On ${state.serverName}") {
                    outside.forEach { person ->
                        item(
                            text = person.name,
                            supportingText = "@${person.username} · not in ${state.organizationName ?: workspace}",
                            leadingIcon = { PersonAvatar(person.name, size = 24.dp) },
                            onClick = { state.pick(person) },
                            modifier = Modifier.testTag("share-picker-result-${person.username}"),
                        )
                    }
                }
            }
            if (groups.isNotEmpty()) {
                group(label = "Groups") {
                    groups.forEach { group ->
                        item(
                            text = groupMenuLabel(group.name, group.scope, state.personal),
                            supportingText = memberCountText(group.memberCount) + if (group.sso != null) " · from ${group.sso?.providerName ?: "an identity provider"}" else "",
                            leadingIcon = { GroupAvatar(size = 24.dp) },
                            onClick = { state.pickGroup(group) },
                            modifier = Modifier.testTag("share-picker-group-${group.id}"),
                        )
                    }
                }
            }
            if (everyone != null) {
                group {
                    item(
                        text = "Everyone in ${everyone.name}",
                        supportingText = memberCountText(everyone.memberCount),
                        leadingIcon = { PlaceAvatar(everyone.name, size = 24.dp, organization = true) },
                        onClick = state::pickEveryone,
                        modifier = Modifier.testTag("share-picker-result-everyone"),
                    )
                }
            }
            val email = isEmailAddress(picker.query)
            if (members.isEmpty() && outside.isEmpty() && groups.isEmpty() && everyone == null && !email) {
                val text = when (kind) {
                    PickerKind.Groups -> "No group matches"
                    PickerKind.People -> "No member matches"
                    PickerKind.All -> if (showKinds) "No member or group matches" else "No member matches"
                }
                group {
                    item(text = text, supportingText = "Others: type their exact username", enabled = false, onClick = {})
                }
            }
            // guest-accounts.md §13 item 1: the invite row, last, with matches too; disabled with the reason.
            if (state.inviteEntryShown) {
                val reason = state.inviteDisabledReason
                val typed = picker.query.trim()
                group {
                    item(
                        text = "Invite ${if (email) typed else "“${typed.removePrefix("@")}”"} as a guest…",
                        supportingText = reason ?: "A guest account sees only what you share",
                        leadingIcon = { Icon(ShareSymbols.PersonPinCircle, contentDescription = null, modifier = Modifier.size(24.dp)) },
                        enabled = reason == null,
                        onClick = { state.openGuestInvite(typed) },
                        modifier = Modifier.testTag("share-picker-invite-row"),
                    )
                }
            }
        }
    }
}

/** Places the picker's dropdown 12 dp below (or above) the field, start-aligned with it. */
private class FieldDropdownPosition(private val field: IntRect, private val below: Boolean, private val gap: Int) : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset {
        val positionY = if (below) field.bottom + gap else field.top - gap - popupContentSize.height
        return IntOffset(field.left.coerceIn(0, (windowSize.width - popupContentSize.width).coerceAtLeast(0)), positionY.coerceAtLeast(0))
    }
}

// ---------------------------------------------------------------------------------------------------------------
// Level menus (§1.4)

/** A plain level menu (the picker's, a type grant's): [levels]. */
@Composable
internal fun LevelMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    label: String?,
    levels: List<AccessLevel>,
    selected: AccessLevel?,
    onPick: (AccessLevel) -> Unit,
) {
    HikiMenu(expanded = expanded, onDismissRequest = onDismiss) {
        group(label = label) {
            levels.forEach { level ->
                item(
                    text = levelLabel(level),
                    supportingText = levelDescription(level).takeIf { it.isNotEmpty() },
                    selected = level == selected,
                    onClick = { onPick(level) },
                    modifier = Modifier.testTag("share-level-${level.wire()}"),
                )
            }
        }
    }
}

/**
 * A person's (or Everyone in <organization>'s) menu (§1.4 "A person's menu"). Someone outside the workspace (§1.10):
 * two panels, the levels and the chosen level's Properties; a level pick keeps it open (Remove / No access close it).
 */
@Composable
private fun PersonMenu(state: ShareDialogState, row: ShareSubjectRow) {
    val expanded = state.openMenu == OpenMenu.Person(row.subject)
    val level = levelOfWire(row.level)
    val inherited = row.source.inherited && !row.changedHere
    val outside = row.hasPropertyPanel
    // §1.10: the inherited entry's property summary, when it differs from the row's ("Can edit, properties read-only").
    val inheritedAccess = PropertyAccess.ofWire(row.inheritedPropertyAccess)
    val inheritedSummary = if (outside && inheritedAccess != null && inheritedAccess != row.shownPropertyAccess) {
        accessSummary(levelOfWire(row.inheritedLevel), inheritedAccess)
    } else {
        levelLabel(row.inheritedLevel)
    }
    val label = when {
        row.changedHere -> "Changed here · $inheritedSummary ${viaPhrase(row.inheritedSource, state.titleOf)}"
        inherited -> "Shared on ${row.source.pageId?.let(state.titleOf) ?: "a parent page"}"
        else -> null
    }
    val levels: HikiMenuScope.() -> Unit = {
        group(label = label) {
            listOf(AccessLevel.Full, AccessLevel.Edit, AccessLevel.Comment, AccessLevel.View).forEach { option ->
                item(
                    text = levelLabel(option),
                    supportingText = levelDescription(option),
                    selected = option == level,
                    onClick = {
                        when {
                            option != level -> state.setPersonLevel(row, option, keepMenuOpen = outside)
                            !outside -> state.openMenu = null
                        }
                    },
                    modifier = Modifier.testTag("share-menu-${option.wire()}"),
                )
            }
        }
        group {
            if (row.changedHere) {
                item(
                    text = "Restore $inheritedSummary ${viaPhrase(row.inheritedSource, state.titleOf)}",
                    onClick = { state.restore(row) },
                    modifier = Modifier.testTag("share-menu-restore"),
                )
            }
            if (inherited) {
                item(
                    text = "No access",
                    supportingText = "Restricts ${firstName(row.name)} here and in subpages",
                    danger = true,
                    onClick = { state.setPersonLevel(row, AccessLevel.None) },
                    modifier = Modifier.testTag("share-menu-none"),
                )
            } else if (!row.changedHere) {
                item(
                    text = "Remove",
                    supportingText = if (row.guest) "Removes this guest's access here" else "Back to their role",
                    danger = true,
                    onClick = { state.setPersonLevel(row, null) },
                    modifier = Modifier.testTag("share-menu-remove"),
                )
            }
        }
    }
    if (outside) {
        HikiPanelMenu(
            expanded = expanded,
            onDismissRequest = { state.openMenu = null },
            main = levels,
            side = propertiesPanel(level, row.shownPropertyAccess) { access -> state.setPersonPropertyAccess(row, access) },
        )
    } else {
        HikiMenu(expanded = expanded, onDismissRequest = { state.openMenu = null }, content = levels)
    }
}

/** The members cap menu (§1.4, A13 proposed (24): a cap, not a grant). */
@Composable
private fun MembersMenu(state: ShareDialogState, response: ShareDialogResponse) {
    val members = response.members
    val cap = members.cap?.let(::levelOfWire)
    val label = if (members.source?.inherited == true && !members.changedHere) {
        "Limit set on ${members.source?.pageId?.let(state.titleOf) ?: "a parent page"}"
    } else {
        "Members of ${members.workspaceName}, at most"
    }
    HikiMenu(expanded = state.openMenu == OpenMenu.Members, onDismissRequest = { state.openMenu = null }) {
        group(label = label) {
            item(text = "By role", supportingText = capDescription(null, members.editorsMayShare), selected = cap == null, onClick = { state.setMembersCap(null) }, modifier = Modifier.testTag("share-cap-role"))
            listOf(AccessLevel.Edit, AccessLevel.View, AccessLevel.Comment).forEach { option ->
                item(
                    text = levelLabel(option),
                    supportingText = capDescription(option, members.editorsMayShare),
                    selected = cap == option,
                    enabled = option != AccessLevel.Comment,
                    onClick = { state.setMembersCap(option) },
                    modifier = Modifier.testTag("share-cap-${option.wire()}"),
                )
            }
        }
        group {
            item(
                text = "No access",
                supportingText = capDescription(AccessLevel.None, members.editorsMayShare),
                danger = true,
                onClick = { state.setMembersCap(AccessLevel.None) },
                modifier = Modifier.testTag("share-cap-none"),
            )
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------
// Who has access (§1.4)

/** The tooltip of your static level (§1.4 "You"). */
private fun yourLevelTooltip(response: ShareDialogResponse): String? = when (response.you.reason) {
    "orgAdmin" -> "Organization admins always have full access"
    "owner" -> "Owners always have full access"
    "admin" -> "Workspace admins always have full access"
    "role" -> if (response.you.level == WireLevels.FULL) "From your role: ${response.you.roleName?.lowercase() ?: "members"}s may share" else "From your role"
    else -> null
}

/** Your row's support line: "Admin via Ontic", "Editor in Ontic Labs", "@anna.n". */
private fun yourSupport(response: ShareDialogResponse): String = when {
    response.you.guest -> "@${response.you.username}"
    response.you.reason == "orgAdmin" -> "Admin via ${response.you.organizationName ?: response.organizationName ?: ""}".trim()
    response.you.reason == "owner" -> if (isPersonalWorkspace(response)) "Owner of ${response.members.workspaceName}" else "Owner"
    response.you.roleName != null -> "${response.you.roleName} in ${response.members.workspaceName}"
    else -> "@${response.you.username}"
}

/** "6 members", "6 members · via Projects", "6 members · changed here". */
private fun membersSupport(response: ShareDialogResponse, titleOf: (String) -> String?): String {
    val members = response.members
    val where = sourcePhrase(members.source, members.changedHere, titleOf)
    return listOfNotNull(memberCountText(members.memberCount), where).joinToString(" · ")
}

/**
 * A person row's support: "@ben.h · via Projects" ("6 members · …" for Everyone in <organization>); someone outside the
 * workspace with less than all of the properties: "@anna.n · Properties read-only" (§1.10).
 */
internal fun personSupport(row: ShareSubjectRow, titleOf: (String) -> String?): String {
    val first = when {
        row.username != null -> "@${row.username}"
        row.memberCount != null -> memberCountText(row.memberCount ?: 0)
        else -> null
    }
    val restriction = if (row.hasPropertyPanel) propertyRestrictionText(levelOfWire(row.level), row.shownPropertyAccess) else null
    return listOfNotNull(first, restriction, sourcePhrase(row.source, row.changedHere, titleOf)).joinToString(" · ")
}

/**
 * The People zone's scrolling content: "Who has access" (you, Admins via <organization>, Everyone in <workspace>,
 * people and groups, access through type shares), the schema note, and the read-only note (§1.9).
 */
@Composable
internal fun WhoHasAccess(state: ShareDialogState, response: ShareDialogResponse, modifier: Modifier = Modifier) {
    val readOnly = !response.canShare
    val titleOf = state.titleOf
    val showAdmins = response.organizationName != null && response.you.reason != "orgAdmin" || response.organizationName != null
    val rows = buildList<@Composable (Int, Int) -> Unit> {
        add { index, count ->
            ShareListRow(
                index = index,
                count = count,
                headline = response.you.name,
                tags = {
                    ShareTag("You")
                    if (response.you.guest) ShareTag("Guest", TagTone.Tertiary)
                },
                supporting = AnnotatedString(yourSupport(response)),
                leading = { PersonAvatar(response.you.name) },
                trailing = { LevelButton(levelLabel(response.you.level), onClick = null, tooltip = yourLevelTooltip(response), modifier = Modifier.overhangEnd(4.dp)) },
                onClick = { state.openWhy(null, whyTitle(null, response.you.level)) },
                modifier = Modifier.testTag("share-row-you"),
            )
        }
        if (showAdmins && !readOnly) {
            add { index, count ->
                ShareListRow(
                    index = index,
                    count = count,
                    headline = response.adminsLabel,
                    supporting = AnnotatedString(if (response.organizationName != null) "Owners and admins of the organization" else "Owner"),
                    leading = { PlaceAvatar(response.organizationName ?: response.adminsLabel, organization = true) },
                    trailing = { LevelButton("Full access", onClick = null, tooltip = "Can't be restricted", modifier = Modifier.overhangEnd(4.dp)) },
                    onClick = { state.openAdminsWhy() },
                    modifier = Modifier.testTag("share-row-admins"),
                )
            }
        }
        // ui-agents.md §3: a personal page has no "Everyone in …" row (personal workspaces share pages, never the whole).
        if (!state.personal) add { index, count ->
            Box {
                ShareListRow(
                    index = index,
                    count = count,
                    headline = "Everyone in ${response.members.workspaceName}",
                    supporting = AnnotatedString(membersSupport(response, titleOf)),
                    leading = { PlaceAvatar(response.members.workspaceName) },
                    trailing = {
                        Box(Modifier.overhangEnd(4.dp)) {
                            LevelButton(
                                capLabel(response.members.cap),
                                onClick = if (readOnly || response.members.editable != null) null else ({ state.openMenu = OpenMenu.Members }),
                                testTag = "share-members-level",
                            )
                            if (!readOnly) MembersMenu(state, response)
                        }
                    },
                    onClick = { state.openWhy(SubjectRef(SubjectKinds.WORKSPACE_MEMBERS), "Everyone in ${response.members.workspaceName}", "People and links listed separately keep their own access.") },
                    modifier = Modifier.testTag("share-row-members"),
                )
            }
        }
        // ui-agents.md §3: the Agents row after the members row (a personal page has none).
        if (!state.personal) addAgentsRow(state, readOnly)
        response.people.filter { it.subject.kind == SubjectKinds.GROUP }.forEach { row -> addGroupRows(state, response, row) }
        response.people.filter { it.subject.kind != SubjectKinds.GROUP }.forEach { row ->
            add { index, count ->
                // §1.10: organization members outside the workspace are "From <organization>", not guests.
                val fromOrg = state.organizationName?.takeIf { row.fromOrganization }
                ShareListRow(
                    index = index,
                    count = count,
                    headline = row.name,
                    tags = when {
                        fromOrg != null -> ({ ShareTag("From $fromOrg") })
                        row.guest -> ({ ShareTag("Guest", TagTone.Tertiary) })
                        else -> null
                    },
                    supporting = AnnotatedString(personSupport(row, titleOf)),
                    leading = {
                        if (row.subject.kind == SubjectKinds.USER) PersonAvatar(row.name) else PlaceAvatar(row.name.removePrefix("Everyone in "), organization = true)
                    },
                    wrapTrailing = agentsShownOn(state, row, readOnly),
                    trailing = {
                        // accounts.md 17 (the user's alternative A, 2026-11-30): "May add agents" as its own dropdown
                        // beside the level; static for people allowed agents in the whole workspace.
                        if (agentsShownOn(state, row, readOnly)) PersonAgentsDropdown(state, row, readOnly)
                        Box(Modifier.overhangEnd(4.dp)) {
                            LevelButton(
                                levelLabel(row.level),
                                onClick = if (readOnly || row.editable != null) null else ({ state.openMenu = OpenMenu.Person(row.subject) }),
                                testTag = "share-level-${row.subject.id ?: row.subject.kind}",
                            )
                            if (!readOnly) PersonMenu(state, row)
                        }
                    },
                    onClick = { state.openWhy(row.subject, whyTitle(row.name, row.level), whyNote(row, response)) },
                    modifier = Modifier.testTag("share-row-${row.subject.id ?: row.subject.kind}"),
                )
            }
        }
        addAgentRows(state, readOnly)
        response.typeShares.forEach { typeRow ->
            add { index, count ->
                ShareListRow(
                    index = index,
                    count = count,
                    headline = typeRow.name,
                    supporting = AnnotatedString("via the type ${typeRow.typeName}"),
                    leading = { PersonAvatar(typeRow.name) },
                    trailing = { LevelButton(levelLabel(typeRow.level), onClick = null, tooltip = "Changed on the type's sharing", modifier = Modifier.overhangEnd(4.dp)) },
                    onClick = { state.openWhy(typeRow.subject, whyTitle(typeRow.name, typeRow.level)) },
                    modifier = Modifier.testTag("share-row-type-${typeRow.subject.id}"),
                )
            }
        }
    }
    Column(modifier.fillMaxWidth().testTag("share-who-has-access")) {
        GroupHead("Who has access")
        ConnectedList { rows.forEachIndexed { index, row -> row(index, rows.size) } }
        if (readOnly) {
            ShareNote(AnnotatedString("Only people with full access change who has access"), ShareSymbols.Lock)
        } else {
            if (state.personal) {
                ShareNote(AnnotatedString("Personal workspace: only the people, groups and agents here have this page."), ShareSymbols.Lock, modifier = Modifier.testTag("share-personal-note"))
            }
            val guests = response.people.any { it.guest } || response.links.isNotEmpty() || state.picker.picked.any { it.becomesGuest }
            if (guests && response.typesSharedAlong.isNotEmpty()) {
                ShareNote(
                    boldMarked("Guests see the types this page uses: ${response.typesSharedAlong.joinToString(", ") { "**${it.name}**" }}", MaterialTheme.colorScheme.onSurface),
                    ShareSymbols.Category,
                    modifier = Modifier.testTag("share-schema-note"),
                )
            }
            val outside = response.people.any { it.hasPropertyPanel } || response.links.isNotEmpty() || state.picker.anyOutsideWorkspace
            if (outside) PropertyAccessNote()
        }
    }
}

/**
 * Does [row] show the agents dropdown (accounts.md 17)? People only (not Everyone in <organization>), with a level
 * (No access never carries it): with the share right where agents exist; read-only, only where it is on.
 */
private fun agentsShownOn(state: ShareDialogState, row: ShareSubjectRow, readOnly: Boolean): Boolean = when {
    row.subject.kind != SubjectKinds.USER || row.mayAddAgents == null -> false
    levelOfWire(row.level) <= AccessLevel.None -> false
    readOnly || !state.agentFlagsShown -> row.mayAddAgents == true && state.agents.available
    else -> true
}

/** A person row's agents dropdown, or the static "May add agents" (allowed in the workspace, or read-only). */
@Composable
private fun PersonAgentsDropdown(state: ShareDialogState, row: ShareSubjectRow, readOnly: Boolean) {
    val on = row.mayAddAgents == true
    val tag = "share-agents-${row.subject.id ?: row.subject.kind}"
    when {
        row.mayAddAgentsInWorkspace -> AgentsButton(true, onClick = null, testTag = tag, tooltip = "Allowed in the whole workspace")
        readOnly || !state.agentFlagsShown || row.editable != null -> AgentsButton(on, onClick = null, testTag = tag)
        else -> Box {
            AgentsButton(on, onClick = { state.openMenu = OpenMenu.PersonAgents(row.subject) }, testTag = tag)
            AgentsMenu(
                expanded = state.openMenu == OpenMenu.PersonAgents(row.subject),
                on = on,
                onDismiss = { state.openMenu = null },
                onPick = { state.setPersonAgents(row, it) },
                testTagPrefix = tag,
            )
        }
    }
}

/** The why note of a person row (§1.5): "The highest level wins. Limiting Everyone in Ontic Labs doesn't change what's shared with Ben." */
private fun whyNote(row: ShareSubjectRow, response: ShareDialogResponse): String? = when {
    row.subject.kind != SubjectKinds.USER -> null
    row.guest -> if (response.typesSharedAlong.isNotEmpty()) "Guests see the types this page uses: ${response.typesSharedAlong.joinToString(", ") { it.name }}." else null
    else -> "The highest level wins. Limiting Everyone in ${response.members.workspaceName} doesn't change what's shared with ${firstName(row.name)}."
}

/** The admins' why (§1.5 "Admin via the organization"), built here: the API explains principals, not the admins row. */
fun ShareDialogState.openAdminsWhy() {
    val response = response ?: return
    val organization = response.organizationName
    smallDialog = ShareSmallDialog.Why(
        title = response.adminsLabel,
        subject = null,
        explanation = AccessExplanationResponse(
            SubjectRef("admins"),
            response.adminsLabel,
            WireLevels.FULL,
            listOf(AccessReasonRow(if (organization != null) AccessReasonKinds.ORG_ADMIN else AccessReasonKinds.OWNER, WireLevels.FULL, decides = true, subjectName = organization)),
        ),
        note = if (organization != null) "They can't be restricted. Change the organization's roles in its settings." else "The owner can't be restricted.",
    )
}



/** "1 member", "6 members". */
internal fun memberCountText(count: Int): String = if (count == 1) "1 member" else "$count members"
