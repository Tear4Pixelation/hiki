package io.hiki.app.editor

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import io.hiki.app.code.CODE_FIELD_TAG
import io.hiki.app.databases.CELL_EDITOR_TAG
import io.hiki.app.databases.DatabasesFixture
import io.hiki.app.theme.HikiTheme
import io.hiki.core.editing.TextWithSelection
import io.hiki.core.embeds.InlineFormulas
import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.ValuePath
import io.hiki.core.properties.planSetValue
import io.hiki.core.query.InlineFormulaState
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Inline formulas in the editor (docs/editor.md §13, G43) over a real store and engine (the databases fixture's
 * "Grades" page; Algebra test has grade 1.7): typing `{=`, the chips' live values, atomic chips, `/link-property`,
 * editing a linked value in the chip's popover, broken links, and undo.
 */
@OptIn(ExperimentalTestApi::class)
class InlineFormulaUiTest {
    private fun ComposeUiTest.show(fixture: DatabasesFixture, dark: Boolean = false) {
        val pages = fixture.pages.map { (title, id) -> LinkablePage(id, title) }
        setContent {
            HikiTheme(darkTheme = dark) {
                PageEditor(
                    editor = fixture.editor,
                    pageTitle = { id -> fixture.pages.entries.firstOrNull { it.value == id }?.key ?: "Grades".takeIf { id == fixture.hostPageId } },
                    onOpenPage = { fixture.opened += it },
                    onHistoryShortcut = { false },
                    contentPadding = PaddingValues(16.dp),
                    linkablePages = pages,
                    storedTitle = "Grades",
                    modifier = Modifier.size(900.dp, 700.dp),
                    header = {},
                )
            }
        }
    }

    private val intro = "Grades of this school year."

    /** Puts [text] into the first block as one edit (one undo step) and leaves it inactive. */
    private fun ComposeUiTest.setFirstBlock(fixture: DatabasesFixture, text: String) {
        runOnIdle {
            fixture.editor.activate(fixture.firstBlockId, CaretPlacement.AtOffset(0))
            fixture.editor.editActiveText { TextWithSelection(text, text.length, text.length) }
            fixture.editor.deactivate()
        }
        waitForIdle()
    }

    private fun firstText(fixture: DatabasesFixture): String = fixture.editor.blocks.first { it.id == fixture.firstBlockId }.text

    private fun ComposeUiTest.awaitValue(fixture: DatabasesFixture, code: String, display: (String) -> Boolean) {
        fun shown(): String? {
            val result = fixture.editor.formulaValues[code] ?: return null
            return result.linked?.let { linked -> ChipContent.linkedValueText(linked, result) } ?: (result.state as? InlineFormulaState.Value)?.display
        }
        try {
            waitUntil(timeoutMillis = 10_000) { shown()?.let(display) == true }
        } catch (timeout: androidx.compose.ui.test.ComposeTimeoutException) {
            throw AssertionError("value of `$code`: ${shown()} (${fixture.editor.formulaValues[code]?.state})", timeout)
        }
        waitForIdle()
    }

    /** The text node of an inactive block showing [fragment] (spaces in chips are no-break spaces). */
    private fun ComposeUiTest.chipText(fragment: String): SemanticsNodeInteraction = onNode(hasText(fragment.replace(" ", NBSP), substring = true))

    /** Clicks the middle of the first chip of the inactive block shown by [node]. */
    private fun ComposeUiTest.clickChip(node: SemanticsNodeInteraction, chipStart: Int) {
        val layouts = ArrayList<TextLayoutResult>()
        node.fetchSemanticsNode().config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
        val layout = layouts.single()
        val box = layout.getBoundingBox(chipStart + 3)
        node.performMouseInput { click(Offset(box.center.x, box.center.y)) }
        waitForIdle()
    }

    @Test
    fun typingBraceEqualsOpensTheCodeFieldAndDoneInsertsAChipWithItsValueInOneUndoStep() = runComposeUiTest {
        DatabasesFixture(withBlock = false).open().use { fixture ->
            show(fixture)
            runOnIdle { fixture.editor.activate(fixture.firstBlockId, CaretPlacement.AtOffset(intro.length)) }
            waitForIdle()
            onNode(isFocused() and hasSetTextAction()).performTextInput(" ")
            waitForIdle()
            onNode(isFocused() and hasSetTextAction()).performTextInput("{=")
            waitForIdle()
            assertTrue(runOnIdle { fixture.editor.formulaEdit is PageEditorState.FormulaEdit.New })
            onNodeWithTag(FORMULA_FIELD_POPOVER_TAG).assertExists()
            onNodeWithTag(CODE_FIELD_TAG).performTextInput("pages(Assessment).count()")
            onNodeWithTag(FORMULA_FIELD_DONE_TAG).performClick()
            waitForIdle()
            assertEquals("$intro {= pages(Assessment).count() }", firstText(fixture))
            assertNull(runOnIdle { fixture.editor.formulaEdit })
            // The caret is right after the chip; the chip shows the value: 5 complete assessments (one lacks its grade).
            assertEquals(firstText(fixture).length, runOnIdle { fixture.editor.blockField.selection.start })
            awaitValue(fixture, "pages(Assessment).count()") { it == "5" }
            runOnIdle { fixture.editor.deactivate() }
            waitForIdle()
            chipText("fx 5").assertExists()
            // `{=` and the formula are one undo step (the space typed before is its own).
            runBlocking { fixture.editor.undo() }
            waitForIdle()
            assertEquals("$intro ", firstText(fixture))
            assertEquals(listOf("$intro "), fixture.blockTexts().take(1))
        }
    }

