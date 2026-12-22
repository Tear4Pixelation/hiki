package io.hiki.server.admin

import io.hiki.core.access.GroupId
import io.hiki.core.access.GroupScope
import io.hiki.core.access.UserId
import io.hiki.core.accounts.CreateInviteLinkRequest
import io.hiki.core.accounts.InviteLinkRefusals
import io.hiki.core.accounts.InviteLinkWorkspace
import io.hiki.core.accounts.UpdateInviteLinkRequest
import io.hiki.core.model.isValidUuid
import io.hiki.server.LocalPrincipals
import io.hiki.server.accounts.Html
import io.hiki.server.accounts.html
import io.hiki.server.accounts.respondSeeOther
import io.hiki.server.workspaces.OrgResult
import io.hiki.server.workspaces.WorkspaceUse
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.server.application.ApplicationCall
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlin.time.Duration.Companion.days

/**
 * The Owners' and Admins' **Groups** and **Invite links** areas and People's **Blocked** sections (ui-groups.md §3, §4.1; accounts.md §7a
 * GR-M5): pages, dialogs and form posts, for the organization's Owners and Admins (404 for anyone else, as the other
 * organization pages). Every action goes through `Groups` and `InviteLinks`, the same code as the JSON API.
 *
 * | Route | What |
 * |---|---|
 * | `GET /admin/groups/{groupId}` `?dialog=add-member\|add-manager\|rename\|delete` | a group's page |
 * | `POST /admin/groups` `name`, `managers`, `members` | New group |
 * | `POST /admin/groups/{groupId}/members\|managers` `username`; `…/{userId}/remove` | membership |
 * | `POST /admin/groups/{groupId}/rename\|delete\|promote` | rename, delete (What changes first), promote (`name` on a clash) |
 * | `GET /admin/invite-links/{linkId}` `?dialog=remove&user=` | a link's page |
 * | `POST /admin/invite-links` | New invite link (the answer shows its address once) |
 * | `POST /admin/invite-links/{linkId}/limits\|reset\|revoke\|restore`, `…/joined/{userId}/remove` | a link's actions |
 * | `POST /admin/blocks/{userId}` `note`; `…/unblock`; `POST /admin/workspaces/{workspaceId}/blocks/{userId}/unblock` | blocks |
 */
internal class AdminOrgGroupHandler(private val orgHandler: AdminOrgHandler) {
    private val panel get() = orgHandler.panel
    private val accounts get() = panel.accounts
    private val groups get() = panel.groups
    private val inviteLinks get() = panel.inviteLinks

    private fun groupsPath(caller: AdminOrgHandler.Caller): String = caller.context.path(OrgArea.Groups)

    private fun linksPath(caller: AdminOrgHandler.Caller): String = caller.context.path(OrgArea.InviteLinks)

    // ---- Areas ----

    suspend fun areaContent(caller: AdminOrgHandler.Caller, area: OrgArea): Html {
        val context = caller.context
        val orgId = context.organization.id
        val userId = caller.session.userId
        return when (area) {
            OrgArea.Groups -> {
                val roster = accounts.groups.ensureLoaded()
                val counts = groups.workspaceCountsOf(orgId)
                suspend fun managersOf(groupId: GroupId) = roster.managersOf(groupId).mapNotNull { managerId -> accounts.user(managerId)?.displayName }.sorted()
                val orgGroups = roster.groupsIn(GroupScope.Org(orgId)).map { group ->
                    AdminOrgGroupPages.GroupRow(
                        group.id.value, group.record.name, roster.membersOf(group.id).size, managersOf(group.id), counts[group.id] ?: 0,
                        group.record.sso?.let { ssoProviderName(it.providerId) },
                    )
                }
                val workspaces = accounts.workspaces.ofOrganization(orgId).associateBy { it.id }
                val workspaceGroups = roster.all().mapNotNull { group ->
                    val workspace = (group.scope as? GroupScope.Workspace)?.workspaceId?.let { workspaces[it] } ?: return@mapNotNull null
                    AdminOrgGroupPages.GroupRow(group.id.value, group.record.name, roster.membersOf(group.id).size, managersOf(group.id), 1, null, workspace.name)
                }.sortedWith(compareBy({ it.workspaceName?.lowercase() }, { it.name.lowercase() }))
                AdminOrgGroupPages.groups(context, orgGroups, workspaceGroups, context.organization.settings.membersMayCreateGroups)
            }
            OrgArea.InviteLinks -> {
                val response = (inviteLinks.orgLinks(orgId, userId) as? OrgResult.Done)?.value
                AdminOrgGroupPages.inviteLinks(context, response?.links.orEmpty(), response?.canCreate == true)
            }
            else -> html { }
        }
    }

