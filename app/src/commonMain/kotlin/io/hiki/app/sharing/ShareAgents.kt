package io.hiki.app.sharing

import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.hiki.app.agents.CreatedAgent
import io.hiki.app.agents.agentsNotAvailable
import io.hiki.app.agents.mcpConfigSnippet
import io.hiki.core.access.AccessLevel
import io.hiki.core.accounts.SubjectRef
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/*
 * Agents in the page share dialog (hiki/docs/ui-agents.md §3, M9.6; reference Protiki/agents/agents.html screens 3 and
 * 4): Add agent's menu of the caller's own agents, New agent inside the People zone (its key once, the MCP config
 * snippet, Share or Not now), the agent rows, the page's Agents row, the disabled Agent button's reasons and the whys.
 * The models are app-side (`ShareBackend.pageAgents` and friends answer them; `HttpShareBackend` maps M9.4's wire
 * DTOs onto them, `pageAgentsOf`). No Compose UI here, so jvmTest drives it directly.
 */

/** The subject kind of an agent in the picker's chips (core's `SubjectKinds.AGENT`, M9.4). */
internal const val AGENT_SUBJECT_KIND: String = io.hiki.core.accounts.SubjectKinds.AGENT

/** The picker's kind for a picked agent (a chip with the agent avatar). */
internal const val PICKED_AGENT_KIND: String = "agent"

/** Why the caller can't add agents on a page ([PageAgents.addBlocked]). */
object AgentBlocks {
    /** "Admins decide who can add agents in Ontic Labs": the caller doesn't have May add agents here. */
    const val NO_PERMISSION: String = "noPermission"

    /** "Agents are off on this page": the page's Agents row is No access. */
    const val AGENTS_OFF: String = "agentsOff"
}

/**
 * An agent with access to the page (an agent row): [level] its level here (`edit`, `view`; `none` when the Agents row
 * is No access, [agentsOff]), [grantLevel] its own entry's, set on [viaPageId] (null: here; [HIDDEN_PARENT_PAGE] for a
 * parent the caller can't see). [yours]: the caller owns it. [editable]: the caller may change its level here (its
 * owner, or anyone with Full lowering or removing it; the server's `editable`).
 */
data class PageAgentRow(
    val agentId: String,
    val name: String,
    val ownerUserId: String,
    val ownerName: String,
    val yours: Boolean,
    val level: String,
    val grantLevel: String,
    val viaPageId: String? = null,
    val agentsOff: Boolean = false,
    val editable: Boolean = true,
)

/** A [PageAgentRow.viaPageId] / [AgentsRowState.viaPageId] for a parent the caller can't see ("via a parent page"). */
const val HIDDEN_PARENT_PAGE: String = ""

/**
 * The page's Agents row (a cap on every agent, like the members row): [level] `edit`, `view` or `none`, set on
 * [viaPageId] (null: here), [changedHere] when this page overrides an inherited one; who set it and when, for the why.
 * [setHere]: an entry on this page itself (false also for "no cap anywhere", which reads Can edit), so Undo knows
 * whether to put a level back or to remove the entry.
 */
data class AgentsRowState(
    val level: String,
    val viaPageId: String? = null,
    val changedHere: Boolean = false,
    val setByName: String? = null,
    val setAt: Long? = null,
    val setHere: Boolean = viaPageId == null,
)

/**
 * One of the caller's own agents in Add agent's menu ("2 keys · last used 2 hours ago"); [here]: already on the page.
 * [keyCount] null when unknown (the menu then shows no support line).
 */
data class MyAgent(val agentId: String, val name: String, val keyCount: Int?, val lastUsedAt: Long?, val here: Boolean)

/**
 * The agents of a page's share dialog: [agents] with access, the [agentsRow] (null on a personal page: only the
 * owner adds agents there, so it would cap nothing), the caller's own agents for Add agent, and [addBlocked]
 * ([AgentBlocks]) when the caller can't add any here. [mcpUrl] is the server's MCP address for New agent's snippet.
 */
