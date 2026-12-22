package io.hiki.server.admin

import io.hiki.server.accounts.AccountDetail
import io.hiki.server.accounts.AccountSummary
import io.hiki.server.accounts.AuditEvent
import io.hiki.server.accounts.GuestPages
import io.hiki.server.accounts.Html
import io.hiki.server.accounts.HtmlBuilder
import io.hiki.server.accounts.IdentitySettings
import io.hiki.server.accounts.InviteSummary
import io.hiki.server.accounts.RegisteredWorkspace
import io.hiki.server.accounts.ServerRole
import io.hiki.server.accounts.SessionKind
import io.hiki.server.accounts.SessionSummary
import io.hiki.server.accounts.PasswordPolicy
import io.hiki.server.accounts.TwoFactorRequirement
import io.hiki.server.accounts.User
import io.hiki.server.accounts.UserFilter
import io.hiki.server.accounts.UserStatus
import io.hiki.server.accounts.classes
import io.hiki.server.accounts.html
import io.hiki.server.admin.AdminKit.actionButton
import io.hiki.server.admin.AdminKit.avatar
import io.hiki.server.admin.AdminKit.bar
import io.hiki.server.admin.AdminKit.buttonGroup
import io.hiki.server.admin.AdminKit.chevron
import io.hiki.server.admin.AdminKit.chip
import io.hiki.server.admin.AdminKit.empty
import io.hiki.server.admin.AdminKit.hint
import io.hiki.server.admin.AdminKit.icon
import io.hiki.server.admin.AdminKit.iconHtml
import io.hiki.server.admin.AdminKit.iconLead
import io.hiki.server.admin.AdminKit.initials
import io.hiki.server.admin.AdminKit.legend
import io.hiki.server.admin.AdminKit.linkButton
import io.hiki.server.admin.AdminKit.list
import io.hiki.server.admin.AdminKit.menu
import io.hiki.server.admin.AdminKit.pageHead
import io.hiki.server.admin.AdminKit.percent
import io.hiki.server.admin.AdminKit.plain
import io.hiki.server.admin.AdminKit.reachBar
import io.hiki.server.admin.AdminKit.row
import io.hiki.server.admin.AdminKit.section
import io.hiki.server.admin.AdminKit.switchForm
import io.hiki.server.admin.AdminKit.tag
import io.hiki.server.admin.AdminKit.tile
import io.hiki.server.admin.AdminKit.txt
import io.hiki.server.admin.backups.BackupInfo
import io.hiki.server.admin.backups.BackupKind
import io.hiki.server.admin.backups.BackupSchedule
import io.hiki.server.admin.backups.RunningBackup
import io.ktor.http.encodeURLParameter
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

/**
 * The pane content of the admin account's areas (ui-admin-merged.md §1; reference `serverPage`), and the share links and
 * Who has access lists the Owners' pages reuse. Pure functions of the data the routes load; the wording is the
 * reference's. The admin account sees names, ids and counts, never page titles or text (A30).
 */
internal object AdminPages {
    /** What every page builder needs: the CSRF token for its forms and "now" for relative times. */
    class Context(val csrf: String, val now: Instant, val host: String, val selfUserId: String)

    private const val SETTINGS = "/admin/settings"

    // ---- Overview ----

    class OverviewData(
        val uptime: String,
        val warnings: List<AdminPanel.Warning>,
        val memory: ProcessMemory?,
        val disk: DiskSpace?,
        val sockets: Int?,
        val sync: AdminPanel.SyncTotals,
        val lastBackup: BackupInfo?,
        val lastBackupFailed: Boolean,
        val nextBackup: Instant?,
        val workspaceCount: Int,
        val databaseBytes: Long,
        val users: Triple<Int, Int, Int>,
        val links: Pair<Int, Int>,
        val sessions: Int,
        /** False while a person's account still runs the server ("Not now", ui-admin-merged.md §4): that viewer is a person. */
        val viewedByAdminAccount: Boolean = true,
        /** Guest accounts near their remove-after date or disabled on it (guest-accounts.md §7, ★Q6 A). */
        val guestsDue: List<GuestPages.DueGuest> = emptyList(),
    )

    fun overview(context: Context, data: OverviewData): Html = html {
        pageHead("Overview", plain("${context.host} · running for ${data.uptime}"))
        if (data.guestsDue.isNotEmpty()) element("div", "class" to "stack") { guestsDue(context, data.guestsDue) }
        if (data.warnings.isNotEmpty()) {
            element("div", "class" to "stack") {
                for (warning in data.warnings) {
                    element("div", "class" to classes("banner", if (warning.info) "info" else null)) {
                        icon(warning.iconName, "s24")
                        element("div", "class" to "body") {
                            if (warning.bold != null) element("b") { text(warning.bold) }
                            text(warning.text)
                        }
                        append(linkButton(warning.href, warning.actionLabel, "text"))
                    }
                }
            }
            for (note in data.warnings.mapNotNull { it.note }) hint(note)
        }
        section("Server health") {
            element("div", "class" to "tiles") {
                val memory = data.memory
                if (memory != null) {
                    val total = memory.totalBytes
                    tile("Memory (RSS)", formatBytes(memory.residentBytes), "memory", total?.let { percent(memory.residentBytes.toDouble(), it.toDouble()) }, total?.let { plain("of ${formatBytes(it)}") })
                } else {
                    tile("Memory (RSS)", "—", "memory", support = plain("not available on this system"))
                }
                val disk = data.disk
                if (disk != null) tile("Disk free", formatBytes(disk.free), "hard_drive", disk.usedPercent, plain("${disk.usedPercent} % used")) else tile("Disk free", "—", "hard_drive")
                tile("Live sockets", (data.sockets ?: 0).toString(), "cable", support = plain("${data.sessions} signed-in session${if (data.sessions == 1) "" else "s"}"))
                tile("Live replicas", data.sync.replicas.toString(), "sync", support = plain("max lag ${data.sync.maxLag} operation${if (data.sync.maxLag == 1L) "" else "s"}"))
                val backup = data.lastBackup
                tile(
                    "Last backup", backup?.let { AdminTimes.ago(it.createdAt, context.now) } ?: "none", "backup",
                    support = html {
                        when {
                            data.lastBackupFailed -> append(tag("Failed", "e", "error"))
                            backup != null -> append(tag("OK", "ok", "check"))
                        }
                        text(data.nextBackup?.let { " next ${CivilTime.local(it).clock}" } ?: " schedule off")
                    },
                )
                tile("Databases", "${data.workspaceCount} + 1", "database", support = plain("workspaces + accounts.db · ${formatBytes(data.databaseBytes)}"))
            }
        }
        section("Sync since start", note = "SyncService.health() · ${data.sync.openWorkspaces} open") {
            list {
                val sync = data.sync
                row(plain("Feeds served"), plain("${formatCount(sync.feeds - sync.fullFeeds)} incremental · ${formatCount(sync.fullFeeds)} full · ${formatCount(sync.abortedFeeds)} aborted"), iconLead("download"), mono(formatCount(sync.feeds)))
                row(plain("Operations pushed"), plain("${formatCount(sync.accepted)} accepted · ${formatCount(sync.duplicate)} duplicate · ${formatCount(sync.rejected)} rejected"), iconLead("upload"), mono(formatCount(sync.accepted + sync.duplicate + sync.rejected)))
                row(plain("Conflict copies"), plain("Kept as the user’s text, never lost"), iconLead("content_copy"), mono(formatCount(sync.conflictCopies)))
                row(plain("Cursors refused"), plain("Stale or from another incarnation (restored workspace)"), iconLead("key_off"), mono(formatCount(sync.cursorsRefused)))
                // R5.1 (docs/rtc-r5.md §4): typing older than its retention; a dry run only counts.
                sync.textLog?.let { textLog ->
                    val keep = kotlin.time.Duration.parse("${textLog.keepMillis}ms")
                    val detail = if (textLog.mode == io.hiki.server.TextLogPruning.DryRun.wireName) {
                        "Dry run: would delete ${formatCount(textLog.totalOperations)} typing operations older than $keep (${formatBytes(textLog.totalBytes)}); nothing deleted"
                    } else {
                        "Deleted ${formatCount(textLog.totalOperations)} typing operations older than $keep (${formatBytes(textLog.totalBytes)})"
                    }
                    row(plain("Typing log retention"), plain(detail), iconLead("history"), mono(formatCount(textLog.lastRunOperations)))
                }
            }
        }
        section("At a glance") {
            list {
                val (active, disabled, pending) = data.users
                row(plain("Accounts"), plain("$active active · $disabled disabled · $pending pending"), iconLead("manage_accounts"), iconHtml("chevron_right"), href = Area.Users.path)
                row(plain("Backups"), plain(data.lastBackup?.let { "Last ${AdminTimes.ago(it.createdAt, context.now)}" } ?: "None yet"), iconLead("backup"), iconHtml("chevron_right"), href = Area.Backups.path)
                row(plain("Storage"), plain("${formatBytes(data.databaseBytes)} in ${data.workspaceCount} workspace${if (data.workspaceCount == 1) "" else "s"}"), iconLead("hard_drive"), iconHtml("chevron_right"), href = Area.Storage.path)
            }
            hint(
                if (data.viewedByAdminAccount) {
                    "This account never reads content: no page titles, no text, no workspace roles. The organization’s Owners and Admins manage people, groups and sharing at the same address with their own accounts."
                } else {
                    "These pages run the server and show no content. Once the admin account exists, they move to it, and your own account keeps its workspaces and roles."
                },
            )
        }
    }

