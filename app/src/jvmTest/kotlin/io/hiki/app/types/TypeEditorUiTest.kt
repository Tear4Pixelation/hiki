package io.hiki.app.types

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.unit.dp
import io.hiki.app.HikiApp
import io.hiki.app.data.SearchLocalSettings
import io.hiki.app.data.toSidebar
import io.hiki.app.editor.CaretPlacement
import io.hiki.app.editor.INLINE_MENU_TAG
import io.hiki.app.editor.InlineMenuEntry
import io.hiki.app.editor.PageEditorState
import io.hiki.app.sidebar.SidebarNode
import io.hiki.core.editing.SlashCommand
import io.hiki.core.model.descriptionPageIdOf
import kotlinx.coroutines.runBlocking
import io.hiki.app.SessionState
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.properties.PropertiesTestTags
import io.hiki.app.search.SearchTestTags
import io.hiki.app.shell.ShellShortcuts
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.ValueType
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The type editor in the real app (headless desktop) over a real store (hiki/docs/ui-types.md): the key flows, from
 * the sidebar's "Types" header, a page's type chip and Ctrl+K, each checked in the store.
 */
@OptIn(ExperimentalTestApi::class)
class TypeEditorUiTest {
    private var fixture: TypesFixture? = null

    @AfterTest
    fun cleanUp() {
        fixture?.close()
    }

    private fun ComposeUiTest.showApp(): TypesFixture {
        val opened = TypesFixture().open()
        fixture = opened
        val shortcuts = ShellShortcuts()
        setContent {
            CompositionLocalProvider(LocalReducedMotion provides true) {
                // As the desktop window does (Main.kt): the shortcuts see every key before focus dispatch.
                Box(Modifier.size(1280.dp, 900.dp).onPreviewKeyEvent(shortcuts::dispatch)) {
                    HikiApp(SessionState.Ready(opened.session), shortcuts)
                }
            }
        }
        waitForIdle()
        return opened
    }

    private fun ComposeUiTest.awaitTag(tag: String) {
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun ComposeUiTest.awaitText(text: String, substring: Boolean = false) {
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty() }
    }

    /** The sidebar's "Types" header, then the type's row in the overview. */
    private fun ComposeUiTest.openType(name: String) {
        onNodeWithTag(TypesTestTags.SIDEBAR_HEADER).performClick()
        awaitTag(TypesTestTags.overviewRow(name))
        onNodeWithTag(TypesTestTags.overviewRow(name)).performClick()
        awaitTag(TypesTestTags.NAME)
        waitForIdle()
        onNodeWithTag(TypesTestTags.NAME).assertTextEquals(name)
    }

    /** Expands [property] on the open type's screen. */
    private fun ComposeUiTest.expand(property: String) {
        onNodeWithTag(TypesTestTags.property(property)).performScrollTo().performClick()
        awaitTag(TypesTestTags.removeProperty(property))
    }

    /** Picks [query]'s first match in an open type dropdown (its search is focused). */
    private fun ComposeUiTest.pickInDropdown(query: String) {
        awaitTag(PropertiesTestTags.TYPE_SEARCH)
        onNodeWithTag(PropertiesTestTags.TYPE_SEARCH).performTextInput(query)
        waitForIdle()
        onNodeWithTag(PropertiesTestTags.TYPE_SEARCH).performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
    }

    private fun inDialog(dialogTag: String, text: String): SemanticsMatcher = hasText(text) and hasAnyAncestor(hasTestTag(dialogTag))

    private fun ComposeUiTest.dialogButton(dialogTag: String, text: String): SemanticsNodeInteraction = onNode(inDialog(dialogTag, text))

