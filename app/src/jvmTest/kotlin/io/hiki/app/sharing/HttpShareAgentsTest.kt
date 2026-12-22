package io.hiki.app.sharing

import com.sun.net.httpserver.HttpServer
import io.hiki.core.accounts.AccessChangeResponse
import io.hiki.core.accounts.AccessCommandBody
import io.hiki.core.accounts.AccessCommandKinds
import io.hiki.core.accounts.AccessCommandsRequest
import io.hiki.core.accounts.AddAgentRefusals
import io.hiki.core.accounts.AgentSummary
import io.hiki.core.accounts.AgentsResponse
import io.hiki.core.accounts.EntrySourceRef
import io.hiki.core.accounts.MyAgentChoice
import io.hiki.core.accounts.ShareAgentRow
import io.hiki.core.accounts.ShareAgentsRow
import io.hiki.core.accounts.ShareDialogResponse
import io.hiki.core.accounts.ShareMembersRow
import io.hiki.core.accounts.ShareYouRow
import io.hiki.core.accounts.SubjectKinds
import io.hiki.core.accounts.SubjectRef
import io.hiki.core.operations.HikiJson
import io.hiki.storage.SyncCredentials
import io.hiki.storage.accounts.AccountHttpApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.KSerializer
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The agents parts of [HttpShareBackend] (M9.4, ui-agents.md §3): the share dialog's answer mapped onto the dialog's
 * agent models, entries through the access commands with the `agent` / `agents` subjects, the why from the row itself,
 * and the Agent button following `addAgentRefusal` rather than the caller's Full access.
 */
class HttpShareAgentsTest {
    private class Recorded(val method: String, val path: String, val body: String)

    private val requests = ArrayList<Recorded>()
    private val answers = HashMap<String, Pair<Int, String>>()