    /**
     * The Overview's guest notices (★Q6 A): guests disabled on their removal date, with Delete (re-auth on the account's
     * Delete) or Open; then the ones due within 7 days. One account: its name and who invited it; more: the count.
     */
    private fun HtmlBuilder.guestsDue(context: Context, due: List<GuestPages.DueGuest>) {
        val (expired, upcoming) = due.partition { it.disabled }
        fun who(guest: GuestPages.DueGuest) = "${guest.user.displayName} (@${guest.user.username})" + (guest.invitedBy?.let { ", invited by $it" } ?: "") + "."
        fun accountsWord(count: Int) = if (count == 1) "1 guest account" else "$count guest accounts"
        val guestsList = "${Area.Users.path}?filter=guests"
        if (expired.isNotEmpty()) {
            element("div", "class" to "banner") {
                icon("event_busy", "s24")
                element("div", "class" to "body") {
                    // Q2 (2026-11-30): a guest with no access left for 30 days is disabled and due for removal too.
                    val days = io.hiki.core.accounts.GuestLimits.NO_ACCESS_DAYS
                    val why = when {
                        expired.none { it.noAccess } -> "on ${if (expired.size == 1) "its" else "their"} removal date"
                        expired.all { it.noAccess } -> "after $days days without access"
                        else -> "on their removal date or after $days days without access"
                    }
                    element("b") { text("${accountsWord(expired.size)} ${if (expired.size == 1) "was" else "were"} disabled $why.") }
                    val single = expired.singleOrNull()
                    text(" " + if (single != null) "${who(single)} Delete it, or ${if (single.noAccess) "share something with it and enable it" else "give it a new date"}." else "Delete them, or give them a new date.")
                }
                val single = expired.singleOrNull()
                append(linkButton("/admin?dialog=delete-expired", if (single != null) "Delete 1 guest" else "Delete ${expired.size} guests", "text", dialog = true))
                append(linkButton(if (single != null) "${Area.Users.path}/${single.user.id.value}" else guestsList, "Open", "text"))
            }
        }
        if (upcoming.isNotEmpty()) {
            element("div", "class" to "banner") {
                icon("event_busy", "s24")
                element("div", "class" to "body") {
                    element("b") { text("${accountsWord(upcoming.size)} ${if (upcoming.size == 1) "is" else "are"} due for removal.") }
                    val single = upcoming.singleOrNull()
                    text(" " + if (single != null) "${who(single)} Disabled on ${AdminGuests.day(single.removeAfter)}." else "The first on ${AdminGuests.day(upcoming.minOf { it.removeAfter })}.")
                }
                val single = upcoming.singleOrNull()
                append(linkButton(if (single != null) "${Area.Users.path}/${single.user.id.value}" else guestsList, "Open", "text"))
            }
        }
    }

    private fun mono(value: String): Html = html { element("span", "class" to "mono") { text(value) } }

    // ---- Users ----

    /**
     * A chip of Accounts: its URL [slug], label and the account filter (null: Owners, from the organization's roles;
     * [guests]: guest accounts, guest-accounts.md §7).
     */
    class AccountsFilter(val slug: String, val label: String, val filter: UserFilter?, val guests: Boolean = false)

    val USER_FILTERS = listOf(
        AccountsFilter("all", "All", UserFilter.All),
        AccountsFilter("owners", "Owners", null),
        AccountsFilter("guests", "Guests", UserFilter.Guests, guests = true),
        AccountsFilter("no2fa", "No 2FA", UserFilter.NoTwoFactor),
        AccountsFilter("disabled", "Disabled", UserFilter.Disabled),
        AccountsFilter("pending", "Pending", UserFilter.Pending),
    )

    fun users(
        context: Context,
        users: List<AccountSummary>,
        filter: AccountsFilter,
        query: String,
        roles: Map<io.hiki.core.access.UserId, io.hiki.core.access.OrgRole>,
        organizationName: String,
        guests: Map<io.hiki.core.access.UserId, GuestPages.GuestFacts> = emptyMap(),
    ): Html = html {
        pageHead(
            "Accounts", plain("Everyone who can sign in to this server. Sign-in only: workspaces, roles and pages are the organization’s."),
            linkButton("${Area.Users.path}?dialog=create", "Create account", "filled", "person_add", dialog = true),
        )
        element("div", "class" to "toolbar") {
            element("form", "method" to "get", "action" to Area.Users.path, "class" to "search", "role" to "search") {
                icon("search")
                if (filter.slug != "all") void("input", "type" to "hidden", "name" to "filter", "value" to filter.slug)
                void("input", "id" to "userSearch", "name" to "q", "placeholder" to "Search accounts", "value" to query, "autocomplete" to "off", "aria-label" to "Search accounts", "data-live-filter" to "users")
            }
            element("div", "class" to "chips") {
                for (option in USER_FILTERS) {
                    val href = Area.Users.path + "?filter=${option.slug}" + if (query.isNotEmpty()) "&q=${query.encodeURLParameter()}" else ""
                    chip(option.label, href, option.slug == filter.slug)
                }
            }
        }
        if (users.isEmpty()) {
            empty(if (filter.guests) "No guest accounts." else "No accounts match.")
        } else {
            element("ul", "class" to "clist", "data-filter-list" to "users") {
                for (summary in users) userRow(context, summary, roles[summary.user.id], guests[summary.user.id])
            }
            element("div", "class" to "empty", "data-filter-empty" to "users", "hidden" to true) { text("No accounts match.") }
        }
        if (filter.guests) {
            hint("Guest accounts have no personal workspace and aren’t members. Owners and Admins can make one a member in People.")
        } else {
            hint("The role tag is read-only: Owners change roles in People. It’s here so you know whom to ask. Owners themselves are managed in Owners.")
        }
    }

    /** "Due 2 December": a guest account whose remove-after date is within 7 days. */
    private fun dueTag(guest: GuestPages.GuestFacts?, now: Instant): Html? {
        val at = guest?.removeAfter ?: return null
        return if (at - now <= 7.days) tag("Due ${AdminGuests.day(at)}", "w") else null
    }

