package io.hiki.server.scheduler

import io.hiki.core.access.UserId
import io.hiki.core.notifications.NotificationEvent
import io.hiki.core.notifications.NotificationKeys
import io.hiki.core.notifications.NotificationKind
import io.hiki.core.notifications.NotificationTarget
import io.hiki.core.notifications.ReminderFacts
import io.hiki.core.reminders.BlockDate
import io.hiki.core.reminders.ReminderItem
import io.hiki.core.reminders.ReminderState
import io.hiki.core.reminders.RemindersResponse
import io.hiki.server.accounts.Accounts
import io.hiki.server.notifications.InboxRecipient
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Duration.Companion.days

/** What a reminder job keeps besides its row (docs/scheduler.md §3.1 `payload_json`). */
@Serializable
internal data class ReminderPayload(
    val url: String,
    /** The chip's time, epoch ms (a snooze moves `run_at`, never this). */
    val dueAt: Long,
    val excerpt: String? = null,
    val firedAt: Long? = null,
    /** A date property's reminder (review round 1): the value row it follows (`<pageId>:<path>`). */
    val valueId: String? = null,
)

/** One block's date chips before and after a committed write (docs/scheduler.md §2.3), with who wrote it. */
data class ReminderChange(
    val workspaceId: String,
    val pageId: String,
    val blockId: String,
    val before: List<BlockDate>,
    val after: List<BlockDate>,
    /** The operation's author when a person; null for link holders, agents and the system (they schedule nothing, Q7). */
    val author: UserId?,
    /** The block's text as plain text (chips as their labels), for the Inbox row. */
    val excerpt: String?,
)

/**
 * Reminders (docs/scheduler.md §2): the server side of the `hiki:date…&remind=<tag>` chips. The writer hands each
 * committed change of a block's date chips to [apply] (after the commit, like the mention producer); the runner fires
 * due reminders through [handler] into the recipient's Inbox. State (upcoming, snoozed, fired, done) lives in the job
 * row, never in the text.
 *
 * **Whose reminder** (the user's Q4 decision, 2026-12-04): a chip is a reminder for the person whose opaque tag it
 * carries, and only when **that person** wrote the chip (the commit's principal; a tag copied into someone else's edit
 * schedules nothing). Later edits of the date by anyone re-time it (Q6); removing the chip, or its tag, cancels it.
 */
class Reminders(private val accounts: Accounts) {
    private val jobs get() = accounts.jobs
    private val clock get() = accounts.clock

    /** Applies one committed block change. Idempotent: the same change twice leaves the same rows. */
    suspend fun apply(change: ReminderChange) {
        val now = clock.now().toEpochMilliseconds()
        val beforeById = change.before.associateBy { it.chipId }
        val afterById = change.after.associateBy { it.chipId }
        val removed = change.before.filter { it.chipId !in afterById }.toMutableList()
        val added = change.after.filter { it.chipId !in beforeById }
        for (date in added) {
            // A writer that retyped the block (or an epoch reset seen as delete + insert): the same link, a new `[` id.
            val paired = removed.firstOrNull { it.link == date.link }
            if (paired != null) {
                removed.remove(paired)
                rekey(change.workspaceId, paired.chipId, date.chipId)
                continue
            }
            if (date.link.isReminder) arm(change, date, now)
        }
        for (date in change.after) {
            val previous = beforeById[date.chipId] ?: continue
            if (previous.link != date.link) changed(change, previous, date, now)
        }
        for (date in removed) cancel(change.workspaceId, date.chipId)
    }

