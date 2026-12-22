package io.hiki.server.admin

import io.hiki.server.accounts.Html
import io.hiki.server.accounts.RegisteredWorkspace
import io.hiki.server.accounts.User
import io.hiki.server.accounts.html
import io.hiki.server.admin.AdminKit.choice
import io.hiki.server.admin.AdminKit.copyRow
import io.hiki.server.admin.AdminKit.csrf
import io.hiki.server.admin.AdminKit.dialog
import io.hiki.server.admin.AdminKit.dialogActions
import io.hiki.server.admin.AdminKit.field
import io.hiki.server.admin.AdminKit.hidden
import io.hiki.server.admin.AdminKit.hint
import io.hiki.server.admin.AdminKit.icon
import io.hiki.server.admin.AdminKit.selectField
import io.hiki.server.admin.AdminKit.submit
import io.hiki.server.admin.backups.BackupInfo

/**
 * The dialogs of the admin pages (the mockup's `dialog`, `withReauth`, `ACTIONS`): each is the page it belongs to in a
 * state (`?dialog=…`), so it works without the script, which shows it in place. Confirming is a FilledTonal button
 * (destructive: `errorContainer`), the others are Text buttons; Cancel links back to the page.
 */
internal object AdminDialogs {
    /** A form inside a dialog: its action and the CSRF token. */
    private fun io.hiki.server.accounts.HtmlBuilder.dialogForm(action: String, token: String, multipart: Boolean = false, body: io.hiki.server.accounts.HtmlBuilder.() -> Unit) {
        element("form", "method" to "post", "action" to action, "enctype" to if (multipart) "multipart/form-data" else null, "data-dialog-form" to true) {
            csrf(token)
            body()
        }
    }

    private fun io.hiki.server.accounts.HtmlBuilder.formError(message: String?) {
        if (message != null) element("p", "class" to "form-error", "role" to "alert") { text(message) }
    }

    /**
     * "Confirm it's you" (ui-admin.md "Re-authentication"): the password, and an authenticator code if enrolled. It posts
     * to [action] with [fields] (the interrupted form's own fields, so the action continues), or to `/admin/reauth` with
     * `next` for a dialog that needs it first.
     */
    fun reauth(token: String, what: String, action: String, fields: List<Pair<String, String>>, needsCode: Boolean, closeHref: String, passwordError: String?, codeError: String?, banner: String?): Html = html {
        dialog(
            "Confirm it’s you", closeHref, "lock",
            body = html {
                element("b") { text(what) }
                text(" is a sensitive action. Enter your password${if (needsCode) " and a code from your authenticator" else ""}. You won’t be asked again for 10 minutes.")
            },
        ) {
            dialogForm(action, token) {
                for ((name, value) in fields) hidden(name, value)
                formError(banner)
                field("Password", "reauthPassword", type = "password", autocomplete = "current-password", error = passwordError, required = true, autofocus = true)
                if (needsCode) field("Authenticator code", "reauthCode", placeholder = "6 digits or a recovery code", inputMode = "numeric", autocomplete = "one-time-code", error = codeError)
                dialogActions(closeHref) { submit("Continue") }
            }
        }
    }

    /** Create account (ui-admin-merged.md §1): a person's account, a member of the organization; no roles here. */
    fun createAccount(token: String, closeHref: String, username: String?, displayName: String?, errors: Map<String, String>, organizationName: String = "the organization"): Html = html {
        dialog("Create account", closeHref, body = html { text("You choose the username; they set their own password through a one-time setup link. They join $organizationName as a member.") }) {
            dialogForm("/admin/users", token) {
                formError(errors["form"])
                field("Username", "username", username, placeholder = "3–32 chars: a–z 0–9 . _ -", error = errors["username"], required = true, autofocus = true)
                field("Display name", "displayName", displayName, error = errors["displayName"], required = true)
                hint("No roles or workspaces here: $organizationName’s Owners and Admins add them to groups and workspaces.")
                dialogActions(closeHref) { submit("Create") }
            }
        }
    }

