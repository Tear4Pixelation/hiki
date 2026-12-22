package io.hiki.core.accounts

import kotlinx.serialization.Serializable

/*
 * Guest accounts (docs/guest-accounts.md §10): the JSON seam between the server and the apps. A **guest** is someone
 * with an account who isn't an organization member (an organization guest, or a guest account fixed at sign-up); both
 * are shown as "Guest". People without an account (link holders) are never called guests here.
 */

/** `users.account_type` on the wire ([MeResponse.accountType], [OrgGuestSummary.accountType]). */
object AccountTypes {
    /** Every account that isn't a guest account (people's accounts before this feature included; the admin account too). */
    const val MEMBER: String = "member"

    /** Invited as a guest: no personal workspace, can't create workspaces, capped at Can edit / Editor (§6). */
    const val GUEST: String = "guest"
}

/** Refusal codes of guest accounts (`{"error": code}` or an [AccessRefusalBody] reason). */
object GuestRefusals {
    /** 403: a guest account tried to create a workspace (or anything only members do). */
    const val GUEST_ACCOUNT: String = "guestAccount"

    /** 409 (`notPossible` + `guestCap`): Full on a page or the workspace Admin role for a guest account (★Q5). */
    const val GUEST_CAP: String = "guestCap"

    /**
     * 403: the caller may not invite guests at all (a guest, someone outside the organization, a disabled account;
     * Q2 decided 2026-11-30: the admin account, Owners and Admins, and members from a page they can share).
     */
    const val MAY_NOT_INVITE: String = "mayNotInvite"

    /** 403: a member, while the organization's "Members may invite guests" is off. */
    const val MEMBERS_MAY_NOT_INVITE: String = "membersMayNotInvite"

    /**
     * An Owner or Admin while the server's "Owners and Admins may invite new people" is off (`MeResponse
     * .peopleInviteRefusal`, guest-accounts.md §13): the People page's Invite and "People: Invite someone" are disabled.
     */
    const val ADMIN_INVITES_OFF: String = "adminInvitesOff"

    /** 400: a member's guest invite must carry the page share it is made from. */
    const val SHARE_REQUIRED: String = "shareRequired"

    /** 409: the member already sponsors [OrgSettingsBody.guestsPerMember] guests (active guest accounts and open invites). */
    const val GUEST_LIMIT_REACHED: String = "guestLimitReached"

    /** 400: a remove-after date in the past or more than [GuestLimits.MAX_REMOVE_AFTER_DAYS] ahead. */
    const val INVALID_REMOVE_AFTER: String = "invalidRemoveAfter"

    /** 409: Make member on an account that is already an Owner, Admin or Member. */
    const val ALREADY_MEMBER: String = "alreadyMember"
}

object GuestLimits {
    /** A remove-after date is at most this far ahead (two years). */
    const val MAX_REMOVE_AFTER_DAYS: Int = 730

    /** The admin Overview's notice lists guests due for removal within this many days (§7). */
    const val DUE_SOON_DAYS: Int = 7

    /** A guest account with no access left for this many days is disabled and listed as due for removal (Q2, 2026-11-30). */
    const val NO_ACCESS_DAYS: Int = 30

    /** [OrgSettingsBody.guestsPerMember]'s default. */
    const val DEFAULT_GUESTS_PER_MEMBER: Int = 20

    /** The choices of the organization setting "Guests per member". */
    val GUESTS_PER_MEMBER_CHOICES: List<Int> = listOf(5, 10, 20, 50, 100)
}

/**
 * The one page share a guest invite may carry (★Q3): applied with the inviter's rights when the guest signs up
 * (refused quietly then if the inviter lost the right). [level] `view`, `comment` or `edit` (never `full`, ★Q5);
 * [mayAddAgents] is the per-page "May add agents" on that share (accounts.md 17). [propertyAccess] (accounts.md A16, 2026-12-02)
 * is the share's "Can view properties" / "Can edit properties": `hidden`, `read` or `edit` (core
 * [io.hiki.core.access.PropertyAccess] wire names), stored on the guest's entry as given (like any share: `edit` only
 * counts with Can edit, the level caps it when resolved); null stores none, so the guest default (`read`) applies.
 * An unknown name is refused (400 `invalidPropertyAccess`).
 */
@Serializable
data class GuestInviteShare(
    val workspaceId: String,
    val pageId: String,
    val level: String = "comment",
    val mayAddAgents: Boolean = false,
    val propertyAccess: String? = null,
)

/**
 * `POST /api/v1/guest-invites` (Q2, decided 2026-11-30: organization Owners and Admins while "may invite new people"
 * is on; any member while "Members may invite guests" is on, only with [share] and within the organization's guests per
 * member; the admin account uses `/admin/invites` with `account=guest`). [username] fixes the username (optional);
 * [removeAfter] (epoch ms, start of the day) disables the account on that date; [expiresInDays] is the link's own
 * expiry (1–30, default 7); [share] is the page share (the caller needs Full on that page). The caller becomes the
 * guest's sponsor (`invitedBy`).
 */
@Serializable
data class CreateGuestInviteRequest(
    val username: String? = null,
    val removeAfter: Long? = null,
    val expiresInDays: Int = 7,
    val share: GuestInviteShare? = null,
)

/** The answer of [CreateGuestInviteRequest] (201): the single-use link, shown once. */
@Serializable
data class GuestInviteCreated(
    val id: String,
    /** The absolute `/invite/<token>` address. */
    val url: String,
    val expiresAt: Long?,
    val removeAfter: Long? = null,
    val username: String? = null,
    val share: GuestInviteShare? = null,
)

/**
 * `DELETE /api/v1/account` (a guest deleting their own account, ★Q9; needs a password entry in the last 10 minutes,
 * else 403 `reauthRequired`). [eraseName]: the display name becomes "Former user" (★Q11). For a member's account 409
 * `notPossible` (only the admin account deletes members). 200 `{"deleted":true}`; every session of the account ends.
 */
@Serializable
data class DeleteOwnAccountRequest(val eraseName: Boolean = false)

/** The answer of `DELETE /api/v1/account`. */
@Serializable
data class DeletedAccountResponse(val deleted: Boolean = true)

/** The answer of `DELETE /api/v1/guest-invites/{id}`. */
@Serializable
data class RevokedInviteResponse(val revoked: Boolean = true)
