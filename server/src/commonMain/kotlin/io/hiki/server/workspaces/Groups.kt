package io.hiki.server.workspaces

import io.hiki.core.access.AccessCommand
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.BlockPolicy
import io.hiki.core.access.BlockVerdict
import io.hiki.core.access.BlockedBy
import io.hiki.core.access.GroupId
import io.hiki.core.access.GroupPolicy
import io.hiki.core.access.GroupScope
import io.hiki.core.access.MembershipSource
import io.hiki.core.access.OrgId
import io.hiki.core.access.OrgRole
import io.hiki.core.access.SchemaLevel
import io.hiki.core.access.Subject
import io.hiki.core.access.UserId
import io.hiki.core.access.WorkspaceOwner
import io.hiki.core.access.WorkspaceRole
import io.hiki.core.accounts.BlockedSummary
import io.hiki.core.accounts.BlocksResponse
import io.hiki.core.accounts.GroupDetail
import io.hiki.core.accounts.GroupManagerSummary
import io.hiki.core.accounts.GroupMemberSources
import io.hiki.core.accounts.GroupMemberSummary
import io.hiki.core.accounts.GroupReach
import io.hiki.core.accounts.GroupRef
import io.hiki.core.accounts.GroupRefusals
import io.hiki.core.accounts.GroupScopeRef
import io.hiki.core.accounts.GroupSummary
import io.hiki.core.accounts.GroupWithRole
import io.hiki.core.accounts.OrgGroupsResponse
import io.hiki.core.accounts.ReachEntry
import io.hiki.core.accounts.SsoRef
import io.hiki.core.accounts.WorkspaceGroupsResponse
import io.hiki.core.model.PageId
import io.hiki.core.model.TypeId
import io.hiki.core.sync.FeedScope
import io.hiki.core.sync.wireName
import io.hiki.server.AccessCommandResult
import io.hiki.server.AccountPrincipals
import io.hiki.server.LocalPrincipals
import io.hiki.server.accounts.Accounts
import io.hiki.server.accounts.Actor
import io.hiki.server.accounts.GroupActor
import io.hiki.server.accounts.GroupDirectory
import io.hiki.server.accounts.GroupService
import io.hiki.server.accounts.StoredGroup
import io.hiki.server.accounts.UserStatus

/**
 * **Groups and blocks** (docs/accounts.md §7a GR1–GR13): every group action and check, shared by the JSON API
 * ([groupRoutes]) and the admin frame's organization scope. Membership lives in `accounts.db` ([GroupDirectory]); what a
 * group reaches lives in each workspace file (its entries, type grants and `access_group_members` role, written by the
 * writer). Every membership change commits in `accounts.db`, reloads the in-memory roster, and only then re-evaluates
 * every workspace where the group is usable ([groupsChanged], GR2 `GroupsChanged`): a fresh access snapshot between
 * operations, nudges, `lost` for pages and workspaces, `workspace_index` rebuilt.
 *
 * Disclosure (GR7): a group a caller may not see answers [OrgResult.NotFound], exactly like one that doesn't exist;
 * member lists are null for callers who may not see them; "where this group has access" is bounded by the caller's own
 * view, with one boolean for the rest.
 */
class Groups(val workspaces: Workspaces, private val accounts: Accounts, private val organizations: Organizations) {
    private val directory: GroupDirectory get() = accounts.groups

    // ---- Who the caller is for a group ----

    /** What the caller is for one group (GR7). */
    private data class Standing(
        val group: StoredGroup,
        val orgId: OrgId?,
        val orgRole: OrgRole?,
        val isManager: Boolean,
        val isScopeAdmin: Boolean,
        val workspaceMember: Boolean,
    ) {
        val canSee: Boolean get() = GroupPolicy.canSeeMembers(group.scope, orgRole, workspaceMember, isManager, isScopeAdmin)
        val canManage: Boolean get() = GroupPolicy.canManage(isManager, isScopeAdmin)
        val canEditMembers: Boolean get() = GroupPolicy.canEditMembers(group.record, isManager, isScopeAdmin)
    }

    /** The organization a group belongs to: its own, or its workspace's owner organization. */
    private suspend fun organizationOf(scope: GroupScope): OrgId? = when (scope) {
        is GroupScope.Org -> scope.orgId
        is GroupScope.Workspace -> accounts.workspaces.registered(scope.workspaceId)?.organizationId
    }

    /** [userId]'s role in [workspaceId] now (null: not a member, blocked, or the workspace is gone). */
    private suspend fun workspaceRoleOf(workspaceId: String, userId: UserId): WorkspaceRole? {
        val use = workspaces.registry.withWorkspace(workspaceId) { open -> open.service.visibilityOf(LocalPrincipals.userKey(userId.value)).role }
        return (use as? WorkspaceUse.Done)?.value
    }

    private suspend fun standingOf(groupId: GroupId, userId: UserId): Standing? {
        val group = directory.ensureLoaded().group(groupId) ?: return null
        val orgId = organizationOf(group.scope)
        val orgRole = orgId?.let { organizations.roleOf(it, userId) }
        val roster = directory.current()
        val listedManager = roster.isManager(groupId, userId)
        val orgBlocked = orgId != null && roster.isOrgBlocked(orgId, userId)
        // A manager's rights hold only while they still stand where the group lives (security review 2026-11-28 A2: a
        // manager removed from the organization or the workspace, or blocked, kept editing the group's members).
        val standing = when (val scope = group.scope) {
            is GroupScope.Org -> {
                val isManager = listedManager && orgRole?.isMember == true && !orgBlocked
                Standing(group, orgId, orgRole, isManager, orgRole?.administers == true, workspaceMember = false)
            }
            is GroupScope.Workspace -> {
                val role = workspaceRoleOf(scope.workspaceId, userId)
                // An organization's guest with a role here sees no list of its people (as the members list, 2026-11-17).
                val orgGuest = orgId != null && orgRole?.isMember != true
                val isManager = listedManager && role != null && !orgBlocked
                Standing(group, orgId, orgRole, isManager, role == WorkspaceRole.Admin, workspaceMember = role != null && !orgGuest)
            }
        }
        return standing.takeIf { it.canSee }
    }

    // ---- Summaries ----

    private suspend fun scopeRefOf(scope: GroupScope): GroupScopeRef = when (scope) {
        is GroupScope.Org -> GroupScopeRef(scope.kindName, scope.scopeId, accounts.organizations.current().nameOf(scope.orgId) ?: "Organization")
        is GroupScope.Workspace -> GroupScopeRef(scope.kindName, scope.scopeId, accounts.workspaces.registered(scope.workspaceId)?.name ?: "Workspace")
    }

    internal suspend fun refOf(group: StoredGroup): GroupRef = GroupRef(group.id.value, group.record.name, scopeRefOf(group.scope))

    internal suspend fun summaryOf(group: StoredGroup, managedByMe: Boolean): GroupSummary = GroupSummary(
        id = group.id.value,
        name = group.record.name,
        scope = scopeRefOf(group.scope),
        description = group.record.description,
        memberCount = directory.current().membersOf(group.id).size,
        managedByMe = managedByMe,
        sso = group.record.sso?.let { SsoRef(it.providerId, it.via, it.syncedAt, providerName = accounts.groupService.providerName(it.providerId)) },
    )

    // ---- GroupsChanged ----

    /**
     * The workspaces where a group of [scope] is usable or reaches anyone: an organization group in the organization's
     * workspaces and (M9.2, accounts.md 16) in the personal workspaces that name one of its groups.
     */
    private suspend fun workspacesOf(scope: GroupScope): List<String> = when (scope) {
        is GroupScope.Org -> (accounts.workspaces.ofOrganization(scope.orgId).map { it.id } + workspaces.personalWorkspacesNamingGroupsOf(scope.orgId)).distinct()
        is GroupScope.Workspace -> listOfNotNull(scope.workspaceId.takeIf { accounts.workspaces.registered(it) != null })
    }

    /**
     * GR2 `GroupsChanged`: the roster is current (the directory reloaded it before returning); every workspace where a
     * group of [scopes] is usable re-evaluates its principals in order and rebuilds its `workspace_index` rows.
     */
    internal suspend fun groupsChanged(scopes: Collection<GroupScope>) {
        directory.ensureLoaded()
        val ids = LinkedHashSet<String>()
        for (scope in scopes) ids += workspacesOf(scope)
        workspaces.principalsChanged(ids)
    }

    // ---- Lists and creation ----

