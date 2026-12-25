package io.hiki.server.admin

import io.hiki.core.access.OrgAccess
import io.hiki.core.access.OrgId
import io.hiki.core.access.OrgPolicy
import io.hiki.core.access.OrgRole
import io.hiki.core.access.UserId
import io.hiki.core.accounts.UpdateOrganizationRequest
import io.hiki.core.model.isValidUuid
import io.hiki.server.accounts.Actor
import io.hiki.server.accounts.AuthPages
import io.hiki.server.accounts.AuthRefusal
import io.hiki.server.accounts.AuthenticatedSession
import io.hiki.server.accounts.GuestPages
import io.hiki.server.accounts.Html
import io.hiki.server.accounts.Refused
import io.hiki.server.accounts.html
import io.hiki.server.accounts.respondAuthPage
import io.hiki.server.accounts.respondNotFoundPage
import io.hiki.server.accounts.returnPath
import io.hiki.server.accounts.respondSeeOther
import io.hiki.server.crypto.constantTimeEquals
import io.hiki.server.accounts.IconForm
import io.hiki.server.accounts.auditIconChange
import io.hiki.server.accounts.iconRefusalMessage
import io.hiki.server.accounts.receiveIconForm
import io.hiki.server.images.ImageRules
import io.hiki.server.images.ImageUpload
import io.hiki.server.workspaces.OrgResult
import io.hiki.server.workspaces.OrganizationWorkspaceCreation
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.encodeURLParameter
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.header
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post

/**
 * **The Owners' and Admins' sections of `/admin`** (ui-admin-merged.md §2–§3; accounts.md items 14 and 19; before M9.7
 * the organization scope at `/admin/o/{orgId}/…`): the server's one organization, at the same `/admin/…` paths as the
 * admin account's sections; the viewer decides ([AdminDirectory.viewerOf]). Same frame, script, CSP, CSRF and
 * re-authentication rules as the admin account's ([adminRoutes]); the differences:
 *
 * - **Who:** the organization's Owners and Admins with their own accounts. Anyone else gets 404 (the admin account too:
 *   it never sees these pages); a signed-out GET gets the sign-in page.
 * - **Checks:** every action goes through [io.hiki.server.workspaces.Organizations] (or `Groups`, `InviteLinks`), the
 *   same code as the JSON API; Owners and agents through [AdminDirectory].
 * - **Re-authentication:** moving a workspace to the trash, making an Owner.
 * - **Old paths:** `GET /admin/o/{orgId}[/…]` answers an Owner or Admin 303 to the same page's new path (bookmarks;
 *   same origin only).
 *
 * | Route | What |
 * |---|---|
 * | `GET /admin`, `GET /admin/{area}` `?dialog=…&m=…` | the areas of [OrgArea] (dispatched in [adminRoutes]) |
 * | `POST /admin/members/{userId}/role\|remove` | People |
 * | `POST /admin/guests/{userId}/remove` | remove a guest's grants everywhere in the organization |
 * | `POST /admin/settings` `key`, `value` | allowGuests, allowPublicLinks, linkLifetime, membersMayCreateWorkspaces, membersMayCreateGroups |
 * | `POST /admin/server/name`, `POST /admin/server/image`, `POST /admin/server/image/remove` | Owners: the server's name and image |
 * | `POST /admin/workspaces` `name`, `access`; `POST /admin/workspaces/{id}/access\|rename\|trash\|restore` | Workspaces |
 * | `POST /admin/links/{linkId}/revoke\|restore`, `POST /admin/links/revoke-public` | Share links |
 * | `POST /admin/agents/{agentId}/revoke`, `POST /admin/agents/people/{userId}/revoke` | Agents (§3) |
 * | `POST /admin/notices/moved/dismiss` | "Got it" on the banner saying where the server pages went (§4) |
 */
internal fun Route.adminOrganizationRoutes(handler: AdminOrgHandler) {
    get("/admin/o/{orgId}") { handler.redirectOldPath(call, emptyList()) }
    get("/admin/o/{orgId}/{rest...}") { handler.redirectOldPath(call, call.parameters.getAll("rest").orEmpty()) }
    post("/admin/members/{userId}/role") { handler.form(call) { caller, parameters -> changeRole(call, caller, parameters) } }
    post("/admin/members/{userId}/remove") { handler.form(call) { caller, _ -> removeMember(call, caller) } }
    post("/admin/guests/{userId}/remove") { handler.form(call) { caller, _ -> removeGuest(call, caller) } }
    post("/admin/account-invites") { handler.form(call) { caller, parameters -> createAccountInvite(call, caller, parameters) } }
    // guest-accounts.md §9: Make member (Owners and Admins).
    post("/admin/guests/{userId}/make-member") { handler.form(call) { caller, _ -> makeMember(call, caller) } }
    post("/admin/server/name") { handler.form(call) { caller, parameters -> serverName(call, caller, parameters) } }
    post("/admin/server/image") { handler.serverImage(call) }
    post("/admin/server/image/remove") { handler.form(call) { caller, parameters -> removeServerImage(call, caller, parameters) } }
    post("/admin/workspaces") { handler.form(call) { caller, parameters -> createWorkspace(call, caller, parameters) } }
    post("/admin/workspaces/{workspaceId}/access") { handler.form(call) { caller, parameters -> setAccess(call, caller, parameters) } }
    post("/admin/workspaces/{workspaceId}/rename") { handler.form(call) { caller, parameters -> renameWorkspace(call, caller, parameters) } }
    post("/admin/workspaces/{workspaceId}/trash") { handler.form(call) { caller, parameters -> trashWorkspace(call, caller, parameters) } }
    post("/admin/workspaces/{workspaceId}/restore") { handler.form(call) { caller, _ -> restoreWorkspace(call, caller) } }
    // M8.5: the organization's share links (with titles; personal pages without): revoke one (Undo), revoke every public one.
    post("/admin/links/{linkId}/revoke") { handler.form(call) { caller, _ -> revokeLink(call, caller) } }
    post("/admin/links/{linkId}/restore") { handler.form(call) { caller, _ -> restoreLink(call, caller) } }
    post("/admin/links/revoke-public") { handler.form(call) { caller, _ -> revokeAllPublicLinks(call, caller) } }
    // docs/scheduler.md §4.3: Organization › Checks.
    post(AdminChecks.ACTION_PATH) { handler.form(call) { caller, parameters -> checkAction(call, caller, parameters) } }
    post(AdminChecks.RUN_PATH) { handler.form(call) { caller, _ -> runChecks(call, caller) } }
    post(AdminChecks.SETTINGS_PATH) { handler.form(call) { caller, parameters -> checkSettings(call, caller, parameters) } }
    // §3: the agents overview's Revoke keys (one agent) and Revoke all keys (one person).
    post("/admin/agents/{agentId}/revoke") { handler.form(call) { caller, _ -> revokeAgent(call, caller) } }
    post("/admin/agents/people/{userId}/revoke") { handler.form(call) { caller, _ -> revokePersonsAgents(call, caller) } }
    // §4: "Got it" on the Overview's banner saying where the server pages went (only hides it in this browser).
    post(AdminOrgPages.MOVED_NOTICE_DISMISS) { handler.form(call) { _, _ -> dismissMovedNotice(call) } }
    // M8.7 GR-M5 (ui-groups.md §3, §4.1): groups, invite links, blocks.
    with(handler.groupAreas) { groupRoutes(handler) }
    // docs/publish.md §11.4: an address's grant page (Owners and Admins).
    with(handler.addressAreas) { addressGrantRoutes() }
}

/** The organization scope's work: access, pages, dialogs, actions. */
internal class AdminOrgHandler(internal val panel: AdminPanel) {
    private val accounts = panel.accounts
    private val organizations = panel.organizations
    private val clock get() = accounts.clock

