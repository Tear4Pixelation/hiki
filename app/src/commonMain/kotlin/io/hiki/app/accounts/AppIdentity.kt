package io.hiki.app.accounts

import io.hiki.core.accounts.ImageRefusals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlin.time.Instant

/*
 * App identity (the sidebar header, footer and switcher, and the sign-in card; hiki/docs/ui-app-identity.md): the
 * observable states and value types of [AccountBackend]'s identity members.
 */

// ---------------------------------------------------------------------------------------------------------------
// The sign-in card.

/**
 * The sign-in card's state (one button that opens the system browser, then "waiting", then signed in):
 * [NotSignedIn] → [AccountBackend.beginSignIn] → [WaitingForBrowser] → [SignedIn] or [Failed]; [Failed] and
 * [SignedIn] go back to [NotSignedIn] with [AccountBackend.resetSignIn].
 */
sealed interface AppSignInState {
    /** The card with its button ("Continue in browser" / "Sign in"). */
    data object NotSignedIn : AppSignInState

    /**
     * "Waiting for your browser…": the browser shows the server's page; the app listens for its answer (10 minutes).
     * [cancel] stops waiting ([Failed] with [SignInFailure.Cancelled]); [reopenBrowser] opens [url] again ("Open browser
     * again"; false if no browser could be opened).
     */
    class WaitingForBrowser(
        val serverName: String,
        /** The `/login/app` URL (no secret in it: only the PKCE challenge and the state). */
        val url: String,
        private val onCancel: () -> Unit,
        private val onReopen: () -> Boolean,
    ) : AppSignInState {
        fun cancel() = onCancel()

        fun reopenBrowser(): Boolean = onReopen()

        /**
         * The device name the server's approve page shows ("…then approve jan-thinkpad."): the `device` parameter of
         * [url], or null when the URL has none (a stub).
         */
        val deviceName: String? get() = queryParameter(url, "device")

        override fun toString(): String = "WaitingForBrowser($serverName)"
    }

    /** "Signed in to": the server and the account, then the workspaces. */
    data class SignedIn(val server: ServerSummary, val workspaces: List<WorkspaceEntry>) : AppSignInState

    /** The card shows [reason]'s text with "Try again". */
    data class Failed(val reason: SignInFailure) : AppSignInState
}

/** The percent-decoded value of query parameter [name] in [url], or null. */
internal fun queryParameter(url: String, name: String): String? {
    val query = url.substringAfter('?', missingDelimiterValue = "").substringBefore('#')
    val raw = query.split('&').firstOrNull { it.substringBefore('=') == name }?.substringAfter('=', missingDelimiterValue = "") ?: return null
    return percentDecode(raw)
}

private fun percentDecode(text: String): String {
    val bytes = ArrayList<Byte>(text.length)
    var i = 0
    while (i < text.length) {
        val character = text[i]
        when {
            character == '+' -> bytes += ' '.code.toByte()
            character == '%' && i + 2 <= text.lastIndex -> {
                val decoded = text.substring(i + 1, i + 3).toIntOrNull(16)
                if (decoded != null) {
                    bytes += decoded.toByte()
                    i += 2
                } else {
                    bytes += '%'.code.toByte()
                }
            }
            else -> character.toString().encodeToByteArray().forEach { bytes += it }
        }
        i++
    }
    return bytes.toByteArray().decodeToString()
}

/** Why a sign-in didn't complete (the texts of ui-login.md §4). */
sealed interface SignInFailure {
    /** "Sign-in cancelled" (in the browser or the app). */
    data object Cancelled : SignInFailure

    /** "Sign-in timed out". */
    data object TimedOut : SignInFailure

    /** No browser could be opened: show [url] to copy. */
    data class BrowserUnavailable(val url: String) : SignInFailure

    /** "That's a different account… Sign in as @[expectedUsername] to keep syncing them." */
    data class DifferentAccount(val expectedUsername: String) : SignInFailure

    /** "Too many attempts from your network. Try again in 1:48." */
    data class RateLimited(val retryAfterSeconds: Long?) : SignInFailure

    /** The web app signs in on the server's own page instead. */
    data object NotAvailable : SignInFailure

    /** "Something went wrong. Try again" ([detail] for logs; never a secret). */
    data class Error(val detail: String) : SignInFailure
}