    /** `GET /api/v1/orgs/{id}/groups`: the organization's members only (blocked people read as outsiders). */
    suspend fun orgGroups(orgId: OrgId, userId: UserId): OrgResult<OrgGroupsResponse> {
        val role = organizations.roleOf(orgId, userId)?.takeIf { it.isMember } ?: return OrgResult.NotFound
        val organization = accounts.organizations.organization(orgId) ?: return OrgResult.NotFound
        val roster = directory.ensureLoaded()
        val groups = roster.groupsIn(GroupScope.Org(orgId)).map { summaryOf(it, role.administers || roster.isManager(it.id, userId)) }
        val membersMay = organization.settings.membersMayCreateGroups
        return OrgResult.Done(OrgGroupsResponse(groups, GroupPolicy.canCreate(GroupScope.Org(orgId), role, membersMay, workspaceAdmin = false), membersMay))
    }

    /** `POST /api/v1/orgs/{id}/groups`. */
    suspend fun createOrgGroup(orgId: OrgId, actor: Actor.Person, name: String, description: String?): OrgResult<GroupSummary> {
        val role = organizations.roleOf(orgId, actor.userId)?.takeIf { it.isMember } ?: return OrgResult.NotFound
        val organization = accounts.organizations.organization(orgId) ?: return OrgResult.NotFound
        if (!GroupPolicy.canCreate(GroupScope.Org(orgId), role, organization.settings.membersMayCreateGroups, workspaceAdmin = false)) {
            return OrgResult.Refused("needsOrgAdmin")
        }
        return created(directory.create(GroupScope.Org(orgId), name, description, actor, orgId), actor, adminCreator = role.administers)
    }

    private suspend fun created(result: GroupDirectory.NameResult, actor: Actor.Person, adminCreator: Boolean): OrgResult<GroupSummary> = when (result) {
        is GroupDirectory.NameResult.Done -> {
            // A Member who creates an organization group manages it (they may not administer the organization).
            if (!adminCreator) directory.setManager(result.group.id, actor.userId, true, actor, organizationOf(result.group.scope))
            OrgResult.Done(summaryOf(directory.current().group(result.group.id) ?: result.group, managedByMe = true))
        }
        GroupDirectory.NameResult.Taken -> OrgResult.NotPossible(GroupRefusals.GROUP_NAME_TAKEN)
        GroupDirectory.NameResult.Invalid -> OrgResult.NotPossible("invalidName")
        GroupDirectory.NameResult.TooMany -> OrgResult.NotPossible(GroupRefusals.TOO_MANY_GROUPS)
    }

    /**
     * `GET /api/v1/w/{id}/groups` (members; guests 404): the workspace's own groups, the organization's groups with
     * access here (a role, or entries and grants), and, for organization members, every organization group usable here.
     */
    suspend fun workspaceGroups(open: OpenWorkspace, principalKey: String): OrgResult<WorkspaceGroupsResponse> {
        val userId = Workspaces.userIdOf(principalKey) ?: return OrgResult.NotFound
        val role = open.service.visibilityOf(principalKey).role ?: return OrgResult.NotFound
        val principals = open.principals as? AccountPrincipals ?: return OrgResult.NotFound
        // M9.2: a personal workspace uses the server's groups for page entries while personal sharing applies.
        val personalOrg = principals.personalOrgGroups
        val orgId = principals.organization ?: personalOrg
        val orgRole = (if (personalOrg != null) organizations.roleOf(personalOrg, userId) else principals.orgRoleOf(userId))
            ?.takeIf { !directory.current().isOrgBlocked(orgId ?: OrgId(""), userId) }
        if (principals.organization != null && orgRole?.isMember != true) return OrgResult.NotFound // an organization's guest
        val roster = directory.ensureLoaded()
        val access = open.service.accessSnapshot.tree.access
        val pageCounts = HashMap<GroupId, Int>()
        for (entries in access.entries.values) for (subject in entries.keys) if (subject is Subject.Group) pageCounts[subject.groupId] = (pageCounts[subject.groupId] ?: 0) + 1
        val isAdmin = role == WorkspaceRole.Admin
        fun withRole(group: StoredGroup, summary: GroupSummary) =
            GroupWithRole(summary, access.groupRoles[group.id]?.wireName?.takeIf { !principals.isPersonal }, pageCounts[group.id] ?: 0, Subject.Group(group.id) in access.mayAddAgents)
        val own = roster.groupsIn(GroupScope.Workspace(open.id)).map { withRole(it, summaryOf(it, isAdmin || roster.isManager(it.id, userId))) }
        val organizationGroups = orgId?.let { roster.groupsIn(GroupScope.Org(it)) }.orEmpty()
        val withAccess = organizationGroups.filter { it.id in access.groupRoles || (pageCounts[it.id] ?: 0) > 0 || access.typeGrants.values.any { grants -> Subject.Group(it.id) in grants } }
            .map { withRole(it, summaryOf(it, orgRole?.administers == true || roster.isManager(it.id, userId))) }
        val usable = organizationGroups.map { summaryOf(it, orgRole?.administers == true || roster.isManager(it.id, userId)) }
        val membersMay = orgId?.let { accounts.organizations.organization(it)?.settings?.membersMayCreateGroups } ?: false
        return OrgResult.Done(
            WorkspaceGroupsResponse(
                own = own,
                organization = withAccess,
                canCreate = isAdmin,
                canCreateOrgGroups = principals.organization != null && orgId != null && GroupPolicy.canCreate(GroupScope.Org(orgId), orgRole, membersMay, workspaceAdmin = false),
                usable = usable,
            ),
        )
    }

    /** `POST /api/v1/w/{id}/groups`: workspace Admins. */
    suspend fun createWorkspaceGroup(open: OpenWorkspace, principalKey: String, actor: Actor.Person, name: String, description: String?): OrgResult<GroupSummary> {
        when (open.service.visibilityOf(principalKey).role) {
            null -> return OrgResult.NotFound
            WorkspaceRole.Admin -> Unit
            else -> return OrgResult.Refused("needsWorkspaceAdmin")
        }
        val orgId = (open.principals as? AccountPrincipals)?.organization
        return created(directory.create(GroupScope.Workspace(open.id), name, description, actor, orgId), actor, adminCreator = true)
    }

    // ---- One group ----

    /** `GET /api/v1/groups/{id}`: the scope's members (GR7); 404 for anyone else. */
    suspend fun detail(groupId: GroupId, userId: UserId): OrgResult<GroupDetail> {
        val standing = standingOf(groupId, userId) ?: return OrgResult.NotFound
        return OrgResult.Done(detailOf(standing, userId))
    }

    private suspend fun detailOf(standing: Standing, userId: UserId): GroupDetail {
        val group = standing.group
        val roster = directory.current()
        val blockedHere: (UserId) -> Boolean = { member ->
            standing.orgId != null && roster.isOrgBlocked(standing.orgId, member)
        }
        val members = directory.memberRows(group.id).mapNotNull { row ->
            val user = accounts.user(row.userId)?.takeIf { it.status == UserStatus.Active } ?: return@mapNotNull null
            val isGuestHere = group.scope is GroupScope.Workspace && standing.orgId != null && organizations.roleOf(standing.orgId, row.userId)?.isMember != true
            GroupMemberSummary(
                user.id.value, user.username, user.displayName, row.source, row.addedAt.toEpochMilliseconds(),
                isGuestHere = isGuestHere,
                blocked = standing.isScopeAdmin && blockedHere(row.userId),
            )
        }.sortedBy { it.name.lowercase() }
        val managers = roster.managersOf(group.id).mapNotNull { managerId ->
            accounts.user(managerId)?.takeIf { it.status == UserStatus.Active }?.let { GroupManagerSummary(it.id.value, it.username, it.displayName) }
        }.sortedBy { it.name.lowercase() }
        val workspaceOwner = (group.scope as? GroupScope.Workspace)?.let { scope -> accounts.workspaces.registered(scope.workspaceId) }?.let { registered ->
            registered.organizationId?.let { WorkspaceOwner.Organization(it) } ?: WorkspaceOwner.Person(UserId(registered.ownerId))
        }
        return GroupDetail(
            summary = summaryOf(group, standing.canManage),
            members = members,
            managers = managers,
            canManage = standing.canManage,
            canEditMembers = standing.canEditMembers,
            canDelete = GroupPolicy.canDelete(standing.isScopeAdmin),
            canPromote = GroupPolicy.canPromote(group.record, workspaceOwner, standing.orgRole),
            promotedFrom = group.record.promotedFrom,
            createdBy = group.createdBy?.value,
            createdByName = group.createdBy?.let { accounts.user(it)?.takeIf { user -> user.status != UserStatus.Deleted }?.displayName },
            createdAt = group.createdAt.toEpochMilliseconds(),
        )
    }

