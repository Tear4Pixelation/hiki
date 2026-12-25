package io.hiki.server

import io.hiki.server.iterations.iterationRoutes
import io.hiki.server.favicons.FaviconService
import io.hiki.server.favicons.faviconRoutes
import io.hiki.server.files.fileRoutes
import io.hiki.core.model.DeviceId
import kotlinx.coroutines.flow.drop
import io.hiki.core.model.isValidUuid
import io.hiki.core.model.newUuidV7
import io.hiki.core.operations.CoreProtocol
import io.hiki.core.operations.HikiJson
import io.hiki.core.sync.ServerFeatures
import io.hiki.core.sync.PushRequest
import io.hiki.core.sync.SyncApi
import io.hiki.core.sync.SyncErrors
import io.hiki.server.accounts.Accounts
import io.hiki.server.accounts.Actor
import io.hiki.server.accounts.audit
import io.hiki.server.accounts.AccountsTuning
import io.hiki.server.accounts.ICON_UPLOAD_BODY_LIMIT
import io.hiki.server.accounts.ICON_UPLOAD_PATHS
import io.hiki.server.accounts.accountApiRoutes
import io.hiki.server.workspaces.agentApiRoutes
import io.hiki.server.workspaces.guestInviteRoutes
import io.hiki.server.mcp.mcpRoutes
import io.hiki.server.accounts.accountRoutes
import io.hiki.server.accounts.oauthRoutes
import io.hiki.server.accounts.adminAccountRoutes
import io.hiki.server.accounts.startHostedAccounts
import io.hiki.server.admin.AdminPanel
import io.hiki.server.admin.MaintenanceGate
import io.hiki.server.admin.ServerLog
import io.hiki.server.admin.adminRoutes
import io.hiki.server.admin.backups.Backups
import io.hiki.server.admin.backups.Maintenance
import io.hiki.server.admin.backups.PreUpdateBackupException
import io.hiki.server.admin.backups.backUpBeforeMigration
import io.hiki.server.workspaces.LegacyMigration
import io.hiki.server.workspaces.OpenWorkspace
import io.hiki.server.workspaces.StorageQuotas
import io.hiki.server.workspaces.StorageQuotasKey
import io.hiki.server.workspaces.WorkspaceFiles
import io.hiki.server.workspaces.WorkspaceLimits
import io.hiki.server.workspaces.WorkspaceRegistry
import io.hiki.server.workspaces.Workspaces
import io.hiki.server.links.LinkService
import io.hiki.server.links.linkGateRoutes
import io.hiki.server.publish.publicSiteRoutes
import io.hiki.server.publish.addressRoutes
import io.hiki.server.publish.publishRoutes
import io.hiki.server.workspaces.shareRoutes
import io.hiki.server.workspaces.moveRoutes
import io.hiki.server.workspaces.templateRoutes
import io.hiki.server.workspaces.workspaceAccessRoutes
import io.hiki.server.workspaces.migrateLegacyWorkspace
import io.hiki.server.workspaces.workspaceRoutes
import io.hiki.server.workspaces.Organizations
import io.hiki.server.workspaces.organizationRoutes
import io.hiki.server.workspaces.groupRoutes
import io.hiki.server.workspaces.inviteLinkRoutes
import io.hiki.server.workspaces.joinRoutes
import io.hiki.server.workspaces.consentRoutes
import io.hiki.server.accounts.preferenceRoutes
import io.hiki.server.notifications.inboxRoutes
import io.hiki.server.notifications.reminderRoutes
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.install
import io.ktor.server.application.log
import io.ktor.server.plugins.bodylimit.RequestBodyLimit
import io.ktor.server.request.contentType
import io.ktor.server.request.path
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.util.AttributeKey
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/** How often the log is compacted (docs/operations.md §7); also once at startup. */
private val COMPACTION_INTERVAL = 1.hours

/** `POST /api/v1/w/{id}/publish` (its own body limit). */
private val PUBLISH_PATH = Regex("/api/v1/w/[0-9a-f-]{36}/publish")

/**
 * The server's plugins and routes. Kept separate from [main] so tests can install it without a real engine.
 *
 * The mode follows [ServerConfig.publicOrigin] (accounts.md A36): **local** keeps the access token as its credential and
 * serves one workspace; **hosted** opens `accounts.db` (A12's startup, [startHostedAccounts]), routes sign-in, the
 * account pages and the identity API, and serves every registered workspace. [announce] receives the first-admin setup
 * link (printed, never logged).
 *
 * Both modes keep workspaces as `workspaces/<id>.db` behind one [WorkspaceRegistry] (A11, M8.4b); an M3–M8.4a data
 * directory's `hiki-server.db` is moved there first ([migrateLegacyWorkspace], A12 step 2, same id).
 */