    /** People's Blocked sections: blocked from all of the organization, and in one workspace. */
    suspend fun blockedSections(caller: AdminOrgHandler.Caller): Html {
        val orgId = caller.context.organization.id
        val orgBlocks = (groups.orgBlocks(orgId, caller.session.userId) as? OrgResult.Done)?.value?.blocked.orEmpty()
        val workspaceBlocks = groups.workspaceBlocksOf(orgId).map { (workspace, blocked) -> AdminOrgGroupPages.WorkspaceBlock(workspace.id, workspace.name, blocked) }
        return html { with(AdminOrgGroupPages) { blockedSections(caller.context, orgBlocks, workspaceBlocks) } }
    }

    /** The provider's display name for an SSO tag ("Okta"; GR9, `org_identity_providers.name`). */
    private suspend fun ssoProviderName(providerId: String): String = accounts.groupService.providerName(providerId) ?: "single sign-on"

    // ---- Dialogs on the areas ----

    suspend fun dialogFor(caller: AdminOrgHandler.Caller, area: OrgArea, name: String, query: Parameters): Html? {
        val context = caller.context
        return when (area) {
            OrgArea.Groups -> when (name) {
                "new" -> AdminOrgGroupPages.newGroupDialog(context, null, null, null, null)
                "promote" -> promoteDialog(caller, query["group"], null)
                else -> null
            }
            OrgArea.InviteLinks -> if (name == "new") newLinkDialog(caller, null) else null
            else -> null
        }
    }

    private suspend fun promoteDialog(caller: AdminOrgHandler.Caller, groupParameter: String?, nameError: String?): Html? {
        val groupId = groupParameter?.takeIf(::isValidUuid)?.let(::GroupId) ?: return null
        val group = accounts.groups.current().group(groupId) ?: return null
        val workspaceId = (group.scope as? GroupScope.Workspace)?.workspaceId ?: return null
        val workspace = accounts.workspaces.registered(workspaceId)?.takeIf { it.organizationId == caller.context.organization.id } ?: return null
        val outsiders = (groups.promoteOutsiders(groupId, caller.session.userId) as? OrgResult.Done)?.value ?: return null
        return AdminOrgGroupPages.promoteDialog(caller.context, groupId.value, group.record.name, workspace.name, outsiders, nameError)
    }

    private suspend fun newLinkDialog(caller: AdminOrgHandler.Caller, error: String?): Html? {
        val response = (inviteLinks.orgLinks(caller.context.organization.id, caller.session.userId) as? OrgResult.Done)?.value ?: return null
        val roster = accounts.groups.current()
        val groupChoices = roster.groupsIn(GroupScope.Org(caller.context.organization.id)).map { group ->
            val sso = group.record.sso
            AdminOrgGroupPages.Choice(group.id.value, group.record.name, if (sso != null) "From ${ssoProviderName(sso.providerId)}: add people there" else "${roster.membersOf(group.id).size} members", disabled = sso != null)
        }
        val workspaceChoices = response.workspaces.map { AdminOrgGroupPages.Choice(it.workspaceId, it.name ?: "Workspace", null) }
        return AdminOrgGroupPages.newLinkDialog(caller.context, groupChoices, workspaceChoices, response.newAccountsAllowed, error)
    }

    suspend fun blockDialog(caller: AdminOrgHandler.Caller, query: Parameters): Html? {
        val target = query["user"]?.takeIf(::isValidUuid)?.let(::UserId) ?: return null
        val user = accounts.user(target) ?: return null
        val preview = (groups.orgBlockPreview(caller.context.organization.id, caller.session.userId, target) as? OrgResult.Done)?.value ?: return null
        val refusal = when (preview.refusal) {
            null -> null
            "needsOrgOwner" -> "Only owners block an admin of ${caller.context.organization.name}."
            else -> "Owners can’t be blocked."
        }
        return AdminOrgGroupPages.blockDialog(caller.context, target.value, user.displayName, preview.changes.sumOf { it.pagesLost }, refusal)
    }

