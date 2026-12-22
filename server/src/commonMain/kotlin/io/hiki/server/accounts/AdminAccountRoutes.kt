package io.hiki.server.accounts

import io.hiki.core.access.OrgRole
import io.hiki.server.ServerSecurity
import io.hiki.server.accounts.AuthKit.ButtonKind
import io.hiki.server.accounts.AuthKit.Tone
import io.hiki.server.accounts.AuthKit.accountFields
import io.hiki.server.accounts.AuthKit.group
import io.hiki.server.accounts.AuthKit.leadIcon
import io.hiki.server.accounts.AuthKit.newPassword
import io.hiki.server.accounts.AuthKit.note
import io.hiki.server.accounts.AuthKit.row
import io.hiki.server.accounts.AuthKit.statusIcon
import io.hiki.server.accounts.AuthKit.textOf
import io.hiki.server.accounts.AuthPages.Action
import io.hiki.server.accounts.AuthPages.Actions
import io.hiki.server.accounts.AuthPages.Flow
import io.hiki.server.accounts.AuthPages.StepForm
import io.hiki.server.crypto.constantTimeEquals
import io.hiki.server.isAdminAreaPath
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.Url
import io.ktor.http.encodeURLParameter
import io.ktor.http.hostWithPortIfSpecified
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.request.contentType
import io.ktor.server.request.path
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.header
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlin.time.Duration

/** The served paths of the admin account (M9.7). Every one lies under `/admin`, the admin cookie's path. */
object AdminAccountPaths {
    /** The admin area's sign-in card (overline "Server administration"), for the admin account and Owners' and Admins' own accounts. */
    const val LOGIN = "/admin/login"

    /** `POST`: signs the admin account out (its cookie only; a person's own session in the browser stays). */
    const val LOGOUT = "/admin/logout"

    /** The transition card: a person holding the server role creates the admin account (ui-admin-merged.md §4). */
    const val TRANSITION = "/admin/account/transition"

    /** `POST`: "Not now" on the transition card (the person keeps the server role until the admin account exists). */
    const val TRANSITION_LATER = "/admin/account/transition/later"

    /** "The admin account is ready". */
    const val READY = "/admin/account/ready"

    /** New server setup step 2: the first person's own account, the organization's Owner (no skip). */
    const val FIRST_OWNER = "/admin/account/owner"

    /** The admin account's two-step verification (setup step 1, the transition's step 2). */
    const val TWO_FACTOR = "/admin/account/2fa"

    /** "Confirm it's you" for the admin account's own pages here (its 2FA enrolment). */
    const val REAUTH = "/admin/account/reauth"

    /** The card the admin account gets for the app: it has no workspaces (ui-admin-merged.md §6). */
    const val NO_WORKSPACES = "/admin/account/no-workspaces"

    /** The cookie "Not now" sets (not a secret: it only skips the transition card for this browser session). */
    const val TRANSITION_LATER_COOKIE = "hiki_admin_later"
}

/**
 * The admin account's served pages (M9.7, accounts.md item 19; ui-admin-merged.md §4–§6). The admin panel's own
 * pages (`/admin`, `/admin/{area}`, …) belong to `io.hiki.server.admin`; these are the login-card flows around them:
 *
 * | Route | Who | What |
 * |---|---|---|
 * | `GET/POST /admin/login` `next` | anyone | the sign-in card "Server administration"; the admin account gets the admin cookie, a person the session cookie; 303 `next` (default `/admin`) or `/login/2fa` |
 * | `POST /admin/logout` [`next`] | the admin account | ends its session, clears the admin cookie; 303 `/admin/login?m=signedOut`, or `/admin/login?next=…` for a `next` in the admin area (Switch account) |
 * | `GET/POST /admin/account/transition` | a person holding the server role, no admin account yet | create the admin account (username, password); 303 `/admin/account/2fa?flow=admin-transition` |
 * | `POST /admin/account/transition/later` | the same | "Not now": 303 `/admin` (the old role stays) |
 * | `GET /admin/account/2fa` `flow` [`step=scan`], `POST` `code` | the admin account | 2FA offer with Skip, scan, recovery codes |
 * | `GET/POST /admin/account/reauth` `next` | the admin account | "Confirm it's you" |
 * | `GET /admin/account/ready` | the admin account | "The admin account is ready" |
 * | `GET/POST /admin/account/owner` | the admin account, no Owner yet | setup step 2: the first person's own account becomes the Owner; 303 `/setup/server` signed in as it |
 * | `GET /admin/account/no-workspaces` | the admin account | it only administers the server |
 */
