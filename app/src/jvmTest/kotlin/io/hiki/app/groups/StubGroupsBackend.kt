package io.hiki.app.groups

import io.hiki.app.sharing.ShareCall
import io.hiki.core.accounts.AccessImpactRow
import io.hiki.core.accounts.AccessPreviewResponse
import io.hiki.core.accounts.BlockedSummary
import io.hiki.core.accounts.BlocksResponse
import io.hiki.core.accounts.GroupDetail
import io.hiki.core.accounts.GroupManagerSummary
import io.hiki.core.accounts.GroupMemberSummary
import io.hiki.core.accounts.GroupReach
import io.hiki.core.accounts.GroupRef
import io.hiki.core.accounts.GroupScopeRef
import io.hiki.core.accounts.GroupSummary
import io.hiki.core.accounts.GroupWithRole
import io.hiki.core.accounts.GuestSummary
import io.hiki.core.accounts.MemberDetail
import io.hiki.core.accounts.MemberGroupRow
import io.hiki.core.accounts.MemberRoleSources
import io.hiki.core.accounts.MemberSummary
import io.hiki.core.accounts.MembersResponse
import io.hiki.core.accounts.PeopleResponse
import io.hiki.core.accounts.PersonKinds
import io.hiki.core.accounts.PersonSummary
import io.hiki.core.accounts.ReachEntry
import io.hiki.core.accounts.SsoRef
import io.hiki.core.accounts.SubjectRef
import io.hiki.core.accounts.WorkspaceGroupsResponse

/**
 * TEMPORARY (tests only, until the groups UI is tested against a running server): an in-memory [GroupsBackend] with the
 * people and groups of the approved reference (Protiki/groups/groups.html, "Ontic Labs" in "Ontic", signed in as Jan,
 * an Ontic admin). Members are computed like the server's: a direct role, the roles of their groups, the highest
 * wins; blocks take people out. Every call answers at once; [calls] records the mutations.
 */
