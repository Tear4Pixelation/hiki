package io.hiki.core.move

import io.hiki.core.access.AccessEntry
import io.hiki.core.access.AccessFixtures
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.AccessPolicy
import io.hiki.core.access.AgentId
import io.hiki.core.access.FixtureAccessTree
import io.hiki.core.access.GroupId
import io.hiki.core.access.PrincipalFacts
import io.hiki.core.access.Subject
import io.hiki.core.access.UserId
import io.hiki.core.access.WorkspaceRole
import io.hiki.core.access.WorkspaceSettings
import io.hiki.core.access.agentPrincipalFacts
import io.hiki.core.access.resolveAgentAccess
import io.hiki.core.accounts.MoveAgentReasons
import io.hiki.core.accounts.MoveConflictKinds
import io.hiki.core.accounts.MoveResolutions
import io.hiki.core.accounts.TypeChoices
import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.TypeDefinition
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValueType
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.properties.TemplateBundle
import io.hiki.core.properties.TemplateType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The pure move planners (docs/move-across-workspaces.md §3.1, §4; decisions of 2026-11-24). */
class MovePlanningTest {
    private val jan = UserId("jan")
    private val ana = UserId("ana")
    private val anasAgent = AgentId("agent-ana")
    private val family = GroupId("family")
    private val destination = AccessFixtures.page(1)
    private val moved = AccessFixtures.page(10)
    private val child = AccessFixtures.page(11)

    private fun target(settings: WorkspaceSettings = WorkspaceSettings()) = FixtureAccessTree(parents = mapOf(destination to null)) to settings

    private fun member(user: UserId, role: WorkspaceRole, settings: WorkspaceSettings) =
        PrincipalFacts(setOf(Subject.User(user), Subject.WorkspaceMembers), role, settings)

    private fun facts(
        settings: WorkspaceSettings,
        mayAddAgents: Boolean = true,
        groupUsable: Boolean = true,
        members: List<UserId>? = null,
        guests: Set<UserId> = emptySet(),
    ) = MoveTargetFacts(
        personal = false,
        userAllowed = { it !in guests },
        groupUsable = { groupUsable },
        groupMembers = { members },
        linkAllowed = { true },
        agentOwner = { if (it == anasAgent) ana else null },
        ownerFacts = { member(it, WorkspaceRole.Editor, settings) },
        ownerMayAddAgents = { mayAddAgents },
    )

    private val placed = listOf(PlacedPage(moved, destination), PlacedPage(child, moved))

    @Test
    fun sharesAndAgentsComeAlongWhenTheMoverCouldSetThemByHand() {
        val (tree, settings) = target()
        val entries = listOf(AccessEntry(moved, Subject.User(ana), AccessLevel.Edit), AccessEntry(child, Subject.Agent(anasAgent), AccessLevel.View))
        val plan = planMoveAccess(tree, placed, entries, member(jan, WorkspaceRole.Editor, settings), facts(settings))
        assertTrue(plan.conflicts.isEmpty(), "${plan.conflicts}")
        assertEquals(listOf(Subject.User(ana)), plan.carried.map { it.subject })
        assertEquals(listOf(Subject.Agent(anasAgent)), plan.agents.map { it.subject })
    }

    @Test
    fun anEditorWhoMayNotShareGetsConflictsAndRemovingThemIsTheOnlyWayOn() {
        val (tree, settings) = target(WorkspaceSettings(editorsMayShare = false))
        val entries = listOf(AccessEntry(moved, Subject.User(ana), AccessLevel.Edit), AccessEntry(moved, Subject.WorkspaceMembers, AccessLevel.View))
        val mover = member(jan, WorkspaceRole.Editor, settings)
        val plan = planMoveAccess(tree, placed, entries, mover, facts(settings))
        assertEquals(setOf(MoveConflictKinds.CANNOT_SHARE, MoveConflictKinds.MEMBERS_CAP), plan.conflicts.map { it.kind }.toSet())
        assertTrue(plan.carried.isEmpty())
        val resolved = planMoveAccess(tree, placed, entries, mover, facts(settings), plan.conflicts.associate { it.subject to MoveResolutions.REMOVE })
        assertTrue(!resolved.unresolved && resolved.carried.isEmpty())
        assertEquals(2, resolved.removed.size)
    }

    /** Decision 4: with "Agents allowed" off, no agent comes along, and no agent resolves to anything there either. */
    @Test
    fun agentsCantComeIntoAWorkspaceThatDoesntAllowThem() {
        val (tree, settings) = target(WorkspaceSettings(agentsAllowed = false))
        val entries = listOf(AccessEntry(moved, Subject.Agent(anasAgent), AccessLevel.Edit))
        val plan = planMoveAccess(tree, placed, entries, member(jan, WorkspaceRole.Admin, settings), facts(settings))
        assertEquals(MoveAgentReasons.AGENTS_OFF, plan.conflicts.single().reason)
        assertTrue(plan.agents.isEmpty())

        val withEntry = tree.withParent(moved, destination).withEntry(moved, Subject.Agent(anasAgent), AccessLevel.Edit)
        val owner = member(ana, WorkspaceRole.Admin, settings)
        val agent = agentPrincipalFacts(anasAgent, ana, owner, AccessLevel.Edit, settings)
        assertEquals(AccessLevel.None, resolveAgentAccess(agent, agent.agent!!, moved, withEntry), "the cap beats every page entry")
        assertEquals(AccessLevel.None, AccessPolicy(agent, withEntry).level(destination))
    }

