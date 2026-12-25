package io.hiki.app.settings

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.SearchSymbols
import io.hiki.app.identity.IdentityText
import io.hiki.app.identity.SegmentMetrics
import io.hiki.app.identity.paneItemTone
import io.hiki.app.identity.segmentShape
import io.hiki.app.platform.prefersReducedMotion
import io.hiki.app.platform.rememberScrollbarVisible
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

// ---------------------------------------------------------------------------------------------------------------
// Search on the page (ui-settings.md §3, alternative A): rows that match the query turn `tertiaryContainer`; a chosen
// result scrolls to the centre and pulses once (the state layer at 16 % for 600 ms, then a `fastEffectsSpec` fade).

/** The pulse request of a chosen search result; provided by the dialog. */
internal val LocalSettingHighlight = staticCompositionLocalOf<SettingHighlight?> { null }

/** The setting ids matching the search query (empty without a query); provided by the dialog. */
internal val LocalSettingMatches = staticCompositionLocalOf<Set<String>> { emptySet() }

/** The height of the page's scroll viewport in px, so a chosen row can be scrolled to its centre. */
internal val LocalSettingViewportHeight = staticCompositionLocalOf { 0 }

/** How long the pulse holds before it fades. */
internal const val PULSE_HOLD_MILLIS = 600L

/** True when [settingId] matches the search query. */
@Composable
internal fun isSettingMatched(settingId: String?): Boolean = settingId != null && settingId in LocalSettingMatches.current

/**
 * Marks the setting [settingId]: a chosen search result scrolls it to the centre of the page and pulses once over it
 * in [shape]. [tintWhenMatched] (for groups that don't draw their own match tone, e.g. the server page's) lays
 * `tertiaryContainer` at 50 % over it while it matches the query. Outside Settings it does nothing.
 */
@Composable
fun Modifier.settingAnchor(settingId: String, shape: Shape = RoundedCornerShape(SegmentMetrics.OuterCorner), tintWhenMatched: Boolean = true): Modifier {
    val highlight = LocalSettingHighlight.current
    val matched = tintWhenMatched && isSettingMatched(settingId)
    val viewportHeight = LocalSettingViewportHeight.current
    val requester = remember { BringIntoViewRequester() }
    val pulse = remember { Animatable(0f) }
    var height by remember { mutableStateOf(0) }
    val colors = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    val tint by animateColorAsState(if (matched) colors.tertiaryContainer.copy(alpha = 0.5f) else colors.tertiaryContainer.copy(alpha = 0f), motion.fastEffectsSpec())
    LaunchedEffect(highlight) {
        if (highlight?.settingId != settingId) return@LaunchedEffect
        // One frame for the page to lay out, then to the centre and the pulse.
        delay(32)
        launch {
            val extra = ((viewportHeight - height) / 2f).coerceAtLeast(0f)
            requester.bringIntoView(Rect(0f, -extra, 1f, height + extra))
        }
        pulse.snapTo(0.16f)
        delay(PULSE_HOLD_MILLIS)
        pulse.animateTo(0f, motion.fastEffectsSpec())
    }
    return this
        .onSizeChanged { height = it.height }
        .bringIntoViewRequester(requester)
        .semantics { if (highlight?.settingId == settingId) stateDescription = "Search result" }
        .drawWithContent {
            drawContent()
            val outline = shape.createOutline(size, layoutDirection, this)
            if (tint.alpha > 0f) drawOutline(outline, tint)
            val alpha = pulse.value
            if (alpha > 0f) drawOutline(outline, colors.onSurface.copy(alpha = alpha))
        }
        .testTag("setting-$settingId")
}

/**
 * One tone step up from the rows ([paneItemTone]): `surfaceContainer` on the light pane's `surfaceContainerLow` rows,
 * `surfaceContainerHigh` on the phone's `surfaceContainer` rows, `surfaceBright` on the dark pane's
 * `surfaceContainerHighest` rows. For a segment that sets something off from the rows (the text size preview).
 */
@Composable
internal fun raisedPaneItemTone(): Color {
    val colors = MaterialTheme.colorScheme
    return when (paneItemTone()) {
        colors.surfaceContainerLowest -> colors.surfaceContainerLow
        colors.surfaceContainerLow -> colors.surfaceContainer
        colors.surfaceContainer -> colors.surfaceContainerHigh
        colors.surfaceContainerHigh -> colors.surfaceContainerHighest
        else -> colors.surfaceBright
    }
}