    /** A new reminder chip: scheduled for its author when the tag is the author's own. */
    private suspend fun arm(change: ReminderChange, date: BlockDate, now: Long) {
        val author = change.author ?: return
        val tag = date.link.remindTag ?: return
        if (accounts.preferences.ownerOfReminderTag(tag) != author) return
        val fireAt = date.link.fireAtMillis() ?: return
        if (!withinWindow(fireAt, now)) return
        val id = NotificationKeys.reminder(change.workspaceId, date.chipId)
        val existing = jobs.get(id)
        // The same chip again (a repeated delivery, a move's import racing its rekey): its state stays.
        if (existing != null && existing.state != JobState.Cancelled && payloadOf(existing)?.url == date.link.url()) return
        if (existing == null) {
            if (pendingCount(author) >= MAX_PENDING_PER_USER) return
            if (jobs.ofPages(change.workspaceId, listOf(change.pageId)).count { it.kind == KIND && it.isPending() } >= MAX_PENDING_PER_PAGE) return
        }
        jobs.schedule(specOf(id, author, change, date, fireAt, ReminderState.Upcoming))
    }

    /** The chip's link changed (its date, time, zone or tag). */
    private suspend fun changed(change: ReminderChange, before: BlockDate, after: BlockDate, now: Long) {
        val id = NotificationKeys.reminder(change.workspaceId, after.chipId)
        val job = jobs.get(id)
        val sameTag = before.link.remindTag == after.link.remindTag
        if (job == null || job.state == JobState.Cancelled) {
            if (after.link.isReminder) arm(change, after, now)
            return
        }
        if (!after.link.isReminder || !sameTag) {
            cancel(change.workspaceId, after.chipId)
            if (after.link.isReminder) arm(change, after, now)
            return
        }
        val owner = job.ownerId?.let(::UserId) ?: return
        val fireAt = after.link.fireAtMillis()
        if (fireAt == null || !withinWindow(fireAt, now)) {
            cancel(change.workspaceId, after.chipId)
            return
        }
        val state = ReminderState.fromWire(job.subjectState)
        val payload = payloadOf(job)
        when {
            // Done stays done; a fired reminder moved into the past stays fired; the rest follow the text (Q6).
            state == ReminderState.Done || (state == ReminderState.Fired && fireAt <= now) ->
                updatePayload(job, payload?.copy(url = after.link.url(), dueAt = fireAt, excerpt = NotificationEvent.clip(change.excerpt)))
            else -> jobs.schedule(specOf(id, owner, change, after, fireAt, ReminderState.Upcoming))
        }
    }

    private suspend fun updatePayload(job: ScheduledJob, payload: ReminderPayload?) {
        if (payload == null) return
        accounts.database.transaction {
            execute("UPDATE scheduled_jobs SET payload_json = ?, updated_at = ? WHERE id = ?", json.encodeToString(ReminderPayload.serializer(), payload), clock.now().toEpochMilliseconds(), job.id)
        }
    }

    /** The chip is gone (deleted, its block deleted, the page purged): its job and its Inbox item go. */
    suspend fun cancel(workspaceId: String, chipId: String) {
        val id = NotificationKeys.reminder(workspaceId, chipId)
        val job = jobs.get(id) ?: return
        jobs.delete(id)
        accounts.notifier.retract(job.ownerId?.let(::UserId), id)
    }

    /** The chip's `[` got a new id (an epoch reset, a retyped block): the job and its Inbox item keep their state. */
    suspend fun rekey(workspaceId: String, oldChipId: String, newChipId: String) = rekeyId(
        NotificationKeys.reminder(workspaceId, oldChipId), NotificationKeys.reminder(workspaceId, newChipId), workspaceId, null, newChipId.substringBefore('/'),
    )

