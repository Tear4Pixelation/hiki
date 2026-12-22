package io.hiki.server.workspaces

import io.hiki.core.access.OrgId
import io.hiki.core.access.UserId
import io.hiki.core.accounts.AccessChangeResponse
import io.hiki.core.accounts.CreateInviteLinkRequest
import io.hiki.core.accounts.InviteLinkAddress
import io.hiki.core.accounts.InviteLinkCreated
import io.hiki.core.accounts.InviteLinkDetail
import io.hiki.core.accounts.InviteLinksResponse
import io.hiki.core.accounts.UpdateInviteLinkRequest
import io.hiki.core.model.isValidUuid
import io.hiki.core.sync.SyncApi
import io.hiki.core.sync.SyncErrors
import io.hiki.server.Principal
import io.hiki.server.ServerSecurity
import io.hiki.server.accounts.AccountLimits
import io.hiki.server.accounts.Accounts
import io.hiki.server.accounts.Actor
import io.hiki.server.accounts.AttemptLimiter
import io.hiki.server.accounts.AuthPages
import io.hiki.server.accounts.AuthRefusal
import io.hiki.server.accounts.DeviceNames
import io.hiki.server.accounts.EnrolmentResult
import io.hiki.server.accounts.FormTokens
import io.hiki.server.accounts.InviteLinkDirectory
import io.hiki.server.accounts.JoinPageModel
import io.hiki.server.accounts.JoinPages
import io.hiki.server.accounts.Refused
import io.hiki.server.accounts.StoredInviteLink
import io.hiki.server.accounts.base64Url
import io.hiki.server.accounts.respondNotFoundPage
import io.hiki.server.accounts.instantOf
import io.hiki.server.accounts.millis
import io.hiki.server.accounts.respondAuthPage
import io.hiki.server.accounts.respondSeeOther
import io.hiki.server.crypto.constantTimeEquals
import io.hiki.server.crypto.hmacSha256
import io.hiki.server.hikiPrincipal
import io.hiki.server.respondError
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.Url
import io.ktor.http.hostWithPortIfSpecified
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.header
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * The invite-link API (docs/accounts.md §7a GR4, GR6), hosted mode only, behind authentication. Only the scope's admins
 * see links (GR7): a link, organization or workspace the caller may not manage answers 404 before any body is read.
 *
 * | Route | Who | Answers |
 * |---|---|---|
 * | `GET/POST /api/v1/w/{id}/invite-links` [CreateInviteLinkRequest] | workspace Admins (other members 403) | [InviteLinksResponse]; 201 [InviteLinkCreated] |
 * | `GET/POST /api/v1/orgs/{id}/invite-links` | the organization's Owners and Admins (Members 403) | the same |
 * | `GET/PATCH/DELETE /api/v1/invite-links/{linkId}` [UpdateInviteLinkRequest] | the scope's admins | [InviteLinkDetail]; `{applied}` (revoke) |
 * | `POST /api/v1/invite-links/{linkId}/reset`, `GET …/address` | the scope's admins | [InviteLinkAddress] |
 * | `POST /api/v1/invite-links/{linkId}/restore` | the scope's admins | [InviteLinkDetail] (Undo of a revoke) |
 * | `DELETE /api/v1/invite-links/{linkId}/joined/{userId}` | the scope's admins | [InviteLinkDetail] (Who joined → Remove) |
 */
