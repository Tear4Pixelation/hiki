package io.hiki.server.workspaces

import io.hiki.core.access.AccessCommand
import io.hiki.core.access.AccessExplanation
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.AccessPolicy
import io.hiki.core.access.AccessReason
import io.hiki.core.access.AccessTree
import io.hiki.core.access.CommandOverlayTree
import io.hiki.core.access.CommandVerdict
import io.hiki.core.access.EffectiveEntry
import io.hiki.core.access.EntrySource
import io.hiki.core.access.GroupId
import io.hiki.core.access.LinkId
import io.hiki.core.access.OrgId
import io.hiki.core.access.PrincipalFacts
import io.hiki.core.access.SchemaLevel
import io.hiki.core.access.Subject
import io.hiki.core.access.UserId
import io.hiki.core.access.WorkspaceRole
import io.hiki.core.access.authorize
import io.hiki.core.access.effectiveEntries
import io.hiki.core.access.explainAccess
import io.hiki.core.access.resolveAll
import io.hiki.core.access.schemaClosure
import io.hiki.core.access.shareDialog
import io.hiki.core.accounts.AccessCommandBody
import io.hiki.core.access.carriesPropertyAccess
import io.hiki.core.access.mayHoldAgentFlag
import io.hiki.core.accounts.AccessCommandKinds
import io.hiki.core.accounts.AccessExplanationResponse
import io.hiki.core.accounts.AccessImpactRow
import io.hiki.core.accounts.AccessPreviewResponse
import io.hiki.core.accounts.AccessReasonKinds
import io.hiki.core.accounts.AccessReasonRow
import io.hiki.core.accounts.AccessUnchangedRow
import io.hiki.core.accounts.EntrySourceRef
import io.hiki.core.accounts.LinkSummary
import io.hiki.core.accounts.LinkTargetKinds
import io.hiki.core.accounts.PageLevelRow
import io.hiki.core.accounts.ShareDialogResponse
import io.hiki.core.accounts.ShareMembersRow
import io.hiki.core.accounts.ShareSubjectRow
import io.hiki.core.accounts.ShareTypeRow
import io.hiki.core.accounts.ShareYouRow
import io.hiki.core.accounts.SharedTypeRef
import io.hiki.core.accounts.SubjectKinds
import io.hiki.core.accounts.SubjectRef
import io.hiki.core.accounts.TemplateSavedViewRow
import io.hiki.core.accounts.TypeDependencyRow
import io.hiki.core.accounts.TypeShareDialogResponse
import io.hiki.core.accounts.TypeShareRow
import io.hiki.core.accounts.ViewAsResponse
import io.hiki.core.model.PageId
import io.hiki.core.model.TypeId
import io.hiki.core.model.descriptionPageIdOf
import io.hiki.core.model.isValidUuid
import io.hiki.server.AccountPrincipals
import io.hiki.server.LocalPrincipals
import io.hiki.server.accounts.Accounts
import io.hiki.server.accounts.ShareLink
import io.hiki.server.accounts.UserStatus
import io.hiki.server.links.LinkService

/** A refused share call: [status] and the [error] / [reason] of `AccessRefusalBody` (404 has neither reason nor detail). */
data class ShareRefusal(val status: Int, val error: String, val reason: String? = null) {
    companion object {
        val NOT_FOUND = ShareRefusal(404, "notFound")
        fun invalid(error: String) = ShareRefusal(400, error)
    }
}

/** The answer of a share call: its value or a refusal. */
sealed interface ShareAnswer<out Value> {
    data class Ok<Value>(val value: Value) : ShareAnswer<Value>

    data class Refused(val refusal: ShareRefusal) : ShareAnswer<Nothing>
}

/**
 * **The share dialog's server side** (ui-share.md §1–§2 and §6; docs/accounts.md A13, A23, A26; gaps G-SH2–G-SH7),
 * built on core's pure queries (`shareDialog`, `explainAccess`, `CommandOverlayTree`, `viewAs`'s rule) over the
 * workspace's current access snapshot, with names from `accounts.db`.
 *
 * **Nothing beyond the caller's own visibility** (the user's top rule): a page the caller can't see is never named
 * (sources read "a parent page"); counts are bounded by the caller's visible pages; View as and its schema types are
 * intersected with what the caller sees; "why" for someone else needs a member caller (a guest learns only about
 * themselves); links are listed only to Full holders; everything about a hidden page is 404.
 */
class ShareApi(private val accounts: Accounts, private val linkService: LinkService) {
    private fun factsOf(open: OpenWorkspace, principalKey: String): PrincipalFacts {
        val tree = open.service.accessSnapshot.tree
        return open.principals.factsOf(principalKey, tree.access, tree.settings)
    }

    private fun policyOf(open: OpenWorkspace, principalKey: String): AccessPolicy =
        AccessPolicy(factsOf(open, principalKey), open.service.accessSnapshot.tree)

    private fun organizationOf(open: OpenWorkspace): OrgId? = (open.principals as? AccountPrincipals)?.organization

    private fun AccessLevel.wire(): String = name.lowercase()

    private suspend fun nameOf(userId: UserId): Pair<String, String> {
        val user = accounts.user(userId) ?: return userId.value to "Unknown user"
        return user.username to user.shownName
    }

    private fun sourceRef(source: EntrySource, policy: AccessPolicy): EntrySourceRef =
        EntrySourceRef(source.inherited, source.pageId.value.takeIf { policy.canView(source.pageId) })

    /** Every workspace member's user id: the owner, the organization's Owners and Admins, stored members (A9, A30). */
    private fun memberIds(open: OpenWorkspace): Set<UserId> {
        val principals = open.principals as? AccountPrincipals
        val access = open.service.accessSnapshot.tree.access
        val ids = LinkedHashSet<UserId>()
        principals?.owner?.let { ids += it }
        principals?.organization?.let { orgId -> ids += accounts.organizations.current().administratorsOf(orgId) }
        val candidates = LinkedHashSet<UserId>(access.members.keys)
        // §7a GR2: the members of groups with a workspace role here (usable groups only).
        if (principals != null) {
            val roster = accounts.groups.current()
            for (groupId in access.groupRoles.keys) {
                val group = roster.group(groupId) ?: continue
                if (principals.isGroupUsable(group.scope)) candidates += roster.membersOf(groupId)
            }
        }
        for (userId in candidates) {
            // Who counts as a member follows resolution (core resolveMembership; an organization's guest may hold a role).
            if (principals == null || principals.membershipOf(userId, access).role != null) ids += userId
        }
        return ids
    }

    /** True if [principalKey] may see the members of groups here (GR7): a member who isn't the organization's guest. */
    private fun mayListGroupMembers(open: OpenWorkspace, principalKey: String): Boolean {
        val facts = factsOf(open, principalKey)
        if (facts.workspaceRole == null) return false
        val principals = open.principals as? AccountPrincipals ?: return true
        val orgId = principals.organization ?: return true
        val userId = Workspaces.userIdOf(principalKey) ?: return false
        return principals.orgRoleOf(userId)?.isMember == true
    }

    /** "Engineering · Ontic": a group's scope as rows name it. */
    private suspend fun groupScopeRef(scope: io.hiki.core.access.GroupScope): io.hiki.core.accounts.GroupScopeRef = when (scope) {
        is io.hiki.core.access.GroupScope.Org -> io.hiki.core.accounts.GroupScopeRef(scope.kindName, scope.scopeId, accounts.organizations.current().nameOf(scope.orgId) ?: "Organization")
        is io.hiki.core.access.GroupScope.Workspace -> io.hiki.core.accounts.GroupScopeRef(scope.kindName, scope.scopeId, accounts.workspaces.registered(scope.workspaceId)?.name ?: "Workspace")
    }

    private fun groupName(groupId: io.hiki.core.access.GroupId): String = accounts.groups.current().group(groupId)?.record?.name ?: "Group"


    /** True if [userId] is a member of the workspace's organization (role Member or above). */
    private fun isOrgMember(open: OpenWorkspace, userId: UserId): Boolean {
        val principals = open.principals as? AccountPrincipals ?: return false
        if (principals.organization == null) return false
        return principals.orgRoleOf(userId)?.isMember == true
    }

    /**
     * The property access [entry] gives as the dialog shows it (A16, 2026-11-21): its stored value, else its subject's
     * default ([orgMember]: the person or group belongs to the workspace's organization). Null for subjects without one.
     */
    private fun propertyAccessWire(entry: EffectiveEntry?, orgMember: Boolean): String? {
        if (entry == null || !entry.subject.carriesPropertyAccess) return null
        return (entry.propertyAccess ?: io.hiki.core.access.defaultPropertyAccess(entry.subject, orgMember)).wireName
    }

    private fun isGuest(open: OpenWorkspace, userId: UserId): Boolean {
        val principals = open.principals as? AccountPrincipals ?: return false
        return principals.membershipOf(userId, open.service.accessSnapshot.tree.access).role == null
    }

    /** Pages in [pageId]'s subtree (itself included) that [policy]'s principal can see. */
    private fun subtreeCount(pageId: PageId, policy: AccessPolicy): Int {
        val tree = policy.tree
        return policy.accessMap.visiblePages.count { candidate ->
            var current: PageId? = candidate
            var steps = 0
            while (current != null && steps < 300) {
                if (current == pageId) return@count true
                current = tree.parent(current)
                steps++
            }
            false
        }
    }

