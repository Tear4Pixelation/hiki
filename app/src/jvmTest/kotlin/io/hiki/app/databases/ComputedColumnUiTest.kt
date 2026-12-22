package io.hiki.app.databases

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.editor.PageEditor
import io.hiki.app.theme.HikiTheme
import io.hiki.core.databases.ColumnConfig
import io.hiki.core.databases.StoredCode
import io.hiki.core.databases.fieldKey
import io.hiki.core.model.PropertyId
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A computed column (ui-databases.md "Cells": `fx` + value; D5 `CellState.Computed` / `Error`): Assessment's
 * `double` (`this.grade * 2`) and a broken `broken` shown in the "By kind" table, and the formula popover of a cell.
 */
@OptIn(ExperimentalTestApi::class)
class ComputedColumnUiTest {
    private val double = PropertyId.generate()
    private val broken = PropertyId.generate()

    private fun ComposeUiTest.show(fixture: DatabasesFixture) {
        setContent {
            HikiTheme(darkTheme = false) {
                PageEditor(
                    editor = fixture.editor,
                    pageTitle = { "Grades" },
                    onOpenPage = { fixture.opened += it },
                    onHistoryShortcut = { false },
                    contentPadding = PaddingValues(16.dp),
                    linkablePages = emptyList(),
                    storedTitle = "Grades",
                    modifier = Modifier.size(1200.dp, 1000.dp),
                    header = {},
                )
            }
        }
    }

    /** Adds the two computed properties to Assessment (in the store) and shows them as the table's last columns. */
    private fun ComposeUiTest.showComputedColumns(fixture: DatabasesFixture) {
        val last = fixture.registry.liveProperties(fixture.assessment).maxOf { it.position }
        val first = FractionalIndex.between(last, null)
        runBlocking {
            fixture.store.writer.submit(
                listOf(
                    Change.PropertyCreate(double, fixture.assessment, "double", ValueType.Computed, position = first),
                    Change.PropertySetFormula(double, StoredCode("this.grade * 2")),
                    Change.PropertyCreate(broken, fixture.assessment, "broken", ValueType.Computed, position = FractionalIndex.between(first, null)),
                    Change.PropertySetFormula(broken, StoredCode("this.grade +")),
                ),
            )
            fixture.engine.awaitApplied()
        }
        show(fixture)
        waitUntil(timeoutMillis = 10_000) { fixture.block.result.rows.size == 5 }
        runOnIdle {
            fixture.block.updateView { view ->
                val end = view.columns.values.maxOf { it.position }
                val doublePosition = FractionalIndex.between(end, null)
                view.copy(
                    columns = view.columns +
                        (fixture.field(fixture.assessment, double).fieldKey to ColumnConfig(doublePosition, 110)) +
                        (fixture.field(fixture.assessment, broken).fieldKey to ColumnConfig(FractionalIndex.between(doublePosition, null), 140)),
                )
            }
        }
        waitForIdle()
    }

    private fun ComposeUiTest.awaitText(text: String) {
        waitUntil(timeoutMillis = 10_000) { onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun aComputedColumnShowsValuesAndErrorsAndItsCellOpensTheFormulaPopover() = runComposeUiTest {
        DatabasesFixture().open().use { fixture ->
            showComputedColumns(fixture)
            // Algebra test's grade is 1.7: its double is 3.4; the broken formula shows "Formula error" on every row.
            awaitText("3.4")
            awaitText("Formula error")
            assertEquals(5, onAllNodesWithText("Formula error").fetchSemanticsNodes().size)
            onAllNodesWithText("3.4").fetchSemanticsNodes()
            onNode(hasText("3.4")).performClick()
            waitUntil(timeoutMillis = 10_000) { runCatching { onNodeWithTag(FORMULA_POPOVER_TAG).assertExists() }.isSuccess }
            fun inPopover(text: String) = onNode(hasText(text) and hasAnyAncestor(hasTestTag(FORMULA_POPOVER_TAG)))
            waitUntil(timeoutMillis = 10_000) { runCatching { inPopover("Algebra test · double").assertExists() }.isSuccess }
            inPopover("this.grade * 2").assertExists()
            inPopover("Value").assertExists()
            inPopover("Open Algebra test").assertExists()
            // "Open Algebra test" opens the page.
            inPopover("Open Algebra test").performClick()
            waitForIdle()
            assertEquals(listOf(fixture.pages.getValue("Algebra test")), fixture.opened.toList())
        }
    }
}
