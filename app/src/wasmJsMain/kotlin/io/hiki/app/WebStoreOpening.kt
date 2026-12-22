@file:OptIn(ExperimentalWasmJsInterop::class)

package io.hiki.app

import io.hiki.app.accounts.AccountCapabilities
import io.hiki.app.accounts.AccountRegistry
import io.hiki.app.accounts.ClientDatabaseFiles
import io.hiki.app.accounts.ClientDatabaseNames
import io.hiki.app.accounts.CookieSignInPlatform
import io.hiki.app.accounts.HikiAccountBackend
import io.hiki.app.accounts.NoTokenStore
import io.hiki.app.accounts.RememberedStart
import io.hiki.app.accounts.ServerKind
import io.hiki.app.accounts.StartPreparation
import io.hiki.app.accounts.WebIdentityPlatform
import io.hiki.app.accounts.WorkspaceOpening
import io.hiki.app.data.HikiSession
import io.hiki.app.data.KeyValueStorage
import io.hiki.app.identity.AppAccounts
import io.hiki.app.identity.FirstRunFlag
import io.hiki.app.sync.SyncTarget
import io.hiki.core.sync.SyncApi
import io.hiki.storage.DatabaseWorkerException
import io.hiki.storage.HikiStore
import io.hiki.storage.SqliteHikiStore
import io.hiki.storage.SyncCredentials
import io.hiki.storage.TabSlots
import io.hiki.storage.WebDatabaseFiles
import io.hiki.storage.accounts.ServerHealth
import io.hiki.storage.openWebStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.await
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds
import kotlin.js.Promise

/** The server's sign-in page (plain HTML, so password managers can fill the password or the token). */
private const val SIGN_IN_PATH = "/login"

/** [fetchHikiMode]'s answer when the health check got none (never a server's mode: those are plain words). */
private const val UNREACHABLE = "!unreachable"

/**
 * The `mode` of this page's origin's Hiki health check (`local` or `hosted`), an empty string when the origin isn't
 * a Hiki server (the web app is served by a Hiki server, or by a development server), or [UNREACHABLE] when nothing
 * answered (offline, or a 5xx from the proxy in front of a stopped server).
 */
private fun fetchHikiMode(healthPath: String): Promise<JsString> = js(
    """fetch(healthPath, { cache: 'no-store', credentials: 'same-origin' })
        .then((response) => response.ok
            ? response.json().catch(() => null)
                .then((body) => (body && body.status === 'ok') ? String(body.mode || 'local') : '')
            : (response.status >= 500 ? '!unreachable' : ''))
        .catch(() => '!unreachable')""",
)

private suspend fun probeHealth(): HealthProbe = when (val answer = fetchHikiMode(SyncApi.HEALTH_PATH).await<JsString>().toString()) {
    "" -> HealthProbe.NotHiki
    UNREACHABLE -> HealthProbe.Unreachable
    else -> HealthProbe.Answered(answer)
}

/**
 * [probeHealth] for a start that already knows its server's mode ([rememberedMode] not null): the browser says it is
 * offline, or no answer within [KNOWN_MODE_HEALTH_WAIT_MILLIS], counts as [HealthProbe.Unreachable], so the remembered
 * mode starts the local data at once (docs/web-load-perf.md: a server that doesn't answer, rather than a failing
 * request, held the start for the browser's own timeout, a minute or more). Without a remembered mode it waits as before:
 * a first start must learn the mode.
 */
private suspend fun probeHealthForStart(rememberedMode: String?): HealthProbe {
    if (rememberedMode == null) return probeHealth()
    if (!browserOnline() || serverUnansweredAtLoad()) return HealthProbe.Unreachable
    return withTimeoutOrNull(KNOWN_MODE_HEALTH_WAIT_MILLIS) { probeHealth() } ?: HealthProbe.Unreachable
}

/** How long a start with a remembered mode waits for the health check (it answers in milliseconds when reachable). */
private const val KNOWN_MODE_HEALTH_WAIT_MILLIS = 3_000L

/**
 * hiki-loader.js: the page itself came from the service worker's cache only after the server didn't answer for
 * seconds (a network that reaches nothing). The start then doesn't wait for the server again.
 */
private fun serverUnansweredAtLoad(): Boolean = js("window.hikiServerUnanswered === true")

/** With [serverUnansweredAtLoad], how long the start still waits for `/me` (a known account opens meanwhile as offline). */
private val UNANSWERED_SESSION_CHECK_WAIT = 1.seconds

/** `navigator.onLine`: false means surely offline (true can still be a network that doesn't reach the server). */
private fun browserOnline(): Boolean = js("navigator.onLine !== false")

