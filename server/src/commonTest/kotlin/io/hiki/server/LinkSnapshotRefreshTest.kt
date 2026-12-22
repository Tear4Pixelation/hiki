package io.hiki.server

import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.DeviceId
import io.hiki.core.model.PageId
import io.hiki.core.operations.BlockTexts
import io.hiki.core.operations.Change
import io.hiki.core.sync.PushResult
import io.hiki.core.text.BlockText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * docs/links.md "Snapshot labels": two devices that refresh the same stale page-link label at the same moment (each
 * editor relabels it with the current title when it writes the block) each insert the title; the server repairs the
 * merged label back to the title once. It never writes a title that wasn't the label already (A23).
 */
class LinkSnapshotRefreshTest {
    private fun <Result> withService(body: suspend (SyncService) -> Result): Result = runBlocking {
        val dataDirectory = freshDataDirectory()
        SystemFileSystem.createDirectories(Path(dataDirectory))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val service = SyncService.open(openSqlDriver(dataDirectory, SERVER_DATABASE_FILE), scope)
        try {
            body(service)
        } finally {
            service.close()
            scope.cancel()
        }
    }

    private class Setup(val blockId: BlockId, val target: PageId, val text: String) {
        val link = "[Road map](hiki:page/${target.value})"
        val refreshed = text.replace("[Old plan](hiki:page/${target.value})", link)
    }

    /** A page "Road map" (renamed from "Old plan") and a block linking to it under its old title. */
    private suspend fun setUp(service: SyncService): Setup {
        val setup = TestDevice()
        val target = PageId.generate()
        val pageId = PageId.generate()
        val blockId = BlockId.generate()
        val text = "See [Old plan](hiki:page/${target.value}) for dates"
        service.push(listOf(setup.operation(createPage(target, "Old plan"), createPage(pageId, key = "a1"), createBlock(blockId, pageId, text))))
        service.push(listOf(setup.operation(Change.PageRename(target, "Road map"))))
        return Setup(blockId, target, text)
    }

    /** What an editor on [deviceId] sends after typing [typed] at [at]: its keystrokes and the refreshed label, as a delta. */
    private fun editorDelta(setup: Setup, deviceId: DeviceId, at: Int, typed: String): Change.BlockTextDelta {
        val state = BlockText.seed(setup.text, 1)
        val typedText = setup.text.substring(0, at) + typed + setup.text.substring(at)
        val refreshedText = typedText.replace("[Old plan](hiki:page/${setup.target.value})", setup.link)
        return Change.BlockTextDelta(setup.blockId, state.diffToDelta(refreshedText, deviceId))
    }

    private suspend fun SyncService.block(blockId: BlockId): Block = readState { view, _ -> view.block(blockId)!! }

    private suspend fun SyncService.serverEdits(): Int = operationLog(0, 1_000).count { confirmed ->
        confirmed.operation.deviceId == serverDeviceId && confirmed.operation.changes.any { it is Change.BlockEditText }
    }

    @Test
    fun twoDevicesRefreshingAtOnceGetTheTitleOnce() = withService { service ->
        val setup = setUp(service)
        val anna = TestDevice()
        val ben = TestDevice()
        // Both edited the block from the same version, neither knowing the other's edit, and both refreshed the label.
        assertEquals(listOf(PushResult.Accepted), service.push(listOf(anna.operation(editorDelta(setup, anna.deviceId, setup.text.length, "!")))))
        assertEquals(setup.refreshed + "!", service.block(setup.blockId).text, "the first refresh is just applied")
        assertEquals(listOf(PushResult.Accepted), service.push(listOf(ben.operation(editorDelta(setup, ben.deviceId, 0, "Ben: ")))))
        assertEquals("Ben: " + setup.refreshed + "!", service.block(setup.blockId).text)
        assertEquals(1, service.serverEdits(), "one repair, after the second refresh")
    }

    @Test
    fun withoutTheRepairTheMergedLabelHadTheTitleTwice() {
        // The race itself, on two replicas of the block's text (what the server merged before the repair existed).
        val target = PageId.generate()
        val setup = Setup(BlockId.generate(), target, "See [Old plan](hiki:page/${target.value}) for dates")
        val first = TestDevice()
        val second = TestDevice()
        val merged = BlockText.seed(setup.text, 1)
        merged.applyDelta(editorDelta(setup, first.deviceId, 0, "").delta)
        merged.applyDelta(editorDelta(setup, second.deviceId, 0, "").delta)
        // Both inserts of the new label's characters survive the merge.
        assertNotEquals(setup.refreshed, merged.text)
        assertTrue(merged.text.length > setup.refreshed.length, merged.text)
    }

