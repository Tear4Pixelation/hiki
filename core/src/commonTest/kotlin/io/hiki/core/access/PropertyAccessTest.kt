package io.hiki.core.access

import io.hiki.core.access.AccessFixtures.ana
import io.hiki.core.access.AccessFixtures.link
import io.hiki.core.access.AccessFixtures.org
import io.hiki.core.access.AccessFixtures.page
import io.hiki.core.operations.Need
import io.hiki.core.sync.FeedScope
import io.hiki.core.sync.ScopeLevel
import io.hiki.core.sync.feedVisibility
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** docs/accounts.md A16 "Property access per share" (decided by the user 2026-11-21). */
class PropertyAccessTest {
    private val root = page(1)
    private val child = page(2)
    private val tree = FixtureAccessTree(mapOf(root to null, child to root))

    private fun treeWith(subject: Subject, level: AccessLevel, stored: PropertyAccess?): FixtureAccessTree =
        tree.copy(
            entryMap = mapOf(root to mapOf(subject to level)),
            propertyAccessMap = if (stored == null) emptyMap() else mapOf(root to mapOf(subject to stored)),
        )

    /** The principal kinds of the table: who holds which subject. */
    private enum class Kind(val subject: Subject, val facts: PrincipalFacts, val default: PropertyAccess) {
        Guest(ana, AccessFixtures.guest(ana), PropertyAccess.Read),
        OrgMemberOutside(ana, AccessFixtures.guest(ana, org), PropertyAccess.Edit),
        // A Members link (its audience's default is Read; the server fills it into the facts).
        LinkHolder(link, AccessFixtures.guest(link).copy(linkPropertyDefaults = mapOf(link.linkId to PropertyAccess.Read)), PropertyAccess.Read),
        EveryoneInOrg(org, AccessFixtures.guest(org), PropertyAccess.Edit),
    }

    @Test
    fun policyTableForEveryKindLevelAndStoredValue() {
        for (kind in Kind.entries) {
            for (level in listOf(AccessLevel.View, AccessLevel.Comment, AccessLevel.Edit, AccessLevel.Full)) {
                if (kind == Kind.LinkHolder && level == AccessLevel.Full) continue // links can't carry Full
                for (stored in listOf(null, PropertyAccess.Hidden, PropertyAccess.Read, PropertyAccess.Edit)) {
                    val chosen = stored ?: kind.default
                    val expected = when (level) {
                        AccessLevel.Full -> PropertyAccess.Edit
                        AccessLevel.Edit -> chosen
                        else -> minOf(chosen, PropertyAccess.Read)
                    }
                    val policy = AccessPolicy(kind.facts, treeWith(kind.subject, level, stored))
                    val label = "$kind $level $stored"
                    for (pageId in listOf(root, child)) { // the child inherits the entry and its property access
                        assertEquals(expected, policy.propertyAccess(pageId), label)
                        assertEquals(expected >= PropertyAccess.Read, policy.canViewPropertyValues(pageId), label)
                        assertEquals(level >= AccessLevel.Edit && expected == PropertyAccess.Edit, policy.canEditPropertyValues(pageId), label)
                        assertFalse(policy.canEditPageTypes(pageId), "$label: never types or own properties")
                        val capabilities = policy.capabilitiesOn(pageId)
                        assertEquals(expected, capabilities.propertyAccess, label)
                        assertFalse(capabilities.editPageTypes, label)
                    }
                    assertEquals(
                        if (level >= AccessLevel.Edit && expected == PropertyAccess.Edit) NeedVerdict.Met else NeedVerdict.Unmet(Refusal.ReadOnly),
                        policy.check(Need.PageValues(root)),
                        label,
                    )
                    assertEquals(NeedVerdict.Unmet(Refusal.ReadOnly), policy.check(Need.PageShape(root)), label)
                }
            }
        }
    }

    @Test
    fun membersAreNeverLimited() {
        for (role in listOf(WorkspaceRole.Editor, WorkspaceRole.Viewer)) {
            val policy = AccessPolicy(AccessFixtures.member(role), treeWith(ana, AccessLevel.Edit, PropertyAccess.Hidden))
            val edits = true // the member's own Edit entry
            assertEquals(PropertyAccess.Edit, policy.propertyAccess(root), "$role")
            assertEquals(edits, policy.canEditPropertyValues(root))
            assertTrue(policy.canEditPageTypes(root), "$role with Edit changes types")
        }
        val viewer = AccessPolicy(AccessFixtures.member(WorkspaceRole.Viewer), tree)
        assertEquals(PropertyAccess.Read, viewer.propertyAccess(root))
        assertFalse(viewer.canEditPageTypes(root))
    }

