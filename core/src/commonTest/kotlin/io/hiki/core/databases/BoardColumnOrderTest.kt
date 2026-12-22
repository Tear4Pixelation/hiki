package io.hiki.core.databases

import io.hiki.core.model.ChoiceId
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A board's own column order (ui-select.md "Board", OPS_VERSION 17). */
class BoardColumnOrderTest {
    private val low = ChoiceId("00000000-0000-7000-8000-000000000001")
    private val mid = ChoiceId("00000000-0000-7000-8000-000000000002")
    private val high = ChoiceId("00000000-0000-7000-8000-000000000003")
    private val board = ViewConfig(name = "Board", kind = ViewKind.Board)

    @Test
    fun anInSyncBoardKeepsItsOldJson() {
        assertFalse("boardColumnOrder" in canonicalElement(ViewConfig.serializer(), board).toString())
        val own = board.copy(boardColumnOrder = listOf(high, low))
        val json = canonicalElement(ViewConfig.serializer(), own)
        assertTrue("\"boardColumnOrder\":[\"${high.value}\",\"${low.value}\"]" in json.toString())
        assertEquals(own, DatabaseJson.decodeFromJsonElement(ViewConfig.serializer(), json))
    }

    @Test
    fun theFieldSetsClearsAndValidates() {
        val value = fieldValue(boardColumnOrderSerializer, listOf(high, low))
        validateViewFieldValue(ViewField.BoardColumnOrder, value)
        val own = viewWithField(board, ViewField.BoardColumnOrder, value)
        assertEquals(listOf(high, low), own.boardColumnOrder)
        assertEquals(value, viewFieldValue(own, ViewField.BoardColumnOrder))
        // [] is "in sync": stored as null, read back as [].
        val synced = viewWithField(own, ViewField.BoardColumnOrder, JsonArray(emptyList()))
        assertNull(synced.boardColumnOrder)
        assertEquals(JsonArray(emptyList()), viewFieldValue(synced, ViewField.BoardColumnOrder))
        assertFailsWith<InvalidDatabaseValue> { validateViewFieldValue(ViewField.BoardColumnOrder, null) }
        assertFailsWith<InvalidDatabaseValue> { validateViewFieldValue(ViewField.BoardColumnOrder, JsonArray(listOf(JsonPrimitive(low.value), JsonPrimitive(low.value)))) }
        assertFailsWith<InvalidDatabaseValue> { validateViewFieldValue(ViewField.BoardColumnOrder, JsonArray(listOf(JsonPrimitive("not-an-id")))) }
    }

    @Test
    fun theSettingsDiffWritesTheOrder() {
        val blockId = io.hiki.core.model.BlockId("00000000-0000-7000-8000-0000000000b1")
        val slotId = ViewSlotId("00000000-0000-7000-8000-0000000000c1")
        val changes = diffViewConfig(blockId, slotId, board, board.copy(boardColumnOrder = listOf(mid)))
        assertEquals(listOf<DatabaseField>(DatabaseField.View(slotId, ViewField.BoardColumnOrder)), changes.map { it.field })
        assertEquals(fieldValue(boardColumnOrderSerializer, listOf(mid)), changes.single().value)
    }

    @Test
    fun orderedByBoardPutsListedChoicesFirstAndKeepsTheRestInChoiceOrder() {
        val choices = listOf(low, mid, high)
        assertEquals(choices, orderedByBoard(choices, { it }, null))
        assertEquals(listOf(high, low, mid), orderedByBoard(choices, { it }, listOf(high, low)))
        // An unknown (removed) id is ignored.
        assertEquals(listOf(mid, low, high), orderedByBoard(choices, { it }, listOf(ChoiceId("00000000-0000-7000-8000-0000000000ff"), mid)))
    }
}
