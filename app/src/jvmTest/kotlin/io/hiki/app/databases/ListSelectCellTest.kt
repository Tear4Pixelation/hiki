package io.hiki.app.databases

import io.hiki.core.lang.LangValue
import io.hiki.core.model.ChoiceId
import io.hiki.core.model.SelectChoice
import io.hiki.core.model.ValueType
import io.hiki.core.query.CellState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A table cell holding a List of Select shows the choices as tonal chips (ui-select.md "Values"). */
class ListSelectCellTest {
    private val red = SelectChoice(ChoiceId("00000000-0000-7000-8000-000000000001"), "Red", color = "red", icon = "🔥")
    private val blue = SelectChoice(ChoiceId("00000000-0000-7000-8000-000000000002"), "Blue", color = "blue")
    private val valueType = ValueType.ListOf(ValueType.Select(listOf(red, blue)))

    private fun present(vararg choices: SelectChoice) =
        CellState.Present(LangValue.ListValue(choices.map { LangValue.Choice(it.id, it.label) }))

    @Test
    fun theChoicesComeBackInListOrderWithTheirStyle() {
        assertEquals(listOf(blue, red), listSelectChoices(valueType, present(blue, red)))
    }

    @Test
    fun otherListsAndUnknownChoicesStayPlainText() {
        assertTrue(listSelectChoices(ValueType.ListOf(ValueType.Text), present(red)).isEmpty())
        assertTrue(listSelectChoices(null, present(red)).isEmpty())
        val unknown = CellState.Present(LangValue.ListValue(listOf(LangValue.Choice(ChoiceId("00000000-0000-7000-8000-0000000000ff"), "Gone"))))
        assertTrue(listSelectChoices(valueType, unknown).isEmpty())
        assertTrue(listSelectChoices(valueType, CellState.Empty).isEmpty())
    }
}
