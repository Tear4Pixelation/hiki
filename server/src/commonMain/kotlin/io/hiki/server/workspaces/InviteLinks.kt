package io.hiki.server.workspaces

import io.hiki.core.access.GroupId
import io.hiki.core.access.GroupScope
import io.hiki.core.access.OrgId
import io.hiki.core.access.OrgRole
import io.hiki.core.access.UserId
import io.hiki.core.access.WorkspaceRole
import io.hiki.core.accounts.CreateInviteLinkRequest
import io.hiki.core.accounts.GroupRef
import io.hiki.core.accounts.GuestLimits
import io.hiki.core.accounts.GuestRefusals
import io.hiki.core.accounts.InviteLinkAccounts
import io.hiki.core.accounts.InviteLinkAddress
import io.hiki.core.accounts.InviteLinkCreated
import io.hiki.core.accounts.InviteLinkDetail
import io.hiki.core.accounts.InviteLinkJoined
import io.hiki.core.accounts.InviteLinkLimits
import io.hiki.core.accounts.InviteLinkRefusals
import io.hiki.core.accounts.InviteLinkScopeRef
import io.hiki.core.accounts.InviteLinkStatuses
import io.hiki.core.accounts.InviteLinkSummary
import io.hiki.core.accounts.InviteLinkWorkspace
import io.hiki.core.accounts.InviteLinksResponse
import io.hiki.core.accounts.UpdateInviteLinkRequest
import io.hiki.core.sync.wireName
import io.hiki.core.sync.workspaceRoleOfWire
import io.hiki.server.accounts.JoinGet
import io.hiki.server.AccessCommandResult
import io.hiki.server.AccountPrincipals
import io.hiki.server.LocalPrincipals
import io.hiki.server.accounts.Accounts
import io.hiki.server.accounts.Actor
import io.hiki.server.accounts.ConsentDirectory
import io.hiki.server.accounts.InviteAccountsParts
import io.hiki.server.accounts.InviteLinkDirectory
import io.hiki.server.accounts.InvitePayloadOfLink
import io.hiki.server.accounts.InviteWorkspacePart
import io.hiki.server.accounts.StoredInviteLink
import io.hiki.server.accounts.UserStatus
import io.hiki.core.access.AccessCommand
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * **Invite links** at both levels (docs/accounts.md §7a GR6; ui-groups.md §1.5, §4): creating, listing, changing,
 * revoking and resetting them (the scope's admins only: anyone else gets 404 as for an unknown link, GR7), and using
 * one (`/join/{token}`).
 *
 * A use is race-safe ([InviteLinkDirectory.reserveUse]: the `accounts.db` parts and the counter in one transaction,
 * `use_count < max_uses` the only counter), then each **workspace part** goes to its writer, **only while the link's
 * creator may still do it** (as M8.6's invites; a dropped part is audited `invite.partDropped`), and the use becomes
 * `applied`. A crash in between leaves `reserved` rows that [reapplyReserved] finishes at startup (every part is
 * idempotent and never lowers a role). A blocked user (GR13) is refused **before** anything is written, with the same
 * "no longer works" as a used-up link: no use is spent.
 */
class InviteLinks(
    private val workspaces: Workspaces,
    private val accounts: Accounts,
    private val organizations: Organizations,
    private val groups: Groups,
) {
    private val directory: InviteLinkDirectory get() = accounts.inviteLinks

    // ---- Who manages a link ----

    /** The organization of [scope]: its own, or the workspace's owner organization. */
    private suspend fun organizationOf(scope: GroupScope): OrgId? = when (scope) {
        is GroupScope.Org -> scope.orgId
        is GroupScope.Workspace -> accounts.workspaces.registered(scope.workspaceId)?.organizationId
    }

    /** True if [userId] administers [scope] now: an Owner or Admin of the organization, an Admin of the workspace. */
    private suspend fun administers(scope: GroupScope, userId: UserId): Boolean = when (scope) {
        is GroupScope.Org -> organizations.roleOf(scope.orgId, userId)?.administers == true
        is GroupScope.Workspace -> workspaceRoleOf(scope.workspaceId, userId) == WorkspaceRole.Admin
    }

    private suspend fun workspaceRoleOf(workspaceId: String, userId: UserId): WorkspaceRole? {
        if (accounts.workspaces.registered(workspaceId) == null) return null
        val use = workspaces.registry.withWorkspace(workspaceId) { open -> open.service.visibilityOf(LocalPrincipals.userKey(userId.value)).role }
        return (use as? WorkspaceUse.Done)?.value
    }

    /** The link [linkId] if [userId] administers its scope; else null (404, exactly like an unknown link). */
    private suspend fun managed(linkId: String, userId: UserId): StoredInviteLink? {
        val link = directory.link(linkId) ?: return null
        return link.takeIf { administers(it.scope, userId) }
    }

    // ---- Summaries ----

    private suspend fun scopeRefOf(scope: GroupScope): InviteLinkScopeRef = when (scope) {
        is GroupScope.Org -> InviteLinkScopeRef(scope.kindName, scope.scopeId, accounts.organizations.current().nameOf(scope.orgId) ?: "Organization")
        is GroupScope.Workspace -> InviteLinkScopeRef(scope.kindName, scope.scopeId, accounts.workspaces.registered(scope.workspaceId)?.name ?: "Workspace")
    }

    private suspend fun groupRefs(groupIds: List<String>): List<GroupRef> = groupRefsOf(accounts, groupIds.map(::GroupId))

    internal suspend fun summaryOf(link: StoredInviteLink): InviteLinkSummary {
        val creator = accounts.user(link.createdBy)
        val workspaceNames = link.payload.workspaces.map { part ->
            InviteLinkWorkspace(part.workspaceId, part.role, accounts.workspaces.registered(part.workspaceId)?.name)
        }
        return InviteLinkSummary(
            id = link.id,
            scope = scopeRefOf(link.scope),
            role = link.payload.role,
            orgRole = link.payload.orgRole,
            groups = groupRefs(link.payload.groups),
            workspaces = workspaceNames,
            alsoJoinOrg = link.payload.alsoJoinOrg,
            allowNewAccounts = link.allowNewAccounts,
            maxUses = link.maxUses,
            useCount = link.useCount,
            expiresAt = link.expiresAt.toEpochMilliseconds(),
            createdBy = link.createdBy.value,
            createdByName = creator?.displayName,
            createdAt = link.createdAt.toEpochMilliseconds(),
            status = link.statusAt(accounts.clock.now()),
            lifetime = link.payload.lifetime,
            mayAddAgents = link.payload.mayAddAgents,
            account = accountOf(link),
            removeAfterDays = link.payload.removeAfterDays.takeIf { link.payload.makesGuests },
        )
    }

    /** A workspace link's Member | Guest (stored links without it read as `member`); null for organization links. */
    private suspend fun accountOf(link: StoredInviteLink): String? = when {
        link.scope !is GroupScope.Workspace -> null
        link.payload.makesGuests -> InviteLinkAccounts.GUEST
        accounts.workspaces.registered(link.scope.workspaceId)?.ownerKind == "user" -> null
        else -> InviteLinkAccounts.MEMBER
    }

    /**
     * May [creator] make guest accounts through a link of [orgId]'s workspace now (guest-accounts.md Q2's policy, the link
     * standing for the page share; guests allowed in the organization)? Null if so, else the [GuestRefusals] code.
     */
    private suspend fun guestLinkRefusal(orgId: OrgId?, creator: UserId, onLimit: (Int) -> Unit = {}): String? {
        if (orgId == null || accounts.organizations.organization(orgId)?.settings?.allowGuests != true) return GuestRefusals.MAY_NOT_INVITE
        return accounts.guests.inviteRefusal(creator, carriesShare = true, onLimit)
    }

    /**
     * May new people create an account from [link] now: its switch on, and for a Guest link its creator still allowed to
     * invite guests (and below their limit, each account counting); for other links the server's "Owners and Admins may
     * invite new people".
     */
    suspend fun newAccountsOpen(link: StoredInviteLink): Boolean = link.allowNewAccounts && if (link.payload.makesGuests) {
        guestLinkRefusal(organizationOf(link.scope), link.createdBy) == null
    } else {
        accounts.admin.adminsMayInvite()
    }

    /** The scope's list: links that aren't revoked or expired (ui-groups.md §1.5: those leave the list), newest first. */
    private suspend fun linkListOf(scope: GroupScope): List<InviteLinkSummary> {
        val now = accounts.clock.now()
        return directory.linksOf(scope).filter { it.statusAt(now) != InviteLinkStatuses.EXPIRED }.map { summaryOf(it) }
    }

    private fun addressOf(token: String): String = accounts.config.publicOrigin.trimEnd('/') + JOIN_PATH_PREFIX + token

    // ---- Listing ----

    /** `GET /api/v1/w/{id}/invite-links` (workspace Admins; other members 403, everyone else 404). */
    suspend fun workspaceLinks(open: OpenWorkspace, principalKey: String): OrgResult<InviteLinksResponse> {
        val role = open.service.visibilityOf(principalKey).role ?: return OrgResult.NotFound
        if (role != WorkspaceRole.Admin) return OrgResult.Refused("needsWorkspaceAdmin")
        val userId = Workspaces.userIdOf(principalKey) ?: return OrgResult.NotFound
        val scope = GroupScope.Workspace(open.id)
        val orgId = (open.principals as? AccountPrincipals)?.organization
        val roster = accounts.groups.ensureLoaded()
        val usableGroups = roster.groupsIn(scope).filter { it.record.sso == null }.map { groups.summaryOf(it, managedByMe = true) }
        val personal = (open.principals as? AccountPrincipals)?.isPersonal == true
        var guestsPerMember: Int? = null
        val guestRefusal = if (personal) GuestRefusals.MAY_NOT_INVITE else guestLinkRefusal(orgId, userId) { guestsPerMember = it }
        return OrgResult.Done(
            InviteLinksResponse(
                links = linkListOf(scope),
                canCreate = directory.activeCount(scope) < InviteLinkLimits.MAX_ACTIVE_PER_SCOPE,
                newAccountsAllowed = accounts.admin.adminsMayInvite(),
                canAddToOrganization = orgId != null && organizations.roleOf(orgId, userId)?.administers == true,
                groups = usableGroups,
                mayInviteGuests = guestRefusal == null,
                guestInviteRefusal = guestRefusal.takeIf { !personal && orgId != null },
                guestsPerMember = guestsPerMember.takeIf { guestRefusal == GuestRefusals.GUEST_LIMIT_REACHED },
            ),
        )
    }

    /** `GET /api/v1/orgs/{id}/invite-links` (the organization's Owners and Admins; Members 403, outsiders 404). */
    suspend fun orgLinks(orgId: OrgId, userId: UserId): OrgResult<InviteLinksResponse> {
        val role = organizations.roleOf(orgId, userId)
        if (role?.isMember != true) return OrgResult.NotFound
        if (!role.administers) return OrgResult.Refused("needsOrgAdmin")
        val scope = GroupScope.Org(orgId)
        val roster = accounts.groups.ensureLoaded()
        val orgGroups = roster.groupsIn(scope).filter { it.record.sso == null }.map { groups.summaryOf(it, managedByMe = true) }
        val orgWorkspaces = accounts.workspaces.ofOrganization(orgId).map { InviteLinkWorkspace(it.id, WorkspaceRole.Viewer.wireName, it.name) }
        return OrgResult.Done(
            InviteLinksResponse(
                links = linkListOf(scope),
                canCreate = directory.activeCount(scope) < InviteLinkLimits.MAX_ACTIVE_PER_SCOPE,
                newAccountsAllowed = accounts.admin.adminsMayInvite(),
                canAddToOrganization = true,
                groups = orgGroups,
                workspaces = orgWorkspaces,
            ),
        )
    }

    // ---- Creating ----

    /** The limits of GR6: uses 1–1,000, an expiry in the future and at most 30 days ahead (a minute of slack for clocks). */
    private fun limitsValid(maxUses: Int, expiresAt: Instant): Boolean {
        val now = accounts.clock.now()
        return maxUses in InviteLinkLimits.MIN_USES..InviteLinkLimits.MAX_USES &&
            expiresAt > now && expiresAt <= now + InviteLinkLimits.MAX_LIFETIME_DAYS.days + 1.minutes
    }

    /** A known expiry option ([io.hiki.core.accounts.InviteLinkLifetimes]), or null. */
    private fun lifetimeOf(value: String?): String? = value?.takeIf { it in io.hiki.core.accounts.InviteLinkLifetimes.ALL }

    /** A role a link may give in a workspace: Admin, Editor or Viewer (never Commenter here, never Owner). */
    private fun linkRole(wire: String?): WorkspaceRole? =
        workspaceRoleOfWire(wire)?.takeIf { it == WorkspaceRole.Admin || it == WorkspaceRole.Editor || it == WorkspaceRole.Viewer }

    /** The groups of [scope] named by [ids], if every one exists there and isn't an SSO group (whose members are the provider's). */
    private fun groupsOfScope(scope: GroupScope, ids: List<String>): List<String>? {
        val roster = accounts.groups.current()
        val distinct = ids.distinct()
        if (distinct.size > MAX_GROUPS_PER_LINK) return null
        return distinct.takeIf { all -> all.all { id -> roster.group(GroupId(id))?.let { it.scope == scope && it.record.sso == null } == true } }
    }

    /** `POST /api/v1/w/{id}/invite-links` (workspace Admins). */
    suspend fun createWorkspaceLink(open: OpenWorkspace, principalKey: String, actor: Actor.Person, request: CreateInviteLinkRequest): OrgResult<InviteLinkCreated> {
        val role = open.service.visibilityOf(principalKey).role ?: return OrgResult.NotFound
        if (role != WorkspaceRole.Admin) return OrgResult.Refused("needsWorkspaceAdmin")
        accounts.groups.ensureLoaded()
        val scope = GroupScope.Workspace(open.id)
        val orgId = (open.principals as? AccountPrincipals)?.organization
        val linkRole = if (request.role == null) null else (linkRole(request.role) ?: return OrgResult.NotPossible(InviteLinkRefusals.INVALID_PAYLOAD))
        // M9.2 (accounts.md 15): a personal workspace's links add people to its groups only (no role, no agents switch).
        if ((open.principals as? AccountPrincipals)?.isPersonal == true && (linkRole != null || request.mayAddAgents)) {
            return OrgResult.NotPossible(io.hiki.core.accounts.GroupRefusals.PERSONAL_WORKSPACE)
        }
        val groupIds = groupsOfScope(scope, request.groups) ?: return OrgResult.NotPossible(InviteLinkRefusals.INVALID_PAYLOAD)
        if (linkRole == null && groupIds.isEmpty() && !request.mayAddAgents) return OrgResult.NotPossible(InviteLinkRefusals.INVALID_PAYLOAD)
        if (request.orgRole != null || request.workspaces.isNotEmpty()) return OrgResult.NotPossible(InviteLinkRefusals.INVALID_PAYLOAD)
        if (request.alsoJoinOrg && (orgId == null || organizations.roleOf(orgId, actor.userId)?.administers != true)) return OrgResult.Refused("needsOrgAdmin")
        val personal = (open.principals as? AccountPrincipals)?.isPersonal == true
        // Member | Guest (2026-12-01): Member joins outsiders to the organization when the creator administers it.
        val account = when (request.account) {
            null -> if (request.alsoJoinOrg) InviteLinkAccounts.MEMBER else null
            InviteLinkAccounts.MEMBER, InviteLinkAccounts.GUEST -> request.account
            else -> return OrgResult.NotPossible(InviteLinkRefusals.INVALID_PAYLOAD)
        }
        if (account != null && personal) return OrgResult.NotPossible(InviteLinkRefusals.INVALID_PAYLOAD)
        val guest = account == InviteLinkAccounts.GUEST
        if (!guest && request.removeAfterDays != null) return OrgResult.NotPossible(InviteLinkRefusals.INVALID_PAYLOAD)
        if (guest) {
            if (request.alsoJoinOrg) return OrgResult.NotPossible(InviteLinkRefusals.INVALID_PAYLOAD)
            // ★Q5: a guest account is at most an Editor.
            if (linkRole == WorkspaceRole.Admin) return OrgResult.NotPossible(GuestRefusals.GUEST_CAP)
            if (request.removeAfterDays != null && request.removeAfterDays !in 1..GuestLimits.MAX_REMOVE_AFTER_DAYS) return OrgResult.NotPossible(GuestRefusals.INVALID_REMOVE_AFTER)
            guestLinkRefusal(orgId, actor.userId)?.let { return OrgResult.Refused(it) }
        }
        val joinsOrganization = account == InviteLinkAccounts.MEMBER && orgId != null && organizations.roleOf(orgId, actor.userId)?.administers == true
        val payload = InvitePayloadOfLink(
            role = linkRole?.wireName, groups = groupIds, alsoJoinOrg = request.alsoJoinOrg || joinsOrganization, lifetime = lifetimeOf(request.lifetime),
            mayAddAgents = request.mayAddAgents, account = account, removeAfterDays = request.removeAfterDays.takeIf { guest },
        )
        return create(scope, payload, request, actor, orgId)
    }

    /** `POST /api/v1/orgs/{id}/invite-links` (the organization's Owners and Admins). */
    suspend fun createOrgLink(orgId: OrgId, actor: Actor.Person, request: CreateInviteLinkRequest): OrgResult<InviteLinkCreated> {
        val role = organizations.roleOf(orgId, actor.userId)
        if (role?.isMember != true) return OrgResult.NotFound
        if (!role.administers) return OrgResult.Refused("needsOrgAdmin")
        accounts.groups.ensureLoaded()
        val scope = GroupScope.Org(orgId)
        val orgRole = OrgRole.ofWire(request.orgRole)?.takeIf { it == OrgRole.Member || it == OrgRole.Admin } ?: return OrgResult.NotPossible(InviteLinkRefusals.INVALID_PAYLOAD)
        val groupIds = groupsOfScope(scope, request.groups) ?: return OrgResult.NotPossible(InviteLinkRefusals.INVALID_PAYLOAD)
        val orgWorkspaces = accounts.workspaces.ofOrganization(orgId).map { it.id }.toSet()
        val parts = request.workspaces.distinctBy { it.workspaceId }.map { part ->
            val partRole = linkRole(part.role)
            if (part.workspaceId !in orgWorkspaces || partRole == null) return OrgResult.NotPossible(InviteLinkRefusals.INVALID_PAYLOAD)
            InviteWorkspacePart(part.workspaceId, partRole.wireName)
        }
        if (request.role != null || request.alsoJoinOrg || request.mayAddAgents || request.account != null || request.removeAfterDays != null) {
            return OrgResult.NotPossible(InviteLinkRefusals.INVALID_PAYLOAD)
        }
        val payload = InvitePayloadOfLink(orgRole = orgRole.wireName, groups = groupIds, workspaces = parts, lifetime = lifetimeOf(request.lifetime))
        return create(scope, payload, request, actor, orgId)
    }

    private suspend fun create(scope: GroupScope, payload: InvitePayloadOfLink, request: CreateInviteLinkRequest, actor: Actor.Person, orgId: OrgId?): OrgResult<InviteLinkCreated> {
        val expiresAt = Instant.fromEpochMilliseconds(request.expiresAt)
        if (!limitsValid(request.maxUses, expiresAt)) return OrgResult.NotPossible(InviteLinkRefusals.INVALID_LIMITS)
        // A Guest link's new accounts follow the guest-invite policy (checked by the caller); others the server setting.
        if (request.allowNewAccounts && !payload.makesGuests && !accounts.admin.adminsMayInvite()) return OrgResult.Refused(InviteLinkRefusals.NEW_ACCOUNTS_NOT_ALLOWED)
        return when (val result = directory.create(scope, payload, request.maxUses, expiresAt, request.allowNewAccounts, actor, orgId)) {
            is InviteLinkDirectory.CreateResult.Done -> OrgResult.Done(InviteLinkCreated(summaryOf(result.link), addressOf(result.token)))
            InviteLinkDirectory.CreateResult.TooMany -> OrgResult.NotPossible(InviteLinkRefusals.TOO_MANY_LINKS)
        }
    }

    // ---- One link ----

    /** `GET /api/v1/invite-links/{id}` (the scope's admins): the link and who joined. */
    suspend fun detail(linkId: String, userId: UserId): OrgResult<InviteLinkDetail> {
        val link = managed(linkId, userId) ?: return OrgResult.NotFound
        val joined = directory.usesOf(link.id).mapNotNull { use ->
            val user = accounts.user(use.userId)?.takeIf { it.status != UserStatus.Deleted } ?: return@mapNotNull null
            InviteLinkJoined(user.id.value, user.username, user.displayName, use.usedAt.toEpochMilliseconds(), use.newAccount, pending = use.state == "reserved")
        }
        return OrgResult.Done(InviteLinkDetail(summaryOf(link), joined))
    }

    /** `PATCH /api/v1/invite-links/{id}`: the limits, applied to the next people who join. */
    suspend fun update(linkId: String, actor: Actor.Person, request: UpdateInviteLinkRequest): OrgResult<InviteLinkDetail> {
        val link = managed(linkId, actor.userId) ?: return OrgResult.NotFound
        val maxUses = request.maxUses ?: link.maxUses
        val expiresAt = request.expiresAt?.let(Instant::fromEpochMilliseconds) ?: link.expiresAt
        if (maxUses !in InviteLinkLimits.MIN_USES..InviteLinkLimits.MAX_USES) return OrgResult.NotPossible(InviteLinkRefusals.INVALID_LIMITS)
        if (request.expiresAt != null && !limitsValid(maxUses, expiresAt)) return OrgResult.NotPossible(InviteLinkRefusals.INVALID_LIMITS)
        return when (directory.updateLimits(link.id, request.maxUses, request.expiresAt?.let(Instant::fromEpochMilliseconds), actor, organizationOf(link.scope), lifetimeOf(request.lifetime))) {
            is InviteLinkDirectory.UpdateResult.Done -> detail(link.id, actor.userId)
            InviteLinkDirectory.UpdateResult.NotFound -> OrgResult.NotFound
            InviteLinkDirectory.UpdateResult.TooMany -> OrgResult.NotPossible(InviteLinkRefusals.TOO_MANY_LINKS)
        }
    }

    /** `DELETE /api/v1/invite-links/{id}`: revoke (people who joined stay). */
    suspend fun revoke(linkId: String, actor: Actor.Person): OrgResult<Unit> {
        val link = managed(linkId, actor.userId) ?: return OrgResult.NotFound
        if (!directory.revoke(link.id, actor, organizationOf(link.scope))) return OrgResult.NotFound
        return OrgResult.Done(Unit)
    }

    /** `POST /api/v1/invite-links/{id}/restore`: the Undo of a revoke. */
    suspend fun restore(linkId: String, actor: Actor.Person): OrgResult<InviteLinkDetail> {
        val link = managed(linkId, actor.userId) ?: return OrgResult.NotFound
        return when (directory.restore(link.id, actor, organizationOf(link.scope))) {
            is InviteLinkDirectory.UpdateResult.Done -> detail(link.id, actor.userId)
            InviteLinkDirectory.UpdateResult.NotFound -> OrgResult.NotFound
            InviteLinkDirectory.UpdateResult.TooMany -> OrgResult.NotPossible(InviteLinkRefusals.TOO_MANY_LINKS)
        }
    }

    /** `POST /api/v1/invite-links/{id}/reset`: a new address; the old one stops working, the count stays. */
    suspend fun reset(linkId: String, actor: Actor.Person): OrgResult<InviteLinkAddress> {
        val link = managed(linkId, actor.userId) ?: return OrgResult.NotFound
        val token = directory.reset(link.id, actor, organizationOf(link.scope)) ?: return OrgResult.NotFound
        return OrgResult.Done(InviteLinkAddress(addressOf(token)))
    }

    /** `GET /api/v1/invite-links/{id}/address`: Copy (the sealed token, G-SH1). */
    suspend fun address(linkId: String, userId: UserId): OrgResult<InviteLinkAddress> {
        val link = managed(linkId, userId) ?: return OrgResult.NotFound
        val token = directory.addressToken(link.id) ?: return OrgResult.NotFound
        return OrgResult.Done(InviteLinkAddress(addressOf(token)))
    }

    /**
     * `DELETE /api/v1/invite-links/{id}/joined/{userId}` ("Who joined" → Remove; the use isn't given back): for an
     * organization link, removal from the organization (with its rules: the last Owner stays, Admins don't remove
     * Owners); for a workspace link, the direct role there and the groups this link added them to.
     */
    suspend fun removeJoined(linkId: String, actor: Actor.Person, target: UserId): OrgResult<InviteLinkDetail> {
        val link = managed(linkId, actor.userId) ?: return OrgResult.NotFound
        if (directory.usesOf(link.id).none { it.userId == target }) return OrgResult.NotFound
        when (val scope = link.scope) {
            is GroupScope.Org -> when (val removed = organizations.removeMember(scope.orgId, actor, target)) {
                is OrgResult.Done -> Unit
                OrgResult.NotFound -> Unit // no longer in the organization: nothing to remove
                else -> return removed.failure()
            }
            is GroupScope.Workspace -> {
                for (groupId in directory.groupsAddedBy(link.id, target)) {
                    if (accounts.groups.removeMember(groupId, target, "manual", actor, organizationOf(scope))) groups.groupsChanged(listOf(scope))
                }
                val actorKey = LocalPrincipals.userKey(actor.userId.value)
                val use = workspaces.registry.withWorkspace(scope.workspaceId) { open ->
                    if (target in open.service.accessSnapshot.tree.access.members) workspaces.applyAccessCommand(open, actorKey, AccessCommand.RemoveMember(target)) else AccessCommandResult.Applied
                }
                val result = (use as? WorkspaceUse.Done)?.value
                if (result is AccessCommandResult.Refused) return OrgResult.Refused(result.reason.name.replaceFirstChar { it.lowercase() })
            }
        }
        return detail(link.id, actor.userId)
    }

    // ---- Joining (`/join/{token}`) ----

    /** What the join page shows for a link that works: the scope, what one gets, who sent it. */
    class JoinView(
        val link: StoredInviteLink,
        val scopeName: String,
        val isOrganization: Boolean,
        val inviterName: String?,
        /** "You'll get": one line per thing ("Member of Ontic", "Engineering · Ontic group · 12 members", "Ontic Labs · Editor"). */
        val gets: List<JoinGet>,
    )

    /** The answer of [view]. */
    sealed interface ViewResult {
        /** An unknown token: the generic 404, so guessing reveals nothing. */
        data object Unknown : ViewResult

        /** Known, but revoked, expired or used up ("This invite link no longer works"). */
        data object NoLongerWorks : ViewResult

        data class Works(val view: JoinView) : ViewResult
    }

    /** What `/join/{token}` shows to [viewer] (null: signed out). A blocked viewer reads "no longer works" (GR13). */
    suspend fun view(token: String, viewer: UserId?): ViewResult {
        val link = directory.byToken(token) ?: return ViewResult.Unknown
        return viewOf(link, viewer)
    }

    /** [view] for a link already known (the pending join after sign-in). */
    suspend fun viewOf(link: StoredInviteLink, viewer: UserId?): ViewResult {
        if (link.statusAt(accounts.clock.now()) != InviteLinkStatuses.ACTIVE) return ViewResult.NoLongerWorks
        if (viewer != null && isBlocked(link.scope, viewer)) return ViewResult.NoLongerWorks
        if (!creatorMayStillInvite(link)) return ViewResult.NoLongerWorks
        val scopeName = scopeRefOf(link.scope).name
        val gets = ArrayList<JoinGet>()
        val roster = accounts.groups.ensureLoaded()
        val orgName = organizationOf(link.scope)?.let { accounts.organizations.current().nameOf(it) }
        when (link.scope) {
            is GroupScope.Org -> gets += JoinGet(JoinGet.ORGANIZATION, "Member of $scopeName", if (link.payload.orgRole == OrgRole.Admin.wireName) "Admin: manages $scopeName" else "Organization member")
            is GroupScope.Workspace -> link.payload.role?.let { gets += JoinGet(JoinGet.WORKSPACE, scopeName, roleLabel(it)) }
        }
        for (groupId in link.payload.groups) {
            val group = roster.group(GroupId(groupId)) ?: continue
            val kind = if (group.scope is GroupScope.Org) "${orgName ?: "Organization"} group" else "Group in $scopeName"
            gets += JoinGet(JoinGet.GROUP, group.record.name, "$kind · ${roster.membersOf(group.id).size} members")
        }
        for (part in link.payload.workspaces) {
            val name = accounts.workspaces.registered(part.workspaceId)?.name ?: continue
            gets += JoinGet(JoinGet.WORKSPACE, name, roleLabel(part.role))
        }
        if (link.scope is GroupScope.Workspace && link.payload.alsoJoinOrg && orgName != null) gets += JoinGet(JoinGet.ORGANIZATION, "Member of $orgName", "Organization member")
        // A Guest link: someone signing up gets a guest account (guest-accounts.md §1).
        if (viewer == null && link.payload.makesGuests && link.allowNewAccounts) {
            gets += JoinGet(JoinGet.ORGANIZATION, "A guest account, if you’re new", "No workspace of its own; it sees only what’s shared with it")
        }
        return ViewResult.Works(JoinView(link, scopeName, link.scope is GroupScope.Org, accounts.user(link.createdBy)?.displayName, gets))
    }

    /**
     * Security review L2: a link works only while its creator is active and still administers its scope (the
     * organization, or the workspace as Admin). Without this, an ex-admin's link kept creating server accounts.
     */
    private suspend fun creatorMayStillInvite(link: StoredInviteLink): Boolean {
        val creator = link.createdBy
        if (accounts.user(creator)?.status != UserStatus.Active) return false
        return when (val scope = link.scope) {
            is GroupScope.Org -> organizations.roleOf(scope.orgId, creator)?.administers == true
            is GroupScope.Workspace -> workspaceRoleOf(scope.workspaceId, creator) == WorkspaceRole.Admin
        }
    }

    private fun roleLabel(wire: String): String = when (wire) {
        WorkspaceRole.Admin.wireName -> "Admin"
        WorkspaceRole.Editor.wireName -> "Editor"
        else -> "Viewer"
    }

    /**
     * GR13: [userId] is blocked where [scope] adds people (the organization; the workspace or its organization): the
     * link reads "no longer works" for them and no use is spent.
     */
    internal suspend fun isBlocked(scope: GroupScope, userId: UserId): Boolean {
        val roster = accounts.groups.ensureLoaded()
        val orgId = organizationOf(scope)
        if (orgId != null && roster.isOrgBlocked(orgId, userId)) return true
        val workspaceId = (scope as? GroupScope.Workspace)?.workspaceId ?: return false
        val use = workspaces.registry.withWorkspace(workspaceId) { open -> userId in open.service.accessSnapshot.tree.access.blocked }
        return (use as? WorkspaceUse.Done)?.value ?: workspaces.isBlockedIn(workspaceId, userId)
    }

    /** The answer of [join]. */
    sealed interface JoinResult {
        data object Joined : JoinResult
        data object AlreadyJoined : JoinResult
        data object NoLongerWorks : JoinResult
    }

    /**
     * Uses [link] for [userId] (the join page's Join, or right after creating an account from it): the block check
     * first (nothing written, no use spent), then GR6's reservation with the `accounts.db` parts, then the workspace
     * parts while the creator may still give them, then `applied`. [useSpent]: the account was just created from the
     * link and its use counted in the same transaction ([io.hiki.server.accounts.Enrolment.signUpThroughInviteLink]).
     */
    suspend fun join(link: StoredInviteLink, userId: UserId, newAccount: Boolean, useSpent: Boolean = false): JoinResult {
        if (isBlocked(link.scope, userId)) return JoinResult.NoLongerWorks
        val plan = planFor(link, userId)
        val actor = Actor.Person(userId, null)
        return when (directory.reserveUse(link, userId, newAccount, plan.accountsParts, actor, countUse = !useSpent)) {
            InviteLinkDirectory.UseResult.AlreadyJoined -> JoinResult.AlreadyJoined
            InviteLinkDirectory.UseResult.NoLongerWorks -> JoinResult.NoLongerWorks
            InviteLinkDirectory.UseResult.Reserved -> {
                applyWorkspaceParts(link, userId, plan)
                JoinResult.Joined
            }
        }
    }

    /** What a use of [link] by [userId] gives now, by its creator's rights now ("only while the creator may still do it"). */
    private class Plan(
        val accountsParts: InviteAccountsParts,
        /** Workspace parts: workspace id → role (null: none; the groups still apply). */
        val workspaceRoles: Map<String, WorkspaceRole>,
        val creatorKey: String,
        val dropped: List<String>,
        val joinsOrganization: Boolean,
        /** Workspaces where the user also gets "May add agents" (M9.3; workspace links of shared workspaces). */
        val agentsIn: Set<String> = emptySet(),
    )

    private suspend fun planFor(link: StoredInviteLink, userId: UserId): Plan {
        val roster = accounts.groups.ensureLoaded()
        val creator = link.createdBy
        val creatorKey = LocalPrincipals.userKey(creator.value)
        val creatorActive = accounts.user(creator)?.status == UserStatus.Active
        val dropped = ArrayList<String>()
        fun liveGroups(scope: GroupScope): List<GroupId> = link.payload.groups.map(::GroupId).filter { id -> roster.group(id)?.let { it.scope == scope && it.record.sso == null } == true }
        when (val scope = link.scope) {
            is GroupScope.Org -> {
                val orgId = scope.orgId
                if (!creatorActive || organizations.roleOf(orgId, creator)?.administers != true || accounts.organizations.organization(orgId) == null) {
                    return Plan(InviteAccountsParts(orgId, null, emptyList(), emptyList()), emptyMap(), creatorKey, listOf("organization"), joinsOrganization = false)
                }
                val linkRole = OrgRole.ofWire(link.payload.orgRole) ?: OrgRole.Member
                val orgWorkspaces = accounts.workspaces.ofOrganization(orgId).map { it.id }.toSet()
                val roles = link.payload.workspaces.mapNotNull { part ->
                    val role = linkRole(part.role)
                    if (part.workspaceId in orgWorkspaces && role != null) part.workspaceId to role else null.also { dropped += "workspace" }
                }.toMap()
                return Plan(InviteAccountsParts(orgId, linkRole, liveGroups(scope), roles.keys.toList()), roles, creatorKey, dropped, joinsOrganization = true)
            }
            is GroupScope.Workspace -> {
                val workspaceId = scope.workspaceId
                val registered = accounts.workspaces.registered(workspaceId)
                if (!creatorActive || registered == null || workspaceRoleOf(workspaceId, creator) != WorkspaceRole.Admin) {
                    return Plan(InviteAccountsParts(registered?.organizationId, null, emptyList(), emptyList()), emptyMap(), creatorKey, listOf("workspace"), joinsOrganization = false)
                }
                val orgId = registered.organizationId
                var joinsOrganization = false
                var inOrganization = orgId == null || organizations.roleOf(orgId, userId)?.isMember == true
                if (orgId != null && !inOrganization && link.payload.alsoJoinOrg) {
                    if (organizations.roleOf(orgId, creator)?.administers == true) {
                        joinsOrganization = true
                        inOrganization = true
                    } else {
                        dropped += "organization"
                    }
                }
                val guestsAllowed = orgId == null || accounts.organizations.organization(orgId)?.settings?.allowGuests == true
                val groupIds = if (inOrganization || guestsAllowed) liveGroups(scope) else emptyList<GroupId>().also { if (link.payload.groups.isNotEmpty()) dropped += "groups" }
                // M9.2: a personal workspace gives no role (a link made before keeps its groups only).
                val personal = registered.ownerKind == "user"
                val role = linkRole(link.payload.role)?.takeIf { !personal }
                val agents = link.payload.mayAddAgents && !personal && (inOrganization || guestsAllowed)
                return Plan(
                    InviteAccountsParts(orgId, if (joinsOrganization) OrgRole.Member else null, groupIds, listOf(workspaceId)),
                    if (role != null) mapOf(workspaceId to role) else emptyMap(), creatorKey, dropped, joinsOrganization,
                    agentsIn = if (agents) setOf(workspaceId) else emptySet(),
                )
            }
        }
    }

    /** The workspace parts of a reserved use, then `applied` (or `partDropped`, audited). Idempotent: never lowers a role. */
    private suspend fun applyWorkspaceParts(link: StoredInviteLink, userId: UserId, plan: Plan) {
        val dropped = ArrayList(plan.dropped)
        val orgId = plan.accountsParts.orgId
        val inviter = Actor.Person(link.createdBy, null)
        if (orgId != null && plan.accountsParts.orgRole != null) workspaces.organizationChanged(orgId)
        if (plan.accountsParts.groups.isNotEmpty()) groups.groupsChanged(listOf(link.scope))
        for ((workspaceId, role) in plan.workspaceRoles) {
            val applied = workspaces.registry.withWorkspace(workspaceId) { open ->
                val access = open.service.accessSnapshot.tree.access
                val current = access.members[userId]
                if (current != null && current.ordinal <= role.ordinal) return@withWorkspace true // never lowers
                val principals = open.principals as? AccountPrincipals
                val workspaceOrg = principals?.organization
                if (workspaceOrg != null) {
                    val admitted = organizations.admitToWorkspace(
                        open, workspaceOrg, plan.creatorKey, inviter, userId, role,
                        preAuthorized = true, via = "inviteLink",
                    )
                    (admitted as? OrgResult.Done)?.value == AccessCommandResult.Applied
                } else {
                    val result = open.service.applyAccessCommand(plan.creatorKey, AccessCommand.SetMember(userId, role), preAuthorized = true)
                    if (result == AccessCommandResult.Applied) workspaces.reconcile(open)
                    result == AccessCommandResult.Applied
                }
            }
            if ((applied as? WorkspaceUse.Done)?.value != true) dropped += "workspace"
        }
        // M9.3: the link's "May add agents", after the role (idempotent: never taken away here).
        for (workspaceId in plan.agentsIn) {
            val applied = workspaces.registry.withWorkspace(workspaceId) { open ->
                val subject = io.hiki.core.access.Subject.User(userId)
                if (subject in open.service.accessSnapshot.tree.access.mayAddAgents) return@withWorkspace true
                val result = open.service.applyAccessCommand(plan.creatorKey, AccessCommand.SetMayAddAgents(subject, true), preAuthorized = true)
                if (result == AccessCommandResult.Applied) workspaces.reconcile(open)
                result == AccessCommandResult.Applied
            }
            if ((applied as? WorkspaceUse.Done)?.value != true) dropped += "agents"
        }
        for (part in dropped) {
            accounts.organizations.audit(orgId, inviter, "invite.partDropped", "user", userId.value, (link.scope as? GroupScope.Workspace)?.workspaceId, mapOf("part" to part, "link" to link.id))
        }
        directory.markApplied(link.id, userId, dropped)
    }

    /**
     * The startup check (GR6): uses left `reserved` by a crash between the `accounts.db` transaction and the workspace
     * writers get their workspace parts now (each part is idempotent), then become `applied`.
     */
    suspend fun reapplyReserved() {
        for (use in directory.reservedUses()) {
            val link = directory.link(use.linkId) ?: continue
            if (accounts.user(use.userId)?.status != UserStatus.Active) {
                directory.markApplied(link.id, use.userId, listOf("account"))
                continue
            }
            applyWorkspaceParts(link, use.userId, planFor(link, use.userId))
        }
    }

    companion object {
        /** The join page's path prefix: `/join/<token>`. */
        const val JOIN_PATH_PREFIX: String = "/join/"

        /** Groups one link may name (a page of switch rows). */
        const val MAX_GROUPS_PER_LINK: Int = 50

        /** Consent rows: the kind of a workspace's `user_seen` row. */
        internal const val SEEN_WORKSPACE: String = ConsentDirectory.KIND_WORKSPACE
    }
}

/** [this] failure as a result of another type (the caller passes a refusal on). */
@Suppress("UNCHECKED_CAST")
internal fun <Value> OrgResult<*>.failure(): OrgResult<Value> = this as OrgResult<Value>
