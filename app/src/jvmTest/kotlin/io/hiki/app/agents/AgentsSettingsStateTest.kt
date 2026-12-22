package io.hiki.app.agents

import io.hiki.app.groups.MembersGroupsState
import io.hiki.app.groups.RecordingGroupsHost
import io.hiki.app.groups.StubGroupsBackend
import io.hiki.app.sharing.StubShareBackend
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A host that records snackbars, navigation and copies. */
class RecordingAgentsHost : AgentsSettingsHost {
    val snackbars = mutableListOf<String>()
    val opened = mutableListOf<String>()
    val copied = mutableListOf<String>()
    var backToListCount = 0

    override suspend fun showSnackbar(message: String, actionLabel: String?): Boolean {
        snackbars += message
        return false
    }

    override fun openAgent(agentId: String) {
        opened += agentId
    }

    override fun backToList() {
        backToListCount++
    }

    override fun copyText(text: String) {
        copied += text
    }
}

/** Account → Agents over a TEMPORARY stub directory; calls run at once (the stub never suspends). */
fun stubAgentsState(directory: AgentsBackend = StubAgentDirectory(), host: RecordingAgentsHost = RecordingAgentsHost()): AgentsSettingsState =
    AgentsSettingsState(directory, myName = "Jan", serverName = "Ontic", host = host, scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined), now = { StubShareBackend.NOW }).also { it.load() }

/** Account settings → Agents (hiki/docs/ui-agents.md §4, M9.6): the list, New agent, keys shown once, Revoke, Delete. */
class AgentsSettingsStateTest {
    @Test
    fun mayReadMyInboxIsOffUntilSwitchedOn() {
        val state = stubAgentsState()
        val agentId = assertNotNull(state.list).agents.first().agentId
        state.loadAgent(agentId)
        val agent = assertNotNull(state.details[agentId]).agent
        assertFalse(agent.mayReadInbox, "default off")
        state.setMayReadInbox(agent, true)
        assertTrue(assertNotNull(state.details[agentId]).agent.mayReadInbox)
        state.loadAgent(agentId)
        assertTrue(assertNotNull(state.details[agentId]).agent.mayReadInbox, "kept by the backend")
    }

    @Test
    fun theListShowsYourAgentsWithKeysUseAndReach() {
        val state = stubAgentsState()
        val list = assertNotNull(state.list)
        assertEquals(listOf("Claude", "Sorting bot"), list.agents.map { it.name })
        assertEquals("2 keys · last used 2 hours ago · 2 pages in 1 workspace", agentListSupport(list.agents[0], StubShareBackend.NOW))
        assertEquals("1 key · last used yesterday · Jan’s notes, whole workspace", agentListSupport(list.agents[1], StubShareBackend.NOW))
        assertEquals("https://ontic.example/mcp", list.mcpUrl)
        state.copyMcpAddress()
    }

    @Test
    fun newAgentShowsItsFirstKeyOnceThenListsTheAgent() {
        val host = RecordingAgentsHost()
        val state = stubAgentsState(host = host)
        state.startNewAgent()
        state.createAgent()
        assertEquals("Give it a name", state.dialogError)
        state.dialogName = "Research assistant"
        state.createAgent()
        val open = assertIs<AgentsDialog.NewAgent>(state.dialog)
        val created = assertNotNull(open.created)
        val secret = created.firstKey.secret
        assertTrue(secret.startsWith("hiki_agent_"))
        assertEquals(secret, state.createdKey()?.secret)
        state.copyKey()
        state.copyConfig()
        assertEquals(secret, host.copied[0])
        assertTrue(host.copied[1].contains(secret))

        state.closeDialog()
        assertNull(state.dialog)
        assertNull(state.createdKey(), "the key is gone with its dialog")
        assertTrue(state.list!!.agents.any { it.name == "Research assistant" && it.keyCount == 1 && agentReachSummary(it) == "no pages yet" })
        assertEquals("Research assistant created. Share pages with it from a page’s Share button", host.snackbars.last())
        assertFalse(state.list.toString().contains(secret) || state.details.toString().contains(secret))
    }

    @Test
    fun aNewKeyIsShownOnceWithItsExpiry() {
        val state = stubAgentsState()
        state.loadAgent(StubAgentDirectory.CLAUDE)
        val claude = state.details[StubAgentDirectory.CLAUDE]!!
        assertEquals(listOf("Claude Code", "Desktop script"), claude.keys.map { it.name })
        assertEquals("created 3 November · last used 2 hours ago · never expires", keySupport(claude.keys[0], StubShareBackend.NOW))
        assertEquals("created 10 November · not used yet · expires 1 December", keySupport(claude.keys[1], StubShareBackend.NOW))
        assertEquals(listOf("Journal", "Recipes"), claude.access.map { it.title })

        state.startNewKey(claude.agent)
        state.dialogName = "Laptop"
        state.chooseKeyExpiry(KeyExpiry.Days30)
        assertEquals("Expires on 17 December", expiryLine(KeyExpiry.Days30, StubShareBackend.NOW))
        state.createKey()
        val open = assertIs<AgentsDialog.NewKey>(state.dialog)
        val key = assertNotNull(open.created)
        assertEquals("Laptop", key.key.name)
        assertEquals(StubShareBackend.NOW + 30 * 86_400_000L, key.key.expiresAt)
        assertEquals(3, state.details[StubAgentDirectory.CLAUDE]!!.keys.size)
        state.chooseKeyExpiry(KeyExpiry.Never)
        assertEquals(KeyExpiry.Days30, (state.dialog as AgentsDialog.NewKey).expiry, "the created state keeps what was created")
        state.closeDialog()
        assertNull(state.createdKey())
    }

