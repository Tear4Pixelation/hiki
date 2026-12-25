package io.hiki.server.checks

import io.hiki.core.access.OrgId
import io.hiki.core.access.UserId
import io.hiki.core.accounts.LinkAudiences
import io.hiki.core.checks.CheckActionRequest
import io.hiki.core.checks.CheckActions
import io.hiki.core.checks.CheckFacts
import io.hiki.core.checks.CheckNames
import io.hiki.core.checks.CheckSettings
import io.hiki.core.notifications.NotificationEvent
import io.hiki.core.notifications.NotificationKind
import io.hiki.server.accounts.Accounts
import io.hiki.server.accounts.Actor
import io.hiki.server.accounts.LinkState
import io.hiki.server.accounts.ShareLink
import io.hiki.server.accounts.ShareLinks
import io.hiki.server.scheduler.Cadence
import io.hiki.server.scheduler.JobOutcome
import io.hiki.server.scheduler.JobRunner
import io.hiki.server.scheduler.SystemJob
import kotlinx.serialization.json.Json
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

/** A finding's state (docs/scheduler.md §4.2 `check_findings.state`). */
enum class FindingState { Open, Kept;

    val wire: String get() = name.lowercase()

    companion object {
        fun fromWire(value: String): FindingState = entries.firstOrNull { it.wire == value } ?: Open
    }
}

/** One row of `check_findings`: what a check found about one subject, and whether someone kept it. */
data class Finding(
    val check: String,
    val subjectId: String,
    val orgId: String?,
    val workspaceId: String?,
    val foundAt: Long,
    val facts: CheckFacts,
    val state: FindingState,
    val keptUntil: Long?,
    val keptBy: String?,
    val neverAsk: Boolean,
) {
    /** Listed as needing a look: open, or kept but due again. */
    fun isOpen(now: Long): Boolean = !neverAsk && (state == FindingState.Open || (keptUntil != null && keptUntil <= now))
}

/** What one run of a check found about one subject: its facts, the page the Inbox shows it under, who hears of it. */
data class CheckCandidate(
    val subjectId: String,
    val orgId: String?,
    val workspaceId: String?,
    val pageId: String?,
    val kind: NotificationKind,
    val facts: CheckFacts,
    /** The subject's creator or inviter (null: gone, then the Owners and Admins hear of it). */
    val creator: UserId?,
)

/**
 * The daily checks (docs/scheduler.md §4): system jobs `check:<name>` on the runner, daily at 04:00 server time. Each
 * run computes its findings from the database (never page content), keeps them in `check_findings` (Keep silences one
 * for the threshold period, "Don't ask again" for good), puts one upserted Inbox item per finding in its creator's Inbox
 * (and the Owners' and Admins' with "Tell: Creator and Admins", or when the creator is gone) and retracts it once the
 * finding is gone. Owners and Admins see the findings on Organization › Checks.
 */
class ScheduledChecks(private val accounts: Accounts) {
    private val clock get() = accounts.clock
    private val database get() = accounts.database
    private val finders = LinkedHashMap<String, suspend (Long) -> List<CheckCandidate>>()

    /** The checks with their labels and icons (admin pages), in the page's order. */
    val labels: MutableMap<String, Pair<String, String>> = linkedMapOf(
        CheckNames.LINKS_UNUSED to ("Unused public links" to "link_off"),
        CheckNames.LINKS_NO_EXPIRY to ("Public links without expiry" to "timer_off"),
        CheckNames.LINKS_EXPIRING to ("Links expiring soon" to "timer"),
    )

    init {
        finders[CheckNames.LINKS_UNUSED] = { now -> linkCandidates(CheckNames.LINKS_UNUSED, now) }
        finders[CheckNames.LINKS_NO_EXPIRY] = { now -> linkCandidates(CheckNames.LINKS_NO_EXPIRY, now) }
        finders[CheckNames.LINKS_EXPIRING] = { now -> linkCandidates(CheckNames.LINKS_EXPIRING, now) }
    }

