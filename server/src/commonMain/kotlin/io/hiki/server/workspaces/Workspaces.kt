package io.hiki.server.workspaces

import io.hiki.core.access.AccessCommand
import io.hiki.server.AccessCommandResult
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.DirectoryListing
import io.hiki.core.access.MembershipSource
import io.hiki.core.access.OrgAccess
import io.hiki.core.access.OrgId
import io.hiki.core.access.OrgPolicy
import io.hiki.core.access.OrgRole
import io.hiki.core.access.directoryListing
import io.hiki.core.access.mayHoldAgentFlag
import io.hiki.core.access.SchemaLevel
import io.hiki.core.access.Subject
import io.hiki.core.access.UserId
import io.hiki.core.access.WorkspaceRole
import io.hiki.core.accounts.WorkspaceRelations
import io.hiki.core.accounts.MemberRoleSources
import io.hiki.core.accounts.WorkspaceIcon
import io.hiki.core.accounts.WorkspaceMetadata
import io.hiki.core.accounts.WorkspaceSummary
import io.hiki.core.accounts.OrgSummary
import io.hiki.core.accounts.WorkspacesResponse
import io.hiki.core.sync.SyncApi
import io.hiki.server.crypto.sha256
import io.hiki.server.crypto.toHex
import io.hiki.core.model.newUuidV7
import io.hiki.core.sync.wireName
import io.hiki.server.AccountPrincipals
import io.hiki.server.LOCAL_OWNER_PRINCIPAL
import io.hiki.server.LocalPrincipals
import io.hiki.server.PrincipalDirectory
import io.hiki.server.accounts.Accounts
import io.hiki.server.accounts.RegisteredWorkspace
import io.hiki.server.accounts.ConsentDirectory
import io.hiki.server.accounts.WorkspaceDirectory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** The registry name of a personal workspace created for a user who has none yet (A9 "every user gets one"). */
const val PERSONAL_WORKSPACE_NAME: String = "Personal"

/** Longest workspace name (A9). */
const val MAX_WORKSPACE_NAME_LENGTH: Int = 100

/**
 * **Who may use which workspace** (A9, A11, A27; proposal (93)), and the workspace directory of hosted mode. Every
 * `/w/{id}/…` route and every socket subscription goes through [open]:
 *
 * - **Local mode** ([accounts] null): the one workspace ([localWorkspaceId]) for the access token's owner (and the
 *   TEMPORARY debug principals of the same token); any other id is not found.
 * - **Hosted mode**, for user `u:<id>`, in this order: the id is a live registered workspace (`accounts.db`); the user
 *   is listed for it in `workspace_index` (member or guest; cheap, nothing opened otherwise); and **the workspace file,
 *   the authority, agrees now**: the user is its owner, a member (`access_members`), or sees at least one scope (a guest
 *   with a grant). Anything else is [WorkspaceOpening.NotFound] → 404 `notFound`, the same answer as a workspace that
 *   doesn't exist, so a response never confirms that a workspace exists to someone who isn't in it.
 *
 * `workspace_index` is a cache of the files (A11): [applyAccessCommand] updates it after the writer committed (authority
 * first), [reconcile] rebuilds one workspace's rows from its file (on every opening and at startup).
 */