internal fun Route.inviteLinkRoutes(inviteLinks: InviteLinks, workspaces: Workspaces) {
    route("$ORGS_PATH/{orgId}/invite-links") {
        get {
            val (user, orgId) = call.userAndOrg() ?: return@get
            call.respondOrg(InviteLinksResponse.serializer(), inviteLinks.orgLinks(orgId, user.userId))
        }
        post {
            val (user, orgId) = call.userAndOrg() ?: return@post
            val listed = inviteLinks.orgLinks(orgId, user.userId)
            if (listed !is OrgResult.Done) return@post call.respondOrgFailure(listed)
            val request = call.receiveJson(CreateInviteLinkRequest.serializer()) ?: return@post
            call.respondOrg(InviteLinkCreated.serializer(), inviteLinks.createOrgLink(orgId, Actor.Person(user.userId, user.sessionId), request), HttpStatusCode.Created)
        }
    }
    route("${SyncApi.WORKSPACE_PREFIX}/{workspaceId}/invite-links") {
        get {
            call.withWorkspace(workspaces, localMode = false) { open, principalKey ->
                respondOrg(InviteLinksResponse.serializer(), inviteLinks.workspaceLinks(open, principalKey))
            }
        }
        post {
            call.withWorkspace(workspaces, localMode = false) { open, principalKey ->
                val user = hikiPrincipal as? Principal.User ?: return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                val listed = inviteLinks.workspaceLinks(open, principalKey)
                if (listed !is OrgResult.Done) return@withWorkspace respondOrgFailure(listed)
                val request = receiveJson(CreateInviteLinkRequest.serializer()) ?: return@withWorkspace
                respondOrg(InviteLinkCreated.serializer(), inviteLinks.createWorkspaceLink(open, principalKey, Actor.Person(user.userId, user.sessionId), request), HttpStatusCode.Created)
            }
        }
    }
    route("$INVITE_LINKS_PATH/{linkId}") {
        get {
            val (user, linkId) = call.userAndLink() ?: return@get
            call.respondOrg(InviteLinkDetail.serializer(), inviteLinks.detail(linkId, user.userId))
        }
        patch {
            val (user, linkId) = call.userAndLink() ?: return@patch
            if (inviteLinks.detail(linkId, user.userId) == OrgResult.NotFound) return@patch call.respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
            val request = call.receiveJson(UpdateInviteLinkRequest.serializer()) ?: return@patch
            call.respondOrg(InviteLinkDetail.serializer(), inviteLinks.update(linkId, Actor.Person(user.userId, user.sessionId), request))
        }
        delete {
            val (user, linkId) = call.userAndLink() ?: return@delete
            when (val result = inviteLinks.revoke(linkId, Actor.Person(user.userId, user.sessionId))) {
                is OrgResult.Done -> call.respondWorkspaceJson(AccessChangeResponse.serializer(), AccessChangeResponse())
                else -> call.respondOrgFailure(result)
            }
        }
        post("reset") {
            val (user, linkId) = call.userAndLink() ?: return@post
            if (!call.jsonBody()) return@post
            call.respondOrg(InviteLinkAddress.serializer(), inviteLinks.reset(linkId, Actor.Person(user.userId, user.sessionId)))
        }
        post("restore") {
            val (user, linkId) = call.userAndLink() ?: return@post
            if (!call.jsonBody()) return@post
            call.respondOrg(InviteLinkDetail.serializer(), inviteLinks.restore(linkId, Actor.Person(user.userId, user.sessionId)))
        }
        get("address") {
            val (user, linkId) = call.userAndLink() ?: return@get
            call.respondOrg(InviteLinkAddress.serializer(), inviteLinks.address(linkId, user.userId))
        }
        delete("joined/{userId}") {
            val (user, linkId) = call.userAndLink() ?: return@delete
            val target = call.parameters["userId"]?.takeIf(::isValidUuid)?.let(::UserId) ?: return@delete call.respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
            call.respondOrg(InviteLinkDetail.serializer(), inviteLinks.removeJoined(linkId, Actor.Person(user.userId, user.sessionId), target))
        }
    }
}

/** `/api/v1/invite-links`. */
const val INVITE_LINKS_PATH: String = "/api/v1/invite-links"

private suspend fun ApplicationCall.signedInUser(): Principal.User? {
    val user = hikiPrincipal as? Principal.User
    if (user == null) respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
    return user
}

private suspend fun ApplicationCall.userAndOrg(): Pair<Principal.User, OrgId>? {
    val user = signedInUser() ?: return null
    val orgId = parameters["orgId"]?.takeIf(::isValidUuid)?.let(::OrgId)
    if (orgId == null) {
        respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
        return null
    }
    return user to orgId
}

private suspend fun ApplicationCall.userAndLink(): Pair<Principal.User, String>? {
    val user = signedInUser() ?: return null
    val linkId = parameters["linkId"]?.takeIf(::isValidUuid)
    if (linkId == null) {
        respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
        return null
    }
    return user to linkId
}