    @Test
    fun theServerNeverWritesATitleThatWasNotTheLabel() = withService { service ->
        val setup = setUp(service)
        val device = TestDevice()
        // Typing next to a stale label (an editor without the target's title, say): it stays stale (A23).
        val state = BlockText.seed(setup.text, 1)
        service.push(listOf(device.operation(Change.BlockTextDelta(setup.blockId, state.insert(device.deviceId, setup.text.length, "!")))))
        assertEquals(setup.text + "!", service.block(setup.blockId).text)
        // A full-text write that relabels a current label (an agent, an import) is taken as written.
        val current = service.block(setup.blockId)
        service.push(listOf(device.operation(Change.BlockEditText(setup.blockId, setup.refreshed, current.textVersion))))
        val renamed = setup.refreshed.replace("[Road map]", "[Plan]")
        service.push(listOf(device.operation(Change.BlockEditText(setup.blockId, renamed, service.block(setup.blockId).textVersion))))
        assertEquals(renamed, service.block(setup.blockId).text)
        assertEquals(0, service.serverEdits())
    }

    // region Deliberate edits are never undone (the race signature only)

    /** [device] edits the block on the server's current state (it has seen everything): [newText], as a delta. */
    private suspend fun SyncService.edit(setup: Setup, device: TestDevice, newText: String) {
        val state = BlockTexts.stateOf(block(setup.blockId))!!
        assertEquals(listOf(PushResult.Accepted), push(listOf(device.operation(Change.BlockTextDelta(setup.blockId, state.diffToDelta(newText, device.deviceId))))))
    }

    /** The block after one editor refreshed its label: "See [Road map](…) for dates", current. */
    private suspend fun refreshedOnce(service: SyncService): Setup {
        val setup = setUp(service)
        val anna = TestDevice()
        service.push(listOf(anna.operation(editorDelta(setup, anna.deviceId, 0, ""))))
        assertEquals(setup.refreshed, service.block(setup.blockId).text)
        return setup
    }

    /** Pushes [text]'s edits as one device and checks the server kept exactly [text] and wrote no repair. */
    private suspend fun SyncService.assertKept(setup: Setup, text: String) {
        edit(setup, TestDevice(), text)
        assertEquals(text, block(setup.blockId).text)
        assertEquals(0, serverEdits(), "no repair of a deliberate edit")
    }

    @Test
    fun aDeletedLinkStaysDeleted() = withService { service ->
        // (a) Backspace over the link, a selection delete, a cut: one delta deleting its characters.
        val setup = refreshedOnce(service)
        service.assertKept(setup, "See  for dates")
    }

    @Test
    fun deletingOneOfTwoLinksToTheSameTargetLeavesTheOtherAsItIs() = withService { service ->
        // (a) With a current and a stale link to one target, deleting the current one never touches the stale one.
        val setup = refreshedOnce(service)
        val stale = "[Old plan](hiki:page/${setup.target.value})"
        service.assertKept(setup, setup.refreshed + " and $stale")
        service.assertKept(setup, "See  for dates and $stale")
    }

    @Test
    fun aDeletedOrClearedBlockStaysSo() = withService { service ->
        // (b) The text cleared, then the block deleted.
        val setup = refreshedOnce(service)
        service.assertKept(setup, "")
        val device = TestDevice()
        service.push(listOf(device.operation(Change.BlockDelete(setup.blockId))))
        assertTrue(service.block(setup.blockId).deleted)
        assertEquals(0, service.serverEdits())
    }

    @Test
    fun brokenLinkSyntaxStaysBroken() = withService { service ->
        // (c) The `](` typed away, then the closing `)`.
        val setup = refreshedOnce(service)
        val withoutBracket = setup.refreshed.replace("](hiki", "hiki")
        service.assertKept(setup, withoutBracket)
        service.assertKept(setup, setup.refreshed.replace(") for", " for"))
    }