    // ---- The page share dialog ----

    /** `GET …/pages/{pageId}/share` (ui-share.md §1): 404 for a page the caller can't see. */
    suspend fun dialog(open: OpenWorkspace, principalKey: String, pageId: PageId): ShareAnswer<ShareDialogResponse> {
        val policy = policyOf(open, principalKey)
        val model = shareDialog(pageId, policy) ?: return ShareAnswer.Refused(ShareRefusal.NOT_FOUND)
        val tree = open.service.accessSnapshot.tree
        val principals = open.principals as? AccountPrincipals
        val orgId = organizationOf(open)
        val orgName = orgId?.let { accounts.organizations.current().nameOf(it) }
        val workspaceName = accounts.workspaces.registered(open.id)?.name ?: "Workspace"
        val parent = tree.parent(pageId)
        val inheritedHere = parent?.let { parentId -> effectiveEntries(parentId, tree).associateBy { it.subject } }.orEmpty()

        // Page-level "May add agents" (accounts.md 17, 2026-11-30): the share right changes it; only those callers learn
        // who may add agents in the whole workspace anyway (the row's "Allowed in the workspace").
        val canSetAgentFlags = model.canShare
        fun inWorkspace(subject: Subject): Boolean = canSetAgentFlags && when (subject) {
            is Subject.User -> principals?.mayAddAgents(subject.userId, tree.access) == true
            is Subject.Group -> subject in tree.access.mayAddAgents
            else -> false
        }

        fun changed(entry: EffectiveEntry): Pair<EffectiveEntry?, Boolean> {
            if (entry.source.inherited) return null to false
            val above = inheritedHere[entry.subject] ?: return null to false
            return above.copy(source = above.source.copy(inherited = true)) to true
        }

        val people = ArrayList<Pair<Boolean, ShareSubjectRow>>()
        for (row in model.people) {
            val entry = row.entry
            val subject = entry.subject
            if (subject is Subject.Link) continue
            val (above, changedHere) = changed(entry)
            val editable = (row.editable as? CommandVerdict.Refused)?.reason?.name?.replaceFirstChar { it.lowercase() }
            val base = when (subject) {
                is Subject.User -> {
                    val (username, name) = nameOf(subject.userId)
                    val guest = isGuest(open, subject.userId)
                    val orgMember = isOrgMember(open, subject.userId)
                    guest to ShareSubjectRow(
                        SubjectRef(SubjectKinds.USER, subject.userId.value), name, username, guest = guest, level = entry.level.wire(), source = sourceRef(entry.source, policy),
                        propertyAccess = propertyAccessWire(entry, orgMember),
                        inheritedPropertyAccess = propertyAccessWire(above, orgMember),
                        outsideWorkspace = guest,
                        fromOrganization = guest && orgMember,
                        mayAddAgents = entry.mayAddAgents,
                        inheritedMayAddAgents = above?.mayAddAgents,
                        mayAddAgentsInWorkspace = inWorkspace(subject),
                    )
                }
                is Subject.OrgMembers -> {
                    val name = accounts.organizations.current().nameOf(subject.orgId) ?: "the organization"
                    val count = accounts.organizations.members(subject.orgId).count { it.role.isMember }
                    false to ShareSubjectRow(
                        SubjectRef(SubjectKinds.ORG_MEMBERS, subject.orgId.value), "Everyone in $name", memberCount = count, level = entry.level.wire(), source = sourceRef(entry.source, policy),
                        propertyAccess = propertyAccessWire(entry, orgMember = true),
                        inheritedPropertyAccess = propertyAccessWire(above, orgMember = true),
                        outsideWorkspace = true,
                    )
                }
                else -> continue
            }
            people += base.first to base.second.copy(
                changedHere = changedHere,
                inheritedLevel = above?.level?.wire(),
                inheritedSource = above?.let { sourceRef(it.source, policy) },
                editable = editable,
            )
        }
        // §7a GR4: group rows ("Engineering · Ontic — Can edit"), with their members only for callers who may see them
        // (GR7: guests get the name and the size, never the members).
        val listMembers = mayListGroupMembers(open, principalKey)
        val groupRoster = accounts.groups.current()
        for (row in model.groups) {
            val entry = row.entry
            val groupId = (entry.subject as Subject.Group).groupId
            val group = groupRoster.group(groupId) ?: continue
            val (above, changedHere) = changed(entry)
            val members = if (listMembers) {
                groupRoster.membersOf(groupId).mapNotNull { memberId ->
                    val user = accounts.user(memberId)?.takeIf { it.status == UserStatus.Active } ?: return@mapNotNull null
                    // The Guest tag is for people outside the workspace and its organization (ui-share.md §1.4).
                    val outsider = isGuest(open, memberId) && principals?.organization?.let { principals.orgRoleOf(memberId)?.isMember } != true
                    io.hiki.core.accounts.PersonSummary(user.id.value, user.username, user.displayName, if (outsider) io.hiki.core.accounts.PersonKinds.GUEST else io.hiki.core.accounts.PersonKinds.MEMBER)
                }.sortedBy { it.name.lowercase() }
            } else {
                null
            }
            people += false to ShareSubjectRow(
                SubjectRef(SubjectKinds.GROUP, groupId.value), group.record.name,
                memberCount = groupRoster.membersOf(groupId).size,
                level = entry.level.wire(), source = sourceRef(entry.source, policy),
                changedHere = changedHere,
                inheritedLevel = above?.level?.wire(),
                inheritedSource = above?.let { sourceRef(it.source, policy) },
                editable = (row.editable as? CommandVerdict.Refused)?.reason?.name?.replaceFirstChar { it.lowercase() },
                groupScope = groupScopeRef(group.scope),
                groupMembers = members,
                propertyAccess = propertyAccessWire(entry, orgMember = group.scope is io.hiki.core.access.GroupScope.Org),
                inheritedPropertyAccess = propertyAccessWire(above, orgMember = group.scope is io.hiki.core.access.GroupScope.Org),
                // A group with a workspace role makes its members members: property access limits nobody then.
                outsideWorkspace = groupId !in tree.access.groupRoles,
                mayAddAgents = entry.mayAddAgents,
                inheritedMayAddAgents = above?.mayAddAgents,
                mayAddAgentsInWorkspace = inWorkspace(entry.subject),
            )
        }
        // Members first, then guests (ui-share.md §1.4); own entries before inherited ones within each.
        val sortedPeople = people.sortedWith(compareBy({ it.first }, { it.second.source.inherited })).map { it.second }

        val typeIds = model.typeShares.map { it.grant.typeId } + model.typesSharedAlong
        val typeNames = open.service.typeNames(typeIds)
        val typeRows = model.typeShares.mapNotNull { row ->
            val grant = row.grant
            val name = when (val subject = grant.subject) {
                is Subject.User -> nameOf(subject.userId).second
                is Subject.OrgMembers -> "Everyone in " + (accounts.organizations.current().nameOf(subject.orgId) ?: "the organization")
                Subject.WorkspaceMembers -> "Members of $workspaceName"
                is Subject.Link, is Subject.Agent, Subject.Agents -> return@mapNotNull null
                is Subject.Group -> groupName(subject.groupId)
            }
            ShareTypeRow(subjectRefOf(grant.subject), name, grant.typeId.value, typeNames[grant.typeId] ?: "a type", grant.pages.wire())
        }

        val membersCap = model.members.cap
        val (capAbove, capChangedHere) = membersCap?.let { changed(it) } ?: (null to false)
        val members = ShareMembersRow(
            workspaceName = workspaceName,
            memberCount = memberIds(open).size,
            cap = membersCap?.level?.wire(),
            source = membersCap?.let { sourceRef(it.source, policy) },
            changedHere = capChangedHere,
            inheritedCap = capAbove?.level?.wire(),
            inheritedSource = capAbove?.let { sourceRef(it.source, policy) },
            editorsMayShare = tree.settings.editorsMayShare,
            editable = (model.members.editable as? CommandVerdict.Refused)?.reason?.name?.replaceFirstChar { it.lowercase() },
        )

        val links = if (model.canShare) linksOn(open, policy, pageId) else emptyList()
        val userId = Workspaces.userIdOf(principalKey)
        // Workspace-level, or the page-level flag of one of the caller's shares here (accounts.md 17, 2026-11-30).
        val mayAddAgents = userId != null && principals != null &&
            (principals.mayAddAgents(userId, tree.access) || io.hiki.core.access.mayAddAgentsOnPage(policy.facts, pageId, tree))
        val you = youRow(open, principalKey, userId, model.yourAccess, pageId)
        val adminsLabel = if (orgName != null) "Admins via $orgName" else "Owner"
        // guest-accounts.md Q2 (2026-11-30): "Invite a new guest" from this page, carrying its share.
        val guestsHere = guestsAllowed(open)
        var guestsPerMember: Int? = null
        val guestInviteRefusal = if (model.canShare && guestsHere && userId != null && accounts.user(userId)?.isGuestAccount == false) {
            accounts.guests.inviteRefusal(userId, carriesShare = true) { guestsPerMember = it }
        } else {
            io.hiki.core.accounts.GuestRefusals.MAY_NOT_INVITE
        }
        return ShareAnswer.Ok(
            ShareDialogResponse(
                workspaceId = open.id,
                pageId = pageId.value,
                canShare = model.canShare,
                you = you,
                adminsLabel = adminsLabel,
                organizationName = orgName,
                members = members,
                people = sortedPeople,
                typeShares = typeRows,
                links = links,
                linkRules = if (model.canShare) linkService.rulesFor(open, principalKey) else null,
                typesSharedAlong = model.typesSharedAlong.mapNotNull { typeId -> typeNames[typeId]?.let { SharedTypeRef(typeId.value, it) } },
                guestsAllowed = guestsHere,
                subtreePages = subtreeCount(pageId, policy),
                workspaceKind = if ((open.principals as? AccountPrincipals)?.isPersonal == true) io.hiki.core.accounts.WorkspaceKinds.PERSONAL else io.hiki.core.accounts.WorkspaceKinds.SHARED,
                mayAddAgents = mayAddAgents,
                agents = agentRows(open, policy, pageId, model, userId, mayAddAgents) { entry -> changed(entry) },
                agentsRow = if (principals?.isPersonal == true) null else agentsRowOf(model, policy) { entry -> changed(entry) },
                myAgents = myAgentChoices(open, pageId, userId),
                addAgentRefusal = addAgentRefusalOf(policy, pageId, mayAddAgents),
                canSetAgentFlags = canSetAgentFlags,
                mayInviteGuests = guestInviteRefusal == null,
                // Only to people who could share with a guest here: say why they can't invite one.
                guestInviteRefusal = guestInviteRefusal.takeIf { model.canShare && guestsHere },
                guestsPerMember = guestsPerMember.takeIf { guestInviteRefusal == io.hiki.core.accounts.GuestRefusals.GUEST_LIMIT_REACHED },
            ),
        )
    }

