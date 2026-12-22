package io.hiki.server.scheduler

import io.hiki.core.model.PageId
import io.hiki.core.notifications.NotificationKind
import io.hiki.core.reminders.BlockDate
import io.hiki.core.reminders.DateLink
import io.hiki.core.reminders.ReminderState
import io.hiki.core.sync.FeedScope
import io.hiki.server.DeviceGate
import io.hiki.server.accounts.AccountsHarness
import io.hiki.server.accounts.User
import io.hiki.server.accounts.accountsTest
import io.hiki.server.notifications.InboxPage
import io.hiki.server.notifications.InboxPages
import io.hiki.server.notifications.InboxRecipient
import io.hiki.server.notifications.InboxWorkspacePages
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * Reminders' server side (docs/scheduler.md §2.3–§2.8, §3.5) over a real `accounts.db`, a fake page-access resolver and
 * a fake clock: scheduling from committed chip changes, delivery, snooze and done, cancel, trash, purge, access lost,
 * catch-up, and the rule that a chip is a reminder only for the person whose tag it carries (Q4).
 */
class RemindersTest {
    private class FakePages : InboxPages {
        val visible = HashMap<Pair<String, String>, InboxPage>()

        fun grant(user: User, pageId: String = PAGE, trashed: Boolean = false) {
            visible[user.id.value to pageId] = InboxPage("Q1 launch plan", emptyList(), trashed)
        }

        fun revoke(user: User, pageId: String = PAGE) {
            visible.remove(user.id.value to pageId)
        }

        override suspend fun resolve(viewer: InboxRecipient, workspaceId: String, pageIds: Set<String>): InboxWorkspacePages {
            val pages = pageIds.mapNotNull { pageId -> visible[viewer.key to pageId]?.let { pageId to it } }.toMap()
            return InboxWorkspacePages(DeviceGate.forScopes(viewer.principalKey, pages.keys.mapTo(HashSet()) { FeedScope.page(PageId(it)) }), pages)
        }
    }

    private class Setup(val harness: AccountsHarness, val pages: FakePages, val jan: User, val mira: User, val runner: JobRunner) {
        val accounts get() = harness.accounts
        val reminders get() = accounts.reminders
        val clock get() = harness.clock

        suspend fun tagOf(user: User): String = accounts.preferences.reminderTag(user.id)

        /** A chip at [at] (UTC, offset 0) for [owner]'s tag (null: a plain date). */
        suspend fun chip(chipId: String, at: Instant, owner: User?): BlockDate {
            val civil = at.toString() // 2026-11-16T12:00:00Z
            val link = DateLink(
                civil.substring(0, 4).toInt(), civil.substring(5, 7).toInt(), civil.substring(8, 10).toInt(),
                civil.substring(11, 13).toInt(), civil.substring(14, 16).toInt(), 0, "Europe/London", owner?.let { tagOf(it) },
            )
            return BlockDate("$BLOCK/$chipId", link, "label")
        }

        suspend fun commit(before: List<BlockDate>, after: List<BlockDate>, author: User?) =
            reminders.apply(ReminderChange(WORKSPACE, PAGE, BLOCK, before, after, author?.id, "Send the Q1 numbers to Mira"))

        suspend fun reminderItems(user: User) = accounts.inbox.delta(user.id, 0, null).items.filter { it.kind == NotificationKind.Reminder.name }

        fun idOf(chip: BlockDate) = "reminder:$WORKSPACE:${chip.chipId}"
    }

    private fun remindersTest(body: suspend Setup.() -> Unit) = accountsTest {
        val (admin, _) = firstAdmin()
        val (jan, _) = member(admin, "jan")
        val (mira, _) = member(admin, "mira")
        accounts.workspaces.registerPersonal(WORKSPACE, "Studio", admin.id)
        val pages = FakePages()
        accounts.inboxHooks.pages = pages
        pages.grant(jan)
        pages.grant(mira)
        val runner = JobRunner(accounts.jobs, clock).also { it.register(Reminders.KIND, accounts.reminders.handler) }
        Setup(this, pages, jan, mira, runner).body()
    }

