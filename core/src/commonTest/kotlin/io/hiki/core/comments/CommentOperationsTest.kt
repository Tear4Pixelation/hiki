package io.hiki.core.comments

import io.hiki.core.access.AccessFixtures
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.AccessPolicy
import io.hiki.core.access.AgentId
import io.hiki.core.access.FixtureAccessTree
import io.hiki.core.access.FootprintVerdict
import io.hiki.core.access.PrincipalFacts
import io.hiki.core.access.Subject
import io.hiki.core.access.UserId
import io.hiki.core.access.WorkspaceRole
import io.hiki.core.access.WorkspaceSettings
import io.hiki.core.access.agentPrincipalFacts
import io.hiki.core.export.MarkdownExport
import io.hiki.core.markdown.InlineParser
import io.hiki.core.markdown.InlineStyle
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.CommentRow
import io.hiki.core.model.PageId
import io.hiki.core.notifications.CommentLevel
import io.hiki.core.operations.ApplyContext
import io.hiki.core.operations.ApplyResult
import io.hiki.core.operations.Change
import io.hiki.core.operations.CompoundEdits
import io.hiki.core.operations.HikiJson
import io.hiki.core.operations.InMemoryStateView
import io.hiki.core.operations.Operation
import io.hiki.core.operations.OperationFixtures
import io.hiki.core.operations.Purge
import io.hiki.core.operations.ReaderFootprintView
import io.hiki.core.operations.RejectionReason
import io.hiki.core.operations.applyOperation
import io.hiki.core.operations.applyOrFail
import io.hiki.core.operations.undo
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The comment kinds end to end in core (docs/comments.md §5, §8): apply, footprints, re-anchoring, mentions. */
class CommentOperationsTest {
    private val fixtures = OperationFixtures()
    private val pageId = fixtures.pageId()
    private val otherPageId = fixtures.pageId()
    private val blockId = fixtures.blockId()
    private val ana = CommentAuthorRef.Person("ana")
    private val ben = CommentAuthorRef.Person("ben")
    private var nextNumber = 0x500L

    private fun threadId() = ThreadId(OperationFixtures.uuid(nextNumber++))
    private fun commentId() = CommentId(OperationFixtures.uuid(nextNumber++))

    private fun state(text: String = "The quick brown fox") = InMemoryStateView(
        listOf(OperationFixtures.page(pageId), OperationFixtures.page(otherPageId, key = "a1")),
        listOf(OperationFixtures.block(blockId, pageId, text = text)),
    )

    private suspend fun InMemoryStateView.apply(vararg changes: Change) = applyOrFail(fixtures.operation(*changes))

    private suspend fun InMemoryStateView.rejected(vararg changes: Change): RejectionReason =
        assertIs<ApplyResult.Rejected>(applyOperation(this, fixtures.operation(*changes), ApplyContext.Local)).reason

    private suspend fun InMemoryStateView.textThread(start: Int, end: Int, author: CommentAuthorRef = ana): Pair<ThreadId, CommentId> {
        val threadId = threadId()
        val commentId = commentId()
        apply(Change.CommentCreate(threadId, pageId, CommentLevel.Text, commentId, author, "Hm?", blockId = blockId, range = TextRange(start, end)))
        return threadId to commentId
    }

    @Test
    fun aTextThreadGetsCharacterIdsWhereItApplies() = runTest {
        val view = state()
        val (threadId, commentId) = view.textThread(4, 9)
        val thread = assertNotNull(view.commentThread(threadId))
        assertEquals("quick", thread.anchor?.quote)
        assertEquals(commentId, thread.firstCommentId)
        assertEquals(AnchorResolution.Range(4, 9), CommentAnchors.resolve(view.block(blockId)!!, thread.anchor!!))
        assertEquals(OperationFixtures.CREATED_AT.toEpochMilliseconds(), view.comment(commentId)?.createdAt)
    }

