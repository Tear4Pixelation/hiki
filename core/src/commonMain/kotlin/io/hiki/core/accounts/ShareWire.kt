package io.hiki.core.accounts

import kotlinx.serialization.Serializable

/*
 * JSON wire types of the share dialog, share links, link sessions and View as (M8.5; docs/accounts.md A13, A23–A26,
 * ui-share.md §1–§6 and its gaps G-SH1–G-SH7), shared by the server and the apps. Times are epoch milliseconds; levels
 * are `none`, `view`, `comment`, `edit`, `full`; schema levels `none`, `view`, `edit`.
 *
 * Every answer here is computed by the server for the caller, within what the caller may see: a page the caller can't
 * see is never named (its id is left out and the UI says "a parent page"), and anything about something hidden reads
 * `notFound` without detail.
 *
 * **Groups come later** (A8, A13): [SubjectRef] already names `group`, and the people picker's answer has room for a
 * `groups` list, so adding the `Group` subject changes no shape here.
 */

/** Values of [SubjectRef.kind]. */
object SubjectKinds {
    const val USER: String = "user"
    const val LINK: String = "link"
    const val ORG_MEMBERS: String = "orgMembers"
    const val WORKSPACE_MEMBERS: String = "workspaceMembers"

    /** A group (§7a GR2). */
    const val GROUP: String = "group"

    /** One agent (accounts.md 17, M9.4): [SubjectRef.id] is the agent id. */
    const val AGENT: String = "agent"

    /** The page's Agents row, a cap like `workspaceMembers` (M9.4); no id. */
    const val AGENTS: String = "agents"
}

/**
 * A subject of an access entry or type grant on the wire: [kind] one of [SubjectKinds], [id] the user, link,
 * organization or group id (null for `workspaceMembers`).
 */
@Serializable
data class SubjectRef(val kind: String, val id: String? = null)

/** Values of [LinkSummary.audience] and [CreateLinkRequest.audience] (A24). */
object LinkAudiences {
    /** "Anyone with the link": no account needed. */
    const val ANYONE: String = "anyone"

    /** "Signed-in users": anyone with an account on this server. */
    const val SIGNED_IN: String = "signedIn"

    /** "Members of <organization>": organization workspaces only. */
    const val ORG_MEMBERS: String = "orgMembers"

    /** "Admins of <organization>" (or the server's admins for a personal workspace). */
    const val ADMINS: String = "admins"

    val all: List<String> = listOf(ANYONE, SIGNED_IN, ORG_MEMBERS, ADMINS)
}

/** Values of [LinkTargetRef.kind] (A24, A26). */
object LinkTargetKinds {
    const val PAGE: String = "page"
    const val TYPE_PAGES: String = "typePages"
    const val TYPE_TEMPLATE: String = "typeTemplate"
}

/** What a link opens: a page (and its subpages), every page of a type, or a type as a template. */
@Serializable
data class LinkTargetRef(val kind: String, val id: String)

/**
 * What a template link includes (gap G-SH5): the type's definition (properties and formulas, always), and optionally
 * its description page, its saved views and the types it uses ([dependencies], type ids).
 */
@Serializable
data class TemplateOptions(
    val description: Boolean = true,
    val savedViews: Boolean = true,
    val dependencies: List<String> = emptyList(),
)

/**
 * One share link as the share dialog, the admin panel and the organization screens list it (A24, ui-share.md §1.7).
 *
 * - [level] is the level on the link's own target (`view` or `edit`); on a subpage the dialog shows [levelHere].
 * - [setOn] is the page that holds the link (the target page); null if the caller can't see it ("a parent page").
 * - [inherited]: listed on a subpage of the link's page. [excludedHere]: this subpage excludes it (`Link → None`).
 * - [hasAddress]: the token is kept sealed (G-SH1), so `GET …/links/{id}/address` can answer the URL.
 */
