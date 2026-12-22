package io.hiki.app.properties

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PropertiesHelpersTest {
    @Test
    fun calendarDatesKnowTheirWeekdayAndFormat() {
        assertEquals(3, CalendarDate(1970, 1, 1).mondayBasedWeekday) // a Thursday
        assertEquals(5, CalendarDate(2026, 11, 14).mondayBasedWeekday) // a Saturday
        assertEquals(6, CalendarMonth(2026, 11).leadingBlanks) // 1 Nov 2026 is a Sunday
        assertEquals(CalendarMonth(2027, 1), CalendarMonth(2026, 12).plusMonths(1))
        assertEquals(CalendarMonth(2025, 12), CalendarMonth(2026, 1).plusMonths(-1))
        assertEquals("21 Nov 2026", formatDate(CalendarDate(2026, 11, 21)))
        assertEquals("21 Nov 2026, 09:00", formatDateTime("2026-11-21T09:00:00Z"))
        assertNull(CalendarDate.parse("2026-02-30"))
        assertEquals("2024-02-29", CalendarDate.parse("2024-02-29")?.iso)
    }

    @Test
    fun tagsAcceptSpacesCommasAndHashes() {
        assertEquals(listOf("a", "b", "c"), parseTags("#a #b, c ##a"))
        assertEquals(emptyList(), parseTags("  , # "))
    }

    @Test
    fun numbersAreNormalizedOrRejected() {
        assertEquals("3.5", normalizeNumber(" 3,5 "))
        assertEquals("12", normalizeNumber("+12"))
        assertEquals("-1e3", normalizeNumber("-1e3"))
        assertNull(normalizeNumber("many"))
        assertNull(normalizeNumber("007"))
    }
}
