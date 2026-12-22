package io.hiki.app.select

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.selectAll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hiki.app.icons.PropertySymbols
import io.hiki.app.icons.SelectSymbols
import io.hiki.core.model.ChoiceId
import io.hiki.core.model.SelectChoice

/** What the choices editor does with the user's edits (the type editor's state implements it). */
interface ChoiceEditorActions {
    fun move(fromIndex: Int, toIndex: Int)
    fun setColor(choiceId: ChoiceId, color: String?)
    fun setIcon(choiceId: ChoiceId, icon: String?)
    fun rename(choiceId: ChoiceId, label: String)
    fun remove(choiceId: ChoiceId)
}

/**
 * The choices editor (ui-select.md "The choices editor", A · chips): wrapping outlined input chips, each with the
 * colour circle (palette), the icon button (`add_reaction` or the icon; the picker), the label (double-click or F2
 * renames) and ✕; drag a chip to reorder (touch: press and hold; keys: Alt + ← / →); then [addField].
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ChoiceEditor(choices: List<SelectChoice>, actions: ChoiceEditorActions, addField: @Composable () -> Unit) {
    val reorder = remember(actions) { ReorderState<ChoiceId>(horizontal = true) { _, from, to -> actions.move(from, to) } }
    reorder.sync(choices.map { it.id })
    val byId = choices.associateBy { it.id }
    Column {
        FlowRow(modifier = Modifier.reorderContainer(reorder), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
            for (choiceId in reorder.order) {
                val choice = byId[choiceId] ?: continue
                val index = choices.indexOfFirst { it.id == choiceId }
                // Keyed: each chip's own state (palette, renaming) follows it when the order changes.
                key(choiceId) {
                    ChoiceChip(
                        choice,
                        actions,
                        modifier = Modifier.reorderable(reorder, choiceId),
                        onMoveBy = { step -> (index + step).takeIf { it in choices.indices }?.let { actions.move(index, it) } },
                    )
                }
            }
            addField()
        }
        Text(
            "Drag to reorder · Alt + ← / → moves the focused choice",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 6.dp),
        )
    }
}

/** One chip: 32 dp, 8 dp corners, 1 dp `outlineVariant`, `surfaceContainerHigh`; [circle][icon][label][✕]. */
@Composable
private fun ChoiceChip(choice: SelectChoice, actions: ChoiceEditorActions, modifier: Modifier, onMoveBy: (Int) -> Unit) {
    val colorScheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(8.dp)
    var paletteOpen by remember { mutableStateOf(false) }
    var pickerOpen by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    Row(
        modifier
            .height(32.dp)
            .background(colorScheme.surfaceContainerHigh, shape)
            .border(1.dp, colorScheme.outlineVariant, shape)
            .focusable()
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown || renaming) return@onPreviewKeyEvent false
                when {
                    event.isAltPressed && (event.key == Key.DirectionLeft || event.key == Key.DirectionUp) -> onMoveBy(-1)
                    event.isAltPressed && (event.key == Key.DirectionRight || event.key == Key.DirectionDown) -> onMoveBy(1)
                    event.key == Key.F2 -> renaming = true
                    event.key == Key.Delete || event.key == Key.Backspace -> actions.remove(choice.id)
                    else -> return@onPreviewKeyEvent false
                }
                true
            }
            .semantics { contentDescription = choice.label }
            .testTag(SelectTestTags.chip(choice.label))
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        // The colour circle: 16 dp in the dot tone; "no colour" a dashed-looking outline ring.
        Box {
            ChipButton("Colour: ${colorName(choice.color)}", SelectTestTags.colorButton(choice.label), onClick = { paletteOpen = true }) {
                val tones = rememberChoiceTones(choice.color)
                if (tones.neutral) {
                    Box(Modifier.size(16.dp).border(1.5.dp, colorScheme.outline, CircleShape))
                } else {
                    Box(Modifier.size(16.dp).background(tones.dot, CircleShape).border(1.dp, colorScheme.onSurface.copy(alpha = 0.16f), CircleShape))
                }
            }
            ChoicePalette(
                expanded = paletteOpen,
                choiceLabel = choice.label,
                current = choice.color,
                onPick = { color ->
                    paletteOpen = false
                    actions.setColor(choice.id, color)
                },
                onDismiss = { paletteOpen = false },
            )
        }
        Box {
            ChipButton(if (choice.icon == null) "Add icon" else "Change icon", SelectTestTags.iconButton(choice.label), onClick = { pickerOpen = true }) {
                if (choice.icon == null) {
                    Icon(SelectSymbols.AddReaction, null, tint = colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
                } else {
                    ChoiceIcon(choice.icon, emojiSize = 16.sp, symbolSize = 18.dp, tint = colorScheme.onSurfaceVariant)
                }
            }
            if (pickerOpen) {
                ChoiceIconPicker(
                    current = choice.icon,
                    onPick = { icon ->
                        pickerOpen = false
                        actions.setIcon(choice.id, icon)
                    },
                    onDismiss = { pickerOpen = false },
                )
            }
        }
        if (renaming) {
            RenameField(choice.label, onDone = { label ->
                renaming = false
                if (label != null) actions.rename(choice.id, label)
            })
        } else {
            Text(
                choice.label,
                style = MaterialTheme.typography.labelLarge,
                color = colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .widthIn(max = 200.dp)
                    .combinedClickable(onClick = {}, onDoubleClick = { renaming = true })
                    .padding(start = 4.dp, end = 2.dp),
            )
        }
        ChipButton("Remove ${choice.label}", null, onClick = { actions.remove(choice.id) }) {
            Icon(PropertySymbols.Close, null, tint = colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
        }
    }
}

