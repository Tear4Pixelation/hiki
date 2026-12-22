package io.hiki.app.identity

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.accounts.DirectoryEntry
import io.hiki.app.accounts.WorkspaceEntry
import io.hiki.app.icons.IdentitySymbols
import io.hiki.app.icons.MaterialSymbols
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.sidebar.SharedRailEntry
import io.hiki.app.sidebar.SharedWithMeRail
import io.hiki.app.theme.HikiTheme
import io.hiki.core.accounts.GroupRef
import io.hiki.core.accounts.GroupScopeRef
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The consent screens of ui-groups.md §5 measured in the running UI (headless desktop, 1 px = 1 dp) against the frozen
 * reference Protiki/groups/groups.html, screen "notice", measured in headless Chromium by the scratchpad's
 * `groups3-ui/ref_measure.py`: the New banner in the content pane (1144 × 884 at desktop), Browse workspaces with Hidden
 * by you (1440 × 900), and the rail's Shared with me (rail 288 dp, rows 264 dp). Writes the table to
 * build/consent-layout.md and screenshots to `consent.output` (default build/consent/).
 */
@OptIn(ExperimentalTestApi::class)
class ConsentLayoutTest {
    private val rows = mutableListOf<String>()
    private val outputDirectory = File(System.getProperty("consent.output") ?: "build/consent").also { it.mkdirs() }
    private val engineering = GroupRef("g-eng", "Engineering", GroupScopeRef("org", "o-ontic", "Ontic"))

    private fun ComposeUiTest.bounds(tag: String): Rect = onNodeWithTag(tag, useUnmergedTree = true).getUnclippedBoundsInRoot().let {
        Rect(it.left.value, it.top.value, it.right.value, it.bottom.value)
    }

    private fun row(what: String, reference: Float, measured: Float, spec: Boolean = false) {
        val agrees = abs(reference - measured) <= 1f
        rows += "| $what | ${format(reference)} | ${format(measured)} | ${if (agrees) "ok" else "Δ ${format(measured - reference)}"} |"
        if (spec) assertTrue(agrees, "$what: reference $reference dp, measured $measured dp")
    }

    private fun format(value: Float): String = if (value == value.toInt().toFloat()) value.toInt().toString() else "%.1f".format(value)

    private fun writeTable(title: String) {
        val header = "\n## $title\n\n| Measure (dp) | Reference | Compose | Result |\n|---|---|---|---|\n"
        File("build/consent-layout.md").appendText(header + rows.joinToString("\n") + "\n")
        println(header + rows.joinToString("\n"))
        rows.clear()
    }

    private fun ComposeUiTest.screenshot(name: String) {
        ImageIO.write(onNode(isRoot()).captureToImage().toAwtImage(), "png", File(outputDirectory, "$name.png"))
    }

    private fun ComposeUiTest.themed(content: @androidx.compose.runtime.Composable () -> Unit) = setContent {
        HikiTheme(darkTheme = false) {
            CompositionLocalProvider(LocalReducedMotion provides true) {
                Surface(color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.fillMaxSize()) { content() }
            }
        }
    }

    @Test
    fun theNewBannerMatchesTheReference() = runDesktopComposeUiTest(width = 1144, height = 884) {
        themed {
            // The content pane's top bar is 4 + 48 dp; the banner sits under it with the 24 dp side margins.
            Column(Modifier.fillMaxSize().padding(top = 52.dp)) {
                NewWorkspaceBanner(
                    newWorkspaceNoticeText("Research", listOf(engineering), isGuest = false),
                    onHide = {},
                    onGotIt = {},
                    modifier = Modifier.padding(horizontal = 24.dp),
                )
            }
        }
        waitForIdle()
        screenshot("compose-opened-desktop")
        val banner = bounds("new-workspace-banner")
        row("Banner left", 24f, banner.left, spec = true)
        row("Banner top", 52f, banner.top, spec = true)
        row("Banner width", 1096f, banner.width, spec = true)
        row("Banner height", 56f, banner.height, spec = true)
        val icon = bounds("new-banner-icon")
        row("Icon left (in the banner)", 16f, icon.left - banner.left, spec = true)
        row("Icon top", 18f, icon.top - banner.top, spec = true)
        row("Icon size", 20f, icon.width, spec = true)
        val pill = bounds("new-pill")
        row("Pill left", 48f, pill.left - banner.left, spec = true)
        row("Pill top", 18f, pill.top - banner.top, spec = true)
        row("Pill width", 40.8f, pill.width)
        row("Pill height", 20f, pill.height, spec = true)
        val hide = bounds("new-banner-hide")
        val gotIt = bounds("new-banner-got-it")
        row("Hide left", 961.4f, hide.left - banner.left)
        row("Hide top", 8f, hide.top - banner.top, spec = true)
        row("Hide height", 40f, hide.height, spec = true)
        row("Gap Hide → Got it", 12f, gotIt.left - hide.right, spec = true)
        row("Got it end (8 dp from the banner's end)", 1088f, gotIt.right - banner.left, spec = true)
        row("Got it width", 59.7f, gotIt.width)
        writeTable("Desktop: the New banner (content pane 1144 × 884)")
    }

