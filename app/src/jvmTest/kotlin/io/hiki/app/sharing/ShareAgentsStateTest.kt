package io.hiki.app.sharing

import io.hiki.app.agents.StubAgentDirectory
import io.hiki.core.access.AccessLevel
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Agents in the page share dialog (hiki/docs/ui-agents.md §3, M9.6) over the TEMPORARY stub: Add agent lists only your
 * own agents, New agent shows its key once and forgets it on leaving, agents never get Full, the disabled reasons, the
 * Agents row and the whys.
 */
class ShareAgentsStateTest {
    private fun agentRow(state: ShareDialogState, agentId: String): PageAgentRow? = state.agents.page?.agents?.firstOrNull { it.agentId == agentId }

    @Test
    fun addAgentListsOnlyYourOwnAgentsAndOthersShowWhose() {
        val state = stubDialogState()
        val page = assertNotNull(state.agents.page)
        assertTrue(state.agents.available)
        assertEquals(listOf("Claude", "Sorting bot"), page.mine.map { it.name }, "only the caller's agents; Mira's Research helper is not offered")
        assertNull(page.addBlocked)
        val helper = assertNotNull(agentRow(state, StubAgentDirectory.HELPER))
        assertEquals("Mira’s agent", agentRowSupport(helper, stubTitles::get))
        assertEquals(WireLevels.VIEW, helper.level)
        assertEquals("2 keys · last used 2 hours ago", myAgentSupport(page.mine.first(), StubShareBackend.NOW))
    }

    @Test
    fun theAgentsRowFollowsTheMembersRowAndCapsEveryAgent() {
        val state = stubDialogState()
        val row = assertNotNull(state.agents.page?.agentsRow)
        assertEquals("Any agent people bring · via Projects", agentsRowSupport(row, stubTitles::get))
        assertEquals("Can edit", agentsRowLabel(row.level))

        state.agents.setAgentsRow(WireLevels.NONE)
        val off = assertNotNull(state.agents.page?.agentsRow)
        assertEquals("No agents here or in subpages · changed here", agentsRowSupport(off, stubTitles::get))
        val helper = assertNotNull(agentRow(state, StubAgentDirectory.HELPER))
        assertTrue(helper.agentsOff)
        assertEquals("Mira’s agent · agents are off here", agentRowSupport(helper, stubTitles::get))
        val host = state.host as RecordingShareHost
        assertEquals("No agents on Budget or its subpages. Research helper lose access now." to "Undo", host.snackbars.last())
        assertEquals("Agents are off on this page", state.agents.blockedReason())

        // Why of the row: who set it, the owner cap, never Full, who adds agents.
        state.agents.openAgentsRowWhy()
        val why = assertIs<AgentWhyDialog>(state.smallDialog)
        assertEquals("Why agents can’t open Budget", why.title)
        assertEquals(listOf("No access set here", "Capped at each owner", "Never full access", "Who adds agents"), why.reasons!!.map { it.headline })
        assertTrue(why.reasons!!.first().decides)
    }

    @Test
    fun undoOfTheAgentsRowRestoresTheInheritedLevel() {
        val host = RecordingShareHost().also { it.useActions = true }
        val state = stubDialogState(host = host)
        state.agents.setAgentsRow(WireLevels.VIEW)
        assertEquals("Any agent people bring · via Projects", agentsRowSupport(state.agents.page!!.agentsRow!!, stubTitles::get))
    }