    private fun HtmlBuilder.userRow(context: Context, summary: AccountSummary, role: io.hiki.core.access.OrgRole?, guest: GuestPages.GuestFacts?) {
        val user = summary.user
        val guestLine = guest?.let { facts ->
            listOfNotNull(facts.invitedBy?.let { "invited by $it" }).joinToString("") { " · $it" }
        }.orEmpty()
        val removal = guest?.removeAfter?.takeIf { dueTag(guest, context.now) == null }?.let { " · removed after ${AdminGuests.day(it)}" }.orEmpty()
        row(
            headline = html {
                append(txt(user.displayName))
                if (guest != null) append(tag("Guest", "t"))
                dueTag(guest, context.now)?.let { append(it) }
                AdminOwnerPages.roleTag(role)?.let { append(it) }
                // M9.7 transition ("Not now"): a person who still holds the server role until the admin account exists.
                if (user.serverRole == ServerRole.Admin) append(tag("Server admin"))
                if (user.status != UserStatus.Active) append(tag(user.status.name, if (user.status == UserStatus.Pending) "w" else "e"))
            },
            support = plain("@${user.username}$guestLine · signed in ${AdminTimes.ago(user.lastLoginAt, context.now)}$removal"),
            lead = avatar(user.displayName, if (user.status == UserStatus.Disabled) "s" else null),
            trail = html {
                element("div", "class" to "meta hide-narrow") {
                    if (summary.twoFactor) append(tag("2FA", "ok", "verified_user")) else append(tag("No 2FA", null, "remove_moderator"))
                }
                chevron()
            },
            tall = true,
            href = "${Area.Users.path}/${user.id.value}",
            filterText = "${user.displayName} ${user.username}".lowercase(),
        )
    }

    // ---- An account ----

    /** What an account page shows beyond the account itself: its organization role, the last-Owner rule, agent keys. */
    class AccountFacts(
        val role: io.hiki.core.access.OrgRole?,
        val onlyOwner: Boolean,
        val organizationName: String,
        val agents: Int,
        val agentKeys: Int,
        val agentKeysLastUsed: Instant?,
        /** A guest account's facts (guest-accounts.md §7), null for a member account. */
        val guest: GuestPages.GuestFacts? = null,
    )

    fun userDetail(context: Context, detail: AccountDetail, account: AccountFacts): Html = html {
        val user = detail.summary.user
        val base = "${Area.Users.path}/${user.id.value}"
        val isSelf = user.id.value == context.selfUserId
        val lastAdmin = detail.summary.isLastAdmin
        val firstName = user.displayName.substringBefore(' ')
        pageHead(user.displayName, crumb = AdminKit.Crumb(Area.Users.path, "Accounts"), back = Area.Users.path)
        element("div", "class" to "profile") {
            element("div", "class" to "big") { text(initials(user.displayName)) }
            element("div") {
                element("div", "class" to "handle") { text("@${user.username}") }
                element("div", "class" to "muted since") { text("Created ${CivilTime.local(user.createdAt).date} · last sign-in ${AdminTimes.ago(user.lastLoginAt, context.now)}") }
                element("div", "class" to "tags") {
                    append(
                        when {
                            account.guest != null -> tag("Guest account", "t")
                            else -> AdminOwnerPages.roleTag(account.role) ?: tag(if (account.role == io.hiki.core.access.OrgRole.Member) "Member" else "Not a member")
                        },
                    )
                    if (user.serverRole == ServerRole.Admin) append(tag("Server admin"))
                    append(tag(user.status.name, when (user.status) { UserStatus.Active -> "ok"; UserStatus.Pending -> "w"; else -> "e" }))
                    append(if (detail.summary.twoFactor) tag("2FA on", "ok", "verified_user") else tag("2FA off", null, "remove_moderator"))
                }
            }
        }
        if (account.onlyOwner) {
            element("div", "class" to "stack") {
                element("div", "class" to "banner") {
                    icon("workspace_premium", "s24")
                    element("div", "class" to "body") {
                        element("b") { text("$firstName is ${account.organizationName}’s only Owner.") }
                        text(" This account can’t be disabled or deleted until someone else is Owner. Make someone else Owner first; then remove $firstName as Owner if you need to.")
                    }
                    append(linkButton(Area.Owners.path, "Owners", "text"))
                }
            }
        }
        section("Sign-in") {
            list {
                val passwordLine = when {
                    !detail.hasPassword -> "Not set yet: the account’s setup link hasn’t been used"
                    user.passwordChangedAt != null -> "Changed ${CivilTime.local(user.passwordChangedAt).date} · Hiki sends no email, so resets go through a link you pass on"
                    else -> "Hiki sends no email, so resets go through a link you pass on"
                }
                row(
                    plain("Password"), plain(passwordLine), iconLead("password"),
                    if (user.status == UserStatus.Active) linkButton("$base?dialog=reset-link", "Create reset link", "text", dialog = true) else null,
                )
                row(
                    plain("Two-factor authentication"),
                    plain(if (detail.summary.twoFactor) "Authenticator app · ${detail.recoveryCodesLeft} of 10 recovery codes left" else "Not set up. Optional on this server."),
                    iconLead(if (detail.summary.twoFactor) "verified_user" else "remove_moderator"),
                    if (detail.summary.twoFactor) linkButton("$base?dialog=reset-2fa", "Reset", "text", dialog = true) else null,
                )
                val sessions = detail.sessions
                row(
                    plain("Sessions"),
                    plain(if (sessions.isEmpty()) "No active sessions" else "${sessions.size} session${if (sessions.size == 1) "" else "s"} · last seen ${AdminTimes.ago(Instant.fromEpochMilliseconds(sessions.maxOf { it.lastSeenAt }), context.now)}"),
                    iconLead("devices"),
                    if (sessions.isNotEmpty()) linkButton("$base?dialog=sign-out", "Sign out everywhere", "text", dialog = true) else null,
                )
                row(
                    plain("Agent keys"),
                    plain(
                        if (account.agentKeys == 0) {
                            "No working keys"
                        } else {
                            "${AdminOwnerPages.keyWord(account.agentKeys)} of ${account.agents} agent${if (account.agents == 1) "" else "s"} · last used ${AdminTimes.ago(account.agentKeysLastUsed, context.now)} · agents keep their access, only the keys stop"
                        },
                    ),
                    iconLead("key"),
                    if (account.agentKeys > 0) linkButton("$base?dialog=revoke-agent-keys", "Revoke all", "text", dialog = true) else null,
                )
            }
        }
        section("Account") {
            list {
                val guest = account.guest
                if (guest != null) {
                    val invited = listOfNotNull(guest.invitedBy?.let { "Invited by $it" }, guest.invitedAt?.let { "on ${AdminGuests.day(it)}" }).joinToString(" ")
                    row(plain("Guest account"), plain(listOf(invited, "no personal workspace, not a member").filter { it.isNotEmpty() }.joinToString(" · ")), iconLead("person_pin_circle"))
                    row(
                        plain("Remove after"),
                        plain(guest.removeAfter?.let { "${AdminGuests.day(it)}: the account is disabled then, and you’re offered Delete" } ?: "Never: only deleted by hand"),
                        iconLead("event_busy"),
                        linkButton("$base?dialog=remove-after", "Change", "text", dialog = true),
                    )
                }
                row(plain("Display name"), plain(user.displayName), iconLead("badge"), linkButton("$base?dialog=rename", "Change", "text", dialog = true))
            }
        }
        val sessions = detail.sessions
        if (sessions.isNotEmpty()) {
            section("Sessions") {
                list { for (session in sessions) sessionRow(context, session, user.displayName) }
            }
        }
        section("Danger zone") {
            list {
                val disabled = user.status == UserStatus.Disabled
                val ownerReason = "${AdminOwnerPages.LAST_OWNER_REASON}: $firstName is the only Owner of ${account.organizationName}."
                row(
                    plain(if (disabled) "Enable account" else "Disable account"),
                    plain(
                        when {
                            disabled -> "Lets them sign in again"
                            account.onlyOwner -> ownerReason
                            else -> "Signs $firstName out everywhere, stops their agent keys and blocks sign-in. Pages, groups and grants stay."
                        },
                    ),
                    iconLead(if (disabled) "person_check" else "person_off"),
                    if (disabled) {
                        actionButton("$base/enable", context.csrf, "Enable", "tonal")
                    } else {
                        linkButton("$base?dialog=disable", "Disable", "outlined", dialog = true, disabled = isSelf || lastAdmin || account.onlyOwner || user.status != UserStatus.Active, title = if (account.onlyOwner) AdminOwnerPages.LAST_OWNER_REASON else null)
                    },
                )
                row(
                    plain("Delete account"),
                    plain(if (account.onlyOwner) ownerReason else "Sessions end and grants are removed. What they wrote stays under “${user.displayName} (deleted)”. The username stays reserved."),
                    iconLead("delete_forever", "e"),
                    linkButton("$base?dialog=delete", "Delete", "danger", dialog = true, disabled = isSelf || lastAdmin || account.onlyOwner, title = if (account.onlyOwner) AdminOwnerPages.LAST_OWNER_REASON else null),
                )
            }
            hint("Only this account disables, resets sign-in or deletes. Owners block people from ${account.organizationName} in People instead.")
        }
    }