    @Test
    fun aReminderFiresOnceIntoItsCreatorsInbox() = remindersTest {
        val chip = chip("1@1", clock.now() + 2.hours, jan)
        commit(emptyList(), listOf(chip), jan)
        val job = assertNotNull(accounts.jobs.get(idOf(chip)))
        assertEquals(jan.id.value, job.ownerId)
        assertEquals(ReminderState.Upcoming.wire, job.subjectState)
        clock.advance(2.hours - 1.minutes)
        assertEquals(0, runner.runDue())
        clock.advance(1.minutes)
        assertEquals(1, runner.runDue())
        assertEquals(0, runner.runDue())
        val item = reminderItems(jan).single()
        assertEquals(idOf(chip), item.sourceKey)
        assertEquals("Send the Q1 numbers to Mira", item.excerpt)
        assertEquals(chip.link.fireAtMillis(), item.reminder?.dueAt)
        assertEquals(false, item.reminder?.isLate)
        assertEquals("1@1", item.target?.reminderId?.substringAfter('/'))
        assertTrue(reminderItems(mira).isEmpty())
        assertEquals(ReminderState.Fired.wire, accounts.jobs.get(idOf(chip))!!.subjectState)
        // The list of the user's own reminders: fired, not done.
        val listed = reminders.list(jan.id)
        assertEquals(tagOf(jan), listed.tag)
        assertEquals(listOf(ReminderState.Fired.wire), listed.items.map { it.state })
        assertEquals("Q1 launch plan", listed.items.single().pageTitle)
    }

    @Test
    fun aChipIsOnlyAReminderForThePersonWhoseTagItCarriesAndWhoWroteIt() = remindersTest {
        // Mira pastes Jan's chip: Jan's tag, Mira's edit. Nobody gets a reminder.
        val copied = chip("1@1", clock.now() + 1.hours, jan)
        commit(emptyList(), listOf(copied), mira)
        assertNull(accounts.jobs.get(idOf(copied)))
        // A link holder or agent (no person author) schedules nothing.
        val anonymous = chip("1@2", clock.now() + 1.hours, jan)
        commit(emptyList(), listOf(anonymous), null)
        assertNull(accounts.jobs.get(idOf(anonymous)))
        // A plain date schedules nothing.
        val plain = chip("1@3", clock.now() + 1.hours, null)
        commit(emptyList(), listOf(plain), jan)
        assertNull(accounts.jobs.get(idOf(plain)))
        // A made-up tag schedules nothing.
        val madeUp = chip("1@4", clock.now() + 1.hours, null).let { it.copy(link = it.link.copy(remindTag = "notarealtag")) }
        commit(emptyList(), listOf(madeUp), jan)
        assertNull(accounts.jobs.get(idOf(madeUp)))
        assertTrue(tagOf(jan) != tagOf(mira))
    }

    @Test
    fun deletingTheChipCancelsAndRetracts() = remindersTest {
        val chip = chip("1@1", clock.now() + 1.hours, jan)
        commit(emptyList(), listOf(chip), jan)
        commit(listOf(chip), emptyList(), mira)
        assertNull(accounts.jobs.get(idOf(chip)))
        clock.advance(2.hours)
        assertEquals(0, runner.runDue())
        assertTrue(reminderItems(jan).isEmpty())
        // After it fired, removing the chip takes its Inbox item too.
        val second = chip("1@2", clock.now() + 1.hours, jan)
        commit(emptyList(), listOf(second), jan)
        clock.advance(1.hours)
        runner.runDue()
        assertEquals(1, reminderItems(jan).size)
        commit(listOf(second), emptyList(), jan)
        assertTrue(accounts.inbox.delta(jan.id, 0, null).items.none { it.kind == NotificationKind.Reminder.name })
    }

