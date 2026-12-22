package io.hiki.app.reminders

import io.hiki.app.properties.CalendarDate
import io.hiki.core.reminders.DateLink
import io.hiki.core.reminders.ReminderItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Instant

/**
 * The device side of reminder times (docs/scheduler.md §2.1, §2.6, §2.10) in a fixed zone: Europe/Berlin with its DST
 * switch on 2027-03-28 (UTC+1 before, UTC+2 after). "Now" is Thu 3 Dec 2026, 15:00 local, as in the mockup.
 */
class ReminderTimesTest {
    private val berlin: (Long) -> Int = { millis -> if (millis >= Instant.parse("2027-03-28T01:00:00Z").toEpochMilliseconds()) 120 else 60 }
    private val times = ReminderTimes(berlin, "Europe/Berlin")
    private val now = Instant.parse("2026-12-03T14:00:00Z").toEpochMilliseconds()

    @Test
    fun presetsResolveInTheDeviceZone() {
        val presets = times.presets(now)
        assertEquals(listOf("Later today", "Tomorrow", "Next week"), presets.map { it.label })
        assertEquals(WallTime(CalendarDate(2026, 12, 3), 18, 0), presets[0].time)
        assertEquals("18:00", presets[0].trailing)
        assertEquals(WallTime(CalendarDate(2026, 12, 4), 9, 0), presets[1].time)
        assertEquals("Fri 09:00", presets[1].trailing)
        assertEquals(WallTime(CalendarDate(2026, 12, 7), 9, 0), presets[2].time)
        // After 21:00 there is no "Later today".
        val late = Instant.parse("2026-12-03T20:30:00Z").toEpochMilliseconds()
        assertEquals(listOf("Tomorrow", "Next week"), times.presets(late).map { it.label })
    }

    @Test
    fun freeTextParses() {
        fun parsed(text: String) = times.parse(text, now)
        assertEquals(WallTime(CalendarDate(2026, 12, 5), 15, 0), parsed("in 2 days"))
        assertEquals(WallTime(CalendarDate(2026, 12, 3), 18, 0), parsed("in 3 h"))
        assertEquals(WallTime(CalendarDate(2026, 12, 4), 9, 0), parsed("tomorrow"))
        assertEquals(WallTime(CalendarDate(2026, 12, 4), 15, 0), parsed("tomorrow 3 pm"))
        assertEquals(WallTime(CalendarDate(2026, 12, 3), 18, 0), parsed("today 18:00"))
        assertEquals(WallTime(CalendarDate(2026, 12, 7), 9, 0), parsed("next week"))
        assertEquals(WallTime(CalendarDate(2026, 12, 7), 9, 0), parsed("mon 9"))
        assertEquals(WallTime(CalendarDate(2026, 12, 4), 9, 0), parsed("fri 9:00"))
        assertEquals(WallTime(CalendarDate(2026, 12, 24), 9, 0), parsed("12/24"))
        assertEquals(WallTime(CalendarDate(2026, 12, 24), 15, 0), parsed("24 Dec 15:00"))
        assertEquals(WallTime(CalendarDate(2026, 12, 3), 16, 30), parsed("16:30"))
        // A time already past today is tomorrow's.
        assertEquals(WallTime(CalendarDate(2026, 12, 4), 9, 0), parsed("9am"))
        // A date already past this year is next year's.
        assertEquals(WallTime(CalendarDate(2027, 1, 2), 9, 0), parsed("2 Jan"))
        assertNull(parsed("whenever"))
        assertNull(parsed("25:00"))
    }

    @Test
    fun relativePhrasesWithoutInCount() {
        // Review round 1: "in" is optional, amounts may be words, units may be glued to the number.
        fun parsed(text: String) = times.parse(text, now)
        val inTwoDays = WallTime(CalendarDate(2026, 12, 5), 15, 0)
        assertEquals(inTwoDays, parsed("two days"))
        assertEquals(inTwoDays, parsed("2 days"))
        assertEquals(inTwoDays, parsed("2days"))
        assertEquals(inTwoDays, parsed("in two days"))
        assertEquals(inTwoDays, parsed("2 days from now"))
        assertEquals(WallTime(CalendarDate(2026, 12, 3), 18, 0), parsed("3h"))
        assertEquals(WallTime(CalendarDate(2026, 12, 3), 16, 0), parsed("an hour"))
        assertEquals(WallTime(CalendarDate(2026, 12, 3), 15, 30), parsed("30 min"))
        assertEquals(WallTime(CalendarDate(2026, 12, 10), 15, 0), parsed("a week"))
        assertEquals(WallTime(CalendarDate(2026, 12, 10), 15, 0), parsed("1 week later"))
        assertEquals(WallTime(CalendarDate(2026, 12, 4), 9, 0), parsed("tomorrow"))
        // "next friday 9": the weekday after "next", with a bare hour.
        assertEquals(WallTime(CalendarDate(2026, 12, 4), 9, 0), parsed("next friday 9"))
        assertEquals(WallTime(CalendarDate(2026, 12, 4), 9, 0), parsed("next fri"))
        assertEquals(WallTime(CalendarDate(2026, 12, 7), 14, 0), parsed("next monday 2pm"))
        // Not amounts: dates and times keep their meaning.
        assertEquals(WallTime(CalendarDate(2026, 12, 24), 9, 0), parsed("24 dec"))
        assertEquals(WallTime(CalendarDate(2026, 12, 4), 9, 0), parsed("9 am"))
        assertEquals(WallTime(CalendarDate(2026, 12, 7), 9, 0), parsed("next week"))
        assertNull(parsed("some days"))
        assertNull(parsed("2 fortnights"))
    }