    // ---- Owners (ui-admin-merged.md §1) ----

    fun owners(context: Context, owners: List<User>, organizationName: String): Html = html {
        val onlyOne = owners.size == 1
        pageHead("Owners", plain("Owners of $organizationName manage its people, roles and settings with their own accounts. You make and remove them; this account can’t be one."))
        if (onlyOne) {
            element("div", "class" to "stack") {
                element("div", "class" to "banner") {
                    icon("workspace_premium", "s24")
                    element("div", "class" to "body") { text("${owners.single().displayName} is the only Owner. A second one keeps $organizationName manageable if that account is lost.") }
                    append(linkButton("${Area.Owners.path}?dialog=make-owner", "Make an Owner", "text", dialog = true))
                }
            }
        }
        section("Owners", note = "· at least one") {
            list {
                for (owner in owners) {
                    row(
                        headline = html {
                            append(txt(owner.displayName))
                            append(tag("Owner", "p", "workspace_premium"))
                        },
                        support = plain(
                            if (onlyOne) "@${owner.username} · The only Owner. ${AdminOwnerPages.LAST_OWNER_REASON}; then you can remove ${owner.displayName.substringBefore(' ')}."
                            else "@${owner.username} · signed in ${AdminTimes.ago(owner.lastLoginAt, context.now)}",
                        ),
                        lead = avatar(owner.displayName),
                        trail = if (onlyOne) {
                            disabledButton("Remove Owner", AdminOwnerPages.LAST_OWNER_REASON)
                        } else {
                            linkButton("${Area.Owners.path}?dialog=remove-owner&user=${owner.id.value}", "Remove Owner", "text", dialog = true)
                        },
                        tall = true,
                    )
                }
                row(txt("Make someone an Owner"), lead = iconLead("person_add", "s"), href = "${Area.Owners.path}?dialog=make-owner")
            }
            hint("There’s always at least one Owner. To replace the last one, make someone else Owner first, then remove them. Their account can’t be disabled or deleted while they’re the only Owner.")
            hint("Making someone Owner gives you no access to pages. Recorded in the server’s and $organizationName’s audit logs. Hiki sends no email: tell them yourself.")
        }
    }

    /** A disabled button with its reason as the tooltip (the last-Owner rule). */
    fun disabledButton(label: String, reason: String): Html = html {
        element("button", "type" to "button", "class" to "btn text", "disabled" to true, "title" to reason, "aria-label" to "$label: $reason") { text(label) }
    }

    fun HtmlBuilder.sessionRow(context: Context, session: SessionSummary, who: String, revokeBack: String? = null) {
        val kindIcon = when (session.kind) {
            SessionKind.Browser -> "language"
            SessionKind.App -> "devices"
            SessionKind.Link -> "link"
        }
        row(
            headline = html {
                append(txt(session.deviceName))
                if (session.current) append(tag("This session", "ok"))
                if (session.kind == SessionKind.Link) append(tag("Link", "t"))
            },
            support = html {
                text("$who · since ${AdminTimes.since(Instant.fromEpochMilliseconds(session.createdAt), context.now)} · last seen ${AdminTimes.ago(Instant.fromEpochMilliseconds(session.lastSeenAt), context.now)}")
                if (session.ipPrefix != null) {
                    text(" · ")
                    element("span", "class" to "mono") { text(session.ipPrefix) }
                }
            },
            lead = iconLead(kindIcon, "s"),
            trail = if (session.current) null else actionButton("/admin/sessions/${session.sessionId}/revoke", context.csrf, "Revoke", "text", fields = revokeBack?.let { mapOf("back" to it) }.orEmpty()),
        )
    }

    // ---- Invites & sign-up ----

    fun invites(context: Context, settings: IdentitySettings, pending: List<User>, invites: List<InviteSummary>, organizationName: String): Html = html {
        pageHead(
            "Sign-up & invites", plain("Who can create an account on this server. Hiki sends no email; links are shown once."),
            linkButton("${Area.Invites.path}?dialog=invite", "Invite", "filled", "forward_to_inbox", dialog = true),
        )
        section("Open sign-up") {
            list {
                settingRow(context, "signupOpen", "Anyone can create an account", "At /signup · max 5 accounts per hour per IP · no CAPTCHA (no outbound calls)", settings.signup.open, "how_to_reg", back = Area.Invites.path)
                settingRow(context, "signupApproval", "Approve new accounts first", "New accounts wait as Pending until you approve them", settings.signup.approval, "approval", disabled = !settings.signup.open, back = Area.Invites.path)
                settingRow(context, "adminsMayInvite", "$organizationName’s Owners and Admins may invite new people", "Their invite links can create accounts. Off: invite links add existing accounts only", settings.adminsMayInvite, "group_add", back = Area.Invites.path)
            }
        }
        section("Waiting for approval") {
            if (pending.isEmpty()) {
                empty("Nobody is waiting.")
            } else {
                list {
                    for (person in pending) {
                        // Reject and Approve 8 dp apart; on a narrow list they wrap below the text, end-aligned (`.acts2`).
                        row(
                            plain(person.displayName), plain("@${person.username} · requested ${AdminTimes.ago(person.createdAt, context.now)}"), avatar(person.displayName, "s"),
                            html {
                                append(actionButton("/admin/signups/${person.id.value}/reject", context.csrf, "Reject", "text"))
                                append(actionButton("/admin/signups/${person.id.value}/approve", context.csrf, "Approve", "tonal"))
                            },
                            tall = true,
                            trailingActions = 2,
                        )
                    }
                }
            }
        }
        section("Open account invites") {
            if (invites.isEmpty()) {
                empty("No open invites.")
            } else {
                list {
                    for (invite in invites) {
                        val expires = invite.expiresAt?.let { "expires ${relativeFuture(it, context.now)}" } ?: "never expires"
                        val guest = GuestPages.isGuestInvite(invite.payload)
                        val removal = GuestPages.inviteRemoveAfter(invite.payload)?.let { " · account removed after ${AdminGuests.day(it)}" }.orEmpty()
                        row(
                            html {
                                if (invite.fixedUsername != null) text("@${invite.fixedUsername}") else element("span", "class" to "muted") { text("Any username") }
                                if (guest) append(tag("Guest", "t"))
                            },
                            plain(
                                if (guest) "Single use · by ${invite.createdBy?.displayName ?: "the server"} · $expires$removal"
                                else "Joins ${joinsLabel(invite)} · by ${invite.createdBy?.displayName ?: "the server"} · $expires · single use",
                            ),
                            iconLead(if (guest) "person_pin_circle" else "mail", if (guest) "t" else "s"),
                            actionButton("/admin/invites/${invite.id}/revoke", context.csrf, "Revoke", "text"),
                        )
                    }
                }
            }
            hint("Invite links that add people to $organizationName’s groups and workspaces are the organization’s; they’re in its Invite links.")
        }
    }

    private fun joinsLabel(invite: InviteSummary): String = when {
        invite.payload.workspaceId != null -> "a workspace · ${invite.payload.workspaceRole?.replaceFirstChar { it.uppercase() } ?: "Editor"}" +
            if (invite.payload.orgId != null) " and its organization" else ""
        invite.payload.orgId != null -> "an organization"
        else -> "this server"
    }

    fun relativeFuture(at: Instant, now: Instant): String {
        val left = at - now
        return when {
            left.inWholeMinutes < 60 -> "in ${left.inWholeMinutes.coerceAtLeast(1)} min"
            left.inWholeHours < 48 -> "in ${left.inWholeHours} h"
            else -> "in ${left.inWholeDays} days"
        }
    }

