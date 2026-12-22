package io.hiki.app.types

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.click
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.HikiApp
import io.hiki.app.SessionState
import io.hiki.app.code.CODE_FIELD_TAG
import io.hiki.app.properties.FORMULA_POPOVER_TAG
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.properties.PropertiesTestTags
import io.hiki.app.shell.ShellShortcuts
import io.hiki.app.sidebar.HistoryOutcome
import io.hiki.core.databases.StoredCode
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Computed properties in the real app (headless desktop) over a real store (hiki/docs/ui-types.md "Computed
 * properties", ui-properties.md "Computed properties on pages"): adding one and typing its formula (saved while it
 * checks, one undo step per focus session, the preview), an error keeping the last working formula, a cycle, retyping
 * to and from Computed, the value on a page with its popover and preview item, and a rename rewriting the formula.
 */
@OptIn(ExperimentalTestApi::class)
class ComputedPropertiesUiTest {
    private var fixture: TypesFixture? = null

    @AfterTest
    fun cleanUp() {
        fixture?.close()
    }

    /** Opens the fixture with [seed] written first (computed properties), then the app. */
    private fun ComposeUiTest.showApp(seed: (TypesFixture) -> List<Change> = { emptyList() }): TypesFixture {
        val opened = TypesFixture().open()
        fixture = opened
        val changes = seed(opened)
        if (changes.isNotEmpty()) {
            runBlocking { opened.store.writer.submit(changes) }
            opened.awaitStore { opened.registry().allProperties.any { it.isComputed } }
        }
        val shortcuts = ShellShortcuts()
        setContent {
            CompositionLocalProvider(LocalReducedMotion provides true) {
                Box(Modifier.size(1280.dp, 900.dp).onPreviewKeyEvent(shortcuts::dispatch)) {
                    HikiApp(SessionState.Ready(opened.session), shortcuts)
                }
            }
        }
        waitForIdle()
        return opened
    }

    /**
     * Waits until [condition] holds in the store, letting frames run meanwhile (the field's edits reach the type editor
     * from a composition effect, so blocking the UI thread would hold them back).
     */
    private fun ComposeUiTest.awaitStored(fixture: TypesFixture, condition: () -> Boolean) {
        waitUntil(timeoutMillis = 10_000) {
            runBlocking { fixture.store.awaitIdle() }
            condition()
        }
    }

