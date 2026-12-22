package io.hiki.server.admin

import io.hiki.core.access.OrgRole
import io.hiki.server.accounts.Html
import io.hiki.server.accounts.HtmlBuilder
import io.hiki.server.accounts.User
import io.hiki.server.accounts.html
import io.hiki.server.admin.AdminKit.avatar
import io.hiki.server.admin.AdminKit.choice
import io.hiki.server.admin.AdminKit.csrf
import io.hiki.server.admin.AdminKit.dialog
import io.hiki.server.admin.AdminKit.dialogActions
import io.hiki.server.admin.AdminKit.empty
import io.hiki.server.admin.AdminKit.hidden
import io.hiki.server.admin.AdminKit.hint
import io.hiki.server.admin.AdminKit.icon
import io.hiki.server.admin.AdminKit.iconLead
import io.hiki.server.admin.AdminKit.list
import io.hiki.server.admin.AdminKit.plain
import io.hiki.server.admin.AdminKit.row
import io.hiki.server.admin.AdminKit.submit
import io.hiki.server.admin.AdminKit.tag
import io.hiki.server.admin.AdminKit.txt
import kotlin.time.Instant

/**
 * The dialogs both viewers share (ui-admin-merged.md §1–§3; reference `ownerPickerDialog`, `makeOwnerConfirm`,
 * `removeOwnerConfirm`, `revokeAgentConfirm`, `revokePersonConfirm`, `revokeAllConfirm`): Make someone an Owner, Remove
 * Owner, and revoking agent keys. Server-rendered page states like every dialog of the panel.
 */
internal object AdminOwnerPages {
    /** The last-Owner rule's reason (accounts.md item 19: never below one Owner). */
    const val LAST_OWNER_REASON: String = "Make someone else Owner first"

    /** An account the picker offers: [role] in the organization, if any, and a supporting line. */
    class Candidate(val user: User, val role: OrgRole?, val support: String)

    fun keyWord(count: Int): String = "$count key${if (count == 1) "" else "s"}"

    /** M9.8: OAuth connections, counted like keys ("3 connections"). */
    fun connectionWord(count: Int): String = "$count connection${if (count == 1) "" else "s"}"

    /** "2 keys and 1 connection", "1 key", "3 connections": what a revoke stops (nothing: "no keys"). */
    fun credentialWords(keys: Int, connections: Int): String = when {
        keys > 0 && connections > 0 -> "${keyWord(keys)} and ${connectionWord(connections)}"
        connections > 0 -> connectionWord(connections)
        else -> keyWord(keys)
    }

    /** One agent's menu item: Revoke keys, Disconnect, or both. */
    fun revokeLabel(keys: Int, connections: Int): String = when {
        connections > 0 && keys > 0 -> "Disconnect and revoke keys"
        connections > 0 -> "Disconnect"
        else -> "Revoke keys"
    }

    fun revokeSub(keys: Int, connections: Int): String {
        val stops = listOfNotNull(
            when (keys) { 0 -> null; 1 -> "its key stops"; else -> "its $keys keys stop" },
            when (connections) { 0 -> null; 1 -> "its app is signed out"; else -> "its $connections apps are signed out" },
        ).joinToString(" and ")
        return stops.replaceFirstChar { it.uppercase() } + " at once; its access stays"
    }

    /** The tag of an organization role, read-only (Owners in primary; Members get none). */
    fun roleTag(role: OrgRole?): Html? = when (role) {
        OrgRole.Owner -> tag("Owner", "p", "workspace_premium")
        OrgRole.Admin -> tag("Admin")
        else -> null
    }

    // ---- Owners ----