    /** A setting row with a switch (`settingRow` in the mockup) posting to `/admin/settings`. */
    private fun HtmlBuilder.settingRow(context: Context, key: String, title: String, support: String, on: Boolean, iconName: String, disabled: Boolean = false, laterTag: Boolean = false, back: String) {
        row(
            headline = html {
                append(txt(title))
                if (laterTag) append(tag("Later", "w"))
            },
            support = plain(support),
            lead = iconLead(iconName),
            trail = html {
                element("form", "method" to "post", "action" to SETTINGS, "class" to "inline") {
                    void("input", "type" to "hidden", "name" to "csrf", "value" to context.csrf)
                    void("input", "type" to "hidden", "name" to "key", "value" to key)
                    void("input", "type" to "hidden", "name" to "value", "value" to (!on).toString())
                    void("input", "type" to "hidden", "name" to "back", "value" to back)
                    element("button", "type" to "submit", "class" to "switch", "role" to "switch", "aria-checked" to on.toString(), "aria-label" to title, "disabled" to disabled, "data-switch" to true) { icon("check") }
                }
            },
        )
    }

    // ---- Sessions ----

    fun sessions(context: Context, sessions: List<SessionSummary>, kind: SessionKind?, totalCount: Int, names: Map<String, String>): Html = html {
        pageHead("Sessions", plain("$totalCount active · IP addresses are kept coarse (/24 or /48)"))
        element("div", "class" to "toolbar") {
            element("div", "class" to "chips") {
                chip("All", Area.Sessions.path, kind == null)
                for (option in SessionKind.entries) chip(option.name, "${Area.Sessions.path}?kind=${option.name.lowercase()}", kind == option)
            }
        }
        if (sessions.isEmpty()) empty("No sessions.")
        val groups = sessions.groupBy { it.userId ?: "links" }.entries.sortedBy { it.key == "links" }
        for ((key, group) in groups) {
            val name = if (key == "links") "Link holders (anonymous)" else names[key] ?: group.first().username ?: key
            val action = if (key != "links" && key != context.selfUserId && group.size > 1) linkButton("${Area.Sessions.path}?dialog=sign-out&user=$key", "Revoke all", "text", dialog = true) else null
            section(name, action = action) {
                list {
                    for (session in group) {
                        val who = if (session.userId == null) "Link ${session.linkId ?: "?"}" else names[session.userId] ?: session.username ?: "?"
                        sessionRow(context, session.copy(current = false), who, revokeBack = Area.Sessions.path + (kind?.let { "?kind=${it.name.lowercase()}" } ?: ""))
                    }
                }
            }
        }
    }

    // ---- Share links ----

    /**
     * One share link of the admin lists (M8.5): ids, the workspace, the audience, the level, the conditions, the creator
     * and its last use. [title] only in the organization scope (A30: server admins never read titles).
     */
    class LinkRow(
        val id: String,
        val workspaceId: String,
        val workspaceName: String,
        val targetId: String,
        val targetKind: String,
        val title: String?,
        val audience: String,
        val level: String,
        val hasPassword: Boolean,
        val expiresAt: Instant?,
        val creator: String,
        val lastUsedAt: Instant?,
        val status: String,
        /** A link to a page of a personal workspace: listed for the Owners and Admins without its title. */
        val personal: Boolean = false,
    ) {
        val isPublic: Boolean get() = audience == "anyone"

        fun asPersonal(): LinkRow = LinkRow(id, workspaceId, workspaceName, targetId, targetKind, null, audience, level, hasPassword, expiresAt, creator, lastUsedAt, status, personal = true)
    }

    /** The audience as the share dialog's short form ("Anyone", "Signed-in users", "Members of the organization", "Admins"). */
    fun audienceLabel(audience: String): String = when (audience) {
        "anyone" -> "Anyone"
        "signedIn" -> "Signed-in users"
        "orgMembers" -> "Members of the organization"
        "admins" -> "Admins"
        else -> audience
    }

    /**
     * The Share links area (ui-admin.md "Share links"; server scope at `/admin/links`, organization scope at
     * `/admin/o/{id}/links` with page titles): each link with Revoke (Undo in the snackbar), and "Revoke all public".
     * [base] is the area's path; forms post to `[base]/{id}/revoke` and `[base]/revoke-public`.
     */
    fun links(csrf: String, base: String, rows: List<LinkRow>, now: Instant, subtitle: String, back: String = "/admin"): Html = html {
        val publicCount = rows.count { it.isPublic && it.status == "active" }
        pageHead(
            "Share links", plain(subtitle),
            actions = if (publicCount > 0) actionButton("$base/revoke-public", csrf, "Revoke all public", "text") else null,
            back = back,
        )
        if (rows.isEmpty()) {
            empty("No active share links.")
        } else {
            list {
                for (link in rows) {
                    row(
                        headline = html {
                            if (link.title != null) {
                                element("span", "class" to "txt") { text(link.title.ifBlank { "Untitled" }) }
                            } else if (link.personal) {
                                element("span", "class" to "txt muted") { text("A personal page") }
                            } else {
                                element("span", "class" to "txt mono") { text(link.targetId) }
                            }
                            element("span", "class" to "muted muted-inline") { text("in ${link.workspaceName}") }
                        },
                        support = html {
                            append(tag(audienceLabel(link.audience), if (link.isPublic) "w" else null))
                            append(tag(link.level))
                            if (link.hasPassword) append(tag("Password", null, "lock"))
                            if (link.status != "active") append(tag(if (link.status == "off") "Off" else link.status.replaceFirstChar { it.uppercase() }, "e"))
                            text(" · expires ${link.expiresAt?.let { relativeFuture(it, now) } ?: "never"} · by ${link.creator}")
                            text(" · last used ${AdminTimes.ago(link.lastUsedAt, now)}")
                        },
                        supportClass = "tags-line",
                        lead = iconLead(if (link.isPublic) "public" else "link", if (link.isPublic) "w" else "s"),
                        trail = actionButton("$base/${link.id}/revoke", csrf, "Revoke", "text error"),
                        tall = true,
                    )
                }
            }
        }
    }

    // ---- Who has access ----

