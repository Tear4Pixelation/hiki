package io.hiki.app.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import io.hiki.app.icons.DatabaseSymbols
import io.hiki.app.icons.EditorSymbols
import io.hiki.app.icons.IdentitySymbols
import io.hiki.app.icons.PropertySymbols
import io.hiki.app.icons.ReminderSymbols
import io.hiki.app.icons.SearchSymbols
import io.hiki.app.icons.ShareSymbols
import io.hiki.app.properties.CalendarDate
import io.hiki.app.properties.CalendarMonth
import io.hiki.app.reminders.LocalReminders
import io.hiki.app.reminders.ReminderPreset
import io.hiki.app.reminders.ReminderTimes
import io.hiki.app.reminders.RemindersController
import io.hiki.app.reminders.WallTime
import io.hiki.app.reminders.requestSystemNotificationPermission
import io.hiki.app.ui.ClaimEditorKeys
import io.hiki.app.ui.keepsFocusInside
import io.hiki.app.ui.menu.HikiColorStyle
import io.hiki.app.ui.menu.HikiMenuColors
import io.hiki.app.ui.menu.HikiMenuContent
import io.hiki.app.ui.menu.HikiMenuDefaults
import io.hiki.app.ui.menu.HikiMenuFieldDecoration
import io.hiki.app.ui.menu.HikiMenuGroupScope
import io.hiki.app.ui.menu.HikiMenuScope
import io.hiki.core.reminders.DateLink
import io.hiki.core.reminders.ReminderItem
import io.hiki.core.reminders.ReminderState
import kotlin.time.Clock

/** Test tag of the Remind me menu. */
const val REMIND_POPOVER_TAG = "remind-popover"

private val SheetBelowWidth = 600.dp

/** The menu's width: the month grid (7 × 40 dp) with the group's and the item's padding. */
internal val RemindMenuWidth = 320.dp

/**
 * The Remind me menu (docs/scheduler.md §2.1, review round 1) of [editor]'s open date chip: anchored at the caret for
 * `/remind` and `/date`, under the chip when one was clicked; a modal bottom sheet on phones. Nothing when none is open.
 */
@Composable
internal fun DateChipOverlay(editor: PageEditorState, geometry: EditorGeometry, box: LayoutCoordinates?) {
    val edit = editor.dateChipEdit ?: return
    val density = LocalDensity.current
    val anchor = when (edit) {
        is PageEditorState.DateChipEdit.New -> caretAnchor(geometry, box, edit.at.blockId, edit.at.offset)
        is PageEditorState.DateChipEdit.Existing -> dateAnchor(geometry, box, edit, density.density) ?: caretAnchor(geometry, box, edit.blockId, edit.sourceEnd)
    } ?: IntRect.Zero
    val windowWidth = with(density) { LocalWindowInfo.current.containerSize.width.toDp() }
    val asSheet = windowWidth > 0.dp && windowWidth < SheetBelowWidth
    RemindPopover(
        edit = edit,
        reminders = LocalReminders.current,
        anchor = anchor,
        asSheet = asSheet,
        onSet = editor::setDateChip,
        onRemove = editor::removeDateChip,
        onDismiss = editor::cancelDateChip,
    )
}

/** The clicked chip's last box in [box] coordinates. */
private fun dateAnchor(geometry: EditorGeometry, box: LayoutCoordinates?, edit: PageEditorState.DateChipEdit.Existing, density: Float): IntRect? {
    val container = box?.takeIf { it.isAttached } ?: return null
    val entry = geometry.find(edit.blockId) ?: return null
    val layout = entry.layout ?: return null
    val text = entry.text?.takeIf { it.isAttached } ?: return null
    val placed = entry.shown.dates.firstOrNull { it.sourceStart == edit.sourceStart } ?: return null
    val rect = dateBoxes(layout, placed, density).lastOrNull() ?: return null
    val origin = container.localPositionOf(text, Offset.Zero)
    return IntRect((rect.left + origin.x).toInt(), (rect.top + origin.y).toInt(), (rect.right + origin.x).toInt(), (rect.bottom + origin.y).toInt())
}

/** What the menu shows: the presets and free text, the date and time picker, or a clicked chip's actions. */
private enum class RemindStep { Presets, Calendar, Chip }