    /** What an invite's account will be (guest-accounts.md §2): the Account button group's choice and the guest's remove-after. */
    class InviteKind(val guest: Boolean = false, val removeAfter: String? = null, val removeAfterDate: String? = null)

    /** Remove after (★Q6): the select's values; "date" shows the date field. */
    val REMOVE_AFTER_OPTIONS = listOf("never" to "Never", "30" to "In 30 days", "90" to "In 90 days", "date" to "On a date…")

    /**
     * Invite someone (the admin account; Owners and Admins from People → Invite, [action]): the **Account** connected
     * button group Member | Guest first (guest-accounts.md §2). Guest hides the workspace rows ([workspaces] null: the
     * dialog has none) and shows Remove the account. Radios styled as the group, so the switch works without the script
     * (`:has()` in hiki-admin.css hides the other kind's rows).
     */
    fun invite(
        token: String,
        closeHref: String,
        workspaces: List<RegisteredWorkspace>?,
        username: String?,
        workspaceId: String?,
        days: String?,
        errors: Map<String, String>,
        kind: InviteKind = InviteKind(),
        action: String = "/admin/invites",
    ): Html = html {
        val lede = html {
            element("span", "class" to "if-member") { text("Creates a single-use link. Hiki sends no email, so pass it on yourself.") }
            element("span", "class" to "if-guest") {
                text("Creates a single-use link for a ")
                element("b") { text("guest account") }
                text(": no personal workspace, it sees only what people share with it. Hiki sends no email, so pass it on yourself.")
            }
        }
        dialog("Invite someone", closeHref, wide = true, body = lede) {
            element("form", "method" to "post", "action" to action, "data-dialog-form" to true, "class" to "invite-form") {
                csrf(token)
                // The page to come back to once the link has been shown.
                hidden("back", closeHref.substringBefore('?'))
                formError(errors["form"])
                element("p", "class" to "flabel") { text("Account") }
                radioGroup("account", listOf("member" to "Member", "guest" to "Guest"), if (kind.guest) "guest" else "member")
                field("Username", "username", username, placeholder = "Optional, leave empty to let them choose", error = errors["username"], autofocus = true)
                if (workspaces != null) {
                    element("div", "class" to "if-member") {
                        // A Member account always joins the server's organization as a Member (item 14, at sign-up), so
                        // the workspace is joined as a member of the organization; no separate checkbox (2026-12-01).
                        selectField("Also join a workspace", "workspace", listOf("" to "No workspace") + workspaces.map { it.id to "${it.name} · Editor" }, workspaceId)
                    }
                }
                element("div", "class" to "if-guest remove-after") {
                    selectField("Remove the account", "removeAfter", REMOVE_AFTER_OPTIONS, kind.removeAfter ?: "90")
                    element("div", "class" to "if-date") {
                        dateField("Remove on", "removeAfterDate", kind.removeAfterDate, errors["removeAfterDate"])
                    }
                }
                selectField("Link expires", "days", listOf("1" to "In 1 day", "7" to "In 7 days", "30" to "In 30 days"), days ?: "7")
                dialogActions(closeHref) { submit("Create invite link") }
            }
        }
    }

    /** Radios shown as an M3 connected button group (the label is the button; the checked one is selected). */
    private fun io.hiki.server.accounts.HtmlBuilder.radioGroup(name: String, options: List<Pair<String, String>>, selected: String) {
        element("div", "class" to "bgroup radios full", "role" to "radiogroup") {
            for ((value, label) in options) {
                element("label") {
                    void("input", "type" to "radio", "name" to name, "value" to value, "checked" to (value == selected))
                    text(label)
                }
            }
        }
    }