    /** `PATCH /api/v1/groups/{id}`: managers and the scope's admins; SSO groups' names are the provider's. */
    suspend fun update(groupId: GroupId, actor: Actor.Person, name: String?, description: String?, clearDescription: Boolean): OrgResult<GroupDetail> {
        val standing = standingOf(groupId, actor.userId) ?: return OrgResult.NotFound
        if (!standing.canManage) return OrgResult.Refused(GroupRefusals.NEEDS_GROUP_MANAGER)
        if (name != null && standing.group.record.sso != null) return OrgResult.Refused(GroupRefusals.SSO_MANAGED)
        when (directory.update(groupId, name, description, clearDescription, actor, standing.orgId)) {
            is GroupDirectory.NameResult.Done -> Unit
            GroupDirectory.NameResult.Taken -> return OrgResult.NotPossible(GroupRefusals.GROUP_NAME_TAKEN)
            else -> return OrgResult.NotPossible("invalidName")
        }
        return detail(groupId, actor.userId)
    }

    /**
     * `DELETE /api/v1/groups/{id}` (the scope's admins, GR-5): first one `RemoveGroupAccess` per workspace where the
     * group is usable (its entries, type grants and role go, so nothing is left behind), then the group itself.
     */
    suspend fun delete(groupId: GroupId, actor: Actor.Person): OrgResult<Unit> {
        val standing = standingOf(groupId, actor.userId) ?: return OrgResult.NotFound
        if (!GroupPolicy.canDelete(standing.isScopeAdmin)) return OrgResult.Refused("needsAdmin")
        val scope = standing.group.scope
        val removed = LinkedHashMap<String, Int>()
        val actorKey = LocalPrincipals.userKey(actor.userId.value)
        for (workspaceId in workspacesOf(scope)) {
            workspaces.registry.withWorkspace(workspaceId) { open ->
                val access = open.service.accessSnapshot.tree.access
                val subject = Subject.Group(groupId)
                val count = access.entries.values.count { subject in it } + access.typeGrants.values.count { subject in it } + (if (groupId in access.groupRoles) 1 else 0)
                if (count > 0) {
                    open.service.applyAccessCommand(actorKey, AccessCommand.RemoveGroupAccess(groupId), preAuthorized = true)
                    removed[workspaceId] = count
                }
            }
        }
        directory.delete(groupId, actor, standing.orgId, removed)
        groupsChanged(listOf(scope))
        return OrgResult.Done(Unit)
    }

    /** One member's change in a deletion's What changes: pages lost and pages at another level, summed over the workspaces. */
    data class DeleteImpact(val userId: UserId, val name: String, val pagesLost: Int, val pagesChanged: Int)

    /** What deleting a group does (ui-groups.md §1.4, §3.2): [entries] removed across [workspaces], each member's impact. */
    data class DeletePreview(val workspaces: Int, val entries: Int, val changes: List<DeleteImpact>, val unchanged: List<String>)

    /**
     * The What changes of `DELETE /api/v1/groups/{id}` (the scope's admins; others [OrgResult.NotFound] or refused): core
     * `previewGroupChange(RemoveGroupAccess)` per workspace where the group reaches something, counted within the
     * caller's view (organization Owners and Admins read the organization's workspaces, A30).
     */
    suspend fun deletePreview(groupId: GroupId, callerId: UserId): OrgResult<DeletePreview> {
        val standing = standingOf(groupId, callerId) ?: return OrgResult.NotFound
        if (!GroupPolicy.canDelete(standing.isScopeAdmin)) return OrgResult.Refused("needsAdmin")
        val members = directory.current().membersOf(groupId)
        val lost = HashMap<UserId, Int>()
        val changed = HashMap<UserId, Int>()
        var workspaceCount = 0
        var entryCount = 0
        val command = AccessCommand.RemoveGroupAccess(groupId)
        for (workspaceId in workspacesOf(standing.group.scope)) {
            val use = workspaces.registry.withWorkspace(workspaceId) { open ->
                val principals = open.principals as? AccountPrincipals ?: return@withWorkspace null
                val tree = open.service.accessSnapshot.tree
                val access = tree.access
                val subject = Subject.Group(groupId)
                val count = access.entries.values.count { subject in it } + access.typeGrants.values.count { subject in it } + (if (groupId in access.groupRoles) 1 else 0)
                if (count == 0) return@withWorkspace null
                val actor = principals.inputsOf(callerId, access, tree.settings)
                val affected = members.map { principals.inputsOf(it, access, tree.settings) }
                count to io.hiki.core.access.previewGroupChange(command, actor, tree, affected).affected.zip(members.toList())
            }
            val (count, impacts) = (use as? WorkspaceUse.Done)?.value ?: continue
            workspaceCount++
            entryCount += count
            for ((impact, member) in impacts) {
                lost[member] = (lost[member] ?: 0) + impact.pagesLost
                changed[member] = (changed[member] ?: 0) + impact.pagesChanged
            }
        }
        val changes = ArrayList<DeleteImpact>()
        val unchanged = ArrayList<String>()
        for (member in members) {
            val name = nameOf(member)
            if ((lost[member] ?: 0) + (changed[member] ?: 0) > 0) changes += DeleteImpact(member, name, lost[member] ?: 0, changed[member] ?: 0) else unchanged += name
        }
        return OrgResult.Done(DeletePreview(workspaceCount, entryCount, changes.sortedBy { it.name.lowercase() }, unchanged.sorted()))
    }

    /**
     * For the organization scope's Groups area: in how many of [orgId]'s workspaces each group has a role, entries or
     * type grants (one pass over the workspaces, not one per group).
     */
    suspend fun workspaceCountsOf(orgId: OrgId): Map<GroupId, Int> {
        val counts = HashMap<GroupId, Int>()
        for (registered in accounts.workspaces.ofOrganization(orgId)) {
            val use = workspaces.registry.withWorkspace(registered.id) { open ->
                val access = open.service.accessSnapshot.tree.access
                val present = HashSet<GroupId>(access.groupRoles.keys)
                for (entries in access.entries.values) for (subject in entries.keys) if (subject is Subject.Group) present += subject.groupId
                for (grants in access.typeGrants.values) for (subject in grants.keys) if (subject is Subject.Group) present += subject.groupId
                present
            }
            for (groupId in (use as? WorkspaceUse.Done)?.value.orEmpty()) counts[groupId] = (counts[groupId] ?: 0) + 1
        }
        return counts
    }

    /** The workspace-level blocks of [orgId]'s workspaces (the organization scope's "Blocked in one workspace"). */
    suspend fun workspaceBlocksOf(orgId: OrgId): List<Pair<io.hiki.server.accounts.RegisteredWorkspace, BlockedSummary>> {
        val found = ArrayList<Pair<io.hiki.server.accounts.RegisteredWorkspace, BlockedSummary>>()
        for (registered in accounts.workspaces.ofOrganization(orgId)) {
            val use = workspaces.registry.withWorkspace(registered.id) { open ->
                open.service.blockDetails().map { Triple(it.userId, it.blockedBy, it.blockedAt to it.note) }
            }
            val rows = (use as? WorkspaceUse.Done)?.value ?: continue
            for (summary in blockedSummariesOf(accounts, rows, withNotes = true, io.hiki.core.accounts.BlockScopes.WORKSPACE)) found += registered to summary
        }
        return found
    }

    /** Promote's warning (ui-groups.md §3.3): the members of workspace group [groupId] who aren't in its organization. */
    suspend fun promoteOutsiders(groupId: GroupId, callerId: UserId): OrgResult<List<String>> {
        val standing = standingOf(groupId, callerId) ?: return OrgResult.NotFound
        val orgId = standing.orgId ?: return OrgResult.NotPossible("notPossible")
        if (standing.group.scope !is GroupScope.Workspace) return OrgResult.NotPossible("notPossible")
        return OrgResult.Done(directory.current().membersOf(groupId).filterNot { organizations.storedRoleIsMember(orgId, it) }.map { nameOf(it) }.sorted())
    }

    // ---- Members and managers ----