/**
 * The menu's content, in the app's segmented menu style (review round 1: the same look family as the `/` menu and the
 * page picker, standard colours, not vibrant): the free-text field in its own segment on top (autofocused), the presets
 * below it, then "Pick a date and time…"; the date picker swaps in the month grid, the time and All day; the Remind me
 * switch and the time zone last. In the field ↑/↓ move the highlight through the rows and Enter picks; elsewhere ↑/↓
 * move the focus through the rows. [reminders] null: no Hiki server (local mode) or not loaded: the bell is disabled
 * with "Reminders need a Hiki server". A chip carrying someone else's tag is a plain date here (Q4): its own actions
 * are the date's (Change, Remove), never the switch (turning it on would take the reminder from its owner).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RemindPopover(
    edit: PageEditorState.DateChipEdit,
    reminders: RemindersController?,
    anchor: IntRect,
    asSheet: Boolean,
    onSet: (String) -> Unit,
    onRemove: () -> Unit,
    onDismiss: () -> Unit,
    times: ReminderTimes = reminders?.times ?: remember { ReminderTimes() },
    nowMillis: Long = reminders?.nowMillis ?: remember { Clock.System.now().toEpochMilliseconds() },
) {
    val tag = reminders?.tag
    val existing = edit as? PageEditorState.DateChipEdit.Existing
    val existingLink = existing?.link
    val othersReminder = existingLink?.remindTag != null && existingLink.remindTag != tag
    val mine = existingLink != null && tag != null && existingLink.remindTag == tag
    var remind by remember(edit) {
        mutableStateOf(
            when (edit) {
                is PageEditorState.DateChipEdit.New -> edit.reminder && tag != null
                is PageEditorState.DateChipEdit.Existing -> mine
            },
        )
    }
    var step by remember(edit) { mutableStateOf(if (existing != null) RemindStep.Chip else RemindStep.Presets) }
    val canRemind = tag != null && !othersReminder
    val chipBlockId = when (edit) {
        is PageEditorState.DateChipEdit.New -> edit.at.blockId.value
        is PageEditorState.DateChipEdit.Existing -> edit.blockId.value
    }
    var typed by remember(edit) { mutableStateOf("") }
    var highlighted by remember(edit) { mutableIntStateOf(0) }
    var snoozeOpen by remember(edit) { mutableStateOf(false) }
    val calendar = remember(edit) { CalendarChoice(times, nowMillis, existingLink?.let(times::wallOf)) }

    /** Writes the chip for [time]: this user's tag when the bell is on; someone else's stays theirs. */
    fun choose(time: WallTime) {
        val ownerTag = when {
            othersReminder -> existingLink?.remindTag
            remind && tag != null -> tag
            else -> null
        }
        if (ownerTag != null && ownerTag == tag) requestSystemNotificationPermission()
        val link = times.linkOf(time, ownerTag)
        onSet(DateLink.markdown(times.storedLabel(time), link))
        // The new chip is the user's reminder from now on, before the server has scheduled it (its menu has Mark as done).
        reminders?.noteCreated(chipBlockId, link)
    }

    fun setRemind(on: Boolean) {
        remind = on
        val link = existingLink ?: return
        // On a clicked chip the switch applies at once (the date stays; an all-day chip gets this device's offset).
        if (on) requestSystemNotificationPermission()
        val changed = if (on && tag != null) times.linkOf(times.wallOf(link), tag) else link.withoutReminder()
        onSet(DateLink.markdown(times.storedLabel(times.wallOf(changed)), changed))
        if (on) reminders?.noteCreated(chipBlockId, changed)
    }

    val parsed = remember(typed, nowMillis) { times.parse(typed, nowMillis) }
    val presets = remember(nowMillis) { times.presets(nowMillis) }
    val showsSwitch = step != RemindStep.Calendar && !othersReminder
    // The rows the field's ↑/↓ and Enter go through (Presets step): the parsed time, the presets, the picker, the switch.
    val presetRows: List<() -> Unit> = buildList {
        if (parsed != null) add { choose(parsed) }
        presets.forEach { preset -> add { choose(preset.time) } }
        add { step = RemindStep.Calendar }
        if (showsSwitch && canRemind) add { setRemind(!remind) }
    }
    val title = when {
        existing != null && mine -> chipTitle(reminders, existing, existingLink!!, nowMillis)
        existing != null -> "Date"
        edit is PageEditorState.DateChipEdit.New && !edit.reminder -> "Date"
        else -> "Remind me"
    }

    val content: HikiMenuScope.() -> Unit = {
        when (step) {
            RemindStep.Presets -> presetGroups(
                title, typed, parsed, presets, times, nowMillis, highlighted,
                onTyped = { newText ->
                    if (newText != typed) highlighted = 0
                    typed = newText
                },
                onMoveHighlight = { delta -> if (presetRows.isNotEmpty()) highlighted = (highlighted + delta).mod(presetRows.size) },
                onConfirm = { presetRows.getOrNull(highlighted)?.invoke() },
                onEscape = onDismiss,
                onPick = ::choose,
                onCalendar = { step = RemindStep.Calendar },
            )
            RemindStep.Calendar -> calendarGroups(
                calendar,
                setLabel = if (remind) "Set reminder" else "Set date",
                onBack = { step = if (existing != null) RemindStep.Chip else RemindStep.Presets },
                onPick = ::choose,
            )
            RemindStep.Chip -> chipGroups(
                title, reminders, existing!!, mine, times, nowMillis, snoozeOpen,
                onChange = { step = RemindStep.Calendar },
                onSnoozeToggle = { snoozeOpen = !snoozeOpen },
                onRemove = onRemove,
                onDismiss = onDismiss,
            )
        }
        group {
            if (showsSwitch) {
                val switchRow = presetRows.lastIndex.takeIf { step == RemindStep.Presets && canRemind }
                item(
                    text = "Remind me",
                    leadingIcon = menuIcon(ReminderSymbols.Alarm),
                    supportingText = if (reminders == null) "Reminders need a Hiki server" else null,
                    enabled = canRemind,
                    selected = switchRow != null && highlighted == switchRow,
                    trailingContent = {
                        Switch(checked = remind, onCheckedChange = { on -> setRemind(on) }, enabled = canRemind, modifier = Modifier.testTag("remind-switch"))
                    },
                    onClick = { setRemind(!remind) },
                )
            }
            custom { colors -> ZoneFooter(times.zone, colors) }
        }
    }
    val menuStyle = HikiColorStyle.Standard
    if (asSheet) {
        ClaimEditorKeys()
        ModalBottomSheet(onDismissRequest = onDismiss, containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
            val sheetWidth = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() } - 32.dp
            Box(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 16.dp).testTag(REMIND_POPOVER_TAG), contentAlignment = Alignment.TopCenter) {
                HikiMenuContent(style = menuStyle, arrowKeysMoveFocus = step != RemindStep.Presets, width = sheetWidth.coerceAtLeast(RemindMenuWidth), content = content)
            }
        }
    } else {
        RemindMenuPopup(anchor, onDismiss) {
            HikiMenuContent(style = menuStyle, arrowKeysMoveFocus = step != RemindStep.Presets, width = RemindMenuWidth, content = content)
        }
    }
}

