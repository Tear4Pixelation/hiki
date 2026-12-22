package io.hiki.core.properties

import io.hiki.core.model.ChoiceId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.SelectChoice
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.operations.OperationFixtures.Companion.uuid
import io.hiki.core.operations.UndoPlan
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Value conversion, the retype dry run and query by type (docs/properties.md §1.6, §2.3). */
class RetypeAndQueryTest {
    private val high = SelectChoice(ChoiceId(uuid(0xC1)), "High")
    private val low = SelectChoice(ChoiceId(uuid(0xC2)), "Low")
    private val priorities = ValueType.Select(listOf(high, low))

    @Test
    fun conversionTable() {
        fun convert(value: PropertyValue, to: ValueType, from: ValueType = ValueType.Text) = convertValue(value, from, to)
        fun converted(value: PropertyValue) = Conversion.Converted(value)
        assertEquals(converted(PropertyValue.Number("12.5")), convert(text(" 12.5 "), ValueType.Number))
        assertEquals(Conversion.NotConvertible, convert(text("twelve"), ValueType.Number))
        assertEquals(converted(PropertyValue.Empty), convert(text("  "), ValueType.Number), "blank text becomes empty")
        assertEquals(Conversion.Unchanged, convert(PropertyValue.Empty, ValueType.Date))
        assertEquals(Conversion.Unchanged, convert(PropertyValue.Number("1"), ValueType.Number))
        assertEquals(converted(PropertyValue.Checkbox(true)), convert(text("Yes"), ValueType.Checkbox))
        assertEquals(converted(PropertyValue.Checkbox(false)), convert(PropertyValue.Number("0"), ValueType.Checkbox))
        assertEquals(Conversion.NotConvertible, convert(PropertyValue.Number("2"), ValueType.Checkbox))
        assertEquals(converted(PropertyValue.Number("1")), convert(PropertyValue.Checkbox(true), ValueType.Number))
        assertEquals(converted(PropertyValue.Date("2026-11-14")), convert(text("2026-11-14"), ValueType.Date))
        assertEquals(Conversion.NotConvertible, convert(text("14.11.2026"), ValueType.Date))
        assertEquals(converted(PropertyValue.DateTime("2026-11-14T00:00:00Z")), convert(PropertyValue.Date("2026-11-14"), ValueType.DateTime))
        assertEquals(converted(PropertyValue.Date("2026-11-14")), convert(PropertyValue.DateTime("2026-11-14T23:00:00Z"), ValueType.Date))
        assertEquals(converted(PropertyValue.DateTime("2026-11-14T09:00:00Z")), convert(text("2026-11-14T10:00:00+01:00"), ValueType.DateTime))
        assertEquals(converted(PropertyValue.Select(high.id)), convert(text("high"), priorities))
        assertEquals(Conversion.NotConvertible, convert(text("urgent"), priorities))
        assertEquals(converted(text("Low")), convert(PropertyValue.Select(low.id), ValueType.Text, from = priorities))
        assertEquals(Conversion.Unchanged, convert(PropertyValue.Select(low.id), priorities, from = priorities))
        assertEquals(Conversion.NotConvertible, convert(PropertyValue.Select(low.id), ValueType.Select(listOf(high)), from = priorities))
        assertEquals(converted(text("12")), convert(PropertyValue.Number("12"), ValueType.Text))
        assertEquals(Conversion.NotConvertible, convert(text("x"), ValueType.ListOf(ValueType.Text)), "structural changes don't convert")
        assertEquals(Conversion.NotConvertible, convert(PropertyValue.Group, ValueType.Text))
    }

    @Test
    fun retypePreviewMatchesTheResultAndFailingValuesAreKept() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        val pages = world.property(book, "pages", ValueType.Text)
        val tags = world.property(book, "scores", ValueType.ListOf(ValueType.Text))
        val texts = listOf("320", "many", "", "  77 ")
        val pageIds = texts.map { content ->
            val pageId = world.page(content)
            world.apply(Change.PageAddType(pageId, book))
            world.set(pageId, byId(pages), text(content))
            pageId
        }
        world.set(pageIds[0], byId(tags), PropertyValue.ListValue)
        val goodElement = byId(tags).element(world.elementId())
        val badElement = byId(tags).element(world.elementId())
        world.set(pageIds[0], goodElement, text("5"), world.position())
        world.set(pageIds[0], badElement, text("five"), world.position())

        val plan = planRetype(world.state, pages, ValueType.Number)
        assertFalse(plan.closesCycle)
        assertEquals(listOf(pageIds[1]), plan.preview.fails.map { it.pageId })
        assertEquals(text("many"), plan.preview.fails.single().oldValue)
        assertEquals(3, plan.preview.converts.size)

