package io.hiki.app.properties

import io.hiki.app.ui.ClaimEditorKeys
import io.hiki.app.ui.LocalInputModality
import io.hiki.app.ui.trackInputModality
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import io.hiki.app.icons.PropertySymbols
import io.hiki.app.platform.localToday

/** Test tag of the date picker. */
const val DATE_PICKER_TAG = "properties-date-picker"

/**
 * The docked date picker (spec "Values", Date): `surfaceContainerHigh`, 16 dp corners, Monday first, today outlined in
 * `primary`, the selection filled `primary`; Set empty (if allowed), Today, Cancel. Opens below its anchor (4 dp gap),
 * above it when there is no room. [onPick] gets null for "Set empty".
 */
@Composable
internal fun DockedDatePicker(
    selected: CalendarDate?,
    allowsEmpty: Boolean,
    onPick: (CalendarDate?) -> Unit,
    onDismiss: () -> Unit,
    today: CalendarDate = remember { localToday() },
    /** Database conditions (ui-databases.md "Query column"): "Today (relative)" instead of Today. */
    onRelativeToday: (() -> Unit)? = null,
    /** A date property's value with a Hiki server (review round 1): the Remind me row under the month. */
    remind: DatePickerRemind? = null,
) {
    val gap = with(LocalDensity.current) { PropertiesMetrics.PopupGap.roundToPx() }
    ClaimEditorKeys()
    Popup(
        popupPositionProvider = remember(gap) { BelowAnchorWithGap(gap) },
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true),
    ) {
        // A popup gets its input apart from the window: its presses and keys decide focus-visible too.
        Box(Modifier.trackInputModality(LocalInputModality.current)) { DatePickerCard(selected, allowsEmpty, onPick, onDismiss, today, onRelativeToday, remind) }
    }
}

/**
 * The date picker's Remind me row (review round 1): a checkbox that makes the value a reminder for this user (09:00 on
 * that day in their zone, or the value's time); [enabled] false (no date yet) shows it disabled with [hint].
 */
class DatePickerRemind(val on: Boolean, val enabled: Boolean, val hint: String?, val onChange: (Boolean) -> Unit)

/** Test tag of the date picker's Remind me checkbox. */
const val DATE_PICKER_REMIND_TAG = "date-picker-remind"


/** The picker's card, without its popup (screenshots). */
@Composable
internal fun DatePickerCard(
    selected: CalendarDate?,
    allowsEmpty: Boolean,
    onPick: (CalendarDate?) -> Unit,
    onDismiss: () -> Unit,
    today: CalendarDate,
    onRelativeToday: (() -> Unit)? = null,
    remind: DatePickerRemind? = null,
) {
    val colorScheme = MaterialTheme.colorScheme
    val start = selected ?: today
    var month by remember { mutableStateOf(CalendarMonth(start.year, start.month)) }
    Surface(
        color = colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(PropertiesMetrics.PickerCorner),
        shadowElevation = PropertiesMetrics.PickerElevation,
        modifier = Modifier.width(PropertiesMetrics.PickerWidth).testTag(DATE_PICKER_TAG),
    ) {
        Column(
            Modifier.padding(
                start = PropertiesMetrics.PickerPaddingHorizontal,
                end = PropertiesMetrics.PickerPaddingHorizontal,
                top = PropertiesMetrics.PickerPaddingTop,
                bottom = PropertiesMetrics.PickerPaddingBottom,
            ),
        ) {
            Row(
                Modifier.fillMaxWidth().height(PropertiesMetrics.PickerHeadHeight).padding(start = PropertiesMetrics.PickerHeadPaddingStart),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(month.title, style = MaterialTheme.typography.labelLarge, color = colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                SmallIconButton(PropertySymbols.ChevronLeft, "Previous month", { month = month.plusMonths(-1) }, 40.dp, 24.dp, colorScheme.onSurfaceVariant)
                SmallIconButton(PropertySymbols.ChevronRight, "Next month", { month = month.plusMonths(1) }, 40.dp, 24.dp, colorScheme.onSurfaceVariant)
            }
            Column(verticalArrangement = Arrangement.spacedBy(PropertiesMetrics.PickerRowGap)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    for (letter in WeekdayLetters) {
                        Box(Modifier.size(PropertiesMetrics.PickerCell), contentAlignment = Alignment.Center) {
                            Text(letter, style = MaterialTheme.typography.bodyMedium, color = colorScheme.onSurface)
                        }
                    }
                }
                val cells = List(month.leadingBlanks) { null } + (1..month.dayCount).map { CalendarDate(month.year, month.month, it) }
                for (week in cells.chunked(7)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        for (index in 0 until 7) {
                            val date = week.getOrNull(index)
                            if (date == null) {
                                Spacer(Modifier.size(PropertiesMetrics.PickerCell))
                            } else {
                                DayCell(date, isSelected = date == selected, isToday = date == today, onClick = { onPick(date) })
                            }
                        }
                    }
                }
            }
            if (remind != null) RemindRow(remind)
            Row(
                Modifier.fillMaxWidth().padding(top = PropertiesMetrics.PickerFootTop),
                horizontalArrangement = Arrangement.spacedBy(PropertiesMetrics.PickerFootGap),
            ) {
                if (allowsEmpty) PropertiesTextButton("Set empty", onClick = { onPick(null) })
                Spacer(Modifier.weight(1f))
                if (onRelativeToday != null) {
                    PropertiesTextButton("Today (relative)", onClick = onRelativeToday)
                } else {
                    PropertiesTextButton("Today", onClick = { onPick(today) })
                }
                PropertiesTextButton("Cancel", onClick = onDismiss)
            }
        }
    }
}