    @Test
    fun malformedThreadsAreRejected() = runTest {
        val view = state()
        assertEquals(RejectionReason.Malformed, view.rejected(Change.CommentCreate(threadId(), pageId, CommentLevel.Text, commentId(), ana, "x", blockId = blockId)))
        assertEquals(RejectionReason.Malformed, view.rejected(Change.CommentCreate(threadId(), pageId, CommentLevel.Page, commentId(), ana, "  ")))
        assertEquals(RejectionReason.Malformed, view.rejected(Change.CommentCreate(threadId(), otherPageId, CommentLevel.Block, commentId(), ana, "x", blockId = blockId)))
        assertEquals(RejectionReason.Malformed, view.rejected(Change.CommentCreate(threadId(), pageId, CommentLevel.Text, commentId(), ana, "x", blockId = blockId, range = TextRange(3, 99))))
        assertEquals(RejectionReason.NotFound, view.rejected(Change.CommentReply(threadId(), commentId(), ana, "x")))
    }

    @Test
    fun deletingTheLastLiveCommentDeletesTheThreadAndRestoreBringsItBack() = runTest {
        val view = state()
        val (threadId, firstId) = view.textThread(4, 9)
        val replyId = commentId()
        view.apply(Change.CommentReply(threadId, replyId, ben, "Yes"))
        view.apply(Change.CommentDelete(firstId, ana))
        assertEquals(false, view.commentThread(threadId)?.deleted, "others' reply keeps the thread (\"Comment deleted\")")
        val deleted = assertNotNull(view.comment(firstId))
        assertEquals("", deleted.body)
        assertEquals(CommentRow.bodyCheckOf(firstId, "Hm?"), deleted.deletedBodyCheck)
        view.apply(Change.CommentDelete(replyId, ben))
        assertEquals(true, view.commentThread(threadId)?.deleted)
        // Undo of the delete: the thread comes back; someone else's words only as they were.
        assertEquals(RejectionReason.Malformed, view.rejected(Change.CommentRestore(replyId, "Other words", ana)))
        view.apply(Change.CommentRestore(replyId, "Yes", ben))
        assertEquals("Yes", view.comment(replyId)?.body)
        assertEquals(false, view.commentThread(threadId)?.deleted)
        // An edit after a delete is ignored.
        view.apply(Change.CommentEdit(firstId, "late"))
        assertEquals("", view.comment(firstId)?.body)
    }

    @Test
    fun reactionsHaveSetSemanticsAndAStableOrder() = runTest {
        val view = state()
        val (_, commentId) = view.textThread(4, 9)
        view.apply(Change.CommentReact(commentId, "tada", "ben", on = true))
        view.apply(Change.CommentReact(commentId, "+1", "ben", on = true))
        view.apply(Change.CommentReact(commentId, "+1", "ana", on = true))
        view.apply(Change.CommentReact(commentId, "+1", "ana", on = true))
        assertEquals(listOf("+1" to listOf("ana", "ben"), "tada" to listOf("ben")), view.comment(commentId)!!.reactions.map { it.emoji to it.userIds })
        view.apply(Change.CommentReact(commentId, "tada", "ben", on = false))
        assertEquals(listOf("+1"), view.comment(commentId)!!.reactions.map { it.emoji })
    }

    @Test
    fun aMovedBlockTakesItsThreadsAndCommentsToTheOtherPage() = runTest {
        val view = state()
        val (threadId, commentId) = view.textThread(4, 9)
        view.apply(Change.BlockMove(blockId, otherPageId, OperationFixtures.position("a5")))
        assertEquals(otherPageId, view.commentThread(threadId)?.pageId)
        assertEquals(otherPageId, view.comment(commentId)?.pageId)
    }

    @Test
    fun aPurgeDeletesThePagesComments() = runTest {
        val view = state()
        val (threadId, commentId) = view.textThread(4, 9)
        val purged = Purge.purgedRows(view, listOf(pageId)).map { it.entityId }
        assertTrue(threadId.value in purged && commentId.value in purged)
    }

    @Test
    fun rowsAndChangesSurviveJson() {
        val change: Change = Change.CommentCreate(threadId(), pageId, CommentLevel.Text, commentId(), ana, "x", blockId = blockId, range = TextRange(1, 2))
        val json = HikiJson.server.encodeToString(Operation.serializer(), fixtures.operation(change))
        assertTrue(json.contains("\"kind\":\"comment.create\""))
        assertEquals(change, HikiJson.server.decodeFromString(Operation.serializer(), json).changes.single())
    }

