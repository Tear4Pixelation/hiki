package io.hiki.app.accounts

import io.hiki.app.sync.SyncTarget
import io.hiki.core.accounts.SessionEndReasons
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/*
 * The seam between the account screens and the accounts backend (accounts.md §12 "TEMPORARY stubs", A3, A21, A27,
 * A36; ui-login.md §4). The screens (first run, Add server, Settings → Servers and accounts, Your devices, the
 * signed-out notice, the workspace switcher, the access-change dialogs) are built against [AccountBackend] only:
 * [HikiAccountBackend] is the real one (the app uses it on desktop and Android); tests use the in-memory `StubAccountBackend`.
 *
 * Every answer that can fail is a sealed type the screen maps to its text; nothing here throws for a server's answer.
 * Offline is normal: lists come from the registry when the server can't be reached.
 */

/** How a server is reached (the row's subtitle and which actions exist). */
enum class ServerKind {
    /** The desktop's built-in server ("This computer only"): no account, no sign-in. */
    Embedded,

    /** A local-mode server with an access token (`sync.properties`): no account. */
    Local,

    /** A hosted server: an account, signed in through the browser (A36). */
    Hosted,

    /** The server that serves this web app (cookie session; sign-in is its `/login` page). */
    Web,
}

/** Why a server is signed out (ui-login.md §4 "Signed out or session revoked", question 7). */
enum class SignedOutReason {
    /** "Sign out" on this device. */
    SignedOutHere,

    /** Expired after 90 idle days. */
    Expired,

    /** Signed out from another of the user's devices ([SignedOutState.endedByDevice] names it). */
    RevokedByUser,

    /** A server admin ended the session. */
    RevokedByAdmin,

    /** The password was changed elsewhere. */
    PasswordChanged,

    /** The account is disabled: Sign in is hidden; nothing syncs. */
    Disabled,

    /** A rotated-away token was used after its grace (the device or a thief held it): sign in again. */
    PossibleTheft,

    /**
     * The web app only (gap G-W1): another account signed in in this browser (another tab), so the browser's one
     * cookie isn't this account's any more. Its pages stay editable here; they sync after it signs in again.
     */
    AnotherAccount,

    /**
     * M9.7: the credential was the server's **admin account**, which only administers the server (in the browser, at
     * `/admin`) and has no workspaces: sign in with your own account.
     */
    AdminAccountOnly,

    /** The server didn't say (an old server, or the socket's revocation before the reason arrived). */
    Unknown;

    /** The banner's first sentence ("Signed out from Firefox on Linux."); [endedByDevice] for [RevokedByUser]. */
    fun text(endedByDevice: String? = null): String = when (this) {
        SignedOutHere -> "You signed out on this device."
        Expired -> "You were signed out after 90 days without use."
        RevokedByUser -> if (endedByDevice != null) "You were signed out from $endedByDevice." else "You were signed out from another device."
        RevokedByAdmin -> "A server admin signed you out."
        PasswordChanged -> "You were signed out because your password was changed."
        Disabled -> "Your account is disabled. Ask the server's admin."
        PossibleTheft -> "You were signed out to protect your account: this device's sign-in was used somewhere else. Sign in again."
        AnotherAccount -> "Another account signed in on this browser, so this one was signed out here."
        AdminAccountOnly -> "This account only administers the server. Sign in with your own account."
        Unknown -> "You were signed out of the server."
    }

    companion object {
        /** From `SessionEndedBody.reason` (null: [Unknown]). */
        fun of(code: String?): SignedOutReason = when (code) {
            SessionEndReasons.EXPIRED -> Expired
            SessionEndReasons.REVOKED_BY_USER -> RevokedByUser
            SessionEndReasons.REVOKED_BY_ADMIN -> RevokedByAdmin
            SessionEndReasons.PASSWORD_CHANGED -> PasswordChanged
            SessionEndReasons.DISABLED -> Disabled
            SessionEndReasons.POSSIBLE_THEFT -> PossibleTheft
            SessionEndReasons.ANOTHER_ACCOUNT -> AnotherAccount
            SessionEndReasons.ADMIN_ACCOUNT_ONLY -> AdminAccountOnly
            else -> Unknown
        }
    }
}

/**
 * A signed-out server: the "Sync stopped" banner and the settings' error banner ("Signed out on 16 November at 09:12,
 * from another device. You can keep editing; 3 changes wait here."). Local editing keeps working; the same databases
 * sync after [AccountBackend.signInAgain]. [username] is who must sign in again ("Sign in as @jan").
 */
data class SignedOutState(
    val serverKey: String,
    val serverName: String,
    val reason: SignedOutReason,
    /** Epoch milliseconds the session ended (server's time), or when this device noticed. */
    val endedAt: Long?,
    val endedByDevice: String?,
    val username: String?,
    /**
     * The account that is signed out ([ServerSummary.accountKey]); the server's first account has its server's key.
     * Pass it to [AccountBackend.signInAgain] and [AccountBackend.beginSignInAgain].
     */
    val accountKey: String = serverKey,
) {
    /** False for a disabled account: Sign in is hidden. */
    val canSignIn: Boolean get() = reason != SignedOutReason.Disabled
}

/**
 * The signed-in account of a server (the settings' Account group). [isGuestAccount] (guest-accounts.md §1): invited as
 * a guest, no personal workspace, can't create workspaces; [mayHaveAgents] false hides Settings → Agents (Q7).
 */
data class AccountSummary(
    val userId: String,
    val username: String,
    val displayName: String,
    val isServerAdmin: Boolean,
    val isGuestAccount: Boolean = false,
    /** Who invited a guest account ("Invited by Mira Kovač" on the "No access yet" page), or null. */
    val invitedBy: String? = null,
    val mayHaveAgents: Boolean = true,
    val mayInviteGuests: Boolean = false,
)

