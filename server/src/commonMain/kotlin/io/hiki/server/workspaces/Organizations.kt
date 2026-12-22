package io.hiki.server.workspaces

import io.hiki.core.access.AccessCommand
import io.hiki.core.access.OrgAccess
import io.hiki.core.access.OrgId
import io.hiki.core.access.OrgPolicy
import io.hiki.core.access.OrgRole
import io.hiki.core.access.RoleChangeVerdict
import io.hiki.core.access.UserId
import io.hiki.core.access.WorkspaceRole
import io.hiki.core.accounts.OrgDetails
import io.hiki.core.accounts.OrgGuestSummary
import io.hiki.core.accounts.OrgGuestWorkspace
import io.hiki.core.accounts.OrgGuestsResponse
import io.hiki.core.accounts.OrgMemberSummary
import io.hiki.core.accounts.OrgMembersResponse
import io.hiki.core.accounts.OrgSettingsBody
import io.hiki.core.accounts.OrgWorkspaceSummary
import io.hiki.core.accounts.OrgWorkspacesResponse
import io.hiki.core.accounts.UpdateOrganizationRequest
import io.hiki.core.accounts.WorkspaceRelations
import io.hiki.core.sync.FeedScopeKind
import io.hiki.core.sync.ScopeLevel
import io.hiki.core.sync.wireName
import io.hiki.server.AccessCommandResult
import io.hiki.server.LocalPrincipals
import io.hiki.server.accounts.Accounts
import io.hiki.server.accounts.Actor
import io.hiki.server.accounts.Organization
import io.hiki.server.accounts.RegisteredWorkspace
import io.hiki.server.accounts.UserStatus

/** Longest organization name (A8). */
const val MAX_ORGANIZATION_NAME_LENGTH: Int = 100

/**
 * The answer of an organization action: [Done], or a refusal the JSON API and the admin pages explain. [NotFound] is
 * the answer for an organization or person the caller may not see (an outsider learns nothing, A35).
 */
sealed interface OrgResult<out Value> {
    data class Done<Value>(val value: Value) : OrgResult<Value>

    data object NotFound : OrgResult<Nothing>

    /** 403 `readOnly` + [reason] (`needsOrgAdmin`, `needsOrgOwner`, `notInOrganization` …). */
    data class Refused(val reason: String) : OrgResult<Nothing>

    /** 409 `notPossible` + [reason] (`lastOwner`, `invalidName` …). */
    data class NotPossible(val reason: String) : OrgResult<Nothing>

    /** 403 `reauthRequired`: a dangerous action without a password entry in the last 10 minutes (A31, A32). */
    data object ReauthRequired : OrgResult<Nothing>
}

/**
 * **Organization administration** (docs/accounts.md A8, A9, A30, A32; ui-admin.md "Organization scope"): the actions of
 * an organization's Owners and Admins and of server admins, shared by the JSON API (`/api/v1/orgs/…`) and the admin
 * frame's organization scope (`/admin/o/{id}/…`). Every check is here, so both deliveries refuse the same things:
 *
 * - who may do what: core `OrgPolicy` (Owners, Admins, the last Owner), and an outsider gets [OrgResult.NotFound];
 * - role changes re-evaluate every open workspace of the organization in order (A11 `OrgRolesChanged`,
 *   [Workspaces.organizationChanged]): an Admin demoted to Member loses the implicit Admin role at once, sockets
 *   re-check their pages, devices are nudged;
 * - removing a member or a guest removes everything they hold in the organization's workspaces (one
 *   `RemoveUserAccess` per workspace, A32);
 * - every change is audited with the organization's id (A34) by `OrgDirectory`.
 *
 * One server is one organization (accounts.md item 14): setup (or startup, on a server set up before) creates it, and
 * nothing creates or deletes organizations ([io.hiki.server.accounts.OrgDirectory.serverOrganization]).
 */
class Organizations(val workspaces: Workspaces, private val accounts: Accounts) {
    private val directory get() = accounts.organizations

    /**
     * [userId]'s role in live [orgId] as every organization-level route reads it, or null. A person blocked from the
     * organization (§7a GR13) reads as a non-member: its routes answer 404, its groups and directory are hidden.
     */
    suspend fun roleOf(orgId: OrgId, userId: UserId): OrgRole? {
        val role = directory.ensureLoaded().roleOf(orgId, userId) ?: return null
        return if (accounts.groups.ensureLoaded().isOrgBlocked(orgId, userId)) null else role
    }

    /** True if [userId]'s stored role in [orgId] makes them a member (Owner, Admin, Member), blocked or not. */
    fun storedRoleIsMember(orgId: OrgId, userId: UserId): Boolean = directory.current().roleOf(orgId, userId)?.isMember == true

