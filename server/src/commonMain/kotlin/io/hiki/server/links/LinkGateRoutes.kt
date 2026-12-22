package io.hiki.server.links

import io.hiki.core.access.AccessLevel
import io.hiki.core.access.LinkId
import io.hiki.core.access.Subject
import io.hiki.core.accounts.KeptLinkSummary
import io.hiki.core.accounts.LinkAudiences
import io.hiki.core.accounts.LinkSessionNameRequest
import io.hiki.core.accounts.LinkSessionResponse
import io.hiki.core.accounts.LinkStatuses
import io.hiki.core.accounts.LinkTargetKinds
import io.hiki.core.accounts.SharedWithMeResponse
import io.hiki.core.model.PageId
import io.hiki.core.model.TypeId
import io.hiki.core.model.isValidUuid
import io.hiki.core.sync.SyncErrors
import io.hiki.server.JsonLimits
import io.hiki.server.ServerSecurity
import io.hiki.server.WebAppFiles
import io.hiki.server.accounts.Accounts
import io.hiki.server.accounts.AttemptLimiter
import io.hiki.server.accounts.AuthHtml
import io.hiki.server.accounts.AuthKit
import io.hiki.server.accounts.AuthPages
import io.hiki.server.accounts.AuthenticatedSession
import io.hiki.server.accounts.FormTokens
import io.hiki.server.accounts.LinkLimits
import io.hiki.server.accounts.LinkSessionLookup
import io.hiki.server.accounts.ShareLink
import io.hiki.server.accounts.base64Url
import io.hiki.server.accounts.instantOf
import io.hiki.server.accounts.millis
import io.hiki.server.accounts.respondAuthPage
import io.hiki.server.accounts.respondNotFoundPage
import io.hiki.server.accounts.respondSeeOther
import io.hiki.server.crypto.constantTimeEquals
import io.hiki.server.crypto.hmacSha256
import io.hiki.server.respondError
import io.hiki.server.respondWebAppFile
import io.hiki.server.workspaces.WorkspaceOpening
import io.hiki.server.workspaces.Workspaces
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.Url
import io.ktor.http.hostWithPortIfSpecified
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveParameters
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/** The pending link cookie of a signed-out holder (A25 step 2): the sealed link id, 10 minutes. */
private fun pendingCookieName(secure: Boolean) = if (secure) "__Host-hiki_pending" else "hiki_pending"

/** Where sign-in continues a pending link: no token in any URL (A25 step 2). */
const val LINK_CONTINUE_PATH: String = "/s/continue"

/**
 * **The link gate and link sessions** (docs/accounts.md A25, ui-share.md §3–§4; M8.5), hosted mode only. Every outcome
 * but success is **the** generic 404 page of ui-login.md (unknown, revoked, expired, trashed target, audience not met,
 * public links off), so nothing distinguishes the cases; every response carries `X-Robots-Tag: noindex, nofollow`.
 *
 * | Route | Answers |
 * |---|---|
 * | `GET /s/{token}` | Anyone: the password gate, or (unlocked / no password) a new anonymous link session and 303 to `/s/l/<linkId>`. Other audiences: signed out → the pending cookie and 303 to `/login?next=/s/continue`; signed in → the gate, or the link is **kept** and 303 to `/s/l/<linkId>` |
 * | `POST /s/{token}/unlock` (form: `csrf`, `password`) | the password check (one Argon2id whether the token exists or not), per network 10/min and 100/h, per link A4's growing delay; right → as above; wrong → the gate with "Wrong password"; throttled → "Too many attempts. Try again after 14:32" |
 * | `GET /s/continue`, `POST /s/continue/unlock` | the same after sign-in, from the pending cookie |
 * | `GET /s/l/{linkId}` | the web app's shell for this link's session (anonymous) or for a signed-in user who kept it; else 404 |
 * | `GET /s/l/{file…}` | the web app's static files by the shell's relative paths (the same public files as at `/`) |
 * | `GET /api/v1/link-session[?linkId=]` | [LinkSessionResponse] for the scoped app (401 without a link session or kept link) |
 * | `PATCH /api/v1/link-session` [LinkSessionNameRequest] | anonymous sessions only (G-SH4): 1–40 characters |
 * | `GET /api/v1/shared-with-me` | signed-in users: [SharedWithMeResponse] (kept links that work now) |
 * | `DELETE /api/v1/links/{linkId}/keep` | signed-in users: removes a kept link |
 *
 * The token appears only in the `/s/<token>` path (and the unlock form's action on that path): never in a query, a
 * redirect target, a cookie, a log line or an audit event. `/s/…` is limited to 60 requests a minute per network (A25).
 */
