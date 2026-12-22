package io.hiki.app.agents

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.hiki.app.sharing.ShareCall
import io.hiki.app.sharing.failureText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/*
 * Account settings → Agents (hiki/docs/ui-agents.md §4, M9.6; reference Protiki/agents/agents.html screen 5): the list
 * with New agent and the Connect row, an agent's page (Rename, Connections with Disconnect (M9.8, ui-oauth.md §6;
 * Protiki/oauth-consent screen 6), Keys with Revoke and New key, Where it has access, Delete agent), and their dialogs. A key's secret lives only in the open dialog's created state; closing it drops it.
 * No Compose UI here, so jvmTest drives it directly.
 */

/** How the Agents pages reach the app: snackbars, navigation inside Settings, the clipboard. */
interface AgentsSettingsHost {
    /** Shows a snackbar; true when its action was used. */
    suspend fun showSnackbar(message: String, actionLabel: String? = null): Boolean

    /** Opens an agent's page (one level under Agents). */
    fun openAgent(agentId: String)

    /** Back to the list (after Delete). */
    fun backToList()

    fun copyText(text: String)
}

/** The dialog open over the Agents pages, if any. */
sealed interface AgentsDialog {
    /** New agent: the name, then (with [created]) "<name> is ready" with the first key once. */
    data class NewAgent(val created: CreatedAgent? = null) : AgentsDialog

    /** New key for [agentId]: the name and expiry, then (with [created]) "Key created" with the key once. */
    data class NewKey(val agentId: String, val agentName: String, val created: KeySecret? = null, val expiry: KeyExpiry = KeyExpiry.Never) : AgentsDialog

    /** Rename [agentId]. */
    data class Rename(val agentId: String, val name: String) : AgentsDialog

    /** Delete [detail]'s agent: every key stops working and every grant goes. */
    data class Delete(val detail: AgentDetail) : AgentsDialog

    /** Disconnect [connection] of [agentId] ([agentName]): the app is signed out; the agent and its access stay. */
    data class Disconnect(val agentId: String, val agentName: String, val connection: AgentConnection) : AgentsDialog
}

/**
 * The Agents pages' state over [backend] (the account's). [myName] names the caller ("Shown as “Claude · Jan’s
 * agent”"), [serverName] the server ("Ontic’s MCP server"). Create it while Settings is open and call [load].
 */