/**
 * The built-in server's name (the user, 2026-11-17): "This computer only" while it is the only server on this device,
 * "On this computer" as soon as another server or account is there too ([servers]: [AccountBackend.servers]). The
 * switcher, the account menu, Servers and accounts and the server's Settings page all use it.
 */
fun embeddedServerLabel(servers: List<ServerSummary>): String =
    if (servers.any { it.kind != ServerKind.Embedded }) EMBEDDED_LABEL_WITH_OTHERS else EMBEDDED_LABEL_ALONE

const val EMBEDDED_LABEL_ALONE: String = "This computer only"
const val EMBEDDED_LABEL_WITH_OTHERS: String = "On this computer"

/**
 * One row of Settings → Servers and accounts: initials avatar from [displayName], "host · @username · sync state", and
 * a tag (Admin when [account] is a server admin, Signed out when [signedOut] is set).
 *
 * **One row per account** (multi-account, 2026-11-17): a server with two accounts on this device has two rows with the
 * same [serverKey] and different [accountKey]s, side by side in the order added. Servers without accounts (embedded,
 * local) and a hosted server never signed in have one row. Pass [accountKey] to the account calls of
 * [AccountBackend] ([AccountBackend.account], [AccountBackend.devices], [AccountBackend.signOut],
 * [AccountBackend.workspaces], …); they also accept a server key, which names that server's first account.
 */
data class ServerSummary(
    val serverKey: String,
    val kind: ServerKind,
    /** `https://hiki.example.com`. */
    val origin: String,
    /** The host alone ("hiki.example.com"). */
    val host: String,
    /** The server's name ("Hiki at home") or the host. */
    val displayName: String,
    /** Null for [ServerKind.Embedded] and [ServerKind.Local] (no accounts) and while never signed in. */
    val account: AccountSummary?,
    val signedOut: SignedOutState?,
    val workspaceCount: Int,
    /** The account this row is about (its token, workspaces and databases); the server's first account has [serverKey]. */
    val accountKey: String = serverKey,
)

/** The account's details (the Account and "Account & security" rows, ui-login.md question 3 A). */
data class AccountDetails(
    val account: AccountSummary,
    val createdAt: Long,
    /** "Changed 14 October"; null if never set. */
    val passwordChangedAt: Long?,
    val twoFactor: Boolean,
    val recoveryCodesLeft: Int,
)

/** A device signed in to the account ("Your devices", `GET /sessions`). */
data class DeviceSummary(
    val sessionId: String,
    /** "Firefox on Linux", "Hiki on jan-thinkpad". */
    val name: String,
    /** `Browser`, `App` or `Link`. */
    val kind: String,
    val createdAt: Long,
    val lastSeenAt: Long,
    /** Marked "This device"; never offered for "Sign out". */
    val isThisDevice: Boolean,
)

/** A workspace in the switcher (A36, M9.1: personal ones, then the shared ones, then Shared with me). */
data class WorkspaceEntry(
    val serverKey: String,
    val id: String,
    val name: String,
    /** True for "Shared with me" (page grants only, no membership). */
    val isGuest: Boolean,
    /** `admin`, `editor`, `commenter`, `viewer`; null for guests. */
    val role: String?,
    val ownedByMe: Boolean,
    /** `user` (personal) or `org`. */
    val ownerKind: String,
    /** Open in this window. */
    val isOpen: Boolean,
    /** The organization of an organization workspace (M8.6); null for personal ones. */
    val organizationId: String? = null,
    val organizationName: String? = null,
    /** The uploaded icon's hash ([AccountBackend.workspaceIcon] fetches it); null: draw [initials]. */
    val iconHash: String? = null,
    /** The account this workspace is listed for ([ServerSummary.accountKey]); open it with this key. */
    val accountKey: String = serverKey,
    /** ui-groups.md §5.1: the **New** pill (reached without the user's own action, not yet opened or answered). */
    val isNew: Boolean = false,
    /** ui-groups.md §5.2: hidden by the user; left out of the switcher, listed in Browse under "Hidden by you". */
    val hidden: Boolean = false,
    /** When this device learned it is hidden ("hidden today"); null when not hidden. */
    val hiddenAt: Long? = null,
    /** The groups that brought it ("Through Engineering"); empty when none are known. */
    val reachedVia: List<io.hiki.core.accounts.GroupRef> = emptyList(),
    /** The New banner still waits for Hide or Got it (§5.1 A). */
    val noticePending: Boolean = false,
) {
    /** The icon's stand-in: the first letters of the name. */
    val initials: String get() = initialsOf(name)

    /** The account's own personal workspace (M9.1): listed first in the switcher with the **Personal** tag. */
    val isMyPersonal: Boolean get() = !isGuest && ownedByMe && ownerKind != SwitcherSection.OWNER_KIND_ORG
}

/**
 * What **Hide** did (ui-groups.md §5.2), for the snackbar ("Research is hidden on all your devices…"). [deletedLocalCopy]
 * is false when this device kept the copy: a workspace that isn't open here, whose outbox it can't see, keeps its
 * database (unsynced, unlisted) so no change is lost; Show syncs it again.
 */
data class HiddenWorkspaceOutcome(val workspaceName: String, val organizationName: String?, val deletedLocalCopy: Boolean)

/** A workspace to open: its local database and how it syncs (the platform opens the store and the session). */
data class WorkspaceOpening(
    val serverKey: String,
    /** Null for a database that hasn't synced yet (its id comes with the first feed). */
    val workspaceId: String?,
    val workspaceName: String?,
    /** `client-<serverKey>-<workspaceId>.db` (or the legacy file until it is moved). */
    val databaseName: String,
    /** Null: local only (no server reachable configured). */
    val syncTarget: SyncTarget?,
    /** The account whose workspace this is (its token syncs it, its databases hold it). */
    val accountKey: String = serverKey,
)

