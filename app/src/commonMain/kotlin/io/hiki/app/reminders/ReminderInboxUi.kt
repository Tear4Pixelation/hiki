package io.hiki.app.reminders

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.hiki.app.editor.snoozeItems
import io.hiki.app.icons.DatabaseSymbols
import io.hiki.app.icons.ReminderSymbols
import io.hiki.app.icons.SearchSymbols
import io.hiki.app.inbox.InboxText
import io.hiki.app.ui.menu.HikiMenu
import io.hiki.core.notifications.NotificationKind
import io.hiki.core.reminders.DateLink
import io.hiki.core.reminders.ReminderItem
import io.hiki.core.reminders.ReminderState

/** Test tags of the reminder parts of the Inbox. */
object ReminderTestTags {
    const val UPCOMING_ROW = "reminder-upcoming-row"
    const val DONE_ROW = "reminder-done-row"
    const val SNOOZE = "reminder-snooze"
    const val DONE = "reminder-done"
    const val NOT_DONE = "reminder-not-done"
}

/**
 * A reminder in the Reminders filter, the place listing all of the user's reminders (mockup "My reminders", review
 * round 1): `alarm` (`snooze`, or `check` when done) in a muted disc, the block's text, "Tomorrow, 09:00 · Q1 launch
 * plan", and its actions (Snooze ▾ · Done, or Mark as not done). A click opens the page at the chip.
 */
@Composable
fun UpcomingReminderRow(reminder: ReminderItem, tile: Color, isFirst: Boolean, isLast: Boolean, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val reminders = LocalReminders.current
    val times = reminders?.times ?: remember { ReminderTimes() }
    val now = reminders?.nowMillis ?: 0L
    val snoozed = reminder.state == ReminderState.Snoozed.wire
    val done = reminder.state == ReminderState.Done.wire
    val dueText = DateLink.parseUrl(reminder.url)?.let { times.label(times.wallOf(it), now) } ?: times.label(times.wallAt(reminder.dueAt), now)
    val whenText = when {
        snoozed -> "Snoozed until " + times.label(times.wallAt(reminder.nextAt), now)
        done -> "Done · $dueText"
        else -> dueText
    }
    val top = if (isFirst) 16.dp else 4.dp
    val bottom = if (isLast) 16.dp else 4.dp
    Row(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(topStart = top, topEnd = top, bottomStart = bottom, bottomEnd = bottom))
            .background(tile)
            .clickable(role = Role.Button, onClickLabel = "Open", onClick = onOpen)
            .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 12.dp)
            .testTag(if (done) ReminderTestTags.DONE_ROW else ReminderTestTags.UPCOMING_ROW),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(Modifier.size(32.dp).clip(CircleShape).background(colors.surfaceContainerHighest), contentAlignment = Alignment.Center) {
            val icon = when {
                done -> SearchSymbols.Check
                snoozed -> ReminderSymbols.Snooze
                else -> ReminderSymbols.Alarm
            }
            Icon(icon, null, Modifier.size(18.dp), tint = colors.onSurfaceVariant)
        }
        Column(Modifier.weight(1f)) {
            Text(
                reminder.excerpt ?: "Reminder", style = MaterialTheme.typography.bodyMedium, color = if (done) colors.onSurfaceVariant else colors.onSurface,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            Text(
                listOfNotNull(whenText, reminder.pageTitle).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            ReminderRowActions(reminder.id, Modifier.padding(top = 8.dp))
        }
    }
}

/**
 * Snooze ▾ (outlined, its menu) and Done (tonal) under a reminder's row (§2.5, §2.6); a done reminder offers Mark as not
 * done instead (review round 1). The state is the reminders controller's, so the chip, this row and the Reminders list
 * flip together (at once; the server's answer follows).
 */
