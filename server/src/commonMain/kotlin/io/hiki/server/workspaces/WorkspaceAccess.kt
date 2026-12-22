package io.hiki.server.workspaces

import io.hiki.core.access.AccessCommand
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.GroupId
import io.hiki.core.access.GroupScope
import io.hiki.core.access.MembershipInputs
import io.hiki.core.access.OrgId
import io.hiki.core.access.OrgRole
import io.hiki.core.access.PrincipalFacts
import io.hiki.core.access.SchemaLevel
import io.hiki.core.access.Subject
import io.hiki.core.access.UserId
import io.hiki.core.access.WorkspaceRole
import io.hiki.core.access.resolveAll
import io.hiki.core.accounts.AccessHoldersResponse
import io.hiki.core.accounts.AccessPreviewResponse
import io.hiki.core.accounts.AddToWorkspaceRequest
import io.hiki.core.accounts.GroupRefusals
import io.hiki.core.accounts.HolderGroup
import io.hiki.core.accounts.HolderPage
import io.hiki.core.accounts.HolderPerson
import io.hiki.core.accounts.MayAddAgentsResponse
import io.hiki.core.accounts.MayAddAgentsSources
import io.hiki.core.accounts.SubjectKinds
import io.hiki.core.accounts.WorkspaceAccessChange
import io.hiki.core.accounts.WorkspaceAccessLimits
import io.hiki.core.model.PageId
import io.hiki.core.model.isValidUuid
import io.hiki.core.sync.FeedScopeKind
import io.hiki.core.sync.ScopeLevel
import io.hiki.core.sync.wireName
import io.hiki.core.sync.workspaceRoleOfWire
import io.hiki.server.AccessCommandResult
import io.hiki.server.AccountPrincipals
import io.hiki.server.LocalPrincipals
import io.hiki.server.accounts.Accounts
import io.hiki.server.accounts.Actor
import io.hiki.server.accounts.UserStatus

/**
 * **M9.2 and M9.3** (docs/accounts.md "Decided by the user, 2026-11-19", items 15–18; ui-agents.md §1, §2): the one Add
 * for people and groups with a role and "May add agents" and its Undo, the "May add agents" switches, and the personal
 * workspace's "Who has access". Every check is here; [workspaceAccessRoutes] only parses and answers.
 *
 * Personal workspaces (owner kind `user`) give no role and no "May add agents" to anyone but their owner (accounts.md
 * 15): every role-giving action here answers `notPossible` + [GroupRefusals.PERSONAL_WORKSPACE] there. Resolution
 * ignores old stored rows anyway (core `resolveMembership`).
 */
