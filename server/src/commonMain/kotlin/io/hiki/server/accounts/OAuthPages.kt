package io.hiki.server.accounts

import io.hiki.core.access.AccessLevel
import io.hiki.server.accounts.AuthKit.BannerKind
import io.hiki.server.accounts.AuthKit.ButtonKind
import io.hiki.server.accounts.AuthKit.Tone
import io.hiki.server.accounts.AuthKit.banner
import io.hiki.server.accounts.AuthKit.button
import io.hiki.server.accounts.AuthKit.group
import io.hiki.server.accounts.AuthKit.icon
import io.hiki.server.accounts.AuthKit.leadIcon
import io.hiki.server.accounts.AuthKit.linkButton
import io.hiki.server.accounts.AuthKit.note
import io.hiki.server.accounts.AuthKit.row
import io.hiki.server.accounts.AuthKit.statusIcon
import io.hiki.server.accounts.AuthKit.textOf
import io.hiki.server.accounts.AuthPages.Action
import io.hiki.server.accounts.AuthPages.Actions
import io.hiki.server.accounts.AuthPages.Context
import io.hiki.server.accounts.AuthPages.StepForm
import io.ktor.http.encodeURLParameter

/**
 * The OAuth pages (M9.8; ui-oauth.md, approved 2026-11-20; reference `Protiki/oauth-consent/oauth-consent.html`) in the
 * login-card kit: the consent page and its step-up (screens 1 and 2), Connected and Not connected (screen 4) and the
 * authorization endpoint's errors (screen 5). Signing in on the way (screen 3) is `/login` with the client in its lede.
 *
 * Everything works without script: "Change" (decision 1) is a plain link to the same page with the agents listed
 * (`agent=choose`), which `hiki.js` opens in place instead; "Whole workspaces" (decision 2) shows its picks through CSS
 * (`:has`); the Connected page goes on to the app with a `refresh` and links there too. Form fields, as `OAuthRoutes`
 * reads them: `request`, `csrf`, `action` (`allow` | `cancel`), `agent` (`new` | an agent id), `agentName`,
 * `allowWrite` (`true`), `accessmode` (`none` | `pick`) and `access:<workspaceId>` (`none` | `view` | `edit`).
 */
internal object OAuthPages {
    /** The promise every consent makes (screen 1). */
    private const val PROMISE = "It gets only what you share with it, never more than you can, never more than edit."

    /** The hidden form of "Use another account": signs out and comes back to the consent. */
    private const val OTHER_ACCOUNT_FORM = "otheraccount"

