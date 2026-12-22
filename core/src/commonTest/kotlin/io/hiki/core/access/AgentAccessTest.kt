package io.hiki.core.access

import io.hiki.core.model.PageId
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * M9.4 (docs/accounts.md 17): an agent's access is its own grants (entries, the workspace-level grant), capped by the
 * page's Agents row, by its owner's **current** access and at Edit; it never gets Full or an Admin's capabilities. Only
 * its owner adds or raises it; anyone with Full may lower or remove it.
 */
class AgentAccessTest {
    private val anaId = UserId("ana")
    private val agentId = AgentId("agent-1")
    private val agent = Subject.Agent(agentId)
    private val otherAgent = Subject.Agent(AgentId("agent-2"))
    private val projects = AccessFixtures.page(1)
    private val plan = AccessFixtures.page(2)
    private val secret = AccessFixtures.page(3)
    private val other = AccessFixtures.page(4)

    private fun tree(entries: Map<PageId, Map<Subject, AccessLevel>> = emptyMap()) = FixtureAccessTree(
        parents = mapOf(projects to null, plan to projects, secret to plan, other to null),
        entryMap = entries,
    )

    private fun owner(role: WorkspaceRole? = null, vararg subjects: Subject) =
        PrincipalFacts(setOf<Subject>(Subject.User(anaId)) + subjects + listOfNotNull(Subject.WorkspaceMembers.takeIf { role != null }), role)

    private fun agentFacts(ownerFacts: PrincipalFacts, grant: AccessLevel? = null) =
        agentPrincipalFacts(agentId, anaId, ownerFacts, grant, WorkspaceSettings())

    @Test
    fun anAgentNeverGetsMoreThanItsOwner() {
        val tree = tree(
            mapOf(
                projects to mapOf(Subject.User(anaId) to AccessLevel.View, agent to AccessLevel.Edit),
                other to mapOf(agent to AccessLevel.Edit),
            ),
        )
        val facts = agentFacts(owner())
        assertEquals(AccessLevel.View, resolveAccess(facts, projects, tree), "lowered to the owner's View")
        assertEquals(AccessLevel.View, resolveAccess(facts, secret, tree), "inherited, still capped")
        assertEquals(AccessLevel.None, resolveAccess(facts, other, tree), "the owner can't see it: neither can the agent")
        // The owner loses access: the agent loses it at once (the cap is the owner's current resolution).
        val lost = tree.withEntry(projects, Subject.User(anaId), null)
        assertEquals(AccessLevel.None, resolveAccess(facts, projects, lost))
        assertTrue(resolveAll(facts, lost).visiblePages.isEmpty())
    }

    @Test
    fun anAgentNeverGetsFullEvenWhenItsOwnerIsAnAdmin() {
        val tree = tree(mapOf(projects to mapOf(agent to AccessLevel.Full)))
        val facts = agentFacts(owner(WorkspaceRole.Admin))
        assertEquals(AccessLevel.Edit, resolveAccess(facts, projects, tree))
        val policy = AccessPolicy(facts, tree)
        assertFalse(policy.canShare(projects))
        assertFalse(policy.canAdministerWorkspace)
        assertFalse(policy.canCreateTypes)
        assertFalse(policy.canEditSavedViews)
        assertFalse(policy.canCreateTopLevel, "no workspace-level grant: no top-level pages")
        assertEquals(AccessLevel.None, resolveAccess(facts, other, tree), "the owner's Admin role isn't the agent's")
    }

    /** M9.8: an OAuth token with `hiki:read` only caps the agent at View on top of every other cap, pointwise and at once. */
    @Test
    fun aCredentialsLevelCapLowersEverythingToView() {
        val tree = tree(mapOf(projects to mapOf(Subject.User(anaId) to AccessLevel.Edit, agent to AccessLevel.Edit)))
        val full = agentFacts(owner(WorkspaceRole.Editor), AccessLevel.Edit)
        val capped = full.copy(agent = full.agent!!.copy(levelCap = AccessLevel.View))
        assertEquals(AccessLevel.Edit, resolveAccess(full, projects, tree))
        assertEquals(AccessLevel.View, resolveAccess(capped, projects, tree))
        assertEquals(AccessLevel.View, resolveAccess(capped, other, tree), "the workspace grant is capped too")
        assertEquals(resolveAll(capped, tree).levelOf(projects), resolveAccess(capped, projects, tree))
        val policy = AccessPolicy(capped, tree)
        assertFalse(policy.canEdit(projects))
        assertFalse(policy.canCreateTopLevel, "creating top-level pages needs edit")
        assertTrue(AccessPolicy(full, tree).canCreateTopLevel)
    }