class WorkspaceAccess(
    private val workspaces: Workspaces,
    private val accounts: Accounts,
    private val organizations: Organizations,
    private val groups: Groups,
) {
    /** The caller's standing in [open]: their role (null: not a member) and the hosted directory. */
    private fun principalsOf(open: OpenWorkspace): AccountPrincipals? = open.principals as? AccountPrincipals

    /** The workspace Admin check shared by the actions: NotFound for non-members, then personal, then Admin. */
    private fun adminCheck(open: OpenWorkspace, principalKey: String, personalRefused: Boolean = true): OrgResult<AccountPrincipals> {
        val role = open.service.visibilityOf(principalKey).role ?: return OrgResult.NotFound
        val principals = principalsOf(open) ?: return OrgResult.NotFound
        if (personalRefused && principals.isPersonal) return OrgResult.NotPossible(GroupRefusals.PERSONAL_WORKSPACE)
        if (role != WorkspaceRole.Admin) return OrgResult.Refused("needsWorkspaceAdmin")
        return OrgResult.Done(principals)
    }

    // ---- The plan of an Add or a Set ----

    /** One person or group resolved for a change: who, what they have now, what they get. */
    private class Planned(val change: WorkspaceAccessChange, val subject: Subject, val previous: WorkspaceAccessChange)

    private class Plan(
        val commands: List<AccessCommand>,
        val planned: List<Planned>,
        /** People outside the organization who get a stored row or a switch: they become its guests (or Members). */
        val outsiders: List<UserId>,
        val skipped: List<String>,
    )

    private fun roleOf(wire: String?): WorkspaceRole? = workspaceRoleOfWire(wire)?.takeIf { it == WorkspaceRole.Admin || it == WorkspaceRole.Editor || it == WorkspaceRole.Viewer }

    /**
     * Resolves [changes] in [open] into the commands that reach exactly that state, in order (per subject: the role,
     * then the switch; `RemoveMember` clears the person's switch, so it comes first). Unknown people (not active),
     * groups not usable here, and malformed ids are NotFound; the owner and implicit Admins are skipped.
     */
    private suspend fun planOf(open: OpenWorkspace, principals: AccountPrincipals, changes: List<WorkspaceAccessChange>): OrgResult<Plan> {
        if (changes.isEmpty() || changes.size > WorkspaceAccessLimits.MAX_SUBJECTS_PER_ADD) return OrgResult.NotPossible("invalidRequest")
        if (changes.map { it.kind to it.id }.toSet().size != changes.size) return OrgResult.NotPossible("invalidRequest")
        val access = open.service.accessSnapshot.tree.access
        val roster = accounts.groups.ensureLoaded()
        val commands = ArrayList<AccessCommand>()
        val planned = ArrayList<Planned>()
        val outsiders = ArrayList<UserId>()
        val skipped = ArrayList<String>()
        for (change in changes) {
            if (change.role != null && roleOf(change.role) == null) return OrgResult.NotPossible("invalidRole")
            val role = roleOf(change.role)
            when (change.kind) {
                SubjectKinds.USER -> {
                    val userId = change.id.takeIf(::isValidUuid)?.let(::UserId) ?: return OrgResult.NotFound
                    if (accounts.user(userId)?.status != UserStatus.Active) return OrgResult.NotFound
                    if (userId == principals.owner || principals.orgRoleOf(userId)?.administers == true) {
                        skipped += userId.value
                        continue
                    }
                    val subject = Subject.User(userId)
                    val previousRole = access.members[userId]
                    val previousFlag = subject in access.mayAddAgents
                    val previous = WorkspaceAccessChange(SubjectKinds.USER, userId.value, previousRole?.wireName, previousFlag)
                    val organization = principals.organization
                    if (organization != null && principals.orgRoleOf(userId)?.isMember != true && (role != null || change.mayAddAgents)) outsiders += userId
                    var flagNow = previousFlag
                    if (role != null && role != previousRole) commands += AccessCommand.SetMember(userId, role)
                    if (role == null && previousRole != null) {
                        commands += AccessCommand.RemoveMember(userId)
                        flagNow = false
                    }
                    // An Admin's switch is static ("Always, as an admin"): left as stored.
                    if (role != WorkspaceRole.Admin && change.mayAddAgents != flagNow) commands += AccessCommand.SetMayAddAgents(subject, change.mayAddAgents)
                    planned += Planned(change.copy(id = userId.value, role = role?.wireName), subject, previous)
                }
                SubjectKinds.GROUP -> {
                    val groupId = change.id.takeIf(::isValidUuid)?.let(::GroupId) ?: return OrgResult.NotFound
                    val group = roster.group(groupId) ?: return OrgResult.NotFound
                    if (!principals.isGroupUsable(group.scope)) return OrgResult.NotFound
                    val subject = Subject.Group(groupId)
                    val previousRole = access.groupRoles[groupId]
                    val previousFlag = subject in access.mayAddAgents
                    if (role != previousRole) commands += AccessCommand.SetGroupRole(groupId, role)
                    if (role != WorkspaceRole.Admin && change.mayAddAgents != previousFlag) commands += AccessCommand.SetMayAddAgents(subject, change.mayAddAgents)
                    planned += Planned(change.copy(role = role?.wireName), subject, WorkspaceAccessChange(SubjectKinds.GROUP, groupId.value, previousRole?.wireName, previousFlag))
                }
                else -> return OrgResult.NotPossible("invalidRequest")
            }
        }
        return OrgResult.Done(Plan(commands, planned, outsiders, skipped))
    }

    private fun changesOf(request: AddToWorkspaceRequest): List<WorkspaceAccessChange> =
        request.people.map { WorkspaceAccessChange(SubjectKinds.USER, it, request.role, request.mayAddAgents) } +
            request.groups.map { WorkspaceAccessChange(SubjectKinds.GROUP, it, request.role, request.mayAddAgents) }

    /** The result of an Add or a Set: what each subject has now, the Undo, and who was skipped. */
    class Outcome(val applied: List<WorkspaceAccessChange>, val undo: List<WorkspaceAccessChange>, val skipped: List<String>)

    /**
     * `POST /api/v1/w/{id}/members/add` (workspace Admins of a shared workspace): [AddToWorkspaceRequest] applied as one
     * batch through the writer (G-SH3's mechanism: progressive authorization, one transaction, one snapshot). People
     * outside the organization first become its guests, as `POST …/members`; if the batch is refused, fresh guest rows
     * go again.
     */
    suspend fun add(open: OpenWorkspace, principalKey: String, actor: Actor.Person, request: AddToWorkspaceRequest): OrgResult<Outcome> {
        if (request.role != null && roleOf(request.role) == null) return OrgResult.NotPossible("invalidRole")
        val principals = when (val check = adminCheck(open, principalKey)) {
            is OrgResult.Done -> check.value
            else -> return check.failure()
        }
        val plan = when (val planned = planOf(open, principals, changesOf(request))) {
            is OrgResult.Done -> planned.value
            else -> return planned.failure()
        }
        val orgId = principals.organization
        val newGuests = ArrayList<UserId>()
        if (orgId != null && plan.outsiders.isNotEmpty()) {
            val organization = accounts.organizations.organization(orgId) ?: return OrgResult.NotFound
            if (!organization.settings.allowGuests) return OrgResult.Refused("guestsNotAllowed")
            for (userId in plan.outsiders) {
                // The guest rows first, so the stored role counts from the command on (as `admitToWorkspace`).
                if (accounts.organizations.roleOf(orgId, userId) == null) {
                    accounts.organizations.setRole(orgId, userId, OrgRole.Guest, actor)
                    newGuests += userId
                }
            }
            if (newGuests.isNotEmpty()) open.service.refreshPrincipals()
        }
        val result = if (plan.commands.isEmpty()) AccessCommandResult.Applied else workspaces.applyAccessCommands(open, principalKey, plan.commands)
        if (result is AccessCommandResult.Refused) {
            if (orgId != null && newGuests.isNotEmpty()) workspaces.syncOrganizationGuests(orgId)
            return OrgResult.Refused(result.reason.name.replaceFirstChar { it.lowercase() })
        }
        workspaces.reconcile(open)
        auditPlan(open, principals, actor, plan, via = "add")
        return OrgResult.Done(Outcome(plan.planned.map { it.change }, plan.planned.map { it.previous }, plan.skipped))
    }

    /**
     * `POST /api/v1/w/{id}/members/set` (workspace Admins of a shared workspace): exactly these roles and switches as
     * one batch (the Add's Undo). Nobody is admitted here: someone outside the organization who isn't its guest (or
     * Member) can't be given a role or switch (404).
     */
    suspend fun set(open: OpenWorkspace, principalKey: String, actor: Actor.Person, changes: List<WorkspaceAccessChange>): OrgResult<Outcome> {
        val principals = when (val check = adminCheck(open, principalKey)) {
            is OrgResult.Done -> check.value
            else -> return check.failure()
        }
        val plan = when (val planned = planOf(open, principals, changes)) {
            is OrgResult.Done -> planned.value
            else -> return planned.failure()
        }
        if (principals.organization != null && plan.outsiders.any { principals.orgRoleOf(it) == null }) return OrgResult.NotFound
        val result = if (plan.commands.isEmpty()) AccessCommandResult.Applied else workspaces.applyAccessCommands(open, principalKey, plan.commands)
        if (result is AccessCommandResult.Refused) return OrgResult.Refused(result.reason.name.replaceFirstChar { it.lowercase() })
        principals.organization?.let { workspaces.syncOrganizationGuests(it) }
        auditPlan(open, principals, actor, plan, via = "set")
        return OrgResult.Done(Outcome(plan.planned.map { it.change }, plan.planned.map { it.previous }, plan.skipped))
    }

    /** Audits what a plan changed: `workspace.memberAdded` / `workspace.memberRoleChanged`, `group.roleSet`, `workspace.mayAddAgentsSet`. */
    private suspend fun auditPlan(open: OpenWorkspace, principals: AccountPrincipals, actor: Actor.Person, plan: Plan, via: String) {
        val orgId = principals.organization
        for (item in plan.planned) {
            val change = item.change
            val previous = item.previous
            if (change.role != previous.role) {
                when (val subject = item.subject) {
                    is Subject.User -> {
                        val action = if (previous.role == null) "workspace.memberAdded" else "workspace.memberRoleChanged"
                        val organizationRole = orgId?.let { accounts.organizations.roleOf(it, subject.userId) }
                        val detail = mapOf(
                            "role" to (change.role ?: "none"), "from" to (previous.role ?: "none"), "via" to via,
                            "as" to if (orgId == null || organizationRole?.isMember == true) "member" else "guest",
                        )
                        accounts.organizations.audit(orgId, actor, action, "user", subject.userId.value, open.id, detail)
                    }
                    is Subject.Group -> accounts.organizations.audit(orgId, actor, "group.roleSet", "group", subject.groupId.value, open.id, mapOf("role" to (change.role ?: "none"), "via" to via))
                    else -> Unit
                }
            }
            val flagChanged = plan.commands.any { it is AccessCommand.SetMayAddAgents && it.subject == item.subject }
            if (flagChanged) auditFlag(open, orgId, actor, item.subject, change.mayAddAgents)
        }
    }

    private suspend fun auditFlag(open: OpenWorkspace, orgId: OrgId?, actor: Actor.Person, subject: Subject, allowed: Boolean) {
        val (kind, id) = when (subject) {
            is Subject.User -> "user" to subject.userId.value
            is Subject.Group -> "group" to subject.groupId.value
            else -> return
        }
        accounts.organizations.audit(orgId, actor, "workspace.mayAddAgentsSet", kind, id, open.id, mapOf("allowed" to allowed.toString()))
    }

    // ---- Previews (What changes) ----

    /** `POST …/members/add/preview`: what [request] would change (counted within the caller's view). */
    suspend fun previewAdd(open: OpenWorkspace, principalKey: String, request: AddToWorkspaceRequest): OrgResult<AccessPreviewResponse> {
        if (request.role != null && roleOf(request.role) == null) return OrgResult.NotPossible("invalidRole")
        return preview(open, principalKey, changesOf(request), admitsOutsiders = true)
    }

    /** `POST …/members/set/preview`: what setting [changes] (an Undo) would change. */
    suspend fun previewSet(open: OpenWorkspace, principalKey: String, changes: List<WorkspaceAccessChange>): OrgResult<AccessPreviewResponse> =
        preview(open, principalKey, changes, admitsOutsiders = false)

    private suspend fun preview(open: OpenWorkspace, principalKey: String, changes: List<WorkspaceAccessChange>, admitsOutsiders: Boolean): OrgResult<AccessPreviewResponse> {
        val principals = when (val check = adminCheck(open, principalKey)) {
            is OrgResult.Done -> check.value
            else -> return check.failure()
        }
        val plan = when (val planned = planOf(open, principals, changes)) {
            is OrgResult.Done -> planned.value
            else -> return planned.failure()
        }
        val callerId = Workspaces.userIdOf(principalKey) ?: return OrgResult.NotFound
        val tree = open.service.accessSnapshot.tree
        val roster = accounts.groups.current()
        val affected = LinkedHashSet<UserId>()
        for (item in plan.planned) {
            when (val subject = item.subject) {
                is Subject.User -> affected += subject.userId
                is Subject.Group -> affected += roster.membersOf(subject.groupId)
                else -> Unit
            }
        }
        val bounded = affected.take(MAX_AFFECTED)
        // An outsider the Add would admit counts as the organization's guest (their stored role counts then).
        fun inputsOf(userId: UserId): MembershipInputs {
            val inputs = principals.inputsOf(userId, tree.access, tree.settings)
            return if (admitsOutsiders && userId in plan.outsiders && inputs.orgRole == null) inputs.copy(orgRole = OrgRole.Guest) else inputs
        }
        val actor = principals.inputsOf(callerId, tree.access, tree.settings)
        if (plan.commands.isEmpty()) {
            val you = io.hiki.core.accounts.AccessImpactRow(io.hiki.core.accounts.SubjectRef(SubjectKinds.USER, callerId.value), accounts.user(callerId)?.displayName ?: "", you = true)
            return OrgResult.Done(AccessPreviewResponse(you = you, changes = emptyList(), unchanged = emptyList(), lowersOwnAccess = false, losesOwnShareRight = false))
        }
        val preview = io.hiki.core.access.previewMembershipChanges(plan.commands, actor, tree, bounded.map(::inputsOf))
        val refusal = (preview.verdict as? io.hiki.core.access.CommandVerdict.Refused)?.reason?.name?.replaceFirstChar { it.lowercase() }
        return OrgResult.Done(groups.previewRowsOf(preview, callerId, bounded, refusal))
    }

    // ---- May add agents ----

    /**
     * `PUT /api/v1/w/{id}/members/{userId}/may-add-agents` and `…/members/groups/{groupId}/may-add-agents` (workspace
     * Admins of a shared workspace): one person's or group's switch. A person must be in the workspace (a stored role or
     * the organization's member or guest) and active; a group must be usable here. Admins: `notPossible` +
     * [GroupRefusals.ADMINS_ALWAYS]. Audited `workspace.mayAddAgentsSet`.
     */
    suspend fun setMayAddAgents(open: OpenWorkspace, principalKey: String, actor: Actor.Person, subject: Subject, allowed: Boolean): OrgResult<MayAddAgentsResponse> {
        val principals = when (val check = adminCheck(open, principalKey)) {
            is OrgResult.Done -> check.value
            else -> return check.failure()
        }
        val access = open.service.accessSnapshot.tree.access
        when (subject) {
            is Subject.User -> {
                if (accounts.user(subject.userId)?.status != UserStatus.Active) return OrgResult.NotFound
                val organization = principals.organization
                if (organization != null && principals.orgRoleOf(subject.userId) == null) return OrgResult.NotFound
                if (principals.membershipOf(subject.userId, access).role == WorkspaceRole.Admin) return OrgResult.NotPossible(GroupRefusals.ADMINS_ALWAYS)
            }
            is Subject.Group -> {
                val group = accounts.groups.ensureLoaded().group(subject.groupId) ?: return OrgResult.NotFound
                if (!principals.isGroupUsable(group.scope)) return OrgResult.NotFound
            }
            else -> return OrgResult.NotFound
        }
        if ((subject in access.mayAddAgents) != allowed) {
            when (val result = workspaces.applyAccessCommand(open, principalKey, AccessCommand.SetMayAddAgents(subject, allowed))) {
                AccessCommandResult.Applied -> auditFlag(open, principals.organization, actor, subject, allowed)
                is AccessCommandResult.Refused -> return OrgResult.Refused(result.reason.name.replaceFirstChar { it.lowercase() })
            }
        }
        val now = open.service.accessSnapshot.tree.access
        return OrgResult.Done(
            when (subject) {
                is Subject.User -> responseOf(principals, subject.userId, now)
                else -> MayAddAgentsResponse(allowed, if (allowed) MayAddAgentsSources.DIRECT else null)
            },
        )
    }

    /** The "May add agents" state of [userId] here. */
    internal fun responseOf(principals: AccountPrincipals, userId: UserId, access: io.hiki.core.access.AccessState): MayAddAgentsResponse {
        val membership = principals.membershipOf(userId, access)
        return when {
            membership.blocked != null -> MayAddAgentsResponse(false, reason = "blocked")
            membership.mayAddAgents -> MayAddAgentsResponse(true, sourceOf(membership))
            else -> MayAddAgentsResponse(false, reason = "noPermission")
        }
    }

    /** `GET /api/v1/w/{id}/agents/permission`: may the caller add agents here? Members and guests (anyone listed). */
    fun myPermission(open: OpenWorkspace, principalKey: String): OrgResult<MayAddAgentsResponse> {
        val principals = principalsOf(open) ?: return OrgResult.NotFound
        val userId = Workspaces.userIdOf(principalKey) ?: return OrgResult.NotFound
        return OrgResult.Done(responseOf(principals, userId, open.service.accessSnapshot.tree.access))
    }

    // ---- Who has access ----

    /**
     * `GET /api/v1/w/{id}/access/holders` (workspace Admins; in a personal workspace its owner): the people and groups
     * with access to any page here, with page counts (ui-agents.md §2). People: everyone a page entry or type grant
     * reaches (directly or through a usable group) other than the owner and the implicit Admins, counted with their real
     * visibility (the feed's). Groups: this workspace's own groups (always listed, the personal groups) and the server's
     * groups named here, counted with the group's subject alone. Agents (M9.4): those named here, with their real
     * levels (their own grants, the Agents rows, their owner's cap).
     */
    suspend fun holders(open: OpenWorkspace, principalKey: String): OrgResult<AccessHoldersResponse> {
        val principals = when (val check = adminCheck(open, principalKey, personalRefused = false)) {
            is OrgResult.Done -> check.value
            else -> return check.failure()
        }
        val tree = open.service.accessSnapshot.tree
        val access = tree.access
        val roster = accounts.groups.ensureLoaded()
        val named = LinkedHashSet<GroupId>()
        val namedUsers = LinkedHashSet<UserId>()
        for (entries in access.entries.values) {
            for ((subject, level) in entries) {
                if (level == AccessLevel.None) continue
                when (subject) {
                    is Subject.Group -> named += subject.groupId
                    is Subject.User -> namedUsers += subject.userId
                    else -> Unit
                }
            }
        }
        for (grants in access.typeGrants.values) {
            for ((subject, grant) in grants) {
                if (grant.pages == AccessLevel.None && grant.schema == SchemaLevel.None) continue
                if (subject is Subject.Group) named += subject.groupId
                if (subject is Subject.User) namedUsers += subject.userId
            }
        }
        val usableNamed = named.filter { groupId -> roster.group(groupId)?.let { principals.isGroupUsable(it.scope) } == true }
        val candidates = LinkedHashSet<UserId>(namedUsers)
        for (groupId in usableNamed) candidates += roster.membersOf(groupId)
        candidates -= setOfNotNull(principals.owner)
        val serverOrg = principals.organization ?: accounts.organizations.serverOrganizationId()
        val titles = open.service.pageFacts(tree.pageIds())
        fun pagesOf(levels: Map<PageId, String>, subjects: Set<Subject>): List<HolderPage> = levels.map { (pageId, level) ->
            HolderPage(pageId.value, titles[pageId]?.first?.takeIf { it.isNotEmpty() }, level, explicit = tree.entries(pageId).keys.any { it in subjects })
        }.sortedWith(compareBy({ it.title?.lowercase() ?: "" }, { it.pageId }))
        val people = ArrayList<HolderPerson>()
        for (userId in candidates) {
            if (principals.orgRoleOf(userId)?.administers == true) continue
            val user = accounts.user(userId)?.takeIf { it.status == UserStatus.Active } ?: continue
            val visibility = open.service.visibilityOf(LocalPrincipals.userKey(userId.value))
            val levels = visibility.levels.filterKeys { it.kind == FeedScopeKind.Page }.mapKeys { PageId(it.key.id) }
            if (levels.isEmpty()) continue
            val groupsHere = principals.groupsOf(userId, access).keys.filter { it in named }
            val subjects = setOf<Subject>(Subject.User(userId)) + groupsHere.map { Subject.Group(it) }
            people += HolderPerson(
                user.id.value, user.username, user.displayName,
                pageCount = levels.size,
                editableCount = levels.values.count { it == ScopeLevel.Edit || it == ScopeLevel.Full },
                guest = serverOrg != null && accounts.organizations.roleOf(serverOrg, userId)?.isMember != true,
                viaGroups = groupRefsOf(accounts, groupsHere),
                pages = pagesOf(levels.mapValues { it.value.name.lowercase() }, subjects),
            )
        }
        val listedGroups = LinkedHashSet<GroupId>()
        roster.groupsIn(GroupScope.Workspace(open.id)).forEach { listedGroups += it.id }
        listedGroups += usableNamed
        val callerId = Workspaces.userIdOf(principalKey)
        val holderGroups = listedGroups.mapNotNull { groupId ->
            val group = roster.group(groupId) ?: return@mapNotNull null
            val subject = Subject.Group(groupId)
            val map = resolveAll(PrincipalFacts(setOf(subject), null, tree.settings), tree)
            val levels = map.visiblePages.associateWith { map.levelOf(it) }
            HolderGroup(
                groups.summaryOf(group, managedByMe = callerId != null && (roster.isManager(groupId, callerId) || group.scope is GroupScope.Workspace)),
                pageCount = levels.size,
                editableCount = levels.values.count { it >= AccessLevel.Edit },
                pages = pagesOf(levels.mapValues { it.value.name.lowercase() }, setOf(subject)),
            )
        }
        return OrgResult.Done(
            AccessHoldersResponse(
                people = people.sortedBy { it.name.lowercase() },
                groups = holderGroups.sortedWith(compareBy({ it.group.scope.kind != GroupScope.WORKSPACE }, { it.group.name.lowercase() })),
                // M9.4 (accounts.md 17): the agents with an entry or a workspace-level grant here, on core's path.
                agents = holderAgents(accounts, open, callerId),
                personal = principals.isPersonal,
            ),
        )
    }

    /**
     * `GET …/access/holders/users/{userId}/pages` and `…/groups/{groupId}/pages`: one holder's pages, as in [holders]
     * (the same caller rule). NotFound for a holder with no page here, or a group not usable here.
     */
    suspend fun holderPages(open: OpenWorkspace, principalKey: String, subject: Subject): OrgResult<io.hiki.core.accounts.HolderPagesResponse> {
        val principals = when (val check = adminCheck(open, principalKey, personalRefused = false)) {
            is OrgResult.Done -> check.value
            else -> return check.failure()
        }
        val tree = open.service.accessSnapshot.tree
        val titles = open.service.pageFacts(tree.pageIds())
        val (levels, subjects) = when (subject) {
            is Subject.User -> {
                if (accounts.user(subject.userId)?.status != UserStatus.Active || subject.userId == principals.owner) return OrgResult.NotFound
                val visibility = open.service.visibilityOf(LocalPrincipals.userKey(subject.userId.value))
                val pages = visibility.levels.filterKeys { it.kind == FeedScopeKind.Page }.map { (scope, level) -> PageId(scope.id) to level.name.lowercase() }.toMap()
                pages to (setOf<Subject>(subject) + principals.groupsOf(subject.userId, tree.access).keys.map { Subject.Group(it) })
            }
            is Subject.Group -> {
                val group = accounts.groups.ensureLoaded().group(subject.groupId) ?: return OrgResult.NotFound
                if (!principals.isGroupUsable(group.scope)) return OrgResult.NotFound
                val map = resolveAll(PrincipalFacts(setOf(subject), null, tree.settings), tree)
                map.visiblePages.associateWith { map.levelOf(it).name.lowercase() } to setOf<Subject>(subject)
            }
            else -> return OrgResult.NotFound
        }
        if (levels.isEmpty()) return OrgResult.NotFound
        val pages = levels.map { (pageId, level) ->
            HolderPage(pageId.value, titles[pageId]?.first?.takeIf { it.isNotEmpty() }, level, explicit = tree.entries(pageId).keys.any { it in subjects })
        }.sortedWith(compareBy({ it.title?.lowercase() ?: "" }, { it.pageId }))
        return OrgResult.Done(io.hiki.core.accounts.HolderPagesResponse(pages, pages.size, pages.count { it.level == "edit" || it.level == "full" }))
    }

    companion object {
        /** People counted in one preview (as the other previews' bounds). */
        const val MAX_AFFECTED: Int = 200

        /** Why [membership] may add agents ([MayAddAgentsSources]); null when it may not. */
        fun sourceOf(membership: io.hiki.core.access.Membership): String? = when {
            !membership.mayAddAgents -> null
            membership.role == WorkspaceRole.Admin -> MayAddAgentsSources.ADMIN
            membership.mayAddAgentsVia.any { it is Subject.User } -> MayAddAgentsSources.DIRECT
            else -> MayAddAgentsSources.GROUP
        }
    }
}