    /**
     * Whether [target] may be in a group of [scope] (GR-3): organization groups hold the organization's members only;
     * a workspace group of an organization workspace takes outsiders only while the organization allows guests.
     */
    private suspend fun eligible(scope: GroupScope, orgId: OrgId?, target: UserId): String? {
        val user = accounts.user(target)?.takeIf { it.status == UserStatus.Active } ?: return "notFound"
        return when (scope) {
            is GroupScope.Org -> if (GroupPolicy.mayBeInOrgGroup(organizations.roleOf(scope.orgId, user.id))) null else GroupRefusals.NOT_IN_ORGANIZATION
            is GroupScope.Workspace -> {
                if (orgId == null || organizations.roleOf(orgId, user.id)?.isMember == true) return null
                val allowGuests = accounts.organizations.organization(orgId)?.settings?.allowGuests ?: false
                if (allowGuests) null else "guestsNotAllowed"
            }
        }
    }

    private suspend fun userNamed(userId: String?, username: String?): UserId? {
        userId?.let { id -> return accounts.user(UserId(id))?.takeIf { it.status == UserStatus.Active }?.id }
        username?.let { name -> return accounts.userByUsername(name.trim().lowercase())?.takeIf { it.status == UserStatus.Active }?.id }
        return null
    }

    /** `POST /api/v1/groups/{id}/members`: managers and the scope's admins (never for SSO groups). */
    suspend fun addMember(groupId: GroupId, actor: Actor.Person, userId: String?, username: String?, source: String = GroupMemberSources.MANUAL): OrgResult<GroupDetail> {
        val standing = standingOf(groupId, actor.userId) ?: return OrgResult.NotFound
        if (standing.group.record.sso != null) return OrgResult.Refused(GroupRefusals.SSO_MANAGED)
        if (!standing.canEditMembers) return OrgResult.Refused(GroupRefusals.NEEDS_GROUP_MANAGER)
        val target = userNamed(userId, username) ?: return OrgResult.NotFound
        when (val refusal = eligible(standing.group.scope, standing.orgId, target)) {
            null -> Unit
            "notFound" -> return OrgResult.NotFound
            else -> return OrgResult.Refused(refusal)
        }
        // GR9: membership writes go through the one GroupService with their actor (a person here).
        when (accounts.groupService.addMember(groupId, target, GroupActor.User(actor.userId, actor.sessionId), source, null, standing.orgId)) {
            GroupService.WriteResult.Done -> Unit
            GroupService.WriteResult.Full -> return OrgResult.NotPossible(GroupRefusals.TOO_MANY_MEMBERS)
            GroupService.WriteResult.SsoManaged, GroupService.WriteResult.NotLinked -> return OrgResult.Refused(GroupRefusals.SSO_MANAGED)
            GroupService.WriteResult.NotFound -> return OrgResult.NotFound
        }
        groupsChanged(listOf(standing.group.scope))
        return detail(groupId, actor.userId)
    }

    /** `DELETE /api/v1/groups/{id}/members/{userId}`: managers and the scope's admins (never for SSO groups). */
    suspend fun removeMember(groupId: GroupId, actor: Actor.Person, target: UserId): OrgResult<GroupDetail> {
        val standing = standingOf(groupId, actor.userId) ?: return OrgResult.NotFound
        if (standing.group.record.sso != null) return OrgResult.Refused(GroupRefusals.SSO_MANAGED)
        if (!standing.canEditMembers) return OrgResult.Refused(GroupRefusals.NEEDS_GROUP_MANAGER)
        when (accounts.groupService.removeMember(groupId, target, GroupActor.User(actor.userId, actor.sessionId), "manual", standing.orgId)) {
            GroupService.WriteResult.Done -> Unit
            GroupService.WriteResult.SsoManaged, GroupService.WriteResult.NotLinked -> return OrgResult.Refused(GroupRefusals.SSO_MANAGED)
            else -> return OrgResult.NotFound
        }
        groupsChanged(listOf(standing.group.scope))
        return detail(groupId, actor.userId) as? OrgResult.Done ?: OrgResult.Done(GroupDetail(summaryOf(standing.group, false)))
    }

    /** `POST`/`DELETE /api/v1/groups/{id}/managers[/{userId}]`: managers and the scope's admins (not for SSO groups, GR9). */
    suspend fun setManager(groupId: GroupId, actor: Actor.Person, userId: String?, username: String?, manager: Boolean): OrgResult<GroupDetail> {
        val standing = standingOf(groupId, actor.userId) ?: return OrgResult.NotFound
        if (standing.group.record.sso != null) return OrgResult.Refused(GroupRefusals.SSO_MANAGED)
        if (!standing.canManage) return OrgResult.Refused(GroupRefusals.NEEDS_GROUP_MANAGER)
        val target = userNamed(userId, username) ?: return OrgResult.NotFound
        if (manager) {
            when (val refusal = eligible(standing.group.scope, standing.orgId, target)) {
                null -> Unit
                "notFound" -> return OrgResult.NotFound
                else -> return OrgResult.Refused(refusal)
            }
        }
        directory.setManager(groupId, target, manager, actor, standing.orgId)
        return detail(groupId, actor.userId)
    }

    /**
     * `POST /api/v1/groups/{id}/promote` (the owning organization's Owners and Admins): the workspace group becomes an
     * organization group with the same id; members who aren't organization members leave it (GR-3).
     */
    suspend fun promote(groupId: GroupId, actor: Actor.Person): OrgResult<GroupDetail> {
        val standing = standingOf(groupId, actor.userId) ?: return OrgResult.NotFound
        val scope = standing.group.scope as? GroupScope.Workspace ?: return OrgResult.NotPossible("notPossible")
        val orgId = standing.orgId ?: return OrgResult.NotPossible("notPossible")
        if (standing.orgRole?.administers != true) return OrgResult.Refused("needsOrgAdmin")
        when (directory.promote(groupId, orgId, { organizations.storedRoleIsMember(orgId, it) }, actor)) {
            is GroupDirectory.PromoteResult.Done -> Unit
            GroupDirectory.PromoteResult.Taken -> return OrgResult.NotPossible(GroupRefusals.GROUP_NAME_TAKEN)
            GroupDirectory.PromoteResult.NotFound -> return OrgResult.NotFound
        }
        groupsChanged(listOf(scope, GroupScope.Org(orgId)))
        return detail(groupId, actor.userId)
    }

    // ---- Where a group has access (GR7) ----

    /**
     * `GET /api/v1/groups/{id}/access[?workspace=]`: the group's role, page entries and type grants in each workspace
     * where it is usable, **within the caller's own view**; the organization's Owners and Admins see every one of its
     * workspaces with titles (A30). Anything else is the one boolean [GroupReach.hidden]: no title, id or count.
     */
    suspend fun reach(groupId: GroupId, userId: UserId, onlyWorkspace: String? = null): OrgResult<GroupReach> {
        val standing = standingOf(groupId, userId) ?: return OrgResult.NotFound
        val orgAdmin = standing.orgRole?.administers == true
        val callerKey = LocalPrincipals.userKey(userId.value)
        val subject = Subject.Group(groupId)
        val entries = ArrayList<ReachEntry>()
        var hidden = false
        for (workspaceId in workspacesOf(standing.group.scope)) {
            if (onlyWorkspace != null && workspaceId != onlyWorkspace) continue
            val workspaceName = accounts.workspaces.registered(workspaceId)?.name ?: continue
            val use = workspaces.registry.withWorkspace(workspaceId) { open ->
                val tree = open.service.accessSnapshot.tree
                val access = tree.access
                val visibility = open.service.visibilityOf(callerKey)
                // A30: organization admins never read personal workspaces, where the server's groups reach pages too
                // (M9.2): there the caller's own view bounds the list like anyone's.
                val sees = orgAdmin && (open.principals as? AccountPrincipals)?.isPersonal != true
                val found = ArrayList<ReachEntry>()
                var hiddenHere = false
                access.groupRoles[groupId]?.let { role ->
                    if (sees || visibility.role != null) found += ReachEntry("role", workspaceId, workspaceName, level = role.wireName) else hiddenHere = true
                }
                val pages = access.entries.filterValues { subject in it }
                val shownPages = pages.keys.filter { sees || visibility.admits(FeedScope.page(it)) }
                if (shownPages.size < pages.size) hiddenHere = true
                val titles = open.service.pageFacts(shownPages)
                val visiblePages = if (sees) tree.pageIds().toSet() else visibility.levels.keys.mapNotNull { scope -> if (scope.kind == io.hiki.core.sync.FeedScopeKind.Page) PageId(scope.id) else null }.toSet()
                for (pageId in shownPages) {
                    val level = pages.getValue(pageId).getValue(subject)
                    val subpages = visiblePages.count { candidate -> candidate != pageId && hasAncestor(tree, candidate, pageId) }
                    val sharedBy = open.service.entryProvenance(pageId, subject)?.first?.let { Workspaces.userIdOf(it) }?.let { accounts.user(it)?.displayName }
                    found += ReachEntry("page", workspaceId, workspaceName, titles[pageId]?.first, pageId.value, level.name.lowercase(), subpages, sharedByName = sharedBy)
                }
                val grants = access.typeGrants.filterValues { subject in it }
                val shownTypes = grants.keys.filter { sees || visibility.admits(FeedScope.type(it)) }
                if (shownTypes.size < grants.size) hiddenHere = true
                val typeNames = open.service.typeNames(shownTypes)
                for (typeId in shownTypes) {
                    val grant = grants.getValue(typeId).getValue(subject)
                    val level = if (grant.pages != AccessLevel.None) grant.pages.name.lowercase() else if (grant.schema != SchemaLevel.None) "schema" + grant.schema.name else "none"
                    found += ReachEntry("type", workspaceId, workspaceName, typeNames[typeId], typeId.value, level)
                }
                found to hiddenHere
            }
            val (found, hiddenHere) = (use as? WorkspaceUse.Done)?.value ?: continue
            entries += found
            if (hiddenHere) hidden = true
        }
        return OrgResult.Done(GroupReach(entries, hidden))
    }