    // ---- Routes ----

    fun Route.groupRoutes(handler: AdminOrgHandler) {
        get("/admin/groups/{groupId}") { handler.subPage(call) { caller -> groupPage(call, caller) } }
        get("/admin/invite-links/{linkId}") { handler.subPage(call) { caller -> linkPage(call, caller) } }
        post("/admin/groups") { handler.form(call) { caller, parameters -> createGroup(call, caller, parameters) } }
        post("/admin/groups/{groupId}/members") { handler.form(call) { caller, parameters -> addMember(call, caller, parameters, manager = false) } }
        post("/admin/groups/{groupId}/managers") { handler.form(call) { caller, parameters -> addMember(call, caller, parameters, manager = true) } }
        post("/admin/groups/{groupId}/members/{userId}/remove") { handler.form(call) { caller, _ -> removeMember(call, caller, manager = false) } }
        post("/admin/groups/{groupId}/managers/{userId}/remove") { handler.form(call) { caller, _ -> removeMember(call, caller, manager = true) } }
        post("/admin/groups/{groupId}/rename") { handler.form(call) { caller, parameters -> renameGroup(call, caller, parameters) } }
        post("/admin/groups/{groupId}/delete") { handler.form(call) { caller, _ -> deleteGroup(call, caller) } }
        post("/admin/groups/{groupId}/promote") { handler.form(call) { caller, parameters -> promote(call, caller, parameters) } }
        post("/admin/invite-links") { handler.form(call) { caller, parameters -> createLink(call, caller, parameters) } }
        post("/admin/invite-links/{linkId}/limits") { handler.form(call) { caller, parameters -> linkLimits(call, caller, parameters) } }
        post("/admin/invite-links/{linkId}/reset") { handler.form(call) { caller, _ -> linkAction(call, caller, "reset") } }
        post("/admin/invite-links/{linkId}/revoke") { handler.form(call) { caller, _ -> linkAction(call, caller, "revoke") } }
        post("/admin/invite-links/{linkId}/restore") { handler.form(call) { caller, _ -> linkAction(call, caller, "restore") } }
        post("/admin/invite-links/{linkId}/joined/{userId}/remove") { handler.form(call) { caller, _ -> linkAction(call, caller, "removeJoined") } }
        post("/admin/blocks/{userId}") { handler.form(call) { caller, parameters -> block(call, caller, parameters) } }
        post("/admin/blocks/{userId}/unblock") { handler.form(call) { caller, _ -> unblock(call, caller, null) } }
        post("/admin/workspaces/{workspaceId}/blocks/{userId}/unblock") {
            handler.form(call) { caller, _ -> unblock(call, caller, call.parameters["workspaceId"]?.takeIf(::isValidUuid)) }
        }
    }

    // ---- A group's page ----

    /** The path's group if it belongs to the caller's organization (its own groups, or its workspaces' groups). */
    private suspend fun groupOf(call: ApplicationCall, caller: AdminOrgHandler.Caller): GroupId? {
        val groupId = call.parameters["groupId"]?.takeIf(::isValidUuid)?.let(::GroupId) ?: return null
        val group = accounts.groups.ensureLoaded().group(groupId) ?: return null
        val belongs = when (val scope = group.scope) {
            is GroupScope.Org -> scope.orgId == caller.context.organization.id
            is GroupScope.Workspace -> accounts.workspaces.registered(scope.workspaceId)?.organizationId == caller.context.organization.id
        }
        return groupId.takeIf { belongs }
    }

