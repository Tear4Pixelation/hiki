package io.hiki.app.shell

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.expressiveLightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.runDesktopComposeUiTest
import io.hiki.app.accounts.ServerCheck
import io.hiki.app.accounts.SignInOutcome
import io.hiki.app.accounts.StubAccountBackend
import io.hiki.app.identity.AccountShellIdentity
import io.hiki.app.identity.IdentityNavigation
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.sidebar.InMemoryPageTreeStore
import io.hiki.app.sidebar.InMemorySidebarLocalSettings
import io.hiki.app.sidebar.PageId
import io.hiki.app.sidebar.SidebarController
import io.hiki.app.sidebar.SidebarIdentity
import io.hiki.app.sidebar.SidebarNode
import io.hiki.app.theme.HikiTheme
import io.hiki.app.ui.TrackInputModality
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.awt.image.BufferedImage
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The wide shell's content pane (ui-sidebar.md "Content pane (requested 2026-11-17)") measured headlessly at density 1
 * (px = dp): its bounds (8 dp margin on top, end and bottom, flush with the rail), its 28 dp corners and tones read
 * from the pixels, the top bar's row on the sidebar's top row, and the resize handle in the gap. The measurements are
 * printed for the report.
 */
@OptIn(ExperimentalTestApi::class)
class ContentPaneLayoutTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun cancelScope() = scope.cancel()

    private fun near(actual: Float, expected: Float, what: String, tolerance: Float = 1f) {
        println("MEASURE | $what | $actual | expected $expected")
        assertTrue(abs(actual - expected) <= tolerance, "$what: $actual, expected $expected")
    }

    private fun DesktopComposeUiTest.bounds(tag: String): Rect = onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot

    private fun DesktopComposeUiTest.boundsOf(description: String): Rect =
        onNodeWithContentDescription(description, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot

    private fun DesktopComposeUiTest.shell(dark: Boolean, railExpanded: Boolean, identity: SidebarIdentity? = null) {
        setContent {
            HikiTheme(darkTheme = dark) {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    TrackInputModality {
                        val store = remember { InMemoryPageTreeStore(listOf(SidebarNode(PageId("inbox"), "Inbox", "inbox"), SidebarNode(PageId("notes"), "Notes", "description"))) }
                        val settings = remember { InMemorySidebarLocalSettings(initialRailExpanded = railExpanded) }
                        val controller = remember { SidebarController(store, settings, PageId("inbox"), scope) }
                        AppShell(store, settings, controller, workspaceName = "Acme wiki", shortcuts = remember { ShellShortcuts() }, identity = identity)
                    }
                }
            }
        }
        waitForIdle()
    }

    private fun scheme(dark: Boolean): ColorScheme = if (dark) darkColorScheme() else expressiveLightColorScheme()

    private fun BufferedImage.color(x: Int, y: Int): Color = Color(getRGB(x, y))

    private fun Color.matches(other: Color, tolerance: Float = 3f / 255f): Boolean =
        abs(red - other.red) <= tolerance && abs(green - other.green) <= tolerance && abs(blue - other.blue) <= tolerance

    /** The pane's bounds, its tone and the window's tone, and the corner radius measured on the top-start diagonal. */
    private fun DesktopComposeUiTest.measurePane(dark: Boolean, railWidth: Float, width: Int, height: Int, label: String) {
        val colors = scheme(dark)
        val windowTone = colors.surfaceContainer
        val paneTone = if (dark) colors.surfaceContainerHigh else colors.surfaceContainerLowest
        val pane = bounds(ContentPaneTestTag)
        near(pane.left, railWidth, "$label pane start = rail width")
        near(pane.top, 8f, "$label pane top margin")
        near(width - pane.right, 8f, "$label pane end margin")
        near(height - pane.bottom, 8f, "$label pane bottom margin")

        val image = onRoot().captureToImage().toAwtImage()
        assertTrue(image.color(4, height / 2).matches(windowTone), "$label window tone under the rail: ${image.color(4, height / 2)} vs $windowTone")
        val middleY = height / 2
        assertTrue(image.color(width - 3, middleY).matches(windowTone), "$label window tone in the end margin")
        assertTrue(image.color(pane.left.toInt() + 20, middleY).matches(paneTone), "$label pane tone: ${image.color(pane.left.toInt() + 20, middleY)} vs $paneTone")

        // Pixel margins from the image (the first pane pixel from each edge).
        val paneX = (pane.left + pane.width / 2).toInt()
        val topMargin = (0 until height).first { image.color(paneX, it).matches(paneTone) }
        val bottomMargin = (0 until height).first { image.color(paneX, height - 1 - it).matches(paneTone) }
        val endMargin = (0 until width).first { image.color(width - 1 - it, middleY).matches(paneTone) }
        near(topMargin.toFloat(), 8f, "$label pixels: top margin")
        near(bottomMargin.toFloat(), 8f, "$label pixels: bottom margin")
        near(endMargin.toFloat(), 8f, "$label pixels: end margin")

        // Corner radius: on the diagonal from the pane's corner, the edge lies r(1 - 1/sqrt 2) in.
        fun cornerRadius(cornerX: Int, cornerY: Int, stepX: Int, stepY: Int): Float {
            val inset = (0 until 40).first { step ->
                val sample = image.color(cornerX + step * stepX, cornerY + step * stepY)
                // Past half the way from window to pane tone (antialiased edge).
                abs(sample.red - paneTone.red) + abs(sample.green - paneTone.green) + abs(sample.blue - paneTone.blue) <
                    abs(sample.red - windowTone.red) + abs(sample.green - windowTone.green) + abs(sample.blue - windowTone.blue)
            }
            return (inset + 0.5f) / (1f - 1f / sqrt(2f))
        }
        val left = pane.left.toInt()
        val top = pane.top.toInt()
        val right = pane.right.toInt() - 1
        val bottom = pane.bottom.toInt() - 1
        near(cornerRadius(left, top, 1, 1), 28f, "$label corner radius top-start", tolerance = 2.5f)
        near(cornerRadius(right, top, -1, 1), 28f, "$label corner radius top-end", tolerance = 2.5f)
        near(cornerRadius(left, bottom, 1, -1), 28f, "$label corner radius bottom-start", tolerance = 2.5f)
        near(cornerRadius(right, bottom, -1, -1), 28f, "$label corner radius bottom-end", tolerance = 2.5f)
    }

    @Test
    fun desktopLight() = runDesktopComposeUiTest(width = 1280, height = 800) {
        shell(dark = false, railExpanded = true)
        measurePane(dark = false, railWidth = 288f, width = 1280, height = 800, label = "desktop light")
        // The top bar's 48 dp row on the sidebar's top row (both centred 36 dp from the window's top).
        val toggle = boundsOf("Collapse sidebar")
        val undo = boundsOf("Undo")
        near(toggle.center.y, 36f, "sidebar toggle centre y")
        near(undo.center.y, toggle.center.y, "undo button centre y = sidebar toggle centre y")
        // The resize handle in the gap between the sidebar's content and the pane: centred 6 dp inside the rail.
        val handle = onNodeWithContentDescription("Resize sidebar", substring = true, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        near(handle.center.x, 288f - 6f, "resize handle centre x (rail edge − 6)")
    }

    @Test
    fun desktopDark() = runDesktopComposeUiTest(width = 1280, height = 800) {
        shell(dark = true, railExpanded = true)
        measurePane(dark = true, railWidth = 288f, width = 1280, height = 800, label = "desktop dark")
    }

    @Test
    fun collapsedRail() = runDesktopComposeUiTest(width = 1280, height = 800) {
        shell(dark = false, railExpanded = false)
        measurePane(dark = false, railWidth = 96f, width = 1280, height = 800, label = "collapsed light")
        near(boundsOf("Undo").center.y, 36f, "collapsed: undo button centre y")
    }

    @Test
    fun mediumWidth() = runDesktopComposeUiTest(width = 720, height = 800) {
        shell(dark = true, railExpanded = true)
        measurePane(dark = true, railWidth = 288f, width = 720, height = 800, label = "medium dark")
    }

    @Test
    fun phoneHasNoPane() = runDesktopComposeUiTest(width = 412, height = 915) {
        shell(dark = false, railExpanded = true)
        val panes = onNodeWithTag(ContentPaneTestTag, useUnmergedTree = true).let { runCatching { it.fetchSemanticsNode() }.isSuccess }
        println("MEASURE | phone pane present | $panes | expected false")
        assertTrue(!panes, "no content pane on a phone")
    }

    /** With the real identity (workspace button and user row), the top bar still lines up with the sidebar's top row. */
    @Test
    fun alignedWithAccountIdentity() = runDesktopComposeUiTest(width = 1280, height = 800) {
        val backend = StubAccountBackend(signInDelayMillis = 0, scope = scope)
        runBlocking {
            val hiki = ServerCheck.Found("https://hiki.home.arpa", "hiki.home.arpa", "Hiki at home", "0.8.2", insecureHttp = false)
            val serverKey = (backend.signIn(hiki) as SignInOutcome.SignedIn).server.serverKey
            backend.openWorkspace(serverKey, "acme-wiki")
        }
        val identity = AccountShellIdentity(backend, scope, NoNavigation)
        shell(dark = false, railExpanded = true, identity = identity)
        val toggle = boundsOf("Collapse sidebar")
        val undo = boundsOf("Undo")
        near(undo.center.y, toggle.center.y, "identity: undo button centre y = sidebar toggle centre y")
    }

    private object NoNavigation : IdentityNavigation {
        override fun openSettings() = Unit

        override fun openWorkspaceSettings() = Unit

        override fun addServer() = Unit

        override fun showSignInCard(serverKey: String) = Unit
    }
}