    private fun hasAncestor(tree: io.hiki.core.access.AccessTree, pageId: PageId, ancestor: PageId): Boolean {
        var current = tree.parent(pageId)
        var steps = 0
        while (current != null && steps < io.hiki.core.operations.OperationLimits.MAX_TREE_DEPTH) {
            if (current == ancestor) return true
            current = tree.parent(current)
            steps++
        }
        return false
    }

    // ---- A group's workspace role ----

    /**
     * `PUT`/`DELETE /api/v1/w/{id}/members/groups/{groupId}` (workspace Admins): a group's workspace role here. A group
     * that isn't usable here reads as unknown (404, GR2). Audited `group.roleSet`.
     */
    suspend fun setGroupRole(
        open: OpenWorkspace,
        principalKey: String,
        actor: Actor.Person,
        groupId: GroupId,
        role: WorkspaceRole?,
        mayAddAgents: Boolean? = null,
    ): OrgResult<AccessCommandResult> {
        if (open.service.visibilityOf(principalKey).role == null) return OrgResult.NotFound
        val principals = open.principals as? AccountPrincipals ?: return OrgResult.NotFound
        val group = directory.ensureLoaded().group(groupId) ?: return OrgResult.NotFound
        if (!principals.isGroupUsable(group.scope)) return OrgResult.NotFound
        // M9.2: a personal workspace gives groups no role ("Remove" of a leftover role, null, stays allowed).
        if (principals.isPersonal && (role != null || mayAddAgents == true)) return OrgResult.NotPossible(GroupRefusals.PERSONAL_WORKSPACE)
        val subject = Subject.Group(groupId)
        val flagChange = mayAddAgents?.takeIf { (subject in open.service.accessSnapshot.tree.access.mayAddAgents) != it }
        val commands = listOf<AccessCommand>(AccessCommand.SetGroupRole(groupId, role)) + listOfNotNull(flagChange?.let { AccessCommand.SetMayAddAgents(subject, it) })
        val result = workspaces.applyAccessCommands(open, principalKey, commands)
        if (result == AccessCommandResult.Applied) {
            accounts.organizations.audit(principals.organization, actor, "group.roleSet", "group", groupId.value, open.id, mapOf("role" to (role?.wireName ?: "none")))
            if (flagChange != null) {
                accounts.organizations.audit(principals.organization, actor, "workspace.mayAddAgentsSet", "group", groupId.value, open.id, mapOf("allowed" to flagChange.toString()))
            }
        }
        return OrgResult.Done(result)
    }

    /** True if [groupId] names a group usable in [open] (entries, grants and roles naming others are refused `notFound`). */
    fun usableHere(open: OpenWorkspace, groupId: GroupId): Boolean {
        val principals = open.principals as? AccountPrincipals ?: return false
        val group = directory.current().group(groupId) ?: return false
        return principals.isGroupUsable(group.scope)
    }

    // ---- Blocks (GR13) ----

    private suspend fun blockedSummaries(rows: List<Triple<UserId, UserId?, Pair<Long, String?>>>, withNotes: Boolean, orgId: OrgId): List<BlockedSummary> =
        blockedSummariesOf(accounts, rows, withNotes, io.hiki.core.accounts.BlockScopes.ORG) { userId ->
            // The organization's groups they are in (its admins read them): "Engineering: group access ignored".
            directory.current().groupsOf(userId).filter { directory.current().group(it)?.scope == GroupScope.Org(orgId) }
        }

    /** The workspace's blocks and its organization's (Admins only; the members list's Blocked section). */
    suspend fun workspaceBlocks(open: OpenWorkspace): List<BlockedSummary> = workspaceBlockList(open, accounts)

    /** The answer of a block action: the refusal reason, or null when applied. */
    private fun blockRefusal(verdict: BlockVerdict): OrgResult<Nothing>? = when (verdict) {
        BlockVerdict.Allowed -> null
        BlockVerdict.NeedsAdmin -> OrgResult.Refused("needsWorkspaceAdmin")
        BlockVerdict.NeedsOrgOwner -> OrgResult.Refused("needsOrgOwner")
        BlockVerdict.Exempt, BlockVerdict.Self -> OrgResult.Refused(GroupRefusals.CANNOT_BLOCK)
    }

    /**
     * `PUT /api/v1/w/{id}/blocks/{userId}` (workspace Admins): the `Block` access command through the writer (a fresh
     * snapshot, purge, `lost`). Exempt users are refused `cannotBlock` (GR13). Audited `access.blocked` (note length only).
     */
    suspend fun blockInWorkspace(open: OpenWorkspace, principalKey: String, actor: Actor.Person, target: UserId, note: String?): OrgResult<Unit> {
        val role = open.service.visibilityOf(principalKey).role ?: return OrgResult.NotFound
        val principals = open.principals as? AccountPrincipals ?: return OrgResult.NotFound
        if (accounts.user(target)?.status != UserStatus.Active) return OrgResult.NotFound
        val trimmed = note?.trim()?.takeIf { it.isNotEmpty() }
        if (trimmed != null && trimmed.length > MAX_NOTE_LENGTH) return OrgResult.NotPossible("invalidNote")
        val access = open.service.accessSnapshot.tree.access
        val unblocked = principals.membershipOf(target, access.copy(blocked = access.blocked - target))
        blockRefusal(BlockPolicy.inWorkspace(actor.userId, role == WorkspaceRole.Admin, target, unblocked))?.let { return it }
        return when (val result = workspaces.applyAccessCommand(open, principalKey, AccessCommand.Block(target, trimmed))) {
            AccessCommandResult.Applied -> {
                accounts.organizations.audit(principals.organization, actor, "access.blocked", "user", target.value, open.id, mapOf("noteLength" to (trimmed?.length ?: 0).toString()))
                OrgResult.Done(Unit)
            }
            is AccessCommandResult.Refused -> OrgResult.Refused(result.reason.name.replaceFirstChar { it.lowercase() })
        }
    }

    /** `DELETE /api/v1/w/{id}/blocks/{userId}` (workspace Admins). Audited `access.unblocked`. */
    suspend fun unblockInWorkspace(open: OpenWorkspace, principalKey: String, actor: Actor.Person, target: UserId): OrgResult<Unit> {
        val role = open.service.visibilityOf(principalKey).role ?: return OrgResult.NotFound
        if (role != WorkspaceRole.Admin) return OrgResult.Refused("needsWorkspaceAdmin")
        if (target !in open.service.accessSnapshot.tree.access.blocked) return OrgResult.NotFound
        workspaces.applyAccessCommand(open, principalKey, AccessCommand.Unblock(target))
        accounts.organizations.audit((open.principals as? AccountPrincipals)?.organization, actor, "access.unblocked", "user", target.value, open.id)
        return OrgResult.Done(Unit)
    }

    /** `GET /api/v1/orgs/{id}/blocks` (Owners and Admins). */
    suspend fun orgBlocks(orgId: OrgId, userId: UserId): OrgResult<BlocksResponse> {
        if (organizations.roleOf(orgId, userId)?.administers != true) return orgNotFoundOrRefused(orgId, userId)
        val rows = directory.orgBlocks(orgId).map { Triple(it.userId, it.blockedBy, it.blockedAt.toEpochMilliseconds() to it.note) }
        return OrgResult.Done(BlocksResponse(blockedSummaries(rows, withNotes = true, orgId = orgId)))
    }

