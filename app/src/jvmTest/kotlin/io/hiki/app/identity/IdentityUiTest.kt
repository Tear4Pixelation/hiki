package io.hiki.app.identity

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import io.hiki.app.accounts.AppSignInState
import io.hiki.app.accounts.ServerCheck
import io.hiki.app.accounts.SignInOutcome
import io.hiki.app.accounts.SignedOutReason
import io.hiki.app.accounts.StubAccountBackend
import io.hiki.app.data.InMemoryKeyValueStorage
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.shell.AppShell
import io.hiki.app.shell.ShellShortcuts
import io.hiki.app.sidebar.InMemoryPageTreeStore
import io.hiki.app.sidebar.InMemorySidebarLocalSettings
import io.hiki.app.sidebar.PageId
import io.hiki.app.sidebar.SidebarController
import io.hiki.app.sidebar.SidebarNode
import io.hiki.app.sync.SyncDetails
import io.hiki.app.sync.SyncIndicator
import io.hiki.app.theme.HikiTheme
import io.hiki.app.ui.TrackInputModality
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The identity flows against the TEMPORARY [StubAccountBackend] through [AccountsRoot] (the app's real root): first run
 * → Add server → browser sign-in → workspace; the switcher; Sign out → the sign-in card → signed in again; the
 * "Sync stopped" banner for a session revoked elsewhere.
 */
@OptIn(ExperimentalTestApi::class)
class IdentityUiTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun cancelScope() = scope.cancel()

    private val hiki = ServerCheck.Found("https://hiki.home.arpa", "hiki.home.arpa", "Hiki at home", "0.8.2", insecureHttp = false)

    private object NoPicker : IdentityPlatform {
        override suspend fun pickImage(): PickedImage? = null

        override val deviceWord: String = "computer"
    }

    private fun signedIn(backend: StubAccountBackend): String = runBlocking {
        val serverKey = (backend.signIn(hiki) as SignInOutcome.SignedIn).server.serverKey
        backend.openWorkspace(serverKey, "acme-wiki")
        serverKey
    }

    /** [details]: the open session's sync details as [io.hiki.app.HikiApp] passes them; null: a fixed count of 3. */
    private fun ComposeUiTest.showRoot(accounts: AppAccounts, details: (() -> StateFlow<SyncDetails>?)? = null) {
        setContent {
            HikiTheme(darkTheme = false) {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    TrackInputModality {
                        val pendingChanges = if (details != null) rememberPendingChanges(details()) else remember { { 3 } }
                        AccountsRoot(accounts, pendingChanges = pendingChanges) { identity, _ ->
                            val store = remember { InMemoryPageTreeStore(listOf(SidebarNode(PageId("inbox"), "Inbox", "inbox"))) }
                            val settings = remember { InMemorySidebarLocalSettings() }
                            val controller = remember { SidebarController(store, settings, PageId("inbox"), scope) }
                            AppShell(store, settings, controller, workspaceName = "Workspace", shortcuts = remember { ShellShortcuts() }, identity = identity)
                        }
                    }
                }
            }
        }
    }

    private fun ComposeUiTest.waitForTag(tag: String) = waitUntil(timeoutMillis = 5_000) { onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty() }

    private fun ComposeUiTest.waitForText(text: String) = waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty() }

    @Test
    fun firstRunAddServerSignInOpensTheWorkspace() = runComposeUiTest {
        val backend = StubAccountBackend(signInDelayMillis = 100, scope = scope)
        val firstRun = FirstRunFlag(InMemoryKeyValueStorage())
        showRoot(AppAccounts(backend, NoPicker, firstRun))

        onNodeWithText("Welcome to Hiki").assertExists()
        onNodeWithTag("first-run-connect").performClick()
        onNodeWithTag("server-address").performTextInput("offline.example")
        onNodeWithTag("continue").performClick()
        waitForText("Can't reach offline.example. Check the address and your connection")

        // The stub finds any other address.
        onNodeWithTag("server-address").performTextReplacement("hiki.home.arpa")
        onNodeWithTag("continue").performClick()
        waitForText("Sign in with your browser")
        onNodeWithTag("continue-in-browser").performClick()
        waitForText("You're signed in")
        assertTrue(backend.signInState.value is AppSignInState.SignedIn)
        onNodeWithTag("done").performClick()
        waitForTag("user-row")
        assertFalse(firstRun.pending.value, "first run is done after signing in")
        val current = backend.currentWorkspace.value
        assertEquals("personal", current?.workspaceId, "the signed-in server's first workspace opens")
        assertEquals(AppSignInState.NotSignedIn, backend.signInState.value)
    }

    @Test
    fun firstRunLocalOnlyShowsTheWorkspace() = runComposeUiTest {
        val backend = StubAccountBackend(signInDelayMillis = 0, scope = scope)
        runBlocking { backend.openWorkspace("local", "personal") }
        val firstRun = FirstRunFlag(InMemoryKeyValueStorage())
        showRoot(AppAccounts(backend, NoPicker, firstRun))
        onNodeWithTag("first-run-local").performClick()
        waitForTag("user-row")
        assertFalse(firstRun.pending.value)
        onNodeWithText("This computer").assertExists()
    }

    /**
     * The user (2026-11-17): on this computer's workspace with a server added, the account menu switches ("Switch account
     * or server", not "Connect to a server…"), and the built-in server is "On this computer" in the menu and the switcher.
     */
    @Test
    fun onThisComputerWithAnotherServerTheMenuSwitches() = runComposeUiTest {
        val backend = StubAccountBackend(signInDelayMillis = 0, scope = scope)
        signedIn(backend)
        runBlocking { backend.openWorkspace("local", "personal") }
        showRoot(AppAccounts(backend, NoPicker, FirstRunFlag(InMemoryKeyValueStorage()).apply { complete() }))
        waitForTag("user-row")
        onNodeWithTag("user-row").performClick()
        waitForText("Switch account or server")
        assertTrue(onAllNodes(hasText("Connect to a server…")).fetchSemanticsNodes().isEmpty())
        onNodeWithText("Switch account or server").performClick()
        waitForTag("account-menu-server-local")
        onNode(hasTestTag("account-menu-server-local") and hasText("On this computer")).assertExists()
        assertTrue(onAllNodes(hasText("This computer only")).fetchSemanticsNodes().isEmpty())
    }

    /** The switcher's group of this computer's workspaces says "On this computer" next to another server. */
    @Test
    fun theSwitcherCallsTheBuiltInServerOnThisComputerNextToOthers() = runComposeUiTest {
        val backend = StubAccountBackend(signInDelayMillis = 0, scope = scope)
        signedIn(backend)
        showRoot(AppAccounts(backend, NoPicker, FirstRunFlag(InMemoryKeyValueStorage()).apply { complete() }))
        waitForTag("workspace-button")
        onNodeWithTag("workspace-button").performClick()
        waitForText("On this computer")
        assertTrue(onAllNodes(hasText("This computer only")).fetchSemanticsNodes().isEmpty())
    }

    /** With nothing but this computer, the item connects to a server and the built-in server is "This computer only". */
    @Test
    fun onlyThisComputerTheMenuConnects() = runComposeUiTest {
        val backend = StubAccountBackend(signInDelayMillis = 0, scope = scope)
        runBlocking { backend.openWorkspace("local", "personal") }
        showRoot(AppAccounts(backend, NoPicker, FirstRunFlag(InMemoryKeyValueStorage()).apply { complete() }))
        waitForTag("user-row")
        onNodeWithTag("user-row").performClick()
        waitForText("Connect to a server…")
        assertTrue(onAllNodes(hasText("Switch account or server")).fetchSemanticsNodes().isEmpty())
        assertEquals("This computer only", io.hiki.app.accounts.embeddedServerLabel(backend.servers.value))
    }

    @Test
    fun switcherOpensTheChosenWorkspace() = runComposeUiTest {
        val backend = StubAccountBackend(signInDelayMillis = 0, scope = scope)
        val serverKey = signedIn(backend)
        showRoot(AppAccounts(backend, NoPicker, FirstRunFlag(InMemoryKeyValueStorage()).apply { complete() }))
        waitForTag("workspace-button")
        onNodeWithText("Acme wiki").assertExists()
        onNodeWithTag("workspace-button").performClick()
        // "This computer only" and the hosted account: two accounts, so the TEMPORARY grouped switcher (multi-account),
        // whose items are tagged by account and workspace.
        waitForTag("switcher-workspace-$serverKey-personal")
        onNodeWithText("Hiki at home · @you").assertExists()
        onNodeWithTag("switcher-workspace-$serverKey-acme-wiki").assertIsSelected()
        // The same workspace id under the other account isn't the open one (unselected items carry no Selected value).
        onNodeWithTag("switcher-workspace-local-acme-wiki").assert(!androidx.compose.ui.test.isSelected())
        onNodeWithTag("switcher-workspace-$serverKey-personal").performClick()
        waitUntil(timeoutMillis = 5_000) { backend.currentWorkspace.value?.workspaceId == "personal" }
        assertEquals(serverKey, backend.currentWorkspace.value?.serverKey)
        // The footer says "Personal" for a personal workspace.
        waitForText("Personal")
    }

    /** ui-storage.md: a full workspace shows `cloud_off` (error) on the account row and "Workspace full" in the menu. */
    @Test
    fun aFullWorkspaceShowsOnTheAccountRowAndInTheMenu() = runComposeUiTest {
        val backend = StubAccountBackend(signInDelayMillis = 100, scope = scope)
        signedIn(backend)
        backend.setSyncStatus(io.hiki.app.accounts.IdentityStatus.WorkspaceFull(4))
        showRoot(AppAccounts(backend, NoPicker, FirstRunFlag(InMemoryKeyValueStorage()).apply { complete() }))
        waitForTag("user-row")
        onNodeWithTag("user-row-workspace-full", useUnmergedTree = true).assertExists()
        onNodeWithTag("user-row").performClick()
        waitForTag("account-menu-workspace-full")
        onNode(hasTestTag("account-menu-workspace-full") and hasText("Workspace full")).assertExists()
        onNodeWithText("4 changes waiting on this device", useUnmergedTree = true).assertExists()
    }

    @Test
    fun signOutShowsTheCardAndSigningInAgainReturns() = runComposeUiTest {
        val backend = StubAccountBackend(signInDelayMillis = 100, scope = scope)
        val serverKey = signedIn(backend)
        showRoot(AppAccounts(backend, NoPicker, FirstRunFlag(InMemoryKeyValueStorage()).apply { complete() }))
        waitForTag("user-row")
        onNodeWithTag("user-row").performClick()
        waitForTag("account-menu-sign-out")
        onNodeWithTag("account-menu-sign-out").performClick()
        waitForTag("sign-out-dialog")
        onNodeWithText("Sign out of Hiki at home?").assertExists()
        onNodeWithTag("also-remove").performClick()
        waitForText("Sign out and remove")
        // Untick: keep the pages.
        onNodeWithTag("also-remove").performClick()
        onNodeWithTag("confirm-sign-out").performClick()

        // This computer has workspaces: "Select account or server", then the signed-out account's card.
        openCardFromChooser(serverKey)
        onNodeWithText("Signed out of").assertExists()
        onNodeWithTag("sign-in-with-browser").performClick()
        waitForText("You're signed in")
        onNodeWithTag("done").performClick()
        waitForTag("user-row")
        assertEquals(null, backend.signedOut.value)
    }

    @Test
    fun revokedSessionShowsTheBannerNotTheCard() = runComposeUiTest {
        val backend = StubAccountBackend(signInDelayMillis = 100, scope = scope)
        val serverKey = signedIn(backend)
        showRoot(AppAccounts(backend, NoPicker, FirstRunFlag(InMemoryKeyValueStorage()).apply { complete() }))
        waitForTag("user-row")
        backend.simulateSessionEnded(serverKey, SignedOutReason.RevokedByUser, "Firefox on Linux")
        waitForTag("signed-out-banner")
        onNodeWithText("You were signed out from Firefox on Linux. 3 changes are waiting.").assertExists()
        assertTrue(onAllNodes(hasTestTag("account-card")).fetchSemanticsNodes().isEmpty(), "a revoked session keeps the workspace open")
        // Sign in from the banner: the browser waiting dialog (the stub answers after 100 ms), then the snackbar.
        onNodeWithTag("banner-sign-in").performClick()
        waitForText("Signed in to Hiki at home. 3 changes synced.")
        assertTrue(onAllNodes(hasTestTag("signed-out-banner")).fetchSemanticsNodes().isEmpty())
    }

    /**
     * The banner's count follows the session's sync details as they change: an edit made after the session ended (the
     * edit happens offline, nothing else on screen changes) shows "1 change is waiting." at once, and a new session's
     * details replace the old ones (the reader [AccountsRoot] keeps is the first one it got).
     */
    @Test
    fun theBannerCountsChangesMadeAfterTheSessionEnded() = runComposeUiTest {
        val backend = StubAccountBackend(signInDelayMillis = 100, scope = scope)
        val serverKey = signedIn(backend)
        val firstSession = MutableStateFlow(SyncDetails(SyncIndicator.Synced))
        var session by mutableStateOf<StateFlow<SyncDetails>?>(firstSession)
        showRoot(AppAccounts(backend, NoPicker, FirstRunFlag(InMemoryKeyValueStorage()).apply { complete() })) { session }
        waitForTag("user-row")
        backend.simulateSessionEnded(serverKey, SignedOutReason.RevokedByUser, "Firefox on Linux")
        waitForTag("signed-out-banner")
        onNodeWithText("You were signed out from Firefox on Linux.").assertExists()

        // An offline edit: only the sync details change.
        firstSession.value = firstSession.value.copy(indicator = SyncIndicator.Problem, pendingChanges = 1)
        waitForText("You were signed out from Firefox on Linux. 1 change is waiting.")
        firstSession.value = firstSession.value.copy(pendingChanges = 4)
        waitForText("You were signed out from Firefox on Linux. 4 changes are waiting.")

        // The workspace reopens with a new session: its count, not the old one's.
        session = MutableStateFlow(SyncDetails(SyncIndicator.Problem, pendingChanges = 2))
        waitForText("You were signed out from Firefox on Linux. 2 changes are waiting.")
        session = null
        waitForText("You were signed out from Firefox on Linux.")
    }

    @Test
    fun cancelInTheCardGoesBackAndTriesAgain() = runComposeUiTest {
        val backend = StubAccountBackend(signInDelayMillis = 20_000, scope = scope)
        val serverKey = signedIn(backend)
        runBlocking { backend.signOut(serverKey, removeLocalData = false) }
        showRoot(AppAccounts(backend, NoPicker, FirstRunFlag(InMemoryKeyValueStorage()).apply { complete() }))
        openCardFromChooser(serverKey)
        onNodeWithTag("sign-in-with-browser").performClick()
        waitForText("Waiting for your browser…")
        onNodeWithTag("cancel-sign-in").performClick()
        waitForText("Sign-in cancelled")
        onNodeWithTag("try-again").assertExists()
    }

    private val secondServer = ServerCheck.Found("https://hiki.work.example", "hiki.work.example", "Hiki at work", "0.8.2", insecureHttp = false)

    /** Signed in to two servers, the second one's workspace open; returns (first, second) account keys. */
    private fun twoServersSecondOpen(backend: StubAccountBackend): Pair<String, String> = runBlocking {
        val first = signedIn(backend)
        val second = (backend.signIn(secondServer) as SignInOutcome.SignedIn).server.accountKey
        backend.openWorkspace(second, "personal")
        first to second
    }

    /**
     * The user (2026-11-18): signed in to two servers, signed out of the open one. ui-settings.md §7.4: the other
     * signed-in account's workspace opens with "Signed out of …"; no sign-in card. The signed-out account is signed out.
     */
    @Test
    fun signingOutWithAnotherServerSignedInOpensThatServer() = runComposeUiTest {
        val backend = StubAccountBackend(signInDelayMillis = 0, scope = scope)
        val (first, second) = twoServersSecondOpen(backend)
        showRoot(AppAccounts(backend, NoPicker, FirstRunFlag(InMemoryKeyValueStorage()).apply { complete() }))
        waitForTag("user-row")
        onNodeWithTag("user-row").performClick()
        waitForTag("account-menu-sign-out")
        onNodeWithTag("account-menu-sign-out").performClick()
        waitForTag("sign-out-dialog")
        onNodeWithTag("confirm-sign-out").performClick()

        waitUntil(timeoutMillis = 5_000) { backend.currentWorkspace.value?.accountKey == first }
        waitForText("Signed out of Hiki at work")
        assertTrue(onAllNodes(hasText("You signed out")).fetchSemanticsNodes().isEmpty(), "no sign-in card while another account is signed in")
        assertEquals(SignedOutReason.SignedOutHere, backend.servers.value.first { it.accountKey == second }.signedOut?.reason)
    }

    /** On "Select account or server": taps [accountKey]'s row (a signed-out one) and waits for its sign-in card. */
    private fun ComposeUiTest.openCardFromChooser(accountKey: String) {
        waitForText("Select account or server")
        onNodeWithTag("account-chooser-$accountKey").performScrollTo().performClick()
        waitForText("You signed out")
    }

    /**
     * The user's report (2026-11-18): on the sign-in card after signing out, "Change" and the address of a server that is
     * already signed in here switched to it instead of "You're already connected".
     */
    @Test
    fun theSignInCardSwitchesToAServerAlreadySignedIn() = runComposeUiTest {
        val backend = StubAccountBackend(signInDelayMillis = 0, scope = scope)
        val (first, second) = twoServersSecondOpen(backend)
        // Signed out without moving on (as the installed app did).
        runBlocking { backend.signOut(second, removeLocalData = false) }
        showRoot(AppAccounts(backend, NoPicker, FirstRunFlag(InMemoryKeyValueStorage()).apply { complete() }))
        openCardFromChooser(second)
        onNodeWithText("Change").performClick()
        waitForTag("server-address")
        onNodeWithTag("server-address").performTextInput("hiki.home.arpa")
        onNodeWithTag("continue").performClick()

        waitUntil(timeoutMillis = 5_000) { backend.currentWorkspace.value?.accountKey == first }
        waitForTag("user-row")
        assertTrue(onAllNodes(hasText("You're already connected to hiki.home.arpa")).fetchSemanticsNodes().isEmpty())
        assertTrue(onAllNodes(hasText("You signed out")).fetchSemanticsNodes().isEmpty())
    }

    /** "Select account or server" → "This computer" opens this device's own workspaces (no other account signed in). */
    @Test
    fun theChooserOpensThisComputersWorkspaces() = runComposeUiTest {
        val backend = StubAccountBackend(signInDelayMillis = 0, scope = scope)
        val serverKey = signedIn(backend)
        runBlocking { backend.signOut(serverKey, removeLocalData = false) }
        showRoot(AppAccounts(backend, NoPicker, FirstRunFlag(InMemoryKeyValueStorage()).apply { complete() }))
        waitForText("Select account or server")
        onNodeWithText("This computer").assertExists()
        onNodeWithTag("account-chooser-this-device").performScrollTo().performClick()

        waitUntil(timeoutMillis = 5_000) { backend.currentWorkspace.value?.accountKey == "local" }
        waitForTag("user-row")
        assertTrue(onAllNodes(hasText("Select account or server")).fetchSemanticsNodes().isEmpty())
    }

    /**
     * The user (2026-11-18): the open account's server (a test server that no longer exists) is signed out and reopens
     * on every start, while another account is signed in. "Select account or server" shows instead of the card (no
     * silent switch at start): every account (the signed-out one marked), "This computer", "Add server"; one tap on the
     * signed-in one opens it.
     */
    @Test
    fun theChooserListsTheAccountsAndSwitches() = runComposeUiTest {
        val backend = StubAccountBackend(signInDelayMillis = 0, scope = scope)
        val (first, second) = twoServersSecondOpen(backend)
        runBlocking { backend.signOut(second, removeLocalData = false) }
        showRoot(AppAccounts(backend, NoPicker, FirstRunFlag(InMemoryKeyValueStorage()).apply { complete() }))
        waitForText("Select account or server")
        assertEquals(second, backend.currentWorkspace.value?.accountKey, "no silent switch at start")
        assertTrue(onAllNodes(hasText("You signed out")).fetchSemanticsNodes().isEmpty(), "the chooser, not the card")
        onNodeWithTag("account-chooser-$first").assertExists()
        onNodeWithTag("account-chooser-$second").assertExists()
        onNodeWithTag("account-chooser-remove-$second").assertExists()
        assertTrue(onAllNodes(hasTestTag("account-chooser-remove-$first")).fetchSemanticsNodes().isEmpty(), "only signed-out rows remove")
        onNodeWithText("Signed out").assertExists()
        onNodeWithTag("account-chooser-this-device").assertExists()
        onNodeWithTag("account-chooser-add-server").assertExists()
        onNodeWithTag("account-chooser-$first").performScrollTo().performClick()

        waitUntil(timeoutMillis = 5_000) { backend.currentWorkspace.value?.accountKey == first }
        waitForTag("user-row")
        assertTrue(onAllNodes(hasText("Select account or server")).fetchSemanticsNodes().isEmpty())
    }

    /** Tapping the signed-out account shows its sign-in card; its back arrow returns to the chooser. */
    @Test
    fun theChooserOpensTheSignedOutCardAndBack() = runComposeUiTest {
        val backend = StubAccountBackend(signInDelayMillis = 0, scope = scope)
        val (_, second) = twoServersSecondOpen(backend)
        runBlocking { backend.signOut(second, removeLocalData = false) }
        showRoot(AppAccounts(backend, NoPicker, FirstRunFlag(InMemoryKeyValueStorage()).apply { complete() }))
        openCardFromChooser(second)
        onNodeWithTag("sign-in-card-back").performClick()
        waitForText("Select account or server")
    }

    /** A signed-out row's remove (Settings' confirmation) removes the server here and opens the signed-in account. */
    @Test
    fun theChooserRemovesASignedOutServerAndMovesOn() = runComposeUiTest {
        val backend = StubAccountBackend(signInDelayMillis = 0, scope = scope)
        val (first, second) = twoServersSecondOpen(backend)
        runBlocking { backend.signOut(second, removeLocalData = false) }
        showRoot(AppAccounts(backend, NoPicker, FirstRunFlag(InMemoryKeyValueStorage()).apply { complete() }))
        waitForText("Select account or server")
        onNodeWithTag("account-chooser-remove-$second").performScrollTo().performClick()
        waitForTag("remove-server-dialog")
        onNodeWithText("Remove").performClick()

        waitUntil(timeoutMillis = 5_000) { backend.servers.value.none { it.accountKey == second } }
        waitUntil(timeoutMillis = 5_000) { backend.currentWorkspace.value?.accountKey == first }
        waitForTag("user-row")
        assertTrue(onAllNodes(hasText("Select account or server")).fetchSemanticsNodes().isEmpty())
    }

    /** Nothing else to choose (no other account, no workspaces on this computer): the sign-in card itself, no chooser. */
    @Test
    fun withNothingElseTheCardShows() = runComposeUiTest {
        val backend = StubAccountBackend(signInDelayMillis = 0, scope = scope)
        val serverKey = signedIn(backend)
        runBlocking {
            backend.removeServer("local")
            backend.signOut(serverKey, removeLocalData = false)
        }
        showRoot(AppAccounts(backend, NoPicker, FirstRunFlag(InMemoryKeyValueStorage()).apply { complete() }))
        waitForText("You signed out")
        assertTrue(onAllNodes(hasText("Select account or server")).fetchSemanticsNodes().isEmpty())
        assertTrue(onAllNodes(hasTestTag("sign-in-card-back")).fetchSemanticsNodes().isEmpty())
    }


    /**
     * M8.6, M9.1 (ui-agents.md §5): "Browse <server> workspaces" shows the Open workspace to join and the Closed one;
     * Join joins it and opens it.
     */
    @Test
    fun browsingAnOrganizationJoinsAnOpenWorkspace() = runComposeUiTest {
        val backend = StubAccountBackend(signInDelayMillis = 0, scope = scope)
        val serverKey = signedIn(backend)
        showRoot(AppAccounts(backend, NoPicker, FirstRunFlag(InMemoryKeyValueStorage()).apply { complete() }))
        waitForTag("workspace-button")
        onNodeWithTag("workspace-button").performClick()
        waitForTag("switcher-browse-$serverKey")
        onNodeWithTag("switcher-browse-$serverKey").performClick()
        waitForTag("browse-join-acme-handbook")
        onNodeWithText("Closed · ask an admin of", substring = true).assertExists()
        onNodeWithTag("browse-join-acme-handbook").performClick()
        waitUntil(timeoutMillis = 5_000) { backend.currentWorkspace.value?.workspaceId == "acme-handbook" }
        // Joined: it leaves Browse (only the Closed one is left, so the item goes away).
        onNodeWithTag("workspace-button").performClick()
        waitForTag("switcher-workspace-$serverKey-acme-handbook")
        assertTrue(onAllNodes(hasTestTag("switcher-browse-$serverKey")).fetchSemanticsNodes().isEmpty())
    }

    /**
     * The user's decision of 2026-11-17: a guest's workspace of an organization names the organization, in the switcher
     * ("Shared with me", the organization as the item's hint) and in the footer (not "Personal").
     */
    @Test
    fun aGuestSeesTheOrganizationsNameInTheSwitcherAndTheFooter() = runComposeUiTest {
        val backend = StubAccountBackend(signInDelayMillis = 0, scope = scope)
        val serverKey = signedIn(backend)
        showRoot(AppAccounts(backend, NoPicker, FirstRunFlag(InMemoryKeyValueStorage()).apply { complete() }))
        waitForTag("workspace-button")
        onNodeWithTag("workspace-button").performClick()
        waitForTag("switcher-workspace-$serverKey-shared")
        assertTrue(
            onAllNodes(hasText("Acme") and hasAnyAncestor(hasTestTag("switcher-workspace-$serverKey-shared")), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() ||
                onAllNodes(hasTestTag("switcher-workspace-$serverKey-shared") and hasText("Acme", substring = true)).fetchSemanticsNodes().isNotEmpty(),
            "the guest's workspace names its organization",
        )
        onNodeWithTag("switcher-workspace-$serverKey-shared").performClick()
        waitUntil(timeoutMillis = 5_000) { backend.currentIdentity.value?.workspace?.id == "shared" }
        assertEquals("Acme", backend.currentIdentity.value?.organizationLabel)
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("Acme")).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(serverKey, backend.currentWorkspace.value?.serverKey)
    }

    /**
     * M9.1 (ui-agents.md §5): the switcher lists the personal workspace first with the **Personal** tag, then the
     * shared workspaces (no organization level), and the tag stays off the shared ones.
     */
    @Test
    fun theSwitcherListsThePersonalWorkspaceFirstWithItsTag() = runComposeUiTest {
        val backend = StubAccountBackend(signInDelayMillis = 0, scope = scope)
        val serverKey = signedIn(backend)
        showRoot(AppAccounts(backend, NoPicker, FirstRunFlag(InMemoryKeyValueStorage()).apply { complete() }))
        waitForTag("workspace-button")
        onNodeWithTag("workspace-button").performClick()
        waitForTag("switcher-workspace-$serverKey-personal")
        val personalTop = onNodeWithTag("switcher-workspace-$serverKey-personal").fetchSemanticsNode().boundsInRoot.top
        val sharedTop = onNodeWithTag("switcher-workspace-$serverKey-acme-wiki").fetchSemanticsNode().boundsInRoot.top
        assertTrue(personalTop < sharedTop, "the personal workspace comes before the shared ones")
        assertEquals(
            1,
            onAllNodes(hasTestTag("personal-tag") and hasAnyAncestor(hasTestTag("switcher-workspace-$serverKey-personal")), useUnmergedTree = true).fetchSemanticsNodes().size,
            "the personal workspace carries the tag",
        )
        assertEquals(1, onAllNodes(hasTestTag("personal-tag"), useUnmergedTree = true).fetchSemanticsNodes().size, "only the personal workspace is tagged")
        // No organization group: the personal and shared workspaces sit in the account's one group, so the shared
        // workspace directly follows the personal one (no group label between them).
        assertTrue(onAllNodes(hasText("Acme · @", substring = true), useUnmergedTree = true).fetchSemanticsNodes().isEmpty(), "no organization group label")
    }

    /** M9.1: "New shared workspace…" has no owner choice; it offers who sees it and sends the server's organization. */
    @Test
    fun newSharedWorkspaceHasNoOwnerChoice() = runComposeUiTest {
        val backend = StubAccountBackend(signInDelayMillis = 0, scope = scope)
        signedIn(backend)
        showRoot(AppAccounts(backend, NoPicker, FirstRunFlag(InMemoryKeyValueStorage()).apply { complete() }))
        waitForTag("workspace-button")
        onNodeWithTag("workspace-button").performClick()
        waitForText("New shared workspace…")
        onNodeWithText("New shared workspace…").performClick()
        waitForTag("new-workspace-name")
        onNodeWithText("New shared workspace").assertExists()
        onNodeWithTag("new-workspace-name").performTextInput("Research")
        assertTrue(onAllNodes(hasText("Owner")).fetchSemanticsNodes().isEmpty(), "no owner label")
        assertTrue(onAllNodes(hasTestTag("new-workspace-owner-personal")).fetchSemanticsNodes().isEmpty(), "no owner rows")
        // Who sees it: Open, Closed (chosen) and Private, always.
        onNodeWithTag("new-workspace-access-closed").assertExists()
        onNodeWithTag("new-workspace-access-open").assertExists()
        // Decided 2026-11-17: the creator picks it.
        onNodeWithTag("new-workspace-access-private").performClick()
        onNodeWithTag("new-workspace-create").performClick()
        waitUntil(timeoutMillis = 5_000) { backend.createdWorkspaces.isNotEmpty() }
        assertEquals("Research", backend.createdWorkspaces.single().second)
        assertEquals("acme", backend.createdWorkspaces.single().third, "the server's organization is sent when known")
        assertEquals("private", backend.createdAccess.single())
    }

    /** A new shared workspace defaults to Closed. */
    @Test
    fun newSharedWorkspaceDefaultsToClosed() = runComposeUiTest {
        val backend = StubAccountBackend(signInDelayMillis = 0, scope = scope)
        signedIn(backend)
        showRoot(AppAccounts(backend, NoPicker, FirstRunFlag(InMemoryKeyValueStorage()).apply { complete() }))
        waitForTag("workspace-button")
        onNodeWithTag("workspace-button").performClick()
        waitForText("New shared workspace…")
        onNodeWithText("New shared workspace…").performClick()
        waitForTag("new-workspace-name")
        onNodeWithTag("new-workspace-name").performTextInput("Team")
        onNodeWithTag("new-workspace-create").performClick()
        waitUntil(timeoutMillis = 5_000) { backend.createdWorkspaces.isNotEmpty() }
        assertEquals("closed", backend.createdAccess.single())
    }
}