    fun explorer(
        context: Context,
        people: List<User>,
        workspaces: List<RegisteredWorkspace>,
        selectedUser: User?,
        selectedWorkspace: RegisteredWorkspace?,
        reach: List<AdminPanel.Reach>,
        peopleReach: List<Pair<User, AdminPanel.Reach>>,
        agents: List<AgentOverview> = emptyList(),
        selectedAgent: AgentOverview? = null,
        agentReach: List<AdminPanel.Reach> = emptyList(),
    ): Html = html {
        pageHead("Who has access", plain("Everything one person or agent can reach in the organization’s shared workspaces. The same resolver as the Share dialog."), back = "/admin")
        element("form", "method" to "get", "action" to OrgArea.Explorer.path, "class" to "toolbar") {
            AdminKit.run {
                selectField(
                    "Person", "user", listOf("" to "Choose a person") + people.map { it.id.value to "${it.displayName} (@${it.username})" },
                    selectedUser?.id?.value, extraClass = "picker",
                )
                if (agents.isNotEmpty()) {
                    selectField("Or an agent", "agent", listOf("" to "Choose an agent") + agents.map { it.agentId to "${it.name} (${it.ownerName})" }, selectedAgent?.agentId, extraClass = "picker")
                }
                selectField("Or a workspace", "workspace", listOf("" to "Choose a workspace") + workspaces.map { it.id to it.name }, selectedWorkspace?.id, extraClass = "picker")
            }
            element("button", "type" to "submit", "class" to "btn tonal", "data-auto-submit-fallback" to true) { text("Show") }
        }
        when {
            selectedAgent != null -> {
                if (agentReach.isEmpty()) {
                    empty("${selectedAgent.name} can’t reach any shared workspace.")
                } else {
                    list {
                        for (item in agentReach) {
                            row(
                                headline = html {
                                    append(txt(item.workspace.name))
                                    append(tag(item.role))
                                },
                                support = plain("${item.source} · ${item.total} pages · ${item.full} full · ${item.edit} edit · ${item.view} view"),
                                lead = iconLead("smart_toy", "sq s"),
                                trail = html { element("span", "class" to "hide-narrow") { append(reachBar(item.full, item.edit, item.view)) } },
                                tall = true,
                            )
                        }
                    }
                    legend()
                }
                hint("An agent never reaches more than its owner can. To take it off a page, use the page’s Share dialog.")
            }
            selectedUser != null -> {
                if (reach.isEmpty()) {
                    empty("${selectedUser.displayName} can’t reach any workspace.")
                } else {
                    list {
                        for (item in reach) {
                            row(
                                headline = html {
                                    append(txt(item.workspace.name))
                                    append(tag(item.role, if (item.guest) "t" else null))
                                },
                                support = plain("${item.source} · ${item.total} pages · ${item.full} full · ${item.edit} edit · ${item.view} view"),
                                lead = iconLead(if (item.guest) "person_pin_circle" else "workspaces", if (item.guest) "sq t" else "sq s"),
                                trail = html {
                                    element("span", "class" to "hide-narrow") { append(reachBar(item.full, item.edit, item.view)) }
                                    append(linkButton("${OrgArea.Explorer.path}?user=${selectedUser.id.value}&dialog=why&workspace=${item.workspace.id}", "Why?", "text", dialog = true))
                                },
                                tall = true,
                            )
                        }
                    }
                    legend()
                }
            }
            selectedWorkspace != null -> {
                if (peopleReach.isEmpty()) {
                    empty("Nobody can reach ${selectedWorkspace.name}.")
                } else {
                    list {
                        for ((person, item) in peopleReach) {
                            row(
                                headline = html {
                                    append(txt(person.displayName))
                                    append(tag(item.role, if (item.guest) "t" else null))
                                },
                                support = plain("@${person.username} · ${item.source} · ${item.total} pages · ${item.full} full · ${item.edit} edit · ${item.view} view"),
                                lead = avatar(person.displayName, if (item.guest) "t" else null),
                                trail = html { element("span", "class" to "hide-narrow") { append(reachBar(item.full, item.edit, item.view)) } },
                                href = "${OrgArea.Explorer.path}?user=${person.id.value}",
                                tall = true,
                            )
                        }
                    }
                    legend()
                }
            }
            else -> empty(if (agents.isEmpty()) "Choose a person or a workspace." else "Choose a person, an agent or a workspace.")
        }
        hint("Personal workspaces aren’t listed: only their owners see who has access there.")
    }

    // ---- Backups ----

    fun backups(context: Context, schedule: BackupSchedule, backups: List<BackupInfo>, running: RunningBackup?, failure: Pair<Instant, String>?): Html = html {
        pageHead(
            "Backups", plain("Automatic and built in. Backups contain everything, including password hashes."),
            html {
                append(linkButton("${Area.Backups.path}?dialog=upload", "Restore from file", "tonal", "upload_file", dialog = true))
                append(actionButton("/admin/backups", context.csrf, "Back up now", "filled", iconName = "backup", disabled = running != null))
            },
        )
        if (failure != null) {
            element("div", "class" to "banner error") {
                icon("error", "s24")
                element("div", "class" to "body") { text("The last backup failed (${AdminTimes.moment(failure.first, context.now)}). The server logs say why.") }
                append(linkButton(Area.Logs.path, "Logs", "text"))
            }
        }
        section("Schedule") {
            list {
                settingRow(context, "backupsOn", "Automatic backups", "Every workspace and accounts.db, consistent snapshots, no pause for writers", schedule.enabled, "schedule", back = Area.Backups.path)
                row(
                    plain("Time"), plain("Server time (${AdminTimes.zoneLabel(context.now)})"), iconLead("alarm"),
                    html {
                        element("form", "method" to "post", "action" to SETTINGS, "class" to "inline") {
                            void("input", "type" to "hidden", "name" to "csrf", "value" to context.csrf)
                            void("input", "type" to "hidden", "name" to "key", "value" to "backupHour")
                            void("input", "type" to "hidden", "name" to "back", "value" to Area.Backups.path)
                            element("div", "class" to "bgroup", "role" to "group") {
                                for (hour in listOf(1, 3, 5)) {
                                    element("button", "type" to "submit", "name" to "value", "value" to hour.toString(), "aria-pressed" to (hour == schedule.hour).toString(), "disabled" to !schedule.enabled) {
                                        text("${hour.toString().padStart(2, '0')}:00")
                                    }
                                }
                            }
                        }
                    },
                )
                val estimate = backups.filter { it.kind == BackupKind.Daily || it.kind == BackupKind.Weekly }.firstOrNull()?.totalBytes?.let { it * (schedule.keepDaily + schedule.keepWeekly) }
                row(
                    plain("Keep"), plain("${schedule.keepDaily} daily and ${schedule.keepWeekly} weekly backups" + (estimate?.let { " · about ${formatBytes(it)}" } ?: "")), iconLead("history"),
                    linkButton("${Area.Backups.path}?dialog=retention", "Change", "text", dialog = true),
                )
                settingRow(context, "includeServerKey", "Include the server key", "Lets another machine open 2FA secrets and sync cursors. Without it, people set up 2FA again after a restore elsewhere.", schedule.includeServerKey, "key", back = Area.Backups.path)
            }
        }
        section("Backups on this server") {
            if (backups.isEmpty() && running == null) {
                empty("No backups yet. The first one runs at ${schedule.hour.toString().padStart(2, '0')}:00, or now with “Back up now”.")
            } else {
                list {
                    if (running != null) {
                        row(
                            headline = html {
                                append(txt("Now"))
                                append(tag(running.kind.label))
                            },
                            support = plain("Writing snapshots…"), lead = iconLead("progress_activity", "s"), trail = iconHtml("progress_activity", "spin"), tall = true,
                        )
                    }
                    for (backup in backups) backupRow(context, backup)
                }
            }
        }
        hint("A restore takes a safety backup of what it replaces first, so it can itself be undone from this list. Devices are asked “Use the server’s workspace?” instead of silently going back in time.")
    }

    private fun HtmlBuilder.backupRow(context: Context, backup: BackupInfo) {
        val workspaces = backup.workspaces.size
        val contents = "${formatBytes(backup.totalBytes)} · $workspaces workspace${if (workspaces == 1) "" else "s"}" + (if (backup.hasAccounts) " + accounts.db" else "") +
            (if (backup.hasPublished) " + published sites" else "") + (if (backup.hasServerKey) " + server key" else "") + (backup.note?.let { " · $it" } ?: "") + " · checksums recorded"
        row(
            headline = html {
                append(txt(AdminTimes.moment(backup.createdAt, context.now)))
                append(tag(backup.kind.label, if (backup.kind == BackupKind.Safety || backup.kind == BackupKind.Uploaded || backup.kind == BackupKind.PreUpdate) "t" else null))
            },
            support = plain(contents),
            lead = iconLead(if (backup.kind == BackupKind.Safety || backup.kind == BackupKind.PreUpdate) "shield" else "inventory_2", "s"),
            trail = html {
                append(linkButton("${Area.Backups.path}?dialog=download&backup=${backup.id}", "Download", "text", dialog = true, extraClass = "hide-narrow"))
                append(linkButton("${Area.Backups.path}?dialog=restore&backup=${backup.id}", "Restore", "tonal", dialog = true))
                menu(
                    context.csrf, iconHtml("more_vert"), "ibtn state", "More",
                    listOf(
                        listOf(AdminKit.MenuItem("Download (.tar)", "download", href = "${Area.Backups.path}?dialog=download&backup=${backup.id}", dialog = true)),
                        listOf(AdminKit.MenuItem("Delete backup", "delete", href = "${Area.Backups.path}?dialog=delete-backup&backup=${backup.id}", dialog = true, danger = true)),
                    ),
                )
            },
            tall = true,
        )
    }

    // ---- Storage ----

    /** The quotas offered on Storage (bytes → label); 0 is no quota (A35's default is 1 GB). */
    private val QUOTA_CHOICES = listOf(250_000_000L, 1_000_000_000L, 5_000_000_000L, 20_000_000_000L, 0L)

    private fun quotaLabel(bytes: Long): String = if (bytes == 0L) "No limit" else formatBytes(bytes)