/**
 * Runs the sign-in card's state machine over a suspending sign-in ([AccountBackend.signIn] / [AccountBackend.signInAgain]),
 * shared by the real backend and the stub. One sign-in at a time; a new one cancels the old.
 */
class SignInCard(private val scope: CoroutineScope, private val openBrowser: (String) -> Boolean) {
    private val mutableState = MutableStateFlow<AppSignInState>(AppSignInState.NotSignedIn)
    private var job: Job? = null

    val state: StateFlow<AppSignInState> = mutableState.asStateFlow()

    /** Starts [signIn] (which calls its `onWaiting` with the URL once the browser is open). */
    fun begin(serverName: String, signIn: suspend (onWaiting: (String) -> Unit) -> SignInOutcome) {
        job?.cancel()
        mutableState.value = AppSignInState.NotSignedIn
        lateinit var started: Job
        started = scope.launch {
            val outcome = try {
                signIn { url ->
                    mutableState.value = AppSignInState.WaitingForBrowser(serverName, url, onCancel = { cancel(started) }, onReopen = { openBrowser(url) })
                }
            } catch (cancellation: kotlinx.coroutines.CancellationException) {
                if (job === started) mutableState.value = AppSignInState.Failed(SignInFailure.Cancelled)
                throw cancellation
            }
            mutableState.value = stateOf(outcome)
        }
        job = started
    }

    /** Back to the card's button (after [AppSignInState.Failed] or [AppSignInState.SignedIn]). Cancels a running sign-in. */
    fun reset() {
        val running = job
        job = null
        running?.cancel()
        mutableState.value = AppSignInState.NotSignedIn
    }

    private fun cancel(started: Job) {
        if (job !== started) return
        started.cancel()
        mutableState.value = AppSignInState.Failed(SignInFailure.Cancelled)
    }

