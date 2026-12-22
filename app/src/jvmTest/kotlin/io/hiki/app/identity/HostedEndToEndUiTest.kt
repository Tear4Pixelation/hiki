package io.hiki.app.identity

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import io.hiki.app.HikiApp
import io.hiki.app.SessionState
import io.hiki.app.accounts.BrowserSignInPlatform
import io.hiki.app.accounts.DesktopSignInPlatform
import io.hiki.app.accounts.DirectoryDatabaseFiles
import io.hiki.app.accounts.FileIconCache
import io.hiki.app.accounts.FileTokenStore
import io.hiki.app.accounts.HikiAccountBackend
import io.hiki.app.accounts.IdentityStatus
import io.hiki.app.accounts.SignInRedirect
import io.hiki.app.data.HikiSession
import io.hiki.app.data.PropertiesFileStorage
import io.hiki.app.openSessionState
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.shell.ShellShortcuts
import io.hiki.storage.openDesktopStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes

/**
 * End to end against a real hosted server (opt-in: set `HIKI_E2E_ORIGIN`, e.g. `http://127.0.0.1:18761`, of a server
 * whose setup is done, and `HIKI_E2E_URL_FILE`). The app's real stack: [HikiApp] with [AccountsRoot], the real
 * [HikiAccountBackend] over a temporary data directory (registry file, token files, per-workspace databases), the
 * loopback redirect receiver and PKCE, and [HikiSession]s opened on [HikiAccountBackend.currentWorkspace] exactly as
 * the desktop's `Main.kt` does. Only the system browser is replaced: the sign-in URL is written to `HIKI_E2E_URL_FILE`
 * for a person (or an agent's browser) to approve on the server's `/login/app` page; the redirect then reaches this
 * JVM's loopback receiver.
 *
 * Steps: first run → Connect to a server → the address → "Sign in with your browser" (server name from health) →
 * Continue in browser → (approve in the browser) → "You're signed in" → Done → the workspace with the user row; a page
 * created here syncs (no changes waiting, status up to date); Sign out → the sign-in card.
 */