    /**
     * Step 1 of Make someone an Owner: pick one (radio rows). A GET form back to the page with `dialog=make-owner&user=…`,
     * which opens the confirmation; [close] is the page (`/admin/owners` or `/admin/people`).
     */
    fun ownerPicker(candidates: List<Candidate>, organizationName: String, forAdminAccount: Boolean, close: String): Html = html {
        val lede = if (forAdminAccount) {
            "Owners manage $organizationName’s people, roles and settings with their own accounts. Pick a member. This gives you no access to pages."
        } else {
            "Owners can do everything Admins can, and also make and remove Owners and change $organizationName’s settings."
        }
        dialog("Make someone an Owner", close, body = plain(lede), wide = true) {
            element("form", "method" to "get", "action" to close.substringBefore('?')) {
                hidden("dialog", "make-owner")
                if (candidates.isEmpty()) {
                    empty("Everyone who can be an Owner already is one.")
                } else {
                    element("div", "class" to "choices") {
                        for ((index, candidate) in candidates.withIndex()) {
                            val roleLabel = when (candidate.role) {
                                OrgRole.Admin -> " · Admin"
                                null, OrgRole.Guest -> " · not a member yet"
                                else -> ""
                            }
                            choice("radio", "user", candidate.user.id.value, candidate.user.displayName, "@${candidate.user.username}$roleLabel · ${candidate.support}", checked = index == 0)
                        }
                    }
                }
                if (forAdminAccount) hint("Recorded in the server’s and $organizationName’s audit logs. Hiki sends no email: tell them yourself.")
                dialogActions(close) {
                    element("button", "type" to "submit", "class" to "btn tonal", "disabled" to candidates.isEmpty()) { text("Continue") }
                }
            }
        }
    }

    /** Step 2: what an Owner can do, then the post (Confirm it's you follows on the post when the last entry is old). */
    fun makeOwnerConfirm(token: String, user: User, role: OrgRole?, organizationName: String, forAdminAccount: Boolean, action: String, close: String): Html = html {
        val firstName = user.displayName.substringBefore(' ')
        dialog("Make ${user.displayName} an Owner?", close, body = plain("$firstName gets everything an Owner can do:"), wide = true) {
            list {
                row(txt("Make and remove Owners"), plain(if (forAdminAccount) "As long as one Owner is left" else "Including you, as long as one Owner is left"), iconLead("workspace_premium"))
                row(txt("Change $organizationName’s settings"), plain("Name and image, guests, public links"), iconLead("tune"))
                row(
                    txt("Read every shared workspace"),
                    plain(if (role == OrgRole.Admin) "$firstName already does, as an Admin" else "As Admins do. Personal workspaces stay private"),
                    iconLead("visibility"),
                )
            }
            hint("You’ll confirm it’s you first.")
            element("form", "method" to "post", "action" to action, "data-dialog-form" to true) {
                csrf(token)
                hidden("user", user.id.value)
                dialogActions(close) { submit("Make Owner") }
            }
        }
    }

    /** Remove Owner (or Step down, for yourself): they become Admin or Member; the remaining Owners are named. */
    fun removeOwnerDialog(token: String, user: User, owners: List<User>, self: Boolean, action: String, close: String): Html = html {
        val firstName = user.displayName.substringBefore(' ')
        val title = if (self) "Step down as Owner?" else "Remove ${user.displayName} as Owner?"
        val lede = if (self) "You keep your account, workspaces and groups. You become:" else "$firstName keeps the account, workspaces and groups. $firstName becomes:"
        dialog(title, close, body = plain(lede)) {
            element("form", "method" to "post", "action" to action, "data-dialog-form" to true) {
                csrf(token)
                element("div", "class" to "choices") {
                    choice("radio", "value", OrgRole.Admin.wireName, "Admin", "Manages members, guests, groups, workspaces and links", checked = true)
                    choice("radio", "value", OrgRole.Member.wireName, "Member", "Sees open workspaces and shares with the organization’s people", checked = false)
                }
                val remaining = owners.filter { it.id != user.id }
                if (remaining.isEmpty()) {
                    hint("$LAST_OWNER_REASON.")
                } else {
                    hint("${remaining.joinToString(", ") { it.displayName }} stay${if (remaining.size == 1) "s" else ""} Owner.")
                }
                dialogActions(close) {
                    element("button", "type" to "submit", "class" to "btn danger", "data-ok" to true, "disabled" to remaining.isEmpty()) { text("Remove Owner") }
                }
            }
        }
    }

    // ---- Agent keys ----

    private fun HtmlBuilder.keyRows(agents: List<AgentOverview>, now: Instant?, withAgentName: Boolean) {
        list {
            for (agent in agents) {
                for (key in agent.keys) {
                    row(
                        headline = txt(if (withAgentName) "${agent.name} · ${key.name}" else key.name),
                        support = plain("last used ${now?.let { AdminTimes.ago(key.lastUsedAt, it) } ?: "—"}"),
                        lead = if (withAgentName) agentAvatar() else iconLead("key"),
                    )
                }
            }
        }
    }