    @Test
    fun anEditedDateReTimesTheCreatorsReminder() = remindersTest {
        val chip = chip("1@1", clock.now() + 1.hours, jan)
        commit(emptyList(), listOf(chip), jan)
        // Mira moves the date (Q6: the reminder follows the text; it stays Jan's).
        val moved = chip("1@1", clock.now() + 3.hours, jan)
        commit(listOf(chip), listOf(moved), mira)
        val job = accounts.jobs.get(idOf(chip))!!
        assertEquals(jan.id.value, job.ownerId)
        assertEquals(moved.link.fireAtMillis(), job.runAt)
        clock.advance(2.hours)
        assertEquals(0, runner.runDue())
        clock.advance(1.hours)
        assertEquals(1, runner.runDue())
        // Removing the tag (the bell switched off) cancels it.
        val again = chip("1@1", clock.now() + 1.hours, jan)
        commit(listOf(moved), listOf(again), jan)
        assertEquals(ReminderState.Upcoming.wire, accounts.jobs.get(idOf(chip))!!.subjectState, "a fired reminder moved to the future is re-armed")
        commit(listOf(again), listOf(again.copy(link = again.link.withoutReminder())), jan)
        // A plain date has no reminder side: the removed reminder chip is gone.
        assertNull(accounts.jobs.get(idOf(chip)))
    }

    @Test
    fun anOfflineChipWhoseTimePassedFiresAtOnceAsLate() = remindersTest {
        val chip = chip("1@1", clock.now() - 2.hours, jan)
        commit(emptyList(), listOf(chip), jan)
        assertEquals(1, runner.runDue())
        val item = reminderItems(jan).single()
        assertTrue(item.reminder!!.isLate)
        assertEquals(2.hours.inWholeMilliseconds, item.reminder!!.lateMillis)
        // Older than 7 days: a plain date, no reminder.
        val ancient = chip("1@2", clock.now() - 8.days, jan)
        commit(emptyList(), listOf(ancient), jan)
        assertNull(accounts.jobs.get(idOf(ancient)))
    }

    @Test
    fun snoozeArchivesAndFiresAgainThenDoneEndsIt() = remindersTest {
        val chip = chip("1@1", clock.now() + 1.hours, jan)
        commit(emptyList(), listOf(chip), jan)
        clock.advance(1.hours)
        runner.runDue()
        val until = (clock.now() + 3.hours).toEpochMilliseconds()
        assertNull(reminders.snooze(mira.id, idOf(chip), until), "only the recipient")
        val snoozed = assertNotNull(reminders.snooze(jan.id, idOf(chip), until))
        assertEquals(ReminderState.Snoozed.wire, snoozed.state)
        assertNotNull(reminderItems(jan).single().archivedAt)
        clock.advance(3.hours)
        assertEquals(1, runner.runDue())
        val again = reminderItems(jan).single()
        assertNull(again.archivedAt, "fresh again")
        assertNull(again.readAt)
        val done = assertNotNull(reminders.done(jan.id, idOf(chip)))
        assertEquals(ReminderState.Done.wire, done.state)
        assertNotNull(reminderItems(jan).single().archivedAt)
        // Review round 1: done reminders stay listed as done (the chip shows them done, the Reminders list has them).
        assertEquals(listOf(ReminderState.Done.wire), reminders.list(jan.id).items.map { it.state })
    }