    // ---------------------------------------------------------------- who can do what (§5)

    private val anaId = UserId("ana")
    private val benId = UserId("ben")
    private val tree = FixtureAccessTree(mapOf(pageId to null, otherPageId to null))

    private fun person(user: UserId, level: AccessLevel) = AccessPolicy(
        PrincipalFacts(setOf(Subject.User(user)), workspaceRole = null),
        tree.withEntry(pageId, Subject.User(user), level),
    )

    private suspend fun InMemoryStateView.allowed(policy: AccessPolicy, change: Change): Boolean =
        policy.check(change.footprint(ReaderFootprintView(this))) == FootprintVerdict.Allowed

    @Test
    fun levelsDecideWhoComments() = runTest {
        val view = state()
        val create = Change.CommentCreate(threadId(), pageId, CommentLevel.Page, commentId(), ana, "Hi")
        assertTrue(!view.allowed(person(anaId, AccessLevel.View), create), "Can view reads only")
        assertTrue(view.allowed(person(anaId, AccessLevel.Comment), create))
        assertTrue(!view.allowed(person(benId, AccessLevel.Full), create), "nobody writes under another name")
        view.apply(create)
        val resolve = Change.CommentResolve(create.threadId, true, ben)
        assertTrue(view.allowed(person(benId, AccessLevel.Comment), resolve), "Can comment resolves")
        assertTrue(!view.allowed(person(benId, AccessLevel.Comment), Change.CommentEdit(create.commentId, "x")), "only the author edits")
        assertTrue(view.allowed(person(anaId, AccessLevel.Comment), Change.CommentEdit(create.commentId, "x")))
    }

    @Test
    fun fullAccessDeletesOthersCommentsOnlyOnResolvedThreads() = runTest {
        val view = state()
        val create = Change.CommentCreate(threadId(), pageId, CommentLevel.Page, commentId(), ana, "Hi")
        view.apply(create)
        val deleteByBen = Change.CommentDelete(create.commentId, ben)
        val deleteThreadByBen = Change.CommentDeleteThread(create.threadId, ben)
        assertTrue(!view.allowed(person(benId, AccessLevel.Full), deleteByBen), "open thread: resolve first")
        assertTrue(!view.allowed(person(benId, AccessLevel.Full), deleteThreadByBen))
        assertTrue(view.allowed(person(anaId, AccessLevel.Comment), Change.CommentDelete(create.commentId, ana)), "the author always")
        assertTrue(view.allowed(person(anaId, AccessLevel.Comment), Change.CommentDeleteThread(create.threadId, ana)), "author of every comment")
        view.apply(Change.CommentResolve(create.threadId, true, ben))
        assertTrue(view.allowed(person(benId, AccessLevel.Full), deleteByBen))
        assertTrue(view.allowed(person(benId, AccessLevel.Full), deleteThreadByBen))
        assertTrue(!view.allowed(person(benId, AccessLevel.Edit), deleteByBen), "Edit isn't enough")
    }

    @Test
    fun agentsCommentAsThemselvesButNeverResolve() = runTest {
        val view = state()
        val agentId = AgentId(OperationFixtures.uuid(0xA6))
        val owner = AccessFixtures.member(WorkspaceRole.Editor)
        val agentFacts = agentPrincipalFacts(agentId, anaId, owner, AccessLevel.Edit, WorkspaceSettings())
        val agentTree = tree.withEntry(pageId, Subject.WorkspaceMembers, AccessLevel.Edit).withEntry(pageId, Subject.Agent(agentId), AccessLevel.Edit)
        val policy = AccessPolicy(agentFacts, agentTree)
        val asAgent = CommentAuthorRef.Agent(agentId.value, anaId.value)
        val create = Change.CommentCreate(threadId(), pageId, CommentLevel.Page, commentId(), asAgent, "Summary")
        assertTrue(view.allowed(policy, create))
        assertTrue(!view.allowed(policy, Change.CommentCreate(threadId(), pageId, CommentLevel.Page, commentId(), ana, "as Ana")))
        view.apply(create)
        assertTrue(!view.allowed(policy, Change.CommentResolve(create.threadId, true, asAgent)))
    }

