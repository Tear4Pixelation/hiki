package io.hiki.app.groups

import io.hiki.app.sharing.ShareCall
import io.hiki.app.sharing.valueOrNull
import io.hiki.core.accounts.AccessChangeResponse
import io.hiki.core.accounts.AccessCommandBody
import io.hiki.core.accounts.AccessCommandKinds
import io.hiki.core.accounts.AccessCommandsRequest
import io.hiki.core.accounts.AgentWorkspaceGrantRequest
import io.hiki.core.accounts.AgentWorkspaceGrantResponse
import io.hiki.core.accounts.MemberAgentsResponse
import io.hiki.core.accounts.SubjectKinds
import io.hiki.core.accounts.SubjectRef
import io.hiki.core.accounts.AccessHoldersResponse
import io.hiki.core.accounts.AccessPreviewResponse
import io.hiki.core.accounts.AddToWorkspaceRequest
import io.hiki.core.accounts.AddToWorkspaceResponse
import io.hiki.core.accounts.HolderAgent
import io.hiki.core.accounts.HolderPagesResponse
import io.hiki.core.accounts.MayAddAgentsResponse
import io.hiki.core.accounts.MayAddAgentsSources
import io.hiki.core.accounts.ReachEntry
import io.hiki.core.accounts.SetMayAddAgentsRequest
import io.hiki.core.accounts.SetWorkspaceAccessRequest
import io.hiki.core.accounts.WorkspaceAccessChange
import io.hiki.core.accounts.BlockRequest
import io.hiki.core.accounts.BlocksResponse
import io.hiki.core.accounts.CreateGroupRequest
import io.hiki.core.accounts.CreateInviteLinkRequest
import io.hiki.core.accounts.InviteLinkAddress
import io.hiki.core.accounts.InviteLinkCreated
import io.hiki.core.accounts.InviteLinkDetail
import io.hiki.core.accounts.InviteLinksResponse
import io.hiki.core.accounts.UpdateInviteLinkRequest
import io.hiki.core.accounts.GroupDetail
import io.hiki.core.accounts.GroupMemberRequest
import io.hiki.core.accounts.GroupReach
import io.hiki.core.accounts.GroupSummary
import io.hiki.core.accounts.MemberDetail
import io.hiki.core.accounts.MembersResponse
import io.hiki.core.accounts.PeopleKinds
import io.hiki.core.accounts.PeopleResponse
import io.hiki.core.accounts.SetGroupRoleRequest
import io.hiki.core.accounts.UpdateGroupRequest
import io.hiki.core.accounts.WorkspaceGroupsResponse
import io.hiki.core.sync.SyncApi
import io.hiki.storage.accounts.AccountApiResult
import io.hiki.storage.accounts.AccountHttpApi
import io.ktor.http.HttpMethod
import io.ktor.http.encodeURLParameter
import io.ktor.http.encodeURLPathPart

/**
 * The real [GroupsBackend] (M8.7, GR-M4): the server's group, member and block routes for one workspace through the
 * account's [AccountHttpApi]. [onSignedOut] runs when the server says the session ended. Every path is built from ids
 * the screens got from the server.
 */