internal fun Route.adminAccountRoutes(accounts: Accounts, security: ServerSecurity) {
    val forms = FormTokens(accounts, security)
    val challengeCookie = if (security.secureCookies) "__Host-hiki_2fa" else "hiki_2fa"
    val host = Url(accounts.config.publicOrigin).hostWithPortIfSpecified

    suspend fun context(): AuthPages.Context {
        val setting = accounts.admin.serverNameSetting()
        return AuthPages.Context(
            setting ?: accounts.config.serverName, named = setting != null, host = host, iconUrl = accounts.serverIcon?.current()?.url,
            passwordMinLength = accounts.admin.passwordMinLength(),
        )
    }

    fun ApplicationCall.client() = security.clientAddress(this)
    fun ApplicationCall.deviceName() = DeviceNames.fromUserAgent(request.headers[HttpHeaders.UserAgent])
    fun retryAt(wait: Duration?) = wait?.let { accounts.clock.now() + it }

    suspend fun ApplicationCall.formParameters(): Parameters? {
        if (!request.contentType().match(ContentType.Application.FormUrlEncoded)) {
            respondAuthPage(AuthPages.unsupportedForm(context()), HttpStatusCode.UnsupportedMediaType)
            return null
        }
        return receiveParameters()
    }

    suspend fun ApplicationCall.checkSessionForm(session: AuthenticatedSession, presented: String?): Boolean {
        if (constantTimeEquals(presented.orEmpty().encodeToByteArray(), session.session.csrfToken.encodeToByteArray())) return true
        respondAuthPage(AuthPages.formExpired(context()), HttpStatusCode.Forbidden)
        return false
    }

    suspend fun ApplicationCall.checkPublicForm(parameters: Parameters): Boolean {
        if (forms.check(this, parameters["csrf"])) return true
        respondAuthPage(AuthPages.formExpired(context()), HttpStatusCode.Forbidden)
        return false
    }

    /** The admin account's session, or a 303 to the admin sign-in (and null). */
    suspend fun ApplicationCall.requireAdminAccount(): AuthenticatedSession? {
        security.adminSession(this)?.let { return it }
        respondSeeOther(AdminAccountPaths.LOGIN + "?next=" + request.local.uri.encodeURLParameter())
        return null
    }

    /** A POST of the admin account: its session, else the generic 404 before the body is read (and null). */
    suspend fun ApplicationCall.adminAccountForPost(): AuthenticatedSession? {
        security.adminSession(this)?.let { return it }
        respondNotFoundPage(context(), security)
        return null
    }

    fun statusOf(refused: Refused): HttpStatusCode = when (refused.refusal) {
        AuthRefusal.RateLimited, AuthRefusal.SignupLimit -> HttpStatusCode.TooManyRequests
        AuthRefusal.Busy -> HttpStatusCode.ServiceUnavailable
        AuthRefusal.AccountDisabled, AuthRefusal.AccountPending, AuthRefusal.FormExpired -> HttpStatusCode.Forbidden
        AuthRefusal.NotFound, AuthRefusal.LinkInvalid -> HttpStatusCode.NotFound
        AuthRefusal.UsernameTaken -> HttpStatusCode.Conflict
        AuthRefusal.WrongCredentials, AuthRefusal.WrongCode, AuthRefusal.WrongPassword, AuthRefusal.ChallengeExpired -> HttpStatusCode.Unauthorized
        else -> HttpStatusCode.UnprocessableEntity
    }

    fun statusOf(refusals: FieldRefusals): HttpStatusCode =
        refusals.byField["form"]?.let { statusOf(Refused(it)) }
            ?: refusals.byField["username"]?.takeIf { it == AuthRefusal.UsernameTaken }?.let { HttpStatusCode.Conflict }
            ?: HttpStatusCode.UnprocessableEntity

    fun fieldErrors(refusals: FieldRefusals): Map<String, String> = refusals.byField.filterKeys { it != "form" }.mapValues { AuthPages.fieldMessage(it.value, refusals.passwordMinLength) }

    fun formBanner(refusals: FieldRefusals, retryAfter: Duration?): Html? =
        refusals.byField["form"]?.let { AuthPages.refusalBanner(Refused(it, retryAfter), retryAt(retryAfter)) }

    // ---- Sign-in (§6) ----

    suspend fun ApplicationCall.adminLoginPage(username: String?, next: String?, notice: AuthPages.LoginNotice?, status: HttpStatusCode = HttpStatusCode.OK, retryAfter: Duration? = null) {
        respondAuthPage(
            AuthPages.login(context(), forms.issue(this), username, next, notice, signupOpen = false, appDevice = null, adminArea = true),
            status, retryAfter = retryAfter,
        )
    }

    get(AdminAccountPaths.LOGIN) {
        if (accounts.isSetupRequired()) return@get call.respondAuthPage(AuthPages.notSetUp(context()), HttpStatusCode.ServiceUnavailable)
        val next = SignInService.safeNextPath(call.request.queryParameters["next"])
        if (security.adminSession(call) != null) return@get call.respondSeeOther(next?.takeIf(::isAdminNext) ?: "/admin")
        val notice = if (call.request.queryParameters["m"] == "signedOut") AuthPages.LoginNotice.SignedOut else null
        call.adminLoginPage(call.request.queryParameters["login_hint"], next, notice)
    }

    post(AdminAccountPaths.LOGIN) {
        val parameters = call.formParameters() ?: return@post
        if (accounts.isSetupRequired()) return@post call.respondAuthPage(AuthPages.notSetUp(context()), HttpStatusCode.ServiceUnavailable)
        if (!call.checkPublicForm(parameters)) return@post
        val username = parameters["username"].orEmpty()
        val next = SignInService.safeNextPath(parameters["next"]) ?: "/admin"
        val knownDevice = call.request.cookies[security.knownDeviceCookieName]
        when (val result = accounts.signIn.signIn(username, parameters["password"].orEmpty(), call.client(), call.deviceName(), next, knownDevice = knownDevice)) {
            is SignInResult.SignedIn -> {
                call.response.header(HttpHeaders.SetCookie, security.knownDeviceCookieHeader(accounts.signIn.knownDeviceProof(result.user)))
                call.completeSignIn(security, result.session, result.nextPath)
            }
            is SignInResult.SecondFactorRequired -> {
                call.response.header(
                    HttpHeaders.SetCookie,
                    "$challengeCookie=${result.challengeToken}; Path=/; Max-Age=${AccountLimits.CHALLENGE_LIFETIME.inWholeSeconds}; HttpOnly; SameSite=Strict" +
                        if (security.secureCookies) "; Secure" else "",
                )
                call.respondSeeOther("/login/2fa")
            }
            is SignInResult.Failed -> call.adminLoginPage(
                username, next, AuthPages.LoginNotice.Refused(result.refused, retryAt(result.refused.retryAfter)),
                statusOf(result.refused), result.refused.retryAfter,
            )
        }
    }

    post(AdminAccountPaths.LOGOUT) {
        val parameters = call.formParameters() ?: return@post
        val session = security.adminSession(call)
        if (session != null) {
            if (!call.checkSessionForm(session, parameters["csrf"])) return@post
            accounts.sessions.revoke(session.sessionId, SessionEndReason.RevokedByUser, Actor.Person(session.userId, session.sessionId), session.sessionId)
        }
        call.response.header(HttpHeaders.SetCookie, security.adminCookieHeader("", Duration.ZERO))
        // Switch account (the sidebar's account menu) sends a `next` in the admin area: the sign-in card continues there.
        val next = SignInService.safeNextPath(parameters["next"])?.takeIf(::isAdminNext)
        call.respondSeeOther(if (next != null) AdminAccountPaths.LOGIN + "?next=" + next.encodeURLParameter() else AdminAccountPaths.LOGIN + "?m=signedOut")
    }

    get(AdminAccountPaths.NO_WORKSPACES) {
        val session = call.requireAdminAccount() ?: return@get
        call.respondAuthPage(AdminAccountPages.noWorkspaces(context(), session))
    }

    // ---- The transition (§4) ----

    get(AdminAccountPaths.TRANSITION) {
        if (security.adminSession(call) != null) return@get call.respondSeeOther("/admin")
        val person = security.personSession(call) ?: return@get call.respondSeeOther(AdminAccountPaths.LOGIN + "?next=" + AdminAccountPaths.TRANSITION.encodeURLParameter())
        if (!person.user.isTransitionalServerAdmin || accounts.adminAccount() != null) return@get call.respondSeeOther("/admin")
        call.respondAuthPage(AuthPages.adminAccountForm(context(), person.session.csrfToken, AdminAccountPaths.TRANSITION, true, null, emptyMap(), null, person.user))
    }

    post(AdminAccountPaths.TRANSITION) {
        val parameters = call.formParameters() ?: return@post
        val person = security.personSession(call) ?: return@post call.respondNotFoundPage(context(), security)
        if (!call.checkSessionForm(person, parameters["csrf"])) return@post
        val username = parameters["username"].orEmpty()
        when (val result = accounts.enrolment.createAdminAccount(person, username, parameters["password"].orEmpty(), parameters["confirm"].orEmpty(), call.client(), call.deviceName())) {
            is EnrolmentResult.Created -> {
                call.response.header(HttpHeaders.SetCookie, security.adminCookieHeader(result.session.secret, AccountLimits.BROWSER_ABSOLUTE))
                call.respondSeeOther("${AdminAccountPaths.TWO_FACTOR}?flow=${Flow.AdminTransition.query}")
            }
            is EnrolmentResult.Failed -> {
                if (result.refusals.byField["form"] == AuthRefusal.NotFound) return@post call.respondSeeOther("/admin")
                call.respondAuthPage(
                    AuthPages.adminAccountForm(
                        context(), person.session.csrfToken, AdminAccountPaths.TRANSITION, true, username, fieldErrors(result.refusals),
                        formBanner(result.refusals, result.retryAfter), person.user,
                    ),
                    statusOf(result.refusals), retryAfter = result.retryAfter,
                )
            }
            is EnrolmentResult.PendingApproval -> call.respondSeeOther("/admin")
        }
    }

    post(AdminAccountPaths.TRANSITION_LATER) {
        val parameters = call.formParameters() ?: return@post
        val person = security.personSession(call) ?: return@post call.respondSeeOther("/admin")
        if (!call.checkSessionForm(person, parameters["csrf"])) return@post
        // A browser-session cookie (no Max-Age): the card comes back on the next browser start; the role stays meanwhile.
        call.response.header(
            HttpHeaders.SetCookie,
            "${AdminAccountPaths.TRANSITION_LATER_COOKIE}=1; Path=/admin; HttpOnly; SameSite=Lax" + if (security.secureCookies) "; Secure" else "",
        )
        call.respondSeeOther("/admin")
    }

    get(AdminAccountPaths.READY) {
        val session = call.requireAdminAccount() ?: return@get
        val twoFactor = accounts.twoFactor.status(session.userId).enabled
        val person = security.personSession(call)
        val personRole = person?.let { own ->
            accounts.organizations.ensureLoaded().let { roster -> roster.serverOrganizationId?.let { roster.roleOf(it, own.userId) } }
        }
        call.respondAuthPage(AdminAccountPages.ready(context(), session.user, twoFactor, person?.user, personRole))
    }

    // ---- The admin account's 2FA (setup step 1, transition step 2) ----

    fun flowOf(value: String?): Flow = if (value == Flow.AdminTransition.query) Flow.AdminTransition else Flow.AdminSetup

    /** True if [session] entered its password in the last 10 minutes; else a 303 to the admin account's re-auth. */
    suspend fun ApplicationCall.requireRecentAuth(session: AuthenticatedSession, returnTo: String): Boolean {
        if (accounts.sessions.hasRecentAuth(session)) return true
        respondSeeOther(AdminAccountPaths.REAUTH + "?next=" + returnTo.encodeURLParameter())
        return false
    }

    get(AdminAccountPaths.TWO_FACTOR) {
        val session = call.requireAdminAccount() ?: return@get
        val flow = flowOf(call.request.queryParameters["flow"])
        if (accounts.twoFactor.status(session.userId).enabled) return@get call.respondSeeOther(flow.continuePath)
        if (call.request.queryParameters["step"] != "scan") {
            return@get call.respondAuthPage(AuthPages.twoFactorOffer(context(), flow, adminUsername = session.user.username))
        }
        if (!call.requireRecentAuth(session, call.request.local.uri)) return@get
        val enrolment = accounts.twoFactor.beginEnrolment(session.user)
        call.respondAuthPage(AuthPages.twoFactorEnrol(context(), session.session.csrfToken, enrolment, flow, null, null))
    }

    post(AdminAccountPaths.TWO_FACTOR) {
        val session = call.adminAccountForPost() ?: return@post
        val parameters = call.formParameters() ?: return@post
        if (!call.checkSessionForm(session, parameters["csrf"])) return@post
        val flow = flowOf(parameters["flow"])
        if (!call.requireRecentAuth(session, "${AdminAccountPaths.TWO_FACTOR}?flow=${flow.query}&step=scan")) return@post
        when (val result = accounts.twoFactor.confirmEnrolment(session.user, parameters["code"].orEmpty(), Actor.Person(session.userId, session.sessionId), call.client())) {
            is TotpConfirmation.Enabled -> call.respondAuthPage(AuthPages.recoveryCodes(context(), result.recoveryCodes, session.user.username, flow, regenerated = false))
            is TotpConfirmation.Failed -> {
                val enrolment = accounts.twoFactor.beginEnrolment(session.user)
                val wrongCode = result.refused.refusal == AuthRefusal.WrongCode
                call.respondAuthPage(
                    AuthPages.twoFactorEnrol(
                        context(), session.session.csrfToken, enrolment, flow,
                        if (wrongCode) "That code didn’t match. Check your phone’s clock" else null, parameters["code"]?.take(6),
                        refusal = if (wrongCode) null else AuthPages.refusalBanner(result.refused, retryAt(result.refused.retryAfter)),
                    ),
                    statusOf(result.refused), retryAfter = result.refused.retryAfter,
                )
            }
        }
    }

    suspend fun ApplicationCall.reauthPage(session: AuthenticatedSession, next: String?, refused: Refused?) {
        val needsCode = accounts.signIn.reauthAsksForCode(session.userId)
        val passwordError = if (refused?.refusal == AuthRefusal.WrongPassword) AuthPages.fieldMessage(AuthRefusal.WrongPassword) else null
        val codeError = if (refused?.refusal == AuthRefusal.WrongCode) "That code didn’t work. Type the newest one" else null
        val banner = refused?.takeIf { passwordError == null && codeError == null }?.let { AuthPages.refusalBanner(it, retryAt(it.retryAfter)) }
        respondAuthPage(
            AuthPages.reauth(context(), session.session.csrfToken, session.user, needsCode, next, passwordError, codeError, banner, action = AdminAccountPaths.REAUTH, cancel = "/admin"),
            if (refused == null) HttpStatusCode.OK else statusOf(refused), retryAfter = refused?.retryAfter,
        )
    }

    get(AdminAccountPaths.REAUTH) {
        val session = call.requireAdminAccount() ?: return@get
        call.reauthPage(session, SignInService.safeNextPath(call.request.queryParameters["next"])?.takeIf(::isAdminNext), null)
    }

    post(AdminAccountPaths.REAUTH) {
        val session = call.adminAccountForPost() ?: return@post
        val parameters = call.formParameters() ?: return@post
        if (!call.checkSessionForm(session, parameters["csrf"])) return@post
        val next = SignInService.safeNextPath(parameters["next"])?.takeIf(::isAdminNext)
        val refused = accounts.signIn.reauthenticate(session, parameters["password"].orEmpty(), parameters["code"], call.client())
        if (refused == null) return@post call.respondSeeOther(next ?: "/admin")
        call.reauthPage(session, next, refused)
    }

    // ---- New server setup step 2 (§5): the first person's own account, the Owner ----

    get(AdminAccountPaths.FIRST_OWNER) {
        val session = call.requireAdminAccount() ?: return@get
        if (!accounts.enrolment.needsFirstOwner()) return@get call.respondSeeOther("/admin")
        call.respondAuthPage(AdminAccountPages.firstOwner(context(), session.session.csrfToken, null, null, emptyMap(), null, accounts.migratedWorkspaceId != null))
    }

    post(AdminAccountPaths.FIRST_OWNER) {
        val session = call.adminAccountForPost() ?: return@post
        val parameters = call.formParameters() ?: return@post
        if (!call.checkSessionForm(session, parameters["csrf"])) return@post
        val result = accounts.enrolment.createFirstOwner(
            session, parameters["username"].orEmpty(), parameters["displayName"].orEmpty(), parameters["password"].orEmpty(), parameters["confirm"].orEmpty(),
            call.client(), call.deviceName(),
        )
        when (result) {
            is EnrolmentResult.Created -> {
                // The person's own session, beside the admin cookie: step 3 (the server's name) is the Owner's.
                call.response.header(HttpHeaders.SetCookie, security.sessionCookieHeader(result.session.secret, AccountLimits.BROWSER_ABSOLUTE))
                call.respondSeeOther("/setup/server")
            }
            is EnrolmentResult.Failed -> {
                if (result.refusals.byField["form"] == AuthRefusal.NotFound) return@post call.respondSeeOther("/admin")
                call.respondAuthPage(
                    AdminAccountPages.firstOwner(
                        context(), session.session.csrfToken, parameters["displayName"], parameters["username"], fieldErrors(result.refusals),
                        formBanner(result.refusals, result.retryAfter), accounts.migratedWorkspaceId != null,
                    ),
                    statusOf(result.refusals), retryAfter = result.retryAfter,
                )
            }
            is EnrolmentResult.PendingApproval -> call.respondSeeOther("/admin")
        }
    }
}

