package io.hiki.core.accounts

import kotlinx.serialization.Serializable

/*
 * The JSON of invite links (docs/accounts.md §7a GR4, GR6; ui-groups.md §1.5, §4): what `/api/v1/w/{id}/invite-links`,
 * `/api/v1/orgs/{id}/invite-links` and `/api/v1/invite-links/{id}…` answer and take. Only the scope's admins see links
 * (GR7): everyone else gets 404 as for an unknown link. The token is sealed on the server (as share links, G-SH1) and
 * leaves it only in [InviteLinkAddress] and [InviteLinkCreated], to those admins.
 */

/** Where an invite link adds people: [kind] `org` or `workspace`, its id, and its name ("Ontic", "Ontic Labs"). */
@Serializable
data class InviteLinkScopeRef(val kind: String, val id: String, val name: String)

/** One workspace an organization link adds people to, with the role there (`admin`, `editor`, `viewer`). */
@Serializable
data class InviteLinkWorkspace(val workspaceId: String, val role: String, val name: String? = null)

/**
 * `GET …/invite-links`, a link's page: one link with what it gives and how much of it is used. [status] is one of
 * [InviteLinkStatuses]; revoked links don't appear in lists (they stay in the audit log), a link's own page may still
 * show one that was revoked a moment ago.
 */
@Serializable
data class InviteLinkSummary(
    val id: String,
    val scope: InviteLinkScopeRef,
    /** Workspace links: the role in the workspace (`admin`, `editor`, `viewer`); null = "No role" (formerly "Groups only"). */
    val role: String? = null,
    /** Organization links: the role in the organization (`member`, `admin`). */
    val orgRole: String? = null,
    /** The groups people join (workspace groups for a workspace link, organization groups for an organization link). */
    val groups: List<GroupRef> = emptyList(),
    /** Organization links: the workspaces people join, with their roles. */
    val workspaces: List<InviteLinkWorkspace> = emptyList(),
    /** Workspace links of an organization workspace: people outside the organization also join it as Members. */
    val alsoJoinOrg: Boolean = false,
    /** People without an account can create one from the link. */
    val allowNewAccounts: Boolean = false,
    val maxUses: Int,
    val useCount: Int,
    val expiresAt: Long,
    val createdBy: String? = null,
    val createdByName: String? = null,
    val createdAt: Long,
    val status: String,
    /** The expiry option chosen ([InviteLinkLifetimes]: `1d`, `7d`, `30d` or `date`); null when not recorded. */
    val lifetime: String? = null,
    /** Workspace links (M9.3): people who join also get "May add agents" here (the link editor's switch under the role). */
    val mayAddAgents: Boolean = false,
    /**
     * Workspace links of a shared workspace (2026-12-01, the coordinator's Member | Guest): [InviteLinkAccounts] `member`
     * (outsiders join the organization too, when its creator administers it) or `guest` (new accounts are guest
     * accounts: no personal workspace, at most Editor, each one counted against its creator's guests per member). Null
     * on organization links and personal workspaces' links.
     */
    val account: String? = null,
    /** Guest links: a new guest account is removed this many days after it joins (null: never; ★Q6). */
    val removeAfterDays: Int? = null,
)

/** Values of [InviteLinkSummary.account] and [CreateInviteLinkRequest.account]. */
object InviteLinkAccounts {
    const val MEMBER: String = "member"
    const val GUEST: String = "guest"
}

/** Values of [InviteLinkSummary.lifetime] (ui-groups.md §1.5 "Expires": 1 day, 7 days, 30 days, Pick a date). */
object InviteLinkLifetimes {
    const val ONE_DAY: String = "1d"
    const val SEVEN_DAYS: String = "7d"
    const val THIRTY_DAYS: String = "30d"
    const val DATE: String = "date"
    val ALL: Set<String> = setOf(ONE_DAY, SEVEN_DAYS, THIRTY_DAYS, DATE)
}

/** Values of [InviteLinkSummary.status]. */
object InviteLinkStatuses {
    const val ACTIVE: String = "active"
    const val USED_UP: String = "usedUp"
    const val EXPIRED: String = "expired"
    const val REVOKED: String = "revoked"
}

/**
 * `GET /api/v1/w/{id}/invite-links`, `GET /api/v1/orgs/{id}/invite-links` (the scope's admins): the active and used-up
 * links (revoked and expired ones leave the list, ui-groups.md §1.5), and what the caller may choose when creating one.
 */