    // ---- Agents in the share dialog (M9.4, ui-agents.md §3) ----

    private fun agentKey(agentId: io.hiki.core.access.AgentId): String = io.hiki.server.AGENT_PREFIX + agentId.value

    /**
     * The agent rows: every live agent with an entry here or above, with its real level after the Agents row and its
     * owner's cap. Its owner may change it (on a page they can edit); anyone else as the generic rule says (Full holders
     * lower or remove it).
     */
    private suspend fun agentRows(
        open: OpenWorkspace,
        policy: AccessPolicy,
        pageId: PageId,
        model: io.hiki.core.access.ShareDialogModel,
        callerId: UserId?,
        callerMayAddAgents: Boolean,
        changed: (EffectiveEntry) -> Pair<EffectiveEntry?, Boolean>,
    ): List<io.hiki.core.accounts.ShareAgentRow> {
        val principals = open.principals as? AccountPrincipals ?: return emptyList()
        val tree = open.service.accessSnapshot.tree
        return model.agents.mapNotNull { row ->
            val entry = row.entry
            val agentId = (entry.subject as Subject.Agent).agentId
            val record = principals.agent(agentId) ?: return@mapNotNull null
            val facts = open.principals.factsOf(agentKey(agentId), tree.access, tree.settings)
            val agentFacts = facts.agent ?: return@mapNotNull null
            val explanation = io.hiki.core.access.explainAgentAccess(facts, agentFacts, pageId, tree)
            val (above, changedHere) = changed(entry)
            val yours = record.ownerUserId == callerId
            val editable = when {
                // The owner may always lower or remove their agent, and raise it within authorizeAgentGrant's rules.
                yours -> null
                else -> (row.editable as? CommandVerdict.Refused)?.reason?.name?.replaceFirstChar { it.lowercase() }
            }
            io.hiki.core.accounts.ShareAgentRow(
                agentId = agentId.value,
                name = record.name,
                ownerUserId = record.ownerUserId.value,
                ownerName = nameOf(record.ownerUserId).second,
                yours = yours,
                level = entry.level.wire(),
                source = sourceRef(entry.source, policy),
                changedHere = changedHere,
                inheritedLevel = above?.level?.wire(),
                inheritedSource = above?.let { sourceRef(it.source, policy) },
                effectiveLevel = explanation.level.wire(),
                ownerLevel = explanation.ownerLevel.wire(),
                cappedByOwner = explanation.cappedByOwner,
                cappedByAgentsRow = explanation.cappedByAgentsRow,
                editable = editable,
            )
        }.sortedBy { it.source.inherited }
    }

    /** The Agents row (a cap; Full holders change it). */
    private fun agentsRowOf(
        model: io.hiki.core.access.ShareDialogModel,
        policy: AccessPolicy,
        changed: (EffectiveEntry) -> Pair<EffectiveEntry?, Boolean>,
    ): io.hiki.core.accounts.ShareAgentsRow {
        val cap = model.agentsRow.cap
        val (above, changedHere) = cap?.let { changed(it) } ?: (null to false)
        return io.hiki.core.accounts.ShareAgentsRow(
            level = cap?.level?.wire(),
            source = cap?.let { sourceRef(it.source, policy) },
            changedHere = changedHere,
            inheritedLevel = above?.level?.wire(),
            inheritedSource = above?.let { sourceRef(it.source, policy) },
            editable = (model.agentsRow.editable as? CommandVerdict.Refused)?.reason?.name?.replaceFirstChar { it.lowercase() },
        )
    }

    /** The caller's own agents for the Add agent menu ("Here" for those with an entry here or above). */
    private fun myAgentChoices(open: OpenWorkspace, pageId: PageId, callerId: UserId?): List<io.hiki.core.accounts.MyAgentChoice> {
        val principals = open.principals as? AccountPrincipals ?: return emptyList()
        callerId ?: return emptyList()
        val tree = open.service.accessSnapshot.tree
        val here = effectiveEntries(pageId, tree).mapNotNullTo(HashSet()) { (it.subject as? Subject.Agent)?.agentId?.takeIf { _ -> it.level > AccessLevel.None } }
        return principals.agentsOf(callerId).sortedBy { it.name.lowercase() }
            .map { io.hiki.core.accounts.MyAgentChoice(it.id.value, it.name, here = it.id in here) }
    }

    /**
     * Why the caller can't add agents on [pageId] (ui-agents.md §3 "Disabled Add agent"), or null. Viewing the page is
     * enough (accounts.md 17, 2026-11-19): the levels above the caller's own are refused per level (`agentAboveOwner`).
     */
    private fun addAgentRefusalOf(policy: AccessPolicy, pageId: PageId, mayAddAgents: Boolean): String? = when {
        !mayAddAgents -> io.hiki.core.accounts.AddAgentRefusals.NO_PERMISSION
        io.hiki.core.access.agentsRowOf(pageId, policy.tree)?.level == AccessLevel.None -> io.hiki.core.accounts.AddAgentRefusals.AGENTS_OFF_HERE
        else -> null
    }

    private fun subjectRefOf(subject: Subject): SubjectRef = when (subject) {
        is Subject.User -> SubjectRef(SubjectKinds.USER, subject.userId.value)
        is Subject.Link -> SubjectRef(SubjectKinds.LINK, subject.linkId.value)
        is Subject.OrgMembers -> SubjectRef(SubjectKinds.ORG_MEMBERS, subject.orgId.value)
        Subject.WorkspaceMembers -> SubjectRef(SubjectKinds.WORKSPACE_MEMBERS)
        is Subject.Group -> SubjectRef(SubjectKinds.GROUP, subject.groupId.value)
        is Subject.Agent -> SubjectRef(SubjectKinds.AGENT, subject.agentId.value)
        Subject.Agents -> SubjectRef(SubjectKinds.AGENTS)
    }

    private suspend fun guestsAllowed(open: OpenWorkspace): Boolean {
        val orgId = organizationOf(open) ?: return true
        return accounts.organizations.organization(orgId)?.settings?.allowGuests ?: false
    }

    /** The caller's own row (ui-share.md §1.4 "You"). */
    private suspend fun youRow(open: OpenWorkspace, principalKey: String, userId: UserId?, explanation: AccessExplanation, pageId: PageId? = null): ShareYouRow {
        val principals = open.principals as? AccountPrincipals
        val (username, name) = userId?.let { nameOf(it) } ?: ("" to "You")
        val membership = userId?.let { principals?.membershipOf(it, open.service.accessSnapshot.tree.access) }
        val orgName = organizationOf(open)?.let { accounts.organizations.current().nameOf(it) }
        val reason = when (val decisive = explanation.decisive) {
            AccessReason.WorkspaceAdmin -> when {
                principals?.isOwner(principalKey) == true -> AccessReasonKinds.OWNER
                principals?.isImplicitOrgAdmin(principalKey) == true -> AccessReasonKinds.ORG_ADMIN
                else -> AccessReasonKinds.ADMIN
            }
            is AccessReason.RoleBaseline -> AccessReasonKinds.ROLE
            is AccessReason.Entry -> if (decisive.entry.subject is Subject.Link) AccessReasonKinds.LINK else AccessReasonKinds.ENTRY
            is AccessReason.TypeGrantPages -> AccessReasonKinds.TYPE_SHARE
            is AccessReason.DescriptionPage -> AccessReasonKinds.DESCRIPTION_PAGE
            else -> AccessReasonKinds.NONE
        }
        return ShareYouRow(
            userId = userId?.value.orEmpty(),
            name = name,
            username = username,
            level = explanation.level.wire(),
            reason = reason,
            roleName = membership?.role?.name,
            organizationName = orgName,
            guest = membership?.role == null,
            propertyAccess = pageId?.let { policyOf(open, principalKey).propertyAccess(it).wireName },
        )
    }