    @Test
    fun theAgentsRowCapsEveryAgentDownTheSubtree() {
        val base = tree(
            mapOf(
                projects to mapOf(Subject.User(anaId) to AccessLevel.Edit, agent to AccessLevel.Edit),
                plan to mapOf(Subject.Agents to AccessLevel.View),
                secret to mapOf(Subject.Agents to AccessLevel.None),
            ),
        )
        val facts = agentFacts(owner())
        assertEquals(AccessLevel.Edit, resolveAccess(facts, projects, base))
        assertEquals(AccessLevel.View, resolveAccess(facts, plan, base))
        assertEquals(AccessLevel.None, resolveAccess(facts, secret, base), "No access: no agents here or in subpages")
        // The row is a cap, not a grant: Edit on the row gives an agent without a grant nothing.
        val capOnly = tree(mapOf(projects to mapOf(Subject.User(anaId) to AccessLevel.Edit, Subject.Agents to AccessLevel.Edit)))
        assertEquals(AccessLevel.None, resolveAccess(facts, projects, capOnly))
        // The owner (a person) is never capped by the Agents row.
        assertEquals(AccessLevel.Edit, resolveAccess(owner(), secret, base))
    }

    @Test
    fun theWorkspaceGrantGivesTopLevelPagesButNoAdminCapability() {
        val tree = tree(mapOf(secret to mapOf(agent to AccessLevel.None), plan to mapOf(Subject.Agents to AccessLevel.View)))
        val editorOwner = owner(WorkspaceRole.Editor)
        val facts = agentFacts(editorOwner, AccessLevel.Edit)
        val policy = AccessPolicy(facts, tree)
        assertEquals(AccessLevel.Edit, policy.level(projects))
        assertEquals(AccessLevel.Edit, policy.level(other))
        assertEquals(AccessLevel.View, policy.level(plan), "the Agents row caps the workspace grant too")
        assertEquals(AccessLevel.None, policy.level(secret), "its own None entry beats its workspace grant")
        assertTrue(policy.canCreateTopLevel)
        assertTrue(policy.canCreateTypes, "an Editor owner may edit the schema (editorsMayEditSchema): so may the agent with the grant")
        assertFalse(policy.has(WorkspaceCapability.EditSavedViews))
        assertFalse(policy.canAdministerWorkspace)
        assertFalse(policy.canShare(projects))
        // The owner's capability is the cap: a Viewer's agent can't create top-level pages, and sees at most View.
        val viewerAgent = AccessPolicy(agentFacts(owner(WorkspaceRole.Viewer), AccessLevel.Edit), tree)
        assertFalse(viewerAgent.canCreateTopLevel)
        assertEquals(AccessLevel.View, viewerAgent.level(projects))
        // A View workspace grant creates nothing.
        assertFalse(AccessPolicy(agentFacts(editorOwner, AccessLevel.View), tree).canCreateTopLevel)
        // A Full grant is clamped at Edit.
        assertEquals(AccessLevel.Edit, agentFacts(owner(WorkspaceRole.Admin), AccessLevel.Full).agent?.workspaceGrant)
    }

    @Test
    fun anInactiveOrBlockedOwnersAgentGetsNothing() {
        val tree = tree(mapOf(projects to mapOf(agent to AccessLevel.Edit)))
        val blocked = agentFacts(owner(WorkspaceRole.Admin).copy(blocked = BlockedBy.Workspace), AccessLevel.Edit)
        val inactive = agentFacts(owner(WorkspaceRole.Admin).copy(active = false), AccessLevel.Edit)
        for (facts in listOf(blocked, inactive)) {
            assertEquals(AccessLevel.None, resolveAccess(facts, projects, tree))
            assertTrue(resolveAll(facts, tree).visiblePages.isEmpty())
            assertFalse(AccessPolicy(facts, tree).canCreateTopLevel)
        }
    }