    /** The consent page for [view]: the step-up page when it only adds editing to a read-only connection (decision 7). */
    fun consent(context: Context, csrf: String, view: ConsentView, chooseAgent: Boolean = false, refusal: String? = null): AuthHtml {
        if (view.isStepUp) return stepUp(context, csrf, view, refusal)
        val request = view.request
        val trust = view.trust
        val name = request.client.name
        val consentPath = consentPathOf(request)
        val blocked = view.workspaces.filter { it.maxLevel == null }
        val body = html {
            val banners = ArrayList<Html>()
            if (refusal != null) banners += banner(BannerKind.Error, "error", first = banners.isEmpty()) { text(refusalMessage(refusal)) }
            if (trust.warning) {
                banners += banner(BannerKind.Warning, "warning", first = banners.isEmpty()) {
                    val namedApp = KnownOAuthApps.appNamed(name)
                    if (!trust.verified || namedApp == null) {
                        text("Hiki couldn’t check this app. Its name comes from the request itself, not from a checked address. Allow only if you’re sure you started this.")
                    } else {
                        text("It calls itself “$name”, but it connects from ")
                        element("b") { text(trust.domain) }
                        text(", not from ${namedApp.domains.first()}. Allow only if you’re sure you started this.")
                    }
                }
            } else if (trust.firstTime) {
                banners += banner(BannerKind.Info, "info", first = banners.isEmpty()) {
                    text("You haven’t connected ")
                    element("b") { text(trust.domain) }
                    text(" before. Allow only if you just started connecting from there.")
                }
            }
            if (blocked.isNotEmpty() && view.defaultAgent is AgentChoice.New) {
                banners += banner(BannerKind.Info, "info", first = banners.isEmpty()) {
                    text("You can’t add agents in ")
                    blocked.forEachIndexed { index, workspace ->
                        if (index > 0) text(if (index == blocked.lastIndex) " and " else ", ")
                        element("b") { text(workspace.name) }
                    }
                    text(": ${if (blocked.size == 1) "its" else "their"} Admins decide who may. You can connect $name, but you can’t share pages there with it.")
                }
            }
            banners.forEach(::append)
            append(clientGroup(view))
            append(accountGroup(context, view.user))
            append(scopeGroup(request.asksToWrite, stepUp = false))
            append(agentGroups(view, consentPath, chooseAgent))
            append(accessGroups(view, chooseAgent))
            append(note("Disconnect it any time in Account → Agents."))
        }
        return AuthPages.page(
            context, "oauth-consent", if (trust.warning) "Connect “$name”?" else "Connect $name?", context.identity("Connecting to"),
            lede = textOf("${if (trust.warning) "“$name”" else name} will act for you as an agent. $PROMISE"),
            form = StepForm(AUTHORIZE_PATH, csrf, hidden = listOf("request" to request.id)),
            body = body,
            actions = Actions(
                start = listOf(Action.Submit("Cancel", ButtonKind.Text, name = "action", value = "cancel", noValidate = true)),
                // Decision 6: an app that couldn't be checked gets the softer (tonal) Allow.
                end = listOf(Action.Submit("Allow", if (trust.warning) ButtonKind.Tonal else ButtonKind.Filled, name = "action", value = "allow")),
            ),
            hiddenForms = listOf(OTHER_ACCOUNT_FORM to StepForm("/logout", csrf, hidden = listOf("next" to consentPath))),
        )
    }

    /** Decision 7: the client already reads through the person's agent and now asks to edit too. */
    private fun stepUp(context: Context, csrf: String, view: ConsentView, refusal: String?): AuthHtml {
        val request = view.request
        val name = request.client.name
        val connection = requireNotNull(view.existingConnection)
        val agentName = view.agents.firstOrNull { it.id == connection.agentId }?.name ?: name
        return AuthPages.page(
            context, "oauth-stepup", "$name wants to edit too", context.identity("Connecting to"),
            lede = textOf("It can read now. Allow it to edit as well? Still only what you share with it, never more than you can."),
            form = StepForm(
                AUTHORIZE_PATH, csrf,
                hidden = listOf("request" to request.id, "agent" to connection.agentId.value, "allowWrite" to "true"),
            ),
            body = html {
                if (refusal != null) append(banner(BannerKind.Error, "error", first = true) { text(refusalMessage(refusal)) })
                append(
                    group(
                        "Connection",
                        items = listOf(
                            row(
                                clientLead(name), textOf(name),
                                textOf("${view.trust.domain} · connected ${AuthDates.dayMonth(connection.createdAt)} as your agent $agentName"), tall = true,
                            ),
                        ),
                    ),
                )
                append(scopeGroup(write = true, stepUp = true))
                append(note("It still edits only where you gave it Can edit. Give it more from each page’s Share button."))
            },
            actions = Actions(
                start = listOf(Action.Submit("Not now", ButtonKind.Text, name = "action", value = "cancel", noValidate = true)),
                end = listOf(Action.Submit("Allow editing", name = "action", value = "allow")),
            ),
        )
    }

    // ---- The consent's groups ----

    private fun consentPathOf(request: PendingAuthorization): String = "$AUTHORIZE_PATH?request=${request.id}"

    /** The client as a rounded square with its initial (no logo: nothing the client sends is shown as an image). */
    private fun clientLead(name: String): Html = html {
        element("span", "class" to "lead sq t") { text(name.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "?") }
    }

