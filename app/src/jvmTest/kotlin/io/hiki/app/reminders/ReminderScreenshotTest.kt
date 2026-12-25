package io.hiki.app.reminders

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import io.hiki.app.editor.HikiEditorStore
import io.hiki.app.editor.PageEditing
import io.hiki.app.editor.PageEditor
import io.hiki.app.editor.PageEditorState
import io.hiki.app.editor.RemindPopover
import io.hiki.app.inbox.InMemoryInboxRepository
import io.hiki.app.inbox.InboxController
import io.hiki.app.inbox.InboxItem
import io.hiki.app.inbox.InboxNavigator
import io.hiki.app.inbox.LocalInbox
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.shell.AppShell
import io.hiki.app.shell.ShellShortcuts
import io.hiki.app.sidebar.InMemoryPageTreeStore
import io.hiki.app.sidebar.InMemorySidebarLocalSettings
import io.hiki.app.sidebar.PageId
import io.hiki.app.sidebar.SidebarController
import io.hiki.app.sidebar.SidebarNode
import io.hiki.app.theme.HikiTheme
import io.hiki.app.ui.TrackInputModality
import io.hiki.core.model.BlockId
import io.hiki.core.notifications.NotificationKind
import io.hiki.core.notifications.NotificationTarget
import io.hiki.core.notifications.ReminderFacts
import io.hiki.core.operations.Change
import io.hiki.core.operations.UndoManager
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.reminders.DateLink
import io.hiki.core.reminders.ReminderItem
import io.hiki.storage.HikiStore
import io.hiki.storage.openDesktopStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Reminders rendered headlessly into hiki/app/build/scheduler-review1-screenshots/ (review round 1), light and dark:
 * the chip states (done included) as the recipient and as someone else sees them, the Remind me menu (search segment,
 * presets; the date and time picker), a fired and a done chip clicked, the Inbox (fired reminder rows) and its
 * Reminders filter (Upcoming, Fired, Done), and a date property's Remind me. Not a pixel comparison.
 */