class AgentsSettingsState(
    val backend: AgentsBackend,
    val myName: String,
    val serverName: String,
    private val host: AgentsSettingsHost,
    private val scope: CoroutineScope,
    /** The clock for "last used 2 hours ago". */
    val now: () -> Long = { kotlin.time.Clock.System.now().toEpochMilliseconds() },
) {
    /** The caller's agents and the MCP address; null while loading. */
    var list: AgentList? by mutableStateOf(null)
        private set

    /** The server has no agents API yet (M9.4): Settings shows no Agents item. */
    var unavailable: Boolean by mutableStateOf(false)
        private set

    var loadError: String? by mutableStateOf(null)
        private set

    /** Agents' pages by id (loaded when opened); a page that couldn't load says why. */
    val details = mutableStateMapOf<String, AgentDetail>()
    val pageErrors = mutableStateMapOf<String, String>()

    /** Agents' connections by id, for the list's "Connected via claude.ai" (loaded for agents that have any). */
    val connections = mutableStateMapOf<String, List<AgentConnection>>()

    /** Agents disconnected here, by id → the last app's host: their page keeps Connections ("Connect again from claude.ai"). */
    val disconnectedFrom = mutableStateMapOf<String, String>()

    var dialog: AgentsDialog? by mutableStateOf(null)
        private set

    /** The open dialog's field and its error (name of a new agent or key, a rename). */
    var dialogName: String by mutableStateOf("")
    var dialogError: String? by mutableStateOf(null)
        private set

    /** True while a dialog's call runs (its button disables). */
    var busy: Boolean by mutableStateOf(false)
        private set

    private var loadStarted = false

    fun ensureLoaded() {
        if (!loadStarted) load()
    }

    /** Loads the list (again). */
    fun load() {
        loadStarted = true
        scope.launch { reloadList() }
    }

    private suspend fun reloadList() {
        val call = backend.agents()
        when {
            call is ShareCall.Ok -> {
                list = call.value
                loadError = null
                unavailable = false
                reloadConnections(call.value.agents)
            }
            call.agentsNotAvailable() -> unavailable = true
            list == null -> loadError = call.failureText()
        }
    }

    /** The connections of the listed agents that have any (their clients' domains name the row's "Connected via"). */
    private suspend fun reloadConnections(agents: List<AgentSummary>) {
        agents.forEach { agent ->
            if (agent.connectionCount == 0) {
                connections.remove(agent.agentId)
            } else {
                val call = backend.connections(agent.agentId)
                if (call is ShareCall.Ok) connections[agent.agentId] = call.value
            }
        }
    }

    /** The list row's support: "Connected via claude.ai · last used 2 hours ago · 3 pages in 1 workspace". */
    fun listSupport(agent: AgentSummary): String = agentListSupport(agent, now(), connections[agent.agentId])

    /** Loads an agent's page. */
    fun loadAgent(agentId: String) {
        scope.launch { reloadAgent(agentId) }
    }

    private suspend fun reloadAgent(agentId: String) {
        when (val call = backend.agent(agentId)) {
            is ShareCall.Ok -> {
                details[agentId] = call.value
                connections[agentId] = call.value.connections
                pageErrors.remove(agentId)
            }
            ShareCall.NotFound -> pageErrors[agentId] = "That agent is no longer here"
            else -> if (agentId !in details) pageErrors[agentId] = call.failureText() ?: ""
        }
    }

    fun openAgent(agentId: String) = host.openAgent(agentId)

    /** The summary of [agentId] from the list (for a phone page's title before its page loads). */
    fun summaryOf(agentId: String): AgentSummary? = details[agentId]?.agent ?: list?.agents?.firstOrNull { it.agentId == agentId }

    /** Copy of the Connect row's MCP address. */
    fun copyMcpAddress() {
        val url = list?.mcpUrl ?: return
        host.copyText(url)
        scope.launch { host.showSnackbar("Address copied") }
    }

    // ---- Dialogs ----

    /** Closes the open dialog; a created key's secret goes with it. */
    fun closeDialog() {
        val closing = dialog
        dialog = null
        dialogName = ""
        dialogError = null
        // New agent's Done: the new agent is in the list, with how to give it access.
        if (closing is AgentsDialog.NewAgent && closing.created != null) {
            val name = closing.created.agent.name
            scope.launch {
                reloadList()
                host.showSnackbar("$name created. Share pages with it from a page’s Share button")
            }
        }
    }

    fun startNewAgent() {
        dialogName = ""
        dialogError = null
        dialog = AgentsDialog.NewAgent()
    }

    /** Create of New agent: the agent and its first key, shown once. */
    fun createAgent() {
        if (busy || dialog !is AgentsDialog.NewAgent) return
        val name = dialogName.trim()
        if (name.isEmpty()) {
            dialogError = "Give it a name"
            return
        }
        busy = true
        scope.launch {
            val call = backend.createAgent(name)
            busy = false
            when (call) {
                is ShareCall.Ok -> if (dialog is AgentsDialog.NewAgent) dialog = AgentsDialog.NewAgent(call.value)
                is ShareCall.Refused -> dialogError = call.failureText()
                else -> host.showSnackbar(call.failureText() ?: "")
            }
        }
    }

    fun startNewKey(agent: AgentSummary) {
        dialogName = ""
        dialogError = null
        dialog = AgentsDialog.NewKey(agent.agentId, agent.name)
    }

    fun chooseKeyExpiry(expiry: KeyExpiry) {
        val open = dialog as? AgentsDialog.NewKey ?: return
        if (open.created == null) dialog = open.copy(expiry = expiry)
    }

    /** Create key: the key once, with the snippet. */
    fun createKey() {
        val open = dialog as? AgentsDialog.NewKey ?: return
        if (busy || open.created != null) return
        busy = true
        scope.launch {
            val call = backend.createKey(open.agentId, dialogName.trim(), open.expiry)
            busy = false
            when (call) {
                is ShareCall.Ok -> {
                    if (dialog == open) dialog = open.copy(created = call.value)
                    reloadAgent(open.agentId)
                    reloadList()
                }
                is ShareCall.Refused -> dialogError = call.failureText()
                else -> host.showSnackbar(call.failureText() ?: "")
            }
        }
    }

    /** Revoke: the key stops working at once ("Claude Code revoked. A client using it is cut off at once"). */
    fun revokeKey(agentId: String, key: AgentKey) {
        scope.launch {
            val call = backend.revokeKey(agentId, key.keyId)
            reloadAgent(agentId)
            reloadList()
            host.showSnackbar(if (call is ShareCall.Ok) "${key.name} revoked. A client using it is cut off at once" else call.failureText() ?: "")
        }
    }

    /**
     * "May read my inbox" (user request 2026-11-28, default off): the agent may read the owner's notifications about
     * pages it can reach. Optimistic: the switch flips at once and flips back if the server refuses.
     */
    fun setMayReadInbox(agent: AgentSummary, allowed: Boolean) {
        val agentId = agent.agentId
        details[agentId]?.let { detail -> details[agentId] = detail.copy(agent = detail.agent.copy(mayReadInbox = allowed)) }
        scope.launch {
            when (val call = backend.setMayReadInbox(agentId, allowed)) {
                is ShareCall.Ok -> details[agentId]?.let { detail -> details[agentId] = detail.copy(agent = call.value) }
                else -> {
                    details[agentId]?.let { detail -> details[agentId] = detail.copy(agent = detail.agent.copy(mayReadInbox = !allowed)) }
                    host.showSnackbar(call.failureText() ?: "Couldn’t change it. Try again.")
                }
            }
        }
    }

    fun startRename(agent: AgentSummary) {
        dialogName = agent.name
        dialogError = null
        dialog = AgentsDialog.Rename(agent.agentId, agent.name)
    }

    fun rename() {
        val open = dialog as? AgentsDialog.Rename ?: return
        if (busy) return
        val name = dialogName.trim()
        if (name.isEmpty()) {
            dialogError = "Give it a name"
            return
        }
        if (name == open.name) {
            closeDialog()
            return
        }
        busy = true
        scope.launch {
            val call = backend.renameAgent(open.agentId, name)
            busy = false
            when (call) {
                is ShareCall.Ok -> {
                    closeDialog()
                    reloadAgent(open.agentId)
                    reloadList()
                    host.showSnackbar("Renamed to $name")
                }
                is ShareCall.Refused -> dialogError = call.failureText()
                else -> host.showSnackbar(call.failureText() ?: "")
            }
        }
    }

    /** Delete agent…: asks first, listing what changes. */
    fun startDelete(agentId: String) {
        val detail = details[agentId] ?: return
        dialog = AgentsDialog.Delete(detail)
    }

    fun delete() {
        val open = dialog as? AgentsDialog.Delete ?: return
        if (busy) return
        busy = true
        scope.launch {
            val call = backend.deleteAgent(open.detail.agent.agentId)
            busy = false
            if (call is ShareCall.Ok || call == ShareCall.NotFound) {
                dialog = null
                details.remove(open.detail.agent.agentId)
                host.backToList()
                reloadList()
                host.showSnackbar("${open.detail.agent.name} deleted. Its keys no longer work")
            } else {
                host.showSnackbar(call.failureText() ?: "")
            }
        }
    }

    /** Disconnect: asks first (it signs the app out; the agent and its access stay). */
    fun startDisconnect(agent: AgentSummary, connection: AgentConnection) {
        dialog = AgentsDialog.Disconnect(agent.agentId, agent.name, connection)
    }

    fun disconnect() {
        val open = dialog as? AgentsDialog.Disconnect ?: return
        if (busy) return
        busy = true
        scope.launch {
            val call = backend.disconnect(open.agentId, open.connection.connectionId)
            busy = false
            if (call is ShareCall.Ok || call == ShareCall.NotFound) {
                if (dialog == open) dialog = null
                disconnectedFrom[open.agentId] = open.connection.clientHost
                reloadAgent(open.agentId)
                reloadList()
                host.showSnackbar("${open.connection.clientName} on ${open.connection.clientHost} disconnected")
            } else {
                host.showSnackbar(call.failureText() ?: "")
            }
        }
    }

    /** Copy of the created key's secret (the created state only). */
    fun copyKey() {
        val secret = createdKey()?.secret ?: return
        host.copyText(secret)
        scope.launch { host.showSnackbar("Key copied") }
    }

    /** Copy of the created key's MCP config snippet. */
    fun copyConfig() {
        val key = createdKey() ?: return
        host.copyText(mcpConfigSnippet(key.mcpUrl, key.secret))
        scope.launch { host.showSnackbar("Config copied") }
    }

    /** The key shown once by the open dialog, if it is in its created state. */
    fun createdKey(): KeySecret? = when (val open = dialog) {
        is AgentsDialog.NewAgent -> open.created?.firstKey
        is AgentsDialog.NewKey -> open.created
        else -> null
    }
}

