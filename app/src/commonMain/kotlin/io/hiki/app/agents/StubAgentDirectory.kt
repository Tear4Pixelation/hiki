package io.hiki.app.agents

import io.hiki.app.groups.AgentHere
import io.hiki.app.sharing.ShareCall
import io.hiki.app.sharing.StubShareBackend
import kotlin.random.Random

/*
 * TEMPORARY (M9.6, until the agents routes exist, M9.4): the agents of the in-memory stub world, for tests, previews
 * and the app's share debug entry (`HIKI_DEBUG_SHARE_STUB`, `?debugShare`). It holds the agents, their keys (never a
 * secret: a new one is answered once and forgotten) and their grants; `StubShareBackend` writes a page's grants here
 * and computes the levels. The agents, keys and dates are the approved mockup's (Protiki/agents/agents.html `AGENTS`).
 * Remove it with StubShareBackend once the server serves the same calls.
 */

/** TEMPORARY: one agent of the stub world. */
class StubAgent(
    val agentId: String,
    var name: String,
    val ownerUserId: String,
    val ownerName: String,
    val createdAt: Long,
    var lastUsedAt: Long?,
    val keys: MutableList<AgentKey> = mutableListOf(),
    /** M9.8: its live connections (apps allowed on the consent page), newest first. */
    val connections: MutableList<AgentConnection> = mutableListOf(),
    /** "May read my inbox" (notifications-api.md §10). */
    var mayReadInbox: Boolean = false,
)

/**
 * TEMPORARY: one grant of an agent: on [pageId] of [workspaceId] (null: the whole workspace) at [level] (`edit`,
 * `view`, `none`), with the page's [title], [path] and [subpageCount] for "Where it has access".
 */
data class StubAgentGrant(
    val agentId: String,
    val workspaceId: String,
    val workspaceName: String,
    val pageId: String?,
    val title: String,
    val iconKey: String?,
    val path: String,
    val subpageCount: Int,
    val level: String,
    val setByName: String?,
    val setAt: Long,
)

/**
 * TEMPORARY: the agents API held in memory, as [callerId] (the share stub's `u-jan` by default). [offline] makes every
 * call answer [ShareCall.Offline]. [seedConnections] adds the OAuth mockup's connections (M9.8, Protiki/oauth-consent
 * screen 6): Claude Code connected from a computer, and two agents created by consent with no keys (Claude on the web
 * via claude.ai, ChatGPT read only). Example: `val agents = StubAgentDirectory(); agents.createAgent("Research assistant")`.
 */