fun Application.hikiModule(
    config: ServerConfig,
    announce: (String) -> Unit = ::println,
    tuning: AccountsTuning = AccountsTuning(),
    workspaceLimits: WorkspaceLimits = WorkspaceLimits(),
) {
    prepareDataDirectory(config.dataDirectory)
    val hosted = config.publicOrigin != null
    // Local mode's only credential (A36). Hosted mode never creates one; an existing one is retired after setup (A12).
    val accessToken = if (hosted) null else loadOrCreateAccessToken(config.dataDirectory)
    if (accessToken?.created == true) log.info("Created the access token in ${accessToken.path}")
    val webApp = config.webDirectory?.let { directory -> WebAppFiles(directory, config.publicOrigin) }
    // docs/update-flow.md §4.4: the app files for "Update Hiki", when the admin put them into downloads/.
    val downloads = AppDownloads(config.dataDirectory)
    if (webApp != null && !webApp.isAvailable) {
        log.warn("No web app in ${config.webDirectory} (build it with ./gradlew :app:wasmJsBrowserDistribution)")
    }
    val secret = loadOrCreateServerSecret(config.dataDirectory)
    val files = WorkspaceFiles(config.dataDirectory)
    // The server's own log lines, also kept for /admin/logs (the last 1,000; ids and counts only).
    val serverLog = ServerLog(tuning.clock) { line -> log.info(line) }
    // A12 step 2, in both modes and before anything opens a workspace: hiki-server.db → workspaces/<id>.db (same id).
    val migration = migrateLegacyWorkspace(files, serverLog::info)
    files.prepare()
    // deploy.md §8: before any database is migrated, a whole-server backup in the admin panel's format (kind
    // "Before update"). If it can't be written, nothing is migrated and the server doesn't start.
    val preUpdateBackup = try {
        backUpBeforeMigration(config.dataDirectory, files, tuning.clock, serverLog::info)
    } catch (failure: PreUpdateBackupException) {
        log.error(failure.message.orEmpty())
        throw failure
    }
    // Then every workspace file is migrated now, not when it is first opened: the next restart needs no backup.
    if (preUpdateBackup != null) {
        for (workspaceId in files.list()) {
            val driver = openSqlDriver(files.directory, files.fileName(workspaceId))
            try {
                prepareServerDatabase(driver, expectedWorkspaceId = workspaceId)
            } finally {
                driver.close()
            }
        }
    }
    val accounts = if (hosted) {
        runBlocking { startHostedAccounts(config, (migration as? LegacyMigration.Moved)?.workspaceId, announce, tuning) }
    } else {
        null
    }
    if (accounts != null && preUpdateBackup != null) {
        // A34: written once accounts.db is open (and migrated); the backup itself was written before.
        runBlocking {
            accounts.database.transaction {
                val backup = preUpdateBackup.backup
                audit(Actor.System, "backup.created", tuning.clock.now(), "backup", backup.id, detail = mapOf("kind" to backup.kind.wireName, "workspaces" to backup.workspaces.size.toString(), "bytes" to backup.totalBytes.toString()))
                for (removedId in preUpdateBackup.removedIds) audit(Actor.System, "backup.expired", tuning.clock.now(), "backup", removedId)
            }
        }
    }
    if (accounts != null) {
        attributes.put(AccountsKey, accounts)
        // A12 (21): until the first admin exists, the workspace an M7 server held waits for them (also after a restart).
        runBlocking { if (accounts.isSetupRequired()) accounts.migratedWorkspaceId = unclaimedWorkspace(files, accounts) }
    }
    val localWorkspaceId = if (hosted) null else localWorkspace(files)
    var reconcileOnOpen: suspend (OpenWorkspace) -> Unit = {}
    // RTC R3: every workspace's writer relays through the sockets (set below, once they exist).
    var liveRelaySockets: SyncSockets? = null
    val registry = WorkspaceRegistry(
        files, scope = this, secret = secret,
        catalog = if (accounts != null) Workspaces.hostedCatalog(accounts) else Workspaces.localCatalog(localWorkspaceId!!),
        log = serverLog::info, limits = workspaceLimits,
        onOpened = { opened ->
            opened.service.liveRelay = LiveRelayHook { service, candidates, otherScopes ->
                liveRelaySockets?.relay(service, candidates, otherScopes).orEmpty()
            }
            // docs/rtc-r5.md §3.2: soft epoch resets skip pages a socket has open.
            val workspaceOfService = opened.service.workspaceId
            opened.service.openPageIds = { liveRelaySockets?.openPageIds(workspaceOfService).orEmpty() }
            // docs/notifications-api.md §1: the comments side's candidates go to the inbox after each commit (hosted only).
            if (accounts != null) {
                opened.service.commentNotifications = io.hiki.server.comments.CommentNotifications(accounts.notifier, accounts.subscriptions, this, accounts.reminders)
                // docs/rtc.md §2.5: conflict copies name whoever's edit caused them.
                opened.service.conflictAuthorNames = hostedConflictAuthorNames(accounts)
            }
            reconcileOnOpen(opened)
        },
    )
    val workspaces = Workspaces(registry, accounts, localWorkspaceId)
    reconcileOnOpen = { opened -> workspaces.reconcile(opened) }
    attributes.put(WorkspacesKey, workspaces)
    // M8.6: organization administration (hosted mode), shared by the JSON API and the admin frame's organization scope.
    val organizations = accounts?.let { Organizations(workspaces, it) }
    // M8.7: groups and blocks (accounts.md §7a).
    val groups = if (accounts != null && organizations != null) io.hiki.server.workspaces.Groups(workspaces, accounts, organizations) else null
    // M8.7 GR-M5: invite links at both levels and `/join/{token}` (accounts.md §7a GR6).
    val inviteLinks = if (accounts != null && organizations != null && groups != null) io.hiki.server.workspaces.InviteLinks(workspaces, accounts, organizations, groups) else null
    // M9.2, M9.3: one Add, "May add agents", Who has access.
    val workspaceAccess = if (accounts != null && organizations != null && groups != null) io.hiki.server.workspaces.WorkspaceAccess(workspaces, accounts, organizations, groups) else null
    // M9.4: agents (accounts.md 17); a deleted agent's (or owner's) grants leave every workspace.
    val agentService = accounts?.let { io.hiki.server.workspaces.AgentService(it, workspaces) }
    if (accounts != null && agentService != null) {
        accounts.agents.onAgentsDeleted = agentService::removeGrants
        // M9.8: the OAuth consent's "access now" (whole-workspace grants under M9.4's rules), through the workspaces.
        accounts.oauth.consentWorkspaces = agentService::consentWorkspaces
        accounts.oauth.applyWorkspaceGrants = agentService::applyConsentGrants
    }
    // M9.7: the admin pages' agents overview and "Revoke all agent keys" reach the service through the application.
    if (agentService != null) attributes.put(AgentServiceKey, agentService)
    // guest-accounts.md: guest invites' page share, "may have agents" (Q7), and a deleted account's grants (★Q8).
    val guestInvites = accounts?.let { io.hiki.server.workspaces.GuestInvites(it, workspaces) }
    if (accounts != null && guestInvites != null) {
        accounts.guests.mayHaveAgents = guestInvites::guestMayHaveAgents
        accounts.enrolment.onGuestShareAccepted = guestInvites::applyShare
        accounts.admin.onAccountDeleted = { userId, workspaceIds ->
            for (workspaceId in workspaceIds) {
                workspaces.registry.withWorkspace(workspaceId) { open ->
                    open.service.applyAccessCommand(SyncService.SYSTEM_PRINCIPAL, io.hiki.core.access.AccessCommand.RemoveUserAccess(userId), preAuthorized = true)
                    workspaces.reconcile(open)
                }
            }
        }
    }
    if (organizations != null) {
        attributes.put(OrganizationsKey, organizations)
        // M8.6 applies an accepted invite's organization and workspace part (M8.4a stored it).
        accounts?.enrolment?.onInviteAccepted = { user, payload, invitedBy -> organizations.applyInvite(user, payload, invitedBy) }
    }
    // Local mode: the one workspace stays open; the desktop's in-process server and its debug actions use its service.
    val localService = localWorkspaceId?.let { id ->
        runBlocking { registry.pin(id) }?.service ?: error("The local workspace $id could not be opened")
    }
    if (localService != null) attributes.put(SyncServiceKey, localService)
    // A35 / deploy.md D2: the DoS limits, hosted mode only (local mode's one owner is never limited).
    if (hosted) attributes.put(DosLimitsKey, DosLimits(config.limits, tuning.clock))
    // A35: the storage quota per workspace (1 GB by default; the admin panel sets the default and per workspace).
    val storageQuotas = accounts?.let { StorageQuotas(it, files, config.limits.workspaceQuotaBytes, configuredLimitsOn = config.limits.storageLimitsOn) }
    if (storageQuotas != null) attributes.put(StorageQuotasKey, storageQuotas)
    monitor.subscribe(ApplicationStopped) {
        registry.close()
        accounts?.close()
    }
    val security = ServerSecurity(accessToken?.token, config, accounts = accounts)
    // docs/publish.md: published sites (hosted mode), their files on disk and the publish API.
    val publishBlobs = accounts?.let { io.hiki.server.publish.PublishedBlobs(config.dataDirectory) }
    val publishService = if (accounts != null && publishBlobs != null) {
        io.hiki.server.publish.PublishService(accounts, publishBlobs, storageQuotas, tuning.clock)
    } else {
        null
    }
    // docs/publish.md §11: custom addresses (the admin adds, org Owners and Admins grant), served by Host.
    val publishAddresses = accounts?.let {
        val ownHost = io.ktor.http.Url(it.config.publicOrigin).host.lowercase()
        val ownAddresses = environmentVariable("HIKI_PUBLIC_ADDRESSES")?.split(',')?.map(String::trim)?.filter(String::isNotEmpty)?.toSet().orEmpty()
        val dns = tuning.addressResolver?.let { resolver -> io.hiki.server.publish.AddressDns(ownHost, ownAddresses, resolver) }
            ?: io.hiki.server.publish.AddressDns(ownHost, ownAddresses)
        io.hiki.server.publish.AddressService(it, dns, tuning.clock, tuning.addressHttps)
    }
    val publicSites = if (accounts != null && publishBlobs != null) {
        io.hiki.server.publish.PublicSites(accounts, publishBlobs, { call -> security.clientAddress(call).limitKey }, tuning.clock) { workspaceId, versionId ->
            registry.withWorkspace(workspaceId) { open -> publishService?.restoreMissing(open, versionId) }
        }
    } else {
        null
    }
    installMemoryReleaser(release = ::releaseUnusedMemory)
    // Moves across workspaces (docs/move-across-workspaces.md, hosted mode): the saga, its routes and its recovery.
    val moves = accounts?.let { io.hiki.server.workspaces.MoveCoordinator(it, workspaces, storageQuotas, tuning.clock, serverLog::info) }
    if (moves != null) attributes.put(MoveCoordinatorKey, moves)
    launch {
        // A11: the startup check that repairs workspace_index from the files (a crash between file and cache).
        workspaces.reconcileAll()
        // A move a crash interrupted rolls back (before its import finished) or forward (after).
        moves?.recover()
        // §7a GR6: uses a crash left `reserved` get their workspace parts (each part is idempotent).
        inviteLinks?.reapplyReserved()
        while (isActive) {
            for (workspaceId in registry.openWorkspaceIds()) {
                registry.withWorkspace(workspaceId) { open ->
                    open.service.compact()
                    // docs/rtc-r5.md §4.3: one line per compaction run with the text storage counts.
                    serverLog.info(open.service.textStorage().logLine(workspaceId))
                }
            }
            accounts?.maintenance()
            // guest-accounts.md ★Q6: guest accounts past their remove-after date are disabled (idempotent, hourly).
            accounts?.guests?.expireDue()
            // Q2 (2026-11-30): guest accounts with no access left for 30 days are disabled and due for removal.
            accounts?.guests?.expireWithoutAccess()
            delay(COMPACTION_INTERVAL)
        }
    }
    // M8.5: share links (A24, A25): every change of a link's conditions reaches its workspace at once; expiry too.
    val linkService = accounts?.let { LinkService(it, workspaces) }
    if (linkService != null) {
        attributes.put(LinkServiceKey, linkService)
        runBlocking {
            accounts.links.discardPending()
            accounts.links.reload()
        }
        linkService.watch(this)
        // docs/scheduler.md §4.3: a link's creator acts on its check finding only while the links API would let them
        // manage it (listed in its workspace, and Full on its page or Admin for a type's link).
        accounts.checks.mayManageLink = { userId, link ->
            val principalKey = LocalPrincipals.userKey(userId.value)
            when (val opening = workspaces.open(principalKey, link.workspaceId)) {
                is io.hiki.server.workspaces.WorkspaceOpening.Opened ->
                    opening.lease.use { lease -> linkService.mayManage(lease.workspace, principalKey, link.target) == null }
                else -> false
            }
        }
    }
    // A28: presence in memory, flushed once per second; names from accounts.db (link guests: "Visitor" or theirs).
    val presence = PresenceRegistry(presenceNames(accounts))
    presence.start(this)
    attributes.put(PresenceRegistryKey, presence)
    // RTC R3: the live relay's kill switch (HIKI_RTC_LIVE=off, or the admin's "Live editing" in /admin → Access rules).
    val liveSwitch = LiveSwitch(
        forcedOff = LiveSwitch.forcedOffByEnvironment(),
        initialSetting = accounts?.let { runBlocking { it.database.transaction { setting(LiveSwitch.SETTING) } }?.toBooleanStrictOrNull() } ?: true,
    )
    attributes.put(LiveSwitchKey, liveSwitch)
    val sockets = SyncSockets(workspaces, security, localMode = !hosted, presence = presence, liveSwitch = liveSwitch, pushAdmission = pushAdmissionOf(this), webBuild = { webApp?.buildVersion() })
    liveRelaySockets = sockets
    launch { liveSwitch.enabled.drop(1).collect { on -> sockets.liveSwitched(on) } }
    if (moves != null) sockets.movedTarget = { principalKey, workspaceId, pageId -> moves.movedTargetForPrincipal(principalKey, workspaceId, pageId) }
    // G39: a revoked session's sockets close at once (SessionService.revocations is the seam M8.4a left for this).
    if (accounts != null) launch { accounts.sessions.revocations.collect { sessionId -> sockets.revokeSession(sessionId) } }
    attributes.put(SyncSocketsKey, sockets)
    workspaces.onMetadataChanged = { workspaceId -> launch { sockets.workspaceChanged(workspaceId) } }
    workspaces.onFilesChanged = { open, facts -> launch { sockets.filesChanged(open.id, facts) } }
    // M8.7 GR-M6: the user's other devices hear of a hide or show (`me.hiddenChanged`).
    workspaces.onHiddenChanged = { principalKey, version, hiddenWorkspace -> sockets.hiddenChanged(principalKey, version, hiddenWorkspace) }
    // The Inbox (notifications-api.md): access and titles from the workspace files, `me.inboxChanged` on every change,
    // and a purged page's items leave every inbox.
    if (accounts != null) {
        accounts.inboxHooks.pages = io.hiki.server.workspaces.WorkspaceInboxPages(workspaces)
        accounts.inboxHooks.changed = { userId, version -> sockets.inboxChanged(LocalPrincipals.userKey(userId.value), version) }
        registry.onPagesPurged = { workspaceId, pageIds ->
            accounts.notifier.pagesPurged(workspaceId, pageIds)
            // docs/scheduler.md §2.7: a purged page's reminders are cancelled.
            accounts.reminders.pagesPurged(workspaceId, pageIds)
            // docs/publish.md §9 (3): a purged page leaves the published versions too (they are generated again without it).
            registry.openOrNull(workspaceId)?.let { open -> publishService?.purgePages(open, pageIds.toSet()) }
        }
    }
    // docs/scheduler.md §3: the one job runner over `scheduled_jobs` (hosted mode, where the Inbox is).
    val jobRunner = accounts?.let { io.hiki.server.scheduler.JobRunner(it.jobs, tuning.clock, serverLog::info) }
    if (jobRunner != null && accounts != null) {
        attributes.put(JobRunnerKey, jobRunner)
        jobRunner.register(io.hiki.server.scheduler.Reminders.KIND, accounts.reminders.handler, io.hiki.server.scheduler.Reminders.LISTED)
        // docs/scheduler.md §4: the daily checks, system jobs at 04:00 server time; C6's digest weekly (off by default).
        val quietComments = io.hiki.server.checks.QuietComments(accounts, registry)
        accounts.checks.addCheck(
            io.hiki.core.checks.CheckNames.QUIET_COMMENTS, "Quiet comment threads", "forum", io.hiki.server.scheduler.Cadence.Every(7.days),
        ) { now -> quietComments.candidates(now) }
        // docs/files.md §5: files on no page for a week, told to their uploader only.
        val unusedFiles = io.hiki.server.checks.UnusedFiles(accounts, workspaces, tuning.clock)
        accounts.inboxHooks.files = unusedFiles
        accounts.checks.addPersonalCheck(io.hiki.core.checks.CheckNames.FILES_UNUSED, "Files on no page", "description", unusedFiles::candidates) { finding, action, actor ->
            unusedFiles.act(finding, action, actor.userId)
        }
        workspaces.onFileSettled = { workspaceId, fileId ->
            accounts.checks.settle(io.hiki.core.checks.CheckNames.FILES_UNUSED, io.hiki.core.checks.CheckNames.fileSubject(workspaceId, fileId.value))
        }
        accounts.checks.register(jobRunner)
        // docs/iterations.md §14: automatic iterations expire after 90 days unless kept.
        jobRunner.register(
            io.hiki.server.iterations.IterationRetention.systemJob(
                workspaceIds = { accounts.workspaces.allRegistered().map { it.id } },
                inWorkspace = { workspaceId, block ->
                    (registry.withWorkspace(workspaceId) { open -> block(open.service) } as? io.hiki.server.workspaces.WorkspaceUse.Done)?.value
                },
                log = serverLog::info,
            ),
        )
        // docs/publish.md §11.3: the daily DNS re-check of custom addresses (a Ready one that stops pointing here warns).
        if (publishAddresses != null) {
            jobRunner.register(
                io.hiki.server.scheduler.SystemJob(
                    id = "system:publish-address-check", kind = "publishAddressCheck", label = "Check custom addresses",
                    cadence = io.hiki.server.scheduler.Cadence.DailyAt(4, 45), iconName = "dns",
                ) { _, _ ->
                    val warnings = publishAddresses.checkAll()
                    if (warnings > 0) serverLog.info("publish: $warnings custom addresses no longer point here")
                    val noHttps = publishAddresses.addresses().count { address -> address.httpsProblem }
                    if (noHttps > 0) serverLog.info("publish: HTTPS doesn't work for $noHttps custom addresses (see /admin/addresses)")
                    io.hiki.server.scheduler.JobOutcome.Done()
                },
            )
        }
        if (tuning.jobRunner) jobRunner.start(this) else launch { jobRunner.prepare() }
    }
    // M8.8: the server admin panel and built-in backups (A31, A33), hosted mode only.
    val maintenance = Maintenance()
    val adminPanel = accounts?.let {
        // A34: audit events also go to stdout, and into /admin/logs.
        accounts.database.auditSink = { line -> println(line); serverLog.record('I', line) }
        val uploadLimit = environmentVariable("HIKI_BACKUP_UPLOAD_LIMIT_MB")?.toLongOrNull()?.takeIf { it > 0 }?.times(1_000_000) ?: Backups.DEFAULT_UPLOAD_LIMIT
        val backups = Backups(config.dataDirectory, registry, workspaces, accounts, sockets, maintenance, tuning.clock, serverLog::info, uploadLimit, storageQuotas)
        if (tuning.backupSchedule) backups.startScheduler(this)
        AdminPanel(
            accounts, security, workspaces, sockets, backups, serverLog, config.dataDirectory, this,
            organizations = organizations!!, groups = groups!!, inviteLinks = inviteLinks!!, quotas = storageQuotas!!,
            directory = io.hiki.server.admin.AccountsAdminDirectory(accounts, organizations, agentService!!),
            jobRunner = jobRunner,
            addresses = publishAddresses,
        )
    }
    if (adminPanel != null) attributes.put(AdminPanelKey, adminPanel)

    // M9.5: the MCP tools of agents (accounts.md "MCP"); one audit event per tool call, in accounts.db.
    val mcpTools = if (accounts != null && agentService != null) {
        io.hiki.server.mcp.McpTools(
            accounts, workspaces, agentService,
            dosLimits = attributes.getOrNull(DosLimitsKey),
            quotas = storageQuotas,
            handles = io.hiki.server.mcp.McpHandles(accounts.keys.mcpHandles, tuning.clock),
            clock = tuning.clock,
            audit = { actor, _, workspaceId, pageId, detail ->
                accounts.agents.audit(actor, "mcp.toolCall", if (pageId != null) "page" else "agent", pageId ?: actor.agentId.value, workspaceId, null, detail)
            },
        )
    } else {
        null
    }

    // First, so its headers and its failure handling cover every other plugin's answers too (deploy.md S3, S6).
    install(ResponseHardening) { publicOrigin = config.publicOrigin }
    // docs/publish.md §11.7: custom addresses answer with their sites only, before the Host rule (and Caddy's TLS ask).
    if (publishAddresses != null && publicSites != null) {
        install(io.hiki.server.publish.CustomHostSites) {
            addresses = publishAddresses
            sites = publicSites
            trustedProxies = config.trustedProxies
        }
    }
    install(HostOriginGuard) { this.security = security }
    // M9.8: CORS on the OAuth discovery, token, registration and revocation endpoints only (browser-based MCP clients).
    if (accounts != null) install(io.hiki.server.accounts.OAuthCors.Plugin)
    install(MaintenanceGate) { this.maintenance = maintenance }
    // M9.7: the admin area's redirects (setup step 2 for the admin account, the transition card for today's admins).
    if (accounts != null) install(io.hiki.server.accounts.AdminAreaGate) { this.security = security }
    // WebSocket frames are limited by maxFrameSize; a body limit on the upgrade request would cut the socket.
    install(RequestBodyLimit) {
        bodyLimit { call ->
            when {
                // Only the socket's own handshake (a GET, no body); any other request with an `Upgrade` header keeps the limit (S2).
                isWebSocketUpgrade(call) && call.request.path() == SyncApi.SYNC_SOCKET_PATH -> Long.MAX_VALUE
                // Server image uploads (ui-login.md "Server image"): a too-large file must reach the form for its message.
                accounts != null && call.request.path() in ICON_UPLOAD_PATHS -> ICON_UPLOAD_BODY_LIMIT
                // A publish request carries the pages of the site (docs/publish.md §2.1).
                publishService != null && call.request.local.method == io.ktor.http.HttpMethod.Post &&
                    PUBLISH_PATH.matches(call.request.path()) -> io.hiki.server.publish.PublishService.MAX_BODY_BYTES
                // A backup upload (A33) is streamed to disk; its own limit (HIKI_BACKUP_UPLOAD_LIMIT_MB) plus the form's fields.
                adminPanel != null && call.request.path() == BACKUP_UPLOAD_PATH -> adminPanel.backups.uploadLimit + 1_000_000
                // Workspace icon uploads: the route itself refuses more than 1 MB with "That file is 2.4 MB" (imageTooLarge).
                call.request.local.uri.substringBefore('?').endsWith("/icon") -> 4 * SyncApi.MAX_BODY_BYTES
                // File uploads (docs/files.md §2): the route refuses more than 20 MB with `fileTooLarge` itself.
                call.request.local.method == io.ktor.http.HttpMethod.Put &&
                    io.hiki.core.files.FileApi.ROUTE_SUFFIX.containsMatchIn(call.request.local.uri.substringBefore('?')) -> 2 * io.hiki.core.files.FileRules.MAX_UPLOAD_BYTES
                else -> SyncApi.MAX_BODY_BYTES
            }
        }
    }
    install(WebSockets) {
        pingPeriodMillis = 30.seconds.inWholeMilliseconds
        timeoutMillis = 60.seconds.inWholeMilliseconds
        maxFrameSize = 64 * 1024
    }

    routing {
        get(SyncApi.HEALTH_PATH) {
            call.respondText(healthBody(security, webApp, downloads), ContentType.Application.Json)
        }
        if (accounts != null) {
            accountRoutes(accounts, security, webApp)
            // M9.8: the OAuth authorization server of the MCP endpoint (discovery, authorize, token, register, revoke).
            oauthRoutes(accounts, security)
            // M9.7: the admin account's sign-in, transition, setup step 2 and 2FA (under /admin, its cookie's path).
            adminAccountRoutes(accounts, security)
            accountApiRoutes(accounts, security)
            // M8.5: the link gate, link sessions and kept links (A25), before the web app's catch-all.
            linkGateRoutes(accounts, security, webApp, workspaces)
            // docs/publish.md: the published sites under /p/ and robots.txt, anonymous, before the web app's catch-all.
            if (publicSites != null) publicSiteRoutes(publicSites)
            // M8.7 GR-M5: the join page of invite links (served HTML, before the web app's catch-all).
            if (inviteLinks != null) joinRoutes(inviteLinks, accounts, security)
            if (adminPanel != null) adminRoutes(adminPanel)
        } else {
            loginRoutes(security, webApp)
        }
        authenticated(security) {
            // After RequireAuthentication (installed first by `authenticated`): 120 access commands a minute per user.
            install(AccessCommandLimit)
            removedSyncRoutes()
            workspaceRoutes(workspaces, accounts, localMode = !hosted, organizations = organizations)
            // Images in pages (docs/images.md): upload, read, pending declarations and variants of a workspace's files.
            fileRoutes(workspaces, localMode = !hosted, clock = tuning.clock)
            // docs/iterations.md §15: the iteration list, snapshots and diffs (reads; writes are operations).
            iterationRoutes(workspaces, localMode = !hosted, clock = tuning.clock)
            // A26: template links are imported into one of the holder's workspaces (and from the type share dialog).
            val templateImports = accounts?.let { io.hiki.server.workspaces.TemplateImports(it, workspaces, storageQuotas, tuning.clock) }
            if (templateImports != null) templateRoutes(templateImports, workspaces)
            if (moves != null) moveRoutes(moves, workspaces)
            if (accounts != null && organizations != null) organizationRoutes(organizations, workspaces, accounts, agentService, templateImports)
            if (accounts != null && groups != null) groupRoutes(groups, workspaces, accounts)
            if (accounts != null && groups != null && workspaceAccess != null) workspaceAccessRoutes(workspaceAccess, groups, workspaces, accounts)
            if (inviteLinks != null) inviteLinkRoutes(inviteLinks, workspaces)
            // M8.7 GR-M6: hide, show and seen (the user's own consent state).
            if (accounts != null) consentRoutes(io.hiki.server.workspaces.Consent(workspaces, accounts))
            // Account preferences (ui-settings.md §8.2): the user's own font theme, the same on every device.
            if (accounts != null) preferenceRoutes(accounts)
            // The Inbox (notifications-api.md §8): the user's notifications, read state, follows and mutes.
            if (accounts != null) inboxRoutes(accounts)
            if (accounts != null) reminderRoutes(accounts)
            if (accounts != null) io.hiki.server.notifications.checkRoutes(this, accounts)
            // docs/links.md §3: web-link favicons fetched and cached by the server, so viewers' devices never contact the sites.
            if (accounts != null) faviconRoutes(FaviconService(config.dataDirectory, tuning.faviconTransport.takeIf { config.favicons }, tuning.clock))
            // M8.5: the share dialog, View as and share links (hosted mode).
            if (accounts != null && linkService != null) shareRoutes(workspaces, accounts, linkService)
            // docs/publish.md: the Publish tab's API (state, publish, versions, rollback, unpublish).
            if (publishService != null) publishRoutes(publishService, workspaces)
            // docs/publish.md §11.4: the organization's grants of custom addresses (Owners and Admins).
            if (publishAddresses != null && organizations != null) addressRoutes(publishAddresses, organizations)
            // M9.4: the account's agents and keys, workspace-level agent grants, the agent's own access.
            if (agentService != null) agentApiRoutes(agentService, workspaces)
            // guest-accounts.md §10.1: guest invites from the app (organization Owners and Admins).
            if (accounts != null && guestInvites != null) guestInviteRoutes(guestInvites, accounts)
            if (localService != null) {
                // Proposal (51): the single-workspace paths remain on a local-mode server, mapped to its one workspace.
                singleWorkspaceSyncRoutes(localService)
                // TEMPORARY (until M8.5–M8.6's JSON API): access commands for tests and the UI's stubs.
                debugAccessRoutes(localService)
            } else {
                // Hosted: the single-workspace paths don't exist (proposal (51)); the workspace is always in the path.
                post(SyncApi.OPERATIONS_PATH) { call.respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND) }
                get(SyncApi.FEED_PATH) { call.respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND) }
            }
        }
        // M9.5: the MCP endpoint; it authenticates agent keys itself (the only credential it takes), outside `authenticated`.
        if (mcpTools != null) mcpRoutes(security, mcpTools)
        // Hosted mode refuses the debug access API outright (before authentication): it acts as any principal.
        if (accounts != null) refusedDebugAccessRoutes()
        syncSocket(sockets)
        appDownloadRoutes(downloads)
        config.webDirectory?.let { directory -> if (webApp != null) spellingRoutes(SpellingFiles(directory), webApp) }
        if (webApp != null) webAppFileRoutes(webApp)
    }
}

