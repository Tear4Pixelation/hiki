package io.hiki.app.groups

import io.hiki.app.sharing.ShareCall
import io.hiki.core.accounts.CreateInviteLinkRequest
import io.hiki.core.accounts.InviteLinkAddress
import io.hiki.core.accounts.InviteLinkCreated
import io.hiki.core.accounts.InviteLinkDetail
import io.hiki.core.accounts.InviteLinksResponse
import io.hiki.core.accounts.UpdateInviteLinkRequest

/**
 * A workspace's invite links (hiki/docs/ui-groups.md §1.5; accounts.md §7a GR6; server `InviteLinkRoutes.kt`), for its
 * Admins: every other caller gets [ShareCall.NotFound] or `readOnly`. The token never reaches the screens except
 * through [inviteLinkAddress], [createInviteLink] and [resetInviteLink].
 */
interface InviteLinksBackend {
    /** `GET /api/v1/w/{id}/invite-links`: active, used-up and expired links, and what a new one may name. */
    suspend fun inviteLinks(): ShareCall<InviteLinksResponse>

    /** `POST /api/v1/w/{id}/invite-links`: the new link and its address (shown once in "Invite link created"). */
    suspend fun createInviteLink(request: CreateInviteLinkRequest): ShareCall<InviteLinkCreated>

    /**
     * M9.3: a new link whose people also get "May add agents" ([mayAddAgents]; ignored for an Admin link, Admins always
     * may; `HttpGroupsBackend` sends [CreateInviteLinkRequest.mayAddAgents]). The default, for a backend that can't
     * carry it: without it, the plain create; with it, refused with [NOT_AVAILABLE_YET] rather than dropping the switch
     * silently.
     */
    suspend fun createInviteLink(request: CreateInviteLinkRequest, mayAddAgents: Boolean): ShareCall<InviteLinkCreated> =
        if (mayAddAgents && request.role != "admin") ShareCall.Refused("notPossible", NOT_AVAILABLE_YET) else createInviteLink(request)

    /** `GET /api/v1/invite-links/{id}`: a link's page (Uses, Who joined). */
    suspend fun inviteLink(linkId: String): ShareCall<InviteLinkDetail>

    /** `PATCH /api/v1/invite-links/{id}`: new limits for the next people who join ("Allow 10 more" reopens a used-up link). */
    suspend fun updateInviteLink(linkId: String, request: UpdateInviteLinkRequest): ShareCall<InviteLinkDetail>

    /** `DELETE /api/v1/invite-links/{id}`: revoke; people who joined stay. */
    suspend fun revokeInviteLink(linkId: String): ShareCall<Unit>

    /** `POST /api/v1/invite-links/{id}/restore`: Undo of a revoke. */
    suspend fun restoreInviteLink(linkId: String): ShareCall<InviteLinkDetail>

    /** `POST /api/v1/invite-links/{id}/reset`: a new address; the old one stops working at once. */
    suspend fun resetInviteLink(linkId: String): ShareCall<InviteLinkAddress>

    /** `GET /api/v1/invite-links/{id}/address`: Copy at any time. */
    suspend fun inviteLinkAddress(linkId: String): ShareCall<InviteLinkAddress>

    /** `DELETE /api/v1/invite-links/{id}/joined/{userId}`: Who joined → Remove (the use isn't given back). */
    suspend fun removeJoined(linkId: String, userId: String): ShareCall<InviteLinkDetail>
}
