package io.hiki.server

import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.BlockTexts
import io.hiki.core.operations.Change
import io.hiki.core.sync.FeedScope
import io.hiki.core.sync.LiveProtocol
import io.hiki.core.sync.PushResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * RTC R3's writer side (docs/rtc.md §4.1, A29): which committed operations are live candidates, in commit order, with
 * the scopes the rest of a commit touched; and the socket push budgets of [PushAdmission] and the kill switch.
 */
class LiveRelayRuleTest {
    private class Captured(val candidates: List<LiveCandidate>, val otherScopes: Set<FeedScope>)

    private fun <Result> withService(body: suspend (SyncService, MutableList<Captured>) -> Result): Result = runBlocking {
        val dataDirectory = freshDataDirectory()
        SystemFileSystem.createDirectories(Path(dataDirectory))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val service = SyncService.open(openSqlDriver(dataDirectory, SERVER_DATABASE_FILE), scope, secret = newServerSecret())
        val captured = ArrayList<Captured>()
        service.liveRelay = LiveRelayHook { _, candidates, otherScopes ->
            synchronized(captured) { captured += Captured(candidates, otherScopes) }
            emptyMap()
        }
        try {
            body(service, captured)
        } finally {
            service.close()
            scope.cancel()
        }
    }

    @Test
    fun onlyPageLocalBlockOperationsAreCandidatesInCommitOrder() = withService { service, captured ->
        val device = TestDevice()
        val pageA = PageId.generate()
        val pageB = PageId.generate()
        val block = BlockId.generate()
        val other = BlockId.generate()
        service.push(listOf(device.operation(createPage(pageA, "A"), createPage(pageB, "B", key = "a1"))))
        assertTrue(captured.none { it.candidates.isNotEmpty() }, "page.create is never relayed")
        captured.clear()

        // block.create and block.textDelta on one page: candidates, in order, with the origin socket.
        service.push(listOf(device.operation(createBlock(block, pageA, "Hello"))), originSocketId = 7)
        val stored = assertNotNull(service.readState { view, _ -> view.block(block) })
        val state = assertNotNull(BlockTexts.stateOf(stored))
        val typing = device.operation(Change.BlockTextDelta(block, state.insert(device.deviceId, state.length, "!")))
        service.push(listOf(typing), originSocketId = 7)
        val relayed = captured.flatMap { it.candidates }
        assertEquals(2, relayed.size)
        assertEquals(listOf(pageA, pageA), relayed.map { it.pageId })
        assertEquals(typing.operationId, relayed.last().operation.operationId)
        assertEquals(listOf(7L, 7L), relayed.map { it.originSocketId })
        captured.clear()

        // A move to another page, a rename, editText: not relayable (the feed brings them).
        service.push(listOf(device.operation(createBlock(other, pageA, "x", key = "a1"))))
        captured.clear()
        service.push(listOf(device.operation(Change.BlockMove(other, pageB, position("a2")))))
        service.push(listOf(device.operation(Change.PageRename(pageA, "A2"))))
        service.push(listOf(device.operation(Change.BlockEditText(other, "y", baseTextVersion = 1))))
        assertTrue(captured.all { it.candidates.isEmpty() }, "${captured.map { it.candidates.map { candidate -> candidate.operation.changes.map { change -> change.kind } } }}")
        captured.clear()

        // One commit with a live candidate and a rename of the same page: the page's scope counts as touched otherwise.
        val second = device.operation(Change.BlockTextDelta(block, BlockTexts.stateOf(assertNotNull(service.readState { view, _ -> view.block(block) }))!!.let { it.insert(device.deviceId, it.length, "?") }))
        val rename = device.operation(Change.PageRename(pageA, "A3"))
        val results = service.push(listOf(second, rename))
        assertEquals(listOf<PushResult>(PushResult.Accepted, PushResult.Accepted), results)
        val commit = captured.single { it.candidates.isNotEmpty() }
        assertEquals(listOf(second.operationId), commit.candidates.map { it.operation.operationId })
        assertTrue(FeedScope.page(pageA) in commit.otherScopes)
    }

