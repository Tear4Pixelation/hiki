package io.hiki.server.access

import io.hiki.core.access.AccessLevel
import io.hiki.core.access.Subject
import io.hiki.core.access.UserId
import io.hiki.core.comments.CommentAuthorRef
import io.hiki.core.iterations.IterationId
import io.hiki.core.iterations.IterationKind
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.model.PageIterationRow
import io.hiki.core.model.newUuidV7
import io.hiki.core.operations.Change
import io.hiki.core.sync.PushResult
import io.hiki.server.FeedRequest
import io.hiki.server.LOCAL_OWNER_PRINCIPAL
import io.hiki.server.createBlock
import io.hiki.server.createPage
import io.hiki.server.iterations.IterationStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * docs/iterations.md §15 on a real service: a save is captured in its commit (manifest, sizes, objects), its row goes
 * through the feed to whoever can view the page and never to an older client (OPS < 27), a save must be alone in its
 * operation, View can't save, the author deletes it (objects released), and Published is system-only.
 */
class IterationSyncTest {
    private val page = PageId.generate()
    private val block = BlockId.generate()
    private val viewer = "u:viewer"
    private val editor = "u:editor"
    private val owner = CommentAuthorRef.Person(LOCAL_OWNER_PRINCIPAL.removePrefix("u:"))
    private fun user(key: String) = Subject.User(UserId(key.removePrefix("u:")))

    private fun save(message: String, author: CommentAuthorRef = owner, kind: IterationKind = IterationKind.Manual) =
        Change.PageSaveIteration(page, IterationId(newUuidV7()), message, author, kind)

    private suspend fun AccessTestServer.rowOf(id: IterationId): PageIterationRow? = service.readState { view, _ -> view.pageIteration(id) }

    private suspend fun AccessTestServer.feedText(principal: String, opsVersion: Int = io.hiki.core.operations.CoreProtocol.OPS_VERSION): String {
        val bytes = StringBuilder()
        service.streamFeed(FeedRequest(null, io.hiki.core.model.DeviceId.generate(), principal, opsVersion = opsVersion)) { chunk -> bytes.append(chunk.decodeToString()) }
        return bytes.toString()
    }

    @Test
    fun aSaveIsCapturedSyncedAndFilteredForOlderClients() = timedTest {
        AccessTestServer().use { server ->
            server.ownerCommits(createPage(page, "Plans"), createBlock(block, page, "Leave at nine SECRET-BODY"))
            server.share(page, user(viewer), AccessLevel.View)
            server.share(page, user(editor), AccessLevel.Edit)

            val first = save("First draft")
            server.ownerCommits(first)
            val row = assertNotNull(server.rowOf(first.iterationId))
            assertTrue(row.captured && row.byteSize > 0 && row.uniqueBytes > 0, "$row")
            val snapshot = assertNotNull(server.service.readState { _, executor -> IterationStore(executor).snapshot(row) })
            assertEquals("Leave at nine SECRET-BODY", snapshot.blocks.single().text)

            // The row reaches a viewer; the snapshot content never travels in the feed; older clients get no row.
            val viewerFeed = server.feedText(viewer)
            assertTrue("\"pageIteration\"" in viewerFeed && first.iterationId.value in viewerFeed, viewerFeed)
            assertFalse("SECRET-BODY\"," in viewerFeed.lineSequence().filter { "pageIteration" in it }.joinToString())
            val oldFeed = server.feedText(viewer, opsVersion = io.hiki.core.operations.CoreProtocol.ITERATIONS_OPS_VERSION - 1)
            assertFalse(first.iterationId.value in oldFeed, oldFeed)
            assertFalse(first.iterationId.value in server.feedText("u:stranger"))

            // A second save shares the unchanged block object (unique bytes grow less than the total).
            server.ownerCommits(save("Second"))
            val total = server.service.readState { _, executor -> IterationStore(executor).totalBytes() }
            assertTrue(total < row.byteSize * 2, "deduplicated: $total vs ${row.byteSize}")

            // A save shares its operation with nothing; View can't save; Published is the server's own.
            assertIs<PushResult.Rejected>(server.service.push(listOf(server.owner.operation(save("Mixed"), Change.PageRename(page, "Renamed"))), LOCAL_OWNER_PRINCIPAL).single())
            assertIs<PushResult.Rejected>(PrincipalDevice(server, viewer).push(save("Viewer's", CommentAuthorRef.Person("viewer"))))
            assertIs<PushResult.Rejected>(PrincipalDevice(server, editor).push(save("Not mine", owner)))
            assertIs<PushResult.Rejected>(server.service.push(listOf(server.owner.operation(save("Published", kind = IterationKind.Published))), LOCAL_OWNER_PRINCIPAL).single())
            // A moved iteration's time, source and Keep are the server's to write (moves across workspaces).
            assertIs<PushResult.Rejected>(server.service.push(listOf(server.owner.operation(save("Moved").copy(importedAt = 1L))), LOCAL_OWNER_PRINCIPAL).single())
            val editorSave = save("Editor's", CommentAuthorRef.Person("editor"))
            assertEquals(PushResult.Accepted, PrincipalDevice(server, editor).push(editorSave))

            // The author deletes; the row stays as a tombstone and its objects are released.
            server.ownerCommits(Change.IterationDelete(first.iterationId, owner))
            assertTrue(server.rowOf(first.iterationId)!!.deleted)
            assertIs<PushResult.Rejected>(PrincipalDevice(server, viewer).push(Change.IterationDelete(editorSave.iterationId, CommentAuthorRef.Person("viewer"))))
        }
    }

    @Test
    fun automaticIterationsExpireAfter90DaysUnlessKept() = timedTest {
        AccessTestServer().use { server ->
            server.ownerCommits(createPage(page, "Plans"), createBlock(block, page, "Text"))
            val manual = save("Manual")
            val automatic = save("Before restoring “Manual”", kind = IterationKind.BeforeRestore)
            val kept = save("Before restoring “Manual” again", kind = IterationKind.BeforeRestore)
            server.ownerCommits(manual)
            server.ownerCommits(automatic)
            server.ownerCommits(kept)
            server.ownerCommits(Change.IterationKeep(kept.iterationId, true))
            val now = kotlin.time.Clock.System.now().toEpochMilliseconds()
            assertEquals(0, io.hiki.server.iterations.IterationRetention.expire(server.service, "w", now))
            val later = now + 91L * 24 * 60 * 60 * 1000
            assertEquals(1, io.hiki.server.iterations.IterationRetention.expire(server.service, "w", later))
            assertTrue(server.rowOf(automatic.iterationId)!!.deleted)
            assertFalse(server.rowOf(manual.iterationId)!!.deleted)
            assertFalse(server.rowOf(kept.iterationId)!!.deleted)
        }
    }
}