    /** Live [orgId] if [userId] is one of its members (Owner, Admin or Member), else null. */
    private suspend fun visibleTo(orgId: OrgId, userId: UserId): Pair<Organization, OrgRole>? {
        val role = roleOf(orgId, userId)?.takeIf { it.isMember } ?: return null
        val organization = directory.organization(orgId) ?: return null
        return organization to role
    }

    /** Live [orgId] if [userId] is one of its Owners or Admins (or [asServerAdmin]), else null. */
    private suspend fun administered(orgId: OrgId, userId: UserId, asServerAdmin: Boolean = false): Pair<Organization, OrgRole?>? {
        val organization = directory.organization(orgId) ?: return null
        val role = roleOf(orgId, userId)
        if (!asServerAdmin && !OrgPolicy.canAdminister(role)) return null
        return organization to role
    }

    /** The organizations where the user administers (the admin frame's scope switcher, A32). */
    suspend fun administeredBy(userId: UserId): List<Pair<Organization, OrgRole>> =
        directory.ensureLoaded().organizationsOf(userId).filterValues { it.administers }.mapNotNull { (orgId, role) ->
            directory.organization(orgId)?.let { it to role }
        }.sortedBy { it.first.name.lowercase() }

    /** `GET /api/v1/orgs/{id}`: members of the organization only. */
    suspend fun details(orgId: OrgId, userId: UserId): OrgResult<OrgDetails> {
        val (organization, role) = visibleTo(orgId, userId) ?: return OrgResult.NotFound
        return OrgResult.Done(detailsOf(organization, role))
    }

    private suspend fun detailsOf(organization: Organization, role: OrgRole): OrgDetails = OrgDetails(
        organization.id.value, organization.name, role.wireName, organization.createdAt.toEpochMilliseconds(), organization.settings,
        serverAllowsPublicLinks = serverAllowsPublicLinks(),
    )

    /** Public links are a server-wide switch first (M8.5 stores it; on until then). */
    private fun serverAllowsPublicLinks(): Boolean = true

    /** `PATCH /api/v1/orgs/{id}`: Owners rename; Owners and Admins change the switches. */
    suspend fun update(orgId: OrgId, actor: Actor.Person, request: UpdateOrganizationRequest, ipCoarse: String? = null): OrgResult<OrgDetails> {
        val (organization, role) = administered(orgId, actor.userId) ?: return notFoundOrRefused(orgId, actor.userId)
        request.name?.let { name ->
            val trimmed = name.trim()
            if (!OrgPolicy.canManageOwners(role)) return OrgResult.Refused("needsOrgOwner")
            if (!validName(trimmed)) return OrgResult.NotPossible("invalidName")
            if (trimmed != organization.name) directory.rename(orgId, trimmed, actor, ipCoarse)
        }
        // guest-accounts.md Q2 (2026-11-30): the guests per member is one of the offered choices.
        if (request.guestsPerMember != null && request.guestsPerMember !in io.hiki.core.accounts.GuestLimits.GUESTS_PER_MEMBER_CHOICES) {
            return OrgResult.NotPossible("invalidLimit")
        }
        val settings = organization.settings.copy(
            allowGuests = request.allowGuests ?: organization.settings.allowGuests,
            allowPublicLinks = request.allowPublicLinks ?: organization.settings.allowPublicLinks,
            membersMayCreateWorkspaces = request.membersMayCreateWorkspaces ?: organization.settings.membersMayCreateWorkspaces,
            membersMayCreateGroups = request.membersMayCreateGroups ?: organization.settings.membersMayCreateGroups,
            allowPublishing = request.allowPublishing ?: organization.settings.allowPublishing,
            membersMayInviteGuests = request.membersMayInviteGuests ?: organization.settings.membersMayInviteGuests,
            guestsPerMember = request.guestsPerMember ?: organization.settings.guestsPerMember,
        )
        if (settings != organization.settings) directory.updateSettings(orgId, settings, actor, ipCoarse)
        val updated = directory.organization(orgId) ?: return OrgResult.NotFound
        // The switcher shows the new name; members' sockets refetch.
        for (workspace in accounts.workspaces.ofOrganization(orgId)) workspaces.onMetadataChanged(workspace.id)
        return OrgResult.Done(detailsOf(updated, role ?: OrgRole.Admin))
    }

    // ---- Members ----