@Serializable
data class LinkSummary(
    val linkId: String,
    val workspaceId: String,
    val target: LinkTargetRef,
    val audience: String,
    val level: String,
    val hasPassword: Boolean,
    val expiresAt: Long? = null,
    val createdBy: String? = null,
    val createdByName: String? = null,
    val createdAt: Long,
    val lastUsedAt: Long? = null,
    val showPreview: Boolean = false,
    /** `active`, `revoked`, `expired`, or `off` (an audience or public links switched off since). */
    val status: String = LinkStatuses.ACTIVE,
    val inherited: Boolean = false,
    val setOn: String? = null,
    val levelHere: String? = null,
    val excludedHere: Boolean = false,
    val hasAddress: Boolean = true,
    val templateOptions: TemplateOptions? = null,
    /**
     * Property access on the link's own target ([PropertyAccessNames]; accounts.md A16 "Property access per share",
     * 2026-11-21): the stored value, else the audience's default (`hidden` for Anyone and Signed-in users, `read` for
     * Members and Admins of <organization>; decided by the user 2026-11-21). At `view` level `edit` acts as `read`.
     */
    val propertyAccess: String = PropertyAccessNames.READ,
    /**
     * True when [propertyAccess] was set explicitly (stored); false: it is the audience's default and follows later
     * audience changes (the link editor shows the default for the audience being chosen). Missing (older servers): false.
     */
    val propertyAccessExplicit: Boolean = false,
    /** On a subpage: the property access of the entry that applies here (with [levelHere]); null on its own page. */
    val propertyAccessHere: String? = null,
    /** When a revoked link was revoked (the workspace links list: "Revoked 25 November"); null otherwise. */
    val revokedAt: Long? = null,
    /**
     * The workspace links list (ui-share.md §7): the target's title (a page's title, a type's name), null when the
     * caller can't see it. Other answers leave it out.
     */
    val targetTitle: String? = null,
    /**
     * The workspace links list (ui-share.md §7): false when the caller may not change the link (its creator, who lost
     * Full on the page since): it is listed read-only and may only be revoked. Other answers list manageable links only.
     */
    val mayManage: Boolean = true,
)

/**
 * Values of the `propertyAccess` fields (core `PropertyAccess.wireName`; accounts.md A16 "Property access per share",
 * decided 2026-11-21). The UI's two checkboxes: "Can view properties" (`read` or `edit`) and "Can edit properties"
 * (`edit`). A missing field means the subject's default: guests `read`, organization members outside the workspace (and
 * Everyone in <organization>) `edit`, links by audience (Anyone and Signed-in users `hidden`, Members and Admins of
 * <organization> `read`; decided by the user 2026-11-21).
 */
object PropertyAccessNames {
    const val HIDDEN: String = "hidden"
    const val READ: String = "read"
    const val EDIT: String = "edit"
}

/** Values of [LinkSummary.status]. */
object LinkStatuses {
    const val ACTIVE: String = "active"
    const val REVOKED: String = "revoked"
    const val EXPIRED: String = "expired"

    /** The audience is no longer allowed (public links off, an organization setting): resolves to nothing (A24). */
    const val OFF: String = "off"
}

/**
 * `POST /api/v1/w/{id}/links` (A24; Full on the target page, workspace Admin for type targets): a new link. [password]
 * at least 8 characters; [expiresAt] in the future and within the server's longest lifetime. Answers 201
 * [LinkAddressResponse]; 409 `notPossible` + `tooManyLinks` at 10 per page; 403 `readOnly` + `audienceNotAllowed`.
 */
@Serializable
data class CreateLinkRequest(
    val target: LinkTargetRef,
    val audience: String,
    val level: String = "view",
    val password: String? = null,
    val expiresAt: Long? = null,
    val showPreview: Boolean = false,
    val templateOptions: TemplateOptions? = null,
    /**
     * [PropertyAccessNames] (page links only); null: none stored, the link follows its audience's default
     * (`hidden` / `read`, see [LinkSummary.propertyAccess]). The editor sends it only when the user changed the checkboxes.
     */
    val propertyAccess: String? = null,
)

/**
 * `PATCH /api/v1/w/{id}/links/{linkId}`: change a link's settings; null fields stay. [removePassword] / [clearExpiry]
 * remove them. Narrowing the audience, a new password or an earlier expiry end anonymous sessions at once (A25).
 */