@OptIn(ExperimentalTestApi::class)
class HostedEndToEndUiTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun cancelScope() = scope.cancel()

    /** The desktop platform with the browser replaced by a file (the URL to approve). */
    private class FileBrowserPlatform(private val urlFile: File) : BrowserSignInPlatform {
        private val desktop = DesktopSignInPlatform()

        override val deviceName: String = desktop.deviceName

        override fun randomBytes(count: Int): ByteArray = desktop.randomBytes(count)

        override suspend fun openRedirect(serverOrigin: String): SignInRedirect = desktop.openRedirect(serverOrigin)

        override fun openBrowser(url: String): Boolean {
            urlFile.writeText(url)
            println("E2E: approve the sign-in at $url")
            return true
        }
    }

    @Test
    fun signInThroughTheBrowserAndSync() {
        val origin = System.getenv("HIKI_E2E_ORIGIN") ?: return
        val urlFile = File(System.getenv("HIKI_E2E_URL_FILE") ?: return)
        urlFile.delete()
        runComposeUiTest(testTimeout = 10.minutes) { run(origin, urlFile) }
    }

    private fun ComposeUiTest.run(origin: String, urlFile: File) {
        val dataDirectory = Files.createTempDirectory("hiki-e2e-app").toFile()
        val settings = PropertiesFileStorage(File(dataDirectory, PropertiesFileStorage.FILE_NAME))
        val backend = HikiAccountBackend(
            settings = settings,
            tokenStore = FileTokenStore(dataDirectory),
            databaseFiles = DirectoryDatabaseFiles(dataDirectory),
            signInPlatform = FileBrowserPlatform(urlFile),
            scope = scope,
            iconCache = FileIconCache(File(dataDirectory, "icons")),
        )
        val accounts = AppAccounts(backend, NoPicker, FirstRunFlag(settings))
        var sessionState by mutableStateOf<SessionState>(SessionState.Opening)
        var openDatabase: String? = null
        // As Main.kt: open a session on every workspace the backend opens.
        scope.launch {
            backend.currentWorkspace.collect { opening ->
                if (opening == null || opening.databaseName == openDatabase) return@collect
                (sessionState as? SessionState.Ready)?.session?.close()
                openDatabase = opening.databaseName
                sessionState = openSessionState {
                    HikiSession.open(openDesktopStore(dataDirectory, opening.databaseName), settings, scope, syncTarget = opening.syncTarget)
                }
            }
        }
        setContent {
            CompositionLocalProvider(LocalReducedMotion provides true) {
                HikiApp(sessionState, ShellShortcuts(), accounts = accounts)
            }
        }

        onNodeWithText("Welcome to Hiki").assertExists()
        onNodeWithTag("first-run-connect").performClick()
        onNodeWithTag("server-address").performTextInput(origin)
        onNodeWithTag("continue").performClick()
        if (origin.startsWith("http://")) {
            // A private http:// address: the warning banner, then "Continue anyway" (ui-login.md, decided).
            waitFor(hasTestTag("continue-anyway"), 15_000)
            onNodeWithText("This connection isn't encrypted (http). Only continue if the server is on your own network.").assertExists()
            onNodeWithTag("continue-anyway").performClick()
        }
        waitFor(hasText("Sign in with your browser"), 15_000)
        onNodeWithText("Hiki at home").assertExists()
        onNodeWithTag("continue-in-browser").performClick()
        waitFor(hasText("Waiting for your browser…"), 15_000)
        println("E2E: waiting for the browser (URL in ${urlFile.path})")
        waitFor(hasText("You're signed in"), 5 * 60_000)
        onNodeWithTag("account-row").assertExists()
        onNodeWithTag("done").performClick()
        waitFor(hasTestTag("user-row"), 30_000)
        println("E2E: signed in; workspace ${backend.currentWorkspace.value?.workspaceName} (${backend.currentWorkspace.value?.workspaceId})")

        // A page made here reaches the server: nothing waits, the status is up to date.
        val session = (sessionState as SessionState.Ready).session
        runBlocking { session.controller.newTopLevelPage("Written by the e2e test") }
        waitUntil(timeoutMillis = 60_000) {
            val details = session.sync.details.value
            val status = backend.currentIdentity.value?.status
            details.pendingChanges == 0 && status is IdentityStatus.UpToDate && session.pageTree.tree.value.any { it.title == "Written by the e2e test" }
        }
        println("E2E: synced; status ${backend.currentIdentity.value?.status}, pending ${session.sync.details.value.pendingChanges}")
        // The footer: the display name over "Personal" (a personal workspace).
        onNodeWithTag("user-row").assertTextContains("E2E Admin").assertTextContains("Personal")

        // Sign out (keep the pages) → the sign-in card.
        onNodeWithTag("user-row").performClick()
        waitFor(hasTestTag("account-menu-sign-out"), 5_000)
        onNodeWithTag("account-menu-sign-out").performClick()
        waitFor(hasTestTag("confirm-sign-out"), 5_000)
        onNodeWithTag("confirm-sign-out").performClick()
        // The card, or "Select account or server" when this computer has workspaces of its own.
        waitFor(hasText("You signed out") or hasText("Select account or server"), 15_000)
        assertEquals(io.hiki.app.accounts.SignedOutReason.SignedOutHere, backend.signedOut.value?.reason)
        println("E2E: signed out; the card shows")
    }

    private fun ComposeUiTest.waitFor(matcher: androidx.compose.ui.test.SemanticsMatcher, timeoutMillis: Long) {
        try {
            waitUntil(timeoutMillis = timeoutMillis) { onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
        } catch (timeout: androidx.compose.ui.test.ComposeTimeoutException) {
            // What the screen said instead (texts only), for the log.
            val textProperty = androidx.compose.ui.semantics.SemanticsProperties.Text
            val anyText = androidx.compose.ui.test.SemanticsMatcher("has text") { node -> textProperty in node.config }
            val texts = onAllNodes(anyText, useUnmergedTree = true).fetchSemanticsNodes().map { node -> node.config[textProperty].joinToString() }
            println("E2E: timed out waiting for ${matcher.description}; on screen: $texts")
            throw timeout
        }
    }

    private object NoPicker : IdentityPlatform {
        override suspend fun pickImage(): PickedImage? = null

        override val deviceWord: String = "computer"
    }
}