@Composable
fun ReminderRowActions(reminderId: String, modifier: Modifier = Modifier) {
    val reminders = LocalReminders.current ?: return
    var menuOpen by remember { mutableStateOf(false) }
    if (reminders.isDone(reminderId)) {
        OutlinedButton(
            onClick = { reminders.undone(reminderId) },
            contentPadding = ExtraSmallPadding,
            modifier = modifier.height(32.dp).testTag(ReminderTestTags.NOT_DONE),
        ) {
            Icon(io.hiki.app.icons.EditorSymbols.Undo, null, Modifier.size(20.dp))
            Text("Mark as not done", Modifier.padding(start = 4.dp), style = MaterialTheme.typography.labelLarge)
        }
        return
    }
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box {
            OutlinedButton(
                onClick = { menuOpen = true },
                contentPadding = ExtraSmallPadding,
                modifier = Modifier.height(32.dp).testTag(ReminderTestTags.SNOOZE),
            ) {
                Icon(ReminderSymbols.Snooze, null, Modifier.size(20.dp))
                Text("Snooze", Modifier.padding(start = 4.dp), style = MaterialTheme.typography.labelLarge)
                Icon(DatabaseSymbols.ArrowDropDown, null, Modifier.size(20.dp))
            }
            // A segmented menu (review round 1): its own labelled segment, as the chip's Snooze.
            HikiMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }, placement = io.hiki.app.ui.menu.HikiMenuPlacement.BelowWithGap) {
                group(label = "Snooze until") {
                    snoozeItems(reminders, reminderId, kotlin.time.Clock.System.now().toEpochMilliseconds(), onDone = { menuOpen = false })
                }
            }
        }
        FilledTonalButton(
            onClick = { reminders.done(reminderId) },
            contentPadding = ExtraSmallPadding,
            modifier = Modifier.height(32.dp).testTag(ReminderTestTags.DONE),
        ) {
            Icon(SearchSymbols.Check, null, Modifier.size(20.dp))
            Text("Done", Modifier.padding(start = 4.dp), style = MaterialTheme.typography.labelLarge)
        }
    }
}

/** M3 Expressive extra-small buttons (32 dp): 12 dp sides, 4 dp between icon and label. */
private val ExtraSmallPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 0.dp)


/**
 * Reminders arriving while the app runs (docs/scheduler.md §2.5): a new fired reminder in the Inbox shows a snackbar
 * when the window is focused ("Reminder: …" · Open), an OS notification when it isn't. After downtime several arrive at
 * once: one snackbar or notification says how many ("3 reminders arrived late"), never a burst (§3.2). Items already
 * there when the app started are never announced.
 */
@Composable
fun ReminderArrivals() {
    val inbox = io.hiki.app.inbox.LocalInbox.current ?: return
    val reminders = LocalReminders.current ?: return
    val snackbars = io.hiki.app.ui.snackbar.LocalHikiSnackbars.current
    val focused by rememberUpdatedState(LocalWindowInfo.current.isWindowFocused)
    val state by inbox.repository.state.collectAsState()
    val seen = remember(inbox) { HashSet<String>() }
    var primed by remember(inbox) { mutableStateOf(false) }
    LaunchedEffect(state) {
        if (!state.loaded) return@LaunchedEffect
        val fired = state.items.filter { it.kind == NotificationKind.Reminder && it.unread }
        // Snoozed and re-fired: the same item becomes unread again with a newer time.
        val fresh = fired.filter { "${it.id}@${it.at}" !in seen }
        fired.forEach { seen += "${it.id}@${it.at}" }
        if (!primed) {
            primed = true
            return@LaunchedEffect
        }
        if (fresh.isEmpty()) return@LaunchedEffect
        reminders.refreshSoon()
        val newest = fresh.maxBy { it.at }
        val message = if (fresh.size == 1) {
            "Reminder: " + (newest.excerpt ?: newest.pageTitle ?: "")
        } else {
            val late = fresh.count { it.reminder?.isLate == true }
            if (late == fresh.size) "${fresh.size} reminders arrived late" else "${fresh.size} reminders"
        }
        val open = { inbox.openReminderItem(newest) }
        if (focused) {
            snackbars?.post(message, "Open", open)
        } else {
            val shown = fresh.sortedByDescending { it.at }
            val body = if (shown.size == 1) {
                listOfNotNull(newest.pageTitle, newest.reminder?.let { InboxText.lateText(it.lateMillis).takeIf { _ -> it.isLate } }).joinToString(" · ")
            } else {
                shown.take(2).joinToString(" · ") { it.excerpt ?: it.pageTitle ?: "Reminder" } + if (shown.size > 2) " · and ${shown.size - 2} more" else ""
            }
            val title = if (shown.size == 1) "Reminder · " + (newest.excerpt ?: newest.pageTitle ?: "") else message
            showSystemNotification(title, body, open)
        }
    }
}