    /**
     * docs/links.md "Snapshot labels": a delta that raced another device's link refresh gets a server repair right
     * after it, so it is not relayed live (a recipient would merge the doubled label and never see the repair until the
     * feed); the feed brings both. A refresh without a race stays a live candidate.
     */
    @Test
    fun aDeltaTheLinkRepairFollowsIsNotRelayedLive() = withService { service, captured ->
        val device = TestDevice()
        val target = PageId.generate()
        val pageId = PageId.generate()
        val block = BlockId.generate()
        val text = "See [Old plan](hiki:page/${target.value}) for dates"
        service.push(listOf(device.operation(createPage(target, "Old plan"), createPage(pageId, key = "a1"), createBlock(block, pageId, text))))
        service.push(listOf(device.operation(Change.PageRename(target, "Road map"))))
        captured.clear()
        val refreshed = text.replace("[Old plan]", "[Road map]")
        val anna = TestDevice()
        val ben = TestDevice()
        val annaRefresh = anna.operation(Change.BlockTextDelta(block, io.hiki.core.text.BlockText.seed(text, 1).diffToDelta(refreshed, anna.deviceId)))
        service.push(listOf(annaRefresh), originSocketId = 1)
        assertEquals(listOf(annaRefresh.operationId), captured.flatMap { it.candidates }.map { it.operation.operationId })
        captured.clear()
        val benRefresh = ben.operation(Change.BlockTextDelta(block, io.hiki.core.text.BlockText.seed(text, 1).diffToDelta(refreshed, ben.deviceId)))
        service.push(listOf(benRefresh), originSocketId = 2)
        assertTrue(captured.all { it.candidates.isEmpty() }, "the raced delta and its repair go by the feed")
        assertEquals(refreshed, service.readState { view, _ -> view.block(block)!!.text })
        val log = service.operationLog(0, 100)
        val benIndex = log.indexOfFirst { it.operation.operationId == benRefresh.operationId }
        assertEquals(service.serverDeviceId, log[benIndex + 1].operation.deviceId, "the repair is logged right after it")
    }

    /**
     * docs/rtc-r5.md §6: a `page.titleDelta` is relayable to its page (the relay rule's "or the page row P itself"), also
     * with typing in the page's blocks; a rename stays a feed nudge; a title delta mixed with a page move is not
     * relayable. Only OPS-24 sockets may receive it ([LiveProtocol.minOpsVersionOf]).
     */
    @Test
    fun titleTypingIsACandidateOfItsPage() = withService { service, captured ->
        val device = TestDevice()
        val pageA = PageId.generate()
        val block = BlockId.generate()
        service.push(listOf(device.operation(createPage(pageA, "Plan"), createBlock(block, pageA, "Body"))))
        captured.clear()
        suspend fun titleState() = assertNotNull(io.hiki.core.operations.PageTitles.stateOf(assertNotNull(service.readState { view, _ -> view.page(pageA) })))
        val typing = device.operation(Change.PageTitleDelta(pageA, titleState().let { it.insert(device.deviceId, it.length, " B") }))
        service.push(listOf(typing), originSocketId = 3)
        val relayed = captured.flatMap { it.candidates }.single()
        assertEquals(pageA, relayed.pageId)
        assertEquals(typing.operationId, relayed.operation.operationId)
        assertEquals(io.hiki.core.operations.CoreProtocol.LIVE_TITLES_OPS_VERSION, LiveProtocol.minOpsVersionOf(relayed.operation))
        captured.clear()

        // Title and body typing in one operation: still one page.
        val stored = assertNotNull(service.readState { view, _ -> view.block(block) })
        val bodyState = assertNotNull(BlockTexts.stateOf(stored))
        val both = device.operation(
            Change.PageTitleDelta(pageA, titleState().let { it.insert(device.deviceId, 0, "My ") }),
            Change.BlockTextDelta(block, bodyState.insert(device.deviceId, bodyState.length, "!")),
        )
        service.push(listOf(both))
        assertEquals(listOf(both.operationId), captured.flatMap { it.candidates }.map { it.operation.operationId })
        captured.clear()

        // A rename (a diff whose ids depend on where it applies) and a title delta with a move: the feed brings them.
        service.push(listOf(device.operation(Change.PageRename(pageA, "Renamed"))))
        val withMove = device.operation(
            Change.PageTitleDelta(pageA, titleState().let { it.insert(device.deviceId, it.length, "!") }),
            Change.PageMove(pageA, null, position("a5")),
        )
        service.push(listOf(withMove))
        assertTrue(captured.all { it.candidates.isEmpty() })
        assertEquals(LiveProtocol.MIN_OPS_VERSION, LiveProtocol.minOpsVersionOf(device.operation(Change.BlockTextDelta(block, bodyState.insert(device.deviceId, 0, "x")))))
    }

