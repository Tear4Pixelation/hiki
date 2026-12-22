package io.hiki.core.properties

import io.hiki.core.model.DeviceId
import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.operations.ConflictAspect
import io.hiki.core.operations.OperationFixtures.Companion.uuid
import io.hiki.core.operations.UndoPlan
import io.hiki.core.operations.logicalState
import io.hiki.core.operations.planUndo
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The set-based schema changes and their undo/redo through bulk marks (docs/properties.md §2.3). */
class BulkChangesTest {
    private val otherDevice = DeviceId(uuid(0xD2))

    /** Three Book pages, one with `due` already set, and a Review instance embedding a Book inside a list. */
    private class Library(
        val world: PropertyWorld,
        val book: TypeId,
        val pages: List<PageId>,
        val reviewPage: PageId,
        val embeddedBook: ValuePath,
    )

    private suspend fun library(): Library {
        val world = PropertyWorld()
        val book = world.type("Book")
        val pages = List(3) { world.page("Book $it") }
        for (pageId in pages) world.apply(Change.PageAddType(pageId, book))
        val review = world.type("Review")
        val books = world.property(review, "books", ValueType.ListOf(ValueType.TypeRef(book)))
        val reviewPage = world.page("Review")
        world.apply(Change.PageAddType(reviewPage, review))
        world.set(reviewPage, byId(books), PropertyValue.ListValue)
        val embeddedBook = byId(books).element(world.elementId())
        world.set(reviewPage, embeddedBook, PropertyValue.Instance(book), world.position())
        return Library(world, book, pages, reviewPage, embeddedBook)
    }

    @Test
    fun fillMissingSetsOnlyMissingSlotsEverywhereAndUndoesAsOneStep() = runTest {
        val library = library()
        val world = library.world
        val due = world.property(library.book, "due", ValueType.Text)
        world.set(library.pages[0], byId(due), text("mine"))
        val before = world.state.snapshot()

        val filled = world.apply(Change.PropertyFillMissing(due, text("TBD")))
        assertEquals(text("mine"), world.value(library.pages[0], byId(due))!!.value, "existing values are kept")
        assertEquals(text("TBD"), world.value(library.pages[1], byId(due))!!.value)
        assertEquals(text("TBD"), world.value(library.reviewPage, library.embeddedBook.property(due))!!.value, "embedded instances too")
        assertEquals(1, filled.inverse.size, "one revert for the whole change")

        val undo = assertIs<UndoPlan.Ready>(planUndo(filled.inverse, world.state, force = false))
        val undone = world.apply(undo.changes)
        assertEquals(logicalState(before, before), logicalState(world.state.snapshot(), before))
        // Redo is the same swap again.
        assertIs<UndoPlan.Ready>(world.undo(undone))
        assertEquals(text("TBD"), world.value(library.pages[2], byId(due))!!.value)
    }

    @Test
    fun anEditAfterTheBulkChangeIsAConflictAndUndoAnywayKeepsIt() = runTest {
        val library = library()
        val world = library.world
        val due = world.property(library.book, "due", ValueType.Text)
        val filled = world.apply(Change.PropertyFillMissing(due, text("TBD")))
        world.applyConfirmed(9, otherDevice, Change.ValueSet(library.pages[1], byId(due), text("edited")))

        val conflict = assertIs<UndoPlan.Conflicted>(planUndo(filled.inverse, world.state, force = false))
        assertEquals(ConflictAspect.Value, conflict.conflicts.single().aspect)
        assertIs<UndoPlan.Ready>(world.undo(filled, force = true))
        assertEquals(text("edited"), world.value(library.pages[1], byId(due))!!.value, "the edited row is left alone")
        assertTrue(world.value(library.pages[2], byId(due))!!.deleted)
    }

    @Test
    fun fillWithAnInstanceAddsTheEmbeddedTypesDefaults() = runTest {
        val library = library()
        val world = library.world
        val deadline = world.type("Deadline")
        val owner = world.property(deadline, "owner", ValueType.Text, defaultValue = text("me"))
        val reviewDeadline = world.property(library.book, "review", ValueType.TypeRef(deadline))
        world.apply(Change.PropertyFillMissing(reviewDeadline, PropertyValue.Instance(deadline)))
        assertEquals(text("me"), world.value(library.pages[0], byId(reviewDeadline).property(owner))!!.value)
        assertTrue(world.pageProperties(library.pages[0]).isComplete)
    }