private fun currentOrigin(): String = js("window.location.origin")

private fun navigateTo(path: String): Unit = js("window.location.assign(path)")

/** Leaves the app for the server's sign-in page (after it, the server redirects back to the app at `/`). */
internal fun openSignInPage() = navigateTo(SIGN_IN_PATH)

/**
 * The cookie strategy's sign-in ([CookieSignInPlatform]): the home server's `/login` with `next=/` (back to the app) and
 * the known username as `login_hint`. The page unloads; the app starts again signed in.
 */
internal object WebCookieSignIn : CookieSignInPlatform {
    override fun openSignInPage(loginHint: String?) {
        val hint = loginHint?.let { "&login_hint=" + encodeUriComponent(it) }.orEmpty()
        navigateTo("$SIGN_IN_PATH?next=%2F$hint")
    }
}

private fun encodeUriComponent(text: String): String = js("encodeURIComponent(text)")

/**
 * The web's OPFS databases of this tab's slot for the accounts backend: no rename in the SAH pool, so a legacy file is
 * mapped in place. Only the slot's own pool: deleting a database (Hide, a lost workspace, Sign out and remove) deletes
 * this slot's copy; another slot's copy goes when that slot handles the same event, or with the slot when it is stale.
 */
private class WebClientDatabaseFiles(
    private val files: WebDatabaseFiles,
    /** The start's prepared database (P7), open in the slot's worker: file work waits for it, and closes it to touch it. */
    private val preparation: StartPreparation<HikiStore>? = null,
) : ClientDatabaseFiles {
    private suspend fun ready(name: String?, touchesFile: Boolean) {
        val prepared = preparation ?: return
        if (prepared.isFinished) return
        prepared.awaitSettled()
        if (touchesFile && name == prepared.remembered.databaseName) prepared.discard()
    }

    override suspend fun exists(name: String): Boolean {
        ready(name, touchesFile = false)
        return name in files.fileNames()
    }

    override suspend fun delete(name: String): Boolean {
        ready(name, touchesFile = true)
        files.delete(name)
        return name !in files.fileNames()
    }

    override suspend fun rename(from: String, to: String): Boolean = false

    override suspend fun hasPendingJournal(name: String): Boolean = false

    override suspend fun storedWorkspaceId(name: String): String? {
        ready(name, touchesFile = true)
        return files.storedWorkspaceId(name)
    }

    override suspend fun storedOwnerUserId(name: String): String? {
        ready(name, touchesFile = true)
        return files.storedOwnerUserId(name)
    }

    // A worker of its own can't read a database while the open session's worker holds the slot's pool: on a switch it
    // waited ~5 s for the pool and gave up. [openWebSession] checks the owner on the database it opens instead.
    override val ownerCheckedOnOpen: Boolean = true
}

/**
 * How the web app starts: the accounts backend of its **home server** (null when the page isn't served by a Hiki
 * server: local only on the legacy database), the account screens' [accounts] (hosted mode only: a local-mode server
 * has no accounts, and the web app keeps its plain header there), and the workspace to open first ([initial]).
 */
internal class WebStart(
    val backend: HikiAccountBackend?,
    val accounts: AppAccounts?,
    val initial: WorkspaceOpening,
    /** The remembered workspace prepared during the account check (P7), until [takePrepared] or [discardPrepared]. */
    private val preparation: StartPreparation<HikiStore>? = null,
) {
    /**
     * The prepared store when [opening] is the workspace it was prepared for and the account check confirmed the same
     * signed-in account ([RememberedStart.confirmedBy], read from the registry as `/me` left it); otherwise it is
     * closed unused and the opening goes today's way. Only the first opening can get it.
     */
    suspend fun takePrepared(opening: WorkspaceOpening, localStorage: KeyValueStorage): HikiStore? =
        preparation?.take(opening, AccountRegistry(localStorage).state.value)

    /** Closes the prepared store unused (the start changes course before opening it). */
    suspend fun discardPrepared() {
        preparation?.discard()
    }

    /** Whether a prepared store may still be open in the slot's worker. */
    val holdsPrepared: Boolean get() = preparation?.isFinished == false
}

/**
 * docs/web-load-perf.md P7: when this browser remembers a signed-in account on its home server, its last workspace is
 * opened (the slot's worker, migrations, checks) and its page tree and first page are read into memory while the start
 * asks `/health` and `/me`. Nothing of it reaches the UI, the accessibility tree, the title or the console (a quiet
 * open, no timing lines) before [WebStart.takePrepared] sees `/me` confirm the same account. Never for a database the
 * registry lists as removed, a retired account, a signed-out one, or a server not in hosted mode.
 */