    /**
     * `PUT /api/v1/orgs/{id}/blocks/{userId}` (Owners and Admins; an Admin only by an Owner, which ends their Admin role):
     * the roster changes, then every workspace of the organization re-evaluates in order (`OrgBlocksChanged`).
     */
    suspend fun blockInOrg(orgId: OrgId, actor: Actor.Person, target: UserId, note: String?): OrgResult<Unit> {
        val actorRole = organizations.roleOf(orgId, actor.userId)
        if (actorRole?.isMember != true) return OrgResult.NotFound
        if (accounts.user(target)?.status != UserStatus.Active) return OrgResult.NotFound
        val trimmed = note?.trim()?.takeIf { it.isNotEmpty() }
        if (trimmed != null && trimmed.length > MAX_NOTE_LENGTH) return OrgResult.NotPossible("invalidNote")
        val targetRole = accounts.organizations.roleOf(orgId, target)
        blockRefusal(BlockPolicy.inOrganization(actor.userId, actorRole, target, targetRole))?.let {
            return if (actorRole.administers) it else OrgResult.Refused("needsOrgAdmin")
        }
        directory.blockInOrg(orgId, target, trimmed, endsAdminRole = targetRole == OrgRole.Admin, actor = actor)
        workspaces.organizationChanged(orgId)
        return OrgResult.Done(Unit)
    }

    /** `DELETE /api/v1/orgs/{id}/blocks/{userId}` (Owners and Admins). */
    suspend fun unblockInOrg(orgId: OrgId, actor: Actor.Person, target: UserId): OrgResult<Unit> {
        if (organizations.roleOf(orgId, actor.userId)?.administers != true) return orgNotFoundOrRefused(orgId, actor.userId)
        if (!directory.unblockInOrg(orgId, target, actor)) return OrgResult.NotFound
        workspaces.organizationChanged(orgId)
        return OrgResult.Done(Unit)
    }

    private suspend fun orgNotFoundOrRefused(orgId: OrgId, userId: UserId): OrgResult<Nothing> =
        if (organizations.roleOf(orgId, userId)?.isMember == true) OrgResult.Refused("needsOrgAdmin") else OrgResult.NotFound

    /** The groups giving [userId] a role in [open], and every usable group they are in (the member page). */
    internal suspend fun groupRowsOf(open: OpenWorkspace, userId: UserId, callerId: UserId?): List<io.hiki.core.accounts.MemberGroupRow> {
        val principals = open.principals as? AccountPrincipals ?: return emptyList()
        val access = open.service.accessSnapshot.tree.access
        val roster = directory.current()
        return principals.groupsOf(userId, access).keys.mapNotNull { groupId ->
            val group = roster.group(groupId) ?: return@mapNotNull null
            val canRemove = callerId != null && standingOf(groupId, callerId)?.canEditMembers == true
            io.hiki.core.accounts.MemberGroupRow(refOf(group), access.groupRoles[groupId]?.wireName, canRemove, Subject.Group(groupId) in access.mayAddAgents)
        }.sortedBy { it.group.name.lowercase() }
    }

    /** True if a member's [source] is a group role (the members list's "via"). */
    internal fun isGroupSource(source: MembershipSource?): Boolean = source == MembershipSource.Group

    /** The organization block of [userId] in [open]'s organization, if any. */
    internal fun orgBlockOf(open: OpenWorkspace, userId: UserId): BlockedBy? {
        val orgId = (open.principals as? AccountPrincipals)?.organization ?: return null
        return if (directory.current().isOrgBlocked(orgId, userId)) BlockedBy.Org(orgId) else null
    }

    // ---- Previews and the member page ----

    private suspend fun nameOf(userId: UserId): String = accounts.user(userId)?.displayName ?: "Unknown user"

    /**
     * `GET /api/v1/w/{id}/blocks/{userId}/preview` (workspace Admins): what blocking [target] here does (core
     * `previewBlock`), counted within the caller's view; the verdict is [BlockPolicy]'s.
     */
    suspend fun workspaceBlockPreview(open: OpenWorkspace, principalKey: String, target: UserId): OrgResult<io.hiki.core.accounts.AccessPreviewResponse> {
        val role = open.service.visibilityOf(principalKey).role ?: return OrgResult.NotFound
        if (role != WorkspaceRole.Admin) return OrgResult.Refused("needsWorkspaceAdmin")
        val principals = open.principals as? AccountPrincipals ?: return OrgResult.NotFound
        val callerId = Workspaces.userIdOf(principalKey) ?: return OrgResult.NotFound
        if (accounts.user(target)?.status != UserStatus.Active) return OrgResult.NotFound
        val tree = open.service.accessSnapshot.tree
        val access = tree.access
        val inputs = principals.inputsOf(target, access.copy(blocked = access.blocked - target), tree.settings)
        val actorFacts = principals.factsOf(principalKey, access, tree.settings)
        val preview = io.hiki.core.access.previewBlock(inputs, BlockedBy.Workspace, actorFacts, tree)
        val verdict = BlockPolicy.inWorkspace(callerId, true, target, inputs.membership())
        return OrgResult.Done(previewResponse(preview, target, verdict))
    }

    /** `GET /api/v1/orgs/{id}/blocks/{userId}/preview` (Owners and Admins): the pages [target] loses across the organization's workspaces. */
    suspend fun orgBlockPreview(orgId: OrgId, callerId: UserId, target: UserId): OrgResult<io.hiki.core.accounts.AccessPreviewResponse> {
        val actorRole = organizations.roleOf(orgId, callerId)
        if (actorRole?.administers != true) return orgNotFoundOrRefused(orgId, callerId)
        if (accounts.user(target)?.status != UserStatus.Active) return OrgResult.NotFound
        var lost = 0
        for (registered in accounts.workspaces.ofOrganization(orgId)) {
            val use = workspaces.registry.withWorkspace(registered.id) { open ->
                val principals = open.principals as? AccountPrincipals ?: return@withWorkspace 0
                val tree = open.service.accessSnapshot.tree
                val inputs = principals.inputsOf(target, tree.access, tree.settings).copy(blocked = null)
                val actorFacts = principals.factsOf(LocalPrincipals.userKey(callerId.value), tree.access, tree.settings)
                io.hiki.core.access.previewBlock(inputs, BlockedBy.Org(orgId), actorFacts, tree).affected.sumOf { it.pagesLost }
            }
            lost += (use as? WorkspaceUse.Done)?.value ?: 0
        }
        val verdict = BlockPolicy.inOrganization(callerId, actorRole, target, accounts.organizations.roleOf(orgId, target))
        val row = io.hiki.core.accounts.AccessImpactRow(io.hiki.core.accounts.SubjectRef(io.hiki.core.accounts.SubjectKinds.USER, target.value), nameOf(target), pagesLost = lost)
        return OrgResult.Done(
            io.hiki.core.accounts.AccessPreviewResponse(
                refusal = blockRefusalReason(verdict),
                you = io.hiki.core.accounts.AccessImpactRow(io.hiki.core.accounts.SubjectRef(io.hiki.core.accounts.SubjectKinds.USER, callerId.value), nameOf(callerId), you = true),
                changes = listOf(row), unchanged = emptyList(), lowersOwnAccess = false, losesOwnShareRight = false,
            ),
        )
    }

    private fun blockRefusalReason(verdict: BlockVerdict): String? = when (verdict) {
        BlockVerdict.Allowed -> null
        BlockVerdict.NeedsAdmin -> "needsWorkspaceAdmin"
        BlockVerdict.NeedsOrgOwner -> "needsOrgOwner"
        BlockVerdict.Exempt, BlockVerdict.Self -> GroupRefusals.CANNOT_BLOCK
    }