/**
 * "2 keys · last used 2 hours ago · 6 pages in 2 workspaces", "1 key · last used yesterday · Jan’s notes, whole
 * workspace"; with connections (M9.8) "Connected via claude.ai · last used 2 hours ago · 3 pages in 1 workspace" (no
 * key count when it has none). [connections] are the agent's when loaded; until then the row counts them.
 */
fun agentListSupport(agent: AgentSummary, now: Long, connections: List<AgentConnection>? = null): String = listOfNotNull(
    connectedViaText(agent, connections),
    when {
        agent.keyCount == 0 && agent.connectionCount > 0 -> null
        agent.keyCount == 1 -> "1 key"
        else -> "${agent.keyCount} keys"
    },
    agent.lastUsedAt?.let { "last used ${io.hiki.app.sharing.agoText(it, now)}" } ?: "not used yet",
    agentReachSummary(agent),
).joinToString(" · ")

/**
 * "Connected via claude.ai, chatgpt.com": each connection's verified domain, or for a tool on a computer its name
 * ("Connected via Claude Code"); "1 connection" while they load; null without connections.
 */
fun connectedViaText(agent: AgentSummary, connections: List<AgentConnection>?): String? {
    if (connections.isNullOrEmpty()) {
        return when (agent.connectionCount) {
            0 -> null
            1 -> "1 connection"
            else -> "${agent.connectionCount} connections"
        }
    }
    return "Connected via ${connections.map { if (it.local) it.clientName else it.clientHost }.distinct().joinToString(", ")}"
}

