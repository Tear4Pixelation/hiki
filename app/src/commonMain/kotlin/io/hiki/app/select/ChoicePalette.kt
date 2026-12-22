package io.hiki.app.select

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.MaterialSymbols
import io.hiki.app.icons.PropertySymbols
import io.hiki.app.icons.SelectSymbols
import io.hiki.app.ui.menu.HikiMenu
import io.hiki.app.ui.menu.HikiMenuColors
import io.hiki.app.ui.menu.HikiMenuContent
import io.hiki.app.ui.menu.HikiMenuDefaults
import io.hiki.app.ui.menu.HikiMenuFieldDecoration
import io.hiki.app.ui.menu.HikiMenuScope
import io.hiki.core.properties.ChoiceColors

/**
 * The colour palette (ui-select.md "Colour palette"): the M3 Expressive vertical menu (vibrant by default) with the
 * swatch grid ("No colour", the presets, recent custom colours) and "Custom colour…", which opens the hue slider with
 * its preview circle, the hex field and the light / dark pair. Place it in the same Box as the colour circle.
 * [onPick] gets a preset name, `#rrggbb` or null.
 */
@Composable
fun ChoicePalette(expanded: Boolean, choiceLabel: String, current: String?, onPick: (String?) -> Unit, onDismiss: () -> Unit) {
    var customOpen by remember(expanded) { mutableStateOf(false) }
    val asSheet = rememberPickersAsSheets()
    val hueState = if (customOpen) rememberCustomHueState(current) else null
    val content: HikiMenuScope.() -> Unit = {
        group {
            custom { colors -> Swatches(choiceLabel, current, colors, onPick, fillWidth = asSheet) }
        }
        group {
            item(
                "Custom colour…",
                onClick = { customOpen = !customOpen },
                leadingIcon = { Icon(MaterialSymbols.Palette, null) },
                trailingText = current?.takeIf(ChoiceColors::isCustom),
                selected = customOpen,
                modifier = Modifier.testTag(SelectTestTags.CUSTOM_COLOR),
            )
            if (hueState != null) custom { colors -> CustomHuePanel(hueState, colors, fillWidth = asSheet) }
        }
        if (hueState != null) {
            // The hex field is a segment of its own (a stadium), Cancel / Apply the last segment.
            field { colors -> CustomHexField(hueState, colors, onApply = onPick) }
            group { custom { colors -> CustomHueActions(hueState, colors, onApply = onPick, onCancel = onDismiss, fillWidth = asSheet) } }
        }
    }
    if (!asSheet) {
        HikiMenu(expanded = expanded, onDismissRequest = onDismiss, modifier = Modifier.testTag(SelectTestTags.PALETTE), arrowKeysMoveFocus = false, content = content)
    } else if (expanded) {
        // Phones: a bottom sheet in the menu's colours (ui-select.md "Colour palette"), the same groups.
        ChoiceBottomSheet(containerColor = HikiMenuDefaults.colors().groupContainer, onDismiss = onDismiss) {
            BoxWithConstraints(Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, bottom = 16.dp), contentAlignment = Alignment.TopCenter) {
                HikiMenuContent(
                    modifier = Modifier.testTag(SelectTestTags.PALETTE),
                    arrowKeysMoveFocus = false,
                    width = maxWidth.coerceAtMost(PaletteSheetMaxWidth),
                    content = content,
                )
            }
        }
    }
}

private val PaletteSheetMaxWidth = 416.dp

/** A 272 dp panel in the popup menu; the full width of the sheet on phones. */
private fun Modifier.paletteWidth(fillWidth: Boolean): Modifier = if (fillWidth) fillMaxWidth() else width(272.dp)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Swatches(choiceLabel: String, current: String?, colors: HikiMenuColors, onPick: (String?) -> Unit, fillWidth: Boolean) {
    val recents = rememberChoiceRecents()
    Column(Modifier.paletteWidth(fillWidth).padding(bottom = 4.dp)) {
        Text(
            "Colour of “$choiceLabel”",
            style = MaterialTheme.typography.labelMedium,
            color = colors.itemText.copy(alpha = 0.8f),
            modifier = Modifier.padding(start = 12.dp, top = 8.dp, bottom = 4.dp),
        )
        FlowRow(Modifier.padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), maxItemsInEachRow = 6) {
            Swatch(null, current == null, colors, onPick)
            for (preset in ChoiceColors.PRESETS) Swatch(preset, current == preset, colors, onPick)
        }
        val customs = (listOfNotNull(current?.takeIf(ChoiceColors::isCustom)) + recents.recentColors).distinct().take(6)
        if (customs.isNotEmpty()) {
            Text("Custom", style = MaterialTheme.typography.labelMedium, color = colors.itemText.copy(alpha = 0.8f), modifier = Modifier.padding(start = 12.dp, top = 4.dp, bottom = 4.dp))
            FlowRow(Modifier.padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                for (custom in customs) Swatch(custom, current == custom, colors, onPick)
            }
        }
    }
}