/** The pending-join cookie of a signed-out visitor (A25's `__Host-hiki_pending`, shared with share links): the link id, 10 minutes. */
private fun pendingCookieName(secure: Boolean) = if (secure) "__Host-hiki_pending" else "hiki_pending"

/** Where sign-in continues a pending join: no token in any URL, query or redirect (GR6, A25). */
const val JOIN_CONTINUE_PATH: String = "/join/continue"

/**
 * **The join page** (`/join/<token>`, docs/accounts.md §7a GR6, ui-groups.md §4.2), served HTML in the login design.
 *
 * | Route | Answers |
 * |---|---|
 * | `GET /join/{token}` | unknown token: the generic 404; revoked, expired, used up (or a blocked viewer): "This invite link no longer works"; signed in: what the link gives and **Join**; signed out: the same list with **Sign in to join** (the pending cookie is set, sign-in returns to `/join/continue`) and **Create an account** when the link allows it |
 * | `POST /join/{token}` (form: `csrf`) | signed in: the use (GR6), then 303 to the app; already joined: "You've already joined" |
 * | `GET/POST /join/{token}/signup` | links that allow new accounts (and the server lets admins invite new users): a new account, signed in, then the use |
 * | `/join/continue…` | the same for the pending join after sign-in, from the cookie |
 *
 * The token appears only in the `/join/<token>` path and the form's action on it: never in a query, a redirect target,
 * a cookie (the cookie holds the link id), a log line ([io.hiki.server.redactedPath]) or an audit event. `/join/…` is
 * limited to 60 requests a minute per network.
 */