    @Test
    fun createTypeWithTheCaretInTheEmptyNameThenRenameRefusingAnExistingName() = runComposeUiTest {
        val types = showApp()
        onNodeWithTag(TypesTestTags.SIDEBAR_ADD, useUnmergedTree = true).performClick()
        awaitTag(TypesTestTags.NAME)
        types.awaitStore { types.type(TypeTexts.UNTITLED_TYPE) != null }
        waitForIdle()
        // Stored as "Untitled type", shown empty with the caret in it.
        onNodeWithTag(TypesTestTags.NAME).assertIsFocused().assertTextEquals("")
        // An existing name is refused with a snackbar; the type keeps its name.
        onNodeWithTag(TypesTestTags.NAME).performTextInput("book")
        onNodeWithTag(TypesTestTags.NAME).performKeyInput { pressKey(Key.Enter) }
        awaitText("A type called “book” already exists.")
        assertNotNull(types.type(TypeTexts.UNTITLED_TYPE))
        onNodeWithTag(TypesTestTags.NAME).assertTextEquals("")
        // A free name renames it.
        onNodeWithTag(TypesTestTags.NAME).performClick()
        onNodeWithTag(TypesTestTags.NAME).performTextInput("Film")
        onNodeWithTag(TypesTestTags.NAME).performKeyInput { pressKey(Key.Enter) }
        types.awaitStore { types.type("Film") != null }
        assertNull(types.type(TypeTexts.UNTITLED_TYPE))
        // The overview's FAB creates the next one with the fallback name.
        onNodeWithTag(TypesTestTags.SIDEBAR_HEADER).performClick()
        awaitTag(TypesTestTags.NEW_TYPE_FAB)
        onNodeWithTag(TypesTestTags.NEW_TYPE_FAB).performClick()
        types.awaitStore { types.type(TypeTexts.UNTITLED_TYPE) != null }
        awaitTag(TypesTestTags.NAME)
        // Left empty, it keeps the fallback name.
        onNodeWithTag(TypesTestTags.NAME).assertIsFocused().performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        assertNotNull(types.type(TypeTexts.UNTITLED_TYPE))
    }

    @Test
    fun addAPropertyAndFillTheMissingValuesOfThePagesUsingTheType() = runComposeUiTest {
        val types = showApp()
        openType("Book")
        onNodeWithTag(TypesTestTags.ADD_PROPERTY).performScrollTo().performClick()
        awaitTag(PropertiesTestTags.ADD_NAME)
        onNodeWithTag(PropertiesTestTags.ADD_NAME).performTextInput("isbn")
        // Enter with a name and no type opens the type dropdown.
        onNodeWithTag(PropertiesTestTags.ADD_NAME).performKeyInput { pressKey(Key.Enter) }
        pickInDropdown("Tex")
        onNodeWithTag(PropertiesTestTags.ADD_CONFIRM).performClick()
        // Six pages use Book: the dialog asks what they get.
        awaitTag(TypesTestTags.ADD_DIALOG)
        onNode(inDialog(TypesTestTags.ADD_DIALOG, "6 pages use Book. What should they get for “isbn”?")).assertExists()
        onNodeWithTag(TypesTestTags.FILL_VALUE).performTextInput("978-0")
        waitForIdle()
        dialogButton(TypesTestTags.ADD_DIALOG, "Add").performClick()
        types.awaitStore {
            val isbn = types.property(types.book, "isbn") ?: return@awaitStore false
            listOf("The Hobbit", "Dune", "Neuromancer", "Sapiens", "Ficciones", "The Odyssey")
                .all { title -> types.value(types.pageId(title), isbn) == PropertyValue.Text("978-0") }
        }
        // The new property opens expanded; the snackbar says what happened.
        awaitTag(TypesTestTags.removeProperty("isbn"))
        awaitText("Added “isbn”; 6 pages got “978-0”.")
    }