    @Test
    fun agentsGetNoTypeGrantsAndViewSchemaOnlyForTheirClosure() {
        val book = AccessFixtures.type(1)
        val hidden = AccessFixtures.type(2)
        val description = AccessFixtures.page(50)
        val tree = FixtureAccessTree(
            parents = mapOf(projects to null, other to null, description to null),
            entryMap = mapOf(projects to mapOf(agent to AccessLevel.Edit)),
            liveTypes = mapOf(projects to setOf(book), other to setOf(hidden)),
            grants = mapOf(hidden to mapOf(agent to TypeGrant(hidden, agent, SchemaLevel.Edit, AccessLevel.Edit))),
            descriptions = mapOf(description to book),
        )
        val facts = agentFacts(owner(WorkspaceRole.Admin))
        val policy = AccessPolicy(facts, tree)
        assertEquals(SchemaLevel.View, policy.schemaLevel(book), "the type of a page it sees: View, never Edit")
        assertEquals(SchemaLevel.None, policy.schemaLevel(hidden), "a type grant to an agent counts for nothing")
        assertEquals(AccessLevel.None, policy.level(other))
        assertEquals(AccessLevel.View, policy.level(description))
        assertEquals(AccessLevel.View, resolveAccess(facts, description, tree))
    }

    /** Roadmap "MCP adding types" (2026-11-28): schema Edit through the Edit workspace-level grant, capped at the owner's. */
    @Test
    fun schemaEditNeedsTheEditWorkspaceGrantAndIsCappedAtTheOwners() {
        val book = AccessFixtures.type(1)
        val hidden = AccessFixtures.type(2)
        val tree = FixtureAccessTree(
            parents = mapOf(projects to null, other to null),
            entryMap = mapOf(projects to mapOf(agent to AccessLevel.Edit, Subject.User(anaId) to AccessLevel.Edit)),
            liveTypes = mapOf(projects to setOf(book), other to setOf(hidden)),
            grants = mapOf(hidden to mapOf(Subject.User(anaId) to TypeGrant(hidden, Subject.User(anaId), SchemaLevel.Edit, AccessLevel.View))),
        )
        // An Admin's agent with the Edit grant: creates types and edits every definition.
        val admins = AccessPolicy(agentFacts(owner(WorkspaceRole.Admin), AccessLevel.Edit), tree)
        assertTrue(admins.canCreateTypes)
        assertEquals(SchemaLevel.Edit, admins.schemaLevel(book))
        assertEquals(SchemaLevel.Edit, admins.schemaLevel(hidden))
        // Without the grant (page entries only), with a View grant, or with a read-only credential: View for its closure.
        val withoutGrant = agentFacts(owner(WorkspaceRole.Admin))
        val viewGrant = agentFacts(owner(WorkspaceRole.Admin), AccessLevel.View)
        val readOnly = agentFacts(owner(WorkspaceRole.Admin), AccessLevel.Edit).let { it.copy(agent = it.agent!!.copy(levelCap = AccessLevel.View)) }
        for (facts in listOf(withoutGrant, viewGrant, readOnly)) {
            val policy = AccessPolicy(facts, tree)
            assertFalse(policy.canCreateTypes)
            assertEquals(SchemaLevel.View, policy.schemaLevel(book), "the type of a page it sees")
            assertFalse(policy.canEditSchema(hidden))
        }
        // A Viewer owner holding a schema-Edit type grant: the agent edits that type only and creates none.
        val viewers = AccessPolicy(agentFacts(owner(WorkspaceRole.Viewer), AccessLevel.Edit), tree)
        assertFalse(viewers.canCreateTypes)
        assertEquals(SchemaLevel.Edit, viewers.schemaLevel(hidden))
        assertEquals(SchemaLevel.View, viewers.schemaLevel(book))
        // An Editor owner where editors may not edit the schema: nothing for the agent either.
        val locked = WorkspaceSettings(editorsMayEditSchema = false)
        val lockedOwner = owner(WorkspaceRole.Editor).copy(settings = locked)
        val lockedAgent = AccessPolicy(agentPrincipalFacts(agentId, anaId, lockedOwner, AccessLevel.Edit, locked), tree)
        assertFalse(lockedAgent.canCreateTypes)
        assertFalse(lockedAgent.canEditSchema(book))
        // The owner's blocked or inactive: nothing.
        val blocked = AccessPolicy(agentFacts(owner(WorkspaceRole.Admin).copy(blocked = BlockedBy.Workspace), AccessLevel.Edit), tree)
        assertFalse(blocked.canCreateTypes)
        assertEquals(SchemaLevel.None, blocked.schemaLevel(book))
    }

