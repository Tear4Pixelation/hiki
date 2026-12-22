package io.hiki.app.reminders

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import io.hiki.core.reminders.DateLink
import io.hiki.core.reminders.ReminderItem
import io.hiki.core.reminders.ReminderState
import io.hiki.core.reminders.RemindersResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.time.Clock

/** The server's reminder endpoints for one account (`io.hiki.core.reminders.RemindersApi`); null answers: unavailable. */
interface RemindersRemote {
    suspend fun list(): RemindersResponse?

    suspend fun snooze(id: String, until: Long): ReminderItem?

    suspend fun done(id: String): ReminderItem?

    /** "Mark as not done" (scheduler review round 1); null: refused or an older server (the app shows the server's state). */
    suspend fun undone(id: String): ReminderItem? = null

    /** Remind me on a date property's value (review round 1); null: refused or an older server. */
    suspend fun setValueReminder(request: io.hiki.core.reminders.ValueReminderRequest): io.hiki.core.reminders.ValueReminderResponse? = null

    /** docs/scheduler.md §4.3: an action on a check's finding (Revoke, Keep, Set expiry, …); false when refused. */
    suspend fun checkAction(request: io.hiki.core.checks.CheckActionRequest): Boolean = false
}

/** What a date chip looks like to this viewer (docs/scheduler.md §2.6). */
enum class DateChipState { Plain, Upcoming, Snoozed, Due, Overdue, Done }

/** A chip's state, its label ("Today, 15:00") and its tooltip. */
data class DateChipView(val state: DateChipState, val label: String, val tooltip: String? = null, val item: ReminderItem? = null) {
    val isReminder: Boolean get() = state != DateChipState.Plain
}

/**
 * The signed-in user's reminders on this device (docs/scheduler.md §2.6, Q3, Q4): their opaque tag (so their own chips
 * show as reminders and new ones carry it) and their reminders' server state. Refreshed at start, every minute, when
 * the Inbox changes and after Snooze or Done. A chip with someone else's tag, or no tag, is a plain date here.
 */