    /**
     * docs/rtc-r5.md §5.1: an Enter (`block.split` + its markup delta) is relayable to its page, only to OPS-25 sockets;
     * a routed operation (typing into a tail that moved meanwhile, §5.2) is not: it differs from what its author holds.
     */
    @Test
    fun movesAreCandidatesOfTheirPageForOps25SocketsAndRoutedTypingIsNot() = withService { service, captured ->
        val device = TestDevice()
        val late = TestDevice()
        val page = PageId.generate()
        val block = BlockId.generate()
        service.push(listOf(device.operation(createPage(page, "P"), createBlock(block, page, "abcdef"))))
        val before = assertNotNull(BlockTexts.stateOf(assertNotNull(service.readState { view, _ -> view.block(block) })))
        captured.clear()
        val newBlock = BlockId.generate()
        val enter = device.operation(Change.BlockSplit(block, newBlock, position("a5"), before.idAt(2).toString()))
        service.push(listOf(enter))
        val relayed = captured.flatMap { it.candidates }.single()
        assertEquals(page, relayed.pageId)
        assertEquals(io.hiki.core.operations.CoreProtocol.MOVES_OPS_VERSION, LiveProtocol.minOpsVersionOf(relayed.operation))
        captured.clear()
        // Typing made before the Enter, into the moved tail: routed to the new block, the feed brings it.
        assertEquals(listOf(PushResult.Accepted), service.push(listOf(late.operation(Change.BlockTextDelta(block, before.copy().insert(late.deviceId, 4, "X"))))))
        assertTrue(captured.all { it.candidates.isEmpty() })
        assertEquals("dXef", service.readState { view, _ -> view.block(newBlock) }!!.text)
    }

    @Test
    fun socketTypingHasItsOwnBudgetAndOtherPushesKeepThePushBudget() = runBlocking {
        val limits = DosLimits(ServerLimits(pushOperationsPerMinute = 2, liveTextOperationsPerMinute = 3))
        assertNull(limits.takeLiveText("s:1", 3))
        assertNotNull(limits.takeLiveText("s:1", 1), "the fourth delta in a minute waits")
        assertNull(limits.takePush("s:1", 2), "the push budget is separate")
        assertNotNull(limits.takePush("s:1", 1))
        assertTrue(LiveProtocol.TEXT_OPERATIONS_PER_MINUTE == ServerLimits().liveTextOperationsPerMinute)
    }

    @Test
    fun theKillSwitchFollowsTheSettingUnlessTheEnvironmentForcesItOff() {
        assertTrue(LiveSwitch.forcedOffByEnvironment { name -> if (name == "HIKI_RTC_LIVE") "off" else null })
        assertTrue(LiveSwitch.forcedOffByEnvironment { " OFF " })
        assertFalse(LiveSwitch.forcedOffByEnvironment { null })
        assertFalse(LiveSwitch.forcedOffByEnvironment { "on" })
        val switch = LiveSwitch(forcedOff = false, initialSetting = true)
        assertTrue(switch.enabled.value)
        switch.setSetting(false)
        assertFalse(switch.enabled.value)
        val forced = LiveSwitch(forcedOff = true, initialSetting = true)
        assertFalse(forced.enabled.value)
        forced.setSetting(true)
        assertFalse(forced.enabled.value)
        assertTrue(forced.settingOn)
    }
}

