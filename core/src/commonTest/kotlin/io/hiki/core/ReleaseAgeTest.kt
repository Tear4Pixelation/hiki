package io.hiki.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReleaseAgeTest {
    @Test
    fun epochDaysMatchKnownDates() {
        assertEquals(0L, ReleaseAge.epochDayOf("1970-01-01"))
        assertEquals(20425L, ReleaseAge.epochDayOf("2025-12-03"))
        assertEquals(ReleaseAge.epochDayOf("2026-12-01")!! + 1, ReleaseAge.epochDayOf("2026-12-02"))
        assertEquals(ReleaseAge.epochDayOf("2028-02-28")!! + 1, ReleaseAge.epochDayOf("2028-02-29"))
        assertEquals(ReleaseAge.epochDayOf("2026-12-31")!! + 1, ReleaseAge.epochDayOf("2027-01-01"))
    }

    @Test
    fun notADateIsNull() {
        assertNull(ReleaseAge.epochDayOf(null))
        assertNull(ReleaseAge.epochDayOf("2026-13-01"))
        assertNull(ReleaseAge.epochDayOf("2026-02-29"))
        assertNull(ReleaseAge.epochDayOf("26.12.4.0"))
        assertNull(ReleaseAge.epochDayOf("2026-12-2"))
    }

    @Test
    fun daysBehindIsTheServerDateMinusTheAppDate() {
        assertEquals(5, ReleaseAge.daysBehind("2026-11-27", "2026-12-02"))
        assertEquals(36, ReleaseAge.daysBehind("2026-10-27", "2026-12-02"))
        assertEquals(366, ReleaseAge.daysBehind("2027-12-02", "2028-12-02"))
    }

    @Test
    fun theSameDayCountsAsOneAndUnknownOrReversedIsNull() {
        assertEquals(1, ReleaseAge.daysBehind("2026-12-02", "2026-12-02"))
        assertNull(ReleaseAge.daysBehind("2026-12-03", "2026-12-02"))
        assertNull(ReleaseAge.daysBehind(null, "2026-12-02"))
        assertNull(ReleaseAge.daysBehind("2026-12-02", "soon"))
    }

    @Test
    fun textsForPeople() {
        assertEquals("1 day", ReleaseAge.daysText(1))
        assertEquals("5 days", ReleaseAge.daysText(5))
        assertEquals("2 Dec 2026", ReleaseAge.displayDate("2026-12-02"))
        assertEquals("Hiki 26.11.1.1 · 27 Nov 2026", ReleaseAge.releaseLine("26.11.1.1", "2026-11-27"))
        assertEquals("Hiki 0.9.4.1", ReleaseAge.releaseLine("0.9.4.1", null))
        assertNull(ReleaseAge.releaseLine(null, "2026-11-27"))
    }

    @Test
    fun thisBuildHasAReleaseVersionAndDate() {
        assertTrue(Regex("""\d+\.\d+\.\d+\.\d+""").matches(HikiRelease.VERSION), HikiRelease.VERSION)
        assertTrue(ReleaseAge.epochDayOf(HikiRelease.RELEASE_DATE) != null, HikiRelease.RELEASE_DATE)
    }
}