/**
 * Hosted mode before setup: the workspace file no registry row names yet (the one an M7 server held, moved by
 * [migrateLegacyWorkspace] on this or an earlier start), which the first admin's setup claims (A12 (21)); null on a
 * fresh server.
 */
private suspend fun unclaimedWorkspace(files: WorkspaceFiles, accounts: Accounts): String? =
    files.list().firstOrNull { accounts.workspaces.registered(it) == null }

/**
 * Local mode's one workspace (A36): the only file in `workspaces/`, or a new one. Several files mean the directory was
 * used by a hosted server: refused rather than guessing which one to serve.
 */
private fun localWorkspace(files: WorkspaceFiles): String {
    val existing = files.list()
    check(existing.size <= 1) {
        "Local mode serves one workspace, but ${files.directory} holds ${existing.size}; set HIKI_PUBLIC_ORIGIN to run it hosted"
    }
    return existing.singleOrNull() ?: newUuidV7().also { workspaceId ->
        val driver = openSqlDriver(files.directory, files.fileName(workspaceId))
        try {
            prepareServerDatabase(driver, expectedWorkspaceId = workspaceId)
        } finally {
            driver.close()
        }
    }
}

/** RTC R3: the server's [LiveSwitch] (the admin panel's "Live editing" switch, tests). */
val LiveSwitchKey: AttributeKey<LiveSwitch> = AttributeKey("HikiLiveSwitch")

