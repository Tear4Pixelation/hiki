package io.hiki.server.admin

import io.hiki.core.access.UserId
import io.hiki.core.model.isValidUuid
import io.hiki.server.accounts.AdminAccountPaths
import io.hiki.server.accounts.AdminResult
import io.hiki.server.accounts.Actor
import io.hiki.server.accounts.AuthPages
import io.hiki.server.accounts.AuthRefusal
import io.hiki.server.accounts.AuthenticatedSession
import io.hiki.server.accounts.FieldRefusals
import io.hiki.server.accounts.GuestPages
import io.hiki.server.accounts.Html
import io.hiki.server.accounts.InvitePayload
import io.hiki.server.accounts.Refused
import io.hiki.server.accounts.ServerRole
import io.hiki.server.accounts.SessionEndReason
import io.hiki.server.accounts.SessionKind
import io.hiki.server.accounts.PasswordPolicy
import io.hiki.server.accounts.TwoFactorRequirement
import io.hiki.server.accounts.UserFilter
import io.hiki.server.accounts.html
import io.hiki.server.accounts.respondAuthPage
import io.hiki.server.accounts.respondNotFoundPage
import io.hiki.server.accounts.returnPath
import io.hiki.server.accounts.respondSeeOther
import io.hiki.server.admin.AdminAssets.adminAssetRoutes
import io.hiki.server.admin.AdminKit.icon
import io.hiki.server.admin.backups.BackupKind
import io.hiki.server.admin.backups.ImportResult
import io.hiki.server.admin.backups.RestoreResult
import io.hiki.server.crypto.constantTimeEquals
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.content.PartData
import io.ktor.http.content.forEachPart
import io.ktor.http.encodeURLParameter
import io.ktor.http.parseQueryString
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveMultipart
import io.ktor.server.request.receiveParameters
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.utils.io.discard
import kotlin.time.Duration.Companion.days

/**
 * **The admin panel** `/admin` (accounts.md A31 and item 19; ui-admin.md, approved 2026-11-16; ui-admin-merged.md, one
 * admin area, approved 2026-11-19), server-rendered on the same stack as the sign-in pages: HTML forms that work on their
 * own, plus one first-party script by hash.
 *
 * - **Access:** two kinds of viewer, never both ([AdminDirectory.viewerOf]): the **admin account** gets the server's
 *   sections ([Area], this handler), the organization's **Owners and Admins** theirs ([OrgArea], [AdminOrgHandler]) at
 *   the same `/admin/…` paths. Everyone else gets 404 (signed in) or the sign-in page (GET without a session); a POST
 *   of the other viewer's, or without a session, is 404 before its body is read.
 * - **CSRF:** every form carries the session's synchronizer token (`csrf`), checked before anything else (403); the
 *   `Origin` rule ([io.hiki.server.HostOriginGuard]) runs before that. GET never changes anything.
 * - **Re-authentication** (A31 (55), ui-admin.md "Re-authentication"): dangerous actions need a password entry in the
 *   last 10 minutes. A dialog of one asks first ("Confirm it's you", posting to `/admin/reauth` and back); a form posted
 *   without it gets the same dialog (403) carrying the form's fields, and continues when the password is right.
 * - **Audit:** every change writes an audit event (A34) through `AccountAdmin`, `Backups` or here.
 *
 * | Route | What |
 * |---|---|
 * | `GET /admin`, `GET /admin/{area}` `?dialog=…&m=…` | the areas of [Area] (`/admin` lists first on a phone); dialogs and snackbars as page states |
 * | `GET /admin/users/{id}` | user detail |
 * | `POST /admin/settings` `key`, `value` | sign-up, approval, admins may invite, Require 2FA, backup schedule and retention, server key in backups |
 * | `POST /admin/users` | create an account (setup link shown once) |
 * | `POST /admin/users/{id}/name\|disable\|enable\|delete\|reset-link\|reset-2fa\|sessions/revoke` | the account actions (M9.7: no server role for people's accounts) |
 * | `POST /admin/sessions/{id}/revoke` | revoke one session |
 * | `POST /admin/invites`, `POST /admin/invites/{id}/revoke` | create (link shown once), revoke |
 * | `POST /admin/signups/{id}/approve\|reject` | pending sign-ups |
 * | `POST /admin/backups`, `POST /admin/workspaces/{id}/backup` | back up now (all, one workspace) |
 * | `POST /admin/backups/{id}/download\|restore\|delete`, `POST /admin/backups/upload` | A33 |
 * | `POST /admin/owners` `user`, `POST /admin/owners/{userId}/remove` `value` | Owners (both viewers; Confirm it's you to make one) |
 * | `POST /admin/users/{id}/agent-keys/revoke`, `POST /admin/agent-keys/revoke-all` | one person's agent keys, every key (re-auth) |
 * | `POST /admin/reauth` `next` | "Confirm it's you" before a dialog |
 * | `POST /admin/addresses` `host`, `POST /admin/addresses/{id}/check\|remove` | Publishing › Addresses (docs/publish.md §11.3) |
 * | `GET /admin/assets/{file}` | the panel's stylesheet and script ([AdminAssets]) |
 */
internal fun Route.adminRoutes(panel: AdminPanel) {
    adminAssetRoutes()
    val organizations = AdminOrgHandler(panel)
    val handler = AdminHandler(panel)
    // M9.7: one admin area. The Owners' and Admins' pages and forms, and the redirects from the old /admin/o/{orgId}/….
    adminOrganizationRoutes(organizations)

    // The paths both viewers have: the viewer decides the page (ui-admin-merged.md "Common rules").
    get("/admin") {
        val viewer = handler.viewerForGet(call) ?: return@get
        if (viewer is AdminViewer.OrganizationAdmin) organizations.page(call, viewer, null) else handler.page(call, viewer.session, "/admin")
    }
    get("/admin/{area}") {
        val viewer = handler.viewerForGet(call) ?: return@get
        val slug = call.parameters["area"].orEmpty()
        if (viewer is AdminViewer.OrganizationAdmin) organizations.page(call, viewer, slug) else handler.page(call, viewer.session, "/admin/$slug")
    }
    post("/admin/settings") {
        if (handler.viewerOf(call) is AdminViewer.OrganizationAdmin) {
            organizations.form(call) { caller, parameters -> settings(call, caller, parameters) }
        } else {
            handler.form(call) { session, parameters -> settings(call, session, parameters) }
        }
    }
    post("/admin/reauth") {
        if (handler.viewerOf(call) is AdminViewer.OrganizationAdmin) {
            organizations.form(call) { caller, parameters -> reauth(call, caller, parameters) }
        } else {
            handler.form(call) { session, parameters -> reauth(call, session, parameters) }
        }
    }
    // Owners (ui-admin-merged.md §1 Owners, §2 People): the admin account and the organization's Owners.
    post("/admin/owners") {
        if (handler.viewerOf(call) is AdminViewer.OrganizationAdmin) {
            organizations.form(call) { caller, parameters -> makeOwner(call, caller, parameters) }
        } else {
            handler.form(call) { session, parameters -> makeOwner(call, session, parameters) }
        }
    }
    post("/admin/owners/{userId}/remove") {
        if (handler.viewerOf(call) is AdminViewer.OrganizationAdmin) {
            organizations.form(call) { caller, parameters -> removeOwner(call, caller, parameters) }
        } else {
            handler.form(call) { session, parameters -> removeOwner(call, session, parameters) }
        }
    }

    get("/admin/users/{id}") { handler.page(call, "/admin/users/" + call.parameters["id"].orEmpty()) }
    post("/admin/users") { handler.form(call) { session, parameters -> createAccount(call, session, parameters) } }
    post("/admin/users/{id}/name") { handler.form(call) { session, parameters -> rename(call, session, parameters) } }
    post("/admin/users/{id}/disable") { handler.form(call) { session, parameters -> setDisabled(call, session, parameters, disabled = true) } }
    post("/admin/users/{id}/enable") { handler.form(call) { session, parameters -> setDisabled(call, session, parameters, disabled = false) } }
    post("/admin/users/{id}/delete") { handler.form(call) { session, parameters -> deleteUser(call, session, parameters) } }
    post("/admin/users/{id}/reset-link") { handler.form(call) { session, parameters -> resetLink(call, session, parameters) } }
    post("/admin/users/{id}/reset-2fa") { handler.form(call) { session, parameters -> resetTwoFactor(call, session, parameters) } }
    post("/admin/users/{id}/sessions/revoke") { handler.form(call) { session, parameters -> signOutEverywhere(call, session, parameters) } }
    post("/admin/users/{id}/agent-keys/revoke") { handler.form(call) { session, _ -> revokeAgentKeysOf(call, session) } }
    post("/admin/sessions/{id}/revoke") { handler.form(call) { session, parameters -> revokeSession(call, session, parameters) } }
    post("/admin/invites") { handler.form(call) { session, parameters -> createInvite(call, session, parameters) } }
    // guest-accounts.md §7 (the admin account): a guest account's remove-after date, deleting expired guests.
    post("/admin/users/{id}/remove-after") { handler.form(call) { session, parameters -> setRemoveAfter(call, session, parameters) } }
    post("/admin/guests/delete-expired") { handler.form(call) { session, parameters -> deleteExpiredGuests(call, session, parameters) } }
    post("/admin/invites/{id}/revoke") { handler.form(call) { session, parameters -> revokeInvite(call, session, parameters) } }
    post("/admin/signups/{id}/approve") { handler.form(call) { session, parameters -> decideSignup(call, session, parameters, approve = true) } }
    post("/admin/signups/{id}/reject") { handler.form(call) { session, parameters -> decideSignup(call, session, parameters, approve = false) } }
    post("/admin/backups") { handler.form(call) { session, parameters -> backUpNow(call, session, parameters, null) } }
    post("/admin/workspaces/{workspaceId}/backup") { handler.form(call) { session, parameters -> backUpNow(call, session, parameters, call.parameters["workspaceId"]) } }
    post("/admin/workspaces/{workspaceId}/quota") { handler.form(call) { session, parameters -> setWorkspaceQuota(call, session, parameters) } }
    post("/admin/backups/{id}/download") { handler.form(call) { session, parameters -> download(call, session, parameters) } }
    post("/admin/backups/{id}/restore") { handler.form(call) { session, parameters -> restore(call, session, parameters) } }
    post("/admin/backups/{id}/delete") { handler.form(call) { session, parameters -> deleteBackup(call, session, parameters) } }
    post("/admin/backups/upload") { handler.upload(call) }
    // §1 Security: every agent key on the server stops at once (Confirm it's you).
    post("/admin/agent-keys/revoke-all") { handler.form(call) { session, parameters -> revokeAllAgentKeys(call, session, parameters) } }
    // docs/publish.md §11.3: Publishing › Addresses (add, check again, remove; the sites there go offline).
    post(AdminAddresses.PATH) { handler.form(call) { session, parameters -> addAddress(call, session, parameters) } }
    post("${AdminAddresses.PATH}/{id}/check") { handler.form(call) { session, _ -> checkAddress(call, session) } }
    post("${AdminAddresses.PATH}/{id}/remove") { handler.form(call) { session, _ -> removeAddress(call, session) } }
    // docs/scheduler.md §4.3: a system job runs now.
    post(AdminJobs.RUN_NOW_PATH) { handler.form(call) { _, parameters -> runJobNow(call, parameters) } }
}