private fun prepareRememberedWorkspace(localStorage: KeyValueStorage, uiScope: CoroutineScope, slot: Int): StartPreparation<HikiStore>? {
    val state = AccountRegistry(localStorage).state.value
    val server = state.servers.firstOrNull { it.serverKey == ClientDatabaseNames.WEB_SERVER_KEY } ?: return null
    if (server.mode != ServerHealth.MODE_HOSTED) return null
    val remembered = RememberedStart.of(state, ClientDatabaseNames.WEB_SERVER_KEY) ?: return null
    val firstPageId = io.hiki.app.data.PersistedSidebarLocalSettings(localStorage).lastOpenedPageId.value?.let { io.hiki.core.model.PageId(it.value) }
    val preparing = uiScope.async {
        try {
            val store = openWebStore(remembered.databaseName, poolName = TabSlots.poolName(slot), reuseWorker = true, quiet = true)
            try {
                (store as? SqliteHikiStore)?.preloadTree(firstPageId)
            } catch (failure: Throwable) {
                store.close()
                throw failure
            }
            store
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            // Silent: today's path opens it again and reports what fails.
            null
        }
    }
    return StartPreparation(remembered, preparing) { store -> store.close() }
}

/**
 * Prepares the web app's accounts (M8.4b; the account screens since 2026-11-17). The web app is one copy of the
 * universal client whose **home server** (this page's origin) is the first and, for now, only server
 * ([AccountCapabilities.homeServerOnly]): it signs in with the **same-origin cookie strategy** (the server's `/login`,
 * the HttpOnly session cookie, one account per browser profile), never a token. Other servers would be added with the
 * token strategy later (accounts.md "Hosted web client (planned)"); [HikiAccountBackend] already keeps a list of
 * servers and accounts, so that is a switch, not a restructuring.
 *
 * The databases are OPFS files per account and workspace (`client-web-<workspaceId>.db` for the first account); the
 * pre-M8.4b `hiki-client.db` stays the database of its workspace. Only a tab holding a slot's Web Lock calls this,
 * with that [slot]: its databases are the slot's own (docs/operations.md §5.4); the accounts registry is shared.
 *
 * Offline (the page from the service worker, docs/deploy.md "Offline web app") the health check gets no answer; the
 * mode the registry remembers starts the same accounts and databases as online ([webStartMode]), and the calls to the
 * server fail as they do when the connection drops later.
 */
internal suspend fun prepareWebStart(localStorage: KeyValueStorage, uiScope: CoroutineScope, slot: Int): WebStart {
    val preparation = prepareRememberedWorkspace(localStorage, uiScope, slot)
    return try {
        prepareWebStart(localStorage, uiScope, slot, preparation).also { start ->
            if (start.backend == null) preparation?.discard()
        }
    } catch (failure: Throwable) {
        withContext(NonCancellable) { preparation?.discard() }
        throw failure
    }
}

private suspend fun prepareWebStart(
    localStorage: KeyValueStorage,
    uiScope: CoroutineScope,
    slot: Int,
    preparation: StartPreparation<HikiStore>?,
): WebStart {
    val rememberedMode = AccountRegistry(localStorage).server(ClientDatabaseNames.WEB_SERVER_KEY)?.mode
    val mode = webStartMode(probeHealthForStart(rememberedMode), rememberedMode)
    StartupMarks.mark("health-answered")
    val legacy = WorkspaceOpening(ClientDatabaseNames.WEB_SERVER_KEY, null, null, ClientDatabaseNames.LEGACY_WEB_NAME, syncTarget = null)
    if (mode == null) return WebStart(backend = null, accounts = null, initial = legacy)
    val backend = HikiAccountBackend(
        settings = localStorage,
        tokenStore = NoTokenStore,
        databaseFiles = WebClientDatabaseFiles(WebDatabaseFiles(TabSlots.poolName(slot)), preparation),
        // The web app signs in on its home server's own /login page (cookie), never with an app session.
        signInPlatform = null,
        scope = uiScope,
        capabilities = AccountCapabilities.homeServerOnly,
        cookieSignIn = WebCookieSignIn,
    )
    if (serverUnansweredAtLoad()) backend.knownSessionCheckWait = UNANSWERED_SESSION_CHECK_WAIT
    val serverKey = backend.registerLocalServer(
        kind = ServerKind.Web,
        baseUrl = currentOrigin(),
        credentials = SyncCredentials.BrowserSession(),
        legacyDatabaseName = ClientDatabaseNames.LEGACY_WEB_NAME,
        serverKey = ClientDatabaseNames.WEB_SERVER_KEY,
        mode = mode,
    )
    // A hosted server has no single-workspace paths: there the legacy database stays local (never synced, never uploaded).
    val opening = backend.startWorkspace(serverKey)
        ?: if (mode == ServerHealth.MODE_HOSTED) legacy else legacy.copy(syncTarget = SyncTarget(currentOrigin(), SyncCredentials.BrowserSession(), signInUrl = SIGN_IN_PATH))
    val accounts = if (mode == ServerHealth.MODE_HOSTED) {
        // The web app never shows first run: it is served by its server, so the choice is made.
        val firstRun = FirstRunFlag(localStorage).also { it.complete() }
        AppAccounts(backend, WebIdentityPlatform, firstRun)
    } else {
        null
    }
    return WebStart(backend, accounts, opening, preparation)
}