    /** A check's own actions (S3: Extend a guest, Remove now): true when done (the finding resolves). */
    private val extraActions = HashMap<String, suspend (Finding, String, Actor.Person) -> Boolean>()

    fun addActions(check: String, handler: suspend (Finding, String, Actor.Person) -> Boolean) {
        extraActions[check] = handler
    }

    private val cadences = HashMap<String, Cadence>()

    /** Checks only the subject's creator hears of and acts on: nobody's setting, and not on Organization › Checks. */
    private val personal = HashSet<String>()

    /** Adds a check whose findings only ever concern the creator ([personal]); [handler] does all its actions, Keep too. */
    internal fun addPersonalCheck(name: String, label: String, iconName: String, finder: suspend (Long) -> List<CheckCandidate>, handler: suspend (Finding, String, Actor.Person) -> Boolean) {
        personal += name
        addCheck(name, label, iconName, finder = finder)
        addActions(name, handler)
    }

    /** [labels] of the checks an organization sets up and sees. */
    val organizationLabels: Map<String, Pair<String, String>> get() = labels.filterKeys { it !in personal }

    /** Adds a check (S3: guests, agent keys; the weekly quiet-threads digest with its own [cadence]). */
    fun addCheck(name: String, label: String, iconName: String, cadence: Cadence? = null, finder: suspend (Long) -> List<CheckCandidate>) {
        finders[name] = finder
        labels[name] = label to iconName
        if (cadence != null) cadences[name] = cadence
    }

    val names: List<String> get() = finders.keys.toList()

    /** The system jobs of the checks on [runner]: daily at 04:00 server time (after the 03:00 backup). */
    fun register(runner: JobRunner, cadence: Cadence = Cadence.DailyAt(4, 0)) {
        for (name in finders.keys) {
            val (label, iconName) = labels.getValue(name)
            runner.register(
                SystemJob(
                    id = jobId(name), kind = KIND, label = label, cadence = cadences[name] ?: cadence, iconName = iconName,
                    detail = { "${openCount(name)} open findings" },
                ) { _, now -> run(name, now); JobOutcome.Done() },
            )
        }
    }

    /** One run of [check] at [now]: its findings recomputed, the Inbox items upserted or retracted. Returns the open count. */
    suspend fun run(check: String, now: Long = clock.now().toEpochMilliseconds()): Int {
        val finder = finders[check] ?: return 0
        val candidates = finder(now).associateBy { it.subjectId }
        val existing = findings(check).associateBy { it.subjectId }
        var open = 0
        for ((subjectId, candidate) in candidates) {
            val row = existing[subjectId]
            if (row != null && (row.neverAsk || (row.state == FindingState.Kept && (row.keptUntil ?: Long.MAX_VALUE) > now))) continue
            val isNew = row == null || row.state != FindingState.Open
            upsert(check, candidate, if (isNew) now else row!!.foundAt)
            notify(check, candidate, fresh = isNew, now)
            open++
        }
        for ((subjectId, row) in existing) {
            if (subjectId in candidates) continue
            delete(check, subjectId)
            if (row.state == FindingState.Open || row.state == FindingState.Kept) accounts.notifier.retract(null, CheckNames.sourceKey(check, subjectId))
        }
        return open
    }

    private suspend fun notify(check: String, candidate: CheckCandidate, fresh: Boolean, now: Long) {
        val settings = settingsOf(candidate.orgId)
        val recipients = LinkedHashSet<UserId>()
        val creatorActive = candidate.creator?.let { accounts.user(it) }?.let { it.status == io.hiki.server.accounts.UserStatus.Active } == true
        if (creatorActive) recipients += candidate.creator!!
        if (check !in personal && (!creatorActive || settings.tellAdmins)) candidate.orgId?.let { recipients += accounts.organizations.current().administratorsOf(OrgId(it)) }
        val event = NotificationEvent(
            kind = candidate.kind, sourceKey = CheckNames.sourceKey(check, candidate.subjectId), fresh = fresh, at = now, actor = null,
            workspaceId = candidate.workspaceId, pageId = candidate.pageId, check = candidate.facts,
        )
        for (recipient in recipients) accounts.notifier.notify(recipient, event)
    }