/** Local mode's one [SyncService] (for the in-process entry point and tests); not set in hosted mode. */
val SyncServiceKey: AttributeKey<SyncService> = AttributeKey("HikiSyncService")

/** The server's [Workspaces] (routes, socket, tests). */
val WorkspacesKey: AttributeKey<Workspaces> = AttributeKey("HikiWorkspaces")

/** The server's [SyncSockets] (tests). */
internal val SyncSocketsKey: AttributeKey<SyncSockets> = AttributeKey("HikiSyncSockets")

/** The server's [PresenceRegistry] (A28; tests flush it). */
internal val PresenceRegistryKey: AttributeKey<PresenceRegistry> = AttributeKey("HikiPresence")

/**
 * Presence names (A28): a user's display name from `accounts.db`; an anonymous link holder's "Visitor" or
 * "Lukas (visitor)" (G-SH4, the name kept in their session). Local mode (no accounts): the principal's id.
 */
internal fun presenceNames(accounts: io.hiki.server.accounts.Accounts?): PresenceNames = PresenceNames { peer ->
    val principalKey = peer.principalKey
    when {
        principalKey.startsWith(LocalPrincipals.LINK_PREFIX) -> {
            val sessionId = peer.connectionKey.takeIf { it.startsWith("session:") }?.removePrefix("session:")
            val typed = if (accounts != null && sessionId != null) accounts.links.sessionDisplayName(sessionId) else null
            PresenceName(io.hiki.core.sync.linkGuestName(typed), guest = true)
        }
        else -> {
            val userId = io.hiki.server.workspaces.Workspaces.userIdOf(principalKey)
            val name = if (accounts != null && userId != null) accounts.user(userId)?.displayName else null
            PresenceName(name ?: principalKey.removePrefix(LocalPrincipals.USER_PREFIX), guest = false)
        }
    }
}