    private suspend fun groupPage(call: ApplicationCall, caller: AdminOrgHandler.Caller, overlay: Html? = null, status: HttpStatusCode = HttpStatusCode.OK) {
        with(orgHandler) {
            val groupId = groupOf(call, caller) ?: return call.notFound()
            val userId = caller.session.userId
            val detail = (groups.detail(groupId, userId) as? OrgResult.Done)?.value ?: return call.notFound()
            val stored = accounts.groups.current().group(groupId) ?: return call.notFound()
            val reach = (groups.reach(groupId, userId) as? OrgResult.Done)?.value
            val links = (inviteLinks.orgLinks(caller.context.organization.id, userId) as? OrgResult.Done)?.value?.links.orEmpty().filter { link -> link.groups.any { it.id == groupId.value } }
            val workspaceName = (stored.scope as? GroupScope.Workspace)?.let { accounts.workspaces.registered(it.workspaceId)?.name }
            val query = call.request.queryParameters
            val dialog = overlay ?: when (query["dialog"]) {
                "add-member" -> AdminOrgGroupPages.userDialog(
                    caller.context, groupId.value, "Add people to ${detail.summary.name}", "${caller.context.base}/groups/${groupId.value}/members", "Add", null, null,
                    "No invitation is sent; they have access at once. Someone outside ${caller.context.organization.name} can be in a workspace group only.",
                )
                "add-manager" -> AdminOrgGroupPages.userDialog(
                    caller.context, groupId.value, "Add a manager", "${caller.context.base}/groups/${groupId.value}/managers", "Add", null, null,
                    "Managers add and remove members.",
                )
                "rename" -> AdminOrgGroupPages.renameDialog(caller.context, groupId.value, detail.summary.name, null)
                "delete" -> (groups.deletePreview(groupId, userId) as? OrgResult.Done)?.value?.let { AdminOrgGroupPages.deleteDialog(caller.context, groupId.value, detail.summary.name, it) }
                else -> null
            }
            val content = AdminOrgGroupPages.group(caller.context, detail, reach, links, stored.createdBy?.let { accounts.user(it)?.displayName }, stored.createdAt, workspaceName)
            renderOrgContent(call, caller, OrgArea.Groups, detail.summary.name, content, dialog, snackbar(query), status)
        }
    }

    private fun snackbar(query: Parameters): Html? {
        val text = when (query["m"]) {
            "memberAdded" -> "Added. No invitation is sent; they have access now."
            "memberRemoved" -> "Removed. They lose what they reached only through it."
            "managerAdded" -> "Manager added"
            "managerRemoved" -> "Manager removed"
            "renamed" -> "Renamed. Everyone who can share with it sees the new name."
            "inviteSaved" -> "Saved. Changes apply to the next people who join."
            "inviteReset" -> "New address. The old one stopped working."
            "inviteRevoked" -> "Link revoked. People who joined stay."
            "inviteRestored" -> "Link works again"
            "joinedRemoved" -> "Removed. The use isn’t given back."
            "promoted" -> "Promoted. Anyone in the organization can share with it now."
            "groupCreated" -> "Group created. Nobody gets an invitation."
            "someNotAdded" -> "Group created. Some usernames weren’t added: check Members and Managers."
            else -> return null
        }
        return html { element("div", "class" to "snack", "role" to "status", "data-snack" to true) { element("span") { text(text) } } }
    }

    private fun groupRefusalMessage(result: OrgResult<*>): String = when (result) {
        is OrgResult.Refused -> when (result.reason) {
            "notInOrganization" -> "Only members of the organization can be in an organization group."
            "guestsNotAllowed" -> "Guests are off in this organization."
            "ssoManaged" -> "Its members come from single sign-on."
            "blocked" -> "Unblock them first."
            else -> "Only managers and admins can do that."
        }
        is OrgResult.NotPossible -> when (result.reason) {
            "groupNameTaken" -> "There is already a group with that name."
            "tooManyMembers" -> "The group is full."
            "tooManyGroups" -> "There are too many groups here."
            "invalidName" -> "Use 1–60 characters."
            else -> "That isn’t possible."
        }
        OrgResult.NotFound -> "No account with that username on this server."
        else -> "That isn’t possible."
    }

    private suspend fun createGroup(call: ApplicationCall, caller: AdminOrgHandler.Caller, parameters: Parameters) = with(orgHandler) {
        val name = parameters["name"].orEmpty()
        val created = groups.createOrgGroup(caller.context.organization.id, caller.actor, name, null)
        if (created !is OrgResult.Done) {
            return@with showOrgPage(
                call, caller, OrgArea.Groups,
                AdminOrgGroupPages.newGroupDialog(caller.context, name, parameters["members"], parameters["managers"], groupRefusalMessage(created)), status = HttpStatusCode.Conflict,
            )
        }
        val groupId = GroupId(created.value.id)
        val problems = ArrayList<String>()
        for (username in usernames(parameters["managers"])) {
            if (groups.setManager(groupId, caller.actor, null, username, manager = true) !is OrgResult.Done) problems += "@$username"
        }
        for (username in usernames(parameters["members"])) {
            if (groups.addMember(groupId, caller.actor, null, username) !is OrgResult.Done) problems += "@$username"
        }
        call.respondSeeOther("${groupsPath(caller)}/${groupId.value}?m=" + if (problems.isEmpty()) "groupCreated" else "someNotAdded")
    }

