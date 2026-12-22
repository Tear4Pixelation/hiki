package io.hiki.app.editor

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hiki.app.icons.DatabaseSymbols
import io.hiki.app.icons.ReminderSymbols
import io.hiki.app.icons.SearchSymbols
import io.hiki.app.reminders.DateChipState
import io.hiki.app.reminders.DateChipView
import io.hiki.core.reminders.DateLink

/*
 * Date chips `[label](hiki:date/…)` in page text (docs/scheduler.md §2.1, §2.6; mockups/scheduler.html "Chip states"):
 * one chip for dates and reminders, shown as an atomic chip with its icon and a label rendered for this viewer (their
 * zone, "Today, 15:00"). A reminder looks like one only to the person whose tag it carries; everyone else sees a plain
 * date (the user's Q4 decision). Placed like @mentions ([ChippedText.dates]): the chip's Markdown is replaced by its
 * label, padded for the icon, with the container and the icon drawn behind the text.
 */

/** A date chip placed in shown text: its link, how it looks, its shown [text] and range there, its source range. */
internal class PlacedDate(val link: DateLink, val view: DateChipView, val output: IntRange, val sourceStart: Int, val sourceEnd: Int) {
    val text: String get() = textOf(view)

    companion object {
        /** The shown text: a no-break space for the icon's room, the label (spaces kept together), a trailing pad. */
        fun textOf(view: DateChipView): String = NBSP + view.label.replace(' ', NBSP[0]) + NBSP
    }
}

/** The theme colours of each chip state (scheduler.md §2.6). */
@Immutable
internal class DateChipColors(
    val containers: Map<DateChipState, Color>,
    val contents: Map<DateChipState, Color>,
    val icons: Map<DateChipState, Color>,
)

@Composable
internal fun rememberDateChipColors(): DateChipColors {
    val scheme = MaterialTheme.colorScheme
    return remember(scheme) {
        DateChipColors(
            containers = mapOf(
                DateChipState.Plain to scheme.surfaceContainerHigh,
                DateChipState.Upcoming to scheme.secondaryContainer,
                DateChipState.Snoozed to scheme.secondaryContainer,
                DateChipState.Due to scheme.primaryContainer,
                DateChipState.Overdue to scheme.errorContainer,
                DateChipState.Done to Color.Transparent,
            ),
            contents = mapOf(
                DateChipState.Plain to scheme.onSurface,
                DateChipState.Upcoming to scheme.onSecondaryContainer,
                DateChipState.Snoozed to scheme.onSecondaryContainer,
                DateChipState.Due to scheme.onPrimaryContainer,
                DateChipState.Overdue to scheme.onErrorContainer,
                DateChipState.Done to scheme.onSurfaceVariant,
            ),
            icons = mapOf(
                DateChipState.Plain to scheme.onSurfaceVariant,
                DateChipState.Upcoming to scheme.onSecondaryContainer,
                DateChipState.Snoozed to scheme.onSecondaryContainer,
                DateChipState.Due to scheme.onPrimaryContainer,
                DateChipState.Overdue to scheme.onErrorContainer,
                DateChipState.Done to scheme.onSurfaceVariant,
            ),
        )
    }
}

/** The painters of the chip icons by state: `alarm`, `snooze`, `check`, `calendar_today`. */
internal class DateChipIcons(val alarm: Painter, val snooze: Painter, val done: Painter, val date: Painter) {
    fun of(state: DateChipState): Painter = when (state) {
        DateChipState.Plain -> date
        DateChipState.Snoozed -> snooze
        DateChipState.Done -> done
        DateChipState.Upcoming, DateChipState.Due, DateChipState.Overdue -> alarm
    }
}

@Composable
internal fun rememberDateChipIcons(): DateChipIcons {
    val alarm = rememberVectorPainter(ReminderSymbols.Alarm)
    val snooze = rememberVectorPainter(ReminderSymbols.Snooze)
    val done = rememberVectorPainter(SearchSymbols.Check)
    val date = rememberVectorPainter(DatabaseSymbols.CalendarToday)
    return remember(alarm, snooze, done, date) { DateChipIcons(alarm, snooze, done, date) }
}

/** Styles each date chip: the icon's room, Label Large weight (medium), the state's content colour. */
internal fun ChippedText.styleDates(colors: DateChipColors, addStyle: (SpanStyle, Int, Int) -> Unit) {
    for (date in dates) {
        val start = date.output.first
        val end = date.output.last + 1
        if (end - start < 2) continue
        val content = colors.contents.getValue(date.view.state)
        addStyle(
            SpanStyle(
                color = content,
                fontWeight = FontWeight.Medium,
                textDecoration = androidx.compose.ui.text.style.TextDecoration.None,
                background = Color.Transparent,
                fontStyle = androidx.compose.ui.text.font.FontStyle.Normal,
            ),
            start, end,
        )
        // Done (review round 1): calm and clearly finished — the check, `onSurfaceVariant`, the label struck through.
        if (date.view.state == DateChipState.Done && end - start > 2) {
            addStyle(SpanStyle(textDecoration = androidx.compose.ui.text.style.TextDecoration.LineThrough), start + 1, end - 1)
        }
        // 6 dp padding, the 16 dp icon, a 4 dp gap; 8 dp at the end.
        addStyle(SpanStyle(letterSpacing = 22.sp), start, start + 1)
        addStyle(SpanStyle(letterSpacing = 6.sp), end - 1, end)
    }
}

