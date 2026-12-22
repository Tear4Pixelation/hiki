package io.hiki.app.properties

import io.hiki.app.ui.LocalInputModality
import io.hiki.app.ui.trackInputModality
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import io.hiki.app.theme.appTitle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.hiki.app.icons.PropertySymbols
import io.hiki.app.search.SearchScrollbar
import io.hiki.core.properties.OrphanedValues

/**
 * Removing a type that has values on the page (VISION §3 "A value that loses its home asks the user"): Cancel and
 * Delete values as text buttons, Keep values as the tonal confirming action, and the values as a small segmented list.
 */
@Composable
internal fun RemoveTypeDialog(request: RemoveTypeRequest, onConfirm: (OrphanedValues) -> Unit, onDismiss: () -> Unit) {
    val count = request.values.size
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag(PropertiesTestTags.REMOVE_TYPE_DIALOG),
        title = { Text("Remove “${request.typeName}” from this page?") },
        text = {
            Column {
                Text(
                    "This page has values for $count of ${request.typeName}’s properties. " +
                        "Keep them as the page’s own properties, or delete them?",
                )
                Spacer(Modifier.height(PropertiesMetrics.DialogValuesTop))
                DialogValueList(request.values)
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onDismiss) { Text("Cancel") }
                TextButton(onClick = { onConfirm(OrphanedValues.Delete) }) { Text("Delete values") }
                FilledTonalButton(onClick = { onConfirm(OrphanedValues.Keep) }) { Text("Keep values") }
            }
        },
    )
}