/** True if [path] (a safe next path, possibly with a query) lies in the admin area. */
internal fun isAdminNext(path: String): Boolean = isAdminAreaPath(path.substringBefore('?').substringBefore('#'))

/**
 * The end of every sign-in (`/login`, `/login/2fa`, `/admin/login`, setup step 1): a person's session goes into the
 * session cookie and continues to [next] (default `/`); **the admin account's** goes into the `/admin`-scoped admin
 * cookie and continues to [next] only inside the admin area, else to the card that says it has no workspaces
 * (ui-admin-merged.md §6), or to `/admin` without a [next].
 */
internal suspend fun ApplicationCall.completeSignIn(security: ServerSecurity, session: NewSession, next: String?) {
    if (session.adminAccount) {
        response.header(HttpHeaders.SetCookie, security.adminCookieHeader(session.secret, AccountLimits.BROWSER_ABSOLUTE))
        respondSeeOther(
            when {
                next == null -> "/admin"
                isAdminNext(next) -> next
                else -> AdminAccountPaths.NO_WORKSPACES
            },
        )
        return
    }
    response.header(HttpHeaders.SetCookie, security.sessionCookieHeader(session.secret, AccountLimits.BROWSER_ABSOLUTE))
    respondSeeOther(next ?: "/")
}