/**
 * A focusable menu popup at [anchor] (the caret or the chip): it claims the editor's keys and keeps the focus inside
 * (io.hiki.app.ui.PopoverKeyGuard), Esc that nothing inside took dismisses it.
 */
@Composable
internal fun RemindMenuPopup(anchor: IntRect, onDismiss: () -> Unit, tag: String = REMIND_POPOVER_TAG, content: @Composable () -> Unit) {
    val gap = with(LocalDensity.current) { 4.dp.roundToPx() }
    ClaimEditorKeys()
    Popup(popupPositionProvider = remember(anchor, gap) { AtRect(anchor, gap) }, onDismissRequest = onDismiss, properties = PopupProperties(focusable = true)) {
        Box(Modifier.testTag(tag).escapeKey(onDismiss).keepsFocusInside()) { content() }
    }
}

private fun chipTitle(reminders: RemindersController?, edit: PageEditorState.DateChipEdit.Existing, link: DateLink, nowMillis: Long): String {
    val item = reminders?.itemOf(edit.blockId.value, link)
    return when (ReminderState.fromWire(item?.state)) {
        ReminderState.Fired -> {
            val firedAt = item?.firedAt ?: return "Reminder · fired"
            val days = (nowMillis - firedAt) / 86_400_000L
            "Reminder · fired " + when {
                days >= 2 -> "$days days ago"
                days == 1L -> "yesterday"
                else -> "today"
            }
        }
        ReminderState.Snoozed -> "Reminder · snoozed"
        ReminderState.Done -> "Reminder · done"
        else -> "Reminder"
    }
}

/**
 * The field segment (a stadium of its own), then under [title] the rows: the "not a time" hint, the parsed time, the
 * presets, the picker.
 */