    @Test
    fun labelsAreRelativeToToday() {
        assertEquals("Today, 15:00", times.label(WallTime(CalendarDate(2026, 12, 3), 15, 0), now))
        assertEquals("Tomorrow, 09:00", times.label(WallTime(CalendarDate(2026, 12, 4), 9, 0), now))
        assertEquals("Yesterday, 09:00", times.label(WallTime(CalendarDate(2026, 12, 2), 9, 0), now))
        assertEquals("Tue 1 Dec, 09:00", times.label(WallTime(CalendarDate(2026, 12, 1), 9, 0), now))
        assertEquals("Fri 15 Jan 2027", times.label(WallTime(CalendarDate(2027, 1, 15)), now))
        assertEquals("5 Dec 2026, 09:00", times.storedLabel(WallTime(CalendarDate(2026, 12, 5), 9, 0)))
    }

    @Test
    fun aPickedTimeBecomesALinkWithTheOffsetOfThatDay() {
        val winter = times.linkOf(WallTime(CalendarDate(2026, 12, 5), 9, 0), "tag1")
        assertEquals("2026-12-05T09:00+01:00?tz=Europe/Berlin&remind=tag1", winter.target())
        assertEquals(Instant.parse("2026-12-05T08:00:00Z").toEpochMilliseconds(), winter.fireAtMillis())
        // After the DST switch the offset is that day's.
        val summer = times.linkOf(WallTime(CalendarDate(2027, 4, 1), 9, 0), null)
        assertEquals("2027-04-01T09:00+02:00?tz=Europe/Berlin", summer.target())
        // All day: the date and the recipient's 09:00 offset.
        val allDay = times.linkOf(WallTime(CalendarDate(2026, 12, 5)), "tag1")
        assertEquals("2026-12-05?tz=Europe/Berlin&offset=+01:00&remind=tag1", allDay.target())
        assertEquals(Instant.parse("2026-12-05T08:00:00Z").toEpochMilliseconds(), allDay.fireAtMillis())
        // Shown in another zone: its instant in this device's wall time.
        val newYork = DateLink.parse("2026-12-05T09:00-05:00?tz=America/New_York")!!
        assertEquals(WallTime(CalendarDate(2026, 12, 5), 15, 0), times.wallOf(newYork))
    }

    @Test
    fun chipStatesOnlyForTheTagsOwner() {
        val mine = times.linkOf(WallTime(CalendarDate(2026, 12, 4), 9, 0), "mine")
        fun item(state: String, nextAt: Long = mine.fireAtMillis()!!) =
            ReminderItem("reminder:w:b/1@1", "w", "p", "b", mine.url(), state, mine.fireAtMillis()!!, nextAt)
        // Someone else's reminder (or a plain date): a plain date chip, no state (Q4).
        assertEquals(DateChipState.Plain, RemindersController.viewOf(mine, item("fired"), mine = false, times, now).state)
        assertEquals("Tomorrow, 09:00", RemindersController.viewOf(mine, null, mine = false, times, now).label)
        // The owner's: from the server's state, else from the time.
        assertEquals(DateChipState.Upcoming, RemindersController.viewOf(mine, null, mine = true, times, now).state)
        assertEquals(DateChipState.Upcoming, RemindersController.viewOf(mine, item("upcoming"), mine = true, times, now).state)
        assertEquals(DateChipState.Overdue, RemindersController.viewOf(mine, item("fired"), mine = true, times, now).state)
        assertEquals(DateChipState.Done, RemindersController.viewOf(mine, item("done"), mine = true, times, now).state)
        val snoozed = RemindersController.viewOf(mine, item("snoozed", Instant.parse("2026-12-03T17:00:00Z").toEpochMilliseconds()), mine = true, times, now)
        assertEquals(DateChipState.Snoozed, snoozed.state)
        assertEquals("Snoozed · 18:00", snoozed.label)
        val today = times.linkOf(WallTime(CalendarDate(2026, 12, 3), 17, 0), "mine")
        assertEquals(DateChipState.Due, RemindersController.viewOf(today, null, mine = true, times, now).state)
        // Its time passed before the device synced it: overdue, "when you're back online".
        val past = times.linkOf(WallTime(CalendarDate(2026, 12, 3), 10, 0), "mine")
        assertEquals(DateChipState.Overdue, RemindersController.viewOf(past, null, mine = true, times, now).state)
    }
}