    private fun usernames(value: String?): List<String> = value.orEmpty().split(' ', ',', '\n').map { it.trim().removePrefix("@") }.filter { it.isNotEmpty() }.distinct().take(50)

    private suspend fun addMember(call: ApplicationCall, caller: AdminOrgHandler.Caller, parameters: Parameters, manager: Boolean) = with(orgHandler) {
        val groupId = groupOf(call, caller) ?: return@with call.notFound()
        val username = parameters["username"].orEmpty().trim().removePrefix("@")
        val result = if (manager) groups.setManager(groupId, caller.actor, null, username, manager = true) else groups.addMember(groupId, caller.actor, null, username)
        if (result is OrgResult.Done) return@with call.respondSeeOther("${groupsPath(caller)}/${groupId.value}?m=" + if (manager) "managerAdded" else "memberAdded")
        val title = if (manager) "Add a manager" else "Add people"
        val action = "${caller.context.base}/groups/${groupId.value}/" + if (manager) "managers" else "members"
        groupPage(call, caller, AdminOrgGroupPages.userDialog(caller.context, groupId.value, title, action, "Add", username, groupRefusalMessage(result), ""), HttpStatusCode.Conflict)
    }

    private suspend fun removeMember(call: ApplicationCall, caller: AdminOrgHandler.Caller, manager: Boolean) = with(orgHandler) {
        val groupId = groupOf(call, caller) ?: return@with call.notFound()
        val target = call.parameters["userId"]?.takeIf(::isValidUuid)?.let(::UserId) ?: return@with call.notFound()
        val result = if (manager) groups.setManager(groupId, caller.actor, target.value, null, manager = false) else groups.removeMember(groupId, caller.actor, target)
        if (result !is OrgResult.Done) return@with refusal(call, caller, OrgArea.Groups, result)
        call.respondSeeOther("${groupsPath(caller)}/${groupId.value}?m=" + if (manager) "managerRemoved" else "memberRemoved")
    }

    private suspend fun renameGroup(call: ApplicationCall, caller: AdminOrgHandler.Caller, parameters: Parameters) = with(orgHandler) {
        val groupId = groupOf(call, caller) ?: return@with call.notFound()
        val name = parameters["name"].orEmpty()
        when (val result = groups.update(groupId, caller.actor, name, null, false)) {
            is OrgResult.Done -> call.respondSeeOther("${groupsPath(caller)}/${groupId.value}?m=renamed")
            else -> groupPage(call, caller, AdminOrgGroupPages.renameDialog(caller.context, groupId.value, name, groupRefusalMessage(result)), HttpStatusCode.Conflict)
        }
    }

    private suspend fun deleteGroup(call: ApplicationCall, caller: AdminOrgHandler.Caller) = with(orgHandler) {
        val groupId = groupOf(call, caller) ?: return@with call.notFound()
        if (accounts.groups.current().group(groupId)?.record?.sso != null) return@with refusal(call, caller, OrgArea.Groups, OrgResult.Refused("ssoManaged"))
        when (val result = groups.delete(groupId, caller.actor)) {
            is OrgResult.Done -> done(call, caller, OrgArea.Groups, "groupDeleted")
            else -> refusal(call, caller, OrgArea.Groups, result)
        }
    }

    private suspend fun promote(call: ApplicationCall, caller: AdminOrgHandler.Caller, parameters: Parameters) = with(orgHandler) {
        val groupId = groupOf(call, caller) ?: return@with call.notFound()
        val newName = parameters["name"]?.trim()?.takeIf { it.isNotEmpty() }
        if (newName != null) {
            val renamed = groups.update(groupId, caller.actor, newName, null, false)
            if (renamed !is OrgResult.Done) {
                return@with showOrgPage(call, caller, OrgArea.Groups, promoteDialog(caller, groupId.value, groupRefusalMessage(renamed)), status = HttpStatusCode.Conflict)
            }
        }
        when (val result = groups.promote(groupId, caller.actor)) {
            is OrgResult.Done -> call.respondSeeOther("${groupsPath(caller)}/${groupId.value}?m=promoted")
            is OrgResult.NotPossible -> if (result.reason == "groupNameTaken") {
                showOrgPage(call, caller, OrgArea.Groups, promoteDialog(caller, groupId.value, "${caller.context.organization.name} already has a group with this name. Choose another."), status = HttpStatusCode.Conflict)
            } else {
                refusal(call, caller, OrgArea.Groups, result)
            }
            else -> refusal(call, caller, OrgArea.Groups, result)
        }
    }