private fun HikiMenuScope.presetGroups(
    title: String,
    typed: String,
    parsed: WallTime?,
    presets: List<ReminderPreset>,
    times: ReminderTimes,
    nowMillis: Long,
    highlighted: Int,
    onTyped: (String) -> Unit,
    onMoveHighlight: (Int) -> Unit,
    onConfirm: () -> Unit,
    onEscape: () -> Unit,
    onPick: (WallTime) -> Unit,
    onCalendar: () -> Unit,
) {
    field { colors ->
        LinkSearchField(
            query = typed,
            onQueryChange = onTyped,
            colors = colors,
            onMoveHighlight = onMoveHighlight,
            onConfirm = onConfirm,
            placeholder = "e.g. tomorrow 15, the 25th, fri 9:30",
            testTag = "remind-when",
            onEscape = onEscape,
            leadingIcon = PropertySymbols.Event,
        )
    }
    group(label = title) {
        if (typed.isNotBlank() && parsed == null) {
            custom { colors ->
                Text(
                    "Not a time I know yet",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.itemIcon,
                    modifier = Modifier.padding(horizontal = HikiMenuDefaults.ItemHorizontalPadding, vertical = 8.dp).testTag("remind-unknown"),
                )
            }
        }
        var row = 0
        if (parsed != null) {
            val index = row++
            item(
                text = times.label(parsed, nowMillis),
                leadingIcon = menuIcon(PropertySymbols.Event),
                trailingText = "Enter",
                selected = highlighted == index,
                modifier = Modifier.testTag("remind-parsed"),
                onClick = { onPick(parsed) },
            )
        }
        for (preset in presets) {
            val index = row++
            val icon = when (preset.kind) {
                ReminderPreset.Kind.LaterToday -> DatabaseSymbols.Schedule
                ReminderPreset.Kind.Tomorrow -> ReminderSymbols.Sunny
                ReminderPreset.Kind.NextWeek -> ReminderSymbols.DateRange
            }
            item(text = preset.label, leadingIcon = menuIcon(icon), trailingText = preset.trailing, selected = highlighted == index, onClick = { onPick(preset.time) })
        }
        val pickIndex = row
        item(text = "Pick a date and time…", leadingIcon = menuIcon(ReminderSymbols.EditCalendar), selected = highlighted == pickIndex, onClick = onCalendar)
    }
}

/** A clicked chip: its date (Change), Snooze and Mark as done / not done when it is the user's own, Remove. */
private fun HikiMenuScope.chipGroups(
    title: String,
    reminders: RemindersController?,
    edit: PageEditorState.DateChipEdit.Existing,
    mine: Boolean,
    times: ReminderTimes,
    nowMillis: Long,
    snoozeOpen: Boolean,
    onChange: () -> Unit,
    onSnoozeToggle: () -> Unit,
    onRemove: () -> Unit,
    onDismiss: () -> Unit,
) {
    val link = edit.link
    val reminder: ReminderItem? = if (mine) reminders?.itemOf(edit.blockId.value, link) else null
    val done = reminder?.state == ReminderState.Done.wire
    group(label = title) {
        item(text = times.label(times.wallOf(link), nowMillis), leadingIcon = menuIcon(ReminderSymbols.EditCalendar), trailingText = "Change", onClick = onChange)
        if (reminder != null && reminders != null) {
            if (!done) {
                item(
                    text = "Snooze",
                    leadingIcon = menuIcon(ReminderSymbols.Snooze),
                    trailingIcon = if (snoozeOpen) PropertySymbols.ExpandMore else PropertySymbols.ChevronRight,
                    modifier = Modifier.testTag("remind-snooze"),
                    onClick = onSnoozeToggle,
                )
            }
            item(
                text = if (done) "Mark as not done" else "Mark as done",
                leadingIcon = menuIcon(if (done) EditorSymbols.Undo else SearchSymbols.Check),
                modifier = Modifier.testTag("remind-done-toggle"),
                onClick = {
                    reminders.setDone(reminder.id, !done)
                    onDismiss()
                },
            )
        }
        item(text = if (mine) "Remove reminder" else "Remove", leadingIcon = menuIcon(EditorSymbols.Delete), danger = true, onClick = onRemove)
    }
    if (snoozeOpen && reminder != null && reminders != null && !done) {
        group(label = "Snooze until") { snoozeItems(reminders, reminder.id, nowMillis, onDone = onDismiss) }
    }
}