    private fun HtmlBuilder.tag(label: String, extraClass: String? = null, iconName: String? = null) {
        element("span", "class" to if (extraClass == null) "tag" else "tag $extraClass") {
            if (iconName != null) icon(iconName)
            text(label)
        }
    }

    /** Screens 1 and 2: the app, its checked domain (always shown), its state, and a loopback redirect's own row. */
    private fun clientGroup(view: ConsentView): Html {
        val request = view.request
        val trust = view.trust
        val name = request.client.name
        val headline = html {
            text(if (trust.warning) "“$name”" else name)
            when {
                !trust.verified -> tag("Not verified", "w", "warning")
                trust.nameMismatch -> tag("Name doesn’t match", "w", "warning")
                trust.firstTime -> tag("First time")
            }
        }
        val support = when {
            !trust.verified -> "${trust.domain} · its address couldn’t be checked"
            trust.local -> "${trust.domain} · a tool on your computer"
            // MCP security: name the redirect's host when it isn't the client's own.
            request.redirectHost != trust.domain -> "${trust.domain} · returns to ${request.redirectHost}"
            else -> trust.domain
        }
        val items = mutableListOf(row(clientLead(name), headline, textOf(support), tall = true))
        if (trust.local) {
            val authority = request.redirectUri.substringAfter("://").substringBefore('/').substringBefore('?')
            items += row(leadIcon("computer", tonal = false), textOf("Returns to this computer"), textOf("$authority · the answer never leaves this computer"), tall = true)
        }
        return group("App", items = items)
    }

    /** Acts as: the person, with "Use another account" (signs out, comes back here). */
    private fun accountGroup(context: Context, user: User): Html {
        val lead = html { element("span", "class" to "lead") { text(user.displayName.firstOrNull()?.uppercase() ?: "?") } }
        val other = button("Use another account", ButtonKind.Text, form = OTHER_ACCOUNT_FORM, noValidate = true)
        return group("Acts as", items = listOf(row(lead, textOf(user.displayName), textOf("@${user.username} · ${context.host}"), trail = other)))
    }

    /** What it may do: Read; Edit when asked, which the person can turn off (a switch, `allowWrite`). */
    private fun scopeGroup(write: Boolean, stepUp: Boolean): Html {
        val read = row(
            leadIcon("visibility", tonal = false),
            html { text("Read"); if (stepUp) tag("Already") },
            textOf("Search and read the pages it can reach"),
        )
        if (!write) return group("It may", items = listOf(read))
        val editSupport = "Change and add pages where it may edit; never share or delete forever"
        val edit = if (stepUp) {
            row(leadIcon("edit", tonal = false), html { text("Edit"); tag("New", "p") }, textOf(editSupport))
        } else {
            html {
                element("label", "class" to "citem state") {
                    append(leadIcon("edit", tonal = false))
                    element("div", "class" to "body") {
                        element("div", "class" to "headline") { text("Edit") }
                        element("div", "class" to "support") { text(editSupport) }
                    }
                    element("span", "class" to "swwrap") {
                        void("input", "type" to "checkbox", "role" to "switch", "name" to "allowWrite", "value" to "true", "checked" to true, "aria-label" to "Allow editing")
                        element("span", "class" to "switch", "aria-hidden" to "true") { icon("check") }
                    }
                }
            }
        }
        return group("It may", items = listOf(read, edit))
    }

    private fun agentLead(): Html = html { element("span", "class" to "lead s") { icon("smart_toy") } }