    private val server: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/") { exchange ->
            val target = exchange.requestURI.rawPath + (exchange.requestURI.rawQuery?.let { "?$it" } ?: "")
            val body = exchange.requestBody.readBytes().decodeToString()
            synchronized(requests) { requests += Recorded(exchange.requestMethod, target, body) }
            val (status, text) = answers["${exchange.requestMethod} $target"] ?: (404 to """{"error":"notFound"}""")
            val bytes = text.encodeToByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        start()
    }

    private val backend = HttpShareBackend(WORKSPACE, AccountHttpApi("http://127.0.0.1:${server.address.port}", SyncCredentials.Bearer("token")))

    @AfterTest
    fun stop() = server.stop(0)

    private fun <Value> answer(method: String, path: String, serializer: KSerializer<Value>, value: Value) {
        answers["$method $path"] = 200 to HikiJson.client.encodeToString(serializer, value)
    }

    private val base = "/api/v1/w/$WORKSPACE"

    /** The Budget page as Jan (an editor without Full) sees it: Mira's agent via Projects, his own Claude here. */
    private fun budget(canShare: Boolean = true, refusal: String? = null, agentsRow: ShareAgentsRow? = ShareAgentsRow("view", EntrySourceRef(true, "p-projects"))) = ShareDialogResponse(
        workspaceId = WORKSPACE,
        pageId = "p-budget",
        canShare = canShare,
        you = ShareYouRow("u-jan", "Jan", "jan", "edit", "role"),
        adminsLabel = "Admins via Ontic",
        members = ShareMembersRow("Ontic Labs", 12),
        people = emptyList(),
        agents = listOf(
            ShareAgentRow(
                "a-claude", "Claude", "u-jan", "Jan", yours = true, level = "edit", source = EntrySourceRef(false),
                effectiveLevel = "view", ownerLevel = "edit", cappedByAgentsRow = true,
            ),
            ShareAgentRow(
                "a-helper", "Research helper", "u-mira", "Mira Kovač", level = "edit", source = EntrySourceRef(true, null),
                effectiveLevel = "view", ownerLevel = "view", cappedByOwner = true, editable = "agentGrantNeedsOwner",
            ),
            ShareAgentRow("a-off", "Old bot", "u-jan", "Jan", yours = true, level = "none", source = EntrySourceRef(false), effectiveLevel = "none", ownerLevel = "edit"),
        ),
        agentsRow = agentsRow,
        myAgents = listOf(MyAgentChoice("a-claude", "Claude", here = true), MyAgentChoice("a-sorter", "Sorting bot")),
        addAgentRefusal = refusal,
    )

    @Test
    fun theShareDialogsAnswerMapsOntoTheAgentModels() = runBlocking {
        answer("GET", "$base/pages/p-budget/share", ShareDialogResponse.serializer(), budget())
        answer("GET", "/api/v1/account/agents", AgentsResponse.serializer(), AgentsResponse(listOf(AgentSummary("a-sorter", "Sorting bot", 1L, keyCount = 1, lastUsedAt = 5L)), "https://h/mcp"))
        val page = assertIs<ShareCall.Ok<PageAgents>>(backend.pageAgents("p-budget")).value

        assertEquals(listOf("a-claude", "a-helper"), page.agents.map { it.agentId }, "an own No access entry hides its row")
        val claude = page.agents[0]
        assertEquals(PageAgentRow("a-claude", "Claude", "u-jan", "Jan", yours = true, level = "view", grantLevel = "edit", viaPageId = null, agentsOff = false, editable = true), claude)
        val helper = page.agents[1]
        assertEquals(HIDDEN_PARENT_PAGE, helper.viaPageId, "inherited from a page the caller can't see")
        assertFalse(helper.editable, "only its owner raises it")
        assertEquals("Mira’s agent · via a parent page", agentRowSupport(helper) { null })

        val row = assertNotNull(page.agentsRow)
        assertEquals(AgentsRowState("view", viaPageId = "p-projects", setHere = false), row)
        assertEquals("Any agent people bring · via Projects", agentsRowSupport(row) { if (it == "p-projects") "Projects" else null })

        assertEquals(listOf(MyAgent("a-claude", "Claude", null, null, here = true), MyAgent("a-sorter", "Sorting bot", 1, 5L, here = false)), page.mine)
        assertNull(myAgentSupport(page.mine[0], 10L), "keys unknown: no support line rather than 0 keys")
        assertNull(page.addBlocked)
    }

    @Test
    fun noCapAnywhereReadsCanEditAndAPersonalPageHasNoAgentsRow() {
        val none = pageAgentsOf(budget(agentsRow = ShareAgentsRow()), null)
        assertEquals(AgentsRowState("edit", setHere = false), none.agentsRow, "Undo of a first cap removes it again")
        val here = pageAgentsOf(budget(agentsRow = ShareAgentsRow("none", EntrySourceRef(false), changedHere = true, inheritedLevel = "view")), null)
        assertEquals(AgentsRowState("none", changedHere = true, setHere = true), here.agentsRow)
        assertTrue(here.agents.all { it.agentsOff })
        assertNull(pageAgentsOf(budget(agentsRow = null), null).agentsRow)
    }

    @Test
    fun addAgentRefusalsBecomeTheButtonsReasons() {
        assertEquals(AgentBlocks.NO_PERMISSION, pageAgentsOf(budget(refusal = AddAgentRefusals.NO_PERMISSION), null).addBlocked)
        assertEquals(AgentBlocks.AGENTS_OFF, pageAgentsOf(budget(refusal = AddAgentRefusals.AGENTS_OFF_HERE), null).addBlocked)
    }

    @Test
    fun entriesGoThroughTheAccessCommandsWithTheAgentSubjects() = runBlocking {
        answer("POST", "$base/access/commands", AccessChangeResponse.serializer(), AccessChangeResponse())
        assertEquals(ShareCall.Ok(Unit), backend.setAgentLevel("p-budget", "a-claude", "view"))
        assertEquals(
            AccessCommandsRequest(listOf(AccessCommandBody(AccessCommandKinds.SET_ENTRY, SubjectRef(SubjectKinds.AGENT, "a-claude"), pageId = "p-budget", level = "view"))),
            HikiJson.client.decodeFromString(AccessCommandsRequest.serializer(), requests.last().body),
        )
        backend.setAgentLevel("p-budget", "a-claude", null)
        assertNull(HikiJson.client.decodeFromString(AccessCommandsRequest.serializer(), requests.last().body).commands.single().level, "Remove: the entry goes")
        backend.setAgentsRow("p-budget", "none")
        assertEquals(
            AccessCommandBody(AccessCommandKinds.SET_ENTRY, SubjectRef(SubjectKinds.AGENTS), pageId = "p-budget", level = "none"),
            HikiJson.client.decodeFromString(AccessCommandsRequest.serializer(), requests.last().body).commands.single(),
        )

        answers["POST $base/access/commands"] = 400 to """{"error":"invalid","reason":"agentAboveOwner"}"""
        assertEquals("An agent never gets more than its owner can do here", backend.setAgentLevel("p-budget", "a-sorter", "edit").failureText())
    }

    @Test
    fun theWhyComesFromTheRowItself() = runBlocking {
        answer("GET", "$base/pages/p-budget/share", ShareDialogResponse.serializer(), budget())
        val why = assertIs<ShareCall.Ok<AgentExplanation>>(backend.explainAgent("p-budget", "a-helper")).value
        assertEquals("view", why.level)
        assertEquals("edit", why.grantLevel)
        assertEquals("Mira Kovač", why.ownerName)
        assertFalse(why.ownerIsYou)
        val reasons = agentReasons(why, { null }, "Ontic Labs")
        assertEquals(listOf("Can edit via a parent page", "Capped at Mira: Can view", "Agents: Can view via a parent page"), reasons.map { it.headline })
        assertEquals(ShareCall.NotFound, backend.explainAgent("p-budget", "a-nobody"))
    }

    @Test
    fun withoutFullAccessTheServersRefusalDecidesWhetherTheirAgentsCanBeAdded() {
        val stub = StubShareBackend()
        val response = budget(canShare = false)
        val readOnlyBackend = object : ShareBackend by stub {
            override suspend fun shareDialog(pageId: String): ShareCall<ShareDialogResponse> = ShareCall.Ok(response)
            override suspend fun pageAgents(pageId: String): ShareCall<PageAgents> = ShareCall.Ok(pageAgentsOf(response, null))
        }
        val state = ShareDialogState(readOnlyBackend, budgetPage, RecordingShareHost(), CoroutineScope(SupervisorJob() + Dispatchers.Unconfined), stubTitles::get, now = { StubShareBackend.NOW }).also { it.load() }
        assertTrue(state.readOnly)
        assertTrue(state.agentsOnly, "the server's addAgentRefusal decides, not Full")
        assertTrue(state.pickerShown)
        assertNull(state.agents.blockedReason())

        val blocked = budget(canShare = false, refusal = AddAgentRefusals.NO_PERMISSION)
        val viewer = object : ShareBackend by stub {
            override suspend fun shareDialog(pageId: String): ShareCall<ShareDialogResponse> = ShareCall.Ok(blocked)
            override suspend fun pageAgents(pageId: String): ShareCall<PageAgents> = ShareCall.Ok(pageAgentsOf(blocked, null))
        }
        val viewerState = ShareDialogState(viewer, budgetPage, RecordingShareHost(), CoroutineScope(SupervisorJob() + Dispatchers.Unconfined), stubTitles::get, now = { StubShareBackend.NOW }).also { it.load() }
        assertFalse(viewerState.pickerShown)
        assertEquals("Admins decide who can add agents in Ontic Labs", viewerState.agents.blockedReason())
    }

    private companion object {
        const val WORKSPACE = "w-1"
    }
}
