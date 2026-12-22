package io.hiki.app.groups

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import io.hiki.app.accounts.OrganizationInfo
import io.hiki.app.accounts.StubAccountBackend
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.settings.SettingsDestination
import io.hiki.app.settings.SettingsOverApp
import io.hiki.app.settings.signedInSettingsStub
import io.hiki.app.settings.testSettingsHost
import io.hiki.app.theme.HikiTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Members & Groups measured in the running UI (headless desktop, 1 px = 1 dp) at the reference's frames: desktop 1440 ×
 * 900 (the modal Settings dialog), medium 748 × 888 (the reference's 760 dp frame, full screen with the 280 dp
 * sidebar) and phone 384 × 884. Each row: what, the reference (Protiki/groups/groups.html, measured in headless
 * Chromium by the scratchpad's `ref_measure.py`), the measurement, and whether they agree within 1 dp. Asserts the
 * spec's invariants; writes the table to build/members-groups-layout.md and screenshots to build/members-groups/.
 */
@OptIn(ExperimentalTestApi::class)
class MembersGroupsLayoutTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val rows = mutableListOf<String>()
    private val outputDirectory = File(System.getProperty("membersGroups.output") ?: "build/members-groups").also { it.mkdirs() }

    @AfterTest
    fun cleanUp() = scope.cancel()

    private fun ComposeUiTest.bounds(tag: String): Rect = onNodeWithTag(tag, useUnmergedTree = true).getUnclippedBoundsInRoot().let {
        Rect(it.left.value, it.top.value, it.right.value, it.bottom.value)
    }

    private fun ComposeUiTest.textBounds(text: String, insideTag: String): Rect =
        onNode(hasText(text) and hasAnyAncestor(hasTestTag(insideTag)), useUnmergedTree = true).getUnclippedBoundsInRoot().let {
            Rect(it.left.value, it.top.value, it.right.value, it.bottom.value)
        }

    /** One row: what, the reference value (null: not in the reference), the measurement; [spec] asserts it. */
    private fun row(what: String, reference: Float?, measured: Float, spec: Boolean = false) {
        val agrees = reference == null || abs(reference - measured) <= 1f
        rows += "| $what | ${reference?.let(::format) ?: "—"} | ${format(measured)} | ${if (reference == null) "—" else if (agrees) "ok" else "Δ ${format(measured - reference)}"} |"
        if (spec && reference != null) assertTrue(agrees, "$what: reference $reference dp, measured $measured dp")
    }

    private fun format(value: Float): String = if (value == value.toInt().toFloat()) value.toInt().toString() else "%.1f".format(value)

    private fun writeTable(title: String) {
        val file = File("build/members-groups-layout.md")
        val header = "\n## $title\n\n| Measure (dp) | Reference | Compose | Result |\n|---|---|---|---|\n"
        file.appendText(header + rows.joinToString("\n") + "\n")
        println(header + rows.joinToString("\n"))
        rows.clear()
    }

    private fun ComposeUiTest.screenshot(name: String) {
        val image = onNode(isRoot()).captureToImage().toAwtImage()
        ImageIO.write(image, "png", File(outputDirectory, "$name.png"))
    }

    /** The Settings stub with "Ontic Labs" of "Ontic" open (Jan's workspace in the reference) and the groups stub. */
    private fun onticBackend(): StubAccountBackend {
        val backend = signedInSettingsStub(scope, workspaceId = "acme-wiki")
        backend.nameWorkspace(backend.currentIdentity.value!!.accountKey, "acme-wiki", "Ontic Labs")
        backend.stubOrganizations = listOf(OrganizationInfo("acme", "Ontic", "owner", canCreateWorkspaces = true, administers = true))
        backend.stubGroupsBackend = StubGroupsBackend()
        return backend
    }

    private fun ComposeUiTest.show(destination: SettingsDestination, backend: StubAccountBackend) {
        setContent {
            HikiTheme(darkTheme = false) {
                CompositionLocalProvider(LocalReducedMotion provides true) { SettingsOverApp(remember { testSettingsHost(destination) }, backend) }
            }
        }
    }

    private fun ComposeUiTest.waitForTag(tag: String) {
        waitUntil(timeoutMillis = 10_000) { onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        waitForIdle()
    }

    @Test
    fun desktopMembersAndGroups() = runDesktopComposeUiTest(width = 1440, height = 900) {
        show(SettingsDestination.WorkspaceMembers, onticBackend())
        waitForTag("member-jan")
        screenshot("members-desktop")
        val dialog = bounds("settings-dialog")
        row("Dialog (left, top)", 160f, dialog.left)
        row("Dialog top", 40f, dialog.top)
        row("Dialog width", 1120f, dialog.width, spec = true)
        row("Dialog height", 820f, dialog.height, spec = true)
        val pane = bounds("settings-pane")
        row("Pane left", 464f, pane.left, spec = true)
        row("Pane width", 808f, pane.width, spec = true)
        val title = bounds("groups-page-title")
        row("Title left (16 dp text edge)", 524f, title.left, spec = true)
        row("Title top", 80f, title.top, spec = true)
        row("Title line height (32/40)", 40f, title.height, spec = true)
        val subtitle = bounds("groups-page-subtitle")
        row("Subtitle top (4 dp under the title)", 124f, subtitle.top, spec = true)
        row("Subtitle line height", 20f, subtitle.height, spec = true)
        val action = bounds("members-add")
        row("Add people: left", 1057.4f, action.left)
        row("Add people: top (2 dp down)", 82f, action.top, spec = true)
        row("Add people: width", 130.6f, action.width)
        row("Add people: height", 40f, action.height, spec = true)
        row("Add people: end (40 dp clear of the close button)", 1188f, action.right, spec = true)
        val tabs = bounds("members-tabs")
        row("Tabs: left", 508f, tabs.left, spec = true)
        row("Tabs: top (16 dp under the head)", 160f, tabs.top, spec = true)
        row("Tabs: width (full)", 720f, tabs.width, spec = true)
        row("Tabs: height", 40f, tabs.height, spec = true)
        val firstTab = bounds("members-tab-members")
        row("First tab width", 238.7f, firstTab.width, spec = true)
        val head = bounds("members-head")
        row("Section head top (24 dp under the tabs)", 224f, head.top, spec = true)
        row("Section head height", 26f, head.height, spec = true)
        row("Section head text left", 524f, textBounds("Members", "members-head").left, spec = true)
        val jan = bounds("member-jan")
        row("Row 1: top", 250f, jan.top, spec = true)
        row("Row 1: height (72, tall)", 72f, jan.height, spec = true)
        row("Row 1: left", 508f, jan.left, spec = true)
        row("Row 1: headline left (72 dp in)", 580f, textBounds("Jan", "member-jan").left, spec = true)
        row("Row 1: role text right (16 dp from the end)", 1212f, textBounds("Admin", "member-jan").right)
        val mira = bounds("member-mira.k")
        row("Row 2: top (2 dp gap)", 324f, mira.top, spec = true)
        writeTable("Desktop 1440 × 900: Members")

        runOnIdle { onNodeWithTag("members-tab-groups", useUnmergedTree = true).performClick() }
        waitForTag("group-row-reviewers")
        screenshot("groups-desktop")
        row("Groups: tabs top unchanged", 160f, bounds("members-tabs").top, spec = true)
        row("Groups: section head top", 224f, bounds("groups-own-head").top, spec = true)
        val reviewers = bounds("group-row-reviewers")
        // ui-agents.md §1: New group sits in this head now (the head with a button is 32 dp, as Add a group's was).
        row("Groups: row 1 top (head with New group: + 32)", 256f, reviewers.top, spec = true)
        row("Groups: row 1 height", 72f, reviewers.height, spec = true)
        row("Groups: New group label end (16 dp edge)", 1212f, textBounds("New group", "groups-own-head").right)
        row("Groups: Add (the page action) end", 1188f, bounds("members-add").right, spec = true)
        val ownEnd = bounds("groups-own").bottom
        row("Groups: organization head top (list + 24)", ownEnd + 24f, bounds("groups-organization-head").top, spec = true)
        row("Groups: organization row 1 top (head without a button + 26)", bounds("groups-organization-head").top + 26f, bounds("group-row-engineering").top, spec = true)
        writeTable("Desktop 1440 × 900: Groups")
    }

    @Test
    fun desktopGroupAndMemberPagesAndBlock() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val backend = onticBackend()
        show(SettingsDestination.WorkspaceGroup(StubGroupsBackend.REVIEWERS), backend)
        waitForTag("group-member-ben.h")
        screenshot("group-desktop")
        row("Crumb left", 524f, bounds("settings-breadcrumb").left, spec = true)
        row("Crumb top", 80f, bounds("settings-breadcrumb").top, spec = true)
        row("Crumb height", 20f, bounds("settings-breadcrumb").height, spec = true)
        row("Title top (4 dp under the crumb)", 104f, bounds("groups-page-title").top, spec = true)
        row("Subtitle top", 148f, bounds("groups-page-subtitle").top, spec = true)
        row("Add people: left", 1009.4f, bounds("group-add-people").left)
        row("Add people: top", 82f, bounds("group-add-people").top, spec = true)
        row("More: left", 1148f, bounds("group-more").left, spec = true)
        row("More: size", 40f, bounds("group-more").width, spec = true)
        val head = bounds("group-members-head")
        row("Members head top (subtitle 1 line here; ref wraps to 2)", 212f - 20f, head.top)
        val ben = bounds("group-member-ben.h")
        row("Row 1 height", 72f, ben.height, spec = true)
        row("Row 1: Remove text right (16 dp from the end)", 1212f, textBounds("Remove", "group-member-ben.h").right)
        writeTable("Desktop 1440 × 900: Group (Reviewers)")
    }

    @Test
    fun desktopMemberPage() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val backend = onticBackend()
        show(SettingsDestination.WorkspaceMember(StubGroupsBackend.LEA), backend)
        waitForTag("member-why-0")
        screenshot("member-desktop")
        row("Crumb top", 80f, bounds("settings-breadcrumb").top, spec = true)
        row("Title top", 104f, bounds("groups-page-title").top, spec = true)
        row("Subtitle top", 148f, bounds("groups-page-subtitle").top, spec = true)
        row("Add to a group: top", 82f, bounds("member-page-add-to-group").top, spec = true)
        row("More: left", 1148f, bounds("member-more").left, spec = true)
        row("Why head top", 192f, bounds("member-why-head").top, spec = true)
        val why = bounds("member-why-0")
        row("Why row top", 218f, why.top, spec = true)
        row("Why row height (60: 40 dp tile, two lines)", 60f, why.height, spec = true)
        row("Direct role row top", 352f, bounds("member-direct-role").top)
        writeTable("Desktop 1440 × 900: Member (Lea)")

        runOnIdle { onNodeWithTag("member-change-block", useUnmergedTree = true).performClick() }
        waitForTag("block-changes")
        screenshot("block-desktop")
        val blockDialog = bounds("block-dialog")
        row("Block dialog width (wide)", 560f, blockDialog.width, spec = true)
        row("Block dialog left (centred)", 440f, blockDialog.left, spec = true)
        row("Block dialog centred (top gap − bottom gap)", 0f, blockDialog.top - (900f - blockDialog.bottom), spec = true)
        row("Block dialog height (reference: at its 852 dp maximum, its What changes is longer)", 852f, blockDialog.height)
        assertTrue(blockDialog.height <= 852f, "the block dialog keeps 24 dp to the window")
        row("Block from: card left", 464f, bounds("block-scope").left, spec = true)
        row("Block from: card width", 512f, bounds("block-scope").width, spec = true)
        writeTable("Desktop 1440 × 900: Block Lea")
    }

    /**
     * Medium: 760 × 888 (the spec's 760 dp; the reference's medium frame draws its dialog 748 dp wide inside a 6 dp
     * border, so widths compare as reference + 12 and positions from the pane).
     */
    @Test
    fun mediumMembers() = runDesktopComposeUiTest(width = 760, height = 888) {
        show(SettingsDestination.WorkspaceMembers, onticBackend())
        waitForTag("member-jan")
        screenshot("members-medium")
        val pane = bounds("settings-pane")
        row("Pane left (280 dp sidebar)", 280f, pane.left, spec = true)
        row("Pane top", 8f, pane.top, spec = true)
        row("Pane width (reference 460 + 12)", 472f, pane.width, spec = true)
        row("Title, from the pane (40 + 16)", 56f, bounds("groups-page-title").left - pane.left, spec = true)
        row("Title, from the pane's top (32)", 32f, bounds("groups-page-title").top - pane.top, spec = true)
        row("Add people: from the pane's top (34)", 34f, bounds("members-add").top - pane.top, spec = true)
        row("Add people: end, from the pane's end (40 + 40)", 80f, pane.right - bounds("members-add").right, spec = true)
        val tabs = bounds("members-tabs")
        row("Tabs, from the pane (40)", 40f, tabs.left - pane.left, spec = true)
        row("Tabs width (reference 380 + 12)", 392f, tabs.width, spec = true)
        row("Tabs top, from the pane's top (title 2 lines, subtitle 3 in the reference)", 192f, tabs.top - pane.top)
        row("Row 1 height", 72f, bounds("member-jan").height, spec = true)
        row("Row 1, from the pane (40)", 40f, bounds("member-jan").left - pane.left, spec = true)
        writeTable("Medium 760 × 888: Members")
    }

    @Test
    fun phoneMembersAndGroup() = runDesktopComposeUiTest(width = 384, height = 884) {
        val backend = onticBackend()
        show(SettingsDestination.WorkspaceMembers, backend)
        waitForTag("member-jan")
        screenshot("members-phone")
        val back = bounds("settings-back")
        row("Top bar height (twice the back button's centre)", 64f, back.top + back.bottom, spec = true)
        row("Title left", 32f, bounds("groups-page-title").left, spec = true)
        row("Title top (Settings' phone page: 8 dp under the bar; reference 16)", 80f, bounds("groups-page-title").top)
        row("Title line height (28/36)", 36f, bounds("groups-page-title").height, spec = true)
        val subtitleBottom = bounds("groups-page-subtitle").bottom
        val action = bounds("members-add")
        row("Add people: left (under the head)", 32f, action.left, spec = true)
        row("Add people: 18 dp under the subtitle", 18f, action.top - subtitleBottom, spec = true)
        val tabs = bounds("members-tabs")
        row("Tabs left", 16f, tabs.left, spec = true)
        row("Tabs width", 352f, tabs.width, spec = true)
        row("Tabs: 16 dp under the action", 16f, tabs.top - action.bottom, spec = true)
        row("Section head: 24 dp under the tabs", 24f, bounds("members-head").top - tabs.bottom, spec = true)
        val jan = bounds("member-jan")
        row("Row 1 left", 16f, jan.left, spec = true)
        row("Row 1 width", 352f, jan.width, spec = true)
        row("Row 1 height", 72f, jan.height, spec = true)
        writeTable("Phone 384 × 884: Members & Groups")
    }

    @Test
    fun desktopInviteLinks() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val backend = onticBackend()
        show(SettingsDestination.WorkspaceMembers, backend)
        waitForTag("member-jan")
        runOnIdle { onNodeWithTag("members-tab-invitelinks", useUnmergedTree = true).performClick() }
        waitForTag("invite-link-l-reviewers")
        screenshot("links-desktop")
        val action = bounds("invite-links-new")
        row("Create invite link: left", 1022.5f, action.left)
        row("Create invite link: end", 1188f, action.right, spec = true)
        row("Invite links head top", 224f, bounds("invite-links-head").top, spec = true)
        val first = bounds("invite-link-l-reviewers")
        row("Row 1 top", 250f, first.top, spec = true)
        row("Row 1 height", 72f, first.height, spec = true)
        val copy = bounds("invite-link-copy-l-reviewers")
        row("Copy icon button: left", 1148f, copy.left, spec = true)
        row("Copy icon button: size", 40f, copy.width, spec = true)
        row("Row 2 top", 324f, bounds("invite-link-l-viewer").top, spec = true)
        writeTable("Desktop 1440 × 900: Invite links")
    }

    @Test
    fun desktopInviteLinkPages() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val backend = onticBackend()
        show(SettingsDestination.InviteLink(StubGroupsBackend.L_REVIEWERS), backend)
        waitForTag("invite-link-uses")
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("cloud.onticlabs.io/join/T7vQ2mXp9LkA"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        screenshot("link-desktop")
        val url = bounds("invite-link-url")
        row("URL segment: top", 218f, url.top, spec = true)
        row("URL segment: height", 56f, url.height, spec = true)
        val copy = bounds("invite-link-url-copy")
        row("Copy: left", 1130.8f, copy.left)
        row("Copy: top", 226f, copy.top, spec = true)
        row("Copy: end (8 dp in)", 1220f, copy.right, spec = true)
        val uses = bounds("invite-link-uses")
        row("Uses row: top", 324f, uses.top, spec = true)
        row("Uses row: height", 56f, uses.height, spec = true)
        val meter = bounds("invite-link-meter")
        row("Meter: top", 366f, meter.top, spec = true)
        row("Meter: height", 4f, meter.height, spec = true)
        row("Meter: left", 524f, meter.left, spec = true)
        row("Maximum uses row: height (stacked)", 108f, bounds("invite-link-max-uses").height, spec = true)
        writeTable("Desktop 1440 × 900: Invite link (Editor · Reviewers)")
    }

    @Test
    fun desktopUsedUpAndNewLink() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val backend = onticBackend()
        val host = testSettingsHost(SettingsDestination.InviteLink(StubGroupsBackend.L_VIEWER))
        setContent {
            HikiTheme(darkTheme = false) {
                CompositionLocalProvider(LocalReducedMotion provides true) { SettingsOverApp(host, backend) }
            }
        }
        waitForTag("invite-link-used-up")
        screenshot("link-used-desktop")
        val banner = bounds("invite-link-used-up")
        row("Used up banner: top", 192f, banner.top, spec = true)
        row("Used up banner: height", 84f, banner.height)
        row("Link segment: 24 dp under the banner", 24f + 26f, bounds("invite-link-url").top - banner.bottom)
        writeTable("Desktop 1440 × 900: Invite link used up")

        runOnIdle { host.controller.navigate(SettingsDestination.NewInviteLink) }
        waitForTag("invite-link-role")
        screenshot("newlink-desktop")
        // Member | Guest (2026-12-01) comes first in an organization workspace; the role follows 2 dp under it.
        val account = bounds("invite-link-account")
        row("Account row: top", 218f, account.top, spec = true)
        row("Account row: height (stacked, 108)", 108f, account.height, spec = true)
        val role = bounds("invite-link-role")
        row("Role row: 2 dp under the account", account.bottom + 2f, role.top, spec = true)
        row("Role row: height (stacked, 108)", 108f, role.height, spec = true)
        row("Role buttons: left", 524f, bounds("invite-role-admin").left, spec = true)
        row("Role buttons: top", role.top + 60f, bounds("invite-role-admin").top, spec = true)
        // ui-agents.md §1: May add agents follows the role (2 dp gap); the groups are their own section.
        row("May add agents row: 2 dp under the role", role.bottom + 2f, bounds("invite-link-agents").top, spec = true)
        row("Group switch row: height", 72f, bounds("invite-group-reviewers").height, spec = true)
        writeTable("Desktop 1440 × 900: New invite link")
    }

    @Test
    fun phoneGroupPage() = runDesktopComposeUiTest(width = 384, height = 884) {
        val backend = onticBackend()
        show(SettingsDestination.WorkspaceGroup(StubGroupsBackend.REVIEWERS), backend)
        waitForTag("group-member-ben.h")
        screenshot("group-phone")
        row("Crumb left", 32f, bounds("settings-breadcrumb").left, spec = true)
        row("Title: 4 dp under the crumb", 4f, bounds("groups-page-title").top - bounds("settings-breadcrumb").bottom, spec = true)
        val action = bounds("group-add-people")
        row("Add people left", 32f, action.left, spec = true)
        row("More left (8 dp after Add people)", action.right + 8f, bounds("group-more").left, spec = true)
        // ui-agents.md §1: "In Ontic Labs" (role, May add agents) comes first now.
        row("In Ontic Labs head: 24 dp under the actions", 24f, bounds("group-here-head").top - action.bottom, spec = true)
        row("Members head: 24 dp under that section", 24f + 26f, bounds("group-members-head").top - bounds("group-here").bottom)
        row("Row 1 height", 72f, bounds("group-member-ben.h").height, spec = true)
        writeTable("Phone 384 × 884: Group (Reviewers)")
    }
}
