package io.hiki.core.access

import io.hiki.core.model.PageId
import io.hiki.core.model.TypeId

/*
 * Agents in the one permission model (docs/accounts.md 17, M9.4): an agent is a subject (`Subject.Agent`) with one
 * owner. Its access on a page is its own resolution (its entries, its workspace-level grant, the page's Agents row cap)
 * **capped at its owner's current access**, and never Full. Agents hold no role and no workspace capability except
 * `CreateTopLevel` and `EditSchema` through an Edit workspace-level grant whose owner has it too.
 */

/** The most an agent may ever hold on a page (accounts.md 17: "At most Can edit, never Full"). */
val AGENT_MAX_LEVEL: AccessLevel = AccessLevel.Edit

/** The levels an agent entry, the Agents row or a workspace-level agent grant may carry (Comment is reserved). */
val AGENT_LEVELS: Set<AccessLevel> = setOf(AccessLevel.None, AccessLevel.View, AccessLevel.Edit)

/**
 * What resolution knows about an agent principal in one workspace: its [agentId], its [owner]'s facts here (the cap),
 * and its role-like [workspaceGrant] (View or Edit; null: none). The owner's facts are an ordinary user's (never an
 * agent's). [levelCap] is the credential's cap on top of every other one (M9.8: an OAuth token with only `hiki:read`
 * caps the agent at View); agent keys and full-scope tokens leave it at [AGENT_MAX_LEVEL].
 */
data class AgentFacts(
    val agentId: AgentId,
    val ownerUserId: UserId,
    val owner: PrincipalFacts,
    val workspaceGrant: AccessLevel? = null,
    val levelCap: AccessLevel = AGENT_MAX_LEVEL,
)

/**
 * The [PrincipalFacts] of agent [agentId] owned by [ownerUserId] whose facts here are [owner]: subjects `Agent(id)`
 * only, no role, active and blocked as its owner (an inactive or blocked owner's agent gets nothing).
 *
 * Example: `AccessPolicy(agentPrincipalFacts(agent, ana, anaFacts, access.agentGrants[agent], settings), tree).canEdit(page)`.
 */
fun agentPrincipalFacts(
    agentId: AgentId,
    ownerUserId: UserId,
    owner: PrincipalFacts,
    workspaceGrant: AccessLevel?,
    settings: WorkspaceSettings,
): PrincipalFacts {
    require(owner.agent == null) { "an agent's owner is a person" }
    val grant = workspaceGrant?.takeIf { it > AccessLevel.None }?.let { minOf(it, AGENT_MAX_LEVEL) }
    return PrincipalFacts(
        subjects = setOf(Subject.Agent(agentId)),
        workspaceRole = null,
        settings = settings,
        // "Agents allowed" off: the agent resolves to nothing here (an inactive principal sees nothing).
        active = owner.active && settings.agentsAllowed,
        blocked = owner.blocked,
        agent = AgentFacts(agentId, ownerUserId, owner, grant),
    )
}

/**
 * The agent's own level from the nearest entries ([nearest] holds `Agent(id)` and `Agents` at most):
 * 1. its own nearest entry None → None (an explicit restriction beats its workspace-level grant);
 * 2. the higher of its own entry and its workspace-level grant;
 * 3. capped at the nearest Agents row entry, if any;
 * 4. capped at [AGENT_MAX_LEVEL] and at the credential's [AgentFacts.levelCap].
 */
internal fun agentOwnLevel(agent: AgentFacts, nearest: Map<Subject, AccessLevel>): AccessLevel {
    val own = nearest[Subject.Agent(agent.agentId)]
    if (own == AccessLevel.None) return AccessLevel.None
    var result = maxOf(own ?: AccessLevel.None, agent.workspaceGrant ?: AccessLevel.None)
    val cap = nearest[Subject.Agents]
    if (cap != null && cap < result) result = cap
    return minOf(result, AGENT_MAX_LEVEL, agent.levelCap)
}

/**
 * One page's level for an agent principal (accounts.md 17, the **owner cap**): min(the agent's own level, its owner's
 * level now, Edit). A type description page: View when its type is in the agent's schema closure and the owner sees the
 * page, never Edit. Pure; equal to [resolveAgentAll] pointwise.
 *
 * Example: Ana has View on Projects, her agent an Edit entry there → the agent gets View; Ana loses Projects → the
 * agent loses it at once.
 */
