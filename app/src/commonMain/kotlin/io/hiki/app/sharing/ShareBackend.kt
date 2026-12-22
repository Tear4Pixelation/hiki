package io.hiki.app.sharing

import io.hiki.core.accounts.AccessCommandBody
import io.hiki.core.accounts.AccessExplanationResponse
import io.hiki.core.accounts.AccessPreviewResponse
import io.hiki.core.accounts.CreateLinkRequest
import io.hiki.core.accounts.LinkAddressResponse
import io.hiki.core.accounts.LinkSessionResponse
import io.hiki.core.accounts.LinkSummary
import io.hiki.core.accounts.PeopleResponse
import io.hiki.core.accounts.ShareDialogResponse
import io.hiki.core.accounts.SharedWithMeResponse
import io.hiki.core.accounts.SubjectRef
import io.hiki.core.accounts.TypeShareDialogResponse
import io.hiki.core.accounts.UpdateLinkRequest
import io.hiki.core.accounts.ViewAsResponse

/*
 * The seam between the sharing screens (ui-share.md: the Share dialog for pages and types, View as, the scoped link
 * view, "Shared with me") and the server's share API (docs/accounts.md A23–A26, M8.5). The screens are built against
 * [ShareBackend] only: `HttpShareBackend` is the real one (the workspace's server, its session); tests and previews
 * use the TEMPORARY in-memory `StubShareBackend` (accounts.md §12: an in-memory ACL per page resolved with core's real
 * `resolveAccess`).
 *
 * Every call answers a [ShareCall]; nothing here throws for a server's answer. The server computes every answer for
 * the caller within what the caller may see, so the UI never filters anything itself.
 */

/** The answer of a share call. */
sealed interface ShareCall<out Value> {
    /** Done; [value] is the server's answer. */
    data class Ok<Value>(val value: Value) : ShareCall<Value>

    /**
     * Refused: [error] `readOnly` (403), `notPossible` (409) or `invalid…` (400), [reason] the server's reason in
     * lower camel case (`needsFullAccess`, `linkCannotHaveFull`, `tooManyEntries`, `tooManyLinks`, `guestsNotAllowed`,
     * `audienceNotAllowed`, `passwordTooShort`, `expiryTooLate`…), which the screen words.
     */
    data class Refused(val error: String, val reason: String?) : ShareCall<Nothing>

    /** The page, type, link or person is gone or hidden (404; the two read the same). */
    data object NotFound : ShareCall<Nothing>

    /** The server can't be reached: "You're offline. Sharing needs a connection." */
    data object Offline : ShareCall<Nothing>

    /** The session ended: the app's signed-out flow takes over. */
    data object SignedOut : ShareCall<Nothing>

    /** 429: try again after [retryAfterSeconds]. */
    data class RateLimited(val retryAfterSeconds: Long) : ShareCall<Nothing>
}

/** The value of an [ShareCall.Ok], or null. */
fun <Value> ShareCall<Value>.valueOrNull(): Value? = (this as? ShareCall.Ok)?.value

/**
 * The share API of **one workspace** on its server, as the signed-in caller (the app gets one per open workspace from
 * its account backend; null for local-only and embedded workspaces, where Share is hidden).
 */
interface ShareBackend {
    /** The workspace this backend shares in. */
    val workspaceId: String

    /**
     * The page share dialog (ui-share.md §1): `GET /api/v1/w/{id}/pages/{pageId}/share`. Rows, links (Full holders
     * only), the members cap, type shares, the schema note's types, the link rules. [ShareCall.NotFound] when the page
     * is hidden or gone.
     *
     * Example: `when (val call = backend.shareDialog(pageId)) { is ShareCall.Ok -> show(call.value) … }`
     */
    suspend fun shareDialog(pageId: String): ShareCall<ShareDialogResponse>

    /**
     * The people picker (§1.3): workspace members by name or username prefix, organization members and existing guests
     * by prefix, the exact username of anyone else on the server, and "Everyone in <organization>". An empty [query]
     * answers no people.
     */
    suspend fun people(query: String): ShareCall<PeopleResponse>