/** The routes' work: loading, rendering, the checks, the actions. */
internal class AdminHandler(private val panel: AdminPanel) {

    private val accounts = panel.accounts
    private val security = panel.security
    private val backups = panel.backups
    private val clock get() = accounts.clock

    private fun ApplicationCall.client() = security.clientAddress(this)

    private fun actorOf(session: AuthenticatedSession) = Actor.Person(session.userId, session.sessionId)

    private suspend fun authContext(): AuthPages.Context {
        val setting = accounts.admin.serverNameSetting()
        return AuthPages.Context(setting ?: accounts.config.serverName, named = setting != null, host = panel.host, iconUrl = accounts.serverIcon?.current()?.url)
    }

    private suspend fun ApplicationCall.notFound() = respondNotFoundPage(authContext(), security, returnPath?.let { "/admin" })

    // ---- Access ----

    /** The viewer of [call]'s browser session (ui-admin-merged.md: the account decides the sections), or null. */
    suspend fun viewerOf(call: ApplicationCall): AdminViewer? = security.browserSession(call)?.let { panel.directory.viewerOf(it) }

    /** A GET's viewer; else the sign-in page (no session) or 404 (neither the admin account nor an Owner or Admin). */
    suspend fun viewerForGet(call: ApplicationCall): AdminViewer? {
        val session = security.browserSession(call)
        if (session == null) {
            // ui-admin-merged.md §6: the admin area's own sign-in card ("Server administration").
            call.respondSeeOther(AdminAccountPaths.LOGIN + "?next=" + call.request.local.uri.encodeURLParameter())
            return null
        }
        return panel.directory.viewerOf(session) ?: run {
            call.notFound()
            null
        }
    }

    /** A GET of the admin account's pages: its session; else the sign-in page (no session) or 404 (anyone else). */
    private suspend fun ApplicationCall.adminForGet(): AuthenticatedSession? {
        val viewer = viewerForGet(this) ?: return null
        if (viewer !is AdminViewer.AdminAccount) {
            notFound()
            return null
        }
        return viewer.session
    }

    /** A POST of the admin account: 404 without its session (before the body is read). */
    private suspend fun ApplicationCall.adminForPost(): AuthenticatedSession? {
        val viewer = viewerOf(this) as? AdminViewer.AdminAccount
        if (viewer == null) {
            notFound()
            return null
        }
        return viewer.session
    }

    /** True if [presented] is [session]'s CSRF token; else the 403 "form expired" page. */
    private suspend fun ApplicationCall.checkCsrf(session: AuthenticatedSession, presented: String?): Boolean {
        if (constantTimeEquals(presented.orEmpty().encodeToByteArray(), session.session.csrfToken.encodeToByteArray())) return true
        respondAuthPage(AuthPages.formExpired(authContext()), HttpStatusCode.Forbidden)
        return false
    }

    /** A urlencoded form: admin, then CSRF, then [action]. Any other body is read as no fields (so the CSRF check answers it). */
    suspend fun form(call: ApplicationCall, action: suspend AdminHandler.(AuthenticatedSession, Parameters) -> Unit) {
        val session = call.adminForPost() ?: return
        val parameters = if (call.request.contentType().match(ContentType.Application.FormUrlEncoded)) call.receiveParameters() else Parameters.Empty
        if (!call.checkCsrf(session, parameters["csrf"])) return
        action(session, parameters)
    }

    // ---- Pages ----

    /** `GET` [path] (with its query): the page, its dialog and snackbar. */
    suspend fun page(call: ApplicationCall, path: String) {
        val session = call.adminForGet() ?: return
        page(call, session, path)
    }

    /** `GET` [path] for the admin account's [session] (the caller checked the viewer). */
    suspend fun page(call: ApplicationCall, session: AuthenticatedSession, path: String) {
        val query = call.request.queryParameters
        val document = document(session, path, query) ?: return call.notFound()
        val dialog = query["dialog"]?.let { dialogFor(session, path, query, it) }
        call.respondAdminPage(panel.frame(session), AdminDocument(document.title, document.area, document.content, dialog, snackbarFor(session, query), document.showPane, document.refreshMillis))
    }

    /** The page at [path] without overlays, or null for a path that isn't one. */
    private suspend fun document(session: AuthenticatedSession, path: String, query: Parameters): AdminDocument? {
        val context = AdminPages.Context(session.session.csrfToken, clock.now(), panel.host, session.userId.value)
        if (path == "/admin") return overviewDocument(context, showPane = false)
        if (path.startsWith("/admin/users/")) {
            val userId = path.removePrefix("/admin/users/")
            if (!isValidUuid(userId)) return null
            val detail = accounts.admin.userDetail(UserId(userId)) ?: return null
            val directory = panel.directory
            val agents = directory.agents().filter { it.ownerUserId == detail.summary.user.id }
            val account = AdminPages.AccountFacts(
                role = directory.organizationRoles()[detail.summary.user.id], onlyOwner = directory.isOnlyOwner(detail.summary.user.id),
                organizationName = accounts.admin.serverName(), agents = agents.size, agentKeys = agents.sumOf { it.keys.size },
                agentKeysLastUsed = agents.mapNotNull { it.lastUsedAt }.maxOrNull(),
                guest = GuestPages.guestFacts(accounts, detail.summary.user.id),
            )
            return AdminDocument(detail.summary.user.displayName, Area.Users, AdminPages.userDetail(context, detail, account))
        }
        val area = Area.bySlug(path.removePrefix("/admin/")) ?: return null
        return when (area) {
            Area.Overview -> overviewDocument(context, showPane = true)
            Area.Users -> {
                val filter = AdminPages.USER_FILTERS.firstOrNull { it.slug == query["filter"] } ?: AdminPages.USER_FILTERS.first()
                val search = query["q"].orEmpty().take(64)
                val roles = panel.directory.organizationRoles()
                val all = accounts.admin.listUsers(filter.filter ?: UserFilter.All, search)
                val guests = GuestPages.guestIds(accounts, all.map { it.user.id })
                val listed = all
                    .filter { filter.filter != null || filter.guests || roles[it.user.id] == io.hiki.core.access.OrgRole.Owner }
                    .filter { !filter.guests || it.user.id in guests }
                val facts = listed.filter { it.user.id in guests }.mapNotNull { summary -> GuestPages.guestFacts(accounts, summary.user.id)?.let { summary.user.id to it } }.toMap()
                AdminDocument("Accounts", area, AdminPages.users(context, listed, filter, search, roles, accounts.admin.serverName(), facts))
            }
            Area.Owners -> AdminDocument("Owners", area, AdminPages.owners(context, panel.directory.owners(), accounts.admin.serverName()))
            Area.Invites -> AdminDocument("Sign-up & invites", area, AdminPages.invites(context, accounts.admin.identitySettings(), accounts.admin.pendingSignups(), accounts.admin.listInvites(), accounts.admin.serverName()))
            Area.Sessions -> {
                val kind = SessionKind.entries.firstOrNull { it.name.equals(query["kind"], ignoreCase = true) }
                val all = accounts.admin.listSessions()
                val names = accounts.admin.listUsers(UserFilter.All).associate { it.user.id.value to it.user.displayName }
                val shown = all.filter { kind == null || it.kind == kind }.map { it.copy(current = it.sessionId == session.sessionId) }
                AdminDocument("Sessions", area, AdminPages.sessions(context, shown, kind, all.size, names))
            }
            Area.Backups -> AdminDocument(
                "Backups", area, AdminPages.backups(context, backups.schedule(), backups.list(), backups.current, backups.lastFailure),
                refreshMillis = if (backups.current != null) 2_000 else null,
            )
            Area.Storage -> AdminDocument(
                "Storage", area,
                AdminPages.storage(context, panel.workspaceRows(), panel.accountsBytes(), backups.totalBytes(), diskSpaceOf(panel.dataDirectory), panel.quotas.defaultQuota(), limitsOn = panel.quotas.limitsOn(), textStorage = panel.textStorageRows()),
            )
            Area.Security -> {
                val agents = panel.directory.agents()
                val keys = AdminPages.AgentKeyTotals(agents.sumOf { it.keys.size }, agents.size, agents.map { it.ownerUserId }.distinct().size, agents.mapNotNull { it.lastUsedAt }.maxOrNull())
                AdminDocument("Sign-in & 2FA", area, AdminPages.security(context, accounts.admin.identitySettings().let { it.requireTwoFactor to it.passwordMinLength }, keys, panel.host))
            }
            Area.Audit -> {
                val category = query["category"]?.takeIf { name -> AdminPages.AUDIT_CATEGORIES.any { it.first == name } }
                val before = query["before"]?.toLongOrNull()
                val (events, older) = auditEvents(category, before)
                AdminDocument("Audit log", area, AdminPages.audit(context, events, userNames(events.map { it.second }), category, older))
            }
            Area.Logs -> AdminDocument("Server logs", area, AdminPages.logs(panel.serverLog.snapshot()))
            Area.Addresses -> {
                val addresses = panel.addresses ?: return null
                AdminDocument("Addresses", area, AdminAddresses.page(context, addresses.adminViews(), organizationName()))
            }
            Area.Jobs -> AdminDocument("Scheduled jobs", area, jobsPage(context))
            Area.About -> {
                val setting = accounts.admin.serverNameSetting()
                AdminDocument(
                    "About this server", area,
                    AdminPages.about(
                        context, panel, setting ?: accounts.config.serverName, setting != null, accounts.serverIcon?.current()?.url,
                        AdminTimes.duration(clock.now() - panel.startedAt), panel.startedAt, accounts.config.publicOrigin,
                        panel.directory.organization()?.name ?: (setting ?: accounts.config.serverName),
                        liveSwitch = panel.sockets?.liveSwitch,
                    ),
                )
            }
        }
    }