/** `.dialog .vals`: `surfaceContainerHighest` rows, 2 dp gaps, 12 dp outer / 4 dp inner corners, the name 96 dp wide. */
@Composable
private fun DialogValueList(values: List<TypeValue>) {
    val colorScheme = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(PropertiesMetrics.DialogValueGap)) {
        values.forEachIndexed { index, value ->
            val top = if (index == 0) PropertiesMetrics.DialogValueOuterCorner else PropertiesMetrics.DialogValueInnerCorner
            val bottom = if (index == values.lastIndex) PropertiesMetrics.DialogValueOuterCorner else PropertiesMetrics.DialogValueInnerCorner
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(colorScheme.surfaceContainerHighest, RoundedCornerShape(topStart = top, topEnd = top, bottomEnd = bottom, bottomStart = bottom))
                    .padding(horizontal = PropertiesMetrics.DialogValuePaddingHorizontal, vertical = PropertiesMetrics.DialogValuePaddingVertical),
                horizontalArrangement = Arrangement.spacedBy(PropertiesMetrics.DialogValuePaddingHorizontal),
            ) {
                Text(value.name, style = MaterialTheme.typography.bodyMedium, color = colorScheme.onSurfaceVariant, modifier = Modifier.width(PropertiesMetrics.DialogValueNameWidth), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(value.text, style = MaterialTheme.typography.bodyMedium, color = colorScheme.onSurface, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/**
 * "Choose a type" (spec "All types dialog"): a basic dialog with a search field and the whole list, Primitives (fixed
 * order) and Your types (alphabetical), each a segmented list of two-line rows; Cancel in a half-height actions strip.
 */
@Composable
internal fun ChooseTypeDialog(
    choices: List<TypeChoice>,
    selected: TypeChoiceKey?,
    onPick: (TypeChoiceKey) -> Unit,
    onDismiss: () -> Unit,
    inDialogWindow: Boolean = true,
) {
    val content = @Composable { ChooseTypeCard(choices, selected, onPick, onDismiss) }
    if (inDialogWindow) {
        Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            // The dialog gets its input apart from the window: its presses and keys decide focus-visible too.
            val modality = LocalInputModality.current
            Box(Modifier.trackInputModality(modality)) { content() }
        }
    } else {
        content()
    }
}

@Composable
private fun ChooseTypeCard(choices: List<TypeChoice>, selected: TypeChoiceKey?, onPick: (TypeChoiceKey) -> Unit, onDismiss: () -> Unit) {
    val colorScheme = MaterialTheme.colorScheme
    val searchState = rememberTextFieldState()
    val query = searchState.text.toString().trim()
    val matches = choices.filter { it.matches(query) || it.description.contains(query, ignoreCase = true) }
    val primitives = PropertyPrimitive.entries.mapNotNull { primitive -> matches.firstOrNull { it.key == TypeChoiceKey.Primitive(primitive) } }
    val types = matches.filter { !it.isPrimitive }.sortedBy { it.label.lowercase() }
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        withFrameNanos { }
        focusRequester.requestFocus()
    }
    val windowHeight = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() }
    val listMaxHeight = minOf(PropertiesMetrics.DialogListMaxHeight, windowHeight * PropertiesMetrics.DialogListMaxWindowFraction)
    Surface(
        color = colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(PropertiesMetrics.DialogCorner),
        shadowElevation = 6.dp,
        modifier = Modifier
            .padding(24.dp)
            .widthIn(min = PropertiesMetrics.DialogMinWidth, max = PropertiesMetrics.DialogMaxWidth)
            .testTag(PropertiesTestTags.CHOOSE_TYPE_DIALOG),
    ) {
        Column(
            Modifier.padding(
                start = PropertiesMetrics.DialogPadding,
                end = PropertiesMetrics.DialogPadding,
                top = PropertiesMetrics.DialogPadding,
                bottom = PropertiesMetrics.CompactActionsGap,
            ),
        ) {
            Text("Choose a type", style = MaterialTheme.typography.appTitle, color = colorScheme.onSurface)
            Spacer(Modifier.height(PropertiesMetrics.DialogHeadlineBottom))
            BasicTextField(
                state = searchState,
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = colorScheme.onSurface),
                cursorBrush = SolidColor(colorScheme.primary),
                lineLimits = TextFieldLineLimits.SingleLine,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(PropertiesMetrics.DialogSearchHeight)
                    .focusRequester(focusRequester)
                    .onPreviewKeyEvent { event ->
                        if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when (event.key) {
                            Key.Enter, Key.NumPadEnter -> {
                                (primitives + types).firstOrNull()?.let { onPick(it.key) }
                                true
                            }
                            Key.Escape -> {
                                onDismiss()
                                true
                            }
                            else -> false
                        }
                    },
                decorator = { innerTextField ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .background(colorScheme.surfaceContainerHighest, RoundedCornerShape(PropertiesMetrics.DialogSearchHeight / 2))
                            .padding(horizontal = PropertiesMetrics.DialogSearchPadding),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(PropertiesMetrics.DialogSearchGap),
                    ) {
                        Icon(PropertySymbols.Search, null, tint = colorScheme.onSurfaceVariant, modifier = Modifier.size(24.dp))
                        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                            if (searchState.text.isEmpty()) {
                                Text("Search primitives and types", style = MaterialTheme.typography.bodyLarge, color = colorScheme.onSurfaceVariant)
                            }
                            innerTextField()
                        }
                    }
                },
            )
            Spacer(Modifier.height(PropertiesMetrics.DialogSearchBottom))
            val listState = rememberLazyListState()
            Box(Modifier.fillMaxWidth()) {
                LazyColumn(state = listState, modifier = Modifier.fillMaxWidth().heightIn(max = listMaxHeight)) {
                    if (primitives.isEmpty() && types.isEmpty()) {
                        item {
                            Text(
                                "No type matches “$query”",
                                style = MaterialTheme.typography.bodyMedium,
                                color = colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                            )
                        }
                    }
                    choiceGroup("Primitives", primitives, selected, onPick)
                    choiceGroup("Your types", types, selected, onPick)
                }
                // Over the list, its thumb 4 dp into the dialog's padding (the reference's thumb at right: -6px).
                SearchScrollbar(
                    listState = listState,
                    thumbColor = colorScheme.onSurface,
                    trackTopInset = PropertiesMetrics.DialogScrollbarInset,
                    trackBottomInset = PropertiesMetrics.DialogScrollbarInset,
                    modifier = Modifier.matchParentSize().offset(x = 10.dp),
                )
            }
            Row(Modifier.fillMaxWidth().padding(top = PropertiesMetrics.CompactActionsGap), horizontalArrangement = Arrangement.End) {
                PropertiesTextButton("Cancel", onClick = onDismiss, height = PropertiesMetrics.CompactButtonHeight)
            }
        }
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.choiceGroup(
    title: String,
    group: List<TypeChoice>,
    selected: TypeChoiceKey?,
    onPick: (TypeChoiceKey) -> Unit,
) {
    if (group.isEmpty()) return
    item(key = "head-$title") {
        Text(
            title,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(
                start = PropertiesMetrics.DialogGroupHeadStart,
                end = PropertiesMetrics.DialogGroupHeadStart,
                top = PropertiesMetrics.DialogGroupHeadTop,
                bottom = PropertiesMetrics.DialogGroupHeadBottom,
            ),
        )
    }
    group.forEachIndexed { index, choice ->
        item(key = choice.key.toString()) {
            val top = if (index == 0) PropertiesMetrics.RowOuterCorner else PropertiesMetrics.RowInnerCorner
            val bottom = if (index == group.lastIndex) PropertiesMetrics.RowOuterCorner else PropertiesMetrics.RowInnerCorner
            ChoiceRow(
                choice,
                isSelected = choice.key == selected,
                shape = RoundedCornerShape(topStart = top, topEnd = top, bottomEnd = bottom, bottomStart = bottom),
                modifier = Modifier.padding(bottom = if (index == group.lastIndex) 0.dp else PropertiesMetrics.RowGap),
                onClick = { onPick(choice.key) },
            )
        }
    }
}

@Composable
private fun ChoiceRow(choice: TypeChoice, isSelected: Boolean, shape: RoundedCornerShape, modifier: Modifier, onClick: () -> Unit) {
    val colorScheme = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val container = if (isSelected) colorScheme.secondaryContainer else colorScheme.surfaceContainerHighest
    val content = if (isSelected) colorScheme.onSecondaryContainer else colorScheme.onSurface
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = PropertiesMetrics.DialogRowMinHeight)
            .background(container, shape)
            .hoverLayer(interactionSource, shape)
            .focusRing(interactionSource, shape)
            .clickable(interactionSource, indication = null, role = Role.Button, onClick = onClick)
            .padding(horizontal = PropertiesMetrics.DialogRowPaddingHorizontal, vertical = PropertiesMetrics.DialogRowPaddingVertical),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(PropertiesMetrics.DialogRowGap),
    ) {
        Icon(choice.icon.vector(), null, tint = colorScheme.onSurfaceVariant, modifier = Modifier.size(24.dp))
        Column(Modifier.weight(1f)) {
            Text(choice.label, style = MaterialTheme.typography.bodyLarge, color = content, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (choice.description.isNotEmpty()) {
                Text(
                    choice.description,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (isSelected) content else colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
