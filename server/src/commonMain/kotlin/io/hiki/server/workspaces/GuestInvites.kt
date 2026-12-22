package io.hiki.server.workspaces

import io.hiki.core.access.AccessCommand
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.CommandRefusalReason
import io.hiki.core.access.PropertyAccess
import io.hiki.core.access.Refusal
import io.hiki.core.access.Subject
import io.hiki.core.access.UserId
import io.hiki.core.accounts.AccessRefusalBody
import io.hiki.core.accounts.CreateGuestInviteRequest
import io.hiki.core.accounts.GuestInviteCreated
import io.hiki.core.accounts.GuestInviteShare
import io.hiki.core.accounts.GuestRefusals
import io.hiki.core.accounts.RevokedInviteResponse
import io.hiki.core.model.PageId
import io.hiki.core.model.isValidUuid
import io.hiki.core.sync.SyncApi
import io.hiki.core.sync.SyncErrors
import io.hiki.server.AccessCommandResult
import io.hiki.server.AccountPrincipals
import io.hiki.server.LocalPrincipals
import io.hiki.server.Principal
import io.hiki.server.accounts.Accounts
import io.hiki.server.accounts.Actor
import io.hiki.server.accounts.AdminResult
import io.hiki.server.accounts.AuthRefusal
import io.hiki.server.accounts.GuestAccounts
import io.hiki.server.accounts.InvitePayload
import io.hiki.server.hikiPrincipal
import io.hiki.server.respondError
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.post
import kotlin.time.Duration.Companion.days

/**
 * Guest invites from the app (docs/guest-accounts.md §2, Q2 decided 2026-11-30, ★Q3): organization Owners and Admins
 * (while "may invite new people" is on), and any member from a page they can share (while "Members may invite guests" is
 * on, within the organization's guests per member; [io.hiki.server.accounts.GuestInvitePolicy] decides) create a
 * single-use `/invite/<token>` link for a guest account, optionally with a remove-after date and **one** page share (Can
 * view / comment / edit, never Full, with the per-page "May add agents" and its property access; required for members), checked against the
 * inviter's rights now and applied with them again when the guest signs up ([applyShare]). The inviter becomes the
 * guest's sponsor (`users.invited_by`). The admin account's invites go through `/admin/invites`.
 */
class GuestInvites(private val accounts: Accounts, private val workspaces: Workspaces) {
    /** The outcome of [create]: the link, or an HTTP status with its error code and optional reason. */
    sealed interface Answer {
        data class Created(val value: GuestInviteCreated) : Answer

        data class Refused(val status: HttpStatusCode, val error: String, val reason: String? = null) : Answer
    }

    suspend fun create(inviter: UserId, sessionId: String?, request: CreateGuestInviteRequest): Answer {
        accounts.guests.inviteRefusal(inviter, carriesShare = request.share != null)?.let { refusal ->
            val status = when (refusal) {
                GuestRefusals.SHARE_REQUIRED -> HttpStatusCode.BadRequest
                GuestRefusals.GUEST_LIMIT_REACHED -> HttpStatusCode.Conflict
                else -> HttpStatusCode.Forbidden
            }
            return Answer.Refused(status, refusal)
        }
        if (request.expiresInDays !in 1..INVITE_MAX_DAYS) return Answer.Refused(HttpStatusCode.BadRequest, "invalidExpiry")
        val removeAfter = accounts.guests.validRemoveAfter(request.removeAfter)
        if (removeAfter == GuestAccounts.INVALID) return Answer.Refused(HttpStatusCode.BadRequest, GuestRefusals.INVALID_REMOVE_AFTER)
        val share = request.share?.let { requested ->
            when (val checked = checkShare(inviter, requested)) {
                is ShareCheck.Ok -> checked.share
                is ShareCheck.Refused -> return checked.answer
            }
        }
        val payload = InvitePayload(username = request.username, guest = true, removeAfter = removeAfter?.toEpochMilliseconds(), share = share)
        return when (val result = accounts.admin.createInvite(payload, request.expiresInDays.days, Actor.Person(inviter, sessionId))) {
            is AdminResult.Done -> {
                val link = result.value
                Answer.Created(
                    GuestInviteCreated(
                        link.id, accounts.config.publicOrigin.trimEnd('/') + link.path, link.expiresAt?.toEpochMilliseconds(),
                        removeAfter?.toEpochMilliseconds(), payload.username?.let { io.hiki.server.accounts.Usernames.normalize(it) }, share,
                    ),
                )
            }
            is AdminResult.Failed -> {
                val refusal = result.refusals.byField.values.first()
                val status = if (refusal == AuthRefusal.UsernameTaken) HttpStatusCode.Conflict else HttpStatusCode.BadRequest
                Answer.Refused(status, refusal.code)
            }
        }
    }