    /**
     * The links shown on [pageId] (Full holders only): its own links and the inherited ones (with this page's level
     * and whether it excludes them), from the effective entries for `Link` subjects. Working links first, then expired
     * and switched-off ones with their `status` (decided 2026-11-17: the dialog lists them below, tagged); the same
     * callers see them as before (Full holders, who could see those links' entries anyway).
     */
    private suspend fun linksOn(open: OpenWorkspace, policy: AccessPolicy, pageId: PageId): List<LinkSummary> {
        val roster = linkService.roster()
        val entries = effectiveEntries(pageId, policy.tree).filter { it.subject is Subject.Link }
        return entries.mapNotNull { entry ->
            val linkId = (entry.subject as Subject.Link).linkId
            // A revoked link keeps its entry (so Undo / Restore bring it back) but leaves the dialog; the admin panel's
            // Share links lists it with Restore.
            val link = roster.link(linkId)?.takeIf {
                it.workspaceId == open.id && it.target.kind == LinkTargetKinds.PAGE && linkService.statusOf(it) != io.hiki.core.accounts.LinkStatuses.REVOKED
            } ?: return@mapNotNull null
            val ownLevel = policy.tree.entries(PageId(link.target.id))[entry.subject] ?: entry.level
            summaryOf(link, ownLevel, policy).copy(
                inherited = entry.source.inherited,
                levelHere = entry.level.wire(),
                excludedHere = entry.level == AccessLevel.None,
                propertyAccessHere = if (entry.source.inherited || entry.source.pageId != PageId(link.target.id)) {
                    (entry.propertyAccess ?: io.hiki.core.access.defaultLinkPropertyAccess(link.audience)).wireName
                } else {
                    null
                },
            )
        }.sortedWith(compareBy({ it.status != io.hiki.core.accounts.LinkStatuses.ACTIVE }, { it.inherited }, { -it.createdAt }))
    }

    /** A link as the dialogs and lists show it ([level] its level on its own target). */
    suspend fun summaryOf(link: ShareLink, level: AccessLevel?, policy: AccessPolicy?, tree: io.hiki.core.access.AccessTree? = policy?.tree): LinkSummary = LinkSummary(
        linkId = link.id.value,
        workspaceId = link.workspaceId,
        target = link.target,
        audience = link.audience,
        level = (level ?: AccessLevel.View).coerceIn(AccessLevel.View, AccessLevel.Edit).wire(),
        hasPassword = link.hasPassword,
        expiresAt = link.expiresAt?.toEpochMilliseconds(),
        createdBy = link.createdBy.value,
        createdByName = nameOf(link.createdBy).second,
        createdAt = link.createdAt.toEpochMilliseconds(),
        lastUsedAt = link.lastUsedAt?.toEpochMilliseconds(),
        showPreview = link.showPreview,
        status = linkService.statusOf(link),
        setOn = link.target.id.takeIf { link.target.kind != LinkTargetKinds.PAGE || policy == null || policy.canView(PageId(it)) },
        hasAddress = link.hasAddress,
        templateOptions = link.templateOptions,
        propertyAccess = linkService.propertyAccessOf(link, tree).wireName,
        propertyAccessExplicit = linkService.propertyAccessExplicit(link, tree),
        revokedAt = link.revokedAt?.toEpochMilliseconds(),
    )

    /**
     * `GET …/links/overview` (ui-share.md §7): [LinkService.overview] with each target's title where the caller sees
     * it (a page they can view, a type whose schema they can view) and whether they may manage the link.
     */
    suspend fun workspaceLinks(open: OpenWorkspace, principalKey: String, actor: io.hiki.server.accounts.Actor.Person): io.hiki.server.links.LinkResult<io.hiki.core.accounts.WorkspaceLinksResponse> {
        val overview = when (val result = linkService.overview(open, principalKey, actor)) {
            is io.hiki.server.links.LinkResult.Done -> result.value
            is io.hiki.server.links.LinkResult.Refused -> return result
        }
        val policy = policyOf(open, principalKey)
        val tree = policy.tree
        val targets = overview.links.map { it.first.target }
        val pageIds = targets.filter { it.kind == LinkTargetKinds.PAGE }.map { PageId(it.id) }.filter { policy.canView(it) }
        val pageTitles = if (pageIds.isEmpty()) emptyMap() else open.service.pageFacts(pageIds).mapValues { it.value.first.ifBlank { "Untitled" } }
        val typeIds = targets.filter { it.kind != LinkTargetKinds.PAGE }.map { TypeId(it.id) }.filter { policy.canViewSchema(it) }
        val typeNames = if (typeIds.isEmpty()) emptyMap() else open.service.typeNames(typeIds)
        val summaries = overview.links.map { (link, mayManage) ->
            val title = if (link.target.kind == LinkTargetKinds.PAGE) pageTitles[PageId(link.target.id)] else typeNames[TypeId(link.target.id)]
            summaryOf(link, levelOf(open, link), policy, tree).copy(targetTitle = title, mayManage = mayManage)
        }
        return io.hiki.server.links.LinkResult.Done(io.hiki.core.accounts.WorkspaceLinksResponse(summaries, overview.seesAll, actor.userId.value))
    }

    /** [link]'s level on its own target now (from the workspace's entries or type grant). */
    fun levelOf(open: OpenWorkspace, link: ShareLink): AccessLevel? {
        val tree = open.service.accessSnapshot.tree
        return when (link.target.kind) {
            LinkTargetKinds.PAGE -> tree.entries(PageId(link.target.id))[Subject.Link(link.id)]
            LinkTargetKinds.TYPE_PAGES -> tree.typeGrants(TypeId(link.target.id))[Subject.Link(link.id)]?.pages
            else -> null
        }
    }

    // ---- Subjects named by the caller ----

    /**
     * The subject [ref] names in [open], or a refusal: a user must exist (and be active to be granted), a link must be
     * a link of this workspace, `orgMembers` must be this workspace's organization; a group must be usable here (§7a
     * GR2: another organization's group, or another workspace's, reads as unknown) and is named by members only (GR11:
     * guests share with people by exact username, never with groups).
     */
    private suspend fun subjectOf(open: OpenWorkspace, ref: SubjectRef, granting: Boolean, callerIsMember: Boolean = true, callerId: UserId? = null): ShareAnswer<Subject> = when (ref.kind) {
        // M9.4: a live agent; when granting, the caller's own or one that already has an entry here (someone else's agent
        // that isn't here reads as unknown).
        SubjectKinds.AGENT -> {
            val agentId = ref.id?.takeIf(::isValidUuid)?.let { io.hiki.core.access.AgentId(it) }
            val principals = open.principals as? AccountPrincipals
            val record = agentId?.let { principals?.agent(it) }
            val subject = agentId?.let { Subject.Agent(it) }
            val present = subject != null && open.service.accessSnapshot.tree.access.entries.values.any { subject in it }
            when {
                subject == null -> ShareAnswer.Refused(ShareRefusal.NOT_FOUND)
                record == null && !present -> ShareAnswer.Refused(ShareRefusal.NOT_FOUND)
                granting && record?.ownerUserId != callerId && !present -> ShareAnswer.Refused(ShareRefusal.NOT_FOUND)
                else -> ShareAnswer.Ok(subject)
            }
        }
        SubjectKinds.AGENTS -> ShareAnswer.Ok(Subject.Agents)
        SubjectKinds.GROUP -> {
            val groupId = ref.id?.takeIf(::isValidUuid)?.let { io.hiki.core.access.GroupId(it) }
            val principals = open.principals as? AccountPrincipals
            val group = groupId?.let { accounts.groups.current().group(it) }
            if (!callerIsMember || group == null || principals == null || !principals.isGroupUsable(group.scope)) {
                ShareAnswer.Refused(ShareRefusal.NOT_FOUND)
            } else {
                ShareAnswer.Ok(Subject.Group(group.id))
            }
        }
        SubjectKinds.USER -> {
            val id = ref.id?.takeIf(::isValidUuid)?.let(::UserId)
            val user = id?.let { accounts.user(it) }
            when {
                id == null || user == null -> ShareAnswer.Refused(ShareRefusal.NOT_FOUND)
                granting && user.status != UserStatus.Active -> ShareAnswer.Refused(ShareRefusal.NOT_FOUND)
                else -> ShareAnswer.Ok(Subject.User(id))
            }
        }
        SubjectKinds.LINK -> {
            val id = ref.id?.takeIf(::isValidUuid)?.let(::LinkId)
            if (id != null && linkService.roster().link(id)?.workspaceId == open.id) ShareAnswer.Ok(Subject.Link(id)) else ShareAnswer.Refused(ShareRefusal.NOT_FOUND)
        }
        SubjectKinds.ORG_MEMBERS -> {
            val orgId = organizationOf(open)
            if (orgId != null && ref.id == orgId.value) ShareAnswer.Ok(Subject.OrgMembers(orgId)) else ShareAnswer.Refused(ShareRefusal.invalid("invalidSubject"))
        }
        SubjectKinds.WORKSPACE_MEMBERS -> ShareAnswer.Ok(Subject.WorkspaceMembers)
        else -> ShareAnswer.Refused(ShareRefusal.invalid("invalidSubject"))
    }