    /** An organization page's caller: the session and the organization context. */
    class Caller(val session: AuthenticatedSession, val context: AdminOrgPages.OrgContext) {
        val actor: Actor.Person get() = Actor.Person(session.userId, session.sessionId)
    }

    private suspend fun authContext(): AuthPages.Context {
        val setting = accounts.admin.serverNameSetting()
        return AuthPages.Context(setting ?: accounts.config.serverName, named = setting != null, host = panel.host, iconUrl = accounts.serverIcon?.current()?.url)
    }

    internal suspend fun ApplicationCall.notFound() = respondNotFoundPage(authContext(), panel.security, returnPath?.let { "/admin" })

    internal fun ApplicationCall.client() = panel.security.clientAddress(this)

    private fun callerOf(viewer: AdminViewer.OrganizationAdmin): Caller =
        Caller(viewer.session, AdminOrgPages.OrgContext(viewer.organization, viewer.role, viewer.session.session.csrfToken, clock.now(), viewer.session.userId.value))

    /** The caller if [session]'s user is an Owner or Admin of the organization (and not the admin account), else null. */
    private suspend fun callerFor(session: AuthenticatedSession): Caller? =
        (panel.directory.viewerOf(session) as? AdminViewer.OrganizationAdmin)?.let(::callerOf)

    /**
     * `GET /admin/o/{orgId}[/…]` (the organization scope before M9.7): 303 to the page's path in the one admin area, for
     * bookmarks. Only a plain path of slugs and ids is mapped, and the target is always a path of this server.
     */
    suspend fun redirectOldPath(call: ApplicationCall, rest: List<String>) {
        // Only the Owners and Admins it was theirs: a signed-out GET gets the sign-in page, anyone else 404 (as before).
        val session = panel.security.browserSession(call)
            ?: return call.respondSeeOther(io.hiki.server.accounts.AdminAccountPaths.LOGIN + "?next=" + call.request.local.uri.encodeURLParameter())
        callerFor(session) ?: return call.notFound()
        val target = OrgArea.movedPath(rest) ?: return call.notFound()
        val query = call.request.queryParameters.entries().filter { it.key != "filter" || target.substringBefore('?') != OrgArea.People.path }
            .flatMap { (key, values) -> values.map { "${key.encodeURLParameter()}=${it.encodeURLParameter()}" } }
        val joined = if (query.isEmpty()) target else target + (if ('?' in target) "&" else "?") + query.joinToString("&")
        if (!AdminHandler.isAdminPath(joined)) return call.notFound()
        call.respondSeeOther(joined)
    }

    /** `GET /admin[/{area}]` for an Owner or Admin ([slug] null: the Overview). */
    suspend fun page(call: ApplicationCall, viewer: AdminViewer.OrganizationAdmin, slug: String?) {
        val caller = callerOf(viewer)
        val area = if (slug == null) OrgArea.Overview else OrgArea.bySlug(slug) ?: return call.notFound()
        val query = call.request.queryParameters
        val dialog = query["dialog"]?.let { dialogFor(caller, area, it, query) }
        renderOrgPage(call, caller, area, query, dialog, snackbarFor(query))
    }

    /** A page inside an area (a group's, a link's): the sign-in page without a session, 404 for anyone but Owners and Admins. */
    suspend fun subPage(call: ApplicationCall, render: suspend (Caller) -> Unit) {
        val session = panel.security.browserSession(call)
            ?: return call.respondSeeOther(io.hiki.server.accounts.AdminAccountPaths.LOGIN + "?next=" + call.request.local.uri.encodeURLParameter())
        val caller = callerFor(session) ?: return call.notFound()
        render(caller)
    }

    internal suspend fun renderOrgPage(call: ApplicationCall, caller: Caller, area: OrgArea, query: Parameters, overlay: Html?, snackbar: Html?, status: HttpStatusCode = HttpStatusCode.OK) {
        val context = caller.context
        val orgId = context.organization.id
        val content = when (area) {
            OrgArea.Overview -> {
                val members = (organizations.members(orgId, caller.session.userId) as? OrgResult.Done)?.value
                val guests = organizations.guests(orgId, caller.session.userId)
                val workspaces = accounts.workspaces.ofOrganization(orgId)
                val recent = accounts.organizations.auditEvents(orgId, limit = 4).map { it.second }
                val agents = panel.directory.organizationAgents()
                val links = accounts.links.current().links.values.filter { it.state == io.hiki.server.accounts.LinkState.Active }
                AdminOrgPages.overview(
                    context,
                    AdminOrgPages.OverviewNumbers(
                        members = members?.members?.size ?: 0,
                        guests = (guests as? OrgResult.Done)?.value?.guests?.size ?: 0,
                        workspaces = workspaces.size,
                        publicLinks = links.count { it.audience == "anyone" },
                        owners = members?.members?.count { it.orgRole == OrgRole.Owner.wireName } ?: 0,
                        admins = members?.members?.count { it.orgRole == OrgRole.Admin.wireName } ?: 0,
                        personalWorkspaces = personalWorkspaceIds().size,
                        groups = accounts.groups.ensureLoaded().groupsIn(io.hiki.core.access.GroupScope.Org(orgId)).size,
                        agents = agents.size,
                        agentKeys = agents.sumOf { it.keys.size },
                        links = links.size,
                    ),
                    recent, namesFor(recent, workspaces.associate { it.id to it.name }),
                    serverPagesMoved = call.request.cookies[AdminOrgPages.MOVED_NOTICE_COOKIE] == null && panel.directory.ranTheServerBefore(caller.session.userId),
                )
            }
            OrgArea.People -> {
                val response = (organizations.members(orgId, caller.session.userId) as? OrgResult.Done)?.value
                val guests = (organizations.guests(orgId, caller.session.userId) as? OrgResult.Done)?.value
                val filter = AdminOrgPages.PEOPLE_FILTERS.firstOrNull { it.first == query["filter"] }?.first ?: "all"
                AdminOrgPages.people(
                    context, filter, response?.members.orEmpty(), guests?.guests.orEmpty(), guests?.allowGuests ?: context.organization.settings.allowGuests,
                    groupAreas.blockedSections(caller),
                    inviteDisabledReason = if (mayInviteNewPeople()) null else AdminOrgPages.ADMIN_INVITES_OFF_TEXT,
                )
            }
            OrgArea.Workspaces -> {
                val response = (organizations.workspaceList(orgId, caller.session.userId) as? OrgResult.Done)?.value
                AdminOrgPages.workspaces(context, response?.workspaces.orEmpty(), organizations.trashed(orgId, caller.session.userId), personalWorkspaceIds().size)
            }
            OrgArea.Links -> AdminOrgPages.links(
                context,
                (panel.linkRows(orgWorkspaceIds(context), withTitles = true) + panel.linkRows(personalWorkspaceIds(), withTitles = false).map { it.asPersonal() })
                    .sortedByDescending { it.id },
            )
            OrgArea.Explorer -> explorer(caller, query)
            OrgArea.Agents -> {
                val filter = AdminOrgPages.AGENT_FILTERS.firstOrNull { it.first == query["filter"] }?.first ?: "all"
                AdminOrgPages.agents(context, panel.directory.organizationAgents(), filter)
            }
            OrgArea.Groups, OrgArea.InviteLinks -> groupAreas.areaContent(caller, area)
            OrgArea.Settings -> AdminOrgPages.settings(
                context, accounts.admin.serverName(), accounts.serverIcon?.current()?.url, accounts.links.rules(), addressAreas.settingsGroup(caller),
            )
            OrgArea.Checks -> checksPage(caller, query)
            OrgArea.Audit -> {
                val before = query["before"]?.toLongOrNull()
                val rows = accounts.organizations.auditEvents(orgId, limit = 101, before = before)
                val page = rows.take(100)
                val workspaceNames = accounts.workspaces.ofOrganization(orgId).associate { it.id to it.name }
                AdminOrgPages.audit(context, page, namesFor(page.map { it.second }, workspaceNames), if (rows.size > 100) page.last().first else null)
            }
        }
        renderOrgContent(call, caller, area, if (area == OrgArea.Overview) accounts.admin.serverName() else area.label, content, overlay, snackbar, status)
    }