    /**
     * Pages moved to another workspace (docs/move-across-workspaces.md, §2.7): every reminder on [pageIdMap]'s pages
     * follows its chip to [newWorkspaceId]. The import wrote new text states, so each chip's new `[` id is found in the
     * target block ([targetDates] of its new id, from [blockIdMap]) by its link, in order. A reminder whose chip isn't
     * found there is cancelled. Its state (fired, snoozed, done) and Inbox item stay.
     */
    suspend fun moved(
        oldWorkspaceId: String,
        newWorkspaceId: String,
        pageIdMap: Map<String, String>,
        blockIdMap: Map<String, String>,
        targetDates: suspend (blockId: String) -> List<BlockDate>,
    ) {
        val byBlock = jobs.ofPages(oldWorkspaceId, pageIdMap.keys).filter { it.kind == KIND }.groupBy { it.blockId.orEmpty() }
        for ((oldBlock, blockJobs) in byBlock) {
            val newBlock = blockIdMap[oldBlock] ?: oldBlock
            val candidates = targetDates(newBlock).toMutableList()
            for (job in blockJobs.sortedBy { it.id }) {
                val url = payloadOf(job)?.url
                val match = candidates.firstOrNull { it.link.url() == url }
                if (match == null) {
                    cancel(oldWorkspaceId, job.id.removePrefix("reminder:$oldWorkspaceId:"))
                    continue
                }
                candidates.remove(match)
                rekeyId(job.id, NotificationKeys.reminder(newWorkspaceId, match.chipId), newWorkspaceId, pageIdMap[job.pageId] ?: job.pageId, newBlock)
            }
        }
    }

    private suspend fun rekeyId(oldId: String, newId: String, workspaceId: String, pageId: String?, blockId: String) {
        if (oldId == newId) return
        val moved = accounts.database.transaction {
            // A job already armed under the new id (the import's own commit) gives way: the old one keeps its state.
            execute("DELETE FROM scheduled_jobs WHERE id = ?", newId)
            update(
                "UPDATE scheduled_jobs SET id = ?, workspace_id = ?, page_id = COALESCE(?, page_id), block_id = ?, updated_at = ? WHERE id = ?",
                newId, workspaceId, pageId, blockId, clock.now().toEpochMilliseconds(), oldId,
            ) > 0
        }
        if (moved) {
            accounts.notifier.rekey(oldId, newId)
            // A moved item keeps its target's block in step (the Inbox opens the page at the chip).
            jobs.changed()
        }
    }

    /** Pages purged from the trash: their reminders are cancelled (§2.7). */
    suspend fun pagesPurged(workspaceId: String, pageIds: Collection<String>) {
        for (job in jobs.ofPages(workspaceId, pageIds)) {
            if (job.kind == KIND) jobs.delete(job.id)
        }
    }

    /** An account deleted or removed (§2.7): all of its reminders end. */
    suspend fun ownerRemoved(userId: UserId) {
        for (job in jobs.ofOwner(userId.value, KIND)) jobs.delete(job.id)
    }

    // ---- Delivery (§2.5) ----

    /** The runner's handler of `reminder` jobs. */
    val handler: JobHandler = JobHandler { job, now -> fire(job, now) }

    private suspend fun fire(job: ScheduledJob, now: Long): JobOutcome {
        val owner = job.ownerId?.let(::UserId) ?: return JobOutcome.Skip("no recipient")
        val state = ReminderState.fromWire(job.subjectState)
        if (state != ReminderState.Upcoming && state != ReminderState.Snoozed) return JobOutcome.Done()
        val payload = payloadOf(job) ?: return JobOutcome.Skip("unreadable payload")
        val workspaceId = job.workspaceId ?: return JobOutcome.Skip("no page")
        val pageId = job.pageId ?: return JobOutcome.Skip("no page")
        val pages = accounts.inboxHooks.pages ?: return JobOutcome.Retry("page access not ready")
        val page = pages.resolve(InboxRecipient.Person(owner), workspaceId, setOf(pageId))?.pages?.get(pageId)
            // No View at fire time: nothing is delivered (§2.5); the job ends.
            ?: return JobOutcome.Skip("no access")
        // §2.7: a page in the trash pauses the reminder, retried daily until it is restored or purged.
        if (page.trashed) return JobOutcome.Reschedule(now + 1.days.inWholeMilliseconds, "paused: page in trash")
        val chipId = job.id.removePrefix("reminder:$workspaceId:")
        val event = NotificationEvent(
            kind = NotificationKind.Reminder,
            sourceKey = job.id,
            fresh = true,
            at = now,
            actor = null,
            workspaceId = workspaceId,
            pageId = pageId,
            target = NotificationTarget(blockId = job.blockId?.takeIf { it.isNotEmpty() }, reminderId = chipId),
            excerpt = payload.excerpt,
            reminder = ReminderFacts(dueAt = payload.dueAt, lateMillis = (now - job.runAt).coerceAtLeast(0), url = payload.url),
        )
        accounts.notifier.notify(owner, event)
        val fired = payload.copy(firedAt = now)
        return JobOutcome.Done(ReminderState.Fired.wire, json.encodeToString(ReminderPayload.serializer(), fired))
    }

