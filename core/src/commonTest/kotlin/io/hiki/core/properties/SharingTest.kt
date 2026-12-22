package io.hiki.core.properties

import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.SelectChoice
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.model.shareKey
import io.hiki.core.operations.Change
import io.hiki.core.operations.RejectionReason
import io.hiki.core.operations.UndoPlan
import io.hiki.core.operations.logicalState
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Sharing needs the same name and the same value type (user decision 2026-11-14, docs/properties.md §1.4): share keys,
 * sharing with own values, retyping one of two merged properties, and re-attaching kept values with "Keep separate".
 */
class SharingTest {
    @Test
    fun shareKeysAreEqualExactlyForEqualValueTypes() {
        val first = SelectChoice(io.hiki.core.model.ChoiceId("00000000-0000-7000-8000-000000000001"), "Low")
        val second = SelectChoice(io.hiki.core.model.ChoiceId("00000000-0000-7000-8000-000000000002"), "High")
        assertEquals(ValueType.Select(listOf(first, second)).shareKey, ValueType.Select(listOf(second.copy(label = "Top"), first)).shareKey)
        assertNotEquals(ValueType.Select(listOf(first)).shareKey, ValueType.Select(listOf(first, second)).shareKey)
        assertNotEquals(ValueType.Text.shareKey, ValueType.ListOf(ValueType.Text).shareKey)
        assertEquals("list(list(date))", ValueType.ListOf(ValueType.ListOf(ValueType.Date)).shareKey)
        for (valueType in listOf(ValueType.Select(listOf(first)), ValueType.ListOf(ValueType.DateTime))) {
            assertNull(shareKeyProblem(valueType.shareKey))
        }
        val segment = PathSegment.Shared("a:b", ValueType.ListOf(ValueType.Text).shareKey)
        assertEquals(segment, PathSegment.parse(segment.wire), "names may contain ':'")
        assertEquals("s:list(text):a:b", segment.wire)
    }

    @Test
    fun malformedSharedSegmentsAreRejected() = runTest {
        val world = PropertyWorld()
        val pageId = world.page()
        val rejected = world.rejection(Change.ValueSet(pageId, ValuePath.of(PathSegment.Shared("due", "no spaces")), text("x")))
        assertEquals(RejectionReason.Malformed, rejected.reason)
    }

    @Test
    fun shareablePropertiesWithDifferentValueTypesKeepTheirValuesApart() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        val task = world.type("Task")
        val bookDue = world.property(book, "due", ValueType.Text, shareable = true)
        val taskDue = world.property(task, "due", ValueType.Date, shareable = true)
        val pageId = world.page()
        world.apply(Change.PageAddType(pageId, book), Change.PageAddType(pageId, task))
        world.set(pageId, byShared("due", ValueType.Text), text("soon"))
        world.set(pageId, byShared("due", ValueType.Date), PropertyValue.Date("2026-12-01"))

