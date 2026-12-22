package io.hiki.server

import io.hiki.core.access.AgentId
import io.hiki.core.access.UserId
import io.hiki.core.comments.AnchorResolution
import io.hiki.core.comments.CommentAnchors
import io.hiki.core.comments.CommentAuthorRef
import io.hiki.core.comments.CommentId
import io.hiki.core.comments.TextRange
import io.hiki.core.comments.ThreadId
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.notifications.CommentLevel
import io.hiki.core.notifications.NotificationEvent
import io.hiki.core.operations.BlockTexts
import io.hiki.core.operations.Change
import io.hiki.core.sync.PushResult
import io.hiki.core.text.BlockText
import io.hiki.server.comments.CommentNotifications
import io.hiki.server.notifications.FollowReason
import io.hiki.server.notifications.Notifier
import io.hiki.server.notifications.Subscriptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours

/**
 * RTC R5.2, the epoch reset (docs/rtc-r5.md §3): hard resets in the writing commit, soft resets of idle blocks, the
 * archive and the translation of everything that names old ids, the inbox rekey, the kill switch. Common, so the native
 * release test (`:server:linuxX64ReleaseTest`) runs it too.
 */
class EpochResetTest {
    private val secret = newServerSecret()
    private val clock = TestClock()

    /** Resets every idle block with a state (the dev-server setting of deploy.md). */
    private val everyIdleBlock = ReseedSettings(softFactor = 0, softBytes = 1, idle = Duration.ZERO)

    private fun withService(settings: ReseedSettings = ReseedSettings(), body: suspend (SyncService) -> Unit) =
        runBlocking {
            val dataDirectory = freshDataDirectory()
            SystemFileSystem.createDirectories(Path(dataDirectory))
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val service = SyncService.open(openSqlDriver(dataDirectory, SERVER_DATABASE_FILE), scope, secret = secret, clock = clock)
            service.reseedSettings = settings
            try {
                body(service)
            } finally {
                service.close()
                scope.cancel()
            }
        }

    private suspend fun blockOf(service: SyncService, blockId: BlockId): Block = service.readState { view, _ -> view.block(blockId) }!!

    private suspend fun count(service: SyncService, sql: String): Long = service.runOnReader { executor -> executor.queryBlocking(sql) { it.long(0) }.single() }

    private suspend fun accepted(service: SyncService, device: TestDevice, vararg changes: Change) =
        assertEquals(listOf(PushResult.Accepted), service.push(listOf(device.operation(*changes))))

    /** A page with one block of [text]; returns the block's server state after the create (version 1). */
    private suspend fun pageWithBlock(service: SyncService, device: TestDevice, page: PageId, block: BlockId, text: String) {
        accepted(service, device, createPage(page), createBlock(block, page, text))
    }

    /** [count] edits by [device] at different spots (typing a letter, deleting it again): tombstones grow the state. */
    private suspend fun churn(service: SyncService, device: TestDevice, blockId: BlockId, count: Int) {
        repeat(count) { index ->
            val state = BlockTexts.stateOf(blockOf(service, blockId))!!
            val at = (index * 7) % (state.length + 1)
            accepted(service, device, Change.BlockTextDelta(blockId, state.copy().insert(device.deviceId, at, "x")))
            val typed = BlockTexts.stateOf(blockOf(service, blockId))!!
            accepted(service, device, Change.BlockTextDelta(blockId, typed.copy().delete(at, 1)))
        }
    }

    private suspend fun softReset(service: SyncService): Int {
        clock.advance(1.hours)
        return service.reseedIdleBlocks(everyIdleBlock)
    }

    @Test
    fun aWritePastTheHardLimitIsResetInTheSameCommit() = withService(ReseedSettings(hardBytes = 400)) { service ->
        val device = TestDevice()
        val page = PageId.generate()
        val block = BlockId.generate()
        pageWithBlock(service, device, page, block, "The quick brown fox jumps over the lazy dog")
        churn(service, device, block, 40)
        val reset = blockOf(service, block)
        assertEquals("The quick brown fox jumps over the lazy dog", reset.text)
        assertNotNull(reset.reseededAt, "reset by the hard path")
        assertTrue(reset.textState == null || BlockTexts.stateBytes(reset) <= 400)
        assertTrue(count(service, "SELECT COUNT(*) FROM text_epochs") >= 1)
        val kinds = service.log().operations.flatMap { confirmed -> confirmed.operation.changes.map { it.kind } }
        assertTrue(Change.BlockReseed.KIND in kinds)
        val metrics = service.health().epochs!!
        assertTrue(metrics.hardResets >= 1 && metrics.softResets == 0L && metrics.archiveRows >= 1, "$metrics")
    }

