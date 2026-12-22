package io.hiki.app.editor.find

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.hiki.app.editor.FindReplaceWrite
import io.hiki.app.platform.FieldKeyHold
import io.hiki.app.platform.HeldKey
import io.hiki.app.theme.HikiTheme
import io.hiki.core.find.FindContext
import io.hiki.core.find.FindPage
import io.hiki.core.find.FindReplacePlan
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.ordering.FractionalIndex
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The find bar (docs/ui-find-replace.md §1, §2) on the core's [FindReplaceState] over a fake page. */
@OptIn(ExperimentalTestApi::class)
class FindBarUiTest {
    private class FakePage(texts: List<String>, override val readOnly: Boolean = false) : FindTarget {
        var blocks = texts.mapIndexed { index, text -> Block(BlockId("b$index"), PageId("page"), FractionalIndex("a$index"), text) }
        var restored: FindFocusOrigin? = null

        override fun findPage() = FindPage("Release notes", blocks, readOnly)

        override fun replace(label: String, plan: (FindPage) -> FindReplacePlan?): FindReplaceWrite? {
            if (readOnly) return null
            val planned = plan(findPage()) ?: return null
            blocks = blocks.map { block -> planned.blockTexts[block.id]?.let { block.copy(text = it) } ?: block }
            return FindReplaceWrite(planned, null)
        }

        override fun focusOrigin(): FindFocusOrigin = FindFocusOrigin.Elsewhere

        override fun restoreFocus(origin: FindFocusOrigin) {
            restored = origin
        }
    }

    private val texts = listOf("The **release** is ready.", "Release day: deploy the release.", "Nothing here.")

    private fun barState(page: FakePage) = FindBarState(FindReplaceState(page, FindContext(pageTitle = { null }), memory = FindSessionMemory()))