    fun storage(
        context: Context,
        rows: List<AdminPanel.WorkspaceRow>,
        accountsBytes: Long,
        backupsBytes: Long,
        disk: DiskSpace?,
        defaultQuota: Long,
        limitsOn: Boolean = true,
        textStorage: List<Pair<String, io.hiki.server.TextStorageMetrics>> = emptyList(),
    ): Html = html {
        pageHead("Storage", plain("Disk use per workspace. Sizes are compacted SQLite files."))
        element("div", "class" to "tiles spaced") {
            tile("Workspaces", formatBytes(rows.sumOf { it.bytes }))
            tile("accounts.db", formatBytes(accountsBytes))
            tile("Backups", formatBytes(backupsBytes))
            tile("Disk free", disk?.let { formatBytes(it.free) } ?: "—")
        }
        section("Quota") {
            list {
                settingRow(
                    context, "storageLimits", "Storage limits",
                    if (limitsOn) {
                        "A full workspace takes no new content or uploads; deleting still works, and its members keep their changes on their devices."
                    } else {
                        "Off: no workspace is refused for its size. Usage is still shown."
                    },
                    limitsOn, "hard_drive", back = Area.Storage.path,
                )
                // The switch replaces a default of "No limit"; 0 stays offered only while it is the configured default.
                val choices = (QUOTA_CHOICES.filter { it != 0L } + defaultQuota).distinct().sortedWith(compareBy({ it == 0L }, { it }))
                row(
                    headline = txt("Default quota per workspace"),
                    support = plain("A workspace’s own quota, or No limit, is in its menu below."),
                    lead = iconLead("workspaces"),
                    trail = buttonGroup(SETTINGS, context.csrf, "defaultQuota", choices.map { it.toString() to quotaLabel(it) }, defaultQuota.toString(), disabled = !limitsOn),
                    tall = true,
                )
            }
        }
        val largest = rows.maxOfOrNull { it.usedBytes }?.coerceAtLeast(1) ?: 1
        if (rows.isEmpty()) empty("No workspaces yet.")
        else list {
            for (item in rows.sortedByDescending { it.usedBytes }) {
                val owner = if (item.workspace.ownerKind == "user") "${item.ownerName} (personal)" else item.ownerName
                val limited = limitsOn && item.quotaBytes > 0
                val full = limited && item.usedBytes >= item.quotaBytes
                val quota = when {
                    limited -> " of ${formatBytes(item.quotaBytes)}"
                    item.ownQuota && item.quotaBytes == 0L -> " · no limit"
                    else -> ""
                }
                row(
                    plain(item.workspace.name),
                    plain(owner + (item.pages?.let { " · ${formatCount(it.toLong())} pages" } ?: "") + (if (full) " · full" else "")),
                    iconLead("database", "sq s"),
                    html {
                        bar(if (limited) percent(item.usedBytes.toDouble(), item.quotaBytes.toDouble()) else percent(item.usedBytes.toDouble(), largest.toDouble()), "w160 hide-narrow")
                        element("span", "class" to "mono size-col") { text(formatBytes(item.usedBytes) + quota) }
                        menu(
                            context.csrf, iconHtml("more_vert"), "ibtn state", "Quota",
                            listOf(
                                listOf(AdminKit.MenuItem("Default (${quotaLabel(defaultQuota)})", post = "/admin/workspaces/${item.workspace.id}/quota", fields = mapOf("value" to "default"), checked = !item.ownQuota)),
                                QUOTA_CHOICES.map { bytes ->
                                    AdminKit.MenuItem(quotaLabel(bytes), post = "/admin/workspaces/${item.workspace.id}/quota", fields = mapOf("value" to bytes.toString()), checked = item.ownQuota && item.quotaBytes == bytes)
                                },
                            ),
                        )
                    },
                )
            }
        }
        if (textStorage.isNotEmpty()) {
            // docs/rtc-r5.md §4.3: what live text editing costs, per workspace (counts and sizes only, no text).
            section("Text editing") {
                list {
                    for ((name, metrics) in textStorage.sortedByDescending { it.second.textOperationBytes + it.second.stateBytes }) {
                        val largest = metrics.largestStates.firstOrNull()
                        row(
                            plain(name),
                            plain(
                                "Log: ${formatCount(metrics.textOperations)} typing operations (${formatBytes(metrics.textOperationBytes)}), " +
                                    "${formatCount(metrics.otherOperations)} other (${formatBytes(metrics.otherOperationBytes)}) · " +
                                    "${formatCount(metrics.blocksWithState)} text states (${formatBytes(metrics.stateBytes)})" +
                                    (largest?.let { " · largest ${formatBytes(it.stateBytes)} for ${formatCount(it.textLength)} characters" } ?: ""),
                            ),
                            iconLead("edit"),
                        )
                    }
                }
            }
        }
    }

    // ---- Sign-in & 2FA ----

    /** The server's agent keys for Sign-in & 2FA: working keys, agents, their owners, the last use. */
    class AgentKeyTotals(val keys: Int, val agents: Int, val owners: Int, val lastUsedAt: Instant?)

    fun security(context: Context, rules: Pair<TwoFactorRequirement, Int>, keys: AgentKeyTotals, host: String): Html = html {
        val (requirement, passwordMinLength) = rules
        pageHead("Sign-in & 2FA", plain("How people sign in to this server."))
        section("Passwords") {
            element("div", "class" to "choice-box") {
                element("form", "method" to "post", "action" to SETTINGS, "class" to "toolbar") {
                    void("input", "type" to "hidden", "name" to "csrf", "value" to context.csrf)
                    void("input", "type" to "hidden", "name" to "key", "value" to "passwordMinLength")
                    void("input", "type" to "hidden", "name" to "back", "value" to Area.Security.path)
                    AdminKit.run {
                        selectField(
                            "Minimum password length", "value",
                            PasswordPolicy.MIN_LENGTH_CHOICES.map { length ->
                                length.toString() to (if (length == PasswordPolicy.DEFAULT_MIN_LENGTH) "$length characters (default)" else "$length characters")
                            },
                            passwordMinLength.toString(), extraClass = "picker",
                        )
                    }
                    element("button", "type" to "submit", "class" to "btn tonal", "data-auto-submit-fallback" to true) { text("Save") }
                }
                element("div", "class" to "support") {
                    text(
                        "For members and guest accounts, whenever they set a password. Existing passwords keep working. " +
                            "The admin account always needs at least ${PasswordPolicy.minLengthFor(adminAccount = true, passwordMinLength)}.",
                    )
                }
            }
        }
        section("Require two-factor authentication") {
            element("div", "class" to "choice-box") {
                append(
                    buttonGroup(
                        SETTINGS, context.csrf, "requireTwoFactor",
                        listOf(TwoFactorRequirement.Nobody.name to "Nobody", TwoFactorRequirement.Admins.name to "Owners & Admins", TwoFactorRequirement.Everyone.name to "Everyone"),
                        requirement.name,
                    ),
                )
                element("div", "class" to "support") {
                    text(
                        when (requirement) {
                            TwoFactorRequirement.Nobody -> "People choose."
                            TwoFactorRequirement.Admins -> "Owners and Admins without 2FA are asked to set it up at their next sign-in."
                            TwoFactorRequirement.Everyone -> "Everyone without 2FA is asked to set it up at their next sign-in."
                        } + " The admin account isn’t included: for it, 2FA is optional. ",
                    )
                    append(tag("Later", "w"))
                }
            }
        }
        section("Sessions") {
            list {
                row(plain("Browser sessions"), plain("Sign out after 7 days idle, 30 days at most"), iconLead("language"))
                row(plain("The admin account"), plain("Signs out after 12 h idle · only at /admin"), iconLead("admin_panel_settings"))
                row(plain("App sessions"), plain("Sign out after 90 days idle · secret rotated every 7 days, reuse of an old one signs the device out"), iconLead("devices"))
                row(plain("Link sessions"), plain("24 h idle, at most until the link expires or 7 days"), iconLead("link"))
            }
        }
        section("Agent keys") {
            element("p", "class" to "section-intro") { text("One person’s keys: in their account. Single agents: Owners and Admins, in Agents.") }
            list {
                row(
                    plain("${AdminOwnerPages.keyWord(keys.keys)} of ${keys.agents} agent${if (keys.agents == 1) "" else "s"}"),
                    html {
                        text("Owned by ${keys.owners} ${if (keys.owners == 1) "person" else "people"} · last used ${AdminTimes.ago(keys.lastUsedAt, context.now)} · MCP at ")
                        element("span", "class" to "mono") { text("$host/mcp") }
                    },
                    iconLead("key"),
                )
                row(
                    plain("Revoke all agent keys"),
                    plain("For a leak or an incident: every agent on the server stops at once. Their access stays; owners create new keys in Account → Agents."),
                    iconLead("key_off", "e"),
                    linkButton("${Area.Security.path}?dialog=revoke-all-agents", "Revoke all", "danger", dialog = true, disabled = keys.keys == 0),
                )
            }
        }
        section("Protection") {
            list {
                row(plain("Sign-in attempts per IP"), plain("10 per minute, 100 per hour, shared by every sign-in form"), iconLead("speed"))
                row(plain("Per account"), plain("No lockout: after 5 wrong passwords each attempt waits longer (1 min … 1 h)"), iconLead("hourglass_top"))
                row(plain("Re-authentication for dangerous actions"), plain("Password (and code) again if the last one is older than 10 minutes"), iconLead("lock_reset"))
                row(plain("Passkeys and single sign-on"), plain("Not available yet"), iconLead("key"), tag("Later"))
            }
        }
    }