    @Test
    fun theKillSwitchStopsResetsButNotTheirTranslation() = withService(ReseedSettings.OFF.copy(hardBytes = 400)) { service ->
        val device = TestDevice()
        val page = PageId.generate()
        val block = BlockId.generate()
        pageWithBlock(service, device, page, block, "hello world")
        churn(service, device, block, 40)
        assertNull(blockOf(service, block).reseededAt)
        assertEquals(0, service.reseedIdleBlocks(everyIdleBlock.copy(enabled = false)))
        assertNull(blockOf(service, block).reseededAt)
        assertEquals(0L, count(service, "SELECT COUNT(*) FROM text_epochs"))
    }

    @Test
    fun softResetsSkipOpenPagesAndBusyBlocks() = withService { service ->
        val device = TestDevice()
        val openPage = PageId.generate()
        val closedPage = PageId.generate()
        val openBlock = BlockId.generate()
        val closedBlock = BlockId.generate()
        pageWithBlock(service, device, openPage, openBlock, "open")
        pageWithBlock(service, device, closedPage, closedBlock, "closed")
        churn(service, device, openBlock, 2)
        churn(service, device, closedBlock, 2)
        // Typed just now: not idle for 30 minutes.
        assertEquals(0, service.reseedIdleBlocks(everyIdleBlock.copy(idle = ReseedSettings.DEFAULT_IDLE)))
        service.openPageIds = { setOf(openPage.value) }
        assertEquals(1, softReset(service))
        assertNull(blockOf(service, openBlock).reseededAt)
        assertNotNull(blockOf(service, closedBlock).reseededAt)
        // Closed again: the other block goes too; the one already reset is plain, no candidate.
        service.openPageIds = { emptySet() }
        assertEquals(1, softReset(service))
        assertNotNull(blockOf(service, openBlock).reseededAt)
    }

    @Test
    fun anOfflineDeltaOfAnOlderEpochIsTranslatedAndResendsAreDuplicates() = withService { service ->
        val anna = TestDevice()
        val ben = TestDevice()
        val page = PageId.generate()
        val block = BlockId.generate()
        pageWithBlock(service, anna, page, block, "hello world")
        // Ben goes offline at version 1 and types; Anna keeps editing, and the block is reset twice meanwhile.
        val offline = BlockText.seed("hello world", 1)
        val bensTyping = ben.operation(Change.BlockTextDelta(block, offline.insert(ben.deviceId, 5, ", dear")))
        val bensDelete = ben.operation(Change.BlockTextDelta(block, offline.delete(11, 6))) // " world" of "hello, dear world"
        accepted(service, anna, Change.BlockTextDelta(block, BlockTexts.stateOf(blockOf(service, block))!!.insert(anna.deviceId, 0, "Oh, ")))
        assertEquals(1, softReset(service))
        accepted(service, anna, Change.BlockTextDelta(block, BlockTexts.stateOf(blockOf(service, block))!!.insert(anna.deviceId, blockOf(service, block).text.length, "!")))
        assertEquals(1, softReset(service))
        assertEquals("Oh, hello world!", blockOf(service, block).text)
        // Ben's push: translated through both resets; the device's own earlier delta is found by its ids.
        assertEquals(listOf(PushResult.Accepted, PushResult.Accepted), service.push(listOf(bensTyping, bensDelete)))
        assertEquals("Oh, hello, dear!", blockOf(service, block).text)
        assertEquals(listOf(PushResult.Duplicate, PushResult.Duplicate), service.push(listOf(bensTyping, bensDelete)))
        assertEquals(2L, service.health().epochs!!.translatedOperations)
        // The log holds the translated form (a replay applies it on the current epoch).
        val logged = service.log().operations.single { it.operation.operationId == bensTyping.operationId }.operation
        val delta = assertIs<Change.BlockTextDelta>(logged.changes.single()).delta
        assertEquals(BlockTexts.stateOf(blockOf(service, block))!!.seedVersion, delta.seed)
    }