    /** `GET /api/v1/orgs/{id}/members` (Owners and Admins; members get 403, outsiders 404). */
    suspend fun members(orgId: OrgId, userId: UserId, asServerAdmin: Boolean = false): OrgResult<OrgMembersResponse> {
        val (_, role) = administered(orgId, userId, asServerAdmin) ?: return notFoundOrRefused(orgId, userId)
        val counts = memberWorkspaceCounts(orgId)
        val members = directory.members(orgId).filter { it.role.isMember }
        return OrgResult.Done(
            OrgMembersResponse(
                members.map { OrgMemberSummary(it.user.id.value, it.user.username, it.user.displayName, it.role.wireName, counts[it.user.id] ?: 0) },
                canManageOwners = asServerAdmin || OrgPolicy.canManageOwners(role),
                ownerCount = members.count { it.role == OrgRole.Owner },
            ),
        )
    }

    private suspend fun memberWorkspaceCounts(orgId: OrgId): Map<UserId, Int> =
        accounts.workspaces.relationsInOrganization(orgId).filter { it.third == WorkspaceRelations.MEMBER }.groupingBy { it.first }.eachCount()

    /**
     * Adds the active user named [username] to [orgId] with [role] (`owner`, `admin`, `member`). Owners add anyone;
     * Admins add Admins and Members. Non-admins are refused before the lookup (no username probing).
     */
    suspend fun addMember(orgId: OrgId, actor: Actor.Person, username: String, role: OrgRole, asServerAdmin: Boolean = false, ipCoarse: String? = null): OrgResult<OrgMembersResponse> {
        if (role == OrgRole.Guest) return OrgResult.NotPossible("invalidRole")
        val (_, actorRole) = administered(orgId, actor.userId, asServerAdmin) ?: return notFoundOrRefused(orgId, actor.userId)
        if (!asServerAdmin && role == OrgRole.Owner && !OrgPolicy.canManageOwners(actorRole)) return OrgResult.Refused("needsOrgOwner")
        if (role == OrgRole.Owner && !recentlyAuthenticated(actor)) return OrgResult.ReauthRequired
        val user = accounts.userByUsername(username)?.takeIf { it.status == UserStatus.Active } ?: return OrgResult.NotFound
        if (accounts.groups.ensureLoaded().isOrgBlocked(orgId, user.id)) return OrgResult.Refused(io.hiki.core.accounts.GroupRefusals.BLOCKED)
        val current = roleOf(orgId, user.id)
        if (current != null && current != OrgRole.Guest) return changeRole(orgId, actor, user.id, role, asServerAdmin, ipCoarse)
        directory.setRole(orgId, user.id, role, actor, ipCoarse)
        workspaces.organizationChanged(orgId)
        return members(orgId, actor.userId, asServerAdmin)
    }

    /** Changes [target]'s role (core `OrgPolicy.canChangeRole`: Admins never touch Owners; the last Owner stays). */
    suspend fun changeRole(orgId: OrgId, actor: Actor.Person, target: UserId, role: OrgRole, asServerAdmin: Boolean = false, ipCoarse: String? = null): OrgResult<OrgMembersResponse> {
        if (role == OrgRole.Guest) return OrgResult.NotPossible("invalidRole")
        val (_, actorRole) = administered(orgId, actor.userId, asServerAdmin) ?: return notFoundOrRefused(orgId, actor.userId)
        val targetRole = roleOf(orgId, target)?.takeIf { it.isMember } ?: return OrgResult.NotFound
        if (role.administers && accounts.groups.ensureLoaded().isOrgBlocked(orgId, target)) return OrgResult.Refused(io.hiki.core.accounts.GroupRefusals.BLOCKED)
        // M9.7: "Confirm it's you" before making an Owner (ui-admin-merged.md "Common rules").
        if (role == OrgRole.Owner && targetRole != OrgRole.Owner && !recentlyAuthenticated(actor)) return OrgResult.ReauthRequired
        // M9.7: the last-Owner rule counts active Owners only (a disabled Owner manages nothing).
        val ownerCount = directory.activeOwnerCount(orgId)
        val verdict = if (asServerAdmin) {
            if (targetRole == OrgRole.Owner && role != OrgRole.Owner && ownerCount <= 1) RoleChangeVerdict.LastOwner else RoleChangeVerdict.Allowed
        } else {
            OrgPolicy.canChangeRole(actorRole, targetRole, role, ownerCount)
        }
        verdictRefusal(verdict)?.let { return it }
        if (targetRole != role) {
            directory.setRole(orgId, target, role, actor, ipCoarse)
            workspaces.organizationChanged(orgId)
        }
        return members(orgId, actor.userId, asServerAdmin)
    }