    // ---- Audit log ----

    /** The audit categories (ui-admin.md "Audit log") and the action prefixes each covers. */
    val AUDIT_CATEGORIES: List<Pair<String, List<String>>> = listOf(
        "Sign-in" to listOf("signIn", "app.signedIn"),
        "Accounts" to listOf("account.", "user.", "signup.", "invite.", "password.", "twoFactor.", "resetLink.", "setupLink."),
        "Owners" to listOf("owner.", "org.roleChanged", "org.memberAdded"),
        "Sessions" to listOf("session."),
        "Backups" to listOf("backup."),
        "Settings" to listOf("settings.", "server."),
        "Agents" to listOf("agentKey.", "agent."),
        "Publishing" to listOf("publish.address"),
    )

    fun audit(context: Context, events: List<Pair<Long, AuditEvent>>, names: Map<String, String>, category: String?, olderThan: Long?): Html = html {
        pageHead(
            "Audit log", plain("Server events: sign-in, accounts, sessions, backups, settings. Append-only, kept 1 year. Organization events are the Owners’."),
            html {
                element("span", "class" to "btn outlined icon-lead", "aria-disabled" to "true", "title" to "Export comes later") {
                    icon("download")
                    text("Export")
                }
            },
        )
        element("div", "class" to "toolbar") {
            element("div", "class" to "chips") {
                chip("All", Area.Audit.path, category == null)
                for ((name, _) in AUDIT_CATEGORIES) chip(name, "${Area.Audit.path}?category=${name.encodeURLParameter()}", category == name)
            }
        }
        if (events.isEmpty()) {
            empty(if (category == null) "No events yet." else "No events in this category.")
        } else {
            list {
                for ((_, event) in events) {
                    val actor = when (event.actorKind) {
                        "user" -> event.actorUserId?.let { names[it] } ?: "Someone"
                        "cli" -> "command line"
                        else -> "system"
                    }
                    val target = when (event.targetKind) {
                        "user" -> event.targetId?.let { names[it]?.let { name -> "user $name" } ?: "user ${it.take(8)}" }
                        null -> null
                        else -> "${event.targetKind} ${event.targetId ?: ""}".trim()
                    }
                    val leadIcon = when {
                        event.actorKind == "system" -> "settings"
                        event.actorKind == "cli" -> "terminal"
                        event.action.startsWith("signIn") || event.action.startsWith("app.") -> "login"
                        else -> "person"
                    }
                    row(
                        headline = html { element("span", "class" to "txt mono action") { text(event.action) } },
                        support = plain(listOfNotNull(actor, target, event.ipCoarse).joinToString(" · ")),
                        lead = iconLead(leadIcon, "s"),
                        trail = html { element("span", "class" to "meta") { text(AdminTimes.moment(event.at, context.now)) } },
                    )
                }
            }
            if (olderThan != null) {
                element("div", "class" to "list-gap") {
                    append(linkButton(Area.Audit.path + "?before=$olderThan" + (category?.let { "&category=${it.encodeURLParameter()}" } ?: ""), "Older events", "text"))
                }
            }
        }
    }

    // ---- Server logs ----

    fun logs(lines: List<ServerLog.Line>): Html = html {
        pageHead(
            "Server logs", plain("The last 1,000 lines. Never contains content, and never paths of invite, reset, setup or share links."),
            html {
                element("button", "type" to "button", "class" to "btn outlined icon-lead", "data-copy-log" to true, "hidden" to true) {
                    icon("content_copy")
                    text("Copy")
                }
            },
        )
        if (lines.isEmpty()) {
            empty("Nothing logged since the server started.")
        } else {
            element("pre", "class" to "log mono", "id" to "serverLog") {
                lines.reversed().forEachIndexed { index, line ->
                    if (index > 0) text("\n")
                    val clock = CivilTime.local(line.at)
                    element("span", "class" to "ts") { text("${clock.clock}:${clock.second.toString().padStart(2, '0')}") }
                    text(" ")
                    element("span", "class" to when (line.level) { 'W' -> "lv-w"; 'E' -> "lv-e"; else -> null }) { text(line.level.toString()) }
                    text(" ${line.text}")
                }
            }
        }
    }

    // ---- About ----

    fun about(
        context: Context, panel: AdminPanel, serverName: String, named: Boolean, iconUrl: String?, uptime: String, startedAt: Instant,
        publicOrigin: String, organizationName: String, liveSwitch: io.hiki.server.LiveSwitch? = null,
    ): Html = html {
        pageHead("About this server")
        // RTC R3 (docs/rtc.md §0): the live relay's kill switch; HIKI_RTC_LIVE=off overrides it.
        if (liveSwitch != null) {
            section("Editing") {
                list {
                    settingRow(
                        context, "liveEditing", "Live editing",
                        when {
                            liveSwitch.forcedOff -> "Off for this server (HIKI_RTC_LIVE=off). Changes still sync, a moment slower."
                            liveSwitch.settingOn -> "People on the same page see each other’s typing as it happens. Off: changes still sync, a moment slower."
                            else -> "Off: changes still sync, a moment slower. Nothing is lost either way."
                        },
                        liveSwitch.settingOn && !liveSwitch.forcedOff, "sync", disabled = liveSwitch.forcedOff, back = Area.About.path,
                    )
                }
            }
        }
        section("Name and image") {
            list {
                row(
                    plain("Name and image"),
                    plain("${if (named) serverName else "$serverName (not named yet: the address is shown)"} · set by its Owners in $organizationName’s Settings; shown on sign-in pages and in the apps"),
                    html {
                        element("div", "class" to "lead sq") {
                            if (iconUrl != null) void("img", "src" to iconUrl, "alt" to "", "class" to "lead-img") else text(initials(serverName))
                        }
                    },
                    tag("Read-only"),
                )
                row(plain("Public address"), html { element("span", "class" to "mono") { text(publicOrigin) } }, iconLead("public"), tag("Read-only"))
            }
        }
        section("Server") {
            list {
                row(plain("Hiki server"), plain("${panel.versionLine} · workspace schema ${io.hiki.server.ServerSchema.VERSION} · accounts schema ${io.hiki.server.accounts.AccountsSchema.VERSION}"), iconLead("deployed_code"))
                row(plain("Data directory"), html { element("span", "class" to "mono") { text(panel.dataDirectory) } }, iconLead("folder"))
                row(plain("Server key"), plain("server-secret.key · 0600 · encrypts 2FA secrets and sync cursors"), iconLead("key"))
                row(plain("Command line"), html { element("span", "class" to "mono") { text("hiki-server admin setup-link | create-admin | reset-link | reset-2fa") } }, iconLead("terminal"))
                row(plain("Uptime"), plain("$uptime · started ${CivilTime.local(startedAt).date} ${CivilTime.local(startedAt).clock}"), iconLead("timer"))
            }
        }
    }
}