        val applied = world.apply(plan.changes)
        for (entry in plan.preview.converts) assertEquals(entry.newValue, world.value(entry.pageId, entry.path)!!.value)
        assertEquals(text("many"), world.value(pageIds[1], byId(pages))!!.value, "the old value stays")
        fun pagesIssues(index: Int) = world.pageProperties(pageIds[index]).completeness.getValue(book).issues.filter { it.propertyId == pages }
        assertIs<CompletenessIssue.KindMismatch>(pagesIssues(1).single(), "didn't convert: incomplete")
        assertTrue(pagesIssues(3).isEmpty())

        val listPlan = planRetype(world.state, tags, ValueType.ListOf(ValueType.Number))
        assertEquals(listOf(goodElement), listPlan.preview.converts.map { it.path })
        assertEquals(listOf(badElement), listPlan.preview.fails.map { it.path })

        assertIs<UndoPlan.Ready>(world.undo(applied))
        assertEquals(text("  77 "), world.value(pageIds[3], byId(pages))!!.value, "undo restores the exact old text")
        assertEquals(ValueType.Text, world.state.property(pages)!!.valueType)
    }

    @Test
    fun retypeThatClosesACycleIsNotPlanned() = runTest {
        val world = PropertyWorld()
        val task = world.type("Task")
        val deadline = world.type("Deadline")
        world.property(task, "deadline", ValueType.TypeRef(deadline))
        val note = world.property(deadline, "note")
        val plan = planRetype(world.state, note, ValueType.TypeRef(task))
        assertTrue(plan.closesCycle)
        assertTrue(plan.changes.isEmpty())
    }

    @Test
    fun queryByTypeFindsPagesAndEmbeddedInstancesAtAnyDepth() = runTest {
        val world = PropertyWorld()
        val deadline = world.type("Deadline")
        val due = world.property(deadline, "due", ValueType.Date)
        val milestone = world.type("Milestone")
        val milestoneDeadline = world.property(milestone, "deadline", ValueType.TypeRef(deadline))
        val project = world.type("Project")
        val milestones = world.property(project, "milestones", ValueType.ListOf(ValueType.TypeRef(milestone)))
        val task = world.type("Task")
        val plainDue = world.property(task, "due", ValueType.Date)

        val deadlinePage = world.page("A deadline")
        world.apply(Change.PageAddType(deadlinePage, deadline))
        world.set(deadlinePage, byId(due), PropertyValue.Date("2026-01-01"))
        val incompletePage = world.page("No due yet")
        world.apply(Change.PageAddType(incompletePage, deadline))

        val projectPage = world.page("Project")
        world.apply(Change.PageAddType(projectPage, project))
        world.set(projectPage, byId(milestones), PropertyValue.ListValue)
        val element = byId(milestones).element(world.elementId())
        world.set(projectPage, element, PropertyValue.Instance(milestone), world.position())
        val nested: ValuePath = element.property(milestoneDeadline)
        world.set(projectPage, nested, PropertyValue.Instance(deadline))
        world.set(projectPage, nested.property(due), PropertyValue.Date("2026-02-02"))

        val taskPage = world.page("Task")
        world.apply(Change.PageAddType(taskPage, task))
        world.set(taskPage, byId(plainDue), PropertyValue.Date("2026-03-03"))

        val instances = findInstances(world.state, deadline)
        val complete = instances.filter { it.complete }.map { it.pageId to it.path }.toSet()
        assertEquals(setOf(deadlinePage to ValuePath.ROOT, projectPage to nested), complete, "a plain due: Date is not a Deadline")
        assertEquals(listOf(incompletePage), instances.filter { !it.complete }.map { it.pageId })

        world.apply(Change.TypeDelete(deadline))
        assertTrue(findInstances(world.state, deadline).isEmpty(), "a deleted type has no instances")
        assertEquals(emptyList(), findInstances(world.state, TypeId(uuid(0xEEE))))
    }

    @Test
    fun registryLoadedFromTheReaderCoversEmbeddedTypes() = runTest {
        val world = PropertyWorld()
        val outer = world.type("Outer")
        val inner = world.type("Inner")
        world.type("Unrelated")
        world.property(outer, "inner", ValueType.TypeRef(inner))
        world.property(inner, "note")
        val registry = loadRegistryFor(world.state, outer)
        assertEquals(setOf(outer, inner), registry.allTypes.map { it.id }.toSet())
    }
}