    @Test
    fun hiddenPagesAndUnknownPrincipalsAreHidden() {
        val policy = AccessPolicy(AccessFixtures.guest(ana), tree)
        assertEquals(PropertyAccess.Hidden, policy.propertyAccess(root))
        assertEquals(NeedVerdict.Unmet(Refusal.NotFound), policy.check(Need.PageValues(root)))
        assertEquals(NeedVerdict.Unmet(Refusal.NotFound), policy.check(Need.PageShape(root)))
    }

    @Test
    fun aChangedHereEntryCarriesItsOwnPropertyAccess() {
        val overridden = tree.copy(
            entryMap = mapOf(root to mapOf(ana to AccessLevel.Edit), child to mapOf(ana to AccessLevel.Edit)),
            propertyAccessMap = mapOf(root to mapOf(ana to PropertyAccess.Hidden)),
        )
        val policy = AccessPolicy(AccessFixtures.guest(ana), overridden)
        assertEquals(PropertyAccess.Hidden, policy.propertyAccess(root))
        assertEquals(PropertyAccess.Read, policy.propertyAccess(child), "the override stores none: the guest default")
    }

    @Test
    fun theHighestSubjectWins() {
        val both = tree.copy(
            entryMap = mapOf(root to mapOf(ana to AccessLevel.Edit, link to AccessLevel.View)),
            propertyAccessMap = mapOf(root to mapOf(ana to PropertyAccess.Hidden)),
        )
        val policy = AccessPolicy(AccessFixtures.guest(ana, link).copy(linkPropertyDefaults = mapOf(link.linkId to PropertyAccess.Read)), both)
        assertEquals(AccessLevel.Edit, policy.level(root))
        assertEquals(PropertyAccess.Read, policy.propertyAccess(root), "the link's Read beats the person's Hidden")
        assertFalse(policy.canEditPropertyValues(root))
    }

    /** Decided by the user 2026-11-21: a link without a stored value gives its audience's default, never Edit. */
    @Test
    fun linkDefaultsFollowTheAudience() {
        val audiences = io.hiki.core.accounts.LinkAudiences
        assertEquals(PropertyAccess.Hidden, defaultLinkPropertyAccess(audiences.ANYONE))
        assertEquals(PropertyAccess.Hidden, defaultLinkPropertyAccess(audiences.SIGNED_IN))
        assertEquals(PropertyAccess.Read, defaultLinkPropertyAccess(audiences.ORG_MEMBERS))
        assertEquals(PropertyAccess.Read, defaultLinkPropertyAccess(audiences.ADMINS))
        assertEquals(PropertyAccess.Hidden, defaultLinkPropertyAccess(null))

        val linkId = link.linkId
        fun holder(audience: String) = AccessFixtures.guest(link).copy(linkPropertyDefaults = mapOf(linkId to defaultLinkPropertyAccess(audience)))
        val unset = treeWith(link, AccessLevel.Edit, stored = null)
        assertEquals(PropertyAccess.Hidden, AccessPolicy(holder(audiences.ANYONE), unset).propertyAccess(root))
        assertEquals(PropertyAccess.Read, AccessPolicy(holder(audiences.ORG_MEMBERS), unset).propertyAccess(child), "inherited with the entry")
        // A stored value beats the audience's default.
        val stored = treeWith(link, AccessLevel.Edit, stored = PropertyAccess.Edit)
        assertEquals(PropertyAccess.Edit, AccessPolicy(holder(audiences.ANYONE), stored).propertyAccess(root))
        // Facts without the link's default (a path that forgot to fill it): fails closed, Hidden.
        assertEquals(PropertyAccess.Hidden, AccessPolicy(AccessFixtures.guest(link), unset).propertyAccess(root))
    }

    @Test
    fun agentsAreCappedAtTheirOwnersPropertyAccess() {
        val agent = AgentId("agent-1")
        val shared = tree.copy(
            entryMap = mapOf(root to mapOf(ana to AccessLevel.Edit, Subject.Agent(agent) to AccessLevel.Edit)),
            propertyAccessMap = mapOf(root to mapOf(ana to PropertyAccess.Hidden)),
        )
        val ofGuest = AccessPolicy(agentPrincipalFacts(agent, UserId("ana"), AccessFixtures.guest(ana), null, WorkspaceSettings()), shared)
        assertEquals(AccessLevel.Edit, ofGuest.level(root))
        assertEquals(PropertyAccess.Hidden, ofGuest.propertyAccess(root))
        assertFalse(ofGuest.canEditPageTypes(root))
        val readable = shared.copy(propertyAccessMap = mapOf(root to mapOf(ana to PropertyAccess.Read)))
        val reading = AccessPolicy(agentPrincipalFacts(agent, UserId("ana"), AccessFixtures.guest(ana), null, WorkspaceSettings()), readable)
        assertTrue(reading.canViewPropertyValues(root))
        assertFalse(reading.canEditPropertyValues(root))
        val ofMember = AccessPolicy(agentPrincipalFacts(agent, UserId("ana"), AccessFixtures.member(WorkspaceRole.Editor), null, WorkspaceSettings()), shared)
        assertTrue(ofMember.canEditPropertyValues(root))
        assertTrue(ofMember.canEditPageTypes(root))
    }