/** The tone and content colour of a settings row: `tertiaryContainer` while it matches the search. */
@Composable
private fun rowColors(settingId: String?): Pair<Color, Color> {
    val colors = MaterialTheme.colorScheme
    val matched = isSettingMatched(settingId)
    val motion = MaterialTheme.motionScheme
    val tone by animateColorAsState(if (matched) colors.tertiaryContainer else paneItemTone(), motion.fastEffectsSpec())
    val content by animateColorAsState(if (matched) colors.onTertiaryContainer else colors.onSurface, motion.fastEffectsSpec())
    return tone to content
}

// ---------------------------------------------------------------------------------------------------------------
// Rows (ui-settings.md §1 "Rows"): no leading icon; headline 16/24, supporting 14/20 that wraps; 56 dp min.

@Composable
private fun RowText(headline: String, supporting: String?, contentColor: Color, enabled: Boolean = true, supportingIsError: Boolean = false) {
    Column(Modifier.alpha(if (enabled) 1f else 0.38f)) {
        Text(headline, style = IdentityText.headline(), color = contentColor)
        if (supporting != null) {
            Text(
                supporting,
                style = IdentityText.supporting(),
                color = when {
                    supportingIsError -> MaterialTheme.colorScheme.error
                    contentColor == MaterialTheme.colorScheme.onSurface -> MaterialTheme.colorScheme.onSurfaceVariant
                    else -> contentColor
                },
            )
        }
    }
}

/**
 * A row with [trailing] controls of its own, 8 dp apart; with [onClick] the whole row is a button. [endPadding] is 8 dp
 * when the last control is an icon button. [below] is a line of its own at the end (phones).
 */
@Composable
internal fun TrailingRow(
    index: Int,
    count: Int,
    headline: String,
    testTag: String,
    settingId: String? = null,
    supporting: String? = null,
    supportingIsError: Boolean = false,
    onClick: (() -> Unit)? = null,
    endPadding: Dp = 16.dp,
    minHeight: Dp = 56.dp,
    below: (@Composable () -> Unit)? = null,
    trailing: @Composable RowScope.() -> Unit,
) {
    val shape = segmentShape(index, count)
    val (tone, content) = rowColors(settingId)
    val row: @Composable () -> Unit = {
        Column(
            verticalArrangement = Arrangement.Center,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = minHeight)
                .clip(shape)
                .background(tone)
                .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
                .padding(start = 16.dp, end = endPadding, top = 8.dp, bottom = 8.dp)
                .testTag(testTag),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.weight(1f)) { RowText(headline, supporting, content, supportingIsError = supportingIsError) }
                androidx.compose.runtime.CompositionLocalProvider(
                    androidx.compose.material3.LocalContentColor provides if (content == MaterialTheme.colorScheme.onSurface) MaterialTheme.colorScheme.onSurfaceVariant else content,
                ) { trailing() }
            }
            if (below != null) Box(Modifier.align(Alignment.End).padding(top = 4.dp, end = 16.dp - endPadding)) { below() }
        }
    }
    if (settingId != null) AnchorBox(settingId, shape, row) else row()
}

/** A row with a trailing M3 switch (52 × 32, check icon when on); the whole row toggles it. */
@Composable
internal fun SwitchRow(
    settingId: String,
    index: Int,
    count: Int,
    headline: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    testTag: String,
    supporting: String? = null,
    enabled: Boolean = true,
) {
    val shape = segmentShape(index, count)
    val (tone, content) = rowColors(settingId)
    AnchorBox(settingId, shape) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .clip(shape)
                .background(tone)
                .then(if (enabled) Modifier.clickable(role = Role.Switch) { onCheckedChange(!checked) } else Modifier)
                .semantics { stateDescription = if (checked) "On" else "Off" }
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .testTag(testTag),
        ) {
            Box(Modifier.weight(1f)) { RowText(headline, supporting, content, enabled) }
            Spacer(Modifier.width(16.dp))
            Switch(
                checked = checked,
                onCheckedChange = if (enabled) onCheckedChange else null,
                enabled = enabled,
                thumbContent = if (checked) {
                    { Icon(SearchSymbols.Check, contentDescription = null, modifier = Modifier.size(SwitchDefaults.IconSize)) }
                } else {
                    null
                },
                modifier = Modifier.testTag("$testTag-switch"),
            )
        }
    }
}