/** Hosted mode's [LinkService] (share links, M8.5; routes and tests). */
val LinkServiceKey: AttributeKey<LinkService> = AttributeKey("HikiLinkService")

/** The moves across workspaces (hosted mode): the push route turns a moved page's `notFound` into `moved` (§2.6). */
val MoveCoordinatorKey: AttributeKey<io.hiki.server.workspaces.MoveCoordinator> = AttributeKey("HikiMoveCoordinator")

/** Hosted mode's [Organizations] (tests). */
val OrganizationsKey: AttributeKey<Organizations> = AttributeKey("HikiOrganizations")

/** Hosted mode's agents service (M9.4; M9.7's agents overview and key revocation for the admin pages). */
val AgentServiceKey: AttributeKey<io.hiki.server.workspaces.AgentService> = AttributeKey("HikiAgentService")

/** Hosted mode's [Accounts] (tests, and the admin panel). */
val AccountsKey: AttributeKey<Accounts> = AttributeKey("HikiAccounts")

/** Hosted mode's [AdminPanel] (`/admin`, backups; tests). */
val AdminPanelKey: AttributeKey<AdminPanel> = AttributeKey("HikiAdminPanel")

/** docs/scheduler.md §3.2: the job runner (hosted mode). */
val JobRunnerKey: AttributeKey<io.hiki.server.scheduler.JobRunner> = AttributeKey("HikiJobRunner")