    private suspend fun overviewDocument(context: AdminPages.Context, showPane: Boolean): AdminDocument {
        val workspaceIds = accounts.workspaces.allRegistered().map { it.id }
        val last = backups.list().firstOrNull { it.kind != BackupKind.Uploaded }
        val data = AdminPages.OverviewData(
            uptime = AdminTimes.duration(clock.now() - panel.startedAt),
            warnings = panel.warnings(),
            memory = ProcessInfo.memory(),
            disk = diskSpaceOf(panel.dataDirectory),
            sockets = panel.sockets?.openSocketCount(),
            sync = panel.syncTotals(),
            lastBackup = last,
            lastBackupFailed = backups.lastFailure != null,
            nextBackup = backups.nextRun(),
            workspaceCount = workspaceIds.size,
            databaseBytes = workspaceIds.sumOf { panel.fileBytes(it) } + panel.accountsBytes(),
            users = panel.userCounts(),
            links = panel.activeLinkCounts(),
            sessions = accounts.admin.listSessions().size,
            viewedByAdminAccount = panel.directory.hasAdminAccount(),
            guestsDue = GuestPages.dueForRemoval(accounts),
        )
        return AdminDocument("Overview", Area.Overview, AdminPages.overview(context, data), showPane = showPane)
    }

    /**
     * Up to 100 server events (ui-admin-merged.md §1: the organization's and its workspaces' events are the Owners') of
     * [category] older than [before] (an id), newest first, and the id to page on from (or null).
     */
    private suspend fun auditEvents(category: String?, before: Long?): Pair<List<Pair<Long, io.hiki.server.accounts.AuditEvent>>, Long?> {
        val prefixes = category?.let { name -> AdminPages.AUDIT_CATEGORIES.first { it.first == name }.second }
        val condition = prefixes?.joinToString(" OR ", "(", ")") { "action LIKE ?" } ?: "1"
        val arguments = ArrayList<Any?>()
        arguments += before
        arguments += before
        prefixes?.forEach { arguments += "${it.replace("%", "").replace("_", "\\_")}%" }
        val rows = accounts.database.transaction {
            query(
                """SELECT id, at, actor_kind, actor_user_id, action, target_kind, target_id, ip_coarse, detail_json FROM audit_events
                   WHERE (? IS NULL OR id < ?) AND org_id IS NULL AND workspace_id IS NULL AND $condition ORDER BY id DESC LIMIT 101""".replace("LIKE ?", "LIKE ? ESCAPE '\\'"),
                *arguments.toTypedArray(),
            ) { row ->
                row.long(0) to io.hiki.server.accounts.AuditEvent(
                    kotlin.time.Instant.fromEpochMilliseconds(row.long(1)), row.text(2), if (row.isNull(3)) null else row.text(3), row.text(4),
                    if (row.isNull(5)) null else row.text(5), if (row.isNull(6)) null else row.text(6), if (row.isNull(7)) null else row.text(7), row.text(8),
                )
            }
        }
        val page = rows.take(100)
        return page to if (rows.size > 100) page.last().first else null
    }

    private suspend fun userNames(events: List<io.hiki.server.accounts.AuditEvent>): Map<String, String> {
        val ids = events.flatMap { listOfNotNull(it.actorUserId, it.targetId?.takeIf { _ -> it.targetKind == "user" }) }.distinct().filter(::isValidUuid)
        if (ids.isEmpty()) return emptyMap()
        return accounts.database.transaction {
            ids.mapNotNull { id -> queryOne("SELECT display_name FROM users WHERE id = ?", id) { id to it.text(0) } }.toMap()
        }
    }

    // ---- Dialogs ----

    private fun dialogNeedsRecentAuth(path: String, dialog: String): Boolean = when {
        path.startsWith("/admin/users/") -> dialog in setOf("reset-2fa", "reset-link", "delete")
        path == Area.Backups.path -> dialog in setOf("download", "upload", "restore")
        else -> false
    }

    /** The overlay of `?dialog=[name]` on [path], or null for an unknown one (the page alone). */
    private suspend fun dialogFor(session: AuthenticatedSession, path: String, query: Parameters, name: String): Html? {
        val token = session.session.csrfToken
        val close = path + (query["filter"]?.let { "?filter=$it" } ?: "")
        if (dialogNeedsRecentAuth(path, name) && !accounts.sessions.hasRecentAuth(session)) {
            val next = path + "?" + query.entries().filter { it.key != "m" }.joinToString("&") { (key, values) -> "$key=${values.first().encodeURLParameter()}" }
            return reauthDialog(session, whatOf(path, name, query), "/admin/reauth", listOf("next" to next), close, null)
        }
        if (path.startsWith("/admin/users/")) {
            val user = accounts.user(UserId(path.removePrefix("/admin/users/"))) ?: return null
            val base = path
            return when (name) {
                "rename" -> AdminDialogs.rename(token, user, base, null, null)
                "reset-2fa" -> AdminDialogs.confirm(token, "Reset 2FA for ${user.displayName}?", "Removes their authenticator and recovery codes and signs them out everywhere. They can set up 2FA again after signing in.", "$base/reset-2fa", "Reset", base)
                "reset-link" -> AdminDialogs.confirm(token, "Create a reset link for ${user.displayName}?", "Valid for 24 hours, single use. Earlier unused reset links stop working. Using it signs them out everywhere; 2FA stays.", "$base/reset-link", "Create link", base, iconName = "key")
                "disable" -> {
                    val sessions = accounts.sessions.listFor(user.id, null).size
                    AdminDialogs.confirm(token, "Disable ${user.displayName}?", "Signs ${user.displayName} out on $sessions device${if (sessions == 1) "" else "s"} and blocks sign-in. Workspaces, pages and grants stay; you can enable the account again any time.", "$base/disable", "Disable", base)
                }
                "delete" -> AdminDialogs.deleteAccount(token, user, null, base, "$base/delete")
                "remove-after" -> GuestPages.guestFacts(accounts, user.id)?.let { facts ->
                    AdminDialogs.removeAfter(token, user, base, facts.removeAfter?.let(AdminGuests::isoDay), null)
                }
                "sign-out" -> signOutDialog(token, user.id, base)
                "revoke-agent-keys" -> {
                    val agents = panel.directory.agents().filter { it.ownerUserId == user.id }
                    AdminOwnerPages.revokePersonDialog(token, user.displayName, agents, "$base/agent-keys/revoke", base)
                }
                else -> null
            }
        }
        if (path == "/admin" && name == "delete-expired") {
            // ★Q6 A: the guest accounts disabled on their removal date; the backend's handler asks Confirm it's you.
            val expired = GuestPages.dueForRemoval(accounts).filter { it.disabled }
            if (expired.isEmpty()) return null
            val names = expired.joinToString(", ") { it.user.displayName }
            return AdminDialogs.confirm(
                token, if (expired.size == 1) "Delete ${expired.single().user.displayName}’s account?" else "Delete ${expired.size} expired guest accounts?",
                "$names. Their removal date passed and they were disabled. What they wrote stays, under their names marked deleted. This can’t be undone.",
                "/admin/guests/delete-expired", "Delete", "/admin", danger = true, iconName = "delete",
            )
        }
        return when (path) {
            Area.Users.path -> when (name) {
                "create" -> AdminDialogs.createAccount(token, close, null, null, emptyMap(), accounts.admin.serverName())
                "invite" -> inviteDialog(token, close, null, null, null, emptyMap())
                else -> null
            }
            Area.Invites.path -> if (name == "invite") inviteDialog(token, path, null, null, null, emptyMap()) else null
            Area.Sessions.path -> if (name == "sign-out") query["user"]?.takeIf(::isValidUuid)?.let { signOutDialog(token, UserId(it), path) } else null
            Area.Backups.path -> backupDialog(token, name, query, null)
            Area.Owners.path -> when (name) {
                "make-owner" -> makeOwnerDialog(token, query["user"], Area.Owners.path)
                "remove-owner" -> {
                    val user = query["user"]?.takeIf(::isValidUuid)?.let { accounts.user(UserId(it)) } ?: return null
                    val owners = panel.directory.owners()
                    if (owners.none { it.id == user.id }) return null
                    AdminOwnerPages.removeOwnerDialog(token, user, owners, self = false, "/admin/owners/${user.id.value}/remove", Area.Owners.path)
                }
                else -> null
            }
            Area.Addresses.path -> addressDialog(token, name, query)
            Area.Security.path -> if (name == "revoke-all-agents") {
                val agents = panel.directory.agents()
                AdminOwnerPages.revokeAllDialog(token, agents, "/admin/agent-keys/revoke-all", Area.Security.path)
            } else {
                null
            }
            else -> null
        }
    }