/**
 * The workspace is gone for this account (A21 "Losing the workspace entirely": removed, deleted, never visible). The
 * dialog: "You no longer have access to <name>"; **Export my changes** when [unsyncedChanges] > 0 ([exportChanges]
 * gives the Markdown to save), then [AccountBackend.discardLostWorkspace] deletes the local database.
 */
data class WorkspaceLostEvent(
    val serverKey: String,
    val workspaceId: String,
    val workspaceName: String?,
    val databaseName: String,
    val unsyncedChanges: Int,
    /** The account that lost it (the server's first account: its server key). */
    val accountKey: String = serverKey,
    val exportChanges: suspend () -> String,
)

/**
 * A lost workspace whose local copy is already gone (see [AccountBackend.lostWorkspaceNotice]). [changesMarkdown] holds
 * the [unsavedChanges] copied out before the deletion, for **Export my changes**; nothing else of the workspace is kept.
 * [nextWorkspaceName]: the workspace the app opened instead (**Open <name>**), or null.
 */
data class LostWorkspaceNotice(
    val workspaceId: String,
    val workspaceName: String,
    val unsavedChanges: Int,
    val changesMarkdown: String,
    val nextWorkspaceName: String?,
    /**
     * The lost workspace was the one open in this window: the pane says so. Otherwise (coordinator decision,
     * 2026-11-17) the page stays and a snackbar tells it ("You no longer have access to Research", Export my changes).
     */
    val wasOpen: Boolean = true,
)

private val NO_LOST_WORKSPACE: StateFlow<LostWorkspaceNotice?> = kotlinx.coroutines.flow.MutableStateFlow(null)

/** Step 1 of "Add server" (ui-login.md §4): the address check, one result per text. */
sealed interface ServerCheck {
    /** "Server found": continue to the browser sign-in. [insecureHttp]: `http://` to a private address (warning, "Continue anyway"). */
    data class Found(val origin: String, val host: String, val name: String?, val version: String?, val insecureHttp: Boolean) : ServerCheck

    /** Not an address ("Enter the server's address, e.g. hiki.example.com"). */
    data object InvalidAddress : ServerCheck

    /** "Can't reach hiki.home.arpa. Check the address and your connection". */
    data class Unreachable(val host: String) : ServerCheck

    /** "The server's certificate isn't trusted". */
    data class CertificateNotTrusted(val host: String) : ServerCheck

    /** "This isn't a Hiki server". */
    data object NotHiki : ServerCheck

    /** "This server isn't set up yet. Ask its admin". */
    data object SetupRequired : ServerCheck

    /** "This server has no accounts (local mode)". */
    data object LocalMode : ServerCheck

    /** "The server runs Hiki 0.7.4, too old for this app". */
    data class ServerTooOld(val version: String?) : ServerCheck

    /** "This app is too old for the server (Hiki 0.9.1). Update it". */
    data class AppTooOld(val version: String?) : ServerCheck

    /** "You're already connected to Hiki at home" (plus "Open settings"). */
    data class AlreadyConnected(val serverKey: String, val name: String) : ServerCheck

    /** `http://` to a public address: refused (ui-login.md question 6). "Use https:// for servers on the internet". */
    data class InsecurePublicAddress(val host: String) : ServerCheck
}

/** How "Continue in browser" (or "Sign in" again) ended. */
sealed interface SignInOutcome {
    /** "Signed in to": the server card, the account row, then the workspaces. */
    data class SignedIn(val server: ServerSummary, val workspaces: List<WorkspaceEntry>) : SignInOutcome

    /** "Sign-in cancelled" (Cancel in the browser or in the app). */
    data object Cancelled : SignInOutcome

    /** "Sign-in timed out" (10 minutes). */
    data object TimedOut : SignInOutcome

    /** The browser couldn't be opened: show [url] to copy. */
    data class BrowserUnavailable(val url: String) : SignInOutcome

    /**
     * "That's a different account… Sign in as @[expectedUsername] to keep syncing them." Only from
     * [AccountBackend.signInAgain] (resuming one account; other accounts are added with [AccountBackend.addAccount]),
     * or where [AccountCapabilities.canAddAccounts] is false: the other account's session was signed out again at once,
     * nothing was mixed.
     */
    data class DifferentAccount(val expectedUsername: String) : SignInOutcome

    /** "Too many attempts from your network. Try again in 1:48." */
    data class RateLimited(val retryAfterSeconds: Long?) : SignInOutcome

    /** Something else went wrong ("Something went wrong. Try again"); [detail] for logs, never a token. */
    data class Failed(val detail: String) : SignInOutcome

    /** This platform signs in differently (the web app: the server's `/login` page). */
    data object NotAvailable : SignInOutcome
}

/** "Sign out" on this device. */
sealed interface SignOutOutcome {
    /** Signed out; [removedDatabases]: the pages were removed from this device too. */
    data class SignedOut(val removedDatabases: Int) : SignOutOutcome

    /** No such server, or it has no account (embedded, local). */
    data object NotSignedIn : SignOutOutcome
}

/** Answer of the account calls that need the server. */
sealed interface AccountCallResult<out Value> {
    data class Done<Value>(val value: Value) : AccountCallResult<Value>

    /** The session ended: the signed-out state is set; show its banner. */
    data class SignedOut(val state: SignedOutState) : AccountCallResult<Nothing>

    /** Offline or the server failed: "Can't reach Hiki at home right now". */
    data object Unavailable : AccountCallResult<Nothing>

    /** The server has no accounts (embedded or local mode). */
    data object NoAccount : AccountCallResult<Nothing>

    /** A device that is no longer signed in, or a name already taken. */
    data class Refused(val error: String?, val reason: String? = null) : AccountCallResult<Nothing>
}

