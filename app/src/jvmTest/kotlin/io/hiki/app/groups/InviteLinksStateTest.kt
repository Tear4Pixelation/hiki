package io.hiki.app.groups

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Invite links' logic and words (ui-groups.md §1.5) over the TEMPORARY stub. */
class InviteLinksStateTest {
    private fun state(backend: StubGroupsBackend = StubGroupsBackend(), host: RecordingGroupsHost = RecordingGroupsHost(), personal: Boolean = false) =
        stubGroupsState(backend, host, personal = personal).also { state ->
            state.invites.now = { StubGroupsBackend.NOW }
            state.invites.load()
        }

    @Test
    fun aLinksPageShowsTheExpiryOptionItsCreatorChose() {
        val day = 86_400_000L
        val now = StubGroupsBackend.NOW
        // Made with "7 days" yesterday: six days are left, and it still reads 7 days.
        assertEquals(ExpiryChoice.Week, expiryChoiceOf(io.hiki.core.accounts.InviteLinkLifetimes.SEVEN_DAYS, now + 6 * day, now))
        assertEquals(ExpiryChoice.Pick, expiryChoiceOf(io.hiki.core.accounts.InviteLinkLifetimes.DATE, now + 7 * day, now))
        // Not recorded: the day it falls on.
        assertEquals(ExpiryChoice.Week, expiryChoiceOf(null, now + 7 * day, now))
        assertEquals("30d", ExpiryChoice.Month.lifetime())
    }

    @Test
    fun theListNamesTheRoleThenTheGroupsAndTellsUsedUpApart() {
        val invites = state().invites
        val links = invites.response!!.links
        assertEquals(listOf("Editor · Reviewers", "Viewer"), links.map(::inviteLinkTitle))
        assertEquals("3 of 10 used · until 1 December · by Jan", inviteLinkSupport(links[0], StubGroupsBackend.NOW))
        assertEquals(listOf(false, true), links.map(::isUsedUp))
    }

    @Test
    fun aNewLinkIsCreatedAndShownOnceWithItsAddress() {
        val host = RecordingGroupsHost()
        val backend = StubGroupsBackend()
        val state = state(backend, host)
        val invites = state.invites
        invites.startNew()
        assertEquals("editor", invites.form.role)
        invites.form.groupIds = setOf(StubGroupsBackend.REVIEWERS)
        invites.form.maxUses = MaxUsesChoice.Fifty
        invites.form.expiry = ExpiryChoice.Month
        invites.create()
        val created = assertNotNull(invites.created)
        assertEquals("https://cloud.onticlabs.io/join/N3wT0k3nAbCd", created.url)
        assertEquals(StubGroupsBackend.NOW + 30 * 86_400_000L, created.link.expiresAt)
        assertEquals("createInviteLink editor reviewers 50", backend.calls.last())
        invites.done()
        assertNull(invites.created)
        assertEquals(MembersTab.InviteLinks, state.tab)
        assertEquals("list", host.opened.last())
    }

    @Test
    fun memberOrGuestReplacesAlsoAddThemToTheOrganization() {
        val backend = StubGroupsBackend()
        val invites = state(backend).invites
        invites.startNew()
        assertTrue(invites.accountChoiceShown)
        assertNull(invites.guestDisabledReason)
        invites.form.role = "admin"
        // A guest is at most an Editor; the removal defaults to 90 days, as single invites.
        invites.form.chooseAccount(io.hiki.core.accounts.InviteLinkAccounts.GUEST)
        assertEquals("editor", invites.form.role)
        assertEquals(90, invites.form.removeAfterDays)
        invites.form.allowNewAccounts = true
        invites.create()
        val request = assertNotNull(backend.lastInviteLinkRequest)
        assertEquals("guest", request.account)
        assertEquals(90, request.removeAfterDays)
        assertTrue(request.allowNewAccounts)
        assertTrue(!request.alsoJoinOrg)
        // Member: no removal; and a personal workspace has no choice at all.
        invites.startNew()
        invites.create()
        assertEquals("member", backend.lastInviteLinkRequest!!.account)
        assertNull(backend.lastInviteLinkRequest!!.removeAfterDays)
        assertTrue(!state(personal = true).invites.accountChoiceShown)
    }

