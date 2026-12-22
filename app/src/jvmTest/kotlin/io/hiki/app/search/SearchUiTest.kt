package io.hiki.app.search

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import kotlin.test.assertTrue
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.unit.dp
import io.hiki.app.data.InMemoryKeyValueStorage
import io.hiki.app.data.PersistedSidebarLocalSettings
import io.hiki.app.data.SearchLocalSettings
import io.hiki.app.shell.AppShell
import io.hiki.app.shell.ShellShortcuts
import io.hiki.app.sidebar.InMemoryPageTreeStore
import io.hiki.app.sidebar.PageId
import io.hiki.app.sidebar.SidebarController
import io.hiki.app.sidebar.SidebarNode
import io.hiki.app.theme.HikiTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Global search in the real app shell (headless desktop): Ctrl+K opens it with the focus in the field, typing filters,
 * ↓ and Enter open a page, Esc closes in one press, Tab cycles the scope without leaving the field.
 */
@OptIn(ExperimentalTestApi::class)
class SearchUiTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun cancelScope() = scope.cancel()

    private val tree = listOf(
        SidebarNode(
            PageId("projects"), "Projects", iconKey = null,
            children = listOf(
                SidebarNode(PageId("sync"), "Operations and sync", iconKey = null),
                SidebarNode(PageId("trek"), "Trek planner", iconKey = null),
            ),
        ),
        SidebarNode(PageId("inbox"), "Inbox", iconKey = null),
        SidebarNode(PageId("syncthing"), "Syncthing notes", iconKey = null),
    )

    /** The shell shows the tree the controller writes to (search's "Create page" adds to it). */
    private val pageTree = InMemoryPageTreeStore(tree)

    private val controller = SidebarController(
        pageTree,
        PersistedSidebarLocalSettings(InMemoryKeyValueStorage()),
        initialPageId = PageId("inbox"),
        scope = scope,
    )
    private val searchSettings = SearchLocalSettings(InMemoryKeyValueStorage())

    private fun ComposeUiTest.showShell() {
        val shortcuts = ShellShortcuts()
        setContent {
            HikiTheme(darkTheme = false) {
                // As the desktop window does (Main.kt): the shortcuts see every key before focus dispatch.
                Box(Modifier.size(1280.dp, 800.dp).onPreviewKeyEvent(shortcuts::dispatch)) {
                    AppShell(
                        store = pageTree,
                        settings = PersistedSidebarLocalSettings(InMemoryKeyValueStorage()),
                        actions = controller,
                        workspaceName = "Test",
                        shortcuts = shortcuts,
                        searchSettings = searchSettings,
                    )
                }
            }
        }
        waitForIdle()
    }

    private fun ComposeUiTest.pressCtrlK() {
        onNode(isFocused()).performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.K) } }
        waitForIdle()
    }

    @Test
    fun ctrlKOpensTypingFiltersAndArrowDownEnterOpensThePage() = runComposeUiTest {
        showShell()
        pressCtrlK()
        onNodeWithTag(SearchTestTags.FIELD).assertIsFocused()
        onNodeWithTag(SearchTestTags.FIELD).performTextInput("sync")
        waitForIdle()
        // Title scope hits for "sync" in All: two titles, prefix match ("Syncthing notes") first.
        onNodeWithText("Titles").assertExists()
        onNodeWithText("Operations and sync", substring = true).assertExists()
        onNodeWithText("Trek planner").assertDoesNotExist()
        onNodeWithTag(SearchTestTags.FIELD).performKeyInput { pressKey(Key.DirectionDown) }
        waitForIdle()
        onNodeWithTag(SearchTestTags.FIELD).performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        assertEquals(PageId("sync"), controller.currentPageId.value)
        onNodeWithTag(SearchTestTags.FIELD).assertDoesNotExist()
        // Opening a page records it for "Recent" only through the session (not in this shell-only test).
    }

    @Test
    fun escClosesInOnePressEvenWithAQuery() = runComposeUiTest {
        showShell()
        pressCtrlK()
        // An empty query lists the recent pages (none opened in this shell-only test: the hint line).
        onNodeWithText("Recent").assertExists()
        onNodeWithText(SearchText.NO_RECENT_PAGES).assertExists()
        onNodeWithTag(SearchTestTags.FIELD).performTextInput("trek")
        waitForIdle()
        onNodeWithTag(SearchTestTags.FIELD).performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        onNodeWithTag(SearchTestTags.FIELD).assertDoesNotExist()
        assertEquals(PageId("inbox"), controller.currentPageId.value)
        // Ctrl+K again: the previous query is back, wholly selected (typing replaces it).
        pressCtrlK()
        onNodeWithTag(SearchTestTags.FIELD).assertTextEquals("trek").assertIsFocused()
        onNodeWithTag(SearchTestTags.FIELD).performTextInput("inbox")
        waitForIdle()
        onNodeWithTag(SearchTestTags.FIELD).assertTextEquals("inbox")
        // Ctrl+K while open closes it.
        pressCtrlK()
        onNodeWithTag(SearchTestTags.FIELD).assertDoesNotExist()
    }

    @Test
    fun tabCyclesTheScopeAndKeepsTheFocus() = runComposeUiTest {
        showShell()
        pressCtrlK()
        onNodeWithText("All").assertIsSelected()
        onNodeWithTag(SearchTestTags.FIELD).performKeyInput { pressKey(Key.Tab) }
        waitForIdle()
        onNodeWithText("Title").assertIsSelected()
        onNodeWithTag(SearchTestTags.FIELD).assertIsFocused()
        onNodeWithTag(SearchTestTags.FIELD).performKeyInput { pressKey(Key.Tab) }
        waitForIdle()
        onNodeWithText("Content").assertIsSelected()
        onNodeWithTag(SearchTestTags.FIELD).performKeyInput { withKeyDown(Key.ShiftLeft) { pressKey(Key.Tab) } }
        waitForIdle()
        onNodeWithText("Title").assertIsSelected()
        onNodeWithTag(SearchTestTags.FIELD).assertIsFocused()
        assertEquals(SearchScope.Title, searchSettings.scope.value)
        // Without a store there is no content search: the narrowed scope's no-hits line.
        onNodeWithTag(SearchTestTags.FIELD).performTextInput("zzz")
        waitForIdle()
        onNodeWithText("No pages match “zzz” in titles.").assertExists()
        onNodeWithTag(SearchTestTags.CREATE_PAGE).assertExists()
    }

    /** The top-level page titled [title] once the background create has landed. */
    private fun ComposeUiTest.awaitTopLevelPage(title: String): SidebarNode {
        waitUntil(timeoutMillis = 5_000) { pageTree.tree.value.any { it.title == title } }
        waitForIdle()
        return pageTree.tree.value.single { it.title == title }
    }

    @Test
    fun theCreateRowEndsThePagesResultsAndArrowDownEnterCreatesTheTopLevelPage() = runComposeUiTest {
        showShell()
        pressCtrlK()
        onNodeWithTag(SearchTestTags.FIELD).performTextInput("trek")
        waitForIdle()
        onNodeWithText("Trek planner", substring = true).assertExists()
        onNodeWithText("Create page “trek”").assertExists()
        onNodeWithTag(SearchTestTags.CREATE_PAGE).assertIsNotSelected()
        onNodeWithTag(SearchTestTags.FIELD).performKeyInput { pressKey(Key.DirectionDown) }
        waitForIdle()
        onNodeWithTag(SearchTestTags.CREATE_PAGE).assertIsSelected()
        // ↓ wraps around to the first hit; ↑ goes back to the create row.
        onNodeWithTag(SearchTestTags.FIELD).performKeyInput { pressKey(Key.DirectionDown) }
        waitForIdle()
        onNodeWithTag(SearchTestTags.CREATE_PAGE).assertIsNotSelected()
        onNodeWithTag(SearchTestTags.FIELD).performKeyInput { pressKey(Key.DirectionUp) }
        waitForIdle()
        onNodeWithTag(SearchTestTags.FIELD).performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        val created = awaitTopLevelPage("trek")
        assertEquals(pageTree.tree.value.last(), created, "at the end of the top level")
        assertEquals(created.id, controller.currentPageId.value)
        onNodeWithTag(SearchTestTags.FIELD).assertDoesNotExist()
    }

    @Test
    fun withoutHitsTheCreateRowFollowsTheNoHitsLineAndTakesTheTrimmedQuery() = runComposeUiTest {
        showShell()
        pressCtrlK()
        onNodeWithTag(SearchTestTags.FIELD).performTextInput("  Garden ideas  ")
        waitForIdle()
        onNodeWithText("No pages match “Garden ideas”.").assertExists()
        onNodeWithText("Create page “Garden ideas”").assertExists()
        // The only row: selected at once.
        onNodeWithTag(SearchTestTags.CREATE_PAGE).assertIsSelected()
        onNodeWithTag(SearchTestTags.FIELD).performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        val created = awaitTopLevelPage("Garden ideas")
        assertEquals(created.id, controller.currentPageId.value)
    }

    @Test
    fun theTypesScopeOffersNoCreateRow() = runComposeUiTest {
        showShell()
        pressCtrlK()
        onNodeWithTag(SearchTestTags.FIELD).performTextInput("zzz")
        waitForIdle()
        onNodeWithTag(SearchTestTags.CREATE_PAGE).assertExists()
        // All → Title → Content → Types.
        repeat(3) {
            onNodeWithTag(SearchTestTags.FIELD).performKeyInput { pressKey(Key.Tab) }
            waitForIdle()
        }
        assertEquals(SearchScope.Types, searchSettings.scope.value)
        onNodeWithTag(SearchTestTags.CREATE_PAGE).assertDoesNotExist()
        onNodeWithTag(SearchTestTags.FIELD).performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        assertEquals(tree.map { it.title }, pageTree.tree.value.map { it.title }, "nothing created")
    }

    /** A source that knows tags (hiki/docs/ui-search-filters.md): `#hiki` on "Operations and sync" only. */
    private val taggedSource = object : PageSearchSource {
        // The store's tag filter (ignoring case): only the chipped tags' pages pass; no content hits.
        override suspend fun search(request: io.hiki.storage.PageSearchRequest): SearchHits {
            val tagsByPage = mapOf(PageId("sync") to setOf("hiki"), PageId("trek") to setOf("travel"))
            val passing = tagsByPage.filterValues { tags -> request.tags.all { it.lowercase() in tags } && request.typeIds.isEmpty() }.keys
            return SearchHits(if (request.listFiltered) passing else null, emptyList())
        }

        override suspend fun workspaceTags(): List<io.hiki.app.properties.WorkspaceTag> =
            listOf(io.hiki.app.properties.WorkspaceTag("hiki", 1), io.hiki.app.properties.WorkspaceTag("travel", 1))
    }

    @Test
    fun aTagTokenBecomesAChipTypingGoesOnAndBackspaceTwiceRemovesIt() = runComposeUiTest {
        val state = SearchState()
        var dismissed = false
        setContent {
            HikiTheme(darkTheme = false) {
                Box(Modifier.size(1280.dp, 800.dp)) {
                    SearchOverlay(
                        state, taggedSource, tree, recentPageIds = emptyList(), inputKind = io.hiki.app.sidebar.InputKind.Pointer,
                        onOpenPage = {},
                        onDismiss = {
                            dismissed = true
                            state.close()
                        },
                    )
                }
                androidx.compose.runtime.LaunchedEffect(Unit) { state.open() }
            }
        }
        waitForIdle()
        val field = onNodeWithTag(SearchTestTags.FIELD)
        field.performTextInput("#hi")
        waitForIdle()
        // Autocomplete A: the Tags header and the matching tag.
        onNodeWithText("Tags").assertExists()
        onNodeWithTag("search-suggestion-hiki").assertExists()
        onNodeWithTag("search-suggestion-travel").assertDoesNotExist()
        field.performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        assertEquals(listOf<SearchFilter>(SearchFilter.Tag("hiki")), state.filters)
        onNodeWithTag(SearchTestTags.FILTER_CHIP).assertExists()
        field.assertTextEquals("")
        // Typing goes on after the chip; the results are the pages with #hiki.
        field.performTextInput("sync")
        waitForIdle()
        field.assertTextEquals("sync")
        onNodeWithText("Operations and sync", substring = true).assertExists()
        onNodeWithText("Syncthing notes", substring = true).assertDoesNotExist()
        // At the start of the text: Backspace selects the chip, Backspace again removes it.
        field.performTextInputSelection(androidx.compose.ui.text.TextRange(0))
        field.performKeyInput { pressKey(Key.Backspace) }
        waitForIdle()
        assertEquals(0, state.selectedFilterIndex)
        onNodeWithTag(SearchTestTags.FILTER_CHIP).assertIsSelected()
        field.performKeyInput { pressKey(Key.Backspace) }
        waitForIdle()
        assertEquals(emptyList(), state.filters)
        onNodeWithTag(SearchTestTags.FILTER_CHIP).assertDoesNotExist()
        field.assertTextEquals("sync")
        // Esc closes in one press.
        field.performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        assertTrue(dismissed)
    }

    @Test
    fun aSpaceAfterAFullNameCommitsAndTheCancelButtonClearsChipsToo() = runComposeUiTest {
        val state = SearchState()
        setContent {
            HikiTheme(darkTheme = false) {
                Box(Modifier.size(1280.dp, 800.dp)) {
                    SearchOverlay(state, taggedSource, tree, emptyList(), io.hiki.app.sidebar.InputKind.Pointer, onOpenPage = {}, onDismiss = { state.close() })
                }
                androidx.compose.runtime.LaunchedEffect(Unit) { state.open() }
            }
        }
        waitForIdle()
        val field = onNodeWithTag(SearchTestTags.FIELD)
        // Typed key by key (one insert of "#travel" would count as a paste, which commits on its own).
        field.performTextInput("#trave")
        waitForIdle()
        field.performTextInput("l")
        waitForIdle()
        assertEquals(emptyList(), state.filters)
        field.performTextInput(" ")
        waitForIdle()
        assertEquals(listOf<SearchFilter>(SearchFilter.Tag("travel")), state.filters)
        field.assertTextEquals("")
        // Chips and no text: every page with the tag.
        onNodeWithText("Pages").assertExists()
        onNodeWithText("Trek planner", substring = true).assertExists()
        onNode(androidx.compose.ui.test.hasContentDescription("Clear search")).performClick()
        waitForIdle()
        assertEquals(emptyList(), state.filters)
    }

    @Test
    fun pastedFilterTextBecomesChipsAndUnknownNamesStayText() = runComposeUiTest {
        val state = SearchState()
        setContent {
            HikiTheme(darkTheme = false) {
                Box(Modifier.size(1280.dp, 800.dp)) {
                    SearchOverlay(state, taggedSource, tree, emptyList(), io.hiki.app.sidebar.InputKind.Pointer, onOpenPage = {}, onDismiss = { state.close() })
                }
                androidx.compose.runtime.LaunchedEffect(Unit) { state.open() }
            }
        }
        waitForIdle()
        val field = onNodeWithTag(SearchTestTags.FIELD)
        // One insert = a paste: known tags (any case) become chips in text order, an unknown one stays text.
        field.performTextInput("sync #HIKI tag:travel #nosuchtag")
        waitForIdle()
        assertEquals(listOf<SearchFilter>(SearchFilter.Tag("hiki"), SearchFilter.Tag("travel")), state.filters)
        field.assertTextEquals("sync #nosuchtag")
        assertEquals(1, state.filterChangeCount)
    }
}
