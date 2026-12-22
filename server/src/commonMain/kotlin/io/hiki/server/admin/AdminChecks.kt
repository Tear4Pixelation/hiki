package io.hiki.server.admin

import io.hiki.core.accounts.LinkAudiences
import io.hiki.core.checks.CheckActions
import io.hiki.core.checks.CheckNames
import io.hiki.core.checks.CheckSettings
import io.hiki.server.accounts.Html
import io.hiki.server.accounts.html
import io.hiki.server.admin.AdminKit.actionButton
import io.hiki.server.admin.AdminKit.chip
import io.hiki.server.admin.AdminKit.hint
import io.hiki.server.admin.AdminKit.icon
import io.hiki.server.admin.AdminKit.iconLead
import io.hiki.server.admin.AdminKit.list
import io.hiki.server.admin.AdminKit.pageHead
import io.hiki.server.admin.AdminKit.plain
import io.hiki.server.admin.AdminKit.postForm
import io.hiki.server.admin.AdminKit.row
import io.hiki.server.admin.AdminKit.section
import io.hiki.server.admin.AdminKit.switchForm
import io.hiki.server.admin.AdminKit.tag
import io.hiki.server.checks.Finding
import io.hiki.server.checks.FindingState
import kotlin.time.Instant

/**
 * **Organization › Checks** for Owners and Admins (docs/scheduler.md §4.3, mockup "Admin": findings, settings, empty):
 * the daily checks' findings grouped by check with Revoke / Keep (two actions wrap on narrow), filter chips, and the
 * checks' switches and thresholds with "Who hears about a finding" (Q10: settings on this page). Links of personal
 * workspaces are listed without titles ("A personal page"), as Share links does.
 */
internal object AdminChecks {
    const val ACTION_PATH = "/admin/checks/action"
    const val RUN_PATH = "/admin/checks/run"
    const val SETTINGS_PATH = "/admin/checks/settings"

    /** A finding as the page lists it: the title (null: a personal page), the creator's name. */
    class Row(val finding: Finding, val title: String?, val creatorName: String?)

    val FILTERS = listOf("all" to "All", "links" to "Links", "guests" to "Guests", "agents" to "Agents", "kept" to "Kept")

    private fun group(check: String): String = when (check) {
        CheckNames.GUESTS_REMOVAL -> "guests"
        CheckNames.AGENT_KEYS -> "agents"
        else -> "links"
    }

    private val DESCRIPTIONS = mapOf(
        CheckNames.LINKS_UNUSED to "Anyone links not opened for",
        CheckNames.LINKS_NO_EXPIRY to "Anyone links without an expiry older than",
        CheckNames.LINKS_EXPIRING to "Tell the creator before a used link expires",
        CheckNames.GUESTS_REMOVAL to "Before a guest’s remove-after date",
        CheckNames.AGENT_KEYS to "Before an agent key expires",
        CheckNames.QUIET_COMMENTS to "Weekly digest to the thread’s starter after",
    )

    private val NOTES = mapOf(
        CheckNames.LINKS_UNUSED to "not opened in",
        CheckNames.LINKS_NO_EXPIRY to "older than",
        CheckNames.LINKS_EXPIRING to "within",
        CheckNames.GUESTS_REMOVAL to "within",
        CheckNames.AGENT_KEYS to "within",
    )