/** The browser pages of "Account & security" and Administration (opened in the system browser, never in the app). */
enum class AccountPage(val path: String) {
    Account("/account"),
    Password("/account/password"),
    TwoStep("/account/2fa"),
    RecoveryCodes("/account/recovery-codes"),

    /** A guest account deletes itself (guest-accounts.md ★Q9): Confirm it's you, then the confirmation with Also erase the name. */
    DeleteAccount("/account/delete"),
    Administration("/admin"),

    /** The admin panel's storage page (limits per workspace): a full workspace's **Make room** (ui-storage.md). */
    AdminStorage("/admin/storage"),
}

/**
 * The accounts backend for the account screens (accounts.md §12, ui-login.md §4). See [HikiAccountBackend] (real) and
 * the in-memory `StubAccountBackend` of the tests.
 */
/**
 * A workspace's "Allow publishing" ([AccountBackend.publishingSetting]): [allowed] is the workspace's own switch;
 * [overruledBy] is `serverOff` or `organizationOff` (io.hiki.core.publish.PublishAvailabilities) when the server or the
 * organization doesn't allow publishing, whatever the switch says; null otherwise.
 */
data class PublishingSetting(val allowed: Boolean, val overruledBy: String? = null)

interface AccountBackend {
    /**
     * Settings → Servers and accounts: every server this device knows, in the order added, with account, sign-in
     * state and workspace count. Updates on sign-in, sign-out, a session ending and workspace refreshes.
     *
     * Example: `backend.servers.collectAsState().value.forEach { ServerRow(it.displayName, "${it.host} · @${it.account?.username}") }`.
     */
    val servers: StateFlow<List<ServerSummary>>

    /** The workspace open in this window (the switcher's check mark, the window title), or null before one opened. */
    val currentWorkspace: StateFlow<WorkspaceOpening?>

    /**
     * The signed-out state of the **open workspace's server**, with its reason (the "Sync stopped" indicator, its
     * dialog and the banner, ui-login.md §4 "Signed out or session revoked"), or null while signed in. Set from any
     * 401 `sessionRevoked`, the socket's `{"session":"revoked"}`, or "Sign out"; cleared by [signInAgain]. Editing
     * keeps working meanwhile.
     *
     * Example: `backend.signedOut.collect { state -> banner.show(state?.let { it.reason.text(it.endedByDevice) }) }`.
     */
    val signedOut: StateFlow<SignedOutState?>

    /**
     * Workspaces this account lost entirely (A21), as they are noticed (a sync's 404, the socket's workspace `lost`).
     * The access-change dialog offers Export my changes, then [discardLostWorkspace].
     */
    val workspaceLost: SharedFlow<WorkspaceLostEvent>

    /**
     * The workspace this device just lost and already deleted (A21, ui-share.md §5 "Lost the whole workspace"; the
     * security rule: the client never keeps or shows what it can no longer view). Set the moment the loss is noticed,
     * after the unsynced changes were copied into it and the local database deleted; [currentWorkspace] has moved to
     * another workspace of the account, or null. The shell shows `LostWorkspacePane` until [dismissLostWorkspace].
     */
    val lostWorkspaceNotice: StateFlow<LostWorkspaceNotice?> get() = NO_LOST_WORKSPACE

    /** The lost-workspace pane closed (Open <next>, Discard, or the user moved on). */
    fun dismissLostWorkspace() {}

    /**
     * "Add server" step 1: normalizes [address] (`https://` assumed, path dropped) and checks `GET /api/v1/health`.
     * Shows the indeterminate indicator and "Checking <host>…" while it runs. Never throws.
     *
     * Example: `when (val check = backend.checkServer("hiki.home.arpa")) { is ServerCheck.Found -> showServerCard(check) ... }`.
     */
    suspend fun checkServer(address: String): ServerCheck

    /**
     * "Continue in browser": the browser sign-in with PKCE (A36). Opens the system browser on the server's
     * `/login/app`, calls [onWaiting] with its URL ("Waiting for your browser…", "Open browser again"), waits up to 10
     * minutes, exchanges the code and stores the session in the platform's token store. Then the workspaces are
     * fetched. Cancel the calling coroutine for Cancel. The web app gets [SignInOutcome.NotAvailable].
     *
     * On a server this device already knows, the account that signs in in the browser is resumed if it is one of the
     * server's accounts here, and added as another account otherwise ([addAccount]).
     */
    suspend fun signIn(server: ServerCheck.Found, onWaiting: (url: String) -> Unit = {}): SignInOutcome

    /**
     * "Sign in" on a signed-out account (the banner, the dialog, the settings): the browser sign-in again with
     * `login_hint` = the known username. [serverKey] is the account's key ([SignedOutState.accountKey],
     * [ServerSummary.accountKey]; a server key names the server's first account). The same account resumes syncing the
     * same local databases ("Signed in to Hiki at home. 3 changes synced."); another account is refused
     * ([SignInOutcome.DifferentAccount]) and its new session ended at once: adding accounts is [addAccount]'s. On the web
     * this leaves the app for the server's `/login` page (the cookie session) and never returns.
     */
    suspend fun signInAgain(serverKey: String, onWaiting: (url: String) -> Unit = {}): SignInOutcome

    /**
     * "Sign out" on this device (`POST /session/logout`, the token deleted; on the web the server also clears the session
     * cookie). [serverKey] is the account's key (a server key names its first account); the server's other accounts
     * stay signed in. With [removeLocalData] ("Also remove <name>'s pages from this device") every local database of
     * that account is deleted, unsynced changes included; otherwise they stay and sync after signing in again as the
     * same account. Works offline (the token is deleted anyway).
     */
    suspend fun signOut(serverKey: String, removeLocalData: Boolean): SignOutOutcome