    private fun parseLevel(name: String?): AccessLevel? = AccessLevel.entries.firstOrNull { it.name.lowercase() == name }

    /** The core commands of [bodies], or the first refusal. */
    private suspend fun commandsOf(open: OpenWorkspace, bodies: List<AccessCommandBody>, callerIsMember: Boolean, callerId: UserId? = null): ShareAnswer<List<AccessCommand>> {
        if (bodies.isEmpty() || bodies.size > MAX_COMMANDS) return ShareAnswer.Refused(ShareRefusal.invalid("invalidBody"))
        val commands = ArrayList<AccessCommand>()
        for (body in bodies) {
            when (body.kind) {
                AccessCommandKinds.SET_ENTRY -> {
                    val pageId = body.pageId?.takeIf(::isValidUuid)?.let(::PageId) ?: return ShareAnswer.Refused(ShareRefusal.NOT_FOUND)
                    val level = if (body.level == null) null else parseLevel(body.level) ?: return ShareAnswer.Refused(ShareRefusal.invalid("invalidLevel"))
                    val subject = when (val found = subjectOf(open, body.subject, granting = level != null && level != AccessLevel.None, callerIsMember = callerIsMember, callerId = callerId)) {
                        is ShareAnswer.Ok -> found.value
                        is ShareAnswer.Refused -> return found
                    }
                    val propertyAccess = when (val name = body.propertyAccess) {
                        null -> if (level == null) null else open.service.accessSnapshot.tree.access.propertyAccessOf(pageId, subject) // kept on an existing entry
                        else -> io.hiki.core.access.PropertyAccess.ofWire(name) ?: return ShareAnswer.Refused(ShareRefusal.invalid("invalidPropertyAccess"))
                    }
                    // Page-level "May add agents" (accounts.md 17, 2026-11-30): missing keeps what the subject has here,
                    // own or inherited (a level change never drops it); core refuses it for subjects that can't hold it.
                    val mayAddAgents = body.mayAddAgents ?: if (level != null && level != AccessLevel.None && subject.mayHoldAgentFlag()) {
                        effectiveEntries(pageId, open.service.accessSnapshot.tree).firstOrNull { it.subject == subject }?.mayAddAgents ?: false
                    } else {
                        null
                    }
                    commands += AccessCommand.SetEntry(pageId, subject, level, propertyAccess, mayAddAgents)
                }
                AccessCommandKinds.SET_TYPE_GRANT -> {
                    val typeId = body.typeId?.takeIf(::isValidUuid)?.let(::TypeId) ?: return ShareAnswer.Refused(ShareRefusal.NOT_FOUND)
                    val schema = SchemaLevel.entries.firstOrNull { it.name.lowercase() == body.schema } ?: return ShareAnswer.Refused(ShareRefusal.invalid("invalidLevel"))
                    val pages = parseLevel(body.pages) ?: return ShareAnswer.Refused(ShareRefusal.invalid("invalidLevel"))
                    val subject = when (val found = subjectOf(open, body.subject, granting = schema != SchemaLevel.None || pages != AccessLevel.None, callerIsMember = callerIsMember, callerId = callerId)) {
                        is ShareAnswer.Ok -> found.value
                        is ShareAnswer.Refused -> return found
                    }
                    commands += AccessCommand.SetTypeGrant(typeId, subject, schema, pages)
                }
                else -> return ShareAnswer.Refused(ShareRefusal.invalid("invalidCommand"))
            }
        }
        return ShareAnswer.Ok(commands)
    }

    /** The refusal of a core verdict (hidden → 404 without a reason). */
    private fun refusalOf(reason: io.hiki.core.access.CommandRefusalReason): ShareRefusal {
        val name = reason.name.replaceFirstChar { it.lowercase() }
        return when (reason.refusal) {
            io.hiki.core.access.Refusal.NotFound -> ShareRefusal.NOT_FOUND
            io.hiki.core.access.Refusal.ReadOnly -> ShareRefusal(403, "readOnly", name)
            else -> ShareRefusal(409, "notPossible", name)
        }
    }

    /** Authorizes [commands] in order over the overlay of the ones before (the batch rule of G-SH3); the first refusal. */
    private fun authorizeAll(open: OpenWorkspace, principalKey: String, commands: List<AccessCommand>): ShareRefusal? =
        when (val planned = planAll(open, principalKey, commands)) {
            is ShareAnswer.Refused -> planned.refusal
            is ShareAnswer.Ok -> null
        }

    /**
     * [authorizeAll]'s plan: each command and whether it goes through **its owner's agent rule** (M9.4: a caller adding
     * or raising their own agent, which the generic share rule refuses; core `authorizeAgentGrant`, applied
     * pre-authorized). The first refusal otherwise; for the caller's own agent the agent rule's reason (more precise).
     */
    private fun planAll(open: OpenWorkspace, principalKey: String, commands: List<AccessCommand>): ShareAnswer<List<Pair<AccessCommand, Boolean>>> {
        var tree: AccessTree = open.service.accessSnapshot.tree
        // Entries and type grants don't change who the actor is (members and roles do, and aren't accepted here).
        val facts = factsOf(open, principalKey)
        val principals = open.principals as? AccountPrincipals
        val callerId = Workspaces.userIdOf(principalKey)
        val planned = ArrayList<Pair<AccessCommand, Boolean>>()
        // "May add agents" reads members and flags, which no command accepted here changes.
        val mayAdd = callerId != null && principals?.mayAddAgents(callerId, open.service.accessSnapshot.tree.access) == true
        for (command in commands) {
            val policy = AccessPolicy(facts, tree)
            val verdict = policy.authorize(command)
            val ownAgent = command is AccessCommand.SetEntry && command.subject is Subject.Agent && callerId != null &&
                principals?.agent((command.subject as Subject.Agent).agentId)?.ownerUserId == callerId
            when {
                verdict == CommandVerdict.Allowed -> planned += command to false
                ownAgent -> {
                    when (val agentVerdict = io.hiki.core.access.authorizeAgentGrant(command, policy, mayAdd)) {
                        CommandVerdict.Allowed -> planned += command to true
                        is CommandVerdict.Refused -> return ShareAnswer.Refused(refusalOf(agentVerdict.reason))
                    }
                }
                else -> return ShareAnswer.Refused(refusalOf((verdict as CommandVerdict.Refused).reason))
            }
            tree = CommandOverlayTree(tree, command)
        }
        return ShareAnswer.Ok(planned)
    }


    /** A8: granting someone outside the organization needs `allowGuests` (checked after the share right). */
    private suspend fun guestRefusal(open: OpenWorkspace, commands: List<AccessCommand>): ShareRefusal? {
        val principals = open.principals as? AccountPrincipals ?: return null
        val orgId = principals.organization ?: return null
        val granted = commands.mapNotNull { command ->
            when (command) {
                is AccessCommand.SetEntry -> (command.subject as? Subject.User)?.takeIf { command.level != null && command.level != AccessLevel.None }
                is AccessCommand.SetTypeGrant -> (command.subject as? Subject.User)?.takeIf { command.pages != AccessLevel.None || command.schema != SchemaLevel.None }
                else -> null
            }
        }
        if (granted.all { principals.orgRoleOf(it.userId)?.isMember == true }) return null
        val allowed = accounts.organizations.organization(orgId)?.settings?.allowGuests ?: false
        return if (allowed) null else ShareRefusal(403, "readOnly", "guestsNotAllowed")
    }

    /** `POST …/access/commands` (A13, G-SH3): authorized, then applied as one through the writer. */
    suspend fun apply(open: OpenWorkspace, principalKey: String, workspaces: Workspaces, bodies: List<AccessCommandBody>): ShareAnswer<Unit> {
        val commands = when (val parsed = commandsOf(open, bodies, callerIsMember = factsOf(open, principalKey).workspaceRole != null, callerId = Workspaces.userIdOf(principalKey))) {
            is ShareAnswer.Ok -> parsed.value
            is ShareAnswer.Refused -> return parsed
        }
        val planned = when (val plan = planAll(open, principalKey, commands)) {
            is ShareAnswer.Ok -> plan.value
            is ShareAnswer.Refused -> return plan
        }
        guestRefusal(open, commands)?.let { return ShareAnswer.Refused(it) }
        if (planned.none { it.second }) {
            return when (val result = workspaces.applyAccessCommands(open, principalKey, commands)) {
                io.hiki.server.AccessCommandResult.Applied -> ShareAnswer.Ok(Unit)
                is io.hiki.server.AccessCommandResult.Refused -> ShareAnswer.Refused(refusalOf(result.reason))
            }
        }
        // M9.4: with an owner's agent grant in the batch, one at a time in order (the agent rule was checked above over
        // the same overlay; resolution caps every agent at its owner and the Agents row anyway).
        for ((command, ownerRule) in planned) {
            val result = if (ownerRule) workspaces.applyAgentGrant(open, principalKey, command) else workspaces.applyAccessCommand(open, principalKey, command)
            if (result is io.hiki.server.AccessCommandResult.Refused) return ShareAnswer.Refused(refusalOf(result.reason))
        }
        return ShareAnswer.Ok(Unit)
    }

