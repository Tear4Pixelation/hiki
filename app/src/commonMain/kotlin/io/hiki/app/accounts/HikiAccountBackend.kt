package io.hiki.app.accounts

import io.hiki.app.data.KeyValueStorage
import io.hiki.app.sync.LocalChanges
import io.hiki.app.sync.SyncObserver
import io.hiki.app.sync.SyncTarget
import io.hiki.core.accounts.AppTokenResponse
import io.hiki.core.accounts.MeResponse
import io.hiki.core.accounts.MemberRoleSources
import io.hiki.core.accounts.MembersResponse
import io.hiki.core.accounts.WorkspaceMetadata
import io.hiki.core.accounts.SessionEndReasons
import io.hiki.core.accounts.WorkspaceRelations
import io.hiki.core.accounts.WorkspaceSummary
import io.hiki.core.operations.CoreProtocol
import io.hiki.storage.BlockedReason
import io.hiki.storage.KtorSyncSocketConnector
import io.hiki.storage.SyncCredentials
import io.hiki.storage.SyncOverview
import io.hiki.storage.SyncSocketConnector
import io.hiki.storage.SyncSocketEvent
import io.hiki.storage.SyncSocketHub
import io.hiki.storage.accounts.AccountApiResult
import io.hiki.storage.accounts.AccountHttpApi
import io.hiki.storage.accounts.AppSessionPersistence
import io.hiki.storage.accounts.AppSessionRecord
import io.hiki.storage.accounts.AppSessionState
import io.hiki.storage.accounts.AppSessionTokens
import io.hiki.storage.accounts.ServerHealth
import io.hiki.storage.accounts.SessionEnd
import io.hiki.storage.accounts.map
import io.ktor.http.HttpMethod
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import io.ktor.http.encodeURLParameter
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.Job
import io.ktor.http.encodeURLPathPart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * The platform's token store (A3): the OS keystore where there is one, else a `0600` file; nothing on the web. Keyed by
 * **account key** ([RegisteredAccountSlot.accountKey]; the server's first account has the server key, as in M8.4b).
 */
interface SecureTokenStore {
    /** The stored app session of the account [serverKey] (an account key), or null. */
    suspend fun read(serverKey: String): AppSessionRecord?

    /** Saves and deletes the account [serverKey]'s record (durable when `save` returns). */
    fun persistenceFor(serverKey: String): AppSessionPersistence
}

/** A token store that keeps nothing (the web app has no token: its session is an HttpOnly cookie). */
object NoTokenStore : SecureTokenStore {
    override suspend fun read(serverKey: String): AppSessionRecord? = null

    override fun persistenceFor(serverKey: String): AppSessionPersistence = object : AppSessionPersistence {
        override suspend fun save(record: AppSessionRecord) = Unit

        override suspend fun clear() = Unit
    }
}

/** The platform's open sessions: a database is closed through it before it is deleted. */
fun interface WorkspaceHost {
    /** Closes the session on [databaseName] if one is open (waits until it is closed). */
    suspend fun release(databaseName: String)
}

/**
 * How the web app signs in to its **home server** ([ServerKind.Web]: same origin, the HttpOnly session cookie): it leaves
 * the app for the server's own `/login` page, which sends the browser back to the app afterwards. This is the
 * same-origin **cookie strategy**; the token strategy (PKCE through `/login/app`, bearer tokens) is
 * [BrowserSignInPlatform] with a [SecureTokenStore] (accounts.md "Hosted web client (planned)").
 */
fun interface CookieSignInPlatform {
    /** Navigates to `/login?next=/` (with `login_hint` = [loginHint] when known). The page unloads. */
    fun openSignInPage(loginHint: String?)
}

/**
 * The real [AccountBackend] (M8.4b; multi-account since 2026-11-17): the accounts registry in the settings store, and
 * **per account** ([RegisteredAccountSlot]: several servers, several accounts per server) one [AccountHttpApi], token
 * source ([AppSessionTokens] under the account's key, hosted servers) and socket ([SyncSocketHub]); the browser sign-in
 * with PKCE through [signInPlatform]; the web app's cookie sign-in through [cookieSignIn]; per-account, per-workspace
 * databases through [databaseFiles].
 *
 * Platforms register their servers at start ([registerLocalServer] for the desktop's built-in server, a
 * `sync.properties` server or the web app's home server), then open [startWorkspace].
 *
 * **Sign-in strategies** (one per server kind, so a later universal web client adds servers without restructuring):
 * [ServerKinds.HOSTED] uses the token strategy (PKCE in the browser, bearer tokens with rotation, [tokenStore]);
 * [ServerKinds.WEB] uses the same-origin cookie strategy (`/login`, the HttpOnly cookie, one account per browser);
 * [ServerKinds.EMBEDDED] and [ServerKinds.LOCAL] use a local-mode access token. [capabilities] says what may be added.
 *
 * **Accounts and sync** (accounts.md "Several accounts per server"): only the open workspace's account syncs live
 * (its session opens the socket; the others' sockets close after their last workspace closes). [runBackgroundRefresh]
 * checks the other signed-in accounts periodically (workspace list, session state, token rotation).
 */
class HikiAccountBackend(
    settings: KeyValueStorage,
    private val tokenStore: SecureTokenStore,
    private val databaseFiles: ClientDatabaseFiles,
    private val signInPlatform: BrowserSignInPlatform?,
    private val scope: CoroutineScope,
    private val clock: Clock = Clock.System,
    private val apiFactory: (baseUrl: String, credentials: SyncCredentials?) -> AccountHttpApi = { baseUrl, credentials -> AccountHttpApi(baseUrl, credentials) },
    private val connectorFactory: (baseUrl: String, credentials: SyncCredentials) -> SyncSocketConnector = { baseUrl, credentials ->
        KtorSyncSocketConnector(baseUrl, credentials)
    },
    /** A new server or account key: random, file-name safe, never derived from the host or the user. */
    private val newServerKey: () -> String = ::randomServerKey,
    private val appOpsVersion: Int = CoreProtocol.OPS_VERSION,
    /** Workspace icons by hash per server (desktop: files in the data directory; elsewhere memory). */
    private val iconCache: IconCache = InMemoryIconCache(),
    /** What may be added: everything on desktop and Android; the web app's home server only ([AccountCapabilities.homeServerOnly]). */
    override val capabilities: AccountCapabilities = AccountCapabilities(),
    /** The web app's cookie sign-in (its home server's `/login`); null elsewhere. */
    private val cookieSignIn: CookieSignInPlatform? = null,
    /**
     * [refreshOpenAccountWorkspaces] skips when the open account's `/workspaces` answered within this time (a start, a
     * socket reconnect and the switcher opening close together, or a reconnect storm, ask once).
     */
    private val openAccountRefreshGap: Duration = OPEN_ACCOUNT_REFRESH_GAP,
) : AccountBackend {
    val registry = AccountRegistry(settings)

    /** The Inbox's per-account local sets (notifications-api.md §8), beside the registry in the settings store. */
    private val inboxStore = io.hiki.app.inbox.KeyValueInboxStore(settings)
    private val inboxes = MutableStateFlow<Map<String, io.hiki.app.inbox.HttpInboxRepository>>(emptyMap())

    /** Closes sessions before their database is deleted; set by the platform. */
    var workspaceHost: WorkspaceHost? = null

    /** One per account this run: its API client, credentials, token source and socket. */
    private class AccountRuntime(
        val serverKey: String,
        val accountKey: String,
        val origin: String,
        val kind: String,
        val credentials: SyncCredentials?,
        val api: AccountHttpApi,
        val tokens: AppSessionTokens?,
        val hub: SyncSocketHub?,
    ) {
        /** Resume callbacks of the sessions syncing this account's workspaces (called after signing in again). */
        val resumers = LinkedHashMap<String, () -> Unit>()
    }

    private val runtimes = HashMap<String, AccountRuntime>()
    private val runtimeMutex = Mutex()

    /** When each account's `/workspaces` last answered (this run, monotonic): [refreshOpenAccountWorkspaces]'s gap. */
    private val directoryAnsweredAt = MutableStateFlow<Map<String, TimeMark>>(emptyMap())

    /** Accounts whose [refreshOpenAccountWorkspaces] is under way (a second ask meanwhile is skipped). */
    private val openAccountRefreshes = MutableStateFlow<Set<String>>(emptySet())

    /**
     * M8.5: the share API of [workspaceId] for the account [accountKey] (a server key names its first account): the
     * share dialog, links, View as (ui-share.md, accounts.md A23–A26). Null on servers without accounts (the built-in
     * server, local-mode servers), where pages aren't shared: the Share button is hidden there. A session that ended
     * on the server takes the usual signed-out path.
     *
     * Example: `backend.shareBackend(identity.accountKey, workspace.id)?.shareDialog(pageId)`.
     */
    override suspend fun shareBackend(accountKey: String, workspaceId: String): io.hiki.app.sharing.ShareBackend? {
        val location = registry.locate(accountKey) ?: return null
        if (!hasAccounts(location.server)) return null
        val runtime = runtime(location.accountKey) ?: return null
        return io.hiki.app.sharing.HttpShareBackend(workspaceId, runtime.api) {
            markSignedOut(runtime.accountKey, SessionEnd.of(io.hiki.core.accounts.SessionEndedBody(reason = null)))
        }
    }

    /**
     * Publishing (docs/publish.md): the Publish tab's API for [workspaceId] of [accountKey], with the open session's
     * [gatherer] (`HikiSession.publishGatherer`). Null where Share is hidden (servers without accounts).
     *
     * Example: `backend.publishBackend(identity.accountKey, workspace.id, session.publishGatherer(math, name))`.
     */
    override suspend fun publishSitesBackend(accountKey: String, workspaceId: String): io.hiki.app.publish.PublishBackend? =
        publishBackend(accountKey, workspaceId, io.hiki.app.publish.NoPagesGatherer)

    suspend fun publishBackend(accountKey: String, workspaceId: String, gatherer: io.hiki.app.publish.PublishGatherer): io.hiki.app.publish.PublishBackend? {
        val location = registry.locate(accountKey) ?: return null
        if (!hasAccounts(location.server)) return null
        val runtime = runtime(location.accountKey) ?: return null
        // An Owner or Admin of the organization sees the addresses nobody has yet, with the way to grant them.
        val administered = location.slot.organizations.firstOrNull { it.administers }?.id
        return io.hiki.app.publish.HttpPublishBackend(
            workspaceId, runtime.api, gatherer,
            administeredOrganizationId = administered,
            organizationAddressesUrl = administered?.let { organizationAddressesUrl(accountKey, it) },
        ) {
            markSignedOut(runtime.accountKey, SessionEnd.of(io.hiki.core.accounts.SessionEndedBody(reason = null)))
        }
    }

    /**
     * Moving and copying pages of the open workspace [workspaceId] to another workspace of [accountKey]'s server
     * (move-api.md). Null on servers without accounts (the built-in server, local-mode servers): the Move dialog offers
     * this workspace only there. [localTags], [beforeMove] and [open] come from the open session (see [HttpMoveBackend]).
     */
    suspend fun moveBackend(
        accountKey: String,
        workspaceId: String,
        localTags: suspend () -> Map<String, List<String>>,
        beforeMove: suspend () -> Unit,
        open: suspend (workspaceId: String, pageId: String) -> Unit,
    ): io.hiki.app.move.MoveBackend? {
        val location = registry.locate(accountKey) ?: return null
        if (!hasAccounts(location.server)) return null
        val runtime = runtime(location.accountKey) ?: return null
        return io.hiki.app.move.HttpMoveBackend(
            workspaceId, runtime.api, localTags, beforeMove, open,
            onSignedOut = { markSignedOut(runtime.accountKey, SessionEnd.of(io.hiki.core.accounts.SessionEndedBody(reason = null))) },
            // "Moved to <workspace>": the registry's list first, then the server's (a workspace this device never listed).
            workspaceNames = { id ->
                suspend fun lookup(refresh: Boolean): String? =
                    (workspaces(runtime.accountKey, refresh) as? AccountCallResult.Done)?.value?.firstOrNull { it.id == id }?.name
                lookup(refresh = false) ?: lookup(refresh = true)
            },
        )
    }

    /**
     * M8.7: the group, member and block API of [workspaceId] for [accountKey] (Settings → Members & Groups); the
     * workspace's organization comes from the switcher. Null on servers without accounts.
     */
    override suspend fun groupsBackend(accountKey: String, workspaceId: String): io.hiki.app.groups.GroupsBackend? {
        val location = registry.locate(accountKey) ?: return null
        if (!hasAccounts(location.server)) return null
        val runtime = runtime(location.accountKey) ?: return null
        val organizationId = mutableSwitcher.value.asSequence()
            .mapNotNull { section -> section.shared }
            .firstOrNull { organization -> organization.workspaces.any { it.id == workspaceId } }
            ?.organizationId
        return io.hiki.app.groups.HttpGroupsBackend(workspaceId, organizationId, runtime.api) {
            markSignedOut(runtime.accountKey, SessionEnd.of(io.hiki.core.accounts.SessionEndedBody(reason = null)))
        }
    }

    /**
     * M9.6: the caller's agents API on [accountKey]'s server (Account → Agents, M9.4's `/api/v1/account/agents`). Null on
     * servers without accounts; a server older than M9.4 answers "not available yet", so Settings shows no Agents item.
     */
    override suspend fun agentsBackend(accountKey: String): io.hiki.app.agents.AgentsBackend? {
        val location = registry.locate(accountKey) ?: return null
        if (!hasAccounts(location.server)) return null
        val runtime = runtime(location.accountKey) ?: return null
        return io.hiki.app.agents.HttpAgentsBackend(runtime.api) {
            markSignedOut(runtime.accountKey, SessionEnd.of(io.hiki.core.accounts.SessionEndedBody(reason = null)))
        }
    }

    /**
     * M8.5: the signed-in user's kept links ("Shared with me", A25 (45)) on [accountKey]'s server, and the link session
     * of the web app's tab ([linkId]: the `/s/l/<linkId>` of its address). Null without accounts.
     */
    suspend fun linkSessionBackend(accountKey: String, linkId: String? = null): io.hiki.app.sharing.LinkSessionBackend? {
        val location = registry.locate(accountKey) ?: return null
        if (!hasAccounts(location.server)) return null
        val runtime = runtime(location.accountKey) ?: return null
        return io.hiki.app.sharing.HttpLinkSessionBackend(runtime.api, linkId)
    }

    /** Local-mode access tokens (embedded, `sync.properties`) by account key: memory only, from their files each start. */
    private val localCredentials = HashMap<String, SyncCredentials>()

    private val mutableCurrent = MutableStateFlow<WorkspaceOpening?>(null)
    private val mutableSignedOut = MutableStateFlow<SignedOutState?>(null)
    private val mutableWorkspaceLost = MutableSharedFlow<WorkspaceLostEvent>(extraBufferCapacity = 16)
    private val mutableServers = MutableStateFlow(summaries(registry.state.value))
    private val mutableIdentity = MutableStateFlow<CurrentIdentity?>(null)
    private val mutableSwitcher = MutableStateFlow<List<SwitcherSection>>(emptyList())
    private val mutableAccountSwitcher = MutableStateFlow(AccountSwitcher.Empty.copy(canAddServer = capabilities.canAddServers))

    /** The open workspace's sync state, from its session ([SyncObserver.onOverview]); null: no sync (local only). */
    private val mutableOverview = MutableStateFlow<SyncOverview?>(null)
    private val signInCard = SignInCard(scope) { url -> signInPlatform?.openBrowser(url) ?: false }

    init {
        registry.onChange = { publish() }
        publish()
    }

    override val servers: StateFlow<List<ServerSummary>> = mutableServers.asStateFlow()
    override val signInState: StateFlow<AppSignInState> = signInCard.state
    override val currentIdentity: StateFlow<CurrentIdentity?> = mutableIdentity.asStateFlow()
    override val switcher: StateFlow<List<SwitcherSection>> = mutableSwitcher.asStateFlow()
    override val accountSwitcher: StateFlow<AccountSwitcher> = mutableAccountSwitcher.asStateFlow()
    override val currentWorkspace: StateFlow<WorkspaceOpening?> = mutableCurrent.asStateFlow()
    override val signedOut: StateFlow<SignedOutState?> = mutableSignedOut.asStateFlow()
    override val workspaceLost: SharedFlow<WorkspaceLostEvent> = mutableWorkspaceLost.asSharedFlow()

    private val mutableLostWorkspaceNotice = MutableStateFlow<LostWorkspaceNotice?>(null)
    override val lostWorkspaceNotice: StateFlow<LostWorkspaceNotice?> = mutableLostWorkspaceNotice.asStateFlow()

    override fun dismissLostWorkspace() {
        mutableLostWorkspaceNotice.value = null
    }

    override fun beginSignIn(server: ServerCheck.Found) {
        signInCard.begin(server.name ?: server.host) { onWaiting -> signIn(server, onWaiting) }
    }

    override fun beginSignInAgain(serverKey: String) {
        val name = registry.locate(serverKey)?.server?.let { it.name ?: hostOf(it.origin) } ?: serverKey
        signInCard.begin(name) { onWaiting -> signInAgain(serverKey, onWaiting) }
    }

    override fun beginAddAccount(serverKey: String) {
        val name = registry.server(serverKey)?.let { it.name ?: hostOf(it.origin) } ?: serverKey
        signInCard.begin(name) { onWaiting -> addAccount(serverKey, onWaiting) }
    }

    override fun resetSignIn() = signInCard.reset()

    override suspend fun workspaceIcon(serverKey: String, workspaceId: String): WorkspaceIconImage {
        val location = registry.locate(serverKey) ?: return WorkspaceIconImage.Initials(initialsOf(workspaceId))
        val workspace = location.slot.workspaces.firstOrNull { it.id == workspaceId }
            ?: return WorkspaceIconImage.Initials(initialsOf(workspaceId))
        val initials = WorkspaceIconImage.Initials(initialsOf(workspace.name))
        val url = workspace.iconUrl ?: return initials
        val hash = workspace.iconHash ?: return initials
        // Icons are cached per server by hash: one hash is one image, whichever account fetched it.
        iconCache.get(location.serverKey, hash)?.let { return WorkspaceIconImage.Image(it, hash) }
        val runtime = runtime(location.accountKey) ?: return initials
        return when (val fetched = runtime.api.iconBytes(url)) {
            is AccountApiResult.Success -> {
                iconCache.put(location.serverKey, hash, fetched.value)
                WorkspaceIconImage.Image(fetched.value, hash)
            }
            is AccountApiResult.SessionEnded -> {
                if (hasSession(runtime)) markSignedOut(location.accountKey, SessionEnd.of(fetched.body))
                initials
            }
            else -> initials
        }
    }

    override suspend fun setWorkspaceIcon(serverKey: String, workspaceId: String, upload: ByteArray): IconChange =
        iconChange(serverKey, workspaceId) { api -> api.setWorkspaceIcon(workspaceId, upload) }

    override suspend fun removeWorkspaceIcon(serverKey: String, workspaceId: String): IconChange =
        iconChange(serverKey, workspaceId) { api -> api.removeWorkspaceIcon(workspaceId) }

    /** Server images by server key: the hash and the PNG (refetched only when `/health` names a new hash). */
    private val serverIcons = HashMap<String, Pair<String, ByteArray>>()

    override suspend fun serverInfo(serverKey: String): ServerInfo? {
        // A server key, or any of its accounts' keys.
        val server = registry.server(serverKey) ?: registry.locate(serverKey)?.server ?: return null
        val api = apiFactory(server.origin, null)
        val health = (api.health() as? AccountApiResult.Success)?.value
        val mode = when {
            server.kind == ServerKinds.EMBEDDED -> ServerMode.Embedded
            (health?.mode ?: server.mode) == ServerHealth.MODE_LOCAL -> ServerMode.Local
            (health?.mode ?: server.mode) == ServerHealth.MODE_HOSTED -> ServerMode.Hosted
            server.kind == ServerKinds.LOCAL -> ServerMode.Local
            else -> ServerMode.Hosted
        }
        val iconRef = health?.icon
        val icon = when {
            iconRef == null -> null
            serverIcons[server.serverKey]?.first == iconRef.hash -> serverIcons[server.serverKey]?.second
            else -> (api.iconBytes(iconRef.url) as? AccountApiResult.Success)?.value?.also { serverIcons[server.serverKey] = iconRef.hash to it }
        }
        return ServerInfo(server.serverKey, health?.name ?: server.name, health?.version, mode, icon, reachable = health != null)
    }

    override suspend fun workspaceStorage(serverKey: String, workspaceId: String): AccountCallResult<io.hiki.core.accounts.WorkspaceStorage> =
        withAccount(serverKey) { runtime ->
            when (val result = runtime.api.workspaceStorage(workspaceId)) {
                is AccountApiResult.Success -> AccountCallResult.Done(result.value)
                else -> failureOf(runtime.accountKey, result)
            }
        }

    override suspend fun members(serverKey: String, workspaceId: String): AccountCallResult<WorkspaceMembers> =
        membersCall(serverKey) { api -> api.members(workspaceId) }

    override suspend fun addMember(serverKey: String, workspaceId: String, username: String, role: MemberRole): AccountCallResult<WorkspaceMembers> =
        membersCall(serverKey) { api -> api.addMember(workspaceId, username.trim().removePrefix("@"), role.wire) }

    override suspend fun changeMemberRole(serverKey: String, workspaceId: String, userId: String, role: MemberRole): AccountCallResult<WorkspaceMembers> =
        membersCall(serverKey) { api -> api.changeMemberRole(workspaceId, userId, role.wire) }

    override suspend fun removeMember(serverKey: String, workspaceId: String, userId: String): AccountCallResult<WorkspaceMembers> =
        membersCall(serverKey) { api -> api.removeMember(workspaceId, userId) }

    private suspend fun membersCall(serverKey: String, call: suspend (AccountHttpApi) -> AccountApiResult<MembersResponse>): AccountCallResult<WorkspaceMembers> =
        withAccount(serverKey) { runtime ->
            when (val result = call(runtime.api)) {
                is AccountApiResult.Success -> AccountCallResult.Done(
                    WorkspaceMembers(
                        members = result.value.members.map { member ->
                            WorkspaceMember(
                                userId = member.userId,
                                username = member.username,
                                name = member.name,
                                role = member.role,
                                isOwner = member.roleSource == MemberRoleSources.OWNER_USER,
                                viaOrganization = if (member.roleSource == MemberRoleSources.ORG_ADMIN) result.value.organizationName ?: "the organization" else null,
                                lastActiveAt = member.lastActiveAt,
                                addedAt = member.addedAt,
                                isOrganizationGuest = member.orgGuest,
                            )
                        },
                        canAdminister = result.value.canAdminister,
                        guests = result.value.guests.map { guest -> WorkspaceGuest(guest.userId, guest.username, guest.name, guest.pagesVisible, guest.pagesEditable) },
                        organizationName = result.value.organizationName,
                        guestsAllowed = result.value.guestsAllowed,
                    ),

                )
                else -> failureOf(runtime.accountKey, result)
            }
        }

    private suspend fun iconChange(
        key: String,
        workspaceId: String,
        change: suspend (AccountHttpApi) -> AccountApiResult<WorkspaceMetadata>,
    ): IconChange {
        val location = registry.locate(key) ?: return IconChange.Unavailable
        // Local-mode servers serve the icon routes too, for the token's owner (the workspace's Admin): see [withWorkspaceApi].
        val accounts = hasAccounts(location.server)
        if (accounts) signedOutStateOf(location)?.let { return IconChange.SignedOut(it) }
        val runtime = runtime(location.accountKey)?.takeIf { accounts || it.credentials != null } ?: return if (accounts) IconChange.Unavailable else IconChange.NotAllowed
        return when (val result = change(runtime.api)) {
            is AccountApiResult.Success -> {
                storeMetadata(location.accountKey, result.value)
                entriesOf(location.accountKey).firstOrNull { it.id == workspaceId }?.let { IconChange.Done(it) } ?: IconChange.Unavailable
            }
            is AccountApiResult.Refused -> when (result.status) {
                422 -> IconChange.Refused(IconProblem.of(result.error), result.bytes)
                // 413: the workspace is full (`quotaExceeded`), or a proxy refused the body as too large.
                413 -> IconChange.Refused(if (result.error == null) IconProblem.TooLarge else IconProblem.of(result.error), result.bytes)
                403 -> IconChange.NotAllowed
                else -> IconChange.Unavailable
            }
            is AccountApiResult.SessionEnded -> if (!accounts) {
                IconChange.Unavailable
            } else {
                markSignedOut(location.accountKey, SessionEnd.of(result.body))
                registry.locate(location.accountKey)?.let(::signedOutStateOf)?.let { IconChange.SignedOut(it) } ?: IconChange.Unavailable
            }
            is AccountApiResult.Unreachable -> IconChange.Unavailable
        }
    }

    /** Records `GET /w/{id}`'s answer (name, organization, icon) in the account's registry entry. */
    private fun storeMetadata(accountKey: String, metadata: WorkspaceMetadata) {
        registry.updateSlot(accountKey) { slot ->
            slot.copy(workspaces = slot.workspaces.map { if (it.id == metadata.id) AccountRegistry.withMetadata(it, metadata) else it })
        }
    }

    /** Recomputes everything observable from the registry, the open workspace and its sync state. */
    private fun publish() {
        val state = registry.state.value
        mutableServers.value = summaries(state)
        val current = mutableCurrent.value
        mutableSignedOut.value = current?.let { opening -> mutableServers.value.firstOrNull { it.accountKey == opening.accountKey }?.signedOut }
        val sections = mutableServers.value.map { summary ->
            SwitcherSection.of(summary, entriesOf(summary.accountKey), organizationsOf(summary.accountKey), directoryOf(summary.accountKey))
        }
        mutableSwitcher.value = sections
        mutableAccountSwitcher.value = AccountSwitcher.of(sections, current?.accountKey, capabilities)
        mutableIdentity.value = current?.let(::identityOf)
    }

    private fun identityOf(opening: WorkspaceOpening): CurrentIdentity? {
        val location = registry.locate(opening.accountKey) ?: return null
        val summary = mutableServers.value.firstOrNull { it.accountKey == location.accountKey } ?: return null
        val workspace = location.slot.workspaces.firstOrNull { it.databaseName == opening.databaseName }
        val workspaceName = workspace?.name ?: opening.workspaceName ?: summary.displayName
        val status = summary.signedOut?.let { IdentityStatus.SignedOut(it) }
            ?: when (val overview = mutableOverview.value) {
                null -> if (opening.syncTarget == null) IdentityStatus.LocalOnly else IdentityStatus.Syncing(0)
                is SyncOverview.UpToDate -> IdentityStatus.UpToDate(overview.lastSyncedAt)
                is SyncOverview.Syncing -> IdentityStatus.Syncing(overview.pendingChanges)
                is SyncOverview.Offline -> IdentityStatus.Offline(overview.pendingChanges, overview.lastSyncedAt)
                is SyncOverview.NeedsAttention -> IdentityStatus.NeedsAttention(overview.pendingChanges, overview.unsavedChanges)
                is SyncOverview.WorkspaceFull -> IdentityStatus.WorkspaceFull(overview.pendingChanges)
            }
        val account = location.slot.account
        return CurrentIdentity(
            serverKey = location.serverKey,
            serverName = summary.displayName,
            user = account?.let { IdentityUser(it.displayName, it.username, initialsOf(it.displayName.ifBlank { it.username })) },
            workspace = IdentityWorkspace(workspace?.id?.takeIf { it != UNSYNCED_WORKSPACE_ID }, workspaceName, initialsOf(workspaceName), workspace?.iconHash),
            organizationName = workspace?.organizationName,
            status = status,
            accountKey = location.accountKey,
        )
    }

    // ---------------------------------------------------------------------------------------------------------
    // Start-up: servers configured by the platform.

    /**
     * Registers a server that the platform configures each start: the desktop's built-in server
     * ([ServerKind.Embedded], key [ClientDatabaseNames.EMBEDDED_SERVER_KEY]), a `sync.properties` server
     * ([ServerKind.Local]), or the web app's home server ([ServerKind.Web], cookie). Moves the pre-M8.4b database
     * [legacyDatabaseName] to its per-workspace name once its workspace id is known (see [LegacyDatabaseMigration]), and
     * asks the server for its workspaces when none are known yet. Returns the server's key, which is also the key of
     * its first (here: only) account.
     *
     * [mode] is the server's `/health` mode when known (`hosted` makes a web server use the workspace paths, and the
     * web app then adopts the cookie's account with [adoptBrowserSession]).
     */
    /**
     * How long [registerLocalServer] waits for `/me` when it knows a signed-in account ([KNOWN_SESSION_CHECK_WAIT]); the
     * web start shortens it when the page itself came without an answer from the server (docs/web-load-perf.md).
     */
    var knownSessionCheckWait: Duration = KNOWN_SESSION_CHECK_WAIT

    suspend fun registerLocalServer(
        kind: ServerKind,
        baseUrl: String,
        credentials: SyncCredentials?,
        legacyDatabaseName: String?,
        serverKey: String? = null,
        mode: String? = null,
    ): String {
        val origin = baseUrl.trimEnd('/')
        val existing = serverKey?.let(registry::server) ?: registry.serverByOrigin(origin)?.takeIf { it.kind == kindName(kind) }
        val key = serverKey ?: existing?.serverKey ?: newServerKey()
        registry.putServer(
            (existing ?: RegisteredServer(serverKey = key, origin = origin, kind = kindName(kind)))
                .copy(origin = origin, kind = kindName(kind), mode = mode ?: existing?.mode),
        )
        val primary = registry.server(key)!!.primarySlot!!.accountKey
        if (credentials != null) registry.server(key)?.slots?.forEach { localCredentials[it.accountKey] = credentials }
        if (legacyDatabaseName != null) adoptLegacyDatabase(primary, legacyDatabaseName)
        if (kind == ServerKind.Web && mode == ServerHealth.MODE_HOSTED) {
            // The home server's name ("Hiki at home") for the card, the menu and the dialogs; kept when offline. Known
            // from an earlier start: refreshed in the background, so the start never waits for it (docs/web-load-perf.md).
            val updateName: suspend () -> Unit = {
                (apiFactory(origin, null).health() as? AccountApiResult.Success)?.value?.name?.let { name ->
                    registry.updateServer(key) { it.copy(name = name) }
                }
            }
            if (registry.server(key)?.name != null) scope.launch { updateName() } else updateName()
            // A signed-in account known from an earlier start waits for `/me` only briefly: a server that doesn't
            // answer counts as offline (the account stays), instead of holding the start for the request timeout.
            val knownAccount = registry.server(key)?.slots.orEmpty().any { it.account != null && it.signedOut == null }
            adoptBrowserSession(key, answerWithin = if (knownAccount) knownSessionCheckWait else null)
        }
        val active = registry.locate(registry.state.value.lastOpenedAccountKey ?: primary)?.takeIf { it.serverKey == key }?.accountKey ?: primary
        // Only the pre-account placeholder known: ask too (else a signed-in account would open the placeholder instead of
        // its own workspaces, and never learn them; the production bug of 2026-11-23).
        if (registry.locate(active)?.slot?.workspaces.orEmpty().none { it.id != UNSYNCED_WORKSPACE_ID }) refreshWorkspaces(active)
        if (registry.locate(primary)?.slot?.workspaces.isNullOrEmpty() && legacyDatabaseName != null) {
            // An old server without `/workspaces`, offline, or a fresh device: the database keeps its legacy name until
            // its first feed tells its workspace id (moved at a later start).
            registry.updateSlot(primary) { slot ->
                slot.copy(workspaces = listOf(RegisteredWorkspace(UNSYNCED_WORKSPACE_ID, "Workspace", WorkspaceRelations.MEMBER, "admin", true, "user", legacyDatabaseName)))
            }
        }
        return key
    }

    /**
     * The web app's home server ([ServerKind.Web] in hosted mode): asks `/me` with the browser's cookie and makes that
     * user the active account. A user this browser already knows resumes their account (their own databases); a new
     * one takes an empty account or gets a new one, and the browser's other accounts are marked signed out: **one
     * account per browser** (the cookie), never two users in one database. Without a session (401) the known account is
     * marked signed out with the server's reason; offline, nothing changes.
     */
    suspend fun adoptBrowserSession(serverKey: String, answerWithin: Duration? = null) {
        val server = registry.server(serverKey) ?: return
        val primary = server.primarySlot ?: return
        // Not pinned to a user (G-W1): this `/me` finds out whose cookie it is.
        val probe = apiFactory(server.origin, SyncCredentials.BrowserSession())
        // No answer within [answerWithin]: as offline (nothing changes). Only the request is bounded, never the updates.
        val answer = if (answerWithin == null) probe.me() else (kotlinx.coroutines.withTimeoutOrNull(answerWithin) { probe.me() } ?: return)
        when (answer) {
            is AccountApiResult.Success -> {
                val user = answer.value
                val current = registry.server(serverKey) ?: return
                // Their own slot (also a parked one: it finds their local databases again), else an empty one that no
                // parked account holds, else a new one.
                val slot = current.slots.firstOrNull { it.account?.userId == user.id || it.parkedUserId == user.id }
                    ?: current.slots.firstOrNull { it.account == null && it.parkedUserId == null && it.parkedWorkspaces.isEmpty() && it.workspaces.none { workspace -> workspace.id != UNSYNCED_WORKSPACE_ID } }
                    ?: RegisteredAccountSlot(newAccountKey(current))
                val now = clock.now().toEpochMilliseconds()
                registry.updateServer(serverKey) { home ->
                    // Un-parked: the names come back with the next `/workspaces` (the parked database names are reused).
                    val updated = slot.copy(account = registeredAccountOf(user), signedOut = null, parkedUserId = null)
                    val slots = if (home.slot(slot.accountKey) == null) home.slots + updated else home.slots.map { if (it.accountKey == slot.accountKey) updated else it }
                    home.copy(
                        slots = slots.map { other ->
                            // Another user's account in this browser: the cookie isn't theirs any more.
                            if (other.accountKey != slot.accountKey && other.account != null && other.signedOut == null) other.copy(signedOut = SignedOutRecord(noticedAt = now)) else other
                        },
                    )
                }
                // The browser's other accounts were signed out by this cookie: their names leave browser storage.
                registry.server(serverKey)?.slots.orEmpty()
                    .filter { it.accountKey != slot.accountKey && it.account != null }
                    .forEach { parkWebAccount(it.accountKey) }
                localCredentials[slot.accountKey] = SyncCredentials.BrowserSession(user.id)
                // A runtime made before this account's user was known (or for another user) isn't pinned to them:
                // the next one is (G-W1).
                runtimeMutex.withLock {
                    runtimes[slot.accountKey]?.takeIf { (it.credentials as? SyncCredentials.BrowserSession)?.expectedUserId != user.id }
                        ?.also { runtimes.remove(slot.accountKey) }
                }?.hub?.close()
                registry.update { state -> state.copy(lastOpenedServerKey = serverKey, lastOpenedAccountKey = slot.accountKey) }
            }
            is AccountApiResult.SessionEnded -> {
                val active = registry.locate(registry.state.value.lastOpenedAccountKey ?: primary.accountKey)?.takeIf { it.serverKey == serverKey }
                if (active?.slot?.account != null) markSignedOut(active.accountKey, SessionEnd.of(answer.body))
            }
            else -> Unit
        }
    }

    private suspend fun adoptLegacyDatabase(accountKey: String, legacyName: String) {
        val location = registry.locate(accountKey) ?: return
        val migration = LegacyDatabaseMigration.migrate(databaseFiles, legacyName, location.serverKey)
        val (workspaceId, databaseName) = when (migration) {
            LegacyMigration.NoLegacy -> return
            is LegacyMigration.KeptUntilKnown -> return
            is LegacyMigration.Migrated -> migration.workspaceId to migration.name
            is LegacyMigration.MappedInPlace -> migration.workspaceId to migration.name
            is LegacyMigration.Conflict -> migration.workspaceId to migration.existingName
        }
        registry.updateSlot(accountKey) { slot ->
            val known = slot.workspaces.firstOrNull { it.id == workspaceId }
            val entry = known?.copy(databaseName = databaseName)
                ?: RegisteredWorkspace(workspaceId, "Workspace", WorkspaceRelations.MEMBER, "admin", true, "user", databaseName)
            slot.copy(
                workspaces = slot.workspaces.filter { it.id != workspaceId && it.id != UNSYNCED_WORKSPACE_ID } + entry,
                lastOpenedWorkspaceId = slot.lastOpenedWorkspaceId?.takeIf { it != UNSYNCED_WORKSPACE_ID } ?: workspaceId,
            )
        }
    }

    /**
     * The workspace to open at start: the last opened one (its account, if still known), else the first workspace of
     * [preferredServerKey]'s accounts or of any account. Sets [currentWorkspace].
     */
    suspend fun startWorkspace(preferredServerKey: String? = null): WorkspaceOpening? {
        val state = registry.state.value
        val lastKey = state.lastOpenedAccountKey ?: state.lastOpenedServerKey
        val candidates = listOfNotNull(lastKey?.let(registry::locate), preferredServerKey?.let(registry::locate)) +
            state.servers.flatMap { server -> server.slots.map { AccountLocation(server, it) } }
        // Hidden workspaces (ui-groups.md §5.2) don't sync, so they never open by themselves.
        val location = candidates.firstOrNull { candidate -> candidate.slot.workspaces.any { !it.hidden } } ?: return null
        val shown = location.slot.workspaces.filter { !it.hidden }
        // The last opened one, else the personal workspace first (the pre-account placeholder last).
        val workspace = shown.firstOrNull { it.id == location.slot.lastOpenedWorkspaceId }
            ?: shown.firstOrNull { it.id != UNSYNCED_WORKSPACE_ID && it.ownedByMe && it.organizationId == null }
            ?: shown.firstOrNull { it.id != UNSYNCED_WORKSPACE_ID }
            ?: shown.first()
        val opening = open(location, workspace)
        // A signed-in account learns the workspaces it gained while this device was closed (the production bug of
        // 2026-12-02: a slot that knew only Personal never learned two shared workspaces added after its sign-in).
        refreshOpenAccountWorkspaces()
        return opening
    }

    /**
     * The open account's workspace list from its server (one `GET /workspaces`), in the background: at start, when its
     * sync socket (re)connects and when the switcher opens. Nothing blocks on it; offline it simply fails. Only a
     * signed-in account of a server with accounts (hosted, or the web app's hosted home server). Skipped while one is
     * under way, or when the account's list answered within [openAccountRefreshGap] (a reconnect storm asks once).
     * Workspaces the server no longer lists go the usual A21 way ([purgeLostInBackground]: only after their own 404,
     * never the open one). Returns the refresh's job, or null when skipped.
     */
    override fun refreshOpenAccountWorkspaces(): Job? {
        val accountKey = mutableCurrent.value?.accountKey ?: return null
        val location = registry.locate(accountKey) ?: return null
        if (!hasAccounts(location.server) || location.slot.account == null || location.slot.signedOut != null) return null
        if (directoryAnsweredAt.value[accountKey]?.let { it.elapsedNow() < openAccountRefreshGap } == true) return null
        if (accountKey in openAccountRefreshes.getAndUpdate { it + accountKey }) return null
        return scope.launch {
            try {
                refreshWorkspaces(accountKey)
            } finally {
                openAccountRefreshes.update { it - accountKey }
            }
        }
    }

    /**
     * Keeps the accounts that aren't open in sync with their servers in the background: every [interval], each
     * signed-in account other than the open one refreshes its workspace list (`GET /workspaces` with its own token,
     * which also rotates the token when due and notices an ended session: its "Signed out" state shows in the switcher
     * at once). Their pages sync when one of their workspaces is opened; only the open account keeps a socket.
     * Runs until cancelled; the platform launches it once (desktop and Android).
     *
     * Example: `appScope.launch { backend.runBackgroundRefresh() }`.
     */
    suspend fun runBackgroundRefresh(interval: Duration = BACKGROUND_REFRESH_INTERVAL) {
        while (true) {
            delay(interval)
            refreshBackgroundAccounts()
        }
    }

    /** One round of [runBackgroundRefresh] (tests call it directly). */
    suspend fun refreshBackgroundAccounts() {
        val active = mutableCurrent.value?.accountKey
        for (server in registry.state.value.servers) {
            if (server.kind != ServerKinds.HOSTED) continue
            for (slot in server.slots) {
                if (slot.accountKey == active || slot.account == null || slot.signedOut != null) continue
                refreshWorkspaces(slot.accountKey)
            }
        }
    }

    // ---------------------------------------------------------------------------------------------------------
    // AccountBackend.

    override suspend fun checkServer(address: String): ServerCheck {
        val parsed = parseServerAddress(address) ?: return ServerCheck.InvalidAddress
        val (origin, host, secure) = parsed
        if (!secure && !isPrivateHost(host)) return ServerCheck.InsecurePublicAddress(host)
        registry.serverByOrigin(origin)?.takeIf { known -> known.kind == ServerKinds.HOSTED || known.slots.any { it.account != null } }?.let { known ->
            return ServerCheck.AlreadyConnected(known.serverKey, known.name ?: host)
        }
        return when (val health = apiFactory(origin, null).health()) {
            is AccountApiResult.Unreachable ->
                if (health.certificateProblem) ServerCheck.CertificateNotTrusted(host) else ServerCheck.Unreachable(host)
            is AccountApiResult.Refused, is AccountApiResult.SessionEnded -> ServerCheck.NotHiki
            is AccountApiResult.Success -> judgeHealth(health.value, origin, host, secure)
        }
    }

    /** The health answer's verdict (pure; tested). */
    fun judgeHealth(health: ServerHealth, origin: String, host: String, secure: Boolean): ServerCheck = when {
        health.status != "ok" -> ServerCheck.NotHiki
        health.mode == ServerHealth.MODE_LOCAL -> ServerCheck.LocalMode
        health.mode != ServerHealth.MODE_HOSTED -> ServerCheck.NotHiki
        health.setupRequired -> ServerCheck.SetupRequired
        (health.opsVersion ?: 0) < appOpsVersion -> ServerCheck.ServerTooOld(health.version)
        (health.minOpsVersion ?: 0) > appOpsVersion -> ServerCheck.AppTooOld(health.version)
        else -> ServerCheck.Found(origin, host, health.name, health.version, insecureHttp = !secure)
    }

    override suspend fun signIn(server: ServerCheck.Found, onWaiting: (url: String) -> Unit): SignInOutcome {
        val known = registry.serverByOrigin(server.origin)
        if (known == null && !capabilities.canAddServers) return SignInOutcome.NotAvailable
        return browserSignIn(server.origin, server.name, known, expectedAccountKey = null, loginHint = null, onWaiting = onWaiting)
    }

    override suspend fun signInAgain(serverKey: String, onWaiting: (url: String) -> Unit): SignInOutcome {
        val location = registry.locate(serverKey) ?: return SignInOutcome.Failed("unknown server")
        val username = location.slot.account?.username
        return when (location.server.kind) {
            ServerKinds.HOSTED -> browserSignIn(location.server.origin, location.server.name, location.server, location.accountKey, username, onWaiting)
            ServerKinds.WEB -> {
                // The cookie strategy: the server's own page, then back to the app (a new page load).
                val platform = cookieSignIn ?: return SignInOutcome.NotAvailable
                platform.openSignInPage(username)
                awaitCancellation()
            }
            else -> SignInOutcome.NotAvailable
        }
    }

    override suspend fun addAccount(serverKey: String, onWaiting: (url: String) -> Unit): SignInOutcome {
        if (!capabilities.canAddAccounts) return SignInOutcome.NotAvailable
        val server = registry.server(serverKey) ?: return SignInOutcome.Failed("unknown server")
        if (server.kind != ServerKinds.HOSTED) return SignInOutcome.NotAvailable
        return browserSignIn(server.origin, server.name, server, expectedAccountKey = null, loginHint = null, onWaiting = onWaiting)
    }

    private suspend fun browserSignIn(
        origin: String,
        name: String?,
        known: RegisteredServer?,
        expectedAccountKey: String?,
        loginHint: String?,
        onWaiting: (url: String) -> Unit,
    ): SignInOutcome {
        val platform = signInPlatform ?: return SignInOutcome.NotAvailable
        val api = apiFactory(origin, null)
        return when (val result = BrowserSignIn.run(origin, api, platform, loginHint, onWaiting = onWaiting)) {
            BrowserSignInResult.Cancelled -> SignInOutcome.Cancelled
            BrowserSignInResult.TimedOut -> SignInOutcome.TimedOut
            BrowserSignInResult.StateMismatch -> SignInOutcome.Failed("the browser's answer didn't belong to this sign-in")
            is BrowserSignInResult.BrowserUnavailable -> SignInOutcome.BrowserUnavailable(result.url)
            is BrowserSignInResult.Refused ->
                if (result.error == "rateLimited") SignInOutcome.RateLimited(result.retryAfterSeconds) else SignInOutcome.Failed(result.error ?: "refused")
            is BrowserSignInResult.Unreachable -> SignInOutcome.Failed(result.message)
            is BrowserSignInResult.Success -> completeSignIn(origin, name, known?.serverKey?.let(registry::server), expectedAccountKey, result.response)
        }
    }

    /**
     * Stores the new session (token first) **in the right account**: [expectedAccountKey]'s when resuming one (another
     * user is refused), else the account of the user who signed in, an empty account, or a new account (multi-account).
     * Then records the account, fetches its workspaces and resumes its sync.
     */
    private suspend fun completeSignIn(
        origin: String,
        name: String?,
        known: RegisteredServer?,
        expectedAccountKey: String?,
        response: AppTokenResponse,
    ): SignInOutcome {
        val user = response.user
        val server = known ?: RegisteredServer(serverKey = newServerKey(), origin = origin, kind = ServerKinds.HOSTED).normalized()
        val slotOfUser = server.slots.firstOrNull { it.account?.userId == user.id }
        val expected = expectedAccountKey?.let { key -> server.slot(key) ?: registry.locate(key)?.slot?.takeIf { server.slot(it.accountKey) != null } }
        val slot = when {
            expected != null && expected.account != null && expected.account.userId != user.id -> {
                // Resuming one account: never mix two users' data; adding accounts is addAccount's.
                apiFactory(origin, null).logout(response.token)
                return SignInOutcome.DifferentAccount(expected.account.username)
            }
            expected != null -> slotOfUser ?: expected
            slotOfUser != null -> slotOfUser
            else -> server.slots.firstOrNull { it.account == null && it.workspaces.isEmpty() }
                ?: if (!capabilities.canAddAccounts && server.slots.any { it.account != null }) {
                    apiFactory(origin, null).logout(response.token)
                    return SignInOutcome.DifferentAccount(server.slots.first { it.account != null }.account!!.username)
                } else {
                    RegisteredAccountSlot(newAccountKey(server))
                }
        }
        val record = AppSessionRecord(response.token, response.sessionId, response.rotateAfter, response.idleExpiresAt, user.id, user.username)
        registry.putServer(server.copy(name = name ?: server.name, mode = ServerHealth.MODE_HOSTED))
        registry.putSlot(server.serverKey, slot.copy(account = registeredAccountOf(user), signedOut = null))
        val runtime = runtime(slot.accountKey) ?: return SignInOutcome.Failed("no runtime")
        runtime.tokens?.signIn(record)
        runtime.hub?.resume()
        refreshWorkspaces(slot.accountKey)
        runtime.resumers.values.toList().forEach { it() }
        val summary = servers.value.firstOrNull { it.accountKey == slot.accountKey } ?: return SignInOutcome.Failed("not registered")
        return SignInOutcome.SignedIn(summary, entriesOf(slot.accountKey))
    }

    override suspend fun signOut(serverKey: String, removeLocalData: Boolean): SignOutOutcome = signOutReplacing(serverKey, removeLocalData).first

    /**
     * [signOut]; with [removeLocalData] the slot is then replaced by an empty one under a fresh key
     * ([AccountRegistry.retireSlot]), returned second, so nobody signing in next reuses the removed account's
     * database names (security review S1 follow-up).
     */
    private suspend fun signOutReplacing(serverKey: String, removeLocalData: Boolean): Pair<SignOutOutcome, String?> {
        val location = registry.locate(serverKey) ?: return SignOutOutcome.NotSignedIn to null
        if (!hasAccounts(location.server)) return SignOutOutcome.NotSignedIn to null
        val accountKey = location.accountKey
        val runtime = runtime(accountKey)
        val tokens = runtime?.tokens
        if (tokens != null && tokens.state.value is AppSessionState.SignedIn) {
            tokens.tokenForLogout()?.let { token -> apiFactory(location.server.origin, null).logout(token) }
            tokens.signOutLocally()
        }
        // The web app: the server's logout with the cookie (our Origin, from the browser) revokes it and clears the cookie.
        if (location.server.kind == ServerKinds.WEB && location.slot.signedOut == null) runtime?.api?.logout()
        runtime?.hub?.close()
        forgetInbox(accountKey)
        registry.updateSlot(accountKey) { it.copy(signedOut = SignedOutRecord(reason = null, noticedAt = clock.now().toEpochMilliseconds())) }
        if (!removeLocalData) {
            // The web: the next person at this browser must not see this account's names (the local copy stays, as on
            // desktop: removing it is the explicit choice above).
            parkWebAccount(accountKey)
            return SignOutOutcome.SignedOut(0) to null
        }
        val databaseNames = registry.locate(accountKey)?.slot?.let(::databaseNamesOf).orEmpty()
        val removed = deleteDatabasesOf(accountKey)
        // A copy that couldn't be deleted here (another tab slot's, a failed delete) is never opened under this key again.
        val current = registry.server(location.serverKey) ?: return SignOutOutcome.SignedOut(removed) to null
        val replacement = newAccountKey(current)
        runtimeMutex.withLock { runtimes.remove(accountKey) }?.hub?.close()
        registry.retireSlot(accountKey, replacement, databaseNames)
        publish()
        return SignOutOutcome.SignedOut(removed) to replacement
    }

    /** Every database name [slot] refers to (its workspaces' and its parked ones). */
    private fun databaseNamesOf(slot: RegisteredAccountSlot): List<String> =
        (slot.workspaces.map { it.databaseName } + slot.parkedWorkspaces.map { it.databaseName }).distinct()

    /**
     * **Parks a web account** (the privacy fix of 2026-11-17): after its sign-out, or once another account signed in on
     * this browser (G-W1), the browser may be someone else's to use, so the account's cached identity (username, display
     * name, role), workspace names, organizations and directory leave browser storage and its workspace closes here.
     * Kept, as desktop keeps a signed-out account's pages: its local databases, found again through the user's opaque
     * id and the workspaces' ids and database names when that user signs in again ([adoptBrowserSession]). Only web
     * accounts; desktop and Android keep a signed-out account listed (several accounts are theirs by design).
     */
    private suspend fun parkWebAccount(accountKey: String) {
        val location = registry.locate(accountKey) ?: return
        if (location.server.kind != ServerKinds.WEB) return
        val userId = location.slot.account?.userId ?: location.slot.parkedUserId ?: return
        registry.updateSlot(location.accountKey) { slot ->
            slot.copy(
                account = null,
                parkedUserId = userId,
                parkedWorkspaces = (slot.parkedWorkspaces + slot.workspaces.map { ParkedWorkspace(it.id, it.databaseName) }).distinctBy { it.id },
                workspaces = emptyList(),
                organizations = emptyList(),
                directory = emptyList(),
            )
        }
        runtimeMutex.withLock { runtimes.remove(location.accountKey) }?.hub?.close()
        if (mutableCurrent.value?.accountKey == location.accountKey) {
            mutableCurrent.value = null
            mutableOverview.value = null
        }
        publish()
    }

    override suspend fun removeAccount(accountKey: String) {
        val location = registry.locate(accountKey) ?: return
        // With accounts the slot comes back under a fresh key (signOutReplacing); that empty slot is what goes.
        val slotKey = if (hasAccounts(location.server)) {
            signOutReplacing(location.accountKey, removeLocalData = true).second ?: location.accountKey
        } else {
            deleteDatabasesOf(location.accountKey)
            location.accountKey
        }
        val server = registry.server(location.serverKey) ?: return
        if (server.slots.size > 1) {
            runtimeMutex.withLock { runtimes.remove(slotKey) }?.hub?.close()
            registry.removeSlot(slotKey)
        }
    }

    override suspend fun removeServer(serverKey: String) {
        val server = registry.server(serverKey) ?: return
        for (slot in server.slots) {
            if (hasAccounts(server)) signOut(slot.accountKey, removeLocalData = true) else deleteDatabasesOf(slot.accountKey)
            runtimeMutex.withLock { runtimes.remove(slot.accountKey) }?.hub?.close()
        }
        registry.removeServer(serverKey)
    }

    override suspend fun account(serverKey: String): AccountCallResult<AccountDetails> = withAccount(serverKey) { runtime ->
        when (val result = runtime.api.me()) {
            is AccountApiResult.Success -> {
                val user = result.value
                registry.updateSlot(runtime.accountKey) { it.copy(account = registeredAccountOf(user)) }
                AccountCallResult.Done(
                    AccountDetails(
                        summaryOf(registeredAccountOf(user)),
                        user.createdAt, user.passwordChangedAt, user.twoFactor, user.recoveryCodesLeft,
                    ),
                )
            }
            else -> failureOf(runtime.accountKey, result)
        }
    }

    override suspend fun devices(serverKey: String): AccountCallResult<List<DeviceSummary>> = withAccount(serverKey) { runtime ->
        when (val result = runtime.api.sessions()) {
            is AccountApiResult.Success -> AccountCallResult.Done(
                result.value
                    .map { DeviceSummary(it.sessionId, it.deviceName, it.kind, it.createdAt, it.lastSeenAt, it.current) }
                    .sortedWith(compareByDescending<DeviceSummary> { it.isThisDevice }.thenByDescending { it.lastSeenAt }),
            )
            else -> failureOf(runtime.accountKey, result)
        }
    }

    override suspend fun signOutDevice(serverKey: String, sessionId: String): AccountCallResult<Int> = withAccount(serverKey) { runtime ->
        when (val result = runtime.api.revokeSession(sessionId)) {
            is AccountApiResult.Success -> AccountCallResult.Done(result.value.revoked)
            else -> failureOf(runtime.accountKey, result)
        }
    }

    override suspend fun signOutOtherDevices(serverKey: String): AccountCallResult<Int> = withAccount(serverKey) { runtime ->
        when (val result = runtime.api.revokeOtherSessions()) {
            is AccountApiResult.Success -> AccountCallResult.Done(result.value.revoked)
            else -> failureOf(runtime.accountKey, result)
        }
    }

    override suspend fun workspaces(serverKey: String, refresh: Boolean): AccountCallResult<List<WorkspaceEntry>> {
        val location = registry.locate(serverKey) ?: return AccountCallResult.Refused("notFound")
        // Offline (or an old server): the registry's list; a session that ended answers the signed-out state.
        if (refresh) (refreshWorkspaces(location.accountKey) as? AccountApiResult.SessionEnded)?.let { return failureOf(location.accountKey, it) }
        return AccountCallResult.Done(entriesOf(location.accountKey))
    }

    override suspend fun createWorkspace(serverKey: String, name: String, organizationId: String?, orgAccess: String?): AccountCallResult<WorkspaceEntry> = withAccount(serverKey) { runtime ->
        when (val result = runtime.api.createWorkspace(name, organizationId, orgAccess)) {
            is AccountApiResult.Success -> {
                storeWorkspaces(runtime.accountKey, listOf(result.value))
                entriesOf(runtime.accountKey).firstOrNull { it.id == result.value.id }?.let { AccountCallResult.Done(it) } ?: AccountCallResult.Unavailable
            }
            else -> failureOf(runtime.accountKey, result)
        }
    }

    override suspend fun joinWorkspace(serverKey: String, workspaceId: String): AccountCallResult<WorkspaceEntry> = withAccount(serverKey) { runtime ->
        when (val result = runtime.api.joinWorkspace(workspaceId)) {
            is AccountApiResult.Success -> {
                // The directory changes too (the workspace leaves "Browse"): fetch the whole list again.
                if (refreshWorkspaces(runtime.accountKey) !is AccountApiResult.Success) storeWorkspaces(runtime.accountKey, listOf(result.value))
                entriesOf(runtime.accountKey).firstOrNull { it.id == workspaceId }?.let { AccountCallResult.Done(it) } ?: AccountCallResult.Unavailable
            }
            else -> failureOf(runtime.accountKey, result)
        }
    }

    /**
     * The palette's invite commands for [accountKey] (guest-accounts.md §13 item 4), from the stored `/me` and
     * organizations: none for a guest account; "People: Invite someone" only for an Owner or Admin of an organization
     * with an admin area (its People page with Invite someone open).
     */
    fun inviteCommands(accountKey: String): io.hiki.app.sharing.InviteCommands? {
        val location = registry.locate(accountKey) ?: return null
        val account = location.slot.account ?: return null
        if (account.accountType == io.hiki.core.accounts.AccountTypes.GUEST) return null
        val guestReason = if (account.mayInviteGuests) null
        else io.hiki.app.sharing.guestInviteRefusalText(account.guestInviteRefusal, account.guestsPerMember) ?: "You can't invite guests"
        val administers = hasAccounts(location.server) && location.slot.organizations.any { it.administers && it.adminUrl != null }
        return io.hiki.app.sharing.InviteCommands(
            guestInviteDisabledReason = guestReason,
            peopleInviteUrl = if (administers) location.server.origin + PEOPLE_INVITE_PATH else null,
            peopleInviteDisabledReason = io.hiki.app.sharing.guestInviteRefusalText(account.peopleInviteRefusal),
        )
    }

    override fun organizationAdminUrl(serverKey: String, organizationId: String): String? {
        val location = registry.locate(serverKey) ?: return null
        if (!hasAccounts(location.server)) return null
        val organization = location.slot.organizations.firstOrNull { it.id == organizationId && it.administers } ?: return null
        // Before M9.1 the organization scope (`/admin/o/{id}`); since, a page of the one admin area: any `/admin` path.
        val path = organization.adminUrl?.takeIf { (it == "/admin" || it.startsWith("/admin/")) && "//" !in it } ?: return null
        return location.server.origin + path
    }

    override fun organizationAddressesUrl(serverKey: String, organizationId: String): String? {
        organizationAdminUrl(serverKey, organizationId) ?: return null
        val location = registry.locate(serverKey) ?: return null
        return location.server.origin + io.hiki.core.publish.PublishApi.ORGANIZATION_ADDRESSES_PATH
    }

    override suspend fun renameWorkspace(serverKey: String, workspaceId: String, name: String): AccountCallResult<WorkspaceEntry> = withWorkspaceApi(serverKey) { runtime ->
        when (val result = runtime.api.renameWorkspace(workspaceId, name)) {
            is AccountApiResult.Success -> {
                storeMetadata(runtime.accountKey, result.value)
                entriesOf(runtime.accountKey).firstOrNull { it.id == workspaceId }?.let { AccountCallResult.Done(it) } ?: AccountCallResult.Unavailable
            }
            else -> failureOf(runtime.accountKey, result)
        }
    }

    private fun publishPath(workspaceId: String): String = io.hiki.core.publish.PublishApi.workspacePath(workspaceId.encodeURLPathPart())

    override suspend fun publishingSetting(accountKey: String, workspaceId: String): AccountCallResult<PublishingSetting> = withAccount(accountKey) { runtime ->
        when (val result = runtime.api.getJson(publishPath(workspaceId), io.hiki.core.publish.PublishStateResponse.serializer())) {
            is AccountApiResult.Success -> {
                val availability = result.value.availability
                val overruledBy = availability.takeIf {
                    it == io.hiki.core.publish.PublishAvailabilities.SERVER_OFF || it == io.hiki.core.publish.PublishAvailabilities.ORGANIZATION_OFF
                }
                AccountCallResult.Done(PublishingSetting(result.value.workspaceAllowed, overruledBy))
            }
            else -> failureOf(runtime.accountKey, result)
        }
    }

    override suspend fun setPublishingAllowed(accountKey: String, workspaceId: String, allowed: Boolean): AccountCallResult<Unit> = withAccount(accountKey) { runtime ->
        val result = runtime.api.sendJson(
            HttpMethod.Put, "${publishPath(workspaceId)}/settings",
            io.hiki.core.publish.PublishSettingsBody.serializer(), io.hiki.core.publish.PublishSettingsBody(allowed),
            kotlinx.serialization.json.JsonObject.serializer(), emptyBodyAllowed = true,
        )
        when (result) {
            is AccountApiResult.Success -> AccountCallResult.Done(Unit)
            else -> failureOf(runtime.accountKey, result)
        }
    }

    override suspend fun openAccount(accountKey: String): WorkspaceOpening? {
        val location = registry.locate(accountKey) ?: return null
        val shown = location.slot.workspaces.filter { !it.hidden }
        val workspace = shown.firstOrNull { it.id == location.slot.lastOpenedWorkspaceId } ?: shown.firstOrNull() ?: return null
        return open(location, workspace)
    }

    override suspend fun openWorkspace(serverKey: String, workspaceId: String): WorkspaceOpening? {
        val location = registry.locate(serverKey) ?: return null
        val workspace = location.slot.workspaces.firstOrNull { it.id == workspaceId } ?: return null
        return open(location, workspace)
    }

    override suspend fun discardLostWorkspace(event: WorkspaceLostEvent): Boolean {
        workspaceHost?.release(event.databaseName)
        val deleted = databaseFiles.delete(event.databaseName)
        val location = registry.locate(event.accountKey)
        registry.updateSlot(event.accountKey) { slot ->
            slot.copy(
                workspaces = slot.workspaces.filter { it.id != event.workspaceId },
                lastOpenedWorkspaceId = slot.lastOpenedWorkspaceId?.takeIf { it != event.workspaceId },
            )
        }
        if (mutableCurrent.value?.databaseName == event.databaseName) {
            mutableCurrent.value = null
            mutableOverview.value = null
            publish()
            val next = location?.let { registry.locate(it.accountKey) }?.slot?.workspaces?.firstOrNull { !it.hidden }
            if (next != null) openWorkspace(event.accountKey, next.id)
        }
        return deleted
    }

    // ---------------------------------------------------------------------------------------------------------
    // Consent (ui-groups.md §5): Hide, Show, Got it, Shared with me.

    private val mutableConsentChanges = MutableSharedFlow<String>(extraBufferCapacity = 16)
    override val consentChanges: SharedFlow<String> = mutableConsentChanges.asSharedFlow()

    private fun hiddenPath(workspaceId: String): String =
        "${io.hiki.core.sync.SyncApi.PREFIX}/me/hidden/workspaces/${workspaceId.encodeURLPathPart()}"

    override suspend fun hideWorkspace(accountKey: String, workspaceId: String): AccountCallResult<HiddenWorkspaceOutcome> = withAccount(accountKey) { runtime ->
        val result = runtime.api.sendJson<Unit, io.hiki.core.accounts.HiddenResponse>(
            HttpMethod.Put, hiddenPath(workspaceId), null, null, io.hiki.core.accounts.HiddenResponse.serializer(),
        )
        when (result) {
            is AccountApiResult.Success -> {
                val location = registry.locate(runtime.accountKey) ?: return@withAccount AccountCallResult.Unavailable
                val workspace = location.slot.workspaces.firstOrNull { it.id == workspaceId }
                val deleted = applyHidden(runtime.accountKey, workspaceId, purgeIfOpen = true)
                refreshWorkspaces(runtime.accountKey)
                AccountCallResult.Done(HiddenWorkspaceOutcome(workspace?.name ?: "The workspace", workspace?.organizationName, deleted))
            }
            else -> failureOf(runtime.accountKey, result)
        }
    }

    override suspend fun showWorkspace(accountKey: String, workspaceId: String): AccountCallResult<Unit> = withAccount(accountKey) { runtime ->
        val result = runtime.api.sendJson<Unit, io.hiki.core.accounts.HiddenResponse>(
            HttpMethod.Delete, hiddenPath(workspaceId), null, null, io.hiki.core.accounts.HiddenResponse.serializer(),
        )
        when (result) {
            is AccountApiResult.Success -> {
                registry.updateSlot(runtime.accountKey) { slot ->
                    slot.copy(workspaces = slot.workspaces.map { if (it.id == workspaceId) it.copy(hidden = false, hiddenAt = null) else it })
                }
                refreshWorkspaces(runtime.accountKey)
                AccountCallResult.Done(Unit)
            }
            else -> failureOf(runtime.accountKey, result)
        }
    }

    override suspend fun acknowledgeNewWorkspace(accountKey: String, workspaceId: String) {
        val location = registry.locate(accountKey) ?: return
        registry.updateSlot(location.accountKey) { slot ->
            slot.copy(workspaces = slot.workspaces.map { if (it.id == workspaceId) it.copy(isNew = false, noticePending = false) else it })
        }
        markSeen(location.accountKey, workspaceId)
    }

    /** `POST /api/v1/me/seen/workspaces/{id}` (opening a New workspace, Got it); failures are ignored (it stays New). */
    private suspend fun markSeen(accountKey: String, workspaceId: String) {
        val location = registry.locate(accountKey) ?: return
        if (!hasAccounts(location.server)) return
        val runtime = runtime(location.accountKey) ?: return
        runtime.api.sendJson<Unit, kotlinx.serialization.json.JsonObject>(
            HttpMethod.Post, "${io.hiki.core.sync.SyncApi.PREFIX}/me/seen/workspaces/${workspaceId.encodeURLPathPart()}",
            null, null, kotlinx.serialization.json.JsonObject.serializer(),
        )
    }

    override suspend fun keptLinks(accountKey: String): AccountCallResult<List<io.hiki.core.accounts.KeptLinkSummary>> {
        val location = registry.locate(accountKey) ?: return AccountCallResult.Refused("notFound")
        if (!hasAccounts(location.server)) return AccountCallResult.Done(emptyList())
        return withAccount(accountKey) { runtime ->
            when (val result = runtime.api.getJson("${io.hiki.core.sync.SyncApi.PREFIX}/shared-with-me", io.hiki.core.accounts.SharedWithMeResponse.serializer())) {
                is AccountApiResult.Success -> AccountCallResult.Done(result.value.links)
                else -> failureOf(runtime.accountKey, result)
            }
        }
    }

    override fun inbox(accountKey: String): io.hiki.app.inbox.InboxRepository? {
        val location = registry.locate(accountKey) ?: return null
        if (!hasAccounts(location.server) || location.slot.signedOut != null || location.slot.account == null) return null
        inboxes.value[location.accountKey]?.let { return it }
        val accountKeyOfInbox = location.accountKey
        // `@` suggestions: the members of the account's member workspaces (the existing members API, cached).
        val people = io.hiki.app.inbox.InboxPeopleDirectory(
            workspaceIds = { entriesOf(accountKeyOfInbox).filter { !it.isGuest }.map { it.id } },
            members = { workspaceId ->
                (members(accountKeyOfInbox, workspaceId) as? AccountCallResult.Done)?.value?.members
                    ?.map { member -> io.hiki.app.inbox.DirectoryMember(member.userId, member.name, member.username) }
            },
            selfUserId = { registry.locate(accountKeyOfInbox)?.slot?.account?.userId },
            nowMillis = { clock.now().toEpochMilliseconds() },
        )
        val created = io.hiki.app.inbox.HttpInboxRepository(location.accountKey, inboxRemote(location.accountKey), inboxStore, scope, clock, directory = people::people)
        val winner = inboxes.updateAndGet { current -> if (location.accountKey in current) current else current + (location.accountKey to created) }.getValue(location.accountKey)
        if (winner === created) created.start()
        return winner
    }

    private fun inboxOrNull(accountKey: String): io.hiki.app.inbox.HttpInboxRepository? = inboxes.value[accountKey]

    override fun reminders(accountKey: String): io.hiki.app.reminders.RemindersRemote? {
        val location = registry.locate(accountKey) ?: return null
        if (!hasAccounts(location.server) || location.slot.signedOut != null || location.slot.account == null) return null
        val key = location.accountKey
        return object : io.hiki.app.reminders.RemindersRemote {
            override suspend fun list(): io.hiki.core.reminders.RemindersResponse? =
                (withAccount(key) { runtime -> resultOf(runtime, runtime.api.getJson(io.hiki.core.reminders.RemindersApi.PATH, io.hiki.core.reminders.RemindersResponse.serializer())) } as? AccountCallResult.Done)?.value

            override suspend fun snooze(id: String, until: Long): io.hiki.core.reminders.ReminderItem? = (withAccount(key) { runtime ->
                resultOf(runtime, runtime.api.sendJson(HttpMethod.Post, io.hiki.core.reminders.RemindersApi.SNOOZE_PATH, io.hiki.core.reminders.ReminderSnoozeRequest.serializer(), io.hiki.core.reminders.ReminderSnoozeRequest(id, until), io.hiki.core.reminders.ReminderItem.serializer()))
            } as? AccountCallResult.Done)?.value

            override suspend fun done(id: String): io.hiki.core.reminders.ReminderItem? = (withAccount(key) { runtime ->
                resultOf(runtime, runtime.api.sendJson(HttpMethod.Post, io.hiki.core.reminders.RemindersApi.DONE_PATH, io.hiki.core.reminders.ReminderIdRequest.serializer(), io.hiki.core.reminders.ReminderIdRequest(id), io.hiki.core.reminders.ReminderItem.serializer()))
            } as? AccountCallResult.Done)?.value

            override suspend fun undone(id: String): io.hiki.core.reminders.ReminderItem? = (withAccount(key) { runtime ->
                resultOf(runtime, runtime.api.sendJson(HttpMethod.Post, io.hiki.core.reminders.RemindersApi.UNDONE_PATH, io.hiki.core.reminders.ReminderIdRequest.serializer(), io.hiki.core.reminders.ReminderIdRequest(id), io.hiki.core.reminders.ReminderItem.serializer()))
            } as? AccountCallResult.Done)?.value

            override suspend fun setValueReminder(request: io.hiki.core.reminders.ValueReminderRequest): io.hiki.core.reminders.ValueReminderResponse? = (withAccount(key) { runtime ->
                resultOf(runtime, runtime.api.sendJson(HttpMethod.Post, io.hiki.core.reminders.RemindersApi.VALUE_PATH, io.hiki.core.reminders.ValueReminderRequest.serializer(), request, io.hiki.core.reminders.ValueReminderResponse.serializer()))
            } as? AccountCallResult.Done)?.value

            override suspend fun checkAction(request: io.hiki.core.checks.CheckActionRequest): Boolean = withAccount(key) { runtime ->
                resultOf(runtime, runtime.api.sendJson(HttpMethod.Post, io.hiki.core.checks.ChecksApi.ACTION_PATH, io.hiki.core.checks.CheckActionRequest.serializer(), request, kotlinx.serialization.json.JsonElement.serializer()))
            } is AccountCallResult.Done

            private suspend fun <Value> resultOf(runtime: AccountRuntime, result: AccountApiResult<Value>): AccountCallResult<Value> = when (result) {
                is AccountApiResult.Success -> AccountCallResult.Done(result.value)
                else -> failureOf(runtime.accountKey, result)
            }
        }
    }

    /** Sign-out (any kind): the account's inbox leaves this device (notifications-api.md §8). */
    private fun forgetInbox(accountKey: String) {
        var repository: io.hiki.app.inbox.HttpInboxRepository? = null
        inboxes.update { current ->
            repository = current[accountKey]
            current - accountKey
        }
        repository?.forget() ?: inboxStore.clear(accountKey)
    }

    /** The Inbox's endpoints over the account's authenticated client. */
    private fun inboxRemote(accountKey: String): io.hiki.app.inbox.InboxRemote = object : io.hiki.app.inbox.InboxRemote {
        override suspend fun delta(since: Long, accessHash: String?): io.hiki.app.inbox.InboxAnswer<io.hiki.core.notifications.InboxDelta> {
            val path = io.hiki.core.notifications.InboxApi.PATH + "?since=$since" + (accessHash?.let { "&accessHash=${it.encodeURLParameter()}" } ?: "")
            return answerOf(withAccount(accountKey) { runtime -> callResultOf(runtime, runtime.api.getJson(path, io.hiki.core.notifications.InboxDelta.serializer())) })
        }

        override suspend fun query(query: String): io.hiki.app.inbox.InboxAnswer<io.hiki.core.notifications.InboxQueryPage> {
            val path = io.hiki.core.notifications.InboxApi.QUERY_PATH + (if (query.isEmpty()) "" else "?$query")
            return answerOf(withAccount(accountKey) { runtime -> callResultOf(runtime, runtime.api.getJson(path, io.hiki.core.notifications.InboxQueryPage.serializer())) })
        }

        override suspend fun send(action: io.hiki.app.inbox.PendingInboxAction): io.hiki.app.inbox.InboxAnswer<Unit> {
            val answer = withAccount(accountKey) { runtime ->
                val result = when {
                    action.read != null -> runtime.api.sendJson(HttpMethod.Post, action.path, io.hiki.core.notifications.InboxReadRequest.serializer(), action.read, kotlinx.serialization.json.JsonElement.serializer())
                    action.ids != null -> runtime.api.sendJson(HttpMethod.Post, action.path, io.hiki.core.notifications.InboxIdsRequest.serializer(), action.ids, kotlinx.serialization.json.JsonElement.serializer())
                    action.follow != null -> runtime.api.sendJson(HttpMethod.Post, action.path, io.hiki.core.notifications.PageFollowRequest.serializer(), action.follow, kotlinx.serialization.json.JsonElement.serializer())
                    action.mute != null -> runtime.api.sendJson(HttpMethod.Post, action.path, io.hiki.core.notifications.ThreadMuteRequest.serializer(), action.mute, kotlinx.serialization.json.JsonElement.serializer())
                    else -> return@withAccount AccountCallResult.Refused("invalidBody")
                }
                callResultOf(runtime, result)
            }
            return when (answer) {
                is AccountCallResult.Done -> io.hiki.app.inbox.InboxAnswer.Done(Unit)
                is AccountCallResult.Refused -> io.hiki.app.inbox.InboxAnswer.Refused
                else -> io.hiki.app.inbox.InboxAnswer.Unavailable
            }
        }

        private suspend fun <Value> callResultOf(runtime: AccountRuntime, result: AccountApiResult<Value>): AccountCallResult<Value> = when (result) {
            is AccountApiResult.Success -> AccountCallResult.Done(result.value)
            else -> failureOf(runtime.accountKey, result)
        }

        private fun <Value> answerOf(result: AccountCallResult<Value>): io.hiki.app.inbox.InboxAnswer<Value> = when (result) {
            is AccountCallResult.Done -> io.hiki.app.inbox.InboxAnswer.Done(result.value)
            is AccountCallResult.Refused -> io.hiki.app.inbox.InboxAnswer.Refused
            else -> io.hiki.app.inbox.InboxAnswer.Unavailable
        }
    }

    override suspend fun preferences(accountKey: String): AccountCallResult<io.hiki.core.accounts.PreferencesResponse> = withAccount(accountKey) { runtime ->
        when (val result = runtime.api.getJson(io.hiki.core.accounts.AccountPreferences.PATH, io.hiki.core.accounts.PreferencesResponse.serializer())) {
            is AccountApiResult.Success -> AccountCallResult.Done(result.value)
            else -> failureOf(runtime.accountKey, result)
        }
    }

    override suspend fun changePreferences(
        accountKey: String,
        patch: io.hiki.core.accounts.PreferencesPatch,
    ): AccountCallResult<io.hiki.core.accounts.PreferencesResponse> = withAccount(accountKey) { runtime ->
        val result = runtime.api.sendJson(
            HttpMethod.Patch, io.hiki.core.accounts.AccountPreferences.PATH,
            io.hiki.core.accounts.PreferencesPatch.serializer(), patch, io.hiki.core.accounts.PreferencesResponse.serializer(),
        )
        when (result) {
            is AccountApiResult.Success -> AccountCallResult.Done(result.value)
            else -> failureOf(runtime.accountKey, result)
        }
    }

    override suspend fun spelling(accountKey: String): AccountCallResult<io.hiki.core.accounts.SpellingResponse> = withAccount(accountKey) { runtime ->
        when (val result = runtime.api.getJson(io.hiki.core.accounts.SpellingAccountData.PATH, io.hiki.core.accounts.SpellingResponse.serializer())) {
            is AccountApiResult.Success -> AccountCallResult.Done(result.value)
            else -> failureOf(runtime.accountKey, result)
        }
    }

    override suspend fun changeSpelling(
        accountKey: String,
        patch: io.hiki.core.accounts.SpellingPatch,
    ): AccountCallResult<io.hiki.core.accounts.SpellingResponse> = withAccount(accountKey) { runtime ->
        val result = runtime.api.sendJson(
            HttpMethod.Patch, io.hiki.core.accounts.SpellingAccountData.PATH,
            io.hiki.core.accounts.SpellingPatch.serializer(), patch, io.hiki.core.accounts.SpellingResponse.serializer(),
        )
        when (result) {
            is AccountApiResult.Success -> AccountCallResult.Done(result.value)
            else -> failureOf(runtime.accountKey, result)
        }
    }

    override suspend fun forgetKeptLink(accountKey: String, linkId: String): AccountCallResult<Unit> = withAccount(accountKey) { runtime ->
        val linkSessions = io.hiki.app.sharing.HttpLinkSessionBackend(runtime.api, null)
        when (val call = linkSessions.forgetKeptLink(linkId)) {
            is io.hiki.app.sharing.ShareCall.Ok -> AccountCallResult.Done(Unit)
            io.hiki.app.sharing.ShareCall.Offline -> AccountCallResult.Unavailable
            else -> AccountCallResult.Refused((call as? io.hiki.app.sharing.ShareCall.Refused)?.error ?: "notPossible")
        }
    }

    /**
     * Records [workspaceId] as hidden for [accountKey] on this device. When it is the open workspace ([purgeIfOpen]):
     * opens the next shown workspace and deletes the local copy (the user exported unsynced changes first, or another
     * device hid it and this one had none waiting). A workspace that isn't open keeps its database, unlisted and unsynced:
     * this device can't see its outbox, and Show syncs it again. Returns whether the copy was deleted.
     */
    private suspend fun applyHidden(accountKey: String, workspaceId: String, purgeIfOpen: Boolean): Boolean {
        val location = registry.locate(accountKey) ?: return false
        val workspace = location.slot.workspaces.firstOrNull { it.id == workspaceId } ?: return false
        val now = clock.now().toEpochMilliseconds()
        registry.updateSlot(location.accountKey) { slot ->
            slot.copy(
                workspaces = slot.workspaces.map { if (it.id == workspaceId) it.copy(hidden = true, hiddenAt = it.hiddenAt ?: now, isNew = false, noticePending = false) else it },
                lastOpenedWorkspaceId = slot.lastOpenedWorkspaceId?.takeIf { it != workspaceId },
            )
        }
        val open = mutableCurrent.value?.databaseName == workspace.databaseName
        if (!open || !purgeIfOpen) {
            publish()
            return false
        }
        // As a lost workspace: the session closes first, then the copy goes, then the next workspace opens.
        workspaceHost?.release(workspace.databaseName)
        val deleted = databaseFiles.delete(workspace.databaseName)
        mutableCurrent.value = null
        mutableOverview.value = null
        publish()
        val next = registry.locate(location.accountKey)?.slot?.workspaces?.firstOrNull { !it.hidden }
        if (next != null) openWorkspace(location.accountKey, next.id)
        return deleted
    }

    /**
     * `{"me":{"hiddenChanged":v}}` for [accountKey] (another device hid or showed something): fetch the list again; the
     * open workspace, if hidden now, closes here too (its copy goes when nothing waits to sync, else it stays unlisted
     * until shown again).
     */
    private suspend fun onHiddenChanged(accountKey: String) {
        val before = registry.locate(accountKey)?.slot?.workspaces?.filter { it.hidden }?.mapTo(HashSet()) { it.id }.orEmpty()
        refreshWorkspaces(accountKey)
        val location = registry.locate(accountKey) ?: return
        val openDatabase = mutableCurrent.value?.databaseName
        val openNowHidden = location.slot.workspaces.firstOrNull { it.hidden && it.databaseName == openDatabase && it.id !in before }
        if (openNowHidden != null) {
            val waiting = when (val overview = mutableOverview.value) {
                is SyncOverview.Syncing -> overview.pendingChanges
                is SyncOverview.Offline -> overview.pendingChanges
                is SyncOverview.WorkspaceFull -> overview.pendingChanges
                is SyncOverview.NeedsAttention -> overview.pendingChanges + overview.unsavedChanges
                else -> 0
            }
            applyHidden(location.accountKey, openNowHidden.id, purgeIfOpen = waiting == 0)
            if (waiting > 0) {
                // Kept (unsynced, unlisted) so nothing is lost; open another workspace.
                mutableCurrent.value = null
                mutableOverview.value = null
                publish()
                registry.locate(location.accountKey)?.slot?.workspaces?.firstOrNull { !it.hidden }?.let { openWorkspace(location.accountKey, it.id) }
            }
        }
        mutableConsentChanges.emit(location.accountKey)
    }

    override fun browserPageUrl(serverKey: String, page: AccountPage): String? {
        val location = registry.locate(serverKey) ?: return null
        if (!hasAccounts(location.server)) return null
        if ((page == AccountPage.Administration || page == AccountPage.AdminStorage) && location.slot.account?.serverRole != SERVER_ROLE_ADMIN) return null
        return location.server.origin + page.path
    }

    // ---------------------------------------------------------------------------------------------------------
    // Internals.

    /**
     * Security review S1 follow-up: the database of [workspace], unless it belongs to another user (its first sync
     * recorded who, `SyncStorage.ownerUserId`), as a copy a removed account left behind under a reused name could. Then
     * it is left alone (not deleted) and the workspace gets a fresh database name instead.
     */
    private suspend fun ownDatabaseOf(location: AccountLocation, workspace: RegisteredWorkspace): RegisteredWorkspace {
        val expected = location.slot.account?.userId ?: return workspace
        // The platform checks on the opened database instead (the web: nothing else can be read while one is open).
        if (databaseFiles.ownerCheckedOnOpen) return workspace
        // Already open for this account (its own session holds the file).
        if (mutableCurrent.value?.let { it.databaseName == workspace.databaseName && it.accountKey == location.accountKey } == true) return workspace
        val owner = try {
            if (!databaseFiles.exists(workspace.databaseName)) return workspace
            databaseFiles.storedOwnerUserId(workspace.databaseName)
        } catch (cancellation: kotlinx.coroutines.CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            null
        }
        if (owner == null || owner == expected) return workspace
        return withFreshDatabase(location, workspace)
    }

    /** Registers a fresh database name for [workspace] of [location]'s account; the other user's file is kept. */
    private fun withFreshDatabase(location: AccountLocation, workspace: RegisteredWorkspace): RegisteredWorkspace {
        val fresh = ClientDatabaseNames.of(location.serverKey, "${location.accountKey}_${newServerKey().take(8)}", workspace.id)
        println("Hiki: ${workspace.databaseName} belongs to another user; this account opens $fresh instead (the old file is kept)")
        val moved = workspace.copy(databaseName = fresh)
        registry.updateSlot(location.accountKey) { slot ->
            slot.copy(workspaces = slot.workspaces.map { if (it.id == workspace.id && it.databaseName == workspace.databaseName) moved else it })
        }
        return moved
    }

    /**
     * The owner check of [ownDatabaseOf] on a database the platform has just opened, before any session uses it
     * ([ClientDatabaseFiles.ownerCheckedOnOpen], the web): [storedOwner] is what the opened database recorded
     * (`SyncStorage.ownerUserId`). Null: it's [opening]'s account's (or unrecorded), use it. Otherwise the database is
     * another user's: it is left alone, a fresh database name is registered for the workspace and returned; the caller
     * closes what it opened and opens the workspace again ([openWorkspace]), which then names the fresh database.
     */
    suspend fun relocateForeignDatabase(opening: WorkspaceOpening, storedOwner: String?): String? {
        if (storedOwner == null) return null
        val location = registry.locate(opening.accountKey) ?: return null
        val expected = location.slot.account?.userId ?: return null
        if (storedOwner == expected) return null
        val workspace = location.slot.workspaces.firstOrNull { it.databaseName == opening.databaseName } ?: return null
        return withFreshDatabase(location, workspace).databaseName
    }

    private suspend fun open(location: AccountLocation, requested: RegisteredWorkspace): WorkspaceOpening {
        val workspace = ownDatabaseOf(location, requested)
        val server = location.server
        val accountKey = location.accountKey
        val runtime = runtime(accountKey)
        val workspaceId = workspace.id.takeIf { it != UNSYNCED_WORKSPACE_ID }
        // The cookie belongs to one user: a web account that is signed out (another user's cookie, or none) never syncs
        // with it; its pages stay editable here and sync after that user signs in again (a new page load).
        val cookieNotTheirs = server.kind == ServerKinds.WEB && server.mode == ServerHealth.MODE_HOSTED && location.slot.signedOut != null
        // The pre-account placeholder on a server with workspace paths only (hosted): it has no workspace there, so it
        // never syncs (the single-workspace paths answer 404) and its content is never uploaded anywhere by itself.
        val placeholderOnHosted = workspaceId == null && usesWorkspacePaths(server)
        val target = runtime?.credentials?.takeIf { !cookieNotTheirs && !placeholderOnHosted }?.let { credentials ->
            SyncTarget(
                baseUrl = server.origin,
                credentials = credentials,
                signInUrl = if (server.kind == ServerKinds.WEB) WEB_SIGN_IN_PATH else null,
                // Hosted servers have only the workspace paths; local mode keeps its single-workspace paths (and with
                // them the "Use the server's workspace?" check after a server reset).
                workspaceId = workspaceId?.takeIf { usesWorkspacePaths(server) },
                socketHub = runtime.hub,
                observer = observerFor(accountKey, workspace),
                ownerUserId = location.slot.account?.userId,
                // The desktop's own server is this build: it has every feature (no `/health` round trip needed).
                knownFeatures = if (server.kind == ServerKinds.EMBEDDED) io.hiki.core.sync.ServerFeatures.ALL.toSet() else null,
            )
        }
        val opening = WorkspaceOpening(server.serverKey, workspaceId, workspace.name, workspace.databaseName, target, accountKey)
        // Opening a New workspace takes its New mark away (ui-groups.md §5.1); its banner waits for Hide or Got it.
        val wasNew = workspace.isNew
        registry.update { state ->
            state.copy(
                lastOpenedServerKey = server.serverKey,
                lastOpenedAccountKey = accountKey,
                servers = state.servers.map { candidate ->
                    if (candidate.serverKey != server.serverKey) {
                        candidate
                    } else {
                        candidate.copy(slots = candidate.slots.map { slot ->
                            if (slot.accountKey != accountKey) {
                                slot
                            } else {
                                slot.copy(
                                    lastOpenedWorkspaceId = workspace.id,
                                    workspaces = if (wasNew) slot.workspaces.map { if (it.id == workspace.id) it.copy(isNew = false, noticePending = true) else it } else slot.workspaces,
                                )
                            }
                        })
                    }
                },
            )
        }
        if (wasNew && workspaceId != null) scope.launch { markSeen(accountKey, workspaceId) }
        mutableOverview.value = null
        mutableCurrent.value = opening
        publish()
        // The header's and footer's name, organization and icon (`GET /w/{id}`; local-mode servers answer it for their
        // one workspace too, so a name or icon changed from another device shows here).
        if (workspaceId != null && runtime != null && target != null) {
            scope.launch {
                (runtime.api.workspace(workspaceId) as? AccountApiResult.Success)?.let { storeMetadata(accountKey, it.value) }
            }
        }
        return opening
    }

    private fun usesWorkspacePaths(server: RegisteredServer): Boolean =
        server.kind == ServerKinds.HOSTED || (server.kind == ServerKinds.WEB && server.mode == ServerHealth.MODE_HOSTED)

    /** Servers whose accounts sign in and out: hosted ones (tokens) and the web app's hosted home server (cookie). */
    private fun hasAccounts(server: RegisteredServer): Boolean =
        server.kind == ServerKinds.HOSTED || (server.kind == ServerKinds.WEB && server.mode == ServerHealth.MODE_HOSTED)

    /** True if a 401 for [runtime] means its account's session ended (not a wrong local-mode token). */
    private fun hasSession(runtime: AccountRuntime): Boolean = runtime.tokens != null || runtime.kind == ServerKinds.WEB

    /** Hears the workspace's sync: session ended → signed out; 404 → workspace lost; keeps its resume for sign-in. */
    private fun observerFor(accountKey: String, workspace: RegisteredWorkspace): SyncObserver = object : SyncObserver {
        private val resumerKey = workspace.databaseName

        override fun onStarted(resume: () -> Unit) {
            scope.launch { runtime(accountKey)?.resumers?.put(resumerKey, resume) }
        }

        override fun onStopped() {
            scope.launch { runtime(accountKey)?.resumers?.remove(resumerKey) }
        }

        override fun onOverview(overview: SyncOverview) {
            if (mutableCurrent.value?.databaseName != workspace.databaseName) return
            mutableOverview.value = overview
            publish()
        }

        override fun onBlocked(reason: BlockedReason, changes: LocalChanges) {
            scope.launch {
                when (reason) {
                    is BlockedReason.SessionEnded -> markSignedOut(accountKey, SessionEnd(reason.reason, reason.endedAt, reason.endedByDevice))
                    is BlockedReason.WorkspaceLost -> purgeLostWorkspace(accountKey, workspace, reason.workspaceId, changes)
                    else -> Unit
                }
            }
        }
    }

    /**
     * The workspace is gone for this account (a sync's 404, also right after the socket's workspace `lost`): copies the
     * unsynced changes out, deletes the local database at once (the client never keeps or shows what it can no longer
     * view; the session on it is closed first), opens another workspace and raises [lostWorkspaceNotice].
     */
    private suspend fun purgeLostWorkspace(accountKey: String, workspace: RegisteredWorkspace, workspaceId: String, changes: LocalChanges) {
        val location = registry.locate(accountKey) ?: return
        if (location.slot.workspaces.none { it.databaseName == workspace.databaseName }) return
        val unsaved = changes.unsyncedCount()
        val markdown = if (unsaved > 0) changes.markdown() else ""
        val event = WorkspaceLostEvent(
            location.serverKey, workspaceId, workspace.name, workspace.databaseName, unsaved,
            accountKey = accountKey, exportChanges = { markdown },
        )
        val wasOpen = mutableCurrent.value?.databaseName == workspace.databaseName
        val next = location.slot.workspaces.firstOrNull { it.id != workspaceId && !it.hidden }
        mutableLostWorkspaceNotice.value = LostWorkspaceNotice(
            workspaceId = workspaceId,
            workspaceName = workspace.name,
            unsavedChanges = unsaved,
            changesMarkdown = markdown,
            nextWorkspaceName = next?.name?.takeIf { wasOpen },
            wasOpen = wasOpen,
        )
        discardLostWorkspace(event)
        mutableWorkspaceLost.emit(event)
    }

    /**
     * Workspaces that left the account's list while another one is open (coordinator decision, 2026-11-17): each is
     * confirmed gone (`GET /w/{id}` answers 404, not just a hiccup), its unsynced changes are copied out where the
     * platform can read a closed database ([ClientDatabaseFiles.unsyncedChanges]), and its local copy is deleted at
     * once; [lostWorkspaceNotice] then carries `wasOpen = false`, which the shell shows as a snackbar, not the pane.
     */
    private suspend fun purgeLostInBackground(runtime: AccountRuntime, unlisted: List<RegisteredWorkspace>) {
        for (workspace in unlisted) {
            // The pre-account placeholder has no workspace on the server by definition; any other is confirmed gone.
            if (workspace.id != UNSYNCED_WORKSPACE_ID) {
                val answer = runtime.api.workspace(workspace.id)
                if (answer !is AccountApiResult.Refused || answer.status != 404) continue
            }
            if (mutableCurrent.value?.databaseName == workspace.databaseName) continue
            workspaceHost?.release(workspace.databaseName)
            val unsynced = databaseFiles.unsyncedChanges(workspace.databaseName)
            val changes = object : LocalChanges {
                override suspend fun unsyncedCount(): Int = unsynced?.first ?: 0

                override suspend fun markdown(): String = unsynced?.second.orEmpty()
            }
            purgeLostWorkspace(runtime.accountKey, workspace, workspace.id, changes)
        }
    }

    private suspend fun runtime(key: String): AccountRuntime? = runtimeMutex.withLock {
        val location = registry.locate(key) ?: return@withLock null
        val accountKey = location.accountKey
        runtimes[accountKey]?.let { return@withLock it }
        val server = location.server
        val tokens = if (server.kind == ServerKinds.HOSTED) {
            val unauthenticated = apiFactory(server.origin, null)
            AppSessionTokens(
                rotate = unauthenticated::rotate,
                persistence = tokenStore.persistenceFor(accountKey),
                initial = tokenStore.read(accountKey),
                clock = clock,
            )
        } else {
            null
        }
        val credentials: SyncCredentials? = when (server.kind) {
            ServerKinds.HOSTED -> SyncCredentials.AppSession(tokens!!)
            // Pinned to the account's user (G-W1): if the browser's cookie becomes another user's, the server refuses.
            ServerKinds.WEB -> SyncCredentials.BrowserSession(expectedUserId = location.slot.account?.userId)
            else -> localCredentials[accountKey] ?: server.primarySlot?.accountKey?.let(localCredentials::get)
        }
        val hub = credentials?.let { SyncSocketHub(connectorFactory(server.origin, it), scope) }
        val runtime = AccountRuntime(server.serverKey, accountKey, server.origin, server.kind, credentials, apiFactory(server.origin, credentials), tokens, hub)
        runtimes[accountKey] = runtime
        if (tokens != null) {
            scope.launch {
                tokens.state.collect { state -> if (state is AppSessionState.SignedOut && state.ended != null) markSignedOut(accountKey, state.ended!!) }
            }
        }
        if (hub != null) {
            // Each (re)connect of the open account's socket: the list again, for workspaces added while it was down (the
            // server nudges no workspace it doesn't know this socket wants). Throttled by refreshOpenAccountWorkspaces.
            scope.launch {
                hub.connected.collect { connected ->
                    if (connected && mutableCurrent.value?.accountKey == accountKey) refreshOpenAccountWorkspaces()
                }
            }
            scope.launch {
                hub.events.collect { event ->
                    when (event) {
                        // The reason comes with the next request's 401: ask `/me` for it (the token source then signs out).
                        SyncSocketEvent.SessionRevoked -> {
                            val answer = runtime.api.me()
                            when {
                                tokens != null -> if (answer !is AccountApiResult.SessionEnded) tokens.sessionEnded(SessionEnd(reason = null))
                                server.kind == ServerKinds.WEB ->
                                    markSignedOut(accountKey, (answer as? AccountApiResult.SessionEnded)?.let { SessionEnd.of(it.body) } ?: SessionEnd(reason = null))
                                else -> markSignedOut(accountKey, SessionEnd(reason = null))
                            }
                        }
                        // `{"me":{"hiddenChanged":v}}` (ui-groups.md §5.2): another device hid or showed something.
                        is SyncSocketEvent.HiddenChanged -> scope.launch { onHiddenChanged(accountKey) }
                        // `{"me":{"inboxChanged":v}}`: fetch the inbox's delta (notifications-api.md §8).
                        is SyncSocketEvent.InboxChanged -> scope.launch { inboxOrNull(accountKey)?.refresh() }
                        // A lost page or workspace leaves the inbox at once, before any fetch (§8 "faster still").
                        is SyncSocketEvent.AccessChanged -> if (event.lost) scope.launch { inboxOrNull(accountKey)?.dropAccess(event.workspaceId, event.pageId) }
                        else -> Unit
                    }
                }
            }
        }
        runtime
    }

    private suspend fun markSignedOut(accountKey: String, end: SessionEnd) {
        forgetInbox(accountKey)
        registry.updateSlot(accountKey) { slot ->
            // A deliberate "Sign out" here stays one: the server's own notice of that logout (the socket's revocation,
            // a 401 racing it) arrives right after and must not turn it into "signed out from another device".
            val signedOutHere = slot.signedOut?.let { it.reason == null && it.endedAt == null && it.endedByDevice == null } == true
            if (signedOutHere) slot else slot.copy(signedOut = SignedOutRecord(end.reason, end.endedAt, end.endedByDevice, clock.now().toEpochMilliseconds()))
        }
        val location = registry.locate(accountKey) ?: return
        // G-W1 on the web: another account holds this browser's cookie now, so this account's names leave the page and
        // browser storage (its pages stay on this device for its own next sign-in).
        if (end.reason == SessionEndReasons.ANOTHER_ACCOUNT && location.server.kind == ServerKinds.WEB) parkWebAccount(location.accountKey)
        runtimeMutex.withLock { runtimes[location.accountKey] }?.let { runtime ->
            if (runtime.tokens?.state?.value is AppSessionState.SignedIn) runtime.tokens.sessionEnded(end)
        }
    }

    /** Fetches `/workspaces` into the account's registry entry; null if it has no credentials here. */
    private suspend fun refreshWorkspaces(accountKey: String): AccountApiResult<List<WorkspaceSummary>>? =
        refreshDirectory(accountKey)?.map { it.workspaces }

    /** Fetches `/workspaces` whole (M8.6: organizations and the directory too) into the account's registry entry. */
    private suspend fun refreshDirectory(accountKey: String): AccountApiResult<io.hiki.core.accounts.WorkspacesResponse>? {
        val runtime = runtime(accountKey) ?: return null
        if (runtime.credentials == null) return null
        val location = registry.locate(accountKey) ?: return null
        // A web account whose cookie isn't theirs any more must not list the cookie user's workspaces as its own.
        if (location.server.kind == ServerKinds.WEB && location.slot.signedOut != null) return null
        val result = runtime.api.workspaceDirectory()
        when (result) {
            is AccountApiResult.Success -> {
                directoryAnsweredAt.update { it + (runtime.accountKey to TimeSource.Monotonic.markNow()) }
                // On a hosted server the pre-account placeholder is no workspace of the account either: it goes the A21 way.
                val placeholderGone = usesWorkspacePaths(location.server)
                val unlisted = location.slot.workspaces.filter { known ->
                    (known.id != UNSYNCED_WORKSPACE_ID || placeholderGone) && result.value.workspaces.none { it.id == known.id } &&
                        known.databaseName != mutableCurrent.value?.databaseName
                }
                storeWorkspaces(runtime.accountKey, result.value.workspaces)
                storeOrganizations(runtime.accountKey, result.value)
                purgeLostInBackground(runtime, unlisted)
            }
            is AccountApiResult.SessionEnded -> if (hasSession(runtime) && location.slot.account != null) markSignedOut(runtime.accountKey, SessionEnd.of(result.body))
            else -> Unit
        }
        return result
    }

    /**
     * Records [summaries] for the account (keeping each known database name). Workspaces the server no longer lists
     * stay until their own sync answers 404 (A21: the device keeps what it had until it learns otherwise).
     */
    private fun storeWorkspaces(accountKey: String, summaries: List<WorkspaceSummary>) {
        val location = registry.locate(accountKey) ?: return
        val safe = summaries.filter { ClientDatabaseNames.isSafePart(it.id) }
        val serverKind = location.server.kind
        registry.updateSlot(location.accountKey) { slot ->
            // A web account back from parking: its workspaces' database names are the parked ones.
            val parked = slot.parkedWorkspaces.associate { it.id to RegisteredWorkspace(it.id, name = "", relation = WorkspaceRelations.MEMBER, databaseName = it.databaseName) }
            val known = parked + slot.workspaces.associateBy { it.id }
            val updated = safe.map { AccountRegistry.workspaceOf(it, location.serverKey, location.accountKey, known[it.id]) }
            val listed = updated.mapTo(HashSet()) { it.id }
            // On a local-mode server (one workspace), a database that hasn't synced yet is that workspace's database.
            val unsynced = slot.workspaces.firstOrNull { it.id == UNSYNCED_WORKSPACE_ID }
            val adoptUnsynced = unsynced != null && updated.size == 1 && serverKind != ServerKinds.HOSTED && known[updated.single().id] == null
            val workspaces = if (adoptUnsynced) listOf(updated.single().copy(databaseName = unsynced!!.databaseName)) else updated
            val keptUnlisted = slot.workspaces.filter { it.id !in listed && !(adoptUnsynced && it.id == UNSYNCED_WORKSPACE_ID) }
            slot.copy(
                workspaces = workspaces + keptUnlisted,
                lastOpenedWorkspaceId = if (adoptUnsynced && slot.lastOpenedWorkspaceId == UNSYNCED_WORKSPACE_ID) updated.single().id else slot.lastOpenedWorkspaceId,
                parkedWorkspaces = slot.parkedWorkspaces.filter { it.id !in listed },
            )
        }
    }

    /** Records the account's organizations and the organization directory (M8.6), kept for the switcher offline. */
    private fun storeOrganizations(accountKey: String, response: io.hiki.core.accounts.WorkspacesResponse) {
        val organizations = response.organizations.filter { ClientDatabaseNames.isSafePart(it.id) }.map {
            RegisteredOrganization(it.id, it.name, it.myRole, it.canCreateWorkspaces, it.administers, it.adminUrl)
        }
        val directory = (response.joinable + response.listed).filter { ClientDatabaseNames.isSafePart(it.id) && it.organizationId != null }.map {
            DirectoryWorkspace(it.id, it.name, it.organizationId!!, joinable = it.relation == WorkspaceRelations.JOINABLE, orgAccess = it.orgAccess ?: "closed")
        }
        registry.updateSlot(accountKey) { slot -> slot.copy(organizations = organizations, directory = directory) }
    }

    private fun organizationsOf(accountKey: String): List<OrganizationInfo> =
        registry.locate(accountKey)?.slot?.organizations.orEmpty().map { OrganizationInfo(it.id, it.name, it.myRole, it.canCreateWorkspaces, it.administers) }

    private fun directoryOf(accountKey: String): List<DirectoryEntry> {
        val location = registry.locate(accountKey) ?: return emptyList()
        val joined = location.slot.workspaces.filter { it.relation == WorkspaceRelations.MEMBER }.mapTo(HashSet()) { it.id }
        return location.slot.directory.filter { it.id !in joined }.map { DirectoryEntry(location.accountKey, it.id, it.name, it.organizationId, it.joinable) }
    }

    private suspend fun deleteDatabasesOf(accountKey: String): Int {
        val location = registry.locate(accountKey) ?: return 0
        var deleted = 0
        for (databaseName in (location.slot.workspaces.map { it.databaseName } + location.slot.parkedWorkspaces.map { it.databaseName }).distinct()) {
            workspaceHost?.release(databaseName)
            if (databaseFiles.delete(databaseName)) deleted++
        }
        if (mutableCurrent.value?.accountKey == location.accountKey) {
            mutableCurrent.value = null
            mutableOverview.value = null
            publish()
        }
        return deleted
    }

    private suspend fun <Value> withAccount(key: String, call: suspend (AccountRuntime) -> AccountCallResult<Value>): AccountCallResult<Value> {
        val location = registry.locate(key) ?: return AccountCallResult.Refused("notFound")
        if (!hasAccounts(location.server)) return AccountCallResult.NoAccount
        signedOutStateOf(location)?.let { return AccountCallResult.SignedOut(it) }
        val runtime = runtime(location.accountKey) ?: return AccountCallResult.Unavailable
        return call(runtime)
    }

    /**
     * [withAccount] for the workspace's own settings (name, icon), which local-mode servers (the built-in one, a
     * `sync.properties` one, the web app's local server) serve too: there the access token's owner is the workspace's
     * Admin, and the call goes with the server's local credentials (no account, no sign-in).
     */
    private suspend fun <Value> withWorkspaceApi(key: String, call: suspend (AccountRuntime) -> AccountCallResult<Value>): AccountCallResult<Value> {
        val location = registry.locate(key) ?: return AccountCallResult.Refused("notFound")
        if (hasAccounts(location.server)) return withAccount(key, call)
        val runtime = runtime(location.accountKey)?.takeIf { it.credentials != null } ?: return AccountCallResult.NoAccount
        return call(runtime)
    }

    private suspend fun <Value> failureOf(accountKey: String, result: AccountApiResult<*>): AccountCallResult<Value> = when (result) {
        is AccountApiResult.SessionEnded -> if (registry.locate(accountKey)?.server?.let(::hasAccounts) != true) {
            // A local-mode server's 401 is a wrong token, not an ended session: nothing to sign in to again.
            AccountCallResult.Unavailable
        } else {
            markSignedOut(accountKey, SessionEnd.of(result.body))
            registry.locate(accountKey)?.let(::signedOutStateOf)?.let { AccountCallResult.SignedOut(it) } ?: AccountCallResult.Unavailable
        }
        is AccountApiResult.Refused -> AccountCallResult.Refused(result.error, result.reason)
        is AccountApiResult.Unreachable -> AccountCallResult.Unavailable
        is AccountApiResult.Success -> AccountCallResult.Unavailable
    }

    private fun entriesOf(accountKey: String): List<WorkspaceEntry> {
        val location = registry.locate(accountKey) ?: return emptyList()
        val openDatabase = mutableCurrent.value?.databaseName
        return location.slot.workspaces
            .map { workspace ->
                WorkspaceEntry(
                    location.serverKey, workspace.id, workspace.name, isGuest = workspace.relation == WorkspaceRelations.GUEST, role = workspace.role,
                    ownedByMe = workspace.ownedByMe, ownerKind = workspace.ownerKind, isOpen = workspace.databaseName == openDatabase,
                    organizationId = workspace.organizationId, organizationName = workspace.organizationName, iconHash = workspace.iconHash,
                    accountKey = location.accountKey,
                    isNew = workspace.isNew, hidden = workspace.hidden, hiddenAt = workspace.hiddenAt, reachedVia = workspace.reachedVia,
                    noticePending = workspace.noticePending,
                )
            }
            .sortedWith(compareBy<WorkspaceEntry> { it.isGuest }.thenBy { it.name.lowercase() })
    }

    private fun summaries(state: AccountRegistryState): List<ServerSummary> = state.servers.flatMap { server ->
        val host = hostOf(server.origin)
        // Parked web accounts (signed out, names purged) never show as accounts: one stands for the home server only
        // while no other account is there (the sign-in card needs a row), and it names nobody.
        val firstParked = server.slots.firstOrNull { it.isParked }
        val shown = server.slots.filter { slot -> !slot.isParked || (slot == firstParked && server.slots.all { it.isParked }) }
        shown.map { slot ->

            ServerSummary(
                serverKey = server.serverKey,
                kind = kindOf(server.kind),
                origin = server.origin,
                host = host,
                displayName = server.name ?: host,
                account = slot.account?.let(::summaryOf),
                signedOut = signedOutStateOf(AccountLocation(server, slot)),
                workspaceCount = slot.workspaces.size,
                accountKey = slot.accountKey,
            )
        }
    }

    private fun signedOutStateOf(location: AccountLocation): SignedOutState? {
        val record = location.slot.signedOut ?: return null
        val reason = if (record.reason == null && record.endedAt == null && record.endedByDevice == null) SignedOutReason.SignedOutHere else SignedOutReason.of(record.reason)
        val server = location.server
        return SignedOutState(
            server.serverKey, server.name ?: hostOf(server.origin), reason, record.endedAt ?: record.noticedAt, record.endedByDevice,
            location.slot.account?.username, accountKey = location.accountKey,
        )
    }

    /**
     * A new account key for [server]: its own key while no account uses it (the first account) and it was never
     * retired, else a random one. Never a key whose data was removed before ([AccountRegistryState.retiredAccountKeys]).
     */
    private fun newAccountKey(server: RegisteredServer): String {
        val retired = registry.state.value.retiredAccountKeys.toSet()
        if (server.slot(server.serverKey) == null && server.serverKey !in retired) return server.serverKey
        val used = registry.state.value.servers.flatMap { candidate -> candidate.slots.map { it.accountKey } + candidate.serverKey }.toSet() +
            server.slots.map { it.accountKey } + retired
        while (true) {
            val key = newServerKey()
            if (key !in used) return key
        }
    }

    companion object {
        /** The registry's id for a database that hasn't synced yet (its workspace id is unknown). */
        const val UNSYNCED_WORKSPACE_ID = "unsynced"

        /** `MeResponse.serverRole` of a server admin. */
        const val SERVER_ROLE_ADMIN = "Admin"

        /** The organization's People page with Invite someone open (guest-accounts.md §13, "People: Invite someone"). */
        const val PEOPLE_INVITE_PATH = "/admin/people?dialog=invite"

        /** The web app's sign-in page (same origin). */
        const val WEB_SIGN_IN_PATH = "/login"

        /** How often accounts that aren't open check in with their servers ([runBackgroundRefresh]). */
        val BACKGROUND_REFRESH_INTERVAL: Duration = 15.minutes

        /**
         * How long the web start waits for `/me` when it already knows a signed-in account ([registerLocalServer]): a
         * reachable server answers in well under a second; no answer counts as offline (docs/web-load-perf.md).
         */
        val KNOWN_SESSION_CHECK_WAIT: Duration = 4.seconds

        /** The open account's list is asked again at most this often by [refreshOpenAccountWorkspaces]. */
        val OPEN_ACCOUNT_REFRESH_GAP: Duration = 30.seconds

        private fun registeredAccountOf(user: MeResponse) = RegisteredAccount(
            user.id, user.username, user.displayName, user.serverRole,
            accountType = user.accountType, invitedBy = user.invitedBy, mayHaveAgents = user.mayHaveAgents, mayInviteGuests = user.mayInviteGuests,
            guestInviteRefusal = user.guestInviteRefusal, guestsPerMember = user.guestsPerMember, peopleInviteRefusal = user.peopleInviteRefusal,
        )

        /** The settings' and the shell's view of a stored account (guest-accounts.md: the guest flags come from `/me`). */
        private fun summaryOf(account: RegisteredAccount) = AccountSummary(
            account.userId, account.username, account.displayName, account.serverRole == SERVER_ROLE_ADMIN,
            isGuestAccount = account.accountType == io.hiki.core.accounts.AccountTypes.GUEST, invitedBy = account.invitedBy,
            mayHaveAgents = account.mayHaveAgents, mayInviteGuests = account.mayInviteGuests,
        )

        fun kindName(kind: ServerKind): String = when (kind) {
            ServerKind.Embedded -> ServerKinds.EMBEDDED
            ServerKind.Local -> ServerKinds.LOCAL
            ServerKind.Hosted -> ServerKinds.HOSTED
            ServerKind.Web -> ServerKinds.WEB
        }

        fun kindOf(name: String): ServerKind = when (name) {
            ServerKinds.EMBEDDED -> ServerKind.Embedded
            ServerKinds.HOSTED -> ServerKind.Hosted
            ServerKinds.WEB -> ServerKind.Web
            else -> ServerKind.Local
        }

        fun hostOf(origin: String): String = try {
            Url(origin).host
        } catch (failure: Exception) {
            origin
        }

        /**
         * "Server address" → (origin, host, https?): `https://` is assumed without a scheme, the path is dropped, the
         * host lower-cased. Null if it isn't an http(s) address with a host.
         */
        fun parseServerAddress(address: String): Triple<String, String, Boolean>? {
            val trimmed = address.trim()
            if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) return null
            val withScheme = if ("://" in trimmed) trimmed else "https://$trimmed"
            val url = try {
                Url(withScheme)
            } catch (failure: Exception) {
                return null
            }
            val secure = when (url.protocol) {
                URLProtocol.HTTPS -> true
                URLProtocol.HTTP -> false
                else -> return null
            }
            val host = url.host.lowercase().takeIf { it.isNotEmpty() } ?: return null
            val defaultPort = if (secure) 443 else 80
            val portPart = if (url.port != defaultPort) ":${url.port}" else ""
            val hostPart = if (':' in host) "[$host]" else host
            return Triple("${url.protocol.name}://$hostPart$portPart", host, secure)
        }

        /**
         * Private addresses `http://` is allowed to (ui-login.md question 6): RFC 1918, `100.64.0.0/10` (NetBird,
         * Tailscale), loopback, `.local`, `.home.arpa`, `localhost`.
         */
        fun isPrivateHost(host: String): Boolean {
            val name = host.lowercase().trim('[', ']')
            if (name == "localhost" || name.endsWith(".local") || name.endsWith(".home.arpa") || name == "::1") return true
            val octets = name.split('.').mapNotNull { it.toIntOrNull()?.takeIf { value -> value in 0..255 } }
            if (octets.size != 4 || name.split('.').size != 4) return false
            val (first, second) = octets
            return first == 10 || first == 127 ||
                (first == 172 && second in 16..31) ||
                (first == 192 && second == 168) ||
                (first == 100 && second in 64..127)
        }

        /** 12 random lowercase letters and digits. */
        fun randomServerKey(): String {
            val alphabet = "abcdefghijklmnopqrstuvwxyz0123456789"
            return (1..12).map { alphabet[kotlin.random.Random.nextInt(alphabet.length)] }.joinToString("")
        }
    }
}