    /** "Remove from this device": signs out if needed, deletes the server's databases and forgets the server. */
    suspend fun removeServer(serverKey: String)

    /** The Account group and "Account & security" rows (`GET /me`). */
    suspend fun account(serverKey: String): AccountCallResult<AccountDetails>

    /** "Your devices" (`GET /sessions`); this device first. Hidden while signed out. */
    suspend fun devices(serverKey: String): AccountCallResult<List<DeviceSummary>>

    /** "Sign out" on one device row (`DELETE /sessions/{id}`): [AccountCallResult.Refused] `notFound` if it ended already. */
    suspend fun signOutDevice(serverKey: String, sessionId: String): AccountCallResult<Int>

    /** "Sign out of all other devices" (`POST /sessions/revoke-others`): how many were signed out. */
    suspend fun signOutOtherDevices(serverKey: String): AccountCallResult<Int>

    /**
     * The switcher's workspaces of [serverKey] (member ones, then guest ones as "Shared with me"). With [refresh] it asks
     * the server (`GET /workspaces`) and updates the registry; offline or signed out it answers from the registry.
     */
    suspend fun workspaces(serverKey: String, refresh: Boolean = true): AccountCallResult<List<WorkspaceEntry>>

    /**
     * Asks the open account's server for its workspace list again, in the background (the switcher opened; the backend
     * itself also asks at start and when the sync socket reconnects), so workspaces added on the server show up.
     * Throttled; never blocks. Returns the refresh's job, or null when nothing was asked.
     */
    fun refreshOpenAccountWorkspaces(): kotlinx.coroutines.Job? = null

    /**
     * "New shared workspace…" (`POST /workspaces`; M9.1: always a shared workspace of the server's organization, no
     * owner choice) with [orgAccess] (`open`, `closed`, `private`; null: the server's default, Closed). [organizationId]
     * is sent when known (the switcher's [SwitcherSection.shared]); servers since M9.1 ignore it. Open it with
     * [openWorkspace]. [AccountCallResult.Refused] `cannotCreateWorkspaces` when only admins may create workspaces.
     *
     * Example: `backend.createWorkspace(accountKey, "Engineering", section.shared?.organizationId, "closed")`.
     */
    suspend fun createWorkspace(serverKey: String, name: String, organizationId: String? = null, orgAccess: String? = null): AccountCallResult<WorkspaceEntry>

    /**
     * "Browse <server> workspaces" → Join (M8.6, A9 `orgAccess` Open; `POST /api/v1/w/{id}/join`): joins an Open
     * shared workspace with its join role, lists it in the switcher and answers its entry
     * (open it with [openWorkspace]). [AccountCallResult.Refused] `needsInvitation` for a Closed workspace, `notFound`
     * for one that went away or became Private.
     */
    suspend fun joinWorkspace(serverKey: String, workspaceId: String): AccountCallResult<WorkspaceEntry>

    /**
     * The browser URL of the organization's administration (the `adminUrl` the server answers: `/admin/o/{id}` before
     * M9.1, inside the one admin area `/admin…` since) when the account administers the server's organization
     * ([OrganizationWorkspaces.administers]); null otherwise. Settings → Administration opens it when the account isn't
     * a server admin (who gets the server's admin area itself).
     */
    fun organizationAdminUrl(serverKey: String, organizationId: String): String? = null

    /**
     * The browser URL Workspace settings → Public site's "Manage addresses" opens (docs/publish.md §11.4):
     * `/admin/publishing/addresses`, which lands an Owner or Admin on the organization's Settings › Addresses, offers
     * the admin account Switch account, and a signed-out browser the sign-in card first. Null where
     * [organizationAdminUrl] is.
     */
    fun organizationAddressesUrl(serverKey: String, organizationId: String): String? = null

    /**
     * Workspace settings → General → Name (ui-app-identity.md §3; workspace Admins): `PATCH /api/v1/w/{id}`, saved on
     * blur or Enter. [AccountCallResult.Done] carries the renamed entry (the registry, header and switcher update);
     * [AccountCallResult.Refused] `invalidName` (empty, over 100 characters, control characters) or `readOnly`
     * (not an Admin); [AccountCallResult.NoAccount] for servers without accounts (local mode can't rename).
     *
     * Example: `when (val result = backend.renameWorkspace(key, id, field.text)) { is AccountCallResult.Refused -> field.error = "Use a shorter name" ... }`.
     */
    suspend fun renameWorkspace(serverKey: String, workspaceId: String, name: String): AccountCallResult<WorkspaceEntry>

    /**
     * Workspace settings → General → "Allow publishing" (docs/publish.md §1 "Who may publish"; off by default, decided
     * 2026-11-28): the workspace's own switch and whether the server or organization overrules it, from
     * `GET /api/v1/w/{id}/publish`. [AccountCallResult.NoAccount] for servers without accounts (no publishing there).
     */
    suspend fun publishingSetting(accountKey: String, workspaceId: String): AccountCallResult<PublishingSetting> = AccountCallResult.NoAccount

    /**
     * Turns the workspace's "Allow publishing" on or off: `PUT /api/v1/w/{id}/publish/settings` (workspace Admins;
     * [AccountCallResult.Refused] `needsAdmin` otherwise). Off stops new publishes; published sites stay up.
     */
    suspend fun setPublishingAllowed(accountKey: String, workspaceId: String, allowed: Boolean): AccountCallResult<Unit> = AccountCallResult.NoAccount

    /**
     * Opens (or switches to) a workspace: closes nothing itself; returns where its database is and how it syncs, sets
     * [currentWorkspace] and remembers it as last opened. The platform closes the current session and opens the new
     * one. Null if the workspace isn't known.
     */
    suspend fun openWorkspace(serverKey: String, workspaceId: String): WorkspaceOpening?