    private sealed interface ShareCheck {
        data class Ok(val share: GuestInviteShare) : ShareCheck

        data class Refused(val answer: Answer.Refused) : ShareCheck
    }

    /**
     * The invite's page share as the inviter could give it now (★Q3, ★Q5): a level of view, comment or edit; a workspace
     * listed for them and a page they may share (Full); guests allowed there. Hidden pages and unknown workspaces read
     * 404, as everywhere.
     */
    private suspend fun checkShare(inviter: UserId, share: GuestInviteShare): ShareCheck {
        val notFound = ShareCheck.Refused(Answer.Refused(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND))
        val level = levelOf(share.level) ?: return ShareCheck.Refused(Answer.Refused(HttpStatusCode.BadRequest, "invalidLevel"))
        // A16: like a link's or the share dialog's, an unknown property access is refused; `edit` below Can edit is
        // stored as given and capped by the level when resolved (core propertyAccessAt).
        val propertyAccess = share.propertyAccess?.let { name ->
            PropertyAccess.ofWire(name) ?: return ShareCheck.Refused(Answer.Refused(HttpStatusCode.BadRequest, INVALID_PROPERTY_ACCESS))
        }
        if (!isValidUuid(share.pageId) || !accounts.workspaces.isListed(inviter, share.workspaceId)) return notFound
        val command = AccessCommand.SetEntry(PageId(share.pageId), Subject.User(PROBE_USER), level, propertyAccess, share.mayAddAgents)
        val verdict = workspaces.registry.withWorkspace(share.workspaceId) { open ->
            when (val reason = open.service.authorizeAccessCommand(LocalPrincipals.userKey(inviter.value), command)) {
                null -> if (guestsAllowedIn(open)) null else Answer.Refused(HttpStatusCode.Forbidden, "readOnly", "guestsNotAllowed")
                else -> refusalOf(reason)
            }
        }
        return when (verdict) {
            is WorkspaceUse.Done -> verdict.value?.let { ShareCheck.Refused(it) } ?: ShareCheck.Ok(share.copy(level = level.name.lowercase(), propertyAccess = propertyAccess?.wireName))
            else -> notFound
        }
    }

