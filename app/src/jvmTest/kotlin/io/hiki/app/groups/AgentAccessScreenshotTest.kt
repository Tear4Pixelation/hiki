package io.hiki.app.groups

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasTestTag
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
import io.hiki.app.sharing.ShareDialogForTest
import io.hiki.app.sharing.SharedPageInfo
import io.hiki.app.sharing.StubShareBackend
import io.hiki.app.sharing.stubDialogState
import io.hiki.app.theme.HikiTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.Test

/**
 * Review screenshots of M9.2 and M9.3 (hiki/docs/ui-agents.md §1–§3, reference Protiki/agents/agents.html screens 1, 2
 * and 4) at the desktop frame, 1440 × 900: Members with the Agents tags and No role, Groups with a role on every row,
 * the group role menu, the Add dialog, a member's and a group's page, the invite link editor, Who has access with its
 * Pages dialog, and the Share dialog of a personal page. Written to build/agent-access/.
 */
@OptIn(ExperimentalTestApi::class)
class AgentAccessScreenshotTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val outputDirectory = File("build/agent-access").also { it.mkdirs() }

    @AfterTest
    fun cleanUp() = scope.cancel()

    private fun ComposeUiTest.screenshot(name: String) {
        waitForIdle()
        // A menu or dialog popup is a second root over the window: draw every root, in order.
        val layers = onAllNodes(isRoot()).fetchSemanticsNodes().indices.map { index -> onAllNodes(isRoot())[index].captureToImage().toAwtImage() }
        val image = java.awt.image.BufferedImage(layers.first().width, layers.first().height, java.awt.image.BufferedImage.TYPE_INT_ARGB)
        val graphics = image.createGraphics()
        layers.forEach { layer -> graphics.drawImage(layer, 0, 0, null) }
        graphics.dispose()
        ImageIO.write(image, "png", File(outputDirectory, "$name.png"))
    }

    private fun ComposeUiTest.waitForTag(tag: String) {
        waitUntil(timeoutMillis = 10_000) { onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        waitForIdle()
    }

    private fun ComposeUiTest.click(tag: String) = runOnIdle { onNodeWithTag(tag, useUnmergedTree = true).performClick() }

    private fun backend(personal: Boolean): StubAccountBackend {
        val workspaceId = if (personal) "personal" else "acme-wiki"
        val backend = signedInSettingsStub(scope, workspaceId = workspaceId)
        backend.nameWorkspace(backend.currentIdentity.value!!.accountKey, workspaceId, if (personal) "Jan’s notes" else "Ontic Labs")
        backend.stubOrganizations = listOf(OrganizationInfo("acme", "Ontic", "owner", canCreateWorkspaces = true, administers = true))
        backend.stubGroupsBackend = StubGroupsBackend().also { it.personal = personal }
        return backend
    }

    private fun ComposeUiTest.show(destination: SettingsDestination, backend: StubAccountBackend) {
        setContent {
            HikiTheme(darkTheme = false) {
                CompositionLocalProvider(LocalReducedMotion provides true) { SettingsOverApp(remember { testSettingsHost(destination) }, backend) }
            }
        }
    }

    @Test
    fun membersGroupsAndAdd() = runDesktopComposeUiTest(width = 1440, height = 900) {
        show(SettingsDestination.WorkspaceMembers, backend(personal = false))
        waitForTag("member-jan")
        screenshot("1-members")
        click("members-tab-groups")
        waitForTag("group-row-reviewers")
        screenshot("2-groups")
        click("group-role-reviewers")
        waitForTag("group-agents-toggle")
        screenshot("3-group-role-menu")
        runOnIdle { onNodeWithTag("group-role-reviewers", useUnmergedTree = true).performClick() }
        click("members-add")
        waitForTag("add-dialog")
        screenshot("4-add-empty")
        click("add-group-design-guild")
        click("add-agents")
        screenshot("5-add-picked")
    }

    @Test
    fun memberPage() = runDesktopComposeUiTest(width = 1440, height = 900) {
        show(SettingsDestination.WorkspaceMember(StubGroupsBackend.MIRA), backend(personal = false))
        waitForTag("member-agents")
        waitForTag("member-agents-here")
        screenshot("6-member-mira")
    }

    @Test
    fun groupPage() = runDesktopComposeUiTest(width = 1440, height = 900) {
        show(SettingsDestination.WorkspaceGroup(StubGroupsBackend.ENGINEERING), backend(personal = false))
        waitForTag("group-agents")
        screenshot("7-group-engineering")
    }

    @Test
    fun inviteLinkEditor() = runDesktopComposeUiTest(width = 1440, height = 900) {
        show(SettingsDestination.NewInviteLink, backend(personal = false))
        waitForTag("invite-link-agents")
        screenshot("8-new-invite-link")
    }

    @Test
    fun whoHasAccessOfAPersonalWorkspace() = runDesktopComposeUiTest(width = 1440, height = 900) {
        show(SettingsDestination.WorkspaceMembers, backend(personal = true))
        waitForTag("who-person-mira.k")
        screenshot("9-who-has-access")
        click("who-person-mira.k")
        waitForTag("pages-list")
        screenshot("10-pages-dialog")
    }

    @Test
    fun theShareDialogOfAPersonalPage() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val state = stubDialogState(
            backend = StubShareBackend(workspaceName = "Jan’s notes", organizationName = null),
            page = SharedPageInfo(StubShareBackend.BUDGET, "Budget", "Jan’s notes › Projects"),
        )
        setContent { ShareDialogForTest(state, dark = false) }
        waitForTag("share-row-you")
        screenshot("11-share-personal")
    }
}