    /**
     * Opens [accountKey]'s last opened workspace (else its first shown one): switching to an account after signing out
     * of another, or when Add server names a server already on this device. Null if the account has none to open.
     */
    suspend fun openAccount(accountKey: String): WorkspaceOpening? {
        val section = switcher.value.firstOrNull { it.server.accountKey == accountKey } ?: return null
        val workspaceId = section.listedWorkspaces.firstOrNull()?.id ?: return null
        return openWorkspace(accountKey, workspaceId)
    }

    /**
     * After the lost-workspace dialog (and Export my changes): deletes the workspace's local database (the most complete
     * purge, A21) and forgets it. The session on it is closed first (through the platform's host). If it was open,
     * [currentWorkspace] moves to another workspace of the server, or null.
     */
    suspend fun discardLostWorkspace(event: WorkspaceLostEvent): Boolean

    /** The browser URL of an account page (`https://host/account/2fa`) or Administration; null without an account. */
    fun browserPageUrl(serverKey: String, page: AccountPage): String?

    // -------------------------------------------------------------------------------------------------------------
    // App identity (ui-app-identity.md): the sign-in card, the sidebar footer, the switcher, workspace icons.

    /**
     * The sign-in card: [AppSignInState.NotSignedIn] (one button) → [beginSignIn] / [beginSignInAgain] →
     * [AppSignInState.WaitingForBrowser] (with `cancel()` and `reopenBrowser()`) → [AppSignInState.SignedIn] or
     * [AppSignInState.Failed] (with the reason); [resetSignIn] shows the button again.
     *
     * Example: `when (val state = backend.signInState.collectAsState().value) { is AppSignInState.WaitingForBrowser -> Waiting(onCancel = state::cancel, onReopen = state::reopenBrowser) ... }`.
     */
    val signInState: StateFlow<AppSignInState>

    /** The card's button for a checked server ([checkServer] → [ServerCheck.Found]): runs [signIn] into [signInState]. */
    fun beginSignIn(server: ServerCheck.Found)

    /** The card's button for a signed-out server: runs [signInAgain] into [signInState]. */
    fun beginSignInAgain(serverKey: String)

    /** Back to [AppSignInState.NotSignedIn] (cancels a sign-in that is still waiting). */
    fun resetSignIn()

    /**
     * The sidebar footer and header: the signed-in user (initials for the avatar), the open workspace (name, icon hash
     * or initials), its organization (`organizationLabel`: the name, or "Personal"), and the status: signed out with
     * the reason first, else the open workspace's sync (up to date, syncing, offline with N changes, needs attention,
     * local only). Null before a workspace is open.
     *
     * Example: `backend.currentIdentity.collectAsState().value?.let { Footer(it.user?.displayName, it.workspace.name, it.organizationLabel, it.status) }`.
     */
    val currentIdentity: StateFlow<CurrentIdentity?>

    /**
     * The workspace switcher: one [SwitcherSection] per **account** (a server with two accounts here has two sections,
     * [SwitcherSection.server] being each account's row): personal workspaces, each organization's workspaces (M8.6),
     * and Shared with me (guest access). From the registry, so it works offline; [workspaces] with `refresh` updates
     * it. [accountSwitcher] groups the same sections by server.
     */
    val switcher: StateFlow<List<SwitcherSection>>

    /**
     * The image to draw for a workspace (header, switcher): its icon, fetched with the session's credential and cached
     * by hash per server, or its initials (no icon, offline without a cached copy, an error). Guests get the icon too
     * (since 2026-11-17). [serverKey] is the account's key (a server key names its first account).
     */
    suspend fun workspaceIcon(serverKey: String, workspaceId: String): WorkspaceIconImage

    /**
     * "Change icon…" (workspace Admins): uploads [upload], the 256 × 256 pixels the app prepared from the picked image
     * ([io.hiki.core.accounts.IconUploadFormat]; deploy.md D1: the server never decodes image files, see
     * `prepareIconUpload`). [IconChange.Refused] carries the problem for the text; [IconChange.NotAllowed] for non-admins.
     */
    suspend fun setWorkspaceIcon(serverKey: String, workspaceId: String, upload: ByteArray): IconChange

    /** "Remove icon" (workspace Admins): back to initials. */
    suspend fun removeWorkspaceIcon(serverKey: String, workspaceId: String): IconChange

    // -------------------------------------------------------------------------------------------------------------
    // Several servers and several accounts per server (the user's decision of 2026-11-17; desktop and Android).

    /**
     * What this app may do with servers and accounts: the desktop and Android add servers and accounts; the web app
     * served by a Hiki server shows its home server only, with one account per browser ([AccountCapabilities.homeServerOnly]).
     * The screens hide "Add server" and "Add account" when they are false.
     */
    val capabilities: AccountCapabilities get() = AccountCapabilities()

    /**
     * The switcher grouped as **server → account → personal / organization / shared-with-me workspaces**, with "Add
     * account" per server ([SwitcherServer.canAddAccount]) and "Add server" ([AccountSwitcher.canAddServer]), the active
     * account marked ([SwitcherAccount.isActive]). From the registry, so it works offline; it changes on sign-in,
     * sign-out, switching and workspace refreshes.
     *
     * Example: `backend.accountSwitcher.collectAsState().value.servers.forEach { server -> server.accounts.forEach { account -> Group("${server.displayName} · @${account.summary.account?.username}") { account.section.personal.forEach(::Item) } } }`.
     */
    val accountSwitcher: StateFlow<AccountSwitcher>