data class PageAgents(
    val agents: List<PageAgentRow>,
    val agentsRow: AgentsRowState?,
    val mine: List<MyAgent>,
    val addBlocked: String?,
    val mcpUrl: String,
)

/**
 * Why an agent has its [level] on the page: its own grant ([grantLevel] on [grantViaPageId], set by [grantSetByName]
 * at [grantSetAt]), capped at its owner's level ([ownerLevel], [ownerName], [ownerIsYou]) and at the [agentsRow].
 */
data class AgentExplanation(
    val level: String,
    val grantLevel: String,
    val grantViaPageId: String?,
    val grantSetByName: String?,
    val grantSetAt: Long?,
    val ownerName: String,
    val ownerIsYou: Boolean,
    val ownerLevel: String,
    val agentsRow: AgentsRowState?,
)

/** What leads a reason of an agent's why: a glyph tile, the owner's avatar, or the Agents row's square. */
enum class AgentReasonLead { Share, Person, Block, Agent, Owner, AgentsRow }

/** One reason of an agent's why ([lead] draws its start; [ownerName] names the owner's avatar). */
data class AgentWhyReason(val lead: AgentReasonLead, val headline: String, val supporting: String, val decides: Boolean = false, val ownerName: String? = null)

/** The why of an agent row or the Agents row (built from [AgentExplanation] or [AgentsRowState]). */
data class AgentWhyDialog(val title: String, val reasons: List<AgentWhyReason>?, val note: String?) : ShareSmallDialog

/** The menus of the agents parts. */
data object AgentPickerMenu : OpenMenu
data class AgentRowMenu(val agentId: String) : OpenMenu
data object AgentsRowMenu : OpenMenu

/**
 * New agent inside the People zone (§3): the name, then the created state with the key once. [created] holds the only
 * copy of the secret; leaving the editor drops it.
 */
class NewAgentEditor {
    var name: String by mutableStateOf("")
    var error: String? by mutableStateOf(null)
    var busy: Boolean by mutableStateOf(false)

    /** The created agent with its first key's secret: shown once, then gone with the editor. */
    var created: CreatedAgent? by mutableStateOf(null)
        internal set

    /** Its access to the page: Can view by default (§3), never Full. */
    var level: String by mutableStateOf(WireLevels.VIEW)
    val scroll = ScrollState(0)
}

/**
 * The agents of [dialog]'s share dialog. [load] fetches them with the dialog; while the server has no agents
 * ([available] false), the dialog shows neither Agent nor the Agents row.
 */
class ShareAgentsState internal constructor(private val dialog: ShareDialogState, private val scope: CoroutineScope) {
    /** The page's agents; null while loading or when the server has none. */
    var page: PageAgents? by mutableStateOf(null)
        private set

    /** The server answers agents (M9.4): Agent, agent rows and the Agents row show. */
    val available: Boolean get() = page != null

    /** New agent, open in the People zone (null: the picker and Who has access). */
    var newAgent: NewAgentEditor? by mutableStateOf(null)
        private set

    private val backend get() = dialog.backend
    private val pageId get() = dialog.page.pageId
    private val host get() = dialog.host

    /** Loads (or reloads) the page's agents; the type dialog has none. */
    fun load() {
        if (dialog.typeId != null) return
        scope.launch { reload() }
    }

    internal suspend fun reload() {
        if (dialog.typeId != null) return
        val call = backend.pageAgents(pageId)
        when {
            call is ShareCall.Ok -> page = call.value
            call.agentsNotAvailable() || call == ShareCall.NotFound -> page = null
            // Offline and the like keep what was shown.
        }
    }

    // -----------------------------------------------------------------------------------------------------------------
    // Add agent (§3): the button, its menu of your own agents, the disabled reasons