class StubGroupsBackend(
    /** False: the server has no group, member-role or delete previews yet (the screens confirm without the list). */
    private val previewsAvailable: Boolean = true,
) : GroupsBackend {
    override val workspaceId: String = "ws-ontic-labs"
    override val organizationId: String = ORG

    /** The members' answer says a personal workspace (M9.2's `MembersResponse.personal`, the screens' truth). */
    var personal: Boolean = false

    /** Mutations in order: "addGroupMember reviewers lea", "setGroupRole engineering editor", "block noah workspace"… */
    val calls = mutableListOf<String>()

    private class User(val id: String, val username: String, val name: String)

    private val users = listOf(
        User(JAN, "jan", "Jan"), User(MIRA, "mira.k", "Mira Kovač"), User(TOMAS, "tomas", "Tomás Ruiz"), User(BEN, "ben.h", "Ben Hartmann"),
        User(LEA, "lea", "Lea Brandt"), User(PRIYA, "priya", "Priya Shah"), User(FELIX, "felix.w", "Felix Wong"), User("omar", "omar", "Omar Haddad"),
        User("ines", "ines", "Ines Moreau"), User("kai", "kai", "Kai Berg"), User("rosa", "rosa", "Rosa Lind"), User(NOAH, "noah.f", "Noah Fischer"),
        User(HENRIK, "henrik", "Henrik Lund"), User(ANNA, "anna.n", "Anna Novak"), User("sam", "sam.reed", "Sam Reed"), User("olga", "olga.b", "Olga Brenner"),
    ).associateBy { it.id }

    private fun user(id: String): User = users.getValue(id)

    private class Group(
        val id: String,
        var name: String,
        var organizationScope: Boolean,
        val members: MutableList<String>,
        val managers: MutableList<String>,
        var role: String?,
        val pages: Int,
        val sso: Boolean = false,
        val usableOnly: Boolean = false,
        /** An organization group added here with No role (M9.3 Add) counts as here. */
        var here: Boolean = false,
    )

    private val groups = mutableListOf(
        Group(REVIEWERS, "Reviewers", false, mutableListOf(BEN, ANNA, LEA), mutableListOf(JAN, MIRA), role = null, pages = 2),
        Group(ENGINEERING, "Engineering", true, mutableListOf(TOMAS, LEA, PRIYA, FELIX, "omar", "ines", "kai", "rosa", NOAH, JAN, HENRIK), mutableListOf(JAN), role = "viewer", pages = 1),
        Group(BOARD, "Board", true, mutableListOf(JAN, "olga", HENRIK, MIRA), mutableListOf(), role = null, pages = 1, sso = true),
        Group(DESIGN_GUILD, "Design guild", true, mutableListOf("olga", "omar", "ines", "kai", LEA), mutableListOf(JAN), role = null, pages = 0, usableOnly = true),
    )

    private val direct = linkedMapOf(MIRA to "admin", TOMAS to "editor", BEN to "viewer")
    private val addedAt = mapOf(MIRA to OCT_3, TOMAS to OCT_12, BEN to NOV_9)

    /** userId → (blocked by, at, organization). */
    private val blocks = linkedMapOf(NOAH to Triple(MIRA, NOV_16, false), HENRIK to Triple(JAN, NOV_14, true))

    private fun scopeOf(group: Group): GroupScopeRef = if (group.organizationScope) GroupScopeRef("org", ORG, "Ontic") else GroupScopeRef("workspace", workspaceId, "Ontic Labs")

    private fun summaryOf(group: Group): GroupSummary = GroupSummary(
        group.id, group.name, scopeOf(group), memberCount = group.members.size, managedByMe = JAN in group.managers || group.organizationScope,
        sso = if (group.sso) SsoRef("okta", "scim", providerName = "Okta") else null,
    )

    private fun refOf(group: Group): GroupRef = GroupRef(group.id, group.name, scopeOf(group))

    private fun groupById(groupId: String): Group? = groups.firstOrNull { it.id == groupId }

    private fun memberSummaryOf(userId: String): MemberSummary? {
        if (userId in blocks) return null
        val person = user(userId)
        if (userId == JAN) return MemberSummary(JAN, person.username, person.name, "admin", MemberRoleSources.ORG_ADMIN)
        val viaGroups = groups.filter { it.role != null && userId in it.members }
        val groupRole = viaGroups.maxByOrNull { roleRank(it.role) }?.role
        val own = direct[userId]
        if (own == null && groupRole == null) return null
        val groupHigher = roleRank(groupRole) > roleRank(own)
        return MemberSummary(
            userId, person.username, person.name,
            role = if (groupHigher) groupRole!! else own!!,
            roleSource = if (groupHigher) MemberRoleSources.GROUP else MemberRoleSources.DIRECT,
            addedAt = addedAt[userId],
            viaGroups = viaGroups.map(::refOf),
            directRole = if (groupHigher) own else null,
        )
    }

    private fun membersResponse(): MembersResponse = MembersResponse(
        members = users.keys.mapNotNull(::memberSummaryOf),
        guests = listOf(GuestSummary(ANNA, "anna.n", "Anna Novak", 2, 1), GuestSummary("sam", "sam.reed", "Sam Reed", 1, 0)) +
            noRole.map { GuestSummary(it, user(it).username, user(it).name, 0, 0) },
        canAdminister = true,
        organizationName = "Ontic",
        blocked = blocks.map { (userId, block) -> BlockedSummary(userId, user(userId).username, user(userId).name, block.first, user(block.first).name, block.second) },
        personal = personal,
    )

    override suspend fun members(): ShareCall<MembersResponse> = ShareCall.Ok(membersResponse())

    override suspend fun addMember(username: String, role: String): ShareCall<MembersResponse> {
        val found = users.values.firstOrNull { it.username == username.trim().removePrefix("@") } ?: return ShareCall.NotFound
        calls += "addMember ${found.username} $role"
        direct[found.id] = role
        return members()
    }

    override suspend fun setMemberRole(userId: String, role: String): ShareCall<MembersResponse> {
        calls += "setMemberRole $userId $role"
        direct[userId] = role
        return members()
    }

    override suspend fun removeMember(userId: String): ShareCall<MembersResponse> {
        calls += "removeMember $userId"
        direct.remove(userId)
        return members()
    }

    private fun preview(name: String, userId: String, before: String, after: String, pages: Int): ShareCall<AccessPreviewResponse> =
        if (!previewsAvailable) {
            ShareCall.NotFound
        } else {
            ShareCall.Ok(
                AccessPreviewResponse(
                    you = AccessImpactRow(SubjectRef("user", JAN), "Jan", you = true, before = "full", after = "full"),
                    changes = listOf(AccessImpactRow(SubjectRef("user", userId), name, before = before, after = after, pagesLost = pages)),
                    unchanged = emptyList(),
                    lowersOwnAccess = false,
                    losesOwnShareRight = false,
                ),
            )
        }

    override suspend fun previewMemberRole(userId: String, role: String?): ShareCall<AccessPreviewResponse> =
        preview(user(userId).name, userId, "edit", if (role == null) "none" else "view", 12)

    override suspend fun memberDetail(userId: String): ShareCall<MemberDetail> {
        val summary = memberSummaryOf(userId) ?: if (userId in blocks) MemberSummary(userId, user(userId).username, user(userId).name, "viewer", MemberRoleSources.DIRECT) else return ShareCall.NotFound
        val reasons = buildList {
            if (summary.roleSource == MemberRoleSources.ORG_ADMIN) add("orgAdmin")
            if (direct[userId] != null) add("direct")
            if (summary.viaGroups.isNotEmpty()) add("group")
        }
        val implicit = summary.roleSource == MemberRoleSources.ORG_ADMIN
        return ShareCall.Ok(
            MemberDetail(
                summary = summary,
                roleReasons = reasons,
                groups = groups.filter { userId in it.members && !it.usableOnly || (it.usableOnly && userId in it.members) }
                    .map { MemberGroupRow(refOf(it), it.role, canRemove = !it.sso) },
                directRole = direct[userId],
                pagesVisible = 214,
                pagesEditable = 12,
                blockable = !implicit,
                orgBlockable = !implicit,
                canAddToGroups = true,
                blocked = userId in blocks,
            ),
        )
    }

    override suspend fun workspaceGroups(): ShareCall<WorkspaceGroupsResponse> = ShareCall.Ok(
        WorkspaceGroupsResponse(
            own = groups.filter { !it.organizationScope }.map { GroupWithRole(summaryOf(it), it.role, it.pages) },
            organization = groups.filter { it.organizationScope && (it.role != null || it.pages > 0 || it.here) }.map { GroupWithRole(summaryOf(it), it.role, it.pages) },
            canCreate = true,
            canCreateOrgGroups = true,
            usable = groups.filter { it.organizationScope }.map(::summaryOf),
        ),
    )

    override suspend fun createGroup(name: String, home: GroupHome): ShareCall<GroupSummary> {
        val organizationScope = home == GroupHome.Organization
        if (groups.any { it.name.equals(name, ignoreCase = true) && it.organizationScope == organizationScope }) return ShareCall.Refused("notPossible", "groupNameTaken")
        calls += "createGroup $name ${home.name.lowercase()}"
        val group = Group("g-${groups.size + 1}", name, organizationScope, mutableListOf(), mutableListOf(JAN), role = null, pages = 0)
        groups += group
        return ShareCall.Ok(summaryOf(group))
    }

    private fun detailOf(group: Group): GroupDetail = GroupDetail(
        summary = summaryOf(group),
        members = group.members.map { userId ->
            GroupMemberSummary(userId, user(userId).username, user(userId).name, if (group.sso) "sso" else "manual", NOV_9, isGuestHere = userId == ANNA, blocked = userId in blocks)
        },
        managers = if (group.sso) null else group.managers.map { GroupManagerSummary(it, user(it).username, user(it).name) },
        canManage = !group.sso,
        canEditMembers = !group.sso,
        canDelete = true,
        canPromote = !group.organizationScope,
    )

    override suspend fun group(groupId: String): ShareCall<GroupDetail> = groupById(groupId)?.let { ShareCall.Ok(detailOf(it)) }
        ?: if (groupId == FAMILY) ShareCall.Ok(GroupDetail(family, members = emptyList(), managers = emptyList(), canManage = true, canEditMembers = true, canDelete = true)) else ShareCall.NotFound

    override suspend fun renameGroup(groupId: String, name: String): ShareCall<GroupDetail> {
        val group = groupById(groupId) ?: return ShareCall.NotFound
        calls += "renameGroup $groupId $name"
        group.name = name
        return ShareCall.Ok(detailOf(group))
    }

    override suspend fun deleteGroup(groupId: String): ShareCall<Unit> {
        calls += "deleteGroup $groupId"
        return if (groups.removeAll { it.id == groupId }) ShareCall.Ok(Unit) else ShareCall.NotFound
    }

    override suspend fun previewDeleteGroup(groupId: String): ShareCall<AccessPreviewResponse> = preview("Anna Novak", ANNA, "edit", "none", 2)

    override suspend fun removeGroupHere(groupId: String): ShareCall<Unit> {
        calls += "removeGroupHere $groupId"
        groupById(groupId)?.let { group ->
            group.role = null
            group.here = false
        }
        agentGroups.remove(groupId)
        return ShareCall.Ok(Unit)
    }

    override suspend fun removeGuest(userId: String): ShareCall<Unit> {
        calls += "removeGuest $userId"
        noRole.remove(userId)
        return ShareCall.Ok(Unit)
    }

    // ---- M9.3: Add, May add agents (TEMPORARY in-memory, like the rest) ----

    /** People and groups who may add agents besides the Admins; Tomás may (the reference's "Agents" tag). */
    private val agentPeople = mutableSetOf(TOMAS)
    private val agentGroups = mutableSetOf(BOARD)
    private val agentLinks = mutableSetOf(L_REVIEWERS)

    /** People added with No role (listed with the guests). */
    private val noRole = mutableListOf<String>()

    override suspend fun agentPermissions(): ShareCall<AgentPermissions> = ShareCall.Ok(AgentPermissions(agentPeople.toSet(), agentGroups.toSet(), agentLinks.toSet()))

    override suspend fun setMayAddAgents(holder: AccessHolder, mayAddAgents: Boolean): ShareCall<Unit> {
        val (set, id) = when (holder) {
            is AccessHolder.Person -> agentPeople to holder.userId
            is AccessHolder.Group -> agentGroups to holder.groupId
            is AccessHolder.Agent -> return ShareCall.NotFound
        }
        calls += "setMayAddAgents $id $mayAddAgents"
        if (mayAddAgents) set += id else set -= id
        return ShareCall.Ok(Unit)
    }

    /** No server undo list ([AddResult.undo] null): the screens undo call by call, as the recorded calls show. */
    override suspend fun add(request: AddRequest): ShareCall<AddResult> {
        calls += "add ${request.picks.joinToString(",") { pick -> if (pick is AddPick.Group) pick.group.id else (pick as AddPick.Person).userId ?: "@" + pick.username }} ${request.role ?: "none"} ${request.mayAddAgents}"
        for (pick in request.picks) {
            when (pick) {
                is AddPick.Person -> {
                    val id = pick.userId ?: users.values.firstOrNull { it.username == pick.username }?.id ?: return ShareCall.NotFound
                    if (request.role != null) direct[id] = request.role else if (id !in noRole) noRole += id
                    if (request.mayAddAgents) agentPeople += id
                }
                is AddPick.Group -> {
                    val group = groupById(pick.group.id) ?: return ShareCall.NotFound
                    group.role = request.role
                    group.here = true
                    if (request.mayAddAgents) agentGroups += group.id
                }
            }
        }
        return ShareCall.Ok(AddResult())
    }

    /** Mira's "Research helper" can view Budget (the reference's member page). */
    override suspend fun agentsHere(userId: String): ShareCall<List<AgentHere>> = ShareCall.Ok(
        if (userId == MIRA) listOf(AgentHere("helper", "Research helper", "Mira Kovač", yours = false, level = "view", pageCount = 1, onlyPageTitle = "Budget")) else emptyList(),
    )

    // ---- M9.2: Who has access of a personal workspace (the reference's "Jan’s notes") ----

    private val family = GroupSummary(FAMILY, "Family", GroupScopeRef("workspace", workspaceId, "Jan’s notes"), memberCount = 4, managedByMe = true)

    override suspend fun whoHasAccess(): ShareCall<WhoHasAccess> = ShareCall.Ok(
        WhoHasAccess(
            people = listOf(
                PersonWithAccess(MIRA, "mira.k", "Mira Kovač", guest = false, pagesVisible = 3, pagesEditable = 1),
                PersonWithAccess(TOMAS, "tomas", "Tomás Ruiz", guest = false, pagesVisible = 1, pagesEditable = 0),
                PersonWithAccess(ANNA, "anna.n", "Anna Novak", guest = true, pagesVisible = 1, pagesEditable = 1),
            ),
            groups = listOf(GroupWithAccess(summaryOf(groupById(ENGINEERING)!!), 2), GroupWithAccess(family, 5)),
            agents = listOf(
                AgentHere("claude", "Claude", "Jan", yours = true, level = "edit", pageCount = 4),
                AgentHere("sorter", "Sorting bot", "Jan", yours = true, level = "edit", pageCount = 0, wholeWorkspace = true),
            ),
        ),
    )

    override suspend fun pagesOf(holder: AccessHolder): ShareCall<GroupReach> = when (holder) {
        is AccessHolder.Person -> if (holder.userId == MIRA) {
            ShareCall.Ok(GroupReach(listOf(ReachEntry("page", workspaceId, "Jan’s notes", "Holidays 2027", "p-holidays", "edit", subpageCount = 2, sharedByName = "Jan"), ReachEntry("page", workspaceId, "Jan’s notes", "Recipes", "p-recipes", "view", sharedByName = "Jan"))))
        } else {
            ShareCall.NotFound
        }
        is AccessHolder.Group -> groupReach(holder.groupId)
        is AccessHolder.Agent -> ShareCall.NotFound
    }

    override suspend fun removeEverywhere(holder: AccessHolder): ShareCall<Unit> {
        calls += "removeEverywhere $holder"
        return ShareCall.Ok(Unit)
    }

    override suspend fun addGroupMember(groupId: String, userId: String?, username: String?): ShareCall<GroupDetail> {
        val group = groupById(groupId) ?: return ShareCall.NotFound
        val id = userId ?: users.values.firstOrNull { it.username == username }?.id ?: return ShareCall.NotFound
        calls += "addGroupMember $groupId $id"
        if (id !in group.members) group.members += id
        return ShareCall.Ok(detailOf(group))
    }

    override suspend fun removeGroupMember(groupId: String, userId: String): ShareCall<GroupDetail> {
        val group = groupById(groupId) ?: return ShareCall.NotFound
        calls += "removeGroupMember $groupId $userId"
        group.members.remove(userId)
        return ShareCall.Ok(detailOf(group))
    }

    override suspend fun addGroupManager(groupId: String, userId: String?, username: String?): ShareCall<GroupDetail> {
        val group = groupById(groupId) ?: return ShareCall.NotFound
        val id = userId ?: users.values.firstOrNull { it.username == username }?.id ?: return ShareCall.NotFound
        calls += "addGroupManager $groupId $id"
        if (id !in group.managers) group.managers += id
        return ShareCall.Ok(detailOf(group))
    }

    override suspend fun removeGroupManager(groupId: String, userId: String): ShareCall<GroupDetail> {
        val group = groupById(groupId) ?: return ShareCall.NotFound
        calls += "removeGroupManager $groupId $userId"
        group.managers.remove(userId)
        return ShareCall.Ok(detailOf(group))
    }

    override suspend fun groupReach(groupId: String): ShareCall<GroupReach> = when (groupId) {
        REVIEWERS -> ShareCall.Ok(
            GroupReach(
                listOf(
                    ReachEntry("page", workspaceId, "Ontic Labs", "Design review", "p-design", "edit", subpageCount = 3),
                    ReachEntry("page", workspaceId, "Ontic Labs", "Budget", "p-budget", "view"),
                ),
            ),
        )
        ENGINEERING -> ShareCall.Ok(
            GroupReach(listOf(ReachEntry("role", workspaceId, "Ontic Labs", level = "viewer"), ReachEntry("page", workspaceId, "Ontic Labs", "Projects", "p-projects", "edit", 4)), hidden = true),
        )
        else -> ShareCall.Ok(GroupReach(emptyList()))
    }

    override suspend fun promoteGroup(groupId: String): ShareCall<GroupDetail> {
        val group = groupById(groupId) ?: return ShareCall.NotFound
        calls += "promoteGroup $groupId"
        group.organizationScope = true
        return ShareCall.Ok(detailOf(group))
    }

    override suspend fun setGroupRole(groupId: String, role: String?): ShareCall<Unit> {
        val group = groupById(groupId) ?: return ShareCall.NotFound
        calls += "setGroupRole $groupId ${role ?: "none"}"
        group.role = role
        return ShareCall.Ok(Unit)
    }

    override suspend fun previewGroupRole(groupId: String, role: String?): ShareCall<AccessPreviewResponse> = preview("Lea Brandt", LEA, "view", if (role == null) "none" else "view", 214)

    override suspend fun people(query: String): ShareCall<PeopleResponse> {
        val text = query.trim().removePrefix("@").lowercase()
        if (text.isEmpty()) return ShareCall.Ok(PeopleResponse(emptyList()))
        return ShareCall.Ok(
            PeopleResponse(
                users.values.filter { it.username.startsWith(text) || it.name.lowercase().startsWith(text) }
                    .map { PersonSummary(it.id, it.username, it.name, if (memberSummaryOf(it.id) != null) PersonKinds.MEMBER else PersonKinds.ORG_MEMBER) },
            ),
        )
    }

    override suspend fun blocks(): ShareCall<BlocksResponse> = ShareCall.Ok(BlocksResponse(membersResponse().blocked))

    override suspend fun organizationBlocks(): ShareCall<BlocksResponse> =
        ShareCall.Ok(BlocksResponse(membersResponse().blocked.filter { blocks[it.userId]?.third == true }))

    override suspend fun blockPreview(userId: String, scope: BlockScope): ShareCall<AccessPreviewResponse> =
        ShareCall.Ok(
            AccessPreviewResponse(
                you = AccessImpactRow(SubjectRef("user", JAN), "Jan", you = true, before = "full", after = "full"),
                changes = listOf(AccessImpactRow(SubjectRef("user", userId), user(userId).name, before = "view", after = "none", pagesLost = if (scope == BlockScope.Organization) 260 else 214)),
                unchanged = emptyList(),
                lowersOwnAccess = false,
                losesOwnShareRight = false,
            ),
        )

    override suspend fun block(userId: String, scope: BlockScope, note: String?): ShareCall<Unit> {
        calls += "block $userId ${scope.name.lowercase()}${note?.let { " $it" }.orEmpty()}"
        blocks[userId] = Triple(JAN, NOV_17, scope == BlockScope.Organization)
        return ShareCall.Ok(Unit)
    }

    override suspend fun unblock(userId: String, scope: BlockScope): ShareCall<Unit> {
        calls += "unblock $userId ${scope.name.lowercase()}"
        blocks.remove(userId)
        return ShareCall.Ok(Unit)
    }

    // ---- Invite links (ui-groups.md §1.5): "Editor · Reviewers" (3 of 10, until 1 December, by Jan) and a used-up "Viewer" ----

    private class Link(
        val id: String,
        val role: String?,
        val groupIds: List<String>,
        var maxUses: Int,
        val useCount: Int,
        var expiresAt: Long,
        val createdBy: String,
        val createdAt: Long,
        var revoked: Boolean = false,
        var token: String,
        val joined: MutableList<Pair<String, Boolean>> = mutableListOf(),
    )

    private val links = mutableListOf(
        Link(L_REVIEWERS, "editor", listOf(REVIEWERS), maxUses = 10, useCount = 3, expiresAt = DEC_1, createdBy = JAN, createdAt = NOV_14, token = "T7vQ2mXp9LkA", joined = mutableListOf(BEN to false, "olga" to true, PRIYA to false)),
        Link(L_VIEWER, "viewer", emptyList(), maxUses = 10, useCount = 10, expiresAt = NOV_24, createdBy = MIRA, createdAt = NOV_10, token = "Bq8sN1cV4rTe"),
    )

    private fun summaryOf(link: Link): io.hiki.core.accounts.InviteLinkSummary = io.hiki.core.accounts.InviteLinkSummary(
        id = link.id,
        scope = io.hiki.core.accounts.InviteLinkScopeRef("workspace", workspaceId, "Ontic Labs"),
        role = link.role,
        groups = link.groupIds.mapNotNull { groupById(it)?.let(::refOf) },
        maxUses = link.maxUses,
        useCount = link.useCount,
        expiresAt = link.expiresAt,
        createdBy = link.createdBy,
        createdByName = user(link.createdBy).name,
        createdAt = link.createdAt,
        status = when {
            link.revoked -> io.hiki.core.accounts.InviteLinkStatuses.REVOKED
            link.useCount >= link.maxUses -> io.hiki.core.accounts.InviteLinkStatuses.USED_UP
            else -> io.hiki.core.accounts.InviteLinkStatuses.ACTIVE
        },
    )

    private fun detailOf(link: Link): io.hiki.core.accounts.InviteLinkDetail = io.hiki.core.accounts.InviteLinkDetail(
        summaryOf(link),
        link.joined.map { (userId, fresh) -> io.hiki.core.accounts.InviteLinkJoined(userId, user(userId).username, user(userId).name, NOV_16, newAccount = fresh) },
    )

    private fun linkById(linkId: String): Link? = links.firstOrNull { it.id == linkId }

    override suspend fun inviteLinks(): ShareCall<io.hiki.core.accounts.InviteLinksResponse> = ShareCall.Ok(
        io.hiki.core.accounts.InviteLinksResponse(
            links = links.filter { !it.revoked }.map(::summaryOf),
            canCreate = true,
            newAccountsAllowed = true,
            canAddToOrganization = true,
            groups = groups.filter { !it.organizationScope }.map(::summaryOf),
            mayInviteGuests = guestInviteRefusal == null,
            guestInviteRefusal = guestInviteRefusal,
            guestsPerMember = 20.takeIf { guestInviteRefusal == io.hiki.core.accounts.GuestRefusals.GUEST_LIMIT_REACHED },
        ),
    )

    /** Member | Guest: why the caller may not choose Guest (null: they may), and the last link request. */
    var guestInviteRefusal: String? = null
    var lastInviteLinkRequest: io.hiki.core.accounts.CreateInviteLinkRequest? = null

    override suspend fun createInviteLink(request: io.hiki.core.accounts.CreateInviteLinkRequest, mayAddAgents: Boolean): ShareCall<io.hiki.core.accounts.InviteLinkCreated> {
        val created = createInviteLink(request)
        if (created is ShareCall.Ok && mayAddAgents) {
            agentLinks += created.value.link.id
            calls += "linkMayAddAgents ${created.value.link.id}"
        }
        return created
    }

    override suspend fun createInviteLink(request: io.hiki.core.accounts.CreateInviteLinkRequest): ShareCall<io.hiki.core.accounts.InviteLinkCreated> {
        calls += "createInviteLink ${request.role ?: "groups"} ${request.groups.joinToString(",")} ${request.maxUses}"
        lastInviteLinkRequest = request
        val link = Link("l-${links.size + 1}", request.role, request.groups, request.maxUses, 0, request.expiresAt, JAN, NOW, token = "N3wT0k3nAbCd")
        links += link
        return ShareCall.Ok(io.hiki.core.accounts.InviteLinkCreated(summaryOf(link), "https://cloud.onticlabs.io/join/${link.token}"))
    }

    override suspend fun inviteLink(linkId: String): ShareCall<io.hiki.core.accounts.InviteLinkDetail> = linkById(linkId)?.let { ShareCall.Ok(detailOf(it)) } ?: ShareCall.NotFound

    override suspend fun updateInviteLink(linkId: String, request: io.hiki.core.accounts.UpdateInviteLinkRequest): ShareCall<io.hiki.core.accounts.InviteLinkDetail> {
        val link = linkById(linkId) ?: return ShareCall.NotFound
        calls += "updateInviteLink $linkId ${request.maxUses} ${request.expiresAt}"
        request.maxUses?.let { link.maxUses = it }
        request.expiresAt?.let { link.expiresAt = it }
        return ShareCall.Ok(detailOf(link))
    }

    override suspend fun revokeInviteLink(linkId: String): ShareCall<Unit> {
        val link = linkById(linkId) ?: return ShareCall.NotFound
        calls += "revokeInviteLink $linkId"
        link.revoked = true
        return ShareCall.Ok(Unit)
    }

    override suspend fun restoreInviteLink(linkId: String): ShareCall<io.hiki.core.accounts.InviteLinkDetail> {
        val link = linkById(linkId) ?: return ShareCall.NotFound
        calls += "restoreInviteLink $linkId"
        link.revoked = false
        return ShareCall.Ok(detailOf(link))
    }

    override suspend fun resetInviteLink(linkId: String): ShareCall<io.hiki.core.accounts.InviteLinkAddress> {
        val link = linkById(linkId) ?: return ShareCall.NotFound
        calls += "resetInviteLink $linkId"
        link.token = "R3s3tT0k3nXy"
        return ShareCall.Ok(io.hiki.core.accounts.InviteLinkAddress("https://cloud.onticlabs.io/join/${link.token}"))
    }

    override suspend fun inviteLinkAddress(linkId: String): ShareCall<io.hiki.core.accounts.InviteLinkAddress> =
        linkById(linkId)?.let { ShareCall.Ok(io.hiki.core.accounts.InviteLinkAddress("https://cloud.onticlabs.io/join/${it.token}")) } ?: ShareCall.NotFound

    override suspend fun removeJoined(linkId: String, userId: String): ShareCall<io.hiki.core.accounts.InviteLinkDetail> {
        val link = linkById(linkId) ?: return ShareCall.NotFound
        calls += "removeJoined $linkId $userId"
        link.joined.removeAll { it.first == userId }
        return ShareCall.Ok(detailOf(link))
    }

    companion object {
        const val L_REVIEWERS = "l-reviewers"
        const val L_VIEWER = "l-viewer"
        const val NOV_10 = 1_794_268_800_000L
        const val NOV_24 = 1_795_478_400_000L
        const val DEC_1 = 1_796_083_200_000L
        const val ORG = "org-ontic"
        const val JAN = "jan"
        const val MIRA = "mira"
        const val TOMAS = "tomas"
        const val BEN = "ben"
        const val LEA = "lea"
        const val PRIYA = "priya"
        const val FELIX = "felix"
        const val NOAH = "noah"
        const val HENRIK = "henrik"
        const val ANNA = "anna"
        const val REVIEWERS = "reviewers"
        const val ENGINEERING = "engineering"
        const val BOARD = "board"
        const val DESIGN_GUILD = "design-guild"
        const val FAMILY = "family"

        /** 2026-11-17 12:00 UTC: "today" of the reference. */
        const val NOW = 1_794_916_800_000L
        const val OCT_3 = 1_790_985_600_000L
        const val OCT_12 = 1_791_763_200_000L
        const val NOV_9 = 1_794_182_400_000L
        const val NOV_14 = 1_794_614_400_000L
        const val NOV_16 = 1_794_787_200_000L
        const val NOV_17 = 1_794_873_600_000L
    }
}