@Serializable
data class UpdateLinkRequest(
    val audience: String? = null,
    val level: String? = null,
    val password: String? = null,
    val removePassword: Boolean = false,
    val expiresAt: Long? = null,
    val clearExpiry: Boolean = false,
    val showPreview: Boolean? = null,
    /** [PropertyAccessNames]; null: unchanged (page links only). Setting it makes the value explicit (stored). */
    val propertyAccess: String? = null,
)

/** A link and its address (Create, Reset, `GET …/address`): [url] is `https://<host>/s/<token>`. */
@Serializable
data class LinkAddressResponse(val link: LinkSummary, val url: String)

/** `GET /api/v1/w/{id}/links[?pageId=]`: the links the caller may manage (Full on their pages). */
@Serializable
data class LinksResponse(val links: List<LinkSummary>)

/**
 * `GET /api/v1/w/{id}/links/overview` (ui-share.md §7, accounts.md A24 "The workspace's links"): workspace Admins
 * ([seesAll]) get every page, type and template link of the workspace, revoked ones for 30 days; everyone else only the
 * links they created. The caller's own links come first, then the others, each newest first.
 */
@Serializable
data class WorkspaceLinksResponse(val links: List<LinkSummary>, val seesAll: Boolean, /** The caller's user id: their own links are the ones it created. */ val you: String? = null)

/**
 * Where the server, the organization and the workspace allow which link audiences (A24), for the link editor's
 * radio list: [allowed] audiences; [reasons] for the others ("publicLinksOff", "personalWorkspace", "guestsNever").
 */
@Serializable
data class LinkRules(
    val allowed: List<String>,
    val reasons: Map<String, String> = emptyMap(),
    val defaultAudience: String,
    val maxLinksPerPage: Int,
    /** The server's longest link lifetime in days; null: no limit. */
    val maxLifetimeDays: Int? = null,
)

// ---------------------------------------------------------------------------------------------------------------------
// The share dialog for a page (GET /api/v1/w/{id}/pages/{pageId}/share)
// ---------------------------------------------------------------------------------------------------------------------

/** Where an entry is written: [pageId] null when the caller can't see that page ("via a parent page"). */
@Serializable
data class EntrySourceRef(val inherited: Boolean, val pageId: String? = null)

/**
 * One row of "Who has access": a person, Everyone in <organization>, a group (later), or a type share. [editable]
 * null means the caller may change it; otherwise a core `CommandRefusalReason` in lower camel case. [changedHere]: an
 * own entry here overrides [inheritedLevel] from [inheritedSource] ("Restore Can edit via Projects").
 */
@Serializable
data class ShareSubjectRow(
    val subject: SubjectRef,
    val name: String,
    val username: String? = null,
    /** True for a person outside the workspace (and its organization): the **Guest** tag. */
    val guest: Boolean = false,
    /** Member count for `orgMembers` and groups. */
    val memberCount: Int? = null,
    val level: String,
    val source: EntrySourceRef,
    val changedHere: Boolean = false,
    val inheritedLevel: String? = null,
    val inheritedSource: EntrySourceRef? = null,
    val editable: String? = null,
    /** Groups (§7a GR4): where the group lives ("Engineering · Ontic"). */
    val groupScope: GroupScopeRef? = null,
    /**
     * Groups: the members, for callers who may see them (GR7); null otherwise (guests see the name and the size only),
     * never an empty list in their place.
     */
    val groupMembers: List<PersonSummary>? = null,
    /**
     * The row's property access ([PropertyAccessNames], the stored value or the subject's default; A16 "Property access
     * per share", 2026-11-21); null for subjects that carry none. It only limits holders without workspace access.
     */
    val propertyAccess: String? = null,
    /** With [changedHere]: the property access of the inherited entry ("Restore" brings back both). */
    val inheritedPropertyAccess: String? = null,
    /**
     * True when the subject has no workspace access here, so property access applies and the UI shows the property
     * panel: a guest, an organization member outside the workspace, Everyone in <organization>, a group without a role.
     */
    val outsideWorkspace: Boolean = false,
    /** A person who is a member of the workspace's organization but not of the workspace: the "From <organization>" tag. */
    val fromOrganization: Boolean = false,
    /**
     * People and groups (accounts.md 17, page-level "May add agents", decided 2026-11-30): whether this entry (own or
     * inherited) lets them add their agents on this page and below; null for subjects that can't hold it. The switch in
     * the row's menu; [ShareDialogResponse.canSetAgentFlags] says whether the caller may change it.
     */
    val mayAddAgents: Boolean? = null,
    /** With [changedHere]: the inherited entry's flag ("Restore" brings it back too). */
    val inheritedMayAddAgents: Boolean? = null,
    /**
     * A person who may add agents in the whole workspace anyway (their role is Admin, or their own or a group's
     * workspace-level switch): the row's switch reads "Allowed in the workspace" instead. Only sent to callers who may
     * change the flag ([ShareDialogResponse.canSetAgentFlags]); false otherwise.
     */
    val mayAddAgentsInWorkspace: Boolean = false,
)