    @Test
    fun anAgentWhoseOwnerMayNotAddAgentsThereIsAConflict() {
        val (tree, settings) = target()
        val entries = listOf(AccessEntry(moved, Subject.Agent(anasAgent), AccessLevel.Edit))
        val plan = planMoveAccess(tree, placed, entries, member(jan, WorkspaceRole.Admin, settings), facts(settings, mayAddAgents = false))
        assertEquals(MoveAgentReasons.OWNER_MAY_NOT_ADD, plan.conflicts.single().reason)
    }

    /** Decision 5: a group that doesn't exist there is shared with each member; any member who can't be: Remove only. */
    @Test
    fun aWorkspaceGroupIsSharedWithEachPersonOrRemoved() {
        val (tree, settings) = target()
        val entries = listOf(AccessEntry(moved, Subject.Group(family), AccessLevel.View))
        val mover = member(jan, WorkspaceRole.Admin, settings)
        val first = planMoveAccess(tree, placed, entries, mover, facts(settings, groupUsable = false, members = listOf(ana)))
        assertEquals(listOf(MoveResolutions.SHARE_WITH_EACH, MoveResolutions.REMOVE), first.conflicts.single().resolutions)
        val shared = planMoveAccess(tree, placed, entries, mover, facts(settings, groupUsable = false, members = listOf(ana)), mapOf(Subject.Group(family) to MoveResolutions.SHARE_WITH_EACH))
        assertEquals(listOf(Subject.User(ana)), shared.carried.map { it.subject })
        val guestInside = planMoveAccess(tree, placed, entries, mover, facts(settings, groupUsable = false, members = listOf(ana), guests = setOf(ana)))
        assertEquals(listOf(MoveResolutions.REMOVE), guestInside.conflicts.single().resolutions)
    }

    /** Carrying = setting: the plan never carries an entry the mover's own policy would refuse, whatever the order. */
    @Test
    fun theMoversOwnRestrictionComesLastSoItCantBlockTheRest() {
        val (tree, settings) = target()
        val entries = listOf(AccessEntry(moved, Subject.WorkspaceMembers, AccessLevel.None), AccessEntry(moved, Subject.User(ana), AccessLevel.View))
        val plan = planMoveAccess(tree, placed, entries, member(jan, WorkspaceRole.Editor, settings), facts(settings))
        assertTrue(plan.conflicts.isEmpty(), "${plan.conflicts}")
        assertEquals(listOf(Subject.User(ana), Subject.WorkspaceMembers), plan.carried.map { it.subject })
    }

    @Test
    fun typesUseTheirsWhenEverythingMatchesElseBringACopyElseKeepTheValues() {
        val book = TypeId("00000000-0000-7000-9000-000000000001")
        val theirBook = TypeId("00000000-0000-7000-9000-000000000002")
        val author = PropertyId("00000000-0000-7000-b000-000000000001")
        val rating = PropertyId("00000000-0000-7000-b000-000000000002")
        fun property(id: PropertyId, type: TypeId, name: String, valueType: ValueType) = PropertyDefinition(id, type, name, valueType, position = FractionalIndex("a0"))
        val source = TemplateBundle(types = listOf(TemplateType(TypeDefinition(book, "Book"), listOf(property(author, book, "Author", ValueType.Text), property(rating, book, "Rating", ValueType.Number)))))
        val theirs = TemplateType(TypeDefinition(theirBook, "book"), listOf(property(PropertyId("00000000-0000-7000-b000-000000000003"), theirBook, "author", ValueType.Text)))

        val matching = planTypeResolution(source, setOf(author), emptySet(), listOf(theirs), setOf(theirBook), mayEditSchema = false).single()
        assertEquals(TypeChoices.USE_THEIRS, matching.choice)
        val partial = planTypeResolution(source, setOf(author, rating), emptySet(), listOf(theirs), setOf(theirBook), mayEditSchema = true).single()
        assertEquals(TypeChoices.BRING_COPY, partial.choice)
        assertEquals(listOf("Rating"), partial.unmatched)
        val noRights = planTypeResolution(source, setOf(author, rating), emptySet(), listOf(theirs), setOf(theirBook), mayEditSchema = false).single()
        assertEquals(TypeChoices.KEEP_AS_PROPERTIES, noRights.choice)
        assertTrue(noRights.options[TypeChoices.BRING_COPY] != null, "bringing a copy is disabled with its reason")
        // A copy keeps the type's own ids ("Book 2" next to their "book").
        val (changes, names) = planBroughtTypes(source, listOf(partial), setOf("book"))
        assertEquals(mapOf(book to "Book 2"), names)
        assertTrue(changes.isNotEmpty())
    }

    @Test
    fun linksToRenumberedPagesAreRewritten() {
        val old = PageId("00000000-0000-7000-8000-000000000abc")
        val new = PageId("00000000-0000-7000-8000-000000000def")
        assertEquals("[A](hiki:page/${new.value}) and [B](hiki:page/${child.value})", rewriteLinks("[A](hiki:page/${old.value}) and [B](hiki:page/${child.value})", mapOf(old to new)))
    }
}
