package io.hiki.app.identity

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import io.hiki.app.accounts.AppSignInState
import io.hiki.app.accounts.IdentityStatus
import io.hiki.app.accounts.ServerCheck
import io.hiki.app.accounts.SignInFailure
import io.hiki.app.accounts.SignedOutReason
import io.hiki.app.accounts.StubAccountBackend
import io.hiki.app.data.InMemoryKeyValueStorage
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.settings.DevicePreferences
import io.hiki.app.settings.SettingsController
import io.hiki.app.settings.SettingsDestination
import io.hiki.app.settings.SettingsDialog
import io.hiki.app.settings.SettingsHost
import io.hiki.app.shell.AppShell
import io.hiki.app.shell.ShellShortcuts
import io.hiki.app.sidebar.InMemoryPageTreeStore
import io.hiki.app.sidebar.InMemorySidebarLocalSettings
import io.hiki.app.sidebar.PageId
import io.hiki.app.sidebar.SidebarController
import io.hiki.app.sidebar.SidebarNode
import io.hiki.app.theme.HikiTheme
import io.hiki.app.ui.TrackInputModality
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The identity screens (ui-app-identity.md, ui-login.md §4) rendered headlessly (Skia, 2x) in light and dark, desktop
 * (1280 × 800) and phone (412 × 915), into build/identity-screenshots/ for review against the approved mockups
 * (Protiki/app-identity/, Protiki/login/). Not a pixel comparison: it checks that every image was written. Every
 * scene and image is closed (native memory).
 */