    @Test
    fun retypeShowsWhichValuesWontConvertInTheFlowItself() = runComposeUiTest {
        val types = showApp()
        openType("Book")
        expand("edition")
        onNodeWithTag(TypesTestTags.propertyType("edition")).performClick()
        pickInDropdown("Numb")
        awaitTag(TypesTestTags.RETYPE_DIALOG)
        onNode(inDialog(TypesTestTags.RETYPE_DIALOG, "Change “edition” to Number?")).assertExists()
        // "2" and "1" convert, "2nd" and "first" don't.
        assertEquals(2, onAllNodesWithText("won’t convert").fetchSemanticsNodes().size)
        onNode(inDialog(TypesTestTags.RETYPE_DIALOG, "“2nd”")).assertExists()
        onNode(inDialog(TypesTestTags.RETYPE_DIALOG, "“first”")).assertExists()
        onAllNodesWithText("2 don’t", substring = true).fetchSemanticsNodes().let { assertTrue(it.isNotEmpty()) }
        dialogButton(TypesTestTags.RETYPE_DIALOG, "Change type").performClick()
        types.awaitStore { types.property(types.book, "edition")?.valueType == ValueType.Number }
        assertEquals(PropertyValue.Number("2"), types.value(types.hobbit, types.property(types.book, "edition")!!))
    }

    @Test
    fun removeAPropertyAtOnceWithoutValuesAndThroughTheDialogWithValues() = runComposeUiTest {
        val types = showApp()
        // Recipe.vegetarian has no value anywhere: removed at once, no dialog.
        openType("Recipe")
        expand("vegetarian")
        onNodeWithTag(TypesTestTags.removeProperty("vegetarian")).performClick()
        types.awaitStore { types.property(types.recipe, "vegetarian") == null }
        onNodeWithTag(TypesTestTags.REMOVE_DIALOG).assertDoesNotExist()
        awaitText("Removed “vegetarian”.")
        // Book.series has values (explicitly empty on six pages): the keep/delete dialog.
        val series = types.property(types.book, "series")!!
        openType("Book")
        expand("series")
        onNodeWithTag(TypesTestTags.removeProperty("series")).performClick()
        awaitTag(TypesTestTags.REMOVE_DIALOG)
        onNode(inDialog(TypesTestTags.REMOVE_DIALOG, "Remove “series” from Book?")).assertExists()
        // T4's count: what "Delete values" would delete (the explicit empties on the six pages).
        onNode(hasText("6 pages have values for it", substring = true) and hasAnyAncestor(hasTestTag(TypesTestTags.REMOVE_DIALOG))).assertExists()
        assertEquals(6, runBlocking { types.store.previewRemoveProperty(series.id) }.pageCount)
        dialogButton(TypesTestTags.REMOVE_DIALOG, "Keep values").performClick()
        types.awaitStore { types.property(types.book, "series") == null }
        // Kept: the values stay on the pages.
        assertTrue(types.liveValues().any { it.pageId == types.hobbit && it.path.last == PathSegment.Property(series.id) })
    }

    @Test
    fun changeTheIconFromThePicker() = runComposeUiTest {
        val types = showApp()
        openType("Person")
        onNodeWithTag(TypesTestTags.ICON_BUTTON).performClick()
        awaitTag(TypesTestTags.ICON_PICKER)
        // Keywords match too: "dog" finds `pets`.
        onNodeWithTag(TypesTestTags.ICON_SEARCH).assertIsFocused().performTextInput("dog")
        awaitTag(TypesTestTags.iconCell("pets"))
        onNodeWithTag(TypesTestTags.iconCell("pets")).performClick()
        types.awaitStore { types.type("Person")?.icon == "pets" }
        onNodeWithTag(TypesTestTags.ICON_PICKER).assertDoesNotExist()
        // From the keyboard: the first match is active, Enter picks it.
        onNodeWithTag(TypesTestTags.ICON_BUTTON).performClick()
        awaitTag(TypesTestTags.ICON_SEARCH)
        onNodeWithTag(TypesTestTags.ICON_SEARCH).performTextInput("food")
        waitForIdle()
        onNodeWithTag(TypesTestTags.ICON_SEARCH).performKeyInput { pressKey(Key.Enter) }
        types.awaitStore { types.type("Person")?.icon == "restaurant" }
    }