internal fun Route.linkGateRoutes(accounts: Accounts, security: ServerSecurity, webApp: WebAppFiles?, workspaces: Workspaces) {
    val forms = FormTokens(accounts, security)
    val host = Url(accounts.config.publicOrigin).hostWithPortIfSpecified
    val requestLimiter = AttemptLimiter(accounts.clock, listOf(60 to 1.minutes))
    val unlockLimiter = AttemptLimiter.forLogins(accounts.clock)
    val pendingCookie = pendingCookieName(security.secureCookies)
    val links = accounts.links
    val linkUsage: io.hiki.server.checks.LinkUsage? = accounts.linkUsage

    suspend fun context(): AuthPages.Context {
        val setting = accounts.admin.serverNameSetting()
        return AuthPages.Context(setting ?: accounts.config.serverName, named = setting != null, host = host, iconUrl = accounts.serverIcon?.current()?.url)
    }

    suspend fun ApplicationCall.noIndex() = response.header("X-Robots-Tag", "noindex, nofollow")

    suspend fun ApplicationCall.notFoundPage() {
        noIndex()
        respondNotFoundPage(context(), security)
    }

    /** False (and a 429 page) when this network sent more than 60 `/s/` requests in the last minute. */
    suspend fun ApplicationCall.withinRequestLimit(): Boolean {
        val wait = requestLimiter.tryAcquire("s:" + security.clientAddress(this).limitKey) ?: return true
        noIndex()
        respondAuthPage(LinkGatePages.tooManyRequests(context(), accounts.clock.now() + wait), HttpStatusCode.TooManyRequests, retryAfter = wait)
        return false
    }

    /** The link [token] names if it works now and its target page exists and isn't in the trash; else null. */
    suspend fun usableLink(link: ShareLink?): ShareLink? {
        link ?: return null
        val roster = links.current()
        if (roster.statusOf(link, accounts.clock.now()) != LinkStatuses.ACTIVE) return null
        val usable = when (val opening = workspaces.registry.acquire(link.workspaceId)) {
            is WorkspaceOpening.Opened -> opening.lease.use { lease ->
                val service = lease.workspace.service
                when (link.target.kind) {
                    LinkTargetKinds.PAGE -> {
                        val pageId = PageId(link.target.id)
                        val facts = service.pageFacts(listOf(pageId))[pageId]
                        facts != null && !facts.second
                    }
                    // A26: a template link works while its type is live (typeIds() keeps deleted types).
                    LinkTargetKinds.TYPE_TEMPLATE -> service.templateBundle(listOf(TypeId(link.target.id))) != null
                    else -> service.accessSnapshot.tree.typeIds().contains(TypeId(link.target.id))
                }
            }
            else -> false
        }
        return link.takeIf { usable }
    }

    suspend fun ApplicationCall.userSession(): AuthenticatedSession? = security.browserSession(this)

    /** The gate's password page for [link]; [action] is the unlock form's path. */
    suspend fun ApplicationCall.gatePage(action: String, error: String?, retryAt: Instant?, status: HttpStatusCode = HttpStatusCode.OK) {
        noIndex()
        response.header(HttpHeaders.CacheControl, "no-store")
        respondAuthPage(LinkGatePages.password(context(), forms.issue(this), action, error, retryAt), status)
    }

    /** Success for an anonymous holder: a new link session (its cookie) and the scoped app's address. */
    suspend fun ApplicationCall.startAnonymous(link: ShareLink, unlocked: Boolean) {
        val (session, secret) = links.startSession(link.id, security.clientAddress(this))
        if (unlocked) links.recordUnlock(link.id, session.sessionId)
        links.recordUse(link.id)
        // docs/scheduler.md §4.1: one open per new anonymous link session.
        linkUsage?.recordOpen(link.id.value, null)
        noIndex()
        response.header(HttpHeaders.SetCookie, security.linkCookieHeader(secret, LinkLimits.SESSION_ABSOLUTE))
        respondSeeOther("/s/l/${link.id.value}")
    }

    /** Success for a signed-in holder: the link is kept (Shared with me) and the app opens on it. */
    suspend fun ApplicationCall.keepFor(session: AuthenticatedSession, link: ShareLink) {
        links.keep(session.userId, link.id)
        links.recordUse(link.id)
        // docs/scheduler.md §4.1: a signed-in person's first resolve of the link that day.
        linkUsage?.recordOpen(link.id.value, session.userId)
        noIndex()
        response.header(HttpHeaders.SetCookie, "$pendingCookie=; Path=/; Max-Age=0; HttpOnly; SameSite=Lax" + if (security.secureCookies) "; Secure" else "")
        respondSeeOther("/s/l/${link.id.value}")
    }

    /**
     * Success for a signed-in holder of a template link (A26): the import screen at `/s/l/<linkId>`. The link is **not**
     * kept: a kept link makes its holder a guest of the source workspace (`keepersIn`), and a template gives no access
     * to anything there. Holding it is checked per request (audience, and this session's unlock if it has a password).
     */
    suspend fun ApplicationCall.openTemplate(link: ShareLink) {
        links.recordUse(link.id)
        noIndex()
        response.header(HttpHeaders.SetCookie, "$pendingCookie=; Path=/; Max-Age=0; HttpOnly; SameSite=Lax" + if (security.secureCookies) "; Secure" else "")
        respondSeeOther("/s/l/${link.id.value}")
    }

    /** Success for signed-in [session]: a template opens its import screen, any other link is kept. */
    suspend fun ApplicationCall.succeed(session: AuthenticatedSession, link: ShareLink) =
        if (link.target.kind == LinkTargetKinds.TYPE_TEMPLATE) openTemplate(link) else keepFor(session, link)

    /** True if signed-in [session]'s user is in [link]'s audience. */
    fun audienceMet(link: ShareLink, session: AuthenticatedSession): Boolean {
        val roster = links.current()
        val orgId = roster.organizationOf(link.workspaceId)
        val orgRole = orgId?.let { accounts.organizations.roleOf(it, session.userId) }
        return roster.audienceMet(link, session.userId, orgRole)
    }

    // ---- The pending link (A25 step 2) ----

    fun pendingValue(linkId: LinkId, until: Instant): String {
        val payload = "${linkId.value}.${until.millis()}"
        return payload + "." + base64Url.encode(hmacSha256(accounts.keys.pendingLinks, payload.encodeToByteArray()))
    }

    fun pendingLinkOf(call: ApplicationCall): LinkId? {
        val value = call.request.cookies[pendingCookie] ?: return null
        val parts = value.split('.')
        if (parts.size != 3 || !isValidUuid(parts[0])) return null
        val payload = "${parts[0]}.${parts[1]}"
        val expected = base64Url.encode(hmacSha256(accounts.keys.pendingLinks, payload.encodeToByteArray()))
        if (!constantTimeEquals(expected.encodeToByteArray(), parts[2].encodeToByteArray())) return null
        val until = parts[1].toLongOrNull()?.let(::instantOf) ?: return null
        if (accounts.clock.now() >= until) return null
        return LinkId(parts[0])
    }

    /** A signed-out visitor of a link for signed-in people: remember it for 10 minutes and sign in. */
    suspend fun ApplicationCall.signInFirst(link: ShareLink) {
        val until = accounts.clock.now() + LinkLimits.PENDING_LIFETIME
        response.header(
            HttpHeaders.SetCookie,
            "$pendingCookie=${pendingValue(link.id, until)}; Path=/; Max-Age=${LinkLimits.PENDING_LIFETIME.inWholeSeconds}; HttpOnly; SameSite=Lax" +
                if (security.secureCookies) "; Secure" else "",
        )
        noIndex()
        respondSeeOther("/login?next=" + LINK_CONTINUE_PATH.encodeUrlPath())
    }

    /**
     * The gate's decision once the link is known to work ([link]) and the visitor arrived at [unlockAction]: the
     * audience, then the password, then success.
     */
    suspend fun ApplicationCall.proceed(link: ShareLink, unlockAction: String) {
        val user = userSession()
        // A template is imported into a workspace of one's own: even an Anyone template link needs a signed-in holder.
        if (link.audience != LinkAudiences.ANYONE || user != null || link.target.kind == LinkTargetKinds.TYPE_TEMPLATE) {
            if (user == null) return signInFirst(link)
            if (!audienceMet(link, user)) return notFoundPage()
            if (link.hasPassword && !links.isUnlocked(user.sessionId, link.id)) return gatePage(unlockAction, null, links.unlockWaitUntil(link.id))
            return succeed(user, link)
        }
        // A visitor who already holds a live session of this link (unlocked, if it has a password) keeps it: every visit
        // used to start a new one (security review 2026-11-28 L1).
        val presented = request.cookies[security.linkCookieName]
        if (presented != null) {
            val lookup = links.authenticateSession(presented)
            if (lookup is LinkSessionLookup.Valid && lookup.session.linkId == link.id) {
                links.recordUse(link.id)
                noIndex()
                return respondSeeOther("/s/l/${link.id.value}")
            }
        }
        if (link.hasPassword) return gatePage(unlockAction, null, links.unlockWaitUntil(link.id))
        startAnonymous(link, unlocked = false)
    }

    /**
     * The password check (A25 step 3, A4): the network limit first, then the per-link delay, then exactly one Argon2id
     * (a dummy one for an unknown, revoked or unusable link), so the answer and its cost don't tell them apart.
     */
    suspend fun ApplicationCall.unlock(link: ShareLink?, unlockAction: String) {
        if (!request.contentType().match(ContentType.Application.FormUrlEncoded)) return notFoundPage()
        val parameters: Parameters = receiveParameters()
        if (!forms.check(this, parameters["csrf"])) {
            noIndex()
            return respondAuthPage(AuthPages.formExpired(context()), HttpStatusCode.Forbidden)
        }
        val password = parameters["password"].orEmpty().take(LinkLimits.MAX_PASSWORD_LENGTH)
        unlockLimiter.tryAcquire("unlock:" + security.clientAddress(this).limitKey)?.let { wait ->
            return gatePage(unlockAction, null, accounts.clock.now() + wait, HttpStatusCode.TooManyRequests)
        }
        val usable = usableLink(link)
        val user = userSession()
        val hash = usable?.let { links.passwordHashOf(it.id) }
        val needsUser = usable != null && (usable.audience != LinkAudiences.ANYONE || usable.target.kind == LinkTargetKinds.TYPE_TEMPLATE)
        if (usable == null || hash == null || (needsUser && (user == null || !audienceMet(usable, user)))) {
            accounts.hasher.burn(password)
            return if (usable == null) notFoundPage() else gatePage(unlockAction, "Wrong password", null, HttpStatusCode.Unauthorized)
        }
        links.unlockWaitUntil(usable.id)?.let { until ->
            accounts.hasher.burn(password)
            return gatePage(unlockAction, null, until, HttpStatusCode.TooManyRequests)
        }
        if (!accounts.hasher.verify(password, hash).matches) {
            links.recordUnlockFailure(usable.id)
            return gatePage(unlockAction, "Wrong password", links.unlockWaitUntil(usable.id), HttpStatusCode.Unauthorized)
        }
        if (user != null) {
            links.recordUnlock(usable.id, user.sessionId)
            return succeed(user, usable)
        }
        startAnonymous(usable, unlocked = true)
    }

    get("/s/{token}") {
        if (!call.withinRequestLimit()) return@get
        val token = call.parameters["token"].orEmpty()
        if (token == "continue") {
            val user = call.userSession() ?: return@get call.respondSeeOther("/login?next=" + LINK_CONTINUE_PATH.encodeUrlPath())
            val link = usableLink(pendingLinkOf(call)?.let { links.current().link(it) }) ?: return@get call.notFoundPage()
            if (!audienceMet(link, user)) return@get call.notFoundPage()
            if (link.hasPassword && !links.isUnlocked(user.sessionId, link.id)) return@get call.gatePage("$LINK_CONTINUE_PATH/unlock", null, links.unlockWaitUntil(link.id))
            return@get call.succeed(user, link)
        }
        val link = usableLink(links.byToken(token)) ?: return@get call.notFoundPage()
        call.proceed(link, "/s/$token/unlock")
    }

    post("/s/{token}/unlock") {
        if (!call.withinRequestLimit()) return@post
        val token = call.parameters["token"].orEmpty()
        if (token == "continue") {
            if (call.userSession() == null) return@post call.notFoundPage()
            val link = pendingLinkOf(call)?.let { links.current().link(it) }
            return@post call.unlock(link, "$LINK_CONTINUE_PATH/unlock")
        }
        call.unlock(links.byToken(token), "/s/$token/unlock")
    }

    get("/s/l/{path...}") {
        val segments = call.parameters.getAll("path").orEmpty()
        val linkId = segments.singleOrNull()?.takeIf(::isValidUuid)?.let(::LinkId)
        if (linkId == null) {
            // The page at /s/l/<linkId> loads the web app's files by relative paths (hiki.js, hiki.css, its chunks, the
            // .wasm modules, composeResources/…), which resolve under /s/l/: the same public bundle files as at /, never
            // anything else (`WebAppFiles.resolve` refuses unsafe segments), never the page itself.
            val file = webApp?.takeIf { segments.isNotEmpty() && segments.last() != WebAppFiles.INDEX_FILE }?.resolve(segments)
                ?: return@get call.respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
            return@get call.respondWebAppFile(webApp, file)
        }
        if (!call.withinRequestLimit()) return@get
        if (!holdsLink(call, linkId, security, accounts)) return@get call.notFoundPage()
        call.noIndex()
        val index = webApp?.index()
        if (index == null) {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            return@get call.respondText("<!doctype html><title>Hiki</title>", ContentType.Text.Html)
        }
        call.respondWebAppFile(webApp, index)
    }

    get("/api/v1/link-session") {
        val linkParameter = call.request.queryParameters["linkId"]?.takeIf(::isValidUuid)?.let(::LinkId)
        val anonymous = anonymousSession(call, security, accounts)
        val (kind, linkId, displayName) = when {
            anonymous != null -> Triple("link", anonymous.linkId, anonymous.displayName)
            linkParameter != null && holdsLink(call, linkParameter, security, accounts) -> Triple("user", linkParameter, null)
            else -> return@get call.respondError(HttpStatusCode.Unauthorized, "unauthorized")
        }
        val link = links.current().link(linkId) ?: return@get call.respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
        val response = linkSessionOf(link, kind, displayName, accounts, workspaces) ?: return@get call.respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
        call.respondLinkJson(LinkSessionResponse.serializer(), response)
    }

    patch("/api/v1/link-session") {
        val anonymous = anonymousSession(call, security, accounts) ?: return@patch call.respondError(HttpStatusCode.Unauthorized, "unauthorized")
        val request = call.receiveLinkJson(LinkSessionNameRequest.serializer()) ?: return@patch
        val name = request.displayName.trim()
        if (name.isEmpty() || name.length > LinkLimits.MAX_DISPLAY_NAME || name.any { it.isISOControl() }) {
            return@patch call.respondError(HttpStatusCode.BadRequest, "invalidName")
        }
        links.setDisplayName(anonymous.sessionId, name)
        val link = links.current().link(anonymous.linkId) ?: return@patch call.respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
        val response = linkSessionOf(link, "link", name, accounts, workspaces) ?: return@patch call.respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
        call.respondLinkJson(LinkSessionResponse.serializer(), response)
    }

    get("/api/v1/shared-with-me") {
        val session = security.authenticate(call) as? io.hiki.server.Credential.Account
            ?: return@get call.respondError(HttpStatusCode.Unauthorized, "unauthorized")
        val userId = session.authenticated.userId
        val roster = links.current()
        val now = accounts.clock.now()
        val kept = roster.keptBy(userId).mapNotNull { (linkId, at) ->
            val link = roster.link(linkId) ?: return@mapNotNull null
            val orgRole = roster.organizationOf(link.workspaceId)?.let { accounts.organizations.roleOf(it, userId) }
            if (!roster.contributes(linkId, link.workspaceId, now) || !roster.audienceMet(link, userId, orgRole)) return@mapNotNull null
            val response = linkSessionOf(link, "user", null, accounts, workspaces) ?: return@mapNotNull null
            KeptLinkSummary(linkId.value, link.workspaceId, response.workspaceName, response.rootPageId, response.level, at.millis())
        }.sortedByDescending { it.keptAt }
        call.respondLinkJson(SharedWithMeResponse.serializer(), SharedWithMeResponse(kept))
    }

    delete("/api/v1/links/{linkId}/keep") {
        val session = security.authenticate(call) as? io.hiki.server.Credential.Account
            ?: return@delete call.respondError(HttpStatusCode.Unauthorized, "unauthorized")
        val linkId = call.parameters["linkId"]?.takeIf(::isValidUuid)?.let(::LinkId) ?: return@delete call.respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
        if (!links.forget(session.authenticated.userId, linkId)) return@delete call.respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
        call.respondLinkJson(io.hiki.core.accounts.AccessChangeResponse.serializer(), io.hiki.core.accounts.AccessChangeResponse())
    }
}