class Workspaces(
    val registry: WorkspaceRegistry,
    private val accounts: Accounts?,
    private val localWorkspaceId: String?,
) {
    private val creation = Mutex()

    /** Local mode's one workspace, or null in hosted mode. */
    fun localWorkspaceIdOrNull(): String? = localWorkspaceId

    /** True in hosted mode. */
    val hosted: Boolean get() = accounts != null

    /**
     * A lease on [workspaceId] for [principalKey] if it may use it (see the class), else [WorkspaceOpening.NotFound]
     * (or [WorkspaceOpening.Busy] at the cap). The caller closes the lease.
     */
    suspend fun open(principalKey: String, workspaceId: String): WorkspaceOpening {
        if (accounts == null) {
            return if (workspaceId == localWorkspaceId) registry.acquire(workspaceId) else WorkspaceOpening.NotFound
        }
        val linkId = linkIdOf(principalKey)
        if (linkId != null) {
            // M8.5 (A25): an anonymous link holder opens only its link's workspace, while the link works; the file then
            // decides as for anyone (it must see at least one page).
            val link = accounts.links.current().link(linkId)
            if (link == null || link.workspaceId != workspaceId) return WorkspaceOpening.NotFound
            val opening = registry.acquire(workspaceId)
            if (opening !is WorkspaceOpening.Opened) return opening
            if (!isListedNow(opening.lease.workspace, principalKey)) {
                opening.lease.close()
                return WorkspaceOpening.NotFound
            }
            return opening
        }
        val userId = userIdOf(principalKey) ?: return WorkspaceOpening.NotFound
        if (!accounts.workspaces.isListed(userId, workspaceId)) return WorkspaceOpening.NotFound
        val opening = registry.acquire(workspaceId)
        if (opening !is WorkspaceOpening.Opened) return opening
        if (!isListedNow(opening.lease.workspace, principalKey)) {
            // The cache disagreed with the file: repair it, so "my workspaces" stops listing it too (A11).
            opening.lease.use { reconcile(it.workspace) }
            return WorkspaceOpening.NotFound
        }
        return opening
    }

    /**
     * True if the workspace file lets [principalKey] use [workspace] now: the owner, a member, or a guest who sees at
     * least one scope. The socket re-checks it on every access change (a removed member's subscription ends).
     */
    fun isListedNow(workspace: OpenWorkspace, principalKey: String): Boolean {
        if (accounts == null) return workspace.id == localWorkspaceId
        val visibility = workspace.service.visibilityOf(principalKey)
        return visibility.role != null || visibility.levels.isNotEmpty()
    }

    /**
     * Applies an access command (members, roles, page entries, type grants) in [workspace] for [actorKey] through its
     * writer, then brings `workspace_index` in line for the users it names (A11: authority first, then the cache).
     */
    suspend fun applyAccessCommand(workspace: OpenWorkspace, actorKey: String, command: AccessCommand): AccessCommandResult {
        val before = (command as? AccessCommand.SetEntry)?.let { workspace.service.accessSnapshot.tree.access.entries[it.pageId]?.get(it.subject) }
        val flags = agentFlagChanges(workspace.service.accessSnapshot.tree.access, listOf(command))
        val result = workspace.service.applyAccessCommand(actorKey, command)
        if (result == AccessCommandResult.Applied) {
            reconcile(workspace)
            if (command is AccessCommand.SetEntry) {
                auditPageAccess(workspace, actorKey, command, before)
                auditPageAgentFlag(workspace, actorKey, command, flags.single())
                notifyShared(workspace, actorKey, command, before)
            }
        }
        return result
    }

    /**
     * For each command, the page-level "May add agents" of its entry before and after it (accounts.md 17, 2026-11-30),
     * in order over the ones before; null for commands that aren't a person's or group's `SetEntry`.
     */
    private fun agentFlagChanges(access: io.hiki.core.access.AccessState, commands: List<AccessCommand>): List<Pair<Boolean, Boolean>?> {
        var state = access
        return commands.map { command ->
            val entry = command as? AccessCommand.SetEntry
            val change = entry?.takeIf { it.subject.mayHoldAgentFlag() }?.let { state.mayAddAgentsOf(it.pageId, it.subject) to state.pageAgentFlagAfter(it) }
            if (entry != null) state = state.applying(entry)
            change
        }
    }

    /**
     * Audits a changed page-level "May add agents" (`page.agentsAllowedSet`, accounts.md 17, 2026-11-30): ids and the new
     * value only (A34), in the organization's log for an organization workspace, else in the agents' log (like agent
     * grants, audited in every workspace).
     */
    private suspend fun auditPageAgentFlag(workspace: OpenWorkspace, actorKey: String, command: AccessCommand.SetEntry, change: Pair<Boolean, Boolean>?) {
        val accounts = accounts ?: return
        val (before, after) = change ?: return
        if (before == after) return
        val actor = userIdOf(actorKey)?.let { io.hiki.server.accounts.Actor.Person(it, null) } ?: io.hiki.server.accounts.Actor.System
        val detail = mapOf("subject" to auditSubjectOf(command.subject), "allowed" to after.toString())
        val orgId = (workspace.principals as? AccountPrincipals)?.organization
        if (orgId != null) {
            accounts.organizations.audit(orgId, actor, "page.agentsAllowedSet", "page", command.pageId.value, workspace.id, detail)
        } else {
            accounts.agents.audit(actor, "page.agentsAllowedSet", "page", command.pageId.value, workspace.id, null, detail)
        }
    }

    /**
     * Applies [commands] as one in [workspace] (ui-share.md G-SH3, `SyncService.applyAccessCommands`), then brings
     * `workspace_index` in line and audits each page-access change as [applyAccessCommand] does (in order: the level
     * before each entry change is the one after the commands before it).
     */
    suspend fun applyAccessCommands(workspace: OpenWorkspace, actorKey: String, commands: List<AccessCommand>): AccessCommandResult {
        if (commands.size == 1) return applyAccessCommand(workspace, actorKey, commands.single())
        val entries = workspace.service.accessSnapshot.tree.access.entries
        val levels = HashMap<Pair<io.hiki.core.model.PageId, io.hiki.core.access.Subject>, AccessLevel?>()
        val befores = commands.map { command ->
            (command as? AccessCommand.SetEntry)?.let { entry ->
                val key = entry.pageId to entry.subject
                val before = if (key in levels) levels[key] else entries[entry.pageId]?.get(entry.subject)
                levels[key] = entry.level
                before
            }
        }
        val flags = agentFlagChanges(workspace.service.accessSnapshot.tree.access, commands)
        val result = workspace.service.applyAccessCommands(actorKey, commands)
        if (result == AccessCommandResult.Applied) {
            reconcile(workspace)
            commands.forEachIndexed { index, command ->
                if (command is AccessCommand.SetEntry) {
                    auditPageAccess(workspace, actorKey, command, befores[index])
                    auditPageAgentFlag(workspace, actorKey, command, flags[index])
                    notifyShared(workspace, actorKey, command, befores[index])
                }
            }
        }
        return result
    }

    /**
     * PageShared (notifications-api.md §2): a person given a level above None on a page where they had no entry (or
     * an explicit None) hears of it, after the commit; the inbox's delivery filter drops it if they still can't View
     * the page. The excerpt is the level's label as the share dialog says it. Changing an existing level is silent.
     */
    private suspend fun notifyShared(workspace: OpenWorkspace, actorKey: String, command: AccessCommand.SetEntry, before: AccessLevel?) {
        val accounts = accounts ?: return
        val subject = command.subject as? io.hiki.core.access.Subject.User ?: return
        val after = command.level ?: return
        if (after == AccessLevel.None || (before != null && before != AccessLevel.None)) return
        val label = when (after) {
            AccessLevel.View -> "Can view"
            AccessLevel.Comment -> "Can comment"
            AccessLevel.Edit -> "Can edit"
            else -> "Full access"
        }
        val event = io.hiki.core.notifications.NotificationEvent(
            kind = io.hiki.core.notifications.NotificationKind.PageShared,
            sourceKey = io.hiki.core.notifications.NotificationKeys.shared(workspace.id, command.pageId.value),
            fresh = true,
            at = accounts.clock.now().toEpochMilliseconds(),
            actor = userIdOf(actorKey)?.let { io.hiki.core.notifications.NotificationActor.Person(it.value) },
            workspaceId = workspace.id,
            pageId = command.pageId.value,
            excerpt = label,
        )
        accounts.notifier.notify(subject.userId, event)
    }

    /**
     * Page-access changes of **organization workspaces** go to the organization's audit log (the user's decision of
     * 2026-11-17): `page.accessGranted` (a new entry above None), `page.accessChanged` (another level), `page.accessRestricted`
     * (an explicit None) and `page.accessRevoked` (the entry removed: the page inherits again), each with the actor, the
     * page id (the target), the subject (`user:<id>`, `link:<id>`, `workspaceMembers`, `orgMembers`, `group:<id>`) and
     * the levels before and after (`from`, `to`; `inherited` when there was or is no entry). **Never a title or any
     * content**: the organization's admin pages stay content-free (A30, `AdminLeakTest`). Personal workspaces aren't
     * audited here (no organization).
     */
    private suspend fun auditPageAccess(workspace: OpenWorkspace, actorKey: String, command: AccessCommand.SetEntry, before: AccessLevel?) {
        val organizations = accounts?.organizations ?: return
        val agentSubject = command.subject is io.hiki.core.access.Subject.Agent || command.subject == io.hiki.core.access.Subject.Agents
        if (agentSubject) (command.subject as? io.hiki.core.access.Subject.Agent)?.let { if (command.level != null) accounts.agents.recordWorkspace(it.agentId, workspace.id) }
        val orgId = (workspace.principals as? AccountPrincipals)?.organization
        if (orgId == null) {
            // M9.4: agent grants and the Agents row are audited in every workspace (ids and levels only, A34).
            if (agentSubject && before != command.level) {
                val actor = userIdOf(actorKey)?.let { io.hiki.server.accounts.Actor.Person(it, null) } ?: io.hiki.server.accounts.Actor.System
                accounts.agents.audit(
                    actor, pageAccessAction(before, command.level), "page", command.pageId.value, workspace.id, null,
                    mapOf("subject" to auditSubjectOf(command.subject), "from" to auditLevelOf(before), "to" to auditLevelOf(command.level)),
                )
            }
            return
        }
        val after = command.level
        if (before == after) return
        val action = when {
            after == null -> "page.accessRevoked"
            after == AccessLevel.None -> "page.accessRestricted"
            before == null -> "page.accessGranted"
            else -> "page.accessChanged"
        }
        val actor = userIdOf(actorKey)?.let { io.hiki.server.accounts.Actor.Person(it, null) } ?: io.hiki.server.accounts.Actor.System
        organizations.audit(
            orgId, actor, action, "page", command.pageId.value, workspace.id,
            mapOf("subject" to auditSubjectOf(command.subject), "from" to auditLevelOf(before), "to" to auditLevelOf(after)),
        )
    }

    private fun pageAccessAction(before: AccessLevel?, after: AccessLevel?): String = when {
        after == null -> "page.accessRevoked"
        after == AccessLevel.None -> "page.accessRestricted"
        before == null -> "page.accessGranted"
        else -> "page.accessChanged"
    }

    /**
     * Applies an agent command its owner may send though the generic share rule wouldn't allow it (M9.4: adding or
     * raising their own agent on a page they can edit, the workspace-level grant), already authorized by the caller with
     * core `authorizeAgentGrant` over the current snapshot; then audits it and remembers the workspace for the agent.
     */
    suspend fun applyAgentGrant(workspace: OpenWorkspace, actorKey: String, command: AccessCommand): AccessCommandResult {
        val access = workspace.service.accessSnapshot.tree.access
        val before = when (command) {
            is AccessCommand.SetEntry -> access.entries[command.pageId]?.get(command.subject)
            is AccessCommand.SetAgentGrant -> access.agentGrants[command.agentId]
            else -> null
        }
        val result = workspace.service.applyAccessCommand(actorKey, command, preAuthorized = true)
        if (result != AccessCommandResult.Applied) return result
        reconcile(workspace)
        when (command) {
            is AccessCommand.SetEntry -> auditPageAccess(workspace, actorKey, command, before)
            is AccessCommand.SetAgentGrant -> auditAgentGrant(workspace, actorKey, command.agentId, before, command.level)
            else -> Unit
        }
        return result
    }

    /** Audits a workspace-level agent grant change (`agent.workspaceGrantSet`), and remembers the workspace for the agent. */
    suspend fun auditAgentGrant(workspace: OpenWorkspace, actorKey: String, agentId: io.hiki.core.access.AgentId, before: AccessLevel?, after: AccessLevel?) {
        val accounts = accounts ?: return
        if (after != null && after > AccessLevel.None) accounts.agents.recordWorkspace(agentId, workspace.id)
        val actor = userIdOf(actorKey)?.let { io.hiki.server.accounts.Actor.Person(it, null) } ?: io.hiki.server.accounts.Actor.System
        val orgId = (workspace.principals as? AccountPrincipals)?.organization
        accounts.agents.audit(
            actor, "agent.workspaceGrantSet", "agent", agentId.value, workspace.id, orgId?.value,
            mapOf("from" to auditLevelOf(before), "to" to auditLevelOf(after?.takeIf { it > AccessLevel.None })),
        )
    }

    /** Rebuilds [workspace]'s `workspace_index` rows from its file (hosted mode; nothing in local mode). */
    suspend fun reconcile(workspace: OpenWorkspace) {
        val directory = accounts?.workspaces ?: return
        rememberBlocks(workspace.id, workspace.service.accessSnapshot.tree.access.blocked)
        rememberPersonalGroups(workspace.id, workspace.service.accessSnapshot.tree.access, workspace.principals)
        val changed = directory.reconcile(workspace.id, relationsOf(workspace))
        val organization = (workspace.principals as? AccountPrincipals)?.organization
        if (changed && organization != null) syncOrganizationGuests(organization)
    }

    /**
     * Each workspace's blocked users (`access_blocks`, §7a GR13), as [reconcile] last saw them: every access change and
     * every open reconciles, and the startup check ([reconcileAll]) visits every file, so the directory of
     * `GET /api/v1/workspaces` can leave out a workspace that blocked the caller without opening its file.
     */
    @OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
    private val workspaceBlocks = kotlin.concurrent.atomics.AtomicReference<Map<String, Set<UserId>>>(emptyMap())

    @OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
    private fun rememberBlocks(workspaceId: String, blocked: Set<UserId>) {
        while (true) {
            val current = workspaceBlocks.load()
            val next = if (blocked.isEmpty()) current - workspaceId else current + (workspaceId to blocked)
            if (current == next || workspaceBlocks.compareAndSet(current, next)) return
        }
    }

    /**
     * The groups each **personal** workspace names in its entries and type grants (M9.2), as [reconcile] last saw them
     * (every access change, every open, and the startup check): a change to the server organization's groups, roles or
     * blocks, or to "Members may share personal pages with groups", re-evaluates exactly the personal workspaces that
     * name one of its groups ([personalWorkspacesNaming]) without opening every personal file.
     */
    @OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
    private val personalGroupNames = kotlin.concurrent.atomics.AtomicReference<Map<String, Set<io.hiki.core.access.GroupId>>>(emptyMap())

    @OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
    private fun rememberPersonalGroups(workspaceId: String, access: io.hiki.core.access.AccessState, principals: io.hiki.server.PrincipalDirectory) {
        val named = if ((principals as? AccountPrincipals)?.isPersonal == true) {
            buildSet {
                for (entries in access.entries.values) for (subject in entries.keys) if (subject is Subject.Group) add(subject.groupId)
                for (grants in access.typeGrants.values) for (subject in grants.keys) if (subject is Subject.Group) add(subject.groupId)
            }
        } else {
            emptySet()
        }
        while (true) {
            val current = personalGroupNames.load()
            val next = if (named.isEmpty()) current - workspaceId else current + (workspaceId to named)
            if (current == next || personalGroupNames.compareAndSet(current, next)) return
        }
    }

    /** The personal workspaces whose entries or type grants name a group that [matches] (as the last reconcile saw them). */
    @OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
    internal fun personalWorkspacesNaming(matches: (io.hiki.core.access.GroupId) -> Boolean): List<String> =
        personalGroupNames.load().filterValues { named -> named.any(matches) }.keys.sorted()

    /** The personal workspaces naming any group of organization [orgId] (its groups as the roster holds them now). */
    internal fun personalWorkspacesNamingGroupsOf(orgId: OrgId): List<String> {
        val roster = accounts?.groups?.current() ?: return emptyList()
        return personalWorkspacesNaming { groupId -> roster.group(groupId)?.scope == io.hiki.core.access.GroupScope.Org(orgId) }
    }

    /** True if [userId] is blocked in [workspaceId] as far as the last reconcile knows. */
    @OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
    internal fun isBlockedIn(workspaceId: String, userId: UserId): Boolean = userId in workspaceBlocks.load()[workspaceId].orEmpty()

    /**
     * A8 "guests are tracked, not invited": the organization's `guest` rows become exactly the users listed as guests in
     * any of its workspaces who aren't its Owners, Admins or Members.
     */
    suspend fun syncOrganizationGuests(orgId: OrgId) {
        val accounts = accounts ?: return
        val roster = accounts.organizations.ensureLoaded()
        val guests = accounts.workspaces.relationsInOrganization(orgId)
            .filter { (userId, _, relation) -> relation == WorkspaceRelations.GUEST && roster.roleOf(orgId, userId)?.isMember != true }
            .map { it.first }.toSet()
        accounts.organizations.syncGuests(orgId, guests)
    }

    /**
     * An organization's roles changed (A11 `OrgRolesChanged`: a role, an added or removed member, a deleted
     * organization): every open workspace of [orgId] re-evaluates its principals in order (a fresh access snapshot:
     * devices that gained or lost something are nudged, sockets re-check their pages), and `workspace_index` is rebuilt
     * for each of its workspaces (implicit admins come and go). Closed workspaces read the roster when they open.
     */
    /**
     * §7a GR2 `GroupsChanged`: who someone is changed outside these files (a group's members, an organization block)
     * and the rosters are current. Each workspace re-evaluates in order (open ones publish a fresh snapshot: nudges,
     * purges, `lost`), its `workspace_index` rows are rebuilt, and members' sockets refetch its metadata.
     */
    suspend fun principalsChanged(workspaceIds: Collection<String>) {
        val open = registry.openWorkspaceIds()
        for (workspaceId in workspaceIds) {
            if (workspaceId in open) registry.withWorkspace(workspaceId) { it.service.refreshPrincipals() }
            registry.withWorkspace(workspaceId) { reconcile(it) }
            onMetadataChanged(workspaceId)
        }
    }

    suspend fun organizationChanged(orgId: OrgId, workspaceIds: Collection<String>? = null) {
        val accounts = accounts ?: return
        accounts.organizations.reloadRoster()
        // M9.2: the organization's roles and blocks also decide who holds its groups in personal workspaces.
        val ids = workspaceIds ?: (accounts.workspaces.ofOrganization(orgId).map { it.id } + personalWorkspacesNamingGroupsOf(orgId)).distinct()
        val open = registry.openWorkspaceIds()
        for (workspaceId in ids) {
            if (workspaceId in open) registry.withWorkspace(workspaceId) { it.service.refreshPrincipals() }
            registry.withWorkspace(workspaceId) { reconcile(it) }
            onMetadataChanged(workspaceId)
        }
        syncOrganizationGuests(orgId)
    }

    /**
     * Reconciles `workspace_index` with every registered workspace's file (A11 "startup rebuilds it when it disagrees"):
     * repairs a crash between a workspace commit and the cache update.
     *
     * M8.10 (G43): a closed workspace's access tables are read through one plain connection
     * ([WorkspaceFiles.readAccessState]) instead of opening its service (writer, readers, access index), so a server
     * with thousands of workspaces doesn't cycle them all through the registry's cap at startup. Open workspaces, files
     * at an older schema (opening migrates them) and workspaces with kept links (whose holders need visibility
     * resolution) are opened as before.
     */
    suspend fun reconcileAll() {
        val directory = accounts?.workspaces ?: return
        for (workspace in directory.allRegistered()) {
            if (reconcileClosed(workspace.id)) continue
            registry.withWorkspace(workspace.id) { open -> reconcile(open) }
        }
    }

    /** [reconcileAll]'s plain-connection path; false when the workspace must be opened instead. */
    private suspend fun reconcileClosed(workspaceId: String): Boolean {
        val accounts = accounts ?: return false
        if (registry.openOrNull(workspaceId) != null || !registry.files.exists(workspaceId)) return false
        if (accounts.links.current().keepersIn(workspaceId).isNotEmpty()) return false
        val principals = registry.principalsOf(workspaceId) ?: return true
        val access = withContext(Dispatchers.IO) { registry.files.readAccessState(workspaceId) } ?: return false
        rememberBlocks(workspaceId, access.blocked)
        rememberPersonalGroups(workspaceId, access, principals)
        val changed = accounts.workspaces.reconcile(workspaceId, relationsOf(workspaceId, access, principals, visibleTo = null))
        val organization = (principals as? AccountPrincipals)?.organization
        if (changed && organization != null) syncOrganizationGuests(organization)
        return true
    }

    /**
     * Who the file lists, as `workspace_index` relations: the owner and `access_members` are members; users with a page
     * entry above None or a type grant (without membership) are guests (A8 "guests are tracked from their grants").
     */
    internal fun relationsOf(workspace: OpenWorkspace): Map<UserId, String> =
        relationsOf(workspace.id, workspace.service.accessSnapshot.tree.access, workspace.principals) { userId ->
            workspace.service.visibilityOf(LocalPrincipals.userKey(userId.value)).levels.isNotEmpty()
        }

    /**
     * [relationsOf] from [access] and [principals]; [visibleTo] tells whether a user who kept one of the workspace's
     * links sees anything through it (null: there are no such users, see [reconcileClosed]).
     */
    private fun relationsOf(workspaceId: String, access: io.hiki.core.access.AccessState, principalDirectory: io.hiki.server.PrincipalDirectory, visibleTo: ((UserId) -> Boolean)?): Map<UserId, String> {
        val principals = principalDirectory as? AccountPrincipals
        val relations = LinkedHashMap<UserId, String>()
        for (pageEntries in access.entries.values) {
            for ((subject, level) in pageEntries) if (subject is Subject.User && level != AccessLevel.None) relations[subject.userId] = WorkspaceRelations.GUEST
        }
        for (grants in access.typeGrants.values) {
            for ((subject, grant) in grants) {
                if (subject is Subject.User && (grant.pages != AccessLevel.None || grant.schema != SchemaLevel.None)) {
                    relations[subject.userId] = WorkspaceRelations.GUEST
                }
            }
        }
        // M8.5 (A25 (45)): users who kept a link of this workspace that gives them something are its guests, unless members.
        val links = accounts?.links?.current()
        if (links != null && visibleTo != null) {
            for (userId in links.keepersIn(workspaceId)) {
                if (visibleTo(userId)) relations[userId] = WorkspaceRelations.GUEST
            }
        }
        // §7a GR2: a group's page entries and type grants make its members (usable here) guests, unless members below.
        val groupRoster = accounts?.groups?.current()
        if (principals != null && groupRoster != null) {
            val reachingGroups = LinkedHashSet<io.hiki.core.access.GroupId>()
            for (pageEntries in access.entries.values) {
                for ((subject, level) in pageEntries) if (subject is Subject.Group && level != AccessLevel.None) reachingGroups += subject.groupId
            }
            for (grants in access.typeGrants.values) {
                for ((subject, grant) in grants) {
                    if (subject is Subject.Group && (grant.pages != AccessLevel.None || grant.schema != SchemaLevel.None)) reachingGroups += subject.groupId
                }
            }
            for (groupId in reachingGroups) {
                val group = groupRoster.group(groupId) ?: continue
                if (!principals.isGroupUsable(group.scope)) continue
                for (userId in groupRoster.membersOf(groupId)) relations[userId] = WorkspaceRelations.GUEST
            }
        }
        // Members by the same rules as resolution (core resolveMembership): the owner, stored members (in an organization
        // workspace only while they are organization members), the organization's Owners and Admins (A30), and the
        // members of groups with a workspace role here (§7a GR2).
        val candidates = LinkedHashSet<UserId>(access.members.keys)
        if (principals != null && groupRoster != null) {
            for (groupId in access.groupRoles.keys) {
                val group = groupRoster.group(groupId) ?: continue
                if (principals.isGroupUsable(group.scope)) candidates += groupRoster.membersOf(groupId)
            }
        }
        principals?.owner?.let { candidates += it }
        principals?.organization?.let { orgId -> accounts?.organizations?.current()?.administratorsOf(orgId)?.let { candidates += it } }
        for (userId in candidates) {
            val organization = principals?.organization
            if (organization != null && userId in access.members && principals.orgRoleOf(userId)?.isMember != true) {
                // Someone outside the organization stored as a member (2026-11-17): the organization's guest, tracked
                // like a page grant (their row counts once they are its guest; a removed member's leftover row is
                // dropped by the clean-up command of their removal).
                relations[userId] = WorkspaceRelations.GUEST
                continue
            }
            // Without a hosted directory, stored rows decide; with one, core resolution does (M9.2: none in a personal workspace).
            val role = if (principals != null) principals.membershipOf(userId, access).role else access.members[userId]
            if (role != null) relations[userId] = WorkspaceRelations.MEMBER
        }
        relations.remove(UserId(LocalPrincipals.LOCAL_OWNER_USER))
        // §7a GR13: a blocked person has no relation here at all (the workspace leaves their list and their devices).
        if (principals != null) relations.keys.removeAll { userId -> principals.blockOf(userId, access) != null }
        return relations
    }

    /**
     * "My workspaces" (`GET /api/v1/workspaces`): members' and owners' workspaces first, then guest ones, each by name,
     * with the caller's own role. Creates the caller's personal workspace first if they have none (A9: every user gets
     * one). Local mode: the one workspace, as its Admin and owner.
     */
    suspend fun listFor(principalKey: String): WorkspacesResponse {
        if (accounts == null) {
            val id = localWorkspaceId ?: return WorkspacesResponse(emptyList())
            return WorkspacesResponse(
                listOf(WorkspaceSummary(id, localName(id), WorkspaceRelations.MEMBER, WorkspaceRole.Admin.wireName, ownedByMe = true, icon = iconOf(id))),
            )
        }
        val userId = userIdOf(principalKey) ?: return WorkspacesResponse(emptyList())
        ensurePersonal(userId)
        val roster = accounts.organizations.ensureLoaded()
        // §7a GR13: an organization that blocked the caller is as if it didn't exist for them (no directory, no name).
        val groupRoster = accounts.groups.ensureLoaded()
        // Item 14: the server's organization is the only one (development data may hold more: they are ignored).
        val myOrganizations = roster.organizationsOf(userId).filterKeys { it == roster.serverOrganizationId && !groupRoster.isOrgBlocked(it, userId) }
        val listedWorkspaces = accounts.workspaces.listedFor(userId)
        // §7a GR5: New (no `user_seen` row and not of the user's own making) and Hidden, the user's own state.
        val seen = accounts.consent.seenWorkspaces(userId)
        accounts.consent.ensureLoaded()
        val hiddenSet = accounts.consent.hiddenOf(userId)
        val workspaces = listedWorkspaces.map { listed ->
            val registered = listed.workspace
            val owned = registered.ownerKind == "user" && registered.ownerId == userId.value
            val member = listed.relation == WorkspaceDirectory.MEMBER
            val organization = registered.organizationId
            val inOrganization = organization != null && roster.roleOf(organization, userId)?.isMember == true
            // A guest an admin added to an organization workspace has a role there (2026-11-17).
            val orgGuest = organization != null && !inOrganization && roster.roleOf(organization, userId) == OrgRole.Guest
            val (role, source) = when {
                owned -> WorkspaceRole.Admin to MembershipSource.OwnerUser
                member || orgGuest -> membershipIn(registered.id, userId)
                else -> null to null
            }
            val isNew = !owned && registered.id !in seen
            // "Because you're in Engineering": asked only for New workspaces (the banner), from the open file.
            val reachedVia = if (isNew) groupRefsOf(accounts, reachedViaIn(registered.id, userId)) else emptyList()
            // Guests of an organization's workspace see it under "Shared with me" with the organization's **name** (the
            // user, 2026-11-17), never its id, access or directory.
            WorkspaceSummary(
                registered.id, registered.name,
                if (orgGuest || (role == null && member)) WorkspaceRelations.GUEST else listed.relation,
                role?.wireName, owned, registered.ownerKind,
                organizationId = if (inOrganization) organization?.value else null,
                organizationName = organization?.let(roster::nameOf),
                // Members and guests get the icon, as they get the name (the user, 2026-11-17).
                icon = iconOf(registered.id),
                roleSource = source?.wire(),
                viewOnly = role == WorkspaceRole.Viewer,
                orgAccess = if (inOrganization) registered.orgAccess?.wireName else null,
                isNew = isNew,
                hidden = hiddenSet.hidesWorkspace(registered.id),
                reachedVia = reachedVia,
            )
        }.sortedWith(compareBy<WorkspaceSummary>({ it.relation != WorkspaceRelations.MEMBER }, { it.name.lowercase() }, { it.id }))
        val memberOf = workspaces.filter { it.relation == WorkspaceRelations.MEMBER }.map { it.id }.toSet()
        val organizations = ArrayList<OrgSummary>()
        val joinable = ArrayList<WorkspaceSummary>()
        val listed = ArrayList<WorkspaceSummary>()
        for ((orgId, role) in myOrganizations) {
            if (!role.isMember) continue
            val organization = accounts.organizations.organization(orgId) ?: continue
            organizations += OrgSummary(
                orgId.value, organization.name, role.wireName,
                canCreateWorkspaces = OrgPolicy.canCreateWorkspace(role, organization.settings.membersMayCreateWorkspaces),
                administers = OrgPolicy.canAdminister(role),
                adminUrl = if (OrgPolicy.canAdminister(role)) organizationAdminPath(orgId) else null,
            )
            for (registered in accounts.workspaces.ofOrganization(orgId)) {
                val access = registered.orgAccess ?: OrgAccess.DEFAULT
                val summary = { relation: String ->
                    WorkspaceSummary(
                        registered.id, registered.name, relation, ownerKind = registered.ownerKind,
                        organizationId = orgId.value, organizationName = organization.name, orgAccess = access.wireName,
                    )
                }
                // §7a GR13: a workspace that blocked the caller doesn't exist for them in the directory either.
                if (isBlockedIn(registered.id, userId)) continue
                when (directoryListing(role, access, isIn = registered.id in memberOf)) {
                    DirectoryListing.Joinable -> joinable += summary(WorkspaceRelations.JOINABLE)
                    DirectoryListing.ListedClosed -> listed += summary(WorkspaceRelations.CLOSED)
                    DirectoryListing.Hidden, DirectoryListing.AlreadyIn -> Unit
                }
            }
        }
        return WorkspacesResponse(
            workspaces,
            organizations.sortedBy { it.name.lowercase() },
            joinable.sortedBy { it.name.lowercase() },
            listed.sortedBy { it.name.lowercase() },
        )
    }

    /**
     * The groups through which [userId] reaches [workspaceId] (§7a GR5's notice): those giving a role here, and those
     * named by an entry or a type grant here. Empty if none (or the workspace can't be opened).
     */
    private suspend fun reachedViaIn(workspaceId: String, userId: UserId): List<io.hiki.core.access.GroupId> =
        when (val use = registry.withWorkspace(workspaceId) { open ->
            val principals = open.principals as? AccountPrincipals ?: return@withWorkspace emptyList()
            val access = open.service.accessSnapshot.tree.access
            val usable = principals.groupsOf(userId, access).keys
            val named = HashSet<io.hiki.core.access.GroupId>(access.groupRoles.keys)
            for (entries in access.entries.values) for (subject in entries.keys) if (subject is io.hiki.core.access.Subject.Group) named += subject.groupId
            for (grants in access.typeGrants.values) for (subject in grants.keys) if (subject is io.hiki.core.access.Subject.Group) named += subject.groupId
            usable.filter { it in named }
        }) {
            is WorkspaceUse.Done -> use.value
            else -> emptyList()
        }

    /** [userId]'s role and its source in [workspaceId] from the file (closed workspaces are opened), or nulls. */
    private suspend fun membershipIn(workspaceId: String, userId: UserId): Pair<WorkspaceRole?, MembershipSource?> =
        when (val use = registry.withWorkspace(workspaceId) { open ->
            val principals = open.principals as? AccountPrincipals
            val membership = principals?.membershipOf(userId, open.service.accessSnapshot.tree.access)
            (membership?.role ?: open.service.visibilityOf(LocalPrincipals.userKey(userId.value)).role) to membership?.source
        }) {
            is WorkspaceUse.Done -> use.value
            else -> null to null
        }

    /**
     * `GET /api/v1/w/{id}`: [workspace]'s metadata for [principalKey], who [open] let in (a member or a guest). Guests
     * get the icon too (the user, 2026-11-17). Organizations come with M8.6 (`organizationName` null: the UI shows "Personal").
     */
    suspend fun metadataFor(workspace: OpenWorkspace, principalKey: String): WorkspaceMetadata {
        val role = workspace.service.visibilityOf(principalKey).role
        val registered = accounts?.workspaces?.registered(workspace.id)
        val principals = workspace.principals as? AccountPrincipals
        val owned = principals?.isOwner(principalKey) ?: (accounts == null)
        val userId = userIdOf(principalKey)
        val organization = registered?.organizationId
        // Guests of an organization's workspace see its name (2026-11-17), never its id or access settings.
        val inOrganization = organization != null && userId != null && principals?.orgRoleOf(userId)?.isMember == true
        val source = if (role != null && userId != null) principals?.membershipOf(userId, workspace.service.accessSnapshot.tree.access)?.source else null
        return WorkspaceMetadata(
            id = workspace.id,
            name = registered?.name ?: if (accounts == null) localName(workspace.id) else PERSONAL_WORKSPACE_NAME,
            relation = if (role != null && (organization == null || inOrganization)) WorkspaceRelations.MEMBER else WorkspaceRelations.GUEST,
            role = role?.wireName,
            ownedByMe = owned,
            ownerKind = registered?.ownerKind ?: "user",
            organizationId = if (inOrganization) organization?.value else null,
            organizationName = organization?.let { accounts?.organizations?.current()?.nameOf(it) },
            icon = iconOf(workspace.id),
            orgAccess = if (inOrganization) registered?.orgAccess?.wireName else null,
            roleSource = source?.wire() ?: if (role != null && accounts == null) MemberRoleSources.OWNER_USER else null,
            // M9.3: local mode's token holder is the workspace's Admin.
            mayAddAgents = if (accounts == null) role == WorkspaceRole.Admin else userId != null && principals?.mayAddAgents(userId, workspace.service.accessSnapshot.tree.access) == true,
        )
    }

    /** The icon reference of [workspaceId], or null if none is set (callers decide who may see it). */
    fun iconOf(workspaceId: String): WorkspaceIcon? {
        val hash = iconHash(workspaceId) ?: return null
        return WorkspaceIcon("${SyncApi.workspaceIconPath(workspaceId)}?v=$hash", hash)
    }

    /** The icon's PNG bytes and hash, or null. */
    fun iconBytes(workspaceId: String): Pair<ByteArray, String>? {
        val png = registry.files.readIcon(workspaceId) ?: return null
        return png to (iconHashes.getOrPutHash(workspaceId) { sha256(png).toHex() } ?: sha256(png).toHex())
    }

    /**
     * Stores [png] (already normalized by `normalizeImage`) as [workspaceId]'s icon; null removes it. Members following
     * the workspace on a socket get `{"workspace":{"workspaceId"}}` ([onMetadataChanged]).
     */
    fun setIcon(workspaceId: String, png: ByteArray?, hash: String?) {
        registry.files.writeIcon(workspaceId, png)
        iconHashes.put(workspaceId, hash)
        onMetadataChanged(workspaceId)
    }

    /**
     * Renames [workspaceId] (`PATCH /api/v1/w/{id}`); members following it get the metadata-changed notice. Hosted mode
     * renames the registry row; local mode (no registry) keeps its one workspace's name in `workspaces/<id>.name`
     * ([WorkspaceFiles.writeName]). False for an unknown workspace.
     */
    suspend fun rename(workspaceId: String, name: String): Boolean {
        val directory = accounts?.workspaces
        if (directory == null) {
            if (workspaceId != localWorkspaceId) return false
            registry.files.writeName(workspaceId, name)
        } else if (!directory.rename(workspaceId, name)) {
            return false
        }
        onMetadataChanged(workspaceId)
        return true
    }

    /** Local mode's workspace name: the one it was renamed to, else [PERSONAL_WORKSPACE_NAME]. */
    private fun localName(workspaceId: String): String = registry.files.readName(workspaceId) ?: PERSONAL_WORKSPACE_NAME

    /** Called after a workspace's metadata (its icon or name) changed; the module wires the socket registry in. */
    var onMetadataChanged: (String) -> Unit = {}

    /** Called after a file was renamed or deleted, with where it was (docs/files.md §6); the module wires the sockets in. */
    internal var onFilesChanged: (OpenWorkspace, io.hiki.server.files.FileFacts) -> Unit = { _, _ -> }

    /** Called after a file was kept or deleted: nobody needs to hear that it is unused (docs/files.md §5). */
    internal var onFileSettled: suspend (String, io.hiki.core.files.FileId) -> Unit = { _, _ -> }

    /**
     * Called after a user's hidden set changed (§7a GR5: principal key, the set's version, the workspace just hidden or
     * null); the module wires the socket registry in (`me.hiddenChanged`, no more nudges for a hidden workspace).
     */
    var onHiddenChanged: suspend (String, Long, String?) -> Unit = { _, _, _ -> }

    private fun iconHash(workspaceId: String): String? = iconHashes.getOrPutHash(workspaceId) {
        registry.files.readIcon(workspaceId)?.let { sha256(it).toHex() }
    }

    /** Icon hashes by workspace (this process writes every icon, so the cache is exact); null cached as "none". */
    private val iconHashes = IconHashCache()

    /** The member role of [principalKey] in open-able [workspaceId] from its file, or null (closed workspaces are opened). */
    private suspend fun roleOf(workspaceId: String, principalKey: String): String? =
        when (val use = registry.withWorkspace(workspaceId) { it.service.visibilityOf(principalKey).role }) {
            is WorkspaceUse.Done -> use.value?.wireName
            else -> null
        }

    private suspend fun ensurePersonal(userId: UserId) {
        val directory = accounts?.workspaces ?: return
        if (directory.ownedBy(userId).isNotEmpty()) return
        // guest-accounts.md §6: a guest account never gets a personal workspace.
        if (accounts.guests.isGuest(userId)) return
        creation.withLock {
            if (directory.ownedBy(userId).isEmpty()) createPersonalLocked(directory, userId, PERSONAL_WORKSPACE_NAME)
        }
    }

    private suspend fun createPersonalLocked(directory: WorkspaceDirectory, userId: UserId, name: String): String {
        val workspaceId = newUuidV7()
        registry.createFile(workspaceId)
        directory.registerPersonal(workspaceId, name, userId)
        // §7a GR5 (G-GR4): a workspace the user made themselves is never "New".
        accounts?.consent?.markSeen(userId, ConsentDirectory.KIND_WORKSPACE, workspaceId)
        return workspaceId
    }

    /**
     * Creates an organization workspace of [orgId] named [name] with [access] for [principalKey] (A9, A32: Owners and
     * Admins; Members when the organization lets members create workspaces). A Member who creates one becomes its
     * Admin (a stored member row); Owners and Admins are its Admins implicitly. Returns the registry row, or the refusal.
     */
    suspend fun createForOrganization(principalKey: String, orgId: OrgId, name: String, access: OrgAccess): OrganizationWorkspaceCreation {
        val accounts = accounts ?: return OrganizationWorkspaceCreation.NotFound
        val userId = userIdOf(principalKey) ?: return OrganizationWorkspaceCreation.NotFound
        val organization = accounts.organizations.organization(orgId) ?: return OrganizationWorkspaceCreation.NotFound
        val role = accounts.organizations.ensureLoaded().roleOf(orgId, userId)
        if (role?.isMember != true || accounts.groups.ensureLoaded().isOrgBlocked(orgId, userId)) return OrganizationWorkspaceCreation.NotFound
        if (!OrgPolicy.canCreateWorkspace(role, organization.settings.membersMayCreateWorkspaces)) return OrganizationWorkspaceCreation.NotAllowed
        val workspaceId = creation.withLock {
            if (accounts.workspaces.ofOrganization(orgId).size >= MAX_ORGANIZATION_WORKSPACES) return@withLock null
            val id = newUuidV7()
            registry.createFile(id)
            accounts.workspaces.registerOrganization(id, name, orgId, access)
            id
        } ?: return OrganizationWorkspaceCreation.TooMany
        registry.withWorkspace(workspaceId) { open ->
            if (!role.administers) open.service.applyAccessCommand(principalKey, AccessCommand.SetMember(userId, WorkspaceRole.Admin), preAuthorized = true)
            reconcile(open)
        }
        accounts.organizations.audit(orgId, io.hiki.server.accounts.Actor.Person(userId, null), "workspace.created", "workspace", workspaceId, workspaceId, mapOf("orgAccess" to access.wireName))
        accounts.consent.markSeen(userId, ConsentDirectory.KIND_WORKSPACE, workspaceId)
        val registered = accounts.workspaces.registered(workspaceId) ?: return OrganizationWorkspaceCreation.NotFound
        return OrganizationWorkspaceCreation.Created(registered)
    }

    /**
     * Joins Open organization workspace [workspaceId] with its join role (A9; the switcher's "Browse <org> workspaces").
     * Closed ones answer [JoinResult.NeedsInvitation]; Private ones, workspaces of organizations the caller isn't a
     * member of, and unknown ids answer [JoinResult.NotFound], identical to a workspace that doesn't exist.
     */
    suspend fun join(principalKey: String, workspaceId: String): JoinResult {
        val accounts = accounts ?: return JoinResult.NotFound
        val userId = userIdOf(principalKey) ?: return JoinResult.NotFound
        val registered = accounts.workspaces.registered(workspaceId) ?: return JoinResult.NotFound
        val orgId = registered.organizationId ?: return JoinResult.NotFound
        // §7a GR13: blocked from the organization, or from this workspace: as if it didn't exist (404, never "blocked").
        if (accounts.groups.ensureLoaded().isOrgBlocked(orgId, userId)) return JoinResult.NotFound
        val blockedHere = (registry.withWorkspace(workspaceId) { open -> userId in open.service.accessSnapshot.tree.access.blocked } as? WorkspaceUse.Done)?.value == true
        if (blockedHere) return JoinResult.NotFound
        val role = accounts.organizations.ensureLoaded().roleOf(orgId, userId)
        val alreadyIn = accounts.workspaces.isListed(userId, workspaceId) &&
            accounts.workspaces.listedFor(userId).any { it.workspace.id == workspaceId && it.relation == WorkspaceDirectory.MEMBER }
        return when (directoryListing(role, registered.orgAccess ?: OrgAccess.DEFAULT, alreadyIn)) {
            DirectoryListing.Hidden -> JoinResult.NotFound
            DirectoryListing.ListedClosed -> JoinResult.NeedsInvitation
            DirectoryListing.AlreadyIn -> JoinResult.Joined(registered)
            DirectoryListing.Joinable -> {
                val use = registry.withWorkspace(workspaceId) { open ->
                    open.service.applyAccessCommand(principalKey, AccessCommand.SetMember(userId, registered.joinRole), preAuthorized = true)
                    reconcile(open)
                }
                if (use !is WorkspaceUse.Done) return JoinResult.NotFound
                // §7a GR5 (G-GR4): joining is the user's own act, so it is never "New".
                accounts.consent.markSeen(userId, ConsentDirectory.KIND_WORKSPACE, workspaceId)
                accounts.organizations.audit(orgId, io.hiki.server.accounts.Actor.Person(userId, null), "workspace.joined", "workspace", workspaceId, workspaceId, mapOf("role" to registered.joinRole.wireName))
                JoinResult.Joined(registered)
            }
        }
    }

    /**
     * Leaves [workspace] (A9 "Leave"): a stored member's row is removed; the personal workspace's owner and implicit
     * organization admins can't leave (false). Page grants stay (they may remain a guest).
     */
    suspend fun leave(workspace: OpenWorkspace, principalKey: String): Boolean {
        val userId = userIdOf(principalKey) ?: return false
        val principals = workspace.principals as? AccountPrincipals ?: return false
        val membership = principals.membershipOf(userId, workspace.service.accessSnapshot.tree.access)
        if (membership.source != MembershipSource.Direct) return false
        val result = workspace.service.applyAccessCommand(principalKey, AccessCommand.RemoveMember(userId), preAuthorized = true)
        if (result != AccessCommandResult.Applied) return false
        reconcile(workspace)
        return true
    }

    /**
     * Applies [command] in organization workspace [workspaceId] on behalf of an organization admin's action (A32:
     * removing a guest or a member from the organization), authorized by the caller; then rebuilds the index.
     */
    suspend fun applyForOrganization(workspaceId: String, actorKey: String, command: AccessCommand): Boolean =
        registry.withWorkspace(workspaceId) { open ->
            val result = open.service.applyAccessCommand(actorKey, command, preAuthorized = true)
            reconcile(open)
            result == AccessCommandResult.Applied
        } is WorkspaceUse.Done

    /** Every organization workspace's numbers for its admins (A32 "Workspaces"): members and guests from the index. */
    suspend fun organizationWorkspaceCounts(orgId: OrgId): Map<String, Pair<Int, Int>> {
        val accounts = accounts ?: return emptyMap()
        return accounts.workspaces.relationsInOrganization(orgId).groupBy { it.second }.mapValues { (_, rows) ->
            rows.count { it.third == WorkspaceRelations.MEMBER } to rows.count { it.third == WorkspaceRelations.GUEST }
        }
    }

    companion object {
        /** A page-access audit event's `subject` (ids only: never a name). */
        internal fun auditSubjectOf(subject: Subject): String = when (subject) {
            is Subject.User -> "user:${subject.userId.value}"
            is Subject.Link -> "link:${subject.linkId.value}"
            is Subject.OrgMembers -> "orgMembers"
            Subject.WorkspaceMembers -> "workspaceMembers"
            is Subject.Group -> "group:${subject.groupId.value}"
            is Subject.Agent -> "agent:${subject.agentId.value}"
            Subject.Agents -> "agents"
        }

        /** A page-access audit event's `from` / `to`: the level's name, or `inherited` for no entry. */
        internal fun auditLevelOf(level: AccessLevel?): String = level?.name?.lowercase() ?: "inherited"

        /** At most this many live workspaces per organization (A35's DoS limits). */

        const val MAX_ORGANIZATION_WORKSPACES: Int = 200

        /**
         * Where an organization's Owners and Admins administer it: the one admin area (M9.7, ui-admin-merged.md: no
         * scope switcher, the account decides the sections). [orgId] stays in the signature for the wire's `adminUrl`.
         */
        @Suppress("UNUSED_PARAMETER")
        fun organizationAdminPath(orgId: OrgId): String = "/admin"

        /** The link id of an `l:<id>` principal key (an anonymous link holder), else null. */
        fun linkIdOf(principalKey: String): io.hiki.core.access.LinkId? =
            principalKey.takeIf { it.startsWith(LocalPrincipals.LINK_PREFIX) && it.length > LocalPrincipals.LINK_PREFIX.length }
                ?.let { io.hiki.core.access.LinkId(it.removePrefix(LocalPrincipals.LINK_PREFIX)) }

        /** The user id of a `u:<id>` principal key; null for link keys and the local owner. */
        fun userIdOf(principalKey: String): UserId? {
            if (principalKey == LOCAL_OWNER_PRINCIPAL || !principalKey.startsWith(LocalPrincipals.USER_PREFIX)) return null
            return UserId(principalKey.removePrefix(LocalPrincipals.USER_PREFIX)).takeIf { it.value.isNotEmpty() }
        }

        /** Hosted mode's catalog: `accounts.db`'s live registry rows; personal workspaces resolve their owner as Admin. */
        fun hostedCatalog(accounts: Accounts): WorkspaceCatalog = WorkspaceCatalog { workspaceId ->
            val registered = accounts.workspaces.registered(workspaceId) ?: return@WorkspaceCatalog null
            val organizations = accounts.organizations
            organizations.ensureLoaded()
            accounts.links.ensureLoaded()
            accounts.groups.ensureLoaded()
            accounts.consent.ensureLoaded()
            accounts.agents.ensureLoaded()
            accounts.guests.ensureLoaded()
            AccountPrincipals(
                owner = if (registered.ownerKind == "user") UserId(registered.ownerId) else null,
                organization = registered.organizationId,
                orgRoles = organizations::roleOf,
                workspaceId = workspaceId,
                links = accounts.links::current,
                clock = accounts.clock,
                groups = accounts.groups::current,
                hiddenPages = { userId, workspace -> accounts.consent.hiddenOf(userId).pagesIn(workspace) },
                serverOrganization = { organizations.current().serverOrganizationId },
                agents = accounts.agents::current,
                guestAccounts = accounts.guests::current,
            )
        }

        /** Local mode's catalog: exactly [workspaceId], with the token's owner as Admin. */
        fun localCatalog(workspaceId: String, principals: PrincipalDirectory = PrincipalDirectory.LOCAL): WorkspaceCatalog =
            WorkspaceCatalog { id -> if (id == workspaceId) principals else null }
    }
}

