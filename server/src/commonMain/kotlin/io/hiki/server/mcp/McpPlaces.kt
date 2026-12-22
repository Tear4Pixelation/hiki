package io.hiki.server.mcp

import io.hiki.core.access.AccessLevel
import io.hiki.core.access.AccessPolicy
import io.hiki.core.model.Block
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.model.blockOrder
import io.hiki.core.sql.SqlStateView
import io.hiki.server.AccountPrincipals
import io.hiki.server.Principal
import io.hiki.server.accounts.Accounts
import io.hiki.server.workspaces.OpenWorkspace
import io.hiki.server.workspaces.WorkspaceUse
import io.hiki.server.workspaces.Workspaces

/**
 * One workspace as an agent reaches it during one tool call: the open workspace and the agent's [policy] over the
 * current access snapshot (the owner cap, the Agents rows, at most Edit: `AccessPolicy` with the agent's facts, M9.4).
 * Rights are resolved per call and never cached (research/mcp-practices.md §5).
 */
internal class McpPlace(
    val workspaceId: String,
    val name: String,
    val personal: Boolean,
    val open: OpenWorkspace,
    val policy: AccessPolicy,
) {
    val service get() = open.service

    /**
     * True if [page] is in the tree for the agent: it exists, isn't in the trash (nor any ancestor), isn't a type's
     * description page, and the agent may view it. Anything else reads exactly like a page that doesn't exist.
     */
    suspend fun isReadable(view: SqlStateView, page: Page?): Boolean {
        if (page == null || page.deleted || page.isTypeDescription || !policy.canView(page.id)) return false
        var parentId = page.parentId
        var depth = 0
        while (parentId != null && depth++ < MAX_DEPTH) {
            val parent = view.page(parentId) ?: return false
            if (parent.deleted) return false
            parentId = parent.parentId
        }
        return true
    }

    /** The titles of [page]'s ancestors the agent can see, top-down, up to the first it can't (where its tree starts). */
    suspend fun visiblePath(view: SqlStateView, page: Page): List<String> {
        val path = ArrayList<String>()
        var parentId = page.parentId
        var depth = 0
        while (parentId != null && depth++ < MAX_DEPTH) {
            if (!policy.canView(parentId)) break
            val parent = view.page(parentId) ?: break
            path += parent.title
            parentId = parent.parentId
        }
        return path.asReversed()
    }

    companion object {
        private const val MAX_DEPTH = 300
    }
}

/** What running something in one of the agent's workspaces gave. */
internal sealed interface InPlace<out Result> {
    data class Done<Result>(val value: Result) : InPlace<Result>

    /** Not one of the agent's workspaces, or one where it holds nothing now. */
    data object Missing : InPlace<Nothing>

    /** Being restored or maintained right now. */
    data object Busy : InPlace<Nothing>
}

/** The agent's workspaces and pages, resolved per call. */
internal class McpPlaces(private val accounts: Accounts, private val workspaces: Workspaces) {
    /** The workspaces the agent holds a grant in (`agent_workspaces`), in id order. */
    suspend fun workspaceIdsOf(agent: Principal.Agent): List<String> = accounts.agents.workspacesOf(agent.agentId)

    /** Runs [block] in [workspaceId] for [agent], if it is one of the agent's workspaces and the agent is live there. */
    suspend fun <Result> inWorkspace(agent: Principal.Agent, workspaceId: String, block: suspend (McpPlace) -> Result): InPlace<Result> {
        if (workspaceId !in workspaceIdsOf(agent)) return InPlace.Missing
        val registered = accounts.workspaces.registered(workspaceId) ?: return InPlace.Missing
        var found = false
        val use = workspaces.registry.withWorkspace(workspaceId) { open ->
            val principals = open.principals as? AccountPrincipals ?: return@withWorkspace null
            val tree = open.service.accessSnapshot.tree
            val ownFacts = principals.factsOf(agent.principalKey, tree.access, tree.settings)
            val agentFacts = ownFacts.agent
            if (!ownFacts.active || agentFacts == null) return@withWorkspace null
            // M9.8: a `hiki:read` token caps the agent at View on top of every other cap (reads, get_access, writes).
            val facts = if (agent.readOnly) ownFacts.copy(agent = agentFacts.copy(levelCap = AccessLevel.View)) else ownFacts
            found = true
            block(McpPlace(workspaceId, registered.name, principals.isPersonal, open, AccessPolicy(facts, tree)))
        }
        return when (use) {
            is WorkspaceUse.Done -> if (found) {
                @Suppress("UNCHECKED_CAST")
                InPlace.Done(use.value as Result)
            } else {
                InPlace.Missing
            }
            WorkspaceUse.NotFound -> InPlace.Missing
            WorkspaceUse.Busy -> InPlace.Busy
        }
    }

    /**
     * Finds page [pageId] among the agent's workspaces and runs [block] where the agent can read it ([McpPlace.isReadable]).
     * A page it can't read, a trashed page and a page that doesn't exist all give [InPlace.Missing].
     */
    suspend fun <Result> withPage(agent: Principal.Agent, pageId: PageId, block: suspend (McpPlace, SqlStateView, Page) -> Result): InPlace<Result> {
        var busy = false
        for (workspaceId in workspaceIdsOf(agent)) {
            var readable = false
            val outcome = inWorkspace(agent, workspaceId) { place ->
                if (!place.service.accessSnapshot.tree.exists(pageId)) return@inWorkspace null
                val page = place.service.readState { view, _ -> view.page(pageId)?.takeIf { place.isReadable(view, it) } } ?: return@inWorkspace null
                readable = true
                place.service.readState { view, _ -> block(place, view, page) }
            }
            when (outcome) {
                is InPlace.Done -> if (readable) {
                    @Suppress("UNCHECKED_CAST")
                    return InPlace.Done(outcome.value as Result)
                }
                InPlace.Busy -> busy = true
                InPlace.Missing -> Unit
            }
        }
        return if (busy) InPlace.Busy else InPlace.Missing
    }

    companion object {
        /** The page's live blocks in page order. */
        suspend fun liveBlocks(view: SqlStateView, pageId: PageId): List<Block> =
            view.blocksOfPage(pageId).filter { !it.deleted }.sortedWith(blockOrder)

        private val uuidPattern = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")

        /** The page id in [input]: a UUID, or the last UUID in a link (`hiki:page/<id>`, a web address); null if none. */
        fun pageIdIn(input: String): PageId? = uuidPattern.findAll(input.trim()).lastOrNull()?.value?.lowercase()?.let(::PageId)
    }
}
