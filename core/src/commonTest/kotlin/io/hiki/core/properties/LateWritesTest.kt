package io.hiki.core.properties

import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.operations.RejectionReason
import io.hiki.core.operations.UndoPlan
import io.hiki.core.operations.logicalState
import io.hiki.core.operations.valueSetTarget
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Late writes after a conversion to Group (VISION.md §3 "Groups are containers", follow-ups 2026-11-15; docs/properties.md
 * §1.9): a value of the old kind written by a device that had not seen the conversion goes into the subproperty that
 * received the converted values (`property.setNestedInto`), like the values converted before it.
 */
class LateWritesTest {
    /** `ka: Text` converted to Group with "Move them into a subproperty" (`num`); a page with "A-1" and one without. */
    private class Converted(val typeId: TypeId, val ka: PropertyId, val num: PropertyId, val withText: PageId, val withNothing: PageId) {
        val kaPath: ValuePath get() = byId(ka)
        val numPath: ValuePath get() = byId(ka).property(num)
    }

    private suspend fun PropertyWorld.converted(toGroup: (PropertyId) -> ToGroupValues = { ToGroupValues.MoveIntoSubproperty(it, "num") }): Converted {
        val typeId = type("Book")
        val ka = property(typeId, "ka", ValueType.Text, mayBeEmpty = true)
        val withText = page("text")
        val withNothing = page("nothing")
        for (pageId in listOf(withText, withNothing)) apply(Change.PageAddType(pageId, typeId))
        set(withText, byId(ka), text("A-1"))
        val num = propertyId()
        apply(planRetype(state, ka, ValueType.Group, toGroup(num)).changes)
        return Converted(typeId, ka, num, withText, withNothing)
    }

    private fun PropertyWorld.issues(pageId: PageId, typeId: TypeId): List<CompletenessIssue> =
        pageProperties(pageId).completeness.getValue(typeId).issues

    /** Applies [changes], runs [checks], then undoes them and checks that everything is restored. */
    private suspend fun PropertyWorld.applyCheckingUndo(changes: List<Change>, checks: suspend () -> Unit) {
        val before = state.snapshot()
        val applied = apply(changes)
        checks()
        assertIs<UndoPlan.Ready>(undo(applied), "undo of $changes")
        assertEquals(logicalState(before, before), logicalState(state.snapshot(), before))
    }

    @Test
    fun theConversionRecordsTheSubpropertyAndOnlyMovingDoes() = runTest {
        val world = PropertyWorld()
        val moved = world.converted()
        assertEquals(moved.num, world.state.property(moved.ka)!!.nestedInto)

        // Back to Text, then to Group again deleting the values: the earlier record is forgotten (and undo brings it back).
        world.apply(Change.PropertySetValueType(moved.ka, ValueType.Text))
        val delete = planRetype(world.state, moved.ka, ValueType.Group, ToGroupValues.Delete)
        assertEquals(Change.PropertySetNestedInto(moved.ka, null), delete.changes.last())
        world.applyCheckingUndo(delete.changes) { assertNull(world.state.property(moved.ka)!!.nestedInto) }
        assertEquals(moved.num, world.state.property(moved.ka)!!.nestedInto)
        val keep = planRetype(world.state, moved.ka, ValueType.Group, ToGroupValues.KeepAside)
        assertEquals(Change.PropertySetNestedInto(moved.ka, null), keep.changes.last())

        val neverMoved = PropertyWorld()
        val kept = neverMoved.converted { ToGroupValues.KeepAside }
        assertNull(neverMoved.state.property(kept.ka)!!.nestedInto)
        assertTrue(planRetype(neverMoved.state, kept.ka, ValueType.Group, ToGroupValues.Delete).changes.none { it is Change.PropertySetNestedInto })
    }

    @Test
    fun setNestedIntoChecksTheSubproperty() = runTest {
        val world = PropertyWorld()
        val moved = world.converted()
        val other = world.type("Other")
        val stranger = world.child(world.property(other, "g", ValueType.Group), "s")
        assertEquals(RejectionReason.Malformed, world.rejection(Change.PropertySetNestedInto(moved.ka, stranger)).reason)
        assertEquals(RejectionReason.NotFound, world.rejection(Change.PropertySetNestedInto(moved.ka, world.propertyId())).reason)
    }

    @Test
    fun aLateWriteOfTheOldKindGoesIntoTheSubproperty() = runTest {
        val world = PropertyWorld()
        val moved = world.converted()
        world.applyCheckingUndo(listOf(Change.ValueSet(moved.withText, moved.kaPath, text("edited offline")))) {
            assertEquals(PropertyValue.Group, world.value(moved.withText, moved.kaPath)!!.value, "the header stays")
            assertEquals(text("edited offline"), world.value(moved.withText, moved.numPath)!!.value)
            assertTrue(world.issues(moved.withText, moved.typeId).isEmpty())
        }
        assertEquals(text("A-1"), world.value(moved.withText, moved.numPath)!!.value, "undone")
    }