    @Test
    fun deleteATypeThatAnotherTypeEmbedsThroughItsDialog() = runComposeUiTest {
        val types = showApp()
        openType("Deadline")
        onNodeWithTag(TypesTestTags.MORE).performClick()
        awaitText("Delete type…")
        onNodeWithText("Delete type…").performClick()
        awaitTag(TypesTestTags.DELETE_DIALOG)
        onNode(inDialog(TypesTestTags.DELETE_DIALOG, "Delete “Deadline”?")).assertExists()
        onNode(inDialog(TypesTestTags.DELETE_DIALOG, "It is the type of Task › review:")).assertExists()
        // "Keep as a group" is selected: the property stays, as an untyped group.
        dialogButton(TypesTestTags.DELETE_DIALOG, "Delete type").performClick()
        types.awaitStore { types.type("Deadline") == null && types.property(types.task, "review")?.valueType == ValueType.Group }
        // Afterwards the overview opens, with Undo in the snackbar.
        awaitTag(TypesTestTags.OVERVIEW)
        awaitText("Deleted “Deadline”.", substring = true)
    }

    /** The type screen's description editor (T1), once open: the session's current editor. */
    private fun ComposeUiTest.awaitDescriptionEditor(types: TypesFixture): PageEditorState {
        awaitTag(TypesTestTags.DESCRIPTION_EDITOR)
        waitUntil(timeoutMillis = 5_000) { types.session.editing.current?.isTypeDescription == true }
        return types.session.editing.current!!
    }

    /**
     * Waits (up to 5 s) until [condition] holds while the UI keeps running: the editor picks up typing in a composition
     * effect and writes it after its debounce, which a blocked test thread ([TypesFixture.awaitStore]) would stop.
     */
    private fun ComposeUiTest.awaitWhileComposing(condition: () -> Boolean) {
        waitUntil(timeoutMillis = 5_000) { condition() }
    }