/** The backup upload form's path (its body limit is the backup upload limit). */
const val BACKUP_UPLOAD_PATH: String = "/admin/backups/upload"

/**
 * `GET /api/v1/health` (A36, ui-login.md §4 "Add server"): no credential needed, no workspace data.
 * `{"status":"ok","platform":"jvm","mode":"hosted","version":"0.8.0-dev","opsVersion":14,"minOpsVersion":14,
 * "formatVersion":1,"setupRequired":false,"name":"Hiki at home"}`. The app tells "server too old" (`opsVersion` below
 * its own) from "app too old" (its own below `minOpsVersion`) before signing in; `name` is hosted mode's server name.
 * docs/update-flow.md §4.1: `releaseDate` (for "x days out of date"), `webBuild` (the served web build's version, for
 * open tabs to notice a deploy) and `downloads` (the app files in the data directory's `downloads/`, kind → path).
 * `features`: [ServerFeatures.ALL], capabilities an app checks before enabling a feature (`"embeds"`, docs/embeds.md §7).
 */
private suspend fun healthBody(security: ServerSecurity, webApp: WebAppFiles?, downloads: AppDownloads): String {
    val accounts = security.accounts
    val fields = linkedMapOf<String, JsonElement>(
        "status" to JsonPrimitive("ok"),
        "platform" to JsonPrimitive(platformName),
        "mode" to JsonPrimitive(security.mode.wireName),
        "version" to JsonPrimitive(SERVER_VERSION),
        "releaseDate" to JsonPrimitive(SERVER_RELEASE_DATE),
        "opsVersion" to JsonPrimitive(CoreProtocol.OPS_VERSION),
        "minOpsVersion" to JsonPrimitive(ROW_FEED_OPS_VERSION),
        "formatVersion" to JsonPrimitive(CoreProtocol.FORMAT_VERSION),
        "setupRequired" to JsonPrimitive(accounts?.isSetupRequired() ?: false),
    )
    if (accounts != null) fields["name"] = JsonPrimitive(accounts.admin.serverName())
    // The server image (ui-login.md "Server image"): the apps fetch it once and cache it by hash; null when unset.
    val icon = accounts?.serverIcon?.current()
    fields["icon"] = if (icon == null) JsonNull else JsonObject(mapOf("url" to JsonPrimitive(icon.url), "hash" to JsonPrimitive(icon.hash)))
    webApp?.buildVersion()?.let { fields["webBuild"] = JsonPrimitive(it) }
    fields["downloads"] = JsonObject(downloads.available().mapValues { (_, path) -> JsonPrimitive(path) })
    // Capabilities the apps enable only against a server that has them (docs/embeds.md §7: `["embeds"]`).
    fields["features"] = JsonArray(ServerFeatures.ALL.map { feature -> JsonPrimitive(feature) })
    return JsonObject(fields).toString()
}

/**
 * The release version, reported by `/health`: YY.MM.batch.patch (docs/deploy.md, "Version scheme"). The single source:
 * the build reads it from here for the release archive, the desktop package and the Android version.
 */
const val SERVER_VERSION: String = "26.12.15.0"

/**
 * The day [SERVER_VERSION] was released, `yyyy-mm-dd`; bumped with it (docs/deploy.md "Version scheme"). Reported by
 * `/health` and the 426 body, and built into every app (`io.hiki.core.HikiRelease`), for "x days out of date"
 * (docs/update-flow.md §4.1).
 */
const val SERVER_RELEASE_DATE: String = "2026-12-25"

/** File name of the M3–M8.4a server database inside the data directory; moved to `workspaces/<id>.db` (A12, M8.4b). */
const val SERVER_DATABASE_FILE = "hiki-server.db"

/**
 * Checks the client's `Hiki-Ops-Version` (§1.4, A18) and answers when it can't go on: a newer client is told the
 * server is too old (409), a client older than [ROW_FEED_OPS_VERSION] that it must be updated (426: it pulls
 * operations, which no longer exist). False when the request may go on (also without the header: tools and tests).
 */
private suspend fun ApplicationCall.refuseOpsVersion(): Boolean {
    val header = request.headers[CoreProtocol.OPS_VERSION_HEADER] ?: return false
    val version = header.toIntOrNull()
    when {
        version == null -> respondError(HttpStatusCode.BadRequest, "invalidOpsVersion")
        // A newer client may send kinds or fields this server cannot decode: tell it instead of rejecting them.
        version > CoreProtocol.OPS_VERSION -> respondError(HttpStatusCode.Conflict, SyncErrors.SERVER_TOO_OLD)
        version < ROW_FEED_OPS_VERSION -> {
            // Which old apps still turn up (docs/update-flow.md §4.1): only digits and dots of the header reach the log.
            val appVersion = request.headers[SyncApi.APP_VERSION_HEADER]?.takeIf { APP_VERSION_SHAPE.matches(it) } ?: "unknown"
            application.log.info("Told an app at ops version $version (Hiki $appVersion) to update")
            answerUpgradeRequired()
        }
        else -> return false
    }
    return true
}

/** 426 with the server's release ([DeviceGate.upgradeRequiredBody]): constants only. */
internal suspend fun ApplicationCall.answerUpgradeRequired() {
    respondOutgoing(DeviceGate.upgradeRequiredBody(ROW_FEED_OPS_VERSION), HttpStatusCode.UpgradeRequired)
}

/** A `Hiki-App-Version` worth logging: a release number, nothing else. */
private val APP_VERSION_SHAPE = Regex("""^[0-9]{1,4}(\.[0-9]{1,4}){1,3}$""")

