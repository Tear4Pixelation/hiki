package io.hiki.server.accounts

import io.hiki.core.accounts.ImageRefusals
import io.hiki.server.ServerSecurity
import io.hiki.server.WebAppFiles
import io.hiki.server.accounts.AuthAssets.authAssetRoutes
import io.hiki.server.accounts.AuthPages.Flow
import io.hiki.server.crypto.constantTimeEquals
import io.hiki.server.crypto.hmacSha256
import io.hiki.server.images.ImageRules
import io.hiki.server.images.ImageUpload
import io.hiki.server.respondWebAppFile
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.Url
import io.ktor.http.encodeURLParameter
import io.ktor.http.hostWithPortIfSpecified
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.header
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlin.time.Duration

/**
 * The served identity pages of hosted mode (accounts.md §11.3 "HTML"; ui-login.md, approved): plain form posts with a
 * CSRF token, one step per page, 303 redirects between steps (errors re-render the same step with a 4xx status). The
 * pages are [AuthPages]; the one first-party script ([AuthAssets]) only enhances them.
 *
 * | Route | Signed in? | What it does |
 * |---|---|---|
 * | `GET /login` `?next=&login_hint=&m=` | no (else 303 `next`) | the form; `m` = `signedOut`, `ended` (a banner), `expired` (the "timed out" page), `passwordReset` (the "password changed" page) |
 * | `POST /login` | no | 303 `next` (cookie set), 303 `/login/2fa` (TOTP), or the form again: 401 [AuthRefusal.WrongCredentials], 403 disabled/pending, 429 + `Retry-After`, 503 busy |
 * | `GET /login/2fa` `?method=recovery` | challenge cookie | the code form (or 303 `/login?m=expired`) |
 * | `POST /login/2fa` | challenge cookie | 303 `next`, a "codes left" page (≤ 3 recovery codes), or 401 [AuthRefusal.WrongCode] / 303 `/login?m=expired` |
 * | `POST /logout` `next` | yes | revokes this session, 303 `/login?m=signedOut` (or `/login?next=`) |
 * | `GET/POST /reauth` `next` | yes | password (+ code); 303 `next`, else 401 / 429 |
 * | `GET /login/app` `?challenge&redirect&device[&state][&login_hint]` | any | 303 `/login/app?request=<id>`; 400 invalid request |
 * | `GET /login/app?request=<id>` | any | not signed in: 303 `/login?next=…`; signed in: the confirm page; 410 expired |
 * | `POST /login/app/confirm` `request`, `action` | yes | 303 to the app's callback (`code`/`state` or `error=access_denied`); 410 expired |
 * | `GET /login/app/done` `?result=approved\|cancelled&device=` | any | the outcome page the desktop app's loopback page sends the browser to |
 * | `GET /app-callback` | any | Android's App Link when the app didn't open: "Open Hiki" (or "cancelled" for `error=`) |
 * | `GET/POST /setup/{token}` | no | step 1: first admin (or an account's set-up link); 303 `/account/2fa?flow=setup` (`join`); 404 page for a used link |
 * | `GET /account/2fa?flow=setup\|join[&step=scan]` | yes | the 2FA offer (Set up now / Skip), the scan step |
 * | `GET/POST /setup/server` | admin | step 3: name, server image (multipart `icon`: the pixels the page's script prepared, deploy.md D1; `iconAction=remove`), sign-up, backups; 303 `/setup/done` |
 * | `GET /setup/done` | admin | "<name> is ready" and next steps |
 * | `GET/POST /invite/{token}` | no | new account; 303 `/account/2fa?flow=join`; 409 username taken; 404 invalid link |
 * | `GET/POST /signup` | no | open sign-up (404 when off); 303 `/account/2fa?flow=join`, or "Waiting for approval"; 429 per network |
 * | `GET /welcome` | yes | after joining: next steps |
 * | `GET/POST /reset/{token}` | no | new password; 303 `/login?m=passwordReset`; 404 invalid link |
 * | `GET /account` `?m=` | yes | password, 2FA, recovery codes, sessions, sign out |
 * | `GET/POST /account/password` | yes | change password (current + new); 303 `/account?m=passwordChanged` |
 * | `GET/POST /account/2fa` (`flow`, `code`) | yes, recent auth to enrol | the scan step, then the recovery codes (shown once) |
 * | `POST /account/2fa/disable`, `POST /account/recovery-codes` | yes, recent auth | turn off (303 `/account`); new codes (shown once) |
 * | `GET /account/sessions` → `/account`; `POST /account/sessions/{id}/revoke`, `POST /account/sessions/revoke-others` | yes | sessions |
 * | `GET /` | yes (else 303 `/login`) | the web app, or `/account` without it |
 * | `GET /_hiki/…` | any | the stylesheet, the one script, the fonts ([AuthAssets]) |
 *
 * "Recent auth" (A31 (55)): without a password entry in the last 10 minutes the page sends the browser to
 * `/reauth?next=<this page>` first.
 */