    // ---- What changes (preview) ----

    /** The principals a command's [subject] stands for (the What changes rows), as principal keys with names. */
    private suspend fun holdersOf(open: OpenWorkspace, subject: Subject, callerKey: String, callerIsMember: Boolean): List<Pair<String, String>> = when (subject) {
        is Subject.User -> listOf(LocalPrincipals.userKey(subject.userId.value) to nameOf(subject.userId).second)
        // The rosters behind "Workspace members" and "Organization members" only for members, as `GET /members` (security
        // review 2026-11-28 A1: a page guest read every member's name and id from a preview).
        Subject.WorkspaceMembers -> if (!callerIsMember) {
            emptyList()
        } else {
            memberIds(open).take(MAX_AFFECTED).map { LocalPrincipals.userKey(it.value) to nameOf(it).second }
        }
        is Subject.OrgMembers -> if (!callerIsMember) {
            emptyList()
        } else {
            accounts.organizations.members(subject.orgId).filter { it.role.isMember }.take(MAX_AFFECTED)
                .map { LocalPrincipals.userKey(it.user.id.value) to it.user.displayName }
        }
        is Subject.Link -> listOf(LocalPrincipals.linkKey(subject.linkId.value) to "Anyone with the link")
        // §7a: a group stands for its members (bounded like the others); their names only for callers who may see them.
        is Subject.Group -> if (!mayListGroupMembers(open, callerKey)) {
            emptyList()
        } else {
            accounts.groups.current().membersOf(subject.groupId).take(MAX_AFFECTED).map { LocalPrincipals.userKey(it.value) to nameOf(it).second }
        }
        // M9.4: an agent stands for itself; the Agents row for the agents with an entry here (bounded).
        is Subject.Agent -> listOfNotNull((open.principals as? AccountPrincipals)?.agent(subject.agentId)?.let { agentKey(it.id) to it.name })
        Subject.Agents -> {
            val principals = open.principals as? AccountPrincipals
            open.service.accessSnapshot.tree.access.entries.values.asSequence().flatMap { it.keys }.filterIsInstance<Subject.Agent>().distinct()
                .mapNotNull { principals?.agent(it.agentId) }.take(MAX_AFFECTED).map { agentKey(it.id) to it.name }.toList()
        }
    }

    /** `POST …/access/preview-commands` (ui-share.md §1.6, core `previewCommand` over a batch). */
    suspend fun preview(open: OpenWorkspace, principalKey: String, bodies: List<AccessCommandBody>): ShareAnswer<AccessPreviewResponse> {
        val callerIsMember = factsOf(open, principalKey).workspaceRole != null
        val commands = when (val parsed = commandsOf(open, bodies, callerIsMember = callerIsMember, callerId = Workspaces.userIdOf(principalKey))) {
            is ShareAnswer.Ok -> parsed.value
            is ShareAnswer.Refused -> return parsed
        }
        val before = open.service.accessSnapshot.tree
        val callerPolicy = AccessPolicy(factsOf(open, principalKey), before)
        // A command on a page the caller can't see is not found, whatever else.
        for (command in commands) {
            if (command is AccessCommand.SetEntry && !callerPolicy.canView(command.pageId)) return ShareAnswer.Refused(ShareRefusal.NOT_FOUND)
            if (command is AccessCommand.SetTypeGrant && !callerPolicy.canViewSchema(command.typeId)) return ShareAnswer.Refused(ShareRefusal.NOT_FOUND)
        }
        val refusal = authorizeAll(open, principalKey, commands)
        var after: AccessTree = before
        for (command in commands) after = CommandOverlayTree(after, command)
        val pageId = commands.filterIsInstance<AccessCommand.SetEntry>().lastOrNull()?.pageId
        val actorFacts = factsOf(open, principalKey)
        val actorBefore = resolveAll(actorFacts, before)
        val actorAfter = resolveAll(actorFacts, after)
        val counted = actorBefore.visiblePages + actorAfter.visiblePages

        fun impact(facts: PrincipalFacts, subject: SubjectRef, name: String, you: Boolean): AccessImpactRow {
            val levelsBefore = resolveAll(facts, before)
            val levelsAfter = resolveAll(facts, after)
            var gained = 0
            var lost = 0
            var changed = 0
            for (page in counted) {
                val was = levelsBefore.levelOf(page)
                val now = levelsAfter.levelOf(page)
                when {
                    was == now -> Unit
                    was < AccessLevel.View && now >= AccessLevel.View -> gained++
                    was >= AccessLevel.View && now < AccessLevel.View -> lost++
                    else -> changed++
                }
            }
            return AccessImpactRow(
                subject = subject, name = name, you = you,
                before = pageId?.let { levelsBefore.levelOf(it).wire() }, after = pageId?.let { levelsAfter.levelOf(it).wire() },
                pagesGained = gained, pagesLost = lost, pagesChanged = changed,
            )
        }

        val userId = Workspaces.userIdOf(principalKey)
        val youName = userId?.let { nameOf(it).second } ?: "You"
        val you = impact(actorFacts, SubjectRef(SubjectKinds.USER, userId?.value), youName, you = true)
        val changes = ArrayList<AccessImpactRow>()
        val unchanged = ArrayList<AccessUnchangedRow>()
        val seen = HashSet<String>()
        seen += principalKey
        for (command in commands) {
            val subject = when (command) {
                is AccessCommand.SetEntry -> command.subject
                is AccessCommand.SetTypeGrant -> command.subject
                else -> continue
            }
            for ((key, name) in holdersOf(open, subject, principalKey, callerIsMember)) {
                if (!seen.add(key)) continue
                val tree = open.service.accessSnapshot.tree
                val facts = open.principals.factsOf(key, tree.access, tree.settings)
                val ref = Workspaces.userIdOf(key)?.let { SubjectRef(SubjectKinds.USER, it.value) } ?: subjectRefOf(subject)
                val row = impact(facts, ref, name, you = false)
                if (row.before != row.after || row.pagesGained + row.pagesLost + row.pagesChanged > 0) {
                    changes += row
                } else if (pageId != null && (row.after ?: "none") != "none") {
                    val explanation = explainAccess(facts, pageId, after)
                    val (why, source) = whyOf(open, key, explanation.decisive, callerPolicy)
                    unchanged += AccessUnchangedRow(ref, name, explanation.level.wire(), why, source)
                }
            }
        }
        val explanationBefore = pageId?.let { explainAccess(actorFacts, it, before) }
        val fromRole = explanationBefore?.decisive is AccessReason.RoleBaseline
        val youBefore = you.before
        val youAfter = you.after
        val lowers = (youBefore != null && youAfter != null && levelRank(youAfter) < levelRank(youBefore)) || you.pagesLost > 0
        val losesShare = you.before == "full" && you.after != "full"
        return ShareAnswer.Ok(
            AccessPreviewResponse(
                refusal = refusal?.let { it.reason ?: it.error },
                you = you,
                changes = changes,
                unchanged = unchanged,
                lowersOwnAccess = lowers,
                losesOwnShareRight = losesShare,
                ownAccessFromRole = fromRole,
                subtreePages = pageId?.let { subtreeCount(it, callerPolicy) } ?: 1,
            ),
        )
    }

    private fun levelRank(name: String): Int = AccessLevel.entries.firstOrNull { it.name.lowercase() == name }?.ordinal ?: 0

    /** Why someone keeps their access (`entry` via a page, `role`, `admin`, `typeShare`, `link`). */
    private fun whyOf(open: OpenWorkspace, key: String, decisive: AccessReason?, callerPolicy: AccessPolicy): Pair<String, EntrySourceRef?> = when (decisive) {
        AccessReason.WorkspaceAdmin -> {
            val principals = open.principals as? AccountPrincipals
            (if (principals?.isImplicitOrgAdmin(key) == true) AccessReasonKinds.ORG_ADMIN else AccessReasonKinds.ADMIN) to null
        }
        is AccessReason.RoleBaseline -> AccessReasonKinds.ROLE to null
        is AccessReason.Entry -> (if (decisive.entry.subject is Subject.Link) AccessReasonKinds.LINK else AccessReasonKinds.ENTRY) to sourceRef(decisive.entry.source, callerPolicy)
        is AccessReason.TypeGrantPages -> AccessReasonKinds.TYPE_SHARE to null
        is AccessReason.ViaGroup -> AccessReasonKinds.GROUP to sourceRef(decisive.entry.source, callerPolicy)
        else -> AccessReasonKinds.NONE to null
    }

    // ---- Why ----