private const val DATE_CHIP_HEIGHT_DP = 24f
private const val DATE_CHIP_CORNER_DP = 8f
private const val DATE_ICON_DP = 16f

/** The boxes a date chip covers (one per line), text-local. */
internal fun dateBoxes(layout: TextLayoutResult, date: PlacedDate, density: Float): List<Rect> {
    val length = layout.layoutInput.text.length
    if (date.output.isEmpty() || date.output.last >= length) return emptyList()
    val firstLine = layout.getLineForOffset(date.output.first)
    val lastLine = layout.getLineForOffset(date.output.last)
    return (firstLine..lastLine).map { line ->
        val left = if (line == firstLine) layout.getBoundingBox(date.output.first).left else layout.getLineLeft(line)
        val right = if (line == lastLine) layout.getBoundingBox(date.output.last).right else layout.getLineRight(line)
        val center = (layout.getLineTop(line) + layout.getLineBottom(line)) / 2
        val half = DATE_CHIP_HEIGHT_DP * density / 2
        Rect(left, center - half, right, center + half)
    }
}

/** The date chip under [position] (text-local), or null. */
internal fun ChippedText.dateAt(layout: TextLayoutResult, position: Offset, density: Float): PlacedDate? {
    if (dates.isEmpty() || map.outputLength != layout.layoutInput.text.length) return null
    return dates.firstOrNull { date -> dateBoxes(layout, date, density).any { it.inflate(2f * density).contains(position) } }
}

/** Draws the date chips' containers and icons behind the text of [layout]; [hovered] gets the 8 % state layer. */
internal fun DrawScope.drawDateChips(layout: TextLayoutResult, chipped: ChippedText, colors: DateChipColors, icons: DateChipIcons, hovered: PlacedDate? = null) {
    if (chipped.dates.isEmpty() || layout.layoutInput.text.length != chipped.map.outputLength) return
    val corner = CornerRadius(DATE_CHIP_CORNER_DP.dp.toPx())
    for (date in chipped.dates) {
        val boxes = dateBoxes(layout, date, density)
        val state = date.view.state
        for (box in boxes) {
            drawRoundRect(colors.containers.getValue(state), box.topLeft, box.size, corner)
            if (state == DateChipState.Done) {
                drawRoundRect(colors.contents.getValue(state).copy(alpha = 0.38f), box.topLeft, box.size, corner, style = androidx.compose.ui.graphics.drawscope.Stroke(1.dp.toPx()))
            }
            if (date === hovered) drawRoundRect(colors.contents.getValue(state).copy(alpha = 0.08f), box.topLeft, box.size, corner)
        }
        val first = boxes.firstOrNull() ?: continue
        val iconSize = DATE_ICON_DP.dp.toPx()
        translate(first.left + 6.dp.toPx(), first.center.y - iconSize / 2) {
            with(icons.of(state)) { draw(Size(iconSize, iconSize), colorFilter = ColorFilter.tint(colors.icons.getValue(state))) }
        }
    }
}

/** Clicks on a date chip in the active field (before the field would place the caret): [onDate] opens its popover. */
internal fun Modifier.dateClicks(entry: EditorGeometry.Entry, density: Float, onDate: (PlacedDate) -> Unit): Modifier =
    pointerInput(entry) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            if (down.type == PointerType.Mouse && !currentEvent.buttons.isPrimaryPressed) return@awaitEachGesture
            val layout = entry.layout ?: return@awaitEachGesture
            val date = entry.shown.dateAt(layout, down.position, density) ?: return@awaitEachGesture
            down.consume()
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                event.changes.forEach { it.consume() }
                if (event.changes.none { it.pressed }) break
            }
            onDate(date)
        }
    }

/** The date chip under [positionInRow] of an inactive block, or null. */
internal fun dateUnder(entry: EditorGeometry.Entry, positionInRow: Offset, density: Float): PlacedDate? {
    val row = entry.row ?: return null
    val text = entry.text ?: return null
    val layout = entry.layout ?: return null
    if (!row.isAttached || !text.isAttached) return null
    return entry.shown.dateAt(layout, text.localPositionOf(row, positionInRow), density)
}

/**
 * How a date chip of block [blockId] looks to this viewer: from the account's reminders (their tag, their reminders'
 * state); without them (local mode) every chip is a plain date. Reads the reminders' state, so a composition that calls
 * it updates with them.
 */
@Composable
internal fun rememberDateView(blockId: String): (DateLink) -> DateChipView {
    val reminders = io.hiki.app.reminders.LocalReminders.current
    val fallback = remember { io.hiki.app.reminders.ReminderTimes() }
    return remember(reminders, blockId) {
        { link -> reminders?.viewOf(blockId, link) ?: io.hiki.app.reminders.RemindersController.viewOf(link, null, false, fallback, kotlin.time.Clock.System.now().toEpochMilliseconds()) }
    }
}