    @Test
    fun aCustomLinkOrALabelAnAgentEditedIsKept() = withService { service ->
        // (d) Made custom; then a default label edited as raw Markdown by an agent (textDelta and editText).
        val setup = refreshedOnce(service)
        val custom = "See [the plan](hiki:page/${setup.target.value} \"custom\") for dates"
        service.assertKept(setup, custom)
        val agentLabel = "See [Plan](hiki:page/${setup.target.value}) for dates"
        service.assertKept(setup, agentLabel)
        service.assertKept(setup, setup.refreshed.replace("[Road map]", "[Road map, v2]"))
        val device = TestDevice()
        service.push(listOf(device.operation(Change.BlockEditText(setup.blockId, agentLabel, service.block(setup.blockId).textVersion))))
        assertEquals(agentLabel, service.block(setup.blockId).text)
        assertEquals(0, service.serverEdits())
    }

    @Test
    fun aMovedLinkOrTextEditedAroundItIsKept() = withService { service ->
        // (e) The link moved to the end of the block (cut and paste), and text typed around a current label.
        val setup = refreshedOnce(service)
        service.assertKept(setup, "Ben: " + setup.refreshed + "!")
        service.assertKept(setup, "See for dates ${setup.link}")
        service.assertKept(setup, "See for dates ${setup.link.replace("Road map", "Road")}")
    }

    @Test
    fun aRenameDuringTheRaceLetsTheNewTitleWin() = withService { service ->
        // (f) Anna refreshes to "Road map", the page is renamed, Ben refreshes concurrently (from the old text) to the
        // new title: the label is never set back to the old title; the next editor refresh writes the new one.
        val setup = setUp(service)
        val anna = TestDevice()
        val ben = TestDevice()
        service.push(listOf(anna.operation(editorDelta(setup, anna.deviceId, 0, ""))))
        service.push(listOf(TestDevice().operation(Change.PageRename(setup.target, "Road map 2"))))
        val benState = BlockText.seed(setup.text, 1)
        val benRefresh = setup.text.replace("[Old plan]", "[Road map 2]")
        service.push(listOf(ben.operation(Change.BlockTextDelta(setup.blockId, benState.diffToDelta(benRefresh, ben.deviceId)))))
        assertEquals(0, service.serverEdits(), "not restored to the old title")
        assertNotEquals(setup.refreshed, service.block(setup.blockId).text)
        // The next editor that writes the block refreshes it (a deliberate edit of visible text): kept, no repair.
        val newTitle = setup.text.replace("[Old plan]", "[Road map 2]")
        service.assertKept(setup, newTitle)
    }

    @Test
    fun undoingARefreshIsKept() = withService { service ->
        // (g) Anna's refresh, then her undo of it (selective undo: her inserts deleted, the old label re-inserted).
        val setup = setUp(service)
        val anna = TestDevice()
        val annaState = BlockText.seed(setup.text, 1)
        val removed = ArrayList<io.hiki.core.text.RemovedSpan>()
        val refresh = annaState.diffToDelta(setup.refreshed, anna.deviceId, removed)
        service.push(listOf(anna.operation(Change.BlockTextDelta(setup.blockId, refresh))))
        val undoInserts = annaState.undoInsert(refresh)
        val undoDeletes = annaState.undoDelete(removed, anna.deviceId)
        service.push(listOf(anna.operation(Change.BlockTextDelta(setup.blockId, undoInserts), Change.BlockTextDelta(setup.blockId, undoDeletes))))
        assertEquals(setup.text, service.block(setup.blockId).text)
        assertEquals(0, service.serverEdits())
    }

    @Test
    fun theRepairedLabelIsCurrentSoNoEditorRefreshesItAgain() = withService { service ->
        val setup = setUp(service)
        val anna = TestDevice()
        val ben = TestDevice()
        service.push(listOf(anna.operation(editorDelta(setup, anna.deviceId, 0, ""))))
        service.push(listOf(ben.operation(editorDelta(setup, ben.deviceId, 0, ""))))
        val repaired = service.block(setup.blockId).text
        assertEquals(setup.refreshed, repaired)
        // What the editors' refresh rule writes for it: nothing (no loop).
        assertEquals(repaired, io.hiki.core.markdown.PageLinkSyntax.refreshSnapshots(repaired) { if (it == setup.target) "Road map" else null })
        // A third device that also raced (from the same old text) is repaired once more, to the same text.
        val cleo = TestDevice()
        service.push(listOf(cleo.operation(editorDelta(setup, cleo.deviceId, 0, ""))))
        assertEquals(setup.refreshed, service.block(setup.blockId).text)
        assertEquals(2, service.serverEdits())
    }

    // endregion
}
