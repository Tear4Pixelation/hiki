package io.hiki.core.access

import io.hiki.core.model.PageId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Page-level "May add agents" (docs/accounts.md 17, decided 2026-11-30): a person's or group's page share may carry the
 * flag; it counts on the page and below like the entry itself (the nearest entry decides), on top of the workspace-level
 * permission. A block, the page's Agents row and the owner cap still win; links never hold it.
 */
class PageAgentFlagTest {
    private val guestId = UserId("guest")
    private val guest = Subject.User(guestId)
    private val group = AccessFixtures.group
    private val agent = Subject.Agent(AgentId("agent-g"))
    private val projects = AccessFixtures.page(1)
    private val plan = AccessFixtures.page(2)
    private val secret = AccessFixtures.page(3)
    private val other = AccessFixtures.page(4)

    private fun tree(entries: Map<PageId, Map<Subject, AccessLevel>>, flags: Map<PageId, Set<Subject>>) = FixtureAccessTree(
        parents = mapOf(projects to null, plan to projects, secret to plan, other to null),
        entryMap = entries,
        agentFlags = flags,
    )

    /** A guest: no role, their own subject and the groups they're in. */
    private fun guestFacts(vararg extra: Subject) = PrincipalFacts(setOf<Subject>(guest) + extra, workspaceRole = null)

    private fun addAgent(facts: PrincipalFacts, tree: AccessTree, page: PageId, level: AccessLevel = AccessLevel.View, workspaceFlag: Boolean = false) =
        authorizeAgentGrant(AccessCommand.SetEntry(page, agent, level), AccessPolicy(facts, tree), workspaceFlag)

    @Test
    fun aGuestWithTheFlagOnAShareAddsTheirAgentThereAndBelow() {
        val tree = tree(mapOf(projects to mapOf(guest to AccessLevel.Edit)), mapOf(projects to setOf(guest)))
        val facts = guestFacts()
        assertTrue(mayAddAgentsOnPage(facts, projects, tree))
        assertTrue(mayAddAgentsOnPage(facts, secret, tree), "inherited down the subtree like the grant")
        assertEquals(CommandVerdict.Allowed, addAgent(facts, tree, projects, AccessLevel.Edit))
        assertEquals(CommandVerdict.Allowed, addAgent(facts, tree, secret))
        assertFalse(mayAddAgentsOnPage(facts, other, tree), "not on pages without the flagged share")

        // Without the flag: refused as before (no workspace-level permission either).
        val plain = tree(mapOf(projects to mapOf(guest to AccessLevel.Edit)), emptyMap())
        assertEquals(CommandVerdict.Refused(CommandRefusalReason.MayNotAddAgents), addAgent(facts, plain, projects))
        assertEquals(CommandVerdict.Allowed, addAgent(facts, plain, projects, workspaceFlag = true), "the workspace-level flag still works")
    }

    @Test
    fun theNearestEntryDecidesAndARestrictionEndsIt() {
        // Plan has its own entry for the guest without the flag: it doesn't count there (nor below).
        val overridden = tree(
            mapOf(projects to mapOf(guest to AccessLevel.Edit), plan to mapOf(guest to AccessLevel.View)),
            mapOf(projects to setOf(guest)),
        )
        val facts = guestFacts()
        assertTrue(mayAddAgentsOnPage(facts, projects, overridden))
        assertFalse(mayAddAgentsOnPage(facts, plan, overridden))
        assertFalse(mayAddAgentsOnPage(facts, secret, overridden))
        // An explicit No access on Secret: nothing there (the page is hidden anyway).
        val restricted = tree(
            mapOf(projects to mapOf(guest to AccessLevel.Edit), secret to mapOf(guest to AccessLevel.None)),
            mapOf(projects to setOf(guest), secret to setOf(guest)),
        )
        assertFalse(mayAddAgentsOnPage(facts, secret, restricted), "a None entry never carries it")
        assertEquals(CommandVerdict.Refused(CommandRefusalReason.NotVisible), addAgent(facts, restricted, secret))
    }

    @Test
    fun aGroupsFlagCountsForItsMembers() {
        val tree = tree(mapOf(projects to mapOf(group to AccessLevel.View)), mapOf(projects to setOf(group)))
        assertTrue(mayAddAgentsOnPage(guestFacts(group), plan, tree))
        assertFalse(mayAddAgentsOnPage(guestFacts(), plan, tree), "not in the group")
        assertEquals(CommandVerdict.Allowed, addAgent(guestFacts(group), tree, plan))
        assertEquals(CommandVerdict.Refused(CommandRefusalReason.AgentAboveOwner), addAgent(guestFacts(group), tree, plan, AccessLevel.Edit), "never above the owner")
    }

    @Test
    fun theAgentsRowABlockAndLinksStillWin() {
        val tree = tree(
            mapOf(projects to mapOf(guest to AccessLevel.Edit, AccessFixtures.link to AccessLevel.Edit), plan to mapOf(Subject.Agents to AccessLevel.None)),
            mapOf(projects to setOf(guest, AccessFixtures.link)),
        )
        assertEquals(CommandVerdict.Refused(CommandRefusalReason.AgentsOffHere), addAgent(guestFacts(), tree, plan))
        val blocked = guestFacts().copy(blocked = BlockedBy.Workspace)
        assertFalse(mayAddAgentsOnPage(blocked, projects, tree), "a block beats it")
        // A link holder: even a (corrupt) flag on a link entry never counts.
        val holder = PrincipalFacts(setOf(AccessFixtures.link), workspaceRole = null)
        assertFalse(mayAddAgentsOnPage(holder, projects, tree))
        // An agent principal never "may add agents".
        val agentFacts = agentPrincipalFacts(AgentId("agent-g"), guestId, guestFacts(), null, WorkspaceSettings())
        assertFalse(mayAddAgentsOnPage(agentFacts, projects, tree))
        // Agents allowed off in the workspace: refused.
        val off = guestFacts().copy(settings = WorkspaceSettings(agentsAllowed = false))
        assertEquals(CommandVerdict.Refused(CommandRefusalReason.MayNotAddAgents), addAgent(off, tree, projects))
    }