    private suspend fun previewResponse(preview: io.hiki.core.access.AccessChangePreview, target: UserId, verdict: BlockVerdict): io.hiki.core.accounts.AccessPreviewResponse {
        val actorId = preview.actor.facts.subjects.firstNotNullOfOrNull { (it as? Subject.User)?.userId }
        fun row(impact: io.hiki.core.access.PrincipalImpact, userId: UserId?, name: String, you: Boolean) = io.hiki.core.accounts.AccessImpactRow(
            io.hiki.core.accounts.SubjectRef(io.hiki.core.accounts.SubjectKinds.USER, userId?.value), name, you,
            pagesGained = impact.pagesGained, pagesLost = impact.pagesLost, pagesChanged = impact.pagesChanged,
        )
        return io.hiki.core.accounts.AccessPreviewResponse(
            refusal = blockRefusalReason(verdict),
            you = row(preview.actor, actorId, actorId?.let { nameOf(it) } ?: "You", true),
            changes = preview.affected.map { row(it, target, nameOf(target), false) },
            unchanged = emptyList(),
            lowersOwnAccess = preview.lowersOwnAccess,
            losesOwnShareRight = preview.losesOwnShareRight,
        )
    }

    /**
     * `GET /api/v1/w/{id}/members/{userId}` (GR13): a member page for workspace members (not the organization's guests):
     * the reasons of their role, their groups here, their direct role, what they reach within the caller's view; Admins
     * also get the actions they may take. A blocked person is shown to Admins only (as "Blocked").
     */
    suspend fun memberDetail(open: OpenWorkspace, principalKey: String, target: UserId): OrgResult<io.hiki.core.accounts.MemberDetail> {
        val callerVisibility = open.service.visibilityOf(principalKey)
        val callerRole = callerVisibility.role ?: return OrgResult.NotFound
        val principals = open.principals as? AccountPrincipals ?: return OrgResult.NotFound
        val callerId = Workspaces.userIdOf(principalKey) ?: return OrgResult.NotFound
        val orgId = principals.organization
        if (orgId != null && organizations.roleOf(orgId, callerId)?.isMember != true) return OrgResult.NotFound
        val user = accounts.user(target)?.takeIf { it.status != UserStatus.Deleted } ?: return OrgResult.NotFound
        val tree = open.service.accessSnapshot.tree
        val access = tree.access
        val isAdmin = callerRole == WorkspaceRole.Admin
        val blocked = principals.blockOf(target, access)
        if (blocked != null && !isAdmin) return OrgResult.NotFound
        val unblocked = principals.inputsOf(target, access.copy(blocked = access.blocked - target), tree.settings).copy(blocked = null)
        val membership = unblocked.membership()
        if (membership.role == null && blocked == null && callerVisibility.levels.isEmpty()) return OrgResult.NotFound
        val reasons = ArrayList<String>()
        when (membership.source) {
            MembershipSource.OwnerUser -> reasons += "owner"
            MembershipSource.OrgAdmin -> reasons += "orgAdmin"
            else -> Unit
        }
        // M9.2: a personal workspace's leftover row gives nothing and isn't shown.
        val storedRole = access.members[target]?.takeIf { !principals.isPersonal }
        if (storedRole != null) reasons += "direct"
        membership.viaGroups.forEach { reasons += "group" }
        val theirs = io.hiki.core.access.resolveAll(unblocked.facts(), tree)
        val callerPages = callerVisibility.levels.keys.filter { it.kind == io.hiki.core.sync.FeedScopeKind.Page }.map { PageId(it.id) }.toSet()
        val visible = theirs.visiblePages.filter { it in callerPages }
        val editable = visible.count { theirs.levelOf(it) >= AccessLevel.Edit }
        val role = membership.role
        val summary = io.hiki.core.accounts.MemberSummary(
            user.id.value, user.username, user.displayName, role?.wireName ?: "none",
            when (membership.source) {
                MembershipSource.OwnerUser -> io.hiki.core.accounts.MemberRoleSources.OWNER_USER
                MembershipSource.OrgAdmin -> io.hiki.core.accounts.MemberRoleSources.ORG_ADMIN
                MembershipSource.Group -> io.hiki.core.accounts.MemberRoleSources.GROUP
                else -> io.hiki.core.accounts.MemberRoleSources.DIRECT
            },
            viaGroups = groupRefsOf(accounts, membership.viaGroups),
            directRole = storedRole?.wireName,
            mayAddAgents = blocked == null && membership.mayAddAgents,
            mayAddAgentsSource = if (blocked == null) WorkspaceAccess.sourceOf(membership) else null,
        )
        val workspaceVerdict = BlockPolicy.inWorkspace(callerId, isAdmin, target, membership)
        val orgVerdict = orgId?.let { BlockPolicy.inOrganization(callerId, organizations.roleOf(it, callerId), target, accounts.organizations.roleOf(it, target)) }
        return OrgResult.Done(
            io.hiki.core.accounts.MemberDetail(
                summary = summary,
                roleReasons = reasons,
                groups = groupRowsOf(open, target, callerId),
                directRole = storedRole?.wireName,
                pagesVisible = visible.size,
                pagesEditable = editable,
                blockable = isAdmin && blocked == null && workspaceVerdict == BlockVerdict.Allowed,
                orgBlockable = blocked == null && orgVerdict == BlockVerdict.Allowed,
                canAddToGroups = isAdmin || directory.current().usableIn(principals.workspaceOwner, open.id, principals.personalOrgGroups).any { directory.current().isManager(it.id, callerId) },
                blocked = blocked != null,
                mayAddAgents = summary.mayAddAgents,
                mayAddAgentsSource = summary.mayAddAgentsSource,
                directMayAddAgents = Subject.User(target) in access.mayAddAgents,
                mayAddAgentsViaGroups = groupRefsOf(accounts, membership.mayAddAgentsVia.mapNotNull { (it as? Subject.Group)?.groupId }),
            ),
        )
    }

    // ---- Previews of role and group changes (What changes, ui-groups.md §1.1, §1.2, §1.4) ----

    /**
     * [preview] as the dialog reads it: the caller's own row, one row per affected person who changes ([changes]) and
     * the people who keep what they have ([unchanged]); counts within the caller's view (core's previews).
     */
    internal suspend fun previewRowsOf(preview: io.hiki.core.access.AccessChangePreview, callerId: UserId, affected: List<UserId>, refusal: String?): io.hiki.core.accounts.AccessPreviewResponse {
        fun row(impact: io.hiki.core.access.PrincipalImpact, userId: UserId, name: String, you: Boolean) = io.hiki.core.accounts.AccessImpactRow(
            io.hiki.core.accounts.SubjectRef(io.hiki.core.accounts.SubjectKinds.USER, userId.value), name, you,
            pagesGained = impact.pagesGained, pagesLost = impact.pagesLost, pagesChanged = impact.pagesChanged,
        )
        val changes = ArrayList<io.hiki.core.accounts.AccessImpactRow>()
        val unchanged = ArrayList<io.hiki.core.accounts.AccessUnchangedRow>()
        for ((impact, userId) in preview.affected.zip(affected)) {
            if (userId == callerId) continue
            if (impact.changesAnything) changes += row(impact, userId, nameOf(userId), false)
            else unchanged += io.hiki.core.accounts.AccessUnchangedRow(io.hiki.core.accounts.SubjectRef(io.hiki.core.accounts.SubjectKinds.USER, userId.value), nameOf(userId), level = "unchanged", why = "otherRoutes")
        }
        return io.hiki.core.accounts.AccessPreviewResponse(
            refusal = refusal,
            you = row(preview.actor, callerId, nameOf(callerId), true),
            changes = changes.sortedBy { it.name.lowercase() },
            unchanged = unchanged.sortedBy { it.name.lowercase() },
            lowersOwnAccess = preview.lowersOwnAccess,
            losesOwnShareRight = preview.losesOwnShareRight,
        )
    }

    /**
     * `GET /api/v1/w/{id}/members/groups/{groupId}/preview?role=<role|none>` (workspace Admins; a group not usable here
     * is 404): what giving [groupId] [role] here (null: no role) changes for its members.
     */
    suspend fun groupRolePreview(open: OpenWorkspace, principalKey: String, groupId: GroupId, role: WorkspaceRole?): OrgResult<io.hiki.core.accounts.AccessPreviewResponse> {
        val callerRole = open.service.visibilityOf(principalKey).role ?: return OrgResult.NotFound
        if (!usableHere(open, groupId)) return OrgResult.NotFound
        if (callerRole != WorkspaceRole.Admin) return OrgResult.Refused("needsWorkspaceAdmin")
        return previewIn(open, principalKey, AccessCommand.SetGroupRole(groupId, role), directory.current().membersOf(groupId).toList())
    }