/** The admin account's cards (M9.7, ui-admin-merged.md §4–§6). */
internal object AdminAccountPages {
    /** "The admin account is ready" (§4): the admin account and, when signed in here too, the person's own account. */
    fun ready(context: AuthPages.Context, admin: User, twoFactor: Boolean, person: User?, personRole: OrgRole?): AuthHtml = AuthPages.page(
        context, "admin-ready", "The admin account is ready", context.identity(AuthPages.ADMIN_OVERLINE),
        lede = textOf("Use it for /admin from now on. Its session lives only there, so your own account stays signed in."),
        statusIcon = statusIcon("check_circle", Tone.Ok),
        body = html {
            append(
                group(
                    "Runs the server",
                    items = listOf(
                        row(
                            leadIcon("admin_panel_settings"), textOf(admin.username),
                            textOf((if (twoFactor) "2FA on · " else "") + "Accounts, sign-up, backups, storage, logs · no pages, ever"), tall = true,
                        ),
                    ),
                ),
            )
            if (person != null) {
                val role = if (personRole == OrgRole.Owner) "keeps its workspaces and the Owner role" else "keeps its workspaces and roles"
                append(group("Your own account", items = listOf(row(leadIcon("person"), textOf(person.displayName), textOf("@${person.username} · $role"), tall = true))))
                if (personRole == OrgRole.Owner || personRole == OrgRole.Admin) {
                    append(note("As an ${if (personRole == OrgRole.Owner) "Owner" else "Admin"} you still manage people, groups, workspaces and settings at /admin, with your own account."))
                }
            }
        },
        actions = Actions(start = listOf(Action.Link("Back to Hiki", "/")), end = listOf(Action.Link("Continue as admin", "/admin", ButtonKind.Filled))),
    )

