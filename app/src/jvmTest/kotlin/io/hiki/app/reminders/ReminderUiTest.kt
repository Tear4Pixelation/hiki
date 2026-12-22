package io.hiki.app.reminders

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.editor.CaretPlacement
import io.hiki.app.editor.HikiEditorStore
import io.hiki.app.editor.INLINE_MENU_TAG
import io.hiki.app.editor.PageEditing
import io.hiki.app.editor.PageEditor
import io.hiki.app.editor.PageEditorState
import io.hiki.app.editor.REMIND_POPOVER_TAG
import io.hiki.app.theme.HikiTheme
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.operations.UndoManager
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.reminders.DateLink
import io.hiki.core.reminders.DateLinks
import io.hiki.core.reminders.ReminderItem
import io.hiki.core.reminders.RemindersResponse
import io.hiki.storage.HikiStore
import io.hiki.storage.openDesktopStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A reminders server in memory: the user's tag and items; Snooze and Done change them. */
internal class FakeRemindersRemote(val tag: String = "tagjan", var items: List<ReminderItem> = emptyList()) : RemindersRemote {
    val doneIds = ArrayList<String>()
    val snoozed = ArrayList<Pair<String, Long>>()

    override suspend fun list(): RemindersResponse = RemindersResponse(tag, items)

    override suspend fun snooze(id: String, until: Long): ReminderItem? {
        snoozed += id to until
        items = items.map { if (it.id == id) it.copy(state = "snoozed", nextAt = until) else it }
        return items.firstOrNull { it.id == id }
    }

    val undoneIds = ArrayList<String>()

    override suspend fun done(id: String): ReminderItem? {
        doneIds += id
        items = items.map { if (it.id == id) it.copy(state = "done") else it }
        return items.firstOrNull { it.id == id }
    }

    override suspend fun undone(id: String): ReminderItem? {
        undoneIds += id
        items = items.map { if (it.id == id) it.copy(state = if (it.dueAt > System.currentTimeMillis()) "upcoming" else "fired") else it }
        return items.firstOrNull { it.id == id }
    }
}

/**
 * Reminders in a real (headless desktop) editor (docs/scheduler.md §2.1, §2.6): `/remind` opens Remind me, a preset
 * writes a chip carrying the user's tag, `/date` a plain date; the user's own chip opens with its actions, someone
 * else's reminder is a plain date (Q4), and local mode (no reminders) disables the bell.
 */
@OptIn(ExperimentalTestApi::class)
class ReminderUiTest {
    private val dataDirectory: File = Files.createTempDirectory("hiki-reminder-test").toFile()
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var store: HikiStore? = null

    @AfterTest
    fun cleanUp() {
        sessionScope.cancel()
        runBlocking { store?.let { runCatching { it.close() } } }
        dataDirectory.deleteRecursively()
    }