class IdentityScreenshotTest {
    private val outputDirectory = File("build/identity-screenshots").apply { mkdirs() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun tearDown() = scope.cancel()

    private val hiki = ServerCheck.Found("https://hiki.home.arpa", "hiki.home.arpa", "Hiki at home", "0.8.2", insecureHttp = false)

    @Test
    fun firstRun() = forEachVariant("first-run") { FirstRunScreen("computer", onLocalOnly = {}, onConnect = {}) }

    @Test
    fun signInCard() {
        val backend = signedInStub()
        val server = backend.servers.value.last()
        val waiting = AppSignInState.WaitingForBrowser("Hiki at home", "https://hiki.home.arpa/login/app?device=jan-thinkpad", {}, { true })
        val states = listOf(
            Triple("not-signed-in", SignInCardReason.NotSignedInYet, AppSignInState.NotSignedIn),
            Triple("signed-out", SignInCardReason.SignedOut, AppSignInState.NotSignedIn),
            Triple("waiting", SignInCardReason.NotSignedInYet, waiting),
            Triple("cancelled", SignInCardReason.NotSignedInYet, AppSignInState.Failed(SignInFailure.Cancelled)),
            Triple("timed-out", SignInCardReason.NotSignedInYet, AppSignInState.Failed(SignInFailure.TimedOut)),
            Triple("different-account", SignInCardReason.SignedOut, AppSignInState.Failed(SignInFailure.DifferentAccount("jan"))),
            Triple("signed-in", SignInCardReason.NotSignedInYet, AppSignInState.SignedIn(server, emptyList())),
        )
        for ((name, reason, state) in states) {
            forEachVariant("sign-in-card-$name") {
                SignInCardScreen(
                    reason = reason, serverName = "Hiki at home", host = "hiki.home.arpa", username = "jan",
                    state = state, started = state != AppSignInState.NotSignedIn, identityStatus = IdentityStatus.Syncing(0),
                    onSignIn = {}, onCancel = {}, onChange = {}, onDone = {},
                )
            }
        }
    }

    @Test
    fun addServer() {
        val backend = StubAccountBackend(signInDelayMillis = 0, scope = scope)
        val cases: List<Pair<String, (AddServerFlow) -> Unit>> = listOf(
            "address" to { flow -> flow.address = "" },
            "unreachable" to { flow ->
                flow.address = "hiki.home.arpa"
                flow.problem = ServerCheck.Unreachable("hiki.home.arpa")
            },
            "http-warning" to { flow ->
                flow.address = "http://hiki.home.arpa"
                flow.problem = hiki.copy(origin = "http://hiki.home.arpa", insecureHttp = true)
            },
            "found" to { flow -> flow.found = hiki },
        )
        for ((name, setUp) in cases) {
            forEachVariant("add-server-$name") {
                val flow = remember { AddServerFlow(backend, scope).also(setUp) }
                AddServerScreen(flow, backend, AddServerOrigin.FirstRun, null, onDone = {}, onCancel = {}, onOpenSettings = {})
            }
        }
    }

    @Test
    fun sidebarIdentity() {
        val backend = signedInStub()
        for (case in listOf("rail", "switcher", "account-menu", "collapsed", "signed-out-banner")) {
            forEachVariant("sidebar-$case", phone = case == "rail") {
                val identity = remember {
                    AccountShellIdentity(backend, scope, NoNavigation, pendingChanges = { 3 }).also {
                        it.switcherOpen = case == "switcher"
                        it.accountMenuOpen = case == "account-menu"
                    }
                }
                if (case == "signed-out-banner") {
                    remember { backend.simulateSessionEnded(backend.servers.value.last().serverKey, SignedOutReason.RevokedByUser, "Firefox on Linux"); 0 }
                }
                Shell(identity, railExpanded = case != "collapsed")
            }
        }
    }

    @Test
    fun settings() {
        val backend = signedInStub()
        val serverKey = backend.servers.value.last().serverKey
        runBlocking { backend.openWorkspace(serverKey, "personal") }
        val pages = listOf(
            "servers" to SettingsDestination.ServersAndAccounts,
            "server" to SettingsDestination.ServerDetail(serverKey),
            "workspace-general" to SettingsDestination.WorkspaceGeneral,
        )
        for ((name, destination) in pages) {
            forEachVariant("settings-$name") {
                val host = remember { SettingsHost(SettingsController().also { it.open(destination) }, DevicePreferences(InMemoryKeyValueStorage()), sidebar = null, shortcuts = null) }
                SettingsDialog(host, backend, platform = null, actions = SettingsActions({}, {}, {}))
            }
        }
    }

    /** Workspace settings → General for an admin (the personal workspace): no image, the crop, an error. */
    @Test
    fun workspaceIcon() {
        val backend = signedInStub()
        runBlocking { backend.openWorkspace(backend.servers.value.last().serverKey, "personal") }
        val png = samplePng()
        val cases: List<Triple<String, () -> ChosenImage?, String?>> = listOf(
            Triple("none", { null }, null),
            Triple("crop", { ChosenImage("ontic-labs.png", png, decodeImage(png)!!).also { it.cropFraction = 0.3f } }, null),
            Triple("error-size", { null }, iconProblemText(io.hiki.app.accounts.IconProblem.TooLarge, 2_400_000)),
            Triple("error-svg", { null }, iconProblemText(io.hiki.app.accounts.IconProblem.Svg, null)),
        )
        for ((name, chosen, error) in cases) {
            forEachVariant("settings-workspace-icon-$name") {
                androidx.compose.foundation.layout.Column(
                    Modifier.fillMaxSize().background(paneTone()).padding(horizontal = 40.dp, vertical = 32.dp),
                ) {
                    WorkspaceGeneralPage(backend, platform = null, compact = false, initialChosen = remember { chosen() }, initialIconError = error)
                }
            }
        }
    }

    /** A 480 × 280 PNG: a blue gradient with a white ring (the mockup's sample icon). */
    private fun samplePng(): ByteArray {
        val surface = org.jetbrains.skia.Surface.makeRasterN32Premul(480, 280)
        try {
            val canvas = surface.canvas
            canvas.drawRect(org.jetbrains.skia.Rect.makeWH(480f, 280f), org.jetbrains.skia.Paint().apply { color = 0xFF1E3A5F.toInt() })
            canvas.drawRect(org.jetbrains.skia.Rect.makeXYWH(240f, 0f, 240f, 280f), org.jetbrains.skia.Paint().apply { color = 0xFF3B2F7A.toInt() })
            val ring = org.jetbrains.skia.Paint().apply {
                color = 0xFFF5F0E8.toInt()
                mode = org.jetbrains.skia.PaintMode.STROKE
                strokeWidth = 28f
                isAntiAlias = true
            }
            canvas.drawCircle(240f, 140f, 70f, ring)
            val image = surface.makeImageSnapshot()
            try {
                val data = image.encodeToData(EncodedImageFormat.PNG)!!
                return data.bytes.also { data.close() }
            } finally {
                image.close()
            }
        } finally {
            surface.close()
        }
    }

    // region Harness

    /** A stub signed in to "Hiki at home" with its Acme workspace open (organization "Acme"). */
    private fun signedInStub(): StubAccountBackend = runBlocking {
        val backend = StubAccountBackend(signInDelayMillis = 0, scope = scope)
        val outcome = backend.signIn(hiki)
        val serverKey = (outcome as io.hiki.app.accounts.SignInOutcome.SignedIn).server.serverKey
        backend.openWorkspace(serverKey, "acme-wiki")
        backend
    }

    private object NoNavigation : IdentityNavigation {
        override fun openSettings() = Unit

        override fun openWorkspaceSettings() = Unit

        override fun addServer() = Unit

        override fun showSignInCard(serverKey: String) = Unit
    }

    @Composable
    private fun Shell(identity: AccountShellIdentity, railExpanded: Boolean) {
        val store = remember { InMemoryPageTreeStore(sampleTree(), initialPinnedPageIds = listOf(PageId("handbook"))) }
        val settings = remember { InMemorySidebarLocalSettings(initialExpandedPageIds = setOf(PageId("projects")), initialRailExpanded = railExpanded) }
        val controller = remember { SidebarController(store, settings, PageId("design"), scope) }
        AppShell(
            store = store,
            settings = settings,
            actions = controller,
            workspaceName = "Acme wiki",
            shortcuts = remember { ShellShortcuts() },
            identity = identity,
        )
    }

    private fun sampleTree(): List<SidebarNode> = listOf(
        SidebarNode(PageId("inbox"), "Inbox", "inbox"),
        SidebarNode(
            PageId("projects"), "Projects", "folder",
            children = listOf(SidebarNode(PageId("design"), "Design", "palette"), SidebarNode(PageId("sync"), "Sync engine", "sync_alt")),
        ),
        SidebarNode(PageId("handbook"), "Team handbook", "auto_stories"),
        SidebarNode(PageId("hiring"), "Hiring", "checklist"),
    )

    /** Renders [content] in light and dark, desktop (and [phone]) sizes. */
    private fun forEachVariant(name: String, phone: Boolean = true, content: @Composable () -> Unit) {
        for (dark in listOf(false, true)) {
            render("$name-desktop-${if (dark) "dark" else "light"}", 1280, 800, dark, content)
            if (phone) render("$name-phone-${if (dark) "dark" else "light"}", 412, 915, dark, content)
        }
    }

    private fun render(name: String, widthDp: Int, heightDp: Int, dark: Boolean, content: @Composable () -> Unit) {
        val scale = 2f
        val scene = ImageComposeScene(width = (widthDp * scale).toInt(), height = (heightDp * scale).toInt(), density = Density(scale)) {
            HikiTheme(darkTheme = dark) {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    TrackInputModality {
                        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) { content() }
                    }
                }
            }
        }
        try {
            // A few frames apart, so state collected from flows and produced images settle.
            for (frame in 0 until 12) scene.render(frame * 50_000_000L).close()
            Thread.sleep(150)
            val image = scene.render(12 * 50_000_000L)
            try {
                val data = image.encodeToData(EncodedImageFormat.PNG)!!
                val file = File(outputDirectory, "$name.png")
                file.writeBytes(data.bytes)
                data.close()
                assertTrue(file.length() > 0)
            } finally {
                image.close()
            }
        } finally {
            scene.close()
        }
    }

    // endregion
}