/** A 40 dp target with a 28 dp swatch in the dot tone; it morphs to 10 dp corners on hover and when current (with a 2 dp ring and a check). */
@Composable
private fun Swatch(color: String?, isCurrent: Boolean, colors: HikiMenuColors, onPick: (String?) -> Unit) {
    val tones = rememberChoiceTones(color)
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val shape = if (isCurrent || hovered) RoundedCornerShape(10.dp) else CircleShape
    val fill = if (tones.neutral) MaterialTheme.colorScheme.surfaceContainerHighest else tones.dot
    Box(
        Modifier
            .size(40.dp)
            .hoverable(interactionSource)
            .clickable(interactionSource, indication = null, role = Role.RadioButton) { onPick(color) }
            .semantics {
                contentDescription = colorName(color)
                selected = isCurrent
            }
            .testTag(SelectTestTags.swatch(color)),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(28.dp)
                .then(if (isCurrent) Modifier.border(2.dp, colors.itemText, shape).padding(3.dp) else Modifier)
                .background(fill, shape),
            contentAlignment = Alignment.Center,
        ) {
            when {
                isCurrent -> Icon(PropertySymbols.Check, null, tint = if (tones.neutral) MaterialTheme.colorScheme.onSurfaceVariant else Color.White, modifier = Modifier.size(16.dp))
                color == null -> Icon(SelectSymbols.FormatColorReset, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
            }
        }
    }
}

/**
 * "Custom colour…" (ui-select.md, user decision 2026-11-24): the hue, the typed hex and the colour they give, shared by
 * its three parts: the Hue slider with its preview circle ([CustomHuePanel]), the hex field with the light / dark pair
 * (a field segment of its own, [CustomHexField]) and Cancel / Apply ([CustomHueActions]).
 */
private class CustomHueState(initialHue: Double, val recents: ChoiceRecents) {
    var hue by mutableDoubleStateOf(initialHue)
    val hexState = TextFieldState(customColorForHue(initialHue))
    var typing by mutableStateOf(false)

    /** The colour the slider gives. */
    val hex: String get() = customColorForHue(hue)

    /** The typed colour when it is a valid `#rrggbb`, else the slider's. */
    val applied: String get() = hexState.text.toString().trim().lowercase().takeIf(ChoiceColors::isCustom) ?: hex

    fun apply(onApply: (String) -> Unit) {
        val color = applied
        recents.colorUsed(color)
        onApply(color)
    }
}

/** A [CustomHueState] for [current]; the slider writes the field, a valid typed colour moves the slider. */
@Composable
private fun rememberCustomHueState(current: String?): CustomHueState {
    val recents = rememberChoiceRecents()
    val state = remember { CustomHueState(hueOf(current) ?: 255.0, recents) }
    val hex = state.hex
    LaunchedEffect(hex) { if (!state.typing) state.hexState.setTextAndPlaceCursorAtEnd(hex) }
    LaunchedEffect(Unit) {
        snapshotFlow { state.hexState.text.toString().trim().lowercase() }.collect { typed ->
            if (ChoiceColors.isCustom(typed) && typed != customColorForHue(state.hue)) {
                state.typing = true
                state.hue = hueOf(typed) ?: state.hue
                state.typing = false
            }
        }
    }
    return state
}

/** The Hue slider with 12 dp above and below it and a 32 dp preview circle of the chosen colour beside it. */
@Composable
private fun CustomHuePanel(state: CustomHueState, colors: HikiMenuColors, fillWidth: Boolean) {
    val scheme = MaterialTheme.colorScheme
    Column(Modifier.paletteWidth(fillWidth).padding(horizontal = 8.dp, vertical = 4.dp)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
            Text("Hue", style = MaterialTheme.typography.labelMedium, color = colors.itemText.copy(alpha = 0.85f), modifier = Modifier.weight(1f))
            Text("${state.hue.toInt()}°", style = MaterialTheme.typography.labelMedium, color = colors.itemText.copy(alpha = 0.85f))
        }
        Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            HueSlider(state.hue, colors, onHue = { state.hue = it }, modifier = Modifier.weight(1f))
            val preview = choiceTones(state.applied, scheme)
            Box(Modifier.size(32.dp).background(preview.dot, CircleShape).border(1.dp, colors.itemText.copy(alpha = 0.16f), CircleShape))
        }
    }
}

