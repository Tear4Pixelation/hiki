package io.hiki.core.properties

import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.operations.PropertyField
import io.hiki.core.operations.UndoChange
import io.hiki.core.operations.UndoPlan
import io.hiki.core.operations.UndoPrecondition
import io.hiki.core.operations.logicalState
import io.hiki.core.operations.planUndo
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Renaming a type's property (docs/properties.md §2.3, proposal 30): a shareable property's values are keyed by its
 * name, so `property.renameWithValues` moves them to the new key, copying where another property still reads the
 * old one and leaving a container alone where the new key is taken; preview overrides follow; undo is exact.
 */
class RenamePropertyTest {
    private val oldSlot = byShared("due", ValueType.Text)
    private val newSlot = byShared("deadline", ValueType.Text)

    private suspend fun PropertyWorld.show(pageId: PageId, path: ValuePath): Boolean? = state.previewOverride(pageId, path)?.show

    @Test
    fun theOperationIsOneChangeWhateverTheNumberOfPages() {
        val world = PropertyWorld()
        val propertyId = world.propertyId()
        assertEquals(listOf<Change>(Change.PropertyRenameWithValues(propertyId, "deadline")), planRenameProperty(propertyId, "deadline"))
    }

    @Test
    fun aShareablePropertysValuesAndOverridesMoveToTheNewNameAndUndoRestoresThemExactly() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        val due = world.property(book, "due", ValueType.Text, shareable = true)
        val review = world.type("Review")
        val about = world.property(review, "about", ValueType.TypeRef(book))
        val pages = List(3) { world.page("Book $it") }
        for (pageId in pages) world.apply(Change.PageAddType(pageId, book))
        world.set(pages[0], oldSlot, text("Friday"))
        world.set(pages[1], oldSlot, text("Monday"))
        world.apply(Change.PageSetPreview(pages[1], oldSlot, show = true), Change.PageSetPreview(pages[2], oldSlot, show = false))
        val reviewPage = world.page("Review")
        world.apply(Change.PageAddType(reviewPage, review))
        world.set(reviewPage, byId(about), PropertyValue.Instance(book))
        world.set(reviewPage, byId(about).child(oldSlot.last!!), text("embedded"))
        val before = world.state.snapshot()

        val renamed = world.apply(planRenameProperty(due, "deadline"))

        assertEquals("deadline", world.state.property(due)!!.name)
        assertEquals(text("Friday"), world.value(pages[0], newSlot)!!.value)
        assertEquals(text("Monday"), world.value(pages[1], newSlot)!!.value)
        assertTrue(world.value(pages[0], oldSlot)!!.deleted, "nothing else reads the old key: moved")
        assertEquals(text("embedded"), world.value(reviewPage, byId(about).child(newSlot.last!!))!!.value, "embedded instances too")
        assertEquals(true, world.show(pages[1], newSlot), "the page's preview choice follows the value")
        assertNull(world.show(pages[1], oldSlot))
        assertEquals(false, world.show(pages[2], newSlot), "an override follows even where the value is missing")
        val entry = world.pageProperties(pages[0]).entries.single()
        assertEquals("deadline", entry.name)
        assertEquals(listOf(due), entry.declaredBy.map { it.id }, "attached, not detached")

        // Undo: the old name and the old placement, overrides included.
        val undoPlan = assertIs<UndoPlan.Ready>(planUndo(renamed.inverse, world.state, force = false))
        val undone = world.apply(undoPlan.changes)
        assertEquals(logicalState(before, before), logicalState(world.state.snapshot(), before))
        assertEquals(true, world.show(pages[1], oldSlot))
        assertEquals(false, world.show(pages[2], oldSlot))
        assertNull(world.show(pages[1], newSlot))