    @Test
    fun revokeCutsAKeyOffAtOnce() {
        val host = RecordingAgentsHost()
        val state = stubAgentsState(host = host)
        state.loadAgent(StubAgentDirectory.CLAUDE)
        val key = state.details[StubAgentDirectory.CLAUDE]!!.keys.first()
        state.revokeKey(StubAgentDirectory.CLAUDE, key)
        assertEquals(listOf("Desktop script"), state.details[StubAgentDirectory.CLAUDE]!!.keys.map { it.name })
        assertEquals("Claude Code revoked. A client using it is cut off at once", host.snackbars.last())
        assertEquals(1, state.list!!.agents.first().keyCount)
    }

    @Test
    fun renameAndDeleteAsk() {
        val host = RecordingAgentsHost()
        val state = stubAgentsState(host = host)
        state.openAgent(StubAgentDirectory.CLAUDE)
        assertEquals(listOf(StubAgentDirectory.CLAUDE), host.opened)
        state.loadAgent(StubAgentDirectory.CLAUDE)
        state.startRename(state.details[StubAgentDirectory.CLAUDE]!!.agent)
        assertEquals("Claude", state.dialogName)
        state.dialogName = "Claude Code"
        state.rename()
        assertNull(state.dialog)
        assertEquals("Claude Code", state.details[StubAgentDirectory.CLAUDE]!!.agent.name)

        state.startDelete(StubAgentDirectory.CLAUDE)
        val delete = assertIs<AgentsDialog.Delete>(state.dialog)
        assertEquals(2, delete.detail.access.size, "What changes lists every grant")
        state.delete()
        assertNull(state.dialog)
        assertEquals(1, host.backToListCount)
        assertEquals(listOf("Sorting bot"), state.list!!.agents.map { it.name })
        assertEquals("Claude Code deleted. Its keys no longer work", host.snackbars.last())
    }

    @Test
    fun noAgentsShowsTheEmptyStateAndAServerWithoutAgentsHidesThem() {
        val empty = stubAgentsState(StubAgentDirectory(seed = false))
        assertTrue(empty.list!!.agents.isEmpty())
        // A server older than M9.4: `HttpAgentsBackend` answers its missing route so.
        val unavailable = stubAgentsState(object : AgentsBackend by StubAgentDirectory() {
            override suspend fun agents(): io.hiki.app.sharing.ShareCall<AgentList> = agentsNotAvailableYet
        })
        assertTrue(unavailable.unavailable)
        assertNull(unavailable.list)
    }

    @Test
    fun whoHasAccessAndAMembersAgentsComeFromTheAgentsSeam() {
        val groups = StubGroupsBackend()
        val directory = StubAgentDirectory(seed = false)
        directory.agentsById["a-lea"] = StubAgent("a-lea", "Lea’s bot", StubGroupsBackend.MIRA, "Mira Kovač", StubShareBackend.NOW, null)
        directory.grants += StubAgentGrant("a-lea", groups.workspaceId, "Ontic Labs", "p-budget", "Budget", null, "Ontic Labs › Projects", 0, "edit", "Mira", StubShareBackend.NOW)
        val state = MembersGroupsState(
            backend = groups,
            workspaceName = "Ontic Labs",
            organization = io.hiki.app.groups.OrganizationContext(StubGroupsBackend.ORG, "Ontic", true),
            serverName = "Ontic cloud",
            myUsername = "jan",
            host = RecordingGroupsHost(),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            agents = directory,
        ).also { it.load() }
        state.loadMember(StubGroupsBackend.MIRA)
        val agent = state.agentsHere[StubGroupsBackend.MIRA]!!.single()
        assertEquals("Lea’s bot", agent.name)
        assertEquals("Can edit on Budget", io.hiki.app.groups.agentReachText(agent))
        state.loadMember(StubGroupsBackend.BEN)
        assertTrue(state.agentsHere[StubGroupsBackend.BEN]!!.isEmpty())
    }