/** Snooze's rows (§2.6) with their resolved times; a pick snoozes [reminderId] and calls [onDone]. */
internal fun HikiMenuGroupScope.snoozeItems(reminders: RemindersController, reminderId: String, nowMillis: Long, onDone: () -> Unit) {
    for ((label, until) in snoozeChoices(reminders.times, nowMillis)) {
        item(
            text = label,
            trailingText = reminders.times.label(reminders.times.wallAt(until), nowMillis).removePrefix("Today, "),
            onClick = {
                reminders.snooze(reminderId, until)
                onDone()
            },
        )
    }
}

/** Snooze's choices (§2.6): In 1 hour · This evening (18:00, while before it) · Tomorrow (09:00) · Next week. */
internal fun snoozeChoices(times: ReminderTimes, nowMillis: Long): List<Pair<String, Long>> {
    val now = times.wallAt(nowMillis)
    val result = ArrayList<Pair<String, Long>>()
    result += "In 1 hour" to nowMillis + 3_600_000L
    if ((now.hour ?: 0) < 17) result += "This evening" to times.epochOf(WallTime(now.date, 18, 0))
    result += "Tomorrow" to times.epochOf(WallTime(ReminderTimes.addDays(now.date, 1), 9, 0))
    result += "Next week" to times.epochOf(WallTime(ReminderTimes.addDays(now.date, (7 - now.date.mondayBasedWeekday).toLong()), 9, 0))
    return result
}

/** The date and time picker's state: the day, the shown month, hour and minute text, All day. */
internal class CalendarChoice(times: ReminderTimes, nowMillis: Long, initial: WallTime?) {
    val today: CalendarDate = times.wallAt(nowMillis).date
    var selected by mutableStateOf(initial?.date ?: ReminderTimes.addDays(today, 1))
    var month by mutableStateOf(CalendarMonth(selected.year, selected.month))
    var hourText by mutableStateOf(((initial?.hour) ?: ReminderTimes.DEFAULT_HOUR).toString().padStart(2, '0'))
    var minuteText by mutableStateOf((initial?.minute ?: 0).toString().padStart(2, '0'))
    var allDay by mutableStateOf(initial?.isAllDay ?: false)

    private val hour: Int? get() = hourText.toIntOrNull()?.takeIf { it in 0..23 }
    private val minute: Int? get() = minuteText.toIntOrNull()?.takeIf { it in 0..59 }

    val isComplete: Boolean get() = allDay || (hour != null && minute != null)

    val time: WallTime get() = if (allDay) WallTime(selected) else WallTime(selected, hour ?: ReminderTimes.DEFAULT_HOUR, minute ?: 0)
}

/**
 * The month grid segment, the time as a field segment of its own (a stadium: hour : minute), All day, and Set / Back as
 * rows.
 */
private fun HikiMenuScope.calendarGroups(choice: CalendarChoice, setLabel: String, onBack: () -> Unit, onPick: (WallTime) -> Unit) {
    group(label = "Pick a date and time") {
        custom { MonthGrid(choice) }
    }
    field { colors -> TimeInputs(choice, colors) }
    group {
        item(
            text = "All day",
            leadingIcon = menuIcon(DatabaseSymbols.CalendarToday),
            supportingText = if (choice.allDay) "At ${ReminderTimes.DEFAULT_HOUR.toString().padStart(2, '0')}:00 for a reminder" else null,
            trailingContent = { Switch(checked = choice.allDay, onCheckedChange = { choice.allDay = it }, modifier = Modifier.testTag("remind-all-day")) },
            onClick = { choice.allDay = !choice.allDay },
        )
    }
    group {
        item(
            text = setLabel,
            leadingIcon = menuIcon(SearchSymbols.Check),
            enabled = choice.isComplete,
            modifier = Modifier.testTag("remind-set"),
            onClick = { if (choice.isComplete) onPick(choice.time) },
        )
        item(text = "Back", leadingIcon = menuIcon(ShareSymbols.ArrowBack), onClick = onBack)
    }
}