    @Test
    fun aDatePropertysReminderFollowsItsValueAndEndsWhenCleared() = remindersTest {
        // Review round 1: Remind me on a date property. The value stays a plain date; the reminder is Jan's own row.
        val valueId = "$PAGE:due"
        val tomorrow = clock.now() + 1.days
        val civil = tomorrow.toString()
        val date = civil.substring(0, 10)
        val allDay = DateLink(civil.substring(0, 4).toInt(), civil.substring(5, 7).toInt(), civil.substring(8, 10).toInt(), null, null, 60, "Europe/Berlin")
        fun request(on: Boolean, url: String? = allDay.url(), page: String = PAGE) =
            io.hiki.core.reminders.ValueReminderRequest(WORKSPACE, page, if (page == PAGE) valueId else "$page:due", on, url, "Due")
        val item = assertNotNull(reminders.setValueReminder(jan.id, request(true)))
        assertEquals(valueId, item.valueId)
        assertEquals("", item.blockId)
        assertEquals(allDay.fireAtMillis(), item.nextAt, "all day: 09:00 at the offset it was set with")
        // No View on the page: refused.
        pages.revoke(mira)
        assertNull(reminders.setValueReminder(mira.id, request(true)))
        // Someone moves the date a day later: Jan's reminder follows, still 09:00 at +01:00.
        reminders.valueChanged(WORKSPACE, PAGE, valueId, io.hiki.core.model.PropertyValue.Date(date))
        assertEquals(allDay.fireAtMillis(), accounts.jobs.get(item.id)!!.runAt, "the same date: unchanged")
        val nextDay = clock.now() + 2.days
        val nextDate = nextDay.toString().substring(0, 10)
        reminders.valueChanged(WORKSPACE, PAGE, valueId, io.hiki.core.model.PropertyValue.Date(nextDate))
        val moved = accounts.jobs.get(item.id)!!
        assertEquals(allDay.fireAtMillis()!! + 1.days.inWholeMilliseconds, moved.runAt)
        // A date and time: that instant.
        val instant = clock.now() + 5.hours
        reminders.valueChanged(WORKSPACE, PAGE, valueId, io.hiki.core.model.PropertyValue.DateTime(instant.toString().substring(0, 16) + ":00Z"))
        assertEquals(instant.toEpochMilliseconds() / 60_000 * 60_000, accounts.jobs.get(item.id)!!.runAt)
        // It fires into Jan's inbox like a chip's reminder, without a block.
        clock.advance(5.hours)
        assertEquals(1, runner.runDue())
        val fired = reminderItems(jan).single()
        assertEquals("Due", fired.excerpt)
        assertNull(fired.target?.blockId)
        // Cleared (or not a date any more): the reminder and its Inbox item end.
        reminders.valueChanged(WORKSPACE, PAGE, valueId, null)
        assertNull(accounts.jobs.get(item.id))
        assertTrue(reminderItems(jan).isEmpty())
        // Off removes it; a value id of another page is refused.
        assertNotNull(reminders.setValueReminder(jan.id, request(true)))
        assertNull(reminders.setValueReminder(jan.id, request(false)))
        assertTrue(reminders.list(jan.id).items.isEmpty())
        assertNull(reminders.setValueReminder(jan.id, request(true).copy(valueId = "other:due")))
    }

    @Test
    fun doneUndoneDoneTogglesStateAndTheInboxItem() = remindersTest {
        // A fired reminder: done archives its item, not done brings it back as fired, done again archives it.
        val fired = chip("1@1", clock.now() + 1.hours, jan)
        commit(emptyList(), listOf(fired), jan)
        clock.advance(1.hours)
        runner.runDue()
        assertNotNull(reminders.done(jan.id, idOf(fired)))
        assertNotNull(reminderItems(jan).single().archivedAt)
        assertNull(reminders.undone(mira.id, idOf(fired)), "only the recipient")
        val reopened = assertNotNull(reminders.undone(jan.id, idOf(fired)))
        assertEquals(ReminderState.Fired.wire, reopened.state)
        assertNull(reminderItems(jan).single().archivedAt, "back in the inbox")
        assertEquals(0, runner.runDue(), "a reopened fired reminder doesn't fire again")
        assertEquals(ReminderState.Done.wire, assertNotNull(reminders.done(jan.id, idOf(fired))).state)
        assertNotNull(reminderItems(jan).single().archivedAt)
        // An upcoming reminder marked done early: not done makes it upcoming again, and it still fires at its time.
        val ahead = chip("1@2", clock.now() + 2.hours, jan)
        commit(emptyList(), listOf(ahead), jan)
        assertEquals(ReminderState.Done.wire, assertNotNull(reminders.done(jan.id, idOf(ahead))).state)
        clock.advance(1.hours)
        assertEquals(0, runner.runDue())
        val upcoming = assertNotNull(reminders.undone(jan.id, idOf(ahead)))
        assertEquals(ReminderState.Upcoming.wire, upcoming.state)
        assertEquals(ahead.link.fireAtMillis(), upcoming.nextAt)
        clock.advance(1.hours)
        assertEquals(1, runner.runDue())
        assertEquals(ReminderState.Fired.wire, reminders.list(jan.id).items.single { it.id == idOf(ahead) }.state)
    }