/** A 24 dp round button inside a chip, hover 8 %. */
@Composable
private fun ChipButton(label: String, testTag: String?, onClick: () -> Unit, content: @Composable () -> Unit) {
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    Box(
        Modifier
            .size(24.dp)
            .background(if (hovered) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f) else MaterialTheme.colorScheme.onSurface.copy(alpha = 0f), CircleShape)
            .hoverable(interactionSource)
            .clickable(interactionSource, indication = null, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label }
            .then(if (testTag != null) Modifier.testTag(testTag) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}

/** The inline rename field: 2 dp `primary` indicator; Enter or blur renames, Esc keeps the label ([onDone] null). */
@Composable
private fun RenameField(label: String, onDone: (String?) -> Unit) {
    val colorScheme = MaterialTheme.colorScheme
    val state = rememberTextFieldState(label)
    val focusRequester = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    var finished by remember { mutableStateOf(false) }
    fun finish(commit: Boolean) {
        if (finished) return
        finished = true
        val text = state.text.toString().trim()
        onDone(if (commit && text.isNotEmpty() && text != label) text else null)
    }
    LaunchedEffect(Unit) {
        state.edit { selectAll() }
        focusRequester.requestFocus()
    }
    BasicTextField(
        state = state,
        textStyle = MaterialTheme.typography.labelLarge.copy(color = colorScheme.onSurface),
        cursorBrush = SolidColor(colorScheme.primary),
        lineLimits = TextFieldLineLimits.SingleLine,
        modifier = Modifier
            .widthIn(min = 80.dp, max = 200.dp)
            .focusRequester(focusRequester)
            .onFocusChanged { focusState ->
                if (focused && !focusState.isFocused) finish(commit = true)
                focused = focusState.isFocused
            }
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (event.key) {
                    Key.Enter, Key.NumPadEnter -> finish(commit = true)
                    Key.Escape -> finish(commit = false)
                    else -> return@onPreviewKeyEvent false
                }
                true
            },
        decorator = { inner ->
            Box(Modifier.padding(start = 4.dp, end = 2.dp).drawIndicator(colorScheme.primary)) { inner() }
        },
    )
}

/** A 2 dp line along the bottom edge (a filled field's focus indicator). */
private fun Modifier.drawIndicator(color: androidx.compose.ui.graphics.Color): Modifier = drawBehind {
    val thickness = 2.dp.toPx()
    drawRect(color, topLeft = androidx.compose.ui.geometry.Offset(0f, size.height - thickness), size = androidx.compose.ui.geometry.Size(size.width, thickness))
}