    /**
     * Why the Agent button is disabled, as its tooltip ("Admins decide who can add agents in Ontic Labs"); null: enabled.
     * Only the page's agents say it (the server's `addAgentRefusal`): the caller's Full access doesn't decide it, since
     * owners add their agents to any page they can see.
     */
    fun blockedReason(): String? = when (page?.addBlocked) {
        null -> null
        AgentBlocks.AGENTS_OFF -> "Agents are off on this page"
        else -> "Admins decide who can add agents in ${dialog.response?.members?.workspaceName ?: "this workspace"}"
    }

    /** The caller may add their agents here: the Agent button shows even in a dialog they can't otherwise change. */
    val canAddHere: Boolean get() = available && dialog.typeId == null && blockedReason() == null

    /** Opens Add agent's menu (only your own agents; the button is disabled with a reason otherwise). */
    fun openPickerMenu() {
        if (blockedReason() != null) return
        dialog.openMenu = AgentPickerMenu
    }

    /** True when [agent] is already on the page or picked (the menu's "Here", disabled). */
    fun isHere(agent: MyAgent): Boolean = agent.here || dialog.picker.picked.any { it.subject.kind == AGENT_SUBJECT_KIND && it.subject.id == agent.agentId }

    /** Picks [agent] as a chip; the level becomes Can view unless chosen (agents never get Full). */
    fun pick(agent: MyAgent) {
        dialog.openMenu = null
        if (isHere(agent) || blockedReason() != null) return
        dialog.picker.picked += PickedSubject(SubjectRef(AGENT_SUBJECT_KIND, agent.agentId), agent.name, null, PICKED_AGENT_KIND)
        dialog.picker.query = ""
        dialog.picker.resultsOpen = false
        if (!dialog.picker.levelChosen || dialog.picker.level == AccessLevel.Full) dialog.picker.level = dialog.picker.defaultLevel()
    }

    /**
     * Shares the page with the picked [agents] at [level] (Full becomes Can edit for them: agents never get it).
     * Returns null when every one applied, else the first failure's text.
     */
    internal suspend fun sharePicked(agents: List<PickedSubject>, level: AccessLevel): String? {
        val agentLevel = minOf(level, AccessLevel.Edit).wire()
        for (agent in agents) {
            val call = backend.setAgentLevel(pageId, agent.subject.id ?: continue, agentLevel)
            if (call !is ShareCall.Ok) {
                reload()
                return call.failureText()
            }
        }
        reload()
        return null
    }

    // -----------------------------------------------------------------------------------------------------------------
    // New agent (§3), inside the People zone

    /** New agent… of the menu: the editor opens in the People zone with an empty name. */
    fun openNewAgent() {
        dialog.openMenu = null
        if (blockedReason() != null) return
        newAgent = NewAgentEditor()
    }

    /** Back, Cancel, Escape, or after Share / Not now: the editor closes and the key's secret goes with it. */
    fun closeNewAgent() {
        val created = newAgent?.created != null
        newAgent?.created = null
        newAgent = null
        // A created agent is now one of yours: Add agent offers it.
        if (created) scope.launch { reload() }
    }

    /** Create agent: the agent and its first key, shown once. */
    fun createNewAgent() {
        val editor = newAgent ?: return
        if (editor.busy || editor.created != null) return
        val name = editor.name.trim()
        if (name.isEmpty()) {
            editor.error = "Give it a name"
            return
        }
        editor.busy = true
        scope.launch {
            val call = backend.createAgent(name)
            editor.busy = false
            when (call) {
                is ShareCall.Ok -> editor.created = call.value
                is ShareCall.Refused -> editor.error = call.failureText()
                else -> host.showSnackbar(call.failureText() ?: "")
            }
        }
    }

    /** The created state's level (Can view | Can edit). */
    fun chooseNewAgentLevel(level: String) {
        newAgent?.level = if (level == WireLevels.EDIT) WireLevels.EDIT else WireLevels.VIEW
    }