    // ---- The user's own reminders (RemindersApi) ----

    /**
     * [userId]'s reminders on pages they can View now (security fix 2026-12-05: a reminder whose page or workspace the
     * user lost is left out, so its excerpt and ids never reach them; it comes back if access does).
     */
    suspend fun list(userId: UserId): RemindersResponse = listWithGates(userId).first

    /** [list] through the user's gates ([DeviceGate.reminders]), for `GET /api/v1/me/reminders`. */
    internal suspend fun listOutgoing(userId: UserId): io.hiki.server.Outgoing {
        val (response, gates) = listWithGates(userId)
        return io.hiki.server.DeviceGate.reminders(response, gates)
    }

    private suspend fun listWithGates(userId: UserId): Pair<RemindersResponse, Map<String, io.hiki.server.DeviceGate>> {
        val tag = accounts.preferences.reminderTag(userId)
        val rows = jobs.ofOwner(userId.value, KIND).filter { job ->
            val state = ReminderState.fromWire(job.subjectState)
            // Done ones too (scheduler review round 1): the chip shows them as done and the Reminders list has them.
            state != null && (job.state == JobState.Pending || job.state == JobState.Running || job.state == JobState.Done || job.state == JobState.Failed)
        }
        // Page access not wired (it is from the module's start on): nothing is shown rather than everything.
        val pages = accounts.inboxHooks.pages ?: return RemindersResponse(tag) to emptyMap()
        val titles = HashMap<String, String>()
        val gates = HashMap<String, io.hiki.server.DeviceGate>()
        for ((workspaceId, workspaceRows) in rows.groupBy { it.workspaceId.orEmpty() }) {
            if (workspaceId.isEmpty()) continue
            val resolved = pages.resolve(InboxRecipient.Person(userId), workspaceId, workspaceRows.mapNotNull { it.pageId }.toSet()) ?: continue
            gates[workspaceId] = resolved.gate
            for (row in workspaceRows) {
                val page = row.pageId?.let { resolved.pages[it] } ?: continue
                titles[row.id] = page.title.ifBlank { "Untitled" }
            }
        }
        val visible = rows.filter { it.id in titles }
        return RemindersResponse(tag, visible.mapNotNull { itemOf(it, titles[it.id]) }) to gates
    }

    /**
     * [userId]'s gate in [workspaceId] when it admits page [pageId] now; null otherwise, and while page access isn't
     * wired (fail closed).
     */
    private suspend fun gateFor(userId: UserId, workspaceId: String?, pageId: String?): io.hiki.server.DeviceGate? {
        if (workspaceId.isNullOrEmpty() || pageId.isNullOrEmpty()) return null
        val pages = accounts.inboxHooks.pages ?: return null
        val resolved = pages.resolve(InboxRecipient.Person(userId), workspaceId, setOf(pageId)) ?: return null
        return resolved.gate.takeIf { pageId in resolved.pages }
    }

    /**
     * [userId]'s own reminder [id] on a page they can View now; null for someone else's, a missing one, or one whose
     * page or workspace they lost (all read alike: 404).
     */
    private suspend fun ownVisibleJob(userId: UserId, id: String): ScheduledJob? {
        val job = jobs.get(id)?.takeIf { it.kind == KIND && it.ownerId == userId.value } ?: return null
        return job.takeIf { gateFor(userId, it.workspaceId, it.pageId) != null }
    }