    /**
     * Removes [target] from [orgId] (mockup: "loses access to the organization's workspaces; their personal workspace
     * isn't affected"): their role goes, and in every workspace of the organization one `RemoveUserAccess` drops their
     * membership, page entries and type grants (A32).
     */
    suspend fun removeMember(orgId: OrgId, actor: Actor.Person, target: UserId, asServerAdmin: Boolean = false, ipCoarse: String? = null): OrgResult<OrgMembersResponse> {
        val (_, actorRole) = administered(orgId, actor.userId, asServerAdmin) ?: return notFoundOrRefused(orgId, actor.userId)
        val targetRole = roleOf(orgId, target)?.takeIf { it.isMember } ?: return OrgResult.NotFound
        val ownerCount = directory.activeOwnerCount(orgId)
        val verdict = if (asServerAdmin) {
            if (targetRole == OrgRole.Owner && ownerCount <= 1) RoleChangeVerdict.LastOwner else RoleChangeVerdict.Allowed
        } else {
            OrgPolicy.canChangeRole(actorRole, targetRole, null, ownerCount)
        }
        verdictRefusal(verdict)?.let { return it }
        directory.remove(orgId, target, actor, ipCoarse)
        accounts.groups.removeFromOrgGroups(orgId, target, actor)
        removeEverywhere(orgId, actor, target)
        workspaces.organizationChanged(orgId)
        return members(orgId, actor.userId, asServerAdmin)
    }

    // ---- Owners (M9.7, accounts.md item 19; ui-admin-merged.md §1, §2) ----

    /**
     * **Make someone an Owner**, by an Owner or by the admin account ([asServerAdmin]; it never reads content, and this
     * answers only the member list). [target] must be an active person's account; someone outside the organization (a
     * guest) joins it as an Owner. Needs a password entry in the last 10 minutes ([OrgResult.ReauthRequired]).
     */
    suspend fun makeOwner(orgId: OrgId, actor: Actor.Person, target: UserId, asServerAdmin: Boolean = false, ipCoarse: String? = null): OrgResult<OrgMembersResponse> {
        val (_, actorRole) = administered(orgId, actor.userId, asServerAdmin) ?: return notFoundOrRefused(orgId, actor.userId)
        if (!asServerAdmin && !OrgPolicy.canManageOwners(actorRole)) return OrgResult.Refused("needsOrgOwner")
        val user = accounts.user(target)?.takeIf { it.status == UserStatus.Active && !it.isAdminAccount } ?: return OrgResult.NotFound
        if (accounts.groups.ensureLoaded().isOrgBlocked(orgId, user.id)) return OrgResult.Refused(io.hiki.core.accounts.GroupRefusals.BLOCKED)
        val current = roleOf(orgId, user.id)
        if (current == OrgRole.Owner) return members(orgId, actor.userId, asServerAdmin)
        if (!recentlyAuthenticated(actor)) return OrgResult.ReauthRequired
        if (current != null && current.isMember) return changeRole(orgId, actor, user.id, OrgRole.Owner, asServerAdmin, ipCoarse)
        directory.setRole(orgId, user.id, OrgRole.Owner, actor, ipCoarse)
        workspaces.organizationChanged(orgId)
        return members(orgId, actor.userId, asServerAdmin)
    }

    /**
     * **Remove Owner**: [target] stays in the organization as [newRole] (an Admin by default). Refused
     * `notPossible` + `lastOwner` ("Make someone else Owner first") for the last active Owner.
     */
    suspend fun removeOwner(orgId: OrgId, actor: Actor.Person, target: UserId, newRole: OrgRole = OrgRole.Admin, asServerAdmin: Boolean = false, ipCoarse: String? = null): OrgResult<OrgMembersResponse> {
        if (newRole == OrgRole.Owner || newRole == OrgRole.Guest) return OrgResult.NotPossible("invalidRole")
        val (_, actorRole) = administered(orgId, actor.userId, asServerAdmin) ?: return notFoundOrRefused(orgId, actor.userId)
        if (!asServerAdmin && !OrgPolicy.canManageOwners(actorRole)) return OrgResult.Refused("needsOrgOwner")
        if (roleOf(orgId, target) != OrgRole.Owner) return OrgResult.NotFound
        return changeRole(orgId, actor, target, newRole, asServerAdmin, ipCoarse)
    }

    /**
     * True if [actor]'s session entered its password in the last 10 minutes (A31; M9.7 "Confirm it's you" before making
     * an Owner). An actor without a session (the server's own calls) is trusted.
     */
    private suspend fun recentlyAuthenticated(actor: Actor.Person): Boolean {
        val sessionId = actor.sessionId ?: return true
        return directory.sessionHasRecentAuth(sessionId)
    }

    private suspend fun removeEverywhere(orgId: OrgId, actor: Actor.Person, target: UserId) {
        for (workspace in accounts.workspaces.ofOrganization(orgId)) {
            workspaces.applyForOrganization(workspace.id, LocalPrincipals.userKey(actor.userId.value), AccessCommand.RemoveUserAccess(target))
        }
    }