    @Test
    fun aReminderOnAPageTheOwnerLostIsHiddenAndCannotBeActedOn() = remindersTest {
        // Security fix 2026-12-05: the list, Snooze, Done and Not done answer only for pages the owner can View now.
        val chip = chip("1@1", clock.now() + 2.hours, jan)
        commit(emptyList(), listOf(chip), jan)
        assertEquals(listOf(idOf(chip)), reminders.list(jan.id).items.map { it.id })
        pages.revoke(jan)
        assertTrue(reminders.list(jan.id).items.isEmpty(), "neither its excerpt nor its ids")
        assertEquals(tagOf(jan), reminders.list(jan.id).tag, "the tag is still the user's own")
        assertNull(reminders.snooze(jan.id, idOf(chip), (clock.now() + 3.hours).toEpochMilliseconds()))
        assertNull(reminders.done(jan.id, idOf(chip)))
        assertNull(reminders.undone(jan.id, idOf(chip)))
        assertEquals(ReminderState.Upcoming.wire, accounts.jobs.get(idOf(chip))!!.subjectState, "untouched")
        // Access back: listed again, with its state.
        pages.grant(jan)
        assertEquals(listOf(idOf(chip)), reminders.list(jan.id).items.map { it.id })
        // Page access not wired: nothing listed, nothing done, no value reminder (fail closed).
        accounts.inboxHooks.pages = null
        assertTrue(reminders.list(jan.id).items.isEmpty())
        assertNull(reminders.done(jan.id, idOf(chip)))
        val valueRequest = io.hiki.core.reminders.ValueReminderRequest(WORKSPACE, PAGE, "$PAGE:due", true, chip.link.copy(remindTag = null).url(), "Due")
        assertNull(reminders.setValueReminder(jan.id, valueRequest))
        accounts.inboxHooks.pages = pages
        // Ids that aren't UUIDs are refused.
        assertNull(reminders.setValueReminder(jan.id, valueRequest.copy(workspaceId = "not-a-workspace")))
        assertNotNull(reminders.setValueReminder(jan.id, valueRequest))
    }

    @Test
    fun aTrashedPagePausesNoAccessSkipsPurgeCancels() = remindersTest {
        val chip = chip("1@1", clock.now() + 1.hours, jan)
        commit(emptyList(), listOf(chip), jan)
        pages.grant(jan, trashed = true)
        clock.advance(1.hours)
        assertEquals(1, runner.runDue())
        assertTrue(reminderItems(jan).isEmpty())
        val paused = accounts.jobs.get(idOf(chip))!!
        assertEquals(JobState.Pending, paused.state)
        assertEquals((clock.now() + 1.days).toEpochMilliseconds(), paused.runAt)
        // Restored: delivered at the next daily retry.
        pages.grant(jan)
        clock.advance(1.days)
        assertEquals(1, runner.runDue())
        assertEquals(1, reminderItems(jan).size)
        // No View at fire time: nothing delivered, the job ends.
        val second = chip("1@2", clock.now() + 1.hours, jan)
        commit(emptyList(), listOf(second), jan)
        pages.revoke(jan)
        clock.advance(1.hours)
        runner.runDue()
        assertEquals(JobState.Skipped, accounts.jobs.get(idOf(second))!!.state)
        // Purge: every reminder of the page goes.
        val third = chip("1@3", clock.now() + 1.hours, jan)
        pages.grant(jan)
        commit(emptyList(), listOf(third), jan)
        reminders.pagesPurged(WORKSPACE, listOf(PAGE))
        assertNull(accounts.jobs.get(idOf(third)))
    }

    @Test
    fun mutesDontApplyToReminders() = remindersTest {
        accounts.subscriptions.setPageState(jan.id, WORKSPACE, PAGE, io.hiki.server.notifications.FollowState.Mute)
        val chip = chip("1@1", clock.now() + 1.hours, jan)
        commit(emptyList(), listOf(chip), jan)
        clock.advance(1.hours)
        runner.runDue()
        assertEquals(1, reminderItems(jan).size)
    }

