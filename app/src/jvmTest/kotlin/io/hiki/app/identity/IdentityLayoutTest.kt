package io.hiki.app.identity

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runDesktopComposeUiTest
import io.hiki.app.accounts.AppSignInState
import io.hiki.app.accounts.IdentityStatus
import io.hiki.app.accounts.ServerCheck
import io.hiki.app.accounts.SignInOutcome
import io.hiki.app.accounts.StubAccountBackend
import io.hiki.app.properties.LocalReducedMotion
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
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The approved alignments, measured in the composed UI as the specs measure the mockups (ui-app-identity.md
 * "Measured", §1, §4, §5): the sign-in card's edges and centring at the mockup's 1280 × 726 stage, and the sidebar's
 * shared 24 dp start edge. Density 1, so px = dp. The measurements are printed for the visual comparison report.
 */
@OptIn(ExperimentalTestApi::class)
class IdentityLayoutTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun cancelScope() = scope.cancel()

    private val hiki = ServerCheck.Found("https://hiki.home.arpa", "hiki.home.arpa", "Hiki at home", "0.8.2", insecureHttp = false)

    private fun DesktopComposeUiTest.bounds(tag: String): Rect = onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot

    private fun near(actual: Float, expected: Float, what: String, tolerance: Float = 1f) {
        println("Measured: $what = $actual (spec $expected)")
        assertTrue(abs(actual - expected) <= tolerance, "$what: $actual, expected $expected")
    }

    @Test
    fun signInCardEdgesAndCentring() = runDesktopComposeUiTest(width = 1280, height = 726) {
        setContent {
            HikiTheme(darkTheme = true) {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    SignInCardScreen(
                        reason = SignInCardReason.NotSignedInYet, serverName = "Hiki at home", host = "hiki.home.arpa", username = null,
                        state = AppSignInState.NotSignedIn, started = false, identityStatus = IdentityStatus.Syncing(0),
                        onSignIn = {}, onCancel = {}, onChange = {}, onDone = {},
                    )
                }
            }
        }
        waitForIdle()
        val card = bounds("account-card")
        near(card.width, 440f, "card width")
        near(card.left, 420f, "card left margin")
        near(1280f - card.right, 420f, "card right margin")
        near(bounds("account-title").left - card.left, 40f, "title text from the card's edge")
        near(bounds("account-line").left - card.left, 40f, "line text from the card's edge")
        near(bounds("server-identity").left - card.left, 40f, "server avatar from the card's edge")
        val button = bounds("sign-in-with-browser")
        near(button.height, 40f, "main button height")
        near(card.right - button.right, 24f, "main button from the card's end")
        // Card and identity are centred together (the mockup: 213 px above and below at this size).
        val identity = bounds("server-identity")
        val top = card.top
        val bottom = 726f - identity.bottom
        println("Measured: centring top $top, bottom $bottom, card height ${card.height} (mockup 213/213, 212)")
        assertTrue(abs(top - bottom) <= 1f, "card and identity centred together: $top vs $bottom")
        near(card.height, 212f, "card height (first state)")
    }

    /** Phone (ui-app-identity.md §4 "Measured"): title, line and the container's avatar at 32; the 88 dp container. */
    @Test
    fun phonePinnedColumn() = runDesktopComposeUiTest(width = 412, height = 915) {
        setContent {
            HikiTheme(darkTheme = false) {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    SignInCardScreen(
                        reason = SignInCardReason.SignedOut, serverName = "Hiki at home", host = "hiki.home.arpa", username = "jan",
                        state = AppSignInState.NotSignedIn, started = false, identityStatus = null,
                        onSignIn = {}, onCancel = {}, onChange = {}, onDone = {},
                    )
                }
            }
        }
        waitForIdle()
        near(bounds("account-title").left, 32f, "phone title text")
        near(bounds("account-line").left, 32f, "phone line text")
        val container = bounds("server-container")
        near(container.left + 16f, 32f, "phone container avatar")
        near(container.height, 88f, "phone server container height")
        // The column's content box (inside its 8/16/12 dp padding) ends 12 dp above the screen's edge, with the action row.
        val column = bounds("bottom-column")
        near(915f - column.bottom, 12f, "the column's bottom padding")
        near(bounds("sign-in-with-browser").bottom, column.bottom, "the action row ends the column")
        near(container.left, 16f, "the container on the 16 dp margin")
    }

    @Test
    fun sidebarSharesOneStartEdge() = runDesktopComposeUiTest(width = 1280, height = 800) {
        val backend = StubAccountBackend(signInDelayMillis = 0, scope = scope)
        runBlocking {
            val serverKey = (backend.signIn(hiki) as SignInOutcome.SignedIn).server.serverKey
            backend.openWorkspace(serverKey, "acme-wiki")
        }
        setContent {
            HikiTheme(darkTheme = false) {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    TrackInputModality {
                        val identity = remember { AccountShellIdentity(backend, scope, NoNavigation) }
                        val store = remember { InMemoryPageTreeStore(listOf(SidebarNode(PageId("inbox"), "Inbox", "inbox"))) }
                        val settings = remember { InMemorySidebarLocalSettings() }
                        val controller = remember { SidebarController(store, settings, PageId("inbox"), scope) }
                        AppShell(store, settings, controller, workspaceName = "Acme wiki", shortcuts = remember { ShellShortcuts() }, identity = identity)
                    }
                }
            }
        }
        waitForIdle()
        near(bounds("workspace-avatar").left, 24f, "header workspace icon")
        near(bounds("workspace-avatar").width, 32f, "header workspace icon size")
        near(bounds("workspace-name").left, 68f, "header name text")
        near(bounds("workspace-button").height, 48f, "workspace button height")
        near(bounds("user-avatar").left, 24f, "footer avatar")
        near(bounds("user-name").left, 76f, "footer name text")
        near(bounds("user-row").height, 56f, "user row height")
        near(800f - bounds("user-row").bottom, 16f, "rail bottom padding below the user row")
    }

    private object NoNavigation : IdentityNavigation {
        override fun openSettings() = Unit

        override fun openWorkspaceSettings() = Unit

        override fun addServer() = Unit

        override fun showSignInCard(serverKey: String) = Unit
    }
}