    private fun verdictRefusal(verdict: RoleChangeVerdict): OrgResult<Nothing>? = when (verdict) {
        RoleChangeVerdict.Allowed -> null
        RoleChangeVerdict.NeedsOrgAdmin -> OrgResult.Refused("needsOrgAdmin")
        RoleChangeVerdict.NeedsOrgOwner -> OrgResult.Refused("needsOrgOwner")
        RoleChangeVerdict.LastOwner -> OrgResult.NotPossible("lastOwner")
    }

    // ---- Guests ----

    /** `GET /api/v1/orgs/{id}/guests`: every guest with what they reach per workspace (counts, A32). */
    suspend fun guests(orgId: OrgId, userId: UserId): OrgResult<OrgGuestsResponse> {
        val (organization, _) = administered(orgId, userId) ?: return notFoundOrRefused(orgId, userId)
        val roster = directory.ensureLoaded()
        val rows = accounts.workspaces.relationsInOrganization(orgId)
            .filter { (guestId, _, relation) -> relation == WorkspaceRelations.GUEST && roster.roleOf(orgId, guestId)?.isMember != true }
        val names = accounts.workspaces.ofOrganization(orgId).associate { it.id to it.name }
        val guests = rows.groupBy { it.first }.mapNotNull { (guestId, entries) ->
            val user = accounts.user(guestId)?.takeIf { it.status != UserStatus.Deleted } ?: return@mapNotNull null
            val perWorkspace = entries.mapNotNull { (_, workspaceId, _) ->
                val counts = registryCounts(workspaceId, guestId) ?: return@mapNotNull null
                OrgGuestWorkspace(workspaceId, names[workspaceId] ?: workspaceId, counts.first, counts.second)
            }
            guestSummaryOf(user, perWorkspace)
        }
        // guest-accounts.md §7: guest accounts are listed even with nothing shared yet (their menu offers Make member).
        val listed = guests.map { it.userId }.toSet()
        val guestAccounts = accounts.guests.ensureLoaded().filter { it.value !in listed && roster.roleOf(orgId, it)?.isMember != true }
            .mapNotNull { guestId -> accounts.user(guestId)?.takeIf { it.status != UserStatus.Deleted }?.let { guestSummaryOf(it, emptyList()) } }
        return OrgResult.Done(OrgGuestsResponse((guests + guestAccounts).sortedBy { it.name.lowercase() }, organization.settings.allowGuests))
    }

    private suspend fun guestSummaryOf(user: io.hiki.server.accounts.User, workspaces: List<OrgGuestWorkspace>): OrgGuestSummary = OrgGuestSummary(
        user.id.value, user.username, user.displayName, workspaces,
        accountType = user.accountType.wireName,
        removeAfter = user.removeAfter?.toEpochMilliseconds(),
        invitedBy = user.invitedBy?.let { accounts.user(it) }?.shownName,
        active = user.status == UserStatus.Active,
    )

    /**
     * **Make member** (guest-accounts.md §9; organization Owners and Admins; the admin account can't, roles are the
     * organization's): guest [target] joins [orgId] as a Member. A guest account becomes a member's account (remove-after
     * cleared, `account.madeMember`) and its personal workspace appears on its next workspace list; a former member just
     * gets the role back. 409 `alreadyMember` for an Owner, Admin or Member.
     */
    suspend fun makeMember(orgId: OrgId, actor: Actor.Person, target: UserId, ipCoarse: String? = null): OrgResult<OrgMembersResponse> {
        administered(orgId, actor.userId) ?: return notFoundOrRefused(orgId, actor.userId)
        val user = accounts.user(target)?.takeIf { it.status != UserStatus.Deleted && !it.isAdminAccount } ?: return OrgResult.NotFound
        if (roleOf(orgId, user.id)?.isMember == true) return OrgResult.NotPossible(io.hiki.core.accounts.GuestRefusals.ALREADY_MEMBER)
        if (accounts.groups.ensureLoaded().isOrgBlocked(orgId, user.id)) return OrgResult.Refused(io.hiki.core.accounts.GroupRefusals.BLOCKED)
        directory.setRole(orgId, user.id, OrgRole.Member, actor, ipCoarse)
        workspaces.organizationChanged(orgId)
        return members(orgId, actor.userId)
    }

    private suspend fun registryCounts(workspaceId: String, userId: UserId): Pair<Int, Int>? =
        when (val use = workspaces.registry.withWorkspace(workspaceId) { open ->
            val levels = open.service.visibilityOf(LocalPrincipals.userKey(userId.value)).levels.filterKeys { it.kind == FeedScopeKind.Page }
            levels.size to levels.values.count { it == ScopeLevel.Edit || it == ScopeLevel.Full }
        }) {
            is WorkspaceUse.Done -> use.value
            else -> null
        }