    // ---- Publishing › Addresses (docs/publish.md §11.3) ----

    private suspend fun organizationName(): String = panel.directory.organization()?.name ?: accounts.admin.serverName()

    /** `?dialog=add`, `?dialog=result&id=`, `?dialog=remove&id=` on Addresses. */
    private suspend fun addressDialog(token: String, name: String, query: Parameters): Html? {
        val addresses = panel.addresses ?: return null
        if (name == "add") return AdminAddresses.addDialog(token, null, null)
        if (name == "switch") return AdminAddresses.switchDialog(token, organizationName())
        val address = query["id"]?.let { addresses.find(it) } ?: return null
        return when (name) {
            "result" -> AdminAddresses.resultDialog(token, address, addresses.records(address.host), organizationName(), addresses.lookup(address.host))
            "remove" -> AdminAddresses.removeDialog(token, address, addresses.siteUrlsOn(address.id))
            else -> null
        }
    }

    suspend fun addAddress(call: ApplicationCall, session: AuthenticatedSession, parameters: Parameters) {
        val addresses = panel.addresses ?: return call.notFound()
        val typed = parameters["host"].orEmpty().take(300)
        when (val outcome = addresses.add(typed, actorOf(session))) {
            is io.hiki.server.publish.AddressService.AddOutcome.Added ->
                call.respondSeeOther("${AdminAddresses.PATH}?dialog=result&id=${outcome.address.id}")
            is io.hiki.server.publish.AddressService.AddOutcome.Refused ->
                call.respondPage(session, AdminAddresses.PATH, AdminAddresses.addDialog(session.session.csrfToken, typed, outcome.message), status = HttpStatusCode.UnprocessableEntity)
        }
    }

    suspend fun checkAddress(call: ApplicationCall, session: AuthenticatedSession) {
        val addresses = panel.addresses ?: return call.notFound()
        val address = addresses.check(call.parameters["id"].orEmpty(), actorOf(session)) ?: return call.notFound()
        call.respondSeeOther("${AdminAddresses.PATH}?dialog=result&id=${address.id}")
    }

    suspend fun removeAddress(call: ApplicationCall, session: AuthenticatedSession) {
        val addresses = panel.addresses ?: return call.notFound()
        val offline = addresses.remove(call.parameters["id"].orEmpty(), actorOf(session)) ?: return call.notFound()
        call.respondSeeOther("${AdminAddresses.PATH}?m=addressRemoved&n=${offline.size}")
    }

    /**
     * Make someone an Owner (ui-admin-merged.md §1): the picker of active accounts that aren't Owners, then, with
     * `user`, the confirmation that posts (Confirm it's you follows on the post).
     */
    private suspend fun makeOwnerDialog(token: String, userParameter: String?, close: String): Html? {
        val owners = panel.directory.owners().map { it.id }.toSet()
        val organizationName = accounts.admin.serverName()
        val picked = userParameter?.takeIf(::isValidUuid)?.let { accounts.user(UserId(it)) }
        if (picked != null) {
            if (picked.id in owners || picked.status != io.hiki.server.accounts.UserStatus.Active) return null
            val role = panel.directory.organizationRoles()[picked.id]
            return AdminOwnerPages.makeOwnerConfirm(token, picked, role, organizationName, forAdminAccount = true, "/admin/owners", close)
        }
        val roles = panel.directory.organizationRoles()
        val candidates = accounts.admin.listUsers(UserFilter.All)
            .map { it.user }.filter { it.id !in owners && it.status == io.hiki.server.accounts.UserStatus.Active && it.serverRole != ServerRole.Admin }
            .map { AdminOwnerPages.Candidate(it, roles[it.id], "signed in ${AdminTimes.ago(it.lastLoginAt, clock.now())}") }
        return AdminOwnerPages.ownerPicker(candidates, organizationName, forAdminAccount = true, close)
    }

    private suspend fun signOutDialog(token: String, userId: UserId, back: String): Html? {
        val user = accounts.user(userId) ?: return null
        val count = accounts.sessions.listFor(userId, null).size
        return AdminDialogs.confirm(
            token, "Sign ${user.displayName} out everywhere?",
            "Revokes $count session${if (count == 1) "" else "s"} and closes their connections. Changes not yet synced stay on the devices and are sent after signing in again.",
            "/admin/users/${userId.value}/sessions/revoke", "Sign out", back, fields = mapOf("back" to back),
        )
    }

    private suspend fun inviteDialog(token: String, close: String, username: String?, workspaceId: String?, days: String?, errors: Map<String, String>, kind: AdminDialogs.InviteKind = AdminDialogs.InviteKind()): Html =
        AdminDialogs.invite(token, close, accounts.workspaces.allRegistered(), username, workspaceId, days, errors, kind)

    private suspend fun backupDialog(token: String, name: String, query: Parameters, error: String?): Html? {
        val close = Area.Backups.path
        return when (name) {
            "upload" -> AdminDialogs.upload(token, close, error, backups.uploadLimit)
            "retention" -> backups.schedule().let { AdminDialogs.retention(token, close, it.keepDaily, it.keepWeekly) }
            "restore" -> {
                val backup = query["backup"]?.let { backups.find(it) } ?: return null
                AdminDialogs.restore(token, close, backup, AdminTimes.moment(backup.createdAt, clock.now()), accounts.workspaces.allRegistered().map { it.id }.toSet(), error)
            }
            "download" -> {
                val backup = query["backup"]?.let { backups.find(it) } ?: return null
                AdminDialogs.confirm(
                    token, "Download the backup from ${AdminTimes.moment(backup.createdAt, clock.now())}?",
                    "A .tar of ${formatBytes(backups.archiveSize(backup))}. It contains everything, including password hashes${if (backup.hasServerKey) " and the server key" else ""}: keep it as safe as the server.",
                    "/admin/backups/${backup.id}/download", "Download", close, iconName = "download", closeOnSubmit = true,
                )
            }
            "delete-backup" -> {
                val backup = query["backup"]?.let { backups.find(it) } ?: return null
                AdminDialogs.confirm(token, "Delete the backup from ${AdminTimes.moment(backup.createdAt, clock.now())}?", "This can’t be undone. Other backups stay.", "/admin/backups/${backup.id}/delete", "Delete", close, danger = true, iconName = "warning")
            }
            else -> null
        }
    }

    private fun whatOf(path: String, dialog: String, query: Parameters): String = when (dialog) {
        "reset-2fa" -> "Reset 2FA"
        "reset-link" -> "Create a reset link"
        "delete" -> "Delete an account"
        "download" -> "Download a backup"
        "upload", "restore" -> "Restore a backup"
        "image" -> "Change the server image"
        else -> "This"
    }

    private suspend fun reauthDialog(session: AuthenticatedSession, what: String, action: String, fields: List<Pair<String, String>>, close: String, refused: Refused?): Html {
        val needsCode = accounts.signIn.reauthAsksForCode(session.userId)
        val passwordError = if (refused?.refusal == AuthRefusal.WrongPassword) AuthPages.fieldMessage(AuthRefusal.WrongPassword) else null
        val codeError = if (refused?.refusal == AuthRefusal.WrongCode) "That code didn’t work. Type the newest one" else null
        val banner = refused?.takeIf { passwordError == null && codeError == null }?.message
        return AdminDialogs.reauth(session.session.csrfToken, what, action, fields, needsCode, close, passwordError, codeError, banner)
    }

    // ---- Snackbars ----

    private suspend fun snackbarFor(session: AuthenticatedSession, query: Parameters): Html? {
        val code = query["m"] ?: return null
        val userName = query["u"]?.takeIf(::isValidUuid)?.let { accounts.user(UserId(it))?.displayName }
        val count = query["n"]?.toIntOrNull()
        val text = when (code) {
            "saved" -> "Saved"
            "created" -> "Account created"
            "renamed" -> "Display name changed"
            "disabled" -> "${userName ?: "The account"} disabled"
            "enabled" -> "${userName ?: "They"} can sign in again"
            "deleted" -> "Account deleted"
            "removeAfterSet" -> "Removal date saved"
            "twoFactorReset" -> "2FA reset. ${userName ?: "They"} can set it up again after signing in."
            "signedOut" -> "${count ?: 0} session${if (count == 1) "" else "s"} revoked"
            "sessionRevoked" -> "Session revoked. Its connections were closed."
            "inviteRevoked" -> "Invite revoked"
            "approved" -> "${userName ?: "The account"} approved"
            "rejected" -> "Sign-up rejected"
            "jobQueued" -> "Running now"
            "backupStarted" -> "Backup started"
            "backupBusy" -> "A backup or restore is already running"
            "backupDeleted" -> "Backup deleted"
            "uploaded" -> "File checked. Choose what to restore."
            "restored" -> "Restored. A safety backup was kept."
            "restoredRestart" -> "Restored. Restart the server to use the restored server key."
            "ownerAdded" -> "${userName ?: "They"} ${if (userName == null) "are" else "is"} now an Owner. Tell them yourself: Hiki sends no email."
            "ownerRemoved" -> "${userName ?: "They"} ${if (userName == null) "are" else "is"} no longer an Owner"
            "keysRevoked" -> "${count ?: 0} agent key${if (count == 1) "" else "s"} revoked. The agents keep their access."
            "addressRemoved" -> if ((count ?: 0) == 0) "Address removed" else "Address removed. ${count} site${if (count == 1) "" else "s"} went offline."
            else -> return null
        }
        val undo = undoFor(session, code, query)
        return html {
            element("div", "class" to "snack", "role" to "status", "data-snack" to true) {
                element("span") { text(text) }
                if (undo != null) append(undo)
            }
        }
    }