    private fun ComposeUiTest.awaitTag(tag: String) {
        waitUntil(timeoutMillis = 10_000) { onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun ComposeUiTest.awaitText(text: String, substring: Boolean = false) {
        waitUntil(timeoutMillis = 10_000) { onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun ComposeUiTest.openType(name: String) {
        onNodeWithTag(TypesTestTags.SIDEBAR_HEADER).performClick()
        awaitTag(TypesTestTags.overviewRow(name))
        onNodeWithTag(TypesTestTags.overviewRow(name)).performClick()
        awaitTag(TypesTestTags.NAME)
        waitForIdle()
    }

    private fun ComposeUiTest.expand(property: String) {
        onNodeWithTag(TypesTestTags.property(property)).performScrollTo().performClick()
        awaitTag(TypesTestTags.removeProperty(property))
    }

    private fun ComposeUiTest.pickInDropdown(query: String) {
        awaitTag(PropertiesTestTags.TYPE_SEARCH)
        onNodeWithTag(PropertiesTestTags.TYPE_SEARCH).performTextInput(query)
        waitForIdle()
        onNodeWithTag(PropertiesTestTags.TYPE_SEARCH).performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
    }

    /** The formula field of [property] (under its formula section). */
    private fun ComposeUiTest.formulaField(property: String) =
        onNode(hasTestTag(CODE_FIELD_TAG) and androidx.compose.ui.test.hasAnyAncestor(hasTestTag(TypesTestTags.formula(property))))

    /** A computed property of Book seeded with [formula] (6 pages; `pages` is 310 on each). */
    private fun computed(fixture: TypesFixture, name: String, formula: String?, preview: Boolean = false, typeId: TypeId = fixture.book, id: PropertyId = PropertyId.generate()): List<Change> {
        val last = fixture.registry().liveProperties(typeId).maxOf { it.position }
        return buildList {
            add(Change.PropertyCreate(id, typeId, name, ValueType.Computed, position = FractionalIndex.between(last, null)))
            if (formula != null) add(Change.PropertySetFormula(id, StoredCode(formula)))
            if (preview) add(Change.PropertySetPreview(id, true))
        }
    }

    private fun stored(fixture: TypesFixture, name: String): PropertyDefinition? = fixture.property(fixture.book, name)

    @Test
    fun addingAComputedPropertyTypesItsFormulaWithAPreviewAndUndoesItInOneStep() = runComposeUiTest {
        val types = showApp()
        openType("Book")
        onNodeWithTag(TypesTestTags.ADD_PROPERTY).performScrollTo().performClick()
        awaitTag(PropertiesTestTags.ADD_NAME)
        onNodeWithTag(PropertiesTestTags.ADD_NAME).performTextInput("double")
        onNodeWithTag(PropertiesTestTags.ADD_NAME).performKeyInput { pressKey(Key.Enter) }
        pickInDropdown("Computed")
        onNodeWithTag(PropertiesTestTags.ADD_CONFIRM).performClick()
        // Never asks (nothing to fill): added at once, opened, the caret in the formula.
        awaitStored(types) { stored(types, "double")?.isComputed == true }
        onNodeWithTag(TypesTestTags.ADD_DIALOG).assertDoesNotExist()
        awaitTag(TypesTestTags.formula("double"))
        awaitText("Added “double”. Pages show it once the formula works.")
        waitUntil(timeoutMillis = 10_000) { onAllNodes(hasTestTag(CODE_FIELD_TAG) and isFocused()).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag(TypesTestTags.typeText("double"), useUnmergedTree = true).assertTextEquals("Computed · no formula yet")
        onNodeWithTag(TypesTestTags.PREVIEW_STATE).assertTextEquals(TypeTexts.PREVIEW_WRITE)

        // Two edits that check: each is saved, the collapsed row says what it returns, the preview shows the value.
        formulaField("double").performTextInput("this.pages")
        awaitStored(types) { stored(types, "double")?.formula?.text == "this.pages" }
        formulaField("double").performTextInput(" * 2")
        awaitStored(types) { stored(types, "double")?.formula?.text == "this.pages * 2" }
        waitUntil(timeoutMillis = 10_000) { runCatching { onNodeWithTag(TypesTestTags.PREVIEW_VALUE).assertTextEquals("620") }.isSuccess }
        onNodeWithTag(TypesTestTags.PREVIEW_PAGE).assertExists()
        waitUntil(timeoutMillis = 10_000) { runCatching { onNodeWithTag(TypesTestTags.typeText("double"), useUnmergedTree = true).assertTextEquals("Computed · Number") }.isSuccess }

        // Leaving the field ends the focus session.
        formulaField("double").performKeyInput { pressKey(Key.Escape) }
        waitForIdle()

        // Reopened, the field shows the stored formula.
        openType("Book")
        expand("double")
        formulaField("double").assertTextEquals("this.pages * 2")

        // One undo step takes the whole focus session back (both saves), not one per edit; the property stays.
        assertIs<HistoryOutcome.Applied>(runBlocking { types.session.controller.undo() })
        awaitStored(types) { stored(types, "double")?.let { it.formula == null } == true }
        waitUntil(timeoutMillis = 10_000) { runCatching { formulaField("double").assertTextEquals("") }.isSuccess }
    }

    @Test
    fun aFormulaWithAnErrorKeepsTheLastWorkingOneAndItsDraft() = runComposeUiTest {
        val types = showApp { computed(it, "double", "this.pages * 2") }
        openType("Book")
        expand("double")
        formulaField("double").performClick()
        formulaField("double").performTextReplacement("this.pagez * 2")
        awaitText("Unknown property “pagez”", substring = true)
        onNodeWithText(TypeTexts.FORMULA_ERROR_NOTE, substring = true).assertExists()
        awaitText(TypeTexts.PREVIEW_BROKEN)
        // Not saved: pages keep the last working formula.
        runBlocking { types.store.awaitIdle() }
        assertEquals("this.pages * 2", stored(types, "double")?.formula?.text)
        // The draft stays for the session: closed and reopened, it is still there with its error.
        formulaField("double").performKeyInput { pressKey(Key.Escape) }
        onNodeWithTag(TypesTestTags.done("double")).performScrollTo().performClick()
        waitForIdle()
        expand("double")
        formulaField("double").assertTextEquals("this.pagez * 2")
        awaitText("Unknown property “pagez”", substring = true)
        // Fixed, it is saved and the draft is gone.
        formulaField("double").performClick()
        formulaField("double").performTextReplacement("this.pages * 3")
        awaitStored(types) { stored(types, "double")?.formula?.text == "this.pages * 3" }
        assertTrue(types.types.formulaDrafts.isEmpty())
    }

    @Test
    fun formulasReadingEachOtherShowTheCycle() = runComposeUiTest {
        val types = showApp { fixture ->
            val first = computed(fixture, "first", "this.second + 1")
            val last = (first.first() as Change.PropertyCreate).position
            first + Change.PropertyCreate(PropertyId.generate(), fixture.book, "second", ValueType.Computed, position = FractionalIndex.between(last, null))
        }
        val second = types.property(types.book, "second")!!
        runBlocking { types.store.writer.submit(listOf(Change.PropertySetFormula(second.id, StoredCode("this.first + 1")))) }
        awaitStored(types) { types.property(types.book, "second")?.formula != null }
        openType("Book")
        expand("first")
        awaitText("use each other", substring = true)
        // Neither has a working formula: no result type.
        onNodeWithTag(TypesTestTags.typeText("second"), useUnmergedTree = true).assertTextEquals("Computed · no formula yet")
    }

    @Test
    fun retypingToComputedAsksWhatHappensToTheValuesAndBackDoesNot() = runComposeUiTest {
        val types = showApp()
        openType("Book")
        expand("edition")
        onNodeWithTag(TypesTestTags.propertyType("edition")).performClick()
        pickInDropdown("Computed")
        awaitTag(TypesTestTags.RETYPE_TO_COMPUTED_DIALOG)
        onNodeWithText("Make “edition” computed?").assertExists()
        onNodeWithText("6 pages have values for it.", substring = true).assertExists()
        onNodeWithText("Keep values").performClick()
        awaitStored(types) { stored(types, "edition")?.isComputed == true }
        awaitText("“edition” is now computed. Its old values stay on the pages as their own properties.")
        // The old values are the pages' own properties now (declared with the old type).
        val dune = types.pageId("Dune")
        assertTrue(types.liveValues().any { it.pageId == dune && (it.path.last as? PathSegment.Name)?.name == "edition" })
        // The formula field takes the focus; "Can be empty" and "Shareable" are gone, the note is there.
        awaitTag(TypesTestTags.formula("edition"))
        waitUntil(timeoutMillis = 10_000) { onAllNodes(hasTestTag(CODE_FIELD_TAG) and isFocused()).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag(TypesTestTags.switch("edition", "empty")).assertDoesNotExist()
        onNodeWithTag(TypesTestTags.switch("edition", "shared")).assertDoesNotExist()
        onNodeWithText("Computed and read-only on pages", substring = true).assertExists()

        // Away from Computed: no dialog.
        formulaField("edition").performKeyInput { pressKey(Key.Escape) }
        onNodeWithTag(TypesTestTags.propertyType("edition")).performClick()
        pickInDropdown("Number")
        awaitStored(types) { stored(types, "edition")?.valueType == ValueType.Number }
        onNodeWithTag(TypesTestTags.RETYPE_DIALOG).assertDoesNotExist()
        // `edition` may be empty: no page needs a value.
        awaitText("“edition” is now Number.")
    }

    @Test
    fun aRequiredPropertyRetypedFromComputedSaysHowManyPagesNeedAValue() = runComposeUiTest {
        val types = showApp { computed(it, "double", "this.pages * 2") }
        openType("Book")
        expand("double")
        onNodeWithTag(TypesTestTags.propertyType("double")).performClick()
        pickInDropdown("Number")
        awaitStored(types) { stored(types, "double")?.valueType == ValueType.Number }
        awaitText("“double” is now Number; 6 pages need a value.")
        assertNull(stored(types, "double")?.formula)
    }

    @Test
    fun aComputedValueOnAPageWithItsPreviewItemAndFormulaPopover() = runComposeUiTest {
        val types = showApp { computed(it, "double", "this.pages * 2", preview = true) }
        // The Hobbit is open: its collapsed preview has "double fx 620".
        awaitText("double fx 620", substring = true)
        onNodeWithTag(PropertiesTestTags.PROPERTIES_LINE).performClick()
        awaitTag(PropertiesTestTags.computed("double"))
        onNodeWithText("read-only").assertExists()
        onNodeWithTag(PropertiesTestTags.computed("double")).performClick()
        awaitTag(FORMULA_POPOVER_TAG)
        onNode(hasText("The Hobbit · double") and androidx.compose.ui.test.hasAnyAncestor(hasTestTag(FORMULA_POPOVER_TAG))).assertExists()
        onNodeWithText("Computed by the Book type, read-only. Defined once on the type, so every Book page has it.").assertExists()
        onNodeWithText("this.pages * 2").assertExists()
        onNodeWithText("Value").assertExists()
        // Edit in type “Book”: the type editor at that property.
        onNodeWithText("Edit in type “Book”").performClick()
        awaitTag(TypesTestTags.formula("double"))
        onNodeWithTag(TypesTestTags.NAME).assertTextEquals("Book")
        formulaField("double").assertTextEquals("this.pages * 2")
        assertTrue(types.property(types.book, "double")!!.isComputed)
    }

    @Test
    fun renamingAPropertyRewritesTheFormulaInTheSameUndoStep() = runComposeUiTest {
        val types = showApp { computed(it, "double", "this.pages * 2") }
        openType("Book")
        expand("pages")
        onNodeWithTag(TypesTestTags.propertyName("pages")).performTextReplacement("pageCount")
        onNodeWithTag(TypesTestTags.propertyName("pages")).performKeyInput { pressKey(Key.Enter) }
        awaitStored(types) { stored(types, "pageCount") != null && stored(types, "double")?.formula?.text == "this.pageCount * 2" }
        // One undo step: the name and the formula together.
        assertIs<HistoryOutcome.Applied>(runBlocking { types.session.controller.undo() })
        awaitStored(types) { stored(types, "pages") != null && stored(types, "double")?.formula?.text == "this.pages * 2" }
    }

    @Test
    fun theFunctionsSheetInsertsIntoTheOpenFormula() = runComposeUiTest {
        showApp { computed(it, "double", "this.pages") }
        openType("Book")
        expand("double")
        onNodeWithTag(TypesTestTags.functionsButton("double")).performClick()
        awaitTag(TypesTestTags.FUNCTIONS_SHEET)
        onNodeWithText(TypeTexts.FUNCTIONS_SUB).assertExists()
        // The field focused last gets the example at its caret (the click leaves the focus there).
        formulaField("double").performClick()
        formulaField("double").performTextInputSelection(androidx.compose.ui.text.TextRange("this.pages".length))
        onNodeWithTag(TypesTestTags.functionsExample(".count()")).performScrollTo().performClick()
        waitUntil(timeoutMillis = 10_000) { runCatching { formulaField("double").assertTextEquals("this.pages.count()") }.isSuccess }
        // With the property closed there is no field to insert into: a snackbar says so.
        formulaField("double").performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        // One thing per Esc: leaving the field keeps the sheet open (proposed in ui-types.md "Esc").
        onNodeWithTag(TypesTestTags.FUNCTIONS_SHEET).assertExists()
        // At this width (≤ 900 dp of content) the sheet overlays the end of the content: close the property by its row
        // (the item's top: its collapsed row is 48 dp).
        onNodeWithTag(TypesTestTags.property("double")).performScrollTo().performMouseInput { click(topLeft + androidx.compose.ui.geometry.Offset(80f, 20f)) }
        waitForIdle()
        onNodeWithTag(TypesTestTags.formula("double")).assertDoesNotExist()
        onNodeWithTag(TypesTestTags.FUNCTIONS_SHEET).assertExists()
        onNodeWithTag(TypesTestTags.functionsExample(".count()")).performScrollTo().performClick()
        awaitText(TypeTexts.NO_FORMULA_FIELD)
        // Its close button closes it.
        onNode(androidx.compose.ui.test.hasContentDescription("Close") and androidx.compose.ui.test.hasAnyAncestor(hasTestTag(TypesTestTags.FUNCTIONS_SHEET))).performClick()
        waitForIdle()
        onNodeWithTag(TypesTestTags.FUNCTIONS_SHEET).assertDoesNotExist()
    }
}