    /** Removes guest [target] from every workspace of [orgId] (all their grants; A32 "Remove"). */
    suspend fun removeGuest(orgId: OrgId, actor: Actor.Person, target: UserId, ipCoarse: String? = null): OrgResult<OrgGuestsResponse> {
        administered(orgId, actor.userId) ?: return notFoundOrRefused(orgId, actor.userId)
        if (roleOf(orgId, target)?.isMember == true) return OrgResult.NotFound
        val workspaceIds = accounts.workspaces.relationsInOrganization(orgId).filter { it.first == target && it.third == WorkspaceRelations.GUEST }.map { it.second }.distinct()
        if (workspaceIds.isEmpty()) return OrgResult.NotFound
        for (workspaceId in workspaceIds) {
            workspaces.applyForOrganization(workspaceId, LocalPrincipals.userKey(actor.userId.value), AccessCommand.RemoveUserAccess(target))
        }
        directory.audit(orgId, actor, "org.guestRemoved", "user", target.value, detail = mapOf("workspaces" to workspaceIds.size.toString()), ipCoarse = ipCoarse)
        workspaces.syncOrganizationGuests(orgId)
        return guests(orgId, actor.userId)
    }

    // ---- Workspace members from outside the organization (decided 2026-11-17) ----

    /**
     * Adds [target] to organization workspace [workspace] of [orgId] with [role] for [actor] (principal [actorKey]), the
     * members screen's "Add people" and an accepted invite's workspace part (the user's decisions of 2026-11-17):
     *
     * - an Owner, Admin or Member of the organization becomes a member as before;
     * - someone outside it becomes **the organization's guest** with [role] in this workspace (core `resolveMembership`
     *   counts a guest's stored row), refused `guestsNotAllowed` when the organization's "Allow guests" is off. Making
     *   them a member of the organization is its own step (People → Make member or Add people, 2026-12-01); the
     *   checkbox "Also add to <organization> as a member" is gone (one server is one organization, item 14).
     *
     * Audited `workspace.memberAdded` with the role, `as` (`member` or `guest`) and [via] (`api`,
     * `invite`); joining the organization is audited `org.memberAdded` by the directory. [preAuthorized]: the caller
     * already checked the actor's right (an invite); otherwise the writer authorizes the command (workspace Admins).
     */
    suspend fun admitToWorkspace(
        workspace: OpenWorkspace,
        orgId: OrgId,
        actorKey: String,
        actor: Actor,
        target: UserId,
        role: WorkspaceRole,
        preAuthorized: Boolean,
        via: String,
        ipCoarse: String? = null,
    ): OrgResult<AccessCommandResult> {
        val organization = directory.organization(orgId) ?: return OrgResult.NotFound
        val current = roleOf(orgId, target)
        val inOrganization = current?.isMember == true
        if (!inOrganization && !organization.settings.allowGuests) return OrgResult.Refused("guestsNotAllowed")
        // The guest row first, so the stored role counts from the command on (the reconcile keeps it: a stored row of
        // someone outside the organization is a guest relation).
        if (!inOrganization && current == null) directory.setRole(orgId, target, OrgRole.Guest, actor, ipCoarse)
        val command = AccessCommand.SetMember(target, role)
        val result = if (preAuthorized) {
            workspace.service.applyAccessCommand(actorKey, command, preAuthorized = true).also { if (it == AccessCommandResult.Applied) workspaces.reconcile(workspace) }
        } else {
            workspaces.applyAccessCommand(workspace, actorKey, command)
        }
        if (result != AccessCommandResult.Applied) {
            // Nothing changed in the workspace: a fresh guest row goes again.
            workspaces.syncOrganizationGuests(orgId)
            return OrgResult.Done(result)
        }
        // The roster may have changed under the open workspace (the guest row): re-evaluate it in order.
        workspace.service.refreshPrincipals()
        workspaces.reconcile(workspace)
        directory.audit(
            orgId, actor, "workspace.memberAdded", "user", target.value, workspace.id,
            mapOf(
                "role" to role.wireName,
                "as" to if (inOrganization) "member" else "guest",
                "via" to via,
            ),
            ipCoarse,
        )
        return OrgResult.Done(result)
    }

    // ---- Workspaces ----

    /** `GET /api/v1/orgs/{id}/workspaces` (Owners and Admins): every live workspace with its numbers. */
    suspend fun workspaceList(orgId: OrgId, userId: UserId, asServerAdmin: Boolean = false): OrgResult<OrgWorkspacesResponse> {
        administered(orgId, userId, asServerAdmin) ?: return notFoundOrRefused(orgId, userId)
        val counts = workspaces.organizationWorkspaceCounts(orgId)
        return OrgResult.Done(
            OrgWorkspacesResponse(
                accounts.workspaces.ofOrganization(orgId).map { registered -> summaryOf(registered, counts[registered.id]) },
            ),
        )
    }

