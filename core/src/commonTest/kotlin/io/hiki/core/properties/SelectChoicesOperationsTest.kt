package io.hiki.core.properties

import io.hiki.core.model.ChoiceId
import io.hiki.core.model.PropertyId
import io.hiki.core.model.SelectChoice
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.operations.ChoiceAspect
import io.hiki.core.operations.HikiJson
import io.hiki.core.operations.RejectionReason
import io.hiki.core.operations.UndoPlan
import io.hiki.core.operations.UndoPrecondition
import io.hiki.core.operations.alreadyInPlaceMirror
import io.hiki.core.operations.logicalState
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Select choices: order, colour and icon (docs/properties.md §1.11, OPS_VERSION 17). */
class SelectChoicesOperationsTest {
    /** A world with a type whose `status` select has the choices Low, Mid, High. */
    private class SelectWorld(listOfSelect: Boolean = false) {
        val world = PropertyWorld()
        val low = world.choiceId()
        val mid = world.choiceId()
        val high = world.choiceId()
        val initial = ValueType.Select(listOf(SelectChoice(low, "Low"), SelectChoice(mid, "Mid"), SelectChoice(high, "High")))
        val declared: ValueType = if (listOfSelect) ValueType.ListOf(initial) else initial
        private var statusId: PropertyId? = null
        val status: PropertyId get() = statusId!!

        suspend fun setUp(): SelectWorld {
            statusId = world.property(world.type("Task"), "status", declared)
            return this
        }

        suspend fun choices(): List<SelectChoice> = world.state.property(status)!!.valueType.declaredSelect!!.choices
        suspend fun order(): List<ChoiceId> = choices().map { it.id }
        suspend fun choice(choiceId: ChoiceId): SelectChoice = choices().single { it.id == choiceId }
    }

    private suspend fun selectWorld(listOfSelect: Boolean = false) = SelectWorld(listOfSelect).setUp()

    private suspend fun SelectWorld.assertUndoRestores(vararg changes: Change) {
        val before = world.state.snapshot()
        val applied = world.apply(*changes)
        assertIs<UndoPlan.Ready>(world.undo(applied), "undo of ${changes.toList()}")
        assertEquals(logicalState(before, before), logicalState(world.state.snapshot(), before))
    }

    @Test
    fun aChoiceWithoutStyleKeepsItsOldWireFormAndAStyledOneRoundTrips() {
        val plain = SelectChoice(ChoiceId("00000000-0000-7000-8000-000000000001"), "Low")
        val plainJson = HikiJson.client.encodeToString(SelectChoice.serializer(), plain)
        assertEquals("""{"id":"00000000-0000-7000-8000-000000000001","label":"Low"}""", plainJson)
        // Stored rows written before OPS_VERSION 17 decode strictly on the server.
        assertEquals(plain, HikiJson.server.decodeFromString(SelectChoice.serializer(), plainJson))
        val styled = plain.copy(color = "#3a7bd5", icon = "🔥")
        val styledJson = HikiJson.server.encodeToString(SelectChoice.serializer(), styled)
        assertEquals("""{"id":"00000000-0000-7000-8000-000000000001","label":"Low","color":"#3a7bd5","icon":"🔥"}""", styledJson)
        assertEquals(styled, HikiJson.server.decodeFromString(SelectChoice.serializer(), styledJson))
        // An older client (lenient) reads a styled choice as a plain one.
        assertEquals("Low", HikiJson.client.decodeFromString(SelectChoice.serializer(), styledJson).label)
    }

    @Test
    fun coloursAndIconsAreValidated() {
        assertTrue(ChoiceColors.isValid("red"))
        assertTrue(ChoiceColors.isValid("#3a7bd5"))
        assertFalse(ChoiceColors.isValid("#3A7BD5"), "custom colours are lowercase")
        assertFalse(ChoiceColors.isValid("crimson"))
        assertFalse(ChoiceColors.isValid("#3a7bd"))
        for (icon in listOf("🔥", "👩🏽‍💻", "🇩🇪", "#️⃣", "flag", "task_alt")) assertTrue(isValidChoiceIcon(icon), icon)
        for (icon in listOf("", " ", "a b", "Flag", "🔥 ", "\u0000🔥", "🔥".repeat(17))) assertFalse(isValidChoiceIcon(icon), icon)
    }