/**
 * The hex field as a field segment's content ([colors] its field colours): `#` where the items' icons are, the hex in
 * monospace, the light / dark pair (the chip as it will look in each theme) at the end. Enter applies.
 */
@Composable
private fun CustomHexField(state: CustomHueState, colors: HikiMenuColors, onApply: (String) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val applied = state.applied
    BasicTextField(
        state = state.hexState,
        textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.itemText, fontFamily = FontFamily.Monospace),
        cursorBrush = SolidColor(colors.itemText),
        lineLimits = TextFieldLineLimits.SingleLine,
        modifier = Modifier
            .fillMaxWidth()
            .semantics { contentDescription = "Hex colour" }
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && (event.key == Key.Enter || event.key == Key.NumPadEnter)) {
                    state.apply(onApply)
                    true
                } else {
                    false
                }
            },
        decorator = { innerTextField ->
            HikiMenuFieldDecoration(
                colors = colors,
                isEmpty = state.hexState.text.isEmpty(),
                placeholder = "#rrggbb",
                leadingIcon = MaterialSymbols.Palette,
                innerTextField = innerTextField,
                trailing = {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for ((label, surface) in listOf("Light" to Color.White, "Dark" to Color.Black)) {
                            val tones = choiceTones(applied, scheme.copy(surface = surface))
                            Box(Modifier.height(28.dp).background(tones.container, RoundedCornerShape(8.dp)).padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
                                Text(label, style = MaterialTheme.typography.labelMedium, color = tones.content)
                            }
                        }
                    }
                },
            )
        },
    )
}

/** Cancel / Apply, at the end of their own segment. */
@Composable
private fun CustomHueActions(state: CustomHueState, colors: HikiMenuColors, onApply: (String) -> Unit, onCancel: () -> Unit, fillWidth: Boolean) {
    Row(Modifier.paletteWidth(fillWidth).padding(horizontal = 8.dp, vertical = 4.dp), horizontalArrangement = Arrangement.End) {
        Text(
            "Cancel",
            style = MaterialTheme.typography.labelLarge,
            color = colors.itemText,
            modifier = Modifier.clickable(role = Role.Button, onClick = onCancel).padding(horizontal = 16.dp, vertical = 10.dp),
        )
        Text(
            "Apply",
            style = MaterialTheme.typography.labelLarge,
            color = colors.groupContainer,
            modifier = Modifier
                .background(colors.itemText, RoundedCornerShape(20.dp))
                .clickable(role = Role.Button) { state.apply(onApply) }
                .padding(horizontal = 16.dp, vertical = 10.dp),
        )
    }
}

/** 28 dp track painted with the hue circle; a 4 × 36 dp handle; click or drag sets the hue, ← / → move it by 5°. */
@Composable
private fun HueSlider(hue: Double, colors: HikiMenuColors, onHue: (Double) -> Unit, modifier: Modifier = Modifier) {
    val stops = remember { (0..12).map { hueTrackColor(it * 30.0) } }
    var widthPx by remember { mutableStateOf(1f) }
    fun at(x: Float) = (x / widthPx).coerceIn(0f, 1f) * 360.0
    Canvas(
        modifier
            .height(28.dp)
            .pointerInput(Unit) { detectTapGestures { onHue(at(it.x)) } }
            .pointerInput(Unit) { detectHorizontalDragGestures { change, _ -> change.consume(); onHue(at(change.position.x)) } }
            .focusable()
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (event.key) {
                    Key.DirectionRight -> onHue((hue + 5) % 360)
                    Key.DirectionLeft -> onHue((hue + 355) % 360)
                    else -> return@onPreviewKeyEvent false
                }
                true
            }
            .semantics { contentDescription = "Hue ${hue.toInt()} degrees" }
            .testTag(SelectTestTags.HUE_SLIDER),
    ) {
        widthPx = size.width
        drawRoundRect(Brush.horizontalGradient(stops), cornerRadius = CornerRadius(size.height / 2))
        val x = (hue / 360.0 * size.width).toFloat()
        val handle = Size(4.dp.toPx(), 36.dp.toPx())
        val top = (size.height - handle.height) / 2
        drawRoundRect(colors.groupContainer, Offset(x - handle.width / 2 - 2.dp.toPx(), top - 2.dp.toPx()), Size(handle.width + 4.dp.toPx(), handle.height + 4.dp.toPx()), CornerRadius(4.dp.toPx()))
        drawRoundRect(colors.itemText, Offset(x - handle.width / 2, top), handle, CornerRadius(2.dp.toPx()))
    }
}