/** The request's anonymous link session (the link cookie, no user session), if live and its link works. */
private suspend fun anonymousSession(call: ApplicationCall, security: ServerSecurity, accounts: Accounts): io.hiki.server.accounts.LinkSession? {
    if (security.browserSession(call) != null) return null
    val secret = call.request.cookies[security.linkCookieName] ?: return null
    return (accounts.links.authenticateSession(secret) as? LinkSessionLookup.Valid)?.session
}

/**
 * True if the request holds [linkId] now: its anonymous session is bound to it, or its signed-in user kept it (and it
 * works and they meet its audience).
 */
private suspend fun holdsLink(call: ApplicationCall, linkId: LinkId, security: ServerSecurity, accounts: Accounts): Boolean {
    val user = security.browserSession(call)
    val roster = accounts.links.current()
    if (user != null) {
        val link = roster.link(linkId) ?: return false
        val orgRole = roster.organizationOf(link.workspaceId)?.let { accounts.organizations.roleOf(it, user.userId) }
        // A26: a template link is held, never kept: it works, they meet its audience, and this session unlocked it.
        if (link.target.kind == LinkTargetKinds.TYPE_TEMPLATE) {
            return roster.contributes(linkId, link.workspaceId, accounts.clock.now()) && roster.audienceMet(link, user.userId, orgRole) &&
                (!link.hasPassword || accounts.links.isUnlocked(user.sessionId, linkId))
        }
        // "Sign in" from an anonymous link session (ui-share.md §4 footer): the browser still holds that link's live
        // session (which passed its password), so the signed-in user keeps the link (A25 (45)).
        if (linkId !in roster.keptBy(user.userId)) {
            val anonymous = call.request.cookies[security.linkCookieName]?.let { accounts.links.authenticateSession(it) }
            if ((anonymous as? LinkSessionLookup.Valid)?.session?.linkId == linkId && roster.audienceMet(link, user.userId, orgRole)) {
                accounts.links.keep(user.userId, linkId)
                return true
            }
        }
        return linkId in roster.keptBy(user.userId) && roster.contributes(linkId, link.workspaceId, accounts.clock.now()) &&
            roster.audienceMet(link, user.userId, orgRole)
    }
    return anonymousSession(call, security, accounts)?.linkId == linkId
}

