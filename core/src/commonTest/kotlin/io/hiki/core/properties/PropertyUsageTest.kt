package io.hiki.core.properties

import io.hiki.core.model.PropertyValue
import io.hiki.core.model.ValueType
import io.hiki.core.operations.CONFLICT_COPY_PREFIX
import io.hiki.core.operations.Change
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** The "+ Add property" queries (ui-properties.md B5): own names with their usual type, and type usage counts. */
class PropertyUsageTest {
    @Test
    fun ownNamesAreRankedByPagesWithTheirUsualValueType() = runTest {
        val world = PropertyWorld()
        val deadline = world.type("Deadline")
        val pages = List(4) { world.page("Page $it") }
        for ((index, pageId) in pages.withIndex()) {
            world.set(pageId, byName("rating"), if (index == 3) text("good") else PropertyValue.Number("$index"))
            if (index < 2) world.set(pageId, byName("mood"), text("calm"))
        }
        world.set(pages[0], byName("checked"), PropertyValue.Empty)
        world.set(pages[0], byName("topics"), PropertyValue.ListValue)
        world.set(pages[0], byName("topics").element(world.elementId()), PropertyValue.Date("2026-01-01"), world.position())
        world.set(pages[1], byName("next"), PropertyValue.Instance(deadline))
        world.set(pages[1], byName("address"), PropertyValue.Group)
        world.set(pages[1], byName("address").name("city"), text("not a top-level name"))
        world.set(pages[2], ReservedProperties.TAGS_PATH, PropertyValue.ListValue)
        world.set(pages[2], byName(CONFLICT_COPY_PREFIX + "mood"), text("old"))
        world.set(pages[2], byName(io.hiki.core.operations.conflictCopyPrefix("Anna") + "mood"), text("old"))
        world.apply(Change.ValueDelete(pages[3], byName("rating")))

        val (values, elements) = tallyOwnValues(world.state.allValues.asSequence())
        val usage = collectPropertyUsage(values, elements)
        assertEquals(
            listOf(
                AdHocNameUsage("rating", 3, ValueType.Number),
                AdHocNameUsage("mood", 2, ValueType.Text),
                AdHocNameUsage("address", 1, ValueType.Group),
                AdHocNameUsage("checked", 1, ValueType.Text),
                AdHocNameUsage("next", 1, ValueType.TypeRef(deadline)),
                AdHocNameUsage("topics", 1, ValueType.ListOf(ValueType.Date)),
            ),
            usage.adHocNames,
        )
        assertEquals(3, usage.adHocValueCounts[TypeChoice.Primitive(PrimitiveKind.Number)])
        assertEquals(1, usage.adHocValueCounts[TypeChoice.Type(deadline)])
    }

    @Test
    fun storedValuesStartWithTheirKindAsTheUsageSqlExpects() {
        val values = listOf(
            text("x"), PropertyValue.Number("1"), PropertyValue.Checkbox(true), PropertyValue.Date("2026-01-01"),
            PropertyValue.DateTime("2026-01-01T00:00:00Z"), PropertyValue.Select(io.hiki.core.model.ChoiceId("00000000-0000-7000-8000-000000000001")),
            PropertyValue.Empty, PropertyValue.Group, PropertyValue.ListValue,
            PropertyValue.Instance(io.hiki.core.model.TypeId("00000000-0000-7000-8000-000000000002")),
        )
        for (value in values) {
            val json = io.hiki.core.operations.HikiJson.client.encodeToString(PropertyValue.serializer(), value)
            assertEquals("{\"kind\":\"${value.wireKind}\"", json.take(10 + value.wireKind.length), json)
        }
    }

    @Test
    fun suggestionsMatchAnywhereButPrefixesFirstAndSkipNamesOnThePage() {
        val usage = PropertyUsage(
            listOf(
                AdHocNameUsage("due date", 9, ValueType.Date),
                AdHocNameUsage("overdue", 7, ValueType.Checkbox),
                AdHocNameUsage("duration", 3, ValueType.Number),
                AdHocNameUsage("mood", 2, ValueType.Text),
            ),
            emptyMap(),
        )
        assertEquals(listOf("due date", "duration", "overdue"), suggestPropertyNames(usage, "DU").map { it.name })
        assertEquals(listOf("duration", "overdue"), suggestPropertyNames(usage, "du", namesOnThisPage = setOf("due date")).map { it.name })
        assertEquals(listOf("due date"), suggestPropertyNames(usage, "", limit = 1).map { it.name })
    }

    @Test
    fun typeChoicesAreRankedByDefinitionsAndOwnValues() = runTest {
        val world = PropertyWorld()
        val deadline = world.type("Deadline")
        val task = world.type("Task")
        val gone = world.type("Gone")
        world.property(deadline, "due", ValueType.Date)
        world.property(task, "reviews", ValueType.ListOf(ValueType.TypeRef(deadline)))
        world.property(task, "next", ValueType.TypeRef(deadline))
        world.property(task, "done", ValueType.Checkbox)
        val deletedProperty = world.property(task, "old", ValueType.Number)
        world.apply(Change.PropertyDelete(deletedProperty))
        world.property(gone, "x", ValueType.Number)
        world.apply(Change.TypeDelete(gone))
        val usage = PropertyUsage(emptyList(), mapOf(TypeChoice.Primitive(PrimitiveKind.Checkbox) to 4))

        val ranked = rankTypeChoices(world.registry(), usage)
        assertEquals(TypeUsage(TypeChoice.Primitive(PrimitiveKind.Checkbox), 5), ranked[0])
        assertEquals(TypeUsage(TypeChoice.Type(deadline), 2), ranked[1], "next, and the list of deadlines")
        assertEquals(TypeChoice.Primitive(PrimitiveKind.Date), ranked[2].choice)
        assertEquals(TypeChoice.Primitive(PrimitiveKind.List), ranked[3].choice)
        assertEquals(0, ranked.single { it.choice == TypeChoice.Primitive(PrimitiveKind.Number) }.count, "deleted things count for nothing")
        assertEquals(PrimitiveKind.entries.size + 2, ranked.size, "every primitive and every live type, also unused ones")
        assertEquals(TypeChoice.Type(task), ranked.last().choice)
    }
}