internal fun Route.accountRoutes(accounts: Accounts, security: ServerSecurity, webApp: WebAppFiles?) {
    val forms = FormTokens(accounts, security)
    val challengeCookie = if (security.secureCookies) "__Host-hiki_2fa" else "hiki_2fa"
    val host = Url(accounts.config.publicOrigin).hostWithPortIfSpecified

    with(AuthAssets) { authAssetRoutes() }
    serverIconRoutes(accounts, security)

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

    /** M9.7: the admin account's session goes into its `/admin` cookie ([completeSignIn]), a person's into the session cookie. */
    suspend fun ApplicationCall.signIn(session: NewSession, next: String?) = completeSignIn(security, session, next)

    /** Form parameters, or null (and a 415 page) for anything but a urlencoded form. */
    suspend fun ApplicationCall.formParameters(): Parameters? {
        if (!request.contentType().match(ContentType.Application.FormUrlEncoded)) {
            respondAuthPage(AuthPages.unsupportedForm(context()), HttpStatusCode.UnsupportedMediaType)
            return null
        }
        return receiveParameters()
    }

    /** The signed-in browser session, or a 303 to `/login?next=<this path>` (and null). */
    suspend fun ApplicationCall.requireSession(): AuthenticatedSession? {
        security.browserSession(this)?.let { return it }
        val here = request.local.uri
        respondSeeOther("/login?next=" + here.encodeURLParameter())
        return null
    }

    /** True if [session] posted its CSRF token; else a 403 page. */
    suspend fun ApplicationCall.checkSessionForm(session: AuthenticatedSession, presented: String?): Boolean {
        if (constantTimeEquals(presented.orEmpty().encodeToByteArray(), session.session.csrfToken.encodeToByteArray())) return true
        respondAuthPage(AuthPages.formExpired(context()), HttpStatusCode.Forbidden)
        return false
    }

    suspend fun ApplicationCall.checkSessionForm(session: AuthenticatedSession, parameters: Parameters): Boolean = checkSessionForm(session, parameters["csrf"])

    /** True if the pre-session form token matches; else a 403 page. */
    suspend fun ApplicationCall.checkPublicForm(parameters: Parameters): Boolean {
        if (forms.check(this, parameters["csrf"])) return true
        respondAuthPage(AuthPages.formExpired(context()), HttpStatusCode.Forbidden)
        return false
    }

    /** True if [session] entered its password in the last 10 minutes; else a 303 to `/reauth?next=<path>`. */
    suspend fun ApplicationCall.requireRecentAuth(session: AuthenticatedSession, returnTo: String): Boolean {
        if (accounts.sessions.hasRecentAuth(session)) return true
        respondSeeOther("/reauth?next=" + returnTo.encodeURLParameter())
        return false
    }

    suspend fun ApplicationCall.notFoundPage(returnTo: String? = null) = respondNotFoundPage(context(), security, returnTo)

    fun statusOf(refused: Refused): HttpStatusCode = when (refused.refusal) {
        AuthRefusal.RateLimited, AuthRefusal.SignupLimit -> HttpStatusCode.TooManyRequests
        AuthRefusal.Busy -> HttpStatusCode.ServiceUnavailable
        AuthRefusal.AccountDisabled, AuthRefusal.AccountPending, AuthRefusal.FormExpired, AuthRefusal.ReauthRequired -> HttpStatusCode.Forbidden
        AuthRefusal.LinkInvalid, AuthRefusal.NotFound, AuthRefusal.SignupClosed -> HttpStatusCode.NotFound
        AuthRefusal.UsernameTaken, AuthRefusal.LastAdmin, AuthRefusal.NotYourself, AuthRefusal.NotPossible -> HttpStatusCode.Conflict
        AuthRefusal.InvalidAppRequest, AuthRefusal.InvalidGrant -> HttpStatusCode.BadRequest
        AuthRefusal.WrongCredentials, AuthRefusal.WrongCode, AuthRefusal.WrongPassword, AuthRefusal.ChallengeExpired -> HttpStatusCode.Unauthorized
        else -> HttpStatusCode.UnprocessableEntity
    }

    fun statusOf(refusals: FieldRefusals): HttpStatusCode =
        refusals.byField["form"]?.let { statusOf(Refused(it)) } ?: refusals.byField["current"]?.let { statusOf(Refused(it)) } ?: refusals.byField["username"]?.takeIf { it == AuthRefusal.UsernameTaken }?.let { HttpStatusCode.Conflict }
            ?: HttpStatusCode.UnprocessableEntity

    /** Field errors as the pages word them (the `form` refusal becomes the banner). */
    fun fieldErrors(refusals: FieldRefusals): Map<String, String> = refusals.byField.filterKeys { it != "form" }.mapValues { AuthPages.fieldMessage(it.value, refusals.passwordMinLength) }

    fun formBanner(refusals: FieldRefusals, retryAfter: Duration?): Html? =
        refusals.byField["form"]?.let { AuthPages.refusalBanner(Refused(it, retryAfter), retryAt(retryAfter)) }

    fun flowOf(parameters: Parameters): Flow = when {
        parameters["flow"] == Flow.Setup.query || parameters["setup"] == "1" -> Flow.Setup
        parameters["flow"] == Flow.Join.query -> Flow.Join
        else -> Flow.Account
    }

    // ---- Sign-in ----

    suspend fun ApplicationCall.loginPage(username: String?, next: String?, notice: AuthPages.LoginNotice?, status: HttpStatusCode = HttpStatusCode.OK, retryAfter: Duration? = null) {
        respondAuthPage(
            AuthPages.login(
                context(), forms.issue(this), username, next, notice, accounts.enrolment.isSignupOpen(), appDeviceOf(accounts, next),
                connectingClient = oauthClientOf(accounts, next),
                // M9.7 (ui-admin-merged.md §6): signing in for the admin area shows its card.
                adminArea = next != null && isAdminNext(next),
            ),
            status, retryAfter = retryAfter,
        )
    }

    get("/login") {
        if (accounts.isSetupRequired()) return@get call.respondAuthPage(AuthPages.notSetUp(context()), HttpStatusCode.ServiceUnavailable)
        val next = SignInService.safeNextPath(call.request.queryParameters["next"])
        if (security.browserSession(call) != null) return@get call.respondSeeOther(next ?: "/")
        val hint = call.request.queryParameters["login_hint"]
        when (call.request.queryParameters["m"]) {
            "expired" -> call.respondAuthPage(AuthPages.signInTimedOut(context(), next))
            "passwordReset" -> call.respondAuthPage(AuthPages.passwordReset(context(), hint))
            "signedOut" -> call.loginPage(hint, next, AuthPages.LoginNotice.SignedOut)
            "ended" -> call.loginPage(hint, next, AuthPages.LoginNotice.SessionEnded)
            else -> call.loginPage(hint, next, null)
        }
    }

    post("/login") {
        val parameters = call.formParameters() ?: return@post
        if (accounts.isSetupRequired()) return@post call.respondAuthPage(AuthPages.notSetUp(context()), HttpStatusCode.ServiceUnavailable)
        if (!call.checkPublicForm(parameters)) return@post
        val username = parameters["username"].orEmpty()
        val next = SignInService.safeNextPath(parameters["next"])
        val knownDevice = call.request.cookies[security.knownDeviceCookieName]
        when (val result = accounts.signIn.signIn(username, parameters["password"].orEmpty(), call.client(), call.deviceName(), next, knownDevice = knownDevice)) {
            is SignInResult.SignedIn -> {
                call.response.header(HttpHeaders.SetCookie, security.knownDeviceCookieHeader(accounts.signIn.knownDeviceProof(result.user)))
                call.signIn(result.session, result.nextPath)
            }
            is SignInResult.SecondFactorRequired -> {
                call.response.header(
                    HttpHeaders.SetCookie,
                    "$challengeCookie=${result.challengeToken}; Path=/; Max-Age=${AccountLimits.CHALLENGE_LIFETIME.inWholeSeconds}; HttpOnly; SameSite=Strict" +
                        if (security.secureCookies) "; Secure" else "",
                )
                call.respondSeeOther("/login/2fa")
            }
            is SignInResult.Failed -> call.loginPage(
                username, next, AuthPages.LoginNotice.Refused(result.refused, retryAt(result.refused.retryAfter)),
                statusOf(result.refused), result.refused.retryAfter,
            )
        }
    }

    get("/login/2fa") {
        val token = call.request.cookies[challengeCookie]
        val user = token?.let { accounts.signIn.challengeUser(it) } ?: return@get call.respondSeeOther("/login?m=expired")
        val recovery = call.request.queryParameters["method"] == "recovery"
        call.respondAuthPage(AuthPages.secondFactor(context(), forms.issue(call), user, recovery, error = null, code = null, refusal = null))
    }

    post("/login/2fa") {
        val parameters = call.formParameters() ?: return@post
        if (!call.checkPublicForm(parameters)) return@post
        val token = call.request.cookies[challengeCookie] ?: return@post call.respondSeeOther("/login?m=expired")
        val clearChallenge = "$challengeCookie=; Path=/; Max-Age=0; HttpOnly; SameSite=Strict" + if (security.secureCookies) "; Secure" else ""
        val knownDevice = call.request.cookies[security.knownDeviceCookieName]
        when (val result = accounts.signIn.completeSecondFactor(token, parameters["code"].orEmpty(), call.client(), call.deviceName(), knownDevice)) {
            is SignInResult.SignedIn -> {
                call.response.header(HttpHeaders.SetCookie, clearChallenge)
                call.response.header(HttpHeaders.SetCookie, security.knownDeviceCookieHeader(accounts.signIn.knownDeviceProof(result.user)))
                val left = result.recoveryCodesLeft
                if (left != null && left <= 3 && !result.session.adminAccount) {
                    call.response.header(HttpHeaders.SetCookie, security.sessionCookieHeader(result.session.secret, AccountLimits.BROWSER_ABSOLUTE))
                    call.respondAuthPage(AuthPages.recoveryCodesLow(context(), result.session.csrfToken, left, result.nextPath ?: "/"))
                } else {
                    call.signIn(result.session, result.nextPath)
                }
            }
            is SignInResult.Failed -> if (result.refused.refusal == AuthRefusal.ChallengeExpired) {
                call.response.header(HttpHeaders.SetCookie, clearChallenge)
                call.respondSeeOther("/login?m=expired")
            } else {
                val user = accounts.signIn.challengeUser(token) ?: return@post call.respondSeeOther("/login?m=expired")
                val recovery = call.request.queryParameters["method"] == "recovery"
                val wrongCode = result.refused.refusal == AuthRefusal.WrongCode
                val error = if (!wrongCode) null else if (recovery) "That code didn’t work. Each code works once" else "That code didn’t work. Type the newest one"
                call.respondAuthPage(
                    AuthPages.secondFactor(
                        context(), forms.issue(call), user, recovery, error, parameters["code"]?.take(32),
                        refusal = if (wrongCode) null else AuthPages.refusalBanner(result.refused, retryAt(result.refused.retryAfter)),
                    ),
                    statusOf(result.refused), retryAfter = result.refused.retryAfter,
                )
            }
            is SignInResult.SecondFactorRequired -> call.respondSeeOther("/login/2fa")
        }
    }

    post("/logout") {
        val parameters = call.formParameters() ?: return@post
        val session = security.browserSession(call)
        if (session != null) {
            if (!call.checkSessionForm(session, parameters)) return@post
            accounts.sessions.revoke(session.sessionId, SessionEndReason.RevokedByUser, Actor.Person(session.userId, session.sessionId), session.sessionId)
        }
        call.response.header(HttpHeaders.SetCookie, security.sessionCookieHeader("", Duration.ZERO))
        val next = SignInService.safeNextPath(parameters["next"])
        call.respondSeeOther(if (next != null) "/login?next=" + next.encodeURLParameter() else "/login?m=signedOut")
    }

    suspend fun ApplicationCall.reauthPage(session: AuthenticatedSession, next: String?, refused: Refused?) {
        val needsCode = accounts.twoFactor.status(session.userId).enabled
        val passwordError = if (refused?.refusal == AuthRefusal.WrongPassword) AuthPages.fieldMessage(AuthRefusal.WrongPassword) else null
        val codeError = if (refused?.refusal == AuthRefusal.WrongCode) "That code didn’t work. Type the newest one" else null
        val banner = refused?.takeIf { passwordError == null && codeError == null }?.let { AuthPages.refusalBanner(it, retryAt(it.retryAfter)) }
        respondAuthPage(
            AuthPages.reauth(context(), session.session.csrfToken, session.user, needsCode, next, passwordError, codeError, banner),
            if (refused == null) HttpStatusCode.OK else statusOf(refused), retryAfter = refused?.retryAfter,
        )
    }

    get("/reauth") {
        val session = call.requireSession() ?: return@get
        call.reauthPage(session, SignInService.safeNextPath(call.request.queryParameters["next"]), null)
    }

    post("/reauth") {
        val parameters = call.formParameters() ?: return@post
        val session = call.requireSession() ?: return@post
        if (!call.checkSessionForm(session, parameters)) return@post
        val next = SignInService.safeNextPath(parameters["next"])
        val refused = accounts.signIn.reauthenticate(session, parameters["password"].orEmpty(), parameters["code"], call.client())
        if (refused == null) return@post call.respondSeeOther(next ?: "/account")
        call.reauthPage(session, next, refused)
    }

    // ---- App sign-in (A36) ----

    get("/login/app") {
        val query = call.request.queryParameters
        val requestId = query["request"]
        if (requestId == null) {
            return@get when (val opening = accounts.appSignIn.open(query["challenge"], query["redirect"], query["device"], query["state"], query["login_hint"], call.client())) {
                is AppRequestOpening.Opened -> call.respondSeeOther("/login/app?request=${opening.request.id}")
                AppRequestOpening.Invalid -> call.respondAuthPage(AuthPages.appInvalid(context()), HttpStatusCode.BadRequest)
                is AppRequestOpening.Failed -> call.respondAuthPage(
                    AuthPages.tooManyAttempts(context(), opening.refused, retryAt(opening.refused.retryAfter)), statusOf(opening.refused), retryAfter = opening.refused.retryAfter,
                )
            }
        }
        val request = accounts.appSignIn.request(requestId) ?: return@get call.respondAuthPage(AuthPages.appExpired(context()), HttpStatusCode.Gone)
        val session = security.browserSession(call)
        if (session == null) {
            val hint = request.loginHint?.let { "&login_hint=" + it.encodeURLParameter() } ?: ""
            return@get call.respondSeeOther("/login?next=" + "/login/app?request=${request.id}".encodeURLParameter() + hint)
        }
        call.respondAuthPage(
            AuthPages.appConfirm(context(), session.session.csrfToken, session.user, request, accounts.clock.now()),
            formActionSource = accounts.appSignIn.formActionSource(request),
        )
    }

    post("/login/app/confirm") {
        val parameters = call.formParameters() ?: return@post
        val session = call.requireSession() ?: return@post
        if (!call.checkSessionForm(session, parameters)) return@post
        val requestId = parameters["request"].orEmpty()
        val redirect = if (parameters["action"] == "approve") accounts.appSignIn.approve(requestId, session) else accounts.appSignIn.cancel(requestId)
        when (redirect) {
            is AppRedirect.To -> call.respondSeeOther(redirect.url)
            AppRedirect.Expired -> call.respondAuthPage(AuthPages.appExpired(context()), HttpStatusCode.Gone)
        }
    }

    /** The outcome page the desktop app's loopback callback sends the browser to (the device name is only shown, escaped). */
    get("/login/app/done") {
        val device = call.request.queryParameters["device"]?.trim()?.takeIf { it.isNotEmpty() && it.length <= DeviceNames.MAX_LENGTH && it.none(Char::isISOControl) }
        when (call.request.queryParameters["result"]) {
            "approved" -> call.respondAuthPage(AuthPages.appApproved(context(), device, openUrl = null))
            "cancelled" -> call.respondAuthPage(AuthPages.appCancelled(context(), device))
            else -> call.notFoundPage()
        }
    }

    /** Android: the App Link didn't open the app, so the browser loaded the callback here; "Open Hiki" tries again. */
    get(AppSignInService.APP_LINK_PATH) {
        val query = call.request.queryParameters
        when {
            query["error"] != null -> call.respondAuthPage(AuthPages.appCancelled(context(), null))
            query["code"] != null -> call.respondAuthPage(AuthPages.appApproved(context(), null, openUrl = call.request.local.uri))
            else -> call.notFoundPage()
        }
    }

    // ---- Setup (A12) ----

    suspend fun ApplicationCall.setupServerPage(
        session: AuthenticatedSession,
        nameValue: String?,
        nameError: String?,
        iconError: String?,
        refusal: Html?,
        status: HttpStatusCode = HttpStatusCode.OK,
    ) {
        val page = AuthPages.setupServer(
            context(), session.session.csrfToken, accounts.config.publicOrigin, accounts.admin.identitySettings(), nameValue, nameError,
            AuthPages.IconState(accounts.serverIcon?.current()?.url, iconError), refusal,
        )
        respondAuthPage(page, status)
    }

    /** M9.7: setup step 3 and its done page are the Owner's (Owners set the server's name), or a transitional server admin's. */
    suspend fun mayNameServer(session: AuthenticatedSession): Boolean = when (val viewer = AdminViewers.of(accounts, session)) {
        is AdminViewer.OrganizationAdministrator -> viewer.isOwner
        is AdminViewer.TransitionalServerAdmin -> true
        else -> false
    }

    get("/setup/server") {
        val session = call.requireSession() ?: return@get
        if (!mayNameServer(session)) return@get call.notFoundPage(call.returnPath)
        call.setupServerPage(session, null, null, null, null)
    }

    post("/setup/server") {
        val session = call.requireSession() ?: return@post
        if (!mayNameServer(session)) return@post call.notFoundPage()
        val form = if (call.request.contentType().match(ContentType.MultiPart.FormData)) {
            call.receiveIconForm()
        } else {
            IconForm(call.formParameters()?.entries()?.associate { it.key to it.value.first() } ?: return@post, null, 0)
        }
        if (!call.checkSessionForm(session, form.fields["csrf"])) return@post
        val actor = Actor.Person(session.userId, session.sessionId)
        val store = accounts.serverIcon
        if (form.fields["iconAction"] == "remove") {
            store?.remove()
            accounts.auditIconChange(actor, null, call.client())
            return@post call.respondSeeOther("/setup/server")
        }
        val nameValue = form.fields["serverName"].orEmpty()
        if (form.file != null || form.fileSize > 0) {
            val upload = when {
                store == null -> ImageUpload.Refused(ImageRefusals.UNDECODABLE) // no image store (Accounts made without startup)
                form.fileSize > ImageRules.MAX_BYTES -> ImageUpload.Refused(ImageRefusals.TOO_LARGE, form.fileSize)
                else -> store.save(form.file ?: ByteArray(0))
            }
            when (upload) {
                is ImageUpload.Accepted -> accounts.auditIconChange(actor, upload.hash, call.client())
                is ImageUpload.Refused -> return@post call.setupServerPage(session, nameValue, null, iconRefusalMessage(upload, form.fileSize), null, HttpStatusCode.UnprocessableEntity)
            }
        }
        val result = accounts.admin.updateSettings(
            actor, serverName = nameValue, signupOpen = form.fields["signupOpen"] == "true", dailyBackups = form.fields["dailyBackups"] == "true",
        )
        when (result) {
            is AdminResult.Done -> call.respondSeeOther("/setup/done")
            is AdminResult.Failed -> call.setupServerPage(
                session, nameValue, result.refusals.byField["serverName"]?.let(AuthPages::fieldMessage), null,
                result.refusals.byField["form"]?.let { AuthPages.refusalBanner(Refused(it), null) }, HttpStatusCode.UnprocessableEntity,
            )
        }
    }

    get("/setup/done") {
        val session = call.requireSession() ?: return@get
        if (!mayNameServer(session)) return@get call.notFoundPage(call.returnPath)
        call.respondAuthPage(AuthPages.setupDone(context(), session.user.username, accounts.admin.identitySettings().dailyBackups, accounts.upgradedFromLocal))
    }

    get("/setup/{token}") {
        val token = call.parameters["token"].orEmpty()
        val view = accounts.enrolment.setupView(token) ?: return@get call.respondAuthPage(AuthPages.setupLinkUsed(context()), HttpStatusCode.NotFound)
        call.respondAuthPage(AuthPages.setup(context(), forms.issue(call), token, view, null, null, emptyMap(), null))
    }

    post("/setup/{token}") {
        val token = call.parameters["token"].orEmpty()
        val parameters = call.formParameters() ?: return@post
        if (!call.checkPublicForm(parameters)) return@post
        val result = accounts.enrolment.completeSetup(
            token, parameters["username"], parameters["displayName"].orEmpty(), parameters["password"].orEmpty(), parameters["confirm"].orEmpty(),
            call.client(), call.deviceName(),
        )
        when (result) {
            is EnrolmentResult.Created -> if (result.session.adminAccount) {
                // M9.7: the admin account (setup step 1, or the transition from a CLI link): its 2FA offer, under /admin.
                val flow = if (result.user.isAdminAccount && accounts.enrolment.needsFirstOwner()) Flow.AdminSetup else Flow.AdminTransition
                call.response.header(HttpHeaders.SetCookie, security.adminCookieHeader(result.session.secret, AccountLimits.BROWSER_ABSOLUTE))
                call.respondSeeOther("${flow.twoFactorPath}?flow=${flow.query}")
            } else {
                call.signIn(result.session, "/account/2fa?flow=join")
            }
            is EnrolmentResult.Failed -> {
                val view = accounts.enrolment.setupView(token)
                if (view == null || result.refusals.byField["form"] == AuthRefusal.LinkInvalid) {
                    return@post call.respondAuthPage(AuthPages.setupLinkUsed(context()), HttpStatusCode.NotFound)
                }
                call.respondAuthPage(
                    AuthPages.setup(context(), forms.issue(call), token, view, parameters["displayName"], parameters["username"], fieldErrors(result.refusals), formBanner(result.refusals, result.retryAfter)),
                    statusOf(result.refusals), retryAfter = result.retryAfter,
                )
            }
            is EnrolmentResult.PendingApproval -> call.notFoundPage()
        }
    }

    // ---- Invites, sign-up, reset (A5, A6) ----

    get("/invite/{token}") {
        val token = call.parameters["token"].orEmpty()
        val view = accounts.enrolment.inviteView(token) ?: return@get call.respondAuthPage(AuthPages.inviteInvalid(context()), HttpStatusCode.NotFound)
        call.respondAuthPage(AuthPages.invite(context(), forms.issue(call), token, view, null, null, emptyMap(), null))
    }

    post("/invite/{token}") {
        val token = call.parameters["token"].orEmpty()
        val parameters = call.formParameters() ?: return@post
        if (!call.checkPublicForm(parameters)) return@post
        val result = accounts.enrolment.acceptInvite(
            token, parameters["username"].orEmpty(), parameters["displayName"].orEmpty(), parameters["password"].orEmpty(), parameters["confirm"].orEmpty(),
            call.client(), call.deviceName(),
        )
        when (result) {
            is EnrolmentResult.Created -> call.signIn(result.session, "/account/2fa?flow=join")
            is EnrolmentResult.Failed -> {
                val view = accounts.enrolment.inviteView(token)
                if (view == null || result.refusals.byField["form"] == AuthRefusal.LinkInvalid) {
                    return@post call.respondAuthPage(AuthPages.inviteInvalid(context()), HttpStatusCode.NotFound)
                }
                call.respondAuthPage(
                    AuthPages.invite(context(), forms.issue(call), token, view, parameters["displayName"], parameters["username"], fieldErrors(result.refusals), formBanner(result.refusals, result.retryAfter)),
                    statusOf(result.refusals), retryAfter = result.retryAfter,
                )
            }
            is EnrolmentResult.PendingApproval -> call.notFoundPage()
        }
    }

    get("/signup") {
        if (!accounts.enrolment.isSignupOpen()) return@get call.notFoundPage()
        val approval = accounts.admin.signupSettings().approval
        call.respondAuthPage(AuthPages.signup(context(), forms.issue(call), approval, null, null, emptyMap(), null, limited = false))
    }

    post("/signup") {
        val parameters = call.formParameters() ?: return@post
        if (!accounts.enrolment.isSignupOpen()) return@post call.notFoundPage()
        if (!call.checkPublicForm(parameters)) return@post
        val result = accounts.enrolment.signUp(
            parameters["username"].orEmpty(), parameters["displayName"].orEmpty(), parameters["password"].orEmpty(), parameters["confirm"].orEmpty(),
            call.client(), call.deviceName(),
        )
        when (result) {
            is EnrolmentResult.Created -> call.signIn(result.session, "/account/2fa?flow=join")
            is EnrolmentResult.PendingApproval -> call.respondAuthPage(AuthPages.signupPending(context(), result.user.username))
            is EnrolmentResult.Failed -> {
                if (result.refusals.byField["form"] == AuthRefusal.SignupClosed) return@post call.notFoundPage()
                call.respondAuthPage(
                    AuthPages.signup(
                        context(), forms.issue(call), accounts.admin.signupSettings().approval, parameters["displayName"], parameters["username"],
                        fieldErrors(result.refusals), formBanner(result.refusals, result.retryAfter), limited = result.refusals.byField["form"] == AuthRefusal.SignupLimit,
                    ),
                    statusOf(result.refusals), retryAfter = result.retryAfter,
                )
            }
        }
    }

    get("/welcome") {
        val session = call.requireSession() ?: return@get
        call.respondAuthPage(AuthPages.welcome(context(), session.user))
    }

    get("/reset/{token}") {
        val token = call.parameters["token"].orEmpty()
        val view = accounts.enrolment.resetView(token) ?: return@get call.respondAuthPage(AuthPages.resetInvalid(context()), HttpStatusCode.NotFound)
        call.respondAuthPage(AuthPages.reset(context(), forms.issue(call), token, view, emptyMap(), null))
    }

    post("/reset/{token}") {
        val token = call.parameters["token"].orEmpty()
        val parameters = call.formParameters() ?: return@post
        if (!call.checkPublicForm(parameters)) return@post
        when (val result = accounts.enrolment.completeReset(token, parameters["password"].orEmpty(), parameters["confirm"].orEmpty(), call.client())) {
            is ResetResult.Done -> call.respondSeeOther("/login?m=passwordReset&login_hint=" + result.user.username.encodeURLParameter())
            is ResetResult.Failed -> {
                val view = accounts.enrolment.resetView(token)
                if (view == null || result.refusals.byField["form"] == AuthRefusal.LinkInvalid) {
                    return@post call.respondAuthPage(AuthPages.resetInvalid(context()), HttpStatusCode.NotFound)
                }
                call.respondAuthPage(
                    AuthPages.reset(context(), forms.issue(call), token, view, fieldErrors(result.refusals), formBanner(result.refusals, result.retryAfter)),
                    statusOf(result.refusals), retryAfter = result.retryAfter,
                )
            }
        }
    }

    // ---- The account (own security settings) ----

    get("/account") {
        val session = call.requireSession() ?: return@get
        val notice = when (call.request.queryParameters["m"]) {
            "passwordChanged" -> AuthPages.AccountNotice.PasswordChanged
            "signedOutOthers" -> AuthPages.AccountNotice.SignedOutOthers
            "sessionSignedOut" -> AuthPages.AccountNotice.SessionSignedOut
            "twoFactorOff" -> AuthPages.AccountNotice.TwoFactorOff
            else -> null
        }
        call.respondAuthPage(
            AuthPages.account(
                context(), session.session.csrfToken, session.user, accounts.twoFactor.status(session.userId),
                accounts.sessions.listFor(session.userId, session.sessionId), notice, accounts.clock.now(),
                canDeleteSelf = GuestPages.guestFacts(accounts, session.userId) != null,
            ),
        )
    }

    // guest-accounts.md ★Q9: a guest account deletes itself (Confirm it's you first).
    get("/account/delete") {
        val session = call.requireSession() ?: return@get
        GuestPages.guestFacts(accounts, session.userId) ?: return@get call.notFoundPage()
        if (!call.requireRecentAuth(session, "/account/delete")) return@get
        call.respondAuthPage(AuthPages.deleteOwnAccount(context(), session.session.csrfToken, session.user, null))
    }

    post("/account/delete") {
        val parameters = call.formParameters() ?: return@post
        val session = call.requireSession() ?: return@post
        if (!call.checkSessionForm(session, parameters)) return@post
        GuestPages.guestFacts(accounts, session.userId) ?: return@post call.notFoundPage()
        if (!call.requireRecentAuth(session, "/account/delete")) return@post
        val deleted = GuestPages.deleteOwnAccount(accounts, session.userId, eraseName = parameters["eraseName"] == "on", Actor.Person(session.userId, session.sessionId))
        if (!deleted) {
            val refusal = AuthKit.banner(AuthKit.BannerKind.Error, "error", first = true) { text(GuestPages.NOT_POSSIBLE) }
            return@post call.respondAuthPage(AuthPages.deleteOwnAccount(context(), session.session.csrfToken, session.user, refusal), HttpStatusCode.Conflict)
        }
        call.respondSeeOther("/login")
    }

    get("/account/password") {
        val session = call.requireSession() ?: return@get
        call.respondAuthPage(AuthPages.password(context(), session.session.csrfToken, session.user, emptyMap(), null))
    }

    post("/account/password") {
        val parameters = call.formParameters() ?: return@post
        val session = call.requireSession() ?: return@post
        if (!call.checkSessionForm(session, parameters)) return@post
        val result = accounts.signIn.changePassword(
            session, parameters["current"].orEmpty(), parameters["password"].orEmpty(), parameters["confirm"].orEmpty(), call.client(),
        )
        when (result) {
            is PasswordChangeResult.Changed -> call.respondSeeOther("/account?m=passwordChanged")
            is PasswordChangeResult.Failed -> call.respondAuthPage(
                AuthPages.password(context(), session.session.csrfToken, session.user, fieldErrors(result.refusals), formBanner(result.refusals, result.retryAfter)),
                statusOf(result.refusals), retryAfter = result.retryAfter,
            )
        }
    }

    get("/account/2fa") {
        val session = call.requireSession() ?: return@get
        val flow = flowOf(call.request.queryParameters)
        val status = accounts.twoFactor.status(session.userId)
        if (status.enabled) return@get call.respondSeeOther(flow.continuePath)
        val scan = flow == Flow.Account || call.request.queryParameters["step"] == "scan"
        if (!scan) return@get call.respondAuthPage(AuthPages.twoFactorOffer(context(), flow))
        if (!call.requireRecentAuth(session, call.request.local.uri)) return@get
        val enrolment = accounts.twoFactor.beginEnrolment(session.user)
        call.respondAuthPage(AuthPages.twoFactorEnrol(context(), session.session.csrfToken, enrolment, flow, null, null))
    }

    post("/account/2fa") {
        val parameters = call.formParameters() ?: return@post
        val session = call.requireSession() ?: return@post
        if (!call.checkSessionForm(session, parameters)) return@post
        val flow = flowOf(parameters)
        if (!call.requireRecentAuth(session, "/account/2fa?flow=${flow.query}&step=scan")) return@post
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

    post("/account/2fa/disable") {
        val parameters = call.formParameters() ?: return@post
        val session = call.requireSession() ?: return@post
        if (!call.checkSessionForm(session, parameters)) return@post
        if (!call.requireRecentAuth(session, "/account")) return@post
        accounts.twoFactor.disable(session.userId, Actor.Person(session.userId, session.sessionId))
        call.respondSeeOther("/account?m=twoFactorOff")
    }

    post("/account/recovery-codes") {
        val parameters = call.formParameters() ?: return@post
        val session = call.requireSession() ?: return@post
        if (!call.checkSessionForm(session, parameters)) return@post
        if (!call.requireRecentAuth(session, "/account")) return@post
        val codes = accounts.twoFactor.regenerateRecoveryCodes(session.userId, Actor.Person(session.userId, session.sessionId))
            ?: return@post call.respondSeeOther("/account/2fa")
        call.respondAuthPage(AuthPages.recoveryCodes(context(), codes, session.user.username, Flow.Account, regenerated = true))
    }

    get("/account/sessions") {
        call.requireSession() ?: return@get
        call.respondSeeOther("/account")
    }

    post("/account/sessions/revoke-others") {
        val parameters = call.formParameters() ?: return@post
        val session = call.requireSession() ?: return@post
        if (!call.checkSessionForm(session, parameters)) return@post
        accounts.sessions.revokeAllOf(session.userId, SessionEndReason.RevokedByUser, Actor.Person(session.userId, session.sessionId), session.sessionId, session.sessionId)
        call.respondSeeOther("/account?m=signedOutOthers")
    }

    post("/account/sessions/{id}/revoke") {
        val parameters = call.formParameters() ?: return@post
        val session = call.requireSession() ?: return@post
        if (!call.checkSessionForm(session, parameters)) return@post
        val target = accounts.sessions.liveSessionOf(session.userId, call.parameters["id"].orEmpty()) ?: return@post call.notFoundPage()
        accounts.sessions.revoke(target.sessionId, SessionEndReason.RevokedByUser, Actor.Person(session.userId, session.sessionId), session.sessionId)
        call.respondSeeOther("/account?m=sessionSignedOut")
    }

    get("/") {
        if (accounts.isSetupRequired()) return@get call.respondAuthPage(AuthPages.notSetUp(context()), HttpStatusCode.ServiceUnavailable)
        security.browserSession(call) ?: return@get call.respondSeeOther("/login")
        val index = webApp?.index()
        if (webApp != null && index != null) call.respondWebAppFile(webApp, index) else call.respondSeeOther("/account")
    }
}

/** "Hiki on jan-thinkpad" for `/login`'s lede when [next] continues an app sign-in, else null. */
private suspend fun appDeviceOf(accounts: Accounts, next: String?): String? {
    if (next == null || !next.startsWith("/login/app?request=")) return null
    val request = accounts.appSignIn.request(next.removePrefix("/login/app?request=")) ?: return null
    return DeviceNames.appLabel(request.deviceName)
}

/** The client's name for `/login`'s lede when [next] continues an OAuth consent (ui-oauth.md screen 3), else null. */
private suspend fun oauthClientOf(accounts: Accounts, next: String?): String? {
    if (next == null || !next.startsWith("$AUTHORIZE_PATH?request=")) return null
    return accounts.oauth.request(next.removePrefix("$AUTHORIZE_PATH?request=").substringBefore('&'))?.client?.name
}

/**
 * CSRF tokens of the forms used before a session exists (`/login`, `/login/2fa`, `/setup`, `/invite`, `/signup`,
 * `/reset`): a random value in an HttpOnly, `SameSite=Strict` cookie (`__Host-hiki_form` over https), and in the form
 * `HMAC(form key, value)`. A cross-site page can neither read the cookie nor compute the field; login CSRF (signing a
 * victim into the attacker's account) is refused even where a browser omits `Origin`.
 */
internal class FormTokens(private val accounts: Accounts, private val security: ServerSecurity) {
    private val cookieName = if (security.secureCookies) "__Host-hiki_form" else "hiki_form"

    /** The token for a form on this response; sets the cookie if the request has none. */
    fun issue(call: ApplicationCall): String {
        val value = call.request.cookies[cookieName]?.takeIf { it.length in 32..64 } ?: newSecret().also { fresh ->
            call.response.header(
                HttpHeaders.SetCookie,
                "$cookieName=$fresh; Path=/; Max-Age=86400; HttpOnly; SameSite=Strict" + if (security.secureCookies) "; Secure" else "",
            )
        }
        return tokenFor(value)
    }

    fun check(call: ApplicationCall, presented: String?): Boolean {
        val value = call.request.cookies[cookieName] ?: return false
        if (presented == null) return false
        return constantTimeEquals(tokenFor(value).encodeToByteArray(), presented.encodeToByteArray())
    }

    private fun tokenFor(value: String): String = base64Url.encode(hmacSha256(accounts.keys.formTokens, value.encodeToByteArray()))
}