    /** A date field (`<input type="date">`, the browser's picker) in the outlined field style; its error under it. */
    private fun io.hiki.server.accounts.HtmlBuilder.dateField(label: String, name: String, value: String?, error: String?) {
        val id = "f-$name"
        element("div", "class" to if (error != null) "field invalid" else "field") {
            element("label", "for" to id) { text(label) }
            void("input", "id" to id, "name" to name, "type" to "date", "value" to value, "aria-invalid" to if (error != null) "true" else null)
            if (error != null) element("div", "class" to "err") { text(error) }
        }
    }

    /**
     * Remove after on a guest's account page (★Q6): a date ([current], `yyyy-mm-dd`), or Never (a second form posting an
     * empty `removeAfterDate`, which clears it; guest-accounts.md §10.1). On the date the account is disabled and the
     * admin account is offered Delete.
     */
    fun removeAfter(token: String, user: User, closeHref: String, current: String?, error: String?): Html = html {
        val action = "/admin/users/${user.id.value}/remove-after"
        dialog("Remove ${user.displayName}’s account", closeHref, body = html { text("On the date the account is disabled: sessions end, shares stay but do nothing. Then you’re offered Delete.") }) {
            // Never: its own (empty) form, submitted by the button in the action row.
            if (current != null) {
                element("form", "method" to "post", "action" to action, "id" to "remove-after-never", "class" to "inline") {
                    csrf(token)
                    hidden("removeAfterDate", "")
                }
            }
            dialogForm(action, token) {
                dateField("Remove on", "removeAfterDate", current, error)
                dialogActions(closeHref) {
                    if (current != null) element("button", "type" to "submit", "form" to "remove-after-never", "class" to "btn text") { text("Never remove") }
                    submit("Save")
                }
            }
        }
    }

    /**
     * Delete an account (★Q11): what happens, then "Also erase the name" (off by default) for a person who asks to be
     * forgotten; what they wrote stays under "Name (deleted)", or "Former user" with the box ticked.
     */
    fun deleteAccount(token: String, user: User, sharesCount: Int?, closeHref: String, action: String): Html = html {
        val shares = sharesCount?.let { " Their $it page share${if (it == 1) " is" else "s are"} removed." } ?: ""
        dialog(
            "Delete ${user.displayName}’s account?", closeHref, "delete",
            body = html {
                text("Their sessions end and the account can’t sign in again. What they wrote stays, under ")
                element("b") { text("${user.displayName} (deleted)") }
                text(".$shares The username stays reserved. This can’t be undone.")
            },
        ) {
            dialogForm(action, token) {
                choice("checkbox", "eraseName", "on", "Also erase the name", "Shown as “Former user” instead", checked = false)
                dialogActions(closeHref) { submit("Delete", danger = true) }
            }
        }
    }

    /** A link shown once (setup, invite, reset). */
    fun linkReady(title: String, iconName: String, body: String, url: String, closeHref: String): Html = html {
        dialog(title, closeHref, iconName, body = html { text(body) }) {
            copyRow(url)
            dialogActions(null) {
                element("a", "class" to "btn tonal", "href" to closeHref, "data-close" to true, "data-ok" to true, "role" to "button") { text("Done") }
            }
        }
    }

    /** A confirmation with one form button ([danger]: the destructive tone). */
    fun confirm(token: String, title: String, body: String, action: String, confirmLabel: String, closeHref: String, danger: Boolean = false, iconName: String? = null, fields: Map<String, String> = emptyMap(), closeOnSubmit: Boolean = false): Html = html {
        dialog(title, closeHref, iconName, body = html { text(body) }) {
            element("form", "method" to "post", "action" to action, "data-dialog-form" to true, "data-close-on-submit" to closeOnSubmit) {
                csrf(token)
                for ((name, value) in fields) hidden(name, value)
                dialogActions(closeHref) { submit(confirmLabel, danger = danger) }
            }
        }
    }

