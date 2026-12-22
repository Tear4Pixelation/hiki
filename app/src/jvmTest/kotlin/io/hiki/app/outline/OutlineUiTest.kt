package io.hiki.app.outline

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.data.InMemoryKeyValueStorage
import io.hiki.app.editor.CaretPlacement
import io.hiki.app.editor.HikiEditorStore
import io.hiki.app.editor.PageEditing
import io.hiki.app.editor.PageEditorState
import io.hiki.app.settings.DevicePreferences
import io.hiki.app.settings.LocalDevicePreferences
import io.hiki.app.settings.PageWidth
import io.hiki.app.shell.PageContent
import io.hiki.app.theme.HikiTheme
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.operations.UndoManager
import io.hiki.core.ordering.FractionalIndex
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
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The outline on a real page (docs/ui-outline.md; headless desktop composition over SQLite): the minimap and the top
 * bar's menu, scroll-spy, jumping (24 dp below the top, the caret kept), folded callouts, the keyboard, the phone sheet
 * and the "fewer than two headings" rule.
 */
@OptIn(ExperimentalTestApi::class)
class OutlineUiTest {
    private val dataDirectory: File = Files.createTempDirectory("hiki-outline-test").toFile()
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var store: HikiStore? = null
    private val pageId = PageId.generate()
    private val preferences = DevicePreferences(InMemoryKeyValueStorage()).also { it.editor.setPageWidth(PageWidth.Standard) }
    private val host = PageOutlineHost()

    @AfterTest
    fun cleanUp() {
        sessionScope.cancel()
        runBlocking { store?.let { runCatching { it.close() } } }
        dataDirectory.deleteRecursively()
    }

    /** A long page: H1/H2 sections with paragraphs, an H3 in a folded callout, a short last section. */
    private val longPage: List<String> = buildList {
        add("# Overview")
        repeat(6) { add("Overview paragraph $it") }
        add("## Goals")
        repeat(6) { add("Goals paragraph $it") }
        add("> [!NOTE]- Before you migrate")
        add("> ### Rollback plan")
        add("> Keep the export archive.")
        add("# Timeline")
        repeat(10) { add("Timeline paragraph $it") }
        add("## Phase 2")
        repeat(10) { add("Phase paragraph $it") }
        add("# Contacts")
        add("Mara leads the move.")
    }

