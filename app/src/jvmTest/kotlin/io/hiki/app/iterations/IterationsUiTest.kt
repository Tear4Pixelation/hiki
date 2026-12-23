package io.hiki.app.iterations

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runDesktopComposeUiTest
import io.hiki.app.shell.PHONE_PAGE_MENU_TAG
import io.hiki.app.HikiApp
import io.hiki.app.SessionState
import io.hiki.app.data.HikiSession
import io.hiki.app.data.InMemoryKeyValueStorage
import io.hiki.app.shell.ShellShortcuts
import io.hiki.app.sidebar.PlainSidebarIdentity
import io.hiki.core.iterations.IterationId
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import io.hiki.storage.openDesktopStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Iterations in the whole app (docs/ui-iterations.md) over the UI's TEMPORARY fake backend: the top bar's button and
 * the panel, the Save dialog (message required), an old iteration read-only with its ways out (back arrow, Esc), the
 * comparison with a block restored and undone, the whole page restored and undone, and the phone's full-screen list
 * with its "← message" bar.
 */
@OptIn(ExperimentalTestApi::class)
class IterationsUiTest {
    private val directory = File("build/test-tmp/iterations-ui-${System.nanoTime()}").apply { mkdirs() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val sessions = ArrayList<HikiSession>()

    private val pageTexts = listOf(
        "# Welcome to the team",
        "Your first week starts with the laptop setup and accounts.",
        "Meet your buddy on Tuesday for a coffee and questions.",
        "Read the handbook before Friday afternoon please.",
        "Ask in the team channel when something is unclear.",
    )

    @AfterTest
    fun tearDown() {
        runBlocking { sessions.forEach { runCatching { it.close() } } }
        scope.cancel()
        directory.deleteRecursively()
    }

    /** A workspace with one page of [pageTexts], open. */
    private fun session(): Pair<HikiSession, PageId> = runBlocking {
        val session = HikiSession.open(openDesktopStore(directory, "iterations.db"), InMemoryKeyValueStorage(), scope)
        sessions.add(session)
        val pageId = assertNotNull(session.pageTree.createPage(null))
        session.pageTree.rename(pageId, "Onboarding plan")
        val corePage = PageId(pageId.value)
        val positions = FractionalIndex.nBetween(null, null, pageTexts.size)
        session.store.writer.submit(pageTexts.mapIndexed { index, text -> Change.BlockCreate(BlockId.generate(), corePage, positions[index], text) })
        session.controller.open(pageId)
        session to corePage
    }

    private fun ComposeUiTest.showApp(session: HikiSession) {
        setContent { WithFakeIterations { HikiApp(SessionState.Ready(session), androidx.compose.runtime.remember { ShellShortcuts() }, sidebarIdentity = PlainSidebarIdentity("Team wiki")) } }
        waitForIdle()
        waitUntil(timeoutMillis = 10_000) {
            onAllNodesWithTag(IterationsTestTags.TOP_BAR_BUTTON).fetchSemanticsNodes().isNotEmpty() ||
                onAllNodesWithTag(PHONE_PAGE_MENU_TAG).fetchSemanticsNodes().isNotEmpty()
        }
    }

    /** Phones: Iterations is in the top bar's ⋮. */
    private fun ComposeUiTest.openPhoneList() {
        onNodeWithTag(PHONE_PAGE_MENU_TAG).performClick()
        waitForText("Iterations")
        onNodeWithText("Iterations").performClick()
    }

    private fun ComposeUiTest.waitForTag(tag: String) = waitUntil(timeoutMillis = 10_000) { onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }

    private fun ComposeUiTest.waitForText(text: String, substring: Boolean = false) =
        waitUntil(timeoutMillis = 10_000) { onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty() }

    private fun ComposeUiTest.waitGone(tag: String) = waitUntil(timeoutMillis = 10_000) { onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty() }

    private fun row(pageId: PageId, demo: String) = IterationsTestTags.row(IterationId("demo-$demo-${pageId.value}"))

    private fun texts(session: HikiSession): List<String> = assertNotNull(session.editing.current).blocks.map { it.text }

    private fun ComposeUiTest.openPanel(pageId: PageId) {
        onNodeWithTag(IterationsTestTags.TOP_BAR_BUTTON).performClick()
        waitForTag(IterationsTestTags.PANEL)
        waitForTag(row(pageId, "i2"))
    }

    private fun SemanticsNodeInteraction.pressEscape() = performKeyInput { pressKey(Key.Escape) }

    @Test
    fun theTopBarButtonTogglesThePanelWithNowAndTheHistory() = runDesktopComposeUiTest(width = 1280, height = 800) {
        val (session, pageId) = session()
        showApp(session)
        openPanel(pageId)
        onNodeWithTag(IterationsTestTags.NOW_ROW).assertExists()
        onNodeWithText("Draft for review").assertExists()
        onNodeWithText("Published v2.3").assertExists()
        onNodeWithTag(row(pageId, "i2")).assertExists()
        onNodeWithTag(IterationsTestTags.TOP_BAR_BUTTON).performClick()
        waitGone(IterationsTestTags.PANEL)
    }

    @Test
    fun saveNeedsAMessageAndAddsTheIterationOnTop() = runDesktopComposeUiTest(width = 1280, height = 800) {
        val (session, pageId) = session()
        showApp(session)
        openPanel(pageId)
        onNodeWithTag(IterationsTestTags.NOW_SAVE).performClick()
        waitForTag(IterationDialogTags.SAVE)
        // Decision 3 (user): the message is required.
        onNodeWithTag(IterationDialogTags.SAVE_CONFIRM).assertIsNotEnabled()
        onNodeWithTag(IterationDialogTags.SAVE_FIELD).performTextInput("   ")
        waitForIdle()
        onNodeWithTag(IterationDialogTags.SAVE_CONFIRM).assertIsNotEnabled()
        onNodeWithTag(IterationDialogTags.SAVE_FIELD).performTextInput("Checkpoint before review")
        waitForIdle()
        onNodeWithTag(IterationDialogTags.SAVE_CONFIRM).assertIsEnabled().performClick()
        waitGone(IterationDialogTags.SAVE)
        waitForText("Checkpoint before review")
        // The panel is open: the snackbar says so without "Show".
        waitForText("Iteration saved “Checkpoint before review”")
    }

    @Test
    fun anOldIterationIsReadOnlyAndEscOrTheBackArrowLeaveIt() = runDesktopComposeUiTest(width = 1280, height = 800) {
        val (session, pageId) = session()
        showApp(session)
        openPanel(pageId)
        onNodeWithTag(row(pageId, "i2")).performClick()
        waitForTag(IterationsTestTags.BANNER)
        waitForTag(IterationsTestTags.SNAPSHOT_VIEW)
        // The old wording and the removed paragraph show; the page underneath is unchanged.
        waitForText("Notes from the kickoff meeting go here.")
        assertEquals(pageTexts, texts(session))
        onNodeWithTag(IterationsTestTags.BANNER).pressEscape()
        waitGone(IterationsTestTags.BANNER)
        waitForText("Read the handbook before Friday afternoon please.")

        onNodeWithTag(row(pageId, "i2")).performClick()
        waitForTag(IterationsTestTags.BANNER)
        onNodeWithTag(IterationsTestTags.BANNER_BACK).performClick()
        waitGone(IterationsTestTags.BANNER)
        assertEquals(pageTexts, texts(session))
    }

    @Test
    fun theComparisonRestoresOneBlockAndUndoTakesItBack() = runDesktopComposeUiTest(width = 1280, height = 800) {
        val (session, pageId) = session()
        showApp(session)
        openPanel(pageId)
        onNodeWithTag(row(pageId, "i2")).performClick()
        waitForTag(IterationsTestTags.BANNER)
        onNodeWithTag(IterationsTestTags.BANNER_CHANGES).performClick()
        waitForTag(IterationsTestTags.DIFF_VIEW)
        waitForTag(IterationsTestTags.DIFF_SUMMARY)
        // 1280 dp leaves no room for the panel beside the page: over it, the panel steps aside for the view.
        onNodeWithTag(IterationsTestTags.PANEL).assertDoesNotExist()
        waitForTag(IterationsTestTags.BLOCK_RESTORE)
        onNodeWithText("Hide changes").assertExists()
        val restoreButtons = onAllNodesWithTag(IterationsTestTags.BLOCK_RESTORE)
        assertTrue(restoreButtons.fetchSemanticsNodes().isNotEmpty(), "each change has its restore action")
        restoreButtons[0].performClick()
        waitForText("Block restored")
        waitUntil(timeoutMillis = 10_000) { texts(session) != pageTexts }
        onNodeWithText("Undo").performClick()
        waitUntil(timeoutMillis = 10_000) { texts(session) == pageTexts }
    }

    @Test
    fun restoringThePageIsOneStepWithUndo() = runDesktopComposeUiTest(width = 1280, height = 800) {
        val (session, pageId) = session()
        showApp(session)
        openPanel(pageId)
        onNodeWithTag(row(pageId, "i2")).performClick()
        waitForTag(IterationsTestTags.BANNER)
        onNodeWithTag(IterationsTestTags.BANNER_RESTORE).performClick()
        waitForTag(IterationDialogTags.RESTORE)
        onNodeWithTag(IterationDialogTags.RESTORE_CONFIRM).performClick()
        waitGone(IterationDialogTags.RESTORE)
        waitForText("Restored “Outline”")
        // Back on the page with the old text, and "Before restoring" saved first.
        waitGone(IterationsTestTags.BANNER)
        waitUntil(timeoutMillis = 10_000) { "Notes from the kickoff meeting go here." in texts(session) }
        assertNotEquals(pageTexts, texts(session))
        waitForText("Before restoring", substring = true)
        onNodeWithText("Undo").performClick()
        waitUntil(timeoutMillis = 10_000) { texts(session) == pageTexts }
    }

    @Test
    fun anUnpublishedVersionShowsItsNeutralBadgeAndKeep() = runDesktopComposeUiTest(width = 1280, height = 800) {
        val (session, pageId) = session()
        var fake: FakeIterationsBackend? = null
        setContent {
            WithFakeIterations(onBackend = { fake = it }) {
                HikiApp(SessionState.Ready(session), androidx.compose.runtime.remember { ShellShortcuts() }, sidebarIdentity = PlainSidebarIdentity("Team wiki"))
            }
        }
        waitForTag(IterationsTestTags.TOP_BAR_BUTTON)
        openPanel(pageId)
        val unpublishedId = IterationId("unpublished-v2")
        assertNotNull(fake).add(
            IterationEntry(
                id = unpublishedId, pageId = pageId, message = "v2.0", kind = io.hiki.core.iterations.IterationKind.Published,
                author = IterationAuthor("jan", "Jan"), createdAt = System.currentTimeMillis(), counts = io.hiki.core.iterations.ChangeCounts(1, 0, 0),
                byteSize = 1_000, availableOffline = true, canEditMessage = true, canDelete = true, unpublished = true,
            ),
            snapshot = null,
        )
        waitForTag(IterationsTestTags.row(unpublishedId))
        val row = onNodeWithTag(IterationsTestTags.row(unpublishedId))
        row.assert(androidx.compose.ui.test.hasText("Unpublished", substring = true))
        row.assert(androidx.compose.ui.test.hasText("v2.0", substring = true))
        // The live Published one keeps its own title.
        onNodeWithText("Published v2.3", substring = true).assertExists()
        // Unpublished ones expire like automatic ones: the menu offers Keep, and Delete is enabled.
        val rowBounds = onNodeWithTag(IterationsTestTags.row(unpublishedId)).fetchSemanticsNode().boundsInRoot
        val menus = onAllNodesWithTag(IterationsTestTags.ROW_MENU)
        val index = menus.fetchSemanticsNodes().indexOfFirst { node -> node.boundsInRoot.center.y in rowBounds.top..rowBounds.bottom }
        assertTrue(index >= 0, "the row's ⋮")
        menus[index].performClick()
        waitForIdle()
        onNodeWithText("Keep").assertExists()
        onNodeWithText("Unpublished ones go after 90 days").assertExists()
    }

    @Test
    fun phoneDialogsDockToTheBottom() = runDesktopComposeUiTest(width = 400, height = 800) {
        val (session, pageId) = session()
        showApp(session)
        openPhoneList()
        waitForTag(row(pageId, "i2"))
        onNodeWithTag(IterationsTestTags.NOW_SAVE).performClick()
        waitForTag(IterationDialogTags.SAVE)
        // After the opening motion (fade and scale from the top).
        mainClock.advanceTimeBy(2_000)
        waitForIdle()
        val bounds = onNodeWithTag(IterationDialogTags.SAVE).fetchSemanticsNode().boundsInRoot
        // Full width and on the window's bottom edge (no keyboard in tests), not centred.
        assertEquals(0f, bounds.left)
        assertEquals(400f, bounds.right)
        // The tagged area is inside the card's 16 dp bottom padding: the card itself sits on the edge.
        assertEquals(784f, bounds.bottom)
    }

    @Test
    fun desktopDialogsStayCentred() = runDesktopComposeUiTest(width = 1280, height = 800) {
        val (session, pageId) = session()
        showApp(session)
        openPanel(pageId)
        onNodeWithTag(IterationsTestTags.NOW_SAVE).performClick()
        waitForTag(IterationDialogTags.SAVE)
        val bounds = onNodeWithTag(IterationDialogTags.SAVE).fetchSemanticsNode().boundsInRoot
        assertTrue(bounds.bottom < 800f && bounds.left > 0f, "centred: $bounds")
    }

    @Test
    fun phonesShowTheListFullScreenAndTheOldViewWithABackBar() = runDesktopComposeUiTest(width = 400, height = 800) {
        val (session, pageId) = session()
        showApp(session)
        openPhoneList()
        waitForTag(IterationsTestTags.PHONE_LIST)
        onNodeWithTag(IterationsTestTags.PANEL).assertDoesNotExist()
        waitForTag(row(pageId, "i2"))
        onNodeWithTag(row(pageId, "i2")).performClick()
        waitForTag(IterationsTestTags.BANNER)
        // The bar is "← Outline"; the banner has no back arrow of its own.
        onNodeWithTag(IterationsTestTags.PHONE_BAR_BACK).assertExists()
        onNodeWithTag(IterationsTestTags.BANNER_BACK).assertDoesNotExist()
        onNodeWithTag(IterationsTestTags.PHONE_LIST).assertDoesNotExist()
        // Back returns to the list the view came from, then to the page.
        onNodeWithTag(IterationsTestTags.PHONE_BAR_BACK).performClick()
        waitForTag(IterationsTestTags.PHONE_LIST)
        onNodeWithTag(IterationsTestTags.BANNER).assertDoesNotExist()
        onNodeWithTag(IterationsTestTags.CLOSE).performClick()
        waitGone(IterationsTestTags.PHONE_LIST)
        onNodeWithTag(PHONE_PAGE_MENU_TAG).assertExists()
        assertEquals(pageTexts, texts(session))
    }
}