    fun rename(token: String, user: User, closeHref: String, value: String?, error: String?): Html = html {
        dialog("Change display name", closeHref, body = html { text("Shown to people they share with and in member lists. @${user.username} doesn’t change.") }) {
            dialogForm("/admin/users/${user.id.value}/name", token) {
                field("Display name", "displayName", value ?: user.displayName, error = error, required = true, autofocus = true)
                dialogActions(closeHref) { submit("Save") }
            }
        }
    }

    fun serverName(token: String, closeHref: String, value: String, error: String?): Html = html {
        dialog("Server name", closeHref, body = html { text("Shown on sign-in pages, in authenticator apps and in the apps’ server list.") }) {
            dialogForm("/admin/server/name", token) {
                field("Name", "serverName", value, error = error, required = true, autofocus = true, maxLength = 64)
                dialogActions(closeHref) { submit("Save") }
            }
        }
    }

    /**
     * The server image (ui-login.md "Server image"): choose a PNG, JPEG or WebP; the script shows a crop square (drag,
     * zoom) and prepares the 256 × 256 pixels on submit (deploy.md D1); without the script an image is refused. Remove when one is set.
     */
    fun serverImage(token: String, closeHref: String, currentUrl: String?, error: String?): Html = html {
        dialog("Server image", closeHref, body = html { text("A square image, shown round or with rounded corners. PNG, JPEG or WebP, up to 1 MB. Your browser crops and scales it; the server stores its own copy.") }) {
            dialogForm("/admin/server/image", token, multipart = true) {
                formError(error)
                element("div", "class" to "crop", "data-crop" to true, "hidden" to true) {
                    void("img", "alt" to "", "data-crop-image" to true)
                }
                void("input", "type" to "range", "class" to "crop-zoom", "min" to "1", "max" to "4", "step" to "0.01", "value" to "1", "aria-label" to "Zoom", "data-crop-zoom" to true, "hidden" to true)
                for (name in listOf("cropX", "cropY", "cropSize")) void("input", "type" to "hidden", "name" to name, "value" to "", "data-$name" to true)
                element("label", "class" to "dropzone", "data-dropzone" to true) {
                    icon("upload_file", "s24")
                    element("span", "class" to "chosen-wrap") {
                        element("span") {
                            text("Drop an image here or ")
                            element("span", "class" to "pick") { text("choose a file") }
                        }
                        element("span", "class" to "chosen", "data-chosen" to true) {}
                    }
                    void("input", "type" to "file", "name" to "icon", "accept" to "image/png,image/jpeg,image/webp", "required" to true)
                }
                dialogActions(closeHref) { submit("Save") }
            }
            if (currentUrl != null) {
                element("form", "method" to "post", "action" to "/admin/server/image/remove", "class" to "list-gap") {
                    csrf(token)
                    element("button", "type" to "submit", "class" to "btn text danger") { text("Remove the image") }
                }
            }
        }
    }

    fun retention(token: String, closeHref: String, keepDaily: Int, keepWeekly: Int): Html = html {
        dialog("Keep backups", closeHref, body = html { text("Older scheduled backups are removed after each scheduled backup. Manual, safety and uploaded backups stay until you delete them.") }) {
            dialogForm("/admin/settings", token) {
                hidden("key", "retention")
                hidden("back", Area.Backups.path)
                selectField("Daily backups", "keepDaily", (1..30).map { it.toString() to "$it" }, keepDaily.toString())
                selectField("Weekly backups (Sundays)", "keepWeekly", (0..12).map { it.toString() to "$it" }, keepWeekly.toString())
                dialogActions(closeHref) { submit("Save") }
            }
        }
    }