/**
 * A row with a connected button group of [options] (ui-admin.md "Connected button group": 40 dp, 2 dp gaps, 8 dp inner
 * corners, the selected one fully round in `secondary`): trailing on wide rows, below the headline with equal segments
 * when the row is narrower than headline + group + 24 dp (always on phones).
 */
@Composable
internal fun <Option> ChoiceRow(
    settingId: String,
    index: Int,
    count: Int,
    headline: String,
    options: List<Option>,
    selected: Option,
    label: (Option) -> String,
    onSelect: (Option) -> Unit,
    testTag: String,
    supporting: String? = null,
    below: (@Composable () -> Unit)? = null,
) {
    val shape = segmentShape(index, count)
    val (tone, content) = rowColors(settingId)
    val colors = MaterialTheme.colorScheme
    AnchorBox(settingId, shape) {
        BoxWithConstraints(
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(tone)
                .testTag(testTag),
        ) {
            // The group's width: about 96 dp per option (label and padding); below the headline when they don't fit.
            val stacked = maxWidth < 32.dp + 200.dp + 24.dp + 96.dp * options.size
            val group: @Composable RowScope.() -> Unit = {
                options.forEachIndexed { optionIndex, option ->
                    val isSelected = option == selected
                    ToggleButton(
                        checked = isSelected,
                        onCheckedChange = { onSelect(option) },
                        shapes = when (optionIndex) {
                            0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                            options.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                            else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                        },
                        colors = ToggleButtonDefaults.colors(
                            // A step off the row's tone in both themes (dark rows are surfaceContainerHighest themselves).
                            containerColor = if (io.hiki.app.identity.isDarkScheme()) colors.surfaceBright else colors.surfaceContainerHighest,
                            contentColor = colors.onSurfaceVariant,
                            checkedContainerColor = colors.secondary,
                            checkedContentColor = colors.onSecondary,
                        ),
                        modifier = Modifier
                            .then(if (stacked) Modifier.weight(1f) else Modifier)
                            .semantics { role = Role.RadioButton }
                            .testTag("$testTag-${label(option).lowercase().replace(' ', '-')}"),
                    ) {
                        Text(label(option), maxLines = 1)
                    }
                }
            }
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                if (stacked) {
                    RowText(headline, supporting, content)
                    Spacer(Modifier.size(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(SegmentMetrics.Gap), modifier = Modifier.fillMaxWidth(), content = group)
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) { RowText(headline, supporting, content) }
                        Spacer(Modifier.width(24.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(SegmentMetrics.Gap), content = group)
                    }
                }
                below?.invoke()
            }
        }
    }
}

/**
 * A row with a menu field (ui-settings.md §1 "Menu field", for longer lists: date formats): the current value (14 sp
 * medium, `onSurfaceVariant`) and `arrow_drop_down` trailing; the whole row opens a [io.hiki.app.ui.menu.HikiMenu]
 * under the value with the current option checked.
 */
@Composable
internal fun <Option> MenuRow(
    settingId: String,
    index: Int,
    count: Int,
    headline: String,
    options: List<Option>,
    selected: Option,
    label: (Option) -> String,
    onSelect: (Option) -> Unit,
    testTag: String,
    supporting: String? = null,
    /** The value as the field shows it (default: [label] of [selected]). */
    valueText: String = label(selected),
) {
    val shape = segmentShape(index, count)
    val (tone, content) = rowColors(settingId)
    var open by remember { mutableStateOf(false) }
    AnchorBox(settingId, shape) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .clip(shape)
                .background(tone)
                .clickable(role = Role.DropdownList) { open = true }
                .semantics { stateDescription = valueText }
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .testTag(testTag),
        ) {
            Box(Modifier.weight(1f)) { RowText(headline, supporting, content) }
            Spacer(Modifier.width(16.dp))
            MenuField(options, selected, label, onSelect, testTag, open, onOpenChange = { open = it }, valueText = valueText)
        }
    }
}

