package io.hiki.core.properties

import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.operations.UndoPlan
import io.hiki.core.operations.logicalState
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Deleting a type that is in use asks (user decision 2026-11-14, docs/properties.md §2.5). */
class TypeDeletionTest {
    private class Workspace(
        val world: PropertyWorld,
        val deadline: TypeId,
        val due: PropertyId,
        val task: TypeId,
        val taskDeadline: PropertyId,
        val reviews: PropertyId,
        val deadlinePage: PageId,
        val taskPage: PageId,
        val ownPage: PageId,
        val reviewElement: ValuePath,
    )

    /** Deadline(due) implemented by one page, embedded in Task.deadline and Task.reviews, and in an own `next`. */
    private suspend fun workspace(): Workspace {
        val world = PropertyWorld()
        val deadline = world.type("Deadline")
        val due = world.property(deadline, "due", ValueType.Date)
        val task = world.type("Task")
        val taskDeadline = world.property(task, "deadline", ValueType.TypeRef(deadline))
        val reviews = world.property(task, "reviews", ValueType.ListOf(ValueType.TypeRef(deadline)))
        world.property(task, "title")
        val deadlinePage = world.page("A deadline")
        world.apply(Change.PageAddType(deadlinePage, deadline))
        world.set(deadlinePage, byId(due), PropertyValue.Date("2026-12-01"))
        val taskPage = world.page("A task")
        world.apply(Change.PageAddType(taskPage, task))
        world.set(taskPage, byId(taskDeadline), PropertyValue.Instance(deadline))
        world.set(taskPage, byId(taskDeadline).property(due), PropertyValue.Date("2026-12-02"))
        world.set(taskPage, byId(reviews), PropertyValue.ListValue)
        val reviewElement = byId(reviews).element(world.elementId())
        world.set(taskPage, reviewElement, PropertyValue.Instance(deadline), world.position())
        world.set(taskPage, reviewElement.property(due), PropertyValue.Date("2026-12-03"))
        val ownPage = world.page("Own")
        world.set(ownPage, byName("next"), PropertyValue.Instance(deadline))
        world.set(ownPage, byName("next").property(due), PropertyValue.Date("2026-12-04"))
        return Workspace(world, deadline, due, task, taskDeadline, reviews, deadlinePage, taskPage, ownPage, reviewElement)
    }

    private suspend fun Workspace.preview(): TypeDeletionPreview = previewTypeDeletion(world.state, world.registry(), deadline)

    @Test
    fun theDryRunListsPagesInstancesAndDependentProperties() = runTest {
        val workspace = workspace()
        val preview = workspace.preview()
        assertEquals(listOf(workspace.deadlinePage), preview.pages.map { it.pageId })
        assertEquals(listOf(workspace.due), preview.pages.single().values.map { it.property.id })
        assertEquals(1, preview.valueCount)
        assertEquals(
            setOf(
                EmbeddedInstance(workspace.taskPage, byId(workspace.taskDeadline)),
                EmbeddedInstance(workspace.taskPage, workspace.reviewElement),
                EmbeddedInstance(workspace.ownPage, byName("next")),
            ),
            preview.instances.toSet(),
        )
        assertEquals(listOf(workspace.taskDeadline, workspace.reviews), preview.dependentProperties.map { it.id })
        assertFalse(preview.isUnused)
        val unused = workspace.world.type("Unused")
        assertTrue(previewTypeDeletion(workspace.world.state, workspace.world.registry(), unused).isUnused)
    }

    @Test
    fun keepingEverythingTurnsValuesIntoOwnPropertiesAndInstancesIntoGroups() = runTest {
        val workspace = workspace()
        val world = workspace.world
        val before = world.state.snapshot()
        val plan = planDeleteType(workspace.deadline, OrphanedValues.Keep, workspace.preview().dependentProperties)
        val deleted = world.apply(plan)

        assertTrue(world.state.type(workspace.deadline)!!.deleted)
        assertEquals(PropertyValue.Date("2026-12-01"), world.value(workspace.deadlinePage, byName("due"))!!.value, "the page's own now")
        assertTrue(world.value(workspace.deadlinePage, byId(workspace.due))!!.deleted)
        assertTrue(world.pageProperties(workspace.deadlinePage).completeness.isEmpty(), "no warning from a deleted type")

        assertEquals(ValueType.Group, world.state.property(workspace.taskDeadline)!!.valueType)
        assertEquals(ValueType.ListOf(ValueType.Group), world.state.property(workspace.reviews)!!.valueType)
        assertEquals(PropertyValue.Group, world.value(workspace.taskPage, byId(workspace.taskDeadline))!!.value)
        assertEquals(PropertyValue.Date("2026-12-02"), world.value(workspace.taskPage, byId(workspace.taskDeadline).name("due"))!!.value)
        assertEquals(PropertyValue.Date("2026-12-03"), world.value(workspace.taskPage, workspace.reviewElement.name("due"))!!.value)
        assertEquals(PropertyValue.Group, world.value(workspace.ownPage, byName("next"))!!.value)
        assertEquals(PropertyValue.Date("2026-12-04"), world.value(workspace.ownPage, byName("next").name("due"))!!.value)
        val taskIssues = world.pageProperties(workspace.taskPage).completeness.getValue(workspace.task).issues
        assertEquals(listOf(byId(world.state.propertiesOfType(workspace.task).single { it.name == "title" }.id)), taskIssues.map { it.path }, "only the never-set title")
        assertTrue(findInstances(world.state, workspace.deadline).isEmpty())

        assertIs<UndoPlan.Ready>(world.undo(deleted))
        assertEquals(logicalState(before, before), logicalState(world.state.snapshot(), before))
    }