    /** Who has access, limited to the organization's shared workspaces (personal ones stay private, A30). */
    private suspend fun explorer(caller: Caller, query: Parameters): Html {
        val shared = accounts.workspaces.ofOrganization(caller.context.organization.id)
        val sharedIds = shared.map { it.id }.toSet()
        val people = accounts.admin.listUsers(io.hiki.server.accounts.UserFilter.All).map { it.user }
            .filter { it.status == io.hiki.server.accounts.UserStatus.Active && !it.isAdminAccount }.sortedBy { it.displayName.lowercase() }
        // §3 "Who has access: this agent": the organization's people's agents (the Agents page lists the same).
        val agents = panel.directory.organizationAgents()
        val user = query["user"]?.takeIf(::isValidUuid)?.let { id -> people.firstOrNull { it.id.value == id } }
        val agent = if (user == null) query["agent"]?.let { id -> agents.firstOrNull { it.agentId == id } } else null
        val workspace = if (user == null && agent == null) query["workspace"]?.let { id -> shared.firstOrNull { it.id == id } } else null
        return AdminPages.explorer(
            AdminPages.Context(caller.context.csrf, caller.context.now, panel.host, caller.session.userId.value), people, shared, user, workspace,
            user?.let { panel.reachOf(it) }.orEmpty().filter { it.workspace.id in sharedIds }, workspace?.let { panel.peopleIn(it) }.orEmpty(),
            agents, agent, agent?.let { panel.agentReachOf(io.hiki.core.access.AgentId(it.agentId), it.ownerName, sharedIds) }.orEmpty(),
        )
    }

    /** The personal workspaces' ids (their links show without titles; the Workspaces page counts them). */
    private suspend fun personalWorkspaceIds(): Set<String> =
        accounts.workspaces.allRegistered().filter { it.ownerKind == "user" }.map { it.id }.toSet()

    /** The groups, invite links and blocks of the organization scope (M8.7 GR-M5). */
    internal val groupAreas = AdminOrgGroupHandler(this)

    /** docs/publish.md §11.4: Settings › Addresses and the grant pages. */
    internal val addressAreas = AdminOrgAddressHandler(this)

    /** Answers one organization page with [content] under [area] (an area, or a page inside one: a group's, a link's). */
    internal suspend fun renderOrgContent(call: ApplicationCall, caller: Caller, area: OrgArea, title: String, content: Html, overlay: Html?, snackbar: Html?, status: HttpStatusCode = HttpStatusCode.OK) {
        val context = caller.context
        val document = AdminDocument(
            title, Area.Overview, content, overlay, snackbar,
            showPane = !(area == OrgArea.Overview && call.request.local.uri.substringBefore('?') == "/admin"),
            organization = OrgNav(context.organization.name, context.role?.name ?: "Admin", area),
        )
        call.respondAdminPage(frameFor(caller.session), document, status)
    }

    /** The frame of an organization page: no server badges (they are the admin account's). */
    internal suspend fun frameFor(session: AuthenticatedSession): FrameInfo = FrameInfo(
        serverName = accounts.admin.serverName(), host = panel.host, version = panel.version, iconUrl = accounts.serverIcon?.current()?.url,
        csrf = session.session.csrfToken, badges = emptyMap(), account = panel.frameAccount(session),
        signOutPath = panel.directory.signOutPath(session),
    )

    private suspend fun namesFor(events: List<io.hiki.server.accounts.AuditEvent>, workspaceNames: Map<String, String>): Map<String, String> {
        val userIds = events.flatMap { listOfNotNull(it.actorUserId, it.targetId?.takeIf { _ -> it.targetKind == "user" }) }.distinct().filter(::isValidUuid)
        val users = userIds.mapNotNull { id -> accounts.user(UserId(id))?.let { id to it.displayName } }.toMap()
        return workspaceNames + users
    }

    // ---- Dialogs ----

    private suspend fun dialogFor(caller: Caller, area: OrgArea, name: String, query: Parameters): Html? {
        val context = caller.context
        val token = context.csrf
        val people = context.path(OrgArea.People)
        return when (area) {
            OrgArea.People -> when (name) {
                // guest-accounts.md §2: "Someone new?" → Invite someone, Member | Guest (no workspace rows here).
                // §13: `account=guest` (the People page's ▾ → Invite a guest…) preselects Guest.
                "invite" -> if (mayInviteNewPeople()) {
                    AdminDialogs.invite(
                        token, people, null, null, null, null, emptyMap(),
                        kind = AdminDialogs.InviteKind(guest = query["account"] == "guest"), action = "${context.base}/account-invites",
                    )
                } else null
                "make-member" -> {
                    val user = query["user"]?.takeIf(::isValidUuid)?.let { accounts.user(UserId(it)) } ?: return null
                    AdminDialogs.confirm(
                        token, "Make ${user.displayName} a member?",
                        // A guest account gets its personal workspace now; a former member still has theirs.
                        if (user.isGuestAccount) "${user.displayName} joins ${context.organization.name} as a Member and gets a personal workspace. Their page shares stay; the removal date is cleared."
                        else "${user.displayName} joins ${context.organization.name} again as a Member and sees its shared workspaces. Their page shares stay.",
                        "${context.base}/guests/${user.id.value}/make-member", "Make member", people, iconName = "person_add",
                    )
                }
                "block" -> groupAreas.blockDialog(caller, query)
                "remove" -> {
                    val user = query["user"]?.takeIf(::isValidUuid)?.let { accounts.user(UserId(it)) } ?: return null
                    AdminDialogs.confirm(
                        token, "Remove ${user.displayName} from ${context.organization.name}?",
                        "${user.displayName} becomes a guest where pages are shared with them and loses access to the shared workspaces. Their personal workspace isn’t affected.",
                        "${context.base}/members/${user.id.value}/remove", "Remove", people, danger = true, iconName = "person_off",
                    )
                }
                "remove-guest" -> {
                    val user = query["user"]?.takeIf(::isValidUuid)?.let { accounts.user(UserId(it)) } ?: return null
                    AdminDialogs.confirm(
                        token, "Remove ${user.displayName}",
                        "Removes all of ${user.displayName}’s page grants in ${context.organization.name}. Their devices drop those pages at the next sync; edits they made stay.",
                        "${context.base}/guests/${user.id.value}/remove", "Remove", "$people?filter=guests", danger = true,
                    )
                }
                // Owners only (Admins see Owners read-only): the picker, then the confirmation.
                "make-owner" -> if (context.isOwner) makeOwnerDialog(caller, query["user"]) else null
                "remove-owner" -> {
                    if (!context.isOwner) return null
                    val user = query["user"]?.takeIf(::isValidUuid)?.let { accounts.user(UserId(it)) } ?: return null
                    val owners = panel.directory.owners()
                    if (owners.none { it.id == user.id }) return null
                    AdminOwnerPages.removeOwnerDialog(token, user, owners, self = user.id == caller.session.userId, "/admin/owners/${user.id.value}/remove", people)
                }
                else -> null
            }
            OrgArea.Agents -> when (name) {
                "revoke-agent" -> {
                    val agent = panel.directory.organizationAgents().firstOrNull { it.agentId == query["agent"] } ?: return null
                    AdminOwnerPages.revokeAgentDialog(token, agent, context.now, "/admin/agents/${agent.agentId}/revoke", OrgArea.Agents.path)
                }
                "revoke-person" -> {
                    val owner = query["user"]?.takeIf(::isValidUuid)?.let { accounts.user(UserId(it)) } ?: return null
                    val agents = panel.directory.organizationAgents().filter { it.ownerUserId == owner.id }
                    AdminOwnerPages.revokePersonDialog(token, owner.displayName, agents, "/admin/agents/people/${owner.id.value}/revoke", OrgArea.Agents.path, context.now)
                }
                else -> null
            }
            OrgArea.Explorer -> if (name == "why") {
                val user = query["user"]?.takeIf(::isValidUuid)?.let { accounts.user(UserId(it)) } ?: return null
                val workspaceId = query["workspace"]?.takeIf { id -> accounts.workspaces.registered(id)?.organizationId == context.organization.id } ?: return null
                AdminDialogs.why(OrgArea.Explorer.path + "?user=${user.id.value}", user, panel.reachOf(user).firstOrNull { it.workspace.id == workspaceId })
            } else {
                null
            }
            OrgArea.Workspaces -> when (name) {
                "new" -> AdminOrgPages.newWorkspaceDialog(context, null, null, null)
                "rename" -> {
                    val workspace = query["workspace"]?.let { accounts.workspaces.registered(it) }?.takeIf { it.organizationId == context.organization.id } ?: return null
                    AdminOrgPages.renameWorkspaceDialog(context, workspace.id, workspace.name, null)
                }
                "trash" -> {
                    val workspace = query["workspace"]?.let { accounts.workspaces.registered(it) }?.takeIf { it.organizationId == context.organization.id } ?: return null
                    val action = "${context.base}/workspaces/${workspace.id}/trash"
                    if (!accounts.sessions.hasRecentAuth(caller.session)) return reauthDialog(caller, "Move ${workspace.name} to the trash", action, emptyList(), context.path(OrgArea.Workspaces), null)
                    AdminDialogs.confirm(
                        token, "Move ${workspace.name} to the trash?",
                        "Nobody can open it any more, members and guests included; their devices drop it at the next sync. You can restore it from this page.",
                        action, "Move to trash", context.path(OrgArea.Workspaces), danger = true, iconName = "warning",
                    )
                }
                else -> null
            }
            // ui-admin-merged.md: the Owners set the server's name and image.
            OrgArea.Settings -> when (name) {
                "rename" -> if (context.isOwner) AdminDialogs.serverName(token, OrgArea.Settings.path, accounts.admin.serverName(), null) else null
                "image" -> when {
                    !context.isOwner -> null
                    !accounts.sessions.hasRecentAuth(caller.session) ->
                        reauthDialog(caller, "Change the server image", "/admin/reauth", listOf("next" to "${OrgArea.Settings.path}?dialog=image"), OrgArea.Settings.path, null)
                    else -> AdminDialogs.serverImage(token, OrgArea.Settings.path, accounts.serverIcon?.current()?.url, null)
                }
                else -> null
            }
            OrgArea.Groups, OrgArea.InviteLinks -> groupAreas.dialogFor(caller, area, name, query)
            else -> null
        }
    }