    private fun openEditing(texts: List<String>): PageEditing = runBlocking {
        val openedStore = openDesktopStore(dataDirectory).also { store = it }
        var previous: FractionalIndex? = null
        val blocks = texts.map { text ->
            val position = FractionalIndex.between(previous, null).also { previous = it }
            Change.BlockCreate(BlockId.generate(), pageId, position, text)
        }
        openedStore.writer.submit(listOf(Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "Plan")) + blocks)
        PageEditing(HikiEditorStore(openedStore), UndoManager(), sessionScope, pageTitle = { "Plan" })
    }

    /** The page in a 1000 × 700 dp pane (Standard width: 140 dp free each side), the top bar's button over its end. */
    private fun ComposeUiTest.showPage(texts: List<String>, phone: Boolean = false): PageEditorState {
        val editing = openEditing(texts)
        setContent {
            HikiTheme(darkTheme = false) {
                CompositionLocalProvider(LocalDevicePreferences provides preferences) {
                    Box(Modifier.size(if (phone) 400.dp else 1000.dp, 700.dp)) {
                        PageContent(
                            editing = editing,
                            pageId = io.hiki.app.sidebar.PageId(pageId.value),
                            breadcrumbs = listOf("Plan"),
                            title = "Plan",
                            tree = emptyList(),
                            onOpenPage = {},
                            onHistoryShortcut = { false },
                            topPadding = 0.dp,
                            showBreadcrumbs = false,
                            outlineHost = host,
                            allowMinimap = !phone,
                        )
                        Box(Modifier.align(Alignment.TopEnd)) {
                            if (phone) OutlineTitle("Plan", host) else OutlineTopBarButton(host)
                        }
                    }
                }
            }
        }
        waitUntil(timeoutMillis = 5_000) { host.outline != null && editing.current != null }
        waitForIdle()
        return editing.current!!
    }

    private val outline: OutlineState get() = assertNotNull(host.outline)

    private fun entry(text: String): OutlineEntry = outline.entries.single { it.text == text }

    private fun ComposeUiTest.scrollTo(blockIndex: Int, offsetDp: Int = 0) {
        runOnIdle { runBlocking { outline.listState.scrollToItem(blockIndex + 1, (offsetDp * density.density).toInt()) } }
        waitForIdle()
    }

    /** The top of [text]'s first line, in dp from the page area's top. */
    private fun ComposeUiTest.textTopDp(text: String): Float =
        onNodeWithText(text).fetchSemanticsNode().boundsInRoot.top / density.density

    @Test
    fun fewerThanTwoHeadingsHideEverything() = runComposeUiTest {
        showPage(listOf("# Only heading", "Some text", "More text"))
        assertFalse(host.isShown)
        onNodeWithTag(OutlineTestTags.MINIMAP).assertDoesNotExist()
        onNodeWithTag(OutlineTestTags.BUTTON).assertDoesNotExist()
        // Ctrl+Shift+O and "Page: Outline" open nothing (the shell shows "This page has no headings").
        assertFalse(host.toggle())
        assertFalse(host.isOpen)
    }

    @Test
    fun theMinimapHasADashPerHeadingAndHoverListsThem() = runComposeUiTest {
        showPage(longPage)
        assertTrue(host.isShown)
        assertEquals(6, outline.entries.size)
        outline.entries.forEach { heading -> onNodeWithTag(OutlineTestTags.dash(heading.blockId)).assertExists() }
        // The lane ends on the 16 dp end line.
        val lane = onNodeWithTag(OutlineTestTags.MINIMAP).fetchSemanticsNode().boundsInRoot
        assertEquals(1000f - 16f, lane.right / density.density, 0.5f)
        onNodeWithTag(OutlineTestTags.MINIMAP).performMouseInput { moveTo(center) }
        waitForIdle()
        onNodeWithTag(OutlineTestTags.HOVER_PANEL).assertExists()
        onNodeWithTag(OutlineTestTags.entry(entry("Contacts").blockId)).performClick()
        waitForIdle()
        assertEquals(entry("Contacts").blockId, outline.current)
    }

    @Test
    fun theButtonTogglesTheMenu() = runComposeUiTest {
        showPage(longPage)
        onNodeWithTag(OutlineTestTags.BUTTON).performClick()
        waitForIdle()
        onNodeWithTag(OutlineTestTags.MENU).assertExists()
        onNodeWithTag(OutlineTestTags.BUTTON).performClick()
        waitForIdle()
        onNodeWithTag(OutlineTestTags.MENU).assertDoesNotExist()
        assertFalse(host.isOpen)
        // A while later, a click opens it again.
        Thread.sleep(600)
        onNodeWithTag(OutlineTestTags.BUTTON).performClick()
        waitForIdle()
        onNodeWithTag(OutlineTestTags.MENU).assertExists()
    }

    @Test
    fun manyHeadingsKeepTheMinimapInsideTheView() = runComposeUiTest {
        // 300 headings at 12 dp would be 3600 dp; the lane has 700 − 2 × 24 − 2 × 8 = 636 dp, 159 dashes at 4 dp.
        showPage(List(300) { index -> if (index % 3 == 0) "# Part $index" else "## Section $index" })
        assertEquals(300, outline.entries.size)
        val lane = onNodeWithTag(OutlineTestTags.MINIMAP).fetchSemanticsNode()
        assertTrue(lane.boundsInRoot.top / density.density >= 24f - 0.5f, "top ${lane.boundsInRoot.top / density.density}")
        assertTrue(lane.boundsInRoot.bottom / density.density <= 700f - 24f + 0.5f, "bottom ${lane.boundsInRoot.bottom / density.density}")
        // At the 4 dp minimum, neighbouring headings share a dash.
        assertEquals(159, lane.children.size)
    }

    @Test
    fun theMinimapNeedsSixtyDpBesideTheColumn() = runComposeUiTest {
        preferences.editor.setPageWidth(PageWidth.Full)
        showPage(longPage)
        assertTrue(host.isShown)
        onNodeWithTag(OutlineTestTags.MINIMAP).assertDoesNotExist()
        onNodeWithTag(OutlineTestTags.BUTTON).assertExists()
    }

    @Test
    fun scrollSpyTakesTheLastHeadingAboveTheReadingLine() = runComposeUiTest {
        showPage(longPage)
        assertEquals(entry("Overview").blockId, outline.current)
        val timeline = entry("Timeline")
        scrollTo(timeline.blockIndex)
        assertEquals(timeline.blockId, outline.current)
        // "Phase 2" crosses the line at ⅓ of the 700 dp view (233 dp): 100 dp down from the top it is current.
        val phase = entry("Phase 2")
        scrollTo(phase.blockIndex, offsetDp = -100)
        assertEquals(phase.blockId, outline.current)
        scrollTo(phase.blockIndex, offsetDp = -260)
        assertEquals(timeline.blockId, outline.current)
    }

    @Test
    fun aJumpPutsTheHeading24DpBelowTheTopTintsItAndKeepsTheCaret() = runComposeUiTest {
        val editor = showPage(longPage)
        val paragraph = editor.blocks[1]
        runOnIdle { editor.activate(paragraph.id, CaretPlacement.AtOffset(3)) }
        waitForIdle()
        onNodeWithTag(OutlineTestTags.BUTTON).performClick()
        waitForIdle()
        onNodeWithTag(OutlineTestTags.MENU).assertExists()
        mainClock.autoAdvance = false
        onNodeWithTag(OutlineTestTags.entry(entry("Phase 2").blockId)).performClick()
        mainClock.advanceTimeBy(1_000)
        assertFalse(host.isOpen)
        assertEquals(entry("Phase 2").blockId, editor.outlineArrival?.blockId, "the heading is tinted")
        mainClock.autoAdvance = true
        waitForIdle()
        assertNull(editor.outlineArrival, "the tint is brief")
        assertEquals(24f, textTopDp("Phase 2"), 1.5f)
        assertEquals(entry("Phase 2").blockId, outline.current)
        assertEquals(paragraph.id, editor.activeBlockId, "the caret stays where it was")
        assertEquals(3, editor.blockField.selection.start)
    }

    @Test
    fun theHeadingJumpedToStaysCurrentUntilTheUserScrolls() = runComposeUiTest {
        showPage(longPage)
        val contacts = entry("Contacts")
        runOnIdle { outline.jumpTo(contacts) }
        waitForIdle()
        // The page's end keeps it below the reading line, yet it is the current one.
        assertTrue(textTopDp("Contacts") > 700f / 3f)
        assertEquals(contacts.blockId, outline.current)
        runOnIdle { runBlocking { outline.listState.scrollBy(-40f * density.density) } }
        waitForIdle()
        assertEquals(entry("Phase 2").blockId, outline.current)
    }

    @Test
    fun pickingAHeadingInAFoldedCalloutUnfoldsIt() = runComposeUiTest {
        val editor = showPage(longPage)
        val rollback = entry("Rollback plan")
        assertTrue(rollback.isFolded)
        assertTrue(editor.isHidden(rollback.blockIndex))
        onNodeWithTag(OutlineTestTags.BUTTON).performClick()
        waitForIdle()
        onNodeWithTag(OutlineTestTags.entry(rollback.blockId)).performClick()
        waitForIdle()
        assertFalse(editor.isHidden(rollback.blockIndex))
        assertFalse(entry("Rollback plan").isFolded)
        assertEquals(rollback.blockId, outline.current)
        assertEquals(24f, textTopDp("Rollback plan"), 1.5f)
    }

    @Test
    fun theMenuWorksFromTheKeyboard() = runComposeUiTest {
        showPage(longPage)
        onNodeWithTag(OutlineTestTags.BUTTON).performClick()
        waitForIdle()
        val search = onNodeWithTag(OutlineTestTags.SEARCH)
        search.assertIsFocused()
        // The current heading (Overview) is the highlighted one: ↓ goes to Goals, Enter jumps.
        search.performKeyInput { pressKey(Key.DirectionDown) }
        search.performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        assertFalse(host.isOpen)
        assertEquals(entry("Goals").blockId, outline.current)
        // End goes to the last heading (with an empty search field), ↑ wraps from the first to the last.
        onNodeWithTag(OutlineTestTags.BUTTON).performClick()
        waitForIdle()
        onNodeWithTag(OutlineTestTags.SEARCH).performKeyInput { pressKey(Key.MoveEnd) }
        onNodeWithTag(OutlineTestTags.SEARCH).performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        assertEquals(entry("Contacts").blockId, outline.current)
        // Typing filters; Esc closes without jumping.
        onNodeWithTag(OutlineTestTags.BUTTON).performClick()
        waitForIdle()
        onNodeWithTag(OutlineTestTags.SEARCH).performTextInput("phase")
        waitForIdle()
        onNodeWithTag(OutlineTestTags.entry(entry("Phase 2").blockId)).assertExists()
        onNodeWithTag(OutlineTestTags.entry(entry("Overview").blockId)).assertDoesNotExist()
        onNodeWithTag(OutlineTestTags.SEARCH).performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        assertFalse(host.isOpen)
        assertEquals(entry("Contacts").blockId, outline.current)
    }

    @Test
    fun onPhonesTheTitleOpensASheetThatWorksFromTheKeyboard() = runComposeUiTest {
        showPage(longPage, phone = true)
        onNodeWithTag(OutlineTestTags.MINIMAP).assertDoesNotExist()
        onNodeWithTag(OutlineTestTags.TITLE).performClick()
        waitForIdle()
        onNodeWithTag(OutlineTestTags.SHEET).assertExists()
        // The current heading's row has focus: ↓ moves to the next, Enter closes the sheet and jumps.
        val overviewRow = onNodeWithTag(OutlineTestTags.entry(entry("Overview").blockId))
        overviewRow.assertIsFocused()
        overviewRow.performKeyInput { pressKey(Key.DirectionDown) }
        waitForIdle()
        val goalsRow = onNodeWithTag(OutlineTestTags.entry(entry("Goals").blockId))
        goalsRow.assertIsFocused()
        goalsRow.performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        onNodeWithTag(OutlineTestTags.SHEET).assertDoesNotExist()
        assertEquals(entry("Goals").blockId, outline.current)
        assertEquals(24f, textTopDp("Goals"), 1.5f)
    }
}
