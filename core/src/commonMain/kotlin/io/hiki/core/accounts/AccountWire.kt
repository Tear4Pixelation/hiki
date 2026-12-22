package io.hiki.core.accounts

import kotlinx.serialization.Serializable

/*
 * JSON wire types of hosted mode's identity and workspace API (docs/accounts.md §11.3, "UI-facing API"), shared by the
 * server and the apps. Times are epoch milliseconds. Errors are `{"error": code}` (sync routes add
 * `serverOpsVersion`); 401 `sessionRevoked` is a [SessionEndedBody].
 */

/** `POST /api/v1/auth/app/token` body (A36): the one-time code from the browser redirect, the PKCE verifier, the redirect. */
@Serializable
data class AppTokenRequest(val code: String, val verifier: String, val redirect: String)

/**
 * The signed-in account, `GET /api/v1/me` (and inside [AppTokenResponse]). Feeds the app's "Servers and accounts"
 * (ui-login.md §4, question 5 A: the security summary rows).
 */
@Serializable
data class MeResponse(
    val id: String,
    val username: String,
    val displayName: String,
    /** `Admin` or `User`: the app shows "Server administration" (opening `/admin` in the browser) to admins. */
    val serverRole: String,
    val createdAt: Long,
    /** "Changed 14 October"; null if never set. */
    val passwordChangedAt: Long?,
    val twoFactor: Boolean,
    val recoveryCodesLeft: Int,
    /**
     * Guest accounts (guest-accounts.md §10): `member` or `guest` ([AccountTypes]). A guest account has no personal
     * workspace and can't create workspaces: the app hides workspace creation and shows the "Nothing shared with you
     * yet" state when it has no workspaces (§4); it may delete its own account (`DELETE /api/v1/account`).
     */
    val accountType: String = AccountTypes.MEMBER,
    /** A guest account's remove-after date (epoch ms): disabled on that day (★Q6); null: none. */
    val removeAfter: Long? = null,
    /** The shown name of who invited this account (the "No access yet" page's "Invited by …"); null if unknown. */
    val invitedBy: String? = null,
    /**
     * True if this account may create guest invites (`POST /api/v1/guest-invites`, Q2 decided 2026-11-30: Owners and
     * Admins; members while "Members may invite guests" is on and below their guests per member, from a page they share).
     */
    val mayInviteGuests: Boolean = false,
    /**
     * With [mayInviteGuests] false: why ([GuestRefusals]; guest-accounts.md §13: "Share: Invite a guest" is listed
     * disabled with the reason). Null otherwise; older servers send none.
     */
    val guestInviteRefusal: String? = null,
    /** With [guestInviteRefusal] `guestLimitReached`: the organization's guests per member. */
    val guestsPerMember: Int? = null,
    /**
     * Owners and Admins of the server organization only (§13: the People page's Invite, "People: Invite someone"):
     * `adminInvitesOff` while the server's "Owners and Admins may invite new people" is off; null when they may.
     */
    val peopleInviteRefusal: String? = null,
    /**
     * False for a guest account without any page share that carries "May add agents" (Q7): agents, keys and OAuth
     * connections are refused (403 `guestAccount`) and the app hides Settings → Agents. Always true for members.
     */
    val mayHaveAgents: Boolean = true,
)

/**
 * An app session (A3, A36). Keep [token] in the OS keystore (else a `0600` file) and send it as `Authorization: Bearer`.
 * Rotate after [rotateAfter] with `POST /api/v1/session/rotate`; the session idles out at [idleExpiresAt] (90 days,
 * pushed forward by use).
 */
@Serializable
data class AppTokenResponse(
    val token: String,
    val sessionId: String,
    val rotateAfter: Long,
    val idleExpiresAt: Long,
    val user: MeResponse,
)

/** `POST /api/v1/session/rotate`: the new token; the old one works 60 s more, then presenting it revokes the session. */
@Serializable
data class RotateResponse(val token: String, val rotateAfter: Long, val idleExpiresAt: Long)

/** `POST /api/v1/sessions/revoke-others`, `DELETE /api/v1/sessions/{id}`, `POST /api/v1/session/logout`: how many ended. */
@Serializable
data class RevokedResponse(val revoked: Int)