    /**
     * `GET /api/v1/groups/{id}/preview?workspace=&delete=true` (the scope's admins, as Delete): what deleting the group
     * changes in [workspaceId] (each workspace previews on its own, as the app shows one workspace at a time).
     */
    suspend fun deletePreviewIn(groupId: GroupId, callerId: UserId, workspaceId: String): OrgResult<io.hiki.core.accounts.AccessPreviewResponse> {
        val standing = standingOf(groupId, callerId) ?: return OrgResult.NotFound
        if (workspaceId !in workspacesOf(standing.group.scope)) return OrgResult.NotFound
        if (!GroupPolicy.canDelete(standing.isScopeAdmin)) return OrgResult.Refused("needsAdmin")
        val use = workspaces.registry.withWorkspace(workspaceId) { open ->
            previewIn(open, LocalPrincipals.userKey(callerId.value), AccessCommand.RemoveGroupAccess(groupId), directory.current().membersOf(groupId).toList())
        }
        return (use as? WorkspaceUse.Done)?.value ?: OrgResult.NotFound
    }

    /**
     * `GET /api/v1/w/{id}/members/{userId}/preview?role=<role|none>` (workspace Admins): what giving [target] the direct
     * role [role] (null: removing it; their groups still count) changes for them.
     */
    suspend fun memberRolePreview(open: OpenWorkspace, principalKey: String, target: UserId, role: WorkspaceRole?): OrgResult<io.hiki.core.accounts.AccessPreviewResponse> {
        val callerRole = open.service.visibilityOf(principalKey).role ?: return OrgResult.NotFound
        if (callerRole != WorkspaceRole.Admin) return OrgResult.Refused("needsWorkspaceAdmin")
        if (accounts.user(target)?.status != UserStatus.Active) return OrgResult.NotFound
        val command = if (role != null) AccessCommand.SetMember(target, role) else AccessCommand.RemoveMember(target)
        return previewIn(open, principalKey, command, listOf(target))
    }

    private suspend fun previewIn(open: OpenWorkspace, principalKey: String, command: AccessCommand, affected: List<UserId>): OrgResult<io.hiki.core.accounts.AccessPreviewResponse> {
        val principals = open.principals as? AccountPrincipals ?: return OrgResult.NotFound
        val callerId = Workspaces.userIdOf(principalKey) ?: return OrgResult.NotFound
        val tree = open.service.accessSnapshot.tree
        val actor = principals.inputsOf(callerId, tree.access, tree.settings)
        val inputs = affected.map { principals.inputsOf(it, tree.access, tree.settings) }
        val preview = io.hiki.core.access.previewGroupChange(command, actor, tree, inputs)
        val refusal = (preview.verdict as? io.hiki.core.access.CommandVerdict.Refused)?.reason?.name?.replaceFirstChar { it.lowercase() }
        return OrgResult.Done(previewRowsOf(preview, callerId, affected, refusal))
    }

    // ---- Removing a group or a guest from one workspace ----

    /**
     * `DELETE /api/v1/w/{id}/groups/{groupId}` (workspace Admins; ui-groups.md §1.2 "Remove from <workspace>"): the
     * group's role, page entries and type grants here go (one `RemoveGroupAccess`); the group itself stays. Audited
     * `group.removedFromWorkspace` with the number of entries.
     */
    suspend fun removeFromWorkspace(open: OpenWorkspace, principalKey: String, actor: Actor.Person, groupId: GroupId): OrgResult<AccessCommandResult> {
        if (open.service.visibilityOf(principalKey).role == null || !usableHere(open, groupId)) return OrgResult.NotFound
        val access = open.service.accessSnapshot.tree.access
        val subject = Subject.Group(groupId)
        val count = access.entries.values.count { subject in it } + access.typeGrants.values.count { subject in it } + (if (groupId in access.groupRoles) 1 else 0)
        val result = workspaces.applyAccessCommand(open, principalKey, AccessCommand.RemoveGroupAccess(groupId))
        if (result == AccessCommandResult.Applied) {
            accounts.organizations.audit((open.principals as? AccountPrincipals)?.organization, actor, "group.removedFromWorkspace", "group", groupId.value, open.id, mapOf("entries" to count.toString()))
        }
        return OrgResult.Done(result)
    }

    /**
     * `DELETE /api/v1/w/{id}/guests/{userId}` (workspace Admins; ui-groups.md §1.1 Guests → Remove): every page entry
     * and type grant of guest [target] here goes (`RemoveUserAccess`). A member is refused `notAGuest` (Remove members
     * through the members route); someone who is a guest only through a group keeps the group's pages (the answer lists
     * nothing more: taking them out of the group is the group's business).
     */
    suspend fun removeGuest(open: OpenWorkspace, principalKey: String, actor: Actor.Person, target: UserId): OrgResult<AccessCommandResult> {
        val callerRole = open.service.visibilityOf(principalKey).role ?: return OrgResult.NotFound
        if (callerRole != WorkspaceRole.Admin) return OrgResult.Refused("needsWorkspaceAdmin")
        val relation = workspaces.relationsOf(open)[target] ?: return OrgResult.NotFound
        if (relation != io.hiki.core.accounts.WorkspaceRelations.GUEST || open.service.visibilityOf(LocalPrincipals.userKey(target.value)).role != null) {
            return OrgResult.NotPossible("notAGuest")
        }
        val result = workspaces.applyAccessCommand(open, principalKey, AccessCommand.RemoveUserAccess(target))
        if (result == AccessCommandResult.Applied) {
            accounts.organizations.audit((open.principals as? AccountPrincipals)?.organization, actor, "workspace.guestRemoved", "user", target.value, open.id)
        }
        return OrgResult.Done(result)
    }

    companion object {
        /** Longest block note (GR13). */
        const val MAX_NOTE_LENGTH: Int = 200
    }
}

/** Blocked people as the lists show them; deleted users are left out. */
internal suspend fun blockedSummariesOf(
    accounts: Accounts,
    rows: List<Triple<UserId, UserId?, Pair<Long, String?>>>,
    withNotes: Boolean,
    scope: String,
    groupsOf: (UserId) -> Collection<GroupId> = { emptyList() },
): List<BlockedSummary> =
    rows.mapNotNull { (userId, by, at) ->
        val user = accounts.user(userId)?.takeIf { it.status != UserStatus.Deleted } ?: return@mapNotNull null
        val byUser = by?.let { accounts.user(it) }
        BlockedSummary(
            user.id.value, user.username, user.displayName, by?.value, byUser?.displayName, at.first, if (withNotes) at.second else null,
            scope = scope, groups = groupRefsOf(accounts, groupsOf(userId)),
        )
    }

/** [open]'s blocks and its organization's (GR13 "Blocked", for the workspace's Admins). */
internal suspend fun workspaceBlockList(open: OpenWorkspace, accounts: Accounts): List<BlockedSummary> {
    val rows = open.service.blockDetails().map { Triple(it.userId, it.blockedBy, it.blockedAt to it.note) }
    val orgId = (open.principals as? AccountPrincipals)?.organization
    val orgRows = orgId?.let { accounts.groups.orgBlocks(it) }.orEmpty().map { Triple(it.userId, it.blockedBy, it.blockedAt.toEpochMilliseconds() to it.note) }
    // The Blocked list is the workspace's Admins': the person's groups usable here, with each row's scope.
    val principals = open.principals as? AccountPrincipals
    val access = open.service.accessSnapshot.tree.access
    val groupsHere: (UserId) -> Collection<GroupId> = { userId -> principals?.groupsOf(userId, access)?.keys.orEmpty() }
    return blockedSummariesOf(accounts, rows, withNotes = true, io.hiki.core.accounts.BlockScopes.WORKSPACE, groupsHere) +
        blockedSummariesOf(accounts, orgRows.filter { row -> rows.none { it.first == row.first } }, withNotes = true, io.hiki.core.accounts.BlockScopes.ORG, groupsHere)
}

/** "Engineering · Ontic" references of [groupIds] (unknown ones are left out), by name. */
internal suspend fun groupRefsOf(accounts: Accounts, groupIds: Collection<GroupId>): List<GroupRef> {
    val roster = accounts.groups.current()
    return groupIds.mapNotNull { groupId ->
        val group = roster.group(groupId) ?: return@mapNotNull null
        val scope = when (val groupScope = group.scope) {
            is GroupScope.Org -> GroupScopeRef(groupScope.kindName, groupScope.scopeId, accounts.organizations.current().nameOf(groupScope.orgId) ?: "Organization")
            is GroupScope.Workspace -> GroupScopeRef(groupScope.kindName, groupScope.scopeId, accounts.workspaces.registered(groupScope.workspaceId)?.name ?: "Workspace")
        }
        GroupRef(group.id.value, group.record.name, scope)
    }.sortedBy { it.name.lowercase() }
}