    fun agentAvatar(): Html = html { element("div", "class" to "lead s") { icon("smart_toy", "s24") } }

    /** One agent's keys (the Agents page's Revoke keys). */
    fun revokeAgentDialog(token: String, agent: AgentOverview, now: Instant, action: String, close: String): Html = html {
        val owner = agent.ownerName.substringBefore(' ')
        val count = agent.keys.size
        val connections = agent.connections
        val title = when {
            connections > 0 && count > 0 -> "Disconnect $owner’s ${agent.name} and revoke its keys?"
            connections > 0 -> "Disconnect $owner’s ${agent.name}?"
            else -> "Revoke $owner’s ${agent.name} keys?"
        }
        val apps = if (connections == 0) "" else " ${if (connections == 1) "The app connected through it is" else "The $connections apps connected through it are"} signed out (${agent.connectedVia.joinToString(", ")})."
        dialog(
            title, close,
            body = plain(
                ((if (count > 0) "Every client using ${if (count == 1) "this key" else "these keys"} stops at once." else "") + apps +
                    " ${agent.name} keeps its access, so $owner can create a new key or connect again in Account → Agents.").trim(),
            ),
        ) {
            if (count == 0 && connections == 0) empty("No working keys.") else if (count > 0) keyRows(listOf(agent), now, withAgentName = false)
            confirmForm(token, action, close, if (count == 0 && connections > 0) "Disconnect" else "Revoke ${credentialWords(count, connections)}", enabled = count + connections > 0)
        }
    }

    /** Every key of one person's agents (the Agents page's Revoke all keys; the admin account's account page). */
    fun revokePersonDialog(token: String, ownerName: String, agents: List<AgentOverview>, action: String, close: String, now: Instant? = null): Html = html {
        val first = ownerName.substringBefore(' ')
        val keys = agents.sumOf { it.keys.size }
        val connections = agents.sumOf { it.connections }
        dialog(
            if (connections > 0) "Revoke all of $first’s agent keys and connections?" else "Revoke all of $first’s agent keys?", close,
            body = plain(
                "${credentialWords(keys, connections)} of ${agents.size} agent${if (agents.size == 1) "" else "s"} stop working at once" +
                    (if (connections > 0) ": connected apps are signed out" else "") +
                    ". The agents keep their access; $first can create new keys${if (connections > 0) " or connect again" else ""}.",
            ),
        ) {
            if (keys + connections == 0) empty("No working keys.") else if (keys > 0) keyRows(agents, now, withAgentName = true)
            confirmForm(token, action, close, "Revoke ${credentialWords(keys, connections)}", enabled = keys + connections > 0)
        }
    }

    /** The admin account's Revoke all agent keys (for a leak or an incident). */
    fun revokeAllDialog(token: String, agents: List<AgentOverview>, action: String, close: String): Html = html {
        val keys = agents.sumOf { it.keys.size }
        val connections = agents.sumOf { it.connections }
        val owners = agents.map { it.ownerUserId }.distinct().size
        dialog(
            "Revoke every agent key on this server?", close,
            body = plain(
                "${credentialWords(keys, connections)} of ${agents.size} agent${if (agents.size == 1) "" else "s"}, owned by $owners ${if (owners == 1) "person" else "people"}, stop working at once" +
                    (if (connections > 0) " (connected apps are signed out)" else "") +
                    ". Agents keep their access; their owners create new keys or connect again in Account → Agents.",
            ),
        ) {
            element("div", "class" to "banner") {
                icon("warning", "s24")
                element("div", "class" to "body") { text("Use it for a leak or an incident. Every owner sees that their keys were revoked.") }
            }
            hint("You’ll confirm it’s you first.")
            confirmForm(token, action, close, "Revoke ${credentialWords(keys, connections)}", enabled = keys + connections > 0)
        }
    }

    private fun HtmlBuilder.confirmForm(token: String, action: String, close: String, label: String, enabled: Boolean) {
        element("form", "method" to "post", "action" to action, "data-dialog-form" to true) {
            csrf(token)
            dialogActions(close) {
                element("button", "type" to "submit", "class" to "btn danger", "data-ok" to true, "disabled" to !enabled) { text(label) }
            }
        }
    }

    /** A person's avatar for the Owners lists. */
    fun personAvatar(user: User): Html = avatar(user.displayName)
}