    /**
     * Decision 1, variant A: one line ("New agent: Claude", or the agent already connected to this client) with Change.
     * Change lists the new agent and the person's agents as radios: without script by loading `agent=choose`, with
     * script in place (`#agentline` goes, `#agentlist` is enabled and shown).
     */
    private fun agentGroups(view: ConsentView, consentPath: String, chooseAgent: Boolean): Html = html {
        val preselected = view.defaultAgent
        val firstName = view.user.displayName.substringBefore(' ')
        if (!chooseAgent) {
            element("div", "id" to "agentline") {
                val existing = (preselected as? AgentChoice.Existing)?.let { choice -> view.agents.firstOrNull { it.id == choice.agentId } }
                val headline = existing?.name ?: "New agent: ${view.defaultAgentName}"
                val support = if (existing != null) {
                    "Your agent · already connected to this app"
                } else {
                    "Shown as “${view.defaultAgentName} · $firstName’s agent” where it has access"
                }
                val change = if (view.agents.isEmpty()) {
                    null
                } else {
                    linkButton("Change", "$consentPath&agent=choose", attributes = listOf("data-agent-change" to true, "aria-controls" to "agentlist"))
                }
                append(group("Agent", items = listOf(row(agentLead(), textOf(headline), textOf(support), trail = change, tall = true))))
                void("input", "type" to "hidden", "name" to "agent", "value" to if (existing != null) existing.id.value else "new")
                void("input", "type" to "hidden", "name" to "agentName", "value" to view.defaultAgentName)
            }
        }
        if (!chooseAgent && view.agents.isEmpty()) return@html
        element("div", "id" to "agentlist", "hidden" to !chooseAgent) {
            val disabled = !chooseAgent
            val options = buildList {
                add(Triple("new", "New agent “${view.defaultAgentName}”", "Starts with what you give it below"))
                for (agent in view.agents) {
                    val connected = view.existingConnection?.agentId == agent.id
                    add(Triple(agent.id.value, agent.name, if (connected) "Your agent · already connected to this app" else "Your agent · keeps its access"))
                }
            }
            val checkedValue = when (preselected) {
                is AgentChoice.New -> "new"
                is AgentChoice.Existing -> preselected.agentId.value
            }
            val items = options.map { (value, headline, support) ->
                html {
                    element("label", "class" to "citem tall pick state") {
                        append(agentLead())
                        element("div", "class" to "body") {
                            element("div", "class" to "headline") { text(headline) }
                            element("div", "class" to "support") { text(support) }
                        }
                        void("input", "type" to "radio", "class" to "rb", "name" to "agent", "value" to value, "checked" to (value == checkedValue), "disabled" to disabled)
                    }
                }
            }
            append(group("Agent", "Use an agent of yours, or a new one for this app.", items))
            void("input", "type" to "hidden", "name" to "agentName", "value" to view.defaultAgentName, "disabled" to disabled)
        }
    }

    /**
     * Decision 2, variant C: "Nothing yet" (the default) or "Whole workspaces" (the picks, shown by CSS), never above the
     * person's own role; Can edit disabled with a reason for a read-only request. An existing agent keeps its own access.
     */
    private fun accessGroups(view: ConsentView, chooseAgent: Boolean): Html = html {
        // Which one shows follows the agent radios (CSS `:has`): an existing agent's "Keeps its access", or the new
        // agent's choices. The radios are on the page whenever the person has agents (listed, or hidden for Change).
        val agentRadios = chooseAgent || view.agents.isNotEmpty()
        element("div", "class" to "access-new") {
            val nothing = "Share pages with it from their Share button"
            if (view.workspaces.isEmpty()) {
                append(group("Access now", items = listOf(row(leadIcon("share", tonal = false), textOf("Nothing yet"), textOf(nothing)))))
                return@element
            }
            val modes = listOf(
                Triple("none", "Nothing yet", nothing),
                Triple("pick", "Whole workspaces", "Pick them now, as viewer or editor"),
            ).map { (value, headline, support) ->
                html {
                    element("label", "class" to "citem pick state") {
                        element("div", "class" to "body") {
                            element("div", "class" to "headline") { text(headline) }
                            element("div", "class" to "support") { text(support) }
                        }
                        void("input", "type" to "radio", "class" to "rb", "name" to "accessmode", "value" to value, "checked" to (value == "none"))
                    }
                }
            }
            append(group("Access now", items = modes))
            element("div", "class" to "wspicks") {
                append(
                    group(
                        intro = "Whole workspaces, never more than your own role.",
                        items = view.workspaces.map { workspaceRow(it, view) },
                        after = note("Lets it create top-level pages there. Take it back in Account → Agents."),
                    ),
                )
            }
        }
        if (agentRadios) {
            element("div", "class" to "access-keep") {
                append(
                    group(
                        "Access",
                        items = listOf(row(leadIcon("share", tonal = false), textOf("Keeps its access"), textOf("Change it from each page’s Share button."))),
                    ),
                )
            }
        }
    }