internal fun Route.joinRoutes(inviteLinks: InviteLinks, accounts: Accounts, security: ServerSecurity) {
    val forms = FormTokens(accounts, security)
    val host = Url(accounts.config.publicOrigin).hostWithPortIfSpecified
    val requestLimiter = AttemptLimiter(accounts.clock, listOf(60 to 1.minutes))
    val pendingCookie = pendingCookieName(security.secureCookies)
    val pendingLifetime = 10.minutes

    suspend fun context(): AuthPages.Context {
        val setting = accounts.admin.serverNameSetting()
        return AuthPages.Context(
            setting ?: accounts.config.serverName, named = setting != null, host = host, iconUrl = accounts.serverIcon?.current()?.url,
            passwordMinLength = accounts.admin.passwordMinLength(),
        )
    }

    suspend fun ApplicationCall.page(page: io.hiki.server.accounts.AuthHtml, status: HttpStatusCode = HttpStatusCode.OK) {
        response.header("X-Robots-Tag", "noindex, nofollow")
        respondAuthPage(page, status)
    }

    suspend fun ApplicationCall.notFoundPage() {
        response.header("X-Robots-Tag", "noindex, nofollow")
        respondNotFoundPage(context(), security)
    }

    suspend fun ApplicationCall.withinRequestLimit(): Boolean {
        val wait = requestLimiter.tryAcquire("join:" + security.clientAddress(this).limitKey) ?: return true
        page(AuthPages.status(context(), "join-too-many", "Too many requests", "Try again in a minute.", "timer"), HttpStatusCode.TooManyRequests)
        return false
    }

    fun pendingValue(linkId: String, until: Instant): String {
        val payload = "join.$linkId.${until.millis()}"
        return payload + "." + base64Url.encode(hmacSha256(accounts.keys.pendingLinks, payload.encodeToByteArray()))
    }

    fun pendingLinkOf(call: ApplicationCall): String? {
        val parts = call.request.cookies[pendingCookie]?.split('.') ?: return null
        if (parts.size != 4 || parts[0] != "join" || !isValidUuid(parts[1])) return null
        val payload = "join.${parts[1]}.${parts[2]}"
        val expected = base64Url.encode(hmacSha256(accounts.keys.pendingLinks, payload.encodeToByteArray()))
        if (!constantTimeEquals(expected.encodeToByteArray(), parts[3].encodeToByteArray())) return null
        val until = parts[2].toLongOrNull()?.let(::instantOf) ?: return null
        return parts[1].takeIf { accounts.clock.now() < until }
    }

    fun ApplicationCall.setPending(linkId: String) = response.header(
        HttpHeaders.SetCookie,
        "$pendingCookie=${pendingValue(linkId, accounts.clock.now() + pendingLifetime)}; Path=/; Max-Age=${pendingLifetime.inWholeSeconds}; HttpOnly; SameSite=Lax" +
            if (security.secureCookies) "; Secure" else "",
    )

    fun ApplicationCall.clearPending() = response.header(HttpHeaders.SetCookie, "$pendingCookie=; Path=/; Max-Age=0; HttpOnly; SameSite=Lax" + if (security.secureCookies) "; Secure" else "")

    /** The link a path's [token] names: by token, or (`continue`) the pending cookie's link. */
    suspend fun ApplicationCall.linkOf(token: String): StoredInviteLink? =
        if (token == "continue") pendingLinkOf(this)?.let { accounts.inviteLinks.link(it) }
        else if (InviteLinkDirectory.isTokenShaped(token)) accounts.inviteLinks.byToken(token) else null

    fun modelOf(view: InviteLinks.JoinView, newAccountsOn: Boolean): JoinPageModel =
        JoinPageModel(view.scopeName, view.isOrganization, view.inviterName, view.gets, allowsNewAccounts = newAccountsOn)

    /** The join page for [token] (GET), or the outcome pages. */
    suspend fun ApplicationCall.show(token: String) {
        val link = linkOf(token) ?: return notFoundPage()
        val session = security.browserSession(this)
        val view = when (val result = inviteLinks.viewOf(link, session?.userId)) {
            InviteLinks.ViewResult.Unknown -> return notFoundPage()
            InviteLinks.ViewResult.NoLongerWorks -> return page(JoinPages.noLongerWorks(context()), HttpStatusCode.Gone)
            is InviteLinks.ViewResult.Works -> result.view
        }
        val newAccountsOn = inviteLinks.newAccountsOpen(link)
        if (session == null) {
            setPending(link.id)
            return page(JoinPages.signedOut(context(), modelOf(view, newAccountsOn), "/join/$token/signup", "/login?next=$JOIN_CONTINUE_PATH"))
        }
        page(JoinPages.signedIn(context(), modelOf(view, newAccountsOn), "/join/$token", session.session.csrfToken, session.user.displayName, session.user.username))
    }

    /** The outcome of a use: the app, "already joined", or "no longer works". */
    suspend fun ApplicationCall.afterJoin(result: InviteLinks.JoinResult, scopeName: String) {
        clearPending()
        when (result) {
            InviteLinks.JoinResult.Joined -> respondSeeOther("/")
            InviteLinks.JoinResult.AlreadyJoined -> page(JoinPages.alreadyJoined(context(), scopeName))
            InviteLinks.JoinResult.NoLongerWorks -> page(JoinPages.noLongerWorks(context()), HttpStatusCode.Gone)
        }
    }

    suspend fun ApplicationCall.formParameters(): Parameters? {
        if (!request.contentType().match(ContentType.Application.FormUrlEncoded)) {
            page(AuthPages.unsupportedForm(context()), HttpStatusCode.UnsupportedMediaType)
            return null
        }
        return receiveParameters()
    }

    suspend fun ApplicationCall.join(token: String) {
        val parameters = formParameters() ?: return
        val session = security.browserSession(this)
        // The form's token first (A35 suite 8), then the link.
        if (session != null && !constantTimeEquals(parameters["csrf"].orEmpty().encodeToByteArray(), session.session.csrfToken.encodeToByteArray())) {
            return page(AuthPages.formExpired(context()), HttpStatusCode.Forbidden)
        }
        val link = linkOf(token) ?: return notFoundPage()
        if (session == null) {
            setPending(link.id)
            return respondSeeOther("/login?next=$JOIN_CONTINUE_PATH")
        }
        // The scope's name only: the block check is the use's own first step (InviteLinks.join), before anything is spent.
        val view = inviteLinks.viewOf(link, viewer = null)
        if (view !is InviteLinks.ViewResult.Works) return afterJoin(InviteLinks.JoinResult.NoLongerWorks, "")
        afterJoin(inviteLinks.join(link, session.userId, newAccount = false), view.view.scopeName)
    }

    suspend fun ApplicationCall.signupPage(token: String, displayName: String?, username: String?, errors: Map<String, String>, refusal: io.hiki.server.accounts.Html?, status: HttpStatusCode = HttpStatusCode.OK) {
        val link = linkOf(token) ?: return notFoundPage()
        val view = inviteLinks.viewOf(link, null) as? InviteLinks.ViewResult.Works ?: return page(JoinPages.noLongerWorks(context()), HttpStatusCode.Gone)
        if (!inviteLinks.newAccountsOpen(link)) return notFoundPage()
        page(JoinPages.signup(context(), modelOf(view.view, true), "/join/$token/signup", forms.issue(this), displayName, username, errors, refusal), status)
    }

    suspend fun ApplicationCall.signup(token: String) {
        val parameters = formParameters() ?: return
        if (!forms.check(this, parameters["csrf"])) return page(AuthPages.formExpired(context()), HttpStatusCode.Forbidden)
        val link = linkOf(token) ?: return notFoundPage()
        val view = inviteLinks.viewOf(link, null) as? InviteLinks.ViewResult.Works ?: return page(JoinPages.noLongerWorks(context()), HttpStatusCode.Gone)
        if (!inviteLinks.newAccountsOpen(link)) return notFoundPage()
        val result = accounts.enrolment.signUpThroughInviteLink(
            link.id, parameters["username"].orEmpty(), parameters["displayName"].orEmpty(), parameters["password"].orEmpty(), parameters["confirm"].orEmpty(),
            security.clientAddress(this), DeviceNames.fromUserAgent(request.headers[HttpHeaders.UserAgent]),
        )
        when (result) {
            is EnrolmentResult.Created -> {
                response.header(HttpHeaders.SetCookie, security.sessionCookieHeader(result.session.secret, AccountLimits.BROWSER_ABSOLUTE))
                afterJoin(inviteLinks.join(link, result.user.id, newAccount = true, useSpent = true), view.view.scopeName)
            }
            is EnrolmentResult.Failed -> {
                if (result.refusals.byField["form"] == AuthRefusal.LinkInvalid) return page(JoinPages.noLongerWorks(context()), HttpStatusCode.Gone)
                val errors = result.refusals.byField.filterKeys { it != "form" }.mapValues { AuthPages.fieldMessage(it.value, result.refusals.passwordMinLength) }
                val banner = result.refusals.byField["form"]?.let { AuthPages.refusalBanner(Refused(it, result.retryAfter), result.retryAfter?.let { wait -> accounts.clock.now() + wait }) }
                val status = when (result.refusals.byField["form"]) {
                    AuthRefusal.RateLimited, AuthRefusal.SignupLimit -> HttpStatusCode.TooManyRequests
                    AuthRefusal.Busy -> HttpStatusCode.ServiceUnavailable
                    null -> if (result.refusals.byField["username"] == AuthRefusal.UsernameTaken) HttpStatusCode.Conflict else HttpStatusCode.UnprocessableEntity
                    else -> HttpStatusCode.UnprocessableEntity
                }
                signupPage(token, parameters["displayName"], parameters["username"], errors, banner, status)
            }
            is EnrolmentResult.PendingApproval -> notFoundPage()
        }
    }

    get("/join/{token}") {
        if (!call.withinRequestLimit()) return@get
        call.show(call.parameters["token"].orEmpty())
    }
    post("/join/{token}") {
        if (!call.withinRequestLimit()) return@post
        call.join(call.parameters["token"].orEmpty())
    }
    get("/join/{token}/signup") {
        if (!call.withinRequestLimit()) return@get
        call.signupPage(call.parameters["token"].orEmpty(), null, null, emptyMap(), null)
    }
    post("/join/{token}/signup") {
        if (!call.withinRequestLimit()) return@post
        call.signup(call.parameters["token"].orEmpty())
    }
}