    /**
     * "Add account" on a server this device knows ([SwitcherServer.canAddAccount]): the browser sign-in on that server
     * without a username hint (the server's confirm page offers "Use another account"). A user who isn't one of the
     * server's accounts here becomes a new account with its own token and databases; one who is resumes that account.
     * [serverKey] is the server's key. [SignInOutcome.NotAvailable] where [AccountCapabilities.canAddAccounts] is false.
     */
    suspend fun addAccount(serverKey: String, onWaiting: (url: String) -> Unit = {}): SignInOutcome

    /** The sign-in card's state machine over [addAccount] (like [beginSignInAgain]). */
    fun beginAddAccount(serverKey: String)

    /**
     * "Remove this account from this device": signs the account out ([signOut] with its data removed: its databases are
     * deleted, unsynced changes included) and forgets it. The server's other accounts stay; the server itself stays
     * listed (with an account to sign in) when it was its only account. [accountKey] as [ServerSummary.accountKey].
     */
    suspend fun removeAccount(accountKey: String)

    // -------------------------------------------------------------------------------------------------------------
    // Settings (the Settings dialog, 2026-11-17). [serverKey] as elsewhere: an account key, or a server key for its
    // first account.

    /**
     * Settings → Server: the server's `/health` facts (name, version, mode) and its image, or null for an unknown server.
     * Needs no account. Default: null (an implementation without it shows what [servers] knows).
     */
    suspend fun serverInfo(serverKey: String): ServerInfo? = null

    /**
     * The full workspace's **Storage** row (ui-storage.md): usage and quota, which the server sends only to workspace
     * Admins and server admins ([AccountCallResult.Refused] for everyone else). Default: [AccountCallResult.Unavailable].
     */
    suspend fun workspaceStorage(serverKey: String, workspaceId: String): AccountCallResult<io.hiki.core.accounts.WorkspaceStorage> = AccountCallResult.Unavailable

    /** Settings → Members: the workspace's members (members only; guests get [AccountCallResult.Refused] `notFound`). */
    suspend fun members(serverKey: String, workspaceId: String): AccountCallResult<WorkspaceMembers> = AccountCallResult.Unavailable

    /**
     * "Add people" (Admins): the user with exactly [username], as [role]; `notFound` for an unknown username. In an
     * organization workspace someone outside the organization joins as its guest; refusal `guestsNotAllowed` (2026-11-17).
     * Making them a member of the organization is People → Make member (2026-12-01).
     */
    suspend fun addMember(serverKey: String, workspaceId: String, username: String, role: MemberRole): AccountCallResult<WorkspaceMembers> =
        AccountCallResult.Unavailable


    /** A member's role (Admins); `notPossible` for the owner. */
    suspend fun changeMemberRole(serverKey: String, workspaceId: String, userId: String, role: MemberRole): AccountCallResult<WorkspaceMembers> =
        AccountCallResult.Unavailable

    /** "Remove from workspace" (Admins); `notPossible` for the owner. */
    suspend fun removeMember(serverKey: String, workspaceId: String, userId: String): AccountCallResult<WorkspaceMembers> =
        AccountCallResult.Unavailable

    /**
     * Settings → Members & Groups (ui-groups.md §1, M8.7): the group, member and block API of [workspaceId] for the
     * account [accountKey]; null on servers without accounts. Default: null (Settings then shows the members-only page).
     *
     * Example: `backend.groupsBackend(identity.accountKey, workspace.id)?.workspaceGroups()`.
     */
    suspend fun groupsBackend(accountKey: String, workspaceId: String): io.hiki.app.groups.GroupsBackend? = null

    /**
     * Account → Agents and the agents of Who has access (ui-agents.md §2, §4, M9.6): the caller's agents API on
     * [accountKey]'s server; null on servers without accounts. Default: null (no Agents item).
     */
    suspend fun agentsBackend(accountKey: String): io.hiki.app.agents.AgentsBackend? = null

    /**
     * The share API of [workspaceId] for [accountKey] (Workspace settings → Sharing → Share links, ui-share.md §7);
     * null on servers without accounts. Default: null (no Share links page).
     */
    suspend fun shareBackend(accountKey: String, workspaceId: String): io.hiki.app.sharing.ShareBackend? = null

    /**
     * Publishing without an open session's pages (docs/publish.md §11.5): Workspace settings → Public site lists the
     * workspace's sites and edits page addresses through it; it never gathers pages to publish. Null where Share is
     * hidden (servers without accounts).
     */
    suspend fun publishSitesBackend(accountKey: String, workspaceId: String): io.hiki.app.publish.PublishBackend? = null

    // -------------------------------------------------------------------------------------------------------------
    // Consent (ui-groups.md §5, accounts.md §7a GR5): New, Hide, Browse's "Hidden by you", Shared with me.

    /**
     * **Hide** (§5.2): `PUT /api/v1/me/hidden/workspaces/{id}`. The workspace leaves the switcher on all the user's
     * devices and stops syncing; when it is the open one the app opens another workspace and deletes the local copy
     * (the caller asked to export unsynced changes first). Refused `ownWorkspace` for the user's own personal workspace.
     */
    suspend fun hideWorkspace(accountKey: String, workspaceId: String): AccountCallResult<HiddenWorkspaceOutcome> = AccountCallResult.Unavailable

    /** **Show** in Browse, and the hide snackbar's Undo: `DELETE /api/v1/me/hidden/workspaces/{id}`; it syncs again. */
    suspend fun showWorkspace(accountKey: String, workspaceId: String): AccountCallResult<Unit> = AccountCallResult.Unavailable

    /**
     * The banner's **Got it** (§5.1 A): `POST /api/v1/me/seen/workspaces/{id}` (already sent when it was opened) and the
     * banner goes away on this device.
     */
    suspend fun acknowledgeNewWorkspace(accountKey: String, workspaceId: String) {}

    /** The rail's Shared with me (A25 (45)): the account's kept links that work now; empty without accounts. */
    suspend fun keptLinks(accountKey: String): AccountCallResult<List<io.hiki.core.accounts.KeptLinkSummary>> = AccountCallResult.Done(emptyList())