    /** Share: the new agent gets its level here; the editor closes (and the secret with it). */
    fun shareNewAgent() {
        val editor = newAgent ?: return
        val created = editor.created ?: return
        val level = editor.level
        val name = created.agent.name
        closeNewAgent()
        scope.launch {
            val call = backend.setAgentLevel(pageId, created.agent.agentId, level)
            reload()
            if (call is ShareCall.Ok) {
                host.showSnackbar("Shared ${dialog.page.title} with $name. It can ${if (level == WireLevels.EDIT) "edit" else "read"} it through MCP now")
            } else {
                host.showSnackbar(call.failureText() ?: "")
            }
        }
    }

    /** Not now: the agent stays, with no access here. */
    fun notNow() {
        val name = newAgent?.created?.agent?.name ?: return
        closeNewAgent()
        scope.launch {
            reload()
            host.showSnackbar("$name created, with no access yet. Find it under Agent, or in Account → Agents")
        }
    }

    /** Copy of the key (the created state only). */
    fun copyKey() {
        val secret = newAgent?.created?.firstKey?.secret ?: return
        host.copyText(secret)
        scope.launch { host.showSnackbar("Key copied") }
    }

    /** Copy of the MCP config snippet (the created state only). */
    fun copyConfig() {
        val key = newAgent?.created?.firstKey ?: return
        host.copyText(mcpConfigSnippet(key.mcpUrl, key.secret))
        scope.launch { host.showSnackbar("Config copied") }
    }

    // -----------------------------------------------------------------------------------------------------------------
    // Agent rows and the Agents row (§3)

    /** The levels an agent's menu offers: Can edit and Can view, never Full. */
    val agentLevels: List<AccessLevel> = listOf(AccessLevel.Edit, AccessLevel.View)

    /**
     * An agent row's menu picked [level] (null: Remove). Remove takes its own entry here; an inherited agent is set to
     * No access here instead (Remove can't reach a parent page). Lowering and Remove have Undo.
     */
    fun setLevel(row: PageAgentRow, level: AccessLevel?) {
        dialog.openMenu = null
        val inherited = row.viaPageId != null
        val target: String? = when {
            level == null && inherited -> WireLevels.NONE
            level == null -> null
            else -> minOf(level, AccessLevel.Edit).wire()
        }
        if (level != null && target == row.grantLevel && !inherited) return
        val undoLevel: String? = if (inherited) null else row.grantLevel
        val lowered = level == null || levelOfWire(target) < levelOfWire(row.level)
        val message = if (level == null) "Removed ${row.name}" else "${row.name}: ${levelPhrase(target)}"
        scope.launch {
            val call = backend.setAgentLevel(pageId, row.agentId, target)
            reload()
            if (call !is ShareCall.Ok) {
                host.showSnackbar(call.failureText() ?: "")
                return@launch
            }
            val undone = host.showSnackbar(message, if (lowered) "Undo" else null)
            if (undone && lowered) {
                val undo = backend.setAgentLevel(pageId, row.agentId, undoLevel)
                reload()
                if (undo !is ShareCall.Ok) host.showSnackbar(undo.failureText() ?: "")
            }
        }
    }

    /** The Agents row's menu picked [level] (`edit`, `view`, `none`); lowering says which agents lose what, with Undo. */
    fun setAgentsRow(level: String) {
        dialog.openMenu = null
        val current = page?.agentsRow ?: return
        if (level == current.level) return
        val before = current
        val lowered = levelOfWire(level) < levelOfWire(current.level)
        val affected = page?.agents.orEmpty().filter { levelOfWire(it.level) > levelOfWire(level) }.map { it.name }
        val title = dialog.page.title
        val lost = if (lowered && affected.isNotEmpty()) " ${joinNames(affected)} ${if (level == WireLevels.NONE) "lose access" else "can only read"} now." else ""
        val message = if (level == WireLevels.NONE) "No agents on $title or its subpages.$lost" else "Agents: ${levelPhrase(level)} on $title and its subpages.$lost"
        scope.launch {
            val call = backend.setAgentsRow(pageId, level)
            reload()
            if (call !is ShareCall.Ok) {
                host.showSnackbar(call.failureText() ?: "")
                return@launch
            }
            if (host.showSnackbar(message, "Undo")) {
                val undo = backend.setAgentsRow(pageId, if (before.setHere) before.level else null)
                reload()
                if (undo !is ShareCall.Ok) host.showSnackbar(undo.failureText() ?: "")
            }
        }
    }