    // ---------------------------------------------------------------- the editor's re-anchoring (§4.2)

    @Test
    fun enterMovesTheTailsThreadsToTheNewBlockInTheSameOperation() = runTest {
        val view = state("Alpha beta gamma")
        val (inTail, _) = view.textThread(11, 16)
        val (acrossSplit, _) = view.textThread(3, 9)
        val before = listOf(view.block(blockId)!!)
        val newBlockId = fixtures.blockId()
        val edit = CompoundEdits.enter(before, 0, 6, 6, newBlockId)
        val threads = view.commentThreadsOfPage(pageId)
        val reanchors = CommentReanchoring.afterEnter(threads, before, edit, 0, 6, 6)
        assertEquals(setOf(inTail, acrossSplit), reanchors.map { (it as Change.CommentReanchor).threadId }.toSet())
        val applied = view.applyOrFail(fixtures.operation(edit.changes + reanchors))
        val moved = view.commentThread(inTail)!!
        assertEquals(newBlockId, moved.blockId)
        assertEquals(AnchorResolution.Range(5, 10), CommentAnchors.resolve(view.block(newBlockId)!!, moved.anchor!!))
        assertEquals("gamma", view.block(newBlockId)!!.text.substring(5, 10))
        // The range across the split stays in the first block, shortened, and that is its quote now.
        assertEquals("ha ", rangeOf(view, acrossSplit))
        assertEquals("ha ", view.commentThread(acrossSplit)!!.anchor!!.quote)
        // Undo of the step puts the thread back; quote healing re-attaches it to the re-typed text.
        view.undo(applied, fixtures)
        assertEquals(blockId, view.commentThread(inTail)!!.blockId)
        assertEquals("gamma", rangeOf(view, inTail))
    }

    @Test
    fun backspaceMergeMovesTextThreadsAndTurnsBlockThreadsIntoTextThreads() = runTest {
        val view = state("Alpha")
        val secondId = fixtures.blockId()
        view.apply(Change.BlockCreate(secondId, pageId, OperationFixtures.position("a5"), "beta gamma"))
        val textThread = threadId()
        view.apply(Change.CommentCreate(textThread, pageId, CommentLevel.Text, commentId(), ana, "x", blockId = secondId, range = TextRange(5, 10)))
        val blockThread = threadId()
        view.apply(Change.CommentCreate(blockThread, pageId, CommentLevel.Block, commentId(), ana, "y", blockId = secondId))
        val before = view.blocksOfPage(pageId).sortedBy { it.position }
        val edit = assertNotNull(CompoundEdits.mergeWithPrevious(before, 1))
        val reanchors = CommentReanchoring.afterMerge(view.commentThreadsOfPage(pageId), before, edit, 1)
        view.applyOrFail(fixtures.operation(edit.changes + reanchors))
        assertEquals("Alphabeta gamma", view.block(blockId)!!.text)
        assertEquals(blockId, view.commentThread(textThread)!!.blockId)
        assertEquals("gamma", rangeOf(view, textThread))
        assertEquals(CommentLevel.Text, view.commentThread(blockThread)!!.level)
        assertEquals("beta gamma", rangeOf(view, blockThread))
    }

    @Test
    fun aPasteOfACutReattachesTheThreads() = runTest {
        val view = state("Alpha beta")
        val (threadId, _) = view.textThread(6, 10)
        val cut = view.block(blockId)!!
        view.apply(Change.BlockDelete(blockId))
        val pastedId = fixtures.blockId()
        view.apply(Change.BlockCreate(pastedId, otherPageId, OperationFixtures.position("a0"), "Alpha beta"))
        val reanchors = CommentReanchoring.afterPasteOfCut(view.commentThreadsOfPage(pageId), listOf(cut), mapOf(blockId to pastedId))
        view.applyOrFail(fixtures.operation(reanchors))
        val thread = view.commentThread(threadId)!!
        assertEquals(otherPageId, thread.pageId, "the thread follows its text to the other page")
        assertEquals("beta", rangeOf(view, threadId))
    }