    @Test
    fun withoutItsArchiveAStaleDeltaBecomesAConflictCopy() = withService { service ->
        val anna = TestDevice()
        val ben = TestDevice()
        val page = PageId.generate()
        val block = BlockId.generate()
        pageWithBlock(service, anna, page, block, "hello")
        val offline = BlockText.seed("hello", 1)
        val bensTyping = ben.operation(Change.BlockTextDelta(block, offline.insert(ben.deviceId, 5, " from Ben")))
        accepted(service, anna, Change.BlockTextDelta(block, BlockTexts.stateOf(blockOf(service, block))!!.insert(anna.deviceId, 0, "Oh, ")))
        assertEquals(1, softReset(service))
        // 90 days later the archive row is gone.
        clock.advance(91.days)
        service.reseedIdleBlocks(ReseedSettings.OFF)
        assertEquals(0L, count(service, "SELECT COUNT(*) FROM text_epochs"))
        assertEquals(listOf(PushResult.Accepted), service.push(listOf(bensTyping)))
        assertEquals("Oh, hello", blockOf(service, block).text)
        val copies = service.readState { view, _ -> view.blocksOfPage(page) }.filter { it.id != block }
        assertTrue(copies.any { " from Ben" in it.text && "Conflict copy" in it.text }, copies.joinToString { it.text })
        assertEquals(1L, service.health().epochs!!.fallbackCopies)
    }

    @Test
    fun aStaleDeleteCopiesOnlyWhatItHadNotSeen() = withService { service ->
        val anna = TestDevice()
        val ben = TestDevice()
        val page = PageId.generate()
        val block = BlockId.generate()
        pageWithBlock(service, anna, page, block, "hello")
        // Ben saw "hello" at version 1, then the block was typed into by Anna and reset.
        val seenByBen = BlockText.seed("hello", 1).seenRanges()
        accepted(service, anna, Change.BlockTextDelta(block, BlockTexts.stateOf(blockOf(service, block))!!.insert(anna.deviceId, 5, " there")))
        assertEquals(1, softReset(service))
        accepted(service, ben, Change.BlockDelete(block, seenByBen))
        val after = service.readState { view, _ -> view.blocksOfPage(page) }
        // Only Anna's " there" (which Ben hadn't seen) is copied; without the translation "hello" would be copied too.
        val copies = after.filter { it.id != block && !it.deleted }
        assertEquals(1, copies.size)
        assertTrue(copies.single().text.endsWith("there"), copies.single().text)
        assertTrue("hello" !in copies.single().text, copies.single().text)
    }