    /** The workspaces of [orgId] in the trash (admin pages). */
    suspend fun trashed(orgId: OrgId, userId: UserId): List<RegisteredWorkspace> {
        administered(orgId, userId) ?: return emptyList()
        return accounts.workspaces.trashedOfOrganization(orgId)
    }

    private fun summaryOf(registered: RegisteredWorkspace, counts: Pair<Int, Int>?): OrgWorkspaceSummary = OrgWorkspaceSummary(
        registered.id, registered.name, (registered.orgAccess ?: OrgAccess.DEFAULT).wireName, registered.joinRole.wireName,
        members = counts?.first ?: 0, guests = counts?.second ?: 0,
    )

    /**
     * Sets [workspaceId]'s `orgAccess` and join role (A9; Owners and Admins of its organization, who are its Admins).
     * Members' switchers and directories change at once (the metadata notice).
     */
    suspend fun setWorkspaceAccess(
        workspaceId: String,
        actor: Actor.Person,
        access: OrgAccess,
        joinRole: WorkspaceRole?,
        ipCoarse: String? = null,
        /** True when the caller already checked that the actor is the workspace's Admin (the workspace route). */
        workspaceAdmin: Boolean = false,
    ): OrgResult<OrgWorkspaceSummary> {
        val registered = accounts.workspaces.registered(workspaceId) ?: return OrgResult.NotFound
        val orgId = registered.organizationId ?: return OrgResult.NotFound
        if (!workspaceAdmin) administered(orgId, actor.userId) ?: return notFoundOrRefused(orgId, actor.userId)
        val role = joinRole ?: registered.joinRole
        if (role == WorkspaceRole.Admin || role == WorkspaceRole.Commenter) return OrgResult.NotPossible("invalidRole")
        accounts.workspaces.setOrgAccess(workspaceId, access, role)
        directory.audit(orgId, actor, "workspace.accessChanged", "workspace", workspaceId, workspaceId, mapOf("orgAccess" to access.wireName, "joinRole" to role.wireName), ipCoarse)
        workspaces.onMetadataChanged(workspaceId)
        val updated = accounts.workspaces.registered(workspaceId) ?: return OrgResult.NotFound
        return OrgResult.Done(summaryOf(updated, workspaces.organizationWorkspaceCounts(orgId)[workspaceId]))
    }