    fun page(
        context: AdminOrgPages.OrgContext,
        labels: Map<String, Pair<String, String>>,
        rows: List<Row>,
        settings: CheckSettings,
        filter: String,
        lastRun: Instant?,
    ): Html = html {
        val now = context.now
        val nowMillis = now.toEpochMilliseconds()
        val open = rows.filter { it.finding.isOpen(nowMillis) }
        val kept = rows.filter { !it.finding.isOpen(nowMillis) }
        val sub = buildString {
            append("Daily at 04:00 · ")
            append(if (lastRun == null) "not run yet" else "last run ${AdminTimes.moment(lastRun, now).replaceFirstChar { it.lowercase() }}")
            if (open.isNotEmpty()) append(" · found ${open.size} ${if (open.size == 1) "thing" else "things"} to look at")
        }
        pageHead("Checks", plain(sub), actionButton(RUN_PATH, context.csrf, "Run now", "outlined", iconName = "play_arrow"))
        if (rows.isEmpty()) {
            element("div", "class" to "empty") {
                icon("verified", "s24")
                element("div", "class" to "empty-title") { text("Nothing needs a look") }
                element("div") { text("Unused and long-lived public links, guests about to be removed and expiring agent keys show here.") }
            }
        } else {
            element("div", "class" to "toolbar") {
                element("div", "class" to "chips") {
                    for ((slug, label) in FILTERS) {
                        val count = when (slug) {
                            "all" -> open.size
                            "kept" -> kept.size
                            else -> open.count { group(it.finding.check) == slug }
                        }
                        chip("$label · $count", "${context.path(OrgArea.Checks)}?filter=$slug", filter == slug)
                    }
                }
            }
            val shown = when (filter) {
                "kept" -> kept
                "all" -> open
                else -> open.filter { group(it.finding.check) == filter }
            }
            for ((check, checkRows) in shown.groupBy { it.finding.check }) {
                val (label, _) = labels[check] ?: (check to "fact_check")
                val rule = settings.rule(check)
                val note = NOTES[check]?.let { prefix -> rule?.let { "· $prefix ${daysText(it.days)}" } }
                section(label, note) {
                    list {
                        for (row in checkRows) findingRow(context, row, nowMillis)
                    }
                }
            }
        }
        settingsSection(context, labels, settings)
    }

    private fun io.hiki.server.accounts.HtmlBuilder.findingRow(context: AdminOrgPages.OrgContext, row: Row, now: Long) {
        val finding = row.finding
        val facts = finding.facts
        val isLink = group(finding.check) == "links"
        val headline = html {
            if (row.title != null) text(row.title) else element("span", "class" to "muted") { text(if (isLink) "A personal page" else facts.subjectName ?: "—") }
            when (facts.audience) {
                LinkAudiences.ANYONE -> append(tag("Anyone"))
                LinkAudiences.SIGNED_IN -> append(tag("Signed in"))
                null -> if (finding.check == CheckNames.GUESTS_REMOVAL) append(tag("Guest", "t"))
            }
        }
        val parts = ArrayList<String>()
        row.creatorName?.let { parts += it }
        when (finding.check) {
            CheckNames.LINKS_UNUSED -> {
                parts += facts.lastUsedAt?.let { "last opened ${AdminTimes.ago(Instant.fromEpochMilliseconds(it), context.now)}" } ?: "never opened"
                if (facts.lastUsedAt == null) facts.createdAt?.let { parts += "created ${AdminGuests.day(Instant.fromEpochMilliseconds(it))}" }
                parts += "${facts.opens13Weeks ?: 0} ${if (facts.opens13Weeks == 1) "open" else "opens"} in 13 weeks"
            }
            CheckNames.LINKS_NO_EXPIRY -> {
                facts.createdAt?.let { parts += "created ${AdminGuests.day(Instant.fromEpochMilliseconds(it))}" }
                parts += "${facts.opens4Weeks ?: 0} ${if (facts.opens4Weeks == 1) "open" else "opens"} in 4 weeks"
            }
            CheckNames.LINKS_EXPIRING, CheckNames.AGENT_KEYS -> facts.expiresAt?.let { parts += "expires ${AdminGuests.day(Instant.fromEpochMilliseconds(it))}" }
            CheckNames.GUESTS_REMOVAL -> facts.expiresAt?.let { parts += "removed on ${AdminGuests.day(Instant.fromEpochMilliseconds(it))}" }
        }
        if (finding.state == FindingState.Kept && finding.keptUntil != null && finding.keptUntil > now) parts += "kept until ${AdminGuests.day(Instant.fromEpochMilliseconds(finding.keptUntil))}"
        if (finding.neverAsk) parts += "won’t be asked again"
        val fields = mapOf("check" to finding.check, "subject" to finding.subjectId)
        val primary: Html? = when (finding.check) {
            CheckNames.LINKS_UNUSED -> actionButton(ACTION_PATH, context.csrf, "Revoke", "text", fields + ("action" to CheckActions.REVOKE), extraClass = "danger")
            CheckNames.LINKS_NO_EXPIRY -> actionButton(ACTION_PATH, context.csrf, "Set expiry", "text", fields + ("action" to CheckActions.SET_EXPIRY))
            CheckNames.LINKS_EXPIRING -> actionButton(ACTION_PATH, context.csrf, "Extend 30 days", "text", fields + ("action" to CheckActions.EXTEND))
            CheckNames.GUESTS_REMOVAL -> actionButton(ACTION_PATH, context.csrf, "Extend", "text", fields + ("action" to CheckActions.EXTEND))
            CheckNames.AGENT_KEYS -> actionButton(ACTION_PATH, context.csrf, "Revoke", "text", fields + ("action" to CheckActions.REVOKE), extraClass = "danger")
            else -> null
        }
        val secondaryLabel = when (finding.check) {
            CheckNames.GUESTS_REMOVAL, CheckNames.LINKS_EXPIRING -> "Let it happen"
            else -> "Keep"
        }
        val open = finding.isOpen(now)
        val trail = html {
            if (open) {
                if (primary != null) append(primary)
                append(actionButton(ACTION_PATH, context.csrf, secondaryLabel, "text", fields + ("action" to if (secondaryLabel == "Keep") CheckActions.KEEP else CheckActions.LET_EXPIRE)))
            }
        }
        val lead = when (finding.check) {
            CheckNames.GUESTS_REMOVAL -> iconLead("person_remove", "w")
            CheckNames.AGENT_KEYS -> iconLead("key", "w")
            CheckNames.LINKS_NO_EXPIRY -> iconLead("timer_off", "w")
            else -> iconLead("link", "w")
        }
        row(headline, plain(parts.joinToString(" · ")), lead, trail, tall = true, trailingActions = if (open) 2 else 0)
    }

