package io.hiki.app.accounts

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * An in-memory [AccountBackend] for tests and screenshots of the account screens (the app itself uses [HikiAccountBackend]; the
 * screens no longer use this TEMPORARY stub, accounts.md §12).
 *
 * - Servers: "This computer only" (embedded) plus whatever "Add server" adds. Any address checks as found, except
 *   ones containing `offline`, `old`, `local` or `setup`, which give those errors.
 * - Sign-in: waits [signInDelayMillis], then signs in the fixed user "you" (@you).
 * - Devices: "This device" and two fake ones; workspaces: one personal workspace per server and one guest one.
 * - Debug actions ([simulateSessionEnded], [simulateWorkspaceLost]) drive the signed-out banner and the lost-workspace
 *   dialog.
 */
class StubAccountBackend(
    private val signInDelayMillis: Long = 800,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    /** Workspace settings → Sharing → Share links' API (ui-share.md §7); null: none (the page isn't offered). */
    private val shareBackendOf: ((workspaceId: String) -> io.hiki.app.sharing.ShareBackend?)? = null,
) : AccountBackend {
    private val signInCard = SignInCard(scope) { true }
    private val mutableIdentity = MutableStateFlow<CurrentIdentity?>(null)
    private val mutableSwitcher = MutableStateFlow<List<SwitcherSection>>(emptyList())
    private val mutableAccountSwitcher = MutableStateFlow(AccountSwitcher.Empty)
    private val icons = HashMap<String, ByteArray>()

    override val signInState: StateFlow<AppSignInState> = signInCard.state
    override val currentIdentity: StateFlow<CurrentIdentity?> = mutableIdentity.asStateFlow()
    override val switcher: StateFlow<List<SwitcherSection>> = mutableSwitcher.asStateFlow()
    override val accountSwitcher: StateFlow<AccountSwitcher> = mutableAccountSwitcher.asStateFlow()

    override fun beginAddAccount(serverKey: String) = signInCard.begin(serverKey) { onWaiting -> addAccount(serverKey, onWaiting) }

    /** Adds the fixed second user "other" (@other) to [serverKey] as another account (a new row and switcher group). */
    override suspend fun addAccount(serverKey: String, onWaiting: (url: String) -> Unit): SignInOutcome {
        val server = mutableServers.value.firstOrNull { it.serverKey == serverKey && it.kind == ServerKind.Hosted } ?: return SignInOutcome.NotAvailable
        onWaiting(server.origin + "/login/app?stub")
        delay(signInDelayMillis)
        val summary = server.copy(accountKey = "stub${nextKey++}", account = AccountSummary("stub-other", "other", "Other", isServerAdmin = false), signedOut = null)
        mutableServers.update { it + summary }
        publish()
        return SignInOutcome.SignedIn(summary, stubWorkspaces(summary.accountKey))
    }

    override suspend fun removeAccount(accountKey: String) {
        mutableServers.update { list -> list.filter { it.accountKey != accountKey } }
        publish()
    }

    override fun beginSignIn(server: ServerCheck.Found) = signInCard.begin(server.name ?: server.host) { onWaiting -> signIn(server, onWaiting) }

    override fun beginSignInAgain(serverKey: String) = signInCard.begin(serverKey) { onWaiting -> signInAgain(serverKey, onWaiting) }

    override fun resetSignIn() = signInCard.reset()

    override suspend fun workspaceIcon(serverKey: String, workspaceId: String): WorkspaceIconImage {
        val name = stubWorkspaces(serverKey).firstOrNull { it.id == workspaceId }?.name ?: workspaceId
        return icons["$serverKey/$workspaceId"]?.let { WorkspaceIconImage.Image(it, "stub-${it.size}") } ?: WorkspaceIconImage.Initials(initialsOf(name))
    }

    /** TEMPORARY: accepts anything up to 1 MB that isn't SVG text; the stored bytes are shown as they are. */
    override suspend fun setWorkspaceIcon(serverKey: String, workspaceId: String, upload: ByteArray): IconChange {
        if (upload.size > 1024 * 1024) return IconChange.Refused(IconProblem.TooLarge, upload.size.toLong())
        if (upload.decodeToString().trimStart().startsWith("<")) return IconChange.Refused(IconProblem.Svg, null)
        icons["$serverKey/$workspaceId"] = upload
        publish()
        return stubWorkspaces(serverKey).firstOrNull { it.id == workspaceId }?.let { IconChange.Done(it) } ?: IconChange.Unavailable
    }

    override suspend fun removeWorkspaceIcon(serverKey: String, workspaceId: String): IconChange {
        icons.remove("$serverKey/$workspaceId")
        publish()
        return stubWorkspaces(serverKey).firstOrNull { it.id == workspaceId }?.let { IconChange.Done(it) } ?: IconChange.Unavailable
    }

    private fun iconHashOf(serverKey: String, workspaceId: String): String? = icons["$serverKey/$workspaceId"]?.let { "stub-${it.size}" }

    /** The open workspace's sync status as the session would report it (null: up to date). */
    private var syncStatus: IdentityStatus? = null

    /** Sets the open workspace's sync status (e.g. [IdentityStatus.WorkspaceFull]) and publishes it. */
    fun setSyncStatus(status: IdentityStatus?) {
        syncStatus = status
        publish()
    }

    /** What `GET …/storage` answers here (null: unavailable, as for a member). */
    var storage: io.hiki.core.accounts.WorkspaceStorage? = null

    override suspend fun workspaceStorage(serverKey: String, workspaceId: String): AccountCallResult<io.hiki.core.accounts.WorkspaceStorage> =
        storage?.let { AccountCallResult.Done(it) } ?: AccountCallResult.Refused("needsWorkspaceAdmin")

    private fun publish() {
        val sections = mutableServers.value.map { SwitcherSection.of(it, stubWorkspaces(it.accountKey), stubOrganizations, stubDirectory(it.accountKey)) }
        mutableSwitcher.value = sections
        val current = mutableCurrent.value
        mutableAccountSwitcher.value = AccountSwitcher.of(sections, current?.accountKey, AccountCapabilities())
        mutableIdentity.value = current?.let { opening ->
            val server = mutableServers.value.firstOrNull { it.accountKey == opening.accountKey } ?: return@let null
            val entry = stubWorkspaces(opening.accountKey).firstOrNull { it.id == opening.workspaceId }
            val name = entry?.name ?: opening.workspaceName ?: "Workspace"
            CurrentIdentity(
                opening.serverKey, server.displayName,
                server.account?.let { IdentityUser(it.displayName, it.username, initialsOf(it.displayName)) },
                IdentityWorkspace(opening.workspaceId, name, initialsOf(name), entry?.iconHash),
                entry?.organizationName,
                server.signedOut?.let { IdentityStatus.SignedOut(it) } ?: syncStatus ?: IdentityStatus.UpToDate(null),
                accountKey = opening.accountKey,
            )
        }
    }

    private val stubUser = AccountSummary("stub-user", "you", "You", isServerAdmin = true)
    private val mutableServers = MutableStateFlow(
        listOf(ServerSummary("local", ServerKind.Embedded, "http://127.0.0.1:18741", "127.0.0.1", "This computer only", null, null, 1)),
    )
    private val mutableCurrent = MutableStateFlow<WorkspaceOpening?>(null)
    private val mutableSignedOut = MutableStateFlow<SignedOutState?>(null)
    private val mutableLost = MutableSharedFlow<WorkspaceLostEvent>(extraBufferCapacity = 4)
    private val devicesByServer = HashMap<String, MutableList<DeviceSummary>>()
    private var nextKey = 1

    override val servers: StateFlow<List<ServerSummary>> = mutableServers.asStateFlow()
    override val currentWorkspace: StateFlow<WorkspaceOpening?> = mutableCurrent.asStateFlow()
    override val signedOut: StateFlow<SignedOutState?> = mutableSignedOut.asStateFlow()
    override val workspaceLost: SharedFlow<WorkspaceLostEvent> = mutableLost.asSharedFlow()

    override suspend fun checkServer(address: String): ServerCheck {
        delay(300)
        val parsed = HikiAccountBackend.parseServerAddress(address) ?: return ServerCheck.InvalidAddress
        val (origin, host, secure) = parsed
        return when {
            "offline" in host -> ServerCheck.Unreachable(host)
            "old" in host -> ServerCheck.ServerTooOld("0.7.4")
            "setup" in host -> ServerCheck.SetupRequired
            "local" in host && host != "localhost" -> ServerCheck.LocalMode
            mutableServers.value.any { it.origin == origin } -> ServerCheck.AlreadyConnected(mutableServers.value.first { it.origin == origin }.serverKey, host)
            else -> ServerCheck.Found(origin, host, "Hiki at $host", "0.8.0-dev", insecureHttp = !secure)
        }
    }

    override suspend fun signIn(server: ServerCheck.Found, onWaiting: (url: String) -> Unit): SignInOutcome {
        onWaiting(server.origin + "/login/app?stub")
        delay(signInDelayMillis)
        val key = "stub${nextKey++}"
        val summary = ServerSummary(key, ServerKind.Hosted, server.origin, server.host, server.name ?: server.host, stubUser, null, 2)
        mutableServers.update { it + summary }
        publish()
        devicesByServer[key] = mutableListOf(
            DeviceSummary("this", "Hiki on this device", "App", 0, 0, isThisDevice = true),
            DeviceSummary("firefox", "Firefox on Linux", "Browser", 0, 0, isThisDevice = false),
            DeviceSummary("android", "Hiki on Pixel 8", "App", 0, 0, isThisDevice = false),
        )
        return SignInOutcome.SignedIn(summary, stubWorkspaces(key))
    }

    override suspend fun signInAgain(serverKey: String, onWaiting: (url: String) -> Unit): SignInOutcome {
        onWaiting("stub")
        delay(signInDelayMillis)
        mutableServers.update { list -> list.map { if (it.serverKey == serverKey) it.copy(account = stubUser, signedOut = null) else it } }
        if (mutableSignedOut.value?.serverKey == serverKey) mutableSignedOut.value = null
        publish()
        val summary = mutableServers.value.first { it.serverKey == serverKey }
        return SignInOutcome.SignedIn(summary, stubWorkspaces(serverKey))
    }

    override suspend fun signOut(serverKey: String, removeLocalData: Boolean): SignOutOutcome {
        simulateSessionEnded(serverKey, SignedOutReason.SignedOutHere, endedByDevice = null)
        return SignOutOutcome.SignedOut(if (removeLocalData) 2 else 0)
    }

    override suspend fun removeServer(serverKey: String) {
        mutableServers.update { list -> list.filter { it.serverKey != serverKey } }
        publish()
    }

    /**
     * The key each Settings call named, as "call key" (`account`, `devices`, `serverInfo`, `members`): with several
     * accounts on one server, the pages must name the open account, not the server's first one.
     */
    val settingsCalls: MutableList<String> = mutableListOf()

    override suspend fun account(serverKey: String): AccountCallResult<AccountDetails> {
        settingsCalls += "account $serverKey"
        return AccountCallResult.Done(AccountDetails(stubUser, createdAt = 0, passwordChangedAt = null, twoFactor = false, recoveryCodesLeft = 0))
    }

    override suspend fun devices(serverKey: String): AccountCallResult<List<DeviceSummary>> {
        settingsCalls += "devices $serverKey"
        return devicesByServer[serverKey]?.let { AccountCallResult.Done(it.toList()) } ?: AccountCallResult.NoAccount
    }

    override suspend fun signOutDevice(serverKey: String, sessionId: String): AccountCallResult<Int> {
        val devices = devicesByServer[serverKey] ?: return AccountCallResult.NoAccount
        return if (devices.removeAll { it.sessionId == sessionId && !it.isThisDevice }) AccountCallResult.Done(1) else AccountCallResult.Refused("notFound")
    }

    override suspend fun signOutOtherDevices(serverKey: String): AccountCallResult<Int> {
        val devices = devicesByServer[serverKey] ?: return AccountCallResult.NoAccount
        val others = devices.count { !it.isThisDevice }
        devices.removeAll { !it.isThisDevice }
        return AccountCallResult.Done(others)
    }

    override suspend fun workspaces(serverKey: String, refresh: Boolean): AccountCallResult<List<WorkspaceEntry>> =
        AccountCallResult.Done(stubWorkspaces(serverKey))

    // Settings → Server and Members: version 0.8.0-dev, no server image (set [serverIconPng] to give one); members
    // "You" (owner), Mira (editor), Lee (viewer) and a guest; "nobody" is an unknown username.

    /** The server image [serverInfo] answers (PNG bytes), or null for initials. */
    var serverIconPng: ByteArray? = null

    override suspend fun serverInfo(serverKey: String): ServerInfo? {
        settingsCalls.add("serverInfo $serverKey")
        val server = mutableServers.value.firstOrNull { it.accountKey == serverKey } ?: mutableServers.value.firstOrNull { it.serverKey == serverKey } ?: return null
        val mode = if (server.kind == ServerKind.Embedded) ServerMode.Embedded else ServerMode.Hosted
        return ServerInfo(serverKey, server.displayName, "0.8.0-dev", mode, serverIconPng, reachable = true)
    }

    private val membersByWorkspace = HashMap<String, MutableList<WorkspaceMember>>()

    private fun membersOf(serverKey: String, workspaceId: String): MutableList<WorkspaceMember> = membersByWorkspace.getOrPut("$serverKey/$workspaceId") {
        mutableListOf(
            WorkspaceMember("stub-user", "you", "You", "admin", isOwner = true, lastActiveAt = null),
            WorkspaceMember("user-mira", "mira.k", "Mira Kowalski", "editor", isOwner = false, lastActiveAt = null, addedAt = 1_791_000_000_000),
            WorkspaceMember("user-lee", "lee", "Lee Park", "viewer", isOwner = false, lastActiveAt = null, addedAt = 1_792_000_000_000),
        )
    }

    private fun membersAnswer(serverKey: String, workspaceId: String): AccountCallResult<WorkspaceMembers> = AccountCallResult.Done(
        WorkspaceMembers(
            membersOf(serverKey, workspaceId).toList(), canAdminister = true, guests = listOf(WorkspaceGuest("user-sam", "sam", "Sam Reed", 3, 1)),
            organizationName = membersOrganization,
        ),
    )

    /**
     * Organization workspaces in the stub's members screen (2026-11-17): [membersOrganization] names the owning
     * organization (null: a personal workspace). Added usernames starting with "out" are outside the organization: they
     * join as guests.
     */
    var membersOrganization: String? = null

    /** Every "Add people" call's username. */
    val addMemberCalls = ArrayList<String>()

    override suspend fun members(serverKey: String, workspaceId: String): AccountCallResult<WorkspaceMembers> {
        settingsCalls.add("members $serverKey")
        return membersAnswer(serverKey, workspaceId)
    }

    override suspend fun addMember(serverKey: String, workspaceId: String, username: String, role: MemberRole): AccountCallResult<WorkspaceMembers> {
        val name = username.trim().removePrefix("@")
        if (name == "nobody") return AccountCallResult.Refused("notFound")
        addMemberCalls += name
        val guest = membersOrganization != null && name.startsWith("out")
        membersOf(serverKey, workspaceId).add(
            WorkspaceMember("user-$name", name, name.replaceFirstChar { it.uppercase() }, role.wire, isOwner = false, lastActiveAt = null, isOrganizationGuest = guest),
        )
        return membersAnswer(serverKey, workspaceId)
    }

    override suspend fun changeMemberRole(serverKey: String, workspaceId: String, userId: String, role: MemberRole): AccountCallResult<WorkspaceMembers> {
        val members = membersOf(serverKey, workspaceId)
        val index = members.indexOfFirst { it.userId == userId }
        if (index < 0) return AccountCallResult.Refused("notFound")
        if (members[index].isOwner) return AccountCallResult.Refused("notPossible")
        members[index] = members[index].copy(role = role.wire)
        return membersAnswer(serverKey, workspaceId)
    }

    override suspend fun removeMember(serverKey: String, workspaceId: String, userId: String): AccountCallResult<WorkspaceMembers> {
        val members = membersOf(serverKey, workspaceId)
        if (members.firstOrNull { it.userId == userId }?.isOwner == true) return AccountCallResult.Refused("notPossible")
        members.removeAll { it.userId == userId }
        return membersAnswer(serverKey, workspaceId)
    }

    override suspend fun createWorkspace(serverKey: String, name: String, organizationId: String?, orgAccess: String?): AccountCallResult<WorkspaceEntry> {
        createdWorkspaces += Triple(serverKey, name, organizationId)
        createdAccess += orgAccess
        return AccountCallResult.Done(
            WorkspaceEntry(
                serverKey, "stub-new", name, false, "admin", organizationId == null, if (organizationId == null) "user" else "org", isOpen = false,
                organizationId = organizationId, organizationName = stubOrganizations.firstOrNull { it.id == organizationId }?.name,
            ),
        )
    }

    /** "New workspace…" calls received: (account key, name, organization id or null for a personal workspace). */
    val createdWorkspaces = ArrayList<Triple<String, String, String?>>()

    /** The `orgAccess` of each [createdWorkspaces] entry (null for personal ones). */
    val createdAccess = ArrayList<String?>()

    override suspend fun joinWorkspace(serverKey: String, workspaceId: String): AccountCallResult<WorkspaceEntry> {
        val listed = stubDirectory(serverKey).firstOrNull { it.id == workspaceId } ?: return AccountCallResult.Refused("notFound")
        if (!listed.joinable) return AccountCallResult.Refused("needsInvitation")
        joined += "$serverKey/$workspaceId"
        publish()
        return stubWorkspaces(serverKey).firstOrNull { it.id == workspaceId }?.let { AccountCallResult.Done(it) } ?: AccountCallResult.Unavailable
    }

    override fun organizationAdminUrl(serverKey: String, organizationId: String): String? =
        if (stubOrganizations.any { it.id == organizationId && it.administers }) "https://stub.example/admin/o/$organizationId" else null

    /** The stub's organization (M8.6): Acme, where the account is a Member who may create workspaces. */
    var stubOrganizations: List<OrganizationInfo> = listOf(OrganizationInfo("acme", "Acme", "member", canCreateWorkspaces = true, administers = false))
        set(value) {
            field = value
            publish()
        }

    /** Acme's directory: an Open workspace to join and a Closed one; joined ones leave it. */
    private fun stubDirectory(accountKey: String): List<DirectoryEntry> = listOf(
        DirectoryEntry(accountKey, "acme-handbook", "Acme handbook", "acme", joinable = true),
        DirectoryEntry(accountKey, "acme-board", "Acme board", "acme", joinable = false),
    ).filter { "$accountKey/${it.id}" !in joined }

    private val joined = HashSet<String>()

    override suspend fun renameWorkspace(serverKey: String, workspaceId: String, name: String): AccountCallResult<WorkspaceEntry> {
        val trimmed = name.trim()
        if (trimmed.isEmpty() || trimmed.length > 100) return AccountCallResult.Refused("invalidName")
        val entry = stubWorkspaces(serverKey).firstOrNull { it.id == workspaceId } ?: return AccountCallResult.Refused("notFound")
        if (entry.role != "admin") return AccountCallResult.Refused("readOnly")
        names["$serverKey/$workspaceId"] = trimmed
        publish()
        return AccountCallResult.Done(stubWorkspaces(serverKey).first { it.id == workspaceId })
    }

    override suspend fun openWorkspace(serverKey: String, workspaceId: String): WorkspaceOpening? {
        val workspace = stubWorkspaces(serverKey).firstOrNull { it.id == workspaceId } ?: return null
        val opening = WorkspaceOpening(workspace.serverKey, workspaceId, workspace.name, "client-${workspace.accountKey}-$workspaceId.db", syncTarget = null, accountKey = workspace.accountKey)
        return opening.also { mutableCurrent.value = it; publish() }
    }

    override suspend fun discardLostWorkspace(event: WorkspaceLostEvent): Boolean = true

    override fun browserPageUrl(serverKey: String, page: AccountPage): String? =
        mutableServers.value.firstOrNull { it.serverKey == serverKey && it.kind == ServerKind.Hosted }?.let { it.origin + page.path }

    /** TEMPORARY debug action: the session of [serverKey] ends for [reason]. */
    fun simulateSessionEnded(serverKey: String, reason: SignedOutReason, endedByDevice: String? = "Firefox on Linux") {
        val server = mutableServers.value.firstOrNull { it.serverKey == serverKey } ?: return
        val state = SignedOutState(serverKey, server.displayName, reason, endedAt = 0, endedByDevice = endedByDevice, username = server.account?.username)
        mutableServers.update { list -> list.map { if (it.serverKey == serverKey) it.copy(signedOut = state) else it } }
        mutableSignedOut.value = state
        publish()
    }

    /** TEMPORARY debug action: the open workspace is lost, with [unsyncedChanges] changes waiting. */
    fun simulateWorkspaceLost(unsyncedChanges: Int = 3) {
        val current = mutableCurrent.value ?: return
        mutableLost.tryEmit(
            WorkspaceLostEvent(current.serverKey, current.workspaceId ?: "stub", current.workspaceName, current.databaseName, unsyncedChanges) {
                "# Changes kept from ${current.workspaceName}\n\n- (stub) your typed text\n"
            },
        )
    }

    /** The stub workspaces of the account [accountKey] (a server key names the server's first account). */
    private fun stubWorkspaces(accountKey: String): List<WorkspaceEntry> {
        val serverKey = mutableServers.value.firstOrNull { it.accountKey == accountKey }?.serverKey ?: accountKey
        val openHere = mutableCurrent.value?.takeIf { it.accountKey == accountKey }?.workspaceId
        return listOf(
            WorkspaceEntry(
                serverKey, "personal", names["$accountKey/personal"] ?: "Personal", false, "admin", true, "user",
                isOpen = openHere == "personal", iconHash = iconHashOf(accountKey, "personal"), accountKey = accountKey,
            ),
            WorkspaceEntry(
                serverKey, "acme-wiki", names["$accountKey/acme-wiki"] ?: "Acme wiki", false, "editor", false, "org", isOpen = openHere == "acme-wiki",
                organizationId = "acme", organizationName = "Acme", iconHash = iconHashOf(accountKey, "acme-wiki"), accountKey = accountKey,
            ),
            // A guest's organization workspace: its organization's name only (2026-11-17), no id.
            WorkspaceEntry(serverKey, "shared", "Team notes", true, null, false, "org", isOpen = openHere == "shared", organizationName = "Acme", accountKey = accountKey),

        ) + if ("$accountKey/acme-handbook" in joined) {
            listOf(
                WorkspaceEntry(
                    serverKey, "acme-handbook", "Acme handbook", false, "editor", false, "org", isOpen = openHere == "acme-handbook",
                    organizationId = "acme", organizationName = "Acme", accountKey = accountKey,
                ),
            )
        } else {
            emptyList()
        }
    }

    /**
     * Settings → Members & Groups (M8.7): the groups API the tests give (the TEMPORARY in-memory one of the groups
     * tests); null keeps the members-only page.
     */
    var stubGroupsBackend: io.hiki.app.groups.GroupsBackend? = null

    override suspend fun groupsBackend(accountKey: String, workspaceId: String): io.hiki.app.groups.GroupsBackend? = stubGroupsBackend

    /** Account → Agents (M9.6): null hides it, as on servers without agents. */
    var stubAgentsBackend: io.hiki.app.agents.AgentsBackend? = null

    override suspend fun agentsBackend(accountKey: String): io.hiki.app.agents.AgentsBackend? = stubAgentsBackend

    override suspend fun shareBackend(accountKey: String, workspaceId: String): io.hiki.app.sharing.ShareBackend? = shareBackendOf?.invoke(workspaceId)

    /** Names a workspace whatever the role (the groups tests' "Ontic Labs"), as if renamed on the server. */
    fun nameWorkspace(accountKey: String, workspaceId: String, name: String) {
        names["$accountKey/$workspaceId"] = name
        publish()
    }

    /** Names changed with [renameWorkspace], by "serverKey/workspaceId". */
    private val names = HashMap<String, String>()

    // Last: every field above is initialized.
    init {
        publish()
    }
}