    @Test
    fun onlyTheOwnerAddsOrRaisesAnAgentAndAnyoneWithFullLowersIt() {
        val tree = tree(mapOf(projects to mapOf(agent to AccessLevel.View)))
        val admin = AccessPolicy(PrincipalFacts(setOf(Subject.User(UserId("ben")), Subject.WorkspaceMembers), WorkspaceRole.Admin), tree)
        assertEquals(CommandVerdict.Refused(CommandRefusalReason.AgentGrantNeedsOwner), admin.authorize(AccessCommand.SetEntry(projects, agent, AccessLevel.Edit)))
        assertEquals(CommandVerdict.Refused(CommandRefusalReason.AgentGrantNeedsOwner), admin.authorize(AccessCommand.SetEntry(other, agent, AccessLevel.View)))
        assertEquals(CommandVerdict.Allowed, admin.authorize(AccessCommand.SetEntry(projects, agent, null)), "remove")
        assertEquals(CommandVerdict.Allowed, admin.authorize(AccessCommand.SetEntry(plan, agent, AccessLevel.None)), "restrict a subpage")
        assertEquals(CommandVerdict.Allowed, admin.authorize(AccessCommand.SetEntry(projects, agent, AccessLevel.View)), "unchanged")
        // Lifting a restriction raises it (the workspace grant would apply again).
        val restricted = tree(mapOf(projects to mapOf(agent to AccessLevel.None)))
        assertEquals(CommandVerdict.Refused(CommandRefusalReason.AgentGrantNeedsOwner), AccessPolicy(admin.facts, restricted).authorize(AccessCommand.SetEntry(projects, agent, null)))
        assertEquals(CommandVerdict.Refused(CommandRefusalReason.AgentAtMostEdit), admin.authorize(AccessCommand.SetEntry(projects, agent, AccessLevel.Full)))
        // The Agents row: Full holders, at most Edit.
        assertEquals(CommandVerdict.Allowed, admin.authorize(AccessCommand.SetEntry(projects, Subject.Agents, AccessLevel.None)))
        assertEquals(CommandVerdict.Refused(CommandRefusalReason.AgentAtMostEdit), admin.authorize(AccessCommand.SetEntry(projects, Subject.Agents, AccessLevel.Full)))
        val viewer = AccessPolicy(PrincipalFacts(setOf(Subject.User(UserId("ben")), Subject.WorkspaceMembers), WorkspaceRole.Viewer), tree)
        assertEquals(CommandVerdict.Refused(CommandRefusalReason.NeedsFullAccess), viewer.authorize(AccessCommand.SetEntry(projects, Subject.Agents, AccessLevel.None)))
        // No type grants for agents; the workspace-level grant: Admins lower or remove only.
        assertEquals(
            CommandVerdict.Refused(CommandRefusalReason.AgentTypeGrant),
            AccessPolicy(admin.facts, FixtureAccessTree(parents = mapOf(projects to null), liveTypes = mapOf(projects to setOf(AccessFixtures.type(1))))).authorize(
                AccessCommand.SetTypeGrant(AccessFixtures.type(1), agent, SchemaLevel.View, AccessLevel.View),
            ),
        )
        assertEquals(CommandVerdict.Refused(CommandRefusalReason.AgentGrantNeedsOwner), admin.authorize(AccessCommand.SetAgentGrant(agentId, AccessLevel.View)))
        assertEquals(CommandVerdict.Allowed, admin.authorize(AccessCommand.SetAgentGrant(agentId, null)))
        assertEquals(CommandVerdict.Allowed, admin.authorize(AccessCommand.RemoveAgentAccess(agentId)))
        // An agent itself may change nothing.
        val asAgent = AccessPolicy(agentFacts(owner(WorkspaceRole.Admin), AccessLevel.Edit), tree)
        assertIs<CommandVerdict.Refused>(asAgent.authorize(AccessCommand.SetEntry(projects, otherAgent, null)))
        assertIs<CommandVerdict.Refused>(asAgent.authorize(AccessCommand.RemoveAgentAccess(agentId)))
    }

