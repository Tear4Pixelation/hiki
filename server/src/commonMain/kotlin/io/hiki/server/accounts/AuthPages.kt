package io.hiki.server.accounts

import io.hiki.server.accounts.AuthKit.BannerKind
import io.hiki.server.accounts.AuthKit.ButtonKind
import io.hiki.server.accounts.AuthKit.Identity
import io.hiki.server.accounts.AuthKit.Tone
import io.hiki.server.accounts.AuthKit.accountFields
import io.hiki.server.accounts.AuthKit.accountGroup
import io.hiki.server.accounts.AuthKit.banner
import io.hiki.server.accounts.AuthKit.button
import io.hiki.server.accounts.AuthKit.copyRow
import io.hiki.server.accounts.AuthKit.group
import io.hiki.server.accounts.AuthKit.icon
import io.hiki.server.accounts.AuthKit.identityBlock
import io.hiki.server.accounts.AuthKit.info
import io.hiki.server.accounts.AuthKit.leadIcon
import io.hiki.server.accounts.AuthKit.linkButton
import io.hiki.server.accounts.AuthKit.newPassword
import io.hiki.server.accounts.AuthKit.note
import io.hiki.server.accounts.AuthKit.passwordField
import io.hiki.server.accounts.AuthKit.row
import io.hiki.server.accounts.AuthKit.serverAvatar
import io.hiki.server.accounts.AuthKit.statusIcon
import io.hiki.server.accounts.AuthKit.switchRow
import io.hiki.server.accounts.AuthKit.textField
import io.hiki.server.accounts.AuthKit.textOf
import io.ktor.http.encodeURLParameter
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * The served identity pages (ui-login.md, approved revision 11; reference `Protiki/login/login.html`): setup, sign-in,
 * second step, re-authentication, invite, sign-up, reset, `/account`, `/login/app` and the generic 404. Each function
 * returns a whole page as [AuthHtml]; the routes ([accountRoutes]) keep the contract of M8.4a:
 *
 * - every form posts `csrf` (the session's token, or the pre-session form token);
 * - sign-in fields `username`, `password`, `next`; second step `code`; re-auth `password`, `code`, `next`;
 * - enrolment fields `username`, `displayName`, `password`, `confirm`;
 * - password change `current`, `password`, `confirm`; app confirm `request`, `action` (`approve` | `cancel`);
 * - setup step 3 `serverName`, `signupOpen`, `dailyBackups`, and the server image `icon` (the pixels hiki.js prepared from the chosen file and its square, deploy.md D1).
 *
 * Identity pages carry **no workspace data** (OutgoingPathsTest): names of accounts, sessions and the server only.
 */
internal object AuthPages {
    fun escape(text: String): String = buildString(text.length) { HtmlBuilder.appendEscaped(this, text) }

    /** What every page knows about the server: its name (null until setup step 3 names it), host and image. */
    /** [passwordMinLength]: people's minimum password length (the server setting), for the new-password fields' hint and `minlength`. */
    class Context(val serverName: String, val named: Boolean, val host: String, val iconUrl: String?, val passwordMinLength: Int = PasswordPolicy.DEFAULT_MIN_LENGTH) {
        /** The minimum for a new password of the admin account ([adminAccount]) or a person's. */
        fun passwordMinLengthFor(adminAccount: Boolean): Int = PasswordPolicy.minLengthFor(adminAccount, passwordMinLength)

        fun identity(overline: String, name: String = serverName): Identity = Identity(overline, name, host, iconUrl.takeIf { name == serverName })

        /** "Server · Hiki" before the server has a name, else "Server · <name>". */
        fun plainIdentity(overline: String = "Server"): Identity = identity(overline, if (named) serverName else "Hiki")
    }

    // ---- The page frame ----

    /** A step's action row: rendered at the end of the form, and again in the phone's pinned bottom column. */
    sealed interface Action {
        data class Submit(
            val label: String,
            val kind: ButtonKind = ButtonKind.Filled,
            val name: String? = null,
            val value: String? = null,
            val form: String? = null,
            val disabled: Boolean = false,
            val noValidate: Boolean = false,
        ) : Action

        data class Link(val label: String, val href: String, val kind: ButtonKind = ButtonKind.Text) : Action
    }

    class Actions(val start: List<Action> = emptyList(), val end: List<Action> = emptyList())

    private fun renderAction(action: Action, inColumn: Boolean): Html = when (action) {
        is Action.Submit -> button(
            action.label, action.kind, name = action.name, value = action.value, form = action.form ?: if (inColumn) STEP_FORM else null,
            disabled = action.disabled, noValidate = action.noValidate,
        )
        is Action.Link -> linkButton(action.label, action.href, action.kind)
    }

    private fun actionRow(actions: Actions, cssClass: String, inColumn: Boolean): Html = html {
        element("div", "class" to "form-actions $cssClass") {
            actions.start.forEach { append(renderAction(it, inColumn)) }
            element("span", "class" to "grow")
            actions.end.forEach { append(renderAction(it, inColumn)) }
        }
    }

    /** The step's form: `post` (or `get` for the recovery codes' Continue), with hidden fields and the CSRF token. */
    class StepForm(
        val action: String,
        val csrf: String?,
        val hidden: List<Pair<String, String?>> = emptyList(),
        val method: String = "post",
        val multipart: Boolean = false,
        val noValidate: Boolean = true,
    )

    const val STEP_FORM = "stepform"

    /** How long a "Returning to …" page shows before it goes on to the app (its `refresh`). */
    const val RETURN_DELAY_SECONDS = 1

    /**
     * One page (the mockup's `page()`): the card's left zone (step label, title, intro; the server identity at the
     * bottom) and right zone (status icon, banners, groups, notes, actions), the identity again below the card (medium)
     * and in the phone's pinned bottom column with the action row. [step] names the step for the motion: the same step
     * coming back (an error) doesn't move.
     */
    fun page(
        context: Context,
        step: String,
        title: String,
        identity: Identity?,
        stepLabel: String? = null,
        lede: Html? = null,
        statusIcon: Html? = null,
        form: StepForm? = null,
        body: Html = Html.EMPTY,
        actions: Actions? = null,
        hiddenForms: List<Pair<String, StepForm>> = emptyList(),
        allowBlobImages: Boolean = false,
        refreshTo: String? = null,
    ): AuthHtml {
        val identityHtml = identity?.let { html { identityBlock(it) } }
        val main = html {
            if (statusIcon != null) append(statusIcon)
            append(body)
            if (actions != null) append(actionRow(actions, "step-actions", inColumn = false))
        }
        val document = html {
            append(Html.trusted("<!doctype html>"))
            element("html", "lang" to "en") {
                element("head") {
                    void("meta", "charset" to "utf-8")
                    void("meta", "name" to "viewport", "content" to "width=device-width,initial-scale=1,interactive-widget=resizes-content")
                    void("meta", "name" to "referrer", "content" to "same-origin")
                    // M9.8: a page that returns to an app on its own (works without script; the page links there too).
                    if (refreshTo != null) void("meta", "http-equiv" to "refresh", "content" to "$RETURN_DELAY_SECONDS;url=$refreshTo")
                    element("title") { text("$title · ${context.serverName}") }
                    void("link", "rel" to "stylesheet", "href" to AuthAssets.stylesheet.path)
                }
                element("body", "data-idbox" to "on") {
                    element("div", "class" to "vp") {
                        element("div", "class" to "fs", "data-step" to step) {
                            element("div", "class" to "zcard") {
                                element("header", "class" to "zone zl") {
                                    element("div", "class" to "col lcol") {
                                        element("div", "class" to "hblock") {
                                            if (stepLabel != null) element("div", "class" to "step") { text(stepLabel) }
                                            element("h1", "class" to "ttl") { text(title) }
                                            if (lede != null) element("p", "class" to "lede") { append(lede) }
                                        }
                                        if (identityHtml != null) element("div", "class" to "idwrap") { append(identityHtml) }
                                    }
                                }
                                element("main", "class" to "zone zr") {
                                    element("div", "class" to "col rcol") {
                                        if (form != null) {
                                            element(
                                                "form", "id" to STEP_FORM, "method" to form.method, "action" to form.action,
                                                "enctype" to if (form.multipart) "multipart/form-data" else null, "novalidate" to form.noValidate,
                                            ) {
                                                append(main)
                                                // After the content, so the first group stays `:first-child` (no gap above).
                                                hiddenFields(form)
                                            }
                                        } else {
                                            append(main)
                                        }
                                        if (hiddenForms.isNotEmpty()) {
                                            element("div", "class" to "hidden-forms") {
                                                for ((id, hiddenForm) in hiddenForms) {
                                                    element("form", "id" to id, "method" to hiddenForm.method, "action" to hiddenForm.action) { hiddenFields(hiddenForm) }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            if (identityHtml != null) element("div", "class" to "idfoot") { append(identityHtml) }
                            if (identityHtml != null || actions != null) {
                                element("div", "class" to "pcolumn") {
                                    if (identityHtml != null) element("div", "class" to "pident") { append(identityHtml) }
                                    if (actions != null) append(actionRow(actions, "column-actions", inColumn = true))
                                }
                            }
                        }
                    }
                    element("div", "class" to "overlay")
                    element("script", "src" to AuthAssets.script.path, "integrity" to AuthAssets.scriptIntegrity)
                }
            }
        }
        return AuthHtml(document.markup, allowBlobImages)
    }

    private fun HtmlBuilder.hiddenFields(form: StepForm) {
        if (form.csrf != null) void("input", "type" to "hidden", "name" to "csrf", "value" to form.csrf)
        for ((name, value) in form.hidden) if (value != null) void("input", "type" to "hidden", "name" to name, "value" to value)
    }

    private fun lede(build: HtmlBuilder.() -> Unit): Html = html(build)

    private fun ledeText(text: String): Html = textOf(text)

    // ---- Status pages ----

    /** A page with a status icon, a title, a line and optional actions (link doesn't work, timed out, not found, …). */
    fun status(context: Context, step: String, title: String, message: String, iconName: String, tone: Tone = Tone.Neutral, identity: Identity = context.plainIdentity(), actions: Actions? = null): AuthHtml =
        page(context, step, title, identity, lede = ledeText(message), statusIcon = statusIcon(iconName, tone), actions = actions)

    /** Who is signed in on the browser that hit a 404, and that session's CSRF token (for "Switch account"). */
    class SignedIn(val user: User, val csrf: String)

    /**
     * The generic 404 for every hidden route (A4): sign-up while off, pages for admins only, unknown ids. The text never
     * says whether the address exists. With a browser session ([signedIn]) it names the account and offers "Switch
     * account" (a post to `/logout` with `next` = [returnTo], so signing in as someone else comes back here) and "Go to
     * Hiki"; without one, "Go to sign-in" with that `next`. [returnTo] is dropped unless it is a same-site path.
     */
    fun notFound(context: Context, signedIn: SignedIn? = null, returnTo: String? = null): AuthHtml {
        val next = SignInService.safeNextPath(returnTo)
        val message = "There’s nothing here, or you don’t have access to it."
        if (signedIn == null) {
            return status(
                context, "not-found", "Not found", message, "search_off",
                actions = Actions(start = listOf(Action.Link("Go to sign-in", "/login" + (next?.let { "?next=" + it.encodeURLParameter() } ?: "")))),
            )
        }
        return page(
            context, "not-found", "Not found", context.plainIdentity(),
            lede = ledeText(message),
            statusIcon = statusIcon("search_off", Tone.Neutral),
            form = StepForm("/logout", signedIn.csrf, hidden = listOf("next" to next)),
            body = accountGroup(signedIn.user.displayName, signedIn.user.username, header = "Signed in as"),
            actions = Actions(
                start = listOf(Action.Link("Go to Hiki", "/")),
                end = listOf(Action.Submit("Switch account")),
            ),
        )
    }

    fun notSetUp(context: Context): AuthHtml = status(
        context, "not-set-up", "This server isn’t set up yet", "Its admin needs to open the setup link the server printed when it started.", "construction",
        identity = context.identity("Server", "Hiki"),
    )

    fun formExpired(context: Context): AuthHtml = status(
        context, "form-expired", "This form has expired", "Reload the page and try again.", "timer_off",
        actions = Actions(start = listOf(Action.Link("Go to sign-in", "/login"))),
    )

    fun unsupportedForm(context: Context): AuthHtml = status(context, "unsupported-form", "This form can’t be read", "Reload the page and try again.", "error", Tone.Error)

    // ---- Sign-in (A3, A4) ----

    /** What `/login` says above its fields. */
    sealed interface LoginNotice {
        data object SignedOut : LoginNotice
        data object SessionEnded : LoginNotice
        data class Refused(val refused: io.hiki.server.accounts.Refused, val retryAt: Instant?) : LoginNotice
    }

    private fun HtmlBuilder.untilTime(instant: Instant) {
        element("time", "datetime" to instant.toString(), "data-countdown" to true) { text(AuthDates.clock(instant)) }
    }

    /** The banner of a refusal on a form page: errors in errorContainer, waits in the warning tone with the absolute time. */
    fun refusalBanner(refused: Refused, retryAt: Instant?, first: Boolean = true): Html = when (refused.refusal) {
        AuthRefusal.RateLimited -> banner(BannerKind.Warning, "timer", first) {
            text("Too many attempts from your network. Try again after ")
            if (retryAt != null) untilTime(retryAt) else text("a moment")
            text(".")
        }
        AuthRefusal.SignupLimit -> banner(BannerKind.Warning, "timer", first) {
            text("Too many new accounts from your network. Try again after ")
            if (retryAt != null) untilTime(retryAt) else text("a moment")
            text(".")
        }
        AuthRefusal.WrongCredentials -> banner(BannerKind.Error, "error", first) { text("Username or password is incorrect.") }
        else -> banner(BannerKind.Error, "error", first) { text(refused.message) }
    }

    fun login(
        context: Context,
        csrf: String,
        username: String?,
        next: String?,
        notice: LoginNotice?,
        signupOpen: Boolean,
        appDevice: String?,
        adminArea: Boolean = false,
        connectingClient: String? = null,
    ): AuthHtml {
        val bannerHtml = when (notice) {
            null -> Html.EMPTY
            LoginNotice.SignedOut -> banner(BannerKind.Info, "logout", first = true) { text("You signed out.") }
            LoginNotice.SessionEnded -> banner(BannerKind.Info, "schedule", first = true) { text("Your session ended. Sign in again to continue.") }
            is LoginNotice.Refused -> refusalBanner(notice.refused, notice.retryAt)
        }
        val fields = group(
            items = listOf(
                textField("username", "Username", id = "f_username", value = username, autocomplete = "username", attributes = listOf("autocapitalize" to "none", "spellcheck" to "false", "required" to true)),
                passwordField(),
            ),
        )
        // M9.7 (ui-admin-merged.md §6): the admin area's sign-in, for the admin account or an Owner's or Admin's own account.
        if (adminArea) {
            return page(
                context, "login", "Sign in", context.identity(ADMIN_OVERLINE),
                lede = ledeText("With the admin account, or with your own account if you’re an Owner or Admin of ${context.serverName}."),
                form = StepForm("/admin/login", csrf, hidden = listOf("next" to next)),
                body = html {
                    append(bannerHtml)
                    append(fields)
                    append(note("Forgot the admin password? On the server: hiki-server admin reset-link <username>"))
                },
                actions = Actions(end = listOf(Action.Submit("Sign in"))),
            )
        }
        return page(
            context, "login", "Sign in", context.identity("Signing in to"),
            lede = appDevice?.let { device -> lede { text("To continue to "); element("b") { text(device) }; text(".") } }
                // M9.8 (ui-oauth.md screen 3): signing in on the way to an OAuth consent.
                ?: connectingClient?.let { client -> ledeText("Sign in to connect $client to Hiki.") }
                // M8.5 (ui-share.md §3 "Sign-in needed"): a signed-out holder of a link for signed-in people.
                ?: if (next == "/s/continue") ledeText("Sign in to open the page shared with you.") else null,
            form = StepForm("/login", csrf, hidden = listOf("next" to next)),
            body = html {
                append(bannerHtml)
                append(fields)
                append(note("Forgot your password? Ask an admin of this server for a reset link."))
            },
            actions = Actions(
                start = if (signupOpen) listOf(Action.Link("Create account", "/signup")) else emptyList(),
                end = listOf(Action.Submit("Sign in")),
            ),
        )
    }

    /** `/login?m=expired`: the second step took longer than 5 minutes or had 5 wrong codes. */
    fun signInTimedOut(context: Context, next: String?): AuthHtml = status(
        context, "login-timed-out", "Sign-in timed out", "The code took longer than 5 minutes, or there were too many tries.", "timer_off",
        identity = context.identity("Signing in to"),
        actions = Actions(end = listOf(Action.Link("Sign in again", "/login" + (next?.let { "?next=" + it.encodeURLParameter() } ?: ""), ButtonKind.Filled))),
    )

    /** After a reset link: signed out everywhere (A6). */
    fun passwordReset(context: Context, loginHint: String?): AuthHtml = status(
        context, "password-changed", "Password changed", "You were signed out everywhere. Sign in again with the new password.", "check_circle", Tone.Ok,
        actions = Actions(end = listOf(Action.Link("Sign in", "/login" + (loginHint?.let { "?login_hint=" + it.encodeURLParameter() } ?: ""), ButtonKind.Filled))),
    )

    fun secondFactor(context: Context, csrf: String, user: User, recovery: Boolean, error: String?, code: String?, refusal: Html?): AuthHtml {
        val field = if (recovery) {
            textField(
                "code", "Recovery code", id = "f_code", value = code, error = error, placeholder = "XXXX-XXXX-XXXX-XXXX",
                attributes = listOf("autocapitalize" to "characters", "spellcheck" to "false", "required" to true, "autofocus" to true),
            )
        } else {
            codeField(error, code)
        }
        val switchLink = if (recovery) linkButton("Use the authenticator app instead", "/login/2fa", extraClass = "inset-btn")
        else linkButton("Use a recovery code instead", "/login/2fa?method=recovery", extraClass = "inset-btn")
        return page(
            context, if (recovery) "login-2fa-recovery" else "login-2fa", "Two-step verification", context.identity("Signing in to"),
            lede = ledeText(if (recovery) "Enter one of the recovery codes you saved." else "Enter the code from your authenticator app."),
            form = StepForm(if (recovery) "/login/2fa?method=recovery" else "/login/2fa", csrf),
            body = html {
                if (refusal != null) append(refusal)
                append(accountGroup(user.displayName, user.username))
                append(group(items = listOf(field)))
                element("div", "class" to "switchmethod") { append(switchLink) }
            },
            actions = Actions(start = listOf(Action.Link("Cancel", "/login")), end = listOf(Action.Submit("Verify"))),
        )
    }

    private fun codeField(error: String?, value: String?, autofocus: Boolean = true): Html = textField(
        "code", "6-digit code", id = "f_code", value = value, error = error, code = true, autocomplete = "one-time-code", placeholder = "000000",
        attributes = listOf("inputmode" to "numeric", "maxlength" to "6", "pattern" to "[0-9]{6}", "required" to true, "autofocus" to autofocus),
    )

    /** After a recovery code with 3 or fewer left (A2). [csrf] is the new session's token. */
    fun recoveryCodesLow(context: Context, csrf: String, left: Int, next: String): AuthHtml = page(
        context, "codes-low", "$left recovery code${if (left == 1) "" else "s"} left", context.identity("Signing in to"),
        lede = ledeText("Create new codes now so you don’t get locked out."), statusIcon = statusIcon("key"),
        actions = Actions(start = listOf(Action.Link("Later", next)), end = listOf(Action.Submit("Create new codes", form = "newcodes"))),
        hiddenForms = listOf("newcodes" to StepForm("/account/recovery-codes", csrf)),
    )

    /** What a re-authentication is for, by the page it returns to (the lede names the action, A31). */
    private fun reauthPurpose(next: String?): String? = when {
        next == null -> null
        next.startsWith("/account/2fa/disable") -> "turn off two-step verification"
        next.startsWith("/account/2fa") || next.startsWith("/admin/account/2fa") -> "change two-step verification"
        next.startsWith("/account/recovery-codes") -> "create new recovery codes"
        next.startsWith("/admin/server-icon") -> "change the server image"
        else -> null
    }

    fun reauth(
        context: Context,
        csrf: String,
        user: User,
        needsCode: Boolean,
        next: String?,
        passwordError: String?,
        codeError: String?,
        refusal: Html?,
        action: String = "/reauth",
        cancel: String = "/account",
    ): AuthHtml {
        val purpose = reauthPurpose(next)
        return page(
            context, "reauth", "Confirm it’s you", context.identity("Signed in to"),
            lede = ledeText((if (purpose != null) "To $purpose." else "Enter your password to continue.") + " You won’t be asked again for 10 minutes."),
            form = StepForm(action, csrf, hidden = listOf("next" to next)),
            body = html {
                if (refusal != null) append(refusal)
                append(accountGroup(user.displayName, user.username))
                void("input", "type" to "hidden", "name" to "username", "autocomplete" to "username", "value" to user.username)
                append(group(items = listOfNotNull(passwordField(error = passwordError), if (needsCode) codeField(codeError, null, autofocus = false) else null)))
            },
            actions = Actions(start = listOf(Action.Link("Cancel", cancel)), end = listOf(Action.Submit("Continue"))),
        )
    }

    // ---- App sign-in in the browser (A36) ----

    private fun appName(request: AppRequest): String = if (request.callbackKind == AppCallbackKind.Loopback) "Hiki for desktop" else "Hiki for Android"

    fun appConfirm(context: Context, csrf: String, user: User, request: AppRequest, now: Instant): AuthHtml {
        val device = request.deviceName
        return page(
            context, "app-confirm", "Sign in to ${DeviceNames.appLabel(device)}?", context.identity("Signing in to"),
            lede = ledeText("Approve only if you just started signing in from the Hiki app. It can then use everything your account can, until you sign it out."),
            form = StepForm("/login/app/confirm", csrf, hidden = listOf("request" to request.id)),
            body = html {
                append(
                    accountGroup(
                        user.displayName, user.username, header = "Account",
                        action = button("Use another account", ButtonKind.Text, form = "otheraccount", noValidate = true),
                    ),
                )
                val asked = AuthDates.relative(request.createdAt, now).let { if (it == "now") "asked just now" else "asked $it" }
                append(
                    group(
                        "Device",
                        items = listOf(
                            row(
                                leadIcon(if (request.callbackKind == AppCallbackKind.Loopback) "computer" else "smartphone"), textOf(device),
                                textOf("${appName(request)} · $asked"), tall = true,
                            ),
                        ),
                    ),
                )
            },
            actions = Actions(
                start = listOf(Action.Submit("Cancel", ButtonKind.Text, name = "action", value = "cancel", noValidate = true)),
                end = listOf(Action.Submit("Approve", name = "action", value = "approve")),
            ),
            hiddenForms = listOf("otheraccount" to StepForm("/logout", csrf, hidden = listOf("next" to "/login/app?request=${request.id}"))),
        )
    }

    /** After Approve: the desktop app's loopback page sends the browser here; on Android, a failed App Link lands here. */
    fun appApproved(context: Context, device: String?, openUrl: String?): AuthHtml = status(
        context, "app-approved", if (device != null) "Signed in on $device" else "Signed in",
        if (openUrl != null) "Hiki should have opened. If not, open it here." else "Go back to the Hiki app. You can close this tab.",
        "check_circle", Tone.Ok, identity = context.identity("Signed in to"),
        actions = openUrl?.let { Actions(end = listOf(Action.Link("Open Hiki", it, ButtonKind.Filled))) },
    )

    fun appCancelled(context: Context, device: String?): AuthHtml = status(
        context, "app-cancelled", "Sign-in cancelled", "${device ?: "The app"} wasn’t signed in. You can close this tab.", "block",
    )

    fun appExpired(context: Context): AuthHtml = status(context, "app-expired", "This request expired", "Requests last 10 minutes. Start again in the Hiki app.", "timer_off")

    fun appInvalid(context: Context): AuthHtml = status(context, "app-invalid", "This request isn’t valid", "Start again in the Hiki app.", "error", Tone.Error)

    fun tooManyAttempts(context: Context, refused: Refused, retryAt: Instant?): AuthHtml = page(
        context, "too-many", "Too many attempts", context.plainIdentity(), statusIcon = statusIcon("timer"),
        lede = lede {
            text("Try again after ")
            if (retryAt != null) untilTime(retryAt) else text(describeWait(refused.retryAfter ?: Duration.ZERO))
            text(".")
        },
    )

    // ---- Setup (A12) ----

    /** Which flow an enrolment page belongs to: setup (steps 2 of 3), joining (invite, sign-up, a set-up link), the account. */
    enum class Flow(val query: String, val continuePath: String, val twoFactorPath: String = "/account/2fa", val stepLabel: String? = null) {
        Setup("setup", "/setup/server", stepLabel = "Step 2 of 3"),
        Join("join", "/welcome"),
        Account("account", "/account"),

        /** M9.7: new server setup step 1, 2FA for the admin account (its pages live under `/admin`, its cookie's path). */
        AdminSetup("admin-setup", "/admin/account/owner", "/admin/account/2fa", "Step 1 of 3"),

        /** M9.7: the transition's step 2, 2FA for the admin account just created; then "The admin account is ready". */
        AdminTransition("admin-transition", "/admin/account/ready", "/admin/account/2fa", "Step 2 of 2"),
    }

    private fun Context.flowIdentity(flow: Flow): Identity = when (flow) {
        Flow.Setup, Flow.AdminSetup -> identity("Setting up", if (named) serverName else NEW_SERVER)
        Flow.Join -> identity("Joining")
        Flow.Account -> identity("Your account on")
        Flow.AdminTransition -> identity(ADMIN_OVERLINE)
    }

    /** The identity overline of the admin area's sign-in and the admin account's pages (ui-admin-merged.md §6). */
    const val ADMIN_OVERLINE = "Server administration"

    private const val NEW_SERVER = "New Hiki server"
    private const val TWO_FACTOR_LEDE = "Optional. A code from your phone protects your account if your password leaks."
    private const val CODES_LEDE = "Each code signs you in once if you lose your phone. They’re shown only now."

    /** Field error messages of the pages (one line, no full stop; ui-login.md "Text fields"). */
    fun fieldMessage(refusal: AuthRefusal, passwordMinLength: Int? = null): String = when (refusal) {
        AuthRefusal.UsernameInvalid -> "Use lowercase letters, digits, dot, dash or underscore"
        AuthRefusal.UsernameTaken -> "That username is taken"
        AuthRefusal.DisplayNameInvalid -> "Enter a name of 1 to 64 characters"
        AuthRefusal.PasswordTooShort -> passwordMinLength?.let { "Use at least $it characters" } ?: "Use a longer password"
        AuthRefusal.PasswordTooLong -> "Use at most 256 characters"
        AuthRefusal.PasswordTooCommon -> "Too common. Pick something less guessable"
        AuthRefusal.PasswordIsUsername -> "Your password can’t be your username"
        AuthRefusal.PasswordsDiffer -> "The passwords don’t match"
        AuthRefusal.WrongPassword -> "That password isn’t right"
        else -> refusal.message.removeSuffix(".")
    }

    fun setup(context: Context, csrf: String, token: String, view: SetupView, displayName: String?, username: String?, errors: Map<String, String>, refusal: Html?): AuthHtml {
        if (view.firstAdmin) return adminAccountForm(context, csrf, "/setup/$token", view.transition, username, errors, refusal, transitionPerson = null)
        return page(
            context, "setup-1", "Set up your account", context.identity("Joining"),
            lede = ledeText("An admin created this account for you. Choose a password to finish it."),
            form = StepForm("/setup/$token", csrf),
            body = html {
                if (refusal != null) append(refusal)
                append(accountFields(displayName ?: view.account?.displayName, username, errors, fixedUsername = view.account?.username, fixedBy = view.account?.let { "Chosen by your admin" }))
                append(newPassword(view.account?.username ?: username, context.passwordMinLengthFor(view.account?.isAdminAccount == true), errors["password"], errors["confirm"]))
            },
            actions = Actions(end = listOf(Action.Submit("Continue"))),
        )
    }

    /**
     * M9.7 (ui-admin-merged.md §4, §5): the form that creates **the admin account**: username, password and its repeat.
     * New server setup step 1 ([transition] false), or the transition ([transition] true): from a setup link of the CLI,
     * or on `/admin` for [transitionPerson], a person's account that still holds the server role ("Not now" keeps it).
     */
    fun adminAccountForm(
        context: Context,
        csrf: String,
        action: String,
        transition: Boolean,
        username: String?,
        errors: Map<String, String>,
        refusal: Html?,
        transitionPerson: User?,
    ): AuthHtml {
        val usernameField = textField(
            "username", "Username", id = "f_username", autocomplete = "username", value = username, error = errors["username"],
            trailing = if (errors["username"] == null) info(AuthKit.USERNAME_RULE) else null,
            attributes = listOf("autocapitalize" to "none", "spellcheck" to "false", "required" to true),
        )
        return page(
            context, if (transition) "admin-transition" else "setup-1",
            if (transition) "Server administration now has its own account" else "Create the admin account",
            if (transition) context.identity(ADMIN_OVERLINE) else context.identity("Setting up", NEW_SERVER),
            stepLabel = if (transition) "Step 1 of 2" else "Step 1 of 3",
            lede = ledeText(
                if (transition) "Running the server and your own pages are separate from now on. Create the account that runs ${context.serverName}’s server."
                else "This account runs the server: accounts, sign-up, backups, updates. It has no pages, and it can’t read anyone’s. Your own account comes next.",
            ),
            form = StepForm(action, csrf),
            body = html {
                if (refusal != null) append(refusal)
                if (transitionPerson != null) {
                    append(
                        banner(BannerKind.Info, "switch_account", keepGap = true) {
                            text("Your account ")
                            element("b") { text(transitionPerson.username) }
                            text(" keeps its workspaces and its Owner role. It no longer runs the server.")
                        },
                    )
                }
                append(group("Admin account", "It signs in only at /admin and can’t read pages.", listOf(usernameField)))
                append(newPassword(username, context.passwordMinLengthFor(adminAccount = true), errors["password"], errors["confirm"]))
                if (transition) append(note("Prefer the server’s command line? hiki-server admin setup-link prints a link that creates it."))
            },
            actions = Actions(
                start = if (transitionPerson != null) listOf(Action.Submit("Not now", ButtonKind.Text, form = "notnow", noValidate = true)) else emptyList(),
                end = listOf(Action.Submit(if (transition) "Create admin account" else "Continue")),
            ),
            hiddenForms = if (transitionPerson != null) listOf("notnow" to StepForm("/admin/account/transition/later", csrf)) else emptyList(),
        )
    }

    fun setupLinkUsed(context: Context): AuthHtml = page(
        context, "setup-invalid", "This setup link doesn’t work", context.plainIdentity(),
        lede = ledeText("It was used, or a newer link replaced it. To print a new one, run this on the server:"),
        statusIcon = statusIcon("link_off", Tone.Error),
        body = copyRow("hiki-server admin setup-link", "clicommand"),
        actions = Actions(start = listOf(Action.Link("Sign in instead", "/login"))),
    )

    /** Step 2 (or the join flow's 2FA offer): Set up now or Skip for now (A2, optional). */
    fun twoFactorOffer(context: Context, flow: Flow, adminUsername: String? = null): AuthHtml = page(
        context, "2fa-offer-${flow.query}", "Two-step verification", context.flowIdentity(flow),
        stepLabel = flow.stepLabel,
        lede = if (adminUsername != null) {
            lede {
                text("For the admin account ")
                element("b") { text(adminUsername) }
                text(". Optional: skip it and set it up later in Sign-in & 2FA.")
                if (flow == Flow.AdminTransition) text(" Use a different authenticator entry than your own account’s.")
            }
        } else {
            ledeText(TWO_FACTOR_LEDE)
        },
        body = group(
            items = listOf(
                row(leadIcon("phonelink_lock"), textOf("Set up now"), textOf("You need an authenticator app on your phone."), html { icon("chevron_right") }, href = "${flow.twoFactorPath}?flow=${flow.query}&step=scan", tall = true),
                row(leadIcon("schedule"), textOf("Skip for now"), textOf("Sign in with your password only."), html { icon("chevron_right") }, href = flow.continuePath, tall = true),
            ),
        ),
    )

    /** The QR code (inline SVG of the `otpauth://` URI), three steps, the key in a copy row and the code field. */
    fun twoFactorEnrol(context: Context, csrf: String, enrolment: TotpEnrolment, flow: Flow, error: String?, code: String?, refusal: Html? = null): AuthHtml {
        val groupedKey = enrolment.secretBase32.chunked(4).joinToString(" ")
        return page(
            context, "2fa-scan-${flow.query}", if (flow == Flow.Account) "Turn on two-step verification" else "Scan the code", context.flowIdentity(flow),
            stepLabel = flow.stepLabel,
            form = StepForm(flow.twoFactorPath, csrf, hidden = listOf("flow" to flow.query)),
            body = html {
                if (refusal != null) append(refusal)
                element("div", "class" to "qr-row") {
                    element("div", "class" to "qr") { append(Html.trusted(QrCode.encode(enrolment.keyUri).toSvg())) }
                    element("ol", "class" to "steps") {
                        for ((index, line) in listOf("Scan the code with an authenticator app.", "Or enter the key below in the app.", "Type the 6-digit code it shows.").withIndex()) {
                            element("li") {
                                element("span", "class" to "n") { text("${index + 1}") }
                                element("span") { text(line) }
                            }
                        }
                    }
                }
                append(copyRow(groupedKey, "totpkey", copyText = enrolment.secretBase32, label = "Copy key", copied = "Key copied", extraClass = "after-qr", secret = true))
                append(group(items = listOf(codeField(error, code, autofocus = false))))
            },
            actions = Actions(
                start = listOf(Action.Link(if (flow == Flow.Account) "Cancel" else "Back", if (flow == Flow.Account) "/account" else "${flow.twoFactorPath}?flow=${flow.query}")),
                end = if (flow == Flow.AdminSetup || flow == Flow.AdminTransition) {
                    listOf(Action.Link("Skip", flow.continuePath), Action.Submit("Verify"))
                } else {
                    listOf(Action.Submit("Verify"))
                },
            ),
        )
    }

    /** The ten recovery codes, shown once: Download as text (no script), Copy and Print (script), and the required checkbox. */
    fun recoveryCodes(context: Context, codes: List<String>, username: String, flow: Flow, regenerated: Boolean): AuthHtml {
        val text = "Hiki recovery codes for @$username on ${context.host}\nEach code works once.\n\n" + codes.joinToString("\n") + "\n"
        return page(
            context, "codes-${flow.query}", if (regenerated) "New recovery codes" else "Save your recovery codes", context.flowIdentity(flow),
            stepLabel = flow.stepLabel,
            lede = ledeText(if (regenerated) "Your old codes stopped working. These are shown only now." else CODES_LEDE),
            form = StepForm(flow.continuePath, csrf = null, method = "get", noValidate = false),
            body = html {
                element("div", "class" to "codes", "id" to "codes", "data-copy-text" to codes.joinToString("\n")) {
                    for ((index, code) in codes.withIndex()) {
                        element("div") {
                            element("i") { text("${index + 1}") }
                            text(code)
                        }
                    }
                }
                element("div", "class" to "codebtns") {
                    append(linkButton("Download as text", "data:text/plain;charset=utf-8," + text.encodeURLParameter(), ButtonKind.Tonal, "download", attributes = listOf("download" to "hiki-recovery-codes.txt")))
                    append(button("Copy", ButtonKind.Outlined, type = "button", iconName = "content_copy", attributes = listOf("data-copy" to "#codes", "data-copied" to "Codes copied", "hidden" to true, "data-js-only" to true)))
                    append(button("Print", ButtonKind.Outlined, type = "button", iconName = "print", attributes = listOf("data-print" to true, "hidden" to true, "data-js-only" to true)))
                }
                element("label", "class" to "cbrow") {
                    element("span", "class" to "cbwrap") {
                        void("input", "type" to "checkbox", "class" to "cb", "required" to true)
                        icon("check", AuthKit.IconStyle.Bold, extraClass = "cbcheck")
                    }
                    text(" I saved these codes somewhere safe")
                }
            },
            actions = Actions(end = listOf(Action.Submit(if (flow == Flow.Account) "Done" else "Continue"))),
        )
    }

    /** What the server image group shows (ui-login.md "Server image"). */
    class IconState(val currentUrl: String?, val error: String?)

    private fun serverImageGroup(context: Context, state: IconState): Html {
        val hasImage = state.currentUrl != null
        val upload = html {
            element("label", "class" to "btn tonal icon-lead state upload") {
                icon("upload", AuthKit.IconStyle.Small)
                text(if (hasImage) "Replace" else "Upload image")
                void("input", "type" to "file", "name" to "icon", "id" to "f_icon", "accept" to "image/png,image/jpeg,image/webp")
            }
        }
        val avatar = html {
            if (state.currentUrl != null) {
                element("div", "class" to "av img big") { void("img", "src" to state.currentUrl, "alt" to "") }
            } else {
                element("div", "class" to "av big") { text(AuthKit.initials(context.serverName.takeIf { context.named } ?: "Hiki at home")) }
            }
        }
        val imageRow = html {
            element("div", "class" to "citem tall imgrow") {
                append(avatar)
                element("div", "class" to "body") {
                    element("div", "class" to "headline") { text(if (hasImage) "Current image" else "No image") }
                    element("div", "class" to "support") { text(if (hasImage) "256 × 256 · shown as a square" else "The initials stand in") }
                }
                element("div", "class" to "trail") { if (!hasImage) append(upload) }
            }
        }
        val crop = html {
            element("div", "class" to "cropbox", "hidden" to true) {
                void("img", "alt" to "The chosen image with the square that will be used")
                element("span", "class" to "cropsq")
            }
        }
        return html {
            element("section", "class" to "fgroup", "data-icon-group" to true) {
                element("h2", "class" to "ghead") { text("Server image") }
                element("p", "class" to "gintro") { text("PNG, JPEG or WebP, up to 1 MB.") }
                element("div", "class" to "clist") {
                    append(imageRow)
                    append(crop)
                }
                element("p", "class" to "gnote err icon-error", "hidden" to (state.error == null), "role" to "alert") {
                    icon("error", AuthKit.IconStyle.SmallFilled)
                    text(" ")
                    element("span", "class" to "icon-error-text") { text(state.error.orEmpty()) }
                }
                // With an image stored: Remove (posts the step with iconAction=remove) and Replace. With the script and a
                // chosen file: Remove clears the choice.
                element("div", "class" to "form-actions imgactions", "hidden" to !hasImage) {
                    if (hasImage) {
                        append(button("Remove", ButtonKind.Text, name = "iconAction", value = "remove", noValidate = true))
                    } else {
                        append(button("Remove", ButtonKind.Text, type = "button", attributes = listOf("data-icon-remove" to true)))
                    }
                    element("span", "class" to "grow")
                    if (hasImage) append(upload) else {
                        element("label", "class" to "btn tonal icon-lead state upload", "for" to "f_icon") {
                            icon("upload", AuthKit.IconStyle.Small)
                            text("Replace")
                        }
                    }
                }
                for (name in listOf("cropX", "cropY", "cropSize")) void("input", "type" to "hidden", "name" to name, "value" to "")
            }
        }
    }

    /** Step 3: the server name, the public address (read-only), the server image and the defaults. */
    fun setupServer(context: Context, csrf: String, publicOrigin: String, settings: IdentitySettings, nameValue: String?, nameError: String?, iconState: IconState, refusal: Html?): AuthHtml = page(
        context, "setup-3", "Your server", context.identity("Setting up", if (context.named) context.serverName else NEW_SERVER),
        stepLabel = "Step 3 of 3",
        form = StepForm("/setup/server", csrf, multipart = true),
        body = html {
            if (refusal != null) append(refusal)
            append(
                group(
                    "Server", "The name shows on sign-in pages and in the apps.",
                    listOf(
                        textField("serverName", "Server name", id = "f_servername", value = nameValue ?: settings.serverName.takeIf { context.named }, error = nameError, attributes = listOf("required" to true)),
                        textField(null, "Public address", id = "f_origin", value = publicOrigin, readonly = true, trailing = info("Set with HIKI_PUBLIC_ORIGIN")),
                    ),
                ),
            )
            append(serverImageGroup(context, iconState))
            append(
                group(
                    "Defaults",
                    items = listOf(
                        switchRow("signupOpen", "Open sign-up", "Anyone who can reach the server can create an account.", settings.signup.open),
                        switchRow("dailyBackups", "Daily backups", "At 03:00, keeping 7 daily and 4 weekly.", settings.dailyBackups),
                    ),
                ),
            )
        },
        actions = Actions(end = listOf(Action.Submit("Finish setup"))),
        allowBlobImages = true,
    )

    fun setupDone(context: Context, username: String, dailyBackups: Boolean, migrated: Boolean): AuthHtml = page(
        context, "setup-done", "${context.serverName} is ready", context.identity("Signed in to"),
        lede = lede {
            // M9.7: the person is the organization's Owner; the admin account signs in at /admin.
            text("You’re signed in as ")
            element("b") { text("@$username") }
            text(", its Owner. The admin account signs in at /admin.")
            if (dailyBackups) text(" The first backup runs tonight at 03:00.")
        },
        statusIcon = statusIcon("check_circle", Tone.Ok),
        body = html {
            if (migrated) {
                append(
                    banner(BannerKind.Info, "inventory_2") {
                        text("The workspace that was on this server is now your personal workspace. Devices that used the old server token show “Sync stopped” until you sign in on them; their changes are kept.")
                    },
                )
            }
            append(nextSteps(context, includeAdmin = true))
        },
    )

    private fun nextSteps(context: Context, includeAdmin: Boolean): Html {
        val chevron = html { icon("chevron_right") }
        val connect = html {
            text("Connect to a server: ")
            element("span", "class" to "mono") { text(context.host) }
        }
        return group(
            "Next steps",
            items = listOfNotNull(
                row(leadIcon("edit_note"), textOf("Open Hiki"), textOf(if (includeAdmin) "Start writing in the browser." else "Start in the browser."), chevron, href = "/", tall = true),
                row(leadIcon("devices"), textOf(if (includeAdmin) "Connect your apps" else "Use the apps"), connect, tall = true),
                if (includeAdmin) row(leadIcon("person_add"), textOf("Invite people"), textOf("Invite links, as an Owner."), chevron, href = "/admin", tall = true) else null,
                if (includeAdmin) row(leadIcon("admin_panel_settings"), textOf(ADMIN_OVERLINE), textOf("Sign in with the admin account."), chevron, href = "/admin/login", tall = true) else null,
            ),
        )
    }

    // ---- Invites, sign-up, reset (A5, A6) ----

    fun invite(context: Context, csrf: String, token: String, view: InviteView, displayName: String?, username: String?, errors: Map<String, String>, refusal: Html?): AuthHtml {
        val inviter = view.invitedBy?.displayName
        // guest-accounts.md §3: a guest invite says so in the left zone only; the form is the same.
        val guest = GuestPages.isGuestInvite(view.payload)
        val removeAfter = if (guest) GuestPages.inviteRemoveAfter(view.payload) else null
        return page(
            context, "invite", if (guest) "Join ${context.serverName} as a guest" else "Join ${context.serverName}",
            context.identity(if (guest) "Joining as a guest" else "Joining"),
            lede = lede {
                if (inviter != null) {
                    element("b") { text(inviter) }
                    text(" invited you.")
                } else {
                    text("You were invited.")
                }
                if (guest) {
                    text(" You’ll see only what people share with you.")
                    removeAfter?.let {
                        text(" This account is meant to be temporary: it’s removed after ")
                        element("b") { text(AuthDates.dayMonth(it)) }
                        text(".")
                    }
                }
                view.expiresAt?.let { text(" The link works once, until ${AuthDates.dayMonth(it)}.") }
            },
            form = StepForm("/invite/$token", csrf),
            body = html {
                if (refusal != null) append(refusal)
                append(accountFields(displayName, username, errors, fixedUsername = view.fixedUsername, fixedBy = "Chosen by ${inviter ?: "your admin"} with the invite"))
                append(newPassword(view.fixedUsername ?: username, context.passwordMinLength, errors["password"], errors["confirm"]))
            },
            actions = Actions(start = listOf(Action.Link("Sign in instead", "/login")), end = listOf(Action.Submit(if (guest) "Join" else "Create account"))),
        )
    }

    fun inviteInvalid(context: Context): AuthHtml = status(
        context, "invite-invalid", "This invite link doesn’t work", "It expired, was used or was withdrawn. Ask for a new one.", "link_off", Tone.Error,
        identity = context.identity("Joining"),
    )

    /** After joining (invite, sign-up, an account set-up link): next steps. */
    fun welcome(context: Context, user: User): AuthHtml = page(
        context, "welcome", "Welcome, ${user.displayName}", context.identity("Signed in to"),
        lede = ledeText("Your account on ${context.serverName} is ready."), statusIcon = statusIcon("waving_hand", Tone.Ok),
        body = nextSteps(context, includeAdmin = false),
    )

    fun signup(context: Context, csrf: String, approval: Boolean, displayName: String?, username: String?, errors: Map<String, String>, refusal: Html?, limited: Boolean): AuthHtml = page(
        context, "signup", "Create your account", context.identity("Creating an account on"),
        form = StepForm("/signup", csrf),
        body = html {
            if (refusal != null) append(refusal)
            if (approval && refusal == null) append(banner(BannerKind.Info, "info", first = true) { text("An admin approves new accounts before they can be used.") })
            append(accountFields(displayName, username, errors))
            append(newPassword(username, context.passwordMinLength, errors["password"], errors["confirm"]))
        },
        actions = Actions(start = listOf(Action.Link("Sign in instead", "/login")), end = listOf(Action.Submit("Create account", disabled = limited))),
    )

    fun signupPending(context: Context, username: String): AuthHtml = page(
        context, "signup-pending", "Waiting for approval", context.plainIdentity(),
        lede = lede {
            element("b") { text("@$username") }
            text(" was created. An admin approves it before you can use it. Try signing in later.")
        },
        statusIcon = statusIcon("hourglass_top"),
        actions = Actions(start = listOf(Action.Link("Sign in", "/login"))),
    )

    fun reset(context: Context, csrf: String, token: String, view: ResetView, errors: Map<String, String>, refusal: Html?): AuthHtml = page(
        context, "reset", "Set a new password", context.plainIdentity(),
        lede = ledeText(
            "${view.createdBy?.displayName ?: "An admin"} created this link for you. A new password signs you out on all your devices; two-step verification stays as it is.",
        ),
        form = StepForm("/reset/$token", csrf),
        body = html {
            if (refusal != null) append(refusal)
            append(accountGroup(view.account.displayName, view.account.username))
            void("input", "type" to "hidden", "name" to "username", "autocomplete" to "username", "value" to view.account.username)
            append(newPassword(view.account.username, context.passwordMinLengthFor(view.account.isAdminAccount), errors["password"], errors["confirm"], header = "New password", label = "New password"))
        },
        actions = Actions(end = listOf(Action.Submit("Set password"))),
    )

    fun resetInvalid(context: Context): AuthHtml = status(
        context, "reset-invalid", "This reset link doesn’t work", "Links last 24 hours and work once. Ask a server admin for a new one.", "link_off", Tone.Error,
    )

    // ---- The account (§11.3) ----

    /** A note on `/account` after an action (`?m=`). */
    enum class AccountNotice(val text: String) {
        PasswordChanged("Password changed. Your other devices were signed out."),
        SignedOutOthers("Your other sessions were signed out."),
        SessionSignedOut("That session was signed out."),
        TwoFactorOff("Two-step verification is off."),
    }

    private fun sessionIcon(session: SessionSummary): String = when {
        session.kind != SessionKind.App -> "public"
        session.deviceName.contains("android", ignoreCase = true) || session.deviceName.contains("pixel", ignoreCase = true) -> "smartphone"
        session.deviceName.contains("ipad", ignoreCase = true) || session.deviceName.contains("tablet", ignoreCase = true) -> "tablet"
        else -> "computer"
    }

    /**
     * A guest account deletes itself (guest-accounts.md ★Q9): what happens, "Also erase the name" (★Q11, off), then
     * Delete account (errorContainer). Confirm it's you came before this page.
     */
    fun deleteOwnAccount(context: Context, csrf: String, user: User, refusal: Html?): AuthHtml = page(
        context, "account-delete", "Delete your account?", context.identity("Your account on"),
        lede = lede {
            text("You’re signed out everywhere and can’t sign in again. What you wrote stays, under ")
            element("b") { text("${user.displayName} (deleted)") }
            text(". This can’t be undone.")
        },
        form = StepForm("/account/delete", csrf),
        body = html {
            if (refusal != null) append(refusal)
            append(accountGroup(user.displayName, user.username))
            append(group("Your name", items = listOf(AuthKit.switchRow("eraseName", "Also erase the name", "Shown as “Former user” instead", checked = false))))
        },
        actions = Actions(start = listOf(Action.Link("Cancel", "/account")), end = listOf(Action.Submit("Delete account", ButtonKind.Danger))),
    )

    fun account(context: Context, csrf: String, user: User, twoFactor: TwoFactorStatus, sessions: List<SessionSummary>, notice: AccountNotice?, now: Instant, canDeleteSelf: Boolean = false): AuthHtml {
        val chevron = html { icon("chevron_right") }
        val signInRows = buildList {
            add(row(leadIcon("password"), textOf("Password"), textOf(user.passwordChangedAt?.let { "Changed ${AuthDates.dayMonth(it)}" } ?: "Not set"), chevron, href = "/account/password", tall = true))
            val twoFactorHeadline = html {
                text("Two-step verification ")
                element("span", "class" to if (twoFactor.enabled) "tag ok" else "tag w") { text(if (twoFactor.enabled) "On" else "Off") }
            }
            if (twoFactor.enabled) {
                add(row(leadIcon("phonelink_lock"), twoFactorHeadline, textOf("Authenticator app"), button("Turn off", ButtonKind.Text, form = "twofactoroff"), tall = true))
                add(row(leadIcon("key"), textOf("Recovery codes"), textOf("${twoFactor.recoveryCodesLeft} of ${AccountLimits.RECOVERY_CODES} left"), chevron, postForm = "newcodes", tall = true))
            } else {
                add(row(leadIcon("phonelink_lock"), twoFactorHeadline, textOf("A code from your phone"), chevron, href = "/account/2fa", tall = true))
            }
        }
        val sessionRows = sessions.sortedWith(compareByDescending<SessionSummary> { it.current }.thenByDescending { it.lastSeenAt }).map { session ->
            val headline = html {
                text(session.deviceName)
                if (session.current) {
                    text(" ")
                    element("span", "class" to "tag p") { text("This browser") }
                }
            }
            val kind = if (session.kind == SessionKind.App) "Hiki app" else "Browser"
            val seen = AuthDates.relative(Instant.fromEpochMilliseconds(session.lastSeenAt), now)
            val trail = if (session.current) null else button("Sign out", ButtonKind.Text, form = "revoke-${session.sessionId}")
            row(leadIcon(sessionIcon(session)), headline, textOf("$kind · $seen"), trail, tall = true)
        }
        val hiddenForms = buildList {
            add("signout" to StepForm("/logout", csrf))
            add("twofactoroff" to StepForm("/account/2fa/disable", csrf))
            add("newcodes" to StepForm("/account/recovery-codes", csrf))
            add("revokeothers" to StepForm("/account/sessions/revoke-others", csrf))
            for (session in sessions) if (!session.current) add("revoke-${session.sessionId}" to StepForm("/account/sessions/${session.sessionId}/revoke", csrf))
        }
        return page(
            context, "account", "Account & security", context.identity("Your account on"),
            body = html {
                if (notice != null) append(banner(BannerKind.Ok, "check_circle", first = true) { text(notice.text) })
                append(accountGroup(user.displayName, user.username, action = button("Sign out", ButtonKind.Text, form = "signout")))
                append(group("Sign-in", items = signInRows))
                append(group("Where you’re signed in", items = sessionRows))
                if (canDeleteSelf) {
                    append(group("Guest account", items = listOf(row(leadIcon("delete"), textOf("Delete account"), textOf("Your comments stay under your name, marked deleted"), chevron, href = "/account/delete", tall = true))))
                }
            },
            actions = if (sessions.any { !it.current }) Actions(start = listOf(Action.Submit("Sign out everywhere else", ButtonKind.Text, form = "revokeothers"))) else null,
            hiddenForms = hiddenForms,
        )
    }

    fun password(context: Context, csrf: String, user: User, errors: Map<String, String>, refusal: Html?): AuthHtml = page(
        context, "account-password", "Change password", context.identity("Your account on"),
        lede = ledeText("It signs you out on your other devices."),
        form = StepForm("/account/password", csrf),
        body = html {
            if (refusal != null) append(refusal)
            void("input", "type" to "hidden", "name" to "username", "autocomplete" to "username", "value" to user.username)
            append(group("Current password", items = listOf(passwordField("Current password", "current", error = errors["current"]))))
            val minLength = context.passwordMinLengthFor(user.isAdminAccount)
            append(newPassword(user.username, minLength, errors["password"], errors["confirm"], header = "New password", intro = "At least $minLength characters. Signs you out on your other devices.", label = "New password"))
        },
        actions = Actions(start = listOf(Action.Link("Cancel", "/account")), end = listOf(Action.Submit("Change password"))),
    )

    /** "16 November 2026, 09:12 UTC". */
    fun describeInstant(instant: Instant): String = "${AuthDates.dayMonth(instant)} ${AuthDates.year(instant)}, ${AuthDates.clock(instant)}"

    /** Avatar markup for tests and the admin panel later. */
    internal fun avatar(identity: Identity): Html = html { serverAvatar(identity) }
}

/** Dates on the pages, in UTC (the server doesn't know the reader's zone; the script shows local times where it matters). */
internal object AuthDates {
    private val MONTHS = listOf("January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November", "December")

    /** (year, month 1–12, day) of [instant] in UTC (H. Hinnant's civil-from-days). */
    private fun civil(instant: Instant): Triple<Int, Int, Int> {
        val epochDays = instant.epochSeconds.floorDiv(86_400L)
        val shifted = epochDays + 719_468
        val era = (if (shifted >= 0) shifted else shifted - 146_096) / 146_097
        val dayOfEra = shifted - era * 146_097
        val yearOfEra = (dayOfEra - dayOfEra / 1_460 + dayOfEra / 36_524 - dayOfEra / 146_096) / 365
        val dayOfYear = dayOfEra - (365 * yearOfEra + yearOfEra / 4 - yearOfEra / 100)
        val monthIndex = (5 * dayOfYear + 2) / 153
        val day = dayOfYear - (153 * monthIndex + 2) / 5 + 1
        val month = if (monthIndex < 10) monthIndex + 3 else monthIndex - 9
        val year = yearOfEra + era * 400 + if (month <= 2) 1 else 0
        return Triple(year.toInt(), month.toInt(), day.toInt())
    }

    /** "23 November". */
    fun dayMonth(instant: Instant): String = civil(instant).let { (_, month, day) -> "$day ${MONTHS[month - 1]}" }

    fun year(instant: Instant): Int = civil(instant).first

    /** "14:32 UTC". */
    fun clock(instant: Instant): String {
        val secondsOfDay = instant.epochSeconds.mod(86_400L)
        return "${(secondsOfDay / 3600).toString().padStart(2, '0')}:${(secondsOfDay % 3600 / 60).toString().padStart(2, '0')} UTC"
    }

    /** "now", "5 min ago", "2 h ago", "yesterday", "5 days ago", else "on 14 October". */
    fun relative(then: Instant, now: Instant): String {
        val seconds = (now - then).inWholeSeconds
        return when {
            seconds < 60 -> "now"
            seconds < 3_600 -> "${seconds / 60} min ago"
            seconds < 86_400 -> "${seconds / 3_600} h ago"
            seconds < 2 * 86_400 -> "yesterday"
            seconds < 30 * 86_400 -> "${seconds / 86_400} days ago"
            else -> "on ${dayMonth(then)}"
        }
    }
}