    /** "Restore from <time>?" (A33): one workspace (pick it) or the whole server, with what each does. */
    fun restore(token: String, closeHref: String, backup: BackupInfo, label: String, present: Set<String>, error: String?): Html = html {
        dialog("Restore from $label?", closeHref, wide = true) {
            dialogForm("/admin/backups/${backup.id}/restore", token) {
                formError(error)
                val restorable = backup.workspaces.filter { it.first in present }
                choice("radio", "scope", "workspace", "One workspace", "Closed for writes for a few seconds, then reopened. Devices are asked “Use the server’s workspace?”", checked = restorable.isNotEmpty(), disabled = restorable.isEmpty())
                if (restorable.isNotEmpty()) {
                    selectField("Workspace", "workspace", restorable.map { it.first to it.second }, restorable.first().first, extraClass = "indent")
                } else {
                    element("p", "class" to "hint") { text("None of this backup’s workspaces is on the server now. Restore the whole server to bring them back.") }
                }
                choice(
                    "radio", "scope", "server", "The whole server",
                    if (backup.hasAccounts) "Includes accounts. Maintenance mode for under a minute: everyone is disconnected, then reconnects. You may have to sign in again." else "This backup holds one workspace only.",
                    checked = restorable.isEmpty() && backup.hasAccounts, disabled = !backup.hasAccounts,
                )
                element("p", "class" to "list-gap") {
                    icon("shield", "s18")
                    text(" A safety backup of what’s replaced is taken first.")
                }
                dialogActions(closeHref) { submit("Restore") }
            }
        }
    }

    fun upload(token: String, closeHref: String, error: String?, limitBytes: Long): Html = html {
        dialog("Restore from a file", closeHref, body = html { text("Upload a .tar made by Hiki (at most ${formatBytes(limitBytes)}). It is checked (checksums, integrity, schema version) before anything is replaced.") }) {
            dialogForm("/admin/backups/upload", token, multipart = true) {
                formError(error)
                element("label", "class" to "dropzone", "data-dropzone" to true) {
                    icon("upload_file", "s24")
                    element("span", "class" to "chosen-wrap") {
                        element("span") {
                            text("Drop a backup here or ")
                            element("span", "class" to "pick") { text("choose a file") }
                        }
                        element("span", "class" to "chosen", "data-chosen" to true) {}
                    }
                    void("input", "type" to "file", "name" to "archive", "accept" to ".tar,application/x-tar", "required" to true)
                }
                dialogActions(closeHref) { submit("Check file") }
            }
        }
    }

    fun why(closeHref: String, user: User, reach: AdminPanel.Reach?): Html = html {
        dialog("Why ${user.displayName} can reach ${reach?.workspace?.name ?: "this workspace"}", closeHref, wide = true) {
            AdminKit.run {
                list {
                    if (reach == null) {
                        row(plain("No access"), plain("${user.displayName} isn’t listed for this workspace."), iconLead("block", "s"))
                    } else if (!reach.guest) {
                        row(
                            plain("Workspace role: ${reach.role}"),
                            plain(
                                when (reach.role) {
                                    "Admin" -> "Full on every page, can’t be restricted"
                                    "Editor" -> "Baseline Full or Edit on every page"
                                    "Viewer" -> "Baseline View on every page"
                                    else -> "Baseline of the role"
                                } + " · ${reach.source}",
                            ),
                            iconLead("badge", "s"),
                        )
                        row(plain("Result"), plain("${reach.total} pages: ${reach.full} full, ${reach.edit} edit, ${reach.view} view (restrictions below the role included)"), iconLead("manage_search", "s"))
                    } else {
                        row(plain("Page grants"), plain("${reach.total} pages reached through grants on pages and their subpages: ${reach.full} full, ${reach.edit} edit, ${reach.view} view"), iconLead("share", "t"))
                        row(plain("Type definitions shared along"), plain("The schema of the types on those pages, read-only"), iconLead("category", "s"))
                    }
                }
            }
            element("p", "class" to "hint") { text("explainAccess() · reachOf() · page ids instead of titles for server admins") }
            dialogActions(null) {
                element("a", "class" to "btn tonal", "href" to closeHref, "data-close" to true, "data-ok" to true, "role" to "button") { text("Close") }
            }
        }
    }
}