    @Test
    fun theOwnersRuleNeedsMayAddAgentsTheAgentsRowAndEditAccess() {
        val tree = tree(
            mapOf(
                projects to mapOf(Subject.User(anaId) to AccessLevel.Edit),
                secret to mapOf(Subject.Agents to AccessLevel.None),
                other to mapOf(Subject.User(anaId) to AccessLevel.View),
            ),
        )
        val ana = AccessPolicy(owner(), tree)
        fun grant(page: PageId, level: AccessLevel?, mayAdd: Boolean = true) = authorizeAgentGrant(AccessCommand.SetEntry(page, agent, level), ana, mayAdd)
        assertEquals(CommandVerdict.Allowed, grant(projects, AccessLevel.Edit))
        assertEquals(CommandVerdict.Allowed, grant(plan, AccessLevel.View))
        assertEquals(CommandVerdict.Refused(CommandRefusalReason.MayNotAddAgents), grant(projects, AccessLevel.View, mayAdd = false))
        assertEquals(CommandVerdict.Refused(CommandRefusalReason.AgentsOffHere), grant(secret, AccessLevel.View))
        // Viewing the page is enough to add (accounts.md 17, 2026-11-19), at no more than the owner's own level.
        assertEquals(CommandVerdict.Allowed, grant(other, AccessLevel.View), "an owner with View adds at Can view")
        assertEquals(CommandVerdict.Refused(CommandRefusalReason.AgentAboveOwner), grant(other, AccessLevel.Edit), "never above the owner")
        assertEquals(CommandVerdict.Refused(CommandRefusalReason.AgentAtMostEdit), grant(projects, AccessLevel.Full))
        assertEquals(CommandVerdict.Refused(CommandRefusalReason.NotVisible), authorizeAgentGrant(AccessCommand.SetEntry(AccessFixtures.page(99), agent, AccessLevel.View), ana, true))
        // Lowering and removing their own agent: always, even without the flag.
        val granted = tree.withEntry(projects, agent, AccessLevel.Edit)
        val anaNow = AccessPolicy(owner(), granted)
        assertEquals(CommandVerdict.Allowed, authorizeAgentGrant(AccessCommand.SetEntry(projects, agent, AccessLevel.View), anaNow, false))
        assertEquals(CommandVerdict.Allowed, authorizeAgentGrant(AccessCommand.SetEntry(projects, agent, null), anaNow, false))
        // Above the owner's own level (an Admin's agent on a page where the owner has View can't happen; a Viewer's can).
        val viewerTree = tree(mapOf(projects to mapOf(Subject.User(anaId) to AccessLevel.Edit), plan to mapOf(Subject.User(anaId) to AccessLevel.View)))
        assertEquals(CommandVerdict.Allowed, authorizeAgentGrant(AccessCommand.SetEntry(plan, agent, AccessLevel.View), AccessPolicy(owner(), viewerTree), true))
        assertEquals(CommandVerdict.Refused(CommandRefusalReason.AgentAboveOwner), authorizeAgentGrant(AccessCommand.SetEntry(plan, agent, AccessLevel.Edit), AccessPolicy(owner(), viewerTree), true))
    }

