package io.hiki.core.properties

import io.hiki.core.model.DeviceId
import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.operations.ConflictAspect
import io.hiki.core.operations.OperationFixtures.Companion.uuid
import io.hiki.core.operations.RejectionReason
import io.hiki.core.operations.UndoPlan
import io.hiki.core.operations.logicalState
import io.hiki.core.operations.planUndo
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PropertyApplyTest {
    private val otherDevice = DeviceId(uuid(0xD2))

    /** Applies [changes], undoes them, and checks the visible state is back. */
    private suspend fun PropertyWorld.assertUndoRestores(vararg changes: Change) {
        val before = state.snapshot()
        val applied = apply(*changes)
        assertIs<UndoPlan.Ready>(undo(applied), "undo of ${changes.toList()}")
        assertEquals(logicalState(before, before), logicalState(state.snapshot(), before))
    }

    @Test
    fun typesAreCreatedRenamedDeletedAndRestoredWithUndo() = runTest {
        val world = PropertyWorld()
        val typeId = world.typeId()
        world.assertUndoRestores(Change.TypeCreate(typeId, "Book"))
        world.apply(Change.TypeRestore(typeId)) // undoing the creation left a tombstone
        world.assertUndoRestores(Change.TypeRename(typeId, "Novel"))
        world.assertUndoRestores(Change.TypeDelete(typeId))
        world.apply(Change.TypeDelete(typeId))
        world.assertUndoRestores(Change.TypeRestore(typeId))
        assertEquals(RejectionReason.AlreadyExists, world.rejection(Change.TypeCreate(typeId, "Again")).reason)
        assertEquals(RejectionReason.NotFound, world.rejection(Change.TypeRename(world.typeId(), "X")).reason)
    }

    @Test
    fun namesAreValidatedButDuplicatesAreAllowed() = runTest {
        val world = PropertyWorld()
        world.type("Book")
        world.type("Book") // reported by nameClashes, never rejected (properties.md §3)
        assertEquals(1, world.registry().nameClashes().typesByName.size)
        for (badName in listOf("", "   ", "a\u0001b", "x".repeat(PropertyLimits.MAX_NAME_LENGTH + 1))) {
            assertEquals(RejectionReason.Malformed, world.rejection(Change.TypeCreate(world.typeId(), badName)).reason, badName)
        }
        assertEquals(RejectionReason.Malformed, world.rejection(Change.TypeCreate(TypeId("not-a-uuid"), "T")).reason)
    }

    @Test
    fun propertyFieldsUndoAndCheckTheirPreconditions() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        val due = world.property(book, "due", ValueType.Date)
        world.assertUndoRestores(Change.PropertyRename(due, "deadline"))
        world.assertUndoRestores(Change.PropertySetValueType(due, ValueType.DateTime))
        world.assertUndoRestores(Change.PropertySetMayBeEmpty(due, true))
        world.assertUndoRestores(Change.PropertySetShareable(due, true))
        world.assertUndoRestores(Change.PropertySetDefault(due, PropertyValue.Date("2026-01-01")))
        world.assertUndoRestores(Change.PropertyMove(due, world.position()))
        world.assertUndoRestores(Change.PropertyDelete(due))

        // Another device renames after us: undo reports a definition conflict and changes nothing.
        val renamed = world.apply(Change.PropertyRename(due, "deadline"))
        world.applyConfirmed(1, otherDevice, Change.PropertyRename(due, "target"))
        val plan = assertIs<UndoPlan.Conflicted>(planUndo(renamed.inverse, world.state, force = false))
        assertEquals(ConflictAspect.Definition, plan.conflicts.single().aspect)
        assertIs<UndoPlan.Ready>(world.undo(renamed, force = true))
        assertEquals("due", world.state.property(due)!!.name)
    }

    @Test
    fun embeddingCyclesAreRejected() = runTest {
        val world = PropertyWorld()
        val task = world.type("Task")
        val deadline = world.type("Deadline")
        val owner = world.type("Owner")
        world.property(task, "deadline", ValueType.TypeRef(deadline))
        world.property(deadline, "owner", ValueType.ListOf(ValueType.TypeRef(owner)))
        val selfEmbedding = Change.PropertyCreate(world.propertyId(), task, "parent", ValueType.TypeRef(task), position = world.position())
        assertEquals(RejectionReason.Cycle, world.rejection(selfEmbedding).reason)
        val backEdge = Change.PropertyCreate(world.propertyId(), owner, "task", ValueType.ListOf(ValueType.TypeRef(task)), position = world.position())
        assertEquals(RejectionReason.Cycle, world.rejection(backEdge).reason)

        // A deleted property doesn't count, but restoring it would close the cycle again.
        val link = world.property(owner, "note", ValueType.Text)
        world.apply(Change.PropertySetValueType(link, ValueType.Text))
        val back = world.property(owner, "back", ValueType.Text)
        world.apply(Change.PropertyDelete(back))
        world.apply(Change.PropertySetValueType(back, ValueType.TypeRef(task))) // deleted: no edge, accepted
        assertEquals(RejectionReason.Cycle, world.rejection(Change.PropertyRestore(back)).reason)
        assertEquals(RejectionReason.NotFound, world.rejection(Change.PropertySetValueType(link, ValueType.TypeRef(world.typeId()))).reason)
    }

    @Test
    fun membershipsAddRemoveAndUndo() = runTest {
        val world = PropertyWorld()
        val pageId = world.page()
        val book = world.type("Book")
        world.assertUndoRestores(Change.PageAddType(pageId, book))
        world.apply(Change.PageAddType(pageId, book))
        world.assertUndoRestores(Change.PageRemoveType(pageId, book))
        assertEquals(RejectionReason.NotFound, world.rejection(Change.PageAddType(pageId, world.typeId())).reason)
        assertEquals(RejectionReason.NotFound, world.rejection(Change.PageAddType(PageId(uuid(0xFFF)), book)).reason)
        assertEquals(RejectionReason.NotFound, world.rejection(Change.PageRemoveType(pageId, world.typeId())).reason)
    }

    @Test
    fun valuesSetMoveDeleteRestoreAndRekeyWithUndo() = runTest {
        val world = PropertyWorld()
        val pageId = world.page()
        world.assertUndoRestores(Change.ValueSet(pageId, byName("city"), text("Berlin")))
        world.set(pageId, byName("address"), PropertyValue.Group)
        world.set(pageId, byName("address").name("city"), text("Berlin"))
        world.assertUndoRestores(Change.ValueSet(pageId, byName("address").name("city"), text("Paris")))
        world.assertUndoRestores(Change.ValueDelete(pageId, byName("address").name("city")))
        world.assertUndoRestores(Change.ValueRekey(pageId, byName("address"), byName("home")))

        val rekeyed = world.apply(Change.ValueRekey(pageId, byName("address"), byName("home")))
        assertEquals(text("Berlin"), world.value(pageId, byName("home").name("city"))!!.value)
        assertTrue(world.value(pageId, byName("address").name("city"))!!.deleted)
        assertIs<UndoPlan.Ready>(world.undo(rekeyed))
        assertEquals(text("Berlin"), world.value(pageId, byName("address").name("city"))!!.value)

        val tags = byName("tags")
        world.set(pageId, tags, PropertyValue.ListValue)
        val first = world.elementId()
        world.set(pageId, tags.element(first), text("a"), world.position())
        world.assertUndoRestores(Change.ValueMove(pageId, tags.element(first), world.position()))
    }

    @Test
    fun valueValidation() = runTest {
        val world = PropertyWorld()
        val pageId = world.page()
        world.set(pageId, byName("tags"), PropertyValue.ListValue)
        val element = byName("tags").element(world.elementId())
        val malformed = listOf(
            Change.ValueSet(pageId, ValuePath.ROOT, text("x")),
            Change.ValueSet(pageId, byName("n"), PropertyValue.Number("1.")),
            Change.ValueSet(pageId, byName("n"), PropertyValue.Number("01")),
            Change.ValueSet(pageId, byName("d"), PropertyValue.Date("2026-02-30")),
            Change.ValueSet(pageId, byName("d"), PropertyValue.DateTime("2026-11-14T10:00:00+01:00")),
            Change.ValueSet(pageId, byName("t"), text("x".repeat(100_001))),
            Change.ValueSet(pageId, byName("t"), text("bell\u0007")),
            Change.ValueSet(pageId, byName("t"), text("x"), position = world.position()),
            Change.ValueSet(pageId, element, text("needs a position")),
            Change.ValueSet(pageId, ValuePath(List(PropertyLimits.MAX_PATH_DEPTH + 1) { PathSegment.Name("deep") }), text("x")),
            Change.ValueSet(pageId, byName("t"), text("x"), baseVersion = -1),
            Change.ValueMove(pageId, byName("tags"), world.position()),
            Change.ValueRekey(pageId, byName("tags"), byName("tags").name("inside")),
        )
        for (change in malformed) assertEquals(RejectionReason.Malformed, world.rejection(change).reason, "$change")
        val notFound = listOf(
            Change.ValueSet(pageId, byName("missing").name("child"), text("x")),
            Change.ValueSet(pageId, byId(PropertyId(uuid(0xABC))), text("x")),
            Change.ValueSet(pageId, byName("i"), PropertyValue.Instance(TypeId(uuid(0xABD)))),
            Change.ValueDelete(pageId, byName("missing")),
            Change.ValueRekey(pageId, byName("missing"), byName("other")),
        )
        for (change in notFound) assertEquals(RejectionReason.NotFound, world.rejection(change).reason, "$change")
        world.set(pageId, byName("a"), text("1"))
        world.set(pageId, byName("b"), text("2"))
        assertEquals(RejectionReason.AlreadyExists, world.rejection(Change.ValueRekey(pageId, byName("a"), byName("b"))).reason)
    }

    @Test
    fun aConfirmedValueWriteRecordsItsVersionAndClearsBulkMarks() = runTest {
        val world = PropertyWorld()
        val pageId = world.page()
        world.applyConfirmed(7, otherDevice, Change.ValueSet(pageId, byName("x"), text("a")))
        val row = world.value(pageId, byName("x"))!!
        assertEquals(1, row.version, "row-local (A18): the row's first confirmed write, not the sequence 7")
        assertEquals(otherDevice, row.deviceId)
        world.set(pageId, byName("x"), text("b"))
        assertEquals(1, world.value(pageId, byName("x"))!!.version, "a local write leaves the version")
        assertNull(world.value(pageId, byName("x"))!!.bulkMark)
    }

    @Test
    fun valueUndoChecksThatTheValueIsStillOurs() = runTest {
        val world = PropertyWorld()
        val pageId = world.page()
        world.set(pageId, byName("x"), text("old"))
        val ours = world.set(pageId, byName("x"), text("ours"))
        world.applyConfirmed(3, otherDevice, Change.ValueSet(pageId, byName("x"), text("theirs")))
        val conflicted = assertIs<UndoPlan.Conflicted>(planUndo(ours.inverse, world.state, force = false))
        assertEquals(ConflictAspect.Value, conflicted.conflicts.single().aspect)
        val forced = assertIs<UndoPlan.Ready>(world.undo(ours, force = true))
        assertEquals(1, (forced.changes.single() as Change.ValueSet).baseVersion, "undo writes on top of the current (row-local) version")
        assertEquals(text("old"), world.value(pageId, byName("x"))!!.value)
    }
}