    /** An agent row's why: its grant, its owner's cap, the Agents row. */
    fun openWhy(row: PageAgentRow) {
        val title = agentWhyTitle(row.name, row.level, dialog.page.title)
        val opened = AgentWhyDialog(title, null, null)
        dialog.smallDialog = opened
        scope.launch {
            when (val call = backend.explainAgent(pageId, row.agentId)) {
                is ShareCall.Ok -> if (dialog.smallDialog == opened) {
                    dialog.smallDialog = AgentWhyDialog(title, agentReasons(call.value, dialog.titleOf, dialog.response?.members?.workspaceName ?: ""), "Never more than ${if (call.value.ownerIsYou) "you" else firstName(call.value.ownerName)} can do here.")
                }
                else -> {
                    if (dialog.smallDialog == opened) dialog.smallDialog = null
                    host.showSnackbar(call.failureText() ?: "")
                }
            }
        }
    }

    /** The Agents row's why (built here from the row: who set it, the owner cap, never Full, who adds agents). */
    fun openAgentsRowWhy() {
        val row = page?.agentsRow ?: return
        val workspace = dialog.response?.members?.workspaceName ?: "this workspace"
        dialog.smallDialog = AgentWhyDialog(
            title = agentWhyTitle(null, row.level, dialog.page.title),
            reasons = agentsRowReasons(row, workspace, dialog.titleOf),
            note = "This row caps every agent on this page and its subpages, whoever brings it.",
        )
    }
}

/** "Why Claude can edit", "Why agents can view", "Why agents can’t open Budget". */
internal fun agentWhyTitle(name: String?, level: String, pageTitle: String): String {
    val who = name ?: "agents"
    return when (levelOfWire(level)) {
        AccessLevel.None -> "Why $who can’t open $pageTitle"
        AccessLevel.Edit, AccessLevel.Full -> "Why $who can edit"
        else -> "Why $who can view"
    }
}

/** "Can edit via Projects" / "Can edit set here" / "Can view changed here". */
internal fun agentsRowHeadline(row: AgentsRowState, titleOf: (String) -> String?): String = when {
    row.changedHere -> "${agentsRowLabel(row.level)} set here"
    row.viaPageId != null -> "${agentsRowLabel(row.level)} via ${titleOf(row.viaPageId) ?: "a parent page"}"
    else -> "${agentsRowLabel(row.level)} set here"
}

/** The Agents row's level: Can edit / Can view / No access. */
internal fun agentsRowLabel(level: String): String = if (level == WireLevels.NONE) "No access" else levelLabel(level)

/** The Agents row's support: "Any agent people bring · via Projects", "No agents here or in subpages · changed here". */
internal fun agentsRowSupport(row: AgentsRowState, titleOf: (String) -> String?): String {
    val where = when {
        row.changedHere -> "changed here"
        row.viaPageId != null -> "via ${titleOf(row.viaPageId) ?: "a parent page"}"
        else -> null
    }
    val what = if (row.level == WireLevels.NONE) "No agents here or in subpages" else "Any agent people bring"
    return listOfNotNull(what, where).joinToString(" · ")
}

/** An agent row's support: "Jan’s agent · via Projects", "Your agent", "Mira’s agent · agents are off here". */
internal fun agentRowSupport(row: PageAgentRow, titleOf: (String) -> String?): String = listOfNotNull(
    if (row.yours) "Your agent" else "${firstName(row.ownerName)}’s agent",
    row.viaPageId?.let { "via ${titleOf(it) ?: "a parent page"}" },
    "agents are off here".takeIf { row.agentsOff },
).joinToString(" · ")