    // ---- The link checks (C1–C3) ----

    /** The organization of [workspaceId] (null: a personal workspace). */
    private fun orgOf(roster: io.hiki.server.accounts.LinkRoster, workspaceId: String): String? = roster.organizationOf(workspaceId)?.value

    private suspend fun linkCandidates(check: String, now: Long): List<CheckCandidate> {
        val roster = accounts.links.current()
        val active = roster.links.values.filter { link ->
            link.state == LinkState.Active && link.revokedAt == null && (link.expiresAt == null || link.expiresAt.toEpochMilliseconds() > now)
        }
        val opens13 = accounts.linkUsage.opens(active.map { it.id.value }, LinkUsage.RETENTION_WEEKS)
        val opens4 = accounts.linkUsage.opens(active.map { it.id.value }, 4)
        val settingsCache = HashMap<String?, CheckSettings>()
        val result = ArrayList<CheckCandidate>()
        for (link in active) {
            val orgId = orgOf(roster, link.workspaceId)
            val settings = settingsCache.getOrPut(orgId) { settingsOf(orgId) }
            val rule = settings.rule(check) ?: continue
            if (!rule.on) continue
            val threshold = rule.days.days.inWholeMilliseconds
            val matches = when (check) {
                CheckNames.LINKS_UNUSED -> {
                    val public = link.audience == LinkAudiences.ANYONE || (settings.includeSignedIn && link.audience == LinkAudiences.SIGNED_IN)
                    val lastSeen = (link.lastUsedAt ?: link.createdAt).toEpochMilliseconds()
                    public && now - lastSeen >= threshold
                }
                CheckNames.LINKS_NO_EXPIRY -> link.audience == LinkAudiences.ANYONE && link.expiresAt == null && now - link.createdAt.toEpochMilliseconds() >= threshold
                CheckNames.LINKS_EXPIRING -> link.expiresAt != null && link.expiresAt.toEpochMilliseconds() - now <= threshold && (opens4[link.id.value] ?: 0) > 0
                else -> false
            }
            if (!matches) continue
            result += CheckCandidate(
                subjectId = link.id.value, orgId = orgId, workspaceId = link.workspaceId,
                pageId = link.target.id.takeIf { link.target.kind == "page" },
                kind = NotificationKind.LinkCheck,
                facts = CheckFacts(
                    check = check, subjectId = link.id.value, audience = link.audience, createdAt = link.createdAt.toEpochMilliseconds(),
                    lastUsedAt = link.lastUsedAt?.toEpochMilliseconds(), opens13Weeks = opens13[link.id.value] ?: 0, opens4Weeks = opens4[link.id.value] ?: 0,
                    expiresAt = link.expiresAt?.toEpochMilliseconds(), thresholdDays = rule.days, creatorId = link.createdBy.value,
                ),
                creator = link.createdBy,
            )
        }
        return result
    }

    // ---- Actions (§4.3: Revoke · Keep · Set expiry · Extend · Let it expire · Don't ask again) ----

    /**
     * An action from the Inbox by [userId]: allowed for the subject's creator and the organization's Owners and Admins
     * (for whom the finding is listed). False: no such finding, or not theirs.
     */
    suspend fun act(userId: UserId, request: CheckActionRequest): Boolean {
        val finding = findings(request.check).firstOrNull { it.subjectId == request.subjectId } ?: return false
        if (!mayAct(userId, finding)) return false
        return apply(finding, request.action, Actor.Person(userId, null), userId)
    }

    /** An Owner's or Admin's action on Organization › Checks ([orgId]'s findings and personal workspaces' links). */
    suspend fun actAsAdmin(orgId: OrgId, actor: Actor.Person, check: String, subjectId: String, action: String): Boolean {
        val finding = findings(check).firstOrNull { it.subjectId == subjectId } ?: return false
        if (check in personal || (finding.orgId != null && finding.orgId != orgId.value)) return false
        return apply(finding, action, actor, actor.userId)
    }