/** A copy-on-write map of icon hashes; a cached null means "no icon". */
@OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
private class IconHashCache {
    private val entries = kotlin.concurrent.atomics.AtomicReference<Map<String, String?>>(emptyMap())

    fun getOrPutHash(workspaceId: String, compute: () -> String?): String? {
        val current = entries.load()
        if (workspaceId in current) return current[workspaceId]
        val hash = compute()
        put(workspaceId, hash)
        return hash
    }

    fun put(workspaceId: String, hash: String?) {
        while (true) {
            val current = entries.load()
            if (entries.compareAndSet(current, current + (workspaceId to hash))) return
        }
    }
}

/** The wire name of a membership source ([MemberRoleSources]). */
internal fun MembershipSource.wire(): String = when (this) {
    MembershipSource.OwnerUser -> MemberRoleSources.OWNER_USER
    MembershipSource.Direct -> MemberRoleSources.DIRECT
    MembershipSource.OrgAdmin -> MemberRoleSources.ORG_ADMIN
    MembershipSource.Group -> MemberRoleSources.GROUP
}

/** The answer of [Workspaces.createForOrganization]. */
sealed interface OrganizationWorkspaceCreation {
    data class Created(val workspace: RegisteredWorkspace) : OrganizationWorkspaceCreation

    /** Not an organization member (or no such organization): 404. */
    data object NotFound : OrganizationWorkspaceCreation

    /** A Member while members may not create workspaces: 403 `readOnly` + `cannotCreateWorkspaces`. */
    data object NotAllowed : OrganizationWorkspaceCreation

    /** [Workspaces.MAX_ORGANIZATION_WORKSPACES] reached: 409 `notPossible`. */
    data object TooMany : OrganizationWorkspaceCreation
}

/** The answer of [Workspaces.join]. */
sealed interface JoinResult {
    data class Joined(val workspace: RegisteredWorkspace) : JoinResult

    /** A Closed workspace: an admin adds people (403 `readOnly` + `needsInvitation`). */
    data object NeedsInvitation : JoinResult

    /** Private, not an organization member, unknown: 404, identical to a missing workspace. */
    data object NotFound : JoinResult
}