/**
 * Opens the session of [opening] on its OPFS database in [slot]'s pool (only the tab holding that slot's Web Lock). A
 * database worker that fails or doesn't answer becomes a message with **Try again** ([UserFacingOpenException]), never
 * a blank window.
 *
 * [relocateIfForeign] is the owner check of security review S1 on the opened database ([ClientDatabaseFiles.ownerCheckedOnOpen]):
 * given the owner the database recorded, it answers the opening to use instead when the file is another user's (the
 * file is closed unused, and the fresh database opens), or null to go on.
 */
internal suspend fun openWebSession(
    opening: WorkspaceOpening,
    localStorage: KeyValueStorage,
    uiScope: CoroutineScope,
    slot: Int,
    relocateIfForeign: (suspend (opening: WorkspaceOpening, storedOwner: String?) -> WorkspaceOpening?)? = null,
    /** [opening]'s database already open (the start's prepared one, P7); the owner check below still runs on it. */
    preparedStore: HikiStore? = null,
): HikiSession {
    val timing = WebTiming("open ${opening.databaseName}")
    val store = preparedStore ?: try {
        openWebStore(opening.databaseName, poolName = TabSlots.poolName(slot), reuseWorker = true)
    } catch (failure: DatabaseWorkerException) {
        throw databaseWorkerFailure(failure)
    }
    timing.mark("store open")
    StartupMarks.mark("store-open")
    if (relocateIfForeign != null && store is SqliteHikiStore) {
        val replacement = try {
            relocateIfForeign(opening, store.syncStorage.ownerUserId())
        } catch (failure: Throwable) {
            store.close()
            throw failure
        }
        if (replacement != null) {
            store.close()
            return openWebSession(replacement, localStorage, uiScope, slot, relocateIfForeign = null)
        }
        timing.mark("owner checked")
    }
    return HikiSession.open(store, localStorage, uiScope, syncTarget = opening.syncTarget).also {
        timing.mark("session open")
        StartupMarks.mark("session-open")
    }
}

/**
 * `?debugTiming` in the address: the switch's and the session opening's steps go to the console with the milliseconds
 * since [label] started (off by default; for measuring on a device, e.g. the iPad offline).
 */
internal class WebTiming(private val label: String) {
    private val started = nowMillis()

    fun mark(step: String) {
        if (debugTimingRequested) println("Hiki timing: $label: $step after ${(nowMillis() - started).toLong()} ms")
    }

    private companion object {
        val debugTimingRequested: Boolean by lazy { debugTimingInAddress() }
    }
}

private fun nowMillis(): Double = js("performance.now()")

/**
 * [StartupMarks] as `performance.mark("hiki:<name>")` (docs/web-load-perf.md; read them with
 * `performance.getEntriesByType('mark')`), and on the console with `?debugTiming`.
 */
internal fun installStartupMarks() {
    val log = debugTimingInAddress()
    StartupMarks.sink = { name ->
        performanceMark("hiki:" + name)
        if (log) println("Hiki timing: mark $name at ${nowMillis().toLong()} ms")
    }
}

private fun performanceMark(name: String): Unit = js("{ try { performance.mark(name); } catch (unavailable) {} }")

private fun debugTimingInAddress(): Boolean = js("new URLSearchParams(window.location.search).has('debugTiming')")

/** What the user sees when the database worker failed ([DatabaseWorkerException]); the detail goes to the console. */
internal fun databaseWorkerFailure(failure: DatabaseWorkerException): UserFacingOpenException {
    consoleError("Hiki: ${failure.message}")
    return UserFacingOpenException(
        title = "Hiki couldn't start its database",
        message = "The browser didn't run Hiki's database. Try again, or reload the page. " +
            "If it keeps happening, the browser's console has the details.",
        canRetry = true,
        cause = failure,
    )
}

internal fun consoleError(message: String): Unit = js("console.error(message)")