    /** Undo where it is reversible (ui-admin.md "Snackbar"): settings and role changes post their previous value. */
    private fun undoFor(session: AuthenticatedSession, code: String, query: Parameters): Html? {
        val token = session.session.csrfToken
        return when (code) {
            "saved" -> {
                val key = query["undoKey"]?.takeIf { it in UNDOABLE_SETTINGS } ?: return null
                val value = query["undoValue"]?.takeIf { it.length <= 16 && it.all(Char::isLetterOrDigit) } ?: return null
                AdminKit.actionButton("/admin/settings", token, "Undo", "text", mapOf("key" to key, "value" to value, "back" to (query["back"]?.takeIf(::isAdminPath) ?: "/admin")))
            }
            else -> null
        }
    }

    // ---- Re-authentication ----

    /**
     * True if [session] entered its password in the last 10 minutes, or does so now (`reauthPassword`, `reauthCode` in
     * [parameters]). Else answers with [page] and the "Confirm it's you" dialog, which posts [parameters] back to [action].
     */
    private suspend fun ApplicationCall.recentAuthOrDialog(session: AuthenticatedSession, parameters: Parameters, what: String, action: String, page: String): Boolean {
        if (accounts.sessions.hasRecentAuth(session)) return true
        val password = parameters["reauthPassword"]
        var refused: Refused? = null
        if (password != null) {
            refused = accounts.signIn.reauthenticate(session, password, parameters["reauthCode"]?.takeIf { it.isNotBlank() }, client())
            if (refused == null) return true
        }
        val fields = parameters.entries().filter { it.key !in setOf("csrf", "reauthPassword", "reauthCode") }.flatMap { (key, values) -> values.map { key to it } }
        val status = when (refused?.refusal) {
            null -> HttpStatusCode.Forbidden
            AuthRefusal.RateLimited -> HttpStatusCode.TooManyRequests
            AuthRefusal.Busy -> HttpStatusCode.ServiceUnavailable
            else -> HttpStatusCode.Unauthorized
        }
        respondPage(session, page, reauthDialog(session, what, action, fields, page, refused), status = status)
        return false
    }

    /** "Confirm it's you" before a dialog: `POST /admin/reauth` `next` → 303 `next`, else the dialog again. */
    suspend fun reauth(call: ApplicationCall, session: AuthenticatedSession, parameters: Parameters) {
        val next = parameters["next"]?.takeIf(::isAdminPath) ?: "/admin"
        val refused = accounts.signIn.reauthenticate(session, parameters["reauthPassword"].orEmpty(), parameters["reauthCode"]?.takeIf { it.isNotBlank() }, call.client())
        if (refused == null) return call.respondSeeOther(next)
        val page = next.substringBefore('?')
        val query = parseQueryString(next.substringAfter('?', ""))
        val what = query["dialog"]?.let { whatOf(page, it, query) } ?: "This"
        call.respondPage(session, page, reauthDialog(session, what, "/admin/reauth", listOf("next" to next), page, refused), status = if (refused.refusal == AuthRefusal.RateLimited) HttpStatusCode.TooManyRequests else HttpStatusCode.Unauthorized)
    }

    /** Answers with the page at [path] (a path of this panel, query included) and [overlay] over it. */
    private suspend fun ApplicationCall.respondPage(session: AuthenticatedSession, path: String, overlay: Html?, snackbar: Html? = null, status: HttpStatusCode = HttpStatusCode.OK) {
        val pagePath = path.substringBefore('?')
        val query = parseQueryString(path.substringAfter('?', ""))
        val document = document(session, pagePath, query) ?: document(session, "/admin", Parameters.Empty)!!
        respondAdminPage(panel.frame(session), AdminDocument(document.title, document.area, document.content, overlay, snackbar, document.showPane, document.refreshMillis), status)
    }

    /** A refusal shown as a snackbar over the page at [path]. */
    private suspend fun ApplicationCall.respondRefusal(session: AuthenticatedSession, path: String, message: String, status: HttpStatusCode) {
        val snackbar = html {
            element("div", "class" to "snack", "role" to "alert", "data-snack" to true) { element("span") { text(message) } }
        }
        respondPage(session, path, null, snackbar, status)
    }

    // ---- Settings ----

    suspend fun settings(call: ApplicationCall, session: AuthenticatedSession, parameters: Parameters) {
        val key = parameters["key"].orEmpty()
        val value = parameters["value"].orEmpty()
        val back = parameters["back"]?.takeIf(::isAdminPath) ?: when (key) {
            "requireTwoFactor", "passwordMinLength" -> Area.Security.path
            "backupsOn", "backupHour", "retention", "includeServerKey" -> Area.Backups.path
            "defaultQuota", "storageLimits" -> Area.Storage.path
            "liveEditing" -> Area.About.path
            else -> Area.Invites.path
        }
        val actor = actorOf(session)
        val current = accounts.admin.identitySettings()
        val schedule = backups.schedule()
        fun flag(): Boolean? = value.toBooleanStrictOrNull()
        val bad: suspend () -> Unit = { call.respondRefusal(session, back, "That setting can’t be changed like this.", HttpStatusCode.BadRequest) }
        var undo: String? = null
        when (key) {
            "signupOpen", "signupApproval", "adminsMayInvite" -> {
                val on = flag() ?: return bad()
                if (key == "signupOpen" && !call.recentAuthOrDialog(session, parameters, "Change open sign-up", "/admin/settings", back)) return
                undo = when (key) {
                    "signupOpen" -> current.signup.open
                    "signupApproval" -> current.signup.approval
                    else -> current.adminsMayInvite
                }.toString()
                when (key) {
                    "signupOpen" -> accounts.admin.updateSettings(actor, signupOpen = on)
                    "signupApproval" -> accounts.admin.updateSettings(actor, signupApproval = on)
                    else -> accounts.admin.updateSettings(actor, adminsMayInvite = on)
                }
            }
            "requireTwoFactor" -> {
                val requirement = TwoFactorRequirement.entries.firstOrNull { it.name == value } ?: return bad()
                if (!call.recentAuthOrDialog(session, parameters, "Change the 2FA requirement", "/admin/settings", back)) return
                undo = current.requireTwoFactor.name
                accounts.admin.updateSettings(actor, requireTwoFactor = requirement)
            }
            // 2026-12-01: people's minimum password length (the admin account keeps at least 12); applies to passwords set from now on.
            "passwordMinLength" -> {
                val minLength = value.toIntOrNull()?.takeIf { it in PasswordPolicy.MIN_LENGTH_CHOICES } ?: return bad()
                undo = current.passwordMinLength.toString()
                accounts.admin.updateSettings(actor, passwordMinLength = minLength)
            }
            "backupsOn" -> {
                val on = flag() ?: return bad()
                undo = schedule.enabled.toString()
                backups.updateSchedule(actor, call.client(), enabled = on)
            }
            "backupHour" -> {
                val hour = value.toIntOrNull()?.takeIf { it in 0..23 } ?: return bad()
                undo = schedule.hour.toString()
                backups.updateSchedule(actor, call.client(), hour = hour)
            }
            "retention" -> {
                val daily = parameters["keepDaily"]?.toIntOrNull()?.takeIf { it in 1..60 } ?: return bad()
                val weekly = parameters["keepWeekly"]?.toIntOrNull()?.takeIf { it in 0..60 } ?: return bad()
                backups.updateSchedule(actor, call.client(), keepDaily = daily, keepWeekly = weekly)
                backups.prune()
            }
            "defaultQuota" -> {
                val bytes = value.toLongOrNull()?.takeIf { it in 0..MAX_QUOTA_BYTES } ?: return bad()
                undo = panel.quotas.defaultQuota().toString()
                panel.quotas.setDefaultQuota(bytes, actor)
            }
            "storageLimits" -> {
                val on = flag() ?: return bad()
                undo = panel.quotas.limitsOn().toString()
                panel.quotas.setLimitsOn(on, actor)
            }
            // RTC R3: the live relay's kill switch (docs/rtc.md §0); live sockets hear of it at once.
            "liveEditing" -> {
                val on = flag() ?: return bad()
                val live = panel.sockets?.liveSwitch ?: return bad()
                undo = live.settingOn.toString()
                live.store(accounts, on, actor)
            }
            "includeServerKey" -> {
                val on = flag() ?: return bad()
                if (!call.recentAuthOrDialog(session, parameters, "Change what backups contain", "/admin/settings", back)) return
                undo = schedule.includeServerKey.toString()
                backups.updateSchedule(actor, call.client(), includeServerKey = on)
            }
            else -> return bad()
        }
        val undoPart = if (undo != null && key in UNDOABLE_SETTINGS) "&undoKey=$key&undoValue=${undo.encodeURLParameter()}&back=${back.encodeURLParameter()}" else ""
        call.respondSeeOther(back.substringBefore('?') + "?m=saved$undoPart")
    }

    // ---- Users ----

    private fun userIdOf(call: ApplicationCall): UserId? = call.parameters["id"]?.takeIf(::isValidUuid)?.let(::UserId)