    /**
     * The shown names of [userIds] who wrote something visible here but may not be members (guest-accounts.md §8:
     * comment authors, deleted ones included): `GET /api/v1/w/{id}/names?ids=…`. [ShareCall.NotFound] from a server
     * without it (the default here).
     */
    suspend fun userNames(userIds: Collection<String>): ShareCall<io.hiki.core.accounts.UserNamesResponse> = ShareCall.NotFound

    /**
     * Why [subject] has its level on [pageId] (§1.5): reasons with who set them and when (G-SH2); [subject] null
     * explains the caller's own access ("Why you have full access").
     */
    suspend fun explain(pageId: String, subject: SubjectRef?): ShareCall<AccessExplanationResponse>

    /**
     * What [commands] would change before they are sent (§1.6, What changes): the caller's own impact, every affected
     * principal, who keeps access and why, whether the caller locks themselves out.
     */
    suspend fun preview(commands: List<AccessCommandBody>): ShareCall<AccessPreviewResponse>

    /**
     * Applies [commands] as one (A13; G-SH3 for "Keep my access": `setEntry(me, full)` then the restriction, the
     * second authorized against the state after the first). The change is live at once; the dialog then reloads.
     */
    suspend fun apply(commands: List<AccessCommandBody>): ShareCall<Unit>

    /** Creates a link (§1.7): answers the link and its address (`https://<host>/s/<token>`). */
    suspend fun createLink(request: CreateLinkRequest): ShareCall<LinkAddressResponse>

    /** Changes a link's audience, level, password, expiry or preview switch; applied at once. */
    suspend fun updateLink(linkId: String, request: UpdateLinkRequest): ShareCall<LinkSummary>

    /** Reset link: a new address; the old one stops working at once. */
    suspend fun resetLink(linkId: String): ShareCall<LinkAddressResponse>

    /** Revoke link: stops working at once for everyone, and its anonymous sessions end (their sockets close). */
    suspend fun revokeLink(linkId: String): ShareCall<Unit>

    /** Undo of Revoke: the link works again (its anonymous sessions stay signed out). */
    suspend fun restoreLink(linkId: String): ShareCall<LinkSummary>

    /** "Copy link" at any time (G-SH1): the address of an existing link, for Full holders. */
    suspend fun linkAddress(linkId: String): ShareCall<LinkAddressResponse>

    /**
     * View as (§1.8, A23, G-SH6): what [subject] sees within the caller's own visibility, from the dialog of [pageId]
     * (the caller needs Full there). [subject] is `user:<userId>`, `link:<linkId>` or `role:viewer` / `role:editor` (a
     * synthetic member with that role, never seeing more than a real one).
     */
    suspend fun viewAs(pageId: String, subject: String): ShareCall<ViewAsResponse>

    /** The type share dialog (§2, G-SH7): grants, type links, template links, what a template includes. */
    suspend fun typeShareDialog(typeId: String): ShareCall<TypeShareDialogResponse>

    /**
     * `GET …/links/overview` (ui-share.md §7): the workspace's links for Workspace settings → Sharing → Share links;
     * Admins every link, everyone else their own.
     */
    suspend fun workspaceLinks(): ShareCall<io.hiki.core.accounts.WorkspaceLinksResponse> = ShareCall.Refused("notPossible", io.hiki.app.groups.NOT_AVAILABLE_YET)

    /**
     * As a template, Add to workspace (§2): the caller's workspaces where they may create types (`GET
     * /api/v1/templates/targets`). Default: refused with `notAvailableYet` (the dialog then hides the control).
     */
    suspend fun templateTargets(): ShareCall<io.hiki.core.accounts.TemplateTargetsResponse> = ShareCall.Refused("notPossible", io.hiki.app.groups.NOT_AVAILABLE_YET)

    /**
     * Copies type [typeId] (with the chosen [io.hiki.core.accounts.TemplateImportRequest.options] dependencies) into
     * the request's workspace (`POST …/types/{typeId}/template/import`, workspace Admins). Refusals: `needsSchemaEdit`,
     * `overQuota`; a workspace that isn't the caller's is [ShareCall.NotFound].
     */
    suspend fun importTypeTemplate(typeId: String, request: io.hiki.core.accounts.TemplateImportRequest): ShareCall<io.hiki.core.accounts.TemplateImportResponse> =
        ShareCall.Refused("notPossible", io.hiki.app.groups.NOT_AVAILABLE_YET)