    /**
     * `GET …/pages/{pageId}/access/explain?subject=` (ui-share.md §1.5, G-SH2): the reasons for a principal's level on a
     * visible page. `me` for anyone who sees the page; someone else only for a member caller (guests and link holders
     * learn nothing about others).
     */
    suspend fun explain(open: OpenWorkspace, principalKey: String, pageId: PageId, subjectParameter: String): ShareAnswer<AccessExplanationResponse> {
        val policy = policyOf(open, principalKey)
        if (!policy.canView(pageId)) return ShareAnswer.Refused(ShareRefusal.NOT_FOUND)
        val tree = open.service.accessSnapshot.tree
        val (key, ref, name) = when {
            subjectParameter == "me" -> {
                val userId = Workspaces.userIdOf(principalKey)
                Triple(principalKey, SubjectRef(SubjectKinds.USER, userId?.value), userId?.let { nameOf(it).second } ?: "You")
            }
            policy.facts.workspaceRole == null -> return ShareAnswer.Refused(ShareRefusal.NOT_FOUND)
            subjectParameter.startsWith("user:") -> {
                val userId = subjectParameter.removePrefix("user:").takeIf(::isValidUuid)?.let(::UserId) ?: return ShareAnswer.Refused(ShareRefusal.NOT_FOUND)
                accounts.user(userId) ?: return ShareAnswer.Refused(ShareRefusal.NOT_FOUND)
                Triple(LocalPrincipals.userKey(userId.value), SubjectRef(SubjectKinds.USER, userId.value), nameOf(userId).second)
            }
            subjectParameter.startsWith("link:") -> {
                val linkId = subjectParameter.removePrefix("link:").takeIf(::isValidUuid)?.let(::LinkId) ?: return ShareAnswer.Refused(ShareRefusal.NOT_FOUND)
                if (linkService.roster().link(linkId)?.workspaceId != open.id || !policy.canShare(pageId)) return ShareAnswer.Refused(ShareRefusal.NOT_FOUND)
                Triple(LocalPrincipals.linkKey(linkId.value), SubjectRef(SubjectKinds.LINK, linkId.value), "Anyone with the link")
            }
            subjectParameter == "orgMembers" -> {
                val orgId = organizationOf(open) ?: return ShareAnswer.Refused(ShareRefusal.NOT_FOUND)
                Triple("", SubjectRef(SubjectKinds.ORG_MEMBERS, orgId.value), "Everyone in " + (accounts.organizations.current().nameOf(orgId) ?: "the organization"))
            }
            // §7a (ui-groups.md §2.4): why a group can do something here; a group usable here only.
            subjectParameter.startsWith("group:") -> {
                val groupId = subjectParameter.removePrefix("group:").takeIf(::isValidUuid)?.let { io.hiki.core.access.GroupId(it) } ?: return ShareAnswer.Refused(ShareRefusal.NOT_FOUND)
                val principals = open.principals as? AccountPrincipals ?: return ShareAnswer.Refused(ShareRefusal.NOT_FOUND)
                val group = accounts.groups.current().group(groupId)?.takeIf { principals.isGroupUsable(it.scope) }
                    ?: return ShareAnswer.Refused(ShareRefusal.NOT_FOUND)
                Triple("", SubjectRef(SubjectKinds.GROUP, groupId.value), group.record.name)
            }
            else -> return ShareAnswer.Refused(ShareRefusal.invalid("invalidSubject"))
        }
        val facts = when (ref.kind) {
            SubjectKinds.ORG_MEMBERS -> PrincipalFacts(setOf(Subject.OrgMembers(OrgId(ref.id!!))), null, tree.settings)
            SubjectKinds.LINK -> {
                val linkId = LinkId(ref.id!!)
                val audience = linkService.roster().link(linkId)?.audience
                PrincipalFacts(setOf(Subject.Link(linkId)), null, tree.settings, linkPropertyDefaults = mapOf(linkId to io.hiki.core.access.defaultLinkPropertyAccess(audience)))
            }
            // A synthetic member of the group: the group and, with a workspace role, that role's baseline.
            SubjectKinds.GROUP -> {
                val groupId = io.hiki.core.access.GroupId(ref.id!!)
                val role = tree.access.groupRoles[groupId]
                PrincipalFacts(setOfNotNull(Subject.Group(groupId), Subject.WorkspaceMembers.takeIf { role != null }), role, tree.settings)
            }
            else -> open.principals.factsOf(key, tree.access, tree.settings)
        }
        val explanation = explainAccess(facts, pageId, tree)
        val reasons = ArrayList<AccessReasonRow>()
        val typeNames = open.service.typeNames(explanation.reasons.mapNotNull { (it as? AccessReason.TypeGrantPages)?.typeId ?: (it as? AccessReason.DescriptionPage)?.typeId })
        for (reason in explanation.reasons) {
            val decides = reason == explanation.decisive
            reasons += when (reason) {
                AccessReason.WorkspaceAdmin -> {
                    val principals = open.principals as? AccountPrincipals
                    val kind = when {
                        principals?.isOwner(key) == true -> AccessReasonKinds.OWNER
                        principals?.isImplicitOrgAdmin(key) == true -> AccessReasonKinds.ORG_ADMIN
                        else -> AccessReasonKinds.ADMIN
                    }
                    AccessReasonRow(kind, reason.level.wire(), decides, subjectName = organizationOf(open)?.let { accounts.organizations.current().nameOf(it) })
                }
                is AccessReason.RoleBaseline -> AccessReasonRow(
                    AccessReasonKinds.ROLE, reason.level.wire(), decides, roleName = reason.role.name,
                    cap = reason.cap?.level?.wire(), capSource = reason.cap?.let { sourceRef(it.source, policy) },
                )
                is AccessReason.Entry -> {
                    val entry = reason.entry
                    val provenance = if (policy.canView(entry.source.pageId)) open.service.entryProvenance(entry.source.pageId, entry.subject) else null
                    val setBy = provenance?.first?.let { Workspaces.userIdOf(it) }?.let { nameOf(it).second }
                    val subject = entry.subject
                    if (subject is Subject.Link) {
                        val link = linkService.roster().link(subject.linkId)
                        AccessReasonRow(
                            AccessReasonKinds.LINK, reason.level.wire(), decides, source = sourceRef(entry.source, policy), setByName = setBy,
                            setAt = provenance?.second, audience = link?.audience, hasPassword = link?.hasPassword, expiresAt = link?.expiresAt?.toEpochMilliseconds(),
                        )
                    } else {
                        val subjectName = when (subject) {
                            is Subject.OrgMembers -> "Everyone in " + (accounts.organizations.current().nameOf(subject.orgId) ?: "the organization")
                            is Subject.User -> nameOf(subject.userId).second
                            else -> null
                        }
                        AccessReasonRow(AccessReasonKinds.ENTRY, reason.level.wire(), decides, source = sourceRef(entry.source, policy), setByName = setBy, setAt = provenance?.second, subjectName = subjectName)
                    }
                }
                is AccessReason.TypeGrantPages -> AccessReasonRow(AccessReasonKinds.TYPE_SHARE, reason.level.wire(), decides, typeName = typeNames[reason.typeId])
                is AccessReason.DescriptionPage -> AccessReasonRow(AccessReasonKinds.DESCRIPTION_PAGE, reason.level.wire(), decides, typeName = typeNames[reason.typeId])
                is AccessReason.ViaGroup -> AccessReasonRow(
                    AccessReasonKinds.GROUP, reason.level.wire(), decides, source = sourceRef(reason.entry.source, policy), subjectName = groupName(reason.groupId),
                )
                is AccessReason.PersonRestricted -> AccessReasonRow(AccessReasonKinds.PERSON_RESTRICTED, AccessLevel.None.wire(), decides, source = sourceRef(reason.entry.source, policy))
                // Only workspace Admins learn that someone is blocked (GR13: a block shows itself to no one else).
                is AccessReason.Blocked -> AccessReasonRow(if (policy.canAdministerWorkspace) AccessReasonKinds.BLOCKED else AccessReasonKinds.NONE, AccessLevel.None.wire(), decides)
                else -> AccessReasonRow(AccessReasonKinds.NONE, AccessLevel.None.wire(), decides)
            }
        }
        // A guest's reach ("Sees 3 pages: this page and its 2 subpages"), counted within the caller's pages only.
        if (ref.kind == SubjectKinds.USER && facts.workspaceRole == null && facts.active) {
            val theirs = resolveAll(facts, tree).visiblePages
            reasons += AccessReasonRow(AccessReasonKinds.GUEST_REACH, explanation.level.wire(), pagesVisible = theirs.count { it in policy.accessMap.visiblePages })
        }
        return ShareAnswer.Ok(AccessExplanationResponse(ref, name, explanation.level.wire(), reasons))
    }

    // ---- View as ----