        // Redo puts everything back where the rename had put it.
        val redoPlan = assertIs<UndoPlan.Ready>(planUndo(undone.inverse, world.state, force = false))
        world.apply(redoPlan.changes)
        assertEquals("deadline", world.state.property(due)!!.name)
        assertEquals(text("Monday"), world.value(pages[1], newSlot)!!.value)
        assertTrue(world.value(pages[1], oldSlot)!!.deleted)
        assertEquals(true, world.show(pages[1], newSlot))
    }

    @Test
    fun aListValueMovesWithItsElements() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        val authors = world.property(book, "authors", ValueType.ListOf(ValueType.Text), shareable = true)
        val pageId = world.page()
        world.apply(Change.PageAddType(pageId, book))
        val oldList = byShared("authors", ValueType.ListOf(ValueType.Text))
        val element = world.elementId()
        world.set(pageId, oldList, PropertyValue.ListValue)
        world.set(pageId, oldList.element(element), text("Le Guin"), world.position())

        world.apply(planRenameProperty(authors, "writers"))
        val newList = byShared("writers", ValueType.ListOf(ValueType.Text))
        assertEquals(PropertyValue.ListValue, world.value(pageId, newList)!!.value)
        assertEquals(text("Le Guin"), world.value(pageId, newList.element(element))!!.value)
        assertTrue(world.pageProperties(pageId).isComplete)
    }

    @Test
    fun whereAnotherTypeStillReadsTheOldNameTheValueIsCopied() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        val task = world.type("Task")
        val bookDue = world.property(book, "due", ValueType.Text, shareable = true)
        val taskDue = world.property(task, "due", ValueType.Text, shareable = true)
        val both = world.page("Both")
        val bookOnly = world.page("Book only")
        world.apply(Change.PageAddType(both, book), Change.PageAddType(both, task), Change.PageAddType(bookOnly, book))
        world.set(both, oldSlot, text("shared"))
        world.set(bookOnly, oldSlot, text("mine"))
        world.apply(Change.PageSetPreview(both, oldSlot, show = true))
        val before = world.state.snapshot()

        val renamed = world.apply(planRenameProperty(bookDue, "deadline"))

        assertEquals(text("shared"), world.value(both, oldSlot)!!.value, "Task keeps its value")
        assertEquals(text("shared"), world.value(both, newSlot)!!.value, "Book gets a copy")
        assertTrue(world.value(bookOnly, oldSlot)!!.deleted, "moved where nothing else reads it")
        assertEquals(true, world.show(both, oldSlot), "Task's preview choice stays")
        assertEquals(true, world.show(both, newSlot), "and Book's is copied")
        val entries = world.pageProperties(both).entries
        assertEquals(mapOf("due" to listOf(taskDue), "deadline" to listOf(bookDue)), entries.associate { entry -> entry.name to entry.declaredBy.map { it.id } })
        assertTrue(entries.none { it.isAdHoc }, "no detached value")

        assertIs<UndoPlan.Ready>(world.undo(renamed))
        assertEquals(logicalState(before, before), logicalState(world.state.snapshot(), before))
        assertNull(world.show(both, newSlot))
    }

    @Test
    fun whereTheNewKeyIsTakenNothingMovesAndBothValuesStay() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        val task = world.type("Task")
        val bookDue = world.property(book, "due", ValueType.Text, shareable = true)
        world.property(task, "deadline", ValueType.Text, shareable = true)
        val both = world.page("Both")
        val bookOnly = world.page("Book only")
        world.apply(Change.PageAddType(both, book), Change.PageAddType(both, task), Change.PageAddType(bookOnly, book))
        world.set(both, oldSlot, text("Book's"))
        world.set(both, newSlot, text("Task's"))
        world.set(bookOnly, oldSlot, text("moves"))
        // An own value of the new name and the same kind is not the key: the value moves beside it (no adoption).
        world.set(bookOnly, byName("deadline"), text("own"))
        world.apply(Change.PageSetPreview(both, oldSlot, show = false), Change.PageSetPreview(both, newSlot, show = true))

        val renamed = world.apply(planRenameProperty(bookDue, "deadline"))

        assertEquals(text("Book's"), world.value(both, oldSlot)!!.value, "kept where it was, not attached to the wrong property")
        assertEquals(text("Task's"), world.value(both, newSlot)!!.value, "never overwritten")
        assertEquals(false, world.show(both, oldSlot))
        assertEquals(true, world.show(both, newSlot))
        val detached = world.pageProperties(both).entries.single { it.isAdHoc }
        assertEquals(text("Book's"), detached.row!!.value, "the old value is the page's own")
        assertEquals(2, world.pageProperties(both).entries.single { !it.isAdHoc }.declaredBy.size, "Book and Task now share")
        assertEquals(text("moves"), world.value(bookOnly, newSlot)!!.value, "a free page still moves")
        assertEquals(text("own"), world.value(bookOnly, byName("deadline"))!!.value, "a rename never adopts an own value")
        assertEquals(1, renamed.inverse.count { it.change is Change.ValueRevertBulk })
    }

    @Test
    fun aNonShareablePropertyIsAPlainRename() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        val due = world.property(book, "due", ValueType.Text)
        val pageId = world.page()
        world.apply(Change.PageAddType(pageId, book))
        world.set(pageId, byId(due), text("Friday"))
        world.apply(Change.PageSetPreview(pageId, byId(due), show = true))
        val property = world.state.property(due)!!

        val renamed = world.apply(planRenameProperty(due, "deadline"))

        assertEquals(listOf(due.value), renamed.rowWrites.map { it.entityId }, "only the property row")
        assertEquals(
            listOf(UndoChange(Change.PropertyRename(due, "due"), UndoPrecondition.PropertyFieldIs(property.copy(name = "deadline"), PropertyField.Name))),
            renamed.inverse,
        )
        assertEquals(text("Friday"), world.value(pageId, byId(due))!!.value)
        assertEquals(true, world.show(pageId, byId(due)))
        world.undo(renamed)
        assertEquals("due", world.state.property(due)!!.name)
    }

    @Test
    fun twoRenamesInServerOrderEndWithTheValuesUnderTheLastName() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        val due = world.property(book, "due", ValueType.Text, shareable = true)
        val pageId = world.page()
        world.apply(Change.PageAddType(pageId, book))
        world.set(pageId, oldSlot, text("Friday"))

        // Both devices planned from "due"; the second applies to "deadline", the name it finds.
        world.apply(planRenameProperty(due, "deadline"))
        world.apply(planRenameProperty(due, "end"))
        assertEquals(text("Friday"), world.value(pageId, byShared("end", ValueType.Text))!!.value)
        assertTrue(world.value(pageId, newSlot)!!.deleted)
        assertTrue(world.pageProperties(pageId).entries.none { it.isAdHoc })
    }

    @Test
    fun aValueWrittenBeforeTheRenameInServerOrderMovesAndOneWrittenAfterStaysApart() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        val due = world.property(book, "due", ValueType.Text, shareable = true)
        val pageId = world.page()
        world.apply(Change.PageAddType(pageId, book))

        world.set(pageId, oldSlot, text("before"))
        world.apply(planRenameProperty(due, "deadline"))
        assertEquals(text("before"), world.value(pageId, newSlot)!!.value)
        world.set(pageId, oldSlot, text("after"))
        assertEquals(text("before"), world.value(pageId, newSlot)!!.value)
        assertEquals(text("after"), world.pageProperties(pageId).entries.single { it.isAdHoc }.row!!.value, "detached, not lost")
    }

    @Test
    fun renamingWhileShareableIsFlippedConcurrentlyKeepsTheValuesAttached() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        val due = world.property(book, "due", ValueType.Text)
        val pageId = world.page()
        world.apply(Change.PageAddType(pageId, book))
        world.set(pageId, byId(due), text("Friday"))

        // The flip is ordered first; the rename was planned while the property was not shareable.
        world.apply(planSetShareable(due, shareable = true))
        world.apply(planRenameProperty(due, "deadline"))
        assertEquals(text("Friday"), world.value(pageId, newSlot)!!.value)
        assertTrue(world.pageProperties(pageId).entries.none { it.isAdHoc })
    }
}