    @Test
    fun guestIsDisabledWithTheReason() {
        val backend = StubGroupsBackend().also { it.guestInviteRefusal = io.hiki.core.accounts.GuestRefusals.GUEST_LIMIT_REACHED }
        val invites = state(backend).invites
        assertEquals("You've reached the limit of 20 guests", invites.guestDisabledReason)
        invites.startNew()
        invites.form.chooseAccount(io.hiki.core.accounts.InviteLinkAccounts.GUEST)
        assertTrue(!invites.newAccountsOffered(invites.form), "no guest accounts from it")
    }

    @Test
    fun customUsesAndPickedDatesKeepTheBounds() {
        val form = NewInviteLinkForm(personal = false)
        form.maxUses = MaxUsesChoice.Custom
        form.customUses = "1001"
        assertNull(form.uses)
        assertEquals("1 to 1,000", form.usesError)
        form.customUses = "250"
        assertEquals(250, form.uses)
        val now = StubGroupsBackend.NOW
        val today = now / 86_400_000L
        assertNotNull(expiryOf(ExpiryChoice.Pick, today + 30, now))
        assertNull(expiryOf(ExpiryChoice.Pick, today + 31, now))
        assertNull(expiryOf(ExpiryChoice.Pick, today - 1, now))
        assertEquals(ExpiryChoice.Week, expiryChoiceOf(now + 7 * 86_400_000L, now))
        assertEquals(MaxUsesChoice.Custom, maxUsesChoiceOf(25))
    }

    @Test
    fun aPersonalWorkspacesLinkJoinsItsGroupsOnlyByDefault() {
        val form = NewInviteLinkForm(personal = true)
        assertNull(form.role)
    }

    @Test
    fun allowMoreReopensAUsedUpLink() {
        val host = RecordingGroupsHost()
        val backend = StubGroupsBackend()
        val invites = state(backend, host).invites
        val usedUp = invites.response!!.links.first { it.id == StubGroupsBackend.L_VIEWER }
        assertEquals(10, InviteLinksState.moreUsesOf(usedUp))
        invites.allowMore(usedUp)
        assertEquals("10 more people can join with this link", host.snackbars.last().first)
        assertEquals(20, invites.details[StubGroupsBackend.L_VIEWER]!!.summary.maxUses)
    }

    @Test
    fun revokeHasUndoAndCopyFetchesTheAddress() {
        val host = RecordingGroupsHost().apply { useActions = true }
        val backend = StubGroupsBackend()
        val invites = state(backend, host).invites
        invites.revoke(StubGroupsBackend.L_REVIEWERS)
        assertEquals("Link revoked. People who joined stay" to "Undo", host.snackbars.last())
        assertEquals(listOf("revokeInviteLink l-reviewers", "restoreInviteLink l-reviewers"), backend.calls)
        assertTrue(invites.response!!.links.any { it.id == StubGroupsBackend.L_REVIEWERS })
        invites.copy(StubGroupsBackend.L_REVIEWERS)
        assertEquals("https://cloud.onticlabs.io/join/T7vQ2mXp9LkA", invites.addresses[StubGroupsBackend.L_REVIEWERS])
        assertEquals("Link copied", host.snackbars.last().first)
    }

    @Test
    fun removingSomeoneWhoJoinedAsksFirst() {
        val backend = StubGroupsBackend()
        val state = state(backend)
        state.invites.loadLink(StubGroupsBackend.L_REVIEWERS)
        state.invites.askRemoveJoined(StubGroupsBackend.L_REVIEWERS, StubGroupsBackend.BEN, "Ben Hartmann")
        val confirm = state.dialog as GroupsDialog.Confirm
        assertEquals("Remove Ben Hartmann?", confirm.title)
        state.confirm()
        assertEquals("removeJoined l-reviewers ben", backend.calls.last())
        assertTrue(state.invites.details[StubGroupsBackend.L_REVIEWERS]!!.joined.none { it.userId == StubGroupsBackend.BEN })
    }
}
