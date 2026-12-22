package io.hiki.server.access

import io.hiki.core.access.AccessLevel
import io.hiki.core.access.Subject
import io.hiki.core.access.UserId
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.operations.RejectionReason
import io.hiki.core.sync.FeedScope
import io.hiki.core.sync.PushResult
import io.hiki.server.LOCAL_OWNER_PRINCIPAL
import io.hiki.server.createBlock
import io.hiki.server.createPage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Trash purging on the server (`page.purge`, docs/accounts.md "Trash purging"): who may purge, the rows really leave
 * the database (and the quota usage drops), replicas that held the pages lose them in their next feed, and nobody else
 * hears of it.
 */
class PurgeTest {
    private val trashed = PageId.generate()
    private val child = PageId.generate()
    private val other = PageId.generate()
    private val childBlock = BlockId.generate()
    private val otherBlock = BlockId.generate()
    private val purger = "u:purger"
    private val viewer = "u:viewer"
    private val bystander = "u:bystander"
    private fun user(key: String) = Subject.User(UserId(key.removePrefix("u:")))

    private suspend fun AccessTestServer.workspace() {
        ownerCommits(
            createPage(trashed, "Trashed SECRET-TOP"),
            createPage(child, "Child SECRET-CHILD", parentId = trashed),
            createBlock(childBlock, child, "SECRET-TEXT"),
            createPage(other, "Other", key = "a1"),
            createBlock(otherBlock, other, "other text"),
        )
        // Content worth freeing: the quota usage must drop by about this much once purged.
        ownerCommits(*Array(120) { i -> createBlock(BlockId.generate(), child, "x".repeat(4_000) + i) })
        share(trashed, user(purger), AccessLevel.Full)
        share(child, user(viewer), AccessLevel.View)
        share(other, user(bystander), AccessLevel.View)
        ownerCommits(Change.PageDelete(trashed))
    }

    @Test
    fun onlyFullAccessOnTheWholeSubtreePurgesAndTheRefusalsRevealNothing() = timedTest {
        AccessTestServer().use { server ->
            server.workspace()
            val viewerDevice = PrincipalDevice(server, viewer)
            val hidden = assertIs<PushResult.Rejected>(viewerDevice.push(Change.PagePurge(trashed)))
            assertEquals(RejectionReason.NotFound to "", hidden.reason to hidden.detail, "a hidden page reads as missing")
            val viewOnly = assertIs<PushResult.Rejected>(viewerDevice.push(Change.PagePurge(child)))
            assertEquals(RejectionReason.ReadOnly to "", viewOnly.reason to viewOnly.detail)

            // Full on the page but not on a subpage (restricted to view, or hidden): readOnly either way, nothing goes.
            val purgerDevice = PrincipalDevice(server, purger)
            server.share(child, user(purger), AccessLevel.View)
            val subpageViewOnly = assertIs<PushResult.Rejected>(purgerDevice.push(Change.PagePurge(trashed)))
            server.share(child, user(purger), AccessLevel.None)
            val subpageHidden = assertIs<PushResult.Rejected>(purgerDevice.push(Change.PagePurge(trashed)))
            assertEquals(RejectionReason.ReadOnly to "", subpageViewOnly.reason to subpageViewOnly.detail)
            assertEquals(subpageViewOnly.reason to subpageViewOnly.detail, subpageHidden.reason to subpageHidden.detail)
            val ownerFeed = PrincipalDevice(server, LOCAL_OWNER_PRINCIPAL).feed()
            assertTrue(child.value in ownerFeed && childBlock.value in ownerFeed, "refused purges deleted nothing")
            assertFalse("SECRET" in viewerDevice.received || "SECRET-CHILD" in purgerDevice.received)

            // A page that isn't in the trash can't be purged, even by the owner.
            val live = assertIs<PushResult.Rejected>(PrincipalDevice(server, LOCAL_OWNER_PRINCIPAL).push(Change.PagePurge(other)))
            assertEquals(RejectionReason.NotPossible, live.reason)
            assertEquals(0, server.service.health().counters.footprintViolations)
        }
    }

    @Test
    fun aPurgeRemovesTheRowsLowersUsageAndReachesOnlyTheReplicasThatHeldThem() = timedTest {
        AccessTestServer().use { server ->
            server.workspace()
            val purgerDevice = PrincipalDevice(server, purger)
            val viewerDevice = PrincipalDevice(server, viewer)
            val bystanderDevice = PrincipalDevice(server, bystander)
            val ownerDevice = PrincipalDevice(server, LOCAL_OWNER_PRINCIPAL)
            for (device in listOf(purgerDevice, viewerDevice, bystanderDevice, ownerDevice)) device.feed()
            val usageBefore = server.service.storedBytes()
            val purgesBefore = server.service.purgesCommitted

            assertEquals(PushResult.Accepted, purgerDevice.push(Change.PagePurge(trashed)))

            assertEquals(purgesBefore + 1, server.service.purgesCommitted, "the quota measures again after a purge")
            val usageAfter = server.service.storedBytes()
            assertTrue(usageBefore - usageAfter > 300_000, "freed pages count at once: $usageBefore -> $usageAfter")

            // Replicas that held the pages lose their scopes; each removal names only what that device held.
            val purgerLines = PrincipalDevice.lines(purgerDevice.feed())
            assertEquals(setOf(FeedScope.page(trashed), FeedScope.page(child), FeedScope.pageValues(trashed), FeedScope.pageValues(child)), purgerLines.mapNotNull { it.remove?.scope }.toSet())
            val viewerLines = PrincipalDevice.lines(viewerDevice.feed())
            assertEquals(setOf(FeedScope.page(child), FeedScope.pageValues(child)), viewerLines.mapNotNull { it.remove?.scope }.toSet())
            val ownerLines = PrincipalDevice.lines(ownerDevice.feed())
            assertEquals(setOf(FeedScope.page(trashed), FeedScope.page(child), FeedScope.pageValues(trashed), FeedScope.pageValues(child)), ownerLines.mapNotNull { it.remove?.scope }.toSet())
            // Someone who never saw them hears nothing: no removal, no row, no id.
            val bystanderText = bystanderDevice.feed()
            assertTrue(PrincipalDevice.lines(bystanderText).none { it.remove != null || it.removeRow != null || it.row != null })
            for (secret in listOf(trashed.value, child.value, childBlock.value, "SECRET")) assertFalse(secret in bystanderDevice.received)
            for (device in listOf(purgerDevice, viewerDevice, bystanderDevice, ownerDevice)) {
                assertTrue(device.unheldRemovals.isEmpty(), "${device.principalKey}: ${device.unheldRemovals}")
            }

            // Gone for good: a new device gets nothing of them; the rest stays.
            val fresh = PrincipalDevice(server, LOCAL_OWNER_PRINCIPAL).feed()
            assertFalse(trashed.value in fresh || child.value in fresh || childBlock.value in fresh)
            assertTrue(other.value in fresh && otherBlock.value in fresh)
            // The purged pages' access entries went with them: the purger keeps nothing of them.
            assertTrue(server.service.visibilityOf(purger).scopes.isEmpty())
            assertEquals(0, server.service.health().counters.footprintViolations)
        }
    }
}