    companion object {
        fun stateOf(outcome: SignInOutcome): AppSignInState = when (outcome) {
            is SignInOutcome.SignedIn -> AppSignInState.SignedIn(outcome.server, outcome.workspaces)
            SignInOutcome.Cancelled -> AppSignInState.Failed(SignInFailure.Cancelled)
            SignInOutcome.TimedOut -> AppSignInState.Failed(SignInFailure.TimedOut)
            is SignInOutcome.BrowserUnavailable -> AppSignInState.Failed(SignInFailure.BrowserUnavailable(outcome.url))
            is SignInOutcome.DifferentAccount -> AppSignInState.Failed(SignInFailure.DifferentAccount(outcome.expectedUsername))
            is SignInOutcome.RateLimited -> AppSignInState.Failed(SignInFailure.RateLimited(outcome.retryAfterSeconds))
            SignInOutcome.NotAvailable -> AppSignInState.Failed(SignInFailure.NotAvailable)
            is SignInOutcome.Failed -> AppSignInState.Failed(SignInFailure.Error(outcome.detail))
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------
// Workspace icons.

/** Initials for an icon or avatar: the first letters of the first two words ("Team notes" → "TN", "jan" → "J"). */
fun initialsOf(name: String): String {
    val words = name.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    val letters = words.take(2).mapNotNull { word -> word.firstOrNull { it.isLetterOrDigit() } }
    return letters.joinToString("").uppercase().ifEmpty { "?" }
}

/** What to draw for a workspace: its uploaded icon, or its initials. */
sealed interface WorkspaceIconImage {
    /** A 256 × 256 PNG ([hash] identifies it; the same hash is the same image). */
    class Image(val png: ByteArray, val hash: String) : WorkspaceIconImage {
        override fun equals(other: Any?): Boolean = other is Image && other.hash == hash
        override fun hashCode(): Int = hash.hashCode()
        override fun toString(): String = "Image($hash)"
    }

    /** No icon, a guest, or offline without a cached copy. */
    data class Initials(val text: String) : WorkspaceIconImage
}

/** Why an icon upload was refused (422 [ImageRefusals]). */
enum class IconProblem {
    /** "That file is 2.4 MB. Use an image up to 1 MB" ([IconChange.Refused.bytes]). */
    TooLarge,

    /** "Use a PNG, JPEG or WebP image" (also an animated WebP, or a file with data after the image's end). */
    UnsupportedType,

    /** "Use a PNG, JPEG or WebP image (that was an SVG)". */
    Svg,

    /** "That image is too large (over 8000 × 8000 pixels)", or a crop outside it. */
    TooManyPixels,

    /** "That file isn't a readable image". */
    Undecodable,

    /** The workspace is over its storage limit (413 `quotaExceeded`, ui-storage.md): the crop stays for a later try. */
    QuotaExceeded,

    Unknown;

    companion object {
        fun of(code: String?): IconProblem = when (code) {
            ImageRefusals.TOO_LARGE -> TooLarge
            ImageRefusals.UNSUPPORTED_TYPE -> UnsupportedType
            ImageRefusals.SVG -> Svg
            ImageRefusals.TOO_MANY_PIXELS -> TooManyPixels
            ImageRefusals.UNDECODABLE -> Undecodable
            io.hiki.core.sync.SyncErrors.QUOTA_EXCEEDED -> QuotaExceeded
            else -> Unknown
        }
    }
}

/** A square crop of the uploaded image, in its pixels. */
data class IconCrop(val x: Int, val y: Int, val size: Int)

/** The answer of setting or removing a workspace icon. */
sealed interface IconChange {
    /** Done: [workspace] carries the new icon (or none). */
    data class Done(val workspace: WorkspaceEntry) : IconChange

    /** The image was refused; [bytes] is its size for [IconProblem.TooLarge]. */
    data class Refused(val problem: IconProblem, val bytes: Long?) : IconChange

    /** Only workspace Admins change the icon (403 `readOnly`). */
    data object NotAllowed : IconChange

    data class SignedOut(val state: SignedOutState) : IconChange

    /** Offline or the server failed. */
    data object Unavailable : IconChange
}

/** Icon images by hash, per server (a new upload has a new hash, so entries never go stale). */
interface IconCache {
    suspend fun get(serverKey: String, hash: String): ByteArray?

    suspend fun put(serverKey: String, hash: String, png: ByteArray)
}

/** An [IconCache] in memory (the web, tests); at most [capacity] images. */
class InMemoryIconCache(private val capacity: Int = 64) : IconCache {
    private val images = LinkedHashMap<String, ByteArray>()

    override suspend fun get(serverKey: String, hash: String): ByteArray? = images["$serverKey/$hash"]

    override suspend fun put(serverKey: String, hash: String, png: ByteArray) {
        images["$serverKey/$hash"] = png
        while (images.size > capacity) images.remove(images.keys.first())
    }
}

// ---------------------------------------------------------------------------------------------------------------
// The sidebar footer: the current identity.

/** The signed-in user as the footer shows them; [initials] stand in for an avatar. */
data class IdentityUser(val displayName: String, val username: String, val initials: String)

/** The open workspace as the header and footer show it; [iconHash] null: draw [initials]. */
data class IdentityWorkspace(val id: String?, val name: String, val initials: String, val iconHash: String?)

/** The sync and sign-in status next to the identity (ui-sync.md's indicator states plus signed out). */
sealed interface IdentityStatus {
    /** No server: pages stay on this device. */
    data object LocalOnly : IdentityStatus

    data class UpToDate(val lastSyncedAt: Instant?) : IdentityStatus

    data class Syncing(val pendingChanges: Int) : IdentityStatus

    /** "Offline · 3 changes on this device". */
    data class Offline(val pendingChanges: Int, val lastSyncedAt: Instant?) : IdentityStatus

    /** Sync stopped for another reason (update, workspace changed) or refused changes wait ([unsavedChanges]). */
    data class NeedsAttention(val pendingChanges: Int, val unsavedChanges: Int) : IdentityStatus

    /** The workspace is over its storage limit (ui-storage.md): "Workspace full · 4 changes waiting on this device". */
    data class WorkspaceFull(val pendingChanges: Int) : IdentityStatus

    /** Signed out, with the reason (takes precedence: editing goes on, sync waits for signing in again). */
    data class SignedOut(val state: SignedOutState) : IdentityStatus
}

/**
 * The sidebar footer (and header): who is signed in ([user], null for servers without accounts), which workspace is
 * open, its organization ([organizationLabel]: the organization's name, or "Personal"), and the status.
 */
data class CurrentIdentity(
    val serverKey: String,
    val serverName: String,
    val user: IdentityUser?,
    val workspace: IdentityWorkspace,
    /** The organization's name for an organization workspace (M8.6), null for a personal one. */
    val organizationName: String?,
    val status: IdentityStatus,
    /** The open workspace's account ([ServerSummary.accountKey]): the key for its Sign out, Sign in again and devices. */
    val accountKey: String = serverKey,
) {
    /** What the footer writes under the workspace: the organization, or "Personal". */
    val organizationLabel: String get() = organizationName ?: PERSONAL_LABEL

    companion object {
        const val PERSONAL_LABEL = "Personal"
    }
}

// ---------------------------------------------------------------------------------------------------------------
// The workspace switcher.

/**
 * The shared workspaces of the server's organization in the switcher (M9.1, ui-agents.md §5: one server is one
 * organization, listed under the server's name without an organization level): the shared workspaces the account is
 * in ([workspaces]), the Open ones it could join ([joinable]: "Browse <server> workspaces", shown only when not
 * empty) and the Closed ones it isn't in ([closed]: listed in Browse with "Ask an admin to add you"). [myRole] is
 * `owner`, `admin` or `member`; [canCreateWorkspaces] says whether "New shared workspace…" may succeed;
 * [administers] (Owner or Admin) offers the admin area in Settings → Administration.
 */
data class OrganizationWorkspaces(
    val organizationId: String?,
    val organizationName: String,
    val workspaces: List<WorkspaceEntry>,
    val myRole: String? = null,
    val canCreateWorkspaces: Boolean = false,
    val administers: Boolean = false,
    val joinable: List<DirectoryEntry> = emptyList(),
    val closed: List<DirectoryEntry> = emptyList(),
    /** The organization's workspaces the user hid (ui-groups.md §5.3 "Hidden by you"): not in [workspaces]. */
    val hidden: List<WorkspaceEntry> = emptyList(),
) {
    /** "Browse <organization> workspaces" shows when either list has something; its hint counts both (§5.3). */
    val browseCount: Int get() = joinable.size + hidden.size
}

/** A workspace of an organization the account isn't in (M8.6): join it ([joinable]) or ask an admin (Closed). */
data class DirectoryEntry(
    val accountKey: String,
    val id: String,
    val name: String,
    val organizationId: String,
    val joinable: Boolean,
) {
    /** The avatar's stand-in: the first letters of the name. */
    val initials: String get() = initialsOf(name)
}

/** What the switcher needs of one organization of an account (from the server's `organizations`, kept offline). */
data class OrganizationInfo(
    val id: String,
    val name: String,
    val myRole: String,
    val canCreateWorkspaces: Boolean,
    val administers: Boolean,
)

/**
 * One account's part of the switcher (A36; [server] is that account's row, [ServerSummary.accountKey]). Without an
 * organization level (M9.1, ui-agents.md §5): the [personal] workspaces first (the account's own one, tagged
 * **Personal**, then any other non-shared workspace it is a member of), then the [shared] workspaces of the server's
 * organization under the server's name ([sharedLabel]) with Browse, then **Shared with me** (guest access).
 */
data class SwitcherSection(
    val server: ServerSummary,
    val personal: List<WorkspaceEntry>,
    /** The server's organization and its shared workspaces; null when the account has none (no accounts, guest only). */
    val shared: OrganizationWorkspaces?,
    val sharedWithMe: List<WorkspaceEntry>,
    /**
     * Hidden workspaces outside the server's organization (someone's personal workspace, a guest workspace): the
     * switcher's "Hidden workspaces" and Shared with me's "1 hidden" list them (ui-groups.md §5.3, §5.4).
     */
    val hidden: List<WorkspaceEntry> = emptyList(),
) {
    /** The shared workspaces the account is in (empty without [shared]). */
    val sharedWorkspaces: List<WorkspaceEntry> get() = shared?.workspaces.orEmpty()

    /** Every workspace the switcher lists, in its order: personal, shared, Shared with me (not the hidden ones). */
    val listedWorkspaces: List<WorkspaceEntry> get() = personal + sharedWorkspaces + sharedWithMe

    /** The shared workspaces' group label and Browse's name: the server's name ("Ontic"; ui-agents.md §5). */
    val sharedLabel: String get() = server.displayName

    /**
     * A server with accounts (hosted, or the web app's own), where personal and shared workspaces differ: only there
     * does the switcher tag the personal workspace (not "This computer" or a local server).
     */
    val hasAccounts: Boolean get() = server.kind == ServerKind.Hosted || server.kind == ServerKind.Web

    companion object {
        /**
         * Groups [entries] of [server] (pure; tested). The account's own personal workspace first, otherwise sorted by
         * name in each group. Every organization workspace goes into the one [shared] group (M9.1: one server is one
         * organization; should an older server still answer several, they merge), which exists whenever [organizations]
         * names one or a shared workspace is listed, with the [directory] entries (joinable Open ones and Closed ones).
         */
        fun of(
            server: ServerSummary,
            entries: List<WorkspaceEntry>,
            organizations: List<OrganizationInfo> = emptyList(),
            directory: List<DirectoryEntry> = emptyList(),
        ): SwitcherSection {
            val byName = compareBy<WorkspaceEntry> { it.name.lowercase() }
            // Hidden ones leave the switcher (§5.2); Browse lists them.
            val hiddenEntries = entries.filter { it.hidden }
            val members = entries.filter { !it.isGuest && !it.hidden }
            val sharedWorkspaces = members.filter { it.ownerKind == OWNER_KIND_ORG }.sortedWith(byName)
            val hiddenShared = hiddenEntries.filter { !it.isGuest && it.ownerKind == OWNER_KIND_ORG }.sortedWith(byName)
            val organization = organizations.sortedBy { it.name.lowercase() }.firstOrNull()
            val sample = sharedWorkspaces.firstOrNull() ?: hiddenShared.firstOrNull()
            val listed = directory.sortedBy { it.name.lowercase() }
            val shared = if (organization == null && sample == null && listed.isEmpty()) {
                null
            } else {
                OrganizationWorkspaces(
                    organizationId = organization?.id ?: sample?.organizationId ?: listed.firstOrNull()?.organizationId,
                    organizationName = organization?.name ?: sample?.organizationName ?: server.displayName,
                    workspaces = sharedWorkspaces,
                    myRole = organization?.myRole,
                    canCreateWorkspaces = organizations.any { it.canCreateWorkspaces },
                    administers = organizations.any { it.administers },
                    joinable = listed.filter { it.joinable },
                    closed = listed.filter { !it.joinable },
                    hidden = hiddenShared,
                )
            }
            return SwitcherSection(
                server = server,
                personal = members.filter { it.ownerKind != OWNER_KIND_ORG }.sortedWith(compareByDescending<WorkspaceEntry> { it.isMyPersonal }.then(byName)),
                shared = shared,
                sharedWithMe = entries.filter { it.isGuest && !it.hidden }.sortedWith(byName),
                hidden = hiddenEntries.filter { it.isGuest || it.ownerKind != OWNER_KIND_ORG }.sortedWith(byName),
            )
        }

        /** `WorkspaceSummary.ownerKind` of an organization workspace. */
        const val OWNER_KIND_ORG = "org"
    }
}

/**
 * The [SwitcherSection] of the **account** whose workspace is open ([AccountBackend.currentWorkspace]; the server's
 * first account when the opening names only a server), or the first section before any workspace was opened, or null
 * without servers. Updates with both flows. (The approved switcher showed only this; since multi-account the TEMPORARY
 * grouped switcher draws [AccountBackend.accountSwitcher] instead.)
 *
 * Example: `val section by backend.currentServerSwitcher(scope).collectAsState()`; draw `section?.personal`,
 * `section?.shared` and `section?.sharedWithMe`.
 */
fun AccountBackend.currentServerSwitcher(scope: CoroutineScope): StateFlow<SwitcherSection?> =
    kotlinx.coroutines.flow.combine(switcher, currentWorkspace) { sections, current ->
        sections.firstOrNull { it.server.accountKey == current?.accountKey }
            ?: sections.firstOrNull { it.server.serverKey == current?.serverKey }
            ?: sections.firstOrNull()
    }.stateIn(scope, kotlinx.coroutines.flow.SharingStarted.Eagerly, null)
