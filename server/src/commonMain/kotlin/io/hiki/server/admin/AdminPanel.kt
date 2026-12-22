package io.hiki.server.admin

import io.hiki.core.access.UserId
import io.hiki.core.sync.FeedScopeKind
import io.hiki.core.sync.ScopeLevel
import io.hiki.core.sync.wireName
import io.hiki.server.SERVER_VERSION
import io.hiki.server.ServerSecurity
import io.hiki.server.SyncSockets
import io.hiki.server.accounts.Accounts
import io.hiki.server.accounts.AuthenticatedSession
import io.hiki.server.accounts.RegisteredWorkspace
import io.hiki.server.accounts.ServerRole
import io.hiki.server.accounts.User
import io.hiki.server.accounts.UserFilter
import io.hiki.server.accounts.UserStatus
import io.hiki.server.admin.backups.Backups
import io.hiki.server.platformName
import io.hiki.server.workspaces.WorkspaceUse
import io.hiki.server.workspaces.Workspaces
import io.ktor.http.Url
import io.ktor.http.hostWithPortIfSpecified
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlin.time.Duration
import io.hiki.server.MonotonicClock

/**
 * The server admin panel's state and its read side (A31, "UI-facing API: Server admin panel"). **Server admins never see
 * page titles or text** (A30): everything here is names, ids, counts, sizes and times, from `accounts.db`, file sizes,
 * and the workspaces' access state (levels per page id, counted) and sync counters; never a row's content.
 */