    @Test
    fun commentAnchorsSurviveAResetAndOfflineCommentsAreTranslated() = withService { service ->
        val anna = TestDevice()
        val ben = TestDevice()
        val page = PageId.generate()
        val block = BlockId.generate()
        val owner = CommentAuthorRef.Person(LocalPrincipals.LOCAL_OWNER_USER)
        pageWithBlock(service, anna, page, block, "The quick brown fox")
        val onQuick = ThreadId.generate()
        val onBrown = ThreadId.generate()
        accepted(service, anna, Change.CommentCreate(onQuick, page, CommentLevel.Text, CommentId.generate(), owner, "speed?", blockId = block, range = TextRange(4, 9)))
        accepted(service, anna, Change.CommentCreate(onBrown, page, CommentLevel.Text, CommentId.generate(), owner, "colour?", blockId = block, range = TextRange(10, 15)))
        // Ben comments offline on "fox" with the ids of version 1.
        val offlineAnchor = CommentAnchors.anchorOf(BlockText.seed("The quick brown fox", 1), block, TextRange(16, 19))!!
        val offlineComment = ben.operation(Change.CommentCreate(ThreadId.generate(), page, CommentLevel.Text, CommentId.generate(), owner, "animal", blockId = block, anchor = offlineAnchor))
        accepted(service, anna, Change.BlockTextDelta(block, BlockTexts.stateOf(blockOf(service, block))!!.let { state -> state.insert(anna.deviceId, 0, "Oh, ") }))
        accepted(service, anna, Change.BlockTextDelta(block, BlockTexts.stateOf(blockOf(service, block))!!.delete(14, 6))) // " brown"
        assertEquals(1, softReset(service))
        val reset = BlockTexts.stateOf(blockOf(service, block))!!
        assertEquals("Oh, The quick fox", reset.text)
        val threads = service.readState { view, _ -> view.commentThreadsOfPage(page) }.associateBy { it.id }
        val quick = assertIs<AnchorResolution.Range>(CommentAnchors.resolve(reset, threads.getValue(onQuick).anchor!!))
        assertEquals("quick", reset.text.substring(quick.start, quick.endExclusive))
        // "brown" was deleted: still a collapsed text thread, now on the seed ids.
        assertEquals(CommentLevel.Text, threads.getValue(onBrown).level)
        assertIs<AnchorResolution.Collapsed>(CommentAnchors.resolve(reset, threads.getValue(onBrown).anchor!!))
        // Ben's offline comment lands on "fox" as a text thread.
        assertEquals(listOf(PushResult.Accepted), service.push(listOf(offlineComment)))
        val fox = service.readState { view, _ -> view.commentThreadsOfPage(page) }.single { it.id !in threads }
        val resolved = assertIs<AnchorResolution.Range>(CommentAnchors.resolve(reset, fox.anchor!!))
        assertEquals("fox", reset.text.substring(resolved.start, resolved.endExclusive))
    }

    @Test
    fun aFullTextWriteBasedRightBeforeTheResetIsNoConflict() = withService { service ->
        val anna = TestDevice()
        val ben = TestDevice()
        val page = PageId.generate()
        val block = BlockId.generate()
        pageWithBlock(service, anna, page, block, "hello")
        accepted(service, anna, Change.BlockTextDelta(block, BlockTexts.stateOf(blockOf(service, block))!!.insert(anna.deviceId, 5, "!")))
        val base = blockOf(service, block).textVersion
        assertEquals(1, softReset(service))
        accepted(service, ben, Change.BlockEditText(block, "hello!?", baseTextVersion = base))
        assertEquals("hello!?", blockOf(service, block).text)
        assertEquals(1, service.readState { view, _ -> view.blocksOfPage(page) }.size, "no conflict copy")
    }