/**
 * The oldest client `OPS_VERSION` this server syncs with. 14: the row feed (A18), older clients pull operations that
 * no longer exist. 17 (2026-11-24, user decision): select choice styles (properties.md §1.11); an older client would
 * drop choice colours, icons and board column orders from its own copy. 18 (2026-11-24, database views): the server
 * converts every board to board options at once (ui-databases.md "Migration (production)"); an older client can't
 * read a converted board (strict JSON) and is told to update instead. 20 (2026-11-25, group sorts): a `.sort(…)` right
 * after `.group(…)` sorts the groups and the server rewrites row sorts written there to before the group
 * ([ServerGroupSortRewrites]); an older client would misread a group sort as a row sort (and write row sorts after the
 * group again), so it is told to update. 21 (2026-11-27, RTC R2): [CoreProtocol.FEED_COMPATIBLE_SINCE] is 21 (feed rows
 * carry `Block.textState`); an OPS-20 client can't read that feed (it stopped with "Can't reach the server: feed of
 * operations version 21" and backed off) and gets the normal 426 "update Hiki" answer, and `/health`'s `minOpsVersion`,
 * instead. Never below [CoreProtocol.FEED_COMPATIBLE_SINCE].
 */
private const val ROW_FEED_OPS_VERSION = 21

/**
 * The principal key a sync request acts as (the seam between M8.4a and M8.3), or null when it may not go on.
 *
 * - **Hosted:** the authenticated session's user ([hikiPrincipal], `u:<userId>`), resolved by the workspace's
 *   [AccountPrincipals]. A request carrying [DEBUG_PRINCIPAL_HEADER] is refused (null): nobody may pick their principal.
 * - **Local:** the access token's owner ([LOCAL_OWNER_PRINCIPAL]); the TEMPORARY header [DEBUG_PRINCIPAL_HEADER] lets
 *   the desktop's debug actions and tests act as another principal (`u:<id>`, `l:<id>`) of the same workspace. The
 *   token's holder is the owner, who may see everything anyway, so the header grants nothing they don't have.
 */
internal fun ApplicationCall.syncPrincipalKey(localMode: Boolean, credential: Credential? = null): String? {
    val debugPrincipal = request.headers[DEBUG_PRINCIPAL_HEADER]
    if (!localMode) {
        if (debugPrincipal != null) return null
        return when (credential) {
            is Credential.Account -> credential.principal.principalKey
            is Credential.LinkSession -> credential.principal.principalKey
            // M9.4: agents never sync (no feed, no pushes, no socket).
            is Credential.Agent -> null
            else -> hikiPrincipal?.takeUnless { it is Principal.Agent }?.principalKey
        }
    }
    return debugPrincipal?.takeIf { it.isNotBlank() } ?: LOCAL_OWNER_PRINCIPAL
}

/** TEMPORARY local-mode header naming the principal a request acts as (see [syncPrincipalKey]); hosted mode refuses it. */
const val DEBUG_PRINCIPAL_HEADER: String = "Hiki-Debug-Principal"

/** Error code of a hosted-mode request that names its principal ([DEBUG_PRINCIPAL_HEADER]) or uses the debug access API. */
const val DEBUG_REFUSED: String = "debugRefused"

/** The principal key of a sync route, or answers 400 [DEBUG_REFUSED] (hosted mode with the debug header) and null. */
internal suspend fun ApplicationCall.syncPrincipalOrRefuse(localMode: Boolean): String? {
    val principalKey = syncPrincipalKey(localMode)
    if (principalKey == null) respondError(HttpStatusCode.BadRequest, DEBUG_REFUSED)
    return principalKey
}

/** Hosted mode: [DEBUG_ACCESS_PATH] answers 404 [DEBUG_REFUSED] for every method, with or without a credential. */
private fun Route.refusedDebugAccessRoutes() {
    post(DEBUG_ACCESS_PATH) { call.respondError(HttpStatusCode.NotFound, DEBUG_REFUSED) }
    get(DEBUG_ACCESS_PATH) { call.respondError(HttpStatusCode.NotFound, DEBUG_REFUSED) }
}

/** OPS_VERSION <= 13 pulled operations and snapshots; both are gone (A18). Tell such a client to update. */
private fun Route.removedSyncRoutes() {
    get(SyncApi.OPERATIONS_PATH) { call.answerUpgradeRequired() }
    get(SyncApi.REMOVED_SNAPSHOT_PATH) { call.answerUpgradeRequired() }
}

/** Local mode's single-workspace paths (proposal (51)): push, feed and sync health of its one workspace. */
private fun Route.singleWorkspaceSyncRoutes(service: SyncService) {
    post(SyncApi.OPERATIONS_PATH) {
        val principalKey = call.syncPrincipalOrRefuse(localMode = true) ?: return@post
        call.handlePush(service, principalKey)
    }
    get(SyncApi.FEED_PATH) {
        val principalKey = call.syncPrincipalOrRefuse(localMode = true) ?: return@get
        call.handleFeed(service, principalKey)
    }
    // TEMPORARY (until M8.8's /admin with admin roles): the admin dashboard's sync health, under the access token.
    get(SYNC_HEALTH_PATH) {
        if (call.syncPrincipalOrRefuse(localMode = true) == null) return@get
        call.respondSyncHealth(service)
    }
}

/** `GET` [SyncHealth] as JSON (see [SyncService.health]). */
const val SYNC_HEALTH_PATH: String = "${SyncApi.PREFIX}/sync/health"

/** Writes [service]'s [SyncHealth] (counts, no content; callers check the caller is the workspace's owner or the token). */
internal suspend fun ApplicationCall.respondSyncHealth(service: SyncService) {
    respondText(HikiJson.server.encodeToString(SyncHealth.serializer(), service.health()), ContentType.Application.Json)
}

/**
 * `POST …/operations` of [service]'s workspace for [principalKey]: the ops-version and workspace checks, a strict
 * decode, the writer, and the answer through the principal's [DeviceGate].
 */
internal suspend fun ApplicationCall.handlePush(service: SyncService, principalKey: String) {
    if (refuseOpsVersion()) return
    val expectedWorkspace = request.headers[SyncApi.WORKSPACE_HEADER]
    if (expectedWorkspace != null && expectedWorkspace != service.workspaceId) {
        return respondError(HttpStatusCode.Conflict, SyncErrors.WORKSPACE_CHANGED, service.workspaceId)
    }
    // JSON only: a cross-site HTML form cannot send it without a CORS preflight, which this server never allows.
    if (!request.contentType().match(ContentType.Application.Json)) {
        return respondError(HttpStatusCode.UnsupportedMediaType, "jsonRequired")
    }
    // The body limit applies before decoding; decoding is strict (§8). Messages may quote page text: never logged.
    val text = receiveText()
    // Deep nesting would overflow the decoder's stack, which crashes a native server (JsonLimits).
    if (JsonLimits.exceedsJsonDepth(text)) return respondError(HttpStatusCode.BadRequest, "invalidBody")
    val pushRequest = try {
        HikiJson.server.decodeFromString(PushRequest.serializer(), text)
    } catch (failure: SerializationException) {
        return respondError(HttpStatusCode.BadRequest, "invalidBody")
    } catch (failure: IllegalArgumentException) {
        return respondError(HttpStatusCode.BadRequest, "invalidBody")
    }
    // The checks the socket's `{"op"}` shares (PushAdmission): the count, the link holder's and the session's push
    // budgets (A25, A35), the storage quota (413 quotaExceeded with nothing applied).
    when (val verdict = pushAdmissionOf(application).admit(hikiPrincipal, service, pushRequest.operations, overSocket = false)) {
        PushVerdict.Admitted -> Unit
        is PushVerdict.Refused -> return when (verdict.error) {
            SyncErrors.RATE_LIMITED -> refuseTooManyRequests(verdict.retryAfter ?: kotlin.time.Duration.ZERO)
            SyncErrors.QUOTA_EXCEEDED -> respondError(HttpStatusCode.PayloadTooLarge, SyncErrors.QUOTA_EXCEEDED)
            else -> respondError(HttpStatusCode.BadRequest, verdict.error)
        }
    }
    val user = hikiPrincipal as? Principal.User
    var results = service.push(pushRequest.operations, principalKey, sessionId = (hikiPrincipal as? Principal.LinkHolder)?.sessionId)
    // §2.6: an edit to a page that moved to another workspace reads `moved` with that workspace, but only for a signed-in
    // client that knows the reason (OPS_VERSION 19) **and** can view the page there now; everyone else keeps `notFound`.
    val moves = application.attributes.getOrNull(MoveCoordinatorKey)
    val clientOps = request.headers[CoreProtocol.OPS_VERSION_HEADER]?.toIntOrNull() ?: 0
    if (moves != null && user != null && clientOps >= MOVED_OPS_VERSION) {
        results = movedRejections(results, pushRequest.operations) { id -> moves.movedTargetFor(user.userId, service.workspaceId, io.hiki.core.model.PageId(id)) }
    }
    respondOutgoing(service.gateFor(principalKey).pushResponse(results))
}