    /** Renames organization workspace [workspaceId] (its organization's admins). */
    suspend fun renameWorkspace(workspaceId: String, actor: Actor.Person, name: String): OrgResult<Unit> {
        val registered = accounts.workspaces.registered(workspaceId) ?: return OrgResult.NotFound
        val orgId = registered.organizationId ?: return OrgResult.NotFound
        administered(orgId, actor.userId) ?: return notFoundOrRefused(orgId, actor.userId)
        val trimmed = name.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_WORKSPACE_NAME_LENGTH || trimmed.any { it.isISOControl() }) return OrgResult.NotPossible("invalidName")
        workspaces.rename(workspaceId, trimmed)
        return OrgResult.Done(Unit)
    }

    /**
     * Moves organization workspace [workspaceId] to the trash (A9 soft delete; ui-admin.md: re-authentication first):
     * from then on it answers 404 to everyone, and its sockets get the metadata notice (their refetch is 404: lost).
     */
    suspend fun trashWorkspace(workspaceId: String, actor: Actor.Person, recentAuth: Boolean, ipCoarse: String? = null): OrgResult<Unit> {
        val registered = accounts.workspaces.registered(workspaceId) ?: return OrgResult.NotFound
        val orgId = registered.organizationId ?: return OrgResult.NotFound
        administered(orgId, actor.userId) ?: return notFoundOrRefused(orgId, actor.userId)
        if (!recentAuth) return OrgResult.ReauthRequired
        accounts.workspaces.moveToTrash(workspaceId)
        directory.audit(orgId, actor, "workspace.trashed", "workspace", workspaceId, workspaceId, ipCoarse = ipCoarse)
        workspaces.onMetadataChanged(workspaceId)
        workspaces.syncOrganizationGuests(orgId)
        return OrgResult.Done(Unit)
    }

    /** Restores organization workspace [workspaceId] from the trash (its organization's admins). */
    suspend fun restoreWorkspace(workspaceId: String, actor: Actor.Person, ipCoarse: String? = null): OrgResult<Unit> {
        val registered = accounts.workspaces.trashed(workspaceId) ?: return OrgResult.NotFound
        val orgId = registered.organizationId ?: return OrgResult.NotFound
        administered(orgId, actor.userId) ?: return notFoundOrRefused(orgId, actor.userId)
        accounts.workspaces.restoreFromTrash(workspaceId)
        directory.audit(orgId, actor, "workspace.restored", "workspace", workspaceId, workspaceId, ipCoarse = ipCoarse)
        workspaces.registry.withWorkspace(workspaceId) { workspaces.reconcile(it) }
        workspaces.syncOrganizationGuests(orgId)
        return OrgResult.Done(Unit)
    }

    /**
     * An accepted invite's organization and workspace part (A5 + M8.6, `InvitePayload`): the new user joins the
     * organization with its role (never Owner: an invite can't make owners) and the workspace as a member with its role.
     * The organization part comes first; in an organization workspace someone the invite didn't add to the organization
     * joins as its **guest** (2026-11-17, [admitToWorkspace]; the invite's "also add to the organization" choice is its
     * organization part). Each is applied only if the inviter may still do it now (an Owner or Admin of the
     * organization; an Admin of the workspace; a server admin) and the organization allows guests; anything else is
     * dropped silently and audited as `invite.partDropped`.
     */
    suspend fun applyInvite(user: UserId, payload: io.hiki.server.accounts.InvitePayload, invitedBy: UserId?) {
        val inviter = invitedBy?.let { Actor.Person(it, null) } ?: Actor.System
        val orgId = payload.orgId?.let(::OrgId)
        if (orgId != null) {
            val role = OrgRole.ofWire(payload.orgRole)?.takeIf { it == OrgRole.Admin || it == OrgRole.Member } ?: OrgRole.Member
            val inviterRole = invitedBy?.let { roleOf(orgId, it) }
            val inviterIsServerAdmin = invitedBy?.let { accounts.user(it)?.serverRole == io.hiki.server.accounts.ServerRole.Admin } == true
            if (directory.organization(orgId) != null && (OrgPolicy.canAdminister(inviterRole) || inviterIsServerAdmin)) {
                directory.setRole(orgId, user, role, inviter)
                workspaces.organizationChanged(orgId)
            } else {
                directory.audit(orgId, inviter, "invite.partDropped", "user", user.value, detail = mapOf("part" to "organization"))
            }
        }
        val workspaceId = payload.workspaceId ?: return
        val role = io.hiki.core.sync.workspaceRoleOfWire(payload.workspaceRole)?.takeIf { it != WorkspaceRole.Commenter } ?: WorkspaceRole.Editor
        val registered = accounts.workspaces.registered(workspaceId) ?: return
        val inviterKey = invitedBy?.let { LocalPrincipals.userKey(it.value) }
        val applied = workspaces.registry.withWorkspace(workspaceId) { open ->
            // The inviter's own right now, or a server admin's invite (the panel's invite dialog names any workspace).
            val inviterIsAdmin = inviterKey != null && open.service.visibilityOf(inviterKey).role == WorkspaceRole.Admin
            val inviterIsServerAdmin = invitedBy?.let { accounts.user(it)?.serverRole == io.hiki.server.accounts.ServerRole.Admin } == true
            if (!inviterIsAdmin && !inviterIsServerAdmin) return@withWorkspace false
            val actorKey = inviterKey ?: io.hiki.server.LOCAL_OWNER_PRINCIPAL
            val workspaceOrg = registered.organizationId
            if (workspaceOrg != null) {
                // The organization part above already ran: whoever isn't in the organization now joins as its guest.
                val admitted = admitToWorkspace(
                    open, workspaceOrg, actorKey, inviter, user, role,
                    preAuthorized = true, via = "invite",
                )
                return@withWorkspace (admitted as? OrgResult.Done)?.value == AccessCommandResult.Applied
            }
            open.service.applyAccessCommand(actorKey, AccessCommand.SetMember(user, role), preAuthorized = true)
            workspaces.reconcile(open)
            true
        }

        if ((applied as? WorkspaceUse.Done)?.value != true) {
            directory.audit(registered.organizationId, inviter, "invite.partDropped", "user", user.value, workspaceId, mapOf("part" to "workspace"))
        }
    }

    /** A member who doesn't administer gets "needs admin"; anyone else not found (an outsider learns nothing). */
    private suspend fun notFoundOrRefused(orgId: OrgId, userId: UserId): OrgResult<Nothing> =
        if (visibleTo(orgId, userId) != null) OrgResult.Refused("needsOrgAdmin") else OrgResult.NotFound

    private fun validName(name: String): Boolean = name.isNotEmpty() && name.length <= MAX_ORGANIZATION_NAME_LENGTH && name.none { it.isISOControl() }
}