    /**
     * Whether a person may manage a link now, by the links API's own rule (`LinkService.mayManage`: View and Full on its
     * page, or the workspace's Admin for a type's link); set by the module. Unset: only the organization's Owners and
     * Admins act on link findings.
     */
    @kotlin.concurrent.Volatile
    var mayManageLink: (suspend (UserId, ShareLink) -> Boolean)? = null

    /**
     * The organization's Owners and Admins (for its findings), or the subject's creator. A link's creator only while they
     * may still manage it (security fix 2026-12-05: a creator who lost the page or the workspace could still revoke,
     * extend or keep its link from the Inbox).
     */
    private suspend fun mayAct(userId: UserId, finding: Finding): Boolean {
        val orgId = finding.orgId.takeIf { finding.check !in personal }
        if (orgId != null && userId in accounts.organizations.current().administratorsOf(OrgId(orgId))) return true
        if (creatorOf(finding) != userId) return false
        if (finding.check !in LINK_CHECKS) return true
        val link = accounts.links.current().link(io.hiki.core.access.LinkId(finding.subjectId)) ?: return false
        return mayManageLink?.invoke(userId, link) == true
    }

    private fun creatorOf(finding: Finding): UserId? = finding.facts.creatorId?.let(::UserId)

    private suspend fun apply(finding: Finding, action: String, actor: Actor.Person, userId: UserId): Boolean {
        val now = clock.now()
        val key = CheckNames.sourceKey(finding.check, finding.subjectId)
        val rule = settingsOf(finding.orgId).rule(finding.check)
        val linkId = io.hiki.core.access.LinkId(finding.subjectId)
        val link: ShareLink? = if (finding.check in LINK_CHECKS) accounts.links.current().link(linkId) else null
        // A check's own actions (S3): done resolves the finding; Keep, Let it happen and Don't ask again are shared below.
        val shared = finding.check !in personal && (action == CheckActions.KEEP || action == CheckActions.NEVER_ASK || action == CheckActions.LET_EXPIRE)
        val extra = extraActions[finding.check]
        if (extra != null && !shared) {
            if (!extra(finding, action, actor)) return false
            resolve(finding, key)
            return true
        }
        when (action) {
            CheckActions.REVOKE -> {
                if (link == null || !accounts.links.revoke(linkId, actor)) return false
                resolve(finding, key)
            }
            CheckActions.SET_EXPIRY, CheckActions.EXTEND -> {
                if (link == null) return false
                val base = if (action == CheckActions.EXTEND) maxOf(link.expiresAt ?: now, now) else now
                accounts.links.update(linkId, ShareLinks.Changes(expiresAt = base + EXTENSION_DAYS.days), actor) ?: return false
                resolve(finding, key)
            }
            CheckActions.KEEP -> keep(finding, now.toEpochMilliseconds() + (rule?.days ?: 90).days.inWholeMilliseconds, userId, key)
            CheckActions.LET_EXPIRE -> keep(finding, link?.expiresAt?.toEpochMilliseconds() ?: finding.facts.expiresAt ?: (now + 30.days).toEpochMilliseconds(), userId, key)
            CheckActions.NEVER_ASK -> {
                database.transaction { execute("UPDATE check_findings SET never_ask = 1, kept_by = ? WHERE check_name = ? AND subject_id = ?", userId.value, finding.check, finding.subjectId) }
                accounts.notifier.retract(null, key)
            }
            else -> return false
        }
        return true
    }

    private suspend fun keep(finding: Finding, until: Long, userId: UserId, key: String) {
        database.transaction {
            execute(
                "UPDATE check_findings SET state = ?, kept_until = ?, kept_by = ? WHERE check_name = ? AND subject_id = ?",
                FindingState.Kept.wire, until, userId.value, finding.check, finding.subjectId,
            )
        }
        // Kept: the item leaves every recipient's Inbox; it comes back (fresh) if it is still found after [until].
        accounts.notifier.retract(null, key)
    }