/**
 * [results] with every `notFound` of an operation naming a page that moved to another workspace turned into `moved`
 * with that workspace (§2.6), where [movedTarget] (a page id → the target the pusher can view it in, or null) says so.
 * The HTTP push and the socket's `{"op"}` (RTC R3) both answer this way.
 */
internal suspend fun movedRejections(
    results: List<io.hiki.core.sync.PushResult>,
    operations: List<io.hiki.core.operations.Operation>,
    movedTarget: suspend (String) -> String?,
): List<io.hiki.core.sync.PushResult> {
    if (results.none { it is io.hiki.core.sync.PushResult.Rejected && it.reason == io.hiki.core.operations.RejectionReason.NotFound }) return results
    return results.mapIndexed { index, result ->
        if (result !is io.hiki.core.sync.PushResult.Rejected || result.reason != io.hiki.core.operations.RejectionReason.NotFound) return@mapIndexed result
        val encoded = HikiJson.server.encodeToString(io.hiki.core.operations.Operation.serializer(), operations[index])
        val candidates = UUID_PATTERN.findAll(encoded).map { it.value }.distinct().take(MAX_MOVED_LOOKUPS).toList()
        val target = candidates.firstNotNullOfOrNull { id -> movedTarget(id) }
        if (target != null) io.hiki.core.sync.PushResult.Rejected(io.hiki.core.operations.RejectionReason.Moved, target) else result
    }
}

/** The first OPS_VERSION whose clients know the `moved` and `moving` rejection reasons (every live socket's do). */
private const val MOVED_OPS_VERSION = 19
private const val MAX_MOVED_LOOKUPS = 16
private val UUID_PATTERN = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

/** `GET …/feed` of [service]'s workspace for [principalKey] (A18): the checks, then the stream through the gate. */
internal suspend fun ApplicationCall.handleFeed(service: SyncService, principalKey: String) {
    if (refuseOpsVersion()) return
    val expectedWorkspace = request.headers[SyncApi.WORKSPACE_HEADER]
    if (expectedWorkspace != null && expectedWorkspace != service.workspaceId) {
        return respondError(HttpStatusCode.Conflict, SyncErrors.WORKSPACE_CHANGED, service.workspaceId)
    }
    val device = request.headers[SyncApi.DEVICE_HEADER]
    if (device == null || !isValidUuid(device) || device == service.serverDeviceId.value) {
        return respondError(HttpStatusCode.BadRequest, SyncErrors.DEVICE_REQUIRED)
    }
    val cursor = request.queryParameters[SyncApi.CURSOR_PARAMETER]
    val clientOps = request.headers[CoreProtocol.OPS_VERSION_HEADER]?.toIntOrNull() ?: CoreProtocol.OPS_VERSION
    var feedRequest = FeedRequest(cursor, DeviceId(device), principalKey, opsVersion = clientOps)
    // A35 / D2: a feed continuing a replica counts against its 60 a minute; a full diff waits for its turn (one per
    // session, four server-wide). Hosted mode only; local mode streams at once.
    val limits = dosLimits
    val sessionKey = hikiPrincipal?.limitSessionKey
    var permit: FullFeedGate.Permit? = null
    if (limits != null && sessionKey != null) {
        val replicaId = service.continuedReplica(feedRequest)
        val wait = if (replicaId != null) {
            limits.takeIncrementalFeed(replicaId)
        } else {
            limits.takeFullFeed(sessionKey) ?: run {
                permit = limits.fullFeeds.enter(sessionKey)
                if (permit == null) FULL_FEED_RETRY else null
            }
        }
        if (wait != null) return refuseTooManyRequests(wait)
    }
    // §2.5: a held page that moved to another workspace is removed naming that workspace, but only for a signed-in user
    // who can view it there now; everyone else gets the plain removal.
    val feedUser = hikiPrincipal as? Principal.User
    val moves = application.attributes.getOrNull(MoveCoordinatorKey)
    if (feedUser != null && moves != null) {
        val moved = service.movedOutHeld(feedRequest)
        if (moved.isNotEmpty()) feedRequest = feedRequest.copy(movedTargets = moves.movedTargetsFor(feedUser.userId, moved))
    }
    try {
        respond(FeedResponseBody(service, feedRequest))
    } finally {
        // The full diff's turn ends with its stream (also when the client went away).
        permit?.let { turn -> withContext(NonCancellable) { turn.release() } }
    }
}

/** `Retry-After` of a full diff that found no turn within the queue wait. */
private val FULL_FEED_RETRY = 5.seconds

/** A [io.hiki.core.sync.SyncErrorBody] made by [DeviceGate.errorBody] (constants and the server's workspace id only). */
internal suspend fun ApplicationCall.respondError(status: HttpStatusCode, error: String, workspaceId: String? = null) {
    respondOutgoing(DeviceGate.errorBody(error, workspaceId), status)
}

/** Writes [outgoing], bytes a [DeviceGate] made: the only way sync data leaves in a plain response. */
internal suspend fun ApplicationCall.respondOutgoing(
    outgoing: Outgoing,
    status: HttpStatusCode = HttpStatusCode.OK,
    /** JSON, except a file's bytes (docs/images.md): their sniffed image type. */
    contentType: ContentType = ContentType.Application.Json,
) {
    respondBytes(outgoing.bytes, contentType, status)
}

/**
 * `GET /feed` (A18): NDJSON streamed from one consistent read (see [SyncService.streamFeed]). Not gzipped: Ktor's
 * compression plugin does not exist for Kotlin/Native, and the in-process desktop server talks to localhost. A hosted
 * server compresses at its reverse proxy (the deploy doc's proxy configs, M8.10).
 */
private class FeedResponseBody(private val service: SyncService, private val request: FeedRequest) : OutgoingContent.WriteChannelContent() {
    override val contentType: ContentType = ContentType("application", "x-ndjson")
    override val status: HttpStatusCode = HttpStatusCode.OK

    override suspend fun writeTo(channel: ByteWriteChannel) = coroutineScope {
        // The reader thread blocks on this small buffer while the network drains it (back pressure, bounded memory).
        val chunks = Channel<ByteArray>(capacity = 4)
        val producer = launch {
            try {
                service.streamFeed(request) { chunk ->
                    if (chunks.trySendBlocking(chunk).isFailure) throw FeedAbortedException()
                }
            } finally {
                chunks.close()
            }
        }
        try {
            for (chunk in chunks) channel.writeFully(chunk)
            channel.flush()
        } catch (failure: Throwable) {
            // The client went away: unblock and stop the reader.
            chunks.cancel()
            throw failure
        }
        producer.join()
    }
}

private class FeedAbortedException : RuntimeException("feed stream aborted")