    // ---- Invite links ----

    /** The path's link if it is an invite link of the caller's organization. */
    private suspend fun linkOf(call: ApplicationCall, caller: AdminOrgHandler.Caller): String? {
        val linkId = call.parameters["linkId"]?.takeIf(::isValidUuid) ?: return null
        val link = accounts.inviteLinks.link(linkId) ?: return null
        return linkId.takeIf { link.scope == GroupScope.Org(caller.context.organization.id) }
    }

    private suspend fun linkPage(call: ApplicationCall, caller: AdminOrgHandler.Caller, overlay: Html? = null, status: HttpStatusCode = HttpStatusCode.OK) {
        with(orgHandler) {
            val linkId = linkOf(call, caller) ?: return call.notFound()
            val detail = (inviteLinks.detail(linkId, caller.session.userId) as? OrgResult.Done)?.value ?: return call.notFound()
            val url = (inviteLinks.address(linkId, caller.session.userId) as? OrgResult.Done)?.value?.url
            val query = call.request.queryParameters
            val dialog = overlay ?: if (query["dialog"] == "remove") {
                val person = detail.joined.firstOrNull { it.userId == query["user"] }
                person?.let {
                    AdminDialogs.confirm(
                        caller.context.csrf, "Remove ${it.name} from ${caller.context.organization.name}?",
                        "${it.name} leaves ${caller.context.organization.name}, its groups and its workspaces. Removing someone here doesn’t give the use back.",
                        "${linksPath(caller)}/$linkId/joined/${it.userId}/remove",
                        "Remove", "${linksPath(caller)}/$linkId", danger = true, iconName = "person_off",
                    )
                }
            } else {
                null
            }
            renderOrgContent(call, caller, OrgArea.InviteLinks, "Invite link", AdminOrgGroupPages.inviteLink(caller.context, detail, url), dialog, snackbar(query), status)
        }
    }

    private fun linkRefusalMessage(result: OrgResult<*>): String = when ((result as? OrgResult.NotPossible)?.reason ?: (result as? OrgResult.Refused)?.reason) {
        InviteLinkRefusals.TOO_MANY_LINKS -> "At most 20 invite links work at once. Revoke one first."
        InviteLinkRefusals.INVALID_LIMITS -> "Uses 1–1,000; it expires within 30 days."
        InviteLinkRefusals.NEW_ACCOUNTS_NOT_ALLOWED -> "This server doesn’t let admins invite new users."
        else -> "That isn’t possible."
    }

    private suspend fun createLink(call: ApplicationCall, caller: AdminOrgHandler.Caller, parameters: Parameters) = with(orgHandler) {
        val days = parameters["days"]?.toIntOrNull()?.coerceIn(1, 30) ?: 7
        val workspaces = parameters.getAll("workspace").orEmpty().filter(::isValidUuid).map { workspaceId ->
            InviteLinkWorkspace(workspaceId, parameters["role-$workspaceId"] ?: "viewer")
        }
        val request = CreateInviteLinkRequest(
            orgRole = parameters["orgRole"] ?: "member",
            groups = parameters.getAll("group").orEmpty().filter(::isValidUuid),
            workspaces = workspaces,
            allowNewAccounts = parameters["allowNewAccounts"] == "true",
            maxUses = parameters["maxUses"]?.toIntOrNull() ?: 10,
            expiresAt = (accounts.clock.now() + days.days).toEpochMilliseconds(),
            lifetime = "${days}d".takeIf { it in io.hiki.core.accounts.InviteLinkLifetimes.ALL },
        )
        when (val result = inviteLinks.createOrgLink(caller.context.organization.id, caller.actor, request)) {
            is OrgResult.Done -> showOrgPage(call, caller, OrgArea.InviteLinks, AdminOrgGroupPages.linkCreated(caller.context, result.value.link.id, result.value.url))
            else -> showOrgPage(call, caller, OrgArea.InviteLinks, newLinkDialog(caller, linkRefusalMessage(result)), status = HttpStatusCode.Conflict)
        }
    }