/** The members row (the members cap, A13 proposed (24)): [cap] null reads **By role**. */
@Serializable
data class ShareMembersRow(
    val workspaceName: String,
    val memberCount: Int,
    val cap: String? = null,
    val source: EntrySourceRef? = null,
    val changedHere: Boolean = false,
    val inheritedCap: String? = null,
    val inheritedSource: EntrySourceRef? = null,
    val editorsMayShare: Boolean = true,
    val editable: String? = null,
)

/** Access through a type share: "Anna Novak · via the type Budget line" (static; changed on the type's dialog). */
@Serializable
data class ShareTypeRow(val subject: SubjectRef, val name: String, val typeId: String, val typeName: String, val level: String)

/** A type whose definition guests and link holders see along with this page (A16's closure; the schema note). */
@Serializable
data class SharedTypeRef(val typeId: String, val name: String)

/**
 * The caller's own row: [level], [reason] (`orgAdmin`, `owner`, `admin`, `role`, `entry`, `typeShare`, `link`), and the
 * text parts the UI words: [roleName] ("Editor"), [organizationName] ("Admin via Ontic"), [guest].
 */
@Serializable
data class ShareYouRow(
    val userId: String,
    val name: String,
    val username: String,
    val level: String,
    val reason: String,
    val roleName: String? = null,
    val organizationName: String? = null,
    val guest: Boolean = false,
    /** The caller's own property access on the page ([PropertyAccessNames]); members follow their level. */
    val propertyAccess: String? = null,
)

/**
 * Everything the page share dialog shows (ui-share.md §1; core `shareDialog` with names). Callers without Full get
 * [canShare] false, [links] empty and no [linkRules] (A26: no links for them, §1.9).
 */
@Serializable
data class ShareDialogResponse(
    val workspaceId: String,
    val pageId: String,
    val canShare: Boolean,
    val you: ShareYouRow,
    /** "Admins via Ontic" (organization workspaces) or the owner of a personal workspace. */
    val adminsLabel: String,
    val organizationName: String? = null,
    val members: ShareMembersRow,
    /** People, Everyone in <organization> and (later) groups: own entries first, then inherited; members before guests. */
    val people: List<ShareSubjectRow>,
    val typeShares: List<ShareTypeRow> = emptyList(),
    val links: List<LinkSummary> = emptyList(),
    val linkRules: LinkRules? = null,
    val typesSharedAlong: List<SharedTypeRef> = emptyList(),
    /** Whether guests may be added (personal workspaces: always; organizations: `allowGuests`). */
    val guestsAllowed: Boolean = true,
    /** Pages in this page's subtree the caller can see, this page included ("Budget and its 2 subpages"). */
    val subtreePages: Int = 1,
    /**
     * [WorkspaceKinds]: `personal` (a personal workspace, M9.2: no members row, no Admins row, "Personal · only the
     * people you share with") or `shared`.
     */
    val workspaceKind: String = WorkspaceKinds.SHARED,
    /**
     * May the caller add their agents here (accounts.md 17, M9.3; the Add agent button)? False also reads "Admins
     * decide who can add agents in <workspace>".
     */
    val mayAddAgents: Boolean = false,
    /** Agents with an entry here or above (M9.4, ui-agents.md §3 agent rows): own entries first, then inherited. */
    val agents: List<ShareAgentRow> = emptyList(),
    /** The Agents row (M9.4); null in a personal workspace (only its owner adds agents there, so it would cap nothing). */
    val agentsRow: ShareAgentsRow? = null,
    /** The caller's own agents for the Add agent menu, each marked [MyAgentChoice.here] when it already has an entry here. */
    val myAgents: List<MyAgentChoice> = emptyList(),
    /**
     * Why the caller can't add agents on this page, or null when they can ([AddAgentRefusals]: `noPermission` "Admins
     * decide who can add agents in …", `agentsOffHere` "Agents are off on this page"; `needsEditAccess` is no longer sent,
     * accounts.md 17 of 2026-11-19).
     */
    val addAgentRefusal: String? = null,
    /**
     * May the caller change people's and groups' page-level "May add agents" here (accounts.md 17, 2026-11-30)? True
     * with Full on the page (workspace Admins included): the share right. Sent with `setEntry`'s `mayAddAgents`.
     */
    val canSetAgentFlags: Boolean = false,
    /**
     * May the caller invite a new guest from here (guest-accounts.md Q2, decided 2026-11-30): `POST /api/v1/guest-invites`
     * carrying this page's share. Needs the share right here and guests allowed; then [io.hiki.core.accounts.GuestRefusals]
     * in [guestInviteRefusal] says why not, if not.
     */
    val mayInviteGuests: Boolean = false,
    /**
     * With the share right and guests allowed but [mayInviteGuests] false: why ([GuestRefusals] `membersMayNotInvite`,
     * `guestLimitReached`, `mayNotInvite`), so the picker can say it instead of offering the invite. Null otherwise.
     */
    val guestInviteRefusal: String? = null,
    /** With [guestInviteRefusal] `guestLimitReached`: the organization's guests per member. */
    val guestsPerMember: Int? = null,
)