    private suspend fun reauthDialog(caller: Caller, what: String, action: String, fields: List<Pair<String, String>>, close: String, refused: Refused?): Html {
        val needsCode = accounts.signIn.reauthAsksForCode(caller.session.userId)
        val passwordError = if (refused?.refusal == AuthRefusal.WrongPassword) AuthPages.fieldMessage(AuthRefusal.WrongPassword) else null
        val codeError = if (refused?.refusal == AuthRefusal.WrongCode) "That code didn’t work. Type the newest one" else null
        val banner = refused?.takeIf { passwordError == null && codeError == null }?.message
        return AdminDialogs.reauth(caller.session.session.csrfToken, what, action, fields, needsCode, close, passwordError, codeError, banner)
    }

    /** The ids of [context]'s organization's live workspaces. */
    private suspend fun orgWorkspaceIds(context: AdminOrgPages.OrgContext): Set<String> =
        accounts.workspaces.ofOrganization(context.organization.id).map { it.id }.toSet()

    /** [linkId] if it is a link of one of the organization's workspaces, else null (the form answers 404). */
    private suspend fun orgLink(call: ApplicationCall, caller: Caller): io.hiki.core.access.LinkId? {
        val linkId = call.parameters["linkId"]?.takeIf(::isValidUuid)?.let { io.hiki.core.access.LinkId(it) } ?: return null
        val link = accounts.links.current().link(linkId) ?: return null
        return linkId.takeIf { link.workspaceId in orgWorkspaceIds(caller.context) || link.workspaceId in personalWorkspaceIds() }
    }

    suspend fun revokeLink(call: ApplicationCall, caller: Caller) {
        val linkId = orgLink(call, caller) ?: return call.notFound()
        if (!accounts.links.revoke(linkId, caller.actor, call.client().coarse)) return call.notFound()
        call.respondSeeOther(caller.context.path(OrgArea.Links) + "?m=linkRevoked&l=${linkId.value}")
    }

    suspend fun restoreLink(call: ApplicationCall, caller: Caller) {
        val linkId = orgLink(call, caller) ?: return call.notFound()
        accounts.links.restore(linkId, caller.actor) ?: return call.notFound()
        done(call, caller, OrgArea.Links, "linkRestored")
    }

    suspend fun revokeAllPublicLinks(call: ApplicationCall, caller: Caller) {
        val count = accounts.links.revokeAllPublic(caller.actor, orgWorkspaceIds(caller.context) + personalWorkspaceIds(), call.client().coarse)
        call.respondSeeOther(caller.context.path(OrgArea.Links) + "?m=publicRevoked&n=$count")
    }

    private fun snackbarFor(query: Parameters): Html? {
        val text = when (query["m"]) {
            "linkRevoked" -> "Link revoked. It stopped working for everyone."
            "linkRestored" -> "Link works again"
            "publicRevoked" -> "${query["n"]?.toIntOrNull() ?: 0} public links revoked"
            "saved" -> "Saved"
            "checksRunning" -> "Checks are running"
            "role" -> "Role changed"
            "removed" -> "Removed"
            "guestRemoved" -> "Guest removed from every page here"
            "madeMember" -> "Now a member, with a personal workspace"
            "renamed" -> "Renamed"
            "created" -> "Workspace created"
            "access" -> "Who sees it changed"
            "trashed" -> "Moved to the trash"
            "restored" -> "Restored"
            "groupCreated" -> "Group created. Nobody gets an invitation."
            "groupDeleted" -> "Group deleted"
            "promoted" -> "Promoted. Anyone in the organization can share with it now."
            "memberAdded" -> "Added. No invitation is sent; they have access now."
            "memberRemoved" -> "Removed. They lose what they reached only through it."
            "managerAdded" -> "Manager added"
            "managerRemoved" -> "Manager removed"
            "inviteSaved" -> "Saved. Changes apply to the next people who join."
            "inviteReset" -> "New address. The old one stopped working."
            "inviteRevoked" -> "Link revoked. People who joined stay."
            "inviteRestored" -> "Link works again"
            "joinedRemoved" -> "Removed. The use isn’t given back."
            "blocked" -> "Blocked. Access ended on every device."
            "unblocked" -> "Unblocked"
            "ownerAdded" -> "Owner added. Tell them yourself: Hiki sends no email."
            "ownerRemoved" -> "No longer an Owner"
            // M9.8: the same revoke signs connected apps out; with no key among it, that is all it did.
            "keysRevoked" -> if ((query["n"]?.toIntOrNull() ?: 0) == 0) {
                "Revoked: connected apps are signed out. The agents keep their access."
            } else {
                "${query["n"]?.toIntOrNull() ?: 0} agent key${if (query["n"] == "1") "" else "s"} revoked. The agents keep their access."
            }
            "serverRenamed" -> "Name changed"
            "imageSaved" -> "Image saved"
            "imageRemoved" -> "Image removed"
            else -> return null
        }
        return html { element("div", "class" to "snack", "role" to "status", "data-snack" to true) { element("span") { text(text) } } }
    }

