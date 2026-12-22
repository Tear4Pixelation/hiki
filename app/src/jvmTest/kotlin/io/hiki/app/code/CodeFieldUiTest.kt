package io.hiki.app.code

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.unit.dp
import io.hiki.app.theme.HikiTheme
import io.hiki.core.lang.FormulaPlace
import io.hiki.core.lang.LangContext
import io.hiki.core.lang.LangSchema
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.SelectChoice
import io.hiki.core.model.ChoiceId
import io.hiki.core.model.TypeDefinition
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValueType
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.properties.TypeRegistry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A small schema for code-field tests and screenshots: Assessment (kind, grade, written) and Subject (subjectTag). */
object CodeTestSchema {
    val assessment = TypeId.generate()
    val subject = TypeId.generate()
    val registry: TypeRegistry = run {
        val positions = FractionalIndex.nBetween(null, null, 4)
        TypeRegistry(
            listOf(TypeDefinition(assessment, "Assessment", icon = "assignment"), TypeDefinition(subject, "Subject", icon = "school")),
            listOf(
                PropertyDefinition(PropertyId.generate(), assessment, "kind", ValueType.Select(listOf(SelectChoice(ChoiceId.generate(), "written"), SelectChoice(ChoiceId.generate(), "oral"))), position = positions[0]),
                PropertyDefinition(PropertyId.generate(), assessment, "grade", ValueType.Number, position = positions[1]),
                PropertyDefinition(PropertyId.generate(), assessment, "written", ValueType.Date, position = positions[2]),
                PropertyDefinition(PropertyId.generate(), subject, "subjectTag", ValueType.Text, position = positions[3]),
            ),
        )
    }
    val schema = LangSchema(registry, mapOf(assessment to 6, subject to 4))

    fun context(place: FormulaPlace = FormulaPlace.Query) = LangContext(schema, thisTypes = setOf(subject), place = place)
}

/** The code field on the real language (D3) in a headless composition: suggestions, diagnostics, menu keys, submit and Esc. */
@OptIn(ExperimentalTestApi::class)
class CodeFieldUiTest {
    private val language = AppLanguage
    private val context = CodeTestSchema.context()

    @Test
    fun typingSuggestsAndEnterAccepts() = runComposeUiTest {
        val state = HikiCodeFieldState()
        val changes = ArrayList<String>()
        setContent {
            HikiTheme(darkTheme = false) {
                Box(Modifier.padding(16.dp)) {
                    HikiCodeField(state, language, context, Modifier.width(500.dp), label = "Query", onChange = { text, _ -> changes += text })
                }
            }
        }
        onNodeWithTag(CODE_FIELD_TAG).performClick()
        onNodeWithTag(CODE_FIELD_TAG).performTextInput("pag")
        waitForIdle()
        assertTrue(state.isMenuOpen)
        onNodeWithTag(CODE_SUGGESTIONS_TAG, useUnmergedTree = true).assertExists()
        // The language's suggestions: `pages(…)` among the functions; Enter accepts the highlighted one.
        val pages = state.completion!!.items.indexOfFirst { it.match == "pages" }
        assertTrue(pages >= 0, state.completion!!.items.map { it.label }.toString())
        repeat(pages) { onNodeWithTag(CODE_FIELD_TAG).performKeyInput { pressKey(Key.DirectionDown) } }
        onNodeWithTag(CODE_FIELD_TAG).performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        // `pages(` was inserted and, ending in `(`, the menu opened again with the types and their page counts.
        assertEquals("pages(", state.text)
        assertTrue(state.isMenuOpen)
        assertEquals(listOf("Assessment", "Subject"), state.completion!!.items.map { it.label })
        assertEquals("6 pages", state.completion!!.items.first().detail)
        onNodeWithTag(CODE_FIELD_TAG).performKeyInput { pressKey(Key.Tab) }
        waitForIdle()
        assertEquals("pages(Assessment)", state.text)
        assertFalse(state.isMenuOpen)
        assertEquals("pages(Assessment)", changes.last())
        // Properties after `it.` inside `.where(`.
        onNodeWithTag(CODE_FIELD_TAG).performTextInput(".where(it.")
        waitForIdle()
        assertTrue(state.isMenuOpen)
        assertTrue(state.completion!!.items.map { it.match }.containsAll(listOf("kind", "grade", "written")), state.completion!!.items.map { it.label }.toString())
    }