    /**
     * docs/links.md "Snapshot labels" + §3.2: a raced link refresh takes the block past the state limit; in the same
     * commit the server repairs the doubled label first (lenient like the write it follows, not refused for the block's
     * size) and only then resets the block, seeded from the **repaired** text.
     */
    @Test
    fun aHardResetAfterALinkRepairSeedsFromTheRepairedText() = withService { service ->
        val owner = TestDevice()
        val target = PageId.generate()
        val page = PageId.generate()
        val block = BlockId.generate()
        val text = "See [Old plan](hiki:page/${target.value}) for dates"
        accepted(service, owner, createPage(target, "Old plan"), createPage(page, key = "a1"), createBlock(block, page, text))
        accepted(service, owner, Change.PageRename(target, "Road map"))
        val refreshed = text.replace("[Old plan]", "[Road map]")
        val anna = TestDevice()
        val ben = TestDevice()
        accepted(service, anna, Change.BlockTextDelta(block, BlockText.seed(text, 1).diffToDelta(refreshed, anna.deviceId)))
        val benRefresh = ben.operation(Change.BlockTextDelta(block, BlockText.seed(text, 1).diffToDelta(refreshed, ben.deviceId)))

        // Pad the block with tombstone runs (typing "ab", deleting the "a") until it sits right under the limit and
        // ben's raced refresh takes it past.
        val padder = TestDevice()
        val local = BlockTexts.stateOf(blockOf(service, block))!!
        fun over(state: BlockText) = io.hiki.core.text.TextCodec.encode(state).size > BlockTexts.maxStateBytes(state.length)
        fun overWithBen(state: BlockText) = state.copy().also { it.applyDelta(benRefresh.changes.single().let { change -> (change as Change.BlockTextDelta).delta }) }.let(::over)
        fun padOnce(state: BlockText, inserts: MutableList<io.hiki.core.text.TextInsert>, deletes: MutableList<io.hiki.core.text.TextDeleteRange>) {
            val typed = state.insert(padder.deviceId, state.length, "ab")
            val deleted = state.delete(state.length - 2, 1)
            inserts += typed.inserts
            deletes += deleted.deletes
        }
        var chunk = 512
        while (!overWithBen(local)) {
            val inserts = ArrayList<io.hiki.core.text.TextInsert>()
            val deletes = ArrayList<io.hiki.core.text.TextDeleteRange>()
            val scratch = local.copy()
            repeat(chunk) { padOnce(scratch, inserts, deletes) }
            if (over(scratch) || (chunk > 1 && overWithBen(scratch))) {
                assertTrue(chunk > 1, "one padding step must stay under the limit while ben's refresh is not")
                chunk /= 2
                continue
            }
            val padding = io.hiki.core.text.TextDelta(local.seedVersion, inserts, deletes)
            accepted(service, padder, Change.BlockTextDelta(block, padding))
            local.applyDelta(padding)
        }
        val beforeBen = blockOf(service, block)
        assertNull(beforeBen.reseededAt, "still under the limit")
        assertEquals(local.text, beforeBen.text)
        assertTrue(beforeBen.text.startsWith(refreshed))

        assertEquals(listOf(PushResult.Accepted), service.push(listOf(benRefresh)))
        val after = blockOf(service, block)
        assertEquals(beforeBen.text, after.text, "the label was repaired, then the block reset from that text")
        assertNotNull(after.reseededAt, "reset by the hard path")
        assertTrue(after.textState == null || BlockTexts.stateOf(after)!!.text == beforeBen.text)
        val log = service.operationLog(0, 10_000)
        val benIndex = log.indexOfFirst { it.operation.operationId == benRefresh.operationId }
        val followUps = log.drop(benIndex + 1).map { confirmed -> confirmed.operation.deviceId to confirmed.operation.changes.map { it.kind } }
        assertEquals(service.serverDeviceId, followUps[0].first)
        assertEquals(listOf(Change.BlockEditText.KIND), followUps[0].second, "the repair comes first")
        assertEquals(service.serverDeviceId, followUps[1].first)
        assertEquals(Change.BlockReseed.KIND, followUps[1].second.first(), "then the reset")
        // The archive holds the repaired state (the epoch the reset closed), not ben's doubled label.
        val archived = service.runOnReader { executor ->
            executor.queryBlocking("SELECT old_state FROM text_epochs ORDER BY at_sequence DESC LIMIT 1") { it.text(0) }.single()
        }
        assertEquals(beforeBen.text, assertIs<io.hiki.core.text.TextDecodeResult.Ok<BlockText>>(io.hiki.core.text.TextCodec.decodeBase64(archived)).value.text)
    }

    /**
     * A `block.textDelta` (or `page.titleDelta`) whose insert has crossed origins would store a state no decoder accepts
     * (docs/rtc-r5.md §3.4): refused as `malformed` by apply itself, the block left as it was.
     */
    @Test
    fun theServerRefusesADeltaWithCrossedOrigins() = withService { service ->
        val device = TestDevice()
        val page = PageId.generate()
        val block = BlockId.generate()
        pageWithBlock(service, device, page, block, "hello")
        val stored = blockOf(service, block)
        val state = BlockTexts.stateOf(stored)!!
        val ownX = io.hiki.core.text.CharId(device.deviceId, 0)
        val crossed = io.hiki.core.text.TextDelta(
            state.seedVersion,
            listOf(
                io.hiki.core.text.TextInsert(ownX, state.idAt(0), state.idAt(1), "x"),
                io.hiki.core.text.TextInsert(io.hiki.core.text.CharId(device.deviceId, 1), ownX, state.idAt(0), "y"),
            ),
        )
        for (change in listOf<Change>(Change.BlockTextDelta(block, crossed), Change.PageTitleDelta(page, crossed.copy(seed = 1)))) {
            val result = assertIs<PushResult.Rejected>(service.push(listOf(device.operation(change))).single())
            assertEquals(io.hiki.core.operations.RejectionReason.Malformed, result.reason)
        }
        assertEquals(stored, blockOf(service, block))
        accepted(service, device, Change.BlockTextDelta(block, state.copy().insert(device.deviceId, 5, "!")))
        assertEquals("hello!", blockOf(service, block).text)
    }

