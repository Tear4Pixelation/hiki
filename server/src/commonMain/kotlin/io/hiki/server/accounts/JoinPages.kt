package io.hiki.server.accounts

import io.hiki.server.accounts.AuthKit.ButtonKind
import io.hiki.server.accounts.AuthKit.accountGroup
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
import io.hiki.server.accounts.AuthPages.StepForm

/**
 * What the join page knows about a link (§7a GR6, ui-groups.md §4.2): the scope's name ("Ontic", "Ontic Labs"), whether
 * it is an organization, who sent it, and "You'll get" as headline and support lines. Names only, never workspace content.
 */
class JoinPageModel(
    val scopeName: String,
    val isOrganization: Boolean,
    val inviterName: String?,
    val gets: List<JoinGet>,
    val allowsNewAccounts: Boolean,
)

/** One "You'll get" line: its Material Symbol ([GROUP], [ORGANIZATION], [WORKSPACE]; in `AuthIcons`), headline and support. */
data class JoinGet(val icon: String, val headline: String, val support: String) {
    companion object {
        const val GROUP: String = "group"
        const val ORGANIZATION: String = "corporate_fare"
        const val WORKSPACE: String = "workspaces"
    }
}

/**
 * **The join page** of invite links (`/join/<token>`, ui-groups.md §4.2), in the approved login design (the two-zone
 * card, the pinned phone column). The token appears only in the page's own path and the form's action on that path.
 */
internal object JoinPages {
    private fun lede(context: AuthPages.Context, model: JoinPageModel): Html = textOf(
        (model.inviterName ?: "Someone") + " invited you to " + (if (model.isOrganization) "the organization " else "the workspace ") +
            model.scopeName + " on " + context.serverName + ".",
    )

    private fun gets(model: JoinPageModel): Html = group(
        "You’ll get",
        items = model.gets.map { line -> row(leadIcon(line.icon), textOf(line.headline), textOf(line.support)) },
    )

    /** Signed in: what the link gives, who joins, Not now · Join <scope>. */
    fun signedIn(context: AuthPages.Context, model: JoinPageModel, action: String, csrf: String, displayName: String, username: String): AuthHtml = AuthPages.page(
        context, "join", "Join ${model.scopeName}", context.plainIdentity(),
        lede = lede(context, model),
        form = StepForm(action, csrf),
        body = html {
            append(gets(model))
            append(accountGroup(displayName, username, header = "Signed in as", action = AuthKit.linkButton("Not you?", "/account", ButtonKind.Text)))
            append(note("Nothing changes until you join. You can leave later."))
        },
        actions = Actions(start = listOf(Action.Link("Not now", "/")), end = listOf(Action.Submit("Join ${model.scopeName}"))),
    )

    /** Signed out: the same list, then Create an account (when the link allows it) and Sign in to join. */
    fun signedOut(context: AuthPages.Context, model: JoinPageModel, signupPath: String, signInPath: String): AuthHtml = AuthPages.page(
        context, "join", "Join ${model.scopeName}", context.plainIdentity(),
        lede = lede(context, model),
        body = html {
            append(gets(model))
            append(note("Nothing changes until you join. You can leave later."))
        },
        actions = Actions(
            end = listOfNotNull(
                if (model.allowsNewAccounts) Action.Link("Create an account", signupPath, ButtonKind.Tonal) else null,
                Action.Link("Sign in to join", signInPath, ButtonKind.Filled),
            ),
        ),
    )

    /** Create an account from the link, then join (the link's creator invited the person; no approval). */
    fun signup(context: AuthPages.Context, model: JoinPageModel, action: String, csrf: String, displayName: String?, username: String?, errors: Map<String, String>, refusal: Html?): AuthHtml =
        AuthPages.page(
            context, "join-signup", "Create your account", context.identity("Creating an account on"),
            lede = textOf("Then you join ${model.scopeName}."),
            form = StepForm(action, csrf),
            body = html {
                if (refusal != null) append(refusal)
                append(accountFields(displayName, username, errors))
                append(newPassword(username, context.passwordMinLength, errors["password"], errors["confirm"]))
            },
            actions = Actions(start = listOf(Action.Link("Sign in instead", "/login")), end = listOf(Action.Submit("Create account and join"))),
        )

    /** Used up, expired or revoked (an unknown token gets the generic 404 instead, so guessing reveals nothing). */
    fun noLongerWorks(context: AuthPages.Context): AuthHtml = AuthPages.page(
        context, "join-ended", "This invite link no longer works", context.plainIdentity(),
        lede = textOf("It was used up, it expired or it was revoked. Ask whoever sent it for a new one."),
        statusIcon = statusIcon("link_off"),
        actions = Actions(start = listOf(Action.Link("Go to ${context.serverName}", "/"))),
    )

    /** The person already joined through this link (no use spent). */
    fun alreadyJoined(context: AuthPages.Context, scopeName: String): AuthHtml = AuthPages.page(
        context, "join-done", "You’ve already joined", context.plainIdentity(),
        lede = textOf("You joined $scopeName with this link before."),
        statusIcon = statusIcon("check_circle", AuthKit.Tone.Ok),
        actions = Actions(end = listOf(Action.Link("Open Hiki", "/", ButtonKind.Filled))),
    )
}
