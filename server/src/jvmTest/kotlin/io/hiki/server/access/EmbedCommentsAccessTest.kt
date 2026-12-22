package io.hiki.server.access

import io.hiki.core.access.AccessLevel
import io.hiki.core.access.Subject
import io.hiki.core.access.UserId
import io.hiki.core.comments.CommentAuthorRef
import io.hiki.core.comments.CommentId
import io.hiki.core.comments.TextRange
import io.hiki.core.comments.ThreadId
import io.hiki.core.embeds.EmbedConfig
import io.hiki.core.embeds.EmbedConfigCodec
import io.hiki.core.embeds.EmbedSource
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.notifications.CommentLevel
import io.hiki.core.operations.Change
import io.hiki.core.operations.RejectionReason
import io.hiki.core.sync.PushResult
import io.hiki.server.createBlock
import io.hiki.server.createPage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * docs/embeds.md §6.1 (user decision 2026-12-04): a comment written on a block shown in an embed is a thread of the
 * **source** page, anchored to the source block, and needs Comment on the source, whatever the viewer may do on the
 * embedding page. Who may only use the host is refused exactly as for a hidden page (A23), the thread can't be put on
 * the host page with a source block, and the thread's rows reach only who can see the source.
 */
class EmbedCommentsAccessTest {
    private val host = PageId.generate()
    private val source = PageId.generate()
    private val sourceBlock = BlockId.generate()
    private val embedBlock = BlockId.generate()
    private val commenter = "u:commenter"
    private val sourceViewer = "u:sourceviewer"
    private val hostOnly = "u:hostonly"

    private fun user(key: String) = Subject.User(UserId(key.removePrefix("u:")))

    private suspend fun AccessTestServer.workspace() {
        ownerCommits(
            createPage(host, "Weekly sync"),
            createPage(source, "Release notes", key = "a1"),
            createBlock(sourceBlock, source, "Offline search"),
            createBlock(embedBlock, host, EmbedConfigCodec.render(EmbedConfig(EmbedSource.WholePage(source)))),
        )
        for (principal in listOf(commenter, sourceViewer, hostOnly)) share(host, user(principal), AccessLevel.Edit)
        share(source, user(commenter), AccessLevel.Comment)
        share(source, user(sourceViewer), AccessLevel.View)
    }

    /** "Offline" in the source block, as the app writes a text thread started in the embed (raw offsets 0..7). */
    private fun textThread(principal: String, onPage: PageId, threadId: ThreadId = ThreadId.generate(), body: String = "Ship it in 2.5?") =
        Change.CommentCreate(
            threadId, onPage, CommentLevel.Text, CommentId.generate(), CommentAuthorRef.Person(principal.removePrefix("u:")), body,
            blockId = sourceBlock, range = TextRange(0, 7),
        )

    private suspend fun AccessTestServer.threadRow(threadId: ThreadId) = service.readState { view, _ -> view.commentThread(threadId) }

    @Test
    fun aCommentWrittenInAnEmbedLandsOnTheSourcePageWithCommentOnTheSource() = timedTest {
        AccessTestServer().use { server ->
            server.workspace()
            val threadId = ThreadId.generate()
            val device = PrincipalDevice(server, commenter)
            assertEquals(PushResult.Accepted, device.push(textThread(commenter, source, threadId, body = "EMBED-COMMENT")))
            val row = assertNotNull(server.threadRow(threadId))
            assertEquals(source, row.pageId)
            assertEquals(sourceBlock, row.blockId)
            assertEquals(CommentLevel.Text, row.level)
            // Who can see the source receives it; who may only use the host page doesn't.
            assertEquals(true, "EMBED-COMMENT" in PrincipalDevice(server, sourceViewer).feed())
            assertFalse("EMBED-COMMENT" in PrincipalDevice(server, hostOnly).feed())
        }
    }

    @Test
    fun withoutCommentOnTheSourceTheThreadIsRefused() = timedTest {
        AccessTestServer().use { server ->
            server.workspace()
            // Edit on the host, nothing on the source: refused as for a hidden page (no oracle).
            val hostOnlyThread = ThreadId.generate()
            val refused = assertIs<PushResult.Rejected>(PrincipalDevice(server, hostOnly).push(textThread(hostOnly, source, hostOnlyThread)))
            assertEquals(RejectionReason.NotFound, refused.reason)
            assertNull(server.threadRow(hostOnlyThread))
            // Can view the source but not comment: refused too.
            val viewerThread = ThreadId.generate()
            assertIs<PushResult.Rejected>(PrincipalDevice(server, sourceViewer).push(textThread(sourceViewer, source, viewerThread)))
            assertNull(server.threadRow(viewerThread))
        }
    }

    @Test
    fun aSourceBlocksThreadCantBePutOnTheHostPage() = timedTest {
        AccessTestServer().use { server ->
            server.workspace()
            // The host page (where the user may comment) naming the source's block: the block isn't on that page.
            for (principal in listOf(hostOnly, commenter)) {
                val threadId = ThreadId.generate()
                assertIs<PushResult.Rejected>(PrincipalDevice(server, principal).push(textThread(principal, host, threadId)), principal)
                assertNull(server.threadRow(threadId), principal)
            }
        }
    }
}