    /** [item] (one of [userId]'s, after a change) through their gate in its workspace ([DeviceGate.reminderItem]). */
    internal suspend fun itemOutgoing(userId: UserId, item: ReminderItem): io.hiki.server.Outgoing? {
        val gate = gateFor(userId, item.workspaceId, item.pageId) ?: return null
        return io.hiki.server.DeviceGate.reminderItem(item, gate)
    }

    /** The answer to a value reminder's switch ([DeviceGate.valueReminder]): [item] through [userId]'s gate. */
    internal suspend fun valueOutgoing(userId: UserId, item: ReminderItem?): io.hiki.server.Outgoing? =
        io.hiki.server.DeviceGate.valueReminder(item, item?.let { gateFor(userId, it.workspaceId, it.pageId) })

    /** Moves a reminder of [userId] to [until] (§2.6): its Inbox item is archived until it fires again. */
    suspend fun snooze(userId: UserId, id: String, until: Long): ReminderItem? {
        val job = ownVisibleJob(userId, id) ?: return null
        val now = clock.now().toEpochMilliseconds()
        if (until <= now || until > now + MAX_AHEAD_MILLIS) return null
        val payload = payloadOf(job) ?: return null
        jobs.schedule(
            JobSpec(job.id, KIND, until, userId.value, job.workspaceId, job.pageId, job.blockId, json.encodeToString(ReminderPayload.serializer(), payload), ReminderState.Snoozed.wire),
        )
        accounts.inbox.archiveSource(userId, id)
        return jobs.get(id)?.let { itemOf(it, null) }
    }

    /** Marks a reminder of [userId] done (§2.6): its job ends and its Inbox item is archived. */
    suspend fun done(userId: UserId, id: String): ReminderItem? {
        val job = ownVisibleJob(userId, id) ?: return null
        val now = clock.now().toEpochMilliseconds()
        accounts.database.transaction {
            execute("UPDATE scheduled_jobs SET state = 'done', subject_state = ?, lease_until = NULL, updated_at = ? WHERE id = ?", ReminderState.Done.wire, now, id)
        }
        jobs.changed()
        accounts.inbox.archiveSource(userId, id)
        return jobs.get(id)?.let { itemOf(it, null) }
    }

    /**
     * Marks a done reminder of [userId] not done (scheduler review round 1): a time still ahead is upcoming again (its
     * job pending at that time); a time already past is fired again, its Inbox item back in the inbox. Not done
     * already: the item as it is.
     */
    suspend fun undone(userId: UserId, id: String): ReminderItem? {
        val job = ownVisibleJob(userId, id) ?: return null
        if (ReminderState.fromWire(job.subjectState) != ReminderState.Done) return itemOf(job, null)
        val payload = payloadOf(job) ?: return null
        val now = clock.now().toEpochMilliseconds()
        if (payload.dueAt > now) {
            val upcoming = json.encodeToString(ReminderPayload.serializer(), payload.copy(firedAt = null))
            jobs.schedule(JobSpec(job.id, KIND, payload.dueAt, userId.value, job.workspaceId, job.pageId, job.blockId, upcoming, ReminderState.Upcoming.wire))
        } else {
            accounts.database.transaction {
                execute("UPDATE scheduled_jobs SET subject_state = ?, updated_at = ? WHERE id = ?", ReminderState.Fired.wire, now, id)
            }
            jobs.changed()
            accounts.inbox.unarchiveSource(userId, id)
        }
        return jobs.get(id)?.let { itemOf(it, null) }
    }

    // Date properties (review round 1)