    private fun openEditor(text: String): PageEditorState = runBlocking {
        val openedStore = openDesktopStore(dataDirectory).also { store = it }
        val pageId = PageId.generate()
        val block = Change.BlockCreate(BlockId.generate(), pageId, FractionalIndex.between(null, null), text)
        openedStore.writer.submit(listOf(Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "Page"), block))
        PageEditing(HikiEditorStore(openedStore), UndoManager(), sessionScope, pageTitle = { "Page" }).open(pageId)
    }

    private fun ComposeUiTest.showEditor(editor: PageEditorState, reminders: RemindersController?, caretAt: Int?, header: @androidx.compose.runtime.Composable () -> Unit = { Text("Header") }) {
        setContent {
            HikiTheme(darkTheme = false) {
                CompositionLocalProvider(LocalReminders provides reminders) {
                    PageEditor(
                        editor = editor,
                        pageTitle = { "Page" },
                        onOpenPage = {},
                        onHistoryShortcut = { false },
                        contentPadding = PaddingValues(16.dp),
                        linkablePages = emptyList(),
                        storedTitle = "Page",
                        modifier = Modifier.size(900.dp, 700.dp),
                        header = header,
                    )
                }
            }
        }
        waitForIdle()
        if (caretAt != null) {
            runOnIdle { editor.activate(editor.blocks.single().id, CaretPlacement.AtOffset(caretAt)) }
            waitForIdle()
        }
    }

    private fun controller(remote: FakeRemindersRemote): RemindersController =
        RemindersController(remote, sessionScope).also { runBlocking { it.refresh() } }

    @Test
    fun slashRemindPresetWritesTheUsersReminderChip() = runComposeUiTest {
        val editor = openEditor("Send the numbers")
        val reminders = controller(FakeRemindersRemote())
        showEditor(editor, reminders, caretAt = 16)
        onNode(isFocused() and hasSetTextAction()).performTextInput(" /remind")
        waitForIdle()
        onNodeWithTag(INLINE_MENU_TAG).assertExists()
        onNodeWithText("Reminder").assertExists()
        onNodeWithText("Date").assertExists()
        onNode(isFocused()).performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        onNodeWithTag(REMIND_POPOVER_TAG).assertExists()
        onNodeWithTag("remind-when").assertExists()
        onNodeWithTag("remind-switch").assertExists()
        onNodeWithText("Tomorrow").performClick()
        waitForIdle()
        onNodeWithTag(REMIND_POPOVER_TAG).assertDoesNotExist()
        val text = editor.blocks.single().text
        val (span, link) = DateLinks.spansIn(text).single()
        assertEquals("tagjan", link.remindTag, text)
        assertEquals(9, link.hour)
        assertTrue(text.startsWith("Send the numbers ["), text)
        assertEquals(text.length - 1, span.raw.end, "a space follows the chip")
    }

    @Test
    fun freeTextAndSlashDateWriteAPlainDate() = runComposeUiTest {
        val editor = openEditor("Kick-off")
        val reminders = controller(FakeRemindersRemote())
        showEditor(editor, reminders, caretAt = 8)
        onNode(isFocused() and hasSetTextAction()).performTextInput(" /date")
        waitForIdle()
        onNode(isFocused()).performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        onNodeWithTag(REMIND_POPOVER_TAG).assertExists()
        onNodeWithTag("remind-when").performTextInput("24 Dec 15:00")
        waitForIdle()
        onNodeWithTag("remind-parsed").assertExists()
        onNodeWithTag("remind-when").performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        val link = DateLinks.spansIn(editor.blocks.single().text).single().second
        assertNull(link.remindTag, "/date: no bell")
        assertEquals(12 to 24, link.month to link.day)
        assertEquals(15, link.hour)
    }

    @Test
    fun theOwnersChipOpensWithItsActionsSomeoneElsesIsAPlainDate() = runComposeUiTest {
        val times = ReminderTimes()
        val tomorrow = times.linkOf(WallTime(ReminderTimes.addDays(times.wallAt(System.currentTimeMillis()).date, 1), 9, 0), "tagjan")
        val others = tomorrow.copy(remindTag = "tagmira")
        val editor = openEditor("Mine ${DateLink.markdown("x", tomorrow)} theirs ${DateLink.markdown("y", others)}")
        val reminders = controller(FakeRemindersRemote())
        showEditor(editor, reminders, caretAt = null)
        val blockId = editor.blocks.single().id
        // Jan's chip: a reminder chip (alarm), Mira's: a plain date for Jan.
        assertEquals(DateChipState.Upcoming, reminders.viewOf(blockId.value, tomorrow).state)
        assertEquals(DateChipState.Plain, reminders.viewOf(blockId.value, others).state)
        // Open Mira's chip as the editor would: no Remind me switch (it would take her reminder).
        runOnIdle {
            val text = editor.blocks.single().text
            val (span) = DateLinks.spansIn(text).last()
            editor.openDateChip(blockId, io.hiki.app.editor.PlacedDate(others, reminders.viewOf(blockId.value, others), 0..0, span.raw.start, span.raw.end))
        }
        waitForIdle()
        onNodeWithTag(REMIND_POPOVER_TAG).assertExists()
        onNodeWithTag("remind-switch").assertDoesNotExist()
        onNodeWithText("Remove").performClick()
        waitForIdle()
        assertEquals(1, DateLinks.spansIn(editor.blocks.single().text).size, "only Jan's chip is left")
        assertNotNull(DateLinks.spansIn(editor.blocks.single().text).single().second.remindTag)
    }

    @Test
    fun keysInTheRemindMenuNeverReachTheBlockUnderIt() = runComposeUiTest {
        // Review round 1: `/remind` in an empty block, then Backspace. The block field keeps the main window's focus
        // while the menu is open; whenever the menu held no focus (after "Pick a date and time…"), keys reached the
        // block and Backspace in the empty block deleted it.
        val editor = openEditor("")
        val reminders = controller(FakeRemindersRemote())
        showEditor(editor, reminders, caretAt = 0)
        onNode(isFocused() and hasSetTextAction()).performTextInput("/remind")
        waitForIdle()
        onNode(isFocused()).performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        onNodeWithTag("remind-when").assert(isFocused())
        onNodeWithTag("remind-when").performTextInput("ab")
        waitForIdle()
        onNodeWithTag("remind-when").performKeyInput { repeat(4) { pressKey(Key.Backspace) } }
        waitForIdle()
        assertEquals(1, editor.blocks.size, "Backspace in the field edits the field")
        onNodeWithTag(REMIND_POPOVER_TAG).assertExists()
        // The field leaves (the picker swaps in): the menu keeps the focus ...
        onNodeWithText("Pick a date and time…").performClick()
        waitForIdle()
        waitUntil(timeoutMillis = 2_000) { onAllNodes(isFocused() and hasTestTag(REMIND_POPOVER_TAG)).fetchSemanticsNodes().isNotEmpty() }
        // ... and the editor's block field has no focus at all (follow-up: on the web its browser input still took
        // Backspace): no text field is focused, the editor's focus is on its sink, and the sink's keys do nothing.
        assertTrue(onAllNodes(isFocused() and hasSetTextAction()).fetchSemanticsNodes().isEmpty(), "no text field has the focus")
        onNodeWithTag(io.hiki.app.editor.POPOVER_FOCUS_SINK_TAG).assert(isFocused())
        val sink = onNodeWithTag(io.hiki.app.editor.POPOVER_FOCUS_SINK_TAG)
        sink.performKeyInput { repeat(3) { pressKey(Key.Backspace) } }
        sink.performKeyInput { pressKey(Key.Delete) }
        sink.performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        assertEquals(1, editor.blocks.size, "the block is still there")
        assertEquals("", editor.blocks.single().text)
        onNodeWithTag(REMIND_POPOVER_TAG).assertExists()
        // Esc (nothing inside takes it) closes the menu; the block field has the focus (and its keys) back.
        onNodeWithTag(REMIND_POPOVER_TAG).performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        onNodeWithTag(REMIND_POPOVER_TAG).assertDoesNotExist()
        waitUntil(timeoutMillis = 2_000) { onAllNodes(isFocused() and hasSetTextAction()).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun backspaceWithTheMenuOpenNeverDeletesALineBreak() = runComposeUiTest {
        // Follow-up ("Backspace can still delete newlines"): `/remind` on an empty second line, Backspace in the empty
        // field, held (repeated) and on the sink; the line break before the caret stays. The editor's block field is
        // not focused from the moment the menu is up, so no input path (keys, the web's browser input) reaches it.
        val editor = openEditor("Line one\n")
        val reminders = controller(FakeRemindersRemote())
        showEditor(editor, reminders, caretAt = 9)
        onNode(isFocused() and hasSetTextAction()).performTextInput("/remind")
        waitForIdle()
        onNode(isFocused()).performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        onNodeWithTag("remind-when").assert(isFocused())
        val focusedFields = onAllNodes(isFocused() and hasSetTextAction()).fetchSemanticsNodes()
        assertEquals(1, focusedFields.size, "only the menu's field: the block field gave up its focus")
        onNodeWithTag(io.hiki.app.editor.POPOVER_FOCUS_SINK_TAG).assert(isFocused())
        // Backspace in the empty field, held down (repeats).
        onNodeWithTag("remind-when").performKeyInput { repeat(12) { pressKey(Key.Backspace) } }
        onNodeWithTag(io.hiki.app.editor.POPOVER_FOCUS_SINK_TAG).performKeyInput { repeat(5) { pressKey(Key.Backspace) } }
        waitForIdle()
        assertTrue(editor.blocks.single().text.startsWith("Line one\n"), "the line break is still there: ${editor.blocks.single().text}")
        onNodeWithTag(REMIND_POPOVER_TAG).assertExists()
        // Esc: the text is as it was before `/remind`, the caret back in the block.
        onNodeWithTag("remind-when").performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        onNodeWithTag(REMIND_POPOVER_TAG).assertDoesNotExist()
        assertTrue(editor.blocks.single().text.startsWith("Line one\n"), editor.blocks.single().text)
        waitUntil(timeoutMillis = 2_000) { onAllNodes(isFocused() and hasSetTextAction()).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun aJustCreatedReminderOffersMarkAsDoneAtOnce() = runComposeUiTest {
        // Follow-up: the chip clicked right after it was created (the server hasn't listed it yet) has the owner's menu.
        val editor = openEditor("Send the numbers")
        val remote = FakeRemindersRemote()
        val reminders = controller(remote)
        showEditor(editor, reminders, caretAt = 16)
        onNode(isFocused() and hasSetTextAction()).performTextInput(" /remind")
        waitForIdle()
        onNode(isFocused()).performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        onNodeWithText("Tomorrow").performClick()
        waitForIdle()
        val blockId = editor.blocks.single().id
        val (span, link) = DateLinks.spansIn(editor.blocks.single().text).single()
        assertTrue(remote.items.isEmpty(), "the server knows nothing yet")
        assertEquals(DateChipState.Upcoming, reminders.viewOf(blockId.value, link).state)
        runOnIdle { editor.openDateChip(blockId, io.hiki.app.editor.PlacedDate(link, reminders.viewOf(blockId.value, link), 0..0, span.raw.start, span.raw.end)) }
        waitForIdle()
        onNodeWithText("Change").assertExists()
        onNodeWithTag("remind-snooze").assertExists()
        onNodeWithText("Remove reminder").assertExists()
        onNode(hasTestTag("remind-done-toggle") and androidx.compose.ui.test.hasText("Mark as done")).performClick()
        waitForIdle()
        assertEquals(DateChipState.Done, reminders.viewOf(blockId.value, link).state, "done at once")
        // The server schedules the chip (on commit): the queued Done goes to its item, which stays done.
        val id = "reminder:ws:${blockId.value}/1@1"
        remote.items = listOf(ReminderItem(id, "ws", "page", blockId.value, link.url(), "upcoming", link.fireAtMillis()!!, link.fireAtMillis()!!))
        waitUntil(timeoutMillis = 10_000) { remote.doneIds == listOf(id) }
        waitUntil(timeoutMillis = 5_000) { reminders.items.any { it.id == id && it.state == "done" } }
        assertEquals(DateChipState.Done, reminders.viewOf(blockId.value, link).state)
        // Not done again, now on the server's item.
        reminders.undone(id)
        waitUntil(timeoutMillis = 5_000) { remote.undoneIds == listOf(id) }
        assertEquals(DateChipState.Upcoming, reminders.viewOf(blockId.value, link).state)
    }

    @Test
    fun doneNotDoneDoneFlipsTheChipAndTheInboxRowTogether() = runComposeUiTest {
        // Review round 1: one state for the chip, its menu and the Inbox row; done is calm, never the overdue red.
        val times = ReminderTimes()
        val yesterday = times.linkOf(WallTime(ReminderTimes.addDays(times.wallAt(System.currentTimeMillis()).date, -1), 9, 0), "tagjan")
        val editor = openEditor("Send the numbers ${DateLink.markdown("x", yesterday)}")
        val blockId = editor.blocks.single().id
        val id = "reminder:ws:${blockId.value}/1@1"
        val fired = ReminderItem(id, "ws", "page", blockId.value, yesterday.url(), "fired", yesterday.fireAtMillis()!!, yesterday.fireAtMillis()!!, "Send the numbers", "Page")
        val remote = FakeRemindersRemote(items = listOf(fired))
        val reminders = controller(remote)
        showEditor(editor, reminders, caretAt = null, header = { ReminderRowActions(id) })
        assertEquals(DateChipState.Overdue, reminders.viewOf(blockId.value, yesterday).state)
        onNodeWithTag(ReminderTestTags.DONE).assertExists()
        // Done from the chip's menu: the chip is done at once and the Inbox row offers Mark as not done.
        runOnIdle {
            val (span) = DateLinks.spansIn(editor.blocks.single().text).single()
            editor.openDateChip(blockId, io.hiki.app.editor.PlacedDate(yesterday, reminders.viewOf(blockId.value, yesterday), 0..0, span.raw.start, span.raw.end))
        }
        waitForIdle()
        onNodeWithText("Mark as done").performClick()
        waitForIdle()
        assertEquals(DateChipState.Done, reminders.viewOf(blockId.value, yesterday).state)
        onNodeWithTag(ReminderTestTags.NOT_DONE).assertExists()
        waitUntil(timeoutMillis = 2_000) { remote.doneIds == listOf(id) }
        // Not done from the Inbox row: the chip is overdue again (fired, its time is past).
        onNodeWithTag(ReminderTestTags.NOT_DONE).performClick()
        waitForIdle()
        assertEquals(DateChipState.Overdue, reminders.viewOf(blockId.value, yesterday).state)
        onNodeWithTag(ReminderTestTags.DONE).assertExists()
        waitUntil(timeoutMillis = 2_000) { remote.undoneIds == listOf(id) }
        // Done again from the Inbox row; the chip's menu then offers Mark as not done.
        onNodeWithTag(ReminderTestTags.DONE).performClick()
        waitForIdle()
        assertEquals(DateChipState.Done, reminders.viewOf(blockId.value, yesterday).state)
        waitUntil(timeoutMillis = 2_000) { remote.doneIds.size == 2 }
        runOnIdle {
            val (span) = DateLinks.spansIn(editor.blocks.single().text).single()
            editor.openDateChip(blockId, io.hiki.app.editor.PlacedDate(yesterday, reminders.viewOf(blockId.value, yesterday), 0..0, span.raw.start, span.raw.end))
        }
        waitForIdle()
        // The chip's menu (the header still shows the Inbox row's own "Mark as not done"): its toggle, no Snooze.
        onNode(hasTestTag("remind-done-toggle") and androidx.compose.ui.test.hasText("Mark as not done")).assertExists()
        onNodeWithTag("remind-snooze").assertDoesNotExist()
    }

    @Test
    fun aRefusedDoneFallsBackToTheServersState() = runComposeUiTest {
        val times = ReminderTimes()
        val yesterday = times.linkOf(WallTime(ReminderTimes.addDays(times.wallAt(System.currentTimeMillis()).date, -1), 9, 0), "tagjan")
        val fired = ReminderItem("reminder:ws:b/1@1", "ws", "page", "b", yesterday.url(), "fired", 0, 0)
        val remote = object : RemindersRemote {
            override suspend fun list(): RemindersResponse = RemindersResponse("tagjan", listOf(fired))
            override suspend fun snooze(id: String, until: Long): ReminderItem? = null
            override suspend fun done(id: String): ReminderItem? = null
        }
        val reminders = RemindersController(remote, sessionScope).also { runBlocking { it.refresh() } }
        reminders.done(fired.id)
        assertTrue(reminders.isDone(fired.id), "optimistic")
        waitUntil(timeoutMillis = 2_000) { !reminders.isDone(fired.id) }
        assertEquals("fired", reminders.items.single().state)
    }

    @Test
    fun aDatePropertysRemindMeIsTheUsersOwnReminder() {
        // Review round 1: the value stays a plain date; the reminder is set through the user's reminders.
        val requests = ArrayList<io.hiki.core.reminders.ValueReminderRequest>()
        val remote = object : RemindersRemote {
            var items = emptyList<ReminderItem>()
            override suspend fun list(): RemindersResponse = RemindersResponse("tagjan", items)
            override suspend fun snooze(id: String, until: Long): ReminderItem? = null
            override suspend fun done(id: String): ReminderItem? = null
            override suspend fun setValueReminder(request: io.hiki.core.reminders.ValueReminderRequest): io.hiki.core.reminders.ValueReminderResponse {
                requests += request
                val link = DateLink.parseUrl(request.url ?: "")
                items = if (request.on && link != null) {
                    listOf(ReminderItem("reminder:ws:value/${request.valueId}/jan", "ws", request.pageId, "", link.url(), "upcoming", link.fireAtMillis()!!, link.fireAtMillis()!!, request.excerpt, valueId = request.valueId))
                } else {
                    emptyList()
                }
                return io.hiki.core.reminders.ValueReminderResponse(items.firstOrNull())
            }
        }
        val reminders = RemindersController(remote, sessionScope).also { runBlocking { it.refresh() } }
        reminders.currentWorkspaceId = "ws"
        val tomorrow = ReminderTimes.addDays(reminders.times.wallAt(System.currentTimeMillis()).date, 1)
        reminders.setValueReminder("page", "page:due", io.hiki.core.model.PropertyValue.Date(tomorrow.iso), "Due", on = true)
        assertNotNull(reminders.valueReminderOf("page:due"), "at once")
        runBlocking { kotlinx.coroutines.withTimeout(2_000) { while (requests.isEmpty() || reminders.items.none { !it.id.endsWith("/pending") }) kotlinx.coroutines.delay(20) } }
        val sent = requests.single()
        val link = assertNotNull(DateLink.parseUrl(sent.url!!))
        assertNull(link.remindTag, "nothing of the user is in the value's link")
        assertEquals(9 to 0, link.fireAtMillis()!!.let { reminders.times.wallAt(it) }.let { (it.hour ?: -1) to it.minute }, "09:00 on that day")
        reminders.setValueReminder("page", "page:due", null, "Due", on = false)
        assertNull(reminders.valueReminderOf("page:due"))
        runBlocking { kotlinx.coroutines.withTimeout(2_000) { while (requests.size < 2) kotlinx.coroutines.delay(20) } }
        assertEquals(false, requests.last().on)
    }

    @Test
    fun withoutAServerTheBellIsDisabled() = runComposeUiTest {
        val editor = openEditor("Local note")
        showEditor(editor, reminders = null, caretAt = 10)
        onNode(isFocused() and hasSetTextAction()).performTextInput(" /remind")
        waitForIdle()
        onNode(isFocused()).performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        onNodeWithText("Reminders need a Hiki server").assertExists()
        onNodeWithText("Tomorrow").performClick()
        waitForIdle()
        assertNull(DateLinks.spansIn(editor.blocks.single().text).single().second.remindTag, "a date only")
    }
}