/** The value and arrow of a menu field with its menu; [modifier] makes it a button where the row isn't one. */
@Composable
internal fun <Option> MenuField(
    options: List<Option>,
    selected: Option,
    label: (Option) -> String,
    onSelect: (Option) -> Unit,
    testTag: String,
    open: Boolean,
    onOpenChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    valueText: String = label(selected),
) {
    Box {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = modifier.heightIn(min = 40.dp).padding(start = 12.dp, end = 8.dp)) {
            Text(
                valueText,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                modifier = Modifier.testTag("$testTag-value"),
            )
            Icon(io.hiki.app.icons.PropertySymbols.ArrowDropDown, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 4.dp).size(24.dp))
        }
        io.hiki.app.ui.menu.HikiMenu(expanded = open, onDismissRequest = { onOpenChange(false) }) {
            group {
                options.forEachIndexed { optionIndex, option ->
                    item(
                        text = label(option),
                        selected = option == selected,
                        onClick = {
                            onOpenChange(false)
                            if (option != selected) onSelect(option)
                        },
                        modifier = Modifier.testTag("$testTag-option-$optionIndex"),
                    )
                }
            }
        }
    }
}

/** The search anchor of a row on a node of its own (its tag and state don't merge with the row's). */
@Composable
private fun AnchorBox(settingId: String, shape: Shape, content: @Composable () -> Unit) {
    Box(Modifier.fillMaxWidth().settingAnchor(settingId, shape, tintWhenMatched = false)) { content() }
}

// ---------------------------------------------------------------------------------------------------------------
// Overlay scrollbar (ui-admin.md "Scrollbars"): no reserved space; a 6 dp round thumb in `outline` (`onSurfaceVariant`
// while hovered or dragged) that shows only while scrolling and while the pointer is over or drags the thumb, and
// fades out after the shared delay (platform/Scrollbar.kt).

/** The thumb of [state] over the trailing edge of its scroll area; place it in a Box over the scrolling content. */
@Composable
internal fun OverlayScrollbar(
    state: ScrollState,
    modifier: Modifier = Modifier,
    /** Free space above and below the track (the pane's 20 dp). */
    trackInset: Dp = 0.dp,
) {
    if (state.maxValue <= 0 || state.maxValue == Int.MAX_VALUE) return
    val interactionSource = remember { MutableInteractionSource() }
    val thumbHovered by interactionSource.collectIsHoveredAsState()
    var dragging by remember { mutableStateOf(false) }
    val shown = rememberScrollbarVisible(state.value, engaged = dragging || thumbHovered)
    val alpha by animateFloatAsState(if (shown) 1f else 0f, MaterialTheme.motionScheme.fastEffectsSpec())
    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    BoxWithConstraints(modifier.fillMaxHeight().width(6.dp).padding(vertical = trackInset)) {
        val trackPx = with(density) { maxHeight.toPx() }
        val contentPx = trackPx + state.maxValue
        val thumbPx = (trackPx * trackPx / contentPx).coerceAtLeast(with(density) { 24.dp.toPx() }).coerceAtMost(trackPx)
        // No scroll range (content fits, or not measured yet): the thumb rests at the top instead of 0 / 0.
        val thumbOffset = if (state.maxValue > 0 && state.maxValue != Int.MAX_VALUE) (trackPx - thumbPx) * state.value / state.maxValue else 0f
        Box(
            Modifier
                .offset { IntOffset(0, thumbOffset.roundToInt()) }
                .size(6.dp, with(density) { thumbPx.toDp() })
                .graphicsLayer { this.alpha = if (prefersReducedMotion()) (if (shown) 1f else 0f) else alpha }
                .clip(CircleShape)
                .background(if (thumbHovered || dragging) colors.onSurfaceVariant else colors.outline)
                .hoverable(interactionSource)
                .pointerInput(state) {
                    detectVerticalDragGestures(
                        onDragStart = { dragging = true },
                        onDragEnd = { dragging = false },
                        onDragCancel = { dragging = false },
                    ) { change, dragAmount ->
                        change.consume()
                        val scrollPerPx = state.maxValue / (trackPx - thumbPx).coerceAtLeast(1f)
                        scope.launch { state.scrollBy(dragAmount * scrollPerPx) }
                    }
                }
                .testTag("settings-scrollbar-thumb"),
        )
    }
}