    private fun refusalOf(reason: CommandRefusalReason): Answer.Refused {
        val name = reason.name.replaceFirstChar { it.lowercase() }
        return when (reason.refusal) {
            Refusal.NotFound -> Answer.Refused(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
            Refusal.ReadOnly -> Answer.Refused(HttpStatusCode.Forbidden, "readOnly", name)
            else -> Answer.Refused(HttpStatusCode.Conflict, "notPossible", name)
        }
    }

    /** A8: an organization workspace gives pages to people outside it only while "Allow guests" is on. */
    private suspend fun guestsAllowedIn(open: OpenWorkspace): Boolean {
        val orgId = (open.principals as? AccountPrincipals)?.organization ?: return true
        return accounts.organizations.organization(orgId)?.settings?.allowGuests ?: false
    }

    /**
     * Applies an accepted guest invite's page share for new guest account [user] with [inviter]'s rights now (★Q3): the
     * same command as the share dialog's (audited, notified as `share.added`), refused quietly if the inviter can't give
     * it any more or "Allow guests" went off.
     */
    suspend fun applyShare(user: UserId, share: GuestInviteShare, inviter: UserId) {
        val level = levelOf(share.level) ?: return
        if (!isValidUuid(share.pageId)) return
        // Invites stored before property access (or without one): null, the guest default applies.
        val propertyAccess = PropertyAccess.ofWire(share.propertyAccess)
        workspaces.registry.withWorkspace(share.workspaceId) { open ->
            if (!guestsAllowedIn(open)) return@withWorkspace AccessCommandResult.Applied
            val command = AccessCommand.SetEntry(PageId(share.pageId), Subject.User(user), level, propertyAccess, share.mayAddAgents)
            workspaces.applyAccessCommand(open, LocalPrincipals.userKey(inviter.value), command)
        }
    }

    /**
     * Q7: may guest account [userId] have agents now? True if a page share somewhere (theirs or a group's they're in)
     * carries "May add agents" in a workspace they are listed in, where agents are allowed and they aren't blocked.
     */
    suspend fun guestMayHaveAgents(userId: UserId): Boolean {
        val key = LocalPrincipals.userKey(userId.value)
        for (listed in accounts.workspaces.listedFor(userId)) {
            val use = workspaces.registry.withWorkspace(listed.workspace.id) { open ->
                val tree = open.service.accessSnapshot.tree
                val facts = open.principals.factsOf(key, tree.access, tree.settings)
                facts.resolvable && tree.settings.agentsAllowed &&
                    tree.access.pageAgentAdders.any { (pageId, subjects) -> subjects.any { it in facts.subjects } && tree.exists(pageId) }
            }
            if ((use as? WorkspaceUse.Done)?.value == true) return true
        }
        return false
    }

    companion object {
        /** A5: an invite link lasts at most 30 days. */
        const val INVITE_MAX_DAYS = 30

        /** 400: the share's property access isn't `hidden`, `read` or `edit` (the links' code). */
        const val INVALID_PROPERTY_ACCESS = "invalidPropertyAccess"

        /** A user id no account has: the share check asks "may the inviter give this level to someone here?". */
        private val PROBE_USER = UserId("00000000-0000-7000-8000-000000000000")

        private fun levelOf(wire: String): AccessLevel? =
            AccessLevel.entries.firstOrNull { it.name.lowercase() == wire }?.takeIf { it == AccessLevel.View || it == AccessLevel.Comment || it == AccessLevel.Edit }
    }
}

/**
 * `POST /api/v1/guest-invites` and `DELETE /api/v1/guest-invites/{id}` (guest-accounts.md §10.1). Signed-in people only
 * (link holders and agents: 404).
 */
internal fun Route.guestInviteRoutes(guestInvites: GuestInvites, accounts: Accounts) {
    post(GUEST_INVITES_PATH) {
        val user = call.hikiPrincipal as? Principal.User ?: return@post call.respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
        val request = call.receiveJson(CreateGuestInviteRequest.serializer()) ?: return@post
        when (val answer = guestInvites.create(user.userId, user.sessionId, request)) {
            is GuestInvites.Answer.Created -> call.respondWorkspaceJson(GuestInviteCreated.serializer(), answer.value, HttpStatusCode.Created)
            is GuestInvites.Answer.Refused -> {
                val reason = answer.reason
                if (reason != null) call.respondRefusal(answer.status, AccessRefusalBody(answer.error, reason)) else call.respondError(answer.status, answer.error)
            }
        }
    }
    delete("$GUEST_INVITES_PATH/{id}") {
        val user = call.hikiPrincipal as? Principal.User ?: return@delete call.respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
        val id = call.parameters["id"].orEmpty()
        if (!accounts.admin.revokeOwnInvite(id, user.userId, Actor.Person(user.userId, user.sessionId))) {
            return@delete call.respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
        }
        call.respondWorkspaceJson(RevokedInviteResponse.serializer(), RevokedInviteResponse())
    }
}

const val GUEST_INVITES_PATH: String = "${SyncApi.PREFIX}/guest-invites"
