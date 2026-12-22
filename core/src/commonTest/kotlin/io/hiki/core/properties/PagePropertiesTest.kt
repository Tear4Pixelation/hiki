package io.hiki.core.properties

import io.hiki.core.model.PropertyValue
import io.hiki.core.model.SelectChoice
import io.hiki.core.model.ValueKind
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Completeness (Option B), shareable merging, orphaned and stray values (docs/properties.md §1.4, §1.5). */
class PagePropertiesTest {
    @Test
    fun completenessTruthTable() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        val required = world.property(book, "author", ValueType.Text)
        val optional = world.property(book, "subtitle", ValueType.Text, mayBeEmpty = true)
        val pageId = world.page()
        world.apply(Change.PageAddType(pageId, book))

        fun issues() = world.pageProperties(pageId).completeness.getValue(book).issues
        assertEquals(setOf(required, optional), issues().map { it.propertyId }.toSet(), "both missing")
        assertTrue(issues().all { it is CompletenessIssue.Missing })

        world.set(pageId, byId(required), PropertyValue.Empty)
        world.set(pageId, byId(optional), PropertyValue.Empty)
        assertIs<CompletenessIssue.EmptyNotAllowed>(issues().single(), "empty only where allowed")

        world.set(pageId, byId(required), PropertyValue.Number("42"))
        val mismatch = assertIs<CompletenessIssue.KindMismatch>(issues().single())
        assertEquals(ValueKind.Number, mismatch.actual)

        world.set(pageId, byId(required), text("Le Guin"))
        assertTrue(world.pageProperties(pageId).isComplete)

        world.apply(Change.ValueDelete(pageId, byId(required)))
        assertIs<CompletenessIssue.Missing>(issues().single(), "a deleted value is missing")
    }

    @Test
    fun nestedInstancesListsAndSelectsAreChecked() = runTest {
        val world = PropertyWorld()
        val deadline = world.type("Deadline")
        val due = world.property(deadline, "due", ValueType.Date)
        val task = world.type("Task")
        val reviews = world.property(task, "reviews", ValueType.ListOf(ValueType.TypeRef(deadline)))
        val high = SelectChoice(world.choiceId(), "High")
        val priority = world.property(task, "priority", ValueType.Select(listOf(high)))
        val pageId = world.page()
        world.apply(Change.PageAddType(pageId, task))
        world.set(pageId, byId(reviews), PropertyValue.ListValue)
        world.set(pageId, byId(priority), PropertyValue.Select(high.id))
        assertTrue(world.pageProperties(pageId).isComplete, "an empty list is fine")

        val element = byId(reviews).element(world.elementId())
        world.set(pageId, element, PropertyValue.Instance(deadline), world.position())
        val nested = world.pageProperties(pageId).completeness.getValue(task).issues.single()
        assertEquals(element.property(due), nested.path, "an incomplete embedded instance makes its page incomplete")

        world.set(pageId, element.property(due), PropertyValue.Date("2026-12-01"))
        world.set(pageId, byId(priority), PropertyValue.Select(world.choiceId()))
        assertIs<CompletenessIssue.KindMismatch>(world.pageProperties(pageId).completeness.getValue(task).issues.single(), "unknown choice")
    }

    @Test
    fun sameNamedPropertiesMergeOnlyIfBothAreShareable() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        val task = world.type("Task")
        val bug = world.type("Bug")
        world.property(book, "due", ValueType.Date, shareable = true)
        world.property(task, "due", ValueType.Date, shareable = true)
        val bugDue = world.property(bug, "due", ValueType.Date)
        val pageId = world.page()
        for (typeId in listOf(book, task, bug)) world.apply(Change.PageAddType(pageId, typeId))
        world.set(pageId, byShared("due", ValueType.Date), PropertyValue.Date("2026-01-01"))

        val entries = world.pageProperties(pageId).entries.filter { it.name == "due" }
        assertEquals(2, entries.size)
        val merged = entries.single { it.declaredBy.size == 2 }
        assertEquals(setOf(book, task), merged.chips.toSet())
        val separate = entries.single { it.declaredBy.size == 1 }
        assertEquals(listOf(bug), separate.chips, "due [Bug]")
        assertEquals(byId(bugDue), separate.path)
        // Book and Task are complete through the shared value; Bug still misses its own.
        val completeness = world.pageProperties(pageId).completeness
        assertTrue(completeness.getValue(book).isComplete && completeness.getValue(task).isComplete)
        assertFalse(completeness.getValue(bug).isComplete)
    }

    @Test
    fun orphanedValuesShowAsTheirPagesOwnAndReattach() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        val author = world.property(book, "author")
        val pageId = world.page()
        world.apply(Change.PageAddType(pageId, book))
        world.set(pageId, byId(author), text("Le Guin"))

        world.apply(Change.PageRemoveType(pageId, book))
        val detached = world.pageProperties(pageId).entries.single()
        assertTrue(detached.isAdHoc)
        assertEquals("author", detached.name)
        assertEquals(author, detached.detachedFrom?.id)

        world.apply(Change.PageAddType(pageId, book))
        assertEquals(listOf(book), world.pageProperties(pageId).entries.single().declaredBy.map { it.typeId })
        assertTrue(world.pageProperties(pageId).isComplete)

        // A deleted type: the membership is inactive, the value is shown as the page's own.
        world.apply(Change.TypeDelete(book))
        val properties = world.pageProperties(pageId)
        assertEquals(listOf(book), properties.inactiveTypes)
        assertTrue(properties.completeness.isEmpty())
        assertTrue(properties.entries.single().isAdHoc)
    }

    @Test
    fun strayRowsAreReported() = runTest {
        val world = PropertyWorld()
        val pageId = world.page()
        world.set(pageId, byName("address"), PropertyValue.Group)
        world.set(pageId, byName("address").name("city"), text("Berlin"))
        assertTrue(world.pageProperties(pageId).strays.isEmpty())
        // Another device turned `address` into text without seeing `city`.
        world.set(pageId, byName("address"), text("Main St 1"))
        assertEquals(listOf(byName("address").name("city")), world.pageProperties(pageId).strays.map { it.path })
    }

    @Test
    fun registryReportsEmbeddingAndNameAvailability() = runTest {
        val world = PropertyWorld()
        val project = world.type("Project")
        val milestone = world.type("Milestone")
        val deadline = world.type("Deadline")
        world.property(project, "milestones", ValueType.ListOf(ValueType.TypeRef(milestone)))
        world.property(milestone, "deadline", ValueType.TypeRef(deadline))
        val registry = world.registry()
        assertEquals(setOf(milestone, deadline), registry.embeddedTransitively(project))
        assertEquals(setOf(project, milestone), registry.typesContaining(deadline))
        assertTrue(registry.wouldCloseCycle(deadline, setOf(project)))
        assertFalse(registry.isTypeNameAvailable(" project "))
        assertTrue(registry.isPropertyNameAvailable(project, "owner"))
    }
}