    /** [check]'s finding about [subjectId] was dealt with elsewhere: it and its Inbox items go. */
    suspend fun settle(check: String, subjectId: String) {
        delete(check, subjectId)
        accounts.notifier.retract(null, CheckNames.sourceKey(check, subjectId))
    }

    private suspend fun resolve(finding: Finding, key: String) {
        delete(finding.check, finding.subjectId)
        accounts.notifier.retract(null, key)
    }

    // ---- The table ----

    suspend fun findings(check: String? = null): List<Finding> = database.transaction {
        val sql = "SELECT check_name, subject_id, org_id, workspace_id, found_at, detail_json, state, kept_until, kept_by, never_ask FROM check_findings"
        val read = { row: io.hiki.core.sql.SqlRow ->
            Finding(
                row.text(0), row.text(1), row.textOrNull(2), row.textOrNull(3), row.long(4),
                runCatching { json.decodeFromString(CheckFacts.serializer(), row.text(5)) }.getOrElse { CheckFacts(row.text(0), row.text(1)) },
                FindingState.fromWire(row.text(6)), if (row.isNull(7)) null else row.long(7), row.textOrNull(8), row.long(9) != 0L,
            )
        }
        if (check == null) query("$sql ORDER BY check_name, found_at", readRow = read) else query("$sql WHERE check_name = ? ORDER BY found_at", check, readRow = read)
    }

    /** Findings listed for [orgId]'s Owners and Admins: the organization's and the personal workspaces' (no titles). */
    suspend fun findingsFor(orgId: OrgId): List<Finding> = findings().filter { it.check !in personal && (it.orgId == null || it.orgId == orgId.value) }

    suspend fun openCount(check: String): Int {
        val now = clock.now().toEpochMilliseconds()
        return findings(check).count { it.isOpen(now) }
    }

    private suspend fun upsert(check: String, candidate: CheckCandidate, foundAt: Long) {
        database.transaction {
            execute(
                """INSERT INTO check_findings(check_name, subject_id, org_id, workspace_id, found_at, detail_json, state, kept_until, kept_by, never_ask)
                  VALUES (?, ?, ?, ?, ?, ?, 'open', NULL, NULL, 0)
                  ON CONFLICT(check_name, subject_id) DO UPDATE SET org_id = excluded.org_id, workspace_id = excluded.workspace_id,
                    found_at = excluded.found_at, detail_json = excluded.detail_json, state = 'open', kept_until = NULL""",
                check, candidate.subjectId, candidate.orgId, candidate.workspaceId, foundAt, json.encodeToString(CheckFacts.serializer(), candidate.facts),
            )
        }
    }

    private suspend fun delete(check: String, subjectId: String) {
        database.transaction { execute("DELETE FROM check_findings WHERE check_name = ? AND subject_id = ?", check, subjectId) }
    }

    /** [orgId]'s check settings; personal workspaces (null) use the defaults. */
    suspend fun settingsOf(orgId: String?): CheckSettings =
        orgId?.let { accounts.organizations.organization(OrgId(it))?.settings?.checks } ?: CheckSettings()

    /** When the checks last ran (the Checks page's "last run today 04:00"), and when next. */
    suspend fun lastRunAt(): Instant? = finders.keys.mapNotNull { accounts.jobs.get(jobId(it))?.lastRunAt }.maxOrNull()?.let(Instant::fromEpochMilliseconds)

    /** Makes every check due now (Run now). */
    suspend fun runAllNow() {
        for (name in finders.keys) accounts.jobs.runNow(jobId(name))
    }

    init {
        // S3 (§4.2 C4, C5): after every field above is set.
        AccountChecks.install(accounts, this)
    }

    companion object {
        const val KIND: String = "check"
        const val EXTENSION_DAYS: Int = 30
        private val LINK_CHECKS = setOf(CheckNames.LINKS_UNUSED, CheckNames.LINKS_NO_EXPIRY, CheckNames.LINKS_EXPIRING)

        fun jobId(check: String): String = "check:$check"

        internal val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
    }
}