    @Test
    fun aRetypedBlockKeepsTheReminderAndItsState() = remindersTest {
        val chip = chip("1@1", clock.now() + 1.hours, jan)
        commit(emptyList(), listOf(chip), jan)
        clock.advance(1.hours)
        runner.runDue()
        // A writer retyped the block: the same link under a new `[` id.
        val retyped = chip.copy(chipId = "$BLOCK/2@9")
        commit(listOf(chip), listOf(retyped), jan)
        assertNull(accounts.jobs.get(idOf(chip)))
        val moved = assertNotNull(accounts.jobs.get(idOf(retyped)))
        assertEquals(ReminderState.Fired.wire, moved.subjectState)
        assertEquals(idOf(retyped), reminderItems(jan).single().sourceKey)
    }

    @Test
    fun afterDowntimeRemindersArriveOldestFirstInBatches() = remindersTest {
        val start = clock.now()
        val chips = (0 until 120).map { index -> chip("1@$index", start + (index * 30).minutes, jan) }
        commit(emptyList(), chips, jan)
        clock.advance(3.days)
        assertEquals(listOf(50, 50, 20), runner.drain())
        val items = reminderItems(jan)
        assertEquals(120, items.size)
        assertTrue(items.all { it.reminder!!.isLate })
    }

    @Test
    fun aMovedPageCarriesItsRemindersWithTheirState() = remindersTest {
        val fired = chip("1@1", clock.now() + 1.hours, jan)
        val pending = chip("1@2", clock.now() + 5.hours, jan)
        commit(emptyList(), listOf(fired, pending), jan)
        clock.advance(1.hours)
        runner.runDue()
        // The move re-created the block in the target with new ids and a new text state.
        val target = "01a2a000-0000-7000-8000-000000000002"
        val newBlock = "01a2a000-0000-7000-8000-0000000000cc"
        val newPage = "01a2a000-0000-7000-8000-0000000000dd"
        val newDates = listOf(fired.copy(chipId = "$newBlock/9@1"), pending.copy(chipId = "$newBlock/9@2"))
        reminders.moved(WORKSPACE, target, mapOf(PAGE to newPage), mapOf(BLOCK to newBlock)) { blockId -> if (blockId == newBlock) newDates else emptyList() }
        assertNull(accounts.jobs.get(idOf(fired)))
        val movedFired = assertNotNull(accounts.jobs.get("reminder:$target:$newBlock/9@1"))
        assertEquals(ReminderState.Fired.wire, movedFired.subjectState)
        assertEquals(newPage, movedFired.pageId)
        val movedPending = assertNotNull(accounts.jobs.get("reminder:$target:$newBlock/9@2"))
        assertEquals(ReminderState.Upcoming.wire, movedPending.subjectState)
        assertEquals("reminder:$target:$newBlock/9@1", reminderItems(jan).single().sourceKey, "the Inbox item follows")
    }

    @Test
    fun anAllDayReminderFiresAtNineAtItsOffset() {
        val link = DateLink.parse("2026-12-05?tz=Europe/Berlin&offset=+01:00&remind=abc")!!
        assertTrue(link.isAllDay && link.isReminder)
        assertEquals(Instant.parse("2026-12-05T08:00:00Z").toEpochMilliseconds(), link.fireAtMillis())
        val timed = DateLink.parse("2026-12-05T09:30+01:00?tz=Europe/Berlin&remind=abc")!!
        assertEquals(Instant.parse("2026-12-05T08:30:00Z").toEpochMilliseconds(), timed.fireAtMillis())
        assertEquals("2026-12-05T09:30+01:00?tz=Europe/Berlin&remind=abc", timed.target())
        assertNull(DateLink.parse("2026-12-05")!!.withoutReminder().remindTag)
    }

    private companion object {
        const val WORKSPACE = "01a2a000-0000-7000-8000-000000000001"
        const val PAGE = "01a2a000-0000-7000-8000-0000000000aa"
        const val BLOCK = "01a2a000-0000-7000-8000-0000000000bb"
    }
}