/** The scoped app's start for [link] ([LinkSessionResponse]), or null if its workspace can't be opened. */
private suspend fun linkSessionOf(link: ShareLink, kind: String, displayName: String?, accounts: Accounts, workspaces: Workspaces): LinkSessionResponse? {
    val registered = accounts.workspaces.registered(link.workspaceId) ?: return null
    // A26: a template's holder gets its import screen and nothing of the source workspace (not even its name or id).
    if (link.target.kind == LinkTargetKinds.TYPE_TEMPLATE) {
        return LinkSessionResponse(
            kind = kind, linkId = link.id.value, workspaceId = "", workspaceName = "", rootPageId = null,
            target = io.hiki.core.accounts.LinkTargetRef(link.target.kind, ""), level = "view", displayName = null, hasWorkspaceIcon = false,
        )
    }
    val level = when (val opening = workspaces.registry.acquire(link.workspaceId)) {
        is WorkspaceOpening.Opened -> opening.lease.use { lease ->
            val tree = lease.workspace.service.accessSnapshot.tree
            when (link.target.kind) {
                LinkTargetKinds.PAGE -> tree.entries(PageId(link.target.id))[Subject.Link(link.id)]
                LinkTargetKinds.TYPE_PAGES -> tree.typeGrants(TypeId(link.target.id))[Subject.Link(link.id)]?.pages
                else -> null
            }
        }
        else -> return null
    } ?: AccessLevel.None
    return LinkSessionResponse(
        kind = kind,
        linkId = link.id.value,
        workspaceId = link.workspaceId,
        workspaceName = registered.name,
        rootPageId = link.target.id.takeIf { link.target.kind == LinkTargetKinds.PAGE },
        target = link.target,
        level = if (level >= AccessLevel.Edit) "edit" else "view",
        displayName = displayName,
        hasWorkspaceIcon = workspaces.iconOf(link.workspaceId) != null,
    )
}