    private fun workspaceRow(workspace: ConsentWorkspace, view: ConsentView): Html = html {
        val lead = html { element("span", "class" to "lead sq") { text(AuthKit.initials(workspace.name)) } }
        val maxLevel = workspace.maxLevel
        if (maxLevel == null) {
            element("div", "class" to "citem tall dis") {
                append(lead)
                element("div", "class" to "body") {
                    element("div", "class" to "headline") { text(workspace.name) }
                    element("div", "class" to "support") { text("Admins decide who may add agents here") }
                }
            }
            return@html
        }
        val roleText = when {
            workspace.personal -> "Personal · yours"
            maxLevel == AccessLevel.Edit -> "You can edit here"
            else -> "You can view here"
        }
        val editWhy = when {
            !view.request.asksToWrite -> "${view.request.client.name} asked to read only"
            maxLevel != AccessLevel.Edit -> "Never more than you: you can view here"
            else -> null
        }
        element("div", "class" to "citem wsrow") {
            append(lead)
            element("div", "class" to "body") {
                element("div", "class" to "headline") { text(workspace.name) }
                element("div", "class" to "support") { text("$roleText · whole workspace") }
            }
            element("div", "class" to "lvlpick", "role" to "radiogroup", "aria-label" to workspace.name) {
                for ((value, label, why) in listOf(Triple("none", "No access", null), Triple("view", "Can view", null), Triple("edit", "Can edit", editWhy))) {
                    element("label", "data-why" to why, "title" to why) {
                        void(
                            "input", "type" to "radio", "name" to "access:${workspace.workspaceId}", "value" to value,
                            "checked" to (value == "none"), "disabled" to (why != null), "aria-label" to "$label: ${workspace.name}",
                        )
                        element("span", "class" to "seg") {
                            icon("check")
                            text(label)
                        }
                    }
                }
            }
        }
    }

    private fun refusalMessage(reason: String): String = when (reason) {
        "invalidName" -> "Enter an agent name of 1 to ${io.hiki.core.accounts.AgentLimits.MAX_NAME_LENGTH} characters."
        "tooManyAgents" -> "You have the most agents allowed. Pick one of your agents, or delete one first."
        "agentNotFound" -> "That agent doesn’t exist any more. Pick another one."
        "guestAccount" -> "As a guest you can connect apps only once a page shared with you allows agents."
        else -> "This can’t be done with this account."
    }

    // ---- Done (screen 4) ----

    /** The indeterminate progress and the manual way back, for a page that goes on to [returnUrl] by itself. */
    private fun returning(label: String, returnUrl: String, progress: Boolean = true): Html = html {
        if (progress) {
            element("div", "class" to "lpi ind", "role" to "progressbar", "aria-label" to "Returning") {
                element("i")
                element("i")
            }
        }
        element("p", "class" to "gnote back") {
            text("Still here after a few seconds? ")
            element("a", "id" to "return", "href" to returnUrl) { text(label) }
        }
    }