    suspend fun createAccount(call: ApplicationCall, session: AuthenticatedSession, parameters: Parameters) {
        // M9.7: accounts made here are people's accounts; the server role belongs to the admin account alone.
        val username = parameters["username"].orEmpty()
        val displayName = parameters["displayName"].orEmpty()
        when (val result = accounts.admin.createAccount(username, displayName, ServerRole.User, actorOf(session))) {
            is AdminResult.Done -> {
                val link = result.value.second
                call.respondPage(
                    session, Area.Users.path,
                    AdminDialogs.linkReady("Setup link", "key", "Valid for 7 days, single use. Pass it on yourself; it won’t be shown again.", accounts.config.publicOrigin + link.path, Area.Users.path + "?m=created"),
                )
            }
            is AdminResult.Failed -> call.respondPage(
                session, Area.Users.path,
                AdminDialogs.createAccount(session.session.csrfToken, Area.Users.path, username, displayName, errorsOf(result.refusals), accounts.admin.serverName()),
                status = statusOf(result.refusals),
            )
        }
    }

    suspend fun rename(call: ApplicationCall, session: AuthenticatedSession, parameters: Parameters) {
        val userId = userIdOf(call) ?: return call.notFound()
        val base = "/admin/users/${userId.value}"
        when (val result = accounts.admin.setDisplayName(userId, parameters["displayName"].orEmpty(), actorOf(session))) {
            is AdminResult.Done -> call.respondSeeOther("$base?m=renamed")
            is AdminResult.Failed -> {
                val user = accounts.user(userId) ?: return call.notFound()
                val error = result.refusals.byField["displayName"]?.let(AuthPages::fieldMessage)
                if (error == null) return call.refused(session, base, result.refusals)
                call.respondPage(session, base, AdminDialogs.rename(session.session.csrfToken, user, base, parameters["displayName"], error), status = HttpStatusCode.UnprocessableEntity)
            }
        }
    }

    suspend fun setDisabled(call: ApplicationCall, session: AuthenticatedSession, parameters: Parameters, disabled: Boolean) {
        val userId = userIdOf(call) ?: return call.notFound()
        val base = "/admin/users/${userId.value}"
        if (disabled && panel.directory.isOnlyOwner(userId)) return call.respondRefusal(session, base, AdminOwnerPages.LAST_OWNER_REASON + ".", HttpStatusCode.Conflict)
        when (val result = accounts.admin.setDisabled(userId, disabled, actorOf(session))) {
            is AdminResult.Done -> call.respondSeeOther("$base?m=${if (disabled) "disabled" else "enabled"}&u=${userId.value}")
            is AdminResult.Failed -> call.refused(session, base, result.refusals)
        }
    }

    suspend fun deleteUser(call: ApplicationCall, session: AuthenticatedSession, parameters: Parameters) {
        val userId = userIdOf(call) ?: return call.notFound()
        val base = "/admin/users/${userId.value}"
        if (panel.directory.isOnlyOwner(userId)) return call.respondRefusal(session, base, AdminOwnerPages.LAST_OWNER_REASON + ".", HttpStatusCode.Conflict)
        if (!call.recentAuthOrDialog(session, parameters, "Delete an account", "$base/delete", base)) return
        // guest-accounts.md ★Q11: "Also erase the name" (off by default).
        when (val result = accounts.admin.deleteUser(userId, actorOf(session), eraseName = parameters["eraseName"] == "on")) {
            is AdminResult.Done -> call.respondSeeOther("${Area.Users.path}?m=deleted")
            is AdminResult.Failed -> call.refused(session, base, result.refusals)
        }
    }

    /**
     * guest-accounts.md §7: a guest account's remove-after date (`removeAfterDate` `yyyy-mm-dd`, empty clears it). Dates
     * are read as the start of that day in UTC.
     */
    suspend fun setRemoveAfter(call: ApplicationCall, session: AuthenticatedSession, parameters: Parameters) {
        val userId = userIdOf(call) ?: return call.notFound()
        val base = "/admin/users/${userId.value}"
        val text = parameters["removeAfterDate"]?.trim().orEmpty()
        val removeAfter = if (text.isEmpty()) {
            null
        } else {
            val valid = accounts.guests.validRemoveAfter(removeAfterMillisOf(text) ?: -1L)
            if (valid == null || valid == io.hiki.server.accounts.GuestAccounts.INVALID) {
                return call.respondRefusal(session, base, REMOVE_AFTER_MESSAGE, HttpStatusCode.UnprocessableEntity)
            }
            valid
        }
        when (val result = accounts.guests.setRemoveAfter(userId, removeAfter, actorOf(session))) {
            is AdminResult.Done -> call.respondSeeOther("$base?m=removeAfterSet")
            is AdminResult.Failed -> call.refused(session, base, result.refusals)
        }
    }

    /** guest-accounts.md §7: the Overview's "Delete N expired guests" (re-auth): every disabled guest past its date. */
    suspend fun deleteExpiredGuests(call: ApplicationCall, session: AuthenticatedSession, parameters: Parameters) {
        val back = Area.Overview.path
        if (!call.recentAuthOrDialog(session, parameters, "Delete expired guests", "/admin/guests/delete-expired", back)) return
        for (guest in accounts.guests.expired()) accounts.admin.deleteUser(guest.id, actorOf(session))
        call.respondSeeOther("$back?m=deleted")
    }

    suspend fun resetLink(call: ApplicationCall, session: AuthenticatedSession, parameters: Parameters) {
        val userId = userIdOf(call) ?: return call.notFound()
        val base = "/admin/users/${userId.value}"
        if (!call.recentAuthOrDialog(session, parameters, "Create a reset link", "$base/reset-link", base)) return
        when (val result = accounts.admin.createResetLink(userId, actorOf(session))) {
            is AdminResult.Done -> call.respondPage(
                session, base,
                AdminDialogs.linkReady("Reset link created", "key", "Valid for 24 hours, single use. Pass it on yourself; it won’t be shown again. Using it signs them out everywhere; 2FA stays.", accounts.config.publicOrigin + result.value.path, base),
            )
            is AdminResult.Failed -> call.refused(session, base, result.refusals)
        }
    }

    suspend fun resetTwoFactor(call: ApplicationCall, session: AuthenticatedSession, parameters: Parameters) {
        val userId = userIdOf(call) ?: return call.notFound()
        val base = "/admin/users/${userId.value}"
        if (!call.recentAuthOrDialog(session, parameters, "Reset 2FA", "$base/reset-2fa", base)) return
        when (val result = accounts.admin.resetTwoFactor(userId, actorOf(session))) {
            is AdminResult.Done -> call.respondSeeOther(if (userId == session.userId) "/login" else "$base?m=twoFactorReset&u=${userId.value}")
            is AdminResult.Failed -> call.refused(session, base, result.refusals)
        }
    }

    suspend fun signOutEverywhere(call: ApplicationCall, session: AuthenticatedSession, parameters: Parameters) {
        val userId = userIdOf(call) ?: return call.notFound()
        val back = parameters["back"]?.takeIf(::isAdminPath) ?: "/admin/users/${userId.value}"
        accounts.user(userId) ?: return call.notFound()
        // Your own "everywhere" keeps the session you're using (as on /account).
        val count = if (userId == session.userId) {
            accounts.sessions.revokeAllOf(userId, SessionEndReason.RevokedByAdmin, actorOf(session), session.sessionId, session.sessionId)
        } else {
            accounts.admin.revokeAllSessionsOf(userId, actorOf(session))
        }
        call.respondSeeOther(back.substringBefore('?') + "?m=signedOut&n=$count")
    }

    suspend fun revokeSession(call: ApplicationCall, session: AuthenticatedSession, parameters: Parameters) {
        val sessionId = call.parameters["id"].orEmpty()
        val back = parameters["back"]?.takeIf(::isAdminPath) ?: Area.Sessions.path
        val target = accounts.admin.listSessions().firstOrNull { it.sessionId == sessionId } ?: return call.notFound()
        if (target.sessionId == session.sessionId) return call.respondRefusal(session, back, "That’s the session you’re using. Sign out instead.", HttpStatusCode.Conflict)
        accounts.admin.revokeSession(sessionId, actorOf(session))
        call.respondSeeOther(back.substringBefore('?') + (if ('?' in back) "?" + back.substringAfter('?') + "&" else "?") + "m=sessionRevoked")
    }

    // ---- Invites and sign-up ----

    suspend fun createInvite(call: ApplicationCall, session: AuthenticatedSession, parameters: Parameters) {
        val back = parameters["back"]?.takeIf(::isAdminPath)?.substringBefore('?') ?: Area.Invites.path
        val username = parameters["username"]?.trim()?.takeIf { it.isNotEmpty() }
        val workspaceId = parameters["workspace"]?.takeIf { it.isNotEmpty() }
        val days = parameters["days"]?.toIntOrNull()?.coerceIn(1, 30) ?: 7
        // guest-accounts.md §2: Account Member | Guest; a guest invite joins nothing (the hidden workspace rows still post
        // their values, so they're ignored) and may carry a remove-after date.
        val guest = parameters["account"] == "guest"
        val kind = AdminDialogs.InviteKind(guest, parameters["removeAfter"], parameters["removeAfterDate"])
        val errors = LinkedHashMap<String, String>()
        var removeAfter: kotlin.time.Instant? = null
        if (guest) {
            when (val choice = parameters["removeAfter"] ?: "never") {
                "never" -> Unit
                "30", "90" -> removeAfter = accounts.clock.now() + choice.toInt().days
                "date" -> {
                    val valid = accounts.guests.validRemoveAfter(removeAfterMillisOf(parameters["removeAfterDate"]?.trim().orEmpty()) ?: -1L)
                    if (valid == null || valid == io.hiki.server.accounts.GuestAccounts.INVALID) errors["removeAfterDate"] = REMOVE_AFTER_MESSAGE else removeAfter = valid
                }
                else -> errors["removeAfter"] = REMOVE_AFTER_MESSAGE
            }
        }
        val registered = if (guest) null else workspaceId?.let { accounts.workspaces.registered(it) }
        if (!guest && workspaceId != null && registered == null) errors["form"] = "That workspace doesn’t exist any more."
        if (errors.isEmpty()) {
            // A Member account joins the server's organization at sign-up (item 14, Enrolment's joinServerOrganization),
            // so the invite carries no organization part: the workspace is then joined as a member of the organization.
            val payload = if (guest) {
                InvitePayload(username = username, guest = true, removeAfter = removeAfter?.toEpochMilliseconds())
            } else {
                InvitePayload(
                    username = username, workspaceId = workspaceId, workspaceRole = workspaceId?.let { "editor" },
                )
            }
            when (val result = accounts.admin.createInvite(payload, days.days, actorOf(session))) {
                is AdminResult.Done -> return call.respondPage(
                    session, back,
                    AdminDialogs.linkReady("Invite link ready", "link", inviteReadyText(days, guest, removeAfter), accounts.config.publicOrigin + result.value.path, back),
                )
                is AdminResult.Failed -> errors += errorsOf(result.refusals)
            }
        }
        call.respondPage(session, back, inviteDialog(session.session.csrfToken, back, username, workspaceId, days.toString(), errors, kind), status = if (errors["username"] == AuthPages.fieldMessage(AuthRefusal.UsernameTaken)) HttpStatusCode.Conflict else HttpStatusCode.UnprocessableEntity)
    }

