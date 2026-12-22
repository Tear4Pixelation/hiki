package io.hiki.core.access

import io.hiki.core.model.PageId
import io.hiki.core.sync.FeedScope
import io.hiki.core.sync.feedVisibility
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * docs/accounts.md §7a GR5 and GR3 ("Hiding becomes a way to gain something"): the hidden set is only ever
 * **subtracted** from a principal's scopes. Property: `feed(hidden) ⊆ feed(∅)` with the same level on every kept scope,
 * for random trees, principals and hidden sets (any pages, visible or not); unhiding gives back exactly
 * `feed(∅) \ feed(hidden)`. Mutation 7 (the hidden set added instead of subtracted) fails the first test.
 */
class HiddenFeedTest {
    @Test
    fun aHiddenSetIsOnlyEverSubtracted() {
        for (seed in 0 until 3_000) {
            val random = Random(seed)
            val tree = randomAccessTree(random, maxPages = if (seed % 100 == 0) 200 else 30, corrupt = seed % 9 == 0, descriptions = seed % 3 == 0)
            val facts = randomPrincipal(random)
            val pages = tree.pageIds().toList()
            val hidden = pages.filter { random.nextInt(4) == 0 }.toSet()
            val all = feedVisibility(facts, tree)
            val narrowed = feedVisibility(facts, tree, hidden)
            for ((scope, level) in narrowed.levels) {
                assertEquals(level, all.levels[scope], "seed $seed: $scope is in feed(hidden) but not in feed(∅) at that level")
            }
            // Only a guest's hidden pages count (GR5); a member's hidden set changes nothing, so `complete` stays exact.
            if (facts.isMember) {
                assertEquals(all, narrowed, "seed $seed: a member's hidden set changed the feed")
            } else {
                for (pageId in hidden) assertFalse(narrowed.admits(FeedScope.page(pageId)), "seed $seed: hidden $pageId still sent")
            }
            if (narrowed.complete) assertEquals(all.levels, narrowed.levels, "seed $seed: a complete principal lost a scope to hiding")
            assertEquals(all.role, narrowed.role, "seed $seed: hiding never changes the role")
            assertEquals(all.capabilities, narrowed.capabilities, "seed $seed: hiding never changes the capabilities")
            // Unhide backfills exactly what hiding took away.
            assertEquals(all.levels, narrowed.levels + all.levels.filterKeys { it !in narrowed.levels }, "seed $seed")
            assertEquals(all, feedVisibility(facts, tree, emptySet()), "seed $seed: the empty set changes nothing")
        }
    }

    /**
     * FilteredSyncSimulation seed 693: a user who hid a page as a guest (or whose hidden set otherwise names a page of a
     * workspace they're a member of) and is an Admin there. Members' pages are in their tree, not Shared with me, so the
     * hidden set is ignored: an Admin is `complete` and the server's complete feed never sends removals, so a subtraction
     * here would leave the page on every device that already held it while the visibility said it was gone.
     */
    @Test
    fun aMembersHiddenSetIsIgnored() {
        val user = UserId("guest-then-admin")
        val own = AccessFixtures.page(1)
        val child = AccessFixtures.page(2)
        val tree = FixtureAccessTree(parents = mapOf(own to null, child to own), entryMap = emptyMap())
        for (role in WorkspaceRole.entries) {
            val facts = PrincipalFacts(setOf(Subject.User(user), Subject.WorkspaceMembers), role)
            val narrowed = feedVisibility(facts, tree, setOf(own))
            assertEquals(feedVisibility(facts, tree), narrowed, "$role: hiding changed a member's feed")
            assertTrue(narrowed.admits(FeedScope.page(own)) && narrowed.admits(FeedScope.page(child)), "$role keeps the page and its subpage")
        }
        val admin = feedVisibility(PrincipalFacts(setOf(Subject.User(user), Subject.WorkspaceMembers), WorkspaceRole.Admin), tree, setOf(own))
        assertTrue(admin.complete)
        // The same set still subtracts for a guest of the page.
        val guestTree = FixtureAccessTree(parents = mapOf(own to null, child to own), entryMap = mapOf(own to mapOf(Subject.User(user) to AccessLevel.Edit)))
        val guest = feedVisibility(PrincipalFacts(setOf(Subject.User(user)), null), guestTree, setOf(own))
        assertFalse(guest.admits(FeedScope.page(own)) || guest.admits(FeedScope.page(child)), "a guest's hidden page and its subpage leave the feed")
    }

    @Test
    fun aHiddenPageTakesItsSubpagesExceptThoseSharedOnTheirOwn() {
        val guest = UserId("guest")
        val shared = AccessFixtures.page(1)
        val child = AccessFixtures.page(2)
        val grandchild = AccessFixtures.page(3)
        val ownShare = AccessFixtures.page(4)
        val underOwnShare = AccessFixtures.page(5)
        val tree = FixtureAccessTree(
            parents = mapOf(shared to null, child to shared, grandchild to child, ownShare to shared, underOwnShare to ownShare),
            entryMap = mapOf(shared to mapOf(Subject.Group(GroupId("family")) to AccessLevel.View), ownShare to mapOf(Subject.User(guest) to AccessLevel.Edit)),
        )
        val facts = PrincipalFacts(setOf(Subject.User(guest), Subject.Group(GroupId("family"))), null)
        val all = feedVisibility(facts, tree)
        assertEquals(5, all.levels.keys.count { it.kind == io.hiki.core.sync.FeedScopeKind.Page })
        val narrowed = feedVisibility(facts, tree, setOf(shared))
        val left = narrowed.levels.keys.filter { it.kind == io.hiki.core.sync.FeedScopeKind.Page }.map { PageId(it.id) }.toSet()
        assertEquals(setOf(ownShare, underOwnShare), left, "the page shared with the guest herself stays, with what is under it")
        assertTrue(narrowed.levels.getValue(FeedScope.page(ownShare)) == all.levels.getValue(FeedScope.page(ownShare)))
    }
}