/** A connection's support: "claude.ai · connected 18 November · last used 2 hours ago" ("· on a computer (localhost)" for a local tool). */
fun connectionSupport(connection: AgentConnection, now: Long): String = listOf(
    if (connection.local) "${connection.clientHost} · on a computer (localhost)" else connection.clientHost,
    "connected ${io.hiki.app.sharing.dayMonth(connection.createdAt)}",
    connection.lastUsedAt?.let { "last used ${io.hiki.app.sharing.agoText(it, now)}" } ?: "not used yet",
).joinToString(" · ")

/** A connection's tag: "Read and edit" (`hiki:write`) or "Read only". */
fun connectionAccessText(connection: AgentConnection): String = if (connection.canEdit) "Read and edit" else "Read only"

/** "6 pages in 2 workspaces", "1 page in 1 workspace", "Jan’s notes, whole workspace", "no pages yet". */
fun agentReachSummary(agent: AgentSummary): String {
    val pages = when {
        agent.pageCount == 0 -> null
        else -> "${if (agent.pageCount == 1) "1 page" else "${agent.pageCount} pages"} in ${if (agent.workspaceCount == 1) "1 workspace" else "${agent.workspaceCount} workspaces"}"
    }
    val whole = when {
        agent.wholeWorkspaces.isNotEmpty() -> "${agent.wholeWorkspaces.joinToString(", ")}, whole workspace"
        // The list's answer counts them without names.
        agent.wholeWorkspaceCount == 1 -> "1 whole workspace"
        agent.wholeWorkspaceCount > 1 -> "${agent.wholeWorkspaceCount} whole workspaces"
        else -> null
    }
    return listOfNotNull(whole, pages).joinToString(" · ").ifEmpty { "no pages yet" }
}

/**
 * The agent page's Name row: "Shown as “Claude · Jan’s agent” in Who has access" ([myName]: the caller's display
 * name). An account whose display name is "You" (or none) reads "Your agent" (an agent's row in your own lists,
 * ui-agents.md common rules), never "You’s agent".
 */
fun agentShownAsText(agentName: String, myName: String): String {
    val first = io.hiki.app.sharing.firstName(myName.trim())
    val owner = if (first.isEmpty() || first.equals("You", ignoreCase = true)) "Your agent" else "$first’s agent"
    return "Shown as “$agentName · $owner” in Who has access"
}

/** A key's support: "created 3 November · last used 2 hours ago · never expires". */
fun keySupport(key: AgentKey, now: Long): String = listOf(
    "created ${io.hiki.app.sharing.dayMonth(key.createdAt)}",
    key.lastUsedAt?.let { "last used ${io.hiki.app.sharing.agoText(it, now)}" } ?: "not used yet",
    key.expiresAt?.let { "expires ${io.hiki.app.sharing.dayMonth(it)}" } ?: "never expires",
).joinToString(" · ")

/** New key's expiry line: "Never expires", "Expires on 19 December". */
fun expiryLine(expiry: KeyExpiry, now: Long): String = expiry.days?.let { "Expires on ${io.hiki.app.sharing.dayMonth(now + it * 86_400_000L)}" } ?: "Never expires"