    @Test
    fun movedChoicesAndTheDragAnchor() {
        val (a, b, c) = listOf("a", "b", "c").map { SelectChoice(ChoiceId(it), it) }
        val choices = listOf(a, b, c)
        assertEquals(listOf(c, a, b), movedChoices(choices, c.id, null))
        assertEquals(listOf(b, a, c), movedChoices(choices, a.id, b.id))
        assertNull(movedChoices(choices, a.id, null), "already first")
        assertNull(movedChoices(choices, b.id, a.id), "already there")
        assertNull(movedChoices(choices, a.id, ChoiceId("gone")), "the anchor is gone")
        assertNull(movedChoices(choices, ChoiceId("gone"), a.id), "the choice is gone")
        assertNull(movedChoices(choices, a.id, a.id))
        // Dragging a (index 0) to index 2 puts it after c; c (index 2) to index 0 puts it first.
        assertEquals(a.id to c.id, moveAnchor(choices, 0, 2))
        assertEquals(c.id to null, moveAnchor(choices, 2, 0))
        assertNull(moveAnchor(choices, 1, 1))
        // A new choice takes the first unused preset; once all are used they repeat.
        assertEquals("gray", nextChoiceColor(choices))
        assertEquals("brown", nextChoiceColor(listOf(a.copy(color = "gray"), b.copy(color = "#3a7bd5"))))
        assertEquals(ChoiceColors.PRESETS[0], nextChoiceColor(ChoiceColors.PRESETS.mapIndexed { index, color -> SelectChoice(ChoiceId("p$index"), "p", color) }))
    }

    @Test
    fun moveChoiceReordersAndUndoes() = runTest {
        val select = selectWorld()
        with(select) {
            assertUndoRestores(Change.PropertyMoveChoice(status, high, null))
            world.apply(Change.PropertyMoveChoice(status, high, null))
            assertEquals(listOf(high, low, mid), order())
            val applied = world.apply(Change.PropertyMoveChoice(status, low, mid))
            assertEquals(listOf(high, mid, low), order())
            val inverse = applied.inverse.single()
            assertEquals(Change.PropertyMoveChoice(status, low, high), inverse.change)
            assertEquals(UndoPrecondition.ChoiceIs(status, low, ChoiceAspect.Predecessor, mid.value), inverse.precondition)
            assertEquals(Change.PropertyMoveChoice(status, low, mid), alreadyInPlaceMirror(inverse)!!.change)
        }
    }

    @Test
    fun aMoveWhoseChoiceOrAnchorIsGoneHasNoEffect() = runTest {
        val select = selectWorld()
        with(select) {
            world.apply(Change.PropertySetValueType(status, ValueType.Select(choices().filter { it.id != mid })))
            assertTrue(world.apply(Change.PropertyMoveChoice(status, mid, null)).inverse.isEmpty())
            assertTrue(world.apply(Change.PropertyMoveChoice(status, low, mid)).inverse.isEmpty())
            assertEquals(listOf(low, high), order())
            // Not a select any more: still no effect, never a rejection.
            world.apply(Change.PropertySetValueType(status, ValueType.Text))
            assertTrue(world.apply(Change.PropertyMoveChoice(status, high, null), Change.PropertySetChoiceColor(status, high, "red")).inverse.isEmpty())
            // A missing property is rejected like every property change.
            assertEquals(RejectionReason.NotFound, world.rejection(Change.PropertySetChoiceColor(world.propertyId(), high, "red")).reason)
        }
    }

    @Test
    fun colourAndIconSetUndoAndMirror() = runTest {
        val select = selectWorld()
        with(select) {
            assertUndoRestores(Change.PropertySetChoiceColor(status, mid, "orange"), Change.PropertySetChoiceIcon(status, mid, "🔥"))
            val applied = world.apply(Change.PropertySetChoiceColor(status, mid, "#3a7bd5"), Change.PropertySetChoiceIcon(status, mid, "flag"))
            assertEquals(SelectChoice(mid, "Mid", "#3a7bd5", "flag"), choice(mid))
            val inverses = applied.inverse.map { it.change }.toSet()
            assertEquals(setOf<Change>(Change.PropertySetChoiceColor(status, mid, null), Change.PropertySetChoiceIcon(status, mid, null)), inverses)
            // Setting what is there is no change.
            assertTrue(world.apply(Change.PropertySetChoiceColor(status, mid, "#3a7bd5")).inverse.isEmpty())
            assertEquals(RejectionReason.Malformed, world.rejection(Change.PropertySetChoiceColor(status, mid, "crimson")).reason)
            assertEquals(RejectionReason.Malformed, world.rejection(Change.PropertySetChoiceIcon(status, mid, "two words")).reason)
            // A retype carrying a bad style is malformed too.
            val bad = ValueType.Select(listOf(SelectChoice(world.choiceId(), "New", color = "crimson")))
            assertEquals(RejectionReason.Malformed, world.rejection(Change.PropertySetValueType(status, bad)).reason)
        }
    }