/**
 * The body of 401 `sessionRevoked` (A3; reasons per ui-login.md question 8, behind the server's
 * `SessionService.explainEndedSessions`): `{"error":"sessionRevoked","reason":"revokedByUser","endedAt":…,
 * "endedByDevice":"Firefox on Linux"}`. Only the holder of the session's own secret ever gets it.
 */
@Serializable
data class SessionEndedBody(
    val error: String = "sessionRevoked",
    /** [SessionEndReasons]: `expired`, `revokedByUser`, `revokedByAdmin`, `passwordChanged`, `disabled`, `possibleTheft`. */
    val reason: String? = null,
    /** Epoch milliseconds, when known. */
    val endedAt: Long? = null,
    /** For `revokedByUser` from another of the user's devices: that device's name. */
    val endedByDevice: String? = null,
)

/** The values of [SessionEndedBody.reason] (the server's `SessionEndReason.code`). */
object SessionEndReasons {
    const val EXPIRED: String = "expired"
    const val REVOKED_BY_USER: String = "revokedByUser"
    const val REVOKED_BY_ADMIN: String = "revokedByAdmin"
    const val PASSWORD_CHANGED: String = "passwordChanged"
    const val DISABLED: String = "disabled"
    const val POSSIBLE_THEFT: String = "possibleTheft"

    /**
     * Not a session end on the server: the request expected another user than its session's (the web app's
     * `Hiki-Expect-User`, gap G-W1), because another account signed in in this browser. The app shows that account
     * as signed out ("Another account signed in"); its pages stay editable here.
     */
    const val ANOTHER_ACCOUNT: String = "anotherAccount"

    /**
     * Not a session end either (M9.7, accounts.md item 19): the credential is **the admin account's**, which runs the
     * server and never uses the app, the API or sync. The app shows it signed out with that reason.
     */
    const val ADMIN_ACCOUNT_ONLY: String = "adminAccountOnly"
}

/**
 * One workspace of the signed-in user (`GET /api/v1/workspaces`; the switcher, A9, A36): a workspace they are a member
 * of (personal ones included) or a guest in (page grants only, "Shared with me").
 */
@Serializable
data class WorkspaceSummary(
    val id: String,
    val name: String,
    /** [WorkspaceRelations]: `member` or `guest`. */
    val relation: String,
    /**
     * The caller's own role (`admin`, `editor`, `commenter`, `viewer`); null for guests through page grants. A guest an
     * admin added to an organization workspace (`relation == "guest"`) has the role they were given there.
     */
    val role: String? = null,
    /** True if the caller owns it (their personal workspace: implicit, irremovable Admin). */
    val ownedByMe: Boolean = false,
    /** `user` (personal workspace) or `org` (organization workspace, M8.6). */
    val ownerKind: String = "user",
    /** The organization of an organization workspace (M8.6) for its members; null for personal ones and for guests. */
    val organizationId: String? = null,
    /**
     * The organization's name for an organization workspace ("Personal" in the UI when null). Its guests get it too (the
     * user, 2026-11-17: they see the organization's name in the footer and the switcher; never its id, members or other
     * workspaces).
     */
    val organizationName: String? = null,
    /** The workspace's icon for members and guests; null when none is set (initials stand in). */
    val icon: WorkspaceIcon? = null,
    /** Why the caller has [role]: [MemberRoleSources] (`direct`, `ownerUser`, `orgAdmin` from M8.6); null for guests. */
    val roleSource: String? = null,
    /** True when the caller can't edit anything here by role (a Viewer): the switcher's "View only" hint. Guests: false. */
    val viewOnly: Boolean = false,
    /** Organization workspaces: `open`, `closed` or `private` (core `OrgAccess.wireName`, A9); null for personal ones. */
    val orgAccess: String? = null,
    /**
     * §7a GR5 "New": the caller reached it without their own action (through a group, or an admin added them) and hasn't
     * opened it, pressed Got it or hidden it yet (`POST /api/v1/me/seen/workspaces/{id}` clears it).
     */
    val isNew: Boolean = false,
    /** §7a GR5: the caller hid it (`PUT /api/v1/me/hidden/workspaces/{id}`): leave it out of the switcher, don't sync it. */
    val hidden: Boolean = false,
    /** The groups that give the caller a role or pages here ("because you're in Engineering"); empty when none. */
    val reachedVia: List<GroupRef> = emptyList(),
)

