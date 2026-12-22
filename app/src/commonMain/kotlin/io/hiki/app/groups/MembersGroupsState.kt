package io.hiki.app.groups

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.hiki.app.sharing.ShareCall
import io.hiki.app.sharing.valueOrNull
import io.hiki.core.accounts.AccessPreviewResponse
import io.hiki.core.accounts.GroupDetail
import io.hiki.core.accounts.GroupReach
import io.hiki.core.accounts.GroupSummary
import io.hiki.core.accounts.GroupWithRole
import io.hiki.core.accounts.MemberDetail
import io.hiki.core.accounts.MemberSummary
import io.hiki.core.accounts.MembersResponse
import io.hiki.core.accounts.PersonSummary
import io.hiki.core.accounts.WorkspaceGroupsResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.launch

/*
 * Settings → Members & Groups (hiki/docs/ui-groups.md §1, without invite links' own pages): what the page, the group
 * and member pages and their dialogs show, and every action, over a [GroupsBackend]. The state lives while Settings is
 * open (the tab is remembered there); the composables only read it and call its functions.
 */

/** The tabs of Members & Groups (ui-groups.md §1 alternative A); Invite links for Admins only. */
enum class MembersTab(val label: String) { Members("Members"), Groups("Groups"), InviteLinks("Invite links") }

/**
 * The organization of an organization workspace: its [id] (null when unknown), [name] ("Ontic") and whether the caller
 * is one of its Owners or Admins ([administers]: "All of Ontic" choices, organization Unblock).
 */
data class OrganizationContext(val id: String?, val name: String, val administers: Boolean)

/** What the page needs from Settings around it: snackbars and navigation between its pages. */
interface MembersGroupsHost {
    /** Shows a snackbar; true when its action ([actionLabel], "Undo") was used. */
    suspend fun showSnackbar(message: String, actionLabel: String? = null): Boolean

    /** Opens a group's page (one level deeper). */
    fun openGroup(groupId: String)

    /** Opens a member's page. */
    fun openMember(userId: String)

    /** Back to Members & Groups (after a group was deleted). */
    fun backToList()

    /** Copies text (an invite link's address). */
    fun copyText(text: String) {}

    /** Opens an invite link's page (§1.5). */
    fun openInviteLink(linkId: String) {}

    /** Opens New invite link (§1.5). */
    fun openNewInviteLink() {}

    /** "Create a shared workspace" of Who has access (ui-agents.md §2): opens New shared workspace. */
    fun createSharedWorkspace() {}
}

/** A dialog over Settings (ui-groups.md §1.4, §1.7, and the previews of lowering or removing access). */
sealed interface GroupsDialog {
    /** "Add to <workspace>" (ui-agents.md §1, M9.3): people and groups, a role and May add agents, in one step. */
    data object Add : GroupsDialog

    /**
     * The Pages dialog of Who has access (ui-agents.md §2): where [holder] ([name]) has access here; [reach] null while
     * loading or when the server can't list it ([missing]).
     */
    data class Pages(val holder: AccessHolder, val name: String, val reach: GroupReach? = null, val missing: Boolean = false) : GroupsDialog

    /** New group (§1.4). */
    data object NewGroup : GroupsDialog

    /** Rename (§1.4). */
    data class Rename(val groupId: String, val name: String) : GroupsDialog

    /** Delete with What changes (§1.4); [preview] null while loading or when the server has none ([previewMissing]). */
    data class Delete(val group: GroupSummary, val pageCount: Int, val preview: AccessPreviewResponse? = null, val previewMissing: Boolean = false) : GroupsDialog

    /** Add people to a group, or ([managers]) a manager (§1.4 Add people, §1.3 Add a manager). */
    data class AddPeople(val groupId: String, val groupName: String, val managers: Boolean = false) : GroupsDialog

    /** Block with What changes (§1.7). */
    data class Block(
        val userId: String,
        val name: String,
        val scope: BlockScope,
        val organizationBlockable: Boolean,
        val preview: AccessPreviewResponse? = null,
        val previewMissing: Boolean = false,
        val note: String = "",
    ) : GroupsDialog

    /**
     * A change that reaches several people, previewed (What changes): a group's role lowered or removed, a member's
     * direct role removed. [action] runs on confirm.
     */
    data class Confirm(
        val title: String,
        val lede: String,
        val confirmLabel: String,
        val destructive: Boolean,
        val preview: AccessPreviewResponse? = null,
        val previewMissing: Boolean = false,
        /** False for a confirmation without What changes (a small dialog). */
        val previews: Boolean = true,
        val action: suspend () -> Unit,
    ) : GroupsDialog
}

/**
 * The state of Members & Groups for one workspace ([workspaceName]; [organization] null for a personal one). Every
 * call runs in [scope]; results land in the observable fields. [myUsername] tags "You".
 */
