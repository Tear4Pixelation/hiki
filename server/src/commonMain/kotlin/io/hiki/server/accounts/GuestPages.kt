package io.hiki.server.accounts

import io.hiki.core.access.UserId
import io.hiki.core.accounts.CreateGuestInviteRequest
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

/**
 * What the served pages show and do about guest accounts (guest-accounts.md): the admin area (Accounts, an account's
 * page, the Overview, Sign-up & invites, the Owners' People), the invite page and `/account`. Reads [User]'s guest
 * fields and [GuestAccounts]; the forms' own handlers are the backend's (§10.1).
 */
internal object GuestPages {
    /** A guest account's facts for the admin pages: who invited it, when, and its remove-after date. */
    class GuestFacts(val invitedBy: String?, val invitedAt: Instant?, val removeAfter: Instant?)

    /**
     * A guest account whose remove-after date is near ([disabled] false) or past (disabled on it), or ([noAccess]) one
     * disabled after [io.hiki.core.accounts.GuestLimits.NO_ACCESS_DAYS] days without access ([removeAfter] is then the
     * day it was disabled).
     */
    class DueGuest(val user: User, val removeAfter: Instant, val disabled: Boolean, val invitedBy: String?, val noAccess: Boolean = false)

    /** Shown when the server refuses a guest action the page offered (a race, or a setting changed meanwhile). */
    const val NOT_POSSIBLE: String = "That isn’t possible any more. Reload the page."

    private suspend fun inviterName(accounts: Accounts, user: User): String? = user.invitedBy?.let { accounts.user(it)?.shownName }

    /** The account's guest facts, or null for a member account. */
    suspend fun guestFacts(accounts: Accounts, userId: UserId): GuestFacts? {
        val user = accounts.user(userId)?.takeIf { it.isGuestAccount } ?: return null
        return GuestFacts(inviterName(accounts, user), user.createdAt, user.removeAfter)
    }

    /** The guest accounts among [userIds]. */
    suspend fun guestIds(accounts: Accounts, userIds: Collection<UserId>): Set<UserId> {
        val guests = accounts.guests.ensureLoaded()
        return userIds.filterTo(HashSet()) { it in guests }
    }

    /** Guest accounts due for removal within 7 days, then the ones disabled on their date (★Q6 A). */
    suspend fun dueForRemoval(accounts: Accounts): List<DueGuest> {
        val due = accounts.guests.dueForRemoval().mapNotNull { user -> user.removeAfter?.let { DueGuest(user, it, disabled = false, inviterName(accounts, user)) } }
        val now = accounts.clock.now()
        val expired = accounts.guests.expired().mapNotNull { user ->
            val removal = user.removeAfter?.takeIf { it <= now }
            if (removal != null) return@mapNotNull DueGuest(user, removal, disabled = true, inviterName(accounts, user))
            val since = accounts.guests.noAccessSince(user.id) ?: return@mapNotNull null
            DueGuest(user, since + io.hiki.core.accounts.GuestLimits.NO_ACCESS_DAYS.days, disabled = true, inviterName(accounts, user), noAccess = true)
        }
        return expired + due
    }

    /** Whether [payload] creates a guest account. */
    fun isGuestInvite(payload: InvitePayload): Boolean = payload.guest

    /** The remove-after date a guest invite gives the account, or null. */
    fun inviteRemoveAfter(payload: InvitePayload): Instant? = payload.removeAfter?.takeIf { payload.guest }?.let(Instant::fromEpochMilliseconds)

    /**
     * An Owner's or Admin's single-use account invite from People → Invite (guest-accounts.md §2, ★Q2: the server's
     * "Owners and Admins may invite new people" covers both kinds): a guest invite through [guestInvites] (the service
     * behind `POST /api/v1/guest-invites`), a member invite that joins the server's organization. The link's address,
     * or the refusal's message.
     */
    suspend fun createOrgInvite(
        accounts: Accounts,
        guestInvites: io.hiki.server.workspaces.GuestInvites,
        orgId: String,
        guest: Boolean,
        username: String?,
        removeAfter: Instant?,
        lifetimeDays: Int,
        actor: Actor.Person,
    ): Result<String> {
        // Without a page share: only the rights of Owners and Admins (members invite guests only from a page they share).
        if (accounts.guests.inviteRefusal(actor.userId, carriesShare = false) != null) return Result.failure(IllegalStateException("This server doesn’t let Owners and Admins invite new people."))
        if (guest) {
            val request = CreateGuestInviteRequest(username = username, removeAfter = removeAfter?.toEpochMilliseconds(), expiresInDays = lifetimeDays)
            return when (val answer = guestInvites.create(actor.userId, actor.sessionId, request)) {
                is io.hiki.server.workspaces.GuestInvites.Answer.Created -> Result.success(answer.value.url)
                is io.hiki.server.workspaces.GuestInvites.Answer.Refused -> Result.failure(IllegalStateException(refusalText(answer.error, answer.reason)))
            }
        }
        val payload = InvitePayload(username = username, orgId = orgId, orgRole = "member")
        return when (val result = accounts.admin.createInvite(payload, kotlin.time.Duration.parse("${lifetimeDays}d"), actor)) {
            is AdminResult.Done -> Result.success(accounts.config.publicOrigin + result.value.path)
            is AdminResult.Failed -> Result.failure(IllegalStateException(result.refusals.byField.values.firstOrNull()?.let(AuthPages::fieldMessage) ?: NOT_POSSIBLE))
        }
    }

    private fun refusalText(error: String, reason: String?): String = when (reason ?: error) {
        "usernameTaken" -> "That username is taken."
        "usernameInvalid" -> "3–32 characters: a–z, 0–9, dot, dash, underscore."
        "invalidRemoveAfter" -> "Pick a date after today and within two years."
        "mayNotInvite", "shareRequired" -> "You can’t invite guests on this server."
        "membersMayNotInvite" -> "Members can’t invite guests here."
        "guestLimitReached" -> "You’ve invited as many guests as members may."
        else -> NOT_POSSIBLE
    }

    /** A guest account deletes itself (★Q9; re-auth checked by the route): true once deleted. */
    suspend fun deleteOwnAccount(accounts: Accounts, userId: UserId, eraseName: Boolean, actor: Actor): Boolean =
        accounts.admin.deleteUser(userId, actor, eraseName, bySelf = true) is AdminResult.Done
}
