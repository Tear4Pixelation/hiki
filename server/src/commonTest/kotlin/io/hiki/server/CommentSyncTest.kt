package io.hiki.server

import io.hiki.core.access.AgentId
import io.hiki.core.access.UserId
import io.hiki.core.comments.CommentAuthorRef
import io.hiki.core.comments.CommentId
import io.hiki.core.comments.TextRange
import io.hiki.core.comments.ThreadId
import io.hiki.core.comments.ThreadNote
import io.hiki.core.model.BlockId
import io.hiki.core.model.CommentThreadRow
import io.hiki.core.model.PageId
import io.hiki.core.notifications.CommentLevel
import io.hiki.core.notifications.NotificationEvent
import io.hiki.core.notifications.NotificationKind
import io.hiki.core.operations.Change
import io.hiki.core.operations.CoreProtocol
import io.hiki.core.operations.RejectionReason
import io.hiki.core.sync.PushResult
import io.hiki.server.comments.CommentNotifications
import io.hiki.server.notifications.FollowReason
import io.hiki.server.notifications.Notifier
import io.hiki.server.notifications.Subscriptions
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Comments on the server (docs/comments.md §4.3, §5, §8): the feed, the author rule, the healing pass, notifications. */
class CommentSyncTest {
    private val pageId = PageId.generate()
    private val blockId = BlockId.generate()
    private val owner = CommentAuthorRef.Person(LocalPrincipals.LOCAL_OWNER_USER)

    private fun textThread(threadId: ThreadId, start: Int, end: Int, body: String = "Hm?") =
        Change.CommentCreate(threadId, pageId, CommentLevel.Text, CommentId.generate(), owner, body, blockId = blockId, range = TextRange(start, end))

