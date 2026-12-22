package io.hiki.core.accounts

import kotlinx.serialization.Serializable

/*
 * JSON wire types of organizations (docs/accounts.md A8, A9, A16, A26, A32; "UI-facing API" Organization settings),
 * shared by the server and the apps. Roles are core `OrgRole.wireName` (`owner`, `admin`, `member`, `guest`), access
 * `OrgAccess.wireName` (`open`, `closed`, `private`), workspace roles `WorkspaceRole.wireName`. Refusals are
 * [AccessRefusalBody]: `notFound` (404, also for an organization the caller isn't in), `readOnly` + a reason
 * (`needsOrgAdmin`, `needsOrgOwner`, `guestsNotAllowed`, `notInOrganization`, `cannotCreateWorkspaces`) or `notPossible`
 * + a reason (`lastOwner`); dangerous actions answer 403 `reauthRequired` (A32).
 */

/** `GET /api/v1/orgs`: every organization where the caller is an Owner, Admin or Member. */
@Serializable
data class OrganizationsResponse(val organizations: List<OrgSummary>)

/** An organization's settings (A8 `OrgSettings`). [require2fa] is stored, not enforced ("Later"). */
@Serializable
data class OrgSettingsBody(
    val allowGuests: Boolean = true,
    val allowPublicLinks: Boolean = true,
    val membersMayCreateWorkspaces: Boolean = true,
    val require2fa: Boolean = false,
    /** "Members may create organization groups" (§7a decision 2): off by default. */
    val membersMayCreateGroups: Boolean = false,
    /** "Allow publishing" (docs/publish.md §1): off, no workspace of the organization can publish pages. */
    val allowPublishing: Boolean = true,
    /**
     * "Members may invite guests" (guest-accounts.md Q2, decided 2026-11-30): any member may invite a guest from a page
     * they can share, the invite carrying that page share. Owners and Admins keep their own right ("may invite new people").
     */
    val membersMayInviteGuests: Boolean = true,
    /**
     * The most guests one member sponsors at a time: their active guest accounts plus their open guest invites (Owners,
     * Admins and the admin account have no limit). One of [GuestLimits.GUESTS_PER_MEMBER_CHOICES].
     */
    val guestsPerMember: Int = GuestLimits.DEFAULT_GUESTS_PER_MEMBER,
    /** docs/scheduler.md §4.4: the daily checks' switches and thresholds (Organization › Checks). */
    val checks: io.hiki.core.checks.CheckSettings = io.hiki.core.checks.CheckSettings(),
)

/** `GET /api/v1/orgs/{id}` (members of the organization): its name, the caller's role and its settings. */
@Serializable
data class OrgDetails(
    val id: String,
    val name: String,
    val myRole: String,
    val createdAt: Long,
    val settings: OrgSettingsBody,
    /** The server allows public links at all (the organization's switch is disabled with "Off for the server" otherwise). */
    val serverAllowsPublicLinks: Boolean = true,
)

/**
 * `PATCH /api/v1/orgs/{id}` body (Owners rename; Owners and Admins change the switches). Fields left null stay as
 * they are. Answers the [OrgDetails] after it.
 */
@Serializable
data class UpdateOrganizationRequest(
    val name: String? = null,
    val allowGuests: Boolean? = null,
    val allowPublicLinks: Boolean? = null,
    val membersMayCreateWorkspaces: Boolean? = null,
    val membersMayCreateGroups: Boolean? = null,
    val allowPublishing: Boolean? = null,
    val membersMayInviteGuests: Boolean? = null,
    /** One of [GuestLimits.GUESTS_PER_MEMBER_CHOICES]; anything else is refused (`notPossible` + `invalidLimit`). */
    val guestsPerMember: Int? = null,
)

/** One member of an organization (Owner, Admin or Member) with the number of its workspaces they are in. */
@Serializable
data class OrgMemberSummary(
    val userId: String,
    val username: String,
    val name: String,
    val orgRole: String,
    /** Organization workspaces they are a member of (implicit admins count every workspace). */
    val workspaces: Int,
)

/**
 * `GET /api/v1/orgs/{id}/members` (Owners and Admins): the members by role then name. [canManageOwners] (the caller is
 * an Owner) enables Owner choices; [ownerCount] disables the last Owner's role button.
 */
@Serializable
data class OrgMembersResponse(
    val members: List<OrgMemberSummary>,
    val canManageOwners: Boolean = false,
    val ownerCount: Int = 0,
)

