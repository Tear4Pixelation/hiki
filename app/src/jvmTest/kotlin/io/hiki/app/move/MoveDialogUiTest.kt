package io.hiki.app.move

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runDesktopComposeUiTest
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.sidebar.PageChangeAccess
import io.hiki.app.sidebar.PageId
import io.hiki.app.sidebar.SidebarNode
import io.hiki.app.theme.HikiTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class MoveDialogUiTest {
    private val tree = listOf(
        SidebarNode(PageId("inbox"), "Inbox", "inbox"),
        SidebarNode(PageId("reading"), "Reading list", "menu_book", listOf(SidebarNode(PageId("dune"), "Dune", "book"))),
    )

    @Test
    fun pickAnotherWorkspaceThenAgentsPopupThenReviewThenMove() = runDesktopComposeUiTest(width = 1000, height = 900) {
        val backend = StubMoveBackend()
        var done: MoveResult? = null
        var movedHere: String? = null
        setContent {
            HikiTheme {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    val scope = rememberCoroutineScope()
                    val state = remember {
                        MoveDialogState(
                            backend = backend,
                            scope = scope,
                            sourceName = "Jan Novak",
                            rootPageIds = listOf("reading"),
                            singleTitle = "Reading list",
                            sourceDestinations = MoveLists.source(tree, setOf(PageId("reading")), PageChangeAccess.Unrestricted, emptyMap()),
                            sourceRecents = emptyList(),
                            onMoveHere = { movedHere = it },
                            onDone = { done = it },
                        )
                    }
                    MoveDialog(state, onDismiss = {})
                }
            }
        }
        waitForIdle()
        onNodeWithTag("move-title").assertTextEquals("Move “Reading list” to…")
        onNodeWithTag("move-workspace-name", useUnmergedTree = true).assertTextEquals("Jan Novak")
        onNodeWithText("Personal").assertIsDisplayed()
        onNodeWithTag("move-row-inbox").assertIsDisplayed()
        // Alignment (mockup): the field, the chips and the rows share the 24 dp content edge; the dialog is 560 dp wide.
        val card = onNodeWithTag("move-dialog").fetchSemanticsNode().boundsInRoot
        val field = onNodeWithTag("move-workspace-field").fetchSemanticsNode().boundsInRoot
        val chip = onNodeWithTag("move-tags-chip").fetchSemanticsNode().boundsInRoot
        val row = onNodeWithTag("move-row-inbox").fetchSemanticsNode().boundsInRoot
        val density = density.density
        assertEquals(560f, card.width / density, 0.5f)
        assertEquals(24f, (field.left - card.left) / density, 0.5f)
        assertEquals(24f, (chip.left - card.left) / density, 0.5f)
        assertEquals(24f, (row.left - card.left) / density, 0.5f)
        assertEquals(56f, field.height / density, 0.5f)

        onNodeWithTag("move-workspace-field").performClick()
        waitForIdle()
        onNodeWithText("Move to another workspace").assertIsDisplayed()
        onNodeWithTag("move-workspace-${StubMoveBackend.ONTIC}").performClick()
        waitForIdle()
        onNodeWithTag("move-workspace-name", useUnmergedTree = true).assertTextEquals("Ontic Labs")
        onNodeWithTag("move-picker-support").assertTextEquals("Another workspace. You’ll see what changes before anything moves.")

        onNodeWithTag("move-row-research").performClick()
        waitForIdle()
        onNodeWithTag("move-conflict-title").assertTextEquals("Agents aren’t allowed in Ontic Labs")
        onNodeWithTag("move-conflict-confirm").performClick()
        waitForIdle()

        onNodeWithTag("move-review-title").assertTextEquals("Move to Ontic Labs?")
        onNodeWithText("Ontic Labs › Research").assertIsDisplayed()
        onNodeWithTag("move-subject-a-claude").assertExists()
        onNodeWithTag("move-review-confirm").performClick()
        waitForIdle()

        assertEquals(StubMoveBackend.ONTIC, done?.targetWorkspaceId)
        assertEquals(null, movedHere)
        assertTrue(backend.calls.contains("commit:${StubMoveBackend.ONTIC}"))
    }

    private fun androidx.compose.ui.test.ComposeUiTest.showDialog(backend: StubMoveBackend, mode: MoveVerb, onDone: (MoveResult) -> Unit = {}) {
        setContent {
            HikiTheme {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    val scope = rememberCoroutineScope()
                    val state = remember {
                        MoveDialogState(
                            backend = backend,
                            scope = scope,
                            sourceName = "Jan Novak",
                            rootPageIds = listOf("reading"),
                            singleTitle = "Reading list",
                            sourceDestinations = MoveLists.source(tree, setOf(PageId("reading")), PageChangeAccess.Unrestricted, emptyMap()),
                            sourceRecents = emptyList(),
                            onMoveHere = {},
                            onDone = onDone,
                            mode = mode,
                        )
                    }
                    MoveDialog(state, onDismiss = {})
                }
            }
        }
        waitForIdle()
    }

    @Test
    fun copyToOpensWithOnlyTheFieldThenListsAfterAPick() = runDesktopComposeUiTest(width = 1000, height = 900) {
        val backend = StubMoveBackend()
        var done: MoveResult? = null
        showDialog(backend, MoveVerb.Copy) { done = it }
        onNodeWithTag("move-title").assertTextEquals("Copy “Reading list” to…")
        // Only the empty field: no chips, no list, no count.
        onNodeWithTag("move-workspace-empty", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithTag("move-tags-chip").assertDoesNotExist()
        onNodeWithTag("move-list").assertDoesNotExist()
        onNodeWithTag("move-row-inbox").assertDoesNotExist()
        val density = density.density
        val card = onNodeWithTag("move-dialog").fetchSemanticsNode().boundsInRoot
        val field = onNodeWithTag("move-workspace-field").fetchSemanticsNode().boundsInRoot
        assertEquals(560f, card.width / density, 0.5f)
        assertEquals(24f, (field.left - card.left) / density, 0.5f)
        assertEquals(56f, field.height / density, 0.5f)
        // The label rests where the value goes: 16 dp from the field's start (M3 filled field without a leading icon).
        val label = onNodeWithTag("move-workspace-empty", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertEquals(16f, (label.left - field.left) / density, 0.5f)

        // The menu offers only the other workspaces.
        onNodeWithTag("move-workspace-field").performClick()
        waitForIdle()
        onNodeWithText("Copy to another workspace").assertIsDisplayed()
        onNodeWithText("This workspace").assertDoesNotExist()
        onNodeWithTag("move-workspace-${StubMoveBackend.SOURCE_ID}").assertDoesNotExist()
        onNodeWithTag("move-workspace-${StubMoveBackend.ONTIC}").performClick()
        waitForIdle()

        onNodeWithTag("move-workspace-name", useUnmergedTree = true).assertTextEquals("Ontic Labs")
        onNodeWithTag("move-tags-chip").assertIsDisplayed()
        onNodeWithTag("move-row-research").assertIsDisplayed()
        val chip = onNodeWithTag("move-tags-chip").fetchSemanticsNode().boundsInRoot
        val row = onNodeWithTag("move-row-research").fetchSemanticsNode().boundsInRoot
        val grownCard = onNodeWithTag("move-dialog").fetchSemanticsNode().boundsInRoot
        assertEquals(24f, (chip.left - grownCard.left) / density, 0.5f)
        assertEquals(24f, (row.left - grownCard.left) / density, 0.5f)
        // The top edge stays put while the card grows.
        assertEquals(card.top, grownCard.top, 0.5f)

        // A copy carries no shares or agents here: straight to the review, then Copy.
        onNodeWithTag("move-row-research").performClick()
        waitForIdle()
        onNodeWithTag("move-review-title").assertTextEquals("Copy to Ontic Labs?")
        onNodeWithTag("move-review-confirm").performClick()
        waitForIdle()
        assertEquals(MoveVerb.Copy, done?.verb)
        assertTrue(MoveTexts.doneText(done!!, "Reading list", 1).startsWith("Copied “Reading list” to Ontic Labs"))
        assertTrue(backend.calls.contains("commit:${StubMoveBackend.ONTIC}"))
    }

    private fun androidx.compose.ui.test.ComposeUiTest.openReview(workspaceId: String, row: String) {
        onNodeWithTag("move-workspace-field").performClick()
        waitForIdle()
        onNodeWithTag("move-workspace-$workspaceId").performClick()
        waitForIdle()
        onNodeWithTag("move-row-$row").performClick()
        waitForIdle()
    }

    @Test
    fun savedViewsSectionTogglesAndFollowsTheTypeChoice() = runDesktopComposeUiTest(width = 1000, height = 900) {
        val backend = StubMoveBackend()
        showDialog(backend, MoveVerb.Move)
        openReview(StubMoveBackend.ARCHIVE, "y2024")
        onNodeWithTag("move-review-title").assertTextEquals("Move to Archive?")
        onNodeWithText("Saved views").performScrollTo().assertIsDisplayed()
        onNodeWithTag("move-saved-view-sv-reading-now").assertExists()
        onNodeWithText("Board · a tab on “Reading list”").assertExists()
        onNodeWithText("Table · a tab on “Reading list” and 2 other pages").assertExists()
        onNodeWithText("Table · a view of Book").assertExists()
        assertEquals(3, onAllNodesWithText("Copied").fetchSemanticsNodes().size)
        val switchRow = onNodeWithTag("move-saved-views-row").performScrollTo()
        switchRow.assertIsOn().assertIsEnabled()
        onNodeWithTag("move-saved-views-text", useUnmergedTree = true).assertTextEquals(
            "Copies go to Archive, and the moved tables use them. Jan Novak keeps its own, so other pages still show them. “Unread Books” comes along with Book 2.",
        )
        // Every text of the section shares one start edge: the rows' headlines, the switch row's headline and text.
        val viewHeadline = onNodeWithText("Reading now").fetchSemanticsNode().boundsInRoot
        val switchHeadline = onNodeWithText("Bring copies of saved views", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val switchText = onNodeWithTag("move-saved-views-text", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertEquals(viewHeadline.left, switchHeadline.left, 0.5f)
        assertEquals(viewHeadline.left, switchText.left, 0.5f)

        // The type choice updates the rows and the text live.
        onNodeWithTag("move-type-t-book-KeepAsProperties").performScrollTo().performClick()
        waitForIdle()
        onNodeWithText("Stays here").assertExists()
        assertEquals(2, onAllNodesWithText("Copied").fetchSemanticsNodes().size)
        onNodeWithTag("move-saved-views-text", useUnmergedTree = true).assertTextContains("“Unread Books” stays: Book doesn’t come along.", substring = true)

        // The whole row toggles.
        onNodeWithTag("move-saved-views-row").performScrollTo().performClick()
        waitForIdle()
        onNodeWithTag("move-saved-views-row").assertIsOff()
        assertEquals(2, onAllNodesWithText("This table only").fetchSemanticsNodes().size)
        onNodeWithTag("move-saved-views-text", useUnmergedTree = true)
            .assertTextEquals("The tabs keep their setup as views of their table only. Jan Novak keeps every saved view.")
        onNodeWithTag("move-review-confirm").performClick()
        waitForIdle()
        assertEquals(false, backend.lastChoices?.bringSavedViews)
    }

    @Test
    fun savedViewsSwitchIsDisabledWithoutTheRight() = runDesktopComposeUiTest(width = 1000, height = 900) {
        showDialog(StubMoveBackend(), MoveVerb.Copy)
        openReview(StubMoveBackend.DESIGN, "brand")
        val switchRow = onNodeWithTag("move-saved-views-row").performScrollTo()
        switchRow.assertIsOff().assertIsNotEnabled()
        switchRow.performClick()
        waitForIdle()
        onNodeWithTag("move-saved-views-row").assertIsOff()
        onNodeWithTag("move-saved-views-text", useUnmergedTree = true).assertTextEquals(
            "Only admins and editors of Design Team add saved views. The tabs keep their setup as views of their table only.",
        )
    }

    @Test
    fun noSavedViewsNoSection() = runDesktopComposeUiTest(width = 1000, height = 900) {
        showDialog(StubMoveBackend(withSavedViews = false), MoveVerb.Move)
        openReview(StubMoveBackend.ARCHIVE, "y2024")
        onNodeWithTag("move-review-title").assertTextEquals("Move to Archive?")
        onNodeWithText("Saved views").assertDoesNotExist()
        onNodeWithTag("move-saved-views-row").assertDoesNotExist()
    }

    @Test
    fun moveToShowsOtherWorkspacesDisabledForMembers() = runDesktopComposeUiTest(width = 1000, height = 900) {
        val backend = StubMoveBackend(sourcePersonal = false, verbOut = MoveVerb.Copy)
        showDialog(backend, MoveVerb.Move)
        onNodeWithTag("move-title").assertTextEquals("Move “Reading list” to…")
        onNodeWithTag("move-row-inbox").assertIsDisplayed()
        onNodeWithTag("move-workspace-field").performClick()
        waitForIdle()
        onNodeWithText("Move to another workspace").assertIsDisplayed()
        onNodeWithTag("move-workspace-${StubMoveBackend.ONTIC}").assertIsNotEnabled()
        onNodeWithTag("move-menu-note", useUnmergedTree = true).assertTextEquals("Only admins can move pages out of Jan Novak. Use Copy to…")
        onNodeWithTag("move-workspace-${StubMoveBackend.ONTIC}").performClick()
        waitForIdle()
        onNodeWithTag("move-workspace-name", useUnmergedTree = true).assertTextEquals("Jan Novak")
    }
}