/**
 * One organization of the caller (the switcher's group headers, ui-app-identity.md G-ID2; Settings → Administration):
 * [myRole] is `owner`, `admin`, `member` or `guest` (core `OrgRole.wireName`). [canCreateWorkspaces] offers it as an
 * owner in "New workspace…"; [administers] (Owner or Admin) shows its row in Settings → Administration, which opens
 * [adminUrl] (the organization scope of the admin frame, `/admin/o/{id}`) in the browser.
 */
@Serializable
data class OrgSummary(
    val id: String,
    val name: String,
    val myRole: String,
    val canCreateWorkspaces: Boolean = false,
    val administers: Boolean = false,
    /** Server-relative path of the organization's administration pages; null unless [administers]. */
    val adminUrl: String? = null,
)

/**
 * A workspace's uploaded icon (shown before its name at the top left of the sidebar and in the switcher; initials when
 * absent). [url] is `/api/v1/w/{id}/icon?v=<hash>`: fetch it with the session's credential and cache it by [hash] (the
 * SHA-256 of the PNG, lowercase hex); a new upload changes the hash. 256 × 256 PNG. Members only: guests and everyone
 * else get no icon (initials) and 404 on the URL.
 */
@Serializable
data class WorkspaceIcon(val url: String, val hash: String)

/**
 * `GET /api/v1/w/{id}/storage`: what the workspace takes against its quota (ui-storage.md, the details dialog's
 * **Storage** row). A workspace's size reveals how much content exists, so only callers who see all of it get this:
 * workspace Admins (Full everywhere, never restricted) and server admins; other members 403, everyone else 404.
 */
@Serializable
data class WorkspaceStorage(
    /** Bytes the workspace takes (database plus uploads), as `/admin/storage` measures it. */
    val usedBytes: Long,
    /** The quota that applies to it in bytes; 0 for its own **No limit** (and while [limitsOn] is false). */
    val quotaBytes: Long,
    /** False when a server admin turned storage limits off: no workspace is full, usage alone is shown. */
    val limitsOn: Boolean,
)

/**
 * `GET /api/v1/w/{id}`: the workspace's own metadata for the sidebar header, the footer ("Personal" for a personal
 * workspace, the organization's name for an organization workspace, M8.6) and the switcher. [icon] is null for guests
 * and when none is set; [organizationName] is null for personal workspaces (the UI shows "Personal").
 */
@Serializable
data class WorkspaceMetadata(
    val id: String,
    val name: String,
    /** [WorkspaceRelations]: `member` or `guest`. */
    val relation: String,
    val role: String? = null,
    val ownedByMe: Boolean = false,
    /** `user` (personal) or `org` (organization, M8.6). */
    val ownerKind: String = "user",
    /** The organization's id, for its members only. */
    val organizationId: String? = null,
    /** The organization's name, for members and guests alike (2026-11-17); null for personal workspaces. */
    val organizationName: String? = null,
    val icon: WorkspaceIcon? = null,
    /** Organization workspaces, for the organization's members: `open`, `closed` or `private`; null otherwise. */
    val orgAccess: String? = null,
    /** Why the caller is a member ([MemberRoleSources]); null for guests. "Admin via <organization>" is `orgAdmin`. */
    val roleSource: String? = null,
    /**
     * May the caller invite their own agents to pages they can edit here (accounts.md 17, M9.3; the share dialog's Add
     * agent button)? Details: `GET …/agents/permission` ([MayAddAgentsResponse]).
     */
    val mayAddAgents: Boolean = false,
)

/**
 * A refused icon upload (`PUT /api/v1/w/{id}/icon`, 422): [error] is one of [ImageRefusals] so the UI can say "That file
 * is 2.4 MB. Use an image up to 1 MB" or "Use a PNG, JPEG or WebP image (that was an SVG)".
 */
