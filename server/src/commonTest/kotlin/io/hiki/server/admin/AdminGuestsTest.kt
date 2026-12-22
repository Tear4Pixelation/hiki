package io.hiki.server.admin

import kotlin.time.Duration.Companion.days
import kotlin.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The admin pages' guest-account pieces (guest-accounts.md §2, §7): Remove after, and the Invite dialog's markup. */
class AdminGuestsTest {
    private val now = Instant.parse("2026-11-30T12:00:00Z")

    @Test
    fun datesRoundTripAsTheStartOfTheDayInUtc() {
        val day = assertNotNull(AdminGuests.dayStart("2027-01-12"))
        assertEquals(Instant.parse("2027-01-12T00:00:00Z"), day)
        assertEquals("2027-01-12", AdminGuests.isoDay(day))
        assertEquals("2028-02-29", AdminGuests.isoDay(assertNotNull(AdminGuests.dayStart("2028-02-29"))))
        assertNull(AdminGuests.dayStart("12.01.2027"))
        assertNull(AdminGuests.dayStart("2027-13-01"))
    }

    @Test
    fun removeAfterReadsNeverDaysAndAFutureDate() {
        assertNull(AdminGuests.removeAfter("never", null, now).at)
        assertEquals(now + 30.days, AdminGuests.removeAfter("30", null, now).at)
        assertEquals(now + 90.days, AdminGuests.removeAfter("90", null, now).at)
        assertEquals(Instant.parse("2027-01-12T00:00:00Z"), AdminGuests.removeAfter("date", "2027-01-12", now).at)
        assertEquals("Pick a date after today", AdminGuests.removeAfter("date", "2026-11-01", now).error)
        assertEquals("Pick a date", AdminGuests.removeAfter("date", "", now).error)
    }

    @Test
    fun theInviteDialogOffersMemberOrGuestWithoutTheScript() {
        val member = AdminDialogs.invite("token", "/admin/invites", emptyList(), null, null, null, emptyMap()).toString()
        assertTrue("name=\"account\" value=\"member\" checked" in member, member)
        assertTrue("class=\"if-member\"" in member && "class=\"if-guest remove-after\"" in member)
        assertTrue("name=\"removeAfterDate\"" in member && "type=\"date\"" in member)
        val guest = AdminDialogs.invite("token", "/admin/invites", null, "lukas.g", null, "7", mapOf("removeAfterDate" to "Pick a date"), kind = AdminDialogs.InviteKind(guest = true, removeAfter = "date"), action = "/admin/account-invites").toString()
        assertTrue("name=\"account\" value=\"guest\" checked" in guest, guest)
        assertTrue("action=\"/admin/account-invites\"" in guest)
        assertTrue("Also join a workspace" !in guest, "the Owners' dialog has no workspace rows")
        assertTrue("Pick a date" in guest)
    }
}