/** Values of `workspaceKind` (accounts.md 15, M9.2). */
object WorkspaceKinds {
    const val PERSONAL: String = "personal"
    const val SHARED: String = "shared"
}

// ---------------------------------------------------------------------------------------------------------------------
// Why (GET …/pages/{pageId}/access/explain?subject=)
// ---------------------------------------------------------------------------------------------------------------------

/** Values of [AccessReasonRow.kind] (core `AccessReason`). */
object AccessReasonKinds {
    const val ADMIN: String = "admin"
    const val ORG_ADMIN: String = "orgAdmin"
    const val OWNER: String = "owner"
    const val ROLE: String = "role"
    const val ENTRY: String = "entry"
    const val TYPE_SHARE: String = "typeShare"
    const val LINK: String = "link"
    const val GUEST_REACH: String = "guestReach"
    const val DESCRIPTION_PAGE: String = "descriptionPage"
    const val NONE: String = "none"

    /** An entry for one of the person's groups ("Can edit via Engineering", §7a `ViaGroup`); [AccessReasonRow.subjectName] is the group. */
    const val GROUP: String = "group"

    /** A person-level "No access" here or above (§7a GR13 step 4): it beats every other route of theirs. */
    const val PERSON_RESTRICTED: String = "personRestricted"

    /** Blocked here (§7a GR13); only workspace Admins are told. */
    const val BLOCKED: String = "blocked"
}

/**
 * One reason of a "Why" dialog (ui-share.md §1.5): [level] it gives, whether it [decides] the result, where it is set
 * ([source]), who set it and when (gap G-SH2: [setByName], [setAt]), and the kind's details ([roleName], [cap],
 * [typeName], [subjectName], [pagesVisible], link conditions).
 */
@Serializable
data class AccessReasonRow(
    val kind: String,
    val level: String,
    val decides: Boolean = false,
    val source: EntrySourceRef? = null,
    val setByName: String? = null,
    val setAt: Long? = null,
    val roleName: String? = null,
    val cap: String? = null,
    val capSource: EntrySourceRef? = null,
    val typeName: String? = null,
    val subjectName: String? = null,
    val pagesVisible: Int? = null,
    val audience: String? = null,
    val hasPassword: Boolean? = null,
    val expiresAt: Long? = null,
)

/** `GET /api/v1/w/{id}/pages/{pageId}/access/explain?subject=me|user:<id>|link:<id>|orgMembers|workspaceMembers`. */
@Serializable
data class AccessExplanationResponse(val subject: SubjectRef, val name: String, val level: String, val reasons: List<AccessReasonRow>)

