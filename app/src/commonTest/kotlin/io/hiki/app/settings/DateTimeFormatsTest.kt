package io.hiki.app.settings

import io.hiki.app.data.InMemoryKeyValueStorage
import io.hiki.app.identity.dayAndMonth
import io.hiki.app.properties.CalendarDate
import io.hiki.app.properties.formatDate
import io.hiki.app.properties.formatDateTime
import io.hiki.app.shell.formatAgo
import io.hiki.app.shell.formatDeletedAgo
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** Settings → Editing → Dates and times: the formats, and that every date on screen goes through [HikiDateTime]. */
class DateTimeFormatsTest {
    private val day = CalendarDate(2026, 11, 7)

    @AfterTest
    fun reset() = HikiDateTime.use(DateFormat.System, TimeFormat.System)

    @Test
    fun everyFixedDateFormat() {
        assertEquals("7 Nov 2026", HikiDateTime.date(day, DateFormat.Short))
        assertEquals("7 November 2026", HikiDateTime.date(day, DateFormat.Long))
        assertEquals("2026-11-07", HikiDateTime.date(day, DateFormat.Iso))
        assertEquals("07.11.2026", HikiDateTime.date(day, DateFormat.Dotted))
        assertEquals("11/07/2026", HikiDateTime.date(day, DateFormat.MonthFirst))
    }

    @Test
    fun twelveAndTwentyFourHourTimes() {
        assertEquals("09:05", HikiDateTime.time(9, 5, TimeFormat.TwentyFourHour))
        assertEquals("21:30", HikiDateTime.time(21, 30, TimeFormat.TwentyFourHour))
        assertEquals("9:05 AM", HikiDateTime.time(9, 5, TimeFormat.TwelveHour))
        assertEquals("12:00 AM", HikiDateTime.time(0, 0, TimeFormat.TwelveHour))
        assertEquals("12:15 PM", HikiDateTime.time(12, 15, TimeFormat.TwelveHour))
        assertEquals("9:30 PM", HikiDateTime.time(21, 30, TimeFormat.TwelveHour))
    }

    @Test
    fun propertyValuesFollowTheChosenFormats() {
        HikiDateTime.use(DateFormat.Iso, TimeFormat.TwelveHour)
        assertEquals("2026-11-21", formatDate(CalendarDate(2026, 11, 21)))
        assertEquals("2026-11-21 9:00 AM", formatDateTime("2026-11-21T09:00:00Z"))
        HikiDateTime.use(DateFormat.Dotted, TimeFormat.TwentyFourHour)
        assertEquals("21.11.2026, 14:45", formatDateTime("2026-11-21T14:45:00Z"))
        assertEquals("21.11.2026", formatDateTime("2026-11-21"), "no time: the date alone")
    }

    @Test
    fun relativeTimesTurnIntoTheDateAfterAWeek() {
        HikiDateTime.use(DateFormat.Long, TimeFormat.System)
        val now = 1_763_400_000_000L // 2025-11-17 17:20 UTC
        assertEquals("3 days ago", formatAgo(now - 3 * 86_400_000L, now))
        assertEquals("6 days ago", formatAgo(now - 6 * 86_400_000L, now))
        assertEquals("10 November 2025", formatAgo(now - 7 * 86_400_000L, now))
        assertEquals("Deleted on 10 November 2025", formatDeletedAgo(now - 7 * 86_400_000L, now))
        assertEquals("Deleted yesterday", formatDeletedAgo(now - 30 * 3_600_000L, now))
    }

    @Test
    fun accountPagesDaysUseTheWordFormsOrTheWholeNumericDate() {
        val october14 = 1_760_400_000_000L // 2025-10-14 UTC
        HikiDateTime.use(DateFormat.System, TimeFormat.System)
        assertEquals("14 October", dayAndMonth(october14, 2025))
        assertEquals("14 October 2025", dayAndMonth(october14, 2026))
        HikiDateTime.use(DateFormat.Short, TimeFormat.System)
        assertEquals("14 Oct", dayAndMonth(october14, 2025))
        HikiDateTime.use(DateFormat.MonthFirst, TimeFormat.System)
        assertEquals("10/14/2025", dayAndMonth(october14, 2025))
    }

    @Test
    fun thePreferencesAreStoredPerAccountAndReachTheFormatter() {
        val storage = InMemoryKeyValueStorage()
        val editor = EditorPreferences(storage)
        editor.useAccount("server-1:jan")
        editor.setDateFormat(DateFormat.Iso)
        editor.setTimeFormat(TimeFormat.TwelveHour)
        assertEquals("iso", storage.read("account/server-1:jan/format.date"))
        assertEquals("12", storage.read("account/server-1:jan/format.time"))
        assertEquals(DateFormat.Iso, HikiDateTime.dateFormat)
        assertEquals(TimeFormat.TwelveHour, HikiDateTime.timeFormat)
        // Another account has its own (default) formats, and opening its workspace switches the formatter.
        editor.useAccount("server-1:mira")
        assertEquals(DateFormat.System, HikiDateTime.dateFormat)
        assertEquals(TimeFormat.System, HikiDateTime.timeFormat)
        editor.useAccount("server-1:jan")
        assertEquals(DateFormat.Iso, HikiDateTime.dateFormat)
        // A new start reads them back.
        assertEquals(DateFormat.Iso, EditorPreferences(storage).also { it.useAccount("server-1:jan") }.settings.value.dateFormat)
    }
}