    @Test
    fun browseWorkspacesWithHiddenByYouMatchesTheReference() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val now = kotlin.time.Clock.System.now().toEpochMilliseconds()
        val research = WorkspaceEntry(
            "k", "w-research", "Research", isGuest = false, role = "viewer", ownedByMe = false, ownerKind = "org", isOpen = false,
            organizationId = "o-ontic", organizationName = "Ontic", hidden = true, hiddenAt = now, reachedVia = listOf(engineering),
        )
        themed {
            WorkspacesBrowseDialog(
                title = "Ontic workspaces",
                organizationName = "Ontic",
                hidden = listOf(research),
                joinable = listOf(DirectoryEntry("k", "w-ds", "Design system", "o-ontic", joinable = true), DirectoryEntry("k", "w-hb", "Handbook", "o-ontic", joinable = true)),
                closed = listOf(DirectoryEntry("k", "w-fin", "Finance", "o-ontic", joinable = false)),
                onShow = {},
                onJoin = {},
                onDismiss = {},
            )
        }
        waitForIdle()
        screenshot("compose-browse-desktop")
        // The frame's tag sits inside its 24 dp top and bottom padding: the card is 24 dp taller each way.
        val dialog = bounds("browse-workspaces").let { Rect(it.left, it.top - 24f, it.right, it.bottom + 24f) }
        row("Dialog left", 500f, dialog.left, spec = true)
        row("Dialog top", 142f, dialog.top)
        row("Dialog width", 440f, dialog.width, spec = true)
        row("Dialog height", 616f, dialog.height)
        val title = bounds("browse-workspaces-title")
        row("Title text left (16 dp in)", 40f, title.left - dialog.left, spec = true)
        row("Title top", 24f, title.top - dialog.top, spec = true)
        // The reference's title is 24/32; the app title is headlineLarge (40 sp line, 2026-11-25): everything under it
        // sits 8 dp lower.
        row("Title line box height (headlineLarge)", 40f, title.height, spec = true)
        val titleGrowth = 8f
        val hiddenSection = bounds("browse-hidden")
        row("Hidden by you: head top (reference 72 + 8)", 72f + titleGrowth, hiddenSection.top - dialog.top, spec = true)
        val hiddenRow = bounds("browse-hidden-w-research")
        row("Hidden row top (26 dp head; reference 98 + 8)", 98f + titleGrowth, hiddenRow.top - dialog.top, spec = true)
        row("Hidden row height (support wraps)", 88f, hiddenRow.height)
        row("Hidden row left", 24f, hiddenRow.left - dialog.left, spec = true)
        val show = bounds("browse-show-w-research")
        row("Show: end (16 dp in from the row's end)", 400f, show.right - dialog.left, spec = true)
        row("Show: height", 40f, show.height, spec = true)
        row("Show: width", 69.3f, show.width)
        row("Open to join: head top", 242f, bounds("browse-open").top - dialog.top)
        row("Closed: head top", 430f, bounds("browse-closed").top - dialog.top)
        val joinRow = bounds("browse-w-ds")
        row("Open row height", 72f, joinRow.height, spec = true)
        val done = bounds("browse-done")
        row("Done: end (24 dp from the dialog's end)", 416f, done.right - dialog.left, spec = true)
        row("Done: height", 40f, done.height, spec = true)
        row("Done: bottom (24 dp from the dialog's end)", 592f, done.bottom - dialog.top)
        writeTable("Desktop 1440 × 900: Ontic workspaces with Hidden by you")
    }

    @Test
    fun theRailsSharedWithMeMatchesTheReference() = runDesktopComposeUiTest(width = 288, height = 900) {
        themed {
            Box(Modifier.fillMaxSize()) {
                // The rail's 12 dp padding; the section starts where the reference's does (y 234).
                Column(Modifier.offset(x = 12.dp, y = 234.dp).width(264.dp)) {
                    SharedWithMeRail(
                        entries = listOf(
                            SharedRailEntry("holidays", "Holidays 2027", IdentitySymbols.FolderShared, hint = null, isNew = true, selected = true, onOpen = {}),
                            SharedRailEntry("groceries", "Groceries", MaterialSymbols.Inbox, hint = "Jan’s notes", isNew = false, selected = false, onOpen = {}),
                        ),
                        hiddenCount = 0,
                        hiddenMenu = {},
                    )
                }
            }
        }
        waitForIdle()
        screenshot("compose-shared-desktop")
        val section = bounds("rail-shared-with-me")
        row("Section head top", 234f, section.top, spec = true)
        val first = bounds("rail-shared-holidays")
        val second = bounds("rail-shared-groceries")
        row("Row 1 top (42 dp head)", 276f, first.top)
        row("Row 1 left", 12f, first.left, spec = true)
        row("Row 1 width", 264f, first.width, spec = true)
        row("Row 1 height", 40f, first.height, spec = true)
        row("Row 2 top (2 dp gap)", 318f, second.top)
        val pill = bounds("new-pill")
        row("Pill end (12 dp from the row's end)", 264f, pill.right, spec = true)
        row("Pill width", 40.8f, pill.width)
        writeTable("Rail 288 dp: Shared with me")
    }

    @Test
    fun thePhoneBannerWrapsItsButtons() = runDesktopComposeUiTest(width = 384, height = 884) {
        themed {
            Column(Modifier.fillMaxSize().padding(top = 64.dp)) {
                NewWorkspaceBanner(newWorkspaceNoticeText("Research", listOf(engineering), isGuest = false), {}, {}, Modifier.padding(horizontal = 16.dp))
            }
        }
        waitForIdle()
        screenshot("compose-opened-phone")
        val banner = bounds("new-workspace-banner")
        row("Banner left", 16f, banner.left, spec = true)
        row("Banner width", 352f, banner.width, spec = true)
        val gotIt = bounds("new-banner-got-it")
        row("Got it end (8 dp from the banner's end)", 344f, gotIt.right - banner.left, spec = true)
        row("Banner height", 116f, banner.height)
        writeTable("Phone 384 dp: the New banner")
    }
}