    /**
     * Turns [userId]'s reminder on a date property's value on or off. Nothing is written into the value: others see a
     * plain date. The job's id is `reminder:<ws>:value/<valueId>/<userId>` (one per person and value); it needs View on
     * the page now. Off (or a link that isn't a time this side can fire) cancels it. Null when refused.
     */
    suspend fun setValueReminder(userId: UserId, request: io.hiki.core.reminders.ValueReminderRequest): ReminderItem? {
        // Ids are the caller's words: UUIDs and a value row id of that page, else refused (security fix 2026-12-05).
        if (!io.hiki.core.model.isValidUuid(request.workspaceId) || !io.hiki.core.model.isValidUuid(request.pageId)) return null
        if (!request.valueId.startsWith(request.pageId + ":") || request.valueId.length > MAX_VALUE_ID_LENGTH) return null
        val id = valueReminderId(request.workspaceId, request.valueId, userId)
        // View on the page now, on or off; without page access wired, refused (it used to pass: fail closed).
        gateFor(userId, request.workspaceId, request.pageId) ?: return null
        if (!request.on) {
            cancel(request.workspaceId, id.removePrefix("reminder:${request.workspaceId}:"))
            return null
        }
        val link = request.url?.let(io.hiki.core.reminders.DateLink::parseUrl)?.copy(remindTag = null) ?: return null
        val fireAt = link.fireAtMillis() ?: return null
        val now = clock.now().toEpochMilliseconds()
        if (!withinWindow(fireAt, now)) return null
        val existing = jobs.get(id)
        if (existing == null && pendingCount(userId) >= MAX_PENDING_PER_USER) return null
        val payload = ReminderPayload(url = link.url(), dueAt = fireAt, excerpt = NotificationEvent.clip(request.excerpt), valueId = request.valueId)
        jobs.schedule(JobSpec(id, KIND, fireAt, userId.value, request.workspaceId, request.pageId, "", json.encodeToString(ReminderPayload.serializer(), payload), ReminderState.Upcoming.wire))
        return jobs.get(id)?.let { itemOf(it, null) }
    }

    /**
     * A date property's value changed (the commit hook): every person's reminder on it follows the new date at the
     * offset and zone it was set with (all day: 09:00 there), or ends when [value] is gone or isn't a date. Done stays
     * done and a fired one moved into the past stays fired, as for chips (Q6).
     */
    suspend fun valueChanged(workspaceId: String, pageId: String, valueId: String, value: io.hiki.core.model.PropertyValue?) {
        val prefix = NotificationKeys.reminder(workspaceId, "value/$valueId/")
        val rows = jobs.ofPages(workspaceId, listOf(pageId)).filter { it.kind == KIND && it.id.startsWith(prefix) }
        if (rows.isEmpty()) return
        val now = clock.now().toEpochMilliseconds()
        for (job in rows) {
            val chipId = job.id.removePrefix("reminder:$workspaceId:")
            val payload = payloadOf(job)
            val before = payload?.url?.let(io.hiki.core.reminders.DateLink::parseUrl)
            val after = before?.let { linkOfValue(value, it) }
            val fireAt = after?.fireAtMillis()
            if (payload == null || after == null || fireAt == null || !withinWindow(fireAt, now)) {
                cancel(workspaceId, chipId)
                continue
            }
            if (fireAt == payload.dueAt) continue
            val moved = payload.copy(url = after.url(), dueAt = fireAt)
            val state = ReminderState.fromWire(job.subjectState)
            if (state == ReminderState.Done || (state == ReminderState.Fired && fireAt <= now)) {
                updatePayload(job, moved)
            } else {
                val owner = job.ownerId ?: continue
                val upcoming = json.encodeToString(ReminderPayload.serializer(), moved.copy(firedAt = null))
                jobs.schedule(JobSpec(job.id, KIND, fireAt, owner, workspaceId, pageId, "", upcoming, ReminderState.Upcoming.wire))
            }
        }
    }