    /** Setup step 2 (§5): the first person's own account, which becomes the organization's Owner. No skip. */
    fun firstOwner(
        context: AuthPages.Context,
        csrf: String,
        displayName: String?,
        username: String?,
        errors: Map<String, String>,
        refusal: Html?,
        migratedWorkspace: Boolean,
    ): AuthHtml = AuthPages.page(
        context, "setup-2", "Your own account", context.identity("Setting up", if (context.named) context.serverName else "New Hiki server"),
        stepLabel = "Step 2 of 3",
        lede = html {
            text("For your own pages and workspaces. It becomes the ")
            element("b") { text("Owner") }
            text(" of the organization: people, groups, workspaces and settings.")
        },
        form = StepForm(AdminAccountPaths.FIRST_OWNER, csrf),
        body = html {
            if (refusal != null) append(refusal)
            if (migratedWorkspace) {
                append(AuthKit.banner(AuthKit.BannerKind.Info, "inventory_2", keepGap = true) { text("This server already holds a workspace. It becomes this account’s personal workspace.") })
            }
            append(accountFields(displayName, username, errors))
            append(newPassword(username, context.passwordMinLength, errors["password"], errors["confirm"]))
            append(note("Use a different password than the admin account’s."))
        },
        actions = Actions(end = listOf(Action.Submit("Continue"))),
    )