@Serializable
data class ImageRefusalBody(val error: String, val bytes: Long? = null)

/** The values of [ImageRefusalBody.error] (ui-login.md "Server image"; the same rules for workspace icons). */
object ImageRefusals {
    /** Over 1 MB (refused before decoding). */
    const val TOO_LARGE: String = "imageTooLarge"

    /** Not PNG, JPEG or WebP by its magic bytes (on the server: neither an image file nor [IconUploadFormat]). */
    const val UNSUPPORTED_TYPE: String = "imageUnsupportedType"

    /** An SVG (never accepted: it can carry scripts). */
    const val SVG: String = "imageSvg"

    /** Over 8000 × 8000 px or 4096² pixels (a decompression bomb; checked by the clients); on the server: over 256 × 256. */
    const val TOO_MANY_PIXELS: String = "imageTooManyPixels"

    /** The bytes don't decode as the type they claim; on the server: a malformed [IconUploadFormat] upload. */
    const val UNDECODABLE: String = "imageUndecodable"

    /**
     * An image file (PNG, JPEG, WebP, GIF) posted as it is, not prepared by the client in [IconUploadFormat] (deploy.md
     * D1): a served page whose script didn't run. The server never decodes image files.
     */
    const val NOT_PREPARED: String = "imageNotPrepared"
}

/**
 * `GET /api/v1/workspaces` (the switcher, ui-app-identity.md G-ID2): member workspaces first (personal ones are
 * `ownerKind == "user"`; organization ones carry `organizationId`), then guest ones ("Shared with me",
 * `relation == "guest"`), each sorted by name. [organizations] names the groups: every organization where the caller
 * is an Owner, Admin or Member (guests of an organization see its workspaces under "Shared with me" only).
 * [joinable] lists Open organization workspaces the caller could join (`relation == "joinable"`, "Browse <org>
 * workspaces", `POST /api/v1/w/{id}/join`); [listed] lists Closed ones they aren't in (`relation == "closed"`: "Ask an
 * admin to add you"). Private workspaces are never in either list. Answered with an `ETag`; send it back as
 * `If-None-Match` to get 304 when nothing changed. Keep the last answer locally: the switcher works offline.
 */
@Serializable
data class WorkspacesResponse(
    val workspaces: List<WorkspaceSummary>,
    val organizations: List<OrgSummary> = emptyList(),
    val joinable: List<WorkspaceSummary> = emptyList(),
    val listed: List<WorkspaceSummary> = emptyList(),
)

/**
 * `POST /api/v1/workspaces` body ("New workspace…"): a personal workspace owned by the caller, or, with
 * [organizationId], an organization workspace (the caller must be its Owner or Admin, or a Member when the organization
 * lets members create workspaces) with [orgAccess] (`open`, `closed` (default), `private`).
 */
@Serializable
data class CreateWorkspaceRequest(val name: String, val organizationId: String? = null, val orgAccess: String? = null)

/**
 * `PATCH /api/v1/w/{id}` body (Workspace settings → General, ui-app-identity.md §3): the new name (trimmed, 1–100
 * characters, no control characters). Workspace Admins only (403 `readOnly`); 200 [WorkspaceMetadata]; 400
 * `invalidName`; local mode 409 `notPossible`.
 */
@Serializable
data class RenameWorkspaceRequest(val name: String)

/** Values of [WorkspaceSummary.relation]. */
object WorkspaceRelations {
    const val MEMBER: String = "member"
    const val GUEST: String = "guest"

    /** [WorkspacesResponse.joinable]: an Open organization workspace the caller may join. */
    const val JOINABLE: String = "joinable"

    /** [WorkspacesResponse.listed]: a Closed organization workspace the caller isn't in (an admin adds people). */
    const val CLOSED: String = "closed"
}

/**
 * One member of a workspace (the members screen, A9, A32; "UI-facing API" Members). [roleSource] says why they have
 * [role]: [MemberRoleSources.DIRECT] (a member row), [MemberRoleSources.OWNER_USER] (the personal workspace's owner,
 * shown "Owner", can't be changed or removed) or [MemberRoleSources.ORG_ADMIN] ("Admin via <organization>", M8.6).
 */
