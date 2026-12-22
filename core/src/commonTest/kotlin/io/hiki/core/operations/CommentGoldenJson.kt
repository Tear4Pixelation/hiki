package io.hiki.core.operations

import io.hiki.core.comments.CharRef
import io.hiki.core.comments.CommentAuthorRef
import io.hiki.core.comments.CommentId
import io.hiki.core.comments.TextAnchor
import io.hiki.core.comments.TextRange
import io.hiki.core.comments.ThreadId
import io.hiki.core.comments.ThreadNote
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.notifications.CommentLevel
import io.hiki.core.operations.OperationFixtures.Companion.uuid
import io.hiki.core.text.CaretSide

/**
 * Golden JSON of the comment kinds (docs/comments.md §8, OPS_VERSION 22). These strings are the wire format: a failing
 * test means the format changed, which must never happen for a released kind.
 */
object CommentGoldenJson {
    private val pageId = PageId(uuid(1))
    private val blockId = BlockId(uuid(3))
    private val threadId = ThreadId(uuid(20))
    private val commentId = CommentId(uuid(21))
    private val ana = CommentAuthorRef.Person("ana")
    private val anchor = TextAnchor(blockId, CharRef("seed@4294967300", CaretSide.Before), CharRef("seed@4294967304", CaretSide.After), "quick", "The ", " brown")

    val golden: Map<String, Pair<Change, String>> = mapOf(
        "comment.create" to (
            Change.CommentCreate(threadId, pageId, CommentLevel.Text, commentId, ana, "Hm?", blockId = blockId, anchor = anchor) to
                """{"kind":"comment.create","threadId":"${uuid(20)}","pageId":"${uuid(1)}","level":"Text","commentId":"${uuid(21)}",""" +
                """"author":{"type":"user","userId":"ana"},"body":"Hm?","blockId":"${uuid(3)}",""" +
                """"anchor":{"blockId":"${uuid(3)}","start":{"id":"seed@4294967300","side":"Before"},"end":{"id":"seed@4294967304","side":"After"},""" +
                """"quote":"quick","before":"The ","after":" brown"}}"""
            ),
        "comment.reply" to (
            Change.CommentReply(threadId, commentId, CommentAuthorRef.Agent(uuid(30), uuid(31)), "Done") to
                """{"kind":"comment.reply","threadId":"${uuid(20)}","commentId":"${uuid(21)}",""" +
                """"author":{"type":"agent","agentId":"${uuid(30)}","ownerUserId":"${uuid(31)}"},"body":"Done"}"""
            ),
        "comment.edit" to (
            Change.CommentEdit(commentId, "Better") to """{"kind":"comment.edit","commentId":"${uuid(21)}","body":"Better"}"""
            ),
        "comment.delete" to (
            Change.CommentDelete(commentId, ana) to """{"kind":"comment.delete","commentId":"${uuid(21)}","deletedBy":{"type":"user","userId":"ana"}}"""
            ),
        "comment.restore" to (
            Change.CommentRestore(commentId, "Hm?", ana) to
                """{"kind":"comment.restore","commentId":"${uuid(21)}","body":"Hm?","restoredBy":{"type":"user","userId":"ana"}}"""
            ),
        "comment.deleteThread" to (
            Change.CommentDeleteThread(threadId, ana) to """{"kind":"comment.deleteThread","threadId":"${uuid(20)}","deletedBy":{"type":"user","userId":"ana"}}"""
            ),
        "comment.resolve" to (
            Change.CommentResolve(threadId, true, ana) to
                """{"kind":"comment.resolve","threadId":"${uuid(20)}","resolved":true,"by":{"type":"user","userId":"ana"}}"""
            ),
        "comment.react" to (
            Change.CommentReact(commentId, "+1", "ana", true) to """{"kind":"comment.react","commentId":"${uuid(21)}","emoji":"+1","userId":"ana","on":true}"""
            ),
        "comment.reanchor" to (
            Change.CommentReanchor(threadId, CommentLevel.Text, blockId = blockId, range = TextRange(4, 9), quote = "quick", note = ThreadNote.TextChanged) to
                """{"kind":"comment.reanchor","threadId":"${uuid(20)}","level":"Text","blockId":"${uuid(3)}",""" +
                """"range":{"start":4,"endExclusive":9},"quote":"quick","note":"textChanged"}"""
            ),
    )
}
