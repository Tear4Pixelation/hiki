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

    /** [now] is Thu 3 Dec 2026, 15:00. */
    private fun assertMeans(year: Int, month: Int, day: Int, hour: Int, minute: Int, vararg texts: String) {
        for (text in texts) assertEquals(WallTime(CalendarDate(year, month, day), hour, minute), times.parse(text, now), "\"$text\"")
    }

    @Test
    fun hoursAre24HourUnlessTheTextSaysOtherwise() {
        assertMeans(2026, 12, 4, 11, 0, "11", "at 11", "11:00", "11am", "11 a.m.", "11 o'clock", "11 oclock", "tomorrow 11", "fri 11")
        assertMeans(2026, 12, 4, 3, 0, "3", "tomorrow 3", "3am", "tomorrow at three")
        assertMeans(2026, 12, 3, 23, 0, "11pm", "11 PM", "11 p.m.", "23", "23:00", "11 in the evening", "tonight at 11")
        assertMeans(2026, 12, 4, 0, 0, "12am", "0:00", "tomorrow 0")
        assertMeans(2026, 12, 4, 12, 0, "noon", "12pm", "12")
        assertMeans(2026, 12, 4, 15, 30, "tomorrow 15:30", "tomorrow 15.30", "15:30 tomorrow", "tomorrow 1530", "tomorrow 15 30", "tomorrow half past 3 pm")
        assertMeans(2026, 12, 3, 16, 45, "quarter to 17", "16.45", "16 45")
    }

    @Test
    fun aDayOfTheMonthIsTheNextOne() {
        assertMeans(2026, 12, 25, 9, 0, "the 25th", "25th", "on the 25th", "25.", "25", "the 25", "on 25", "fri 25", "friday the 25th")
        assertMeans(2026, 12, 25, 15, 0, "the 25th at 15", "25th 15:00", "25 15", "3pm on the 25th", "15:00 25th", "the 25th at 3 in the afternoon")
        assertMeans(2027, 1, 2, 9, 0, "the 2nd", "2nd")
        assertMeans(2026, 12, 11, 9, 0, "11th", "the 11th", "the 11", "on 11")
        assertMeans(2026, 12, 11, 11, 0, "11th 11", "the 11th at 11")
        // Today's still to come, or next month's.
        assertMeans(2026, 12, 3, 18, 0, "the 3rd at 18")
        assertMeans(2027, 1, 3, 10, 0, "the 3rd at 10")
        assertMeans(2027, 1, 5, 9, 0, "the 5th of next month")
        // The next Friday that is a 13th.
        assertMeans(2027, 8, 13, 9, 0, "fri 13th")
    }

    @Test
    fun datesHaveTheDayBeforeTheMonth() {
        assertMeans(2026, 12, 25, 9, 0, "25 dec", "25th dec", "dec 25", "december 25th", "25th of December", "25 of dec", "25.12.", "25.12", "25/12", "12/25", "25.12.2026", "25-12-2026", "25/12/26", "2026-12-25", "Fri 25 Dec", "Friday, December 25")
        assertMeans(2026, 12, 25, 15, 0, "25 dec 15", "25 dec at 3pm", "dec 25 15:00", "at 15 25 dec", "15:00, 25.12.", "25.12.2026 15:00", "25 dec 2026 at 15")
        assertMeans(2027, 6, 5, 9, 0, "5/6", "5.6.", "5 June")
        assertMeans(2028, 2, 29, 9, 0, "29 feb")
    }

    @Test
    fun daysAndSpansInWords() {
        assertMeans(2026, 12, 4, 9, 0, "tomorrow morning", "tmr", "tommorow", "tomorow", "Tomorrow.", "tomorrow at")
        assertMeans(2026, 12, 5, 9, 0, "day after tomorrow", "the day after tomorrow", "saturday", "saterday")
        assertMeans(2026, 12, 9, 9, 0, "wed", "wendesday", "wednesday", "this wednesday")
        assertMeans(2026, 12, 3, 20, 0, "tonight", "tonight at 8")
        assertMeans(2026, 12, 3, 18, 0, "this evening", "evening", "today 18")
        assertMeans(2026, 12, 11, 9, 0, "friday next week", "next week friday")
        assertMeans(2026, 12, 3, 16, 30, "an hour and a half", "in 1h30", "1h 30 min", "90 min")
        assertMeans(2026, 12, 3, 15, 30, "half an hour", "in half an hour")
        assertMeans(2026, 12, 5, 9, 30, "in 2 days at 9:30", "9:30 in 2 days", "in a couple of days 9:30")
        assertMeans(2027, 1, 3, 15, 0, "in a month", "1 month")
    }

    @Test
    fun anythingElseIsNoDate() {
        val texts = listOf(
            "", "the", "at", "in", "in 5", "hello", "call him", "call him the 25th", "maybe friday", "marvelous 5", "sunny", "2026", "123", "32", "32nd", "0th",
            "24:00", "12:60", "13pm", "0am", "at 25", "30 feb", "31.11.", "13/13", "11 15", "1 2 3", "tomorrow friday saturday", "tomorrow 25", "today tomorrow",
            "thu 25 dec", "tomorrow, the 9th", "3 days ago", "tomorrow in 2 hours", "dec", "next", "next month", "9 10:00", "tonight at 1", "15 in the morning",
            "99999999999 days", "100 years", "monday to friday", "25 dec 25", "room 12", "v2.0", "o'clock",
        )
        for (text in texts) assertNull(times.parse(text, now), "\"$text\"")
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