    /** [value] as a link at [previous]'s offset and zone; null when it isn't a date. */
    private fun linkOfValue(value: io.hiki.core.model.PropertyValue?, previous: io.hiki.core.reminders.DateLink): io.hiki.core.reminders.DateLink? = when (value) {
        is io.hiki.core.model.PropertyValue.Date -> {
            val parts = value.date.split('-').mapNotNull { it.toIntOrNull() }
            if (parts.size != 3) null else io.hiki.core.reminders.DateLink(parts[0], parts[1], parts[2], null, null, previous.offsetMinutes, previous.zone)
        }
        is io.hiki.core.model.PropertyValue.DateTime -> runCatching { kotlin.time.Instant.parse(value.dateTime).toEpochMilliseconds() }.getOrNull()
            ?.let { instant -> io.hiki.core.reminders.DateLink.atInstant(instant, previous.offsetMinutes ?: 0, previous.zone) }
        else -> null
    }

    private fun valueReminderId(workspaceId: String, valueId: String, userId: UserId): String = NotificationKeys.reminder(workspaceId, "value/$valueId/${userId.value}")

    private fun itemOf(job: ScheduledJob, pageTitle: String?): ReminderItem? {
        val payload = payloadOf(job) ?: return null
        return ReminderItem(
            id = job.id, workspaceId = job.workspaceId ?: return null, pageId = job.pageId ?: return null, blockId = job.blockId ?: return null,
            url = payload.url, state = job.subjectState ?: ReminderState.Upcoming.wire, dueAt = payload.dueAt, nextAt = job.runAt,
            excerpt = payload.excerpt, pageTitle = pageTitle, firedAt = payload.firedAt, valueId = payload.valueId,
        )
    }

    private suspend fun pendingCount(userId: UserId): Int = jobs.ofOwner(userId.value, KIND).count { it.isPending() }

    private fun ScheduledJob.isPending(): Boolean = state == JobState.Pending || state == JobState.Running

    private fun withinWindow(fireAt: Long, now: Long): Boolean = fireAt >= now - MAX_PAST_MILLIS && fireAt <= now + MAX_AHEAD_MILLIS

    private fun specOf(id: String, owner: UserId, change: ReminderChange, date: BlockDate, fireAt: Long, state: ReminderState): JobSpec {
        val payload = ReminderPayload(url = date.link.url(), dueAt = fireAt, excerpt = NotificationEvent.clip(change.excerpt))
        return JobSpec(id, KIND, fireAt, owner.value, change.workspaceId, change.pageId, change.blockId, json.encodeToString(ReminderPayload.serializer(), payload), state.wire)
    }

    private fun payloadOf(job: ScheduledJob): ReminderPayload? = runCatching { json.decodeFromString(ReminderPayload.serializer(), job.payloadJson) }.getOrNull()

    companion object {
        const val KIND: String = "reminder"

        /** §3.6: per user and per page. */
        const val MAX_PENDING_PER_USER: Int = 500
        const val MAX_PENDING_PER_PAGE: Int = 200

        /** A value row id is `<pageId>:<property path>`; longer ones are refused. */
        const val MAX_VALUE_ID_LENGTH: Int = 512

        /** §3.6: times from 7 days ago (older: a plain date) to 5 years ahead. */
        val MAX_PAST_MILLIS: Long = 7.days.inWholeMilliseconds
        val MAX_AHEAD_MILLIS: Long = (5 * 365).days.inWholeMilliseconds + 2.days.inWholeMilliseconds

        /** The admin page's row (no titles, no people). */
        val LISTED = UserJobKind(KIND, "Reminders", "alarm", "Delivers due reminders")

        internal val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }

        /** The excerpt of a block's text for its reminder: mentions and chips as their labels. */
        fun excerptOf(markdown: String): String? =
            NotificationEvent.clip(io.hiki.core.comments.Mentions.plain(io.hiki.core.reminders.DateLinks.plain(markdown)))
    }
}

/** A block's date chips as the reminder side reads them (null-safe on oversized texts). */
fun reminderDatesOf(block: io.hiki.core.model.Block?): List<BlockDate> =
    if (block == null || block.deleted || block.text.length > 20_000) emptyList() else io.hiki.core.reminders.DateLinks.inBlock(block)