        val entries = world.pageProperties(pageId).entries.filter { it.name == "due" }
        assertEquals(listOf(listOf(bookDue), listOf(taskDue)), entries.map { entry -> entry.declaredBy.map { it.id } })
        assertEquals(listOf(listOf(book), listOf(task)), entries.map { it.chips }, "due [Book], due [Task]")
        assertTrue(world.pageProperties(pageId).isComplete)
    }

    @Test
    fun ownValuesAreSharedOnlyWithTheSameKind() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        val due = world.property(book, "due", ValueType.Date, shareable = true)
        world.property(book, "pages", ValueType.Number, shareable = true)
        val tags = world.property(book, "keywords", ValueType.ListOf(ValueType.Text), shareable = true)
        val pageId = world.page()
        world.set(pageId, byName("due"), PropertyValue.Date("2026-01-01"))
        world.set(pageId, byName("pages"), text("310"))
        world.set(pageId, byName("keywords"), PropertyValue.ListValue)
        world.set(pageId, byName("keywords").element(world.elementId()), text("sea"), world.position())
        val before = world.state.snapshot()

        val report = previewAddType(pageId, book, world.registry(), world.state.allMemberships, world.state.valuesOfPage(pageId))
        assertEquals(listOf(due, tags), report.adopted.map { it.property.id })
        assertTrue(report.reattached.isEmpty())
        val added = world.apply(planAddType(pageId, book, world.registry(), world.state.valuesOfPage(pageId)))
        assertEquals(PropertyValue.Date("2026-01-01"), world.value(pageId, byShared("due", ValueType.Date))!!.value)
        assertTrue(world.value(pageId, byName("due"))!!.deleted)
        assertEquals(1, world.state.valuesOfPage(pageId).count { !it.deleted && byShared("keywords", ValueType.ListOf(ValueType.Text)).isPrefixOf(it.path) && it.path.depth == 2 })
        assertEquals(text("310"), world.value(pageId, byName("pages"))!!.value, "a text is not a number: it stays the page's own")
        val pagesEntries = world.pageProperties(pageId).entries.filter { it.name == "pages" }
        assertEquals(2, pagesEntries.size)
        assertEquals(listOf(listOf(book), emptyList()), pagesEntries.map { it.chips })

        assertIs<UndoPlan.Ready>(world.undo(added))
        assertEquals(logicalState(before, before), logicalState(world.state.snapshot(), before))
    }

    @Test
    fun anOwnValueAppearingConcurrentlyNeverOverwritesADefault() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        world.property(book, "due", ValueType.Date, shareable = true, defaultValue = PropertyValue.Date("2026-01-01"))
        val pageId = world.page()
        val plan = planAddType(pageId, book, world.registry(), world.state.valuesOfPage(pageId))
        world.set(pageId, byName("due"), PropertyValue.Date("2026-05-05")) // another device, ordered first
        world.apply(plan)
        assertEquals(PropertyValue.Date("2026-01-01"), world.value(pageId, byShared("due", ValueType.Date))!!.value)
        assertEquals(PropertyValue.Date("2026-05-05"), world.value(pageId, byName("due"))!!.value, "stays the page's own")
    }

    @Test
    fun retypingOneOfTwoMergedPropertiesSplitsThemWithoutLosingValues() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        val task = world.type("Task")
        val bookDue = world.property(book, "due", ValueType.Text, shareable = true)
        val taskDue = world.property(task, "due", ValueType.Text, shareable = true)
        val both = world.page("Both")
        val bookOnly = world.page("Book only")
        val unconvertible = world.page("Unconvertible")
        world.apply(Change.PageAddType(both, book), Change.PageAddType(both, task))
        world.apply(Change.PageAddType(bookOnly, book), Change.PageAddType(unconvertible, book))
        val textSlot = byShared("due", ValueType.Text)
        val dateSlot = byShared("due", ValueType.Date)
        world.set(both, textSlot, text("2026-03-01"))
        world.set(bookOnly, textSlot, text("2026-04-01"))
        world.set(unconvertible, textSlot, text("someday"))
        val before = world.state.snapshot()

        val plan = planRetype(world.state, bookDue, ValueType.Date)
        assertEquals(setOf(both, bookOnly), plan.preview.converts.map { it.pageId }.toSet())
        assertTrue(plan.preview.converts.all { it.targetPath == dateSlot })
        assertEquals(listOf(unconvertible), plan.preview.fails.map { it.pageId })
        val retyped = world.apply(plan.changes)

        assertEquals(text("2026-03-01"), world.value(both, textSlot)!!.value, "Task keeps its own value")
        assertEquals(PropertyValue.Date("2026-03-01"), world.value(both, dateSlot)!!.value, "Book gets a converted copy")
        assertTrue(world.value(bookOnly, textSlot)!!.deleted, "nothing else read it: moved")
        assertEquals(PropertyValue.Date("2026-04-01"), world.value(bookOnly, dateSlot)!!.value)
        assertTrue(world.value(unconvertible, textSlot)!!.deleted)
        assertEquals(text("someday"), world.value(unconvertible, dateSlot)!!.value, "kept beside, with its old kind")
        assertFalse(world.pageProperties(unconvertible).isComplete)
        val dueEntries = world.pageProperties(both).entries.filter { it.name == "due" }
        assertEquals(listOf(listOf(bookDue), listOf(taskDue)), dueEntries.map { entry -> entry.declaredBy.map { it.id } }, "no longer merged")
        assertTrue(world.pageProperties(both).isComplete)

        assertIs<UndoPlan.Ready>(world.undo(retyped))
        assertEquals(logicalState(before, before), logicalState(world.state.snapshot(), before))
    }

    @Test
    fun retypingIntoAnotherShareGroupKeepsTheOldValueApart() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        val task = world.type("Task")
        val bookDue = world.property(book, "due", ValueType.Text, shareable = true)
        world.property(task, "due", ValueType.Date, shareable = true)
        val pageId = world.page()
        world.apply(Change.PageAddType(pageId, book), Change.PageAddType(pageId, task))
        world.set(pageId, byShared("due", ValueType.Text), text("2026-01-01"))
        world.set(pageId, byShared("due", ValueType.Date), PropertyValue.Date("2026-02-02"))

        val plan = planRetype(world.state, bookDue, ValueType.Date)
        assertEquals(listOf(byShared("due", ValueType.Text)), plan.preview.fails.map { it.path })
        world.apply(plan.changes)
        assertEquals(text("2026-01-01"), world.value(pageId, byShared("due", ValueType.Text))!!.value, "kept, not attached")
        val entries = world.pageProperties(pageId).entries.filter { it.name == "due" }
        assertEquals(2, entries.single { it.declaredBy.isNotEmpty() }.declaredBy.size, "Book and Task now share the date")
        assertTrue(entries.single { it.declaredBy.isEmpty() }.isAdHoc, "the old text is the page's own")
    }

    @Test
    fun keptValuesReattachAndKeepSeparateMovesThemOut() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        val author = world.property(book, "author", defaultValue = text("unknown"))
        val due = world.property(book, "due", ValueType.Date, shareable = true)
        val pageId = world.page()
        world.apply(Change.PageAddType(pageId, book))
        world.set(pageId, byId(author), text("Le Guin"))
        world.set(pageId, byShared("due", ValueType.Date), PropertyValue.Date("2026-01-01"))
        world.set(pageId, byName("author"), text("an own value already called author"))
        world.apply(planRemoveType(pageId, book, OrphanedValues.Keep, world.registry(), world.state.allMemberships, world.state.valuesOfPage(pageId)))

        val report = previewAddType(pageId, book, world.registry(), world.state.allMemberships, world.state.valuesOfPage(pageId))
        assertEquals(listOf(author, due), report.reattached.map { it.property.id })
        world.apply(planAddType(pageId, book, world.registry(), world.state.valuesOfPage(pageId)))
        assertEquals(text("Le Guin"), world.value(pageId, byId(author))!!.value, "re-attached, not overwritten by the default")
        assertTrue(world.pageProperties(pageId).isComplete)
        assertTrue(previewAddType(pageId, book, world.registry(), world.state.allMemberships, world.state.valuesOfPage(pageId)).isEmpty)

        val before = world.state.snapshot()
        val separate = world.apply(planKeepSeparate(pageId, book, report.reattached, world.registry(), world.state.valuesOfPage(pageId)))
        assertEquals(text("Le Guin"), world.value(pageId, byName("author (2)"))!!.value)
        assertEquals(PropertyValue.Date("2026-01-01"), world.value(pageId, byName("due"))!!.value)
        assertEquals(text("unknown"), world.value(pageId, byId(author))!!.value, "the slot gets the default, as a fresh add")
        assertTrue(world.value(pageId, byShared("due", ValueType.Date))!!.deleted)
        assertIs<UndoPlan.Ready>(world.undo(separate))
        assertEquals(logicalState(before, before), logicalState(world.state.snapshot(), before))
    }

    @Test
    fun aValueAnotherTypeReadsIsSharedNotReattached() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        val task = world.type("Task")
        world.property(book, "due", ValueType.Date, shareable = true)
        world.property(task, "due", ValueType.Date, shareable = true)
        val pageId = world.page()
        world.apply(Change.PageAddType(pageId, task))
        world.set(pageId, byShared("due", ValueType.Date), PropertyValue.Date("2026-01-01"))
        val report = previewAddType(pageId, book, world.registry(), world.state.allMemberships, world.state.valuesOfPage(pageId))
        assertTrue(report.isEmpty)
    }
}