class StubAgentDirectory(
    var callerId: String = StubShareBackend.JAN,
    private val now: () -> Long = { StubShareBackend.NOW },
    val mcpUrl: String = "https://ontic.example/mcp",
    seed: Boolean = true,
    seedConnections: Boolean = false,
) : AgentsBackend {
    val agentsById: LinkedHashMap<String, StubAgent> = LinkedHashMap()
    val grants: MutableList<StubAgentGrant> = mutableListOf()
    var offline: Boolean = false
    private var serial = 0

    init {
        if (seed) seedMockup()
        if (seed && seedConnections) seedConnectionsMockup()
    }

    /** The OAuth mockup's connections (screen 6), on top of [seedMockup]. */
    private fun seedConnectionsMockup() {
        val hour = 3_600_000L
        val day = 24 * hour
        agentsById[CLAUDE]!!.connections += AgentConnection("c3", "Claude Code", "claude.ai", "127.0.0.1", canEdit = true, NOVEMBER_3 + 12 * day, now() - hour / 6)
        agentsById[CLAUDE]!!.lastUsedAt = now() - hour / 6
        agentsById[CLAUDE_WEB] = StubAgent(
            CLAUDE_WEB, "Claude web", StubShareBackend.JAN, "Jan", NOVEMBER_3 + 15 * day, now() - 2 * hour,
            connections = mutableListOf(AgentConnection("c1", "Claude", "claude.ai", "claude.ai", canEdit = true, NOVEMBER_3 + 15 * day, now() - 2 * hour)),
        )
        agentsById[CHATGPT] = StubAgent(
            CHATGPT, "ChatGPT", StubShareBackend.JAN, "Jan", NOVEMBER_3 + 16 * day, now() - day,
            connections = mutableListOf(AgentConnection("c2", "ChatGPT", "chatgpt.com", "chatgpt.com", canEdit = false, NOVEMBER_3 + 16 * day, now() - day)),
        )
        grants += StubAgentGrant(CLAUDE_WEB, "ontic-labs", "Ontic Labs", "p-roadmap", "Roadmap", "map", "Ontic Labs › Projects", 2, "edit", "Jan", NOVEMBER_3 + 15 * day)
        grants += StubAgentGrant(CHATGPT, "ontic-labs", "Ontic Labs", null, "Ontic Labs", null, "Whole workspace", 0, "view", "Jan", NOVEMBER_3 + 16 * day)
    }

    /** The mockup's agents: Jan's Claude (2 keys) and Sorting bot, Mira's Research helper; grants outside the share stub's workspace. */
    private fun seedMockup() {
        val hour = 3_600_000L
        val day = 24 * hour
        agentsById[CLAUDE] = StubAgent(
            CLAUDE, "Claude", StubShareBackend.JAN, "Jan", NOVEMBER_3, now() - 2 * hour,
            mutableListOf(
                AgentKey("k1", "Claude Code", NOVEMBER_3, now() - 2 * hour, null),
                AgentKey("k2", "Desktop script", NOVEMBER_3 + 7 * day, null, DECEMBER_1),
            ),
        )
        agentsById[SORTER] = StubAgent(SORTER, "Sorting bot", StubShareBackend.JAN, "Jan", NOVEMBER_3 + 9 * day, now() - day, mutableListOf(AgentKey("k3", "Nightly job", NOVEMBER_3 + 9 * day, now() - day, FEBRUARY_10)))
        agentsById[HELPER] = StubAgent(HELPER, "Research helper", StubShareBackend.MIRA, "Mira Kovač", NOVEMBER_3 + 5 * day, now() - 3 * hour, mutableListOf(AgentKey("k4", "Laptop", NOVEMBER_3 + 5 * day, now() - 3 * hour, null)))
        grants += StubAgentGrant(CLAUDE, PERSONAL_WORKSPACE, "Jan’s notes", "p-journal", "Journal", "calendar_month", "Jan’s notes", 0, "edit", "Jan", NOVEMBER_3)
        grants += StubAgentGrant(CLAUDE, PERSONAL_WORKSPACE, "Jan’s notes", "p-recipes", "Recipes", "skillet", "Jan’s notes", 0, "edit", "Jan", NOVEMBER_3)
        grants += StubAgentGrant(SORTER, PERSONAL_WORKSPACE, "Jan’s notes", null, "Jan’s notes", null, "Whole workspace · can create top-level pages and types", 0, "edit", "Jan", NOVEMBER_3 + 9 * day)
    }

    private fun <Value> call(block: () -> ShareCall<Value>): ShareCall<Value> = if (offline) ShareCall.Offline else block()

    private fun mine(agentId: String): StubAgent? = agentsById[agentId]?.takeIf { it.ownerUserId == callerId }

    private fun liveKeys(agent: StubAgent): List<AgentKey> = agent.keys.filter { key -> key.expiresAt == null || key.expiresAt > now() }

    /** The agent's grants that give access (No access entries only take it away). */
    private fun reachOf(agentId: String): List<StubAgentGrant> = grants.filter { it.agentId == agentId && it.level != "none" }

    fun summaryOf(agent: StubAgent): AgentSummary {
        val reach = reachOf(agent.agentId)
        val pages = reach.filter { it.pageId != null }
        return AgentSummary(
            agentId = agent.agentId,
            name = agent.name,
            createdAt = agent.createdAt,
            keyCount = liveKeys(agent).size,
            lastUsedAt = agent.lastUsedAt,
            pageCount = pages.map { it.workspaceId to it.pageId }.distinct().size,
            workspaceCount = pages.map { it.workspaceId }.distinct().size,
            wholeWorkspaces = reach.filter { it.pageId == null }.map { it.workspaceName }.distinct(),
            connectionCount = agent.connections.size,
            mayReadInbox = agent.mayReadInbox,
        )
    }

    /** The caller's own agents, oldest first. */
    fun myAgents(): List<StubAgent> = agentsById.values.filter { it.ownerUserId == callerId }

    /** A deterministic `hiki_agent_…` secret (the first is the mockup's). Never stored. */
    private fun newSecret(): String {
        serial++
        if (serial == 1) return "hiki_agent_4fKq9TzL2mWx8RvB1nYc7Hd3"
        val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789"
        val random = Random(serial)
        return "hiki_agent_" + (1..24).map { alphabet[random.nextInt(alphabet.length)] }.joinToString("")
    }

    private fun validName(name: String): ShareCall.Refused? = when {
        name.isBlank() -> ShareCall.Refused("invalidName", "nameRequired")
        name.trim().length > 60 -> ShareCall.Refused("invalidName", "nameTooLong")
        else -> null
    }

    override suspend fun agents(): ShareCall<AgentList> = call { ShareCall.Ok(AgentList(myAgents().map(::summaryOf), mcpUrl)) }

    override suspend fun agent(agentId: String): ShareCall<AgentDetail> = call {
        val agent = mine(agentId) ?: return@call ShareCall.NotFound
        val access = reachOf(agentId).map { AgentAccess(it.workspaceId, it.workspaceName, it.pageId, it.title, it.iconKey, it.path, it.subpageCount, it.level) }
        ShareCall.Ok(AgentDetail(summaryOf(agent), liveKeys(agent), access, agent.connections.toList()))
    }

    override suspend fun createAgent(name: String): ShareCall<CreatedAgent> = call {
        validName(name)?.let { return@call it }
        val created = now()
        val agentId = "a-${agentsById.size + 1}-${serial + 1}"
        val key = AgentKey("k-$agentId-1", "First key", created, null, null)
        val agent = StubAgent(agentId, name.trim(), callerId, if (callerId == StubShareBackend.JAN) "Jan" else callerId, created, null, mutableListOf(key))
        agentsById[agentId] = agent
        ShareCall.Ok(CreatedAgent(summaryOf(agent), KeySecret(key, newSecret(), mcpUrl)))
    }

    override suspend fun renameAgent(agentId: String, name: String): ShareCall<AgentSummary> = call {
        val agent = mine(agentId) ?: return@call ShareCall.NotFound
        validName(name)?.let { return@call it }
        agent.name = name.trim()
        ShareCall.Ok(summaryOf(agent))
    }

    override suspend fun setMayReadInbox(agentId: String, allowed: Boolean): ShareCall<AgentSummary> = call {
        val agent = mine(agentId) ?: return@call ShareCall.NotFound
        agent.mayReadInbox = allowed
        ShareCall.Ok(summaryOf(agent))
    }

    override suspend fun deleteAgent(agentId: String): ShareCall<Unit> = call {
        mine(agentId) ?: return@call ShareCall.NotFound
        agentsById.remove(agentId)
        grants.removeAll { it.agentId == agentId }
        ShareCall.Ok(Unit)
    }

    override suspend fun createKey(agentId: String, name: String, expiry: KeyExpiry): ShareCall<KeySecret> = call {
        val agent = mine(agentId) ?: return@call ShareCall.NotFound
        if (liveKeys(agent).size >= 10) return@call ShareCall.Refused("notPossible", "tooManyKeys")
        val created = now()
        val key = AgentKey("k-$agentId-${agent.keys.size + 1}-${serial + 1}", name.trim().ifEmpty { "Key ${agent.keys.size + 1}" }, created, null, expiry.days?.let { created + it * 86_400_000L })
        agent.keys += key
        ShareCall.Ok(KeySecret(key, newSecret(), mcpUrl))
    }

    override suspend fun revokeKey(agentId: String, keyId: String): ShareCall<Unit> = call {
        val agent = mine(agentId) ?: return@call ShareCall.NotFound
        if (!agent.keys.removeAll { it.keyId == keyId }) return@call ShareCall.NotFound
        ShareCall.Ok(Unit)
    }

    override suspend fun connections(agentId: String): ShareCall<List<AgentConnection>> = call {
        val agent = mine(agentId) ?: return@call ShareCall.NotFound
        ShareCall.Ok(agent.connections.toList())
    }

    override suspend fun disconnect(agentId: String, connectionId: String): ShareCall<Unit> = call {
        val agent = mine(agentId) ?: return@call ShareCall.NotFound
        if (!agent.connections.removeAll { it.connectionId == connectionId }) return@call ShareCall.NotFound
        ShareCall.Ok(Unit)
    }

    override suspend fun agentsInWorkspace(workspaceId: String): ShareCall<List<AgentHere>> = call {
        val here = grants.filter { it.workspaceId == workspaceId && it.level != "none" }.groupBy { it.agentId }
        ShareCall.Ok(
            here.mapNotNull { (agentId, agentGrants) ->
                val agent = agentsById[agentId] ?: return@mapNotNull null
                val pages = agentGrants.filter { it.pageId != null }
                AgentHere(
                    agentId = agentId,
                    name = agent.name,
                    ownerName = agent.ownerName,
                    yours = agent.ownerUserId == callerId,
                    level = if (agentGrants.any { it.level == "edit" }) "edit" else "view",
                    pageCount = pages.size,
                    wholeWorkspace = agentGrants.any { it.pageId == null },
                    onlyPageTitle = pages.singleOrNull()?.title,
                    ownerUserId = agent.ownerUserId,
                )
            },
        )
    }

    // ---- The share stub's side ----

    /** The grant of [agentId] on [pageId] of [workspaceId] (null: none). */
    fun grantOn(workspaceId: String, pageId: String?, agentId: String): StubAgentGrant? =
        grants.firstOrNull { it.workspaceId == workspaceId && it.pageId == pageId && it.agentId == agentId }

    /** Sets (or with [grant] null for that page, removes) one grant. */
    fun putGrant(workspaceId: String, pageId: String, agentId: String, grant: StubAgentGrant?) {
        grants.removeAll { it.workspaceId == workspaceId && it.pageId == pageId && it.agentId == agentId }
        if (grant != null) grants += grant
    }

    /** The agent used now (keys' last use is the server's to record). */
    fun touch(agentId: String) {
        agentsById[agentId]?.lastUsedAt = now()
    }

    companion object {
        const val CLAUDE: String = "a-claude"
        const val SORTER: String = "a-sorter"
        const val HELPER: String = "a-helper"

        /** With seedConnections: agents created by consent, with a connection and no keys. */
        const val CLAUDE_WEB: String = "a-claude-web"
        const val CHATGPT: String = "a-chatgpt"
        const val PERSONAL_WORKSPACE: String = "jans-notes"
        private const val NOVEMBER_3: Long = 1_793_700_000_000L
        private const val DECEMBER_1: Long = 1_796_119_200_000L
        private const val FEBRUARY_10: Long = 1_802_253_600_000L
    }
}
