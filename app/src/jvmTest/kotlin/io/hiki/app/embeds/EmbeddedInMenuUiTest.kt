package io.hiki.app.embeds

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.rightClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.editor.BLOCK_HANDLE_TAG
import io.hiki.app.editor.EMBEDDED_IN_BRACKET_TAG
import io.hiki.app.editor.EmbeddedInState
import io.hiki.app.editor.EmbeddedInTarget
import io.hiki.app.editor.PageEditorState
import io.hiki.app.theme.HikiTheme
import io.hiki.app.ui.menu.CONTEXT_MENU_TAG
import io.hiki.core.embeds.EmbedBracket
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * "Embedded in" (docs/embeds.md §13, decided 2026-12-04): the bracket is a quiet marker (hover only, clicks pass
 * through to what lies under it), and the block menus (⋮, right-click) of every block in an embedded stretch have
 * "Embedded in N pages ›" with the pages as a submenu.
 */
@OptIn(ExperimentalTestApi::class)
class EmbeddedInMenuUiTest {
    private val fixture = EmbedFixture("embedded-in-menu")

    @AfterTest
    fun cleanUp() = fixture.close()

    /** The source page (its blocks 1–3 embedded on the host), shown with [onOpenPage]. */
    private fun ComposeUiTest.openSource(onOpenPage: (PageId) -> Unit = {}): PageEditorState {
        fixture.open { source -> listOf("Notes", EmbedFixture.embedText(fixture.sourceId, source, 1, 3)) }
        val sourceEditor = runBlocking { fixture.editing.open(fixture.sourceId) }
        showPage(fixture, sourceEditor, onOpenPage = onOpenPage)
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasTestTag(EMBEDDED_IN_BRACKET_TAG)).fetchSemanticsNodes().isNotEmpty() }
        return sourceEditor
    }

    /** The ⋮ handle of the source page's block [index] (handles from the top, one per row). */
    private fun ComposeUiTest.handleOf(index: Int): SemanticsNodeInteraction {
        val handles = onAllNodes(hasTestTag(BLOCK_HANDLE_TAG), useUnmergedTree = true)
        val byTop = handles.fetchSemanticsNodes().indices.sortedBy { position -> handles[position].getBoundsInRoot().top.value }
        return handles[byTop[index]]
    }

    private fun ComposeUiTest.menuOpen(): Boolean = onAllNodes(hasTestTag(CONTEXT_MENU_TAG)).fetchSemanticsNodes().isNotEmpty()

    private fun ComposeUiTest.hasItem(text: String, substring: Boolean = false): Boolean =
        onAllNodes(hasText(text, substring = substring)).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun theBracketIsAQuietMarkerThatOpensNothing() = runComposeUiTest {
        openSource()
        val bracket = onAllNodes(hasTestTag(EMBEDDED_IN_BRACKET_TAG)).onFirst()
        bracket.assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnClick))
        bracket.assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Role))
        // On the line, left of the block handle: nothing opens.
        bracket.performMouseInput { click(androidx.compose.ui.geometry.Offset(6.dp.toPx(), height / 2f)) }
        waitForIdle()
        assertFalse(menuOpen())
        // Hovering still says where the blocks are embedded.
        bracket.performMouseInput { moveTo(androidx.compose.ui.geometry.Offset(6.dp.toPx(), height / 2f)) }
        waitUntil(timeoutMillis = 3_000) { hasItem("Embedded in 1 page") }
    }

    @Test
    fun aClickOnTheBracketReachesWhatLiesUnderIt() = runComposeUiTest {
        // As the page margin's resize handle: anything under the band still gets its clicks.
        val bracket = EmbedBracket(BlockId.generate(), BlockId.generate(), listOf(PageId.generate()))
        val state = EmbeddedInState()
        var clicksUnderneath = 0
        setContent {
            HikiTheme {
                Box(Modifier.padding(start = 40.dp, top = 60.dp).size(200.dp, 48.dp)) {
                    Box(Modifier.matchParentSize().clickable { clicksUnderneath++ })
                    EmbeddedInTarget(bracket, listOf(bracket.hostPageIds.single() to "Weekly sync"), state)
                }
            }
        }
        val band = onNodeWithTag(EMBEDDED_IN_BRACKET_TAG)
        band.performMouseInput { moveTo(center) }
        waitForIdle()
        assertTrue(runOnIdle { state.isActive(bracket) })
        band.performMouseInput { click(androidx.compose.ui.geometry.Offset(width - 2.dp.toPx(), center.y)) }
        waitForIdle()
        assertEquals(1, clicksUnderneath)
        assertFalse(menuOpen())
    }

    @Test
    fun theBracketsHoverColourEndsWhenThePointerLeaves() = runComposeUiTest {
        // The user: the line kept its hover colour after the pointer had left (2026-12-04).
        val bracket = EmbedBracket(BlockId.generate(), BlockId.generate(), listOf(PageId.generate()))
        val state = EmbeddedInState()
        setContent {
            HikiTheme {
                Box(Modifier.size(400.dp, 200.dp)) {
                    Box(Modifier.padding(start = 40.dp, top = 60.dp).size(200.dp, 48.dp)) {
                        Box(Modifier.matchParentSize().clickable { })
                        EmbeddedInTarget(bracket, listOf(bracket.hostPageIds.single() to "Weekly sync"), state)
                    }
                    Box(Modifier.padding(start = 300.dp, top = 150.dp).size(40.dp).testTag("elsewhere"))
                }
            }
        }
        val band = onNodeWithTag(EMBEDDED_IN_BRACKET_TAG)
        // In over the band, out to the block's text beside it, back in, then away from the row altogether.
        band.performMouseInput { moveTo(center) }
        waitForIdle()
        assertTrue(runOnIdle { state.isActive(bracket) })
        band.performMouseInput { moveTo(androidx.compose.ui.geometry.Offset(width + 60.dp.toPx(), center.y)) }
        waitForIdle()
        assertFalse(runOnIdle { state.isActive(bracket) }, "moving onto the block beside the band ends the hover")
        band.performMouseInput { moveTo(center) }
        waitForIdle()
        assertTrue(runOnIdle { state.isActive(bracket) })
        onNodeWithTag("elsewhere").performMouseInput { moveTo(center) }
        waitForIdle()
        assertFalse(runOnIdle { state.isActive(bracket) }, "leaving the row ends the hover")
    }

    @Test
    fun theHandleBesideTheBracketOpensTheBlockMenuWithEmbeddedIn() = runComposeUiTest {
        var opened: PageId? = null
        openSource(onOpenPage = { opened = it })
        handleOf(2).performClick()
        waitUntil(timeoutMillis = 3_000) { menuOpen() }
        assertTrue(hasItem("Embedded in 1 page"))
        onNodeWithText("Embedded in 1 page").performClick()
        waitUntil(timeoutMillis = 3_000) { hasItem("Weekly sync") }
        onNodeWithText("Weekly sync").performClick()
        waitForIdle()
        assertEquals(fixture.hostId, opened)
        assertFalse(menuOpen())
    }

    /** The ⋮ menu of block [index] has "Embedded in" ([expected]) or not. */
    private fun ComposeUiTest.assertHandleMenu(index: Int, expected: Boolean) {
        openSource()
        handleOf(index).performClick()
        waitUntil(timeoutMillis = 3_000) { menuOpen() }
        assertEquals(expected, hasItem("Embedded in", substring = true), "block $index")
        if (expected) assertTrue(hasItem("Embedded in 1 page"))
    }

    // Blocks 0 ("## Release 2.4") and 4 lie outside the embedded range 1–3.
    @Test
    fun theFirstBlockOutsideTheStretchHasNoEntry() = runComposeUiTest { assertHandleMenu(0, expected = false) }

    @Test
    fun theStretchsFirstBlockHasTheEntry() = runComposeUiTest { assertHandleMenu(1, expected = true) }

    @Test
    fun theBlockAfterTheStretchHasNoEntry() = runComposeUiTest { assertHandleMenu(4, expected = false) }

    /** Clicks into the block showing [text], then right-clicks it: the context menu for the caret's block. */
    private fun ComposeUiTest.rightClickInto(text: String) {
        onNode(hasText(text, substring = true)).performClick()
        waitUntil(timeoutMillis = 3_000) { onAllNodes(isFocused()).fetchSemanticsNodes().isNotEmpty() }
        onNode(isFocused()).performMouseInput { rightClick(center) }
        waitUntil(timeoutMillis = 3_000) { menuOpen() }
    }

    @Test
    fun theContextMenuInsideTheStretchListsThePages() = runComposeUiTest {
        var opened: PageId? = null
        openSource(onOpenPage = { opened = it })
        rightClickInto("Offline search")
        assertTrue(hasItem("Embedded in 1 page"))
        onNodeWithText("Embedded in 1 page").performClick()
        waitUntil(timeoutMillis = 3_000) { hasItem("Weekly sync") }
        onNodeWithText("Weekly sync").performClick()
        waitForIdle()
        assertEquals(fixture.hostId, opened)
    }

    @Test
    fun theContextMenuOutsideTheStretchHasNoEntry() = runComposeUiTest {
        openSource()
        rightClickInto("Thanks to everyone")
        assertFalse(hasItem("Embedded in", substring = true))
    }
}