    // ---- M9.6: agents in the share dialog (ui-agents.md §3). The defaults answer as a server without them (M9.4). ----

    /**
     * The agents with access to [pageId], the page's Agents row (null on a personal page), the caller's own agents for
     * Add agent (those here marked), and why the caller can't add agents here, if they can't (HTTP: the share dialog's
     * answer, `…/pages/{pageId}/share`). Default: refused with `notAvailableYet` (the dialog then shows no agents).
     */
    suspend fun pageAgents(pageId: String): ShareCall<PageAgents> = ShareCall.Refused("notPossible", io.hiki.app.groups.NOT_AVAILABLE_YET)

    /**
     * An agent's own entry on [pageId] (`AccessCommand.SetEntry(page, Subject.Agent(id), level)`): [level] `edit` or
     * `view` (never `full`: refused with `agentAtMostEdit`), `none` (No access here and below), or null (Remove: back to
     * inherited). Adding needs the caller to own the agent, to may add agents here and to see the page, at no more
     * than their own level (`agentGrantNeedsOwner`, `mayNotAddAgents`, `agentsOffHere`, `agentAboveOwner`).
     */
    suspend fun setAgentLevel(pageId: String, agentId: String, level: String?): ShareCall<Unit> = ShareCall.Refused("notPossible", io.hiki.app.groups.NOT_AVAILABLE_YET)

    /** The page's Agents row (`SetEntry(page, Subject.Agents, level)`): `edit`, `view`, `none`; null back to inherited. */
    suspend fun setAgentsRow(pageId: String, level: String?): ShareCall<Unit> = ShareCall.Refused("notPossible", io.hiki.app.groups.NOT_AVAILABLE_YET)

    /** Why an agent has its level on [pageId]: its grant, its owner's cap, the Agents row (HTTP: from its share-dialog row). */
    suspend fun explainAgent(pageId: String, agentId: String): ShareCall<AgentExplanation> = ShareCall.Refused("notPossible", io.hiki.app.groups.NOT_AVAILABLE_YET)

    /**
     * New agent from the Share dialog (`POST /api/v1/account/agents`, the account's route): the agent with no access yet and
     * its first key's secret, once. The dialog then shares the page with it (or Not now).
     */
    suspend fun createAgent(name: String): ShareCall<io.hiki.app.agents.CreatedAgent> = ShareCall.Refused("notPossible", io.hiki.app.groups.NOT_AVAILABLE_YET)

    // ---- Guest invites from the share dialog (guest-accounts.md Q2, decided 2026-11-30) ----

    /**
     * "Invite a new guest" (`POST /api/v1/guest-invites`, the server's route, not the workspace's): a single-use invite
     * link carrying the request's page share, shown once. Refusals ([io.hiki.core.accounts.GuestRefusals]):
     * `membersMayNotInvite`, `shareRequired`, `guestLimitReached`, `mayNotInvite`, `usernameTaken`, `usernameInvalid`,
     * `guestsNotAllowed`, `needsFullAccess`. Default: refused with `notAvailableYet`.
     */
    suspend fun createGuestInvite(request: io.hiki.core.accounts.CreateGuestInviteRequest): ShareCall<io.hiki.core.accounts.GuestInviteCreated> =
        ShareCall.Refused("notPossible", io.hiki.app.groups.NOT_AVAILABLE_YET)
}

/**
 * The link holder's side (ui-share.md §4, A25): the web app opened through `/s/<token>` asks who it is, and an
 * anonymous holder may give a name. Also "Shared with me" for signed-in users.
 */
interface LinkSessionBackend {
    /** `GET /api/v1/link-session`: null when this tab isn't a link session (the normal app starts). */
    suspend fun linkSession(): ShareCall<LinkSessionResponse>

    /** `PATCH /api/v1/link-session` (G-SH4): "Lukas" → shown as "Lukas (visitor)"; 1–40 characters. */
    suspend fun setDisplayName(name: String): ShareCall<Unit>

    /** The signed-in user's kept links (A25 proposed (45)). */
    suspend fun sharedWithMe(): ShareCall<SharedWithMeResponse>

    /** Removes a kept link from "Shared with me". */
    suspend fun forgetKeptLink(linkId: String): ShareCall<Unit>
}