    /** Auto-indent (ui-code-field.md "Multi-line editing"): Enter keeps the indent, a chained `.` indents one level. */
    @Test
    fun enterAndAChainedDotIndent() = runComposeUiTest {
        val state = HikiCodeFieldState()
        setContent {
            HikiTheme(darkTheme = false) {
                HikiCodeField(state, language, context, Modifier.width(500.dp), label = "Query")
            }
        }
        onNodeWithTag(CODE_FIELD_TAG).performClick()
        onNodeWithTag(CODE_FIELD_TAG).performTextInput("pages(Assessment)")
        waitForIdle()
        assertFalse(state.isMenuOpen)
        onNodeWithTag(CODE_FIELD_TAG).performKeyInput { pressKey(Key.Enter) }
        onNodeWithTag(CODE_FIELD_TAG).performTextInput(".")
        waitForIdle()
        assertEquals("pages(Assessment)\n    .", state.text)
        onNodeWithTag(CODE_FIELD_TAG).performKeyInput { pressKey(Key.Escape) }
        onNodeWithTag(CODE_FIELD_TAG).performTextInput("where(")
        onNodeWithTag(CODE_FIELD_TAG).performKeyInput { pressKey(Key.Escape) }
        onNodeWithTag(CODE_FIELD_TAG).performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        assertEquals("pages(Assessment)\n    .where(\n        ", state.text)
        // Backspace with only indent to its left joins the line onto the one above.
        onNodeWithTag(CODE_FIELD_TAG).performKeyInput { pressKey(Key.Backspace) }
        waitForIdle()
        assertEquals("pages(Assessment)\n    .where(", state.text)
        onNodeWithTag(CODE_FIELD_TAG).performKeyInput { pressKey(Key.Backspace) }
        waitForIdle()
        assertEquals("pages(Assessment)\n    .where", state.text, "not in the indent: one character")
    }

    @Test
    fun diagnosticsUnderlineAndExplainTheFirstError() = runComposeUiTest {
        val state = HikiCodeFieldState()
        setContent {
            HikiTheme(darkTheme = false) {
                HikiCodeField(state, language, context, Modifier.width(500.dp), label = "Query")
            }
        }
        onNodeWithTag(CODE_FIELD_TAG).performClick()
        onNodeWithTag(CODE_FIELD_TAG).performTextInput("pages(Assesment)")
        waitForIdle()
        val error = assertNotNull(state.analysis.error)
        // The range covers the misspelt name; the message shows under the field.
        assertEquals("Assesment", state.text.substring(error.range.start, error.range.end))
        onNodeWithText(error.message, substring = true).assertExists()
        onNodeWithText("—").assertExists()
        onNodeWithTag(CODE_FIELD_TAG).performTextReplacement("pages(Assessment).where(it.grade > 2)")
        waitForIdle()
        assertNull(state.analysis.error)
        // The status line's "Returns" chip shows the result type.
        onNodeWithText("List of Assessment pages").assertExists()
        // A query must give pages (D3.7).
        onNodeWithTag(CODE_FIELD_TAG).performTextReplacement("pages(Assessment).count()")
        waitForIdle()
        assertNotNull(state.analysis.error)
    }

    @Test
    fun escClosesOnlyTheMenuThenLeavesTheField() = runComposeUiTest {
        val state = HikiCodeFieldState()
        var escaped = 0
        setContent {
            HikiTheme(darkTheme = false) {
                HikiCodeField(state, language, context, Modifier.width(500.dp), onEscape = { escaped++ })
            }
        }
        onNodeWithTag(CODE_FIELD_TAG).performClick()
        onNodeWithTag(CODE_FIELD_TAG).performTextInput("pages(Assessment).")
        waitForIdle()
        assertTrue(state.isMenuOpen)
        onNodeWithTag(CODE_FIELD_TAG).performKeyInput { pressKey(Key.DirectionDown) }
        assertEquals(1, state.highlighted)
        onNodeWithTag(CODE_FIELD_TAG).performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        assertFalse(state.isMenuOpen)
        onNodeWithTag(CODE_FIELD_TAG).assertIsFocused()
        assertEquals(0, escaped)
        onNodeWithTag(CODE_FIELD_TAG).performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        onNodeWithTag(CODE_FIELD_TAG).assertIsNotFocused()
        assertEquals(1, escaped)
    }

    @Test
    fun ctrlSpaceSuggestsAndSingleLineEnterSubmits() = runComposeUiTest {
        val state = HikiCodeFieldState()
        val submitted = ArrayList<String>()
        setContent {
            HikiTheme(darkTheme = false) {
                HikiCodeField(state, language, CodeTestSchema.context(FormulaPlace.Computed), Modifier.width(500.dp), multiline = false, label = "Formula", onSubmit = { text, _ -> submitted += text })
            }
        }
        onNodeWithTag(CODE_FIELD_TAG).performClick()
        onNodeWithTag(CODE_FIELD_TAG).performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.Spacebar) } }
        waitForIdle()
        assertTrue(state.isMenuOpen)
        onNodeWithTag(CODE_FIELD_TAG).performKeyInput { pressKey(Key.Escape) }
        onNodeWithTag(CODE_FIELD_TAG).performTextInput("1 + 2")
        onNodeWithTag(CODE_FIELD_TAG).performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        assertEquals(listOf("1 + 2"), submitted)
        assertEquals("1 + 2", state.text)
        // The status line: "Returns" and the result type.
        onNodeWithText("Returns").assertExists()
        onNodeWithText("Number").assertExists()
    }
}