/** The M3 docked date picker's month grid: Monday first, today outlined in `primary`, the selection filled `primary`. */
@Composable
private fun MonthGrid(choice: CalendarChoice) {
    val colors = MaterialTheme.colorScheme
    val month = choice.month
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
        Row(Modifier.fillMaxWidth().height(48.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(month.title, style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant, modifier = Modifier.weight(1f).padding(start = 8.dp))
            IconButton(onClick = { choice.month = month.plusMonths(-1) }) { Icon(PropertySymbols.ChevronLeft, "Previous month") }
            IconButton(onClick = { choice.month = month.plusMonths(1) }) { Icon(PropertySymbols.ChevronRight, "Next month") }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            for (letter in listOf("M", "T", "W", "T", "F", "S", "S")) {
                Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) { Text(letter, style = MaterialTheme.typography.bodyMedium, color = colors.onSurface) }
            }
        }
        val cells = List(month.leadingBlanks) { null } + (1..month.dayCount).map { CalendarDate(month.year, month.month, it) }
        for (week in cells.chunked(7)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                for (index in 0 until 7) {
                    val date = week.getOrNull(index)
                    if (date == null) {
                        Spacer(Modifier.size(40.dp))
                    } else {
                        val isSelected = date == choice.selected
                        Box(
                            Modifier
                                .size(40.dp)
                                .then(if (isSelected) Modifier.background(colors.primary, CircleShape) else Modifier)
                                .then(if (date == choice.today && !isSelected) Modifier.border(1.dp, colors.primary, CircleShape) else Modifier)
                                .clickable(role = Role.Button) { choice.selected = date },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                date.day.toString(), style = MaterialTheme.typography.bodyMedium,
                                color = when {
                                    isSelected -> colors.onPrimary
                                    date == choice.today -> colors.primary
                                    else -> colors.onSurface
                                },
                            )
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(4.dp))
    }
}

/**
 * The time segment's content (a field segment, [colors] its field colours): the `schedule` icon and "Time" where the
 * items' icons and labels are, then the hour : minute fields at the end, each a 40 dp pill with an 8 % fill (titleMedium,
 * centred, digits only; disabled at 38 % while All day).
 */
@Composable
private fun TimeInputs(choice: CalendarChoice, colors: HikiMenuColors) {
    val enabled = !choice.allDay
    val contentAlpha = if (enabled) 1f else HikiMenuDefaults.DisabledAlpha
    HikiMenuFieldDecoration(
        colors = colors,
        isEmpty = false,
        placeholder = "",
        leadingIcon = DatabaseSymbols.Schedule,
        innerTextField = { Text("Time", style = MaterialTheme.typography.bodyLarge, color = colors.itemText) },
        trailing = {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.alpha(contentAlpha)) {
                TimeField(choice.hourText, "Hour", colors, enabled, onChange = { choice.hourText = it.filter(Char::isDigit).take(2) }, modifier = Modifier.testTag("remind-hour"))
                Text(":", style = MaterialTheme.typography.titleMedium, color = colors.itemText, textAlign = TextAlign.Center, modifier = Modifier.width(16.dp))
                TimeField(choice.minuteText, "Minute", colors, enabled, onChange = { choice.minuteText = it.filter(Char::isDigit).take(2) }, modifier = Modifier.testTag("remind-minute"))
            }
        },
    )
}

/** One of the time segment's two fields: a 56 × 40 dp pill, its [label] as its accessible name. */
@Composable
private fun TimeField(value: String, label: String, colors: HikiMenuColors, enabled: Boolean, onChange: (String) -> Unit, modifier: Modifier) {
    BasicTextField(
        value = value,
        onValueChange = onChange,
        enabled = enabled,
        singleLine = true,
        textStyle = MaterialTheme.typography.titleMedium.copy(color = colors.itemText, textAlign = TextAlign.Center),
        cursorBrush = SolidColor(colors.itemText),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = modifier
            .size(width = 56.dp, height = 40.dp)
            .background(colors.stateLayer.copy(alpha = HikiMenuDefaults.HoverAlpha), CircleShape)
            .semantics { contentDescription = label },
        decorationBox = { innerTextField -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { innerTextField() } },
    )
}

/** "Times in Europe/Berlin (this device)", bodySmall in the menu's icon colour. */
@Composable
private fun ZoneFooter(zone: String, colors: HikiMenuColors, startPadding: Dp = HikiMenuDefaults.ItemHorizontalPadding) {
    Row(Modifier.fillMaxWidth().padding(start = startPadding, end = HikiMenuDefaults.ItemHorizontalPadding, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(IdentitySymbols.Public, null, Modifier.size(16.dp), tint = colors.itemIcon)
        Spacer(Modifier.width(8.dp))
        Text("Times in $zone (this device)", style = MaterialTheme.typography.bodySmall, color = colors.itemIcon)
    }
}