fun resolveAgentAccess(facts: PrincipalFacts, agent: AgentFacts, pageId: PageId, tree: AccessTree): AccessLevel {
    if (!facts.resolvable || !agent.owner.resolvable || !tree.exists(pageId) || !facts.settings.agentsAllowed) return AccessLevel.None
    if (tree.descriptionOf(pageId) != null) return resolveAgentAll(facts, agent, tree).levelOf(pageId)
    val nearest = nearestEntriesOf(facts, pageId, tree) ?: return AccessLevel.None
    val own = agentOwnLevel(agent, nearest)
    if (own == AccessLevel.None) return AccessLevel.None
    return minOf(own, resolveAccess(agent.owner, pageId, tree))
}

/** Every page's level for an agent principal at once ([resolveAgentAccess] pointwise): O(pages) plus one owner [resolveAll]. */
fun resolveAgentAll(facts: PrincipalFacts, agent: AgentFacts, tree: AccessTree): AccessMap {
    if (!facts.resolvable || !agent.owner.resolvable || !facts.settings.agentsAllowed) return AccessMap(emptyMap())
    val ownerLevels = resolveAll(agent.owner, tree)
    val inheritance = NearestEntries(facts, tree)
    val levels = HashMap<PageId, AccessLevel>()
    val descriptionPages = ArrayList<Pair<PageId, TypeId>>()
    for (pageId in tree.pageIds()) {
        if (!tree.exists(pageId)) continue
        val typeId = tree.descriptionOf(pageId)
        if (typeId != null) {
            descriptionPages.add(pageId to typeId)
            continue
        }
        val ownerLevel = ownerLevels.levelOf(pageId)
        if (ownerLevel == AccessLevel.None) continue
        val nearest = inheritance.of(pageId) ?: continue
        val level = minOf(agentOwnLevel(agent, nearest), ownerLevel)
        if (level > AccessLevel.None) levels[pageId] = level
    }
    if (descriptionPages.isNotEmpty()) {
        val ordinary = AccessMap(levels.toMap())
        val closure by lazy { schemaClosure(facts, tree, ordinary) }
        for ((pageId, typeId) in descriptionPages) {
            if (ownerLevels.levelOf(pageId) >= AccessLevel.View && typeId in closure) levels[pageId] = AccessLevel.View
        }
    }
    return AccessMap(levels)
}

/** The workspace-wide capabilities an agent may hold (through its Edit workspace-level grant, while its owner has them). */
val AGENT_CAPABILITIES: Set<WorkspaceCapability> = setOf(WorkspaceCapability.CreateTopLevel, WorkspaceCapability.EditSchema)

/**
 * Whether an agent principal holds a workspace-wide [capability] (accounts.md 17): only [WorkspaceCapability.CreateTopLevel]
 * and (roadmap "MCP adding types", 2026-11-28) [WorkspaceCapability.EditSchema], through an Edit workspace-level grant,
 * and only while its owner has it too. Never saved views or anything an Admin does.
 */
fun agentHas(facts: PrincipalFacts, agent: AgentFacts, capability: WorkspaceCapability): Boolean =
    capability in AGENT_CAPABILITIES && agentHasEditGrant(facts, agent) &&
        roleHas(agent.owner.workspaceRole, capability, agent.owner.settings)

/** True if the agent's Edit workspace-level grant applies now (an active owner, agents allowed, a credential that may edit). */
private fun agentHasEditGrant(facts: PrincipalFacts, agent: AgentFacts): Boolean =
    facts.resolvable && agent.owner.resolvable && facts.settings.agentsAllowed &&
        agent.workspaceGrant == AccessLevel.Edit && agent.levelCap >= AccessLevel.Edit

/**
 * An agent's level on [typeId]'s definition (roadmap "MCP adding types", 2026-11-28): **Edit** only with its Edit
 * workspace-level grant and while its owner may edit that type (a role with `EditSchema`, or the owner's schema-Edit type
 * grant): a type is workspace-wide, like a top-level page. Otherwise View for the types of its schema [closure] (never
 * through type grants of its own), else None.
 */
internal fun agentSchemaLevel(facts: PrincipalFacts, agent: AgentFacts, typeId: TypeId, tree: AccessTree, closure: () -> Set<TypeId>): SchemaLevel {
    if (agentHasEditGrant(facts, agent) && resolveSchemaLazily(agent.owner, typeId, tree) { emptySet() } == SchemaLevel.Edit) return SchemaLevel.Edit
    return if (typeId in closure()) SchemaLevel.View else SchemaLevel.None
}