    @Test
    fun escapeLeavesTheTypedBraceEquals() = runComposeUiTest {
        DatabasesFixture(withBlock = false).open().use { fixture ->
            show(fixture)
            runOnIdle { fixture.editor.activate(fixture.firstBlockId, CaretPlacement.AtOffset(intro.length)) }
            waitForIdle()
            onNode(isFocused() and hasSetTextAction()).performTextInput("{=")
            waitForIdle()
            onNodeWithTag(CODE_FIELD_TAG).performKeyInput { pressKey(Key.Escape) }
            waitForIdle()
            assertNull(runOnIdle { fixture.editor.formulaEdit })
            assertEquals("$intro{=", firstText(fixture))
            assertEquals(listOf("$intro{="), fixture.blockTexts().take(1))
        }
    }

    @Test
    fun linkPropertyInsertsALiveChipThatFollowsThePropertyAndCanBeEditedInItsPopover() = runComposeUiTest {
        DatabasesFixture(withBlock = false).open().use { fixture ->
            show(fixture)
            val algebra = fixture.pages.getValue("Algebra test")
            runOnIdle { fixture.editor.activate(fixture.firstBlockId, CaretPlacement.AtOffset(intro.length)) }
            waitForIdle()
            onNode(isFocused() and hasSetTextAction()).performTextInput(" /link-prop")
            waitForIdle()
            onNodeWithText("Link property").assertExists()
            onNode(isFocused()).performKeyInput { pressKey(Key.Enter) }
            waitForIdle()
            onNodeWithTag(LINK_PROPERTY_PICKER_TAG).assertExists()
            // Step 1: the page; step 2: its property; step 3: no label.
            val pickerField = isFocused() and hasSetTextAction() and hasAnyAncestor(hasTestTag(LINK_PROPERTY_PICKER_TAG))
            onNode(pickerField).performTextInput("Algebra")
            waitForIdle()
            onNode(pickerField).performKeyInput { pressKey(Key.Enter) }
            waitUntil(timeoutMillis = 10_000) { runCatching { onNodeWithText("grade").assertExists() }.isSuccess }
            onNodeWithText("grade").performClick()
            waitForIdle()
            onNode(pickerField).performKeyInput { pressKey(Key.Enter) }
            waitForIdle()
            onNodeWithTag(LINK_PROPERTY_PICKER_TAG).assertDoesNotExist()
            val code = InlineFormulas.linkPropertyCode(null, algebra, listOf(fixture.grade))
            assertEquals("$intro {= $code }", firstText(fixture))
            awaitValue(fixture, code) { it == "1.7" }
            runOnIdle { fixture.editor.deactivate() }
            waitForIdle()
            chipText("Algebra test · grade 1.7").assertExists()

            // The chip follows the property.
            runBlocking {
                val rows = fixture.store.loadAllValues().filter { it.pageId == algebra }
                fixture.store.writer.submit(planSetValue(algebra, ValuePath.of(PathSegment.Property(fixture.grade)), PropertyValue.Number("2.0"), rows))
            }
            awaitValue(fixture, code) { it == "2" }
            chipText("Algebra test · grade 2").assertExists()

            // A click on the chip opens its popover; the value is edited in place on Algebra test (one undo step here).
            clickChip(chipText("Algebra test · grade 2"), chipStart = "$intro ".length)
            onNodeWithTag(CHIP_POPOVER_TAG).assertExists()
            onNodeWithTag(CELL_EDITOR_TAG).performTextReplacement("2,9")
            onNodeWithTag(CELL_EDITOR_TAG).performKeyInput { pressKey(Key.Enter) }
            waitForIdle()
            waitUntil(timeoutMillis = 10_000) { fixture.value(algebra, fixture.grade) == PropertyValue.Number("2.9") }
            awaitValue(fixture, code) { it == "2.9" }
            onNodeWithTag(CHIP_POPOVER_TAG).assertDoesNotExist()
            runBlocking { fixture.editor.undo() }
            waitUntil(timeoutMillis = 10_000) { fixture.value(algebra, fixture.grade) == PropertyValue.Number("2.0") }
            // The text is untouched by the value edit and its undo.
            assertEquals("$intro {= $code }", firstText(fixture))
        }
    }