@Serializable
data class InviteLinksResponse(
    val links: List<InviteLinkSummary>,
    /** At most [InviteLinkLimits.MAX_ACTIVE_PER_SCOPE] active links per scope; false once that many are active. */
    val canCreate: Boolean = false,
    /** The server allows organization and workspace admins to invite new users ("People without an account can create one"). */
    val newAccountsAllowed: Boolean = false,
    /** Workspace links of an organization workspace: the caller is an Owner or Admin of the organization ("Also add them to Ontic"). */
    val canAddToOrganization: Boolean = false,
    /** The groups a new link may name: the workspace's own groups, or the organization's groups (SSO groups left out). */
    val groups: List<GroupSummary> = emptyList(),
    /** Organization links: the organization's workspaces a new link may name. */
    val workspaces: List<InviteLinkWorkspace> = emptyList(),
    /**
     * Workspace links of a shared workspace: may the caller choose **Guest** (guest-accounts.md Q2's policy, the link
     * standing for the page share)? Else [guestInviteRefusal] says why ([GuestRefusals]) and Guest is disabled.
     */
    val mayInviteGuests: Boolean = false,
    val guestInviteRefusal: String? = null,
    /** With [guestInviteRefusal] `guestLimitReached`: the organization's guests per member. */
    val guestsPerMember: Int? = null,
)

/** One person who joined through a link ("Joined 15 November · new account"). */
@Serializable
data class InviteLinkJoined(
    val userId: String,
    val username: String,
    val name: String,
    val joinedAt: Long,
    val newAccount: Boolean = false,
    /** True while the join is still being applied (`reserved`); the next start of the server finishes it. */
    val pending: Boolean = false,
)

/** `GET /api/v1/invite-links/{id}`: a link's page. */
@Serializable
data class InviteLinkDetail(val summary: InviteLinkSummary, val joined: List<InviteLinkJoined>)

/** `GET /api/v1/invite-links/{id}/address`, `POST …/reset`: the link's address (`https://<server>/join/<token>`). */
@Serializable
data class InviteLinkAddress(val url: String)

/** `POST …/invite-links`: the new link and its address, shown once in "Invite link created" (Copy works again later). */
@Serializable
data class InviteLinkCreated(val link: InviteLinkSummary, val url: String)

/**
 * `POST /api/v1/w/{id}/invite-links` (workspace Admins) and `POST /api/v1/orgs/{id}/invite-links` (organization Owners
 * and Admins). Workspace links use [role] (null: "Groups only"), [groups] (workspace groups) and [alsoJoinOrg];
 * organization links use [orgRole] (`member` or `admin`), [groups] (organization groups) and [workspaces]. [maxUses]
 * 1–1,000; [expiresAt] (epoch milliseconds) at most 30 days ahead.
 */
@Serializable
data class CreateInviteLinkRequest(
    val role: String? = null,
    val orgRole: String? = null,
    val groups: List<String> = emptyList(),
    val workspaces: List<InviteLinkWorkspace> = emptyList(),
    val alsoJoinOrg: Boolean = false,
    val allowNewAccounts: Boolean = false,
    val maxUses: Int,
    val expiresAt: Long,
    /** The expiry option the creator chose ([InviteLinkLifetimes]), kept for the link's page; optional. */
    val lifetime: String? = null,
    /**
     * Workspace links of a shared workspace (M9.3): people who join also get "May add agents" there. Refused
     * (`invalidPayload`) on organization links and in personal workspaces, whose links carry groups only (M9.2).
     */
    val mayAddAgents: Boolean = false,
    /**
     * Workspace links of a shared workspace ([InviteLinkAccounts]): `member` joins outsiders to the organization too
     * (the creator an Owner or Admin of it; else the workspace only); `guest` makes new accounts guest accounts, needs
     * the guest-invite right ([GuestRefusals] otherwise), at most `editor` (`notPossible` + `guestCap`), and takes
     * [removeAfterDays]. Null: `member` when [alsoJoinOrg], else the workspace only (as before).
     */
    val account: String? = null,
    /** Guest links: days until a new guest account is removed (1–730; null: never). */
    val removeAfterDays: Int? = null,
)

/**
 * `PATCH /api/v1/invite-links/{id}`: the limits ("Changes apply to the next people who join"); null leaves a field.
 * Raising [maxUses] or [expiresAt] reopens a used-up or expired link ("Allow 10 more").
 */
@Serializable
data class UpdateInviteLinkRequest(val maxUses: Int? = null, val expiresAt: Long? = null, val lifetime: String? = null)

/** The limits of invite links (GR6, GR-7). */
object InviteLinkLimits {
    const val MIN_USES: Int = 1
    const val MAX_USES: Int = 1_000
    const val MAX_ACTIVE_PER_SCOPE: Int = 20
    const val MAX_LIFETIME_DAYS: Int = 30
}

/** Refusal reasons of the invite-link routes (`AccessRefusalBody.reason`). */
object InviteLinkRefusals {
    const val TOO_MANY_LINKS: String = "tooManyInviteLinks"
    const val INVALID_LIMITS: String = "invalidLimits"
    const val INVALID_PAYLOAD: String = "invalidPayload"
    const val NEW_ACCOUNTS_NOT_ALLOWED: String = "newAccountsNotAllowed"
}