/**
 * Why an agent has its level on one page (the share dialog's agent row Why, "Never more than Jan can do here"): its
 * [own] level (entry, workspace grant and Agents row together), the nearest [entry] for it, the [agentsCap] that applies,
 * its owner's level, and the result.
 */
data class AgentExplanation(
    val level: AccessLevel,
    val own: AccessLevel,
    val entry: EffectiveEntry?,
    val agentsCap: EffectiveEntry?,
    val workspaceGrant: AccessLevel?,
    val ownerLevel: AccessLevel,
) {
    /** True when the owner's access is what limits the agent here. */
    val cappedByOwner: Boolean get() = ownerLevel < own

    /** True when the Agents row is what limits the agent here. */
    val cappedByAgentsRow: Boolean get() = agentsCap != null && agentsCap.level < maxOf(entry?.level ?: AccessLevel.None, workspaceGrant ?: AccessLevel.None)
}

/** Explains an agent principal's level on [pageId] ([resolveAgentAccess]'s parts). */
fun explainAgentAccess(facts: PrincipalFacts, agent: AgentFacts, pageId: PageId, tree: AccessTree): AgentExplanation {
    val entries = effectiveEntries(pageId, tree).associateBy { it.subject }
    val entry = entries[Subject.Agent(agent.agentId)]
    val cap = entries[Subject.Agents]
    val nearest = buildMap {
        entry?.let { put(it.subject, it.level) }
        cap?.let { put(it.subject, it.level) }
    }
    val own = if (facts.resolvable && agent.owner.resolvable && tree.exists(pageId)) agentOwnLevel(agent, nearest) else AccessLevel.None
    val ownerLevel = resolveAccess(agent.owner, pageId, tree)
    return AgentExplanation(resolveAccess(facts, pageId, tree), own, entry, cap, agent.workspaceGrant, ownerLevel)
}

/**
 * Whether **the agent's owner** may set [command] for their own agent (accounts.md 17; ui-agents.md §3): the share
 * dialog's Add agent, its level menu, and the workspace-level grant. [owner] is the owner's policy here (the caller, who
 * must be the agent's owner: anyone else only lowers through [authorize]); [ownerMayAddAgents] is their workspace-level
 * "may add agents" here (core `Membership.mayAddAgents`). For a page entry the page-level flag counts too
 * ([mayAddAgentsOnPage], accounts.md 17, decided 2026-11-30): a guest given it on a share adds their agent there.
 *
 * `SetEntry(page, Agent(a), level)`:
 * 1. the page hidden from the owner → [CommandRefusalReason.NotVisible]; a description page → `DescriptionPage`;
 * 2. a level outside None / View / Edit → [CommandRefusalReason.AgentAtMostEdit];
 * 3. lowering or removing (the agent's level from entries here doesn't rise) → allowed;
 * 4. no "may add agents", neither workspace-level nor on the page ([mayAddAgentsOnPage]) →
 *    [CommandRefusalReason.MayNotAddAgents];
 * 5. the page's Agents row is No access → [CommandRefusalReason.AgentsOffHere];
 * 6. a level above the owner's own on the page → [CommandRefusalReason.AgentAboveOwner]. Adding needs only "may add
 *    agents" and access to the page (accounts.md 17, decided 2026-11-19): an owner with View adds their agent at View;
 *    the agent is capped at the owner's level anyway;
 * 7. too many entries → `TooManyEntries`.
 *
 * `SetAgentGrant(a, level)` (the role-like workspace-level grant: "create top-level pages"): removing or lowering is
 * allowed; else View or Edit only, workspace-level "may add agents" (a page's flag never gives it), and the owner needs a role here (in a personal workspace only its
 * owner has one: only their agents get it) whose baseline is at least the level.
 *
 * Any other command → [CommandRefusalReason.AgentGrantNeedsOwner] (not an agent grant).
 */