    @Test
    fun deleteValuesTombstonesSubtreesAndSparesSharedValuesOfOtherTypes() = runTest {
        val library = library()
        val world = library.world
        val note = world.property(library.book, "note", ValueType.Group)
        world.set(library.pages[0], byId(note), PropertyValue.Group)
        world.set(library.pages[0], byId(note).name("inner"), text("deep"))
        val shared = world.property(library.book, "due", ValueType.Text, shareable = true)
        val task = world.type("Task")
        world.property(task, "due", ValueType.Text, shareable = true)
        world.apply(Change.PageAddType(library.pages[1], task))
        val dueSlot = byShared("due", ValueType.Text)
        world.set(library.pages[1], dueSlot, text("shared"))
        world.set(library.pages[2], dueSlot, text("book only"))

        val deleted = world.apply(Change.PropertyDeleteValues(note), Change.PropertyDeleteValues(shared))
        assertTrue(world.value(library.pages[0], byId(note).name("inner"))!!.deleted)
        assertFalse(world.value(library.pages[1], dueSlot)!!.deleted, "Task still reads it")
        assertTrue(world.value(library.pages[2], dueSlot)!!.deleted)
        assertIs<UndoPlan.Ready>(world.undo(deleted))
        assertEquals(text("deep"), world.value(library.pages[0], byId(note).name("inner"))!!.value)
        assertFalse(world.value(library.pages[2], dueSlot)!!.deleted)
    }

    @Test
    fun relocateMovesToTheSharedSlotUnlessTakenAndCopiesBackOnlyWhereShared() = runTest {
        val library = library()
        val world = library.world
        val due = world.property(library.book, "due", ValueType.Text)
        val dueSlot = byShared("due", ValueType.Text)
        world.set(library.pages[0], byId(due), text("a"))
        world.set(library.pages[1], byId(due), text("b"))
        world.set(library.pages[1], dueSlot, text("already shared"))
        world.set(library.pages[2], byName("due"), text("own"))

        val flip = world.apply(planSetShareable(due, shareable = true))
        assertEquals(text("a"), world.value(library.pages[0], dueSlot)!!.value)
        assertTrue(world.value(library.pages[0], byId(due))!!.deleted)
        assertEquals(text("already shared"), world.value(library.pages[1], dueSlot)!!.value, "the taken slot wins")
        assertEquals(text("b"), world.value(library.pages[1], byId(due))!!.value, "the old value stays, detached")
        assertEquals(text("own"), world.value(library.pages[2], dueSlot)!!.value, "an own text value of that name is adopted")
        assertTrue(world.value(library.pages[2], byName("due"))!!.deleted)
        assertIs<UndoPlan.Ready>(world.undo(flip))
        assertEquals(text("a"), world.value(library.pages[0], byId(due))!!.value)
        assertTrue(world.value(library.pages[0], dueSlot)!!.deleted)
        assertEquals(text("own"), world.value(library.pages[2], byName("due"))!!.value)

        world.apply(planSetShareable(due, shareable = true))
        val task = world.type("Task")
        world.property(task, "due", ValueType.Text, shareable = true)
        world.apply(Change.PageAddType(library.pages[0], task))
        world.apply(planSetShareable(due, shareable = false))
        assertEquals(text("a"), world.value(library.pages[0], byId(due))!!.value, "copied back")
        assertEquals(text("a"), world.value(library.pages[0], dueSlot)!!.value, "and kept for Task, which still reads it")
        assertEquals(text("own"), world.value(library.pages[2], byId(due))!!.value, "moved back where nothing else reads it")
        assertTrue(world.value(library.pages[2], dueSlot)!!.deleted)
    }

    @Test
    fun aDeletedTypeClaimsNothing() = runTest {
        val library = library()
        val world = library.world
        val due = world.property(library.book, "due", ValueType.Text)
        world.apply(Change.TypeDelete(library.book))
        val filled = world.apply(Change.PropertyFillMissing(due, text("x")))
        assertTrue(filled.rowWrites.isEmpty())
        assertTrue(filled.inverse.isEmpty())
        assertNull(world.value(library.pages[0], byId(due)))
    }

    @Test
    fun valueWritesInTheSameOperationAsABulkChangeAreUndoneByItsRevert() = runTest {
        val library = library()
        val world = library.world
        val due = world.property(library.book, "due", ValueType.Text, mayBeEmpty = true)
        val before = world.state.snapshot()
        val applied = world.apply(
            Change.PropertyFillMissing(due, PropertyValue.Empty),
            Change.ValueSet(library.pages[0], byId(due), text("typed right away")),
            Change.PropertyConvertValues(due, ValueType.Text, ValueType.Number),
        )
        assertEquals(1, applied.inverse.size)
        assertIs<UndoPlan.Ready>(world.undo(applied))
        assertEquals(logicalState(before, before), logicalState(world.state.snapshot(), before))
    }
}