/** "Remind me" with an M3 checkbox, as a menu row (rounded, the menu's padding); the whole row toggles. */
@Composable
private fun RemindRow(remind: DatePickerRemind) {
    val colorScheme = MaterialTheme.colorScheme
    val disabled = colorScheme.onSurface.copy(alpha = 0.38f)
    Row(
        Modifier
            .fillMaxWidth()
            .padding(top = 8.dp)
            .clip(RoundedCornerShape(io.hiki.app.ui.menu.HikiMenuDefaults.ItemEndCorner))
            .clickable(enabled = remind.enabled, role = Role.Checkbox) { remind.onChange(!remind.on) }
            .padding(start = io.hiki.app.ui.menu.HikiMenuDefaults.ItemHorizontalPadding, end = 4.dp)
            .height(io.hiki.app.ui.menu.HikiMenuDefaults.ItemHeight),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(io.hiki.app.icons.ReminderSymbols.Alarm, null, Modifier.size(io.hiki.app.ui.menu.HikiMenuDefaults.IconSize), tint = if (remind.enabled) colorScheme.onSurfaceVariant else disabled)
        Spacer(Modifier.width(io.hiki.app.ui.menu.HikiMenuDefaults.IconLabelGap + 4.dp))
        Column(Modifier.weight(1f)) {
            Text("Remind me", style = MaterialTheme.typography.bodyLarge, color = if (remind.enabled) colorScheme.onSurface else disabled)
            remind.hint?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = colorScheme.onSurfaceVariant) }
        }
        androidx.compose.material3.Checkbox(checked = remind.on, onCheckedChange = { remind.onChange(it) }, enabled = remind.enabled, modifier = Modifier.testTag(DATE_PICKER_REMIND_TAG))
    }
}

@Composable
private fun DayCell(date: CalendarDate, isSelected: Boolean, isToday: Boolean, onClick: () -> Unit) {
    val colorScheme = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val textColor = when {
        isSelected -> colorScheme.onPrimary
        isToday -> colorScheme.primary
        else -> colorScheme.onSurface
    }
    Box(
        Modifier
            .size(PropertiesMetrics.PickerCell)
            .then(if (isSelected) Modifier.background(colorScheme.primary, CircleShape) else Modifier)
            .then(if (isToday && !isSelected) Modifier.border(PropertiesMetrics.PickerTodayRing, colorScheme.primary, CircleShape) else Modifier)
            .hoverLayer(interactionSource, CircleShape, color = if (isSelected) colorScheme.onPrimary else colorScheme.onSurface)
            .clickable(interactionSource, indication = null, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(date.day.toString(), style = MaterialTheme.typography.bodyMedium, color = textColor)
    }
}

private val WeekdayLetters = listOf("M", "T", "W", "T", "F", "S", "S")


/** Below the anchor with a gap, start-aligned; above it when it doesn't fit; kept inside the window. */
internal class BelowAnchorWithGap(private val gap: Int) : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset {
        val startX = if (layoutDirection == LayoutDirection.Ltr) anchorBounds.left else anchorBounds.right - popupContentSize.width
        val maxX = (windowSize.width - popupContentSize.width).coerceAtLeast(0)
        val below = anchorBounds.bottom + gap
        val above = anchorBounds.top - gap - popupContentSize.height
        val y = when {
            below + popupContentSize.height <= windowSize.height -> below
            above >= 0 -> above
            else -> (windowSize.height - popupContentSize.height).coerceAtLeast(0)
        }
        return IntOffset(startX.coerceIn(0, maxX), y)
    }
}

/** M3 text button as in the reference (`.text-button`): [height] high, 12 dp padding, `primary` Label Large, hover 8 %. */
@Composable
internal fun PropertiesTextButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: androidx.compose.ui.graphics.vector.ImageVector? = null,
    height: androidx.compose.ui.unit.Dp = PropertiesMetrics.TextButtonHeight,
    color: Color = MaterialTheme.colorScheme.primary,
    /** Disabled: `onSurface` at 38 %, no hover, not clickable. */
    enabled: Boolean = true,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(height / 2)
    @Suppress("NAME_SHADOWING")
    val color = if (enabled) color else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
    Row(
        modifier
            .height(height)
            .then(if (enabled) Modifier.hoverLayer(interactionSource, shape, color = color) else Modifier)
            .focusRing(interactionSource, shape)
            .clickable(interactionSource, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = PropertiesMetrics.TextButtonPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(PropertiesMetrics.TextButtonIconGap),
    ) {
        if (icon != null) androidx.compose.material3.Icon(icon, null, tint = color, modifier = Modifier.size(PropertiesMetrics.TextButtonIcon))
        Text(text, style = MaterialTheme.typography.labelLarge, color = color, maxLines = 1)
    }
}