    /** "Invite link ready"'s text: shown once, single use, (guest account,) the expiry, (the account's removal date). */
    private fun inviteReadyText(days: Int, guest: Boolean, removeAfter: kotlin.time.Instant?): String =
        "Copy it now: it’s shown only once. Single use · " + (if (guest) "guest account · " else "") + "expires in $days day${if (days == 1) "" else "s"}" +
            (removeAfter?.let { " · the account is removed after ${AdminGuests.day(it)}" } ?: "") + "."

    suspend fun revokeInvite(call: ApplicationCall, session: AuthenticatedSession, parameters: Parameters) {
        val revoked = accounts.admin.revokeInvite(call.parameters["id"].orEmpty(), actorOf(session))
        if (!revoked) return call.notFound()
        call.respondSeeOther("${Area.Invites.path}?m=inviteRevoked")
    }

    suspend fun decideSignup(call: ApplicationCall, session: AuthenticatedSession, parameters: Parameters, approve: Boolean) {
        val userId = userIdOf(call) ?: return call.notFound()
        val result = if (approve) accounts.admin.approveSignup(userId, actorOf(session)) else accounts.admin.rejectSignup(userId, actorOf(session))
        when (result) {
            is AdminResult.Done -> call.respondSeeOther(Area.Invites.path + if (approve) "?m=approved&u=${userId.value}" else "?m=rejected")
            is AdminResult.Failed -> call.notFound()
        }
    }

    // ---- Scheduled jobs (docs/scheduler.md §4.3) ----

    private suspend fun jobsPage(context: AdminPages.Context): Html {
        val runner = panel.jobRunner
        val nowMillis = context.now.toEpochMilliseconds()
        val counts = accounts.jobs.counts(nowMillis)
        val status = runner?.status() ?: io.hiki.server.scheduler.RunnerStatus(false, null, 0, 0)
        val oldestOverdue = accounts.jobs.nextDue()?.takeIf { it <= nowMillis }
        val userRows = runner?.userKinds.orEmpty().map { userKind ->
            val lastRun = accounts.jobs.lastRunOf(userKind.kind)
            val detail = "last delivered " + AdminTimes.ago(lastRun?.let { kotlin.time.Instant.fromEpochMilliseconds(it) }, context.now)
            AdminJobs.SystemJobRow(userKind.kind, userKind.label, userKind.iconName, userKind.description, null, detail, runnable = false)
        }
        val systemRows = runner?.system.orEmpty().map { system ->
            AdminJobs.SystemJobRow(system.id, system.label, system.iconName, system.cadence.label, accounts.jobs.get(system.id), system.detail?.invoke())
        }
        return AdminJobs.page(context, counts, status, oldestOverdue, userRows + systemRows, serverHealth(context, counts.failed, oldestOverdue))
    }

    /** docs/scheduler.md §4.2 S1–S3: backups, storage and the scheduler, computed now (no content). */
    private suspend fun serverHealth(context: AdminPages.Context, failedJobs: Long, oldestOverdue: Long?): List<AdminJobs.HealthRow> {
        val now = context.now
        val last = backups.list().firstOrNull { it.kind != io.hiki.server.admin.backups.BackupKind.Uploaded }
        val backupOk = backups.lastFailure == null && last != null && now - last.createdAt <= kotlin.time.Duration.parse("2d")
        val backupText = when {
            backups.lastFailure != null -> "The last backup failed"
            last == null -> "No backup yet"
            else -> "Last backup ${AdminTimes.moment(last.createdAt, now)}"
        }
        val disk = diskSpaceOf(panel.dataDirectory)
        val diskOk = disk == null || disk.total <= 0 || disk.free * 10 >= disk.total
        val diskText = disk?.takeIf { it.total > 0 }?.let { "Data volume ${it.usedPercent} % full" } ?: "Disk size not available on this system"
        val behind = oldestOverdue != null && now.toEpochMilliseconds() - oldestOverdue > AdminJobs.BEHIND_MILLIS
        val schedulerText = when {
            failedJobs > 0 -> "$failedJobs failed"
            behind -> "More than an hour behind"
            else -> "On time"
        }
        return listOf(
            AdminJobs.HealthRow("Backups", "backup", backupOk, backupText),
            AdminJobs.HealthRow("Storage", "hard_drive", diskOk, diskText),
            AdminJobs.HealthRow("Scheduler", "schedule", failedJobs == 0L && !behind, schedulerText),
        )
    }

    suspend fun runJobNow(call: ApplicationCall, parameters: Parameters) {
        val id = parameters["job"].orEmpty()
        val runner = panel.jobRunner
        if (runner == null || runner.system.none { it.id == id } || !accounts.jobs.runNow(id)) return call.notFound()
        call.respondSeeOther("${Area.Jobs.path}?m=jobQueued")
    }

    // ---- Backups ----

    suspend fun backUpNow(call: ApplicationCall, session: AuthenticatedSession, parameters: Parameters, workspaceId: String?) {
        if (workspaceId != null && (!isValidUuid(workspaceId) || accounts.workspaces.registered(workspaceId) == null)) return call.notFound()
        val started = backups.start(panel.scope, BackupKind.Manual, actorOf(session), call.client(), workspaceId?.let { listOf(it) })
        call.respondSeeOther("${Area.Backups.path}?m=${if (started) "backupStarted" else "backupBusy"}")
    }

    /** A35: a workspace's own storage quota (`value`: bytes, 0 for none, or `default`). */
    suspend fun setWorkspaceQuota(call: ApplicationCall, session: AuthenticatedSession, parameters: Parameters) {
        val workspaceId = call.parameters["workspaceId"]?.takeIf(::isValidUuid) ?: return call.notFound()
        val value = parameters["value"].orEmpty()
        val bytes = if (value == "default") null else value.toLongOrNull()?.takeIf { it in 0..MAX_QUOTA_BYTES }
            ?: return call.respondRefusal(session, Area.Storage.path, "That quota can’t be set like this.", HttpStatusCode.BadRequest)
        if (!panel.quotas.setQuota(workspaceId, bytes, actorOf(session))) return call.notFound()
        call.respondSeeOther("${Area.Storage.path}?m=saved")
    }

    suspend fun download(call: ApplicationCall, session: AuthenticatedSession, parameters: Parameters) {
        val backup = backups.find(call.parameters["id"].orEmpty()) ?: return call.notFound()
        if (!call.recentAuthOrDialog(session, parameters, "Download a backup", "/admin/backups/${backup.id}/download", Area.Backups.path)) return
        backups.auditDownload(backup, actorOf(session), call.client())
        call.respondBackupArchive(backups, backup)
    }

    suspend fun restore(call: ApplicationCall, session: AuthenticatedSession, parameters: Parameters) {
        val backup = backups.find(call.parameters["id"].orEmpty()) ?: return call.notFound()
        if (!call.recentAuthOrDialog(session, parameters, "Restore a backup", "/admin/backups/${backup.id}/restore", Area.Backups.path)) return
        val result = when (parameters["scope"]) {
            "workspace" -> {
                val workspaceId = parameters["workspace"]?.takeIf(::isValidUuid) ?: return restoreRefused(call, session, backup.id, "Choose a workspace.")
                backups.restoreWorkspace(backup.id, workspaceId, actorOf(session), call.client())
            }
            "server" -> backups.restoreServer(backup.id, actorOf(session), call.client())
            else -> return restoreRefused(call, session, backup.id, "Choose one workspace or the whole server.")
        }
        when (result) {
            is RestoreResult.Done -> {
                val target = "${Area.Backups.path}?m=${if (result.restartNeeded) "restoredRestart" else "restored"}"
                // A whole-server restore replaced accounts.db: the session survives only if the backup has it (A33).
                if (security.browserSession(call) == null) return call.respondSeeOther(AdminAccountPaths.LOGIN + "?next=" + target.encodeURLParameter())
                call.respondSeeOther(target)
            }
            is RestoreResult.Refused -> restoreRefused(call, session, backup.id, result.message)
        }
    }

    suspend fun restoreRefused(call: ApplicationCall, session: AuthenticatedSession, backupId: String, message: String) {
        val dialog = backupDialog(session.session.csrfToken, "restore", Parameters.build { append("backup", backupId) }, message)
        call.respondPage(session, Area.Backups.path, dialog, status = HttpStatusCode.UnprocessableEntity)
    }

    suspend fun deleteBackup(call: ApplicationCall, session: AuthenticatedSession, parameters: Parameters) {
        if (!backups.delete(call.parameters["id"].orEmpty(), actorOf(session), call.client())) return call.notFound()
        call.respondSeeOther("${Area.Backups.path}?m=backupDeleted")
    }

