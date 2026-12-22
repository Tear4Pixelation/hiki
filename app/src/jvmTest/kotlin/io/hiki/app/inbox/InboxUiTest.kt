package io.hiki.app.inbox

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runDesktopComposeUiTest
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.shell.AppShell
import io.hiki.app.shell.ContentPaneTestTag
import io.hiki.app.shell.ShellShortcuts
import io.hiki.app.sidebar.InMemoryPageTreeStore
import io.hiki.app.sidebar.InMemorySidebarLocalSettings
import io.hiki.app.sidebar.PageId
import io.hiki.app.sidebar.SidebarController
import io.hiki.app.sidebar.SidebarNode
import io.hiki.app.theme.HikiTheme
import io.hiki.app.ui.TrackInputModality
import io.hiki.core.notifications.NotificationTarget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The Inbox in the shell (hiki/docs/ui-inbox.md) over the TEMPORARY in-memory repository, at density 1. */
@OptIn(ExperimentalTestApi::class)
class InboxUiTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun cancelScope() = scope.cancel()

    private val opened = mutableListOf<String>()

    /** The theme's `primary`, read inside the composition. */
    private var primary = androidx.compose.ui.graphics.Color.Unspecified

    private val navigator = object : InboxNavigator {
        override fun openPage(workspaceId: String, pageId: String, target: NotificationTarget?) {
            opened += "other:$workspaceId/$pageId"
        }
        override fun openSessions() {
            opened += "sessions"
        }
        override fun joinWorkspace(workspaceId: String) {
            opened += "join:$workspaceId"
        }
    }

    private fun DesktopComposeUiTest.shell(repository: InMemoryInboxRepository, railExpanded: Boolean = true): Pair<InboxController, SidebarController> {
        val inbox = InboxController(repository, scope, navigator).apply {
            currentWorkspaceId = InMemoryInboxRepository.ONTIC
            currentWorkspaceName = "Ontic Labs"
            currentUserName = "Jan"
        }
        lateinit var sidebar: SidebarController
        setContent {
            HikiTheme {
                primary = androidx.compose.material3.MaterialTheme.colorScheme.primary
                CompositionLocalProvider(LocalReducedMotion provides true, LocalInbox provides inbox) {
                    TrackInputModality {
                        val store = remember {
                            InMemoryPageTreeStore(
                                listOf(
                                    SidebarNode(PageId("p-start"), "Start", "inbox"),
                                    SidebarNode(PageId("p-roadmap"), "Q4 roadmap", "map"),
                                    SidebarNode(PageId("p-hiring"), "Hiring plan", null),
                                ),
                            )
                        }
                        val settings = remember { InMemorySidebarLocalSettings(initialRailExpanded = railExpanded) }
                        sidebar = remember { SidebarController(store, settings, PageId("p-start"), scope) }
                        AppShell(store, settings, sidebar, workspaceName = "Ontic Labs", shortcuts = remember { ShellShortcuts() })
                    }
                }
            }
        }
        waitForIdle()
        return inbox to sidebar
    }

    private fun DesktopComposeUiTest.paneStart(): Float = onNodeWithTag(ContentPaneTestTag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.left

    private fun now() = System.currentTimeMillis()

    @Test
    fun sidebarRowOpensTheDockedPanelThatPushesThePane() = runDesktopComposeUiTest(width = 1400, height = 900) {
        val repository = InMemoryInboxRepository(InMemoryInboxRepository.sampleItems(now()))
        val (inbox, _) = shell(repository)
        val unread = repository.state.value.items.count { it.unread }
        val before = paneStart()
        onNodeWithContentDescription("Inbox, $unread unread").performClick()
        waitForIdle()
        assertTrue(inbox.isOpen)
        onNodeWithTag(InboxTestTags.PANEL).assertExists()
        val after = paneStart()
        println("MEASURE | pane start pushed by | ${after - before} | expected 428")
        assertTrue(abs(after - before - 428f) <= 1f, "the docked panel pushes the pane by 428 dp: ${after - before}")
        val panel = onNodeWithTag(InboxTestTags.PANEL).fetchSemanticsNode().boundsInRoot
        assertTrue(abs(panel.width - 420f) <= 1f, "panel width ${panel.width}")
        // ✕ closes; the pane comes back.
        onNodeWithContentDescription("Close inbox").performClick()
        waitForIdle()
        assertFalse(inbox.isOpen)
        assertTrue(abs(paneStart() - before) <= 1f)
    }

    @Test
    fun mediumWindowsFloatThePanel() = runDesktopComposeUiTest(width = 760, height = 800) {
        val (inbox, _) = shell(InMemoryInboxRepository(InMemoryInboxRepository.sampleItems(now())))
        val before = paneStart()
        inbox.open()
        waitForIdle()
        onNodeWithTag(InboxTestTags.PANEL).assertExists()
        assertEquals(before, paneStart(), "floating: the pane stays where it was")
    }

    @Test
    fun expandFillsTheContentAndAnItemCollapsesItBack() = runDesktopComposeUiTest(width = 1400, height = 900) {
        val repository = InMemoryInboxRepository(InMemoryInboxRepository.sampleItems(now()))
        val (inbox, sidebar) = shell(repository)
        inbox.open()
        waitForIdle()
        val docked = paneStart()
        onNodeWithContentDescription("Expand inbox").performClick()
        waitForIdle()
        assertTrue(inbox.isExpanded)
        assertTrue(paneStart() < docked, "expanded: the pane is back at the rail")
        onNodeWithContentDescription("Collapse inbox").assertExists()
        // Opening an item (Q4 roadmap's thread) collapses to the panel and opens the page beside it.
        onAllNodesWithTag(InboxTestTags.ROW).onFirst().performClick()
        waitForIdle()
        assertTrue(inbox.isOpen)
        assertFalse(inbox.isExpanded)
        assertEquals("p-roadmap", sidebar.currentPageId.value?.value)
        assertTrue(repository.state.value.items.filter { it.id in setOf("n1", "n2") }.none { it.unread }, "the thread is read")
        // Esc from the panel closes it (focus in the inbox).
        inbox.expand()
        waitForIdle()
        onNodeWithTag(InboxTestTags.SEARCH).performClick()
        onNodeWithTag(InboxTestTags.SEARCH).performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        assertFalse(inbox.isExpanded, "Esc: expanded → panel")
        onNodeWithTag(InboxTestTags.SEARCH).performClick()
        onNodeWithTag(InboxTestTags.SEARCH).performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        assertFalse(inbox.isOpen, "Esc: panel → closed")
    }

    @Test
    fun searchTurnsAnAtIntoAPersonChip() = runDesktopComposeUiTest(width = 1400, height = 900) {
        val repository = InMemoryInboxRepository(InMemoryInboxRepository.sampleItems(now()), people = InMemoryInboxRepository.otherPeople)
        val (inbox, _) = shell(repository)
        inbox.open()
        waitForIdle()
        onNodeWithTag(InboxTestTags.SEARCH).performClick()
        onNodeWithTag(InboxTestTags.SEARCH).performTextInput("@ann")
        waitForIdle()
        onNodeWithTag(InboxTestTags.SUGGESTIONS).assertExists()
        onNodeWithTag(InboxTestTags.SEARCH).performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        onNodeWithContentDescription("@Anna Novak").assertExists()
        assertEquals(setOf("u-anna"), inbox.query().actorIds)
        // Anna's items: Q4 roadmap (thread with Ben's reply, from Anna's mention) and the resolved Jura thread.
        val rows = onAllNodesWithTag(InboxTestTags.ROW).fetchSemanticsNodes().size
        assertEquals(2, rows)
        // Backspace in the empty field removes the chip.
        onNodeWithTag(InboxTestTags.SEARCH).performKeyInput { pressKey(Key.Backspace) }
        waitForIdle()
        assertTrue(inbox.chips.isEmpty())
    }

    @Test
    fun wordsFindArchivedMatchesAfterTheResults() = runDesktopComposeUiTest(width = 1400, height = 900) {
        val (inbox, _) = shell(InMemoryInboxRepository(InMemoryInboxRepository.sampleItems(now())))
        inbox.open()
        waitForIdle()
        onNodeWithTag(InboxTestTags.SEARCH).performClick()
        onNodeWithTag(InboxTestTags.SEARCH).performTextInput("launch")
        waitForIdle()
        onNodeWithText("Archived · 1").assertExists()
        onAllNodesWithTag(InboxTestTags.ROW).assertCountEquals(3)
        onNodeWithTag(InboxTestTags.SEARCH).performTextInput(" zebra")
        waitForIdle()
        onNodeWithText("No notifications match").assertExists()
        onNodeWithText("Clear search").performClick()
        waitForIdle()
        assertFalse(inbox.isSearching)
    }

    @Test
    fun filtersAndEmptyStates() = runDesktopComposeUiTest(width = 1400, height = 900) {
        val repository = InMemoryInboxRepository(InMemoryInboxRepository.sampleItems(now()))
        val (inbox, _) = shell(repository)
        inbox.open()
        waitForIdle()
        onNode(hasText("Mentions")).performClick()
        waitForIdle()
        assertTrue(inbox.mentionsOnly)
        onAllNodesWithTag(InboxTestTags.ROW).assertCountEquals(3)
        onNodeWithContentDescription("Mark all as read").performClick()
        waitForIdle()
        onNode(hasText("Unread")).performClick()
        waitForIdle()
        onNodeWithText("No unread mentions").assertExists()
        onNodeWithText("Clear filters").performClick()
        waitForIdle()
        assertFalse(inbox.unreadOnly || inbox.mentionsOnly)
        assertTrue(repository.calls.any { it.startsWith("markAllRead:") }, repository.calls.toString())
    }

    @Test
    fun keyboardMovesArchivesAndTogglesRead() = runDesktopComposeUiTest(width = 1400, height = 900) {
        val repository = InMemoryInboxRepository(InMemoryInboxRepository.sampleItems(now()))
        val (inbox, _) = shell(repository)
        inbox.open()
        waitForIdle()
        onNodeWithTag(InboxTestTags.SEARCH).performClick()
        onNodeWithTag(InboxTestTags.SEARCH).performKeyInput { pressKey(Key.DirectionDown) }
        waitForIdle()
        assertTrue(inbox.focusedRowKey?.contains("t1") == true, "↓ from the field: the first row (${inbox.focusedRowKey})")
        val first = inbox.focusedRowKey
        onAllNodesWithTag(InboxTestTags.ROW).onFirst().performKeyInput { pressKey(Key.DirectionDown) }
        waitForIdle()
        assertTrue(inbox.focusedRowKey != first)
        onAllNodesWithTag(InboxTestTags.ROW)[1].performKeyInput { pressKey(Key.U) }
        waitForIdle()
        assertFalse(repository.state.value.items.first { it.id == "n3" }.unread, "U marks the hiring row read")
        onAllNodesWithTag(InboxTestTags.ROW)[1].performKeyInput { pressKey(Key.E) }
        waitForIdle()
        assertTrue(repository.state.value.items.first { it.id == "n3" }.archived, "E archives it")
    }

    @Test
    fun invitationOpensTheJoinDialog() = runDesktopComposeUiTest(width = 1400, height = 900) {
        val (inbox, _) = shell(InMemoryInboxRepository(InMemoryInboxRepository.sampleItems(now())))
        inbox.open()
        waitForIdle()
        val invitation = hasTestTag(InboxTestTags.ROW) and hasContentDescription("invited you", substring = true)
        onNodeWithTag(InboxTestTags.LIST).performScrollToNode(invitation)
        onNode(invitation).performClick()
        waitForIdle()
        onNodeWithText("Join Garden club?").assertExists()
        onNodeWithText("Join").performClick()
        waitForIdle()
        assertEquals(listOf("join:${InMemoryInboxRepository.GARDEN}"), opened)
    }

    @Test
    fun collapsedRailShowsTheInboxItem() = runDesktopComposeUiTest(width = 1400, height = 900) {
        val repository = InMemoryInboxRepository(InMemoryInboxRepository.sampleItems(now()))
        val (inbox, _) = shell(repository, railExpanded = false)
        onNodeWithContentDescription("Inbox, ${repository.state.value.items.count { it.unread }} unread", substring = true).performClick()
        waitForIdle()
        assertTrue(inbox.isOpen)
    }

    @Test
    fun phoneIsAFullScreenDestinationAndTheMenuButtonCarriesTheCount() = runDesktopComposeUiTest(width = 412, height = 900) {
        val repository = InMemoryInboxRepository(InMemoryInboxRepository.sampleItems(now()))
        val (inbox, _) = shell(repository)
        val unread = repository.state.value.items.count { it.unread }
        onNodeWithContentDescription("Open sidebar, $unread unread in Inbox").assertExists()
        inbox.open()
        waitForIdle()
        onNodeWithContentDescription("Back").assertExists()
        onNodeWithContentDescription("Expand inbox").assertDoesNotExist()
        onAllNodesWithTag(InboxTestTags.ROW).onFirst().performClick()
        waitForIdle()
        assertFalse(inbox.isOpen, "opening an item closes the phone inbox")
    }

    /**
     * ui-inbox.md "Row": a row with nothing under its first line centres the text on the avatar (both centred in the
     * row); an unread row's avatar is `primary` (no unread dot). Measured, not eyeballed.
     */
    @Test
    fun oneLineRowsAreCentredAndUnreadAvatarsArePrimary() = runDesktopComposeUiTest(width = 1400, height = 900) {
        // "Mira shared this page with you · Can edit": no quote, no excerpt; made unread for the colour check.
        val items = InMemoryInboxRepository.sampleItems(now()).map { if (it.id == "n7") it.copy(readAt = null) else it }
        val (inbox, _) = shell(InMemoryInboxRepository(items))
        inbox.open()
        waitForIdle()
        val shared = hasTestTag(InboxTestTags.ROW) and hasContentDescription("shared this page", substring = true)
        onNodeWithTag(InboxTestTags.LIST).performScrollToNode(shared)
        waitForIdle()
        val row = onNode(shared).fetchSemanticsNode().boundsInRoot
        fun indexInRow(tag: String) = onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes()
            .indexOfFirst { it.boundsInRoot.top >= row.top - 0.5f && it.boundsInRoot.bottom <= row.bottom + 0.5f }
        val textIndex = indexInRow(InboxTestTags.ROW_TEXT)
        val avatarIndex = indexInRow(InboxTestTags.ROW_AVATAR)
        val text = onAllNodesWithTag(InboxTestTags.ROW_TEXT, useUnmergedTree = true)[textIndex].fetchSemanticsNode().boundsInRoot
        val avatarNode = onAllNodesWithTag(InboxTestTags.ROW_AVATAR, useUnmergedTree = true)[avatarIndex]
        val avatar = avatarNode.fetchSemanticsNode().boundsInRoot
        println("MEASURE | one-line row ${row.top}-${row.bottom} | text ${text.top}-${text.bottom} | avatar ${avatar.top}-${avatar.bottom}")
        assertTrue(abs(text.center.y - row.center.y) <= 0.5f, "the text is centred in the row: ${text.center.y} vs ${row.center.y}")
        assertTrue(abs(avatar.center.y - row.center.y) <= 0.5f, "the avatar is centred in the row: ${avatar.center.y} vs ${row.center.y}")
        assertTrue(abs(text.center.y - avatar.center.y) <= 0.5f, "the text is centred on the avatar")
        // The unread avatar's circle (left of the initials) is `primary`.
        val pixels = avatarNode.captureToImage().toPixelMap()
        val sample = pixels[4, pixels.height / 2]
        val expected = primary
        assertTrue(
            abs(sample.red - expected.red) < 0.02f && abs(sample.green - expected.green) < 0.02f && abs(sample.blue - expected.blue) < 0.02f,
            "the unread avatar is primary: $sample vs $expected",
        )
    }
}