    // ---- Forms ----

    /** A form of an organization page: its Owner or Admin (404 before the body otherwise), then CSRF, then [action]. */
    suspend fun form(call: ApplicationCall, action: suspend AdminOrgHandler.(Caller, Parameters) -> Unit) {
        val session = panel.security.browserSession(call) ?: return call.notFound()
        val caller = callerFor(session) ?: return call.notFound()
        val parameters = if (call.request.contentType().match(ContentType.Application.FormUrlEncoded)) call.receiveParameters() else Parameters.Empty
        if (!checkCsrf(call, session, parameters["csrf"])) return
        action(caller, parameters)
    }

    private suspend fun checkCsrf(call: ApplicationCall, session: AuthenticatedSession, presented: String?): Boolean {
        if (constantTimeEquals(presented.orEmpty().encodeToByteArray(), session.session.csrfToken.encodeToByteArray())) return true
        call.respondAuthPage(AuthPages.formExpired(authContext()), HttpStatusCode.Forbidden)
        return false
    }

    /**
     * True if the caller entered their password in the last 10 minutes or does so now (the dialog's fields); else answers
     * the page with "Confirm it's you" carrying the form's own fields, so the action continues (A31's rule).
     */
    private suspend fun recentAuthOrDialog(call: ApplicationCall, session: AuthenticatedSession, parameters: Parameters, what: String, action: String, closeHref: String, respondPage: suspend (Html, HttpStatusCode) -> Unit): Boolean {
        if (accounts.sessions.hasRecentAuth(session)) return true
        val password = parameters["reauthPassword"]
        var refused: Refused? = null
        if (password != null) {
            refused = accounts.signIn.reauthenticate(session, password, parameters["reauthCode"]?.takeIf { it.isNotBlank() }, call.client())
            if (refused == null) return true
        }
        val fields = parameters.entries().filter { it.key !in setOf("csrf", "reauthPassword", "reauthCode") }.flatMap { (key, values) -> values.map { key to it } }
        val status = when (refused?.refusal) {
            null -> HttpStatusCode.Forbidden
            AuthRefusal.RateLimited -> HttpStatusCode.TooManyRequests
            else -> HttpStatusCode.Unauthorized
        }
        val needsCode = accounts.signIn.reauthAsksForCode(session.userId)
        val passwordError = if (refused?.refusal == AuthRefusal.WrongPassword) AuthPages.fieldMessage(AuthRefusal.WrongPassword) else null
        val codeError = if (refused?.refusal == AuthRefusal.WrongCode) "That code didn’t work. Type the newest one" else null
        val banner = refused?.takeIf { passwordError == null && codeError == null }?.message
        respondPage(AdminDialogs.reauth(session.session.csrfToken, what, action, fields, needsCode, closeHref, passwordError, codeError, banner), status)
        return false
    }

    /** Answers an organization page with [overlay] (a dialog with errors, a refusal snackbar). */
    internal suspend fun showOrgPage(call: ApplicationCall, caller: Caller, area: OrgArea, overlay: Html?, snackbar: Html? = null, status: HttpStatusCode = HttpStatusCode.OK) =
        renderOrgPage(call, caller, area, Parameters.Empty, overlay, snackbar, status)

    internal suspend fun refusal(call: ApplicationCall, caller: Caller, area: OrgArea, result: OrgResult<*>) {
        val message = when (result) {
            is OrgResult.Refused -> when (result.reason) {
                "needsOrgOwner" -> "Only owners can do that."
                else -> "Only owners and admins can do that."
            }
            is OrgResult.NotPossible -> when (result.reason) {
                "lastOwner" -> "${AdminOwnerPages.LAST_OWNER_REASON}."
                "invalidName" -> "Use 1–100 characters."
                else -> "That isn’t possible."
            }
            OrgResult.NotFound -> "Not found."
            OrgResult.ReauthRequired -> "Confirm it’s you first."
            is OrgResult.Done -> return
        }
        val status = when (result) {
            OrgResult.NotFound -> HttpStatusCode.NotFound
            is OrgResult.NotPossible -> HttpStatusCode.Conflict
            else -> HttpStatusCode.Forbidden
        }
        val snackbar = html { element("div", "class" to "snack", "role" to "alert", "data-snack" to true) { element("span") { text(message) } } }
        showOrgPage(call, caller, area, null, snackbar, status)
    }

    // ---- Checks (docs/scheduler.md §4.3) ----

    private suspend fun checksPage(caller: Caller, query: Parameters): io.hiki.server.accounts.Html {
        val context = caller.context
        val orgId = context.organization.id
        val findings = accounts.checks.findingsFor(orgId)
        val orgWorkspaces = orgWorkspaceIds(context)
        val titles = panel.linkRows(orgWorkspaces, withTitles = true).associate { it.id to it.title }
        val rows = findings.map { finding ->
            val title = when {
                finding.facts.audience == null -> finding.facts.subjectName
                finding.workspaceId in orgWorkspaces -> titles[finding.subjectId] ?: "Untitled"
                else -> null
            }
            val creator = finding.facts.creatorId?.takeIf(::isValidUuid)?.let { accounts.user(UserId(it))?.displayName }
            AdminChecks.Row(finding, title, creator)
        }
        val filter = AdminChecks.FILTERS.firstOrNull { it.first == query["filter"] }?.first ?: "all"
        return AdminChecks.page(context, accounts.checks.organizationLabels, rows, context.organization.settings.checks, filter, accounts.checks.lastRunAt())
    }

    suspend fun checkAction(call: ApplicationCall, caller: Caller, parameters: Parameters) {
        val check = parameters["check"].orEmpty()
        val subject = parameters["subject"].orEmpty()
        val action = parameters["action"].orEmpty()
        if (!accounts.checks.actAsAdmin(caller.context.organization.id, caller.actor, check, subject, action)) return call.notFound()
        done(call, caller, OrgArea.Checks, "saved")
    }

    suspend fun runChecks(call: ApplicationCall, caller: Caller) {
        accounts.checks.runAllNow()
        done(call, caller, OrgArea.Checks, "checksRunning")
    }

    suspend fun checkSettings(call: ApplicationCall, caller: Caller, parameters: Parameters) {
        val organization = caller.context.organization
        val current = organization.settings.checks
        val check = parameters["check"] ?: call.request.queryParameters["check"]
        val value = parameters["value"].orEmpty()
        val updated = when (parameters["key"]) {
            "tell" -> current.copy(tellAdmins = value == "both")
            "on" -> {
                val rule = check?.let(current::rule) ?: return call.notFound()
                current.with(check, rule.copy(on = value.toBooleanStrictOrNull() ?: return call.notFound()))
            }
            "days" -> {
                val rule = check?.let(current::rule) ?: return call.notFound()
                val days = value.toIntOrNull()?.takeIf { it in io.hiki.core.checks.CheckSettings.CHOICES[check].orEmpty() } ?: return call.notFound()
                current.with(check, rule.copy(days = days))
            }
            else -> return call.notFound()
        }
        accounts.organizations.updateSettings(organization.id, organization.settings.copy(checks = updated), caller.actor, call.client().coarse, checksToo = true)
        done(call, caller, OrgArea.Checks, "saved")
    }

    internal suspend fun done(call: ApplicationCall, caller: Caller, area: OrgArea, message: String) =
        call.respondSeeOther(caller.context.path(area) + "?m=$message")