    @Test
    fun deletingValuesAndRemovingDependents() = runTest {
        val workspace = workspace()
        val world = workspace.world
        val before = world.state.snapshot()
        val choices = mapOf(
            workspace.reviews to DependentPropertyChoice.Remove(OrphanedValues.Delete),
            workspace.taskDeadline to DependentPropertyChoice.Remove(OrphanedValues.Keep),
        )
        val deleted = world.apply(planDeleteType(workspace.deadline, OrphanedValues.Delete, workspace.preview().dependentProperties, choices))

        assertTrue(world.value(workspace.deadlinePage, byId(workspace.due))!!.deleted)
        assertNull(world.value(workspace.deadlinePage, byName("due")))
        assertTrue(world.value(workspace.taskPage, byId(workspace.reviews))!!.deleted)
        assertTrue(world.value(workspace.taskPage, workspace.reviewElement.property(workspace.due))!!.deleted)
        assertTrue(world.state.property(workspace.reviews)!!.deleted && world.state.property(workspace.taskDeadline)!!.deleted)
        val kept = world.pageProperties(workspace.taskPage).entries.single { it.detachedFrom?.id == workspace.taskDeadline }
        assertEquals(PropertyValue.Group, kept.row!!.value, "kept, as a group, detached from its removed property")
        assertEquals(PropertyValue.Group, world.value(workspace.ownPage, byName("next"))!!.value, "instances are always kept")

        assertIs<UndoPlan.Ready>(world.undo(deleted))
        assertEquals(logicalState(before, before), logicalState(world.state.snapshot(), before))
    }

    @Test
    fun aSharedValueAnotherTypeReadsStays() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        val task = world.type("Task")
        world.property(book, "due", ValueType.Date, shareable = true)
        world.property(task, "due", ValueType.Date, shareable = true)
        val pageId = world.page()
        world.apply(Change.PageAddType(pageId, book), Change.PageAddType(pageId, task))
        world.set(pageId, byShared("due", ValueType.Date), PropertyValue.Date("2026-01-01"))
        assertTrue(previewTypeDeletion(world.state, world.registry(), book).pages.single().values.isEmpty())
        world.apply(planDeleteType(book, OrphanedValues.Delete, emptyList()))
        assertEquals(PropertyValue.Date("2026-01-01"), world.value(pageId, byShared("due", ValueType.Date))!!.value)
        assertTrue(world.pageProperties(pageId).isComplete, "Task still has it")
    }

    @Test
    fun aShareableDependentKeptAsGroupMovesToItsNewSlot() = runTest {
        val world = PropertyWorld()
        val deadline = world.type("Deadline")
        val due = world.property(deadline, "due", ValueType.Date)
        val task = world.type("Task")
        world.property(task, "deadline", ValueType.TypeRef(deadline), shareable = true)
        val pageId = world.page()
        world.apply(Change.PageAddType(pageId, task))
        val oldSlot = byShared("deadline", ValueType.TypeRef(deadline))
        world.set(pageId, oldSlot, PropertyValue.Instance(deadline))
        world.set(pageId, oldSlot.property(due), PropertyValue.Date("2026-01-01"))
        world.apply(planDeleteType(deadline, OrphanedValues.Keep, previewTypeDeletion(world.state, world.registry(), deadline).dependentProperties))
        val newSlot = byShared("deadline", ValueType.Group)
        assertEquals(PropertyValue.Group, world.value(pageId, newSlot)!!.value)
        assertEquals(PropertyValue.Date("2026-01-01"), world.value(pageId, newSlot.name("due"))!!.value)
        assertTrue(world.pageProperties(pageId).isComplete)
    }

    @Test
    fun aPageGainingTheTypeConcurrentlyLosesNothing() = runTest {
        val workspace = workspace()
        val world = workspace.world
        val plan = planDeleteType(workspace.deadline, OrphanedValues.Keep, workspace.preview().dependentProperties)
        // Ordered before the deletion: the set-based release catches it.
        val early = world.page("Early")
        world.apply(Change.PageAddType(early, workspace.deadline))
        world.set(early, byId(workspace.due), PropertyValue.Date("2027-01-01"))
        world.apply(plan)
        assertEquals(PropertyValue.Date("2027-01-01"), world.value(early, byName("due"))!!.value)

        // Ordered after it: an inert membership, the value shown as the page's own (fallback, proposed).
        val late = world.page("Late")
        world.apply(Change.PageAddType(late, workspace.deadline))
        world.set(late, byId(workspace.due), PropertyValue.Date("2027-02-02"))
        val properties = world.pageProperties(late)
        assertEquals(listOf(workspace.deadline), properties.inactiveTypes)
        assertTrue(properties.completeness.isEmpty())
        val entry = properties.entries.single()
        assertTrue(entry.isAdHoc)
        assertEquals(workspace.due, entry.detachedFrom?.id)
        assertEquals(PropertyValue.Date("2027-02-02"), entry.row!!.value)
    }
}