    @Test
    fun renameChoiceRenamesOneChoiceUndoesAndConcurrentRenamesBothSurvive() = runTest {
        val select = selectWorld()
        with(select) {
            world.apply(Change.PropertySetChoiceColor(status, mid, "orange"))
            assertUndoRestores(Change.PropertyRenameChoice(status, mid, "Doing"))
            val applied = world.apply(Change.PropertyRenameChoice(status, mid, "Doing"))
            assertEquals(SelectChoice(mid, "Doing", "orange"), choice(mid))
            val inverse = applied.inverse.single()
            assertEquals(Change.PropertyRenameChoice(status, mid, "Mid"), inverse.change)
            assertEquals(UndoPrecondition.ChoiceIs(status, mid, ChoiceAspect.Label, "Doing"), inverse.precondition)
            assertEquals(Change.PropertyRenameChoice(status, mid, "Doing"), alreadyInPlaceMirror(inverse)!!.change)
            // Another device renames a different choice: both survive, in either order.
            world.apply(Change.PropertyRenameChoice(status, high, "Urgent"))
            assertEquals(listOf("Low", "Doing", "Urgent"), choices().map { it.label })
            assertEquals(RejectionReason.Malformed, world.rejection(Change.PropertyRenameChoice(status, low, " ")).reason)
            assertEquals(RejectionReason.Malformed, world.rejection(Change.PropertyRenameChoice(status, low, "x".repeat(201))).reason)
            assertTrue(world.apply(Change.PropertyRenameChoice(status, world.choiceId(), "Gone")).inverse.isEmpty())
        }
    }

    @Test
    fun aMultiSelectsChoicesAreStyledAndMovedToo() = runTest {
        val select = selectWorld(listOfSelect = true)
        with(select) {
            world.apply(Change.PropertySetChoiceColor(status, low, "green"), Change.PropertyMoveChoice(status, low, high))
            assertEquals(listOf(mid, high, low), order())
            assertEquals("green", choice(low).color)
            assertIs<ValueType.ListOf>(world.state.property(status)!!.valueType)
        }
    }

    @Test
    fun aRetypeFromAStaleListKeepsTheStylesOfChoicesThatStay() = runTest {
        val select = selectWorld()
        with(select) {
            val stale = choices()
            world.apply(Change.PropertySetChoiceColor(status, low, "red"), Change.PropertySetChoiceIcon(status, high, "🔥"))
            // Another device (or an older client) adds a choice to the list it had, and removes Mid.
            val added = SelectChoice(world.choiceId(), "Done", color = "green")
            val retype = Change.PropertySetValueType(status, ValueType.Select(stale.filter { it.id != mid } + added))
            val applied = world.apply(retype)
            assertEquals(listOf(SelectChoice(low, "Low", "red"), SelectChoice(high, "High", icon = "🔥"), added), choices())
            // Its undo is planned against what was stored, so it runs without a conflict and brings Mid back.
            assertIs<UndoPlan.Ready>(world.undo(applied))
        }
    }

    @Test
    fun aRetypeThatBringsAChoiceBackRestoresItsStyle() = runTest {
        val select = selectWorld()
        with(select) {
            world.apply(Change.PropertySetChoiceColor(status, mid, "blue"))
            assertUndoRestores(Change.PropertySetValueType(status, ValueType.Select(choices().filter { it.id != mid })))
            assertEquals("blue", choice(mid).color)
        }
    }

    @Test
    fun colourAndRetypeConvergeInEitherServerOrder() = runTest {
        suspend fun finalChoices(colourFirst: Boolean): List<SelectChoice> {
            val select = selectWorld()
            with(select) {
                val added = SelectChoice(ChoiceId("00000000-0000-7000-8000-00000000abcd"), "Done")
                val retype = Change.PropertySetValueType(status, ValueType.Select(choices() + added))
                val colour = Change.PropertySetChoiceColor(status, low, "red")
                val move = Change.PropertyMoveChoice(status, high, null)
                if (colourFirst) world.apply(colour, move) else world.apply(retype)
                if (colourFirst) world.apply(retype) else world.apply(colour, move)
                return choices()
            }
        }
        val colourFirst = finalChoices(colourFirst = true)
        val retypeFirst = finalChoices(colourFirst = false)
        // The colour survives both orders; the retype's order wins when it comes last (whole-list last writer wins).
        assertEquals(colourFirst.associate { it.id to it.color }, retypeFirst.associate { it.id to it.color })
        assertEquals("red", colourFirst.first { it.label == "Low" }.color)
        assertEquals(listOf("High", "Low", "Mid", "Done"), retypeFirst.map { it.label })
    }
}