    private fun io.hiki.server.accounts.HtmlBuilder.settingsSection(context: AdminOrgPages.OrgContext, labels: Map<String, Pair<String, String>>, settings: CheckSettings) {
        section("What’s checked") {
            list {
                for ((check, labelAndIcon) in labels) {
                    val rule = settings.rule(check) ?: continue
                    val (label, iconName) = labelAndIcon
                    val choices = CheckSettings.CHOICES[check].orEmpty()
                    val trail = html {
                        postForm(SETTINGS_PATH, context.csrf, mapOf("check" to check, "key" to "days")) {
                            element("select", "name" to "value", "class" to "ddb", "aria-label" to "$label: threshold", "disabled" to !rule.on) {
                                for (days in choices) element("option", "value" to days.toString(), "selected" to (days == rule.days)) { text(daysText(days)) }
                            }
                            // Applies on change (the script hides this button), as Who has access's pickers.
                            element("button", "type" to "submit", "class" to "btn text", "data-auto-submit-fallback" to true) { text("Save") }
                        }
                        append(switchForm("$SETTINGS_PATH?check=$check", context.csrf, "on", rule.on, label = label))
                    }
                    row(plain(label), plain(DESCRIPTIONS[check] ?: ""), iconLead(iconName), trail, trailingActions = 0)
                }
                row(
                    plain("Who hears about a finding"), plain("Always listed here. The Inbox item goes to…"), iconLead("campaign"),
                    AdminKit.buttonGroup(SETTINGS_PATH, context.csrf, "tell", listOf("creator" to "Creator", "both" to "Creator and Admins"), if (settings.tellAdmins) "both" else "creator"),
                )
            }
            hint("Checks never read page content. A link “open” is counted per week, without who opened it or from where, and kept 13 weeks.")
        }
    }

    fun daysText(days: Int): String = when {
        days >= 365 && days % 365 == 0 -> if (days == 365) "1 year" else "${days / 365} years"
        days in listOf(91, 182) -> "${days / 30} months"
        else -> "$days days"
    }
}