@Stable
class MembersGroupsState(
    val backend: GroupsBackend,
    val workspaceName: String,
    val organization: OrganizationContext?,
    val serverName: String,
    val myUsername: String?,
    private val host: MembersGroupsHost,
    internal val scope: CoroutineScope,
    /**
     * The account's agents API (M9.6): Who has access's Agents and a member page's "<name>’s agents here" come from
     * it when it answers; else (null, or a server without agents) from [backend]'s lists.
     */
    private val agents: io.hiki.app.agents.AgentsBackend? = null,
) {
    /** The open tab (kept while Settings is open). */
    var tab: MembersTab by mutableStateOf(MembersTab.Members)

    var members: MembersResponse? by mutableStateOf(null)
        private set

    var groups: WorkspaceGroupsResponse? by mutableStateOf(null)
        private set

    /** Ids of organization blocks among [MembersResponse.blocked] (known to the organization's admins only). */
    var organizationBlockIds: Set<String> by mutableStateOf(emptySet())
        private set

    var loadError: String? by mutableStateOf(null)
        private set

    /** Groups' pages and reach by group id, members' pages by user id (loaded when opened). */
    val groupDetails = mutableStateMapOf<String, GroupDetail>()
    val groupReaches = mutableStateMapOf<String, GroupReach>()
    val memberDetails = mutableStateMapOf<String, MemberDetail>()

    /** A page that couldn't load ("That group is no longer here"), by group or user id. */
    val pageErrors = mutableStateMapOf<String, String>()

    /** The Invite links tab and its pages (§1.5). */
    val invites: InviteLinksState = InviteLinksState(this)

    /** Opens an invite link's page. */
    fun openInviteLinkPage(linkId: String) = host.openInviteLink(linkId)

    /** Opens New invite link. */
    fun openNewInviteLinkPage() = host.openNewInviteLink()

    var dialog: GroupsDialog? by mutableStateOf(null)

    /** True while a dialog's confirming call runs (its button disables). */
    var busy: Boolean by mutableStateOf(false)
        private set

    /**
     * A personal workspace: pages only, never roles (accounts.md "Decided 2026-11-19" 15); its page is Who has access
     * instead of Members & Groups (ui-agents.md §2). The server's [MembersResponse.personal] once the lists answered;
     * until then the switcher's guess (no organization).
     */
    val personal: Boolean get() = members?.personal ?: (organization == null)

    /** The page's name: "Who has access" in a personal workspace, else "Members & Groups" (sidebar, crumbs). */
    val pageName: String get() = if (personal) WHO_HAS_ACCESS else MEMBERS_AND_GROUPS

    /** The caller administers this workspace (role buttons, Add, Blocked, Invite links); never in a personal one. */
    val canAdminister: Boolean get() = !personal && members?.canAdminister == true

    /** Who may add agents here besides the Admins (M9.3); empty until the server lists it. */
    var agentPermissions: AgentPermissions by mutableStateOf(AgentPermissions())
        private set

    /** Who has access of a personal workspace (M9.2); null while loading or in a shared workspace. */
    var whoHasAccess: WhoHasAccess? by mutableStateOf(null)
        private set

    /** "<name>’s agents here" of the member pages opened, by user id (empty until agents exist, M9.4). */
    val agentsHere = mutableStateMapOf<String, List<AgentHere>>()

    /** The Add dialog's picks and choices while it is open (a fresh one each time it opens). */
    var addForm: AddForm by mutableStateOf(AddForm())
        private set

    /** True when [member] may add their own agents here: Admins always, else as the server says. */
    fun mayAddAgents(member: MemberSummary): Boolean = member.role == "admin" || member.userId in agentPermissions.people

    /**
     * "Through Engineering" (and "Through Engineering and Board") when [detail]'s person may add agents here only through
     * groups (`MemberDetail.mayAddAgentsViaGroups`, `mayAddAgentsSource` `group`), not by their own switch; else null.
     */
    fun mayAddAgentsThroughGroups(detail: MemberDetail): String? {
        if (detail.summary.role == "admin" || mayAddAgents(detail.summary)) return null
        val groups = detail.mayAddAgentsViaGroups.ifEmpty { return null }
        return "Through ${io.hiki.app.sharing.joinNames(groups.map { it.name })}"
    }

    /** True when everyone in [group] may add agents here: an Admin group always, else as the server says. */
    fun mayAddAgents(group: GroupWithRole): Boolean = group.role == "admin" || group.group.id in agentPermissions.groups

    /** The tabs the caller has: Invite links for Admins only. */
    val tabs: List<MembersTab> get() = if (canAdminister) MembersTab.entries else listOf(MembersTab.Members, MembersTab.Groups)

    /** Every group the screens know by id (own, organization ones here and usable ones). */
    fun groupSummary(groupId: String): GroupSummary? = groups?.let { response ->
        (response.own + response.organization).firstOrNull { it.group.id == groupId }?.group ?: response.usable.firstOrNull { it.id == groupId }
    } ?: groupDetails[groupId]?.summary

    /** A group's role here ([GroupWithRole.role]), or null. */
    fun groupRole(groupId: String): String? = groups?.let { response -> (response.own + response.organization).firstOrNull { it.group.id == groupId }?.role }

    fun member(userId: String): MemberSummary? = members?.members?.firstOrNull { it.userId == userId } ?: memberDetails[userId]?.summary

    internal fun failure(call: ShareCall<*>): String = when (call) {
        is ShareCall.Refused -> groupsFailureText(call.error, call.reason, serverName)
        ShareCall.Offline -> groupsFailureText("offline", null, serverName)
        ShareCall.NotFound -> groupsFailureText("notFound", null, serverName)
        ShareCall.SignedOut -> "You're signed out of $serverName"
        is ShareCall.RateLimited -> "Too many changes at once. Try again in a moment"
        is ShareCall.Ok -> ""
    }

    internal suspend fun say(message: String, actionLabel: String? = null): Boolean = host.showSnackbar(message, actionLabel)

    /** Opens a group's page (rows, "N more through", "Open <group>"). */
    fun openGroupPage(groupId: String) = host.openGroup(groupId)

    /** Opens a member's page. */
    fun openMemberPage(userId: String) = host.openMember(userId)

    /** Back to Members & Groups. */
    fun backToList() = host.backToList()

    fun copyText(text: String) = host.copyText(text)

    // ---------------------------------------------------------------------------------------------------------------
    // Loading

    private var loadStarted = false

    /** Loads the lists once (every page of Members & Groups needs them: the caller's rights come with them). */
    fun ensureLoaded() {
        if (loadStarted) return
        load()
    }

    /** Loads the members (with guests and blocked people) and the groups; the organization's blocks for its admins. */
    fun load() {
        loadStarted = true
        scope.launch {
            val membersCall = async { backend.members() }
            val groupsCall = async { backend.workspaceGroups() }
            val agentsCall = async { backend.agentPermissions() }
            val whoCall = if (personal) async { loadWhoHasAccess() } else null
            when (val answer = membersCall.await()) {
                is ShareCall.Ok -> {
                    members = answer.value
                    loadError = null
                }
                else -> loadError = failure(answer)
            }
            groupsCall.await().valueOrNull()?.let { groups = it }
            agentsCall.await().valueOrNull()?.let { agentPermissions = it }
            // The switcher guessed shared, the server says personal: Who has access after all.
            val whoAnswer = whoCall?.await() ?: if (personal) loadWhoHasAccess() else null
            if (whoAnswer != null && personal) {
                when (val answer = whoAnswer) {
                    is ShareCall.Ok -> {
                        whoHasAccess = answer.value
                        loadError = null
                    }
                    else -> if (loadError == null && members == null) loadError = failure(answer)
                }
            }
            if (organization?.administers == true && members?.blocked?.isNotEmpty() == true) {
                organizationBlockIds = backend.organizationBlocks().valueOrNull()?.blocked?.map { it.userId }?.toSet().orEmpty()
            }
        }
    }

    private suspend fun reloadLists() {
        backend.members().valueOrNull()?.let { members = it }
        backend.workspaceGroups().valueOrNull()?.let { groups = it }
        backend.agentPermissions().valueOrNull()?.let { agentPermissions = it }
        if (personal) loadWhoHasAccess().valueOrNull()?.let { whoHasAccess = it }
        if (organization?.administers == true) {
            organizationBlockIds = backend.organizationBlocks().valueOrNull()?.blocked?.map { it.userId }?.toSet().orEmpty()
        }
    }

    /** Loads a group's page and where it has access. */
    fun loadGroup(groupId: String) {
        scope.launch {
            when (val answer = backend.group(groupId)) {
                is ShareCall.Ok -> {
                    groupDetails[groupId] = answer.value
                    pageErrors.remove(groupId)
                }
                else -> pageErrors[groupId] = if (answer == ShareCall.NotFound) "That group is no longer here" else failure(answer)
            }
            backend.groupReach(groupId).valueOrNull()?.let { groupReaches[groupId] = it }
        }
    }

    /** Loads a member's page. */
    fun loadMember(userId: String) {
        scope.launch {
            when (val answer = backend.memberDetail(userId)) {
                is ShareCall.Ok -> {
                    memberDetails[userId] = answer.value
                    pageErrors.remove(userId)
                }
                else -> pageErrors[userId] = if (answer == ShareCall.NotFound) "They're no longer a member here" else failure(answer)
            }
            loadAgentsHere(userId)?.let { agentsHere[userId] = it }
        }
    }

    /** The agents with access in this workspace from the agents API (M9.6); null when it has none to say. */
    private suspend fun agentsInWorkspace(): List<AgentHere>? = agents?.agentsInWorkspace(backend.workspaceId)?.valueOrNull()

    /** Who has access, its Agents from the agents API when it answers (only the owner's agents reach a personal workspace). */
    private suspend fun loadWhoHasAccess(): io.hiki.app.sharing.ShareCall<WhoHasAccess> {
        val answer = backend.whoHasAccess()
        val inWorkspace = agentsInWorkspace() ?: return answer
        return if (answer is io.hiki.app.sharing.ShareCall.Ok) io.hiki.app.sharing.ShareCall.Ok(answer.value.copy(agents = inWorkspace.filter { it.yours })) else answer
    }

    /** "<name>’s agents here": [userId]'s agents from the agents API when it answers, else from the groups API. */
    private suspend fun loadAgentsHere(userId: String): List<AgentHere>? =
        agentsInWorkspace()?.filter { it.ownerUserId == userId } ?: backend.agentsHere(userId).valueOrNull()

    private suspend fun refreshGroup(groupId: String, detail: GroupDetail? = null) {
        (detail ?: backend.group(groupId).valueOrNull())?.let { groupDetails[groupId] = it }
        backend.groupReach(groupId).valueOrNull()?.let { groupReaches[groupId] = it }
    }

    private suspend fun refreshMember(userId: String) {
        if (userId in memberDetails) backend.memberDetail(userId).valueOrNull()?.let { memberDetails[userId] = it }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Members (§1.1, §1.6)

    // ---------------------------------------------------------------------------------------------------------------
    // Add (ui-agents.md §1, M9.3): one picker for people and groups, a role (Viewer by default), May add agents.

    /** Opens "Add to <workspace>" with a fresh form. */
    fun openAdd() {
        addForm = AddForm()
        dialog = GroupsDialog.Add
    }

    /** The server's people for the Add picker's [query] (exact usernames of anyone, prefixes of people here). */
    suspend fun findPeopleToAdd(query: String) {
        val form = addForm
        form.found = if (query.isBlank()) emptyList() else backend.people(query).valueOrNull()?.people.orEmpty()
    }

    /** The people the Add picker offers for its query: not picked yet; members are shown but can't be picked ("Here"). */
    fun addPeopleCandidates(): List<io.hiki.core.accounts.PersonSummary> {
        val form = addForm
        if (form.query.isBlank()) return emptyList()
        return form.found.filter { person -> form.picks.none { it is AddPick.Person && (it.userId == person.userId || it.username == person.username) } }.take(ADD_PEOPLE_SHOWN)
    }

    /**
     * The groups the Add picker offers (ui-agents.md §1 "workspace groups and the server's groups"): this workspace's,
     * those with access here and the usable ones, matching the query (all of them before anything is typed and
     * picked); a group with a role here can't be picked again ("Here").
     */
    fun addGroupCandidates(): List<AddGroupCandidate> {
        val form = addForm
        val response = groups ?: return emptyList()
        if (form.picks.isNotEmpty() && form.query.isBlank()) return emptyList()
        val text = form.query.trim().lowercase()
        val here = (response.own + response.organization).associateBy { it.group.id }
        return (response.own.map { it.group } + response.organization.map { it.group } + response.usable).distinctBy { it.id }
            .filter { group -> form.picks.none { it is AddPick.Group && it.group.id == group.id } }
            .filter { group -> text.isEmpty() || group.name.lowercase().split(' ').any { it.startsWith(text) } }
            .map { group -> AddGroupCandidate(group, here = group.id in here, role = here[group.id]?.role) }
    }

    /** Picks [pick] as a chip; the list hides until something is typed again. */
    fun pickToAdd(pick: AddPick) {
        val form = addForm
        if (form.picks.any { it == pick }) return
        form.picks += pick
        form.query = ""
        form.found = emptyList()
        form.error = null
    }

    /** Enter in the picker: the first match, else the exact username typed. */
    fun pickTypedToAdd() {
        val form = addForm
        val text = form.query.trim().removePrefix("@")
        if (text.isEmpty()) return
        val person = addPeopleCandidates().firstOrNull { members?.members?.none { member -> member.userId == it.userId } != false }
        val group = addGroupCandidates().firstOrNull { it.role == null }
        when {
            person != null -> pickToAdd(AddPick.Person(person.userId, person.username, person.name.ifBlank { person.username }, guest = person.kind == io.hiki.core.accounts.PersonKinds.GUEST))
            group != null -> pickToAdd(AddPick.Group(group.group))
            else -> pickToAdd(AddPick.Person(null, text, "@$text"))
        }
    }

    /** Add: everyone picked gets the role and May add agents at once; the snackbar's Undo takes it back. */
    fun confirmAdd() {
        val form = addForm
        if (form.picks.isEmpty() || busy) return
        val role = form.role
        val request = AddRequest(form.picks.toList(), role, mayAddAgents = role != "admin" && form.mayAddAgents)
        val membersBefore = members?.members.orEmpty().map { it.userId }.toSet()
        val guestsBefore = members?.guests.orEmpty().map { it.userId }.toSet()
        val here = groups?.let { response -> (response.own + response.organization).associateBy { it.group.id } }.orEmpty()
        val agentGroupsBefore = here.values.filter(::mayAddAgents).map { it.group.id }.toSet()
        scope.launch {
            busy = true
            when (val answer = backend.add(request)) {
                is ShareCall.Ok -> {
                    dialog = null
                    tab = if (request.picks.all { it is AddPick.Group }) MembersTab.Groups else MembersTab.Members
                    reloadLists()
                    busy = false
                    if (say(addedText(request), "Undo")) {
                        val undo = answer.value.undo
                        if (undo != null) undoAdd(undo) else undoAdd(request, membersBefore, guestsBefore, here, agentGroupsBefore)
                    }
                }
                is ShareCall.Refused -> form.error = if (answer.reason == NOT_AVAILABLE_YET) addNotAvailableText(request) else failure(answer)
                ShareCall.NotFound -> form.error = request.picks.filterIsInstance<AddPick.Person>().firstOrNull { it.userId == null }
                    ?.let { "No account @${it.username} on $serverName" } ?: failure(answer)
                else -> form.error = failure(answer)
            }
            busy = false
        }
    }

    /** "Added Noah Fischer and Design guild as viewers, who may add agents. Nobody gets an invitation; they have access now". */
    internal fun addedText(request: AddRequest): String {
        val names = request.picks.map { it.name }
        val who = when (names.size) {
            1 -> names[0]
            else -> names.dropLast(1).joinToString(", ") + " and " + names.last()
        }
        val what = when {
            request.role == null -> "with no role"
            names.size == 1 -> "as ${roleWithArticle(request.role)}"
            else -> "as ${request.role}s"
        }
        val agents = if (request.mayAddAgents) ", who may add agents" else ""
        return "Added $who $what$agents. Nobody gets an invitation; they have access now"
    }

    private fun addNotAvailableText(request: AddRequest): String = when {
        request.mayAddAgents -> "$serverName can’t give May add agents yet. Turn it off to add now"
        request.role == null -> "$serverName can’t add with No role yet. Pick a role to add now"
        else -> groupsFailureText(null, NOT_AVAILABLE_YET, serverName)
    }

    /** Undo of Add with the server's list of what everyone had before (`members/set`), as one batch. */
    private suspend fun undoAdd(undo: List<io.hiki.core.accounts.WorkspaceAccessChange>) {
        val answer = backend.setWorkspaceAccess(undo)
        reloadLists()
        if (answer !is ShareCall.Ok) say(failure(answer))
    }

    /**
     * Undo of Add call by call, for a backend without the server's undo list: people who weren't here go again, each
     * group gets back its role (or leaves, if it wasn't here).
     */
    private suspend fun undoAdd(request: AddRequest, membersBefore: Set<String>, guestsBefore: Set<String>, here: Map<String, GroupWithRole>, agentGroupsBefore: Set<String>) {
        val now = members
        for (pick in request.picks) {
            when (pick) {
                is AddPick.Person -> {
                    val userId = pick.userId
                        ?: now?.members?.firstOrNull { it.username == pick.username }?.userId
                        ?: now?.guests?.firstOrNull { it.username == pick.username }?.userId
                        ?: continue
                    when {
                        request.role != null && userId !in membersBefore -> backend.removeMember(userId)
                        request.role == null && userId !in membersBefore && userId !in guestsBefore -> backend.removeGuest(userId)
                    }
                }
                is AddPick.Group -> {
                    val before = here[pick.group.id]
                    when {
                        before == null && !isWorkspaceGroup(pick.group) -> backend.removeGroupHere(pick.group.id)
                        else -> {
                            if (request.role != before?.role) backend.setGroupRole(pick.group.id, before?.role)
                            if (request.mayAddAgents && pick.group.id !in agentGroupsBefore) backend.setMayAddAgents(AccessHolder.Group(pick.group.id), false)
                        }
                    }
                }
            }
        }
        reloadLists()
    }

    // ---------------------------------------------------------------------------------------------------------------
    // May add agents (decision 17): its own permission, beside the role; Admins always have it.

    /**
     * Turns May add agents of a person or group ([name]) on or off at once, with Undo. A server without the route yet
     * says so.
     */
    fun setMayAddAgents(holder: AccessHolder, name: String, mayAdd: Boolean) {
        scope.launch {
            when (val answer = backend.setMayAddAgents(holder, mayAdd)) {
                is ShareCall.Ok -> {
                    afterAgentsChange(holder)
                    val message = when (holder) {
                        is AccessHolder.Group -> "$name: members ${if (mayAdd) "may now add" else "may no longer add"} their agents"
                        else -> "${firstName(name)} ${if (mayAdd) "may now add" else "may no longer add"} agents in $workspaceName"
                    }
                    if (say(message, "Undo")) {
                        backend.setMayAddAgents(holder, !mayAdd)
                        afterAgentsChange(holder)
                    }
                }
                is ShareCall.Refused -> say(if (answer.reason == NOT_AVAILABLE_YET) "$serverName can’t change May add agents yet" else failure(answer))
                else -> say(failure(answer))
            }
        }
    }

    private suspend fun afterAgentsChange(holder: AccessHolder) {
        backend.agentPermissions().valueOrNull()?.let { agentPermissions = it }
        when (holder) {
            is AccessHolder.Person -> refreshMember(holder.userId)
            is AccessHolder.Group -> if (holder.groupId in groupDetails) refreshGroup(holder.groupId)
            is AccessHolder.Agent -> {}
        }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Who has access (ui-agents.md §2, personal workspaces)

    /** "Create a shared workspace" in the banner: the New shared workspace dialog. */
    fun createSharedWorkspace() = host.createSharedWorkspace()

    /** Opens the Pages dialog of [holder] and loads where it has access. */
    fun openPages(holder: AccessHolder, name: String) {
        dialog = GroupsDialog.Pages(holder, name)
        scope.launch {
            val answer = backend.pagesOf(holder)
            val open = dialog as? GroupsDialog.Pages
            if (open != null && open.holder == holder) dialog = open.copy(reach = answer.valueOrNull(), missing = answer !is ShareCall.Ok)
        }
    }

    /**
     * "Remove from all" (the Pages dialog, an agent row's Remove): asks, then every page share and grant of [holder]
     * here goes. No Undo: the shares go with it, as with a group removed from a workspace.
     */
    fun askRemoveEverywhere(holder: AccessHolder, name: String) {
        val lede = when (holder) {
            is AccessHolder.Person -> "${firstName(name)} loses every page shared with them in $workspaceName. You can share again from a page’s Share button."
            is AccessHolder.Group -> "Everyone in $name loses the pages shared with $name in $workspaceName. People keep what they have in other ways."
            is AccessHolder.Agent -> "$name loses access to every page in $workspaceName. Its owner can be asked to add it again."
        }
        dialog = GroupsDialog.Confirm(
            title = "Remove ${if (holder is AccessHolder.Person) firstName(name) else name} from $workspaceName?",
            lede = lede,
            confirmLabel = "Remove",
            destructive = true,
            previews = false,
            action = {
                when (val answer = backend.removeEverywhere(holder)) {
                    is ShareCall.Ok -> {
                        reloadLists()
                        agentsHere.keys.toList().forEach { userId -> loadAgentsHere(userId)?.let { agentsHere[userId] = it } }
                        say("$name was removed from every page in $workspaceName")
                    }
                    ShareCall.NotFound -> say("$serverName can’t remove that from here yet")
                    else -> say(failure(answer))
                }
            },
        )
    }

    /**
     * A member's direct role ([role]; null removes it): raising, or giving a role to someone only through a group,
     * applies at once with Undo; removing (or lowering) previews first (§1.1 "asks, with previewRoleChange").
     */
    fun setMemberRole(member: MemberSummary, role: String?) {
        val name = displayName(member)
        val current = member.directRole ?: member.role.takeIf { !isGroupOnly(member) }
        if (role == current) return
        if (role == null || isLowering(current, role)) {
            val removing = role == null
            dialog = GroupsDialog.Confirm(
                title = if (removing) "Remove $name from $workspaceName?" else "Make $name ${roleWithArticle(role)}?",
                lede = if (removing) {
                    if (member.viaGroups.isNotEmpty()) "Ends ${firstName(name)}’s direct role. Their groups still count: ${member.viaGroups.joinToString(", ") { it.name }}."
                    else "$name loses access to $workspaceName’s pages, except pages shared with them directly. You can add them again."
                } else {
                    "$name keeps what their groups and shares give."
                },
                confirmLabel = if (removing) "Remove" else "Change",
                destructive = removing,
                action = { applyMemberRole(member, role, offerUndo = !removing) },
            )
            loadConfirmPreview { backend.previewMemberRole(member.userId, role) }
        } else {
            scope.launch { applyMemberRole(member, role, offerUndo = true) }
        }
    }

    private suspend fun applyMemberRole(member: MemberSummary, role: String?, offerUndo: Boolean) {
        val name = displayName(member)
        val previous = member.directRole ?: member.role.takeIf { !isGroupOnly(member) && !isImplicit(member) }
        val answer = if (role == null) backend.removeMember(member.userId) else backend.setMemberRole(member.userId, role)
        when (answer) {
            is ShareCall.Ok -> {
                members = answer.value
                refreshMember(member.userId)
                val message = when {
                    role == null -> "$name was removed"
                    isGroupOnly(member) -> "$name has a direct role now: ${roleLabel(role)}. The highest wins"
                    else -> "$name is now ${roleWithArticle(role)}"
                }
                val undone = say(message, if (offerUndo) "Undo" else null)
                if (undone) {
                    val back = if (previous == null) backend.removeMember(member.userId) else backend.setMemberRole(member.userId, previous)
                    back.valueOrNull()?.let { members = it }
                    refreshMember(member.userId)
                }
            }
            else -> say(failure(answer))
        }
    }

    /** Fills the open Confirm/Delete/Block dialog's preview from [call] (missing route: confirm without the list). */
    private fun loadConfirmPreview(call: suspend () -> ShareCall<AccessPreviewResponse>) {
        scope.launch {
            val answer = call()
            val preview = answer.valueOrNull()
            dialog = when (val open = dialog) {
                is GroupsDialog.Confirm -> open.copy(preview = preview, previewMissing = preview == null)
                is GroupsDialog.Delete -> open.copy(preview = preview, previewMissing = preview == null)
                is GroupsDialog.Block -> open.copy(preview = preview, previewMissing = preview == null)
                else -> open
            }
        }
    }

    /** Runs the open Confirm dialog's action. */
    fun confirm() {
        val open = dialog as? GroupsDialog.Confirm ?: return
        dialog = null
        scope.launch { open.action() }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Groups (§1.2–§1.4)

    /**
     * A group's workspace role here (§1.2): raising applies at once with a snackbar and Undo; lowering or removing
     * previews first ("lowering or removing a group's access always previews").
     */
    fun setGroupRole(group: GroupWithRole, role: String?) {
        val name = group.group.name
        if (role == group.role) return
        if (isLowering(group.role, role)) {
            val removing = role == null
            dialog = GroupsDialog.Confirm(
                title = if (removing) "Take $name’s role in $workspaceName?" else "Make $name ${roleWithArticle(role)} of $workspaceName?",
                lede = if (removing) {
                    "Its ${memberCount(group.group.memberCount)} keep what they have in other ways" + if (group.pageCount > 0) ", and the ${pageCount(group.pageCount)} shared with $name." else "."
                } else {
                    "Its ${memberCount(group.group.memberCount)} keep what they have in other ways."
                },
                confirmLabel = if (removing) "Remove" else "Change",
                destructive = removing,
                action = { applyGroupRole(group, role, offerUndo = false) },
            )
            loadConfirmPreview { backend.previewGroupRole(group.group.id, role) }
        } else {
            scope.launch { applyGroupRole(group, role, offerUndo = true) }
        }
    }

    private suspend fun applyGroupRole(group: GroupWithRole, role: String?, offerUndo: Boolean) {
        val name = group.group.name
        when (val answer = backend.setGroupRole(group.group.id, role)) {
            is ShareCall.Ok -> {
                reloadLists()
                val message = when {
                    role == null -> "$name has no role in $workspaceName now"
                    group.role == null -> "$name: ${roleLabel(role)} of $workspaceName. Its ${memberCount(group.group.memberCount)} have access now; nobody gets an invitation"
                    else -> "$name is ${roleWithArticle(role)} of $workspaceName now"
                }
                if (say(message, if (offerUndo) "Undo" else null)) {
                    backend.setGroupRole(group.group.id, group.role)
                    reloadLists()
                }
            }
            else -> say(failure(answer))
        }
    }

    /**
     * "Remove from <workspace>" (§1.2): What changes first (the group's deletion preview for this workspace counts its
     * role, shares and grants here), then `DELETE /w/{id}/groups/{groupId}`. No Undo: the shares go with it.
     */
    fun askRemoveGroupHere(group: GroupWithRole) {
        val name = group.group.name
        dialog = GroupsDialog.Confirm(
            title = "Remove $name from $workspaceName?",
            lede = "Its role here and everything shared with $name in $workspaceName go. Its ${memberCount(group.group.memberCount)} keep what they have in other ways.",
            confirmLabel = "Remove",
            destructive = true,
            action = {
                when (val answer = backend.removeGroupHere(group.group.id)) {
                    is ShareCall.Ok -> {
                        reloadLists()
                        say("$name was removed from $workspaceName")
                    }
                    else -> say(failure(answer))
                }
            },
        )
        loadConfirmPreview { backend.previewDeleteGroup(group.group.id) }
    }

    /**
     * A guest's Remove (§1.1): asks, naming the groups that also reach them ("A guest only through a group is removed by
     * taking them out of the group"), then `DELETE /w/{id}/guests/{userId}`.
     */
    fun askRemoveGuest(guest: io.hiki.core.accounts.GuestSummary) {
        val name = guest.name.ifBlank { guest.username }
        val groups = guest.viaGroups.joinToString(" and ") { it.name }
        dialog = GroupsDialog.Confirm(
            title = "Remove ${firstName(name)} from $workspaceName?",
            lede = "The pages shared with ${firstName(name)} here go." +
                if (groups.isNotEmpty()) " ${firstName(name)} still reaches what’s shared with $groups; take them out of the group for that." else "",
            confirmLabel = "Remove",
            destructive = true,
            previews = false,
            action = {
                when (val answer = backend.removeGuest(guest.userId)) {
                    is ShareCall.Ok -> {
                        reloadLists()
                        say("${firstName(name)} was removed from $workspaceName")
                    }
                    else -> say(failure(answer))
                }
            },
        )
    }

    /** "Add a group" (§1.2): gives an organization group Viewer here, with Undo. */
    fun addGroupHere(group: GroupSummary) = setGroupRole(GroupWithRole(group, role = null), "viewer")

    /**
     * Creates a group named [name] ([home]: here or the whole organization), adds [people] (user ids) and opens its
     * page. [showError] words a refusal inside the name segment.
     */
    fun createGroup(name: String, home: GroupHome, people: List<PickedPerson>, showError: (String) -> Unit) {
        val trimmed = name.trim()
        val error = groupNameError(trimmed)
        if (error != null) return showError(error)
        scope.launch {
            busy = true
            when (val answer = backend.createGroup(trimmed, home)) {
                is ShareCall.Ok -> {
                    val group = answer.value
                    var detail: GroupDetail? = null
                    for (person in people) backend.addGroupMember(group.id, person.userId, person.username.takeIf { person.userId == null }).valueOrNull()?.let { detail = it }
                    detail?.let { groupDetails[group.id] = it }
                    dialog = null
                    reloadLists()
                    host.openGroup(group.id)
                    say(if (people.isEmpty()) "$trimmed created. You manage it" else "$trimmed created with ${memberCount(people.size)}. Nobody gets an invitation")
                }
                is ShareCall.Refused -> showError(
                    if (answer.reason == "groupNameTaken") "${if (home == GroupHome.Organization) organization?.name ?: "The organization" else workspaceName} already has a group called $trimmed"
                    else failure(answer),
                )
                else -> showError(failure(answer))
            }
            busy = false
        }
    }

    /** Renames a group (§1.4). */
    fun renameGroup(groupId: String, name: String, showError: (String) -> Unit) {
        val trimmed = name.trim()
        groupNameError(trimmed)?.let { return showError(it) }
        scope.launch {
            busy = true
            when (val answer = backend.renameGroup(groupId, trimmed)) {
                is ShareCall.Ok -> {
                    groupDetails[groupId] = answer.value
                    dialog = null
                    reloadLists()
                    say("Renamed to $trimmed")
                }
                is ShareCall.Refused -> showError(if (answer.reason == "groupNameTaken") "There's already a group called $trimmed here" else failure(answer))
                else -> showError(failure(answer))
            }
            busy = false
        }
    }

    /** Opens Delete with its What changes (§1.4). */
    fun askDeleteGroup(groupId: String) {
        val summary = groupSummary(groupId) ?: return
        val pages = groups?.let { response -> (response.own + response.organization).firstOrNull { it.group.id == groupId }?.pageCount } ?: 0
        dialog = GroupsDialog.Delete(summary, pages)
        loadConfirmPreview { backend.previewDeleteGroup(groupId) }
    }

    /** Deletes the group of the open Delete dialog (no Undo) and goes back to the list. */
    fun deleteGroup() {
        val open = dialog as? GroupsDialog.Delete ?: return
        scope.launch {
            busy = true
            when (val answer = backend.deleteGroup(open.group.id)) {
                is ShareCall.Ok -> {
                    dialog = null
                    groupDetails.remove(open.group.id)
                    reloadLists()
                    host.backToList()
                    say("${open.group.name} deleted")
                }
                else -> say(failure(answer))
            }
            busy = false
        }
    }

    /** Adds [people] to a group (or as its managers), with the snackbar of §1.4. */
    fun addToGroup(groupId: String, groupName: String, people: List<PickedPerson>, managers: Boolean) {
        if (people.isEmpty()) return
        scope.launch {
            busy = true
            var failed: ShareCall<*>? = null
            for (person in people) {
                val username = person.username.takeIf { person.userId == null }
                val answer = if (managers) backend.addGroupManager(groupId, person.userId, username) else backend.addGroupMember(groupId, person.userId, username)
                when (answer) {
                    is ShareCall.Ok -> groupDetails[groupId] = answer.value
                    else -> failed = answer
                }
            }
            dialog = null
            refreshGroup(groupId, groupDetails[groupId])
            reloadLists()
            val names = people.joinToString(", ") { it.name }
            when {
                failed != null -> say(failure(failed))
                managers -> say("$names can now add and remove people in $groupName")
                else -> say("$names added to $groupName. No invitation is sent; they have access now.")
            }
            busy = false
        }
    }

    /** Takes [userId] out of a group at once, with Undo (§1.3, §1.6). */
    fun removeFromGroup(groupId: String, userId: String, name: String, groupName: String) {
        scope.launch {
            when (val answer = backend.removeGroupMember(groupId, userId)) {
                is ShareCall.Ok -> {
                    groupDetails[groupId] = answer.value
                    refreshMember(userId)
                    reloadLists()
                    if (say("Removed ${firstName(name)} from $groupName. They lose what they reached only through it", "Undo")) {
                        backend.addGroupMember(groupId, userId, null).valueOrNull()?.let { groupDetails[groupId] = it }
                        refreshMember(userId)
                        reloadLists()
                    }
                }
                else -> say(failure(answer))
            }
        }
    }

    /** Takes a manager off a group (§1.3). */
    fun removeManager(groupId: String, userId: String) {
        scope.launch {
            when (val answer = backend.removeGroupManager(groupId, userId)) {
                is ShareCall.Ok -> groupDetails[groupId] = answer.value
                else -> say(failure(answer))
            }
        }
    }

    /** "Add to a group" from the group menu (§1.6): at once, with Undo. */
    fun addMemberToGroup(userId: String, name: String, group: GroupSummary) {
        scope.launch {
            when (val answer = backend.addGroupMember(group.id, userId, null)) {
                is ShareCall.Ok -> {
                    groupDetails[group.id] = answer.value
                    refreshMember(userId)
                    reloadLists()
                    if (say("${firstName(name)} added to ${group.name}. Access applies now; nobody gets an invitation", "Undo")) {
                        backend.removeGroupMember(group.id, userId).valueOrNull()?.let { groupDetails[group.id] = it }
                        refreshMember(userId)
                        reloadLists()
                    }
                }
                else -> say(failure(answer))
            }
        }
    }

    /** "Make it an Ontic group…" (§1.3, §3.3): promotes a workspace group. */
    fun promoteGroup(groupId: String) {
        scope.launch {
            when (val answer = backend.promoteGroup(groupId)) {
                is ShareCall.Ok -> {
                    groupDetails[groupId] = answer.value
                    reloadLists()
                    say("${answer.value.summary.name} is now a group of ${organization?.name ?: "the organization"}")
                }
                else -> say(failure(answer))
            }
        }
    }

    /** The groups the group menu offers (§1.6): this workspace's, and the organization's the caller manages (all for its admins). */
    fun groupMenuChoices(): Pair<List<GroupSummary>, List<GroupSummary>> {
        val response = groups ?: return emptyList<GroupSummary>() to emptyList()
        val own = response.own.map { it.group }
        val organizationGroups = (response.organization.map { it.group } + response.usable).distinctBy { it.id }
            .filter { it.scope.kind != "workspace" && (organization?.administers == true || it.managedByMe) }
        return own.sortedBy { it.name.lowercase() } to organizationGroups.sortedBy { it.name.lowercase() }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Blocks (§1.7)

    /** Opens Block for a member, with What changes for [BlockScope.Workspace]. */
    fun askBlock(userId: String, name: String, organizationBlockable: Boolean) {
        dialog = GroupsDialog.Block(userId, name, BlockScope.Workspace, organizationBlockable)
        loadConfirmPreview { backend.blockPreview(userId, BlockScope.Workspace) }
    }

    /** "Block from: <workspace> | All of <organization>" in the open Block dialog: the preview follows. */
    fun setBlockScope(scope: BlockScope) {
        val open = dialog as? GroupsDialog.Block ?: return
        if (open.scope == scope) return
        dialog = open.copy(scope = scope, preview = null, previewMissing = false)
        loadConfirmPreview { backend.blockPreview(open.userId, scope) }
    }

    fun setBlockNote(note: String) {
        val open = dialog as? GroupsDialog.Block ?: return
        dialog = open.copy(note = note.take(200))
    }

    /** Blocks the person of the open Block dialog; the snackbar's Undo unblocks. */
    fun block() {
        val open = dialog as? GroupsDialog.Block ?: return
        scope.launch {
            busy = true
            when (val answer = backend.block(open.userId, open.scope, open.note)) {
                is ShareCall.Ok -> {
                    dialog = null
                    reloadLists()
                    refreshMember(open.userId)
                    val where = if (open.scope == BlockScope.Organization) "all of ${organization?.name ?: "the organization"}" else workspaceName
                    if (say("${open.name} is blocked from $where. Access ended on every device", "Undo")) {
                        backend.unblock(open.userId, open.scope)
                        reloadLists()
                        refreshMember(open.userId)
                    }
                }
                else -> say(failure(answer))
            }
            busy = false
        }
    }

    /** True when [userId]'s block in the Blocked list is the organization's. */
    fun isOrganizationBlock(userId: String): Boolean =
        userId in organizationBlockIds || members?.blocked?.any { it.userId == userId && it.scope == io.hiki.core.accounts.BlockScopes.ORG } == true

    /** Unblock from the Blocked list. */
    fun unblock(userId: String, name: String) {
        val blockScope = if (isOrganizationBlock(userId)) BlockScope.Organization else BlockScope.Workspace
        scope.launch {
            when (val answer = backend.unblock(userId, blockScope)) {
                is ShareCall.Ok -> {
                    reloadLists()
                    refreshMember(userId)
                    say("$name is unblocked. What they had comes back")
                }
                else -> say(failure(answer))
            }
        }
    }

    /** The open Delete dialog's group, for its page count line. */
    fun deletePageCount(): Int = (dialog as? GroupsDialog.Delete)?.pageCount ?: 0

    companion object {
        const val MEMBERS_AND_GROUPS: String = "Members & Groups"
        const val WHO_HAS_ACCESS: String = "Who has access"

        /** At most this many people under the Add picker (the reference shows three). */
        const val ADD_PEOPLE_SHOWN: Int = 3

        /** A group name's rule (§1.4): 1–60 characters. Null when it's fine. */
        fun groupNameError(name: String): String? = when {
            name.isBlank() -> "Give the group a name"
            name.length > 60 -> "At most 60 characters"
            else -> null
        }
    }
}

/** Someone picked in Add people: a known user ([userId]) or an exact [username] to look up. */
data class PickedPerson(val userId: String?, val username: String, val name: String)

/**
 * The Add dialog's form (ui-agents.md §1): what is typed, the picks (chips), the role (**Viewer** by default; null is
 * No role), May add agents (off), the people the server found, and a refusal shown in the dialog.
 */
@Stable
class AddForm {
    var query: String by mutableStateOf("")
    val picks = mutableStateListOf<AddPick>()
    var role: String? by mutableStateOf("viewer")
    var mayAddAgents: Boolean by mutableStateOf(false)
    var found: List<PersonSummary> by mutableStateOf(emptyList())
    var error: String? by mutableStateOf(null)

    /** May add agents as shown: always on (and fixed) for Admin. */
    val agentsShown: Boolean get() = role == "admin" || mayAddAgents
}

/** A group the Add picker offers: [here] when it already has access here, [role] its role here (null: No role). */
data class AddGroupCandidate(val group: GroupSummary, val here: Boolean, val role: String?)