    @Test
    fun theFeedSendsValuesOnlyWithReadOrEdit() {
        val hidden = feedVisibility(AccessFixtures.guest(ana), treeWith(ana, AccessLevel.Edit, PropertyAccess.Hidden))
        assertTrue(hidden.admits(FeedScope.page(root)))
        assertFalse(hidden.admits(FeedScope.pageValues(root)))
        assertFalse(hidden.admits(FeedScope.pageValues(child)))
        val read = feedVisibility(AccessFixtures.guest(ana), treeWith(ana, AccessLevel.Edit, PropertyAccess.Read))
        assertEquals(ScopeLevel.View, read.levels[FeedScope.pageValues(root)])
        val edit = feedVisibility(AccessFixtures.guest(ana), treeWith(ana, AccessLevel.Edit, PropertyAccess.Edit))
        assertEquals(ScopeLevel.Edit, edit.levels[FeedScope.pageValues(child)])
        val member = feedVisibility(AccessFixtures.member(WorkspaceRole.Viewer), tree)
        assertEquals(ScopeLevel.View, member.levels[FeedScope.pageValues(root)])
    }

    @Test
    fun theStateStoresAndRemovesPropertyAccessWithTheEntry() {
        var state = AccessState.EMPTY.applying(AccessCommand.SetEntry(root, ana, AccessLevel.View, PropertyAccess.Hidden))
        assertEquals(PropertyAccess.Hidden, state.propertyAccessOf(root, ana))
        state = state.applying(AccessCommand.SetEntry(root, ana, AccessLevel.Edit))
        assertNull(state.propertyAccessOf(root, ana), "no value sent: the default")
        state = state.applying(AccessCommand.SetEntry(root, ana, AccessLevel.Edit, PropertyAccess.Read))
        state = state.applying(AccessCommand.SetEntry(root, ana, null, PropertyAccess.Read))
        assertNull(state.propertyAccessOf(root, ana), "Restore removes both")
        state = state.applying(AccessCommand.SetEntry(root, Subject.WorkspaceMembers, AccessLevel.View, PropertyAccess.Hidden))
        assertNull(state.propertyAccessOf(root, Subject.WorkspaceMembers), "caps carry none")
        state = state.applying(AccessCommand.SetEntry(root, ana, AccessLevel.Edit, PropertyAccess.Read)).applying(AccessCommand.RemoveUserAccess(UserId("ana")))
        assertNull(state.propertyAccessOf(root, ana))
    }

    @Test
    fun aWhatIfOverlaySeesTheCommandsPropertyAccess() {
        val base = treeWith(ana, AccessLevel.Edit, null)
        val overlay = CommandOverlayTree(base, AccessCommand.SetEntry(root, ana, AccessLevel.Edit, PropertyAccess.Hidden))
        assertEquals(PropertyAccess.Hidden, AccessPolicy(AccessFixtures.guest(ana), overlay).propertyAccess(child))
        assertEquals(PropertyAccess.Hidden, effectiveEntries(child, overlay).single().propertyAccess)
    }

    @Test
    fun resolutionAgreesWithTheNaiveOracle() {
        val stored = listOf(null, PropertyAccess.Hidden, PropertyAccess.Read, PropertyAccess.Edit)
        for (seed in 0 until 200) {
            val random = Random(seed)
            val base = randomAccessTree(random, maxPages = 40, descriptions = true)
            val values = base.entryMap.mapValues { (_, entries) ->
                entries.keys.mapNotNull { subject -> stored.random(random)?.let { subject to it } }.toMap()
            }.filterValues { it.isNotEmpty() }
            val tree = base.copy(propertyAccessMap = values)
            repeat(4) {
                val facts = randomPrincipal(random)
                val policy = AccessPolicy(facts, tree)
                for (pageId in tree.pageIds()) {
                    val expected = NaiveAccess.propertyAccess(facts, pageId, tree)
                    assertEquals(expected, policy.propertyAccess(pageId), "seed $seed $facts $pageId")
                    assertEquals(expected, resolvePropertyAccess(facts, pageId, tree), "seed $seed pointwise $pageId")
                }
            }
        }
    }
}