fun authorizeAgentGrant(command: AccessCommand, owner: AccessPolicy, ownerMayAddAgents: Boolean): CommandVerdict {
    fun refused(reason: CommandRefusalReason) = CommandVerdict.Refused(reason)
    val tree = owner.tree
    return when (command) {
        is AccessCommand.SetEntry -> {
            val subject = command.subject as? Subject.Agent ?: return refused(CommandRefusalReason.AgentGrantNeedsOwner)
            val level = command.level
            when {
                !owner.canView(command.pageId) -> refused(CommandRefusalReason.NotVisible)
                tree.descriptionOf(command.pageId) != null -> refused(CommandRefusalReason.DescriptionPage)
                level != null && level !in AGENT_LEVELS -> refused(CommandRefusalReason.AgentAtMostEdit)
                !agentEntryRaises(command.pageId, subject, level, tree) -> CommandVerdict.Allowed
                !(ownerMayAddAgents || mayAddAgentsOnPage(owner.facts, command.pageId, tree)) || !owner.facts.settings.agentsAllowed ->
                    refused(CommandRefusalReason.MayNotAddAgents)
                agentsRowOf(command.pageId, tree)?.level == AccessLevel.None -> refused(CommandRefusalReason.AgentsOffHere)
                level != null && level > owner.level(command.pageId) -> refused(CommandRefusalReason.AgentAboveOwner)
                level != null && subject !in tree.entries(command.pageId) &&
                    tree.entries(command.pageId).size >= AccessLimits.MAX_ENTRIES_PER_PAGE -> refused(CommandRefusalReason.TooManyEntries)
                else -> CommandVerdict.Allowed
            }
        }
        is AccessCommand.SetAgentGrant -> {
            val level = command.level
            val ownerFacts = owner.facts
            when {
                level != null && level !in AGENT_LEVELS -> refused(CommandRefusalReason.AgentAtMostEdit)
                level == null || level == AccessLevel.None -> CommandVerdict.Allowed
                !ownerMayAddAgents || !ownerFacts.settings.agentsAllowed -> refused(CommandRefusalReason.MayNotAddAgents)
                !ownerFacts.resolvable || ownerFacts.workspaceRole == null -> refused(CommandRefusalReason.AgentGrantNeedsRole)
                level > roleBaseline(ownerFacts.workspaceRole, ownerFacts.settings) -> refused(CommandRefusalReason.AgentAboveOwner)
                else -> CommandVerdict.Allowed
            }
        }
        else -> refused(CommandRefusalReason.AgentGrantNeedsOwner)
    }
}

/**
 * Page-level "May add agents" (accounts.md 17, decided 2026-11-30): true if one of [facts]' people or group subjects
 * has, as its nearest entry for [pageId] (own or inherited, like the grant), an entry above None that carries the flag.
 * Never for link holders (links can't hold it), agents, or a principal that is inactive or blocked. The caller adds the
 * workspace-level flag ([Membership.mayAddAgents]); the page's Agents row and the owner cap still apply to the agent.
 *
 * Example: Projects shares `Guest → Can edit, may add agents`; on its subpage Plan the guest may add their agent too,
 * unless Plan has its own entry for them without the flag.
 */
fun mayAddAgentsOnPage(facts: PrincipalFacts, pageId: PageId, tree: AccessTree): Boolean {
    if (!facts.resolvable || facts.agent != null) return false
    return effectiveEntries(pageId, tree).any { it.mayAddAgents && it.subject in facts.subjects && it.subject.mayHoldAgentFlag() }
}

/** The nearest Agents row entry for [pageId] (own or inherited), or null: no cap. */
fun agentsRowOf(pageId: PageId, tree: AccessTree): EffectiveEntry? =
    effectiveEntries(pageId, tree).firstOrNull { it.subject == Subject.Agents }

/**
 * True if setting [subject]'s entry on [pageId] to [level] (null: remove it) could raise the agent anywhere: its nearest
 * entry on the page after the change is higher than before (an absent entry counts as None). The subtree inherits that
 * one value, so a change that doesn't raise it here raises nothing below.
 */
internal fun agentEntryRaises(pageId: PageId, subject: Subject.Agent, level: AccessLevel?, tree: AccessTree): Boolean {
    val before = effectiveEntries(pageId, tree).firstOrNull { it.subject == subject }?.level
    val after = effectiveEntries(pageId, CommandOverlayTree(tree, AccessCommand.SetEntry(pageId, subject, level))).firstOrNull { it.subject == subject }?.level
    return agentEntryRank(after) > agentEntryRank(before)
}

/**
 * How much an agent's nearest entry gives, ordered: an explicit None (a restriction that beats the workspace-level
 * grant) < no entry (the grant applies) < View < Comment < Edit.
 */
private fun agentEntryRank(level: AccessLevel?): Int = if (level == null) 1 else if (level == AccessLevel.None) 0 else level.ordinal + 1