    private suspend fun linkLimits(call: ApplicationCall, caller: AdminOrgHandler.Caller, parameters: Parameters) = with(orgHandler) {
        val linkId = linkOf(call, caller) ?: return@with call.notFound()
        val days = parameters["days"]?.toIntOrNull()?.coerceIn(1, 30)
        val request = UpdateInviteLinkRequest(parameters["maxUses"]?.toIntOrNull(), days?.let { (accounts.clock.now() + it.days).toEpochMilliseconds() }, days?.let { "${it}d" }?.takeIf { it in io.hiki.core.accounts.InviteLinkLifetimes.ALL })
        when (val result = inviteLinks.update(linkId, caller.actor, request)) {
            is OrgResult.Done -> call.respondSeeOther("${linksPath(caller)}/$linkId?m=inviteSaved")
            else -> {
                val snack = html { element("div", "class" to "snack", "role" to "alert", "data-snack" to true) { element("span") { text(linkRefusalMessage(result)) } } }
                val detail = (inviteLinks.detail(linkId, caller.session.userId) as? OrgResult.Done)?.value ?: return@with call.notFound()
                val url = (inviteLinks.address(linkId, caller.session.userId) as? OrgResult.Done)?.value?.url
                renderOrgContent(call, caller, OrgArea.InviteLinks, "Invite link", AdminOrgGroupPages.inviteLink(caller.context, detail, url), null, snack, HttpStatusCode.Conflict)
            }
        }
    }

    private suspend fun linkAction(call: ApplicationCall, caller: AdminOrgHandler.Caller, action: String) = with(orgHandler) {
        val linkId = linkOf(call, caller) ?: return@with call.notFound()
        val (result, message) = when (action) {
            "reset" -> inviteLinks.reset(linkId, caller.actor) to "inviteReset"
            "revoke" -> inviteLinks.revoke(linkId, caller.actor) to "inviteRevoked"
            "restore" -> inviteLinks.restore(linkId, caller.actor) to "inviteRestored"
            else -> {
                val target = call.parameters["userId"]?.takeIf(::isValidUuid)?.let(::UserId) ?: return@with call.notFound()
                inviteLinks.removeJoined(linkId, caller.actor, target) to "joinedRemoved"
            }
        }
        if (result !is OrgResult.Done) return@with refusal(call, caller, OrgArea.InviteLinks, result)
        call.respondSeeOther("${linksPath(caller)}/$linkId?m=$message")
    }

    // ---- Blocks ----

    private suspend fun block(call: ApplicationCall, caller: AdminOrgHandler.Caller, parameters: Parameters) = with(orgHandler) {
        val target = call.parameters["userId"]?.takeIf(::isValidUuid)?.let(::UserId) ?: return@with call.notFound()
        when (val result = groups.blockInOrg(caller.context.organization.id, caller.actor, target, parameters["note"])) {
            is OrgResult.Done -> call.respondSeeOther("${OrgArea.People.path}?filter=blocked&m=blocked")
            else -> refusal(call, caller, OrgArea.People, result)
        }
    }

    private suspend fun unblock(call: ApplicationCall, caller: AdminOrgHandler.Caller, workspaceId: String?) = with(orgHandler) {
        val target = call.parameters["userId"]?.takeIf(::isValidUuid)?.let(::UserId) ?: return@with call.notFound()
        val result = if (workspaceId == null) {
            groups.unblockInOrg(caller.context.organization.id, caller.actor, target)
        } else {
            if (accounts.workspaces.registered(workspaceId)?.organizationId != caller.context.organization.id) return@with call.notFound()
            val actorKey = LocalPrincipals.userKey(caller.session.userId.value)
            (panel.workspaces.registry.withWorkspace(workspaceId) { open -> groups.unblockInWorkspace(open, actorKey, caller.actor, target) } as? WorkspaceUse.Done)?.value ?: OrgResult.NotFound
        }
        when (result) {
            is OrgResult.Done -> call.respondSeeOther("${OrgArea.People.path}?filter=blocked&m=unblocked")
            else -> refusal(call, caller, OrgArea.People, result)
        }
    }
}