class AdminPanel(
    val accounts: Accounts,
    val security: ServerSecurity,
    val workspaces: Workspaces,
    val sockets: SyncSockets?,
    val backups: Backups,
    val serverLog: ServerLog,
    val dataDirectory: String,
    /** Coroutines of the server (background backups). */
    val scope: CoroutineScope,
    val startedAt: Instant = accounts.clock.now(),
    /** Organization administration (M8.6): the server scope's Organizations area and the organization scopes. */
    val organizations: io.hiki.server.workspaces.Organizations = io.hiki.server.workspaces.Organizations(workspaces, accounts),
    /** Groups and blocks (M8.7): the organization scope's Groups and Blocked areas. */
    val groups: io.hiki.server.workspaces.Groups = io.hiki.server.workspaces.Groups(workspaces, accounts, organizations),
    /** Invite links (M8.7 GR-M5): the organization scope's Invite links area. */
    val inviteLinks: io.hiki.server.workspaces.InviteLinks = io.hiki.server.workspaces.InviteLinks(workspaces, accounts, organizations, groups),
    /** A35's storage quotas: usage and quota per workspace on Storage, the default and each workspace's own quota. */
    val quotas: io.hiki.server.workspaces.StorageQuotas = io.hiki.server.workspaces.StorageQuotas(accounts, workspaces.registry.files, io.hiki.server.ServerLimits().workspaceQuotaBytes),
    /** M9.7: who views the panel, the Owners and the agents ([AdminDirectory] on the accounts backend). */
    val directory: AdminDirectory = AccountsAdminDirectory(accounts, organizations, io.hiki.server.workspaces.AgentService(accounts, workspaces)),
    /** docs/scheduler.md §4.3: the job runner behind Server › Scheduled jobs (null: a panel without one, in tests). */
    val jobRunner: io.hiki.server.scheduler.JobRunner? = null,
    /** docs/publish.md §11.3: Publishing › Addresses (null: a panel without published sites, in tests). */
    internal val addresses: io.hiki.server.publish.AddressService? = null,
) {
    internal val clock get() = accounts.clock
    internal val registry get() = workspaces.registry
    internal val host: String = Url(accounts.config.publicOrigin).hostWithPortIfSpecified
    internal val version: String = SERVER_VERSION

    /** "0.8.0-dev (native, linux)" for About. */
    internal val versionLine: String get() = "$SERVER_VERSION ($platformName)"

    // ---- The frame ----

    internal suspend fun frame(session: AuthenticatedSession): FrameInfo {
        val badges = LinkedHashMap<Area, Pair<String, String>>()
        val pending = accounts.admin.pendingSignups().size
        if (pending > 0) badges[Area.Invites] = "error" to pending.toString()
        val warnings = warnings().size
        if (warnings > 0) badges[Area.Overview] = "soft" to warnings.toString()
        return FrameInfo(
            serverName = accounts.admin.serverName(), host = host, version = version, iconUrl = accounts.serverIcon?.current()?.url,
            csrf = session.session.csrfToken, badges = badges, account = frameAccount(session), signOutPath = directory.signOutPath(session),
        )
    }

    /** The sidebar's account row: who is signed in here. */
    internal fun frameAccount(session: AuthenticatedSession): FrameAccount =
        FrameAccount(session.user.displayName, session.user.username, session.user.isAdminAccount)

    // ---- Overview ----

    /** A warning banner of the Overview (A31): what it says and where "Review" leads. */
    internal class Warning(
        val text: String,
        val bold: String?,
        val href: String,
        val info: Boolean = false,
        val iconName: String = "gpp_maybe",
        /** The banner's button ("Review" by default). */
        val actionLabel: String = "Review",
        /** A note under the banners (the CLI alternative). */
        val note: String? = null,
    )

    internal suspend fun warnings(): List<Warning> {
        val warnings = ArrayList<Warning>()
        // ui-admin-merged.md §4 "Not now": a person's account keeps running the server until the admin account exists.
        if (!directory.hasAdminAccount()) {
            warnings += Warning(
                " Your own account keeps running the server until you create it; it stays your account with its workspaces.",
                "This server has no admin account yet.", io.hiki.server.accounts.AdminAccountPaths.TRANSITION,
                iconName = "warning", actionLabel = "Create admin account",
                note = "Or on the server: hiki-server admin setup-link prints a link that creates it.",
            )
        }
        val noTwoFactor = accounts.admin.adminsWithoutTwoFactor()
        if (noTwoFactor.isNotEmpty()) {
            val names = noTwoFactor.joinToString(", ") { it.displayName }
            val verb = if (noTwoFactor.size > 1) " run the server without two-factor authentication (optional)." else " runs the server without two-factor authentication (optional)."
            warnings += Warning(verb, names, Area.Security.path, info = true, iconName = "shield_lock")
        }
        val schedule = backups.schedule()
        val last = backups.list().firstOrNull { it.kind != io.hiki.server.admin.backups.BackupKind.Uploaded }
        val now = clock.now()
        when {
            backups.lastFailure != null -> warnings += Warning(" The last backup failed. Check the server logs.", null, Area.Backups.path, iconName = "error")
            !schedule.enabled -> warnings += Warning(" Automatic backups are off.", null, Area.Backups.path, iconName = "backup")
            last == null && now - startedAt > 1.days -> warnings += Warning(" No backup has been made yet.", null, Area.Backups.path, iconName = "backup")
            last != null && now - last.createdAt > 2.days -> warnings += Warning(" No backup for ${(now - last.createdAt).inWholeDays} days.", null, Area.Backups.path, iconName = "backup")
        }
        val disk = diskSpaceOf(dataDirectory)
        if (disk != null && disk.total > 0 && disk.free * 10 < disk.total) {
            warnings += Warning(" Less than 10 % of the disk is free (${formatBytes(disk.free)}).", null, Area.Storage.path, iconName = "hard_drive")
        }
        // docs/scheduler.md §4.2 S3: scheduler health (failed jobs, or the runner more than an hour behind).
        val jobCounts = accounts.jobs.counts(now.toEpochMilliseconds())
        val oldestDue = accounts.jobs.nextDue()
        when {
            jobCounts.failed > 0 -> warnings += Warning(" ${jobCounts.failed} scheduled job${if (jobCounts.failed > 1) "s" else ""} failed.", null, Area.Jobs.path, iconName = "error")
            oldestDue != null && now.toEpochMilliseconds() - oldestDue > AdminJobs.BEHIND_MILLIS ->
                warnings += Warning(" Scheduled jobs are more than an hour behind.", null, Area.Jobs.path, iconName = "schedule")
        }
        val pending = accounts.admin.pendingSignups().size
        if (pending > 0) warnings += Warning("$pending sign-up${if (pending > 1) "s" else ""} waiting for approval.", null, Area.Invites.path, info = true, iconName = "how_to_reg")
        return warnings
    }

    /** Counters of the open workspaces' sync services since they opened ("Sync since start", `SyncService.health()`). */
    internal class SyncTotals(
        val feeds: Long, val fullFeeds: Long, val abortedFeeds: Long,
        val accepted: Long, val duplicate: Long, val rejected: Long,
        val conflictCopies: Long, val cursorsRefused: Long,
        val replicas: Int, val maxLag: Long, val openWorkspaces: Int,
        /** R5.1: the open workspaces' last text-log runs (null: none ran); counts only. */
        val textLog: TextLogTotals? = null,
    )

    /** R5.1 (docs/rtc-r5.md §4.3): typing older than the retention, summed over the open workspaces' last runs. */
    internal class TextLogTotals(val mode: String, val keepMillis: Long, val lastRunOperations: Long, val totalOperations: Long, val totalBytes: Long)

    internal suspend fun syncTotals(): SyncTotals {
        var feeds = 0L
        var full = 0L
        var aborted = 0L
        var accepted = 0L
        var duplicate = 0L
        var rejected = 0L
        var conflicts = 0L
        var refused = 0L
        var replicas = 0
        var maxLag = 0L
        val textLogs = ArrayList<io.hiki.server.TextLogReport>()
        val dayAgo = (clock.now() - 1.days).toEpochMilliseconds()
        val open = registry.openWorkspaceIds()
        for (workspaceId in open) {
            val health = (registry.withWorkspace(workspaceId) { it.service.health() } as? WorkspaceUse.Done)?.value ?: continue
            val counters = health.counters
            feeds += counters.feedsServed
            full += counters.fullFeeds
            aborted += counters.feedsAborted
            accepted += counters.operationsAccepted
            duplicate += counters.operationsDuplicate
            rejected += counters.operationsRejected
            conflicts += counters.conflictCopies
            refused += counters.cursorsRefused
            health.textLog?.let(textLogs::add)
            val live = health.replicas.filter { it.lastFeedAtMillis >= dayAgo }
            replicas += live.size
            maxLag = maxOf(maxLag, live.maxOfOrNull { it.lagOperations } ?: 0L)
        }
        val textLog = textLogs.lastOrNull()?.let { last ->
            TextLogTotals(last.mode, last.keepMillis, textLogs.sumOf { it.operations }, textLogs.sumOf { it.totalOperations }, textLogs.sumOf { it.totalBytes })
        }
        return SyncTotals(feeds, full, aborted, accepted, duplicate, rejected, conflicts, refused, replicas, maxLag, open.size, textLog)
    }

    /** Live sessions by kind (the Overview's "At a glance"). */
    internal suspend fun userCounts(): Triple<Int, Int, Int> {
        val all = accounts.admin.listUsers(UserFilter.All)
        return Triple(all.count { it.user.status == UserStatus.Active }, all.count { it.user.status == UserStatus.Disabled }, all.count { it.user.status == UserStatus.Pending })
    }

    /**
     * The share links of the admin panel (ui-admin.md "Share links", M8.5): every active link of [workspaceIds] (null:
     * the server), newest first, with its level from the workspace's access entries. [withTitles] (the organization
     * scope only, whose admins read their workspaces, A30) adds the target page's title; server admins get ids.
     */
    internal suspend fun linkRows(workspaceIds: Set<String>?, withTitles: Boolean): List<AdminPages.LinkRow> {
        val roster = accounts.links.current()
        val now = accounts.clock.now()
        val links = roster.links.values
            .filter { it.state == io.hiki.server.accounts.LinkState.Active && (workspaceIds == null || it.workspaceId in workspaceIds) }
            .sortedByDescending { it.createdAt }.take(500)
        val names = HashMap<String, String>()
        val rows = ArrayList<AdminPages.LinkRow>()
        for ((workspaceId, group) in links.groupBy { it.workspaceId }) {
            val workspaceName = accounts.workspaces.registered(workspaceId)?.name ?: workspaceId
            val details = workspaces.registry.withWorkspace(workspaceId) { open ->
                val tree = open.service.accessSnapshot.tree
                val pageIds = group.filter { it.target.kind == io.hiki.core.accounts.LinkTargetKinds.PAGE }.map { io.hiki.core.model.PageId(it.target.id) }
                val titles = if (withTitles) open.service.pageFacts(pageIds).mapValues { it.value.first } else emptyMap()
                group.associate { link ->
                    val level = when (link.target.kind) {
                        io.hiki.core.accounts.LinkTargetKinds.PAGE -> tree.entries(io.hiki.core.model.PageId(link.target.id))[io.hiki.core.access.Subject.Link(link.id)]
                        io.hiki.core.accounts.LinkTargetKinds.TYPE_PAGES -> tree.typeGrants(io.hiki.core.model.TypeId(link.target.id))[io.hiki.core.access.Subject.Link(link.id)]?.pages
                        else -> null
                    }
                    link.id to (level to titles[io.hiki.core.model.PageId(link.target.id)])
                }
            }.let { (it as? io.hiki.server.workspaces.WorkspaceUse.Done)?.value }.orEmpty()
            for (link in group) {
                val creator = names.getOrPut(link.createdBy.value) { accounts.user(link.createdBy)?.displayName ?: "?" }
                val (level, title) = details[link.id] ?: (null to null)
                rows += AdminPages.LinkRow(
                    id = link.id.value, workspaceId = workspaceId, workspaceName = workspaceName, targetId = link.target.id,
                    targetKind = link.target.kind, title = title, audience = link.audience,
                    level = when {
                        link.target.kind == io.hiki.core.accounts.LinkTargetKinds.TYPE_TEMPLATE -> "Template"
                        level != null && level >= io.hiki.core.access.AccessLevel.Edit -> "Can edit"
                        else -> "Can view"
                    },
                    hasPassword = link.hasPassword, expiresAt = link.expiresAt, creator = creator, lastUsedAt = link.lastUsedAt,
                    status = roster.statusOf(link, now),
                )
            }
        }
        return rows.sortedByDescending { it.id }
    }

    internal suspend fun activeLinkCounts(): Pair<Int, Int> = accounts.database.transaction {
        val all = count("SELECT COUNT(*) FROM links WHERE revoked_at IS NULL AND status = 'active'").toInt()
        val public = count("SELECT COUNT(*) FROM links WHERE revoked_at IS NULL AND status = 'active' AND audience = 'anyone'").toInt()
        all to public
    }

    // ---- Workspaces (metadata only) ----

    /** One row of `/admin/workspaces` and `/admin/storage`. [pages] and [lastActivity] are null until the workspace was read. */
    internal class WorkspaceRow(
        val workspace: RegisteredWorkspace,
        val ownerName: String,
        val members: Int,
        val guests: Int,
        val links: Int,
        val bytes: Long,
        val pages: Int?,
        val lastActivity: Instant?,
        /** What counts against the quota (A35): the database's used pages and the icon. */
        val usedBytes: Long = bytes,
        /** The quota in bytes (0: none). */
        val quotaBytes: Long = 0,
        /** The quota is the workspace's own, not the server default. */
        val ownQuota: Boolean = false,
    )

    /** [read]: a MonotonicClock reading (not a TimeMark: see MonotonicClock). */
    private class Statistics(val pages: Int, val lastActivity: Instant?, val read: Duration)

    private val statisticsMutex = Mutex()
    private val statistics = HashMap<String, Statistics>()

    internal suspend fun workspaceRows(): List<WorkspaceRow> {
        val registered = accounts.workspaces.allRegistered()
        val relations = accounts.database.transaction {
            query("SELECT workspace_id, relation, COUNT(*) FROM workspace_index GROUP BY workspace_id, relation") { row -> Triple(row.text(0), row.text(1), row.long(2).toInt()) }
        }
        val links = accounts.database.transaction {
            query("SELECT workspace_id, COUNT(*) FROM links WHERE revoked_at IS NULL AND status = 'active' GROUP BY workspace_id") { row -> row.text(0) to row.long(1).toInt() }
        }.toMap()
        val ownQuotas = accounts.workspaces.quotas()
        val defaultQuota = quotas.defaultQuota()
        return registered.map { workspace ->
            val owner = if (workspace.ownerKind == "user") accounts.user(UserId(workspace.ownerId)) else null
            val stats = statisticsOf(workspace)
            val ownQuota = ownQuotas[workspace.id]
            WorkspaceRow(
                workspace,
                ownerName = owner?.shownName ?: "Organization",
                members = relations.filter { it.first == workspace.id && it.second == "member" }.sumOf { it.third },
                guests = relations.filter { it.first == workspace.id && it.second == "guest" }.sumOf { it.third },
                links = links[workspace.id] ?: 0,
                bytes = fileBytes(workspace.id),
                pages = stats?.pages,
                lastActivity = stats?.lastActivity,
                usedBytes = quotas.usageOf(workspace.id),
                quotaBytes = ownQuota ?: defaultQuota,
                ownQuota = ownQuota != null,
            )
        }
    }

    /** Page count and last push of [workspace], read through the registry at most every 5 minutes (counts only). */
    private suspend fun statisticsOf(workspace: RegisteredWorkspace): Statistics? {
        statisticsMutex.withLock { statistics[workspace.id]?.takeIf { MonotonicClock.since(it.read) < 5.minutes }?.let { return it } }
        val read = registry.withWorkspace(workspace.id) { open ->
            // While it is open anyway: the quota's measure (used pages, not the file's size).
            quotas.usageOf(open.service)
            val health = open.service.health()
            val lastPush = health.devices.mapNotNull { it.lastPushAtMillis }.maxOrNull()
            Statistics(open.service.accessSnapshot.tree.pageIds().size, lastPush?.let(Instant::fromEpochMilliseconds), MonotonicClock.now())
        }
        val value = (read as? WorkspaceUse.Done)?.value ?: return null
        statisticsMutex.withLock { statistics[workspace.id] = value }
        return value
    }

    private val textStorageMutex = Mutex()
    private val textStorage = HashMap<String, Pair<io.hiki.server.TextStorageMetrics, Duration>>()

    /**
     * docs/rtc-r5.md §4.3 on Storage: per workspace (by name), its log split into text and other operations and its
     * largest text states, read at most every 5 minutes (a scan of each log). Workspaces that can't be opened are left out.
     */
    internal suspend fun textStorageRows(): List<Pair<String, io.hiki.server.TextStorageMetrics>> =
        accounts.workspaces.allRegistered().mapNotNull { workspace ->
            textStorageMutex.withLock { textStorage[workspace.id]?.takeIf { MonotonicClock.since(it.second) < 5.minutes }?.let { return@mapNotNull workspace.name to it.first } }
            val read = registry.withWorkspace(workspace.id) { open -> open.service.textStorage() }
            val metrics = (read as? WorkspaceUse.Done)?.value ?: return@mapNotNull null
            textStorageMutex.withLock { textStorage[workspace.id] = metrics to MonotonicClock.now() }
            workspace.name to metrics
        }

    /** The workspace file's size with its write-ahead log. */
    internal fun fileBytes(workspaceId: String): Long {
        val files = registry.files
        return listOf(files.fileName(workspaceId), files.fileName(workspaceId) + "-wal").sumOf { name -> SystemFileSystem.metadataOrNull(Path(files.directory, name))?.size ?: 0L }
    }

    internal fun accountsBytes(): Long =
        listOf("accounts.db", "accounts.db-wal").sumOf { SystemFileSystem.metadataOrNull(Path(dataDirectory, it))?.size ?: 0L }

    // ---- Reach (adminReachOf, counts by level; A30: no titles) ----

    /** One workspace someone reaches: their [role] or guest status, where it comes from, and pages by level. */
    internal class Reach(val workspace: RegisteredWorkspace, val role: String, val source: String, val full: Int, val edit: Int, val view: Int, val guest: Boolean) {
        val total: Int get() = full + edit + view
    }

    /** `adminReachOf(userId)`: every workspace [user] is listed for, with counts by level (the share dialog's resolver). */
    internal suspend fun reachOf(user: User): List<Reach> {
        val listed = accounts.workspaces.listedFor(user.id)
        return listed.mapNotNull { entry -> reachIn(entry.workspace, user.id, entry.relation == "guest") }
            .sortedWith(compareBy({ it.guest }, { it.workspace.name.lowercase() }))
    }

    /** Everyone [workspace] lists (`workspace_index`), with their reach. */
    internal suspend fun peopleIn(workspace: RegisteredWorkspace): List<Pair<User, Reach>> {
        val listed = accounts.database.transaction {
            query("SELECT user_id, relation FROM workspace_index WHERE workspace_id = ?", workspace.id) { UserId(it.text(0)) to it.text(1) }
        }
        return listed.mapNotNull { (userId, relation) ->
            val user = accounts.user(userId) ?: return@mapNotNull null
            reachIn(workspace, userId, relation == "guest")?.let { user to it }
        }.sortedWith(compareBy({ it.second.guest }, { it.first.displayName.lowercase() }))
    }

    /**
     * Where the agent [agentId] reaches pages in [workspaceIds] (the organization's shared workspaces): counts by level
     * per workspace, after its owner's cap (the agent's own feed visibility); never titles. Workspaces where it reaches
     * nothing are left out.
     */
    internal suspend fun agentReachOf(agentId: io.hiki.core.access.AgentId, ownerName: String, workspaceIds: Set<String>): List<Reach> {
        val principalKey = io.hiki.server.workspaces.AgentService.agentKeyOf(agentId)
        return accounts.agents.workspacesOf(agentId).filter { it in workspaceIds }.mapNotNull { workspaceId ->
            val workspace = accounts.workspaces.registered(workspaceId) ?: return@mapNotNull null
            val use = registry.withWorkspace(workspaceId) { open ->
                val levels = open.service.visibilityOf(principalKey).levels.filterKeys { it.kind == FeedScopeKind.Page }.values
                val full = levels.count { it == ScopeLevel.Full }
                val edit = levels.count { it == ScopeLevel.Edit }
                Reach(workspace, "Agent", "$ownerName’s agent", full, edit, levels.size - full - edit, guest = false)
            }
            (use as? WorkspaceUse.Done)?.value?.takeIf { it.total > 0 }
        }.sortedBy { it.workspace.name.lowercase() }
    }

    private suspend fun reachIn(workspace: RegisteredWorkspace, userId: UserId, guest: Boolean): Reach? {
        val use = registry.withWorkspace(workspace.id) { open ->
            val visibility = open.service.visibilityOf("u:${userId.value}")
            val levels = visibility.levels.filterKeys { it.kind == FeedScopeKind.Page }.values
            val full = levels.count { it == ScopeLevel.Full }
            val edit = levels.count { it == ScopeLevel.Edit }
            val view = levels.size - full - edit
            val owner = workspace.ownerKind == "user" && workspace.ownerId == userId.value
            val role = when {
                visibility.role != null -> visibility.role!!.wireName.replaceFirstChar { it.uppercase() }
                else -> "Guest"
            }
            val source = when {
                owner -> "Personal"
                visibility.role != null -> "Direct"
                else -> "page grants only"
            }
            Reach(workspace, role, source, full, edit, view, guest || visibility.role == null)
        }
        return (use as? WorkspaceUse.Done)?.value
    }

    /** Admins (for the switch row and the last-admin rule's message). */
    internal suspend fun activeAdminCount(): Int = accounts.admin.listUsers(UserFilter.Admins).count { it.user.status == UserStatus.Active && it.user.serverRole == ServerRole.Admin }
}

/**
 * The last 1,000 lines the server logged through this process's own log paths (workspace registry, backups and
 * restores, audit lines), for `/admin/logs`. Never content, never one-time token paths (A6): the sources write ids and
 * counts only.
 */
@OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
class ServerLog(private val clock: kotlin.time.Clock, private val forward: (String) -> Unit = {}) {
    class Line(val at: Instant, val level: Char, val text: String)

    private val lines = kotlin.concurrent.atomics.AtomicReference<List<Line>>(emptyList())

    fun info(text: String) = add('I', text)

    fun warn(text: String) = add('W', text)

    fun error(text: String) = add('E', text)

    private fun add(level: Char, text: String) {
        forward(text)
        record(level, text)
    }

    /** Keeps [text] for `/admin/logs` without forwarding it (the audit lines, printed by their own sink). */
    fun record(level: Char, text: String) {
        val line = Line(clock.now(), level, text.take(500))
        while (true) {
            val current = lines.load()
            if (lines.compareAndSet(current, (current + line).takeLast(MAX_LINES))) return
        }
    }

    fun snapshot(): List<Line> = lines.load()

    companion object {
        const val MAX_LINES: Int = 1_000
    }
}