// ---------------------------------------------------------------------------------------------------------------------
// Access commands (apply, preview) and View as
// ---------------------------------------------------------------------------------------------------------------------

/**
 * One access command on the wire: `setEntry` ([pageId], [subject], [level] null = remove the entry, back to inherited)
 * or `setTypeGrant` ([typeId], [subject], [schema], [pages]).
 */
@Serializable
data class AccessCommandBody(
    val kind: String,
    val subject: SubjectRef,
    val pageId: String? = null,
    val level: String? = null,
    val typeId: String? = null,
    val schema: String? = null,
    val pages: String? = null,
    /**
     * `setEntry` only ([PropertyAccessNames]; A16, 2026-11-21): the entry's property access. Missing: an existing own
     * entry here keeps its stored value, a new entry gets its subject's default. A "changed here" override sends both
     * [level] and this.
     */
    val propertyAccess: String? = null,
    /**
     * `setEntry` only, people and groups (accounts.md 17, page-level "May add agents", decided 2026-11-30): true lets
     * them add their agents on this page and below, false takes it back. Missing: the flag stays as it is for them here
     * (an own entry keeps its own; a new entry takes the inherited one), so a level change never drops it. Needs the
     * share right (Full); 409 `notAnAgentSubject` for links, the members rows and agents.
     */
    val mayAddAgents: Boolean? = null,
)

/** Values of [AccessCommandBody.kind]. */
object AccessCommandKinds {
    const val SET_ENTRY: String = "setEntry"
    const val SET_TYPE_GRANT: String = "setTypeGrant"
}

/**
 * `POST /api/v1/w/{id}/access/commands` (and `…/access/preview-commands`): one or more commands applied **as one**
 * (gap G-SH3, "Keep my access": the second is authorized against the state after the first, nothing in between). At
 * most 20. Answers [AccessChangeResponse] or the first refusal ([AccessRefusalBody] with [AccessRefusalBody.reason]).
 */
@Serializable
data class AccessCommandsRequest(val commands: List<AccessCommandBody>)

/** How one principal's access changes (core `PrincipalImpact`), named. [you] marks the caller's own row. */
@Serializable
data class AccessImpactRow(
    val subject: SubjectRef,
    val name: String,
    val you: Boolean = false,
    val before: String? = null,
    val after: String? = null,
    val pagesGained: Int = 0,
    val pagesLost: Int = 0,
    val pagesChanged: Int = 0,
)

/** Someone whose own grants keep them in ("Ben Hartmann · Keeps can edit, shared via Projects"). */
@Serializable
data class AccessUnchangedRow(val subject: SubjectRef, val name: String, val level: String, val why: String, val source: EntrySourceRef? = null)

/**
 * `POST /api/v1/w/{id}/access/preview-commands` [AccessCommandsRequest] → What changes (ui-share.md §1.6; core
 * `previewCommand`): [refusal] set when the commands would be refused. Counts only pages the caller can see.
 */
@Serializable
data class AccessPreviewResponse(
    val refusal: String? = null,
    val you: AccessImpactRow,
    val changes: List<AccessImpactRow>,
    val unchanged: List<AccessUnchangedRow>,
    val lowersOwnAccess: Boolean,
    val losesOwnShareRight: Boolean,
    /** True when the caller's access comes only from their role or a cap (only an admin can give it back). */
    val ownAccessFromRole: Boolean = false,
    val subtreePages: Int = 1,
)

/** One page as the View as subject sees it: [level] `view`, `comment` or `edit` (never above the subject's own). */
@Serializable
data class PageLevelRow(val pageId: String, val level: String)

/**
 * `GET /api/v1/w/{id}/access/preview?subject=user:<id>|link:<id>|role:viewer|role:editor` (A23 View as, gap G-SH6):
 * what the subject sees **within the caller's own visibility**. A `role:` subject is a synthetic member with that
 * role and no grants of their own, so it never sees more than any real member with that role.
 */
@Serializable
data class ViewAsResponse(
    val subject: String,
    val name: String,
    val levels: List<PageLevelRow>,
    val roots: List<String>,
    /** The types whose definitions they see; null: all (members). */
    val schemaTypes: List<String>? = null,
)