    private fun androidx.compose.ui.test.ComposeUiTest.showBar(state: FindBarState, contentWidth: Dp = 1280.dp) {
        setContent {
            HikiTheme(darkTheme = false) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    if (state.isOpen) FindBar(state, contentWidth, searchRowOnly = false, onReplaceAll = { state.find.replaceAll() })
                }
            }
        }
    }

    private fun SemanticsNodeInteraction.text(): String =
        fetchSemanticsNode().config.getOrElse(androidx.compose.ui.semantics.SemanticsProperties.Text) { emptyList<AnnotatedString>() }.joinToString { it.text }

    @Test
    fun typingCountsTheMatchesAndEnterSteps() = runComposeUiTest {
        val state = barState(FakePage(texts))
        state.open()
        showBar(state)
        onNodeWithTag(FIND_FIELD_TAG).assertIsFocused()
        onNodeWithTag(FIND_FIELD_TAG).performTextInput("release")
        waitForIdle()
        // The title "Release notes" is unit 0: 4 matches, display text (no ** markers).
        assertEquals("1 of 4", onNodeWithTag(FIND_COUNT_TAG).text())
        onNodeWithTag(FIND_FIELD_TAG).performKeyInput { pressKey(Key.Enter) }
        assertEquals("2 of 4", onNodeWithTag(FIND_COUNT_TAG).text())
        // Screen readers hear the current match's line with the count (§9).
        onNodeWithTag(FIND_COUNT_TAG).assertContentDescriptionEquals("2 of 4: The release is ready.")
        onNodeWithTag(FIND_FIELD_TAG).performKeyInput {
            keyDown(Key.ShiftLeft)
            pressKey(Key.Enter)
            pressKey(Key.Enter)
            keyUp(Key.ShiftLeft)
        }
        // Wraps around: previous from the first is the last.
        assertEquals("4 of 4", onNodeWithTag(FIND_COUNT_TAG).text())
    }

    @Test
    fun keysTypedRightAfterOpeningAreTypedOnceTheFieldIsReady() = runComposeUiTest {
        // Web: "tues", Ctrl+A, "ship" in one burst after Ctrl+F arrive before the field's input session; the platform
        // keeps them and the field types them in order once it has the focus (FindBarState.keyHold).
        val burst = "tues".map { letter -> HeldKey(letter.toString()) } + HeldKey("a", "KeyA", primary = true) + "ship".map { letter -> HeldKey(letter.toString()) }
        val hold = RecordingKeyHold(burst)
        val state = barState(FakePage(texts))
        state.keyHold = hold
        state.find.setQueryText("shipay")
        state.open()
        showBar(state)
        waitForIdle()
        onNodeWithTag(FIND_FIELD_TAG).assertIsFocused()
        assertEquals(2, hold.starts)
        assertEquals("ship", state.findField.text.toString())
        assertEquals("ship", state.find.query.text)
        assertEquals(emptyList(), hold.replayed)
    }

    @Test
    fun everyWayOfOpeningKeepsTheKeysForTheFieldThatGetsTheFocus() = runComposeUiTest {
        val hold = RecordingKeyHold(emptyList())
        val state = barState(FakePage(texts))
        state.keyHold = hold
        showBar(state)
        // Each opening starts a hold; typing kept keys holds once more for two frames (typeHeldKeys).
        // Ctrl+H / ⌘⌥F / "Page: Replace" with no query: the find field gets the keys.
        hold.held = "callout".map { letter -> HeldKey(letter.toString()) }
        runOnIdle { state.open(replace = true) }
        waitForIdle()
        assertEquals(2, hold.starts)
        assertEquals("callout", state.findField.text.toString())
        assertEquals("callout", state.find.query.text)
        // Ctrl+H again with a query: the replace field gets them.
        hold.held = "ship".map { letter -> HeldKey(letter.toString()) }
        runOnIdle { state.open(replace = true) }
        waitForIdle()
        assertEquals(4, hold.starts)
        assertEquals("ship", state.replaceField.text.toString())
        assertEquals("callout", state.findField.text.toString())
        // The chevron (replace row closed, then open again): the replace field.
        runOnIdle { state.toggleExpanded() }
        waitForIdle()
        hold.held = listOf(HeldKey("a", "KeyA", primary = true)) + "notes".map { letter -> HeldKey(letter.toString()) }
        runOnIdle { state.toggleExpanded() }
        waitForIdle()
        assertEquals(7, hold.starts)
        assertEquals("notes", state.replaceField.text.toString())
        // A Ctrl+K "In content" hit (openWithQuery) and Ctrl+F: the find field.
        runOnIdle { state.close() }
        waitForIdle()
        hold.held = listOf(HeldKey("s"))
        runOnIdle { state.openWithQuery("release") }
        waitForIdle()
        assertEquals(9, hold.starts)
        assertEquals("s", state.findField.text.toString())
        hold.held = "ab".map { letter -> HeldKey(letter.toString()) }
        runOnIdle { state.open() }
        waitForIdle()
        assertEquals(11, hold.starts)
        assertEquals("ab", state.findField.text.toString())
    }

    @Test
    fun keysTypedRightAfterOpeningReplaceTheLastQuery() = runComposeUiTest {
        val hold = RecordingKeyHold("tues".map { letter -> HeldKey(letter.toString()) })
        val state = barState(FakePage(texts))
        state.keyHold = hold
        state.find.setQueryText("shipay")
        state.open()
        showBar(state)
        waitForIdle()
        assertEquals("tues", state.findField.text.toString())
        assertEquals("tues", state.find.query.text)
    }

    @Test
    fun aKeyTheFieldDoesNotTypeIsReplayedAfterTheTypedOnes() = runComposeUiTest {
        val hold = RecordingKeyHold(listOf(HeldKey("x"), HeldKey("Enter", "Enter")))
        val state = barState(FakePage(texts))
        state.keyHold = hold
        state.open()
        showBar(state)
        waitForIdle()
        assertEquals("x", state.findField.text.toString())
        assertEquals(listOf(HeldKey("Enter", "Enter")), hold.replayed)
    }

    /** A [FieldKeyHold] whose kept keys are [held]; records starts and replays. */
    private class RecordingKeyHold(var held: List<HeldKey>) : FieldKeyHold {
        var starts = 0
        val replayed = mutableListOf<HeldKey>()
        override fun start() { starts++ }
        override fun take(): List<HeldKey> = held.also { held = emptyList() }
        override fun replay(keys: List<HeldKey>) { replayed += keys }
    }

    @Test
    fun altLettersToggleTheOptionsAndEscCloses() = runComposeUiTest {
        val page = FakePage(texts)
        val state = barState(page)
        state.open()
        showBar(state)
        onNodeWithTag(FIND_FIELD_TAG).performTextInput("release")
        onNodeWithTag(FIND_FIELD_TAG).performKeyInput {
            keyDown(Key.AltLeft)
            pressKey(Key.C)
            keyUp(Key.AltLeft)
        }
        waitForIdle()
        assertTrue(state.find.query.matchCase)
        assertEquals("1 of 2", onNodeWithTag(FIND_COUNT_TAG).text())
        onNodeWithTag(FIND_FIELD_TAG).performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        assertFalse(state.isOpen)
        assertEquals(FindFocusOrigin.Elsewhere, page.restored)
    }

    @Test
    fun escGivesTheFocusBackToTheTreeRowItCameFrom() = runComposeUiTest {
        val page = FakePage(texts)
        val state = barState(page)
        val rowFocus = androidx.compose.ui.focus.FocusRequester()
        setContent {
            HikiTheme(darkTheme = false) {
                Box(Modifier.fillMaxSize()) {
                    // A stand-in for a page tree row: it reports its focus as ExpandedSidebar's rows do.
                    Box(
                        Modifier
                            .testTag("row")
                            .focusRequester(rowFocus)
                            .onFocusChanged { focusState ->
                                if (focusState.isFocused) FindFocusReturn.gained(rowFocus) else FindFocusReturn.lost(rowFocus)
                            }
                            .focusable(),
                    )
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                        if (state.isOpen) FindBar(state, 1280.dp, searchRowOnly = false, onReplaceAll = { state.find.replaceAll() })
                    }
                }
            }
        }
        runOnIdle { rowFocus.requestFocus() }
        onNodeWithTag("row").assertIsFocused()
        runOnIdle { state.open() }
        waitForIdle()
        onNodeWithTag(FIND_FIELD_TAG).assertIsFocused()
        onNodeWithTag(FIND_FIELD_TAG).performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        assertFalse(state.isOpen)
        onNodeWithTag("row").assertIsFocused()
        assertEquals(null, page.restored, "the page doesn't take the focus")
    }

    @Test
    fun anInvalidRegexSaysSoAndDisablesTheSteps() = runComposeUiTest {
        val state = barState(FakePage(texts))
        state.open()
        state.options { toggleRegex() }
        showBar(state)
        onNodeWithTag(FIND_FIELD_TAG).performTextInput("(release")
        waitForIdle()
        assertEquals("Invalid", onNodeWithTag(FIND_COUNT_TAG).text())
        onNode(hasContentDescription("Next match")).assertIsNotEnabled()
    }

    @Test
    fun bothFieldsTextStartsAtTheSameX() = runComposeUiTest {
        val state = barState(FakePage(texts))
        state.open(replace = true)
        showBar(state)
        waitForIdle()
        val find = onNodeWithTag(FIND_FIELD_TAG).getBoundsInRoot()
        val replace = onNodeWithTag(REPLACE_FIELD_TAG).getBoundsInRoot()
        assertEquals(find.left, replace.left)
        // 8 + 40 + 4 dp from the bar's start (§2.1).
        val bar = onNodeWithTag(FIND_BAR_TAG).getBoundsInRoot()
        assertEquals(52.dp, find.left - bar.left)
    }

    @Test
    fun replaceAllRewritesEveryMatch() = runComposeUiTest {
        val page = FakePage(texts)
        val state = barState(page)
        state.open(replace = true)
        showBar(state)
        onNodeWithTag(FIND_FIELD_TAG).performTextInput("deploy")
        onNodeWithTag(REPLACE_FIELD_TAG).performTextInput("ship")
        waitForIdle()
        // The pointer rests on Replace all: its tooltip shows, and goes with the click (the button turns disabled under
        // the pointer and gets no hover exit; find review: a faint box stayed above the bar).
        onNode(hasText("Replace all")).performMouseInput { moveTo(center) }
        mainClock.advanceTimeBy(2_000)
        waitForIdle()
        onAllNodes(hasText("Ctrl+Alt+Enter", substring = true) or hasText("⌥⌘Enter", substring = true)).assertCountEquals(1)
        onNode(hasText("Replace all")).performClick()
        mainClock.advanceTimeBy(2_000)
        waitForIdle()
        assertEquals("Release day: ship the release.", page.blocks[1].text)
        assertEquals("No results", onNodeWithTag(FIND_COUNT_TAG).text())
        onAllNodes(hasText("Ctrl+Alt+Enter", substring = true) or hasText("⌥⌘Enter", substring = true)).assertCountEquals(0)
    }

    @Test
    fun aViewOnlyPageCannotOpenReplace() = runComposeUiTest {
        val state = barState(FakePage(texts, readOnly = true))
        state.open(replace = true)
        showBar(state)
        waitForIdle()
        assertFalse(state.find.expanded)
        onNode(hasContentDescription("Replace")).assertIsNotEnabled()
        onNodeWithTag(FIND_FIELD_TAG).assertIsFocused()
    }

    @Test
    fun aPhoneShowsTheCompactRowsWithShortCount() = runComposeUiTest {
        val state = barState(FakePage(texts))
        state.open()
        showBar(state, contentWidth = 360.dp)
        onNodeWithTag(FIND_FIELD_TAG).performTextInput("release")
        waitForIdle()
        assertEquals("1/4", onNodeWithTag(FIND_COUNT_TAG).text())
        // 16 dp margins: the bar is the content width less 32 dp.
        val bar = onNodeWithTag(FIND_BAR_TAG).getBoundsInRoot()
        assertEquals(328.dp, bar.right - bar.left)
        onNode(hasText("Replace")).assertIsEnabled().performClick()
        waitForIdle()
        assertTrue(state.find.expanded)
        onNodeWithTag(REPLACE_FIELD_TAG).assertIsFocused()
    }

    @Test
    fun searchInTicksStayOpenAndResetComesBack() = runComposeUiTest {
        val state = barState(FakePage(texts))
        state.open()
        showBar(state)
        onNode(hasContentDescription("Search in")).performClick()
        waitForIdle()
        onNode(hasText("Math")).performClick()
        waitForIdle()
        assertFalse(state.find.scope.math)
        assertTrue(state.scopeMenuOpen)
        onNode(hasText("Reset to defaults")).assertIsEnabled().performClick()
        waitForIdle()
        assertTrue(state.find.scope.isDefault)
    }
}