    @Test
    fun backspaceDeletesTheWholeChipAndTheCaretSkipsOverIt() = runComposeUiTest {
        DatabasesFixture(withBlock = false).open().use { fixture ->
            show(fixture)
            val text = "a {= 1 + 2 } b"
            setFirstBlock(fixture, text)
            awaitValue(fixture, "1 + 2") { it == "3" }
            val formula = InlineFormulas.of(text).single()
            runOnIdle { fixture.editor.activate(fixture.firstBlockId, CaretPlacement.AtOffset(formula.raw.start)) }
            waitForIdle()
            val field = onNode(isFocused() and hasSetTextAction())
            // → before the chip jumps behind it, ← back before it.
            field.performKeyInput { pressKey(Key.DirectionRight) }
            waitForIdle()
            assertEquals(formula.raw.end, runOnIdle { fixture.editor.blockField.selection.start })
            field.performKeyInput { pressKey(Key.DirectionLeft) }
            waitForIdle()
            assertEquals(formula.raw.start, runOnIdle { fixture.editor.blockField.selection.start })
            // A caret placed inside the formula's text moves out of it.
            runOnIdle { fixture.editor.blockField.edit { selection = androidx.compose.ui.text.TextRange(formula.raw.start + 4) } }
            waitForIdle()
            val snapped = runOnIdle { fixture.editor.blockField.selection.start }
            assertTrue(snapped == formula.raw.start || snapped == formula.raw.end, "caret at $snapped")
            // Backspace right after the chip first selects it whole, a second press deletes it; undo brings it back.
            runOnIdle { fixture.editor.blockField.edit { selection = androidx.compose.ui.text.TextRange(formula.raw.end) } }
            waitForIdle()
            field.performKeyInput { pressKey(Key.Backspace) }
            waitForIdle()
            assertEquals(text, firstText(fixture))
            assertEquals(formula.raw.start to formula.raw.end, runOnIdle { fixture.editor.blockField.selection.let { it.min to it.max } })
            field.performKeyInput { pressKey(Key.Backspace) }
            waitForIdle()
            assertEquals("a  b", firstText(fixture))
            assertEquals(2, runOnIdle { fixture.editor.blockField.selection.start })
            runBlocking { fixture.editor.undo() }
            waitForIdle()
            assertEquals(text, firstText(fixture))
            // Delete right before it does the same.
            runOnIdle { fixture.editor.activate(fixture.firstBlockId, CaretPlacement.AtOffset(formula.raw.start)) }
            waitForIdle()
            onNode(isFocused() and hasSetTextAction()).performKeyInput { pressKey(Key.Delete) }
            waitForIdle()
            assertEquals(text, firstText(fixture))
            onNode(isFocused() and hasSetTextAction()).performKeyInput { pressKey(Key.Delete) }
            waitForIdle()
            assertEquals("a  b", firstText(fixture))
        }
    }

    @Test
    fun enterOnASelectedChipOpensTheFormulaPopoverAndEditFormulaReplacesTheCode() = runComposeUiTest {
        DatabasesFixture(withBlock = false).open().use { fixture ->
            show(fixture)
            val text = "Sum {= 1 + 2 }"
            setFirstBlock(fixture, text)
            awaitValue(fixture, "1 + 2") { it == "3" }
            val formula = InlineFormulas.of(text).single()
            runOnIdle { fixture.editor.activate(fixture.firstBlockId, CaretPlacement.AtOffset(formula.raw.start, formula.raw.end)) }
            waitForIdle()
            onNode(isFocused() and hasSetTextAction()).performKeyInput { pressKey(Key.Enter) }
            waitForIdle()
            onNodeWithTag(CHIP_POPOVER_TAG).assertExists()
            onNodeWithText("Inline formula").assertExists()
            onNodeWithText("Edit formula").performClick()
            waitForIdle()
            onNodeWithTag(CODE_FIELD_TAG).performTextReplacement("2 * 5")
            onNodeWithTag(FORMULA_FIELD_DONE_TAG).performClick()
            waitForIdle()
            assertEquals("Sum {= 2 * 5 }", firstText(fixture))
            awaitValue(fixture, "2 * 5") { it == "10" }
            runBlocking { fixture.editor.undo() }
            waitForIdle()
            assertEquals(text, firstText(fixture))
        }
    }

    @Test
    fun aLinkToADeletedPageShowsABrokenChip() = runComposeUiTest {
        DatabasesFixture(withBlock = false).open().use { fixture ->
            show(fixture)
            val gone = PageId.generate()
            val text = "Old: " + InlineFormulas.linkPropertyText("Old grade", gone, listOf(fixture.grade))
            setFirstBlock(fixture, text)
            val code = InlineFormulas.of(text).single().source
            waitUntil(timeoutMillis = 10_000) { fixture.editor.formulaValues[code]?.linked?.broken == true }
            waitForIdle()
            chipText("Old grade").assertExists()
            assertEquals(ChipKind.Broken, ChipContent.of(code, fixture.editor.formulaValues[code]).kind)
            clickChip(chipText("Old grade"), chipStart = "Old: ".length)
            onNodeWithTag(CHIP_POPOVER_TAG).assertExists()
            assertNotNull(onNodeWithText("Edit formula").fetchSemanticsNode())
        }
    }
}