    @Test
    fun theWorkspaceGrantNeedsTheOwnersRoleSoOnlyThePersonalOwnersAgentsGetIt() {
        val tree = tree()
        val ownerId = UserId("owner")
        val personal = WorkspaceOwner.Person(ownerId)
        val ownerFacts = membershipFacts(resolveMembership(ownerId, personal, null, null), WorkspaceSettings())
        val guestFacts = membershipFacts(resolveMembership(anaId, personal, WorkspaceRole.Editor, OrgRole.Member, agentFlags = setOf(Subject.User(anaId))), WorkspaceSettings())
        val command = AccessCommand.SetAgentGrant(agentId, AccessLevel.Edit)
        assertEquals(CommandVerdict.Allowed, authorizeAgentGrant(command, AccessPolicy(ownerFacts, tree), true))
        assertEquals(CommandVerdict.Refused(CommandRefusalReason.AgentGrantNeedsRole), authorizeAgentGrant(command, AccessPolicy(guestFacts, tree), true), "no role for anyone else there")
        val viewer = owner(WorkspaceRole.Viewer)
        assertEquals(CommandVerdict.Refused(CommandRefusalReason.AgentAboveOwner), authorizeAgentGrant(command, AccessPolicy(viewer, tree), true))
        assertEquals(CommandVerdict.Allowed, authorizeAgentGrant(AccessCommand.SetAgentGrant(agentId, AccessLevel.View), AccessPolicy(viewer, tree), true))
        assertEquals(CommandVerdict.Refused(CommandRefusalReason.MayNotAddAgents), authorizeAgentGrant(command, AccessPolicy(owner(WorkspaceRole.Editor), tree), false))
        assertEquals(CommandVerdict.Allowed, authorizeAgentGrant(AccessCommand.SetAgentGrant(agentId, null), AccessPolicy(owner(), tree), false), "removing: always")
    }

    @Test
    fun theStateAppliesAndRemovesAgentGrants() {
        var access = AccessState.EMPTY
        access = access.applying(AccessCommand.SetEntry(projects, agent, AccessLevel.Edit))
        access = access.applying(AccessCommand.SetEntry(plan, otherAgent, AccessLevel.View))
        access = access.applying(AccessCommand.SetAgentGrant(agentId, AccessLevel.Full))
        assertEquals(AccessLevel.Edit, access.agentGrants[agentId], "clamped")
        access = access.applying(AccessCommand.RemoveAgentAccess(agentId))
        assertTrue(agentId !in access.agentGrants)
        assertEquals(mapOf(plan to mapOf<Subject, AccessLevel>(otherAgent to AccessLevel.View)), access.entries, "the other agent keeps its entry")
        assertEquals(AccessState.EMPTY.copy(entries = access.entries), access.applying(AccessCommand.SetAgentGrant(agentId, null)))
    }

    /** Over random trees: never above the owner, never Full, [resolveAll] equals [resolveAccess], the Agents row caps. */
    @Test
    fun randomTreesKeepTheOwnerCap() {
        val random = Random(94)
        repeat(300) { round ->
            var tree = randomAccessTree(random, maxPages = 25, corrupt = round % 7 == 0, descriptions = round % 3 == 0)
            val pages = tree.pageIds().toList()
            repeat(random.nextInt(0, 8)) {
                val subject = if (random.nextBoolean()) agent else Subject.Agents
                tree = tree.withEntry(pages[random.nextInt(pages.size)], subject, AccessLevel.entries[random.nextInt(AccessLevel.entries.size)])
            }
            val ownerFacts = randomPrincipal(random)
            val grant = if (random.nextBoolean()) null else AccessLevel.entries[random.nextInt(AccessLevel.entries.size)]
            val facts = agentPrincipalFacts(agentId, anaId, ownerFacts, grant, ownerFacts.settings)
            val all = resolveAll(facts, tree)
            val ownerAll = resolveAll(ownerFacts, tree)
            // Explicit access only: without an entry of its own or a workspace grant, an agent sees nothing at all.
            val explicit = grant != null && grant > AccessLevel.None || pages.any { agent in tree.entries(it) && tree.entries(it)[agent]!! > AccessLevel.None }
            if (!explicit) assertTrue(all.visiblePages.isEmpty(), "round $round: nothing granted, nothing seen")
            for (pageId in pages) {
                val level = resolveAccess(facts, pageId, tree)
                assertEquals(level, all.levelOf(pageId), "round $round page $pageId: resolveAll = resolveAccess")
                assertTrue(level <= ownerAll.levelOf(pageId), "round $round page $pageId: never above the owner")
                assertTrue(level <= AccessLevel.Edit, "never Full")
                val cap = agentsRowOf(pageId, tree)?.level
                if (cap != null && tree.descriptionOf(pageId) == null) assertTrue(level <= cap, "round $round: the Agents row caps")
            }
        }
    }
}