    @Test
    fun aPasteOfAPartlyCutBlockMovesOnlyTheThreadsInsideTheCutPart() = runTest {
        val view = state("Alpha beta gamma")
        val (insideCut, _) = view.textThread(11, 16)
        val (beforeCut, _) = view.textThread(0, 5)
        val (acrossCut, _) = view.textThread(6, 16)
        val blockThread = threadId()
        view.apply(Change.CommentCreate(blockThread, pageId, CommentLevel.Block, commentId(), ana, "y", blockId = blockId))
        val cut = view.block(blockId)!!
        // The cut took "gamma" (11 until 16); the block stays with "Alpha beta ".
        view.apply(Change.BlockEditText(blockId, "Alpha beta ", cut.textVersion))
        val pastedId = fixtures.blockId()
        view.apply(Change.BlockCreate(pastedId, pageId, OperationFixtures.position("a5"), "Hello gamma"))
        val piece = CommentReanchoring.PastedCut(cut, pastedId, offset = 6, cutStart = 11, cutEnd = 16, blockStays = true)
        val reanchors = CommentReanchoring.afterPasteOfCut(view.commentThreadsOfPage(pageId), listOf(piece))
        assertEquals(listOf(insideCut), reanchors.map { (it as Change.CommentReanchor).threadId })
        view.applyOrFail(fixtures.operation(reanchors))
        assertEquals(pastedId, view.commentThread(insideCut)!!.blockId)
        assertEquals("gamma", rangeOf(view, insideCut))
        listOf(beforeCut, acrossCut, blockThread).forEach { kept -> assertEquals(blockId, view.commentThread(kept)!!.blockId) }
    }

    private suspend fun rangeOf(view: InMemoryStateView, threadId: ThreadId): String {
        val thread = view.commentThread(threadId)!!
        val block = view.block(thread.blockId!!)!!
        val anchor = thread.anchor ?: return block.text
        val range = assertIs<AnchorResolution.Range>(CommentAnchors.resolve(block, anchor))
        return block.text.substring(range.start, range.endExclusive)
    }

    // ---------------------------------------------------------------- @mentions (§6)

    @Test
    fun mentionsAreAtomicSpansWithAStableId() {
        val anna = UserId("0193a3c0-7c1e-7d2a-9f0e-3b2d4c5e6f70")
        val text = "Ask " + InlineParser.mention("Anna Novak", anna) + " today"
        assertEquals("Ask [@Anna Novak](hiki:user/0193a3c0-7c1e-7d2a-9f0e-3b2d4c5e6f70) today", text)
        val span = InlineParser.parse(text).spans.single()
        assertEquals(InlineStyle.Mention, span.style)
        assertEquals(anna, span.mentionTarget)
        assertEquals(listOf(anna), Mentions.peopleIn(text + "\n" + text))
        assertEquals("Ask @Anna Novak today", Mentions.plain(text))
        assertNull(InlineParser.parse("[@x](hiki:user/not-a-uuid)").spans.firstOrNull { it.style == InlineStyle.Mention })
        val block = Block(BlockId(OperationFixtures.uuid(9)), pageId, OperationFixtures.position("a0"), text, textVersion = 4)
        val mention = Mentions.inBlock(block).single()
        assertEquals("${block.id.value}/seed@${(4L shl 32) + 4}", mention.mentionId)
    }

    @Test
    fun exportsWriteMentionsAsPlainNames() {
        val pageMarkdown = MarkdownExport.pageMarkdown(
            io.hiki.core.export.ExportPage(pageId, "Trip", blocks = listOf(io.hiki.core.export.ExportBlock.Text("Ask [@Anna](hiki:user/0193a3c0-7c1e-7d2a-9f0e-3b2d4c5e6f70)"))),
            title = null,
            linkTo = { null },
        )
        assertTrue(pageMarkdown.contains("Ask @Anna") && !pageMarkdown.contains("hiki:user"), pageMarkdown)
    }
}