@Serializable
data class MemberSummary(
    val userId: String,
    val username: String,
    val name: String,
    /** `admin`, `editor`, `commenter`, `viewer`. */
    val role: String,
    val roleSource: String,
    /** The user id of who added them; null for the owner and for unknown. */
    val addedBy: String? = null,
    val addedAt: Long? = null,
    /** Last activity of any of their sessions; only Admins see it (null for everyone else). */
    val lastActiveAt: Long? = null,
    /**
     * True for a **guest of the organization** stored as a member of this organization workspace (2026-11-17: someone
     * outside the organization an admin added here); the members screen tags them "Guest". False everywhere else.
     */
    val orgGuest: Boolean = false,
    /** The groups whose workspace role counts for them here (§7a G-GR1: "Editor via Engineering"). */
    val viaGroups: List<GroupRef> = emptyList(),
    /** Their own stored role when a group gives a higher one (the member page's "Direct role"); null otherwise. */
    val directRole: String? = null,
    /**
     * May they invite their own agents to pages they can edit here (accounts.md 17, M9.3)? Always true for Admins
     * ([mayAddAgentsSource] `admin`, "Always, as an admin"); otherwise from their own flag or a group's. The row's
     * **Agents** tag.
     */
    val mayAddAgents: Boolean = false,
    /** [MayAddAgentsSources]: why [mayAddAgents] (`admin`, `direct`, `group`); null when false. */
    val mayAddAgentsSource: String? = null,
)

/** Values of `mayAddAgentsSource` (M9.3): Admins always; their own switch; a group's switch (then the group's row says so). */
object MayAddAgentsSources {
    const val ADMIN: String = "admin"
    const val DIRECT: String = "direct"
    const val GROUP: String = "group"
}

/** Values of [MemberSummary.roleSource]. */
object MemberRoleSources {
    const val DIRECT: String = "direct"
    const val OWNER_USER: String = "ownerUser"
    const val ORG_ADMIN: String = "orgAdmin"

    /** A member through a group's workspace role (§7a GR2, G-GR1): [MemberSummary.viaGroups] names the groups. */
    const val GROUP: String = "group"
}

/**
 * A user with page grants but no membership (A8 "guests are tracked"): only workspace Admins see this list.
 * [pagesVisible] and [pagesEditable] count what they reach ("12 pages, 3 editable").
 */
@Serializable
data class GuestSummary(
    val userId: String,
    val username: String,
    val name: String,
    val pagesVisible: Int,
    val pagesEditable: Int,
    /** The groups through which the guest reaches pages here ("via Reviewers"; §7a, ui-groups.md §1.1); empty if none. */
    val viaGroups: List<GroupRef> = emptyList(),
    /** Their own "May add agents" switch here (M9.3; people with no role may hold it: the Members tab's No role section). */
    val mayAddAgents: Boolean = false,
)

/**
 * `GET /api/v1/w/{id}/members`: for members of the workspace (guests get 404). [guests] is empty unless the caller is an
 * Admin. [canAdminister] gates the screen's controls (change role, remove, add).
 */
@Serializable
data class MembersResponse(
    val members: List<MemberSummary>,
    val guests: List<GuestSummary> = emptyList(),
    val canAdminister: Boolean = false,
    /** The owning organization's name for "Admins via <organization>" (members with `roleSource == orgAdmin`); null for personal workspaces. */
    val organizationName: String? = null,
    /** Organization workspaces: false when the organization's "Allow guests" is off (outsiders can't be added as guests). */
    val guestsAllowed: Boolean = true,
    /** Admins only (§7a GR13): people blocked here, with who blocked them and when (workspace and organization blocks). */
    val blocked: List<BlockedSummary> = emptyList(),
    /**
     * True for a personal workspace (accounts.md 15, M9.2): nobody but the owner has a role, so the app shows **Who has
     * access** (`GET …/access/holders`) instead of Members & Groups, with no Add and no role buttons.
     */
    val personal: Boolean = false,
)