    @Test
    fun aLateWriteOnAPageWithoutTheGroupRowWritesTheHeaderToo() = runTest {
        val world = PropertyWorld()
        val moved = world.converted()
        assertNull(world.value(moved.withNothing, moved.kaPath))
        world.applyCheckingUndo(listOf(Change.ValueSet(moved.withNothing, moved.kaPath, text("new")))) {
            assertEquals(PropertyValue.Group, world.value(moved.withNothing, moved.kaPath)!!.value)
            assertEquals(text("new"), world.value(moved.withNothing, moved.numPath)!!.value)
        }
        assertTrue(world.value(moved.withNothing, moved.kaPath)?.deleted != false, "undone: no live header")
        assertTrue(world.value(moved.withNothing, moved.numPath)?.deleted != false)
    }

    @Test
    fun aLateExplicitEmptyGoesIntoTheSubproperty() = runTest {
        val world = PropertyWorld()
        val moved = world.converted()
        world.set(moved.withText, moved.kaPath, PropertyValue.Empty)
        assertEquals(PropertyValue.Group, world.value(moved.withText, moved.kaPath)!!.value)
        assertEquals(PropertyValue.Empty, world.value(moved.withText, moved.numPath)!!.value)
    }

    @Test
    fun lateListElementsGoIntoTheSubpropertysList() = runTest {
        val world = PropertyWorld()
        val typeId = world.type("Book")
        val tags = world.property(typeId, "tagsList", ValueType.ListOf(ValueType.Text))
        val pageId = world.page()
        world.apply(Change.PageAddType(pageId, typeId))
        val first = world.elementId()
        world.set(pageId, byId(tags), PropertyValue.ListValue)
        world.set(pageId, byId(tags).element(first), text("a"), world.position())
        val items = world.propertyId()
        world.apply(planRetype(world.state, tags, ValueType.Group, ToGroupValues.MoveIntoSubproperty(items, "items")).changes)
        val listPath = byId(tags).property(items)

        val second = world.elementId()
        val late = listOf(
            Change.ValueSet(pageId, byId(tags).element(second), text("b"), world.position()),
            Change.ValueSet(pageId, byId(tags).element(first), text("a2")),
        )
        world.applyCheckingUndo(late) {
            assertEquals(text("b"), world.value(pageId, listPath.element(second))!!.value)
            assertEquals(text("a2"), world.value(pageId, listPath.element(first))!!.value)
            assertTrue(world.value(pageId, byId(tags).element(second)) == null, "nothing stray below the group")
        }
    }

    @Test
    fun otherwiseALateWriteLandsWhereItSays() = runTest {
        // Kept aside or deleted: no subproperty received the values.
        for (choice in listOf<(PropertyId) -> ToGroupValues>({ ToGroupValues.KeepAside }, { ToGroupValues.Delete })) {
            val world = PropertyWorld()
            val converted = world.converted(choice)
            world.set(converted.withNothing, converted.kaPath, text("late"))
            assertEquals(text("late"), world.value(converted.withNothing, converted.kaPath)!!.value)
        }

        // A value of another kind than the subproperty's.
        val world = PropertyWorld()
        val moved = world.converted()
        val number = Change.ValueSet(moved.withText, moved.kaPath, PropertyValue.Number("3"))
        assertEquals(moved.kaPath, valueSetTarget(world.state, number))

        // The subproperty retyped, or deleted.
        world.apply(Change.PropertySetValueType(moved.num, ValueType.Number))
        assertEquals(moved.kaPath, valueSetTarget(world.state, Change.ValueSet(moved.withText, moved.kaPath, text("x"))))
        assertEquals(moved.numPath, valueSetTarget(world.state, number))
        world.apply(Change.PropertyDelete(moved.num))
        assertEquals(moved.kaPath, valueSetTarget(world.state, number))
        world.apply(Change.PropertyRestore(moved.num), Change.PropertySetValueType(moved.num, ValueType.Text))

        // The group itself is no longer a group, or is shareable.
        world.apply(Change.PropertySetValueType(moved.ka, ValueType.Text))
        assertEquals(moved.kaPath, valueSetTarget(world.state, Change.ValueSet(moved.withText, moved.kaPath, text("x"))))
        world.apply(Change.PropertySetValueType(moved.ka, ValueType.Group))

        // The slot holds a value kept aside: last writer wins there, as before.
        val keptAside = world.page("kept")
        world.apply(Change.PageAddType(keptAside, moved.typeId), Change.ValueSet(keptAside, moved.kaPath, PropertyValue.Number("1")))
        assertEquals(PropertyValue.Number("1"), world.value(keptAside, moved.kaPath)!!.value)
        world.set(keptAside, moved.kaPath, text("late"))
        assertEquals(text("late"), world.value(keptAside, moved.kaPath)!!.value)

        // Writes inside the group's subproperties are never redirected.
        assertEquals(moved.numPath, valueSetTarget(world.state, Change.ValueSet(moved.withText, moved.numPath, text("x"))))
    }
}