    suspend fun changeRole(call: ApplicationCall, caller: Caller, parameters: Parameters) {
        val target = call.parameters["userId"]?.takeIf(::isValidUuid)?.let(::UserId) ?: return call.notFound()
        val role = OrgRole.ofWire(parameters["value"]) ?: return refusal(call, caller, OrgArea.People, OrgResult.NotPossible("invalidRole"))
        when (val result = organizations.changeRole(caller.context.organization.id, caller.actor, target, role, ipCoarse = call.client().coarse)) {
            is OrgResult.Done -> done(call, caller, OrgArea.People, "role")
            else -> refusal(call, caller, OrgArea.People, result)
        }
    }

    suspend fun removeMember(call: ApplicationCall, caller: Caller) {
        val target = call.parameters["userId"]?.takeIf(::isValidUuid)?.let(::UserId) ?: return call.notFound()
        when (val result = organizations.removeMember(caller.context.organization.id, caller.actor, target, ipCoarse = call.client().coarse)) {
            is OrgResult.Done -> done(call, caller, OrgArea.People, "removed")
            else -> refusal(call, caller, OrgArea.People, result)
        }
    }

    suspend fun removeGuest(call: ApplicationCall, caller: Caller) {
        val target = call.parameters["userId"]?.takeIf(::isValidUuid)?.let(::UserId) ?: return call.notFound()
        when (val result = organizations.removeGuest(caller.context.organization.id, caller.actor, target, ipCoarse = call.client().coarse)) {
            is OrgResult.Done -> done(call, caller, OrgArea.People, "guestRemoved")
            else -> refusal(call, caller, OrgArea.People, result)
        }
    }

    /** The server's "Owners and Admins may invite new people" (guest-accounts.md §2 ★Q2: covers member and guest invites). */
    private suspend fun mayInviteNewPeople(): Boolean = accounts.admin.identitySettings().adminsMayInvite

    /** An Owner's or Admin's single-use account invite, Member or Guest (guest-accounts.md §2); the link is shown once. */
    suspend fun createAccountInvite(call: ApplicationCall, caller: Caller, parameters: Parameters) {
        if (!mayInviteNewPeople()) return refusal(call, caller, OrgArea.People, OrgResult.Refused("newAccountsNotAllowed"))
        val people = caller.context.path(OrgArea.People)
        val guest = parameters["account"] == "guest"
        val kind = AdminDialogs.InviteKind(guest, parameters["removeAfter"], parameters["removeAfterDate"])
        val username = parameters["username"]?.trim()?.takeIf { it.isNotEmpty() }
        val days = parameters["days"]?.toIntOrNull()?.coerceIn(1, 30) ?: 7
        val removeAfter = if (guest) AdminGuests.removeAfter(kind.removeAfter, kind.removeAfterDate, accounts.clock.now()) else AdminGuests.RemoveAfter(null)
        val errors = LinkedHashMap<String, String>()
        if (removeAfter.error != null) errors["removeAfterDate"] = removeAfter.error
        if (errors.isEmpty()) {
            val created = GuestPages.createOrgInvite(accounts, guestInvites, caller.context.organization.id.value, guest, username, removeAfter.at, days, caller.actor)
            created.onSuccess { url ->
                val text = "Copy it now: it’s shown only once. Single use · " + (if (guest) "guest account · " else "") + "expires in $days day${if (days == 1) "" else "s"}" +
                    (removeAfter.at?.let { " · the account is removed after ${AdminGuests.day(it)}" } ?: "") + "."
                return showOrgPage(call, caller, OrgArea.People, AdminDialogs.linkReady("Invite link ready", "link", text, url, people))
            }
            errors["form"] = created.exceptionOrNull()?.message ?: GuestPages.NOT_POSSIBLE
        }
        showOrgPage(
            call, caller, OrgArea.People,
            AdminDialogs.invite(caller.context.csrf, people, null, username, null, days.toString(), errors, kind = kind, action = "${caller.context.base}/account-invites"),
            status = HttpStatusCode.UnprocessableEntity,
        )
    }

    /** The guest invites of People → Invite (the service behind `POST /api/v1/guest-invites`). */
    private val guestInvites by lazy { io.hiki.server.workspaces.GuestInvites(accounts, panel.workspaces) }

    suspend fun makeMember(call: ApplicationCall, caller: Caller) {
        val target = call.parameters["userId"]?.takeIf(::isValidUuid)?.let(::UserId) ?: return call.notFound()
        when (val result = organizations.makeMember(caller.context.organization.id, caller.actor, target, ipCoarse = call.client().coarse)) {
            is OrgResult.Done -> done(call, caller, OrgArea.People, "madeMember")
            else -> refusal(call, caller, OrgArea.People, result)
        }
    }

    suspend fun settings(call: ApplicationCall, caller: Caller, parameters: Parameters) {
        if (parameters["key"] == "linkLifetime") {
            // One server is one organization (accounts.md item 14): its longest link lifetime is the server's link rule.
            val days = if (parameters["value"] == "none") null else parameters["value"]?.toIntOrNull()?.takeIf { it in setOf(7, 30, 90, 365) } ?: return refusal(call, caller, OrgArea.Settings, OrgResult.NotPossible("invalid"))
            accounts.links.setRule(io.hiki.server.accounts.LinkSettings.MAX_LIFETIME_DAYS, days?.toString(), caller.actor)
            return done(call, caller, OrgArea.Settings, "saved")
        }
        if (parameters["key"] == "guestsPerMember") {
            // guest-accounts.md Q2 (2026-11-30): one of the offered limits; Organizations.update refuses anything else.
            val limit = parameters["value"]?.toIntOrNull() ?: return refusal(call, caller, OrgArea.Settings, OrgResult.NotPossible("invalid"))
            return when (val result = organizations.update(caller.context.organization.id, caller.actor, UpdateOrganizationRequest(guestsPerMember = limit), call.client().coarse)) {
                is OrgResult.Done -> done(call, caller, OrgArea.Settings, "saved")
                else -> refusal(call, caller, OrgArea.Settings, result)
            }
        }
        val value = parameters["value"]?.toBooleanStrictOrNull() ?: return refusal(call, caller, OrgArea.Settings, OrgResult.NotPossible("invalid"))
        if (parameters["key"] == "allowPublicLinks") {
            // The organization's switch and the server's link rule are one setting now (item 14): off stops every public link.
            accounts.links.setRule(io.hiki.server.accounts.LinkSettings.ALLOW_PUBLIC_LINKS, value.toString(), caller.actor)
        }
        if (parameters["key"] == "allowPublishing") {
            // Like public links: one server is one organization, so the switch is the server's publish rule as well.
            accounts.database.transaction { setSetting(io.hiki.server.publish.PublishSettings.SERVER_ALLOW, value.toString()) }
        }
        val request = when (parameters["key"]) {
            "allowGuests" -> UpdateOrganizationRequest(allowGuests = value)
            "allowPublishing" -> UpdateOrganizationRequest(allowPublishing = value)
            "allowPublicLinks" -> UpdateOrganizationRequest(allowPublicLinks = value)
            "membersMayCreateWorkspaces" -> UpdateOrganizationRequest(membersMayCreateWorkspaces = value)
            "membersMayCreateGroups" -> UpdateOrganizationRequest(membersMayCreateGroups = value)
            "membersMayInviteGuests" -> UpdateOrganizationRequest(membersMayInviteGuests = value)
            else -> return refusal(call, caller, OrgArea.Settings, OrgResult.NotPossible("invalid"))
        }
        val back = parameters["back"]?.takeIf { it.startsWith(caller.context.base) && "//" !in it && it.length < 200 } ?: caller.context.path(OrgArea.Settings)
        when (val result = organizations.update(caller.context.organization.id, caller.actor, request, call.client().coarse)) {
            is OrgResult.Done -> call.respondSeeOther(back.substringBefore('?') + "?m=saved")
            else -> refusal(call, caller, OrgArea.Settings, result)
        }
    }