/**
 * `POST /api/v1/w/{id}/members` body: add an existing user by exact username (A26: no directory search) with [role].
 *
 * In an **organization workspace** (decided 2026-11-17) someone outside the organization is added as its **guest**
 * with [role] in this workspace (403 `readOnly` + `guestsNotAllowed` when the organization doesn't allow guests). Audited
 * (`workspace.memberAdded` with `as` = `guest` or `member`). Making them a member of the organization is its own step,
 * People → Make member (guest accounts) or Add people (2026-12-01: the old `addToOrganization` flag is gone; one server
 * is one organization, accounts.md 14; an old client's flag is ignored as an unknown key).
 */
@Serializable
data class AddMemberRequest(
    val username: String,
    val role: String,
    /** M9.3: also give them "May add agents" (null or false: leave it as it is). Refused in personal workspaces. */
    val mayAddAgents: Boolean? = null,
)


/** `PATCH /api/v1/w/{id}/members/{userId}` body. */
@Serializable
data class ChangeMemberRoleRequest(val role: String)

/**
 * `PUT /api/v1/w/{id}/pages/{pageId}/access/{userId}` body (the share dialog's user rows, A13, A26): `view`, `comment`,
 * `edit`, `full`, or `none` (an explicit restriction). `DELETE` on the same path removes the entry (back to inherited).
 */
@Serializable
data class SetPageAccessRequest(
    val level: String,
    /** `hidden`, `read` or `edit` (A16 "Property access per share", 2026-11-21); null keeps an existing entry's, else the default. */
    val propertyAccess: String? = null,
    /**
     * Page-level "May add agents" (accounts.md 17): null keeps what the person has on this page, own or inherited (as the
     * share dialog's `setEntry`), so a new share on a subpage copies an inherited flag and a level change never drops it.
     */
    val mayAddAgents: Boolean? = null,
)

/**
 * One person in the share dialog's people picker (`GET /api/v1/w/{id}/people?query=`, A26, proposal (49)): members of
 * the workspace whose username or name starts with the query, plus the user whose username is exactly the query (no
 * directory search beyond that). [kind] is `member` or `user`.
 */
@Serializable
data class PersonSummary(
    val userId: String,
    val username: String,
    val name: String,
    /** [PersonKinds]: `member`, `orgMember`, `guest`, or `user` (outside: becomes a guest when shared with). */
    val kind: String,
    /** The member's role ("Editor") for the picker's support line; null for others. */
    val role: String? = null,
)

/** Values of [PersonSummary.kind]. */
object PersonKinds {
    /** A member of the workspace ("Members of Ontic Labs"). */
    const val MEMBER: String = "member"

    /** A member of the workspace's organization who isn't a workspace member (no guest note). */
    const val ORG_MEMBER: String = "orgMember"

    /** Someone who already is a guest of the workspace. */
    const val GUEST: String = "guest"

    /** An exact username match outside the workspace and its organization: becomes a guest ("On Ontic cloud"). */
    const val USER: String = "user"
}

/**
 * `GET /api/v1/w/{id}/people?query=`: at most 20 people, members first (M8.5: organization members and existing
 * guests by prefix too), [everyone] the "Everyone in <organization>" subject when it matches, and whether guests may be
 * added. Groups (later) arrive as a further list here.
 */
@Serializable
data class PeopleResponse(
    val people: List<PersonSummary>,
    val everyone: EveryoneSummary? = null,
    val guestsAllowed: Boolean = true,
    /** Usable groups matching the query (§7a GR4): members only, never for guests (GR11). */
    val groups: List<GroupSummary> = emptyList(),
)

/** The answer of an applied page access change: `{"applied":true}`. Member changes answer the [MembersResponse] after it. */
@Serializable
data class AccessChangeResponse(val applied: Boolean = true)

/**
 * A refused member or access change: [error] is `notFound` (404; hidden and missing read the same, never a [reason]),
 * `readOnly` (403) or `notPossible` (409); [reason] is a core `CommandRefusalReason` in lower camel case
 * (`needsWorkspaceAdmin`, `needsFullAccess`, `linkCannotHaveFull`, `descriptionPage`, `tooManyEntries`) or `ownerRole`
 * (the owner's role can't change and the owner can't be removed), so the UI can explain it.
 */
@Serializable
data class AccessRefusalBody(val error: String, val reason: String? = null)