    /** The admin account opening the app (§6): it has no workspaces; sign out or go to administration. */
    fun noWorkspaces(context: AuthPages.Context, session: AuthenticatedSession): AuthHtml = AuthPages.page(
        context, "admin-no-workspaces", "The admin account has no workspaces", context.plainIdentity(),
        lede = textOf("It runs the server and signs in only at /admin. For pages, sign in with your own account."),
        statusIcon = statusIcon("admin_panel_settings"),
        form = StepForm(AdminAccountPaths.LOGOUT, session.session.csrfToken),
        body = group("Signed in as", items = listOf(row(leadIcon("admin_panel_settings"), textOf(session.user.username), textOf(AuthPages.ADMIN_OVERLINE)))),
        actions = Actions(
            start = listOf(Action.Submit("Sign out", ButtonKind.Text)),
            end = listOf(Action.Link("Go to administration", "/admin", ButtonKind.Filled)),
        ),
    )
}

class AdminAreaGateConfiguration {
    lateinit var security: ServerSecurity
}

/**
 * The admin area's two redirects before its pages (M9.7), for `GET` page requests under `/admin` (never its own
 * account pages, the sign-in, assets or posts):
 *
 * - **the admin account on a server without an Owner** (a new server between setup steps 1 and 2): every page goes to
 *   step 2, [AdminAccountPaths.FIRST_OWNER] (there is no state without an Owner to work in);
 * - **a person holding the server role** while no admin account exists, opening `/admin`: the transition card
 *   [AdminAccountPaths.TRANSITION], unless they chose "Not now" in this browser session.
 */
val AdminAreaGate = createApplicationPlugin("AdminAreaGate", ::AdminAreaGateConfiguration) {
    val security = pluginConfig.security
    onCall { call ->
        val accounts = security.accounts ?: return@onCall
        if (call.request.local.method != HttpMethod.Get) return@onCall
        val path = call.request.path()
        if (!isAdminAreaPath(path) || path.startsWith("/admin/account/") || path == AdminAccountPaths.LOGIN || path.startsWith("/admin/assets/")) return@onCall
        if (security.adminSession(call) != null) {
            if (accounts.enrolment.needsFirstOwner()) call.respondSeeOther(AdminAccountPaths.FIRST_OWNER)
            return@onCall
        }
        if (path != "/admin" && path != "/admin/") return@onCall
        if (call.request.cookies[AdminAccountPaths.TRANSITION_LATER_COOKIE] != null) return@onCall
        val person = security.personSession(call) ?: return@onCall
        if (person.user.isTransitionalServerAdmin && accounts.adminAccount() == null) call.respondSeeOther(AdminAccountPaths.TRANSITION)
    }
}