@OptIn(ExperimentalTestApi::class)
class ReminderScreenshotTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val outputDirectory = File("build/scheduler-review1-screenshots").apply { mkdirs() }
    private val dataDirectory: File = Files.createTempDirectory("hiki-reminder-shots").toFile()
    private var store: HikiStore? = null
    private val times = ReminderTimes()
    private val now = System.currentTimeMillis()
    private val today = times.wallAt(now).date

    @AfterTest
    fun cleanUp() {
        scope.cancel()
        runBlocking { store?.let { runCatching { it.close() } } }
        dataDirectory.deleteRecursively()
    }

    private fun link(days: Long, hour: Int?, tag: String?): DateLink =
        times.linkOf(WallTime(ReminderTimes.addDays(today, days), hour, 0), tag)

    private fun chip(link: DateLink) = DateLink.markdown(times.storedLabel(times.wallOf(link)), link)

    /** The window and its popups (each a root of its own), drawn at their places. */
    private fun DesktopComposeUiTest.save(name: String) {
        waitForIdle()
        val roots = onAllNodes(androidx.compose.ui.test.isRoot())
        val count = roots.fetchSemanticsNodes().size
        val base = roots[0].captureToImage().toAwtImage()
        val image = java.awt.image.BufferedImage(base.width, base.height, java.awt.image.BufferedImage.TYPE_INT_ARGB)
        val graphics = image.createGraphics()
        graphics.drawImage(base, 0, 0, null)
        for (index in 1 until count) {
            val root = roots[index]
            val bounds = root.fetchSemanticsNode().boundsInWindow
            graphics.drawImage(root.captureToImage().toAwtImage(), bounds.left.toInt(), bounds.top.toInt(), null)
        }
        graphics.dispose()
        val file = File(outputDirectory, "$name.png")
        ImageIO.write(image, "png", file)
        assertTrue(file.length() > 0)
    }

    private fun editorWith(lines: List<String>): PageEditorState = runBlocking {
        val openedStore = openDesktopStore(dataDirectory).also { store = it }
        val pageId = io.hiki.core.model.PageId.generate()
        var position: FractionalIndex? = null
        val changes = arrayListOf<Change>(Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "Q1 launch plan"))
        for (line in lines) {
            position = FractionalIndex.between(position, null)
            changes += Change.BlockCreate(BlockId.generate(), pageId, position, line)
        }
        openedStore.writer.submit(changes)
        PageEditing(HikiEditorStore(openedStore), UndoManager(), scope, pageTitle = { "Q1 launch plan" }).open(pageId)
    }

    /** The chip states (recipient: Jan) and the same chips as Mira sees them. */
    private fun DesktopComposeUiTest.chipStates(dark: Boolean, name: String) {
        val overdue = link(-2, 9, "tagjan")
        val due = link(0, 23, "tagjan")
        val snoozed = link(0, 10, "tagjan")
        val upcoming = link(1, 9, "tagjan")
        val done = link(-3, null, "tagjan")
        val plain = link(43, null, null)
        val lines = listOf(
            "- [x] Book the venue for the kick-off ${chip(done)}",
            "- [ ] Draft the pilot contract ${chip(overdue)}",
            "- [ ] Send the Q1 numbers to Mira ${chip(due)}",
            "- [ ] Call the venue about catering ${chip(snoozed)}",
            "- [ ] Review pricing with Tomás ${chip(upcoming)}",
            "Pilot customers sign by ${chip(plain)}.",
        )
        val editor = editorWith(lines)
        val blockIds = editor.blocks.map { it.id.value }
        fun item(index: Int, link: DateLink, state: String, nextAt: Long = link.fireAtMillis()!!) =
            ReminderItem("reminder:w:${blockIds[index]}/1@$index", "w", "p", blockIds[index], link.url(), state, link.fireAtMillis()!!, nextAt)
        val remote = FakeRemindersRemote(items = listOf(
            item(0, done, "done"), item(1, overdue, "fired"), item(2, due, "upcoming"),
            item(3, snoozed, "snoozed", times.epochOf(WallTime(today, 18, 0))), item(4, upcoming, "upcoming"),
        ))
        val jan = RemindersController(remote, scope).also { runBlocking { it.refresh() } }
        val mira = RemindersController(FakeRemindersRemote(tag = "tagmira"), scope).also { runBlocking { it.refresh() } }
        setContent {
            HikiTheme(darkTheme = dark) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
                    androidx.compose.foundation.layout.Row {
                        for ((viewer, controller) in listOf("As Jan (the recipient)" to jan, "As Mira (someone else)" to mira)) {
                            CompositionLocalProvider(LocalReminders provides controller) {
                                androidx.compose.foundation.layout.Column(Modifier.size(620.dp, 520.dp)) {
                                    Text(viewer, style = MaterialTheme.typography.titleSmall, modifier = Modifier.background(MaterialTheme.colorScheme.surface))
                                    PageEditor(
                                        editor = remember(viewer) { if (controller === jan) editor else editorTwin(editor) },
                                        pageTitle = { "Q1 launch plan" }, onOpenPage = {}, onHistoryShortcut = { false },
                                        contentPadding = PaddingValues(16.dp), linkablePages = emptyList(), storedTitle = "Q1 launch plan",
                                        modifier = Modifier.size(600.dp, 480.dp), header = { Text("Q1 launch plan", style = MaterialTheme.typography.headlineSmall) },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        save(name)
    }

    /** A second editor on the same page (Mira's view of the same lines). */
    private fun editorTwin(editor: PageEditorState): PageEditorState = runBlocking {
        PageEditing(HikiEditorStore(store!!), UndoManager(), scope, pageTitle = { "Q1 launch plan" }).open(editor.pageId)
    }

    @Test
    fun chipStatesLight() = runDesktopComposeUiTest(width = 1260, height = 560) { chipStates(dark = false, name = "chips-light") }

    @Test
    fun chipStatesDark() = runDesktopComposeUiTest(width = 1260, height = 560) { chipStates(dark = true, name = "chips-dark") }

    private fun DesktopComposeUiTest.popover(name: String, dark: Boolean, edit: PageEditorState.DateChipEdit, controller: RemindersController?, prepare: DesktopComposeUiTest.() -> Unit = {}) {
        setContent {
            HikiTheme(darkTheme = dark) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
                    RemindPopover(edit, controller, IntRect(40, 40, 41, 60), asSheet = false, onSet = {}, onRemove = {}, onDismiss = {})
                }
            }
        }
        waitForIdle()
        prepare()
        save(name)
    }

    private fun newReminder() = PageEditorState.DateChipEdit.New(io.hiki.core.editing.Caret(BlockId.generate(), 0), reminder = true)

    private fun DesktopComposeUiTest.creationMenu(dark: Boolean) {
        val controller = RemindersController(FakeRemindersRemote(), scope).also { runBlocking { it.refresh() } }
        popover("menu-typed-${if (dark) "dark" else "light"}", dark, newReminder(), controller) {
            onNode(androidx.compose.ui.test.hasTestTag("remind-when")).performTextInput("two days")
        }
    }

    @Test
    fun creationMenuLight() = runDesktopComposeUiTest(width = 440, height = 640) { creationMenu(dark = false) }

    @Test
    fun creationMenuDark() = runDesktopComposeUiTest(width = 440, height = 640) { creationMenu(dark = true) }

    private fun DesktopComposeUiTest.emptyCreationMenu(dark: Boolean) {
        val controller = RemindersController(FakeRemindersRemote(), scope).also { runBlocking { it.refresh() } }
        popover("menu-presets-${if (dark) "dark" else "light"}", dark, newReminder(), controller)
    }

    @Test
    fun presetsLight() = runDesktopComposeUiTest(width = 440, height = 600) { emptyCreationMenu(dark = false) }

    @Test
    fun presetsDark() = runDesktopComposeUiTest(width = 440, height = 600) { emptyCreationMenu(dark = true) }

    private fun DesktopComposeUiTest.calendarMenu(dark: Boolean) {
        val controller = RemindersController(FakeRemindersRemote(), scope).also { runBlocking { it.refresh() } }
        popover("menu-calendar-${if (dark) "dark" else "light"}", dark, newReminder(), controller) {
            onNode(androidx.compose.ui.test.hasText("Pick a date and time…")).performClick()
        }
    }

    @Test
    fun pickADateAndTimeLight() = runDesktopComposeUiTest(width = 440, height = 860) { calendarMenu(dark = false) }

    @Test
    fun pickADateAndTimeDark() = runDesktopComposeUiTest(width = 440, height = 860) { calendarMenu(dark = true) }

    private fun DesktopComposeUiTest.chipClicked(dark: Boolean, state: String) {
        val fired = link(-2, 9, "tagjan")
        val blockId = BlockId.generate()
        val remote = FakeRemindersRemote(items = listOf(
            ReminderItem("reminder:w:${blockId.value}/1@1", "w", "p", blockId.value, fired.url(), state, fired.fireAtMillis()!!, fired.fireAtMillis()!!, firedAt = fired.fireAtMillis()),
        ))
        val controller = RemindersController(remote, scope).also { runBlocking { it.refresh() } }
        popover("chip-$state-menu-${if (dark) "dark" else "light"}", dark, PageEditorState.DateChipEdit.Existing(blockId, 0, 10, fired), controller) {
            if (state == "fired") onNode(androidx.compose.ui.test.hasTestTag("remind-snooze")).performClick()
        }
    }

    @Test
    fun aFiredChipClickedLight() = runDesktopComposeUiTest(width = 440, height = 640) { chipClicked(dark = false, state = "fired") }

    @Test
    fun aFiredChipClickedDark() = runDesktopComposeUiTest(width = 440, height = 640) { chipClicked(dark = true, state = "fired") }

    @Test
    fun aDoneChipClickedLight() = runDesktopComposeUiTest(width = 440, height = 480) { chipClicked(dark = false, state = "done") }

    @Test
    fun aDoneChipClickedDark() = runDesktopComposeUiTest(width = 440, height = 480) { chipClicked(dark = true, state = "done") }

    private fun DesktopComposeUiTest.datePropertyRemind(dark: Boolean) {
        val selected = ReminderTimes.addDays(today, 3)
        setContent {
            HikiTheme(darkTheme = dark) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
                    androidx.compose.foundation.layout.Column(Modifier.padding(24.dp)) {
                        io.hiki.app.properties.DatePickerCard(
                            selected = selected, allowsEmpty = true, onPick = {}, onDismiss = {}, today = today,
                            remind = io.hiki.app.properties.DatePickerRemind(on = true, enabled = true, hint = "At 09:00 that day, only for you", onChange = {}),
                        )
                    }
                }
            }
        }
        save("date-property-remind-${if (dark) "dark" else "light"}")
    }

    @Test
    fun datePropertyRemindLight() = runDesktopComposeUiTest(width = 420, height = 540) { datePropertyRemind(dark = false) }

    @Test
    fun datePropertyRemindDark() = runDesktopComposeUiTest(width = 420, height = 540) { datePropertyRemind(dark = true) }

    private fun DesktopComposeUiTest.inbox(dark: Boolean) {
        val dueLink = link(0, 9, "tagjan")
        val lateLink = link(-2, 9, "tagjan")
        fun fired(id: String, link: DateLink, excerpt: String, page: String, lateMillis: Long, ago: Long) = InboxItem(
            id = id, kind = NotificationKind.Reminder, sourceKey = "reminder:w:b-$id/1@1", at = now - ago, readAt = null, archivedAt = null, actor = null,
            workspaceId = InMemoryInboxRepository.ONTIC, workspaceName = "Ontic Labs", pageId = "p-$page", pageTitle = page, pageIcon = null,
            target = NotificationTarget(blockId = "b-$id", reminderId = "b-$id/1@1"), excerpt = excerpt, quote = null,
            reminder = ReminderFacts(link.fireAtMillis()!!, lateMillis, link.url()),
        )
        val items = listOf(
            fired("r1", dueLink, "Send the Q1 numbers to Mira", "Q1 launch plan", 0, 60_000),
            fired("r2", lateLink, "Draft the pilot contract", "Q1 launch plan", 2 * 86_400_000L, 120_000),
        ) + InboxItem(
            id = "c1", kind = NotificationKind.LinkCheck, sourceKey = "check:links-unused:l1", at = now - 3_600_000, readAt = null, archivedAt = null, actor = null,
            workspaceId = InMemoryInboxRepository.ONTIC, workspaceName = "Ontic Labs", pageId = "p-pricing", pageTitle = "Pricing FAQ", pageIcon = null,
            target = null, excerpt = null, quote = null,
            check = io.hiki.core.checks.CheckFacts(
                io.hiki.core.checks.CheckNames.LINKS_UNUSED, "l1", audience = "anyone", createdAt = now - 260 * 86_400_000L,
                lastUsedAt = now - 92 * 86_400_000L, opens13Weeks = 0, thresholdDays = 90,
            ),
        ) + InboxItem(
            id = "c2", kind = NotificationKind.LinkCheck, sourceKey = "check:files-unused:f1", at = now - 7_200_000, readAt = null, archivedAt = null, actor = null,
            workspaceId = InMemoryInboxRepository.ONTIC, workspaceName = "Ontic Labs", pageId = null, pageTitle = null, pageIcon = null,
            target = null, excerpt = null, quote = null,
            check = io.hiki.core.checks.CheckFacts(io.hiki.core.checks.CheckNames.FILES_UNUSED, "w/f1", subjectName = "raw-samples-2025.zip", thresholdDays = 7),
        ) + InMemoryInboxRepository.sampleItems(now).take(2)
        val upcomingLink = link(1, 9, "tagjan")
        val laterLink = link(11, 10, "tagjan")
        val doneLink = link(-3, null, "tagjan")
        val remote = FakeRemindersRemote(items = listOf(
            ReminderItem("reminder:w:b-r1/1@1", "w", "p", "b-r1", dueLink.url(), "fired", dueLink.fireAtMillis()!!, dueLink.fireAtMillis()!!, "Send the Q1 numbers to Mira", "Q1 launch plan"),
            ReminderItem("reminder:w:b-r2/1@1", "w", "p", "b-r2", lateLink.url(), "fired", lateLink.fireAtMillis()!!, lateLink.fireAtMillis()!!, "Draft the pilot contract", "Q1 launch plan"),
            ReminderItem("reminder:w:b-u1/1@1", "w", "p", "b-u1", upcomingLink.url(), "upcoming", upcomingLink.fireAtMillis()!!, upcomingLink.fireAtMillis()!!, "Review pricing with Tomás", "Q1 launch plan"),
            ReminderItem("reminder:w:b-u2/1@1", "w", "p", "b-u2", laterLink.url(), "snoozed", laterLink.fireAtMillis()!!, times.epochOf(WallTime(today, 18, 0)), "Call the venue about catering", "Q1 launch plan"),
            ReminderItem("reminder:w:b-d1/1@1", "w", "p", "b-d1", doneLink.url(), "done", doneLink.fireAtMillis()!!, doneLink.fireAtMillis()!!, "Book the venue for the kick-off", "Q1 launch plan"),
        ))
        val reminders = RemindersController(remote, scope).also { runBlocking { it.refresh() } }
        val navigator = object : InboxNavigator {
            override fun openPage(workspaceId: String, pageId: String, target: NotificationTarget?) = Unit
            override fun openSessions() = Unit
            override fun joinWorkspace(workspaceId: String) = Unit
        }
        val inbox = InboxController(InMemoryInboxRepository(items), scope, navigator).apply {
            currentWorkspaceId = InMemoryInboxRepository.ONTIC
            currentWorkspaceName = "Ontic Labs"
            currentUserName = "Jan"
        }
        setContent {
            HikiTheme(darkTheme = dark) {
                CompositionLocalProvider(LocalReducedMotion provides true, LocalInbox provides inbox, LocalReminders provides reminders) {
                    TrackInputModality {
                        val treeStore = remember { InMemoryPageTreeStore(listOf(SidebarNode(PageId("p-start"), "Q1 launch plan", null))) }
                        val settings = remember { InMemorySidebarLocalSettings(initialRailExpanded = true) }
                        val sidebar = remember { SidebarController(treeStore, settings, PageId("p-start"), scope) }
                        AppShell(treeStore, settings, sidebar, workspaceName = "Ontic Labs", shortcuts = remember { ShellShortcuts() })
                    }
                }
            }
        }
        waitForIdle()
        inbox.open()
        waitForIdle()
        val suffix = if (dark) "dark" else "light"
        save("inbox-rows-$suffix")
        inbox.remindersOnly = true
        save("all-reminders-$suffix")
    }

    @Test
    fun inboxLight() = runDesktopComposeUiTest(width = 1400, height = 1100) { inbox(dark = false) }

    @Test
    fun inboxDark() = runDesktopComposeUiTest(width = 1400, height = 1100) { inbox(dark = true) }
}