    @Test
    fun pickingYourAgentSharesAtMostCanEditAndMarksItHere() {
        val state = stubDialogState()
        val claude = state.agents.page!!.mine.first { it.agentId == StubAgentDirectory.CLAUDE }
        state.picker.level = AccessLevel.Full
        state.picker.levelChosen = true
        state.agents.openPickerMenu()
        assertEquals(AgentPickerMenu, state.openMenu)
        state.agents.pick(claude)
        assertNull(state.openMenu)
        assertTrue(state.agents.isHere(claude), "a picked agent reads Here")
        assertEquals(AccessLevel.View, state.picker.level, "Full gives way to Can view once an agent is picked")
        assertEquals(listOf(AccessLevel.Edit, AccessLevel.View), state.agents.agentLevels, "agents are offered Can edit and Can view, never Full")
        assertEquals("Claude can then read Budget and its subpages through MCP, never more than you.", pickedAgentsInfo(state))

        state.choosePickerLevel(AccessLevel.Edit)
        state.sharePicked()
        assertTrue(state.picker.picked.isEmpty())
        val row = assertNotNull(agentRow(state, StubAgentDirectory.CLAUDE))
        assertEquals(WireLevels.EDIT, row.level)
        assertEquals("Your agent", agentRowSupport(row, stubTitles::get))
        assertTrue(state.agents.page!!.mine.first { it.agentId == StubAgentDirectory.CLAUDE }.here)
        assertEquals("Shared Budget with Claude. It can edit it through MCP now" to null, (state.host as RecordingShareHost).snackbars.last())
    }

    @Test
    fun agentsNeverGetFullAccess() {
        val backend = StubShareBackend()
        val call = runBlocking { backend.setAgentLevel(StubShareBackend.BUDGET, StubAgentDirectory.CLAUDE, WireLevels.FULL) }
        assertEquals(ShareCall.Refused("invalidLevel", "agentsNeverFull"), call)
        // A row's menu asked for Full (it never offers it) still gives Can edit.
        val state = stubDialogState(backend)
        state.agents.setLevel(agentRow(state, StubAgentDirectory.HELPER)!!, AccessLevel.Full)
        assertEquals(WireLevels.EDIT, agentRow(state, StubAgentDirectory.HELPER)!!.grantLevel)
        // Mira's agent can't do more than Mira (an Editor): Can edit.
        assertEquals(WireLevels.EDIT, agentRow(state, StubAgentDirectory.HELPER)!!.level)
    }

    @Test
    fun removingAnAgentHasUndoAndOnlyItsOwnerAddsItAgain() {
        val state = stubDialogState()
        val helper = agentRow(state, StubAgentDirectory.HELPER)!!
        state.agents.setLevel(helper, null)
        assertNull(agentRow(state, StubAgentDirectory.HELPER))
        assertEquals("Removed Research helper" to "Undo", (state.host as RecordingShareHost).snackbars.last())
        val again = runBlocking { state.backend.setAgentLevel(StubShareBackend.BUDGET, StubAgentDirectory.HELPER, WireLevels.VIEW) }
        assertEquals(ShareCall.Refused("readOnly", "notYourAgent"), again)
    }

    @Test
    fun newAgentShowsItsKeyOnceAndForgetsItOnLeaving() {
        val state = stubDialogState()
        state.agents.openNewAgent()
        val editor = assertNotNull(state.agents.newAgent)
        state.agents.createNewAgent()
        assertEquals("Give it a name", editor.error)
        editor.name = "Research assistant"
        state.agents.createNewAgent()
        val created = assertNotNull(editor.created)
        assertTrue(created.firstKey.secret.startsWith("hiki_agent_"))
        assertFalse(created.toString().contains(created.firstKey.secret), "the secret never prints")
        assertEquals(WireLevels.VIEW, editor.level, "Can view by default")
        state.agents.copyKey()
        state.agents.copyConfig()
        val host = state.host as RecordingShareHost
        assertEquals(created.firstKey.secret, host.copied[0])
        assertTrue(host.copied[1].contains("\"Authorization\": \"Bearer ${created.firstKey.secret}\"") && host.copied[1].contains("https://ontic.example/mcp"))

        // Leaving (back) drops the editor and the secret with it; New agent opens empty again.
        state.agents.closeNewAgent()
        assertNull(state.agents.newAgent)
        assertNull(editor.created)
        state.agents.openNewAgent()
        assertNull(state.agents.newAgent!!.created)
        assertEquals("", state.agents.newAgent!!.name)
        // The agent stays (with no access here), offered under Agent.
        assertTrue(state.agents.page!!.mine.any { it.name == "Research assistant" && !it.here })
        state.agents.closeNewAgent()
        // Nothing on the page shows the secret any more.
        assertFalse(state.agents.page.toString().contains(created.firstKey.secret))
    }