    /**
     * Connected: what was set up, then back to the client ([returnUrl], the validated redirect with the code). A local
     * tool ([ClientTrust.local]) gets "You can close this tab" (its own page takes over on this computer).
     */
    fun connected(context: Context, clientName: String, trust: ClientTrust, summary: ConnectedSummary, workspaceNames: Map<String, String>, returnUrl: String): AuthHtml {
        val access = when {
            summary.steppedUp -> "Your agent · can now read and edit"
            !summary.newAgent -> "Your agent · keeps its access"
            summary.grantedWorkspaces.isEmpty() -> "New agent · No access yet: share pages with it from their Share button"
            else -> "New agent · " + summary.grantedWorkspaces.entries.joinToString(", ") { (workspaceId, level) ->
                "${if (level == AccessLevel.Edit) "Can edit" else "Can view"} on ${workspaceNames[workspaceId] ?: "a workspace"} (whole workspace)"
            }
        }
        val setUp = group("Set up", items = listOf(row(agentLead(), textOf(summary.agentName), textOf(access), tall = true)))
        val title = if (summary.steppedUp) "$clientName can edit now" else "Connected"
        return AuthPages.page(
            context, "oauth-done", title, context.identity("Signed in to"),
            lede = textOf(if (trust.local) "Go back to $clientName. You can close this tab." else "Returning to $clientName…"),
            statusIcon = statusIcon("check_circle", Tone.Ok),
            body = html {
                append(setUp)
                append(returning(if (trust.local) "Return to $clientName" else "Return to ${trust.domain}", returnUrl, progress = !trust.local))
            },
            refreshTo = returnUrl,
        )
    }

    /** Cancel ("Not now"): the client hears `access_denied`; the page goes back to it. */
    fun cancelled(context: Context, clientName: String, trust: ClientTrust, returnUrl: String): AuthHtml = AuthPages.page(
        context, "oauth-cancelled", "Not connected", context.identity("Signed in to"),
        lede = textOf("$clientName got no access. Returning to $clientName…"),
        statusIcon = statusIcon("block"),
        body = returning(if (trust.local) "Return to $clientName" else "Return to ${trust.domain}", returnUrl),
        refreshTo = returnUrl,
    )

    // ---- Errors (screen 5) ----

    /** The client or its redirect can't be trusted: one generic page that names no app and links nowhere (RFC 6749 §4.1.2.1). */
    fun invalidRequest(context: Context): AuthHtml = AuthPages.status(
        context, "oauth-invalid", "This request isn’t valid", "Start connecting again in the app you came from.", "error", Tone.Error,
    )

    /** The request ran out: "Back to <client>" (with `access_denied`) while its client is still known ([back]). */
    fun expired(context: Context, back: Pair<String, String>? = null): AuthHtml = AuthPages.status(
        context, "oauth-expired", "This request expired",
        if (back != null) "Requests last 10 minutes. Connect again from ${back.first}." else "Requests last 10 minutes. Start connecting again from the app.",
        "timer_off",
        actions = back?.let { (clientName, url) -> Actions(end = listOf(Action.Link("Back to $clientName", url, ButtonKind.Tonal))) },
    )

    /** The admin account can't connect apps: agents belong to people (Switch account signs in with one's own). */
    fun notForThisAccount(context: Context, clientName: String? = null, consentPath: String? = null): AuthHtml = AuthPages.page(
        context, "oauth-admin", "This account can’t connect agents", context.identity("Signed in to"),
        lede = textOf("It only administers the server. Agents belong to people: sign in with your own account to connect ${clientName ?: "the app"}."),
        statusIcon = statusIcon("admin_panel_settings"),
        body = group(
            "Signed in as",
            items = listOf(row(leadIcon("admin_panel_settings"), textOf("Server admin"), textOf("administers the server only"))),
        ),
        actions = Actions(end = listOf(Action.Link("Switch account", "/login" + (consentPath?.let { "?next=" + it.encodeURLParameter() } ?: ""), ButtonKind.Filled))),
    )

    fun limited(context: Context, refused: Refused): AuthHtml = AuthPages.status(
        context, "oauth-limited", "Too many attempts", refused.message, "hourglass_top",
    )
}