    /**
     * `GET …/access/preview?subject=&pageId=` (A23, ui-share.md §1.8, G-SH6): what the subject sees, **within the
     * caller's visibility**, for a caller with Full on [pageId]. `user:<id>` and `link:<id>` must see [pageId]
     * themselves (the people and links of the dialog); `role:viewer|editor` is a synthetic member with that role and no
     * grants of their own, never more than a real member with that role (subjects are a subset of any such member's).
     */
    suspend fun viewAs(open: OpenWorkspace, principalKey: String, pageId: PageId, subjectParameter: String): ShareAnswer<ViewAsResponse> {
        val policy = policyOf(open, principalKey)
        if (!policy.canView(pageId)) return ShareAnswer.Refused(ShareRefusal.NOT_FOUND)
        if (!policy.canShare(pageId)) return ShareAnswer.Refused(ShareRefusal(403, "readOnly", "needsFullAccess"))
        val tree = open.service.accessSnapshot.tree
        val (facts, name) = when {
            subjectParameter.startsWith("user:") -> {
                val userId = subjectParameter.removePrefix("user:").takeIf(::isValidUuid)?.let(::UserId) ?: return ShareAnswer.Refused(ShareRefusal.NOT_FOUND)
                open.principals.factsOf(LocalPrincipals.userKey(userId.value), tree.access, tree.settings) to nameOf(userId).second
            }
            subjectParameter.startsWith("link:") -> {
                val linkId = subjectParameter.removePrefix("link:").takeIf(::isValidUuid)?.let(::LinkId) ?: return ShareAnswer.Refused(ShareRefusal.NOT_FOUND)
                val link = linkService.roster().link(linkId)?.takeIf { it.workspaceId == open.id } ?: return ShareAnswer.Refused(ShareRefusal.NOT_FOUND)
                val active = linkService.statusOf(link) == io.hiki.core.accounts.LinkStatuses.ACTIVE
                PrincipalFacts(
                    setOf(Subject.Link(linkId)), null, tree.settings, active = active,
                    linkPropertyDefaults = mapOf(linkId to io.hiki.core.access.defaultLinkPropertyAccess(link.audience)),
                ) to "Anyone with the link"
            }
            subjectParameter.startsWith("role:") -> {
                val role = when (subjectParameter.removePrefix("role:")) {
                    "viewer" -> WorkspaceRole.Viewer
                    "editor" -> WorkspaceRole.Editor
                    else -> return ShareAnswer.Refused(ShareRefusal.invalid("invalidSubject"))
                }
                val workspaceName = accounts.workspaces.registered(open.id)?.name ?: "the workspace"
                io.hiki.core.access.syntheticMemberFacts(role, organizationOf(open), tree.settings) to "A ${role.name.lowercase()} in $workspaceName"
            }
            subjectParameter.startsWith("group:") -> {
                // G-GR3 (ui-groups.md §2.6): "Engineering · as a member of the group", with the group as the only extra
                // subject: its entries and type grants, and its workspace role here (with the members' baseline, as View
                // as a role). Only groups usable here, named by a member (guests can't name groups, GR7): else 404.
                val groupId = subjectParameter.removePrefix("group:").takeIf(::isValidUuid)?.let(::GroupId) ?: return ShareAnswer.Refused(ShareRefusal.NOT_FOUND)
                if (!policy.facts.isMember) return ShareAnswer.Refused(ShareRefusal.NOT_FOUND)
                val principals = open.principals as? AccountPrincipals ?: return ShareAnswer.Refused(ShareRefusal.NOT_FOUND)
                val group = accounts.groups.ensureLoaded().group(groupId)?.takeIf { principals.isGroupUsable(it.scope) }
                    ?: return ShareAnswer.Refused(ShareRefusal.NOT_FOUND)
                val role = tree.access.groupRoles[groupId]
                val base = if (role != null) io.hiki.core.access.syntheticMemberFacts(role, organizationOf(open), tree.settings) else PrincipalFacts(emptySet(), null, tree.settings)
                base.copy(subjects = base.subjects + Subject.Group(groupId)) to "${group.record.name} · as a member of the group"
            }
            else -> return ShareAnswer.Refused(ShareRefusal.invalid("invalidSubject"))
        }
        val theirs = resolveAll(facts, tree)
        // People and links must see the page themselves (the dialog lists only them); a role is a hypothetical member.
        if (!subjectParameter.startsWith("role:") && theirs.levelOf(pageId) < AccessLevel.View) return ShareAnswer.Refused(ShareRefusal.NOT_FOUND)
        val callerVisible = policy.accessMap.visiblePages
        val levels = callerVisible.mapNotNull { page ->
            val level = theirs.levelOf(page)
            if (level >= AccessLevel.View && tree.descriptionOf(page) == null) PageLevelRow(page.value, level.wire()) else null
        }.sortedBy { it.pageId }
        val shown = levels.map { PageId(it.pageId) }.toSet()
        val roots = shown.filter { page -> tree.parent(page).let { it == null || it !in shown } }.map { it.value }.sorted()
        val schemaTypes = if (facts.isMember) {
            null
        } else {
            val theirTypes = schemaClosure(facts, tree, theirs)
            val callerTypes = if (policy.facts.isMember) null else schemaClosure(policy.facts, tree, policy.accessMap)
            theirTypes.filter { callerTypes == null || it in callerTypes }.map { it.value }.sorted()
        }
        return ShareAnswer.Ok(ViewAsResponse(subjectParameter, name, levels, roots, schemaTypes))
    }

    // ---- The type share dialog (G-SH7) ----

    /** `GET …/types/{typeId}/share` (ui-share.md §2): 404 for a type outside the caller's schema closure. */
    suspend fun typeDialog(open: OpenWorkspace, principalKey: String, typeId: TypeId): ShareAnswer<TypeShareDialogResponse> {
        val policy = policyOf(open, principalKey)
        if (!policy.canViewSchema(typeId)) return ShareAnswer.Refused(ShareRefusal.NOT_FOUND)
        val tree = open.service.accessSnapshot.tree
        val canShare = policy.canAdministerWorkspace
        val bundle = open.service.templateBundle(listOf(typeId))
        val template = bundle?.types?.firstOrNull { it.type.id == typeId } ?: return ShareAnswer.Refused(ShareRefusal.NOT_FOUND)
        val workspaceName = accounts.workspaces.registered(open.id)?.name ?: "Workspace"
        val grants = if (!canShare) emptyList() else tree.typeGrants(typeId).values.mapNotNull { grant ->
            val (name, username, guest) = when (val subject = grant.subject) {
                is Subject.User -> nameOf(subject.userId).let { (user, display) -> Triple(display, user, isGuest(open, subject.userId)) }
                is Subject.OrgMembers -> Triple("Everyone in " + (accounts.organizations.current().nameOf(subject.orgId) ?: "the organization"), null, false)
                Subject.WorkspaceMembers -> Triple("Members of $workspaceName", null, false)
                else -> return@mapNotNull null
            }
            TypeShareRow(subjectRefOf(grant.subject), name, username, guest, grant.pages.wire(), canChangeType = grant.schema == SchemaLevel.Edit)
        }.sortedBy { it.name.lowercase() }
        val roster = linkService.roster()
        val links = if (!canShare) emptyList() else roster.ofWorkspace(open.id)
            .filter { it.target.id == typeId.value && linkService.statusOf(it) == io.hiki.core.accounts.LinkStatuses.ACTIVE }
        val pageLinks = links.filter { it.target.kind == LinkTargetKinds.TYPE_PAGES }.map { summaryOf(it, levelOf(open, it), policy) }
        val templateLinks = links.filter { it.target.kind == LinkTargetKinds.TYPE_TEMPLATE }.map { summaryOf(it, null, policy) }
        // From the live properties: the bundle above already left out the properties that use other types.
        val dependencies = open.service.templateDependencies(typeId)
        val visibleDependencies = dependencies.filterKeys { policy.canViewSchema(it) }
        val dependencyNames = open.service.typeNames(visibleDependencies.keys)
        val savedViewRows = open.service.templateSavedViewNeeds(typeId, visibleDependencies.keys, policy::canViewSavedView)
            .map { needs -> TemplateSavedViewRow(needs.name, needs.dependencies.map { it.value }, needs.usesOtherTypes) }
        val pageCount = policy.accessMap.visiblePages.count { typeId in tree.liveTypesOf(it) }
        val admin = if (canShare) null else firstAdminName(open)
        val userId = Workspaces.userIdOf(principalKey)
        val you = youRow(open, principalKey, userId, AccessExplanation(if (canShare) AccessLevel.Full else AccessLevel.View, emptyList(), null))
        return ShareAnswer.Ok(
            TypeShareDialogResponse(
                workspaceId = open.id,
                typeId = typeId.value,
                name = template.type.name,
                pageCount = pageCount,
                canShare = canShare,
                adminName = admin,
                workspaceName = workspaceName,
                you = you,
                grants = grants,
                links = pageLinks,
                templateLinks = templateLinks,
                linkRules = if (canShare) linkService.rulesFor(open, principalKey) else null,
                propertyCount = template.properties.size,
                formulaCount = template.properties.count { it.isComputed },
                hasDescription = tree.exists(descriptionPageIdOf(typeId)),
                savedViews = savedViewRows.map { it.name },
                dependsOn = visibleDependencies.mapNotNull { (id, usedBy) -> dependencyNames[id]?.let { TypeDependencyRow(id.value, it, usedBy) } },
                guestsAllowed = guestsAllowed(open),
                templateSavedViews = savedViewRows,
            ),
        )
    }

    /** "Ask Jan to share Budget line": the owner, else the first organization admin, else null. */
    private suspend fun firstAdminName(open: OpenWorkspace): String? {
        val principals = open.principals as? AccountPrincipals ?: return null
        val adminId = principals.owner ?: principals.organization?.let { accounts.organizations.current().administratorsOf(it).minByOrNull { it.value } } ?: return null
        return nameOf(adminId).second
    }

    companion object {
        /** At most this many commands per call (G-SH3 needs two). */
        const val MAX_COMMANDS: Int = 20

        /** At most this many principals in What changes (beyond, the dialog says "and more"). */
        const val MAX_AFFECTED: Int = 500
    }
}