/** `POST /api/v1/orgs/{id}/members` body: an existing user by exact username, with `admin`, `member` or `owner`. */
@Serializable
data class AddOrgMemberRequest(val username: String, val role: String)

/** `PATCH /api/v1/orgs/{id}/members/{userId}` body. */
@Serializable
data class ChangeOrgRoleRequest(val role: String)

/** What one guest reaches in one organization workspace. */
@Serializable
data class OrgGuestWorkspace(val workspaceId: String, val name: String, val pagesVisible: Int, val pagesEditable: Int)

/** A guest of an organization (A8: tracked from their page and type grants), per workspace. */
@Serializable
data class OrgGuestSummary(
    val userId: String,
    val username: String,
    val name: String,
    val workspaces: List<OrgGuestWorkspace>,
    /** guest-accounts.md §10: `guest` for a guest account (its menu offers Make member), `member` for an organization guest. */
    val accountType: String = AccountTypes.MEMBER,
    /** A guest account's remove-after date (epoch ms), or null. */
    val removeAfter: Long? = null,
    /** Who invited the guest account (shown name), or null. */
    val invitedBy: String? = null,
    /** False once the account is disabled (a remove-after date passed, or an admin disabled it). */
    val active: Boolean = true,
)

/** `GET /api/v1/orgs/{id}/guests` (Owners and Admins). */
@Serializable
data class OrgGuestsResponse(val guests: List<OrgGuestSummary>, val allowGuests: Boolean)

/** One organization workspace as its admins see it (A32 "Workspaces"). */
@Serializable
data class OrgWorkspaceSummary(
    val workspaceId: String,
    val name: String,
    val orgAccess: String,
    /** The role of members joining an Open workspace (`editor` by default, A9 `joinRole`). */
    val joinRole: String,
    val members: Int,
    val guests: Int,
    /** Active share links (M8.5; 0 until links exist). */
    val links: Int = 0,
)

/** `GET /api/v1/orgs/{id}/workspaces` (Owners and Admins). */
@Serializable
data class OrgWorkspacesResponse(val workspaces: List<OrgWorkspaceSummary>)

/**
 * `PATCH /api/v1/w/{id}/settings` body (workspace Admins of an organization workspace): `orgAccess` and the join role
 * (`editor` or `viewer`). Answers the [WorkspaceMetadata] after it.
 */
@Serializable
data class WorkspaceSettingsRequest(val orgAccess: String? = null, val joinRole: String? = null)

/**
 * `PUT /api/v1/w/{id}/types/{typeId}/grants` body (A13 type grants, A26 "Its pages"; workspace Admins): the subject
 * ([subject] `user` with [userId], `orgMembers`, or `workspaceMembers`), the schema facet (`none`, `view`, `edit`) and
 * the pages facet (`none`, `view`, `edit`, `full`). Both `none` removes the grant. Answers [TypeGrantsResponse].
 */
@Serializable
data class SetTypeGrantRequest(val subject: String, val userId: String? = null, val schema: String, val pages: String)

/** One type grant as the type share dialog lists it. */
@Serializable
data class TypeGrantSummary(val subject: String, val userId: String? = null, val name: String? = null, val schema: String, val pages: String)

/** `GET /api/v1/w/{id}/types/{typeId}/grants` (workspace Admins). */
@Serializable
data class TypeGrantsResponse(val grants: List<TypeGrantSummary>)

/**
 * `POST /api/v1/w/{id}/templates` body (A26 "Its definition as a template"; workspace Admins): the types to share
 * (at least one, at most 20) and the audience: `signedIn` (anyone with an account on this server) or `organization`
 * (members of the workspace's organization; organization workspaces only).
 */
@Serializable
data class CreateTemplateShareRequest(val typeIds: List<String>, val audience: String = "signedIn")

/** A template share: [path] is `/api/v1/templates/{shareId}`; [typeNames] are the shared types' names now. */
@Serializable
data class TemplateShareSummary(
    val shareId: String,
    val workspaceId: String,
    val typeIds: List<String>,
    val typeNames: List<String>,
    val audience: String,
    val createdAt: Long,
    val path: String,
)

/** `GET /api/v1/w/{id}/templates` (workspace Admins): the workspace's active template shares. */
@Serializable
data class TemplateSharesResponse(val shares: List<TemplateShareSummary>)

/** Values of [CreateTemplateShareRequest.audience]. */
object TemplateAudiences {
    const val SIGNED_IN: String = "signedIn"
    const val ORGANIZATION: String = "organization"
}