    // ---- The server's name and image (Owners; ui-admin-merged.md: read-only for the admin account) ----

    private suspend fun ownerOrRefusal(call: ApplicationCall, caller: Caller): Boolean {
        if (caller.context.isOwner) return true
        refusal(call, caller, OrgArea.Settings, OrgResult.Refused("needsOrgOwner"))
        return false
    }

    /** `POST /admin/server/name`: the server's name, which is the organization's too (both renamed together). */
    suspend fun serverName(call: ApplicationCall, caller: Caller, parameters: Parameters) {
        if (!ownerOrRefusal(call, caller)) return
        val value = parameters["serverName"].orEmpty()
        when (val result = accounts.admin.updateSettings(caller.actor, serverName = value)) {
            is io.hiki.server.accounts.AdminResult.Done -> {
                organizations.update(caller.context.organization.id, caller.actor, UpdateOrganizationRequest(name = value.trim()), call.client().coarse)
                done(call, caller, OrgArea.Settings, "serverRenamed")
            }
            is io.hiki.server.accounts.AdminResult.Failed -> showOrgPage(
                call, caller, OrgArea.Settings,
                AdminDialogs.serverName(caller.context.csrf, OrgArea.Settings.path, value, result.refusals.byField["serverName"]?.let(AuthPages::fieldMessage) ?: "Enter a name of 1 to 64 characters."),
                status = HttpStatusCode.UnprocessableEntity,
            )
        }
    }

    /** `POST /admin/server/image` (multipart: `icon`, the pixels hiki-admin.js prepared; deploy.md D1), Owners only. */
    suspend fun serverImage(call: ApplicationCall) {
        val session = panel.security.browserSession(call) ?: return call.notFound()
        val caller = callerFor(session) ?: return call.notFound()
        val form = when {
            call.request.contentType().match(ContentType.MultiPart.FormData) -> call.receiveIconForm()
            call.request.contentType().match(ContentType.Application.FormUrlEncoded) -> IconForm(call.receiveParameters().entries().associate { it.key to it.value.first() }, null, 0)
            else -> IconForm(emptyMap(), null, 0)
        }
        if (!checkCsrf(call, session, form.fields["csrf"])) return
        if (!ownerOrRefusal(call, caller)) return
        val settings = OrgArea.Settings.path
        if (!accounts.sessions.hasRecentAuth(session)) {
            return showOrgPage(call, caller, OrgArea.Settings, reauthDialog(caller, "Change the server image", "/admin/reauth", listOf("next" to "$settings?dialog=image"), settings, null), status = HttpStatusCode.Forbidden)
        }
        val store = accounts.serverIcon ?: return call.notFound()
        val upload = when {
            form.file == null && form.fileSize == 0L -> ImageUpload.Refused(io.hiki.core.accounts.ImageRefusals.UNSUPPORTED_TYPE)
            form.fileSize > ImageRules.MAX_BYTES -> ImageUpload.Refused(io.hiki.core.accounts.ImageRefusals.TOO_LARGE, form.fileSize)
            else -> store.save(form.file ?: ByteArray(0))
        }
        when (upload) {
            is ImageUpload.Accepted -> {
                accounts.auditIconChange(caller.actor, upload.hash, call.client())
                done(call, caller, OrgArea.Settings, "imageSaved")
            }
            is ImageUpload.Refused -> showOrgPage(
                call, caller, OrgArea.Settings,
                AdminDialogs.serverImage(caller.context.csrf, settings, store.current()?.url, if (form.file == null && form.fileSize == 0L) "Choose an image first" else iconRefusalMessage(upload, form.fileSize)),
                status = HttpStatusCode.UnprocessableEntity,
            )
        }
    }

    suspend fun removeServerImage(call: ApplicationCall, caller: Caller, parameters: Parameters) {
        if (!ownerOrRefusal(call, caller)) return
        val ok = recentAuthOrDialog(call, caller.session, parameters, "Remove the server image", "/admin/server/image/remove", OrgArea.Settings.path) { overlay, status ->
            showOrgPage(call, caller, OrgArea.Settings, overlay, status = status)
        }
        if (!ok) return
        val store = accounts.serverIcon ?: return call.notFound()
        store.remove()
        accounts.auditIconChange(caller.actor, null, call.client())
        done(call, caller, OrgArea.Settings, "imageRemoved")
    }

    /** "Confirm it's you" before a dialog (the server image): `POST /admin/reauth` `next` → 303 `next`, else the dialog again. */
    suspend fun reauth(call: ApplicationCall, caller: Caller, parameters: Parameters) {
        val next = parameters["next"]?.takeIf(AdminHandler::isAdminPath) ?: "/admin"
        val refused = accounts.signIn.reauthenticate(caller.session, parameters["reauthPassword"].orEmpty(), parameters["reauthCode"]?.takeIf { it.isNotBlank() }, call.client())
        if (refused == null) return call.respondSeeOther(next)
        val area = OrgArea.bySlug(next.substringBefore('?').removePrefix("/admin/")) ?: OrgArea.Overview
        showOrgPage(
            call, caller, area, reauthDialog(caller, "This", "/admin/reauth", listOf("next" to next), area.path, refused),
            status = if (refused.refusal == AuthRefusal.RateLimited) HttpStatusCode.TooManyRequests else HttpStatusCode.Unauthorized,
        )
    }

    // ---- Owners (ui-admin-merged.md §2: Owners make and remove Owners; Admins see them read-only) ----

    private suspend fun makeOwnerDialog(caller: Caller, userParameter: String?): Html? {
        val context = caller.context
        val people = context.path(OrgArea.People)
        val members = (organizations.members(context.organization.id, caller.session.userId) as? OrgResult.Done)?.value?.members.orEmpty()
        val picked = userParameter?.takeIf(::isValidUuid)?.let { id -> members.firstOrNull { it.userId == id } }
        if (picked != null) {
            val role = OrgRole.ofWire(picked.orgRole)
            if (role == OrgRole.Owner) return null
            val user = accounts.user(UserId(picked.userId)) ?: return null
            return AdminOwnerPages.makeOwnerConfirm(context.csrf, user, role, accounts.admin.serverName(), forAdminAccount = false, "/admin/owners", people)
        }
        val candidates = members.filter { OrgRole.ofWire(it.orgRole) != OrgRole.Owner }.mapNotNull { member ->
            accounts.user(UserId(member.userId))?.let { AdminOwnerPages.Candidate(it, OrgRole.ofWire(member.orgRole), "${member.workspaces} workspace${if (member.workspaces == 1) "" else "s"}") }
        }
        return AdminOwnerPages.ownerPicker(candidates, accounts.admin.serverName(), forAdminAccount = false, people)
    }

    /** `POST /admin/owners` `user`: an Owner makes a member Owner, after Confirm it's you. */
    suspend fun makeOwner(call: ApplicationCall, caller: Caller, parameters: Parameters) {
        if (!caller.context.isOwner) return refusal(call, caller, OrgArea.People, OrgResult.Refused("needsOrgOwner"))
        val target = parameters["user"]?.takeIf(::isValidUuid)?.let(::UserId) ?: return call.notFound()
        val user = accounts.user(target) ?: return call.notFound()
        val ok = recentAuthOrDialog(call, caller.session, parameters, "Make ${user.displayName} an Owner", "/admin/owners", OrgArea.People.path) { overlay, status ->
            showOrgPage(call, caller, OrgArea.People, overlay, status = status)
        }
        if (!ok) return
        val change = panel.directory.makeOwner(caller.actor, target, call.client().coarse)
        if (change == AdminChange.ReauthRequired) {
            // The 10 minutes ran out between the check and the change: Confirm it's you again, then the same form.
            return showOrgPage(
                call, caller, OrgArea.People,
                reauthDialog(caller, "Make ${user.displayName} an Owner", "/admin/owners", listOf("user" to target.value), OrgArea.People.path, null),
                status = HttpStatusCode.Forbidden,
            )
        }
        ownerChange(call, caller, change, "ownerAdded")
    }

