package io.hiki.app.agents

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
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import io.hiki.app.accounts.StubAccountBackend
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.settings.SettingsDestination
import io.hiki.app.settings.SettingsOverApp
import io.hiki.app.settings.signedInSettingsStub
import io.hiki.app.settings.testSettingsHost
import io.hiki.app.sharing.ShareDialogForTest
import io.hiki.app.sharing.ShareDialogState
import io.hiki.app.sharing.SharedPageInfo
import io.hiki.app.sharing.StubShareBackend
import io.hiki.app.sharing.WireLevels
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
 * Review screenshots of M9.6 (hiki/docs/ui-agents.md §3 and §4, reference Protiki/agents/agents.html screens 3, 4 and
 * 5) at the desktop frame, 1440 × 900: the Share dialog with the Agent button and the Agents row, Add agent's menu, an
 * agent picked, New agent (name, then the key once), agent rows and their menus, the whys, the disabled Agent button,
 * a personal page; Account → Agents (list, empty, an agent's page, New key and its created state, New agent created,
 * Delete). Written to build/agents/.
 */
@OptIn(ExperimentalTestApi::class)
class AgentsScreenshotTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val outputDirectory = File("build/agents").also { it.mkdirs() }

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

    private fun ComposeUiTest.shareDialog(state: ShareDialogState) {
        setContent { ShareDialogForTest(state, dark = false) }
        waitForTag("share-row-you")
    }

    @Test
    fun shareDialogWithAgents() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val state = stubDialogState()
        shareDialog(state)
        waitForTag("share-row-agents")
        screenshot("1-share-agents-row")
        click("share-agent-button")
        waitForTag("share-agent-new")
        screenshot("2-share-agent-menu")
        click("share-agent-pick-${StubAgentDirectory.CLAUDE}")
        waitForTag("share-picker-agent-info")
        screenshot("3-share-agent-picked")
        click("share-picker-share")
        waitForTag("share-row-agent-${StubAgentDirectory.CLAUDE}")
        screenshot("4-share-with-agents")
        click("share-agent-level-${StubAgentDirectory.HELPER}")
        waitForTag("share-agent-menu-remove")
        screenshot("5-share-agent-level-menu")
        runOnIdle { state.openMenu = null }
        click("share-agents-level")
        waitForTag("share-agents-menu-none")
        screenshot("6-share-agents-row-menu")
        runOnIdle { state.openMenu = null }
        click("share-row-agents")
        waitForTag("share-why-done")
        screenshot("7-share-why-agents")
        click("share-why-done")
        click("share-row-agent-${StubAgentDirectory.HELPER}")
        waitForTag("share-why-reason-2")
        screenshot("8-share-why-agent")
    }

    @Test
    fun shareDialogNewAgent() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val state = stubDialogState()
        shareDialog(state)
        waitForTag("share-agent-button")
        runOnIdle { state.agents.openNewAgent() }
        waitForTag("share-new-agent-name")
        runOnIdle { state.agents.newAgent!!.name = "Research assistant" }
        screenshot("9-share-new-agent-name")
        click("share-new-agent-create")
        waitForTag("key-once-secret")
        screenshot("10-share-new-agent-created")
    }

    @Test
    fun shareDialogAgentButtonDisabled() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val state = stubDialogState(StubShareBackend().also { it.callerId = "u-tomas" })
        shareDialog(state)
        waitForTag("share-agent-button")
        screenshot("11-share-agent-no-permission")
    }

    @Test
    fun shareDialogAgentsOff() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val state = stubDialogState()
        runOnIdle { state.agents.setAgentsRow(WireLevels.NONE) }
        shareDialog(state)
        waitForTag("share-row-agent-${StubAgentDirectory.HELPER}")
        screenshot("12-share-agents-off")
    }

    @Test
    fun shareDialogPersonalPageWithAnAgent() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val state = stubDialogState(StubShareBackend(workspaceName = "Jan’s notes", organizationName = null), SharedPageInfo(StubShareBackend.BUDGET, "Budget", "Jan’s notes › Projects"))
        shareDialog(state)
        waitForTag("share-agent-button")
        click("share-agent-button")
        waitForTag("share-agent-new")
        click("share-agent-pick-${StubAgentDirectory.CLAUDE}")
        click("share-picker-share")
        waitForTag("share-row-agent-${StubAgentDirectory.CLAUDE}")
        screenshot("13-share-personal-with-agent")
    }

    private fun settingsBackend(directory: AgentsBackend = StubAgentDirectory()): StubAccountBackend {
        val backend = signedInSettingsStub(scope, workspaceId = "acme-wiki")
        backend.nameWorkspace(backend.currentIdentity.value!!.accountKey, "acme-wiki", "Ontic Labs")
        backend.stubAgentsBackend = directory
        return backend
    }

    private fun ComposeUiTest.settings(destination: SettingsDestination, backend: StubAccountBackend) {
        setContent {
            HikiTheme(darkTheme = false) {
                CompositionLocalProvider(LocalReducedMotion provides true) { SettingsOverApp(remember { testSettingsHost(destination) }, backend) }
            }
        }
    }

    @Test
    fun accountAgentsList() = runDesktopComposeUiTest(width = 1440, height = 900) {
        settings(SettingsDestination.AccountAgents, settingsBackend())
        waitForTag("agents-list")
        screenshot("14-account-agents")
        click("agents-new")
        waitForTag("agents-new-name")
        screenshot("15-account-new-agent")
    }

    @Test
    fun accountAgentsNewAgentCreated() = runDesktopComposeUiTest(width = 1440, height = 900) {
        settings(SettingsDestination.AccountAgents, settingsBackend())
        waitForTag("agents-list")
        click("agents-new")
        waitForTag("agents-new-name")
        runOnIdle {
            onNode(androidx.compose.ui.test.hasSetTextAction() and androidx.compose.ui.test.hasAnyAncestor(hasTestTag("agents-new-name")), useUnmergedTree = true)
                .performTextInput("Research assistant")
        }
        click("agents-new-create")
        waitForTag("agents-created-done")
        screenshot("16-account-new-agent-created")
    }

    @Test
    fun accountAgentsEmpty() = runDesktopComposeUiTest(width = 1440, height = 900) {
        settings(SettingsDestination.AccountAgents, settingsBackend(StubAgentDirectory(seed = false)))
        waitForTag("agents-empty")
        screenshot("17-account-agents-empty")
    }

    @Test
    fun accountAgentPage() = runDesktopComposeUiTest(width = 1440, height = 900) {
        settings(SettingsDestination.AccountAgent(StubAgentDirectory.CLAUDE), settingsBackend())
        waitForTag("agent-keys")
        screenshot("18-account-agent-claude")
        click("agent-new-key")
        waitForTag("agents-new-key-name")
        click("agents-expiry-days30")
        screenshot("19-account-new-key")
        click("agents-new-key-create")
        waitForTag("key-once-secret")
        screenshot("20-account-key-created")
        click("agents-key-done")
        // "May read my inbox" (user request 2026-11-28) sits above Delete agent: switch it on, scroll down.
        runOnIdle { onNodeWithTag("agent-may-read-inbox", useUnmergedTree = true).performScrollTo().performClick() }
        waitForIdle()
        screenshot("18b-account-agent-may-read-inbox")
        runOnIdle { onNodeWithTag("agent-delete", useUnmergedTree = true).performScrollTo() }
        click("agent-delete")
        waitForTag("agents-delete-confirm")
        screenshot("21-account-delete-agent")
    }

    /** M9.8 (ui-oauth.md §6, reference Protiki/oauth-consent/oauth-consent.html screen 6): connections in Account → Agents. */
    @Test
    fun accountAgentConnections() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val backend = settingsBackend(StubAgentDirectory(seedConnections = true))
        settings(SettingsDestination.AccountAgents, backend)
        waitForTag("agents-list")
        waitForIdle()
        screenshot("22-account-agents-connected")
        click("agents-row-${StubAgentDirectory.CLAUDE_WEB}")
        waitForTag("agent-connections")
        screenshot("23-account-agent-connection-no-keys")
        click("agent-disconnect-c1")
        waitForTag("agents-disconnect-confirm")
        screenshot("24-account-disconnect")
        click("agents-disconnect-confirm")
        waitForTag("agent-no-connections")
        screenshot("25-account-disconnected")
    }

    @Test
    fun accountAgentConnectionAndKeys() = runDesktopComposeUiTest(width = 1440, height = 900) {
        settings(SettingsDestination.AccountAgent(StubAgentDirectory.CLAUDE), settingsBackend(StubAgentDirectory(seedConnections = true)))
        waitForTag("agent-connections")
        screenshot("26-account-agent-connection-and-keys")
    }

    @Test
    fun accountAgentReadOnly() = runDesktopComposeUiTest(width = 1440, height = 900) {
        settings(SettingsDestination.AccountAgent(StubAgentDirectory.CHATGPT), settingsBackend(StubAgentDirectory(seedConnections = true)))
        waitForTag("agent-connections")
        screenshot("27-account-agent-read-only")
    }
}