// ---------------------------------------------------------------------------------------------------------------------
// People picker (GET /api/v1/w/{id}/people?query=), extended in M8.5
// ---------------------------------------------------------------------------------------------------------------------

/**
 * The picker's "Everyone in <organization>" entry ([orgId], [name], [memberCount]); present in organization workspaces
 * when the query matches it or is empty.
 */
@Serializable
data class EveryoneSummary(val orgId: String, val name: String, val memberCount: Int)

// ---------------------------------------------------------------------------------------------------------------------
// Link sessions, kept links (A25)
// ---------------------------------------------------------------------------------------------------------------------

/**
 * `GET /api/v1/link-session`: the scoped web app's start (A25 step 5) for an anonymous link holder or a signed-in
 * holder who opened `/s/l/<linkId>`. [kind] `link` (anonymous) or `user`. [level] `view` or `edit`.
 */
@Serializable
data class LinkSessionResponse(
    val kind: String,
    val linkId: String,
    val workspaceId: String,
    val workspaceName: String,
    val rootPageId: String? = null,
    val target: LinkTargetRef,
    val level: String,
    /** The anonymous holder's name (G-SH4), null: "Visitor". */
    val displayName: String? = null,
    val hasWorkspaceIcon: Boolean = false,
)

/** `PATCH /api/v1/link-session` (G-SH4): the anonymous holder's name, 1–40 characters, kept in the session only. */
@Serializable
data class LinkSessionNameRequest(val displayName: String)

/** A link a signed-in user opened and kept ("Shared with me", A25 proposed (45)). */
@Serializable
data class KeptLinkSummary(
    val linkId: String,
    val workspaceId: String,
    val workspaceName: String,
    val rootPageId: String? = null,
    val level: String,
    val keptAt: Long,
)

/** `GET /api/v1/shared-with-me`: the caller's kept links that work now. `DELETE /api/v1/links/{id}/keep` removes one. */
@Serializable
data class SharedWithMeResponse(val links: List<KeptLinkSummary>)

// ---------------------------------------------------------------------------------------------------------------------
// The type share dialog (gap G-SH7)
// ---------------------------------------------------------------------------------------------------------------------

/** One type grant row ("Who sees every Budget line"): [pages] level, [canChangeType] the schema facet Edit. */
@Serializable
data class TypeShareRow(
    val subject: SubjectRef,
    val name: String,
    val username: String? = null,
    val guest: Boolean = false,
    val pages: String,
    val canChangeType: Boolean,
)

/** A type the shared type uses ("Vendor · Used by the property Supplier"). */
@Serializable
data class TypeDependencyRow(val typeId: String, val name: String, val usedBy: String)

/**
 * `GET /api/v1/w/{id}/types/{typeId}/share` (ui-share.md §2): the type, its grants, its type links and template
 * links, and what a template would include. [canShare] false for non-Admins (the lock banner names [adminName]).
 */
@Serializable
data class TypeShareDialogResponse(
    val workspaceId: String,
    val typeId: String,
    val name: String,
    val pageCount: Int,
    val canShare: Boolean,
    val adminName: String? = null,
    val workspaceName: String,
    val you: ShareYouRow,
    val grants: List<TypeShareRow>,
    val links: List<LinkSummary> = emptyList(),
    val templateLinks: List<LinkSummary> = emptyList(),
    val linkRules: LinkRules? = null,
    val propertyCount: Int = 0,
    val formulaCount: Int = 0,
    val hasDescription: Boolean = false,
    val savedViews: List<String> = emptyList(),
    val dependsOn: List<TypeDependencyRow> = emptyList(),
    val guestsAllowed: Boolean = true,
    /** The type's saved views (those the caller sees) and what each needs to travel in a template. */
    val templateSavedViews: List<TemplateSavedViewRow> = emptyList(),
)

/**
 * A saved view of a type in the template part of the share dialog: it travels when all of [needs] (type ids of
 * `dependsOn`) are chosen; [usesOtherTypes] never travels ("2 views use other types").
 */
@Serializable
data class TemplateSavedViewRow(val name: String, val needs: List<String> = emptyList(), val usesOtherTypes: Boolean = false)