    /** `POST /admin/owners/{userId}/remove` `value`: an Owner removes an Owner (or steps down); never the last one. */
    suspend fun removeOwner(call: ApplicationCall, caller: Caller, parameters: Parameters) {
        if (!caller.context.isOwner) return refusal(call, caller, OrgArea.People, OrgResult.Refused("needsOrgOwner"))
        val target = call.parameters["userId"]?.takeIf(::isValidUuid)?.let(::UserId) ?: return call.notFound()
        val newRole = OrgRole.ofWire(parameters["value"])?.takeIf { it == OrgRole.Admin || it == OrgRole.Member } ?: OrgRole.Admin
        ownerChange(call, caller, panel.directory.removeOwner(caller.actor, target, newRole, call.client().coarse), "ownerRemoved")
    }

    private suspend fun ownerChange(call: ApplicationCall, caller: Caller, change: AdminChange, message: String) = when (change) {
        is AdminChange.Done -> {
            // Stepping down as the last role that lets you in here: back to the app instead of a 404.
            if (callerFor(caller.session) == null) call.respondSeeOther("/") else done(call, caller, OrgArea.People, message)
        }
        AdminChange.LastOwner -> refusal(call, caller, OrgArea.People, OrgResult.NotPossible("lastOwner"))
        AdminChange.NotFound -> call.notFound()
        AdminChange.Refused -> refusal(call, caller, OrgArea.People, OrgResult.Refused("needsOrgOwner"))
        AdminChange.ReauthRequired -> refusal(call, caller, OrgArea.People, OrgResult.ReauthRequired)
    }

    /** `POST /admin/notices/moved/dismiss`: hides the "moved to the admin account" banner in this browser; 303 `/admin`. */
    suspend fun dismissMovedNotice(call: ApplicationCall) {
        call.response.header(
            HttpHeaders.SetCookie,
            "${AdminOrgPages.MOVED_NOTICE_COOKIE}=1; Path=/admin; Max-Age=31536000; HttpOnly; SameSite=Lax" + if (panel.security.secureCookies) "; Secure" else "",
        )
        call.respondSeeOther("/admin")
    }

    // ---- Agents (§3) ----

    suspend fun revokeAgent(call: ApplicationCall, caller: Caller) {
        val agentId = call.parameters["agentId"]?.takeIf(::isValidUuid) ?: return call.notFound()
        when (val result = panel.directory.revokeAgentKeys(caller.actor, agentId)) {
            is AdminChange.Done -> call.respondSeeOther("${OrgArea.Agents.path}?m=keysRevoked&n=${result.count}")
            else -> call.notFound()
        }
    }

    suspend fun revokePersonsAgents(call: ApplicationCall, caller: Caller) {
        val owner = call.parameters["userId"]?.takeIf(::isValidUuid)?.let(::UserId) ?: return call.notFound()
        when (val result = panel.directory.revokeAgentKeysOf(caller.actor, owner)) {
            is AdminChange.Done -> call.respondSeeOther("${OrgArea.Agents.path}?m=keysRevoked&n=${result.count}")
            else -> call.notFound()
        }
    }

    suspend fun createWorkspace(call: ApplicationCall, caller: Caller, parameters: Parameters) {
        val name = parameters["name"].orEmpty().trim()
        val access = OrgAccess.ofWire(parameters["access"]) ?: OrgAccess.DEFAULT
        if (name.isEmpty() || name.length > 100 || name.any { it.isISOControl() }) {
            return showOrgPage(call, caller, OrgArea.Workspaces, AdminOrgPages.newWorkspaceDialog(caller.context, name, access.wireName, "Use 1–100 characters."), status = HttpStatusCode.BadRequest)
        }
        val principalKey = "u:${caller.session.userId.value}"
        when (panel.workspaces.createForOrganization(principalKey, caller.context.organization.id, name, access)) {
            is OrganizationWorkspaceCreation.Created -> done(call, caller, OrgArea.Workspaces, "created")
            OrganizationWorkspaceCreation.TooMany -> refusal(call, caller, OrgArea.Workspaces, OrgResult.NotPossible("tooMany"))
            else -> refusal(call, caller, OrgArea.Workspaces, OrgResult.Refused("needsOrgAdmin"))
        }
    }

    private fun workspaceIdOf(call: ApplicationCall): String? = call.parameters["workspaceId"]?.takeIf(::isValidUuid)

    suspend fun setAccess(call: ApplicationCall, caller: Caller, parameters: Parameters) {
        val workspaceId = workspaceIdOf(call) ?: return call.notFound()
        val access = OrgAccess.ofWire(parameters["value"]) ?: return refusal(call, caller, OrgArea.Workspaces, OrgResult.NotPossible("invalid"))
        if (accounts.workspaces.registered(workspaceId)?.organizationId != caller.context.organization.id) return call.notFound()
        when (val result = organizations.setWorkspaceAccess(workspaceId, caller.actor, access, null, call.client().coarse)) {
            is OrgResult.Done -> done(call, caller, OrgArea.Workspaces, "access")
            else -> refusal(call, caller, OrgArea.Workspaces, result)
        }
    }

    suspend fun renameWorkspace(call: ApplicationCall, caller: Caller, parameters: Parameters) {
        val workspaceId = workspaceIdOf(call) ?: return call.notFound()
        if (accounts.workspaces.registered(workspaceId)?.organizationId != caller.context.organization.id) return call.notFound()
        val name = parameters["name"].orEmpty()
        when (val result = organizations.renameWorkspace(workspaceId, caller.actor, name)) {
            is OrgResult.Done -> done(call, caller, OrgArea.Workspaces, "renamed")
            is OrgResult.NotPossible -> showOrgPage(call, caller, OrgArea.Workspaces, AdminOrgPages.renameWorkspaceDialog(caller.context, workspaceId, name, "Use 1–100 characters."), status = HttpStatusCode.BadRequest)
            else -> refusal(call, caller, OrgArea.Workspaces, result)
        }
    }

    suspend fun trashWorkspace(call: ApplicationCall, caller: Caller, parameters: Parameters) {
        val workspaceId = workspaceIdOf(call) ?: return call.notFound()
        val workspace = accounts.workspaces.registered(workspaceId)?.takeIf { it.organizationId == caller.context.organization.id } ?: return call.notFound()
        val ok = recentAuthOrDialog(call, caller.session, parameters, "Move ${workspace.name} to the trash", "${caller.context.base}/workspaces/$workspaceId/trash", caller.context.path(OrgArea.Workspaces)) { overlay, status ->
            showOrgPage(call, caller, OrgArea.Workspaces, overlay, status = status)
        }
        if (!ok) return
        when (val result = organizations.trashWorkspace(workspaceId, caller.actor, recentAuth = true, ipCoarse = call.client().coarse)) {
            is OrgResult.Done -> done(call, caller, OrgArea.Workspaces, "trashed")
            else -> refusal(call, caller, OrgArea.Workspaces, result)
        }
    }

    suspend fun restoreWorkspace(call: ApplicationCall, caller: Caller) {
        val workspaceId = workspaceIdOf(call) ?: return call.notFound()
        when (val result = organizations.restoreWorkspace(workspaceId, caller.actor, call.client().coarse)) {
            is OrgResult.Done -> done(call, caller, OrgArea.Workspaces, "restored")
            else -> refusal(call, caller, OrgArea.Workspaces, result)
        }
    }
}