    @Test
    fun newAgentSharesAtItsLevelOrNotNow() {
        val state = stubDialogState()
        state.agents.openNewAgent()
        state.agents.newAgent!!.name = "Writer"
        state.agents.createNewAgent()
        state.agents.chooseNewAgentLevel(WireLevels.FULL)
        assertEquals(WireLevels.VIEW, state.agents.newAgent!!.level, "Full isn't a choice: it falls back to Can view")
        state.agents.chooseNewAgentLevel(WireLevels.EDIT)
        state.agents.shareNewAgent()
        assertNull(state.agents.newAgent)
        val writer = state.agents.page!!.agents.single { it.name == "Writer" }
        assertEquals(WireLevels.EDIT, writer.level)
        assertEquals("Shared Budget with Writer. It can edit it through MCP now" to null, (state.host as RecordingShareHost).snackbars.last())

        state.agents.openNewAgent()
        state.agents.newAgent!!.name = "Later"
        state.agents.createNewAgent()
        state.agents.notNow()
        assertNull(state.agents.newAgent)
        assertTrue(state.agents.page!!.agents.none { it.name == "Later" })
        assertEquals("Later created, with no access yet. Find it under Agent, or in Account → Agents" to null, (state.host as RecordingShareHost).snackbars.last())
    }

    @Test
    fun withoutMayAddAgentsTheButtonSaysWhy() {
        val backend = StubShareBackend().also { it.callerId = "u-tomas" }
        val state = stubDialogState(backend)
        assertEquals(AgentBlocks.NO_PERMISSION, state.agents.page!!.addBlocked)
        assertEquals("Admins decide who can add agents in Ontic Labs", state.agents.blockedReason())
        state.agents.openPickerMenu()
        assertNull(state.openMenu)
        state.agents.openNewAgent()
        assertNull(state.agents.newAgent)
        // Mira was given May add agents.
        val mira = stubDialogState(StubShareBackend().also { it.callerId = StubShareBackend.MIRA })
        assertNull(mira.agents.blockedReason())
        assertEquals(listOf("Research helper"), mira.agents.page!!.mine.map { it.name })
    }

    @Test
    fun anAgentsWhyNamesItsGrantAndItsOwnersCap() {
        val state = stubDialogState()
        state.agents.openWhy(agentRow(state, StubAgentDirectory.HELPER)!!)
        val why = assertIs<AgentWhyDialog>(state.smallDialog)
        assertEquals("Why Research helper can view", why.title)
        val reasons = why.reasons!!
        assertEquals("Can view set here", reasons[0].headline)
        assertTrue(reasons[0].decides)
        assertTrue(reasons[1].headline.startsWith("Capped at Mira: "), reasons[1].headline)
        assertFalse(reasons[1].decides)
        assertEquals("Agents: Can edit via Projects", reasons[2].headline)
        assertEquals("Never more than Mira can do here.", why.note)
    }

    @Test
    fun aPersonalPageHasNoAgentsRowButAddAgentWorks() {
        val state = stubDialogState(StubShareBackend(workspaceName = "Jan’s notes", organizationName = null), SharedPageInfo(StubShareBackend.BUDGET, "Budget", "Jan’s notes › Projects"))
        val page = assertNotNull(state.agents.page)
        assertNull(page.agentsRow, "only the owner adds agents there, so the row would cap nothing")
        assertNull(page.addBlocked)
        state.agents.pick(page.mine.first())
        state.sharePicked()
        assertEquals(listOf("Claude"), state.agents.page!!.agents.map { it.name })
    }

    @Test
    fun aServerWithoutAgentsShowsNone() {
        val backend = object : ShareBackend by StubShareBackend() {
            override suspend fun pageAgents(pageId: String): ShareCall<PageAgents> = ShareCall.Refused("notPossible", io.hiki.app.groups.NOT_AVAILABLE_YET)
        }
        val state = ShareDialogState(backend, budgetPage, RecordingShareHost(), kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined), stubTitles::get).also { it.load() }
        assertFalse(state.agents.available)
        assertNull(state.agents.page)
    }
}