    @Test
    fun theWorkspaceLevelGrantNeverComesFromAPageFlag() {
        val tree = tree(mapOf(projects to mapOf(guest to AccessLevel.Edit)), mapOf(projects to setOf(guest)))
        val verdict = authorizeAgentGrant(AccessCommand.SetAgentGrant(AgentId("agent-g"), AccessLevel.View), AccessPolicy(guestFacts(), tree), false)
        assertEquals(CommandVerdict.Refused(CommandRefusalReason.MayNotAddAgents), verdict)
    }

    @Test
    fun theFlagGoesWithTheEntryInTheAccessState() {
        var access = AccessState.EMPTY
        access = access.applying(AccessCommand.SetEntry(projects, guest, AccessLevel.View, mayAddAgents = true))
        assertTrue(access.mayAddAgentsOf(projects, guest))
        // A level change without the flag keeps it; false takes it back; true again sets it.
        access = access.applying(AccessCommand.SetEntry(projects, guest, AccessLevel.Edit))
        assertTrue(access.mayAddAgentsOf(projects, guest), "kept on a level change")
        access = access.applying(AccessCommand.SetEntry(projects, guest, AccessLevel.Edit, mayAddAgents = false))
        assertFalse(access.mayAddAgentsOf(projects, guest))
        access = access.applying(AccessCommand.SetEntry(projects, guest, AccessLevel.Edit, mayAddAgents = true))
        // No access, removal, and removing the person drop it.
        assertFalse(access.applying(AccessCommand.SetEntry(projects, guest, AccessLevel.None)).mayAddAgentsOf(projects, guest))
        assertFalse(access.applying(AccessCommand.SetEntry(projects, guest, null)).mayAddAgentsOf(projects, guest))
        assertFalse(access.applying(AccessCommand.RemoveUserAccess(guestId)).mayAddAgentsOf(projects, guest))
        assertTrue(access.applying(AccessCommand.RemoveMember(guestId)).mayAddAgentsOf(projects, guest), "page entries stay when removed as a member")
        assertTrue(access.purging(listOf(projects)).pageAgentAdders.isEmpty(), "purged with the page")
        // Links and the members rows never hold it, even if a command says so.
        val linked = access.applying(AccessCommand.SetEntry(projects, AccessFixtures.link, AccessLevel.View, mayAddAgents = true))
        assertFalse(linked.mayAddAgentsOf(projects, AccessFixtures.link))
        // The state's tree, effective entries and the overlay agree.
        val state = AccessState.of(listOf(AccessEntry(projects, guest, AccessLevel.Edit, mayAddAgents = true)))
        assertEquals(access.pageAgentAdders, state.pageAgentAdders)
        val fixture = tree(state.entries, state.pageAgentAdders)
        assertTrue(effectiveEntries(secret, fixture).single { it.subject == guest }.mayAddAgents)
        val overlay = CommandOverlayTree(fixture, AccessCommand.SetEntry(plan, guest, AccessLevel.View))
        assertFalse(overlay.mayAddAgentsOf(plan, guest), "a new own entry without the flag")
        assertFalse(mayAddAgentsOnPage(guestFacts(), secret, overlay))
    }

    @Test
    fun settingTheFlagNeedsTheShareRightAndAPersonOrGroup() {
        val tree = tree(
            mapOf(projects to mapOf(AccessFixtures.ana to AccessLevel.Full, AccessFixtures.ben to AccessLevel.Edit, guest to AccessLevel.View)),
            emptyMap(),
        )
        val ana = AccessPolicy(PrincipalFacts(setOf(AccessFixtures.ana), null), tree)
        val ben = AccessPolicy(PrincipalFacts(setOf(AccessFixtures.ben), null), tree)
        val admin = AccessPolicy(PrincipalFacts(setOf(Subject.User(UserId("admin")), Subject.WorkspaceMembers), WorkspaceRole.Admin), tree)
        val flagGuest = AccessCommand.SetEntry(projects, guest, AccessLevel.View, mayAddAgents = true)
        assertEquals(CommandVerdict.Allowed, ana.authorize(flagGuest), "Full on the page")
        assertEquals(CommandVerdict.Allowed, admin.authorize(flagGuest), "a workspace Admin")
        assertEquals(CommandVerdict.Refused(CommandRefusalReason.NeedsFullAccess), ben.authorize(flagGuest))
        assertEquals(CommandVerdict.Allowed, ana.authorize(AccessCommand.SetEntry(projects, group, AccessLevel.View, mayAddAgents = true)))
        for (subject in listOf(AccessFixtures.link, Subject.WorkspaceMembers, AccessFixtures.org, Subject.Agents)) {
            assertEquals(
                CommandVerdict.Refused(CommandRefusalReason.NotAnAgentSubject),
                ana.authorize(AccessCommand.SetEntry(projects, subject, AccessLevel.View, mayAddAgents = true)),
                "$subject",
            )
        }
    }
}