/** The reasons of an agent's why. */
internal fun agentReasons(explanation: AgentExplanation, titleOf: (String) -> String?, workspaceName: String): List<AgentWhyReason> {
    val owner = if (explanation.ownerIsYou) "you" else firstName(explanation.ownerName)
    val ownerCap = minOf(levelOfWire(explanation.ownerLevel), AccessLevel.Edit)
    val grant = levelOfWire(explanation.grantLevel)
    val row = explanation.agentsRow?.let { levelOfWire(it.level) }
    val decisive = when {
        row != null && row < grant && row <= ownerCap -> AgentReasonLead.AgentsRow
        ownerCap < grant -> AgentReasonLead.Owner
        else -> AgentReasonLead.Share
    }
    val where = explanation.grantViaPageId?.let { "via ${titleOf(it) ?: "a parent page"}" } ?: "set here"
    val on = explanation.grantViaPageId?.let { " on ${titleOf(it) ?: "a parent page"}" } ?: ""
    val by = listOfNotNull(explanation.grantSetByName?.let { "by ${firstName(it)}" }, explanation.grantSetAt?.let(::dayMonth)).joinToString(", ")
    return buildList {
        add(
            AgentWhyReason(
                AgentReasonLead.Share,
                "${levelLabel(explanation.grantLevel)} $where",
                listOf("Shared with it$on", by).filter { it.isNotEmpty() }.joinToString(" "),
                decides = decisive == AgentReasonLead.Share,
            ),
        )
        add(
            AgentWhyReason(
                AgentReasonLead.Owner,
                "Capped at ${if (explanation.ownerIsYou) "you" else owner}: ${levelLabel(explanation.ownerLevel)}",
                "${if (explanation.ownerIsYou) "Your" else "$owner’s"} agent; it drops when ${if (explanation.ownerIsYou) "your" else "$owner’s"} access does",
                decides = decisive == AgentReasonLead.Owner,
                ownerName = explanation.ownerName,
            ),
        )
        explanation.agentsRow?.let { agentsRow ->
            add(AgentWhyReason(AgentReasonLead.AgentsRow, "Agents: ${agentsRowHeadline(agentsRow, titleOf)}", "The cap on every agent in $workspaceName here", decides = decisive == AgentReasonLead.AgentsRow))
        }
    }
}

/** The reasons of the Agents row's why (ui-agents.md §3, the reference's `why-agents`). */
internal fun agentsRowReasons(row: AgentsRowState, workspaceName: String, titleOf: (String) -> String?): List<AgentWhyReason> {
    val setOn = when {
        row.changedHere || row.viaPageId == null -> "Changed on this page"
        else -> "Set on ${titleOf(row.viaPageId) ?: "a parent page"}"
    }
    val by = listOfNotNull(row.setByName?.let { "by ${firstName(it)}" }, row.setAt?.let(::dayMonth)).joinToString(", ")
    return listOf(
        AgentWhyReason(AgentReasonLead.Share, agentsRowHeadline(row, titleOf), listOf(setOn, by).filter { it.isNotEmpty() }.joinToString(" "), decides = true),
        AgentWhyReason(AgentReasonLead.Person, "Capped at each owner", "An agent never gets more than the person who added it, and loses it when they do"),
        AgentWhyReason(AgentReasonLead.Block, "Never full access", "Agents don’t share, manage links or delete forever"),
        AgentWhyReason(AgentReasonLead.Agent, "Who adds agents", "Admins of $workspaceName, and people and groups they allow in Members & Groups"),
    )
}

/** "Claude", "Claude and Sorting bot", "Claude, Sorting bot and Helper". */
internal fun joinNames(names: List<String>): String = when (names.size) {
    0 -> ""
    1 -> names[0]
    else -> names.dropLast(1).joinToString(", ") + " and " + names.last()
}