    /** Puts the caret at the end of the description's last block, as a click there does. */
    private fun ComposeUiTest.focusDescription(editor: PageEditorState) {
        runOnIdle { editor.activate(editor.blocks.last().id, CaretPlacement.AtOffset(editor.blocks.last().text.length)) }
        waitForIdle()
        waitUntil(timeoutMillis = 5_000) { onAllNodes(isFocused() and hasSetTextAction()).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun theDescriptionIsTypedInTheBlockEditorKeptAndUndone() = runComposeUiTest {
        val types = showApp()
        // Person has no description: the editor shows its placeholder; nothing is written until the first block.
        openType("Person")
        val editor = awaitDescriptionEditor(types)
        awaitText(TypeTexts.DESCRIPTION_PLACEHOLDER)
        assertNull(runBlocking { types.store.loadTypeDescriptionPage(types.person) })
        onNodeWithText(TypeTexts.DESCRIPTION_PLACEHOLDER).performClick()
        focusDescription(editor)
        onNode(isFocused() and hasSetTextAction()).performTextInput("Someone I know.")
        awaitWhileComposing { types.descriptionText(types.person) == listOf("Someone I know.") }
        // The first block write created the hidden description page in the same operation.
        assertTrue(runBlocking { types.store.loadTypeDescriptionPage(types.person) }!!.isTypeDescription)
        onNodeWithText(TypeTexts.DESCRIPTION_PLACEHOLDER).assertDoesNotExist()
        // Reload: away to the overview (its row shows the first line) and back.
        onNodeWithTag(TypesTestTags.SIDEBAR_HEADER).performClick()
        awaitText("Someone I know.", substring = true)
        openType("Person")
        val reopened = awaitDescriptionEditor(types)
        awaitText("Someone I know.")
        // Undo works like a page's: Ctrl+Z in the description takes the typing back, the page's creation with it.
        focusDescription(reopened)
        onNode(isFocused() and hasSetTextAction()).performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.Z) } }
        awaitWhileComposing { types.descriptionText(types.person).isEmpty() }
        assertTrue(runBlocking { types.store.loadTypeDescriptionPage(types.person) }!!.deleted)
        awaitText(TypeTexts.DESCRIPTION_PLACEHOLDER)
        // Typing again brings the page back (the next write starts with type.createDescription again).
        focusDescription(reopened)
        onNode(isFocused() and hasSetTextAction()).performTextInput("Again.")
        awaitWhileComposing { types.descriptionText(types.person) == listOf("Again.") }
        assertEquals(false, runBlocking { types.store.loadTypeDescriptionPage(types.person) }?.deleted)
    }

    @Test
    fun theDescriptionOffersNoSubpages() = runComposeUiTest {
        val types = showApp()
        openType("Person")
        val editor = awaitDescriptionEditor(types)
        focusDescription(editor)
        val field = onNode(isFocused() and hasSetTextAction())
        // "/pa" matches "Page" on a page; here only the other commands are left.
        field.performTextInput("/pa")
        waitForIdle()
        val slashEntries = runOnIdle { editor.inlineMenuEntries }
        assertTrue(slashEntries.none { it is InlineMenuEntry.Command && it.command == SlashCommand.Page }, "$slashEntries")
        onNodeWithTag(INLINE_MENU_TAG).assertExists()
        onNode(hasText("Page") and hasAnyAncestor(hasTestTag(INLINE_MENU_TAG))).assertDoesNotExist()
        field.performKeyInput { pressKey(Key.Escape) }
        // The `[[` picker links to pages, but does not offer to create one.
        field.performTextInput(" [[Nothing like this")
        waitForIdle()
        val pickerEntries = runOnIdle { editor.inlineMenuEntries }
        assertTrue(runOnIdle { editor.inlineMenu } != null)
        assertTrue(pickerEntries.none { it is InlineMenuEntry.CreatePage }, "$pickerEntries")
        onNodeWithText("Create page", substring = true).assertDoesNotExist()
    }

    @Test
    fun theDescriptionPageIsNeverAPageOfTheWorkspace() = runComposeUiTest {
        val types = showApp()
        val lastPage = types.session.controller.currentPageId.value
        openType("Book")
        val editor = awaitDescriptionEditor(types)
        val descriptionPage = descriptionPageIdOf(types.book)
        assertEquals(descriptionPage, editor.pageId)
        awaitText(TypesFixture.BOOK_DESCRIPTION_FIRST_LINE)
        focusDescription(editor)
        onNode(isFocused() and hasSetTextAction()).performTextInput(" Zanzibar")
        awaitWhileComposing { types.descriptionText(types.book).last().endsWith("Zanzibar") }
        // Stay longer than a "Most visited" visit counts.
        Thread.sleep(SearchLocalSettings.VISIT_MIN_MILLIS + 200)
        waitForIdle()
        val sidebarId = descriptionPage.toSidebar()
        fun idsOf(nodes: List<SidebarNode>): List<io.hiki.app.sidebar.PageId> = nodes.flatMap { listOf(it.id) + idsOf(it.children) }
        assertTrue(sidebarId !in idsOf(types.session.pageTree.tree.value))
        assertTrue(types.session.pageTree.trash.value.none { it.node.id == sidebarId })
        assertEquals(lastPage, types.session.controller.currentPageId.value)
        assertTrue(types.session.settings.lastOpenedPageId.value != sidebarId)
        assertTrue(sidebarId !in types.session.searchSettings.recentPageIds.value)
        assertTrue(sidebarId !in types.session.searchSettings.visitCounts.value)
        val hits = runBlocking { types.session.search.search(io.hiki.storage.PageSearchRequest(listOf("Zanzibar"), listFiltered = true)) }
        assertTrue(sidebarId !in hits.filteredPages.orEmpty() && hits.contentHits.isEmpty(), "$hits")
    }

    @Test
    fun duplicateOpensTheCopyWithThePropertiesAndTheDescription() = runComposeUiTest {
        val types = showApp()
        openType("Book")
        onNodeWithTag(TypesTestTags.MORE).performClick()
        awaitText("Duplicate")
        onNodeWithText("Duplicate").performClick()
        types.awaitStore { types.type("Book copy") != null }
        val copy = types.type("Book copy")!!
        waitUntil(timeoutMillis = 5_000) { runCatching { onNodeWithTag(TypesTestTags.NAME).assertTextEquals("Book copy") }.isSuccess }
        assertEquals("menu_book", copy.icon)
        assertEquals(
            types.registry().liveProperties(types.book).map { it.name to it.valueType },
            types.registry().liveProperties(copy.id).map { it.name to it.valueType },
        )
        assertEquals(types.bookDescription(), types.descriptionText(copy.id))
        // The copy's screen shows its description in the editor; no page implements the copy.
        val editor = awaitDescriptionEditor(types)
        assertEquals(descriptionPageIdOf(copy.id), editor.pageId)
        awaitText(TypesFixture.BOOK_DESCRIPTION_FIRST_LINE)
        awaitText("Duplicated as “Book copy”.")
        assertTrue(runBlocking { types.store.pagesOfType(copy.id) }.isEmpty())
    }

    @Test
    fun theOverviewShowsTheRealCountsAndTheDescriptionsFirstLine() = runComposeUiTest {
        showApp()
        onNodeWithTag(TypesTestTags.SIDEBAR_HEADER).performClick()
        awaitText("6 properties · used by 6 pages · ${TypesFixture.BOOK_DESCRIPTION_FIRST_LINE}")
        // Task: The Hobbit and three more; Person: no page, no description.
        awaitText("4 properties · used by 4 pages")
        awaitText("2 properties · used by 0 pages")
    }

    @Test
    fun openTheTypeScreenFromAPagesTypeChipAndFromSearch() = runComposeUiTest {
        showApp()
        // The Hobbit (the first page) implements Book and Task: its chip's body opens the type.
        awaitTag(PropertiesTestTags.typeChip("Book"))
        onNodeWithTag(PropertiesTestTags.typeChip("Book")).performClick()
        awaitTag(TypesTestTags.NAME)
        onNodeWithTag(TypesTestTags.NAME).assertTextEquals("Book")
        // Ctrl+K: All lists a type only on a strong match ("Rec" starts "Recipe" with 3+ characters).
        onNodeWithTag(TypesTestTags.NAME).performClick()
        onNodeWithTag(TypesTestTags.NAME).performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.K) } }
        awaitTag(SearchTestTags.FIELD)
        onNodeWithTag(SearchTestTags.FIELD).performTextInput("Rec")
        awaitTag("search-type-Recipe")
        // Tab ×3: the Types scope lists every type containing the query.
        repeat(3) { onNodeWithTag(SearchTestTags.FIELD).performKeyInput { pressKey(Key.Tab) } }
        waitForIdle()
        onNodeWithTag(SearchTestTags.FIELD).performKeyInput { pressKey(Key.Backspace); pressKey(Key.Backspace); pressKey(Key.Backspace) }
        onNodeWithTag(SearchTestTags.FIELD).performTextInput("as")
        awaitTag("search-type-Task")
        onNodeWithTag("search-type-Task").performClick()
        waitUntil(timeoutMillis = 5_000) {
            runCatching { onNodeWithTag(TypesTestTags.NAME).assertTextEquals("Task") }.isSuccess
        }
        onNodeWithTag(SearchTestTags.FIELD).assertDoesNotExist()
    }

    @Test
    fun aTagPropertyShowsAsTagInTheTypeField() = runComposeUiTest {
        val types = showApp()
        openType("Book")
        expand("edition")
        onNodeWithTag(TypesTestTags.propertyType("edition")).performClick()
        pickInDropdown("Tag")
        // Values that won't convert ask first.
        if (onAllNodesWithTag(TypesTestTags.RETYPE_DIALOG).fetchSemanticsNodes().isNotEmpty()) {
            dialogButton(TypesTestTags.RETYPE_DIALOG, "Change type").performClick()
        }
        types.awaitStore { types.property(types.book, "edition")?.valueType == ValueType.Tag }
        // Stored as a Tag, the Type field says "Tag" (not "Text").
        waitUntil(timeoutMillis = 5_000) {
            onAllNodes(hasText("Tag") and hasAnyAncestor(hasTestTag(TypesTestTags.propertyType("edition"))), useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        onAllNodes(hasText("Text") and hasAnyAncestor(hasTestTag(TypesTestTags.propertyType("edition"))), useUnmergedTree = true)
            .fetchSemanticsNodes().let { assertTrue(it.isEmpty()) }
    }
}