class HttpGroupsBackend(
    override val workspaceId: String,
    override val organizationId: String?,
    private val api: AccountHttpApi,
    private val onSignedOut: suspend () -> Unit = {},
) : GroupsBackend {
    private val base: String get() = SyncApi.workspacePath(workspaceId.encodeURLPathPart())

    private fun groupPath(groupId: String): String = "${SyncApi.PREFIX}/groups/${groupId.encodeURLPathPart()}"

    private fun organizationPath(): String? = organizationId?.let { "${SyncApi.PREFIX}/orgs/${it.encodeURLPathPart()}" }

    private suspend fun <Value> answer(result: AccountApiResult<Value>): ShareCall<Value> = when (result) {
        is AccountApiResult.Success -> ShareCall.Ok(result.value)
        is AccountApiResult.SessionEnded -> {
            onSignedOut()
            ShareCall.SignedOut
        }
        is AccountApiResult.Refused -> when (result.status) {
            404 -> ShareCall.NotFound
            429 -> ShareCall.RateLimited(result.retryAfterSeconds ?: 60)
            else -> ShareCall.Refused(result.error ?: "notPossible", result.reason)
        }
        is AccountApiResult.Unreachable -> ShareCall.Offline
    }

    private inline fun <Value, Mapped> ShareCall<Value>.map(transform: (Value) -> Mapped): ShareCall<Mapped> = when (this) {
        is ShareCall.Ok -> ShareCall.Ok(transform(value))
        is ShareCall.Refused -> this
        ShareCall.NotFound -> ShareCall.NotFound
        ShareCall.Offline -> ShareCall.Offline
        ShareCall.SignedOut -> ShareCall.SignedOut
        is ShareCall.RateLimited -> this
    }

    private fun <Value> ShareCall<Value>.unit(): ShareCall<Unit> = map { }

    private suspend fun applied(method: HttpMethod, path: String): ShareCall<Unit> =
        answer(api.sendJson<Unit, AccessChangeResponse>(method, path, null, null, AccessChangeResponse.serializer())).unit()

    override suspend fun members(): ShareCall<MembersResponse> = answer(api.members(workspaceId))

    override suspend fun addMember(username: String, role: String): ShareCall<MembersResponse> =
        answer(api.addMember(workspaceId, username.trim().removePrefix("@"), role))

    override suspend fun setMemberRole(userId: String, role: String): ShareCall<MembersResponse> = answer(api.changeMemberRole(workspaceId, userId, role))

    override suspend fun removeMember(userId: String): ShareCall<MembersResponse> = answer(api.removeMember(workspaceId, userId))

    override suspend fun previewMemberRole(userId: String, role: String?): ShareCall<AccessPreviewResponse> = answer(
        api.getJson("$base/members/${userId.encodeURLPathPart()}/preview?role=${(role ?: "none").encodeURLParameter()}", AccessPreviewResponse.serializer()),
    )

    override suspend fun memberDetail(userId: String): ShareCall<MemberDetail> =
        answer(api.getJson("$base/members/${userId.encodeURLPathPart()}", MemberDetail.serializer()))

    override suspend fun workspaceGroups(): ShareCall<WorkspaceGroupsResponse> = answer(api.getJson("$base/groups", WorkspaceGroupsResponse.serializer()))

    override suspend fun createGroup(name: String, home: GroupHome): ShareCall<GroupSummary> {
        val path = when (home) {
            GroupHome.Workspace -> "$base/groups"
            GroupHome.Organization -> organizationPath()?.let { "$it/groups" } ?: return ShareCall.NotFound
        }
        return answer(api.sendJson(HttpMethod.Post, path, CreateGroupRequest.serializer(), CreateGroupRequest(name.trim()), GroupSummary.serializer()))
    }

    override suspend fun group(groupId: String): ShareCall<GroupDetail> = answer(api.getJson(groupPath(groupId), GroupDetail.serializer()))

    override suspend fun renameGroup(groupId: String, name: String): ShareCall<GroupDetail> = answer(
        api.sendJson(HttpMethod.Patch, groupPath(groupId), UpdateGroupRequest.serializer(), UpdateGroupRequest(name = name.trim()), GroupDetail.serializer()),
    )

    override suspend fun deleteGroup(groupId: String): ShareCall<Unit> = applied(HttpMethod.Delete, groupPath(groupId))

    override suspend fun previewDeleteGroup(groupId: String): ShareCall<AccessPreviewResponse> = answer(
        api.getJson("${groupPath(groupId)}/preview?workspace=${workspaceId.encodeURLParameter()}&delete=true", AccessPreviewResponse.serializer()),
    )

    override suspend fun addGroupMember(groupId: String, userId: String?, username: String?): ShareCall<GroupDetail> = answer(
        api.sendJson(HttpMethod.Post, "${groupPath(groupId)}/members", GroupMemberRequest.serializer(), GroupMemberRequest(userId, username?.trim()?.removePrefix("@")), GroupDetail.serializer()),
    )

    override suspend fun removeGroupMember(groupId: String, userId: String): ShareCall<GroupDetail> = answer(
        api.sendJson<Unit, GroupDetail>(HttpMethod.Delete, "${groupPath(groupId)}/members/${userId.encodeURLPathPart()}", null, null, GroupDetail.serializer()),
    )

    override suspend fun addGroupManager(groupId: String, userId: String?, username: String?): ShareCall<GroupDetail> = answer(
        api.sendJson(HttpMethod.Post, "${groupPath(groupId)}/managers", GroupMemberRequest.serializer(), GroupMemberRequest(userId, username?.trim()?.removePrefix("@")), GroupDetail.serializer()),
    )

    override suspend fun removeGroupManager(groupId: String, userId: String): ShareCall<GroupDetail> = answer(
        api.sendJson<Unit, GroupDetail>(HttpMethod.Delete, "${groupPath(groupId)}/managers/${userId.encodeURLPathPart()}", null, null, GroupDetail.serializer()),
    )

    override suspend fun groupReach(groupId: String): ShareCall<GroupReach> =
        answer(api.getJson("${groupPath(groupId)}/access?workspace=${workspaceId.encodeURLParameter()}", GroupReach.serializer()))

    override suspend fun promoteGroup(groupId: String): ShareCall<GroupDetail> =
        answer(api.sendJson<Unit, GroupDetail>(HttpMethod.Post, "${groupPath(groupId)}/promote", null, null, GroupDetail.serializer()))

    override suspend fun setGroupRole(groupId: String, role: String?): ShareCall<Unit> {
        val path = "$base/members/groups/${groupId.encodeURLPathPart()}"
        return if (role == null) {
            applied(HttpMethod.Delete, path)
        } else {
            answer(api.sendJson(HttpMethod.Put, path, SetGroupRoleRequest.serializer(), SetGroupRoleRequest(role), AccessChangeResponse.serializer())).unit()
        }
    }

    override suspend fun previewGroupRole(groupId: String, role: String?): ShareCall<AccessPreviewResponse> = answer(
        api.getJson("$base/members/groups/${groupId.encodeURLPathPart()}/preview?role=${(role ?: "none").encodeURLParameter()}", AccessPreviewResponse.serializer()),
    )

    override suspend fun people(query: String): ShareCall<PeopleResponse> {
        if (query.isBlank()) return ShareCall.Ok(PeopleResponse(emptyList()))
        return answer(api.getJson("$base/people?query=${query.trim().removePrefix("@").encodeURLParameter()}&kind=${PeopleKinds.PEOPLE}", PeopleResponse.serializer()))
    }

    override suspend fun blocks(): ShareCall<BlocksResponse> = answer(api.getJson("$base/blocks", BlocksResponse.serializer()))

    override suspend fun removeGroupHere(groupId: String): ShareCall<Unit> = applied(HttpMethod.Delete, "$base/groups/${groupId.encodeURLPathPart()}")

    override suspend fun removeGuest(userId: String): ShareCall<Unit> = applied(HttpMethod.Delete, "$base/guests/${userId.encodeURLPathPart()}")

    // ---- M9.2 / M9.3 (ui-agents.md §1–§2; core `WorkspaceAccessWire.kt`, server `WorkspaceAccessRoutes.kt`) ----

    /**
     * Who may add agents besides the Admins, from the lists' `mayAddAgents`: people by their own switch (a group's
     * shows on the group's row, so turning a person's off never reads as on), guests with No role, the group rows, and
     * (for Admins) the invite links.
     */
    override suspend fun agentPermissions(): ShareCall<AgentPermissions> {
        val members = when (val answer = members()) {
            is ShareCall.Ok -> answer.value
            else -> return answer.map { AgentPermissions() }
        }
        val groups = workspaceGroups().valueOrNull()
        val links = if (members.canAdminister && !members.personal) inviteLinks().valueOrNull() else null
        val people = members.members.filter { it.mayAddAgents && it.mayAddAgentsSource != MayAddAgentsSources.GROUP }.map { it.userId } +
            members.guests.filter { it.mayAddAgents }.map { it.userId }
        return ShareCall.Ok(
            AgentPermissions(
                people = people.toSet(),
                groups = groups?.let { response -> (response.own + response.organization).filter { it.mayAddAgents }.map { it.group.id }.toSet() }.orEmpty(),
                inviteLinks = links?.links?.filter { it.mayAddAgents }?.map { it.id }?.toSet().orEmpty(),
            ),
        )
    }

    override suspend fun setMayAddAgents(holder: AccessHolder, mayAddAgents: Boolean): ShareCall<Unit> {
        val path = when (holder) {
            is AccessHolder.Person -> "$base/members/${holder.userId.encodeURLPathPart()}/may-add-agents"
            is AccessHolder.Group -> "$base/members/groups/${holder.groupId.encodeURLPathPart()}/may-add-agents"
            is AccessHolder.Agent -> return ShareCall.NotFound
        }
        return answer(api.sendJson(HttpMethod.Put, path, SetMayAddAgentsRequest.serializer(), SetMayAddAgentsRequest(mayAddAgents), MayAddAgentsResponse.serializer())).unit()
    }

    /**
     * `POST …/members/add`: the picks as one batch. A person typed by exact username is looked up first (the people
     * search answers exact usernames of anyone); nobody by that name answers [ShareCall.NotFound]. Admin never sends
     * the switch (Admins always may). Nobody is added to the organization from here (the picker's guests join as
     * guests, or the server refuses `guestsNotAllowed`).
     */
    override suspend fun add(request: AddRequest): ShareCall<AddResult> {
        val people = ArrayList<String>()
        for (pick in request.picks.filterIsInstance<AddPick.Person>()) {
            val userId = pick.userId ?: when (val found = userIdOf(pick.username)) {
                is ShareCall.Ok -> found.value ?: return ShareCall.NotFound
                else -> return found.map { AddResult() }
            }
            if (userId !in people) people += userId
        }
        val body = AddToWorkspaceRequest(
            people = people,
            groups = request.picks.filterIsInstance<AddPick.Group>().map { it.group.id }.distinct(),
            role = request.role,
            mayAddAgents = request.mayAddAgents && request.role != "admin",
        )
        return answer(api.sendJson(HttpMethod.Post, "$base/members/add", AddToWorkspaceRequest.serializer(), body, AddToWorkspaceResponse.serializer()))
            .map { AddResult(undo = it.undo) }
    }

    /** The user id of exactly [username] (no prefix match), or null when nobody has it. */
    private suspend fun userIdOf(username: String): ShareCall<String?> {
        val wanted = username.trim().removePrefix("@")
        return people(wanted).map { response -> response.people.firstOrNull { it.username.equals(wanted, ignoreCase = true) }?.userId }
    }

    override suspend fun setWorkspaceAccess(changes: List<WorkspaceAccessChange>): ShareCall<Unit> = answer(
        api.sendJson(HttpMethod.Post, "$base/members/set", SetWorkspaceAccessRequest.serializer(), SetWorkspaceAccessRequest(changes), MembersResponse.serializer()),
    ).unit()

    /**
     * The agents' rows last answered (holders and member agents), by agent id: their pages for the Pages dialog (M9.4
     * has no per-agent pages route; the pages come inline).
     */
    private val knownAgents = HashMap<String, HolderAgent>()

    private fun rememberAgents(agents: List<HolderAgent>) {
        agents.forEach { knownAgents[it.agentId] = it }
    }

    /** `GET …/members/{userId}/agents` (workspace Admins; a personal workspace's owner): that member's agents here. */
    override suspend fun agentsHere(userId: String): ShareCall<List<AgentHere>> =
        answer(api.getJson("$base/members/${userId.encodeURLPathPart()}/agents", MemberAgentsResponse.serializer())).map { response ->
            rememberAgents(response.agents)
            response.agents.map(::agentHereOf)
        }

    private suspend fun holders(): ShareCall<AccessHoldersResponse> =
        answer(api.getJson("$base/access/holders", AccessHoldersResponse.serializer())).map { response ->
            rememberAgents(response.agents)
            response
        }

    /** `GET …/access/holders`: people, groups and agents with access to any page here, with their counts. */
    override suspend fun whoHasAccess(): ShareCall<WhoHasAccess> =
        holders().map { response ->
            WhoHasAccess(
                people = response.people.map { PersonWithAccess(it.userId, it.username, it.name, it.guest, it.pageCount, it.editableCount) },
                groups = response.groups.map { GroupWithAccess(it.group, it.pageCount) },
                agents = response.agents.map(::agentHereOf),
            )
        }

    private fun agentHereOf(agent: HolderAgent): AgentHere = AgentHere(
        agentId = agent.agentId,
        name = agent.name,
        ownerName = agent.ownerName,
        yours = agent.yours,
        level = if (agent.wholeWorkspace) agent.wholeWorkspaceLevel else if (agent.editableCount > 0) "edit" else "view",
        pageCount = agent.pageCount,
        wholeWorkspace = agent.wholeWorkspace,
        onlyPageTitle = agent.pages.singleOrNull()?.title,
        ownerUserId = agent.ownerUserId,
    )

    /**
     * The Pages dialog: `GET …/access/holders/users/{userId}/pages` or `…/groups/{groupId}/pages`, as page rows of
     * this workspace (its name left empty: the dialog names no workspace for its own pages). An agent's are its row's
     * inline pages (from the lists already answered, else `…/access/holders`), its workspace-level grant first.
     */
    override suspend fun pagesOf(holder: AccessHolder): ShareCall<GroupReach> {
        val path = when (holder) {
            is AccessHolder.Person -> "$base/access/holders/users/${holder.userId.encodeURLPathPart()}/pages"
            is AccessHolder.Group -> "$base/access/holders/groups/${holder.groupId.encodeURLPathPart()}/pages"
            is AccessHolder.Agent -> return agentRow(holder.agentId).map(::agentReachOf)
        }
        return answer(api.getJson(path, HolderPagesResponse.serializer())).map { response ->
            GroupReach(response.pages.map { page -> ReachEntry("page", workspaceId, workspaceName = "", title = page.title, targetId = page.pageId, level = page.level) })
        }
    }

    /** [agentId]'s row of the lists already answered, else of a fresh `…/access/holders`; NotFound when it has none here. */
    private suspend fun agentRow(agentId: String): ShareCall<HolderAgent> {
        knownAgents[agentId]?.let { return ShareCall.Ok(it) }
        return when (val answer = holders()) {
            is ShareCall.Ok -> answer.value.agents.firstOrNull { it.agentId == agentId }?.let { ShareCall.Ok(it) } ?: ShareCall.NotFound
            else -> answer.map { error("unreachable") }
        }
    }

    private fun agentReachOf(agent: HolderAgent): GroupReach = GroupReach(
        listOfNotNull(agent.wholeWorkspaceLevel?.takeIf { agent.wholeWorkspace }?.let { level -> ReachEntry(WHOLE_WORKSPACE_REACH, workspaceId, workspaceName = "", level = level) }) +
            agent.pages.map { page -> ReachEntry("page", workspaceId, workspaceName = "", title = page.title, targetId = page.pageId, level = page.level) },
    )

    /**
     * "Remove from all": a person's (`DELETE …/guests/{id}`) and a group's (`DELETE …/groups/{id}`). An agent's (M9.4
     * has no single route): from a fresh `…/access/holders`, its workspace-level grant goes (`PUT …/workspace-grant`
     * with no level) and each page entry naming it is removed (`setEntry` with no level, through `…/access/commands`,
     * at most 20 a call). Admins (with Full everywhere) may lower and remove any agent's access; a refusal partway
     * leaves the rest as it was, and the lists reload either way.
     */
    override suspend fun removeEverywhere(holder: AccessHolder): ShareCall<Unit> = when (holder) {
        is AccessHolder.Person -> removeGuest(holder.userId)
        is AccessHolder.Group -> removeGroupHere(holder.groupId)
        is AccessHolder.Agent -> removeAgentEverywhere(holder.agentId)
    }

    private suspend fun removeAgentEverywhere(agentId: String): ShareCall<Unit> {
        knownAgents.remove(agentId)
        val agent = when (val answer = agentRow(agentId)) {
            is ShareCall.Ok -> answer.value
            else -> return answer.unit()
        }
        if (agent.wholeWorkspace) {
            val grant = answer(
                api.sendJson(
                    HttpMethod.Put, "$base/agents/${agentId.encodeURLPathPart()}/workspace-grant",
                    AgentWorkspaceGrantRequest.serializer(), AgentWorkspaceGrantRequest(null), AgentWorkspaceGrantResponse.serializer(),
                ),
            )
            if (grant !is ShareCall.Ok) return grant.unit()
        }
        val commands = agent.pages.filter { it.explicit }.map { page ->
            AccessCommandBody(AccessCommandKinds.SET_ENTRY, SubjectRef(SubjectKinds.AGENT, agentId), pageId = page.pageId, level = null)
        }
        for (batch in commands.chunked(MAX_COMMANDS_PER_CALL)) {
            val applied = answer(api.sendJson(HttpMethod.Post, "$base/access/commands", AccessCommandsRequest.serializer(), AccessCommandsRequest(batch), AccessChangeResponse.serializer()))
            if (applied !is ShareCall.Ok) return applied.unit()
        }
        knownAgents.remove(agentId)
        return ShareCall.Ok(Unit)
    }

    // ---- Invite links (ui-groups.md §1.5) ----

    private fun linkPath(linkId: String): String = "${SyncApi.PREFIX}/invite-links/${linkId.encodeURLPathPart()}"

    override suspend fun inviteLinks(): ShareCall<InviteLinksResponse> = answer(api.getJson("$base/invite-links", InviteLinksResponse.serializer()))

    override suspend fun createInviteLink(request: CreateInviteLinkRequest): ShareCall<InviteLinkCreated> =
        answer(api.sendJson(HttpMethod.Post, "$base/invite-links", CreateInviteLinkRequest.serializer(), request, InviteLinkCreated.serializer()))

    /** M9.3: the link's people also get May add agents ([CreateInviteLinkRequest.mayAddAgents]; never for an Admin link). */
    override suspend fun createInviteLink(request: CreateInviteLinkRequest, mayAddAgents: Boolean): ShareCall<InviteLinkCreated> =
        createInviteLink(request.copy(mayAddAgents = mayAddAgents && request.role != "admin"))

    override suspend fun inviteLink(linkId: String): ShareCall<InviteLinkDetail> = answer(api.getJson(linkPath(linkId), InviteLinkDetail.serializer()))

    override suspend fun updateInviteLink(linkId: String, request: UpdateInviteLinkRequest): ShareCall<InviteLinkDetail> =
        answer(api.sendJson(HttpMethod.Patch, linkPath(linkId), UpdateInviteLinkRequest.serializer(), request, InviteLinkDetail.serializer()))

    override suspend fun revokeInviteLink(linkId: String): ShareCall<Unit> = applied(HttpMethod.Delete, linkPath(linkId))

    override suspend fun restoreInviteLink(linkId: String): ShareCall<InviteLinkDetail> =
        answer(api.sendJson<Unit, InviteLinkDetail>(HttpMethod.Post, "${linkPath(linkId)}/restore", null, null, InviteLinkDetail.serializer()))

    override suspend fun resetInviteLink(linkId: String): ShareCall<InviteLinkAddress> =
        answer(api.sendJson<Unit, InviteLinkAddress>(HttpMethod.Post, "${linkPath(linkId)}/reset", null, null, InviteLinkAddress.serializer()))

    override suspend fun inviteLinkAddress(linkId: String): ShareCall<InviteLinkAddress> = answer(api.getJson("${linkPath(linkId)}/address", InviteLinkAddress.serializer()))

    override suspend fun removeJoined(linkId: String, userId: String): ShareCall<InviteLinkDetail> =
        answer(api.sendJson<Unit, InviteLinkDetail>(HttpMethod.Delete, "${linkPath(linkId)}/joined/${userId.encodeURLPathPart()}", null, null, InviteLinkDetail.serializer()))

    override suspend fun organizationBlocks(): ShareCall<BlocksResponse> {
        val path = organizationPath() ?: return ShareCall.NotFound
        return answer(api.getJson("$path/blocks", BlocksResponse.serializer()))
    }

    private fun blockPath(userId: String, scope: BlockScope): String? = when (scope) {
        BlockScope.Workspace -> "$base/blocks/${userId.encodeURLPathPart()}"
        BlockScope.Organization -> organizationPath()?.let { "$it/blocks/${userId.encodeURLPathPart()}" }
    }

    override suspend fun blockPreview(userId: String, scope: BlockScope): ShareCall<AccessPreviewResponse> {
        val path = blockPath(userId, scope) ?: return ShareCall.NotFound
        return answer(api.getJson("$path/preview", AccessPreviewResponse.serializer()))
    }

    override suspend fun block(userId: String, scope: BlockScope, note: String?): ShareCall<Unit> {
        val path = blockPath(userId, scope) ?: return ShareCall.NotFound
        return answer(api.sendJson(HttpMethod.Put, path, BlockRequest.serializer(), BlockRequest(note?.trim()?.takeIf { it.isNotEmpty() }), AccessChangeResponse.serializer())).unit()
    }

    override suspend fun unblock(userId: String, scope: BlockScope): ShareCall<Unit> {
        val path = blockPath(userId, scope) ?: return ShareCall.NotFound
        return applied(HttpMethod.Delete, path)
    }
}

/** At most this many access commands go in one `…/access/commands` call (core `AccessCommandsRequest`). */
private const val MAX_COMMANDS_PER_CALL: Int = 20