    @Test
    fun theSecretNeverPrints() {
        val secret = KeySecret(AgentKey("k", "Laptop", 0, null, null), "hiki_agent_secret", "https://x/mcp")
        assertFalse(secret.toString().contains("hiki_agent_secret"))
        assertEquals("{\n  \"mcpServers\": {\n    \"hiki\": {\n      \"type\": \"http\",\n      \"url\": \"https://x/mcp\",\n      \"headers\": {\n        \"Authorization\": \"Bearer hiki_agent_secret\"\n      }\n    }\n  }\n}", mcpConfigSnippet("https://x/mcp", "hiki_agent_secret"))
    }

    @Test
    fun theNameRowSaysYourAgentNeverYousAgent() {
        assertEquals("Shown as “Claude · Jan’s agent” in Who has access", agentShownAsText("Claude", "Jan Becker"))
        assertEquals("Shown as “Claude · Your agent” in Who has access", agentShownAsText("Claude", "You"))
        assertEquals("Shown as “Claude · Your agent” in Who has access", agentShownAsText("Claude", " "))
    }

    // ---- Connections (M9.8, ui-oauth.md §6) ----

    @Test
    fun listRowsSayConnectedViaTheAppsDomain() {
        val state = stubAgentsState(StubAgentDirectory(seedConnections = true))
        val rows = state.list!!.agents.associate { it.name to state.listSupport(it) }
        assertEquals("Connected via Claude Code · 2 keys · last used 10 minutes ago · 2 pages in 1 workspace", rows["Claude"], "a tool on a computer is named by its app")
        assertEquals("Connected via claude.ai · last used 2 hours ago · 1 page in 1 workspace", rows["Claude web"], "no keys: no key count")
        assertEquals("Connected via chatgpt.com · last used yesterday · Ontic Labs, whole workspace", rows["ChatGPT"])
        assertEquals("1 key · last used yesterday · Jan’s notes, whole workspace", rows["Sorting bot"], "no connections: as before")
        val unloaded = AgentSummary("a", "Bot", 0L, keyCount = 0, lastUsedAt = null, pageCount = 0, workspaceCount = 0, connectionCount = 2)
        assertEquals("2 connections · not used yet · no pages yet", agentListSupport(unloaded, StubShareBackend.NOW), "counted until they load")
    }

    @Test
    fun anAgentsPageListsItsConnectionsAndAnAgentByConsentHasNoKeys() {
        val state = stubAgentsState(StubAgentDirectory(seedConnections = true))
        state.loadAgent(StubAgentDirectory.CLAUDE_WEB)
        val detail = state.details.getValue(StubAgentDirectory.CLAUDE_WEB)
        assertTrue(detail.keys.isEmpty())
        val connection = detail.connections.single()
        assertEquals("Read and edit", connectionAccessText(connection))
        assertEquals("claude.ai · connected 18 November · last used 2 hours ago", connectionSupport(connection, StubShareBackend.NOW))
        state.loadAgent(StubAgentDirectory.CHATGPT)
        assertEquals("Read only", connectionAccessText(state.details.getValue(StubAgentDirectory.CHATGPT).connections.single()))
        state.loadAgent(StubAgentDirectory.CLAUDE)
        assertEquals(
            "claude.ai · on a computer (localhost) · connected 15 November · last used 10 minutes ago",
            connectionSupport(state.details.getValue(StubAgentDirectory.CLAUDE).connections.single(), StubShareBackend.NOW),
        )
    }

    @Test
    fun disconnectAsksThenSignsTheAppOutAndKeepsTheAgent() {
        val host = RecordingAgentsHost()
        val directory = StubAgentDirectory(seedConnections = true)
        val state = stubAgentsState(directory, host)
        state.loadAgent(StubAgentDirectory.CLAUDE_WEB)
        val detail = state.details.getValue(StubAgentDirectory.CLAUDE_WEB)
        state.startDisconnect(detail.agent, detail.connections.single())
        val open = assertIs<AgentsDialog.Disconnect>(state.dialog)
        assertEquals("Claude web", open.agentName)
        assertEquals(1, directory.agentsById.getValue(StubAgentDirectory.CLAUDE_WEB).connections.size, "nothing changes until confirmed")
        state.closeDialog()
        assertEquals(1, state.details.getValue(StubAgentDirectory.CLAUDE_WEB).connections.size)

        state.startDisconnect(detail.agent, detail.connections.single())
        state.disconnect()
        assertNull(state.dialog)
        assertTrue(state.details.getValue(StubAgentDirectory.CLAUDE_WEB).connections.isEmpty())
        assertEquals("claude.ai", state.disconnectedFrom[StubAgentDirectory.CLAUDE_WEB], "the page keeps Connections: connect again from claude.ai")
        assertEquals("Claude on claude.ai disconnected", host.snackbars.last())
        val agent = state.list!!.agents.single { it.agentId == StubAgentDirectory.CLAUDE_WEB }
        assertEquals(0, agent.connectionCount)
        assertEquals("0 keys · last used 2 hours ago · 1 page in 1 workspace", state.listSupport(agent), "the agent and its access stay")
    }
}