    /**
     * `POST /admin/backups/upload` (multipart): the CSRF field comes first in the form, so it is checked before a byte of
     * the file is read; recent authentication too (the dialog asked for it before it opened). The file is streamed to disk.
     */
    suspend fun upload(call: ApplicationCall) {
        val session = call.adminForPost() ?: return
        if (!call.request.contentType().match(ContentType.MultiPart.FormData)) {
            val parameters = if (call.request.contentType().match(ContentType.Application.FormUrlEncoded)) call.receiveParameters() else Parameters.Empty
            if (!call.checkCsrf(session, parameters["csrf"])) return
            return call.respondPage(session, Area.Backups.path, AdminDialogs.upload(session.session.csrfToken, Area.Backups.path, "Choose a backup file (.tar) first.", backups.uploadLimit), status = HttpStatusCode.UnsupportedMediaType)
        }
        var csrf: String? = null
        var outcome: ImportResult? = null
        var refusedEarly = false
        var stale = false
        call.receiveMultipart(formFieldLimit = backups.uploadLimit + 1).forEachPart { part ->
            when (part) {
                is PartData.FormItem -> if (part.name == "csrf") csrf = part.value
                is PartData.FileItem -> {
                    val channel = part.provider()
                    when {
                        outcome != null || refusedEarly || stale -> channel.discard()
                        !constantTimeEquals(csrf.orEmpty().encodeToByteArray(), session.session.csrfToken.encodeToByteArray()) -> {
                            refusedEarly = true
                            channel.discard()
                        }
                        !accounts.sessions.hasRecentAuth(session) -> {
                            stale = true
                            channel.discard()
                        }
                        else -> outcome = backups.import(channel, actorOf(session), call.client())
                    }
                }
                else -> Unit
            }
            part.dispose()
        }
        if (refusedEarly || (outcome == null && !stale && !constantTimeEquals(csrf.orEmpty().encodeToByteArray(), session.session.csrfToken.encodeToByteArray()))) {
            return call.respondAuthPage(AuthPages.formExpired(authContext()), HttpStatusCode.Forbidden)
        }
        if (stale) {
            return call.respondPage(session, Area.Backups.path, reauthDialog(session, "Restore a backup", "/admin/reauth", listOf("next" to "${Area.Backups.path}?dialog=upload"), Area.Backups.path, null), status = HttpStatusCode.Forbidden)
        }
        when (val result = outcome) {
            null -> call.respondPage(session, Area.Backups.path, AdminDialogs.upload(session.session.csrfToken, Area.Backups.path, "Choose a backup file (.tar) first.", backups.uploadLimit), status = HttpStatusCode.UnprocessableEntity)
            is ImportResult.Imported -> call.respondSeeOther("${Area.Backups.path}?dialog=restore&backup=${result.backup.id}&m=uploaded")
            is ImportResult.Refused -> call.respondPage(session, Area.Backups.path, AdminDialogs.upload(session.session.csrfToken, Area.Backups.path, result.message, backups.uploadLimit), status = HttpStatusCode.UnprocessableEntity)
        }
    }

    // ---- Owners (ui-admin-merged.md §1) ----

    /** `POST /admin/owners` `user`: Make someone an Owner, after Confirm it's you. */
    suspend fun makeOwner(call: ApplicationCall, session: AuthenticatedSession, parameters: Parameters) {
        val target = parameters["user"]?.takeIf(::isValidUuid)?.let(::UserId) ?: return call.notFound()
        val user = accounts.user(target) ?: return call.notFound()
        if (!call.recentAuthOrDialog(session, parameters, "Make ${user.displayName} an Owner", "/admin/owners", Area.Owners.path)) return
        when (panel.directory.makeOwner(actorOf(session), target, call.client().coarse)) {
            is AdminChange.Done -> call.respondSeeOther("${Area.Owners.path}?m=ownerAdded&u=${target.value}")
            AdminChange.NotFound -> call.notFound()
            // The 10 minutes ran out between the check and the change: Confirm it's you again, then the same form.
            AdminChange.ReauthRequired -> call.respondPage(
                session, Area.Owners.path,
                reauthDialog(session, "Make ${user.displayName} an Owner", "/admin/owners", listOf("user" to target.value), Area.Owners.path, null),
                status = HttpStatusCode.Forbidden,
            )
            else -> call.respondRefusal(session, Area.Owners.path, "That isn’t possible.", HttpStatusCode.Conflict)
        }
    }

    /** `POST /admin/owners/{userId}/remove` `value` (`admin`, `member`): never the last Owner. */
    suspend fun removeOwner(call: ApplicationCall, session: AuthenticatedSession, parameters: Parameters) {
        val target = call.parameters["userId"]?.takeIf(::isValidUuid)?.let(::UserId) ?: return call.notFound()
        val newRole = io.hiki.core.access.OrgRole.ofWire(parameters["value"])?.takeIf { it == io.hiki.core.access.OrgRole.Admin || it == io.hiki.core.access.OrgRole.Member }
            ?: io.hiki.core.access.OrgRole.Admin
        when (panel.directory.removeOwner(actorOf(session), target, newRole, call.client().coarse)) {
            is AdminChange.Done -> call.respondSeeOther("${Area.Owners.path}?m=ownerRemoved&u=${target.value}")
            AdminChange.LastOwner -> call.respondRefusal(session, Area.Owners.path, AdminOwnerPages.LAST_OWNER_REASON + ".", HttpStatusCode.Conflict)
            AdminChange.NotFound -> call.notFound()
            AdminChange.Refused, AdminChange.ReauthRequired -> call.respondRefusal(session, Area.Owners.path, "That isn’t possible.", HttpStatusCode.Conflict)
        }
    }

    // ---- Agent keys (ui-admin-merged.md §1: one person's in their account, every key in Sign-in & 2FA) ----

    suspend fun revokeAgentKeysOf(call: ApplicationCall, session: AuthenticatedSession) {
        val userId = userIdOf(call) ?: return call.notFound()
        when (val result = panel.directory.revokeAgentKeysOf(actorOf(session), userId)) {
            is AdminChange.Done -> call.respondSeeOther("/admin/users/${userId.value}?m=keysRevoked&n=${result.count}")
            else -> call.notFound()
        }
    }

    suspend fun revokeAllAgentKeys(call: ApplicationCall, session: AuthenticatedSession, parameters: Parameters) {
        if (!call.recentAuthOrDialog(session, parameters, "Revoke every agent key", "/admin/agent-keys/revoke-all", Area.Security.path)) return
        val count = (panel.directory.revokeAllAgentKeys(actorOf(session)) as? AdminChange.Done)?.count ?: 0
        call.respondSeeOther("${Area.Security.path}?m=keysRevoked&n=$count")
    }

    // ---- Refusals ----

    private fun errorsOf(refusals: FieldRefusals): Map<String, String> = refusals.byField.mapValues { (_, refusal) -> AuthPages.fieldMessage(refusal) }

    private fun statusOf(refusals: FieldRefusals): HttpStatusCode =
        if (refusals.byField.values.any { it == AuthRefusal.UsernameTaken }) HttpStatusCode.Conflict else HttpStatusCode.UnprocessableEntity

    private suspend fun ApplicationCall.refused(session: AuthenticatedSession, path: String, refusals: FieldRefusals) {
        val refusal = refusals.byField["form"] ?: refusals.byField.values.firstOrNull() ?: AuthRefusal.NotPossible
        if (refusal == AuthRefusal.NotFound) return notFound()
        val status = when (refusal) {
            AuthRefusal.LastAdmin, AuthRefusal.NotYourself, AuthRefusal.NotPossible -> HttpStatusCode.Conflict
            else -> HttpStatusCode.UnprocessableEntity
        }
        respondRefusal(session, path, refusal.message, status)
    }

    companion object {
        /** Settings whose snackbar offers Undo (ui-admin.md "Snackbar": settings are reversible). */
        val UNDOABLE_SETTINGS = setOf(
            "signupOpen", "signupApproval", "adminsMayInvite", "requireTwoFactor", "passwordMinLength", "backupsOn", "backupHour", "includeServerKey",
            "allowPublicLinks", "linkLifetime", "defaultQuota", "storageLimits", "liveEditing",
        )

        /** The largest quota the panel accepts (10 TB; 0 is no quota). */
        const val MAX_QUOTA_BYTES: Long = 10_000_000_000_000L

        /** A path of this panel (for `back` and `next`): `/admin…`, no scheme, no `//`, no backslash. */
        fun isAdminPath(path: String): Boolean =
            (path == "/admin" || path.startsWith("/admin/") || path.startsWith("/admin?")) && "//" !in path && "\\" !in path && path.length <= 512 && path.none(Char::isISOControl)
    }
}

private const val REMOVE_AFTER_MESSAGE = "Pick a date after today and within two years."

/** A `yyyy-mm-dd` form date as the start of that day in UTC (epoch ms), or null if it isn't one. */
internal fun removeAfterMillisOf(text: String): Long? {
    val parts = text.split('-')
    if (parts.size != 3) return null
    val year = parts[0].toIntOrNull() ?: return null
    val month = parts[1].toIntOrNull()?.takeIf { it in 1..12 } ?: return null
    val day = parts[2].toIntOrNull()?.takeIf { it in 1..31 } ?: return null
    return daysFromCivil(year, month, day) * 86_400_000L
}

/** "12 January 2027" for a remove-after date (UTC, as entered). */
private fun dateOf(instant: kotlin.time.Instant): String {
    val (year, month, day) = civilFromDays(instant.toEpochMilliseconds().floorDiv(86_400_000L))
    val months = listOf("January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November", "December")
    return "$day ${months[month - 1]} $year"
}