class RemindersController(
    private val remote: RemindersRemote,
    private val scope: CoroutineScope,
    private val clock: Clock = Clock.System,
    val times: ReminderTimes = ReminderTimes(),
) {
    /** The user's tag; null until the first answer (then new chips can't be reminders yet: the bell is disabled). */
    var tag by mutableStateOf<String?>(null)
        private set

    var items by mutableStateOf<List<ReminderItem>>(emptyList())
        private set

    /** The minute the chips were last labelled at (labels say "Today", states turn due and overdue). */
    var nowMillis by mutableLongStateOf(clock.now().toEpochMilliseconds())
        private set

    private var started = false

    fun start() {
        if (started) return
        started = true
        scope.launch {
            while (isActive) {
                refresh()
                delay(60_000)
                nowMillis = clock.now().toEpochMilliseconds()
            }
        }
    }

    suspend fun refresh() {
        val answer = remote.list() ?: return
        tag = answer.tag
        items = answer.items
        nowMillis = clock.now().toEpochMilliseconds()
        // A just-created chip the server now knows: its own item takes over (unless an action still waits for it).
        if (pendingChips.isNotEmpty()) {
            for (key in pendingChips.keys.toList()) {
                if (key !in queuedActions && answer.items.any { pendingKey(it.blockId, it.url) == key }) pendingChips.remove(key)
            }
        }
    }

    // Just-created chips (review round 1 follow-up): the server schedules a chip on commit, so for a moment the app has
    // no item for it. The app knows its own new reminder at once, keyed as it matches server items (block id and the
    // chip's URL); actions on it wait for the server's item and then apply to it.

    /** Pending items of chips this device just wrote, by [pendingKey]. */
    private val pendingChips = androidx.compose.runtime.mutableStateMapOf<String, ReminderItem>()

    /** Done / not done / snooze chosen on a pending item, applied once the server's item is there. */
    private val queuedActions = HashMap<String, (String) -> Unit>()

    private fun pendingKey(blockId: String, url: String): String = "$blockId|$url"

    /**
     * This user just wrote the reminder chip [link] in block [blockId]: until the server lists it, the chip is theirs
     * with a pending item (upcoming, or fired when its time is already past, as the server will fire it at once).
     */
    fun noteCreated(blockId: String, link: DateLink) {
        if (!isMine(link)) return
        val fireAt = link.fireAtMillis() ?: return
        val url = link.url()
        val key = pendingKey(blockId, url)
        if (items.any { pendingKey(it.blockId, it.url) == key }) return
        val now = clock.now().toEpochMilliseconds()
        val past = fireAt <= now
        pendingChips[key] = ReminderItem(
            id = PENDING_PREFIX + key, workspaceId = currentWorkspaceId.orEmpty(), pageId = "", blockId = blockId, url = url,
            state = if (past) ReminderState.Fired.wire else ReminderState.Upcoming.wire, dueAt = fireAt, nextAt = fireAt,
            firedAt = if (past) now else null,
        )
        scope.launch { resolvePending(key) }
    }

    /** Refreshes until the server lists the pending chip [key] (a few seconds), then runs its queued action. */
    private suspend fun resolvePending(key: String) {
        for (attempt in 0 until PENDING_ATTEMPTS) {
            delay(if (attempt == 0) PENDING_FIRST_DELAY_MILLIS else PENDING_RETRY_DELAY_MILLIS)
            if (key !in pendingChips) return
            refresh()
            val real = items.firstOrNull { pendingKey(it.blockId, it.url) == key }
            if (real != null) {
                val action = queuedActions.remove(key)
                pendingChips.remove(key)
                action?.invoke(real.id)
                return
            }
        }
        // Never scheduled (removed again, offline): the chip shows its state from its time, as before.
        queuedActions.remove(key)
        pendingChips.remove(key)
    }

    private fun pendingOf(id: String): Pair<String, ReminderItem>? {
        if (!id.startsWith(PENDING_PREFIX)) return null
        val key = id.removePrefix(PENDING_PREFIX)
        return pendingChips[key]?.let { key to it }
    }

    fun refreshSoon() {
        scope.launch { refresh() }
    }

    fun snooze(id: String, until: Long) {
        pendingOf(id)?.let { (key, pending) ->
            pendingChips[key] = pending.copy(state = ReminderState.Snoozed.wire, nextAt = until)
            queuedActions[key] = { realId -> snooze(realId, until) }
            return
        }
        scope.launch {
            remote.snooze(id, until)?.let { updated -> items = items.map { if (it.id == updated.id) updated.copy(pageTitle = updated.pageTitle ?: it.pageTitle) else it } }
            onChanged()
            refresh()
        }
    }

    /**
     * Marks the reminder [id] done or not done (scheduler review round 1). One state for the chip, the Inbox row and the
     * Reminders list: [items] changes at once (optimistic; a reminder not done any more is upcoming when its time is
     * ahead, else fired), then the server's answer replaces it, and a refused change falls back to the server's state.
     */
    fun setDone(id: String, done: Boolean) {
        pendingOf(id)?.let { (key, pending) ->
            val now = clock.now().toEpochMilliseconds()
            pendingChips[key] = when {
                done -> pending.copy(state = ReminderState.Done.wire)
                pending.dueAt > now -> pending.copy(state = ReminderState.Upcoming.wire)
                else -> pending.copy(state = ReminderState.Fired.wire)
            }
            // The latest choice wins; it applies to the server's item as soon as there is one.
            queuedActions[key] = { realId -> setDone(realId, done) }
            return
        }
        val before = items.firstOrNull { it.id == id } ?: return
        val now = clock.now().toEpochMilliseconds()
        val optimistic = when {
            done -> before.copy(state = ReminderState.Done.wire)
            before.dueAt > now -> before.copy(state = ReminderState.Upcoming.wire, nextAt = before.dueAt)
            else -> before.copy(state = ReminderState.Fired.wire)
        }
        items = items.map { if (it.id == id) optimistic else it }
        scope.launch {
            val answer = if (done) remote.done(id) else remote.undone(id)
            if (answer != null) {
                // The server's answer has no page title: keep the one listed.
                items = items.map { if (it.id == id) answer.copy(pageTitle = answer.pageTitle ?: it.pageTitle) else it }
            } else {
                items = items.map { if (it.id == id) before else it }
            }
            onChanged()
            refresh()
        }
    }

    fun done(id: String) = setDone(id, true)

    fun undone(id: String) = setDone(id, false)

    /** The open workspace (a date property's reminder is set in it); the app keeps it current. */
    var currentWorkspaceId: String? = null

    /** The user's reminder on the date property value [valueId] (`<pageId>:<path>`), if any. */
    fun valueReminderOf(valueId: String): ReminderItem? = items.firstOrNull { it.valueId == valueId }

    /**
     * Turns the user's reminder on the date property value [valueId] of page [pageId] on or off (review round 1): the
     * value stays a plain date for everyone; the reminder is the user's own row on the server. [value] is the current
     * value (a date: 09:00 in this device's zone; a date and time: that instant). Optimistic like [setDone].
     */
    fun setValueReminder(pageId: String, valueId: String, value: io.hiki.core.model.PropertyValue?, excerpt: String, on: Boolean) {
        val workspaceId = currentWorkspaceId ?: return
        val link = if (on) linkOfValue(value) ?: return else null
        val before = items
        if (on && link != null) {
            val fireAt = link.fireAtMillis() ?: return
            val placeholder = ReminderItem(
                id = "reminder:$workspaceId:value/$valueId/pending", workspaceId = workspaceId, pageId = pageId, blockId = "", url = link.url(),
                state = ReminderState.Upcoming.wire, dueAt = fireAt, nextAt = fireAt, excerpt = excerpt, valueId = valueId,
            )
            items = items.filterNot { it.valueId == valueId } + placeholder
        } else {
            items = items.filterNot { it.valueId == valueId }
        }
        scope.launch {
            val answer = remote.setValueReminder(io.hiki.core.reminders.ValueReminderRequest(workspaceId, pageId, valueId, on, link?.url(), excerpt))
            if (answer == null) items = before
            refresh()
        }
    }

    private fun linkOfValue(value: io.hiki.core.model.PropertyValue?): DateLink? = when (value) {
        is io.hiki.core.model.PropertyValue.Date -> io.hiki.app.properties.CalendarDate.parse(value.date)?.let { times.linkOf(WallTime(it), null) }
        is io.hiki.core.model.PropertyValue.DateTime -> runCatching { kotlin.time.Instant.parse(value.dateTime).toEpochMilliseconds() }.getOrNull()
            ?.let { instant -> times.linkOf(times.wallAt(instant), null) }
        else -> null
    }

    /** Whether the reminder [id] is done here (the Inbox row's toggle reads it). */
    fun isDone(id: String): Boolean = (items.firstOrNull { it.id == id } ?: pendingOf(id)?.second)?.state == ReminderState.Done.wire

    /** Called after Done, Not done or Snooze reached the server (the Inbox syncs its archived item). */
    var onChanged: () -> Unit = {}

    /** A check's action from its Inbox item; [onDone] gets whether the server took it. */
    fun checkAction(check: String, subjectId: String, action: String, onDone: (Boolean) -> Unit = {}) {
        scope.launch { onDone(remote.checkAction(io.hiki.core.checks.CheckActionRequest(check, subjectId, action))) }
    }

    /** True when [link] is a reminder of this user (their tag). */
    fun isMine(link: DateLink): Boolean = link.remindTag != null && link.remindTag == tag

    /** The reminder of the chip [link] in block [blockId], if the server has it. */
    fun itemOf(blockId: String, link: DateLink): ReminderItem? =
        items.firstOrNull { it.blockId == blockId && it.url == link.url() } ?: pendingChips[pendingKey(blockId, link.url())]

    /** How the chip [link] in [blockId] shows to this user now. */
    fun viewOf(blockId: String?, link: DateLink): DateChipView = viewOf(link, if (blockId != null && isMine(link)) itemOf(blockId, link) else null, isMine(link), times, nowMillis)

    companion object {
        /** The id of a just-created chip's item until the server's arrives. */
        const val PENDING_PREFIX: String = "pending:"
        private const val PENDING_ATTEMPTS = 10
        private const val PENDING_FIRST_DELAY_MILLIS = 700L
        private const val PENDING_RETRY_DELAY_MILLIS = 1_500L

        /**
         * A chip's view: someone else's reminder or a plain date shows the date only ([DateChipState.Plain]); the
         * user's own shows its state, from [item] when the server has it, otherwise from the time (a chip not synced
         * yet: upcoming, due today, or past — then it fires when the device is back online).
         */
        fun viewOf(link: DateLink, item: ReminderItem?, mine: Boolean, times: ReminderTimes, nowMillis: Long): DateChipView {
            val wall = times.wallOf(link)
            val label = times.label(wall, nowMillis)
            if (!mine) return DateChipView(DateChipState.Plain, label)
            val today = times.wallAt(nowMillis).date
            val dueToday = wall.date == today
            return when (ReminderState.fromWire(item?.state)) {
                ReminderState.Done -> DateChipView(DateChipState.Done, label, "Done", item)
                ReminderState.Snoozed -> {
                    val until = times.wallAt(item!!.nextAt)
                    DateChipView(DateChipState.Snoozed, "Snoozed · ${times.label(until, nowMillis).removePrefix("Today, ")}", "Snoozed until ${times.label(until, nowMillis)}", item)
                }
                ReminderState.Fired -> DateChipView(DateChipState.Overdue, label, "Reminder fired", item)
                ReminderState.Upcoming -> DateChipView(if (dueToday) DateChipState.Due else DateChipState.Upcoming, label, "Reminder", item)
                null -> {
                    val fireAt = link.fireAtMillis()
                    when {
                        fireAt != null && fireAt <= nowMillis -> DateChipView(DateChipState.Overdue, label, "Will remind you when you’re back online", null)
                        dueToday -> DateChipView(DateChipState.Due, label, "Reminder", null)
                        else -> DateChipView(DateChipState.Upcoming, label, "Reminder", null)
                    }
                }
            }
        }
    }
}

/** The account's reminders (null: local mode or signed out; the bell is disabled, "Reminders need a Hiki server"). */
val LocalReminders = staticCompositionLocalOf<RemindersController?> { null }