private val linkJson = Json { encodeDefaults = true; explicitNulls = false; ignoreUnknownKeys = true }

private suspend fun <Body> ApplicationCall.respondLinkJson(serializer: KSerializer<Body>, body: Body) {
    response.header(HttpHeaders.CacheControl, "no-store")
    respondText(linkJson.encodeToString(serializer, body), ContentType.Application.Json)
}

private suspend fun <Body> ApplicationCall.receiveLinkJson(serializer: KSerializer<Body>): Body? {
    if (!request.contentType().match(ContentType.Application.Json)) {
        respondError(HttpStatusCode.UnsupportedMediaType, "jsonRequired")
        return null
    }
    val text = receiveText()
    if (JsonLimits.exceedsJsonDepth(text)) {
        respondError(HttpStatusCode.BadRequest, "invalidBody")
        return null
    }
    return try {
        linkJson.decodeFromString(serializer, text)
    } catch (failure: SerializationException) {
        respondError(HttpStatusCode.BadRequest, "invalidBody")
        null
    } catch (failure: IllegalArgumentException) {
        respondError(HttpStatusCode.BadRequest, "invalidBody")
        null
    }
}

private fun String.encodeUrlPath(): String = replace("/", "%2F")

/** The served HTML of the gate (ui-share.md §3: the approved login card). */
internal object LinkGatePages {
    /** "Enter the password" (with "Wrong password" in the field, or the "Too many attempts" banner while waiting). */
    fun password(context: AuthPages.Context, csrf: String, action: String, error: String?, retryAt: Instant?): AuthHtml {
        val waiting = retryAt != null
        val banner = if (retryAt != null) {
            AuthKit.banner(AuthKit.BannerKind.Warning, "timer", first = true) {
                text("Too many attempts. Try again after ")
                element("time", "datetime" to retryAt.toString(), "data-countdown" to true) { text(io.hiki.server.accounts.AuthDates.clock(retryAt)) }
                text(".")
            }
        } else {
            io.hiki.server.accounts.Html.EMPTY
        }
        val field = AuthKit.textField(
            "password", "Password", id = "f_password", type = "password", autocomplete = "off", trailing = AuthKit.eye("f_password"), error = error,
            attributes = listOf("required" to true, "autofocus" to !waiting, "disabled" to waiting),
        )
        return AuthPages.page(
            context, "link-password", "Enter the password", context.identity("Shared from"),
            lede = io.hiki.server.accounts.html { text("The page shared with you is protected.") },
            form = AuthPages.StepForm(action, csrf),
            body = io.hiki.server.accounts.html {
                append(banner)
                append(AuthKit.group(items = listOf(field)))
                append(AuthKit.note("Ask whoever sent you the link for the password."))
            },
            actions = AuthPages.Actions(end = listOf(AuthPages.Action.Submit("Open", disabled = waiting))),
        )
    }

    /** More than 60 `/s/` requests a minute from this network. */
    fun tooManyRequests(context: AuthPages.Context, retryAt: Instant): AuthHtml =
        AuthPages.status(context, "link-too-many", "Too many requests", "Try again after ${io.hiki.server.accounts.AuthDates.clock(retryAt)}.", "timer")
}