    @Test
    fun mentionKeysAreRenamedByAResetAndByARetypedBlock() = withService { service ->
        val recorder = RekeyRecorder()
        service.commentNotifications = CommentNotifications(recorder, recorder, CoroutineScope(Dispatchers.Unconfined))
        val anna = TestDevice()
        val page = PageId.generate()
        val block = BlockId.generate()
        val annaUser = UserId("0193a3c0-7c1e-7d2a-9f0e-3b2d4c5e6f70")
        val mention = io.hiki.core.markdown.InlineParser.mention("Anna", annaUser)
        pageWithBlock(service, anna, page, block, "Ask $mention")
        accepted(service, anna, Change.BlockTextDelta(block, BlockTexts.stateOf(blockOf(service, block))!!.insert(anna.deviceId, 0, "Please ")))
        val before = recorder.notified.last().second.sourceKey
        assertEquals(1, softReset(service))
        val rekey = recorder.rekeyed.single()
        assertEquals(before, rekey.first)
        val now = io.hiki.core.comments.Mentions.inBlock(blockOf(service, block)).single().mentionId
        assertEquals("pagemention:${service.workspaceId}:$now", rekey.second)
        assertTrue(recorder.retracted.isEmpty(), "a reset retracts nothing")
        // A writer that retypes the block (cleared and written again in one operation): the key moves to the new
        // mention (notifications-api.md §2), so a later removal retracts a key that exists.
        val version = blockOf(service, block).textVersion
        accepted(service, anna, Change.BlockEditText(block, "", baseTextVersion = version), Change.BlockEditText(block, "Ask $mention again", baseTextVersion = version))
        val retyped = io.hiki.core.comments.Mentions.inBlock(blockOf(service, block)).single().mentionId
        assertTrue(retyped != now)
        assertEquals("pagemention:${service.workspaceId}:$now" to "pagemention:${service.workspaceId}:$retyped", recorder.rekeyed.last())
        val upsert = recorder.notified.last().second
        assertEquals("pagemention:${service.workspaceId}:$retyped" to false, upsert.sourceKey to upsert.fresh)
        assertEquals(retyped, upsert.target?.mentionId)
        accepted(service, anna, Change.BlockEditText(block, "nobody", baseTextVersion = blockOf(service, block).textVersion))
        assertEquals(annaUser to "pagemention:${service.workspaceId}:$retyped", recorder.retracted.last())
    }

    private class TestClock : kotlin.time.Clock {
        @kotlin.concurrent.Volatile
        private var current: kotlin.time.Instant = kotlin.time.Instant.parse("2026-11-28T10:00:00Z")

        override fun now(): kotlin.time.Instant = current

        fun advance(duration: Duration) {
            current += duration
        }
    }

    private class RekeyRecorder : Notifier, Subscriptions {
        val notified = ArrayList<Pair<UserId, NotificationEvent>>()
        val retracted = ArrayList<Pair<UserId?, String>>()
        val rekeyed = ArrayList<Pair<String, String>>()

        override suspend fun notify(recipientId: UserId, event: NotificationEvent) {
            notified += recipientId to event
        }

        override suspend fun notifyAgent(agentId: AgentId, event: NotificationEvent) {}

        override suspend fun retract(recipientId: UserId?, sourceKey: String) {
            retracted += recipientId to sourceKey
        }

        override suspend fun rekey(oldKey: String, newKey: String) {
            rekeyed += oldKey to newKey
        }

        override suspend fun followersOf(workspaceId: String, pageId: String): Set<UserId> = emptySet()

        override suspend fun isMuted(userId: UserId, workspaceId: String, pageId: String, threadId: String?): Boolean = false

        override suspend fun follow(userId: UserId, workspaceId: String, pageId: String, reason: FollowReason) {}
    }
}