    @Test
    fun commentsAreInTheFeedOfACurrentClient() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val client = testClient(server)
        val device = TestDevice()
        val threadId = ThreadId.generate()
        client.push(device.operation(createPage(pageId), createBlock(blockId, pageId, "Alpha beta gamma"), textThread(threadId, 11, 16)))
        val feed = client.feed()
        assertEquals(21, feed.access.feedCompatibleSince)
        assertEquals(CoreProtocol.FEED_COMPATIBLE_SINCE, feed.access.requiredOpsVersion)
        val thread = feed.lines.mapNotNull { it.commentThread }.single()
        assertEquals("gamma", thread.anchor?.quote)
        assertEquals(1, feed.lines.count { it.comment != null })
    }

    @Test
    fun anOps21ClientKeepsSyncingWithoutCommentsAndAnUpgradeStartsOver() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val client = testClient(server)
        val device = TestDevice()
        val threadId = ThreadId.generate()
        client.push(device.operation(createPage(pageId), createBlock(blockId, pageId, "Alpha beta gamma"), textThread(threadId, 11, 16)))
        val service = application.attributes[SyncServiceKey]
        val reader = io.hiki.core.model.DeviceId.generate()
        suspend fun feed(cursor: String?, ops: Int): TestFeed {
            val bytes = ArrayList<ByteArray>()
            service.streamFeed(FeedRequest(cursor, reader, opsVersion = ops)) { bytes += it }
            return parseFeed(bytes.joinToString("") { it.decodeToString() })
        }
        fun TestFeed.hasComments() = lines.any { it.commentThread != null || it.comment != null }
        fun TestFeed.countsMatch() = end.rowCount == rows.size.toLong()

        // An OPS-21 device: everything but the comments, counts that match what it got, a feed it accepts (21).
        val old = feed(null, ops = 21)
        assertEquals(21, old.access.requiredOpsVersion)
        assertTrue(!old.hasComments() && old.countsMatch() && old.lines.any { it.block != null })
        // It goes on incrementally: a reply and a move of the commented block reach it as nothing it can't read.
        val otherPage = PageId.generate()
        client.push(device.operation(createPage(otherPage, key = "a5"), Change.CommentReply(threadId, CommentId.generate(), owner, "Yes")))
        client.push(device.operation(Change.BlockMove(blockId, otherPage, position("a1"))))
        val next = feed(old.cursor, ops = 21)
        assertTrue(!next.access.replace && !next.hasComments() && next.countsMatch() && next.lines.any { it.block?.pageId == otherPage })
        // The same device after an update (OPS 22) presents that cursor: it gets the whole state again, comments included.
        val upgraded = feed(next.cursor, ops = 22)
        assertTrue(upgraded.access.replace && upgraded.hasComments() && upgraded.countsMatch())
        assertEquals(2, upgraded.lines.count { it.comment != null })
        // And from then on it continues incrementally.
        assertTrue(!feed(upgraded.cursor, ops = 22).access.replace)
    }

    @Test
    fun nobodyCommentsUnderAnotherName() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val client = testClient(server)
        val device = TestDevice()
        client.push(device.operation(createPage(pageId)))
        val asBen = Change.CommentCreate(ThreadId.generate(), pageId, CommentLevel.Page, CommentId.generate(), CommentAuthorRef.Person("ben"), "Hi")
        val result = assertIs<PushResult.Rejected>(client.push(device.operation(asBen)).results.single())
        assertEquals(RejectionReason.ReadOnly, result.reason)
    }

    @Test
    fun aRewriteWithoutIdsHealsOrFallsBackToTheBlock() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val client = testClient(server)
        val device = TestDevice()
        val found = ThreadId.generate()
        val lost = ThreadId.generate()
        client.push(device.operation(createPage(pageId), createBlock(blockId, pageId, "Alpha beta gamma"), textThread(found, 11, 16), textThread(lost, 0, 5)))
        // A full-text writer (MCP, an import) rewrites the block: "gamma" survives elsewhere, "Alpha" doesn't.
        client.push(device.operation(Change.BlockEditText(blockId, "Totally new gamma text", baseTextVersion = 1)))
        val threads = client.feed().lines.mapNotNull { it.commentThread }.associateBy { it.id }
        assertEquals(CommentLevel.Text, threads.getValue(found).level)
        assertEquals(CommentLevel.Block, threads.getValue(lost).level)
        assertEquals(ThreadNote.TextChanged, threads.getValue(lost).note)
        assertTrue(serverLog().operations.any { confirmed -> confirmed.authorId == SyncService.SYSTEM_PRINCIPAL || confirmed.operation.changes.any { it is Change.CommentReanchor } })
    }

    @Test
    fun aSplitByADeviceThatDidntKnowTheThreadIsHealed() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val client = testClient(server)
        val device = TestDevice()
        val threadId = ThreadId.generate()
        client.push(device.operation(createPage(pageId), createBlock(blockId, pageId, "Alpha beta gamma"), textThread(threadId, 11, 16)))
        val tail = BlockId.generate()
        client.push(device.operation(Change.BlockEditText(blockId, "Alpha beta ", baseTextVersion = 1), createBlock(tail, pageId, "gamma", key = "a5")))
        val thread: CommentThreadRow = client.feed().lines.mapNotNull { it.commentThread }.single()
        assertEquals(tail, thread.blockId)
        assertEquals("gamma", thread.anchor?.quote)
    }

    @Test
    fun commitsProduceNotificationCandidates() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val client = testClient(server)
        val recorder = RecordingNotifier()
        val device = TestDevice()
        val anna = UserId("0193a3c0-7c1e-7d2a-9f0e-3b2d4c5e6f70")
        val threadId = ThreadId.generate()
        val commentId = CommentId.generate()
        client.push(device.operation(createPage(pageId)))
        val service = application.attributes[SyncServiceKey]
        service.commentNotifications = CommentNotifications(recorder, recorder, CoroutineScope(Dispatchers.Unconfined))
        val mention = io.hiki.core.markdown.InlineParser.mention("Anna", anna)
        client.push(device.operation(Change.CommentCreate(threadId, pageId, CommentLevel.Page, commentId, owner, "Look $mention")))
        val event = recorder.notified.single { it.first == anna }.second
        assertEquals(NotificationKind.MentionInComment, event.kind)
        assertEquals("comment:${service.workspaceId}:${commentId.value}", event.sourceKey)
        assertEquals("Look @Anna", event.excerpt)
        assertTrue(recorder.follows.any { it.first == UserId(LocalPrincipals.LOCAL_OWNER_USER) && it.third == FollowReason.Commented })
        // Page text mentions notify too, and a removal retracts.
        client.push(device.operation(createBlock(blockId, pageId, "Ask $mention")))
        assertEquals(NotificationKind.MentionInPage, recorder.notified.last().second.kind)
        client.push(device.operation(Change.BlockEditText(blockId, "Ask nobody", baseTextVersion = 1)))
        assertTrue(recorder.retracted.any { it.first == anna && it.second.startsWith("pagemention:${service.workspaceId}:${blockId.value}/") })
        // A deleted comment is retracted for everyone.
        client.push(device.operation(Change.CommentDelete(commentId, owner)))
        assertTrue(recorder.retracted.any { it.first == null && it.second == "comment:${service.workspaceId}:${commentId.value}" })
    }

    private class RecordingNotifier : Notifier, Subscriptions {
        val notified = ArrayList<Pair<UserId, NotificationEvent>>()
        val retracted = ArrayList<Pair<UserId?, String>>()
        val follows = ArrayList<Triple<UserId, String, FollowReason>>()

        override suspend fun notify(recipientId: UserId, event: NotificationEvent) {
            notified += recipientId to event
        }

        override suspend fun notifyAgent(agentId: AgentId, event: NotificationEvent) {}

        override suspend fun retract(recipientId: UserId?, sourceKey: String) {
            retracted += recipientId to sourceKey
        }

        override suspend fun followersOf(workspaceId: String, pageId: String): Set<UserId> = emptySet()

        override suspend fun isMuted(userId: UserId, workspaceId: String, pageId: String, threadId: String?): Boolean = false

        override suspend fun follow(userId: UserId, workspaceId: String, pageId: String, reason: FollowReason) {
            follows += Triple(userId, pageId, reason)
        }
    }
}