    /** × on a kept link: `DELETE /api/v1/links/{id}/keep`. */
    suspend fun forgetKeptLink(accountKey: String, linkId: String): AccountCallResult<Unit> = AccountCallResult.Unavailable

    /**
     * Raised once per server message `{"me":{"hiddenChanged":v}}` for an account (another device hid or showed
     * something), after the workspace list was fetched again. The rail's Shared with me refreshes on it.
     */
    val consentChanges: kotlinx.coroutines.flow.SharedFlow<String> get() = NO_CONSENT_CHANGES

    /**
     * The account's Inbox (notifications-api.md §8; ui-inbox.md): one repository per signed-in account, its local set
     * kept beside the account's preferences and wiped on sign-out. Null without accounts or while signed out.
     */
    fun inbox(accountKey: String): io.hiki.app.inbox.InboxRepository? = null

    /**
     * The account's reminders endpoints (docs/scheduler.md §2.6, `RemindersApi`); null without accounts or while signed
     * out (local workspaces show dates only, "Reminders need a Hiki server").
     */
    fun reminders(accountKey: String): io.hiki.app.reminders.RemindersRemote? = null

    /** The account's own preferences (`GET /api/v1/me/preferences`, ui-settings.md §8.2); [AccountCallResult.NoAccount] without accounts. */
    suspend fun preferences(accountKey: String): AccountCallResult<io.hiki.core.accounts.PreferencesResponse> = AccountCallResult.NoAccount

    /** Changes the account's preferences (`PATCH /api/v1/me/preferences`): the server keeps the last write it receives. */
    suspend fun changePreferences(accountKey: String, patch: io.hiki.core.accounts.PreferencesPatch): AccountCallResult<io.hiki.core.accounts.PreferencesResponse> =
        AccountCallResult.NoAccount

    /** The account's words, turned-off rules and languages of the spell checker (`GET /api/v1/me/spelling`, ui-settings.md §8.2a). */
    suspend fun spelling(accountKey: String): AccountCallResult<io.hiki.core.accounts.SpellingResponse> = AccountCallResult.NoAccount

    /** Changes them (`PATCH /api/v1/me/spelling`); the answer is what the server has afterwards. */
    suspend fun changeSpelling(accountKey: String, patch: io.hiki.core.accounts.SpellingPatch): AccountCallResult<io.hiki.core.accounts.SpellingResponse> =
        AccountCallResult.NoAccount
}

private val NO_CONSENT_CHANGES: kotlinx.coroutines.flow.SharedFlow<String> = kotlinx.coroutines.flow.MutableSharedFlow()

/**
 * What the app may do with servers and accounts ([AccountBackend.capabilities]). The web app served by a Hiki server
 * uses [homeServerOnly]: its own server through the browser's cookie session, one account per browser profile. A later
 * universal web client (accounts.md "Hosted web client (planned)") turns both on and adds other servers through the
 * token strategy.
 */
data class AccountCapabilities(
    /** "Add server…" is offered. */
    val canAddServers: Boolean = true,
    /** "Add account" is offered on servers that have accounts. */
    val canAddAccounts: Boolean = true,
) {
    companion object {
        /** The web app served by its home server: that server only, one account (its cookie). */
        val homeServerOnly = AccountCapabilities(canAddServers = false, canAddAccounts = false)
    }
}

/** One account in the grouped switcher: its row ([summary]), its workspaces grouped ([section]), and whether it is open. */
data class SwitcherAccount(
    val summary: ServerSummary,
    val section: SwitcherSection,
    /** True for the account whose workspace is open in this window (it syncs live; the others sync in the background). */
    val isActive: Boolean,
) {
    val accountKey: String get() = summary.accountKey
}

/** One server in the grouped switcher, with its accounts on this device in the order added. */
data class SwitcherServer(
    val serverKey: String,
    val kind: ServerKind,
    val origin: String,
    val host: String,
    /** The server's name ("Hiki at home") or its host. */
    val displayName: String,
    val accounts: List<SwitcherAccount>,
    /** "Add account" is offered (a hosted server, and [AccountCapabilities.canAddAccounts]). */
    val canAddAccount: Boolean,
)

/** The switcher grouped by server, then account ([AccountBackend.accountSwitcher]). */
data class AccountSwitcher(
    val servers: List<SwitcherServer>,
    /** "Add server…" is offered ([AccountCapabilities.canAddServers]). */
    val canAddServer: Boolean,
) {
    /** The active account, or null before a workspace is open. */
    val activeAccount: SwitcherAccount? get() = servers.firstNotNullOfOrNull { server -> server.accounts.firstOrNull { it.isActive } }

    companion object {
        /** No servers yet. */
        val Empty = AccountSwitcher(emptyList(), canAddServer = true)

        /**
         * Groups the per-account [sections] (in the backend's order: servers as added, then each server's accounts) by
         * server. [activeAccountKey] marks the open account. Pure; tested.
         */
        fun of(sections: List<SwitcherSection>, activeAccountKey: String?, capabilities: AccountCapabilities): AccountSwitcher {
            val servers = sections.groupBy { it.server.serverKey }.map { (serverKey, accountSections) ->
                val first = accountSections.first().server
                SwitcherServer(
                    serverKey = serverKey,
                    kind = first.kind,
                    origin = first.origin,
                    host = first.host,
                    displayName = first.displayName,
                    accounts = accountSections.map { section -> SwitcherAccount(section.server, section, section.server.accountKey == activeAccountKey) },
                    canAddAccount = capabilities.canAddAccounts && first.kind == ServerKind.Hosted,
                )
            }
            return AccountSwitcher(servers, capabilities.canAddServers)
        }
    }
}
